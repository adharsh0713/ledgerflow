# LedgerFlow — Security

## Authentication & authorisation
- Cookie sessions for the browser console, HTTP Basic for API clients
  with real accounts. There are no demo logins: the accounts V4 seeded
  (`operator`, `auditor`, `merchant`, `platform`) were disabled by
  V10 — status `DISABLED`, memberships disabled, platform role and
  sessions/reset/MFA tokens deleted — so none of them can
  authenticate by cookie or HTTP Basic, on a fresh install or an
  upgraded one.
- Roles enforced in the backend with `@PreAuthorize` on controllers:
  writes are OPERATOR-only; exception resolution is OPERATOR-only
  (tightened in Phase 0 — the docs-audit "Contradicted" item, auditor
  can resolve, was verified resolved in Phase 5 code review:
  `ReconciliationController` resolve is `hasRole('OPERATOR')`);
  reads are any authenticated role. Permissions are never enforced only
  by hiding UI elements: the console does hide tabs and forms by role
  (operator sees 7 tabs, auditor 6 read-only, merchant 4 plus a merchant
  picker), but that hiding is presentation only — the backend
  `@PreAuthorize` rules above are the enforcement point.
- `MERCHANT_VIEWER` is read-only in v1. Per-merchant data scoping for
  that role (a viewer seeing only their own merchant) is a documented
  limitation, not implemented — see LIMITATIONS.md.

## Demo sandbox (V10)
- **Per-visitor tenant, no shared credential.** `POST
  /api/v1/demo/sandbox` (public, POST-only, CSRF-exempt like login)
  creates a sandbox tenant, seeds sample data through the service
  layer, and issues a normal session cookie. The sandbox operator
  has a random username/password that are never returned or logged
  and holds `OPERATIONS_MANAGER` in that tenant only: no platform
  role, no other membership, so existing tenant isolation (scoped
  queries + RLS) is the boundary.
- **Abuse bounds.** Creation is rate-limited to 5 per hour per
  client IP (429 `RATE_LIMITED`); a sandbox expires after 24 hours
  — its session stops authenticating immediately at expiry and an
  hourly worker purges the tenant and its rows. Inside a sandbox,
  creation paths cap rows at 200 payments / 20 merchants / 10
  statement imports (seeded rows included, 409 beyond), statement
  files at 1,000 rows, and invitations are blocked by a 1-user
  entitlement.
- **Purge vs immutability.** Journal rows stay immutable (V8) with
  one narrow V10 exception: DELETE is allowed only for rows of an
  expired sandbox tenant, and `tenants.is_sandbox` is immutable
  after insert so a real tenant can never be flipped into the
  exception. Audit rows are never deleted; a purged sandbox's audit
  trace survives it.

## Multi-factor authentication — TOTP
- **Scope:** opt-in per user for all roles; **required for
  `PLATFORM_ADMIN`**. A platform admin with no MFA enrolled gets no
  session at login — the login returns an enrolment challenge instead,
  and the session is issued only after enrolment completes.
- **Enrolment:** an authenticated user calls `POST /auth/mfa/enroll`
  and gets an `otpauth://` URI + the secret, shown once, for manual
  entry into any RFC 6238 authenticator app (no QR library in v1; the
  console shows both for copy-paste). Enrolment completes only after
  `POST /auth/mfa/verify` with a correct current code. A platform
  admin without MFA enrols with the ENROLMENT challenge token instead
  of a session. Re-enrolling while MFA is on is a 409 — disable first.
- **Login flow:** after the password check, an MFA-enabled user gets
  NO session — the login returns `{mfaRequired: true, challengeToken}`
  (200, no cookie). `POST /auth/mfa/challenge {challengeToken, code}`
  verifies the code and then issues the normal session cookie. TOTP is
  RFC 6238: HMAC-SHA1, 30-second step, 6 digits, ±1-step window, JDK
  only (no new dependency). A wrong or expired challenge token fails
  closed with the same generic 401 wording as a bad password
  ("Invalid email or password") — no account-existence leak.
- **Recovery codes:** 10 are issued when enrolment completes, shown
  once, stored only as BCrypt hashes with a used flag. `POST
  /auth/mfa/recover {challengeToken, recoveryCode}` consumes one code,
  issues the session, and clears the TOTP enrolment — the user must
  re-enrol afterwards (a platform admin is forced to at next login).
  A used code is never accepted twice.
- **Disabling:** `POST /auth/mfa/disable` needs the password plus a
  current code, revokes the user's other sessions, and is forbidden
  for `PLATFORM_ADMIN` (403). Break-glass: `POST
  /platform/users/{userId}/mfa/reset` (PLATFORM_ADMIN only) clears a
  user's MFA, recovery codes and outstanding challenges and revokes
  all their sessions — for a lost authenticator with no recovery codes
  left. Audited as `MFA_ADMIN_RESET`.
- **Rate limiting:** failed TOTP / recovery / disable attempts count
  toward the existing login rate limiter (key `mfa:<userId>|<ip>`, 5
  failures in 15 minutes) and the DB account lock, exactly like failed
  passwords. The failure is recorded by `FailedAttemptRecorder` in its
  own transaction (REQUIRES_NEW), so the DB count, the lock and the
  audit row commit even though the failing request then throws; the
  in-transaction recording used to roll back, leaving zero failure
  audit rows and a rate limit the 6th attempt walked straight past.
  The MFA paths also consult the DB lock directly (`user.isLocked()`),
  so the lock holds even when the in-memory limiter key differs
  (e.g. the caller's IP varies behind an egress proxy).
- **Secret storage:** TOTP secrets are NEVER stored in plaintext —
  AES-256-GCM ciphertexts (fresh 12-byte IV per enrolment) in
  `app_users.totp_secret_encrypted`. The key comes from the
  `LEDGERFLOW_TOTP_ENCRYPTION_KEY` environment variable (Base64, 32
  bytes). When it is unset the app generates an **ephemeral key at
  startup and logs a loud warning: MFA enrolments made under it do NOT
  survive a restart or redeploy** — the stored ciphertexts become
  undecryptable and every user must re-enrol, so configure the key
  before enrolling users on any deployment (see
  `docs/OPERATIONS.md`). A malformed key fails fast at startup. No key
  is hard-coded anywhere. Rotating the key invalidates all enrolments;
  there is no re-keying procedure yet.
- **Scope limit (residual risk, T17):** MFA gates the cookie-session
  login only. HTTP Basic and API-credential auth are unchanged in v1
  — they have no TOTP channel — so a PLATFORM_ADMIN's Basic
  credentials still authenticate without a second factor. Closing
  that needs a per-credential MFA decision, not a silent break of API
  clients.
- **Audit:** `MFA_ENROLLED`, `MFA_DISABLED`, `MFA_RECOVERED`,
  `MFA_ADMIN_RESET`, `MFA_ENROLL_STARTED`, `MFA_CHALLENGE_ISSUED`
  (success rows carry the user id); failed MFA attempts
  (`MFA_CHALLENGE_FAILED`, `MFA_VERIFY_FAILED`, `MFA_RECOVER_FAILED`)
  carry no user id, like `LOGIN_FAILED`. No secret, code, recovery
  code or challenge token is ever logged.
- **Console:** the login page handles the challenge step (6-digit
  code, recovery-code link) and the forced-enrolment step (otpauth
  URI/secret + verify field + recovery codes shown once). The console
  has a Security tab for every signed-in user (enrol/verify/disable,
  status, unused recovery-code count). Sandbox operators have MFA
  off (their password is random and unknown, so the session cookie
  is the only credential).

## Email provider
- **Providers:** `MailProvider` with two implementations.
  `LoggingMailProvider` (default, `ledgerflow.mail.provider=log`)
  records one `MAIL_SEND` line per email — recipient, subject,
  template name only — and sends nothing. `SmtpMailProvider`
  (`provider=smtp`) sends plain-text mail through a
  `JavaMailSenderImpl` built from `ledgerflow.mail.smtp.*` (Spring
  `spring-boot-starter-mail`; Eclipse Angus Mail is the transport).
  All SMTP settings come from environment variables (host, port,
  username, password, from address, TLS on/off) — never hard-coded,
  never committed.
- **Fail fast, never silent fallback:** if `provider=smtp` is selected
  but host, username, password or from address is missing (or the port
  is out of range), the app fails at startup with an
  `IllegalStateException` naming the missing setting. A silently
  logging reset flow would look healthy while no user ever receives a
  link. An unknown provider value also fails fast. The base URL must
  be an absolute `http(s)` URL for either provider.
- **Token rule (the one that matters):** a reset/invitation link
  carries a bearer token, so the email body is NEVER logged — not by
  the log provider, not in `MAIL_SEND_FAILED` lines, not at DEBUG.
  Only metadata (recipient, subject, template) is ever logged, and
  only the SHA-256 hash of a token is ever stored. Enforced by
  `LoggingMailProviderTest` (sends a message whose body contains a
  token and asserts the token never appears in captured log output)
  and `MailServiceTest` (the same assertion for the failure line).
- **No enumeration:** `POST /auth/forgot-password` always returns
  200. For an unknown email nothing is stored and nothing is sent;
  for a known email the token is stored (hash-only) and the email is
  sent. A mail failure changes nothing: the endpoint still returns
  200, and the token is still issued (the user can be helped through
  the admin flow). The audit row is unchanged
  (`PASSWORD_RESET_REQUESTED`, no token value).
- **Best-effort sends:** a provider failure is logged as
  `MAIL_SEND_FAILED` (template + recipient + exception class only)
  and the request proceeds. Rationale: the durable record of an
  invitation is the invitation row, and of a reset is the stored
  token hash — email is the notification channel, not the
  transaction. The invitation response carries the accept link, so a
  failed send is recoverable by hand or by resend (resend rotates
  the token; the old link stops working).
- **Links:** reset links go to `{base-url}/login.html?token=<token>`
  and invitation links to `{base-url}/login.html?invite=<token>` —
  the pages the console actually reads. The old
  `/accept-invitation/<token>` accept URL was never a route the
  console served; it is now the same working console URL. Links are
  built from `ledgerflow.mail.base-url`; a local run sets it to e.g.
  `http://localhost:8080`. Tokens are URL-encoded when the link is
  built. Reset links expire in 1 hour, invitation links in 7 days;
  both are single-use and hash-only in storage.
- **SMTP hostname verification:** the sender is built by hand (Boot's
  mail auto-configuration is excluded, so no second sender exists)
  and sets `mail.smtp.ssl.checkserveridentity=true` whenever TLS is
  on, so a STARTTLS peer presenting a valid certificate for a
  different host is rejected (GHSA-9wxp-w4px-32vh).
- **Residual:** email delivery is not retried and not queued (no
  outbox integration in v1 — a failed send is one log line, not a
  retryable event). SMTP without TLS (`tls=false`) is for a local/dev
  server only, never for production. There is no rate limit on
  forgot-password requests beyond the login limiter's scope — a
  flood of reset requests for a known address generates one log line
  (or email) each; the 1-hour single-use tokens bound the damage,
  but a per-email reset rate limit is future work.

## Input & data protection
- DTOs with Bean Validation; entities are never bound from requests, so
  clients cannot mass-assign financial fields (status, balances,
  settlementBatch...).
- Money is `long` paise; amounts are validated positive and bounded by
  the captured/refundable amounts, in code and in DB check constraints.
- Uploaded statement files: only the base file name is stored (path
  traversal guard), content is parsed as CSV with strict schema
  validation, and the file is identified by SHA-256, never executed.
- No real card numbers, CVVs or payment credentials are accepted,
  stored or logged anywhere. The system is **not PCI DSS certified**
  and must never be presented as a real payment integration.

## Audit
- Every important operation writes an `AuditLog` row (actor, action,
  entity, details, timestamp). Audit rows are append-only: no update or
  delete path exists in the code, and the V4 trigger rejects
  UPDATE/DELETE on `audit_logs` at the database level.
- Privileged operations (refunds, settlements, exception resolutions)
  are all audited.
- Auditors have a read path: `GET /tenants/{tenantId}/audit-events`
  (permission `AUDIT_READ`, paginated) and a CSV export
  `GET /tenants/{tenantId}/audit-events.csv` (permission
  `AUDIT_EXPORT`, newest 1,000 rows, every cell formula-sanitised).
  Both are tenant- and role-scoped; neither allows mutation. The
  console Audit Log tab has a "Download CSV" button, shown only to
  roles with `audit.export`.
- Failed logins are audited as `LOGIN_FAILED` rows from both login
  paths (cookie login and HTTP Basic). The row never carries the user
  id and never logs the attempted password, so the audit trail cannot
  be used to confirm whether an account exists; the attempted
  identifier and client IP are recorded identically whether or not
  the account exists, which is what makes brute-force detection
  possible. Repeated failures for the same user|IP also feed the
  login rate limiter, so Basic-auth failures count towards lockout.

## Secrets
- DB credentials come from environment variables (`DB_URL`, `DB_USER`,
  `DB_PASSWORD`) with local dev defaults. Never commit real credentials.
- Secret scanning (Phase 5): gitleaks 8.24.2 over the worktree and
  full history found 3 findings, all the same committed demo
  credential `operator:operator` (demo scripts + fixture README) —
  no API keys, tokens or private keys. That credential stopped
  being a live credential in V10, which disabled the seeded demo
  accounts; the scripts now use the demo sandbox or an
  operator-supplied `LF_AUTH`. The historical findings remain in
  git history, hence the `.gitleaksignore` fingerprints.
  Prevention: `.githooks/pre-commit` runs gitleaks when installed
  (grep fallback otherwise); enable with
  `git config core.hooksPath .githooks`.
- **Log redaction (Phase 5).** `LogRedactor` masks password/passwd/
  pwd/secret/token/api_key/auth/cookie/session/csrf in `key=value`,
  `key: value` and JSON forms, Bearer/Basic values, `sk_live_` /
  `sk_test_` secrets and BCrypt hashes, and strips CR/LF/tab (log
  injection). The global handler logs server-side errors through it,
  and the import log line redacts the file name. A redaction test
  proves `hunter2` and `sk_live_abc123` never appear in log output.

## Ledger immutability (Phase 5)
- Posted journal entries are immutable at the database level, not
  just by convention: migration V8 adds triggers that reject
  UPDATE/DELETE on `journal_entries` and `journal_entry_lines`
  (mirroring the V4 audit-log trigger). Corrections are reversing
  entries, never edits — see `docs/ACCOUNTING_POLICY.md`.
- The live precondition is only the amount bound (below); the
  trigger imposes no constraint on existing rows, so no live-data
  check is needed for immutability itself.

## Amount bound (Phase 5)
- Maximum single payment: **10,000,000,000 paise (Rs 10 crore)**.
  Enforced in `Money.checkAmount()` (called by `Money.feeFor`),
  in DTO `@Max` on create/authorize/capture/refund, and by the V8
  `chk_payment_amount_max` CHECK constraint. Rationale in
  `docs/ACCOUNTING_POLICY.md`. The V8 migration aborts loudly if a
  live payment already exceeds the bound — confirm before deploy.

## Uploads (Phase 5)
- Statement uploads (`POST /reconciliation/imports`) require a
  `.csv` extension (case-insensitive) and a content type of
  `text/csv`, `application/csv`, `text/plain`,
  `application/vnd.ms-excel` or `application/octet-stream`
  (missing content type is accepted, e.g. curl); anything else is
  **415 `UNSUPPORTED_MEDIA_TYPE`**. The 20 MB multipart cap is
  enforced as **413 `UPLOAD_TOO_LARGE`** instead of falling into the
  catch-all 500. The filename traversal guard (Phase 3) is unchanged.

## CSV formula injection (Phase 5)
- Rule (OWASP): any exported CSV cell whose first non-space/tab
  character is `=`, `+`, `-`, `@`, `|` or `%`, or that starts with a
  tab or CR, is prefixed with a single quote; cells containing a
  comma, quote or newline are RFC 4180-quoted. Implemented in
  `CsvSanitizer`, applied to every cell of the audit CSV export.
  Imported statement values are stored verbatim (needed for
  matching) and are inert as strings — Phase 4 edge-case CSVs prove
  formula refs match 0 rows. Any future export path must route
  through `CsvSanitizer`.

## Error messages (Phase 5)
- Error body is `{code, message, correlationId}`; never a stack
  trace, SQL text, internal path, or `ex.getMessage()`. Unmatched
  `/api/v1/**` paths return **404** (fixed in Phase 5 — they
  previously fell into the catch-all 500); wrong method 405;
  invalid transition 409; oversize upload 413; wrong media type
  415. Server-side errors are logged with the same correlationId
  as the response so an operator can find them without the client
  ever seeing the detail.

## Supply chain (Phase 5)
- Dependency scan + SBOM + cadence: `docs/SUPPLY_CHAIN.md`.
  Scan command: `bash scripts/scan-dependencies.sh`.
  SBOM: `sbom/ledgerflow-1.0.0.cdx.json` (CycloneDX 1.5, 126
  components). Remaining open findings are triaged in
  `docs/SECURITY_SCAN_EXCEPTIONS.md` — never silently suppressed.
- Threat model: `docs/THREAT_MODEL.md` (STRIDE).

## Known open items (Phase 5)
- CORS is still wildcard (`SecurityConfig`, `List.of("*")`,
  `allowCredentials=false`). Tighten to the artifact site's exact
  origin before any real use — see EX-3 in
  `docs/SECURITY_SCAN_EXCEPTIONS.md`.
- Demo credentials were removed in V10 (seeded demo accounts
  disabled, per-visitor sandbox instead). Until that migration is
  deployed, the live deployment still has the old demo logins.
