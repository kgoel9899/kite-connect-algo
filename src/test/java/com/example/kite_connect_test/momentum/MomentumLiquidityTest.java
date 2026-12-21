package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * At each signal the order book from the latest full-mode tick must take the trade: a buy-sell gap of at most
 * 0.1% and at least 3x the trade's quantity in the top 5 levels it trades against. Its liquidity goes to the CSV.
 */
class MomentumLiquidityTest {

    private static final long TEN_AM = ZonedDateTime.of(2026, 12, 17, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
            .toInstant().toEpochMilli();
    private static final MomentumSymbol ABC = new MomentumSymbol(101, "ABC", 0.05, 1000, 800, 1200, 0);

    @TempDir
    Path tmp;
    private final AtomicLong clock = new AtomicLong(TEN_AM);
    private MomentumEngine engine;

    private void engine() {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // this test is about the order book
        p.setLogDir(tmp.toString());
        p.setEntryOnBreakout(false);
        p.setCapitalPerTrade(100_000);   // as in application.properties: 99 shares at 1009
        engine = new MomentumEngine(p, null, null, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), clock::get);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
        engine.setTradedAtPickForTest(ABC.token(), 50_000_000);
    }

    @AfterEach
    void stop() {
        if (engine != null) engine.stopAll();
    }

    /** A tick with its order book: best bid and ask, and the quantity in the top 5 levels of each side. */
    private void tick(double price, long ms, double bid, double ask, long bidQty, long askQty) {
        clock.set(TEN_AM + ms);
        engine.onTickForTest(ABC.token(), price, TEN_AM + ms, TEN_AM + ms, 100_000, bid, ask, bidQty, askQty);
    }

    /** A 1000 -> 1009 candle (+0.9%) ending with this order book, then the 10:00:15 close. qty would be 99. */
    private void upCandle(double bid, double ask, long bidQty, long askQty) {
        tick(1000, 0, 999.95, 1000.05, 10_000, 10_000);
        tick(1009, 10_000, bid, ask, bidQty, askQty);
        clock.set(TEN_AM + 16_000);
        engine.closeCandlesForTest(TEN_AM + 15_000);
    }

    @Test
    void thinSellSideSkipsABuy() {
        engine();
        upCandle(1008.95, 1009.05, 50_000, 250);   // 250 is under 3 x 99
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void wideGapSkipsTheSignal() {
        engine();
        upCandle(1007.5, 1010, 50_000, 50_000);   // about 0.25%
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void emptySideSkipsTheSignal() {
        engine();
        upCandle(1008.95, 0, 50_000, 0);
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void aShortLooksAtTheBuySide() {
        engine();
        tick(1000, 0, 999.95, 1000.05, 10_000, 10_000);
        tick(991, 10_000, 990.95, 991.05, 100, 50_000);   // plenty to buy from, little to sell into
        clock.set(TEN_AM + 16_000);
        engine.closeCandlesForTest(TEN_AM + 15_000);
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void liquidBookEntersAndItsLiquidityGoesToTheTradesFile() throws Exception {
        engine();
        upCandle(1008.95, 1009.05, 50_000, 5_000);
        assertEquals(1, engine.positions().size());
        MomentumPosition p = engine.positions().get(0);
        assertEquals(99, p.qty);
        assertEquals(5_000, p.liquidity.depthQty());
        assertEquals(0.0099, p.liquidity.spreadPct(), 1e-4);

        tick(998, 30_000, 997.95, 998.05, 50_000, 5_000);   // through the 1% stop
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        engine.stopAll();
        engine = null;
        Path file = Files.list(tmp).filter(f -> f.getFileName().toString().matches("momentum-trades-\\d.*\\.csv"))
                .findFirst().orElseThrow();
        List<String> lines = Files.readAllLines(file);
        assertTrue(lines.get(0).endsWith(",spread_pct,depth_qty,depth_x_qty,traded_cr_at_pick,traded_cr_at_signal"));
        assertTrue(lines.get(1).endsWith(",0.010,5000,50.51,5.00,10.09"), lines.get(1));
    }

    @Test
    void aTradedStockStaysWatchedButCannotTradeAgain() {
        engine();
        upCandle(1008.95, 1009.05, 50_000, 5_000);
        MomentumPosition p = engine.positions().get(0);
        tick(998, 30_000, 997.95, 998.05, 50_000, 5_000);
        assertEquals(MomentumPosition.Status.CLOSED, p.status);
        assertTrue(engine.universeSymbolsForTest().contains("ABC"), "still watched, so its candles cover the day");

        tick(998, 45_000, 997.95, 998.05, 50_000, 50_000);
        tick(1008, 55_000, 1007.95, 1008.05, 50_000, 50_000);   // +1% candle
        clock.set(TEN_AM + 61_000);
        engine.closeCandlesForTest(TEN_AM + 60_000);
        assertEquals(1, engine.positions().size());
    }
}
