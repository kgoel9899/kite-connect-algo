package com.example.kite_connect_test.momentum;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Millisecond latency distribution.
 *
 * A single maximum is close to useless for judging how a feed is performing: one stall
 * during the opening auction poisons the number for the rest of the day, and it says
 * nothing about the typical case. What matters is the shape -- a p50 of 1ms with a p99 of
 * 400ms is a very different system from a p50 of 200ms, even though both can report the
 * same max.
 *
 * Fixed 1ms buckets up to 1023ms, then a single overflow counter. That resolution is where
 * the useful signal is: anything past a second is uniformly bad and does not need to be
 * measured precisely.
 *
 * Recording is a single atomic increment, so it is safe to call from the websocket reader
 * threads and cheap enough for the tick path -- roughly a nanosecond against the ~20ns the
 * {@code System.currentTimeMillis()} that produced the sample already cost.
 */
public final class LatencyHistogram {

    /** Buckets 0..1023 are 1ms each; index 1024 counts everything beyond. */
    private static final int BUCKETS = 1024;
    private static final int OVERFLOW = BUCKETS;

    private final String name;
    private final AtomicLongArray buckets = new AtomicLongArray(BUCKETS + 1);
    private final LongAdder count = new LongAdder();
    private final LongAdder sum = new LongAdder();
    private final AtomicLong max = new AtomicLong(0);

    public LatencyHistogram(String name) {
        this.name = name;
    }

    public void record(long millis) {
        // A negative sample means the two clocks disagree (an exchange timestamp slightly
        // ahead of ours). Treat it as zero rather than discarding the observation.
        long v = millis < 0 ? 0 : millis;
        count.increment();
        sum.add(v);
        buckets.incrementAndGet(v < BUCKETS ? (int) v : OVERFLOW);
        max.accumulateAndGet(v, Math::max);
    }

    public long count() {
        return count.sum();
    }

    /**
     * @param p 0.5 for the median, 0.99 for p99
     * @return the bucket the requested percentile falls in, or -1 when nothing is recorded.
     *         A value of 1024 means it landed in the overflow, i.e. "worse than a second".
     */
    public long percentile(double p) {
        long total = count.sum();
        if (total == 0) return -1;
        long target = (long) Math.ceil(p * total);
        long seen = 0;
        for (int i = 0; i <= OVERFLOW; i++) {
            seen += buckets.get(i);
            if (seen >= target) return i;
        }
        return max.get();
    }

    public double mean() {
        long c = count.sum();
        return c == 0 ? 0 : (double) sum.sum() / c;
    }

    public long max() {
        return max.get();
    }

    public long overflowCount() {
        return buckets.get(OVERFLOW);
    }

    /** Wipes the distribution. Used to expose a rolling window alongside the session total. */
    public void reset() {
        for (int i = 0; i <= OVERFLOW; i++) buckets.set(i, 0);
        count.reset();
        sum.reset();
        max.set(0);
    }

    /**
     * The distribution as parallel value/count arrays.
     *
     * This is what {@code PutMetricData} accepts in its Values and Counts form, and it is
     * strictly better than shipping precomputed percentiles: CloudWatch keeps the shape and
     * computes any percentile at query time, so an alarm can be moved from p99 to p99.9
     * without touching this application. The API caps it at 150 values per metric.
     *
     * Only non-empty buckets are emitted, which for a latency distribution is usually a
     * handful. If there are more than {@code maxValues}, adjacent buckets are merged into
     * that many contiguous groups, each reported at its count-weighted mean.
     */
    public record Distribution(List<Double> values, List<Double> counts) {
        public boolean isEmpty() {
            return values.isEmpty();
        }
    }

    public Distribution distribution(int maxValues) {
        List<Double> values = new ArrayList<>();
        List<Double> counts = new ArrayList<>();
        for (int i = 0; i <= OVERFLOW; i++) {
            long c = buckets.get(i);
            if (c == 0) continue;
            // The overflow bucket has no exact value; the observed maximum is the honest
            // representative for everything that landed beyond the last bucket.
            values.add(i == OVERFLOW ? (double) max.get() : (double) i);
            counts.add((double) c);
        }
        if (values.size() <= maxValues || maxValues < 1) {
            return new Distribution(values, counts);
        }
        return merge(values, counts, maxValues);
    }

    /** Collapses the distribution into {@code target} contiguous groups, preserving mass. */
    private static Distribution merge(List<Double> values, List<Double> counts, int target) {
        List<Double> mergedValues = new ArrayList<>(target);
        List<Double> mergedCounts = new ArrayList<>(target);
        int n = values.size();
        for (int g = 0; g < target; g++) {
            int from = (int) ((long) g * n / target);
            int to = (int) ((long) (g + 1) * n / target);
            if (from >= to) continue;
            double weighted = 0, total = 0;
            for (int i = from; i < to; i++) {
                weighted += values.get(i) * counts.get(i);
                total += counts.get(i);
            }
            if (total == 0) continue;
            mergedValues.add(Math.round(weighted / total * 100.0) / 100.0);
            mergedCounts.add(total);
        }
        return new Distribution(mergedValues, mergedCounts);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        long c = count.sum();
        m.put("count", c);
        m.put("meanMs", Math.round(mean() * 100) / 100.0);
        m.put("p50Ms", percentile(0.50));
        m.put("p90Ms", percentile(0.90));
        m.put("p99Ms", percentile(0.99));
        m.put("maxMs", max.get());
        m.put("overSecond", overflowCount());
        return m;
    }

    /** Compact one-liner for the heartbeat log. */
    public String summary() {
        if (count.sum() == 0) return name + "=none";
        return name + "[p50=" + percentile(0.50)
                + " p90=" + percentile(0.90)
                + " p99=" + percentile(0.99)
                + " max=" + max.get()
                + (overflowCount() > 0 ? " >1s=" + overflowCount() : "")
                + "]";
    }

    public String getName() {
        return name;
    }
}
