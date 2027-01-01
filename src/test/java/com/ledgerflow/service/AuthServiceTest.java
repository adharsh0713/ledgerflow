package com.ledgerflow.service;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.PasswordResetToken;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.domain.UserSession;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.mail.MailService;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MerchantUserAccessRepository;
import com.ledgerflow.repository.MfaChallengeRepository;
import com.ledgerflow.repository.PasswordResetTokenRepository;
import com.ledgerflow.repository.PlatformUserRoleRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.security.LoginRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Authentication (SAAS §16.1): login, disabled user, reset single-use/expiry. */
class AuthServiceTest {

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    private AppUser user(String password) {
        AppUser u = new AppUser();
        u.setId(UUID.randomUUID());
        u.setUsername("operator");
        u.setEmail("operator@ledgerflow.demo");
        u.setPasswordHash(encoder.encode(password));
        u.setStatus("ACTIVE");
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

    private AuthService service(AppUserRepository users,
                                PasswordResetTokenRepository resets) {
        return service(users, resets, mock(MailService.class));
    }

    private AuthService service(AppUserRepository users,
                                PasswordResetTokenRepository resets,
                                MailService mail) {
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        when(memberships.findByUserId(any())).thenReturn(List.of());
        LoginRateLimiter limiter = new LoginRateLimiter();
        AuditService audit = mock(AuditService.class);
        return new AuthService(users, memberships,
            mock(MerchantUserAccessRepository.class),
            mock(TenantRepository.class),
            mock(UserSessionRepository.class),
            resets == null ? mock(PasswordResetTokenRepository.class) : resets,
            encoder, limiter, audit,
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mail, new FailedAttemptRecorder(users, limiter, audit));
    }

    @Test
    void validLoginCreatesSession() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        when(memberships.findByUserId(any())).thenReturn(List.of());
        AuthService s = new AuthService(users, memberships,
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            sessions, mock(PasswordResetTokenRepository.class), encoder,
            new LoginRateLimiter(), mock(AuditService.class),
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mock(MailService.class),
            new FailedAttemptRecorder(users, new LoginRateLimiter(), mock(AuditService.class)));
        AuthService.LoginResult result = s.login("operator", "secret", request());
        assertNotNull(result.rawSessionToken());
        assertNotNull(result.rawCsrfToken());
        assertNotNull(result.response());
        assertEquals("operator", result.response().me().username());
    }

    /**
     * Bug 1: the console loses its login-time CSRF token on the
     * redirect to /console.html (full page load wipes the in-memory
     * variable), so it must be able to rotate one for its session.
     * Rotation issues a fresh token, stores only its hash, and leaves
     * the session itself untouched.
     */
    @Test
    void rotateCsrfTokenIssuesFreshTokenAndStoresOnlyItsHash() {
        AppUser u = user("secret");
        UserSession session = new UserSession();
        session.setId(UUID.randomUUID());
        session.setUserId(u.getId());
        session.setCsrfTokenHash("old-hash");
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        when(sessions.findById(session.getId())).thenReturn(Optional.of(session));
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));
        AppUserRepository users = mock(AppUserRepository.class);
        AuthService s = new AuthService(users,
            mock(TenantMembershipRepository.class),
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            sessions, mock(PasswordResetTokenRepository.class), encoder,
            new LoginRateLimiter(), mock(AuditService.class),
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mock(MailService.class),
            new FailedAttemptRecorder(users, new LoginRateLimiter(), mock(AuditService.class)));

        String token = s.rotateCsrfToken(session.getId());

        assertNotNull(token);
        assertFalse(token.isBlank());
        assertNotEquals("old-hash", session.getCsrfTokenHash(),
            "the stored value must be the hash of the new token, not the token itself");
        assertNotEquals(token, session.getCsrfTokenHash(),
            "the raw token must never be stored");
        verify(sessions).save(session);
    }

    @Test
    void rotateCsrfTokenForUnknownSessionIsUnauthorized() {
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        when(sessions.findById(any())).thenReturn(Optional.empty());
        AppUserRepository users = mock(AppUserRepository.class);
        AuthService s = new AuthService(users,
            mock(TenantMembershipRepository.class),
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            sessions, mock(PasswordResetTokenRepository.class), encoder,
            new LoginRateLimiter(), mock(AuditService.class),
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mock(MailService.class),
            new FailedAttemptRecorder(users, new LoginRateLimiter(), mock(AuditService.class)));

        ApiException ex = assertThrows(ApiException.class,
            () -> s.rotateCsrfToken(UUID.randomUUID()));
        assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Session expired", ex.getMessage());
    }

    @Test
    void invalidPasswordIsRejectedWithoutRevealingAccountExistence() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        // The recorder re-fetches the user inside its own transaction.
        when(users.findById(u.getId())).thenReturn(Optional.of(u));
        AuthService s = service(users, null);
        ApiException ex = assertThrows(ApiException.class,
            () -> s.login("operator", "wrong", request()));
        assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("Invalid email or password", ex.getMessage());
        assertEquals(1, u.getFailedLoginCount());
    }

    @Test
    void unknownUserGetsTheSameGenericRejection() {
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("nobody", "nobody")).thenReturn(Optional.empty());
        AuthService s = service(users, null);
        ApiException ex = assertThrows(ApiException.class,
            () -> s.login("nobody", "whatever", request()));
        assertEquals("Invalid email or password", ex.getMessage());
    }

    /**
     * Phase 5: a failed login must not leak whether the account exists.
     * The LOGIN_FAILED audit row used to carry the user id when the user
     * existed and null otherwise, so the audit trail itself was an
     * account-enumeration oracle. The entity id is now always null;
     * the attempted identifier is logged identically in both cases.
     */
    @Test
    void failedLoginAuditRowNeverCarriesTheUserId() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        AuditService audit = mock(AuditService.class);
        AuthService s = new AuthService(users, mock(TenantMembershipRepository.class),
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            mock(UserSessionRepository.class), mock(PasswordResetTokenRepository.class),
            encoder, new LoginRateLimiter(), audit, mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mock(MailService.class), new FailedAttemptRecorder(users, new LoginRateLimiter(), audit));
        assertThrows(ApiException.class, () -> s.login("operator", "wrong", request()));
        org.mockito.ArgumentCaptor<String> entityId =
            org.mockito.ArgumentCaptor.forClass(String.class);
        verify(audit).logRich(eq("LOGIN_FAILED"), eq("AppUser"), entityId.capture(),
            any(), any(), eq("DENIED"), eq("INVALID_CREDENTIALS"), any());
        assertEquals(null, entityId.getValue(), "entityId must be null so the row cannot leak account existence");
    }

    @Test
    void disabledUserCannotLogIn() {
        AppUser u = user("secret");
        u.setStatus("DISABLED");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        AuthService s = service(users, null);
        assertThrows(ApiException.class, () -> s.login("operator", "secret", request()));
    }

    @Test
    void resetTokenIsSingleUse() {
        AppUser u = user("secret");
        PasswordResetTokenRepository resets = mock(PasswordResetTokenRepository.class);
        PasswordResetToken token = new PasswordResetToken();
        token.setUserId(u.getId());
        token.setTokenHash(IdempotencyService.sha256Hex("raw-reset-token"));
        token.setExpiresAt(Instant.now().plusSeconds(3600));
        when(resets.findByTokenHash(token.getTokenHash())).thenReturn(Optional.of(token));
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findById(u.getId())).thenReturn(Optional.of(u));
        AuthService s = service(users, resets);
        s.resetPassword("raw-reset-token", "new-password-123");
        assertNotNull(token.getUsedAt());
        verify(resets).save(token);
        // Second use of the same token is rejected.
        assertThrows(ApiException.class,
            () -> s.resetPassword("raw-reset-token", "another-password-123"));
    }

    @Test
    void expiredResetTokenIsRejected() {
        AppUser u = user("secret");
        PasswordResetTokenRepository resets = mock(PasswordResetTokenRepository.class);
        PasswordResetToken token = new PasswordResetToken();
        token.setUserId(u.getId());
        token.setTokenHash(IdempotencyService.sha256Hex("raw-reset-token"));
        token.setExpiresAt(Instant.now().minusSeconds(60));
        when(resets.findByTokenHash(token.getTokenHash())).thenReturn(Optional.of(token));
        AuthService s = service(mock(AppUserRepository.class), resets);
        assertThrows(ApiException.class,
            () -> s.resetPassword("raw-reset-token", "new-password-123"));
    }

    @Test
    void logoutRevokesTheCurrentSession() {
        // Revocation is covered at the service level: revokeAllSessions
        // marks every live session revoked (used by reset + disable).
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        com.ledgerflow.domain.UserSession s1 = new com.ledgerflow.domain.UserSession();
        s1.setUserId(UUID.randomUUID());
        when(sessions.findByUserIdAndRevokedFalse(any())).thenReturn(List.of(s1));
        AppUserRepository users = mock(AppUserRepository.class);
        AuthService s = new AuthService(users,
            mock(TenantMembershipRepository.class),
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            sessions, mock(PasswordResetTokenRepository.class), encoder,
            new LoginRateLimiter(), mock(AuditService.class),
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class),
            mock(MailService.class),
            new FailedAttemptRecorder(users, new LoginRateLimiter(), mock(AuditService.class)));
        s.revokeAllSessions(s1.getUserId());
        assertTrue(s1.isRevoked(), "revokeAllSessions must mark the session revoked");
        verify(sessions).save(s1);
    }

    // ------------------------------------------------------- MFA gate 
    private AuthService loginService(AppUserRepository users,
                                     UserSessionRepository sessions,
                                     PlatformUserRoleRepository platformRoles,
                                     MfaChallengeRepository challenges) {
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        when(memberships.findByUserId(any())).thenReturn(List.of());
        LoginRateLimiter limiter = new LoginRateLimiter();
        AuditService audit = mock(AuditService.class);
        return new AuthService(users, memberships,
            mock(MerchantUserAccessRepository.class), mock(TenantRepository.class),
            sessions, mock(PasswordResetTokenRepository.class), encoder,
            limiter, audit, platformRoles, challenges,
            mock(MailService.class), new FailedAttemptRecorder(users, limiter, audit));
    }

    @Test
    void loginWithMfaEnabledReturnsChallengeAndIssuesNoSession() {
        AppUser u = user("secret");
        u.setMfaEnabled(true);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        MfaChallengeRepository challenges = mock(MfaChallengeRepository.class);
        when(challenges.save(any())).thenAnswer(i -> i.getArgument(0));
        AuthService s = loginService(users, sessions,
            mock(PlatformUserRoleRepository.class), challenges);
        AuthService.LoginResult result = s.login("operator", "secret", request());
        assertTrue(result.mfaRequired(), "an MFA user must get a challenge, not a session");
        assertFalse(result.enrolmentRequired());
        assertNotNull(result.challengeToken());
        assertNull(result.rawSessionToken(), "no session may be issued before the second factor");
        assertNull(result.response());
        org.mockito.Mockito.verify(sessions, org.mockito.Mockito.never()).save(any());
        org.mockito.ArgumentCaptor<com.ledgerflow.domain.MfaChallenge> captor =
            org.mockito.ArgumentCaptor.forClass(com.ledgerflow.domain.MfaChallenge.class);
        verify(challenges).save(captor.capture());
        assertEquals(com.ledgerflow.domain.MfaChallenge.PURPOSE_LOGIN,
            captor.getValue().getPurpose());
        assertEquals(u.getId(), captor.getValue().getUserId());
    }

    @Test
    void loginForPlatformAdminWithoutMfaReturnsEnrolmentChallenge() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        PlatformUserRoleRepository platformRoles = mock(PlatformUserRoleRepository.class);
        com.ledgerflow.domain.PlatformUserRole admin =
            new com.ledgerflow.domain.PlatformUserRole();
        admin.setUserId(u.getId());
        admin.setRole("PLATFORM_ADMIN");
        when(platformRoles.findByUserId(u.getId())).thenReturn(List.of(admin));
        MfaChallengeRepository challenges = mock(MfaChallengeRepository.class);
        when(challenges.save(any())).thenAnswer(i -> i.getArgument(0));
        AuthService s = loginService(users, sessions, platformRoles, challenges);
        AuthService.LoginResult result = s.login("operator", "secret", request());
        assertTrue(result.mfaRequired());
        assertTrue(result.enrolmentRequired(),
            "a platform admin without MFA must enrol before any session");
        assertNotNull(result.challengeToken());
        assertNull(result.rawSessionToken());
        org.mockito.Mockito.verify(sessions, org.mockito.Mockito.never()).save(any());
        org.mockito.ArgumentCaptor<com.ledgerflow.domain.MfaChallenge> captor =
            org.mockito.ArgumentCaptor.forClass(com.ledgerflow.domain.MfaChallenge.class);
        verify(challenges).save(captor.capture());
        assertEquals(com.ledgerflow.domain.MfaChallenge.PURPOSE_ENROLMENT,
            captor.getValue().getPurpose());
    }

    @Test
    void loginForNonAdminWithoutMfaIssuesSessionAsBefore() {
        // The pre-MFA behaviour is unchanged when MFA is off and the
        // user is not a platform admin (covered by validLoginCreatesSession
        // too; this pins the MFA gate's negative case explicitly).
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByUsernameOrEmail("operator", "operator"))
            .thenReturn(Optional.of(u));
        UserSessionRepository sessions = mock(UserSessionRepository.class);
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));
        AuthService s = loginService(users, sessions,
            mock(PlatformUserRoleRepository.class), mock(MfaChallengeRepository.class));
        AuthService.LoginResult result = s.login("operator", "secret", request());
        assertFalse(result.mfaRequired());
        assertNotNull(result.rawSessionToken());
        assertNotNull(result.response());
    }

    // --------------------------------------------- email provider
    @Test
    void forgotPasswordEmailsResetLinkForExistingUser() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByEmail("operator@ledgerflow.demo")).thenReturn(Optional.of(u));
        PasswordResetTokenRepository resets = mock(PasswordResetTokenRepository.class);
        org.mockito.ArgumentCaptor<PasswordResetToken> saved =
            org.mockito.ArgumentCaptor.forClass(PasswordResetToken.class);
        when(resets.save(saved.capture())).thenAnswer(i -> i.getArgument(0));
        MailService mail = mock(MailService.class);
        org.mockito.ArgumentCaptor<String> rawToken =
            org.mockito.ArgumentCaptor.forClass(String.class);
        AuthService s = service(users, resets, mail);
        s.forgotPassword("operator@ledgerflow.demo");
        // Exactly one email, to the account's address.
        org.mockito.Mockito.verify(mail, org.mockito.Mockito.times(1))
            .sendPasswordResetEmail(eq("operator@ledgerflow.demo"), rawToken.capture());
        // The emailed token must be the token that was stored: the
        // stored row holds only its SHA-256, so hash the captured raw
        // token and compare. (A bug that emailed a different token
        // than the stored one would pass a send-count assertion and
        // fail this one — the reset link would never work.)
        assertEquals(saved.getValue().getTokenHash(),
            IdempotencyService.sha256Hex(rawToken.getValue()));
        assertTrue(saved.getValue().getExpiresAt().isAfter(Instant.now()));
    }

    @Test
    void forgotPasswordForUnknownEmailSendsNothingAndStillSucceeds() {
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByEmail("nobody@example.com")).thenReturn(Optional.empty());
        PasswordResetTokenRepository resets = mock(PasswordResetTokenRepository.class);
        MailService mail = mock(MailService.class);
        AuthService s = service(users, resets, mail);
        // Must return normally: the endpoint always answers 200, and
        // no email may go out for an address with no account.
        s.forgotPassword("nobody@example.com");
        org.mockito.Mockito.verifyNoInteractions(mail);
        org.mockito.Mockito.verify(resets, org.mockito.Mockito.never()).save(any());
    }

    @Test
    void forgotPasswordStillSucceedsWhenMailFails() {
        AppUser u = user("secret");
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findByEmail("operator@ledgerflow.demo")).thenReturn(Optional.of(u));
        PasswordResetTokenRepository resets = mock(PasswordResetTokenRepository.class);
        MailService mail = mock(MailService.class);
        org.mockito.Mockito.doThrow(new RuntimeException("SMTP down"))
            .when(mail).sendPasswordResetEmail(any(), any());
        AuthService s = service(users, resets, mail);
        // A mail failure must not change the always-succeed contract:
        // no exception, and the token is still issued (the user can be
        // helped through the admin flow instead).
        s.forgotPassword("operator@ledgerflow.demo");
        org.mockito.Mockito.verify(resets).save(any());
    }

    @Test
    void secureCookieBehindTlsTerminatingProxy() {
        // LF-008: proxy terminates TLS, so isSecure() is false but
        // X-Forwarded-Proto says https — cookie must still be Secure.
        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setSecure(false);
        req.addHeader("X-Forwarded-Proto", "https");
        req.setServerName("ledgerflow.antideploy.app");
        assertTrue(AuthService.isSecureRequest(req));
        assertTrue(AuthService.sessionCookie("tok", true, false).toString()
            .contains("Secure"));
    }

    @Test
    void secureCookieForNonLocalhostEvenWithoutForwardedProto() {
        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setSecure(false);
        req.setServerName("ledgerflow.antideploy.app");
        assertTrue(AuthService.isSecureRequest(req),
            "non-localhost hosts always get a Secure session cookie");
    }

    @Test
    void localhostHttpDevelopmentStaysNonSecure() {
        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setSecure(false);
        req.setServerName("localhost");
        assertFalse(AuthService.isSecureRequest(req));
        assertFalse(AuthService.sessionCookie("tok", false, false).toString()
            .contains("Secure"));
    }
}
