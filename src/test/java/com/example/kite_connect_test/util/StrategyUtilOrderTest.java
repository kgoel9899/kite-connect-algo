package com.example.kite_connect_test.util;

import com.example.kite_connect_test.model.LegItem;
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

/** The original StrategyUtil calls still send exactly what they sent before. */
class StrategyUtilOrderTest {

    @Test
    void originalSlOrderIsUnchanged() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        Order o = new Order(); o.orderId = "1";
        when(kite.placeOrder(any(OrderParams.class), eq(Constants.VARIETY_REGULAR))).thenReturn(o);
        LegItem leg = new LegItem();
        leg.setExchange("NFO"); leg.setSymbol("NIFTYX"); leg.setQty(75); leg.setBuysell("SELL");
        assertEquals("1", StrategyUtil.placeRealSLOrder(leg, true, 131.0, kite));
        ArgumentCaptor<OrderParams> c = ArgumentCaptor.forClass(OrderParams.class);
        verify(kite).placeOrder(c.capture(), eq(Constants.VARIETY_REGULAR));
        OrderParams p = c.getValue();
        assertEquals(Constants.TRANSACTION_TYPE_BUY, p.transactionType);
        assertEquals(Constants.ORDER_TYPE_SL, p.orderType);
        assertEquals(131.0, p.triggerPrice);
        assertEquals(131.0, p.price);
        assertNull(p.tag);
    }

    @Test
    void originalLimitOrderIsUnchanged() throws Throwable {
        KiteConnect kite = mock(KiteConnect.class);
        Order o = new Order(); o.orderId = "2";
        when(kite.placeOrder(any(OrderParams.class), eq(Constants.VARIETY_REGULAR))).thenReturn(o);
        assertEquals("2", StrategyUtil.placeRealLimitOrder("NFO", "ABC", true, false, 0.15, 500, kite));
        ArgumentCaptor<OrderParams> c = ArgumentCaptor.forClass(OrderParams.class);
        verify(kite).placeOrder(c.capture(), eq(Constants.VARIETY_REGULAR));
        OrderParams p = c.getValue();
        assertEquals(Constants.PRODUCT_NRML, p.product);
        assertEquals(Constants.ORDER_TYPE_LIMIT, p.orderType);
        assertEquals(0.15, p.price);
        assertNull(p.tag);
    }
}
