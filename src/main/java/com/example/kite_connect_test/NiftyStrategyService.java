package com.example.kite_connect_test;

import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ClientLegDto;
import com.example.kite_connect_test.dto.ServerLegDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.example.kite_connect_test.model.LegEntity;
import com.example.kite_connect_test.model.TradeEntity;
import com.example.kite_connect_test.repository.TradeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.User;
import jakarta.transaction.Transactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

@Service
public class NiftyStrategyService implements TickListener {

    @Autowired
    private ObjectMapper objectMapper;

    private final KiteConnect kiteConnect;

    @Value("${kite.api.secret}")
    private String apiSecret;

    private String accessToken;

    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(4);

    private final Map<Long, TradeEntity> activeTrades = new ConcurrentHashMap<>();
    private final List<Trade> closedTrades = new CopyOnWriteArrayList<>();

    // Main CSV log paths
    static final String TRADE_LOG = "trade_log.csv";
    static final String PNL_LOG = "pnl_log.csv";
    static final String ERROR_LOG = "error_log.txt";

    // Instruments snapshot (for finding options etc.)
    private final List<Instrument> allInstruments = new ArrayList<>();

    @Autowired
    private TradeRepository tradeRepository;

//    @Autowired
    private final TickerManager tickerManager;

    @Autowired
    private TradeWebSocketPublisher webSocketPublisher;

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
        }
    }

    public void setAccessToken(String requestToken) throws Exception, KiteException {
        User user = kiteConnect.generateSession(requestToken, apiSecret);
        this.accessToken = user.accessToken;
        kiteConnect.setAccessToken(accessToken);
        tickerManager.init(kiteConnect);
    }

    public void executeCustomStrategy(ClientTradeDto request) {
//        executor.execute(() -> {
            try {
                TradeEntity trade = new TradeEntity();
                trade.setEntryTimestamp(getTimestamp());
                for (ClientLegDto legDto : request.getLegs()) {
                    String expiry = legDto.getExpiryType();
                    Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
                    long token = instrument.instrument_token;
                    double entryPrice = getOptionLTP(token);
                    LegEntity leg = new LegEntity();
                    leg.setInsToken(token);
                    leg.setSymbol(instrument.tradingsymbol);
                    leg.setEntryPrice(entryPrice);
                    leg.setQty(legDto.getQuantity());
                    leg.setBuysell(legDto.getPosition());
                    trade.addLeg(leg);
                }
                TradeEntity savedTrade = tradeRepository.save(trade);
                ServerTradeDto serverTradeDto = convertToDto(savedTrade);
                webSocketPublisher.sendTradeUpdate(serverTradeDto);  // 🔥 Push update
                getAllTrades();
            } catch (Exception e) {
            }
        }
//    }

    // Sample scheduled entry: at 9:30AM on weekdays, start a new trade.
    @Scheduled(cron = "0 30 9 * * MON-FRI")
    public void executeStrategy() {
        executor.execute(() -> {
            try {
                double niftySpot = getNiftySpotPrice();
                int atmStrike = (int) (Math.round(niftySpot / 50) * 50);
                TradeEntity trade = new TradeEntity();
                trade.setEntryTimestamp(getTimestamp());
                Instrument ce = getInstrument("NIFTY", atmStrike, "CE", "Weekly");
                long cetoken = ce.instrument_token;
                Instrument pe = getInstrument("NIFTY", atmStrike, "PE", "Weekly");
                long petoken = pe.instrument_token;
                double ceLtp = getOptionLTP(cetoken);
                LegEntity ceLeg = new LegEntity();
                ceLeg.setInsToken(cetoken);
                ceLeg.setSymbol(ce.tradingsymbol);
                ceLeg.setEntryPrice(ceLtp);
                ceLeg.setQty(75);
                ceLeg.setBuysell("SELL");
                trade.addLeg(ceLeg);

                double peLtp = getOptionLTP(petoken);
                LegEntity peLeg = new LegEntity();
                peLeg.setInsToken(petoken);
                peLeg.setSymbol(pe.tradingsymbol);
                peLeg.setEntryPrice(peLtp);
                peLeg.setQty(75);
                peLeg.setBuysell("SELL");
                trade.addLeg(peLeg);

                TradeEntity savedTrade = tradeRepository.save(trade);
                ServerTradeDto dto = convertToDto(savedTrade);
                webSocketPublisher.sendTradeUpdate(dto);
                getAllTrades();
            } catch (Exception | KiteException e) {
            }
        });
    }

    // Sample scheduled exit: at 3:15PM on weekdays, square off all active trades.
    @Scheduled(cron = "0 15 15 * * MON-FRI")
    @Transactional
    public void squareOff() {
        for (TradeEntity trade : activeTrades.values()) {
            try {
                trade.setExitTimestamp(getTimestamp());
                for (LegEntity leg : trade.getLegs()) {
                    if (leg.isClosed()) continue;
                    double ltp = getOptionLTP(leg.getInsToken());
                    leg.setExitPrice(ltp);
                    leg.setClosed(true);
                    tickerManager.unsubscribeToken(leg.getInsToken());
                }
                trade.setClosed(true);
                trade.setExitTimestamp(getTimestamp());
                TradeEntity savedTrade = tradeRepository.save(trade);
                ServerTradeDto dto = convertToDto(savedTrade);
                webSocketPublisher.sendTradeUpdate(dto);
                getAllTrades();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }


    // Scheduled PnL logger: every minute during market hours, update PnL of each active trade.
//    @Scheduled(cron = "0 * 9-15 * * MON-FRI")
//    @Scheduled(fixedRate = 1000)
    public void minutePnLLogger() {
        for (TradeEntity trade : tradeRepository.findByClosedFalse()) {
            try {
                double total = calculatePnl(trade);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private double getNiftySpotPrice() throws Exception, KiteException {
        String instrumentKey = "NSE:NIFTY 50"; // or "NSE:NIFTY"
        return kiteConnect.getLTP(new String[]{instrumentKey})
                .get(instrumentKey).lastPrice;
    }

    private double getOptionLTP(long token) {
//        long token = instrument.instrument_token;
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

    @Transactional
    public void exitLeg(long tradeId, int legIndex) throws Exception {
        TradeEntity trade = activeTrades.get(tradeId);
        List<LegEntity> legs = trade.getLegs();
        if (legIndex < 0 || legIndex >= legs.size()) throw new Exception("Leg data is wrong.");
        LegEntity leg = legs.get(legIndex);
        leg.setExitPrice(getOptionLTP(leg.getInsToken()));
        leg.setClosed(true);
        boolean open = false;
        for (LegEntity currLeg : legs) {
            if (!currLeg.isClosed()) {
                open = true;
                break;
            }
        }
        if (!open) {
            trade.setClosed(true);
            trade.setExitTimestamp(getTimestamp());
        }
        tickerManager.unsubscribeToken(leg.getInsToken());
        TradeEntity savedTrade = tradeRepository.save(trade);

        ServerTradeDto dto = convertToDto(savedTrade);
        webSocketPublisher.sendTradeUpdate(dto);

        getAllTrades();
    }

    private Double calculatePnl(TradeEntity trade) {
        double total = 0;
        for (LegEntity leg : trade.getLegs()) {
            double ltp = leg.isClosed() ? leg.getExitPrice() : getOptionLTP(leg.getInsToken());
            double diff = leg.getBuysell().equals("SELL") ? leg.getEntryPrice() - ltp : ltp - leg.getEntryPrice();
            total += diff * leg.getQty();
        }
        return total;
    }

    @Override
    public void onLtpUpdate() {
        for (TradeEntity trade : activeTrades.values()) {
            ServerTradeDto tradeDto = convertToDto(trade);
            webSocketPublisher.sendTradeUpdate(tradeDto);
        }
    }

    public List<ServerTradeDto> getAllTrades() {
        List<TradeEntity> trades = tradeRepository.findAllByOrderByEntryTimestampDesc();
        activeTrades.clear();
        for (TradeEntity trade : trades) {
            if (!trade.isClosed()) {
                activeTrades.put(trade.getTradeId(), trade);
            }
        }
        return trades.stream().map(this::convertToDto).collect(Collectors.toList());
    }

    public ServerTradeDto convertToDto(TradeEntity trade) {
        List<ServerLegDto> legDtos = trade.getLegs().stream().map(leg -> new ServerLegDto(
                leg.getSymbol(),
                leg.getEntryPrice(),
                leg.getExitPrice(),
                leg.getQty(),
                leg.getBuysell(),
                leg.isClosed(),
                leg.getInsToken()
        )).collect(Collectors.toList());

        return new ServerTradeDto(
                trade.getTradeId(),
                trade.getEntryTimestamp(),
                trade.getExitTimestamp(),
                legDtos,
                trade.isClosed(),
                calculatePnl(trade)
        );
    }
}
