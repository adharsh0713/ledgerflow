# LedgerFlow — Retry Policy

Source: reliability spec §5 (retry taxonomy) and §4 (deadlocks).
This is the contract callers must follow. A 500 is never a signal to
retry blindly: the error body and the rules below say whether a retry
is safe, and with what key.

## Taxonomy

| Failure | Retry? | Rule |
| --- | --- | --- |
| Validation error (400) | No | Caller must fix the input. |
| Unauthorised / forbidden (401/403) | No | Do not retry without a permission change. |
| Invalid lifecycle transition (409) | No | Business state must change first. |
| Idempotency payload mismatch (409, `IDEMPOTENCY_MISMATCH`) | No | A new logical operation needs a new key. |
| Idempotency key in progress (409, `IDEMPOTENCY_IN_PROGRESS`) | Yes, later | Same key; the first operation is still running. The retry returns the stored result once it completes. |
| Deadlock victim / serialization failure (SQLSTATE 40P01 / 40001) | Limited | Retry the WHOLE transaction, with jitter, at most 3 attempts total, and only when the operation is idempotent (an Idempotency-Key is present) and the whole transaction rolled back. |
| Connection reset before a known commit | Caller may retry | Same idempotency key; the retry replays the stored result if the original committed. |
| Database unavailable | Yes, bounded | Exponential backoff; admission control and user-visible degradation. Never return a faked success. |
| External timeout (future integration) | Not blindly | Outcome is unknown; query/reconcile, or repeat with the provider idempotency key. |
| Malformed CSV (400) | No | Reject the file/row with actionable validation errors. |
| Temporary object-store outage | Yes, bounded | Job remains retryable; no financial mutation until the durable file is available. |

## How the server retries (RetryHelper)

`RetryHelper.executeWithTransientRetry` wraps an idempotent financial
command at the controller layer — outside any transaction, so each
attempt runs its own transaction from scratch. It retries only:

- Spring's `DeadlockLoserDataAccessException`, or
- any exception whose cause chain carries a `SQLException` with
  SQLSTATE `40P01` (deadlock_detected) or `40001`
  (serialization_failure).

Backoff is 100 ms × 2^(attempt−1) plus uniform jitter in [0, 100 ms);
maximum 3 attempts including the first. Every transient failure is
logged with its SQLSTATE. A business conflict (`ApiException`, any
409), a validation error, or any other SQLSTATE (including
`23505` unique violation and `55P03` lock timeout) is never retried:
the operation ran exactly once.

Retrying is safe here because a transient failure means the whole
transaction rolled back, and the idempotency claim for the attempt was
released by the rollback hook — so the retry re-claims the same key
and either executes once or replays. A retry is applied only when an
`Idempotency-Key` header is present; without one the command runs once
and the caller decides.

## Concurrency and lock order

Pessimistic write locks are used for payment/refund aggregate
mutations and settlement allocation. The lock order is fixed and used
consistently everywhere:

1. tenant-scoped payment row(s) — in stable order `capturedAt` asc,
   `id` asc for settlement allocation,
2. merchant aggregate row,
3. settlement-related rows (batch, items).

No service acquires these in the opposite order. Two concurrent
settlements with overlapping periods serialise on the payment rows;
under READ COMMITTED the loser re-reads each row after the winner
commits, and a payment the winner just settled no longer matches
`settlementBatch IS NULL`, so it is excluded from the loser's batch.
Uniqueness is also a database fact (V6): one `settlement_items` row
per `(tenant, payment)` and per `(tenant, batch, payment)`.

Transactions are kept short; no external service is called while
holding row locks (the v1 processor is simulated inside the
transaction). Lock and statement timeouts bound a stuck transaction:

- `lock_timeout = 5s` — expiry surfaces as SQLSTATE `55P03`,
- `statement_timeout = 30s` — expiry surfaces as SQLSTATE `57014`.

Applied per connection with `SET` after connect (Hikari
`connection-init-sql`). JDBC `-c` options must not be used here: Neon
pooled connections reject them as startup parameters and the app fails
to boot (deploy 40381ed0, 2026-12-06).

Neither is in the transient-retry set: a timeout is not a deadlock,
and the caller must decide with the same idempotency key whether the
operation committed (replay answers that).

## What is NOT implemented yet

- No client-side retry helper is shipped: callers implement the table
  above themselves. The server-side helper covers only its own
  controller-level retries.
- No admission control or degraded-mode signalling for a database
  outage beyond the timeouts and the error responses; the API simply
  fails instead of accepting writes it cannot persist.
- No outcome-query endpoint beyond idempotency replay: a caller
  uncertain after a connection reset retries with the same key and
  learns the outcome from the replay (or the in-progress 409).
