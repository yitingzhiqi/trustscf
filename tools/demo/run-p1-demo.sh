#!/usr/bin/env bash
# P1 end-to-end demo (T109): one shipment of cold-chain fruit from device readings to a settled financing,
# with every key step on the ledger and two tampering checks. See docs/demo/p1.md.
#
#   make demo-p1                 # build, start throwaway dependencies and services, run, tear down
#   CHAIN=fisco make demo-p1   # start a temporary FISCO BCOS node
#   KEEP=1 make demo-p1          # leave everything running afterwards (stop with: make demo-p1-down)
#   SKIP_BUILD=1 make demo-p1    # reuse the jars of the previous build
#
# Where: a cloud session or a remote host with ~5 GB free memory and Docker. Never on a laptop
# (AGENTS.md 5.1), and not on dev-aws next to its resident stack (it does not fit in 4 GB).
# Needs JDK 25 in JAVA_HOME (services), JDK 21 in JAVA21_HOME (Flink job, ADR-0003), docker compose, curl, jq.
#
# Secrets (MySQL, S3, ClickHouse, operator token) are random per run, kept in a 600 file under the work
# directory and never printed. The default chain is in-memory.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DEMO=$ROOT/tools/demo
WORK=${DEMO_WORK:-$ROOT/target/demo-p1}
MVN=${MVN:-$ROOT/mvnw}
JAVA21_HOME=${JAVA21_HOME:-${JAVA_HOME:-}}
IOT_ENV=dev
BATCH=BATCH-00000                 # device-sim numbers batches BATCH-00000, BATCH-00001, ...; all devices go to the first
DEVICES=${DEVICES:-3}
READINGS=${READINGS:-90}          # one per second per device: crosses at least one 1-minute boundary
COMPOSE=(docker compose -f "$DEMO/compose.yml")

PORT_LEDGER=18080 PORT_SCF=18081 PORT_RECONCILE=18082 PORT_INGEST=18083
LEDGER_URL=http://127.0.0.1:$PORT_LEDGER

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
info() { printf '  %s\n' "$*"; }
die() { printf 'DEMO FAILED: %s\n' "$*" >&2; exit 1; }

# shellcheck source=tools/demo/fisco/demo-chain.sh
. "$DEMO/fisco/demo-chain.sh"

# ---------------------------------------------------------------------------------------------- teardown
# `down` needs Docker only (no JDK): stop what KEEP=1 left and delete the containers. Without the secrets
# file, compose still needs values for the required variables, so placeholders stand in (nothing starts).
down_env() {
  if [[ -f "$WORK/secrets.env" ]]; then echo "$WORK/secrets.env"; return; fi
  local f; f=$(mktemp)
  printf '%s=unused\n' DEMO_MYSQL_ROOT_PASSWORD DEMO_MYSQL_LEDGER_PASSWORD DEMO_MYSQL_SCF_CORE_PASSWORD \
    DEMO_MYSQL_RECONCILE_PASSWORD DEMO_S3_ACCESS_KEY DEMO_S3_SECRET_KEY DEMO_CLICKHOUSE_PASSWORD > "$f"
  echo "$f"
}
# Process start time in clock ticks since boot: with the PID it identifies one process for good.
start_time() { [[ -r "/proc/$1/stat" ]] && sed 's/.*) //' "/proc/$1/stat" | cut -d' ' -f20; }
if [[ "${1:-}" == down ]]; then
  command -v docker >/dev/null || die "docker is required"
  # Signal only processes that are still ours: a saved PID may have been reused, so the kernel start time
  # (field 22 of /proc/<pid>/stat) saved with it must match too.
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
JAVA25=$JAVA_HOME/bin/java
JAVA21=$JAVA21_HOME/bin/java

mkdir -p "$WORK"
chmod 700 "$WORK"
PIDS=()

cleanup() {
  local status=$?
  if [[ "${KEEP:-0}" == 1 && $status == 0 ]]; then
    printf '\nKEEP=1: services and dependencies keep running (pids in %s/pids). Stop: make demo-p1-down\n' "$WORK"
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
    printf 'FISCO cleanup failed, retry make demo-p1-down\n' >&2
    (( status != 0 )) || exit "$chain_status"
  fi
}

trap cleanup EXIT

# ---------------------------------------------------------------------------------------------- build
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  say "0. Build (services on JDK 25, Flink job on JDK 21)"
  "$MVN" -B -ntp -q install -DskipTests \
    -pl services/ledger,services/scf-core,services/reconcile,services/iot-ingest,tools/device-sim,tools/demo -am
  JAVA_HOME=$JAVA21_HOME "$MVN" -B -ntp -q -f "$ROOT/flink-jobs/pom.xml" package -DskipTests
  # Flink itself is "provided" (the cluster image has it); a local run needs it on the class path.
  JAVA_HOME=$JAVA21_HOME "$MVN" -B -ntp -q -f "$ROOT/flink-jobs/pom.xml" dependency:build-classpath \
    -Dmdep.includeScope=provided -Dmdep.outputFile="$WORK/flink.classpath"
fi
jar_of() { ls "$ROOT/$1"/target/*-0.1.0-SNAPSHOT.jar | grep -v original | head -1; }

# ---------------------------------------------------------------------------------------------- secrets
rand() { head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c "${1:-24}"; }
umask 077
cat > "$WORK/secrets.env" <<EOF
DEMO_MYSQL_ROOT_PASSWORD=$(rand)
DEMO_MYSQL_LEDGER_PASSWORD=$(rand)
DEMO_MYSQL_SCF_CORE_PASSWORD=$(rand)
DEMO_MYSQL_RECONCILE_PASSWORD=$(rand)
DEMO_S3_ACCESS_KEY=demo$(rand 12)
DEMO_S3_SECRET_KEY=$(rand 32)
DEMO_CLICKHOUSE_PASSWORD=$(rand)
TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN=$(rand 48)
EOF
umask 022
set -a; . "$WORK/secrets.env"; set +a

# ---------------------------------------------------------------------------------------------- dependencies
say "1. Throwaway dependencies (MySQL, Redis, Kafka, EMQX, SeaweedFS, ClickHouse)"
"${COMPOSE[@]}" --env-file "$WORK/secrets.env" up -d --wait --quiet-pull >/dev/null
"${COMPOSE[@]}" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --create \
  --if-not-exists --topic "$IOT_ENV.trustscf.iot.telemetry" --partitions 1 --replication-factor 1 >/dev/null 2>&1 \
  || die "could not create the Kafka topic"
# scf-core's business events (T111). Created up front: this broker does not auto-create topics, and a
# consumer that subscribed before its topic existed would only notice it at its next metadata refresh.
for t in order-events receivable-state-changed; do
  "${COMPOSE[@]}" exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --create \
    --if-not-exists --topic "$IOT_ENV.trustscf.scf.$t" --partitions 1 --replication-factor 1 >/dev/null 2>&1 \
    || die "could not create the Kafka topic $IOT_ENV.trustscf.scf.$t"
done
ch() { # credentials through a curl config on stdin, never the command line (/proc/<pid>/cmdline)
  printf 'user = "trustscf:%s"\n' "$DEMO_CLICKHOUSE_PASSWORD" | \
    curl -fsS -K - "http://127.0.0.1:18123/?database=trustscf" --data-binary "$1"
}
ch "$(cat "$ROOT/flink-jobs/src/main/resources/clickhouse/iot_telemetry_raw.sql")"
ch "$(cat "$ROOT/flink-jobs/src/main/resources/clickhouse/iot_batch_anchor.sql")"
info "all healthy; Kafka topics ($IOT_ENV.trustscf.iot.telemetry, $IOT_ENV.trustscf.scf.*) and ClickHouse tables created"

# ---------------------------------------------------------------------------------------------- services
start_service() { # name port extra-env...
  local name=$1 port=$2; shift 2
  local jvm=()
  [[ "$name" != ledger ]] || jvm=("${LEDGER_JVM[@]}")
  env SERVER_PORT="$port" SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=16379 "$@" \
    "$JAVA25" -Xmx384m "${jvm[@]}" -jar "$(jar_of "services/$name")" > "$WORK/$name.log" 2>&1 &
  PIDS+=($!)
}
wait_ready() { # name port
  for _ in $(seq 1 120); do
    curl -fsS "http://127.0.0.1:$2/readyz" >/dev/null 2>&1 && { info "$1 ready on :$2"; return; }
    sleep 1
  done
  die "$1 did not become ready, see $WORK/$1.log"
}
mysql_env() { # database password
  echo SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:13306/$1" SPRING_DATASOURCE_USERNAME="$1" \
    SPRING_DATASOURCE_PASSWORD="$2"
}

start_demo_chain
say "2. Services: ledger ($CHAIN_MODE chain) and iot-ingest"
# shellcheck disable=SC2046
start_service ledger $PORT_LEDGER $(mysql_env trustscf_ledger "$DEMO_MYSQL_LEDGER_PASSWORD") \
  "${LEDGER_ENV[@]}"
start_service iot-ingest $PORT_INGEST TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 \
  TRUSTSCF_IOT_MQTT_HOST=127.0.0.1 TRUSTSCF_IOT_MQTT_PORT=11883
INGEST_PID=${PIDS[-1]}
wait_ready ledger $PORT_LEDGER
wait_ready iot-ingest $PORT_INGEST

# ---------------------------------------------------------------------------------------------- IoT
S3_ENV=(TRUSTSCF_ENV=$IOT_ENV S3_ENDPOINT=http://127.0.0.1:18333 S3_ACCESS_KEY="$DEMO_S3_ACCESS_KEY"
        S3_SECRET_KEY="$DEMO_S3_SECRET_KEY" TRUSTSCF_LEDGER_URL=$LEDGER_URL)
FLINK_CP="$ROOT/flink-jobs/target/flink-jobs-0.1.0-SNAPSHOT.jar:$(cat "$WORK/flink.classpath")"

say "A. Shipment $BATCH on the road: $DEVICES devices report signed readings for ${READINGS}s"
env "${S3_ENV[@]}" KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 CLICKHOUSE_URL=http://127.0.0.1:18123 \
  CLICKHOUSE_USER=trustscf CLICKHOUSE_PASSWORD="$DEMO_CLICKHOUSE_PASSWORD" \
  ANCHOR_WINDOW=PT1M WATERMARK_OUT_OF_ORDERNESS=PT5S SOURCE_IDLENESS=PT10S CHECKPOINT_INTERVAL_MS=5000 \
  "$JAVA21" -Xmx768m -cp "$FLINK_CP" io.github.yitingzhiqi.trustscf.flink.iot.IotBatchAnchorJob \
  > "$WORK/flink-job.log" 2>&1 &
FLINK_PID=$!
PIDS+=("$FLINK_PID")
info "Flink job started locally (1-minute windows instead of 10 so the demo is short)"
rm -f "$WORK/device-sim-state.properties"
"$JAVA25" -jar "$(jar_of tools/device-sim)" --env $IOT_ENV --devices "$DEVICES" --devices-per-batch "$DEVICES" \
  --interval 1s --readings "$READINGS" --transport-end --mqtt-host 127.0.0.1 --mqtt-port 11883 \
  --ingest-url "http://127.0.0.1:$PORT_INGEST" --state-file "$WORK/device-sim-state.properties" \
  > "$WORK/device-sim.log" 2>&1 || die "device simulator failed, see $WORK/device-sim.log"
info "[A1] $((DEVICES * READINGS)) signed readings published over MQTT, verified and forwarded to Kafka by iot-ingest"

windows() {
  ch "SELECT batch_id, formatDateTime(window_start, '%Y%m%dT%H%iZ'), leaf_count, device_count,
             round(temperature_min, 2), round(temperature_max, 2), excursion_count, merkle_root, anchor_status,
             ifNull(tx_hash, '')
      FROM iot_batch_anchor FINAL WHERE batch_id = '$BATCH' ORDER BY window_start FORMAT TSV"
}
window_coverage() {
  ch "SELECT sum(r.readings),
             sumIf(r.readings, a.anchor_status = 'SUCCEEDED' AND a.leaf_count = r.readings)
      FROM (
          SELECT toStartOfInterval(event_time, INTERVAL 1 MINUTE) AS reading_window, count() AS readings
          FROM iot_telemetry_raw FINAL WHERE batch_id = '$BATCH' GROUP BY reading_window
      ) AS r
      LEFT JOIN (
          SELECT window_start, leaf_count, anchor_status
          FROM iot_batch_anchor FINAL WHERE batch_id = '$BATCH'
      ) AS a ON r.reading_window = a.window_start FORMAT TSV"
}
EXPECTED_READINGS=$((DEVICES * READINGS))
EXPECTED_COVERAGE="$EXPECTED_READINGS"$'	'"$EXPECTED_READINGS"
COVERAGE=
for _ in $(seq 1 90); do
  COVERAGE=$(window_coverage)
  [[ "$COVERAGE" == "$EXPECTED_COVERAGE" ]] && break
  kill -0 "$FLINK_PID" 2>/dev/null || die "Flink job stopped, see $WORK/flink-job.log"
  sleep 2
done
[[ "$COVERAGE" == "$EXPECTED_COVERAGE" ]] ||
  die "expected $EXPECTED_READINGS raw and anchored readings across all windows; got [$COVERAGE], see $WORK/flink-job.log"
WINDOWS=$(windows)
info "[A2] Flink closed all populated event-time windows, wrote the originals to S3 and anchored each Merkle root:"
while IFS=$'\t' read -r b w leaves devices tmin tmax exc root status tx; do
  printf '       %s %s  %3s readings / %s devices  %s..%s C  excursions %s  root %.12s…  %s tx %.18s…\n' \
    "$b" "$w" "$leaves" "$devices" "$tmin" "$tmax" "$exc" "$root" "$status" "$tx"
done <<<"$WINDOWS"
WINDOW=$(awk -F'\t' '$9 == "SUCCEEDED" {print $2; exit}' <<<"$WINDOWS")
info "[A3] ClickHouse iot_telemetry_raw holds all $EXPECTED_READINGS readings of $BATCH for dashboards (T007)"

verify_window() {
  env "${S3_ENV[@]}" "$JAVA21" -cp "$ROOT/flink-jobs/target/flink-jobs-0.1.0-SNAPSHOT.jar:$ROOT/flink-jobs/target/verifier-lib/*" \
    io.github.yitingzhiqi.trustscf.flink.iot.VerifyBatchTool --batch "$BATCH" --window "$WINDOW" --window-size PT1M
}
set +e; VERIFY=$(verify_window 2>&1); CODE=$?; set -e
sed 's/^/       /' <<<"$VERIFY"
[[ $CODE == 0 ]] || die "untouched window $WINDOW did not verify (exit $CODE)"
info "[A4] iot-batch-verify: S3 original of $BATCH/$WINDOW recomputes to the on-chain root"

# Needed no longer: free the memory before the business services start (按需启停).
kill "$FLINK_PID" "$INGEST_PID" 2>/dev/null || true
wait "$FLINK_PID" "$INGEST_PID" 2>/dev/null || true
KEPT=()                                                  # no longer ours to signal
for pid in "${PIDS[@]}"; do [[ "$pid" == "$FLINK_PID" || "$pid" == "$INGEST_PID" ]] || KEPT+=("$pid"); done
PIDS=("${KEPT[@]}")
"${COMPOSE[@]}" --env-file "$WORK/secrets.env" stop emqx >/dev/null 2>&1
info "stopped the Flink job, iot-ingest and EMQX"

# ---------------------------------------------------------------------------------------------- business
say "3. Services: scf-core and reconcile"
# shellcheck disable=SC2046
start_service scf-core $PORT_SCF $(mysql_env trustscf_scf_core "$DEMO_MYSQL_SCF_CORE_PASSWORD") \
  TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 TRUSTSCF_SCF_LEDGER_BASE_URL=$LEDGER_URL TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN="$TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN"
# shellcheck disable=SC2046
start_service reconcile $PORT_RECONCILE $(mysql_env trustscf_reconcile "$DEMO_MYSQL_RECONCILE_PASSWORD") \
  TRUSTSCF_ENV=$IOT_ENV SPRING_KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092 TRUSTSCF_RECONCILE_LEDGER_BASE_URL=$LEDGER_URL
wait_ready scf-core $PORT_SCF
wait_ready reconcile $PORT_RECONCILE

ledger_wait=()
[[ "$CHAIN_MODE" != fisco ]] || ledger_wait=(--ledger-wait "${FISCO_LEDGER_WAIT:-PT180S}")
"$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/demo)" "${ledger_wait[@]}" --batch "$BATCH" --iot-env $IOT_ENV \
  --scf-url "http://127.0.0.1:$PORT_SCF" --reconcile-url "http://127.0.0.1:$PORT_RECONCILE" --ledger-url "$LEDGER_URL" \
  || die "business steps failed"

# ---------------------------------------------------------------------------------------------- tampering (IoT)
say "E. Tampering: someone edits one stored reading of $BATCH/$WINDOW to hide a warm spell"
OBJECT="trustscf-iot/iot-batches/$IOT_ENV/$BATCH/$WINDOW.ndjson"
s3() { # method path [data-file]; credentials go through a curl config on stdin, never the command line
  local extra=()
  [[ -n "${3:-}" ]] && extra=(--data-binary "@$3" -H 'Content-Type: application/x-ndjson')
  printf 'user = "%s:%s"\n' "$DEMO_S3_ACCESS_KEY" "$DEMO_S3_SECRET_KEY" | \
    curl -fsS -K - --aws-sigv4 "aws:amz:us-east-1:s3" -X "$1" "${extra[@]}" "http://127.0.0.1:18333/$2"
}
s3 GET "$OBJECT" > "$WORK/original.ndjson"
FIRST=$(head -1 "$WORK/original.ndjson")
PAYLOAD=$(jq -r .rawPayload <<<"$FIRST" | base64 -d)
EDITED=$(jq -c '.temperature = 3.99' <<<"$PAYLOAD")
info "eventId $(jq -r .eventId <<<"$FIRST"): temperature $(jq .temperature <<<"$PAYLOAD") -> 3.99 (signature left as is)"
{ jq -c --arg p "$(printf '%s' "$EDITED" | base64 -w0)" '.rawPayload = $p' <<<"$FIRST"
  tail -n +2 "$WORK/original.ndjson"; } > "$WORK/tampered.ndjson"
s3 PUT "$OBJECT" "$WORK/tampered.ndjson" >/dev/null
info "overwrote s3://$OBJECT"
set +e; VERIFY=$(verify_window 2>&1); CODE=$?; set -e
sed 's/^/       /' <<<"$VERIFY"
[[ $CODE == 1 ]] || die "tampered window should fail with MISMATCH (exit 1), got exit $CODE"
info "[E1] iot-batch-verify: MISMATCH (exit 1). The chain still holds the original root, so the edit is detected"

report_demo_chain
say "Done: device readings -> Merkle roots on chain -> receivable -> financing -> settlement -> reconciliation,
   and both tampering attempts were caught."
