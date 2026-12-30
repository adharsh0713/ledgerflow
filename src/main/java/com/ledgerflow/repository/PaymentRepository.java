package com.ledgerflow.repository;

import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-safe payment lookups (SAAS §9.6). Every query carries the tenant.
 */
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByTenantIdAndId(UUID tenantId, UUID id);

    long countByTenantId(UUID tenantId);

    Optional<Payment> findByTenantIdAndMerchantIdAndMerchantReference(
            UUID tenantId, UUID merchantId, String merchantReference);

    /** Pessimistic write lock: concurrent capture/refund on one payment serialise here. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.tenantId = :tenantId and p.id = :id")
    Optional<Payment> findByTenantIdAndIdForUpdate(
            @Param("tenantId") UUID tenantId, @Param("id") UUID id);

    List<Payment> findByTenantIdAndMerchantReferenceAndStatusIn(
            UUID tenantId, String merchantReference, List<PaymentStatus> statuses);

    Page<Payment> findByTenantIdAndMerchantId(UUID tenantId, UUID merchantId, Pageable pageable);

    Page<Payment> findByTenantIdAndMerchantIdAndStatus(
            UUID tenantId, UUID merchantId, PaymentStatus status, Pageable pageable);

    Page<Payment> findByTenantId(UUID tenantId, Pageable pageable);

    Page<Payment> findByTenantIdAndStatus(UUID tenantId, PaymentStatus status, Pageable pageable);

    Page<Payment> findByTenantIdAndMerchantIdIn(UUID tenantId, java.util.Collection<UUID> merchantIds,
                                                Pageable pageable);

    Page<Payment> findByTenantIdAndMerchantIdInAndStatus(UUID tenantId,
                                                         java.util.Collection<UUID> merchantIds,
                                                         PaymentStatus status, Pageable pageable);

    List<Payment> findByTenantIdAndStatusIn(UUID tenantId, List<PaymentStatus> statuses);

    /**
     * Phase 3: merchant/date-scoped unmatched-internal scan. The old code
     * loaded every captured payment in the tenant and filtered in Java;
     * this loads only payments captured inside the statement's date window
     * (value-date range +/- tolerance), which is the only set that can
     * belong to this statement. Served by
     * idx_payments_tenant_status_captured (V7). The upper bound is
     * exclusive so a payment captured exactly at the window end is not
     * double-counted by the next statement.
     */
    @Query("select p from Payment p where p.tenantId = :tenantId "
         + "and p.status in :statuses and p.capturedAt >= :from and p.capturedAt < :to")
    List<Payment> findUnmatchedCandidates(@Param("tenantId") UUID tenantId,
                                          @Param("statuses") List<PaymentStatus> statuses,
                                          @Param("from") Instant from,
                                          @Param("to") Instant to);

    /**
     * Phase 3: bounded candidate preload for one import batch. One query
     * per batch (<= 500 refs) instead of one query per statement row.
     */
    List<Payment> findByTenantIdAndMerchantReferenceInAndStatusIn(
            UUID tenantId, java.util.Collection<String> merchantReferences,
            List<PaymentStatus> statuses);

    /**
     * Phase 3: keyset (cursor) pagination for the high-volume payment
     * timeline. Ordered by (createdAt, id); the cursor is the last row
     * seen. Served by idx_payments_tenant_merchant_status_created (V7).
     */
    @Query("select p from Payment p where p.tenantId = :tenantId "
         + "and (:merchantId is null or p.merchant.id = :merchantId) "
         + "and (:status is null or p.status = :status) "
         + "and ((p.createdAt > :createdAt) or (p.createdAt = :createdAt and p.id > :id)) "
         + "order by p.createdAt asc, p.id asc")
    List<Payment> findTimelineAfter(@Param("tenantId") UUID tenantId,
                                    @Param("merchantId") UUID merchantId,
                                    @Param("status") PaymentStatus status,
                                    @Param("createdAt") Instant createdAt,
                                    @Param("id") UUID id,
                                    Pageable pageable);

    /** First page of the keyset timeline (no cursor yet). */
    @Query("select p from Payment p where p.tenantId = :tenantId "
         + "and (:merchantId is null or p.merchant.id = :merchantId) "
         + "and (:status is null or p.status = :status) "
         + "order by p.createdAt asc, p.id asc")
    List<Payment> findTimelineFirst(@Param("tenantId") UUID tenantId,
                                    @Param("merchantId") UUID merchantId,
                                    @Param("status") PaymentStatus status,
                                    Pageable pageable);

    /** Settlement eligibility: captured (or partly refunded), not yet settled,
     *  captured at or before the cutoff. Ordered deterministically. */
    @Query("select p from Payment p where p.tenantId = :tenantId and p.merchant.id = :merchantId "
         + "and p.status in :statuses and p.settlementBatch is null "
         + "and p.capturedAt <= :cutoff order by p.capturedAt asc, p.id asc")
    List<Payment> findEligibleForSettlement(@Param("tenantId") UUID tenantId,
                                            @Param("merchantId") UUID merchantId,
                                            @Param("statuses") List<PaymentStatus> statuses,
                                            @Param("cutoff") Instant cutoff);

    /**
     * Same eligibility, but the rows come back with a pessimistic write
     * lock in the same stable order (capturedAt asc, id asc). Settlement
     * creation uses this: two concurrent settlements with overlapping
     * periods serialise on the payment rows, and under READ COMMITTED
     * the loser re-reads each row after the winner commits, so a payment
     * the winner just settled no longer matches "settlementBatch is null"
     * and is excluded from the loser's allocation. Lock order (documented
     * in docs/RETRY_POLICY.md): payment rows, then the merchant row,
     * then settlement rows.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.tenantId = :tenantId and p.merchant.id = :merchantId "
         + "and p.status in :statuses and p.settlementBatch is null "
         + "and p.capturedAt <= :cutoff order by p.capturedAt asc, p.id asc")
    List<Payment> findEligibleForSettlementForUpdate(@Param("tenantId") UUID tenantId,
                                                     @Param("merchantId") UUID merchantId,
                                                     @Param("statuses") List<PaymentStatus> statuses,
                                                     @Param("cutoff") Instant cutoff);

    boolean existsByTenantIdAndMerchantIdAndMerchantReference(
            UUID tenantId, UUID merchantId, String merchantReference);

    /**
     * overview aggregates: every payment figure in
     * ONE aggregate query (no loaded rows, no N+1). One row:
     * {totalPayments, createdCount, authorizedCount, capturedCount,
     * partiallyRefundedCount, refundedCount, voidedCount,
     * readyToSettleCount, readyToSettleNetPayablePaise}. The counts
     * are CURRENT-state counts. Ready-to-settle is CAPTURED or
     * PARTIALLY_REFUNDED with settlement_batch_id null (the same
     * eligibility SettlementService uses, without a period cutoff);
     * its net payable sums Payment.netPayablePaise() per payment:
     * captured - fee - (refunded - feeRefund), where feeRefund is
     * Money.feeRefundFor(refunded) = (refunded*2 + 50) / 100 with
     * integer division — the native query spells that arithmetic out
     * because JPQL division is floating-point. Merchant scope is a
     * 0/1 flag + id set: flag 0 means every merchant in the tenant
     * (the id set then holds one dummy id so the IN list is never
     * empty); flag 1 restricts to exactly those merchants.
     */
    @Query(value = "select count(*), "
                 + "count(*) filter (where status = 'CREATED'), "
                 + "count(*) filter (where status = 'AUTHORIZED'), "
                 + "count(*) filter (where status = 'CAPTURED'), "
                 + "count(*) filter (where status = 'PARTIALLY_REFUNDED'), "
                 + "count(*) filter (where status = 'REFUNDED'), "
                 + "count(*) filter (where status = 'VOIDED'), "
                 + "count(*) filter (where status in ('CAPTURED', 'PARTIALLY_REFUNDED') "
                 + "                 and settlement_batch_id is null), "
                 + "coalesce(sum(captured_paise - fee_paise "
                 + "             - (refunded_paise - (refunded_paise * 2 + 50) / 100)) "
                 + "         filter (where status in ('CAPTURED', 'PARTIALLY_REFUNDED') "
                 + "                 and settlement_batch_id is null), 0) "
                 + "from payments where tenant_id = :tenantId "
                 + "and (:merchantScoped = 0 or merchant_id in (:merchantIds))",
           nativeQuery = true)
    List<Object[]> aggregateCounts(@Param("tenantId") UUID tenantId,
                                   @Param("merchantScoped") int merchantScoped,
                                   @Param("merchantIds") java.util.Collection<UUID> merchantIds);
}
