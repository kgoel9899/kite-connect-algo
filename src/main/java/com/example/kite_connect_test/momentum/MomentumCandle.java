package com.example.kite_connect_test.momentum;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * One fixed-width bucket of one instrument.
 *
 * Mutated only by the shard thread that owns the instrument, then published to
 * readers once sealed, so no synchronisation is needed on the write path.
 */
public final class MomentumCandle {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final long instrumentToken;
    private final long bucketIndex;
    private final long startTimeMs;
    private final long endTimeMs;

    private final double open;
    private double high;
    private double low;
    private double close;

    private long volume;
    private int tickCount;
    private int lateTicksAccepted;

    private long firstTickTimeMs;
    private long lastTickTimeMs;

    /**
     * False when we could not compute a trustworthy volume for this bucket, e.g. the
     * very first candle after subscribing (no baseline cumulative volume) or a
     * cumulative-volume reset mid-candle. Such candles never produce a signal and
     * never serve as the previous-candle baseline.
     */
    private boolean volumeReliable = true;

    private boolean sealed;

    MomentumCandle(long instrumentToken, long bucketIndex, long bucketMillis, double price, long tickTimeMs) {
        this.instrumentToken = instrumentToken;
        this.bucketIndex = bucketIndex;
        this.startTimeMs = bucketIndex * bucketMillis;
        this.endTimeMs = this.startTimeMs + bucketMillis;
        this.open = price;
        this.high = price;
        this.low = price;
        this.close = price;
        this.firstTickTimeMs = tickTimeMs;
        this.lastTickTimeMs = tickTimeMs;
    }

    void applyPrice(double price, long tickTimeMs) {
        if (price > high) high = price;
        if (price < low) low = price;
        // Ticks arrive in exchange order on a given connection, so the newest tick is
        // the close. Guard anyway so an out-of-order straggler cannot rewrite it.
        if (tickTimeMs >= lastTickTimeMs) {
            close = price;
            lastTickTimeMs = tickTimeMs;
        }
        if (tickTimeMs < firstTickTimeMs) firstTickTimeMs = tickTimeMs;
        tickCount++;
    }

    void addVolume(long delta) {
        if (delta > 0) volume += delta;
    }

    void markVolumeUnreliable() {
        volumeReliable = false;
    }

    void markLateTickAccepted() {
        lateTicksAccepted++;
    }

    void seal() {
        sealed = true;
    }

    /** Signed move of the candle in percent, per the configured basis. */
    public double movePercent(MomentumProperties.MoveBasis basis) {
        if (open <= 0) return 0;
        if (basis == MomentumProperties.MoveBasis.EXTREME_FROM_OPEN) {
            double up = high - open;
            double down = open - low;
            double signed = up >= down ? up : -down;
            return signed / open * 100.0;
        }
        return (close - open) / open * 100.0;
    }

    public long getInstrumentToken() { return instrumentToken; }
    public long getBucketIndex() { return bucketIndex; }
    public long getStartTimeMs() { return startTimeMs; }
    public long getEndTimeMs() { return endTimeMs; }
    public double getOpen() { return open; }
    public double getHigh() { return high; }
    public double getLow() { return low; }
    public double getClose() { return close; }
    public long getVolume() { return volume; }
    public int getTickCount() { return tickCount; }
    public int getLateTicksAccepted() { return lateTicksAccepted; }
    public long getFirstTickTimeMs() { return firstTickTimeMs; }
    public long getLastTickTimeMs() { return lastTickTimeMs; }
    public boolean isVolumeReliable() { return volumeReliable; }
    public boolean isSealed() { return sealed; }

    public String getFormattedStart() {
        return Instant.ofEpochMilli(startTimeMs).atZone(IST).format(FMT);
    }

    @Override
    public String toString() {
        return "Candle{" + getFormattedStart()
                + " o=" + open + " h=" + high + " l=" + low + " c=" + close
                + " vol=" + volume + (volumeReliable ? "" : "(unreliable)")
                + " ticks=" + tickCount
                + (lateTicksAccepted > 0 ? " late=" + lateTicksAccepted : "")
                + '}';
    }
}
