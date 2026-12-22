#!/usr/bin/env python3
"""Generate a CycloneDX 1.5 SBOM for LedgerFlow from `mvn dependency:tree`.

Usage:
  mvn -o -Dmaven.repo.local=$HOME/.m2/repository \
      org.apache.maven.plugins:maven-dependency-plugin:3.6.1:tree \
      -DoutputFile=/tmp/dep-tree.txt
  python3 scripts/generate-sbom.py /tmp/dep-tree.txt sbom/ledgerflow-1.0.0.cdx.json

The tree is the source of truth: every component in it (including test
scope) lands in the SBOM with a Package URL, scope, and the license
names read from the artifact's POM in the local Maven repository
(when the POM is present; otherwise the license is left unknown rather
than guessed). The SBOM is regenerated on every dependency change and
on every scheduled re-scan (see docs/SUPPLY_CHAIN.md).
"""
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def licenses_for(group, artifact, version):
    pom = os.path.expanduser(
        f"~/.m2/repository/{group.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.pom")
    if not os.path.exists(pom):
        return []
    try:
        root = ET.parse(pom).getroot()
        out = []
        for lic in root.findall(".//m:licenses/m:license/m:name", NS):
            if lic.text:
                out.append({"license": {"name": lic.text.strip()}})
        return out
    except Exception:
        return []


def main(tree_path, out_path):
    tree = open(tree_path).read()
    seen = {}
    for m in re.finditer(
            r"([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+):jar:([0-9A-Za-z_.\-]+):([a-z]+)", tree):
        g, a, v, scope = m.groups()
        seen[f"{g}:{a}"] = (v, scope)
    components = []
    for name in sorted(seen):
        version, scope = seen[name]
        group, artifact = name.split(":", 1)
        components.append({
            "type": "library",
            "bom-ref": f"pkg:maven/{group}/{artifact}@{version}",
            "group": group,
            "name": artifact,
            "version": version,
            "scope": "required" if scope in ("compile", "runtime") else "optional",
            "purl": f"pkg:maven/{group}/{artifact}@{version}",
            "licenses": licenses_for(group, artifact, version),
            "properties": [{"name": "maven:scope", "value": scope}],
        })
    sbom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "serialNumber": "urn:uuid:ledgerflow-1.0.0",
        "version": 1,
        "metadata": {
            "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
            "tools": [{"vendor": "LedgerFlow", "name": "generate-sbom.py",
                       "version": "1"}],
            "component": {
                "type": "application",
                "bom-ref": "pkg:maven/com.ledgerflow/ledgerflow@1.0.0",
                "group": "com.ledgerflow",
                "name": "ledgerflow",
                "version": "1.0.0",
            },
            "authors": [{"name": "LedgerFlow fix program (Phase 5)"}],
        },
        "components": components,
    }
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "w") as f:
        json.dump(sbom, f, indent=2)
        f.write("\n")
    print(f"{len(components)} components -> {out_path}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
