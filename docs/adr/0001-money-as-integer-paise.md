# ADR 0001 — Money as integer paise (`long`)

## Status
Accepted.

## Context
Financial amounts must be exact. Binary floating point (`float`/`double`)
cannot represent most decimal values exactly (0.1 + 0.2 != 0.3), so using
it for money silently creates or destroys paise — unacceptable in a ledger.

## Decision
- All money is stored and computed as integer minor units: **paise**
  (`long`, 1 INR = 100 paise), single currency INR in v1.
- The only conversion point is presentation (`Money.format`), never
  storage or arithmetic.
- Fees are computed in integer arithmetic with explicit rounding:
  `fee = (amount * 2 + 50) / 100` (round half-up).

## Consequences
- Exact arithmetic everywhere; no rounding drift in the ledger.
- Amounts must be validated as integers at the API boundary (the CSV
  parser rejects `100.50` with a line number).
- A future multi-currency version needs a currency field per amount and
  per-entry currency checks (the schema already carries `currency`).
