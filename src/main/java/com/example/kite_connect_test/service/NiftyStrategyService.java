package com.example.kite_connect_test.service;

import com.example.kite_connect_test.momentum.KiteMomentumBroker;
import com.example.kite_connect_test.config.AppConstants;
import com.example.kite_connect_test.dto.*;
import com.example.kite_connect_test.model.CandleOHLC;
import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.model.TradingSignal;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.example.kite_connect_test.util.StrategyUtil;
import com.example.kite_connect_test.websocket.publisher.LiveIndexQuoteWebSocketPublisher;
import com.example.kite_connect_test.websocket.publisher.TradePnlWebSocketPublisher;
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
import java.time.LocalTime;
import java.time.ZoneId;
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
    private final Map<String, String> tradeIdToSlOrderIdMap = new ConcurrentHashMap<>();
    private final Set<TradeItem> pendingOrders = new HashSet<>();
    private final Map<Long, String> tokenToSymbol = new HashMap<>();
    private final Map<String, Long> symbolToToken = new HashMap<>();
    private final Set<Instrument> allFnoInstruments = new HashSet<>();
    private final Set<Instrument> allStocksInstruments = new HashSet<>();
    private final Set<Instrument> fnoStocksInsts = new HashSet<>();
    private final Map<String, List<Instrument>> nameToOptions = new HashMap<>();
    private final Map<String, Instrument> stockToCircuitOption = new HashMap<>();
    private final Set<String> fnoStockTwoPDone = new HashSet<>();
    private final Set<String> fnoStockThreePDone = new HashSet<>();
    private final Set<String> fnoStockTaken = new HashSet<>();
    private final Set<Instrument> pendingNumericalOptionInsts = new HashSet<>();
    private final AtomicBoolean isLtpUpdating = new AtomicBoolean(false);
    private final AtomicBoolean suppressSlCheck = new AtomicBoolean(false);
    private boolean numericalDataInitialized = false;
    private boolean emaCrossoverInitialized = false;
    private boolean stopBnfStraddle = true;
    private boolean indicesSubscribed = false;

    Set<String> liquidFnoStocksSet = new HashSet<>(Arrays.asList(
            "ADANIENSOL", "ADANIENT", "ADANIGREEN", "ADANIPORTS",
            "ABCAPITAL", "ANGELONE", "APOLLOHOSP", "BSE",
            "BAJAJ-AUTO", "BAJFINANCE", "BAJFINSERV", "BHARATFORGE",
            "BRITANNIA", "CDSL", "CGPOWER", "CHOLAFIN",
            "CIPLA", "COFORGE", "CAMS", "CONCOR",
            "CUMMINSIND", "CYIENT", "DLF", "DIVISLAB",
            "DIXON", "DRREDDY", "EICHERMOT", "ETERNAL",
            "EXIDEIND", "GLENMARK", "GODREJPROP", "GRASIM",
            "HCLTECH", "HDFCAMC", "HDFCLIFE", "HAVELLS",
            "HEROMOTOCO", "HINDALCO", "HAL", "INDHOTEL",
            "INDUSTOWER", "INDUSINDBK", "INFY", "INDIGO",
            "JSWENERGY", "JSWSTEEL", "JINDALSTEL", "JIOFIN",
            "KPITTECH", "KALYANKJIL", "KAYNES", "LTF",
            "LTIM", "LT", "LAURUSLABS", "LUPIN",
            "MCX", "M&M", "MANAPPURAM", "MARUTI",
            "MAZAGON", "MOTHERSON", "MPHASIS", "MUTHOOTFIN",
            "NATIONALUM", "NESTLEIND", "NYKAA", "PAYTM",
            "POLICYBZR", "PGEL", "PNBHOUSING", "PERSISTENT",
            "POLYCAB", "PFC", "POWERGRID", "RBLBANK", "RVNL",
            "RELIANCE", "SBILIFE", "SRF", "SHRIRAMFIN",
            "SIEMENS", "SONACOMS", "SUNPHARMA", "TVSMOTOR",
            "TCS", "TATACONSUM", "TATAELXSI", "TATAMOTORS",
            "TATAPOWER", "TECHM", "TITAGARH", "TITAN",
            "TRENT", "UNOMINDA", "UPL", "ULTRACEMCO", "VBL",
            "VOLTAS", "WIPRO"
    ));

    private static final Logger logger = LoggerFactory.getLogger(NiftyStrategyService.class);

    @Autowired
    private CandleService candleService;
    @Autowired
    private DynamoDbService dynamoDbService;
    @Autowired
    private TradeWebSocketPublisher tradeWebSocketPublisher;
    @Autowired
    private TradePnlWebSocketPublisher tradePnlWebSocketPublisher;
    @Autowired
    private LiveIndexQuoteWebSocketPublisher liveIndexQuoteWebSocketPublisher;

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
                    if(liquidFnoStocksSet.contains(inst.tradingsymbol) && "NSE".equals(inst.exchange)) {
                        fnoStocksInsts.add(inst);
                    }
                    tokenToSymbol.put(inst.getInstrument_token(), StrategyUtil.getInstrumentKey(inst));
                    symbolToToken.put(StrategyUtil.getInstrumentKey(inst), inst.instrument_token);
                }
                return; // success, exit method
            } catch (IOException | KiteException e) {
                logger.error("Unable to add all instruments, attempt no. {} ", attempt, e);
                if (attempt == maxRetries) {
                    logger.error("All retries failed to add all instruments. ", e);
                    allFnoInstruments.clear();
                } else {
                    StrategyUtil.sleepForNms(delayMs);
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
            logger.error("Unable to set request/access token. ", e);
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
            logger.error("Unable to set request/access token. ", e);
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
        tradeWebSocketPublisher.sendTradeUpdate(serverTradeDto);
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
        OrderParams legOrder = StrategyUtil.mapLegToEntryOrderParams(leg, tradeItem.getIntraday(), isExiting);
        Order response = kiteConnect.placeOrder(legOrder, Constants.VARIETY_REGULAR);
        boolean placed = false;
        StrategyUtil.sleepForNms(50);
        for (int rep = 0; rep < (isExiting ? 500 : 10); rep++) { // if exiting, try for 100 seconds otherwise 2 seconds
            List<Order> history;
            try {
                history = kiteConnect.getOrderHistory(response.orderId);
            } catch(KiteException e) {
                logger.warn("Some exception thrown while calling getOrderHistory, retrying after a delay of 50ms.");
                StrategyUtil.sleepForNms(50);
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
            StrategyUtil.sleepForNms(200); // wait 0.2 sec before retry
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
            logger.error("Error executing the last leg. Trade {} not completed, exiting executed legs. ", tradeItem.getTradeId(), e);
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
            trade.setStraddle(request.isStraddle());
            trade.setStrangle(request.isStrangle());
            trade.setReal(request.isReal());
            trade.setTakeProfitRupees(request.getTakeProfitRupees());
            if(request.getStopLossRupees() != null) {
                trade.setInitialSLRupees(-request.getStopLossRupees());
                trade.setStopLossRupees(-request.getStopLossRupees());
            }
            trade.setTrailProfitRupees(request.getTrailProfitRupees());
            trade.setTrailSlRupees(request.getTrailSlRupees());
            ArrayList<Long> straddleTokens = new ArrayList<>();
            List<LegItem> legItems = new ArrayList<>();
            for (ClientLegDto legDto : request.getLegs()) {
                String expiry = legDto.getExpiryType();
                Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
                if (instrument == null) {
                    logger.error("Invalid leg selection {} for trade: {}", legDto.getSpotPrice(), trade.getTradeId());
                    return false;
                }
                long token = instrument.instrument_token;
                if(trade.getStraddle()) straddleTokens.add(token);
                LegItem leg = new LegItem();
                leg.setInsToken(token);
                leg.setSymbol(instrument.tradingsymbol);
                leg.setExchange(instrument.exchange);
                leg.setQty(legDto.getQuantity());
                leg.setBuysell(legDto.getPosition());
                if(legDto.getStopLossRupees() != null) leg.setStopLossRupees(-legDto.getStopLossRupees());
                legItems.add(leg);
            }
            trade.setLegs(legItems);
            tickerManager.subscribeTokenQuote(straddleTokens, false);
            if (!executeTrade(trade)) throw new Exception();
            return true;
        } catch (Exception | KiteException e) {
            logger.error("Failed to execute the trade ", e);
            return false;
        }
    }

    private List<Instrument> getInstsForDeterminingAtm(String underlying, double spot, int strikeDiff, String optionType) throws Exception {
        int atmStrike = (int) (Math.round(spot / strikeDiff) * strikeDiff);
        List<Instrument> insts = new ArrayList<>();
        for(int i=atmStrike-10*strikeDiff;i<=atmStrike+10*strikeDiff;i+=strikeDiff) {
            Instrument inst = getInstrument(underlying, i, optionType, "Today"); // or NIFTY
            if(inst == null) throw new Exception();
            insts.add(inst);
        }
        return insts;
    }

//    @Scheduled(cron = "0 45 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void executeStrategy() {
        try {
            if(stopBnfStraddle) {
                return;
            }
            kiteConnect.getProfile();
            double spot = StrategyUtil.getSpotPrice("NSE:NIFTY BANK", kiteConnect); // or NSE:NIFTY 50
            int lots = 1;
            List<Instrument> ceInsts = getInstsForDeterminingAtm("BANKNIFTY", spot, 100, "CE"); // or NIFTY
            ArrayList<Long> ceToks = new ArrayList<>();
            for(Instrument inst : ceInsts) {
                ceToks.add(inst.instrument_token);
            }
            List<Instrument> peInsts = getInstsForDeterminingAtm("BANKNIFTY", spot, 100, "PE"); // or NIFTY
            ArrayList<Long> peToks = new ArrayList<>();
            for(Instrument inst : peInsts) {
                peToks.add(inst.instrument_token);
            }
            int atmIndex = StrategyUtil.getAtmStrikeIndex(ceToks, peToks, tickerManager);
            if(atmIndex < 0 || atmIndex > ceInsts.size()) {
                logger.warn("Couldn't find proper atm strike to sell straddle.");
                throw new Exception();
            }
            TradeItem trade = new TradeItem();
            trade.setTradeId("straddle BANKNIFTY");
            trade.setIntraday(true);
            trade.setReal(true);
            trade.setStraddle(true);
            trade.setStrangle(false);
            trade.setInitialSLRupees(-950.0 * lots);
            trade.setStopLossRupees(-950.0 * lots); // max loss
            trade.setTakeProfitRupees(1000.0 * lots);
            trade.setTrailProfitRupees(700.0 * lots);
            trade.setTrailSlRupees(0.0);
            List<LegItem> legs = new ArrayList<>();
            Instrument ce = ceInsts.get(atmIndex);
            long cetoken = ce.instrument_token;
            Instrument pe = peInsts.get(atmIndex);
            long petoken = pe.instrument_token;
            LegItem ceLeg = new LegItem();
            ceLeg.setInsToken(cetoken);
            ceLeg.setSymbol(ce.tradingsymbol);
            ceLeg.setExchange("NFO");
            ceLeg.setQty(AppConstants.BANKNIFTY_LOT_SIZE * lots);
            ceLeg.setBuysell("SELL");
            legs.add(ceLeg);

            LegItem peLeg = new LegItem();
            peLeg.setInsToken(petoken);
            peLeg.setSymbol(pe.tradingsymbol);
            peLeg.setExchange("NFO");
            peLeg.setQty(AppConstants.BANKNIFTY_LOT_SIZE * lots);
            peLeg.setBuysell("SELL");
            legs.add(peLeg);

            trade.setLegs(legs);
            ArrayList<Long> toks = new ArrayList<>();
            toks.add(ce.instrument_token);
            toks.add(pe.instrument_token);
            tickerManager.subscribeTokenQuote(toks, false);
            if(!executeTrade(trade)) throw new Exception();
        } catch (Exception | KiteException e) {
            logger.error("Unable to sell automatic atm straddle. ", e);
        }
    }

    @Scheduled(cron = "1 * 10-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void monitorStraddleExit() {
        List<TradeItem> trades = new ArrayList<>(activeTrades.values());
        for (TradeItem trade : trades) {
            if (trade.getStraddle()) {
                int delta = 0;
                double avgSum = 0, ltpSum = 0;
                for (LegItem leg : trade.getLegs()) {
                    avgSum += tickerManager.getAvg(leg.getInsToken());
                    ltpSum += tickerManager.getLtp(leg.getInsToken());
                    if(leg.getSymbol().contains("BANKNIFTY") || leg.getSymbol().contains("BANKEX")) delta = 10;
                    else if(leg.getSymbol().contains("NIFTY")) delta = 4;
                    else if(leg.getSymbol().contains("SENSEX")) delta = 15;
                    else if(leg.getSymbol().contains("MIDCPNIFTY")) delta = 3;
                }
                if(avgSum < 1) {
                    logger.warn("AVG sum is {} for the trade {}, ignoring the avg sum check", avgSum, trade.getTradeId());
                    continue;
                }
                if(ltpSum > avgSum + delta) {
                    logger.info("LTP sum {} for the straddle trade {} has crossed above the AVG: {} + delta: {} -> sum of {}. Hence exiting it.", ltpSum, trade.getTradeId(), avgSum, delta, avgSum + delta);
                    exitTrade(trade);
                }
            }
        }
    }

    public void dontExecuteBnfStraddle() {
        logger.info("Will not execute Bnf Straddle today.");
        stopBnfStraddle = true;
    }

    public boolean isBnfStraddleStopped() {
        return stopBnfStraddle;
    }

    // scheduled exit: at 3:15PM on weekdays, square off all active intraday trades.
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
        try {
            List<Order> orders = kiteConnect.getOrders();
            for (Order order : orders) {
                // Only cancel orders that are OPEN / PENDING, and leave the momentum strategy's orders alone
                if (cancelAtSquareOff(order)) {
                    try {
                        kiteConnect.cancelOrder(order.orderId, order.orderVariety);
                        logger.info("Cancelled order: {}", order.orderId);
                    } catch (KiteException | IOException e) {
                        logger.error("Failed to cancel open order: {} -> ", order.orderId, e);
                    }
                }
            }
        } catch (KiteException | IOException e) {
            logger.error("Error fetching all the orders: ", e);
        }
    }

    /** The 3:15 PM square-off cancels open orders, except the momentum strategy's, which keeps its own stops until 3:20 PM. */
    static boolean cancelAtSquareOff(Order order) {
        return StrategyUtil.isOrderOpen(order.status) && !KiteMomentumBroker.TAG.equalsIgnoreCase(order.tag);
    }

        private double getInstLTP(long token) {
        tickerManager.subscribeTokenQuote(new ArrayList<>(List.of(token)), true);
        for (int i = 0; i < 5; i++) { // Retry for ~500ms max
            double ltp = tickerManager.getLtp(token);
            if (ltp > 0) return ltp;
            StrategyUtil.sleepForNms(100); // Wait for tick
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

    private void cancelOpenSLOrders(TradeItem trade) {
        String tradeId = trade.getTradeId();
        try {
            if(!tradeIdToSlOrderIdMap.containsKey(tradeId)) {
                return;
            }
            String slOrderId = tradeIdToSlOrderIdMap.get(tradeId);
            List<Order> history = kiteConnect.getOrderHistory(slOrderId);
            StrategyUtil.sleepForNms(50);
            Order last = history.get(history.size() - 1);
            if(StrategyUtil.isOrderOpen(last.status)) {
                logger.info("SL order for the trade {} is still pending/open, cancelling...", tradeId);
                kiteConnect.cancelOrder(last.orderId, last.orderVariety);
                StrategyUtil.sleepForNms(100);
            }
        } catch (Exception | KiteException e) {
            logger.error("Error cancelling the SL order for trade {}", tradeId);
        }
    }

    private void setMaxLossProfit(TradeItem trade) {
        double pnl = calculateTradePnl(trade);
        trade.setMaxLoss(Math.min(trade.getMaxLoss(), pnl));
        trade.setMaxProfit(Math.max(trade.getMaxProfit(), pnl));
    }

    public boolean exitAllTrades() {
        boolean bad = false;
        for(TradeItem trade : activeTrades.values()) {
            if (!exitTrade(trade)) {
                logger.error("Failed to exit the trade {}.", trade.getTradeId());
                bad = true;
            }
        }
        return !bad;
    }

    public boolean exitAllTrades(Set<String> tradeIds) {
        boolean bad = false;
        for (String id : tradeIds) {
            if (!exitTrade(id)) {
                logger.error("Failed to exit the trade {}.", id);
                bad = true;
            }
        }
        return !bad;
    }

    public boolean exitTrade(String tradeId) {
        TradeItem trade = activeTrades.get(tradeId);
        return exitTrade(trade);
    }

    private boolean exitTrade(TradeItem trade) {
        if(trade.getExitTimestamp() != null) {
            logger.info("Trade {} already exited, skipping", trade.getTradeId());
            return true;
        }
        cancelOpenSLOrders(trade);
        List<LegItem> tradeLegs = trade.getLegs();
        boolean bad = false;
        for (int i=0;i<tradeLegs.size();i++) {
            // first exit sold legs to avoid any margin problems
            if(trade.getExitTimestamp() != null) break;
            if(tradeLegs.get(i).getBuysell().equalsIgnoreCase("SELL")) {
                if(!exitLeg(trade.getTradeId(), i)) {
                    bad = true;
                    break;
                }
            }
        }
        if(!bad) {
            for (int i = 0; i < tradeLegs.size(); i++) {
                // then exit bought legs
                if (trade.getExitTimestamp() != null) break;
                if (tradeLegs.get(i).getBuysell().equalsIgnoreCase("BUY")) {
                    if(!exitLeg(trade.getTradeId(), i)) {
                        bad = true;
                        break;
                    }
                }
            }
        }
        if(bad) {
            logger.error("Trade {} could not be exited completely as one of its legs could not be exited.", trade.getTradeId());
            return false;
        }
        setMaxLossProfit(trade);
        saveTrade(trade);
        activeTrades.remove(trade.getTradeId());
        return true;
    }

    public void exitLegOfStrangleTrade(TradeItem trade) {
        String tradeId = trade.getTradeId();
        List<LegItem> tradeLegs = trade.getLegs();
        double maxLoss = 1000000000;
        int ind = -1;
        for(int i=0;i<tradeLegs.size();i++) {
            LegItem leg = tradeLegs.get(i);
            if(leg.getExitPrice() != null) continue;
            double legPnl = calculateLegPnl(leg);
            if(legPnl < maxLoss) {
                ind = i;
                maxLoss = legPnl;
            }
            maxLoss = Math.min(maxLoss, legPnl);
        }
        if(ind == -1) {
            logger.error("There is no active leg of the strangle trade {}, impossible DEBUGG", tradeId);
            return;
        }
        double newSL = calculateTradePnl(trade) + trade.getInitialSLRupees() * 0.6;
        trade.setStopLossRupees(newSL);
        exitLeg(tradeId, ind);
        logger.info("Exited a leg for the strangle trade {} after revising the stoploss to: {}", tradeId, trade.getStopLossRupees());
    }

    public boolean updateTradeFields(String tradeId, ClientTradeUpdateDto payload) {
        TradeItem trade = activeTrades.get(tradeId);
        if(trade == null) {
            logger.warn("Requested to update trade {} fields, but the trade is not running.", tradeId);
            return false;
        }
        trade.setStraddle(payload.getStraddle());
        trade.setStrangle(payload.getStrangle());
        trade.setTakeProfitRupees(payload.getTakeProfitRupees());
        if(trade.getInitialSLRupees() == null || trade.getInitialSLRupees().equals(trade.getStopLossRupees()))
            trade.setInitialSLRupees(payload.getStopLossRupees());
        trade.setStopLossRupees(payload.getStopLossRupees());
        trade.setTrailProfitRupees(payload.getTrailProfitRupees());
        trade.setTrailSlRupees(payload.getTrailSlRupees());
        logger.info("Updated trade {} field values manually set by the user.", tradeId);
        saveTrade(trade);
        return true;
    }

    public boolean deleteTrade(String tradeId) {
        TradeItem trade = activeTrades.get(tradeId);
        if(trade == null) {
            logger.error("Trade {} does not exist. Unable to remove from the DB. DEBUGGGG", tradeId);
            return false;
        }
        boolean deleted = dynamoDbService.deleteTrade(tradeId);
        if(deleted) {
            ArrayList<Long> unsubToks = new ArrayList<>();
            for (LegItem leg : trade.getLegs()) {
                if (leg.getExitPrice() == null) {
                    unsubToks.add(leg.getInsToken());
                }
            }
            tickerManager.unsubscribeToken(unsubToks, true);
            activeTrades.remove(tradeId);
            logger.info("Trade {} successfully deleted and removed from the DB.", tradeId);
        }
        return deleted;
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
        tickerManager.unsubscribeToken(leg.getInsToken(), true);
        saveTrade(trade);
        if(!open) {
            activeTrades.remove(trade.getTradeId());
            emaSupertrendStrategy.removeTradeIfItsAnEmaTrade(trade.getTradeId());
            logger.info("Trade {} is completely exited", trade.getTradeId());
        }
    }

    public boolean exitLeg(String tradeId, int legIndex) {
        TradeItem trade = activeTrades.get(tradeId);
        List<LegItem> legs = trade.getLegs();
        LegItem leg = legs.get(legIndex);
        if(leg.getExitPrice() != null) {
            logger.info("Leg {} of trade {} already exited, skipping.", leg.getSymbol(), tradeId);
            return true;
        }
        if(trade.getReal()) {
            try {
                placeRealLegOrder(trade, leg, true);
            } catch (Exception | KiteException e) {
                // ideally should not happen
                logger.error("DEBUGG IT - Exiting leg {} of trade {} failed ", leg.getSymbol(), tradeId, e);
                return false;
            }
            if(leg.getEntryPrice() == null) return true;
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
        setMaxLossProfit(trade);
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
                logger.info("Leg pnl is: {}, stoploss of Rs. {} hit for the leg {}, trade {}", legPnl, leg.getStopLossRupees(), leg.getSymbol(), trade.getTradeId());
                exitLeg(trade.getTradeId(), i);
                shouldSaveTrade = false; // trailing thing would also get update in db here
            }
        }
        if(trade.getStopLossRupees() != null && totalPnl <= trade.getStopLossRupees()) {
            logger.info("Trade pnl is: {}, stoploss of Rs. {} hit for the trade {}", totalPnl, trade.getStopLossRupees(), trade.getTradeId());
            if(trade.getStrangle()) {
                exitLegOfStrangleTrade(trade);
            } else {
                exitTrade(trade);
            }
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
                        ServerTradePnlDto dto = convertToPnlDto(trade);
                        tradePnlWebSocketPublisher.sendTradePnlUpdate(dto);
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
            logger.error("onLtpUpdate failed ", e);
            isLtpUpdating.set(false); // ensure it resets even on exception
        } finally {
            // only reset if it wasn't already reset on timeout/exception
            if (isLtpUpdating.get()) {
                isLtpUpdating.set(false);
            }
        }
    }

    private void cancelBuyOrderOfSoldStockOption(Order placedOrder) {
        String symbol = placedOrder.tradingSymbol;
        try {
            List<Order> orders = kiteConnect.getOrders();
            for (Order order : orders) {
                if (!StrategyUtil.isOrderOpen(order.status)) continue;
                if(order.tradingSymbol.equals(symbol) &&
                        order.transactionType.equals(placedOrder.transactionType) &&
                        order.exchange.equals(placedOrder.exchange) &&
                        order.product.equals(placedOrder.product) &&
                        order.pendingQuantity.equals(placedOrder.filledQuantity)) {
                    logger.info("Cancelling open buy limit order of sold stock option {}", symbol);
                    try {
                        kiteConnect.cancelOrder(order.orderId, order.orderVariety);
                    } catch (KiteException | IOException e) {
                        logger.error("Failed to cancel open order: {} -> ", order.orderId, e);
                        return;
                    }
                }
            }
        } catch (Exception | KiteException e) {
            logger.error("Failed to fetch orders before cancelling sold stock option's buy order. ", e);
            return;
        }
        logger.info("Buy limit order for the symbol {} is now cancelled.", symbol);
    }

    @Override
    public void onOrderUpdate(Order order) {
        if("algoOrder".equalsIgnoreCase(order.tag) || KiteMomentumBroker.TAG.equalsIgnoreCase(order.tag)) return;
        Set<String> slOrderIds = new HashSet<>(tradeIdToSlOrderIdMap.values());
        if("COMPLETE".equalsIgnoreCase(order.status)) {
            logger.info("Manual order placed on Kite, suppressing automatic SL checks");
            suppressSlCheck.set(true);
            // only for orders placed manually on kite app
            if(StrategyUtil.isStockSellOption(order.tradingSymbol, order.exchange) && order.transactionType.equals("BUY")) {
                // if a sold stock option is being manually bought back, cancel its buy limit order
                logger.info("Detected a manual buy back of the sold stock option {}", order.tradingSymbol);
                cancelBuyOrderOfSoldStockOption(order);
            } else {
                boolean isSlOrder = slOrderIds.contains(order.orderId);
                if (isSlOrder) logger.info("Kite order id: {} is an SL order", order.orderId);
                List<TradeItem> trades = new ArrayList<>(activeTrades.values());
                for (TradeItem trade : trades) {
                    if (!trade.getReal()) continue;
                    if (trade.getExitTimestamp() != null) continue;
                    String tradeId = trade.getTradeId();
                    if (!isSlOrder ||
                            (tradeIdToSlOrderIdMap.containsKey(tradeId) &&
                                    tradeIdToSlOrderIdMap.get(tradeId).equals(order.orderId))) {
                        boolean done = false;
                        for (LegItem leg : trade.getLegs()) {
                            if (leg.getExitPrice() != null) continue;
                            if (order.tradingSymbol.equalsIgnoreCase(leg.getSymbol())) {
                                if ((order.transactionType.equals("BUY") && leg.getBuysell().equals("SELL")) ||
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
                        if (done) {
                            if (isSlOrder) {
                                logger.info("SL order id {} executed. No more open SL orders for the trade {} now.", order.orderId, tradeId);
                                tradeIdToSlOrderIdMap.remove(tradeId);
                            }
                            break;
                        }
                    }
                }
            }
            suppressSlCheck.set(false);
            logger.info("Manual order placed on Kite completed, turning on automatic SL checks again");
        } else if("CANCELLED".equalsIgnoreCase(order.status)) {
            String orderId = order.orderId;
            if(slOrderIds.contains(orderId)) {
                for (Map.Entry<String, String> entry : tradeIdToSlOrderIdMap.entrySet()) {
                    if (entry.getValue().equals(orderId)) {
                        logger.info("SL order id {} which was for the trade {} is now cancelled.", orderId, entry.getKey());
                        tradeIdToSlOrderIdMap.remove(entry.getKey());
                        break;
                    }
                }
            }
        }
    }

    public void emaSellTradeOnPaper() {
        logger.info("Will trade EMA sell on paper today.");
        emaSupertrendStrategy.setEmaSellOnPaper();
    }

    public boolean isEmaSellOnPaper() {
        return emaSupertrendStrategy.getEmaSellOnPaper();
    }

    @Override
    public void initEmaCrossoverData() {
        emaSupertrendStrategy.initialize(symbolToToken.get("NSE:NIFTY 50"), kiteConnect);
        logger.info("Initialized ema crossover strategy data points.");
        emaCrossoverInitialized = true;
    }

    @Override
    public void subscribeIndices() {
        ArrayList<Long> tokens = new ArrayList<>();
        tokens.add(symbolToToken.get("NSE:NIFTY 50"));
        tokens.add(symbolToToken.get("NSE:NIFTY BANK"));
        tokens.add(symbolToToken.get("NSE:NIFTY MID SELECT"));
        tokens.add(symbolToToken.get("BSE:SENSEX"));
        tokens.add(symbolToToken.get("BSE:BANKEX"));
        tickerManager.subscribeToken(tokens);
        indicesSubscribed = true;
    }

    @Override
    public void placeBuyOrdersForSoldStockOptions() {
        if(StrategyUtil.isDevEnv(activeProfile)) {
            return;
        }
        try {
            List<Position> positions = kiteConnect.getPositions().get("net");
            for(Position pos : positions) {
                String tradingSymbol = pos.tradingSymbol;
                String exchange = pos.exchange;
                int netQty = pos.netQuantity;
                if(!StrategyUtil.isStockSellOption(tradingSymbol, exchange)) continue;
                if(netQty >= 0) continue; // = 0 to take care already exited trades (where buy qty == sell qty)
                String orderId = StrategyUtil.placeRealLimitOrder(exchange, tradingSymbol,
                        true, pos.product.equals("MIS"), 0.15, Math.abs(netQty), kiteConnect);
                if(!orderId.isEmpty()) {
                    logger.info("Successfully placed buy limit order for the trade {}.", tradingSymbol);
                }
            }
        } catch (Exception | KiteException e) {
            logger.error("Unable to fetch live positions. ", e);
        }
    }

    @Scheduled(cron = "*/1 15-59 9 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "*/1 * 10-14 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "*/1 0-30 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void liveUpdateIndexPrices() {
        if(!indicesSubscribed) {
            return;
        }
        Map<String, Double> indexPrice = new HashMap<>();
        indexPrice.put("NIFTY 50", tickerManager.getLtp(symbolToToken.get("NSE:NIFTY 50")));
        indexPrice.put("BANKNIFTY", tickerManager.getLtp(symbolToToken.get("NSE:NIFTY BANK")));
        indexPrice.put("MIDCPNIFTY", tickerManager.getLtp(symbolToToken.get("NSE:NIFTY MID SELECT")));
        indexPrice.put("SENSEX", tickerManager.getLtp(symbolToToken.get("BSE:SENSEX")));
        indexPrice.put("BANKEX", tickerManager.getLtp(symbolToToken.get("BSE:BANKEX")));
        liveIndexQuoteWebSocketPublisher.publishIndexPrice(indexPrice);
    }

    // 9:20 to 14:30 - can enter new trades
    // and till 15:15 - can exit old trades
    @Scheduled(cron = "2 20-59/5 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "2 0/5 10-15 * * *", zone = "Asia/Kolkata")
    public void executeEmaCrossoverOrder() {
        if(!emaCrossoverInitialized) {
            return;
        }
        try {
            LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
            LocalTime lastEntryTime = LocalTime.of(14, 31);
            boolean allowNewEntries = now.isBefore(lastEntryTime);
            String niftyKey = "NSE:NIFTY 50";
            HistoricalData hist = StrategyUtil.getPreviousCandle(kiteConnect, symbolToToken.get(niftyKey), 5, 0, "5minute");
            emaSupertrendStrategy.addNewCandle(hist.dataArrayList.get(0));
            TradingSignal emaCross = emaSupertrendStrategy.emaCrossover();
            boolean isGreen = emaSupertrendStrategy.isSuperTrendGreen();
            if(emaCross != TradingSignal.NONE) {
                logger.info("EMA cross gave the signal to {}. SuperTrend is {}.", emaSupertrendStrategy.getEmaCrossoverType(emaCross), emaSupertrendStrategy.getSuperTrendSignal(isGreen));
            }
            List<TradeItem> newTrades = new ArrayList<>();
            if(allowNewEntries) { // only allow before 14:31
                if (emaCross.equals(TradingSignal.BUY) && isGreen) {
                    if (emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.SELL)) {
                        logger.info("Previously a SELL trade was placed, but now an upward crossover has been made. Exiting the previous trade, if not exited yet.");
                        Set<String> ids = emaSupertrendStrategy.getAllTradeIds();
                        if(!ids.isEmpty()) exitAllTrades(ids);
                        else logger.info("Previous EMA crossover trades have already been exited.");
                    }
                    newTrades = emaSupertrendStrategy.getEmaCrossTrades(emaCross, niftyKey, nameToOptions.get(StrategyUtil.removeExchange(niftyKey)), kiteConnect);
                } else if (emaCross.equals(TradingSignal.SELL) && !isGreen) {
                    if (emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.BUY)) {
                        logger.info("Previously a BUY trade was placed, but now a downward crossover has been made. Exiting the previous trade, if not exited yet.");
                        Set<String> ids = emaSupertrendStrategy.getAllTradeIds();
                        if(!ids.isEmpty()) exitAllTrades(ids);
                        else logger.info("Previous EMA crossover trades have already been exited.");
                    }
                    newTrades = emaSupertrendStrategy.getEmaCrossTrades(emaCross, niftyKey, nameToOptions.get(StrategyUtil.removeExchange(niftyKey)), kiteConnect);
                }
            } else if(!emaSupertrendStrategy.getAllTradeIds().isEmpty()) {
                // exit-only code, after 14:31
                if (emaCross.equals(TradingSignal.BUY) && isGreen) {
                    if (emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.SELL)) {
                        logger.info("EMA crossover has happened after the deadline, not placing any new orders and only exiting the previous trade, if not exited yet.");
                        Set<String> ids = emaSupertrendStrategy.getAllTradeIds();
                        if(!ids.isEmpty()) exitAllTrades(ids);
                        else logger.info("Previous EMA crossover trades have already been exited.");
                    }
                } else if (emaCross.equals(TradingSignal.SELL) && !isGreen) {
                    if (emaSupertrendStrategy.ongoingTradesType().equals(TradingSignal.BUY)) {
                        logger.info("EMA crossover has happened after the deadline, not placing any new orders and only exiting the previous trade, if not exited yet.");
                        Set<String> ids = emaSupertrendStrategy.getAllTradeIds();
                        if(!ids.isEmpty()) exitAllTrades(ids);
                        else logger.info("Previous EMA crossover trades have already been exited.");
                    }
                }
            }
            int failedCount = 0, newTotal = newTrades.size();
            if(newTotal > 0) {
                for (int i = 0; i < newTotal; i++) {
                    TradeItem newTrade = newTrades.get(i);
                    if (!executeTrade(newTrade)) {
                        failedCount++;
                    } else {
                        if(newTrade.getReal()) {
                            LegItem leg = newTrade.getLegs().get(0);
                            String slOrderId = StrategyUtil.placeRealSLOrder(leg, newTrade.getIntraday(), leg.getEntryPrice() + 31, kiteConnect);
                            if (!slOrderId.isEmpty()) {
                                tradeIdToSlOrderIdMap.put(newTrade.getTradeId(), slOrderId);
                                logger.info("EMA trade's SL order placed successfully.");
                            }
                        }
                    }
                }
                if (failedCount == newTotal) {
                    logger.warn("All ema trades did not get executed, resetting the values to take future trades properly.");
                    emaSupertrendStrategy.resetValues();
                } else {
                    logger.info("Ema trades placed successfully.");
                    emaSupertrendStrategy.successfulTradesExecution();
                }
            }
        } catch (IOException | KiteException e) {
            logger.error("Unable to fetch 5 minute candle for ema crossover strategy, can't place any orders related to this now.");
            emaCrossoverInitialized = false;
        }
    }

    @Override
    public void initNumericalStrategyData() {
        try {
            logger.info("Initializing numerical strategy data points.");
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
            // to reduce network calls, subscribe all at once
            ArrayList<Long> tokensToSubscribe = new ArrayList<>();
            Map<String, Quote> quotes = StrategyUtil.getQuote(keys, kiteConnect);
            for (String s : keys) {
                Instrument inst = keyToInst.get(s);
                double close = quotes.get(s).ohlc.close;
                double p2h = close * 1.02;
                double p2l = close * 0.98;
                double p3h = close * 1.03;
                double p3l = close * 0.97;
                double high = quotes.get(s).ohlc.high;
                double low = quotes.get(s).ohlc.low;
                if (high > p3h || low < p3l) {
                    // if stock already moved more than 3%, track only for circuit limits
                    logger.info("Stock {} already moved more than 3%, not tracking numerical. Just track for circuit limits", inst.tradingsymbol);
                    fnoStockTwoPDone.add(s);
                    fnoStockThreePDone.add(s);
                    fnoStockTaken.add(s);
                } else if (high > p2h || low < p2l) {
                    // 3% tracking
                    logger.info("Stock {} already moved more than 2%, tracking only for 3%", inst.tradingsymbol);
                    fnoStockTwoPDone.add(s);
                    fnoStockTaken.add(s);
                } else {
                    logger.info("Stock {} moved less than 2%, tracking for 2% and 3%", inst.tradingsymbol);
                }
                tokensToSubscribe.add(inst.instrument_token);
            }
            tickerManager.subscribeTokenQuote(tokensToSubscribe, true);
            numericalDataInitialized = true;
        } catch(Exception e) {
            logger.error("Error initializing numerical strategy data " , e);
        }
    }

    // 9:30 to 14:30
//    @Scheduled(cron = "1 30-59 9 * * *", zone = "Asia/Kolkata")
//    @Scheduled(cron = "1 * 10-13 * * *", zone = "Asia/Kolkata")
//    @Scheduled(cron = "1 0-30 14 * * *", zone = "Asia/Kolkata")
    public void executeNumericalStrategyTrades() {
        if (!numericalDataInitialized) {
            return;
        }
        List<Instrument> takeInsts = new ArrayList<>();
        ArrayList<Long> takeInstsToken = new ArrayList<>();
        for (Instrument inst : fnoStocksInsts) {
            String key = StrategyUtil.getInstrumentKey(inst);
            long token = inst.instrument_token;
            double close = tickerManager.getClosePrice(token);
            double high = tickerManager.getHighPrice(token);
            double low = tickerManager.getLowPrice(token);
            Instrument tradeInst = null;
            if (!fnoStockThreePDone.contains(key)) {
                if (high > close * 1.03) {
                    tradeInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), close * 1.03, "CE");
                    if(tradeInst == null) logger.warn("Trade instrument for option strategy of {} came out to be null. HLC = {}, {}, {}", key, high, low, close);
                } else if (low < close * 0.97) {
                    tradeInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), close * 0.97, "PE");
                    if(tradeInst == null) logger.warn("Trade instrument for option strategy of {} came out to be null. HLC = {}, {}, {}", key, high, low, close);
                }
                if (tradeInst != null) {
                    fnoStockTwoPDone.add(key);
                    fnoStockThreePDone.add(key);
                }
            }
            if (!fnoStockTwoPDone.contains(key)) {
                if (high > close * 1.02) {
                    tradeInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), close * 1.02, "CE");
                    if(tradeInst == null) logger.warn("Trade instrument for option strategy of {} came out to be null. HLC = {}, {}, {}", key, high, low, close);
                } else if (low < close * 0.98) {
                    tradeInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(inst.tradingsymbol)), close * 0.98, "PE");
                    if(tradeInst == null) logger.warn("Trade instrument for option strategy of {} came out to be null. HLC = {}, {}, {}", key, high, low, close);
                }
                if (tradeInst != null) {
                    fnoStockTwoPDone.add(key);
                }
            }
            if (tradeInst != null) {
                takeInsts.add(tradeInst);
                takeInstsToken.add(tradeInst.instrument_token);
                if (fnoStockTaken.contains(key)) continue;
                fnoStockTaken.add(key);
                String buysell;
                if (high > close * 1.02) buysell = "BUY";
                else if (low < close * 0.98) buysell = "SELL";
                else continue;
                int qty = (int) (50000 / high);
                double capital = ((buysell.equals("BUY") ? high : low) * qty);
                double slAmt = capital * 0.0075; // 0.75% SL
                double tpAmt = capital * 0.012; // 1.2% TP and trail
                TradeItem trade = new TradeItem();
                trade.setTradeId("stock_" + inst.tradingsymbol + "_" + StrategyUtil.generateShortUuid());
                trade.setIntraday(true);
                trade.setReal(false);
                trade.setStraddle(false);
                trade.setStrangle(false);
                trade.setInitialSLRupees(-slAmt);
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
                if (buysell.equals("BUY")) leg.setLimitPrice(high);
                else leg.setLimitPrice(low);
                logger.info("Stock {} is trading around 2% levels, placing a {} limit order at price {}.", inst.tradingsymbol, buysell, leg.getLimitPrice());
                legs.add(leg);
                trade.setLegs(legs);
                pendingOrders.add(trade);
            }
        }
        tickerManager.subscribeToken(takeInstsToken);
        int total = takeInsts.size();
        if(total > 0) {
            String[] keys = new String[total];
            int ind = 0;
            Map<String, Instrument> keyToInst = new HashMap<>();
            for (Instrument inst : takeInsts) {
                String key = StrategyUtil.getInstrumentKey(inst);
                keys[ind++] = key;
                keyToInst.put(key, inst);
            }
            Map<String, Quote> quotes;
            for(int i=0;i<5;i++) {
                try {
                    quotes = StrategyUtil.getQuote(keys, kiteConnect);
                    for (String s : keys) {
                        Instrument optionInst = keyToInst.get(s);
                        tickerManager.updateTokenQuoteInfo(optionInst.instrument_token, quotes.get(s));
                        pendingNumericalOptionInsts.add(optionInst);
                    }
                    break;
                } catch (Exception e) {
                    logger.error("Probably all quotes during numerical strategy execution could not be fetched, retry number {}", i + 1);
                    StrategyUtil.sleepForNms(1000);
                    if(i == 4) {
                        logger.error("All quotes during numerical strategy execution could not be fetched, DEBUGGGGGGGGGGG WHYYYY");
                    }
                }
            }
        }
        Set<Instrument> pendingNumericalCopy = new HashSet<>(pendingNumericalOptionInsts);
        for (Instrument tradeInst : pendingNumericalCopy) {
            double optionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
            if (optionHigh < 0.01) {
                logger.warn("Stock {} is trading around 2-3% levels, but the option {} high is: {}, probably tick has not arrived yet, skipping it in this run.", tradeInst.name, tradeInst.tradingsymbol, optionHigh);
                continue;
            }
            if (optionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                logger.warn("Stock {} is trading around 2-3% levels, and the option {} high is: {} same as ltp, will place a limit order 0.75% above the high.", tradeInst.name, tradeInst.tradingsymbol, optionHigh);
                optionHigh *= 1.0075;
            }
            pendingNumericalOptionInsts.remove(tradeInst);
            logger.info("Stock {} is trading around 2-3% levels, placing a limit order of option {} at {}", tradeInst.name, tradeInst.tradingsymbol, optionHigh);
            int lot = tradeInst.lot_size;
            double capital = optionHigh * lot;
            double tenPSl = capital * 0.1;
            double twentyPTp = capital * 0.2;
            TradeItem trade = new TradeItem();
            trade.setTradeId("option_" + tradeInst.tradingsymbol + "_" + StrategyUtil.generateShortUuid());
            trade.setIntraday(true);
            trade.setReal(false);
            trade.setStraddle(false);
            trade.setStrangle(false);
            trade.setInitialSLRupees(-tenPSl);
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
    }

    // 9:15 to 14:30
    @Scheduled(cron = "2 15-59 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "2 * 10-13 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "2 0-30 14 * * *", zone = "Asia/Kolkata")
    public void executeCircuitTrades() {
        for(Instrument inst : fnoStocksInsts) {
            String key = StrategyUtil.getInstrumentKey(inst);
            if(stockToCircuitOption.containsKey(key)) {
                Instrument tradeInst = stockToCircuitOption.get(key);
                double optionHigh = tickerManager.getHighPrice(tradeInst.instrument_token);
                if(optionHigh < 0.01) {
                    logger.warn("Stock {} is in circuit, but the option {} high is: {}, probably tick has not arrived yet.", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                    continue;
                }
                stockToCircuitOption.remove(key);
                CandleOHLC candle = candleService.getLastNSeconds(inst.instrument_token, 60);
                if(candle != null && candle.getLow() != candle.getHigh()) {
                    logger.info("Circuit has been opened for the stock {} before placing any orders, removing its circuit trade.", inst.tradingsymbol);
                    continue;
                }
                if(optionHigh == tickerManager.getLtp(tradeInst.instrument_token)) {
                    logger.warn("Stock {} is in circuit, and the option {} high is: {} same as ltp, will place a limit order 0.75% above the high.", inst.tradingsymbol, tradeInst.tradingsymbol, optionHigh);
                    optionHigh *= 1.0075;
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
                trade.setStraddle(false);
                trade.setStrangle(false);
                trade.setInitialSLRupees(-slAmt);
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
            }
        }
    }

    // 9:18 to 13:57
    @Scheduled(cron = "10 18-59/3 9 * * *", zone = "Asia/Kolkata")
    @Scheduled(cron = "10 0/3 10-13 * * *", zone = "Asia/Kolkata")
    public void runEvery3MinForCircuitStrategyExecution() {
        List<Instrument> takeInsts = new ArrayList<>();
        for (Instrument inst : fnoStocksInsts) {
            String key = StrategyUtil.getInstrumentKey(inst);
            if (stockToCircuitOption.containsKey(key)) {
                continue;
            }
            CandleOHLC candle = candleService.getLastNSeconds(inst.instrument_token, 180);
            if (candle != null && candle.getLow() == candle.getHigh() && candle.getLow() == candle.getOpen()) {
                takeInsts.add(inst);
            }
        }
        int total = takeInsts.size();
        if(total > 0) {
            String[] keys = new String[total];
            int ind = 0;
            Map<String, Instrument> keyToInst = new HashMap<>();
            for (Instrument inst : takeInsts) {
                String key = StrategyUtil.getInstrumentKey(inst);
                keys[ind++] = key;
                keyToInst.put(key, inst);
            }
            Map<String, Quote> quotes = new HashMap<>();
            for(int i=0;i<5;i++) {
                try {
                    quotes = StrategyUtil.getQuote(keys, kiteConnect);
                } catch (Exception e) {
                    logger.error("Probably all quotes could not be fetched during circuit strategy execution, retry number {}", i + 1);
                    StrategyUtil.sleepForNms(1000);
                    if(i == 4) {
                        logger.error("All quotes during circuit strategy execution could not be fetched, DEBUGGGGGGGGGGG WHYYYY");
                        return;
                    }
                }
            }
            ArrayList<Long> tokensToSubscribe = new ArrayList<>();
            for(String key : quotes.keySet()) {
                Quote q = quotes.get(key);
                if(q.lastPrice == q.upperCircuitLimit || q.lastPrice == q.lowerCircuitLimit) {
                    String optionType = q.lastPrice == q.upperCircuitLimit ? "CE" : "PE";
                    Instrument circuitInst = StrategyUtil.findSpecificInstrument(nameToOptions.get(StrategyUtil.removeExchange(key)), q.lastPrice, optionType);
                    tokensToSubscribe.add(circuitInst.instrument_token);
                    stockToCircuitOption.put(key, circuitInst);
                    logger.info("Stock {} is in circuit for the last 3 minutes, started tracking its option {}.", key, circuitInst.tradingsymbol);
                }
            }
            tickerManager.subscribeTokenQuote(tokensToSubscribe, true);
        }
    }

    public List<ServerTradeDto> getAllTrades() {
        if(activeTrades.isEmpty()) {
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
                calculateTradePnl(trade),
                trade.getReal(),
                trade.getStraddle(),
                trade.getStrangle(),
                trade.getTakeProfitRupees(),
                trade.getStopLossRupees(),
                trade.getTrailProfitRupees(),
                trade.getTrailSlRupees()
        );
    }

    public ServerTradePnlDto convertToPnlDto(TradeItem trade) {
        return new ServerTradePnlDto(trade.getTradeId(), calculateTradePnl(trade));
    }

    public ServerTradeDto getUpdatedTrade(String tradeId) {
        TradeItem trade;
        if(!activeTrades.containsKey(tradeId)) {
            trade = dynamoDbService.getTradeById(tradeId);
            if(trade == null) return null;
        } else trade = activeTrades.get(tradeId);
        return convertToDto(trade);
    }

    // Runs every day at 14:33:00
    @Scheduled(cron = "0 33 14 * * MON-FRI", zone = "Asia/Kolkata")
    public void clearPendingOrders() {
        pendingOrders.clear();
        logger.info("Cleared all the pending orders.");
    }

//    @Scheduled(cron = "0/15 15-59 9 * * MON-FRI", zone = "Asia/Kolkata")
//    @Scheduled(cron = "0/15 * 10-15 * * MON-FRI", zone = "Asia/Kolkata")
    private void candleSimulator() {
        for (Instrument inst : fnoStocksInsts) {
            CandleOHLC candle = candleService.getLastNSeconds(inst.instrument_token, 15);
            if (candle != null && candle.getHigh() == candle.getLow())
                logger.info("{} -> {}", inst.tradingsymbol, candle);
        }
    }

//    @Scheduled(cron = "0 42 14 * * MON-FRI", zone = "Asia/Kolkata")
//    private void candles() {
//        ArrayList<Long> tokensToSub = new ArrayList<>();
//        tokensToSub.add(symbolToToken.get("NSE:DIXON"));
//        tickerManager.subscribeTokenFull(tokensToSub);
//    }
//
//    @Scheduled(cron = "0 * * * * *", zone = "Asia/Kolkata")
//    public void runEvery30Seconds() {
//        List<TickerManager.KK> ticks = tickerManager.outputtime();
//        Map<Long, double[]> candles = new LinkedHashMap<>();
//
//        for (TickerManager.KK t : ticks) {
//
//            long ts = t.tickts.getTime();
//
//            // round down to 15 second bucket
//            long bucket = (ts / 15000) * 15000;
//
//            double[] ohlc = candles.get(bucket);
//
//            if (ohlc == null) {
//
//                // create new candle
//                ohlc = new double[4];
//                ohlc[0] = t.ltp; // open
//                ohlc[1] = t.ltp; // high
//                ohlc[2] = t.ltp; // low
//                ohlc[3] = t.ltp; // close
//
//                candles.put(bucket, ohlc);
//
//            } else {
//
//                // update existing candle
//                if (t.ltp > ohlc[1]) ohlc[1] = t.ltp;
//                if (t.ltp < ohlc[2]) ohlc[2] = t.ltp;
//                ohlc[3] = t.ltp; // close
//            }
//        }
//
//        // print candles
//        for (Map.Entry<Long,double[]> e : candles.entrySet()) {
//
//            long bucket = e.getKey();
//            double[] o = e.getValue();
//
//            System.out.println(
//                    new Date(bucket) +
//                            " O:" + o[0] +
//                            " H:" + o[1] +
//                            " L:" + o[2] +
//                            " C:" + o[3]
//            );
//        }
//    }
}
