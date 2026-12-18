package com.ledgerflow.web;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.dto.AuthDtos.ForgotPasswordRequest;
import com.ledgerflow.dto.AuthDtos.LoginRequest;
import com.ledgerflow.dto.AuthDtos.LoginResponse;
import com.ledgerflow.dto.AuthDtos.MeResponse;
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
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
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
    private final AppUserRepository userRepository;
    private final UserSessionRepository sessionRepository;

    public AuthController(AuthService authService, AppUserRepository userRepository,
                          UserSessionRepository sessionRepository) {
        this.authService = authService;
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
    }

    @PostMapping("/auth/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest req,
                                               HttpServletRequest httpReq) {
        AuthService.LoginResult result = authService.login(
            req.emailOrUsername(), req.password(), httpReq);
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                result.rawSessionToken(), result.secureCookie(), false).toString())
            .body(result.response());
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(HttpServletRequest httpReq) {
        authService.logoutCurrent(httpReq);
        boolean secure = httpReq.isSecure();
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
