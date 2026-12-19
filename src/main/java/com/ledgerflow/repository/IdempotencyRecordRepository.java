package com.ledgerflow.repository;

import com.ledgerflow.domain.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {
    Optional<IdempotencyRecord> findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(
            UUID tenantId, String idempotencyKey, String merchantId, String operation);

    /** Only ever used to release an IN_PROGRESS claim (never a COMPLETED row). */
    void deleteByTenantIdAndIdempotencyKeyAndMerchantIdAndOperationAndStatus(
            UUID tenantId, String idempotencyKey, String merchantId, String operation, String status);
}
