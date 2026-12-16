package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.models.Instrument;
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

    private static Quote quote(double prevClose, double volume, double avgPrice) {
        Quote q = new Quote();
        q.ohlc = new OHLC();
        q.ohlc.close = prevClose;
        q.volumeTradedToday = volume;
        q.averagePrice = avgPrice;
        q.lowerCircuitLimit = prevClose * 0.8;
        q.upperCircuitLimit = prevClose * 1.2;
        return q;
    }

    @Test
    void keepsOnlyLiquidStocksInTheBand() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        TickerManager ticker = mock(TickerManager.class);
        when(kite.getInstruments("NSE")).thenReturn(List.of(
                eq(1, "LIQUID"), eq(2, "THIN"), eq(3, "CHEAP"), eq(4, "EDGE")));
        Map<String, Quote> quotes = new HashMap<>();
        quotes.put("NSE:LIQUID", quote(500, 200_000, 505));   // about 10 crore traded
        quotes.put("NSE:THIN", quote(500, 2_000, 505));       // about 10 lakh traded
        quotes.put("NSE:CHEAP", quote(50, 10_000_000, 51));   // liquid but below the 200 price band
        quotes.put("NSE:EDGE", quote(1000, 30_000, 1000));    // exactly 3 crore traded
        when(kite.getQuote(any(String[].class))).thenReturn(quotes);

        MomentumProperties p = new MomentumProperties();
        p.setLogDir(tmp.toString());
        long at955 = ZonedDateTime.of(2026, 12, 16, 9, 55, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
        MomentumEngine engine = new MomentumEngine(p, ticker, kite, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), () -> at955);
        try {
            engine.startOrdersOnlyForTest();
            engine.loadUniverse();
            assertEquals(Set.of("EDGE", "LIQUID"), engine.universeSymbolsForTest());
            verify(ticker).subscribeTokenFull(new ArrayList<>(List.of(1L, 4L)));
        } finally {
            engine.stopAll();
        }
    }
}
