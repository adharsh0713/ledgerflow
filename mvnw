#!/bin/sh
# LedgerFlow Maven wrapper shim.
#
# This repo has no Maven Wrapper jar (the sandbox is offline for Maven
# itself, and the wrapper distribution cannot be fetched here), so `mvnw`
# is a thin shim that delegates to the installed Maven. The documented
# fixture command therefore works verbatim:
#   ./mvnw -DskipTests exec:java -Dexec.args="fixtures --seed 42 --tenants 3 --payments 10000"
# On this machine Maven comes from ~/workspace/tools/env.sh (Maven 3.9.9);
# source that file first, or have `mvn` on PATH. On Windows use `mvn`
# directly with the same arguments.
if ! command -v mvn >/dev/null 2>&1; then
  if [ -f "$HOME/workspace/tools/env.sh" ]; then
    # shellcheck disable=SC1091
    . "$HOME/workspace/tools/env.sh"
  fi
fi
exec mvn "$@"
