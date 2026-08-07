package com.example.kite_connect_test.momentum;

/**
 * Zerodha's charges on an equity intraday round trip.
 *
 * Gross P&L on a 15-second scalp is close to meaningless on its own, so every logged trade
 * carries an estimate of what it actually cost. These are the published rates; treat the
 * result as an estimate for analysis, not as a reconciliation against the contract note.
 * Notably it excludes slippage, which on this strategy is usually the largest single cost.
 */
public final class MomentumCharges {

    /** 0.03% of turnover per executed order, capped at 20 rupees. */
    private static final double BROKERAGE_RATE = 0.0003;
    private static final double BROKERAGE_CAP = 20.0;
    /** Securities transaction tax, sell side only for intraday equity. */
    private static final double STT_SELL_RATE = 0.00025;
    /** NSE cash segment transaction charge on turnover. */
    private static final double EXCHANGE_TXN_RATE = 0.0000297;
    /** SEBI turnover fee, 10 rupees per crore. */
    private static final double SEBI_RATE = 0.000001;
    /** Stamp duty, buy side only. */
    private static final double STAMP_DUTY_RATE = 0.00003;
    /** GST on brokerage plus exchange and SEBI charges. */
    private static final double GST_RATE = 0.18;

    private MomentumCharges() { }

    public record Breakdown(
            double brokerage,
            double stt,
            double exchangeTxn,
            double sebi,
            double stampDuty,
            double gst,
            double total
    ) { }

    /**
     * @param buyValue  rupee value of the buy leg
     * @param sellValue rupee value of the sell leg
     */
    public static Breakdown estimate(double buyValue, double sellValue) {
        double turnover = buyValue + sellValue;

        double brokerage = brokerageFor(buyValue) + brokerageFor(sellValue);
        double stt = round(sellValue * STT_SELL_RATE);
        double exchangeTxn = turnover * EXCHANGE_TXN_RATE;
        double sebi = turnover * SEBI_RATE;
        double stampDuty = round(buyValue * STAMP_DUTY_RATE);
        double gst = (brokerage + exchangeTxn + sebi) * GST_RATE;

        double total = brokerage + stt + exchangeTxn + sebi + stampDuty + gst;
        return new Breakdown(round2(brokerage), round2(stt), round2(exchangeTxn), round2(sebi),
                round2(stampDuty), round2(gst), round2(total));
    }

    private static double brokerageFor(double legValue) {
        return Math.min(legValue * BROKERAGE_RATE, BROKERAGE_CAP);
    }

    /** STT and stamp duty are rounded to the nearest rupee. */
    private static double round(double v) {
        return Math.round(v);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
