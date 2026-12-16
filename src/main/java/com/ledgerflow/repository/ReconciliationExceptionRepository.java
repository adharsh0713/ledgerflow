package com.ledgerflow.repository;

import com.ledgerflow.domain.ReconciliationException;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.UUID;

public interface ReconciliationExceptionRepository
        extends JpaRepository<ReconciliationException, UUID>,
                JpaSpecificationExecutor<ReconciliationException> {
}
