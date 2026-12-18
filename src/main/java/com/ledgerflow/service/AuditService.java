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
        auditLogRepository.save(entry);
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
