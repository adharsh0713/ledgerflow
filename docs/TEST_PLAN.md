# LedgerFlow — Test Plan

## Unit tests (no database, no Docker) — `mvn test -Dtest='!LedgerFlowIntegrationTest,!TenantIsolationIntegrationTest,!ReliabilityIntegrationTest'`
| Test | What it proves |
| --- | --- |
| `MoneyTest` | 2% fee, half-up rounding, ₹100 → ₹2 fee / ₹98 net, negative rejected; split-refund fee reversal is per-call (two 25-paise refunds reverse 2, fee-on-total(50) is 1) |
| `PaymentStatusTest` | happy-path transitions allowed; invalid transitions rejected |
| `StatementMatcherTest` | exact match, date tolerance, amount/date mismatch, unmatched, ambiguous never auto-matched |
| `IdempotencyServiceTest` | same body → same hash; different body → different hash; canonical (v2) hash is field-order independent and includes currency; null amount hashes differently from any amount; legacy (v1) concat reproduces the old values |
| `RetryHelperTest` | deadlock (40P01) and serialization failure (40001) retried up to 3 attempts with growing backoff; business conflict, validation error and plain unique violation never retried |
| `SettlementCutoffTest` | default cutoff is period-end 23:59:59 Asia/Kolkata (2026-12-03 → 18:29:59 UTC); explicit cutoff honoured and recorded |
| `ReconciliationServiceValidationTest` | header, integer amount, date format, duplicate ref, empty file — all rejected with line numbers |

## Integration tests (real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=LedgerFlowIntegrationTest`

9 integration tests exist in `LedgerFlowIntegrationTest.java`. (An earlier
version of this plan listed 14 scenarios; 4 of them were never written —
see below.)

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

## Reliability integration tests (Phase 2, real PostgreSQL via Testcontainers, needs Docker)
`mvn test -Dtest=ReliabilityIntegrationTest`

**Authored in Phase 2, NOT executed: there is no Docker in the
sandbox, so these tests were compile-checked only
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

### Not yet written — do not claim these exist
| Scenario | Status |
| --- | --- |
| Unauthorized refund request (role test) | Not written. Role enforcement is `@PreAuthorize` on the controllers plus manual live checks; no MockMvc test with `@WithMockUser` proves a non-operator refund is rejected. |
| Ambiguous records (integration) | Not written as an integration test. Ambiguity is covered only at unit level in `StatementMatcherTest`; no integration test imports a file that produces an ambiguous match. |
| Reconciliation resolution audit | Not written. The resolve endpoint exists and writes an `AuditLog` row, but no integration test covers resolving an exception or the resulting audit trail. |
| Kill app after commit, before response | Not written. Same-key retry returning the saved result is proven structurally (stored response + replay tests) but not by a kill test. |
| Database outage simulation | Not written. No test proves a DB outage returns no faked success; the code path is "fail, don't queue" by construction (no in-memory queue exists). |
| Worker lease expiry / reclaim | Not written. No worker exists yet (see OUTBOX.md); there is nothing to reclaim. |

Note: security authorisation is covered by `@PreAuthorize` on the
controllers; add MockMvc tests with `@WithMockUser` roles as a next step
(see LIMITATIONS.md).

## What is NOT tested here
- Performance (see BENCHMARKS.md for the plan).
- The demo script end-to-end against a live server (manual, via demo.sh).
