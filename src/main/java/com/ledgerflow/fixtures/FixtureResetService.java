package com.ledgerflow.fixtures;

import com.ledgerflow.security.TenantContextHolder;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Development-only fixture reset (SYNTHETIC_DATA §6).
 *
 * <p>Deletes every tenant whose slug starts with {@code fx-} (or
 * {@code fx-&lt;namespace&gt;-} when a namespace is given) and all of its
 * tenant-owned rows. It is a CLI command only: there is no reset endpoint
 * and no production-profile path. It refuses to run unless the active
 * profile is {@code local} or {@code test}, and refuses any hosted
 * database URL (Neon/Antideploy) outright, so it cannot be invoked
 * against the deployed environment by accident.
 *
 * <p>Audit rows for the deleted tenants are NOT deleted: V4 made
 * {@code audit_logs} append-only (trigger {@code trg_audit_logs_immutable}),
 * so the reset leaves the audit trace behind by design.
 *
 * <p>Deletes run one tenant at a time with the tenant pinned in
 * {@link TenantContextHolder}: the RLS policies match
 * {@code tenant_id = app.tenant_id}, and the tenant-aware datasource sets
 * that setting from the holder on every pooled-connection checkout, so a
 * delete issued without the tenant pinned would silently match zero rows.
 */
@Service
public class FixtureResetService {

    /**
     * Tenant-owned tables, children first. Every table listed carries a
     * {@code tenant_id} column (V4 added it to all tenant-owned tables;
     * V6's payout_attempts/outbox_events were created with it).
     */
    static final List<String> TENANT_TABLES_IN_DELETE_ORDER = List.of(
        "reconciliation_matches",
        "reconciliation_exceptions",
        "statement_lines",
        "statement_imports",
        "settlement_items",
        "payout_attempts",
        "settlement_batches",
        "journal_entry_lines",
        "journal_entries",
        "payment_attempts",
        "idempotency_records",
        "outbox_events",
        "refund_approvals",
        "financial_adjustments",
        "payments",
        "merchant_user_access",
        "api_credentials",
        "ledger_accounts",
        "tenant_memberships",
        "tenant_invitations",
        "tenant_entitlements",
        "user_sessions",
        "password_reset_tokens",
        "merchants");
    // NOTE: audit_logs is deliberately NOT deleted: V4's
    // trg_audit_logs_immutable trigger forbids UPDATE/DELETE on audit rows
    // (append-only by design). Fixture audit rows survive a reset; they
    // reference tenants that no longer exist, which is the honest trace
    // that the fixture data once existed.

    private final JdbcTemplate jdbcTemplate;
    private final Environment environment;

    public FixtureResetService(JdbcTemplate jdbcTemplate, Environment environment) {
        this.jdbcTemplate = jdbcTemplate;
        this.environment = environment;
    }

    /**
     * The guard: throws unless the active profile is local or test and the
     * datasource URL is not a hosted database. Static so it is unit-testable
     * without a database.
     */
    public static void requireDevOnly(Environment environment, String datasourceUrl) {
        String[] profiles = environment.getActiveProfiles();
        boolean dev = false;
        for (String profile : profiles) {
            if ("local".equals(profile) || "test".equals(profile)) {
                dev = true;
            }
            if ("prod".equals(profile) || "production".equals(profile) || "live".equals(profile)) {
                throw new IllegalStateException(
                    "Fixture reset refused: active profile '" + profile + "' is not local/test");
            }
        }
        if (!dev) {
            throw new IllegalStateException(
                "Fixture reset refused: no local or test profile is active "
                    + "(run with -Dspring.profiles.active=local). This command never runs "
                    + "against a deployed database.");
        }
        if (datasourceUrl != null) {
            String lower = datasourceUrl.toLowerCase();
            if (lower.contains("neon.tech") || lower.contains("antideploy")
                    || lower.contains("amazonaws.com")) {
                throw new IllegalStateException(
                    "Fixture reset refused: datasource URL looks hosted (" + datasourceUrl + ")");
            }
        }
    }

    /** Deletes all fixture tenants (slug {@code fx-%}), or one namespace only. */
    public List<String> reset(String namespace) {
        String datasourceUrl = environment.getProperty("spring.datasource.url");
        requireDevOnly(environment, datasourceUrl);
        String pattern = namespace == null || namespace.isBlank()
            ? "fx-%" : "fx-" + namespace.replace("%", "") + "-%";
        List<String> slugs = jdbcTemplate.queryForList(
            "SELECT slug FROM tenants WHERE slug LIKE ? ORDER BY slug", String.class, pattern);
        for (String slug : slugs) {
            UUID tenantId = jdbcTemplate.queryForObject(
                "SELECT id FROM tenants WHERE slug = ?", UUID.class, slug);
            deleteTenant(tenantId);
        }
        return slugs;
    }

    private void deleteTenant(UUID tenantId) {
        TenantContextHolder.set(tenantId);
        try {
            for (String table : TENANT_TABLES_IN_DELETE_ORDER) {
                jdbcTemplate.update("DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
            }
            jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", tenantId);
        } finally {
            TenantContextHolder.clear();
        }
    }
}
