package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.security.LoginRateLimiter;
import com.ledgerflow.security.TenantContextHolder;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Live finding (review, 2026-12-07): failure accounting recorded
 * inside a @Transactional service method that then throws is rolled
 * back — the DB count/lock and the audit row were silently lost
 * (zero LOGIN_FAILED / MFA failure rows in 1,448 audit events). This
 * recorder is the fix: it commits in its own transaction.
 */
class FailedAttemptRecorderTest {

    private static final String KEY = "mfa:user|127.0.0.1";

    private AppUser user(int failedCount) {
        AppUser u = new AppUser();
        u.setId(UUID.randomUUID());
        u.setUsername("operator");
        u.setFailedLoginCount(failedCount);
        return u;
    }

    private FailedAttemptRecorder recorder(AppUserRepository users,
                                           LoginRateLimiter limiter,
                                           AuditService audit) {
        return new FailedAttemptRecorder(users, limiter, audit);
    }

    @Test
    void recordIncrementsCountAndWritesAuditRowWithoutUserId() {
        AppUser u = user(2);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findById(u.getId())).thenReturn(Optional.of(u));
        when(users.save(any())).thenAnswer(i -> i.getArgument(0));
        LoginRateLimiter limiter = new LoginRateLimiter();
        AuditService audit = mock(AuditService.class);

        recorder(users, limiter, audit).record(u, KEY, "LOGIN_FAILED",
            "Failed login for operator", "INVALID_CREDENTIALS", "127.0.0.1");

        assertEquals(3, u.getFailedLoginCount());
        assertNull(u.getLockedUntil(), "below 5 failures the account is not locked");
        assertEquals(1, limiter.failureCount(KEY));
        verify(users).save(u);
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), isNull(),
            eq("Failed login for operator"),
            eq(TenantContextHolder.DEFAULT_TENANT_ID), eq("DENIED"),
            eq("INVALID_CREDENTIALS"), contains("127.0.0.1"));
    }

    @Test
    void recordLocksAccountAtFiveFailures() {
        AppUser u = user(4);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findById(u.getId())).thenReturn(Optional.of(u));
        when(users.save(any())).thenAnswer(i -> i.getArgument(0));

        recorder(users, new LoginRateLimiter(), mock(AuditService.class))
            .record(u, KEY, "MFA_DISABLE_FAILED",
                "Failed MFA attempt", "INVALID_MFA_CODE", "10.0.0.1");

        assertEquals(5, u.getFailedLoginCount());
        assertNotNull(u.getLockedUntil(), "the 5th failure must lock the account");
        assertTrue(u.isLocked(), "the lock must be active immediately");
        assertTrue(u.getLockedUntil().isAfter(Instant.now().plusSeconds(800)),
            "the lock window is 15 minutes, got: " + u.getLockedUntil());
    }

    @Test
    void recordWithUnknownUserStillLimitsAndAudits() {
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findById(any())).thenReturn(Optional.empty());
        LoginRateLimiter limiter = new LoginRateLimiter();
        AuditService audit = mock(AuditService.class);

        recorder(users, limiter, audit).record(null, "operator|127.0.0.1",
            "LOGIN_FAILED", "Failed login for operator", "INVALID_CREDENTIALS",
            "127.0.0.1");

        assertEquals(1, limiter.failureCount("operator|127.0.0.1"));
        verify(users, never()).save(any());
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), isNull(),
            any(), any(), eq("DENIED"), eq("INVALID_CREDENTIALS"), any());
    }

    /**
     * The property that makes the fix work: REQUIRES_NEW, so the
     * record commits even though the caller throws afterwards. A
     * plain REQUIRED method would join the caller's transaction and
     * roll back with it — the original bug.
     */
    @Test
    void recordRunsInItsOwnTransaction() throws Exception {
        Transactional tx = FailedAttemptRecorder.class
            .getMethod("record", AppUser.class, String.class, String.class,
                String.class, String.class, String.class)
            .getAnnotation(Transactional.class);
        assertNotNull(tx, "record must be transactional");
        assertEquals(Propagation.REQUIRES_NEW, tx.propagation(),
            "record must commit in its own transaction so it survives the caller's rollback");
        assertFalse(tx.readOnly(), "record writes, so it must not be read-only");
    }
}
