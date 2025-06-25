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
    private Integer id;

    private long insToken;
    private String symbol;
    private Double entryPrice;
    private Double exitPrice;
    private Integer qty;
    private String buysell;
    private Double stopLossRupees;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "trade_id")
    private TradeEntity trade;
}