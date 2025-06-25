package com.example.kite_connect_test.dto;

import lombok.*;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServerLegDto {
    public String symbol;
    public Double entryPrice;
    public Double exitPrice;
    public Integer qty;
    public String buysell;
    public Long insToken;
}
