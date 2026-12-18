#!/usr/bin/env bash
# Benchmark of the Docker image of the validator service for several engine pool sizes.
#
#   benchmark/run-docker.sh [results-file] [pool sizes...]    e.g. benchmark/run-docker.sh out.jsonl 1 4 8
#
# The same measurements as benchmark/run.sh, with the service in a container instead of a local
# JAR, so that neither a build nor JDK 25 is needed. For every pool size it starts a container,
# records the startup time and the memory of the container, and then measures throughput and
# latency with benchmark/LoadTest.java:
#   - single resources: POST /$validate with the US Core examples, at 1, N and 2N clients;
#   - bundles: POST /$validate-bundle with a 745-entry synthetic bundle, at 1 and N clients.
#     With BENCH_BUNDLE=same the bundle is made of the single resources instead (with
#     benchmark/MakeBundle.java), so that the two ways of sending the same resources compare.
# Terminology validation is off (no terminology server configured). Appends one JSON object
# per measurement to the results file. The FHIR packages are kept in the volume
# validator-bench-packages; the first start ever downloads them, so its startup time is not
# comparable. Requires Docker, curl and JAVA_HOME (JDK 21 or later, for the load generator).
# Environment: BENCH_IMAGE (default ghcr.io/firechart/hapi-validator:latest), BENCH_HEAP
# (default 4g), BENCH_PORT (default 18090), BENCH_RESOURCES (folder with the single resources,
# default: the US Core examples), BENCH_BUNDLE (see above).
set -euo pipefail
cd "$(dirname "$0")/.."

RESULTS=${1:-benchmark/results-docker.jsonl}
shift || true
POOLS=("$@")
[ ${#POOLS[@]} -eq 0 ] && POOLS=(1 4 8)

IMAGE=${BENCH_IMAGE:-ghcr.io/firechart/hapi-validator:latest}
PORT=${BENCH_PORT:-18090}
BASE=http://localhost:$PORT
HEAP=${BENCH_HEAP:-4g}
NAME=validator-bench
WARMUP=5
DURATION=20
RESOURCES=${BENCH_RESOURCES:-src/test/resources/fhir/us-core}
BUNDLE=src/test/resources/fhir/synthetic/Virginia_Abby_Donnelly_c43999c5-cc27-be58-cbac-51c6d6eb3e11.json
BUNDLE_ENTRIES=745
JAVA="$JAVA_HOME/bin/java"
if [ "${BENCH_BUNDLE:-}" = "same" ]; then
    BUNDLE=target/benchmark/bundle-of-single-resources.json
    BUNDLE_ENTRIES=$("$JAVA" benchmark/MakeBundle.java $RESOURCES $BUNDLE)
fi

memory_mb() { # memory of the container as Docker reports it, in MB
    docker stats --no-stream --format '{{.MemUsage}}' $NAME | awk '{
        v = $1; n = v; gsub(/[A-Za-z]/, "", n)
        if (v ~ /GiB/) n *= 1024; else if (v ~ /KiB/) n /= 1024
        printf "%d", n }'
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
        echo "port $PORT is already in use, set BENCH_PORT to a free one"
        exit 1
    fi
    START=$(date +%s)
    MSYS_NO_PATHCONV=1 docker run -d --name $NAME -p 127.0.0.1:$PORT:8080 \
        -e JAVA_TOOL_OPTIONS=-Xmx$HEAP -e VALIDATOR_POOLSIZE=$N -e OTEL_SDK_DISABLED=true \
        -v validator-bench-packages:/home/validator/.fhir/packages "$IMAGE" >/dev/null
    trap 'docker rm -f $NAME >/dev/null 2>&1 || true' EXIT
    until [ "$(curl -s -o /dev/null -w '%{http_code}' $BASE/metadata)" = "200" ]; do
        [ "$(docker inspect -f '{{.State.Running}}' $NAME)" = "true" ] || { docker logs --tail 50 $NAME; exit 1; }
        sleep 1
    done
    STARTUP=$(($(date +%s) - START))
    record "$N" startup "{\"startup_s\": $STARTUP, \"container_memory_mb\": $(memory_mb)}"

    # JIT warm-up, not recorded
    "$JAVA" benchmark/LoadTest.java "$BASE/\$validate" $RESOURCES "$N" 0 30 >/dev/null

    for C in $(printf '%s\n' 1 "$N" $((2 * N)) | sort -nu); do
        record "$N" resources "$(load "$BASE/\$validate" $RESOURCES "$C")"
    done
    for C in $(printf '%s\n' 1 "$N" | sort -nu); do
        record "$N" "bundle-$BUNDLE_ENTRIES" "$(load "$BASE/\$validate-bundle" $BUNDLE "$C")"
    done
    record "$N" after-load "{\"container_memory_mb\": $(memory_mb)}"

    docker rm -f $NAME >/dev/null
    trap - EXIT
    sleep 3
done
