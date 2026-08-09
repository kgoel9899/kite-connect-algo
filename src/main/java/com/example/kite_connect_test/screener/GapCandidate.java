package com.example.kite_connect_test.screener;

/**
 * A stock the screen wants to show you: it left a gap, the gap is still open, and price has
 * come back to it.
 *
 * @param status         where price sits relative to the band right now
 * @param distancePercent how far the last close is from the near edge, as a percentage of
 *                        that edge. Zero once price is inside the band
 * @param ageDays        calendar days since the gap formed
 * @param openGapCount   how many unfilled gaps this stock has in the lookback window; more
 *                       than one means the level shown is the nearest of several
 */
public record GapCandidate(
        String tradingSymbol,
        long instrumentToken,
        String exchange,
        Gap gap,
        int ageDays,
        double lastClose,
        double distancePercent,
        Status status,
        int openGapCount
) {

    public enum Status {
        /** Price is inside the band: the gap is actively being filled. */
        FILLING,
        /** Price is outside the band but within the configured proximity of its near edge. */
        APPROACHING
    }

    /** How much of the band has been eaten since it formed, 0-100. */
    public double fillPercent() {
        return gap.fillPercent();
    }
}
