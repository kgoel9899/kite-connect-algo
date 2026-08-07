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

    public void notifyButtonStatus(boolean bnfStraddle, boolean emaSellPaper, boolean momentumRealOrders) {
        Map<String, Object> status = new HashMap<>();
        status.put("stopBnfStraddle", bnfStraddle);
        status.put("paperEmaSell", emaSellPaper);
        status.put("momentumRealOrders", momentumRealOrders);
        messagingTemplate.convertAndSend("/topic/btn-status", status);
    }

    /** Pushed on its own when the momentum switch is toggled, without touching the rest. */
    public void notifyMomentumRealOrders(boolean enabled) {
        Map<String, Object> status = new HashMap<>();
        status.put("momentumRealOrders", enabled);
        messagingTemplate.convertAndSend("/topic/btn-status", status);
    }
}
