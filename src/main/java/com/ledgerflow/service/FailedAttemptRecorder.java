package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.security.LoginRateLimiter;
import com.ledgerflow.security.TenantContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Durable failure accounting for login and MFA attempts.
 *
 * <p>Live finding (review, 2026-12-07): the callers are
 * {@code @Transactional} service methods that record a failure and
 * then throw {@code ApiException} — which rolls the caller's
 * transaction back, silently undoing both the DB failed-login count
 * / lock and the audit row. Only the in-memory limiter survived (it
 * is not transactional). Evidence: zero {@code LOGIN_FAILED} rows
 * from the cookie-login path and zero MFA failure rows in all 1,448
 * audit events, and a 6th disable attempt with the correct code
 * succeeding after 5 wrong ones. The in-memory limiter alone is not
 * enough: it is keyed by (user, IP) and the client IP varies behind
 * proxies, so a fresh key defeats it. The DB lock is the durable
 * enforcement — it only engages if this method commits.
 *
 * <p>This method therefore runs in its own transaction
 * ({@code REQUIRES_NEW}): it commits even though the caller throws
 * afterwards. The user is re-fetched inside this transaction — the
 * caller's copy belongs to the outer (rolling-back) transaction.
 * The audit row never carries the user id (same rule as
 * {@code LOGIN_FAILED}); the client IP goes in metadata so brute
 * force is detectable. A null user (unknown identifier at login)
 * still records the limiter failure and the audit row.
 */
@Service
public class FailedAttemptRecorder {

    private final AppUserRepository userRepository;
    private final LoginRateLimiter rateLimiter;
    private final AuditService auditService;

    public FailedAttemptRecorder(AppUserRepository userRepository,
                                 LoginRateLimiter rateLimiter,
                                 AuditService auditService) {
        this.userRepository = userRepository;
        this.rateLimiter = rateLimiter;
        this.auditService = auditService;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(AppUser user, String rateKey, String auditAction,
                       String auditDetails, String reasonCode, String ip) {
        rateLimiter.recordFailure(rateKey);
        if (user != null) {
            AppUser managed = userRepository.findById(user.getId()).orElse(null);
            if (managed != null) {
                managed.setFailedLoginCount(managed.getFailedLoginCount() + 1);
                if (managed.getFailedLoginCount() >= LoginRateLimiter.MAX_ATTEMPTS) {
                    managed.setLockedUntil(Instant.now().plus(LoginRateLimiter.WINDOW));
                }
                userRepository.save(managed);
            }
        }
        auditService.logRich(auditAction, "AppUser", null, auditDetails,
            TenantContextHolder.DEFAULT_TENANT_ID, "DENIED", reasonCode,
            "{\"ip\":\"" + escape(ip) + "\"}");
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "").replace("\"", "");
    }
}
