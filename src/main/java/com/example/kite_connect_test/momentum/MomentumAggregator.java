package com.example.kite_connect_test.momentum;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Turns the raw tick stream into fixed 30-second candles and evaluates the
 * move + volume rule on each completed candle.
 *
 * Threading model, which is the whole point of this class:
 *
 *   Kite websocket reader thread  ->  ingest()  ->  bounded per-shard queue
 *                                                        |
 *                                        shard worker thread (one per shard)
 *                                                        |
 *                                            candle state + signal evaluation
 *
 * The reader thread only allocates a {@link TickEvent} and does a non-blocking
 * offer. It never takes a lock held by strategy code, never does I/O, and never
 * blocks -- that is what keeps Kite from disconnecting us as a slow consumer,
 * which is the single most common cause of "lost ticks".
 *
 * A token is pinned to exactly one shard, so all state for that token is owned by
 * one thread and needs no synchronisation on the hot path.
 *
 * Window closing:
 *   A bucket for [T, T+30s) is closed and evaluated once the local clock passes
 *   T+30s+grace (grace defaults to 1s, i.e. "at 31 seconds"). Between T+30s and
 *   T+31s the bucket stays open alongside the new one, so a tick stamped inside
 *   the old window that arrives 1-2 seconds late is still counted. Once the
 *   bucket is sealed, any further tick stamped inside it is dropped and counted
 *   in {@code lateTicksDropped} rather than being folded into the current window.
 */
@Component
public class MomentumAggregator {

    private static final Logger logger = LoggerFactory.getLogger(MomentumAggregator.class);

    private final MomentumProperties props;

    private volatile Shard[] shards;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** Last sealed candle per token, published for the debug endpoints. */
    private final Map<Long, MomentumCandle> lastSealed = new ConcurrentHashMap<>();

    /**
     * Immutable snapshot of the sealed history per token, republished by the owning
     * shard on each seal. Readers never touch the shard's live deque.
     */
    private final Map<Long, List<MomentumCandle>> history = new ConcurrentHashMap<>();

    private volatile Consumer<MomentumSignal> signalSink = s -> { };

    // ---- metrics -----------------------------------------------------------
    private final LongAdder ticksIngested = new LongAdder();
    private final LongAdder ticksDroppedQueueFull = new LongAdder();
    private final LongAdder lateTicksAccepted = new LongAdder();
    private final LongAdder lateTicksDropped = new LongAdder();
    private final LongAdder candlesSealed = new LongAdder();
    private final LongAdder signalsEmitted = new LongAdder();
    private final LongAdder syntheticTimestamps = new LongAdder();
    private final LongAdder volumeResets = new LongAdder();
    private volatile long maxObservedLatencyMs = 0;

    public MomentumAggregator(MomentumProperties props) {
        this.props = props;
    }

    public void setSignalSink(Consumer<MomentumSignal> sink) {
        this.signalSink = sink;
    }

    public synchronized void start() {
        if (running.get()) return;
        int n = Math.max(1, props.getShards());
        Shard[] built = new Shard[n];
        for (int i = 0; i < n; i++) {
            built[i] = new Shard(i);
        }
        // Publish the shard array before flipping the flag: ingest() reads `running`
        // as its gate and would otherwise see a null array.
        shards = built;
        running.set(true);
        for (Shard s : built) {
            s.thread.start();
        }
        logger.info("MomentumAggregator started: {} shards, {} bucket ms, {} ms grace, queue {}/shard",
                n, props.getBucketMillis(), props.getGraceMillis(), props.getShardQueueCapacity());
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        if (shards != null) {
            for (Shard s : shards) s.thread.interrupt();
        }
        logger.info("MomentumAggregator stopped. {}", statsLine());
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Called from the websocket reader thread, once per tick. Must stay allocation-light
     * and lock-light; returns immediately whether or not the tick was accepted.
     */
    public void ingest(long instrumentToken, double lastPrice, long cumulativeVolume, Long exchangeTimeMs) {
        if (!running.get()) return;
        long now = System.currentTimeMillis();

        long ts;
        boolean synthetic;
        if (exchangeTimeMs == null || exchangeTimeMs <= 0
                || Math.abs(now - exchangeTimeMs) > props.getMaxClockSkewMillis()) {
            // Missing timestamp (index packets, or a mode without one) or a timestamp so far
            // from the local clock that bucketing on it would be meaningless.
            ts = now;
            synthetic = true;
            syntheticTimestamps.increment();
        } else {
            ts = exchangeTimeMs;
            synthetic = false;
            long latency = now - ts;
            if (latency > maxObservedLatencyMs) maxObservedLatencyMs = latency;
        }

        TickEvent event = new TickEvent(instrumentToken, lastPrice, cumulativeVolume, ts, now, synthetic);
        Shard shard = shards[shardIndex(instrumentToken)];
        if (shard.queue.offer(event)) {
            ticksIngested.increment();
        } else {
            // Never block the reader thread. A full queue means the aggregation side is
            // wedged; losing the tick is strictly better than losing the connection.
            ticksDroppedQueueFull.increment();
        }
    }

    private int shardIndex(long token) {
        return (int) Math.floorMod(token, shards.length);
    }

    public MomentumCandle getLastSealedCandle(long token) {
        return lastSealed.get(token);
    }

    /** Sealed candles for a token, oldest first. Never includes the still-open window. */
    public List<MomentumCandle> getHistory(long token) {
        return history.getOrDefault(token, List.of());
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running.get());
        m.put("ticksIngested", ticksIngested.sum());
        m.put("ticksDroppedQueueFull", ticksDroppedQueueFull.sum());
        m.put("lateTicksAccepted", lateTicksAccepted.sum());
        m.put("lateTicksDroppedAfterSeal", lateTicksDropped.sum());
        m.put("candlesSealed", candlesSealed.sum());
        m.put("signalsEmitted", signalsEmitted.sum());
        m.put("syntheticTimestamps", syntheticTimestamps.sum());
        m.put("volumeResets", volumeResets.sum());
        m.put("maxObservedLatencyMs", maxObservedLatencyMs);
        List<Integer> depths = new ArrayList<>();
        int tracked = 0;
        if (shards != null) {
            for (Shard s : shards) {
                depths.add(s.queue.size());
                tracked += s.states.size();
            }
        }
        m.put("queueDepths", depths);
        m.put("trackedTokens", tracked);
        return m;
    }

    public String statsLine() {
        return "ticks=" + ticksIngested.sum()
                + " droppedQueueFull=" + ticksDroppedQueueFull.sum()
                + " lateAccepted=" + lateTicksAccepted.sum()
                + " lateDropped=" + lateTicksDropped.sum()
                + " candles=" + candlesSealed.sum()
                + " signals=" + signalsEmitted.sum()
                + " maxLatencyMs=" + maxObservedLatencyMs;
    }

    // ------------------------------------------------------------------------

    /** Per-instrument state. Touched only by its owning shard thread. */
    private static final class TokenState {
        MomentumCandle current;
        /** Previous bucket, still inside its grace period and accepting late ticks. */
        MomentumCandle closing;
        /** Highest bucket index already sealed. Anything <= this is dropped on arrival. */
        long highestSealedBucket = Long.MIN_VALUE;
        /** Running day volume, used to derive per-candle volume as a delta. */
        long lastCumulativeVolume = -1;
        /** Bucket of the most recent tick seen, to detect feed gaps. */
        long lastTickBucket = Long.MIN_VALUE;
        final Deque<MomentumCandle> history = new ArrayDeque<>();
    }

    private final class Shard implements Runnable {
        final int index;
        final BlockingQueue<TickEvent> queue;
        final Map<Long, TokenState> states = new ConcurrentHashMap<>();
        final Thread thread;
        long lastSweepMs = 0;

        Shard(int index) {
            this.index = index;
            this.queue = new ArrayBlockingQueue<>(props.getShardQueueCapacity());
            this.thread = new Thread(this, "momentum-shard-" + index);
            this.thread.setDaemon(true);
            // Aggregation must keep up with the reader; give it a nudge above normal.
            this.thread.setPriority(Thread.NORM_PRIORITY + 1);
        }

        @Override
        public void run() {
            long sweepInterval = Math.max(10, props.getSweepIntervalMillis());
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    TickEvent e = queue.poll(sweepInterval, TimeUnit.MILLISECONDS);
                    if (e != null) {
                        apply(e);
                        // Drain what is already queued before sweeping again, but bound the
                        // batch so a burst cannot starve the window-closing deadline.
                        int drained = 0;
                        while (drained++ < 8192 && (e = queue.poll()) != null) {
                            apply(e);
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastSweepMs >= sweepInterval) {
                        sweep(now);
                        lastSweepMs = now;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception ex) {
                    // One bad instrument must never kill the shard.
                    logger.error("momentum shard {} failed on a tick", index, ex);
                }
            }
        }

        void apply(TickEvent e) {
            TokenState st = states.computeIfAbsent(e.instrumentToken(), k -> new TokenState());
            long bucket = Math.floorDiv(e.exchangeTimeMs(), props.getBucketMillis());

            // --- volume delta, computed once per tick regardless of target bucket ---
            long delta = 0;
            boolean deltaKnown = false;
            long cum = e.cumulativeVolume();
            if (cum >= 0) {
                if (st.lastCumulativeVolume < 0) {
                    // First tick for this token: no baseline, so the bucket it lands in
                    // has an incomplete volume and must not be traded on.
                    st.lastCumulativeVolume = cum;
                } else if (cum >= st.lastCumulativeVolume) {
                    delta = cum - st.lastCumulativeVolume;
                    st.lastCumulativeVolume = cum;
                    deltaKnown = true;
                } else {
                    // Day rollover or a reconnect that reset the counter.
                    volumeResets.increment();
                    st.lastCumulativeVolume = cum;
                }
            }

            // --- route the tick to a bucket ---
            MomentumCandle target;
            if (st.current != null && st.current.getBucketIndex() == bucket) {
                target = st.current;
            } else if (st.closing != null && st.closing.getBucketIndex() == bucket) {
                // The 1-2 second late tick the strategy explicitly wants to keep: its
                // bucket has ended but has not passed the grace deadline yet.
                target = st.closing;
                target.markLateTickAccepted();
                lateTicksAccepted.increment();
            } else if (bucket <= st.highestSealedBucket) {
                // Its window was already closed and executed. Drop it -- folding it into
                // the live window would corrupt the current candle's open/volume.
                lateTicksDropped.increment();
                return;
            } else if (st.current == null || bucket > st.current.getBucketIndex()) {
                rollForward(st, bucket, e);
                target = st.current;
            } else {
                // bucket < current and not the closing one: badly stale, drop.
                lateTicksDropped.increment();
                return;
            }

            target.applyPrice(e.lastPrice(), e.exchangeTimeMs());
            if (deltaKnown) {
                target.addVolume(delta);
            } else {
                target.markVolumeUnreliable();
            }
            if (bucket > st.lastTickBucket) st.lastTickBucket = bucket;
        }

        /** A tick for a newer bucket arrived: move current into the grace slot and open a new one. */
        void rollForward(TokenState st, long bucket, TickEvent e) {
            if (st.closing != null) {
                // Two buckets behind already; the older one is well past its deadline.
                sealCandle(st, st.closing);
                st.closing = null;
            }
            if (st.current != null) {
                st.closing = st.current;
            }
            st.current = new MomentumCandle(e.instrumentToken(), bucket, props.getBucketMillis(),
                    e.lastPrice(), e.exchangeTimeMs());
            if (st.lastCumulativeVolume < 0) {
                st.current.markVolumeUnreliable();
            }
            if (st.lastTickBucket != Long.MIN_VALUE && bucket > st.lastTickBucket + 1) {
                // We skipped at least one whole bucket. Either the feed dropped out (a
                // reconnect, a stall) or the stock simply did not trade. Either way the
                // cumulative-volume delta on this tick covers the entire gap and would
                // land wholly inside this candle, faking a volume spike. Do not trade it.
                st.current.markVolumeUnreliable();
            }
        }

        /**
         * Close every bucket whose deadline (end + grace) has passed on the local clock.
         * This is what makes the strategy fire at a fixed wall-clock instant even for a
         * stock whose next tick never comes.
         */
        void sweep(long now) {
            long grace = props.getGraceMillis();
            for (Map.Entry<Long, TokenState> entry : states.entrySet()) {
                TokenState st = entry.getValue();
                if (st.closing != null && now >= st.closing.getEndTimeMs() + grace) {
                    sealCandle(st, st.closing);
                    st.closing = null;
                }
                if (st.current != null && now >= st.current.getEndTimeMs() + grace) {
                    // No newer tick arrived to roll us forward, so close it on the clock.
                    sealCandle(st, st.current);
                    st.current = null;
                }
            }
        }

        void sealCandle(TokenState st, MomentumCandle candle) {
            candle.seal();
            if (candle.getBucketIndex() > st.highestSealedBucket) {
                st.highestSealedBucket = candle.getBucketIndex();
            }
            candlesSealed.increment();

            MomentumCandle previous = st.history.peekLast();
            st.history.addLast(candle);
            while (st.history.size() > Math.max(2, props.getHistoryPerToken())) {
                st.history.removeFirst();
            }
            lastSealed.put(candle.getInstrumentToken(), candle);
            history.put(candle.getInstrumentToken(), List.copyOf(st.history));

            evaluate(candle, previous);
        }

        void evaluate(MomentumCandle candle, MomentumCandle previous) {
            if (candle.getTickCount() < props.getMinTicksPerCandle()) return;
            if (!candle.isVolumeReliable()) return;
            if (previous == null || !previous.isVolumeReliable()) return;
            if (props.isRequireContiguousPreviousCandle()
                    && previous.getBucketIndex() != candle.getBucketIndex() - 1) {
                // A gap means the stock did not trade for a whole window; there is no
                // meaningful "double the previous volume" to compare against.
                return;
            }
            if (previous.getVolume() < props.getMinPreviousVolume()) return;
            if (candle.getVolume() < props.getVolumeMultiple() * previous.getVolume()) return;

            double move = candle.movePercent(props.getMoveBasis());
            if (Math.abs(move) < props.getMinMovePercent()) return;
            if (move > 0 && props.getTradeDirection() == MomentumProperties.Direction.DOWN_ONLY) return;
            if (move < 0 && props.getTradeDirection() == MomentumProperties.Direction.UP_ONLY) return;

            MomentumSignal signal = new MomentumSignal(
                    candle.getInstrumentToken(),
                    candle.getStartTimeMs(),
                    move,
                    candle.getClose(),
                    candle.getVolume(),
                    previous.getVolume(),
                    System.currentTimeMillis());
            signalsEmitted.increment();
            try {
                signalSink.accept(signal);
            } catch (Exception ex) {
                logger.error("signal sink failed for token {}", candle.getInstrumentToken(), ex);
            }
        }

    }

}
