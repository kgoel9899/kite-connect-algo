package com.example.kite_connect_test.dto;

import lombok.Data;

import java.util.List;

@Data
public class CustomTradeRequest {
    private String index;
    private List<LegDto> legs;
}
