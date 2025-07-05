package com.example.kite_connect_test.service;

import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ClientLegDto;
import com.example.kite_connect_test.dto.ServerLegDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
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

import java.io.IOException;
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
    private final Map<String, TradeItem> activeTrades = new ConcurrentHashMap<>();
    private final Map<Long, String> tokenToSymbol = new HashMap<>();
    private final List<Instrument> allInstruments = new ArrayList<>();
    private final AtomicBoolean isLtpUpdating = new AtomicBoolean(false);
    private final AtomicBoolean suppressSlCheck = new AtomicBoolean(false);

    private static final Logger logger = LoggerFactory.getLogger(NiftyStrategyService.class);

    @Autowired
    private DynamoDbService dynamoDbService;
    @Autowired
    private TradeWebSocketPublisher webSocketPublisher;

    @Autowired
    public NiftyStrategyService(KiteConnect kiteConnect, TickerManager tickerManager) {
        this.kiteConnect = kiteConnect;
        this.tickerManager = tickerManager;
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
                allInstruments.clear();
                allInstruments.addAll(nfoInstruments);
                allInstruments.addAll(bfoInstruments);
                for (Instrument inst : allInstruments) {
                    tokenToSymbol.put(inst.getInstrument_token(), inst.exchange + ":" + inst.tradingsymbol);
                }
                return; // success, exit method
            } catch (IOException | KiteException e) {
                logger.error("Unable to add all instruments, attempt no. {}", attempt);
                if (attempt == maxRetries) {
                    logger.error("All retries failed to add all instruments.");
                    allInstruments.clear();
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
            logger.error("Unable to set request/access token.");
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
            logger.error("Unable to set request/access token.");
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
        webSocketPublisher.sendTradeUpdate(serverTradeDto);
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
        for (int rep = 0; rep < (isExiting ? 500 : 10); rep++) { // if exiting, try for 100 seconds otherwise 2 seconds
            List<Order> history = kiteConnect.getOrderHistory(response.orderId);
            Order last = history.get(history.size() - 1);
            if (last.status.equals("COMPLETE")) {
                if(isExiting) leg.setExitPrice(Double.valueOf(last.averagePrice));
                else leg.setEntryPrice(Double.valueOf(last.averagePrice));
                placed = true;
                logger.error("Leg {} of trade {} completed", leg.getSymbol(), tradeItem.getTradeId());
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
            if(!StrategyUtil.IsMarginEnough(tradeItem, kiteConnect)) {
                return false;
            }
            activeTrades.put(tradeItem.getTradeId(), tradeItem);
            if (tradeItem.getReal()) {
                List<LegItem> legs = tradeItem.getLegs();
                for (LegItem leg : legs) {
                    placeRealLegOrder(tradeItem, leg, false);
                }
            }
            tradeItem.setEntryTimestamp(StrategyUtil.getTimestamp());
            saveTrade(tradeItem);
        } catch (Exception | KiteException e) {
            logger.error("Error executing the last leg. Trade {} not completed, exiting executed legs.", tradeItem.getTradeId());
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
            if(request.getStopLossRupees() != null) trade.setStopLossRupees(-request.getStopLossRupees());
            trade.setTrailProfitRupees(request.getTrailProfitRupees());
            trade.setTrailSlRupees(request.getTrailSlRupees());
            List<LegItem> legItems = new ArrayList<>();
            for (ClientLegDto legDto : request.getLegs()) {
                String expiry = legDto.getExpiryType();
                Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
                if(instrument == null) {
                    logger.error("Invalid leg selection {} for trade: {}", legDto.getSpotPrice(), trade.getTradeId());
                    return false;
                }
                long token = instrument.instrument_token;
                double entryPrice = getOptionLTP(token);
                LegItem leg = new LegItem();
                leg.setInsToken(token);
                leg.setSymbol(instrument.tradingsymbol);
                leg.setExchange(instrument.exchange);
                if(!trade.getReal()) leg.setEntryPrice(entryPrice);
                leg.setQty(legDto.getQuantity());
                leg.setBuysell(legDto.getPosition());
                if(legDto.getStopLossRupees() != null) leg.setStopLossRupees(-legDto.getStopLossRupees());
                legItems.add(leg);
            }
            trade.setLegs(legItems);
            if(!executeTrade(trade)) throw new Exception();
            return true;
        } catch (Exception | KiteException e) {
            return false;
        }
    }

    // Sample scheduled entry: at 9:30AM on weekdays, start a new trade.
    @Scheduled(cron = "0 30 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void executeStrategy() {
        try {
            kiteConnect.getProfile();
            double niftySpot = getNiftySpotPrice();
            int atmStrike = (int) (Math.round(niftySpot / 50) * 50);
            TradeItem trade = new TradeItem();
            trade.setTradeId(StrategyUtil.generateShortUuid());
            trade.setIntraday(true);
            trade.setReal(true);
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
            double ceLtp = getOptionLTP(cetoken);
            LegItem ceLeg = new LegItem();
            ceLeg.setInsToken(cetoken);
            ceLeg.setSymbol(ce.tradingsymbol);
            ceLeg.setExchange("NFO");
            if(!trade.getReal()) ceLeg.setEntryPrice(ceLtp);
            ceLeg.setQty(75);
            ceLeg.setBuysell("SELL");
            legs.add(ceLeg);

            double peLtp = getOptionLTP(petoken);
            LegItem peLeg = new LegItem();
            peLeg.setInsToken(petoken);
            peLeg.setSymbol(pe.tradingsymbol);
            peLeg.setExchange("NFO");
            if(!trade.getReal()) peLeg.setEntryPrice(peLtp);
            peLeg.setQty(75);
            peLeg.setBuysell("SELL");
            legs.add(peLeg);

            trade.setLegs(legs);
            if(!StrategyUtil.IsMarginEnough(trade, kiteConnect)) {
                logger.error("Not enough margins to sell automatic straddle");
                throw new Exception();
            }
            if(!executeTrade(trade)) throw new Exception();
        } catch (Exception | KiteException e) {
            logger.error("Unable to sell automatic atm straddle.");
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

    private double getNiftySpotPrice() throws Exception, KiteException {
        String instrumentKey = "NSE:NIFTY 50"; // or "NSE:NIFTY"
        return kiteConnect.getLTP(new String[]{instrumentKey})
                .get(instrumentKey).lastPrice;
    }

    private double getOptionLTP(long token) {
        try {
            tickerManager.subscribeToken(token);
            for (int i = 0; i < 10; i++) { // Retry for ~1000ms max
                Double ltp = tickerManager.getLastLtp(token);
                if (ltp != null) return ltp;
                try {
                    Thread.sleep(100); // Wait for tick
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String instrumentKey = tokenToSymbol.get(token);
            return kiteConnect.getLTP(new String[]{instrumentKey})
                    .get(instrumentKey).lastPrice;
        } catch (IOException | KiteException e) {
            logger.error("LTP not available from ticks as well as manually fetching.");
            throw new RuntimeException(e.getMessage()); // should not happen
        }
    }

    // Find instrument based on underlying, strike, option type, and expiry > now.
    public Instrument getInstrument(String underlying, int strikePrice, String optionType, String expiry) {
        Date reqExpiry = new Date(Long.MAX_VALUE);
        Date now = new Date();
        Instrument reqInst = null;
        for(Instrument inst : allInstruments) {
            if(inst.name.equals(underlying) &&
                    inst.instrument_type.equals(optionType) &&
                    inst.strike.equals(Integer.toString(strikePrice))) {
                if(expiry.equals("Today")) {
                    if(inst.expiry.before(now)) {
                        reqExpiry = inst.expiry;
                        reqInst = inst;
                    }
                } else {
                    if(inst.expiry.before(now)) {
                        continue;
                    }
                    if(expiry.equals("Weekly")) {
                        if(inst.expiry.before(reqExpiry)) {
                            reqExpiry = inst.expiry;
                            reqInst = inst;
                        }
                    } else if(expiry.equals("Monthly")){
                        if(inst.tradingsymbol.matches(".*(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC).*") &&
                                inst.expiry.before(reqExpiry)) {
                            reqExpiry = inst.expiry;
                            reqInst = inst;
                        }
                    } else return null;
                }
            }
        }
        return reqInst;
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
                logger.error("DEBUGG IT - Exiting leg {} of trade {} failed", leg.getSymbol(), tradeId);
                return false;
            }
        } else leg.setExitPrice(getOptionLTP(leg.getInsToken()));
        logger.info("Leg {} of trade {} successfully exited.", leg.getSymbol(), tradeId);
        updateTradeAfterLegExited(trade, leg);
        return true;
    }

    private double getLegDiff(LegItem leg) {
        double ltp = leg.getExitPrice() != null ? leg.getExitPrice() : getOptionLTP(leg.getInsToken());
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

    private void checkForSLAndTrail(TradeItem trade) {
        if(suppressSlCheck.get()) {
            logger.warn("Skipping SL check, as some manual Kite order was placed.");
            return;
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
        if(activeTrades.isEmpty()) {
            return;
        }
        if (!isLtpUpdating.compareAndSet(false, true)) {
            logger.info("Ltp is already updating, skipping");
            return;
        }
        // Run thread pool logic for trades
        try {
            List<TradeItem> trades = new ArrayList<>(activeTrades.values());
            ExecutorService executor = Executors.newFixedThreadPool(Math.min(trades.size(), 10));
            for (TradeItem trade : trades) {
                executor.submit(() -> {
                    if(StrategyUtil.isDevEnv(activeProfile)) {
                        ServerTradeDto dto = convertToDto(trade);
                        webSocketPublisher.sendTradeUpdate(dto);
                    }
                    checkForSLAndTrail(trade);
                });
            }
            executor.shutdown();
            boolean finished = executor.awaitTermination(10, TimeUnit.SECONDS);
            if (!finished) {
                logger.error("LTP update tasks did not finish within timeout.");
                // allow future calls by resetting manually here and skipping `finally`
                isLtpUpdating.set(false);
            }
        } catch (Exception ex) {
            logger.error("onLtpUpdate failed - {}", ex.getMessage());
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
            suppressSlCheck.set(true);
            // only for orders placed manually on kite app
            List<TradeItem> trades = new ArrayList<>(activeTrades.values());
            for(TradeItem trade : trades) {
                boolean done = false;
                for(LegItem leg : trade.getLegs()) {
                    if(leg.getExitPrice() != null) continue;
                    if(order.tradingSymbol.equalsIgnoreCase(leg.getSymbol())) {
                        if((order.transactionType.equals("BUY") && leg.getBuysell().equals("SELL")) ||
                                (order.transactionType.equals("SELL") && leg.getBuysell().equals("BUY"))) {
                            // this was the exit of the leg, just update the db
                            logger.info("Leg {} of trade {} manually exited on the Kite app, updated the DB.", leg.getSymbol(), trade.getTradeId());
                            updateTradeAfterLegExited(trade, leg);
                            done = true;
                            break;
                        }
                    }
                }
                if(done) break;
            }
            suppressSlCheck.set(false);
        }
    }

    public List<ServerTradeDto> getAllTrades() {
        if(activeTrades.isEmpty()) {
            activeTrades.clear();
            List<TradeItem> trades = dynamoDbService.getAllTrades();
            for (TradeItem trade : trades) {
                activeTrades.put(trade.getTradeId(), trade);
            }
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
