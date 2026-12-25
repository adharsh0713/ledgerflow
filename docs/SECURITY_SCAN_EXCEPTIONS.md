# Security scan exceptions (Phase 5)

Every open scan finding lives here with: finding ID, affected
dependency/code path, exploitability assessment, compensating
control, owner, expiry. No silent suppressions; nothing is marked
"not a finding" without a reason (matrix "Exception management").
Owner: the LedgerFlow maintainer (Adharsh Baswaraj). Expiry is the
next scheduled re-scan / next patch window, whichever is sooner;
expired entries are re-scanned, not auto-renewed.

## EX-1 — Remaining OSV findings after the Boot 3.3.13 upgrade (71 records) — CLOSED 2026-12-23

Closed by the Spring Boot 4.2.1 upgrade: the 2026-12-23 re-scan
over all 146 resolved components returns 0 OSV records for the
pinned versions (see `docs/SUPPLY_CHAIN.md`). The record below is
kept as the Phase 5 triage history; it no longer describes the
current platform.

- **Finding IDs (OSV/GHSA):** Jackson core 2.17.3 — GHSA-72hv-8253-57qq,
  GHSA-7hhh-6rmp-j9qf, GHSA-p6pp-m3f8-5c89, GHSA-r7wm-3cxj-wff9;
  Jackson databind 2.17.3 — GHSA-3pjw-73gf-8qr5, GHSA-5gvw-p9qm-jgwh,
  GHSA-5jmj-h7xm-6q6v, GHSA-cxp5-3px4-pw24, GHSA-gx83-3vf8-gh7j,
  GHSA-hgj6-7826-r7m5, GHSA-j3rv-43j4-c7qm, GHSA-q4xh-88c3-wmh7,
  GHSA-rmj7-2vxq-3g9f, GHSA-vvgp-rfg2-7rr6, GHSA-wjgm-6hv5-3cvf,
  GHSA-wv8q-qhhj-9h54; Micrometer 1.13.15 — GHSA-g3pr-3p32-fp23;
  Tomcat 10.1.42 — GHSA-25xr-qj8w-c4vf, GHSA-563x-q5rq-57qp,
  GHSA-5m62-pw8w-7w9f, GHSA-5mp6-jrq3-r938, GHSA-5v3h-fjv2-54fg,
  GHSA-9m3c-qcxr-9x87, GHSA-9m89-8frq-c98c, GHSA-9xv2-5v5q-p794,
  GHSA-fpj8-gq4v-p354, GHSA-fv25-8xcx-gqjc, GHSA-gcx9-497g-6cp6,
  GHSA-gqp3-2cvr-x8m3, GHSA-gx5v-xp9w-j4cg, GHSA-h3x4-894j-xpx5,
  GHSA-h6fc-48rj-7qqh, GHSA-h792-v28v-ppgr, GHSA-hgrr-935x-pq79,
  GHSA-mgp5-rv84-w37q, GHSA-mqg3-r7h5-24x4, GHSA-r29c-68gh-xp6x,
  GHSA-rv64-5gf8-9qq8, GHSA-vfww-5hm6-hx2j, GHSA-wmwf-9ccg-fff5,
  GHSA-wr62-c79q-cv37, GHSA-x4m4-345f-5h5g; Spring Boot 3.3.13 —
  GHSA-wwpq-f5c3-7hvx, GHSA-ggg2-9786-hwc8, GHSA-mgvc-8q2h-5pgc;
  Spring Data Commons 3.3.13 — GHSA-5m4m-73w9-8433,
  GHSA-5vpf-xvv7-c8vh, GHSA-9fw2-h3hf-293r; Spring Security 6.3.10 —
  GHSA-vxf7-qj7q-83fh, GHSA-293q-567p-wmwq, GHSA-mf92-479x-3373,
  GHSA-x2r2-rvhq-2mqv; Spring core 6.1.21 — GHSA-659m-px2c-25wj,
  GHSA-jmp9-x22r-554x; Spring expression 6.1.21 —
  GHSA-9f52-rjqv-25qv, GHSA-r5w3-xv2f-j59q, GHSA-wxpp-56q6-5pcg;
  Spring web 6.1.21 — GHSA-549f-4rpc-3rw9; Spring webmvc 6.1.21 —
  GHSA-3chg-m5w7-qfv5, GHSA-4773-3jfm-qmx3, GHSA-6hcq-hmm3-jj3c,
  GHSA-6p4f-wcwh-5vvm, GHSA-72pg-x5f8-j25j, GHSA-957g-f97v-vppc,
  GHSA-cjpg-rgq5-fr37, GHSA-h3qp-gqrc-q736, GHSA-mq64-j8f9-9gcj,
  GHSA-pc63-qcmh-9cmg, GHSA-r936-gwx5-v52f, GHSA-wg35-8jpf-2xv3,
  GHSA-x23c-287f-qqv5.
- **Affected path:** `pom.xml` (Spring Boot parent 3.3.13 and the
  managed platform versions it brings in). Full component list in
  `sbom/ledgerflow-1.0.0.cdx.json`.
- **Exploitability:** low (see `docs/SUPPLY_CHAIN.md` per-group
  assessment — the high-impact records all require features
  LedgerFlow does not enable: polymorphic Jackson deserialization,
  AJP/DIGEST/FORM/WebDAV/HTTP-2 on Tomcat, user-controlled SpEL,
  user-controlled `Sort`, X.509 auth, CloudFoundry, Artemis). Each
  of those claims was grep-verified against the source at Phase 5.
- **Compensating controls:** the feature-surface controls above;
  only `/actuator/health` is exposed; generic 401s; JSON bodies
  capped at 1 MB (413 `REQUEST_BODY_TOO_LARGE`); multipart
  uploads capped at 20 MB.
- **Owner:** maintainer. **Expiry:** next monthly re-scan
  (2027-01-06) or the Boot 3.4.x evaluation, whichever is first.
  The fix is a minor-line upgrade (Boot 3.4.x / Jackson 2.18.x /
  Tomcat 10.1.5x), not a patch, and needs the integration suite +
  live deploy check.

## EX-2 — Demo credentials committed in git history

- **Finding ID:** gitleaks `curl-auth-user` (3 findings, same
  credential) — `demo/demo.sh:78`, `demo/fixture-walkthrough.sh:85`,
  `data/fixtures/reconciliation-edge-cases/README.md:54` (commits
  `7655579`, `0f176d0`); gitleaks 8.24.2, 2026-12-06.
- **Affected path:** demo scripts and fixture README quoting
  `operator:operator` in a curl command.
- **Exploitability:** real, not theoretical. `operator:operator`
  (and `auditor/auditor`, `merchant/merchant`) are the seeded demo
  users in the V4 migration and are live credentials on the deployed
  app. Anyone who can reach the deployed URL can log in as OPERATOR
  with full operator rights. The saving facts are narrow: the app is
  a demo with simulated money, no real customer data, and the
  credentials are documented as demo-only in `docs/SECURITY.md`.
- **Compensating controls:** none that reduce the exposure — the
  demo users are the access. The only real fix is rotation.
- **Required action (not done in Phase 5):** rotate the seeded demo
  users' passwords — change the BCrypt hashes in the V4 seed (and in
  the live DB rows), update the three demo-script/README references,
  and re-scan history. This cannot be done from the development environment (no write
  access to the live DB; the live deployment is the maintainer's).
- **Owner:** maintainer. **Expiry:** 2026-12-20 (two weeks from
  Phase 5). If not rotated by then, remove the demo users from the
  live deployment instead.

## EX-3 — CORS wildcard (`SecurityConfig`, `List.of("*")`)

- **Finding ID:** Phase 5 manual review (not a scanner finding).
- **Affected path:** `SecurityConfig.corsConfigurationSource()` —
  wildcard origin with `allowCredentials=false`, plus the
  "tighten before any real use" comment.
- **Exploitability:** low today — credentials are not sent
  cross-origin (`allowCredentials=false`), and the API is Basic-auth
  / cookie-auth with a CSRF check for cookie sessions. But any
  site can call the API from a browser and read non-credentialed
  responses, and the wildcard is a standing invitation to forget
  the tightening step before real use.
- **Compensating controls:** `allowCredentials=false`; CSRF check
  on cookie sessions (`CsrfCheckFilter`); no sensitive GET returns
  data without auth.
- **Owner:** maintainer. **Expiry:** before the first real (non-demo)
  use, or the next deployment — whichever is first. Tightening
  needs the artifact site's exact origin; it was not known in
  Phase 5, so it was deliberately not guessed.

## EX-4 — Demo-only local defaults (`ledgerflow`/`ledgerflow`)

- **Finding ID:** manual review (gitleaks does not flag these).
- **Affected path:** `docker-compose.yml:11`
  (`POSTGRES_PASSWORD: ledgerflow`) and the `application.yml`
  defaults (`ledgerflow`/`ledgerflow`).
- **Exploitability:** negligible on their own — local-dev defaults,
  low entropy, only reachable on the developer's machine / the
  compose network. They become a finding only if a compose
  deployment is exposed to a network.
- **Compensating controls:** local-only; the live deployment does
  not use these (Antideploy provisions its own database URL).
- **Owner:** maintainer. **Expiry:** none while local-only; if the
  compose file is ever used for a shared deployment, move the
  password to an env file (`.env`, gitignored) first.
