package com.example.kite_connect_test.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class LoginAttemptsTest {

    static final class MovingClock extends Clock {
        long millis = 1_000_000;
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }

    @Test
    void fifthWrongPasswordLocksThatIpForFifteenMinutes() {
        MovingClock clock = new MovingClock();
        LoginAttempts a = new LoginAttempts(5, Duration.ofMinutes(15), clock);
        for (int i = 0; i < 4; i++) assertFalse(a.failed("1.1.1.1"));
        assertEquals(0, a.lockedForMillis("1.1.1.1"));
        assertTrue(a.failed("1.1.1.1"));
        assertEquals(15 * 60_000, a.lockedForMillis("1.1.1.1"));
        assertEquals(0, a.lockedForMillis("2.2.2.2"));
        clock.millis += 15 * 60_000;
        assertEquals(0, a.lockedForMillis("1.1.1.1"));
    }

    @Test
    void countStartsOverAfterAQuietSpellOrALogin() {
        MovingClock clock = new MovingClock();
        LoginAttempts a = new LoginAttempts(5, Duration.ofMinutes(15), clock);
        for (int i = 0; i < 4; i++) a.failed("1.1.1.1");
        clock.millis += 15 * 60_000;
        assertFalse(a.failed("1.1.1.1"));
        for (int i = 0; i < 3; i++) a.failed("1.1.1.1");
        a.succeeded("1.1.1.1");
        assertFalse(a.failed("1.1.1.1"));
    }
}
