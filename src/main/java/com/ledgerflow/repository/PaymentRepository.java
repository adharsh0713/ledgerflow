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

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByMerchantIdAndMerchantReference(UUID merchantId, String merchantReference);

    /** Pessimistic write lock: concurrent capture/refund on one payment serialise here. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);

    List<Payment> findByMerchantReferenceAndStatusIn(String merchantReference, List<PaymentStatus> statuses);

    Page<Payment> findByMerchantId(UUID merchantId, Pageable pageable);

    Page<Payment> findByStatus(PaymentStatus status, Pageable pageable);

    /** Settlement eligibility: captured (or partly refunded), not yet settled,
     *  captured at or before the cutoff. Ordered deterministically. */
    @Query("select p from Payment p where p.merchant.id = :merchantId "
         + "and p.status in :statuses and p.settlementBatch is null "
         + "and p.capturedAt <= :cutoff order by p.capturedAt asc, p.id asc")
    List<Payment> findEligibleForSettlement(@Param("merchantId") UUID merchantId,
                                            @Param("statuses") List<PaymentStatus> statuses,
                                            @Param("cutoff") Instant cutoff);

    boolean existsByMerchantIdAndMerchantReference(UUID merchantId, String merchantReference);
}
