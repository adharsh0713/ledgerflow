-- ============================================================================
-- SCRATCH BENCHMARK SEED — Phase 3 only. NOT the Phase 4 fixture generator.
-- Deterministic synthetic data for EXPLAIN ANALYZE and import benchmarks.
-- Usage (from the repo root, against a DB that already has V1-V6 applied):
--   PGPASSWORD=ledgerflow psql -h localhost -U ledgerflow -d ledgerflow_bench \
--       -v n=10000 -f bench/seed-bench-data.sql
-- RLS is FORCE on tenant tables, so every statement must run with
-- app.tenant_id set; this script sets it per tenant block.
-- Idempotent: wipes only the bench merchants/payments it created
-- (merchant codes BENCH-*), never any other tenant data.
-- Seed: setseed(0.42). Skew: tenant default holds the majority of rows.
-- ============================================================================
\set ON_ERROR_STOP on
SELECT setseed(0.42);

-- --- tenants (default already exists from V4) -------------------------------
INSERT INTO tenants (id, created_at, updated_at, name, slug, status)
VALUES ('00000000-0000-0000-0000-000000000002', now(), now(), 'Bench Small A', 'bench-small-a', 'ACTIVE'),
       ('00000000-0000-0000-0000-000000000003', now(), now(), 'Bench Small B', 'bench-small-b', 'ACTIVE')
ON CONFLICT (id) DO NOTHING;

-- ledger accounts for the small tenants (default tenant already has them).
-- RLS is FORCE: app.tenant_id must equal the row's tenant for the INSERT.
SET app.tenant_id = '00000000-0000-0000-0000-000000000002';
INSERT INTO ledger_accounts (id, created_at, updated_at, tenant_id, code, name, type)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000002', c.code, c.name, c.type
FROM (VALUES ('1000','Processor Receivable','ASSET'), ('2000','Merchant Payable','LIABILITY'),
             ('3000','Fee Revenue','REVENUE'), ('4000','Settlement Clearing','LIABILITY')) c(code, name, type)
ON CONFLICT (tenant_id, code) DO NOTHING;
SET app.tenant_id = '00000000-0000-0000-0000-000000000003';
INSERT INTO ledger_accounts (id, created_at, updated_at, tenant_id, code, name, type)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000003', c.code, c.name, c.type
FROM (VALUES ('1000','Processor Receivable','ASSET'), ('2000','Merchant Payable','LIABILITY'),
             ('3000','Fee Revenue','REVENUE'), ('4000','Settlement Clearing','LIABILITY')) c(code, name, type)
ON CONFLICT (tenant_id, code) DO NOTHING;

-- --- wipe previous bench rows (bench merchants only) ------------------------
-- RLS is FORCE, so the wipe runs once per tenant with app.tenant_id set.
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
DELETE FROM journal_entry_lines WHERE journal_entry_id IN (SELECT id FROM journal_entries WHERE business_ref LIKE 'BENCH-%' OR entry_ref LIKE 'JE-BENCH-%');
DELETE FROM journal_entries WHERE business_ref LIKE 'BENCH-%' OR entry_ref LIKE 'JE-BENCH-%';
UPDATE payments SET settlement_batch_id = NULL WHERE settlement_batch_id IN (SELECT id FROM settlement_batches WHERE batch_ref LIKE 'STL-BENCH-%');
DELETE FROM settlement_items WHERE settlement_batch_id IN (SELECT id FROM settlement_batches WHERE batch_ref LIKE 'STL-BENCH-%');
DELETE FROM settlement_batches WHERE batch_ref LIKE 'STL-BENCH-%';
DELETE FROM payments WHERE merchant_reference LIKE 'BENCH-PAY-%' OR merchant_reference LIKE 'BENCH-SMALL-%';
DELETE FROM merchants WHERE merchant_code LIKE 'BENCH-%';
SET app.tenant_id = '00000000-0000-0000-0000-000000000002';
DELETE FROM journal_entry_lines WHERE journal_entry_id IN (SELECT id FROM journal_entries WHERE entry_ref LIKE 'JE-BENCH-%');
DELETE FROM journal_entries WHERE entry_ref LIKE 'JE-BENCH-%';
DELETE FROM payments WHERE merchant_reference LIKE 'BENCH-SMALL-%';
DELETE FROM merchants WHERE merchant_code LIKE 'BENCH-%';
SET app.tenant_id = '00000000-0000-0000-0000-000000000003';
DELETE FROM journal_entry_lines WHERE journal_entry_id IN (SELECT id FROM journal_entries WHERE entry_ref LIKE 'JE-BENCH-%');
DELETE FROM journal_entries WHERE entry_ref LIKE 'JE-BENCH-%';
DELETE FROM payments WHERE merchant_reference LIKE 'BENCH-SMALL-%';
DELETE FROM merchants WHERE merchant_code LIKE 'BENCH-%';

-- --- merchants ---------------------------------------------------------------
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
INSERT INTO merchants (id, created_at, updated_at, tenant_id, merchant_code, name, email, status)
VALUES ('11111111-1111-1111-1111-111111111111', now(), now(), '00000000-0000-0000-0000-000000000001',
        'BENCH-BIG', 'Bench Big Merchant', 'bench-big@example.test', 'ACTIVE');
SET app.tenant_id = '00000000-0000-0000-0000-000000000002';
INSERT INTO merchants (id, created_at, updated_at, tenant_id, merchant_code, name, email, status)
VALUES ('22222222-2222-2222-2222-222222222222', now(), now(), '00000000-0000-0000-0000-000000000002',
        'BENCH-SMALL-A', 'Bench Small A', 'bench-a@example.test', 'ACTIVE');
SET app.tenant_id = '00000000-0000-0000-0000-000000000003';
INSERT INTO merchants (id, created_at, updated_at, tenant_id, merchant_code, name, email, status)
VALUES ('33333333-3333-3333-3333-333333333333', now(), now(), '00000000-0000-0000-0000-000000000003',
        'BENCH-SMALL-B', 'Bench Small B', 'bench-b@example.test', 'ACTIVE');

-- --- payments: :n total, ~90% in the default tenant (skew), mixed statuses --
-- Status mix (by row number): 0-69 CAPTURED, 70-79 PARTIALLY_REFUNDED,
-- 80-89 AUTHORIZED, 90-94 REFUNDED, 95-99 CREATED.
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
INSERT INTO payments (id, created_at, updated_at, tenant_id, merchant_id, merchant_reference,
                      amount_paise, currency, status, captured_paise, refunded_paise, fee_paise,
                      authorized_at, captured_at, version)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
       '11111111-1111-1111-1111-111111111111',
       'BENCH-PAY-' || lpad(g::text, 7, '0'),
       amt, 'INR',
       CASE WHEN g % 100 < 70 THEN 'CAPTURED'
            WHEN g % 100 < 80 THEN 'PARTIALLY_REFUNDED'
            WHEN g % 100 < 90 THEN 'AUTHORIZED'
            WHEN g % 100 < 95 THEN 'REFUNDED'
            ELSE 'CREATED' END,
       CASE WHEN g % 100 < 80 THEN amt WHEN g % 100 < 95 THEN amt ELSE 0 END,
       CASE WHEN g % 100 >= 70 AND g % 100 < 80 THEN LEAST(500, amt)
            WHEN g % 100 >= 90 AND g % 100 < 95 THEN amt ELSE 0 END,
       CASE WHEN g % 100 < 95 THEN amt * 2 / 100 ELSE 0 END,
       CASE WHEN g % 100 >= 80 AND g % 100 < 95 THEN now() - interval '2 days' ELSE NULL END,
       CASE WHEN g % 100 < 95 THEN TIMESTAMP '2026-12-01 00:00:00+00' + (random() * interval '3 days') ELSE NULL END,
       0
FROM (SELECT g, (1000 + (random() * 99000)::bigint) AS amt
      FROM generate_series(1, (:n * 9 / 10)) g) s;

SET app.tenant_id = '00000000-0000-0000-0000-000000000002';
INSERT INTO payments (id, created_at, updated_at, tenant_id, merchant_id, merchant_reference,
                      amount_paise, currency, status, captured_paise, refunded_paise, fee_paise,
                      authorized_at, captured_at, version)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000002',
       '22222222-2222-2222-2222-222222222222',
       'BENCH-SMALL-A-' || lpad(g::text, 7, '0'),
       amt, 'INR', 'CAPTURED', amt, 0, amt * 2 / 100,
       now() - interval '2 days',
       TIMESTAMP '2026-12-01 00:00:00+00' + (random() * interval '3 days'), 0
FROM (SELECT g, (1000 + (random() * 99000)::bigint) AS amt
      FROM generate_series(1, (:n / 20)) g) s;

SET app.tenant_id = '00000000-0000-0000-0000-000000000003';
INSERT INTO payments (id, created_at, updated_at, tenant_id, merchant_id, merchant_reference,
                      amount_paise, currency, status, captured_paise, refunded_paise, fee_paise,
                      authorized_at, captured_at, version)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000003',
       '33333333-3333-3333-3333-333333333333',
       'BENCH-SMALL-B-' || lpad(g::text, 7, '0'),
       amt, 'INR', 'CAPTURED', amt, 0, amt * 2 / 100,
       now() - interval '2 days',
       TIMESTAMP '2026-12-01 00:00:00+00' + (random() * interval '3 days'), 0
FROM (SELECT g, (1000 + (random() * 99000)::bigint) AS amt
      FROM generate_series(1, (:n / 20)) g) s;

SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
-- --- journal entries: one balanced capture entry per captured payment -------
-- (Dr 1000 amount / Cr 2000 net / Cr 3000 fee), posted_at = captured_at.
INSERT INTO journal_entries (id, created_at, updated_at, tenant_id, entry_ref, business_type,
                             business_ref, currency, status, posted_at, description)
SELECT gen_random_uuid(), now(), now(), p.tenant_id,
       'JE-BENCH-' || p.merchant_reference, 'PAYMENT', p.id::text, 'INR', 'POSTED',
       p.captured_at, 'Bench capture ' || p.merchant_reference
FROM payments p WHERE p.merchant_reference LIKE 'BENCH-%' AND p.captured_paise > 0;

INSERT INTO journal_entry_lines (id, created_at, updated_at, tenant_id, journal_entry_id,
                                 ledger_account_id, debit_paise, credit_paise, description)
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       p.captured_paise, 0, 'Processor receivable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '1000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.captured_paise - p.fee_paise, 'Merchant payable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '2000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.fee_paise, 'Fee revenue 2%'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '3000'
WHERE e.entry_ref LIKE 'JE-BENCH-%' AND p.fee_paise > 0;

SET app.tenant_id = '00000000-0000-0000-0000-000000000002';
-- --- journal entries: one balanced capture entry per captured payment -------
-- (Dr 1000 amount / Cr 2000 net / Cr 3000 fee), posted_at = captured_at.
INSERT INTO journal_entries (id, created_at, updated_at, tenant_id, entry_ref, business_type,
                             business_ref, currency, status, posted_at, description)
SELECT gen_random_uuid(), now(), now(), p.tenant_id,
       'JE-BENCH-' || p.merchant_reference, 'PAYMENT', p.id::text, 'INR', 'POSTED',
       p.captured_at, 'Bench capture ' || p.merchant_reference
FROM payments p WHERE p.merchant_reference LIKE 'BENCH-%' AND p.captured_paise > 0;

INSERT INTO journal_entry_lines (id, created_at, updated_at, tenant_id, journal_entry_id,
                                 ledger_account_id, debit_paise, credit_paise, description)
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       p.captured_paise, 0, 'Processor receivable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '1000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.captured_paise - p.fee_paise, 'Merchant payable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '2000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.fee_paise, 'Fee revenue 2%'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '3000'
WHERE e.entry_ref LIKE 'JE-BENCH-%' AND p.fee_paise > 0;

SET app.tenant_id = '00000000-0000-0000-0000-000000000003';
-- --- journal entries: one balanced capture entry per captured payment -------
-- (Dr 1000 amount / Cr 2000 net / Cr 3000 fee), posted_at = captured_at.
INSERT INTO journal_entries (id, created_at, updated_at, tenant_id, entry_ref, business_type,
                             business_ref, currency, status, posted_at, description)
SELECT gen_random_uuid(), now(), now(), p.tenant_id,
       'JE-BENCH-' || p.merchant_reference, 'PAYMENT', p.id::text, 'INR', 'POSTED',
       p.captured_at, 'Bench capture ' || p.merchant_reference
FROM payments p WHERE p.merchant_reference LIKE 'BENCH-%' AND p.captured_paise > 0;

INSERT INTO journal_entry_lines (id, created_at, updated_at, tenant_id, journal_entry_id,
                                 ledger_account_id, debit_paise, credit_paise, description)
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       p.captured_paise, 0, 'Processor receivable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '1000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.captured_paise - p.fee_paise, 'Merchant payable'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '2000'
WHERE e.entry_ref LIKE 'JE-BENCH-%'
UNION ALL
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       0, p.fee_paise, 'Fee revenue 2%'
FROM journal_entries e
JOIN payments p ON p.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code = '3000'
WHERE e.entry_ref LIKE 'JE-BENCH-%' AND p.fee_paise > 0;

-- --- one settlement batch over the first 500 captured big-merchant payments -
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
INSERT INTO settlement_batches (id, created_at, updated_at, tenant_id, merchant_id, batch_ref,
                                period_start, period_end, status, gross_amount_paise, fee_amount_paise,
                                refund_amount_paise, net_payable_paise, cutoff_at,
                                cutoff_timezone, cutoff_policy)
SELECT '44444444-4444-4444-4444-444444444444', now(), now(), '00000000-0000-0000-0000-000000000001',
       '11111111-1111-1111-1111-111111111111', 'STL-BENCH-001', DATE '2026-12-01', DATE '2026-12-03',
       'COMPLETED', sum(captured_paise), sum(fee_paise), sum(refunded_paise),
       sum(captured_paise - fee_paise - refunded_paise),
       TIMESTAMP '2026-12-03 18:29:59+00', 'Asia/Kolkata', 'PERIOD_END_23_59_59_ASIA_KOLKATA'
FROM (SELECT captured_paise, fee_paise, refunded_paise FROM payments
      WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
        AND merchant_id = '11111111-1111-1111-1111-111111111111'
        AND status IN ('CAPTURED','PARTIALLY_REFUNDED')
      ORDER BY captured_at ASC, id ASC LIMIT 500) s;

INSERT INTO settlement_items (id, created_at, updated_at, tenant_id, settlement_batch_id, payment_id,
                              gross_amount_paise, fee_amount_paise, refund_amount_paise, net_payable_paise)
SELECT gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
       '44444444-4444-4444-4444-444444444444', p.id,
       p.captured_paise, p.fee_paise, p.refunded_paise, p.captured_paise - p.fee_paise - p.refunded_paise
FROM (SELECT id, captured_paise, fee_paise, refunded_paise FROM payments
      WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
        AND merchant_id = '11111111-1111-1111-1111-111111111111'
        AND status IN ('CAPTURED','PARTIALLY_REFUNDED')
      ORDER BY captured_at ASC, id ASC LIMIT 500) p;

UPDATE payments SET settlement_batch_id = '44444444-4444-4444-4444-444444444444'
WHERE id IN (SELECT payment_id FROM settlement_items
             WHERE settlement_batch_id = '44444444-4444-4444-4444-444444444444');

-- settlement entry (Dr 2000 net / Cr 4000 net) + payout entry (Dr 4000 / Cr 1000)
INSERT INTO journal_entries (id, created_at, updated_at, tenant_id, entry_ref, business_type,
                             business_ref, currency, status, posted_at, description)
VALUES (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
        'JE-BENCH-STL-001', 'SETTLEMENT', '44444444-4444-4444-4444-444444444444', 'INR', 'POSTED',
        now(), 'Bench settlement STL-BENCH-001'),
       (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
        'JE-BENCH-PAY-001', 'PAYOUT', '44444444-4444-4444-4444-444444444444', 'INR', 'POSTED',
        now(), 'Bench payout STL-BENCH-001');

INSERT INTO journal_entry_lines (id, created_at, updated_at, tenant_id, journal_entry_id,
                                 ledger_account_id, debit_paise, credit_paise, description)
SELECT gen_random_uuid(), now(), now(), e.tenant_id, e.id, a.id,
       CASE WHEN e.business_type = 'SETTLEMENT' AND a.code = '2000' THEN b.net_payable_paise
            WHEN e.business_type = 'PAYOUT' AND a.code = '4000' THEN b.net_payable_paise ELSE 0 END,
       CASE WHEN e.business_type = 'SETTLEMENT' AND a.code = '4000' THEN b.net_payable_paise
            WHEN e.business_type = 'PAYOUT' AND a.code = '1000' THEN b.net_payable_paise ELSE 0 END,
       'Bench settlement/payout'
FROM journal_entries e
JOIN settlement_batches b ON b.id::text = e.business_ref
JOIN ledger_accounts a ON a.tenant_id = e.tenant_id AND a.code IN ('1000','2000','4000')
WHERE e.entry_ref LIKE 'JE-BENCH-%-001'
  AND ((e.business_type = 'SETTLEMENT' AND a.code IN ('2000','4000'))
    OR (e.business_type = 'PAYOUT' AND a.code IN ('4000','1000')));

ANALYZE payments; ANALYZE journal_entries; ANALYZE journal_entry_lines;
ANALYZE settlement_items; ANALYZE statement_lines;

SELECT 'bench seed done' AS status,
       (SELECT count(*) FROM payments WHERE merchant_reference LIKE 'BENCH-%') AS payments,
       (SELECT count(*) FROM journal_entries WHERE entry_ref LIKE 'JE-BENCH-%') AS journal_entries,
       (SELECT count(*) FROM journal_entry_lines l JOIN journal_entries e ON e.id = l.journal_entry_id
         WHERE e.entry_ref LIKE 'JE-BENCH-%') AS journal_lines;
