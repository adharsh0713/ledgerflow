# Threat model (Phase 5, STRIDE)

LedgerFlow is a simulated merchant settlement and reconciliation
engine: an operator creates merchants, payments move through
AUTHORIZED → CAPTURED → SETTLED, statements are imported and
reconciled, and auditors read the audit log. There is no real money
and no real customer data — the damage model is therefore wrong
settlement figures, a corrupted ledger, a leaked demo credential,
and a demo that lies about its own state. The model is written for
that blast radius, not for a production payment processor.

## Data flow and trust boundaries

```
Browser / API client (untrusted)
  │  HTTPS (Antideploy) / HTTP localhost
  ▼
Embedded Tomcat ── Spring Security (Basic + cookie session, CSRF check)
  │  boundary: authentication + authorization (roles, permissions, tenant)
  │  MFA challenge after the password check for enrolled users and for
  │  PLATFORM_ADMIN without MFA — no session is issued until the
  │  second factor verifies
  ▼
Controllers (validation, rate limits, idempotency keys)
  │  boundary: input validation + tenant scoping
  ▼
Services (Money, LedgerService, ReconciliationService, ReportingService)
  │  boundary: business rules (double-entry, state machine, amount bound)
  ▼
JPA / Flyway migrations ── PostgreSQL
  │  boundary: RLS per tenant, immutability triggers (audit log V4,
  │  journal V8), CHECK constraints, append-only audit
  ▼
Audit log (append-only) ── read by auditors via AUDIT_READ / AUDIT_EXPORT
```

Trust boundaries: (1) client ↔ server — everything from the client
is untrusted, including the tenant header; (2) controller ↔ service
— validation is re-checked at the service layer for anything
security-relevant (amount bound is enforced in `Money`, not just in
DTO annotations); (3) app ↔ database — RLS and triggers are the
last line of defence if application code is bypassed; (4) tenant ↔
tenant — enforced by RLS + the tenant filter, never by client
supplied ids alone.

## STRIDE threats

| # | Threat | Category | Mitigation | Residual |
|---|---|---|---|---|
| T1 | Attacker guesses a demo credential / brute-forces login | Spoofing | BCrypt hashes; per-user+IP rate limiter (5 attempts / 15 min); failed logins audited without leaking account existence; generic 401s; TOTP MFA opt-in for all roles and required for PLATFORM_ADMIN | Demo credentials are weak by design (EX-2); rotate them |
| T2 | Attacker reads another tenant's payments/ledger | Information disclosure | RLS on all tenant tables; `TenantAwareDataSource` sets `app.tenant_id` per request; controllers scope by tenant | A superuser connection bypasses RLS — never connect as superuser; the app user is NOSUPERUSER |
| T3 | Attacker tampers with a posted journal entry to change settlement figures | Tampering | V8 trigger rejects UPDATE/DELETE on `journal_entries` and `journal_entry_lines`; audit log append-only (V4) | A DB superuser could drop the trigger; no mitigation in-app — deployment access control is the control |
| T4 | Attacker posts a huge amount and overflows the fee arithmetic | Tampering | `Money.MAX_AMOUNT_PAISE` = 10,000,000,000 paise (Rs 10 crore) enforced in `Money.checkAmount`, DTO `@Max`, and the V8 CHECK constraint; fee arithmetic is safe past 10^18 | Bound is a policy choice, documented in `docs/ACCOUNTING_POLICY.md`; a future real deployment must re-derive it |
| T5 | Attacker imports a statement file to execute code / overwrite files | Tampering / Elevation | Upload gate: `.csv` extension, content-type allow-list, 20 MB cap, 415/413 rejections; filename traversal guard (Phase 3); parser reads the file as text only, never executes it | Parser edge cases are covered by the Phase 4 edge-case fixtures; a malicious CSV can still carry formula refs — stored verbatim (needed for matching), neutralised at export |
| T6 | Attacker opens an exported CSV in Excel and a formula cell runs | Tampering | `CsvSanitizer` prefixes `'` to cells starting (after leading spaces/tabs) with `= + - @ \| %` or with tab/CR, and RFC 4180-quotes cells containing comma/quote/newline | Imported statement values are stored verbatim by design; any future export path must route through `CsvSanitizer` |
| T7 | Attacker replays a request to double-charge / double-settle | Repudiation / Tampering | Idempotency keys (Phase 3); `IdempotencyService` logs redacted keys; reconciliation re-import replays without duplicates (verified live in Phase 4) | Idempotency window is bounded; replay after expiry is a business decision, not a security hole |
| T8 | Attacker reads credentials / tokens from logs | Information disclosure | `LogRedactor` masks password/passwd/pwd/secret/token/api_key/auth/cookie/session/csrf in key=value, key: value and JSON forms, Bearer/Basic values, `sk_live_/sk_test_` secrets and BCrypt hashes; strips CR/LF (log injection); redaction test asserts `hunter2` / `sk_live_abc123` never appear in log output | Redaction is pattern-based — a new secret format needs a new pattern; review the pattern list on every new log call |
| T9 | Attacker enumerates users from error messages / login responses | Information disclosure | Generic 401s; failed-login audit rows carry no user id; error body is `{code, message, correlationId}` with no stack traces, SQL, or internal paths (`GlobalExceptionHandler`); 404 for unknown paths (Phase 5 fix), 405 for wrong method, 409 for invalid transitions | Correlation ids are random UUIDs, not sequential; the 500 body never includes `ex.getMessage()` |
| T10 | Attacker uses a dependency vulnerability | Elevation / Tampering / DoS | Spring Boot 4.2.1 (supported line) since 2026-12-23; OSV scan + SBOM + monthly cadence (`docs/SUPPLY_CHAIN.md`); re-scan 2026-12-23: 0 OSV records over 146 components | Scan is point-in-time; new advisories land between scans, so the monthly cadence and per-dependency-change re-scan are the control |
| T11 | Attacker steals a session cookie / CSRFs a state-changing call | Spoofing | `CsrfCheckFilter` for cookie sessions (Phase 1); `SameSite` session cookie; Basic-auth clients are unaffected by CSRF by design | CORS is still wildcard (`List.of("*")`, EX-3) — tighten before real use |
| T12 | Attacker denies service with huge uploads / huge JSON | DoS | 20 MB multipart cap (413 `UPLOAD_TOO_LARGE`); 1 MB JSON body cap on `/api/v1/**` (413 `REQUEST_BODY_TOO_LARGE`, `JsonRequestBodySizeFilter`: declared length rejected unread, chunked bodies bounded by a cap+1 read); CSV import capped by file size; rate limiter on login + imports; pagination capped (`Pagination.of` clamps size) | JSON cap is per-request, not per-actor; a distributed flood still relies on the rate limiter |
| T13 | Insider (operator) resolves an exception they should not | Elevation of privilege | Resolve is OPERATOR-only (Phase 0); auditors get read + export only; the audit docs contradiction was verified resolved in Phase 5 | Role/permission matrix is code, not config — a permission change is a code change, reviewed in git |
| T14 | Attacker replays an old statement / modifies a settled reconciliation | Repudiation | Reconciliation runs are immutable records with deterministic fingerprints (Phase 3); re-import is idempotent, not overwriting | The audit log is the evidence trail; it is append-only, not tamper-proof against a DB superuser |

| T15 | Attacker who stole a password guesses the 6-digit TOTP code | Spoofing | ±1-step window only (90 s of skew); failed TOTP/recovery attempts count toward the login rate limiter (5 per `mfa:<user>|<ip>` in 15 min) and the DB account lock, exactly like failed passwords; challenge tokens are single-use, 10-minute, hash-only; a wrong/expired token fails with the same generic 401 as a bad password | A 6-digit code is a small space by design (RFC 6238) — the rate limiter is the control, not the code length; a successful password + TOTP guess still needs the password first |
| T16 | Attacker reads TOTP secrets from the database | Information disclosure | Secrets stored only as AES-256-GCM ciphertexts (fresh IV per enrolment); the key comes from `LEDGERFLOW_TOTP_ENCRYPTION_KEY`, never hard-coded, never logged, never stored in the DB; a malformed key fails fast at startup | Without the env var the app uses an ephemeral key: a restart/redeploy makes stored secrets undecryptable and every enrolment must be redone (documented in `docs/SECURITY.md` / `docs/OPERATIONS.md`); there is no key-rotation procedure yet — rotating the key invalidates all enrolments |
| T17 | Attacker bypasses MFA with HTTP Basic or an API credential | Spoofing / Elevation of privilege | MFA gates the cookie-session login only, by design in v1: Basic/API-credential auth has no TOTP channel, so it is unchanged | A PLATFORM_ADMIN's Basic credentials still authenticate without a second factor — the MFA requirement is bypassable over Basic in v1. API clients use Basic as operator, so closing this needs a per-credential MFA decision, not a silent break |
| T18 | Attacker reuses a recovery code or a challenge token | Spoofing / Repudiation | Recovery codes are single-use (BCrypt hash + used flag; a used code is never accepted twice) and a recovery login clears the whole TOTP enrolment, forcing re-enrolment; challenge tokens are single-use with a 10-minute expiry; MFA enrol/disable/verify/recovery are audited (`MFA_ENROLLED`, `MFA_DISABLED`, `MFA_RECOVERED`, `MFA_ADMIN_RESET`); failed MFA attempts are audited without a user id, like `LOGIN_FAILED` | Recovery codes are bearer secrets until used and never expire on their own — the user must store them safely; a lost authenticator with no codes left needs the platform-admin break-glass reset, which revokes all the user's sessions |

| T19 | Attacker reads a password-reset or invitation token from a log file | Information disclosure | The email body (which carries the link with the token) is NEVER logged: the log provider records only recipient/subject/template, and `MAIL_SEND_FAILED` lines carry only template/recipient/exception class; only the SHA-256 hash of a token is stored; `LoggingMailProviderTest` and `MailServiceTest` assert the token never appears in captured log output | `LogRedactor` (T8) is a second layer, not the control — the providers are written to never pass the body to a logger at all |
| T20 | Attacker enumerates accounts through forgot-password | Information disclosure | `POST /auth/forgot-password` always returns 200; unknown emails store nothing and send nothing; a mail failure still returns 200 with the token issued; the audit row (`PASSWORD_RESET_REQUESTED`) carries no token value | The timing difference (a send takes longer than a no-op) is a residual — no artificial delay is added |
| T21 | Operator misconfigures SMTP and reset emails silently never arrive | Tampering / Denial of service | `provider=smtp` with a missing host/username/password/from (or an out-of-range port) fails fast at startup naming the missing setting — never a silent fallback to logging; the active provider is logged once at startup (`MAIL_PROVIDER provider=…`); SMTP credentials come only from environment variables, never hard-coded or committed | Delivery itself is best-effort and not retried or queued — a transient SMTP failure is one `MAIL_SEND_FAILED` line, and the user must retry or be helped through the admin flow |

## Security stories (the ones that drove Phase 5)

1. As an auditor, I can read the audit log for my tenant, paginated,
   and export it as a CSV that is safe to open in Excel — without
   ever being able to change it.
2. As an operator, I can see that someone tried to log in 40 times
   and failed, without the system telling me (or the attacker)
   whether the account exists.
3. As a maintainer, I can prove the ledger has not been rewritten:
   the database itself rejects UPDATE/DELETE on posted journal
   entries, and the scan that proves it is in the repo.
4. As a maintainer, I can re-run the dependency scan in one command
   and get the same answer the SBOM in the repo claims.
5. As a platform admin, I cannot sign in with only my password: the
   login returns an enrolment challenge until I have set up an
   authenticator app, and after that it returns a challenge that only
   a current code (or a single-use recovery code) completes — while an
   attacker guessing codes is rate-limited exactly like an attacker
   guessing passwords, and a stolen database row yields an encrypted
   secret, not a usable one.

## Out of scope (explicitly not modelled)

- LLM / prompt-injection surface: none exists (`prompt-injection-
  defense` skill not applicable, recorded in the progress log).
- Physical security of the host, and the Antideploy platform itself.
- Availability beyond the single-instance demo (no HA, no WAF).
- Real-money settlement, PCI scope, and PII handling — the system
  processes simulated payments with no cardholder data.
