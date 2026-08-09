package com.example.kite_connect_test.screener;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Finds unfilled gaps in a daily series and decides whether price has come back to one.
 *
 * <p>Pure arithmetic over {@link DailyBar}s — no Kite, no network, no clock. Every rule the
 * screen applies lives here so it can be tested against handwritten series.</p>
 *
 * <h2>What counts as a gap</h2>
 * Two consecutive sessions whose ranges do not overlap. Gapping up means
 * {@code low[i] > high[i-1]}, leaving the band between them untraded. Note this is the
 * range-to-range definition, not close-to-open: a stock that opens above the previous close
 * but dips back to touch it has not left a gap, because the prices in between did trade.
 *
 * <h2>What counts as filled</h2>
 * A later session trading through the far edge — for an up-gap, any subsequent low at or
 * below the pre-gap high. Filled gaps are discarded outright; they have already done the
 * thing that made them interesting. Partial progress is kept as {@code fillPercent}.
 *
 * <h2>Why big gaps are excluded</h2>
 * A 1:2 split shows up as a flawless 50% "gap down" that will never fill. Corporate actions
 * are indistinguishable from real gaps in a bare OHLC series, so anything wider than
 * {@code maxGapPercent} is treated as an adjustment artefact rather than a trading event.
 * This does discard the occasional genuine 30% news gap, which is the right trade: a screen
 * full of splits is useless, and those names are not subtle enough to need a screen anyway.
 */
public final class GapDetector {

    private GapDetector() {
    }

    /** Everything the screen needs to make a decision, so callers pass one object. */
    public record Config(
            double minGapPercent,
            double maxGapPercent,
            double proximityPercent,
            int minAgeDays,
            double minPrice,
            double maxPrice,
            long minAvgVolume
    ) {
    }

    /**
     * Runs the whole screen for one instrument.
     *
     * @param bars ascending by date; the last entry is treated as "now"
     * @return the candidate to show, or null if this stock does not qualify
     */
    public static GapCandidate evaluate(String tradingSymbol, long token, String exchange,
                                        List<DailyBar> bars, Config cfg) {
        List<DailyBar> clean = sanitise(bars);
        if (clean.size() < 3) return null;

        DailyBar latest = clean.get(clean.size() - 1);
        double lastClose = latest.close();
        if (lastClose < cfg.minPrice() || lastClose > cfg.maxPrice()) return null;
        if (averageVolume(clean) < cfg.minAvgVolume()) return null;

        List<Gap> open = findOpenGaps(clean, cfg);
        if (open.isEmpty()) return null;

        // Of the open gaps, the one price is closest to is the only one worth showing.
        Gap nearest = null;
        double bestDistance = Double.MAX_VALUE;
        for (Gap g : open) {
            double d = Math.abs(distancePercent(g, lastClose));
            if (d < bestDistance) {
                bestDistance = d;
                nearest = g;
            }
        }

        GapCandidate.Status status = statusOf(nearest, lastClose, cfg.proximityPercent());
        if (status == null) return null;

        int age = (int) ChronoUnit.DAYS.between(nearest.date(), latest.date());
        return new GapCandidate(tradingSymbol, token, exchange, nearest, age, lastClose,
                distancePercent(nearest, lastClose), status, open.size());
    }

    /**
     * Every gap in the series that is still open, newest first.
     *
     * <p>O(n²) in the worst case, because each gap needs the extreme of everything after it.
     * With ~250 bars and gaps being rare that is nothing; it is written for clarity rather
     * than to save microseconds the network call dwarfs anyway.</p>
     */
    public static List<Gap> findOpenGaps(List<DailyBar> bars, Config cfg) {
        List<Gap> gaps = new ArrayList<>();

        for (int i = 1; i < bars.size(); i++) {
            DailyBar prev = bars.get(i - 1);
            DailyBar cur = bars.get(i);

            Gap.Direction direction;
            double bottom;
            double top;
            if (cur.low() > prev.high()) {
                direction = Gap.Direction.UP;
                bottom = prev.high();
                top = cur.low();
            } else if (cur.high() < prev.low()) {
                direction = Gap.Direction.DOWN;
                bottom = cur.high();
                top = prev.low();
            } else {
                continue;
            }

            double gapPercent = (top - bottom) / prev.close() * 100.0;
            if (gapPercent < cfg.minGapPercent() || gapPercent > cfg.maxGapPercent()) continue;

            // The gap needs time to become a level worth watching; yesterday's is just noise.
            if (ChronoUnit.DAYS.between(cur.date(), bars.get(bars.size() - 1).date()) < cfg.minAgeDays()) {
                continue;
            }

            // How far into the band has price come since? The gap bar itself cannot fill its
            // own gap -- its low (or high) *is* the near edge -- so the walk starts after it.
            double penetration = 0;
            boolean closed = false;
            for (int j = i + 1; j < bars.size(); j++) {
                DailyBar b = bars.get(j);
                if (direction == Gap.Direction.UP) {
                    if (b.low() <= bottom) { closed = true; break; }
                    if (b.low() < top) penetration = Math.max(penetration, top - b.low());
                } else {
                    if (b.high() >= top) { closed = true; break; }
                    if (b.high() > bottom) penetration = Math.max(penetration, b.high() - bottom);
                }
            }
            if (closed) continue;

            double height = top - bottom;
            double fillPercent = height <= 0 ? 0 : Math.min(100.0, penetration / height * 100.0);
            gaps.add(new Gap(cur.date(), direction, bottom, top, gapPercent, prev.close(), fillPercent));
        }

        gaps.sort(Comparator.comparing(Gap::date).reversed());
        return gaps;
    }

    /**
     * Where price sits relative to the band, or null if it is nowhere near it.
     *
     * <p>Approach is directional on purpose. An up-gap is only interesting while price is
     * above it coming down; a stock that has already broken below the band is not "about to
     * fill it", it has blown through and the level has stopped meaning anything.</p>
     */
    static GapCandidate.Status statusOf(Gap gap, double lastClose, double proximityPercent) {
        if (gap.contains(lastClose)) return GapCandidate.Status.FILLING;

        double edge = gap.nearEdge();
        if (gap.direction() == Gap.Direction.UP) {
            if (lastClose < gap.bottom()) return null;          // gone straight through
            double away = (lastClose - edge) / edge * 100.0;
            return away <= proximityPercent ? GapCandidate.Status.APPROACHING : null;
        } else {
            if (lastClose > gap.top()) return null;
            double away = (edge - lastClose) / edge * 100.0;
            return away <= proximityPercent ? GapCandidate.Status.APPROACHING : null;
        }
    }

    /** Signed distance from the last close to the near edge, as a percentage of that edge. */
    static double distancePercent(Gap gap, double lastClose) {
        if (gap.contains(lastClose)) return 0;
        double edge = gap.nearEdge();
        return (lastClose - edge) / edge * 100.0;
    }

    /**
     * Drops malformed rows and anything out of order. Kite returns the occasional zeroed bar
     * for a halted session, and one of those invents two gaps that never existed.
     */
    static List<DailyBar> sanitise(List<DailyBar> bars) {
        List<DailyBar> out = new ArrayList<>(bars.size());
        LocalDate previous = null;
        for (DailyBar b : bars) {
            if (b == null || !b.isValid()) continue;
            if (previous != null && !b.date().isAfter(previous)) continue;
            out.add(b);
            previous = b.date();
        }
        return out;
    }

    static double averageVolume(List<DailyBar> bars) {
        int from = Math.max(0, bars.size() - 20);
        long total = 0;
        for (int i = from; i < bars.size(); i++) total += bars.get(i).volume();
        int n = bars.size() - from;
        return n == 0 ? 0 : (double) total / n;
    }
}
