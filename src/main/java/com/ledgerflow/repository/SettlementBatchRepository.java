package com.ledgerflow.repository;

import com.ledgerflow.domain.SettlementBatch;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

public interface SettlementBatchRepository extends JpaRepository<SettlementBatch, UUID> {
    Optional<SettlementBatch> findByMerchantIdAndPeriodStartAndPeriodEnd(
            UUID merchantId, LocalDate periodStart, LocalDate periodEnd);
}
