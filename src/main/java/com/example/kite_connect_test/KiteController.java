package com.example.kite_connect_test;

import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/strategy")
public class KiteController {

    @Autowired
    private NiftyStrategyService strategyService;
    @Autowired
    private KiteConnect kiteConnect;
    @Autowired
    private AuthWebSocketPublisher authWebSocketPublisher;

    private boolean authenticated = false;

    @GetMapping("/login")
    public void login(HttpServletResponse response) throws IOException {
        response.sendRedirect(kiteConnect.getLoginURL());
    }

    @GetMapping("/callback")
    public void callback(@RequestParam("request_token") String requestToken,
                         HttpServletResponse response) throws Exception, KiteException {
        strategyService.setAccessToken(requestToken);
        authenticated = true;
        response.sendRedirect("/index.html");
    }

    @PostMapping("/execute")
    public ResponseEntity<String> executeCustomStrategy(@RequestBody ClientTradeDto request) {
        strategyService.executeCustomStrategy(request);
        return ResponseEntity.ok("Trade executed successfully.");
    }

    @PostMapping("/exit-leg")
    public ResponseEntity<String> exitLeg(
            @RequestParam long tradeId,
            @RequestParam int legIndex) throws Exception, KiteException {
        strategyService.exitLeg(tradeId, legIndex);
        return ResponseEntity.ok("Exited leg " + legIndex + " of " + tradeId);
    }

    @GetMapping("/trade-log")
    public Resource getTradeLog() {
        return new FileSystemResource(NiftyStrategyService.TRADE_LOG);
    }

    @MessageMapping("/client-ready")
    public void clientReady() {
        authWebSocketPublisher.notifyAuthStatus(authenticated);
    }

    @GetMapping("/trades")
    public List<ServerTradeDto> getAllTrades() {
        return strategyService.getAllTrades();
    }

    @GetMapping("/pnl-log")
    public Resource getPnlLog() {
        return new FileSystemResource(NiftyStrategyService.PNL_LOG);
    }
}