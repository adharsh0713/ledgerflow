package com.ledgerflow.fixtures;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PayoutRequest;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.domain.TenantMembership;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.PayoutService;
import com.ledgerflow.service.ReconciliationService;
import com.ledgerflow.service.SettlementService;
import com.ledgerflow.service.TenantAdminService;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Executes a {@link FixturePlan} against the database, entirely through
 * the application's own service layer ({@link TenantAdminService},
 * {@link MerchantService}, {@link PaymentService}, {@link SettlementService},
 * {@link PayoutService}, {@link ReconciliationService}), so every fixture
 * row obeys the same business rules as a real request: ledger balance,
 * idempotency, tenant scoping, maker-checker threshold, settlement
 * eligibility and reconciliation matching. No row is hand-written into a
 * table. The CLI runs with no authenticated principal, which the
 * authorization layer treats as a trusted system caller; the tenant is
 * pinned per tenant via {@link TenantContextHolder} instead.
 *
 * <p>Idempotency: a run is keyed by its fixture namespace. Tenant slugs are
 * {@code fx-&lt;namespace&gt;-&lt;tenant&gt;} and every service call uses a
 * {@code fx-&lt;namespace&gt;-...} idempotency key, so re-running the same
 * profile + seed + namespace reuses the tenants, merchants and payments
 * created by the first run instead of colliding on unique constraints, and
 * the manifest is marked {@code replayed}. To start clean, run
 * {@code fixtures reset --namespace &lt;name&gt;} first (local/test only).
 *
 * <p>Dates: payments are captured at generation time (the injected
 * {@link Clock}, system UTC in production runs), so any date that must
 * include those captures — statement value dates and the settlement period
 * end — uses the effective business date
 * {@code max(referenceDate, today)}. The manifest records both the
 * requested reference date and the effective business date, so a run is
 * reproducible from the manifest alone.
 */
@Service
public class FixtureService {

    /** Reconciliation date tolerance in days (application.yml: 2). */
    static final int DATE_TOLERANCE_DAYS = 2;

    private final TenantAdminService tenantAdminService;
    private final MerchantService merchantService;
    private final PaymentService paymentService;
    private final SettlementService settlementService;
    private final PayoutService payoutService;
    private final ReconciliationService reconciliationService;
    private final LedgerService ledgerService;
    private final TenantRepository tenantRepository;
    private final MerchantRepository merchantRepository;
    private final PaymentRepository paymentRepository;
    private final SettlementBatchRepository settlementBatchRepository;
    private final AppUserRepository appUserRepository;
    private final TenantMembershipRepository membershipRepository;
    private final Environment environment;
    private final Clock clock;

    public FixtureService(TenantAdminService tenantAdminService,
                          MerchantService merchantService,
                          PaymentService paymentService,
                          SettlementService settlementService,
                          PayoutService payoutService,
                          ReconciliationService reconciliationService,
                          LedgerService ledgerService,
                          TenantRepository tenantRepository,
                          MerchantRepository merchantRepository,
                          PaymentRepository paymentRepository,
                          SettlementBatchRepository settlementBatchRepository,
                          AppUserRepository appUserRepository,
                          TenantMembershipRepository membershipRepository,
                          Environment environment,
                          Clock clock) {
        this.tenantAdminService = tenantAdminService;
        this.merchantService = merchantService;
        this.paymentService = paymentService;
        this.settlementService = settlementService;
        this.payoutService = payoutService;
        this.reconciliationService = reconciliationService;
        this.ledgerService = ledgerService;
        this.tenantRepository = tenantRepository;
        this.merchantRepository = merchantRepository;
        this.paymentRepository = paymentRepository;
        this.settlementBatchRepository = settlementBatchRepository;
        this.appUserRepository = appUserRepository;
        this.membershipRepository = membershipRepository;
        this.environment = environment;
        this.clock = clock;
    }

    /** Refuses to generate into a hosted database (same guard as the reset, minus the profile rule). */
    public static void requireNotHosted(String datasourceUrl) {
        if (datasourceUrl != null) {
            String lower = datasourceUrl.toLowerCase();
            if (lower.contains("neon.tech") || lower.contains("antideploy")
                    || lower.contains("amazonaws.com")) {
                throw new IllegalStateException(
                    "Fixture generation refused: datasource URL looks hosted (" + datasourceUrl
                        + "). Fixtures run against a local or test database only.");
            }
        }
    }

    public FixtureManifest generate(FixtureCliArgs args) throws IOException {
        requireNotHosted(environment.getProperty("spring.datasource.url"));
        LocalDate today = LocalDate.now(clock);
        LocalDate effectiveDate = args.referenceDate().isAfter(today) ? args.referenceDate() : today;
        FixturePlan plan = FixturePlan.plan(args.profile(), args.seed(), args.tenants(),
            args.payments(), args.referenceDate());

        List<FixtureManifest.TenantManifest> tenantManifests = new ArrayList<>();
        boolean anyReplayed = false;
        boolean settlementsMatchOracle = true;
        boolean statementsMatchOracle = true;
        int paymentsFoundInDb = 0;

        for (FixturePlan.PlannedTenant plannedTenant : plan.tenants()) {
            String slug = "fx-" + args.namespace() + "-" + plannedTenant.slug();
            UUID tenantId = findOrCreateTenant(slug, plannedTenant);
            TenantContextHolder.set(tenantId);
            try {
                List<FixtureManifest.MerchantManifest> merchantManifests = new ArrayList<>();
                List<FixturePlan.PlannedPayment> tenantPaymentsSoFar = new ArrayList<>();
                List<UUID> merchantIds = new ArrayList<>();
                for (int mi = 0; mi < plannedTenant.merchants().size(); mi++) {
                    FixturePlan.PlannedMerchant plannedMerchant = plannedTenant.merchants().get(mi);
                    UUID merchantId = findOrCreateMerchant(tenantId, plannedMerchant);
                    merchantIds.add(merchantId);
                    int created = 0;
                    for (FixturePlan.PlannedPayment p : plannedMerchant.payments()) {
                        boolean existed = paymentExists(tenantId, merchantId, p.ref());
                        executePayment(tenantId, merchantId, p, args.namespace(), existed);
                        if (!existed) {
                            created++;
                        } else {
                            anyReplayed = true;
                        }
                    }
                    tenantPaymentsSoFar.addAll(plannedMerchant.payments());

                    // Statements belong to the first merchant's import step in
                    // the demo/smoke plans: they run after the first merchant's
                    // payments exist and before the other merchants' payments
                    // are created, so the oracle's unmatched-internal counts
                    // (which depend on which payments exist at import time)
                    // stay hand-verifiable.
                    List<FixtureManifest.StatementManifest> statements = new ArrayList<>();
                    if (mi == 0) {
                        for (FixturePlan.PlannedStatement stmt : plannedTenant.statements()) {
                            FixtureOracle.ImportExpectation expected =
                                FixtureOracle.expectedImport(tenantPaymentsSoFar, stmt.rows(),
                                    effectiveDate, DATE_TOLERANCE_DAYS);
                            FixtureManifest.StatementManifest manifest =
                                importStatement(stmt, effectiveDate, expected, args.namespace());
                            if (manifest.matchedCount() != expected.matchedCount()
                                    || manifest.exceptionCount() != expected.exceptionCount()) {
                                statementsMatchOracle = false;
                            }
                            statements.add(manifest);
                        }
                    }

                    FixtureOracle.Totals totals =
                        FixtureOracle.totalsFor(plannedMerchant.payments());
                    FixtureManifest.SettlementManifest settlement = null;
                    if (plannedMerchant.settle()) {
                        settlement = createSettlement(tenantId, merchantId, plannedMerchant,
                            effectiveDate, args.namespace());
                        FixtureOracle.Totals expectedSettlement =
                            FixtureOracle.settlementTotalsFor(plannedMerchant.payments());
                        if (settlement.netPayablePaise() != expectedSettlement.netPayablePaise()
                                || settlement.grossPaise() != expectedSettlement.capturedGrossPaise()
                                || settlement.feePaise() != expectedSettlement.feePaise()
                                || settlement.refundPaise() != expectedSettlement.refundedPaise()
                                || settlement.itemCount() != countEligible(plannedMerchant.payments())) {
                            settlementsMatchOracle = false;
                        }
                    }
                    merchantManifests.add(new FixtureManifest.MerchantManifest(
                        merchantId.toString(), plannedMerchant.code(), plannedMerchant.name(),
                        plannedMerchant.payments().size(),
                        totals.capturedGrossPaise(), totals.feePaise(),
                        totals.refundedPaise(), totals.feeReversedPaise(),
                        totals.netPayablePaise(), settlement, statements));
                }
                // Real DB verification: count payments per merchant through
                // the repository (one cheap totalElements query each), not
                // the planned numbers.
                for (UUID merchantId : merchantIds) {
                    paymentsFoundInDb += (int) paymentRepository
                        .findByTenantIdAndMerchantId(tenantId, merchantId,
                            org.springframework.data.domain.PageRequest.of(0, 1))
                        .getTotalElements();
                }
                tenantManifests.add(new FixtureManifest.TenantManifest(
                    tenantId.toString(), slug, plannedTenant.name(), merchantManifests));
            } finally {
                TenantContextHolder.clear();
            }
        }

        List<FixturePlan.PlannedPayment> allPayments = plan.tenants().stream()
            .flatMap(t -> t.merchants().stream())
            .flatMap(m -> m.payments().stream()).toList();
        FixtureOracle.Totals totals = FixtureOracle.totalsFor(allPayments);
        int merchants = plan.tenants().stream().mapToInt(t -> t.merchants().size()).sum();
        List<String> unbalanced = ledgerService.findUnbalancedEntryRefs();

        FixtureManifest manifest = new FixtureManifest(
            FixtureManifest.GENERATOR_NAME, FixtureManifest.GENERATOR_VERSION,
            args.profile().cliName(), args.seed(), args.namespace(),
            args.referenceDate(), effectiveDate, Instant.now(clock), anyReplayed,
            tenantManifests,
            new FixtureManifest.TotalsManifest(totals.capturedGrossPaise(), totals.feePaise(),
                totals.refundedPaise(), totals.feeReversedPaise(), totals.netPayablePaise(),
                plan.tenants().size(), merchants, allPayments.size()),
            new FixtureManifest.VerificationManifest(unbalanced.isEmpty(), unbalanced,
                paymentsFoundInDb, settlementsMatchOracle, statementsMatchOracle));

        if (!unbalanced.isEmpty() || !settlementsMatchOracle || !statementsMatchOracle) {
            throw new IllegalStateException(
                "Fixture run FAILED its golden checks: unbalanced=" + unbalanced
                    + " settlementsMatchOracle=" + settlementsMatchOracle
                    + " statementsMatchOracle=" + statementsMatchOracle);
        }
        Path out = Path.of(args.outPath());
        Path parent = out.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // Jackson 3: Java time support is built into databind (no
        // separate JavaTimeModule), mappers are built immutably, and
        // WRITE_DATES_AS_TIMESTAMPS moved to DateTimeFeature.
        JsonMapper mapper = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();
        Files.writeString(out, mapper.writeValueAsString(manifest));
        return manifest;
    }

    private UUID findOrCreateTenant(String slug, FixturePlan.PlannedTenant planned) {
        UUID tenantId = tenantRepository.findBySlug(slug)
            .map(t -> t.getId())
            .orElseGet(() -> tenantAdminService
                .createTenant(slug, planned.name(), "Asia/Kolkata", planned.contactEmail()).id());
        ensureOperatorMembership(tenantId);
        return tenantId;
    }

    /**
     * Makes fixture tenants usable through the console/API: the seeded demo
     * operator (username {@code operator}, OPERATIONS_MANAGER in the default
     * tenant) gets the same role here, so a login after generation lists
     * the fixture workspace. Without this, fixture data would be visible
     * only to the CLI's system caller. Idempotent; a no-op when the seeded
     * operator does not exist (e.g. a fresh database whose V4 seed has not
     * run — impossible in practice, since tenants only exist after V4).
     */
    private void ensureOperatorMembership(UUID tenantId) {
        appUserRepository.findByUsername("operator").ifPresent(operator -> {
            if (membershipRepository.findByTenantIdAndUserId(tenantId, operator.getId()).isEmpty()) {
                TenantMembership membership = new TenantMembership();
                membership.setTenantId(tenantId);
                membership.setUserId(operator.getId());
                membership.setRole("OPERATIONS_MANAGER");
                membership.setStatus("ACTIVE");
                membershipRepository.save(membership);
            }
        });
    }

    private UUID findOrCreateMerchant(UUID tenantId, FixturePlan.PlannedMerchant planned) {
        return merchantRepository.findByTenantIdAndMerchantCode(tenantId, planned.code())
            .map(m -> m.getId())
            .orElseGet(() -> merchantService.create(new CreateMerchantRequest(
                planned.code(), planned.name(), planned.email())).id());
    }

    private boolean paymentExists(UUID tenantId, UUID merchantId, String ref) {
        return paymentRepository
            .findByTenantIdAndMerchantIdAndMerchantReference(tenantId, merchantId, ref).isPresent();
    }

    private void executePayment(UUID tenantId, UUID merchantId, FixturePlan.PlannedPayment p,
                                String namespace, boolean existed) {
        if (existed) {
            return; // idempotent replay: the first run already drove this payment to its outcome
        }
        String keyBase = "fx-" + namespace + "-" + p.ref();
        UUID paymentId = paymentService.createPayment(
                new CreatePaymentRequest(merchantId, p.ref(), p.amountPaise(), "INR"),
                keyBase + "-create").body().id();
        switch (p.outcome()) {
            case AUTHORIZED_ONLY -> paymentService.authorize(paymentId,
                new PaymentActionRequest(null, false), keyBase + "-auth");
            case VOIDED -> {
                paymentService.authorize(paymentId,
                    new PaymentActionRequest(null, false), keyBase + "-auth");
                paymentService.voidPayment(paymentId, keyBase + "-void");
            }
            case CAPTURED -> capture(paymentId, keyBase);
            case PARTIAL_REFUND, FULL_REFUND -> {
                capture(paymentId, keyBase);
                paymentService.refund(paymentId,
                    new PaymentActionRequest(p.refundPaise(), false), keyBase + "-refund");
            }
        }
    }

    private void capture(UUID paymentId, String keyBase) {
        paymentService.authorize(paymentId,
            new PaymentActionRequest(null, false), keyBase + "-auth");
        paymentService.capture(paymentId,
            new PaymentActionRequest(null, false), keyBase + "-capture");
    }

    private FixtureManifest.StatementManifest importStatement(FixturePlan.PlannedStatement stmt,
                                                              LocalDate effectiveDate,
                                                              FixtureOracle.ImportExpectation expected,
                                                              String namespace) {
        StringBuilder csv = new StringBuilder(
            "statement_ref,payment_ref,amount_paise,currency,value_date\n");
        for (FixturePlan.PlannedStatementRow row : stmt.rows()) {
            csv.append(row.statementRef()).append(',')
                .append(row.paymentRef()).append(',')
                .append(row.amountPaise()).append(",INR,")
                .append(effectiveDate.plusDays(row.valueDateOffsetDays())).append('\n');
        }
        ReconciliationImportResponse response = reconciliationService.importStatement(
            csv.toString().getBytes(StandardCharsets.UTF_8),
            "fx-" + namespace + "-" + stmt.fileName(), "fixture-generator");
        return new FixtureManifest.StatementManifest(stmt.fileName(), response.totalRows(),
            response.matchedCount(), response.exceptionCount(), expected.exceptionsByType(),
            response.replayed());
    }

    private FixtureManifest.SettlementManifest createSettlement(
            UUID tenantId, UUID merchantId, FixturePlan.PlannedMerchant plannedMerchant,
            LocalDate effectiveDate, String namespace) {
        LocalDate periodEnd = effectiveDate;
        LocalDate periodStart = periodEnd.minusDays(7);
        SettlementResponse response;
        try {
            response = settlementService.createSettlement(
                    new CreateSettlementRequest(merchantId, periodStart, periodEnd, null),
                    "fx-" + namespace + "-stl-" + plannedMerchant.code()).body();
        } catch (RuntimeException e) {
            // Replay: a batch already exists for this merchant and period.
            response = settlementBatchRepository
                .findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(
                    tenantId, merchantId, periodStart, periodEnd)
                .map(SettlementService::toResponse)
                .orElseThrow(() -> e);
        }
        // Demo-001's payout golden: the first merchant's settlement is paid
        // out once (simulated payout lifecycle, DEMO-010). A replay reuses
        // the existing successful attempt: createPayoutAttempt replays the
        // stored result instead of posting twice.
        Long payoutPaise = null;
        String payoutStatus = null;
        if ("ACME-RETAIL".equals(plannedMerchant.code())) {
            var payout = payoutService.createPayoutAttempt(response.id(),
                new PayoutRequest(false), "fx-" + namespace + "-payout-" + response.batchRef());
            payoutPaise = payout.body().amountPaise();
            payoutStatus = payout.body().status();
        }
        return new FixtureManifest.SettlementManifest(response.batchRef(), periodStart, periodEnd,
            response.grossAmountPaise(), response.feeAmountPaise(), response.refundAmountPaise(),
            response.netPayablePaise(), response.itemCount(), payoutPaise, payoutStatus);
    }

    private static int countEligible(List<FixturePlan.PlannedPayment> payments) {
        int count = 0;
        for (FixturePlan.PlannedPayment p : payments) {
            if (p.outcome() == FixturePlan.PaymentOutcome.CAPTURED
                    || p.outcome() == FixturePlan.PaymentOutcome.PARTIAL_REFUND) {
                count++;
            }
        }
        return count;
    }
}
