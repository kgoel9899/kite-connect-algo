package com.example.kite_connect_test.momentum;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Momentum's new orders go through StrategyUtil, with the momentum tag. */
class KiteMomentumBrokerTest {

    private static Order order(String id) {
        Order o = new Order();
        o.orderId = id;
        return o;
    }

    @Test
    void entryLimitUsesStrategyUtilWithMomentumTag() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        when(kite.placeOrder(any(OrderParams.class), eq(Constants.VARIETY_REGULAR))).thenReturn(order("101"));
        assertEquals("101", new KiteMomentumBroker(kite).placeLimit("ACME", true, 40, 2501.5));

        ArgumentCaptor<OrderParams> c = ArgumentCaptor.forClass(OrderParams.class);
        verify(kite).placeOrder(c.capture(), eq(Constants.VARIETY_REGULAR));
        OrderParams p = c.getValue();
        assertEquals(Constants.EXCHANGE_NSE, p.exchange);
        assertEquals("ACME", p.tradingsymbol);
        assertEquals(Constants.TRANSACTION_TYPE_BUY, p.transactionType);
        assertEquals(Constants.ORDER_TYPE_LIMIT, p.orderType);
        assertEquals(Constants.PRODUCT_MIS, p.product);
        assertEquals(40, p.quantity);
        assertEquals(2501.5, p.price);
        assertEquals(KiteMomentumBroker.TAG, p.tag);
    }

    @Test
    void stopForALongIsASellSlLimitWithMomentumTag() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        when(kite.placeOrder(any(OrderParams.class), eq(Constants.VARIETY_REGULAR))).thenReturn(order("102"));
        // the stop for a long position is a SELL order
        assertEquals("102", new KiteMomentumBroker(kite).placeStopLimit("ACME", false, 40, 2450.0, 2440.0));

        ArgumentCaptor<OrderParams> c = ArgumentCaptor.forClass(OrderParams.class);
        verify(kite).placeOrder(c.capture(), eq(Constants.VARIETY_REGULAR));
        OrderParams p = c.getValue();
        assertEquals(Constants.TRANSACTION_TYPE_SELL, p.transactionType);
        assertEquals(Constants.ORDER_TYPE_SL, p.orderType);
        assertEquals(Constants.PRODUCT_MIS, p.product);
        assertEquals(2450.0, p.triggerPrice);
        assertEquals(2440.0, p.price);
        assertEquals(40, p.quantity);
        assertEquals(KiteMomentumBroker.TAG, p.tag);
    }

    @Test
    void failedOrderThrowsSoTheEngineSeesIt() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        when(kite.placeOrder(any(OrderParams.class), any())).thenThrow(new RuntimeException("rejected"));
        assertThrows(Exception.class, () -> new KiteMomentumBroker(kite).placeLimit("ACME", true, 1, 10.0));
    }
}
