package com.example.kite_connect_test.momentum;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * All tunables for the momentum scanner. Bound from `momentum.*` in
 * application.properties so nothing here needs a recompile to change.
 */
@Component
@ConfigurationProperties(prefix = "momentum")
@Data
public class MomentumProperties {

    /** Master switch. When false the scanner subscribes to nothing and never runs. */
    private boolean enabled = false;

    // ---- CloudWatch metrics -------------------------------------------------

    /**
     * How, if at all, metrics reach CloudWatch. OFF by default: nothing is emitted and
     * nothing is charged.
     *
     * <ul>
     *   <li>{@code EMF} writes a JSON line per heartbeat to its own log file and relies on
     *       the CloudWatch agent to ship it. No API call from this process at all, and the
     *       file is still readable if CloudWatch is not in the picture.</li>
     *   <li>{@code CLOUDWATCH} calls PutMetricData directly. Needs no agent, and sends the
     *       latency histograms as full distributions so CloudWatch computes the percentiles
     *       itself -- an alarm can then move from p99 to p99.9 without a code change.</li>
     * </ul>
     */
    private MetricsMode metricsMode = MetricsMode.OFF;

    /** CloudWatch namespace the metrics appear under. */
    private String metricsNamespace = "MomentumScanner";

    /** Value of the Environment dimension, so paper and live boxes alarm separately. */
    private String metricsEnvironment = "prod";

    /**
     * Region for the CloudWatch and SNS clients. Blank uses the SDK's default chain, which
     * on EC2 resolves to the instance's own region.
     */
    private String awsRegion = "";

    /**
     * SNS topic for immediate alerts on the failures that cannot wait for a CloudWatch
     * alarm to evaluate -- principally a filled position left without a stop. Blank
     * disables it. Independent of metricsMode: alerting is useful even with metrics off.
     */
    private String alertTopicArn = "";

    /** Suppress a repeat of the same alert for this long, so one fault cannot spam. */
    private long alertCooldownSeconds = 900;

    /**
     * Clock time (HH:mm, IST) at which the universe is screened and subscribed. Starting
     * the app later than this builds it immediately instead of waiting for tomorrow.
     *
     * A clock time rather than a delay from startup, because the screen reads the live
     * order book and its quality depends on where the session is, not on when the process
     * happened to boot. Blank builds as soon as the websocket is up.
     */
    private String universeBuildTime = "09:45";

    /**
     * How long after the universe is subscribed before signals are acted on. The window
     * is not idle: candles are being built the whole time, so by the time the first signal
     * is allowed through every instrument has a real volume baseline and a contiguous
     * previous window behind it, instead of the first few candles being discarded as
     * unreliable.
     */
    private long signalDelaySeconds = 300;

    /** Candle width. */
    private long bucketMillis = 15_000;

    /**
     * How long after a window ends we keep accepting ticks stamped inside it. At the
     * default the window is closed and executed at 16s on a 15s bucket. Ticks for that
     * window arriving after this are dropped rather than folded into the live window.
     * Raise to 2000 to catch stragglers up to 2s late, at the cost of acting 1s later.
     */
    private long graceMillis = 1_000;

    /** How often the aggregator checks for windows whose deadline has passed. */
    private long sweepIntervalMillis = 50;

    /**
     * Exchange timestamps further than this from the local clock are treated as
     * garbage and the arrival time is used instead. Also catches an unsynced local clock.
     */
    private long maxClockSkewMillis = 60_000;

    /**
     * Inbound tick buffer. At ~1000 ticks/sec the default is over three minutes of
     * slack, so the aggregator would have to stall completely before anything is lost.
     */
    private int queueCapacity = 200_000;

    /** Completed candles retained per token, for the debug endpoints. */
    private int historyPerToken = 20;

    // ---- signal thresholds -------------------------------------------------

    /** Minimum absolute move of the completed candle, in percent. */
    private double minMovePercent = 2.0;

    /** Current candle volume must be >= this multiple of the previous candle's volume. */
    private double volumeMultiple = 2.0;

    /** How the "moved 2%" is measured. */
    private MoveBasis moveBasis = MoveBasis.CLOSE_OPEN;

    /**
     * Which direction fires an order. Both sides are exact mirrors: an up move rests a BUY
     * stop above the window's high and protects the fill with a SELL stop below it; a down
     * move rests a SELL stop below the window's low and protects it with a BUY stop above.
     *
     * Short entries are equity intraday sells, so they can only be MIS and must be covered
     * the same day. Stocks in the trade-to-trade segment cannot be shorted at all and will
     * come back rejected.
     */
    private Direction tradeDirection = Direction.BOTH;

    /** Previous candle must have at least this much volume for the ratio to mean anything. */
    private long minPreviousVolume = 1;

    /**
     * Require the previous candle to be the immediately preceding bucket. If the
     * stock did not trade at all in that bucket there is no valid baseline, so no signal.
     */
    private boolean requireContiguousPreviousCandle = true;

    // ---- execution ---------------------------------------------------------

    /**
     * Boot value for the real-orders switch, which is toggled at runtime from the UI.
     *
     * False means paper mode: the full trade lifecycle is simulated off the live tick
     * stream and written to the trade log, but nothing is ever sent to Kite. This is the
     * default and the only safe way to start, and it is deliberately not something that
     * can be turned on by accident -- flipping it here is as explicit as clicking the
     * button, and both paths log loudly.
     */
    private boolean realOrdersEnabled = false;

    /**
     * Slippage assumed on every simulated fill, in percent, always applied against the
     * position. Paper results with zero slippage flatter the strategy badly at this
     * timeframe, so the default is deliberately non-zero.
     */
    private double paperSlippagePercent = 0.05;

    /** Own capital committed per entry. */
    private double capitalPerTrade = 20_000;

    /**
     * Intraday leverage assumed when sizing. Position value = capital x leverage, so the
     * default puts up 20,000 of margin for a 1,00,000 position.
     *
     * This is only a sizing assumption. Kite's actual MIS multiplier varies by stock and
     * is often below 5x, so the real margin requirement is verified against Kite before
     * every order and the trade is skipped if the funds are not there.
     */
    private double leverage = 5;

    /** MIS (intraday) vs CNC. */
    private boolean intraday = true;

    /**
     * How far above the window's high the buy trigger is placed, in percent. Too tight
     * and noise triggers it; too wide and the move is over before you are filled.
     */
    private double triggerBufferPercent = 0.05;

    /**
     * How far beyond the trigger the limit price sits, in percent. This is the maximum
     * slippage accepted on the breakout; without it a fast move triggers the order and
     * leaves it unfilled.
     */
    private double limitBufferPercent = 0.30;

    /**
     * Protective stop, as a percentage below the high of the window used to set it. The
     * initial stop uses the signal window's high; each trail uses the latest window's.
     */
    private double stopLossPercent = 2.0;

    /**
     * How far beyond the stop trigger its limit price sits, in percent. A stop whose limit
     * equals its trigger will not fill in a fast move, which means no stop at all.
     */
    private double stopLimitBufferPercent = 0.50;

    /**
     * Trail the stop on every completed window. The stop only ever ratchets towards
     * profit; a window with a lower high does not widen it.
     */
    private boolean trailStop = true;

    /** Give up protecting a filled position after this many failed stop placements. */
    private int stopPlacementMaxAttempts = 3;

    /**
     * Exit anything still open at this time (HH:mm, IST) at market. Ahead of Zerodha's own
     * MIS square-off so the exit price is ours and lands in the trade log rather than
     * appearing as an unexplained flat position. Blank disables it.
     */
    private String squareOffTime = "15:12";

    /**
     * Cancel a pending entry that has not triggered within this many seconds. A 15-second
     * momentum burst is stale almost immediately, and a stop order left resting can fire
     * hours later on a completely unrelated move. 0 leaves orders resting until square-off.
     */
    private long pendingOrderTtlSeconds = 60;

    /** How often untriggered pending orders are checked against the TTL. */
    private long pendingSweepIntervalSeconds = 5;

    /**
     * Entries handed to Kite per second. Each entry costs about three REST calls (two for
     * the margin check, one for the order) against Kite's shared 10 requests/second budget,
     * hence the low default.
     */
    private double ordersPerSecond = 2;

    /**
     * Max entries across the whole universe per day, for REAL orders only. Paper logs
     * every signal so the day's data is not truncated where the strategy is busiest.
     *
     * There is no per-symbol equivalent: an instrument is retired for the session the
     * moment a trade is placed on it, which is a stricter rule and applies in both modes.
     */
    private int maxOrdersPerDay = 50;

    /** A signal older than this by the time the executor reaches it is dropped, not chased. */
    private long maxSignalAgeMillis = 3_000;

    /** Pending signal queue capacity. */
    private int signalQueueCapacity = 2_000;

    /** No entries before this time (HH:mm, IST). Skips the opening auction noise. */
    private String tradeFromTime = "09:20";

    /** No entries after this time (HH:mm, IST). */
    private String tradeToTime = "15:10";

    // ---- universe ----------------------------------------------------------

    /** Hard cap on subscribed symbols. */
    private int maxSymbols = 1000;

    /** Exchange to scan when symbols is empty. */
    private String exchange = "NSE";

    /**
     * Segments to include when auto-building the universe. The instrument dump does not
     * carry the NSE series code, so this plus instrument_type=EQ is the available filter;
     * it keeps cash equities and excludes indices.
     */
    private List<String> allowedSegments = new ArrayList<>(List.of("NSE"));

    /**
     * Explicit universe, e.g. momentum.symbols=RELIANCE,INFY,TCS. When set, it is used
     * verbatim and the price/spread screen below is skipped. Leave empty to have the
     * universe screened from the live book at universe-build-time.
     */
    private List<String> symbols = new ArrayList<>();

    // ---- universe screen (used when momentum.symbols is empty) -------------

    /** Minimum last traded price to be considered. */
    private double minPrice = 300;

    /** Maximum last traded price to be considered. */
    private double maxPrice = 10_000;

    /**
     * Maximum bid/ask spread, as a percentage of the mid price, measured once during
     * universe-build-time. This is the liquidity filter: at 0.2% a round trip pays about
     * that much in spread alone, so anything wider cannot support a 2% target.
     */
    private double maxSpreadPercent = 0.2;

    /** Instruments per /quote call. Kite's hard limit is 500. */
    private int quoteBatchSize = 500;

    /** Pause between /quote calls. Kite allows 1 request/second on that endpoint. */
    private long quoteBatchDelayMillis = 1_100;

    /**
     * The screen reads the live order book, so it can come back empty if the market is
     * not quoting yet -- a stretched pre-open, a late opening, a halt. It retries on this
     * interval until it finds a usable universe. Set to 0 to attempt it exactly once.
     */
    private long universeRetrySeconds = 300;

    /**
     * A screen returning fewer than this many instruments is treated as "the book is not
     * open yet" rather than as the answer, and is retried. Retries stop once trade-to-time
     * has passed.
     */
    private int universeMinInstruments = 20;

    /** Tokens handed to the ticker per subscribe call. Kite rejects oversized frames. */
    private int subscribeBatchSize = 250;

    public enum MetricsMode {
        /** Nothing emitted, nothing charged. */
        OFF,
        /** A log line the CloudWatch agent ships; no API call from this process. */
        EMF,
        /** Direct PutMetricData from this process. */
        CLOUDWATCH
    }

    public enum MoveBasis {
        /** (close - open) / open. The move that actually persisted to the end of the candle. */
        CLOSE_OPEN,
        /** max(|high-open|, |low-open|) / open. Fires on a spike even if it round-tripped. */
        EXTREME_FROM_OPEN
    }

    public enum Direction {
        UP_ONLY,
        DOWN_ONLY,
        BOTH
    }
}
