package com.example.kite_connect_test.util;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
import com.example.kite_connect_test.ticker.TickerManager;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class StrategyUtil {

    private static final Logger logger = LoggerFactory.getLogger(StrategyUtil.class);

    public static String getTimestamp() {
        return ZonedDateTime.now(ZoneId.of("Asia/Kolkata"))
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }
    public static boolean isDevEnv(String activeProfile) {
        return activeProfile.equals("dev");
    }
    public static String generateShortUuid() {
        UUID uuid = UUID.randomUUID();
        byte[] uuidBytes = asByteArray(uuid);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(uuidBytes); // 22 chars
    }
    public static OrderParams mapLegToEntryOrderParams(LegItem leg, boolean intraday, boolean isExiting) {
        OrderParams params = new OrderParams();
        params.exchange = leg.getExchange();
        params.tradingsymbol = leg.getSymbol();
        boolean isBuy = leg.getBuysell().equalsIgnoreCase("BUY");
        if(isExiting) {
            params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY;
        } else {
            params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        }
        params.orderType = Constants.ORDER_TYPE_MARKET;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_NRML;
        params.quantity = leg.getQty();
        params.validity = Constants.VALIDITY_DAY;
        params.tag = "algoOrder";
        return params;
    }
    public static String placeRealSLOrder(LegItem leg, boolean intraday, double slTrigger, KiteConnect kiteConnect) {
        OrderParams params = new OrderParams();
        params.exchange = leg.getExchange();
        params.tradingsymbol = leg.getSymbol();
        boolean isBuy = leg.getBuysell().equalsIgnoreCase("BUY");
        params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY;
        params.orderType = Constants.ORDER_TYPE_SL;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_NRML;
        params.triggerPrice = slTrigger;
        params.price = slTrigger;
        params.quantity = leg.getQty();
        params.validity = Constants.VALIDITY_DAY;
        try {
            Order response = kiteConnect.placeOrder(params, Constants.VARIETY_REGULAR);
            return response.orderId;
        } catch (Exception | KiteException e) {
            logger.error("Could not place SL order for the leg {}. {}", leg.getSymbol(), e.getStackTrace());
            return "";
        }
    }
    /**
     * Places a stop order that rests until price trades through the trigger. Used for both
     * sides of a breakout trade: a BUY that rests above the market to enter, and the SELL
     * that rests below it as the protective stop.
     *
     * Distinct from {@link #placeRealSLOrder}, which infers the side by inverting an
     * existing leg. Here the side is explicit, because the entry and the exit are placed
     * from different places at different times.
     *
     * A plain LIMIT order cannot be used: a buy limit above the market is marketable and
     * fills immediately, which is the opposite of pending.
     *
     * @param triggerPrice level at which the order activates
     * @param limitPrice   worst price accepted once triggered; keep it beyond the trigger
     *                     or a fast move triggers the order and leaves it unfilled
     */
    public static String placeRealStopOrder(String exchange, String tradingSymbol,
                                            boolean isBuy, boolean intraday,
                                            double triggerPrice, double limitPrice, int qty,
                                            String tag, KiteConnect kiteConnect) {
        OrderParams params = new OrderParams();
        params.exchange = exchange;
        params.tradingsymbol = tradingSymbol;
        params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        params.orderType = Constants.ORDER_TYPE_SL;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_CNC;
        params.triggerPrice = triggerPrice;
        params.price = limitPrice;
        params.quantity = qty;
        params.validity = Constants.VALIDITY_DAY;
        params.tag = tag;
        try {
            Order response = kiteConnect.placeOrder(params, Constants.VARIETY_REGULAR);
            return response.orderId;
        } catch (Exception | KiteException e) {
            logger.error("Could not place stop order for {} trigger {} limit {} qty {}. ",
                    tradingSymbol, triggerPrice, limitPrice, qty, e);
            return "";
        }
    }

    /**
     * Moves an existing stop order's trigger. Used to trail a stop without cancelling and
     * re-placing, which would leave the position unprotected in between.
     *
     * @return true if Kite accepted the modification
     */
    public static boolean modifyStopOrder(String orderId, double triggerPrice, double limitPrice,
                                          int qty, KiteConnect kiteConnect) {
        OrderParams params = new OrderParams();
        params.orderType = Constants.ORDER_TYPE_SL;
        params.triggerPrice = triggerPrice;
        params.price = limitPrice;
        params.quantity = qty;
        params.validity = Constants.VALIDITY_DAY;
        try {
            kiteConnect.modifyOrder(orderId, params, Constants.VARIETY_REGULAR);
            return true;
        } catch (Exception | KiteException e) {
            logger.error("Could not modify stop order {} to trigger {} limit {}. ",
                    orderId, triggerPrice, limitPrice, e);
            return false;
        }
    }

    /**
     * Exits a position immediately at market. Used for the end-of-day square-off, where a
     * resting stop is no longer good enough.
     */
    public static String placeRealMarketExitOrder(String exchange, String tradingSymbol,
                                                  boolean wasBuy, boolean intraday, int qty,
                                                  String tag, KiteConnect kiteConnect) {
        OrderParams params = new OrderParams();
        params.exchange = exchange;
        params.tradingsymbol = tradingSymbol;
        params.transactionType = wasBuy ? Constants.TRANSACTION_TYPE_SELL : Constants.TRANSACTION_TYPE_BUY;
        params.orderType = Constants.ORDER_TYPE_MARKET;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_CNC;
        params.quantity = qty;
        params.validity = Constants.VALIDITY_DAY;
        params.tag = tag;
        try {
            Order response = kiteConnect.placeOrder(params, Constants.VARIETY_REGULAR);
            return response.orderId;
        } catch (Exception | KiteException e) {
            logger.error("Could not place market exit order for {} qty {}. ", tradingSymbol, qty, e);
            return "";
        }
    }
    public static String placeRealLimitOrder(String exchange, String tradingSymbol,
                                             boolean isBuy, boolean intraday,
                                             double limitPrice, int qty,
                                             KiteConnect kiteConnect) {
        OrderParams params = new OrderParams();
        params.exchange = exchange;
        params.tradingsymbol = tradingSymbol;
        params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        params.orderType = Constants.ORDER_TYPE_LIMIT;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_NRML;
        params.price = limitPrice;
        params.quantity = qty;
        params.validity = Constants.VALIDITY_DAY;
        try {
            Order response = kiteConnect.placeOrder(params, Constants.VARIETY_REGULAR);
            return response.orderId;
        } catch (Exception | KiteException e) {
            logger.error("Could not place limit order for the symbol {} at price {}. {}", tradingSymbol, limitPrice, e.getStackTrace());
            return "";
        }
    }
    public static MarginCalculationParams mapLegToMarginParams(LegItem leg, boolean intraday) {
        MarginCalculationParams params = new MarginCalculationParams();
        params.exchange = leg.getExchange();
        params.tradingSymbol = leg.getSymbol();
        boolean isBuy = leg.getBuysell().equalsIgnoreCase("BUY");
        params.transactionType = isBuy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        params.orderType = Constants.ORDER_TYPE_MARKET;
        if(intraday) params.product = Constants.PRODUCT_MIS;
        else params.product = Constants.PRODUCT_NRML;
        params.quantity = leg.getQty();
        params.variety = "regular";
        return params;
    }
    public static boolean isMarginEnough(TradeItem tradeItem, KiteConnect kiteConnect) {
        if(!tradeItem.getReal()) {
            return true;
        }
        List<MarginCalculationParams> params = new ArrayList<>();
        for(LegItem leg : tradeItem.getLegs()) {
            MarginCalculationParams param = mapLegToMarginParams(leg, tradeItem.getIntraday());
            params.add(param);
        }
        try {
            sleepForNms(50);
            Margin margins = kiteConnect.getMargins("equity");
            double available = Double.parseDouble(margins.net);
            CombinedMarginData combinedMarginData = kiteConnect.getCombinedMarginCalculation(params, true, false);
            double initial = combinedMarginData.initialMargin.total;
            double finalMargin = combinedMarginData.finalMargin.total;
            logger.info("Order ID: {} -> Available margin: {}. Requested margins: {}, {}", tradeItem.getTradeId(), available, initial, finalMargin);
            if(available < initial || available < finalMargin) {
                logger.error("Margins are not enough.");
                return false;
            }
        } catch(IOException | KiteException e) {
            logger.error("Exception occurred during margin calculation.", e);
            return false;
        }
        return true;
    }
    public static Map<String, LTPQuote> getLTP(String[] instrumentKeys, KiteConnect kiteConnect) throws RuntimeException {
        try {
            return kiteConnect.getLTP(instrumentKeys);
        } catch (IOException | KiteException e) {
            logger.error("LTP not available for some tokens, possibly API limit hit");
            throw new RuntimeException(e);
        }
    }
    public static Map<String, Quote> getQuote(String[] instrumentKeys, KiteConnect kiteConnect) throws RuntimeException {
        try {
            Map<String, Quote> quotes = kiteConnect.getQuote(instrumentKeys);
            sleepForNms(50);
            return quotes;
        } catch (IOException | KiteException e) {
            logger.error("Quote not available for some tokens, possibly API limit hit");
            throw new RuntimeException(e);
        }
    }
    public static double getSpotPrice(String instrumentKey, KiteConnect kiteConnect) throws RuntimeException {
        return getLTP(new String[]{instrumentKey}, kiteConnect).get(instrumentKey).lastPrice;
    }
    public static String getInstrumentKey(Instrument inst) {
        return inst.exchange + ":" + inst.tradingsymbol;
    }
    public static String removeExchange(String key) {
        String[] parts = key.split(":");
        String symbol = parts.length > 1 ? parts[1] : key;
        if(symbol.equals("NIFTY 50")) return "NIFTY"; // no better idea yet!
        return symbol;
    }
    public static Instrument findSpecificInstrument(List<Instrument> instruments, double price, String optionType) {
        Instrument ans = null;
        for(Instrument inst : instruments) {
            if(!inst.instrument_type.equals(optionType)) continue;
            double curr = Double.parseDouble(inst.strike);
            if(curr <= price) {
                ans = inst; // ITM CE
            } else {
                if(optionType.equals("PE")) ans = inst; // ITM PE
                break;
            }
        }
        return ans;
    }
    public static HistoricalData getPreviousCandle(KiteConnect kiteConnect, long token, int fromMinus, int toMinus, String tfCandle) throws IOException, KiteException {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).truncatedTo(ChronoUnit.MINUTES);
        if(tfCandle.equals("5minute")) {
            int minutes = now.getMinute();
            int floored5Minutes = (minutes / 5) * 5;
            now = now.withMinute(floored5Minutes).withSecond(0).withNano(0);
        }
        ZonedDateTime from = now.minusMinutes(fromMinus); // IST
        ZonedDateTime to = now.minusMinutes(toMinus); // IST
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        String fromDateStr = from.format(formatter); // IST
        String toDateStr = to.format(formatter); // IST
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        Date fromDate; // IST
        Date toDate; // IST
        try {
            fromDate = sdf.parse(fromDateStr);
            toDate = sdf.parse(toDateStr);
        } catch(Exception e) {
            logger.error("Failed to parse the Date for candle information. From - {}, To - {}", fromDateStr, toDateStr);
            return new HistoricalData();
        }
        HistoricalData data = kiteConnect.getHistoricalData(
                fromDate,
                toDate,
                String.valueOf(token),
                tfCandle,
                false, true
        );
        sleepForNms(50);
        return data;
    }
    public static int getAtmStrikeIndex(ArrayList<Long> ceToks, ArrayList<Long> peToks, TickerManager tickerManager) {
        tickerManager.subscribeTokenQuote(ceToks, false);
        tickerManager.subscribeTokenQuote(peToks, false);
        sleepForNms(10000); // 10 seconds
        tickerManager.unsubscribeToken(ceToks, true);
        tickerManager.unsubscribeToken(peToks, true);
        int index = -1;
        double diff = Double.MAX_VALUE;
        for(int i=0;i<ceToks.size();i++) {
            double currDiff = Math.abs(tickerManager.getLtp(ceToks.get(i)) - tickerManager.getLtp(peToks.get(i)));
            if(currDiff < diff) {
                index = i;
                diff = currDiff;
            }
        }
        if(index == -1) return index;
        long ceToken = ceToks.get(index);
        double ceLtp = tickerManager.getLtp(ceToken);
        long peToken = peToks.get(index);
        double peLtp = tickerManager.getLtp(peToken);
        double ltpSum = ceLtp + peLtp;
        double avgSum = tickerManager.getAvg(ceToken) + tickerManager.getAvg(peToken);
        if(ltpSum + 10 > avgSum) {
            logger.info("LTP sum of {}, consisting of {} and {} is near to the average sum of {}, not executing the BNF straddle", ltpSum, ceLtp, peLtp, avgSum);
            return -1;
        }
        return index;
    }
    public static void sleepForNms(long mili) {
        try {
            Thread.sleep(mili);
        } catch (Exception e) {
            // ignore
        }
    }
    public static boolean isOrderOpen(String status) {
        return status.equals("OPEN") ||
                status.equals("TRIGGER PENDING") ||
                status.equals("AMO REQ RECEIVED");
    }
    public static boolean isIndexOrIndexFnoSymbol(String name) {
        return name.contains("NIFTY") ||
                name.contains("SENSEX") ||
                name.contains("BANKEX");
    }
    public static boolean isStockSellOption(String name, String exchange) {
        if(isIndexOrIndexFnoSymbol(name)) return false;
        if(!exchange.equals("NFO") && !exchange.equals("BFO")) return false;
        return true;
    }

    private static byte[] asByteArray(UUID uuid) {
        byte[] bytes = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bytes;
    }
}
