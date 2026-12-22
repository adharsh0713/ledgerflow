package com.ledgerflow.fixtures;

import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fixture generator end-to-end against REAL PostgreSQL via Testcontainers.
 * Requires Docker. Run: mvn test -Dtest=FixtureIntegrationTest
 * (unit tests run without Docker.)
 *
 * Golden assertions are hand-written literals (see FixtureOracleTest):
 * the smoke merchant's three payments total gross 85000, fee 1700,
 * settlement net 83300; the clean statement matches 3/3 with 0 exceptions.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class FixtureIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired FixtureService fixtureService;
    @Autowired FixtureResetService resetService;
    @Autowired TenantRepository tenantRepository;
    @Autowired PaymentRepository paymentRepository;
    @Autowired PaymentService paymentService;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void smokeProfileGeneratesGoldenDataAndIsIdempotent() throws Exception {
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{
            "fixtures", "--profile", "smoke", "--seed", "42",
            "--out", "target/fixture-manifests/smoke-seed-42.json"});
        FixtureManifest first = fixtureService.generate(args);
        assertEquals("smoke", first.profile());
        assertEquals(42L, first.seed());
        assertEquals(1, first.tenants().size());
        assertEquals("fx-smoke-default", first.tenants().get(0).slug());
        FixtureManifest.MerchantManifest merchant = first.tenants().get(0).merchants().get(0);
        assertEquals("SMOKE-RETAIL", merchant.code());
        assertEquals(3, merchant.paymentsCreated());
        assertEquals(85_000, merchant.capturedGrossPaise());
        assertEquals(1_700, merchant.feePaise());
        assertEquals(83_300, merchant.netPayablePaise());
        assertEquals(83_300, merchant.settlement().netPayablePaise());
        assertEquals(3, merchant.settlement().itemCount());
        assertEquals(1, merchant.statements().size());
        assertEquals(3, merchant.statements().get(0).matchedCount());
        assertEquals(0, merchant.statements().get(0).exceptionCount());
        assertTrue(first.verification().ledgerBalanced());
        assertTrue(first.verification().settlementsMatchOracle());
        assertTrue(first.verification().statementsMatchOracle());
        assertEquals(3, first.verification().paymentsFoundInDb());

        // Second run with the same namespace replays instead of colliding.
        FixtureManifest second = fixtureService.generate(args);
        assertTrue(second.replayed());
        assertEquals(85_000, second.totals().capturedGrossPaise());
        assertEquals(83_300, second.totals().netPayablePaise());

        // Reset removes the fixture tenant; the manifest file survives.
        UUID fixtureTenant = tenantRepository.findBySlug("fx-smoke-default")
            .orElseThrow().getId();
        assertEquals(1, resetService.reset("smoke").size());
        assertTrue(tenantRepository.findBySlug("fx-smoke-default").isEmpty());
        assertTrue(Path.of("target/fixture-manifests/smoke-seed-42.json").toFile().exists());
        // No tenant-owned rows survive (holder pinned so RLS cannot
        // hide leftovers), journal triggers are re-enabled, and a
        // second reset is a no-op.
        TenantContextHolder.set(fixtureTenant);
        try {
            for (String table : java.util.List.of("payments", "journal_entries",
                    "journal_entry_lines", "settlement_batches", "merchants")) {
                Integer left = jdbc.queryForObject(
                    "SELECT count(*) FROM " + table + " WHERE tenant_id = ?",
                    Integer.class, fixtureTenant);
                assertEquals(0, left, table + " rows survive reset");
            }
        } finally {
            TenantContextHolder.clear();
        }
        Integer enabled = jdbc.queryForObject(
            "SELECT count(*) FROM pg_trigger WHERE tgname IN"
                + " ('trg_journal_entries_immutable',"
                + "  'trg_journal_entry_lines_immutable') AND tgenabled = 'O'",
            Integer.class);
        assertEquals(2, enabled, "journal immutability triggers re-enabled");
        assertEquals(0, resetService.reset("smoke").size());
    }

    @Test
    void securityProfileKeepsSimilarTenantsIsolated() throws Exception {
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{
            "fixtures", "--profile", "security", "--seed", "42",
            "--out", "target/fixture-manifests/security-seed-42.json"});
        FixtureManifest manifest = fixtureService.generate(args);
        assertEquals(2, manifest.tenants().size());
        UUID tenantA = tenantRepository.findBySlug("fx-security-acme-corp").orElseThrow().getId();
        UUID tenantB = tenantRepository.findBySlug("fx-security-acme-corp-2").orElseThrow().getId();
        // Same external reference, different amounts, different tenants.
        UUID paymentInB = paymentRepository
            .findByTenantIdAndMerchantReferenceAndStatusIn(tenantB, "PAY-SEC-001",
                java.util.List.of(com.ledgerflow.domain.PaymentStatus.CAPTURED))
            .get(0).getId();
        // From tenant A the tenant-B payment must not exist (DEMO-016: 404, no disclosure).
        TenantContextHolder.set(tenantA);
        try {
            assertThrows(ApiException.class, () -> paymentService.getPayment(paymentInB));
        } finally {
            TenantContextHolder.clear();
        }
        assertEquals(2, resetService.reset("security").size());
        assertTrue(tenantRepository.findBySlug("fx-security-acme-corp").isEmpty());
    }
}
