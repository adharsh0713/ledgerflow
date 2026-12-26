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
 * Single-use MFA challenge token. Issued after a
 * successful password check when the user has MFA enabled (purpose
 * {@code LOGIN}) or is a PLATFORM_ADMIN with no MFA enrolled yet
 * (purpose {@code ENROLMENT}). Only the SHA-256 hash is stored; the raw
 * token is returned once to the caller and never stored or logged.
 * Short-lived (10 minutes) and single-use: a used or expired challenge
 * fails closed with the same generic 401 as a bad password.
 */
@Entity
@Table(name = "mfa_challenges")
@Getter @Setter @NoArgsConstructor
public class MfaChallenge extends BaseEntity {

    public static final String PURPOSE_LOGIN = "LOGIN";
    public static final String PURPOSE_ENROLMENT = "ENROLMENT";

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    /** SHA-256 hex of the challenge token. The raw token is never stored. */
    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    /** LOGIN or ENROLMENT (see class javadoc). */
    @Column(nullable = false, length = 32)
    private String purpose;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "used_at")
    private Instant usedAt;

    public boolean isUsable() {
        return usedAt == null && expiresAt.isAfter(Instant.now());
    }
}
