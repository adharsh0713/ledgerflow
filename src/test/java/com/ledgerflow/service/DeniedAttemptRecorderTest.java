package com.ledgerflow.service;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * LF-004: denied maker-checker rows are written in a REQUIRES_NEW
 * transaction so they survive the caller's rollback (the
 * FailedAttemptRecorder pattern). Persistence itself is proven by
 * SandboxIntegrationTest against real PostgreSQL.
 */
class DeniedAttemptRecorderTest {

    @Test
    void recordsDeniedOutcomeForTheTenant() {
        AuditService audit = mock(AuditService.class);
        UUID tenantId = UUID.randomUUID();
        new DeniedAttemptRecorder(audit).recordDenied(
            "ADJUSTMENT_APPROVED", "FinancialAdjustment", "adj-1",
            "A user cannot approve their own adjustment", tenantId);
        verify(audit).logRich("ADJUSTMENT_APPROVED", "FinancialAdjustment", "adj-1",
            "A user cannot approve their own adjustment", tenantId,
            "DENIED", "A user cannot approve their own adjustment", null);
    }

    @Test
    void runsInRequiresNewTransaction() throws Exception {
        Transactional tx = DeniedAttemptRecorder.class
            .getMethod("recordDenied", String.class, String.class, String.class,
                String.class, UUID.class)
            .getAnnotation(Transactional.class);
        assertNotNull(tx, "recordDenied must be transactional");
        assertEquals(Propagation.REQUIRES_NEW, tx.propagation(),
            "DENIED row must commit independently of the rolling-back caller");
    }
}
