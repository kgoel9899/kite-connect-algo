package com.example.kite_connect_test.websocket.publisher;

import com.example.kite_connect_test.dto.ServerTradePnlDto;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

@Component
public class TradePnlWebSocketPublisher {
    private final SimpMessagingTemplate messagingTemplate;

    public TradePnlWebSocketPublisher(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    public void sendTradePnlUpdate(ServerTradePnlDto tradePnlDto) {
        messagingTemplate.convertAndSend("/topic/trade-pnl", tradePnlDto);
    }
}
