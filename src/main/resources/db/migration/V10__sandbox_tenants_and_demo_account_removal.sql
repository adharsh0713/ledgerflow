-- LedgerFlow V10: per-visitor sandbox demo tenants + seeded demo
-- account removal.
--
-- 1. DEMO ACCOUNT KILL. V4 seeded four public demo logins in the
--    default tenant (operator / auditor / merchant / platform).
--    Public shared credentials are an
--    abuse and spam vector once the site is public, so the demo is
--    now a per-visitor sandbox tenant (POST /api/v1/demo/sandbox,
--    see SandboxService) and these accounts must never authenticate
--    again. This migration, keyed on the FIXED V4 user ids (never on
--    username alone, so a real user who later takes one of those
--    names is untouched):
--      - sets app_users.status = 'DISABLED' (the column AuthService
--        and AppUserDetailsService already check: a disabled user
--        gets the same generic 401 as a wrong password, and HTTP
--        Basic fails the same way);
--      - disables their tenant memberships;
--      - deletes the platform role row, so platform login is
--        impossible even if the account were re-enabled by hand;
--      - deletes their sessions, password-reset tokens and MFA
--        challenges/recovery codes, so no pre-existing session or
--        reset link can revive them.
--    Fresh installs: V4 still seeds the accounts, then V10 disables
--    them in the same Flyway run — the net effect is that no usable
--    demo login ever exists on a migrated database. The rows are
--    disabled, not deleted: audit_logs.actor_user_id and historical
--    records may reference them, and the append-only audit trail
--    must keep resolving.
--
-- 2. SANDBOX TENANT TRACKING. tenants gains is_sandbox + expires_at.
--    A sandbox tenant is created per demo visitor with a 24 h TTL,
--    seeded with sample data, and purged after expiry by
--    SandboxCleanupWorker. Existing tenants backfill to
--    is_sandbox = FALSE, expires_at = NULL (never expire). The
--    partial index serves the cleanup scan (expired sandboxes only).
--    is_sandbox is immutable after insert (trigger below): a real
--    tenant can never be flipped into a sandbox to make its journal
--    deletable, and a sandbox can never be flipped into a real
--    tenant to escape expiry.
--
-- 3. JOURNAL PURGE EXCEPTION. V8 made journal_entries /
--    journal_entry_lines immutable (UPDATE or DELETE raises). An
--    expired sandbox must still be purgeable, and the runtime role
--    is not the table owner in the intended posture, so the fixture
--    reset's "disable the trigger" approach cannot run in
--    production (ALTER TABLE needs ownership, and it would take an
--    ACCESS EXCLUSIVE lock on the journal tables). Instead the
--    trigger function is replaced with a narrow exception: DELETE
--    is allowed only when the row's tenant is a sandbox tenant
--    whose expires_at has passed. UPDATE is still always forbidden,
--    and every non-sandbox or unexpired-sandbox journal row stays
--    exactly as immutable as V8 made it. Sandbox data is synthetic
--    and ephemeral by design; this exception is what lets it be
--    deleted at all. audit_logs keeps its V4 append-only trigger
--    unchanged: sandbox audit rows survive the purge as the trace
--    that the sandbox existed (same choice as FixtureResetService).
--
-- Migration-ordering rule: V10 adds no foreign keys at all, composite
-- or otherwise, so there is no ordering hazard (verified by reading
-- the whole migration).
-- RLS note: every table written here (tenants, app_users,
-- tenant_memberships, platform_user_roles, user_sessions,
-- password_reset_tokens, mfa_challenges, mfa_recovery_codes) is a
-- global identity/tenant table with no RLS policy (V4/V9), so no
-- app.tenant_id context is needed. The journal trigger function
-- reads tenants (also no RLS) at delete time.

-- ------------------------------------------ 1. sandbox tenant columns
ALTER TABLE tenants
    ADD COLUMN is_sandbox BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE tenants
    ADD COLUMN expires_at TIMESTAMPTZ;
ALTER TABLE tenants
    ADD CONSTRAINT chk_tenant_sandbox_expiry
        CHECK (NOT is_sandbox OR expires_at IS NOT NULL);

CREATE INDEX idx_tenants_sandbox_expires
    ON tenants (expires_at) WHERE is_sandbox;

-- is_sandbox never changes after insert (see header, point 2).
CREATE OR REPLACE FUNCTION forbid_sandbox_flag_change() RETURNS trigger AS $$
BEGIN
    IF OLD.is_sandbox IS DISTINCT FROM NEW.is_sandbox THEN
        RAISE EXCEPTION 'tenants.is_sandbox is immutable after insert';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_tenants_sandbox_flag_immutable ON tenants;
CREATE TRIGGER trg_tenants_sandbox_flag_immutable
    BEFORE UPDATE ON tenants
    FOR EACH ROW EXECUTE FUNCTION forbid_sandbox_flag_change();

-- --------------------------------- 2. journal purge exception (V8)
CREATE OR REPLACE FUNCTION forbid_journal_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND EXISTS (
        SELECT 1 FROM tenants t
        WHERE t.id = OLD.tenant_id
          AND t.is_sandbox
          AND t.expires_at <= now()
    ) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'journal entries are immutable once posted; correct with a reversing entry, never by editing a posted row';
END;
$$ LANGUAGE plpgsql;

-- ------------------------------------------ 3. disable demo accounts
-- Fixed V4 seed ids: 101 operator, 102 auditor, 103 merchant,
-- 104 platform.
UPDATE app_users
SET status = 'DISABLED', updated_at = now()
WHERE id IN ('00000000-0000-0000-0000-000000000101',
             '00000000-0000-0000-0000-000000000102',
             '00000000-0000-0000-0000-000000000103',
             '00000000-0000-0000-0000-000000000104');

UPDATE tenant_memberships
SET status = 'DISABLED', updated_at = now()
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');

DELETE FROM platform_user_roles
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');

DELETE FROM user_sessions
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');

DELETE FROM password_reset_tokens
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');

DELETE FROM mfa_challenges
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');

DELETE FROM mfa_recovery_codes
WHERE user_id IN ('00000000-0000-0000-0000-000000000101',
                  '00000000-0000-0000-0000-000000000102',
                  '00000000-0000-0000-0000-000000000103',
                  '00000000-0000-0000-0000-000000000104');
