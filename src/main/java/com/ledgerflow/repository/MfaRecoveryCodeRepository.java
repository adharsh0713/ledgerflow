package com.ledgerflow.repository;

import com.ledgerflow.domain.MfaRecoveryCode;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface MfaRecoveryCodeRepository extends JpaRepository<MfaRecoveryCode, UUID> {
    List<MfaRecoveryCode> findByUserIdAndUsedFalse(UUID userId);
    long countByUserIdAndUsedFalse(UUID userId);
    void deleteByUserId(UUID userId);
}
