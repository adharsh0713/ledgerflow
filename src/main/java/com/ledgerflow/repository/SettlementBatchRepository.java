package com.ledgerflow.repository;

import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.domain.SettlementStatus;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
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

    /**
     * settlement list, newest first, keyset-paged on
     * (createdAt, id) like the payments timeline. Merchant scope is
     * passed as a flag + id set: {@code merchantScoped=false} means
     * every merchant in the tenant (the id set then holds one dummy
     * id so the IN list is never empty); {@code true} restricts to
     * exactly those merchants (one merchant filter, or a merchant
     * viewer's assigned set). Status is an optional filter.
     */
    @Query("select b from SettlementBatch b where b.tenantId = :tenantId "
         + "and (:merchantScoped = false or b.merchant.id in :merchantIds) "
         + "and (:status is null or b.status = :status) "
         + "order by b.createdAt desc, b.id desc")
    List<SettlementBatch> findListFirst(@Param("tenantId") UUID tenantId,
                                        @Param("merchantScoped") boolean merchantScoped,
                                        @Param("merchantIds") java.util.Collection<UUID> merchantIds,
                                        @Param("status") SettlementStatus status,
                                        Pageable pageable);

    /** Next keyset page: strictly after the cursor row in desc order. */
    @Query("select b from SettlementBatch b where b.tenantId = :tenantId "
         + "and (:merchantScoped = false or b.merchant.id in :merchantIds) "
         + "and (:status is null or b.status = :status) "
         + "and ((b.createdAt < :createdAt) or (b.createdAt = :createdAt and b.id < :id)) "
         + "order by b.createdAt desc, b.id desc")
    List<SettlementBatch> findListAfter(@Param("tenantId") UUID tenantId,
                                        @Param("merchantScoped") boolean merchantScoped,
                                        @Param("merchantIds") java.util.Collection<UUID> merchantIds,
                                        @Param("status") SettlementStatus status,
                                        @Param("createdAt") Instant createdAt,
                                        @Param("id") UUID id,
                                        Pageable pageable);

    /**
     * Overview aggregates: one row {batch count (all statuses),
     * sum of netPayablePaise over COMPLETED batches only}. Same
     * merchant-scope flag + id set convention as the list queries.
     */
    @Query("select count(b), coalesce(sum(case when b.status = "
         + "com.ledgerflow.domain.SettlementStatus.COMPLETED "
         + "then b.netPayablePaise else 0 end), 0) "
         + "from SettlementBatch b where b.tenantId = :tenantId "
         + "and (:merchantScoped = false or b.merchant.id in :merchantIds)")
    List<Object[]> aggregateCounts(@Param("tenantId") UUID tenantId,
                                   @Param("merchantScoped") boolean merchantScoped,
                                   @Param("merchantIds") java.util.Collection<UUID> merchantIds);
}
