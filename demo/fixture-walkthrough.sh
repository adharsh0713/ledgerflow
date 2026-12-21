#!/usr/bin/env bash
# LedgerFlow fixture walkthrough (Phase 4, SYNTHETIC_DATA §6).
#
# Generates the demo fixture profile, then shows the named tenant,
# merchant, payments, settlement and statement files through the API.
# The settlement batchRef is random (STL-<date>-<8 hex>), so the script
# reads tenant/merchant ids and the batchRef from the generated manifest
# instead of hard-coding them.
#
# Prereqs: local PostgreSQL + the app running, e.g.
#   DB_URL=jdbc:postgresql://localhost:5432/ledgerflow_fixtures \
#   DB_USER=ledgerflow DB_PASSWORD=ledgerflow mvn spring-boot:run
# and fixture generation permitted on this host (see docs/FIXTURES.md:
# Java TCP to the database must not be blocked for the user running this).
#
# STATUS 2026-12-06: NOT YET EXECUTED. The development environment blocks Java TCP
# connections, so the generator could not run
# here and no transcript/screenshots exist yet. Expected values below
# come from the independent oracle (unit-verified), not from an observed
# run. Execute this script on a permitted host and record the real
# output in docs/WALKTHROUGH.md.
set -euo pipefail

PY="$(command -v python3 || command -v python)"
[ -n "$PY" ] || { echo "Python not found"; exit 1; }

BASE="${BASE_URL:-http://localhost:8080/api/v1}"
# Local only: pass a real local account that is a member of the
# fixture tenant: LF_AUTH=user:password.
AUTH="${LF_AUTH:?Set LF_AUTH=user:password for a local account in the fixture tenant}"
NAMESPACE="${NAMESPACE:-demo}"
MANIFEST="fixtures/manifests/demo-seed-42.json"

echo "== 0. Reset + generate the demo profile (seed 42) =="
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures reset --namespace $NAMESPACE"
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures --profile demo --seed 42 --namespace $NAMESPACE"
"$PY" -m json.tool "$MANIFEST" | head -80

# Tenant/merchant ids for the API calls below (X-Tenant-Id selects the
# workspace for API clients; the generator grants the operator an
# OPERATIONS_MANAGER membership in each fixture tenant).
TENANT_ID=$("$PY" -c "import json; print(json.load(open('$MANIFEST'))['tenants'][0]['id'])")
MERCHANT_ID=$("$PY" -c "import json; print(json.load(open('$MANIFEST'))['tenants'][0]['merchants'][0]['id'])")
echo "tenant fx-demo-acme: $TENANT_ID"
echo "merchant ACME-RETAIL: $MERCHANT_ID"

echo "== 1. Log in with LF_USER/LF_PASS; list workspaces (expect fx-demo-acme, fx-demo-northwind, fx-demo-orchid) =="
curl -s -c /tmp/lf-cookies.txt -X POST "$BASE/auth/login" \
  -H 'Content-Type: application/json' \
  -d "{\"emailOrUsername\":\"${LF_USER:?Set LF_USER}\",\"password\":\"${LF_PASS:?Set LF_PASS}\"}" | "$PY" -m json.tool
curl -s -b /tmp/lf-cookies.txt "$BASE/workspaces" | "$PY" -m json.tool

echo "== 2. ACME-RETAIL payments (expect PAY-DEMO-001/002/003, 10000/25000/50000, CAPTURED) =="
curl -s -u "$AUTH" -H "X-Tenant-Id: $TENANT_ID" \
  "$BASE/payments?merchantId=$MERCHANT_ID&size=100" | "$PY" -c \
  'import sys,json; d=json.load(sys.stdin); print([(p["merchantReference"], p["status"], p["capturedPaise"], p["feePaise"]) for p in d["content"]])'

echo "== 3. ACME-RETAIL ledger (expect payable 0 after settlement + payout; entries: capture 85000, settlement 83300, payout 83300) =="
curl -s -u "$AUTH" -H "X-Tenant-Id: $TENANT_ID" \
  "$BASE/merchants/$MERCHANT_ID/ledger" | "$PY" -m json.tool | head -50

echo "== 4. Settlement from the manifest (expect gross 85000, fee 1700, net 83300, 3 items; payout 83300 SUCCEEDED) =="
"$PY" -c "import json; m=json.load(open('$MANIFEST'))['tenants'][0]['merchants'][0]; print(m['settlement'])"

echo "== 5. Statement files behind the demo imports (from the manifest) =="
"$PY" -c "import json; m=json.load(open('$MANIFEST'))['tenants'][0]['merchants'][0]; [print(s) for s in m['statements']]"
echo "Expected: statement-clean.csv matched 3, exceptions 0;"
echo "          statement-mismatch.csv matched 1, exceptions 3 (AMOUNT_MISMATCH, UNMATCHED_EXTERNAL, UNMATCHED_INTERNAL)."

echo "== 6. Reconciliation edge cases (dated copies, import day = today; tenant fx-edge-recon) =="
./mvnw -Dspring.profiles.active=local -DskipTests exec:java \
  -Dexec.args="fixtures --profile reconciliation-edge-cases --seed 42"
EDGE_TENANT=$("$PY" -c "import json; print(json.load(open('fixtures/manifests/reconciliation-edge-cases-seed-42.json'))['tenants'][0]['id'])")
TODAY="$(date +%F)"
mkdir -p /tmp/lf-edge
for f in exact-match amount-mismatch ambiguous formula-injection; do
  sed "s/2026-12-07/$TODAY/" "data/fixtures/reconciliation-edge-cases/$f.csv" > "/tmp/lf-edge/$f.csv"
  echo "-- $f.csv (expect: see data/fixtures/reconciliation-edge-cases/README.md) --"
  curl -s -u "$AUTH" -H "X-Tenant-Id: $EDGE_TENANT" -X POST "$BASE/reconciliation/imports" \
    -F "file=@/tmp/lf-edge/$f.csv" | "$PY" -m json.tool
done
DATE_MISMATCH_DAY="$(date -d "$TODAY -10 days" +%F 2>/dev/null || date -v-10d +%F)"
sed "s/2026-11-27/$DATE_MISMATCH_DAY/" \
  data/fixtures/reconciliation-edge-cases/date-mismatch.csv > /tmp/lf-edge/date-mismatch.csv
curl -s -u "$AUTH" -H "X-Tenant-Id: $EDGE_TENANT" -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/lf-edge/date-mismatch.csv" | "$PY" -m json.tool

echo "Walkthrough done. Resolve an exception with:"
echo "  curl -u \$LF_AUTH -H 'X-Tenant-Id: $TENANT_ID' -X POST $BASE/reconciliation/exceptions/<EXCEPTION_ID>/resolve \\"
echo "    -H 'Content-Type: application/json' -d '{\"resolutionNotes\": \"Confirmed with merchant.\"}'"
