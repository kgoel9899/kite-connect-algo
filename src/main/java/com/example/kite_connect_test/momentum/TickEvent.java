package com.example.kite_connect_test.momentum;

/**
 * Minimal immutable copy of the fields we need off a Kite tick.
 *
 * The websocket reader thread must not hold on to the library's Tick object or do
 * any work beyond building one of these and handing it to a queue, so this is
 * deliberately a flat record of primitives.
 *
 * @param instrumentToken   Kite instrument token
 * @param lastPrice         last traded price
 * @param cumulativeVolume  volumeTradedToday, i.e. the day's running total, not a delta
 * @param exchangeTimeMs    exchange timestamp in epoch millis; bucketing is done on this
 * @param receivedTimeMs    local arrival time in epoch millis; used for latency stats
 * @param timestampSynthetic true when the exchange timestamp was missing or implausible
 *                           and receivedTimeMs was substituted
 */
public record TickEvent(
        long instrumentToken,
        double lastPrice,
        long cumulativeVolume,
        long exchangeTimeMs,
        long receivedTimeMs,
        boolean timestampSynthetic
) {
    public long latencyMs() {
        return receivedTimeMs - exchangeTimeMs;
    }
}
