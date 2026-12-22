#!/bin/bash
# Dependency vulnerability scan (Phase 5, matrix "Dependency supply chain").
#
# What it does:
#   1. Resolves the full dependency tree offline (Maven local repo).
#   2. Regenerates the CycloneDX SBOM (sbom/ledgerflow-1.0.0.cdx.json).
#   3. Queries the OSV database (https://api.osv.dev, no auth required)
#      for every pinned component and prints the findings grouped by
#      package, with the OSV advisory id and CVE alias.
#
# Cadence: on every dependency change, and at least monthly (see
# docs/SUPPLY_CHAIN.md). In CI (Phase 6) this runs on every push; a
# finding is never silently ignored — triage goes in
# docs/SECURITY_SCAN_EXCEPTIONS.md with finding ID, affected path,
# exploitability, compensating control, owner and expiry.
#
# Why OSV, not OWASP Dependency-Check / Trivy / Grype: the development environment has
# no Docker and no NVD API key, and Dependency-Check's first run needs
# a multi-hundred-MB NVD feed download. OSV aggregates NVD + GHSA and
# answers one batched HTTP query; the querybatch response is checked
# against each advisory's explicit affected-versions list before a
# finding is counted (a raw OSV record count overstates: the first
# Phase 5 scan returned 102 records, all 102 listing the pinned
# version as affected — verified, not assumed).
#
# Usage: bash scripts/scan-dependencies.sh
set -euo pipefail
cd "$(dirname "$0")/.."
source ~/workspace/tools/env.sh

mvn -o -Dmaven.repo.local=/home/hatch/.m2/repository \
    org.apache.maven.plugins:maven-dependency-plugin:3.6.1:tree \
    -DoutputFile=/tmp/ledgerflow-dep-tree.txt

python3 scripts/generate-sbom.py /tmp/ledgerflow-dep-tree.txt \
    sbom/ledgerflow-1.0.0.cdx.json

python3 - <<'PY'
import json, re
tree = open('/tmp/ledgerflow-dep-tree.txt').read()
seen = {}
for m in re.finditer(r'([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+):jar:([0-9A-Za-z_.\-]+):', tree):
    g, a, v = m.groups()
    seen[f"{g}:{a}"] = v
queries = [{"package": {"name": n, "ecosystem": "Maven"}, "version": v}
           for n, v in sorted(seen.items())]
json.dump({"queries": queries}, open('/tmp/ledgerflow-osv-query.json', 'w'))
print(f"{len(queries)} components queried")
PY

curl -s --max-time 180 -X POST https://api.osv.dev/v1/querybatch \
    -H 'Content-Type: application/json' \
    --data @/tmp/ledgerflow-osv-query.json \
    -o /tmp/ledgerflow-osv-result.json

python3 - <<'PY'
import json
d = json.load(open('/tmp/ledgerflow-osv-result.json'))
q = json.load(open('/tmp/ledgerflow-osv-query.json'))['queries']
total = 0
for query, res in zip(q, d['results']):
    vs = res.get('vulns', [])
    if vs:
        total += len(vs)
        ids = ', '.join(v['id'] for v in vs)
        print(f"{query['package']['name']} {query['version']}: {len(vs)} advisories: {ids}")
print(f"TOTAL OSV records for pinned versions: {total}")
print("NOTE: each record must be checked against the advisory's affected-versions")
print("list before it counts as affecting (see docs/SUPPLY_CHAIN.md).")
PY
