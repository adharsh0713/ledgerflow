# LedgerFlow — Outbox

Reliability spec §2: a single financial command is one PostgreSQL
transaction containing the idempotency claim/result, the aggregate
state change, the ledger posting, the audit event, and any outbox/job
record required for later non-transactional work.

## The write side

`outbox_events` is written in the same transaction as:

| Event | Written by |
| --- | --- |
| `PAYMENT_CAPTURED` | `PaymentService.capture` |
| `PAYMENT_REFUNDED` | `PaymentService.executeRefund` |
| `SETTLEMENT_CREATED` | `SettlementService.createSettlement` |
| `STATEMENT_IMPORTED` | `ReconciliationService.importStatement` (not on re-import replay) |

A row is `PENDING` with a JSON payload of ids and amounts only — never
secrets or card data. The event commits if and only if the financial
command commits, and rolls back with it. The outbox never references
its aggregate with a foreign key, so it can never block on
aggregate-table ordering, and events survive their aggregate's
lifecycle.

## The worker

`OutboxWorker` (`service/OutboxWorker.java`) polls on a `@Scheduled`
`fixedDelay` (default 30 s, `ledgerflow.outbox.poll-interval-ms`),
claims at most `batch-size` events per poll (default 20,
`ledgerflow.outbox.batch-size`), and drives each claimed event
through the protocol below. `ledgerflow.outbox.enabled` (default
true) removes the worker bean entirely; the test profile sets it
false so a Spring-context test never claims events mid-test.
`@EnableScheduling` lives on `LedgerFlowApplication`.

Worker identity: a random UUID generated once at startup, logged as
`OUTBOX_WORKER_STARTED`. That is the whole identity scheme for the
single-instance deployment — the lease, not the id, is what makes
reclaim safe, so a restart simply gets a new id and reclaims expired
leases. Two workers with different ids never claim the same row
(`FOR UPDATE SKIP LOCKED`), and the complete/fail guard rejects the
loser. No schema change was needed: the columns already existed.

Tenancy: `outbox_events` is RLS-protected, so the worker iterates
tenants (`TenantRepository.findAll`; the `tenants` table has no RLS
policy) and pins `TenantContextHolder` per tenant before claiming.
Within a tenant the oldest claimable event goes first; across tenants
the poll takes tenants in registry order. A connection checked out
without a pinned tenant sees no rows (fail closed).

## What delivery means in v1 (honest)

No email provider and no notification/export consumer exists yet, so
the worker's delivery step (`LoggingOutboxDelivery`, the only
`OutboxDelivery` implementation) records one structured log line per
event — `OUTBOX_DELIVERED event_id=… event_type=… tenant_id=…
aggregate_type=… aggregate_id=… attempt=… payload=…` — and marks the
event DONE. That log line IS the v1 delivery record. It does not
claim a notification was sent, and no notification was. A future
consumer (email, export) replaces that class behind the same
`OutboxDelivery` interface; the claim/lease protocol does not change.
Payloads carry ids and amounts only (the write-side contract), never
secrets or card data, so logging them is safe.

## The protocol, as implemented

1. **Claim:** in one transaction, select the oldest claimable event
   and update it to `CLAIMED`, setting `claimed_by` to this worker's
   id, `claimed_until` to now + a 5-minute lease, and incrementing
   `attempt_count`. `SELECT ... FOR UPDATE SKIP LOCKED` so workers
   never block on each other. **Clarification:** "the oldest `PENDING`
   event" on its own would strand a crashed worker's `CLAIMED` rows
   forever — nothing would ever move them back to `PENDING`. The
   claim predicate therefore covers both shapes the lease exists
   for: `PENDING` rows (never claimed, or failed back with a retry
   delay — see step 4, whose `claimed_until` is in the future until
   the delay passes) **and** `CLAIMED` rows whose lease has expired. That is
   what the lease paragraph below ("a stale worker's lease expires
   and a second worker can safely reclaim the event") requires, and
   it is what `findOldestClaimableForUpdate` implements.
2. **Deliver:** perform the non-transactional work (in v1, the
   `OUTBOX_DELIVERED` log line) outside any database transaction.
3. **Complete:** in one transaction, set the event to `DONE` and
   `processed_at = now`, but only if `claimed_by` is still this
   worker — a stale worker must never overwrite a later successful
   result. The claim fields are kept as the delivery record.
4. **Fail:** on a deliverable failure, set the event back to
   `PENDING` with a retry delay (`claimed_until` = now + 30 s ×
   2^(attempt−1): 30 s, 60 s, 120 s, 240 s), so the next poll does
   not retry it immediately — a deterministically failing delivery
   used to burn all 5 attempts in ~2.5 minutes. The claim predicate
   skips `PENDING` rows whose `claimed_until` is in the future, so
   no SQL change was needed; after 5 attempts
   (`OutboxService.MAX_ATTEMPTS`) set it to `FAILED`, log
   `OUTBOX_FAILED` at ERROR for operator attention, and never delete
   it: it is the audit trail of what was owed.
5. **At-least-once:** delivery is at-least-once by design. Consumers
   must dedupe on the event `id` and be idempotent themselves; a
   reclaimed event may be delivered twice. In v1 that means a
   redelivered event logs a second `OUTBOX_DELIVERED` line with the
   same event id and a higher attempt number.

Failure handling inside a poll: one tenant's claim throwing (DB
error) is logged (`OUTBOX_POLL_FAILED`) and the poll continues with
the next tenant; a delivery failure returns that event to PENDING
and the poll continues with the next event; a completion that throws
after a successful delivery leaves the event CLAIMED until its lease
expires, then it is reclaimed and redelivered (at-least-once).

## What does NOT exist yet

No notification or export consumer reads this table: notifications
and exports are the future consumers, not prerequisites of any
command. Nothing in the product depends on the worker having run.
There is no metrics endpoint or dashboard for the worker — the log
lines above are the monitoring surface (see `docs/OPERATIONS.md`).

## Honest status

- Outbox writes: implemented and covered by the refund/settlement
  integration tests (event counts asserted).
- Worker, claim/lease implementation, delivery (log line), retries:
  implemented. Unit tests: `OutboxServiceTest` (11) +
  `OutboxWorkerTest` (8); the claim SQL's text is asserted in
  `claimQuerySkipsLockedRowsAndHonoursLeaseExpiry`.
- Not yet written: a Testcontainers worker test (claim/lease against
  real Postgres, two-worker contention).
