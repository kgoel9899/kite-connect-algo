package com.example.kite_connect_test.model;

import lombok.Getter;
import lombok.Setter;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbAttribute;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbBean;
import software.amazon.awssdk.enhanced.dynamodb.mapper.annotations.DynamoDbPartitionKey;

import java.util.ArrayList;
import java.util.List;

@DynamoDbBean
@Getter
@Setter
public class TradeItem {
    private String tradeId;
    private String entryTimestamp;
    private String exitTimestamp;
    private Double pnl = 0.0;
    private Boolean real;
    private Boolean intraday;
    private Boolean straddle;
    private Boolean strangle;
    private Double initialSLRupees;
    private Double takeProfitRupees;
    private Double stopLossRupees;
    private Double trailProfitRupees;
    private Double trailSlRupees;
    private Double maxLoss = (double) Integer.MAX_VALUE;
    private Double maxProfit = (double) Integer.MIN_VALUE;

    private List<LegItem> legs = new ArrayList<>();

    @DynamoDbPartitionKey
    @DynamoDbAttribute("tradeId")
    public String getTradeId() {
        return tradeId;
    }
}
