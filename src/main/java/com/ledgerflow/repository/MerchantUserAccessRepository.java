package com.ledgerflow.repository;

import com.ledgerflow.domain.MerchantUserAccess;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MerchantUserAccessRepository extends JpaRepository<MerchantUserAccess, UUID> {
    List<MerchantUserAccess> findByMembershipId(UUID membershipId);
    List<MerchantUserAccess> findByTenantIdAndMembershipId(UUID tenantId, UUID membershipId);
    Optional<MerchantUserAccess> findByMembershipIdAndMerchantId(UUID membershipId, UUID merchantId);
    void deleteByMembershipIdAndMerchantId(UUID membershipId, UUID merchantId);
    long countByMerchantId(UUID merchantId);
}
