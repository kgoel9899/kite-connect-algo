package com.example.kite_connect_test.websocket.publisher;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
public class ButtonStatusWebSocketPublisher {
    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    public void notifyButtonStatus(boolean bnfStraddle, boolean emaSellPaper) {
        Map<String, Object> status = new HashMap<>();
        status.put("stopBnfStraddle", bnfStraddle);
        status.put("paperEmaSell", emaSellPaper);
        messagingTemplate.convertAndSend("/topic/btn-status", status);
    }
}
