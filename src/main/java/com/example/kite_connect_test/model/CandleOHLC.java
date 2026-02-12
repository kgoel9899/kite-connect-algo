package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

@Data
@AllArgsConstructor
public class CandleOHLC {
    private final long startTime;  // candle start epoch ms
    private final double open;
    private double high;
    private double low;
    private double close;
    private long volume;

    public CandleOHLC(long startTime, double price) {
        this.startTime = startTime;
        this.open = price;
        this.high = price;
        this.low = price;
        this.close = price;
        this.volume = 0;
    }

    public void update(double price) {
        this.high = Math.max(this.high, price);
        this.low = Math.min(this.low, price);
        this.close = price;
    }

    public void addVolume(long delta) {
        volume += delta;
    }

    public String getFormattedTime() {
        LocalDateTime dateTime = Instant.ofEpochMilli(startTime)
                .atZone(ZoneId.of("Asia/Kolkata"))
                .toLocalDateTime();
        return dateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    @Override
    public String toString() {
        return "CandleOHLC{" +
                "time=" + getFormattedTime() +
                ", open=" + open +
                ", high=" + high +
                ", low=" + low +
                ", close=" + close +
                ", volume=" + volume +
                '}';
    }
}
