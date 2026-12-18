-- LedgerFlow V4: multi-tenant identity and data isolation (SaaS-1 / SaaS-2).
--
-- CORRECTION to SAAS_USERS_ROLES_UX.md §9.3 (fixed in that doc in Phase 1):
-- the M1 baseline had NO app_users / user_roles / merchant_user_access tables
-- at all. This migration therefore CREATES the whole identity model from
-- scratch; there is no user_roles table to deprecate or migrate from.
--
-- Default tenant: a single seeded tenant with the FIXED id
-- 00000000-0000-0000-0000-000000000001. Every pre-existing row is backfilled
-- into it, so the migration never wipes data. New code resolves the tenant
-- from the authenticated principal; the fixed id only makes the backfill
-- and the no-principal (test / internal job) fallback deterministic.
--
-- Row-Level Security: enabled + FORCED on every tenant-owned table at the
-- END of this script. Policies compare tenant_id to the transaction/session
-- setting app.tenant_id; an absent setting matches nothing (fail closed).
-- The runtime DB user is the table owner on the hosted Neon database (the
-- Antideploy DATABASE_URL user), so there is NO separate runtime role that
-- could be denied BYPASSRLS or schema ownership: FORCE RLS is what makes
-- the policies apply to the owner too. Isolation is therefore enforced
-- primarily at the application layer (tenant-scoped repositories +
-- AuthorizationService + MerchantScopeService) with RLS as defense in depth.
-- The application sets app.tenant_id on every pooled connection checkout
-- (see TenantAwareDataSource) and resets it on return.
--
-- WARNING for future migrations: once RLS is enabled, any later migration
-- that reads/writes a tenant-owned table must first set the context, e.g.
--   SELECT set_config('app.tenant_id', '00000000-0000-0000-0000-000000000001', true);
-- inside its transaction, or its statements will see/affect zero rows.
--
-- Demo accounts: seeded as DB-backed users in the default tenant
-- (operator -> OPERATIONS_MANAGER, auditor -> AUDITOR read-only,
-- merchant -> MERCHANT_VIEWER assigned to the earliest existing
-- merchant only, platform -> PLATFORM_ADMIN). Passwords are stored
-- only as BCrypt hashes; V10 disables these accounts.

-- ---------------------------------------------------------------- identity
CREATE TABLE tenants (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    slug VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(200) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Kolkata',
    contact_email VARCHAR(200),
    refund_approval_threshold_paise BIGINT NOT NULL DEFAULT 500000,
    CONSTRAINT chk_tenant_status CHECK (status IN ('TRIAL', 'ACTIVE', 'PAST_DUE', 'SUSPENDED', 'CLOSED'))
);

CREATE TABLE app_users (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    username VARCHAR(128) NOT NULL UNIQUE,
    email VARCHAR(200) NOT NULL UNIQUE,
    password_hash VARCHAR(128) NOT NULL,
    display_name VARCHAR(200),
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    failed_login_count INT NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ,
    last_login_at TIMESTAMPTZ,
    CONSTRAINT chk_app_user_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);

CREATE TABLE tenant_memberships (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL REFERENCES tenants(id),
    user_id UUID NOT NULL REFERENCES app_users(id),
    role VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    invited_by VARCHAR(200),
    last_login_at TIMESTAMPTZ,
    CONSTRAINT uq_membership_tenant_user UNIQUE (tenant_id, user_id),
    CONSTRAINT chk_membership_role CHECK (role IN
        ('TENANT_OWNER', 'TENANT_ADMIN', 'OPERATIONS_MANAGER', 'OPERATIONS_OPERATOR',
         'RECONCILIATION_OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')),
    CONSTRAINT chk_membership_status CHECK (status IN ('ACTIVE', 'DISABLED', 'REVOKED'))
);

CREATE TABLE tenant_invitations (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL REFERENCES tenants(id),
    email VARCHAR(200) NOT NULL,
    role VARCHAR(64) NOT NULL,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    expires_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    invited_by VARCHAR(200),
    CONSTRAINT chk_invitation_role CHECK (role IN
        ('TENANT_OWNER', 'TENANT_ADMIN', 'OPERATIONS_MANAGER', 'OPERATIONS_OPERATOR',
         'RECONCILIATION_OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')),
    CONSTRAINT chk_invitation_status CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REVOKED'))
);

CREATE TABLE merchant_user_access (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL REFERENCES tenants(id),
    membership_id UUID NOT NULL REFERENCES tenant_memberships(id),
    merchant_id UUID NOT NULL,
    CONSTRAINT uq_merchant_access UNIQUE (membership_id, merchant_id)
);

CREATE TABLE platform_user_roles (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES app_users(id),
    role VARCHAR(64) NOT NULL,
    CONSTRAINT uq_platform_role UNIQUE (user_id, role),
    CONSTRAINT chk_platform_role CHECK (role IN ('PLATFORM_ADMIN', 'PLATFORM_SUPPORT'))
);

CREATE TABLE tenant_entitlements (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL UNIQUE REFERENCES tenants(id),
    plan_code VARCHAR(64) NOT NULL DEFAULT 'DEVELOPMENT',
    max_merchants INT,
    max_users INT,
    max_import_rows INT,
    monthly_transaction_limit INT
);

CREATE TABLE user_sessions (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES app_users(id),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    csrf_token_hash VARCHAR(64),
    current_tenant_id UUID REFERENCES tenants(id),
    expires_at TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    user_agent VARCHAR(500),
    ip_address VARCHAR(64)
);

CREATE TABLE password_reset_tokens (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES app_users(id),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ
);

CREATE TABLE api_credentials (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL REFERENCES tenants(id),
    merchant_id UUID NOT NULL,
    public_id VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(200) NOT NULL,
    secret_hash VARCHAR(64) NOT NULL,
    scopes VARCHAR(500) NOT NULL DEFAULT 'payments.read',
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    last_used_at TIMESTAMPTZ,
    CONSTRAINT chk_api_credential_status CHECK (status IN ('ACTIVE', 'REVOKED'))
);

CREATE TABLE refund_approvals (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL,
    payment_id UUID NOT NULL,
    merchant_id UUID NOT NULL,
    amount_paise BIGINT NOT NULL,
    requested_by UUID NOT NULL,
    requested_by_email VARCHAR(200),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    approver_id UUID,
    decided_at TIMESTAMPTZ,
    reason VARCHAR(1000),
    CONSTRAINT chk_refund_approval_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXECUTED')),
    CONSTRAINT chk_refund_approval_amount CHECK (amount_paise > 0)
);

CREATE TABLE financial_adjustments (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    tenant_id UUID NOT NULL,
    merchant_id UUID NOT NULL,
    amount_paise BIGINT NOT NULL,
    direction VARCHAR(32) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_by_email VARCHAR(200),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    approver_id UUID,
    decided_at TIMESTAMPTZ,
    journal_entry_id UUID,
    CONSTRAINT chk_adjustment_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'POSTED')),
    CONSTRAINT chk_adjustment_direction CHECK (direction IN ('CREDIT_MERCHANT', 'DEBIT_MERCHANT')),
    CONSTRAINT chk_adjustment_amount CHECK (amount_paise > 0)
);

-- ------------------------------------------------------- seed default tenant
INSERT INTO tenants (id, created_at, updated_at, slug, name, status, timezone, contact_email, refund_approval_threshold_paise)
VALUES ('00000000-0000-0000-0000-000000000001', now(), now(),
        'default', 'Default Workspace', 'ACTIVE', 'Asia/Kolkata', NULL, 500000)
ON CONFLICT (slug) DO NOTHING;

INSERT INTO tenant_entitlements (id, created_at, updated_at, tenant_id, plan_code, max_merchants, max_users, max_import_rows, monthly_transaction_limit)
VALUES (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
        'DEVELOPMENT', 25, 50, 10000, NULL)
ON CONFLICT (tenant_id) DO NOTHING;

-- Demo users (BCrypt hashes of the demo passwords; see header comment).
INSERT INTO app_users (id, created_at, updated_at, username, email, password_hash, display_name, status)
VALUES
  ('00000000-0000-0000-0000-000000000101', now(), now(), 'operator', 'operator@ledgerflow.demo',
   '$2a$10$Z3RuzuCRE77p0E5wDZoCmOlCkopslrAS0NJAUm5tTouArUV5b7fMG', 'Demo Operator', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000102', now(), now(), 'auditor', 'auditor@ledgerflow.demo',
   '$2a$10$XrwsCDY4Kqww2p1ywDpbmuuYLavGR.mva1NahyHG/9OwlwivI5TPK', 'Demo Auditor', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000103', now(), now(), 'merchant', 'merchant@ledgerflow.demo',
   '$2a$10$ok8ayOErfx3tMNLoKwrkwO7xYyASnKdcl/CmZ6uqmKC297uIABzDe', 'Demo Merchant Viewer', 'ACTIVE'),
  ('00000000-0000-0000-0000-000000000104', now(), now(), 'platform', 'platform@ledgerflow.demo',
   '$2a$10$TTZjn24iW2aMc1VKoVcACOHV/2.OdA.0UTnb/gAEkiGPIK8Pj1G0e', 'Demo Platform Admin', 'ACTIVE')
ON CONFLICT (username) DO NOTHING;

INSERT INTO tenant_memberships (id, created_at, updated_at, tenant_id, user_id, role, status)
VALUES
  (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000101', 'OPERATIONS_MANAGER', 'ACTIVE'),
  (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000102', 'AUDITOR', 'ACTIVE'),
  (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000103', 'MERCHANT_VIEWER', 'ACTIVE')
ON CONFLICT (tenant_id, user_id) DO NOTHING;

INSERT INTO platform_user_roles (id, created_at, updated_at, user_id, role)
VALUES (gen_random_uuid(), now(), now(), '00000000-0000-0000-0000-000000000104', 'PLATFORM_ADMIN')
ON CONFLICT (user_id, role) DO NOTHING;

-- Demo merchant viewer: assigned ONLY to the earliest existing merchant.
-- (Deliberately not all merchants: the audit proved the old login could
-- read every merchant's payments; scope must be explicit and narrow.)
INSERT INTO merchant_user_access (id, created_at, updated_at, tenant_id, membership_id, merchant_id)
SELECT gen_random_uuid(), now(), now(),
       '00000000-0000-0000-0000-000000000001', m.id, merch.id
FROM tenant_memberships m
JOIN merchants merch ON merch.created_at = (SELECT MIN(created_at) FROM merchants)
WHERE m.tenant_id = '00000000-0000-0000-0000-000000000001'
  AND m.user_id = '00000000-0000-0000-0000-000000000103'
  AND NOT EXISTS (SELECT 1 FROM merchant_user_access a WHERE a.membership_id = m.id)
ON CONFLICT (membership_id, merchant_id) DO NOTHING;

-- ------------------------------------------------- tenant_id on all tables
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE payments ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE payment_attempts ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE ledger_accounts ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE journal_entries ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE journal_entry_lines ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE settlement_batches ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE settlement_items ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE statement_imports ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE statement_lines ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE reconciliation_matches ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE reconciliation_exceptions ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE idempotency_records ADD COLUMN IF NOT EXISTS tenant_id UUID;
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS tenant_id UUID;
-- Audit event fields per SAAS §12 (actor_user_id / actor_type / outcome /
-- reason_code / request_id / metadata). Nullable: older rows predate them.
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS actor_user_id UUID;
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS actor_type VARCHAR(32);
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS outcome VARCHAR(32);
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS reason_code VARCHAR(128);
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS request_id VARCHAR(64);
ALTER TABLE audit_logs ADD COLUMN IF NOT EXISTS metadata TEXT;

-- ------------------------------------------------------------- backfill
-- Every pre-existing row belongs to the seeded default tenant. Child rows
-- inherit the tenant from their parent so a cross-tenant link can never be
-- created by the backfill itself.
UPDATE merchants SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE ledger_accounts SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE payments p SET tenant_id = m.tenant_id FROM merchants m WHERE p.merchant_id = m.id AND p.tenant_id IS NULL;
UPDATE payment_attempts a SET tenant_id = p.tenant_id FROM payments p WHERE a.payment_id = p.id AND a.tenant_id IS NULL;
UPDATE journal_entries SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE journal_entry_lines l SET tenant_id = e.tenant_id FROM journal_entries e WHERE l.journal_entry_id = e.id AND l.tenant_id IS NULL;
UPDATE settlement_batches b SET tenant_id = m.tenant_id FROM merchants m WHERE b.merchant_id = m.id AND b.tenant_id IS NULL;
UPDATE settlement_items i SET tenant_id = b.tenant_id FROM settlement_batches b WHERE i.settlement_batch_id = b.id AND i.tenant_id IS NULL;
UPDATE statement_imports SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE statement_lines l SET tenant_id = i.tenant_id FROM statement_imports i WHERE l.statement_import_id = i.id AND l.tenant_id IS NULL;
UPDATE reconciliation_matches m SET tenant_id = l.tenant_id FROM statement_lines l WHERE m.statement_line_id = l.id AND m.tenant_id IS NULL;
UPDATE reconciliation_exceptions e SET tenant_id = COALESCE(
    (SELECT tenant_id FROM statement_lines WHERE id = e.statement_line_id),
    (SELECT tenant_id FROM payments WHERE id = e.payment_id),
    '00000000-0000-0000-0000-000000000001') WHERE e.tenant_id IS NULL;
UPDATE idempotency_records SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE audit_logs SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE refund_approvals SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;
UPDATE financial_adjustments SET tenant_id = '00000000-0000-0000-0000-000000000001' WHERE tenant_id IS NULL;

ALTER TABLE merchants ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE payments ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE payment_attempts ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE ledger_accounts ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE journal_entries ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE journal_entry_lines ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE settlement_batches ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE settlement_items ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE statement_imports ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE statement_lines ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE reconciliation_matches ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE reconciliation_exceptions ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE idempotency_records ALTER COLUMN tenant_id SET NOT NULL;
ALTER TABLE audit_logs ALTER COLUMN tenant_id SET NOT NULL;

-- ------------------------------------------- tenant-scoped unique keys
-- Drop the old global uniques / single-column FKs first (IF EXISTS so a
-- fresh database and a re-run behave the same), then add tenant-scoped ones.
-- settlement_batches (tenant_id, id) must exist BEFORE the payments FK
-- below references it: Postgres requires a matching unique constraint on
-- the referenced columns. The other settlement_batches uniques stay with
-- their table's block further down.
ALTER TABLE settlement_batches ADD CONSTRAINT uq_settlement_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE merchants DROP CONSTRAINT IF EXISTS merchants_merchant_code_key;
ALTER TABLE merchants ADD CONSTRAINT uq_merchant_tenant_code UNIQUE (tenant_id, merchant_code);
ALTER TABLE merchants ADD CONSTRAINT uq_merchant_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE payments DROP CONSTRAINT IF EXISTS uq_payment_merchant_reference;
ALTER TABLE payments DROP CONSTRAINT IF EXISTS payments_merchant_id_fkey;
ALTER TABLE payments DROP CONSTRAINT IF EXISTS fk_payment_settlement_batch;
ALTER TABLE payments ADD CONSTRAINT uq_payment_tenant_merchant_reference UNIQUE (tenant_id, merchant_id, merchant_reference);
ALTER TABLE payments ADD CONSTRAINT uq_payment_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE payments ADD CONSTRAINT fk_payment_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);
ALTER TABLE payments ADD CONSTRAINT fk_payment_tenant_settlement_batch
    FOREIGN KEY (tenant_id, settlement_batch_id) REFERENCES settlement_batches (tenant_id, id);

ALTER TABLE payment_attempts DROP CONSTRAINT IF EXISTS payment_attempts_payment_id_fkey;
ALTER TABLE payment_attempts ADD CONSTRAINT uq_attempt_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE payment_attempts ADD CONSTRAINT fk_attempt_tenant_payment
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id);

ALTER TABLE ledger_accounts DROP CONSTRAINT IF EXISTS ledger_accounts_code_key;
ALTER TABLE ledger_accounts ADD CONSTRAINT uq_account_tenant_code UNIQUE (tenant_id, code);
ALTER TABLE ledger_accounts ADD CONSTRAINT uq_account_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE journal_entries DROP CONSTRAINT IF EXISTS journal_entries_entry_ref_key;
ALTER TABLE journal_entries ADD CONSTRAINT uq_journal_tenant_entry_ref UNIQUE (tenant_id, entry_ref);
ALTER TABLE journal_entries ADD CONSTRAINT uq_journal_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE journal_entry_lines DROP CONSTRAINT IF EXISTS journal_entry_lines_journal_entry_id_fkey;
ALTER TABLE journal_entry_lines DROP CONSTRAINT IF EXISTS journal_entry_lines_ledger_account_id_fkey;
ALTER TABLE journal_entry_lines ADD CONSTRAINT uq_journal_line_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE journal_entry_lines ADD CONSTRAINT fk_journal_line_tenant_entry
    FOREIGN KEY (tenant_id, journal_entry_id) REFERENCES journal_entries (tenant_id, id);
ALTER TABLE journal_entry_lines ADD CONSTRAINT fk_journal_line_tenant_account
    FOREIGN KEY (tenant_id, ledger_account_id) REFERENCES ledger_accounts (tenant_id, id);

ALTER TABLE settlement_batches DROP CONSTRAINT IF EXISTS uq_settlement_merchant_period;
ALTER TABLE settlement_batches DROP CONSTRAINT IF EXISTS settlement_batches_batch_ref_key;
ALTER TABLE settlement_batches DROP CONSTRAINT IF EXISTS settlement_batches_merchant_id_fkey;
ALTER TABLE settlement_batches ADD CONSTRAINT uq_settlement_tenant_merchant_period UNIQUE (tenant_id, merchant_id, period_start, period_end);
ALTER TABLE settlement_batches ADD CONSTRAINT uq_settlement_tenant_batch_ref UNIQUE (tenant_id, batch_ref);
ALTER TABLE settlement_batches ADD CONSTRAINT fk_settlement_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);

ALTER TABLE settlement_items DROP CONSTRAINT IF EXISTS settlement_items_settlement_batch_id_fkey;
ALTER TABLE settlement_items DROP CONSTRAINT IF EXISTS settlement_items_payment_id_fkey;
ALTER TABLE settlement_items ADD CONSTRAINT uq_settlement_item_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE settlement_items ADD CONSTRAINT fk_settlement_item_tenant_batch
    FOREIGN KEY (tenant_id, settlement_batch_id) REFERENCES settlement_batches (tenant_id, id);
ALTER TABLE settlement_items ADD CONSTRAINT fk_settlement_item_tenant_payment
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id);

ALTER TABLE statement_imports DROP CONSTRAINT IF EXISTS statement_imports_file_hash_key;
ALTER TABLE statement_imports ADD CONSTRAINT uq_import_tenant_file_hash UNIQUE (tenant_id, file_hash);
ALTER TABLE statement_imports ADD CONSTRAINT uq_import_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE statement_lines DROP CONSTRAINT IF EXISTS statement_lines_statement_import_id_fkey;
ALTER TABLE statement_lines ADD CONSTRAINT uq_statement_line_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE statement_lines ADD CONSTRAINT fk_statement_line_tenant_import
    FOREIGN KEY (tenant_id, statement_import_id) REFERENCES statement_imports (tenant_id, id);

ALTER TABLE reconciliation_matches DROP CONSTRAINT IF EXISTS reconciliation_matches_statement_line_id_fkey;
ALTER TABLE reconciliation_matches DROP CONSTRAINT IF EXISTS reconciliation_matches_payment_id_fkey;
ALTER TABLE reconciliation_matches ADD CONSTRAINT uq_match_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE reconciliation_matches ADD CONSTRAINT fk_match_tenant_line
    FOREIGN KEY (tenant_id, statement_line_id) REFERENCES statement_lines (tenant_id, id);
ALTER TABLE reconciliation_matches ADD CONSTRAINT fk_match_tenant_payment
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id);

ALTER TABLE reconciliation_exceptions DROP CONSTRAINT IF EXISTS reconciliation_exceptions_statement_line_id_fkey;
ALTER TABLE reconciliation_exceptions DROP CONSTRAINT IF EXISTS reconciliation_exceptions_payment_id_fkey;
ALTER TABLE reconciliation_exceptions ADD CONSTRAINT uq_exception_tenant_id UNIQUE (tenant_id, id);
ALTER TABLE reconciliation_exceptions ADD CONSTRAINT fk_exception_tenant_line
    FOREIGN KEY (tenant_id, statement_line_id) REFERENCES statement_lines (tenant_id, id);
ALTER TABLE reconciliation_exceptions ADD CONSTRAINT fk_exception_tenant_payment
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id);

ALTER TABLE idempotency_records DROP CONSTRAINT IF EXISTS uq_idempotency_key_scope;
ALTER TABLE idempotency_records ADD CONSTRAINT uq_idempotency_tenant_key_scope UNIQUE (tenant_id, idempotency_key, merchant_id, operation);
ALTER TABLE idempotency_records ADD CONSTRAINT uq_idempotency_tenant_id UNIQUE (tenant_id, id);

ALTER TABLE audit_logs ADD CONSTRAINT uq_audit_tenant_id UNIQUE (tenant_id, id);

-- Composite FKs for the access / credential tables (merchant must be in
-- the same tenant as the assignment / credential).
ALTER TABLE merchant_user_access ADD CONSTRAINT fk_merchant_access_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);
ALTER TABLE api_credentials ADD CONSTRAINT fk_api_credential_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);
ALTER TABLE refund_approvals ADD CONSTRAINT fk_refund_approval_tenant_payment
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id);
ALTER TABLE refund_approvals ADD CONSTRAINT fk_refund_approval_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);
ALTER TABLE financial_adjustments ADD CONSTRAINT fk_adjustment_tenant_merchant
    FOREIGN KEY (tenant_id, merchant_id) REFERENCES merchants (tenant_id, id);

-- ------------------------------------------------------------- indexes
CREATE INDEX idx_merchants_tenant ON merchants (tenant_id);
CREATE INDEX idx_payments_tenant_merchant_status ON payments (tenant_id, merchant_id, status);
CREATE INDEX idx_payments_tenant_captured ON payments (tenant_id, captured_at);
CREATE INDEX idx_attempts_tenant_payment ON payment_attempts (tenant_id, payment_id);
CREATE INDEX idx_journal_tenant_ref ON journal_entries (tenant_id, business_ref);
CREATE INDEX idx_journal_lines_tenant_entry ON journal_entry_lines (tenant_id, journal_entry_id);
CREATE INDEX idx_settlements_tenant_merchant ON settlement_batches (tenant_id, merchant_id);
CREATE INDEX idx_imports_tenant_hash ON statement_imports (tenant_id, file_hash);
CREATE INDEX idx_statement_lines_tenant_import ON statement_lines (tenant_id, statement_import_id);
CREATE INDEX idx_exceptions_tenant_status ON reconciliation_exceptions (tenant_id, status);
CREATE INDEX idx_audit_tenant_action ON audit_logs (tenant_id, action);
CREATE INDEX idx_memberships_tenant_user ON tenant_memberships (tenant_id, user_id);
CREATE INDEX idx_memberships_user ON tenant_memberships (user_id);
CREATE INDEX idx_merchant_access_membership ON merchant_user_access (membership_id);
CREATE INDEX idx_sessions_user ON user_sessions (user_id);
CREATE INDEX idx_api_credentials_tenant ON api_credentials (tenant_id);

-- ------------------------------------------- audit rows are append-only
-- No UPDATE or DELETE on audit_logs, enforced in the database (the app
-- already has no update/delete path; this makes it true even for a
-- compromised or buggy runtime credential).
CREATE OR REPLACE FUNCTION forbid_audit_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'audit_logs is append-only';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_audit_logs_immutable ON audit_logs;
CREATE TRIGGER trg_audit_logs_immutable
    BEFORE UPDATE OR DELETE ON audit_logs
    FOR EACH ROW EXECUTE FUNCTION forbid_audit_mutation();

-- ------------------------------------------------- Row-Level Security
-- LAST step on purpose (see header): statements above run unfiltered.
-- One policy per table: a row is visible / writable only when its tenant
-- matches app.tenant_id. current_setting(..., true) returns '' when the
-- setting is absent, which matches no tenant_id, so a missing context
-- returns no rows (fail closed). FORCE makes the policy apply to the
-- table owner (the single hosted DB user) as well.
DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY[
        'merchants', 'payments', 'payment_attempts', 'ledger_accounts',
        'journal_entries', 'journal_entry_lines', 'settlement_batches',
        'settlement_items', 'statement_imports', 'statement_lines',
        'reconciliation_matches', 'reconciliation_exceptions',
        'idempotency_records', 'audit_logs',
        'refund_approvals', 'financial_adjustments']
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
