package com.example.kite_connect_test.momentum;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Appends every signal and every finished trade to CSV files under logs/, which the shutdown
 * unit on EC2 copies to S3. Writes happen on one background thread so the tick path never
 * touches the disk.
 */
@Component
public class MomentumJournal {

    private static final Logger logger = LoggerFactory.getLogger(MomentumJournal.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final ExecutorService writer = Executors.newSingleThreadExecutor(OrderDispatcher.named("momentum-journal-"));
    private final Path dir;

    public MomentumJournal(MomentumProperties props) {
        this.dir = Paths.get(props.getLogDir());
    }

    /** Writes what is queued, then stops. Lines written while the app shuts down are not lost. */
    @jakarta.annotation.PreDestroy
    public void close() {
        writer.shutdown();
        try {
            writer.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Paper trades taken after the daily loss limit was reached go to files of their own with this suffix. */
    static final String AFTER_LOSS_LIMIT = "-after-loss-limit";

    public void signal(MomentumSymbol s, boolean up, double ltp, double reference, String outcome) {
        signal(s, up, ltp, reference, outcome, false);
    }

    public void signal(MomentumSymbol s, boolean up, double ltp, double reference, String outcome, boolean afterLossLimit) {
        String line = String.join(",", now(), s.tradingSymbol(), up ? "UP" : "DOWN",
                fmt(reference), fmt(ltp), fmt(pct(up ? ltp - reference : reference - ltp, reference)), csv(outcome));
        append("momentum-signals" + (afterLossLimit ? AFTER_LOSS_LIMIT : ""), "time,symbol,direction,reference,ltp,move_pct,outcome", line);
    }

    public void event(MomentumPosition p, String what) {
        String line;
        synchronized (p) {
            line = String.join(",", now(), p.id, p.symbol.tradingSymbol(), p.isLong ? "BUY" : "SELL",
                    String.valueOf(p.qty), fmt(p.entryPrice), fmt(p.stopPct), fmt(p.stopTrigger),
                    fmt(p.lastPrice), csv(what));
        }
        append("momentum-events" + (p.afterLossLimit ? AFTER_LOSS_LIMIT : ""), "time,id,symbol,side,qty,entry,stop_pct,stop_trigger,ltp,event", line);
    }

    public void trade(MomentumPosition p) {
        String line;
        synchronized (p) {
            line = String.join(",", now(), p.id, p.symbol.tradingSymbol(), p.isLong ? "BUY" : "SELL",
                    String.valueOf(p.qty), fmt(p.signalPrice), fmt(p.entryPrice), fmt(p.exitPrice),
                    fmt(p.bestProfitPct), fmt(p.pnl()), csv(p.exitReason), p.live ? "live" : "paper") + liquidityColumns(p);
        }
        append("momentum-trades" + (p.afterLossLimit ? AFTER_LOSS_LIMIT : ""), "time,id,symbol,side,qty,signal_price,entry,exit,best_profit_pct,pnl,exit_reason,mode"
                + LIQUIDITY_HEADER, line);
    }

    /** The tight-stop companion of a trade, once it has closed. */
    public void tightTrade(MomentumPosition p) {
        String line;
        synchronized (p) {
            line = String.join(",", now(), p.id, p.symbol.tradingSymbol(), p.isLong ? "BUY" : "SELL",
                    String.valueOf(p.qty), fmt(p.entryPrice), fmt(p.tightExitPrice),
                    fmt(p.tightBestProfitPct), fmt(p.tightPnl()), csv(p.tightExitReason), "paper") + liquidityColumns(p);
        }
        append("momentum-trades-tight-stop" + (p.afterLossLimit ? AFTER_LOSS_LIMIT : ""),
                "time,id,symbol,side,qty,entry,exit,best_profit_pct,pnl,exit_reason,mode" + LIQUIDITY_HEADER, line);
    }

    /** Liquidity at the signal: buy-sell gap, top-5 quantity against the entry and that as a multiple of qty, traded value in crore. */
    static final String LIQUIDITY_HEADER = ",spread_pct,depth_qty,depth_x_qty,traded_cr_at_pick,traded_cr_at_signal";

    private static String liquidityColumns(MomentumPosition p) {
        MomentumPosition.Liquidity l = p.liquidity;
        if (l == null) return ",,,,,";
        int qty = p.qty > 0 ? p.qty : p.requestedQty;
        return "," + (Double.isNaN(l.spreadPct()) ? "" : String.format(Locale.ROOT, "%.3f", l.spreadPct()))
                + "," + (l.depthQty() < 0 ? "" : String.valueOf(l.depthQty()))
                + "," + (l.depthQty() < 0 || qty <= 0 ? "" : fmt((double) l.depthQty() / qty))
                + "," + (l.tradedAtPickRupees() > 0 ? fmt(l.tradedAtPickRupees() / 1e7) : "")
                + "," + (l.tradedNowRupees() > 0 ? fmt(l.tradedNowRupees() / 1e7) : "");
    }

    /** One row per finished candle per stock, for checking the tick feed against a chart afterwards. */
    public void candle(MomentumSymbol s, CandleBuilder.Candle c) {
        String start = java.time.Instant.ofEpochMilli(c.startMillis()).atZone(IST).toLocalTime().toString();
        String line = String.join(",", start, s.tradingSymbol(), fmt(c.open()), fmt(c.high()), fmt(c.low()), fmt(c.close()),
                String.valueOf(c.volume()), String.valueOf(c.ticks()));
        append("momentum-candles", "start,symbol,open,high,low,close,volume,ticks", line);
    }

    private void append(String name, String header, String line) {
        if (writer.isShutdown()) {
            logger.info("{} (journal closed): {}", name, line);
            return;
        }
        try {
            writer.execute(() -> {
            try {
                Files.createDirectories(dir);
                Path file = dir.resolve(name + "-" + LocalDate.now(IST) + ".csv");
                boolean fresh = Files.notExists(file);
                String text = (fresh ? header + "\n" : "") + line + "\n";
                Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                logger.warn("Could not write {} journal line", name, e);
            }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            logger.info("{} (journal closed): {}", name, line);
        }
    }

    private static String now() {
        return ZonedDateTime.now(IST).toLocalDateTime().toString();
    }

    private static double pct(double diff, double base) {
        return base == 0 ? 0 : diff / base * 100.0;
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String csv(String s) {
        if (s == null) return "";
        return "\"" + s.replace("\"", "'") + "\"";
    }
}
