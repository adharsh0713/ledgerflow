# LedgerFlow — Backup & Restore

## Schedule

| What | When | How |
|---|---|---|
| Full `pg_dump` (custom format) | Weekly, and before every deploy that ships a migration | `pg_dump -d <db> --format=custom --no-owner --no-privileges -f ledgerflow-<date>.dump` |
| Restore drill | After every schema change (new Flyway version) and at least quarterly | Restore into a fresh database; verify per §Verification below |
| Live Neon backups | Continuous (provider) | Antideploy/Neon own the live database's backups. This document covers the procedure on a database you control, **not** a live restore. No live restore has been attempted. |

Retention: keep the last 4 weekly dumps plus the pre-deploy dump for
each migration deploy. Dumps contain BCrypt hashes of user passwords
(the seeded demo accounts are disabled since V10, but real and
sandbox users exist) — store dumps accordingly, never commit one to
git.

## Procedure (as run in the drill)

Run the dump as a database superuser (or a role that bypasses RLS —
see §RLS caveat below). The application role `ledgerflow` owns the
tables but is subject to `FORCE RLS`, so it cannot dump every table.

```bash
# 1. Dump (custom format; ~0.2 s for the drill database)
sudo -u postgres pg_dump -d ledgerflow_fixtures \
  --format=custom --no-owner --no-privileges \
  -f /tmp/ledgerflow_fixtures.dump

# 2. Fresh restore target, owned by the application role
sudo -u postgres createdb -O ledgerflow ledgerflow_restore_test

# 3. Restore
sudo -u postgres pg_restore -d ledgerflow_restore_test \
  --no-owner --no-privileges /tmp/ledgerflow_fixtures.dump

# 4. Objects restore owned by the restoring role; hand ownership to the app role
#    (REASSIGN OWNED BY postgres TO ledgerflow does NOT work: postgres also owns
#    system-required objects in the database and REASSIGN refuses those.)
#    Generate and run one ALTER ... OWNER TO per object:
sudo -u postgres psql -d ledgerflow_restore_test -At -t -c \
  "select 'ALTER TABLE public.'||quote_ident(tablename)||' OWNER TO ledgerflow;' \
   from pg_tables where schemaname='public' and tableowner<>'ledgerflow';" \
  > /tmp/chown.sql
sudo -u postgres psql -d ledgerflow_restore_test -At -t -c \
  "select 'ALTER FUNCTION public.'||quote_ident(p.proname)||'('||pg_get_function_identity_arguments(p.oid)||') OWNER TO ledgerflow;' \
   from pg_proc p join pg_namespace n on n.oid=p.pronamespace \
   where n.nspname='public' and pg_get_userbyid(p.proowner)<>'ledgerflow';" \
  >> /tmp/chown.sql
sudo -u postgres psql -d ledgerflow_restore_test -v ON_ERROR_STOP=1 -q -f /tmp/chown.sql

# 5. Verify (see below), then drop the restore target
sudo -u postgres dropdb ledgerflow_restore_test
```

## RLS caveat (found during the drill)

`pg_dump` run as the application role `ledgerflow` **fails**:

```
pg_dump: error: query failed: ERROR: query would be affected by
row-level security policy for table "audit_logs"
```

V4 sets `FORCE RLS` on all tenant-owned tables and the policy is
`USING (tenant_id::text = current_setting('app.tenant_id', true))`.
With no tenant context set, the dumping session sees no rows in
`audit_logs` (and the COPY fails outright). Consequences:

- A backup taken as the app role without a tenant GUC is incomplete
  (and `pg_dump` aborts on `audit_logs`). Dump as a superuser, or
  dump once per tenant with `app.tenant_id` set to that tenant
  (each dump then contains only that tenant's rows).
- The same applies to the live Neon database: its single DB user owns
  the tables and `FORCE RLS` applies to the owner, so a Neon `pg_dump`
  as that user hits the same failure. Use Neon's own backups for the
  live database, or dump per tenant with the GUC set.
- RLS is fail-closed for reads too: as the app role with no tenant
  context set, every tenant-owned table reads as 0 rows (verified in
  the drill), and an UPDATE/DELETE then silently matches 0 rows
  instead of hitting the immutability trigger. Any check that must
  see rows (including trigger tests) has to `SET app.tenant_id`
  first — the application does this per pooled-connection checkout
  (`TenantAwareDataSource`).

## Verification (what "restored" means)

1. `pg_dump` exit 0 and `pg_restore` exit 0, no errors.
2. Per-table row counts identical between source and restored DB
   (all 28 tables).
3. Schema objects present: 6 triggers, `chk_payment_amount_max`.
4. Ownership: all 28 tables + trigger functions owned by `ledgerflow`.
5. Functional checks in the restored DB as the app role **with the
   tenant context set** (`SET app.tenant_id='00000000-0000-0000-0000-000000000001'`):
   - `UPDATE journal_entries` → `ERROR: journal entries are immutable
     once posted; correct with a reversing entry, never by editing a
     posted row`
   - `DELETE FROM journal_entry_lines` → same error
   - `INSERT` a payment of 10,000,000,001 paise → `ERROR: new row for
     relation "payments" violates check constraint
     "chk_payment_amount_max"`
   - Rows intact and balanced: journal debits = credits.

## Drill evidence — 2026-12-06

The drill ran on a local PostgreSQL 16.15 cluster, building the source
database from the repo's own V1–V8 migration files with psql. That
also verified the migrations apply cleanly from scratch: all 8 exit 0,
28 tables, 6 triggers, 1 tenant, 4 users, 4 ledger accounts,
`chk_payment_amount_max` present.

- Source: `ledgerflow_drill_src` (built from V1–V8 + one drill seed:
  merchant `DRILL-MERCHANT-1206`, payment `DRILL-PAY-001` 10,000
  paise CAPTURED, journal entry `JE-DRILL-1206-001` with 3 lines
  Dr 1000 10,000 / Cr 2000 9,800 / Cr 3000 200, one audit row).
- Dump: `pg_dump` exit 0 in 0.17 s; 102,255 bytes, custom format,
  227 TOC entries; sha256
  `dfdd87aca088c447d02b6394395f26ea067cc5c465ed7f36033e0dc4b08e1fb8`.
  (Dump file kept in `/tmp` only — it contains demo-user password
  hashes and is not committed.)
- Restore: `pg_restore` exit 0 in 0.19 s, no errors, into fresh
  `ledgerflow_drill_restore` (owner `ledgerflow`).
- Counts: **all 28 tables identical** (non-zero: `app_users` 4,
  `audit_logs` 1, `journal_entries` 1, `journal_entry_lines` 3,
  `ledger_accounts` 4, `merchants` 1, `payments` 1,
  `platform_user_roles` 1, `tenant_entitlements` 1,
  `tenant_memberships` 3, `tenants` 1; the other 17 tables 0 in both).
- Schema: 28 tables, 6 triggers, `chk_payment_amount_max` present
  in the restored DB.
- Ownership: 28 tables + 2 trigger functions transferred to
  `ledgerflow` (per-object `ALTER ... OWNER TO`; `REASSIGN OWNED`
  refused, see §Procedure step 4).
- Functional checks in the restored DB (app role + tenant context):
  UPDATE journal → immutability error; DELETE lines → immutability
  error; over-bound payment → `chk_payment_amount_max` violation;
  rows intact, debits 10,000 = credits 10,000.
- Cleanup: both drill databases dropped afterwards. Total drill
  wall time (dump start 21:22:00Z to cleanup 21:22:37Z): under a
  minute for this small database — do not quote this as an RTO for
  a production-size database; the timed figure for a realistic size
  is still unmeasured.

## RPO / RTO

- **RPO:** one week of data with the weekly schedule (plus the
  pre-deploy dump). There is no point-in-time recovery configured
  for self-hosted runs; Neon provides PITR for the live database
  via the provider. No RPO figure has been demonstrated by a
  timed loss-and-restore exercise beyond this drill.
- **RTO:** unmeasured for a production-size database. The drill's
  sub-minute restore is for a near-empty database and must not be
  quoted as the RTO.

## What this drill does NOT prove

- It does not restore the live Neon database (never attempted).
- It does not test `pg_dump` as the app role end-to-end (that path
  is known-broken by RLS; see §RLS caveat).
- It does not cover a Flyway-history restore: the scratch source
  database has no `flyway_schema_history` (migrations were applied
  with psql directly), so no Flyway version was compared. On a
  Flyway-managed database the restore must also show the same
  `flyway_schema_history` contents.
