# LedgerFlow — Product Requirements Document

## 1. Problem
Merchants who accept card payments need to know, exactly and provably:
how much was captured, how much fee was taken, how much is payable to
them, and whether the money the processor says it settled matches the
money the merchant's own records say it should be. In real systems this
is done with a double-entry ledger, settlement batches and reconciliation
against bank statements. Getting any of it wrong — a duplicate posting, a
refund that exceeds the capture, a settlement that pays the same
transaction twice — is a financial error, not a cosmetic bug.

## 2. Product
LedgerFlow is a **simulated** payment-processor settlement system. It
models the full flow — payment → authorisation → capture → ledger posting
→ settlement → statement reconciliation → exception resolution — with the
correctness properties a real financial system needs, on synthetic data.

## 3. Non-goals (explicit)
- Not a real payment gateway; no live card processing, no Visa/bank integration.
- No real card numbers, CVVs or credentials. Not PCI DSS certified.
- Not a distributed payment network, not a blockchain system.
- Single currency (INR) in v1; no multi-currency, no FX.
- No elaborate frontend: a minimal API-first product; the backend is the product.

## 4. Users and roles
| Role | Can do |
| --- | --- |
| OPERATOR | Everything: create merchants/payments, authorise/capture/refund, settle, import statements, resolve exceptions. |
| AUDITOR | Read everything, resolve exceptions. Cannot move money. |
| MERCHANT_VIEWER | Read merchant data and ledger. Cannot move money. |

## 5. Functional requirements
See the brief §4.7: (A) merchant & payment management with a strict
lifecycle, (B) double-entry ledger, (C) idempotency, (D) concurrency
correctness, (E) settlement engine, (F) reconciliation engine,
(G) exception & audit management, (H) reporting/dashboard via the API.

## 6. Non-functional requirements
- **Correctness over speed:** a failed posting rolls back the business change.
- **Determinism:** same eligible input + same config = same settlement result.
- **Auditability:** every important change has an actor + timestamp; posted
  entries are never edited or deleted.
- **Testability:** unit tests for pure logic; Testcontainers integration
  tests against real PostgreSQL for every database semantic that matters.

## 7. Definition of Done
A user can create a simulated payment, capture it, get balanced ledger
postings, calculate merchant settlement, import an external statement,
identify discrepancies, and resolve them with a complete audit trail.
Concurrent retries and failures cannot silently corrupt the financial state.
