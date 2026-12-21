package com.example.kite_connect_test.momentum;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One momentum trade. Mutated from the shard thread (trailing), the order-update thread
 * (fills) and the order workers, so every change goes through {@code synchronized (this)}.
 */
public final class MomentumPosition {

    public enum Status { PENDING_ENTRY, OPEN, EXITING, CLOSED }

    final String id;
    final MomentumSymbol symbol;
    final boolean isLong;
    final double signalPrice;
    final double referencePrice;
    final long signalAtMillis;
    final boolean live;

    int requestedQty;
    int qty;
    double entryPrice;
    String entryOrderId;
    long entryPlacedAtMillis;
    /** Breakout entry: enter only once the price reaches this (0 means enter at once). */
    double entryTrigger;
    /** Breakout entry: give up waiting at this time. */
    long entryWaitUntilMillis;
    /** Breakout entry (live): the SL entry order has triggered and now rests as a limit. */
    boolean entryTriggered;
    /** Paper trade taken after paper losses reached the daily loss limit, when real trading would have stopped. */
    boolean afterLossLimit;
    /** The stock's liquidity when the signal came, for the trades CSV; null when unknown. */
    Liquidity liquidity;

    /**
     * spreadPct: gap between best buy and sell; depthQty: quantity in the top 5 levels the entry trades against
     * (NaN/-1 when no order book was seen); tradedAtPickRupees: traded value at the 9:55 pick; tradedNowRupees:
     * volume traded today x last price at the signal.
     */
    record Liquidity(double spreadPct, long depthQty, double tradedAtPickRupees, double tradedNowRupees) {}

    /** The signal candle behind a trade or a skipped signal: its start, open-to-close move, volume and that volume over the biggest before it (NaN if unknown). */
    record SignalFacts(long candleStartMillis, double movePct, long volume, double volumeX, Liquidity liquidity) {}

    SignalFacts facts;

    /** Stop in percent of entry; -2 means 2% against the trade. */
    double stopPct;
    double stopTrigger;
    String stopOrderId;
    /** Stop level the trailing rule wants; the order worker brings the broker order up to it. */
    volatile double desiredStopPct;
    /** Highest stop level a modify has been sent for; guarded by this object's lock. */
    double stopPctInFlight = Double.NEGATIVE_INFINITY;
    final AtomicBoolean stopModifyQueued = new AtomicBoolean(false);

    String exitOrderId;
    double exitPrice;
    String exitReason;
    Status status = Status.PENDING_ENTRY;
    long openedAtMillis;
    long closedAtMillis;
    double lastPrice;
    double bestProfitPct;

    /*
     * Companion paper trade with a tighter stop (tightInitialStopPct), opened at the same price and
     * quantity as this one and never sent to the broker, to compare the two stop rules. Its stop is
     * always at or above this trade's, so it closes first or together with it.
     */
    boolean tightOpen;
    boolean tightUsed;
    double tightStopPct;
    double tightStopTrigger;
    double tightExitPrice;
    String tightExitReason;
    long tightClosedAtMillis;
    double tightBestProfitPct;

    synchronized double tightPnl() {
        double ref = tightOpen ? lastPrice : tightExitPrice;
        if (!tightUsed || qty == 0 || entryPrice == 0 || ref == 0) return 0;
        return (isLong ? ref - entryPrice : entryPrice - ref) * qty;
    }

    MomentumPosition(String id, MomentumSymbol symbol, boolean isLong, double signalPrice,
                     double referencePrice, long signalAtMillis, boolean live) {
        this.id = id;
        this.symbol = symbol;
        this.isLong = isLong;
        this.signalPrice = signalPrice;
        this.referencePrice = referencePrice;
        this.signalAtMillis = signalAtMillis;
        this.live = live;
    }

    public synchronized double pnl() {
        double ref = status == Status.CLOSED ? exitPrice : lastPrice;
        if (qty == 0 || entryPrice == 0 || ref == 0) return 0;
        return (isLong ? ref - entryPrice : entryPrice - ref) * qty;
    }

    public synchronized MomentumPositionView view() {
        return new MomentumPositionView(id, symbol.tradingSymbol(), isLong ? "BUY" : "SELL", qty,
                entryPrice, stopPct, stopTrigger, lastPrice, exitPrice, status.name(), exitReason,
                Math.round(pnl() * 100) / 100.0, live, openedAtMillis > 0 ? openedAtMillis : signalAtMillis, closedAtMillis,
                afterLossLimit, tightUsed, tightOpen, tightStopPct, tightStopTrigger, tightExitPrice, tightExitReason,
                Math.round(tightPnl() * 100) / 100.0);
    }

    public record MomentumPositionView(String id, String symbol, String side, int qty, double entryPrice,
                                       double stopPct, double stopTrigger, double lastPrice, double exitPrice,
                                       String status, String exitReason, double pnl, boolean live,
                                       long openedAtMillis, long closedAtMillis, boolean afterLossLimit,
                                       boolean tightUsed, boolean tightOpen, double tightStopPct, double tightStopTrigger,
                                       double tightExitPrice, String tightExitReason, double tightPnl) {}
}
