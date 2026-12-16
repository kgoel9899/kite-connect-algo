package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.model.LegItem;
import com.example.kite_connect_test.util.StrategyUtil;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Sends the momentum strategy's orders to Kite. Every order is a LIMIT or SL (limit) order,
 * never MARKET: since April 2026 the exchanges reject algo MARKET and SL-M orders that carry
 * no market protection, and a marketable limit caps slippage in a fast move anyway.
 *
 * <p>New entry, stop and exit orders go through KG's own {@link StrategyUtil#placeRealLimitOrder} and
 * {@link StrategyUtil#placeRealSLOrder}, the same code the Nifty strategy uses. StrategyUtil has no
 * modify call, so trailing a stop and re-pricing an exit modify the order here.</p>
 *
 * <p>Orders are tagged {@code momentum}. NiftyStrategyService treats that tag like its own
 * {@code algoOrder}: its order-update handler ignores them, and its 3:15 PM square-off does not
 * cancel them, so momentum's stop orders stay in place.</p>
 */
@Component
public class KiteMomentumBroker implements MomentumBroker {

    public static final String TAG = "momentum";

    private final KiteConnect kiteConnect;

    public KiteMomentumBroker(KiteConnect kiteConnect) {
        this.kiteConnect = kiteConnect;
    }

    @Override
    public String placeLimit(String tradingSymbol, boolean isBuy, int qty, double price) throws Exception {
        String orderId = StrategyUtil.placeRealLimitOrder(Constants.EXCHANGE_NSE, tradingSymbol, isBuy, true,
                price, qty, TAG, kiteConnect);
        if (orderId == null || orderId.isEmpty()) {
            throw new Exception("limit order for " + tradingSymbol + " was not placed (see the StrategyUtil error above)");
        }
        return orderId;
    }

    @Override
    public String placeStopLimit(String tradingSymbol, boolean isBuy, int qty, double trigger, double limit) throws Exception {
        // StrategyUtil.placeRealSLOrder takes the position's leg and places the opposite side
        LegItem leg = new LegItem();
        leg.setExchange(Constants.EXCHANGE_NSE);
        leg.setSymbol(tradingSymbol);
        leg.setQty(qty);
        leg.setBuysell(isBuy ? "SELL" : "BUY");
        String orderId = StrategyUtil.placeRealSLOrder(leg, true, trigger, limit, TAG, kiteConnect);
        if (orderId == null || orderId.isEmpty()) {
            throw new Exception("SL order for " + tradingSymbol + " was not placed (see the StrategyUtil error above)");
        }
        return orderId;
    }

    @Override
    public void modifyStopLimit(String orderId, int qty, double trigger, double limit) throws Exception {
        OrderParams p = new OrderParams();
        p.orderType = Constants.ORDER_TYPE_SL;
        p.quantity = qty;
        p.triggerPrice = trigger;
        p.price = limit;
        p.validity = Constants.VALIDITY_DAY;
        modify(orderId, p);
    }

    @Override
    public void modifyLimit(String orderId, int qty, double price) throws Exception {
        OrderParams p = new OrderParams();
        p.orderType = Constants.ORDER_TYPE_LIMIT;
        p.quantity = qty;
        p.price = price;
        p.validity = Constants.VALIDITY_DAY;
        modify(orderId, p);
    }

    @Override
    public void cancel(String orderId) throws Exception {
        try {
            kiteConnect.cancelOrder(orderId, Constants.VARIETY_REGULAR);
        } catch (KiteException e) {
            throw new Exception("Kite " + e.code + ": " + e.message, e);
        }
    }

    @Override
    public Order latest(String orderId) throws Exception {
        try {
            List<Order> history = kiteConnect.getOrderHistory(orderId);
            return history.get(history.size() - 1);
        } catch (KiteException e) {
            throw new Exception("Kite " + e.code + ": " + e.message, e);
        }
    }

    private void modify(String orderId, OrderParams p) throws Exception {
        try {
            kiteConnect.modifyOrder(orderId, p, Constants.VARIETY_REGULAR);
        } catch (KiteException e) {
            throw new Exception("Kite " + e.code + ": " + e.message, e);
        }
    }
}
