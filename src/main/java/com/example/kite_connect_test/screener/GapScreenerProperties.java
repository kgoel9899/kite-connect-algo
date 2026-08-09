package com.example.kite_connect_test.screener;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Tunables for the gap screen, bound from {@code screener.*}.
 *
 * The scan is manual — nothing here runs on a schedule unless {@code autoScanTime} is set.
 */
@Component
@ConfigurationProperties(prefix = "screener")
@Data
public class GapScreenerProperties {

    /** Master switch. False leaves the endpoints returning "disabled" and never calls Kite. */
    private boolean enabled = true;

    private String exchange = "NSE";

    /** How far back to look for gaps. */
    private int lookbackDays = 365;

    /** Band width as a percentage of the pre-gap close. Below this it is noise. */
    private double minGapPercent = 1.0;

    /**
     * Above this, treat the gap as a corporate action rather than a trading event. A 1:2
     * split is a perfect 50% gap that will never fill, and nothing in a bare OHLC series
     * distinguishes it from real news.
     */
    private double maxGapPercent = 25.0;

    /** How close to the band's near edge still counts as "around the gap". */
    private double proximityPercent = 2.0;

    /** A gap needs to age before it is a level. Yesterday's is still just a move. */
    private int minAgeDays = 5;

    private double minPrice = 50;
    private double maxPrice = 100000;

    /** Illiquid names gap constantly and fill nothing. Averaged over the last 20 sessions. */
    private long minAvgVolume = 50000;

    /** 0 scans everything that passes the instrument filter. */
    private int maxSymbols = 0;

    /**
     * Kite allows 3 historical requests per second. The scan paces itself to this; raising
     * it past 3 earns 429s and a slower scan overall.
     */
    private double historicalRequestsPerSecond = 3.0;

    /** Consecutive failures before the scan gives up. Usually means the session died. */
    private int maxConsecutiveFailures = 25;

    /**
     * Optional {@code HH:mm} to scan automatically, once a day. Blank means manual only.
     * Daily bars settle after the close, so an evening time gives the freshest data.
     */
    private String autoScanTime = "";
}
