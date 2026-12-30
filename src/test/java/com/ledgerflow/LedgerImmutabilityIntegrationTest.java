package com.ledgerflow;

import com.ledgerflow.domain.AppUser;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ledger immutability at the database level (Phase 5, V8, matrix "Ledger
 * integrity"). A posted journal entry or line cannot be UPDATED or
 * DELETEd even by a SQL client holding the runtime credential: the V8
 * triggers {@code trg_journal_entries_immutable} /
 * {@code trg_journal_entry_lines_immutable} raise. Corrections are made
 * only with a reversing entry.
 *
 * <p>Requires Docker. Run: {@code mvn test -Dtest=LedgerImmutabilityIntegrationTest}
 * <p>NOT executed in the development environment (no Docker there): the same behaviour
 * was verified with psql against the local scratch database instead
 * (see docs/FIX_PROGRAM_PROGRESS.md Phase 5). Execution deferred to
 * the user's Windows Docker machine or CI (Phase 6). Never treat these
 * tests as passing until they have actually run.
 */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class LedgerImmutabilityIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")
        .withDatabaseName("ledgerflow")
        .withUsername("ledgerflow")
        .withPassword("ledgerflow");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired MerchantService merchantService;
    @Autowired PaymentService paymentService;
    @Autowired AppUserRepository userRepository;
    @Autowired TenantMembershipRepository membershipRepository;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    private UUID capturedPaymentWithJournal() {
        UUID tenantId = TenantContextHolder.DEFAULT_TENANT_ID;
        // Own test user + membership: AuthorizationService checks the
        // membership in the database, so a fabricated principal with a
        // random user id is correctly Forbidden, and the seeded demo
        // operator's membership is DISABLED by V10. Unique
        // codes/refs/keys per call: the three tests share one database.
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        AppUser user = new AppUser();
        user.setUsername("imm-" + suffix);
        user.setEmail("imm-" + suffix + "@example.com");
        user.setPasswordHash("hash");
        user = userRepository.save(user);
        TenantMembership membership = new TenantMembership();
        membership.setTenantId(tenantId);
        membership.setUserId(user.getId());
        membership.setRole("OPERATIONS_MANAGER");
        membership.setStatus("ACTIVE");
        membershipRepository.save(membership);
        LedgerFlowPrincipal p = LedgerFlowPrincipal.forUser(user.getId(), user.getUsername(),
            user.getEmail(), "Immutability Test", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(
                tenantId, "default", "Default", "OPERATIONS_MANAGER", "ACTIVE")));
        SecurityContextHolder.getContext().setAuthentication(
            new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                p, null, p.getAuthorities()));
        TenantContextHolder.set(tenantId);
        var merchant = merchantService.create(
            new CreateMerchantRequest("IMM-" + suffix, "Immutable Merchant", "imm@example.com"));
        PaymentResponse payment = paymentService.createPayment(
            new CreatePaymentRequest(merchant.id(), "PAY-IMM-" + suffix, 10_000, "INR"),
            "key-imm-" + suffix).body();
        paymentService.authorize(payment.id(), new PaymentActionRequest(null, false),
            "key-imm-a-" + suffix);
        paymentService.capture(payment.id(), new PaymentActionRequest(null, false),
            "key-imm-c-" + suffix);
        return payment.id();
    }

    @Test
    void postedJournalEntryCannotBeUpdatedOrDeleted() {
        capturedPaymentWithJournal();
        UUID entryId = jdbc.queryForObject(
            "SELECT id FROM journal_entries LIMIT 1", UUID.class);
        Exception update = assertThrows(Exception.class, () ->
            jdbc.update("UPDATE journal_entries SET description = 'tampered' WHERE id = ?", entryId));
        assertTrue(update.getMessage().contains("immutable"),
            "update must be rejected by the trigger, got: " + update.getMessage());
        Exception delete = assertThrows(Exception.class, () ->
            jdbc.update("DELETE FROM journal_entries WHERE id = ?", entryId));
        assertTrue(delete.getMessage().contains("immutable"),
            "delete must be rejected by the trigger, got: " + delete.getMessage());
    }

    @Test
    void postedJournalLineCannotBeUpdatedOrDeleted() {
        capturedPaymentWithJournal();
        UUID lineId = jdbc.queryForObject(
            "SELECT id FROM journal_entry_lines LIMIT 1", UUID.class);
        Exception update = assertThrows(Exception.class, () ->
            jdbc.update("UPDATE journal_entry_lines SET debit_paise = 99999 WHERE id = ?", lineId));
        assertTrue(update.getMessage().contains("immutable"),
            "update must be rejected by the trigger, got: " + update.getMessage());
        Exception delete = assertThrows(Exception.class, () ->
            jdbc.update("DELETE FROM journal_entry_lines WHERE id = ?", lineId));
        assertTrue(delete.getMessage().contains("immutable"),
            "delete must be rejected by the trigger, got: " + delete.getMessage());
    }

    @Test
    void paymentAboveTheBoundIsRejectedByTheDatabase() {
        // The application bound (Money.MAX_AMOUNT_PAISE) is mirrored by
        // the V8 CHECK constraint, so even a direct SQL insert fails.
        // The tenant context must be set (as in the other tests) or RLS
        // hides the merchant row from the lookup below.
        capturedPaymentWithJournal();
        UUID tenantId = TenantContextHolder.DEFAULT_TENANT_ID;
        UUID merchantId = jdbc.queryForObject(
            "SELECT id FROM merchants LIMIT 1", UUID.class);
        Exception over = assertThrows(Exception.class, () ->
            jdbc.update("INSERT INTO payments (id, created_at, updated_at, merchant_id,"
                + " merchant_reference, amount_paise, currency, status, tenant_id)"
                + " VALUES (?, now(), now(), ?, 'PAY-OVER', 10000000001, 'INR', 'CREATED', ?)",
                UUID.randomUUID(), merchantId, tenantId));
        assertTrue(over.getMessage().contains("chk_payment_amount_max"),
            "over-bound insert must fail on the CHECK, got: " + over.getMessage());
    }
}
