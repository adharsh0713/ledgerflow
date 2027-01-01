# LedgerFlow — Operations

## Run it
```bash
docker compose up -d     # PostgreSQL 16 on localhost:5432
mvn spring-boot:run      # API on http://localhost:8080
bash demo/demo.sh        # end-to-end demo
```

## Configuration (environment variables)
| Variable | Default | Meaning |
| --- | --- | --- |
| `DB_URL` | `jdbc:postgresql://localhost:5432/ledgerflow` | JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `ledgerflow` / `ledgerflow` | DB credentials |
| `LEDGERFLOW_TOTP_ENCRYPTION_KEY` | *(unset)* | Base64, 32 bytes: the AES-256 key that encrypts TOTP secrets at rest. **Unset → an ephemeral key is generated at startup and a warning is logged: MFA enrolments do NOT survive a restart or redeploy.** Configure the key before enrolling users on any deployment. A malformed key fails fast at startup. Rotating the key invalidates all enrolments (no re-keying procedure yet). Never commit a key value. |
| `LEDGERFLOW_FLYWAY_REPAIR` | `true` (temporarily) | One-time checksum realignment. Leave `true` for the single deploy when Flyway validation fails only because an applied migration received a comment-only edit (V4/V9/V10 in the public rollout): startup runs `flyway.repair()` before migrate, updating recorded checksums without re-running SQL or changing the schema. A follow-up change restores the default to `false` after that deploy; leaving it on would hide future accidental edits to applied migrations. |
| `LEDGERFLOW_MAIL_PROVIDER` | `log` | Email provider: `log` (default — sends are recorded as `MAIL_SEND` lines, nothing is delivered) or `smtp` (real SMTP). Switching to `smtp` without the settings below fails fast at startup naming the missing setting — it never silently falls back to `log`. |
| `LEDGERFLOW_MAIL_BASE_URL` | `https://ledgerflow.antideploy.app` | Base URL of the console; builds the links in reset/invitation emails and the invitation response. Must be an absolute `http(s)` URL. A local run sets e.g. `http://localhost:8080`. |
| `LEDGERFLOW_MAIL_SMTP_HOST` / `LEDGERFLOW_MAIL_SMTP_PORT` | *(unset)* / `587` | SMTP server host and port. Required when `LEDGERFLOW_MAIL_PROVIDER=smtp`. |
| `LEDGERFLOW_MAIL_SMTP_USERNAME` / `LEDGERFLOW_MAIL_SMTP_PASSWORD` | *(unset)* | SMTP auth credentials. Required when `provider=smtp`. Never commit a credential value. |
| `LEDGERFLOW_MAIL_SMTP_FROM` | *(unset)* | From address on sent mail. Required when `provider=smtp`. |
| `LEDGERFLOW_MAIL_SMTP_TLS` | `true` | STARTTLS on/off. Set `false` only for a local/dev SMTP server without TLS — never for production. |
| `ledgerflow.outbox.enabled` | `true` | worker on/off (`false` removes the bean; test profile sets `false`) |
| `ledgerflow.outbox.poll-interval-ms` | `30000` | fixed delay between worker polls |
| `ledgerflow.outbox.batch-size` | `20` | max events claimed per poll, across all tenants |
| `ledgerflow.reconciliation.date-tolerance-days` | 2 | matching date tolerance |
| Hikari `maximum-pool-size` / `minimum-idle` / `connection-timeout` | 10 / 2 / 5000 ms | see Degraded mode below; do not set the pool to 1 (breaks startup) |
| Hibernate JDBC batching | `batch_size: 50`, `order_inserts`, `order_updates`, `batch_versioned_data` | batched import inserts (Phase 3) |
| Multipart `max-file-size` / `max-request-size` | 20 MB / 20 MB | a 100k-row statement CSV is ~12 MB (Phase 3) |
| `ledgerflow.http.max-json-body-size` | 1 MB | JSON bodies on `/api/v1/**` over the cap → 413 `REQUEST_BODY_TOO_LARGE`; multipart uploads keep their separate 20 MB cap |

## Health & verification
- Flyway migrates on startup; a failed migration stops the app (fail fast).
- Ledger integrity check: `LedgerService.findUnbalancedEntryRefs()` —
  should always be empty. Expose it as an admin endpoint before
  production use.
- Logs: `com.ledgerflow` at INFO; SQL at WARN.

- Console Settlements tab: "Preview a settlement" shows what a
  settlement would include (cutoff, totals, per-item rows) without
  creating anything — available to every role with
  `settlements.read`. Opening a settlement also lists its payout
  attempts; triggering an attempt needs `settlements.process` and
  abandoning one needs `settlements.cancel`. The "Simulate failure"
  checkbox is a test switch: the simulated processor fails that
  attempt. Payouts are simulated; no real money moves.
- MFA: `POST /auth/mfa/enroll` without auth → 401;
  with operator auth → 200 with an `otpauth://` URI + secret (do NOT
  verify/enable for any shared demo user — their logins must keep
  working without MFA). Operator login still returns a normal session
  (MFA off by default). The ephemeral-key warning appears in the app
  log at startup whenever `LEDGERFLOW_TOTP_ENCRYPTION_KEY` is unset.
- Email: the startup log carries `MAIL_PROVIDER provider=log|smtp
  ...` — with no mail environment variables set, the log provider
  records forgot-password/invitation sends as `MAIL_SEND` lines and
  nothing is delivered. A `MAIL_SEND_FAILED` line at ERROR means a
  send failed; the request still succeeded (forgot-password always
  200, invitation still created with the accept link in the
  response). See the runbook below for switching to SMTP.

## MFA runbook
- **How to tell it is working:** a user with MFA on gets
  `{mfaRequired: true, challengeToken}` (200, no cookie) from
  `/auth/login` instead of a session, and a correct code at
  `/auth/mfa/challenge` issues the session. A platform admin with no
  MFA gets `{enrolmentRequired: true}` and no session until enrolment
  completes. Failed MFA attempts are audited (`MFA_CHALLENGE_FAILED`,
  `MFA_VERIFY_FAILED`, `MFA_RECOVER_FAILED`) with no user id.
- **User lost their authenticator:** ask for a recovery code — one
  code at `/auth/mfa/recover` signs them in and clears their TOTP
  enrolment, then they re-enrol from the console Security tab (a
  platform admin is forced to at next login). Recovery codes are shown
  once at enrolment; there is no way to re-display them.
- **User lost authenticator AND all recovery codes:** a platform admin
  runs the break-glass reset `POST
  /platform/users/{userId}/mfa/reset` (PLATFORM_ADMIN only). It clears
  the MFA enrolment, recovery codes and outstanding challenges and
  revokes all the user's sessions. The user then signs in with
  password only and re-enrols. Audited as `MFA_ADMIN_RESET`. There is
  no self-service reset in v1 — do NOT hand-edit `app_users` or the
  MFA tables to fix this; use the endpoint so the audit row exists.
- **After a restart/redeploy with no key configured:** every MFA enrolment is silently unusable — the stored
  secrets cannot be decrypted under the new ephemeral key, so affected
  users fail the challenge with the generic 401 and must sign in with
  a recovery code (which still works: recovery codes are BCrypt hashes,
  not encrypted with the TOTP key) and re-enrol. If a user has no
  recovery codes either, use the break-glass reset above. To stop this
  happening, set `LEDGERFLOW_TOTP_ENCRYPTION_KEY` (Base64, 32 bytes)
  and redeploy — enrolments made after that survive restarts.
  Enrolments made before the key is set do NOT become usable by
  setting it later; those users still need a recovery code or a reset.
- **Setting the key for the first time:** generate 32 random bytes
  (`openssl rand -base64 32`), set the variable, redeploy, and tell
  any already-enrolled users to re-enrol (their old enrolments stay
  undecryptable). Do not reuse a key from another system and never put
  the value in git, docs, or chat.
- **MFA locked out:** failed TOTP/recovery/disable attempts share the login
  rate limiter (5 per `mfa:<user>|<ip>` in 15 min) and the DB account
  lock. Failures are recorded in their own transaction
  (`FailedAttemptRecorder`, REQUIRES_NEW), so the count, the lock and
  the `MFA_*_FAILED` audit rows commit even though the failing
  request then throws; the MFA paths also consult the DB lock
  directly, so the lock holds even when the in-memory key differs
  (varying client IP). A locked user waits out the 15 minutes or, if they cannot wait
  and have no recovery code, the break-glass reset does NOT clear the
  lock — the lock is on the account, not the MFA state. (Recorded
  honestly: the reset clears MFA and sessions, not `locked_until`;
  a locked account still needs its 15-minute window or a password
  reset, which does clear the lock.)

## Email provider runbook
- **How to tell which provider is active:** at startup the log
  carries `MAIL_PROVIDER provider=log base_url=…` (log provider —
  emails are recorded, not sent) or `MAIL_PROVIDER provider=smtp
  host=… port=… tls=… base_url=…` (SMTP). No credential is ever
  logged. With no mail environment variables set, the log provider
  is used until SMTP is configured.
- **How to tell an email went out (log provider):** each send logs
  `MAIL_SEND template=password-reset|invitation to=<recipient>
  subject=<subject>` — metadata only. The body, the link and the
  token are never logged (by design — see `docs/SECURITY.md`). If
  a user says they never got a reset email while the log provider
  is active, that is expected: nothing was delivered. Point them at
  the console forgot-password flow again after SMTP is configured,
  or help them through the admin flow.
- **How to tell a send failed:** `MAIL_SEND_FAILED
  template=… to=… error=<ExceptionClass>` at ERROR. A failed send
  never fails the request: forgot-password still returns 200 and
  the token is still issued; an invitation still exists and its
  response still carries the accept link, so the inviter can deliver
  the link by hand or resend the invitation (resend rotates the
  token — the old link stops working). A `MAIL_SEND_FAILED` with
  an SMTP auth error means the configured credentials are wrong;
  fix the variables and redeploy (a restart is enough — the
  provider is chosen at startup).
- **Switching to SMTP:** set `LEDGERFLOW_MAIL_PROVIDER=smtp` plus
  `LEDGERFLOW_MAIL_SMTP_HOST`, `LEDGERFLOW_MAIL_SMTP_PORT` (default
  587), `LEDGERFLOW_MAIL_SMTP_USERNAME`,
  `LEDGERFLOW_MAIL_SMTP_PASSWORD`, `LEDGERFLOW_MAIL_SMTP_FROM`,
  and redeploy. If any required setting is missing the app fails
  fast at startup with an `IllegalStateException` naming the
  missing setting — check the startup log, fill the gap, redeploy.
  Verify with a forgot-password request for a known user and look
  for the send in the SMTP provider's own logs/sent folder (the app
  log has no delivery confirmation beyond the absence of
  `MAIL_SEND_FAILED`). Never put a credential value in git, docs,
  or chat.
- **Links in the emails:** reset → `{base-url}/login.html?token=…`
  (1 hour, single-use); invitation →
  `{base-url}/login.html?invite=…` (7 days, single-use). If links
  in received emails point at the wrong host, `LEDGERFLOW_MAIL_BASE_URL`
  is wrong — fix it and redeploy. The invitation response
  (`InvitationCreated.acceptUrl`) carries the same link.

## Outbox worker runbook
- **Schedule:** `@Scheduled(fixedDelay)` every
  `ledgerflow.outbox.poll-interval-ms` (default 30 s), at most
  `ledgerflow.outbox.batch-size` (default 20) events per poll across
  all tenants; 5-minute claim lease, FAILED after 5 attempts
  (`OutboxService.CLAIM_LEASE` / `MAX_ATTEMPTS`). Fixed delay, so a
  slow poll never overlaps itself. One bad tenant or event never
  stalls the rest of the poll.
- **How to tell it is running:** at startup the log carries
  `OUTBOX_WORKER_STARTED worker_id=<uuid> poll_interval_ms=30000
  batch_size=20` (a new random worker id per start — the lease, not
  the id, makes reclaim safe). Each delivered event logs
  `OUTBOX_DELIVERED event_id=… event_type=… tenant_id=…`. In v1 that
  log line IS the delivery record: no notification was sent and none
  is claimed. If PENDING rows stop draining, check for the startup
  line first (worker disabled? `ledgerflow.outbox.enabled=false`),
  then for `OUTBOX_POLL_FAILED` lines (DB errors per tenant).
- **How to tell it is stuck:** `SELECT status, count(*) FROM
  outbox_events GROUP BY status;` — PENDING rows older than a few
  polls with no `OUTBOX_DELIVERED` lines mean the worker is not
  claiming; CLAIMED rows with `claimed_until` in the past are
  reclaimed automatically on the next poll (that is the lease
  working, not a fault).
- **What FAILED means:** an event failed delivery 5 times. It is
  never deleted — it is the audit trail of what was owed. Each one
  logs `OUTBOX_FAILED ... operator attention required` at ERROR.
  Fix the cause, then requeue by hand: `UPDATE outbox_events SET
  status='PENDING', attempt_count=0, claimed_by=NULL,
  claimed_until=NULL, processed_at=NULL WHERE id='<uuid>'`. Do not
  delete the row, and do not mark it DONE by hand: DONE claims a
  delivery happened.
- **Stopping the worker without stopping the app:** set
  `ledgerflow.outbox.enabled=false` and restart. Financial commands
  keep working — they only write PENDING rows.
- **Duplicate deliveries are expected, rarely:** delivery is
  at-least-once, so a reclaimed event may log a second
  `OUTBOX_DELIVERED` line with the same event id. Dedupe on the
  event id, never on the log line count.

## Degraded mode (pool exhaustion, Phase 3)
- Hikari: `maximum-pool-size: 10`, `minimum-idle: 2`,
  `connection-timeout: 5000` ms (`application.yml`).
- When the pool cannot hand out a connection within 5 s, the request
  fails with **503** and code `POOL_EXHAUSTED`
  (`GlobalExceptionHandler.handlePoolExhaustion`), with the message
  "Service temporarily unavailable: the database connection pool is
  exhausted; retry shortly". Any other transaction-creation failure
  is still a 500. Verified live 2026-12-06: 200 concurrent ledger
  requests against a 2-connection pool returned 149×200 and
  35×503 `POOL_EXHAUSTED` (plus 16×401 from the session filter;
  that gap is fixed, below). Do **not** set the pool to 1: Flyway
  and the EntityManagerFactory contend for the single connection at
  startup and the app fails to boot (measured 2026-12-06).
- **Filter path:** a filter runs before the DispatcherServlet, so
  `@RestControllerAdvice` cannot catch what a filter throws: pool
  exhaustion inside a filter gets the same 503 from the filter
  itself, in the identical error shape (same code, message and
  `X-Correlation-Id` header). Detection, code and message live in
  one shared helper (`exception/PoolExhaustionDetector`), used by
  the handler and by all three filters that do DB work on the
  request path: `SessionAuthenticationFilter` (session lookup and
  user load: the Phase 3 16×401, a pool-exhausted user load used
  to be swallowed and fall through to Basic auth / 401),
  `ApiCredentialAuthenticationFilter` (credential lookup) and
  `CsrfCheckFilter` (session reload for the token comparison). A
  genuinely missing, expired, revoked or invalid session or
  credential still falls through to 401, and a missing/invalid
  CSRF token is still a 403: only the pool-exhaustion cause chain
  is a 503. The `lastSeenAt` / `lastUsedAt` timestamp writes in
  the session and credential filters are best-effort: a failure on
  them (including pool exhaustion) never fails an
  already-authenticated request. HTTP Basic auth is Spring's own
  filter, not ours, so a pool failure inside a Basic user-load is
  not covered by this fix (residual gap, see LIMITATIONS.md).
- A **413** is one of two caps; tell them apart by the `code`:
  `REQUEST_BODY_TOO_LARGE` is the 1 MB JSON body cap (POST/PUT/PATCH
  with a JSON body on `/api/v1/**`, enforced by
  `JsonRequestBodySizeFilter` before auth, so it can also appear on
  unauthenticated requests); `UPLOAD_TOO_LARGE` is the 20 MB
  multipart statement-file cap. A body-cap 413 means the client
  sent a JSON body over 1 MB: the largest legitimate body is a few
  KB, so check the client for a runaway payload or a file
  mistakenly sent as JSON before touching the limit; raising
  `ledgerflow.http.max-json-body-size` is the escape hatch, not
  the first step.
- What to do when 503s appear: check `pg_stat_activity` for long
  transactions and for connection leaks; the pool is small on purpose
  (free-tier Neon). Do not raise `maximum-pool-size` above what the
  database allows; instead find the slow query (see BENCHMARKS.md).

## Backups & recovery
- Back up PostgreSQL with `pg_dump` on a schedule; the ledger is
  append-only, so point-in-time recovery is straightforward.
- Never hand-edit the ledger tables to "fix" a discrepancy: post a
  reversing entry and record the reason.

## Upgrades
- Schema changes go through new Flyway migrations (V4, V5, ...), never
  by editing V1–V3. Test `mvn flyway:migrate` from scratch and from the
  previous version before deploying.
- **V8 deploy precondition (Phase 5).** Before deploying the V8
  migration, confirm no live payment exceeds 10,000,000,000 paise
  (Rs 10 crore) — the migration aborts loudly if one does (the
  check is per-tenant, RLS-aware). Live payments are small, but
  confirm, don't assume. The immutability trigger imposes no
  constraint on existing rows, so no live-data check is needed for
  it. The trigger was verified with psql on the scratch DB; the
  `LedgerImmutabilityIntegrationTest` is authored-not-executed
  (no Docker in the development environment).
- **Dependency re-scan (Phase 5).** Run
  `bash scripts/scan-dependencies.sh` on every dependency change and
  at least monthly. It regenerates the SBOM
  (`sbom/ledgerflow-1.0.0.cdx.json`) and re-queries OSV. New
  findings go in `docs/SECURITY_SCAN_EXCEPTIONS.md` with finding
  ID, exploitability, compensating control, owner and expiry —
  never silently suppressed. See `docs/SUPPLY_CHAIN.md`.
