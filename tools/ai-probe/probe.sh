#!/usr/bin/env bash
# T201: measure connectivity and latency from this host to the model vendors (ADR-0007).
#
#   tools/ai-probe/probe.sh [--rounds 5] [--env-file /opt/trustscf/deploy/.env]
#
# Without keys it only measures TCP/TLS/first byte against the API hosts (an unauthenticated
# request answered 401 still proves the path works). With TRUSTSCF_DASHSCOPE_API_KEY and/or
# TRUSTSCF_ANTHROPIC_API_KEY in the environment (or in --env-file) it also times a tiny chat call
# (8 output tokens) and, for DashScope, a one-line embedding. Keys are passed to curl on stdin,
# never on the command line, and are never printed. Needs only bash, curl and awk.
set -euo pipefail

ROUNDS=5
ENV_FILE=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --rounds) ROUNDS="$2"; shift 2 ;;
    --env-file) ENV_FILE="$2"; shift 2 ;;
    -h|--help) sed -n '2,11p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
[[ "$ROUNDS" =~ ^[1-9][0-9]*$ ]] || { echo "--rounds must be a positive integer" >&2; exit 2; }

# Read only the two key lines from the env file; do not source it.
env_value() {
  local name="$1" value="${!1:-}"
  if [[ -z "$value" && -n "$ENV_FILE" && -r "$ENV_FILE" ]]; then
    value="$(grep -E "^${name}=" "$ENV_FILE" | tail -n 1 | cut -d= -f2- | sed -e 's/^["'\'']//' -e 's/["'\'']$//')"
  fi
  printf '%s' "$value"
}
QWEN_KEY="$(env_value TRUSTSCF_DASHSCOPE_API_KEY)"
CLAUDE_KEY="$(env_value TRUSTSCF_ANTHROPIC_API_KEY)"

DASHSCOPE="${DASHSCOPE_BASE_URL:-https://dashscope.aliyuncs.com/compatible-mode/v1}"
ANTHROPIC="${ANTHROPIC_PROBE_URL:-https://api.anthropic.com}"
QWEN_MODEL="${QWEN_MODEL:-qwen-plus}"
CLAUDE_MODEL="${CLAUDE_MODEL:-claude-haiku-5-5}"
FMT='%{http_code} %{time_connect} %{time_appconnect} %{time_starttransfer} %{time_total}\n'

# probe <label> <curl config on stdin> -- curl args...
probe() {
  local label="$1"; shift
  [[ "${1:-}" == "--" ]] && shift
  local config; config="$(cat)"
  local out row codes=""
  out="$(for ((i = 0; i < ROUNDS; i++)); do
    # curl writes the -w row even when the transfer fails; add one only if it wrote nothing.
    row="$(printf '%s\n' "$config" | curl -sS -o /dev/null --max-time 30 -w "$FMT" -K - "$@" 2>/dev/null || true)"
    [[ -n "$row" ]] || row="000 0 0 0 0"
    printf '%s\n' "$row"
  done)"
  codes="$(awk '{print $1}' <<<"$out" | sort | uniq -c | awk '{printf "%s%s×%s", sep, $2, $1; sep=","}')"
  awk -v label="$label" -v codes="$codes" '
    # Latency stats only over attempts that got an HTTP answer; failures show up in the http column.
    $1 != "000" { n++; c[n]=$2*1000; t[n]=$3*1000; f[n]=$4*1000; a[n]=$5*1000 }
    function median(x, n,   i, j, tmp) {
      for (i = 1; i <= n; i++) for (j = i + 1; j <= n; j++) if (x[j] < x[i]) { tmp = x[i]; x[i] = x[j]; x[j] = tmp }
      return (n % 2) ? x[(n + 1) / 2] : (x[n / 2] + x[n / 2 + 1]) / 2
    }
    END {
      if (n == 0) { printf "%-28s %-12s %8s %8s %8s %8s %8s %8s\n", label, codes, "-", "-", "-", "-", "-", "-"; exit }
      first = a[1]; max = 0
      for (i = 1; i <= n; i++) if (a[i] > max) max = a[i]
      printf "%-28s %-12s %8.0f %8.0f %8.0f %8.0f %8.0f %8.0f\n", label, codes,
        median(c, n), median(t, n), median(f, n), median(a, n), first, max
    }' <<<"$out"
}

echo "host=$(hostname) rounds=${ROUNDS} time=$(date -u +%FT%TZ)"
printf "%-28s %-12s %8s %8s %8s %8s %8s %8s\n" probe http connect tls ttfb total first max
printf "%-28s %-12s %8s %8s %8s %8s %8s %8s\n" "" "" "p50 ms" "p50 ms" "p50 ms" "p50 ms" "ms" "ms"

probe "dashscope reachability" -- "${DASHSCOPE}/models" </dev/null
probe "anthropic reachability" -- "${ANTHROPIC}/v1/models" </dev/null

if [[ -n "$QWEN_KEY" ]]; then
  printf 'header = "Authorization: Bearer %s"\n' "$QWEN_KEY" | probe "qwen chat (${QWEN_MODEL})" -- \
    -X POST -H 'Content-Type: application/json' "${DASHSCOPE}/chat/completions" \
    -d "{\"model\":\"${QWEN_MODEL}\",\"max_tokens\":8,\"enable_thinking\":false,\"messages\":[{\"role\":\"user\",\"content\":\"1+1=? 只回答数字\"}]}"
  printf 'header = "Authorization: Bearer %s"\n' "$QWEN_KEY" | probe "qwen embedding (v4, 1024)" -- \
    -X POST -H 'Content-Type: application/json' "${DASHSCOPE}/embeddings" \
    -d '{"model":"text-embedding-v4","dimensions":1024,"encoding_format":"float","input":["冷链水果发货单"]}'
else
  echo "(TRUSTSCF_DASHSCOPE_API_KEY not set: skipped qwen calls)"
fi

if [[ -n "$CLAUDE_KEY" ]]; then
  printf 'header = "x-api-key: %s"\n' "$CLAUDE_KEY" | probe "claude chat (${CLAUDE_MODEL})" -- \
    -X POST -H 'Content-Type: application/json' -H 'anthropic-version: 2023-06-01' "${ANTHROPIC}/v1/messages" \
    -d "{\"model\":\"${CLAUDE_MODEL}\",\"max_tokens\":8,\"messages\":[{\"role\":\"user\",\"content\":\"1+1=? Reply with the digit only.\"}]}"
else
  echo "(TRUSTSCF_ANTHROPIC_API_KEY not set: skipped claude calls)"
fi
echo "Each round opens a new connection, so 'total' includes TLS set-up; a pooled client pays it once."
