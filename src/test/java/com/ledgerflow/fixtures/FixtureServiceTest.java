package com.ledgerflow.fixtures;

import com.ledgerflow.dto.AuthDtos.TenantResponse;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.MerchantResponse;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.service.CommandResult;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.PayoutService;
import com.ledgerflow.service.ReconciliationService;
import com.ledgerflow.service.SettlementService;
import com.ledgerflow.service.TenantAdminService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.Environment;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Orchestration of the generator without a database (Phase 4).
 * The services are mocked, so this verifies the wiring the unit tests
 * cannot see: plan → service calls in the right order, oracle comparison
 * of settlement/statement results, manifest contents, and the replay path.
 * It does NOT verify the services themselves — that is the job of the
 * (Testcontainers) FixtureIntegrationTest and the live run.
 */
class FixtureServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path tempDir;

    private FixtureService serviceWithMocks(long settlementNet) {
        TenantAdminService tenantAdmin = mock(TenantAdminService.class);
        MerchantService merchants = mock(MerchantService.class);
        PaymentService payments = mock(PaymentService.class);
        SettlementService settlements = mock(SettlementService.class);
        PayoutService payouts = mock(PayoutService.class);
        ReconciliationService recon = mock(ReconciliationService.class);
        LedgerService ledger = mock(LedgerService.class);
        TenantRepository tenantRepo = mock(TenantRepository.class);
        MerchantRepository merchantRepo = mock(MerchantRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        Environment env = mock(Environment.class);
        when(env.getProperty("spring.datasource.url"))
            .thenReturn("jdbc:postgresql://localhost:5432/ledgerflow_fixtures");

        UUID tenantId = UUID.fromString("00000000-0000-0000-0000-000000000101");
        UUID merchantId = UUID.fromString("00000000-0000-0000-0000-000000000102");
        when(tenantRepo.findBySlug("fx-smoke-default")).thenReturn(Optional.empty());
        when(tenantAdmin.createTenant(eq("fx-smoke-default"), anyString(), anyString(), anyString()))
            .thenReturn(new TenantResponse(tenantId, "fx-smoke-default", "Smoke Test Tenant",
                "ACTIVE", "Asia/Kolkata", "fixtures@ledgerflow.example", 500_000L, NOW));
        when(users.findByUsername("operator")).thenReturn(Optional.empty());
        when(merchantRepo.findByTenantIdAndMerchantCode(tenantId, "SMOKE-RETAIL"))
            .thenReturn(Optional.empty());
        when(merchants.create(any(CreateMerchantRequest.class)))
            .thenReturn(new MerchantResponse(merchantId, "SMOKE-RETAIL", "Smoke Retail",
                "ops@smoke.example", "ACTIVE", NOW));
        when(paymentRepo.findByTenantIdAndMerchantIdAndMerchantReference(
            eq(tenantId), eq(merchantId), anyString())).thenReturn(Optional.empty());
        when(payments.createPayment(any(CreatePaymentRequest.class), anyString()))
            .thenAnswer(inv -> {
                CreatePaymentRequest req = inv.getArgument(0);
                return CommandResult.created(new PaymentResponse(UUID.randomUUID(), merchantId,
                    req.merchantReference(), req.amountPaise(), "INR", "CREATED",
                    0, 0, 0, 0, 0, null, null, null, NOW));
            });
        when(payments.authorize(any(UUID.class), any(), anyString()))
            .thenAnswer(inv -> CommandResult.ok(new PaymentResponse(inv.getArgument(0), merchantId,
                "ref", 0, "INR", "AUTHORIZED", 0, 0, 0, 0, 0, NOW, null, null, NOW)));
        when(payments.capture(any(UUID.class), any(), anyString()))
            .thenAnswer(inv -> CommandResult.ok(new PaymentResponse(inv.getArgument(0), merchantId,
                "ref", 0, "INR", "CAPTURED", 0, 0, 0, 0, 0, NOW, NOW, null, NOW)));
        when(recon.importStatement(any(byte[].class), anyString(), anyString()))
            .thenReturn(new ReconciliationImportResponse(UUID.randomUUID(), "statement-clean.csv",
                "hash", "COMPLETED", 3, 3, 0, false, NOW, 3, 0));
        when(settlements.createSettlement(any(CreateSettlementRequest.class), anyString()))
            .thenReturn(CommandResult.created(new SettlementResponse(UUID.randomUUID(),
                "STL-2026-11-30-ABCDEF12", merchantId,
                LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 7), "COMPLETED",
                85_000, 1_700, 0, settlementNet, 3, List.of(),
                Instant.parse("2026-12-07T18:29:59Z"), "Asia/Kolkata",
                "PERIOD_END_23_59_59_ASIA_KOLKATA", NOW)));
        when(ledger.findUnbalancedEntryRefs()).thenReturn(List.of());
        when(paymentRepo.findByTenantIdAndMerchantId(eq(tenantId), eq(merchantId),
            eq(PageRequest.of(0, 1))))
            .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 1), 3));

        return new FixtureService(tenantAdmin, merchants, payments, settlements, payouts, recon,
            ledger, tenantRepo, merchantRepo, paymentRepo, batchRepo, users, memberships, env, CLOCK);
    }

    @Test
    void smokeRunDrivesServicesAndWritesGoldenManifest() throws Exception {
        FixtureService service = serviceWithMocks(83_300);
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{
            "fixtures", "--profile", "smoke", "--seed", "42",
            "--reference-date", "2026-12-07",
            "--out", tempDir.resolve("smoke.json").toString()});
        FixtureManifest manifest = service.generate(args);

        assertEquals("smoke", manifest.profile());
        assertEquals(85_000, manifest.totals().capturedGrossPaise());
        assertEquals(1_700, manifest.totals().feePaise());
        assertEquals(83_300, manifest.totals().netPayablePaise());
        assertEquals(3, manifest.totals().payments());
        assertTrue(manifest.verification().ledgerBalanced());
        assertTrue(manifest.verification().settlementsMatchOracle());
        assertTrue(manifest.verification().statementsMatchOracle());
        assertEquals(3, manifest.verification().paymentsFoundInDb());
        FixtureManifest.MerchantManifest merchant = manifest.tenants().get(0).merchants().get(0);
        assertEquals(83_300, merchant.settlement().netPayablePaise());
        assertEquals(3, merchant.statements().get(0).matchedCount());
        assertTrue(Files.exists(tempDir.resolve("smoke.json")));
        String json = Files.readString(tempDir.resolve("smoke.json"));
        assertTrue(json.contains("\"generatorVersion\" : \"1\""));
        assertTrue(json.contains("83300"));
    }

    @Test
    void oracleMismatchFailsTheRunInsteadOfBlessingWrongNumbers() {
        // Settlement mock returns net 83301: 1 paise off the oracle's 83300.
        FixtureService service = serviceWithMocks(83_301);
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{
            "fixtures", "--profile", "smoke", "--seed", "42",
            "--reference-date", "2026-12-07",
            "--out", tempDir.resolve("smoke-wrong.json").toString()});
        IllegalStateException thrown =
            assertThrows(IllegalStateException.class, () -> service.generate(args));
        assertTrue(thrown.getMessage().contains("golden checks"));
        assertThrows(IllegalStateException.class,
            () -> FixtureService.requireNotHosted(
                "jdbc:postgresql://ep-xxx-pooler.neon.tech/ledgerflow?sslmode=require"));
    }

    @Test
    void replaySkipsExistingPayments() throws Exception {
        TenantAdminService tenantAdmin = mock(TenantAdminService.class);
        MerchantService merchants = mock(MerchantService.class);
        PaymentService payments = mock(PaymentService.class);
        SettlementService settlements = mock(SettlementService.class);
        PayoutService payouts = mock(PayoutService.class);
        ReconciliationService recon = mock(ReconciliationService.class);
        LedgerService ledger = mock(LedgerService.class);
        TenantRepository tenantRepo = mock(TenantRepository.class);
        MerchantRepository merchantRepo = mock(MerchantRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        AppUserRepository users = mock(AppUserRepository.class);
        TenantMembershipRepository memberships = mock(TenantMembershipRepository.class);
        Environment env = mock(Environment.class);
        when(env.getProperty("spring.datasource.url"))
            .thenReturn("jdbc:postgresql://localhost:5432/ledgerflow_fixtures");
        UUID tenantId = UUID.fromString("00000000-0000-0000-0000-000000000101");
        UUID merchantId = UUID.fromString("00000000-0000-0000-0000-000000000102");
        when(tenantRepo.findBySlug("fx-smoke-default")).thenReturn(Optional.empty());
        when(tenantAdmin.createTenant(eq("fx-smoke-default"), anyString(), anyString(), anyString()))
            .thenReturn(new TenantResponse(tenantId, "fx-smoke-default", "Smoke Test Tenant",
                "ACTIVE", "Asia/Kolkata", "fixtures@ledgerflow.example", 500_000L, NOW));
        when(users.findByUsername("operator")).thenReturn(Optional.empty());
        when(merchantRepo.findByTenantIdAndMerchantCode(tenantId, "SMOKE-RETAIL"))
            .thenReturn(Optional.empty());
        when(merchants.create(any(CreateMerchantRequest.class)))
            .thenReturn(new MerchantResponse(merchantId, "SMOKE-RETAIL", "Smoke Retail",
                "ops@smoke.example", "ACTIVE", NOW));
        // Every payment already exists: the generator must not call create.
        when(paymentRepo.findByTenantIdAndMerchantIdAndMerchantReference(
            eq(tenantId), eq(merchantId), anyString()))
            .thenReturn(Optional.of(mock(com.ledgerflow.domain.Payment.class)));
        when(recon.importStatement(any(byte[].class), anyString(), anyString()))
            .thenReturn(new ReconciliationImportResponse(UUID.randomUUID(), "statement-clean.csv",
                "hash", "COMPLETED", 3, 3, 0, true, NOW, 3, 0));
        when(settlements.createSettlement(any(CreateSettlementRequest.class), anyString()))
            .thenThrow(new RuntimeException("conflict"));
        when(batchRepo.findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(eq(tenantId),
            eq(merchantId), eq(LocalDate.of(2026, 11, 30)), eq(LocalDate.of(2026, 12, 7))))
            .thenReturn(Optional.empty());
        when(ledger.findUnbalancedEntryRefs()).thenReturn(List.of());
        when(paymentRepo.findByTenantIdAndMerchantId(eq(tenantId), eq(merchantId),
            eq(PageRequest.of(0, 1))))
            .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 1), 3));
        FixtureService service = new FixtureService(tenantAdmin, merchants, payments, settlements,
            payouts, recon, ledger, tenantRepo, merchantRepo, paymentRepo, batchRepo, users,
            memberships, env, CLOCK);
        FixtureCliArgs args = FixtureCliArgs.parse(new String[]{
            "fixtures", "--profile", "smoke", "--seed", "42",
            "--reference-date", "2026-12-07",
            "--out", tempDir.resolve("smoke-replay.json").toString()});
        // Settlement replay with no existing batch rethrows the original error.
        assertThrows(RuntimeException.class, () -> service.generate(args));
        verify(payments, never()).createPayment(any(), anyString());
        verify(payments, never()).authorize(any(), any(), anyString());
        verify(payments, never()).capture(any(), any(), anyString());
        verify(payments, times(0)).refund(any(), any(), anyString());
    }
}
