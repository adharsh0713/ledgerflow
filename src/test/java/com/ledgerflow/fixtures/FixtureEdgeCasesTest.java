package com.ledgerflow.fixtures;

import com.ledgerflow.exception.ApiException;
import com.ledgerflow.service.ReconciliationService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hand-curated reconciliation edge-case CSVs (Phase 4, SYNTHETIC_DATA §4).
 * Expected counts are hand-derived literals (see
 * data/fixtures/reconciliation-edge-cases/README.md); the oracle recomputes
 * them independently from the edge plan, and the two must agree.
 */
class FixtureEdgeCasesTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 12, 7);
    private static final Path DIR = Path.of("data/fixtures/reconciliation-edge-cases");

    private List<FixturePlan.PlannedPayment> edgePayments() {
        FixturePlan plan = FixturePlan.plan(
            FixtureProfile.RECONCILIATION_EDGE_CASES, 42, 1, 5, BUSINESS_DATE);
        return plan.tenants().get(0).merchants().stream()
            .flatMap(m -> m.payments().stream()).toList();
    }

    /** Rows of a CSV on disk, mapped to plan rows (value dates are offsets from the business date). */
    private List<FixturePlan.PlannedStatementRow> rowsOf(String file) throws IOException {
        List<String> lines = Files.readAllLines(DIR.resolve(file));
        assertTrue(lines.size() > 1, file + " must have data rows");
        return lines.stream().skip(1)
            .map(line -> line.split(",", -1))
            .map(cols -> new FixturePlan.PlannedStatementRow(cols[0], cols[1],
                Long.parseLong(cols[2]),
                (int) (LocalDate.parse(cols[4]).toEpochDay() - BUSINESS_DATE.toEpochDay())))
            .toList();
    }

    @Test
    void exactMatchFileMatchesOneAndSpillsFourUnmatchedInternal() throws IOException {
        FixtureOracle.ImportExpectation expected = FixtureOracle.expectedImport(
            edgePayments(), rowsOf("exact-match.csv"), BUSINESS_DATE, 2);
        assertEquals(1, expected.matchedCount());
        assertEquals(4, expected.exceptionCount());
        assertEquals(4, expected.exceptionsByType().get("UNMATCHED_INTERNAL"));
    }

    @Test
    void amountMismatchFileHasOneMismatchPlusFourSpillover() throws IOException {
        FixtureOracle.ImportExpectation expected = FixtureOracle.expectedImport(
            edgePayments(), rowsOf("amount-mismatch.csv"), BUSINESS_DATE, 2);
        assertEquals(0, expected.matchedCount());
        assertEquals(5, expected.exceptionCount());
        assertEquals(1, expected.exceptionsByType().get("AMOUNT_MISMATCH"));
        assertEquals(4, expected.exceptionsByType().get("UNMATCHED_INTERNAL"));
    }

    @Test
    void ambiguousFileHasOneAmbiguousPlusThreeSpillover() throws IOException {
        FixtureOracle.ImportExpectation expected = FixtureOracle.expectedImport(
            edgePayments(), rowsOf("ambiguous.csv"), BUSINESS_DATE, 2);
        assertEquals(0, expected.matchedCount());
        assertEquals(4, expected.exceptionCount());
        assertEquals(1, expected.exceptionsByType().get("AMBIGUOUS"));
        assertEquals(3, expected.exceptionsByType().get("UNMATCHED_INTERNAL"));
    }

    @Test
    void dateMismatchFileHasNoSpilloverOutsideItsWindow() throws IOException {
        // Value date 2026-11-27 is 10 days before the 2026-12-07 capture date.
        FixtureOracle.ImportExpectation expected = FixtureOracle.expectedImport(
            edgePayments(), rowsOf("date-mismatch.csv"), BUSINESS_DATE, 2);
        assertEquals(0, expected.matchedCount());
        assertEquals(1, expected.exceptionCount());
        assertEquals(1, expected.exceptionsByType().get("DATE_MISMATCH"));
    }

    @Test
    void formulaInjectionRowsAreInertAndUnmatched() throws IOException {
        FixtureOracle.ImportExpectation expected = FixtureOracle.expectedImport(
            edgePayments(), rowsOf("formula-injection.csv"), BUSINESS_DATE, 2);
        assertEquals(0, expected.matchedCount());
        assertEquals(9, expected.exceptionCount());
        assertEquals(4, expected.exceptionsByType().get("UNMATCHED_EXTERNAL"));
        assertEquals(5, expected.exceptionsByType().get("UNMATCHED_INTERNAL"));
    }

    @Test
    void duplicateStatementRefRejectsTheWholeFile() throws IOException {
        byte[] bytes = Files.readAllBytes(DIR.resolve("duplicate-row.csv"));
        // No service instance needed: parseAndValidate is a pure validator
        // except for its collaborators, which it does not touch on this path.
        // It is invoked on a null-free instance via a test double below.
        assertThrows(ApiException.class, () -> parseOnly(bytes));
    }

    @Test
    void malformedFileRejectsTheWholeFile() throws IOException {
        byte[] bytes = Files.readAllBytes(DIR.resolve("malformed.csv"));
        assertThrows(ApiException.class, () -> parseOnly(bytes));
    }

    /**
     * The validator needs a constructed service; its constructor arguments
     * are unused by parseAndValidate, so nulls are safe on this path.
     * (If that changes, this test fails loudly instead of silently passing.)
     */
    private static List<ReconciliationService.ParsedRow> parseOnly(byte[] bytes) {
        ReconciliationService service = new ReconciliationService(
            null, null, null, null, null, null, 2, null, null, null, null, null, null, null);
        return service.parseAndValidate(bytes);
    }
}
