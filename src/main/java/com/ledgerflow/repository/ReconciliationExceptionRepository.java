package com.ledgerflow.repository;

import com.ledgerflow.domain.ReconciliationException;
import com.ledgerflow.domain.ExceptionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.Optional;
import java.util.UUID;

public interface ReconciliationExceptionRepository
        extends JpaRepository<ReconciliationException, UUID>,
                JpaSpecificationExecutor<ReconciliationException> {
    Optional<ReconciliationException> findByTenantIdAndId(UUID tenantId, UUID id);
    Page<ReconciliationException> findByTenantId(UUID tenantId, Pageable pageable);
    Page<ReconciliationException> findByTenantIdAndStatus(UUID tenantId, ExceptionStatus status, Pageable pageable);
    long countByTenantIdAndStatus(UUID tenantId, ExceptionStatus status);
    /** Phase 3: clean the row exceptions of a failed import so a retry restarts clean.
     *  (Unmatched-internal exceptions are only created in the completion step,
     *  so a mid-import failure never leaves any behind.) */
    void deleteByStatementLineStatementImportId(UUID importId);
}
