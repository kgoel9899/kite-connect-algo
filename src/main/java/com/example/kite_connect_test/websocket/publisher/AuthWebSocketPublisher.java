package com.example.kite_connect_test.websocket.publisher;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
public class AuthWebSocketPublisher {
    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    public void notifyAuthStatus(boolean authenticated) {
        Map<String, Object> status = new HashMap<>();
        status.put("authenticated", authenticated);
        messagingTemplate.convertAndSend("/topic/auth-status", status);
    }

}
