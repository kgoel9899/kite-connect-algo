package com.example.kite_connect_test.momentum;

/**
 * Rolling window of (time, price) samples for one instrument.
 *
 * <p>A rolling window rather than fixed 15-second candles: a 0.8% move that starts at :12 and
 * ends at :22 sits in two candles and neither candle shows it, but it is inside one 15-second
 * window. Kite sends at most a few ticks a second per instrument, so the window holds a few
 * dozen samples and a linear min/max scan is cheaper than any cleverer structure.</p>
 *
 * <p>Not thread-safe: each instance is owned by exactly one shard thread.</p>
 */
public final class PriceWindow {

    public enum Signal { NONE, UP, DOWN }

    private final long windowMillis;
    private final double moveFraction;
    private long[] times = new long[32];
    private double[] prices = new double[32];
    private int head = 0;   // index of oldest sample
    private int size = 0;
    /** The extreme the last signal was measured from, for logging. */
    private double lastReference = Double.NaN;
    private long lastSignalAt = Long.MIN_VALUE / 2;

    public PriceWindow(long windowMillis, double movePct) {
        this.windowMillis = windowMillis;
        this.moveFraction = movePct / 100.0;
    }

    /**
     * Adds a tick and reports whether the price moved by at least the threshold from the lowest
     * (UP) or highest (DOWN) price seen in the preceding window.
     */
    public Signal onTick(long timeMillis, double price) {
        if (price <= 0) return Signal.NONE;
        evictOlderThan(timeMillis - windowMillis);
        Signal signal = Signal.NONE;
        if (size > 0) {
            double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
            for (int i = 0; i < size; i++) {
                double p = prices[(head + i) % prices.length];
                if (p < min) min = p;
                if (p > max) max = p;
            }
            if (price >= min * (1 + moveFraction)) {
                signal = Signal.UP;
                lastReference = min;
            } else if (price <= max * (1 - moveFraction)) {
                signal = Signal.DOWN;
                lastReference = max;
            }
        }
        append(timeMillis, price);
        return signal;
    }

    /**
     * True if no signal was acted on in the last window, so one fast move is reported once and
     * not on every tick while it lasts. Call {@link #markSignalled(long)} when a signal is used.
     */
    public boolean cooledDown(long timeMillis) {
        return timeMillis - lastSignalAt >= windowMillis;
    }

    public void markSignalled(long timeMillis) {
        lastSignalAt = timeMillis;
    }

    public double lastReference() {
        return lastReference;
    }

    public int size() {
        return size;
    }

    /** Lowest price in the window, for logs. NaN when empty. */
    public double min() {
        if (size == 0) return Double.NaN;
        double m = Double.MAX_VALUE;
        for (int i = 0; i < size; i++) m = Math.min(m, prices[(head + i) % prices.length]);
        return m;
    }

    /** Highest price in the window, for logs. NaN when empty. */
    public double max() {
        if (size == 0) return Double.NaN;
        double m = -Double.MAX_VALUE;
        for (int i = 0; i < size; i++) m = Math.max(m, prices[(head + i) % prices.length]);
        return m;
    }

    private void evictOlderThan(long cutoff) {
        while (size > 0 && times[head] < cutoff) {
            head = (head + 1) % times.length;
            size--;
        }
    }

    private void append(long timeMillis, double price) {
        if (size == times.length) grow();
        int idx = (head + size) % times.length;
        times[idx] = timeMillis;
        prices[idx] = price;
        size++;
    }

    private void grow() {
        long[] t = new long[times.length * 2];
        double[] p = new double[prices.length * 2];
        for (int i = 0; i < size; i++) {
            t[i] = times[(head + i) % times.length];
            p[i] = prices[(head + i) % prices.length];
        }
        times = t;
        prices = p;
        head = 0;
    }
}
