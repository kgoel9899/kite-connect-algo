package com.example.kite_connect_test.momentum;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A malformed EMF line does not fail loudly: CloudWatch Logs simply stores it as an
 * ordinary log event and creates no metrics at all. So the envelope is asserted here
 * against the specification rather than discovered to be wrong when an alarm never fires.
 */
class MomentumMetricsPublisherTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private MomentumProperties props;
    private MomentumAggregator aggregator;
    private MomentumMetricsPublisher publisher;
    private ListAppender<ILoggingEvent> appender;
    private ch.qos.logback.classic.Logger metricsLogger;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        props.setMetricsMode(MomentumProperties.MetricsMode.EMF);
        props.setMetricsNamespace("TestNamespace");
        props.setMetricsEnvironment("test-env");

        aggregator = new MomentumAggregator(props);
        MomentumOrderExecutor executor = new MomentumOrderExecutor(props, null, null, aggregator, new MomentumAlerter(props));
        publisher = new MomentumMetricsPublisher(props, aggregator, executor);

        metricsLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("MOMENTUM_METRICS");
        appender = new ListAppender<>();
        appender.start();
        metricsLogger.addAppender(appender);
        metricsLogger.setLevel(Level.INFO);
    }

    @AfterEach
    void tearDown() {
        metricsLogger.detachAppender(appender);
    }

    private JsonNode publishAndParse() throws Exception {
        appender.list.clear();
        publisher.publish();
        assertEquals(1, appender.list.size(), "exactly one metric line per heartbeat");
        return JSON.readTree(appender.list.get(0).getFormattedMessage());
    }

    @Test
    void emitsNothingWhenTheModeIsOff() {
        props.setMetricsMode(MomentumProperties.MetricsMode.OFF);
        appender.list.clear();
        publisher.publish();
        assertTrue(appender.list.isEmpty(), "must be silent when the mode is OFF");
    }

    @Test
    void theEnvelopeMatchesTheEmfSpecification() throws Exception {
        JsonNode root = publishAndParse();

        JsonNode aws = root.get("_aws");
        assertNotNull(aws, "_aws block is what CloudWatch keys on");
        assertTrue(aws.get("Timestamp").asLong() > 0);

        JsonNode directives = aws.get("CloudWatchMetrics");
        assertTrue(directives.isArray() && directives.size() == 1);

        JsonNode directive = directives.get(0);
        assertEquals("TestNamespace", directive.get("Namespace").asText());

        // Dimensions is an array OF arrays -- a list of dimension sets, not a flat list.
        JsonNode dimensions = directive.get("Dimensions");
        assertTrue(dimensions.isArray());
        assertTrue(dimensions.get(0).isArray(), "Dimensions must be a list of dimension sets");
        assertEquals("Environment", dimensions.get(0).get(0).asText());

        // Every declared dimension must also exist as a top-level member.
        assertEquals("test-env", root.get("Environment").asText());
    }

    @Test
    void everyDeclaredMetricHasAValueAtTheRoot() throws Exception {
        JsonNode root = publishAndParse();
        JsonNode metrics = root.get("_aws").get("CloudWatchMetrics").get(0).get("Metrics");

        assertTrue(metrics.size() > 20, "expected a broad set, got " + metrics.size());
        List<String> missing = new ArrayList<>();
        for (JsonNode m : metrics) {
            String name = m.get("Name").asText();
            assertNotNull(m.get("Unit"), name + " has no unit");
            // A declared metric with no root value is silently dropped by CloudWatch.
            if (!root.has(name)) missing.add(name);
            else assertTrue(root.get(name).isNumber(), name + " must be numeric");
        }
        assertTrue(missing.isEmpty(), "declared but absent from the payload: " + missing);
    }

    @Test
    void carriesTheMetricsThatTheAlarmsDependOn() throws Exception {
        // Latency metrics only appear once something has been measured, so give the
        // aggregator a tick to observe first.
        aggregator.start();
        aggregator.ingest(1L, 100.0, 1000, System.currentTimeMillis());
        Thread.sleep(200);

        JsonNode root = publishAndParse();
        for (String required : List.of(
                "TicksDropped", "ProcessingLagP99", "FeedLatencyP99",
                "QueuePeakUtilisation", "UnprotectedPositions", "AggregatorRunning",
                "RealOrdersEnabled", "OpenPositions", "NetPnl")) {
            assertTrue(root.has(required), "alarm depends on " + required);
        }
        aggregator.stop();
    }

    /**
     * A quiet minute must leave a gap rather than report zero latency, which would look
     * like perfect performance and drag every average down.
     */
    @Test
    void latencyMetricsAreOmittedWhenNothingWasMeasured() throws Exception {
        JsonNode root = publishAndParse();

        assertFalse(root.has("ProcessingLagP99"), "no samples means no datapoint, not zero");
        assertFalse(root.has("FeedLatencyP99"));
        // Counters still report, because zero of something is a real observation.
        assertTrue(root.has("TicksDropped"));
        assertEquals(0, root.get("TicksDropped").asInt());
    }

    /**
     * Monotonic totals alarm badly: "dropped 400" says nothing about whether it is still
     * happening. Publishing the change per interval is what makes a Sum alarm meaningful.
     */
    @Test
    void countersArePublishedAsPerIntervalDeltas() throws Exception {
        JsonNode first = publishAndParse();
        assertEquals(0, first.get("TicksIngested").asLong(),
                "the first interval has no previous total to difference against");

        JsonNode second = publishAndParse();
        assertEquals(0, second.get("TicksIngested").asLong(),
                "nothing happened between heartbeats, so the delta is zero");
    }

    @Test
    void stateFlagsArePublishedAsZeroOrOne() throws Exception {
        JsonNode paper = publishAndParse();
        assertEquals(0, paper.get("RealOrdersEnabled").asInt(), "paper mode reports 0");
    }

    @Test
    void oneLineIsOneCompleteJsonObject() throws Exception {
        appender.list.clear();
        publisher.publish();
        String line = appender.list.get(0).getFormattedMessage();

        assertFalse(line.contains("\n"), "EMF is strictly one object per line");
        assertTrue(line.startsWith("{") && line.endsWith("}"));
    }
}
