#!/usr/bin/env bash
# Runs one k6 scenario against each variant and writes results/<scenario>/summary.md.
#
# Usage:
#   scripts/benchmark.sh <scenario> [variant ...]
#   scripts/benchmark.sh slow-provider
#   scripts/benchmark.sh capacity platform virtual-bulkhead
#   CREATE_RATE=600 SLOW_MS=2000 scripts/benchmark.sh slow-provider     # scenario knobs pass through
#   RETRIES=2 RESULTS_SUFFIX=-retries scripts/benchmark.sh sustained     # client retries, separate results folder
#
# Each variant starts from a clean state: fresh app container, table recreated and seeded,
# provider mock reset, and 60 s of unmeasured warm-up so the JIT has compiled the hot path.
#
# Requires: Docker (k6 runs in a container), curl, jq.
set -euo pipefail
cd "$(dirname "$0")/.."

SCENARIO=${1:?usage: scripts/benchmark.sh <smoke|burst|sustained|cpu-overload|slow-provider> [variant ...]}
shift
VARIANTS=("$@")
[[ ${#VARIANTS[@]} -eq 0 ]] && VARIANTS=(platform virtual virtual-executor virtual-bulkhead)

OUT=results/$SCENARIO${RESULTS_SUFFIX:-}
NETWORK=payments-lab_default
ACTUATOR=http://localhost:9091/actuator
K6_IMAGE=${K6_IMAGE:-grafana/k6:latest}

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

k6() { # $1 scenario file, rest: extra k6 args
  local script=$1; shift
  # root inside the container: Docker Desktop maps the files it writes back to your user
  docker run --rm --network "$NETWORK" --user root \
    -v "$PWD/k6:/k6:ro" -v "$PWD/$OUT:/results" -w /results \
    -e BASE_URL=http://app:8080 -e PROVIDER_ADMIN_URL=http://payment-provider:8080/__admin \
    -e CREATE_RATE -e READ_RATE -e SLOW_MS -e SPIKE_RATE -e PROVIDER_MS -e RETRIES -e DURATION -e SUMMARY_FILE \
    "$K6_IMAGE" run --quiet "$@" "/k6/scenarios/$script.js"
}

metric() { # $1 metric name, $2 optional tag filter -> value or empty
  curl -sf --max-time 1 "$ACTUATOR/metrics/$1${2:+?tag=$2}" | jq -r '.measurements[0].value' 2>/dev/null || true
}

server_ok() { # 2xx responses the app sent (counted by Spring's HTTP server observation)
  metric http.server.requests outcome:SUCCESS
}

collect_metrics() { # one row per second while the load runs
  local file=$1 start=$SECONDS
  echo "second,heap_used_mb,cpu_pct,inbound_in_flight,provider_in_flight,db_pending" > "$file"
  while true; do
    local heap cpu inbound provider pending
    heap=$(metric jvm.memory.used area:heap)
    cpu=$(metric process.cpu.usage)
    inbound=$(metric lab.concurrency.in_flight limiter:inbound)
    provider=$(metric lab.provider.in_flight)
    pending=$(metric hikaricp.connections.pending)
    printf '%s,%s,%s,%s,%s,%s\n' $((SECONDS - start)) \
      "$(awk -v v="$heap" 'BEGIN { if (v != "") printf "%.0f", v / 1048576 }')" \
      "$(awk -v v="$cpu" 'BEGIN { if (v != "") printf "%.0f", v * 100 }')" \
      "$inbound" "$provider" "$pending" >> "$file"
    sleep 1
  done
}

mkdir -p "$OUT"
log "Building the app image and starting Postgres + provider mock"
docker compose build -q app-platform
docker compose up -d --wait postgres payment-provider > /dev/null

for variant in "${VARIANTS[@]}"; do
  service=app-$variant
  log "=== $SCENARIO × $variant ==="

  docker compose --profile app rm -sf $(docker compose --profile app config --services | grep "^app-") > /dev/null 2>&1 || true
  curl -sf -X POST http://localhost:8089/__admin/mappings/reset > /dev/null
  docker compose up -d "$service" > /dev/null 2>&1
  container=$(docker compose ps -aq "$service")

  log "Waiting for health"
  for _ in $(seq 90); do curl -sf "$ACTUATOR/health" > /dev/null && break; sleep 1; done

  log "Warm-up: 60 s ramp to 300 + 300 req/s, not measured"
  SUMMARY_FILE= k6 warmup > /dev/null || true

  log "Measuring"
  ok_before=$(server_ok)
  collect_metrics "$OUT/$variant-metrics.csv" &
  collector=$!
  SUMMARY_FILE=$variant.json k6 "$SCENARIO" | tee "$OUT/$variant.txt" || true
  kill "$collector" 2> /dev/null || true

  # Requests still queued when k6 stops keep running server-side: wait for them before counting.
  for _ in $(seq 60); do
    [[ $(metric lab.concurrency.in_flight limiter:inbound) == "0.0" ]] && break
    sleep 1
  done
  ok_after=$(server_ok)
  awk -v a="$ok_after" -v b="$ok_before" 'BEGIN { if (a != "" && b != "") printf "%d\n", a - b }' > "$OUT/$variant-server-ok.txt"

  oom=no
  if docker logs "$container" 2>&1 | grep -q 'java.lang.OutOfMemoryError'; then oom=yes; fi
  echo "$oom" > "$OUT/$variant-oom.txt"
  log "OutOfMemoryError: $oom"

  docker compose rm -sf "$service" > /dev/null 2>&1 || true
done

scripts/summarize.sh "$SCENARIO${RESULTS_SUFFIX:-}"
