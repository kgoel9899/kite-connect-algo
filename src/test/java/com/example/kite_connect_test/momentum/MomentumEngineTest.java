package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Order;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the engine with no Kite connection: paper mode, and live mode against a fake broker. */
class MomentumEngineTest {

    private static final long TEN_AM = ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
            .toInstant().toEpochMilli();
    private static final MomentumSymbol ABC = new MomentumSymbol(101, "ABC", 0.05, 1000, 900, 1100, 0);

    @TempDir
    Path tmp;
    private final AtomicLong offset = new AtomicLong();
    private final long realStart = System.currentTimeMillis();
    private MomentumEngine engine;

    private long now() {
        return TEN_AM + offset.get() + (System.currentTimeMillis() - realStart);
    }

    private MomentumEngine engine(boolean live, MomentumBroker broker) {
        return engine(live, broker, 2);   // the prices below were worked out with a 2% starting stop
    }

    private MomentumEngine engine(boolean live, MomentumBroker broker, double initialStopPct) {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setInitialStopPct(initialStopPct);
        p.setLive(live);
        p.setLogDir(tmp.toString());
        p.setSignalOnCandleClose(false);   // these tests are about entries and exits, so they use the quick rolling-window signal
        engine = new MomentumEngine(p, null, null, broker, new MomentumJournal(p), this::now);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
        return engine;
    }

    @AfterEach
    void stop() {
        if (engine != null) engine.stopAll();
    }

    private void tick(double price, long atOffsetMs) {
        offset.set(atOffsetMs);
        engine.onTickForTest(ABC.token(), price, now());
    }

    @Test
    void paperLongTrailsToCostAndStopsOutFlat() {
        engine(false, new FakeBroker());
        tick(1000, 0);
        tick(1009, 5_000);   // +0.9% in 5 s -> buy
        assertEquals(1, engine.positions().size());
        MomentumPosition p = engine.positions().get(0);
        assertEquals(MomentumPosition.Status.OPEN, p.status);
        assertEquals(9, p.qty);                   // 10,000 / 1009
        assertEquals(988.80, p.stopTrigger, 1e-9); // -2%

        tick(1019.2, 20_000);                     // +1%
        assertEquals(-1, p.stopPct, 1e-9);
        assertEquals(998.90, p.stopTrigger, 1e-9);
        tick(1029.2, 40_000);                     // +2%
        assertEquals(0, p.stopPct, 1e-9);
        assertEquals(1009.00, p.stopTrigger, 1e-9);
        tick(1015, 60_000);                       // gives back, stop stays at cost
        assertEquals(MomentumPosition.Status.OPEN, p.status);
        tick(1008.5, 70_000);                     // through cost
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        assertEquals("stop", p.exitReason);
        assertEquals(0, p.pnl(), 1e-9);
        assertEquals(0, engine.openCount());
    }

    @Test
    void tightCompanionStopsOutAtThreeQuartersWhileTheTradeStaysOpen() {
        engine(false, new FakeBroker());
        tick(1000, 0);
        tick(1009, 5_000);                        // buy 9 at 1009
        MomentumPosition p = engine.positions().get(0);
        assertTrue(p.tightOpen);
        assertEquals(-0.75, p.tightStopPct, 1e-9);
        assertEquals(1001.40, p.tightStopTrigger, 1e-9);   // 1009 * 0.9925 rounded down to the tick
        tick(1001.35, 10_000);
        assertFalse(p.tightOpen);
        assertEquals("stop", p.tightExitReason);
        assertEquals((1001.40 - 1009) * 9, p.tightPnl(), 1e-6);
        assertEquals(p.tightPnl(), engine.tightRealisedPnl(), 1e-6);
        assertEquals(MomentumPosition.Status.OPEN, p.status);   // the main trade's stop is at -1%
        assertEquals(0, engine.realisedPnl(), 1e-9);
    }

    @Test
    void bothStopsHoldUntilTwoPercentThenTrailTwoBehind() {
        engine(false, new FakeBroker(), 1);   // the shipped settings: 1% start, 0.75% tight start, 2% lag
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);
        assertEquals(-1, p.stopPct, 1e-9);
        tick(1019.2, 10_000);                     // +1%: neither moves
        assertEquals(-1, p.stopPct, 1e-9);
        assertEquals(-0.75, p.tightStopPct, 1e-9);
        tick(1004, 15_000);                       // a dip to -0.5% keeps both trades
        assertTrue(p.tightOpen);
        assertEquals(MomentumPosition.Status.OPEN, p.status);
        tick(1029.2, 20_000);                     // +2%: both at cost
        assertEquals(0, p.stopPct, 1e-9);
        assertEquals(0, p.tightStopPct, 1e-9);
        assertEquals(1009.00, p.tightStopTrigger, 1e-9);
        tick(1039.3, 40_000);                     // +3%: both at +1%
        assertEquals(1, p.stopPct, 1e-9);
        assertEquals(1, p.tightStopPct, 1e-9);
        assertEquals(1019.05, p.tightStopTrigger, 1e-9);
        assertEquals(1019.05, p.stopTrigger, 1e-9);
        tick(1019, 50_000);                       // back through +1%
        assertFalse(p.tightOpen);
        assertEquals((1019.05 - 1009) * 9, p.tightPnl(), 1e-6);
        assertEquals((1019.05 - 1009) * 9, p.pnl(), 1e-6);
    }

    @Test
    void tightCompanionClosesWithTheTradeOnSquareOff() {
        engine(false, new FakeBroker());
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);
        tick(1012, 10_000);
        engine.exitAll("square-off");
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        assertFalse(p.tightOpen);
        assertEquals(p.exitPrice, p.tightExitPrice, 1e-9);
        assertEquals("square-off", p.tightExitReason);
        assertEquals(p.pnl(), p.tightPnl(), 1e-6);
    }

    @Test
    void paperShortStopsOutAtTwoPercent() {
        engine(false, new FakeBroker());
        tick(1000, 0);
        tick(991, 3_000);    // -0.9% -> sell
        MomentumPosition p = engine.positions().get(0);
        assertFalse(p.isLong);
        assertEquals(1010.85, p.stopTrigger, 1e-9);   // 991 * 1.02 rounded up to the tick
        tick(1011, 30_000);
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        assertEquals((991 - 1010.85) * 10, p.pnl(), 1e-6);
        assertEquals(p.pnl(), engine.realisedPnl(), 1e-6);
    }

    @Test
    void oneTradePerStockPerDayAndNoEntryOutsideHours() {
        engine(false, new FakeBroker());
        tick(1000, 0);
        tick(1009, 1_000);
        tick(985, 2_000);   // stop at 988.80 hit
        assertEquals(0, engine.openCount());
        tick(1000, 60_000);
        tick(1010, 61_000); // new move, but ABC was traded today
        assertEquals(1, engine.positions().size());

        MomentumSymbol late = new MomentumSymbol(202, "LATE", 0.05, 500, 450, 550, 0);
        engine.addToUniverse(late);
        offset.set(5L * 3600 * 1000 + 16L * 60 * 1000);    // 15:16, after the 15:15 entry cut-off
        engine.onTickForTest(202, 500, now());
        engine.onTickForTest(202, 505, now() + 1000);
        assertEquals(1, engine.positions().size());
    }

    @Test
    void noEntryNearTheCircuit() {
        engine(false, new FakeBroker());
        MomentumSymbol nearUc = new MomentumSymbol(303, "NEARUC", 0.05, 1000, 900, 1015, 0);
        engine.addToUniverse(nearUc);
        engine.onTickForTest(303, 1000, now());
        engine.onTickForTest(303, 1009, now() + 1000);  // within 1% of the 1015 upper circuit
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void liveFlowEntryStopTrailAndExit() throws Exception {
        FakeBroker b = new FakeBroker();
        engine(true, b);
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);

        await(() -> b.calls.size() >= 1);
        assertEquals("placeLimit ABC BUY 9 @1014.05", b.calls.get(0));  // 1009 + 0.5%, rounded up to the tick
        assertEquals(MomentumPosition.Status.PENDING_ENTRY, p.status);

        engine.onOrderUpdate(update("O1", "COMPLETE", 9, 1010));
        await(() -> b.calls.size() >= 2);
        assertEquals("placeStopLimit ABC SELL 9 trg 989.8 lmt 979.9", b.calls.get(1));
        assertEquals(MomentumPosition.Status.OPEN, p.status);

        tick(1020.2, 20_000);   // +1% on the 1010 fill
        await(() -> b.calls.size() >= 3);
        assertEquals("modifyStopLimit O2 9 trg 999.9 lmt 989.9", b.calls.get(2));

        b.latestStatus = "CANCELLED";
        assertTrue(engine.exitOne(p.id, "test"));
        await(() -> b.calls.size() >= 5);
        assertEquals("cancel O2", b.calls.get(3));
        assertTrue(b.calls.get(4).startsWith("placeLimit ABC SELL 9 @"), b.calls.get(4));

        engine.onOrderUpdate(update("O3", "COMPLETE", 9, 1019));
        await(() -> p.status == MomentumPosition.Status.CLOSED);
        assertEquals(81, p.pnl(), 1e-9);
        assertEquals("test", p.exitReason);
    }

    @Test
    void stopThatFilledDuringExitIsNotExitedTwice() throws Exception {
        FakeBroker b = new FakeBroker();
        engine(true, b);
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);
        await(() -> b.calls.size() >= 1);
        engine.onOrderUpdate(update("O1", "COMPLETE", 9, 1010));
        await(() -> b.calls.size() >= 2);

        b.latestStatus = "COMPLETE";      // the stop filled just as we cancelled it
        b.latestAvg = "989.5";
        engine.exitOne(p.id, "square-off");
        await(() -> p.status == MomentumPosition.Status.CLOSED);
        Thread.sleep(200);
        assertEquals(List.of("cancel O2"), b.calls.subList(2, b.calls.size()));
        assertEquals((989.5 - 1010) * 9, p.pnl(), 1e-9);
    }

    @Test
    void fillUpdateThatBeatsThePlaceOrderReplyIsNotLost() throws Exception {
        FakeBroker b = new FakeBroker();
        b.fillBeforeReturning = true;
        engine(true, b);
        b.engine = engine;
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);
        await(() -> p.status == MomentumPosition.Status.OPEN);
        assertEquals(1010, p.entryPrice, 1e-9);
    }

    @Test
    void handClosedTradeIsRecordedAndItsStopCancelled() throws Exception {
        FakeBroker b = new FakeBroker();
        engine(true, b);
        tick(1000, 0);
        tick(1009, 5_000);
        MomentumPosition p = engine.positions().get(0);
        await(() -> b.calls.size() >= 1);
        engine.onOrderUpdate(update("O1", "COMPLETE", 9, 1010));
        await(() -> b.calls.size() >= 2);

        Order manual = update("MAN1", "COMPLETE", 9, 1030);
        manual.tag = null;
        manual.transactionType = "SELL";
        engine.onOrderUpdate(manual);
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        assertEquals("closed by hand", p.exitReason);
        await(() -> b.calls.contains("cancel O2"));
    }

    // ------------------------------------------------------------------ helpers

    static Order update(String id, String status, int filled, double avg) {
        Order o = new Order();
        o.orderId = id;
        o.status = status;
        o.filledQuantity = String.valueOf(filled);
        o.averagePrice = String.valueOf(avg);
        o.tag = KiteMomentumBroker.TAG;
        o.tradingSymbol = "ABC";
        return o;
    }

    private static void await(BooleanSupplier cond) throws InterruptedException {
        long end = System.currentTimeMillis() + 3000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out");
            Thread.sleep(10);
        }
    }

    static final class FakeBroker implements MomentumBroker {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger ids = new AtomicInteger();
        volatile String latestStatus = "OPEN";
        volatile String latestAvg = "0";
        volatile boolean fillBeforeReturning;
        volatile MomentumEngine engine;

        @Override
        public String placeLimit(String s, boolean isBuy, int qty, double price) {
            String id = "O" + ids.incrementAndGet();
            calls.add("placeLimit " + s + " " + (isBuy ? "BUY" : "SELL") + " " + qty + " @" + price);
            if (fillBeforeReturning && engine != null) engine.onOrderUpdate(update(id, "COMPLETE", qty, 1010));
            return id;
        }

        @Override
        public String placeStopLimit(String s, boolean isBuy, int qty, double trigger, double limit) {
            calls.add("placeStopLimit " + s + " " + (isBuy ? "BUY" : "SELL") + " " + qty + " trg " + trigger + " lmt " + limit);
            return "O" + ids.incrementAndGet();
        }

        @Override
        public void modifyStopLimit(String id, int qty, double trigger, double limit) {
            calls.add("modifyStopLimit " + id + " " + qty + " trg " + trigger + " lmt " + limit);
        }

        @Override
        public void modifyLimit(String id, int qty, double price) {
            calls.add("modifyLimit " + id + " " + qty + " @" + price);
        }

        @Override
        public void cancel(String id) {
            calls.add("cancel " + id);
        }

        @Override
        public Order latest(String id) {
            Order o = new Order();
            o.orderId = id;
            o.status = latestStatus;
            o.averagePrice = latestAvg;
            return o;
        }
    }
}
