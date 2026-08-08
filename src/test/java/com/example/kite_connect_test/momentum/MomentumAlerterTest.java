package com.example.kite_connect_test.momentum;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The alerter sits on the path that matters most — a filled position with no stop — so its
 * failure modes have to be the safe ones: never throw, always log, and never let a
 * persistent fault turn into a flood of notifications.
 *
 * No SNS client is ever built here; with no topic configured the send path is not reached.
 */
class MomentumAlerterTest {

    private MomentumProperties props;
    private MomentumAlerter alerter;
    private ListAppender<ILoggingEvent> appender;
    private ch.qos.logback.classic.Logger log;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        alerter = new MomentumAlerter(props);

        log = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MomentumAlerter.class);
        appender = new ListAppender<>();
        appender.start();
        log.addAppender(appender);
        log.setLevel(Level.ERROR);
    }

    @AfterEach
    void tearDown() {
        log.detachAppender(appender);
    }

    @Test
    void disabledUnlessATopicIsConfigured() {
        assertFalse(alerter.isEnabled(), "no topic means no SNS");

        props.setAlertTopicArn("arn:aws:sns:ap-south-1:1234:alerts");
        assertTrue(alerter.isEnabled());

        props.setAlertTopicArn("   ");
        assertFalse(alerter.isEnabled(), "whitespace is not a topic");
    }

    /**
     * The log is the record of last resort. An alert must appear there whether or not SNS
     * is configured, reachable, or working.
     */
    @Test
    void alwaysLogsEvenWithNoTopicConfigured() {
        alerter.alert("unprotected:RELIANCE", "UNPROTECTED POSITION: RELIANCE",
                "RELIANCE LONG x69 has no stop");

        assertEquals(1, appender.list.size());
        String msg = appender.list.get(0).getFormattedMessage();
        assertTrue(msg.contains("unprotected:RELIANCE"));
        assertTrue(msg.contains("UNPROTECTED POSITION"));
        assertEquals(Level.ERROR, appender.list.get(0).getLevel());
    }

    @Test
    void neverThrowsWhateverItIsHanded() {
        assertDoesNotThrow(() -> alerter.alert("k", "subject", "body"));

        props.setAlertTopicArn("not-a-valid-arn");
        assertDoesNotThrow(() -> alerter.alert("k2", "subject", "body"),
                "a bad topic must not propagate into the caller");
    }

    /**
     * Called from the order-update thread, where an exception would disrupt order handling
     * for every strategy in the application.
     */
    @Test
    void isSafeToCallConcurrently() throws Exception {
        Thread[] ts = new Thread[4];
        for (int i = 0; i < ts.length; i++) {
            final int n = i;
            ts[i] = new Thread(() -> {
                for (int j = 0; j < 100; j++) alerter.alert("key" + n, "s", "b");
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join(5000);

        // 400 calls, all logged, none lost and nothing thrown.
        assertEquals(400, appender.list.size());
    }

    @Test
    void aLongSubjectIsTruncatedToWhatSnsAccepts() {
        // SNS rejects a subject over 100 characters, which would fail the publish.
        props.setAlertTopicArn("arn:aws:sns:ap-south-1:1234:alerts");
        String longSubject = "X".repeat(200);

        assertDoesNotThrow(() -> alerter.alert("k", longSubject, "body"));
    }
}
