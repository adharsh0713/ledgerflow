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
   persisted — no partial silent import.
2. Duplicate `statement_ref` inside one file is a validation error.
3. The file is identified by the **SHA-256 of its bytes**. Re-importing
   the same file returns the original import (`replayed: true`) with no
   new rows, matches or exceptions.
4. The original imported rows are preserved exactly as imported.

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
| Captured payment absent from the statement | UNMATCHED_INTERNAL exception (LOW) |

**Only unambiguous records are auto-matched.** A questionable match
becomes an exception for a human operator.

## Exceptions
- Lifecycle: OPEN → IN_REVIEW → RESOLVED. Resolution requires notes,
  records who resolved it and when, and writes an audit log entry.
- Historical postings are never edited to make reconciliation succeed.
