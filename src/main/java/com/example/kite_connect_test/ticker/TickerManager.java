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
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Component
public class TickerManager {

    private KiteTicker ticker;
    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Set<Long> quoteTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, MyOHLC> latestTicks = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<List<Tick>>> rawTickConsumers = new CopyOnWriteArrayList<>();
    private final List<Runnable> connectedListeners = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Order> orderUpdates = new LinkedBlockingQueue<>();
    private final ExecutorService kiteOrderProcessor = Executors.newSingleThreadExecutor(); // Ensures 1-at-a-time
    private static final Logger logger = LoggerFactory.getLogger(TickerManager.class);
    private boolean initialized = false;
    private volatile boolean connected = false;
    private volatile long disconnectedAt = 0;
    private volatile long connectCount = 0;
    private volatile long lastTickFrameAt = 0;

    @Autowired
    private CandleService candleService;

    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        ticker = new KiteTicker(kiteConnect.getAccessToken(), kiteConnect.getApiKey());

        ticker.setOnConnectedListener(() -> {
            logger.trace("Ticker connected");
            connected = true;
            connectCount++;
            if (disconnectedAt > 0) {
                logger.warn("Ticker reconnected after {} ms without ticks ({} connects today, {} tokens subscribed); ticks in that gap were not received",
                        System.currentTimeMillis() - disconnectedAt, connectCount, subscribedTokens.size());
                disconnectedAt = 0;
            } else {
                logger.info("Ticker connected");
            }
            if (!initialized) {
                initialized = true;
//                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
//                LocalTime startTime = LocalTime.of(9, 15, 10);
//                if (now.isBefore(startTime)) {
//                    // Schedule to run at 9:15:10
//                    long delayMillis = Duration.between(now, startTime).toMillis();
//                    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
//                    scheduler.schedule(() -> {
//                        for (TickListener listener : listeners) {
//                            listener.placeBuyOrdersForSoldStockOptions();
//                        }
//                        scheduler.shutdown();
//                    }, delayMillis, TimeUnit.MILLISECONDS);
//                } else {
//                    for (TickListener listener : listeners) {
//                        listener.placeBuyOrdersForSoldStockOptions();
//                    }
//                }

//                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
//                LocalTime startTime = LocalTime.of(9, 29);
//                if (now.isBefore(startTime)) {
//                    // Schedule to run at 9:30
//                    long delayMillis = Duration.between(now, startTime).toMillis();
//                    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
//                    scheduler.schedule(() -> {
//                        for (TickListener listener : listeners) {
//                            listener.initNumericalStrategyData();
//                        }
//                        scheduler.shutdown();
//                    }, delayMillis, TimeUnit.MILLISECONDS);
//                } else {
//                    for (TickListener listener : listeners) {
//                        listener.initNumericalStrategyData();
//                    }
//                }
                for (TickListener listener : listeners) {
                    listener.initEmaCrossoverData();
                    listener.subscribeIndices();
                }
                for (Runnable r : connectedListeners) {
                    try {
                        r.run();
                    } catch (Exception e) {
                        logger.error("Connected listener failed", e);
                    }
                }
            }
        });

        ticker.setOnDisconnectedListener(() -> {
            connected = false;
            if (disconnectedAt == 0) disconnectedAt = System.currentTimeMillis();
            long lastTickAgo = lastTickFrameAt == 0 ? -1 : System.currentTimeMillis() - lastTickFrameAt;
            logger.warn("Ticker disconnected ({} tokens subscribed, last ticks {} ms ago); the SDK will try to reconnect",
                    subscribedTokens.size(), lastTickAgo);
        });

        ticker.setOnErrorListener(new com.zerodhatech.ticker.OnError() {
            @Override
            public void onError(Exception exception) {
                logger.error("Ticker error", exception);
            }

            @Override
            public void onError(KiteException kiteException) {
                logger.error("Ticker Kite error {}: {}", kiteException.code, kiteException.message);
            }

            @Override
            public void onError(String error) {
                logger.error("Ticker error: {}", error);
            }
        });

        ticker.setOnTickerArrivalListener(ticks -> {
            lastTickFrameAt = System.currentTimeMillis();
            // raw consumers (the momentum ring buffer) go first and only copy the ticks
            for (Consumer<List<Tick>> c : rawTickConsumers) {
                try {
                    c.accept(ticks);
                } catch (Exception e) {
                    logger.error("Raw tick consumer failed", e);
                }
            }
            ArrayList<Long> toUpdateTokens = new ArrayList<>();
            for (Tick tick : ticks) {
                long token = tick.getInstrumentToken();
                MyOHLC ohlc = latestTicks.get(token);
                if (ohlc == null) continue;
                double ltp = tick.getLastTradedPrice();
                if(quoteTokens.contains(token)) {
                    ohlc.setOpen(tick.getOpenPrice());
                    ohlc.setHigh(tick.getHighPrice());
                    ohlc.setLow(tick.getLowPrice());
                    ohlc.setClose(tick.getClosePrice());
                    ohlc.setLtp(ltp);
                    ohlc.setAvg(tick.getAverageTradePrice());
                    toUpdateTokens.add(token);
                } else {
                    synchronized (ohlc) {
                        ohlc.updateHigh(ltp);
                        ohlc.updateLow(ltp);
                        ohlc.setLtp(ltp);
                        ohlc.setAvg(tick.getAverageTradePrice());
                    }
                }
//                candleService.onTick(token, ltp, tick.getVolumeTradedToday(), tick.getTickTimestamp().getTime());
            }
            if(!toUpdateTokens.isEmpty()) {
                logger.info("Modified {} number of tokens ticks from modeQuote to modeLTP", toUpdateTokens.size());
                toUpdateTokens.forEach(quoteTokens::remove);
                unsubscribeToken(toUpdateTokens, false);
                subscribeToken(toUpdateTokens);
            }
            for (TickListener listener : listeners) {
                listener.onLtpUpdate();
            }
        });

        ticker.setOnOrderUpdateListener(order -> {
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

    /** Full mode carries the exchange timestamp and volume, which the momentum logs need to spot late ticks. */
    public void subscribeTokenFull(ArrayList<Long> tokens) {
        ArrayList<Long> newTokens = tokens.stream()
                .filter(subscribedTokens::add)
                .peek(token -> latestTicks.computeIfAbsent(token, t -> new MyOHLC()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (!newTokens.isEmpty()) {
            ticker.subscribe(newTokens);
            ticker.setMode(newTokens, KiteTicker.modeFull);
            logger.info("Subscribed {} tokens in full mode ({} subscribed in all)", newTokens.size(), subscribedTokens.size());
        }
    }

    public boolean isConnected() {
        return connected;
    }

    public void subscribeTokenQuote(ArrayList<Long> tokens, boolean shouldConvertToLTP) {
        // Filter only tokens not yet subscribed
        ArrayList<Long> newTokens = tokens.stream()
                .filter(subscribedTokens::add) // add() returns false if already present
                .peek(token -> latestTicks.computeIfAbsent(token, t -> new MyOHLC()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (!newTokens.isEmpty()) {
            if(shouldConvertToLTP) {
                quoteTokens.addAll(tokens);
            }
            ticker.subscribe(newTokens);
            ticker.setMode(newTokens, KiteTicker.modeQuote);
        }
    }

    public boolean isSubscribed(long token) {
        return subscribedTokens.contains(token);
    }

    public void unsubscribeToken(long token, boolean should_remove_old_tick) {
        unsubscribeToken(new ArrayList<>(List.of(token)), should_remove_old_tick);
    }

    public void unsubscribeToken(ArrayList<Long> tokens, boolean should_remove_old_tick) {
        tokens.forEach(token -> {
            if(subscribedTokens.remove(token) && should_remove_old_tick) {
                latestTicks.remove(token);
            }
        });
        ticker.unsubscribe(tokens);
    }

    public void addListener(TickListener listener) {
        listeners.add(listener);
    }

    /** Gets every tick frame first, on the WebSocket thread. Must return quickly. */
    public void addRawTickConsumer(Consumer<List<Tick>> consumer) {
        rawTickConsumers.add(consumer);
    }

    /** Runs once, the first time the ticker connects. */
    public void addConnectedListener(Runnable r) {
        connectedListeners.add(r);
    }

    public double getLtp(long token) {
        return latestTicks.get(token).getLtp();
    }

    public double getAvg(long token) {
        return latestTicks.get(token).getAvg();
    }

    public double getHighPrice(long token) {
        return latestTicks.get(token).getHigh();
    }

    public double getLowPrice(long token) {
        return latestTicks.get(token).getLow();
    }

    public double getClosePrice(long token) {
        return latestTicks.get(token).getClose();
    }
}
