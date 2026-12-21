package com.example.kite_connect_test.momentum;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.LocalTime;

/**
 * Settings for the 15-second momentum strategy, bound from {@code momentum.*} properties.
 * Every value can be overridden with an environment variable, e.g. MOMENTUM_LIVE=true.
 */
@Data
@Component
@ConfigurationProperties(prefix = "momentum")
public class MomentumProperties {

    /** Load the universe and watch ticks at all. */
    private boolean enabled = true;
    /** false = paper: every fill is simulated and nothing is sent to Kite. */
    private volatile boolean live = false;

    // ---- universe ----
    /** Previous day's close must be at least this (rupees). */
    private double minPrevClose = 200;
    /** Previous day's close must be at most this (rupees). */
    private double maxPrevClose = 6000;
    /** At the selection time the best buy and sell prices must be within this percent of each other. */
    private double maxSpreadPct = 0.25;
    /** Leave out ETFs and liquid or gilt funds, which barely move. */
    private boolean excludeFunds = true;
    /** The stocks to watch are picked at this time (IST), from what each has traded so far today. */
    private LocalTime selectionTime = LocalTime.of(9, 55);
    /** Rupees a stock must have traded today by the selection time (volume x average price) to be watched. */
    private double minTradedValue = 30_000_000;

    // ---- liquidity at each signal (needs tickMode full; 0 turns a check off) ----
    /** At the signal, the best buy and sell prices must be within this percent of each other. */
    private double signalMaxSpreadPct = 0.1;
    /**
     * At the signal, the top 5 levels of the side the entry trades against (sell orders for a buy, buy
     * orders for a short) must hold at least this many times the trade's quantity.
     */
    private double signalDepthMultiple = 3.0;

    // ---- signal ----
    /** Length of the signal candle (or of the rolling window when signalOnCandleClose is false). */
    private int windowSeconds = 15;
    /** Move that triggers an entry, in percent. */
    private double movePct = 0.8;
    /**
     * true: when a windowSeconds candle (10:00:00-10:00:15, 10:00:15-10:00:30...) ends, enter if its
     * close is at least movePct away from its open. High and low are not used.
     * false: the older rolling window, which enters on any tick that is movePct away from the window's low or high.
     */
    private boolean signalOnCandleClose = true;
    /** A candle is checked this long after it ends, so ticks still on their way can land in it. */
    private long candleCloseGraceMillis = 1000;
    /**
     * A signal candle also needs volume of at least this many times the volume of every one of the
     * volumeLookbackCandles candle periods before it (a period with no trades counts as zero). 0 = off.
     * Needs tickMode full; ignored otherwise.
     */
    private double volumeMultiple = 3.0;
    /** How many candle periods before the signal candle it is compared with. */
    private int volumeLookbackCandles = 15;

    // ---- listing day ----
    /** At the selection, leave out stocks whose open, high, low and last price are all the same: traded only in a call auction, as an IPO does before 10:00 on its listing day. */
    private boolean excludeAuctionOnly = true;
    /** Leave out stocks with no daily candle before today in Kite's history: they listed today. Checked in the background after the selection, and on the spot for a stock that signals before its check. */
    private boolean excludeListingDay = true;
    /** Unsubscribe a stock once its trade for the day has closed (or its entry was dropped) and it cannot trade again today. */
    private boolean unsubscribeAfterTrade = false;
    /** Days of daily history to look back over for an earlier candle. */
    private int listingLookbackDays = 30;
    /** Gap between two history calls; Kite allows 3 a second, shared with the other strategies. */
    private long historyCallGapMillis = 400;

    // ---- exits ----
    /** Initial stop distance from entry, in percent. */
    private double initialStopPct = 1.0;
    /** The stop moves only when profit reaches a whole step of this size. */
    private double trailStepPct = 1.0;
    /**
     * Once profit reaches a step, the stop sits this far (percent) below that step, but never below
     * the initial stop. With a 1% start and 2 here: -1% until +2%, cost at +2%, +1% at +3%.
     */
    private double trailLagPct = 2.0;
    /**
     * Alongside every momentum trade, track a second paper-only trade at the same entry and quantity
     * whose stop starts this far away (percent) and then trails like the main trade's (same step and
     * lag). Never sent to the broker. 0 = off.
     */
    private double tightInitialStopPct = 0.75;
    /** Square off everything still open at this time (IST). */
    private LocalTime squareOffTime = LocalTime.of(15, 20);

    // ---- sizing and risk ----
    /** Rupee value of each position; quantity = floor(capitalPerTrade / price). */
    private double capitalPerTrade = 10000;
    private int maxOpenPositions = 5;
    private int maxTradesPerDay = 20;
    /**
     * Paper trades ignore maxOpenPositions, maxTradesPerDay and maxDailyLoss, so every signal is traded;
     * real trades keep all three, counting only real trades.
     */
    private boolean paperIgnoresTradeLimits = true;
    /** Stop taking new entries once realised loss for the day reaches this (rupees, positive number). */
    private double maxDailyLoss = 3000;
    /** Only one entry per stock per day. */
    private int maxEntriesPerSymbol = 1;
    /** No new entries before this time (IST). */
    private LocalTime entryStart = LocalTime.of(10, 0);
    /** No new entries after this time (IST). */
    private LocalTime entryEnd = LocalTime.of(15, 15);
    /** Skip a long within this percent of the upper circuit, or a short within it of the lower one. */
    private double circuitBufferPct = 1.0;

    // ---- order pricing ----
    /** Entry is a marketable limit this far through the last price, in percent. */
    private double entrySlippagePct = 0.5;
    /** SL orders are SL-limit; the limit sits this far beyond the trigger, in percent. */
    private double stopLimitBufferPct = 1.0;
    /** Exits are marketable limits this far through the last price, in percent. */
    private double exitBufferPct = 1.5;
    /** Cancel an entry order that has not filled after this long. */
    private int entryTimeoutSeconds = 5;
    /**
     * After a candle signal, wait for the price to go above the signal candle's high (below its low
     * for a sell) before entering, instead of entering at once. Live, this is an SL entry order.
     */
    private boolean entryOnBreakout = true;
    /** Cancel a breakout entry that has not triggered after this long, in seconds. Never waits past entry-end. */
    private int breakoutWaitSeconds = 120;
    /** Drop an entry that waited in the order queue longer than this. */
    private int maxEntryQueueMillis = 2000;

    // ---- broker rate limits (Kite allows 10/s and 400/min per client ID) ----
    private int ordersPerSecond = 8;
    private int ordersPerMinute = 300;
    /** Threads that make the HTTP calls to Kite. */
    private int orderThreads = 4;

    // ---- tick pipeline ----
    /** Number of consumer threads. 0 = available processors (at least 1). */
    private int shards = 0;
    /** Ring buffer slots; must be a power of two. */
    private int ringBufferSize = 65536;
    /** Folder for the signal and trade CSV files. */
    private String logDir = "logs";

    // ---- logging and diagnostics ----
    /**
     * WebSocket mode for the momentum stocks. "full" carries the exchange timestamp, so late
     * ticks can be measured; "ltp" is lighter but has no timestamp at all.
     */
    private String tickMode = "full";
    /** How often the one-line health summary is logged. */
    private int heartbeatSeconds = 10;
    /** A tick whose exchange timestamp is this much older than its arrival is counted as late. */
    private long lateTickMillis = 2000;
    /** A tick that waited this long in the ring buffer before a shard handled it is logged. */
    private long queueLagWarnMillis = 250;
    /** During market hours, a stock with no tick for this long is reported as silent. */
    private int silentSymbolSeconds = 60;
    /** Treat a silent stock as illiquid: unsubscribe it for the day and close any trade open in it. */
    private boolean dropSilentStocks = true;
    /** A move between two consecutive ticks at least this big is logged as a jump (ticks may have been skipped). */
    private double jumpPct = 0.5;
    /** Moves of at least this share of move-pct that did not trigger are logged at DEBUG as near misses. */
    private double nearMissFraction = 0.75;
    /** Candle length written to momentum-candles-&lt;date&gt;.csv. 0 turns candles off. */
    private int candleSeconds = 15;
    /** Every tick of these symbols is logged, with the window's min and max. Comma-separated, e.g. RELIANCE,TCS */
    private java.util.Set<String> traceSymbols = new java.util.HashSet<>();
}
