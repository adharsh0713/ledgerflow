package com.ledgerflow.repository;

import com.ledgerflow.domain.ReconciliationMatch;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface ReconciliationMatchRepository extends JpaRepository<ReconciliationMatch, UUID> {
    /** Phase 3: clean the matches of a failed import so a retry restarts clean. */
    void deleteByStatementLineStatementImportId(UUID importId);

    /**
     * LF-009: ids of the given payments that an earlier import already
     * matched. One bounded query per batch/scan, never per row. A
     * payment matched once must never be matched again by a later
     * statement file, and must not raise UNMATCHED_INTERNAL either.
     */
    @Query("select distinct m.payment.id from ReconciliationMatch m "
         + "where m.tenantId = :tenantId and m.payment.id in :paymentIds")
    List<UUID> findMatchedPaymentIds(@Param("tenantId") UUID tenantId,
                                     @Param("paymentIds") Collection<UUID> paymentIds);
}
