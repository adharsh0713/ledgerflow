# LedgerFlow — Test Plan

## Unit tests (no database, no Docker) — `mvn test -Dtest='!LedgerFlowIntegrationTest'`
| Test | What it proves |
| --- | --- |
| `MoneyTest` | 2% fee, half-up rounding, ₹100 → ₹2 fee / ₹98 net, negative rejected |
| `PaymentStatusTest` | happy-path transitions allowed; invalid transitions rejected |
| `StatementMatcherTest` | exact match, date tolerance, amount/date mismatch, unmatched, ambiguous never auto-matched |
| `IdempotencyServiceTest` | same body → same hash; different body → different hash |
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

### Not yet written — do not claim these exist
| Scenario | Status |
| --- | --- |
| Failed database operation / rollback by failure injection | Not written. The rollback case is structural — business change and posting share one `@Transactional` method — and is verified by the balanced-posting assertions in the capture tests. No test injects a DB failure after a journal-line insert. |
| Unauthorized refund request (role test) | Not written. Role enforcement is `@PreAuthorize` on the controllers plus manual live checks; no MockMvc test with `@WithMockUser` proves a non-operator refund is rejected. |
| Ambiguous records (integration) | Not written as an integration test. Ambiguity is covered only at unit level in `StatementMatcherTest`; no integration test imports a file that produces an ambiguous match. |
| Reconciliation resolution audit | Not written. The resolve endpoint exists and writes an `AuditLog` row, but no integration test covers resolving an exception or the resulting audit trail. |

Note: security authorisation is covered by `@PreAuthorize` on the
controllers; add MockMvc tests with `@WithMockUser` roles as a next step
(see LIMITATIONS.md).

## What is NOT tested here
- Performance (see BENCHMARKS.md for the plan).
- The demo script end-to-end against a live server (manual, via demo.sh).
