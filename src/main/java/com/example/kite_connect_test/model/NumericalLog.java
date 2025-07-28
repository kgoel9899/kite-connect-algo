package com.example.kite_connect_test.model;

import com.zerodhatech.models.Instrument;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class NumericalLog {
    Boolean stockTaken;
    Instrument p2l;
    Instrument p2h;
    Instrument p3l;
    Instrument p3h;
}
