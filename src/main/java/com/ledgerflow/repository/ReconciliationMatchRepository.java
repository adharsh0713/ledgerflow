package com.ledgerflow.repository;

import com.ledgerflow.domain.ReconciliationMatch;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ReconciliationMatchRepository extends JpaRepository<ReconciliationMatch, UUID> {
}
