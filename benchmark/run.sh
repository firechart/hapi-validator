#!/usr/bin/env bash
# Benchmark of the validator service for several engine pool sizes.
#
#   ./mvnw package -DskipTests
#   benchmark/run.sh [results-file] [pool sizes...]      e.g. benchmark/run.sh out.jsonl 1 2 4 8
#
# For every pool size it starts the service, records the startup time and the heap in use
# after a full GC, and then measures throughput and latency with benchmark/LoadTest.java:
#   - single resources: POST /$validate with the US Core examples, at 1, N and 2N clients;
#   - bundles: POST /$validate-bundle with a 745-entry synthetic bundle, at 1 and N clients.
# Terminology validation is off (no terminology server configured). Appends one JSON object
# per measurement to the results file. Requires JAVA_HOME (JDK 25) and curl.
# Environment: BENCH_HEAP (default 24g), BENCH_JAVA_OPTS (extra JVM options for the service),
# BENCH_APP_OPTS (extra application arguments, e.g. --validator.cloneEngines=true).
# BENCH_RESOURCES (folder with the single resources, default: the US Core examples).
set -euo pipefail
cd "$(dirname "$0")/.."

RESULTS=${1:-benchmark/results.jsonl}
shift || true
POOLS=("$@")
[ ${#POOLS[@]} -eq 0 ] && POOLS=(1 2 4 8)

PORT=18080
BASE=http://localhost:$PORT
HEAP=${BENCH_HEAP:-24g}
WARMUP=5
DURATION=20
RESOURCES=${BENCH_RESOURCES:-src/test/resources/fhir/us-core}
BUNDLE=src/test/resources/fhir/synthetic/Virginia_Abby_Donnelly_c43999c5-cc27-be58-cbac-51c6d6eb3e11.json
BUNDLE_ENTRIES=745
JAVA="$JAVA_HOME/bin/java"
JCMD="$JAVA_HOME/bin/jcmd"
# The repackaged JAR has a fixed timestamp (reproducible build), so the newest build is found by
# the original JAR that Spring Boot keeps next to it.
JAR=$(ls -t target/validator-service-*.jar.original | head -1)
JAR=${JAR%.original}
echo "JAR: $JAR"

heap_used_mb() { # heap in use after a full GC, in MB
    "$JCMD" "$1" GC.run >/dev/null
    sleep 2
    "$JCMD" "$1" GC.heap_info | grep -oE "used [0-9]+K" | head -1 | awk '{printf "%d", $2/1024}'
}

load() { # url source concurrency -> JSON line
    "$JAVA" benchmark/LoadTest.java "$1" "$2" "$3" $WARMUP $DURATION
}

record() { # pool test json
    echo "{\"pool\": $1, \"test\": \"$2\", \"result\": $3}" | tee -a "$RESULTS"
}

for N in "${POOLS[@]}"; do
    echo "=== pool size $N ==="
    if curl -s -o /dev/null $BASE/metadata; then
        echo "port $PORT is already in use, stop the process that listens on it"
        exit 1
    fi
    START=$(date +%s)
    "$JAVA" -Xmx$HEAP ${BENCH_JAVA_OPTS:-} -jar "$JAR" --server.port=$PORT --validator.poolSize=$N --otel.sdk.disabled=true ${BENCH_APP_OPTS:-} \
        >"benchmark/server-$N.log" 2>&1 &
    SERVER=$!
    trap 'kill $SERVER 2>/dev/null || true' EXIT
    until [ "$(curl -s -o /dev/null -w '%{http_code}' $BASE/metadata)" = "200" ]; do
        kill -0 $SERVER 2>/dev/null || { echo "server exited, see benchmark/server-$N.log"; exit 1; }
        sleep 1
    done
    STARTUP=$(($(date +%s) - START))
    PID=$("$JCMD" -l | grep "validator-service" | awk '{print $1}' | head -1)
    record "$N" startup "{\"startup_s\": $STARTUP, \"heap_used_mb\": $(heap_used_mb "$PID")}"

    # JIT warm-up, not recorded
    "$JAVA" benchmark/LoadTest.java "$BASE/\$validate" $RESOURCES "$N" 0 30 >/dev/null

    for C in $(printf '%s\n' 1 "$N" $((2 * N)) | sort -nu); do
        record "$N" resources "$(load "$BASE/\$validate" $RESOURCES "$C")"
    done
    for C in $(printf '%s\n' 1 "$N" | sort -nu); do
        record "$N" "bundle-$BUNDLE_ENTRIES" "$(load "$BASE/\$validate-bundle" $BUNDLE "$C")"
    done
    record "$N" after-load "{\"heap_used_mb\": $(heap_used_mb "$PID")}"

    kill $SERVER
    wait $SERVER 2>/dev/null || true
    trap - EXIT
    sleep 3
done
