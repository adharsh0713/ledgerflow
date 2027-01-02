# LedgerFlow — API Reference

Base: `http://localhost:8080/api/v1`. Auth: cookie session (browser
console) or HTTP Basic with a real account (API clients). There are
no demo users: the seeded demo logins were disabled in V10, and the
demo is a per-visitor sandbox (below). All errors share one shape:
`{timestamp, status, error, message, path}` — and errors raised as
`ApiException` with a stable code also carry `code`
(e.g. `IDEMPOTENCY_IN_PROGRESS`, `IDEMPOTENCY_MISMATCH`).

## Demo sandbox (V10)

- `POST /api/v1/demo/sandbox` (public, no body, pre-auth like login)
  → 200 `{me, csrfToken, currentTenantId}` + `Set-Cookie: LF_SESSION`,
  the same shape as login. Creates a fresh sandbox tenant seeded
  through the service layer (3 merchants, 8 payments across states,
  one settlement batch, one statement import with two open
  exceptions) and signs the caller in as its operations manager.
  The sandbox operator's username/password are random and never
  returned; the cookie is the only credential. No platform role, no
  membership in any other tenant.
- Limits: 5 creations per hour per client IP (429 `RATE_LIMITED`
  beyond that); the sandbox expires after 24 hours (session stops
  authenticating, tenant and its data are purged); inside a sandbox
  at most 200 payments, 20 merchants and 10 statement imports
  (409 beyond that, seeded rows included), and statement files are
  capped at 1,000 rows.

## Authentication & MFA (TOTP, MFA)

Cookie-session login: `POST /api/v1/auth/login
{emailOrUsername, password}` → 200 `{me, csrfToken, currentTenantId}`
+ `Set-Cookie: LF_SESSION` (HttpOnly, SameSite, 12 h). Mutations
authenticated by the cookie need the `X-CSRF-Token` header. HTTP
Basic with the same DB credentials is kept for API clients and is
NOT gated by MFA (see below).

- `GET /api/v1/auth/csrf` → 200 `{csrfToken}`. Rotates the session's
  CSRF token and returns the raw token (only its hash is stored).
  The console fetches it before its first write after a page reload:
  the login-time token lives only in JS memory and the redirect to
  /console.html wipes it, so without this every console write 403s.
  A failed refresh is non-fatal client-side — the MFA challenge
  paths run without a session and keep working token-less. 401 with
  no session. No audit row: a token refresh is not an auth event.

When the password is right but a second factor is still required,
login returns 200 with NO session cookie:

`{mfaRequired: true, enrolmentRequired: false, challengeToken}` —
MFA is enabled for this user; complete it with the challenge below.
`{mfaRequired: true, enrolmentRequired: true, challengeToken}` — a
`PLATFORM_ADMIN` with no MFA enrolled; complete enrolment first.

- `POST /api/v1/auth/mfa/enroll {challengeToken?}` → 200
  `{otpauthUri, secret}`. Authenticated (session + CSRF) for opt-in
  enrolment, or with an ENROLMENT challenge token for the forced
  admin flow. The secret is shown once and stored only as an AES-GCM
  ciphertext. Already enabled → 409. No QR code is returned — paste
  the URI or the secret into any RFC 6238 authenticator app.
- `POST /api/v1/auth/mfa/verify {code, challengeToken?}` → 200
  `{recoveryCodes}` (10, shown once) for a session-authenticated
  enrolment; with a challenge token it also issues the session:
  `{me, csrfToken, currentTenantId, recoveryCodes}` + `Set-Cookie`.
  Wrong code → 401 `Invalid verification code`. No enrolment in
  progress → 400. Already enabled → 409 (re-verifying does not
  rotate the recovery codes).
- `POST /api/v1/auth/mfa/challenge {challengeToken, code}` → 200
  `{me, csrfToken, currentTenantId}` + `Set-Cookie`. Wrong, expired
  or already-used token, or wrong code → 401 `Invalid email or
  password` (the generic login wording; no account-existence leak).
  Challenge tokens live 10 minutes and are single-use.
- `POST /api/v1/auth/mfa/recover {challengeToken, recoveryCode}` →
  200 `{me, csrfToken, currentTenantId, mfaReEnrolmentRequired: true}`
  + `Set-Cookie`. Consumes one recovery code (format `XXXX-XXXX`),
  issues the session, and clears the TOTP enrolment — re-enrolment is
  required afterwards. A used or wrong code → 401 `Invalid email or
  password`.
- `GET /api/v1/auth/mfa/status` → 200 `{mfaEnabled, mfaRequired,
  recoveryCodesRemaining}`. Session-authenticated.
- `POST /api/v1/auth/mfa/disable {password, code}` → 200. Needs the
  password plus a current code; revokes the user's other sessions.
  `PLATFORM_ADMIN` → 403 (admins must keep MFA enabled). MFA off →
  409. Repeated wrong codes are rate-limited like the other TOTP
  paths (5 per `mfa:<user>|<ip>` in 15 min) and count toward the DB
  account lock.
- `POST /api/v1/platform/users/{userId}/mfa/reset` → 200.
  PLATFORM_ADMIN only. Break-glass: clears the user's MFA, recovery
  codes and outstanding challenges and revokes all their sessions
  (lost authenticator + no recovery codes left). Audited as
  `MFA_ADMIN_RESET`.

Rate limiting: failed TOTP / recovery / disable attempts count toward the
login rate limiter (5 per `mfa:<user>|<ip>` in 15 min) and the DB
account lock. Failures are recorded by `FailedAttemptRecorder` in its
own transaction (REQUIRES_NEW), so the DB count, the lock and the
audit row survive the 401 that follows; the in-transaction recording
used to roll back (zero failure audit rows; the 6th attempt with the
correct code succeeded). The MFA paths also
consult the DB lock directly, so the lock holds even when the
in-memory limiter key differs (varying client IP). TOTP is RFC 6238 (HMAC-SHA1, 30 s step, 6 digits, ±1
step window). Secret encryption key: `LEDGERFLOW_TOTP_ENCRYPTION_KEY`
(Base64, 32 bytes); unset → an ephemeral key is generated at startup
and enrolments do NOT survive a restart/redeploy — see
`docs/OPERATIONS.md`. HTTP Basic / API-credential auth has no TOTP
channel and is unchanged in v1 (residual risk T17 in
`docs/THREAT_MODEL.md`).

Password reset & invitations: `POST
/api/v1/auth/forgot-password {email}` → always 200, whether or not
the account exists (no account-existence leak). For a known account
the reset link is emailed (reset page
`{base-url}/login.html?token=<token>`, 1 hour, single-use, hash-only
storage); for an unknown email nothing is stored or sent. `POST
/api/v1/auth/reset-password {token, newPassword}` → 200, revokes all
sessions; a used/expired token → 400. Invitations are created/resent
under `/api/v1/tenants/{id}/members` (see Administration in the
console docs) and emailed the accept link
`{base-url}/login.html?invite=<token>` (7 days, single-use); the
create/resend response also carries the same link as `acceptUrl`, so
the inviter can deliver it by hand when mail is down — a mail failure
never fails the request. Mail provider: `ledgerflow.mail.provider`
(`log` default — sends recorded as `MAIL_SEND` lines, nothing
delivered; `smtp` — real SMTP from `LEDGERFLOW_MAIL_SMTP_*` env
vars; incomplete SMTP config fails fast at startup). No endpoint
shape changed; the only response-value change is
`acceptUrl`, which used to be the dead relative path
`/accept-invitation/<token>` (no console route ever served it) and
is now the working console URL.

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
  immediately, so a failed request never poisons its key: fix the cause
  and retry with the same key (LF-003). Retrying an above-threshold
  refund with the same key while its approval is pending returns 202
  with the same approval id. See `docs/RETRY_POLICY.md` for the retry
  rules.

The request hash is a canonical JSON hash (v2) of all
business-significant fields, including currency. Requests stored before
Phase 2 keep validating under their original ad-hoc hash (v1).

## Merchants
```bash
POST /api/v1/merchants            # OPERATOR
{"merchantCode":"ACME-RETAIL","name":"Acme Retail","email":"ops@acme.example"}
# -> 201 {id, merchantCode, name, email, status, createdAt}

GET /api/v1/merchants/{id}        # any role
GET /api/v1/merchants/{id}/ledger?page=0&size=100 # any role
# -> {merchantId, merchantPayableBalancePaise, merchantPayableBalance,
#     entries:[...], totalEntries} — balance is a SQL aggregate over
#     every Merchant Payable line (not a sum over a loaded page), and
#     entries are paged (default size 100, max 100; see Pagination).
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
GET  /api/v1/payments/timeline?merchantId=..&status=CAPTURED&cursor=..&size=20
     # keyset (cursor) pagination for the high-volume timeline path.
     # cursor is an opaque base64url token for (createdAt, id) of the
     # last row seen; the response is {content, size, nextCursor} and a
     # missing nextCursor means the end of the timeline. An invalid
     # cursor is a 400. Pages are stable under concurrent inserts
     # (offset pages can skip or repeat rows); size is clamped to 100.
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

## Pagination, rate limiting, and degraded mode (Phase 3)

**Pagination.** Every list endpoint takes `page`/`size` and clamps
`size` to a maximum of **100** (`Pagination.MAX_PAGE_SIZE`); a request
above the max is served at 100, never 400 and never unbounded. A
negative page is treated as 0; `size < 1` falls back to the default
(20). The merchant ledger defaults to size 100 and returns
`totalEntries` alongside the page; the settlement response caps
`items` at 100 while `itemCount` stays the true total. The payments
timeline additionally offers keyset pagination (see Payments above),
as do the settlement list and the reconciliation import list:
newest first (`createdAt` desc, `id` desc),
`{content, size, nextCursor}`, a missing `nextCursor` means the end,
size clamped to 1..100 like the timeline, and an invalid cursor or
status filter is a 400 in the standard error shape. Cursors are
opaque; do not parse them.

**Rate limiting.** Fixed-window, in-memory, per actor (session user
or Basic-auth principal, falling back to client IP):

| Endpoint | Limit |
| --- | --- |
| Login | 5 failed attempts / 15 min + DB lock (`LoginRateLimiter`, Phase 1) |
| Statement uploads (`POST /api/v1/reconciliation/imports`) | 10 / min |
| Payment creates | 600 / min |
| Expensive lists (`/payments`, `/payments/timeline`, ledger, exceptions, settlements, payouts, audit logs, merchants, reconciliation imports list, overview aggregates) | 1,200 / min |

Over the limit: **429** with code `RATE_LIMITED` and a `Retry-After`
header in seconds. The limiter is per JVM instance; it is not shared
across replicas (see Limitations).

**Pool exhaustion as a 503.** Hikari is configured with
`connection-timeout: 5000` ms and `minimum-idle: 2` (pool size 10).
When the pool cannot hand out a connection, the error is a **503**
with code `POOL_EXHAUSTED` (degraded mode — retry later), not a 500
and not an unbounded queue. Any other transaction-creation failure
is still a 500, so a real bug is not disguised as degradation. See
`docs/OPERATIONS.md`.

**Upload bounds.** Multipart `max-file-size` / `max-request-size`
are 20 MB (a 100k-row statement CSV is ~12 MB).

**JSON body-size cap.** JSON request bodies on
`/api/v1/**` (including `/api/v1/auth/**`) are capped at **1 MB**
(`ledgerflow.http.max-json-body-size`, default `1MB`). The cap is
enforced by `JsonRequestBodySizeFilter`, which runs first in the
security chain: a declared `Content-Length` over the cap is rejected
without reading a byte, and a chunked/unknown-length body is rejected
as soon as the read passes the cap, so no more than 1 MB + 1 byte is
ever buffered. Over the cap: **413** with code
`REQUEST_BODY_TOO_LARGE` and the standard error shape
(`correlationId` + `X-Correlation-Id` header). A malformed
Content-Type charset (e.g. `charset=bogus`) is a **400**
`Invalid character set in Content-Type header`, same error shape
without a `code` field — it used to escape as a 500 from the
cached-body reader. The cap sits ~250x
above the largest legitimate JSON body (the largest bounded string
field in any request DTO is 2,000 chars; see the filter javadoc).
Multipart uploads keep their separate 20 MB cap; GETs, non-JSON
bodies and the static console are unaffected.
```bash
POST /api/v1/settlements          # OPERATOR, Idempotency-Key supported
{"merchantId":"<uuid>","periodStart":"2026-12-01","periodEnd":"2026-12-03"}
# -> 201 {id, batchRef, merchantId, periodStart, periodEnd, status:"COMPLETED",
#         grossAmountPaise, feeAmountPaise, refundAmountPaise, netPayablePaise,
#         itemCount, items:[{paymentId, merchantReference, gross, fee, refund, net}],
#         cutoffAt, cutoffTimezone:"Asia/Kolkata",
#         cutoffPolicy:"PERIOD_END_23_59_59_ASIA_KOLKATA", createdAt}

GET /api/v1/settlements?merchantId=..&status=COMPLETED&cursor=..&size=20
     # any role, keyset list newest first (see Pagination). Rows are
     # summaries without items: {id, batchRef, merchantId, status,
     # grossAmountPaise, feeAmountPaise, refundAmountPaise,
     # netPayablePaise, itemCount, periodStart, periodEnd, createdAt,
     # payoutStatus, payoutAttemptCount}. payoutStatus is the LATEST
     # payout attempt's status (PENDING/SUCCEEDED/FAILED) or "NONE"
     # when no payout was attempted — a COMPLETED batch with
     # payoutStatus NONE is built, not paid out. Merchant viewers see
     # only their assigned merchants (same scoping as the payments
     # list; an unassigned merchantId is a 404). status must name a
     # SettlementStatus (PENDING/PROCESSED/COMPLETED/FAILED) or 400.

GET /api/v1/settlements/{id}      # any role — {id} is the batch UUID or the batch reference (STL-...); unknown either way → 404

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

Sweep semantics (LF-014): eligibility is bounded by the cutoff
(periodEnd 23:59:59 Asia/Kolkata, or explicit cutoffAt), not by
periodStart. A batch therefore sweeps every unsettled captured
payment up to the cutoff, including payments captured before
periodStart that no earlier batch settled; periodStart/periodEnd
label the batch and key duplicate detection. No payment is ever
allocated to two batches.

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
# -> 201 {id, fileName, fileHash, status, totalRows, processedRows,
#         matchedCount, exceptionCount, suppressedExceptionCount,
#         replayed:false, createdAt}
# status is IN_PROGRESS while batches run, COMPLETED when every row is
# staged and matched, FAILED with errorMessage on failure. A live
# IN_PROGRESS import re-uploaded -> 409 IMPORT_IN_PROGRESS; a stale
# IN_PROGRESS (>10 min) or FAILED import restarts cleanly, deleting
# only its staged rows. Re-importing the same file -> 200,
# replayed:true, same id. Exception rows are capped at 1,000 per
# import; the excess is counted in suppressedExceptionCount.

GET /api/v1/reconciliation/imports?status=COMPLETED&cursor=..&size=20
     # keyset list newest first (see Pagination), same row shape as
     # the detail read with replayed:false. Authorization matches the
     # detail read: reconciliation.read is required, which merchant
     # viewers do not hold — imports are tenant-level records with no
     # merchant attribution, so a merchant viewer gets 403 here
     # exactly as on GET /imports/{id}. status must be IN_PROGRESS,
     # COMPLETED or FAILED, or 400.
GET /api/v1/reconciliation/imports/{id}              # any role (reconciliation.read; merchant viewers 403)
GET /api/v1/reconciliation/exceptions?status=OPEN&page=0&size=20
POST /api/v1/reconciliation/exceptions/{id}/resolve  # OPERATOR only (auditor is read-only)
{"resolutionNotes":"...","assignedTo":"operator"}    # -> status RESOLVED

# Upload gates (Phase 5): file must have a .csv extension and a
# content type of text/csv, application/csv, text/plain,
# application/vnd.ms-excel or application/octet-stream (missing
# content type accepted); otherwise 415 UNSUPPORTED_MEDIA_TYPE.
# Over 20 MB -> 413 UPLOAD_TOO_LARGE.
```

## Overview aggregates
```bash
GET /api/v1/overview/aggregates?merchantId=..   # any role (reports.read)
# -> 200 {asOf, currency:"INR", merchantId, totalPayments,
#         createdCount, authorizedCount, capturedCount,
#         partiallyRefundedCount,
#         refundedCount, voidedCount, readyToSettleCount,
#         readyToSettleNetPayablePaise, merchantPayableBalancePaise,
#         openExceptions, settlementsCount,
#         settlementsCompletedNetPaise, importsCount}
```
Server-side aggregates over the whole scope (five aggregate queries,
no loaded rows) — the console overview no longer sums a loaded page.
Scope is the caller's tenant, narrowed exactly as the payments list
narrows: a merchant viewer is always restricted to their assigned
merchants (combined when no `merchantId` is given; an unassigned
`merchantId` is a 404; no assignment means all zeros), and
`merchantId` echoes the requested merchant or `null`. An unknown
`merchantId` for an operator/auditor yields zeros, matching the
payments list's empty page. All money is integer paise.

Definitions:
- `totalPayments` and the `*Count` payment fields are **current-state**
  counts: a captured-then-refunded payment counts under
  `refundedCount`, not `capturedCount`. FAILED payments
  count only in `totalPayments`.
- **Ready to settle** = CAPTURED or PARTIALLY_REFUNDED with no
  settlement batch yet (settlement eligibility without a period
  cutoff; already-settled payments are excluded even though they are
  still CAPTURED). `readyToSettleNetPayablePaise` sums each such
  payment's `netPayablePaise`: captured − fee − (refunded − feeRefund),
  where feeRefund is the 2% fee on the refunded total, rounded
  half-up per payment.
- `merchantPayableBalancePaise` is the **ledger** Merchant Payable
  (account 2000) balance, credits minus debits, from the same SQL
  aggregate as the merchant ledger read — what the ledger says is
  owed, which falls as batches settle. Tenant-wide it is exactly the
  sum of the per-merchant balances (manual-adjustment entries, keyed
  by adjustment id, are excluded in both, as in the ledger read).
- `settlementsCount` counts batches in every status;
  `settlementsCompletedNetPaise` sums `netPayablePaise` over
  COMPLETED batches only (a batch whose payout later succeeded stays
  COMPLETED and stays counted — a historical batch total, not an
  outstanding amount).
- `openExceptions` counts OPEN reconciliation exceptions. When the
  scope is narrowed to merchants, only exceptions whose payment
  belongs to an in-scope merchant count; payment-less exceptions
  (unmatched statement rows) are not attributable to a merchant.
  Unscoped, every OPEN exception in the tenant counts.
- `importsCount` counts statement imports in the tenant. Imports
  carry no merchant, so a `merchantId` filter does not narrow it;
  a merchant-scoped caller receives 0 because they hold no
  `reconciliation.read` (same restriction as the import list/detail).

## Approvals (maker-checker)
```bash
GET  /api/v1/adjustments?status=PENDING        # manual adjustments
POST /api/v1/adjustments                       # propose (maker)
POST /api/v1/adjustments/{id}/approve          # checker, not the maker
POST /api/v1/adjustments/{id}/reject
GET  /api/v1/refunds/approvals?status=PENDING  # high-value refunds
POST /api/v1/refunds/approvals/{id}/approve
POST /api/v1/refunds/approvals/{id}/reject
```
A refund above the approval threshold answers **202** with a
structured body: the standard shape plus `code:"APPROVAL_REQUIRED"`,
`approvalId`, and `approvalStatus:"PENDING"` — clients must not parse
the message prose. Self-approval is 403 and is audit-logged as denied.
Authorize accepts no `amountPaise` (400 if sent): authorisation is
always for the full payment amount. Statement CSV accepts RFC 4180
quoting and a UTF-8 BOM header.

## Audit (Phase 5)
```bash
GET /api/v1/tenants/{tenantId}/audit-events?page=0&size=20  # AUDIT_READ (auditor), paginated, newest first
GET /api/v1/tenants/{tenantId}/audit-events.csv             # AUDIT_EXPORT (auditor), newest 1,000 rows,
                                                                  # Content-Disposition: attachment, every cell
                                                                  # formula-sanitised (see docs/SECURITY.md)
# Read-only: neither endpoint can mutate the append-only audit log.
```

## Status codes
201 created, 200 ok, 202 accepted (refund awaiting approval),
400 validation / no eligible payments / malformed
statement / invalid cursor or status filter on a list endpoint, 401 unauthenticated, 403 wrong role,
404 not found (including unmatched `/api/v1/**` paths — fixed in
Phase 5; they previously fell into the catch-all 500), 409 conflict (invalid transition, duplicate idempotency
key with a different body, duplicate settlement, refund after settlement,
idempotency key in progress, second successful payout, payout on a
FAILED batch, live import already in progress), 413 JSON body too
large (`REQUEST_BODY_TOO_LARGE`, over the 1 MB cap) or upload too
large (`UPLOAD_TOO_LARGE`, over the 20 MB multipart cap),
415 unsupported media type, 422 simulated processor
failure, 429 rate limited (`RATE_LIMITED`, `Retry-After` header),
500 generic server error (body carries a correlationId only, never
the exception message), 503 pool exhausted (`POOL_EXHAUSTED` — degraded mode, retry later).

## Retry taxonomy (summary)

No retry: validation (400), unauthorised/forbidden (401/403), invalid
transition / business conflict (409), idempotency mismatch (409).
Limited retry of the whole transaction, with jitter and a bound of 3
attempts: deadlock victim / serialization failure (SQLSTATE 40P01 /
40001). Caller may retry with the same idempotency key after a
connection reset before a known commit, or while a key is IN_PROGRESS.
Database unavailable: bounded exponential backoff; never a faked
success. Full rules: `docs/RETRY_POLICY.md`.
