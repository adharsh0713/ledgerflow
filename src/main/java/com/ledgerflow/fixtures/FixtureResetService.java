package com.ledgerflow.fixtures;

import com.ledgerflow.security.TenantContextHolder;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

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
 *
 * <p>Journal rows are immutable once posted (V8 triggers), so a reset
 * that deletes a fixture tenant's journal must disable those two
 * triggers inside the per-tenant transaction: ALTER TABLE takes an
 * ACCESS EXCLUSIVE lock held to commit, and a failure rolls the DDL
 * and the deletes back together. Because that is a deliberate bypass
 * of a production guard, the dev-only check is a loopback allowlist
 * (localhost / 127.0.0.0/8 / ::1), not a hosted-URL denylist.
 */
@Service
public class FixtureResetService {

    /**
     * Tenant-owned tables, children first. Every table listed carries a
     * {@code tenant_id} column (V4 added it to all tenant-owned tables;
     * V6's payout_attempts/outbox_events were created with it).
     */
    /** Shared with SandboxCleanupWorker, which purges expired demo
     *  sandbox tenants in the same FK-safe order. */
    public static final List<String> TENANT_TABLES_IN_DELETE_ORDER = List.of(
        "reconciliation_matches",
        "reconciliation_exceptions",
        "statement_lines",
        "statement_imports",
        "settlement_items",
        "payout_attempts",
        "payment_attempts",
        "refund_approvals",
        "financial_adjustments",
        "payments",
        "settlement_batches",
        "journal_entry_lines",
        "journal_entries",
        "idempotency_records",
        "outbox_events",
        "merchant_user_access",
        "api_credentials",
        "ledger_accounts",
        "tenant_memberships",
        "tenant_invitations",
        "tenant_entitlements",
        "merchants");
    // user_sessions / password_reset_tokens are global identity tables
    // with no tenant_id column: sessions pointing at the fixture tenant
    // are nulled in deleteTenant, reset tokens are left alone.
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
        if (!isLoopbackJdbcUrl(datasourceUrl)) {
            throw new IllegalStateException(
                "Fixture reset refused: datasource URL is not loopback ("
                    + datasourceUrl + "). Reset deletes journal rows by "
                    + "disabling the immutability triggers inside its "
                    + "transaction, so it only ever runs against a local "
                    + "database, never a hosted one.");
        }
    }

    /** True only for jdbc:postgresql URLs whose every host is loopback. */
    static boolean isLoopbackJdbcUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String lower = url.trim().toLowerCase();
        if (!lower.startsWith("jdbc:postgresql:")) return false;
        String rest = lower.substring("jdbc:postgresql:".length());
        if (!rest.startsWith("//")) {
            // jdbc:postgresql:dbname — driver defaults to localhost.
            return !rest.isBlank();
        }
        String authority = rest.substring(2);
        int slash = authority.indexOf('/');
        if (slash >= 0) authority = authority.substring(0, slash);
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isBlank()) return false;
        for (String hostPort : authority.split(",")) {
            String host = hostPort.trim();
            if (host.startsWith("[")) {
                int close = host.indexOf(']');
                if (close < 0) return false;
                host = host.substring(1, close);
            } else {
                int colon = host.indexOf(':');
                if (colon >= 0) host = host.substring(0, colon);
            }
            boolean loopback = host.equals("localhost") || host.equals("::1")
                || host.startsWith("127.");
            if (!loopback) return false;
        }
        return true;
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
        // Pin the tenant BEFORE the transaction checks out its
        // connection, so the RLS GUC matches the rows being deleted.
        TenantContextHolder.set(tenantId);
        try {
            TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(jdbcTemplate.getDataSource()));
            tx.executeWithoutResult(status -> {
                // V8 immutability triggers forbid journal deletes; the
                // ACCESS EXCLUSIVE lock from ALTER TABLE is held to
                // commit, and rollback restores trigger state + rows.
                jdbcTemplate.execute(
                    "ALTER TABLE journal_entry_lines DISABLE TRIGGER trg_journal_entry_lines_immutable");
                jdbcTemplate.execute(
                    "ALTER TABLE journal_entries DISABLE TRIGGER trg_journal_entries_immutable");
                for (String table : TENANT_TABLES_IN_DELETE_ORDER) {
                    jdbcTemplate.update(
                        "DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
                }
                // Sessions belong to the global user; just detach them.
                jdbcTemplate.update(
                    "UPDATE user_sessions SET current_tenant_id = NULL"
                        + " WHERE current_tenant_id = ?", tenantId);
                jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", tenantId);
                jdbcTemplate.execute(
                    "ALTER TABLE journal_entries ENABLE TRIGGER trg_journal_entries_immutable");
                jdbcTemplate.execute(
                    "ALTER TABLE journal_entry_lines ENABLE TRIGGER trg_journal_entry_lines_immutable");
            });
        } finally {
            TenantContextHolder.clear();
        }
    }
}
