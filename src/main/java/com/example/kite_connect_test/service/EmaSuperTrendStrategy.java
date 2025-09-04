package com.example.kite_connect_test.service;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.SuperTrendResult;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.model.TradingSignal;
import com.example.kite_connect_test.util.StrategyUtil;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.HistoricalData;
import com.zerodhatech.models.Instrument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

@Service
public class EmaSuperTrendStrategy {

    private boolean crossedUp = false;
    private boolean crossedDown = false;
    private boolean emaSellOnPaper = false;
    private int times = 0;
    private TradingSignal runningTrade = TradingSignal.NONE;
    private final Set<String> ongoingTrades = new HashSet<>();
    private final List<Double> closes = new ArrayList<>();
    private final List<Double> highs = new ArrayList<>();
    private final List<Double> lows = new ArrayList<>();
    private static final Logger logger = LoggerFactory.getLogger(EmaSuperTrendStrategy.class);

    public void initialize(long token, KiteConnect kite) {
        try {
            HistoricalData candles = StrategyUtil.getPreviousCandle(kite, token, 8640, 0, "5minute"); // 6 days before starting
            for (HistoricalData candle : candles.dataArrayList) {
                closes.add(candle.close);
                highs.add(candle.high);
                lows.add(candle.low);
            }
            logger.info("Loaded {} historical candles", closes.size());
        } catch(KiteException | IOException e) {
            logger.error("Unable to initialize historical candles for EMA crossover strategy {}", e.getStackTrace());
        }
    }

    public void addNewCandle(HistoricalData newCandle) {
        closes.add(newCandle.close);
        highs.add(newCandle.high);
        lows.add(newCandle.low);
    }

    public TradingSignal emaCrossover() {
        if (closes.size() < 22) {
            logger.error("Not enough candles present for EMA crossover execution");
            return TradingSignal.NONE;
        }
        double ema7_prev = calculateEMA(closes.subList(0, closes.size() - 1), 7);
        double ema21_prev = calculateEMA(closes.subList(0, closes.size() - 1), 21);
        double ema7_curr = calculateEMA(closes, 7);
        double ema21_curr = calculateEMA(closes, 21);

        boolean crossedUp = (ema7_prev <= ema21_prev) && (ema7_curr > ema21_curr);
        boolean crossedDown = (ema7_prev >= ema21_prev) && (ema7_curr < ema21_curr);
        if(crossedDown) logger.info("7 EMA crossed below 21 EMA");
        if(crossedUp) logger.info("7 EMA crossed above 21 EMA");
        this.crossedUp |= crossedUp;
        this.crossedDown |= crossedDown;
        if(this.crossedUp && this.crossedDown) {
            if(!runningTrade.equals(TradingSignal.NONE)) {
                // reset values if a trade is running
                this.crossedDown = false;
                this.crossedUp = false;
            } else {
                // use the latest result
                this.crossedUp = crossedUp;
                this.crossedDown = crossedDown;
            }
        }
        if (this.crossedUp) return TradingSignal.BUY;
        else if (this.crossedDown) return TradingSignal.SELL;
        else return TradingSignal.NONE;
    }

    public boolean isSuperTrendGreen() {
        SuperTrendResult st = calculateSuperTrend(highs, lows, closes, 10, 3.0);
        return st.isUpTrend[closes.size() - 1];
    }

    public double calculateEMA(List<Double> prices, int period) {
        double multiplier = 2.0 / (period + 1);
        double ema = prices.get(0);
        for (int i = 1; i < prices.size(); i++)
            ema = ((prices.get(i) - ema) * multiplier) + ema;
        return ema;
    }

    public double[] calculateATR(List<Double> high, List<Double> low, List<Double> close, int period) {
        int size = high.size();
        double[] atr = new double[size];
        double[] tr = new double[size];

        // Calculate True Range (TR) for each candle
        for (int i = 1; i < size; i++) {
            double highLow = high.get(i) - low.get(i);
            double highClosePrev = Math.abs(high.get(i) - close.get(i - 1));
            double lowClosePrev = Math.abs(low.get(i) - close.get(i - 1));
            tr[i] = Math.max(highLow, Math.max(highClosePrev, lowClosePrev));
        }

        // First ATR is a simple average of first 'period' TR values
        double sumTR = 0.0;
        for (int i = 1; i <= period; i++) {
            sumTR += tr[i];
        }
        atr[period] = sumTR / period;

        // Wilder's smoothing for rest
        for (int i = period + 1; i < size; i++) {
            atr[i] = ((atr[i - 1] * (period - 1)) + tr[i]) / period;
        }

        return atr;
    }

    public SuperTrendResult calculateSuperTrend(List<Double> high, List<Double> low, List<Double> close,
                                                int period, double multiplier) {
        double[] atr = calculateATR(high, low, close, period);
        double[] finalUpperBand = new double[close.size()];
        double[] finalLowerBand = new double[close.size()];
        double[] superTrend = new double[close.size()];
        boolean[] isUpTrend = new boolean[close.size()];

        // Initialize arrays
        for (int i = 0; i < close.size(); i++) {
            finalUpperBand[i] = 0;
            finalLowerBand[i] = 0;
            superTrend[i] = 0;
            isUpTrend[i] = true; // Start with uptrend assumption
        }

        // Calculate SuperTrend starting from the period index
        for (int i = period; i < close.size(); i++) {
            double hl2 = (high.get(i) + low.get(i)) / 2.0;

            // Calculate basic bands
            double basicUpperBand = hl2 + (multiplier * atr[i]);
            double basicLowerBand = hl2 - (multiplier * atr[i]);

            // Calculate final upper band
            if (i == period) {
                finalUpperBand[i] = basicUpperBand;
            } else {
                double prevFinalUpper = finalUpperBand[i-1];
                double prevClose = close.get(i-1);

                // Logic from ta4j: if basicUpper < prevFinalUpper OR prevClose > prevFinalUpper
                if (basicUpperBand < prevFinalUpper || prevClose > prevFinalUpper) {
                    finalUpperBand[i] = basicUpperBand;
                } else {
                    finalUpperBand[i] = prevFinalUpper;
                }
            }

            // Calculate final lower band
            if (i == period) {
                finalLowerBand[i] = basicLowerBand;
            } else {
                double prevFinalLower = finalLowerBand[i-1];
                double prevClose = close.get(i-1);

                // Logic from ta4j: if basicLower > prevFinalLower OR prevClose < prevFinalLower
                if (basicLowerBand > prevFinalLower || prevClose < prevFinalLower) {
                    finalLowerBand[i] = basicLowerBand;
                } else {
                    finalLowerBand[i] = prevFinalLower;
                }
            }

            // Determine SuperTrend value and direction - KEY CORRECTION based on ta4j
            if (i == period) {
                // Initial state: assume uptrend and use lower band
                isUpTrend[i] = true;
                superTrend[i] = finalLowerBand[i];
            } else {
                boolean prevUpTrend = isUpTrend[i-1];
                double currentClose = close.get(i);

                if (prevUpTrend) {
                    // Previous trend was UP (green)
                    double finalBand = finalLowerBand[i];
                    if (currentClose <= finalBand) {
                        // Trend changes to DOWN (red)
                        isUpTrend[i] = false;
                        superTrend[i] = finalUpperBand[i];
                    } else {
                        // Trend continues UP (green)
                        isUpTrend[i] = true;
                        superTrend[i] = finalBand;
                    }
                } else {
                    // Previous trend was DOWN (red)
                    double finalBand = finalUpperBand[i];
                    if (currentClose >= finalBand) {
                        // Trend changes to UP (green)
                        isUpTrend[i] = true;
                        superTrend[i] = finalLowerBand[i];
                    } else {
                        // Trend continues DOWN (red)
                        isUpTrend[i] = false;
                        superTrend[i] = finalBand;
                    }
                }
            }
        }
        return new SuperTrendResult(superTrend, isUpTrend);
    }

    public void resetValues() {
        logger.info("EMA crossover strategy resetted due to some exception. Check previous logs");
        crossedDown = false;
        crossedUp = false;
        runningTrade = TradingSignal.NONE;
        ongoingTrades.clear();
    }

    public List<TradeItem> getEmaCrossTrades(TradingSignal isBuy, String key, List<Instrument> allInsts, KiteConnect kiteConnect) {
        if(runningTrade.equals(isBuy)) {
            logger.info("There was a same crossover detected again, skipping new trades");
            return new ArrayList<>();
        }
        if(times == 3) {
            logger.warn("Max limit {} reached for ema crossover trades, no more trades now", times);
            return new ArrayList<>();
        }
        // reset values
        crossedDown = false;
        crossedUp = false;
        runningTrade = isBuy;
        double ltp = StrategyUtil.getSpotPrice(key, kiteConnect);
        List<TradeItem> ans = new ArrayList<>();
        for(String type : new String[]{"CE", "PE"}) {
            Instrument inst = StrategyUtil.findSpecificInstrument(allInsts, ltp, type);
            String operation = "BUY";
            if((isBuy.equals(TradingSignal.BUY) && type.equals("PE") ||
                    (isBuy.equals(TradingSignal.SELL) && type.equals("CE")))) {
                operation = "SELL";
            }
            for(int i=0;i<2;i++) {
                if(operation.equals("SELL")) {
                    if(i == 0) {
                        // no SL, TP for SELL orders
                        continue;
                    }
                }
                TradeItem trade = new TradeItem();
                trade.setTradeId("emaCross " + operation + " " + StrategyUtil.generateShortUuid());
                trade.setIntraday(true);
                if(operation.equals("SELL")) {
                    trade.setStopLossRupees(-5500.0); // just in-case of hugeeeee vertical moves, keeping max loss defined
                    if(!emaSellOnPaper) {
                        trade.setReal(true);
                    } else {
                        trade.setReal(false);
                    }
                }
                trade.setStraddle(false);
                if(i == 0) {
                    trade.setStopLossRupees(-inst.lot_size * 15.0);
                    trade.setTrailProfitRupees(inst.lot_size * 15.0);
                    trade.setTrailSlRupees(inst.lot_size * 5.0);
                }
                List<LegItem> legs = new ArrayList<>();
                LegItem leg = new LegItem();
                leg.setInsToken(inst.instrument_token);
                leg.setSymbol(inst.tradingsymbol);
                leg.setExchange("NFO");
                leg.setQty(inst.lot_size);
                leg.setBuysell(operation);
                // entry price will be set during execution
                legs.add(leg);
                trade.setLegs(legs);
                ans.add(trade);
                ongoingTrades.add(trade.getTradeId());
            }
        }
        return ans;
    }

    public void setEmaSellOnPaper() {
        emaSellOnPaper = true;
    }

    public boolean getEmaSellOnPaper() {
        return emaSellOnPaper;
    }

    public void successfulTradesExecution() {
        times++;
    }

    public TradingSignal ongoingTradesType() {
        return runningTrade;
    }

    public Set<String> getAllTradeIds() {
        return ongoingTrades;
    }

    public void clearRunningTrades() {
        ongoingTrades.clear();
    }

    public void removeTradeIfItsAnEmaTrade(String tradeId) {
        if(ongoingTrades.contains(tradeId)) {
            logger.info("Exited trade {} and removed from the EMA set.", tradeId);
            ongoingTrades.remove(tradeId);
        }
    }
}
