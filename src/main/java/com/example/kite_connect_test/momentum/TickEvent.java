package com.example.kite_connect_test.momentum;

/** Preallocated ring-buffer slot. Reused for every tick, so the hot path makes no garbage. */
public final class TickEvent {
    long token;
    double ltp;
    long receivedAtMillis;
    int shard;

    void set(long token, double ltp, long receivedAtMillis, int shard) {
        this.token = token;
        this.shard = shard;
        this.ltp = ltp;
        this.receivedAtMillis = receivedAtMillis;
    }
}
