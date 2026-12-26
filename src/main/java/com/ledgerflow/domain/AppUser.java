package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Global human login identity (SAAS §7.3). One login can belong to many
 * tenants; the role lives on the membership, never on the user.
 */
@Entity
@Table(name = "app_users")
@Getter @Setter @NoArgsConstructor
public class AppUser extends BaseEntity {

    @Column(nullable = false, unique = true, length = 128)
    private String username;

    @Column(nullable = false, unique = true, length = 200)
    private String email;

    /** BCrypt hash. The plaintext password is never stored or logged. */
    @Column(name = "password_hash", nullable = false, length = 128)
    private String passwordHash;

    @Column(name = "display_name", length = 200)
    private String displayName;

    /** ACTIVE / DISABLED. A disabled user cannot log in (SAAS §16.1). */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";

    @Column(name = "failed_login_count", nullable = false)
    private int failedLoginCount = 0;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    /** TOTP MFA. False until enrolment is completed by
     * verifying a current code; existing users backfill to false, so the
     * password-only login flow is unchanged unless a user opts in.
     * PLATFORM_ADMIN users must have this true before a full session is
     * issued (see AuthService login gate). */
    @Column(name = "mfa_enabled", nullable = false)
    private boolean mfaEnabled = false;

    /** AES-GCM ciphertext (Base64) of the TOTP secret. The plaintext
     * secret is shown once at enrolment and is never stored or logged. */
    @Column(name = "totp_secret_encrypted", columnDefinition = "TEXT")
    private String totpSecretEncrypted;

    @Column(name = "totp_enrolled_at")
    private Instant totpEnrolledAt;

    public boolean isLocked() {
        return lockedUntil != null && lockedUntil.isAfter(Instant.now());
    }
}
