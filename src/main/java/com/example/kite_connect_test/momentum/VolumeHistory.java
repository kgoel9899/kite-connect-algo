package com.example.kite_connect_test.momentum;

/**
 * Volumes of one stock's recent signal candles, so a new candle's volume can be compared with the
 * average of the periods just before it. A period with no ticks made no candle and counts as zero
 * volume. Not thread-safe: owned by one shard thread.
 */
final class VolumeHistory {

    private final long lengthMillis;
    private final int periods;
    private final long[] starts;
    private final long[] volumes;
    private int next;
    private long firstStart = Long.MIN_VALUE;

    VolumeHistory(long lengthMillis, int periods) {
        this.lengthMillis = lengthMillis;
        this.periods = periods;
        this.starts = new long[periods];
        this.volumes = new long[periods];
        java.util.Arrays.fill(starts, Long.MIN_VALUE);
    }

    /**
     * Average volume of the {@code periods} candle periods before the one starting at {@code startMillis},
     * or -1 if this stock was not watched for that whole stretch yet.
     */
    double averageBefore(long startMillis) {
        long from = startMillis - periods * lengthMillis;
        if (firstStart == Long.MIN_VALUE || firstStart > from) return -1;
        long sum = 0;
        for (int i = 0; i < periods; i++) {
            if (starts[i] >= from && starts[i] < startMillis) sum += volumes[i];
        }
        return (double) sum / periods;
    }

    /** Records a finished candle. */
    void add(long startMillis, long volume) {
        if (firstStart == Long.MIN_VALUE) firstStart = startMillis;
        starts[next] = startMillis;
        volumes[next] = volume;
        next = (next + 1) % periods;
    }
}
