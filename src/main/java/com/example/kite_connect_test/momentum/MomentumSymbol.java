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

    /**
     * ETFs and liquid or gilt funds trade on NSE as EQ but barely move, so momentum leaves them out.
     * Kite gives no type for them, so this goes by the names: e.g. NIFTYBEES, LIQUIDBETF, CASHIETF,
     * SBI10YGILT, ABSLLIQUID, or an instrument name with ETF in it.
     */
    public static boolean looksLikeFund(String tradingSymbol, String name) {
        String sym = tradingSymbol == null ? "" : tradingSymbol.toUpperCase();
        String nm = name == null ? "" : name.toUpperCase();
        return sym.contains("ETF") || sym.contains("BEES") || sym.contains("LIQUID") || sym.contains("GILT")
                || nm.matches(".*\\bETF\\b.*");
    }

    /**
     * Gap between the best sell and best buy price, as a percent of their midpoint. NaN when either
     * side of the order book is empty, e.g. a stock locked at its circuit limit.
     */
    public static double spreadPct(double bestBid, double bestAsk) {
        if (bestBid <= 0 || bestAsk <= 0 || bestAsk < bestBid) return Double.NaN;
        return (bestAsk - bestBid) / ((bestAsk + bestBid) / 2) * 100;
    }

    public static boolean inPriceBand(double prevClose, double min, double max) {
        return prevClose >= min && prevClose <= max;
    }
}
