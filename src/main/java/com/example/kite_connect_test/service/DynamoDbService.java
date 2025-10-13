package com.example.kite_connect_test.service;

import com.example.kite_connect_test.model.TradeItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbTable;
import software.amazon.awssdk.enhanced.dynamodb.Expression;
import software.amazon.awssdk.enhanced.dynamodb.Key;
import software.amazon.awssdk.enhanced.dynamodb.model.ScanEnhancedRequest;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class DynamoDbService {

    @Autowired
    private DynamoDbTable<TradeItem> tradeTable;

    private static final Logger logger = LoggerFactory.getLogger(DynamoDbService.class);

    public void saveTradeInDb(TradeItem tradeItem) {
        tradeTable.putItem(tradeItem);
    }

    public List<TradeItem> getAllTrades() {
        // Build filter expression: "attribute_not_exists(exitTimestamp)"
        Expression filterExpression = Expression.builder()
                .expression("attribute_not_exists(exitTimestamp)")
                .build();

        ScanEnhancedRequest request = ScanEnhancedRequest.builder()
                .filterExpression(filterExpression)
                .build();

        return tradeTable.scan(request)
                .items()
                .stream()
                .collect(Collectors.toList());
    }

    public TradeItem getTradeById(String tradeId) {
        Key key = Key.builder().partitionValue(tradeId).build();
        return tradeTable.getItem(r -> r.key(key));
    }

    public boolean deleteTrade(String tradeId) {
        try {
            Key key = Key.builder()
                    .partitionValue(tradeId)
                    .build();

            tradeTable.deleteItem(key);
            return true;
        } catch (Exception e) {
            logger.error("Unable to delete the trade {}", e.getStackTrace());
            return false;
        }
    }
}
