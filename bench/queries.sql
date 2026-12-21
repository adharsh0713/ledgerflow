-- SCRATCH — Phase 3 baseline query plans. Run with:
--   PGPASSWORD=ledgerflow psql -h localhost -U ledgerflow -d ledgerflow_bench -f bench/queries.sql
-- Each query mirrors a repository method used by the app (see comments).
-- SET app.tenant_id is required: RLS is FORCE on tenant tables.
\timing on
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';

\echo '=== Q1 payment list, merchant+status (PaymentRepository.findByTenantIdAndMerchantIdAndStatus, page 0 size 20) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND merchant_id = '11111111-1111-1111-1111-111111111111' AND status = 'CAPTURED'
ORDER BY created_at LIMIT 20;

\echo '=== Q2 payment list, tenant only (findByTenantId, page 0 size 20) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
ORDER BY created_at LIMIT 20;

\echo '=== Q3 findByStatus (findByTenantIdAndStatus, CAPTURED, page 0 size 20) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND status = 'CAPTURED' ORDER BY created_at LIMIT 20;

\echo '=== Q4 merchant ledger, current path: entries by business_ref IN (1000 payment ids + batch ids) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT e.*, l.* FROM journal_entries e
JOIN journal_entry_lines l ON l.journal_entry_id = e.id
WHERE e.tenant_id = '00000000-0000-0000-0000-000000000001'
  AND e.business_ref IN (
    SELECT id::text FROM payments
    WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
      AND merchant_id = '11111111-1111-1111-1111-111111111111'
    ORDER BY created_at LIMIT 1000)
ORDER BY e.posted_at ASC;

\echo '=== Q5 merchant payable aggregate balance (NEW Phase 3 path: SQL sum, no line loading) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT coalesce(sum(l.credit_paise - l.debit_paise), 0) FROM journal_entry_lines l
JOIN journal_entries e ON e.id = l.journal_entry_id
JOIN ledger_accounts a ON a.id = l.ledger_account_id
WHERE e.tenant_id = '00000000-0000-0000-0000-000000000001' AND a.code = '2000'
  AND (e.business_ref IN (
    SELECT id::text FROM payments
    WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
      AND merchant_id = '11111111-1111-1111-1111-111111111111')
   OR e.business_ref IN (
    SELECT id::text FROM settlement_batches
    WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
      AND merchant_id = '11111111-1111-1111-1111-111111111111'));

\echo '=== Q6 unmatched-internal scan, current path (findByTenantIdAndStatusIn CAPTURED/PARTIALLY_REFUNDED, whole tenant) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED');

\echo '=== Q7 unmatched-internal scan, Phase 3 path (merchant/date-scoped) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED')
  AND captured_at >= DATE '2026-12-01' AND captured_at < DATE '2026-12-06';

\echo '=== Q8 per-row candidate lookup (findByTenantIdAndMerchantReferenceAndStatusIn) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM payments WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND merchant_reference = 'BENCH-PAY-0001234'
  AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED');

\echo '=== Q9 statement-line matching keys (statement_lines by tenant+payment_ref) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM statement_lines WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND payment_ref = 'BENCH-PAY-0001234';

\echo '=== Q10 exceptions by tenant+status (findByTenantIdAndStatus) ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT * FROM reconciliation_exceptions WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
  AND status = 'OPEN' ORDER BY created_at LIMIT 20;
