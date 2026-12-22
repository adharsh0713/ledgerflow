# LedgerFlow — Security

## Authentication & authorisation
- HTTP Basic, stateless (no session). Demo in-memory users with BCrypt
  passwords: operator / auditor / merchant. **Demo credentials only** —
  in production use a real identity provider and secret management.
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
  no API keys, tokens or private keys. The demo credential is a live
  deployment credential and must be rotated (see
  `docs/SECURITY_SCAN_EXCEPTIONS.md` EX-2); it is not fixed by
  deleting the lines, because the credential is the seeded demo user.
  Prevention: `.githooks/pre-commit` runs gitleaks when installed
  (grep fallback otherwise); enable with
  `git config core.hooksPath .githooks`. Fingerprints of the accepted
  findings live in `.gitleaksignore` with an expiry (2026-12-20).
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
- Demo credentials (`operator:operator` etc.) are live on the
  deployment and must be rotated — see EX-2.
