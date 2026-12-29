package com.ledgerflow.repository;

import com.ledgerflow.domain.PayoutAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PayoutAttemptRepository extends JpaRepository<PayoutAttempt, UUID> {
    List<PayoutAttempt> findByTenantIdAndSettlementBatchIdOrderByAttemptNumberAsc(
            UUID tenantId, UUID settlementBatchId);

    Optional<PayoutAttempt> findByTenantIdAndSettlementBatchIdAndStatus(
            UUID tenantId, UUID settlementBatchId, String status);

    long countByTenantIdAndSettlementBatchId(UUID tenantId, UUID settlementBatchId);

    /**
     * payout state for a whole page of settlement
     * batches in ONE query (no per-batch N+1). One row per batch that
     * has at least one attempt: {settlementBatchId, status of the
     * latest attempt (highest attemptNumber), total attempt count}.
     * Batches with no attempts return no row; the caller renders
     * those as payoutStatus "NONE", count 0.
     */
    @Query("select a.settlementBatch.id, a.status, "
         + "(select count(b) from PayoutAttempt b "
         + " where b.tenantId = :tenantId and b.settlementBatch.id = a.settlementBatch.id) "
         + "from PayoutAttempt a where a.tenantId = :tenantId "
         + "and a.settlementBatch.id in :batchIds "
         + "and a.attemptNumber = (select max(b.attemptNumber) from PayoutAttempt b "
         + " where b.tenantId = :tenantId and b.settlementBatch.id = a.settlementBatch.id)")
    List<Object[]> latestPayoutSummary(@Param("tenantId") UUID tenantId,
                                       @Param("batchIds") java.util.Collection<UUID> batchIds);
}
