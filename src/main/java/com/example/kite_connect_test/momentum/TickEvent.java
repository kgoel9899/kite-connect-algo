package com.example.kite_connect_test.momentum;

/** Preallocated ring-buffer slot. Reused for every tick, so the hot path makes no garbage. */
public final class TickEvent {
    long token;
    double ltp;
    long receivedAtMillis;
    /** Exchange timestamp of the tick, 0 when the mode does not carry one (LTP mode). Second resolution. */
    long exchangeAtMillis;
    /** Volume traded today, 0 in LTP mode. */
    long volume;
    int shard;
    /** Not a tick: tells the shard to close every signal candle that ended at or before closeCandlesAt. */
    boolean closeCandles;
    long closeCandlesAt;

    void set(long token, double ltp, long receivedAtMillis, long exchangeAtMillis, long volume, int shard) {
        this.closeCandles = false;
        this.token = token;
        this.shard = shard;
        this.ltp = ltp;
        this.receivedAtMillis = receivedAtMillis;
        this.exchangeAtMillis = exchangeAtMillis;
        this.volume = volume;
    }

    void set(long token, double ltp, long receivedAtMillis, int shard) {
        set(token, ltp, receivedAtMillis, 0, 0, shard);
    }

    void setCloseCandles(long cutoffMillis, long nowMillis, int shard) {
        set(-1, 0, nowMillis, 0, 0, shard);
        this.closeCandles = true;
        this.closeCandlesAt = cutoffMillis;
    }
}
