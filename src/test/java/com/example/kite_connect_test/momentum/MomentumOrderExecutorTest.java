package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Order;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MomentumOrderExecutorTest {

    private static final long TOKEN = 738561L;

    private MomentumProperties props;
    private MomentumOrderExecutor executor;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        // Only the pure helpers and the fill-handling path are driven here; placing needs
        // a live Kite session.
        executor = new MomentumOrderExecutor(props, null, null, new MomentumAggregator(props), new MomentumAlerter(props));
    }

    private static MomentumSignal signal(boolean up, double high, double low) {
        return new MomentumSignal(TOKEN, System.currentTimeMillis() - 16_000,
                up ? 2.5 : -2.5, up ? high : low, high, low, 400, 100, System.currentTimeMillis());
    }

    private static MomentumTrade trade(boolean up, double high, double low) {
        return new MomentumTrade("T1", signal(up, high, low), "RELIANCE", "NSE");
    }

    // ---- tick rounding ------------------------------------------------------

    @Test
    void buyTriggerRoundsUpToTheNextTickSoItClearsTheLevel() {
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.31, 0.05, true), 1e-9);
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.34, 0.05, true), 1e-9);
        // Already on a tick: leave it rather than pushing a whole tick further out.
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.30, 0.05, true), 1e-9);
    }

    @Test
    void sellStopRoundsDownSoItStaysBelowTheLevel() {
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.34, 0.05, false), 1e-9);
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.30, 0.05, false), 1e-9);
    }

    @Test
    void honoursAOnePaiseTickAndFallsBackWhenTickSizeIsMissing() {
        assertEquals(100.32, MomentumOrderExecutor.roundToTick(100.311, 0.01, true), 1e-9);
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.31, 0, true), 1e-9);
    }

    // ---- entry fill ---------------------------------------------------------

    /** Puts a trade in the state it would be in just after its entry order was accepted. */
    private MomentumTrade restEntry(String orderId, boolean up, double high, int qty) {
        MomentumTrade t = trade(up, high, high * 0.97);
        t.onEntryPlaced(orderId, high * 1.0005, high * 1.0035, qty);
        executor.registerTradeForTest(orderId, t);
        return t;
    }

    private static Order update(String orderId, String status, String filledQty, String avgPrice) {
        Order o = new Order();
        o.orderId = orderId;
        o.status = status;
        o.filledQuantity = filledQty;
        o.averagePrice = avgPrice;
        return o;
    }

    @Test
    void entryFillOpensThePositionAndQueuesAStop() {
        MomentumTrade t = restEntry("ENTRY1", true, 1000.0, 100);

        executor.onOrderUpdate(update("ENTRY1", "COMPLETE", "100", "1001.25"));

        assertEquals(MomentumTrade.State.OPEN, t.getState());
        assertEquals(1001.25, t.getEntryPrice(), 1e-9);
        assertEquals(100, t.getFilledQuantity());
        assertTrue(executor.getOpenTrades().contains(t));
        assertTrue(executor.getPendingEntries().isEmpty());
    }

    @Test
    void entryRejectionTakesNoPosition() {
        MomentumTrade t = restEntry("ENTRY2", true, 1000.0, 100);

        Order o = update("ENTRY2", "REJECTED", "0", "0");
        o.statusMessage = "Insufficient funds";
        executor.onOrderUpdate(o);

        assertEquals(MomentumTrade.State.ABORTED, t.getState());
        assertTrue(executor.getOpenTrades().isEmpty());
    }

    @Test
    void entryCancelledWithoutFillingIsAborted() {
        MomentumTrade t = restEntry("ENTRY3", true, 1000.0, 100);

        executor.onOrderUpdate(update("ENTRY3", "CANCELLED", "0", "0"));

        assertEquals(MomentumTrade.State.ABORTED, t.getState());
        assertTrue(executor.getOpenTrades().isEmpty());
    }

    @Test
    void entryCancelledAfterAPartialFillStillOpensAPositionThatNeedsProtecting() {
        MomentumTrade t = restEntry("ENTRY4", true, 1000.0, 100);

        executor.onOrderUpdate(update("ENTRY4", "CANCELLED", "40", "1000.50"));

        assertEquals(MomentumTrade.State.OPEN, t.getState());
        assertEquals(40, t.getFilledQuantity());
        assertTrue(executor.getOpenTrades().contains(t));
    }

    @Test
    void ignoresOrderUpdatesBelongingToTheOtherStrategies() {
        MomentumTrade t = restEntry("ENTRY5", true, 1000.0, 100);

        executor.onOrderUpdate(update("SOME_OTHER_STRATEGY_ORDER", "COMPLETE", "50", "500"));

        assertEquals(MomentumTrade.State.ENTRY_PENDING, t.getState());
        assertTrue(executor.getOpenTrades().isEmpty());
    }

    // ---- stop fill and P&L --------------------------------------------------

    @Test
    void stopFillClosesTheTradeAndComputesLoss() {
        MomentumTrade t = restEntry("ENTRY6", true, 1000.0, 100);
        executor.onOrderUpdate(update("ENTRY6", "COMPLETE", "100", "1000.00"));

        t.onStopPlaced("STOP6", 980.0);
        executor.registerTradeForTest("STOP6", t);
        executor.onOrderUpdate(update("STOP6", "COMPLETE", "100", "979.50"));

        assertEquals(MomentumTrade.State.CLOSED, t.getState());
        assertEquals("STOP_LOSS", t.getExitReason());
        assertEquals(979.50, t.getExitPrice(), 1e-9);
        // (979.50 - 1000.00) * 100
        assertEquals(-2050.0, t.grossPnl(), 1e-6);
        assertEquals(-2.05, t.pnlPercent(), 1e-6);
        assertTrue(executor.getOpenTrades().isEmpty());
        assertTrue(executor.getClosedTrades().contains(t));
    }

    @Test
    void aTrailedStopThatFillsAboveEntryIsAProfit() {
        MomentumTrade t = restEntry("ENTRY7", true, 1000.0, 100);
        executor.onOrderUpdate(update("ENTRY7", "COMPLETE", "100", "1000.00"));

        t.onStopPlaced("STOP7", 980.0);
        t.onStopTrailed(1010.0);        // price ran up, stop followed above entry
        executor.registerTradeForTest("STOP7", t);
        executor.onOrderUpdate(update("STOP7", "COMPLETE", "100", "1009.50"));

        assertEquals(950.0, t.grossPnl(), 1e-6);
        assertEquals(1, t.getTrailCount());
        assertEquals(980.0, t.getInitialStopTrigger(), 1e-9, "the original risk must stay on record");
    }

    @Test
    void shortSideProfitIsSignedTheOtherWay() {
        MomentumTrade t = trade(false, 1030.0, 1000.0);
        t.onEntryPlaced("ENTRY8", 999.5, 996.5, 100);
        executor.registerTradeForTest("ENTRY8", t);
        executor.onOrderUpdate(update("ENTRY8", "COMPLETE", "100", "999.00"));

        t.onStopPlaced("STOP8", 1050.6);
        executor.registerTradeForTest("STOP8", t);
        executor.onOrderUpdate(update("STOP8", "COMPLETE", "100", "980.00"));

        // Sold at 999, bought back at 980.
        assertEquals(1900.0, t.grossPnl(), 1e-6);
    }

    @Test
    void holdingTimeAndRiskAreRecorded() {
        MomentumTrade t = restEntry("ENTRY9", true, 1000.0, 100);
        executor.onOrderUpdate(update("ENTRY9", "COMPLETE", "100", "1000.00"));
        t.onStopPlaced("STOP9", 980.0);

        assertEquals(2.0, t.initialRiskPercent(), 1e-6);

        executor.registerTradeForTest("STOP9", t);
        executor.onOrderUpdate(update("STOP9", "COMPLETE", "100", "980.00"));
        assertTrue(t.holdingSeconds() >= 0);
        assertTrue(t.getExitAtMs() >= t.getEntryFilledAtMs());
    }
}
