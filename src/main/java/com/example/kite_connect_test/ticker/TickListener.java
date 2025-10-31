package com.example.kite_connect_test.ticker;

import com.zerodhatech.models.Order;

public interface TickListener {
    void onLtpUpdate();
    void onOrderUpdate(Order order);
    void initNumericalStrategyData();
    void initEmaCrossoverData();
    void subscribeIndices();
    void placeBuyOrdersForSoldStockOptions();
}