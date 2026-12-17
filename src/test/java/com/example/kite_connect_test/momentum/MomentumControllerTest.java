package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The page's close-all button closes momentum trades without stopping new ones; the bare API call does both. */
class MomentumControllerTest {

    @Test
    void pageButtonClosesTradesButKeepsTrading() {
        MomentumEngine engine = mock(MomentumEngine.class);
        new MomentumController(engine).exitAll(false);
        verify(engine).exitAll("closed from the page");
        verify(engine, never()).pause(anyString());
    }

    @Test
    void apiExitAllAlsoStopsNewTrades() {
        MomentumEngine engine = mock(MomentumEngine.class);
        new MomentumController(engine).exitAll(true);
        verify(engine).pause("exit-all from the API");
        verify(engine).exitAll("exited from the API");
    }
}
