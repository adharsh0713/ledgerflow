#!/bin/bash
# LedgerFlow secret scan (Phase 5).
#
# Usage: bash scripts/secret-scan.sh [--history]
#   --history  scan the full git history as well (slower; do it on
#              every dependency/credential change and monthly).
#
# Uses gitleaks when installed (https://github.com/gitleaks/gitleaks,
# Phase 5 used 8.24.2). When gitleaks is absent, falls back to a grep
# for the known dangerous patterns — a fallback, not a substitute:
# it cannot catch entropy-based findings the way gitleaks can.
# Exit code is non-zero on any finding not covered by
# .gitleaksignore.
set -euo pipefail
cd "$(dirname "$0")/.."

if command -v gitleaks >/dev/null 2>&1; then
    if [ "${1:-}" = "--history" ]; then
        gitleaks detect --no-git --source . --verbose
        gitleaks git . --verbose
    else
        gitleaks detect --no-git --source . --verbose
    fi
    exit 0
fi

echo "gitleaks not installed; running grep fallback (see scripts/secret-scan.sh)."
# Known dangerous patterns. Deliberately NOT matching the demo
# credential `operator:operator` — that is an accepted finding in
# .gitleaksignore with an expiry (EX-2); the grep below would only
# re-report what is already recorded.
PATTERNS='(sk_(live|test)_[A-Za-z0-9]{16,}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{36}|-----BEGIN (RSA |EC |OPENSSH |PGP )?PRIVATE KEY-----|xox[baprs]-[A-Za-z0-9-]+|AIza[0-9A-Za-z_-]{35})'
if grep -rInE --exclude-dir=.git --exclude-dir=target --exclude-dir=node_modules \
        --exclude=secret-scan.sh "$PATTERNS" . ; then
    echo "SECRET SCAN FAILED: pattern match above."
    exit 1
fi
echo "grep fallback: no matches."
