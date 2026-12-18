package com.ledgerflow.repository;

import com.ledgerflow.domain.ApiCredential;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ApiCredentialRepository extends JpaRepository<ApiCredential, UUID> {
    Optional<ApiCredential> findByPublicId(String publicId);
    List<ApiCredential> findByTenantId(UUID tenantId);
    List<ApiCredential> findByTenantIdAndMerchantId(UUID tenantId, UUID merchantId);
}
