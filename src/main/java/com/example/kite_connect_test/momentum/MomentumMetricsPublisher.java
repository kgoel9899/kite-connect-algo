package com.example.kite_connect_test.momentum;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Publishes the scanner's health to CloudWatch as an Embedded Metric Format log line.
 *
 * <h2>Why EMF and not the SDK</h2>
 * The obvious approach is {@code PutMetricData} from inside the application. That means an
 * AWS SDK dependency, credentials to manage, a network round trip on a thread that has
 * better things to do, a failure mode when CloudWatch is slow, and a per-call charge.
 *
 * EMF avoids all of it. The application writes one JSON line to a log file in a documented
 * shape; the CloudWatch agent -- which is already shipping these logs -- delivers it, and
 * CloudWatch Logs turns it into metrics on ingestion. No SDK, no credentials in the app, no
 * network call, and nothing to fail. The line is still human-readable in the log if
 * CloudWatch is not in the picture at all.
 *
 * <h2>Counters are published as deltas</h2>
 * The internal counters are monotonic totals for the session, which alarm badly: "ticks
 * dropped is 400" says nothing about whether it is still happening. Each is published as
 * the change since the previous heartbeat, so a CloudWatch alarm on Sum over 5 minutes
 * means "dropped in the last 5 minutes", which is the question worth alarming on.
 *
 * @see <a href="https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch_Embedded_Metric_Format_Specification.html">EMF specification</a>
 */
@Component
public class MomentumMetricsPublisher {

    /** Routed to its own file by logback so the EMF lines are not mixed with prose. */
    private static final Logger METRICS = LoggerFactory.getLogger("MOMENTUM_METRICS");
    private static final Logger logger = LoggerFactory.getLogger(MomentumMetricsPublisher.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MS = "Milliseconds";
    private static final String COUNT = "Count";
    private static final String PER_SEC = "Count/Second";
    private static final String PERCENT = "Percent";
    private static final String NONE = "None";

    private final MomentumProperties props;
    private final MomentumAggregator aggregator;
    private final MomentumOrderExecutor executor;

    /** Previous totals, so monotonic counters can be published as per-interval deltas. */
    private final Map<String, Long> previousTotals = new LinkedHashMap<>();

    public MomentumMetricsPublisher(MomentumProperties props,
                                    MomentumAggregator aggregator,
                                    MomentumOrderExecutor executor) {
        this.props = props;
        this.aggregator = aggregator;
        this.executor = executor;
    }

    /**
     * Called once per heartbeat, before the rolling histograms are reset, so the latency
     * percentiles describe the interval just ended.
     */
    public void publish() {
        if (props.getMetricsMode() != MomentumProperties.MetricsMode.EMF) return;
        try {
            Map<String, Object> health = aggregator.health();
            Map<String, Object> agg = aggregator.stats();
            Map<String, Object> exec = executor.stats();

            ObjectNode root = JSON.createObjectNode();
            ObjectNode metricDefs = JSON.createObjectNode();

            // ---- pipeline health: is it keeping up, is it losing anything ----
            put(root, metricDefs, "TicksIngested", delta("ticksIngested", agg), COUNT);
            put(root, metricDefs, "TicksDropped", delta("ticksDroppedQueueFull", agg), COUNT);
            put(root, metricDefs, "TicksPerSecond", num(agg.get("ticksPerSecond")), PER_SEC);

            Map<String, Object> lag = rolling(health, "processingLag");
            putLatency(root, metricDefs, "ProcessingLagP50", lag.get("p50Ms"));
            putLatency(root, metricDefs, "ProcessingLagP99", lag.get("p99Ms"));
            putLatency(root, metricDefs, "ProcessingLagMax", lag.get("maxMs"));

            Map<String, Object> feed = rolling(health, "feedLatency");
            putLatency(root, metricDefs, "FeedLatencyP50", feed.get("p50Ms"));
            putLatency(root, metricDefs, "FeedLatencyP99", feed.get("p99Ms"));

            Map<String, Object> seal = rolling(health, "sealDelay");
            putLatency(root, metricDefs, "SealDelayP99", seal.get("p99Ms"));
            putLatency(root, metricDefs, "SealDelayMax", seal.get("maxMs"));

            @SuppressWarnings("unchecked")
            Map<String, Object> queue = (Map<String, Object>) health.get("queue");
            put(root, metricDefs, "QueueDepth", num(queue.get("currentDepth")), COUNT);
            put(root, metricDefs, "QueuePeakUtilisation", num(queue.get("peakUtilisationPercent")), PERCENT);

            // ---- data quality ----
            put(root, metricDefs, "LateTicksDropped", delta("lateTicksDroppedAfterSeal", agg), COUNT);
            put(root, metricDefs, "OverdueSeals", delta("overdueSeals", agg), COUNT);
            put(root, metricDefs, "SyntheticTimestamps", delta("syntheticTimestamps", agg), COUNT);
            put(root, metricDefs, "CandlesSealed", delta("candlesSealed", agg), COUNT);
            put(root, metricDefs, "TrackedInstruments", num(agg.get("trackedTokens")), COUNT);

            // ---- strategy activity ----
            put(root, metricDefs, "SignalsEmitted", delta("signalsEmitted", agg), COUNT);
            put(root, metricDefs, "EntriesPlaced", delta("entriesPlaced", exec), COUNT);
            put(root, metricDefs, "EntriesFilled", delta("entriesFilled", exec), COUNT);
            put(root, metricDefs, "OrdersRejected", delta("ordersRejected", exec), COUNT);
            put(root, metricDefs, "OpenPositions", num(exec.get("openPositions")), COUNT);
            put(root, metricDefs, "PendingEntries", num(exec.get("pendingEntries")), COUNT);
            put(root, metricDefs, "ClosedTrades", num(exec.get("closedTrades")), COUNT);
            put(root, metricDefs, "NetPnl", num(exec.get("netPnl")), NONE);

            // ---- the two that should never be non-zero ----
            put(root, metricDefs, "UnprotectedPositions", num(exec.get("unprotectedPositions")), COUNT);
            put(root, metricDefs, "SkippedNoMargin", delta("skippedNoMargin", exec), COUNT);

            // ---- state, so an alarm can catch the wrong mode or a dead socket ----
            put(root, metricDefs, "RealOrdersEnabled",
                    Boolean.TRUE.equals(exec.get("realOrdersEnabled")) ? 1 : 0, NONE);
            put(root, metricDefs, "AggregatorRunning",
                    Boolean.TRUE.equals(agg.get("running")) ? 1 : 0, NONE);

            METRICS.info(envelope(root, metricDefs));
        } catch (Exception e) {
            // Metrics must never take the strategy down with them.
            logger.error("Failed to publish momentum metrics", e);
        }
    }

    /** Wraps the values in the _aws block CloudWatch Logs looks for. */
    private String envelope(ObjectNode values, ObjectNode metricDefs) throws Exception {
        ArrayNode metrics = JSON.createArrayNode();
        metricDefs.fieldNames().forEachRemaining(name ->
                metrics.add(JSON.createObjectNode()
                        .put("Name", name)
                        .put("Unit", metricDefs.get(name).asText())));

        ArrayNode dimensionSet = JSON.createArrayNode();
        dimensionSet.add("Environment");
        ArrayNode dimensions = JSON.createArrayNode();
        dimensions.add(dimensionSet);

        ObjectNode directive = JSON.createObjectNode();
        directive.put("Namespace", props.getMetricsNamespace());
        directive.set("Dimensions", dimensions);
        directive.set("Metrics", metrics);

        ArrayNode directives = JSON.createArrayNode();
        directives.add(directive);

        ObjectNode aws = JSON.createObjectNode();
        aws.put("Timestamp", System.currentTimeMillis());
        aws.set("CloudWatchMetrics", directives);

        values.set("_aws", aws);
        values.put("Environment", props.getMetricsEnvironment());
        return JSON.writeValueAsString(values);
    }

    private static void put(ObjectNode values, ObjectNode defs, String name, double value, String unit) {
        values.put(name, value);
        defs.put(name, unit);
    }

    /**
     * Latency metrics are omitted entirely when the interval recorded no samples.
     *
     * The histogram returns -1 to mean "nothing measured", and publishing that would put a
     * -1ms datapoint into CloudWatch; publishing 0 would be worse still, since a quiet
     * minute would look like perfect performance and drag every average down. Omitting it
     * leaves a genuine gap, which is what it is -- set treatMissingData=notBreaching on the
     * alarms so a quiet period does not read as a fault. The declaration is skipped with
     * the value, because a metric declared without one is silently dropped anyway.
     */
    private static void putLatency(ObjectNode values, ObjectNode defs, String name, Object raw) {
        double v = num(raw);
        if (v < 0) return;
        put(values, defs, name, v, MS);
    }

    /** Change since the previous heartbeat. First call reports 0 rather than the total. */
    private double delta(String key, Map<String, Object> source) {
        long now = (long) num(source.get(key));
        Long before = previousTotals.put(key, now);
        if (before == null) return 0;
        long d = now - before;
        return d < 0 ? 0 : d;    // counters reset at the daily rollover
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rolling(Map<String, Object> health, String section) {
        Object s = health.get(section);
        if (!(s instanceof Map)) return Map.of();
        Object r = ((Map<String, Object>) s).get("rolling");
        return r instanceof Map ? (Map<String, Object>) r : Map.of();
    }
}
