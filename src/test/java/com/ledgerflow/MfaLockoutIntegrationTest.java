package com.ledgerflow;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.AuditLogRepository;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TotpService;
import com.ledgerflow.service.AuthService;
import com.ledgerflow.service.MfaService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live finding (review, 2026-12-07): MFA/login failure accounting
 * recorded inside a {@code @Transactional} service method that then
 * throws was rolled back — the DB failed-login count / lock and the
 * audit row were silently lost (zero LOGIN_FAILED / MFA failure rows
 * in 1,448 audit events live; a 6th disable attempt with the correct
 * code succeeded after 5 wrong ones). The fix is
 * {@link com.ledgerflow.service.FailedAttemptRecorder} (REQUIRES_NEW)
 * plus a {@code user.isLocked()} check on the MFA paths.
 *
 * <p>Unit tests cannot prove the fix: mocks have no transactions, so
 * a rollback is invisible to them. These tests run against REAL
 * PostgreSQL via Testcontainers, where the rollback is real. NOT
 * executed in the sandbox (no Docker there) — run on a Docker host
 * or in CI.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class MfaLockoutIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired MfaService mfaService;
    @Autowired AuthService authService;
    @Autowired TotpService totpService;
    @Autowired AppUserRepository userRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private HttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        return req;
    }

    private record Enrolled(AppUser user, String secret) {}

    private Enrolled enrolledUser() {
        AppUser u = new AppUser();
        u.setUsername("lockout-" + UUID.randomUUID().toString().substring(0, 8));
        u.setEmail(u.getUsername() + "@example.com");
        u.setPasswordHash(passwordEncoder.encode("password-123"));
        u.setStatus("ACTIVE");
        u = userRepository.save(u);
        var started = mfaService.enroll(u.getId());
        String code = totpService.generateCode(started.secret(), Instant.now());
        mfaService.verifyEnrolment(u.getId(), code, request());
        // Verify does not rotate the secret: the enrol-response secret
        // is the live one for later codes.
        return new Enrolled(
            userRepository.findById(u.getId()).orElseThrow(), started.secret());
    }

    @Test
    void mfaDisableFailuresSurviveRollbackAndLockTheAccount() {
        Enrolled enrolled = enrolledUser();
        AppUser u = enrolled.user();
        assertTrue(u.isMfaEnabled(), "precondition: MFA enabled");

        for (int i = 0; i < 5; i++) {
            ApiException ex = assertThrows(ApiException.class,
                () -> mfaService.disable(u.getId(), "password-123", "000000",
                    UUID.randomUUID(), request()));
            assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        }

        // The durable record survives the ApiException rollback: the
        // DB count, the lock, and the audit rows are all committed.
        AppUser reloaded = userRepository.findById(u.getId()).orElseThrow();
        assertEquals(5, reloaded.getFailedLoginCount(),
            "the 5 failures must persist, not roll back with the throw");
        assertTrue(reloaded.isLocked(), "the 5th failure must lock the account");
        long auditRows = auditLogRepository
            .findByTenantIdAndActionOrderByCreatedAtDesc(
                TenantContextHolder.DEFAULT_TENANT_ID, "MFA_DISABLE_FAILED",
                PageRequest.of(0, 10))
            .getTotalElements();
        assertTrue(auditRows >= 5,
            "expected at least 5 MFA_DISABLE_FAILED rows, got " + auditRows);

        // The 6th attempt, with the CORRECT code, is refused: the DB
        // lock holds even though the in-memory limiter key (user, IP)
        // would be fresh for a caller behind a varying-egress proxy.
        String correct = totpService.generateCode(enrolled.secret(), Instant.now());
        ApiException locked = assertThrows(ApiException.class,
            () -> mfaService.disable(u.getId(), "password-123", correct,
                UUID.randomUUID(), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, locked.getStatus());
        assertTrue(userRepository.findById(u.getId()).orElseThrow().isMfaEnabled(),
            "a locked-out disable must not disable MFA");
    }

    @Test
    void failedCookieLoginSurvivesRollback() {
        AppUser u = new AppUser();
        u.setUsername("lockout-login-" + UUID.randomUUID().toString().substring(0, 8));
        u.setEmail(u.getUsername() + "@example.com");
        u.setPasswordHash(passwordEncoder.encode("password-123"));
        u.setStatus("ACTIVE");
        AppUser saved = userRepository.save(u);
        String username = saved.getUsername();

        assertThrows(ApiException.class,
            () -> authService.login(username, "wrong-password", request()));

        AppUser reloaded = userRepository.findById(saved.getId()).orElseThrow();
        assertEquals(1, reloaded.getFailedLoginCount(),
            "a failed login must persist its count, not roll back");
        long auditRows = auditLogRepository
            .findByTenantIdAndActionOrderByCreatedAtDesc(
                TenantContextHolder.DEFAULT_TENANT_ID, "LOGIN_FAILED",
                PageRequest.of(0, 10))
            .getTotalElements();
        assertTrue(auditRows >= 1,
            "expected at least 1 LOGIN_FAILED row, got " + auditRows);
    }
}
