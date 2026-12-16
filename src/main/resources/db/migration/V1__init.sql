-- LedgerFlow V1: full schema.
-- Money is BIGINT paise everywhere. No float/double anywhere.
-- Enums are VARCHAR with CHECK constraints (readable in psql, no PG enum types).

CREATE TABLE merchants (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    merchant_code VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(200) NOT NULL,
    email VARCHAR(200),
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    CONSTRAINT chk_merchant_status CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE TABLE payments (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    merchant_reference VARCHAR(128) NOT NULL,
    amount_paise BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL DEFAULT 'INR',
    status VARCHAR(32) NOT NULL,
    captured_paise BIGINT NOT NULL DEFAULT 0,
    refunded_paise BIGINT NOT NULL DEFAULT 0,
    fee_paise BIGINT NOT NULL DEFAULT 0,
    authorized_at TIMESTAMPTZ,
    captured_at TIMESTAMPTZ,
    settlement_batch_id UUID,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_payment_merchant_reference UNIQUE (merchant_id, merchant_reference),
    CONSTRAINT chk_payment_amount CHECK (amount_paise > 0),
    CONSTRAINT chk_payment_captured CHECK (captured_paise >= 0 AND captured_paise <= amount_paise),
    CONSTRAINT chk_payment_refunded CHECK (refunded_paise >= 0 AND refunded_paise <= captured_paise),
    CONSTRAINT chk_payment_fee CHECK (fee_paise >= 0),
    CONSTRAINT chk_payment_currency CHECK (currency = 'INR'),
    CONSTRAINT chk_payment_status CHECK (status IN
        ('CREATED', 'AUTHORIZED', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED', 'FAILED'))
);
CREATE TABLE payment_attempts (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    payment_id UUID NOT NULL REFERENCES payments(id),
    type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    amount_paise BIGINT,
    reason VARCHAR(500),
    CONSTRAINT chk_attempt_type CHECK (type IN ('AUTHORIZATION', 'CAPTURE', 'REFUND', 'VOID')),
    CONSTRAINT chk_attempt_status CHECK (status IN ('SUCCESS', 'FAILED'))
);

CREATE TABLE ledger_accounts (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    code VARCHAR(16) NOT NULL UNIQUE,
    name VARCHAR(128) NOT NULL,
    type VARCHAR(32) NOT NULL,
    CONSTRAINT chk_account_type CHECK (type IN ('ASSET', 'LIABILITY', 'REVENUE'))
);

CREATE TABLE journal_entries (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    entry_ref VARCHAR(64) NOT NULL UNIQUE,
    business_type VARCHAR(32) NOT NULL,
    business_ref VARCHAR(128) NOT NULL,
    currency VARCHAR(3) NOT NULL DEFAULT 'INR',
    status VARCHAR(32) NOT NULL DEFAULT 'POSTED',
    posted_at TIMESTAMPTZ NOT NULL,
    description VARCHAR(500),
    CONSTRAINT chk_entry_currency CHECK (currency = 'INR')
);

CREATE TABLE journal_entry_lines (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    journal_entry_id UUID NOT NULL REFERENCES journal_entries(id),
    ledger_account_id UUID NOT NULL REFERENCES ledger_accounts(id),
    debit_paise BIGINT NOT NULL DEFAULT 0,
    credit_paise BIGINT NOT NULL DEFAULT 0,
    description VARCHAR(500),
    CONSTRAINT chk_line_amounts CHECK (debit_paise >= 0 AND credit_paise >= 0),
    CONSTRAINT chk_line_one_side CHECK (debit_paise = 0 OR credit_paise = 0)
);

CREATE TABLE settlement_batches (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    batch_ref VARCHAR(64) NOT NULL UNIQUE,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    period_start DATE NOT NULL,
    period_end DATE NOT NULL,
    cutoff_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(32) NOT NULL,
    gross_amount_paise BIGINT NOT NULL DEFAULT 0,
    fee_amount_paise BIGINT NOT NULL DEFAULT 0,
    refund_amount_paise BIGINT NOT NULL DEFAULT 0,
    net_payable_paise BIGINT NOT NULL DEFAULT 0,
    item_count INT NOT NULL DEFAULT 0,
    CONSTRAINT uq_settlement_merchant_period UNIQUE (merchant_id, period_start, period_end),
    CONSTRAINT chk_settlement_status CHECK (status IN ('PENDING', 'PROCESSED', 'COMPLETED', 'FAILED')),
    CONSTRAINT chk_settlement_period CHECK (period_start <= period_end),
    CONSTRAINT chk_settlement_amounts CHECK (gross_amount_paise >= 0 AND fee_amount_paise >= 0
        AND refund_amount_paise >= 0 AND net_payable_paise >= 0)
);

CREATE TABLE settlement_items (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    settlement_batch_id UUID NOT NULL REFERENCES settlement_batches(id),
    payment_id UUID NOT NULL REFERENCES payments(id),
    gross_amount_paise BIGINT NOT NULL,
    fee_amount_paise BIGINT NOT NULL,
    refund_amount_paise BIGINT NOT NULL,
    net_payable_paise BIGINT NOT NULL,
    CONSTRAINT chk_item_amounts CHECK (gross_amount_paise >= 0 AND fee_amount_paise >= 0
        AND refund_amount_paise >= 0 AND net_payable_paise >= 0)
);

-- settlement_batches is created above, so the payments -> batch FK is added here.
ALTER TABLE payments
    ADD CONSTRAINT fk_payment_settlement_batch
    FOREIGN KEY (settlement_batch_id) REFERENCES settlement_batches(id);

CREATE TABLE statement_imports (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_hash VARCHAR(64) NOT NULL UNIQUE,
    status VARCHAR(32) NOT NULL DEFAULT 'IMPORTED',
    total_rows INT NOT NULL DEFAULT 0,
    matched_count INT NOT NULL DEFAULT 0,
    exception_count INT NOT NULL DEFAULT 0,
    imported_by VARCHAR(128)
);

CREATE TABLE statement_lines (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    statement_import_id UUID NOT NULL REFERENCES statement_imports(id),
    statement_ref VARCHAR(128) NOT NULL,
    payment_ref VARCHAR(128) NOT NULL,
    amount_paise BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL DEFAULT 'INR',
    value_date DATE NOT NULL,
    status VARCHAR(32) NOT NULL,
    matched_payment_id UUID,
    note VARCHAR(1000),
    CONSTRAINT chk_line_currency CHECK (currency = 'INR'),
    CONSTRAINT chk_line_amount CHECK (amount_paise >= 0),
    CONSTRAINT chk_line_status CHECK (status IN
        ('MATCHED', 'AMOUNT_MISMATCH', 'DATE_MISMATCH', 'UNMATCHED_EXTERNAL', 'AMBIGUOUS'))
);

CREATE TABLE reconciliation_matches (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    statement_line_id UUID NOT NULL REFERENCES statement_lines(id),
    payment_id UUID NOT NULL REFERENCES payments(id),
    match_type VARCHAR(32) NOT NULL DEFAULT 'EXACT',
    matched_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE reconciliation_exceptions (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    type VARCHAR(32) NOT NULL,
    severity VARCHAR(32) NOT NULL DEFAULT 'MEDIUM',
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    statement_line_id UUID REFERENCES statement_lines(id),
    payment_id UUID REFERENCES payments(id),
    description VARCHAR(1000) NOT NULL,
    assigned_to VARCHAR(128),
    resolution_notes VARCHAR(2000),
    resolved_by VARCHAR(128),
    resolved_at TIMESTAMPTZ,
    CONSTRAINT chk_exc_type CHECK (type IN
        ('AMOUNT_MISMATCH', 'DATE_MISMATCH', 'UNMATCHED_INTERNAL', 'UNMATCHED_EXTERNAL', 'AMBIGUOUS_MATCH')),
    CONSTRAINT chk_exc_severity CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT chk_exc_status CHECK (status IN ('OPEN', 'IN_REVIEW', 'RESOLVED'))
);

CREATE TABLE idempotency_records (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    merchant_id VARCHAR(128),
    operation VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_body TEXT NOT NULL,
    http_status INT NOT NULL,
    CONSTRAINT uq_idempotency_key_scope UNIQUE (idempotency_key, merchant_id, operation)
);

CREATE TABLE audit_logs (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    actor VARCHAR(128) NOT NULL,
    action VARCHAR(128) NOT NULL,
    entity_type VARCHAR(128) NOT NULL,
    entity_id VARCHAR(128),
    details VARCHAR(2000)
);
