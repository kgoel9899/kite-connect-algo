package com.example.kite_connect_test.repository;

import com.example.kite_connect_test.model.LegEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LegRepository extends JpaRepository<LegEntity, Integer> {
}
