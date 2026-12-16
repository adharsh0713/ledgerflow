# LedgerFlow — Database Design

## Stack
PostgreSQL 16, Flyway migrations, Hibernate `ddl-auto: validate`
(Flyway owns the schema; the app never auto-creates tables).

## Migrations
- **V1** — all tables, foreign keys, unique constraints, check constraints.
- **V2** — chart of accounts seed (1000/2000/3000/4000).
- **V3** — indexes on the major query paths.

## Constraints that carry correctness (not just the app)
| Constraint | Where | Why |
| --- | --- | --- |
| `uq_payment_merchant_reference` | payments | a merchant's reference identifies one payment |
| `chk_payment_captured` | payments | captured <= authorised |
| `chk_payment_refunded` | payments | refunded <= captured |
| `chk_line_one_side` | journal_entry_lines | a line is debit OR credit |
| `uq_settlement_merchant_period` | settlement_batches | one batch per merchant per period |
| `uq_idempotency_key_scope` | idempotency_records | a retry cannot double-post |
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
- `@Version` optimistic locking on Payment is a second line of defence.
- A business change and its journal entry share one transaction.

## Verification queries
- Unbalanced entries: `JournalEntryRepository.findUnbalancedEntryRefs()`
  (should always return empty).
- Per-account totals: `JournalEntryRepository.accountTotals()`.
