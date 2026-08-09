package com.example.kite_connect_test.screener;

import java.time.LocalDate;

/**
 * One daily candle, stripped of everything the gap screen does not need.
 *
 * Deliberately not Kite's {@code HistoricalData}: the detection logic in
 * {@link GapDetector} is pure arithmetic over a list of these, so it can be tested with
 * handwritten series rather than a live session and an API subscription.
 */
public record DailyBar(LocalDate date, double open, double high, double low, double close, long volume) {

    /** True if the bar is self-consistent. Kite occasionally returns a zero-filled row. */
    public boolean isValid() {
        return high >= low && low > 0 && close > 0 && open > 0 && high >= close && low <= close;
    }
}
