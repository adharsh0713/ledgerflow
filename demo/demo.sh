#!/usr/bin/env bash
# LedgerFlow demo walkthrough.
# Prereqs: Postgres running (docker compose up -d) and the app running (mvn spring-boot:run).
# Usage: bash demo/demo.sh
set -euo pipefail

# python3 on Linux/macOS, python on Windows (Git Bash has no python3).
PY="$(command -v python3 || command -v python)"
[ -n "$PY" ] || { echo "Python not found: install Python or add it to PATH"; exit 1; }

BASE="${BASE_URL:-http://localhost:8080/api/v1}"
AUTH="operator:operator"
TODAY="$(date +%F)"
YESTERDAY="$(date -d 'yesterday' +%F 2>/dev/null || date -v-1d +%F)"

# Unique run suffix so the script is rerunnable against the same database:
# merchant code, payment refs, statement refs and idempotency keys are all
# unique-constrained, so a second run with the same values would collide.
# Override with RUN=... to force a particular suffix.
RUN="${RUN:-$(date +%Y%m%d%H%M%S)}"

echo "== 1. Create merchant =="
MERCHANT_ID=$(curl -s -u "$AUTH" -X POST "$BASE/merchants" \
  -H 'Content-Type: application/json' \
  -d '{"merchantCode":"ACME-RETAIL-'"$RUN"'","name":"Acme Retail","email":"ops@acme.example"}' \
  | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])')
echo "merchant: $MERCHANT_ID"

pay() { # $1 = ref, $2 = amount paise
  curl -s -u "$AUTH" -X POST "$BASE/payments" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: create-$RUN-$1" \
    -d "{\"merchantId\":\"$MERCHANT_ID\",\"merchantReference\":\"$1\",\"amountPaise\":$2}" \
    | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])'
}

echo "== 2. Create + authorise + capture 3 payments =="
for spec in "PAY-$RUN-001 10000" "PAY-$RUN-002 25000" "PAY-$RUN-003 50000"; do
  set -- $spec
  PID=$(pay "$1" "$2")
  curl -s -u "$AUTH" -X POST "$BASE/payments/$PID/authorize" -H 'Content-Type: application/json' -d '{}' > /dev/null
  curl -s -u "$AUTH" -X POST "$BASE/payments/$PID/capture" -H 'Content-Type: application/json' -d '{}' \
    | "$PY" -c 'import sys,json; d=json.load(sys.stdin); print(d["merchantReference"], "captured", d["capturedPaise"], "fee", d["feePaise"], "net", d["netPayablePaise"])'
done

echo "== 3. Merchant ledger (should balance: payable 85000 - 1700 fee = 83300) =="
curl -s -u "$AUTH" "$BASE/merchants/$MERCHANT_ID/ledger" | "$PY" -m json.tool | head -40

echo "== 4. Settlement for yesterday..today =="
STL_ID=$(curl -s -u "$AUTH" -X POST "$BASE/settlements" \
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
curl -s -u "$AUTH" -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-clean.csv" | "$PY" -m json.tool

echo "== 6. Import the mismatch statement (fresh file, different amounts) =="
{
  echo "statement_ref,payment_ref,amount_paise,currency,value_date"
  echo "STMT-$RUN-9,PAY-$RUN-001,10000,INR,$TODAY"
  echo "STMT-$RUN-10,PAY-$RUN-002,24999,INR,$TODAY"
  echo "STMT-$RUN-11,PAY-$RUN-999,7000,INR,$TODAY"
} > /tmp/ledgerflow-statement-mismatch.csv
IMP_ID=$(curl -s -u "$AUTH" -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-mismatch.csv" \
  | "$PY" -c 'import sys,json; print(json.load(sys.stdin)["id"])')
echo "import: $IMP_ID"

echo "== 7. Exception queue =="
curl -s -u "$AUTH" "$BASE/reconciliation/exceptions" | "$PY" -m json.tool

echo "== 8. Re-import the same clean file (should replay, no duplicates) =="
curl -s -u "$AUTH" -X POST "$BASE/reconciliation/imports" \
  -F "file=@/tmp/ledgerflow-statement-clean.csv" | "$PY" -m json.tool

echo "Demo done. Resolve an exception with:"
echo "  curl -u operator:operator -X POST $BASE/reconciliation/exceptions/<EXCEPTION_ID>/resolve \\"
echo "    -H 'Content-Type: application/json' -d '{\"resolutionNotes\": \"Confirmed with merchant: 1 paise bank rounding, accepted.\"}'"
