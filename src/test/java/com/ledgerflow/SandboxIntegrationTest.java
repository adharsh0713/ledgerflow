package com.ledgerflow;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.SandboxCleanupWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-visitor demo sandbox (V10) against real PostgreSQL: creation
 * seeds a live console, the sandbox is isolated from the default
 * tenant, the seeded demo/platform logins are dead, expiry rejects
 * the session and the purge deletes the tenant. Requires Docker;
 * runs on CI (never claim it passes without a run).
 *
 * <p>Each test uses its own X-Forwarded-For address: creation is
 * rate-limited per client IP and the limiter is shared across the
 * Spring context, so tests must not share a bucket.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SandboxIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow")
        .withInitScript("db/test-app-role.sql");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "ledgerflow_app");
        registry.add("spring.datasource.password", () -> "ledgerflow_app");
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired MockMvc mockMvc;
    @Autowired TenantRepository tenantRepository;
    @Autowired AppUserRepository userRepository;
    @Autowired SandboxCleanupWorker cleanupWorker;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    private record SandboxSession(jakarta.servlet.http.Cookie cookie, String csrf,
                                  UUID tenantId, String username) {}

    private SandboxSession createSandbox(String ip) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/demo/sandbox")
                .header("X-Forwarded-For", ip))
            .andExpect(status().isOk())
            .andExpect(cookie().exists("LF_SESSION"))
            .andReturn();
        String body = result.getResponse().getContentAsString();
        String setCookie = result.getResponse().getHeader("Set-Cookie");
        var cookie = new jakarta.servlet.http.Cookie("LF_SESSION",
            setCookie.split(";", 2)[0].substring("LF_SESSION=".length()));
        String csrf = com.jayway.jsonpath.JsonPath.read(body, "$.csrfToken");
        UUID tenantId = UUID.fromString(
            com.jayway.jsonpath.JsonPath.read(body, "$.currentTenantId"));
        String username = com.jayway.jsonpath.JsonPath.read(body, "$.me.username");
        return new SandboxSession(cookie, csrf, tenantId, username);
    }

    @Test
    void sandboxCreationSeedsLiveConsole() throws Exception {
        SandboxSession s = createSandbox("198.51.100.1");

        Tenant tenant = tenantRepository.findById(s.tenantId()).orElseThrow();
        assertTrue(tenant.isSandbox());
        assertTrue(tenant.getSlug().startsWith("sandbox-"));
        assertTrue(tenant.getExpiresAt().isAfter(Instant.now().plusSeconds(23 * 3600)),
            "sandbox TTL is 24 hours");
        assertNotEquals(TenantContextHolder.DEFAULT_TENANT_ID, s.tenantId());
        assertTrue(s.username().startsWith("sandbox-"));

        // Session works and is operations manager in the sandbox only.
        mockMvc.perform(get("/api/v1/me").cookie(s.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.platformRoles").isEmpty())
            .andExpect(jsonPath("$.memberships.length()").value(1))
            .andExpect(jsonPath("$.memberships[0].role").value("OPERATIONS_MANAGER"));

        // Seeded sample data: 3 merchants, 8 payments, 1 settlement,
        // 1 import, 2 open exceptions — console alive on first load.
        mockMvc.perform(get("/api/v1/merchants").cookie(s.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(3));
        mockMvc.perform(get("/api/v1/payments").cookie(s.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalElements").value(8));
        mockMvc.perform(get("/api/v1/overview/aggregates").cookie(s.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalPayments").value(8))
            .andExpect(jsonPath("$.settlementsCount").value(1))
            .andExpect(jsonPath("$.importsCount").value(1))
            .andExpect(jsonPath("$.openExceptions").value(2));

        // A write works with the issued CSRF token.
        mockMvc.perform(post("/api/v1/merchants").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantCode\":\"VISITOR-1\",\"name\":\"Visitor Merchant\"}"))
            .andExpect(status().isCreated());
    }

    @Test
    void sandboxIsIsolatedFromDefaultTenant() throws Exception {
        SandboxSession s = createSandbox("198.51.100.2");
        // Asking for the default tenant by header is a 404, not a leak.
        mockMvc.perform(get("/api/v1/merchants").cookie(s.cookie())
                .header("X-Tenant-Id", TenantContextHolder.DEFAULT_TENANT_ID.toString()))
            .andExpect(status().isNotFound());
        // Platform endpoints are forbidden: no platform role.
        mockMvc.perform(get("/api/v1/platform/tenants").cookie(s.cookie()))
            .andExpect(status().isForbidden());
    }

    @Test
    void seededDemoAndPlatformLoginsAreRejected() throws Exception {
        for (String user : new String[] {"operator", "auditor", "merchant", "platform"}) {
            mockMvc.perform(post("/api/v1/auth/login")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"emailOrUsername\":\"" + user
                        + "\",\"password\":\"" + user + "\"}"))
                .andExpect(status().isUnauthorized());
            String basic = "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + user).getBytes());
            mockMvc.perform(get("/api/v1/me").header("Authorization", basic))
                .andExpect(status().isUnauthorized());
            // Disabled in the DB, not just password-rejected.
            assertEquals("DISABLED",
                userRepository.findByUsername(user).orElseThrow().getStatus(),
                user + " must be DISABLED after V10");
        }
        Integer platformRoles = jdbc.queryForObject(
            "SELECT count(*) FROM platform_user_roles WHERE user_id ="
                + " '00000000-0000-0000-0000-000000000104'", Integer.class);
        assertEquals(0, platformRoles, "platform role row must be deleted by V10");
    }

    @Test
    void expiredSandboxSessionIsRejectedAndPurged() throws Exception {
        SandboxSession s = createSandbox("198.51.100.3");
        mockMvc.perform(get("/api/v1/me").cookie(s.cookie()))
            .andExpect(status().isOk());

        // Expire it: the session stops authenticating at once.
        Tenant tenant = tenantRepository.findById(s.tenantId()).orElseThrow();
        tenant.setExpiresAt(Instant.now().minusSeconds(60));
        tenantRepository.save(tenant);
        mockMvc.perform(get("/api/v1/me").cookie(s.cookie()))
            .andExpect(status().isUnauthorized());

        // Purge deletes tenant, data and the sandbox-only user.
        int purged = cleanupWorker.purgeExpired();
        assertTrue(purged >= 1);
        assertTrue(tenantRepository.findById(s.tenantId()).isEmpty());
        assertTrue(userRepository.findByUsername(s.username()).isEmpty());
        TenantContextHolder.set(s.tenantId());
        Integer merchants = jdbc.queryForObject(
            "SELECT count(*) FROM merchants WHERE tenant_id = ?",
            Integer.class, s.tenantId());
        assertEquals(0, merchants);
        Integer journal = jdbc.queryForObject(
            "SELECT count(*) FROM journal_entries WHERE tenant_id = ?",
            Integer.class, s.tenantId());
        assertEquals(0, journal, "expired sandbox journal rows are purged");
        // Audit trace survives (append-only by design).
        Integer audits = jdbc.queryForObject(
            "SELECT count(*) FROM audit_logs WHERE tenant_id = ?",
            Integer.class, s.tenantId());
        assertTrue(audits > 0, "audit rows survive the purge");
    }

    @Test
    void sandboxMerchantCapIsEnforced() throws Exception {
        SandboxSession s = createSandbox("198.51.100.4");
        // 3 seeded; create up to the 20 cap, then one more is a 409.
        for (int i = 4; i <= 20; i++) {
            mockMvc.perform(post("/api/v1/merchants").cookie(s.cookie())
                    .header("X-CSRF-Token", s.csrf())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"merchantCode\":\"CAP-" + i
                        + "\",\"name\":\"Cap Merchant " + i + "\"}"))
                .andExpect(status().isCreated());
        }
        mockMvc.perform(post("/api/v1/merchants").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantCode\":\"CAP-21\",\"name\":\"One Too Many\"}"))
            .andExpect(status().isConflict());
    }

    @Test
    void sandboxCreationIsRateLimitedPerIp() throws Exception {
        for (int i = 0; i < 5; i++) {
            createSandbox("198.51.100.5");
        }
        mockMvc.perform(post("/api/v1/demo/sandbox")
                .header("X-Forwarded-For", "198.51.100.5"))
            .andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        // A different address is unaffected.
        createSandbox("198.51.100.6");
    }

    @Test
    void sandboxFlagCannotBeFlippedOnRealTenant() {
        // The V10 trigger: a real tenant can never become a sandbox
        // (which would make its journal deletable after expiry).
        assertFalse(tenantRepository
            .findById(TenantContextHolder.DEFAULT_TENANT_ID).orElseThrow().isSandbox());
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () ->
            jdbc.update("UPDATE tenants SET is_sandbox = true,"
                + " expires_at = now() - interval '1 hour' WHERE id = ?",
                TenantContextHolder.DEFAULT_TENANT_ID));
    }

    @Test
    void sandboxSessionCannotCreateRealWorkspace() throws Exception {
        // LF-001: the sandbox visitor used to mint a persistent real
        // tenant and become TENANT_OWNER, escaping the demo bounds.
        SandboxSession s = createSandbox("198.51.100.10");
        String slug = "escape-" + UUID.randomUUID().toString().substring(0, 8);
        mockMvc.perform(post("/api/v1/tenants").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"slug\":\"" + slug + "\",\"name\":\"Escape\"}"))
            .andExpect(status().isForbidden());
        assertTrue(tenantRepository.findBySlug(slug).isEmpty(),
            "no persistent workspace may be created from a sandbox session");
    }

    @Test
    void deniedMakerCheckerActionPersistsAuditRow() throws Exception {
        // LF-004: self-approve is 403 AND leaves a DENIED audit row
        // (it used to roll back with the caller's transaction).
        SandboxSession s = createSandbox("198.51.100.11");
        MvcResult merchants = mockMvc.perform(get("/api/v1/merchants").cookie(s.cookie()))
            .andExpect(status().isOk()).andReturn();
        String merchantId = com.jayway.jsonpath.JsonPath.read(
            merchants.getResponse().getContentAsString(), "$.content[0].id");
        MvcResult proposed = mockMvc.perform(post("/api/v1/adjustments").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantId\":\"" + merchantId
                    + "\",\"amountPaise\":1000,\"direction\":\"CREDIT_MERCHANT\""
                    + ",\"reason\":\"audit regression\"}"))
            .andExpect(status().isCreated()).andReturn();
        String adjustmentId = com.jayway.jsonpath.JsonPath.read(
            proposed.getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/api/v1/adjustments/" + adjustmentId + "/approve")
                .cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"self approve\"}"))
            .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/tenants/" + s.tenantId()
                + "/audit-events?action=ADJUSTMENT_APPROVED&size=50").cookie(s.cookie()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.content[?(@.outcome == 'DENIED')]").isNotEmpty());
    }

    @Test
    void secureCookieAndHstsOnHttpsRequest() throws Exception {
        // LF-008: behind the TLS-terminating proxy the session cookie
        // carries Secure and responses carry HSTS.
        MvcResult result = mockMvc.perform(post("/api/v1/demo/sandbox")
                .secure(true)
                .header("X-Forwarded-For", "198.51.100.12")
                .header("X-Forwarded-Proto", "https"))
            .andExpect(status().isOk()).andReturn();
        String setCookie = result.getResponse().getHeader("Set-Cookie");
        assertTrue(setCookie != null && setCookie.contains("Secure"),
            "session cookie must be Secure on HTTPS, got: " + setCookie);
        String hsts = result.getResponse().getHeader("Strict-Transport-Security");
        assertTrue(hsts != null && hsts.contains("max-age="),
            "HSTS header must be present on HTTPS, got: " + hsts);
    }

    @Test
    void malformedInputIs400Not500() throws Exception {
        // LF-010: bogus enum filter, garbage UUID and malformed JSON
        // are client errors; unknown adjustment merchant is a 404.
        SandboxSession s = createSandbox("198.51.100.13");
        mockMvc.perform(get("/api/v1/payments?status=BOGUS").cookie(s.cookie()))
            .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/reconciliation/exceptions?status=BOGUS")
                .cookie(s.cookie()))
            .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/payments/not-a-uuid").cookie(s.cookie()))
            .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/merchants").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not json"))
            .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/adjustments").cookie(s.cookie())
                .header("X-CSRF-Token", s.csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantId\":\"" + UUID.randomUUID()
                    + "\",\"amountPaise\":1000,\"direction\":\"CREDIT_MERCHANT\""
                    + ",\"reason\":\"unknown merchant\"}"))
            .andExpect(status().isNotFound());
    }
}
