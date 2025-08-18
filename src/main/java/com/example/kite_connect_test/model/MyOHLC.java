package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;

@AllArgsConstructor
@Data
public class MyOHLC {
    double open;
    double high;
    double low;
    double close;
    double ltp;
    public MyOHLC() {
        open = 0;
        high = 0;
        low = Integer.MAX_VALUE;
        close = 0;
        ltp = -1;
    }
    public void updateHigh(double p) {
        high = Math.max(high, p);
    }
    public void updateLow(double p) {
        low = Math.min(low, p);
    }
}
