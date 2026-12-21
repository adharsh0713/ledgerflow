package com.ledgerflow.fixtures;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Machine-readable fixture manifest (SYNTHETIC_DATA §2/§5/§6).
 * Written as JSON by {@link FixtureService} after every run. Expected
 * values come from {@link FixtureOracle} (independent of the production
 * services); the {@code verification} block records what the run actually
 * observed in the database, so a manifest can be checked without
 * re-running the generator.
 */
public record FixtureManifest(
    String generatorName,
    String generatorVersion,
    String profile,
    long seed,
    String namespace,
    LocalDate referenceDate,
    LocalDate effectiveBusinessDate,
    Instant generatedAt,
    boolean replayed,
    List<TenantManifest> tenants,
    TotalsManifest totals,
    VerificationManifest verification) {

    public static final String GENERATOR_NAME = "ledgerflow-fixture-generator";
    public static final String GENERATOR_VERSION = "1";

    public record TenantManifest(String id, String slug, String name, List<MerchantManifest> merchants) {}

    public record MerchantManifest(String id, String code, String name, int paymentsCreated,
                                   long capturedGrossPaise, long feePaise,
                                   long refundedPaise, long feeReversedPaise,
                                   long netPayablePaise, SettlementManifest settlement,
                                   List<StatementManifest> statements) {}

    public record SettlementManifest(String batchRef, LocalDate periodStart, LocalDate periodEnd,
                                     long grossPaise, long feePaise, long refundPaise,
                                     long netPayablePaise, int itemCount,
                                     Long payoutPaise, String payoutStatus) {}

    public record StatementManifest(String fileName, int totalRows, int matchedCount,
                                    int exceptionCount, Map<String, Integer> exceptionsByType,
                                    boolean replayed) {}

    public record TotalsManifest(long capturedGrossPaise, long feePaise, long refundedPaise,
                                 long feeReversedPaise, long netPayablePaise,
                                 int tenants, int merchants, int payments) {}

    public record VerificationManifest(boolean ledgerBalanced, List<String> unbalancedJournalRefs,
                                       int paymentsFoundInDb, boolean settlementsMatchOracle,
                                       boolean statementsMatchOracle) {}
}
