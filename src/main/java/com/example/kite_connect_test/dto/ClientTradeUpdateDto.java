package com.example.kite_connect_test.dto;

import lombok.*;

@Data
@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@ToString
public class ClientTradeUpdateDto {
    private Boolean straddle;
    private Boolean strangle;
    private Double takeProfitRupees;
    private Double stopLossRupees;
    private Double trailProfitRupees;
    private Double trailSlRupees;
}
