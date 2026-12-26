package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * Single-use MFA recovery code. Issued (10) when
 * enrolment completes, shown once, and stored ONLY as a BCrypt hash.
 * A used code is never accepted twice: using one consumes it, issues
 * the session, and clears the user's TOTP enrolment, so the user must
 * re-enrol afterwards.
 */
@Entity
@Table(name = "mfa_recovery_codes")
@Getter @Setter @NoArgsConstructor
public class MfaRecoveryCode extends BaseEntity {

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    /** BCrypt hash of the recovery code. The plaintext code is never stored. */
    @Column(name = "code_hash", nullable = false, length = 128)
    private String codeHash;

    @Column(nullable = false)
    private boolean used = false;

    @Column(name = "used_at")
    private Instant usedAt;
}
