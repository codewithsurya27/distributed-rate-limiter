#!/usr/bin/env bash
# Runs two gateway instances against one Redis and measures them.
#
#   1. Accuracy: one client sends 1,000 requests to each route, alternating between both instances.
#      The total allowed must equal the route's limit exactly, for every algorithm.
#   2. Throughput: 10,000 clients send 50,000 requests through the gateways, compared with
#      calling the upstream directly, which shows the gateway's own overhead.
#   3. The limiter alone: Redis decisions per second for each algorithm, with no HTTP.
#
# Needs: Java 21+, a Redis at localhost:6379 (docker compose up -d redis), and the jars:
#   ./gradlew :gateway:jar :loadtest:jar
set -euo pipefail
cd "$(dirname "$0")/.."

GATEWAY_JAR=gateway/build/libs/gateway.jar
LOAD_JAR=loadtest/build/libs/loadtest.jar
REQUESTS=${REQUESTS:-50000}
CONCURRENCY=${CONCURRENCY:-64}
PIDS=()

cleanup() {
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT

for jar in "$GATEWAY_JAR" "$LOAD_JAR"; do
  [[ -f $jar ]] || { echo "Missing $jar. Run: ./gradlew :gateway:jar :loadtest:jar"; exit 1; }
done

wait_for() {
  for _ in $(seq 1 50); do
    if curl -fs "$1" >/dev/null 2>&1; then return 0; fi
    sleep 0.2
  done
  echo "Timed out waiting for $1"; exit 1
}

# Windows and refill are stretched for the benchmark so the accuracy check cannot straddle a window edge or
# gain refilled tokens mid-run; the limits themselves are the ones in config/gateway.properties.
export GATEWAY_ROUTE_ORDERS_REFILL_PER_SECOND=0.001
export GATEWAY_ROUTE_REPORTS_WINDOW_MS=3600000
export GATEWAY_ROUTE_PUBLIC_WINDOW_MS=3600000
# A fresh key prefix per run, so counts left from an earlier run (they expire within the hour) don't carry over.
RUN=$(date +%s)
export GATEWAY_LIMITER_KEY_PREFIX="bench-$RUN:"

java -cp "$GATEWAY_JAR" dev.ratelimit.gateway.demo.EchoServer 9000 upstream >/dev/null 2>&1 & PIDS+=($!)
GATEWAY_SERVER_PORT=8081 GATEWAY_SERVER_INSTANCE_ID=gateway-1 \
  java -jar "$GATEWAY_JAR" config/gateway.properties >/tmp/gateway-1.log 2>&1 & PIDS+=($!)
GATEWAY_SERVER_PORT=8082 GATEWAY_SERVER_INSTANCE_ID=gateway-2 \
  java -jar "$GATEWAY_JAR" config/gateway.properties >/tmp/gateway-2.log 2>&1 & PIDS+=($!)

wait_for http://localhost:9000/
wait_for http://localhost:8081/_gateway/health
wait_for http://localhost:8082/_gateway/health
TARGETS=http://localhost:8081,http://localhost:8082

echo "== Accuracy: one client, 1,000 requests per route, split across both instances =="
for spec in "orders:/api/orders:20" "search:/api/search:100" "reports:/api/reports:10" "public:/anything:60"; do
  IFS=: read -r name path limit <<<"$spec"
  echo
  echo "-- $name ($path), limit $limit"
  java -jar "$LOAD_JAR" --mode accuracy --targets "$TARGETS" --path "$path" \
    --requests 1000 --concurrency 64 --keys 1 --key-prefix "acc-$RUN-$name-" --expect "$limit" \
    | grep -E "Statuses|Shared limit"
done

echo
echo "== Baseline: upstream called directly (no gateway) =="
java -jar "$LOAD_JAR" --mode throughput --targets http://localhost:9000 --path /api/search \
  --requests "$REQUESTS" --concurrency "$CONCURRENCY" --keys 10000 --key-prefix "base-$RUN-"

echo
echo "== Throughput: 10,000 clients through both gateway instances (sliding window log, Redis) =="
java -jar "$LOAD_JAR" --mode throughput --targets "$TARGETS" --path /api/search \
  --requests "$REQUESTS" --concurrency "$CONCURRENCY" --keys 10000 --key-prefix "tp-$RUN-"

echo
echo "== Limiter latency reported by gateway-1 (Prometheus histogram) =="
curl -s http://localhost:8081/_gateway/metrics | grep -E 'gateway_limiter_duration_seconds_(sum|count)\{route="search"\}'

echo
echo "== Limiter alone (no HTTP): Redis decisions per algorithm, 32 threads =="
java -cp "$LOAD_JAR" dev.ratelimit.loadtest.LimiterBenchmark localhost 6379 100000 32
