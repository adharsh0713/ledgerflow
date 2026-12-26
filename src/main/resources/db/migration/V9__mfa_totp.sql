-- LedgerFlow V9: TOTP multi-factor authentication.
--
-- 1. app_users gains MFA state. The TOTP secret is stored ONLY as an
--    AES-GCM ciphertext (totp_secret_encrypted); the plaintext secret is
--    shown to the user once at enrolment and never stored, logged or
--    returned again. mfa_enabled is false until the user proves they
--    hold the authenticator by verifying a current code, so a half
--    finished enrolment never locks anyone out of password login.
--    Backfill: the column default (FALSE) applies to every existing row,
--    so all current users — demo users included — keep exactly the login
--    flow they have today (MFA opt-in, off by default). No row is
--    deleted or rewritten.
--
-- 2. mfa_challenges: single-use, short-lived (10 minutes) challenge
--    tokens issued after a successful password check when MFA is enabled
--    (purpose LOGIN) or when a PLATFORM_ADMIN has no MFA enrolled yet
--    (purpose ENROLMENT). Only the SHA-256 hash is stored; the raw token
--    is returned once to the caller. A used or expired challenge is
--    rejected with the same generic 401 as a bad password.
--
-- 3. mfa_recovery_codes: single-use recovery codes, stored ONLY as
--    BCrypt hashes with a used flag. A used code is never accepted
--    twice. Using one consumes it, issues the session, and clears the
--    user's TOTP enrolment, so the user must re-enrol afterwards.
--
-- Migration-ordering rule: the two new tables each have one FK, both
-- referencing app_users (created by V4). No composite FKs, so there is
-- no ordering hazard. mfa_challenges / mfa_recovery_codes are global
-- identity tables like app_users and password_reset_tokens (no
-- tenant_id, no RLS): MFA state belongs to the login identity, not to
-- any one tenant.
-- Key management: the AES key comes from LEDGERFLOW_TOTP_ENCRYPTION_KEY
-- (base64, 32 bytes). When it is unset the app generates an ephemeral
-- key at startup and logs a loud warning: enrolments made under it do
-- NOT survive a restart/redeploy. See docs/SECURITY.md and
-- docs/OPERATIONS.md. No key is stored in this migration.

ALTER TABLE app_users
    ADD COLUMN mfa_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE app_users
    ADD COLUMN totp_secret_encrypted TEXT;
ALTER TABLE app_users
    ADD COLUMN totp_enrolled_at TIMESTAMPTZ;

CREATE TABLE mfa_challenges (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES app_users(id),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    purpose VARCHAR(32) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ,
    CONSTRAINT chk_mfa_challenge_purpose CHECK (purpose IN ('LOGIN', 'ENROLMENT'))
);
CREATE INDEX idx_mfa_challenges_user ON mfa_challenges(user_id);

CREATE TABLE mfa_recovery_codes (
    id UUID PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES app_users(id),
    code_hash VARCHAR(128) NOT NULL,
    used BOOLEAN NOT NULL DEFAULT FALSE,
    used_at TIMESTAMPTZ
);
CREATE INDEX idx_mfa_recovery_codes_user ON mfa_recovery_codes(user_id);
