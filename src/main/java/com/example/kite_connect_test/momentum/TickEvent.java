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

    void set(long token, double ltp, long receivedAtMillis, long exchangeAtMillis, long volume, int shard) {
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
}
