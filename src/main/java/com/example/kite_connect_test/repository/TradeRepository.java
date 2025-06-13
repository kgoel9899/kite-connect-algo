package com.example.kite_connect_test.repository;

import com.example.kite_connect_test.model.TradeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TradeRepository extends JpaRepository<TradeEntity, Long> {
    List<TradeEntity> findByClosedFalse();
    List<TradeEntity> findAllByOrderByEntryTimestampDesc();
}
