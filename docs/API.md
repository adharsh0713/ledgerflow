# LedgerFlow — API Reference

Base: `http://localhost:8080/api/v1`. Auth: HTTP Basic.
Demo users: `operator/operator` (OPERATOR), `auditor/auditor` (AUDITOR),
`merchant/merchant` (MERCHANT_VIEWER). All errors share one shape:
`{timestamp, status, error, message, path}` — and errors raised as
`ApiException` with a stable code also carry `code`
(e.g. `IDEMPOTENCY_IN_PROGRESS`, `IDEMPOTENCY_MISMATCH`).

## Idempotency

Every write accepts an `Idempotency-Key` header. Scope is
`(tenant_id, idempotency_key, merchant/payment scope, operation)`.

- New key: the key is reserved (IN_PROGRESS) before the operation runs.
- Same key + same request body + completed: the STORED status and body
  are returned (a replay of a 201 create returns 201).
- Same key + different body: 409 `IDEMPOTENCY_MISMATCH`.
- Same key + same body while the first request is still running:
  409 `IDEMPOTENCY_IN_PROGRESS` — no second operation is started;
  retry with the same key to receive the stored result.
- A key whose claim was left IN_PROGRESS by a crash can be reclaimed
  after a 10-minute lease; a rolled-back transaction releases its claim
  immediately. See `docs/RETRY_POLICY.md` for the retry rules.

The request hash is a canonical JSON hash (v2) of all
business-significant fields, including currency. Requests stored before
Phase 2 keep validating under their original ad-hoc hash (v1).

## Merchants
```bash
POST /api/v1/merchants            # OPERATOR
{"merchantCode":"ACME-RETAIL","name":"Acme Retail","email":"ops@acme.example"}
# -> 201 {id, merchantCode, name, email, status, createdAt}

GET /api/v1/merchants/{id}        # any role
GET /api/v1/merchants/{id}/ledger # any role -> {merchantId, merchantPayableBalancePaise,
                                  #   merchantPayableBalance, entries:[...]}
```

## Payments
```bash
POST /api/v1/payments             # OPERATOR, Idempotency-Key header supported
{"merchantId":"<uuid>","merchantReference":"PAY-001","amountPaise":10000}
# -> 201 {id, merchantId, merchantReference, amountPaise, currency:"INR",
#         status:"CREATED", capturedPaise:0, refundedPaise:0, feePaise:0,
#         refundablePaise:0, netPayablePaise:0, ...}

POST /api/v1/payments/{id}/authorize   # OPERATOR  {} -> status AUTHORIZED
POST /api/v1/payments/{id}/capture     # OPERATOR  {} or {"amountPaise":10000}
POST /api/v1/payments/{id}/refund      # OPERATOR  {"amountPaise":5000}
POST /api/v1/payments/{id}/void        # OPERATOR  (AUTHORIZED only)
GET  /api/v1/payments/{id}             # any role
GET  /api/v1/payments?merchantId=..&status=CAPTURED&page=0&size=20
```
`{"simulateFailure":true}` on authorize/capture/refund makes the simulated
processor fail that attempt (payment stays in its previous state, except a
failed authorisation moves it to FAILED).

A refund above the tenant approval threshold (default 500,000 paise)
does not execute: it returns 202 with an approval id, and a different
Operations Manager must approve it (`POST /api/v1/refunds/approvals/{id}/approve`).
Retrying the original refund request after approval replays the executed
refund. A retry before approval returns 202 referencing the same pending
approval, not a second one.

## Settlements
```bash
POST /api/v1/settlements          # OPERATOR, Idempotency-Key supported
{"merchantId":"<uuid>","periodStart":"2026-12-01","periodEnd":"2026-12-03"}
# -> 201 {id, batchRef, merchantId, periodStart, periodEnd, status:"COMPLETED",
#         grossAmountPaise, feeAmountPaise, refundAmountPaise, netPayablePaise,
#         itemCount, items:[{paymentId, merchantReference, gross, fee, refund, net}],
#         cutoffAt, cutoffTimezone:"Asia/Kolkata",
#         cutoffPolicy:"PERIOD_END_23_59_59_ASIA_KOLKATA", createdAt}

GET /api/v1/settlements/{id}      # any role

POST /api/v1/settlements/preview  # OPERATOR, AUDITOR, MERCHANT_VIEWER (own merchant)
{"merchantId":"<uuid>","periodStart":"2026-12-01","periodEnd":"2026-12-03"}
# -> 200 the items, gross, fee, refund and net that WOULD be included,
#    with the resolved cutoff. Creates nothing, posts nothing.
```

Settlement periods are interpreted in **Asia/Kolkata**: the default
cutoff is period-end 23:59:59 Asia/Kolkata (18:29:59 UTC), stored on the
batch as `cutoffAt` + `cutoffTimezone` + `cutoffPolicy`. An explicit
`cutoffAt` in the request is honoured as-is and recorded as
`EXPLICIT_INSTANT`. Batches created before Phase 2 keep
`cutoffTimezone:"UTC"`, `cutoffPolicy:"LEGACY_UTC_PERIOD_END"`.

Replaying a settlement creation with the same key returns the ORIGINAL
batch (201), not a 409, with no second allocation. A second creation for
the same merchant and period with a different key is a 409.

## Payouts (simulated)

No real bank payout exists in v1; attempts are simulated, mirroring
`simulateFailure` on payment commands. Attempt history is preserved;
the payout ledger posting (Dr Settlement Clearing / Cr Processor
Receivable) is made exactly once, on the single SUCCEEDED attempt.

```bash
POST /api/v1/settlements/{id}/payouts          # OPERATOR, Idempotency-Key supported
{} or {"simulateFailure":true}
# -> 201 {id, settlementBatchId, attemptNumber, status:"SUCCEEDED"|"FAILED",
#         amountPaise, failureReason, createdAt}
# A failed attempt can be retried by creating a new one. A second
# SUCCEEDED attempt for the same batch is a 409.

GET  /api/v1/settlements/{id}/payouts          # any role, oldest first

POST /api/v1/settlements/{id}/payouts/abandon  # OPERATOR
# -> 200 the batch with status:"FAILED". Requires at least one FAILED
#    attempt and no SUCCEEDED attempt. FAILED is terminal: no further
#    payout attempts are accepted for that batch.
```

## Reconciliation
```bash
POST /api/v1/reconciliation/imports   # OPERATOR, multipart form, field "file"
# -> 201 {id, fileName, fileHash, status, totalRows, matchedCount,
#         exceptionCount, replayed:false, createdAt}
# Re-importing the same file -> 200, replayed:true, same id.

GET /api/v1/reconciliation/imports/{id}              # any role
GET /api/v1/reconciliation/exceptions?status=OPEN&page=0&size=20
POST /api/v1/reconciliation/exceptions/{id}/resolve  # OPERATOR only (auditor is read-only)
{"resolutionNotes":"...","assignedTo":"operator"}    # -> status RESOLVED
```

## Status codes
201 created, 200 ok, 202 accepted (refund awaiting approval),
400 validation / no eligible payments / malformed
statement, 401 unauthenticated, 403 wrong role, 404 not found,
409 conflict (invalid transition, duplicate idempotency key with a
different body, duplicate settlement, refund after settlement,
idempotency key in progress, second successful payout, payout on a
FAILED batch), 422 simulated processor failure.

## Retry taxonomy (summary)

No retry: validation (400), unauthorised/forbidden (401/403), invalid
transition / business conflict (409), idempotency mismatch (409).
Limited retry of the whole transaction, with jitter and a bound of 3
attempts: deadlock victim / serialization failure (SQLSTATE 40P01 /
40001). Caller may retry with the same idempotency key after a
connection reset before a known commit, or while a key is IN_PROGRESS.
Database unavailable: bounded exponential backoff; never a faked
success. Full rules: `docs/RETRY_POLICY.md`.
