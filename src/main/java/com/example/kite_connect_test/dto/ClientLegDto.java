package com.example.kite_connect_test.dto;

import lombok.Data;

@Data
public class ClientLegDto {
    private String expiryType;
    private String type;      // CE or PE
    private String position;  // BUY or SELL
    private int spotPrice;
    private int quantity;
}
