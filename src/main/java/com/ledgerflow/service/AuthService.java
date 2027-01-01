package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.MfaChallenge;
import com.ledgerflow.domain.PasswordResetToken;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.domain.UserSession;
import com.ledgerflow.dto.AuthDtos.LoginResponse;
import com.ledgerflow.mail.MailService;
import com.ledgerflow.dto.AuthDtos.MeResponse;
import com.ledgerflow.dto.AuthDtos.SessionView;
import com.ledgerflow.dto.AuthDtos.WorkspaceView;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MerchantUserAccessRepository;
import com.ledgerflow.repository.MfaChallengeRepository;
import com.ledgerflow.repository.PasswordResetTokenRepository;
import com.ledgerflow.repository.PlatformUserRoleRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.LoginRateLimiter;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TenantContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Authentication and session lifecycle (SaaS-3, SAAS §8/§16.1).
 *
 * <ul>
 *   <li>Email-or-username + BCrypt password login; disabled/locked users
 *       are rejected with the same generic 401 as a wrong password (no
 *       account enumeration).</li>
 *   <li>Server-side sessions: the cookie holds a random token, only its
 *       SHA-256 hash is stored; absolute expiry 12h. Logout revokes the
 *       session; disablement / password reset revoke ALL sessions.</li>
 *   <li>Password reset via single-use, 1-hour, hash-only tokens; a
 *       completed reset revokes all sessions. The reset link is
 *       emailed via the configured mail provider (log by default,
 *       SMTP when configured); the endpoint always returns 200
 *       whether or not the account exists.</li>
 *   <li>Rate limiting: 5 failed logins per (email, IP) in 15 minutes lock
 *       that key out; the account is also locked in the DB.</li>
 *   <li>MFA gate: after the password check, a user
 *       with MFA enabled — or a PLATFORM_ADMIN with no MFA enrolled —
 *       gets NO session. Login returns an MFA challenge instead
 *       (see {@link #login}); the session is issued only by
 *       {@link com.ledgerflow.service.MfaService} after the second
 *       factor (or a recovery code) verifies.</li>
 * </ul>
 * No bearer token or password is ever stored in browser storage: the
 * console uses the HttpOnly cookie plus an in-memory CSRF token.
 */
@Service
public class AuthService {

    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(AuthService.class);

    public static final String SESSION_COOKIE = "LF_SESSION";
    public static final Duration SESSION_TTL = Duration.ofHours(12);
    public static final Duration RESET_TOKEN_TTL = Duration.ofHours(1);

    private final AppUserRepository userRepository;
    private final TenantMembershipRepository membershipRepository;
    private final MerchantUserAccessRepository accessRepository;
    private final TenantRepository tenantRepository;
    private final UserSessionRepository sessionRepository;
    private final PasswordResetTokenRepository resetTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final LoginRateLimiter rateLimiter;
    private final AuditService auditService;
    private final PlatformUserRoleRepository platformRoleRepository;
    private final MfaChallengeRepository challengeRepository;
    private final MailService mailService;
    private final FailedAttemptRecorder failureRecorder;

    public AuthService(AppUserRepository userRepository,
                       TenantMembershipRepository membershipRepository,
                       MerchantUserAccessRepository accessRepository,
                       TenantRepository tenantRepository,
                       UserSessionRepository sessionRepository,
                       PasswordResetTokenRepository resetTokenRepository,
                       PasswordEncoder passwordEncoder,
                       LoginRateLimiter rateLimiter,
                       AuditService auditService,
                       PlatformUserRoleRepository platformRoleRepository,
                       MfaChallengeRepository challengeRepository,
                       MailService mailService,
                       FailedAttemptRecorder failureRecorder) {
        this.userRepository = userRepository;
        this.membershipRepository = membershipRepository;
        this.accessRepository = accessRepository;
        this.tenantRepository = tenantRepository;
        this.sessionRepository = sessionRepository;
        this.resetTokenRepository = resetTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.rateLimiter = rateLimiter;
        this.auditService = auditService;
        this.platformRoleRepository = platformRoleRepository;
        this.challengeRepository = challengeRepository;
        this.mailService = mailService;
        this.failureRecorder = failureRecorder;
    }

    // ---------------------------------------------------------------- login
    public record LoginResult(LoginResponse response, String rawSessionToken,
                              String rawCsrfToken, boolean secureCookie,
                              boolean mfaRequired, boolean enrolmentRequired,
                              String challengeToken) {
        /** Normal (non-MFA) login result. */
        public LoginResult(LoginResponse response, String rawSessionToken,
                           String rawCsrfToken, boolean secureCookie) {
            this(response, rawSessionToken, rawCsrfToken, secureCookie,
                false, false, null);
        }

        /** MFA challenge result: no session was issued (all session fields null). */
        public static LoginResult mfaChallenge(boolean enrolmentRequired, String challengeToken) {
            return new LoginResult(null, null, null, false, true, enrolmentRequired, challengeToken);
        }
    }

    /**
     * Password check, then the MFA gate. A user with
     * MFA enabled gets a LOGIN challenge; a PLATFORM_ADMIN with no MFA
     * enrolled gets an ENROLMENT challenge. Either way NO session is
     * issued here — {@link com.ledgerflow.service.MfaService} issues it
     * after the second factor verifies. The challenge response carries
     * no user identity beyond the opaque token, and a wrong/expired
     * token later fails with the same generic 401 as a bad password.
     */
    @Transactional
    public LoginResult login(String emailOrUsername, String password, HttpServletRequest req) {
        String key = (emailOrUsername == null ? "" : emailOrUsername.toLowerCase())
            + "|" + clientIp(req);
        if (rateLimiter.isLockedOut(key)) {
            throw ApiException.unauthorized("Invalid email or password");
        }
        AppUser user = userRepository
            .findByUsernameOrEmail(emailOrUsername, emailOrUsername).orElse(null);
        boolean ok = user != null && "ACTIVE".equals(user.getStatus()) && !user.isLocked()
            && passwordEncoder.matches(password, user.getPasswordHash());
        if (!ok) {
            // Durable recording (FailedAttemptRecorder, REQUIRES_NEW):
            // this method is @Transactional and throws below, which
            // used to roll the count/lock/audit row back, so the DB
            // lock never engaged. The audit row must NOT leak whether
            // the account exists: the entity id is always null; the
            // attempted identifier is in details in both cases, and the
            // client IP goes in metadata so brute force is detectable.
            // The attempted password is never logged anywhere.
            failureRecorder.record(user, key, "LOGIN_FAILED",
                "Failed login for " + emailOrUsername, "INVALID_CREDENTIALS",
                clientIp(req));
            // Generic message on purpose: never reveal whether the account exists.
            throw ApiException.unauthorized("Invalid email or password");
        }
        rateLimiter.recordSuccess(key);
        user.setFailedLoginCount(0);
        user.setLockedUntil(null);
        userRepository.save(user);

        // MFA gate: the password was right, but no
        // session is issued yet. lastLoginAt is updated only when the
        // full login completes (issueSession), so a half-finished MFA
        // login never looks like a successful sign-in.
        if (user.isMfaEnabled() || requiresMfa(user.getId())) {
            String rawChallenge = randomToken();
            MfaChallenge challenge = new MfaChallenge();
            challenge.setUserId(user.getId());
            challenge.setTokenHash(IdempotencyService.sha256Hex(rawChallenge));
            challenge.setPurpose(user.isMfaEnabled()
                ? MfaChallenge.PURPOSE_LOGIN : MfaChallenge.PURPOSE_ENROLMENT);
            challenge.setExpiresAt(Instant.now().plus(MfaService.CHALLENGE_TTL));
            challengeRepository.save(challenge);
            auditService.logRich("MFA_CHALLENGE_ISSUED", "AppUser", null,
                "MFA challenge issued for " + user.getUsername(),
                TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null,
                "{\"ip\":\"" + clientIp(req).replace("\\", "").replace("\"", "") + "\"}");
            return LoginResult.mfaChallenge(!user.isMfaEnabled(), rawChallenge);
        }
        return issueSession(user, req);
    }

    /** PLATFORM_ADMIN without MFA enrolled must enrol before any session. */
    public boolean requiresMfa(UUID userId) {
        return userPlatformRoles(userId).contains("PLATFORM_ADMIN");
    }

    /**
     * Create a session for a user whose authentication is complete
     * (password + MFA, where MFA applies). Also used by MfaService
     * after a challenge / recovery / enrolment verification succeeds.
     */
    @Transactional
    public LoginResult issueSession(AppUser user, HttpServletRequest req) {
        user.setLastLoginAt(Instant.now());
        userRepository.save(user);

        String rawSession = randomToken();
        String rawCsrf = randomToken();
        UserSession session = new UserSession();
        session.setUserId(user.getId());
        session.setTokenHash(IdempotencyService.sha256Hex(rawSession));
        session.setCsrfTokenHash(IdempotencyService.sha256Hex(rawCsrf));
        session.setExpiresAt(Instant.now().plus(SESSION_TTL));
        session.setLastSeenAt(Instant.now());
        session.setUserAgent(req.getHeader("User-Agent"));
        session.setIpAddress(clientIp(req));
        List<WorkspaceView> workspaces = workspacesFor(user);
        if (workspaces.size() == 1) session.setCurrentTenantId(workspaces.get(0).tenantId());
        session = sessionRepository.save(session);

        MeResponse me = meFor(user, session.getCurrentTenantId());
        auditService.logRich("LOGIN", "AppUser", user.getId().toString(),
            "Login for " + user.getUsername(), session.getCurrentTenantId(),
            "SUCCESS", null, null);
        return new LoginResult(new LoginResponse(me, rawCsrf, session.getCurrentTenantId()),
            rawSession, rawCsrf, isSecureRequest(req));
    }

    /**
     * Issue a fresh CSRF token for an existing session and return the
     * raw token (only its hash is stored, so the login-time token
     * cannot be re-issued after a page reload). The console calls
     * GET /auth/csrf lazily before its first write after a reload:
     * login sets the token in an in-memory JS variable, but the
     * redirect to /console.html is a full page load that wipes it, so
     * without rotation every console write 403s. Rotating does not
     * audit: it is a token refresh, not an authentication event.
     * 401 when the session does not exist.
     */
    @Transactional
    public String rotateCsrfToken(UUID sessionId) {
        UserSession session = sessionRepository.findById(sessionId)
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "Session expired"));
        String rawCsrf = randomToken();
        session.setCsrfTokenHash(IdempotencyService.sha256Hex(rawCsrf));
        sessionRepository.save(session);
        return rawCsrf;
    }

    /**
     * LF-008: whether the session cookie must carry {@code Secure}.
     * Behind the TLS-terminating proxy {@code req.isSecure()} is false
     * unless forwarded headers are trusted (application.yml sets
     * {@code server.forward-headers-strategy: framework}), so the
     * forwarded proto is also honoured directly, and any non-localhost
     * host forces Secure — the cookie must never travel over plain
     * HTTP on a downgrade. Localhost stays non-Secure so local HTTP
     * development keeps working.
     */
    public static boolean isSecureRequest(HttpServletRequest req) {
        if (req.isSecure()) return true;
        String forwardedProto = req.getHeader("X-Forwarded-Proto");
        if (forwardedProto != null
                && "https".equalsIgnoreCase(forwardedProto.split(",")[0].trim())) {
            return true;
        }
        String host = req.getServerName();
        return host != null && !host.equalsIgnoreCase("localhost")
            && !host.equals("127.0.0.1") && !host.equals("::1")
            && !host.equals("[::1]");
    }

    /** Build the Set-Cookie header value for a fresh session. */
    public static ResponseCookie sessionCookie(String rawToken, boolean secure, boolean clear) {
        ResponseCookie.ResponseCookieBuilder b = ResponseCookie.from(SESSION_COOKIE,
                clear ? "" : rawToken)
            .httpOnly(true).sameSite("Lax").path("/");
        if (secure) b.secure(true);
        b.maxAge(clear ? Duration.ZERO : SESSION_TTL);
        return b.build();
    }

    // --------------------------------------------------------------- logout
    @Transactional
    public void logoutCurrent(HttpServletRequest req) {
        LedgerFlowPrincipal principal = TenantContextResolver.currentPrincipal();
        Object sessionId = req.getAttribute(
            com.ledgerflow.security.SessionAuthenticationFilter.ATTR_SESSION_ID);
        if (sessionId instanceof UUID id) {
            sessionRepository.findById(id).ifPresent(s -> {
                s.setRevoked(true);
                sessionRepository.save(s);
            });
            auditService.logRich("LOGOUT", "AppUser",
                principal == null ? null : String.valueOf(principal.getUserId()),
                "Logout", TenantContextHolder.get(), "SUCCESS", null, null);
        }
    }

    @Transactional
    public void revokeSession(UUID userId, UUID sessionId) {
        UserSession session = sessionRepository.findById(sessionId)
            .orElseThrow(() -> ApiException.notFound("Session"));
        if (!session.getUserId().equals(userId)) throw ApiException.notFound("Session");
        session.setRevoked(true);
        sessionRepository.save(session);
        auditService.logRich("SESSION_REVOKED", "UserSession", sessionId.toString(),
            "Session revoked by user", TenantContextHolder.get(), "SUCCESS", null, null);
    }

    @Transactional
    public void revokeAllSessions(UUID userId) {
        for (UserSession s : sessionRepository.findByUserIdAndRevokedFalse(userId)) {
            s.setRevoked(true);
            sessionRepository.save(s);
        }
    }

    /** Revoke every session except the caller's own (e.g. after MFA is
     * disabled: the current session stays valid, any other session —
     * including one an attacker may hold — does not). */
    @Transactional
    public void revokeAllSessionsExcept(UUID userId, UUID keepSessionId) {
        for (UserSession s : sessionRepository.findByUserIdAndRevokedFalse(userId)) {
            if (keepSessionId != null && s.getId().equals(keepSessionId)) continue;
            s.setRevoked(true);
            sessionRepository.save(s);
        }
    }

    public List<SessionView> listSessions(UUID userId, UUID currentSessionId) {
        return sessionRepository.findByUserId(userId).stream()
            .filter(s -> !s.isRevoked() && s.getExpiresAt().isAfter(Instant.now()))
            .map(s -> new SessionView(s.getId(), s.getCreatedAt(), s.getExpiresAt(),
                s.getLastSeenAt(), s.getId().equals(currentSessionId), s.getUserAgent()))
            .toList();
    }

    // ------------------------------------------------------- password reset
    /** Always succeeds silently: never reveal whether the email exists. */
    @Transactional
    public void forgotPassword(String email) {
        AppUser user = userRepository.findByEmail(email).orElse(null);
        if (user == null) return;
        String rawToken = randomToken();
        PasswordResetToken token = new PasswordResetToken();
        token.setUserId(user.getId());
        token.setTokenHash(IdempotencyService.sha256Hex(rawToken));
        token.setExpiresAt(Instant.now().plus(RESET_TOKEN_TTL));
        resetTokenRepository.save(token);
        // The reset link is emailed via the configured provider (log
        // by default — the send is recorded, not delivered; SMTP when
        // configured). Sending is best-effort (MailService never
        // throws), so a mail failure cannot change this method's
        // always-succeed contract, and the token value itself is
        // never logged — only its hash is stored. The guard below is
        // defence in depth: the always-200 contract belongs to this
        // method, so it holds even if a MailService implementation
        // throws.
        try {
            mailService.sendPasswordResetEmail(user.getEmail(), rawToken);
        } catch (RuntimeException e) {
            log.warn("MAIL_SEND_FAILED template=password-reset to={} error={}",
                user.getEmail(), e.getClass().getSimpleName());
        }
        auditService.logRich("PASSWORD_RESET_REQUESTED", "AppUser", user.getId().toString(),
            "Password reset requested", TenantContextHolder.DEFAULT_TENANT_ID,
            "SUCCESS", null, null);
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword) {
        String hash = IdempotencyService.sha256Hex(rawToken);
        PasswordResetToken token = resetTokenRepository.findByTokenHash(hash)
            .orElseThrow(() -> ApiException.badRequest("Invalid or expired reset token"));
        if (!token.isUsable()) {
            throw ApiException.badRequest("Invalid or expired reset token");
        }
        AppUser user = userRepository.findById(token.getUserId())
            .orElseThrow(() -> ApiException.badRequest("Invalid or expired reset token"));
        token.setUsedAt(Instant.now());
        resetTokenRepository.save(token);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setFailedLoginCount(0);
        user.setLockedUntil(null);
        userRepository.save(user);
        revokeAllSessions(user.getId());
        auditService.logRich("PASSWORD_RESET", "AppUser", user.getId().toString(),
            "Password reset completed; all sessions revoked",
            TenantContextHolder.DEFAULT_TENANT_ID, "SUCCESS", null, null);
    }

    // ------------------------------------------------------------- me / etc
    public MeResponse meFor(AppUser user, UUID currentTenantId) {
        List<WorkspaceView> workspaces = workspacesFor(user);
        List<String> platformRoles = userPlatformRoles(user.getId());
        List<String> permissions = new ArrayList<>();
        UUID tenantId = currentTenantId != null ? currentTenantId
            : workspaces.isEmpty() ? null : workspaces.get(0).tenantId();
        if (tenantId != null) {
            workspaces.stream().filter(w -> w.tenantId().equals(tenantId)).findFirst()
                .ifPresent(w -> permissions.addAll(Permissions.forRole(w.role())));
        }
        permissions.addAll(platformRoles.stream()
            .flatMap(r -> Permissions.forRole(r).stream()).toList());
        return new MeResponse(user.getId(), user.getUsername(), user.getEmail(),
            user.getDisplayName(), platformRoles, workspaces,
            permissions.stream().distinct().sorted().toList(), tenantId);
    }

    public List<WorkspaceView> workspacesFor(AppUser user) {
        List<WorkspaceView> out = new ArrayList<>();
        for (TenantMembership m : membershipRepository.findByUserId(user.getId())) {
            if (!m.isActive()) continue;
            tenantRepository.findById(m.getTenantId()).ifPresent(t -> {
                List<UUID> merchants = "MERCHANT_VIEWER".equals(m.getRole())
                    ? accessRepository.findByTenantIdAndMembershipId(t.getId(), m.getId())
                        .stream().map(a -> a.getMerchantId()).toList()
                    : List.of();
                out.add(new WorkspaceView(t.getId(), t.getSlug(), t.getName(),
                    m.getRole(), m.getStatus(), merchants));
            });
        }
        return out;
    }

    public List<String> userPlatformRoles(UUID userId) {
        return platformRoleRepository.findByUserId(userId).stream()
            .map(r -> r.getRole()).toList();
    }

    // -------------------------------------------------------------- helpers
    public static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String clientIp(HttpServletRequest req) {
        String forwarded = req.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
        return req.getRemoteAddr();
    }
}
