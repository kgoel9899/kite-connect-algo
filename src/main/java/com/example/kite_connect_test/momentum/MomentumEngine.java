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
    private final Map<Long, MomentumPosition> openByToken = new ConcurrentHashMap<>();
    private final Map<String, MomentumPosition> byOrderId = new ConcurrentHashMap<>();
    private final Map<String, Order> orphanUpdates = new ConcurrentHashMap<>();
    private final Map<String, Long> orphanSeenAt = new ConcurrentHashMap<>();
    private final List<MomentumPosition> positions = new CopyOnWriteArrayList<>();
    private final Map<Long, Integer> entriesPerSymbol = new ConcurrentHashMap<>();
    private final Set<Long> blockedForDay = ConcurrentHashMap.newKeySet();
    private final AtomicLong idSeq = new AtomicLong();
    private final AtomicLong ticksPublished = new AtomicLong();
    private final java.util.concurrent.atomic.LongAdder ticksHandled = new java.util.concurrent.atomic.LongAdder();
    private final AtomicLong lastBackPressureWarn = new AtomicLong();

    private int openCount = 0;          // guarded by this
    private int tradesToday = 0;        // guarded by this
    private double realisedPnl = 0;     // guarded by this
    private volatile boolean paused = false;
    private volatile String pauseReason = "";
    private volatile boolean squaredOff = false;
    private volatile boolean universeLoaded = false;

    private int shardCount;
    private Disruptor<TickEvent> disruptor;
    private RingBuffer<TickEvent> ring;
    private OrderDispatcher dispatcher;
    private ScheduledExecutorService scheduler;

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
        this.broker = broker;
        this.journal = journal;
        this.clock = clockMillis;
    }

    // ------------------------------------------------------------------ lifecycle

    @PostConstruct
    public void start() {
        if (!props.isEnabled()) {
            logger.info("Momentum strategy is disabled (momentum.enabled=false).");
            return;
        }
        shardCount = props.getShards() > 0 ? props.getShards() : Math.max(1, Runtime.getRuntime().availableProcessors());
        disruptor = new Disruptor<>(TickEvent::new, props.getRingBufferSize(),
                OrderDispatcher.named("momentum-shard-"), ProducerType.SINGLE, new BlockingWaitStrategy());
        @SuppressWarnings("unchecked")
        EventHandler<TickEvent>[] handlers = new EventHandler[shardCount];
        for (int i = 0; i < shardCount; i++) handlers[i] = new ShardHandler(i);
        disruptor.handleEventsWith(handlers);
        ring = disruptor.start();

        dispatcher = new OrderDispatcher(
                new OrderRateLimiter(props.getOrdersPerSecond(), props.getOrdersPerMinute(), clock),
                props.getOrderThreads(), clock);
        scheduler = Executors.newSingleThreadScheduledExecutor(OrderDispatcher.named("momentum-timer-"));
        scheduler.scheduleAtFixedRate(this::housekeeping, 1, 1, TimeUnit.SECONDS);

        tickerManager.addRawTickConsumer(this::publish);
        tickerManager.addConnectedListener(() -> new Thread(this::loadUniverseSafely, "momentum-universe").start());
        tickerManager.addListener(this);
        logger.info("Momentum strategy ready: {} mode, {} shards, ring of {} slots, {}% in {}s, stop {}% trailing every {}%",
                props.isLive() ? "LIVE" : "PAPER", shardCount, props.getRingBufferSize(), props.getMovePct(),
                props.getWindowSeconds(), props.getInitialStopPct(), props.getTrailStepPct());
    }

    @PreDestroy
    public void stop() {
        if (disruptor != null) disruptor.halt();
        if (dispatcher != null) dispatcher.close();
        if (scheduler != null) scheduler.shutdownNow();
    }

    /** For tests: stop everything, including the journal, so its files are closed. */
    void stopAll() {
        stop();
        journal.close();
    }

    // ------------------------------------------------------------------ universe

    private void loadUniverseSafely() {
        try {
            loadUniverse();
        } catch (Throwable e) {
            logger.error("Could not load the momentum universe; the strategy will not trade today.", e);
        }
    }

    /** NSE EQ stocks whose previous close is inside the band, then one WebSocket subscription for all. */
    void loadUniverse() throws Exception, KiteException {
        if (universeLoaded) return;
        List<Instrument> nse = kiteConnect.getInstruments("NSE");
        Map<String, Instrument> candidates = new LinkedHashMap<>();
        for (Instrument inst : nse) {
            if (MomentumSymbol.isTradableEquity(inst.exchange, inst.segment, inst.instrument_type, inst.tradingsymbol)) {
                candidates.put("NSE:" + inst.tradingsymbol, inst);
            }
        }
        logger.info("Momentum universe: {} NSE EQ candidates, fetching previous close and circuit limits", candidates.size());

        List<String> keys = new ArrayList<>(candidates.keySet());
        int nextShard = 0;
        for (int i = 0; i < keys.size(); i += QUOTE_BATCH) {
            String[] batch = keys.subList(i, Math.min(keys.size(), i + QUOTE_BATCH)).toArray(new String[0]);
            Map<String, Quote> quotes = kiteConnect.getQuote(batch);
            for (Map.Entry<String, Quote> e : quotes.entrySet()) {
                Quote q = e.getValue();
                Instrument inst = candidates.get(e.getKey());
                if (inst == null || q == null || q.ohlc == null) continue;
                double prevClose = q.ohlc.close;     // Kite's quote ohlc.close is the previous session's close
                if (!MomentumSymbol.inPriceBand(prevClose, props.getMinPrevClose(), props.getMaxPrevClose())) continue;
                universe.put(inst.instrument_token, new MomentumSymbol(inst.instrument_token, inst.tradingsymbol,
                        inst.tick_size, prevClose, q.lowerCircuitLimit, q.upperCircuitLimit, nextShard++ % shardCount));
            }
            Thread.sleep(1100); // quote endpoint allows about one call a second
        }
        List<Long> tokens = new ArrayList<>(universe.keySet());
        for (int i = 0; i < tokens.size(); i += SUBSCRIBE_BATCH) {
            tickerManager.subscribeToken(new ArrayList<>(tokens.subList(i, Math.min(tokens.size(), i + SUBSCRIBE_BATCH))));
        }
        universeLoaded = true;
        logger.info("Momentum universe: subscribed {} stocks with previous close between {} and {}",
                universe.size(), props.getMinPrevClose(), props.getMaxPrevClose());
        if (universe.size() > 2500) {
            logger.warn("Momentum universe uses {} of the 3,000 instruments one Kite WebSocket allows", universe.size());
        }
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
        for (Tick t : ticks) {
            MomentumSymbol s = universe.get(t.getInstrumentToken());
            if (s == null) continue;
            long seq = ring.next();   // waits for a free slot rather than dropping
            try {
                ring.get(seq).set(s.token(), t.getLastTradedPrice(), now, s.shard());
            } finally {
                ring.publish(seq);
            }
            ticksPublished.incrementAndGet();
        }
        long free = ring.remainingCapacity();
        if (free < ring.getBufferSize() / 10 && now - lastBackPressureWarn.get() > 10_000) {
            lastBackPressureWarn.set(now);
            logger.warn("Momentum ring buffer is {}% full; shards are falling behind",
                    100 - free * 100 / ring.getBufferSize());
        }
    }

    private final class ShardHandler implements EventHandler<TickEvent> {
        private final int shard;
        private final Map<Long, PriceWindow> windows = new HashMap<>();

        ShardHandler(int shard) {
            this.shard = shard;
        }

        @Override
        public void onEvent(TickEvent e, long sequence, boolean endOfBatch) {
            if (e.shard != shard) return;
            ticksHandled.increment();
            try {
                onTick(windows, e.token, e.ltp, e.receivedAtMillis);
            } catch (Throwable ex) {
                logger.error("Momentum shard {} failed on token {}", shard, e.token, ex);
            }
        }
    }

    /** Synchronous tick handling for tests; production ticks come through the ring. */
    private final Map<Long, PriceWindow> testWindows = new HashMap<>();

    void onTickForTest(long token, double ltp, long atMillis) {
        onTick(testWindows, token, ltp, atMillis);
    }

    private void onTick(Map<Long, PriceWindow> windows, long token, double ltp, long atMillis) {
        MomentumPosition pos = openByToken.get(token);
        if (pos != null) manage(pos, ltp);
        PriceWindow w = windows.computeIfAbsent(token,
                k -> new PriceWindow(props.getWindowSeconds() * 1000L, props.getMovePct()));
        PriceWindow.Signal s = w.onTick(atMillis, ltp);
        if (s != PriceWindow.Signal.NONE && pos == null && w.cooledDown(atMillis)) {
            w.markSignalled(atMillis);
            onSignal(universe.get(token), s == PriceWindow.Signal.UP, ltp, w.lastReference(), atMillis);
        }
    }

    // ------------------------------------------------------------------ entries

    private void onSignal(MomentumSymbol sym, boolean up, double ltp, double reference, long atMillis) {
        String skip = entryBlocker(sym, up, ltp);
        if (skip != null) {
            journal.signal(sym, up, ltp, reference, "skipped: " + skip);
            return;
        }
        int qty = (int) Math.floor(props.getCapitalPerTrade() / ltp);
        MomentumPosition pos;
        synchronized (this) {
            // re-check the shared limits under the lock and reserve a slot
            if (openCount >= props.getMaxOpenPositions()) { journal.signal(sym, up, ltp, reference, "skipped: max open positions"); return; }
            if (tradesToday >= props.getMaxTradesPerDay()) { journal.signal(sym, up, ltp, reference, "skipped: max trades today"); return; }
            pos = new MomentumPosition("M" + idSeq.incrementAndGet(), sym, up, ltp, reference, atMillis, props.isLive());
            if (openByToken.putIfAbsent(sym.token(), pos) != null) return;
            openCount++;
            tradesToday++;
            entriesPerSymbol.merge(sym.token(), 1, Integer::sum);
        }
        positions.add(pos);
        pos.requestedQty = qty;
        pos.lastPrice = ltp;
        journal.signal(sym, up, ltp, reference, "entering " + pos.id);
        logger.info("Momentum {}: {} {} x{} after {}% move from {} to {} ({})", pos.id, up ? "BUY" : "SELL",
                sym.tradingSymbol(), qty, String.format("%.2f", StopMath.profitPct(up, reference, ltp)),
                reference, ltp, props.isLive() ? "live" : "paper");

        if (!props.isLive()) {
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
        double price = StopMath.marketableLimit(pos.isLong, pos.signalPrice, props.getEntrySlippagePct(),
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
        }
        journal.event(pos, "entered");
        if (pos.live) {
            dispatcher.submit(OrderDispatcher.Priority.STOP, "stop " + pos.id, () -> placeStop(pos));
        }
    }

    private void closeUnfilled(MomentumPosition pos, String reason) {
        synchronized (pos) {
            if (pos.status == Status.CLOSED) return;
            pos.status = Status.CLOSED;
            pos.exitReason = reason;
            pos.closedAtMillis = clock.getAsLong();
        }
        release(pos);
        journal.event(pos, reason);
        logger.info("Momentum {} for {} not entered: {}", pos.id, pos.symbol.tradingSymbol(), reason);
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
        synchronized (pos) {
            pos.lastPrice = ltp;
            if (pos.status != Status.OPEN) return;
            double profit = StopMath.profitPct(pos.isLong, pos.entryPrice, ltp);
            pos.bestProfitPct = Math.max(pos.bestProfitPct, profit);

            if (!pos.live) {
                boolean hit = pos.isLong ? ltp <= pos.stopTrigger : ltp >= pos.stopTrigger;
                if (hit) {
                    paperExitAt = pos.stopTrigger;
                    paperEvent = "stop";
                }
            }
            if (paperEvent == null) {
                double want = StopMath.trailedStopPct(profit, props.getInitialStopPct(), props.getTrailStepPct());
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
        if ("stop".equals(paperEvent)) {
            onExitFilled(pos, paperExitAt, "stop");
        } else if ("trail".equals(paperEvent)) {
            journal.event(pos, "trail");
        }
        if (queueModify) queueStopModify(pos);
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
            if (want <= pos.stopPct + 1e-9) return;
            trigger = StopMath.stopTrigger(pos.isLong, pos.entryPrice, want, pos.symbol.tickSize());
            limit = StopMath.stopLimit(pos.isLong, trigger, props.getStopLimitBufferPct(), pos.symbol.tickSize());
            orderId = pos.stopOrderId;
            qty = pos.qty;
        }
        try {
            broker.modifyStopLimit(orderId, qty, trigger, limit);
            synchronized (pos) {
                pos.stopPct = want;
                pos.stopTrigger = trigger;
            }
            journal.event(pos, "trail");
        } catch (Exception e) {
            boolean crossed;
            synchronized (pos) {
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
        synchronized (pos) {
            if (pos.status == Status.PENDING_ENTRY) {
                // cancelEntryIfUnfilled settles it; nothing is held yet
                pos.exitReason = reason;
            }
            if (pos.status != Status.OPEN) return;
            pos.status = Status.EXITING;
            pos.exitReason = reason;
        }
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
        synchronized (pos) {
            if (pos.status == Status.CLOSED || pos.status == Status.PENDING_ENTRY) return;
            pos.status = Status.CLOSED;
            pos.exitPrice = avgPrice;
            pos.closedAtMillis = clock.getAsLong();
            if (pos.exitReason == null || "stop".equals(reason)) pos.exitReason = reason;
        }
        double pnl = pos.pnl();
        synchronized (this) {
            realisedPnl += pnl;
            lossLimitHit = realisedPnl <= -props.getMaxDailyLoss();
        }
        release(pos);
        journal.trade(pos);
        logger.info("Momentum {} {} closed at {} ({}), P&L {}", pos.id, pos.symbol.tradingSymbol(), avgPrice,
                pos.exitReason, String.format("%.2f", pnl));
        if (lossLimitHit && !paused) {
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
        if (!props.isEnabled() || !props.isLive() || o == null || o.orderId == null) return;
        MomentumPosition pos = byOrderId.get(o.orderId);
        if (pos == null) {
            if (KiteMomentumBroker.TAG.equalsIgnoreCase(o.tag)) {
                // the update can beat placeOrder's response; keep it until the ID is known
                orphanUpdates.put(o.orderId, o);
                orphanSeenAt.put(o.orderId, clock.getAsLong());
                if (byOrderId.containsKey(o.orderId)) replayOrphan(o.orderId); // the ID was registered meanwhile
            } else if ("COMPLETE".equalsIgnoreCase(o.status)) {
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
                    else closeUnfilled(pos, "entry not filled in " + props.getEntryTimeoutSeconds() + "s");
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
            }
            long cutoff = clock.getAsLong() - 60_000;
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

    public void exitAll(String reason) {
        for (MomentumPosition p : new ArrayList<>(openByToken.values())) {
            if (p.status == Status.PENDING_ENTRY) cancelEntryIfUnfilled(p);
            else exit(p, reason);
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
        m.put("ticksReceived", ticksPublished.get());
        m.put("ticksHandled", ticksHandled.sum());
        m.put("ringFree", ring == null ? 0 : ring.remainingCapacity());
        m.put("ordersQueued", dispatcher == null ? 0 : dispatcher.queued());
        m.put("open", openCount);
        m.put("tradesToday", tradesToday);
        m.put("realisedPnl", Math.round(realisedPnl * 100) / 100.0);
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
    long ticksHandled() { return ticksHandled.sum(); }
    long ticksReceived() { return ticksPublished.get(); }
    int openCount() { synchronized (this) { return openCount; } }
    double realisedPnl() { synchronized (this) { return realisedPnl; } }
    List<MomentumPosition> positions() { return positions; }
    void startOrdersOnlyForTest() {
        shardCount = 1;
        dispatcher = new OrderDispatcher(new OrderRateLimiter(props.getOrdersPerSecond(), props.getOrdersPerMinute(), clock),
                props.getOrderThreads(), clock);
        scheduler = Executors.newSingleThreadScheduledExecutor(OrderDispatcher.named("momentum-timer-"));
    }
}
