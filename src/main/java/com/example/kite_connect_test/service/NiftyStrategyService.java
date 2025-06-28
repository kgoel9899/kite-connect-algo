package com.example.kite_connect_test.service;

import com.example.kite_connect_test.dto.ClientTradeDto;
import com.example.kite_connect_test.dto.ClientLegDto;
import com.example.kite_connect_test.dto.ServerLegDto;
import com.example.kite_connect_test.dto.ServerTradeDto;
import com.example.kite_connect_test.model.LegEntity;
import com.example.kite_connect_test.model.TradeEntity;
import com.example.kite_connect_test.repository.TradeRepository;
import com.example.kite_connect_test.ticker.TickListener;
import com.example.kite_connect_test.ticker.TickerManager;
import com.example.kite_connect_test.util.StrategyUtil;
import com.example.kite_connect_test.websocket.publisher.TradeWebSocketPublisher;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.User;
import jakarta.transaction.Transactional;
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
    private final Map<Integer, TradeEntity> activeTrades = new ConcurrentHashMap<>();
    private final Map<Long, String> tokenToSymbol = new HashMap<>();
    private final List<Instrument> allInstruments = new ArrayList<>();
    private final AtomicBoolean isLtpUpdating = new AtomicBoolean(false);


    @Autowired
    private TradeRepository tradeRepository;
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
        try {
            List<Instrument> nfoInstruments = kiteConnect.getInstruments("NFO");
            List<Instrument> bfoInstruments = kiteConnect.getInstruments("BFO");
            allInstruments.addAll(nfoInstruments);
            allInstruments.addAll(bfoInstruments);
            for (Instrument inst : allInstruments) {
                tokenToSymbol.put(inst.getInstrument_token(), inst.exchange + ":" + inst.tradingsymbol);
            }
        } catch (IOException | KiteException e) {
            allInstruments.clear();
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
                System.out.println("Access Token = " + kiteConnect.getAccessToken());
            }
            return true;
        } catch (Exception | KiteException e) {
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
            return false;
        }
    }

    @Transactional
    private void saveTrade(TradeEntity trade) {
        TradeEntity savedTrade = tradeRepository.save(trade);
        ServerTradeDto serverTradeDto = convertToDto(savedTrade);
        webSocketPublisher.sendTradeUpdate(serverTradeDto);
        getAllTrades();
    }

    @Transactional
    public boolean executeCustomStrategy(ClientTradeDto request) {
        // hack to ensure kite and ticker are connected
        try {
            kiteConnect.getProfile();
        } catch (Exception | KiteException e) {
            return false;
        }
        TradeEntity trade = new TradeEntity();
        trade.setEntryTimestamp(StrategyUtil.getTimestamp());
        trade.setIntraday(request.isIntraday());
        if(request.getStopLossRupees() != null) trade.setStopLossRupees(-request.getStopLossRupees());
        trade.setTrailProfitRupees(request.getTrailProfitRupees());
        trade.setTrailSlRupees(request.getTrailSlRupees());
        for (ClientLegDto legDto : request.getLegs()) {
            String expiry = legDto.getExpiryType();
            Instrument instrument = getInstrument(request.getIndex(), legDto.getSpotPrice(), legDto.getType(), expiry);
            if(instrument == null) {
                return false;
            }
            long token = instrument.instrument_token;
            double entryPrice = getOptionLTP(token);
            LegEntity leg = new LegEntity();
            leg.setInsToken(token);
            leg.setSymbol(instrument.tradingsymbol);
            leg.setEntryPrice(entryPrice);
            leg.setQty(legDto.getQuantity());
            leg.setBuysell(legDto.getPosition());
            if(legDto.getStopLossRupees() != null) leg.setStopLossRupees(-legDto.getStopLossRupees());
            trade.addLeg(leg);
        }
        if(!request.isReal()) {
            saveTrade(trade);
        } else {
            System.out.println("Requested real trade");
        }
        return true;
    }

    // Sample scheduled entry: at 9:30AM on weekdays, start a new trade.
    @Scheduled(cron = "0 30 9 * * MON-FRI", zone = "Asia/Kolkata")
    @Transactional
    public void executeStrategy() {
        try {
            kiteConnect.getProfile();
            double niftySpot = getNiftySpotPrice();
            int atmStrike = (int) (Math.round(niftySpot / 50) * 50);
            TradeEntity trade = new TradeEntity();
            trade.setEntryTimestamp(StrategyUtil.getTimestamp());
            trade.setIntraday(true);
            trade.setTrailProfitRupees(2200.0);
            trade.setTrailSlRupees(500.0);
            Instrument ce = getInstrument("NIFTY", atmStrike, "CE", "Weekly");
            if(ce == null) throw new Exception();
            long cetoken = ce.instrument_token;
            Instrument pe = getInstrument("NIFTY", atmStrike, "PE", "Weekly");
            if(pe == null) throw new Exception();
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

            saveTrade(trade);
        } catch (Exception | KiteException e) {
            System.out.println("Unable to sell atm straddle");
        }
    }

    // Sample scheduled exit: at 3:15PM on weekdays, square off all active intraday trades.
    @Scheduled(cron = "0 15 15 * * MON-FRI", zone = "Asia/Kolkata")
    @Transactional
    public void squareOff() {
        for (TradeEntity trade : activeTrades.values()) {
            if(!trade.getIntraday()) continue;
            exitTrade(trade);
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
            System.out.println("LTP not available from ticks as well as manually fetching.");
            throw new RuntimeException(e.getMessage());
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

    private void exitTrade(TradeEntity trade) {
        if(trade.getExitTimestamp() != null) return;
        List<LegEntity> tradeLegs = trade.getLegs();
        for (int i=0;i<tradeLegs.size();i++) {
            exitLeg(trade.getTradeId(), i);
        }
    }

    @Transactional
    public boolean exitLeg(int tradeId, int legIndex) {
        TradeEntity trade = activeTrades.get(tradeId);
        List<LegEntity> legs = trade.getLegs();
        LegEntity leg = legs.get(legIndex);
        if(leg.getExitPrice() != null) return false;
        leg.setExitPrice(getOptionLTP(leg.getInsToken()));
        trade.setPnl(trade.getPnl() + calculateLegPnl(leg));
        boolean open = false;
        for (LegEntity currLeg : legs) {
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
        return true;
    }

    private double getLegDiff(LegEntity leg) {
        double ltp = leg.getExitPrice() != null ? leg.getExitPrice() : getOptionLTP(leg.getInsToken());
        return leg.getBuysell().equals("SELL") ? leg.getEntryPrice() - ltp : ltp - leg.getEntryPrice();
    }

    private Double calculateLegPnl(LegEntity leg) {
        double diff = getLegDiff(leg);
        return diff * leg.getQty();
    }

    private Double calculateTradePnl(TradeEntity trade) {
        double total = 0;
        for (LegEntity leg : trade.getLegs()) {
            total += calculateLegPnl(leg);
        }
        return total;
    }

    private void checkForSLAndTrail(TradeEntity trade) {
        List<LegEntity> tradeLegs = trade.getLegs();
        boolean saveTrade = false;
        if(trade.getTrailProfitRupees() != null) {
            // trail sl
            double pnl = calculateTradePnl(trade);
            int times = (int) (pnl / trade.getTrailProfitRupees());
            double newSl = trade.getTrailSlRupees() * times;
            boolean updateSl = false;
            if(trade.getStopLossRupees() == null && times > 0) {
                updateSl = true;
            }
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
                System.out.println("trail sl updated for trade = " + trade.getTradeId() + " to " + newSl);
                trade.setStopLossRupees(newSl);
                saveTrade = true;
            }
        }
        double totalPnl = 0;
        for(int i=0;i<tradeLegs.size();i++) {
            LegEntity leg = tradeLegs.get(i);
            double legPnl = calculateLegPnl(leg);
            totalPnl += legPnl;
            if(leg.getExitPrice() != null) continue;
            if(leg.getStopLossRupees() == null) continue;
            if(legPnl <= leg.getStopLossRupees()) {
                exitLeg(trade.getTradeId(), i);
                saveTrade = false; // trailing thing would also get set here
            }
        }
        if(trade.getStopLossRupees() != null && totalPnl <= trade.getStopLossRupees()) {
            exitTrade(trade);
            saveTrade = false; // trailing thing would also get set here
        }
        if(saveTrade) {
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
            System.out.println("ltp is already updating, skipping");
            return;
        }
        // Run thread pool logic for trades
        try {
            List<TradeEntity> trades = new ArrayList<>(activeTrades.values());
            ExecutorService executor = Executors.newFixedThreadPool(Math.min(trades.size(), 10));
            for (TradeEntity trade : trades) {
                executor.submit(() -> {
//                    if(StrategyUtil.isDevEnv(activeProfile)) {
                        ServerTradeDto dto = convertToDto(trade);
                        webSocketPublisher.sendTradeUpdate(dto);
//                    }
                    checkForSLAndTrail(trade);
                });
            }
            executor.shutdown();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        } catch (Exception ex) {
            System.out.println("onLtpUpdate failed - " + ex.getMessage());
        } finally {
            isLtpUpdating.set(false);
        }
    }

    public List<ServerTradeDto> getAllTrades() {
        activeTrades.clear();
        List<TradeEntity> trades = tradeRepository.findAll();
        for (TradeEntity trade : trades) {
            if (trade.getExitTimestamp() == null) {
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

    public ServerTradeDto getUpdatedTrade(int tradeId) {
        Optional<TradeEntity> trade = tradeRepository.findById(tradeId);
        if(trade.isPresent()) {
            return convertToDto(trade.get());
        } else {
            throw new RuntimeException("No trade present with tradeId = " + tradeId);
        }
    }
}
