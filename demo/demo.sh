#!/usr/bin/env bash
# LedgerFlow demo walkthrough.
# Prereqs: the app running (mvn spring-boot:run locally, or BASE_URL
# pointing at a deployment). No credentials needed: the script starts
# a per-visitor demo sandbox (POST /demo/sandbox) and works inside
# that private tenant, exactly like the "Try the demo" button. The
# seeded sample data is already there; this walkthrough adds its own
# merchant and payments on top. The sandbox expires after 24 hours.
# Usage: bash demo/demo.sh
set -euo pipefail

# python3 on Linux/macOS, python on Windows (Git Bash has no python3).
PY="$(command -v python3 || command -v python)"
[ -n "$PY" ] || { echo "Python not found: install Python or add it to PATH"; exit 1; }

BASE="${BASE_URL:-http://localhost:8080/api/v1}"
TODAY="$(date +%F)"
YESTERDAY="$(date -d 'yesterday' +%F 2>/dev/null || date -v-1d +%F)"

# Unique run suffix so the script is rerunnable against the same
# sandbox-creation rate limit window: merchant code, payment refs,
# statement refs and idempotency keys are all unique-constrained.
# Override with RUN=... to force a particular suffix.
RUN="${RUN:-$(date +%Y%m%d%H%M%S)}"

# Sandbox session: cookie jar + the CSRF token from the response.
# Mutations authenticated by cookie need the X-CSRF-Token header.
COOKIE_JAR="$(mktemp)"
trap 'rm -f "$COOKIE_JAR"' EXIT

echo "== 0. Create demo sandbox =="
CSRF=$(curl -s -c "$COOKIE_JAR" -X POST "$BASE/demo/sandbox" \
  | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["csrfToken"])')
echo "sandbox session created (expires in 24 hours)"

# curl with the sandbox session; JSON mutations carry the CSRF token.
api() {
  curl -s -b "$COOKIE_JAR" -H "X-CSRF-Token: $CSRF" "$@"
}

echo "== 1. Create merchant =="
MERCHANT_ID=$(api -X POST "$BASE/merchants" \
  -H 'Content-Type: application/json' \
  -d '{"merchantCode":"ACME-RETAIL-'"$RUN"'","name":"Acme Retail","email":"ops@acme.example"}' \
  | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])')
echo "merchant: $MERCHANT_ID"

pay() { # $1 = ref, $2 = amount paise
  api -X POST "$BASE/payments" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: create-$RUN-$1" \
    -d "{\"merchantId\":\"$MERCHANT_ID\",\"merchantReference\":\"$1\",\"amountPaise\":$2}" \
    | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])'
}

echo "== 2. Create + authorise + capture 3 payments =="
for spec in "PAY-$RUN-001 10000" "PAY-$RUN-002 25000" "PAY-$RUN-003 50000"; do
  set -- $spec
  PID=$(pay "$1" "$2")
  api -X POST "$BASE/payments/$PID/authorize" -H 'Content-Type: application/json' -d '{}' > /dev/null
  api -X POST "$BASE/payments/$PID/capture" -H 'Content-Type: application/json' -d '{}' \
    | "$PY" -c 'import sys,json; d=json.load(sys.stdin); print(d["merchantReference"], "captured", d["capturedPaise"], "fee", d["feePaise"], "net", d["netPayablePaise"])'
done

echo "== 3. Merchant ledger (should balance: payable 85000 - 1700 fee = 83300) =="
api "$BASE/merchants/$MERCHANT_ID/ledger" | "$PY" -m json.tool | head -40

echo "== 4. Settlement for yesterday..today =="
STL_ID=$(api -X POST "$BASE/settlements" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: stl-demo-$RUN" \
  -d "{\"merchantId\":\"$MERCHANT_ID\",\"periodStart\":\"$YESTERDAY\",\"periodEnd\":\"$TODAY\"}" \
  | "$PY" -c 'import sys,json; d=json.load(sys.stdin); print(d["id"]); print("net payable:", d["netPayablePaise"], "items:", d["itemCount"], file=sys.stderr)')
echo "settlement: $STL_ID"

echo "== 5. Import the clean statement (dated today) =="
{
  echo "statement_ref,payment_ref,amount_paise,currency,value_date"
  echo "STMT-$RUN-1,PAY-$RUN-001,10000,INR,$TODAY"
  echo "STMT-$RUN-2,PAY-$RUN-002,25000,INR,$TODAY"
  echo "STMT-$RUN-3,PAY-$RUN-003,50000,INR,$TODAY"
} > /tmp/ledgerflow-statement-clean.csv
api -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-clean.csv" | "$PY" -m json.tool

echo "== 6. Import the mismatch statement (fresh file, different amounts) =="
{
  echo "statement_ref,payment_ref,amount_paise,currency,value_date"
  echo "STMT-$RUN-9,PAY-$RUN-001,10000,INR,$TODAY"
  echo "STMT-$RUN-10,PAY-$RUN-002,24999,INR,$TODAY"
  echo "STMT-$RUN-11,PAY-$RUN-999,7000,INR,$TODAY"
} > /tmp/ledgerflow-statement-mismatch.csv
IMP_ID=$(api -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-mismatch.csv" \
  | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])')
echo "import: $IMP_ID"

echo "== 7. Exception queue =="
api "$BASE/reconciliation/exceptions" | "$PY" -m json.tool

echo "== 8. Re-import the same clean file (should replay, no duplicates) =="
api -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-clean.csv" | "$PY" -m json.tool

echo "Demo done. The sandbox (with the seeded sample data plus this"
echo "walkthrough) expires after 24 hours. Open the console with"
echo "\"Try the demo\" for a fresh one."
