package com.ledgerflow.repository;

import com.ledgerflow.domain.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {
    Optional<IdempotencyRecord> findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(
            UUID tenantId, String idempotencyKey, String merchantId, String operation);
}
