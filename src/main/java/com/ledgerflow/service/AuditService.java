package com.ledgerflow.service;

import com.ledgerflow.domain.AuditLog;
import com.ledgerflow.repository.AuditLogRepository;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Append-only audit trail (SAAS §12). Rows carry tenant_id, actor user id
 * and type, outcome, reason code, request id and sanitised JSON metadata;
 * they can never be updated or deleted (a DB trigger enforces it, V4).
 * Never log password hashes, session ids, invitation tokens, API secrets
 * or raw auth headers — call sites pass only refs and summaries.
 */
@Service
public class AuditService {

    private final AuditLogRepository auditLogRepository;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public AuditService(AuditLogRepository auditLogRepository) {
        this.auditLogRepository = auditLogRepository;
    }

    /** Actor display name from the current security context, or "system". */
    public static String currentActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName()))
            ? auth.getName() : "system";
    }

    @Transactional
    public void log(String action, String entityType, String entityId, String details) {
        logRich(action, entityType, entityId, details,
            TenantContextHolder.get(), "SUCCESS", null, null);
    }

    @Transactional
    public void logRich(String action, String entityType, String entityId, String details,
                        UUID tenantId, String outcome, String reasonCode, String metadataJson) {
        AuditLog entry = new AuditLog();
        entry.setTenantId(tenantId == null ? TenantContextHolder.DEFAULT_TENANT_ID : tenantId);
        entry.setActor(currentActor());
        var principal = TenantContextResolver.currentPrincipal();
        entry.setActorUserId(principal == null ? null : principal.getUserId());
        entry.setActorType(principal == null ? "SYSTEM"
            : principal.isApiCredential() ? "API" : "USER");
        entry.setAction(action);
        entry.setEntityType(entityType);
        entry.setEntityId(entityId);
        entry.setDetails(details);
        entry.setOutcome(outcome == null ? "SUCCESS" : outcome);
        entry.setReasonCode(reasonCode);
        entry.setMetadata(metadataJson);
        pinTenantGuc(entry.getTenantId());
        auditLogRepository.save(entry);
    }

    /**
     * audit_logs is RLS-protected: the row's tenant must match the
     * connection GUC or WITH CHECK rejects the insert. Callers such as
     * platform tenant creation and invitation acceptance audit a tenant
     * other than the request context (or none), so pin the GUC to the
     * audit row's tenant, transaction-locally (set_config is_local=true)
     * so it cannot leak to the pool. No-op outside a JPA transaction
     * (unit tests construct this service directly).
     */
    private void pinTenantGuc(UUID tenantId) {
        if (entityManager == null || tenantId == null) return;
        try {
            entityManager.createNativeQuery("SELECT set_config('app.tenant_id', ?1, true)")
                .setParameter(1, tenantId.toString())
                .getSingleResult();
        } catch (RuntimeException ignored) {
            // No active transaction / non-Postgres test double: the
            // checkout-time GUC from TenantAwareDataSource still applies.
        }
    }

    /** Record a denied privileged operation (SAAS §16.6). Never throws. */
    public void logDenied(String action, String entityType, String entityId, String reason) {
        try {
            logRich(action, entityType, entityId, reason,
                TenantContextHolder.get(), "DENIED", reason, null);
        } catch (RuntimeException ignored) {
            // Auditing a denial must never break the denial itself.
        }
    }
}
