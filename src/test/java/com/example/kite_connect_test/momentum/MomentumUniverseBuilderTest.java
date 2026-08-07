package com.example.kite_connect_test.momentum;

import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.MarketDepth;
import com.zerodhatech.models.Quote;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.example.kite_connect_test.momentum.MomentumUniverseBuilder.Rejection;
import static com.example.kite_connect_test.momentum.MomentumUniverseBuilder.ScreenOutcome;
import static org.junit.jupiter.api.Assertions.*;

class MomentumUniverseBuilderTest {

    private MomentumProperties props;

    @BeforeEach
    void setUp() {
        props = new MomentumProperties();
        props.setMinPrice(300);
        props.setMaxPrice(10_000);
        props.setMaxSpreadPercent(0.2);
    }

    private static Instrument instrument(String symbol) {
        Instrument i = new Instrument();
        i.exchange = "NSE";
        i.tradingsymbol = symbol;
        i.instrument_type = "EQ";
        i.segment = "NSE";
        i.instrument_token = symbol.hashCode();
        return i;
    }

    private static Depth level(double price, int qty) {
        Depth d = new Depth();
        d.setPrice(price);
        d.setQuantity(qty);
        d.setOrders(1);
        return d;
    }

    private static Quote quote(double last, double bid, double ask) {
        Quote q = new Quote();
        q.lastPrice = last;
        q.averagePrice = last;
        q.volumeTradedToday = 100_000;
        q.depth = new MarketDepth();
        q.depth.buy = List.of(level(bid, 500));
        q.depth.sell = List.of(level(ask, 500));
        return q;
    }

    private Rejection screenOf(Quote q) {
        return MomentumUniverseBuilder.screen(instrument("TEST"), q, props).rejection();
    }

    @Test
    void acceptsAStockInBandWithATightSpread() {
        // mid 1000.05, spread 0.10 -> 0.00999%
        ScreenOutcome out = MomentumUniverseBuilder.screen(
                instrument("RELIANCE"), quote(1000.0, 1000.00, 1000.10), props);

        assertEquals(Rejection.ACCEPTED, out.rejection());
        assertNotNull(out.screened());
        assertEquals(0.00999, out.screened().spreadPercent(), 1e-5);
        assertEquals("RELIANCE", out.screened().instrument().tradingsymbol);
    }

    @Test
    void rejectsBelowThreeHundredAndAboveTenThousand() {
        assertEquals(Rejection.PRICE_OUT_OF_RANGE, screenOf(quote(299.95, 299.90, 300.00)));
        assertEquals(Rejection.PRICE_OUT_OF_RANGE, screenOf(quote(10_000.01, 10_000.00, 10_000.05)));
        // Both boundaries are inclusive.
        assertEquals(Rejection.ACCEPTED, screenOf(quote(300.0, 299.98, 300.02)));
        assertEquals(Rejection.ACCEPTED, screenOf(quote(10_000.0, 9_999.9, 10_000.1)));
    }

    @Test
    void rejectsSpreadWiderThanTheLimitAndKeepsTheBoundary() {
        // bid 500, ask 502 -> mid 501, spread 2/501 = 0.3992% -> out
        assertEquals(Rejection.SPREAD_TOO_WIDE, screenOf(quote(501.0, 500.0, 502.0)));

        // bid 500, ask 501 -> mid 500.5, spread 1/500.5 = 0.1998% -> just inside
        assertEquals(Rejection.ACCEPTED, screenOf(quote(500.5, 500.0, 501.0)));
    }

    @Test
    void rejectsMissingOrOneSidedDepth() {
        assertEquals(Rejection.NO_QUOTE, screenOf(null));

        Quote noDepth = quote(500, 499, 501);
        noDepth.depth = null;
        assertEquals(Rejection.NO_DEPTH, screenOf(noDepth));

        Quote emptySell = quote(500, 499, 501);
        emptySell.depth.sell = List.of();
        assertEquals(Rejection.NO_DEPTH, screenOf(emptySell));

        // Upper circuit: bids stacked, no offers. Quantity zero rather than an empty list.
        Quote circuit = quote(500, 499, 501);
        circuit.depth.sell = List.of(level(0, 0));
        assertEquals(Rejection.NO_DEPTH, screenOf(circuit));
    }

    @Test
    void rejectsACrossedOrLockedBook() {
        assertEquals(Rejection.CROSSED_OR_LOCKED, screenOf(quote(500, 501.0, 500.0)));
        assertEquals(Rejection.CROSSED_OR_LOCKED, screenOf(quote(500, 500.0, 500.0)));
    }

    @Test
    void turnoverUsesAveragePriceWhenAvailable() {
        Quote q = quote(1000.0, 999.9, 1000.1);
        q.volumeTradedToday = 250_000;
        q.averagePrice = 980.0;

        ScreenOutcome out = MomentumUniverseBuilder.screen(instrument("X"), q, props);
        assertEquals(Rejection.ACCEPTED, out.rejection());
        assertEquals(250_000d * 980.0, out.screened().turnover(), 1e-6);
    }
}
