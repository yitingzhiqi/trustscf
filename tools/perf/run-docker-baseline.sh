#!/usr/bin/env bash
# Runs an HTTP baseline with k6 against a TrustSCF service container on one Docker host (T012).
# Both the target and k6 run on the remote host (AGENTS.md 5.1), on a private bridge network, with no
# published ports. Everything is removed afterwards, also on Ctrl-C or failure.
#
# Usage (on the Docker host, from the repo root):
#   IMAGE=trustscf/vm-web:dev tools/perf/run-docker-baseline.sh
#
# Parameters (environment variables, all optional except IMAGE):
#   IMAGE          target image (built from deploy/docker/spring-boot-service.Dockerfile)
#   TARGET_PATH    endpoint under test                    (default /api/runtime)
#   EXPECT_BODY    substring each response must contain   (default "virtualThread":true)
#   HEALTH_PATH    readiness probe path                   (default /actuator/health)
#   APP_MEM        target container memory limit          (default 384m)
#   APP_CPUSET     CPUs for the target, docker --cpuset-cpus syntax; empty = no pinning (default 0)
#   APP_JAVA_OPTS  extra JVM flags passed as JAVA_OPTS    (default empty)
#   K6_IMAGE       k6 image                               (default grafana/k6:2.4.0)
#   K6_MEM         k6 container memory limit              (default 256m)
#   K6_CPUSET      CPUs for k6; empty = no pinning        (default 1)
#   WARMUP_RATE / WARMUP_DURATION  JIT warm-up, not reported (default 500 / 60s)
#   RATES          space-separated steady rates in req/s  (default "500 1000 2000 3000 4000 5000")
#   DURATION       duration of each steady step           (default 30s)
#   COOLDOWN       pause between steps, seconds           (default 5)
#   PRE_VUS        k6 VUs allocated before each step      (default 200)
#   MAX_VUS        k6 VU ceiling per step                 (default 400)
#   P95_MS P99_MS MAX_ERROR_RATE MAX_DROP_RATE  pass/fail thresholds per step (defaults in k6/http-baseline.js)
#   RESULTS_DIR    output directory  (default tools/perf/results/<UTC timestamp>, git-ignored)
#   NAME_PREFIX    container/network name prefix          (default trustscf-perf)
#
# Output: RESULTS_DIR/environment.md, results.md (Markdown table), one JSON summary per step,
# docker-stats.log (target/k6 CPU and memory sampled every 2 s) and target.log.
set -euo pipefail

: "${IMAGE:?IMAGE is required, e.g. IMAGE=trustscf/vm-web:dev}"
TARGET_PATH="${TARGET_PATH:-/api/runtime}"
EXPECT_BODY="${EXPECT_BODY-\"virtualThread\":true}"
HEALTH_PATH="${HEALTH_PATH:-/actuator/health}"
APP_MEM="${APP_MEM:-384m}"
APP_CPUSET="${APP_CPUSET-0}"
APP_JAVA_OPTS="${APP_JAVA_OPTS:-}"
K6_IMAGE="${K6_IMAGE:-grafana/k6:2.4.0}"
K6_MEM="${K6_MEM:-256m}"
K6_CPUSET="${K6_CPUSET-1}"
WARMUP_RATE="${WARMUP_RATE:-500}"
WARMUP_DURATION="${WARMUP_DURATION:-60s}"
RATES="${RATES:-500 1000 2000 3000 4000 5000}"
DURATION="${DURATION:-30s}"
COOLDOWN="${COOLDOWN:-5}"
PRE_VUS="${PRE_VUS:-200}"
MAX_VUS="${MAX_VUS:-400}"
NAME_PREFIX="${NAME_PREFIX:-trustscf-perf}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RESULTS_DIR="${RESULTS_DIR:-${SCRIPT_DIR}/results/$(date -u +%Y%m%dT%H%M%SZ)}"
NET="${NAME_PREFIX}-net"
APP="${NAME_PREFIX}-target"
K6="${NAME_PREFIX}-k6"

for rate in ${RATES}; do
  [[ "${rate}" =~ ^[1-9][0-9]*$ ]] || { echo "RATES must be positive integers, got '${rate}'" >&2; exit 2; }
done
[[ "${COOLDOWN}" =~ ^[0-9]+$ ]] || { echo "COOLDOWN must be a whole number of seconds" >&2; exit 2; }

cpuset_flag() { [[ -n "$1" ]] && printf -- '--cpuset-cpus=%s' "$1" || true; }

STATS_PID=""
cleanup() {
  [[ -n "${STATS_PID}" ]] && kill "${STATS_PID}" 2>/dev/null || true
  docker logs "${APP}" >"${RESULTS_DIR}/target.log" 2>&1 || true
  docker rm -f "${K6}" "${APP}" >/dev/null 2>&1 || true
  docker network rm "${NET}" >/dev/null 2>&1 || true
}

mkdir -p "${RESULTS_DIR}"
# k6 runs as an unprivileged user inside its image and writes its summaries here.
chmod 0777 "${RESULTS_DIR}"
if grep -qx -e "${APP}" -e "${K6}" <<<"$(docker ps -a --format '{{.Names}}')"; then
  echo "Containers named ${APP}/${K6} already exist; another run may be in progress." >&2
  exit 3
fi
trap cleanup EXIT
# On a signal, stop the series with the conventional status; the EXIT trap then cleans up. Without the
# explicit exit, bash would resume after the handler and keep running steps against removed containers.
trap 'exit 130' INT
trap 'exit 143' TERM

docker network create "${NET}" >/dev/null
# shellcheck disable=SC2046
docker run -d --name "${APP}" --network "${NET}" --memory "${APP_MEM}" --memory-swap "${APP_MEM}" \
  $(cpuset_flag "${APP_CPUSET}") -e JAVA_OPTS="${APP_JAVA_OPTS}" "${IMAGE}" >/dev/null

k6_run() { # $1 = label, rest = extra -e flags
  local label="$1"; shift
  # shellcheck disable=SC2046
  docker run --rm --name "${K6}" --network "${NET}" --memory "${K6_MEM}" --memory-swap "${K6_MEM}" \
    $(cpuset_flag "${K6_CPUSET}") \
    -v "${SCRIPT_DIR}/k6:/scripts:ro" -v "${RESULTS_DIR}:/results" \
    -e BASE_URL="http://${APP}:8080" -e TARGET_PATH="${TARGET_PATH}" -e EXPECT_BODY="${EXPECT_BODY}" \
    -e LABEL="${label}" -e OUT_DIR=/results -e PRE_VUS="${PRE_VUS}" -e MAX_VUS="${MAX_VUS}" \
    -e P95_MS="${P95_MS:-}" -e P99_MS="${P99_MS:-}" -e MAX_ERROR_RATE="${MAX_ERROR_RATE:-}" \
    -e MAX_DROP_RATE="${MAX_DROP_RATE:-}" \
    "$@" "${K6_IMAGE}" run --quiet --no-color /scripts/http-baseline.js
}

echo "Waiting for ${APP} to become healthy..."
started=$(date +%s)
for _ in $(seq 1 90); do
  if k6_run probe -e PROFILE=smoke -e TARGET_PATH="${HEALTH_PATH}" -e EXPECT_BODY='"UP"' >/dev/null 2>&1; then
    break
  fi
  if [[ "$(docker inspect -f '{{.State.Running}}' "${APP}")" != "true" ]]; then
    echo "Target container exited:" >&2; docker logs "${APP}" >&2 || true; exit 4
  fi
  sleep 2
done
k6_run probe -e PROFILE=smoke -e TARGET_PATH="${HEALTH_PATH}" -e EXPECT_BODY='"UP"' >/dev/null \
  || { echo "Target never became healthy" >&2; exit 4; }
echo "Healthy after $(( $(date +%s) - started ))s"
# ---- Environment record (reproducibility, see docs/perf/README.md) ----
{
  echo "# Environment"
  echo
  echo "- date_utc: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "- git_commit: $(git -C "${SCRIPT_DIR}" rev-parse --short HEAD 2>/dev/null || echo unknown)"
  echo "- host_kernel: $(uname -sr)"
  echo "- host_cpu: $(nproc) x $(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | sed 's/^ *//')"
  echo "- host_mem_total: $(awk '/MemTotal/ {printf "%.1f GiB", $2/1048576}' /proc/meminfo)"
  echo "- host_mem_available_before: $(awk '/MemAvailable/ {printf "%.1f GiB", $2/1048576}' /proc/meminfo)"
  echo "- host_loadavg_before: $(cut -d' ' -f1-3 /proc/loadavg)"
  echo "- other_running_containers: $(docker ps --format '{{.Names}}' | grep -v -e "^${APP}$" -e "^${K6}$" | tr '\n' ' ')"
  echo "- docker: $(docker version --format '{{.Server.Version}}')"
  echo "- target_image: ${IMAGE} ($(docker image inspect -f '{{.Id}}' "${IMAGE}" | cut -c8-19))"
  echo "- target_limits: mem=${APP_MEM} cpuset=${APP_CPUSET:-none} JAVA_OPTS=${APP_JAVA_OPTS:-none}"
  echo "- k6_image: ${K6_IMAGE} ($(docker run --rm "${K6_IMAGE}" version | head -1))"
  echo "- k6_limits: mem=${K6_MEM} cpuset=${K6_CPUSET:-none} pre_vus=${PRE_VUS} max_vus=${MAX_VUS}"
  echo "- endpoint: GET ${TARGET_PATH} (expect body contains ${EXPECT_BODY:-anything})"
  echo "- warmup: ${WARMUP_RATE}/s for ${WARMUP_DURATION}"
  echo "- steps: ${RATES} req/s, ${DURATION} each, ${COOLDOWN}s cooldown"
  echo "- target_runtime: $(k6_run probe -e PROFILE=smoke -e PRINT_BODY=1 2>&1 | sed -n 's/.*BODY \(.*\)" source=console.*/\1/p' | head -1 | sed 's/\\"/"/g')"
} >"${RESULTS_DIR}/environment.md"
rm -f "${RESULTS_DIR}/probe.json" "${RESULTS_DIR}/probe.row.md"
cat "${RESULTS_DIR}/environment.md"

( while true; do
    now=$(date -u +%H:%M:%S)
    docker stats --no-stream --format '{{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}}' 2>/dev/null \
      | grep -e "^${APP} " -e "^${K6} " | sed "s/^/${now} /" || true
    sleep 2
  done ) >"${RESULTS_DIR}/docker-stats.log" &
STATS_PID=$!

echo "Warm-up: ${WARMUP_RATE}/s for ${WARMUP_DURATION}"
k6_run warmup -e PROFILE=steady -e RATE="${WARMUP_RATE}" -e DURATION="${WARMUP_DURATION}" || true

{
  echo "| step | offered rps | achieved rps | requests | p50 ms | p95 ms | p99 ms | max ms | errors | dropped | max VUs | thresholds |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|---|"
} >"${RESULTS_DIR}/results.md"

for rate in ${RATES}; do
  sleep "${COOLDOWN}"
  label="steady-${rate}"
  # A breached threshold exits 99; that is a result to record, not a reason to stop the series.
  k6_run "${label}" -e PROFILE=steady -e RATE="${rate}" -e DURATION="${DURATION}" || true
  if [[ -f "${RESULTS_DIR}/${label}.row.md" ]]; then
    cat "${RESULTS_DIR}/${label}.row.md" >>"${RESULTS_DIR}/results.md"
    rm -f "${RESULTS_DIR}/${label}.row.md"
  else
    echo "| ${label} | ${rate} | k6 produced no summary (crashed or OOM-killed) |||||||||| FAIL |" >>"${RESULTS_DIR}/results.md"
  fi
  if [[ "$(docker inspect -f '{{.State.OOMKilled}} {{.State.Running}}' "${APP}")" != "false true" ]]; then
    echo "Target container stopped or was OOM-killed at ${rate}/s; ending the series." | tee -a "${RESULTS_DIR}/results.md"
    break
  fi
done
rm -f "${RESULTS_DIR}/warmup.row.md"

echo
echo "Results in ${RESULTS_DIR}"
cat "${RESULTS_DIR}/results.md"
