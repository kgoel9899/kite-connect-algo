package com.example.kite_connect_test.dto;

import lombok.*;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServerTradePnlDto {
    public String tradeId;
    public Double pnl;
}
