# LedgerFlow — Database Design

## Stack
PostgreSQL 16, Flyway migrations, Hibernate `ddl-auto: validate`
(Flyway owns the schema; the app never auto-creates tables).

## Migrations
- **V1** — all tables, foreign keys, unique constraints, check constraints.
- **V2** — chart of accounts seed (1000/2000/3000/4000).
- **V3** — indexes on the major query paths.
- **V4** — multi-tenancy: `tenant_id` on all tenant-owned tables,
  composite FKs, tenant-scoped uniques, RLS + FORCE RLS, audit
  immutability trigger, identity tables.
- **V5** — `merchant_scope` on invitations.
- **V6** — reliability: idempotency `status` + `hash_version`,
  settlement cutoff timezone/policy, `settlement_items` uniqueness,
  `payout_attempts`, `outbox_events`, RLS on the new tables,
  `idempotency_key` on refund approvals.
- **V7** — performance (Phase 3): import progress columns on
  `statement_imports` (`processed_rows`, `suppressed_exception_count`,
  `error_message`) with a safe backfill (`status='IMPORTED'` →
  `'COMPLETED'`); three tenant-leading indexes (see Indexes (V7)).
  No composite FKs, so no ordering hazard; the backfill touches only
  the status label, never financial rows.
- **V8** — security hardening (Phase 5): immutability triggers on
  `journal_entries` and `journal_entry_lines` (BEFORE UPDATE OR
  DELETE, mirroring the V4 audit trigger), and
  `chk_payment_amount_max CHECK (amount_paise <= 10000000000)`
  (Rs 10 crore bound, see `docs/ACCOUNTING_POLICY.md`). The
  pre-check aborts loudly if any existing payment exceeds the bound;
  it loops `tenants` setting `app.tenant_id` per tenant, because
  FORCE RLS would otherwise hide other tenants' rows and make the
  check vacuous (the V6 pre-check has that weakness). No composite
  FKs. Verified with psql on the scratch DB: UPDATE/DELETE on
  entries and lines rejected, 10,000,000,001 paise rejected,
  10,000,000,000 accepted.
- **V9** — TOTP MFA: `mfa_enabled` (backfilled
  FALSE for every existing user by the column default — no login
  changes for anyone who has not opted in), `totp_secret_encrypted`
  (AES-GCM ciphertext, never plaintext), `totp_enrolled_at` on
  `app_users`; new global identity tables `mfa_challenges` (single-use,
  10-minute, hash-only tokens, purpose LOGIN/ENROLMENT) and
  `mfa_recovery_codes` (BCrypt hashes + used flag). The two FKs both
  reference `app_users` (V4); no composite FKs, so no ordering
  hazard. Like `app_users` and `password_reset_tokens`, the new tables
  are global identity tables (no `tenant_id`, no RLS): MFA state
  belongs to the login identity, not to any one tenant.

## Constraints that carry correctness (not just the app)
| Constraint | Where | Why |
| --- | --- | --- |
| `uq_payment_merchant_reference` | payments | a merchant's reference identifies one payment |
| `chk_payment_captured` | payments | captured <= authorised |
| `chk_payment_refunded` | payments | refunded <= captured |
| `chk_payment_amount_max` (V8) | payments | amount <= 10,000,000,000 paise (Rs 10 crore) |
| `trg_journal_entries_immutable` / `trg_journal_entry_lines_immutable` (V8) | journal_entries, journal_entry_lines | posted entries cannot be updated or deleted |
| `chk_line_one_side` | journal_entry_lines | a line is debit OR credit |
| `uq_settlement_tenant_merchant_period` | settlement_batches | one batch per merchant per period |
| `uq_idempotency_tenant_key_scope` | idempotency_records | a retry cannot double-post |
| `uq_settlement_item_tenant_payment` | settlement_items | one active allocation per source payment |
| `uq_settlement_item_tenant_batch_payment` | settlement_items | one row per (batch, payment) |
| `uq_payout_one_success_per_batch` (partial, `WHERE status='SUCCEEDED'`) | payout_attempts | the payout posting is made exactly once |
| `file_hash UNIQUE` | statement_imports | reimport is safe |
| `chk_payment_currency`, `chk_entry_currency`, `chk_line_currency` | several | INR only in v1 |

## Indexes (V3)
`payments(merchant_id, status)`, `payments(merchant_reference)`,
`payments(captured_at)`, `journal_entries(business_ref)`,
`journal_entry_lines(journal_entry_id, ledger_account_id)`,
`settlement_items(batch, payment)`, `statement_lines(import, payment_ref)`,
`reconciliation_exceptions(status, type)`, `audit_logs(entity_type, entity_id)`.

## Indexes (V7, Phase 3) — only for measured patterns
Each index below cites the measurement that justifies it; none was
added speculatively. EXPLAIN ANALYZE was run on a seeded 10,000-payment
benchmark dataset (local PostgreSQL 16.15, deterministic seed 0.42,
~90% of rows in one merchant) — see `docs/BENCHMARKS.md` and
`bench/baseline-explain.txt`. At 10k rows the planner still seq-scans
the payment list (the big merchant holds ~70% of the tenant's rows, so
the filter is not selective at this size), and the index did not change
the 10k-row plan; the indexes are justified by the tenant-leading rule
(RLS forces a tenant filter on every query, so tenant must lead) and
by scale, not by a measured 10k-row plan change. The 100k-row
EXPLAIN re-run is recorded in BENCHMARKS.md.

- `idx_payments_tenant_merchant_status_created`
  `(tenant_id, merchant_id, status, created_at, id)` — the payment
  list and the keyset timeline (`ORDER BY created_at, id`) filter on
  exactly this prefix; the trailing `id` makes the keyset order
  index-ordered.
- `idx_payments_tenant_status_captured`
  `(tenant_id, status, captured_at)` — the reconciliation
  unmatched-internal scan (`findUnmatchedCandidates`, capturedAt in a
  date window) and `findByStatus` paths.
- `idx_statement_lines_tenant_payment_ref`
  `(tenant_id, payment_ref)` — the per-batch candidate preload
  (`findByTenantIdAndMerchantReferenceInAndStatusIn`) and any
  statement-line lookup by payment reference; the measured per-row
  lookup was already an index scan at 0.04 ms, so this index keeps
  that shape at scale rather than fixing a slow query.

Hibernate JDBC batching is also configured in `application.yml`
(`hibernate.jdbc.batch_size: 50`, `order_inserts`, `order_updates`,
`batch_versioned_data`) so the batched import actually batches
inserts instead of issuing one statement per row.

## Transactions and isolation
- Default isolation (READ COMMITTED). Capture/refund take a
  **pessimistic write lock** on the payment row, so concurrent operations
  on one payment serialise; the loser fails with 409.
- Settlement creation locks the eligible payment rows in stable order
  (`capturedAt` asc, `id` asc), then the merchant row, then inserts
  settlement rows — see `docs/RETRY_POLICY.md` for the lock order.
- `@Version` optimistic locking on Payment is a second line of defence.
- A business change and its journal entry share one transaction.
- Timeouts: `lock_timeout=5s`, `statement_timeout=30s`
  (application.yml, applied per connection).

## Verification queries
- Unbalanced entries: `JournalEntryRepository.findUnbalancedEntryRefs()`
  (should always return empty).
- Per-account totals: `JournalEntryRepository.accountTotals()`.
