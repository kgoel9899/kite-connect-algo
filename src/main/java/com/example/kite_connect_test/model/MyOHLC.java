package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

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
}
