package com.example.kite_connect_test.ticker;

import com.example.kite_connect_test.model.MyOHLC;
import com.example.kite_connect_test.momentum.MomentumAggregator;
import com.example.kite_connect_test.service.CandleService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.Quote;
import com.zerodhatech.models.Tick;
import com.zerodhatech.ticker.KiteTicker;
import com.zerodhatech.ticker.OnTicks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Owns the Kite websocket connection pool.
 *
 * Two rules govern everything in here, because breaking either of them is how you
 * lose ticks:
 *
 *  1. The websocket reader thread does the minimum possible work. Kite closes the
 *     connection on a slow consumer, so the tick callback only updates a couple of
 *     in-memory fields and hands off to queues. Anything that blocks, does I/O, or
 *     waits on strategy code runs on another thread.
 *  2. No connection carries more instruments than it should. Kite allows 3000 per
 *     connection and 3 connections per API key; tokens are spread across the pool
 *     so a burst on one socket does not stall the others.
 */
@Component
public class TickerManager {

    private static final Logger logger = LoggerFactory.getLogger(TickerManager.class);

    /** Kite's hard limit is 3000 per connection; the default leaves headroom. */
    @Value("${ticker.max-tokens-per-connection:1500}")
    private int maxTokensPerConnection;

    /** Kite allows at most 3 websocket connections per API key. */
    @Value("${ticker.max-connections:3}")
    private int maxConnections;

    private final List<Conn> connections = new CopyOnWriteArrayList<>();
    private final Map<Long, Conn> tokenToConn = new ConcurrentHashMap<>();

    private final Set<Long> subscribedTokens = ConcurrentHashMap.newKeySet();
    private final Set<Long> quoteTokens = ConcurrentHashMap.newKeySet();
    private final Set<Long> fullModeTokens = ConcurrentHashMap.newKeySet();
    private final Map<Long, MyOHLC> latestTicks = new ConcurrentHashMap<>();
    private final List<TickListener> listeners = new CopyOnWriteArrayList<>();

    private final BlockingQueue<Order> orderUpdates = new LinkedBlockingQueue<>();
    private final ExecutorService kiteOrderProcessor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kite-order-updates");
        t.setDaemon(true);
        return t;
    });

    /**
     * Runs the TickListener.onLtpUpdate() fan-out off the reader thread. Single
     * thread plus a dirty flag, so a burst of tick batches collapses into one pass
     * instead of queueing up thousands of redundant runs.
     */
    private final ExecutorService ltpDispatcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ltp-dispatcher");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean ltpDirty = new AtomicBoolean(false);

    /** Subscribe/unsubscribe/mode changes triggered from inside the tick callback. */
    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ticker-control");
        t.setDaemon(true);
        return t;
    });

    private String accessToken;
    private String apiKey;
    private boolean initialized = false;

    @Autowired
    private CandleService candleService;

    @Autowired
    private MomentumAggregator momentumAggregator;

    /** One websocket connection and the tokens assigned to it. */
    private final class Conn {
        final int index;
        final KiteTicker ticker;
        final Set<Long> tokens = ConcurrentHashMap.newKeySet();
        volatile boolean connected = false;
        /** Subscriptions requested before the socket came up, applied on connect. */
        final Map<String, Set<Long>> pendingByMode = new ConcurrentHashMap<>();

        Conn(int index, KiteTicker ticker) {
            this.index = index;
            this.ticker = ticker;
        }
    }

    public void init(KiteConnect kiteConnect) throws Exception, KiteException {
        this.accessToken = kiteConnect.getAccessToken();
        this.apiKey = kiteConnect.getApiKey();
        if (connections.isEmpty()) {
            createConnection();
        }
        startKiteOrderUpdateProcessor();
    }

    private synchronized Conn createConnection() {
        if (connections.size() >= maxConnections) {
            return connections.get(connections.size() - 1);
        }
        int index = connections.size();
        KiteTicker ticker = new KiteTicker(accessToken, apiKey);
        Conn conn = new Conn(index, ticker);

        ticker.setOnConnectedListener(() -> {
            conn.connected = true;
            logger.info("Ticker connection {} connected", index);
            flushPending(conn);
            if (index == 0 && !initialized) {
                initialized = true;
                for (TickListener listener : listeners) {
                    listener.initEmaCrossoverData();
                    listener.subscribeIndices();
                }
            }
        });

        ticker.setOnDisconnectedListener(() -> {
            conn.connected = false;
            logger.warn("Ticker connection {} disconnected; library will retry", index);
        });

        ticker.setOnErrorListener(new com.zerodhatech.ticker.OnError() {
            @Override
            public void onError(Exception exception) {
                logger.error("Ticker connection {} error", index, exception);
            }

            @Override
            public void onError(KiteException kiteException) {
                logger.error("Ticker connection {} kite error", index, kiteException);
            }

            @Override
            public void onError(String error) {
                logger.error("Ticker connection {} error: {}", index, error);
            }
        });

        ticker.setOnTickerArrivalListener(tickHandler());
        ticker.setOnOrderUpdateListener(orderUpdates::offer);
        ticker.setTryReconnection(true);
        try {
            ticker.setMaximumRetries(10);
            ticker.setMaximumRetryInterval(30);
        } catch (KiteException e) {
            logger.error("Could not configure reconnection on connection {}", index, e);
        }
        ticker.connect();

        connections.add(conn);
        return conn;
    }

    /**
     * The hot path. Everything here is O(1) per tick with no I/O and no user code.
     */
    private OnTicks tickHandler() {
        return ticks -> {
            List<Long> toConvertToLtp = null;
            for (Tick tick : ticks) {
                long token = tick.getInstrumentToken();
                MyOHLC ohlc = latestTicks.get(token);
                double ltp = tick.getLastTradedPrice();

                if (ohlc != null) {
                    if (quoteTokens.contains(token)) {
                        ohlc.setOpen(tick.getOpenPrice());
                        ohlc.setHigh(tick.getHighPrice());
                        ohlc.setLow(tick.getLowPrice());
                        ohlc.setClose(tick.getClosePrice());
                        ohlc.setLtp(ltp);
                        ohlc.setAvg(tick.getAverageTradePrice());
                        if (toConvertToLtp == null) toConvertToLtp = new ArrayList<>();
                        toConvertToLtp.add(token);
                    } else {
                        synchronized (ohlc) {
                            ohlc.updateHigh(ltp);
                            ohlc.updateLow(ltp);
                            ohlc.setLtp(ltp);
                            ohlc.setAvg(tick.getAverageTradePrice());
                        }
                    }
                }

                if (fullModeTokens.contains(token)) {
                    // Full mode is the only mode that carries an exchange timestamp, and
                    // volumeTradedToday is the day's running total, not a per-tick delta.
                    Date ts = tick.getTickTimestamp();
                    momentumAggregator.ingest(token, ltp, tick.getVolumeTradedToday(),
                            ts == null ? null : ts.getTime());
                }
            }

            if (toConvertToLtp != null) {
                final List<Long> convert = toConvertToLtp;
                // Mode switching sends websocket frames and mutates subscription state;
                // do it off the reader thread.
                controlExecutor.submit(() -> runQuietly(() -> {
                    logger.info("Modified {} tokens from modeQuote to modeLTP", convert.size());
                    convert.forEach(quoteTokens::remove);
                    ArrayList<Long> list = new ArrayList<>(convert);
                    unsubscribeToken(list, false);
                    subscribeToken(list);
                }));
            }

            // Coalesced hand-off: mark dirty, and only schedule a pass if one is not
            // already pending. The old code ran the listeners inline and could block
            // the reader thread for up to 15 seconds.
            if (!listeners.isEmpty() && ltpDirty.compareAndSet(false, true)) {
                ltpDispatcher.submit(this::runLtpListeners);
            }
        };
    }

    private void runLtpListeners() {
        // Clear before running so ticks arriving during the pass schedule another one.
        ltpDirty.set(false);
        for (TickListener listener : listeners) {
            try {
                listener.onLtpUpdate();
            } catch (Exception e) {
                logger.error("onLtpUpdate listener failed", e);
            }
        }
    }

    private void runQuietly(Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            logger.error("ticker control task failed", e);
        }
    }

    /** True once at least one websocket connection is up and able to carry subscriptions. */
    public boolean isConnected() {
        for (Conn conn : connections) {
            if (conn.connected) return true;
        }
        return false;
    }

    public void updateTokenQuoteInfo(long token, Quote q) {
        MyOHLC ohlc = latestTicks.get(token);
        if (ohlc == null) return;
        synchronized (ohlc) {
            ohlc.setOpen(q.ohlc.open);
            ohlc.updateHigh(q.ohlc.high);
            ohlc.updateLow(q.ohlc.low);
            ohlc.setClose(q.ohlc.close);
            if (ohlc.getLtp() < 0) ohlc.setLtp(q.lastPrice);
        }
    }

    public void startKiteOrderUpdateProcessor() {
        kiteOrderProcessor.submit(() -> {
            while (true) {
                try {
                    Order order = orderUpdates.take();
                    for (TickListener listener : listeners) {
                        try {
                            listener.onOrderUpdate(order);
                        } catch (Exception e) {
                            logger.error("onOrderUpdate listener failed", e);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
    }

    public void subscribeToken(ArrayList<Long> tokens) {
        subscribeInternal(tokens, KiteTicker.modeLTP);
    }

    public void subscribeTokenQuote(ArrayList<Long> tokens, boolean shouldConvertToLTP) {
        ArrayList<Long> fresh = newTokens(tokens);
        if (fresh.isEmpty()) return;
        if (shouldConvertToLTP) {
            quoteTokens.addAll(tokens);
        }
        applySubscription(fresh, KiteTicker.modeQuote);
    }

    /**
     * Full mode: the only mode that includes the exchange timestamp, so it is what the
     * momentum candle logic needs. Costs 184 bytes per tick against 44 for quote and
     * 8 for LTP.
     */
    public void subscribeTokenFull(ArrayList<Long> tokens) {
        ArrayList<Long> fresh = newTokens(tokens);
        if (fresh.isEmpty()) return;
        fullModeTokens.addAll(fresh);
        applySubscription(fresh, KiteTicker.modeFull);
    }

    private void subscribeInternal(ArrayList<Long> tokens, String mode) {
        ArrayList<Long> fresh = newTokens(tokens);
        if (fresh.isEmpty()) return;
        applySubscription(fresh, mode);
    }

    private ArrayList<Long> newTokens(List<Long> tokens) {
        return tokens.stream()
                .filter(subscribedTokens::add)
                .peek(token -> latestTicks.computeIfAbsent(token, t -> new MyOHLC()))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /** Spread the tokens across the connection pool, then subscribe per connection. */
    private void applySubscription(List<Long> tokens, String mode) {
        Map<Conn, ArrayList<Long>> byConn = new LinkedHashMap<>();
        for (Long token : tokens) {
            Conn conn = assignConnection(token);
            byConn.computeIfAbsent(conn, c -> new ArrayList<>()).add(token);
        }
        for (Map.Entry<Conn, ArrayList<Long>> e : byConn.entrySet()) {
            Conn conn = e.getKey();
            ArrayList<Long> list = e.getValue();
            if (conn.connected) {
                try {
                    conn.ticker.subscribe(list);
                    conn.ticker.setMode(list, mode);
                    logger.info("Subscribed {} tokens in {} mode on connection {} (total {})",
                            list.size(), mode, conn.index, conn.tokens.size());
                } catch (Exception ex) {
                    logger.error("Subscribe failed on connection {}, will retry on reconnect", conn.index, ex);
                    conn.pendingByMode.computeIfAbsent(mode, m -> ConcurrentHashMap.newKeySet()).addAll(list);
                }
            } else {
                conn.pendingByMode.computeIfAbsent(mode, m -> ConcurrentHashMap.newKeySet()).addAll(list);
                logger.info("Queued {} tokens in {} mode for connection {} until it connects",
                        list.size(), mode, conn.index);
            }
        }
    }

    private synchronized Conn assignConnection(long token) {
        Conn existing = tokenToConn.get(token);
        if (existing != null) return existing;
        for (Conn conn : connections) {
            if (conn.tokens.size() < maxTokensPerConnection) {
                conn.tokens.add(token);
                tokenToConn.put(token, conn);
                return conn;
            }
        }
        Conn conn = connections.size() < maxConnections ? createConnection() : connections.get(connections.size() - 1);
        if (conn.tokens.size() >= 3000) {
            logger.error("All {} websocket connections are at Kite's 3000-instrument limit; "
                    + "token {} cannot be streamed", connections.size(), token);
        }
        conn.tokens.add(token);
        tokenToConn.put(token, conn);
        return conn;
    }

    private void flushPending(Conn conn) {
        for (Map.Entry<String, Set<Long>> e : conn.pendingByMode.entrySet()) {
            ArrayList<Long> list = new ArrayList<>(e.getValue());
            if (list.isEmpty()) continue;
            try {
                conn.ticker.subscribe(list);
                conn.ticker.setMode(list, e.getKey());
                e.getValue().clear();
                logger.info("Flushed {} pending {} subscriptions on connection {}", list.size(), e.getKey(), conn.index);
            } catch (Exception ex) {
                logger.error("Failed to flush pending subscriptions on connection {}", conn.index, ex);
            }
        }
    }

    public void unsubscribeToken(long token, boolean should_remove_old_tick) {
        unsubscribeToken(new ArrayList<>(List.of(token)), should_remove_old_tick);
    }

    public void unsubscribeToken(ArrayList<Long> tokens, boolean should_remove_old_tick) {
        Map<Conn, ArrayList<Long>> byConn = new LinkedHashMap<>();
        for (Long token : tokens) {
            if (subscribedTokens.remove(token) && should_remove_old_tick) {
                latestTicks.remove(token);
            }
            fullModeTokens.remove(token);
            Conn conn = tokenToConn.remove(token);
            if (conn != null) {
                conn.tokens.remove(token);
                byConn.computeIfAbsent(conn, c -> new ArrayList<>()).add(token);
            }
        }
        for (Map.Entry<Conn, ArrayList<Long>> e : byConn.entrySet()) {
            try {
                e.getKey().ticker.unsubscribe(e.getValue());
            } catch (Exception ex) {
                logger.error("Unsubscribe failed on connection {}", e.getKey().index, ex);
            }
        }
    }

    public void addListener(TickListener listener) {
        listeners.add(listener);
    }

    public int getConnectionCount() {
        return connections.size();
    }

    public Map<String, Object> connectionStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("connections", connections.size());
        List<Map<String, Object>> perConn = new ArrayList<>();
        for (Conn c : connections) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", c.index);
            m.put("connected", c.connected);
            m.put("tokens", c.tokens.size());
            perConn.add(m);
        }
        stats.put("perConnection", perConn);
        stats.put("subscribedTokens", subscribedTokens.size());
        stats.put("fullModeTokens", fullModeTokens.size());
        return stats;
    }

    public double getLtp(long token) {
        return latestTicks.get(token).getLtp();
    }

    /** Null-safe LTP for callers that must not blow up on an unsubscribed token. */
    public double getLtpOrElse(long token, double fallback) {
        MyOHLC ohlc = latestTicks.get(token);
        if (ohlc == null) return fallback;
        double ltp = ohlc.getLtp();
        return ltp > 0 ? ltp : fallback;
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
