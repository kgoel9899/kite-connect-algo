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
        // The executor is exercised only through its fill handling here; the placing path
        // needs a live Kite session, so it is not driven from a unit test.
        executor = new MomentumOrderExecutor(props, null, null);
    }

    // ---- tick rounding ------------------------------------------------------

    @Test
    void buyTriggerRoundsUpToTheNextTickSoItClearsTheLevel() {
        // 0.05 tick: 100.31 must not round down to 100.30, which sits inside the high.
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.31, 0.05, true), 1e-9);
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.34, 0.05, true), 1e-9);
        // Already on a tick: leave it alone rather than pushing a whole tick further out.
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.30, 0.05, true), 1e-9);
    }

    @Test
    void sellTriggerRoundsDown() {
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.34, 0.05, false), 1e-9);
        assertEquals(100.30, MomentumOrderExecutor.roundToTick(100.30, 0.05, false), 1e-9);
    }

    @Test
    void honoursAOnePaiseTickAndFallsBackWhenTickSizeIsMissing() {
        assertEquals(100.32, MomentumOrderExecutor.roundToTick(100.311, 0.01, true), 1e-9);
        // Instrument dump occasionally carries a zero tick size; must not divide by zero.
        assertEquals(100.35, MomentumOrderExecutor.roundToTick(100.31, 0, true), 1e-9);
    }

    // ---- fill lifecycle -----------------------------------------------------

    private MomentumOrderExecutor.PendingEntry rest(String orderId, boolean buy, int qty, double trigger) {
        MomentumOrderExecutor.PendingEntry entry = new MomentumOrderExecutor.PendingEntry(
                orderId, TOKEN, "NSE", "RELIANCE", buy, qty, trigger, trigger * 1.003,
                System.currentTimeMillis());
        executor.getPendingOrders().put(orderId, entry);
        return entry;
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
    void completeMovesThePendingOrderIntoAnOpenPosition() {
        rest("250101000000001", true, 100, 1000.0);

        executor.onOrderUpdate(update("250101000000001", "COMPLETE", "100", "1001.25"));

        assertTrue(executor.getPendingOrders().isEmpty());
        MomentumOrderExecutor.OpenPosition pos = executor.getOpenPositions().get(TOKEN);
        assertNotNull(pos);
        assertEquals(100, pos.quantity());
        assertEquals(1001.25, pos.averagePrice(), 1e-9);
        assertTrue(pos.buy());
        assertEquals("250101000000001", pos.orderId());
    }

    @Test
    void rejectionClearsThePendingOrderAndTakesNoPosition() {
        rest("250101000000002", true, 100, 1000.0);

        Order o = update("250101000000002", "REJECTED", "0", "0");
        o.statusMessage = "Insufficient funds";
        executor.onOrderUpdate(o);

        assertTrue(executor.getPendingOrders().isEmpty());
        assertTrue(executor.getOpenPositions().isEmpty());
    }

    @Test
    void cancellationWithoutAFillTakesNoPosition() {
        rest("250101000000003", true, 100, 1000.0);

        executor.onOrderUpdate(update("250101000000003", "CANCELLED", "0", "0"));

        assertTrue(executor.getPendingOrders().isEmpty());
        assertTrue(executor.getOpenPositions().isEmpty());
    }

    @Test
    void cancellationAfterAPartialFillKeepsTheQuantityThatFilled() {
        rest("250101000000004", true, 100, 1000.0);

        executor.onOrderUpdate(update("250101000000004", "CANCELLED", "40", "1000.50"));

        assertTrue(executor.getPendingOrders().isEmpty());
        MomentumOrderExecutor.OpenPosition pos = executor.getOpenPositions().get(TOKEN);
        assertNotNull(pos, "a partial fill is still a real position");
        assertEquals(40, pos.quantity());
        assertEquals(1000.50, pos.averagePrice(), 1e-9);
    }

    @Test
    void triggerPendingLeavesTheOrderResting() {
        rest("250101000000005", true, 100, 1000.0);

        executor.onOrderUpdate(update("250101000000005", "TRIGGER PENDING", "0", "0"));

        assertEquals(1, executor.getPendingOrders().size());
        assertTrue(executor.getOpenPositions().isEmpty());
    }

    @Test
    void ignoresOrderUpdatesBelongingToTheOtherStrategies() {
        rest("250101000000006", true, 100, 1000.0);

        // The ticker delivers updates for every order on the account.
        executor.onOrderUpdate(update("SOME_OTHER_STRATEGY_ORDER", "COMPLETE", "50", "500"));

        assertEquals(1, executor.getPendingOrders().size(), "our order must be untouched");
        assertTrue(executor.getOpenPositions().isEmpty(), "must not claim another strategy's fill");
    }

    @Test
    void survivesMalformedNumbersInAnOrderUpdate() {
        MomentumOrderExecutor.PendingEntry entry = rest("250101000000007", true, 100, 1000.0);

        executor.onOrderUpdate(update("250101000000007", "COMPLETE", null, ""));

        MomentumOrderExecutor.OpenPosition pos = executor.getOpenPositions().get(TOKEN);
        assertNotNull(pos);
        // Falls back to what we asked for rather than booking a zero-quantity position.
        assertEquals(entry.quantity(), pos.quantity());
        assertEquals(entry.triggerPrice(), pos.averagePrice(), 1e-9);
    }
}
