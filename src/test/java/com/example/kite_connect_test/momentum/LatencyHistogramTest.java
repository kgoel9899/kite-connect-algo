package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LatencyHistogramTest {

    @Test
    void reportsNoDataBeforeAnythingIsRecorded() {
        LatencyHistogram h = new LatencyHistogram("test");
        assertEquals(0, h.count());
        assertEquals(-1, h.percentile(0.5), "no samples must be distinguishable from a zero latency");
        assertEquals(0, h.mean());
        assertEquals("test=none", h.summary());
    }

    @Test
    void percentilesTrackTheDistribution() {
        LatencyHistogram h = new LatencyHistogram("test");
        // 100 samples: 0..99ms, one each.
        for (int i = 0; i < 100; i++) h.record(i);

        assertEquals(100, h.count());
        assertEquals(49, h.percentile(0.50));
        assertEquals(89, h.percentile(0.90));
        assertEquals(98, h.percentile(0.99));
        assertEquals(99, h.max());
        assertEquals(49.5, h.mean(), 0.01);
    }

    /**
     * The reason this class exists: a single outlier must not be able to disguise itself
     * as typical behaviour, nor typical behaviour hide the outlier.
     */
    @Test
    void oneOutlierMovesTheMaxButNotTheMedian() {
        LatencyHistogram h = new LatencyHistogram("test");
        for (int i = 0; i < 999; i++) h.record(1);
        h.record(5000);

        assertEquals(1, h.percentile(0.50), "the typical case is still 1ms");
        assertEquals(5000, h.max(), "but the stall is not lost");
        assertEquals(1, h.overflowCount(), "and it is counted as over a second");
    }

    @Test
    void samplesBeyondASecondLandInOverflow() {
        LatencyHistogram h = new LatencyHistogram("test");
        h.record(1023);
        h.record(1024);
        h.record(60_000);

        // Three samples, so p<=1/3 targets the first: 1023 is the last exact bucket.
        assertEquals(1023, h.percentile(0.33), "1023 is still bucketed exactly");
        // The other two are past the last bucket and report as the overflow index.
        assertEquals(1024, h.percentile(0.99), "anything beyond a second reports as 1024");
        assertEquals(2, h.overflowCount());
        assertEquals(60_000, h.max(), "the true maximum survives bucketing");
    }

    @Test
    void negativeSamplesAreClampedRatherThanDropped() {
        // A tick whose exchange timestamp is a few ms ahead of the local clock.
        LatencyHistogram h = new LatencyHistogram("test");
        h.record(-5);
        h.record(5);

        assertEquals(2, h.count(), "the observation still counts");
        assertEquals(0, h.percentile(0.5));
        assertEquals(2.5, h.mean(), 0.01);
    }

    @Test
    void resetClearsEverything() {
        LatencyHistogram h = new LatencyHistogram("test");
        for (int i = 0; i < 50; i++) h.record(i);
        h.record(9999);

        h.reset();

        assertEquals(0, h.count());
        assertEquals(-1, h.percentile(0.5));
        assertEquals(0, h.max());
        assertEquals(0, h.overflowCount());
    }

    @Test
    void snapshotCarriesEveryFieldTheHealthReportNeeds() {
        LatencyHistogram h = new LatencyHistogram("test");
        for (int i = 0; i < 100; i++) h.record(i);

        Map<String, Object> s = h.snapshot();
        assertEquals(100L, s.get("count"));
        assertEquals(49L, s.get("p50Ms"));
        assertEquals(89L, s.get("p90Ms"));
        assertEquals(98L, s.get("p99Ms"));
        assertEquals(99L, s.get("maxMs"));
        assertEquals(0L, s.get("overSecond"));
        assertEquals(49.5, (Double) s.get("meanMs"), 0.01);
    }

    // ---- distribution export, for PutMetricData Values/Counts ---------------

    @Test
    void distributionCarriesOnlyNonEmptyBuckets() {
        LatencyHistogram h = new LatencyHistogram("test");
        h.record(1); h.record(1); h.record(1);
        h.record(7);
        h.record(200);

        LatencyHistogram.Distribution d = h.distribution(150);
        assertEquals(List.of(1.0, 7.0, 200.0), d.values());
        assertEquals(List.of(3.0, 1.0, 1.0), d.counts(), "counts pair with values by index");
    }

    @Test
    void anEmptyHistogramProducesAnEmptyDistribution() {
        assertTrue(new LatencyHistogram("test").distribution(150).isEmpty(),
                "nothing measured must send no datapoint, not a zero");
    }

    @Test
    void overflowIsRepresentedByTheObservedMaximum() {
        LatencyHistogram h = new LatencyHistogram("test");
        h.record(5);
        h.record(30_000);

        LatencyHistogram.Distribution d = h.distribution(150);
        assertEquals(List.of(5.0, 30_000.0), d.values(),
                "the overflow bucket reports the real maximum, not the bucket index");
    }

    /** PutMetricData caps a Values/Counts datum at 150 entries. */
    @Test
    void aWideDistributionIsMergedDownToTheLimitWithoutLosingMass() {
        LatencyHistogram h = new LatencyHistogram("test");
        long expected = 0;
        for (int i = 0; i < 1000; i++) {
            h.record(i);
            expected++;
        }

        LatencyHistogram.Distribution d = h.distribution(150);
        assertTrue(d.values().size() <= 150, "must fit the API limit, got " + d.values().size());
        assertEquals(d.values().size(), d.counts().size(), "arrays stay parallel");

        double total = d.counts().stream().mapToDouble(Double::doubleValue).sum();
        assertEquals(expected, total, 1e-9, "merging must preserve every observation");

        // And the shape survives: values stay ordered and span the original range.
        for (int i = 1; i < d.values().size(); i++) {
            assertTrue(d.values().get(i) > d.values().get(i - 1), "values stay ascending");
        }
        assertTrue(d.values().get(d.values().size() - 1) > 900, "the tail is still represented");
    }

    @Test
    void distributionIsUnaffectedByTheLimitWhenItAlreadyFits() {
        LatencyHistogram h = new LatencyHistogram("test");
        for (int i = 0; i < 10; i++) h.record(i);

        assertEquals(10, h.distribution(150).values().size());
        assertEquals(10, h.distribution(10).values().size(), "exactly at the limit is not merged");
    }

    /** Recorded from the websocket reader threads, so concurrent writes must not lose counts. */
    @Test
    void countsAreExactUnderConcurrentWriters() throws Exception {
        LatencyHistogram h = new LatencyHistogram("test");
        int threads = 4, perThread = 25_000;
        CountDownLatch go = new CountDownLatch(1);
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            ts[t] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perThread; i++) h.record(i % 100);
            });
            ts[t].start();
        }
        go.countDown();
        for (Thread t : ts) t.join(TimeUnit.SECONDS.toMillis(30));

        assertEquals((long) threads * perThread, h.count(), "no samples lost to races");
        assertEquals(99, h.max());
    }
}
