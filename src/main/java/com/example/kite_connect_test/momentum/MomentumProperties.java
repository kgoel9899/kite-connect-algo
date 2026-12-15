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
    private boolean live = false;

    // ---- universe ----
    /** Previous day's close must be at least this (rupees). */
    private double minPrevClose = 200;
    /** Previous day's close must be at most this (rupees). */
    private double maxPrevClose = 20000;

    // ---- signal ----
    /** Rolling window over which the move is measured. */
    private int windowSeconds = 15;
    /** Move inside the window that triggers an entry, in percent. */
    private double movePct = 0.8;

    // ---- exits ----
    /** Initial stop distance from entry, in percent. */
    private double initialStopPct = 2.0;
    /** Every time profit grows by this much, the stop moves up by the same amount. */
    private double trailStepPct = 1.0;
    /** Square off everything still open at this time (IST). */
    private LocalTime squareOffTime = LocalTime.of(15, 14);

    // ---- sizing and risk ----
    /** Rupee value of each position; quantity = floor(capitalPerTrade / price). */
    private double capitalPerTrade = 10000;
    private int maxOpenPositions = 5;
    private int maxTradesPerDay = 20;
    /** Stop taking new entries once realised loss for the day reaches this (rupees, positive number). */
    private double maxDailyLoss = 3000;
    /** Only one entry per stock per day. */
    private int maxEntriesPerSymbol = 1;
    /** No new entries before this time (IST). */
    private LocalTime entryStart = LocalTime.of(9, 16);
    /** No new entries after this time (IST). */
    private LocalTime entryEnd = LocalTime.of(14, 45);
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
}
