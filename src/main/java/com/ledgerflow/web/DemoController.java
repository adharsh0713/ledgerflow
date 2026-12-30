package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.LoginResponse;
import com.ledgerflow.service.AuthService;
import com.ledgerflow.service.SandboxService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Per-visitor demo sandbox (V10). The only public write endpoint
 * besides login/forgot/reset/invitation-accept: it creates a fresh
 * sandbox tenant seeded with sample data and signs the visitor into
 * it with the same LF_SESSION cookie + CSRF token a login returns.
 * There are no demo credentials to share — the sandbox operator's
 * password is random and never leaves the server.
 *
 * <p>Pre-auth like login, so SecurityConfig permits POST on this
 * path only and CsrfCheckFilter exempts it (no session exists yet to
 * bind a token to). Abuse bounds live in SandboxService /
 * SandboxLimits: per-IP creation rate limit (429), 24 h TTL with
 * purge, and row caps inside the sandbox.
 */
@RestController
@RequestMapping("/api/v1")
public class DemoController {

    private final SandboxService sandboxService;

    public DemoController(SandboxService sandboxService) {
        this.sandboxService = sandboxService;
    }

    @PostMapping("/demo/sandbox")
    public ResponseEntity<LoginResponse> createSandbox(HttpServletRequest httpReq) {
        AuthService.LoginResult result = sandboxService.createSandbox(httpReq);
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, AuthService.sessionCookie(
                result.rawSessionToken(), result.secureCookie(), false).toString())
            .body(result.response());
    }
}
