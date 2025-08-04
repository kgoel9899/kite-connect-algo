package com.example.kite_connect_test.ticker;

import com.example.kite_connect_test.model.MyOHLC;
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
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class TickerManager {

    private KiteTicker ticker;
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, MyOHLC> latestTicks = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Order> orderUpdates = new LinkedBlockingQueue<>();
    private final ExecutorService kiteOrderProcessor = Executors.newSingleThreadExecutor(); // Ensures 1-at-a-time
    private static final Logger logger = LoggerFactory.getLogger(TickerManager.class);
    AtomicBoolean isTickProcessing = new AtomicBoolean(false);
    private boolean initialized = false;

    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        ticker = new KiteTicker(kiteConnect.getAccessToken(), kiteConnect.getApiKey());

        ticker.setOnConnectedListener(() -> {
            logger.trace("Ticker connected");
            if(!initialized) {
                initialized = true;
                for(TickListener listener : listeners) {
                    listener.initEmaCrossoverData();
                }
            }
        });

        ticker.setOnTickerArrivalListener(ticks -> {
            for (Tick tick : ticks) {
                long token = tick.getInstrumentToken();
                latestTicks.put(token, new MyOHLC(tick.getOpenPrice(), tick.getHighPrice(), tick.getLowPrice(), tick.getClosePrice(), tick.getLastTradedPrice()));
            }
            if (!isTickProcessing.compareAndSet(false, true)) {
                // Already running, skip this invocation
                return;
            }
            try {
                for (TickListener listener : listeners) {
                    listener.onLtpUpdate();
                }
            } catch (Exception e) {
                logger.error("Some exception occurred {}", e.getStackTrace());
            } finally {
                isTickProcessing.set(false); // Allow next execution
            }
        });

        ticker.setOnOrderUpdateListener(order -> {
            logger.info("Order update received: {} - Status: {}", order.orderId, order.status);
            orderUpdates.offer(order);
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

    public void subscribeTokenQuote(long token) {
        if (subscribedTokens.add(token)) {
            ArrayList<Long> tok = new ArrayList<>(List.of(token));
            ticker.subscribe(tok);
            ticker.setMode(tok, KiteTicker.modeQuote);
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

    public Double getLtp(long token) {
        if(!latestTicks.containsKey(token)) return null;
        return latestTicks.get(token).getLtp();
    }

    public Double getHighPrice(long token) {
        if(!latestTicks.containsKey(token)) return null;
        return latestTicks.get(token).getHigh();
    }

    public Double getLowPrice(long token) {
        if(!latestTicks.containsKey(token)) return null;
        return latestTicks.get(token).getLow();
    }

    public Double getOpenPrice(long token) {
        if(!latestTicks.containsKey(token)) return null;
        return latestTicks.get(token).getOpen();
    }

    public Double getClosePrice(long token) {
        if(!latestTicks.containsKey(token)) return null;
        return latestTicks.get(token).getClose();
    }
}
