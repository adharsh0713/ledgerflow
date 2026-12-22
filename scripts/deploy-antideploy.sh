#!/bin/bash
# LedgerFlow deploy to Antideploy (manual CD only — see docs/CI_CD.md).
#
# Contract verified 2026-12-14 against the machine-readable API doc
# at https://antideploy.com/api/v1 :
#   POST /api/v1/deploy?applicationId=<id>
#     Authorization: Bearer <credential>
#     multipart/form-data, field "archive" = tar(.gz) of project tree
#     202 -> {taskId, watch, ...}; 200 -> {status:"unchanged"}
#   GET  /api/v1/deployments/{taskId}  (same auth)
#     poll until status is "succeeded" or "failed"
# A project key (ad_..., scoped to this one application) is the right
# credential for CI; an account token (adu_...) also works but is
# broader. The key comes from the ANTIDEPLOY_PROJECT_KEY environment
# variable (GitHub secret in CI) and is never printed.
#
# Usage:
#   ANTIDEPLOY_PROJECT_KEY=... bash scripts/deploy-antideploy.sh
#   DRY_RUN=1 bash scripts/deploy-antideploy.sh
#     Builds the tarball and prints the request shape (key redacted)
#     without sending anything. No key needed for a dry run.
#
# Optional env: ANTIDEPLOY_APP_ID (default: .antideploy.json),
# DEPLOY_TIMEOUT_SECONDS (default 900), HEALTH_URL,
# HEALTH_TIMEOUT_SECONDS (default 120).
set -euo pipefail
cd "$(dirname "$0")/.."

DRY_RUN="${DRY_RUN:-0}"
DEPLOY_TIMEOUT_SECONDS="${DEPLOY_TIMEOUT_SECONDS:-900}"
HEALTH_URL="${HEALTH_URL:-https://ledgerflow.antideploy.app/actuator/health}"
HEALTH_TIMEOUT_SECONDS="${HEALTH_TIMEOUT_SECONDS:-120}"
API_BASE="https://antideploy.com/api/v1"

APP_ID="${ANTIDEPLOY_APP_ID:-}"
if [ -z "$APP_ID" ] && [ -f .antideploy.json ]; then
    APP_ID="$(python3 -c 'import json;print(json.load(open(".antideploy.json"))["applicationId"])')"
fi
if [ -z "$APP_ID" ]; then
    echo "ERROR: no applicationId (set ANTIDEPLOY_APP_ID or commit .antideploy.json)" >&2
    exit 1
fi

# --- Build the archive -------------------------------------------------
ARCHIVE="$(mktemp -t ledgerflow-deploy-XXXXXX.tar.gz)"
trap 'rm -f "$ARCHIVE"' EXIT
tar czf "$ARCHIVE" \
    --exclude=.git \
    --exclude=target \
    --exclude=node_modules \
    --exclude=.env \
    --exclude='*.log' \
    .
SIZE_BYTES="$(stat -c%s "$ARCHIVE" 2>/dev/null || stat -f%z "$ARCHIVE")"
echo "Archive: $SIZE_BYTES bytes (Antideploy per-push limit is 28 MB)"
if [ "$SIZE_BYTES" -gt 29360128 ]; then
    echo "ERROR: archive exceeds the 28 MB per-push limit" >&2
    exit 1
fi

if [ "$DRY_RUN" = "1" ]; then
    echo "DRY RUN — nothing sent. Request would be:"
    echo "  POST $API_BASE/deploy?applicationId=$APP_ID"
    echo "  Authorization: Bearer <redacted ANTIDEPLOY_PROJECT_KEY>"
    echo "  multipart/form-data field: archive=@<tarball, $SIZE_BYTES bytes>"
    echo "  then poll GET $API_BASE/deployments/<taskId> until succeeded/failed"
    echo "  then health-check $HEALTH_URL (retry up to ${HEALTH_TIMEOUT_SECONDS}s)"
    echo "Archive contents (first 20):"
    tar tzf "$ARCHIVE" | sed -n '1,20p'
    exit 0
fi

if [ -z "${ANTIDEPLOY_PROJECT_KEY:-}" ]; then
    echo "ERROR: ANTIDEPLOY_PROJECT_KEY is not set (GitHub secret in CI; see docs/CI_CD.md)" >&2
    exit 1
fi

# --- Submit ------------------------------------------------------------
RESPONSE="$(mktemp -t ledgerflow-deploy-resp-XXXXXX.json)"
trap 'rm -f "$ARCHIVE" "$RESPONSE"' EXIT
HTTP_CODE="$(curl -sS -o "$RESPONSE" -w '%{http_code}' -X POST \
    "$API_BASE/deploy?applicationId=$APP_ID" \
    -H "Authorization: Bearer $ANTIDEPLOY_PROJECT_KEY" \
    -F "archive=@$ARCHIVE")"
echo "Deploy POST -> HTTP $HTTP_CODE"

json_get() { python3 -c "import json,sys;d=json.load(open(sys.argv[1]));print(d.get(sys.argv[2],''))" "$RESPONSE" "$1"; }

if [ "$HTTP_CODE" = "200" ]; then
    echo "Antideploy reports content unchanged; nothing built. Health-checking anyway."
elif [ "$HTTP_CODE" = "202" ]; then
    TASK_ID="$(json_get taskId)"
    if [ -z "$TASK_ID" ]; then
        echo "ERROR: 202 without taskId; response body:" >&2
        cat "$RESPONSE" >&2
        exit 1
    fi
    echo "Queued as task $TASK_ID; polling every 10s (timeout ${DEPLOY_TIMEOUT_SECONDS}s)..."
    DEADLINE=$(( $(date +%s) + DEPLOY_TIMEOUT_SECONDS ))
    while :; do
        curl -fsS -o "$RESPONSE" \
            "$API_BASE/deployments/$TASK_ID" \
            -H "Authorization: Bearer $ANTIDEPLOY_PROJECT_KEY"
        STATUS="$(json_get status)"
        echo "  status: ${STATUS:-unknown}"
        case "$STATUS" in
            succeeded)
                json_get summary || true
                break
                ;;
            failed)
                echo "DEPLOY FAILED. error=$(json_get error) failedStep=$(json_get failedStep)" >&2
                echo "Full status response:" >&2
                cat "$RESPONSE" >&2
                exit 1
                ;;
        esac
        if [ "$(date +%s)" -ge "$DEADLINE" ]; then
            echo "ERROR: deploy still '$STATUS' after ${DEPLOY_TIMEOUT_SECONDS}s; check the Antideploy dashboard" >&2
            exit 1
        fi
        sleep 10
    done
else
    echo "ERROR: deploy POST failed with HTTP $HTTP_CODE; response body:" >&2
    cat "$RESPONSE" >&2
    echo "409=deploy already in progress, 401=bad/revoked key, 402=plan limit (do not retry), 429=rate limited." >&2
    exit 1
fi

# --- Health check (cold-start tolerant) --------------------------------
echo "Health-checking $HEALTH_URL (retry up to ${HEALTH_TIMEOUT_SECONDS}s for cold start)..."
DEADLINE=$(( $(date +%s) + HEALTH_TIMEOUT_SECONDS ))
while :; do
    BODY="$(curl -fsS --max-time 30 "$HEALTH_URL" 2>/dev/null || true)"
    if printf '%s' "$BODY" | grep -q '"status":"UP"'; then
        echo "Health OK: $BODY"
        exit 0
    fi
    if [ "$(date +%s)" -ge "$DEADLINE" ]; then
        echo "ERROR: health check did not return UP within ${HEALTH_TIMEOUT_SECONDS}s (last body: ${BODY:-<none>})" >&2
        exit 1
    fi
    sleep 10
done
