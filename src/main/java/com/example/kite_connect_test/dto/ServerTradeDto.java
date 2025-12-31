package com.example.kite_connect_test.dto;

import lombok.*;

import java.util.List;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServerTradeDto {
    public String tradeId;
    public String entryTimestamp;
    public String exitTimestamp;
    public List<ServerLegDto> legs;
    public Double pnl;
    private Boolean real;
    private Boolean straddle;
    private Boolean strangle;
    private Double takeProfitRupees;
    private Double stopLossRupees;
    private Double trailProfitRupees;
    private Double trailSlRupees;
}
