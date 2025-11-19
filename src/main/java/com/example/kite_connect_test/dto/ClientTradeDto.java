package com.example.kite_connect_test.dto;

import lombok.*;

import java.util.List;

@Data
@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
public class ClientTradeDto {
    private String index;
    private List<ClientLegDto> legs;
    private boolean real;
    private boolean intraday;
    private boolean straddle;
    private boolean strangle;
    private Double takeProfitRupees;
    private Double stopLossRupees; // Optional trade-level SL
    private Double trailProfitRupees;
    private Double trailSlRupees;
}
