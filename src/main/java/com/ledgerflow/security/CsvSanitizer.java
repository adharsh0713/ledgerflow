package com.ledgerflow.security;

/**
 * Formula-injection neutralisation for CSV output (Phase 5, OWASP
 * "CSV Injection" cheat-sheet rule).
 *
 * <p>A spreadsheet treats a cell starting with {@code =}, {@code +},
 * {@code -} or {@code @} (and, after trimming, a tab or carriage return)
 * as a formula when the CSV is opened. An attacker-controlled value such
 * as {@code =cmd|'/C calc'!A0} stored in a statement reference or an
 * audit detail would then execute on the operator's machine. The fix is
 * applied at the export boundary, never by mutating the stored value:
 * statement references must stay verbatim so reconciliation matching
 * still works, and audit details must stay verbatim so the trail is
 * faithful. Every CSV a LedgerFlow endpoint or download produces must
 * route each cell through {@link #sanitizeCell}.
 *
 * <p>Rule (exactly): if the cell, after stripping leading spaces/tabs,
 * starts with one of {@code = + - @}, or starts with a tab or carriage
 * return, prefix it with a single quote ({@code '}). The quote is the
 * OWASP-recommended neutraliser: the spreadsheet shows the original
 * text and evaluates nothing. Cells containing a comma, quote or
 * newline are additionally wrapped in double quotes per RFC 4180.
 * A leading {@code |} or {@code %} is also prefixed: some spreadsheet
 * locales treat them as formula starters too.
 */
public final class CsvSanitizer {

    private CsvSanitizer() {}

    /** Neutralise one CSV cell value. {@code null} becomes an empty cell. */
    public static String sanitizeCell(String value) {
        if (value == null) {
            return "";
        }
        String cell = value;
        // A cell STARTING with a tab or carriage return is itself a
        // formula starter (OWASP): check the first character before
        // skipping any whitespace.
        if (!cell.isEmpty() && (cell.charAt(0) == '\t' || cell.charAt(0) == '\r')) {
            cell = "'" + cell;
        } else {
            int i = 0;
            while (i < cell.length() && (cell.charAt(i) == ' ' || cell.charAt(i) == '\t')) {
                i++;
            }
            if (i < cell.length()) {
                char c = cell.charAt(i);
                if (c == '=' || c == '+' || c == '-' || c == '@'
                        || c == '\t' || c == '\r' || c == '|' || c == '%') {
                    cell = "'" + cell;
                }
            }
        }
        if (cell.indexOf(',') >= 0 || cell.indexOf('"') >= 0
                || cell.indexOf('\n') >= 0 || cell.indexOf('\r') >= 0) {
            cell = "\"" + cell.replace("\"", "\"\"") + "\"";
        }
        return cell;
    }

    /** One CSV record line from already-ordered cell values. */
    public static String toCsvRow(String... cells) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(sanitizeCell(cells[i]));
        }
        return out.toString();
    }
}
