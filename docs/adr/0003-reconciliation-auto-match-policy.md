# ADR 0003 — Auto-match only unambiguous records

## Status
Accepted.

## Context
Reconciliation matches external statement rows to internal payments.
A wrong automatic match hides a real discrepancy — worse than no match.

## Decision
- Auto-match only when reference, amount (paise) and value date
  (±2 days) all agree **and** exactly one internal payment carries the
  reference.
- Every other outcome becomes a `ReconciliationException` for a human
  operator: amount mismatch, date mismatch, unmatched internal/external,
  ambiguous (multiple candidates, or a payment already matched by
  another row in the same file).
- Exceptions are never auto-resolved; resolution requires notes, an
  actor and a timestamp, and is audit-logged.
- The original statement rows are preserved exactly as imported.

## Alternatives considered
- **Fuzzy matching (amount tolerance, date tolerance, name matching):**
  more matches, but silent wrong matches. Rejected for v1; could be
  added later as a *suggested* match that still needs human approval.
- **Auto-matching on reference alone:** rejected — a reference collision
  across merchants would silently match the wrong payment.

## Consequences
- More exceptions than a fuzzy system, but every exception is a real
  signal, and every match is trustworthy.
- Operators must work the exception queue; that is the intended workflow.
