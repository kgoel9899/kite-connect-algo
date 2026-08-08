package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.example.kite_connect_test.util.StrategyUtil;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Runs the full trade lifecycle: rest an entry above the signal window, protect the fill
 * with a stop, trail that stop on every subsequent window, and close the position.
 *
 * <h2>Entry</h2>
 * A signal does not buy at market. It rests a stop order just above the high of the window
 * that triggered it, so the position is only taken if the move continues through that
 * level. A move that stalls or reverses never fills.
 *
 * <h2>Stop</h2>
 * On fill, a protective stop is placed at {@code stopLossPercent} below the high of the
 * signal window. Each subsequent completed window recomputes it from that window's high
 * and modifies the same order in place, so the position is never briefly unprotected.
 * The stop only ratchets towards profit -- a window with a lower high leaves it alone.
 *
 * <h2>Threading</h2>
 * Three threads touch this class and each has one job:
 * <ul>
 *   <li>The <b>aggregator thread</b> only enqueues: signals into {@link #queue}, trail
 *       candidates into {@link #pendingTrails}. It never makes a network call.</li>
 *   <li>The <b>ticker order-update thread</b> only records fills and enqueues follow-up
 *       work. Placing a stop from there would block the order pump that the other
 *       strategies also depend on.</li>
 *   <li>The <b>executor thread</b> owns every Kite call: placing, modifying, cancelling.
 *       All of it is blocking I/O and none of it belongs anywhere else.</li>
 * </ul>
 */
@Component
public class MomentumOrderExecutor implements TickListener {

    private static final Logger logger = LoggerFactory.getLogger(MomentumOrderExecutor.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String ENTRY_TAG = "mom15sEntry";
    private static final String STOP_TAG = "mom15sStop";
    private static final String EXIT_TAG = "mom15sExit";
    private static final double DEFAULT_TICK_SIZE = 0.05;

    private final MomentumProperties props;
    private final KiteConnect kiteConnect;
    private final TickerManager tickerManager;
    private final MomentumAggregator aggregator;
    private final MomentumAlerter alerter;

    private BlockingQueue<MomentumSignal> queue;
    private Thread worker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * The one thing standing between this strategy and real money. False means every
     * order is simulated and only written to the log. Seeded from configuration at boot
     * and toggled at runtime from the UI; never flipped by any other code path.
     */
    private final AtomicBoolean realOrdersEnabled = new AtomicBoolean(false);

    /** Sealed windows for instruments with a simulated order riding on them. */
    private final BlockingQueue<MomentumCandle> paperCandles = new ArrayBlockingQueue<>(4096);
    private final java.util.concurrent.atomic.AtomicLong paperOrderSeq = new java.util.concurrent.atomic.AtomicLong();
    private final LongAdder paperFills = new LongAdder();
    private final LongAdder paperExits = new LongAdder();

    /** token -> instrument metadata, populated by the stream service at subscribe time. */
    private final Map<Long, SymbolRef> symbols = new ConcurrentHashMap<>();

    /** Every order id we own -> its trade. Entry, stop and exit ids all land here. */
    private final Map<String, MomentumTrade> tradesByOrderId = new ConcurrentHashMap<>();
    /** Trades with an entry resting but not filled. */
    private final Map<Long, MomentumTrade> entryPending = new ConcurrentHashMap<>();
    /** Trades holding a position. */
    private final Map<Long, MomentumTrade> openTrades = new ConcurrentHashMap<>();
    /** Everything finished today, for the summary and the log. */
    private final Queue<MomentumTrade> closedTrades = new ConcurrentLinkedQueue<>();

    /** Filled positions waiting for their protective stop to be placed. */
    private final ConcurrentLinkedQueue<MomentumTrade> stopsToPlace = new ConcurrentLinkedQueue<>();
    /** token -> latest completed window, coalesced. Only the newest matters for a trail. */
    private final Map<Long, MomentumCandle> pendingTrails = new ConcurrentHashMap<>();

    /** Retired instruments whose trade has finished and whose feed can now be released. */
    private final ConcurrentLinkedQueue<Long> tokensToRelease = new ConcurrentLinkedQueue<>();
    private volatile Consumer<Long> tokenReleasedSink = t -> { };

    private final Map<Long, Long> lastOrderAtMs = new ConcurrentHashMap<>();
    private final Map<Long, Integer> ordersToday = new ConcurrentHashMap<>();
    private volatile LocalDate countersDate = LocalDate.now(IST);
    private long lastSweepMs = 0;
    private boolean squaredOff = false;

    private final LongAdder received = new LongAdder();
    private final LongAdder placed = new LongAdder();
    private final LongAdder filled = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder cancelledStale = new LongAdder();
    private final LongAdder stopsPlaced = new LongAdder();
    private final LongAdder stopsTrailed = new LongAdder();
    private final LongAdder unprotected = new LongAdder();
    private final LongAdder skippedStale = new LongAdder();
    private final LongAdder skippedOutsideHours = new LongAdder();
    private final LongAdder skippedAlreadyInTrade = new LongAdder();
    private final LongAdder skippedRetired = new LongAdder();
    private final LongAdder tokensReleased = new LongAdder();
    private final LongAdder skippedCaps = new LongAdder();
    private final LongAdder skippedAlreadyThrough = new LongAdder();
    private final LongAdder skippedNoMargin = new LongAdder();
    private final LongAdder skippedQueueFull = new LongAdder();
    private final LongAdder failed = new LongAdder();

    // token bucket
    private double permits;
    private long lastRefillNs;

    public record SymbolRef(String exchange, String tradingSymbol, double tickSize) { }

    public MomentumOrderExecutor(MomentumProperties props, KiteConnect kiteConnect,
                                 TickerManager tickerManager, MomentumAggregator aggregator,
                                 MomentumAlerter alerter) {
        this.props = props;
        this.kiteConnect = kiteConnect;
        this.tickerManager = tickerManager;
        this.aggregator = aggregator;
        this.alerter = alerter;
    }

    /**
     * Called once an instrument's trade has finished and its feed is no longer needed.
     * Wired by the stream service to drop it from the universe and unsubscribe it.
     */
    public void setTokenReleasedSink(Consumer<Long> sink) {
        this.tokenReleasedSink = sink;
    }

    public void registerSymbol(long token, String exchange, String tradingSymbol, double tickSize) {
        symbols.put(token, new SymbolRef(exchange, tradingSymbol, tickSize > 0 ? tickSize : DEFAULT_TICK_SIZE));
    }

    // ---- the real/paper switch ---------------------------------------------

    /** True while orders are simulated and only written to the log. */
    public boolean paperMode() {
        return !realOrdersEnabled.get();
    }

    public boolean isRealOrdersEnabled() {
        return realOrdersEnabled.get();
    }

    /** Simulated order ids are prefixed so they can never be mistaken for a Kite id. */
    private static boolean isSimulated(String orderId) {
        return orderId != null && orderId.startsWith("PAPER-");
    }

    /**
     * Whether a trade was opened in paper mode. Checked per trade rather than against the
     * current mode, because the switch can be flipped mid-session: a trade that was
     * simulated stays simulated for its whole life, and its PAPER- order ids must never be
     * sent to Kite.
     */
    private static boolean isPaperTrade(MomentumTrade trade) {
        return isSimulated(trade.getEntryOrderId());
    }

    private String nextPaperOrderId(String kind) {
        return "PAPER-" + kind + "-" + paperOrderSeq.incrementAndGet();
    }

    /**
     * Turns real order placement on or off at runtime. Both directions are logged at WARN
     * with the current book position, because this is the single most consequential switch
     * in the application and it should never be ambiguous afterwards which mode a given
     * stretch of the log was written in.
     *
     * @return the mode actually in force afterwards
     */
    public synchronized boolean setRealOrdersEnabled(boolean enable) {
        boolean was = realOrdersEnabled.getAndSet(enable);
        if (was == enable) {
            logger.info("Momentum real orders already {}", enable ? "ENABLED" : "DISABLED");
            return enable;
        }
        if (enable) {
            logger.warn("*** MOMENTUM REAL ORDERS ENABLED *** Orders will now be sent to Kite. "
                            + "{} x{} leverage = {} per position, stop {}%, daily cap {}. "
                            + "{} simulated position(s) and {} simulated resting entry(s) are open "
                            + "and will NOT be converted to real orders.",
                    props.getCapitalPerTrade(), props.getLeverage(),
                    props.getCapitalPerTrade() * props.getLeverage(), props.getStopLossPercent(),
                    props.getMaxOrdersPerDay(), openTrades.size(), entryPending.size());
        } else {
            logger.warn("*** MOMENTUM REAL ORDERS DISABLED *** Back to paper. {} real position(s) "
                            + "and {} real resting entry(s) are still live at the exchange and are "
                            + "NOT closed by this switch -- square them off yourself if that is what "
                            + "you intended.",
                    openTrades.size(), entryPending.size());
        }
        MomentumTradeLog.modeChanged(enable, openTrades.size(), entryPending.size());
        return enable;
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) return;
        realOrdersEnabled.set(props.isRealOrdersEnabled());
        queue = new ArrayBlockingQueue<>(props.getSignalQueueCapacity());
        permits = props.getOrdersPerSecond();
        lastRefillNs = System.nanoTime();
        MomentumTradeLog.header();
        worker = new Thread(this::loop, "momentum-order-executor");
        worker.setDaemon(true);
        worker.start();
        logger.warn("MomentumOrderExecutor started in {} mode. {} x{} leverage = {} per position, "
                        + "stop {}% below the window high{}, square-off {}, {} entries/s, daily cap {}",
                paperMode() ? "PAPER (nothing is sent to Kite)" : "REAL",
                props.getCapitalPerTrade(), props.getLeverage(),
                props.getCapitalPerTrade() * props.getLeverage(), props.getStopLossPercent(),
                props.isTrailStop() ? " (trailing every window)" : " (fixed)",
                props.getSquareOffTime(), props.getOrdersPerSecond(), props.getMaxOrdersPerDay());
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        if (worker != null) worker.interrupt();
        logSessionSummary();
        logger.info("MomentumOrderExecutor stopped. {}", statsLine());
    }

    /** Called from the aggregator thread. Non-blocking by contract. */
    public void submit(MomentumSignal signal) {
        received.increment();
        if (!running.get() || queue == null) return;
        if (!queue.offer(signal)) {
            skippedQueueFull.increment();
            logger.warn("Signal queue full, dropped signal for token {}", signal.instrumentToken());
        }
    }

    /**
     * Called from the aggregator thread for every completed window. Cheap by contract: a
     * map lookup that misses for all but the handful of instruments we actually hold.
     */
    public void onWindowClosed(MomentumCandle candle) {
        long token = candle.getInstrumentToken();
        boolean interested = entryPending.containsKey(token) || openTrades.containsKey(token);
        if (!interested) return;

        if (paperMode()) {
            // Every window matters when simulating: one of them is where the entry filled
            // or the stop was hit, so these are queued in order rather than coalesced.
            if (!paperCandles.offer(candle)) {
                logger.warn("Paper candle queue full, dropped window for token {}", token);
            }
        } else if (props.isTrailStop() && openTrades.containsKey(token)) {
            // Coalescing: if several windows close before the executor gets to them, only
            // the newest is worth acting on.
            pendingTrails.put(token, candle);
        }
    }

    // ---- paper simulation ---------------------------------------------------

    /**
     * Replays the same lifecycle against completed windows instead of the exchange, so
     * paper mode produces a full trade log -- fills, stops, trails, exits and P&L -- rather
     * than a list of signals nothing ever happened to.
     *
     * Fills are taken at the order's own trigger with slippage applied against the
     * position. Entry is checked before the stop within the same window, so a window that
     * spikes through the entry and then collapses through the stop records both. That is
     * the pessimistic reading and the one least likely to flatter the strategy.
     */
    private void processPaperCandles() {
        MomentumCandle candle;
        while ((candle = paperCandles.poll()) != null) {
            long token = candle.getInstrumentToken();

            MomentumTrade pending = entryPending.get(token);
            if (pending != null && pending.getState() == MomentumTrade.State.ENTRY_PENDING) {
                boolean hit = pending.isBuy()
                        ? candle.getHigh() >= pending.getEntryTrigger()
                        : candle.getLow() <= pending.getEntryTrigger();
                if (hit) {
                    double fill = slipAgainst(pending.getEntryTrigger(), pending.isBuy());
                    pending.onEntryFilled(fill, pending.getRequestedQuantity(), candle.getEndTimeMs());
                    entryPending.remove(token);
                    openTrades.put(token, pending);
                    filled.increment();
                    paperFills.increment();
                    MomentumTradeLog.entryFilled(pending);
                    stopsToPlace.offer(pending);
                    // Place the stop now rather than next loop, so it can be tested against
                    // this very window below.
                    placeQueuedStops();
                }
            }

            MomentumTrade open = openTrades.get(token);
            if (open == null || open.getState() != MomentumTrade.State.OPEN) continue;
            if (open.getStopOrderId() == null) continue;

            boolean stopHit = open.isBuy()
                    ? candle.getLow() <= open.getStopTrigger()
                    : candle.getHigh() >= open.getStopTrigger();
            if (stopHit) {
                // Exiting a long sells, so slippage works against us downwards.
                double fill = slipAgainst(open.getStopTrigger(), !open.isBuy());
                paperExits.increment();
                closeTrade(open, open.getStopOrderId(), fill, open.getFilledQuantity(), "STOP_LOSS");
                continue;
            }

            if (props.isTrailStop()) {
                SymbolRef ref = symbols.get(token);
                if (ref == null) continue;
                double proposed = stopTriggerFor(open, candle.getHigh(), candle.getLow(), ref);
                if (stopImproves(open.isBuy(), proposed, open.getStopTrigger())) {
                    double from = open.getStopTrigger();
                    open.onStopTrailed(proposed);
                    stopsTrailed.increment();
                    MomentumTradeLog.stopTrailed(open, from,
                            open.isBuy() ? candle.getHigh() : candle.getLow());
                }
            }
        }
    }

    /**
     * Applies the assumed slippage in the direction that costs the position: worse when
     * buying, worse when selling. Paper results at zero slippage are not worth having at
     * this timeframe.
     */
    double slipAgainstForTest(double price, boolean buying) {
        return slipAgainst(price, buying);
    }

    private double slipAgainst(double price, boolean buying) {
        double pct = props.getPaperSlippagePercent() / 100.0;
        return Math.round(price * (buying ? 1 + pct : 1 - pct) * 100.0) / 100.0;
    }

    private void loop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                MomentumSignal signal = queue.poll(250, TimeUnit.MILLISECONDS);
                if (signal != null) handleSignal(signal);
                processPaperCandles();
                releaseFinishedTokens();
                placeQueuedStops();
                applyPendingTrails();
                sweepStalePendingOrders();
                squareOffIfDue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                logger.error("momentum order executor loop error", e);
            }
        }
    }

    // ---- entry --------------------------------------------------------------

    private void handleSignal(MomentumSignal signal) {
        rollCountersIfNewDay();

        long token = signal.instrumentToken();
        SymbolRef ref = symbols.get(token);
        String label = ref == null ? String.valueOf(token) : ref.tradingSymbol();

        long age = System.currentTimeMillis() - signal.sealedAtMs();
        if (age > props.getMaxSignalAgeMillis()) {
            skippedStale.increment();
            logger.warn("Dropping stale signal for {} ({} ms old)", label, age);
            return;
        }
        if (!withinTradingWindow()) {
            skippedOutsideHours.increment();
            return;
        }
        if (ref == null) {
            failed.increment();
            logger.error("No instrument metadata for token {}, cannot place order", token);
            return;
        }
        // One trade per instrument per day. A name that has had its turn is finished for
        // the session whatever it does afterwards, so this applies in paper too: it is the
        // strategy's own rule, not a limit on capital.
        if (aggregator.isRetired(token)) {
            skippedRetired.increment();
            return;
        }
        // Same rule while the first trade is still running: you cannot hold or rest two
        // orders on the same instrument at once.
        if (openTrades.containsKey(token) || entryPending.containsKey(token)) {
            skippedAlreadyInTrade.increment();
            logger.info("Skipping {}: a trade is already live on this instrument", label);
            return;
        }

        // The global daily cap rations capital, margin and Kite's request budget. None of
        // those are consumed by a simulated order, and capping paper would truncate the
        // dataset exactly when the strategy is most active. Logging uncapped is a superset:
        // the CSV carries timestamps, so a cap can be re-imposed at analysis time, whereas
        // a trade that was never logged cannot be recovered.
        // Per-symbol limits are gone entirely -- retirement above is a stricter version of
        // the same thing and applies in both modes.
        if (!paperMode()) {
            if (totalOrdersToday() >= props.getMaxOrdersPerDay()) {
                skippedCaps.increment();
                logger.warn("Daily order cap of {} reached, ignoring signal for {}",
                        props.getMaxOrdersPerDay(), label);
                return;
            }
        }

        boolean buy = signal.isUp();
        MomentumTrade trade = new MomentumTrade(
                label + "_" + StrategyUtil.generateShortUuid().substring(0, 8),
                signal, ref.tradingSymbol(), ref.exchange());
        MomentumTradeLog.signal(trade);

        EntryLevels levels = entryLevelsFor(signal, ref);
        double triggerPrice = levels.trigger();
        double limitPrice = levels.limit();

        // Kite rejects a stop whose trigger is already on the wrong side of the last price,
        // and taking it at market would be exactly the chase this design avoids.
        double ltp = tickerManager.getLtpOrElse(token, signal.referencePrice());
        if (alreadyThrough(buy, ltp, triggerPrice)) {
            skippedAlreadyThrough.increment();
            trade.onAborted("price " + ltp + " already through trigger " + triggerPrice);
            MomentumTradeLog.aborted(trade);
            return;
        }

        int qty = levels.quantity();
        if (qty < 1) {
            skippedCaps.increment();
            trade.onAborted("position value below one share at " + triggerPrice);
            MomentumTradeLog.aborted(trade);
            return;
        }

        if (paperMode()) {
            // Rest a simulated order and let it live out the same lifecycle. Aborting here
            // would leave the log full of signals and no fills, stops or P&L, which is
            // precisely the thing paper mode exists to produce.
            String paperId = nextPaperOrderId("ENTRY");
            trade.onEntryPlaced(paperId, triggerPrice, limitPrice, qty);
            tradesByOrderId.put(paperId, trade);
            entryPending.put(token, trade);
            retire(token, label);
            placed.increment();
            lastOrderAtMs.put(token, System.currentTimeMillis());
            ordersToday.merge(token, 1, Integer::sum);
            MomentumTradeLog.entryPlaced(trade);
            return;
        }

        acquirePermit();
        if (!StrategyUtil.isMarginEnough(buildMarginProbe(ref, buy, qty), kiteConnect)) {
            skippedNoMargin.increment();
            trade.onAborted("insufficient margin for " + qty + " at ~" + triggerPrice);
            MomentumTradeLog.aborted(trade);
            return;
        }

        // Reserve before the network call so a slow or failed placement cannot be retried
        // into a duplicate position by the next window.
        lastOrderAtMs.put(token, System.currentTimeMillis());
        ordersToday.merge(token, 1, Integer::sum);

        String orderId = StrategyUtil.placeRealStopOrder(ref.exchange(), ref.tradingSymbol(),
                buy, props.isIntraday(), triggerPrice, limitPrice, qty, ENTRY_TAG, kiteConnect);
        if (orderId == null || orderId.isEmpty()) {
            failed.increment();
            trade.onAborted("Kite did not accept the entry order");
            MomentumTradeLog.aborted(trade);
            return;
        }

        trade.onEntryPlaced(orderId, triggerPrice, limitPrice, qty);
        tradesByOrderId.put(orderId, trade);
        entryPending.put(token, trade);
        retire(token, label);
        placed.increment();
        MomentumTradeLog.entryPlaced(trade);
    }

    // ---- stop placement and trailing ----------------------------------------

    /** Protects positions whose entry has filled. Runs on the executor thread only. */
    private void placeQueuedStops() {
        MomentumTrade trade;
        while ((trade = stopsToPlace.poll()) != null) {
            if (trade.getState() != MomentumTrade.State.OPEN) continue;
            SymbolRef ref = symbols.get(trade.getInstrumentToken());
            if (ref == null) continue;

            double trigger = stopTriggerFor(trade, trade.getSignalCandleHigh(), trade.getSignalCandleLow(), ref);
            double limit = stopLimitFor(trigger, ref, trade.isBuy());

            if (paperMode()) {
                String paperId = nextPaperOrderId("STOP");
                trade.onStopPlaced(paperId, trigger);
                tradesByOrderId.put(paperId, trade);
                MomentumTradeLog.stopPlaced(trade);
                continue;
            }

            acquirePermit();
            // The stop exits the position, so its side is the opposite of the entry.
            String stopOrderId = StrategyUtil.placeRealStopOrder(ref.exchange(), ref.tradingSymbol(),
                    !trade.isBuy(), props.isIntraday(), trigger, limit,
                    trade.getFilledQuantity(), STOP_TAG, kiteConnect);

            if (stopOrderId == null || stopOrderId.isEmpty()) {
                int attempt = trade.recordStopAttempt();
                if (attempt < props.getStopPlacementMaxAttempts()) {
                    MomentumTradeLog.stopFailed(trade, attempt, "retrying");
                    stopsToPlace.offer(trade);
                } else {
                    unprotected.increment();
                    MomentumTradeLog.stopFailed(trade, attempt,
                            "giving up after " + attempt + " attempts; it will be squared off at "
                                    + props.getSquareOffTime());
                    alertUnprotected(trade, "Kite rejected " + attempt + " stop placements");
                }
                continue;
            }

            trade.onStopPlaced(stopOrderId, trigger);
            tradesByOrderId.put(stopOrderId, trade);
            stopsPlaced.increment();
            MomentumTradeLog.stopPlaced(trade);
        }
    }

    /**
     * Moves the stop up (or down, for a short) as new windows complete. Modifies the
     * existing order rather than cancelling and re-placing, so the position is never left
     * unprotected in between.
     */
    private void applyPendingTrails() {
        if (pendingTrails.isEmpty()) return;
        for (Long token : new ArrayList<>(pendingTrails.keySet())) {
            MomentumCandle candle = pendingTrails.remove(token);
            if (candle == null) continue;
            MomentumTrade trade = openTrades.get(token);
            if (trade == null || trade.getState() != MomentumTrade.State.OPEN) continue;
            if (trade.getStopOrderId() == null) continue;   // stop not placed yet
            if (isPaperTrade(trade)) continue;              // simulated: driven by processPaperCandles

            SymbolRef ref = symbols.get(token);
            if (ref == null) continue;

            double proposed = stopTriggerFor(trade, candle.getHigh(), candle.getLow(), ref);
            double current = trade.getStopTrigger();
            if (!stopImproves(trade.isBuy(), proposed, current)) continue;

            if (paperMode()) {
                double from = current;
                trade.onStopTrailed(proposed);
                stopsTrailed.increment();
                MomentumTradeLog.stopTrailed(trade, from, trade.isBuy() ? candle.getHigh() : candle.getLow());
                continue;
            }

            double limit = stopLimitFor(proposed, ref, trade.isBuy());
            acquirePermit();
            boolean ok = StrategyUtil.modifyStopOrder(trade.getStopOrderId(), proposed, limit,
                    trade.getFilledQuantity(), kiteConnect);
            if (ok) {
                double from = current;
                trade.onStopTrailed(proposed);
                stopsTrailed.increment();
                MomentumTradeLog.stopTrailed(trade, from, trade.isBuy() ? candle.getHigh() : candle.getLow());
            } else {
                // Most often the stop has already triggered; the order update will settle it.
                MomentumTradeLog.note(trade.getTradeId(),
                        "TRAIL    could not move stop {} to {}; leaving it where it is",
                        trade.getStopOrderId(), proposed);
            }
        }
    }

    // ---- price geometry -----------------------------------------------------
    //
    // Longs and shorts are exact mirrors of each other and every sign here is easy to get
    // backwards, so the four rules are stated once and tested directly:
    //
    //   long  entry: BUY  stop above the window HIGH   short entry: SELL stop below the LOW
    //   long  stop:  SELL stop below the window HIGH   short stop:  BUY  stop above the LOW
    //   long  trail: stop only ever moves UP           short trail: only ever moves DOWN
    //   rounding always goes away from the market, so it can never tighten a level

    record EntryLevels(double trigger, double limit, int quantity) { }

    /** Where a signal's entry order rests, and how big it is. */
    EntryLevels entryLevelsFor(MomentumSignal signal, SymbolRef ref) {
        boolean buy = signal.isUp();
        // A long breaks out through the window's high; a short breaks down through its low.
        double basis = buy ? signal.candleHigh() : signal.candleLow();
        double trigger = roundToTick(
                buy ? basis * (1 + props.getTriggerBufferPercent() / 100.0)
                    : basis * (1 - props.getTriggerBufferPercent() / 100.0),
                ref.tickSize(), buy);
        // The limit sits further in the direction of travel, capping slippage on the fill.
        double limit = roundToTick(
                buy ? trigger * (1 + props.getLimitBufferPercent() / 100.0)
                    : trigger * (1 - props.getLimitBufferPercent() / 100.0),
                ref.tickSize(), buy);
        int qty = (int) Math.floor(props.getCapitalPerTrade() * props.getLeverage() / trigger);
        return new EntryLevels(trigger, limit, qty);
    }

    /** True when price has run past the level we meant to rest at, in the trade's direction. */
    static boolean alreadyThrough(boolean buy, double lastPrice, double trigger) {
        return buy ? lastPrice >= trigger : lastPrice <= trigger;
    }

    /**
     * True when a proposed stop is better than the current one. A trail must only ever
     * move towards profit: up for a long, down for a short. Allowing it to move the other
     * way would hand back exactly what the trail had protected.
     */
    static boolean stopImproves(boolean buy, double proposed, double current) {
        return buy ? proposed > current : proposed < current;
    }

    /** Stop trigger derived from a window's extreme, rounded so it sits outside the level. */
    double stopTriggerFor(MomentumTrade trade, double windowHigh, double windowLow, SymbolRef ref) {
        double basis = trade.isBuy() ? windowHigh : windowLow;
        double raw = trade.isBuy()
                ? basis * (1 - props.getStopLossPercent() / 100.0)
                : basis * (1 + props.getStopLossPercent() / 100.0);
        // Round a long's stop down and a short's up, so rounding never tightens the stop
        // into the current price.
        return roundToTick(raw, ref.tickSize(), !trade.isBuy());
    }

    double stopLimitFor(double trigger, SymbolRef ref, boolean wasBuy) {
        // Exiting a long sells, so the limit sits below the trigger and vice versa.
        double raw = wasBuy
                ? trigger * (1 - props.getStopLimitBufferPercent() / 100.0)
                : trigger * (1 + props.getStopLimitBufferPercent() / 100.0);
        return roundToTick(raw, ref.tickSize(), !wasBuy);
    }

    // ---- exits --------------------------------------------------------------

    /**
     * Closes anything still open at the configured time, at market, ahead of Zerodha's own
     * MIS square-off. Doing it ourselves means the exit price is recorded against the trade
     * instead of the position simply going flat with no explanation in the log.
     */
    private void squareOffIfDue() {
        if (squaredOff || props.getSquareOffTime() == null || props.getSquareOffTime().isBlank()) return;
        LocalTime cutoff;
        try {
            cutoff = LocalTime.parse(props.getSquareOffTime().trim());
        } catch (Exception e) {
            logger.error("Bad momentum.square-off-time '{}', skipping square-off", props.getSquareOffTime());
            squaredOff = true;
            return;
        }
        if (LocalTime.now(IST).isBefore(cutoff)) return;
        squaredOff = true;

        logger.info("Square-off at {}: {} open position(s), {} resting entry order(s)",
                props.getSquareOffTime(), openTrades.size(), entryPending.size());

        for (MomentumTrade trade : new ArrayList<>(entryPending.values())) {
            cancelOrder(trade.getEntryOrderId(), trade, "square-off, entry never triggered");
        }
        for (MomentumTrade trade : new ArrayList<>(openTrades.values())) {
            squareOff(trade);
        }
        logSessionSummary();
    }

    private void squareOff(MomentumTrade trade) {
        SymbolRef ref = symbols.get(trade.getInstrumentToken());
        if (ref == null) return;
        // A trade opened in paper stays in paper even if the switch was flipped since.
        if (paperMode() || isPaperTrade(trade)) {
            double ltp = tickerManager == null
                    ? trade.getEntryPrice()
                    : tickerManager.getLtpOrElse(trade.getInstrumentToken(), trade.getEntryPrice());
            paperExits.increment();
            closeTrade(trade, nextPaperOrderId("EXIT"), slipAgainst(ltp, !trade.isBuy()),
                    trade.getFilledQuantity(), "SQUARE_OFF");
            return;
        }
        // Cancel the resting stop first, or the square-off would leave a live sell order
        // against a position that no longer exists.
        if (trade.getStopOrderId() != null) {
            acquirePermit();
            try {
                kiteConnect.cancelOrder(trade.getStopOrderId(), Constants.VARIETY_REGULAR);
            } catch (Exception | KiteException e) {
                MomentumTradeLog.note(trade.getTradeId(),
                        "EXIT     could not cancel stop {} before square-off: {}",
                        trade.getStopOrderId(), e.getMessage());
            }
        }
        acquirePermit();
        String exitOrderId = StrategyUtil.placeRealMarketExitOrder(ref.exchange(), ref.tradingSymbol(),
                trade.isBuy(), props.isIntraday(), trade.getFilledQuantity(), EXIT_TAG, kiteConnect);
        if (exitOrderId == null || exitOrderId.isEmpty()) {
            MomentumTradeLog.note(trade.getTradeId(),
                    "EXIT     SQUARE-OFF FAILED for {} x{}; Zerodha's own square-off will close it",
                    trade.getTradingSymbol(), trade.getFilledQuantity());
            return;
        }
        tradesByOrderId.put(exitOrderId, trade);
        MomentumTradeLog.note(trade.getTradeId(), "EXIT     square-off order {} placed for {} x{}",
                exitOrderId, trade.getTradingSymbol(), trade.getFilledQuantity());
    }

    private void closeTrade(MomentumTrade trade, String orderId, double price, int qty, String reason) {
        trade.onExitFilled(orderId, price, qty, reason, System.currentTimeMillis());
        openTrades.remove(trade.getInstrumentToken());
        pendingTrails.remove(trade.getInstrumentToken());
        closedTrades.add(trade);
        MomentumTradeLog.exit(trade);
        releaseWhenFinished(trade);
    }

    /**
     * Marks an instrument as done for the day. The feed is deliberately NOT dropped here:
     * the trade that just started still needs ticks to fill, trail its stop and exit.
     * Only the right to signal again is withdrawn.
     */
    private void retire(long token, String label) {
        // Held in the aggregator so evaluation stops there too, rather than emitting
        // signals the executor would only throw away.
        aggregator.retireToken(token);
        MomentumTradeLog.note(label, "RETIRE   {} is done for the day; no further signals "
                + "will be taken on it", label);
    }

    /**
     * Queues the instrument's feed for release now that nothing depends on it. Queued
     * rather than done inline because this is reached from the ticker's order-update
     * thread as well as the executor's, and unsubscribing belongs on the executor.
     */
    private void releaseWhenFinished(MomentumTrade trade) {
        long token = trade.getInstrumentToken();
        if (openTrades.containsKey(token) || entryPending.containsKey(token)) return;
        tokensToRelease.offer(token);
    }

    /**
     * The one failure that cannot wait for a CloudWatch alarm to evaluate: a filled
     * position with nothing protecting it. Alerting goes out immediately; the metric and
     * the log line still happen so the alarm and the record both stand.
     */
    private void alertUnprotected(MomentumTrade trade, String reason) {
        if (alerter == null) return;
        alerter.alert(
                "unprotected:" + trade.getTradingSymbol(),
                "UNPROTECTED POSITION: " + trade.getTradingSymbol(),
                trade.getTradingSymbol() + " " + (trade.isBuy() ? "LONG" : "SHORT")
                        + " x" + trade.getFilledQuantity() + " filled at " + trade.getEntryPrice()
                        + " (about " + Math.round(trade.entryValue()) + ") has NO stop order.\n"
                        + "Reason: " + reason + "\n"
                        + "Trade " + trade.getTradeId() + ", entry order " + trade.getEntryOrderId()
                        + ".\nSquare it off by hand, or it rides until "
                        + props.getSquareOffTime() + ".");
    }

    /** Drops finished instruments from the feed. Executor thread only. */
    private void releaseFinishedTokens() {
        Long token;
        while ((token = tokensToRelease.poll()) != null) {
            if (openTrades.containsKey(token) || entryPending.containsKey(token)) continue;
            try {
                tokenReleasedSink.accept(token);
                tokensReleased.increment();
            } catch (Exception e) {
                logger.error("Failed to release instrument {} from the feed", token, e);
            }
        }
    }

    // ---- order updates ------------------------------------------------------

    /**
     * Order updates arrive for every order on the account, including those placed by the
     * other strategies, so anything not in {@link #tradesByOrderId} is ignored.
     *
     * Runs on the ticker's order-update thread. It records state and enqueues follow-up
     * work; it must not make a Kite call itself.
     */
    @Override
    public void onOrderUpdate(Order order) {
        if (order == null || order.orderId == null) return;
        MomentumTrade trade = tradesByOrderId.get(order.orderId);
        if (trade == null) return;

        String status = order.status == null ? "" : order.status.toUpperCase();
        boolean isEntry = order.orderId.equals(trade.getEntryOrderId());

        switch (status) {
            case "COMPLETE" -> {
                if (isEntry) {
                    int qty = parseInt(order.filledQuantity, trade.getRequestedQuantity());
                    double avg = parseDouble(order.averagePrice, trade.getEntryTrigger());
                    trade.onEntryFilled(avg, qty, System.currentTimeMillis());
                    entryPending.remove(trade.getInstrumentToken());
                    openTrades.put(trade.getInstrumentToken(), trade);
                    filled.increment();
                    MomentumTradeLog.entryFilled(trade);
                    // The stop needs a network call, which does not belong on this thread.
                    stopsToPlace.offer(trade);
                } else {
                    int qty = parseInt(order.filledQuantity, trade.getFilledQuantity());
                    double avg = parseDouble(order.averagePrice, trade.getStopTrigger());
                    String reason = order.orderId.equals(trade.getStopOrderId()) ? "STOP_LOSS" : "SQUARE_OFF";
                    closeTrade(trade, order.orderId, avg, qty, reason);
                }
            }
            case "REJECTED" -> {
                rejected.increment();
                if (isEntry) {
                    entryPending.remove(trade.getInstrumentToken());
                    trade.onAborted("entry rejected: " + order.statusMessage);
                    MomentumTradeLog.aborted(trade);
                    releaseWhenFinished(trade);
                } else {
                    unprotected.increment();
                    MomentumTradeLog.stopFailed(trade, trade.recordStopAttempt(),
                            "exchange rejected the stop: " + order.statusMessage);
                    alertUnprotected(trade, "exchange rejected the stop: " + order.statusMessage);
                }
            }
            case "CANCELLED" -> {
                int qty = parseInt(order.filledQuantity, 0);
                if (isEntry) {
                    entryPending.remove(trade.getInstrumentToken());
                    if (qty > 0) {
                        // Cancelled after a partial fill: we hold the part that filled and
                        // it still needs a stop.
                        double avg = parseDouble(order.averagePrice, trade.getEntryTrigger());
                        trade.onEntryFilled(avg, qty, System.currentTimeMillis());
                        openTrades.put(trade.getInstrumentToken(), trade);
                        filled.increment();
                        MomentumTradeLog.entryFilled(trade);
                        stopsToPlace.offer(trade);
                    } else {
                        trade.onAborted("entry cancelled without filling");
                        MomentumTradeLog.aborted(trade);
                        releaseWhenFinished(trade);
                    }
                } else if (qty > 0) {
                    double avg = parseDouble(order.averagePrice, trade.getStopTrigger());
                    closeTrade(trade, order.orderId, avg, qty, "STOP_PARTIAL");
                }
            }
            default -> logger.debug("Order {} for {} is {}", order.orderId, trade.getTradingSymbol(), status);
        }
    }

    // ---- housekeeping -------------------------------------------------------

    /**
     * Cancels entries that never triggered. The signal described a 15-second burst; an
     * order still resting a minute later is no longer that trade, and left alone it can
     * fire hours afterwards on something unrelated.
     */
    private void sweepStalePendingOrders() {
        long ttl = props.getPendingOrderTtlSeconds();
        if (ttl <= 0 || entryPending.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (now - lastSweepMs < props.getPendingSweepIntervalSeconds() * 1000L) return;
        lastSweepMs = now;

        for (MomentumTrade trade : new ArrayList<>(entryPending.values())) {
            if (now - trade.getEntryPlacedAtMs() < ttl * 1000L) continue;
            cancelledStale.increment();
            cancelOrder(trade.getEntryOrderId(), trade, "untriggered after " + ttl + "s");
        }
    }

    private void cancelOrder(String orderId, MomentumTrade trade, String reason) {
        entryPending.remove(trade.getInstrumentToken());
        if (paperMode() || orderId == null || orderId.isEmpty() || isSimulated(orderId)) {
            // Nothing to cancel at the exchange; just record the outcome.
            trade.onAborted(reason);
            MomentumTradeLog.aborted(trade);
            releaseWhenFinished(trade);
            return;
        }
        try {
            acquirePermit();
            kiteConnect.cancelOrder(orderId, Constants.VARIETY_REGULAR);
            trade.onAborted(reason);
            MomentumTradeLog.aborted(trade);
            releaseWhenFinished(trade);
        } catch (Exception | KiteException e) {
            // Most likely it filled between the check and the cancel; the order update
            // will settle it either way.
            MomentumTradeLog.note(trade.getTradeId(), "ABORT    could not cancel {}: {}",
                    orderId, e.getMessage());
        }
    }

    /**
     * Round to the instrument's tick size, in the direction that keeps the level intact:
     * up for a buy trigger so it clears the high, down for a sell stop so it stays below.
     */
    static double roundToTick(double price, double tickSize, boolean roundUp) {
        double tick = tickSize > 0 ? tickSize : DEFAULT_TICK_SIZE;
        double ticks = price / tick;
        double rounded = roundUp ? Math.ceil(ticks - 1e-9) : Math.floor(ticks + 1e-9);
        return Math.round(rounded * tick * 100.0) / 100.0;
    }

    /**
     * A single-leg TradeItem purely so {@link StrategyUtil#isMarginEnough} can price the
     * requirement through Kite's margin API. Never persisted or traded from.
     */
    private TradeItem buildMarginProbe(SymbolRef ref, boolean buy, int qty) {
        LegItem leg = new LegItem();
        leg.setExchange(ref.exchange());
        leg.setSymbol(ref.tradingSymbol());
        leg.setQty(qty);
        leg.setBuysell(buy ? "BUY" : "SELL");

        TradeItem probe = new TradeItem();
        probe.setTradeId("momentum_margin_probe_" + ref.tradingSymbol());
        probe.setReal(true);            // isMarginEnough short-circuits to true otherwise
        probe.setIntraday(props.isIntraday());
        probe.setLegs(new ArrayList<>(List.of(leg)));
        return probe;
    }

    public void logSessionSummary() {
        int winners = 0, losers = 0;
        double gross = 0, charges = 0, biggestWin = 0, biggestLoss = 0;
        for (MomentumTrade t : closedTrades) {
            double p = t.grossPnl();
            double c = MomentumTradeLog.chargesFor(t).total();
            gross += p;
            charges += c;
            double net = p - c;
            if (net > 0) winners++; else losers++;
            if (net > biggestWin) biggestWin = net;
            if (net < biggestLoss) biggestLoss = net;
        }
        int aborted = 0;
        for (MomentumTrade t : closedTrades) {
            if (t.getState() == MomentumTrade.State.ABORTED) aborted++;
        }
        MomentumTradeLog.sessionSummary(closedTrades.size(), openTrades.size(), entryPending.size(),
                aborted, gross, charges, gross - charges, winners, losers, biggestWin, biggestLoss);
    }

    // ---- accessors ----------------------------------------------------------

    /**
     * Registers an order id against a trade. Production does this as a side effect of
     * placing; exposed so the order-update handling can be tested without a Kite session.
     */
    void registerTradeForTest(String orderId, MomentumTrade trade) {
        tradesByOrderId.put(orderId, trade);
        if (orderId.equals(trade.getEntryOrderId())) {
            entryPending.put(trade.getInstrumentToken(), trade);
        }
    }

    public Collection<MomentumTrade> getOpenTrades() {
        return openTrades.values();
    }

    public Collection<MomentumTrade> getPendingEntries() {
        return entryPending.values();
    }

    public Collection<MomentumTrade> getClosedTrades() {
        return closedTrades;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return s == null || s.isBlank() ? fallback : (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double parseDouble(String s, double fallback) {
        try {
            double v = s == null || s.isBlank() ? fallback : Double.parseDouble(s);
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Simple token bucket; blocks this thread only, never the aggregator or reader. */
    private void acquirePermit() {
        double rate = Math.max(0.1, props.getOrdersPerSecond());
        while (true) {
            long now = System.nanoTime();
            permits = Math.min(rate, permits + (now - lastRefillNs) / 1_000_000_000.0 * rate);
            lastRefillNs = now;
            if (permits >= 1) {
                permits -= 1;
                return;
            }
            long waitMs = (long) Math.ceil((1 - permits) / rate * 1000);
            try {
                Thread.sleep(Math.max(1, waitMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean withinTradingWindow() {
        LocalTime now = LocalTime.now(IST);
        try {
            return !now.isBefore(LocalTime.parse(props.getTradeFromTime()))
                    && !now.isAfter(LocalTime.parse(props.getTradeToTime()));
        } catch (Exception e) {
            logger.error("Bad momentum.trade-from-time/trade-to-time, blocking orders", e);
            return false;
        }
    }

    private void rollCountersIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(countersDate)) {
            countersDate = today;
            logSessionSummary();
            ordersToday.clear();
            lastOrderAtMs.clear();
            aggregator.clearRetired();
            tradesByOrderId.clear();
            entryPending.clear();
            openTrades.clear();
            closedTrades.clear();
            pendingTrails.clear();
            squaredOff = false;
            MomentumTradeLog.header();
            logger.info("Momentum daily state reset for {}", today);
        }
    }

    private int totalOrdersToday() {
        int sum = 0;
        for (int v : ordersToday.values()) sum += v;
        return sum;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        double gross = 0, charges = 0;
        for (MomentumTrade t : closedTrades) {
            gross += t.grossPnl();
            charges += MomentumTradeLog.chargesFor(t).total();
        }
        m.put("running", running.get());
        m.put("realOrdersEnabled", realOrdersEnabled.get());
        m.put("paperFills", paperFills.sum());
        m.put("paperExits", paperExits.sum());
        m.put("mode", paperMode() ? "PAPER (logging only)" : "REAL");
        m.put("capitalPerTrade", props.getCapitalPerTrade());
        m.put("leverage", props.getLeverage());
        m.put("positionValue", props.getCapitalPerTrade() * props.getLeverage());
        m.put("stopLossPercent", props.getStopLossPercent());
        m.put("trailStop", props.isTrailStop());
        m.put("signalsReceived", received.sum());
        m.put("entriesPlaced", placed.sum());
        m.put("entriesFilled", filled.sum());
        m.put("stopsPlaced", stopsPlaced.sum());
        m.put("stopsTrailed", stopsTrailed.sum());
        m.put("unprotectedPositions", unprotected.sum());
        m.put("ordersRejected", rejected.sum());
        m.put("cancelledUntriggered", cancelledStale.sum());
        m.put("skippedStale", skippedStale.sum());
        m.put("skippedOutsideHours", skippedOutsideHours.sum());
        m.put("skippedAlreadyInTrade", skippedAlreadyInTrade.sum());
        m.put("skippedRetiredForToday", skippedRetired.sum());
        m.put("instrumentsRetired", aggregator.retiredCount());
        m.put("instrumentsReleased", tokensReleased.sum());
        m.put("dailyCapsApplied", !paperMode());
        m.put("skippedCaps", skippedCaps.sum());
        m.put("skippedAlreadyThroughTrigger", skippedAlreadyThrough.sum());
        m.put("skippedNoMargin", skippedNoMargin.sum());
        m.put("skippedQueueFull", skippedQueueFull.sum());
        m.put("failed", failed.sum());
        m.put("pendingEntries", entryPending.size());
        m.put("openPositions", openTrades.size());
        m.put("closedTrades", closedTrades.size());
        m.put("grossPnl", Math.round(gross * 100) / 100.0);
        m.put("estimatedCharges", Math.round(charges * 100) / 100.0);
        m.put("netPnl", Math.round((gross - charges) * 100) / 100.0);
        return m;
    }

    public String statsLine() {
        double gross = 0, charges = 0;
        for (MomentumTrade t : closedTrades) {
            gross += t.grossPnl();
            charges += MomentumTradeLog.chargesFor(t).total();
        }
        return (paperMode() ? "PAPER " : "REAL ")
                + "signals=" + received.sum() + " placed=" + placed.sum() + " filled=" + filled.sum()
                + " stops=" + stopsPlaced.sum() + " trails=" + stopsTrailed.sum()
                + " closed=" + closedTrades.size() + " open=" + openTrades.size()
                + " pending=" + entryPending.size()
                + " netPnl=" + Math.round(gross - charges)
                + " unprotected=" + unprotected.sum();
    }
}
