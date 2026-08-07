package com.example.kite_connect_test.momentum;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MomentumChargesTest {

    /**
     * A 1,00,000 position round-tripped flat. Worth pinning down: this is the number the
     * strategy has to clear before a trade is worth taking at all.
     */
    @Test
    void oneLakhRoundTripCostsAboutNinetyRupees() {
        MomentumCharges.Breakdown b = MomentumCharges.estimate(100_000, 100_000);

        // 0.03% of 1,00,000 is 30, under the 20 cap? No -- 30 > 20, so the cap binds.
        assertEquals(40.0, b.brokerage(), 0.01, "20 per leg, capped");
        assertEquals(25.0, b.stt(), 0.01, "0.025% of the sell leg");
        assertEquals(5.94, b.exchangeTxn(), 0.01, "0.00297% of 2,00,000 turnover");
        assertEquals(0.20, b.sebi(), 0.01);
        assertEquals(3.0, b.stampDuty(), 0.01, "0.003% of the buy leg");
        assertEquals(8.30, b.gst(), 0.05, "18% of brokerage + exchange + sebi");

        assertEquals(82.44, b.total(), 0.10);
        // About 0.08% of the position: the breakeven move.
        assertEquals(0.082, b.total() / 100_000 * 100, 0.01);
    }

    @Test
    void brokerageCapBindsOnlyAboveAboutSixtySixThousand() {
        // 0.03% of 50,000 = 15, under the cap.
        MomentumCharges.Breakdown small = MomentumCharges.estimate(50_000, 50_000);
        assertEquals(30.0, small.brokerage(), 0.01);

        // 0.03% of 70,000 = 21, so the 20 cap applies.
        MomentumCharges.Breakdown large = MomentumCharges.estimate(70_000, 70_000);
        assertEquals(40.0, large.brokerage(), 0.01);
    }

    @Test
    void sttFallsOnTheSellLegAndStampDutyOnTheBuyLeg() {
        // Sold higher than bought: STT is charged on the larger sell value.
        MomentumCharges.Breakdown b = MomentumCharges.estimate(100_000, 102_000);
        assertEquals(26.0, b.stt(), 0.01, "0.025% of 1,02,000, rounded");
        assertEquals(3.0, b.stampDuty(), 0.01, "0.003% of 1,00,000");
    }

    @Test
    void aProfitableTradeStillHasToClearTheCharges() {
        // A 1% gain on a 1,00,000 position.
        MomentumCharges.Breakdown b = MomentumCharges.estimate(100_000, 101_000);
        double gross = 1_000;
        assertTrue(gross - b.total() > 0, "1% should comfortably clear charges");
        assertTrue(b.total() < 100, "charges on a 1 lakh round trip stay under 100");
    }

    @Test
    void aTinyWinnerIsActuallyALoserAfterCharges() {
        // Up 0.05% on 1,00,000 = 50 rupees gross, against ~83 of charges.
        MomentumCharges.Breakdown b = MomentumCharges.estimate(100_000, 100_050);
        assertTrue(50 - b.total() < 0, "a 0.05% move does not cover the round trip");
    }
}
