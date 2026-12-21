package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.momentum.MomentumPosition.Status;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.HistoricalData;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.Quote;
import com.zerodhatech.models.Tick;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 15-second momentum strategy on NSE cash stocks.
 *
 * <pre>
 *  Kite WebSocket thread ──publish──► Disruptor ring buffer (preallocated, lock-free)
 *                                         │  every handler sees every slot and keeps only its shard
 *                       ┌─────────────────┼─────────────────┐
 *                    shard 0           shard 1    ...    shard N-1      (one thread each)
 *                  PriceWindow per stock: 0.8% move inside 15 s?  trailing stop for open trades
 *                       └────────── signal / stop change ───┘
 *                                         ▼
 *                         OrderDispatcher: priority queue + 8/s rate limit
 *                         STOP before EXIT before ENTRY, stale entries dropped
 *                                         ▼
 *                                 Kite REST (4 worker threads)
 * </pre>
 *
 * <p>The WebSocket thread only copies three numbers into the ring and returns, so it is never
 * held up by strategy work. The ring never drops a tick: if it were ever full the publisher
 * would wait for a free slot (back-pressure), and with 65,536 slots against roughly a thousand
 * ticks a second that needs the consumers to stall for about a minute. Each stock always lands
 * on the same shard, so its window and its open trade are only ever touched by one thread.</p>
 *
 * <p>Paper mode (the default) runs the same signals, sizing and trailing, but fills entries at
 * the signal price and stops at their trigger price, and sends nothing to Kite.</p>
 */
@Service
public class MomentumEngine implements TickListener {

    private static final Logger logger = LoggerFactory.getLogger(MomentumEngine.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int QUOTE_BATCH = 500;       // Kite's limit per /quote call
    private static final int SUBSCRIBE_BATCH = 500;
    private static final int MAX_EXIT_REPRICES = 5;

    private final MomentumProperties props;
    private final TickerManager tickerManager;
    private final KiteConnect kiteConnect;
    private final MomentumBroker broker;
    private final MomentumJournal journal;
    private final LongSupplier clock;

    private final Map<Long, MomentumSymbol> universe = new ConcurrentHashMap<>();
    /** Rupees each watched stock had traded by the pick (volume x average price), for the trades CSV. */
    private final Map<Long, Double> tradedAtPick = new ConcurrentHashMap<>();
    private final Map<Long, MomentumPosition> openByToken = new ConcurrentHashMap<>();
    private final Map<String, MomentumPosition> byOrderId = new ConcurrentHashMap<>();
    private final Map<String, Order> orphanUpdates = new ConcurrentHashMap<>();
    private final Map<String, Long> orphanSeenAt = new ConcurrentHashMap<>();
    private final List<MomentumPosition> positions = new CopyOnWriteArrayList<>();
    private final Map<Long, Integer> entriesPerSymbol = new ConcurrentHashMap<>();
    private final Set<Long> blockedForDay = ConcurrentHashMap.newKeySet();
    private final AtomicLong idSeq = new AtomicLong();
    private final MomentumStats stats = new MomentumStats();
    /** Arrival time of each stock's latest tick, written by the WebSocket thread, read by the silent-stock scan. */
    private final Map<Long, AtomicLong> lastTickAt = new ConcurrentHashMap<>();
    private final Set<Long> silent = ConcurrentHashMap.newKeySet();
    /** Stocks another strategy had already subscribed when momentum picked them; momentum never unsubscribes these. */
    private final Set<Long> sharedTokens = ConcurrentHashMap.newKeySet();
    private volatile long lastHeartbeatAt = 0;
    private volatile long lastSilentScanAt = 0;
    private final AtomicLong lastBackPressureWarn = new AtomicLong();

    private int openCount = 0;          // guarded by this
    private int tradesToday = 0;        // guarded by this
    private int liveTradesToday = 0;    // guarded by this
    private double realisedPnl = 0;     // guarded by this
    private double liveRealisedPnl = 0; // guarded by this
    /** Real trades hit the daily loss limit; paper trades go on (see paperIgnoresTradeLimits). */
    private volatile boolean liveLossLimitHit = false;
    // paper trades go on past the daily loss limit, but those taken after it are kept apart for review
    private double paperRealisedPnl = 0;          // guarded by this
    private volatile long paperLossLimitHitAt = 0; // 0 until paper losses reach the limit
    private double pnlBeforeLossLimit = 0;        // guarded by this: trades taken before the limit
    private double pnlAfterLossLimit = 0;         // guarded by this: trades taken after it
    private double tightRealisedPnl = 0;          // guarded by this: the tight-stop companion trades
    private int tradesAfterLossLimit = 0;         // guarded by this
    private volatile boolean paused = false;
    private volatile String pauseReason = "";
    private volatile boolean squaredOff = false;
    private volatile boolean universeLoaded = false;
    private final java.util.concurrent.atomic.AtomicBoolean universeLoading = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long lastUniverseAttemptAt = 0;
    /** True once live trading has been on today, so order updates for live trades are still handled after a switch back to paper. */
    private volatile boolean liveUsed = false;

    private int shardCount;
    private Disruptor<TickEvent> disruptor;
    private RingBuffer<TickEvent> ring;
    private OrderDispatcher dispatcher;
    private ScheduledExecutorService scheduler;
    /** Closes the signal candles at every candle boundary; its own thread so housekeeping can never delay it. */
    private ScheduledExecutorService candleTimer;

    /** Listing-day check per stock: true = has a daily candle before today, false = listed today. Absent = not checked yet. */
    private final Map<Long, Boolean> listedBefore = new ConcurrentHashMap<>();
    private final Object historyGate = new Object();
    private long lastHistoryCallAt = 0;   // guarded by historyGate

    @Autowired
    public MomentumEngine(MomentumProperties props, TickerManager tickerManager, KiteConnect kiteConnect,
                          MomentumBroker broker, MomentumJournal journal) {
        this(props, tickerManager, kiteConnect, broker, journal, System::currentTimeMillis);
    }

    MomentumEngine(MomentumProperties props, TickerManager tickerManager, KiteConnect kiteConnect,
                   MomentumBroker broker, MomentumJournal journal, LongSupplier clockMillis) {
        this.props = props;
        this.tickerManager = tickerManager;
        this.kiteConnect = kiteConnect;
        this.broker = new LoggingBroker(broker, stats, clockMillis);
        this.journal = journal;
        this.clock = clockMillis;
        this.liveUsed = props.isLive();
    }

    // ------------------------------------------------------------------ lifecycle

    @PostConstruct
    public void start() {
        if (!props.isEnabled()) {
            logger.info("Momentum strategy is disabled (momentum.enabled=false).");
            return;
        }
        shardCount = props.getShards() > 0 ? props.getShards() : Math.max(1, Runtime.getRuntime().availableProcessors());
        // the candle timer publishes too, so the ring then has two producers
        disruptor = new Disruptor<>(TickEvent::new, props.getRingBufferSize(),
                OrderDispatcher.named("momentum-shard-"),
                props.isSignalOnCandleClose() ? ProducerType.MULTI : ProducerType.SINGLE, new BlockingWaitStrategy());
        @SuppressWarnings("unchecked")
        EventHandler<TickEvent>[] handlers = new EventHandler[shardCount];
        for (int i = 0; i < shardCount; i++) handlers[i] = new ShardHandler(i);
        disruptor.handleEventsWith(handlers);
        ring = disruptor.start();

        dispatcher = new OrderDispatcher(
                new OrderRateLimiter(props.getOrdersPerSecond(), props.getOrdersPerMinute(), clock),
                props.getOrderThreads(), clock, stats);
        scheduler = Executors.newSingleThreadScheduledExecutor(OrderDispatcher.named("momentum-timer-"));
        scheduler.scheduleAtFixedRate(this::housekeeping, 1, 1, TimeUnit.SECONDS);
        if (props.isSignalOnCandleClose()) {
            candleTimer = Executors.newSingleThreadScheduledExecutor(OrderDispatcher.named("momentum-candles-"));
            scheduleNextCandleClose();
        }

        tickerManager.addRawTickConsumer(this::publish);
        // the stocks are picked at the selection time (09:55) from how much each has traded; housekeeping starts it
        tickerManager.addConnectedListener(this::maybeLoadUniverse);
        tickerManager.addListener(this);
        logger.info("Momentum strategy ready: {} mode, {} shards, ring of {} slots, {}% {} {}s, {}, stop {}% then {}% behind each {}% step, tight paper stop {}%",
                props.isLive() ? "LIVE" : "PAPER", shardCount, props.getRingBufferSize(), props.getMovePct(),
                props.isSignalOnCandleClose() ? "open-to-close in each finished" : "inside a rolling",
                props.getWindowSeconds(),
                props.isSignalOnCandleClose() && props.isEntryOnBreakout()
                        ? "entry waits up to " + props.getBreakoutWaitSeconds() + "s for the candle's high or low"
                        : "entry at once",
                props.getInitialStopPct(), props.getTrailLagPct(), props.getTrailStepPct(),
                props.getTightInitialStopPct());
    }

    @PreDestroy
    public void stop() {
        if (disruptor != null) disruptor.halt();
        if (dispatcher != null) dispatcher.close();
        if (scheduler != null) scheduler.shutdownNow();
        if (candleTimer != null) candleTimer.shutdownNow();
    }

    /** For tests: stop everything, including the journal, so its files are closed. */
    void stopAll() {
        stop();
        journal.close();
    }

    // ------------------------------------------------------------------ universe

    /** Starts the universe load once the selection time has passed and the WebSocket is up; retries a failure after a minute. */
    private void maybeLoadUniverse() {
        if (universeLoaded || nowIst().isBefore(props.getSelectionTime()) || !wsConnected()) return;
        if (clock.getAsLong() - lastUniverseAttemptAt < 60_000) return;
        if (!universeLoading.compareAndSet(false, true)) return;
        lastUniverseAttemptAt = clock.getAsLong();
        new Thread(this::loadUniverseSafely, "momentum-universe").start();
    }

    private void loadUniverseSafely() {
        try {
            loadUniverse();
        } catch (Throwable e) {
            logger.error("Could not load the momentum universe; trying again in a minute.", e);
        } finally {
            universeLoading.set(false);
        }
    }

    /**
     * NSE EQ stocks whose previous close is inside the band and that have traded at least
     * momentum.min-traded-value rupees so far today, then one WebSocket subscription for all.
     */
    void loadUniverse() throws Exception, KiteException {
        if (universeLoaded) return;
        long t0 = clock.getAsLong();
        List<Instrument> nse = kiteConnect.getInstruments("NSE");
        Map<String, Instrument> candidates = new LinkedHashMap<>();
        int notEq = 0, otherSeries = 0, funds = 0;
        for (Instrument inst : nse) {
            if (MomentumSymbol.isTradableEquity(inst.exchange, inst.segment, inst.instrument_type, inst.tradingsymbol)) {
                if (props.isExcludeFunds() && MomentumSymbol.looksLikeFund(inst.tradingsymbol, inst.name)) {
                    funds++;
                    continue;
                }
                candidates.put("NSE:" + inst.tradingsymbol, inst);
            } else if ("EQ".equals(inst.instrument_type)) {
                otherSeries++;
            } else {
                notEq++;
            }
        }
        logger.info("Momentum universe: {} NSE instruments; {} plain EQ stocks kept, {} ETFs and funds, {} in other series (-BE, -SM, bonds...) and {} non-equity left out; fetching previous close and circuit limits",
                nse.size(), candidates.size(), funds, otherSeries, notEq);
        int noQuote = 0, belowBand = 0, aboveBand = 0, thinVolume = 0, wideSpread = 0, auctionOnly = 0, batchNo = 0;
        // how many in-band stocks traded at least 1, 3, 5 and 10 crore, to choose the floor from real counts
        final double[] floorsCrore = {1, 3, 5, 10};
        int[] atFloor = new int[floorsCrore.length];
        double minTraded = scaledMinTradedValue(nowIst());
        if (minTraded > props.getMinTradedValue()) {
            logger.info("Momentum universe: picking stocks late, at {}, so the traded-value bar is scaled from {} to {} rupees",
                    nowIst().withNano(0), Math.round(props.getMinTradedValue()), Math.round(minTraded));
        }

        List<String> keys = new ArrayList<>(candidates.keySet());
        int nextShard = 0;
        for (int i = 0; i < keys.size(); i += QUOTE_BATCH) {
            String[] batch = keys.subList(i, Math.min(keys.size(), i + QUOTE_BATCH)).toArray(new String[0]);
            long q0 = clock.getAsLong();
            Map<String, Quote> quotes = kiteConnect.getQuote(batch);
            batchNo++;
            noQuote += batch.length - quotes.size();
            for (Map.Entry<String, Quote> e : quotes.entrySet()) {
                Quote q = e.getValue();
                Instrument inst = candidates.get(e.getKey());
                if (inst == null || q == null || q.ohlc == null) { noQuote++; continue; }
                double prevClose = q.ohlc.close;     // Kite's quote ohlc.close is the previous session's close
                if (prevClose < props.getMinPrevClose()) { belowBand++; continue; }
                if (prevClose > props.getMaxPrevClose()) { aboveBand++; continue; }
                double tradedValue = q.volumeTradedToday * q.averagePrice;
                double gap = spreadPct(q);
                for (int f = 0; f < floorsCrore.length; f++) if (tradedValue >= floorsCrore[f] * 1e7) atFloor[f]++;
                if (tradedValue < minTraded) {
                    thinVolume++;
                    journal.universe(inst.tradingsymbol, prevClose, tradedValue, gap, "traded less");
                    if (props.getTraceSymbols().contains(inst.tradingsymbol)) {
                        logger.info("TRACE {}: left out, traded only {} rupees today (needs {})", inst.tradingsymbol,
                                Math.round(tradedValue), Math.round(minTraded));
                    }
                    continue;
                }
                double spread = gap;
                if (Double.isNaN(spread) || spread > props.getMaxSpreadPct()) {
                    wideSpread++;
                    journal.universe(inst.tradingsymbol, prevClose, tradedValue, gap, "wider gap");
                    if (props.getTraceSymbols().contains(inst.tradingsymbol)) {
                        logger.info("TRACE {}: left out, buy-sell gap {}% (allowed {}%)", inst.tradingsymbol,
                                Double.isNaN(spread) ? "n/a" : String.format("%.3f", spread), props.getMaxSpreadPct());
                    }
                    continue;
                }
                if (props.isExcludeAuctionOnly() && tradedOnlyInAuction(q)) {
                    auctionOnly++;
                    journal.universe(inst.tradingsymbol, prevClose, tradedValue, gap, "auction only");
                    logger.info("Momentum universe: leaving out {}: open, high, low and last price are all {}, so it has "
                            + "traded only in a call auction (an IPO on its listing day, or a relisted stock)",
                            inst.tradingsymbol, q.lastPrice);
                    continue;
                }
                MomentumSymbol sym = new MomentumSymbol(inst.instrument_token, inst.tradingsymbol,
                        inst.tick_size, prevClose, q.lowerCircuitLimit, q.upperCircuitLimit, nextShard++ % shardCount);
                universe.put(inst.instrument_token, sym);
                tradedAtPick.put(inst.instrument_token, tradedValue);
                journal.universe(inst.tradingsymbol, prevClose, tradedValue, gap, "watched");
                if (isTraced(sym)) {
                    logger.info("TRACE {}: token {}, prev close {}, circuits {} - {}, tick {}, shard {}", sym.tradingSymbol(),
                            sym.token(), prevClose, sym.lowerCircuit(), sym.upperCircuit(), sym.tickSize(), sym.shard());
                }
            }
            logger.debug("Momentum universe: quote batch {} of {} stocks took {} ms, {} kept so far",
                    batchNo, batch.length, clock.getAsLong() - q0, universe.size());
            Thread.sleep(1100); // quote endpoint allows about one call a second
        }
        logger.info("Momentum universe: {} stocks with previous close between {} and {} that traded at least {} rupees by {} "
                        + "with a buy-sell gap of at most {}%; left out {} below, {} above, {} that traded less, {} with a wider gap, "
                        + "{} that traded only in an auction, {} with no quote",
                universe.size(), props.getMinPrevClose(), props.getMaxPrevClose(), Math.round(minTraded),
                nowIst().withNano(0), props.getMaxSpreadPct(), belowBand, aboveBand, thinVolume, wideSpread, auctionOnly, noQuote);
        logger.info("Momentum universe: in the price band, {} stocks traded at least 1 crore by now, {} at least 3 crore, "
                + "{} at least 5 crore and {} at least 10 crore (before the buy-sell gap check)", atFloor[0], atFloor[1], atFloor[2], atFloor[3]);
        long now0 = clock.getAsLong();
        for (Long token : universe.keySet()) lastTickAt.put(token, new AtomicLong(now0));
        List<Long> tokens = new ArrayList<>(universe.keySet());
        for (Long token : tokens) {
            if (tickerManager.isSubscribed(token)) sharedTokens.add(token);
        }
        boolean full = "full".equalsIgnoreCase(props.getTickMode());
        for (int i = 0; i < tokens.size(); i += SUBSCRIBE_BATCH) {
            ArrayList<Long> chunk = new ArrayList<>(tokens.subList(i, Math.min(tokens.size(), i + SUBSCRIBE_BATCH)));
            if (full) tickerManager.subscribeTokenFull(chunk);
            else tickerManager.subscribeToken(chunk);
        }
        int[] perShard = new int[shardCount];
        for (MomentumSymbol m : universe.values()) perShard[m.shard()]++;
        universeLoaded = true;
        logger.info("Momentum universe: subscribed {} stocks in {} mode across {} shards {} in {} ms",
                universe.size(), full ? "FULL" : "LTP", shardCount, Arrays.toString(perShard), clock.getAsLong() - t0);
        if (!full) {
            logger.info("Momentum: LTP mode carries no exchange timestamp, so late ticks cannot be measured (set momentum.tick-mode=full)");
        }
        if (universe.size() > 2500) {
            logger.warn("Momentum universe uses {} of the 3,000 instruments one Kite WebSocket allows", universe.size());
        }
        if (props.isExcludeListingDay() && kiteConnect != null) {
            Thread t = new Thread(this::checkListingDays, "momentum-listing-check");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Open, high, low and last price all equal, with volume traded: only a call auction has matched so far today. */
    static boolean tradedOnlyInAuction(Quote q) {
        if (q.ohlc == null || q.volumeTradedToday <= 0 || q.lastPrice <= 0) return false;
        return q.ohlc.open == q.ohlc.high && q.ohlc.high == q.ohlc.low && q.ohlc.low == q.lastPrice;
    }

    // ------------------------------------------------------------------ listing day

    /** Background pass over every picked stock, a few a second, right after the selection. */
    private void checkListingDays() {
        long t0 = clock.getAsLong();
        int checked = 0, listedToday = 0, failed = 0;
        for (Long token : new ArrayList<>(universe.keySet())) {
            if (Thread.currentThread().isInterrupted() || squaredOff) return;
            if (listedBefore.containsKey(token) || !universe.containsKey(token)) continue;
            Boolean before = listedBeforeToday(token);
            checked++;
            if (before == null) failed++;
            else if (!before) listedToday++;
        }
        logger.info("Momentum listing check: {} stocks checked in {} s; {} listed today and were dropped, {} could not be checked",
                checked, (clock.getAsLong() - t0) / 1000, listedToday, failed);
    }

    /**
     * True if Kite's daily history has a candle for the stock before today, false if it listed today
     * (the stock is then dropped for the day), null if the history could not be read. The answer is
     * kept for the day, so each stock costs at most one history call.
     */
    Boolean listedBeforeToday(long token) {
        Boolean known = listedBefore.get(token);
        if (known != null) return known;
        MomentumSymbol sym = universe.get(token);
        if (sym == null || kiteConnect == null) return null;
        java.time.ZonedDateTime now = Instant.ofEpochMilli(clock.getAsLong()).atZone(IST);
        HistoricalData h;
        try {
            synchronized (historyGate) {   // Kite allows 3 history calls a second, shared with the Nifty strategy
                long wait = lastHistoryCallAt + props.getHistoryCallGapMillis() - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
                lastHistoryCallAt = System.currentTimeMillis();
            }
            h = kiteConnect.getHistoricalData(Date.from(now.minusDays(props.getListingLookbackDays()).toInstant()),
                    Date.from(now.toInstant()), String.valueOf(token), "day", false, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception | KiteException e) {
            logger.warn("Momentum: could not read the daily history of {} to check its listing day ({}); it stays in",
                    sym.tradingSymbol(), e instanceof KiteException ke ? ke.message : e.getMessage());
            return null;
        }
        if (h == null || h.dataArrayList == null) {
            logger.warn("Momentum: no daily history came back for {}; it stays in", sym.tradingSymbol());
            return null;
        }
        String today = now.toLocalDate().toString();
        boolean before = false;
        for (HistoricalData c : h.dataArrayList) {
            if (c.timeStamp != null && c.timeStamp.length() >= 10 && c.timeStamp.substring(0, 10).compareTo(today) < 0) {
                before = true;
                break;
            }
        }
        listedBefore.put(token, before);
        if (!before) dropListedToday(sym);
        return before;
    }

    /** A stock that listed today is left out for the day, like a silent one. */
    private void dropListedToday(MomentumSymbol sym) {
        long token = sym.token();
        blockedForDay.add(token);
        universe.remove(token);   // first, so closing the trade below does not unsubscribe it a second time
        lastTickAt.remove(token);
        silent.remove(token);
        MomentumPosition pos = openByToken.get(token);
        if (pos != null) {
            logger.info("Momentum {}: closing {} because it listed today", pos.id, sym.tradingSymbol());
            exit(pos, "listed today");
        }
        unsubscribeOwn(List.of(token), sym.tradingSymbol());
        logger.info("Momentum: {} has no daily candle before today, so it listed today; dropped for the day", sym.tradingSymbol());
    }

    /** Unsubscribe stocks momentum subscribed, leaving alone any that another strategy was already watching. */
    private void unsubscribeOwn(List<Long> tokens, String what) {
        if (tickerManager == null) return;
        ArrayList<Long> own = new ArrayList<>();
        for (Long t : tokens) {
            if (!sharedTokens.contains(t)) own.add(t);
        }
        if (own.isEmpty()) return;
        try {
            tickerManager.unsubscribeToken(own, true);
        } catch (Exception e) {
            logger.warn("Momentum: could not unsubscribe {} ({})", what, e.getMessage());
        }
    }

    /**
     * Once a stock has used its entries for the day and its trade is closed, or its entry was dropped,
     * stop watching it: it is removed from the universe and unsubscribed (off the tick thread).
     */
    private void doneForDay(MomentumPosition pos) {
        if (!props.isUnsubscribeAfterTrade()) return;
        MomentumSymbol sym = pos.symbol;
        long token = sym.token();
        if (entriesPerSymbol.getOrDefault(token, 0) < props.getMaxEntriesPerSymbol()) return;
        if (openByToken.containsKey(token)) return;
        if (universe.remove(token) == null) return;
        blockedForDay.add(token);
        lastTickAt.remove(token);
        silent.remove(token);
        logger.info("Momentum: {} is done for the day after {}; unsubscribed, {} stocks still watched",
                sym.tradingSymbol(), pos.id, universe.size());
        Runnable unsubscribe = () -> unsubscribeOwn(List.of(token), sym.tradingSymbol());
        try {
            if (scheduler != null) scheduler.execute(unsubscribe);
            else unsubscribe.run();
        } catch (RejectedExecutionException e) {
            unsubscribe.run();
        }
    }

    /**
     * The bar is set for the selection time (09:55, 40 minutes after the 09:15 open). If the app
     * picks stocks later, say after a restart at 13:00, every stock has had more time to trade, so
     * the bar grows in step with the minutes since the open to stay just as strict.
     */
    double scaledMinTradedValue(LocalTime at) {
        LocalTime open = LocalTime.of(9, 15);
        long base = java.time.Duration.between(open, props.getSelectionTime()).toMinutes();
        long now = java.time.Duration.between(open, at).toMinutes();
        if (base <= 0 || now <= base) return props.getMinTradedValue();
        return props.getMinTradedValue() * now / base;
    }

    private static double spreadPct(Quote q) {
        if (q.depth == null || q.depth.buy == null || q.depth.sell == null
                || q.depth.buy.isEmpty() || q.depth.sell.isEmpty()) return Double.NaN;
        return MomentumSymbol.spreadPct(q.depth.buy.get(0).getPrice(), q.depth.sell.get(0).getPrice());
    }

    /** Best buy and sell prices and the top-5 quantity of each side, from a full-mode tick. */
    private static void copyDepth(Tick t, TickEvent ev) {
        Map<String, ArrayList<Depth>> depth = t.getMarketDepth();
        if (depth == null) return;
        List<Depth> buy = depth.get("buy"), sell = depth.get("sell");
        double bid = 0, ask = 0;
        long bidQty = 0, askQty = 0;
        if (buy != null) {
            for (int i = 0; i < buy.size() && i < 5; i++) {
                Depth d = buy.get(i);
                if (d == null || d.getQuantity() <= 0) continue;
                if (bid == 0) bid = d.getPrice();
                bidQty += d.getQuantity();
            }
        }
        if (sell != null) {
            for (int i = 0; i < sell.size() && i < 5; i++) {
                Depth d = sell.get(i);
                if (d == null || d.getQuantity() <= 0) continue;
                if (ask == 0) ask = d.getPrice();
                askQty += d.getQuantity();
            }
        }
        ev.setDepth(bid, ask, bidQty, askQty);
    }

    /** For tests: add stocks without calling Kite. */
    void addToUniverse(MomentumSymbol s) {
        universe.put(s.token(), s);
    }

    // ------------------------------------------------------------------ tick path

    /** Runs on the Kite WebSocket thread: copy and return. */
    void publish(List<Tick> ticks) {
        if (ring == null) return;
        long now = clock.getAsLong();
        int ours = 0;
        for (Tick t : ticks) {
            MomentumSymbol s = universe.get(t.getInstrumentToken());
            if (s == null) continue;   // an index or option of the other strategies
            Date exch = t.getTickTimestamp();
            if (exch == null) exch = t.getLastTradedTime();
            long seq = ring.next();   // waits for a free slot rather than dropping
            try {
                TickEvent ev = ring.get(seq);
                ev.set(s.token(), t.getLastTradedPrice(), now, exch == null ? 0 : exch.getTime(),
                        t.getVolumeTradedToday(), s.shard());
                copyDepth(t, ev);
            } finally {
                ring.publish(seq);
            }
            AtomicLong seen = lastTickAt.get(s.token());
            if (seen != null) seen.set(now);
            ours++;
        }
        if (ours == 0) return;
        stats.ticksReceived.add(ours);
        stats.intervalReceived.add(ours);
        stats.frames.increment();
        stats.intervalFrames.increment();
        MomentumStats.max(stats.intervalMaxFrameSize, ours);
        long publishMillis = clock.getAsLong() - now;
        if (publishMillis > 100) {
            logger.warn("Momentum: putting {} ticks on the ring took {} ms (the ring was full, shards are behind)", ours, publishMillis);
        }
        long free = ring.remainingCapacity();
        if (free < ring.getBufferSize() / 10 && now - lastBackPressureWarn.get() > 10_000) {
            lastBackPressureWarn.set(now);
            logger.warn("Momentum ring buffer is {}% full; shards are falling behind",
                    100 - free * 100 / ring.getBufferSize());
        }
    }

    /** Everything a shard keeps per stock. Only its shard thread touches it. */
    private final class SymbolState {
        final MomentumSymbol sym;
        final PriceWindow window;
        final CandleBuilder candle;
        /** The candle the signal is read from (windowSeconds long), when signalOnCandleClose is on. */
        final CandleBuilder signalCandle;
        /** Volumes of the last signal candles, for the volume check; null when it is off. */
        final VolumeHistory volumes;
        final boolean traced;
        long lastExchangeAt;
        long lastArrivalAt;
        double lastPrice;
        long lastLateLogAt = Long.MIN_VALUE / 2;
        long lastNearMissAt = Long.MIN_VALUE / 2;
        long ticks;
        long lastVolume;
        /** Order book from the latest full-mode tick; depthSeen stays false in modes that carry none. */
        boolean depthSeen;
        double bestBid, bestAsk;
        long bidQty5, askQty5;

        SymbolState(MomentumSymbol sym) {
            this.sym = sym;
            this.window = new PriceWindow(props.getWindowSeconds() * 1000L, props.getMovePct());
            this.candle = props.getCandleSeconds() > 0 ? new CandleBuilder(props.getCandleSeconds() * 1000L) : null;
            this.signalCandle = props.isSignalOnCandleClose() ? new CandleBuilder(props.getWindowSeconds() * 1000L) : null;
            this.volumes = signalCandle != null && volumeCheckOn()
                    ? new VolumeHistory(props.getWindowSeconds() * 1000L, props.getVolumeLookbackCandles()) : null;
            this.traced = isTraced(sym);
        }
    }

    private final class ShardHandler implements EventHandler<TickEvent> {
        private final int shard;
        private final Map<Long, SymbolState> states = new HashMap<>();

        ShardHandler(int shard) {
            this.shard = shard;
        }

        @Override
        public void onEvent(TickEvent e, long sequence, boolean endOfBatch) {
            if (e.shard != shard) return;
            if (e.closeCandles) {
                try {
                    closeEndedCandles(states, e.closeCandlesAt, clock.getAsLong());
                } catch (Throwable ex) {
                    logger.error("Momentum shard {} failed while closing candles", shard, ex);
                }
                return;
            }
            stats.ticksHandled.increment();
            stats.intervalHandled.increment();
            long lag = clock.getAsLong() - e.receivedAtMillis;
            MomentumStats.max(stats.intervalMaxQueueLag, lag);
            if (lag > props.getQueueLagWarnMillis()) {
                logger.warn("Momentum shard {}: tick for token {} waited {} ms in the ring before it was handled", shard, e.token, lag);
            }
            try {
                onTick(states, e.token, e.ltp, e.receivedAtMillis, e.exchangeAtMillis, e.volume,
                        e.bestBid, e.bestAsk, e.bidQty5, e.askQty5);
            } catch (Throwable ex) {
                logger.error("Momentum shard {} failed on token {}", shard, e.token, ex);
            }
        }
    }

    /** Synchronous tick handling for tests; production ticks come through the ring. */
    private final Map<Long, SymbolState> testStates = new HashMap<>();

    void onTickForTest(long token, double ltp, long atMillis) {
        onTick(testStates, token, ltp, atMillis, 0, 0, 0, 0, 0, 0);
    }

    void onTickForTest(long token, double ltp, long atMillis, long exchangeAtMillis, long volume) {
        onTick(testStates, token, ltp, atMillis, exchangeAtMillis, volume, 0, 0, 0, 0);
    }

    void onTickForTest(long token, double ltp, long atMillis, long exchangeAtMillis, long volume,
                       double bestBid, double bestAsk, long bidQty5, long askQty5) {
        onTick(testStates, token, ltp, atMillis, exchangeAtMillis, volume, bestBid, bestAsk, bidQty5, askQty5);
    }

    /** For tests: the traded value a stock had at the pick. */
    void setTradedAtPickForTest(long token, double rupees) {
        tradedAtPick.put(token, rupees);
    }

    /** What the candle timer does at a boundary, run synchronously for tests. */
    void closeCandlesForTest(long cutoffMillis) {
        closeEndedCandles(testStates, cutoffMillis, clock.getAsLong());
    }

    // ------------------------------------------------------------------ signal candles

    /** Wakes up just after each candle boundary (grace included) and asks every shard to close its ended candles. */
    private void scheduleNextCandleClose() {
        long len = props.getWindowSeconds() * 1000L;
        long now = clock.getAsLong();
        long nextBoundary = now - Math.floorMod(now, len) + len;
        long grace = props.getCandleCloseGraceMillis();
        // the grace of the boundary just passed may not have run out yet
        long boundary = nextBoundary - len + grace > now ? nextBoundary - len : nextBoundary;
        long fireAt = boundary + grace;
        candleTimer.schedule(() -> {
            try {
                publishCandleClose(boundary);
            } catch (Throwable ex) {
                logger.error("Momentum: could not ask the shards to close candles", ex);
            } finally {
                if (!candleTimer.isShutdown()) scheduleNextCandleClose();
            }
        }, Math.max(0, fireAt - now), TimeUnit.MILLISECONDS);
    }

    private void publishCandleClose(long cutoffMillis) {
        if (ring == null || !universeLoaded) return;
        long now = clock.getAsLong();
        for (int i = 0; i < shardCount; i++) {
            long seq = ring.next();
            try {
                ring.get(seq).setCloseCandles(cutoffMillis, now, i);
            } finally {
                ring.publish(seq);
            }
        }
    }

    /** Closes every signal candle of this shard that ended at or before the cutoff and checks it for a signal. */
    private void closeEndedCandles(Map<Long, SymbolState> states, long cutoffMillis, long nowMillis) {
        for (SymbolState st : states.values()) {
            if (st.signalCandle == null || !universe.containsKey(st.sym.token())) continue;
            CandleBuilder.Candle c = st.signalCandle.closeIfEnded(cutoffMillis);
            if (c != null) onSignalCandle(st, c, st.lastPrice, nowMillis);
        }
    }

    /**
     * A finished signal candle: a move of at least movePct from its open to its close is a signal.
     * High and low are not used, and a candle that started before the entry start time is ignored.
     */
    private void onSignalCandle(SymbolState st, CandleBuilder.Candle c, double ltp, long atMillis) {
        long maxVolume = -1;
        if (st.volumes != null) {
            maxVolume = st.volumes.maxBefore(c.startMillis());
            st.volumes.add(c.startMillis(), c.volume());
        }
        if (c.open() <= 0 || ltp <= 0) return;
        double movePct = (c.close() - c.open()) / c.open() * 100;
        double size = Math.abs(movePct);
        if (st.traced) {
            logger.info("TRACE {} signal candle {} O {} H {} L {} C {} ({}%) ticks {}", st.sym.tradingSymbol(),
                    timeIst(c.startMillis()), c.open(), c.high(), c.low(), c.close(), fmt2(movePct), c.ticks());
        }
        if (size >= props.getMovePct()) {
            boolean up = movePct > 0;
            double volumeX = maxVolume > 0 ? (double) c.volume() / maxVolume : Double.NaN;
            MomentumPosition.SignalFacts facts = new MomentumPosition.SignalFacts(c.startMillis(), movePct, c.volume(), volumeX,
                    liquidity(st, up, ltp));
            if (Instant.ofEpochMilli(c.startMillis()).atZone(IST).toLocalTime().isBefore(props.getEntryStart())) {
                logger.debug("Momentum {} {} candle {} started before {}; not used", st.sym.tradingSymbol(), up ? "UP" : "DOWN",
                        timeIst(c.startMillis()), props.getEntryStart());
                // recorded anyway, so signals before the start time can be judged later
                String would = st.volumes != null ? volumeTooLow(c.volume(), maxVolume) : null;
                if (would == null) would = tooThin(facts.liquidity(), up, ltp, props.isEntryOnBreakout() ? (up ? c.high() : c.low()) : 0);
                journalSignal(st.sym, up, ltp, c.open(), "skipped: before " + props.getEntryStart()
                        + (would == null ? " (would have entered)" : " (and " + would + ")"), facts);
                return;
            }
            MomentumPosition pos = openByToken.get(st.sym.token());
            if (pos != null) {
                logger.debug("Momentum {} {} candle while trade {} is open; no new entry", st.sym.tradingSymbol(),
                        up ? "UP" : "DOWN", pos.id);
                return;
            }
            stats.signals.increment();
            if (st.volumes != null) {
                String low = volumeTooLow(c.volume(), maxVolume);
                if (low != null) {
                    logger.info("Momentum {} {} signal skipped: {} ({}s candle from {}, {}%)", st.sym.tradingSymbol(),
                            up ? "UP" : "DOWN", low, props.getWindowSeconds(), timeIst(c.startMillis()), fmt2(movePct));
                    journalSignal(st.sym, up, ltp, c.open(), "skipped: " + low, facts);
                    return;
                }
            }
            logger.info("Momentum SIGNAL {} {}: {}s candle from {} opened {} and closed {} ({}%), high {} low {}, {} ticks, volume {}{}; price now {}",
                    st.sym.tradingSymbol(), up ? "UP" : "DOWN", props.getWindowSeconds(), timeIst(c.startMillis()),
                    c.open(), c.close(), fmt2(movePct), c.high(), c.low(), c.ticks(), c.volume(),
                    maxVolume > 0 ? " (" + fmt2((double) c.volume() / maxVolume) + "x the biggest of the last "
                            + props.getVolumeLookbackCandles() + ")" : "", ltp);
            double breakout = props.isEntryOnBreakout() ? (up ? c.high() : c.low()) : 0;
            String thin = tooThin(facts.liquidity(), up, ltp, breakout);
            if (thin != null) {
                logger.info("Momentum {} {} signal skipped: {}", st.sym.tradingSymbol(), up ? "UP" : "DOWN", thin);
                journalSignal(st.sym, up, ltp, c.open(), "skipped: " + thin, facts);
                return;
            }
            onSignal(st.sym, up, ltp, c.open(), atMillis, breakout, facts);
        } else if (props.getNearMissFraction() > 0 && size >= props.getMovePct() * props.getNearMissFraction()) {
            stats.nearMisses.increment();
            logger.debug("Momentum near miss {}: {}s candle from {} moved {}% open to close (needs {}%)", st.sym.tradingSymbol(),
                    props.getWindowSeconds(), timeIst(c.startMillis()), fmt2(movePct), props.getMovePct());
        }
    }

    /** The stock's order book and traded value right now, from its latest ticks. */
    private MomentumPosition.Liquidity liquidity(SymbolState st, boolean up, double ltp) {
        double spread = st.depthSeen ? MomentumSymbol.spreadPct(st.bestBid, st.bestAsk) : Double.NaN;
        long depth = st.depthSeen ? (up ? st.askQty5 : st.bidQty5) : -1;
        return new MomentumPosition.Liquidity(spread, depth, tradedAtPick.getOrDefault(st.sym.token(), 0.0),
                st.lastVolume > 0 ? st.lastVolume * ltp : 0);
    }

    /**
     * Null if the order book can take the trade; otherwise why not. With no order book seen yet (LTP or
     * quote mode), nothing is checked.
     */
    String tooThin(MomentumPosition.Liquidity liq, boolean up, double ltp, double breakout) {
        if (liq.depthQty() < 0) return null;
        double maxSpread = props.getSignalMaxSpreadPct();
        if (maxSpread > 0) {
            if (Double.isNaN(liq.spreadPct())) return "one side of the order book is empty";
            if (liq.spreadPct() > maxSpread + 1e-9) {
                return "buy-sell gap " + String.format(Locale.ROOT, "%.3f", liq.spreadPct()) + "% is over " + fmt2(maxSpread) + "%";
            }
        }
        double multiple = props.getSignalDepthMultiple();
        if (multiple > 0) {
            double price = breakout > 0 ? Math.max(ltp, breakout) : ltp;
            long qty = price > 0 ? (long) Math.floor(props.getCapitalPerTrade() / price) : 0;
            if (qty > 0 && liq.depthQty() < multiple * qty) {
                return "top 5 " + (up ? "sell" : "buy") + " orders hold " + liq.depthQty() + ", under " + fmt2(multiple)
                        + "x the trade's " + qty;
            }
        }
        return null;
    }

    /** The volume check needs candle volume, which only Kite's full tick mode carries. */
    private boolean volumeCheckOn() {
        return props.getVolumeMultiple() > 0 && props.getVolumeLookbackCandles() > 0
                && "full".equalsIgnoreCase(props.getTickMode());
    }

    /**
     * Null if the signal candle's volume is at least volumeMultiple times the volume of every one of the
     * volumeLookbackCandles periods before it (so of the biggest); otherwise why not.
     */
    String volumeTooLow(long volume, long maxVolume) {
        int n = props.getVolumeLookbackCandles();
        if (maxVolume < 0) return "volume history under " + n + " candles";
        if (volume >= props.getVolumeMultiple() * maxVolume && volume > 0) return null;
        String times = maxVolume > 0 ? fmt2((double) volume / maxVolume) + "x" : "0";
        return "volume " + volume + " is " + times + " the biggest of the last " + n + " candles ("
                + maxVolume + "), needs " + fmt2(props.getVolumeMultiple()) + "x";
    }

    private void onTick(Map<Long, SymbolState> states, long token, double ltp, long atMillis,
                        long exchangeAtMillis, long volume, double bestBid, double bestAsk, long bidQty5, long askQty5) {
        SymbolState st = states.get(token);
        if (st == null) {
            MomentumSymbol sym = universe.get(token);
            if (sym == null) return;
            st = new SymbolState(sym);
            states.put(token, st);
        }
        checkTickQuality(st, ltp, atMillis, exchangeAtMillis);
        if (volume > st.lastVolume) st.lastVolume = volume;
        // the candle this tick may close ended before it, so it keeps the order book of its own last tick
        double candleBid = st.bestBid, candleAsk = st.bestAsk;
        long candleBidQty = st.bidQty5, candleAskQty = st.askQty5;
        if (bestBid > 0 || bestAsk > 0 || bidQty5 > 0 || askQty5 > 0) {
            st.depthSeen = true;
            st.bestBid = bestBid;
            st.bestAsk = bestAsk;
            st.bidQty5 = bidQty5;
            st.askQty5 = askQty5;
        }

        MomentumPosition pos = openByToken.get(token);
        if (pos != null) {
            if (pos.status == Status.PENDING_ENTRY) checkWaitingEntry(pos, ltp);
            manage(pos, ltp);
        }

        if (st.signalCandle != null) {
            if (st.traced) {
                logger.info("TRACE {} tick #{}: ltp {} exch {} vol {}", st.sym.tradingSymbol(), st.ticks, ltp,
                        exchangeAtMillis == 0 ? "-" : timeIst(exchangeAtMillis), volume);
            }
            // bucketed by exchange time, so a tick that arrives a moment late still lands in its own candle
            CandleBuilder.Candle closed = st.signalCandle.onTick(exchangeAtMillis > 0 ? exchangeAtMillis : atMillis, ltp, volume);
            if (closed != null) onSignalCandle(st, closed, ltp, atMillis);
        } else {
            rollingWindowSignal(st, pos, ltp, atMillis, exchangeAtMillis, volume);
        }
        writeCandle(st, ltp, atMillis, exchangeAtMillis, volume, candleBid, candleAsk, candleBidQty, candleAskQty);
        st.lastPrice = ltp;
        st.lastArrivalAt = atMillis;
        st.ticks++;
    }

    /** The older signal: a tick movePct away from the low or high of the last windowSeconds. */
    private void rollingWindowSignal(SymbolState st, MomentumPosition pos, double ltp, long atMillis,
                                     long exchangeAtMillis, long volume) {
        PriceWindow w = st.window;
        PriceWindow.Signal s = w.onTick(atMillis, ltp);
        if (st.traced) {
            logger.info("TRACE {} tick #{}: ltp {} exch {} vol {} | {}s window min {} max {} ({} samples) | {}",
                    st.sym.tradingSymbol(), st.ticks, ltp, exchangeAtMillis == 0 ? "-" : timeIst(exchangeAtMillis), volume,
                    props.getWindowSeconds(), fmt2(w.min()), fmt2(w.max()), w.size(), s);
        }
        if (s != PriceWindow.Signal.NONE) {
            if (pos != null) {
                logger.debug("Momentum {} {} move while trade {} is open; no new entry", st.sym.tradingSymbol(), s, pos.id);
            } else if (!w.cooledDown(atMillis)) {
                logger.debug("Momentum {} {} move still running from the last signal; not signalling again", st.sym.tradingSymbol(), s);
            } else {
                w.markSignalled(atMillis);
                stats.signals.increment();
                logger.info("Momentum SIGNAL {} {}: {} -> {} ({}%) within {}s, window min {} max {} over {} ticks",
                        st.sym.tradingSymbol(), s, w.lastReference(), ltp,
                        fmt2(Math.abs(ltp - w.lastReference()) / w.lastReference() * 100), props.getWindowSeconds(),
                        fmt2(w.min()), fmt2(w.max()), w.size());
                boolean up = s == PriceWindow.Signal.UP;
                MomentumPosition.SignalFacts facts = new MomentumPosition.SignalFacts(atMillis,
                        (ltp - w.lastReference()) / w.lastReference() * 100, 0, Double.NaN, liquidity(st, up, ltp));
                String thin = tooThin(facts.liquidity(), up, ltp, 0);
                if (thin != null) {
                    logger.info("Momentum {} {} signal skipped: {}", st.sym.tradingSymbol(), s, thin);
                    journalSignal(st.sym, up, ltp, w.lastReference(), "skipped: " + thin, facts);
                } else {
                    onSignal(st.sym, up, ltp, w.lastReference(), atMillis, 0, facts);
                }
            }
        } else if (props.getNearMissFraction() > 0 && w.size() > 1
                && atMillis - st.lastNearMissAt >= props.getWindowSeconds() * 1000L) {
            double up = (ltp - w.min()) / w.min() * 100;
            double down = (w.max() - ltp) / w.max() * 100;
            double best = Math.max(up, down);
            if (best >= props.getMovePct() * props.getNearMissFraction()) {
                st.lastNearMissAt = atMillis;
                stats.nearMisses.increment();
                logger.debug("Momentum near miss {}: {} {}% in {}s (needs {}%)", st.sym.tradingSymbol(),
                        up >= down ? "up" : "down", fmt2(best), props.getWindowSeconds(), props.getMovePct());
            }
        }
    }

    /** The candles written to momentum-candles-&lt;date&gt;.csv. */
    private void writeCandle(SymbolState st, double ltp, long atMillis, long exchangeAtMillis, long volume,
                             double bid, double ask, long bidQty5, long askQty5) {
        if (st.candle != null) {
            CandleBuilder.Candle c = st.candle.onTick(exchangeAtMillis > 0 ? exchangeAtMillis : atMillis, ltp, volume);
            if (c != null) {
                stats.candles.increment();
                journal.candle(st.sym, c, bid, ask, bidQty5, askQty5);
                if (st.traced) {
                    logger.info("TRACE {} candle {} O {} H {} L {} C {} vol {} ticks {}", st.sym.tradingSymbol(),
                            timeIst(c.startMillis()), c.open(), c.high(), c.low(), c.close(), c.volume(), c.ticks());
                }
            }
        }
    }

    /** Late, out-of-order and jumpy ticks: the signs of ticks Kite did not deliver, or delivered late. */
    private void checkTickQuality(SymbolState st, double ltp, long atMillis, long exchangeAtMillis) {
        if (exchangeAtMillis > 0) {
            long delay = atMillis - exchangeAtMillis;
            MomentumStats.max(stats.intervalMaxExchangeDelay, delay);
            if (delay > props.getLateTickMillis()) {
                stats.ticksLate.increment();
                stats.intervalLate.increment();
                if (atMillis - st.lastLateLogAt >= 60_000) {   // once a minute per stock
                    st.lastLateLogAt = atMillis;
                    logger.debug("Momentum late tick {}: exchange time {} arrived {} ms later", st.sym.tradingSymbol(),
                            timeIst(exchangeAtMillis), delay);
                }
            }
            if (st.lastExchangeAt > 0 && exchangeAtMillis < st.lastExchangeAt) {
                stats.ticksOutOfOrder.increment();
                logger.debug("Momentum out-of-order tick {}: exchange time {} after {}", st.sym.tradingSymbol(),
                        timeIst(exchangeAtMillis), timeIst(st.lastExchangeAt));
            } else {
                st.lastExchangeAt = exchangeAtMillis;
            }
        }
        if (st.lastPrice > 0 && props.getJumpPct() > 0) {
            double jump = Math.abs(ltp - st.lastPrice) / st.lastPrice * 100;
            if (jump >= props.getJumpPct()) {
                stats.jumps.increment();
                stats.intervalJumps.increment();
                logger.info("Momentum jump {}: {} -> {} ({}%) between two ticks {} ms apart; ticks in between may be missing",
                        st.sym.tradingSymbol(), st.lastPrice, ltp, fmt2(jump), atMillis - st.lastArrivalAt);
            }
        }
    }

    // ------------------------------------------------------------------ entries

    /**
     * @param breakout if above 0, wait for the price to reach this level (above it to buy, below it
     *                 to sell) before entering, for up to breakoutWaitSeconds
     */
    private void onSignal(MomentumSymbol sym, boolean up, double ltp, double reference, long atMillis, double breakout,
                          MomentumPosition.SignalFacts facts) {
        String skip = entryBlocker(sym, up, ltp);
        if (skip == null && props.isExcludeListingDay() && Boolean.FALSE.equals(listedBeforeToday(sym.token()))) {
            skip = "listed today";   // not checked in the background yet, so checked now
        }
        if (skip != null) {
            logger.info("Momentum {} {} signal skipped: {}", sym.tradingSymbol(), up ? "UP" : "DOWN", skip);
            journalSignal(sym, up, ltp, reference, "skipped: " + skip, facts);
            return;
        }
        boolean waitForBreakout = breakout > 0 && (up ? ltp < breakout : ltp > breakout);
        int qty = (int) Math.floor(props.getCapitalPerTrade() / (waitForBreakout ? Math.max(ltp, breakout) : ltp));
        if (qty < 1) {
            logger.info("Momentum {} signal skipped: price above capital per trade", sym.tradingSymbol());
            journalSignal(sym, up, ltp, reference, "skipped: price above capital per trade", facts);
            return;
        }
        MomentumPosition pos;
        synchronized (this) {
            // re-check the shared limits under the lock and reserve a slot
            // with paper trades unlimited, only real trades count toward the limits
            boolean paperFree = props.isPaperIgnoresTradeLimits();
            boolean limited = props.isLive() || !paperFree;
            int open = paperFree ? (int) openByToken.values().stream().filter(p -> p.live).count() : openCount;
            int taken = paperFree ? liveTradesToday : tradesToday;
            if (limited && open >= props.getMaxOpenPositions()) {
                logger.info("Momentum {} signal skipped: {} trades already open", sym.tradingSymbol(), open);
                journalSignal(sym, up, ltp, reference, "skipped: max open positions", facts);
                return;
            }
            if (limited && taken >= props.getMaxTradesPerDay()) {
                logger.info("Momentum {} signal skipped: {} trades taken today", sym.tradingSymbol(), taken);
                journalSignal(sym, up, ltp, reference, "skipped: max trades today", facts);
                return;
            }
            pos = new MomentumPosition("M" + idSeq.incrementAndGet(), sym, up, ltp, reference, atMillis, props.isLive());
            pos.afterLossLimit = afterPaperLossLimit();
            pos.facts = facts;
            pos.liquidity = facts == null ? null : facts.liquidity();
            if (pos.afterLossLimit) tradesAfterLossLimit++;
            if (openByToken.putIfAbsent(sym.token(), pos) != null) return;
            openCount++;
            tradesToday++;
            if (pos.live) liveTradesToday++;
            entriesPerSymbol.merge(sym.token(), 1, Integer::sum);
        }
        positions.add(pos);
        pos.requestedQty = qty;
        pos.lastPrice = ltp;
        journalSignal(sym, up, ltp, reference, "entering " + pos.id, facts);
        logger.info("Momentum {}: {} {} x{} after {}% move from {} to {} ({})", pos.id, up ? "BUY" : "SELL",
                sym.tradingSymbol(), qty, String.format("%.2f", StopMath.profitPct(up, reference, ltp)),
                reference, ltp, props.isLive() ? "live" : "paper");

        if (waitForBreakout) {
            long now = clock.getAsLong();
            long until = Math.min(now + props.getBreakoutWaitSeconds() * 1000L, todayAt(now, props.getEntryEnd()));
            synchronized (pos) {
                pos.entryTrigger = breakout;
                pos.entryWaitUntilMillis = until;
            }
            journal.event(pos, "waiting for " + breakout);
            logger.info("Momentum {}: waiting to {} {} x{} once the price goes {} {} (the signal candle's {}), until {}; price now {} ({})",
                    pos.id, up ? "BUY" : "SELL", sym.tradingSymbol(), qty, up ? "above" : "below", breakout,
                    up ? "high" : "low", timeIst(until), ltp, props.isLive() ? "live" : "paper");
            scheduler.schedule(() -> expireWaitingEntry(pos), Math.max(0, until - now), TimeUnit.MILLISECONDS);
            if (props.isLive()) {
                dispatcher.submit(OrderDispatcher.Priority.ENTRY, "breakout entry " + pos.id, props.getMaxEntryQueueMillis(),
                        () -> placeBreakoutEntry(pos), () -> closeUnfilled(pos, "entry dropped: order queue too slow"));
            }
            return;
        }
        if (breakout > 0) {
            logger.info("Momentum {}: price {} is already {} the signal candle's {} {}, entering now", pos.id, ltp,
                    up ? "above" : "below", up ? "high" : "low", breakout);
        }
        if (!props.isLive()) {
            logger.info("Momentum {} PAPER: would place {} LIMIT {} x{} near {}; filling at {}", pos.id,
                    up ? "BUY" : "SELL", sym.tradingSymbol(), qty, ltp, ltp);
            onEntryFilled(pos, qty, ltp);
            return;
        }
        dispatcher.submit(OrderDispatcher.Priority.ENTRY, "entry " + pos.id, props.getMaxEntryQueueMillis(),
                () -> placeEntry(pos), () -> closeUnfilled(pos, "entry dropped: order queue too slow"));
    }

    /** Why a signal cannot be taken, or null if it can. */
    private String entryBlocker(MomentumSymbol sym, boolean up, double ltp) {
        if (sym == null) return "not in universe";
        if (paused) return "paused: " + pauseReason;
        if (squaredOff) return "after square-off";
        if (liveLossLimitHit && props.isLive()) return "daily loss limit reached for real trades";
        LocalTime now = nowIst();
        if (now.isBefore(props.getEntryStart())) return "before " + props.getEntryStart();
        if (now.isAfter(props.getEntryEnd())) return "after " + props.getEntryEnd();
        if (blockedForDay.contains(sym.token())) return "blocked for the day after a rejection";
        if (entriesPerSymbol.getOrDefault(sym.token(), 0) >= props.getMaxEntriesPerSymbol()) return "already traded today";
        if (Math.floor(props.getCapitalPerTrade() / ltp) < 1) return "price above capital per trade";
        double buffer = props.getCircuitBufferPct() / 100.0;
        if (up && sym.upperCircuit() > 0 && ltp >= sym.upperCircuit() * (1 - buffer)) return "too close to upper circuit";
        if (!up && sym.lowerCircuit() > 0 && ltp <= sym.lowerCircuit() * (1 + buffer)) return "too close to lower circuit";
        return null;
    }

    private void placeEntry(MomentumPosition pos) {
        MomentumSymbol s = pos.symbol;
        double near;
        synchronized (pos) {
            near = pos.lastPrice > 0 ? pos.lastPrice : pos.signalPrice;
        }
        double price = StopMath.marketableLimit(pos.isLong, near, props.getEntrySlippagePct(),
                s.tickSize(), s.lowerCircuit(), s.upperCircuit());
        String orderId;
        try {
            orderId = broker.placeLimit(s.tradingSymbol(), pos.isLong, pos.requestedQty, price);
        } catch (Exception e) {
            blockedForDay.add(s.token());
            closeUnfilled(pos, "entry rejected: " + e.getMessage());
            return;
        }
        synchronized (pos) {
            pos.entryOrderId = orderId;
            pos.entryPlacedAtMillis = clock.getAsLong();
        }
        byOrderId.put(orderId, pos);
        journal.event(pos, "entry order " + orderId + " at " + price);
        logger.info("Momentum {}: entry order {} placed, {} {} x{} at {}", pos.id, orderId, pos.isLong ? "BUY" : "SELL",
                s.tradingSymbol(), pos.requestedQty, price);
        replayOrphan(orderId);
        scheduler.schedule(() -> cancelEntryIfUnfilled(pos), props.getEntryTimeoutSeconds(), TimeUnit.SECONDS);
    }

    private void cancelEntryIfUnfilled(MomentumPosition pos) {
        String orderId;
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY || pos.entryOrderId == null) return;
            orderId = pos.entryOrderId;
        }
        dispatcher.submit(OrderDispatcher.Priority.EXIT, "cancel entry " + pos.id, () -> {
            try {
                broker.cancel(orderId);   // the CANCELLED update settles any partial fill
            } catch (Exception e) {
                logger.info("Cancel of entry {} for {} failed (it may have just filled): {}", orderId, pos.id, e.getMessage());
            }
        });
    }

    /** Live breakout entry: an SL order that triggers at the signal candle's high (low for a sell). */
    private void placeBreakoutEntry(MomentumPosition pos) {
        MomentumSymbol s = pos.symbol;
        double trigger, last;
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY) return;
            trigger = pos.entryTrigger;
            last = pos.lastPrice;
        }
        if (pos.isLong ? last >= trigger : last <= trigger) {
            placeEntry(pos);   // the price got there while the order waited in the queue
            return;
        }
        double limit = StopMath.marketableLimit(pos.isLong, trigger, props.getEntrySlippagePct(),
                s.tickSize(), s.lowerCircuit(), s.upperCircuit());
        String orderId;
        try {
            orderId = broker.placeStopLimit(s.tradingSymbol(), pos.isLong, pos.requestedQty, trigger, limit);
        } catch (Exception e) {
            synchronized (pos) {
                last = pos.lastPrice;
            }
            if (pos.isLong ? last >= trigger : last <= trigger) {
                // Kite refuses an SL buy whose trigger is already below the price
                logger.info("Momentum {}: breakout order refused as the price is already past {} ({}); entering now", pos.id,
                        trigger, e.getMessage());
                placeEntry(pos);
                return;
            }
            blockedForDay.add(s.token());
            closeUnfilled(pos, "entry rejected: " + e.getMessage());
            return;
        }
        synchronized (pos) {
            pos.entryOrderId = orderId;
            pos.entryPlacedAtMillis = clock.getAsLong();
        }
        byOrderId.put(orderId, pos);
        journal.event(pos, "breakout entry order " + orderId + " trigger " + trigger + " limit " + limit);
        logger.info("Momentum {}: breakout entry order {} placed, {} {} x{} trigger {} limit {}", pos.id, orderId,
                pos.isLong ? "BUY" : "SELL", s.tradingSymbol(), pos.requestedQty, trigger, limit);
        replayOrphan(orderId);
    }

    /** Paper breakout entry: fill once a tick reaches the level, or give up when the wait is over. */
    private void checkWaitingEntry(MomentumPosition pos, double ltp) {
        if (pos.live) return;
        boolean fill = false, expired = false;
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY || pos.entryTrigger <= 0) return;
            pos.lastPrice = ltp;
            if (pos.isLong ? ltp >= pos.entryTrigger : ltp <= pos.entryTrigger) fill = true;
            else if (clock.getAsLong() >= pos.entryWaitUntilMillis) expired = true;
        }
        if (fill) {
            if (paused || squaredOff) {
                closeUnfilled(pos, paused ? "paused: " + pauseReason : "after square-off");
                return;
            }
            logger.info("Momentum {} PAPER: {} went {} {}; would trigger the SL {} entry, filling at {}", pos.id,
                    pos.symbol.tradingSymbol(), pos.isLong ? "above" : "below", pos.entryTrigger,
                    pos.isLong ? "BUY" : "SELL", ltp);
            onEntryFilled(pos, pos.requestedQty, ltp);
        } else if (expired) {
            expireWaitingEntry(pos);
        }
    }

    private String notTriggeredReason(MomentumPosition pos) {
        return "price did not go " + (pos.isLong ? "above " : "below ") + pos.entryTrigger + " by "
                + timeIst(pos.entryWaitUntilMillis);
    }

    /** The breakout wait is over: drop a paper entry, or cancel the live SL entry order. */
    private void expireWaitingEntry(MomentumPosition pos) {
        boolean liveOrder;
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY || pos.entryTrigger <= 0) return;
            liveOrder = pos.live;
        }
        if (liveOrder) cancelEntryIfUnfilled(pos);
        else closeUnfilled(pos, notTriggeredReason(pos));
    }

    /** Drop an entry that has not filled yet: paper ones at once, live ones by cancelling the order. */
    private void cancelPendingEntry(MomentumPosition pos, String reason) {
        if (pos.live) cancelEntryIfUnfilled(pos);
        else closeUnfilled(pos, reason);
    }

    private static long todayAt(long nowMillis, LocalTime time) {
        return Instant.ofEpochMilli(nowMillis).atZone(IST).toLocalDate().atTime(time).atZone(IST).toInstant().toEpochMilli();
    }

    private void onEntryFilled(MomentumPosition pos, int qty, double avgPrice) {
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY) return;
            pos.qty = qty;
            pos.entryPrice = avgPrice;
            pos.openedAtMillis = clock.getAsLong();
            pos.status = Status.OPEN;
            pos.stopPct = -props.getInitialStopPct();
            pos.desiredStopPct = pos.stopPct;
            pos.stopTrigger = StopMath.stopTrigger(pos.isLong, avgPrice, pos.stopPct, pos.symbol.tickSize());
            if (pos.lastPrice == 0) pos.lastPrice = avgPrice;
            if (props.getTightInitialStopPct() > 0) {
                pos.tightOpen = pos.tightUsed = true;
                pos.tightStopPct = -props.getTightInitialStopPct();
                pos.tightStopTrigger = StopMath.stopTrigger(pos.isLong, avgPrice, pos.tightStopPct, pos.symbol.tickSize());
            }
        }
        journal.event(pos, "entered");
        logger.info("Momentum {}: in {} {} x{} at {}, stop {}% at {}", pos.id, pos.isLong ? "LONG" : "SHORT",
                pos.symbol.tradingSymbol(), qty, avgPrice, fmt2(pos.stopPct), pos.stopTrigger);
        if (pos.live) {
            dispatcher.submit(OrderDispatcher.Priority.STOP, "stop " + pos.id, () -> placeStop(pos));
        }
    }

    private void closeUnfilled(MomentumPosition pos, String reason) {
        synchronized (pos) {
            if (pos.status != Status.PENDING_ENTRY) return;
            pos.status = Status.CLOSED;
            pos.exitReason = reason;
            pos.closedAtMillis = clock.getAsLong();
        }
        release(pos);
        journal.event(pos, reason);
        logger.info("Momentum {} for {} not entered: {}", pos.id, pos.symbol.tradingSymbol(), reason);
        doneForDay(pos);
    }

    // ------------------------------------------------------------------ stops and trailing

    private void placeStop(MomentumPosition pos) {
        double stopPct, trigger, limit;
        int qty;
        synchronized (pos) {
            if (pos.status != Status.OPEN || pos.stopOrderId != null) return;
            stopPct = pos.desiredStopPct;
            trigger = StopMath.stopTrigger(pos.isLong, pos.entryPrice, stopPct, pos.symbol.tickSize());
            limit = StopMath.stopLimit(pos.isLong, trigger, props.getStopLimitBufferPct(), pos.symbol.tickSize());
            qty = pos.qty;
        }
        try {
            String id = broker.placeStopLimit(pos.symbol.tradingSymbol(), !pos.isLong, qty, trigger, limit);
            synchronized (pos) {
                pos.stopOrderId = id;
                pos.stopPct = stopPct;
                pos.stopTrigger = trigger;
            }
            byOrderId.put(id, pos);
            replayOrphan(id);
            journal.event(pos, "stop order " + id + " trigger " + trigger);
            logger.info("Momentum {}: stop order {} placed for {} at trigger {}", pos.id, id, pos.symbol.tradingSymbol(), trigger);
            if (pos.desiredStopPct > stopPct + 1e-9) queueStopModify(pos);
        } catch (Exception e) {
            // usually: the price is already through the trigger, so the stop would fire at once
            logger.warn("Momentum {}: stop for {} not accepted ({}), exiting now", pos.id, pos.symbol.tradingSymbol(), e.getMessage());
            exit(pos, "stop not accepted: " + e.getMessage());
        }
    }

    /** Called from the shard thread on every tick of a stock with an open trade. */
    private void manage(MomentumPosition pos, double ltp) {
        boolean queueModify = false;
        String paperEvent = null;
        double paperExitAt = 0;
        boolean tightClosed = false, tightTrailed = false;
        synchronized (pos) {
            pos.lastPrice = ltp;
            if (pos.status != Status.OPEN) return;
            double profit = StopMath.profitPct(pos.isLong, pos.entryPrice, ltp);
            pos.bestProfitPct = Math.max(pos.bestProfitPct, profit);

            if (pos.tightOpen) {
                pos.tightBestProfitPct = Math.max(pos.tightBestProfitPct, profit);
                if (pos.isLong ? ltp <= pos.tightStopTrigger : ltp >= pos.tightStopTrigger) {
                    closeTight(pos, pos.tightStopTrigger, "stop");
                    tightClosed = true;
                } else {
                    double want = StopMath.trailedStopPct(profit, props.getTightInitialStopPct(), props.getTrailStepPct(),
                            props.getTrailLagPct());
                    if (want > pos.tightStopPct + 1e-9) {
                        pos.tightStopPct = want;
                        pos.tightStopTrigger = StopMath.stopTrigger(pos.isLong, pos.entryPrice, want, pos.symbol.tickSize());
                        tightTrailed = true;
                    }
                }
            }

            if (!pos.live) {
                boolean hit = pos.isLong ? ltp <= pos.stopTrigger : ltp >= pos.stopTrigger;
                if (hit) {
                    paperExitAt = pos.stopTrigger;
                    paperEvent = "stop";
                }
            }
            if (paperEvent == null) {
                double want = StopMath.trailedStopPct(profit, props.getInitialStopPct(), props.getTrailStepPct(),
                        props.getTrailLagPct());
                if (want > pos.desiredStopPct + 1e-9) {
                    pos.desiredStopPct = want;
                    if (!pos.live) {
                        pos.stopPct = want;
                        pos.stopTrigger = StopMath.stopTrigger(pos.isLong, pos.entryPrice, want, pos.symbol.tickSize());
                        paperEvent = "trail";
                    } else if (pos.stopOrderId != null) {
                        queueModify = true;
                    }
                }
            }
        }
        if (tightClosed) logTightClose(pos);
        else if (tightTrailed) {
            logger.info("Momentum {} tight stop: {} at {}, stop moved to {}% at {}", pos.id, pos.symbol.tradingSymbol(),
                    ltp, fmt2(pos.tightStopPct), pos.tightStopTrigger);
        }
        if ("stop".equals(paperEvent)) {
            onExitFilled(pos, paperExitAt, "stop");
        } else if ("trail".equals(paperEvent)) {
            journal.event(pos, "trail");
            logger.info("Momentum {} PAPER: {} at {} ({}% best {}%), stop moved to {}% at {}", pos.id,
                    pos.symbol.tradingSymbol(), ltp, fmt2(StopMath.profitPct(pos.isLong, pos.entryPrice, ltp)),
                    fmt2(pos.bestProfitPct), fmt2(pos.stopPct), pos.stopTrigger);
        } else if (queueModify) {
            logger.info("Momentum {}: {} at {} ({}%), asking to move the stop to {}%", pos.id, pos.symbol.tradingSymbol(),
                    ltp, fmt2(StopMath.profitPct(pos.isLong, pos.entryPrice, ltp)), fmt2(pos.desiredStopPct));
        }
        if (queueModify) queueStopModify(pos);
    }

    /** Closes the tight-stop companion; the caller holds the position's lock. */
    private void closeTight(MomentumPosition pos, double price, String reason) {
        pos.tightOpen = false;
        pos.tightExitPrice = price;
        pos.tightExitReason = reason;
        pos.tightClosedAtMillis = clock.getAsLong();
    }

    private void logTightClose(MomentumPosition pos) {
        double pnl = pos.tightPnl();
        double day;
        synchronized (this) {
            tightRealisedPnl += pnl;
            day = tightRealisedPnl;
        }
        journal.tightTrade(pos);
        logger.info("Momentum {} tight stop: {} closed at {} ({}), entry {}, P&L {}, tight-stop day P&L {}", pos.id,
                pos.symbol.tradingSymbol(), pos.tightExitPrice, pos.tightExitReason, pos.entryPrice,
                String.format("%.2f", pnl), String.format("%.2f", day));
    }

    private void queueStopModify(MomentumPosition pos) {
        if (!pos.stopModifyQueued.compareAndSet(false, true)) return;   // one pending modify carries the latest level
        dispatcher.submit(OrderDispatcher.Priority.STOP, "trail " + pos.id, () -> modifyStop(pos));
    }

    private void modifyStop(MomentumPosition pos) {
        pos.stopModifyQueued.set(false);
        double want, trigger, limit;
        String orderId;
        int qty;
        synchronized (pos) {
            if (pos.status != Status.OPEN || pos.stopOrderId == null) return;
            want = pos.desiredStopPct;
            // A modify for this level (or a higher one) may already be with the broker: send it once
            if (want <= Math.max(pos.stopPct, pos.stopPctInFlight) + 1e-9) return;
            pos.stopPctInFlight = want;
            trigger = StopMath.stopTrigger(pos.isLong, pos.entryPrice, want, pos.symbol.tickSize());
            limit = StopMath.stopLimit(pos.isLong, trigger, props.getStopLimitBufferPct(), pos.symbol.tickSize());
            orderId = pos.stopOrderId;
            qty = pos.qty;
        }
        try {
            broker.modifyStopLimit(orderId, qty, trigger, limit);
            synchronized (pos) {
                if (want > pos.stopPct) {   // a later, higher modify may have finished first
                    pos.stopPct = want;
                    pos.stopTrigger = trigger;
                }
            }
            journal.event(pos, "trail");
            logger.info("Momentum {}: stop for {} moved to {}% at trigger {}", pos.id, pos.symbol.tradingSymbol(), fmt2(want), trigger);
        } catch (Exception e) {
            boolean crossed;
            synchronized (pos) {
                if (pos.stopPctInFlight == want) pos.stopPctInFlight = pos.stopPct;   // let a later tick try again
                crossed = pos.status == Status.OPEN
                        && (pos.isLong ? pos.lastPrice <= trigger : pos.lastPrice >= trigger);
            }
            if (crossed) {
                logger.warn("Momentum {}: price fell back through the new stop before it was moved ({}), exiting", pos.id, e.getMessage());
                exit(pos, "trail level crossed during modify");
            } else {
                logger.warn("Momentum {}: could not move stop to {}% ({}); old stop stays", pos.id, want, e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ exits

    /** Close a trade now: square-off, kill switch, manual request or a stop the broker refused. */
    public void exit(MomentumPosition pos, String reason) {
        boolean pending;
        synchronized (pos) {
            pending = pos.status == Status.PENDING_ENTRY;
            if (pending) pos.exitReason = reason;   // nothing is held yet
            else if (pos.status != Status.OPEN) return;
        }
        if (pending) {
            cancelPendingEntry(pos, reason);
            return;
        }
        synchronized (pos) {
            if (pos.status != Status.OPEN) return;
            pos.status = Status.EXITING;
            pos.exitReason = reason;
        }
        logger.info("Momentum {}: exiting {} ({}) near {}", pos.id, pos.symbol.tradingSymbol(), reason, pos.lastPrice);
        if (!pos.live) {
            onExitFilled(pos, pos.lastPrice, reason);
            return;
        }
        dispatcher.submit(OrderDispatcher.Priority.EXIT, "exit " + pos.id, () -> placeExit(pos, reason));
    }

    private void placeExit(MomentumPosition pos, String reason) {
        String stopId;
        synchronized (pos) {
            stopId = pos.stopOrderId;
        }
        if (stopId != null) {
            // Cancel the resting stop first, then confirm it really is cancelled. If it filled in
            // the meantime the trade is already flat, and a second exit would open a new position.
            try {
                broker.cancel(stopId);
            } catch (Exception e) {
                logger.info("Momentum {}: cancelling stop {} failed ({}), checking its state", pos.id, stopId, e.getMessage());
            }
            try {
                Order last = broker.latest(stopId);
                if ("COMPLETE".equalsIgnoreCase(last.status)) {
                    onExitFilled(pos, parse(last.averagePrice), "stop");
                    return;
                }
                if (!"CANCELLED".equalsIgnoreCase(last.status) && !"REJECTED".equalsIgnoreCase(last.status)) {
                    logger.error("Momentum {}: stop {} is still {}; not sending a second exit", pos.id, stopId, last.status);
                    return;
                }
            } catch (Exception e) {
                logger.error("Momentum {}: could not confirm stop {} state; not sending a second exit", pos.id, stopId, e);
                return;
            }
        }
        sendExitOrder(pos, reason, 0);
    }

    private void sendExitOrder(MomentumPosition pos, String reason, int attempt) {
        double price;
        int qty;
        synchronized (pos) {
            if (pos.status != Status.EXITING) return;
            price = StopMath.marketableLimit(!pos.isLong, pos.lastPrice, props.getExitBufferPct(),
                    pos.symbol.tickSize(), pos.symbol.lowerCircuit(), pos.symbol.upperCircuit());
            qty = pos.qty;
        }
        try {
            String id = broker.placeLimit(pos.symbol.tradingSymbol(), !pos.isLong, qty, price);
            synchronized (pos) {
                pos.exitOrderId = id;
            }
            byOrderId.put(id, pos);
            replayOrphan(id);
            journal.event(pos, "exit order " + id + " at " + price + " (" + reason + ")");
            logger.info("Momentum {}: exit order {} placed, {} {} x{} at {} ({})", pos.id, id, pos.isLong ? "SELL" : "BUY",
                    pos.symbol.tradingSymbol(), qty, price, reason);
            scheduler.schedule(() -> repriceExit(pos, 1), 3, TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.error("Momentum {}: exit order for {} failed ({})", pos.id, pos.symbol.tradingSymbol(), e.getMessage());
            if (attempt < 3) {
                scheduler.schedule(() -> dispatcher.submit(OrderDispatcher.Priority.EXIT, "exit retry " + pos.id,
                        () -> sendExitOrder(pos, reason, attempt + 1)), 1, TimeUnit.SECONDS);
            } else {
                logger.error("Momentum {}: GIVING UP on exiting {} — close it by hand in Kite", pos.id, pos.symbol.tradingSymbol());
            }
        }
    }

    /** An exit limit that has not filled is moved to the latest price, a few times. */
    private void repriceExit(MomentumPosition pos, int attempt) {
        String id;
        double price;
        int qty;
        synchronized (pos) {
            if (pos.status != Status.EXITING || pos.exitOrderId == null) return;
            id = pos.exitOrderId;
            price = StopMath.marketableLimit(!pos.isLong, pos.lastPrice, props.getExitBufferPct() * (attempt + 1),
                    pos.symbol.tickSize(), pos.symbol.lowerCircuit(), pos.symbol.upperCircuit());
            qty = pos.qty;
        }
        dispatcher.submit(OrderDispatcher.Priority.EXIT, "reprice exit " + pos.id, () -> {
            try {
                broker.modifyLimit(id, qty, price);
                journal.event(pos, "exit repriced to " + price);
                logger.info("Momentum {}: exit {} not filled yet, repriced to {} (try {})", pos.id, id, price, attempt);
            } catch (Exception e) {
                logger.info("Momentum {}: exit reprice failed ({})", pos.id, e.getMessage());
            }
        });
        if (attempt < MAX_EXIT_REPRICES) {
            scheduler.schedule(() -> repriceExit(pos, attempt + 1), 3, TimeUnit.SECONDS);
        }
    }

    private void onExitFilled(MomentumPosition pos, double avgPrice, String reason) {
        boolean lossLimitHit;
        boolean tightClosed = false;
        synchronized (pos) {
            if (pos.status == Status.CLOSED || pos.status == Status.PENDING_ENTRY) return;
            pos.status = Status.CLOSED;
            pos.exitPrice = avgPrice;
            pos.closedAtMillis = clock.getAsLong();
            if (pos.tightOpen) {   // square-off, close-all, silent stock...: the companion goes out with it
                closeTight(pos, avgPrice, pos.exitReason != null && !"stop".equals(reason) ? pos.exitReason : reason);
                tightClosed = true;
            }
            if (pos.exitReason == null || "stop".equals(reason)) pos.exitReason = reason;
        }
        double pnl = pos.pnl();
        boolean paperLimitReachedNow = false;
        synchronized (this) {
            realisedPnl += pnl;
            if (pos.live) liveRealisedPnl += pnl;
            else paperRealisedPnl += pnl;
            if (pos.afterLossLimit) pnlAfterLossLimit += pnl;
            else pnlBeforeLossLimit += pnl;
            if (!pos.live && props.isPaperIgnoresTradeLimits() && paperLossLimitHitAt == 0
                    && paperRealisedPnl <= -props.getMaxDailyLoss()) {
                paperLossLimitHitAt = clock.getAsLong();
                paperLimitReachedNow = true;
            }
            // with paper trades unlimited, only real losses count toward the daily loss limit
            lossLimitHit = (props.isPaperIgnoresTradeLimits() ? liveRealisedPnl : realisedPnl) <= -props.getMaxDailyLoss();
        }
        release(pos);
        if (tightClosed) logTightClose(pos);
        journal.trade(pos);
        logger.info("Momentum {} {} closed at {} ({}), entry {}, best {}%, held {}s, P&L {}, day P&L {}{}", pos.id,
                pos.symbol.tradingSymbol(), avgPrice, pos.exitReason, pos.entryPrice, fmt2(pos.bestProfitPct),
                pos.openedAtMillis == 0 ? 0 : (pos.closedAtMillis - pos.openedAtMillis) / 1000,
                String.format("%.2f", pnl), String.format("%.2f", realisedPnl()),
                pos.afterLossLimit ? " (taken after the daily loss limit)" : "");
        if (paperLimitReachedNow) {
            int before;
            synchronized (this) {
                before = tradesToday - tradesAfterLossLimit;
            }
            logger.warn("Momentum PAPER: losses reached the daily loss limit of {} at {} after {} trades (paper P&L {}). "
                            + "Real trading would take no new trades from here; paper goes on, and trades from now are logged "
                            + "separately in the *{}-*.csv files", props.getMaxDailyLoss(), timeIst(paperLossLimitHitAt),
                    before, String.format("%.2f", paperRealisedPnl()), MomentumJournal.AFTER_LOSS_LIMIT);
        }
        doneForDay(pos);
        if (lossLimitHit && props.isPaperIgnoresTradeLimits()) {
            if (!liveLossLimitHit) {
                liveLossLimitHit = true;
                logger.warn("Momentum: real trades lost {} today, reaching the daily loss limit of {}; no new real trades today, paper trades go on",
                        String.format("%.2f", liveRealisedPnl()), props.getMaxDailyLoss());
                for (MomentumPosition p : new ArrayList<>(openByToken.values())) {
                    if (p.live && p.status == Status.PENDING_ENTRY && p.entryTrigger > 0) {
                        cancelPendingEntry(p, "daily loss limit reached for real trades");
                    }
                }
            }
        } else if (lossLimitHit && !paused) {
            pause("daily loss limit of " + props.getMaxDailyLoss() + " reached");
        }
    }

    private void release(MomentumPosition pos) {
        if (openByToken.remove(pos.symbol.token(), pos)) {
            synchronized (this) {
                openCount--;
            }
        }
    }

    // ------------------------------------------------------------------ order updates

    @Override
    public void onOrderUpdate(Order o) {
        if (!props.isEnabled() || !liveUsed || o == null || o.orderId == null) return;
        MomentumPosition pos = byOrderId.get(o.orderId);
        if (pos == null) {
            if (KiteMomentumBroker.TAG.equalsIgnoreCase(o.tag)) {
                // the update can beat placeOrder's response; keep it until the ID is known
                orphanUpdates.put(o.orderId, o);
                orphanSeenAt.put(o.orderId, clock.getAsLong());
                if (byOrderId.containsKey(o.orderId)) replayOrphan(o.orderId); // the ID was registered meanwhile
                logger.debug("Momentum: update for {} ({}) came before its order ID was stored; keeping it", o.orderId, o.status);
            } else if ("COMPLETE".equalsIgnoreCase(o.status) && !"algoOrder".equalsIgnoreCase(o.tag)) {
                // algoOrder fills belong to the Nifty strategy, not to a hand-closed momentum trade
                absorbManualExit(o);
            }
            return;
        }
        handleUpdate(pos, o);
    }

    private void replayOrphan(String orderId) {
        Order o = orphanUpdates.remove(orderId);
        orphanSeenAt.remove(orderId);
        if (o != null) {
            MomentumPosition pos = byOrderId.get(orderId);
            if (pos != null) handleUpdate(pos, o);
        }
    }

    private void handleUpdate(MomentumPosition pos, Order o) {
        String status = o.status == null ? "" : o.status.toUpperCase(Locale.ROOT);
        logger.info("Momentum {}: order update {} {} {} filled {}/{} avg {}{}", pos.id, o.orderId, o.tradingSymbol, status,
                o.filledQuantity, o.quantity, o.averagePrice,
                o.statusMessage == null || o.statusMessage.isBlank() ? "" : " (" + o.statusMessage + ")");
        String entryId, stopId, exitId;
        synchronized (pos) {
            entryId = pos.entryOrderId;
            stopId = pos.stopOrderId;
            exitId = pos.exitOrderId;
        }
        int filled = (int) parse(o.filledQuantity);
        double avg = parse(o.averagePrice);
        if (o.orderId.equals(entryId)) {
            switch (status) {
                case "COMPLETE" -> onEntryFilled(pos, filled, avg);
                case "CANCELLED" -> {
                    if (filled > 0) onEntryFilled(pos, filled, avg);
                    else if (pos.exitReason != null) closeUnfilled(pos, pos.exitReason);
                    else if (pos.entryTrigger > 0 && !pos.entryTriggered) closeUnfilled(pos, notTriggeredReason(pos));
                    else closeUnfilled(pos, "entry not filled in " + props.getEntryTimeoutSeconds() + "s");
                }
                case "OPEN" -> {
                    // a breakout SL entry has triggered and now rests as a limit: give it the usual entry timeout
                    boolean justTriggered;
                    synchronized (pos) {
                        justTriggered = pos.entryTrigger > 0 && !pos.entryTriggered && pos.status == Status.PENDING_ENTRY;
                        if (justTriggered) pos.entryTriggered = true;
                    }
                    if (justTriggered) {
                        logger.info("Momentum {}: breakout entry {} triggered", pos.id, o.orderId);
                        scheduler.schedule(() -> cancelEntryIfUnfilled(pos), props.getEntryTimeoutSeconds(), TimeUnit.SECONDS);
                    }
                }
                case "REJECTED" -> {
                    blockedForDay.add(pos.symbol.token());
                    closeUnfilled(pos, "entry rejected: " + o.statusMessage);
                }
                default -> { }
            }
        } else if (o.orderId.equals(stopId)) {
            switch (status) {
                case "COMPLETE" -> onExitFilled(pos, avg, "stop");
                case "REJECTED" -> exit(pos, "stop rejected: " + o.statusMessage);
                case "CANCELLED" -> {
                    boolean ours;
                    synchronized (pos) {
                        ours = pos.status != Status.OPEN;
                    }
                    if (!ours) {
                        logger.warn("Momentum {}: stop {} for {} was cancelled outside the app; the trade has no broker stop now",
                                pos.id, o.orderId, pos.symbol.tradingSymbol());
                        journal.event(pos, "stop cancelled outside the app");
                    }
                }
                default -> { }
            }
        } else if (o.orderId.equals(exitId)) {
            switch (status) {
                case "COMPLETE" -> onExitFilled(pos, avg, pos.exitReason);
                case "REJECTED" -> {
                    logger.error("Momentum {}: exit rejected ({}), retrying", pos.id, o.statusMessage);
                    dispatcher.submit(OrderDispatcher.Priority.EXIT, "exit retry " + pos.id,
                            () -> sendExitOrder(pos, pos.exitReason, 1));
                }
                default -> { }
            }
        }
    }

    /** A trade closed by hand in the Kite app shows up as an untagged order; record it rather than fight it. */
    private void absorbManualExit(Order o) {
        for (MomentumPosition pos : openByToken.values()) {
            boolean match;
            synchronized (pos) {
                match = (pos.status == Status.OPEN || pos.status == Status.EXITING)
                        && pos.symbol.tradingSymbol().equalsIgnoreCase(o.tradingSymbol)
                        && "BUY".equalsIgnoreCase(o.transactionType) != pos.isLong;
            }
            if (match) {
                logger.info("Momentum {}: {} closed by hand in Kite, recording it", pos.id, pos.symbol.tradingSymbol());
                synchronized (pos) {
                    pos.exitReason = "closed by hand";
                }
                String stopId = pos.stopOrderId;
                onExitFilled(pos, parse(o.averagePrice), "closed by hand");
                if (stopId != null) {
                    dispatcher.submit(OrderDispatcher.Priority.STOP, "cancel stop after manual exit " + pos.id, () -> {
                        try {
                            broker.cancel(stopId);
                        } catch (Exception e) {
                            logger.info("Momentum {}: stop {} already gone ({})", pos.id, stopId, e.getMessage());
                        }
                    });
                }
                return;
            }
        }
    }

    // ------------------------------------------------------------------ housekeeping and controls

    private void housekeeping() {
        try {
            if (!squaredOff && !nowIst().isBefore(props.getSquareOffTime())) {
                squaredOff = true;
                logger.info("Momentum square-off: closing {} open trades", openByToken.size());
                exitAll("square-off");
                scheduler.schedule(this::logDaySummary, 30, TimeUnit.SECONDS);   // after the exits have filled
            }
            maybeLoadUniverse();
            long nowMs = clock.getAsLong();
            if (props.getHeartbeatSeconds() > 0 && nowMs - lastHeartbeatAt >= props.getHeartbeatSeconds() * 1000L) {
                lastHeartbeatAt = nowMs;
                heartbeat();
            }
            if (props.getSilentSymbolSeconds() > 0 && universeLoaded && nowMs - lastSilentScanAt >= 5_000) {
                lastSilentScanAt = nowMs;
                scanSilent(nowMs);
            }
            long cutoff = nowMs - 60_000;
            orphanSeenAt.entrySet().removeIf(e -> {
                if (e.getValue() < cutoff) {
                    orphanUpdates.remove(e.getKey());
                    return true;
                }
                return false;
            });
        } catch (Throwable e) {
            logger.error("Momentum housekeeping failed", e);
        }
    }

    /** One line every few seconds that says whether ticks are flowing and keeping up. */
    private void heartbeat() {
        long secs = Math.max(1, props.getHeartbeatSeconds());
        long received = stats.intervalReceived.sumThenReset();
        long handled = stats.intervalHandled.sumThenReset();
        long late = stats.intervalLate.sumThenReset();
        long jumps = stats.intervalJumps.sumThenReset();
        long frames = stats.intervalFrames.sumThenReset();
        long maxLag = stats.intervalMaxQueueLag.getAndSet(0);
        long maxDelay = stats.intervalMaxExchangeDelay.getAndSet(0);
        long maxFrame = stats.intervalMaxFrameSize.getAndSet(0);
        long maxOrderWait = stats.intervalMaxOrderWait.getAndSet(0);
        boolean connected = wsConnected();
        boolean market = inMarketHours();
        String line = String.format("Momentum heartbeat: ws %s, %d ticks in %d frames (%d/s, biggest frame %d), %d handled, "
                        + "backlog %d, ring %d/%d free, queue lag max %d ms, exchange delay max %d ms, late %d, jumps %d, silent %d/%d, "
                        + "orders queued %d (max wait %d ms), open %d, trades %d, P&L %.2f%s",
                connected ? "up" : "DOWN", received, frames, received / secs, maxFrame, handled,
                stats.ticksReceived.sum() - stats.ticksHandled.sum(), ring == null ? 0 : ring.remainingCapacity(),
                ring == null ? 0 : ring.getBufferSize(),
                maxLag, maxDelay, late, jumps, silent.size(), universe.size(),
                dispatcher == null ? 0 : dispatcher.queued(), maxOrderWait, openCount(), tradesTodayCount(), realisedPnl(),
                paused ? ", PAUSED: " + pauseReason : "");
        if (market && universeLoaded && (!connected || received == 0)) logger.warn(line);
        else logger.info(line);
    }

    /** Stocks that have gone quiet during market hours: a sign Kite stopped sending them, or they were halted. */
    private void scanSilent(long nowMs) {
        if (!inMarketHours()) return;
        long limit = props.getSilentSymbolSeconds() * 1000L;
        List<String> newlySilent = new ArrayList<>();
        List<Long> newlySilentTokens = new ArrayList<>();
        for (Map.Entry<Long, AtomicLong> e : lastTickAt.entrySet()) {
            long quiet = nowMs - e.getValue().get();
            MomentumSymbol sym = universe.get(e.getKey());
            String name = sym == null ? String.valueOf(e.getKey()) : sym.tradingSymbol();
            if (quiet >= limit) {
                if (silent.add(e.getKey())) {
                    newlySilent.add(name);
                    newlySilentTokens.add(e.getKey());
                }
            } else if (silent.remove(e.getKey())) {
                logger.debug("Momentum: {} is ticking again", name);
            }
        }
        if (!newlySilent.isEmpty()) {
            logger.info("Momentum: {} stocks sent no tick for {}s ({} silent in all): {}", newlySilent.size(),
                    props.getSilentSymbolSeconds(), silent.size(),
                    newlySilent.size() > 50 ? String.join(" ", newlySilent.subList(0, 50)) + " ..." : String.join(" ", newlySilent));
        }
        if (props.isDropSilentStocks() && !newlySilentTokens.isEmpty()) dropSilent(newlySilentTokens);
    }

    /**
     * A stock that sent no tick for a minute is treated as illiquid: any trade open in it is closed,
     * and it is unsubscribed and left out for the rest of the day. If the WebSocket is down, or more
     * than half the stocks went quiet together, the feed is at fault, not the stocks, so nothing is dropped.
     */
    void dropSilent(List<Long> tokens) {
        if (!wsConnected()) return;
        if (silent.size() * 2 > lastTickAt.size()) {
            logger.warn("Momentum: {} of {} stocks are silent at once; looks like a feed problem, so none are dropped",
                    silent.size(), lastTickAt.size());
            return;
        }
        List<String> names = new ArrayList<>();
        ArrayList<Long> unsub = new ArrayList<>();
        for (Long token : tokens) {
            MomentumSymbol sym = universe.get(token);
            if (sym == null) continue;
            blockedForDay.add(token);
            universe.remove(token);   // first, so closing the trade below does not unsubscribe it a second time
            lastTickAt.remove(token);
            silent.remove(token);
            MomentumPosition pos = openByToken.get(token);
            if (pos != null) {
                logger.info("Momentum {}: closing {} because it sent no tick for {}s", pos.id, sym.tradingSymbol(),
                        props.getSilentSymbolSeconds());
                exit(pos, "no ticks for " + props.getSilentSymbolSeconds() + "s");
            }
            unsub.add(token);
            names.add(sym.tradingSymbol());
        }
        if (unsub.isEmpty()) return;
        unsubscribeOwn(unsub, "silent stocks");
        logger.info("Momentum: dropped {} illiquid stocks for the day, {} left: {}", names.size(), universe.size(),
                String.join(" ", names));
    }

    private boolean wsConnected() {
        return tickerManager != null && tickerManager.isConnected();
    }

    private boolean inMarketHours() {
        LocalTime t = nowIst();
        return !t.isBefore(LocalTime.of(9, 15)) && t.isBefore(LocalTime.of(15, 30));
    }

    private boolean isTraced(MomentumSymbol sym) {
        Set<String> traced = props.getTraceSymbols();
        return traced != null && !traced.isEmpty()
                && (traced.contains(sym.tradingSymbol()) || traced.contains(sym.tradingSymbol().toUpperCase(Locale.ROOT)));
    }

    private static final java.time.format.DateTimeFormatter HMS = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss");

    private static String timeIst(long millis) {
        return Instant.ofEpochMilli(millis).atZone(IST).format(HMS);
    }

    private static String fmt2(double v) {
        return Double.isNaN(v) ? "-" : String.format("%.2f", v);
    }

    public void exitAll(String reason) {
        for (MomentumPosition p : new ArrayList<>(openByToken.values())) {
            exit(p, reason);   // a pending entry is cancelled
        }
    }

    public boolean exitOne(String id, String reason) {
        for (MomentumPosition p : positions) {
            if (p.id.equals(id)) {
                exit(p, reason);
                return true;
            }
        }
        return false;
    }

    public void pause(String reason) {
        paused = true;
        pauseReason = reason;
        logger.warn("Momentum entries paused: {}", reason);
        for (MomentumPosition p : new ArrayList<>(openByToken.values())) {
            if (p.status == Status.PENDING_ENTRY && p.entryTrigger > 0) cancelPendingEntry(p, "paused: " + reason);
        }
    }

    /** Switch new momentum trades between paper and real orders. Trades already open keep their mode. */
    public void setLive(boolean live) {
        if (live) liveUsed = true;
        props.setLive(live);
        logger.warn("Momentum: new trades are now {}", live ? "LIVE (real orders)" : "PAPER");
    }

    public void resume() {
        paused = false;
        pauseReason = "";
        logger.info("Momentum entries resumed");
    }

    public List<MomentumPosition.MomentumPositionView> positionViews() {
        List<MomentumPosition.MomentumPositionView> out = new ArrayList<>();
        for (MomentumPosition p : positions) out.add(p.view());
        return out;
    }

    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("mode", props.isLive() ? "live" : "paper");
        m.put("universe", universe.size());
        m.put("universeLoaded", universeLoaded);
        m.put("shards", shardCount);
        m.put("wsConnected", wsConnected());
        m.put("ticksReceived", stats.ticksReceived.sum());
        m.put("ticksHandled", stats.ticksHandled.sum());
        m.put("ticksLate", stats.ticksLate.sum());
        m.put("ticksOutOfOrder", stats.ticksOutOfOrder.sum());
        m.put("priceJumps", stats.jumps.sum());
        m.put("silentStocks", silent.size());
        m.put("signals", stats.signals.sum());
        m.put("nearMisses", stats.nearMisses.sum());
        m.put("candles", stats.candles.sum());
        m.put("ordersSent", stats.ordersSent.sum());
        m.put("ordersFailed", stats.ordersFailed.sum());
        m.put("ringFree", ring == null ? 0 : ring.remainingCapacity());
        m.put("ordersQueued", dispatcher == null ? 0 : dispatcher.queued());
        m.put("open", openCount);
        m.put("tradesToday", tradesToday);
        m.put("realisedPnl", Math.round(realisedPnl * 100) / 100.0);
        m.put("maxDailyLoss", props.getMaxDailyLoss());
        m.put("paperLossLimitHitAt", paperLossLimitHitAt);
        m.put("pnlBeforeLossLimit", Math.round(pnlBeforeLossLimit * 100) / 100.0);
        m.put("pnlAfterLossLimit", Math.round(pnlAfterLossLimit * 100) / 100.0);
        m.put("tradesAfterLossLimit", tradesAfterLossLimit);
        m.put("tightRealisedPnl", Math.round(tightRealisedPnl * 100) / 100.0);
        m.put("tightInitialStopPct", props.getTightInitialStopPct());
        m.put("initialStopPct", props.getInitialStopPct());
        m.put("trailLagPct", props.getTrailLagPct());
        m.put("paused", paused);
        m.put("pauseReason", pauseReason);
        m.put("squaredOff", squaredOff);
        return m;
    }

    private LocalTime nowIst() {
        return Instant.ofEpochMilli(clock.getAsLong()).atZone(IST).toLocalTime();
    }

    private static double parse(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // TickListener methods the momentum strategy has no use for
    @Override public void onLtpUpdate() { }
    @Override public void initNumericalStrategyData() { }
    @Override public void initEmaCrossoverData() { }
    @Override public void subscribeIndices() { }
    @Override public void placeBuyOrdersForSoldStockOptions() { }

    // for tests
    long ticksHandled() { return stats.ticksHandled.sum(); }
    long ticksReceived() { return stats.ticksReceived.sum(); }
    MomentumStats stats() { return stats; }
    void heartbeatForTest() { heartbeat(); }
    private int tradesTodayCount() { synchronized (this) { return tradesToday; } }
    int openCount() { synchronized (this) { return openCount; } }
    double realisedPnl() { synchronized (this) { return realisedPnl; } }

    double liveRealisedPnl() { synchronized (this) { return liveRealisedPnl; } }

    double paperRealisedPnl() { synchronized (this) { return paperRealisedPnl; } }
    double tightRealisedPnl() { synchronized (this) { return tightRealisedPnl; } }

    /** End-of-day P&L, split at the moment paper losses reached the daily loss limit. */
    void logDaySummary() {
        synchronized (this) {
            if (paperLossLimitHitAt == 0) {
                logger.info("Momentum day summary: {} trades, P&L {}; the daily loss limit of {} was not reached",
                        tradesToday, String.format("%.2f", realisedPnl), props.getMaxDailyLoss());
            } else {
                logger.info("Momentum day summary: daily loss limit of {} reached at {}. Up to then: {} trades, P&L {} "
                                + "(what real trading would have done). After it: {} more paper trades, P&L {}. All: P&L {}",
                        props.getMaxDailyLoss(), timeIst(paperLossLimitHitAt), tradesToday - tradesAfterLossLimit,
                        String.format("%.2f", pnlBeforeLossLimit), tradesAfterLossLimit,
                        String.format("%.2f", pnlAfterLossLimit), String.format("%.2f", realisedPnl));
            }
            logger.info("Momentum day summary by side: {}; {}", sideSummary(true), sideSummary(false));
        }
    }

    /** Closed buy (long) or sell (short) trades of the day: count, wins, losses and P&L. */
    String sideSummary(boolean longs) {
        int n = 0, wins = 0, losses = 0;
        double pnl = 0;
        for (MomentumPosition p : positions) {
            if (p.isLong != longs || p.status != MomentumPosition.Status.CLOSED || p.entryPrice <= 0) continue;
            double x = p.pnl();
            n++;
            pnl += x;
            if (x > 0) wins++;
            else if (x < 0) losses++;
        }
        return String.format("%s %d trades, %d won, %d lost, P&L %.2f", longs ? "BUY" : "SELL", n, wins, losses, pnl);
    }

    /** True once paper losses reached the daily loss limit while a new trade would be paper. */
    private boolean afterPaperLossLimit() {
        return paperLossLimitHitAt > 0 && !props.isLive();
    }

    private void journalSignal(MomentumSymbol sym, boolean up, double ltp, double reference, String outcome) {
        journalSignal(sym, up, ltp, reference, outcome, null);
    }

    private void journalSignal(MomentumSymbol sym, boolean up, double ltp, double reference, String outcome,
                               MomentumPosition.SignalFacts facts) {
        journal.signal(sym, up, ltp, reference, outcome, afterPaperLossLimit(), facts);
    }
    List<MomentumPosition> positions() { return positions; }
    Set<String> universeSymbolsForTest() {
        Set<String> out = new TreeSet<>();
        for (MomentumSymbol m : universe.values()) out.add(m.tradingSymbol());
        return out;
    }

    void startOrdersOnlyForTest() {
        shardCount = 1;
        dispatcher = new OrderDispatcher(new OrderRateLimiter(props.getOrdersPerSecond(), props.getOrdersPerMinute(), clock),
                props.getOrderThreads(), clock, stats);
        scheduler = Executors.newSingleThreadScheduledExecutor(OrderDispatcher.named("momentum-timer-"));
    }
}
