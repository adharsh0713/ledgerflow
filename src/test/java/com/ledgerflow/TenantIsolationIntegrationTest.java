package com.ledgerflow;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.Tenant;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.dto.Dtos.PayoutRequest;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.PasswordResetTokenRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.repository.UserSessionRepository;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.AuthService;
import com.ledgerflow.service.IdempotencyService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.OverviewService;
import com.ledgerflow.service.PayoutService;
import com.ledgerflow.service.ReconciliationService;
import com.ledgerflow.service.ReportingService;
import com.ledgerflow.service.SettlementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tenant isolation, authentication, membership, merchant-scope and audit
 * tests against REAL PostgreSQL via Testcontainers (SAAS §16).
 *
 * <p>Requires Docker. Run: {@code mvn test -Dtest=TenantIsolationIntegrationTest}
 * <p>NOT executed in the sandbox (no Docker there): authored in Phase 1,
 * execution deferred to the user's Windows Docker machine or CI (Phase 6).
 * Never treat these tests as passing until they have actually run.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TenantIsolationIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow")
        // App connects as a NOSUPERUSER NOBYPASSRLS role (see the init
        // script): the bootstrap user is a superuser and would bypass
        // RLS even with FORCE, so these tests would prove nothing.
        .withInitScript("db/test-app-role.sql");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "ledgerflow_app");
        registry.add("spring.datasource.password", () -> "ledgerflow_app");
        // Flyway migrates as the owner/bootstrap user.
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired MockMvc mockMvc;
    @Autowired MerchantService merchantService;
    @Autowired PaymentService paymentService;
    @Autowired AuthService authService;
    @Autowired ReportingService reportingService;
    @Autowired SettlementService settlementService;
    @Autowired PayoutService payoutService;
    @Autowired OverviewService overviewService;
    @Autowired ReconciliationService reconciliationService;
    @Autowired com.ledgerflow.service.TenantAdminService adminService;
    @Autowired TenantRepository tenantRepository;
    @Autowired TenantMembershipRepository membershipRepository;
    @Autowired AppUserRepository userRepository;
    @Autowired UserSessionRepository sessionRepository;
    @Autowired PasswordResetTokenRepository resetTokenRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    // ------------------------------------------------------------ helpers
    private LedgerFlowPrincipal principal(UUID userId, UUID tenantId, String role) {
        return LedgerFlowPrincipal.forUser(userId, "u-" + userId.toString().substring(0, 8),
            "u@example.com", "U", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(tenantId, "t", "T", role, "ACTIVE")));
    }

    private void authenticate(UUID userId, UUID tenantId, String role) {
        LedgerFlowPrincipal p = principal(userId, tenantId, role);
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
        TenantContextHolder.set(tenantId);
    }

    private UUID createTenant(String slug) {
        Tenant t = new Tenant();
        t.setSlug(slug);
        t.setName(slug);
        t.setStatus("ACTIVE");
        UUID id = tenantRepository.save(t).getId();
        // Mirror TenantAdminService.createTenant: every tenant gets its
        // own chart of accounts, or capture fails "account 1000 not found".
        TenantContextHolder.set(id);
        adminService.seedChartOfAccounts(id);
        return id;
    }

    private UUID createUserInTenant(UUID tenantId, String role) {
        AppUser u = new AppUser();
        u.setUsername("user-" + UUID.randomUUID().toString().substring(0, 8));
        u.setEmail(u.getUsername() + "@example.com");
        u.setPasswordHash(passwordEncoder.encode("password-123"));
        u = userRepository.save(u);
        TenantMembership m = new TenantMembership();
        m.setTenantId(tenantId);
        m.setUserId(u.getId());
        m.setRole(role);
        m.setStatus("ACTIVE");
        membershipRepository.save(m);
        return u.getId();
    }

    private UUID merchantIn(UUID tenantId, UUID userId, String role) {
        authenticate(userId, tenantId, role);
        return merchantService.create(new CreateMerchantRequest(
            "M-" + UUID.randomUUID().toString().substring(0, 8), "Merchant", null)).id();
    }

    private PaymentResponse capturedPayment(UUID tenantId, UUID userId, String role,
                                            UUID merchantId, String ref) {
        authenticate(userId, tenantId, role);
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(merchantId, ref, 10_000, "INR"), "k-" + ref).body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "ka-" + ref).body();
        return paymentService.capture(p.id(), new PaymentActionRequest(null, false), "kc-" + ref).body();
    }

    private PaymentResponse capturedPaymentAmount(UUID tenantId, UUID userId,
                                                  UUID merchantId, String ref, long amountPaise) {
        authenticate(userId, tenantId, "OPERATIONS_MANAGER");
        PaymentResponse p = paymentService.createPayment(
            new CreatePaymentRequest(merchantId, ref, amountPaise, "INR"), "k-" + ref).body();
        paymentService.authorize(p.id(), new PaymentActionRequest(null, false), "ka-" + ref).body();
        return paymentService.capture(p.id(), new PaymentActionRequest(null, false), "kc-" + ref).body();
    }

    // --------------------------------------------------------- DEMO-016/017
    @Test
    void tenantACannotReadTenantBRecords() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID tenantB = createTenant("tenant-b");
        UUID managerA = createUserInTenant(tenantA, "OPERATIONS_MANAGER");
        UUID managerB = createUserInTenant(tenantB, "OPERATIONS_MANAGER");
        UUID merchantB = merchantIn(tenantB, managerB, "OPERATIONS_MANAGER");
        PaymentResponse paymentB = capturedPayment(
            tenantB, managerB, "OPERATIONS_MANAGER", merchantB, "PAY-B-1");

        authenticate(managerA, tenantA, "OPERATIONS_MANAGER");
        ApiException ex = assertThrows(ApiException.class,
            () -> paymentService.getPayment(paymentB.id()));
        assertEquals(404, ex.getStatus().value());
        // Listing in A never contains B's payments either.
        var page = paymentService.listPayments(null, null,
            org.springframework.data.domain.PageRequest.of(0, 50));
        assertTrue(page.content().stream().noneMatch(p -> p.id().equals(paymentB.id())));
    }

    @Test
    void compositeForeignKeyRejectsCrossTenantPayment() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID tenantB = createTenant("tenant-b2");
        UUID managerB = createUserInTenant(tenantB, "OPERATIONS_MANAGER");
        UUID merchantB = merchantIn(tenantB, managerB, "OPERATIONS_MANAGER");
        // Raw insert: a payment row in tenant A referencing tenant B's merchant.
        // Pin tenant A so RLS WITH CHECK passes and the composite FK is
        // the thing that rejects the cross-tenant reference.
        TenantContextHolder.set(tenantA);
        assertThrows(Exception.class, () -> jdbc.update(
            "INSERT INTO payments (id, created_at, updated_at, tenant_id, merchant_id,"
                + " merchant_reference, amount_paise, currency, status, captured_paise,"
                + " refunded_paise, fee_paise, version)"
                + " VALUES (gen_random_uuid(), now(), now(), ?, ?, 'X-REF', 1000, 'INR',"
                + " 'CREATED', 0, 0, 0, 0)",
            tenantA, merchantB));
    }

    @Test
    void missingTenantContextReturnsNoRows() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID managerA = createUserInTenant(tenantA, "OPERATIONS_MANAGER");
        UUID merchantA = merchantIn(tenantA, managerA, "OPERATIONS_MANAGER");
        capturedPayment(tenantA, managerA, "OPERATIONS_MANAGER", merchantA, "PAY-CTX-1");
        // Explicit no-tenant context: RLS must return zero rows (fail closed).
        TenantContextHolder.setNoTenant();
        Integer count = jdbc.queryForObject(
            "SELECT count(*) FROM payments", Integer.class);
        assertEquals(0, count);
        // And back to tenant A on the (possibly reused) pooled connection.
        TenantContextHolder.set(tenantA);
        Integer countA = jdbc.queryForObject(
            "SELECT count(*) FROM payments WHERE tenant_id = ?", Integer.class, tenantA);
        assertTrue(countA >= 1);
    }

    @Test
    void pooledConnectionReuseDoesNotLeakTenantContext() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID tenantB = createTenant("tenant-b3");
        UUID managerA = createUserInTenant(tenantA, "OPERATIONS_MANAGER");
        UUID managerB = createUserInTenant(tenantB, "OPERATIONS_MANAGER");
        UUID merchantA = merchantIn(tenantA, managerA, "OPERATIONS_MANAGER");
        UUID merchantB = merchantIn(tenantB, managerB, "OPERATIONS_MANAGER");
        capturedPayment(tenantA, managerA, "OPERATIONS_MANAGER", merchantA, "PAY-POOL-A");
        capturedPayment(tenantB, managerB, "OPERATIONS_MANAGER", merchantB, "PAY-POOL-B");
        // Same JdbcTemplate (same pool) under tenant A sees only A's rows.
        TenantContextHolder.set(tenantA);
        List<String> refsA = jdbc.queryForList(
            "SELECT merchant_reference FROM payments", String.class);
        assertTrue(refsA.contains("PAY-POOL-A"));
        assertTrue(refsA.stream().noneMatch(r -> r.equals("PAY-POOL-B")));
        // Switch to B on the pool: only B's rows.
        TenantContextHolder.set(tenantB);
        List<String> refsB = jdbc.queryForList(
            "SELECT merchant_reference FROM payments", String.class);
        assertTrue(refsB.contains("PAY-POOL-B"));
        assertTrue(refsB.stream().noneMatch(r -> r.equals("PAY-POOL-A")));
    }

    // ------------------------------------------------------- merchant scope
    @Test
    void merchantViewerCannotReadUnassignedMerchant() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID managerA = createUserInTenant(tenantA, "OPERATIONS_MANAGER");
        UUID merchantA = merchantIn(tenantA, managerA, "OPERATIONS_MANAGER");
        UUID merchantOther = merchantIn(tenantA, managerA, "OPERATIONS_MANAGER");
        PaymentResponse paymentOther = capturedPayment(
            tenantA, managerA, "OPERATIONS_MANAGER", merchantOther, "PAY-SCOPE-1");
        UUID viewerId = createUserInTenant(tenantA, "MERCHANT_VIEWER");
        // Assign the viewer to merchantA only (direct access row).
        TenantMembership viewerMembership = membershipRepository
            .findByTenantIdAndUserId(tenantA, viewerId).orElseThrow();
        jdbc.update("INSERT INTO merchant_user_access (id, created_at, updated_at,"
                + " tenant_id, membership_id, merchant_id) VALUES"
                + " (gen_random_uuid(), now(), now(), ?, ?, ?)",
            tenantA, viewerMembership.getId(), merchantA);
        authenticate(viewerId, tenantA, "MERCHANT_VIEWER");
        ApiException ex = assertThrows(ApiException.class,
            () -> paymentService.getPayment(paymentOther.id()));
        assertEquals(404, ex.getStatus().value());
        var page = paymentService.listPayments(null, null,
            org.springframework.data.domain.PageRequest.of(0, 50));
        assertTrue(page.content().stream()
            .noneMatch(p -> p.merchantId().equals(merchantOther)));
    }

    // ------------------------------------------------------------- auth
    @Test
    void publicStaticAssetsAreReachableWithoutLogin() throws Exception {
        // /theme.js must be public like the other static assets, or the
        // dark-mode toggle is dead on the landing and login pages and
        // the persisted theme never applies before sign-in.
        for (String path : new String[] {"/", "/index.html", "/login.html",
                "/console.html", "/app.js", "/theme.js", "/styles.css",
                "/og-image.png", "/robots.txt"}) {
            mockMvc.perform(get(path)).andExpect(status().isOk());
        }
    }

    @Test
    void validLoginCreatesCookieSessionInvalidLoginIs401() throws Exception {
        // Own test user: the seeded demo accounts are disabled by V10
        // and must never authenticate (SandboxIntegrationTest proves
        // that); this test proves the login flow itself still works.
        UUID loginUser = createUserInTenant(
            TenantContextHolder.DEFAULT_TENANT_ID, "OPERATIONS_MANAGER");
        String username = userRepository.findById(loginUser).orElseThrow().getUsername();
        MvcResult ok = mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"emailOrUsername\":\"" + username
                    + "\",\"password\":\"password-123\"}"))
            .andExpect(status().isOk())
            .andExpect(cookie().exists("LF_SESSION"))
            .andReturn();
        String cookie = ok.getResponse().getHeader("Set-Cookie");
        // MockMvc does not parse a raw Cookie header into getCookies()
        // (a servlet container does), so pass a real Cookie object.
        jakarta.servlet.http.Cookie sessionCookie = new jakarta.servlet.http.Cookie(
            "LF_SESSION", cookie.split(";", 2)[0].substring("LF_SESSION=".length()));
        String csrf = com.jayway.jsonpath.JsonPath.read(
            ok.getResponse().getContentAsString(), "$.csrfToken");

        mockMvc.perform(get("/api/v1/me").cookie(sessionCookie))
            .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"emailOrUsername\":\"" + username
                    + "\",\"password\":\"wrong\"}"))
            .andExpect(status().isUnauthorized());

        // Logout revokes: the same cookie no longer authenticates.
        mockMvc.perform(post("/api/v1/auth/logout")
                .cookie(sessionCookie)
                .header("X-CSRF-Token", csrf))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/me").cookie(sessionCookie))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void resetTokenIsSingleUseAndExpires() {
        AppUser user = new AppUser();
        user.setUsername("reset-user");
        user.setEmail("reset@example.com");
        user.setPasswordHash(passwordEncoder.encode("old-password"));
        user = userRepository.save(user);
        com.ledgerflow.domain.PasswordResetToken token =
            new com.ledgerflow.domain.PasswordResetToken();
        token.setUserId(user.getId());
        token.setTokenHash(IdempotencyService.sha256Hex("raw-reset-token"));
        token.setExpiresAt(Instant.now().plusSeconds(3600));
        resetTokenRepository.save(token);

        authService.resetPassword("raw-reset-token", "new-password-123");
        assertThrows(ApiException.class,
            () -> authService.resetPassword("raw-reset-token", "another-password"));
        // Reset revoked all sessions: none remain usable.
        assertTrue(sessionRepository.findByUserIdAndRevokedFalse(user.getId()).isEmpty());

        com.ledgerflow.domain.PasswordResetToken expired =
            new com.ledgerflow.domain.PasswordResetToken();
        expired.setUserId(user.getId());
        expired.setTokenHash(IdempotencyService.sha256Hex("expired-token"));
        expired.setExpiresAt(Instant.now().minusSeconds(60));
        resetTokenRepository.save(expired);
        assertThrows(ApiException.class,
            () -> authService.resetPassword("expired-token", "new-password-123"));
    }

    // -------------------------------------------------------------- audit
    @Test
    void auditRowsAreImmutable() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID managerA = createUserInTenant(tenantA, "OPERATIONS_MANAGER");
        merchantIn(tenantA, managerA, "OPERATIONS_MANAGER");
        UUID auditId = jdbc.queryForObject(
            "SELECT id FROM audit_logs WHERE action = 'MERCHANT_CREATED' LIMIT 1", UUID.class);
        assertThrows(Exception.class, () -> jdbc.update(
            "UPDATE audit_logs SET details = 'tampered' WHERE id = ?", auditId));
        assertThrows(Exception.class, () -> jdbc.update(
            "DELETE FROM audit_logs WHERE id = ?", auditId));
    }

    @Test
    void roleChangeIsAudited() {
        UUID tenantA = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID owner = createUserInTenant(tenantA, "TENANT_OWNER");
        UUID target = createUserInTenant(tenantA, "OPERATIONS_OPERATOR");
        authenticate(owner, tenantA, "TENANT_OWNER");
        TenantMembership targetMembership = membershipRepository
            .findByTenantIdAndUserId(tenantA, target).orElseThrow();
        adminService.updateMember(tenantA, targetMembership.getId(), "AUDITOR", "ACTIVE");
        var events = reportingService.auditEvents(tenantA, "MEMBER_ROLE_CHANGED",
            org.springframework.data.domain.PageRequest.of(0, 50));
        assertTrue(events.content().stream()
            .anyMatch(e -> "MEMBER_ROLE_CHANGED".equals(e.action())));
    }

    @Test
    void platformCreateTenantWorksUnderNoTenantContext() {
        // Platform caller: no tenant context (GUC = ''). Tenant creation
        // writes RLS tables (ledger_accounts, audit_logs) for the NEW
        // tenant, so it must pin the GUC transaction-locally or the
        // WITH CHECK policy rejects the inserts under a NOBYPASSRLS role.
        SecurityContextHolder.clearContext();
        TenantContextHolder.setNoTenant();
        String slug = "created-" + UUID.randomUUID().toString().substring(0, 8);
        var created = adminService.createTenant(slug, "Created Workspace",
            "Asia/Kolkata", null);
        TenantContextHolder.set(created.id());
        Integer accounts = jdbc.queryForObject(
            "SELECT count(*) FROM ledger_accounts WHERE tenant_id = ?",
            Integer.class, created.id());
        assertEquals(4, accounts, "new tenant gets its chart of accounts");
        Integer audits = jdbc.queryForObject(
            "SELECT count(*) FROM audit_logs WHERE tenant_id = ? AND action = 'TENANT_CREATED'",
            Integer.class, created.id());
        assertEquals(1, audits);
    }

    // ------------------------------------- list/aggregates
    /**
     * Settlement/import lists + overview aggregates against real
     * PostgreSQL: ready-to-settle excludes the already-settled
     * payment, the ledger payable balance matches the hand-computed
     * credits minus debits, payout state is the latest attempt, and
     * a merchant viewer is scoped (and denied imports) exactly as on
     * the existing reads. Fresh tenant so the figures are exact.
     * Hand-computed: B captures 50000 (fee 1000, net 49000) and
     * settles; A captures 10000 (fee 200) then refunds 2500
     * (feeRefund 50), netPayable 10000-200-(2500-50)=7350, ready;
     * C captures 20000 (net 19600), ready; D is authorised and
     * voided. Payable balance: M1 49000-49000+9800-2450=7350,
     * M2 19600, tenant 26950.
     */
    @Test
    void phase3ListsAndAggregatesAreScopedAndExact() {
        UUID tenant = createTenant("phase3-" + UUID.randomUUID().toString().substring(0, 8));
        TenantContextHolder.set(tenant);
        adminService.seedChartOfAccounts(tenant);
        UUID manager = createUserInTenant(tenant, "OPERATIONS_MANAGER");
        UUID merchant1 = merchantIn(tenant, manager, "OPERATIONS_MANAGER");
        UUID merchant2 = merchantIn(tenant, manager, "OPERATIONS_MANAGER");

        // B: captured and settled (wide period so the cutoff includes it).
        capturedPaymentAmount(tenant, manager, merchant1, "PAY-P3-B", 50_000);
        authenticate(manager, tenant, "OPERATIONS_MANAGER");
        var batch = settlementService.createSettlement(new CreateSettlementRequest(
            merchant1, java.time.LocalDate.of(2020, 1, 1),
            java.time.LocalDate.of(2099, 12, 31), null), "k-p3-settle").body();
        assertEquals(49000, batch.netPayablePaise());
        // One failed payout attempt: latest status FAILED, count 1.
        payoutService.createPayoutAttempt(batch.id(), new PayoutRequest(true), "k-p3-payout");

        // A: captured then partly refunded, after the settlement.
        PaymentResponse a = capturedPayment(
            tenant, manager, "OPERATIONS_MANAGER", merchant1, "PAY-P3-A");
        authenticate(manager, tenant, "OPERATIONS_MANAGER");
        paymentService.refund(a.id(), new PaymentActionRequest(2500L, false), "k-p3-refund");
        // C: captured on merchant 2. D: authorised then voided.
        capturedPaymentAmount(tenant, manager, merchant2, "PAY-P3-C", 20_000);
        authenticate(manager, tenant, "OPERATIONS_MANAGER");
        PaymentResponse d = paymentService.createPayment(
            new CreatePaymentRequest(merchant2, "PAY-P3-D", 7000, "INR"), "k-p3-d").body();
        paymentService.authorize(d.id(), new PaymentActionRequest(null, false), "ka-p3-d");
        paymentService.voidPayment(d.id(), "kv-p3-d");

        // One tenant-level import with a single unmatched row dated
        // far outside every capture window: 1 OPEN exception with no
        // payment, importsCount 1.
        String csv = "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "S1,PAY-P3-UNKNOWN,1000,INR,2020-01-01\n";
        reconciliationService.importStatement(
            csv.getBytes(java.nio.charset.StandardCharsets.UTF_8), "p3.csv", "operator");

        authenticate(manager, tenant, "OPERATIONS_MANAGER");
        var agg = overviewService.aggregates(null);
        assertEquals(4, agg.totalPayments());
        assertEquals(0, agg.authorizedCount());
        assertEquals(2, agg.capturedCount());          // B (settled) + C
        assertEquals(1, agg.partiallyRefundedCount()); // A
        assertEquals(0, agg.refundedCount());
        assertEquals(1, agg.voidedCount());            // D
        assertEquals(2, agg.readyToSettleCount());     // A + C, B excluded
        assertEquals(7350 + 19600, agg.readyToSettleNetPayablePaise());
        assertEquals(26950, agg.merchantPayableBalancePaise());
        assertEquals(1, agg.settlementsCount());
        assertEquals(49000, agg.settlementsCompletedNetPaise());
        assertEquals(1, agg.openExceptions());
        assertEquals(1, agg.importsCount());
        assertEquals("INR", agg.currency());

        var aggM1 = overviewService.aggregates(merchant1);
        assertEquals(2, aggM1.totalPayments());
        assertEquals(1, aggM1.readyToSettleCount());
        assertEquals(7350, aggM1.readyToSettleNetPayablePaise());
        assertEquals(7350, aggM1.merchantPayableBalancePaise());
        assertEquals(0, aggM1.openExceptions(),
            "payment-less exceptions are not attributable to a merchant");

        var settlements = settlementService.listSettlements(null, null, null, 20);
        assertEquals(1, settlements.content().size());
        assertEquals(batch.id(), settlements.content().get(0).id());
        assertEquals("FAILED", settlements.content().get(0).payoutStatus());
        assertEquals(1, settlements.content().get(0).payoutAttemptCount());
        assertEquals(0, settlementService
            .listSettlements(merchant2, null, null, 20).content().size());
        assertEquals(1, reconciliationService.listImports(null, null, 20).content().size());
        assertEquals(0, reconciliationService
            .listImports("FAILED", null, 20).content().size());

        // Merchant viewer assigned to merchant 1 only.
        UUID viewer = createUserInTenant(tenant, "MERCHANT_VIEWER");
        TenantMembership viewerMembership = membershipRepository
            .findByTenantIdAndUserId(tenant, viewer).orElseThrow();
        TenantContextHolder.set(tenant);
        jdbc.update("INSERT INTO merchant_user_access (id, created_at, updated_at,"
                + " tenant_id, membership_id, merchant_id) VALUES"
                + " (gen_random_uuid(), now(), now(), ?, ?, ?)",
            tenant, viewerMembership.getId(), merchant1);
        authenticate(viewer, tenant, "MERCHANT_VIEWER");
        var aggViewer = overviewService.aggregates(null);
        assertEquals(2, aggViewer.totalPayments());
        assertEquals(7350, aggViewer.merchantPayableBalancePaise());
        assertEquals(0, aggViewer.openExceptions());
        assertEquals(0, aggViewer.importsCount());
        assertEquals(1, settlementService.listSettlements(null, null, null, 20)
            .content().size());
        ApiException unassigned = assertThrows(ApiException.class,
            () -> settlementService.listSettlements(merchant2, null, null, 20));
        assertEquals(404, unassigned.getStatus().value());
        ApiException importsDenied = assertThrows(ApiException.class,
            () -> reconciliationService.listImports(null, null, 20));
        assertEquals(403, importsDenied.getStatus().value());
    }
}
