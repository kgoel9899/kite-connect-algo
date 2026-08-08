package com.example.kite_connect_test.momentum;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Turns the raw tick stream into fixed-width candles and evaluates the move + volume
 * rule on each completed window.
 *
 * <h2>Threading</h2>
 * There are exactly three threads involved and one rule per thread:
 *
 * <pre>
 *   Kite websocket reader  --ingest()-->  queue  --> aggregator thread --> order executor thread
 * </pre>
 *
 * <ul>
 *   <li><b>Reader thread</b> only allocates a {@link TickEvent} and offers it to the
 *       queue. It never blocks, never does I/O, never runs strategy code. That is what
 *       keeps Kite from dropping us as a slow consumer, which is the usual cause of
 *       lost ticks.</li>
 *   <li><b>Aggregator thread</b> is the sole owner of {@link #states}. Nothing else
 *       reads or writes it, ever, so there are no locks and no visibility questions on
 *       the candle-building path. It also owns the clock: the same loop that consumes
 *       ticks is the one that closes windows, so a tick can never be applied
 *       concurrently with the window it belongs to being sealed.</li>
 *   <li><b>Executor thread</b> receives finished signals and does the blocking network
 *       call, so a slow order can never stall aggregation.</li>
 * </ul>
 *
 * Everything published for outside readers ({@link #history}, {@link #lastSealed},
 * the counters) is written once by the aggregator thread as an immutable value.
 *
 * <h2>Window closing</h2>
 * A window covering [T, T+width) is closed and evaluated once the local clock passes
 * T+width+grace. Between T+width and that deadline the window stays open alongside the
 * new one, so a tick stamped inside it that arrives a second or two late is still
 * counted where it belongs. Once closed, any further tick stamped inside it is dropped
 * and counted, never folded into the live window.
 */
@Component
public class MomentumAggregator {

    private static final Logger logger = LoggerFactory.getLogger(MomentumAggregator.class);

    /** Ticks consumed per batch before re-checking window deadlines. */
    private static final int DRAIN_BATCH = 8192;

    private final MomentumProperties props;

    private volatile BlockingQueue<TickEvent> inbound;
    private volatile Thread worker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Per-instrument candle state. Owned exclusively by the aggregator thread; a plain
     * HashMap on purpose, so that any accidental access from another thread is a bug
     * rather than a silently tolerated race.
     */
    private final Map<Long, TokenState> states = new HashMap<>();

    /** Sealed candles per token, oldest first. Republished as an immutable list on seal. */
    private final Map<Long, List<MomentumCandle>> history = new ConcurrentHashMap<>();
    private final Map<Long, MomentumCandle> lastSealed = new ConcurrentHashMap<>();

    /**
     * Instruments that already produced a trade today and are done for the session.
     * Checked before evaluating, so a retired name costs nothing but the candle build.
     */
    private final java.util.Set<Long> retired = ConcurrentHashMap.newKeySet();

    /** Retired tokens whose state is waiting to be dropped by the aggregator thread. */
    private final java.util.Queue<Long> forgetRequests = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private volatile Consumer<MomentumSignal> signalSink = s -> { };

    /**
     * Called for every completed window, not only the ones that signal. This is what
     * drives stop trailing on positions already open. It runs on the aggregator thread,
     * so implementations must return immediately and do their work elsewhere.
     */
    private volatile Consumer<MomentumCandle> candleSink = c -> { };
    private volatile int trackedTokens = 0;

    // ---- metrics -----------------------------------------------------------
    private final LongAdder ticksIngested = new LongAdder();
    private final LongAdder ticksDroppedQueueFull = new LongAdder();
    private final LongAdder lateTicksAccepted = new LongAdder();
    private final LongAdder lateTicksDropped = new LongAdder();
    private final LongAdder candlesSealed = new LongAdder();
    private final LongAdder signalsEmitted = new LongAdder();
    private final LongAdder syntheticTimestamps = new LongAdder();
    private final LongAdder volumeResets = new LongAdder();
    private final LongAdder overdueSeals = new LongAdder();
    private volatile int maxQueueDepth = 0;

    // ---- latency ------------------------------------------------------------
    //
    // Three different things get conflated as "lag", so they are measured separately:
    //
    //   feed        exchange timestamp -> tick arrives here.  Kite's latency plus the
    //               network. Nothing in this application can improve it.
    //   processing  tick arrives -> aggregator applies it.    Queue wait. This is the
    //               number that says whether THIS code is keeping up.
    //   sealDelay   window deadline -> window actually sealed. Says whether the sweeper is
    //               running on time, which is what makes the strategy fire when it should.
    //
    // Each is kept twice: a rolling copy reset by the heartbeat, so you can see how the
    // system is behaving now, and a session copy that accumulates all day.

    private final LatencyHistogram feedLatencyRolling = new LatencyHistogram("feed");
    private final LatencyHistogram feedLatencySession = new LatencyHistogram("feed");
    private final LatencyHistogram processingLagRolling = new LatencyHistogram("processing");
    private final LatencyHistogram processingLagSession = new LatencyHistogram("processing");
    private final LatencyHistogram sealDelayRolling = new LatencyHistogram("sealDelay");
    private final LatencyHistogram sealDelaySession = new LatencyHistogram("sealDelay");
    private final LatencyHistogram queueDepthRolling = new LatencyHistogram("queueDepth");

    /** Ticks and drops as of the last heartbeat, so rates can be derived. */
    private volatile long lastRateSampleMs = System.currentTimeMillis();
    private volatile long lastRateTickCount = 0;
    private volatile double ticksPerSecond = 0;

    public MomentumAggregator(MomentumProperties props) {
        this.props = props;
    }

    public void setSignalSink(Consumer<MomentumSignal> sink) {
        this.signalSink = sink;
    }

    public void setCandleSink(Consumer<MomentumCandle> sink) {
        this.candleSink = sink;
    }

    /**
     * Retires an instrument for the rest of the session: it will never signal again.
     *
     * Called as soon as a trade is placed on it, while the position may still be open, so
     * candles keep being built for the stop to trail against. The state itself is only
     * released later, via {@link #forgetToken}, once nothing depends on it.
     */
    public void retireToken(long instrumentToken) {
        retired.add(instrumentToken);
    }

    public boolean isRetired(long instrumentToken) {
        return retired.contains(instrumentToken);
    }

    public int retiredCount() {
        return retired.size();
    }

    /**
     * Releases an instrument's candle state. Queued rather than applied directly because
     * the aggregator thread is the sole owner of that map.
     */
    public void forgetToken(long instrumentToken) {
        forgetRequests.offer(instrumentToken);
    }

    /**
     * The rolling histograms, for transports that can carry a whole distribution rather
     * than precomputed percentiles. Reset by {@link #rollMetricsWindow()} after each
     * heartbeat, so a reader sees the interval just ended.
     */
    public LatencyHistogram processingLagRolling() { return processingLagRolling; }
    public LatencyHistogram feedLatencyRolling()   { return feedLatencyRolling; }
    public LatencyHistogram sealDelayRolling()     { return sealDelayRolling; }

    /** Start of a new session: everything retired yesterday is tradeable again. */
    public void clearRetired() {
        retired.clear();
    }

    public synchronized void start() {
        if (running.get()) return;
        // Publish the queue before the flag: ingest() gates on the flag.
        inbound = new LinkedBlockingQueue<>(props.getQueueCapacity());
        running.set(true);
        Thread t = new Thread(this::loop, "momentum-aggregator");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY + 1);
        worker = t;
        t.start();
        logger.info("MomentumAggregator started: {} ms windows, {} ms grace, queue capacity {}",
                props.getBucketMillis(), props.getGraceMillis(), props.getQueueCapacity());
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) return;
        Thread t = worker;
        if (t != null) t.interrupt();
        logger.info("MomentumAggregator stopped. {}", statsLine());
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Called from the websocket reader thread, once per tick. Every tick is queued and
     * later processed in arrival order; nothing is overwritten or coalesced.
     */
    public void ingest(long instrumentToken, double lastPrice, long cumulativeVolume, Long exchangeTimeMs) {
        BlockingQueue<TickEvent> q = inbound;
        if (!running.get() || q == null) return;
        long now = System.currentTimeMillis();

        long ts;
        boolean synthetic;
        if (exchangeTimeMs == null || exchangeTimeMs <= 0
                || Math.abs(now - exchangeTimeMs) > props.getMaxClockSkewMillis()) {
            // Missing timestamp, or one so far from the local clock that bucketing on it
            // would be meaningless. Falls back to arrival time.
            ts = now;
            synthetic = true;
            syntheticTimestamps.increment();
        } else {
            ts = exchangeTimeMs;
            synthetic = false;
            long latency = now - ts;
            feedLatencyRolling.record(latency);
            feedLatencySession.record(latency);
        }

        if (q.offer(new TickEvent(instrumentToken, lastPrice, cumulativeVolume, ts, now, synthetic))) {
            ticksIngested.increment();
        } else {
            // Never block the reader thread. A full queue means aggregation is wedged;
            // losing a tick is strictly better than losing the connection.
            ticksDroppedQueueFull.increment();
        }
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
        BlockingQueue<TickEvent> q = inbound;
        m.put("running", running.get());
        m.put("ticksIngested", ticksIngested.sum());
        m.put("ticksDroppedQueueFull", ticksDroppedQueueFull.sum());
        m.put("lateTicksAccepted", lateTicksAccepted.sum());
        m.put("lateTicksDroppedAfterSeal", lateTicksDropped.sum());
        m.put("candlesSealed", candlesSealed.sum());
        m.put("signalsEmitted", signalsEmitted.sum());
        m.put("syntheticTimestamps", syntheticTimestamps.sum());
        m.put("volumeResets", volumeResets.sum());
        m.put("overdueSeals", overdueSeals.sum());
        m.put("ticksPerSecond", Math.round(ticksPerSecond * 10) / 10.0);
        m.put("queueDepth", q == null ? 0 : q.size());
        m.put("maxQueueDepth", maxQueueDepth);
        m.put("queueCapacity", props.getQueueCapacity());
        m.put("trackedTokens", trackedTokens);
        m.put("retiredTokens", retired.size());
        return m;
    }

    /**
     * Health report with a verdict per metric, so the numbers do not have to be
     * interpreted from memory at the moment something is going wrong.
     *
     * "rolling" covers the period since the last heartbeat; "session" is the whole day.
     */
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        long ingested = ticksIngested.sum();
        long dropped = ticksDroppedQueueFull.sum();
        BlockingQueue<TickEvent> q = inbound;
        int depth = q == null ? 0 : q.size();
        int capacity = props.getQueueCapacity();

        // ---- the headline question: are we losing ticks ----
        Map<String, Object> loss = new LinkedHashMap<>();
        loss.put("ticksIngested", ingested);
        loss.put("ticksDropped", dropped);
        loss.put("dropRatePercent", ingested + dropped == 0 ? 0
                : Math.round((double) dropped / (ingested + dropped) * 1e6) / 1e4);
        loss.put("verdict", dropped == 0 ? "OK"
                : "CRITICAL - ticks are being lost, the aggregator cannot keep up");
        m.put("tickLoss", loss);

        // ---- are we keeping up ----
        Map<String, Object> processing = new LinkedHashMap<>();
        processing.put("rolling", processingLagRolling.snapshot());
        processing.put("session", processingLagSession.snapshot());
        long p99 = processingLagRolling.percentile(0.99);
        processing.put("verdict", verdictFor(p99, 50, 250,
                "queue wait from tick arrival to processing"));
        m.put("processingLag", processing);

        // ---- is the feed itself healthy (not our doing, but worth separating) ----
        Map<String, Object> feed = new LinkedHashMap<>();
        feed.put("rolling", feedLatencyRolling.snapshot());
        feed.put("session", feedLatencySession.snapshot());
        feed.put("note", "exchange timestamp to arrival: Kite plus the network, not this application");
        feed.put("verdict", verdictFor(feedLatencyRolling.percentile(0.99), 1000, 3000,
                "feed latency"));
        m.put("feedLatency", feed);

        // ---- are windows closing on time ----
        Map<String, Object> seal = new LinkedHashMap<>();
        seal.put("rolling", sealDelayRolling.snapshot());
        seal.put("session", sealDelaySession.snapshot());
        seal.put("note", "past the deadline a window actually closed; one sweep interval ("
                + props.getSweepIntervalMillis() + "ms) is normal");
        seal.put("verdict", verdictFor(sealDelayRolling.percentile(0.99),
                props.getSweepIntervalMillis() * 4, 1000, "window seal delay"));
        m.put("sealDelay", seal);

        // ---- headroom ----
        Map<String, Object> queue = new LinkedHashMap<>();
        queue.put("currentDepth", depth);
        queue.put("maxDepthSession", maxQueueDepth);
        queue.put("capacity", capacity);
        queue.put("peakUtilisationPercent", capacity == 0 ? 0
                : Math.round((double) maxQueueDepth / capacity * 1000) / 10.0);
        queue.put("rollingDepth", queueDepthRolling.snapshot());
        queue.put("verdict", maxQueueDepth > capacity * 0.8 ? "CRITICAL - close to dropping ticks"
                : maxQueueDepth > capacity * 0.4 ? "WARN - less headroom than expected"
                : "OK");
        m.put("queue", queue);

        // ---- throughput ----
        Map<String, Object> throughput = new LinkedHashMap<>();
        throughput.put("ticksPerSecond", Math.round(ticksPerSecond * 10) / 10.0);
        throughput.put("trackedInstruments", trackedTokens);
        throughput.put("expectedPerSecond", trackedTokens);   // Kite throttles to about 1/s each
        throughput.put("note", "Kite throttles to roughly one tick per instrument per second");
        m.put("throughput", throughput);

        // ---- data quality ----
        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("lateTicksAccepted", lateTicksAccepted.sum());
        quality.put("lateTicksDroppedAfterSeal", lateTicksDropped.sum());
        quality.put("syntheticTimestamps", syntheticTimestamps.sum());
        quality.put("volumeResets", volumeResets.sum());
        quality.put("overdueSeals", overdueSeals.sum());
        quality.put("verdict", overdueSeals.sum() > 0
                ? "WARN - the aggregator fell behind the feed at least once"
                : syntheticTimestamps.sum() > ingested * 0.01
                ? "WARN - many ticks had no usable exchange timestamp; check the local clock"
                : "OK");
        m.put("dataQuality", quality);

        return m;
    }

    private static String verdictFor(long value, long warnAbove, long criticalAbove, String what) {
        if (value < 0) return "no data yet";
        if (value >= criticalAbove) return "CRITICAL - " + what + " p99 is " + value + "ms";
        if (value >= warnAbove) return "WARN - " + what + " p99 is " + value + "ms";
        return "OK";
    }

    /**
     * Closes the rolling window: recomputes the tick rate and clears the rolling
     * histograms so the next interval reflects the next interval only. Called by the
     * heartbeat, after it has logged.
     */
    public void rollMetricsWindow() {
        long now = System.currentTimeMillis();
        long ticks = ticksIngested.sum();
        long elapsed = now - lastRateSampleMs;
        if (elapsed > 0) {
            ticksPerSecond = (ticks - lastRateTickCount) * 1000.0 / elapsed;
        }
        lastRateSampleMs = now;
        lastRateTickCount = ticks;

        feedLatencyRolling.reset();
        processingLagRolling.reset();
        sealDelayRolling.reset();
        queueDepthRolling.reset();
    }

    public String statsLine() {
        return "ticks=" + ticksIngested.sum()
                + " droppedQueueFull=" + ticksDroppedQueueFull.sum()
                + " lateAccepted=" + lateTicksAccepted.sum()
                + " lateDropped=" + lateTicksDropped.sum()
                + " candles=" + candlesSealed.sum()
                + " signals=" + signalsEmitted.sum()
                + " maxQueueDepth=" + maxQueueDepth
                + " " + processingLagRolling.summary()
                + " " + feedLatencyRolling.summary()
                + " " + sealDelayRolling.summary()
                + " rate=" + Math.round(ticksPerSecond) + "/s";
    }

    // ------------------------------------------------------------------------

    /** Per-instrument state. Touched only by the aggregator thread. */
    private static final class TokenState {
        /** The window currently accepting ticks. */
        MomentumCandle current;
        /** The window that has ended but is still inside its grace period. */
        MomentumCandle closing;
        /** Highest window already sealed. Anything at or below this is dropped on arrival. */
        long highestSealedBucket = Long.MIN_VALUE;
        /** Running day volume; per-window volume is derived as a delta of this. */
        long lastCumulativeVolume = -1;
        /** Window of the most recent tick seen, to detect feed gaps. */
        long lastTickBucket = Long.MIN_VALUE;
        final Deque<MomentumCandle> recent = new ArrayDeque<>();
    }

    /**
     * The single loop that owns both the tick stream and the clock. Consuming ticks and
     * closing windows happen in the same thread, in sequence, so there is no window in
     * which a tick and a seal can interleave.
     */
    private void loop() {
        long sweepInterval = Math.max(10, props.getSweepIntervalMillis());
        long lastSweepMs = 0;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                TickEvent e = inbound.poll(sweepInterval, TimeUnit.MILLISECONDS);
                if (e != null) {
                    int depth = inbound.size() + 1;
                    if (depth > maxQueueDepth) maxQueueDepth = depth;
                    queueDepthRolling.record(depth);
                    apply(e);
                    // Drain what is already waiting, but bound the batch so a burst
                    // cannot starve the window-closing deadline.
                    int drained = 0;
                    while (drained++ < DRAIN_BATCH && (e = inbound.poll()) != null) {
                        apply(e);
                    }
                }
                Long forget;
                while ((forget = forgetRequests.poll()) != null) {
                    // Owned by this thread, so the removal happens here and nowhere else.
                    if (states.remove(forget) != null) {
                        trackedTokens = states.size();
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastSweepMs >= sweepInterval) {
                    sweepAll(now);
                    lastSweepMs = now;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ex) {
                // One bad instrument must never kill the aggregator.
                logger.error("momentum aggregator failed on a tick", ex);
            }
        }
    }

    private void apply(TickEvent e) {
        // How long this tick sat in the queue before we got to it. The single clearest
        // indicator of whether the aggregator is keeping up with the feed.
        long lag = System.currentTimeMillis() - e.receivedTimeMs();
        processingLagRolling.record(lag);
        processingLagSession.record(lag);

        TokenState st = states.get(e.instrumentToken());
        if (st == null) {
            st = new TokenState();
            states.put(e.instrumentToken(), st);
            trackedTokens = states.size();
        }
        long bucket = Math.floorDiv(e.exchangeTimeMs(), props.getBucketMillis());

        // --- volume delta, computed once per tick regardless of target window ---
        long delta = 0;
        boolean deltaKnown = false;
        long cum = e.cumulativeVolume();
        if (cum >= 0) {
            if (st.lastCumulativeVolume < 0) {
                // First tick for this token: no baseline, so whichever window it lands
                // in has an incomplete volume and must not be traded on.
                st.lastCumulativeVolume = cum;
            } else if (cum >= st.lastCumulativeVolume) {
                delta = cum - st.lastCumulativeVolume;
                st.lastCumulativeVolume = cum;
                deltaKnown = true;
            } else {
                // Day rollover, or a reconnect that reset the counter.
                volumeResets.increment();
                st.lastCumulativeVolume = cum;
            }
        }

        // --- route the tick to a window ---
        MomentumCandle target;
        if (st.current != null && st.current.getBucketIndex() == bucket) {
            target = st.current;
        } else if (st.closing != null && st.closing.getBucketIndex() == bucket) {
            // The late tick the strategy explicitly wants to keep: its window has ended
            // but has not passed the grace deadline yet.
            target = st.closing;
            target.markLateTickAccepted();
            lateTicksAccepted.increment();
        } else if (bucket <= st.highestSealedBucket) {
            // Its window was already closed and executed.
            lateTicksDropped.increment();
            return;
        } else if (st.current == null || bucket > st.current.getBucketIndex()) {
            target = openWindow(st, bucket, e);
        } else {
            // Older than the live window and not the one in grace: badly stale.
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

    /** A tick for a newer window arrived: move the live one into grace and open a new one. */
    private MomentumCandle openWindow(TokenState st, long bucket, TickEvent e) {
        if (st.closing != null) {
            // Should not happen: windows are one width apart and the sweep runs every
            // 50ms, so anything in the grace slot is long past its deadline by the time
            // a two-windows-newer tick exists. Reaching here means the aggregator fell
            // behind the feed, so close it now and make that visible.
            overdueSeals.increment();
            seal(st, st.closing);
            st.closing = null;
        }
        st.closing = st.current;
        st.current = new MomentumCandle(e.instrumentToken(), bucket, props.getBucketMillis(),
                e.lastPrice(), e.exchangeTimeMs());
        if (st.lastCumulativeVolume < 0) {
            st.current.markVolumeUnreliable();
        }
        if (st.lastTickBucket != Long.MIN_VALUE && bucket > st.lastTickBucket + 1) {
            // We skipped at least one whole window. Either the feed dropped out (a
            // reconnect, a stall) or the stock simply did not trade. Either way the
            // cumulative-volume delta on this tick covers the entire gap and would land
            // wholly inside this window, faking a volume spike. Do not trade it.
            st.current.markVolumeUnreliable();
        }
        return st.current;
    }

    /**
     * Close every window whose deadline has passed on the local clock. This is what
     * makes the strategy fire at a fixed wall-clock instant even for a stock whose next
     * tick never comes.
     */
    private void sweepAll(long now) {
        long grace = props.getGraceMillis();
        for (TokenState st : states.values()) {
            if (st.closing != null && now >= st.closing.getEndTimeMs() + grace) {
                seal(st, st.closing);
                st.closing = null;
            }
            if (st.current != null && now >= st.current.getEndTimeMs() + grace) {
                // No newer tick arrived to roll us forward, so close it on the clock.
                seal(st, st.current);
                st.current = null;
            }
        }
    }

    private void seal(TokenState st, MomentumCandle candle) {
        // How far past its deadline the window actually closed. Should sit inside one
        // sweep interval; a growing figure means the strategy is acting late.
        long overdue = System.currentTimeMillis() - (candle.getEndTimeMs() + props.getGraceMillis());
        sealDelayRolling.record(overdue);
        sealDelaySession.record(overdue);

        candle.seal();
        if (candle.getBucketIndex() > st.highestSealedBucket) {
            st.highestSealedBucket = candle.getBucketIndex();
        }
        candlesSealed.increment();

        MomentumCandle previous = st.recent.peekLast();
        st.recent.addLast(candle);
        while (st.recent.size() > Math.max(2, props.getHistoryPerToken())) {
            st.recent.removeFirst();
        }
        lastSealed.put(candle.getInstrumentToken(), candle);
        history.put(candle.getInstrumentToken(), List.copyOf(st.recent));

        try {
            // Every window, so open positions can trail their stop even when the window
            // itself is unremarkable.
            candleSink.accept(candle);
        } catch (Exception ex) {
            logger.error("candle sink failed for token {}", candle.getInstrumentToken(), ex);
        }

        evaluate(candle, previous);
    }

    private void evaluate(MomentumCandle candle, MomentumCandle previous) {
        // One trade per instrument per day: a name that has already had its turn is done,
        // however good the next window looks.
        if (retired.contains(candle.getInstrumentToken())) return;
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
                candle.getHigh(),
                candle.getLow(),
                candle.getVolume(),
                previous.getVolume(),
                System.currentTimeMillis());
        signalsEmitted.increment();
        try {
            // Hands off to the executor's queue and returns immediately.
            signalSink.accept(signal);
        } catch (Exception ex) {
            logger.error("signal sink failed for token {}", candle.getInstrumentToken(), ex);
        }
    }
}
