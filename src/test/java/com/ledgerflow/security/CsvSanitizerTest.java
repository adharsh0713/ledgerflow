package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Formula-injection neutralisation (Phase 5, OWASP CSV Injection rule). */
class CsvSanitizerTest {

    @Test
    void formulaStartersArePrefixedWithAQuote() {
        assertEquals("'=cmd|'/C calc'!A0", CsvSanitizer.sanitizeCell("=cmd|'/C calc'!A0"));
        assertEquals("'+2+2", CsvSanitizer.sanitizeCell("+2+2"));
        assertEquals("'-2+2", CsvSanitizer.sanitizeCell("-2+2"));
        assertEquals("'@SUM(A1:A10)", CsvSanitizer.sanitizeCell("@SUM(A1:A10)"));
        assertEquals("'|calc", CsvSanitizer.sanitizeCell("|calc"));
        assertEquals("'%calc", CsvSanitizer.sanitizeCell("%calc"));
    }

    @Test
    void leadingWhitespaceBeforeAFormulaStarterIsStillNeutralised() {
        assertEquals("'  =2+2", CsvSanitizer.sanitizeCell("  =2+2"));
        assertEquals("'\t@x", CsvSanitizer.sanitizeCell("\t@x"));
    }

    @Test
    void tabAndCarriageReturnStartersAreNeutralised() {
        assertEquals("'\tfoo", CsvSanitizer.sanitizeCell("\tfoo"));
        // A CR starter is prefixed AND the cell is RFC 4180-quoted,
        // because a raw CR inside a CSV record would break the row.
        assertEquals("\"'\rfoo\"", CsvSanitizer.sanitizeCell("\rfoo"));
    }

    @Test
    void ordinaryValuesPassThroughUnchanged() {
        assertEquals("PAY-001", CsvSanitizer.sanitizeCell("PAY-001"));
        assertEquals("operator", CsvSanitizer.sanitizeCell("operator"));
        assertEquals("", CsvSanitizer.sanitizeCell(""));
        assertEquals("", CsvSanitizer.sanitizeCell(null));
        assertEquals("Rs 100.00", CsvSanitizer.sanitizeCell("Rs 100.00"));
    }

    @Test
    void commasQuotesAndNewlinesGetRfc4180Quoting() {
        assertEquals("\"a,b\"", CsvSanitizer.sanitizeCell("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", CsvSanitizer.sanitizeCell("say \"hi\""));
        // A formula cell that also contains a comma is quoted AND prefixed.
        assertEquals("\"'=a,b\"", CsvSanitizer.sanitizeCell("=a,b"));
    }

    @Test
    void toCsvRowJoinsSanitisedCells() {
        assertEquals("a,'=b,c", CsvSanitizer.toCsvRow("a", "=b", "c"));
    }
}
