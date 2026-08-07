package com.example.kite_connect_test.ticker;

import com.zerodhatech.models.Order;

/**
 * Callbacks from the ticker. The methods are defaulted so a listener that only cares
 * about one of them (the momentum executor only wants order updates) does not have to
 * carry stubs for the rest.
 */
public interface TickListener {
    default void onLtpUpdate() { }
    default void onOrderUpdate(Order order) { }
    default void initNumericalStrategyData() { }
    default void initEmaCrossoverData() { }
    default void subscribeIndices() { }
    default void placeBuyOrdersForSoldStockOptions() { }
}
