package com.example.kite_connect_test.momentum;

/**
 * OHLC candles of a fixed length for one stock, built from ticks. A candle is closed by the
 * first tick of the next period, so a stock that goes silent keeps its last candle open until
 * it trades again. Not thread-safe: owned by one shard thread.
 */
public final class CandleBuilder {

    /** A finished candle. Volume is the change in volume-traded-today inside the candle (0 in LTP mode). */
    public record Candle(long startMillis, double open, double high, double low, double close, long volume, int ticks) {}

    private final long lengthMillis;
    private long start = -1;
    private double open, high, low, close;
    private long volumeAtStart, lastVolume;
    private int ticks;
    /** End of the last candle closed; a late tick from that period or earlier is not put in a new candle. */
    private long closedThrough = Long.MIN_VALUE;
    private long lateTicksDropped;

    public CandleBuilder(long lengthMillis) {
        this.lengthMillis = lengthMillis;
    }

    /** Adds a tick; returns the candle it closed, or null. */
    public Candle onTick(long timeMillis, double price, long volumeToday) {
        long bucket = timeMillis - Math.floorMod(timeMillis, lengthMillis);
        Candle closed = null;
        if (start < 0 && bucket < closedThrough) {   // its candle was already closed by closeIfEnded
            lateTicksDropped++;
            return null;
        }
        if (start >= 0 && bucket > start) {   // an out-of-order tick from an earlier period stays in the current candle
            closed = current();
            closedThrough = start + lengthMillis;
            start = -1;
        }
        if (start < 0) {
            start = bucket;
            open = high = low = price;
            volumeAtStart = lastVolume > 0 ? lastVolume : volumeToday;
            ticks = 0;
        }
        high = Math.max(high, price);
        low = Math.min(low, price);
        close = price;
        if (volumeToday > lastVolume) lastVolume = volumeToday;   // volume today only grows; an out-of-order tick may carry an older figure
        ticks++;
        return closed;
    }

    /**
     * Closes the current candle if it ended at or before {@code cutoffMillis}, for a stock that has not
     * ticked since its candle ended. Returns the closed candle, or null.
     */
    public Candle closeIfEnded(long cutoffMillis) {
        if (start < 0 || start + lengthMillis > cutoffMillis) return null;
        Candle c = current();
        closedThrough = start + lengthMillis;
        start = -1;
        return c;
    }

    /** Ticks that arrived after their candle had been closed and were left out. */
    public long lateTicksDropped() {
        return lateTicksDropped;
    }

    private Candle current() {
        long vol = lastVolume > volumeAtStart ? lastVolume - volumeAtStart : 0;
        return new Candle(start, open, high, low, close, vol, ticks);
    }
}
