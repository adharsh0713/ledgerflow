# LedgerFlow — Limitations (honest list)

- **Simulated only.** No real payment gateway, bank, or Visa integration.
  No real card data. Not PCI DSS certified.
- **Single currency (INR).** No multi-currency, FX, or tax handling.
- **Refunds after settlement are rejected in v1.** Post-settlement
  refunds need a separate adjustment flow.
- **No real bank payout.** The payout lifecycle exists in simulated
  form (attempts with retry, abandon → FAILED batch, payout posting
  exactly once on success), but no money moves to a bank account.
- **Outbox delivery is a log line.** The
  worker polls every 30 s and drains `outbox_events` to DONE; v1
  delivery is one structured `OUTBOX_DELIVERED` log line per event
  (no notification or export consumer exists yet — the log line is
  the delivery record, not a sent notification). FAILED events after
  5 attempts need operator attention; see the runbook in
  `docs/OPERATIONS.md` and the protocol in `docs/OUTBOX.md`.
- **Demo auth credentials are seeded.** Auth is DB-backed with cookie
  sessions and CSRF (Phase 1), but the demo users (`operator`,
  `auditor`, `merchant`) still exist with demo passwords in the
  default tenant. Use a real identity provider in production.
- **MFA gates the cookie login only.** HTTP Basic
  and API-credential auth have no TOTP channel and are unchanged in
  v1, so a PLATFORM_ADMIN's Basic credentials still authenticate
  without a second factor (threat-model T17). Closing that needs a
  per-credential MFA decision; it was deliberately not a silent break
  of API clients, which use Basic as operator.
- **TOTP secrets are encrypted with an ephemeral key unless
  `LEDGERFLOW_TOTP_ENCRYPTION_KEY` is set.** The
  until a key is configured, every MFA enrolment is lost on
  restart/redeploy;
  affected users sign back in with a recovery code (or the
  platform-admin break-glass reset) and re-enrol. Rotating the key
  invalidates all enrolments; there is no re-keying procedure yet.
  Recovery codes never expire on their own — they live until used or
  until the enrolment changes — so they must be stored safely by the
  user.
- **Console is a demo UI, not a full product.** A static role-based
  console (`console.html` + `app.js`) is served by the app for merchants,
  payments, ledger, settlements, reconciliation and exceptions. The
  scripted demo walkthrough is still curl + `demo/demo.sh`.
- **Reconciliation is single-file, single-currency, exact-reference
  matching.** No fuzzy matching; ambiguous records need a human.
- **Unmatched-internal scan is merchant/date-scoped (Phase 3).** The
  scan only covers payments whose `captured_at` falls in
  [min value_date − tolerance, max value_date + tolerance]. A captured
  payment whose capture date is far outside every statement row's
  value-date window is no longer reported as UNMATCHED_INTERNAL for
  that import.
- **Exception rows are capped at 1,000 per import (Phase 3).** The
  excess is counted in `suppressedExceptionCount`, not stored. The
  import response reports `exceptionCount` (stored) +
  `suppressedExceptionCount` (dropped); the two together equal the
  old uncapped count.
- **Import parse holds all validated rows in memory (Phase 3).**
  The parse streams line by line, but `parseAndValidate` returns a
  `List<ParsedRow>` of every row for the batch phase — peak heap was
  413 MB for a 100k-row import. Bounded and far below the old
  cascade blow-up, but not minimal; a fully streaming pipeline
  would stage each batch during the parse.
- **Rate limiting is per JVM instance (Phase 3).** Counters live in
  memory; a restart resets them and each replica counts separately.
  Limits are abuse control, not billing.
- **Pool-exhaustion 503 did not cover the session filter (Phase 3,
  known gap, now fixed).** When the pool was exhausted, a request
  that failed inside `SessionAuthenticationFilter` (session lookup)
  fell through to a 401 with an empty body, because the filter
  swallowed the exception; only failures past the filter reached
  the 503 `POOL_EXHAUSTED` handler. Measured live 2026-12-06: 200
  concurrent ledger requests against a 2-connection pool returned
  149×200, 35×503 `POOL_EXHAUSTED`, 16×401 (all 16 shared one
  session cookie). Fixed: the session, API-credential and CSRF
  filters now write the same 503 `POOL_EXHAUSTED` from the filter
  itself, via the shared `PoolExhaustionDetector`; see
  OPERATIONS.md (Degraded mode). **Residual gap:** HTTP Basic auth
  is Spring's own filter, so a pool failure inside a Basic
  user-load is still not a 503 from this fix: Spring's
  `DaoAuthenticationProvider` wraps any `UserDetailsService`
  failure in `InternalAuthenticationServiceException`, so it comes
  back 401 from the entry point, not the 503. Fixing that would
  mean wrapping `BasicAuthenticationFilter`; Basic clients that
  poll should log in once and reuse the session cookie instead
  (also cheaper: Basic re-verifies the BCrypt hash on every
  request, see below).
- **Per-request BCrypt cost (Phase 3, measured).** HTTP Basic auth
  re-verifies the BCrypt password hash on every request: 25
  concurrent Basic-auth detail reads measured a median of 2.3 s on
  the 1.5-CPU sandbox, vs 0.20 s on a session cookie. Clients that
  poll should log in once and reuse the session (the k6 scripts do
  this). The load-test scripts also document a k6 v0.55.0 quirk: the
  VU cookie jar drops a cookie after one use, so the scripts send
  the session as an explicit `Cookie` header.
- **Session filter writes on every request (Phase 3, observed).**
  `SessionAuthenticationFilter` saves the session row (`lastSeenAt`)
  on every authenticated request — one UPDATE per read. It did not
  dominate the measured latencies, but it is write amplification on
  the read path; throttling it (e.g. update at most once a minute)
  is a future optimisation.
- **Benchmarks are development-environment numbers** — see
  BENCHMARKS.md for the measured results, methods and limits.
- **Fixture generator CLI not yet run end to end (open).** The CLI,
  planner, oracle, manifest writer and reset are implemented and
  unit-tested, and the Testcontainers tests generate the smoke and
  security profiles against real PostgreSQL in CI — but no full CLI
  generator run has happened: Java TCP connections to the local
  database were blocked in the development environment, so the CLI
  fails at Flyway's first connection there. No manifest
  from a real run exists, the demo/load profiles have not executed,
  and the walkthrough has no transcript or screenshots. See
  `docs/FIXTURES.md` §Status and `docs/WALKTHROUGH.md`. First run must
  happen on a permitted host (or CI, Phase 6). `load-100k` is likewise
  authored-not-run; measure the per-payment service-call path before
  assuming it is fast enough.
- **Security authorisation tests** (MockMvc + `@WithMockUser`) are not
  yet written; roles are enforced by `@PreAuthorize` and covered
  manually in the demo. Phase 5 added service/entry-point level
  tests for the new security paths (audit export permission, Basic
  auth failure audit, upload validation) but not MockMvc role tests.
- **Ledger immutability integration test is authored, not executed.**
  `LedgerImmutabilityIntegrationTest.java` (Phase 5) needs Docker;
  compile-checked only. The V8 trigger itself was verified with psql
  on the scratch DB instead (see `docs/FIX_PROGRAM_PROGRESS.md`).
- **Dependency findings (updated 2026-12-23).** The 71 OSV records
  that affected the Boot 3.3.13 platform (Phase 5, triaged in
  `docs/SECURITY_SCAN_EXCEPTIONS.md` EX-1) are closed by the Spring
  Boot 4.2.1 upgrade: the re-scan over all 146 resolved components
  returns 0 OSV records for the pinned versions. That is a scan
  result at a point in time, not a guarantee; the monthly re-scan
  cadence in `docs/SUPPLY_CHAIN.md` still applies.
- **Demo credentials removed in V10.** The seeded demo users were
  disabled by migration V10 and the demo is a per-visitor sandbox;
  the historical credential remains in git history (gitleaks
  fingerprints in `.gitleaksignore`). Until V10 is deployed, the
  live deployment still has the old demo logins — see
  `docs/SECURITY_SCAN_EXCEPTIONS.md` EX-2.
- **CORS is still wildcard (Phase 5).** `SecurityConfig` allows
  `List.of("*")` with `allowCredentials=false`. Tighten to the
  artifact site's exact origin before any real use — see EX-3.
- **JSON bodies capped at 1 MB.** Uploads are capped at 20 MB
  (413 `UPLOAD_TOO_LARGE`), and API JSON bodies are capped at 1 MB
  (413 `REQUEST_BODY_TOO_LARGE`) by `JsonRequestBodySizeFilter`:
  the cap sits ~250x above the largest legitimate JSON body (a few
  KB; largest bounded string field is 2,000 chars).
- **Fixture generator not yet run against a real database (Phase 4,
  open).**
- **Fixture integration tests are authored, not executed.** The Phase 4
  tests in `FixtureIntegrationTest.java` (smoke golden data +
  idempotency + reset; security-profile isolation) need Docker;
  compile-checked only (`mvn test-compile -o` green). Same standing
  limitation as the Phase 1–3 integration tests.
- **Reliability integration tests are authored, not executed.** The
  Phase 2 tests in `ReliabilityIntegrationTest.java` need Docker, which
  the sandbox does not have; they were compile-checked only. Run them
  on a Docker-enabled host before treating them as evidence.
- **Performance integration tests are authored, not executed.**
  The Phase 3 tests in `PerformanceIntegrationTest.java` (10k import,
  aggregate ledger, keyset timeline) need Docker; compile-checked
  only (`mvn test-compile -o` green). The same behaviours were
  verified live against the local app instead — see BENCHMARKS.md.
- **Timeouts are configured, not yet verified against live Postgres.**
  `lock_timeout=5s` / `statement_timeout=30s` are set in
  `application.yml` via Hikari `connection-init-sql` (SET after connect).
  The first attempt used JDBC `-c` options and failed to boot on Neon
  (pooled connections reject startup parameters — deploy 40381ed0,
  2026-12-06); the connection-init-sql fix is unobserved live until the
  redeploy boots.
