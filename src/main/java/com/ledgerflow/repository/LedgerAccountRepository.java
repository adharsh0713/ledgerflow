package com.ledgerflow.repository;

import com.ledgerflow.domain.LedgerAccount;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/** The chart of accounts is per tenant: the same code exists in every tenant. */
public interface LedgerAccountRepository extends JpaRepository<LedgerAccount, UUID> {
    Optional<LedgerAccount> findByTenantIdAndCode(UUID tenantId, String code);
}
