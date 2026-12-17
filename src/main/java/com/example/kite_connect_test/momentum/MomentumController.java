package com.example.kite_connect_test.momentum;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Watch and steer the momentum strategy. Like the rest of this app's API, it has no login. */
@RestController
@RequestMapping("/api/momentum")
public class MomentumController {

    private final MomentumEngine engine;

    public MomentumController(MomentumEngine engine) {
        this.engine = engine;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return engine.status();
    }

    @GetMapping("/positions")
    public List<MomentumPosition.MomentumPositionView> positions() {
        return engine.positionViews();
    }

    @PostMapping("/pause")
    public Map<String, Object> pause() {
        engine.pause("paused from the API");
        return engine.status();
    }

    @PostMapping("/resume")
    public Map<String, Object> resume() {
        engine.resume();
        return engine.status();
    }

    /** The page's "Enable momentum trading in real life" button. Starts as momentum.live (false) after every restart. */
    @PostMapping("/live")
    public Map<String, Object> live(@RequestParam boolean enabled) {
        engine.setLive(enabled);
        return engine.status();
    }

    @PostMapping("/exit/{id}")
    public ResponseEntity<String> exit(@PathVariable String id) {
        return engine.exitOne(id, "exited from the API")
                ? ResponseEntity.ok("exiting " + id)
                : ResponseEntity.notFound().build();
    }

    /**
     * Closes every open momentum trade and cancels waiting entries. By default it also stops new
     * trades (a kill switch); the page's close-all button passes stopNewTrades=false.
     */
    @PostMapping("/exit-all")
    public Map<String, Object> exitAll(@RequestParam(defaultValue = "true") boolean stopNewTrades) {
        if (stopNewTrades) engine.pause("exit-all from the API");
        engine.exitAll(stopNewTrades ? "exited from the API" : "closed from the page");
        return engine.status();
    }
}
