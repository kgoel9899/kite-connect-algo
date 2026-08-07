package com.example.kite_connect_test.momentum;

import com.example.kite_connect_test.ticker.TickerManager;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only observability for the scanner. The counters here are how you verify the
 * "no lost ticks" claim in production: ticksDroppedQueueFull must stay at zero, and
 * lateTicksDroppedAfterSeal tells you how often ticks are arriving past the grace window.
 */
@RestController
@RequestMapping("/api/momentum")
public class MomentumController {

    private final MomentumAggregator aggregator;
    private final MomentumOrderExecutor orderExecutor;
    private final MomentumStreamService streamService;
    private final TickerManager tickerManager;
    private final MomentumProperties props;

    public MomentumController(MomentumAggregator aggregator,
                              MomentumOrderExecutor orderExecutor,
                              MomentumStreamService streamService,
                              TickerManager tickerManager,
                              MomentumProperties props) {
        this.aggregator = aggregator;
        this.orderExecutor = orderExecutor;
        this.streamService = streamService;
        this.tickerManager = tickerManager;
        this.props = props;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("started", streamService.isStarted());
        m.put("universeSize", streamService.universe().size());
        m.put("ticker", tickerManager.connectionStats());
        m.put("aggregator", aggregator.stats());
        m.put("executor", orderExecutor.stats());
        return m;
    }

    @GetMapping("/candles/{token}")
    public ResponseEntity<List<Map<String, Object>>> candles(@PathVariable long token) {
        List<MomentumCandle> history = aggregator.getHistory(token);
        if (history.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(history.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", c.getFormattedStart());
            m.put("open", c.getOpen());
            m.put("high", c.getHigh());
            m.put("low", c.getLow());
            m.put("close", c.getClose());
            m.put("volume", c.getVolume());
            m.put("ticks", c.getTickCount());
            m.put("lateTicksAccepted", c.getLateTicksAccepted());
            m.put("volumeReliable", c.isVolumeReliable());
            m.put("movePercent", c.movePercent(props.getMoveBasis()));
            return m;
        }).toList());
    }

    /** Entry orders resting at the exchange, and the positions that have actually filled. */
    @GetMapping("/orders")
    public Map<String, Object> orders() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pending", orderExecutor.getPendingOrders().values());
        m.put("open", orderExecutor.getOpenPositions().values());
        return m;
    }

    /** The instruments the startup screen selected, so the filter can be sanity-checked. */
    @GetMapping("/universe")
    public Map<String, Object> universe() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<Long, String> u = streamService.universe();
        m.put("count", u.size());
        m.put("maxSymbols", props.getMaxSymbols());
        m.put("minPrice", props.getMinPrice());
        m.put("maxPrice", props.getMaxPrice());
        m.put("maxSpreadPercent", props.getMaxSpreadPercent());
        m.put("symbols", u.values().stream().sorted().toList());
        return m;
    }

    /** Manual start, for when the scanner is enabled after the websocket is already up. */
    @PostMapping("/start")
    public ResponseEntity<String> start() {
        streamService.start();
        return ResponseEntity.ok("Momentum scanner start requested.");
    }
}
