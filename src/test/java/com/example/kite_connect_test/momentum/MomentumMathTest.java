package com.example.kite_connect_test.momentum;

import java.util.List;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MomentumMathTest {

    @Test
    void windowSignalsUpAndDownInsideFifteenSeconds() {
        PriceWindow w = new PriceWindow(15_000, 0.8);
        assertEquals(PriceWindow.Signal.NONE, w.onTick(0, 1000));
        assertEquals(PriceWindow.Signal.NONE, w.onTick(5_000, 1007));
        assertEquals(PriceWindow.Signal.UP, w.onTick(10_000, 1008.5));
        assertEquals(1000, w.lastReference());

        PriceWindow d = new PriceWindow(15_000, 0.8);
        d.onTick(0, 500);
        assertEquals(PriceWindow.Signal.DOWN, d.onTick(14_000, 495.9));
        assertEquals(500, d.lastReference());
    }

    @Test
    void windowIgnoresMovesSlowerThanTheWindow() {
        PriceWindow w = new PriceWindow(15_000, 0.8);
        w.onTick(0, 1000);
        w.onTick(10_000, 1004);
        // 1000 has left the window; from 1004 a rise to 1009 is only 0.5%
        assertEquals(PriceWindow.Signal.NONE, w.onTick(16_000, 1009));
    }

    @Test
    void windowCooldownReportsOneMoveOnce() {
        PriceWindow w = new PriceWindow(15_000, 0.8);
        w.onTick(0, 1000);
        assertEquals(PriceWindow.Signal.UP, w.onTick(1_000, 1010));
        assertTrue(w.cooledDown(1_000));
        w.markSignalled(1_000);
        assertEquals(PriceWindow.Signal.UP, w.onTick(2_000, 1012));
        assertFalse(w.cooledDown(2_000));
        assertTrue(w.cooledDown(16_000));
    }

    @Test
    void windowGrowsPastItsInitialCapacity() {
        PriceWindow w = new PriceWindow(15_000, 0.8);
        for (int i = 0; i < 100; i++) w.onTick(i * 100L, 1000);
        assertEquals(100, w.size());
        assertEquals(PriceWindow.Signal.UP, w.onTick(10_050, 1008.5));
    }

    @Test
    void stopStaysAtOnePercentUntilTwoThenTrailsTwoBehind() {
        assertEquals(-1, StopMath.trailedStopPct(0.0, 1, 1, 2), 1e-9);
        assertEquals(-1, StopMath.trailedStopPct(-0.8, 1, 1, 2), 1e-9);
        assertEquals(-1, StopMath.trailedStopPct(1.5, 1, 1, 2), 1e-9);   // +1.5%: still -1%
        assertEquals(0, StopMath.trailedStopPct(1.9999999999999, 1, 1, 2), 1e-9);  // float noise at exactly 2% counts as 2%
        assertEquals(0, StopMath.trailedStopPct(2.0, 1, 1, 2), 1e-9);    // +2%: cost
        assertEquals(1, StopMath.trailedStopPct(3.7, 1, 1, 2), 1e-9);    // +3.7%: +1%
        assertEquals(3, StopMath.trailedStopPct(5.5, 1, 1, 2), 1e-9);    // +5.5%: +3%
    }

    @Test
    void tightStartIsThreeQuartersThenTheSameTrail() {
        assertEquals(-0.75, StopMath.trailedStopPct(0.0, 0.75, 1, 2), 1e-9);
        assertEquals(-0.75, StopMath.trailedStopPct(1.2, 0.75, 1, 2), 1e-9);
        assertEquals(0, StopMath.trailedStopPct(2.0, 0.75, 1, 2), 1e-9);
        assertEquals(2, StopMath.trailedStopPct(4.1, 0.75, 1, 2), 1e-9);
    }

    @Test
    void lagEqualToStartGivesTheOldTwoPercentRule() {
        assertEquals(-2, StopMath.trailedStopPct(0.4, 2, 1, 2), 1e-9);
        assertEquals(-1, StopMath.trailedStopPct(1.0, 2, 1, 2), 1e-9);
        assertEquals(0, StopMath.trailedStopPct(2.0, 2, 1, 2), 1e-9);
        assertEquals(1, StopMath.trailedStopPct(3.7, 2, 1, 2), 1e-9);
    }

    @Test
    void stopPricesSitOnTheTickGrid() {
        assertEquals(988.80, StopMath.stopTrigger(true, 1009, -2, 0.05), 1e-9);
        assertEquals(998.90, StopMath.stopTrigger(true, 1009, -1, 0.05), 1e-9);
        assertEquals(1009.00, StopMath.stopTrigger(true, 1009, 0, 0.05), 1e-9);
        assertEquals(510.00, StopMath.stopTrigger(false, 500, -2, 0.05), 1e-9);
        assertEquals(505.05, StopMath.stopTrigger(false, 500.03, -1, 0.05), 1e-9);
        assertEquals(978.90, StopMath.stopLimit(true, 988.80, 1, 0.05), 1e-9);
        assertEquals(515.10, StopMath.stopLimit(false, 510.00, 1, 0.05), 1e-9);
    }

    @Test
    void marketableLimitCrossesTheSpreadAndRespectsCircuits() {
        assertEquals(1014.05, StopMath.marketableLimit(true, 1009, 0.5, 0.05, 900, 1100), 1e-9);
        assertEquals(1003.95, StopMath.marketableLimit(false, 1009, 0.5, 0.05, 900, 1100), 1e-9);
        assertEquals(1010.00, StopMath.marketableLimit(true, 1009, 0.5, 0.05, 900, 1010), 1e-9);
        assertEquals(1008.00, StopMath.marketableLimit(false, 1009, 0.5, 0.05, 1008, 1100), 1e-9);
        assertTrue(StopMath.marketableLimit(true, 250.10, 0.5, 0.05, 0, 0) > 250.10);
        assertTrue(StopMath.marketableLimit(false, 250.10, 0.5, 0.05, 0, 0) < 250.10);
    }

    @Test
    void rateLimiterKeepsUnderKitesLimits() {
        AtomicLong now = new AtomicLong(1_000_000);
        OrderRateLimiter l = new OrderRateLimiter(8, 300, now::get);
        for (int i = 0; i < 8; i++) assertEquals(0, l.tryAcquire());
        long wait = l.tryAcquire();
        assertTrue(wait > 0 && wait <= 1001, "9th order in a second must wait, got " + wait);
        now.addAndGet(1001);
        assertEquals(0, l.tryAcquire());
    }

    @Test
    void rateLimiterPerMinuteCap() {
        AtomicLong now = new AtomicLong(0);
        OrderRateLimiter l = new OrderRateLimiter(100, 10, now::get);
        for (int i = 0; i < 10; i++) {
            assertEquals(0, l.tryAcquire());
            now.addAndGet(1000);
        }
        assertTrue(l.tryAcquire() > 0);
        now.addAndGet(60_000);
        assertEquals(0, l.tryAcquire());
    }

    @Test
    void universeFilterKeepsOnlyPlainNseStocksInTheBand() {
        assertTrue(MomentumSymbol.isTradableEquity("NSE", "NSE", "EQ", "RELIANCE"));
        assertTrue(MomentumSymbol.isTradableEquity("NSE", "NSE", "EQ", "M&M"));
        assertTrue(MomentumSymbol.isTradableEquity("NSE", "NSE", "EQ", "BAJAJ-AUTO"));
        assertFalse(MomentumSymbol.isTradableEquity("NSE", "NSE", "EQ", "SGBJUN31-GB"));  // gold bond
        assertFalse(MomentumSymbol.isTradableEquity("NSE", "NSE", "EQ", "XYZ-BE"));       // trade-to-trade
        assertFalse(MomentumSymbol.isTradableEquity("NSE", "INDICES", "EQ", "NIFTY 50"));
        assertFalse(MomentumSymbol.isTradableEquity("BSE", "BSE", "EQ", "RELIANCE"));
        assertFalse(MomentumSymbol.isTradableEquity("NSE", "NFO-OPT", "CE", "NIFTY26DEC24000CE"));
        for (String fund : List.of("NIFTYBEES", "LIQUIDBETF", "CASHIETF", "SBILIQETF", "SBI10YGILT", "GSEC10IETF",
                "ABSLLIQUID", "LIQUIDBETA", "AONELIQUID", "EBBETF0430")) {
            assertTrue(MomentumSymbol.looksLikeFund(fund, null), fund);
        }
        assertTrue(MomentumSymbol.looksLikeFund("MOM100", "MOTILAL OSWAL NASDAQ 100 ETF"));
        for (String stock : List.of("RELIANCE", "SWELECTES", "PERNIASPOP", "GILLETTE", "BETA", "M&M")) {
            assertFalse(MomentumSymbol.looksLikeFund(stock, stock + " LIMITED"), stock);
        }
        assertTrue(MomentumSymbol.inPriceBand(200, 200, 20000));
        assertTrue(MomentumSymbol.inPriceBand(20000, 200, 20000));
        assertFalse(MomentumSymbol.inPriceBand(199.95, 200, 20000));
        assertFalse(MomentumSymbol.inPriceBand(20000.05, 200, 20000));
    }
}
