package com.example.kite_connect_test.websocket.publisher;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class LiveIndexQuoteWebSocketPublisher {
    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    public void publishIndexPrice(Map<String, Double> indexPrice) {
        messagingTemplate.convertAndSend("/topic/live-index-quotes", indexPrice);
    }
}
