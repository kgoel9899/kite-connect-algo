package com.example.kite_connect_test.momentum;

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
        OrderParams p = base(tradingSymbol, isBuy, qty);
        p.orderType = Constants.ORDER_TYPE_LIMIT;
        p.price = price;
        return place(p);
    }

    @Override
    public String placeStopLimit(String tradingSymbol, boolean isBuy, int qty, double trigger, double limit) throws Exception {
        OrderParams p = base(tradingSymbol, isBuy, qty);
        p.orderType = Constants.ORDER_TYPE_SL;
        p.triggerPrice = trigger;
        p.price = limit;
        return place(p);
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

    private OrderParams base(String tradingSymbol, boolean isBuy, int qty) {
        OrderParams p = new OrderParams();
        p.exchange = Constants.EXCHANGE_NSE;
        p.tradingsymbol = tradingSymbol;
        p.transactionType = isBuy ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        p.product = Constants.PRODUCT_MIS;
        p.quantity = qty;
        p.validity = Constants.VALIDITY_DAY;
        p.tag = TAG;
        return p;
    }

    private String place(OrderParams p) throws Exception {
        try {
            return kiteConnect.placeOrder(p, Constants.VARIETY_REGULAR).orderId;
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
