# ADR 0002 — Idempotency via stored responses + DB unique constraint

## Status
Accepted, superseded in part by ADR 0004 (claim-first reservation,
in-progress 409, canonical hash v2, stored-status replay, tenant scope).

## Context
A client may retry a request after a timeout even when the original
operation succeeded. A retry must not double-post to the ledger, and
the system must distinguish a retry from a new business transaction.

## Decision
- Clients send `Idempotency-Key` on write operations.
- The key is scoped by merchant (or payment) + operation, and the
  request body is hashed (SHA-256).
- On success the response is stored in `idempotency_records`.
- Same key + same body → stored response is returned (replay).
- Same key + different body → 409 Conflict.
- Uniqueness is enforced by a **DB unique constraint**
  `(idempotency_key, merchant_id, operation)`, not just application
  code, so two concurrent requests with the same key cannot both execute.
- Statement re-import uses the same idea at file level: the SHA-256 of
  the file bytes is unique, so re-import returns the original import.

## Alternatives considered
- **Client-generated UUID per payment only:** does not cover capture /
  refund / settlement retries.
- **Application-level in-memory dedup:** lost on restart, not safe
  across instances.
- **Unique constraint alone, without storing the response:** the second
  request would fail instead of returning the original result.

## Consequences
- Responses are stored (JSON) — storage grows with write volume; add
  retention/archival later.
- Keys are client-chosen; a client reusing a key for a different
  operation gets a 409, which is the correct signal.
