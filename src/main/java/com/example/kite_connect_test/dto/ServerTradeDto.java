package com.example.kite_connect_test.dto;

import lombok.*;

import java.util.List;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServerTradeDto {
    public Long tradeId;
    public String entryTimestamp;
    public String exitTimestamp;
    public List<ServerLegDto> legs;
    public Boolean closed;
    public Double pnl;
}
