package com.example.kite_connect_test.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "trades")
@Getter
@Setter
public class TradeEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer tradeId;
    private String entryTimestamp;
    private String exitTimestamp;
    private Double pnl = 0.0;
    private Boolean intraday;
    private Double stopLossRupees;
    private Double trailProfitRupees;
    private Double trailSlRupees;

    @OneToMany(mappedBy = "trade", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    private List<LegEntity> legs = new ArrayList<>();

    public void addLeg(LegEntity leg) {
        leg.setTrade(this);
        legs.add(leg);
    }
}
