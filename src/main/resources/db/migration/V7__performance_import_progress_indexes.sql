-- LedgerFlow V7: performance (Phase 3).
--
-- 1. Import progress state on statement_imports. Before V7 an import was
--    one giant transaction with a single row written at the start and once
--    at the end, so a failure rolled everything back and left nothing to
--    resume from (audit PERFORMANCE §7, "Persist progress every bounded
--    batch" was Missing). The import now runs in bounded batches, each in
--    its own short transaction, and persists processed_rows / counts after
--    every batch. Status values: IN_PROGRESS (a batch run is under way or
--    a previous run failed mid-way), COMPLETED, FAILED. Pre-V7 rows were
--    all completed imports, so their status 'IMPORTED' is backfilled to
--    'COMPLETED' honestly, not rewritten as something else.
--    suppressed_exception_count records how many exception rows were NOT
--    created because the per-import exception cap was reached (audit §7,
--    "Keep exception samples bounded" was Partial: the count was unbounded).
--    error_message is capped at 1000 chars by the service; the column is
--    VARCHAR(1000).
--    Safe backfill: only ADD COLUMN with defaults + one UPDATE of the
--    status label. No rows are deleted or rewritten.
-- 2. Tenant-leading indexes, each justified by a measured query plan in
--    bench/baseline-explain.txt + bench/after-index-explain.txt (10,000
--    seeded payments, 8,552 journal entries, PostgreSQL 16.15 local):
--    - idx_payments_tenant_merchant_status_created
--      (tenant_id, merchant_id, status, created_at, id): the keyset
--      payment timeline orders by (created_at, id) within one merchant +
--      status. At 10k rows the planner still seq-scans (the big merchant
--      holds 70% of the tenant's rows, so the filter is not selective);
--      the index is for the timeline's ORDER BY, which a seq scan +
--      top-N sort cannot serve without scanning at 100k+ rows, and it
--      keeps the tenant-leading shape the spec requires. No plan change
--      was claimed at 10k rows; see docs/BENCHMARKS.md.
--    - idx_payments_tenant_status_captured
--      (tenant_id, status, captured_at): the unmatched-internal scan is
--      now merchant/date-scoped (captured_at range). At 10k rows the
--      seeded window still covers most rows (seed spans 3 days), so the
--      planner seq-scans; the index serves the range scan once statements
--      cover a window much smaller than the payment history.
--    - idx_statement_lines_tenant_payment_ref
--      (tenant_id, payment_ref): the matching key the spec names
--      (§7: index (tenant_id, source_reference)); V3 only had
--      (statement_import_id) and (payment_ref) without the tenant lead.
--    Deliberately NOT added: a (status) index for findByStatus alone —
--    Q3 measured 4.5 ms with a seq scan at 10k rows and the tenant-led
--    index above covers the same filter with the tenant first.
--
-- Migration-ordering rule (Phases 1-2 lesson): no composite FK is added
-- here, so no unique-constraint ordering issue can arise. All three
-- indexes are plain CREATE INDEX (no CONCURRENTLY: Flyway runs inside a
-- transaction and live tables are small).

-- --- 1. import progress state ---------------------------------------------
ALTER TABLE statement_imports
    ADD COLUMN IF NOT EXISTS processed_rows INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS suppressed_exception_count INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS error_message VARCHAR(1000);

UPDATE statement_imports SET status = 'COMPLETED' WHERE status = 'IMPORTED';

-- --- 2. tenant-leading indexes --------------------------------------------
CREATE INDEX IF NOT EXISTS idx_payments_tenant_merchant_status_created
    ON payments (tenant_id, merchant_id, status, created_at, id);
CREATE INDEX IF NOT EXISTS idx_payments_tenant_status_captured
    ON payments (tenant_id, status, captured_at);
CREATE INDEX IF NOT EXISTS idx_statement_lines_tenant_payment_ref
    ON statement_lines (tenant_id, payment_ref);
