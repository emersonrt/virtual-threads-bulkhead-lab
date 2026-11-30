#!/usr/bin/env bash
# Builds results/<dir>/summary.md from the k6 summaries and the per-second metrics.
# Usage: scripts/summarize.sh <results dir name, e.g. sustained or sustained-retries>
#
# Wasted work = 2xx responses the server sent − ok responses the client received in time.
# It is the work done for clients that had already given up (timed out), plus, with retries,
# duplicates of the same action.
set -euo pipefail
cd "$(dirname "$0")/.."

DIR=results/${1:?usage: scripts/summarize.sh <results dir>}
OUT=$DIR/summary.md

{
  echo "| Variant | Create ok/s | Create p99 (ms) | Create rejected | Create failed | Read ok/s | Read p99 (ms) | Read rejected | Read failed | Wasted work | Requests per action | Not sent (k6) | Peak heap (MB) | Peak in-flight | OOM |"
  echo "|---|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|--:|---|"
  for variant in platform virtual virtual-filter virtual-executor virtual-executor-unbounded virtual-filter-unbounded virtual-bulkhead; do
    json=$DIR/$variant.json
    [[ -f $json ]] || continue
    read -r peak_heap peak_inflight < <(awk -F, 'NR > 1 {
        if ($2 != "" && $2 + 0 > h + 0) h = $2   # "+ 0": compare as numbers, not text
        if ($4 != "" && $4 + 0 > f + 0) f = $4
      } END { printf "%d %d\n", h, f }' "$DIR/$variant-metrics.csv")
    server_ok=$(cat "$DIR/$variant-server-ok.txt" 2> /dev/null || true)
    jq -r --arg v "$variant" --arg heap "$peak_heap" --arg inflight "$peak_inflight" --arg server "$server_ok" \
      --arg oom "$(cat "$DIR/$variant-oom.txt" 2> /dev/null || echo "?")" '
      def e(name): .endpoints[] | select(.endpoint == name);
      def pct: if . == 0 then "0%" else ((. * 10 | round) / 10 | tostring) + "%" end;
      def oks: ([.endpoints[] | .total * .ok_pct / 100] | add | round);
      (if $server == "" then "n/a"
       else (($server | tonumber) - oks) as $w | (if $w < 0 then 0 else $w end | tostring) end) as $wasted
      | "| \($v) | \(e("create").ok_per_s | round) | \(e("create").p99_ms | round) | \(e("create").rejected_pct | pct) | \(e("create").failed_pct | pct) | \(e("read").ok_per_s | round) | \(e("read").p99_ms | round) | \(e("read").rejected_pct | pct) | \(e("read").failed_pct | pct) | \($wasted) | \(.requests_per_action * 100 | round / 100) | \(.dropped_iterations) | \($heap) | \($inflight) | \($oom) |"
    ' "$json"
  done
} > "$OUT"

echo
cat "$OUT"
