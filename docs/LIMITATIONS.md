# LedgerFlow — Limitations (honest list)

- **Simulated only.** No real payment gateway, bank, or Visa integration.
  No real card data. Not PCI DSS certified.
- **Single currency (INR).** No multi-currency, FX, or tax handling.
- **Refunds after settlement are rejected in v1.** Post-settlement
  refunds need a separate adjustment flow.
- **No real bank payout.** The payout lifecycle exists in simulated
  form (attempts with retry, abandon → FAILED batch, payout posting
  exactly once on success), but no money moves to a bank account.
- **Settlement preview and payout endpoints have no console UI yet.**
  They are API-only in Phase 2; the console still offers create +
  lookup for settlements.
- **Outbox is write-only.** `outbox_events` is written in the same
  transaction as capture/refund/settlement/import, but no worker reads
  it yet, so no notifications or exports are produced from it. The
  claim/lease protocol for the future worker is defined in
  docs/OUTBOX.md.
- **Demo auth credentials are seeded.** Auth is DB-backed with cookie
  sessions and CSRF (Phase 1), but the demo users (`operator`,
  `auditor`, `merchant`) still exist with demo passwords in the
  default tenant. Use a real identity provider in production.
- **Console is a demo UI, not a full product.** A static role-based
  console (`console.html` + `app.js`) is served by the app for merchants,
  payments, ledger, settlements, reconciliation and exceptions. The
  scripted demo walkthrough is still curl + `demo/demo.sh`.
- **Reconciliation is single-file, single-currency, exact-reference
  matching.** No fuzzy matching; ambiguous records need a human.
- **Unmatched-internal scan loads all captured payments** — fine for
  demo scale, needs scoping at large volume.
- **No benchmarks run yet** — see BENCHMARKS.md for the plan.
- **Security authorisation tests** (MockMvc + `@WithMockUser`) are not
  yet written; roles are enforced by `@PreAuthorize` and covered
  manually in the demo.
- **Reliability integration tests are authored, not executed.** The
  Phase 2 tests in `ReliabilityIntegrationTest.java` need Docker, which
  the sandbox does not have; they were compile-checked only. Run them
  on a Docker-enabled host before treating them as evidence.
- **Timeouts are configured, not yet verified against live Postgres.**
  `lock_timeout=5s` / `statement_timeout=30s` are set in
  `application.yml` via Hikari `connection-init-sql` (SET after connect).
  The first attempt used JDBC `-c` options and failed to boot on Neon
  (pooled connections reject startup parameters — deploy 40381ed0,
  2026-12-06); the connection-init-sql fix is unobserved live until the
  redeploy boots.
