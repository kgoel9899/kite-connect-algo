package com.example.kite_connect_test.screener;

import java.time.LocalDate;

/**
 * An unfilled price gap: a band the stock jumped over between two consecutive sessions and
 * has not since traded all the way back through.
 *
 * <p>The band is exclusive of both anchor bars. A gap up on day <i>i</i> spans
 * {@code (high[i-1], low[i])} — every price in between is one nobody transacted at, which is
 * the whole reason the level tends to act as a magnet later.</p>
 */
public record Gap(
        LocalDate date,
        Direction direction,
        double bottom,
        double top,
        double gapPercent,
        double referenceClose,
        double fillPercent
) {

    public enum Direction {
        /** Jumped up: the band sits below the price that created it. Fills on the way down. */
        UP,
        /** Jumped down: the band sits above. Fills on the way back up. */
        DOWN
    }

    public double height() {
        return top - bottom;
    }

    /** Midpoint of the band, the level most often quoted as "the gap". */
    public double midpoint() {
        return (top + bottom) / 2.0;
    }

    /**
     * The edge price has to reach first, coming from the side it left on: the top of an
     * up-gap (approached from above) or the bottom of a down-gap (approached from below).
     */
    public double nearEdge() {
        return direction == Direction.UP ? top : bottom;
    }

    /** The edge that completes the fill. Reaching it closes the gap entirely. */
    public double farEdge() {
        return direction == Direction.UP ? bottom : top;
    }

    public boolean contains(double price) {
        return price >= bottom && price <= top;
    }
}
