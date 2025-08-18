package com.example.kite_connect_test.service;

import com.example.kite_connect_test.model.CandleOHLC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class CandleService {

    private final Map<Long, CandleOHLC> activeCandles = new ConcurrentHashMap<>();
    private final Map<Long, Deque<CandleOHLC>> last15sCandles = new ConcurrentHashMap<>();

    private static final long TF_MS = 15_000; // 15 seconds

    // Called on every tick
    public void onTick(long token, double price) {
        long now = System.currentTimeMillis();
        long alignedStart = (now / TF_MS) * TF_MS;

        CandleOHLC candle = activeCandles.computeIfAbsent(token,
                t -> new CandleOHLC(alignedStart, price));
        candle.update(price);
    }

    @Scheduled(cron = "0/15 15-59 9 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0/15 * 10-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void flushCandles() {
        long now = System.currentTimeMillis();
        long alignedStart = (now / TF_MS) * TF_MS;
        for (Map.Entry<Long, CandleOHLC> entry : activeCandles.entrySet()) {
            long token = entry.getKey();
            CandleOHLC candle = entry.getValue();
            storeCompletedCandle(token, candle);
            CandleOHLC newCandle = new CandleOHLC(alignedStart, candle.getClose());
            activeCandles.put(token, newCandle);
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
        if (deque == null || deque.isEmpty() || deque.size() < 2) { // at least 30 seconds candle has to be there
            return null;
        }
        int size = deque.size();
        int count = Math.min(seconds / 15, size);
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
