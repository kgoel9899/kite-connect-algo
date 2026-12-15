package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Order;

/**
 * The few broker calls the momentum strategy makes. Kept behind an interface so the whole
 * order lifecycle can be exercised in tests without a Kite account.
 * Every call blocks on HTTP and is only ever made from an order worker thread.
 */
public interface MomentumBroker {

    /** Intraday (MIS) limit order on NSE. Returns the Kite order ID. */
    String placeLimit(String tradingSymbol, boolean isBuy, int qty, double price) throws Exception;

    /** Intraday SL-limit order: triggers at {@code trigger}, then rests at {@code limit}. */
    String placeStopLimit(String tradingSymbol, boolean isBuy, int qty, double trigger, double limit) throws Exception;

    void modifyStopLimit(String orderId, int qty, double trigger, double limit) throws Exception;

    void modifyLimit(String orderId, int qty, double price) throws Exception;

    void cancel(String orderId) throws Exception;

    /** Latest state of an order from the order history. */
    Order latest(String orderId) throws Exception;
}
