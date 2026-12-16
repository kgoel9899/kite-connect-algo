package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Order;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.LongSupplier;

/**
 * Wraps the broker so every call is logged with how long Kite took and how it ended, and
 * counted for the heartbeat. Slow calls (over a second) are logged as warnings.
 */
final class LoggingBroker implements MomentumBroker {

    private static final Logger logger = LoggerFactory.getLogger(LoggingBroker.class);
    private static final long SLOW_MILLIS = 1_000;

    private interface Call<T> { T run() throws Exception; }

    private final MomentumBroker inner;
    private final MomentumStats stats;
    private final LongSupplier clock;

    LoggingBroker(MomentumBroker inner, MomentumStats stats, LongSupplier clock) {
        this.inner = inner;
        this.stats = stats;
        this.clock = clock;
    }

    private <T> T timed(String what, Call<T> call) throws Exception {
        long t0 = clock.getAsLong();
        try {
            T result = call.run();
            long ms = clock.getAsLong() - t0;
            stats.ordersSent.increment();
            if (ms > SLOW_MILLIS) logger.warn("Kite {} -> {} took {} ms (slow)", what, result == null ? "ok" : result, ms);
            else logger.info("Kite {} -> {} in {} ms", what, result == null ? "ok" : result, ms);
            return result;
        } catch (Exception e) {
            stats.ordersFailed.increment();
            logger.warn("Kite {} FAILED after {} ms: {}", what, clock.getAsLong() - t0, e.getMessage());
            throw e;
        }
    }

    @Override
    public String placeLimit(String tradingSymbol, boolean isBuy, int qty, double price) throws Exception {
        return timed(String.format("place LIMIT %s %s x%d at %s", isBuy ? "BUY" : "SELL", tradingSymbol, qty, price),
                () -> inner.placeLimit(tradingSymbol, isBuy, qty, price));
    }

    @Override
    public String placeStopLimit(String tradingSymbol, boolean isBuy, int qty, double trigger, double limit) throws Exception {
        return timed(String.format("place SL %s %s x%d trigger %s limit %s", isBuy ? "BUY" : "SELL", tradingSymbol, qty, trigger, limit),
                () -> inner.placeStopLimit(tradingSymbol, isBuy, qty, trigger, limit));
    }

    @Override
    public void modifyStopLimit(String orderId, int qty, double trigger, double limit) throws Exception {
        timed(String.format("modify SL %s x%d trigger %s limit %s", orderId, qty, trigger, limit), () -> {
            inner.modifyStopLimit(orderId, qty, trigger, limit);
            return null;
        });
    }

    @Override
    public void modifyLimit(String orderId, int qty, double price) throws Exception {
        timed(String.format("modify LIMIT %s x%d to %s", orderId, qty, price), () -> {
            inner.modifyLimit(orderId, qty, price);
            return null;
        });
    }

    @Override
    public void cancel(String orderId) throws Exception {
        timed("cancel " + orderId, () -> {
            inner.cancel(orderId);
            return null;
        });
    }

    @Override
    public Order latest(String orderId) throws Exception {
        long t0 = clock.getAsLong();
        try {
            Order o = inner.latest(orderId);
            logger.info("Kite order history {} -> {} filled {} in {} ms", orderId, o == null ? "none" : o.status,
                    o == null ? "-" : o.filledQuantity, clock.getAsLong() - t0);
            return o;
        } catch (Exception e) {
            logger.warn("Kite order history {} FAILED after {} ms: {}", orderId, clock.getAsLong() - t0, e.getMessage());
            throw e;
        }
    }
}
