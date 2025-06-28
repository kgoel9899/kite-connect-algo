package com.example.kite_connect_test.ticker;

import com.neovisionaries.ws.client.OpeningHandshakeException;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.Tick;
import com.zerodhatech.ticker.KiteTicker;
import com.zerodhatech.ticker.OnOrderUpdate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class TickerManager {

    private KiteTicker ticker;
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, Double> latestLtps = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();

    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        ticker = new KiteTicker(kiteConnect.getAccessToken(), kiteConnect.getApiKey());

        ticker.setOnConnectedListener(() -> {
            System.out.println("Ticker connected");
            if (!subscribedTokens.isEmpty()) {
                ticker.subscribe(new ArrayList<>(subscribedTokens));
            }
        });

        ticker.setOnTickerArrivalListener(ticks -> {
            for (Tick tick : ticks) {
                long token = tick.getInstrumentToken();
                double ltp = tick.getLastTradedPrice();
                latestLtps.put(token, ltp);
            }
            for (TickListener listener : listeners) {
                listener.onLtpUpdate();
            }
        });

        ticker.setOnOrderUpdateListener(order -> System.out.println("Order update received: " + order.orderId + " - Status: " + order.status));

        ticker.setTryReconnection(true);
        //maximum retries and should be greater than 0
        ticker.setMaximumRetries(10);
        //set maximum retry interval in seconds
        ticker.setMaximumRetryInterval(30);
        ticker.connect();
    }

    public void subscribeToken(long token) {
        if(ticker.isConnectionOpen())
        if (subscribedTokens.add(token)) {
            ArrayList<Long> tok = new ArrayList<>(List.of(token));
            ticker.subscribe(tok);
            ticker.setMode(tok, KiteTicker.modeLTP);
        }
    }

    public void unsubscribeToken(long token) {
        if (subscribedTokens.remove(token)) {
            ticker.unsubscribe(new ArrayList<>(List.of(token)));
        }
    }

    public void addListener(TickListener listener) {
        listeners.add(listener);
    }

    public void removeListener(TickListener listener) {
        listeners.remove(listener);
    }

    public Double getLastLtp(long token) {
        return latestLtps.get(token);
    }
}
