package com.ledgerflow.repository;

import com.ledgerflow.domain.SettlementBatch;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SettlementBatchRepository extends JpaRepository<SettlementBatch, UUID> {
    Optional<SettlementBatch> findByTenantIdAndId(UUID tenantId, UUID id);

    /** Batch reference lookup: the console accepts the human-readable
     *  batch reference (STL-...) as well as the UUID (Bug 2). The
     *  reference is unique per tenant. */
    Optional<SettlementBatch> findByTenantIdAndBatchRef(UUID tenantId, String batchRef);

    /** All batches of one merchant, e.g. so the merchant ledger can include settlement/payout entries. */
    List<SettlementBatch> findByTenantIdAndMerchantId(UUID tenantId, UUID merchantId);

    /** Pessimistic write lock: payout attempts on one batch serialise here. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from SettlementBatch b where b.tenantId = :tenantId and b.id = :id")
    Optional<SettlementBatch> findByTenantIdAndIdForUpdate(
            @Param("tenantId") UUID tenantId, @Param("id") UUID id);

    Optional<SettlementBatch> findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(
            UUID tenantId, UUID merchantId, LocalDate periodStart, LocalDate periodEnd);
}
