package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the window logic against a compressed timeline: 1-second buckets with
 * 300ms of grace instead of 30s/1s, so the same code paths run in a few seconds.
 */
class MomentumAggregatorTest {

    private static final long TOKEN = 738561L;
    private static final long BUCKET_MS = 1000;
    private static final long GRACE_MS = 300;

    private MomentumProperties props;
    private MomentumAggregator aggregator;
    private List<MomentumSignal> signals;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        props.setBucketMillis(BUCKET_MS);
        props.setGraceMillis(GRACE_MS);
        props.setSweepIntervalMillis(20);
        // Sized here rather than per-test: the queue is built in start(), which the
        // aggregator does below, so a later setter would not be picked up.
        props.setQueueCapacity(200_000);
        props.setMinMovePercent(2.0);
        props.setVolumeMultiple(2.0);
        props.setTradeDirection(MomentumProperties.Direction.BOTH);
        props.setMoveBasis(MomentumProperties.MoveBasis.CLOSE_OPEN);

        signals = new CopyOnWriteArrayList<>();
        aggregator = new MomentumAggregator(props);
        aggregator.setSignalSink(signals::add);
        aggregator.start();
    }

    @AfterEach
    void tearDown() {
        aggregator.stop();
    }

    /** Start of the bucket after next, so the whole scenario runs on fresh buckets. */
    private long nextBucketStart() {
        long now = System.currentTimeMillis();
        return ((now / BUCKET_MS) + 1) * BUCKET_MS;
    }

    private void sleepUntil(long epochMs) throws InterruptedException {
        long wait = epochMs - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
    }

    @Test
    void emitsSignalWhenMoveAndVolumeBothQualify() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;

        // B0 is the warm-up window: its first tick only establishes the cumulative
        // volume baseline, so B0 can never itself be traded on.
        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_050, b0 + 400);

        // B1: the reference window. 100 shares traded.
        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);
        aggregator.ingest(TOKEN, 100.2, 10_150, b1 + 600);

        // B2: +3% close over open on 300 shares, i.e. 3x the previous window.
        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.2, 10_250, b2 + 50);
        aggregator.ingest(TOKEN, 103.2, 10_450, b2 + 800);

        // Let B2 pass its deadline and be evaluated.
        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);

        assertEquals(1, signals.size(), "expected exactly one signal, got " + signals);
        MomentumSignal s = signals.get(0);
        assertEquals(TOKEN, s.instrumentToken());
        assertEquals(b2, s.bucketStartMs());
        assertEquals(3.0, s.movePercent(), 0.05);
        assertEquals(300, s.candleVolume());
        assertEquals(100, s.prevCandleVolume());
        assertTrue(s.isUp());
        assertEquals(103.2, s.referencePrice(), 1e-6);
    }

    @Test
    void emitsAShortSignalOnADownMove() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);   // 100 shares

        // B2: -3% close over open on 300 shares.
        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_200, b2 + 50);
        aggregator.ingest(TOKEN, 97.0, 10_400, b2 + 800);

        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);

        assertEquals(1, signals.size(), "expected a short signal, got " + signals);
        MomentumSignal s = signals.get(0);
        assertFalse(s.isUp(), "a down move must produce a short");
        assertEquals(-3.0, s.movePercent(), 0.05);
        // The short entry rests below this low, and its stop above it.
        assertEquals(97.0, s.candleLow(), 1e-6);
        assertEquals(100.0, s.candleHigh(), 1e-6);
    }

    /**
     * One trade per instrument per day: once a name has had its turn it is done, however
     * good the next window looks.
     */
    @Test
    void aRetiredInstrumentNeverSignalsAgain() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;
        long b3 = b2 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);

        // B2 qualifies and fires.
        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_200, b2 + 50);
        aggregator.ingest(TOKEN, 103.0, 10_400, b2 + 800);

        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);
        assertEquals(1, signals.size(), "the first qualifying window must fire");

        // The trade that followed retires the instrument.
        aggregator.retireToken(TOKEN);
        assertTrue(aggregator.isRetired(TOKEN));
        assertEquals(1, aggregator.retiredCount());

        // B3 qualifies just as strongly and must be ignored.
        sleepUntil(b3 + 50);
        aggregator.ingest(TOKEN, 103.0, 10_600, b3 + 50);
        aggregator.ingest(TOKEN, 107.0, 11_000, b3 + 800);

        sleepUntil(b3 + BUCKET_MS + GRACE_MS + 400);
        assertEquals(1, signals.size(), "a retired instrument must not signal again: " + signals);

        // Candles keep being built while retired, because an open position's stop still
        // has to trail against them.
        assertTrue(aggregator.getHistory(TOKEN).stream()
                        .anyMatch(c -> c.getStartTimeMs() == b3),
                "the window after retirement must still be recorded");
    }

    @Test
    void retirementIsClearedForANewSession() {
        aggregator.retireToken(TOKEN);
        assertTrue(aggregator.isRetired(TOKEN));

        aggregator.clearRetired();
        assertFalse(aggregator.isRetired(TOKEN));
        assertEquals(0, aggregator.retiredCount());
    }

    @Test
    void forgettingAnInstrumentReleasesItsCandleState() throws Exception {
        long b0 = nextBucketStart();
        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);
        sleepUntil(b0 + BUCKET_MS + GRACE_MS + 300);
        assertEquals(1, (int) (Integer) aggregator.stats().get("trackedTokens"));

        aggregator.forgetToken(TOKEN);
        Thread.sleep(300);
        assertEquals(0, (int) (Integer) aggregator.stats().get("trackedTokens"),
                "state must be released once the instrument is unsubscribed");
    }

    @Test
    void directionSettingSuppressesTheOtherSide() throws Exception {
        props.setTradeDirection(MomentumProperties.Direction.UP_ONLY);

        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);

        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_200, b2 + 50);
        aggregator.ingest(TOKEN, 97.0, 10_400, b2 + 800);   // qualifies, but downwards

        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);
        assertTrue(signals.isEmpty(), "UP_ONLY must not fire on a down move: " + signals);
    }

    @Test
    void noSignalWhenVolumeDidNotDouble() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);   // 100 shares

        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_150, b2 + 50);
        aggregator.ingest(TOKEN, 105.0, 10_199, b2 + 800);  // +5% but only 99 shares

        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);
        assertTrue(signals.isEmpty(), "volume filter should have blocked this: " + signals);
    }

    @Test
    void noSignalWhenMoveIsBelowThreshold() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);

        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_300, b2 + 50);
        aggregator.ingest(TOKEN, 101.0, 10_500, b2 + 800);  // +1% on 4x volume

        sleepUntil(b2 + BUCKET_MS + GRACE_MS + 400);
        assertTrue(signals.isEmpty(), "move filter should have blocked this: " + signals);
    }

    /**
     * The core late-tick requirement: the next window has already opened, but a tick
     * stamped inside the previous one arrives before its grace deadline. It must land
     * in the window it belongs to, not the live one.
     */
    @Test
    void lateTickInsideGraceIsCountedInItsOwnWindow() throws Exception {
        // Widen the grace so the two hand-offs below are not racing a 300ms deadline.
        props.setGraceMillis(600);

        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        long b2 = b1 + BUCKET_MS;
        long b3 = b2 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);

        sleepUntil(b2 + 50);
        aggregator.ingest(TOKEN, 100.5, 10_150, b2 + 50);

        // A tick for B3 rolls B2 out of the live slot and into its grace period.
        sleepUntil(b3 + 50);
        aggregator.ingest(TOKEN, 100.6, 10_200, b3 + 50);

        // 150ms into B3, a tick stamped near the end of B2 finally shows up.
        sleepUntil(b3 + 150);
        aggregator.ingest(TOKEN, 103.0, 10_550, b2 + 950);

        // B2's deadline is b3 + 600; wait past it.
        sleepUntil(b3 + 600 + 400);

        MomentumCandle b2Candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() == b2)
                .findFirst().orElseThrow();

        assertEquals(2, b2Candle.getTickCount());
        assertEquals(1, b2Candle.getLateTicksAccepted(), "the straggler belongs to B2, not B3");
        assertEquals(103.0, b2Candle.getClose(), 1e-6, "the late tick must set B2's close");
        assertEquals(400, b2Candle.getVolume(), "50 on time + 350 late");
        assertEquals(1L, (long) (Long) aggregator.stats().get("lateTicksAccepted"));

        // B3 only seals at its own deadline, one bucket later.
        sleepUntil(b3 + BUCKET_MS + 600 + 400);
        MomentumCandle b3Candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() == b3)
                .findFirst().orElseThrow();
        assertEquals(1, b3Candle.getTickCount(), "the live window must not absorb the straggler");
        assertEquals(50, b3Candle.getVolume());
    }

    /**
     * When the next window has not started ticking yet, a tick stamped in the previous
     * window that arrives after its end but before the deadline is simply still in the
     * open window. Same outcome, different code path from the test above.
     */
    @Test
    void lateTickIsAbsorbedWhenNextWindowHasNoTicksYet() throws Exception {
        props.setGraceMillis(600);

        long b0 = nextBucketStart();

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b0 + 200);

        sleepUntil(b0 + BUCKET_MS + 150);
        aggregator.ingest(TOKEN, 102.0, 10_400, b0 + 960);

        sleepUntil(b0 + BUCKET_MS + 600 + 400);

        MomentumCandle candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() == b0)
                .findFirst().orElseThrow();
        assertEquals(3, candle.getTickCount());
        assertEquals(102.0, candle.getClose(), 1e-6);
        assertEquals(0L, (long) (Long) aggregator.stats().get("lateTicksDroppedAfterSeal"));
    }

    /**
     * The other half of the requirement: once the window has been closed and executed,
     * a straggler for it is discarded rather than polluting the live window.
     */
    @Test
    void tickArrivingAfterSealIsDroppedNotFoldedIntoCurrentWindow() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b0 + 500);

        // Wait past B0's deadline so it is sealed on the clock.
        sleepUntil(b0 + BUCKET_MS + GRACE_MS + 250);

        // Open B1 with a fresh tick.
        long b1TickTs = Math.max(b1 + 50, System.currentTimeMillis());
        aggregator.ingest(TOKEN, 101.0, 10_200, b1TickTs);

        // A very late tick for the already-executed B0.
        aggregator.ingest(TOKEN, 90.0, 10_250, b0 + 900);

        sleepUntil(b1 + BUCKET_MS + GRACE_MS + 400);

        MomentumCandle b0Candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() == b0)
                .findFirst().orElseThrow();
        assertEquals(2, b0Candle.getTickCount(), "sealed candle must not be reopened");
        assertEquals(100.0, b0Candle.getClose(), 1e-6);

        MomentumCandle b1Candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() >= b1)
                .findFirst().orElseThrow();
        assertEquals(101.0, b1Candle.getLow(), 1e-6, "the 90.0 straggler must not touch the live window");
        assertEquals(1, b1Candle.getTickCount());

        assertEquals(1L, (long) (Long) aggregator.stats().get("lateTicksDroppedAfterSeal"));
    }

    /** A window with no ticks at all must still close on the clock. */
    @Test
    void windowWithNoTicksClosesOnTheClock() throws Exception {
        long b0 = nextBucketStart();

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        // No further ticks; nothing can roll the window forward.
        sleepUntil(b0 + BUCKET_MS + GRACE_MS + 300);

        List<MomentumCandle> history = aggregator.getHistory(TOKEN);
        assertEquals(1, history.size());
        assertTrue(history.get(0).isSealed());
        assertEquals(b0, history.get(0).getStartTimeMs());
    }

    /**
     * After a gap in the feed the next tick's cumulative-volume delta covers the whole
     * gap. That must not be read as a volume spike in the candle it lands in.
     */
    @Test
    void candleAfterAFeedGapIsNotTradedOn() throws Exception {
        long b0 = nextBucketStart();
        long b1 = b0 + BUCKET_MS;
        // b2 is skipped entirely: nothing arrives for it.
        long b3 = b0 + 3 * BUCKET_MS;

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);

        sleepUntil(b1 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_100, b1 + 50);

        // Feed comes back at B3 having missed B2; 5000 shares traded meanwhile.
        sleepUntil(b3 + 50);
        aggregator.ingest(TOKEN, 100.0, 15_100, b3 + 50);
        aggregator.ingest(TOKEN, 105.0, 15_200, b3 + 800);

        sleepUntil(b3 + BUCKET_MS + GRACE_MS + 400);

        MomentumCandle b3Candle = aggregator.getHistory(TOKEN).stream()
                .filter(c -> c.getStartTimeMs() == b3)
                .findFirst().orElseThrow();
        assertFalse(b3Candle.isVolumeReliable(), "gap-spanning volume must be flagged");
        assertTrue(signals.isEmpty(), "a +5% move on gap-inflated volume must not fire: " + signals);
    }

    /**
     * The claim under test: under a burst far heavier than a real session, every tick is
     * processed exactly once, in order, and none is dropped or overwritten.
     *
     * 500 instruments x 200 ticks = 100,000 ticks pushed from two producer threads (the
     * shape you get from two websocket connections, each owning a disjoint set of
     * tokens). A real 1000-instrument session delivers about 1,000 ticks/second.
     */
    @Test
    void processesEveryTickUnderABurstWithoutDroppingOrOverwriting() throws Exception {
        final int tokens = 500;
        final int ticksPerToken = 200;
        final int producers = 2;

        long b0 = nextBucketStart();
        sleepUntil(b0 + 20);
        final long stamp = b0 + 50;

        Thread[] threads = new Thread[producers];
        for (int p = 0; p < producers; p++) {
            final int producer = p;
            threads[p] = new Thread(() -> {
                // Each producer owns a disjoint slice of tokens, so per-token ordering
                // is guaranteed exactly as it is on a single websocket connection.
                for (int i = 0; i < ticksPerToken; i++) {
                    for (long token = producer; token < tokens; token += producers) {
                        aggregator.ingest(token, 100.0 + i * 0.001, 1_000_000 + i, stamp);
                    }
                }
            });
        }
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();

        long expectedTicks = (long) tokens * ticksPerToken;
        Map<String, Object> stats = aggregator.stats();
        assertEquals(expectedTicks, (long) (Long) stats.get("ticksIngested"));
        assertEquals(0L, (long) (Long) stats.get("ticksDroppedQueueFull"),
                "queue capacity was exceeded; raise momentum.queue-capacity");

        // Let the window close so every candle is sealed and readable.
        sleepUntil(b0 + BUCKET_MS + GRACE_MS + 600);

        for (long token = 0; token < tokens; token++) {
            List<MomentumCandle> h = aggregator.getHistory(token);
            assertEquals(1, h.size(), "token " + token + " should have exactly one sealed window");
            MomentumCandle c = h.get(0);
            assertEquals(ticksPerToken, c.getTickCount(),
                    "token " + token + " lost or duplicated ticks");
            // First tick only sets the volume baseline, so the accumulated delta is
            // (ticksPerToken - 1). Any dropped tick would show up here as a short count.
            assertEquals(ticksPerToken - 1, c.getVolume(), "token " + token + " lost volume");
            assertEquals(100.0 + (ticksPerToken - 1) * 0.001, c.getClose(), 1e-9,
                    "token " + token + " did not end on the last tick");
        }

        assertEquals(0L, (long) (Long) stats.get("lateTicksDroppedAfterSeal"));
    }

    /** The first candle after subscribing has no volume baseline and must not trade. */
    @Test
    void firstCandleIsMarkedVolumeUnreliable() throws Exception {
        long b0 = nextBucketStart();

        sleepUntil(b0 + 50);
        aggregator.ingest(TOKEN, 100.0, 10_000, b0 + 50);
        aggregator.ingest(TOKEN, 103.0, 20_000, b0 + 800);

        sleepUntil(b0 + BUCKET_MS + GRACE_MS + 300);

        MomentumCandle candle = aggregator.getHistory(TOKEN).get(0);
        assertFalse(candle.isVolumeReliable());
        assertTrue(signals.isEmpty(), "an unreliable-volume candle must never signal");
    }
}
