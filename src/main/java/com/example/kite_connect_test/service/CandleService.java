package com.example.kite_connect_test.service;

import com.example.kite_connect_test.model.CandleOHLC;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class CandleService {
    // one active candle per token
    private final ConcurrentHashMap<Long, CandleOHLC> activeCandles = new ConcurrentHashMap<>();
    // last finalized candles (rolling window)
    private final ConcurrentHashMap<Long, Deque<CandleOHLC>> last15sCandles = new ConcurrentHashMap<>();
    // track last bucket per token
    private final ConcurrentHashMap<Long, Long> lastBucket = new ConcurrentHashMap<>();
    // Track last seen total volume per token
    private final ConcurrentHashMap<Long, Long> lastSeenVolume = new ConcurrentHashMap<>();
    private static final Logger logger = LoggerFactory.getLogger(CandleService.class);

    private static final long TF_MS = 15_000; // 15 seconds
    private static final long LATE_TICK_GRACE_MS = 3_000; // 3 seconds

    // Called on every tick
    public void onTick(long token, double price, long totalVolume, long tickTime) {
        long bucketStart = (tickTime / TF_MS) * TF_MS;
        CandleOHLC current = activeCandles.get(token);
        Long prevBucket = lastBucket.get(token);

        // bucket changed → finalize previous candle
        if (current == null || prevBucket == null || prevBucket != bucketStart) {
            if (current != null) {
                storeCompletedCandle(token, current);
            }
            CandleOHLC newCandle = new CandleOHLC(bucketStart, price);
            activeCandles.put(token, newCandle);
            lastBucket.put(token, bucketStart);
            current = newCandle;
        }
        current.update(price);
        Long prevVol = lastSeenVolume.put(token, totalVolume);
        if (prevVol != null) {
            current.addVolume(totalVolume - prevVol);
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void flushCandles() {
        long now = System.currentTimeMillis();
        long safeCloseTime = now - LATE_TICK_GRACE_MS;
        for (Map.Entry<Long, CandleOHLC> e : activeCandles.entrySet()) {
            long token = e.getKey();
            CandleOHLC candle = e.getValue();
            if (candle.getStartTime() + TF_MS <= safeCloseTime) {
                storeCompletedCandle(token, candle);
                activeCandles.remove(token);
                lastBucket.remove(token);
            }
        }
    }

    private void storeCompletedCandle(long token, CandleOHLC candle) {
        last15sCandles
                .computeIfAbsent(token, k -> new ArrayDeque<>())
                .addLast(candle);
        if (last15sCandles.get(token).size() > 20) { // keep last 5 min (20 candles)
            last15sCandles.get(token).removeFirst();
        }
    }

    public CandleOHLC getLastNSeconds(long token, int seconds) {
        Deque<CandleOHLC> deque = last15sCandles.get(token);
        int count = seconds / 15;
        if (deque == null || deque.size() < count) {
            return null;
        }
        List<CandleOHLC> candles = new ArrayList<>(count);
        Iterator<CandleOHLC> it = deque.descendingIterator();
        while (it.hasNext() && candles.size() < count) {
            candles.add(it.next());
        }
        Collections.reverse(candles);
        double open = candles.get(0).getOpen();
        double close = candles.get(candles.size() - 1).getClose();
        double high = candles.stream().mapToDouble(CandleOHLC::getHigh).max().orElse(open);
        double low = candles.stream().mapToDouble(CandleOHLC::getLow).min().orElse(open);
        long startTime = candles.get(0).getStartTime();

        CandleOHLC aggregated = new CandleOHLC(startTime, open);
        aggregated.setHigh(high);
        aggregated.setLow(low);
        aggregated.setClose(close);

        return aggregated;
    }
}
