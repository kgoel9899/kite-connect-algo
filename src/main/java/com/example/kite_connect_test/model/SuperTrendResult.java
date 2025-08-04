package com.example.kite_connect_test.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@AllArgsConstructor
@NoArgsConstructor
@Data
public class SuperTrendResult {
    public double[] superTrend;
    public boolean[] isUpTrend;
}
