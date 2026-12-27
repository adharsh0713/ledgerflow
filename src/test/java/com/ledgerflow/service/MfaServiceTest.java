package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.MfaChallenge;
import com.ledgerflow.domain.MfaRecoveryCode;
import com.ledgerflow.dto.AuthDtos.LoginResponse;
import com.ledgerflow.dto.AuthDtos.MeResponse;
import com.ledgerflow.dto.AuthDtos.MfaEnrollResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MfaChallengeRepository;
import com.ledgerflow.repository.MfaRecoveryCodeRepository;
import com.ledgerflow.security.LoginRateLimiter;
import com.ledgerflow.security.TotpSecretEncryption;
import com.ledgerflow.security.TotpService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TOTP MFA: enrol/verify/disable, challenge login,
 * recovery codes (single-use), rate limiting, PLATFORM_ADMIN rules.
 * Repositories are in-memory maps; TOTP runs on a fixed clock so codes
 * are deterministic; BCrypt uses cost 4 here for test speed (the
 * production bean is the default cost 10 — the hash format is the same).
 */
class MfaServiceTest {

    private static final Instant FIXED = Instant.ofEpochSecond(1234567890);
    private static final String TEST_KEY =
        Base64.getEncoder().encodeToString(new byte[]{
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1});
    /** A different valid key: ciphertext under it cannot be decrypted with TEST_KEY. */
    private static final String OTHER_KEY =
        Base64.getEncoder().encodeToString(new byte[]{
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2});

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final TotpService totp = new TotpService(Clock.fixed(FIXED, ZoneOffset.UTC));
    private final TotpSecretEncryption encryption = new TotpSecretEncryption(TEST_KEY);
    private final LoginRateLimiter rateLimiter = new LoginRateLimiter();

    private Map<UUID, AppUser> users;
    private Map<String, MfaChallenge> challenges;
    private List<MfaRecoveryCode> codes;
    private MfaRecoveryCodeRepository codeRepo;
    private AuthService authService;
    private Set<UUID> admins;
    private MfaService service;

    @BeforeEach
    void setUp() {
        users = new HashMap<>();
        challenges = new HashMap<>();
        codes = new ArrayList<>();
        admins = new HashSet<>();

        AppUserRepository userRepo = mock(AppUserRepository.class);
        when(userRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(users.get(i.getArgument(0))));
        when(userRepo.save(any())).thenAnswer(i -> {
            AppUser u = i.getArgument(0);
            users.put(u.getId(), u);
            return u;
        });

        MfaChallengeRepository challengeRepo = mock(MfaChallengeRepository.class);
        when(challengeRepo.findByTokenHash(any()))
            .thenAnswer(i -> Optional.ofNullable(challenges.get(i.getArgument(0))));
        when(challengeRepo.save(any())).thenAnswer(i -> {
            MfaChallenge c = i.getArgument(0);
            if (c.getId() == null) c.setId(UUID.randomUUID());
            challenges.put(c.getTokenHash(), c);
            return c;
        });
        doAnswer(i -> {
            UUID id = i.getArgument(0);
            challenges.values().removeIf(c -> c.getUserId().equals(id));
            return null;
        }).when(challengeRepo).deleteByUserId(any());

        MfaRecoveryCodeRepository codeRepo = mock(MfaRecoveryCodeRepository.class);
        this.codeRepo = codeRepo;
        when(codeRepo.findByUserIdAndUsedFalse(any())).thenAnswer(i -> {
            UUID id = i.getArgument(0);
            return codes.stream().filter(c -> c.getUserId().equals(id) && !c.isUsed()).toList();
        });
        when(codeRepo.countByUserIdAndUsedFalse(any())).thenAnswer(i -> {
            UUID id = i.getArgument(0);
            return codes.stream().filter(c -> c.getUserId().equals(id) && !c.isUsed()).count();
        });
        when(codeRepo.save(any())).thenAnswer(i -> {
            MfaRecoveryCode c = i.getArgument(0);
            if (c.getId() == null) c.setId(UUID.randomUUID());
            codes.removeIf(x -> x.getId().equals(c.getId()));
            codes.add(c);
            return c;
        });
        doAnswer(i -> {
            UUID id = i.getArgument(0);
            codes.removeIf(c -> c.getUserId().equals(id));
            return null;
        }).when(codeRepo).deleteByUserId(any());

        authService = mock(AuthService.class);
        when(authService.requiresMfa(any()))
            .thenAnswer(i -> admins.contains(i.getArgument(0)));
        when(authService.userPlatformRoles(any())).thenAnswer(i ->
            admins.contains(i.getArgument(0)) ? List.of("PLATFORM_ADMIN") : List.of());
        when(authService.issueSession(any(), any())).thenAnswer(i -> {
            AppUser u = i.getArgument(0);
            MeResponse me = new MeResponse(u.getId(), u.getUsername(), u.getEmail(),
                u.getDisplayName(), List.of(), List.of(), List.of(), null);
            return new AuthService.LoginResult(
                new LoginResponse(me, "csrf-test", null), "raw-session", "raw-csrf", false);
        });

        // Real recorder (not a mock): the failure-accounting path is
        // the behaviour under test here — a mock would silently pass
        // while the DB lock never engages. The fake userRepo backs it
        // exactly like the old in-method recording did.
        FailedAttemptRecorder failureRecorder = new FailedAttemptRecorder(
            userRepo, rateLimiter, mock(AuditService.class));
        service = new MfaService(userRepo, challengeRepo, codeRepo, encoder,
            rateLimiter, mock(AuditService.class), totp, encryption, authService,
            failureRecorder);
    }

    // ------------------------------------------------------------ harness
    private AppUser user(String username, String password) {
        AppUser u = new AppUser();
        u.setId(UUID.randomUUID());
        u.setUsername(username);
        u.setEmail(username + "@ledgerflow.demo");
        u.setPasswordHash(encoder.encode(password));
        u.setStatus("ACTIVE");
        users.put(u.getId(), u);
        return u;
    }

    private HttpServletRequest request() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getHeader("User-Agent")).thenReturn("test");
        when(req.getHeader("X-Forwarded-For")).thenReturn(null);
        when(req.getRemoteAddr()).thenReturn("127.0.0.1");
        when(req.isSecure()).thenReturn(false);
        return req;
    }

    /** A challenge row in the store; returns the raw (unhashed) token. */
    private String challengeFor(AppUser u, String purpose, Instant expiresAt) {
        String raw = AuthService.randomToken();
        MfaChallenge c = new MfaChallenge();
        c.setId(UUID.randomUUID());
        c.setUserId(u.getId());
        c.setTokenHash(IdempotencyService.sha256Hex(raw));
        c.setPurpose(purpose);
        c.setExpiresAt(expiresAt);
        challenges.put(c.getTokenHash(), c);
        return raw;
    }

    private String loginChallenge(AppUser u) {
        return challengeFor(u, MfaChallenge.PURPOSE_LOGIN, Instant.now().plusSeconds(600));
    }

    /** Enrol a user end to end; returns the recovery codes. */
    private List<String> enrolUser(AppUser u) {
        MfaEnrollResponse started = service.enroll(u.getId());
        String code = totp.generateCode(started.secret(), FIXED);
        return service.verifyEnrolment(u.getId(), code, request()).recoveryCodes();
    }

    private String currentCode(String secret) {
        return totp.generateCode(secret, FIXED);
    }

    // ------------------------------------------------------------ enrolment
    @Test
    void enrolReturnsOtpauthUriAndStoresOnlyCiphertext() {
        AppUser u = user("operator", "secret");
        MfaEnrollResponse res = service.enroll(u.getId());
        assertTrue(res.otpauthUri().startsWith("otpauth://totp/LedgerFlow:operator?secret="));
        assertEquals(32, res.secret().length());
        assertFalse(u.isMfaEnabled(), "enrolment must not enable MFA before verification");
        assertNotNull(u.getTotpSecretEncrypted());
        assertNotEquals(res.secret(), u.getTotpSecretEncrypted(),
            "the plaintext secret must never be stored");
        assertEquals(res.secret(), encryption.decrypt(u.getTotpSecretEncrypted()));
    }

    @Test
    void enrolTwiceOverwritesPendingSecret() {
        AppUser u = user("operator", "secret");
        String first = service.enroll(u.getId()).secret();
        String second = service.enroll(u.getId()).secret();
        assertNotEquals(first, second, "re-enrolling must issue a fresh secret");
        assertEquals(second, encryption.decrypt(u.getTotpSecretEncrypted()));
    }

    @Test
    void enrolWhenAlreadyEnabledIsConflict() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        ApiException ex = assertThrows(ApiException.class, () -> service.enroll(u.getId()));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
    }

    @Test
    void verifyWithoutEnrolmentIsBadRequest() {
        AppUser u = user("operator", "secret");
        ApiException ex = assertThrows(ApiException.class,
            () -> service.verifyEnrolment(u.getId(), "123456", request()));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    void verifyWithWrongCodeIs401AndDoesNotEnable() {
        AppUser u = user("operator", "secret");
        service.enroll(u.getId());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.verifyEnrolment(u.getId(), "000000", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid verification code", ex.getMessage());
        assertFalse(u.isMfaEnabled());
    }

    @Test
    void verifyWithCorrectCodeEnablesAndIssuesTenRecoveryCodes() {
        AppUser u = user("operator", "secret");
        MfaEnrollResponse started = service.enroll(u.getId());
        List<String> recoveryCodes =
            service.verifyEnrolment(u.getId(), currentCode(started.secret()), request())
                .recoveryCodes();
        assertTrue(u.isMfaEnabled());
        assertNotNull(u.getTotpEnrolledAt());
        assertEquals(10, recoveryCodes.size());
        assertEquals(10, new HashSet<>(recoveryCodes).size(), "recovery codes must be unique");
        for (String code : recoveryCodes) {
            assertTrue(code.matches("[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}"), code);
        }
        List<MfaRecoveryCode> stored =
            codes.stream().filter(c -> c.getUserId().equals(u.getId())).toList();
        assertEquals(10, stored.size());
        for (MfaRecoveryCode row : stored) {
            assertFalse(row.isUsed());
            // Stored only as BCrypt hashes: no plaintext code appears in the row.
            assertTrue(recoveryCodes.stream().noneMatch(plain -> plain.equals(row.getCodeHash())));
            assertTrue(recoveryCodes.stream()
                .anyMatch(plain -> encoder.matches(plain, row.getCodeHash())));
        }
        assertEquals(10, service.status(u.getId()).recoveryCodesRemaining());
        assertTrue(service.status(u.getId()).mfaEnabled());
    }

    @Test
    void verifyAcceptsAdjacentStepCode() {
        AppUser u = user("operator", "secret");
        MfaEnrollResponse started = service.enroll(u.getId());
        String previousStep = totp.generateCode(started.secret(), FIXED.minusSeconds(30));
        assertEquals(10, service.verifyEnrolment(u.getId(), previousStep, request())
            .recoveryCodes().size());
    }

    /**
     * Review finding (Important 1): re-verifying an already-enabled
     * account must 409 like the enrol-start path, not silently delete
     * all 10 recovery codes and issue fresh ones. Red-green: on the
     * old code verify succeeds and rotates the codes, so the hash-set
     * assertion fails.
     */
    @Test
    void verifyWhenAlreadyEnabledIsConflictAndKeepsRecoveryCodes() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        Set<String> hashesBefore = codes.stream()
            .filter(c -> c.getUserId().equals(u.getId()))
            .map(MfaRecoveryCode::getCodeHash).collect(Collectors.toSet());
        assertEquals(10, hashesBefore.size());
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.verifyEnrolment(u.getId(), currentCode(secret), request()));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("MFA is already enabled; disable it first to re-enrol", ex.getMessage());
        assertTrue(u.isMfaEnabled());
        assertEquals(10, service.status(u.getId()).recoveryCodesRemaining());
        Set<String> hashesAfter = codes.stream()
            .filter(c -> c.getUserId().equals(u.getId()))
            .map(MfaRecoveryCode::getCodeHash).collect(Collectors.toSet());
        assertEquals(hashesBefore, hashesAfter,
            "re-verifying must not rotate the recovery codes");
    }

    /**
     * Same guard on the forced-enrolment (challenge) path: an
     * already-enabled admin re-verifying must 409 and issue no second
     * session. The unused challenge stays usable (the guard throws
     * before it is marked used).
     */
    @Test
    void verifyEnrolmentWithChallengeWhenAlreadyEnabledIsConflict() {
        AppUser u = user("platform", "secret");
        admins.add(u.getId());
        String raw = challengeFor(u, MfaChallenge.PURPOSE_ENROLMENT,
            Instant.now().plusSeconds(600));
        MfaEnrollResponse started = service.enrollWithChallenge(raw);
        MfaService.EnrolChallengeResult done = service.verifyEnrolmentWithChallenge(
            raw, currentCode(started.secret()), request());
        assertNotNull(done.login().rawSessionToken());
        assertTrue(u.isMfaEnabled());
        String raw2 = challengeFor(u, MfaChallenge.PURPOSE_ENROLMENT,
            Instant.now().plusSeconds(600));
        ApiException ex = assertThrows(ApiException.class,
            () -> service.verifyEnrolmentWithChallenge(
                raw2, currentCode(started.secret()), request()));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals(10, service.status(u.getId()).recoveryCodesRemaining());
        verify(authService, times(1)).issueSession(any(), any());
    }

    // ------------------------------------------------------- challenge login
    @Test
    void challengeWithCorrectCodeIssuesSession() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        HttpServletRequest req = request();
        AuthService.LoginResult result =
            service.completeChallenge(raw, currentCode(secret), req);
        assertNotNull(result.rawSessionToken(), "a correct code must issue a session");
        assertNotNull(result.response());
        assertEquals("operator", result.response().me().username());
        verify(authService).issueSession(u, req);
    }

    @Test
    void challengeWithWrongCodeFailsGeneric401AndIssuesNoSession() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, "000000", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage(),
            "challenge failures use the generic login wording (no enumeration)");
        verify(authService, never()).issueSession(any(), any());
    }

    @Test
    void challengeWithUnknownTokenFailsGeneric401() {
        user("operator", "secret");
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(AuthService.randomToken(), "123456", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
        verify(authService, never()).issueSession(any(), any());
    }

    @Test
    void challengeWithExpiredTokenFails() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = challengeFor(u, MfaChallenge.PURPOSE_LOGIN, Instant.now().minusSeconds(60));
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
        verify(authService, never()).issueSession(any(), any());
    }

    @Test
    void challengeIsSingleUse() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        service.completeChallenge(raw, currentCode(secret), request());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
    }

    @Test
    void enrolmentChallengeCannotBeUsedAsLoginChallenge() {
        AppUser u = user("platform", "secret");
        admins.add(u.getId());
        String raw = challengeFor(u, MfaChallenge.PURPOSE_ENROLMENT, Instant.now().plusSeconds(600));
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, "123456", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        verify(authService, never()).issueSession(any(), any());
    }

    @Test
    void challengeFailsWhenMfaWasClearedAfterIssue() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        // The user disables MFA from another session while the LOGIN
        // challenge is still outstanding: the challenge must fail.
        service.disable(u.getId(), "secret", currentCode(secret), UUID.randomUUID(), request());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
    }

    // --------------------------------------------------------------- recovery
    @Test
    void recoveryCodeWorksOnceThenIsConsumed() {
        AppUser u = user("operator", "secret");
        List<String> recoveryCodes = enrolUser(u);
        String code = recoveryCodes.get(0);

        String raw = loginChallenge(u);
        MfaService.RecoverResult first = service.recover(raw, code, request());
        assertNotNull(first.login().rawSessionToken());
        assertTrue(first.mfaReEnrolmentRequired());
        assertFalse(u.isMfaEnabled(), "recovery clears the TOTP enrolment");
        assertNull(u.getTotpSecretEncrypted());
        assertEquals(0, service.status(u.getId()).recoveryCodesRemaining());
        // The consumed code was marked used when it was saved, not just
        // deleted with the rest: if the used-flag write were dropped,
        // this assertion fails (red-green verified by mutation).
        org.mockito.ArgumentCaptor<MfaRecoveryCode> saved =
            org.mockito.ArgumentCaptor.forClass(MfaRecoveryCode.class);
        verify(codeRepo, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        assertTrue(saved.getAllValues().stream()
                .anyMatch(row -> row.isUsed() && row.getUsedAt() != null
                    && encoder.matches(code, row.getCodeHash())),
            "the consumed code row must have been saved as used");

        // The same code must never work twice, even with a fresh challenge:
        // re-enrol for real so a second LOGIN challenge can exist.
        List<String> fresh = enrolUser(u);
        assertFalse(fresh.contains(code), "re-enrolment must issue fresh codes");
        String raw2 = loginChallenge(u);
        ApiException ex = assertThrows(ApiException.class,
            () -> service.recover(raw2, code, request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
    }

    @Test
    void recoveryWithWrongCodeFailsGeneric401() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        ApiException ex = assertThrows(ApiException.class,
            () -> service.recover(raw, "AAAA-AAAA", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
        verify(authService, never()).issueSession(any(), any());
        assertTrue(u.isMfaEnabled(), "a failed recovery must not clear the enrolment");
    }

    @Test
    void recoveryCodeIsCaseInsensitive() {
        AppUser u = user("operator", "secret");
        List<String> recoveryCodes = enrolUser(u);
        String raw = loginChallenge(u);
        MfaService.RecoverResult result =
            service.recover(raw, recoveryCodes.get(0).toLowerCase(), request());
        assertNotNull(result.login().rawSessionToken());
    }

    // ------------------------------------------------------------ rate limit
    @Test
    void repeatedBadCodesLockOutTheMfaKey() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        for (int i = 0; i < LoginRateLimiter.MAX_ATTEMPTS; i++) {
            assertThrows(ApiException.class,
                () -> service.completeChallenge(raw, "000000", request()));
        }
        // Even the correct code is now refused: the key is locked out.
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertTrue(rateLimiter.isLockedOut("mfa:" + u.getId() + "|127.0.0.1"));
        assertTrue(u.isLocked(), "the DB account lock mirrors the login path");
        verify(authService, never()).issueSession(any(), any());
    }

    /**
     * Review finding (Minor 7): a server-side decrypt failure (the
     * ephemeral key lost on redeploy) must fail closed like a wrong
     * code but must NOT consume the user's failure budget. Red-green:
     * on the old code the catch sets ok=false and the shared failure
     * path records it, so the failed-login-count assertion fails.
     */
    @Test
    void challengeDecryptFailureDoesNotConsumeFailureBudget() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        // Re-encrypt the secret under a different key: simulates the
        // ephemeral key lost on redeploy.
        u.setTotpSecretEncrypted(new TotpSecretEncryption(OTHER_KEY).encrypt(secret));
        String raw = loginChallenge(u);
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage(),
            "a decrypt failure fails closed exactly like a wrong code");
        assertEquals(0, u.getFailedLoginCount(),
            "an infrastructure failure is not a guess and must not count toward lockout");
        assertEquals(0, rateLimiter.failureCount("mfa:" + u.getId() + "|127.0.0.1"));
        assertFalse(u.isLocked());
        verify(authService, never()).issueSession(any(), any());
    }

    // ---------------------------------------------------------------- disable
    @Test
    void disableRequiresPasswordAndCode() {
        AppUser u = user("operator", "secret");
        MfaEnrollResponse started = service.enroll(u.getId());
        String code = currentCode(started.secret());
        service.verifyEnrolment(u.getId(), code, request());
        UUID sessionId = UUID.randomUUID();

        ApiException wrongPass = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "wrong", code, sessionId, request()));
        assertEquals(HttpStatus.UNAUTHORIZED, wrongPass.getStatus());
        assertEquals("Invalid password", wrongPass.getMessage());
        assertTrue(u.isMfaEnabled());

        ApiException wrongCode = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "secret", "000000", sessionId, request()));
        assertEquals(HttpStatus.UNAUTHORIZED, wrongCode.getStatus());
        assertEquals("Invalid verification code", wrongCode.getMessage());
        assertTrue(u.isMfaEnabled());

        service.disable(u.getId(), "secret", code, sessionId, request());
        assertFalse(u.isMfaEnabled());
        assertNull(u.getTotpSecretEncrypted());
        assertEquals(0, service.status(u.getId()).recoveryCodesRemaining());
        verify(authService).revokeAllSessionsExcept(u.getId(), sessionId);
    }

    /**
     * Review finding (Important 2): disable is a TOTP-code path and
     * must be rate-limited like the other three. Red-green: on the
     * old code there is no limiter, so the correct code on the 6th
     * attempt succeeds and disables MFA — this test fails.
     */
    @Test
    void disableRepeatedWrongCodesLockOut() {
        AppUser u = user("operator", "secret");
        MfaEnrollResponse started = service.enroll(u.getId());
        String code = currentCode(started.secret());
        service.verifyEnrolment(u.getId(), code, request());
        UUID sessionId = UUID.randomUUID();

        for (int i = 0; i < LoginRateLimiter.MAX_ATTEMPTS; i++) {
            ApiException ex = assertThrows(ApiException.class,
                () -> service.disable(u.getId(), "secret", "000000", sessionId, request()));
            assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
            assertEquals("Invalid verification code", ex.getMessage());
        }
        // Even the correct code is now refused: the key is locked out.
        ApiException locked = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "secret", code, sessionId, request()));
        assertEquals(HttpStatus.UNAUTHORIZED, locked.getStatus());
        assertTrue(rateLimiter.isLockedOut("mfa:" + u.getId() + "|127.0.0.1"));
        assertTrue(u.isLocked(), "the DB account lock mirrors the login path");
        assertTrue(u.isMfaEnabled(), "a locked-out disable must not disable MFA");
    }

    /**
     * Finding: the DB lock is the durable
     * enforcement — the in-memory limiter is keyed by (user, IP) and
     * the IP varies behind proxies, so a fresh key defeats it on its
     * own. A DB-locked user must be refused even with the correct
     * code and a clean limiter key. Red-green: without the
     * isLocked() check the disable succeeds (no exception thrown).
     */
    @Test
    void disableWhenDbLockedIsUnauthorizedEvenWithCorrectCode() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        u.setLockedUntil(Instant.now().plusSeconds(900));

        ApiException ex = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "secret",
                currentCode(secret), UUID.randomUUID(), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid verification code", ex.getMessage());
        assertTrue(u.isMfaEnabled(), "a locked-out disable must not disable MFA");
        assertFalse(rateLimiter.isLockedOut("mfa:" + u.getId() + "|127.0.0.1"),
            "the refusal here comes from the DB lock, not the limiter");
    }

    @Test
    void challengeWhenDbLockedIsUnauthorizedEvenWithCorrectCode() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        u.setLockedUntil(Instant.now().plusSeconds(900));

        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, currentCode(secret), request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
        verify(authService, never()).issueSession(any(), any());
    }

    @Test
    void disableForbiddenForPlatformAdmin() {
        AppUser u = user("platform", "secret");
        admins.add(u.getId());
        enrolUser(u);
        String secret = encryption.decrypt(u.getTotpSecretEncrypted());
        ApiException ex = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "secret", currentCode(secret), UUID.randomUUID(), request()));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        assertTrue(u.isMfaEnabled(), "an admin must keep MFA enabled");
    }

    @Test
    void disableWhenNotEnabledIsConflict() {
        AppUser u = user("operator", "secret");
        ApiException ex = assertThrows(ApiException.class,
            () -> service.disable(u.getId(), "secret", "123456", UUID.randomUUID(), request()));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
    }

    // ------------------------------------------------------------ admin reset
    @Test
    void adminResetClearsMfaChallengesAndRevokesSessions() {
        AppUser u = user("operator", "secret");
        enrolUser(u);
        String raw = loginChallenge(u);
        service.adminReset(u.getId());
        assertFalse(u.isMfaEnabled());
        assertNull(u.getTotpSecretEncrypted());
        assertEquals(0, service.status(u.getId()).recoveryCodesRemaining());
        assertTrue(challenges.isEmpty(), "outstanding challenges must be voided");
        verify(authService).revokeAllSessions(u.getId());
        // The voided challenge no longer works either.
        ApiException ex = assertThrows(ApiException.class,
            () -> service.completeChallenge(raw, "123456", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void adminResetForUnknownUserIs404() {
        ApiException ex = assertThrows(ApiException.class,
            () -> service.adminReset(UUID.randomUUID()));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    // ------------------------------------------------- forced enrolment flow
    @Test
    void enrolmentChallengeFlowIssuesSessionAfterVerify() {
        AppUser u = user("platform", "secret");
        admins.add(u.getId());
        String raw = challengeFor(u, MfaChallenge.PURPOSE_ENROLMENT, Instant.now().plusSeconds(600));
        MfaEnrollResponse started = service.enrollWithChallenge(raw);
        MfaService.EnrolChallengeResult done = service.verifyEnrolmentWithChallenge(
            raw, currentCode(started.secret()), request());
        assertNotNull(done.login().rawSessionToken());
        assertEquals(10, done.recoveryCodes().size());
        assertTrue(u.isMfaEnabled());
        // The challenge is consumed: a replay fails.
        ApiException ex = assertThrows(ApiException.class,
            () -> service.verifyEnrolmentWithChallenge(raw, "123456", request()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void statusForUnknownUserIs401() {
        ApiException ex = assertThrows(ApiException.class,
            () -> service.status(UUID.randomUUID()));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }
}
