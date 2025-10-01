package com.example.kite_connect_test.service;

import com.example.kite_connect_test.model.CandleOHLC;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class CandleService {

    private final Map<Long, Deque<CandleOHLC>> activeCandles = new ConcurrentHashMap<>();
    private final Map<Long, Deque<CandleOHLC>> last15sCandles = new ConcurrentHashMap<>();
    private static final Logger logger = LoggerFactory.getLogger(CandleService.class);

    private static final long TF_MS = 15_000; // 15 seconds

    // Called on every tick
    public void onTick(long token, double price) {
        ZonedDateTime nowTime = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
        LocalTime currentTime = nowTime.toLocalTime();
        LocalTime marketOpen = LocalTime.of(9, 15);
        LocalTime marketClose = LocalTime.of(15, 30);
        if (currentTime.isBefore(marketOpen) || currentTime.isAfter(marketClose)) {
            return; // Ignore ticks outside market hours
        }
        long now = System.currentTimeMillis();
        long alignedStart = (now / TF_MS) * TF_MS;
        Deque<CandleOHLC> deque = activeCandles.computeIfAbsent(token, t -> new ArrayDeque<>());
        synchronized (deque) {
            // Ensure at least current candle exists
            CandleOHLC current = deque.peekLast();
            if (current == null || current.getStartTime() != alignedStart) {
                current = new CandleOHLC(alignedStart, price);
                deque.addLast(current);
                if(deque.size() > 2) {
                    logger.error("Candle deque size for token {} more than 2 which is impossible.. DEBUGGGGGGG", token);
                }
            }
            current.update(price);
        }
    }

    @Scheduled(cron = "0/15 15-59 9 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0/15 * 10-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void flushCandles() {
        long now = System.currentTimeMillis();
        long alignedStart = (now / TF_MS) * TF_MS;
        for (Map.Entry<Long, Deque<CandleOHLC>> entry : activeCandles.entrySet()) {
            long token = entry.getKey();
            Deque<CandleOHLC> deque = entry.getValue();
            synchronized (deque) {
                CandleOHLC toFlush = deque.peekFirst();
                if (toFlush != null) {
                    // Only flush the older candle
                    storeCompletedCandle(token, toFlush);
                    deque.removeFirst();
                    if (deque.isEmpty()) {
                        CandleOHLC newCandle = new CandleOHLC(alignedStart, toFlush.getClose());
                        deque.addLast(newCandle);
                    }
                }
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
