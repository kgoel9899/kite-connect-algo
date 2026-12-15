package com.example.kite_connect_test.momentum;

/** Static facts about one stock in the universe, loaded once at start of day. */
public record MomentumSymbol(long token,
                             String tradingSymbol,
                             double tickSize,
                             double prevClose,
                             double lowerCircuit,
                             double upperCircuit,
                             int shard) {

    /**
     * NSE equity segment, normal series only. Suffixed series such as -BE, -BZ, -SM or -GB
     * (trade-to-trade, SME, bonds) cannot be shorted intraday, so they are left out. Symbols
     * like BAJAJ-AUTO keep their hyphen because the suffix rule only drops two-character tails.
     */
    public static boolean isTradableEquity(String exchange, String segment, String instrumentType, String tradingSymbol) {
        if (!"NSE".equals(exchange)) return false;
        if (!"EQ".equals(instrumentType)) return false;
        if (segment != null && !"NSE".equals(segment)) return false;
        if (tradingSymbol == null || tradingSymbol.isEmpty()) return false;
        return !tradingSymbol.matches(".*-[A-Z0-9]{2}$");
    }

    public static boolean inPriceBand(double prevClose, double min, double max) {
        return prevClose >= min && prevClose <= max;
    }
}
