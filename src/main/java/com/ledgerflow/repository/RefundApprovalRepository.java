package com.ledgerflow.repository;

import com.ledgerflow.domain.RefundApproval;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RefundApprovalRepository extends JpaRepository<RefundApproval, UUID> {
    List<RefundApproval> findByTenantIdAndStatus(UUID tenantId, String status);
    List<RefundApproval> findByTenantId(UUID tenantId);
    Optional<RefundApproval> findByTenantIdAndId(UUID tenantId, UUID id);

    /** A still-pending approval for the same payment and amount: retrying
     *  the same above-threshold refund must reference this one, not
     *  create a second approval. */
    Optional<RefundApproval> findByTenantIdAndPaymentIdAndAmountPaiseAndStatus(
            UUID tenantId, UUID paymentId, long amountPaise, String status);
}
