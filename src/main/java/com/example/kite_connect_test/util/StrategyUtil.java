package com.example.kite_connect_test.util;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.model.TradeItem;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.CombinedMarginData;
import com.zerodhatech.models.Margin;
import com.zerodhatech.models.MarginCalculationParams;
import com.zerodhatech.models.OrderParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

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
    public static boolean IsMarginEnough(TradeItem tradeItem, KiteConnect kiteConnect) {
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

    private static byte[] asByteArray(UUID uuid) {
        byte[] bytes = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bytes;
    }
}
