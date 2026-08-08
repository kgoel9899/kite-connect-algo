package com.example.kite_connect_test.momentum;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.SnsClientBuilder;
import software.amazon.awssdk.services.sns.model.PublishRequest;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Immediate SNS alerts for the failures that must not wait for a CloudWatch alarm.
 *
 * A metric alarm is inherently delayed: the value has to be published on the next
 * heartbeat, CloudWatch has to ingest it, and the alarm has to evaluate its period. For
 * "there is a filled position with no stop on it" that chain can easily take two or three
 * minutes, during which a ₹1,00,000 position is unprotected. This sends within a second of
 * the code discovering the problem.
 *
 * It complements the alarms rather than replacing them. Alarms still catch the things this
 * cannot — a process that has died says nothing at all.
 *
 * Disabled unless {@code momentum.alert-topic-arn} is set. Independent of the metrics mode,
 * since alerting is worth having even with metrics off.
 */
@Component
public class MomentumAlerter {

    private static final Logger logger = LoggerFactory.getLogger(MomentumAlerter.class);
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Kolkata"));

    private final MomentumProperties props;

    private volatile SnsClient client;
    private final AtomicBoolean clientFailed = new AtomicBoolean(false);

    /** Alert key -> when it was last sent, so a persistent fault does not spam. */
    private final Map<String, Long> lastSent = new ConcurrentHashMap<>();

    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "momentum-alerter");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy());

    public MomentumAlerter(MomentumProperties props) {
        this.props = props;
    }

    public boolean isEnabled() {
        return props.getAlertTopicArn() != null && !props.getAlertTopicArn().isBlank();
    }

    /**
     * Sends an alert, at most once per {@code alert-cooldown-seconds} for a given key.
     *
     * Safe to call from any thread including the order-update thread: it only records and
     * enqueues, and the SNS call happens elsewhere. Never throws.
     *
     * @param key     dedupe key, e.g. {@code "unprotected:RELIANCE"}
     * @param subject SNS subject, truncated to 100 characters
     */
    public void alert(String key, String subject, String body) {
        // Always log it, whether or not SNS is configured -- the log is the record.
        logger.error("ALERT [{}] {} | {}", key, subject, body);
        if (!isEnabled() || clientFailed.get()) return;

        long now = System.currentTimeMillis();
        Long before = lastSent.get(key);
        if (before != null && now - before < props.getAlertCooldownSeconds() * 1000L) {
            return;
        }
        lastSent.put(key, now);

        String finalSubject = subject.length() > 100 ? subject.substring(0, 97) + "..." : subject;
        String message = body + "\n\nat " + TS.format(Instant.ofEpochMilli(now))
                + "\nenvironment: " + props.getMetricsEnvironment();

        sender.execute(() -> {
            try {
                SnsClient sns = client();
                if (sns == null) return;
                sns.publish(PublishRequest.builder()
                        .topicArn(props.getAlertTopicArn())
                        .subject(finalSubject)
                        .message(message)
                        .build());
            } catch (Exception e) {
                logger.error("Could not publish alert to SNS", e);
            }
        });
    }

    private SnsClient client() {
        SnsClient c = client;
        if (c != null) return c;
        synchronized (this) {
            if (client != null) return client;
            try {
                SnsClientBuilder b = SnsClient.builder();
                if (props.getAwsRegion() != null && !props.getAwsRegion().isBlank()) {
                    b = b.region(Region.of(props.getAwsRegion().trim()));
                }
                client = b.build();
                logger.info("SNS alerting ready; topic {}", props.getAlertTopicArn());
                return client;
            } catch (Exception e) {
                clientFailed.set(true);
                logger.error("Could not build the SNS client; alerts will only be logged "
                        + "for this run", e);
                return null;
            }
        }
    }

    @PreDestroy
    void shutdown() {
        sender.shutdownNow();
        SnsClient c = client;
        if (c != null) c.close();
    }
}
