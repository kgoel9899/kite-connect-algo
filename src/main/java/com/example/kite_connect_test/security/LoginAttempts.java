package com.example.kite_connect_test.security;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts wrong passwords per client IP. After {@code maxFailures} wrong tries that IP is locked out for
 * {@code lockFor}; the count also resets once {@code lockFor} passes with no new wrong try.
 */
public class LoginAttempts {

    private static final int MAX_TRACKED = 10_000;

    private final int maxFailures;
    private final Duration lockFor;
    private final Clock clock;
    private final Map<String, Entry> byIp = new ConcurrentHashMap<>();

    private static final class Entry {
        int failures;
        long lastFailureMillis;
        long lockedUntilMillis;
    }

    public LoginAttempts(int maxFailures, Duration lockFor, Clock clock) {
        this.maxFailures = maxFailures;
        this.lockFor = lockFor;
        this.clock = clock;
    }

    /** Milliseconds this IP stays locked, or 0 if it may try. */
    public long lockedForMillis(String ip) {
        Entry e = byIp.get(ip);
        if (e == null) return 0;
        synchronized (e) {
            return Math.max(0, e.lockedUntilMillis - clock.millis());
        }
    }

    /** Records a wrong password; returns true if this try locked the IP. */
    public boolean failed(String ip) {
        long now = clock.millis();
        if (byIp.size() >= MAX_TRACKED) purge(now);
        Entry e = byIp.computeIfAbsent(ip, k -> new Entry());
        synchronized (e) {
            if (now - e.lastFailureMillis >= lockFor.toMillis()) e.failures = 0;
            e.failures++;
            e.lastFailureMillis = now;
            if (e.failures >= maxFailures) {
                e.lockedUntilMillis = now + lockFor.toMillis();
                e.failures = 0;
                return true;
            }
            return false;
        }
    }

    public void succeeded(String ip) {
        byIp.remove(ip);
    }

    private void purge(long now) {
        for (Iterator<Entry> it = byIp.values().iterator(); it.hasNext(); ) {
            Entry e = it.next();
            synchronized (e) {
                if (e.lockedUntilMillis <= now && now - e.lastFailureMillis >= lockFor.toMillis()) it.remove();
            }
        }
    }
}
