package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.LocalTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MomentumPropertiesTest {

    @Test
    void bindsTheSettingsAsWrittenInApplicationProperties() {
        Map<String, String> src = Map.of(
                "momentum.live", "false",
                "momentum.entry-start", "09:16",
                "momentum.square-off-time", "15:14",
                "momentum.move-pct", "0.8",
                "momentum.capital-per-trade", "10000");
        MomentumProperties p = new Binder(new MapConfigurationPropertySource(src))
                .bind("momentum", MomentumProperties.class).get();
        assertFalse(p.isLive());
        assertEquals(LocalTime.of(9, 16), p.getEntryStart());
        assertEquals(LocalTime.of(15, 14), p.getSquareOffTime());
        assertEquals(0.8, p.getMovePct());
    }
}
