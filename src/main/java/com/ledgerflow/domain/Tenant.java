package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * A customer organisation (processor) workspace. A tenant owns merchants,
 * users (via memberships), payments, ledger, settlements and reconciliation
 * data. One deployment serves many tenants (SAAS §1-2).
 */
@Entity
@Table(name = "tenants")
@Getter @Setter @NoArgsConstructor
public class Tenant extends BaseEntity {

    public static final String DEFAULT_TENANT_SLUG = "default";

    @Column(nullable = false, unique = true, length = 64)
    private String slug;

    /** Display name of the organisation. */
    @Column(nullable = false, length = 200)
    private String name;

    /** TRIAL / ACTIVE / PAST_DUE / SUSPENDED / CLOSED (SAAS §7.4). */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";

    @Column(nullable = false, length = 64)
    private String timezone = "Asia/Kolkata";

    @Column(name = "contact_email", length = 200)
    private String contactEmail;

    /**
     * Refund amount (paise) above which a second approver is required
     * (maker-checker, SAAS §5.5). Seeded default 500000 (Rs 5,000).
     */
    @Column(name = "refund_approval_threshold_paise", nullable = false)
    private long refundApprovalThresholdPaise = 500_000L;

    /**
     * Per-visitor demo sandbox tenant (V10). Immutable after insert
     * (DB trigger): a real tenant can never become a sandbox and a
     * sandbox can never become a real tenant.
     */
    @Column(name = "is_sandbox", nullable = false)
    private boolean sandbox = false;

    /** Sandbox expiry (creation + 24 h); null for real tenants. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    /** True when this is a sandbox whose TTL has passed at {@code now}. */
    public boolean isExpiredSandbox(Instant now) {
        return sandbox && expiresAt != null && !expiresAt.isAfter(now);
    }

    public boolean writesAllowed() {
        if (isExpiredSandbox(Instant.now())) return false;
        return "TRIAL".equals(status) || "ACTIVE".equals(status) || "PAST_DUE".equals(status);
    }
}
