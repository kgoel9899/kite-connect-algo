package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.example.kite_connect_test.util.StrategyUtil;
import com.zerodhatech.kiteconnect.KiteConnect;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Turns signals into resting entry orders, on its own thread.
 *
 * <h2>Entry mechanism</h2>
 * A signal does not buy at market. It places a pending stop order just above the high of
 * the window that triggered it, so the position is only taken if the move actually
 * continues through that level. Price that stalls or reverses never fills, which is the
 * whole point of the design: no chasing a print that has already happened.
 *
 * Sizing is capital x leverage. At the defaults that is 20,000 of own capital at 5x for a
 * 1,00,000 position. The 5x is only an assumption for sizing -- the real requirement is
 * checked against Kite's margin API before every order and the trade is skipped if the
 * funds are not there.
 *
 * <h2>Threading</h2>
 * Kept strictly off the aggregator thread: an entry costs a margin check plus an order
 * placement, several hundred milliseconds of blocking network I/O, and stalling the
 * aggregator for that long would let the inbound tick queue back up.
 *
 * Fills arrive asynchronously on the ticker's order-update thread via
 * {@link #onOrderUpdate}, which is the only other thread that touches the pending and
 * open maps; both are concurrent.
 */
@Component
public class MomentumOrderExecutor implements TickListener {

    private static final Logger logger = LoggerFactory.getLogger(MomentumOrderExecutor.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String ORDER_TAG = "momentum15s";
    private static final double DEFAULT_TICK_SIZE = 0.05;

    private final MomentumProperties props;
    private final KiteConnect kiteConnect;
    private final TickerManager tickerManager;

    private BlockingQueue<MomentumSignal> queue;
    private Thread worker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** token -> instrument metadata, populated by the stream service at subscribe time. */
    private final Map<Long, SymbolRef> symbols = new ConcurrentHashMap<>();

    /** Orders sent to Kite that have not filled yet, keyed by Kite order id. */
    private final Map<String, PendingEntry> pendingOrders = new ConcurrentHashMap<>();

    /** Positions actually taken today, keyed by instrument token. */
    private final Map<Long, OpenPosition> openPositions = new ConcurrentHashMap<>();

    private final Map<Long, Long> lastOrderAtMs = new ConcurrentHashMap<>();
    private final Map<Long, Integer> ordersToday = new ConcurrentHashMap<>();
    private volatile LocalDate countersDate = LocalDate.now(IST);
    private long lastSweepMs = 0;

    private final LongAdder received = new LongAdder();
    private final LongAdder placed = new LongAdder();
    private final LongAdder filled = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder cancelledStale = new LongAdder();
    private final LongAdder skippedStale = new LongAdder();
    private final LongAdder skippedOutsideHours = new LongAdder();
    private final LongAdder skippedCooldown = new LongAdder();
    private final LongAdder skippedCaps = new LongAdder();
    private final LongAdder skippedAlreadyThrough = new LongAdder();
    private final LongAdder skippedNoMargin = new LongAdder();
    private final LongAdder skippedQueueFull = new LongAdder();
    private final LongAdder failed = new LongAdder();

    // token bucket
    private double permits;
    private long lastRefillNs;

    public record SymbolRef(String exchange, String tradingSymbol, double tickSize) { }

    /** An order resting at the exchange, waiting for price to reach the trigger. */
    public record PendingEntry(
            String orderId,
            long instrumentToken,
            String exchange,
            String tradingSymbol,
            boolean buy,
            int quantity,
            double triggerPrice,
            double limitPrice,
            long placedAtMs
    ) { }

    /** A filled entry. */
    public record OpenPosition(
            long instrumentToken,
            String tradingSymbol,
            boolean buy,
            int quantity,
            double averagePrice,
            long filledAtMs,
            String orderId
    ) { }

    public MomentumOrderExecutor(MomentumProperties props, KiteConnect kiteConnect, TickerManager tickerManager) {
        this.props = props;
        this.kiteConnect = kiteConnect;
        this.tickerManager = tickerManager;
    }

    public void registerSymbol(long token, String exchange, String tradingSymbol, double tickSize) {
        symbols.put(token, new SymbolRef(exchange, tradingSymbol, tickSize > 0 ? tickSize : DEFAULT_TICK_SIZE));
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) return;
        queue = new ArrayBlockingQueue<>(props.getSignalQueueCapacity());
        permits = props.getOrdersPerSecond();
        lastRefillNs = System.nanoTime();
        worker = new Thread(this::loop, "momentum-order-executor");
        worker.setDaemon(true);
        worker.start();
        logger.info("MomentumOrderExecutor started (dryRun={}, capital={} x{} leverage = {} per position, "
                        + "{} entries/s, daily cap {})",
                props.isDryRun(), props.getCapitalPerTrade(), props.getLeverage(),
                props.getCapitalPerTrade() * props.getLeverage(),
                props.getOrdersPerSecond(), props.getMaxOrdersPerDay());
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        if (worker != null) worker.interrupt();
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

    private void loop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                MomentumSignal signal = queue.poll(500, TimeUnit.MILLISECONDS);
                if (signal != null) handle(signal);
                sweepStalePendingOrders();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                logger.error("momentum order executor loop error", e);
            }
        }
    }

    // ---- placing ------------------------------------------------------------

    private void handle(MomentumSignal signal) {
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

        Long last = lastOrderAtMs.get(token);
        if (last != null && System.currentTimeMillis() - last < props.getPerTokenCooldownSeconds() * 1000L) {
            skippedCooldown.increment();
            return;
        }
        if (ordersToday.getOrDefault(token, 0) >= props.getMaxOrdersPerSymbolPerDay()) {
            skippedCaps.increment();
            return;
        }
        if (totalOrdersToday() >= props.getMaxOrdersPerDay()) {
            skippedCaps.increment();
            logger.warn("Daily order cap of {} reached, ignoring signal for {}", props.getMaxOrdersPerDay(), label);
            return;
        }

        boolean buy = signal.isUp();
        // The entry rests just beyond the extreme of the window that triggered the signal,
        // so it only fills if the move carries on through that level.
        double basis = buy ? signal.candleHigh() : signal.candleLow();
        double bufferedTrigger = buy
                ? basis * (1 + props.getTriggerBufferPercent() / 100.0)
                : basis * (1 - props.getTriggerBufferPercent() / 100.0);
        double triggerPrice = roundToTick(bufferedTrigger, ref.tickSize(), buy);
        double limitPrice = roundToTick(
                buy ? triggerPrice * (1 + props.getLimitBufferPercent() / 100.0)
                    : triggerPrice * (1 - props.getLimitBufferPercent() / 100.0),
                ref.tickSize(), buy);

        // Kite rejects a stop order whose trigger is already on the wrong side of the last
        // price, and taking it as a market order would be exactly the chase this design
        // avoids. If the move ran away during the 16 seconds it took to seal the window,
        // let it go.
        double ltp = tickerManager.getLtpOrElse(token, signal.referencePrice());
        if ((buy && ltp >= triggerPrice) || (!buy && ltp <= triggerPrice)) {
            skippedAlreadyThrough.increment();
            logger.info("Skipping {}: price {} is already through the {} trigger {}",
                    label, ltp, buy ? "long" : "short", triggerPrice);
            return;
        }

        int qty = (int) Math.floor(props.getCapitalPerTrade() * props.getLeverage() / triggerPrice);
        if (qty < 1) {
            skippedCaps.increment();
            logger.warn("Skipping {}: position value {} is below one share at {}",
                    label, props.getCapitalPerTrade() * props.getLeverage(), triggerPrice);
            return;
        }

        logger.info("SIGNAL {} {} move={}% vol={} prevVol={} ratio={}x | trigger {} limit {} qty {} (~{} notional)",
                buy ? "LONG" : "SHORT", label,
                String.format("%.2f", signal.movePercent()),
                signal.candleVolume(), signal.prevCandleVolume(),
                String.format("%.2f", signal.volumeRatio()),
                triggerPrice, limitPrice, qty, Math.round(qty * triggerPrice));

        if (props.isDryRun()) {
            placed.increment();
            lastOrderAtMs.put(token, System.currentTimeMillis());
            ordersToday.merge(token, 1, Integer::sum);
            logger.info("DRY RUN: would rest {} SL {} x{} on {} at trigger {} limit {}",
                    buy ? "BUY" : "SELL", ref.tradingSymbol(), qty, ref.exchange(), triggerPrice, limitPrice);
            return;
        }

        acquirePermit();

        // Verified against Kite rather than assumed: the 5x sizing multiplier is not what
        // every stock actually gets.
        if (!StrategyUtil.isMarginEnough(buildMarginProbe(ref, buy, qty), kiteConnect)) {
            skippedNoMargin.increment();
            logger.warn("Skipping {}: not enough margin for {} x{} at ~{}",
                    label, buy ? "BUY" : "SELL", qty, triggerPrice);
            return;
        }

        // Reserve the slot before the network call so a slow or failed placement cannot be
        // retried into a duplicate position by the next window.
        lastOrderAtMs.put(token, System.currentTimeMillis());
        ordersToday.merge(token, 1, Integer::sum);

        String orderId = StrategyUtil.placeRealEntrySLOrder(ref.exchange(), ref.tradingSymbol(),
                buy, props.isIntraday(), triggerPrice, limitPrice, qty, kiteConnect);
        if (orderId == null || orderId.isEmpty()) {
            failed.increment();
            logger.error("Entry order for {} was not accepted by Kite", label);
            return;
        }

        pendingOrders.put(orderId, new PendingEntry(orderId, token, ref.exchange(), ref.tradingSymbol(),
                buy, qty, triggerPrice, limitPrice, System.currentTimeMillis()));
        placed.increment();
        logger.info("Resting entry order {} for {} {} x{} trigger {} limit {}",
                orderId, buy ? "BUY" : "SELL", ref.tradingSymbol(), qty, triggerPrice, limitPrice);
    }

    /**
     * A single-leg TradeItem purely so {@link StrategyUtil#isMarginEnough} can price the
     * requirement through Kite's margin API. It is never persisted or traded from.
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

    /**
     * Round to the instrument's tick size, away from the market on the entry side, so the
     * trigger never lands inside the level we are trying to break.
     */
    static double roundToTick(double price, double tickSize, boolean roundUp) {
        double tick = tickSize > 0 ? tickSize : DEFAULT_TICK_SIZE;
        double ticks = price / tick;
        double rounded = roundUp ? Math.ceil(ticks - 1e-9) : Math.floor(ticks + 1e-9);
        return Math.round(rounded * tick * 100.0) / 100.0;
    }

    // ---- fills --------------------------------------------------------------

    /**
     * Order updates arrive for every order on the account, including those placed by the
     * other strategies, so anything not in {@link #pendingOrders} is ignored.
     */
    @Override
    public void onOrderUpdate(Order order) {
        if (order == null || order.orderId == null) return;
        PendingEntry entry = pendingOrders.get(order.orderId);
        if (entry == null) return;

        String status = order.status == null ? "" : order.status.toUpperCase();
        switch (status) {
            case "COMPLETE" -> {
                pendingOrders.remove(order.orderId);
                int qty = parseInt(order.filledQuantity, entry.quantity());
                double avg = parseDouble(order.averagePrice, entry.triggerPrice());
                openPositions.put(entry.instrumentToken(), new OpenPosition(
                        entry.instrumentToken(), entry.tradingSymbol(), entry.buy(),
                        qty, avg, System.currentTimeMillis(), order.orderId));
                filled.increment();
                double slippage = entry.buy() ? avg - entry.triggerPrice() : entry.triggerPrice() - avg;
                logger.info("FILLED {} {} x{} at {} (trigger was {}, slippage {} = {}%) order {}",
                        entry.buy() ? "BUY" : "SELL", entry.tradingSymbol(), qty, avg,
                        entry.triggerPrice(), String.format("%.2f", slippage),
                        String.format("%.3f", slippage / entry.triggerPrice() * 100), order.orderId);
            }
            case "REJECTED" -> {
                pendingOrders.remove(order.orderId);
                rejected.increment();
                logger.error("Entry order {} for {} REJECTED: {}",
                        order.orderId, entry.tradingSymbol(), order.statusMessage);
            }
            case "CANCELLED" -> {
                pendingOrders.remove(order.orderId);
                int qty = parseInt(order.filledQuantity, 0);
                if (qty > 0) {
                    // Cancelled after a partial fill: we still hold the part that filled.
                    double avg = parseDouble(order.averagePrice, entry.triggerPrice());
                    openPositions.put(entry.instrumentToken(), new OpenPosition(
                            entry.instrumentToken(), entry.tradingSymbol(), entry.buy(),
                            qty, avg, System.currentTimeMillis(), order.orderId));
                    filled.increment();
                    logger.warn("Entry order {} for {} cancelled after a partial fill of {}/{} at {}",
                            order.orderId, entry.tradingSymbol(), qty, entry.quantity(), avg);
                } else {
                    logger.info("Entry order {} for {} cancelled without filling",
                            order.orderId, entry.tradingSymbol());
                }
            }
            default -> logger.debug("Entry order {} for {} is {}",
                    order.orderId, entry.tradingSymbol(), status);
        }
    }

    /**
     * Cancel entries that never triggered. The signal they came from described a 15-second
     * burst; an order still resting a minute later is no longer that trade, and leaving it
     * there means it can fire hours afterwards on something unrelated.
     */
    private void sweepStalePendingOrders() {
        long ttl = props.getPendingOrderTtlSeconds();
        if (ttl <= 0 || pendingOrders.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (now - lastSweepMs < props.getPendingSweepIntervalSeconds() * 1000L) return;
        lastSweepMs = now;

        for (PendingEntry entry : pendingOrders.values()) {
            if (now - entry.placedAtMs() < ttl * 1000L) continue;
            try {
                acquirePermit();
                kiteConnect.cancelOrder(entry.orderId(), Constants.VARIETY_REGULAR);
                cancelledStale.increment();
                logger.info("Cancelled untriggered entry {} for {} after {}s",
                        entry.orderId(), entry.tradingSymbol(), ttl);
                // The CANCELLED order update removes it from the map; drop it here too in
                // case the update never arrives, so the sweep does not retry forever.
                pendingOrders.remove(entry.orderId());
            } catch (Exception | com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException e) {
                // Most likely it filled between the check and the cancel; the order update
                // will settle it.
                logger.warn("Could not cancel entry {} for {}: {}",
                        entry.orderId(), entry.tradingSymbol(), e.getMessage());
                pendingOrders.remove(entry.orderId());
            }
        }
    }

    // ---- accessors and plumbing ---------------------------------------------

    public Map<String, PendingEntry> getPendingOrders() {
        return pendingOrders;
    }

    public Map<Long, OpenPosition> getOpenPositions() {
        return openPositions;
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
            ordersToday.clear();
            lastOrderAtMs.clear();
            pendingOrders.clear();
            openPositions.clear();
            logger.info("Momentum daily counters reset for {}", today);
        }
    }

    private int totalOrdersToday() {
        int sum = 0;
        for (int v : ordersToday.values()) sum += v;
        return sum;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running.get());
        m.put("dryRun", props.isDryRun());
        m.put("capitalPerTrade", props.getCapitalPerTrade());
        m.put("leverage", props.getLeverage());
        m.put("positionValue", props.getCapitalPerTrade() * props.getLeverage());
        m.put("signalsReceived", received.sum());
        m.put("ordersPlaced", placed.sum());
        m.put("ordersFilled", filled.sum());
        m.put("ordersRejected", rejected.sum());
        m.put("cancelledUntriggered", cancelledStale.sum());
        m.put("skippedStale", skippedStale.sum());
        m.put("skippedOutsideHours", skippedOutsideHours.sum());
        m.put("skippedCooldown", skippedCooldown.sum());
        m.put("skippedCaps", skippedCaps.sum());
        m.put("skippedAlreadyThroughTrigger", skippedAlreadyThrough.sum());
        m.put("skippedNoMargin", skippedNoMargin.sum());
        m.put("skippedQueueFull", skippedQueueFull.sum());
        m.put("failed", failed.sum());
        m.put("ordersToday", totalOrdersToday());
        m.put("pendingOrders", pendingOrders.size());
        m.put("openPositions", openPositions.size());
        m.put("queued", queue == null ? 0 : queue.size());
        return m;
    }

    public String statsLine() {
        return "signals=" + received.sum() + " placed=" + placed.sum() + " filled=" + filled.sum()
                + " rejected=" + rejected.sum() + " cancelledUntriggered=" + cancelledStale.sum()
                + " pending=" + pendingOrders.size() + " open=" + openPositions.size()
                + " noMargin=" + skippedNoMargin.sum() + " alreadyThrough=" + skippedAlreadyThrough.sum();
    }
}
