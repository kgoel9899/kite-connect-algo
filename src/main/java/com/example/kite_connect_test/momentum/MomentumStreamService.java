package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Instrument;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * Wires the pieces together: builds the universe, subscribes it in full mode, and
 * routes signals from the aggregator into the order executor.
 *
 * <h2>Why this does not use {@code @Scheduled} for startup</h2>
 * It would be the natural choice, and the polling below is deliberately shaped like
 * {@code @Scheduled(fixedDelay=...)}. The problem is the thread it would run on.
 * Spring's shared task scheduler defaults to a single thread and this application never
 * configures otherwise, so every {@code @Scheduled} method in the app -- including
 * CandleService.flushCandles on a 1-second cadence and the NiftyStrategyService crons --
 * is serialised on it. The universe screen blocks for the better part of ten seconds
 * (an instrument dump plus five rate-limited quote calls), which would stall all of
 * them. Raising spring.task.scheduling.pool.size would fix the stall but would also let
 * those existing crons run concurrently for the first time, and they share unsynchronised
 * state, so that is not a safe change to make on their behalf.
 *
 * The cheap {@link #logStats()} heartbeat does use {@code @Scheduled}; only the blocking
 * startup path is kept on a private thread.
 */
@Service
public class MomentumStreamService {

    private static final Logger logger = LoggerFactory.getLogger(MomentumStreamService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /**
     * How often the startup guards are re-checked. Fine-grained so the scanner goes live
     * promptly once its preconditions are met; the expensive screen is separately gated
     * by momentum.universe-retry-seconds.
     */
    private static final long POLL_SECONDS = 15;

    private final MomentumProperties props;
    private final TickerManager tickerManager;
    private final MomentumAggregator aggregator;
    private final MomentumOrderExecutor orderExecutor;
    private final MomentumUniverseBuilder universeBuilder;
    private final MomentumMetricsPublisher metricsPublisher;
    private final MomentumCloudWatchPublisher cloudWatchPublisher;
    private final KiteConnect kiteConnect;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Map<Long, String> tokenToSymbol = new ConcurrentHashMap<>();
    private volatile List<Instrument> instrumentCache;
    private volatile LocalDate instrumentCacheDate;
    private volatile long lastAttemptMs = 0;
    private volatile ScheduledFuture<?> poll;
    /** Signals before this instant are dropped; 0 means the universe is not up yet. */
    private volatile long signalsArmedAtMs = 0;
    private final LongAdder suppressedDuringWarmup = new LongAdder();
    private final ScheduledExecutorService starter = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "momentum-starter");
        t.setDaemon(true);
        return t;
    });

    public MomentumStreamService(MomentumProperties props,
                                 TickerManager tickerManager,
                                 MomentumAggregator aggregator,
                                 MomentumOrderExecutor orderExecutor,
                                 MomentumUniverseBuilder universeBuilder,
                                 MomentumMetricsPublisher metricsPublisher,
                                 MomentumCloudWatchPublisher cloudWatchPublisher,
                                 KiteConnect kiteConnect) {
        this.props = props;
        this.tickerManager = tickerManager;
        this.aggregator = aggregator;
        this.orderExecutor = orderExecutor;
        this.universeBuilder = universeBuilder;
        this.metricsPublisher = metricsPublisher;
        this.cloudWatchPublisher = cloudWatchPublisher;
        this.kiteConnect = kiteConnect;
    }

    @PostConstruct
    void register() {
        if (!props.isEnabled()) {
            logger.info("Momentum scanner disabled (momentum.enabled=false)");
            return;
        }
        // Routed rather than wired straight through, so signals can be held back during
        // the warm-up that follows subscription.
        aggregator.setSignalSink(this::routeSignal);
        // Every completed window, not only the signalling ones: open positions trail their
        // stop off whatever the latest window did.
        aggregator.setCandleSink(orderExecutor::onWindowClosed);
        // Entry orders rest at the exchange, so fills come back asynchronously as order
        // updates rather than as a return value from placeOrder.
        tickerManager.addListener(orderExecutor);
        // An instrument gets one trade per day. Once that trade is finished there is
        // nothing left to watch it for, so its feed is given back.
        orderExecutor.setTokenReleasedSink(this::releaseInstrument);
        poll = starter.scheduleWithFixedDelay(this::tick, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
        logger.info("Momentum scanner armed: universe screen at {} (or immediately if the app "
                        + "starts after that), signals {}s later",
                props.getUniverseBuildTime(), props.getSignalDelaySeconds());
    }

    /**
     * Runs on the aggregator thread, so it stays a volatile read and a comparison.
     *
     * Signals are dropped rather than queued during the warm-up: acting on a candle whose
     * volume baseline was established seconds earlier is exactly what the delay exists to
     * avoid, so there is nothing worth replaying afterwards.
     */
    private void routeSignal(MomentumSignal signal) {
        long armedAt = signalsArmedAtMs;
        if (armedAt == 0 || System.currentTimeMillis() < armedAt) {
            suppressedDuringWarmup.increment();
            return;
        }
        orderExecutor.submit(signal);
    }

    @PreDestroy
    void shutdown() {
        starter.shutdownNow();
    }

    /**
     * The periodic guard check. Cheap by design: it returns in microseconds unless it is
     * actually time to attempt the screen.
     *
     * Everything in here is wrapped, because a ScheduledExecutorService silently cancels
     * a repeating task whose body throws -- which would leave the scanner permanently
     * idle with no error, exactly the failure this polling design exists to avoid.
     */
    private void tick() {
        try {
            if (started.get()) {
                stopPolling();
                return;
            }
            if (!tickerManager.isConnected()) {
                return;         // no access token yet, or the socket is down
            }
            if (beforeUniverseBuildTime()) {
                return;         // waiting for the configured build time to come round
            }
            if (pastTradingWindow()) {
                logger.error("Momentum universe was never built and the trading window ({}) "
                        + "has closed; giving up for today.", props.getTradeToTime());
                stopPolling();
                return;
            }
            long sinceAttempt = System.currentTimeMillis() - lastAttemptMs;
            long retryMs = props.getUniverseRetrySeconds() * 1000L;
            if (lastAttemptMs > 0 && (retryMs <= 0 || sinceAttempt < retryMs)) {
                // Either retries are disabled, or the last attempt was too recent. The
                // screen costs five rate-limited quote calls, so it is not free to repeat.
                if (retryMs <= 0) stopPolling();
                return;
            }
            start();
        } catch (Throwable t) {
            logger.error("Momentum start check failed; will try again in {}s", POLL_SECONDS, t);
        }
    }

    private void stopPolling() {
        ScheduledFuture<?> f = poll;
        if (f != null) f.cancel(false);
        poll = null;
    }

    /**
     * Idempotent; safe to call from the poller and from the REST endpoint.
     *
     * The universe screen reads the live order book, so it can only succeed while the
     * market is quoting. Starting the app at 06:00, at 09:14 or at 14:00 all converge on
     * a live universe: an attempt that comes back looking like a closed book is simply
     * left for the next poll.
     */
    public synchronized void start() {
        if (started.get()) {
            logger.info("Momentum scanner already started");
            return;
        }
        lastAttemptMs = System.currentTimeMillis();
        try {
            aggregator.start();
            orderExecutor.start();
            List<Instrument> universe = buildUniverse();
            if (universe.size() < props.getUniverseMinInstruments()) {
                logger.warn("Universe screen returned {} instruments (need at least {}); "
                                + "the book is probably not open yet. Retrying in {}s.",
                        universe.size(), props.getUniverseMinInstruments(),
                        props.getUniverseRetrySeconds());
                return;
            }
            subscribe(universe);
            started.set(true);
            stopPolling();

            long warmupMs = Math.max(0, props.getSignalDelaySeconds() * 1000L);
            signalsArmedAtMs = System.currentTimeMillis() + warmupMs;
            logger.info("Momentum scanner live on {} instruments across {} websocket connection(s). "
                            + "Building candles now; signals go live at {} ({}s warm-up).",
                    universe.size(), tickerManager.getConnectionCount(),
                    MomentumTradeLog.clock(signalsArmedAtMs), props.getSignalDelaySeconds());
            if (warmupMs > 0) {
                starter.schedule(() -> logger.info(
                                "Momentum warm-up over: signals are live ({} suppressed while warming up)",
                                suppressedDuringWarmup.sum()),
                        warmupMs, TimeUnit.MILLISECONDS);
            }
        } catch (Exception | KiteException e) {
            logger.error("Momentum universe screen failed; retrying in {}s",
                    props.getUniverseRetrySeconds(), e);
        }
    }

    /**
     * True while we are still waiting for the configured build time. Once that time has
     * passed today it stays false, which is what makes a late start build immediately
     * rather than wait for tomorrow.
     */
    private boolean beforeUniverseBuildTime() {
        String configured = props.getUniverseBuildTime();
        if (configured == null || configured.isBlank()) return false;
        try {
            return LocalTime.now(IST).isBefore(LocalTime.parse(configured.trim()));
        } catch (Exception e) {
            logger.error("Bad momentum.universe-build-time '{}', building as soon as possible",
                    configured, e);
            return false;
        }
    }

    private boolean pastTradingWindow() {
        try {
            return LocalTime.now(IST).isAfter(LocalTime.parse(props.getTradeToTime()));
        } catch (Exception e) {
            // A malformed trade-to-time should not turn into an infinite retry loop.
            logger.error("Bad momentum.trade-to-time '{}'", props.getTradeToTime(), e);
            return true;
        }
    }

    private List<Instrument> buildUniverse() throws IOException, KiteException {
        List<Instrument> all = instrumentsForExchange();
        Map<String, Instrument> bySymbol = new LinkedHashMap<>();
        for (Instrument inst : all) {
            if (!props.getExchange().equals(inst.exchange)) continue;
            bySymbol.putIfAbsent(inst.tradingsymbol, inst);
        }

        List<String> explicit = props.getSymbols();
        if (explicit != null && !explicit.isEmpty()) {
            List<Instrument> picked = new ArrayList<>();
            for (String raw : explicit) {
                String symbol = raw.trim().toUpperCase(Locale.ROOT);
                if (symbol.isEmpty()) continue;
                Instrument inst = bySymbol.get(symbol);
                if (inst == null) {
                    logger.warn("Momentum universe: symbol {} not found on {}", symbol, props.getExchange());
                    continue;
                }
                picked.add(inst);
                if (picked.size() >= props.getMaxSymbols()) break;
            }
            return picked;
        }

        Set<String> allowedSegments = props.getAllowedSegments().stream()
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .collect(Collectors.toSet());

        List<Instrument> candidates = all.stream()
                .filter(i -> props.getExchange().equals(i.exchange))
                .filter(i -> "EQ".equals(i.instrument_type))
                .filter(i -> i.segment != null && allowedSegments.contains(i.segment.toUpperCase(Locale.ROOT)))
                .sorted(Comparator.comparing(i -> i.tradingsymbol))
                .collect(Collectors.toList());

        // Screens against the live book: price band plus bid/ask spread.
        return universeBuilder.build(candidates);
    }

    /**
     * The exchange dump is a multi-megabyte download and does not change during the day,
     * so it is fetched once and reused across retries.
     */
    private List<Instrument> instrumentsForExchange() throws IOException, KiteException {
        List<Instrument> cached = instrumentCache;
        LocalDate today = LocalDate.now(IST);
        if (cached != null && today.equals(instrumentCacheDate)) {
            return cached;
        }
        List<Instrument> fetched = kiteConnect.getInstruments(props.getExchange());
        instrumentCache = fetched;
        instrumentCacheDate = today;
        logger.info("Fetched {} {} instruments", fetched.size(), props.getExchange());
        return fetched;
    }

    private void subscribe(List<Instrument> universe) {
        for (Instrument inst : universe) {
            tokenToSymbol.put(inst.instrument_token, inst.tradingsymbol);
            orderExecutor.registerSymbol(inst.instrument_token, inst.exchange, inst.tradingsymbol, inst.tick_size);
        }
        int batch = Math.max(1, props.getSubscribeBatchSize());
        ArrayList<Long> chunk = new ArrayList<>(batch);
        for (Instrument inst : universe) {
            chunk.add(inst.instrument_token);
            if (chunk.size() == batch) {
                tickerManager.subscribeTokenFull(new ArrayList<>(chunk));
                chunk.clear();
            }
        }
        if (!chunk.isEmpty()) {
            tickerManager.subscribeTokenFull(new ArrayList<>(chunk));
        }
    }

    /** Heartbeat so a queue backing up or ticks going missing is visible in the logs. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void logStats() {
        if (!aggregator.isRunning()) return;
        logger.info("Momentum aggregator: {}", aggregator.statsLine());
        logger.info("Momentum executor: {}", orderExecutor.statsLine());
        // Both are emitted before the reset, so they describe the interval just ended.
        // Each returns immediately unless its transport is the configured one.
        metricsPublisher.publish();
        cloudWatchPublisher.publish();
        aggregator.rollMetricsWindow();
    }

    /**
     * Drops an instrument once its single trade for the day has finished: out of the
     * universe, off the websocket, and its candle state released.
     *
     * Only ever called after the trade reaches a terminal state. Unsubscribing at signal
     * time would have been cheaper but would have cut off the ticks the entry needs to
     * fill and the stop needs to trail against.
     */
    private void releaseInstrument(long token) {
        String symbol = tokenToSymbol.remove(token);
        aggregator.forgetToken(token);
        try {
            tickerManager.unsubscribeToken(new ArrayList<>(List.of(token)), true);
        } catch (Exception e) {
            logger.error("Failed to unsubscribe {} ({}) after its trade finished", symbol, token, e);
            return;
        }
        logger.info("Released {} after its trade for the day; {} instruments still tracked",
                symbol == null ? token : symbol, tokenToSymbol.size());
    }

    public String symbolFor(long token) {
        return tokenToSymbol.get(token);
    }

    public Map<Long, String> universe() {
        return tokenToSymbol;
    }

    public boolean isStarted() {
        return started.get();
    }

    /** True once the warm-up after subscription has elapsed and signals are being acted on. */
    public boolean isArmed() {
        long armedAt = signalsArmedAtMs;
        return armedAt > 0 && System.currentTimeMillis() >= armedAt;
    }

    public long getSignalsArmedAtMs() {
        return signalsArmedAtMs;
    }

    public long getSuppressedDuringWarmup() {
        return suppressedDuringWarmup.sum();
    }
}
