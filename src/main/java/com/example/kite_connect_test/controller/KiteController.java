package com.example.kite_connect_test.controller;

import com.example.kite_connect_test.dto.ClientTradeUpdateDto;
import com.example.kite_connect_test.momentum.MomentumOrderExecutor;
import com.example.kite_connect_test.websocket.publisher.AuthWebSocketPublisher;
import com.example.kite_connect_test.service.NiftyStrategyService;
import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.example.kite_connect_test.websocket.publisher.ButtonStatusWebSocketPublisher;
import com.zerodhatech.kiteconnect.KiteConnect;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/strategy")
public class KiteController {

    @Autowired
    private NiftyStrategyService strategyService;
    @Autowired
    private KiteConnect kiteConnect;
    @Autowired
    private AuthWebSocketPublisher authWebSocketPublisher;
    @Autowired
    private ButtonStatusWebSocketPublisher buttonStatusWebSocketPublisher;
    @Autowired
    private MomentumOrderExecutor momentumOrderExecutor;

    private boolean authenticated = false;

    /**
     * Turns real order placement on or off for the momentum strategy. It starts and stays
     * in paper mode until this is called with enabled=true; nothing else can flip it.
     */
    @PostMapping("/momentum-real-orders")
    public ResponseEntity<String> setMomentumRealOrders(@RequestParam boolean enabled) {
        boolean now = momentumOrderExecutor.setRealOrdersEnabled(enabled);
        buttonStatusWebSocketPublisher.notifyMomentumRealOrders(now);
        return ResponseEntity.ok(now
                ? "Momentum is now placing REAL orders."
                : "Momentum is back to paper mode; orders are only logged.");
    }

    @GetMapping("/momentum-real-orders")
    public ResponseEntity<Map<String, Object>> momentumRealOrders() {
        return ResponseEntity.ok(Map.of("enabled", momentumOrderExecutor.isRealOrdersEnabled()));
    }

    @GetMapping("/login")
    public void login(HttpServletResponse response) throws IOException {
        response.sendRedirect(kiteConnect.getLoginURL());
    }

    @GetMapping("/callback")
    public void callback(@RequestParam("request_token") String requestToken,
                         HttpServletResponse response) throws Exception {
        strategyService.setAccessToken(requestToken);
        authenticated = true;
        response.sendRedirect("/index.html");
    }

    @PostMapping("/stop-bnf-straddle")
    public ResponseEntity<String> stopBnfStraddle() {
        strategyService.dontExecuteBnfStraddle();
        return ResponseEntity.ok("Stopped Bnf Straddle successfully.");
    }

    @PostMapping("/paper-ema-sell")
    public ResponseEntity<String> paperEmaSell() {
        strategyService.emaSellTradeOnPaper();
        return ResponseEntity.ok("Will trade EMA sell on paper today.");
    }

    @PostMapping("/execute")
    public ResponseEntity<String> executeCustomStrategy(@RequestBody ClientTradeDto request) {
        if(strategyService.executeCustomStrategy(request)) {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body("Trade executed successfully.");
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Unable to execute the trade");
        }
    }

    @PostMapping("/exit-leg")
    public ResponseEntity<String> exitLeg(
            @RequestParam String tradeId,
            @RequestParam int legIndex) {
        if(strategyService.exitLeg(tradeId, legIndex)) {
            return ResponseEntity.ok("Exited leg " + legIndex + " of " + tradeId);
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Unable to exit the leg");
        }
    }

    @PostMapping("/exit-trade")
    public ResponseEntity<String> exitTrade(@RequestParam String tradeId) {
        if(strategyService.exitTrade(tradeId)) {
            return ResponseEntity.ok("Exited trade: " + tradeId);
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Unable to exit the trade");
        }
    }

    @DeleteMapping("/delete-trade/{tradeId}")
    public ResponseEntity<String> deleteTrade(@PathVariable String tradeId) {
        boolean deleted = strategyService.deleteTrade(tradeId);
        if (deleted) {
            return ResponseEntity.ok("Trade deleted successfully");
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Unable to delete the trade.");
        }
    }

    @PostMapping("/update-trade/{tradeId}")
    public ResponseEntity<?> updateTrade(
            @PathVariable String tradeId,
            @RequestBody ClientTradeUpdateDto payload
    ) {
        if(strategyService.updateTradeFields(tradeId, payload)) {
            return ResponseEntity.ok(Map.of("status", "updated"));
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Failed to update trade");
        }
    }

    @MessageMapping("/client-ready")
    public void clientReady() {
        authWebSocketPublisher.notifyAuthStatus(authenticated);
        buttonStatusWebSocketPublisher.notifyButtonStatus(strategyService.isBnfStraddleStopped(),
                strategyService.isEmaSellOnPaper(), momentumOrderExecutor.isRealOrdersEnabled());
    }

    @GetMapping("/trades")
    public List<ServerTradeDto> getAllTrades() {
         return strategyService.getAllTrades();
    }

    @PostMapping("/exit-all-trades")
    public ResponseEntity<String> exitAllTrades() {
        if (strategyService.exitAllTrades()) {
            return ResponseEntity.ok("All trades exited successfully.");
        } else {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Exited as many trades as possible, but failed to exit one or more trades.");
        }
    }

    @PostMapping("/set-token")
    public ResponseEntity<?> setToken(@RequestBody Map<String, String> body) {
        String token = body.get("requestToken");
        try {
            if(strategyService.setAccessToken(token)) {
                authenticated = true;
                return ResponseEntity.ok().build();
            } else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body("Invalid token or failed to initialize.");
            }
        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Server error");
        }
    }

    @PostMapping("/set-access-token")
    public ResponseEntity<?> setAccessToken(@RequestBody Map<String, String> body) {
        String token = body.get("accessToken");
        try {
            if(strategyService.setManualAccessToken(token)) {
                authenticated = true;
                return ResponseEntity.ok().build();
            } else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body("Invalid token or failed to initialize.");
            }
        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body("Server error");
        }
    }

    @GetMapping("/trade/{tradeId}")
    public ResponseEntity<ServerTradeDto> getTradePnl(@PathVariable String tradeId) {
        ServerTradeDto trade = strategyService.getUpdatedTrade(tradeId);
        if(trade == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok(trade);
    }

}