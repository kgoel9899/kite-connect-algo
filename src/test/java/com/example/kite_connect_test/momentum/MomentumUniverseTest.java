package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.MarketDepth;
import com.zerodhatech.models.OHLC;
import com.zerodhatech.models.Quote;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The 09:55 selection keeps only stocks in the price band that have traded enough rupees today. */
class MomentumUniverseTest {

    @TempDir
    Path tmp;

    private static Instrument eq(long token, String symbol) {
        Instrument i = new Instrument();
        i.instrument_token = token;
        i.tradingsymbol = symbol;
        i.exchange = "NSE";
        i.segment = "NSE";
        i.instrument_type = "EQ";
        i.tick_size = 0.05;
        return i;
    }

    private static Depth depth(double price) {
        Depth d = new Depth();
        d.setPrice(price);
        d.setQuantity(100);
        return d;
    }

    private static Quote quote(double prevClose, double volume, double avgPrice) {
        Quote q = new Quote();
        q.ohlc = new OHLC();
        q.ohlc.close = prevClose;
        q.volumeTradedToday = volume;
        q.averagePrice = avgPrice;
        q.lowerCircuitLimit = prevClose * 0.8;
        q.upperCircuitLimit = prevClose * 1.2;
        q.depth = new MarketDepth();
        q.depth.buy = List.of(depth(avgPrice - 0.05));
        q.depth.sell = List.of(depth(avgPrice + 0.05));
        return q;
    }

    @Test
    void keepsOnlyLiquidStocksInTheBand() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        TickerManager ticker = mock(TickerManager.class);
        when(kite.getInstruments("NSE")).thenReturn(List.of(
                eq(1, "ACME"), eq(2, "THIN"), eq(3, "CHEAP"), eq(4, "EDGE"), eq(5, "WIDE"), eq(6, "LOCKED")));
        Map<String, Quote> quotes = new HashMap<>();
        quotes.put("NSE:ACME", quote(500, 200_000, 505));   // about 10 crore traded
        quotes.put("NSE:THIN", quote(500, 19_500, 505));      // about 98 lakh traded
        quotes.put("NSE:CHEAP", quote(50, 10_000_000, 51));   // liquid but below the 200 price band
        quotes.put("NSE:EDGE", quote(1000, 10_000, 1000));   // exactly 1 crore traded
        Quote wide = quote(500, 200_000, 505);                  // liquid, but 504 bid / 506 ask is a 0.4% gap
        wide.depth.buy = List.of(depth(504));
        wide.depth.sell = List.of(depth(506));
        quotes.put("NSE:WIDE", wide);
        Quote locked = quote(500, 200_000, 505);                // at its circuit: nobody selling
        locked.depth.sell = List.of();
        quotes.put("NSE:LOCKED", locked);
        when(kite.getQuote(any(String[].class))).thenReturn(quotes);

        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setExcludeListingDay(false);   // the history check has its own test
        p.setMinTradedValue(10_000_000);   // the quotes below were laid out around a 1 crore bar
        long at955 = ZonedDateTime.of(2026, 12, 16, 9, 55, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
        MomentumEngine engine = new MomentumEngine(p, ticker, kite, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), () -> at955);
        try {
            engine.startOrdersOnlyForTest();
            engine.loadUniverse();
            assertEquals(Set.of("EDGE", "ACME"), engine.universeSymbolsForTest());
            verify(ticker).subscribeTokenFull(new ArrayList<>(List.of(1L, 4L)));
        } finally {
            engine.stopAll();
        }
    }

    @Test
    void spreadIsPercentOfMidpoint() {
        assertEquals(0.2, MomentumSymbol.spreadPct(499.5, 500.5), 1e-9);
        assertEquals(true, Double.isNaN(MomentumSymbol.spreadPct(0, 500)));
        assertEquals(true, Double.isNaN(MomentumSymbol.spreadPct(500, 0)));
    }

    @Test
    void barGrowsWhenStocksArePickedLate() {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setMinTradedValue(10_000_000);
        MomentumEngine engine = new MomentumEngine(p, null, null, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), () -> 0L);
        try {
            assertEquals(10_000_000, engine.scaledMinTradedValue(java.time.LocalTime.of(9, 55)), 1e-6);
            assertEquals(10_000_000, engine.scaledMinTradedValue(java.time.LocalTime.of(9, 20)), 1e-6);
            assertEquals(20_000_000, engine.scaledMinTradedValue(java.time.LocalTime.of(10, 35)), 1e-6); // 80 of 40 minutes
            assertEquals(90_000_000, engine.scaledMinTradedValue(java.time.LocalTime.of(15, 15)), 1e-6); // 360 of 40 minutes
        } finally {
            engine.stopAll();
        }
    }
}
