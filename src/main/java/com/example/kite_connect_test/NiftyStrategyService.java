package com.example.kite_connect_test;

import com.example.kite_connect_test.dto.CustomTradeRequest;
import com.example.kite_connect_test.dto.LegDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

@Service
public class NiftyStrategyService implements TickListener {

    @Autowired
    private ObjectMapper objectMapper;

    private final KiteConnect kiteConnect;

    @Value("${kite.api.secret}")
    private String apiSecret;

    private String accessToken;

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(4);

    private final Map<String, Trade> activeTrades = new ConcurrentHashMap<>();
    private final List<Trade> closedTrades = new CopyOnWriteArrayList<>();

    // Main CSV log paths
    static final String TRADE_LOG = "trade_log.csv";
    static final String PNL_LOG = "pnl_log.csv";
    static final String ERROR_LOG = "error_log.txt";

    // Instruments snapshot (for finding options etc.)
    private final List<Instrument> allInstruments = new ArrayList<>();

//    @Autowired
    private final TickerManager tickerManager;

    public static String getTimestamp() {
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Autowired
    public NiftyStrategyService(KiteConnect kiteConnect, TickerManager tickerManager) throws IOException, KiteException {
        this.kiteConnect = kiteConnect;
        this.tickerManager = tickerManager;
        List<Instrument> nfoInstruments = kiteConnect.getInstruments("NFO");
        List<Instrument> bfoInstruments = kiteConnect.getInstruments("BFO");
        allInstruments.addAll(nfoInstruments);
        allInstruments.addAll(bfoInstruments);
        initializeLogFiles();
        tickerManager.addListener(this);
    }

    private void initializeLogFiles() {
        createFileWithHeader(TRADE_LOG, "Timestamp,TradeId,Action,Leg");
        createFileWithHeader(PNL_LOG, "Timestamp,TradeId,Total_PnL");
    }

    private void createFileWithHeader(String filename, String header) {
        try (PrintWriter writer = new PrintWriter(new FileWriter(filename, true))) {
            File f = new File(filename);
            if (f.length() == 0) {
                writer.println(header);
            }
        } catch (IOException e) {
            logError("Failed to initialize " + filename + ": " + e.getMessage());
        }
    }

    public void setAccessToken(String requestToken) throws Exception, KiteException {
        User user = kiteConnect.generateSession(requestToken, apiSecret);
        this.accessToken = user.accessToken;
        kiteConnect.setAccessToken(accessToken);
        tickerManager.init(kiteConnect);
    }

    public void executeCustomStrategy(CustomTradeRequest request) {
        executor.execute(() -> {
            try {
                String tradeId = UUID.randomUUID().toString();
                double niftySpot = request.getLegs().isEmpty() ? 0 : request.getLegs().get(0).getSpotPrice();
                int atmStrike = (int) (Math.round(niftySpot / 50.0) * 50);

                Trade trade = new Trade(tradeId, niftySpot, atmStrike);

                for (LegDto legDto : request.getLegs()) {
                    String expiry = legDto.getExpiryType();
                    Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
                    if (instrument == null) {
                        logError("Instrument not found: " + legDto);
                        trade.getLegs().clear();
                        break;
                    }

                    double entryPrice = getOptionLTP(instrument);
                    Leg leg = new Leg(instrument, entryPrice, legDto.getQuantity(), legDto.getPosition());
                    trade.addLeg(leg);
                    logTrade("ENTRY", leg, tradeId);
                }

                if (!trade.getLegs().isEmpty()) {
                    activeTrades.put(tradeId, trade);
                }
            } catch (Exception | KiteException e) {
                logError("Custom Strategy Error: " + e.getMessage());
            }
        });
    }

    // Sample scheduled entry: at 9:30AM on weekdays, start a new trade.
    @Scheduled(cron = "0 30 9 * * MON-FRI")
    public void executeStrategy() {
        executor.execute(() -> {
            try {
                double niftySpot = getNiftySpotPrice();
                int atmStrike = (int) (Math.round(niftySpot / 50) * 50);

                // Create new trade
                String tradeId = UUID.randomUUID().toString();
                Trade trade = new Trade(tradeId, niftySpot, atmStrike);

                // Add CE leg
                Instrument ce = getInstrument("NIFTY", atmStrike, "CE", "Weekly");
                // Add PE leg
                Instrument pe = getInstrument("NIFTY", atmStrike, "PE", "Weekly");
                if (ce != null && pe != null) {
                    double ceLtp = getOptionLTP(ce);
                    Leg ceLeg = new Leg(ce, ceLtp, 75, "SELL");
                    trade.addLeg(ceLeg);
                    logTrade("ENTRY", ceLeg, tradeId);
                    double peLtp = getOptionLTP(pe);
                    Leg peLeg = new Leg(pe, peLtp, 75, "SELL");
                    trade.addLeg(peLeg);
                    logTrade("ENTRY", peLeg, tradeId);
                }

                if (!trade.legs.isEmpty()) {
                    activeTrades.put(tradeId, trade);
                }
            } catch (Exception | KiteException e) {
                logError("Strategy Entry Error: " + e.getMessage());
            }
        });
    }

    // Sample scheduled exit: at 3:15PM on weekdays, square off all active trades.
    @Scheduled(cron = "0 15 15 * * MON-FRI")
    public void squareOff() {
        if (activeTrades.isEmpty()) return;

        executor.execute(() -> {
            try {
                for (String tradeId : new ArrayList<>(activeTrades.keySet())) {
                    Trade trade = activeTrades.get(tradeId);

                    // Build LTP map using your existing getOptionLtp
                    Map<String, Double> ltpMap = new HashMap<>();
                    for (Leg leg : trade.getLegs()) {
                        String symbol = leg.instrument.getTradingsymbol();
                        double ltp = getOptionLTP(leg.instrument);
                        ltpMap.put(symbol, ltp);
                    }

                    // Close and move the trade
                    trade.close(ltpMap);
                    activeTrades.remove(tradeId);
                    closedTrades.add(trade);
                }
            } catch (Exception e) {
                logError("Square Off Error: " + e.getMessage());
            } catch (KiteException e) {
                throw new RuntimeException(e);
            }
        });
    }


    // Scheduled PnL logger: every minute during market hours, update PnL of each active trade.
//    @Scheduled(cron = "0 * 9-15 * * MON-FRI")
    @Scheduled(fixedRate = 1000)
    public void minutePnLLogger() {
        if (activeTrades.isEmpty()) return;

        executor.execute(() -> {
            try {
                for (Trade trade : activeTrades.values()) {
                    Map<String, Double> ltpMap = new HashMap<>();

                    for (Leg leg : trade.getLegs()) {
                        double ltp = getOptionLTP(leg.instrument); // Use simplified LTP fetch
                        ltpMap.put(leg.instrument.getTradingsymbol(), ltp);
                        logTradeEvent(trade, leg);
                    }

                    trade.logPnL(ltpMap); // Pass symbol -> LTP map
                }
            } catch (Exception | KiteException e) {
                logError("PnL Logger Error: " + e.getMessage());
            }
        });
    }

    // Log trade summary to the main trade_log.csv file.
    static void logTrade(String action, Leg leg, String tradeId) {
        String logEntry = String.format("%s,%s,%s,%s",
                getTimestamp(),
                tradeId,
                action,
                leg.toString());
        logToFile(TRADE_LOG, logEntry);
    }

    private void logTradeEvent(Trade trade, Leg leg) throws KiteException, Exception {
        String logEntry = String.format("%s,%s,%s,%.2f,%.2f,%.2f,%.2f",
                getTimestamp(), trade.tradeId, leg.getSymbol(), leg.entryPrice,
                leg.exitPrice != null ? leg.exitPrice : 0.0,
                getOptionLTP(leg.instrument),
                leg.getPnL());
        try (PrintWriter writer = new PrintWriter(new FileWriter(trade.tradeLogFile, true))) {
            writer.println(logEntry);
        } catch (IOException e) {
            System.err.println("Error writing to trade log for " + trade.tradeId + ": " + e.getMessage());
        }
    }

    private double getNiftySpotPrice() throws Exception, KiteException {
        String instrumentKey = "NSE:NIFTY 50"; // or "NSE:NIFTY"
        return kiteConnect.getLTP(new String[]{instrumentKey})
                .get(instrumentKey).lastPrice;
    }

    private double getOptionLTP(Instrument instrument) throws Exception, KiteException {
        long token = instrument.instrument_token;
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
        throw new IllegalStateException("LTP not available after retries for token: " + token);
//        String instrumentKey = instrument.exchange + ":" + instrument.tradingsymbol;
//        return kiteConnect.getLTP(new String[]{instrumentKey})
//                .get(instrumentKey).lastPrice;
    }

    // Find instrument based on underlying, strike, option type, and expiry > now.
    public Instrument getInstrument(String underlying, int strikePrice, String optionType, String expiry) {
        YearMonth currMonth = YearMonth.now();
        Date reqExpiry = new Date(Long.MAX_VALUE);
        Date now = new Date();
        Instrument reqInst = null;
        for(Instrument inst : allInstruments) {
            if(inst.name.equals(underlying) &&
                    inst.instrument_type.equals(optionType) &&
                    inst.strike.equals(Integer.toString(strikePrice)) &&
                    inst.expiry.after(now)) {
                if(expiry.equals("Weekly")) {
                    if(inst.expiry.before(reqExpiry)) {
                        reqExpiry = inst.expiry;
                        reqInst = inst;
                    }
                } else {
                    if(inst.tradingsymbol.matches(".*(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC).*") &&
                        inst.expiry.before(reqExpiry)) {
                        reqExpiry = inst.expiry;
                        reqInst = inst;
                    }
                }
            }
        }
        return reqInst;
    }

    private static void logToFile(String filename, String content) {
        try (PrintWriter writer = new PrintWriter(new FileWriter(filename, true))) {
            writer.println(content);
        } catch (IOException e) {
            System.err.println("Failed to log to " + filename + ": " + e.getMessage());
        }
    }

    private void logError(String message) {
        logToFile(ERROR_LOG, LocalDateTime.now() + " - " + message);
    }

    public void exitLeg(String tradeId, int legIndex) throws Exception, KiteException {
        Trade trade = activeTrades.get(tradeId);
        List<Leg> legs = trade.getLegs();
        if(legs.size() <= legIndex) {
            logError("Can't exit leg index = " + legIndex + " as the trade itself does not contain these many trades.");
            return;
        }
        Leg leg = legs.get(legIndex);
        leg.close(getOptionLTP(leg.instrument));
        logTrade("EXIT", leg, tradeId);
    }

    @Override
    public void onLtpUpdate(long token, double ltp) {

    }
}
