package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Order;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The short side is the long side with every sign flipped, which is exactly the kind of
 * symmetry that quietly breaks. Each rule is asserted for both directions side by side, so
 * a sign error shows up as a failing pair rather than as a live trade going the wrong way.
 */
class MomentumShortSideTest {

    private static final long TOKEN = 738561L;

    private MomentumProperties props;
    private MomentumOrderExecutor executor;
    private MomentumOrderExecutor.SymbolRef ref;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        props.setCapitalPerTrade(20_000);
        props.setLeverage(5);
        props.setTriggerBufferPercent(0.05);
        props.setLimitBufferPercent(0.30);
        props.setStopLossPercent(2.0);
        props.setStopLimitBufferPercent(0.50);
        executor = new MomentumOrderExecutor(props, null, null, new MomentumAggregator(props), new MomentumAlerter(props));
        ref = new MomentumOrderExecutor.SymbolRef("NSE", "RELIANCE", 0.05);
    }

    /** A window that moved up 2.5%, high 1000, low 975. */
    private static MomentumSignal upSignal() {
        return new MomentumSignal(TOKEN, System.currentTimeMillis() - 16_000,
                2.5, 999.0, 1000.0, 975.0, 400, 100, System.currentTimeMillis());
    }

    /** A window that moved down 2.5%, high 1025, low 1000. */
    private static MomentumSignal downSignal() {
        return new MomentumSignal(TOKEN, System.currentTimeMillis() - 16_000,
                -2.5, 1001.0, 1025.0, 1000.0, 400, 100, System.currentTimeMillis());
    }

    private MomentumTrade tradeFrom(MomentumSignal s) {
        return new MomentumTrade("T", s, "RELIANCE", "NSE");
    }

    // ---- entry --------------------------------------------------------------

    @Test
    void longRestsABuyStopAboveTheWindowHigh() {
        MomentumOrderExecutor.EntryLevels l = executor.entryLevelsFor(upSignal(), ref);

        // 1000 * 1.0005 = 1000.50, already on a 5-paise tick.
        assertEquals(1000.50, l.trigger(), 1e-9);
        assertTrue(l.trigger() > 1000.0, "a long entry must sit above the high it is breaking");
        // Limit further up, so a fast break still fills.
        assertTrue(l.limit() > l.trigger());
        assertEquals(1003.55, l.limit(), 1e-9);
    }

    @Test
    void shortRestsASellStopBelowTheWindowLow() {
        MomentumOrderExecutor.EntryLevels l = executor.entryLevelsFor(downSignal(), ref);

        // 1000 * 0.9995 = 999.50, on a tick.
        assertEquals(999.50, l.trigger(), 1e-9);
        assertTrue(l.trigger() < 1000.0, "a short entry must sit below the low it is breaking");
        // Limit further down, the mirror of the long case.
        assertTrue(l.limit() < l.trigger());
        assertEquals(996.50, l.limit(), 1e-9);
    }

    @Test
    void bothSidesSizeToTheSamePositionValue() {
        int longQty = executor.entryLevelsFor(upSignal(), ref).quantity();
        int shortQty = executor.entryLevelsFor(downSignal(), ref).quantity();

        // 20,000 x 5 = 1,00,000 of stock either way.
        assertEquals(99, longQty);      // floor(100000 / 1000.50)
        assertEquals(100, shortQty);    // floor(100000 / 999.50)
        assertTrue(longQty * 1000.50 <= 100_000);
        assertTrue(shortQty * 999.50 <= 100_000);
    }

    // ---- the "already through" guard ----------------------------------------

    @Test
    void alreadyThroughIsDirectional() {
        // Long: price at or above the trigger means the breakout happened without us.
        assertTrue(MomentumOrderExecutor.alreadyThrough(true, 1001.0, 1000.50));
        assertTrue(MomentumOrderExecutor.alreadyThrough(true, 1000.50, 1000.50));
        assertFalse(MomentumOrderExecutor.alreadyThrough(true, 1000.00, 1000.50));

        // Short: the mirror.
        assertTrue(MomentumOrderExecutor.alreadyThrough(false, 999.00, 999.50));
        assertTrue(MomentumOrderExecutor.alreadyThrough(false, 999.50, 999.50));
        assertFalse(MomentumOrderExecutor.alreadyThrough(false, 1000.00, 999.50));
    }

    // ---- protective stop ----------------------------------------------------

    @Test
    void longStopSitsBelowTheWindowHigh() {
        MomentumTrade t = tradeFrom(upSignal());
        double stop = executor.stopTriggerFor(t, 1000.0, 975.0, ref);

        // 1000 * 0.98 = 980, on a tick.
        assertEquals(980.0, stop, 1e-9);
        assertTrue(stop < 1000.0);

        // Exiting a long sells, so its limit sits below the trigger.
        double limit = executor.stopLimitFor(stop, ref, true);
        assertEquals(975.10, limit, 1e-9);
        assertTrue(limit < stop, "a sell stop must be able to fill below its trigger");
    }

    @Test
    void shortStopSitsAboveTheWindowLow() {
        MomentumTrade t = tradeFrom(downSignal());
        double stop = executor.stopTriggerFor(t, 1025.0, 1000.0, ref);

        // 1000 * 1.02 = 1020, on a tick.
        assertEquals(1020.0, stop, 1e-9);
        assertTrue(stop > 1000.0);

        // Covering a short buys, so its limit sits above the trigger.
        double limit = executor.stopLimitFor(stop, ref, false);
        assertEquals(1025.10, limit, 1e-9);
        assertTrue(limit > stop, "a buy stop must be able to fill above its trigger");
    }

    @Test
    void bothSidesRiskTheSamePercentage() {
        MomentumTrade longTrade = tradeFrom(upSignal());
        longTrade.onEntryPlaced("E1", 1000.50, 1003.55, 99);
        longTrade.onEntryFilled(1000.50, 99, System.currentTimeMillis());
        longTrade.onStopPlaced("S1", executor.stopTriggerFor(longTrade, 1000.0, 975.0, ref));

        MomentumTrade shortTrade = tradeFrom(downSignal());
        shortTrade.onEntryPlaced("E2", 999.50, 996.50, 100);
        shortTrade.onEntryFilled(999.50, 100, System.currentTimeMillis());
        shortTrade.onStopPlaced("S2", executor.stopTriggerFor(shortTrade, 1025.0, 1000.0, ref));

        assertEquals(2.05, longTrade.initialRiskPercent(), 0.01);
        assertEquals(2.05, shortTrade.initialRiskPercent(), 0.01);
    }

    // ---- trailing -----------------------------------------------------------

    @Test
    void longTrailOnlyRatchetsUp() {
        assertTrue(MomentumOrderExecutor.stopImproves(true, 990.0, 980.0), "higher stop is better");
        assertFalse(MomentumOrderExecutor.stopImproves(true, 970.0, 980.0), "must never widen");
        assertFalse(MomentumOrderExecutor.stopImproves(true, 980.0, 980.0), "no change is not an improvement");
    }

    @Test
    void shortTrailOnlyRatchetsDown() {
        assertTrue(MomentumOrderExecutor.stopImproves(false, 1010.0, 1020.0), "lower stop is better");
        assertFalse(MomentumOrderExecutor.stopImproves(false, 1030.0, 1020.0), "must never widen");
        assertFalse(MomentumOrderExecutor.stopImproves(false, 1020.0, 1020.0));
    }

    @Test
    void shortTrailFollowsFallingWindowLows() {
        MomentumTrade t = tradeFrom(downSignal());
        t.onEntryFilled(999.50, 100, System.currentTimeMillis());
        t.onStopPlaced("S", executor.stopTriggerFor(t, 1025.0, 1000.0, ref));
        assertEquals(1020.0, t.getStopTrigger(), 1e-9);

        // Next window prints a lower low: the stop follows price down.
        double next = executor.stopTriggerFor(t, 1000.0, 980.0, ref);
        assertEquals(999.60, next, 1e-9);
        assertTrue(MomentumOrderExecutor.stopImproves(false, next, t.getStopTrigger()));
        t.onStopTrailed(next);

        // A window that bounces must not push the stop back out.
        double bounced = executor.stopTriggerFor(t, 1010.0, 995.0, ref);
        assertEquals(1014.90, bounced, 1e-9);
        assertFalse(MomentumOrderExecutor.stopImproves(false, bounced, t.getStopTrigger()));
        assertEquals(999.60, t.getStopTrigger(), 1e-9, "stop stayed where it was");
        assertEquals(1, t.getTrailCount());
    }

    // ---- P&L ----------------------------------------------------------------

    private static Order update(String orderId, String status, String qty, String avg) {
        Order o = new Order();
        o.orderId = orderId;
        o.status = status;
        o.filledQuantity = qty;
        o.averagePrice = avg;
        return o;
    }

    @Test
    void shortThatFallsIsAProfitAndShortThatRisesIsALoss() {
        MomentumTrade winner = tradeFrom(downSignal());
        winner.onEntryPlaced("E_W", 999.50, 996.50, 100);
        executor.registerTradeForTest("E_W", winner);
        executor.onOrderUpdate(update("E_W", "COMPLETE", "100", "999.00"));
        winner.onStopPlaced("S_W", 1020.0);
        winner.onStopTrailed(985.0);
        executor.registerTradeForTest("S_W", winner);
        executor.onOrderUpdate(update("S_W", "COMPLETE", "100", "984.50"));

        // Sold at 999, bought back at 984.50.
        assertEquals(1450.0, winner.grossPnl(), 1e-6);
        assertTrue(winner.pnlPercent() > 0);

        MomentumTrade loser = tradeFrom(downSignal());
        loser.onEntryPlaced("E_L", 999.50, 996.50, 100);
        executor.registerTradeForTest("E_L", loser);
        executor.onOrderUpdate(update("E_L", "COMPLETE", "100", "999.00"));
        loser.onStopPlaced("S_L", 1020.0);
        executor.registerTradeForTest("S_L", loser);
        executor.onOrderUpdate(update("S_L", "COMPLETE", "100", "1020.50"));

        // Sold at 999, bought back at 1020.50.
        assertEquals(-2150.0, loser.grossPnl(), 1e-6);
        assertTrue(loser.pnlPercent() < 0);
    }

    @Test
    void chargesOnAShortPutSttOnTheEntryLegNotTheExit() {
        MomentumTrade t = tradeFrom(downSignal());
        t.onEntryPlaced("E", 999.50, 996.50, 100);
        t.onEntryFilled(1000.0, 100, System.currentTimeMillis());
        t.onExitFilled("S", 980.0, 100, "STOP_LOSS", System.currentTimeMillis());

        // Short sells 1,00,000 first and buys back 98,000. STT is on the sell, which here
        // is the entry; stamp duty is on the buy, which is the exit.
        MomentumCharges.Breakdown b = MomentumTradeLog.chargesFor(t);
        assertEquals(25.0, b.stt(), 0.01, "0.025% of the 1,00,000 sell leg");
        assertEquals(3.0, b.stampDuty(), 0.01, "0.003% of the 98,000 buy leg");
    }
}
