#!/usr/bin/env bash
# Check each dashboard query against the running drill's Prometheus.
set -euo pipefail

directory=$(cd "$(dirname "$0")" && pwd)
prometheus=${1:-http://127.0.0.1:55016}
output=${2:-}
dashboard=$directory/grafana/dashboards/trustscf.json
targets=$(jq -ce '[.. | objects | select(has("targets"))
  | .title as $panel | .targets[] | select(.expr != null) | {panel: $panel, expr}] | select(length > 0)' "$dashboard")
if [[ -n $output ]]; then
  mkdir -p "$output"
fi
checked=0
while IFS= read -r target; do
  title=$(jq -r '.panel' <<< "$target")
  expression=$(jq -r '.expr' <<< "$target")
  response=$(curl --noproxy '*' -fsS --max-time 10 -G "$prometheus/api/v1/query" --data-urlencode "query=$expression")
  if ! jq -e '.status == "success" and (.data.result | length > 0 and
      any(.[]; .value[1] | tonumber? | isfinite))' <<< "$response" > /dev/null; then
    printf 'Panel has no finite data: %s\n' "$title" >&2
    exit 1
  fi
  ((checked += 1))
  if [[ -n $output ]]; then
    jq -n --argjson target "$target" --argjson response "$response" \
      '$target + {response: $response}' > "$output/panel-$checked.json"
  fi
done < <(jq -c '.[]' <<< "$targets")
printf 'PASS %s dashboard queries returned data\n' "$checked"
