package com.ledgerflow.fixtures;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Determinism and shape of the fixture plans (Phase 4, SYNTHETIC_DATA §2/§4).
 * Plans are pure data: no DB, no clock, no service calls.
 */
class FixturePlanTest {

    private static final LocalDate REF = LocalDate.of(2026, 12, 7);

    @Test
    void sameSeedProducesSameLoadPlan() {
        FixturePlan a = FixturePlan.plan(FixtureProfile.LOAD_10K, 42, 3, 10_000, REF);
        FixturePlan b = FixturePlan.plan(FixtureProfile.LOAD_10K, 42, 3, 10_000, REF);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    @Test
    void differentSeedProducesDifferentLoadPlan() {
        FixturePlan a = FixturePlan.plan(FixtureProfile.LOAD_10K, 42, 3, 10_000, REF);
        FixturePlan b = FixturePlan.plan(FixtureProfile.LOAD_10K, 43, 3, 10_000, REF);
        assertNotEquals(a, b);
    }

    @Test
    void loadPlanHasRequestedCounts() {
        FixturePlan plan = FixturePlan.plan(FixtureProfile.LOAD_10K, 42, 3, 10_000, REF);
        assertEquals(3, plan.tenants().size());
        assertEquals(10_000, plan.tenants().stream()
            .flatMap(t -> t.merchants().stream())
            .mapToInt(m -> m.payments().size()).sum());
        assertTrue(plan.tenants().stream()
            .flatMap(t -> t.merchants().stream())
            .allMatch(m -> m.payments().stream().allMatch(p -> p.amountPaise() > 0)));
    }

    @Test
    void smokePlanIsTheThreePaymentGoldenSet() {
        FixturePlan plan = FixturePlan.plan(FixtureProfile.SMOKE, 42, 1, 3, REF);
        assertEquals(1, plan.tenants().size());
        FixturePlan.PlannedMerchant merchant = plan.tenants().get(0).merchants().get(0);
        assertEquals("SMOKE-RETAIL", merchant.code());
        assertEquals(3, merchant.payments().size());
        assertEquals(10_000, merchant.payments().get(0).amountPaise());
        assertEquals(25_000, merchant.payments().get(1).amountPaise());
        assertEquals(50_000, merchant.payments().get(2).amountPaise());
        assertTrue(merchant.payments().stream()
            .allMatch(p -> p.outcome() == FixturePlan.PaymentOutcome.CAPTURED));
    }

    @Test
    void demoPlanNamesTheWalkthroughTenantAndMerchant() {
        FixturePlan plan = FixturePlan.plan(FixtureProfile.DEMO, 42, 3, 10, REF);
        assertEquals(3, plan.tenants().size());
        FixturePlan.PlannedTenant acme = plan.tenants().get(0);
        assertEquals("acme", acme.slug()); // full slug at runtime: fx-demo-acme
        assertEquals("ACME-RETAIL", acme.merchants().get(0).code());
        assertEquals("PAY-DEMO-001", acme.merchants().get(0).payments().get(0).ref());
        // Demo totals are the hand-verified golden numbers (see FixtureOracleTest).
        FixtureOracle.Totals acmeTotals = FixtureOracle.totalsFor(
            acme.merchants().stream().flatMap(m -> m.payments().stream()).toList());
        assertEquals(120_000, acmeTotals.capturedGrossPaise());
        assertEquals(2_400, acmeTotals.feePaise());
        assertEquals(20_000, acmeTotals.refundedPaise());
    }

    @Test
    void securityPlanUsesSimilarNamesAcrossTwoTenants() {
        FixturePlan plan = FixturePlan.plan(FixtureProfile.SECURITY, 42, 2, 2, REF);
        assertEquals(2, plan.tenants().size());
        assertEquals("Acme Retail", plan.tenants().get(0).merchants().get(0).name());
        assertEquals("Acme Retail", plan.tenants().get(1).merchants().get(0).name());
        // Same external payment reference in both tenants: the scoping trap.
        assertEquals(plan.tenants().get(0).merchants().get(0).payments().get(0).ref(),
            plan.tenants().get(1).merchants().get(0).payments().get(0).ref());
        assertNotEquals(plan.tenants().get(0).merchants().get(0).payments().get(0).amountPaise(),
            plan.tenants().get(1).merchants().get(0).payments().get(0).amountPaise());
    }
}
