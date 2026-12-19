package com.ledgerflow.repository;

import com.ledgerflow.domain.Merchant;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-safe merchant lookups (SAAS §9.6). No bare findById for tenant
 * resources: callers use the tenant-scoped methods so a merchant from
 * another tenant is indistinguishable from a missing one (404).
 */
public interface MerchantRepository extends JpaRepository<Merchant, UUID> {
    Optional<Merchant> findByTenantIdAndId(UUID tenantId, UUID id);

    /**
     * Pessimistic write lock on the merchant aggregate row. Settlement
     * creation takes it after locking the eligible payment rows and
     * before inserting settlement rows (lock order: payment rows, then
     * merchant row, then settlement rows — docs/RETRY_POLICY.md).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Merchant m where m.tenantId = :tenantId and m.id = :id")
    Optional<Merchant> findByTenantIdAndIdForUpdate(
            @Param("tenantId") UUID tenantId, @Param("id") UUID id);
    Optional<Merchant> findByTenantIdAndMerchantCode(UUID tenantId, String merchantCode);
    boolean existsByTenantIdAndMerchantCode(UUID tenantId, String merchantCode);
    Page<Merchant> findByTenantId(UUID tenantId, Pageable pageable);
    long countByTenantId(UUID tenantId);
}
