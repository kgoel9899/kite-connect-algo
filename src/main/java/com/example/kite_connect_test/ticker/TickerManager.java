package com.example.kite_connect_test.ticker;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.Tick;
import com.zerodhatech.ticker.KiteTicker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

@Component
public class TickerManager {

    private KiteTicker ticker;
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, Double> latestLtps = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Order> orderUpdates = new LinkedBlockingQueue<>();
    private final ExecutorService kiteOrderProcessor = Executors.newSingleThreadExecutor(); // Ensures 1-at-a-time
    private static final Logger logger = LoggerFactory.getLogger(TickerManager.class);


    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        ticker = new KiteTicker(kiteConnect.getAccessToken(), kiteConnect.getApiKey());

        ticker.setOnConnectedListener(() -> {
            logger.trace("Ticker connected");
            for(TickListener listener : listeners) {
                listener.updateFnoStocksList();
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

        ticker.setOnOrderUpdateListener(order -> {
            logger.info("Order update received: {} - Status: {}", order.orderId, order.status);
            orderUpdates.offer(order);
            for(TickListener listener : listeners) {
                listener.onOrderUpdate(order);
            }
        });

        ticker.setTryReconnection(true);
        //maximum retries and should be greater than 0
        ticker.setMaximumRetries(10);
        //set maximum retry interval in seconds
        ticker.setMaximumRetryInterval(30);
        ticker.connect();
        startKiteOrderUpdateProcessor(); // Start order update processing after WebSocket connection
    }

    public void startKiteOrderUpdateProcessor() {
        kiteOrderProcessor.submit(() -> {
            while (true) {
                try {
                    Order order = orderUpdates.take(); // blocks until available
                    for (TickListener listener : listeners) {
                        listener.onOrderUpdate(order); // Notify all listeners safely
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    System.err.println("Order processor interrupted, exiting...");
                    break;
                }
            }
        });
    }

    public void subscribeToken(long token) {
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
