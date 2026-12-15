package com.example.kite_connect_test.momentum;

import java.util.ArrayDeque;
import java.util.function.LongSupplier;

/**
 * Sliding-window limiter for order requests. Kite allows 10 orders a second and 400 a minute
 * per client ID, shared by every app on the account, and answers 429 above that; this keeps
 * the strategy safely below both.
 */
public final class OrderRateLimiter {

    private final int perSecond;
    private final int perMinute;
    private final LongSupplier clock;
    private final ArrayDeque<Long> sent = new ArrayDeque<>();

    public OrderRateLimiter(int perSecond, int perMinute, LongSupplier clockMillis) {
        this.perSecond = perSecond;
        this.perMinute = perMinute;
        this.clock = clockMillis;
    }

    /** Milliseconds to wait before the next request may go; 0 means it may go now and is counted. */
    public synchronized long tryAcquire() {
        long now = clock.getAsLong();
        while (!sent.isEmpty() && sent.peekFirst() <= now - 60_000) sent.pollFirst();
        if (sent.size() >= perMinute) {
            return sent.peekFirst() + 60_000 - now + 1;
        }
        int inLastSecond = 0;
        Long oldestInSecond = null;
        for (var it = sent.descendingIterator(); it.hasNext(); ) {
            long t = it.next();
            if (t <= now - 1000) break;
            inLastSecond++;
            oldestInSecond = t;
        }
        if (inLastSecond >= perSecond) {
            return oldestInSecond + 1000 - now + 1;
        }
        sent.addLast(now);
        return 0;
    }

    /** Blocks until a request may go. */
    public void acquire() throws InterruptedException {
        long wait;
        while ((wait = tryAcquire()) > 0) {
            Thread.sleep(Math.max(1, wait));
        }
    }
}
