package com.example.kite_connect_test.dto;

import lombok.Data;

import java.util.List;

@Data
public class ClientTradeDto {
    private String index;
    private List<ClientLegDto> legs;
}
