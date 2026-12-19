# LedgerFlow — Outbox

Reliability spec §2: a single financial command is one PostgreSQL
transaction containing the idempotency claim/result, the aggregate
state change, the ledger posting, the audit event, and any outbox/job
record required for later non-transactional work.

## What exists (Phase 2, write side only)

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

## What does NOT exist yet: the worker

No worker, scheduler, or consumer reads this table in Phase 2. Rows
accumulate as `PENDING` until one is built. Nothing in the product
depends on the worker having run: notifications and exports are the
future consumers, not prerequisites of any command.

## The defined next step: claim/lease protocol

The worker, when built, must follow this protocol (the columns it
needs — `claimed_by`, `claimed_until`, `attempt_count`,
`processed_at` — already exist, so no schema change is needed):

1. **Claim:** in one transaction, select the oldest `PENDING` event
   whose lease has expired (or was never claimed) and update it to
   `CLAIMED`, setting `claimed_by` to this worker's id,
   `claimed_until` to now + a lease (suggested: 5 minutes), and
   incrementing `attempt_count`. Use `SELECT ... FOR UPDATE SKIP
   LOCKED` so workers never block on each other. A stale worker's
   lease expires and a second worker can safely reclaim the event —
   exactly the lease behaviour the idempotency claim uses.
2. **Deliver:** perform the non-transactional work (notification,
   export) outside any database transaction.
3. **Complete:** in one transaction, set the event to `DONE` and
   `processed_at = now`, but only if `claimed_by` is still this
   worker — a stale worker must never overwrite a later successful
   result.
4. **Fail:** on a deliverable failure, set the event back to `PENDING`
   (lease released) so it is retried; after a bounded number of
   attempts (suggested: 5) set it to `FAILED` and surface it for
   operator attention. Never delete a `FAILED` event: it is the audit
   trail of what was owed.
5. **At-least-once:** delivery is at-least-once by design. Consumers
   must dedupe on the event `id` and be idempotent themselves; a
   reclaimed event may be delivered twice.

## Honest status

- Outbox writes: implemented and covered by the refund/settlement
  integration tests (event counts asserted).
- Worker, claim/lease implementation, delivery, retries, monitoring:
  not implemented. `docs/FIX_PROGRAM_PROGRESS.md` records this as
  open Phase 2 follow-up work, not as done.
