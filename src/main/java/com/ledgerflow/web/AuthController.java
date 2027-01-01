package com.ledgerflow.web;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.dto.AuthDtos.CsrfTokenResponse;
import com.ledgerflow.dto.AuthDtos.ForgotPasswordRequest;
import com.ledgerflow.dto.AuthDtos.LoginRequest;
import com.ledgerflow.dto.AuthDtos.LoginResponse;
import com.ledgerflow.dto.AuthDtos.MeResponse;
import com.ledgerflow.dto.AuthDtos.MfaChallengeRequest;
import com.ledgerflow.dto.AuthDtos.MfaChallengeResponse;
import com.ledgerflow.dto.AuthDtos.MfaDisableRequest;
import com.ledgerflow.dto.AuthDtos.MfaEnrollRequest;
import com.ledgerflow.dto.AuthDtos.MfaEnrollResponse;
import com.ledgerflow.dto.AuthDtos.MfaLoginResponse;
import com.ledgerflow.dto.AuthDtos.MfaRecoverRequest;
import com.ledgerflow.dto.AuthDtos.MfaRecoverResponse;
import com.ledgerflow.dto.AuthDtos.MfaRecoveryCodesResponse;
import com.ledgerflow.dto.AuthDtos.MfaStatusResponse;
import com.ledgerflow.dto.AuthDtos.MfaVerifyRequest;
import com.ledgerflow.dto.AuthDtos.ResetPasswordRequest;
import com.ledgerflow.dto.AuthDtos.SessionView;
import com.ledgerflow.dto.AuthDtos.SwitchWorkspaceRequest;
import com.ledgerflow.dto.AuthDtos.WorkspaceView;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.security.SessionAuthenticationFilter;
import com.ledgerflow.security.TenantContextResolver;
import com.ledgerflow.service.AuthService;
import com.ledgerflow.service.MfaService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Authentication and current-user endpoints (SAAS §11).
 * Login is email-or-username + password; the browser console authenticates
 * with the HttpOnly cookie session this creates. API clients keep using
 * HTTP Basic (see SecurityConfig) and never call these endpoints.
 */
@RestController
@RequestMapping("/api/v1")
public class AuthController {

    private final AuthService authService;
    private final MfaService mfaService;
    private final AppUserRepository userRepository;
    private final UserSessionRepository sessionRepository;

    public AuthController(AuthService authService, MfaService mfaService,
                          AppUserRepository userRepository,
                          UserSessionRepository sessionRepository) {
        this.authService = authService;
        this.mfaService = mfaService;
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
    }

    @PostMapping("/auth/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest req,
                                   HttpServletRequest httpReq) {
        AuthService.LoginResult result = authService.login(
            req.emailOrUsername(), req.password(), httpReq);
        // MFA gate: the password was right but a
        // second factor is still required — no session cookie is issued
        // with this body, only the opaque challenge token.
        if (result.mfaRequired()) {
            return ResponseEntity.ok(new MfaChallengeResponse(true,
                result.enrolmentRequired(), result.challengeToken()));
        }
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                result.rawSessionToken(), result.secureCookie(), false).toString())
            .body(result.response());
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(HttpServletRequest httpReq) {
        authService.logoutCurrent(httpReq);
        boolean secure = AuthService.isSecureRequest(httpReq);
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE,
                AuthService.sessionCookie("", secure, true).toString())
            .build();
    }

    @PostMapping("/auth/forgot-password")
    public ResponseEntity<Void> forgotPassword(@Valid @RequestBody ForgotPasswordRequest req) {
        // Always 200: the response never reveals whether the email exists.
        authService.forgotPassword(req.email());
        return ResponseEntity.ok().build();
    }

    @PostMapping("/auth/reset-password")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetPasswordRequest req) {
        authService.resetPassword(req.token(), req.newPassword());
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------------ MFA 
    // The challenge endpoints (/mfa/challenge, /mfa/recover, /mfa/enroll
    // and /mfa/verify with a challenge token) are permitAll in
    // SecurityConfig: the caller holds no session yet, so the challenge
    // token itself is the credential. Enrol/verify with a session are
    // still CSRF-checked by CsrfCheckFilter like any other mutation.

    @GetMapping("/auth/mfa/status")
    public MfaStatusResponse mfaStatus() {
        return mfaService.status(currentUser().getId());
    }

    @PostMapping("/auth/mfa/enroll")
    public MfaEnrollResponse mfaEnroll(@Valid @RequestBody MfaEnrollRequest req) {
        if (req.challengeToken() != null && !req.challengeToken().isBlank()) {
            return mfaService.enrollWithChallenge(req.challengeToken());
        }
        return mfaService.enroll(currentUser().getId());
    }

    @PostMapping("/auth/mfa/verify")
    public ResponseEntity<?> mfaVerify(@Valid @RequestBody MfaVerifyRequest req,
                                       HttpServletRequest httpReq) {
        if (req.challengeToken() != null && !req.challengeToken().isBlank()) {
            MfaService.EnrolChallengeResult done = mfaService.verifyEnrolmentWithChallenge(
                req.challengeToken(), req.code(), httpReq);
            AuthService.LoginResult session = done.login();
            return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                    session.rawSessionToken(), session.secureCookie(), false).toString())
                .body(new MfaLoginResponse(session.response().me(),
                    session.response().csrfToken(), session.response().currentTenantId(),
                    done.recoveryCodes()));
        }
        MfaRecoveryCodesResponse codes = mfaService.verifyEnrolment(
            currentUser().getId(), req.code(), httpReq);
        return ResponseEntity.ok(codes);
    }

    @PostMapping("/auth/mfa/challenge")
    public ResponseEntity<LoginResponse> mfaChallenge(
            @Valid @RequestBody MfaChallengeRequest req, HttpServletRequest httpReq) {
        AuthService.LoginResult result = mfaService.completeChallenge(
            req.challengeToken(), req.code(), httpReq);
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                result.rawSessionToken(), result.secureCookie(), false).toString())
            .body(result.response());
    }

    @PostMapping("/auth/mfa/recover")
    public ResponseEntity<MfaRecoverResponse> mfaRecover(
            @Valid @RequestBody MfaRecoverRequest req, HttpServletRequest httpReq) {
        MfaService.RecoverResult done = mfaService.recover(
            req.challengeToken(), req.recoveryCode(), httpReq);
        AuthService.LoginResult session = done.login();
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                session.rawSessionToken(), session.secureCookie(), false).toString())
            .body(new MfaRecoverResponse(session.response().me(),
                session.response().csrfToken(), session.response().currentTenantId(),
                done.mfaReEnrolmentRequired()));
    }

    @PostMapping("/auth/mfa/disable")
    public ResponseEntity<Void> mfaDisable(@Valid @RequestBody MfaDisableRequest req,
                                           HttpServletRequest httpReq) {
        Object sessionId = httpReq.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID);
        UUID current = sessionId instanceof UUID u ? u : null;
        mfaService.disable(currentUser().getId(), req.password(), req.code(), current, httpReq);
        return ResponseEntity.ok().build();
    }

    /**
     * Rotate the CSRF token for the current session. The login flow
     * hands the token to the browser in JS memory, but the redirect
     * to /console.html is a full page load that wipes it — so the
     * console fetches a fresh one here before its first write after
     * a reload (Bug 1: without this, every console write 403s). GET
     * is exempt from the CSRF check already; the session cookie is
     * the credential. 401 when there is no session.
     */
    @GetMapping("/auth/csrf")
    public CsrfTokenResponse csrf(HttpServletRequest httpReq) {
        Object sessionId = httpReq.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID);
        if (!(sessionId instanceof UUID id)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Session expired");
        }
        return new CsrfTokenResponse(authService.rotateCsrfToken(id));
    }

    @GetMapping("/me")
    public MeResponse me(HttpServletRequest httpReq) {
        AppUser user = currentUser();
        UUID currentTenant = null;
        Object sessionTenant = httpReq.getAttribute(
            SessionAuthenticationFilter.ATTR_SESSION_TENANT);
        if (sessionTenant instanceof UUID u) currentTenant = u;
        return authService.meFor(user, currentTenant);
    }

    @GetMapping("/workspaces")
    public List<WorkspaceView> workspaces() {
        return authService.workspacesFor(currentUser());
    }

    @PostMapping("/auth/workspace")
    public MeResponse switchWorkspace(@Valid @RequestBody SwitchWorkspaceRequest req,
                                      HttpServletRequest httpReq) {
        AppUser user = currentUser();
        UUID tenantId = req.tenantId();
        boolean member = authService.workspacesFor(user).stream()
            .anyMatch(w -> w.tenantId().equals(tenantId));
        if (!member) throw ApiException.notFound("Tenant");
        Object sessionId = httpReq.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID);
        if (sessionId instanceof UUID id) {
            sessionRepository.findById(id).ifPresent(s -> {
                s.setCurrentTenantId(tenantId);
                sessionRepository.save(s);
            });
        }
        return authService.meFor(user, tenantId);
    }

    @GetMapping("/auth/sessions")
    public List<SessionView> sessions(HttpServletRequest httpReq) {
        AppUser user = currentUser();
        Object sessionId = httpReq.getAttribute(SessionAuthenticationFilter.ATTR_SESSION_ID);
        UUID current = sessionId instanceof UUID u ? u : null;
        return authService.listSessions(user.getId(), current);
    }

    @DeleteMapping("/auth/sessions/{id}")
    public ResponseEntity<Void> revokeSession(@PathVariable UUID id) {
        authService.revokeSession(currentUser().getId(), id);
        return ResponseEntity.ok().build();
    }

    private AppUser currentUser() {
        var principal = TenantContextResolver.currentPrincipal();
        if (principal == null || principal.getUserId() == null) {
            throw ApiException.unauthorized("Not signed in");
        }
        return userRepository.findById(principal.getUserId())
            .orElseThrow(() -> ApiException.unauthorized("Not signed in"));
    }
}
