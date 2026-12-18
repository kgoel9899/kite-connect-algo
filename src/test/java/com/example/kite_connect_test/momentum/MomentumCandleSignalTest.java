package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.models.HistoricalData;
import com.zerodhatech.models.OHLC;
import com.zerodhatech.models.Quote;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The signal is read from finished 15-second candles: at 10:00:16 the 10:00:00-10:00:15 candle is
 * checked, and only its open-to-close move counts. Also the listing-day checks.
 */
class MomentumCandleSignalTest {

    private static final long TEN_AM = ZonedDateTime.of(2026, 12, 17, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
            .toInstant().toEpochMilli();
    private static final MomentumSymbol ABC = new MomentumSymbol(101, "ABC", 0.05, 1000, 800, 1200, 0);

    @TempDir
    Path tmp;
    private final AtomicLong clock = new AtomicLong(TEN_AM);
    private MomentumEngine engine;

    private MomentumEngine engine(KiteConnect kite, TickerManager ticker) {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setHistoryCallGapMillis(0);
        p.setEntryOnBreakout(false);   // these tests are about the signal; MomentumBreakoutEntryTest covers the wait above the high
        engine = new MomentumEngine(p, ticker, kite, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), clock::get);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
        return engine;
    }

    @AfterEach
    void stop() {
        if (engine != null) engine.stopAll();
    }

    /** A tick at {@code ms} after 10:00:00 (negative is before 10:00). */
    private void tick(double price, long ms) {
        clock.set(TEN_AM + ms);
        engine.onTickForTest(ABC.token(), price, TEN_AM + ms);
    }

    /** What the timer does at 10:00:16 for the candle that ended at 10:00:15. */
    private void closeAt(long boundaryMs) {
        clock.set(TEN_AM + boundaryMs + 1000);
        engine.closeCandlesForTest(TEN_AM + boundaryMs);
    }

    @Test
    void entersOnlyWhenTheCandleEndsAndOpenToCloseIsBigEnough() {
        engine(null, null);
        tick(1000, 0);
        tick(1012, 5_000);       // +1.2% inside the candle: no entry yet
        tick(1009, 10_000);
        assertTrue(engine.positions().isEmpty());
        closeAt(15_000);         // 1000 -> 1009 = +0.9% open to close
        assertEquals(1, engine.positions().size());
        MomentumPosition p = engine.positions().get(0);
        assertTrue(p.isLong);
        assertEquals(1009, p.entryPrice, 1e-9);
    }

    @Test
    void highAndLowDoNotCountOnlyOpenAndClose() {
        engine(null, null);
        tick(1000, 0);
        tick(1015, 5_000);       // high is 1.5% above the open
        tick(1003, 12_000);      // but it closes only 0.3% up
        closeAt(15_000);
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void sellsWhenTheCandleClosesDownEnough() {
        engine(null, null);
        tick(1000, 15_000);
        tick(990, 29_000);       // -1.0%
        closeAt(30_000);
        assertEquals(1, engine.positions().size());
        assertFalse(engine.positions().get(0).isLong);
    }

    @Test
    void firstTickOfTheNextCandleAlsoClosesIt() {
        engine(null, null);
        tick(1000, 0);
        tick(1009, 14_000);
        tick(1010, 15_200);      // before the timer: this tick closes the candle and is the entry price
        assertEquals(1, engine.positions().size());
        assertEquals(1010, engine.positions().get(0).entryPrice, 1e-9);
        closeAt(15_000);         // the timer then finds nothing more to close
        assertEquals(1, engine.positions().size());
    }

    @Test
    void candleThatStartedBefore10IsNotUsed() {
        engine(null, null);
        tick(1000, -15_000);     // 09:59:45
        tick(1010, -1_000);      // +1% by 09:59:59
        closeAt(0);              // checked at 10:00:01
        assertTrue(engine.positions().isEmpty());
    }

    /** An engine with the volume check on: candle volume at least 3x each of the 15 candles before it. */
    private void volumeEngine() {
        engine(null, null);
        engine.stopAll();
        MomentumProperties p = new MomentumProperties();
        p.setLogDir(tmp.toString());
        p.setHistoryCallGapMillis(0);
        p.setEntryOnBreakout(false);
        engine = new MomentumEngine(p, null, null, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), clock::get);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
    }

    private long volumeToday;

    /** A tick that adds {@code traded} shares to today's volume. */
    private void tickVol(double price, long ms, long traded) {
        volumeToday += traded;
        clock.set(TEN_AM + ms);
        engine.onTickForTest(ABC.token(), price, TEN_AM + ms, TEN_AM + ms, volumeToday);
    }

    /** 15 candles from 09:56:15 to 09:59:45 trading {@code perCandle} shares each, one of them {@code biggest}. */
    private void history(long perCandle, long biggest) {
        volumeToday = 1_000_000;
        tickVol(1000, -16 * 15_000, 0);   // 09:56:00 sets the starting volume
        for (int i = 15; i >= 1; i--) tickVol(1000, -i * 15_000 + 1_000, i == 7 ? biggest : perCandle);
    }

    @Test
    void signalNeedsThreeTimesEveryOneOfTheLast15Candles() {
        volumeEngine();
        history(100, 1_000);              // average about 160, biggest 1,000
        tickVol(1000, 0, 1_000);          // closes 09:59:45 and opens the 10:00:00 candle
        tickVol(1009, 10_000, 1_900);     // the 10:00:00 candle trades 2,900: way over the average but under 3x 1,000
        closeAt(15_000);
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void signalWithEnoughVolumeEnters() {
        volumeEngine();
        history(100, 1_000);
        tickVol(1000, 0, 1_000);
        tickVol(1009, 10_000, 2_000);     // 3,000 traded: 3x the biggest
        closeAt(15_000);
        assertEquals(1, engine.positions().size());
    }

    @Test
    void quietPeriodsCountAsZeroVolume() {
        volumeEngine();
        volumeToday = 1_000_000;
        tickVol(1000, -16 * 15_000, 0);   // watched from 09:56:00, but only 3 of the 15 periods trade
        tickVol(1000, -15 * 15_000 + 1_000, 1_000);
        tickVol(1000, -10 * 15_000 + 1_000, 1_000);
        tickVol(1000, -5 * 15_000 + 1_000, 1_000);   // biggest is 1,000, the other 12 are 0
        tickVol(1000, 0, 1_000);
        tickVol(1009, 10_000, 2_500);     // 3,500 traded: 3.5x
        closeAt(15_000);
        assertEquals(1, engine.positions().size());
    }

    @Test
    void stockWatchedForUnder15CandlesDoesNotSignal() {
        volumeEngine();
        volumeToday = 1_000_000;
        tickVol(1000, -5 * 15_000, 0);    // first seen at 09:58:45
        tickVol(1000, 0, 100);
        tickVol(1009, 10_000, 50_000);
        closeAt(15_000);
        assertTrue(engine.positions().isEmpty());
    }

    @Test
    void tickThatArrivesAfterItsCandleWasClosedIsLeftOut() {
        CandleBuilder b = new CandleBuilder(15_000);
        assertNull(b.onTick(0, 100, 0));
        assertNull(b.onTick(5_000, 101, 0));
        CandleBuilder.Candle c = b.closeIfEnded(15_000);
        assertNotNull(c);
        assertEquals(100, c.open(), 1e-9);
        assertEquals(101, c.close(), 1e-9);
        assertNull(b.onTick(14_000, 105, 0));   // late tick for the closed candle
        assertEquals(1, b.lateTicksDropped());
        assertNull(b.closeIfEnded(30_000));      // and it did not start a candle of its own
    }

    @Test
    void auctionOnlyQuoteIsSpotted() {
        Quote ipo = new Quote();
        ipo.ohlc = new OHLC();
        ipo.ohlc.open = ipo.ohlc.high = ipo.ohlc.low = 512;
        ipo.lastPrice = 512;
        ipo.volumeTradedToday = 400_000;
        assertTrue(MomentumEngine.tradedOnlyInAuction(ipo));
        ipo.ohlc.high = 515;
        assertFalse(MomentumEngine.tradedOnlyInAuction(ipo));
    }

    private static HistoricalData days(String... dates) {
        HistoricalData h = new HistoricalData();
        h.dataArrayList = new ArrayList<>();
        for (String d : dates) {
            HistoricalData c = new HistoricalData();
            c.timeStamp = d + "T00:00:00+0530";
            h.dataArrayList.add(c);
        }
        return h;
    }

    @Test
    void stockWithAnEarlierDailyCandleIsKept() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        when(kite.getHistoricalData(any(Date.class), any(Date.class), eq("101"), eq("day"), anyBoolean(), anyBoolean()))
                .thenReturn(days("2026-12-15", "2026-12-16", "2026-12-17"));
        engine(kite, mock(TickerManager.class));
        assertEquals(Boolean.TRUE, engine.listedBeforeToday(101));
        assertEquals(Boolean.TRUE, engine.listedBeforeToday(101));
        verify(kite, times(1)).getHistoricalData(any(Date.class), any(Date.class), eq("101"), eq("day"), anyBoolean(), anyBoolean());
        assertEquals(Set.of("ABC"), engine.universeSymbolsForTest());
    }

    @Test
    void stockListedTodayIsDroppedAndNotTraded() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        TickerManager ticker = mock(TickerManager.class);
        when(kite.getHistoricalData(any(Date.class), any(Date.class), eq("101"), eq("day"), anyBoolean(), anyBoolean()))
                .thenReturn(days("2026-12-17"));
        engine(kite, ticker);
        tick(1000, 0);
        tick(1010, 14_000);
        closeAt(15_000);         // signals, is checked on the spot, and turns out to have listed today
        assertTrue(engine.positions().isEmpty());
        assertTrue(engine.universeSymbolsForTest().isEmpty());
        verify(ticker).unsubscribeToken(new ArrayList<>(List.of(101L)), true);
    }

    @Test
    void historyThatCannotBeReadKeepsTheStock() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        when(kite.getHistoricalData(any(Date.class), any(Date.class), anyString(), anyString(), anyBoolean(), anyBoolean()))
                .thenThrow(new RuntimeException("timeout"));
        engine(kite, mock(TickerManager.class));
        tick(1000, 0);
        tick(1010, 14_000);
        closeAt(15_000);
        assertEquals(1, engine.positions().size());
    }
}
