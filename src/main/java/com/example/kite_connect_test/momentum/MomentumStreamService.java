package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Instrument;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Wires the pieces together: builds the universe, subscribes it in full mode, and
 * routes signals from the aggregator into the order executor.
 *
 * Starts itself once the first websocket connection is up, since subscribing before
 * that would just queue frames against a dead socket.
 */
@Service
public class MomentumStreamService {

    private static final Logger logger = LoggerFactory.getLogger(MomentumStreamService.class);

    private final MomentumProperties props;
    private final TickerManager tickerManager;
    private final MomentumAggregator aggregator;
    private final MomentumOrderExecutor orderExecutor;
    private final KiteConnect kiteConnect;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Map<Long, String> tokenToSymbol = new ConcurrentHashMap<>();
    private final long applicationStartMs = System.currentTimeMillis();
    private final ScheduledExecutorService starter = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "momentum-starter");
        t.setDaemon(true);
        return t;
    });

    public MomentumStreamService(MomentumProperties props,
                                 TickerManager tickerManager,
                                 MomentumAggregator aggregator,
                                 MomentumOrderExecutor orderExecutor,
                                 KiteConnect kiteConnect) {
        this.props = props;
        this.tickerManager = tickerManager;
        this.aggregator = aggregator;
        this.orderExecutor = orderExecutor;
        this.kiteConnect = kiteConnect;
    }

    @PostConstruct
    void register() {
        if (!props.isEnabled()) {
            logger.info("Momentum scanner disabled (momentum.enabled=false)");
            return;
        }
        aggregator.setSignalSink(orderExecutor::submit);
        tickerManager.addOnConnectedTask(this::scheduleStart);
    }

    /**
     * The scanner needs two things before it can do anything: the configured delay since
     * application startup must have elapsed, and the websocket must be up. This runs on
     * connect and waits out whatever is left of the delay.
     *
     * If login happens later than the delay (the usual case, since the access token
     * arrives by hand), the remaining wait is zero and the scanner starts immediately.
     */
    private void scheduleStart() {
        long elapsed = System.currentTimeMillis() - applicationStartMs;
        long remaining = props.getStartDelaySeconds() * 1000L - elapsed;
        if (remaining <= 0) {
            logger.info("Momentum start delay of {}s already elapsed since startup, starting now",
                    props.getStartDelaySeconds());
            start();
            return;
        }
        logger.info("Momentum scanner will start in {} seconds ({}s after application startup)",
                remaining / 1000, props.getStartDelaySeconds());
        starter.schedule(this::start, remaining, TimeUnit.MILLISECONDS);
    }

    /** Idempotent; safe to call from the scheduler and from the REST endpoint. */
    public synchronized void start() {
        if (!started.compareAndSet(false, true)) {
            logger.info("Momentum scanner already started");
            return;
        }
        try {
            aggregator.start();
            orderExecutor.start();
            List<Instrument> universe = buildUniverse();
            if (universe.isEmpty()) {
                logger.error("Momentum universe resolved to zero instruments; nothing subscribed");
                return;
            }
            subscribe(universe);
            logger.info("Momentum scanner live on {} instruments across {} websocket connection(s)",
                    universe.size(), tickerManager.getConnectionCount());
        } catch (Exception | KiteException e) {
            started.set(false);
            logger.error("Failed to start momentum scanner", e);
        }
    }

    private List<Instrument> buildUniverse() throws IOException, KiteException {
        List<Instrument> all = kiteConnect.getInstruments(props.getExchange());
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

        List<Instrument> auto = all.stream()
                .filter(i -> props.getExchange().equals(i.exchange))
                .filter(i -> "EQ".equals(i.instrument_type))
                .filter(i -> i.segment != null && allowedSegments.contains(i.segment.toUpperCase(Locale.ROOT)))
                .sorted(Comparator.comparing(i -> i.tradingsymbol))
                .collect(Collectors.toList());

        if (auto.size() > props.getMaxSymbols()) {
            logger.warn("momentum.symbols is empty, so the universe was truncated alphabetically from {} to {} "
                            + "{} instruments. That is not a liquidity ranking -- set momentum.symbols explicitly "
                            + "to the names you actually want to trade.",
                    auto.size(), props.getMaxSymbols(), props.getExchange());
            auto = auto.subList(0, props.getMaxSymbols());
        }
        return auto;
    }

    private void subscribe(List<Instrument> universe) {
        for (Instrument inst : universe) {
            tokenToSymbol.put(inst.instrument_token, inst.tradingsymbol);
            orderExecutor.registerSymbol(inst.instrument_token, inst.exchange, inst.tradingsymbol);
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
}
