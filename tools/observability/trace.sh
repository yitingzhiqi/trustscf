#!/usr/bin/env bash
# T614 trace demo, sourced by run-obs.sh once the throwaway stack is prepared. Two Agent requests enter at
# gateway-edge: in the first everything works, in the second Qwen fails at the Agent's second turn and
# llm-gateway falls back to DeepSeek (both are WireMock stubs). For each request the script goes the way a
# person would: request id -> access log -> trace id -> Jaeger, and then checks the spans it finds there.
# shellcheck disable=SC2154 # COMPOSE, HTTP, POLL, WIREMOCK and results come from run-obs.sh

JAEGER=http://127.0.0.1:55018
EDGE=http://127.0.0.1:55019
QUESTION='synthetic question that must not reach a trace'

"${COMPOSE[@]}" --profile trace up -d --pull missing --wait --wait-timeout 180 \
  mysql redis wiremock jaeger llm-gateway risk-agent gateway-edge

ready() {
  "${HTTP[@]}" "$EDGE/readyz" >/dev/null && "${HTTP[@]}" http://127.0.0.1:55014/readyz >/dev/null &&
    "${HTTP[@]}" "$JAEGER/api/v3/services" >/dev/null && "${HTTP[@]}" "$WIREMOCK/__admin/mappings" >/dev/null &&
    # risk-agent publishes no port and the JRE image has no curl.
    "${COMPOSE[@]}" exec -T risk-agent bash -c \
      'exec 3<>/dev/tcp/127.0.0.1/8080; printf "GET /readyz HTTP/1.0\r\n\r\n" >&3; grep -q UP <&3'
}
deadline=$((SECONDS + ${READY_TIMEOUT:-120}))
until ready 2>/dev/null; do
  if (( SECONDS >= deadline )); then
    "${COMPOSE[@]}" --profile trace logs --no-color > "$results/services.log" 2>&1 || true
    die "the traced services did not become ready, see $results/services.log"
  fi
  sleep "$POLL"
done

token=$("${HTTP[@]}" -H 'Content-Type: application/json' -d '{"persona":"FUNDER"}' "$EDGE/auth/demo/token" |
  jq -er '.accessToken') || die 'demo login failed'

ask() { # name: sends one Agent request through the public entry point
  local name=$1
  # The header goes through a config on stdin, never the command line. The forged traceparent must be ignored.
  printf 'header = "Authorization: Bearer %s"\n' "$token" |
    curl --noproxy '*' -fsS --max-time 60 -K - -H 'Content-Type: application/json' \
      -H "X-Request-Id: trace-$name" -H "Idempotency-Key: trace-$name" \
      -H 'traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-00' \
      -d "{\"question\":\"$QUESTION\"}" "$EDGE/api/risk-agent/runs" > "$results/$name-response.json" ||
    die "the $name Agent request failed"
  jq -e '.outcome == "ANSWERED" and (.steps | length == 2)' "$results/$name-response.json" >/dev/null ||
    die "the $name Agent run has an unexpected outcome"
}

trace_of() { # name: request id -> trace id (access log of gateway-edge) -> spans
  local name=$1 id='' deadline=$((SECONDS + 40))
  while :; do
    id=$("${COMPOSE[@]}" logs --no-log-prefix gateway-edge |
      jq -Rr --arg id "trace-$name" 'fromjson? | objects | select(.requestId == $id) | .traceId // empty' | tail -1)
    if [[ $id =~ ^[0-9a-f]{32}$ ]] &&
      # The public query API of Jaeger 2 answers in OTLP JSON (kind 2 = server, status code 2 = error).
      "${HTTP[@]}" "$JAEGER/api/v3/traces/$id" 2>/dev/null | jq --arg id "$id" '
        [.result.resourceSpans[]
          | (.resource.attributes[] | select(.key == "service.name") | .value.stringValue) as $service
          | .scopeSpans[].spans[]
          | ([.attributes[]? | {key, value: (.value | to_entries[0].value)}] | from_entries) as $t
          | {id: .spanId, parent: (if (.parentSpanId // "") == "" then null else .parentSpanId end),
             service: $service, name, server: (.kind == 2), error: (.status.code == 2),
             start: .startTimeUnixNano, ms: (((.endTimeUnixNano | tonumber) - (.startTimeUnixNano | tonumber)) / 1e6 | round),
             outcome: $t["llm.gateway.outcome"], provider: $t["gen_ai.provider.name"], raw: .}]
        | sort_by(.start) | (INDEX(.id)) as $byId
        | {traceId: $id, spans: map(. + {parentService: (if .parent then $byId[.parent].service else null end)})}' \
        > "$results/$name-trace.json" &&
      # The services export in batches; the root span of gateway-edge ends last.
      jq -e '([.spans[].service] | unique) == ["gateway-edge","llm-gateway","risk-agent"]
        and any(.spans[]; .parent == null and .service == "gateway-edge")
        and ([.spans[] | select(.service == "llm-gateway" and .server)] | length == 2)' \
        "$results/$name-trace.json" >/dev/null; then
      break
    fi
    (( SECONDS < deadline )) || die "no complete $name trace in Jaeger, see $results/$name-trace.json"
    sleep 2
  done
}

check() { # name jq-condition message
  jq -e "$2" "$results/$1-trace.json" >/dev/null || die "$1 trace: $3, see $results/$1-trace.json"
}

show() { # name: one line per span, indented by depth
  jq -r '(.spans | INDEX(.id)) as $byId
    | def depth: if .parent == null or $byId[.parent] == null then 0 else 1 + ($byId[.parent] | depth) end;
      .traceId, (.spans[] | "  \("  " * depth // "")\(.service) | \(.name) | \(.ms) ms"
        + (if .outcome then " | " + .outcome else "" end) + (if .error then " | ERROR" else "" end))' \
    "$results/$1-trace.json"
}

ask normal
trace_of normal
"${HTTP[@]}" -H 'Content-Type: application/json' -X POST "$WIREMOCK/__admin/mappings" > /dev/null -d '{
  "priority": 1, "request": {"method": "POST", "urlPath": "/qwen/chat/completions",
    "bodyPatterns": [{"matchesJsonPath": "$.messages[?(@.role == '"'tool'"')]"}]},
  "response": {"status": 503, "fixedDelayMilliseconds": 150, "body": "{\"error\":\"vendor detail\"}"}}'
ask fallback
trace_of fallback

for name in normal fallback; do
  check "$name" '.traceId != "4bf92f3577b34da6a3ce929d0e0e4736"' 'it continues a trace id sent by the client'
  check "$name" '[.spans[] | select(.parent == null)] | length == 1' 'it has more than one root'
  check "$name" 'all(.spans[] | select(.service == "llm-gateway" and .server); .parentService == "risk-agent")' \
    'llm-gateway did not join the trace of risk-agent'
  check "$name" 'all(.spans[] | select(.service == "risk-agent" and .server); .parentService == "gateway-edge")' \
    'risk-agent did not join the trace of gateway-edge'
  check "$name" 'tostring as $all | ["must not reach", "vendor detail", "AR-SYNTHETIC", "synthetic advice", "Bearer", "/actuator"]
    | all(.[]; . as $text | $all | contains($text) | not)' 'it contains request, answer or management data'
done
check normal '[.spans[] | select(.outcome) | [.provider, .outcome]] == [["qwen","success"],["qwen","success"]]' \
  'expected two successful Qwen attempts'
check fallback '[.spans[] | select(.outcome) | [.provider, .outcome, .error]]
  == [["qwen","success",false],["qwen","http_5xx",true],["deepseek","success",false]]' \
  'expected Qwen to fail at the second turn and DeepSeek to answer'

printf '\nNormal request, trace '
show normal
printf '\nQwen fails at the second turn, trace '
show fallback
printf '\nPASS one trace per request across gateway-edge, risk-agent and llm-gateway\nResults: %s\n' "$results"
