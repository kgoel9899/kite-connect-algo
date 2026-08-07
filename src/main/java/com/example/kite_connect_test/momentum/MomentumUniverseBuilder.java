package com.example.kite_connect_test.momentum;

import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.Quote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Screens the NSE equity list down to the instruments actually worth streaming:
 * priced in a sane band and quoting a tight enough bid/ask to be tradeable with a
 * market order.
 *
 * Runs once at the configured build time. It costs one /quote call per 500 instruments
 * at Kite's 1 request/second limit for that endpoint, so the whole NSE equity list is
 * about five calls and six seconds.
 *
 * The spread is a point-in-time snapshot. It is a proxy for "this name is liquid
 * right now", not a guarantee about the spread you will get at entry -- a stock that
 * has just moved 2% in one window will be quoting far wider than it was at 09:20.
 */
@Component
public class MomentumUniverseBuilder {

    private static final Logger logger = LoggerFactory.getLogger(MomentumUniverseBuilder.class);

    private final MomentumProperties props;
    private final KiteConnect kiteConnect;

    public MomentumUniverseBuilder(MomentumProperties props, KiteConnect kiteConnect) {
        this.props = props;
        this.kiteConnect = kiteConnect;
    }

    /** Why an instrument did not make the cut. Counted and logged so the screen is tunable. */
    public enum Rejection {
        ACCEPTED,
        NO_QUOTE,
        PRICE_OUT_OF_RANGE,
        NO_DEPTH,
        CROSSED_OR_LOCKED,
        SPREAD_TOO_WIDE
    }

    /** A screened instrument plus the numbers that got it in. */
    public record Screened(Instrument instrument, double lastPrice, double spreadPercent, double turnover) { }

    public record ScreenOutcome(Rejection rejection, Screened screened) {
        static ScreenOutcome reject(Rejection r) {
            return new ScreenOutcome(r, null);
        }
    }

    /**
     * Pure screening decision for one instrument, split out from the network call so it
     * can be tested directly.
     *
     * Spread is expressed against the mid price: (ask - bid) / ((ask + bid) / 2).
     */
    public static ScreenOutcome screen(Instrument inst, Quote quote, MomentumProperties props) {
        if (quote == null) return ScreenOutcome.reject(Rejection.NO_QUOTE);

        double last = quote.lastPrice;
        if (last < props.getMinPrice() || last > props.getMaxPrice()) {
            return ScreenOutcome.reject(Rejection.PRICE_OUT_OF_RANGE);
        }

        if (quote.depth == null || quote.depth.buy == null || quote.depth.sell == null
                || quote.depth.buy.isEmpty() || quote.depth.sell.isEmpty()) {
            return ScreenOutcome.reject(Rejection.NO_DEPTH);
        }
        Depth bestBid = quote.depth.buy.get(0);
        Depth bestAsk = quote.depth.sell.get(0);
        double bid = bestBid.getPrice();
        double ask = bestAsk.getPrice();
        if (bid <= 0 || ask <= 0 || bestBid.getQuantity() <= 0 || bestAsk.getQuantity() <= 0) {
            // One side empty: usually a stock stuck in a circuit, or not trading at all.
            return ScreenOutcome.reject(Rejection.NO_DEPTH);
        }
        if (ask <= bid) {
            // Crossed or locked book. The snapshot is stale or the stock is halted;
            // either way the spread number would be meaningless or negative.
            return ScreenOutcome.reject(Rejection.CROSSED_OR_LOCKED);
        }

        double mid = (ask + bid) / 2.0;
        double spreadPercent = (ask - bid) / mid * 100.0;
        if (spreadPercent > props.getMaxSpreadPercent()) {
            return ScreenOutcome.reject(Rejection.SPREAD_TOO_WIDE);
        }

        // Traded value so far today. Used only to rank when more names qualify than we
        // are allowed to stream; it is a far better tiebreak than alphabetical order.
        double turnover = quote.volumeTradedToday * (quote.averagePrice > 0 ? quote.averagePrice : last);
        return new ScreenOutcome(Rejection.ACCEPTED,
                new Screened(inst, last, spreadPercent, turnover));
    }

    /**
     * Quote every candidate in batches, apply the screen, and return the survivors
     * ranked by traded value, capped at momentum.max-symbols.
     */
    public List<Instrument> build(List<Instrument> candidates) {
        Map<Rejection, Integer> tally = new EnumMap<>(Rejection.class);
        for (Rejection r : Rejection.values()) tally.put(r, 0);

        List<Screened> accepted = new ArrayList<>();
        int batchSize = Math.min(Math.max(1, props.getQuoteBatchSize()), 500);
        long pace = Math.max(0, props.getQuoteBatchDelayMillis());
        int batches = (candidates.size() + batchSize - 1) / batchSize;

        logger.info("Screening {} {} instruments for price {}-{} and spread <= {}% "
                        + "in {} quote batches of {}",
                candidates.size(), props.getExchange(), props.getMinPrice(), props.getMaxPrice(),
                props.getMaxSpreadPercent(), batches, batchSize);

        for (int start = 0; start < candidates.size(); start += batchSize) {
            List<Instrument> batch = candidates.subList(start, Math.min(start + batchSize, candidates.size()));
            String[] keys = new String[batch.size()];
            for (int i = 0; i < batch.size(); i++) {
                keys[i] = batch.get(i).exchange + ":" + batch.get(i).tradingsymbol;
            }

            Map<String, Quote> quotes;
            try {
                quotes = kiteConnect.getQuote(keys);
            } catch (Exception | com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException e) {
                // One bad batch should cost us those names, not the whole universe.
                logger.error("Quote batch {}-{} failed; skipping those {} instruments",
                        start, start + batch.size(), batch.size(), e);
                tally.merge(Rejection.NO_QUOTE, batch.size(), Integer::sum);
                sleep(pace);
                continue;
            }

            for (int i = 0; i < batch.size(); i++) {
                ScreenOutcome outcome = screen(batch.get(i), quotes.get(keys[i]), props);
                tally.merge(outcome.rejection(), 1, Integer::sum);
                if (outcome.screened() != null) accepted.add(outcome.screened());
            }

            // Kite allows 1 quote request per second on this endpoint.
            if (start + batchSize < candidates.size()) sleep(pace);
        }

        logger.info("Universe screen: {} accepted, {} no quote, {} price out of {}-{}, "
                        + "{} no depth, {} crossed/locked, {} spread > {}%",
                tally.get(Rejection.ACCEPTED), tally.get(Rejection.NO_QUOTE),
                tally.get(Rejection.PRICE_OUT_OF_RANGE), props.getMinPrice(), props.getMaxPrice(),
                tally.get(Rejection.NO_DEPTH), tally.get(Rejection.CROSSED_OR_LOCKED),
                tally.get(Rejection.SPREAD_TOO_WIDE), props.getMaxSpreadPercent());

        accepted.sort(Comparator.comparingDouble(Screened::turnover).reversed());
        if (accepted.size() > props.getMaxSymbols()) {
            logger.info("{} instruments passed the screen but momentum.max-symbols is {}; "
                            + "keeping the {} with the highest traded value today",
                    accepted.size(), props.getMaxSymbols(), props.getMaxSymbols());
            accepted = accepted.subList(0, props.getMaxSymbols());
        }

        if (!accepted.isEmpty()) {
            Screened tightest = accepted.stream()
                    .min(Comparator.comparingDouble(Screened::spreadPercent)).orElseThrow();
            Screened widest = accepted.stream()
                    .max(Comparator.comparingDouble(Screened::spreadPercent)).orElseThrow();
            logger.info("Universe: {} instruments, spreads {}% ({}) to {}% ({})",
                    accepted.size(),
                    String.format(Locale.ROOT, "%.4f", tightest.spreadPercent()),
                    tightest.instrument().tradingsymbol,
                    String.format(Locale.ROOT, "%.4f", widest.spreadPercent()),
                    widest.instrument().tradingsymbol);
        }

        List<Instrument> result = new ArrayList<>(accepted.size());
        for (Screened s : accepted) result.add(s.instrument());
        return result;
    }

    private void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
