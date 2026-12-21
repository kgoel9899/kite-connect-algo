package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The counters and files behind the momentum logs. */
class MomentumLoggingTest {

    private static final long TEN_AM = ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
            .toInstant().toEpochMilli();
    private static final MomentumSymbol ABC = new MomentumSymbol(101, "ABC", 0.05, 1000, 900, 1100, 0);

    @TempDir
    Path tmp;
    private MomentumEngine engine;
    private long clock = TEN_AM;

    private MomentumEngine engine() {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setTraceSymbols(Set.of("ABC"));
        p.setCandleSeconds(60);   // the ticks below were laid out for 1-minute candles
        engine = new MomentumEngine(p, null, null, new MomentumEngineTest.FakeBroker(), new MomentumJournal(p), () -> clock);
        engine.startOrdersOnlyForTest();
        engine.addToUniverse(ABC);
        return engine;
    }

    @AfterEach
    void stop() {
        if (engine != null) engine.stopAll();
    }

    @Test
    void candlesCloseOnTheNextPeriodAndCountVolume() {
        CandleBuilder b = new CandleBuilder(60_000);
        assertNull(b.onTick(TEN_AM + 1_000, 100, 5_000));
        assertNull(b.onTick(TEN_AM + 20_000, 103, 5_300));
        assertNull(b.onTick(TEN_AM + 40_000, 99, 5_600));
        assertNull(b.onTick(TEN_AM + 30_000, 101, 5_500));   // out of order: stays in this candle
        CandleBuilder.Candle c = b.onTick(TEN_AM + 61_000, 102, 5_900);
        assertNotNull(c);
        assertEquals(TEN_AM, c.startMillis());
        assertEquals(100, c.open());
        assertEquals(103, c.high());
        assertEquals(99, c.low());
        assertEquals(101, c.close());
        assertEquals(600, c.volume());
        assertEquals(4, c.ticks());
    }

    @Test
    void lateOutOfOrderAndJumpyTicksAreCounted() {
        engine();
        engine.onTickForTest(101, 1000, TEN_AM, TEN_AM - 100, 1_000);            // on time
        engine.onTickForTest(101, 1001, TEN_AM + 4_000, TEN_AM + 1_000, 1_100);  // 3 s late
        engine.onTickForTest(101, 1001, TEN_AM + 4_100, TEN_AM + 500, 1_200);    // older than the last one
        engine.onTickForTest(101, 1007, TEN_AM + 4_200, TEN_AM + 4_100, 1_300);  // +0.6% in one tick
        MomentumStats s = engine.stats();
        assertEquals(2, s.ticksLate.sum());   // the out-of-order tick is late too
        assertEquals(1, s.ticksOutOfOrder.sum());
        assertEquals(1, s.jumps.sum());
    }

    @Test
    void signalsNearMissesAndCandlesAreCountedAndCandlesWritten() throws Exception {
        engine();
        engine.onTickForTest(101, 1000, TEN_AM, TEN_AM, 1_000);
        engine.onTickForTest(101, 1006.5, TEN_AM + 2_000, TEN_AM + 2_000, 1_100);  // +0.65%: near miss
        engine.onTickForTest(101, 1009, TEN_AM + 61_000, TEN_AM + 61_000, 1_300);  // new candle; window restarted
        engine.onTickForTest(101, 1000, TEN_AM + 70_000, TEN_AM + 70_000, 1_400);
        engine.onTickForTest(101, 1009, TEN_AM + 75_000, TEN_AM + 75_000, 1_500);  // +0.9%: signal
        MomentumStats s = engine.stats();
        assertEquals(1, s.nearMisses.sum());
        assertEquals(1, s.signals.sum());
        assertEquals(1, s.candles.sum());

        engine.stopAll();   // flush the journal
        Path file = Files.list(tmp).filter(f -> f.getFileName().toString().startsWith("momentum-candles-"))
                .findFirst().orElseThrow();
        List<String> lines = Files.readAllLines(file);
        assertEquals("start,symbol,open,high,low,close,volume,ticks,bid,ask,bid_qty5,ask_qty5", lines.get(0));
        assertEquals("10:00,ABC,1000.00,1006.50,1000.00,1006.50,100,2,,,0,0", lines.get(1));   // no order book in these ticks
    }

    @Test
    void heartbeatAndStatusRunWithoutATicker() {
        engine();
        engine.onTickForTest(101, 1000, TEN_AM, TEN_AM, 1_000);
        engine.heartbeatForTest();
        assertEquals(false, engine.status().get("wsConnected"));
        assertEquals(0L, engine.status().get("ticksLate"));
    }
}
