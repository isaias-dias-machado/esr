#!/usr/bin/env bash
# ott — launch the OTT program by its bare name, the target of the `ott` alias.
#
# Purpose: hide the java classpath incantation behind one command, from any
#   directory and from any copy of this checkout (the location of THIS script
#   is the source of truth, so a copy deployed to /volume/tp2/ott inside the
#   CORE container works exactly like the checkout on the laptop).
#
# Usage (after `alias ott='<checkout>/ott/scripts/ott.sh'`):
#   ott <node_id> <scenario.yaml>       overlay node
#   ott roles <scenario.yaml>           machine-readable roles
#   ott server [...]                    streaming server
#   ott client [...]                    streaming client
#   ott                                 prints the full CLI help
#                                     (incl. every OTT_* environment variable)
#
# Environment:
#   CLASSPATH_FILE   where the dependency classpath is cached
#                    (default: <checkout>/target/ott-cp.txt — the same
#                    variable scripts/localhost-demo.sh honours, so both can
#                    share one cache file when set)
#
# The script never compiles: it requires an existing target/classes (build
# with `mvn package`) and only rebuilds the missing dependency-classpath
# file, because Maven may not exist on the deployment machine.

set -euo pipefail

OTT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
CLASSPATH_FILE="${CLASSPATH_FILE:-$OTT_DIR/target/ott-cp.txt}"

if [ ! -d "$OTT_DIR/target/classes" ]; then
    echo "ott: no build in $OTT_DIR/target/classes — build first: mvn -f $OTT_DIR/pom.xml package" >&2
    exit 1
fi
if [ ! -s "$CLASSPATH_FILE" ]; then
    if ! command -v mvn >/dev/null 2>&1; then
        echo "ott: $CLASSPATH_FILE is missing and there is no mvn to rebuild it —" \
             "run: mvn -f $OTT_DIR/pom.xml dependency:build-classpath -Dmdep.outputFile=$CLASSPATH_FILE" >&2
        exit 1
    fi
    echo "ott: writing the dependency classpath to $CLASSPATH_FILE"
    mvn -q -f "$OTT_DIR/pom.xml" dependency:build-classpath \
        -Dmdep.outputFile="$CLASSPATH_FILE"
fi

# Run from the checkout directory so relative paths (resorces/...) resolve.
(cd "$OTT_DIR" && exec java -cp "$OTT_DIR/target/classes:$(cat "$CLASSPATH_FILE")" dev.pl36.Main "$@")
