package com.ledgerflow.repository;

import com.ledgerflow.domain.ReconciliationException;
import com.ledgerflow.domain.ExceptionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface ReconciliationExceptionRepository
        extends JpaRepository<ReconciliationException, UUID>,
                JpaSpecificationExecutor<ReconciliationException> {
    Optional<ReconciliationException> findByTenantIdAndId(UUID tenantId, UUID id);
    Page<ReconciliationException> findByTenantId(UUID tenantId, Pageable pageable);
    Page<ReconciliationException> findByTenantIdAndStatus(UUID tenantId, ExceptionStatus status, Pageable pageable);
    long countByTenantIdAndStatus(UUID tenantId, ExceptionStatus status);

    /**
     * overview aggregates: OPEN exception count,
     * optionally narrowed to merchants via the exception's payment.
     * The LEFT JOIN matters: with merchantScoped=false this must
     * still count exceptions with no payment (e.g. UNMATCHED_EXTERNAL
     * statement rows) — an inner join through payment would silently
     * drop them from the tenant total. With merchantScoped=true only
     * exceptions whose payment belongs to an in-scope merchant count;
     * payment-less exceptions are not attributable to a merchant and
     * are excluded. The id set is never empty (one dummy id when
     * unscoped) so the IN list stays valid.
     */
    @Query("select count(e) from ReconciliationException e left join e.payment p "
         + "where e.tenantId = :tenantId "
         + "and e.status = com.ledgerflow.domain.ExceptionStatus.OPEN "
         + "and (:merchantScoped = false or p.merchant.id in :merchantIds)")
    long countOpenScoped(@Param("tenantId") UUID tenantId,
                         @Param("merchantScoped") boolean merchantScoped,
                         @Param("merchantIds") java.util.Collection<UUID> merchantIds);
    /** Phase 3: clean the row exceptions of a failed import so a retry restarts clean.
     *  (Unmatched-internal exceptions are only created in the completion step,
     *  so a mid-import failure never leaves any behind.) */
    void deleteByStatementLineStatementImportId(UUID importId);

    /**
     * LF-009: ids of the given payments that already carry an
     * UNMATCHED_INTERNAL exception (any status — resolving one must not
     * make the next import raise a duplicate). One bounded query per
     * completion scan.
     */
    @Query("select distinct e.payment.id from ReconciliationException e "
         + "where e.tenantId = :tenantId "
         + "and e.type = com.ledgerflow.domain.ExceptionType.UNMATCHED_INTERNAL "
         + "and e.payment.id in :paymentIds")
    java.util.List<UUID> findPaymentIdsWithUnmatchedInternal(
            @Param("tenantId") UUID tenantId,
            @Param("paymentIds") java.util.Collection<UUID> paymentIds);
}
