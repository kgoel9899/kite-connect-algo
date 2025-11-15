package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.ToString;

@AllArgsConstructor
@Data
@ToString
public class MyOHLC {
    double open;
    double high;
    double low;
    double close;
    double ltp;
    double avg;
    public MyOHLC() {
        open = -1;
        high = -1;
        low = Integer.MAX_VALUE;
        close = -1;
        ltp = -1;
        avg = 1e9;
    }
    public void updateHigh(double p) {
        high = Math.max(high, p);
    }
    public void updateLow(double p) {
        low = Math.min(low, p);
    }
}
