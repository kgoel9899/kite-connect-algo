package com.example.kite_connect_test.screener;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Start a scan, watch it run, read what it found.
 *
 * A scan takes minutes, so it is never done inside a request — {@code /scan} returns
 * immediately and the UI polls {@code /status}.
 */
@RestController
@RequestMapping("/api/screener/gaps")
public class GapScreenerController {

    private final GapScreenerService service;

    public GapScreenerController(GapScreenerService service) {
        this.service = service;
    }

    @PostMapping("/scan")
    public ResponseEntity<Map<String, Object>> scan() {
        boolean started = service.startScan();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("started", started);
        body.put("status", service.status());
        // 409 rather than an error: a scan already running is a fine state to be in.
        return started ? ResponseEntity.ok(body)
                : ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @PostMapping("/cancel")
    public Map<String, Object> cancel() {
        service.cancel();
        return service.status();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return service.status();
    }

    /**
     * @param status optional filter, {@code FILLING} or {@code APPROACHING}
     * @param limit  0 for everything
     */
    @GetMapping
    public Map<String, Object> results(@RequestParam(required = false) String status,
                                       @RequestParam(defaultValue = "0") int limit) {
        List<GapCandidate> all = service.results();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (GapCandidate c : all) {
            if (status != null && !status.isBlank()
                    && !c.status().name().equalsIgnoreCase(status.trim())) {
                continue;
            }
            rows.add(toRow(c));
            if (limit > 0 && rows.size() >= limit) break;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", rows.size());
        body.put("totalCandidates", all.size());
        body.put("scan", service.status());
        body.put("results", rows);
        return body;
    }

    private static Map<String, Object> toRow(GapCandidate c) {
        Gap g = c.gap();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", c.tradingSymbol());
        m.put("token", c.instrumentToken());
        m.put("exchange", c.exchange());
        m.put("status", c.status().name());
        m.put("direction", g.direction().name());
        m.put("gapDate", g.date().toString());
        m.put("ageDays", c.ageDays());
        m.put("gapBottom", round(g.bottom()));
        m.put("gapTop", round(g.top()));
        m.put("gapMidpoint", round(g.midpoint()));
        m.put("gapPercent", round(g.gapPercent()));
        m.put("lastClose", round(c.lastClose()));
        m.put("distancePercent", round(c.distancePercent()));
        m.put("fillPercent", round(c.fillPercent()));
        m.put("openGapCount", c.openGapCount());
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
