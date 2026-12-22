#!/usr/bin/env bash
# T408: temporary P4 gateway demo. Run on a cloud session or remote host, never on a laptop.
# JDK 25, Docker Compose, curl, jq, and TRUSTSCF_DASHSCOPE_API_KEY are required.
# TRUSTSCF_OPENAI_API_KEY enables F. KEEP=1 retains a successful run; SKIP_BUILD=1 reuses jars.
set +x
set -euo pipefail
umask 077

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DEMO=$ROOT/tools/demo
WORK=$ROOT/target/demo-p4
PORT=38408
DEEPSEEK_PORT=39408
URL=http://127.0.0.1:$PORT
COMPOSE=(docker compose -f "$DEMO/compose-p4.yml" --env-file "$WORK/secrets.env")
MVN=${MVN:-$ROOT/mvnw}
DB=trustscf_llm_gateway
START=$SECONDS

die() { printf 'P4 FAILED %s\n' "$*" >&2; exit 1; }
start_time() { [[ -r "/proc/$1/stat" ]] && sed 's/.*) //' "/proc/$1/stat" | cut -d' ' -f20; }
stop_gateway() {
  local pid started
  [[ -f "$WORK/pid" ]] || return 0
  read -r pid started < "$WORK/pid"
  if [[ "$pid" =~ ^[0-9]+$ && -n "$started" && "$(start_time "$pid")" == "$started" ]]; then
    kill "$pid" 2>/dev/null || true
    for _ in {1..30}; do
      [[ "$(start_time "$pid")" == "$started" ]] || break
      sleep 0.1
    done
    if [[ "$(start_time "$pid")" == "$started" ]]; then
      kill -KILL "$pid" 2>/dev/null || true
    fi
  fi
  rm -f "$WORK/pid"
}
remove_dependencies() {
  "${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1
}

command -v docker >/dev/null || die '[0] Docker is required'
docker compose version >/dev/null || die '[0] Docker Compose is required'
mkdir -p "$ROOT/target"
# Serialize the lifecycle of this Compose project and its fixed loopback ports.
exec 9<"$ROOT/target"
flock -n 9 || die '[0] another P4 lifecycle command is active'
if [[ "${1:-}" == down ]]; then
  if [[ -d "$WORK" ]]; then
    stop_gateway
    remove_dependencies || die '[cleanup] Docker Compose down failed'
    rm -rf -- "$WORK"
  fi
  echo '[cleanup] P4 services, volumes and work directory removed'
  exit 0
fi

command -v curl >/dev/null && command -v jq >/dev/null && command -v openssl >/dev/null \
  || die '[0] curl, jq and openssl are required'
[[ -n "${TRUSTSCF_DASHSCOPE_API_KEY:-}" ]] || die '[0] TRUSTSCF_DASHSCOPE_API_KEY is required'
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/}java
"$JAVA" -XshowSettings:properties -version 2>&1 | grep 'java.specification.version = 25$' >/dev/null   || die '[0] JDK 25 is required'
docker info --format '{{.ServerVersion}}' >/dev/null 2>&1 || die '[0] Docker daemon is unavailable'
if (exec 3<>"/dev/tcp/127.0.0.1/$DEEPSEEK_PORT") 2>/dev/null; then
  die '[0] the DeepSeek fault simulation port is listening'
fi
mkdir "$WORK" || die '[0] existing P4 work directory; run make demo-p4-down first'
root_password=$(openssl rand -hex 24)
gateway_password=$(openssl rand -hex 24)
printf 'P4_DEMO_MYSQL_ROOT_PASSWORD=%s\nP4_DEMO_MYSQL_LLM_GATEWAY_PASSWORD=%s\n' \
  "$root_password" "$gateway_password" > "$WORK/secrets.env"
unset root_password gateway_password

cleanup() {
  local status=$?
  if [[ "${KEEP:-0}" == 1 && $status == 0 ]]; then
    printf '[cleanup] KEEP=1. Stop with make demo-p4-down\n'
  else
    stop_gateway
    if ! remove_dependencies; then
      printf 'P4 FAILED [cleanup] Docker Compose down failed; retry make demo-p4-down\n' >&2
      exit 1
    fi
    rm -rf -- "$WORK"
    echo '[cleanup] P4 services, volumes and work directory removed'
  fi
  printf 'P4 elapsed: %ss\n' "$((SECONDS - START))"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

cd "$ROOT"
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  "$MVN" ${MVN_FLAGS:--B -ntp} -q package -DskipTests -pl services/llm-gateway,tools/demo -am \
    || die '[0] building the demo jars failed'
fi
GATEWAY_JAR=$ROOT/services/llm-gateway/target/llm-gateway-0.1.0-SNAPSHOT.jar
DRIVER_JAR=$DEMO/target/demo-p1-0.1.0-SNAPSHOT.jar
[[ -r "$GATEWAY_JAR" && -r "$DRIVER_JAR" ]] || die '[0] missing jar; build once without SKIP_BUILD=1'

# The container runs the init script as mysql, even if the checkout set umask 077.
install -m 0755 "$ROOT/deploy/compose/mysql/init/02-service-accounts.sh" "$WORK/02-service-accounts.sh" \
  || die '[0] could not stage the MySQL account script'
echo '[0] Starting temporary MySQL and Redis'
"${COMPOSE[@]}" up -d --wait --quiet-pull > "$WORK/compose.log" 2>&1 || {
  # Compose's own error is useful when registry access is unavailable. Never dump its environment/config.
  sed -E '/([Pp]assword|[Ss]ecret|[Tt]oken|[Aa]uthorization)/d' "$WORK/compose.log" >&2
  die '[0] MySQL or Redis did not start'
}
# shellcheck disable=SC1091
source "$WORK/secrets.env"
(
  exec 9<&-
  export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=$PORT
  export SPRING_CONFIG_ADDITIONAL_LOCATION="file:$DEMO/p4/gateway-demo.yml"
  export SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=37379
  export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:34306/$DB?allowPublicKeyRetrieval=true&sslMode=DISABLED"
  export SPRING_DATASOURCE_USERNAME=$DB SPRING_DATASOURCE_PASSWORD=$P4_DEMO_MYSQL_LLM_GATEWAY_PASSWORD
  export TRUSTSCF_LLM_GATEWAY_DEEPSEEK_BASE_URL=http://127.0.0.1:$DEEPSEEK_PORT
  export TRUSTSCF_DEEPSEEK_API_KEY=demo-not-a-key
  export TRUSTSCF_LLM_GATEWAY_BILLING_SPOOL_DIRECTORY=$WORK/usage-spool
  exec "$JAVA" -Xmx384m -jar "$GATEWAY_JAR"
) > "$WORK/gateway.log" 2>&1 &
pid=$!
printf '%s %s\n' "$pid" "$(start_time "$pid")" > "$WORK/pid"

healthy() { curl -fsS --max-time 2 "$URL/actuator/health" 2>/dev/null | jq -e '.status == "UP"' >/dev/null; }
for _ in {1..90}; do
  healthy && break
  kill -0 "$pid" 2>/dev/null || die '[0] gateway exited before becoming healthy'
  sleep 1
done
healthy || die '[0] actuator health is not UP'
mysql_query() {
  "${COMPOSE[@]}" exec -T mysql sh -c \
    'MYSQL_PWD=$MYSQL_LLM_GATEWAY_PASSWORD exec mysql -h127.0.0.1 -utrustscf_llm_gateway -NB trustscf_llm_gateway' <<< "$1"
}
[[ "$(mysql_query "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='llm_usage_record'" 2>/dev/null)" == 1 ]] \
  || die '[0] Flyway did not create llm_usage_record'
echo '[0] PASS actuator UP; Flyway created llm_usage_record'

export TRUSTSCF_AI_GATEWAY_ENABLED=true TRUSTSCF_AI_GATEWAY_URL=$URL TRUSTSCF_AI_GATEWAY_CALLER_ID=demo-modelclient
"$JAVA" -Dstdout.encoding=UTF-8 -jar "$DRIVER_JAR" p4 "$WORK" > "$WORK/driver.log" 2>&1 \
  || { cat "$WORK/driver.log"; die 'driver did not pass'; }
# Export every column of every row into the private work directory. grep -q runs only after
# the export succeeds, so a mysql failure or a SIGPIPE cannot be mistaken for a clean table.
mysql_query 'SELECT * FROM llm_usage_record' > "$WORK/usage.tsv" 2>/dev/null || die '[D] unable to read full usage table'
[[ -s "$WORK/pii-patterns" ]] || die '[D] missing synthetic test values'
for file in "$WORK/gateway.log" "$WORK/usage.tsv"; do
  found=0
  grep -Fqf "$WORK/pii-patterns" "$file" || found=$?
  [[ $found == 1 ]] || die "[D] $(basename "$file") contains an original value or could not be checked"
done
rm -f "$WORK/usage.tsv" "$WORK/pii-patterns"
echo '[D] PASS full gateway log and usage table contain none of the originals'
cat "$WORK/driver.log"
