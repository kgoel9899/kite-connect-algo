package com.example.kite_connect_test.screener;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The screen is only as good as this class: everything else is a network call and a table.
 * Each case is a handwritten series, so a rule change that alters what qualifies shows up
 * here rather than as a silently different list on the screen.
 */
class GapDetectorTest {

    private static final LocalDate START = LocalDate.of(2025, 1, 1);

    /** Permissive config, so each test constrains only the thing it is about. */
    private static GapDetector.Config cfg() {
        return new GapDetector.Config(1.0, 25.0, 2.0, 0, 0, 1_000_000, 0);
    }

    private static class Series {
        final List<DailyBar> bars = new ArrayList<>();

        Series add(double open, double high, double low, double close) {
            return add(open, high, low, close, 100_000);
        }

        Series add(double open, double high, double low, double close, long volume) {
            bars.add(new DailyBar(START.plusDays(bars.size()), open, high, low, close, volume));
            return this;
        }

        /** A flat bar at a price, for padding out a series. */
        Series flat(double price) {
            return add(price, price * 1.005, price * 0.995, price);
        }

        Series flat(double price, int times) {
            for (int i = 0; i < times; i++) flat(price);
            return this;
        }
    }

    // ---- detection ---------------------------------------------------------

    @Test
    void findsAGapUpAndSpansTheUntradedBand() {
        Series s = new Series();
        s.add(100, 102, 99, 101);        // high 102
        s.add(106, 108, 105, 107);       // low 105 -> band is 102..105
        s.flat(107, 5);

        List<Gap> gaps = GapDetector.findOpenGaps(s.bars, cfg());

        assertEquals(1, gaps.size());
        Gap g = gaps.get(0);
        assertEquals(Gap.Direction.UP, g.direction());
        assertEquals(102, g.bottom(), 1e-9);
        assertEquals(105, g.top(), 1e-9);
        // 3 points of band against a 101 close.
        assertEquals(2.97, g.gapPercent(), 0.01);
    }

    @Test
    void findsAGapDownWithTheBandAbove() {
        Series s = new Series();
        s.add(100, 102, 99, 101);        // low 99
        s.add(96, 97, 95, 96);           // high 97 -> band is 97..99
        s.flat(96, 5);

        Gap g = GapDetector.findOpenGaps(s.bars, cfg()).get(0);
        assertEquals(Gap.Direction.DOWN, g.direction());
        assertEquals(97, g.bottom(), 1e-9);
        assertEquals(99, g.top(), 1e-9);
    }

    /**
     * The distinction that matters most: opening above yesterday's close is not a gap if the
     * ranges still overlap, because every price in between actually traded.
     */
    @Test
    void anOverlappingRangeIsNotAGapHoweverBigTheJumpInCloses() {
        Series s = new Series();
        s.add(100, 105, 99, 100);
        s.add(104, 112, 103, 111);       // opens well up, but 103 < 105: ranges overlap
        s.flat(111, 5);

        assertTrue(GapDetector.findOpenGaps(s.bars, cfg()).isEmpty(),
                "close-to-open jumps are not gaps; only untraded bands are");
    }

    // ---- filling -----------------------------------------------------------

    @Test
    void aGapTradedFullyThroughIsDiscarded() {
        Series s = new Series();
        s.add(100, 102, 99, 101);
        s.add(106, 108, 105, 107);       // band 102..105
        s.add(104, 105, 101, 102);       // low 101 <= 102: closed
        s.flat(102, 3);

        assertTrue(GapDetector.findOpenGaps(s.bars, cfg()).isEmpty(),
                "a filled gap has already done the interesting thing");
    }

    @Test
    void partialPenetrationIsKeptAndMeasured() {
        Series s = new Series();
        s.add(100, 102, 99, 101);
        s.add(106, 108, 105, 107);       // band 102..105, height 3
        s.add(106, 107, 104, 105);       // dips to 104: 1 of 3 eaten
        s.flat(105, 3);

        Gap g = GapDetector.findOpenGaps(s.bars, cfg()).get(0);
        assertEquals(33.33, g.fillPercent(), 0.1);
    }

    @Test
    void theGapBarItselfCannotFillItsOwnGap() {
        // The gap bar's low IS the near edge, so a naive walk starting at i would report it
        // as instantly 0%-filled-but-touched, or worse, closed.
        Series s = new Series();
        s.add(100, 102, 99, 101);
        s.add(106, 108, 105, 107);
        s.flat(107, 3);

        Gap g = GapDetector.findOpenGaps(s.bars, cfg()).get(0);
        assertEquals(0, g.fillPercent(), 1e-9);
    }

    // ---- status ------------------------------------------------------------

    @Test
    void priceInsideTheBandIsFilling() {
        Gap g = new Gap(START, Gap.Direction.UP, 100, 105, 5, 100, 0);
        assertEquals(GapCandidate.Status.FILLING, GapDetector.statusOf(g, 103, 2.0));
    }

    @Test
    void priceJustAboveAnUpGapIsApproaching() {
        Gap g = new Gap(START, Gap.Direction.UP, 100, 105, 5, 100, 0);
        assertEquals(GapCandidate.Status.APPROACHING, GapDetector.statusOf(g, 106, 2.0));
        assertNull(GapDetector.statusOf(g, 115, 2.0), "10% away is not 'around the gap'");
    }

    /**
     * Direction matters. A stock that has already broken below an up-gap is not about to
     * fill it -- it has gone through and the level has stopped meaning anything.
     */
    @Test
    void priceBelowAnUpGapIsNotApproachingIt() {
        Gap g = new Gap(START, Gap.Direction.UP, 100, 105, 5, 100, 0);
        assertNull(GapDetector.statusOf(g, 99.5, 2.0),
                "below the band is through it, not approaching it");
    }

    @Test
    void aDownGapIsApproachedFromBelow() {
        Gap g = new Gap(START, Gap.Direction.DOWN, 100, 105, 5, 100, 0);
        assertEquals(GapCandidate.Status.APPROACHING, GapDetector.statusOf(g, 99, 2.0));
        assertNull(GapDetector.statusOf(g, 106, 2.0), "already above the band");
    }

    // ---- filters -----------------------------------------------------------

    @Test
    void gapsOutsideTheSizeBandAreIgnored() {
        Series tiny = new Series();
        tiny.add(100, 100.1, 99.9, 100);
        tiny.add(100.2, 100.4, 100.15, 100.3);     // ~0.05%, noise
        tiny.flat(100.3, 3);
        assertTrue(GapDetector.findOpenGaps(tiny.bars, cfg()).isEmpty());

        // A 1:2 split looks exactly like a flawless 50% gap down that never fills.
        Series split = new Series();
        split.add(1000, 1010, 990, 1000);
        split.add(500, 505, 495, 500);
        split.flat(500, 3);
        assertTrue(GapDetector.findOpenGaps(split.bars, cfg()).isEmpty(),
                "a corporate action must not be reported as a tradeable gap");
    }

    @Test
    void aGapYoungerThanMinAgeIsNotYetALevel() {
        Series s = new Series();
        s.add(100, 102, 99, 101);
        s.add(106, 108, 105, 107);
        s.flat(107, 2);                  // gap is 3 days old at the end of the series

        GapDetector.Config strict = new GapDetector.Config(1.0, 25.0, 2.0, 10, 0, 1e6, 0);
        assertTrue(GapDetector.findOpenGaps(s.bars, strict).isEmpty());
        assertEquals(1, GapDetector.findOpenGaps(s.bars, cfg()).size());
    }

    // ---- end to end --------------------------------------------------------

    @Test
    void theWholeScreenPicksTheStockThatCameBackToItsGap() {
        // Written out bar by bar: every range here deliberately overlaps its neighbour
        // except the one gap, so the series contains exactly what the test is about.
        Series s = new Series();
        s.flat(100, 10);
        s.add(100, 102, 99, 101);        // high 102
        s.add(106, 108, 105, 107);       // low 105 -> band 102..105
        s.add(107, 111, 106, 110);       // runs away, ranges still overlap
        s.add(110, 112, 109, 111);
        s.add(109, 110, 105.5, 106);     // and comes back to just above the band

        GapCandidate c = GapDetector.evaluate("RELIANCE", 738561L, "NSE", s.bars, cfg());

        assertNotNull(c);
        assertEquals("RELIANCE", c.tradingSymbol());
        assertEquals(GapCandidate.Status.APPROACHING, c.status());
        assertEquals(Gap.Direction.UP, c.gap().direction());
        assertEquals(1, c.openGapCount());
        assertEquals(102, c.gap().bottom(), 1e-9);
        assertEquals(105, c.gap().top(), 1e-9);
        // 106 against a near edge of 105.
        assertEquals(0.95, c.distancePercent(), 0.01);
        assertEquals(0, c.fillPercent(), 1e-9, "it has not entered the band yet");
    }

    @Test
    void aStockNowhereNearItsGapIsNotACandidate() {
        Series s = new Series();
        s.add(100, 102, 99, 101);
        s.add(106, 108, 105, 107);
        s.flat(140, 10);                 // ran away and never came back

        assertNull(GapDetector.evaluate("X", 1L, "NSE", s.bars, cfg()));
    }

    @Test
    void whenSeveralGapsAreOpenTheNearestIsReported() {
        Series s = new Series();
        s.add(100, 102, 99, 101);        // high 102
        s.add(106, 108, 105, 107);       // gap A: band 102..105
        s.add(107, 109, 106, 108);       // overlaps, no new gap
        s.add(108, 110, 107, 109);       // high 110
        s.add(113, 116, 112, 115);       // gap B: band 110..112
        s.add(114, 115, 112.5, 113);     // overlaps
        s.add(113, 114, 112.2, 112.5);   // sits just above gap B

        GapCandidate c = GapDetector.evaluate("X", 1L, "NSE", s.bars, cfg());

        assertNotNull(c);
        assertEquals(2, c.openGapCount(), "both gaps are still open");
        assertEquals(110, c.gap().bottom(), 1e-9, "the nearer band is the one to show");
        assertEquals(112, c.gap().top(), 1e-9);
        // Gap A's edge is 105, some 7% away; gap B's is 112, half a percent away.
        assertEquals(0.45, c.distancePercent(), 0.01);
    }

    @Test
    void illiquidAndOutOfBandNamesAreExcluded() {
        Series s = new Series();
        s.add(100, 102, 99, 101, 10);
        s.add(106, 108, 105, 107, 10);
        s.add(106, 107, 105.2, 106, 10);

        GapDetector.Config needsVolume = new GapDetector.Config(1.0, 25.0, 2.0, 0, 0, 1e6, 50_000);
        assertNull(GapDetector.evaluate("X", 1L, "NSE", s.bars, needsVolume),
                "a name trading 10 shares a day gaps constantly and fills nothing");

        GapDetector.Config needsPrice = new GapDetector.Config(1.0, 25.0, 2.0, 0, 500, 1e6, 0);
        assertNull(GapDetector.evaluate("X", 1L, "NSE", s.bars, needsPrice));
    }

    // ---- robustness --------------------------------------------------------

    @Test
    void malformedBarsAreDroppedRatherThanInventingGaps() {
        List<DailyBar> bars = new ArrayList<>();
        bars.add(new DailyBar(START, 100, 102, 99, 101, 1000));
        bars.add(new DailyBar(START.plusDays(1), 0, 0, 0, 0, 0));          // halted session
        bars.add(new DailyBar(START.plusDays(2), 101, 103, 100, 102, 1000));

        List<DailyBar> clean = GapDetector.sanitise(bars);
        assertEquals(2, clean.size());
        assertTrue(GapDetector.findOpenGaps(clean, cfg()).isEmpty(),
                "a zeroed row would otherwise fabricate a gap down and a gap up");
    }

    @Test
    void outOfOrderAndDuplicateDatesAreRejected() {
        List<DailyBar> bars = new ArrayList<>();
        bars.add(new DailyBar(START.plusDays(2), 100, 102, 99, 101, 1000));
        bars.add(new DailyBar(START, 100, 102, 99, 101, 1000));            // backwards
        bars.add(new DailyBar(START.plusDays(2), 100, 102, 99, 101, 1000)); // duplicate

        assertEquals(1, GapDetector.sanitise(bars).size());
    }

    @Test
    void tooShortASeriesIsNotEvaluated() {
        Series s = new Series();
        s.add(100, 102, 99, 101);
        assertNull(GapDetector.evaluate("X", 1L, "NSE", s.bars, cfg()));
        assertNull(GapDetector.evaluate("X", 1L, "NSE", List.of(), cfg()));
    }
}
