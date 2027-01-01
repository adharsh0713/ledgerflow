package com.ledgerflow.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Durable DENIED audit rows for maker-checker rejections (LF-004).
 *
 * <p>The decide paths in {@link AdjustmentService} are
 * {@code @Transactional} and throw {@code ApiException} after
 * recording a denial — which rolls the caller's transaction back,
 * silently undoing an audit row written inside it. The console
 * promises "denied access attempts are recorded here", but only
 * SUCCESS rows ever persisted. This is the same bug class
 * {@link FailedAttemptRecorder} fixed for login/MFA.
 *
 * <p>This method therefore runs in its own transaction
 * ({@code REQUIRES_NEW}): the DENIED row commits even though the
 * caller throws afterwards. Callers wrap the call so an auditing
 * failure never breaks the denial itself.
 */
@Service
public class DeniedAttemptRecorder {

    private final AuditService auditService;

    public DeniedAttemptRecorder(AuditService auditService) {
        this.auditService = auditService;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordDenied(String action, String entityType, String entityId,
                             String reason, UUID tenantId) {
        auditService.logRich(action, entityType, entityId, reason,
            tenantId, "DENIED", reason, null);
    }
}
