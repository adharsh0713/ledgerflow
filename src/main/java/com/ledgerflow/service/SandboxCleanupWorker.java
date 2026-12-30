package com.ledgerflow.service;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.fixtures.FixtureResetService;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Purges expired demo sandbox tenants (V10). Runs hourly; each expired
 * sandbox is deleted with all of its tenant-owned rows, in the same
 * FK-safe order {@link FixtureResetService} uses for fixture tenants,
 * plus the sandbox-only login identity (user, sessions, reset/MFA
 * tokens) when that user belongs to no other tenant.
 *
 * <p>Journal rows: V8's immutability trigger forbids journal DELETE,
 * with the one V10 exception for rows of an expired sandbox tenant —
 * that exception is what makes this purge possible for the runtime
 * role, which is not the table owner and so cannot disable triggers
 * the way the dev-only fixture reset does. {@link #purgeTenant}
 * refuses a tenant that is not an expired sandbox, so this code path
 * can never delete a real tenant or a live sandbox.
 *
 * <p>Audit rows are NOT deleted: {@code audit_logs} is append-only
 * (V4 trigger, unchanged by V10), so the sandbox's audit trace
 * survives the purge, referencing a tenant that no longer exists —
 * the same choice FixtureResetService makes.
 *
 * <p>Tenancy: tenant-owned tables are RLS-protected, so the tenant is
 * pinned in {@link TenantContextHolder} before the transaction checks
 * out its connection, exactly like the fixture reset. The
 * {@code tenants} table has no RLS, so the expiry scan needs no
 * context. One sandbox failing to purge is logged and the sweep
 * continues with the next; the failed sandbox stays expired (its
 * session already stops authenticating) and is retried next hour.
 */
@Component
public class SandboxCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(SandboxCleanupWorker.class);

    private final TenantRepository tenantRepository;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final boolean cleanupEnabled;

    public SandboxCleanupWorker(TenantRepository tenantRepository,
                                JdbcTemplate jdbcTemplate, Clock clock,
                                @Value("${ledgerflow.sandbox.cleanup-enabled:true}")
                                boolean cleanupEnabled) {
        this.tenantRepository = tenantRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        this.cleanupEnabled = cleanupEnabled;
    }

    @Scheduled(fixedDelayString = "${ledgerflow.sandbox.cleanup-interval-ms:3600000}",
        initialDelayString = "${ledgerflow.sandbox.cleanup-initial-delay-ms:60000}")
    public void scheduledPurge() {
        // The bean always exists (SandboxService uses purgeTenant to
        // clean up a failed creation); only the schedule is switchable,
        // and the test profile switches it off so a Spring-context test
        // never purges mid-test.
        if (!cleanupEnabled) return;
        purgeExpired();
    }

    /** Purges every expired sandbox; returns how many were deleted. */
    public int purgeExpired() {
        List<Tenant> expired = tenantRepository
            .findBySandboxTrueAndExpiresAtLessThanEqual(Instant.now(clock));
        int purged = 0;
        for (Tenant tenant : expired) {
            try {
                purgeTenant(tenant.getId());
                purged++;
                log.info("SANDBOX_PURGED tenant_id={} slug={}", tenant.getId(), tenant.getSlug());
            } catch (RuntimeException e) {
                log.error("SANDBOX_PURGE_FAILED tenant_id={} slug={} error={}",
                    tenant.getId(), tenant.getSlug(), e.toString(), e);
            }
        }
        return purged;
    }

    /**
     * Deletes one expired sandbox tenant and everything it owns.
     * Refuses (IllegalStateException) when the tenant is missing, is
     * not a sandbox, or has not expired yet — the journal trigger
     * would reject the deletes anyway, but failing before any delete
     * keeps the refusal explicit and testable.
     */
    public void purgeTenant(UUID tenantId) {
        Tenant tenant = tenantRepository.findById(tenantId)
            .orElseThrow(() -> new IllegalStateException("Tenant not found: " + tenantId));
        if (!tenant.isExpiredSandbox(Instant.now(clock))) {
            throw new IllegalStateException(
                "Refusing to purge tenant " + tenantId + ": not an expired sandbox");
        }
        UUID previous = TenantContextHolder.getRaw();
        TenantContextHolder.set(tenantId);
        try {
            TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(jdbcTemplate.getDataSource()));
            tx.executeWithoutResult(status -> {
                List<UUID> userIds = jdbcTemplate.queryForList(
                    "SELECT user_id FROM tenant_memberships WHERE tenant_id = ?",
                    UUID.class, tenantId);
                for (String table : FixtureResetService.TENANT_TABLES_IN_DELETE_ORDER) {
                    jdbcTemplate.update(
                        "DELETE FROM " + table + " WHERE tenant_id = ?", tenantId);
                }
                for (UUID userId : userIds) {
                    Integer remaining = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM tenant_memberships WHERE user_id = ?",
                        Integer.class, userId);
                    if (remaining != null && remaining == 0) {
                        // Sandbox-only identity: delete it with the tenant.
                        jdbcTemplate.update(
                            "DELETE FROM user_sessions WHERE user_id = ?", userId);
                        jdbcTemplate.update(
                            "DELETE FROM password_reset_tokens WHERE user_id = ?", userId);
                        jdbcTemplate.update(
                            "DELETE FROM mfa_challenges WHERE user_id = ?", userId);
                        jdbcTemplate.update(
                            "DELETE FROM mfa_recovery_codes WHERE user_id = ?", userId);
                        jdbcTemplate.update(
                            "DELETE FROM platform_user_roles WHERE user_id = ?", userId);
                        jdbcTemplate.update(
                            "DELETE FROM app_users WHERE id = ?", userId);
                    } else {
                        // User also belongs elsewhere: keep the identity,
                        // just detach sessions from the deleted tenant.
                        jdbcTemplate.update(
                            "UPDATE user_sessions SET current_tenant_id = NULL"
                                + " WHERE current_tenant_id = ?", tenantId);
                    }
                }
                jdbcTemplate.update("DELETE FROM tenants WHERE id = ?", tenantId);
            });
        } finally {
            if (previous == null) TenantContextHolder.clear();
            else TenantContextHolder.set(previous);
        }
    }
}
