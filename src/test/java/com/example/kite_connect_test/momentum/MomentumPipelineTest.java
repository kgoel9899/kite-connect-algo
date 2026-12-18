package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.models.Tick;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pushes a burst of ticks for 1,000 stocks through the real ring buffer and checks none is lost. */
class MomentumPipelineTest {

    @TempDir
    Path tmp;

    @Test
    void everyTickOfAThousandStocksIsHandled() throws Exception {
        MomentumProperties p = new MomentumProperties();
        p.setVolumeMultiple(0);   // these tests feed no volume; MomentumCandleSignalTest covers the volume check
        p.setLogDir(tmp.toString());
        p.setShards(4);
        p.setRingBufferSize(1024);   // small on purpose, so the producer has to wait for the shards
        p.setEntryStart(java.time.LocalTime.of(23, 59)); // signals are not the point here
        MomentumEngine engine = new MomentumEngine(p, new TickerManager(), null, new MomentumEngineTest.FakeBroker(),
                new MomentumJournal(p), System::currentTimeMillis);
        for (int i = 0; i < 1000; i++) {
            engine.addToUniverse(new MomentumSymbol(1_000 + i, "S" + i, 0.05, 500, 400, 600, i % 4));
        }
        engine.start();
        try {
            int frames = 300;
            long startNs = System.nanoTime();
            for (int f = 0; f < frames; f++) {
                List<Tick> frame = new ArrayList<>(1000);
                for (int i = 0; i < 1000; i++) {
                    Tick t = new Tick();
                    t.setInstrumentToken(1_000 + i);
                    t.setLastTradedPrice(500 + (f % 7) * 0.05);
                    frame.add(t);
                }
                engine.publish(frame);
            }
            long expected = frames * 1000L;
            long deadline = System.currentTimeMillis() + 10_000;
            while (engine.ticksHandled() < expected && System.currentTimeMillis() < deadline) Thread.sleep(5);
            double ms = (System.nanoTime() - startNs) / 1e6;
            System.out.printf("Handled %,d ticks for 1,000 stocks in %.0f ms (%,.0f ticks/s)%n",
                    engine.ticksHandled(), ms, engine.ticksHandled() / (ms / 1000));
            assertEquals(expected, engine.ticksReceived());
            assertEquals(expected, engine.ticksHandled());
        } finally {
            engine.stopAll();
        }
    }
}
