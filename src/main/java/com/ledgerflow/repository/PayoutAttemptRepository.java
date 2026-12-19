package com.ledgerflow.repository;

import com.ledgerflow.domain.PayoutAttempt;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PayoutAttemptRepository extends JpaRepository<PayoutAttempt, UUID> {
    List<PayoutAttempt> findByTenantIdAndSettlementBatchIdOrderByAttemptNumberAsc(
            UUID tenantId, UUID settlementBatchId);

    Optional<PayoutAttempt> findByTenantIdAndSettlementBatchIdAndStatus(
            UUID tenantId, UUID settlementBatchId, String status);

    long countByTenantIdAndSettlementBatchId(UUID tenantId, UUID settlementBatchId);
}
