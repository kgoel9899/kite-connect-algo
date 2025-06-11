package com.example.kite_connect_test;

import com.zerodhatech.models.Instrument;

public class Leg {
    public final Instrument instrument;
    public final double entryPrice;
    public Double exitPrice;
    public final int qty;
    public final String buysell;
    public Boolean closed;

    public Leg(Instrument instrument, double entryPrice, int qty, String buysell) {
        this.instrument = instrument;
        this.entryPrice = entryPrice;
        this.qty = qty;
        this.buysell = buysell;
        this.closed = false;
    }

    public void close(double exitPrice) {
        this.exitPrice = exitPrice;
        this.closed = true;
    }

    public double getPnL() {
        if (exitPrice == null) return 0;
        double diff = buysell.equals("SELL") ? entryPrice - exitPrice : exitPrice - entryPrice;
        return diff * qty;
    }

    public String getSymbol() {
        return instrument.tradingsymbol;
    }

    @Override
    public String toString() {
        return buysell + " " + getSymbol() +
                " @ " + entryPrice +
                " and quantity = " + qty;
    }
}