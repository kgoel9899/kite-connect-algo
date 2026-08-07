package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Paper mode is the default and the only mode the strategy is expected to run in for now,
 * so it gets the same scrutiny as the real path: it must default off, it must never reach
 * Kite, and it must produce a complete trade lifecycle rather than a list of signals.
 */
class MomentumPaperModeTest {

    private MomentumProperties props;
    private MomentumOrderExecutor executor;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        props.setPaperSlippagePercent(0.05);
        // kiteConnect is null on purpose: any attempt to place a real order would throw,
        // so these tests fail loudly if the paper path ever reaches the broker.
        executor = new MomentumOrderExecutor(props, null, null);
    }

    @Test
    void defaultsToPaperMode() {
        assertTrue(executor.paperMode(), "the strategy must never start in real mode");
        assertFalse(executor.isRealOrdersEnabled());
        assertFalse(new MomentumProperties().isRealOrdersEnabled(),
                "the configured boot value must also default to paper");
    }

    @Test
    void theSwitchFlipsBothWaysAndReportsTheModeInForce() {
        assertTrue(executor.setRealOrdersEnabled(true));
        assertTrue(executor.isRealOrdersEnabled());
        assertFalse(executor.paperMode());

        assertFalse(executor.setRealOrdersEnabled(false));
        assertFalse(executor.isRealOrdersEnabled());
        assertTrue(executor.paperMode());
    }

    @Test
    void flippingToTheSameModeIsANoOp() {
        assertFalse(executor.setRealOrdersEnabled(false));
        assertTrue(executor.paperMode());

        executor.setRealOrdersEnabled(true);
        assertTrue(executor.setRealOrdersEnabled(true));
        assertTrue(executor.isRealOrdersEnabled());
    }

    @Test
    void statsNameTheModePlainly() {
        assertEquals("PAPER (logging only)", executor.stats().get("mode"));
        assertEquals(false, executor.stats().get("realOrdersEnabled"));

        executor.setRealOrdersEnabled(true);
        assertEquals("REAL", executor.stats().get("mode"));
        assertEquals(true, executor.stats().get("realOrdersEnabled"));
    }

    // ---- slippage on simulated fills ---------------------------------------

    @Test
    void simulatedSlippageAlwaysWorksAgainstThePosition() {
        // A long buys higher than the trigger and sells lower than the stop.
        assertEquals(1000.50, executor.slipAgainstForTest(1000.0, true), 1e-9);
        assertEquals(979.51, executor.slipAgainstForTest(980.0, false), 1e-9);

        // Which means a long entering at 1000 and stopping at 980 loses slightly more
        // than the nominal 2%.
        double entry = executor.slipAgainstForTest(1000.0, true);
        double exit = executor.slipAgainstForTest(980.0, false);
        assertTrue((exit - entry) / entry * 100 < -2.0,
                "simulated loss must be worse than the nominal stop distance");
    }

    @Test
    void zeroSlippageIsHonouredIfExplicitlyConfigured() {
        props.setPaperSlippagePercent(0);
        assertEquals(1000.0, executor.slipAgainstForTest(1000.0, true), 1e-9);
        assertEquals(1000.0, executor.slipAgainstForTest(1000.0, false), 1e-9);
    }

    // ---- the simulated lifecycle -------------------------------------------

    private static MomentumSignal upSignal(long token) {
        return new MomentumSignal(token, System.currentTimeMillis() - 16_000,
                2.5, 999.0, 1000.0, 975.0, 400, 100, System.currentTimeMillis());
    }

    @Test
    void aSimulatedTradeRunsAllTheWayToAPnlNumber() {
        long token = 111L;
        MomentumTrade t = new MomentumTrade("T", upSignal(token), "RELIANCE", "NSE");

        // Entry rests, then fills with slippage.
        t.onEntryPlaced("PAPER-ENTRY-1", 1000.50, 1003.55, 99);
        t.onEntryFilled(executor.slipAgainstForTest(1000.50, true), 99, System.currentTimeMillis());
        assertEquals(MomentumTrade.State.OPEN, t.getState());
        assertEquals(1001.00, t.getEntryPrice(), 1e-9);

        // Stop goes on 2% below the signal window's high, then trails up.
        t.onStopPlaced("PAPER-STOP-1", 980.0);
        assertEquals(980.0, t.getInitialStopTrigger(), 1e-9);
        t.onStopTrailed(1010.0);

        // Stop is hit; the exit price carries slippage too.
        t.onExitFilled("PAPER-STOP-1", executor.slipAgainstForTest(1010.0, false), 99,
                "STOP_LOSS", System.currentTimeMillis());

        assertEquals(MomentumTrade.State.CLOSED, t.getState());
        // Trailed stop 1010.00 less 0.05% slippage = 1009.50, against an entry of 1001.00,
        // on 99 shares.
        assertEquals(1009.50, t.getExitPrice(), 1e-9);
        assertEquals(841.50, t.grossPnl(), 0.01);
        assertTrue(t.pnlPercent() > 0);
        assertEquals(1, t.getTrailCount());

        // And the charges the analysis needs are computable from it.
        MomentumCharges.Breakdown charges = MomentumTradeLog.chargesFor(t);
        assertTrue(charges.total() > 0);
        assertTrue(t.grossPnl() - charges.total() < t.grossPnl());
    }

    /**
     * The daily and per-symbol caps ration capital, margin and Kite's request budget. A
     * simulated order consumes none of those, and capping paper would truncate the day's
     * data at the point the strategy was busiest.
     */
    @Test
    void dailyCapsApplyToRealOrdersOnly() {
        assertEquals(false, executor.stats().get("dailyCapsApplied"),
                "paper must log every signal, uncapped");

        executor.setRealOrdersEnabled(true);
        assertEquals(true, executor.stats().get("dailyCapsApplied"),
                "real money is capped");
    }

    @Test
    void theCapsThemselvesAreStillConfiguredForWhenRealIsSwitchedOn() {
        // Lifting them in paper must not mean they were removed.
        assertEquals(50, props.getMaxOrdersPerDay());
        assertEquals(1, props.getMaxOrdersPerSymbolPerDay());
        assertEquals(300, props.getPerTokenCooldownSeconds());
    }

    @Test
    void simulatedOrderIdsAreMarkedSoTheLogCanBeSplitByMode() {
        MomentumTrade paper = new MomentumTrade("P", upSignal(1L), "RELIANCE", "NSE");
        paper.onEntryPlaced("PAPER-ENTRY-7", 1000.0, 1003.0, 100);

        MomentumTrade real = new MomentumTrade("R", upSignal(2L), "RELIANCE", "NSE");
        real.onEntryPlaced("250101000000001", 1000.0, 1003.0, 100);

        assertTrue(paper.getEntryOrderId().startsWith("PAPER-"));
        assertFalse(real.getEntryOrderId().startsWith("PAPER-"),
                "a Kite order id must never look simulated");
    }
}
