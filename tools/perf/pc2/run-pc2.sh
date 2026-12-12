#!/usr/bin/env bash
# Run on a remote Docker host or a disposable cloud test session.
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd "$here/../../.." && pwd)
cd "$root"

usage() {
  echo "Usage: $0 <s1|s2|s3|s4|all> [down]" >&2
  exit 2
}

case "${1:-}" in
  s1|s2|s3|s4) scenarios=("$1") ;;
  all) scenarios=(s1 s2 s3 s4) ;;
  *) usage ;;
esac
if (( $# > 2 )) || [[ -n "${2:-}" && "$2" != down ]]; then
  usage
fi

export IMAGE_PREFIX=${IMAGE_PREFIX:-}
export PC2_JAVA_IMAGE="${IMAGE_PREFIX}eclipse-temurin:25.0.5.1_2-jre-noble"
export PC2_APP_CPUSET=${APP_CPUSET-0-2}
export PC2_K6_CPUSET=${K6_CPUSET-3}
export PC2_CONTAINER_USER
PC2_CONTAINER_USER="$(id -u):$(id -g)"
k6_image="${IMAGE_PREFIX}grafana/k6:2.4.0"
maven_image="${IMAGE_PREFIX}maven:3.9.11-eclipse-temurin-25-noble"
tools_jar="$root/tools/perf/pc2-tools/target/pc2-tools-0.1.0-SNAPSHOT.jar"
sim_jar="$root/tools/device-sim/target/device-sim-0.1.0-SNAPSHOT.jar"
recon_jar="$root/tools/recon-datagen/target/recon-datagen-0.1.0-SNAPSHOT.jar"

project_for() { printf 'trustscf-pc2-%s' "$1"; }
compose() {
  docker compose --env-file /dev/null -f "$here/compose-pc2.yml" \
    --project-name "$(project_for "$scenario")" --profile "$scenario" "$@"
}

# Generate alphanumeric secrets without writing an env file. Down needs values only for
# Compose interpolation. Do not allow inherited values to select other DB accounts.
set_passwords() {
  export PC2_MYSQL_ROOT_PASSWORD
  PC2_MYSQL_ROOT_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
  export PC2_MYSQL_LEDGER_PASSWORD='' PC2_MYSQL_SCF_CORE_PASSWORD=''
  export PC2_MYSQL_RECONCILE_PASSWORD='' PC2_MYSQL_LLM_GATEWAY_PASSWORD=''
  if [[ "$scenario" == s2 || "$scenario" == s3 ]]; then
    PC2_MYSQL_LEDGER_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
  fi
  case "$scenario" in
    s2) PC2_MYSQL_SCF_CORE_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n') ;;
    s3) PC2_MYSQL_RECONCILE_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n') ;;
    s4) PC2_MYSQL_LLM_GATEWAY_PASSWORD=$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n') ;;
  esac
  export PC2_INTERNAL=false PC2_MYSQL_INIT_SCRIPT=
  PC2_MYSQL_INIT_SCRIPT="$root/deploy/compose/mysql/init/02-service-accounts.sh"
  if [[ "$scenario" == s4 ]]; then PC2_INTERNAL=true; fi
}

# Serialize runs from this checkout, including explicit cleanup, to protect its project names.
exec 9>"${TMPDIR:-/tmp}/trustscf-pc2.lock"
flock -n 9 || { echo "Another PC-2 command is active" >&2; exit 1; }
if [[ "${2:-}" == down ]]; then
  for scenario in "${scenarios[@]}"; do
    set_passwords
    compose down --volumes --remove-orphans
  done
  exit
fi

for command in docker jq git free timeout flock; do
  command -v "$command" >/dev/null || { echo "Missing required command: $command" >&2; exit 1; }
done
free -m
docker ps --format 'table {{.Names}}\t{{.Image}}\t{{.Status}}'
if (( $(free -m | awk '/^Mem:/ {print $7}') < 3072 )); then
  echo "PC-2 requires at least 3 GiB of available host memory." >&2
  exit 1
fi

smoke=${SMOKE:-0}
sim_interval_ms=1000
rate=100
warmup=120
steady=600
rounds=3
if [[ "$smoke" == 1 ]]; then
  rate=10
  warmup=10
  steady=30
  rounds=1
fi
minimum=$(awk -v rate="$rate" 'BEGIN {printf "%.2f", rate * 0.99}')
stamp=$(date -u +%Y%m%dT%H%M%S%NZ)
results="$here/results/$stamp"
umask 077
mkdir -p "$results"

ensure_image() {
  if ! docker image inspect "$1" >/dev/null 2>&1; then
    docker pull "$1"
  fi
}

modules=(tools/perf/pc2-tools)
services=()
needs_k6=0
for scenario in "${scenarios[@]}"; do
  case "$scenario" in
    s1) services+=(iot-ingest); modules+=(tools/device-sim) ;;
    s2) services+=(scf-core ledger); needs_k6=1 ;;
    s3) services+=(reconcile ledger); modules+=(tools/recon-datagen); needs_k6=1 ;;
    s4) services+=(llm-gateway); needs_k6=1 ;;
  esac
done
mapfile -t services < <(printf '%s\n' "${services[@]}" | sort -u)
for service in "${services[@]}"; do modules+=("services/$service"); done

ensure_image "$PC2_JAVA_IMAGE"
if (( needs_k6 )); then ensure_image "$k6_image"; fi
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  module_list=$(IFS=,; echo "${modules[*]}")
  if [[ "$(java -version 2>&1 | head -n 1 || true)" =~ \"25([.\"]|$) ]]; then
    # MVN_FLAGS follows the repository Makefile convention (a whitespace-delimited list).
    read -r -a flags <<< "${MVN_FLAGS:--B -ntp}"
    ./mvnw "${flags[@]}" -pl "$module_list" -am package -DskipTests -DskipITs
  else
    ensure_image "$maven_image"
    docker run --rm --memory 2g --user "$PC2_CONTAINER_USER" \
      --mount "type=bind,src=$root,dst=/repo" --workdir /repo \
      -e MAVEN_CONFIG=/repo/target/pc2-maven \
      "$maven_image" mvn -B -ntp -Dmaven.repo.local=/repo/target/pc2-maven/repository \
        -pl "$module_list" -am package -DskipTests -DskipITs
  fi
  for service in "${services[@]}"; do
    docker build --pull=false --build-arg "RUNTIME_IMAGE=$PC2_JAVA_IMAGE" \
      --build-arg "JAR=$service-0.1.0-SNAPSHOT.jar" \
      -t "trustscf/$service:pc2" -f deploy/docker/spring-boot-service.Dockerfile "services/$service/target"
  done
fi
for module in "${modules[@]}"; do
  if [[ "$module" == tools/* && ! -s "$module/target/${module##*/}-0.1.0-SNAPSHOT.jar" ]]; then
    echo "Missing executable jar for $module. Build it before using SKIP_BUILD=1." >&2
    exit 1
  fi
done
for service in "${services[@]}"; do docker image inspect "trustscf/$service:pc2" >/dev/null; done

active=0
sampler=
# Invoked by the EXIT trap.
# shellcheck disable=SC2317
cleanup() {
  local status=$?
  trap - EXIT
  if [[ -n "$sampler" ]]; then stop_stats; fi
  if (( active )); then finish_scenario || status=1; fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

finish_scenario() {
  local -a drivers
  mapfile -t drivers < <(docker ps -aq --filter "label=trustscf.pc2.driver=$project")
  if (( ${#drivers[@]} )); then docker rm -f "${drivers[@]}" >/dev/null || return 1; fi
  if [[ "$scenario" == s1 && -d "$directory/private" ]]; then
    rm -rf -- "$directory/private"
  fi
  if [[ "${KEEP:-0}" == 1 ]]; then
    if (( ${#scenarios[@]} > 1 )); then compose stop || return 1; fi
    echo "Kept $project (clean up with make perf-pc2-down S=$scenario)"
  else
    compose down --volumes --remove-orphans || return 1
  fi
  active=0
}

driver() {
  local memory=$1
  shift
  docker run --rm --init --label "trustscf.pc2.driver=$project" \
    --network "${project}_default" --memory "$memory" "${driver_cpuset[@]}" \
    -e 'NO_PROXY=*' -e 'no_proxy=*' "$@"
}

k6() {
  local mode=$1 seconds=$2 label=$3 prefix=$4 output=$5 count=${6:-0}
  local status=0
  driver 512m --user "$PC2_CONTAINER_USER" \
    --mount "type=bind,src=$here/k6,dst=/scripts,readonly" \
    --mount "type=bind,src=$output,dst=/results" \
    --mount "type=bind,src=$directory,dst=/scenario,readonly" \
    -e "MODE=$mode" -e "SECONDS=$seconds" -e "LABEL=$label" -e "PREFIX=$prefix" \
    -e "RATE=$rate" -e "BASE_URL=http://$target:8080" -e "COORDINATOR_URL=http://coordinator:8090" \
    -e "SETUP_VUS=${SETUP_VUS:-16}" -e "SEED_COUNT=$count" \
    -e "PRE_VUS=${PRE_VUS:-}" -e "MAX_VUS=${MAX_VUS:-}" \
    -e DOCS_FILE=/scenario/recon-fixture.json \
    "$k6_image" run --quiet "/scripts/$script" >"$output/$label.k6.log" 2>&1 || status=$?
  if (( status != 0 )); then
    if [[ "$mode" != steady || "$status" != 99 || ! -s "$output/$label.json" ]]; then
      tail -n 25 "$output/$label.k6.log" >&2
      return "$status"
    fi
  fi
}

java_driver() {
  local jar=$1 mount=$2
  shift 2
  driver 384m --user "$PC2_CONTAINER_USER" \
    --mount "type=bind,src=$jar,dst=/opt/tool.jar,readonly" \
    --mount "type=bind,src=$mount,dst=/output" \
    "$PC2_JAVA_IMAGE" java -XX:+UseG1GC -Xmx256m -jar /opt/tool.jar "$@"
}

sim() {
  local count=$1 batch=$2 ingest=$3 log=$4
  timeout --kill-after=15s "$((count + 120))s" \
    docker run --rm --init --label "trustscf.pc2.driver=$project" \
      --network "${project}_default" --memory 384m "${driver_cpuset[@]}" \
      --user "$PC2_CONTAINER_USER" --mount "type=bind,src=$sim_jar,dst=/opt/tool.jar,readonly" \
      --mount "type=bind,src=$state_dir,dst=/state" \
      "$PC2_JAVA_IMAGE" java -XX:+UseG1GC -Xmx256m -jar /opt/tool.jar \
      --devices "$rate" --interval "${sim_interval_ms}ms" --readings "$count" --env pc2 --batch-prefix "$batch" \
      --device-prefix PC2DEV --mqtt-host emqx --ingest-url "$ingest" \
      --state-file /state/device-sim-state.properties >"$log" 2>&1
}

sim_counts() {
  local line
  line=$(awk '/^device-sim: published=[0-9]+ failed=[0-9]+ devices=[0-9]+$/ {line=$0} END {print line}' "$1")
  if [[ "$line" =~ ^device-sim:\ published=([0-9]+)\ failed=([0-9]+)\ devices=([0-9]+)$ ]] &&
    (( BASH_REMATCH[3] == rate )); then
    published=${BASH_REMATCH[1]}
    publish_failed=${BASH_REMATCH[2]}
  else
    echo "Could not read device-sim counters from $1" >&2
    return 1
  fi
}

emqx_metrics() {
  local output=$1
  # EMQX 5.10.6 may exit 1 after printing metrics. The observer validates the counter in stdout.
  compose exec -T emqx /opt/emqx/bin/emqx ctl broker metrics | awk '/dropped|delivery/' >"$output" ||
    { [[ -s "$output" ]] || echo "Could not collect EMQX metrics in $output" >&2; }
}

row_counts() {
  local output=$1
  # Count each table exactly using the MySQL password already in the container, never from the host.
  compose exec -T mysql bash -s -- "${databases[@]}" >"$output" <<'SQL_SCRIPT'
set -euo pipefail
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
for db in "$@"; do
  mysql -N -B -uroot "$db" -e "
    SELECT CONCAT('SELECT ', QUOTE(TABLE_NAME), ', COUNT(*) FROM ', CHAR(96), TABLE_NAME, CHAR(96), ';')
    FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'
    ORDER BY TABLE_NAME;
  " | mysql -N -B -uroot "$db" | while IFS= read -r row; do printf '%s\t%s\n' "$db" "$row"; done
done
SQL_SCRIPT
  [[ -s "$output" ]]
}

capture_environment() {
  local container
  {
    printf 'git=%s\n' "$(git rev-parse HEAD)"
    printf 'cores=%s\n' "$(nproc)"
    uname -srv
    free -m
    docker version --format 'docker client={{.Client.Version}} server={{.Server.Version}}'
    printf 'driver cpuset=%s k6=%s java=%s\n' "$PC2_K6_CPUSET" "$k6_image" "$PC2_JAVA_IMAGE"
    printf 'driver memory: k6=512m, Java=384m; Java=-XX:+UseG1GC -Xmx256m\n'
    for container in $(compose ps -q); do
      docker inspect --format '{{.Name}} image={{.Config.Image}} id={{.Image}} memory={{.HostConfig.Memory}} nanoCPUs={{.HostConfig.NanoCpus}} cpuset={{.HostConfig.CpusetCpus}}' "$container"
    done
    for service in "$target" "${ledger[@]}"; do
      printf '%s JVM=' "$service"
      # Expand the variables inside the service container.
      # shellcheck disable=SC2016
      compose exec -T "$service" sh -c 'printf "%s %s\n" "$JAVA_TOOL_OPTIONS" "$JAVA_OPTS"'
    done
  } >"$1"
}

start_stats() {
  local output=$1
  (
    exec 9>&-
    trap 'exit 0' TERM
    local next_sample=$SECONDS
    while :; do
      local -a ids
      mapfile -t ids < <(
        docker ps -q --filter "label=com.docker.compose.project=$project"
        docker ps -q --filter "label=trustscf.pc2.driver=$project"
      )
      date -u +%FT%TZ
      if (( ${#ids[@]} )); then
        docker stats --no-stream --format '{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' "${ids[@]}" || true
      fi
      next_sample=$((next_sample + 10))
      if (( next_sample > SECONDS )); then
        sleep "$((next_sample - SECONDS))" &
        wait "$!"
      fi
    done
  ) >"$output" 2>&1 &
  sampler=$!
}

stop_stats() {
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  sampler=
}

seed_recon() {
  local batch
  java_driver "$recon_jar" "$directory" --orders 20 --inject none --ledger-url none \
    --reconcile-url none --out /output/recon-fixture.json >"$directory/fixture.log" 2>&1
  # Keep the original generated relationships, while reusing each template in a separate batch.
  jq -e '
    .documents | group_by(.docType) |
    if length == 4 and all(.[]; length == 20) then
      (map(sort_by(.docNo)) | sort_by(
        .[0].docType as $type | ["ORDER","RECEIPT","INVOICE","PAYMENT"] | index($type)
      )) as $groups |
      {documents: [range(0; 20) as $i | range(0; 4) as $g | $groups[$g][$i]]}
    else error("Expected a four-way fixture of 20 orders") end
  ' "$directory/recon-fixture.json" >"$directory/recon-k6.json"
  mv "$directory/recon-k6.json" "$directory/recon-fixture.json"

  local -a jobs=()
  local status=0 pid
  for (( batch=0; batch<100; batch++ )); do
    java_driver "$recon_jar" "$directory" --batch "pc2-seed-$batch" --orders 20 --seed "$((42 + batch))" \
      --inject none --ledger-url http://ledger:8080 --reconcile-url http://reconcile:8080 \
      --run >"$directory/seed-$batch.log" 2>&1 &
    jobs+=("$!")
    if (( ${#jobs[@]} == 2 || batch == 99 )); then
      for pid in "${jobs[@]}"; do wait "$pid" || status=1; done
      if (( status )); then echo "Reconciliation setup failed. See $directory/seed-*.log." >&2; return 1; fi
      jobs=()
    fi
  done
  k6 seed 0 seed pc2-seed "$directory" 100
}

run_scenario() {
  directory="$results/$scenario"
  project=$(project_for "$scenario")
  mkdir -p "$directory"
  ledger=()
  databases=()
  case "$scenario" in
    s1) target=iot-ingest ;;
    s2) target=scf-core; script=s2-scf.js; ledger=(ledger)
      databases=(trustscf_scf_core trustscf_ledger) ;;
    s3) target=reconcile; script=s3-reconcile.js; ledger=(ledger)
      databases=(trustscf_reconcile trustscf_ledger) ;;
    s4) target=llm-gateway; script=s4-llm-gateway.js
      databases=(trustscf_llm_gateway) ;;
  esac
  driver_cpuset=()
  if [[ -n "$PC2_K6_CPUSET" ]]; then driver_cpuset=(--cpuset-cpus "$PC2_K6_CPUSET"); fi
  set_passwords
  if [[ -n "$(compose ps -aq)" ]]; then
    echo "$project already exists. Use make perf-pc2-down S=$scenario before rerunning." >&2
    return 1
  fi
  if (( ${#databases[@]} )); then
    install -m 755 "$PC2_MYSQL_INIT_SCRIPT" "$directory/mysql-init.sh"
    PC2_MYSQL_INIT_SCRIPT="$directory/mysql-init.sh"
  fi
  local image images
  images=$(compose config --images | sort -u)
  while IFS= read -r image; do ensure_image "$image"; done <<< "$images"
  active=1
  compose up -d --pull never --wait --wait-timeout 300
  local -a readiness=("http://$target:8080/actuator/health/readiness")
  case "$scenario" in
    s2|s3) readiness+=(http://ledger:8080/actuator/health/readiness http://coordinator:8090/health) ;;
    s4) readiness+=(http://stub:8090/health) ;;
  esac
  java_driver "$tools_jar" "$directory" ready "${readiness[@]}"

  case "$scenario" in
    s1)
      state_dir="$directory/private"
      mkdir -m 700 "$state_dir"
      sim 1 setup http://iot-ingest:8080 "$directory/device-setup.log"
      sim_counts "$directory/device-setup.log"
      ;;
    s2|s3)
      if [[ "$scenario" == s2 ]]; then k6 seed 0 seed pc2-seed "$directory" 10000; else seed_recon; fi
      ;;
  esac

  local round label round_dir begin end published publish_failed service file
  local -a json_paths=()
  local s1_metrics_missing=0 metrics_status
  for (( round=1; round<=rounds; round++ )); do
    label="round-$round"
    round_dir="$directory/$label"
    mkdir "$round_dir"
    if [[ "$scenario" == s1 ]]; then
      sim "$warmup" "warm-$round" none "$round_dir/warmup.log"
      sim_counts "$round_dir/warmup.log"
    else
      if [[ "$scenario" == s2 || "$scenario" == s3 ]]; then
        java_driver "$tools_jar" "$directory" reset http://coordinator:8090/state
      fi
      if [[ "$scenario" == s2 ]]; then
        k6 fixtures 0 fixtures "fixture-$round" "$round_dir" 3000
      fi
      k6 warmup "$warmup" warmup "warm-$round" "$round_dir"
      if [[ "$scenario" == s3 ]]; then
        # Clear partial warmup batches and their ready queue before the new steady prefix.
        java_driver "$tools_jar" "$directory" reset http://coordinator:8090/state
      fi
      row_counts "$round_dir/rows-before.tsv"
    fi
    capture_environment "$round_dir/environment.txt"
    start_stats "$round_dir/docker-stats.log"
    if [[ "$scenario" == s1 ]]; then
      emqx_metrics "$round_dir/emqx-metrics-before.txt"
      begin=$(date +%s%3N)
      sim "$steady" "$label" none "$round_dir/device-sim.log"
      end=$(date +%s%3N)
      sim_counts "$round_dir/device-sim.log"
      sleep 30
      java_driver "$tools_jar" "$round_dir" probe kafka:29092 pc2.trustscf.iot.telemetry \
        "$label" "$begin" "$end" "$published" "$publish_failed" "$((rate * steady))" "$rate" \
        "$sim_interval_ms" "$label" "/output/$label.json" >"$round_dir/probe.log" 2>&1
      emqx_metrics "$round_dir/emqx-metrics-after.txt"
      metrics_status=0
      java_driver "$tools_jar" "$round_dir" observe-s1 "/output/$label.json" \
        "http://iot-ingest:8080/actuator/prometheus" "$minimum" || metrics_status=$?
      if (( metrics_status == 3 )); then
        s1_metrics_missing=1
      elif (( metrics_status != 0 )); then
        return "$metrics_status"
      fi
    else
      k6 steady "$steady" "$label" "$label" "$round_dir"
      row_counts "$round_dir/rows-after.tsv"
    fi
    stop_stats
    for service in "$target" "${ledger[@]}"; do
      compose cp "$service:/tmp/pc2-gc.log" "$round_dir/$service.gc.log"
      [[ -s "$round_dir/$service.gc.log" ]]
    done
    for file in "$label.json" "$label.row.md" environment.txt docker-stats.log; do
      [[ -s "$round_dir/$file" ]]
    done
    json_paths+=("/output/$label/$label.json")
  done

  local status=0
  java_driver "$tools_jar" "$directory" summarize /output/summary.md "$minimum" "${json_paths[@]}" || status=$?
  [[ -s "$directory/summary.md" ]] || return 1
  cat "$directory/summary.md"
  if (( status == 2 )); then
    if [[ "$smoke" != 1 ]] || (( s1_metrics_missing )); then threshold_failed=1; fi
  elif (( status != 0 )); then
    return "$status"
  fi
  finish_scenario
}

threshold_failed=0
for scenario in "${scenarios[@]}"; do run_scenario; done
printf '\nPC-2 results: %s\n' "$results"
exit "$threshold_failed"
