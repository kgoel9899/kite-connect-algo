package com.example.kite_connect_test.momentum;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClientBuilder;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sends the scanner's metrics to CloudWatch with {@code PutMetricData}.
 *
 * <h2>Why this exists alongside the EMF path</h2>
 * EMF needs the CloudWatch agent installed and configured. This does not — it is the right
 * choice when the agent is not there, when running somewhere other than EC2, or when you
 * simply want the metrics without a second moving part.
 *
 * It also does something EMF cannot. Latency is sent as a full distribution using the
 * Values and Counts form rather than as precomputed percentiles, so CloudWatch keeps the
 * shape and computes the statistic at query time. An alarm can be moved from p99 to p99.9,
 * or a dashboard can show p50 and p99 together, without this application changing.
 *
 * <h2>Threading</h2>
 * The heartbeat that triggers this runs on Spring's shared task scheduler, which is
 * single-threaded in this application — a blocking API call there would stall
 * CandleService and every NiftyStrategyService cron. So the call is handed to a dedicated
 * single thread with a small bounded queue, and if CloudWatch is slow the metrics are
 * dropped rather than allowed to back up. Metrics are the first thing that should be shed
 * under pressure, never the cause of it.
 */
@Component
public class MomentumCloudWatchPublisher {

    private static final Logger logger = LoggerFactory.getLogger(MomentumCloudWatchPublisher.class);

    /** PutMetricData accepts at most 150 values per metric in the Values/Counts form. */
    private static final int MAX_DISTRIBUTION_VALUES = 150;
    /** A request may carry 1000 metrics; this is nowhere near it, but bound it anyway. */
    private static final int MAX_METRICS_PER_REQUEST = 1000;

    private final MomentumProperties props;
    private final MomentumAggregator aggregator;
    private final MomentumOrderExecutor executor;

    private volatile CloudWatchClient client;
    private final AtomicBoolean clientFailed = new AtomicBoolean(false);

    /**
     * Depth of 2: one publish in flight and one waiting. A deeper queue would only mean
     * sending metrics that describe a minute long past.
     */
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2),
            r -> {
                Thread t = new Thread(r, "momentum-cloudwatch");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private final Map<String, Long> previousTotals = new java.util.concurrent.ConcurrentHashMap<>();

    public MomentumCloudWatchPublisher(MomentumProperties props,
                                       MomentumAggregator aggregator,
                                       MomentumOrderExecutor executor) {
        this.props = props;
        this.aggregator = aggregator;
        this.executor = executor;
    }

    /** Assembles on the calling thread, sends on its own. Returns immediately. */
    public void publish() {
        if (props.getMetricsMode() != MomentumProperties.MetricsMode.CLOUDWATCH) return;
        if (clientFailed.get()) return;
        try {
            List<MetricDatum> data = buildMetricData();
            if (data.isEmpty()) return;
            sender.execute(() -> send(data));
        } catch (Exception e) {
            logger.error("Failed to assemble CloudWatch metrics", e);
        }
    }

    private void send(List<MetricDatum> data) {
        try {
            CloudWatchClient cw = client();
            if (cw == null) return;
            cw.putMetricData(PutMetricDataRequest.builder()
                    .namespace(props.getMetricsNamespace())
                    .metricData(data)
                    .build());
        } catch (Exception e) {
            // Never retried: by the next heartbeat there is fresher data to send, and a
            // retry would only compete with it.
            logger.error("PutMetricData failed ({} metrics)", data.size(), e);
        }
    }

    private CloudWatchClient client() {
        CloudWatchClient c = client;
        if (c != null) return c;
        synchronized (this) {
            if (client != null) return client;
            try {
                CloudWatchClientBuilder b = CloudWatchClient.builder();
                if (props.getAwsRegion() != null && !props.getAwsRegion().isBlank()) {
                    b = b.region(Region.of(props.getAwsRegion().trim()));
                }
                client = b.build();
                logger.info("CloudWatch client ready; publishing to namespace {}",
                        props.getMetricsNamespace());
                return client;
            } catch (Exception e) {
                // Usually no region resolvable, or no credentials. Stop trying rather than
                // logging an identical stack trace every minute for the rest of the day.
                clientFailed.set(true);
                logger.error("Could not build the CloudWatch client; metrics are disabled "
                        + "for this run. Set momentum.aws-region or check the instance role.", e);
                return null;
            }
        }
    }

    // ------------------------------------------------------------------------

    private List<MetricDatum> buildMetricData() {
        Map<String, Object> health = aggregator.health();
        Map<String, Object> agg = aggregator.stats();
        Map<String, Object> exec = executor.stats();

        Dimension env = Dimension.builder()
                .name("Environment").value(props.getMetricsEnvironment()).build();
        Instant now = Instant.now();
        List<MetricDatum> data = new ArrayList<>();

        // ---- latency as distributions, so CloudWatch owns the percentiles ----
        distribution(data, env, now, "ProcessingLag", aggregator.processingLagRolling());
        distribution(data, env, now, "FeedLatency", aggregator.feedLatencyRolling());
        distribution(data, env, now, "SealDelay", aggregator.sealDelayRolling());

        // ---- tick pipeline ----
        scalar(data, env, now, "TicksIngested", delta("ticksIngested", agg), StandardUnit.COUNT);
        scalar(data, env, now, "TicksDropped", delta("ticksDroppedQueueFull", agg), StandardUnit.COUNT);
        scalar(data, env, now, "TicksPerSecond", num(agg.get("ticksPerSecond")), StandardUnit.COUNT_SECOND);

        @SuppressWarnings("unchecked")
        Map<String, Object> queue = (Map<String, Object>) health.get("queue");
        scalar(data, env, now, "QueueDepth", num(queue.get("currentDepth")), StandardUnit.COUNT);
        scalar(data, env, now, "QueuePeakUtilisation",
                num(queue.get("peakUtilisationPercent")), StandardUnit.PERCENT);

        // ---- data quality ----
        scalar(data, env, now, "LateTicksDropped", delta("lateTicksDroppedAfterSeal", agg), StandardUnit.COUNT);
        scalar(data, env, now, "OverdueSeals", delta("overdueSeals", agg), StandardUnit.COUNT);
        scalar(data, env, now, "SyntheticTimestamps", delta("syntheticTimestamps", agg), StandardUnit.COUNT);
        scalar(data, env, now, "CandlesSealed", delta("candlesSealed", agg), StandardUnit.COUNT);
        scalar(data, env, now, "TrackedInstruments", num(agg.get("trackedTokens")), StandardUnit.COUNT);

        // ---- strategy ----
        scalar(data, env, now, "SignalsEmitted", delta("signalsEmitted", agg), StandardUnit.COUNT);
        scalar(data, env, now, "EntriesPlaced", delta("entriesPlaced", exec), StandardUnit.COUNT);
        scalar(data, env, now, "EntriesFilled", delta("entriesFilled", exec), StandardUnit.COUNT);
        scalar(data, env, now, "OrdersRejected", delta("ordersRejected", exec), StandardUnit.COUNT);
        scalar(data, env, now, "OpenPositions", num(exec.get("openPositions")), StandardUnit.COUNT);
        scalar(data, env, now, "PendingEntries", num(exec.get("pendingEntries")), StandardUnit.COUNT);
        scalar(data, env, now, "ClosedTrades", num(exec.get("closedTrades")), StandardUnit.COUNT);
        scalar(data, env, now, "NetPnl", num(exec.get("netPnl")), StandardUnit.NONE);

        // ---- the ones that should never be non-zero ----
        scalar(data, env, now, "UnprotectedPositions",
                num(exec.get("unprotectedPositions")), StandardUnit.COUNT);
        scalar(data, env, now, "SkippedNoMargin", delta("skippedNoMargin", exec), StandardUnit.COUNT);

        // ---- state ----
        scalar(data, env, now, "RealOrdersEnabled",
                Boolean.TRUE.equals(exec.get("realOrdersEnabled")) ? 1 : 0, StandardUnit.NONE);
        scalar(data, env, now, "AggregatorRunning",
                Boolean.TRUE.equals(agg.get("running")) ? 1 : 0, StandardUnit.NONE);

        return data.size() > MAX_METRICS_PER_REQUEST
                ? data.subList(0, MAX_METRICS_PER_REQUEST) : data;
    }

    private static void scalar(List<MetricDatum> out, Dimension env, Instant t,
                               String name, double value, StandardUnit unit) {
        out.add(MetricDatum.builder()
                .metricName(name).dimensions(env).timestamp(t)
                .unit(unit).value(value)
                .build());
    }

    /**
     * Sends the histogram itself. An interval that measured nothing sends no datapoint at
     * all rather than a zero, which would read as perfect performance.
     */
    private static void distribution(List<MetricDatum> out, Dimension env, Instant t,
                                     String name, LatencyHistogram histogram) {
        LatencyHistogram.Distribution d = histogram.distribution(MAX_DISTRIBUTION_VALUES);
        if (d.isEmpty()) return;
        out.add(MetricDatum.builder()
                .metricName(name).dimensions(env).timestamp(t)
                .unit(StandardUnit.MILLISECONDS)
                .values(d.values()).counts(d.counts())
                .build());
    }

    /** Change since the previous heartbeat; the first call reports 0, not the total. */
    private double delta(String key, Map<String, Object> source) {
        long now = (long) num(source.get(key));
        Long before = previousTotals.put(key, now);
        if (before == null) return 0;
        long d = now - before;
        return d < 0 ? 0 : d;
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }

    @PreDestroy
    void shutdown() {
        sender.shutdownNow();
        CloudWatchClient c = client;
        if (c != null) c.close();
    }
}
