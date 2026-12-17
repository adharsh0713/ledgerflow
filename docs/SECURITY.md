# LedgerFlow — Security

## Authentication & authorisation
- HTTP Basic, stateless (no session). Demo in-memory users with BCrypt
  passwords: operator / auditor / merchant. **Demo credentials only** —
  in production use a real identity provider and secret management.
- Roles enforced in the backend with `@PreAuthorize` on controllers:
  writes are OPERATOR-only, including exception resolution; the auditor is read-only;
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
  delete path exists in the code.
- Privileged operations (refunds, settlements, exception resolutions)
  are all audited.

## Secrets
- DB credentials come from environment variables (`DB_URL`, `DB_USER`,
  `DB_PASSWORD`) with local dev defaults. Never commit real credentials.
