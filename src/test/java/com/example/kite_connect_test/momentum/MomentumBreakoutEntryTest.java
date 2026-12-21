package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.momentum.MomentumPosition.Status;
import com.example.kite_connect_test.ticker.TickerManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import org.mockito.ArgumentMatchers;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * After a candle signal the entry waits for the price to go above the signal candle's high (below
 * its low for a sell), and gives up after 2 minutes.
 */
class MomentumBreakoutEntryTest {

    private static final long TEN_AM = ZonedDateTime.of(2026, 12, 17, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
            .toInstant().toEpochMilli();
    private static final MomentumSymbol ABC = new MomentumSymbol(101, "ABC", 0.05, 1000, 800, 1200, 0);

    @TempDir
    Path tmp;
    private final AtomicLong clock = new AtomicLong(TEN_AM);
    private MomentumEngine engine;
    private MomentumEngineTest.FakeBroker broker;
    private int maxOpen = 5;
    private double maxLoss = 5000;

    private MomentumEngine engine(boolean live) {
        return engine(live, null);
    }

    private MomentumEngine engine(boolean live, TickerManager ticker) {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setInitialStopPct(2);   // the prices below were worked out with a 2% starting stop
        p.setUnsubscribeAfterTrade(true);   // the two tests below check the unsubscribe
        p.setLogDir(tmp.toString());
        p.setLive(live);
        p.setExcludeListingDay(false);
        p.setMaxOpenPositions(maxOpen);
        p.setMaxDailyLoss(maxLoss);
        broker = new MomentumEngineTest.FakeBroker();
        engine = new MomentumEngine(p, ticker, null, broker, new MomentumJournal(p), clock::get);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
        return engine;
    }

    @AfterEach
    void stop() {
        if (engine != null) engine.stopAll();
    }

    private void tick(double price, long ms) {
        clock.set(TEN_AM + ms);
        engine.onTickForTest(ABC.token(), price, TEN_AM + ms);
    }

    private void closeAt(long boundaryMs) {
        clock.set(TEN_AM + boundaryMs + 1000);
        engine.closeCandlesForTest(TEN_AM + boundaryMs);
    }

    /** 10:00:00-10:00:15 opens 1000, reaches 1012 and closes 1009 (+0.9%), checked at 10:00:16. */
    private MomentumPosition upSignal() {
        tick(1000, 0);
        tick(1012, 5_000);
        tick(1009, 10_000);
        closeAt(15_000);
        assertEquals(1, engine.positions().size());
        return engine.positions().get(0);
    }

    @Test
    void paperWaitsAboveTheHighThenFills() {
        engine(false);
        MomentumPosition p = upSignal();
        assertEquals(Status.PENDING_ENTRY, p.status);
        assertEquals(1012, p.entryTrigger, 1e-9);
        assertEquals(1, engine.openCount());          // the waiting entry holds a slot
        tick(1011.5, 17_000);                          // not above the high yet
        assertEquals(Status.PENDING_ENTRY, p.status);
        tick(1012.5, 40_000);                          // goes above 1012
        assertEquals(Status.OPEN, p.status);
        assertTrue(p.isLong);
        assertEquals(1012.5, p.entryPrice, 1e-9);
        assertEquals(p.requestedQty, p.qty);
    }

    @Test
    void paperGivesUpAfterTwoMinutes() {
        engine(false);
        MomentumPosition p = upSignal();
        tick(1011, 135_000);                           // 10:02:15, still waiting
        assertEquals(Status.PENDING_ENTRY, p.status);
        tick(1011, 136_000);                           // 10:02:16, two minutes after the check
        assertEquals(Status.CLOSED, p.status);
        assertTrue(p.exitReason.contains("did not go above 1012.0 by 10:02:16"), p.exitReason);
        assertEquals(0, engine.openCount());
        tick(1013, 140_000);                           // too late: no trade
        assertEquals(Status.CLOSED, p.status);
        assertEquals(1, engine.positions().size());
    }

    @Test
    void sellWaitsBelowTheLow() {
        engine(false);
        tick(1000, 15_000);
        tick(985, 20_000);
        tick(990, 29_000);                             // -1.0% open to close, low 985
        closeAt(30_000);
        MomentumPosition p = engine.positions().get(0);
        assertFalse(p.isLong);
        assertEquals(Status.PENDING_ENTRY, p.status);
        assertEquals(985, p.entryTrigger, 1e-9);
        tick(986, 35_000);
        assertEquals(Status.PENDING_ENTRY, p.status);
        tick(984.5, 40_000);
        assertEquals(Status.OPEN, p.status);
        assertEquals(984.5, p.entryPrice, 1e-9);
    }

    @Test
    void entersAtOnceWhenThePriceIsAlreadyAboveTheHigh() {
        engine(false);
        tick(1000, 0);
        tick(1009, 14_000);                            // high and close 1009
        tick(1010, 15_200);                            // closes the candle, already above its high
        MomentumPosition p = engine.positions().get(0);
        assertEquals(Status.OPEN, p.status);
        assertEquals(1010, p.entryPrice, 1e-9);
    }

    @Test
    void squareOffDropsAWaitingEntry() {
        engine(false);
        MomentumPosition p = upSignal();
        engine.exitAll("square-off");
        assertEquals(Status.CLOSED, p.status);
        assertEquals("square-off", p.exitReason);
        assertEquals(0, engine.openCount());
        tick(1013, 20_000);
        assertEquals(Status.CLOSED, p.status);
    }

    @Test
    void liveSendsAnSlBuyWithTheTriggerAtTheHigh() throws Exception {
        engine(true);
        MomentumPosition p = upSignal();
        await(() -> !broker.calls.isEmpty());
        String call = broker.calls.get(0);
        assertTrue(call.startsWith("placeStopLimit ABC BUY " + p.requestedQty + " trg 1012.0 lmt 1017.1"), call);
        await(() -> p.entryOrderId != null);
        engine.onOrderUpdate(MomentumEngineTest.update(p.entryOrderId, "TRIGGER PENDING", 0, 0));
        assertEquals(Status.PENDING_ENTRY, p.status);
        engine.onOrderUpdate(MomentumEngineTest.update(p.entryOrderId, "COMPLETE", p.requestedQty, 1012.4));
        assertEquals(Status.OPEN, p.status);
        assertEquals(1012.4, p.entryPrice, 1e-9);
        await(() -> broker.calls.stream().anyMatch(c -> c.startsWith("placeStopLimit ABC SELL")));   // the trade's stop
    }

    @Test
    void liveEntryCancelledUntriggeredSaysWhy() throws Exception {
        engine(true);
        MomentumPosition p = upSignal();
        await(() -> p.entryOrderId != null);
        engine.onOrderUpdate(MomentumEngineTest.update(p.entryOrderId, "CANCELLED", 0, 0));
        assertEquals(Status.CLOSED, p.status);
        assertTrue(p.exitReason.contains("did not go above 1012.0"), p.exitReason);
        assertEquals(0, engine.openCount());
    }

    @Test
    void closedTradeStopsWatchingTheStock() {
        TickerManager ticker = mock(TickerManager.class);
        engine(false, ticker);
        MomentumPosition p = upSignal();
        tick(1012.5, 20_000);
        assertEquals(Status.OPEN, p.status);
        assertTrue(engine.universeSymbolsForTest().contains("ABC"));
        verify(ticker, never()).unsubscribeToken(ArgumentMatchers.<java.util.ArrayList<Long>>any(), anyBoolean());
        tick(990, 30_000);                             // through the 2% stop
        assertEquals(Status.CLOSED, p.status);
        assertFalse(engine.universeSymbolsForTest().contains("ABC"));
        verify(ticker, timeout(2000)).unsubscribeToken(eq(new java.util.ArrayList<>(java.util.List.of(101L))), eq(true));
    }

    @Test
    void droppedWaitingEntryAlsoStopsWatchingTheStock() {
        TickerManager ticker = mock(TickerManager.class);
        engine(false, ticker);
        MomentumPosition p = upSignal();
        tick(1011, 136_000);                           // two minutes without going above the high
        assertEquals(Status.CLOSED, p.status);
        assertFalse(engine.universeSymbolsForTest().contains("ABC"));
        verify(ticker, timeout(2000)).unsubscribeToken(eq(new java.util.ArrayList<>(java.util.List.of(101L))), eq(true));
    }

    private static final MomentumSymbol XYZ = new MomentumSymbol(102, "XYZ", 0.05, 500, 400, 600, 0);

    /** ABC and XYZ both close a candle up 1% and are already above its high, so both want to enter. */
    private void twoSignals() {
        engine.addToUniverse(XYZ);
        clock.set(TEN_AM);
        engine.onTickForTest(ABC.token(), 1000, TEN_AM);
        engine.onTickForTest(XYZ.token(), 500, TEN_AM);
        clock.set(TEN_AM + 14_000);
        engine.onTickForTest(ABC.token(), 1010, TEN_AM + 14_000);
        engine.onTickForTest(XYZ.token(), 505, TEN_AM + 14_000);
        clock.set(TEN_AM + 15_200);
        engine.onTickForTest(ABC.token(), 1011, TEN_AM + 15_200);
        engine.onTickForTest(XYZ.token(), 505.5, TEN_AM + 15_200);
    }

    @Test
    void paperTakesEverySignalPastTheOpenTradeLimit() {
        maxOpen = 1;
        engine(false);
        twoSignals();
        assertEquals(2, engine.positions().size());
        assertEquals(2, engine.openCount());
    }

    @Test
    void realTradesKeepTheOpenTradeLimit() throws Exception {
        maxOpen = 1;
        engine(true);
        twoSignals();
        assertEquals(1, engine.positions().size());
    }

    @Test
    void paperGoesOnPastTheLossLimitAndKeepsLaterTradesApart() throws Exception {
        maxLoss = 100;
        engine(false);
        tick(1000, 0);
        tick(1009, 14_000);
        tick(1010, 15_200);                            // ABC in at 1010
        MomentumPosition abc = engine.positions().get(0);
        tick(985, 20_000);                             // stopped out: a loss above 100
        assertEquals(Status.CLOSED, abc.status);
        assertTrue(abc.pnl() < -100);
        Map<String, Object> st = engine.status();
        assertNotEquals(0L, st.get("paperLossLimitHitAt"));
        assertEquals(false, st.get("paused"));

        engine.addToUniverse(XYZ);                     // a later signal is still traded
        clock.set(TEN_AM + 30_000);
        engine.onTickForTest(XYZ.token(), 500, TEN_AM + 30_000);
        clock.set(TEN_AM + 44_000);
        engine.onTickForTest(XYZ.token(), 505, TEN_AM + 44_000);
        clock.set(TEN_AM + 45_200);
        engine.onTickForTest(XYZ.token(), 505.5, TEN_AM + 45_200);
        MomentumPosition xyz = engine.positions().get(1);
        assertEquals(Status.OPEN, xyz.status);
        assertFalse(abc.afterLossLimit);
        assertTrue(xyz.afterLossLimit);
        clock.set(TEN_AM + 50_000);
        engine.onTickForTest(XYZ.token(), 510, TEN_AM + 50_000);
        engine.exitAll("test");
        assertEquals(Status.CLOSED, xyz.status);

        st = engine.status();
        assertEquals(Math.round(abc.pnl() * 100) / 100.0, (double) st.get("pnlBeforeLossLimit"), 1e-9);
        assertEquals(Math.round(xyz.pnl() * 100) / 100.0, (double) st.get("pnlAfterLossLimit"), 1e-9);
        assertEquals(1, st.get("tradesAfterLossLimit"));
        assertTrue(engine.sideSummary(true).startsWith("BUY 2 trades, 1 won, 1 lost"), engine.sideSummary(true));
        assertEquals("SELL 0 trades, 0 won, 0 lost, P&L 0.00", engine.sideSummary(false));
        await(() -> fileWith("momentum-trades-after-loss-limit-", "XYZ"));
        await(() -> fileWith("momentum-trades-2", "ABC"));
        assertFalse(fileWith("momentum-trades-2", "XYZ"));
    }

    private boolean fileWith(String prefix, String text) {
        try (var files = java.nio.file.Files.list(tmp)) {
            for (Path f : files.filter(f -> f.getFileName().toString().startsWith(prefix)).toList()) {
                if (java.nio.file.Files.readString(f).contains(text)) return true;
            }
            return false;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static void await(BooleanSupplier cond) throws InterruptedException {
        long end = System.currentTimeMillis() + 3000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out");
            Thread.sleep(10);
        }
    }
}
