package com.example.kite_connect_test.dto;

import lombok.*;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServerLegDto {
    public String symbol;
    public double entryPrice;
    public Double exitPrice;
    public int qty;
    public String buysell;
    public boolean closed;
    public Long insToken;
}
