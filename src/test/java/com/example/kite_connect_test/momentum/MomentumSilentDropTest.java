package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/** A stock that goes quiet for a minute is closed out and dropped for the day. */
class MomentumSilentDropTest {

    @TempDir
    Path tmp;

    @Test
    void silentStockIsClosedAndUnsubscribed() {
        long tenThirty = ZonedDateTime.of(2026, 12, 16, 10, 30, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
        AtomicLong now = new AtomicLong(tenThirty);
        TickerManager ticker = mock(TickerManager.class);
        when(ticker.isConnected()).thenReturn(true);
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setSignalOnCandleClose(false);
        MomentumEngine engine = new MomentumEngine(p, ticker, null, new MomentumEngineTest.FakeBroker(),
                new MomentumJournal(p), now::get);
        try {
            engine.startOrdersOnlyForTest();
            MomentumSymbol abc = new MomentumSymbol(101, "ABC", 0.05, 1000, 900, 1100, 0);
            MomentumSymbol xyz = new MomentumSymbol(102, "XYZ", 0.05, 500, 450, 550, 0);
            engine.addToUniverse(abc);
            engine.addToUniverse(xyz);
            engine.onTickForTest(abc.token(), 1000, now.get());
            now.addAndGet(5_000);
            engine.onTickForTest(abc.token(), 1009, now.get());   // +0.9% in 5 s -> paper buy
            assertEquals(1, engine.openCount());

            engine.dropSilent(List.of(abc.token()));

            assertEquals(0, engine.openCount());
            assertEquals("no ticks for 60s", engine.positions().get(0).exitReason);
            assertEquals(Set.of("XYZ"), engine.universeSymbolsForTest());
            verify(ticker).unsubscribeToken(new ArrayList<>(List.of(101L)), true);
        } finally {
            engine.stopAll();
        }
    }

    @Test
    void nothingIsDroppedWhileTheFeedIsDown() {
        TickerManager ticker = mock(TickerManager.class);
        when(ticker.isConnected()).thenReturn(false);
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setSignalOnCandleClose(false);
        MomentumEngine engine = new MomentumEngine(p, ticker, null, new MomentumEngineTest.FakeBroker(),
                new MomentumJournal(p), () -> 0L);
        try {
            engine.startOrdersOnlyForTest();
            engine.addToUniverse(new MomentumSymbol(101, "ABC", 0.05, 1000, 900, 1100, 0));
            engine.dropSilent(List.of(101L));
            assertEquals(Set.of("ABC"), engine.universeSymbolsForTest());
            verify(ticker, never()).unsubscribeToken(any(ArrayList.class), anyBoolean());
        } finally {
            engine.stopAll();
        }
    }
}
