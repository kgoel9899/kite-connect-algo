package com.example.kite_connect_test;

import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import lombok.Getter;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class Trade {
    final String tradeId;
    @Getter
    final List<Leg> legs = new ArrayList<>();
    final double niftySpot;
    final int atmStrike;
    final String entryTimestamp;
    String exitTimestamp;
    final String tradeLogFile;

    Trade(String tradeId, double niftySpot, int atmStrike) {
        this.tradeId = tradeId;
        this.niftySpot = niftySpot;
        this.atmStrike = atmStrike;
        this.entryTimestamp = NiftyStrategyService.getTimestamp();
        this.tradeLogFile = "trade_" + tradeId + ".csv";
    }

    void addLeg(Leg leg) {
        legs.add(leg);
    }

    void close(Map<String, Double> ltpMap) throws KiteException, Exception {
        this.exitTimestamp = NiftyStrategyService.getTimestamp();
        for (Leg leg : legs) {
            double exitPrice = ltpMap.getOrDefault(leg.getSymbol(), leg.entryPrice);
            leg.close(exitPrice);
//            NiftyStrategyService.logTrade("EXIT", leg, tradeId);
//            logTradeEvent(this, timestamp, leg);
        }
    }

    void logPnL(Map<String, Double> ltpMap) {
        double totalPnl = 0;
        for (Leg leg : legs) {
            if(leg.closed) {
                totalPnl += leg.getPnL();
                continue;
            }
            double ltp = ltpMap.getOrDefault(leg.getSymbol(), leg.entryPrice);
            double diff = leg.buysell.equals("SELL") ? (leg.entryPrice - ltp) : (ltp - leg.entryPrice);
            double pnl = diff * leg.qty;
            totalPnl += pnl;
        }
        String logEntry = String.format("%s,%s,%.2f",
                NiftyStrategyService.getTimestamp(), tradeId, totalPnl);
        try (PrintWriter writer = new PrintWriter(new FileWriter(NiftyStrategyService.PNL_LOG, true))) {
            writer.println(logEntry);
        } catch (IOException e) {
            System.err.println("Error writing PnL for " + tradeId + ": " + e.getMessage());
        }
    }

}