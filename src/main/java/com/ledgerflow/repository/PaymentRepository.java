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
}
