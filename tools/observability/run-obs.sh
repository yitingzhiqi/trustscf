#!/usr/bin/env bash
# T502 one-shot exercise and the T614 trace demo, on one throwaway stack. Run in a temporary Cloud session or authorized remote Docker host.
set +x
set -euo pipefail
umask 077

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OBS=$ROOT/tools/observability
STATE=$ROOT/target/observability
PROM=http://127.0.0.1:55016
WIREMOCK=http://127.0.0.1:55015
POLL=5
PROJECT=trustscf-obs
COMPOSE=(docker compose --project-name "$PROJECT" --env-file "$STATE/runtime.env" -f "$OBS/compose-obs.yml")
HTTP=(curl --noproxy '*' -fsS --max-time 10)

die() { printf 'Observability drill failed: %s\n' "$*" >&2; exit 1; }

assert_clean() {
  local containers volumes networks
  containers=$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT") || return 1
  volumes=$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT") || return 1
  networks=$(docker network ls -q --filter "label=com.docker.compose.project=$PROJECT") || return 1
  [[ -z $containers && -z $volumes && -z $networks ]]
}

down() {
  if [[ -f $STATE/runtime.env ]]; then
    "${COMPOSE[@]}" --profile load --profile trace down -v --remove-orphans || return 1
    rm -f -- "$STATE/runtime.env"
  elif ! assert_clean; then
    docker compose --project-name "$PROJECT" --env-file /dev/null -f "$OBS/compose-obs.yml" \
      --profile load --profile trace down -v --remove-orphans || return 1
  fi
  if [[ -f $STATE/mount-dir ]]; then
    local staged
    read -r staged < "$STATE/mount-dir" || return 1
    [[ $staged =~ ^/tmp/trustscf-obs\.[[:alnum:]]{8}$ ]] || return 1
    rm -rf -- "$staged"
    rm -f -- "$STATE/mount-dir"
  fi
  assert_clean
}

[[ $# == 1 && ( $1 == drill || $1 == trace || $1 == down ) ]] || die 'usage: run-obs.sh <drill|trace|down>'
mode=$1
for tool in docker flock; do
  command -v "$tool" >/dev/null || die "$tool is required"
done
docker compose version >/dev/null || die 'Docker Compose is required'
mkdir -p "$STATE"
exec 9<"$STATE"
flock -n 9 || die 'another observability lifecycle command is active'

if [[ $1 == down ]]; then
  down || die 'could not remove observability containers, volumes and network'
  echo 'PASS observability stack removed'
  exit 0
fi

for tool in curl jq openssl; do
  command -v "$tool" >/dev/null || die "$tool is required"
done
fault=${FAULT:-503}
[[ $fault == 503 || $fault == timeout ]] || die 'FAULT must be 503 or timeout'
if [[ -f $STATE/runtime.env || -f $STATE/mount-dir ]] || ! assert_clean; then
  die 'run make obs-down before starting a new drill'
fi
cd "$ROOT"
for name in MYSQL_ROOT LEDGER_DB SCF_DB RECONCILE_DB GATEWAY_DB RISK_DB USAGE_READER GRAFANA_ADMIN; do
  random=$(openssl rand -hex 24)
  printf 'OBS_%s_PASSWORD=%s\n' "$name" "$random" >> "$STATE/runtime.env"
done
unset random
printf 'OBS_JWT_SECRET=%s\n' "$(openssl rand -base64 32)" >> "$STATE/runtime.env"
# Values in this private file supply the Compose containers; shell variables must not override them.
unset OBS_MYSQL_ROOT_PASSWORD OBS_LEDGER_DB_PASSWORD OBS_SCF_DB_PASSWORD OBS_RECONCILE_DB_PASSWORD
unset OBS_RISK_DB_PASSWORD OBS_JWT_SECRET
unset OBS_GATEWAY_DB_PASSWORD OBS_USAGE_READER_PASSWORD OBS_GRAFANA_ADMIN_PASSWORD OBS_MOUNT_ROOT

cleanup() {
  local status=$?
  if [[ ${KEEP:-0} == 1 && $status == 0 ]]; then
    printf 'Jaeger is available at http://127.0.0.1:55018. Clean up with make obs-down.\n'
    [[ $mode == trace ]] || printf 'Grafana is available at http://127.0.0.1:55017.\n'
  else
    down || { printf 'Cleanup failed. Retry make obs-down.\n' >&2; exit 1; }
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

results=$OBS/results/$(date -u +%Y%m%dT%H%M%SZ)
mkdir -p "$results"
services=(ledger scf-core reconcile llm-gateway risk-agent)
[[ $mode == drill ]] || services=(gateway-edge risk-agent llm-gateway)
if [[ ${SKIP_BUILD:-0} != 1 ]]; then
  modules=$(printf ',services/%s' "${services[@]}")
  "${MVN:-./mvnw}" -B -ntp -DskipTests -pl "${modules#,}" \
    -am package > "$results/build.log" 2>&1 || die "build failed; see $results/build.log"
fi
# A rootless daemon may not be able to traverse a private checkout. Stage only the
# public artifacts and fixtures that containers need, never the generated env file.
mount_root=$(mktemp -d /tmp/trustscf-obs.XXXXXXXX)
printf '%s\n' "$mount_root" > "$STATE/mount-dir"
printf 'OBS_MOUNT_ROOT=%s\n' "$mount_root" >> "$STATE/runtime.env"
chmod 755 "$mount_root"
(
  umask 022
  for service in "${services[@]}"; do
    jar=services/$service/target/$service-0.1.0-SNAPSHOT.jar
    [[ -f $jar ]] || die "missing jar for $service"
    install -Dm 0644 "$jar" "$mount_root/$jar"
  done
  cd "$OBS"
  for directory in grafana k6 mysql prometheus wiremock; do
    while IFS= read -r -d '' file; do
      install -Dm 0644 "$file" "$mount_root/tools/observability/$file"
    done < <(find "$directory" -type f -print0)
  done
)

if [[ $mode == trace ]]; then
  # shellcheck source=tools/observability/trace.sh
  . "$OBS/trace.sh"
  exit 0
fi

"${COMPOSE[@]}" up -d --pull missing --wait --wait-timeout 180
health() {
  local port
  for port in 55011 55012 55013 55014; do
    "${HTTP[@]}" "http://127.0.0.1:$port/actuator/health" | jq -e '.status == "UP"' >/dev/null || return 1
  done
  "${HTTP[@]}" "$WIREMOCK/__admin/mappings" >/dev/null || return 1
  "${HTTP[@]}" http://127.0.0.1:55017/api/health | jq -e '.database == "ok"' >/dev/null || return 1
  "${HTTP[@]}" -G "$PROM/api/v1/query" --data-urlencode 'query=up{job="trustscf"}' |
    jq -e '.status == "success" and (.data.result | length == 5 and all(.[]; .value[1] == "1"))' >/dev/null
}
deadline=$((SECONDS + 120))
until health 2>/dev/null; do
  (( SECONDS < deadline )) || die 'services or scrape targets did not become healthy'
  sleep "$POLL"
done

"${COMPOSE[@]}" up -d --pull missing k6
echo 'Normal load for 120 seconds'
sleep 120
"$OBS/check-panels.sh" "$PROM" "$results/normal-panels"

fault_started=$(date -u +%s)
fault_id=$(cat /proc/sys/kernel/random/uuid)
jq -n --arg id "$fault_id" --arg fault "$fault" '{
  id: $id, priority: 1, request: {method: "POST", urlPathPattern: "/qwen/.*"},
  response: (if $fault == "timeout" then
    {status: 200, body: "{}", fixedDelayMilliseconds: 6000}
    else {status: 503, body: "{}"} end)
}' > "$results/fault-mapping.json"
"${HTTP[@]}" -H 'Content-Type: application/json' -X POST --data-binary "@$results/fault-mapping.json" \
  "$WIREMOCK/__admin/mappings" >/dev/null

active_alerts() {
  "${HTTP[@]}" "$PROM/api/v1/alerts" | jq -ce '.data.alerts | arrays'
}
deadline=$((SECONDS + 180))
while :; do
  active_alerts > "$results/alerts.json"
  if jq -ce '[.[] | select(.labels.alertname == "LlmUpstreamErrorRate" and .state == "firing"
    and .labels.provider == "qwen" and .labels.endpoint == "chat")] | first // empty' \
    "$results/alerts.json" > "$results/alert.json"; then
    break
  fi
  (( SECONDS < deadline )) || die 'LlmUpstreamErrorRate did not fire for qwen/chat within 3 minutes'
  sleep "$POLL"
done
fault_observed=$(date -u +%s)
provider=$(jq -r '.labels.provider' "$results/alert.json")
endpoint=$(jq -r '.labels.endpoint' "$results/alert.json")
firing_query='timestamp(ALERTS{alertname="LlmUpstreamErrorRate",alertstate="firing",provider="qwen",endpoint="chat"} == 1)'
# Include the trailing evaluation even when the alert poll and range step are out of phase.
range_end=$(( fault_started + (fault_observed - fault_started + POLL - 1) / POLL * POLL ))
"${HTTP[@]}" -G "$PROM/api/v1/query_range" --data-urlencode "query=$firing_query" \
  --data-urlencode "start=$fault_started" --data-urlencode "end=$range_end" --data-urlencode "step=$POLL" \
  > "$results/firing-samples.json"
firing_time=$(jq -er --argjson start "$fault_started" '
  [.data.result[].values[][1] | tonumber | select(. >= $start)] | min // empty | todateiso8601' \
  "$results/firing-samples.json") || die 'firing alert has no sample in the fault window'

snapshot_queries() {
  local phase=$1 instant=$2 ref expression response
  local dashboard=$OBS/grafana/dashboards/trustscf.json
  for ref in '上游错误率' '过去一分钟回退次数' '熔断状态' '请求延迟 p99' '服务端错误率（5xx）'; do
    expression=$(jq -er --arg ref "$ref" '.panels[] | select(.title == $ref) | .targets[0].expr' "$dashboard")
    case $ref in
      '上游错误率') expression="($expression) and on(provider,endpoint) llm_gateway_upstream_requests_total{provider=\"$provider\",endpoint=\"$endpoint\"}" ;;
      '过去一分钟回退次数') expression="($expression) and on(from_provider) llm_gateway_fallbacks_total{from_provider=\"$provider\"}" ;;
      '熔断状态') expression="llm_gateway_circuit_state{breaker=~\"$provider:.*\"}" ;;
      '请求延迟 p99'|'服务端错误率（5xx）')
        expression="($expression) and on(application) http_server_requests_seconds_count{application=\"llm-gateway\"}" ;;
    esac
    response=$("${HTTP[@]}" -G "$PROM/api/v1/query" --data-urlencode "query=$expression" --data-urlencode "time=$instant")
    jq -e '.status == "success" and (.data.result | length > 0 and any(.[]; .value[1] | tonumber? | isfinite))' \
      <<< "$response" >/dev/null || die "missing $phase data for $ref"
    jq -cn --arg panel "$ref" --arg query "$expression" --argjson response "$response" \
      '{panel:$panel,query:$query,response:$response}'
  done > "$results/$phase-metrics.ndjson"
}

snapshot_queries fault "$fault_observed"

collect_logs() {
  "${COMPOSE[@]}" logs --no-log-prefix --since "$fault_started" llm-gateway |
    jq -Rc 'fromjson? | objects | select(.event == "upstream_failure" or .message == "LLM gateway request")' \
    > "$results/gateway.ndjson"
  "${COMPOSE[@]}" logs --no-log-prefix k6 |
    jq -Rc 'fromjson? | objects | select(.requestId and (.status | type == "number"))' > "$results/k6.ndjson"
  jq -s --arg provider "$provider" --arg endpoint "$endpoint" '
    [.[] | select(.event == "upstream_failure" and .provider == $provider and .endpoint == $endpoint)
      | {requestId,outcome,attempt,fallbackTo}] | .[:20]' \
    "$results/gateway.ndjson" > "$results/failures.json"

  jq -n --slurpfile failures "$results/failures.json" --slurpfile gateway "$results/gateway.ndjson" \
    --slurpfile load "$results/k6.ndjson" '
    ($load | map(select(.scenario == "chat" and .status > 0)) | INDEX(.requestId)) as $k6
    | ($gateway | map(select(.message == "LLM gateway request" and .usageRecordId != null)) | INDEX(.requestId)) as $completed
    | [$failures[0][] | .requestId as $id | select($id != null and $k6[$id] and $completed[$id])
      | {requestId:$id,k6Status:$k6[$id].status,usageRecordId:$completed[$id].usageRecordId}]
    | unique_by(.requestId)' > "$results/candidates.json"
}

usage_lookup() {
  local id=$1
  [[ $id =~ ^[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}$ ]] || return 1
  # Expand the credential inside the container.
  # shellcheck disable=SC2016
  "${COMPOSE[@]}" exec -T mysql sh -c \
    'MYSQL_PWD=$OBS_USAGE_READER_PASSWORD exec mysql -h127.0.0.1 -uobs_usage_reader -NB obs_gateway' <<SQL
SELECT JSON_OBJECT('usageRecordId', request_id, 'callerId', caller_id, 'requestedProvider', requested_provider,
                   'servedProvider', served_provider, 'status', status, 'attempts', attempts)
FROM llm_usage_record WHERE request_id = '$id' AND requested_provider = 'qwen';
SQL
}

# The usage writer is asynchronous. Repeat the exact joins while committed rows become visible.
deadline=$((SECONDS + 25))
while :; do
  collect_logs
  : > "$results/usage.ndjson"
  while IFS= read -r candidate; do
    id=$(jq -r '.usageRecordId' <<< "$candidate")
    row=$(usage_lookup "$id") || die 'could not query usage with the read-only account'
    if [[ -n $row ]]; then
      jq -ce --argjson candidate "$candidate" \
        'select(.usageRecordId == $candidate.usageRecordId and .requestedProvider == "qwen" and
          .status == $candidate.k6Status) + $candidate' <<< "$row" >> "$results/usage.ndjson"
    fi
  done < <(jq -c '.[]' "$results/candidates.json")
  if [[ -s $results/usage.ndjson ]]; then
    break
  fi
  (( SECONDS < deadline )) || die 'no request joined the failure, completion, k6 and Qwen usage records'
  sleep "$POLL"
done

"${HTTP[@]}" -X DELETE "$WIREMOCK/__admin/mappings/$fault_id" > /dev/null
deadline=$((SECONDS + 300))
while :; do
  active_alerts > "$results/recovered-alerts.json"
  if jq -e 'all(.[]; .labels.alertname != "LlmUpstreamErrorRate" or .labels.provider != "qwen")' \
    "$results/recovered-alerts.json" >/dev/null; then
    break
  fi
  (( SECONDS < deadline )) || die 'Qwen upstream alerts did not recover within 5 minutes'
  sleep "$POLL"
done
recovered=$(date -u +%s)
snapshot_queries recovery "$recovered"
"$OBS/check-panels.sh" "$PROM" "$results/recovery-panels"
# Save all observed request IDs and statuses through recovery.
"${COMPOSE[@]}" logs --no-log-prefix k6 |
  jq -Rc 'fromjson? | objects | select(.requestId and (.status | type == "number"))' > "$results/k6.ndjson"

{
  printf '# T502 上游故障演练\n\n## ① 告警\n\n'
  jq -r '"- 告警 \(.labels.alertname) / \(.labels.provider) / \(.labels.endpoint)\n- pending 起点 \(.activeAt)"' \
    "$results/alert.json"
  printf -- '- firing 首次样本 UTC %s\n- 故障模式 %s\n' "$firing_time" "$fault"
  printf '\n## ② 故障窗口的面板\n\n'
  jq -r ' "### \(.panel)\n\n`\(.query)`\n\n```json\n\(.response.data.result|tojson)\n```\n"' \
    "$results/fault-metrics.ndjson"
  printf '## ③ 网关失败记录（前 20 条）\n\n```json\n'
  cat "$results/failures.json"
  printf '%s\n\n## ④ 用量记录\n\n%s\n' '```' '```json'
  jq -s '.' "$results/usage.ndjson"
  printf '```\n\n## ⑤ k6 交叉核对\n\n'
  jq -r '"- \(.requestId) 在故障日志、请求完成日志、k6 中匹配；k6 状态 \(.k6Status)；用量行 \(.usageRecordId)"' \
    "$results/usage.ndjson"
  printf '\n## ⑥ 恢复\n\n- 首次观测告警消失 UTC %s（%ss 轮询）\n' \
    "$(date -u -d "@$recovered" +%FT%TZ)" "$POLL"
  jq -r 'select(.panel == "上游错误率") | "- PromQL `\(.query)`\n- 上游错误率结果 `\(.response.data.result|tojson)`"' \
    "$results/recovery-metrics.ndjson"
} > "$results/drill.md"

printf 'PASS alert, exact request/usage/k6 correlation, recovery and dashboard checks\nResults: %s\n' "$results/drill.md"
