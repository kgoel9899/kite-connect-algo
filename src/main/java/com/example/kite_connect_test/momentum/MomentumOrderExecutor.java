package com.example.kite_connect_test.momentum;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Consumes signals and places orders, on its own thread.
 *
 * Kept strictly off the aggregation threads: a Kite order round-trip is 100-400ms
 * of blocking network I/O, and stalling a shard thread for that long would let the
 * inbound queue back up and start dropping ticks.
 *
 * Guards applied in order: staleness, market hours, per-token cooldown, per-symbol
 * daily cap, global daily cap, then a token-bucket rate limiter that keeps us under
 * Kite's 10 requests/second budget (which is shared with every other REST call the
 * app makes, hence the conservative default of 5/s).
 */
@Component
public class MomentumOrderExecutor {

    private static final Logger logger = LoggerFactory.getLogger(MomentumOrderExecutor.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final MomentumProperties props;
    private final KiteConnect kiteConnect;

    private BlockingQueue<MomentumSignal> queue;
    private Thread worker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** token -> instrument metadata, populated by the stream service at subscribe time. */
    private final Map<Long, SymbolRef> symbols = new ConcurrentHashMap<>();

    private final Map<Long, Long> lastOrderAtMs = new ConcurrentHashMap<>();
    private final Map<Long, Integer> ordersToday = new ConcurrentHashMap<>();
    private volatile LocalDate countersDate = LocalDate.now(IST);

    private final LongAdder received = new LongAdder();
    private final LongAdder placed = new LongAdder();
    private final LongAdder skippedStale = new LongAdder();
    private final LongAdder skippedOutsideHours = new LongAdder();
    private final LongAdder skippedCooldown = new LongAdder();
    private final LongAdder skippedCaps = new LongAdder();
    private final LongAdder skippedQueueFull = new LongAdder();
    private final LongAdder failed = new LongAdder();

    // token bucket
    private double permits;
    private long lastRefillNs;

    public record SymbolRef(String exchange, String tradingSymbol) { }

    public MomentumOrderExecutor(MomentumProperties props, KiteConnect kiteConnect) {
        this.props = props;
        this.kiteConnect = kiteConnect;
    }

    public void registerSymbol(long token, String exchange, String tradingSymbol) {
        symbols.put(token, new SymbolRef(exchange, tradingSymbol));
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) return;
        queue = new ArrayBlockingQueue<>(props.getSignalQueueCapacity());
        permits = props.getOrdersPerSecond();
        lastRefillNs = System.nanoTime();
        worker = new Thread(this::loop, "momentum-order-executor");
        worker.setDaemon(true);
        worker.start();
        logger.info("MomentumOrderExecutor started (dryRun={}, notional={}, {} orders/s, daily cap {})",
                props.isDryRun(), props.getNotionalPerTrade(), props.getOrdersPerSecond(), props.getMaxOrdersPerDay());
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        if (worker != null) worker.interrupt();
        logger.info("MomentumOrderExecutor stopped. {}", statsLine());
    }

    /** Called from a shard thread. Non-blocking by contract. */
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
                if (signal == null) continue;
                handle(signal);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                logger.error("momentum order executor loop error", e);
            }
        }
    }

    private void handle(MomentumSignal signal) {
        rollCountersIfNewDay();

        SymbolRef ref = symbols.get(signal.instrumentToken());
        String label = ref == null ? String.valueOf(signal.instrumentToken()) : ref.tradingSymbol();

        long age = System.currentTimeMillis() - signal.sealedAtMs();
        if (age > props.getMaxSignalAgeMillis()) {
            skippedStale.increment();
            logger.warn("Dropping stale signal for {} ({} ms old, price has moved on)", label, age);
            return;
        }
        if (!withinTradingWindow()) {
            skippedOutsideHours.increment();
            return;
        }
        if (ref == null) {
            failed.increment();
            logger.error("No instrument metadata for token {}, cannot place order", signal.instrumentToken());
            return;
        }

        Long last = lastOrderAtMs.get(signal.instrumentToken());
        if (last != null && System.currentTimeMillis() - last < props.getPerTokenCooldownSeconds() * 1000L) {
            skippedCooldown.increment();
            return;
        }
        int perSymbol = ordersToday.getOrDefault(signal.instrumentToken(), 0);
        if (perSymbol >= props.getMaxOrdersPerSymbolPerDay()) {
            skippedCaps.increment();
            return;
        }
        if (totalOrdersToday() >= props.getMaxOrdersPerDay()) {
            skippedCaps.increment();
            logger.warn("Daily order cap of {} reached, ignoring signal for {}", props.getMaxOrdersPerDay(), label);
            return;
        }

        int qty = (int) Math.floor(props.getNotionalPerTrade() / Math.max(signal.referencePrice(), 0.05));
        if (qty < 1) qty = 1;

        boolean buy = signal.isUp();
        logger.info("SIGNAL {} {} move={}% vol={} prevVol={} ratio={}x price={} qty={}",
                buy ? "LONG" : "SHORT", label,
                String.format("%.2f", signal.movePercent()),
                signal.candleVolume(), signal.prevCandleVolume(),
                String.format("%.2f", signal.volumeRatio()),
                signal.referencePrice(), qty);

        // Reserve the slot before the network call so a slow/failed call cannot be
        // retried into a duplicate position by the next candle.
        lastOrderAtMs.put(signal.instrumentToken(), System.currentTimeMillis());
        ordersToday.merge(signal.instrumentToken(), 1, Integer::sum);

        if (props.isDryRun()) {
            placed.increment();
            logger.info("DRY RUN: would place {} {} x{} on {}", buy ? "BUY" : "SELL", ref.tradingSymbol(), qty, ref.exchange());
            return;
        }

        acquirePermit();
        try {
            OrderParams params = new OrderParams();
            params.exchange = ref.exchange();
            params.tradingsymbol = ref.tradingSymbol();
            params.transactionType = buy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
            params.orderType = Constants.ORDER_TYPE_MARKET;
            params.product = props.isIntraday() ? Constants.PRODUCT_MIS : Constants.PRODUCT_CNC;
            params.quantity = qty;
            params.validity = Constants.VALIDITY_DAY;
            params.tag = "momentum30s";
            Order order = kiteConnect.placeOrder(params, Constants.VARIETY_REGULAR);
            placed.increment();
            logger.info("Placed momentum order {} for {} {} x{}", order.orderId, params.transactionType,
                    ref.tradingSymbol(), qty);
        } catch (Exception | KiteException e) {
            failed.increment();
            logger.error("Failed to place momentum order for {}", ref.tradingSymbol(), e);
        }
    }

    /** Simple token bucket; blocks this thread only, never a shard or reader thread. */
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
        m.put("signalsReceived", received.sum());
        m.put("ordersPlaced", placed.sum());
        m.put("skippedStale", skippedStale.sum());
        m.put("skippedOutsideHours", skippedOutsideHours.sum());
        m.put("skippedCooldown", skippedCooldown.sum());
        m.put("skippedCaps", skippedCaps.sum());
        m.put("skippedQueueFull", skippedQueueFull.sum());
        m.put("failed", failed.sum());
        m.put("ordersToday", totalOrdersToday());
        m.put("pending", queue == null ? 0 : queue.size());
        return m;
    }

    public String statsLine() {
        return "signals=" + received.sum() + " placed=" + placed.sum() + " failed=" + failed.sum()
                + " stale=" + skippedStale.sum() + " cooldown=" + skippedCooldown.sum()
                + " caps=" + skippedCaps.sum();
    }
}
