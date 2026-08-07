package com.example.kite_connect_test.momentum;

/**
 * A sealed candle that passed both the move and the volume filter.
 *
 * @param instrumentToken  Kite instrument token
 * @param bucketStartMs    start of the window that triggered this
 * @param movePercent      signed move of the candle
 * @param referencePrice   candle close, i.e. the last price we saw in the window
 * @param candleHigh       high of the window; the entry trigger sits just above this
 * @param candleLow        low of the window; the trigger for a short sits just below it
 * @param candleVolume     volume traded in the window
 * @param prevCandleVolume volume traded in the previous window
 * @param sealedAtMs       local time the window was closed and evaluated
 */
public record MomentumSignal(
        long instrumentToken,
        long bucketStartMs,
        double movePercent,
        double referencePrice,
        double candleHigh,
        double candleLow,
        long candleVolume,
        long prevCandleVolume,
        long sealedAtMs
) {
    public boolean isUp() {
        return movePercent > 0;
    }

    public double volumeRatio() {
        return prevCandleVolume <= 0 ? Double.POSITIVE_INFINITY : (double) candleVolume / prevCandleVolume;
    }
}
