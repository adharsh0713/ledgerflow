# ADR 0004 — Idempotency claim-first with in-progress state (Phase 2)

## Status
Accepted. Supersedes parts of ADR 0002 (scope, hash function, and the
absence of an in-progress state); the rest of ADR 0002 stands.

## Context
ADR 0002 stored the idempotency record only at the end of the
operation. That left three gaps (reliability spec §3, audit §5):

1. A concurrent duplicate started a second operation and failed only
   incidentally (unique-constraint 409 on create, 500 on capture).
2. The stored `http_status` was write-only; replay returned the
   controller's fixed status, which happened to match but was never
   read back.
3. The hash was an ad-hoc string concat that omitted currency for
   create and used a `-1` sentinel for null amounts.

## Decision
- **Claim-first.** `IdempotencyService.claim` reserves the key in its
  own short transaction (an `IN_PROGRESS` row) before the business
  transaction starts. A concurrent duplicate with the same key and
  hash gets 409 `IDEMPOTENCY_IN_PROGRESS` and starts nothing; a
  duplicate with a different hash gets 409 `IDEMPOTENCY_MISMATCH`.
- **Complete in the business transaction.** `complete` stores the
  response and marks the row `COMPLETED` in the same transaction as
  the business effect. A replay returns the STORED status and body
  (`CommandResult`), so controllers no longer hard-code the status.
- **Release on rollback, lease on crash.** A rolled-back transaction
  releases its claim immediately via an after-completion hook (so a
  release issued from inside the failing transaction can never
  deadlock against its own uncommitted update of the claim row). A
  process crash leaves the claim `IN_PROGRESS` until a 10-minute
  lease expires, after which a retry reclaims it.
- **Canonical hash (v2).** SHA-256 of canonical JSON (sorted keys,
  explicit nulls) of ALL business-significant fields, including
  currency. Old rows keep validating under their original function:
  `hash_version` 1 rows are compared with the legacy concat, v2 rows
  with the canonical hash, so a hash-function change can never
  false-409 an old key.
- **Scope** is `(tenant_id, idempotency_key, merchant/payment scope,
  operation)` (tenant added by V4); the scope column is the business
  object (merchant or payment id), not the user.
- **Above-threshold refunds** store the client's key on the
  `RefundApproval`, and approval execution completes it — so a retry
  of the original request replays the executed refund.

## Alternatives considered
- **Reserve inside the business transaction:** invisible to concurrent
  duplicates (uncommitted rows), so no in-progress answer is possible;
  rejected.
- **Release the claim from the service catch block:** can deadlock —
  the release's separate transaction waits on the row lock the
  failing transaction still holds, while that transaction waits for
  the release to return. Rejected in favour of the after-completion
  hook.
- **Separate claim per user/actor:** rejected; the same key for the
  same business operation is the same logical operation, and replaying
  the same result to a second actor is the intended dedup semantic.

## Consequences
- A crashed claim blocks its key for up to the 10-minute lease; this
  is the documented trade-off for making in-progress visible at all.
- `CommandResult<T>` (body + stored status + replayed flag) is now the
  return type of the idempotent commands; controllers render the
  stored status from it.
- The retry helper (`RetryHelper`) may retry only deadlock /
  serialization failures, and only for keyed (idempotent) operations;
  the claim release on rollback is what makes that retry safe.
