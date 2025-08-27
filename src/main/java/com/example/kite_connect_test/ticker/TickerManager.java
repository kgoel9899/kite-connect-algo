package com.example.kite_connect_test.ticker;

import com.example.kite_connect_test.model.MyOHLC;
import com.example.kite_connect_test.service.CandleService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.Quote;
import com.zerodhatech.models.Tick;
import com.zerodhatech.ticker.KiteTicker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Component
public class TickerManager {

    private KiteTicker ticker;
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Set<Long> quoteTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, MyOHLC> latestTicks = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Order> orderUpdates = new LinkedBlockingQueue<>();
    private final ExecutorService kiteOrderProcessor = Executors.newSingleThreadExecutor(); // Ensures 1-at-a-time
    private static final Logger logger = LoggerFactory.getLogger(TickerManager.class);
    AtomicBoolean isTickProcessing = new AtomicBoolean(false);
    private boolean initialized = false;

    @Autowired
    private CandleService candleService;

    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        ticker = new KiteTicker(kiteConnect.getAccessToken(), kiteConnect.getApiKey());

        ticker.setOnConnectedListener(() -> {
            logger.trace("Ticker connected");
            if (!initialized) {
                initialized = true;
                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                LocalTime startTime = LocalTime.of(9, 29);
                if (now.isBefore(startTime)) {
                    // Schedule to run at 9:30
                    long delayMillis = Duration.between(now, startTime).toMillis();
                    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
                    scheduler.schedule(() -> {
                        for (TickListener listener : listeners) {
                            listener.initNumericalStrategyData();
                        }
                        scheduler.shutdown();
                    }, delayMillis, TimeUnit.MILLISECONDS);
                } else {
                    for (TickListener listener : listeners) {
                        listener.initNumericalStrategyData();
                    }
                }
                for (TickListener listener : listeners) {
                    listener.initEmaCrossoverData();
                }
            }
        });

        ticker.setOnTickerArrivalListener(ticks -> {
            ArrayList<Long> toUpdateTokens = new ArrayList<>();
            for (Tick tick : ticks) {
                long token = tick.getInstrumentToken();
                MyOHLC ohlc = latestTicks.get(token);
                double ltp = tick.getLastTradedPrice();
                if(quoteTokens.contains(token)) {
                    ohlc.setOpen(tick.getOpenPrice());
                    ohlc.setHigh(tick.getHighPrice());
                    ohlc.setLow(tick.getLowPrice());
                    ohlc.setClose(tick.getClosePrice());
                    ohlc.setLtp(ltp);
                    toUpdateTokens.add(token);
                } else {
                    synchronized (ohlc) {
                        ohlc.updateHigh(ltp);
                        ohlc.updateLow(ltp);
                        ohlc.setLtp(ltp);
                    }
                }
                candleService.onTick(token, ltp);
            }
            if(!toUpdateTokens.isEmpty()) {
                logger.info("Modified {} number of tokens ticks from modeQuote to modeLTP", toUpdateTokens.size());
                toUpdateTokens.forEach(quoteTokens::remove);
                unsubscribeToken(toUpdateTokens);
                subscribeToken(toUpdateTokens);
            }
            // TODO use this if you see any throttling or dropped messages.
//            // Switch tokens from modeQuote → modeLTP in batches
//            for (int i = 0; i < toUpdateTokens.size(); i += BATCH_SIZE) {
//                List<Long> batch = toUpdateTokens.subList(i, Math.min(i + BATCH_SIZE, toUpdateTokens.size()));
//                quoteTokens.removeAll(batch);
//                unsubscribeToken(new ArrayList<>(batch));
//                subscribeToken(new ArrayList<>(batch)); // sets modeLTP
//                try {
//                    Thread.sleep(20); // optional small pause to avoid WebSocket overload
//                } catch (InterruptedException e) {
//                    Thread.currentThread().interrupt();
//                }
//            }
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

    public void updateTokenQuoteInfo(long token, Quote q) {
        MyOHLC ohlc = latestTicks.get(token);
        synchronized (ohlc) {
            ohlc.setOpen(q.ohlc.open);
            ohlc.updateHigh(q.ohlc.high);
            ohlc.updateLow(q.ohlc.low);
            ohlc.setClose(q.ohlc.close);
            if(ohlc.getLtp() < 0) ohlc.setLtp(q.lastPrice);
        }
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
            if(!latestTicks.containsKey(token)) {
                latestTicks.put(token, new MyOHLC());
            }
            ticker.subscribe(tok);
            ticker.setMode(tok, KiteTicker.modeLTP);
        }
    }

    public void subscribeToken(ArrayList<Long> tokens) {
        // Filter only tokens not yet subscribed
        ArrayList<Long> newTokens = tokens.stream()
                .filter(subscribedTokens::add) // add() returns false if already present
                .peek(token -> latestTicks.computeIfAbsent(token, t -> new MyOHLC()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (!newTokens.isEmpty()) {
            ticker.subscribe(newTokens);
            ticker.setMode(newTokens, KiteTicker.modeLTP);
        }
    }

    public void subscribeTokenQuote(ArrayList<Long> tokens) {
        // Filter only tokens not yet subscribed
        ArrayList<Long> newTokens = tokens.stream()
                .filter(subscribedTokens::add) // add() returns false if already present
                .peek(token -> latestTicks.computeIfAbsent(token, t -> new MyOHLC()))
                .collect(Collectors.toCollection(ArrayList::new));
        quoteTokens.addAll(tokens);
        if (!newTokens.isEmpty()) {
            ticker.subscribe(newTokens);
            ticker.setMode(newTokens, KiteTicker.modeQuote);
        }
    }

    public void unsubscribeToken(long token) {
        if (subscribedTokens.remove(token)) {
            ticker.unsubscribe(new ArrayList<>(List.of(token)));
        }
    }

    public void unsubscribeToken(ArrayList<Long> tokens) {
        tokens.forEach(subscribedTokens::remove);
        ticker.unsubscribe(tokens);
    }

    public void addListener(TickListener listener) {
        listeners.add(listener);
    }

    public double getLtp(long token) {
        return latestTicks.get(token).getLtp();
    }

    public double getHighPrice(long token) {
        return latestTicks.get(token).getHigh();
    }

    public double getLowPrice(long token) {
        return latestTicks.get(token).getLow();
    }

    public double getOpenPrice(long token) {
        return latestTicks.get(token).getOpen();
    }

    public double getClosePrice(long token) {
        return latestTicks.get(token).getClose();
    }
}
