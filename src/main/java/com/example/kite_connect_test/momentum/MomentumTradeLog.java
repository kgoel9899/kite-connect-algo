package com.example.kite_connect_test.momentum;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Where the strategy's behaviour gets recorded for analysis.
 *
 * Two separate streams, on dedicated logger names so logback can route them to their own
 * files without the rest of the application's output mixed in:
 *
 * <ul>
 *   <li>{@code MOMENTUM_TRADES} -- one CSV row per closed trade. This is the dataset:
 *       load it straight into pandas or a spreadsheet.</li>
 *   <li>{@code MOMENTUM_EVENTS} -- the lifecycle of every trade in readable form, for
 *       working out why a particular trade did what it did.</li>
 * </ul>
 *
 * Deliberately plain files rather than an AWS SDK call per event: writing to CloudWatch
 * from inside the app would put a network round trip in the order path, add cost per
 * ingested GB, and make ad-hoc analysis harder than reading a local CSV. If the logs need
 * to be centralised, the CloudWatch agent can ship these files with no code change.
 */
public final class MomentumTradeLog {

    private static final Logger TRADES = LoggerFactory.getLogger("MOMENTUM_TRADES");
    private static final Logger EVENTS = LoggerFactory.getLogger("MOMENTUM_EVENTS");

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    public static final String CSV_HEADER = String.join(",",
            "tradeId", "symbol", "token", "side",
            "signalTime", "signalWindowStart", "signalMovePct", "signalVolume", "prevVolume", "volumeRatio",
            "entryOrderId", "entryTrigger", "entryPlacedTime", "entryFillTime", "entryPrice",
            "qtyRequested", "qtyFilled", "entryValue",
            "initialStop", "finalStop", "trailCount", "initialRiskPct",
            "exitOrderId", "exitTime", "exitPrice", "qtyExited", "exitValue", "exitReason",
            "holdingSeconds", "grossPnl", "pnlPct", "charges", "netPnl", "state", "mode");

    private MomentumTradeLog() { }

    public static String time(long epochMs) {
        if (epochMs <= 0) return "";
        return Instant.ofEpochMilli(epochMs).atZone(IST).format(TS);
    }

    public static String clock(long epochMs) {
        if (epochMs <= 0) return "";
        return Instant.ofEpochMilli(epochMs).atZone(IST).format(CLOCK);
    }

    // ---- lifecycle events ---------------------------------------------------

    public static void signal(MomentumTrade t) {
        EVENTS.info("[{}] SIGNAL   {} {} window={} move={}% vol={} prevVol={} ratio={}x high={} low={}",
                t.getTradeId(), t.isBuy() ? "LONG" : "SHORT", t.getTradingSymbol(),
                clock(t.getSignalWindowStartMs()), fmt(t.getSignalMovePercent()),
                t.getSignalVolume(), t.getPreviousVolume(),
                fmt(t.getPreviousVolume() > 0 ? (double) t.getSignalVolume() / t.getPreviousVolume() : 0),
                t.getSignalCandleHigh(), t.getSignalCandleLow());
    }

    public static void entryPlaced(MomentumTrade t) {
        EVENTS.info("[{}] ENTRY    resting {} x{} on {} trigger={} limit={} notional={} order={}",
                t.getTradeId(), t.isBuy() ? "BUY" : "SELL", t.getRequestedQuantity(),
                t.getTradingSymbol(), t.getEntryTrigger(), t.getEntryLimit(),
                Math.round(t.getRequestedQuantity() * t.getEntryTrigger()), t.getEntryOrderId());
    }

    public static void entryFilled(MomentumTrade t) {
        double slip = t.isBuy() ? t.getEntryPrice() - t.getEntryTrigger() : t.getEntryTrigger() - t.getEntryPrice();
        EVENTS.info("[{}] FILL     {} x{} at {} (trigger={} slip={} / {}%) value={} at {}",
                t.getTradeId(), t.getTradingSymbol(), t.getFilledQuantity(), t.getEntryPrice(),
                t.getEntryTrigger(), fmt(slip),
                fmt(t.getEntryTrigger() > 0 ? slip / t.getEntryTrigger() * 100 : 0),
                Math.round(t.entryValue()), time(t.getEntryFilledAtMs()));
    }

    public static void stopPlaced(MomentumTrade t) {
        EVENTS.info("[{}] STOP     placed at {} ({}% below entry {}) order={}",
                t.getTradeId(), t.getStopTrigger(), fmt(t.initialRiskPercent()),
                t.getEntryPrice(), t.getStopOrderId());
    }

    public static void stopTrailed(MomentumTrade t, double from, double windowHigh) {
        EVENTS.info("[{}] TRAIL    {} stop {} -> {} (window extreme {}), trail #{}, "
                        + "now {}% from entry {}",
                t.getTradeId(), t.getTradingSymbol(), from, t.getStopTrigger(), windowHigh,
                t.getTrailCount(),
                fmt(t.getEntryPrice() > 0 ? (t.getStopTrigger() - t.getEntryPrice()) / t.getEntryPrice() * 100 : 0),
                t.getEntryPrice());
    }

    public static void stopFailed(MomentumTrade t, int attempt, String detail) {
        EVENTS.error("[{}] STOP     FAILED to protect {} x{} at {} (attempt {}): {}. "
                        + "POSITION IS UNPROTECTED.",
                t.getTradeId(), t.getTradingSymbol(), t.getFilledQuantity(), t.getEntryPrice(),
                attempt, detail);
    }

    public static void aborted(MomentumTrade t) {
        EVENTS.info("[{}] ABORT    {} entry never filled: {} (order={})",
                t.getTradeId(), t.getTradingSymbol(), t.getAbortReason(), t.getEntryOrderId());
    }

    public static void exit(MomentumTrade t) {
        MomentumCharges.Breakdown charges = chargesFor(t);
        double gross = t.grossPnl();
        double net = gross - charges.total();
        EVENTS.info("[{}] EXIT     {} {} x{} at {} ({}) | entry {} at {} | held {}s | "
                        + "gross {} ({}%) charges {} net {}",
                t.getTradeId(), isSimulated(t) ? "[PAPER]" : "[REAL]", t.getTradingSymbol(), t.getExitQuantity(), t.getExitPrice(),
                t.getExitReason(), t.getEntryPrice(), clock(t.getEntryFilledAtMs()),
                t.holdingSeconds(), fmt(gross), fmt(t.pnlPercent()),
                fmt(charges.total()), fmt(net));
        csv(t, charges, gross, net);
    }

    /** Records the real/paper switch in the trade log itself, so a later reader of the
     *  file can tell which mode any given stretch of trades was written in. */
    public static void modeChanged(boolean realEnabled, int openPositions, int pendingEntries) {
        EVENTS.warn("MODE     switched to {} | {} open position(s), {} resting entry(s) at the time",
                realEnabled ? "REAL ORDERS" : "PAPER (logging only)", openPositions, pendingEntries);
    }

    public static void note(String tradeId, String message, Object... args) {
        EVENTS.info("[" + tradeId + "] " + message, args);
    }

    // ---- the analysis dataset ----------------------------------------------

    private static void csv(MomentumTrade t, MomentumCharges.Breakdown charges, double gross, double net) {
        TRADES.info(String.join(",",
                t.getTradeId(),
                t.getTradingSymbol(),
                String.valueOf(t.getInstrumentToken()),
                t.isBuy() ? "LONG" : "SHORT",
                time(t.getSignalAtMs()),
                time(t.getSignalWindowStartMs()),
                fmt(t.getSignalMovePercent()),
                String.valueOf(t.getSignalVolume()),
                String.valueOf(t.getPreviousVolume()),
                fmt(t.getPreviousVolume() > 0 ? (double) t.getSignalVolume() / t.getPreviousVolume() : 0),
                nz(t.getEntryOrderId()),
                fmt(t.getEntryTrigger()),
                time(t.getEntryPlacedAtMs()),
                time(t.getEntryFilledAtMs()),
                fmt(t.getEntryPrice()),
                String.valueOf(t.getRequestedQuantity()),
                String.valueOf(t.getFilledQuantity()),
                fmt(t.entryValue()),
                fmt(t.getInitialStopTrigger()),
                fmt(t.getStopTrigger()),
                String.valueOf(t.getTrailCount()),
                fmt(t.initialRiskPercent()),
                nz(t.getExitOrderId()),
                time(t.getExitAtMs()),
                fmt(t.getExitPrice()),
                String.valueOf(t.getExitQuantity()),
                fmt(t.exitValue()),
                nz(t.getExitReason()),
                String.valueOf(t.holdingSeconds()),
                fmt(gross),
                fmt(t.pnlPercent()),
                fmt(charges.total()),
                fmt(net),
                t.getState().name(),
                // Inferred from the order id so a mixed file can always be split back
                // into simulated and real trades.
                isSimulated(t) ? "PAPER" : "REAL"));
    }

    public static MomentumCharges.Breakdown chargesFor(MomentumTrade t) {
        double entryValue = t.entryValue();
        double exitValue = t.exitValue();
        // A long buys then sells; a short does the reverse. STT and stamp duty are
        // side-specific, so the legs have to be handed over the right way round.
        return t.isBuy()
                ? MomentumCharges.estimate(entryValue, exitValue)
                : MomentumCharges.estimate(exitValue, entryValue);
    }

    /** Emitted periodically and at shutdown so the day can be read at a glance. */
    public static void sessionSummary(int closed, int open, int pendingEntries, int aborted,
                                      double grossPnl, double charges, double netPnl,
                                      int winners, int losers, double biggestWin, double biggestLoss) {
        EVENTS.info("SUMMARY  closed={} open={} pendingEntries={} aborted={} | "
                        + "gross={} charges={} net={} | winners={} losers={} winRate={}% | "
                        + "best={} worst={}",
                closed, open, pendingEntries, aborted,
                fmt(grossPnl), fmt(charges), fmt(netPnl),
                winners, losers,
                fmt(closed > 0 ? winners * 100.0 / closed : 0),
                fmt(biggestWin), fmt(biggestLoss));
    }

    public static void header() {
        TRADES.info(CSV_HEADER);
    }

    /** Simulated orders carry a PAPER- prefixed id that Kite could never produce. */
    private static boolean isSimulated(MomentumTrade t) {
        String id = t.getEntryOrderId();
        return id != null && id.startsWith("PAPER-");
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
