package com.ledgerflow.fixtures;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The deterministic fixture plan (SYNTHETIC_DATA §2): pure data, no DB, no
 * clock, no service calls. Same profile + seed + reference date produces
 * the same plan.
 *
 * <p>Hand-curated profiles (smoke, demo, security, reconciliation-edge-cases)
 * are fixed sets: the seed is recorded in the manifest but does not change
 * them, so their golden numbers are stable by construction. Load profiles
 * derive amounts and outcomes from {@code new Random(seed)} only.
 *
 * <p>Dates in a plan are offsets from the effective business date (see
 * {@link FixtureService}): statement value dates use offset 0 (the business
 * date itself); the date-mismatch edge row uses offset -10.
 */
public record FixturePlan(FixtureProfile profile, long seed, LocalDate referenceDate,
                          List<PlannedTenant> tenants) {

    public enum PaymentOutcome {
        CAPTURED, AUTHORIZED_ONLY, VOIDED, PARTIAL_REFUND, FULL_REFUND
    }

    public record PlannedPayment(String ref, long amountPaise, PaymentOutcome outcome, long refundPaise) {
        public boolean captured() {
            return outcome == PaymentOutcome.CAPTURED
                || outcome == PaymentOutcome.PARTIAL_REFUND
                || outcome == PaymentOutcome.FULL_REFUND;
        }
    }

    public record PlannedMerchant(String code, String name, String email,
                                  List<PlannedPayment> payments, boolean settle) {}

    public record PlannedStatementRow(String statementRef, String paymentRef, long amountPaise,
                                      int valueDateOffsetDays) {}

    public record PlannedStatement(String fileName, List<PlannedStatementRow> rows) {}

    public record PlannedTenant(String slug, String name, String contactEmail,
                                List<PlannedMerchant> merchants,
                                List<PlannedStatement> statements) {}

    public static FixturePlan plan(FixtureProfile profile, long seed, int tenants, int payments,
                                   LocalDate referenceDate) {
        return switch (profile) {
            case SMOKE -> smokePlan(seed, referenceDate);
            case DEMO -> demoPlan(seed, referenceDate);
            case LOAD_10K, LOAD_100K -> loadPlan(profile, seed, tenants, payments, referenceDate);
            case SECURITY -> securityPlan(seed, referenceDate);
            case RECONCILIATION_EDGE_CASES -> edgePlan(seed, referenceDate);
        };
    }

    /** One tenant, one merchant, the three-payment golden set (gross 85000, fee 1700, net 83300). */
    private static FixturePlan smokePlan(long seed, LocalDate referenceDate) {
        PlannedMerchant merchant = new PlannedMerchant("SMOKE-RETAIL", "Smoke Retail",
            "ops@smoke.example", List.of(
                new PlannedPayment("PAY-SMOKE-001", 10_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-SMOKE-002", 25_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-SMOKE-003", 50_000, PaymentOutcome.CAPTURED, 0)),
            true);
        PlannedStatement clean = new PlannedStatement("statement-clean.csv", List.of(
            new PlannedStatementRow("STMT-SMOKE-1", "PAY-SMOKE-001", 10_000, 0),
            new PlannedStatementRow("STMT-SMOKE-2", "PAY-SMOKE-002", 25_000, 0),
            new PlannedStatementRow("STMT-SMOKE-3", "PAY-SMOKE-003", 50_000, 0)));
        PlannedTenant tenant = new PlannedTenant("default", "Smoke Test Tenant",
            "fixtures@ledgerflow.example", List.of(merchant), List.of(clean));
        return new FixturePlan(FixtureProfile.SMOKE, seed, referenceDate, List.of(tenant));
    }

    /**
     * Three tenants, several merchants, normal + exceptional records.
     * Hand-verified totals (see FixtureOracleTest):
     * Acme tenant gross 120000 / fee 2400 / refunded 20000 (fee reversed 400);
     * Northwind gross 100000 / fee 2000 / refund 10000 (fee reversed 200), settlement net 88200;
     * Orchid gross 12000 / fee 240, settlement net 11760.
     * Acme's settlement net is 83300 + 14700 = 98000.
     */
    private static FixturePlan demoPlan(long seed, LocalDate referenceDate) {
        PlannedMerchant acmeRetail = new PlannedMerchant("ACME-RETAIL", "Acme Retail",
            "ops@acme.example", List.of(
                new PlannedPayment("PAY-DEMO-001", 10_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-DEMO-002", 25_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-DEMO-003", 50_000, PaymentOutcome.CAPTURED, 0)),
            true);
        PlannedMerchant acmeOnline = new PlannedMerchant("ACME-ONLINE", "Acme Online",
            "online@acme.example", List.of(
                new PlannedPayment("PAY-DEMO-004", 20_000, PaymentOutcome.FULL_REFUND, 20_000),
                new PlannedPayment("PAY-DEMO-005", 15_000, PaymentOutcome.CAPTURED, 0)),
            true);
        PlannedStatement clean = new PlannedStatement("statement-clean.csv", List.of(
            new PlannedStatementRow("STMT-DEMO-1", "PAY-DEMO-001", 10_000, 0),
            new PlannedStatementRow("STMT-DEMO-2", "PAY-DEMO-002", 25_000, 0),
            new PlannedStatementRow("STMT-DEMO-3", "PAY-DEMO-003", 50_000, 0)));
        // PAY-DEMO-001 re-matches (cross-file re-match is allowed); PAY-DEMO-002
        // is 1 paise short; PAY-999 has no internal payment; PAY-DEMO-003 is
        // captured but absent from this file, so the completion scan adds one
        // UNMATCHED_INTERNAL exception. Expected: matched 1, exceptions 3.
        PlannedStatement mismatch = new PlannedStatement("statement-mismatch.csv", List.of(
            new PlannedStatementRow("STMT-DEMO-9", "PAY-DEMO-001", 10_000, 0),
            new PlannedStatementRow("STMT-DEMO-10", "PAY-DEMO-002", 24_999, 0),
            new PlannedStatementRow("STMT-DEMO-11", "PAY-999", 7_000, 0)));
        PlannedTenant acme = new PlannedTenant("acme", "Acme Retail Group",
            "fixtures@ledgerflow.example",
            List.of(acmeRetail, acmeOnline), List.of(clean, mismatch));

        PlannedTenant northwind = new PlannedTenant("northwind", "Northwind Traders",
            "fixtures@ledgerflow.example", List.of(
                new PlannedMerchant("NORTHWIND-1", "Northwind Traders",
                    "ops@northwind.example", List.of(
                        new PlannedPayment("PAY-NW-001", 40_000, PaymentOutcome.CAPTURED, 0),
                        new PlannedPayment("PAY-NW-002", 60_000, PaymentOutcome.PARTIAL_REFUND, 10_000)),
                    true)),
            List.of());

        PlannedTenant orchid = new PlannedTenant("orchid", "Orchid Supplies",
            "fixtures@ledgerflow.example", List.of(
                new PlannedMerchant("ORCHID-1", "Orchid Supplies",
                    "ops@orchid.example", List.of(
                        new PlannedPayment("PAY-OR-001", 5_000, PaymentOutcome.AUTHORIZED_ONLY, 0),
                        new PlannedPayment("PAY-OR-002", 9_000, PaymentOutcome.VOIDED, 0),
                        new PlannedPayment("PAY-OR-003", 12_000, PaymentOutcome.CAPTURED, 0)),
                    true)),
            List.of());
        return new FixturePlan(FixtureProfile.DEMO, seed, referenceDate,
            List.of(acme, northwind, orchid));
    }

    private static FixturePlan loadPlan(FixtureProfile profile, long seed, int tenants,
                                        int payments, LocalDate referenceDate) {
        Random random = new Random(seed);
        int tenantCount = Math.max(1, tenants);
        int merchantsPerTenant = 2;
        int totalMerchants = tenantCount * merchantsPerTenant;
        List<PlannedTenant> tenantPlans = new ArrayList<>();
        for (int t = 0; t < tenantCount; t++) {
            List<PlannedMerchant> merchants = new ArrayList<>();
            for (int m = 0; m < merchantsPerTenant; m++) {
                merchants.add(new PlannedMerchant(
                    "LOAD-T" + (t + 1) + "-M" + (m + 1),
                    "Load Merchant " + (t + 1) + "-" + (m + 1),
                    "load-" + (t + 1) + "-" + (m + 1) + "@ledgerflow.example",
                    new ArrayList<>(), false));
            }
            tenantPlans.add(new PlannedTenant("load-" + (t + 1),
                "Load Tenant " + (t + 1), "fixtures@ledgerflow.example",
                merchants, List.of()));
        }
        for (int i = 0; i < payments; i++) {
            int merchantIndex = i % totalMerchants;
            PlannedMerchant merchant = tenantPlans.get(merchantIndex / merchantsPerTenant)
                .merchants().get(merchantIndex % merchantsPerTenant);
            long amount = (100L + random.nextInt(900)) * 100L; // 10000..99900 paise
            double roll = random.nextDouble();
            PaymentOutcome outcome;
            long refund = 0;
            if (roll < 0.80) {
                outcome = PaymentOutcome.CAPTURED;
            } else if (roll < 0.90) {
                outcome = PaymentOutcome.AUTHORIZED_ONLY;
            } else if (roll < 0.95) {
                outcome = PaymentOutcome.VOIDED;
            } else if (roll < 0.98) {
                outcome = PaymentOutcome.PARTIAL_REFUND;
                refund = amount / 4; // 25% of the capture; always below the approval threshold
            } else {
                outcome = PaymentOutcome.FULL_REFUND;
                refund = amount;
            }
            String ref = String.format("PAY-LOAD-%06d", i + 1);
            ((ArrayList<PlannedPayment>) merchant.payments())
                .add(new PlannedPayment(ref, amount, outcome, refund));
        }
        return new FixturePlan(profile, seed, referenceDate, tenantPlans);
    }

    /**
     * Two tenants with intentionally similar identities: same display name,
     * same merchant name, same merchant email, same external payment
     * reference with a 1-paise amount difference. Any lookup that ignores
     * the tenant will conflate them.
     */
    private static FixturePlan securityPlan(long seed, LocalDate referenceDate) {
        PlannedTenant a = new PlannedTenant("acme-corp", "Acme Corp",
            "fixtures@ledgerflow.example", List.of(
                new PlannedMerchant("ACME-RETAIL", "Acme Retail", "ops@acme.example", List.of(
                    new PlannedPayment("PAY-SEC-001", 10_000, PaymentOutcome.CAPTURED, 0),
                    new PlannedPayment("PAY-SEC-002", 25_000, PaymentOutcome.CAPTURED, 0)),
                    false)),
            List.of());
        PlannedTenant b = new PlannedTenant("acme-corp-2", "Acme Corp",
            "fixtures@ledgerflow.example", List.of(
                new PlannedMerchant("ACME-RETAIL", "Acme Retail", "ops@acme.example", List.of(
                    new PlannedPayment("PAY-SEC-001", 10_001, PaymentOutcome.CAPTURED, 0),
                    new PlannedPayment("PAY-SEC-002", 25_000, PaymentOutcome.CAPTURED, 0)),
                    false)),
            List.of());
        return new FixturePlan(FixtureProfile.SECURITY, seed, referenceDate, List.of(a, b));
    }

    /**
     * One tenant, two merchants sharing a payment reference (the ambiguity
     * trap), plus one payment per other edge. The hand-curated CSVs in
     * data/fixtures/reconciliation-edge-cases/ pair with these payments;
     * expected outcomes per file are in that directory's README and are
     * asserted by FixtureEdgeCasesTest against {@link FixtureOracle}.
     */
    private static FixturePlan edgePlan(long seed, LocalDate referenceDate) {
        PlannedMerchant edgeA = new PlannedMerchant("EDGE-A", "Edge Merchant A",
            "edge-a@ledgerflow.example", List.of(
                new PlannedPayment("PAY-EDGE-001", 10_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-EDGE-002", 25_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-EDGE-003", 30_000, PaymentOutcome.CAPTURED, 0),
                new PlannedPayment("PAY-EDGE-004", 40_000, PaymentOutcome.CAPTURED, 0)),
            false);
        PlannedMerchant edgeB = new PlannedMerchant("EDGE-B", "Edge Merchant B",
            "edge-b@ledgerflow.example", List.of(
                new PlannedPayment("PAY-EDGE-001", 10_000, PaymentOutcome.CAPTURED, 0)),
            false);
        PlannedTenant tenant = new PlannedTenant("recon", "Edge Reconciliation Tenant",
            "fixtures@ledgerflow.example", List.of(edgeA, edgeB), List.of());
        return new FixturePlan(FixtureProfile.RECONCILIATION_EDGE_CASES, seed, referenceDate,
            List.of(tenant));
    }
}
