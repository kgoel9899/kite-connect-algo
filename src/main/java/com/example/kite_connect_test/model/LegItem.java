package com.example.kite_connect_test.model;

import lombok.Getter;
import lombok.Setter;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean;

@DynamoDbBean
@Getter
@Setter
public class LegItem {
    private String actualOrderId;
    private long insToken;
    private String symbol;
    private String exchange;
    private Double entryPrice;
    private Double exitPrice;
    private Integer qty;
    private String buysell;
    private Double stopLossRupees;
    private Double limitPrice;
}