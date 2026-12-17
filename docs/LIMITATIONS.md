# LedgerFlow — Limitations (honest list)

- **Simulated only.** No real payment gateway, bank, or Visa integration.
  No real card data. Not PCI DSS certified.
- **Single currency (INR).** No multi-currency, FX, or tax handling.
- **Refunds after settlement are rejected in v1.** Post-settlement
  refunds need a separate adjustment flow.
- **No payout execution.** Settlement moves money to Settlement Clearing;
  the actual bank payout is out of scope.
- **MERCHANT_VIEWER is not scoped to one merchant** in v1 — any
  authenticated viewer can read any merchant's ledger. Enforce
  per-merchant scoping before any multi-tenant use.
- **Demo auth only.** In-memory users, HTTP Basic, demo passwords.
  Use a real identity provider in production.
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
