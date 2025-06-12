package com.example.kite_connect_test;

import com.example.kite_connect_test.dto.CustomTradeRequest;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;

@RestController
@RequestMapping("/api/strategy")
public class KiteController {

    @Autowired
    private NiftyStrategyService strategyService;
    @Autowired
    private KiteConnect kiteConnect;

    @GetMapping("/login")
    public void login(HttpServletResponse response) throws IOException {
        response.sendRedirect(kiteConnect.getLoginURL());
    }

    @GetMapping("/callback")
    public void callback(@RequestParam("request_token") String requestToken,
                         HttpServletResponse response) throws Exception, KiteException {
        strategyService.setAccessToken(requestToken);
//        return "redirect:/index.html";
        response.sendRedirect("/index.html");
//        strategyService.executeStrategy();
//        strategyService.minutePnLLogger();
    }

    @PostMapping("/execute")
    public ResponseEntity<String> executeCustomStrategy(@RequestBody CustomTradeRequest request) {
        strategyService.executeCustomStrategy(request);
        return ResponseEntity.ok("Trade executed successfully.");
    }

    @PostMapping("/exit-leg")
    public ResponseEntity<String> exitLeg(
            @RequestParam String tradeId,
            @RequestParam int legIndex) throws Exception, KiteException {
        strategyService.exitLeg(tradeId, legIndex);
        return ResponseEntity.ok("Exited leg " + legIndex + " of " + tradeId);
    }

    @GetMapping("/trade-log")
    public Resource getTradeLog() {
        return new FileSystemResource(NiftyStrategyService.TRADE_LOG);
    }

    @GetMapping("/pnl-log")
    public Resource getPnlLog() {
        return new FileSystemResource(NiftyStrategyService.PNL_LOG);
    }
}