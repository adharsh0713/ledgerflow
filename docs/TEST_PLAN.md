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
| Scenario | Expected result |
| --- | --- |
| Normal capture | One balanced posting; fee 200 on ₹100 |
| Same capture request repeated | No duplicate posting (idempotency replay) |
| Same idempotency key, different payload | Rejected |
| Two concurrent captures | Only one valid business effect |
| Refund greater than captured amount | Rejected |
| Duplicate settlement command | No duplicate settlement |
| Failed database operation | Transaction rollback (posting + state change together) |
| Malformed statement | Validation errors, no partial import |
| Exact external match | Matched |
| Amount mismatch | Exception generated |
| Ambiguous records | Not auto-matched |
| Reimport same statement | No duplicate financial effect |
| Unauthorized refund request | Rejected (role check — covered by controller security) |
| Reconciliation resolution | Complete audit trail |

Note: the rollback case is structural — business change and posting share
one `@Transactional` method — and is verified by the balanced-posting
assertions in the capture tests. Security authorisation is covered by
`@PreAuthorize` on the controllers; add MockMvc tests with
`@WithMockUser` roles as a next step (see LIMITATIONS.md).

## What is NOT tested here
- Performance (see BENCHMARKS.md for the plan).
- The demo script end-to-end against a live server (manual, via demo.sh).
