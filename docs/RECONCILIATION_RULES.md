# LedgerFlow — Reconciliation Rules

## Input
A CSV statement file with header:
`statement_ref,payment_ref,amount_paise,currency,value_date`
- `amount_paise`: integer paise (never a decimal amount).
- `currency`: `INR` only.
- `value_date`: `yyyy-MM-dd`.

## Import rules
1. The whole file is validated first. **Any** malformed row rejects the
   entire import with actionable errors (`line N: ...`) and nothing is
   persisted — no partial silent import. Parse errors are capped at
   100 in the message (`... and N more errors (showing first 100)`),
   so a bad 100k-row file cannot produce a multi-megabyte error string.
2. Duplicate `statement_ref` inside one file is a validation error.
3. The file is identified by the **SHA-256 of its bytes**. Re-importing
   the same file returns the original import (`replayed: true`) with no
   new rows, matches or exceptions.
4. The original imported rows are preserved exactly as imported.
   **Formula references are stored verbatim (Phase 5 rule).** A
   `payment_ref` such as `=2+5` or `@SUM(A1:A2)` is stored as the
   string it is, because matching is by exact string equality and
   rewriting the ref would break the match. The values are inert as
   strings: they are never evaluated, never passed to a spreadsheet
   engine, and Phase 4 edge-case CSVs prove formula refs match 0
   rows (9 exceptions, all UNMATCHED_EXTERNAL). The protection
   happens at **export**: any CSV we produce (audit export, and any
   future export) routes every cell through `CsvSanitizer`, which
   prefixes `'` to cells starting (after leading spaces/tabs) with
   `= + - @ | %` or with tab/CR, and RFC 4180-quotes cells
   containing comma/quote/newline. Never export a raw value that
   came from a statement or an audit row without sanitising it.
5. **Streaming, batched import (Phase 3).** The file is parsed line by
   line from the upload stream (`BufferedReader`; the whole file is
   never held in heap) while the SHA-256 is computed in the same pass.
   Rows are staged in batches of 500, each batch in its own
   transaction, with `processed_rows` persisted on the import record
   after every batch — so a failure has a resume point and an operator
   can watch progress via `GET /api/v1/reconciliation/imports/{id}`.
   A live `IN_PROGRESS` import re-uploaded is a 409
   (`IMPORT_IN_PROGRESS`); a stale `IN_PROGRESS` (older than 10 min)
   or `FAILED` import restarts cleanly, deleting only its own staged
   rows (derived data — lines, matches, exceptions) and re-staging
   from the beginning. If all rows were staged but completion never
   ran, the retry skips the batches and goes straight to completion.
   Candidate payments are preloaded once per batch (one `IN` query
   for ≤500 refs), never one query per row. Exact matching is done by
   the same `StatementMatcher` rules as before; a plain SQL equality
   join was deliberately not used because the match needs the ±2-day
   tolerance and the ambiguity rule, which an equality join cannot
   express without re-implementing the same logic (see the javadoc on
   `ReconciliationService`).
6. **Unmatched-internal scan is merchant/date-scoped (Phase 3).** The
   old scan loaded every CAPTURED/PARTIALLY_REFUNDED payment in the
   tenant; the new scan queries only payments whose `captured_at`
   falls in [min value_date − tolerance, max value_date + tolerance].
   Behaviour change: a captured payment whose capture date is far
   outside every statement row's value-date window is no longer
   reported as UNMATCHED_INTERNAL for that import (it could not match
   any row in the file anyway).
7. **Exception cap.** At most 1,000 exception rows are stored per
   import; the excess is counted in `suppressedExceptionCount` on the
   import record, so a pathological file cannot flood the exceptions
   table.

## Matching policy (deterministic — see ADR 0003)
A row matches an internal payment only if ALL hold:
1. Exactly **one** internal payment (CAPTURED / PARTIALLY_REFUNDED /
   REFUNDED) carries the row's `payment_ref`.
2. Statement amount == payment's **captured** amount (paise).
3. `value_date` is within **±2 days** of the capture date.

Outcomes:
| Situation | Outcome |
| --- | --- |
| All three hold | MATCHED (+ `ReconciliationMatch` row) |
| Amount differs | AMOUNT_MISMATCH exception (HIGH) |
| Date outside tolerance | DATE_MISMATCH exception (LOW) |
| No internal payment with that reference | UNMATCHED_EXTERNAL exception (MEDIUM) |
| More than one internal payment with that reference | AMBIGUOUS_MATCH exception (HIGH), never auto-matched |
| A payment already matched by an earlier row in this file | AMBIGUOUS_MATCH |
| A payment already matched by an earlier import (LF-009) | AMBIGUOUS_MATCH — never re-matched by a later file |
| Captured payment absent from the statement | UNMATCHED_INTERNAL exception (LOW) — unless already matched by an earlier import or already carrying an UNMATCHED_INTERNAL exception (LF-009: no duplicates, even after resolution) |

**Only unambiguous records are auto-matched.** A questionable match
becomes an exception for a human operator.

## Exceptions
- Lifecycle: OPEN → IN_REVIEW → RESOLVED. Resolution requires notes,
  records who resolved it and when, and writes an audit log entry.
- Historical postings are never edited to make reconciliation succeed.
