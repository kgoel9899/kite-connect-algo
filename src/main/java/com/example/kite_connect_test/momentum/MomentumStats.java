package com.example.kite_connect_test.momentum;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters behind the heartbeat log line. Totals run for the whole day; the interval counters
 * are read and reset by every heartbeat. Written from the WebSocket thread, the shard threads
 * and the order workers, so everything is a LongAdder or an atomic max.
 */
final class MomentumStats {

    // whole day
    final LongAdder ticksReceived = new LongAdder();
    final LongAdder ticksHandled = new LongAdder();
    final LongAdder ticksLate = new LongAdder();
    final LongAdder ticksOutOfOrder = new LongAdder();
    final LongAdder jumps = new LongAdder();
    final LongAdder signals = new LongAdder();
    final LongAdder nearMisses = new LongAdder();
    final LongAdder ordersSent = new LongAdder();
    final LongAdder ordersFailed = new LongAdder();
    final LongAdder candles = new LongAdder();
    final LongAdder frames = new LongAdder();

    // since the last heartbeat
    final LongAdder intervalReceived = new LongAdder();
    final LongAdder intervalHandled = new LongAdder();
    final LongAdder intervalLate = new LongAdder();
    final LongAdder intervalJumps = new LongAdder();
    final LongAdder intervalFrames = new LongAdder();
    final AtomicLong intervalMaxQueueLag = new AtomicLong();
    final AtomicLong intervalMaxExchangeDelay = new AtomicLong();
    final AtomicLong intervalMaxFrameSize = new AtomicLong();
    final AtomicLong intervalMaxOrderWait = new AtomicLong();

    static void max(AtomicLong target, long value) {
        long cur;
        while (value > (cur = target.get())) {
            if (target.compareAndSet(cur, value)) return;
        }
    }
}
