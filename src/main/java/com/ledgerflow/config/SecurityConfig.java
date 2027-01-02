package com.ledgerflow.config;

import com.ledgerflow.security.ApiCredentialAuthenticationFilter;
import com.ledgerflow.security.BasicAuthFailureAuditEntryPoint;
import com.ledgerflow.security.CsrfCheckFilter;
import com.ledgerflow.security.JsonRequestBodySizeFilter;
import com.ledgerflow.security.SessionAuthenticationFilter;
import com.ledgerflow.security.TenantContextFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * Authentication (SaaS-3). Three mechanisms, in filter order:
 *
 * <ol>
 *   <li>Cookie session (browser console): HttpOnly SameSite cookie, server
 *       side session row, CSRF token required for mutations.</li>
 *   <li>Merchant-scoped API credential: HTTP Basic with an {@code ak_}
 *       username (SAAS §3.4).</li>
 *   <li>HTTP Basic with DB-backed user credentials — KEPT for API clients.
 *       API clients call the live API with HTTP Basic DB credentials;
 *       removing Basic would break them. Basic is
 *       for API use; the browser console uses cookie sessions and never
 *       stores credentials in sessionStorage any more.</li>
 * </ol>
 *
 * Sessions are server-side rows, not HttpSession, so the policy stays
 * STATELESS. There are no demo logins: V10 disabled the seeded demo
 * accounts, and the demo is a per-visitor sandbox tenant created by
 * POST /api/v1/demo/sandbox (see SandboxService, docs/SECURITY.md).
 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            JsonRequestBodySizeFilter jsonBodySizeFilter,
            SessionAuthenticationFilter sessionFilter,
            ApiCredentialAuthenticationFilter apiCredentialFilter,
            TenantContextFilter tenantContextFilter,
            CsrfCheckFilter csrfCheckFilter,
            BasicAuthFailureAuditEntryPoint basicAuthFailureAuditEntryPoint) throws Exception {
        http
            // LF-008: explicit HSTS (1 year, subdomains). The header
            // writer only emits it on secure requests, which the
            // forwarded-headers strategy now reports correctly behind
            // the TLS-terminating proxy.
            .headers(h -> h
                .httpStrictTransportSecurity(hsts -> hsts
                    .includeSubDomains(true)
                    .maxAgeInSeconds(31_536_000))
                // LF-011 defence-in-depth headers. Inline script/style
                // are the pre-paint theme snippet and inline styles;
                // external origins are limited to Google Fonts.
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; script-src 'self' 'unsafe-inline'; "
                    + "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; "
                    + "font-src 'self' https://fonts.gstatic.com; "
                    + "img-src 'self' data:; connect-src 'self'; "
                    + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'; "
                    + "form-action 'self'"))
                .referrerPolicy(r -> r.policy(
                    org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                .permissionsPolicyHeader(pp -> pp.policy(
                    "camera=(), microphone=(), geolocation=(), payment=()")))
            .cors(c -> c.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable) // custom CsrfCheckFilter for cookie sessions
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .requestMatchers("/actuator/health").permitAll()
                .requestMatchers("/", "/index.html", "/login.html", "/console.html",
                    "/app.js", "/theme.js", "/styles.css", "/favicon.ico",
                    "/og-image.png", "/robots.txt", "/privacy.html", "/terms.html").permitAll()
                .requestMatchers("/api/v1/auth/login", "/api/v1/auth/forgot-password",
                    "/api/v1/auth/reset-password").permitAll()
                // Per-visitor demo sandbox (V10): pre-auth like login.
                // POST only — no other method on this path is public.
                .requestMatchers(HttpMethod.POST, "/api/v1/demo/sandbox").permitAll()
                // MFA challenge endpoints: the caller
                // holds no session yet, so the challenge token itself is
                // the credential. Enrol/verify with a session are still
                // CSRF-checked; without a session or a valid challenge
                // token the service layer rejects with 401.
                .requestMatchers("/api/v1/auth/mfa/challenge", "/api/v1/auth/mfa/recover",
                    "/api/v1/auth/mfa/enroll", "/api/v1/auth/mfa/verify").permitAll()
                .requestMatchers("/api/v1/invitations/*/accept").permitAll()
                .requestMatchers("/api/v1/**").authenticated()
                .anyRequest().denyAll())
            .httpBasic(b -> b.authenticationEntryPoint(basicAuthFailureAuditEntryPoint))
            // first among the application's own
            // filters, before any auth work, so an oversized JSON
            // body fails fast with 413.
            .addFilterBefore(jsonBodySizeFilter, BasicAuthenticationFilter.class)
            .addFilterBefore(apiCredentialFilter, BasicAuthenticationFilter.class)
            .addFilterBefore(sessionFilter, BasicAuthenticationFilter.class)
            .addFilterAfter(tenantContextFilter, BasicAuthenticationFilter.class)
            .addFilterAfter(csrfCheckFilter, TenantContextFilter.class);
        return http.build();
    }

    /**
     * CORS restricted to the live site origin and local development.
     * No credentials: the console is same-origin, and non-browser API
     * clients (HTTP Basic) are unaffected by CORS.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of("https://ledgerflow.antideploy.app",
            "http://localhost:8080", "http://127.0.0.1:8080"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type",
            "Idempotency-Key", "X-CSRF-Token", "X-Tenant-Id"));
        config.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/v1/**", config);
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
