package com.example.kite_connect_test.service;

import com.zerodhatech.models.Order;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Nifty's 3:15 PM square-off cancels open orders but leaves the momentum strategy's stops alone. */
class NiftySquareOffTest {

    private static Order order(String status, String tag) {
        Order o = new Order();
        o.status = status;
        o.tag = tag;
        return o;
    }

    @Test
    void cancelsOpenOrdersExceptMomentums() {
        assertTrue(NiftyStrategyService.cancelAtSquareOff(order("TRIGGER PENDING", "algoOrder")));
        assertTrue(NiftyStrategyService.cancelAtSquareOff(order("OPEN", null)));
        assertFalse(NiftyStrategyService.cancelAtSquareOff(order("TRIGGER PENDING", "momentum")));
        assertFalse(NiftyStrategyService.cancelAtSquareOff(order("COMPLETE", "algoOrder")));
    }
}
