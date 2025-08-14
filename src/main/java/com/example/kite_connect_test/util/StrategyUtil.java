package com.example.kite_connect_test.util;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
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
    public static OrderParams mapLegToOrderParams(LegItem leg, boolean intraday, boolean isExiting) {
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
            Margin margins = kiteConnect.getMargins("equity");
            double available = Double.parseDouble(margins.available.cash) +
                                    Double.parseDouble(margins.available.collateral) -
                                    Double.parseDouble(margins.utilised.debits);
            CombinedMarginData combinedMarginData = kiteConnect.getCombinedMarginCalculation(params, true, false);
            double initial = combinedMarginData.initialMargin.total;
            double finalMargin = combinedMarginData.finalMargin.total;
            logger.info("Order ID: {} -> Available margin: {}. Requested margins: {}, {}", tradeItem.getTradeId(), available, initial, finalMargin);
            if(available < initial || available < finalMargin) {
                logger.error("Margins are not enough.");
                return false;
            }
        } catch(IOException | KiteException e) {
            logger.error("Exception occurred during margin calculation.");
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
            return kiteConnect.getQuote(instrumentKeys);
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
    public static List<Instrument> findStrikesInstruments(List<Instrument> instruments, double price, int howMany) {
        int ind = 0;
        for(Instrument inst : instruments) {
            double curr = Double.parseDouble(inst.strike);
            if(curr <= price) {
                ind++;
            } else {
                break;
            }
        }
        List<Instrument> ans = new ArrayList<>();
        for(int i=ind-howMany*2;i<ind+howMany*2;i++) {
            ans.add(instruments.get(i));
        }
        return ans;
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
        return kiteConnect.getHistoricalData(
                fromDate,
                toDate,
                String.valueOf(token),
                tfCandle,
                false, true
        );
    }

    private static byte[] asByteArray(UUID uuid) {
        byte[] bytes = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bytes;
    }
}
