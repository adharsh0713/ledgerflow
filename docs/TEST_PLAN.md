# LedgerFlow — Test Plan

## Unit tests (no database, no Docker) — `mvn test -Dtest='!LedgerFlowIntegrationTest,!TenantIsolationIntegrationTest,!ReliabilityIntegrationTest'`
| Test | What it proves |
| --- | --- |
| `MoneyTest` | 2% fee, half-up rounding, ₹100 → ₹2 fee / ₹98 net, negative rejected; split-refund fee reversal is per-call (two 25-paise refunds reverse 2, fee-on-total(50) is 1); **Phase 5:** amount bound — fee at exactly 10,000,000,000 paise is 200,000,000 / net 9,800,000,000, and `Long.MAX_VALUE` is rejected |
| `PaymentStatusTest` | happy-path transitions allowed; invalid transitions rejected |
| `StatementMatcherTest` | exact match, date tolerance, amount/date mismatch, unmatched, ambiguous never auto-matched |
| `IdempotencyServiceTest` | same body → same hash; different body → different hash; canonical (v2) hash is field-order independent and includes currency; null amount hashes differently from any amount; legacy (v1) concat reproduces the old values |
| `RetryHelperTest` | deadlock (40P01) and serialization failure (40001) retried up to 3 attempts with growing backoff; business conflict, validation error and plain unique violation never retried |
| `SettlementCutoffTest` | default cutoff is period-end 23:59:59 Asia/Kolkata (2026-12-03 → 18:29:59 UTC); explicit cutoff honoured and recorded |
| `ReconciliationServiceValidationTest` | header, integer amount, date format, duplicate ref, empty file — all rejected with line numbers |
| `ReconciliationServiceStreamingTest` (Phase 3) | streaming parse of a 10k-row file; duplicate-ref rejection with line number; 150 bad rows → error message capped ("showing first 100", "50 more errors", < 20,000 chars) |
| `LedgerServiceTest` (Phase 3: new test) | `merchantLedgerBalanceComesFromAggregateNotFirstThousandPayments` — balance comes from the SQL aggregate (399,596,299) while the loaded page sums to 49,000; red evidence was the measured old-code balance 23,609,925 on the same dataset |
| `PaymentTimelineTest` (Phase 3) | keyset cursor round-trip (last row's createdAt+id), partial last page has no next cursor, invalid cursor → 400, page size clamped to 100 |
| `PaginationTest` (Phase 3) | size clamped to 100, negative page → 0, size < 1 → default |
| `ApiRateLimiterTest` (Phase 3) | limit enforced, separate keys independent, window expiry, 429 with code `RATE_LIMITED` |
| `GlobalExceptionHandlerTest` (Phase 3: +2 tests; **Phase 5: +5 tests**) | pool-exhaustion cause chain → 503 `POOL_EXHAUSTED`; non-pool `CannotCreateTransactionException` stays 500 (red-green: the first handler version mapped every transaction failure to 503 and this test failed on it); **Phase 5:** unmatched path → 404 (not 500), `NoHandlerFoundException` → 404, oversize upload → 413 `UPLOAD_TOO_LARGE`, generic multipart failure → 400, catch-all logs through the redactor (proves `hunter2` / `sk_live_abc123` absent from log output and the correlationId present); oversize JSON body → 413 `REQUEST_BODY_TOO_LARGE` with the 1 MB message and a correlationId |
| `CsvSanitizerTest` (**Phase 5, new**) | `= + - @ \| %` starters prefixed, leading spaces/tabs skipped before the check, tab/CR starters neutralised (CR cell also RFC 4180-quoted), plain values untouched, comma/quote/newline quoted |
| `LogRedactorTest` (**Phase 5, new**) | `password`/`token`/`api_key`/`Authorization: Bearer` masked, `sk_live_` secret masked, BCrypt hash masked, CR/LF stripped (log injection), public `ak_...` ids not masked |
| `ReconciliationUploadValidationTest` (**Phase 5, new**) | `.csv` accepted, `.txt` → 415, wrong content type → 415, missing content type accepted (curl), uppercase `.CSV` accepted |
| `BasicAuthFailureAuditEntryPointTest` (**Phase 5, new**) | Basic 401 audited as `LOGIN_FAILED` with no user id and no password, no `Authorization` header → not audited, audit failure never breaks the 401, failure counts towards the login rate limiter |
| `ReportingServiceAuditExportTest` (**Phase 5, new**) | export requires `AUDIT_EXPORT` (MERCHANT_VIEWER denied), newest-first ordering, 1,000-row cap, formula cells sanitised in the output |
| `AuthServiceTest` (**Phase 5: +1 test**) | failed-login audit row never carries the user id, whether or not the account exists |
| `FixtureOracleTest` (Phase 4) | independent oracle: hand-computed demo totals (gross 85000 / fee 1700 / net 83300), 2% half-up fee edges, per-call split-refund reversal (two 25-paise refunds reverse 2, fee-on-total(50) is 1), full refund leaves 0 payable, Northwind settlement net 88200, uncaptured payments contribute 0 |
| `FixturePlanTest` (Phase 4) | same seed → identical load plan, different seed → different plan, load counts, smoke = the three-payment golden set, demo names `demo-acme`/`ACME-RETAIL`/`PAY-DEMO-001` with hand-verified tenant totals, security profile shares names/refs across two tenants |
| `FixtureCliArgsTest` (Phase 4) | the doc's exact command shape parses (`fixtures --seed 42 --tenants 3 --payments 10000`), `--profile load-10k`, `fixtures reset --namespace demo`, unknown command/profile rejected, default namespace = profile name |
| `OutboxServiceTest` (11) | claim stamps CLAIMED + worker id + 5-minute lease + attempt+1; empty when nothing claimable; expired-lease CLAIMED row reclaimed; claim SQL text asserts `FOR UPDATE SKIP LOCKED`, the expired-lease predicate and oldest-first ordering; complete marks DONE only for the claiming worker (red-green verified: guard removed → 1 failure) and refuses another worker / non-CLAIMED; fail returns to PENDING with the lease released, FAILED at 5 attempts (never deleted), refuses another worker |
| `OutboxWorkerTest` (8) | poll delivers + completes a claimed event and clears the tenant holder; stops at batch-size; visits every tenant when nothing is claimable; delivery failure → fail, never complete; claim failure in one tenant does not stall the next; disabled → nothing touched; no tenants → nothing claimed; stale complete leaves the event alone |
| `JsonRequestBodySizeFilterTest` (new, 8) | declared length over the cap → 413 `REQUEST_BODY_TOO_LARGE` with the standard error shape (code, correlationId in body and `X-Correlation-Id` header); chunked/unknown-length body over the cap → 413; body at exactly the limit passes with bytes intact downstream; normal small JSON passes unchanged; multipart, GETs, non-`/api/v1/**` paths and `+json` content types behave as specified (`+json` is capped) |
| `TotpServiceTest` (new, 5) | RFC 6238 Appendix B vectors for the ASCII secret "12345678901234567890" (287082 / 081804 / 050471 / 005924 / 279037 / 353130 — the 8-digit values cross-checked against an independent Python HMAC computation before the test was written); Base32 round-trip; generated secrets unique across 100 enrolments; otpauth URI shape; ±1-step window accepted, ±2 rejected, short/null/wrong codes rejected |
| `TotpSecretEncryptionTest` (new, 5) | AES-GCM round-trip; two encryptions of the same secret differ (fresh IV); tampered ciphertext fails closed; wrong key fails closed (the ephemeral-key-after-restart case); unset key → ephemeral; malformed key (not Base64 / 16 bytes) fails fast at startup |
| `MfaServiceTest` (new, 25) | enrol returns the otpauth URI + secret and stores only the ciphertext, MFA still off; re-enrol overwrites the pending secret; enrol when enabled → 409; verify without enrolment → 400; wrong code → 401 and MFA stays off; correct code enables MFA and issues 10 unique recovery codes in `XXXX-XXXX` form stored only as BCrypt hashes; adjacent-step code accepted; challenge with a correct code issues a session (red-green verified: bypassing verification makes the wrong-code test fail); wrong/unknown/expired/used challenge token → generic 401 and no session issued; ENROLMENT challenge cannot be used as a login challenge; challenge fails when MFA was cleared after issue; recovery code works once then is consumed (red-green verified: dropping the used-flag write fails the test) and clears the enrolment, forcing re-enrolment; wrong recovery code → generic 401 and enrolment intact; recovery codes case-insensitive; 5 bad codes lock the MFA key out (even the correct code is then refused) and lock the DB account; disable needs password + code and revokes other sessions; disable forbidden for PLATFORM_ADMIN (403); disable when off → 409; admin reset clears MFA + challenges and revokes sessions; admin reset for unknown user → 404; forced-enrolment challenge flow issues a session after verify and the challenge is consumed; status for unknown user → 401 |
| `AuthServiceTest` (+3 tests) | login with MFA enabled returns a LOGIN challenge and issues no session (`sessionRepository.save` never called); login for a PLATFORM_ADMIN without MFA returns an ENROLMENT challenge and no session; login for a non-admin without MFA issues a session as before |
| `AuthServiceTest` (+3 tests) | forgot-password for an existing user calls the mail service exactly once and the emailed token hashes to the stored token hash (red-green verified: removing the mail call fails the test); forgot-password for an unknown email sends nothing, stores nothing and still succeeds; forgot-password still succeeds when the mail service throws (the always-200 contract is defended at the call site, not only in `MailService`) |
| `FailedAttemptRecorderTest` (new, 4) | record increments `failedLoginCount`, writes the audit row with a null entity id and the IP in metadata, and does not lock below 5 failures; record at 5 failures sets `lockedUntil` ~15 min ahead; record with a null/unknown user still records the limiter failure and the audit row; `record` is `@Transactional(propagation = REQUIRES_NEW)` — the property that makes the fix work |
| `SettlementServiceTest` (new, 4) | settlement lookup by batch reference resolves; lookup by UUID still works; unknown batch reference → 404, never 500; unknown UUID → 404 |
| `OutboxPropertiesTest` (new, 4) | `batch-size` 0 / negative and `poll-interval-ms` 0 fail binding at startup; defaults bind (batch-size 20, poll-interval 30000 ms, enabled) |
| `MfaLockoutIntegrationTest` (integration, 3) | against real PostgreSQL: failed MFA attempts persist the count/lock/audit row across the failing request's rollback, and the DB lock refuses even the correct code |
| `LoggingMailProviderTest` (new, 2) | a send logs exactly one `MAIL_SEND` line with template/recipient/subject, and the token and the link carrying it never appear in the captured log output — for both the password-reset and the invitation templates (red-green verified: logging the body fails both tests) |
| `SmtpMailProviderTest` (new, 3) | the constructed `MimeMessage` carries the configured from address, the recipient, the subject and the body with the reset link (transport mocked — no real SMTP send in tests); a transport failure propagates as `MailException` to the caller; a blank from address is rejected at construction |
| `MailConfigurationTest` (new, 12) | `log` is the default and needs no SMTP settings; complete SMTP config builds the SMTP provider; a missing host/username/password/from each fails fast naming that setting; several missing at once names them all; an out-of-range port fails naming the port; an unknown provider value fails naming the value; an invalid base URL fails fast for either provider (red-green verified: disabling the missing-setting check fails 6 tests); the SMTP sender sets `mail.smtp.ssl.checkserveridentity=true` when TLS is on (GHSA-9wxp-w4px-32vh — red-green verified: removing the property fails the test) and not when TLS is off |
| `MailServiceTest` (new, 4) | the reset email links to `{base-url}/login.html?token=<token>` and the invitation email to `{base-url}/login.html?invite=<token>` (trailing slash on the base URL does not double the slash); tokens are URL-encoded in links; a provider failure is logged once as `MAIL_SEND_FAILED` (template + recipient + exception class) and never thrown — and the token never appears in that line |
| `TenantAdminServiceMailTest` (new, 3) | invite emails the invitation and the response `acceptUrl` is the working console URL, with the emailed link identical to the response link; resend emails a fresh link for the pending invitation; invite still returns (with the accept link) when mail fails |
| `SessionAuthenticationFilterTest` (new, 9) | pool exhaustion on the session lookup → 503 `POOL_EXHAUSTED` with the standard error shape (code, correlationId in body and `X-Correlation-Id` header, chain not reached); pool exhaustion on the user load → 503, not the 401 fall-through; non-pool lookup failure still propagates; expired session, unknown token, unknown user and disabled user still fall through to Basic / 401 (never a 503); valid session still authenticates with the `lf.*` attributes set; a `lastSeenAt` save failure (including pool exhaustion) does not fail an already-authenticated request |
| `ApiCredentialAuthenticationFilterTest` (new, 7) | pool exhaustion on the credential lookup → 503 `POOL_EXHAUSTED` with correlationId; non-pool lookup failure still propagates; valid credential still authenticates; revoked credential and wrong secret still fall through; malformed Basic header still falls through; a `lastUsedAt` save failure does not fail an already-authenticated request |
| `CsrfCheckFilterTest` (new, 6) | pool exhaustion on the session reload → 503 `POOL_EXHAUSTED` with correlationId; non-pool reload failure still propagates; valid CSRF token still passes; missing token is still 403 (not 503); session deleted between filters is still 403; safe methods do not touch the database |
| `PoolExhaustionDetectorTest` (new, 7) | the shared detector is the single definition of pool exhaustion: transient / non-transient connection exceptions, the wrapped Hikari timeout chain, the "Unable to acquire JDBC Connection" message and `HikariPool.PoolInitializationException` all detect; a non-pool transaction failure and a plain `RuntimeException` do not; the 503 writer produces the standard error shape with matching body/header correlationIds |
| `FixtureResetGuardTest` (Phase 4) | reset allowed on `local`/`test`, refused with no profile, refused on `prod`, refused for a Neon URL even on `local` |
| `FixtureEdgeCasesTest` (Phase 4) | edge CSVs on disk vs the oracle: exact-match 1 matched / 4 UNMATCHED_INTERNAL, amount-mismatch 1 + 4 spillover, ambiguous 1 + 3 spillover, date-mismatch 1 with no spillover, formula-injection rows inert (0 matched / 9 exceptions), duplicate-ref and malformed files rejected whole |
| `FixtureServiceTest` (Phase 4) | orchestration against mocked services: smoke run drives create/authorize/capture/settlement/import and writes a manifest with the golden totals; a settlement net 1 paise off the oracle fails the run instead of writing a manifest; replay skips already-existing payments and never re-creates them |

## Coverage (JaCoCo, Phase 5)

JaCoCo 0.8.11 (`prepare-agent` + `report` on the test phase).
Measured 2026-12-06 after the full unit run (164 tests, Phase 5):

| Counter | Covered | Missed | Coverage |
| --- | --- | --- | --- |
| Lines | 1,186 | 2,256 | 34.5% |
| Instructions | 7,248 | 12,156 | 37.4% |
| Branches | 434 | 947 | 31.4% |
| Methods | 236 | 409 | 36.6% |
| Classes | 86 | 65 | 57.0% |

(Phase 4 was 32.3% lines / 35.0% instructions on 132 tests; the
Phase 5 delta is the 32 new unit tests. Classes counts classes with
at least one covered line.) The figure is still low
because the unit suite covers pure logic (domain, matcher,
validation, limiter, pagination, fixtures, security helpers) while
the service and controller code is exercised mainly by the
Testcontainers integration tests, which cannot run in the development environment
(no Docker). Do not quote a higher number: this is the measured
one. Raising it requires running the integration tests on a
Docker-enabled host (or CI) with JaCoCo attached to those runs.
See `target/site/jacoco/index.html` after `mvn test`.

## Integration tests (real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=LedgerFlowIntegrationTest`

9 integration tests exist in `LedgerFlowIntegrationTest.java`. (An earlier
version of this plan listed 14 scenarios; 4 of them were never written —
see below.)

## Ledger immutability integration tests (Phase 5, real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=LedgerImmutabilityIntegrationTest`

**Authored in Phase 5, NOT executed: there is no Docker in the
development environment, so these tests were compile-checked only
(`mvn test-compile -o` green). Never treat them as passing until they
have actually run on a Docker-enabled host or CI. The trigger itself
was verified directly with psql on the scratch database (see
`docs/FIX_PROGRAM_PROGRESS.md` Phase 5).**

| Test | What it proves |
| --- | --- |
| `postedJournalEntryCannotBeUpdatedOrDeleted` | UPDATE and DELETE on a posted `journal_entries` row are rejected by the V8 trigger |
| `postedJournalLineCannotBeUpdatedOrDeleted` | UPDATE and DELETE on `journal_entry_lines` are rejected by the V8 trigger |
| `paymentAboveTheBoundIsRejectedByTheDatabase` | inserting a payment above 10,000,000,000 paise violates `chk_payment_amount_max` |

| Test | What it proves |
| --- | --- |
| `normalCaptureProducesExactlyOneBalancedPosting` | One balanced posting; fee 200 on ₹100 |
| `repeatedCaptureWithSameIdempotencyKeyDoesNotDoublePost` | Same capture request repeated → no duplicate posting (idempotency replay) |
| `sameIdempotencyKeyWithDifferentBodyIsRejected` | Same idempotency key, different payload → rejected |
| `twoConcurrentCapturesProduceOnlyOneEffect` | Two concurrent captures → only one valid business effect |
| `refundGreaterThanCapturedIsRejected` | Refund greater than captured amount → rejected |
| `duplicateSettlementIsRejected` | Duplicate settlement command → no duplicate settlement |
| `exactMatchReconcilesAndMismatchRaisesException` | Exact external match → matched; amount mismatch (PAY-008, 24999 vs 25000) → exception generated |
| `reimportOfSameFileIsSafe` | Reimport same statement → no duplicate financial effect |
| `malformedStatementIsRejectedEntirely` | Malformed statement → validation errors, no partial import |

## Performance integration tests (Phase 3, real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=PerformanceIntegrationTest`

**Authored in Phase 3, NOT executed: there is no Docker in the
development environment, so these tests were compile-checked only
(`mvn test-compile -o` green). Never treat them as passing until they
have actually run on a Docker-enabled host or CI.**

| Test | What it proves |
| --- | --- |
| `tenThousandRowImportCompletesWithPersistedProgress` | 10k-row import (200 exact refs + 9,800 external) completes with status COMPLETED, processedRows 10,000, matched 200, exceptions 9,800, suppressed 0; re-import replays with the same id |
| `ledgerBalanceIsAggregateAndEntriesArePaged` | balance equals the sum of net payables; page size 2 returns 2 entries with totalEntries 5 and the same aggregate balance |
| `keysetTimelinePagesWithoutRepeatingRows` | walking the timeline at size 2 returns all 5 rows exactly once in 3 pages, last page has no next cursor |
| `timelinePageSizeIsClampedToOneHundred` | requesting size 1,000,000 returns size 100 |

## Reliability integration tests (Phase 2, real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=ReliabilityIntegrationTest`

**Authored in Phase 2, NOT executed: there is no Docker in the
development environment, so these tests were compile-checked only
(`mvn test-compile -o` green). Never treat them as passing until they
have actually run on a Docker-enabled host (user's Windows machine or
CI, Phase 6).** Time is fixed for the class (2026-12-03T18:29:59Z,
exactly the Asia/Kolkata cutoff for 2026-12-03). The rollback and
in-progress tests use a test-only `LedgerService` subclass — no
production hook exists.

| Test | What it proves |
| --- | --- |
| `successfulRefundReversesFeeAndBalances` | First successful-refund test in the suite: partial refund reverses fee 80 on 4000, posts a balanced entry (Dr 2000 3920 / Dr 3000 80 / Cr 1000 4000), payable 5880, one outbox event |
| `concurrentRefundsNeverExceedCapturedAmount` | Two simultaneous 6000 refunds on a 10000 capture: exactly one succeeds, cumulative refund is 6000 |
| `concurrentSettlementsAllocateEachPaymentOnce` | Two simultaneous settlements with overlapping periods: exactly one wins, each payment in exactly one batch |
| `settlementCutoffBoundaryIsAsiaKolkata` | Payment captured exactly at the cutoff is included; 1 second after is excluded; batch stores Asia/Kolkata + policy |
| `settlementPreviewDoesNotCreateAnything` | Preview returns the same totals creation would, and creates no batch / posts no journal entry |
| `sameKeySettlementReplayReturnsOriginalBatch` | Same key + same body returns the ORIGINAL batch with stored status 201, no second posting or outbox event |
| `dbFailureAfterJournalInsertRollsEverythingBack` | Exception injected after the journal insert: payment state, journal header/lines, audit and idempotency record all roll back; a fresh capture then works |
| `duplicateKeyWhileInProgressReturns409InProgress` | Duplicate key while the first capture is blocked mid-transaction → 409 `IDEMPOTENCY_IN_PROGRESS`, no second effect; the first then completes exactly once |
| `payoutAttemptRetriesAndPostsExactlyOnce` | Failed payout attempt, then a successful retry: attempt history preserved, payout posting made exactly once, a second success is a 409 |
| `abandonedPayoutMarksBatchFailed` | Abandon after a failed attempt moves the batch to FAILED; no further attempts accepted |
| `aboveThresholdRefundApprovalPersistsAndReplays` | Above-threshold refund approval survives the 202 (the Phase 1 rollback bug is fixed); approval executes the refund; retrying the original key replays it |

`TenantIsolationIntegrationTest.java` (Phase 1, also Testcontainers,
also authored-not-executed) covers cross-tenant reads, composite-FK
rejection, pooled-connection reuse, merchant scope, login/logout/revoke,
reset single-use/expiry, audit immutability and role-change audit.

## Fixture integration tests (Phase 4, real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=FixtureIntegrationTest`

**Authored in Phase 4, NOT executed: there is no Docker in the
development environment, so these tests were compile-checked only
(`mvn test-compile -o` green). Never treat them as passing until they
have actually run on a Docker-enabled host or CI. The same
orchestration is covered at unit level (mocked services) by
`FixtureServiceTest`.**

| Test | What it proves |
| --- | --- |
| `smokeProfileGeneratesGoldenDataAndIsIdempotent` | Smoke run through the real services: 3 payments, gross 85000 / fee 1700 / net 83300, settlement net 83300 / 3 items, clean statement 3 matched / 0 exceptions, ledger balanced; a second run replays (`replayed: true`) with the same totals; `fixtures reset` removes the tenant |
| `securityProfileKeepsSimilarTenantsIsolated` | Two tenants share merchant name/email and payment ref `PAY-SEC-001`; reading tenant B's payment from tenant A is a 404 with no disclosure (DEMO-016) |

### Not yet written — do not claim these exist
| Scenario | Status |
| --- | --- |
| Unauthorized refund request (role test) | Not written. Role enforcement is `@PreAuthorize` on the controllers plus manual live checks; no MockMvc test with `@WithMockUser` proves a non-operator refund is rejected. |
| Ambiguous records (integration) | Not written as an integration test. Ambiguity is covered only at unit level in `StatementMatcherTest`; no integration test imports a file that produces an ambiguous match. |
| Reconciliation resolution audit | Not written. The resolve endpoint exists and writes an `AuditLog` row, but no integration test covers resolving an exception or the resulting audit trail. |
| Kill app after commit, before response | Not written. Same-key retry returning the saved result is proven structurally (stored response + replay tests) but not by a kill test. |
| Database outage simulation | Not written. No test proves a DB outage returns no faked success; the code path is "fail, don't queue" by construction (no in-memory queue exists). |
| Worker lease expiry / reclaim | Covered at unit level (`OutboxServiceTest.claimReclaimsExpiredLease` + `claimQuerySkipsLockedRowsAndHonoursLeaseExpiry`). Not yet written as a Testcontainers test: no two-worker contention test against real Postgres. |

Note: security authorisation is covered by `@PreAuthorize` on the
controllers; add MockMvc tests with `@WithMockUser` roles as a next step
(see LIMITATIONS.md).

## What is NOT tested here
- Performance beyond the measured workloads in BENCHMARKS.md.
- The demo script end-to-end against a live server (manual, via demo.sh).
- The fixture walkthrough end-to-end (`demo/fixture-walkthrough.sh`):
  not executed yet — see `docs/WALKTHROUGH.md` and `docs/FIXTURES.md`
  §Status. The generator has not run against a real database in this
  development environment (Java TCP to the local database is
  blocked there); the first
  real run is open work, not a passing test.
