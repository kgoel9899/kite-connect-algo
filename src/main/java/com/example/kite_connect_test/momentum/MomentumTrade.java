package com.example.kite_connect_test.momentum;

/**
 * One trade's full lifecycle, from the signal that proposed it to the price it exited at.
 *
 * This is the record the strategy is judged on, so every field that would be needed to
 * reconstruct what happened is kept: what the signal saw, where the entry rested, what it
 * actually filled at, how the stop moved, and how the position was closed.
 *
 * Written by the executor thread and the ticker's order-update thread. Transitions go
 * through the synchronized methods; the volatile fields make the values visible to the
 * REST endpoints without further locking.
 */
public final class MomentumTrade {

    public enum State {
        /** Entry stop order resting at the exchange, not yet triggered. */
        ENTRY_PENDING,
        /** Entry filled, position held. */
        OPEN,
        /** Position closed; pnl is final. */
        CLOSED,
        /** Entry never filled, or was rejected. No position was taken. */
        ABORTED
    }

    // ---- identity ----------------------------------------------------------
    private final String tradeId;
    private final long instrumentToken;
    private final String tradingSymbol;
    private final String exchange;
    private final boolean buy;

    // ---- what the signal saw -----------------------------------------------
    private final long signalAtMs;
    private final long signalWindowStartMs;
    private final double signalMovePercent;
    private final double signalCandleHigh;
    private final double signalCandleLow;
    private final long signalVolume;
    private final long previousVolume;

    // ---- entry -------------------------------------------------------------
    private volatile String entryOrderId;
    private volatile double entryTrigger;
    private volatile double entryLimit;
    private volatile int requestedQuantity;
    private volatile long entryPlacedAtMs;
    private volatile long entryFilledAtMs;
    private volatile double entryPrice;
    private volatile int filledQuantity;

    // ---- stop --------------------------------------------------------------
    private volatile String stopOrderId;
    private volatile double initialStopTrigger;
    private volatile double stopTrigger;
    private volatile int trailCount;
    private volatile int stopPlacementAttempts;

    // ---- exit --------------------------------------------------------------
    private volatile String exitOrderId;
    private volatile long exitAtMs;
    private volatile double exitPrice;
    private volatile int exitQuantity;
    private volatile String exitReason = "";

    private volatile State state = State.ENTRY_PENDING;
    private volatile String abortReason = "";

    public MomentumTrade(String tradeId, MomentumSignal signal, String tradingSymbol, String exchange) {
        this.tradeId = tradeId;
        this.instrumentToken = signal.instrumentToken();
        this.tradingSymbol = tradingSymbol;
        this.exchange = exchange;
        this.buy = signal.isUp();
        this.signalAtMs = signal.sealedAtMs();
        this.signalWindowStartMs = signal.bucketStartMs();
        this.signalMovePercent = signal.movePercent();
        this.signalCandleHigh = signal.candleHigh();
        this.signalCandleLow = signal.candleLow();
        this.signalVolume = signal.candleVolume();
        this.previousVolume = signal.prevCandleVolume();
    }

    // ---- transitions -------------------------------------------------------

    public synchronized void onEntryPlaced(String orderId, double trigger, double limit, int qty) {
        this.entryOrderId = orderId;
        this.entryTrigger = trigger;
        this.entryLimit = limit;
        this.requestedQuantity = qty;
        this.entryPlacedAtMs = System.currentTimeMillis();
    }

    public synchronized void onEntryFilled(double price, int qty, long atMs) {
        this.entryPrice = price;
        this.filledQuantity = qty;
        this.entryFilledAtMs = atMs;
        this.state = State.OPEN;
    }

    public synchronized void onAborted(String reason) {
        if (state == State.OPEN || state == State.CLOSED) return;
        this.abortReason = reason;
        this.state = State.ABORTED;
    }

    public synchronized void onStopPlaced(String orderId, double trigger) {
        this.stopOrderId = orderId;
        this.stopTrigger = trigger;
        if (this.initialStopTrigger == 0) this.initialStopTrigger = trigger;
    }

    public synchronized void onStopTrailed(double trigger) {
        this.stopTrigger = trigger;
        this.trailCount++;
    }

    public synchronized int recordStopAttempt() {
        return ++stopPlacementAttempts;
    }

    public synchronized void onExitFilled(String orderId, double price, int qty, String reason, long atMs) {
        if (state == State.CLOSED) return;
        this.exitOrderId = orderId;
        this.exitPrice = price;
        this.exitQuantity = qty;
        this.exitReason = reason;
        this.exitAtMs = atMs;
        this.state = State.CLOSED;
    }

    // ---- derived -----------------------------------------------------------

    /** Position value at entry. */
    public double entryValue() {
        return entryPrice * filledQuantity;
    }

    /** Position value at exit. */
    public double exitValue() {
        return exitPrice * exitQuantity;
    }

    /** Gross P&L before charges. Negative for a long that exited lower. */
    public double grossPnl() {
        if (state != State.CLOSED || filledQuantity == 0) return 0;
        int qty = Math.min(filledQuantity, exitQuantity);
        return buy ? (exitPrice - entryPrice) * qty : (entryPrice - exitPrice) * qty;
    }

    public double pnlPercent() {
        double basis = entryPrice * Math.min(filledQuantity, exitQuantity);
        return basis <= 0 ? 0 : grossPnl() / basis * 100.0;
    }

    public long holdingSeconds() {
        if (entryFilledAtMs == 0 || exitAtMs == 0) return 0;
        return (exitAtMs - entryFilledAtMs) / 1000;
    }

    /** Distance from entry to the initial stop, as a percentage of entry. The risk taken. */
    public double initialRiskPercent() {
        if (entryPrice <= 0 || initialStopTrigger <= 0) return 0;
        return Math.abs(entryPrice - initialStopTrigger) / entryPrice * 100.0;
    }

    // ---- accessors ---------------------------------------------------------

    public String getTradeId() { return tradeId; }
    public long getInstrumentToken() { return instrumentToken; }
    public String getTradingSymbol() { return tradingSymbol; }
    public String getExchange() { return exchange; }
    public boolean isBuy() { return buy; }
    public long getSignalAtMs() { return signalAtMs; }
    public long getSignalWindowStartMs() { return signalWindowStartMs; }
    public double getSignalMovePercent() { return signalMovePercent; }
    public double getSignalCandleHigh() { return signalCandleHigh; }
    public double getSignalCandleLow() { return signalCandleLow; }
    public long getSignalVolume() { return signalVolume; }
    public long getPreviousVolume() { return previousVolume; }
    public String getEntryOrderId() { return entryOrderId; }
    public double getEntryTrigger() { return entryTrigger; }
    public double getEntryLimit() { return entryLimit; }
    public int getRequestedQuantity() { return requestedQuantity; }
    public long getEntryPlacedAtMs() { return entryPlacedAtMs; }
    public long getEntryFilledAtMs() { return entryFilledAtMs; }
    public double getEntryPrice() { return entryPrice; }
    public int getFilledQuantity() { return filledQuantity; }
    public String getStopOrderId() { return stopOrderId; }
    public double getInitialStopTrigger() { return initialStopTrigger; }
    public double getStopTrigger() { return stopTrigger; }
    public int getTrailCount() { return trailCount; }
    public String getExitOrderId() { return exitOrderId; }
    public long getExitAtMs() { return exitAtMs; }
    public double getExitPrice() { return exitPrice; }
    public int getExitQuantity() { return exitQuantity; }
    public String getExitReason() { return exitReason; }
    public State getState() { return state; }
    public String getAbortReason() { return abortReason; }
}
