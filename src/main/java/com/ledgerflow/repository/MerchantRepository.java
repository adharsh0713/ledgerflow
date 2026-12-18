package com.ledgerflow.repository;

import com.ledgerflow.domain.Merchant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-safe merchant lookups (SAAS §9.6). No bare findById for tenant
 * resources: callers use the tenant-scoped methods so a merchant from
 * another tenant is indistinguishable from a missing one (404).
 */
public interface MerchantRepository extends JpaRepository<Merchant, UUID> {
    Optional<Merchant> findByTenantIdAndId(UUID tenantId, UUID id);
    Optional<Merchant> findByTenantIdAndMerchantCode(UUID tenantId, String merchantCode);
    boolean existsByTenantIdAndMerchantCode(UUID tenantId, String merchantCode);
    Page<Merchant> findByTenantId(UUID tenantId, Pageable pageable);
    long countByTenantId(UUID tenantId);
}
