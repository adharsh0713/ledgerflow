-- SCRATCH — Phase 3 statement-file generator (SQL). NOT the Phase 4 generator.
-- Writes a CSV with a realistic mix: ~80% exact, ~10% amount mismatch,
-- ~5% date mismatch, ~5% unmatched-external, plus extra external rows.
-- Referenced payments are :nrefs of the big merchant's captured payments,
-- so (total - nrefs) big-merchant payments stay unmatched-internal.
-- Usage:
--   PGPASSWORD=ledgerflow psql -h localhost -U ledgerflow -d ledgerflow_bench \
--       -v total=10000 -v nrefs=8000 -o /tmp/stmt-10k.csv -A -t -F, -f bench/gen-statement.sql
-- (header line is emitted by the query itself; use -A -t -F, for raw CSV.)
-- RLS is FORCE: the refs subquery needs app.tenant_id set.
SET app.tenant_id = '00000000-0000-0000-0000-000000000001';
SELECT 'statement_ref,payment_ref,amount_paise,currency,value_date'
UNION ALL
(SELECT 'BENCH-STMT-' || lpad(rn::text, 7, '0') || ',' || merchant_reference || ','
       || CASE WHEN rn % 20 < 16 THEN captured_paise
               WHEN rn % 20 < 18 THEN captured_paise - 1
               ELSE captured_paise END
       || ',INR,' || (vd + CASE WHEN rn % 20 = 18 THEN 5 ELSE 0 END)::text
FROM (SELECT merchant_reference, captured_paise, captured_at::date AS vd,
             row_number() OVER (ORDER BY merchant_reference) AS rn
      FROM payments
      WHERE tenant_id = '00000000-0000-0000-0000-000000000001'
        AND merchant_id = '11111111-1111-1111-1111-111111111111'
        AND status IN ('CAPTURED', 'PARTIALLY_REFUNDED')
      ORDER BY merchant_reference LIMIT :nrefs) r)
UNION ALL
(SELECT 'BENCH-STMT-EXT-' || lpad(g::text, 7, '0') || ',BENCH-EXT-' || lpad(g::text, 7, '0')
       || ',' || (1000 + (g % 99000)) || ',INR,2026-12-02'
FROM generate_series(1, (:total - :nrefs)) g);
