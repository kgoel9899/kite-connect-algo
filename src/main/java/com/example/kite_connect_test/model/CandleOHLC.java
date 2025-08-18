package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
public class CandleOHLC {
    private final long startTime;  // candle start epoch ms
    private double open;
    private double high;
    private double low;
    private double close;

    public CandleOHLC(long startTime, double price) {
        this.startTime = startTime;
        this.open = price;
        this.high = price;
        this.low = price;
        this.close = price;
    }

    public void update(double price) {
        this.high = Math.max(this.high, price);
        this.low = Math.min(this.low, price);
        this.close = price;
    }
}
