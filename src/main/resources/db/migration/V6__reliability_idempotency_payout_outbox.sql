-- LedgerFlow V6: reliability and failure modes (Phase 2).
--
-- Contents:
--   1. idempotency_records: lifecycle status (IN_PROGRESS / COMPLETED) and
--      hash_version, so a concurrent duplicate can be answered 409
--      IDEMPOTENCY_IN_PROGRESS instead of starting a second operation,
--      and so hashes computed by the old ad-hoc function keep validating
--      under hash_version 1 while new canonical-JSON hashes are version 2.
--   2. settlement_batches: originating timezone + cutoff policy for the
--      Asia/Kolkata period-end rule. Existing batches are backfilled
--      honestly as LEGACY_UTC_PERIOD_END / UTC: they were cut off at
--      period-end 23:59:59 UTC, and that must not be rewritten as Kolkata.
--   3. settlement_items: uniqueness that makes "one active allocation per
--      source payment" a database fact, not just an application check:
--      one row per (tenant, payment) and one row per (tenant, batch, payment).
--      A pre-check aborts the migration with a clear message if the live
--      data already contains a double allocation (it must be resolved by
--      hand first; this migration never deletes rows).
--   4. payout_attempts: the simulated payout lifecycle (PENDING /
--      SUCCEEDED / FAILED), one SUCCEEDED attempt per batch at most
--      (partial unique index), attempt history preserved.
--   5. outbox_events: durable outbox, written in the same transaction as
--      each financial command. Write side only in this phase: no worker
--      exists yet (see docs/OUTBOX.md for the claim/lease protocol that
--      is the defined next step).
--
-- Ordering rule (learned from the V4 deploy failure): every composite FK
-- below references a unique constraint created in an EARLIER migration.
-- payout_attempts references settlement_batches (tenant_id, id), whose
-- unique constraint uq_settlement_tenant_id was created by V4. Nothing
-- in this migration references a unique constraint created later in
-- this same migration. Verified by reading this file top to bottom.

-- ---------------------------------------------------------- 1. idempotency
ALTER TABLE idempotency_records
    ADD COLUMN IF NOT EXISTS status VARCHAR(32) NOT NULL DEFAULT 'COMPLETED'
        CONSTRAINT chk_idempotency_status CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    ADD COLUMN IF NOT EXISTS hash_version INT NOT NULL DEFAULT 1;
-- Every pre-V6 row was written only after its operation completed, so
-- COMPLETED is the true backfill. hash_version 1 is the ad-hoc
-- string-concat hash those rows were stored under; replays compare them
-- with the legacy function, never with the v2 canonical hash.

-- --------------------------------------------- 2. settlement cutoff policy
ALTER TABLE settlement_batches
    ADD COLUMN IF NOT EXISTS cutoff_timezone VARCHAR(64),
    ADD COLUMN IF NOT EXISTS cutoff_policy VARCHAR(64);
UPDATE settlement_batches
    SET cutoff_timezone = 'UTC', cutoff_policy = 'LEGACY_UTC_PERIOD_END'
    WHERE cutoff_timezone IS NULL OR cutoff_policy IS NULL;
ALTER TABLE settlement_batches
    ALTER COLUMN cutoff_timezone SET NOT NULL,
    ALTER COLUMN cutoff_policy SET NOT NULL;

-- --------------------------------------- 3. settlement_items uniqueness
-- Abort loudly (instead of a cryptic constraint error) if live data
-- already double-allocates a payment. No rows are deleted or changed.
DO $$
DECLARE
    dup_count int;
BEGIN
    SELECT count(*) INTO dup_count FROM (
        SELECT tenant_id, payment_id FROM settlement_items
        GROUP BY tenant_id, payment_id HAVING count(*) > 1
    ) d;
    IF dup_count > 0 THEN
        RAISE EXCEPTION 'V6 blocked: % payment(s) are allocated to more than one settlement batch; resolve the double allocation before migrating', dup_count;
    END IF;
END $$;

ALTER TABLE settlement_items
    ADD CONSTRAINT uq_settlement_item_tenant_payment UNIQUE (tenant_id, payment_id);
ALTER TABLE settlement_items
    ADD CONSTRAINT uq_settlement_item_tenant_batch_payment UNIQUE (tenant_id, settlement_batch_id, payment_id);

-- ------------------------------------------------------- 4. payout attempts
CREATE TABLE IF NOT EXISTS payout_attempts (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL,
    settlement_batch_id UUID NOT NULL,
    attempt_number INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    amount_paise BIGINT NOT NULL,
    failure_reason VARCHAR(500),
    CONSTRAINT chk_payout_attempt_number CHECK (attempt_number > 0),
    CONSTRAINT chk_payout_amount CHECK (amount_paise >= 0),
    CONSTRAINT chk_payout_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT uq_payout_tenant_batch_attempt UNIQUE (tenant_id, settlement_batch_id, attempt_number),
    -- References uq_settlement_tenant_id, created by V4 (earlier migration).
    CONSTRAINT fk_payout_tenant_batch
        FOREIGN KEY (tenant_id, settlement_batch_id) REFERENCES settlement_batches (tenant_id, id)
);
-- At most one successful payout posting per batch: the payout ledger
-- entry is made exactly once, on the single SUCCEEDED attempt.
CREATE UNIQUE INDEX IF NOT EXISTS uq_payout_one_success_per_batch
    ON payout_attempts (tenant_id, settlement_batch_id) WHERE status = 'SUCCEEDED';
CREATE INDEX IF NOT EXISTS idx_payout_tenant_batch
    ON payout_attempts (tenant_id, settlement_batch_id, attempt_number);

-- ------------------------------------------------------------- 5. outbox
CREATE TABLE IF NOT EXISTS outbox_events (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL DEFAULT '{}',
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0,
    claimed_by VARCHAR(128),
    claimed_until TIMESTAMPTZ,
    processed_at TIMESTAMPTZ,
    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'CLAIMED', 'DONE', 'FAILED')),
    CONSTRAINT chk_outbox_attempts CHECK (attempt_count >= 0)
);
CREATE INDEX IF NOT EXISTS idx_outbox_tenant_status_created
    ON outbox_events (tenant_id, status, created_at);

-- ------------------------------------------------- Row-Level Security
-- Same policy shape as V4: a row is visible / writable only when its
-- tenant matches app.tenant_id; missing context returns no rows.
DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['payout_attempts', 'outbox_events']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format(
            'CREATE POLICY tenant_isolation ON %I ' ||
            'USING (tenant_id::text = current_setting(%L, true)) ' ||
            'WITH CHECK (tenant_id::text = current_setting(%L, true))',
            t, 'app.tenant_id', 'app.tenant_id');
    END LOOP;
END $$;

-- ------------------------------------------- 6. refund approval key
-- The client's Idempotency-Key for an above-threshold refund, so the
-- approval's execution can store the result against the original key
-- (see PaymentService / AdjustmentService). Nullable: approvals created
-- before Phase 2 carry no key. No backfill is possible or needed.
ALTER TABLE refund_approvals ADD COLUMN IF NOT EXISTS idempotency_key VARCHAR(128);
