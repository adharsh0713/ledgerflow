package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.MfaChallenge;
import com.ledgerflow.domain.MfaRecoveryCode;
import com.ledgerflow.dto.AuthDtos.MfaEnrollResponse;
import com.ledgerflow.dto.AuthDtos.MfaRecoveryCodesResponse;
import com.ledgerflow.dto.AuthDtos.MfaStatusResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MfaChallengeRepository;
import com.ledgerflow.repository.MfaRecoveryCodeRepository;
import com.ledgerflow.security.LoginRateLimiter;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TotpSecretEncryption;
import com.ledgerflow.security.TotpService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * TOTP multi-factor authentication.
 *
 * <ul>
 *   <li>Opt-in per user; REQUIRED for PLATFORM_ADMIN (enforced at login
 *       in {@link AuthService}: an admin with no MFA enrolled gets an
 *       ENROLMENT challenge and no session).</li>
 *   <li>Enrolment is two steps: {@link #enroll} issues a secret (shown
 *       once, stored only as an AES-GCM ciphertext) and
 *       {@link #verifyEnrolment} completes it after a correct current
 *       code, issuing the single-use recovery codes.</li>
 *   <li>Login with MFA enabled issues no session until
 *       {@link #completeChallenge} verifies the code against the stored
 *       secret, or {@link #recover} consumes a recovery code. A
 *       recovery login clears the TOTP enrolment, so the user must
 *       re-enrol afterwards.</li>
 *   <li>Failed TOTP / recovery attempts count toward the login rate
 *       limiter ({@link LoginRateLimiter}, key {@code mfa:<user>|<ip>})
 *       and the DB account lock, exactly like failed passwords; a
 *       wrong or expired challenge token fails with the same generic
 *       401 as a bad password, never revealing whether the account
 *       exists or what went wrong.</li>
 *   <li>Disabling MFA requires the password plus a current code, and
 *       is forbidden for PLATFORM_ADMIN. A platform admin can reset
 *       another user's MFA ({@link #adminReset}) — the break-glass for
 *       a lost authenticator with no recovery codes left.</li>
 *   <li>Scope: MFA gates the cookie-session login only. HTTP Basic and
 *       API-credential auth are unchanged in v1 (they have no TOTP
 *       channel); see docs/THREAT_MODEL.md T15.</li>
 * </ul>
 */
@Service
public class MfaService {

    /** Challenge tokens live 10 minutes and are single-use. */
    public static final Duration CHALLENGE_TTL = Duration.ofMinutes(10);
    /** Recovery codes issued at enrolment (shown once). */
    public static final int RECOVERY_CODE_COUNT = 10;

    /** Recovery-code alphabet: no 0/O/1/I, so codes cannot be misread. */
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    /** Generic 401 wording, identical to a bad password (no enumeration). */
    static final String GENERIC_401 = "Invalid email or password";

    private final AppUserRepository userRepository;
    private final MfaChallengeRepository challengeRepository;
    private final MfaRecoveryCodeRepository recoveryCodeRepository;
    private final PasswordEncoder passwordEncoder;
    private final LoginRateLimiter rateLimiter;
    private final AuditService auditService;
    private final TotpService totpService;
    private final TotpSecretEncryption secretEncryption;
    private final AuthService authService;
    private final FailedAttemptRecorder failureRecorder;

    public MfaService(AppUserRepository userRepository,
                      MfaChallengeRepository challengeRepository,
                      MfaRecoveryCodeRepository recoveryCodeRepository,
                      PasswordEncoder passwordEncoder,
                      LoginRateLimiter rateLimiter,
                      AuditService auditService,
                      TotpService totpService,
                      TotpSecretEncryption secretEncryption,
                      AuthService authService,
                      FailedAttemptRecorder failureRecorder) {
        this.userRepository = userRepository;
        this.challengeRepository = challengeRepository;
        this.recoveryCodeRepository = recoveryCodeRepository;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
        this.auditService = auditService;
        this.totpService = totpService;
        this.secretEncryption = secretEncryption;
        this.authService = authService;
        this.failureRecorder = failureRecorder;
    }

    // ---------------------------------------------------------------- status
    public MfaStatusResponse status(UUID userId) {
        AppUser user = requireUser(userId);
        return new MfaStatusResponse(user.isMfaEnabled(),
            authService.requiresMfa(userId),
            (int) recoveryCodeRepository.countByUserIdAndUsedFalse(userId));
    }

    // -------------------------------------------------------------- enrolment
    /** Authenticated enrolment start: issues a fresh secret (shown once). */
    @Transactional
    public MfaEnrollResponse enroll(UUID userId) {
        return startEnrolment(requireUser(userId));
    }

    /** Forced-enrolment start for a PLATFORM_ADMIN holding an ENROLMENT challenge. */
    @Transactional
    public MfaEnrollResponse enrollWithChallenge(String rawToken) {
        MfaChallenge challenge = resolveChallenge(rawToken, MfaChallenge.PURPOSE_ENROLMENT);
        return startEnrolment(requireUser(challenge.getUserId()));
    }

    private MfaEnrollResponse startEnrolment(AppUser user) {
        if (user.isMfaEnabled()) {
            throw ApiException.conflict("MFA is already enabled; disable it first to re-enrol");
        }
        String secret = totpService.generateSecret();
        user.setTotpSecretEncrypted(secretEncryption.encrypt(secret));
        user.setTotpEnrolledAt(null);
        userRepository.save(user);
        auditService.logRich("MFA_ENROLL_STARTED", "AppUser", user.getId().toString(),
            "MFA enrolment started for " + user.getUsername(),
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
        return new MfaEnrollResponse(totpService.otpauthUri(user.getUsername(), secret), secret);
    }

    /** Authenticated enrolment completion: verifies the code, enables MFA. */
    @Transactional
    public MfaRecoveryCodesResponse verifyEnrolment(UUID userId, String code,
                                                    HttpServletRequest req) {
        AppUser user = requireUser(userId);
        List<String> recoveryCodes = completeEnrolment(user, code, req);
        return new MfaRecoveryCodesResponse(recoveryCodes);
    }

    /** Forced-enrolment completion: verifies the code, enables MFA, issues the session. */
    @Transactional
    public EnrolChallengeResult verifyEnrolmentWithChallenge(String rawToken, String code,
                                                             HttpServletRequest req) {
        MfaChallenge challenge = resolveChallenge(rawToken, MfaChallenge.PURPOSE_ENROLMENT);
        AppUser user = requireUser(challenge.getUserId());
        List<String> recoveryCodes = completeEnrolment(user, code, req);
        challenge.setUsedAt(Instant.now());
        challengeRepository.save(challenge);
        return new EnrolChallengeResult(authService.issueSession(user, req), recoveryCodes);
    }

    /** Session + recovery codes from a forced-enrolment completion. */
    public record EnrolChallengeResult(AuthService.LoginResult login,
                                       List<String> recoveryCodes) {}

    private List<String> completeEnrolment(AppUser user, String code, HttpServletRequest req) {
        if (user.isMfaEnabled()) {
            // Re-verifying an enabled account used to silently delete
            // all 10 recovery codes and issue fresh ones (review
            // finding, Important 1). The enrol-start path already
            // 409s this case; the verify path must match it, for both
            // the session and the forced-enrolment challenge callers.
            throw ApiException.conflict("MFA is already enabled; disable it first to re-enrol");
        }
        String rateKey = rateKey(user.getId(), req);
        // The DB lock is the durable enforcement: the in-memory
        // limiter is keyed by (user, IP) and the IP varies behind
        // proxies, so a fresh key defeats it on its own (review finding,
        // review). The lock is set by FailedAttemptRecorder, which
        // commits in its own transaction.
        if (rateLimiter.isLockedOut(rateKey) || user.isLocked()) {
            throw ApiException.unauthorized("Invalid verification code");
        }
        if (user.getTotpSecretEncrypted() == null) {
            throw ApiException.badRequest(
                "No MFA enrolment in progress; start enrolment first");
        }
        String secret;
        try {
            secret = secretEncryption.decrypt(user.getTotpSecretEncrypted());
        } catch (IllegalStateException ex) {
            // Ephemeral key lost on restart, or tampered ciphertext: the
            // pending enrolment is unrecoverable; start over.
            throw ApiException.badRequest(
                "Enrolment secret is no longer valid; start enrolment again");
        }
        if (!totpService.verifyCode(secret, code, totpService.now())) {
            failureRecorder.record(user, rateKey, "MFA_VERIFY_FAILED",
                "Failed MFA attempt", "INVALID_MFA_CODE", AuthService.clientIp(req));
            throw ApiException.unauthorized("Invalid verification code");
        }
        recordMfaSuccess(user, rateKey);
        user.setMfaEnabled(true);
        user.setTotpEnrolledAt(Instant.now());
        userRepository.save(user);
        recoveryCodeRepository.deleteByUserId(user.getId());
        List<String> recoveryCodes = generateRecoveryCodes(user);
        auditService.logRich("MFA_ENROLLED", "AppUser", user.getId().toString(),
            "MFA enrolled for " + user.getUsername(),
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
        return recoveryCodes;
    }

    // ------------------------------------------------------- challenge / login
    /** MFA login step: a correct current code turns the challenge into a session. */
    @Transactional
    public AuthService.LoginResult completeChallenge(String rawToken, String code,
                                                     HttpServletRequest req) {
        MfaChallenge challenge = resolveChallenge(rawToken, MfaChallenge.PURPOSE_LOGIN);
        AppUser user = requireUser(challenge.getUserId());
        if (!user.isMfaEnabled()) {
            // Enrolment was cleared (e.g. by a recovery login) after the
            // challenge was issued: fail exactly like a wrong code.
            throw ApiException.unauthorized(GENERIC_401);
        }
        String rateKey = rateKey(user.getId(), req);
        // DB lock as well as the in-memory limiter (see completeEnrolment).
        if (rateLimiter.isLockedOut(rateKey) || user.isLocked()) {
            throw ApiException.unauthorized(GENERIC_401);
        }
        boolean ok = false;
        try {
            String secret = secretEncryption.decrypt(user.getTotpSecretEncrypted());
            ok = totpService.verifyCode(secret, code, totpService.now());
        } catch (IllegalStateException ex) {
            // Undecryptable secret (ephemeral key lost on restart): fail
            // closed like a wrong code, but do NOT consume the user's
            // failure budget — an infrastructure failure is not a guess
            // (review finding, Minor 7). Recovery codes are the way back.
            throw ApiException.unauthorized(GENERIC_401);
        }
        if (!ok) {
            failureRecorder.record(user, rateKey, "MFA_CHALLENGE_FAILED",
                "Failed MFA attempt", "INVALID_MFA_CODE", AuthService.clientIp(req));
            throw ApiException.unauthorized(GENERIC_401);
        }
        recordMfaSuccess(user, rateKey);
        challenge.setUsedAt(Instant.now());
        challengeRepository.save(challenge);
        return authService.issueSession(user, req);
    }

    // --------------------------------------------------------------- recovery
    /**
     * Recovery login: consumes one recovery code, issues the session,
     * and clears the TOTP enrolment — the user must re-enrol afterwards
     * (a PLATFORM_ADMIN is forced to at their next login).
     */
    @Transactional
    public RecoverResult recover(String rawToken, String recoveryCode,
                                 HttpServletRequest req) {
        MfaChallenge challenge = resolveChallenge(rawToken, MfaChallenge.PURPOSE_LOGIN);
        AppUser user = requireUser(challenge.getUserId());
        String rateKey = rateKey(user.getId(), req);
        // DB lock as well as the in-memory limiter (see completeEnrolment).
        if (rateLimiter.isLockedOut(rateKey) || user.isLocked()) {
            throw ApiException.unauthorized(GENERIC_401);
        }
        String normalized = recoveryCode == null ? "" : recoveryCode.trim().toUpperCase();
        MfaRecoveryCode match = null;
        for (MfaRecoveryCode candidate
                : recoveryCodeRepository.findByUserIdAndUsedFalse(user.getId())) {
            if (passwordEncoder.matches(normalized, candidate.getCodeHash())) {
                match = candidate;
                break;
            }
        }
        if (match == null) {
            failureRecorder.record(user, rateKey, "MFA_RECOVER_FAILED",
                "Failed MFA attempt", "INVALID_MFA_CODE", AuthService.clientIp(req));
            throw ApiException.unauthorized(GENERIC_401);
        }
        match.setUsed(true);
        match.setUsedAt(Instant.now());
        recoveryCodeRepository.save(match);
        clearMfa(user);
        recordMfaSuccess(user, rateKey);
        challenge.setUsedAt(Instant.now());
        challengeRepository.save(challenge);
        AuthService.LoginResult session = authService.issueSession(user, req);
        auditService.logRich("MFA_RECOVERED", "AppUser", user.getId().toString(),
            "MFA recovery login for " + user.getUsername()
                + "; TOTP enrolment cleared, re-enrolment required",
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
        return new RecoverResult(session, true);
    }

    /** Session from a recovery login; re-enrolment is always required afterwards. */
    public record RecoverResult(AuthService.LoginResult login,
                                boolean mfaReEnrolmentRequired) {}

    // ---------------------------------------------------------------- disable
    /** Disable MFA: requires the password plus a current code. */
    @Transactional
    public void disable(UUID userId, String password, String code,
                        UUID currentSessionId, HttpServletRequest req) {
        AppUser user = requireUser(userId);
        if (authService.requiresMfa(userId)) {
            throw ApiException.forbidden("Platform administrators must keep MFA enabled");
        }
        if (!user.isMfaEnabled()) {
            throw ApiException.conflict("MFA is not enabled");
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw ApiException.unauthorized("Invalid password");
        }
        // The caller is already authenticated as this user, so a wrong
        // code is a plain 401 here, not the generic login wording.
        if (user.getTotpSecretEncrypted() == null) {
            throw ApiException.badRequest("No MFA enrolment to disable");
        }
        String rateKey = rateKey(user.getId(), req);
        // DB lock as well as the in-memory limiter (see completeEnrolment).
        if (rateLimiter.isLockedOut(rateKey) || user.isLocked()) {
            throw ApiException.unauthorized("Invalid verification code");
        }
        boolean ok;
        boolean decryptFailed = false;
        try {
            String secret = secretEncryption.decrypt(user.getTotpSecretEncrypted());
            ok = totpService.verifyCode(secret, code, totpService.now());
        } catch (IllegalStateException ex) {
            // Undecryptable secret (ephemeral key lost on restart): fail
            // closed without consuming the failure budget — same rule
            // as completeChallenge (review finding, Minor 7). A wrong
            // code below IS a guess and is rate-limited (Important 2).
            ok = false;
            decryptFailed = true;
        }
        if (!ok) {
            if (!decryptFailed) {
                failureRecorder.record(user, rateKey, "MFA_DISABLE_FAILED",
                    "Failed MFA attempt", "INVALID_MFA_CODE", AuthService.clientIp(req));
            }
            throw ApiException.unauthorized("Invalid verification code");
        }
        recordMfaSuccess(user, rateKey);
        clearMfa(user);
        authService.revokeAllSessionsExcept(userId, currentSessionId);
        auditService.logRich("MFA_DISABLED", "AppUser", user.getId().toString(),
            "MFA disabled for " + user.getUsername(),
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
    }

    // ------------------------------------------------------------ admin reset
    /**
     * Break-glass: a platform admin clears another user's MFA entirely
     * (secret, recovery codes, outstanding challenges) and revokes all
     * their sessions. For a user who lost both their authenticator and
     * their recovery codes. The controller enforces PLATFORM_ADMIN.
     */
    @Transactional
    public void adminReset(UUID targetUserId) {
        AppUser user = userRepository.findById(targetUserId)
            .orElseThrow(() -> ApiException.notFound("User"));
        clearMfa(user);
        challengeRepository.deleteByUserId(targetUserId);
        authService.revokeAllSessions(targetUserId);
        auditService.logRich("MFA_ADMIN_RESET", "AppUser", targetUserId.toString(),
            "MFA reset by platform admin for " + user.getUsername(),
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
    }

    // ---------------------------------------------------------------- helpers
    private AppUser requireUser(UUID userId) {
        return userRepository.findById(userId)
            .orElseThrow(() -> ApiException.unauthorized("Not signed in"));
    }

    private MfaChallenge resolveChallenge(String rawToken, String purpose) {
        if (rawToken == null || rawToken.isBlank()) {
            throw ApiException.unauthorized(GENERIC_401);
        }
        MfaChallenge challenge = challengeRepository
            .findByTokenHash(IdempotencyService.sha256Hex(rawToken)).orElse(null);
        if (challenge == null || !purpose.equals(challenge.getPurpose())
                || !challenge.isUsable()) {
            throw ApiException.unauthorized(GENERIC_401);
        }
        return challenge;
    }

    private String rateKey(UUID userId, HttpServletRequest req) {
        return "mfa:" + userId + "|" + AuthService.clientIp(req);
    }

    private void recordMfaSuccess(AppUser user, String rateKey) {
        rateLimiter.recordSuccess(rateKey);
        user.setFailedLoginCount(0);
        user.setLockedUntil(null);
        userRepository.save(user);
    }

    /** Clear enrolment state (secret + recovery codes). Sessions are untouched here. */
    private void clearMfa(AppUser user) {
        user.setMfaEnabled(false);
        user.setTotpSecretEncrypted(null);
        user.setTotpEnrolledAt(null);
        userRepository.save(user);
        recoveryCodeRepository.deleteByUserId(user.getId());
    }

    private List<String> generateRecoveryCodes(AppUser user) {
        List<String> plain = new ArrayList<>();
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < RECOVERY_CODE_COUNT; i++) {
            StringBuilder sb = new StringBuilder(9);
            for (int j = 0; j < 8; j++) {
                sb.append(RECOVERY_ALPHABET.charAt(random.nextInt(RECOVERY_ALPHABET.length())));
            }
            String code = sb.substring(0, 4) + "-" + sb.substring(4);
            plain.add(code);
            MfaRecoveryCode row = new MfaRecoveryCode();
            row.setUserId(user.getId());
            row.setCodeHash(passwordEncoder.encode(code));
            recoveryCodeRepository.save(row);
        }
        return plain;
    }
}
