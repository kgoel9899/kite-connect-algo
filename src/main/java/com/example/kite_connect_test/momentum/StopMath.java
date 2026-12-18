package com.example.kite_connect_test.momentum;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Pure price arithmetic for the momentum strategy, kept separate so it can be tested alone. */
public final class StopMath {

    private StopMath() {}

    /** Profit of a position in percent of entry; positive when the trade is winning. */
    public static double profitPct(boolean isLong, double entry, double ltp) {
        double diff = isLong ? ltp - entry : entry - ltp;
        return diff / entry * 100.0;
    }

    /**
     * The stop level, in percent of entry (negative = below cost for a long), that the trailing
     * rule allows at this profit. Starts at -initialStopPct; each full trailStepPct of profit
     * moves it up by trailStepPct. With 2 and 1: profit 1% gives -1%, profit 2% gives 0 (cost),
     * profit 3% gives +1%, and so on.
     */
    public static double trailedStopPct(double profitPct, double initialStopPct, double trailStepPct) {
        int steps = (int) Math.floor(profitPct / trailStepPct + 1e-9);
        if (steps < 0) steps = 0;
        return -initialStopPct + steps * trailStepPct;
    }

    /**
     * The tight companion trade's stop: -initialStopPct until profit reaches one trailStepPct, then
     * cost, and up one trailStepPct for each further step. With 0.5 and 1: profit under 1% gives -0.5%,
     * 1% gives 0 (cost), 2% gives +1%, 3% gives +2%.
     */
    public static double tightStopPct(double profitPct, double initialStopPct, double trailStepPct) {
        int steps = (int) Math.floor(profitPct / trailStepPct + 1e-9);
        if (steps < 1) return -initialStopPct;
        return (steps - 1) * trailStepPct;
    }

    /** Trigger price for a stop at stopPct (percent of entry, negative = loss). */
    public static double stopTrigger(boolean isLong, double entry, double stopPct, double tick) {
        if (isLong) {
            return roundToTick(entry * (1 + stopPct / 100.0), tick, RoundingMode.FLOOR);
        }
        return roundToTick(entry * (1 - stopPct / 100.0), tick, RoundingMode.CEILING);
    }

    /** Limit price of the SL-limit order: past the trigger in the direction of the exit. */
    public static double stopLimit(boolean isLong, double trigger, double bufferPct, double tick) {
        if (isLong) {
            return roundToTick(trigger * (1 - bufferPct / 100.0), tick, RoundingMode.FLOOR);
        }
        return roundToTick(trigger * (1 + bufferPct / 100.0), tick, RoundingMode.CEILING);
    }

    /** A limit price that crosses the spread: above ltp to buy, below it to sell. */
    public static double marketableLimit(boolean isBuy, double ltp, double bufferPct, double tick,
                                         double lowerCircuit, double upperCircuit) {
        double raw = isBuy ? ltp * (1 + bufferPct / 100.0) : ltp * (1 - bufferPct / 100.0);
        double price = roundToTick(raw, tick, isBuy ? RoundingMode.CEILING : RoundingMode.FLOOR);
        // circuit limits are already on the tick grid, and the exchange rejects prices beyond them
        if (isBuy && upperCircuit > 0) price = Math.min(price, upperCircuit);
        if (!isBuy && lowerCircuit > 0) price = Math.max(price, lowerCircuit);
        return price;
    }

    public static double roundToTick(double price, double tick, RoundingMode mode) {
        if (tick <= 0) tick = 0.05;
        BigDecimal t = BigDecimal.valueOf(tick);
        BigDecimal steps = BigDecimal.valueOf(price).divide(t, 0, mode);
        return steps.multiply(t).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
