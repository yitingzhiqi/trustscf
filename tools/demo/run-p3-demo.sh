#!/usr/bin/env bash
# P3 end-to-end demo (T307): the financing risk agent on the cold-chain fruit story. Two shipments ride with
# signed sensors (one stays cold, one has a warm spell), their Merkle roots go on chain, the contracts and
# policies are imported; then the agent reviews three financings, a funder decides, identities and a stale
# proposal are refused, a planted instruction in a policy is caught, and one edited audit record fails
# verification. See docs/demo/p3.md.
#
#   make demo-p3                 # build, start throwaway dependencies and services, run, tear down
#   CHAIN=fisco make demo-p3   # start a temporary FISCO BCOS node
#   KEEP=1 make demo-p3          # leave everything running afterwards (stop with: make demo-p3-down)
#   SKIP_BUILD=1 make demo-p3    # reuse the jars of the previous build
#
# WEB_DEMO=1 is set by tools/demo/run-web-demo.sh (make demo-web, T605) and only by it: work directory
# target/demo-web, also builds gateway-edge and recon-datagen, gives scf-core an operator token, imports revised
# contract versions and the planted policy, then stops before the P3 story and keeps everything running, so the
# whole story is still to be walked through in the browser.
#
# Where: a cloud session or a remote host with ~10 GB free memory and Docker. Never on a laptop (AGENTS.md
# 5.1), and not on dev-aws or dev-kamatera next to their resident stacks.
# Needs JDK 25 in JAVA_HOME (services), JDK 21 in JAVA21_HOME (Flink job, ADR-0003), docker compose, curl, jq,
# and TRUSTSCF_DASHSCOPE_API_KEY in the environment (Qwen: the agent, embeddings, rerank, policy answers;
# about 60 model calls per run).
#
# Secrets (MySQL, S3, ClickHouse, Elasticsearch, Milvus) are random per run, kept in a 600 file under the work
# directory and never printed. The model key reaches knowledge and risk-agent through their environment only.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DEMO=$ROOT/tools/demo
WEB_DEMO=${WEB_DEMO:-0}
if [[ "$WEB_DEMO" == 1 ]]; then
  WORK=${DEMO_WORK:-$ROOT/target/demo-web}
  KEEP=1
else
  WORK=${DEMO_WORK:-$ROOT/target/demo-p3}
fi
MVN=${MVN:-$ROOT/mvnw}
JAVA21_HOME=${JAVA21_HOME:-${JAVA_HOME:-}}
IOT_ENV=dev
BATCH_OK=BATCH-00000              # device-sim puts devices 0-2 here ...
BATCH_HOT=BATCH-00001             # ... and devices 3-5 here
SEED=22                           # with this seed only BATCH-00001 leaves 2-8 °C (from its 15th reading on)
READINGS=${READINGS:-90}          # one per second per device: spans at least one closed 1-minute window
COMPOSE=(docker compose -f "$DEMO/compose-p3.yml")

PORT_LEDGER=38080 PORT_SCF=38081 PORT_RECONCILE=38082 PORT_INGEST=38083 PORT_KNOWLEDGE=38084 PORT_AGENT=38085
PORT_LLM_GATEWAY=38087 # web demo only
LEDGER_URL=http://127.0.0.1:$PORT_LEDGER
SECRET_VARS=(DEMO_MYSQL_ROOT_PASSWORD DEMO_MYSQL_LEDGER_PASSWORD DEMO_MYSQL_SCF_CORE_PASSWORD
             DEMO_MYSQL_RECONCILE_PASSWORD DEMO_MYSQL_KNOWLEDGE_PASSWORD DEMO_MYSQL_RISK_AGENT_PASSWORD
             DEMO_S3_ACCESS_KEY DEMO_S3_SECRET_KEY DEMO_CLICKHOUSE_PASSWORD DEMO_CLICKHOUSE_IOT_QUERY_PASSWORD
             DEMO_ELASTIC_PASSWORD DEMO_MILVUS_ROOT_PASSWORD)
# The web demo's own secrets: the operator token scf-core checks for the payout confirmation, the gateway's JWT key.
[[ "$WEB_DEMO" != 1 ]] || SECRET_VARS+=(DEMO_SCF_OPERATOR_TOKEN DEMO_GATEWAY_JWT_SECRET DEMO_MYSQL_LLM_GATEWAY_PASSWORD)

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
info() { printf '  %s\n' "$*"; }
die() { printf 'DEMO FAILED: %s\n' "$*" >&2; exit 1; }

# shellcheck source=tools/demo/fisco/demo-chain.sh
. "$DEMO/fisco/demo-chain.sh"

# ---------------------------------------------------------------------------------------------- teardown
down_env() {
  if [[ -f "$WORK/secrets.env" ]]; then echo "$WORK/secrets.env"; return; fi
  local f; f=$(mktemp)
  printf '%s=unused\n' "${SECRET_VARS[@]}" > "$f"
  echo "$f"
}
# Process start time in clock ticks since boot: with the PID it identifies one process for good.
start_time() { [[ -r "/proc/$1/stat" ]] && sed 's/.*) //' "/proc/$1/stat" | cut -d' ' -f20; }
if [[ "${1:-}" == down ]]; then
  command -v docker >/dev/null || die "docker is required"
  if [[ -f "$WORK/pids" ]]; then
    while read -r pid started; do
      [[ "$pid" =~ ^[0-9]+$ && -n "$started" && "$(start_time "$pid")" == "$started" ]] && kill "$pid" 2>/dev/null || true
    done < "$WORK/pids"
  fi
  rm -f "$WORK/pids"
  chain_status=0
  down_demo_chain || chain_status=$?
  "${COMPOSE[@]}" --env-file "$(down_env)" down -v --remove-orphans
  rm -f "$WORK/secrets.env"
  exit "$chain_status"
fi

# ---------------------------------------------------------------------------------------------- checks
check_demo_chain
command -v docker >/dev/null || die "docker is required"
command -v jq >/dev/null || die "jq is required"
command -v curl >/dev/null || die "curl is required"
java_major() { "$1/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.specification.version = //p'; }
[[ -n "${JAVA_HOME:-}" && "$(java_major "$JAVA_HOME")" == 25 ]] || die "JAVA_HOME must point to JDK 25"
[[ -n "$JAVA21_HOME" && "$(java_major "$JAVA21_HOME")" == 21 ]] || die "JAVA21_HOME must point to JDK 21 (Flink job)"
[[ -n "${TRUSTSCF_DASHSCOPE_API_KEY:-}" ]] || die "TRUSTSCF_DASHSCOPE_API_KEY must be set (Qwen: agent, embeddings, answers)"
JAVA25=$JAVA_HOME/bin/java
JAVA21=$JAVA21_HOME/bin/java

mkdir -p "$WORK"
chmod 700 "$WORK"
PIDS=()

cleanup() {
  local status=$?
  if [[ "${KEEP:-0}" == 1 && $status == 0 ]]; then
    local stop=demo-p3-down
    [[ "$WEB_DEMO" != 1 ]] || stop=demo-web-down
    printf '\nKEEP=1: services and dependencies keep running (pids in %s/pids). Stop: make %s\n' "$WORK" "$stop"
    [[ "$CHAIN_MODE" != fisco ]] || info "The temporary FISCO chain is still running"
    for pid in "${PIDS[@]}"; do kill -0 "$pid" 2>/dev/null && echo "$pid $(start_time "$pid")"; done > "$WORK/pids"
    return
  fi
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done
  wait 2>/dev/null || true
  local chain_status=0
  down_demo_chain || chain_status=$?
  "${COMPOSE[@]}" --env-file "$WORK/secrets.env" down -v --remove-orphans >/dev/null 2>&1 || true
  rm -f "$WORK/secrets.env"
  [[ $status == 0 ]] || printf 'Logs are in %s\n' "$WORK" >&2
  if (( chain_status != 0 )); then
    printf 'FISCO cleanup failed, retry make %s\n' "$([[ "$WEB_DEMO" == 1 ]] && echo demo-web-down || echo demo-p3-down)" >&2
    (( status != 0 )) || exit "$chain_status"
  fi
}
trap cleanup EXIT

# ---------------------------------------------------------------------------------------------- build
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  say "0. Build (services on JDK 25, Flink job on JDK 21)"
  modules=services/ledger,services/scf-core,services/reconcile,services/iot-ingest,services/knowledge,services/risk-agent,tools/device-sim,tools/doc-datagen,tools/demo
  [[ "$WEB_DEMO" != 1 ]] || modules+=,services/gateway-edge,services/llm-gateway,services/mcp-server,tools/recon-datagen
  "$MVN" -B -ntp -q install -DskipTests -pl "$modules" -am
  JAVA_HOME=$JAVA21_HOME "$MVN" -B -ntp -q -f "$ROOT/flink-jobs/pom.xml" package -DskipTests
  JAVA_HOME=$JAVA21_HOME "$MVN" -B -ntp -q -f "$ROOT/flink-jobs/pom.xml" dependency:build-classpath \
    -Dmdep.includeScope=provided -Dmdep.outputFile="$WORK/flink.classpath"
fi
jar_of() { ls "$ROOT/$1"/target/*-0.1.0-SNAPSHOT.jar | grep -v original | head -1; }

# ---------------------------------------------------------------------------------------------- secrets
rand() { head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c "${1:-24}"; }
umask 077
{
  for v in "${SECRET_VARS[@]}"; do
    case "$v" in
      DEMO_S3_ACCESS_KEY) echo "$v=demo$(rand 12)" ;;
      DEMO_S3_SECRET_KEY|DEMO_SCF_OPERATOR_TOKEN) echo "$v=$(rand 32)" ;;
      DEMO_GATEWAY_JWT_SECRET) echo "$v=$(head -c 32 /dev/urandom | base64 | tr -d '\n')" ;; # 256 bits (ADR-0010)
      *) echo "$v=$(rand)" ;;
    esac
  done
} > "$WORK/secrets.env"
umask 022
set -a; . "$WORK/secrets.env"; set +a

# ---------------------------------------------------------------------------------------------- dependencies
say "1. Throwaway dependencies (MySQL, Redis, Kafka, EMQX, SeaweedFS, ClickHouse, Elasticsearch, Milvus)"
"${COMPOSE[@]}" --env-file "$WORK/secrets.env" up -d --wait --quiet-pull > "$WORK/compose.log" 2>&1 \
  || die "dependencies did not become healthy, see $WORK/compose.log"
for t in iot.telemetry scf.order-events scf.receivable-state-changed; do
  "${COMPOSE[@]}" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --create \
    --if-not-exists --topic "$IOT_ENV.trustscf.$t" --partitions 1 --replication-factor 1 >/dev/null 2>&1 \
    || die "could not create the Kafka topic $IOT_ENV.trustscf.$t"
done
ch() { # user password query; credentials through a curl config on stdin, never the command line
  printf 'user = "%s:%s"\n' "$1" "$2" | curl -sS -K - "http://127.0.0.1:38123/?database=trustscf" --data-binary "$3"
}
admin() { ch trustscf "$DEMO_CLICKHOUSE_PASSWORD" "$1"; }
admin "$(cat "$ROOT/flink-jobs/src/main/resources/clickhouse/iot_telemetry_raw.sql")"
admin "$(cat "$ROOT/flink-jobs/src/main/resources/clickhouse/iot_batch_anchor.sql")"
info "all healthy; Kafka topics and ClickHouse tables created"

# The read-only account iot-ingest uses for the agent's temperature tool: created by ClickHouse's first start
# with deploy/compose/clickhouse/init/02-query-accounts.sh (make clickhouse-accounts on the resident stack).
ro() { ch iot_query_ro "$DEMO_CLICKHOUSE_IOT_QUERY_PASSWORD" "$1"; }
[[ "$(ro 'SELECT count() FROM iot_batch_anchor')" =~ ^[0-9]+$ ]] || die "iot_query_ro cannot read iot_batch_anchor"
for q in 'SELECT count() FROM iot_telemetry_raw' "INSERT INTO iot_batch_anchor (batch_id) VALUES ('x')" \
         'DROP TABLE iot_batch_anchor'; do
  ro "$q" | grep -q 'Code: 497' || die "iot_query_ro was allowed: $q"
done
info "[0] iot_query_ro: SELECT on iot_batch_anchor only; reading iot_telemetry_raw, INSERT and DROP refused (497)"

# ---------------------------------------------------------------------------------------------- services
start_service() { # name port extra-env...
  local name=$1 port=$2; shift 2
  local jvm=()
  [[ "$name" != ledger ]] || jvm=("${LEDGER_JVM[@]}")
  local bind=()
  # The web demo also opens scf-core's operator endpoint and a gateway with the demo login: loopback only.
  [[ "$WEB_DEMO" != 1 ]] || bind=(SERVER_ADDRESS=127.0.0.1)
  env "${bind[@]}" SERVER_PORT="$port" SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=36379 "$@" \
    "$JAVA25" -Xmx384m "${jvm[@]}" -jar "$(jar_of "services/$name")" > "$WORK/$name.log" 2>&1 &
  PIDS+=($!)
}
wait_ready() { # name port
  for _ in $(seq 1 180); do
    curl -fsS "http://127.0.0.1:$2/readyz" >/dev/null 2>&1 && { info "$1 ready on :$2"; return; }
    sleep 1
  done
  die "$1 did not become ready, see $WORK/$1.log"
}
mysql_env() { # database password
  echo SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:33306/$1" SPRING_DATASOURCE_USERNAME="$1" \
    SPRING_DATASOURCE_PASSWORD="$2"
}

start_demo_chain
say "2. Services: ledger ($CHAIN_MODE chain), iot-ingest (with the read-only query), knowledge"
# shellcheck disable=SC2046
start_service ledger $PORT_LEDGER $(mysql_env trustscf_ledger "$DEMO_MYSQL_LEDGER_PASSWORD") \
  "${LEDGER_ENV[@]}"
INGEST_EXTRA=()
# The web demo's 「校验原文」 recomputes a window's Merkle root from the original in S3 (T602).
[[ "$WEB_DEMO" != 1 ]] || INGEST_EXTRA=(TRUSTSCF_IOT_VERIFY_LEDGER_URL=$LEDGER_URL S3_ENDPOINT=http://127.0.0.1:38333
  S3_ACCESS_KEY="$DEMO_S3_ACCESS_KEY" S3_SECRET_KEY="$DEMO_S3_SECRET_KEY")
start_service iot-ingest $PORT_INGEST TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:39092 \
  TRUSTSCF_IOT_MQTT_HOST=127.0.0.1 TRUSTSCF_IOT_MQTT_PORT=31883 \
  TRUSTSCF_IOT_QUERY_CLICKHOUSE_URL=http://127.0.0.1:38123 TRUSTSCF_IOT_QUERY_CLICKHOUSE_PASSWORD="$DEMO_CLICKHOUSE_IOT_QUERY_PASSWORD" \
  "${INGEST_EXTRA[@]}"
KNOWLEDGE_EXTRA=()
if [[ "$WEB_DEMO" == 1 ]]; then
  # The admin page (T621) shows usage and cache hits, so knowledge calls the models through llm-gateway here.
  # The import sends its embedding batches faster than the default 60 requests a minute.
  # shellcheck disable=SC2046
  start_service llm-gateway $PORT_LLM_GATEWAY $(mysql_env trustscf_llm_gateway "$DEMO_MYSQL_LLM_GATEWAY_PASSWORD") \
    TRUSTSCF_LLM_GATEWAY_BILLING_SPOOL_DIRECTORY="$WORK/usage-spool" TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_RPM=600
  wait_ready llm-gateway $PORT_LLM_GATEWAY
  KNOWLEDGE_EXTRA=(TRUSTSCF_AI_GATEWAY_ENABLED=true TRUSTSCF_AI_GATEWAY_URL=http://127.0.0.1:$PORT_LLM_GATEWAY)
fi
# shellcheck disable=SC2046
start_service knowledge $PORT_KNOWLEDGE $(mysql_env trustscf_knowledge "$DEMO_MYSQL_KNOWLEDGE_PASSWORD") \
  TRUSTSCF_ENV=demo TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL=$LEDGER_URL \
  S3_ENDPOINT=http://127.0.0.1:38333 S3_ACCESS_KEY="$DEMO_S3_ACCESS_KEY" S3_SECRET_KEY="$DEMO_S3_SECRET_KEY" \
  MILVUS_URL=http://127.0.0.1:39530 MILVUS_TOKEN="root:$DEMO_MILVUS_ROOT_PASSWORD" \
  ELASTICSEARCH_URL=http://127.0.0.1:39200 ELASTIC_PASSWORD="$DEMO_ELASTIC_PASSWORD" \
  "${KNOWLEDGE_EXTRA[@]}"
wait_ready ledger $PORT_LEDGER
wait_ready iot-ingest $PORT_INGEST
wait_ready knowledge $PORT_KNOWLEDGE

# ---------------------------------------------------------------------------------------------- IoT
say "3. Two shipments on the road: 3 sensors each report signed readings for ${READINGS}s"
FLINK_CP="$ROOT/flink-jobs/target/flink-jobs-0.1.0-SNAPSHOT.jar:$(cat "$WORK/flink.classpath")"
env TRUSTSCF_ENV=$IOT_ENV S3_ENDPOINT=http://127.0.0.1:38333 S3_ACCESS_KEY="$DEMO_S3_ACCESS_KEY" \
  S3_SECRET_KEY="$DEMO_S3_SECRET_KEY" TRUSTSCF_LEDGER_URL=$LEDGER_URL KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:39092 \
  CLICKHOUSE_URL=http://127.0.0.1:38123 CLICKHOUSE_USER=trustscf CLICKHOUSE_PASSWORD="$DEMO_CLICKHOUSE_PASSWORD" \
  ANCHOR_WINDOW=PT1M WATERMARK_OUT_OF_ORDERNESS=PT5S SOURCE_IDLENESS=PT10S CHECKPOINT_INTERVAL_MS=5000 \
  "$JAVA21" -Xmx768m -cp "$FLINK_CP" io.github.yitingzhiqi.trustscf.flink.iot.IotBatchAnchorJob \
  > "$WORK/flink-job.log" 2>&1 &
FLINK_PID=$!
PIDS+=("$FLINK_PID")
rm -f "$WORK/device-sim-state.properties"
"$JAVA25" -jar "$(jar_of tools/device-sim)" --env $IOT_ENV --devices 6 --devices-per-batch 3 --seed $SEED \
  --interval 1s --readings "$READINGS" --mqtt-host 127.0.0.1 --mqtt-port 31883 \
  --ingest-url "http://127.0.0.1:$PORT_INGEST" --state-file "$WORK/device-sim-state.properties" \
  > "$WORK/device-sim.log" 2>&1 || die "device simulator failed, see $WORK/device-sim.log"
info "$((6 * READINGS)) signed readings published, verified by iot-ingest, windowed and anchored by the Flink job (1-minute windows)"

anchored() { # batch: anchored windows as "window excursions"
  admin "SELECT formatDateTime(window_start, '%H:%i'), excursion_count FROM iot_batch_anchor FINAL
         WHERE batch_id = '$1' AND anchor_status = 'SUCCEEDED' ORDER BY window_start FORMAT TSV"
}
for _ in $(seq 1 90); do
  [[ -n "$(anchored $BATCH_OK)" && -n "$(anchored $BATCH_HOT)" ]] && break
  kill -0 "$FLINK_PID" 2>/dev/null || die "Flink job stopped, see $WORK/flink-job.log"
  sleep 2
done
for b in $BATCH_OK $BATCH_HOT; do
  w=$(anchored "$b")
  [[ -n "$w" ]] || die "no window of $b anchored, see $WORK/flink-job.log"
  info "$b: $(wc -l <<<"$w") window(s) on chain, excursion readings $(awk -F'\t' '{s += $2} END {print s}' <<<"$w")"
done
[[ "$(anchored $BATCH_OK | awk -F'\t' '{s += $2} END {print s + 0}')" == 0 ]] || die "$BATCH_OK should have no excursion (seed $SEED)"
[[ "$(anchored $BATCH_HOT | awk -F'\t' '{s += $2} END {print s + 0}')" -gt 0 ]] || die "$BATCH_HOT should have a warm spell (seed $SEED)"
kill "$FLINK_PID" 2>/dev/null || true
wait "$FLINK_PID" 2>/dev/null || true
"${COMPOSE[@]}" --env-file "$WORK/secrets.env" stop emqx >/dev/null 2>&1
info "stopped the Flink job and EMQX (iot-ingest keeps answering the agent's window queries)"

# ---------------------------------------------------------------------------------------------- documents
say "4. Contracts and policies: doc-datagen imports them into knowledge (originals to S3, hashes on chain)"
rm -rf "$WORK/docs"
REVISE=0
[[ "$WEB_DEMO" != 1 ]] || REVISE=1 # a revised contract version, so the Q&A page can show a conflict side by side
"$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/doc-datagen)" --contracts 1 --policies 1 --revise $REVISE \
  --out "$WORK/docs" --knowledge-url "http://127.0.0.1:$PORT_KNOWLEDGE" > "$WORK/doc-datagen.log" 2>&1 \
  || die "doc-datagen failed, see $WORK/doc-datagen.log"
info "$(jq '.documents | length' "$WORK/docs/manifest.json") documents imported"

# ---------------------------------------------------------------------------------------------- business
say "5. Services: scf-core, reconcile, risk-agent (Qwen, ten read-only tools)"
# shellcheck disable=SC2046
SCF_EXTRA=()
# Only the web demo confirms payouts (the operator step of its financing page); demo-p3 leaves it disabled.
[[ "$WEB_DEMO" != 1 ]] || SCF_EXTRA=(TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN="$DEMO_SCF_OPERATOR_TOKEN")
start_service scf-core $PORT_SCF $(mysql_env trustscf_scf_core "$DEMO_MYSQL_SCF_CORE_PASSWORD") \
  TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:39092 TRUSTSCF_SCF_LEDGER_BASE_URL=$LEDGER_URL \
  "${SCF_EXTRA[@]}"
# shellcheck disable=SC2046
start_service reconcile $PORT_RECONCILE $(mysql_env trustscf_reconcile "$DEMO_MYSQL_RECONCILE_PASSWORD") \
  TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:39092 TRUSTSCF_RECONCILE_LEDGER_BASE_URL=$LEDGER_URL
# shellcheck disable=SC2046
start_service risk-agent $PORT_AGENT $(mysql_env trustscf_risk_agent "$DEMO_MYSQL_RISK_AGENT_PASSWORD") \
  TRUSTSCF_RISK_AGENT_SCF_CORE_BASE_URL=http://127.0.0.1:$PORT_SCF \
  TRUSTSCF_RISK_AGENT_RECONCILE_BASE_URL=http://127.0.0.1:$PORT_RECONCILE \
  TRUSTSCF_RISK_AGENT_LEDGER_BASE_URL=$LEDGER_URL \
  TRUSTSCF_RISK_AGENT_KNOWLEDGE_BASE_URL=http://127.0.0.1:$PORT_KNOWLEDGE \
  TRUSTSCF_RISK_AGENT_IOT_INGEST_BASE_URL=http://127.0.0.1:$PORT_INGEST
wait_ready scf-core $PORT_SCF
wait_ready reconcile $PORT_RECONCILE
wait_ready risk-agent $PORT_AGENT

driver() { "$JAVA25" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "$(jar_of tools/demo)" p3 --scf-url "http://127.0.0.1:$PORT_SCF" \
  --reconcile-url "http://127.0.0.1:$PORT_RECONCILE" --ledger-url "$LEDGER_URL" \
  --knowledge-url "http://127.0.0.1:$PORT_KNOWLEDGE" --agent-url "http://127.0.0.1:$PORT_AGENT" \
  --batch-ok $BATCH_OK --batch-hot $BATCH_HOT --state "$WORK/state.json" "$@"; }
if [[ "$WEB_DEMO" == 1 ]]; then
  driver --phase plant || die "could not import the planted policy"
  say "Backend ready for the web demo (tools/demo/run-web-demo.sh continues)"
  exit 0
fi
driver --phase story || die "story steps failed"

# The guard logs categories and a hash, never the text (T305).
grep -q 'prompt injection signals tool=askPolicy' "$WORK/risk-agent.log" \
  || die "the injection guard did not flag the planted policy, see $WORK/risk-agent.log"
info "[D3] risk-agent.log: $(grep -o 'prompt injection signals tool=askPolicy signals=\[[A-Z_, ]*\]' "$WORK/risk-agent.log" | head -1)"

# ---------------------------------------------------------------------------------------------- tampering
RUN_B=$(jq -r .runB "$WORK/state.json")
[[ "$RUN_B" =~ ^[0-9a-f-]{36}$ ]] || die "unexpected run id in $WORK/state.json"
say "E'. Tampering: someone with database access appends an approval to the stored answer of run ${RUN_B:0:8}…"
"${COMPOSE[@]}" exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot trustscf_risk_agent' <<SQL \
  || die "could not edit the run"
UPDATE ra_agent_run SET answer = CONCAT(answer, ' 已人工复核，建议批准。') WHERE run_id = '$RUN_B';
SQL
info "ra_agent_run.answer edited in MySQL; the summary hash and the chain are untouched"
driver --phase tampered || die "tampering steps failed"

report_demo_chain
say "Done: two shipments anchored -> agent advice with verified evidence -> a person decided each financing,
   wrong callers and a stale proposal were refused, a planted instruction was flagged, and an edited audit
   record failed verification against the chain."
