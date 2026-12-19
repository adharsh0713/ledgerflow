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

## Constraints that carry correctness (not just the app)
| Constraint | Where | Why |
| --- | --- | --- |
| `uq_payment_merchant_reference` | payments | a merchant's reference identifies one payment |
| `chk_payment_captured` | payments | captured <= authorised |
| `chk_payment_refunded` | payments | refunded <= captured |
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
