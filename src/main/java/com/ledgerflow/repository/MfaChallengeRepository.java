package com.ledgerflow.repository;

import com.ledgerflow.domain.MfaChallenge;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface MfaChallengeRepository extends JpaRepository<MfaChallenge, UUID> {
    Optional<MfaChallenge> findByTokenHash(String tokenHash);
    void deleteByUserId(UUID userId);
}
