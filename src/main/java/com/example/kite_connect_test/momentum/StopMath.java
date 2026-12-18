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
     * rule allows at this profit. It starts at -initialStopPct. Once profit reaches whole trailStepPct
     * steps, the stop sits trailLagPct below the last step reached, but never below the start.
     * With 1, 1 and 2: profit under 2% gives -1%, 2% gives 0 (cost), 3% gives +1%, 4% gives +2%.
     * With 0.75, 1 and 2 it is the same except the start, -0.75%.
     * With initialStopPct equal to trailLagPct it moves one step at once: 2, 1, 2 gives -2%, then
     * -1% at +1%, cost at +2%.
     */
    public static double trailedStopPct(double profitPct, double initialStopPct, double trailStepPct,
                                        double trailLagPct) {
        int steps = (int) Math.floor(profitPct / trailStepPct + 1e-9);
        if (steps < 0) steps = 0;
        return Math.max(-initialStopPct, steps * trailStepPct - trailLagPct);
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
