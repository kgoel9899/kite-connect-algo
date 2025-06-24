package com.example.kite_connect_test.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

@Entity
@Table(name = "legs")
@Getter
@Setter
public class LegEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private long insToken;
    private String symbol;
    private double entryPrice;
    private Double exitPrice;
    private int qty;
    private String buysell;
    private boolean closed = false;
    private Double stopLossRupees;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "trade_id")
    private TradeEntity trade;
}