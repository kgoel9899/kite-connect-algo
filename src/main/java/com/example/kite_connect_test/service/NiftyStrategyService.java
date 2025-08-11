package com.example.kite_connect_test.service;

import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ClientLegDto;
import com.example.kite_connect_test.dto.ServerLegDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.NumericalLog;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.model.TradingSignal;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.example.kite_connect_test.util.StrategyUtil;
import com.example.kite_connect_test.websocket.publisher.TradeWebSocketPublisher;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Service
public class NiftyStrategyService implements TickListener {

    @Value("${kite.api.secret}")
    private String apiSecret;
    @Value("${spring.profiles.active:dev}")
    private String activeProfile;
    private String accessToken;

    private final KiteConnect kiteConnect;
    private final TickerManager tickerManager;
    private final EmaSuperTrendStrategy emaSupertrendStrategy;
    private final Map<String, TradeItem> activeTrades = new ConcurrentHashMap<>();
    private final Set<TradeItem> pendingOrders = new HashSet<>();
    private final Map<Long, String> tokenToSymbol = new HashMap<>();
    private final Map<String, Long> symbolToToken = new HashMap<>();
    private final Set<Instrument> allFnoInstruments = new HashSet<>();
    private final Set<Instrument> allStocksInstruments = new HashSet<>();
    private final Set<String> fnoStocks = new HashSet<>();
    private final Set<Instrument> fnoStocksInsts = new HashSet<>();
    private final Map<Instrument, NumericalLog> numericalStratInsts = new HashMap<>();
    private final Map<String, List<Instrument>> nameToOptions = new HashMap<>();
    private final Set<String> circuitStockOptionInsts = new HashSet<>();
    private final Map<String, Instrument> stockToCircuitOption = new HashMap<>();
    private final List<String> indexLogStrikes = new ArrayList<>();
    private final AtomicBoolean isLtpUpdating = new AtomicBoolean(false);
    private final AtomicBoolean suppressSlCheck = new AtomicBoolean(false);
    private boolean numericalDataInitialized = false;
    private boolean emaCrossoverInitialized = false;

    private static final Logger logger = LoggerFactory.getLogger(NiftyStrategyService.class);

    @Autowired
    private DynamoDbService dynamoDbService;
    @Autowired
    private TradeWebSocketPublisher webSocketPublisher;

    @Autowired
    public NiftyStrategyService(KiteConnect kiteConnect, TickerManager tickerManager) {
        this.kiteConnect = kiteConnect;
        this.tickerManager = tickerManager;
        this.emaSupertrendStrategy = new EmaSuperTrendStrategy();
        tickerManager.addListener(this);
        addAllInstruments();
    }

    private void addAllInstruments() {
        int maxRetries = 5;
        int delayMs = 1000;
        for (int attempt=1;attempt<=maxRetries;attempt++) {
            try {
                List<Instrument> nfoInstruments = kiteConnect.getInstruments("NFO");
                List<Instrument> bfoInstruments = kiteConnect.getInstruments("BFO");
                allFnoInstruments.clear();
                allFnoInstruments.addAll(nfoInstruments);
                allFnoInstruments.addAll(bfoInstruments);
                for (Instrument inst : allFnoInstruments) {
                    if(!inst.instrument_type.equals("FUT")) {
                        if (nameToOptions.get(inst.name) == null) nameToOptions.put(inst.name, new ArrayList<>());
                        nameToOptions.get(inst.name).add(inst);
                    }
                    tokenToSymbol.put(inst.getInstrument_token(), StrategyUtil.getInstrumentKey(inst));
                    symbolToToken.put(StrategyUtil.getInstrumentKey(inst), inst.instrument_token);
                    if(inst.name.contains("NIFTY") || inst.name.contains("SENSEX") || inst.name.contains("BANKEX")) continue;
                    fnoStocks.add(inst.name);
                }
                for (Map.Entry<String, List<Instrument>> entry : nameToOptions.entrySet()) {
                    List<Instrument> sorted = entry.getValue().stream()
                            .sorted(
                                    Comparator.comparing(Instrument::getExpiry)
                                            .thenComparing(inst -> Double.parseDouble(inst.getStrike()))
                                            .thenComparing(instrument -> {
                                                String type = instrument.instrument_type;
                                                return switch (type) {
                                                    case "PE" -> 0;
                                                    case "CE" -> 1;
                                                    case "FUT" -> 2;
                                                    default -> 3; // unknown types go last
                                                };
                                            })
                            )
                            .collect(Collectors.toList());
                    entry.setValue(sorted);
                }

                allFnoInstruments.clear();
                List<Instrument> nseStocks = kiteConnect.getInstruments("NSE");
                List<Instrument> bseStocks = kiteConnect.getInstruments("BSE");
                allStocksInstruments.addAll(nseStocks);
                allStocksInstruments.addAll(bseStocks);
                for(Instrument inst : allStocksInstruments) {
                    tokenToSymbol.put(inst.getInstrument_token(), StrategyUtil.getInstrumentKey(inst));
                    symbolToToken.put(StrategyUtil.getInstrumentKey(inst), inst.instrument_token);
                }
                return; // success, exit method
            } catch (IOException | KiteException e) {
                logger.error("Unable to add all instruments, attempt no. {} {}", attempt, e.getStackTrace());
                if (attempt == maxRetries) {
                    logger.error("All retries failed to add all instruments. {}", e.getStackTrace());
                    allFnoInstruments.clear();
                } else {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    public boolean setAccessToken(String requestToken) {
        try {
            User user = kiteConnect.generateSession(requestToken, apiSecret);
            this.accessToken = user.accessToken;
            kiteConnect.setAccessToken(accessToken);
            kiteConnect.getProfile();
            tickerManager.init(kiteConnect);
            if (StrategyUtil.isDevEnv(activeProfile)) {
                logger.trace("Access Token = {}", kiteConnect.getAccessToken());
            }
            return true;
        } catch (Exception | KiteException e) {
            logger.error("Unable to set request/access token. {}", e.getStackTrace());
            return false;
        }
    }

    public boolean setManualAccessToken(String token) {
        this.accessToken = token;
        kiteConnect.setAccessToken(accessToken);
        try {
            kiteConnect.getProfile();
            tickerManager.init(kiteConnect);
            return true;
        } catch (Exception | KiteException e) {
            logger.error("Unable to set request/access token. {}", e.getStackTrace());
            return false;
        }
    }

    private void moveBuyFirst(TradeItem tradeItem) {
        tradeItem.getLegs().sort((a, b) -> {
            if (a.getBuysell().equalsIgnoreCase("BUY") && !b.getBuysell().equalsIgnoreCase("BUY")) {
                return -1; // a comes before b
            } else if (!a.getBuysell().equalsIgnoreCase("BUY") && b.getBuysell().equalsIgnoreCase("BUY")) {
                return 1;  // b comes before a
            } else {
                return 0;  // order unchanged
            }
        });
    }

    private void saveTrade(TradeItem tradeItem) {
        dynamoDbService.saveTradeInDb(tradeItem);
        ServerTradeDto serverTradeDto = convertToDto(tradeItem);
        if(!tradeItem.getReal() && StrategyUtil.isDevEnv(activeProfile)) {
            // only show real trades in prod env, to save costs
            webSocketPublisher.sendTradeUpdate(serverTradeDto);
        }
        activeTrades.put(tradeItem.getTradeId(), tradeItem);
        logger.info("Trade saved in DB: {}", tradeItem.getTradeId());
    }

    private void placeRealLegOrder(TradeItem tradeItem, LegItem leg, boolean isExiting) throws Exception, KiteException {
        if(isExiting && leg.getActualOrderId() == null) {
            // exit only successful legs
            logger.info("Leg {} of trade {} not entered, hence not exiting", leg.getSymbol(), tradeItem.getTradeId());
            return;
        }
        if(isExiting) logger.info("Trying to exit leg {} of trade {}", leg.getSymbol(), tradeItem.getTradeId());
        else logger.info("Trying to enter leg {} of trade {}", leg.getSymbol(), tradeItem.getTradeId());
        OrderParams legOrder = StrategyUtil.mapLegToOrderParams(leg, tradeItem.getIntraday(), isExiting);
        Order response = kiteConnect.placeOrder(legOrder, Constants.VARIETY_REGULAR);
        boolean placed = false;
        // TODO rate limit this, for exiting we can use the tick as well
        logger.info("Sleeping for 50ms before checking the order history");
        Thread.sleep(50);
        for (int rep = 0; rep < (isExiting ? 500 : 10); rep++) { // if exiting, try for 100 seconds otherwise 2 seconds
            List<Order> history;
            try {
                history = kiteConnect.getOrderHistory(response.orderId);
            } catch(KiteException e) {
                logger.warn("Some exception thrown while calling getOrderHistory, retrying after a delay of 50ms.");
                Thread.sleep(50);
                continue;
            }
            Order last = history.get(history.size() - 1);
            if (last.status.equals("COMPLETE")) {
                if(isExiting) leg.setExitPrice(Double.valueOf(last.averagePrice));
                else leg.setEntryPrice(Double.valueOf(last.averagePrice));
                placed = true;
                logger.info("Leg {} of trade {} completed", leg.getSymbol(), tradeItem.getTradeId());
                break;
            } else if (last.status.equals("REJECTED")) {
                logger.error("Leg {} of trade {} rejected", leg.getSymbol(), tradeItem.getTradeId());
                throw new Exception();
            }
            Thread.sleep(200); // wait 0.2 sec before retry
        }
        if (!placed) {
            logger.error("Leg {} of trade {} could not be placed and timed out", leg.getSymbol(), tradeItem.getTradeId());
            throw new Exception();
        }
        else leg.setActualOrderId(response.orderId); // if set, means it has been executed successfully
    }

    // only for entering a trade
    private boolean executeTrade(TradeItem tradeItem) {
        try {
            moveBuyFirst(tradeItem);
            if(!StrategyUtil.isMarginEnough(tradeItem, kiteConnect)) {
                return false;
            }
            activeTrades.put(tradeItem.getTradeId(), tradeItem);
            List<LegItem> legs = tradeItem.getLegs();
            for (LegItem leg : legs) {
                if (tradeItem.getReal()) {
                    placeRealLegOrder(tradeItem, leg, false);
                } else {
                    leg.setEntryPrice(getInstLTP(leg.getInsToken()));
                }
            }
            tradeItem.setEntryTimestamp(StrategyUtil.getTimestamp());
            saveTrade(tradeItem);
        } catch (Exception | KiteException e) {
            logger.error("Error executing the last leg. Trade {} not completed, exiting executed legs. {}", tradeItem.getTradeId(), e.getStackTrace());
            exitTrade(tradeItem);
            return false;
        }
        logger.info("Trade {} completed.", tradeItem.getTradeId());
        return true;
    }

    public boolean executeCustomStrategy(ClientTradeDto request) {
        try {
            // hack to ensure kite and ticker are connected
            kiteConnect.getProfile();
            TradeItem trade = new TradeItem();
            trade.setTradeId(StrategyUtil.generateShortUuid());
            trade.setIntraday(request.isIntraday());
            trade.setReal(request.isReal());
            if (request.getTakeProfitRupees() != null) trade.setTakeProfitRupees(request.getTakeProfitRupees());
            if (request.getStopLossRupees() != null) trade.setStopLossRupees(-request.getStopLossRupees());
            trade.setTrailProfitRupees(request.getTrailProfitRupees());
            trade.setTrailSlRupees(request.getTrailSlRupees());
            List<LegItem> legItems = new ArrayList<>();
            for (ClientLegDto legDto : request.getLegs()) {
                String expiry = legDto.getExpiryType();
                Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
                if (instrument == null) {
                    logger.error("Invalid leg selection {} for trade: {}", legDto.getSpotPrice(), trade.getTradeId());
                    return false;
                }
                long token = instrument.instrument_token;
                LegItem leg = new LegItem();
                leg.setInsToken(token);
                leg.setSymbol(instrument.tradingsymbol);
                leg.setExchange(instrument.exchange);
                leg.setQty(legDto.getQuantity());
                leg.setBuysell(legDto.getPosition());
                if (legDto.getStopLossRupees() != null) leg.setStopLossRupees(-legDto.getStopLossRupees());
                legItems.add(leg);
            }
            trade.setLegs(legItems);
            if (!executeTrade(trade)) throw new Exception();
            return true;
        } catch (Exception | KiteException e) {
            logger.error("Failed to execute the trade {}", e.getStackTrace());
            return false;
        }
    }

    // Sample scheduled entry: at 9:30AM on weekdays, start a new trade.
//    @Scheduled(cron = "0 30 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void executeStrategy() {
        try {
            kiteConnect.getProfile();
            double niftySpot = StrategyUtil.getSpotPrice("NSE:NIFTY 50", kiteConnect);
            int atmStrike = (int) (Math.round(niftySpot / 50) * 50);
            TradeItem trade = new TradeItem();
            trade.setTradeId(StrategyUtil.generateShortUuid());
            trade.setIntraday(true);
            trade.setReal(true);
            trade.setTakeProfitRupees(4000.0);
            trade.setStopLossRupees(-2250.0);
            trade.setTrailProfitRupees(2200.0);
            trade.setTrailSlRupees(600.0);
            List<LegItem> legs = new ArrayList<>();
            Instrument ce = getInstrument("NIFTY", atmStrike, "CE", "Today");
            if(ce == null) throw new Exception();
            long cetoken = ce.instrument_token;
            Instrument pe = getInstrument("NIFTY", atmStrike, "PE", "Today");
            if(pe == null) throw new Exception();
            long petoken = pe.instrument_token;
            LegItem ceLeg = new LegItem();
            ceLeg.setInsToken(cetoken);
            ceLeg.setSymbol(ce.tradingsymbol);
            ceLeg.setExchange("NFO");
            ceLeg.setQty(75);
            ceLeg.setBuysell("SELL");
            legs.add(ceLeg);

            LegItem peLeg = new LegItem();
            peLeg.setInsToken(petoken);
            peLeg.setSymbol(pe.tradingsymbol);
            peLeg.setExchange("NFO");
            peLeg.setQty(75);
            peLeg.setBuysell("SELL");
            legs.add(peLeg);

            trade.setLegs(legs);
            if(!StrategyUtil.isMarginEnough(trade, kiteConnect)) {
                logger.error("Not enough margins to sell automatic straddle");
                throw new Exception();
            }
            if(!executeTrade(trade)) throw new Exception();
        } catch (Exception | KiteException e) {
            logger.error("Unable to sell automatic atm straddle. {}", e.getStackTrace());
        }
    }

    // Sample scheduled exit: at 3:15PM on weekdays, square off all active intraday trades.
    @Scheduled(cron = "0 15 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void squareOff() {
        for (TradeItem trade : activeTrades.values()) {
            if(!trade.getIntraday()) continue;
            if(exitTrade(trade)) {
                logger.info("Squared off trade {}", trade.getTradeId());
            } else {
                logger.error("Failed to square off trade {}", trade.getTradeId());
            }
        }
    }

    private double getInstLTP(long token) {
        tickerManager.subscribeToken(token);
        for (int i = 0; i < 10; i++) { // Retry for ~1000ms max
            Double ltp = tickerManager.getLtp(token);
            if (ltp != null) return ltp;
            try {
                Thread.sleep(100); // Wait for tick
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String instrumentKey = tokenToSymbol.get(token);
        return StrategyUtil.getLTP(new String[]{instrumentKey}, kiteConnect).get(instrumentKey).lastPrice;
    }

    // Find instrument based on underlying, strike, option type, and expiry > now.
    public Instrument getInstrument(String underlying, int strikePrice, String optionType, String expiry) {
        Date now = new Date();
        for(Instrument inst : nameToOptions.get(underlying)) {
            if(inst.name.equals(underlying) &&
                    inst.instrument_type.equals(optionType) &&
                    inst.strike.equals(Integer.toString(strikePrice))) {
                if(expiry.equals("Today")) {
                    return inst;
                } else {
                    if(inst.expiry.before(now)) {
                        continue;
                    }
                    if(expiry.equals("Weekly")) {
                        return inst;
                    } else if(expiry.equals("Monthly")){
                        if(inst.tradingsymbol.matches(".*(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC).*")) {
                            return inst;
                        }
                    } else return null;
                }
            }
        }
        return null;
    }

    public boolean exitAllTrades() {
        for(TradeItem trade : activeTrades.values()) {
            if(!exitTrade(trade)) {
                return false;
            }
        }
        return true;
    }

    public boolean exitAllTrades(List<String> tradeIds) {
        for(String id : tradeIds) {
            if(!exitTrade(id)) {
                return false;
            }
        }
        return true;
    }

    public boolean exitTrade(String tradeId) {
        TradeItem trade = activeTrades.get(tradeId);
        return exitTrade(trade);
    }

    private boolean exitTrade(TradeItem trade) {
        if(trade.getExitTimestamp() != null) {
            logger.info("Trade {} already exited, skipping", trade.getTradeId());
            return false;
        }
        List<LegItem> tradeLegs = trade.getLegs();
        for (int i=0;i<tradeLegs.size();i++) {
            // first exit sold legs to avoid any margin problems
            if(trade.getExitTimestamp() != null) break;
            if(tradeLegs.get(i).getBuysell().equalsIgnoreCase("SELL")) {
                exitLeg(trade.getTradeId(), i);
            }
        }
        for (int i=0;i<tradeLegs.size();i++) {
            // then exit bought legs
            if(trade.getExitTimestamp() != null) break;
            if(tradeLegs.get(i).getBuysell().equalsIgnoreCase("BUY")) {
                exitLeg(trade.getTradeId(), i);
            }
        }
        activeTrades.remove(trade.getTradeId());
        emaSupertrendStrategy.removeTradeIfItsAnEmaTrade(trade.getTradeId());
        return true;
    }

    private void updateTradeAfterLegExited(TradeItem trade, LegItem leg) {
        trade.setPnl(trade.getPnl() + calculateLegPnl(leg));
        boolean open = false;
        for (LegItem currLeg : trade.getLegs()) {
            if (currLeg.getExitPrice() == null) {
                open = true;
                break;
            }
        }
        if (!open) {
            trade.setExitTimestamp(StrategyUtil.getTimestamp());
        }
        tickerManager.unsubscribeToken(leg.getInsToken());
        saveTrade(trade);
        if(!open) {
            activeTrades.remove(trade.getTradeId());
            logger.info("Trade {} is completely exited", trade.getTradeId());
        }
    }

    public boolean exitLeg(String tradeId, int legIndex) {
        TradeItem trade = activeTrades.get(tradeId);
        List<LegItem> legs = trade.getLegs();
        LegItem leg = legs.get(legIndex);
        if(leg.getExitPrice() != null) {
            logger.info("Leg {} of trade {} already exited, skipping.", leg.getSymbol(), tradeId);
            return false;
        }
        if(trade.getReal()) {
            try {
                placeRealLegOrder(trade, leg, true);
            } catch (Exception | KiteException e) {
                // ideally should not happen
                logger.error("DEBUGG IT - Exiting leg {} of trade {} failed {}", leg.getSymbol(), tradeId, e.getStackTrace());
                return false;
            }
        } else leg.setExitPrice(getInstLTP(leg.getInsToken()));
        logger.info("Leg {} of trade {} successfully exited.", leg.getSymbol(), tradeId);
        updateTradeAfterLegExited(trade, leg);
        return true;
    }

    private double getLegDiff(LegItem leg) {
        double ltp = leg.getExitPrice() != null ? leg.getExitPrice() : getInstLTP(leg.getInsToken());
        return leg.getBuysell().equals("SELL") ? leg.getEntryPrice() - ltp : ltp - leg.getEntryPrice();
    }

    private Double calculateLegPnl(LegItem leg) {
        double diff = getLegDiff(leg);
        return diff * leg.getQty();
    }

    private Double calculateTradePnl(TradeItem trade) {
        double total = 0;
        for (LegItem leg : trade.getLegs()) {
            total += calculateLegPnl(leg);
        }
        return total;
    }

    private void checkForTPSLAndTrail(TradeItem trade) {
        if(suppressSlCheck.get()) {
            return;
        }
        if(trade.getTakeProfitRupees() != null) {
            double pnl = calculateTradePnl(trade);
            if(pnl >= trade.getTakeProfitRupees()) {
                logger.info("Target profit hit in the trade {}, exiting", trade.getTradeId());
                exitTrade(trade);
                return;
            }
        }
        List<LegItem> tradeLegs = trade.getLegs();
        boolean shouldSaveTrade = false;
        if(trade.getTrailProfitRupees() != null) {
            // trail sl
            double pnl = calculateTradePnl(trade);
            int times = (int) (pnl / trade.getTrailProfitRupees());
            double newSl = trade.getTrailSlRupees() * times;
            boolean updateSl = trade.getStopLossRupees() == null && times > 0;
            if(trade.getStopLossRupees() != null) {
                if(trade.getStopLossRupees() < 0) {
                    if (times > 0) {
                        updateSl = true;
                    }
                } else if(trade.getStopLossRupees() < newSl) {
                    updateSl = true;
                }
            }
            if(updateSl) {
                // update trade
                logger.info("Trail sl updated for trade: {} to {}", trade.getTradeId(), newSl);
                trade.setStopLossRupees(newSl);
                shouldSaveTrade = true;
            }
        }
        double totalPnl = 0;
        for(int i=0;i<tradeLegs.size();i++) {
            LegItem leg = tradeLegs.get(i);
            double legPnl = calculateLegPnl(leg);
            totalPnl += legPnl;
            if(leg.getExitPrice() != null) continue;
            if(leg.getStopLossRupees() == null) continue;
            if(legPnl <= leg.getStopLossRupees()) {
                logger.info("Leg stoploss of Rs. {} hit for the leg {}, trade {}", leg.getStopLossRupees(), leg.getSymbol(), trade.getTradeId());
                exitLeg(trade.getTradeId(), i);
                shouldSaveTrade = false; // trailing thing would also get update in db here
            }
        }
        if(trade.getStopLossRupees() != null && totalPnl <= trade.getStopLossRupees()) {
            logger.info("Trade stoploss of Rs. {} hit for the trade {}", trade.getStopLossRupees(), trade.getTradeId());
            exitTrade(trade);
            shouldSaveTrade = false; // trailing thing would also get set here
        }
        if(shouldSaveTrade) {
            // only trailing took place
            saveTrade(trade);
        }
    }

    @Override
    public void onLtpUpdate() {
        if (!isLtpUpdating.compareAndSet(false, true)) {
            logger.info("Ltp is already updating, skipping");
            return;
        }
        // Run thread pool logic for trades
        try {
            List<TradeItem> trades = new ArrayList<>(activeTrades.values());
            ExecutorService executor = Executors.newFixedThreadPool(Math.max(1, Math.min(trades.size(), 10)));
            for (TradeItem trade : trades) {
                executor.submit(() -> {
                    if(StrategyUtil.isDevEnv(activeProfile)) {
                        ServerTradeDto dto = convertToDto(trade);
                        webSocketPublisher.sendTradeUpdate(dto);
                    }
                    checkForTPSLAndTrail(trade);
                });
            }
            List<TradeItem> pending = new ArrayList<>(pendingOrders);
            for(TradeItem trade : pending) {
                executor.submit(() -> {
                    // TODO for now assuming only 1 leg trades will come here
                    LegItem leg = trade.getLegs().get(0);
                    double ltp = tickerManager.getLtp(leg.getInsToken());
                    if((leg.getBuysell().equals("BUY") && ltp >= leg.getLimitPrice()) ||
                            (leg.getBuysell().equals("SELL") && ltp <= leg.getLimitPrice())) {
                        executeTrade(trade);
                        pendingOrders.remove(trade);
                    }
                });
            }
            executor.shutdown();
            boolean finished = executor.awaitTermination(15, TimeUnit.SECONDS);
            if (!finished) {
                logger.error("LTP update tasks did not finish within timeout.");
                // allow future calls by resetting manually here and skipping `finally`
                isLtpUpdating.set(false);
            }
        } catch (Exception e) {
            logger.error("onLtpUpdate failed - {}", e.getStackTrace());
            isLtpUpdating.set(false); // ensure it resets even on exception
        } finally {
            // only reset if it wasn't already reset on timeout/exception
            if (isLtpUpdating.get()) {
                isLtpUpdating.set(false);
            }
        }
    }

    @Override
    public void onOrderUpdate(Order order) {
        if("COMPLETE".equalsIgnoreCase(order.status) && !"algoOrder".equalsIgnoreCase(order.tag)) {
            logger.info("Manual order placed on Kite, suppressing automatic SL checks");
            suppressSlCheck.set(true);
            // only for orders placed manually on kite app
            List<TradeItem> trades = new ArrayList<>(activeTrades.values());
            for(TradeItem trade : trades) {
                if(!trade.getReal()) continue;
                boolean done = false;
                for(LegItem leg : trade.getLegs()) {
                    if(leg.getExitPrice() != null) continue;
                    if(order.tradingSymbol.equalsIgnoreCase(leg.getSymbol())) {
                        if((order.transactionType.equals("BUY") && leg.getBuysell().equals("SELL")) ||
                                (order.transactionType.equals("SELL") && leg.getBuysell().equals("BUY"))) {
                            // this was the exit of the leg, just update the db
                            logger.info("Leg {} of trade {} manually exited on the Kite app, updating the DB.", leg.getSymbol(), trade.getTradeId());
                            leg.setExitPrice(Double.valueOf(order.averagePrice));
                            updateTradeAfterLegExited(trade, leg);
                            done = true;
                            break;
                        }
                    }
                }
                if(done) break;
            }
            suppressSlCheck.set(false);
            logger.info("Manual order placed on Kite completed, turning on automatic SL checks again");
        }
    }

    public void updateFnoStocksList() {
        if(!fnoStocksInsts.isEmpty()) return;
        List<Instrument> allStocks = new ArrayList<>(allStocksInstruments);
        List<Instrument> curr = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        Map<String, Instrument> keyToInst = new HashMap<>();
        try {
            for (int i = 0; i <= allStocks.size(); i++) {
                if (curr.size() == 500 || i == allStocks.size()) {
                    String[] keys = new String[curr.size()];
                    for (int j = 0; j < curr.size(); j++) {
                        String currKey = StrategyUtil.getInstrumentKey(curr.get(j));
                        keyToInst.put(currKey, curr.get(j));
                        keys[j] = currKey;
                    }
                    Map<String, LTPQuote> ltps = StrategyUtil.getLTP(keys, kiteConnect);
                    for (String ltpKey : ltps.keySet()) {
                        if (ltps.get(ltpKey).lastPrice >= 500) {
                            Instrument inst = keyToInst.get(ltpKey);
                            if(!seenNames.contains(inst.tradingsymbol)) {
                                fnoStocksInsts.add(inst);
                                seenNames.add(inst.tradingsymbol);
                            }
                        }
                    }
                    curr.clear();
                    keyToInst.clear();
                    if (i == allStocks.size()) break;
                    Thread.sleep(500);
                }
                Instrument inst = allStocks.get(i);
                if (!fnoStocks.contains(inst.tradingsymbol)) continue;
                if(inst.exchange.equals("BSE")) {
                    continue;
                }
                curr.add(inst);
            }
            logger.info("Successfully fetched fno stocks");
            allStocksInstruments.clear();
        } catch (Exception e) {
            logger.error("Error making fno stocks list {}", e.getStackTrace());
            fnoStocksInsts.clear();
        }
    }

    @Override
    public void initEmaCrossoverData() {
        emaSupertrendStrategy.initialize(symbolToToken.get("NSE:NIFTY 50"), kiteConnect);
        logger.info("Initialized ema crossover strategy data points.");
        emaCrossoverInitialized = true;
    }

    @Scheduled(cron = "1 15-59/5 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "1 0/5 10-15 * * *", zone = "Asia/Kolkata")
    public void executeEmaCrossoverOrder() {
        if(!emaCrossoverInitialized) {
            return;
        }
        try {
            String niftyKey = "NSE:NIFTY 50";
            HistoricalData hist = StrategyUtil.getPreviousCandle(kiteConnect, symbolToToken.get(niftyKey), 5, 0, "5minute");
            emaSupertrendStrategy.addNewCandle(hist.dataArrayList.get(0));
            TradingSignal emaCross = emaSupertrendStrategy.emaCrossover();
            boolean isGreen = emaSupertrendStrategy.isSuperTrendGreen();
            List<TradeItem> newTrades = new ArrayList<>();
            if(emaCross.equals(TradingSignal.BUY) && isGreen) {
                if(emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.SELL)) {
                    logger.info("Previously a BUY trade was placed, but now a downward crossover has been made. Exiting all the previous trades and executing SELL trades");
                    for(String id : emaSupertrendStrategy.getAllTradeIds()) {
                        logger.info("To be exited ema trades: {}", id);
                    }
                    exitAllTrades(emaSupertrendStrategy.getAllTradeIds());
                    emaSupertrendStrategy.clearRunningTrades();
                }
                newTrades = emaSupertrendStrategy.getEmaCrossTrades(emaCross, niftyKey, nameToOptions.get(StrategyUtil.removeExchange(niftyKey)), kiteConnect);
            } else if(emaCross.equals(TradingSignal.SELL) && !isGreen) {
                if(emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.BUY)) {
                    logger.info("Previously a SELL trade was placed, but now an upward crossover has been made. Exiting all the previous trades and executing BUY trades");
                    for(String id : emaSupertrendStrategy.getAllTradeIds()) {
                        logger.info("To be exited ema trades: {}", id);
                    }
                    exitAllTrades(emaSupertrendStrategy.getAllTradeIds());
                    emaSupertrendStrategy.clearRunningTrades();
                }
                newTrades = emaSupertrendStrategy.getEmaCrossTrades(emaCross, niftyKey, nameToOptions.get(StrategyUtil.removeExchange(niftyKey)), kiteConnect);
            }
            for(int i=0;i<newTrades.size();i++) {
                if(!executeTrade(newTrades.get(i))) {
                    logger.error("Exiting all EMA crossover placed trades due to some exception.");
                    for(int j=0;j<i;j++) {
                        exitTrade(newTrades.get(j));
                    }
                    emaSupertrendStrategy.resetValues();
                    throw new Exception(newTrades.get(i).getTradeId());
                }
            }
        } catch (IOException | KiteException e) {
            logger.error("Unable to fetch 5 minute candle for ema crossover strategy, can't place any orders related to this now.");
            emaCrossoverInitialized = false;
        } catch (Exception e) {
            logger.error("Unable to execute the ema cross trade {}. Stack {}", e.getMessage(), e.getStackTrace());
        }
    }

    @Scheduled(cron = "1 * 0-8 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "1 16-59 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "1 * 10-23 * * *", zone = "Asia/Kolkata")
    public void initNumericalStrategyData() {
        try {
            if (numericalDataInitialized) {
                return;
            }
            logger.info("Initializing numerical strategy data points.");
            updateFnoStocksList();
            // TODO - will work properly only for < 500 instruments
            int total = fnoStocksInsts.size();
            String[] keys = new String[total];
            int ind = 0;
            Map<String, Instrument> keyToInst = new HashMap<>();
            for (Instrument inst : fnoStocksInsts) {
                String key = StrategyUtil.getInstrumentKey(inst);
                keys[ind++] = key;
                keyToInst.put(key, inst);
            }
            Map<String, Quote> quotes = StrategyUtil.getQuote(keys, kiteConnect);
            for (String s : keys) {
                Instrument inst = keyToInst.get(s);
                double close = quotes.get(s).ohlc.close;
                double p2h = close * 1.02;
                Instrument p2hInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), p2h, "CE");
                if(p2hInst == null) {
                    logger.warn("No strikes found for the stock {} for numerical strategy, returning.", inst.tradingsymbol);
                    return;
                }
                double p2l = close * 0.98;
                Instrument p2lInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), p2l, "PE");
                double p3h = close * 1.03;
                Instrument p3hInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), p3h, "CE");
                double p3l = close * 0.97;
                Instrument p3lInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), p3l, "PE");
                double high = quotes.get(s).ohlc.high;
                double low = quotes.get(s).ohlc.low;
                if(high > p3h || low < p3l) {
                    logger.info("Stock {} already moved more than 3%, not tracking anything", inst.tradingsymbol);
                    // if stock already moved more than 3%, ignore that
                } else if(high > p2h || low < p2l) {
                    // 3% tracking
                    logger.info("Stock {} already moved more than 2%, tracking only for 3%", inst.tradingsymbol);
                    tickerManager.subscribeTokenQuote(p3hInst.instrument_token);
                    tickerManager.subscribeTokenQuote(p3lInst.instrument_token);
                    numericalStratInsts.put(inst, new NumericalLog(false, null, null, p3lInst, p3hInst));
                    tickerManager.subscribeTokenQuote(inst.instrument_token);
                } else {
                    logger.info("Stock {} moved less than 2%, tracking for 2% and 3%", inst.tradingsymbol);
                    tickerManager.subscribeTokenQuote(p2hInst.instrument_token);
                    tickerManager.subscribeTokenQuote(p2lInst.instrument_token);
                    tickerManager.subscribeTokenQuote(p3hInst.instrument_token);
                    tickerManager.subscribeTokenQuote(p3lInst.instrument_token);
                    numericalStratInsts.put(inst, new NumericalLog(false, p2lInst, p2hInst, p3lInst, p3hInst));
                    tickerManager.subscribeTokenQuote(inst.instrument_token);
                }
            }
            numericalDataInitialized = true;
        } catch(Exception e) {
            logger.error("Error initializing numerical strategy data {}" , e.getStackTrace());
        }
    }

    @Scheduled(cron = "1 * 0-8 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "1 16-59 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "1 * 10-23 * * *", zone = "Asia/Kolkata")
    public void executeNumericalStrategyTrades() {
        if (!numericalDataInitialized) {
            return;
        }
        for(Instrument inst : numericalStratInsts.keySet()) {
            String key = StrategyUtil.getInstrumentKey(inst);
            NumericalLog log = numericalStratInsts.get(inst);
            long token = inst.instrument_token;
            double close = tickerManager.getClosePrice(token);
            double high = tickerManager.getHighPrice(token);
            double low = tickerManager.getLowPrice(token);
            Instrument tradeInst = null;
            if(log.getP2h() != null) {
                if (high > close * 1.02) {
                    // p2h trade
                    tradeInst = log.getP2h();
                    double tempOptionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                    if(tempOptionHigh < 0.01) {
                        logger.warn("Stock {} is trading around 2-3% levels, but the option {} high is: {}, probably tick has not arrived yet, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    if(tempOptionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                        logger.warn("Stock {} is trading around 2-3% levels, and the option {} high is: {} same as ltp, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    log.setP2h(null);
                    log.setP2l(null);
                } else if (low < close * 0.98) {
                    // p2l trade
                    tradeInst = log.getP2l();
                    double tempOptionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                    if(tempOptionHigh < 0.01) {
                        logger.warn("Stock {} is trading around 2-3% levels, but the option {} high is: {}, probably tick has not arrived yet, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    if(tempOptionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                        logger.warn("Stock {} is trading around 2-3% levels, and the option {} high is: {} same as ltp, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    log.setP2l(null);
                    log.setP2h(null);
                }
            }
            if(log.getP3h() != null) {
                if (high > close * 1.03) {
                    // p3h trade
                    tradeInst = log.getP3h();
                    double tempOptionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                    if(tempOptionHigh < 0.01) {
                        logger.warn("Stock {} is trading around 2-3% levels, but the option {} high is: {}, probably tick has not arrived yet, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    if(tempOptionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                        logger.warn("Stock {} is trading around 2-3% levels, and the option {} high is: {} same as ltp, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    log.setP3l(null);
                    log.setP3h(null);
                } else if(low < close * 0.97) {
                    // p3l trade
                    tradeInst = log.getP3l();
                    double tempOptionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                    if(tempOptionHigh < 0.01) {
                        logger.warn("Stock {} is trading around 2-3% levels, but the option {} high is: {}, probably tick has not arrived yet, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    if(tempOptionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                        logger.warn("Stock {} is trading around 2-3% levels, and the option {} high is: {} same as ltp, skipping it in this run.", inst.tradingsymbol, tradeInst.tradingsymbol, tempOptionHigh);
                        continue;
                    }
                    log.setP3l(null);
                    log.setP3h(null);
                }
            }
            if(tradeInst != null) {
                double optionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                logger.info("Stock {} is trading around 2-3% levels, placing a limit order of option {} at {}", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                int lot = tradeInst.lot_size;
                double capital = optionHigh * lot;
                double tenPSl = capital * 0.1;
                double twentyPTp = capital * 0.2;
                TradeItem trade = new TradeItem();
                trade.setTradeId("option_" + tradeInst.tradingsymbol + "_" + StrategyUtil.generateShortUuid());
                trade.setIntraday(true);
                trade.setReal(false);
                trade.setStopLossRupees(-tenPSl);
                trade.setTrailProfitRupees(twentyPTp);
                trade.setTrailSlRupees(tenPSl);
                List<LegItem> legs = new ArrayList<>();
                LegItem leg = new LegItem();
                leg.setInsToken(tradeInst.instrument_token);
                leg.setSymbol(tradeInst.tradingsymbol);
                leg.setExchange("NFO");
                leg.setQty(lot);
                leg.setBuysell("BUY");
                leg.setLimitPrice(optionHigh);
                legs.add(leg);
                trade.setLegs(legs);
                pendingOrders.add(trade);
            }
            if(stockToCircuitOption.containsKey(key)) {
                tradeInst = stockToCircuitOption.get(key);
                double optionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                if(optionHigh < 0.01) {
                    stockToCircuitOption.remove(key);
                    logger.warn("Stock {} is in circuit, but the option {} high is: {}, probably tick has not arrived yet, won't be placing orders for it.", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                    continue;
                }
                if(optionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                    stockToCircuitOption.remove(key);
                    logger.warn("Stock {} is in circuit, and the option {} high is: {} same as ltp, won't be placing orders for it.", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                    continue;
                }
                logger.info("Stock {} is in circuit, placing a limit order of option {} at {}", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                int lot = tradeInst.lot_size;
                double capital = optionHigh * lot;
                double slAmt = capital * 0.08; // giving some room
                double tpAmt = capital * 0.1;
                double trailSlAmt = tpAmt / 2;
                TradeItem trade = new TradeItem();
                trade.setTradeId("circuit_" + inst.tradingsymbol + "_" + StrategyUtil.generateShortUuid());
                trade.setIntraday(true);
                trade.setReal(false);
                trade.setStopLossRupees(-slAmt);
                trade.setTrailProfitRupees(tpAmt);
                trade.setTrailSlRupees(trailSlAmt);
                List<LegItem> legs = new ArrayList<>();
                LegItem leg = new LegItem();
                leg.setInsToken(tradeInst.instrument_token);
                leg.setSymbol(tradeInst.tradingsymbol);
                leg.setExchange("NFO");
                leg.setQty(lot);
                leg.setBuysell("BUY");
                leg.setLimitPrice(optionHigh);
                legs.add(leg);
                trade.setLegs(legs);
                pendingOrders.add(trade);
                stockToCircuitOption.remove(key);
            }
            if(!log.getStockTaken()) {
                String buysell;
                if (high > close * 1.02) buysell = "BUY";
                else if(low < close * 0.98) buysell = "SELL";
                else continue;
                log.setStockTaken(true);
                int qty = (int) (50000 / high);
                double capital = ((buysell.equals("BUY") ? high : low) * qty);
                double slAmt = capital * 0.008; // 0.8% SL
                double tpAmt = capital * 0.012; // 1.2% TP and trail
                TradeItem trade = new TradeItem();
                trade.setTradeId("stock_" + inst.tradingsymbol + "_" + StrategyUtil.generateShortUuid());
                trade.setIntraday(true);
                trade.setReal(false);
                trade.setStopLossRupees(-slAmt);
                trade.setTrailProfitRupees(tpAmt);
                trade.setTrailSlRupees(slAmt);
                List<LegItem> legs = new ArrayList<>();
                LegItem leg = new LegItem();
                leg.setInsToken(inst.instrument_token);
                leg.setSymbol(inst.tradingsymbol);
                leg.setExchange("NSE");
                leg.setQty(qty);
                leg.setBuysell(buysell);
                if(buysell.equals("BUY")) leg.setLimitPrice(high);
                else leg.setLimitPrice(low);
                logger.info("Stock {} is trading around 2% levels, placing a {} limit order at price {}.", inst.tradingsymbol, buysell, leg.getLimitPrice());
                legs.add(leg);
                trade.setLegs(legs);
                pendingOrders.add(trade);
            }
        }
    }

    private void logData(String key) throws Exception, KiteException {
        HistoricalData prev = StrategyUtil.getPreviousCandle(kiteConnect, symbolToToken.get(key), 1, 0, "minute");
        if (prev.dataArrayList.isEmpty()) {
            logger.error("Candle data came out to be empty for the key {}, returning without logging", key);
            throw new Exception();
        }
        HistoricalData data = prev.dataArrayList.get(0);
        Path path = Paths.get("data.csv");
        boolean exists = Files.exists(path);
        try(BufferedWriter writer = Files.newBufferedWriter(path, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            if (!exists) {
                writer.write("symbol,timestamp,open,high,low,close,volume,oi\n");
            }
            String line = String.format(
                    "%s,%s,%.2f,%.2f,%.2f,%.2f,%d,%d",
                    key, data.timeStamp, data.open, data.high, data.low, data.close, data.volume, data.oi
            );
            writer.write(line + "\n");
        } catch (Exception e) {
            logger.error("Failed to log for the symbol: {}", e.getStackTrace());
        }
    }

    // to prevent rate limit
    void logDataWithADelay(List<String> keys) {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        final int[] index = {0};
        scheduler.scheduleAtFixedRate(() -> {
            String key = keys.get(index[0]);
            try {
                logData(key); // get previous 1 min candle
                index[0]++;
                if (index[0] >= keys.size()) {
                    scheduler.shutdown(); // stop after last key
                }
            } catch (KiteException | Exception e) {
                logger.error("Logging failed for the key {}, stopping scheduler", key);
                scheduler.shutdown();
            }
        }, 0, 150, TimeUnit.MILLISECONDS);
    }

    @Scheduled(cron = "4 * 0-8 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "4 16-59 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "4 * 10-23 * * *", zone = "Asia/Kolkata")
    public void logIndexAndOptionCandles() {
        try {
            String[] keys = new String[]{"NSE:NIFTY 50", "BSE:SENSEX"};
            if (indexLogStrikes.isEmpty()) {
                for (String key : keys) {
                    indexLogStrikes.add(key);
                    List<Instrument> insts = StrategyUtil.findStrikesInstruments(nameToOptions.get(StrategyUtil.removeExchange(key)), StrategyUtil.getSpotPrice(key, kiteConnect), 6);
                    for(Instrument inst : insts) {
                        indexLogStrikes.add(StrategyUtil.getInstrumentKey(inst));
                    }
                    logger.info("Initialized strikes for the key {}", key);
                }
                return;
            }
            logDataWithADelay(indexLogStrikes);
        } catch (RuntimeException e) {
            logger.error("Error logging candle data {}, most probably the app is not initialized properly", e.getStackTrace());
            indexLogStrikes.clear();
        }
    }

    @Scheduled(cron = "20 */3 0-23 * * *", zone = "Asia/Kolkata") // Every 3 mins at 20 sec
    public void runEvery3MinAndFetchLast3Candles() {
        String[] keys = new String[fnoStocksInsts.size()];
        int ind = 0;
        for (Instrument inst : fnoStocksInsts) {
            String key = StrategyUtil.getInstrumentKey(inst);
            if(circuitStockOptionInsts.contains(key)) {
//                logger.info("Skipping {} symbol for 3 minute circuit tracking as it is already being tracked every 1 minute.", key);
                continue;
            }
            keys[ind++] = key;
        }
        try {
            Map<String, Quote> quotes = StrategyUtil.getQuote(keys, kiteConnect);
            for(String key : quotes.keySet()) {
                Quote q = quotes.get(key);
                if(q.lastPrice == q.upperCircuitLimit || q.lastPrice == q.lowerCircuitLimit) {
                    HistoricalData prev = StrategyUtil.getPreviousCandle(kiteConnect, symbolToToken.get(key), 3, 0, "3minute");
                    if(prev.dataArrayList.isEmpty()) {
                        logger.error("Candle data came out to be empty for the stock in circuit, key {}, continuing without logging", key);
                        continue;
                    }
                    HistoricalData data = prev.dataArrayList.get(0);
                    if(data.open == data.close && data.open == data.high && data.open == data.low) {
                        // in circuit for the past 3 minutes
                        logger.info("Stock {} is in circuit for the last 3 minutes, started tracking.", key);
                        circuitStockOptionInsts.add(key);
                        String optionType = q.lastPrice == q.upperCircuitLimit ? "CE" : "PE";
                        Instrument circuitInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(key)), q.lastPrice, optionType);
                        tickerManager.subscribeTokenQuote(circuitInst.instrument_token);
                        stockToCircuitOption.put(key, circuitInst);
                    }
                }
            }
        } catch (Exception | KiteException e) {
            logger.error("Error checking for stocks' upper/lower circuits. {}", e.getStackTrace());
        }
    }

    public List<ServerTradeDto> getAllTrades(boolean shouldClear) {
        // TODO there is a race condition between trade getting saved in DB and me clicking refresh trade table button in the UI
        // TODO dynamodb scan is eventually consistent and not strongly consistent
        if(shouldClear || activeTrades.isEmpty()) {
            if(shouldClear) logger.info("Refreshing entire trade table by fetching the data from DB again. (Possibly used because some field was manually changed in the DB.)");
            activeTrades.clear();
            List<TradeItem> trades = dynamoDbService.getAllTrades();
            for (TradeItem trade : trades) {
                activeTrades.put(trade.getTradeId(), trade);
            }
        }
        if(!StrategyUtil.isDevEnv(activeProfile)) {
            Map<String, TradeItem> realTrades = new HashMap<>();
            for (TradeItem trade : activeTrades.values()) {
                if (trade.getReal()) {
                    realTrades.put(trade.getTradeId(), trade);
                }
            }
            return realTrades.values().stream().map(this::convertToDto).collect(Collectors.toList());
        }
        return activeTrades.values().stream().map(this::convertToDto).collect(Collectors.toList());
    }

    public ServerTradeDto convertToDto(TradeItem trade) {
        List<ServerLegDto> legDtos = trade.getLegs().stream().map(leg -> new ServerLegDto(
                leg.getSymbol(),
                leg.getEntryPrice(),
                leg.getExitPrice(),
                leg.getQty(),
                leg.getBuysell(),
                leg.getInsToken()
        )).collect(Collectors.toList());

        return new ServerTradeDto(
                trade.getTradeId(),
                trade.getEntryTimestamp(),
                trade.getExitTimestamp(),
                legDtos,
                calculateTradePnl(trade)
        );
    }

    public ServerTradeDto getUpdatedTrade(String tradeId) {
        TradeItem trade;
        if(!activeTrades.containsKey(tradeId)) {
            trade = dynamoDbService.getTradeById(tradeId);
            if(trade == null) return null;
            activeTrades.put(tradeId, trade);
        } else trade = activeTrades.get(tradeId);
        return convertToDto(trade);
    }
}
