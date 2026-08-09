package com.example.kite_connect_test.screener;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.HistoricalData;
import com.zerodhatech.models.Instrument;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs the gap screen across the whole NSE equity list.
 *
 * <h2>Why this is a background job and not a request handler</h2>
 * Kite's historical endpoint allows 3 requests a second and there is no bulk form — one call
 * per instrument, ~2000 instruments, so a full scan takes around 12 minutes no matter how it
 * is written. That cannot sit inside an HTTP request. The UI starts a scan, polls status, and
 * reads results when it finishes.
 *
 * <h2>Requires the historical data subscription</h2>
 * Kite bills historical data as a separate add-on. Without it every call returns a
 * permission error, so the scan gives up after {@code maxConsecutiveFailures} rather than
 * spending twelve minutes collecting the same 403 two thousand times.
 */
@Service
public class GapScreenerService {

    private static final Logger logger = LoggerFactory.getLogger(GapScreenerService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    public enum State { IDLE, RUNNING, DONE, FAILED, CANCELLED }

    private final GapScreenerProperties props;
    private final KiteConnect kiteConnect;

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gap-screener");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    private volatile State state = State.IDLE;
    private volatile String message = "";
    private volatile long startedAtMs;
    private volatile long finishedAtMs;
    private final AtomicInteger scanned = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private volatile List<GapCandidate> results = List.of();
    private volatile String lastScannedSymbol = "";

    public GapScreenerService(GapScreenerProperties props, KiteConnect kiteConnect) {
        this.props = props;
        this.kiteConnect = kiteConnect;
        scheduleAutoScan();
    }

    // ---- lifecycle ---------------------------------------------------------

    /** @return false if a scan is already in flight */
    public boolean startScan() {
        if (!props.isEnabled()) {
            message = "Screener is disabled (screener.enabled=false)";
            return false;
        }
        if (!running.compareAndSet(false, true)) return false;

        cancelRequested.set(false);
        state = State.RUNNING;
        message = "Fetching instrument list";
        startedAtMs = System.currentTimeMillis();
        finishedAtMs = 0;
        scanned.set(0);
        total.set(0);
        failed.set(0);
        lastScannedSymbol = "";

        worker.execute(this::runScan);
        return true;
    }

    public void cancel() {
        if (running.get()) {
            cancelRequested.set(true);
            message = "Cancelling";
        }
    }

    private void runScan() {
        try {
            List<Instrument> universe = equityInstruments();
            total.set(universe.size());
            logger.info("Gap screen starting: {} {} instruments, {} days of history, "
                            + "gap {}-{}%, within {}% of the band",
                    universe.size(), props.getExchange(), props.getLookbackDays(),
                    props.getMinGapPercent(), props.getMaxGapPercent(), props.getProximityPercent());
            message = "Scanning";

            GapDetector.Config cfg = config();
            List<GapCandidate> found = new ArrayList<>();
            long delayMs = pacingDelayMs();
            int consecutiveFailures = 0;

            for (Instrument inst : universe) {
                if (cancelRequested.get()) {
                    state = State.CANCELLED;
                    message = "Cancelled after " + scanned.get() + " of " + total.get();
                    publish(found);
                    return;
                }

                lastScannedSymbol = inst.tradingsymbol;
                try {
                    List<DailyBar> bars = dailyBars(inst.instrument_token);
                    consecutiveFailures = 0;
                    GapCandidate c = GapDetector.evaluate(inst.tradingsymbol, inst.instrument_token,
                            inst.exchange, bars, cfg);
                    if (c != null) found.add(c);
                } catch (Exception | KiteException e) {
                    failed.incrementAndGet();
                    consecutiveFailures++;
                    if (consecutiveFailures >= props.getMaxConsecutiveFailures()) {
                        // Almost always the historical add-on missing, or the session expired.
                        state = State.FAILED;
                        message = consecutiveFailures + " consecutive failures, giving up. "
                                + "Historical data is a paid Kite add-on and the access token "
                                + "must be current. Last error: " + e.getMessage();
                        logger.error("Gap screen abandoned after {} consecutive failures",
                                consecutiveFailures, e);
                        publish(found);
                        return;
                    }
                    logger.debug("No history for {}: {}", inst.tradingsymbol, e.toString());
                }

                scanned.incrementAndGet();
                sleep(delayMs);
            }

            publish(found);
            state = State.DONE;
            message = found.size() + " of " + total.get() + " stocks are at an open gap";
            logger.info("Gap screen complete: {} candidates from {} instruments ({} failed) in {}s",
                    found.size(), total.get(), failed.get(),
                    (System.currentTimeMillis() - startedAtMs) / 1000);
        } catch (Exception | KiteException e) {
            state = State.FAILED;
            message = "Scan failed: " + e.getMessage();
            logger.error("Gap screen failed", e);
        } finally {
            finishedAtMs = System.currentTimeMillis();
            running.set(false);
        }
    }

    private void publish(List<GapCandidate> found) {
        // Closest to the band first -- that is the whole point of the screen.
        found.sort(Comparator.comparingDouble(c -> Math.abs(c.distancePercent())));
        results = List.copyOf(found);
    }

    // ---- data --------------------------------------------------------------

    private List<Instrument> equityInstruments() throws Exception, KiteException {
        List<Instrument> all = kiteConnect.getInstruments(props.getExchange());
        List<Instrument> equities = new ArrayList<>();
        for (Instrument i : all) {
            if (!"EQ".equalsIgnoreCase(i.instrument_type)) continue;
            if (!props.getExchange().equalsIgnoreCase(i.segment)) continue;
            equities.add(i);
        }
        equities.sort(Comparator.comparing(i -> i.tradingsymbol));
        int cap = props.getMaxSymbols();
        return cap > 0 && equities.size() > cap ? equities.subList(0, cap) : equities;
    }

    /** One year of daily candles, oldest first. */
    List<DailyBar> dailyBars(long token) throws Exception, KiteException {
        ZonedDateTime to = ZonedDateTime.now(IST);
        ZonedDateTime from = to.minusDays(props.getLookbackDays());

        HistoricalData data = kiteConnect.getHistoricalData(
                Date.from(from.toInstant()), Date.from(to.toInstant()),
                String.valueOf(token), "day", false, false);

        List<DailyBar> bars = new ArrayList<>();
        if (data == null || data.dataArrayList == null) return bars;
        for (HistoricalData d : data.dataArrayList) {
            LocalDate date = parseDate(d.timeStamp);
            if (date == null) continue;
            bars.add(new DailyBar(date, d.open, d.high, d.low, d.close, d.volume));
        }
        return bars;
    }

    /** Kite returns {@code 2025-04-01T00:00:00+0530}; only the date part matters here. */
    static LocalDate parseDate(String timestamp) {
        if (timestamp == null || timestamp.length() < 10) return null;
        try {
            return LocalDate.parse(timestamp.substring(0, 10));
        } catch (Exception e) {
            return null;
        }
    }

    private GapDetector.Config config() {
        return new GapDetector.Config(
                props.getMinGapPercent(), props.getMaxGapPercent(), props.getProximityPercent(),
                props.getMinAgeDays(), props.getMinPrice(), props.getMaxPrice(),
                props.getMinAvgVolume());
    }

    long pacingDelayMs() {
        double rps = props.getHistoricalRequestsPerSecond();
        if (rps <= 0) return 0;
        return (long) Math.ceil(1000.0 / rps);
    }

    // ---- auto scan ---------------------------------------------------------

    private void scheduleAutoScan() {
        String at = props.getAutoScanTime();
        if (at == null || at.isBlank()) return;
        LocalTime when;
        try {
            when = LocalTime.parse(at.trim());
        } catch (Exception e) {
            logger.error("screener.auto-scan-time '{}' is not HH:mm; automatic scanning is off", at);
            return;
        }
        // Checked every minute rather than scheduled once, so a restart cannot miss the slot.
        worker.scheduleAtFixedRate(() -> {
            try {
                ZonedDateTime now = ZonedDateTime.now(IST);
                if (now.toLocalTime().getHour() == when.getHour()
                        && now.toLocalTime().getMinute() == when.getMinute()
                        && !running.get()) {
                    logger.info("Automatic gap scan at {}", at);
                    startScan();
                }
            } catch (Exception e) {
                logger.error("Auto scan check failed", e);
            }
        }, 60, 60, TimeUnit.SECONDS);
        logger.info("Gap screen will run automatically at {} IST", at);
    }

    // ---- read side ---------------------------------------------------------

    public List<GapCandidate> results() {
        return results;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("state", state.name());
        m.put("message", message);
        m.put("scanned", scanned.get());
        m.put("total", total.get());
        m.put("failed", failed.get());
        m.put("candidates", results.size());
        m.put("lastSymbol", lastScannedSymbol);
        int t = total.get();
        m.put("progressPercent", t == 0 ? 0
                : Math.round(scanned.get() * 1000.0 / t) / 10.0);
        m.put("startedAt", startedAtMs == 0 ? null : format(startedAtMs));
        m.put("finishedAt", finishedAtMs == 0 ? null : format(finishedAtMs));
        if (state == State.RUNNING && scanned.get() > 0) {
            long elapsed = System.currentTimeMillis() - startedAtMs;
            long remaining = (long) ((double) elapsed / scanned.get() * (t - scanned.get()));
            m.put("etaSeconds", remaining / 1000);
        }
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("lookbackDays", props.getLookbackDays());
        cfg.put("minGapPercent", props.getMinGapPercent());
        cfg.put("maxGapPercent", props.getMaxGapPercent());
        cfg.put("proximityPercent", props.getProximityPercent());
        cfg.put("minAgeDays", props.getMinAgeDays());
        m.put("config", cfg);
        return m;
    }

    private static String format(long ms) {
        return ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), IST)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    static String pct(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void shutdown() {
        cancelRequested.set(true);
        worker.shutdownNow();
    }
}
