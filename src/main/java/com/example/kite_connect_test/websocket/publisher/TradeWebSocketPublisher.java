package com.example.kite_connect_test.websocket.publisher;

import com.example.kite_connect_test.dto.ServerTradeDto;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

@Component
public class TradeWebSocketPublisher {

    private final SimpMessagingTemplate messagingTemplate;

    public TradeWebSocketPublisher(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    public void sendTradeUpdate(ServerTradeDto tradeDto) {
        messagingTemplate.convertAndSend("/topic/trades", tradeDto);
    }
}
