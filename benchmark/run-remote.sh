#!/usr/bin/env bash
# Benchmark of a validator service that is already running, e.g. a deployed one.
#
#   benchmark/run-remote.sh <base-url> [results-file] [clients...]
#   e.g. benchmark/run-remote.sh https://validator.example.org out.jsonl 1 8 16 32
#
# Unlike benchmark/run.sh it starts nothing: the pool size and the packages are those of the
# running service (read from /actuator/info), and startup time and heap are not measured. With
# benchmark/LoadTest.java it measures throughput and latency of
#   - single resources: POST /$validate with the US Core examples, at each number of clients;
#   - bundles: POST /$validate-bundle with a 745-entry synthetic bundle, at 1 client and at as
#     many clients as the service has engines.
# The numbers include the network between this machine and the service. Appends one JSON object
# per measurement to the results file. Requires JAVA_HOME (JDK 21 or later) and curl.
# Environment: BENCH_RESOURCES (folder with the single resources, default: the US Core examples).
set -euo pipefail
cd "$(dirname "$0")/.."

BASE=${1:?base URL of the service, e.g. https://validator.example.org}
BASE=${BASE%/}
RESULTS=${2:-benchmark/results-remote.jsonl}
shift
shift || true
CLIENTS=("$@")
[ ${#CLIENTS[@]} -eq 0 ] && CLIENTS=(1 8 16 32)

WARMUP=5
DURATION=20
RESOURCES=${BENCH_RESOURCES:-src/test/resources/fhir/us-core}
BUNDLE=src/test/resources/fhir/synthetic/Virginia_Abby_Donnelly_c43999c5-cc27-be58-cbac-51c6d6eb3e11.json
BUNDLE_ENTRIES=745
JAVA="$JAVA_HOME/bin/java"

INFO=$(curl -sS -m 30 "$BASE/actuator/info")
POOL=$(echo "$INFO" | grep -oE '"poolSize":[0-9]+' | grep -oE '[0-9]+')
echo "Service: $INFO"

load() { # url source concurrency -> JSON line
    "$JAVA" benchmark/LoadTest.java "$1" "$2" "$3" $WARMUP $DURATION
}

record() { # test json
    echo "{\"pool\": $POOL, \"test\": \"$1\", \"result\": $2}" | tee -a "$RESULTS"
}

# JIT warm-up, not recorded
"$JAVA" benchmark/LoadTest.java "$BASE/\$validate" "$RESOURCES" "$POOL" 0 30 >/dev/null

for C in "${CLIENTS[@]}"; do
    record resources "$(load "$BASE/\$validate" "$RESOURCES" "$C")"
done
for C in $(printf '%s\n' 1 "$POOL" | sort -nu); do
    record "bundle-$BUNDLE_ENTRIES" "$(load "$BASE/\$validate-bundle" "$BUNDLE" "$C")"
done
