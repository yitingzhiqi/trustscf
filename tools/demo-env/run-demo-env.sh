#!/usr/bin/env bash
set +x
set -uo pipefail
export LC_ALL=C

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT" || exit 1

# One inventory for lifecycle, KEEP health and cleanup. The last column is the
# expected state after the story; cleanup still checks every listed port.
DEMOS_ALL=(p1 p2 p3 p4)
declare -Ar PROJECT=([p1]=trustscf-demo [p2]=trustscf-demo-p2 [p3]=trustscf-demo-p3 [p4]=trustscf-demo-p4)
declare -Ar WORK=([p1]=target/demo-p1 [p2]=target/demo-p2 [p3]=target/demo-p3 [p4]=target/demo-p4)
declare -Ar COMPONENTS=(
    [p1]='ledger:18080:UP scf-core:18081:UP reconcile:18082:UP iot-ingest:18083:stopped emqx::exited'
    [p2]='ledger:28080:UP knowledge:28083:UP'
    [p3]='ledger:38080:UP scf-core:38081:UP reconcile:38082:UP iot-ingest:38083:UP knowledge:38084:UP risk-agent:38085:UP emqx::exited'
    [p4]='llm-gateway:38408:UP fault-simulator:39408:cleanup-only'
)
# make demo-web (T605): gateway-edge and the pages served by vite preview.
WEB_DEMO_PORTS=(38086 38087 38088 4173)
WEB_DEMO_WORK=target/demo-web
FISCO_LABEL=io.github.yitingzhiqi.trustscf.demo.fisco
FISCO_P2P=30330 FISCO_RPC=30220
MODULES=services/ledger,services/scf-core,services/reconcile,services/iot-ingest,services/knowledge,services/risk-agent,services/llm-gateway,tools/device-sim,tools/doc-datagen,tools/demo
FLINK=flink-jobs
FLINK_JAR=$FLINK/target/flink-jobs-0.1.0-SNAPSHOT.jar
MODEL_KEYS=(TRUSTSCF_DASHSCOPE_API_KEY TRUSTSCF_OPENAI_API_KEY TRUSTSCF_ANTHROPIC_API_KEY
            TRUSTSCF_DEEPSEEK_API_KEY)
CONTAINER_FORMAT="{{.Names}}|{{.Label \"com.docker.compose.project\"}}|{{.State}}|{{.Label \"$FISCO_LABEL\"}}|{{.Image}}"
CHAIN_MODE=${CHAIN-memory}
shopt -s nullglob globstar dotglob

say() { printf '%s\n' "$*"; }
error() { say "$*" >&2; }

# Use Bash /dev/tcp to test the same IPv4 loopback clients use.
listening() { (:</dev/tcp/127.0.0.1/"$1") 2>/dev/null; }

start_time() {
    local stat
    local -a fields
    [[ $1 =~ ^[1-9][0-9]*$ ]] || return 1
    { IFS= read -r stat < "/proc/$1/stat"; } 2>/dev/null || return 1
    read -ra fields <<< "${stat##*) }"
    [[ ${fields[0]:-Z} != Z && ${fields[19]:-} =~ ^[0-9]+$ ]] || return 1
    say "${fields[19]}"
}

same_process() {
    [[ $2 =~ ^[0-9]+$ && $(start_time "$1") == "$2" ]]
}

# Only report process IDs. Arguments may contain credentials.
java_demo_processes() {
    local scope=$1 file pid exe arg demo component service port expected found
    for file in /proc/[0-9]*/cmdline; do
        {
            IFS= read -rd '' exe || continue
            [[ ${exe##*/} == java ]] || continue
            found=0
            while IFS= read -rd '' arg; do
                if [[ -z $scope && $arg == *target/demo-p* ]]; then found=1; break; fi
                for demo in "${DEMOS_ALL[@]}"; do
                    [[ -z $scope || $scope == "$demo" ]] || continue
                    if [[ $arg == *"${WORK[$demo]}"* ]]; then found=1; break 2; fi
                    for component in ${COMPONENTS[$demo]}; do
                        IFS=: read -r service port expected <<< "$component"
                        if [[ $expected != cleanup-only && $arg == *"services/$service/target/"*.jar* ]]; then
                            found=1
                            break 3
                        fi
                    done
                done
                if [[ $scope != p4 && ( $arg == *"tools/demo/target/demo-p1-"*.jar* ||
                                        $arg == *"$FLINK_JAR"* ) ]]; then
                    found=1
                    break
                fi
            done
            if (( found )); then
                pid=${file%/cmdline}
                say "${pid##*/}"
            fi
        } < "$file" 2>/dev/null
    done
}

container_inventory() { docker ps -a --format "$CONTAINER_FORMAT" 2>/dev/null; }

fisco_hash() {
    local path hash
    path=$(realpath -m -- "$ROOT/${WORK[$1]}/fisco") || return 1
    hash=$(printf '%s' "$path" | sha256sum) || return 1
    say "${hash%% *}"
}

# Longest project name first so a P2-P4 name never matches the P1 prefix.
container_owner() {
    local name=$1 label=$2 demo project
    for demo in "${DEMOS_ALL[@]}"; do
        if [[ $label == "${PROJECT[$demo]}" ]]; then say "$demo"; return; fi
    done
    for demo in p4 p3 p2 p1; do
        project=${PROJECT[$demo]}
        if [[ $name == "$project" || $name == "$project"-* || $name == "$project"_* ]]; then
            say "$demo"
            return
        fi
    done
}

residue() {
    local demo=$1
    shift
    if [[ -n $demo ]]; then say "$* (make demo-$demo-down)"; else say "$*"; fi
    clean_status=1
}

verify_clean() {
    local scope=${1:-} clean_status=0
    local inventory name project state hash image owner demo kind objects component port
    local work pid started record file scope_hash=
    if [[ -n $scope && $scope != p4 ]]; then scope_hash=$(fisco_hash "$scope"); fi
    if inventory=$(container_inventory); then
        while IFS='|' read -r name project state hash image; do
            [[ -n $name ]] || continue
            if [[ -n $hash ]]; then
                [[ -z $scope || $hash == "$scope_hash" ]] || continue
                owner=
                for demo in p1 p2 p3; do
                    if [[ $hash == "$(fisco_hash "$demo")" ]]; then owner=$demo; break; fi
                done
                residue "$owner" "FISCO container $name ($state)"
                continue
            fi
            owner=$(container_owner "$name" "$project")
            [[ -n $owner && ( -z $scope || $scope == "$owner" ) ]] || continue
            residue "$owner" "Container $name ($state)"
        done <<< "$inventory"
    else
        residue "" "Unable to list Docker containers"
    fi

    for demo in "${DEMOS_ALL[@]}"; do
        [[ -z $scope || $scope == "$demo" ]] || continue
        project=${PROJECT[$demo]}
        work=${WORK[$demo]}
        for kind in volume network; do
            if objects=$(docker "$kind" ls --filter "label=com.docker.compose.project=$project" --format '{{.Name}}' 2>/dev/null); then
                while IFS= read -r name; do
                    [[ -z $name ]] || residue "$demo" "${kind^} $name"
                done <<< "$objects"
            else
                residue "$demo" "Unable to list Docker ${kind}s"
            fi
        done
        for component in ${COMPONENTS[$demo]}; do
            IFS=: read -r _ port _ <<< "$component"
            if [[ -n $port ]] && listening "$port"; then residue "$demo" "Port 127.0.0.1:$port is listening"; fi
        done
        for file in "$work"/{pids,pid,secrets.env,fisco}; do
            if [[ -e $file || -L $file ]]; then residue "$demo" "Path $file"; fi
        done
    done

    if [[ $scope != p4 ]]; then
        for port in "$FISCO_P2P" "$FISCO_RPC"; do
            if listening "$port"; then
                residue "$scope" "FISCO port 127.0.0.1:$port is listening (down targets: demo-p1-down, demo-p2-down, demo-p3-down)"
            fi
        done
    fi
    # The web demo (T605) shares demo-p3's compose project and service ports (checked above under p3); its own
    # gateway, pages and state files are checked here.
    if [[ -z $scope || $scope == p3 ]]; then
        for port in "${WEB_DEMO_PORTS[@]}"; do
            if listening "$port"; then residue p3 "Web demo port 127.0.0.1:$port is listening (down target: demo-web-down)"; fi
        done
        for file in "$WEB_DEMO_WORK"/{pids,secrets.env,fisco}; do
            if [[ -e $file || -L $file ]]; then residue p3 "Path $file (down target: demo-web-down)"; fi
        done
    fi
    # Catch state under other target/demo-p* directories without opening their files.
    if [[ -z $scope ]]; then
        for file in target/demo-p*/{pids,pid,secrets.env,fisco}; do
            case ${file%/*} in
                "${WORK[p1]}"|"${WORK[p2]}"|"${WORK[p3]}"|"${WORK[p4]}") continue ;;
            esac
            if [[ -e $file || -L $file ]]; then residue "" "Path $file"; fi
        done
    fi
    while IFS= read -r pid; do
        [[ -z $pid ]] || residue "$scope" "Java demo process PID $pid is still running (down targets: demo-p1-down through demo-p4-down)"
    done < <(java_demo_processes "$scope")
    for record in "${RECORDED_PIDS[@]}"; do
        read -r demo pid started <<< "$record"
        [[ -z $scope || $scope == "$demo" ]] || continue
        if same_process "$pid" "$started"; then residue "$demo" "Recorded service PID $pid is still running"; fi
    done
    (( clean_status != 0 )) || say "Clean${scope:+ ($scope)}"
    return "$clean_status"
}

health_row() {
    local object=$1 expected=$2 actual=$3 result=$4
    jq -nc --arg demo "$demo" --arg object "$object" --arg expected "$expected" \
        --arg actual "$actual" --arg result "$result" '{$demo, $object, $expected, $actual, $result}'
    if [[ $result == FAIL ]]; then health_status=1; fi
}

check_demo() {
    local demo=$1 inventory=$2 health_status=0
    local containers name service state health expected component port actual pid started file arg count
    local saw_stopped=0 hash chain_hash
    local -a stopped_services=()
    for component in ${COMPONENTS[$demo]}; do
        IFS=: read -r service port expected <<< "$component"
        if [[ $expected == exited ]]; then stopped_services+=("$service"); fi
    done

    # -p selects the project without loading the demo's Compose configuration or secrets.env.
    if containers=$(docker compose -p "${PROJECT[$demo]}" ps --all --format json 2>/dev/null |
        jq -cs '[.[] | if type == "array" then .[] else . end] | .[] |
                 [.Name, .Service, .State, (.Health // "")] | join("|")' -r 2>/dev/null) &&
        [[ -n $containers ]]; then
        while IFS='|' read -r name service state health; do
            if [[ " ${stopped_services[*]} " == *" $service "* ]]; then
                if [[ $state == exited ]]; then
                    health_row "Compose $service ($name)" exited exited EXPECTED_STOPPED
                else
                    health_row "Compose $service ($name)" exited "${state:-unknown}" FAIL
                fi
                saw_stopped=1
            elif [[ $state == running && ( -z $health || $health == healthy ) ]]; then
                health_row "Compose $service ($name)" 'running; healthy if configured' "${state}${health:+/$health}" PASS
            else
                health_row "Compose $service ($name)" 'running; healthy if configured' "${state:-unknown}${health:+/$health}" FAIL
            fi
        done <<< "$containers"
    else
        health_row Compose containers 'unavailable or empty' FAIL
    fi
    if (( ! saw_stopped )); then
        for service in "${stopped_services[@]}"; do health_row "Compose $service" exited missing FAIL; done
    fi

    file=${WORK[$demo]}/pids
    [[ $demo != p4 ]] || file=${WORK[$demo]}/pid
    count=0
    if [[ -r $file ]]; then
        while read -r pid started || [[ -n $pid ]]; do
            (( count += 1 ))
            if same_process "$pid" "$started"; then
                health_row "PID $pid" 'live with matching starttime' live PASS
            else
                health_row "PID ${pid//[^0-9]/}" 'live with matching starttime' 'dead or starttime mismatch' FAIL
            fi
        done < "$file"
    fi
    if (( count == 0 )); then health_row "PID file" 'at least one process' 'missing or empty' FAIL; fi

    for component in ${COMPONENTS[$demo]}; do
        IFS=: read -r service port expected <<< "$component"
        case $expected in
            UP)
                if curl -fsS --max-time 3 "http://127.0.0.1:$port/actuator/health" 2>/dev/null |
                    jq -e '.status == "UP"' >/dev/null 2>&1; then
                    health_row "$service :$port" UP UP PASS
                else
                    health_row "$service :$port" UP 'DOWN or unavailable' FAIL
                fi
                ;;
            stopped)
                actual=stopped
                if listening "$port"; then actual=listening; fi
                if [[ -r $file ]]; then
                    while read -r pid started; do
                        same_process "$pid" "$started" || continue
                        while IFS= read -rd '' arg; do
                            if [[ $arg == *"services/$service/target/"*.jar* ]]; then
                                actual="recorded PID $pid"
                                break
                            fi
                        done 2>/dev/null < "/proc/$pid/cmdline"
                    done < "$file"
                fi
                if [[ $actual == stopped ]]; then
                    health_row "$service :$port" stopped "$actual" EXPECTED_STOPPED
                else
                    health_row "$service :$port" stopped "$actual" FAIL
                fi
                ;;
        esac
    done

    if [[ $demo != p4 && $CHAIN_MODE == fisco ]]; then
        chain_hash=$(fisco_hash "$demo")
        actual=missing
        while IFS='|' read -r name _ state hash _; do
            [[ -n $hash && $hash == "$chain_hash" ]] || continue
            actual=$state
            [[ $state != running ]] || break
        done <<< "$inventory"
        if [[ $actual == running ]]; then
            health_row 'FISCO container' running running PASS
        else
            health_row 'FISCO container' running "$actual" FAIL
        fi
        if listening "$FISCO_RPC"; then
            health_row "FISCO RPC :$FISCO_RPC" reachable reachable PASS
        else
            health_row "FISCO RPC :$FISCO_RPC" reachable unreachable FAIL
        fi
    fi
    return "$health_status"
}

# Outputs newline-delimited health rows for the table and the round's JSON.
check_health() {
    local scope=${1:-} inventory demo name project state found=0 status=0
    local -A present=()
    inventory=$(container_inventory) || { error "Unable to list Docker containers"; return 1; }
    while IFS='|' read -r name project state _; do
        [[ -n $project && $state == running ]] || continue
        present[$project]=1
    done <<< "$inventory"
    for demo in "${DEMOS_ALL[@]}"; do
        [[ -z $scope || $scope == "$demo" ]] || continue
        if [[ ${present[${PROJECT[$demo]}]:-} ]]; then
            found=1
            check_demo "$demo" "$inventory" || status=1
        fi
    done
    if (( ! found )); then
        if [[ -z $scope ]]; then error "无运行中的演示 / No running demos"; return 1; fi
        health_row 'Compose project' 'running' 'no running demo' FAIL
        return 1
    fi
    return "$status"
}

health_table() {
    printf '| Demo | Object | Expected | Actual | Result |\n|---|---|---|---|---|\n'
    jq -r 'def md: gsub("[|]"; "\\\\|"); "| " + ([.demo, .object, .expected, .actual, .result] | map(md) | join(" | ")) + " |"'
}

jdk_version() {
    local home=$1 output
    [[ -n $home && -x $home/bin/java ]] || return 1
    output=$("$home/bin/java" -XshowSettings:properties -version 2>&1) || return 1
    sed -nE 's/^[[:space:]]*java\.version = ([[:alnum:].+-]+)$/\1/p' <<< "$output"
}

memory_kib() {
    local field=$1 key kib unit
    while read -r key kib unit; do
        if [[ $key == "$field:" && $unit == kB ]]; then say "$kib"; return; fi
    done < /proc/meminfo
    return 1
}

disk_kib() {
    df -Pk -- target | awk 'NR == 2 { print $2, $3, $4 }'
}

needs_flink() { [[ $1 == p1 || $1 == p3 ]]; }

preflight() {
    local cmd demo min_mem=${MIN_MEM_GB:-10} min_disk=${MIN_DISK_GB:-15}
    local status=0 available_mem available_disk disk_used

    for cmd in docker curl jq openssl flock; do
        if command -v "$cmd" >/dev/null; then say "$cmd: present"; else
            error "$cmd: missing"
            status=1
        fi
    done
    if docker_version=$(docker info --format '{{.ServerVersion}}' 2>/dev/null) &&
        compose_version=$(docker compose version --short 2>/dev/null); then
        say "Docker: $docker_version; Compose: $compose_version"
    else
        error "Docker daemon or Compose unavailable"
        status=1
    fi
    jdk25=$(jdk_version "${JAVA_HOME:-}") || jdk25=
    jdk21=$(jdk_version "${JAVA21_HOME:-}") || jdk21=
    say "JAVA_HOME: ${jdk25:-missing}; JAVA21_HOME: ${jdk21:-missing}"
    if [[ ${jdk25%%[.+-]*} != 25 ]]; then error "JAVA_HOME must point to JDK 25"; status=1; fi
    if (( build_flink )) && [[ ${jdk21%%[.+-]*} != 21 ]]; then
        error "JAVA21_HOME must point to JDK 21"
        status=1
    fi
    if [[ -n ${TRUSTSCF_DASHSCOPE_API_KEY:-} ]]; then
        say 'TRUSTSCF_DASHSCOPE_API_KEY: present'
    else
        say 'TRUSTSCF_DASHSCOPE_API_KEY: missing'
        for demo in "${selected[@]}"; do
            if [[ $demo != p1 ]]; then error 'DashScope Key is required for P2–P4'; status=1; break; fi
        done
    fi
    if [[ -n ${TRUSTSCF_OPENAI_API_KEY:-} ]]; then say 'TRUSTSCF_OPENAI_API_KEY: present'; else
        say 'TRUSTSCF_OPENAI_API_KEY: missing (optional)'
    fi
    for cmd in "${MODEL_KEYS[@]}"; do
        if [[ ${!cmd-} == *$'\n'* ]]; then error "$cmd must be a single line"; status=1; fi
    done

    available_mem=$(memory_kib MemAvailable) || available_mem=
    memory_total=$(memory_kib MemTotal) || memory_total=
    read -r disk_total disk_used available_disk < <(disk_kib)
    say "Available: ${available_mem:-unknown} KiB memory; ${available_disk:-unknown} KiB disk"
    for cmd in "$min_mem" "$min_disk"; do
        if [[ ! $cmd =~ ^[0-9]{1,7}$ ]]; then
            error 'MIN_MEM_GB and MIN_DISK_GB must be nonnegative integers'
            return 1
        fi
    done
    if [[ ! $available_mem =~ ^[0-9]+$ ]] || (( available_mem < 10#$min_mem * 1024 * 1024 )); then
        error 'Insufficient MemAvailable'
        status=1
    fi
    if [[ ! $available_disk =~ ^[0-9]+$ ]] || (( available_disk < 10#$min_disk * 1024 * 1024 )); then
        error 'Insufficient free disk space for target/'
        status=1
    fi
    if [[ ${SKIP_BUILD:-0} == 1 ]] && (( build_flink )); then
        if [[ ! -r $FLINK_JAR ]]; then
            error "Missing $FLINK_JAR; rerun without SKIP_BUILD"
            status=1
        fi
        for demo in "${selected[@]}"; do
            if needs_flink "$demo" && [[ ! -s ${WORK[$demo]}/flink.classpath ]]; then
                error "Missing ${WORK[$demo]}/flink.classpath; rerun without SKIP_BUILD"
                status=1
            fi
        done
    fi
    verify_clean || status=1
    return "$status"
}

build_demos() {
    local mvn=${MVN:-$ROOT/mvnw}
    local -a flags
    read -ra flags <<< "${MVN_FLAGS:--B -ntp}"
    "$mvn" "${flags[@]}" -q install -DskipTests -pl "$MODULES" -am || return 1
    if (( build_flink )); then
        JAVA_HOME=$JAVA21_HOME "$mvn" "${flags[@]}" -q -f "$FLINK/pom.xml" package -DskipTests &&
        JAVA_HOME=$JAVA21_HOME "$mvn" "${flags[@]}" -q -f "$FLINK/pom.xml" dependency:build-classpath \
            -Dmdep.includeScope=provided "-Dmdep.outputFile=$report_dir/flink.classpath" &&
        chmod 600 "$report_dir/flink.classpath"
    fi
}

scan_secrets() (
    local demo=$1 run_status=$2 path="${WORK[$1]}/secrets.env"
    local line variable value file pattern numbers number status=0 generated=SCANNED result=PASS
    local i grep_status display secret note=
    local -a files names=() values=() hits=()
    # A private, single-pattern file ties each grep match to its variable name.
    pattern=$(mktemp "$report_dir/.secret-pattern.XXXXXX") || exit 1
    trap 'rm -f -- "$pattern"' EXIT
    trap 'exit 1' INT TERM

    if [[ -r $path && -f $path ]]; then
        while IFS= read -r line || [[ -n $line ]]; do
            [[ $line == *=* ]] || continue
            variable=${line%%=*}
            value=${line#*=}
            if [[ $variable =~ ^[A-Z_][A-Z_0-9]*$ && -n $value ]]; then
                names+=("$variable")
                values+=("$value")
            fi
        done < "$path"
        if (( ${#names[@]} == 0 )); then generated=UNAVAILABLE; status=1; fi
    else
        if (( run_status == 0 )); then generated=UNAVAILABLE; status=1; else
            generated=REMOVED_BY_FAILED_DEMO
        fi
    fi
    for variable in "${MODEL_KEYS[@]}"; do
        value=${!variable-}
        if [[ -n $value ]]; then names+=("$variable"); values+=("$value"); fi
    done

    files=("${WORK[$demo]}"/**/*.log "$report_dir"/**/*)
    for i in "${!names[@]}"; do
        variable=${names[$i]}
        value=${values[$i]}
        printf '%s\n' "$value" > "$pattern" || exit 1
        for file in "${files[@]}"; do
            [[ -f $file && ! -L $file && $file != "$pattern" ]] || continue
            # Keep the original log untouched. Only line numbers leave this pipeline.
            grep_status=0
            numbers=$(grep -aFn -f "$pattern" -- "$file" 2>/dev/null | cut -d: -f1) || grep_status=$?
            if (( grep_status > 1 )); then status=1; fi
            while IFS= read -r number; do
                [[ $number =~ ^[0-9]+$ ]] || continue
                display=${file#"$ROOT"/}
                for secret in "${values[@]}"; do display=${display//"$secret"/'[redacted]'}; done
                hits+=("$(jq -nc --arg file "$display" --arg variable "$variable" --argjson line "$number" \
                    '{$file, $variable, $line}')")
                error "$display $variable $number"
            done <<< "$numbers"
        done
    done

    if (( ${#hits[@]} )); then
        result=FAIL
        status=1
        note='Inspect and handle the affected logs privately. If run.log matched, the output already appeared in the terminal.'
    elif (( status != 0 )); then
        result=ERROR
    elif [[ $generated == REMOVED_BY_FAILED_DEMO ]]; then
        result=PARTIAL
    fi
    if [[ $generated == REMOVED_BY_FAILED_DEMO ]]; then
        note="${note:+$note }Generated secrets not scanned: the failed launcher already removed secrets.env. Model keys were scanned."
    fi
    jq -n --arg result "$result" --arg generated "$generated" --arg note "$note" \
        --argjson matches "$(printf '%s\n' "${hits[@]}" | jq -s .)" \
        '{$result, generated_secrets: $generated, $note, $matches}'
    return "$status"
)

record_processes() {
    local demo=$1 file pid started
    for file in "${WORK[$demo]}"/{pid,pids}; do
        [[ -r $file ]] || continue
        while read -r pid started; do
            if same_process "$pid" "$started"; then RECORDED_PIDS+=("$demo $pid $started"); fi
        done < "$file"
    done
}

record_images() {
    local demo=$1 inventory name project state hash image chain_hash=
    if [[ $demo != p4 && $CHAIN_MODE == fisco ]]; then chain_hash=$(fisco_hash "$demo"); fi
    inventory=$(container_inventory) || return 1
    while IFS='|' read -r name project state hash image; do
        if [[ -n $image && ( $project == "${PROJECT[$demo]}" || ( -n $hash && $hash == "$chain_hash" ) ) ]]; then
            say "$image"
        fi
    done <<< "$inventory" >> "$report_dir/images-used"
}

record_sample() {
    local mem container_mem disk_used
    mem=$(memory_kib MemAvailable) || return 1
    read -r _ disk_used _ < <(disk_kib)
    [[ $disk_used =~ ^[0-9]+$ ]] || return 1
    container_mem=$(timeout 8 docker stats --no-stream --format '{{.MemUsage}}' 2>/dev/null |
        jq -Rn '[inputs | capture("^(?<value>[0-9.]+)\\s*(?<unit>[A-Za-z]+)") |
            (.value | tonumber) * ({"B":1,"kB":1000,"MB":1000000,"GB":1000000000,
                                  "KiB":1024,"MiB":1048576,"GiB":1073741824,"TiB":1099511627776}[.unit])]
            | add // 0 | round' 2>/dev/null) || return 1
    printf '%s,%s,%s,%s\n' "$(date +%s)" "$mem" "$container_mem" "$disk_used" >> "$report_dir/samples.csv"
}

sample_loop() {
    local sleeper='' deadline=$SECONDS delay
    trap 'if [[ -n $sleeper ]]; then kill "$sleeper" 2>/dev/null; wait "$sleeper" 2>/dev/null; fi; exit 0' TERM INT
    while :; do
        record_sample || say 'Unable to collect resource sample' >> "$report_dir/sample-errors"
        (( deadline += 15 ))
        delay=$((deadline - SECONDS))
        sleep "$((delay > 0 ? delay : 0))" &
        sleeper=$!
        wait "$sleeper"
        sleeper=
    done
}

down_and_verify() {
    local demo=$1 directory=$report_dir/$1 down_status=0 local_status=0
    record_processes "$demo"
    record_images "$demo" || local_status=1
    # Apply the same fixed working directory to down. Close the round lock in
    # helpers that can spawn Java children; the parent owns it for the round.
    COMPOSE_PROJECT_NAME=${PROJECT[$demo]} DEMO_WORK="$ROOT/${WORK[$demo]}" \
        make "demo-$demo-down" > "$directory/down.log" 2>&1 8>&- || down_status=$?
    if (( down_status != 0 )); then
        error "make demo-$demo-down failed"
    fi
    verify_clean "$demo" > "$directory/cleanup.txt" || local_status=1
    cat "$directory/cleanup.txt"
    printf '%s\n' "$down_status" > "$directory/down-status"
    printf '%s\n' "$local_status" > "$directory/cleanup-status"
    (( down_status == 0 && local_status == 0 ))
}

run_demo() {
    local demo=$1 directory=$report_dir/$1 status=0 run_status health_status=0
    local start finish scan_status=0
    local -a pipeline_status
    mkdir -- "$directory" || return 1
    if [[ ${SKIP_BUILD:-0} != 1 ]] && needs_flink "$demo"; then
        mkdir -p -- "${WORK[$demo]}" && chmod 700 "${WORK[$demo]}" &&
            install -m 600 -- "$report_dir/flink.classpath" "${WORK[$demo]}/flink.classpath" || return 1
    fi

    say "Running $demo"
    active_demo=$demo
    start=$(date +%s)
    printf '%s\n' "$start" > "$directory/started"
    KEEP=1 CHAIN=$CHAIN_MODE SKIP_BUILD=1 COMPOSE_PROJECT_NAME=${PROJECT[$demo]} DEMO_WORK="$ROOT/${WORK[$demo]}" \
        make "demo-$demo" 2>&1 8>&- | tee "$directory/run.log"
    pipeline_status=("${PIPESTATUS[@]}")
    run_status=${pipeline_status[0]}
    finish=$(date +%s)
    printf '%s\n' "$finish" > "$directory/finished"
    printf '%s\n' "$run_status" > "$directory/exit-code"
    (( run_status == 0 && pipeline_status[1] == 0 )) || status=1

    check_health "$demo" > "$directory/health.rows" || health_status=1
    jq -s . "$directory/health.rows" > "$directory/health.json" || health_status=1
    health_table < "$directory/health.rows" || health_status=1
    (( health_status == 0 )) || status=1

    # Guarantee a sample during this demo even if it runs between periodic ticks.
    record_sample || { error 'Unable to collect resource sample'; status=1; }
    date +%s > "$directory/sample-through"
    scan_secrets "$demo" "$run_status" > "$directory/scan.json" || scan_status=1
    (( scan_status == 0 )) || status=1
    down_and_verify "$demo" || status=1
    active_demo=
    return "$status"
}

report_images() {
    local image
    while IFS= read -r image; do
        [[ -n $image ]] || continue
        docker image inspect --format '{{json .}}' "$image" 2>/dev/null |
            jq -ce --arg name "$image" '{id: .Id, size_bytes: .Size, $name}' || return 1
    done < <(sort -u "$report_dir/images-used")
}

demo_result() {
    local demo=$1 directory=$report_dir/$1
    jq -n --arg demo "$demo" --arg directory "$directory" \
        --rawfile started "$directory/started" --rawfile finished "$directory/finished" \
        --rawfile exit_code "$directory/exit-code" --rawfile down "$directory/down-status" \
        --rawfile cleanup_status "$directory/cleanup-status" --rawfile cleanup "$directory/cleanup.txt" \
        --rawfile health "$directory/health.json" --rawfile scan "$directory/scan.json" \
        --rawfile through "$directory/sample-through" --rawfile samples "$report_dir/samples.csv" \
        --argjson total "${memory_total:-0}" '
        def numeric: try tonumber catch null;
        def rows: split("\n") | map(select(length > 0));
        ($started | numeric) as $start | ($finished | numeric) as $end |
        ($through | numeric) as $last_sample |
        [$samples | rows | .[1:][] | split(",") | map(tonumber) |
         select($start != null and $last_sample != null and .[0] >= $start and .[0] <= $last_sample)] as $metrics |
        {
            $demo, log: (($directory | split("/") | last) + "/run.log"),
            started_utc: ($start | if . == null then null else todateiso8601 end),
            finished_utc: ($end | if . == null then null else todateiso8601 end),
            elapsed_seconds: (if $start != null and $end != null then $end - $start else null end),
            exit_code: ($exit_code | numeric), health: ($health | try fromjson catch []),
            scan: ($scan | try fromjson catch {result:"NOT_RUN"}),
            down_exit_code: ($down | numeric),
            cleanup: {exit_code: ($cleanup_status | numeric), details: ($cleanup | rows)},
            sample_count: ($metrics | length),
            peak_host_memory_kib: ([$metrics[][1] | $total - .] | max),
            peak_container_memory_bytes: ([$metrics[][2]] | max),
            peak_disk_used_kib: ([$metrics[][3]] | max)
        }'
}

write_reports() {
    local status=$1 global_status=$2 conclusion=FAIL demo file images_error=0
    local -a results=()
    (( status != 0 )) || conclusion=PASS
    if ! command -v jq >/dev/null; then
        printf '{"result":"FAIL","error":"jq is unavailable"}\n' > "$report_dir/report.json"
        printf '# Demo environment report\n\n**FAIL**. jq is unavailable. See preflight.log and verify-clean.txt.\n' > "$report_dir/report.md"
        return 1
    fi
    for demo in "${selected[@]}"; do
        [[ -d $report_dir/$demo ]] || continue
        for file in started finished exit-code down-status cleanup-status cleanup.txt health.json scan.json sample-through; do
            [[ -f $report_dir/$demo/$file ]] || : > "$report_dir/$demo/$file"
        done
        results+=("$(demo_result "$demo")") || return 1
    done
    if ! report_images > "$report_dir/images.jsonl"; then
        images_error=1
        conclusion=FAIL
    fi
    jq -n --arg result "$conclusion" --arg stage "$round_stage" --arg chain "$CHAIN_MODE" \
        --arg commit "$(git rev-parse HEAD 2>/dev/null)" \
        --argjson cpus "$(getconf _NPROCESSORS_ONLN 2>/dev/null || say null)" \
        --argjson memory "${memory_total:-null}" --argjson disk "${disk_total:-null}" \
        --arg docker "$docker_version" --arg compose "$compose_version" --arg jdk25 "$jdk25" --arg jdk21 "$jdk21" \
        --argjson demos "$(printf '%s\n' "${results[@]}" | jq -s .)" --argjson clean "$global_status" \
        --rawfile details "$report_dir/verify-clean.txt" --slurpfile images "$report_dir/images.jsonl" \
        --argjson image_error "$images_error" --argjson sample_error "$sample_error" '
        {
            $result, stage: $stage,
            environment: {cpu_count: $cpus, memory_total_kib: $memory, disk_total_kib: $disk,
                          $docker, $compose, $jdk25, $jdk21, $chain, $commit},
            $demos, global_cleanup: {exit_code: $clean, details: ($details | split("\n") | map(select(length > 0)))},
            images: ($images | group_by(.id) | map({id: .[0].id, size_bytes: .[0].size_bytes, names: map(.name)})),
            image_inventory_complete: ($image_error == 0),
            resource_samples_complete: ($sample_error == 0)
        } | .image_total_bytes = ([.images[].size_bytes] | add // 0)' > "$report_dir/report.json" || return 1

    jq -r '
        def shown: if . == null or . == "" then "unavailable" else tostring end;
        def md: tostring | gsub("[|]"; "\\\\|");
        "# Demo environment report", "", "**\(.result)** (stage: \(.stage))", "",
        "## Environment", "",
        (.environment | to_entries[] | "- \(.key): \(.value | shown)"),
        "- Resource samples complete: \(.resource_samples_complete)", "",
        "## Demos", "",
        (if (.demos | length) == 0 then "No demos started. See the round stage and preflight.log." else empty end),
        (.demos[] |
            "### \(.demo)", "",
            "- UTC: \(.started_utc | shown) to \(.finished_utc | shown)",
            "- Elapsed: \(.elapsed_seconds | shown) s; run exit: \(.exit_code | shown); down exit: \(.down_exit_code | shown)",
            "- Peaks (\(.sample_count) samples): host memory \(.peak_host_memory_kib | shown) KiB, container memory \(.peak_container_memory_bytes | shown) bytes, disk used \(.peak_disk_used_kib | shown) KiB",
            "- Secret scan: \(.scan.result) \(.scan.note // "")",
            (.scan.matches[]? | "  - \(.file) \(.variable) \(.line)"),
            "- Local cleanup exit: \(.cleanup.exit_code | shown)",
            (.cleanup.details[] | "  - \(.)"), "",
            "| Demo | Object | Expected | Actual | Result |", "|---|---|---|---|---|",
            (.health[] | "| " + ([.demo, .object, .expected, .actual, .result] | map(md) | join(" | ")) + " |"), ""),
        "## Global cleanup", "", "Exit: \(.global_cleanup.exit_code)", "",
        (.global_cleanup.details[] | "- \(.)"), "",
        "## Docker image cache", "", "Total: \(.image_total_bytes) bytes (unique images observed before down).",
        "Image inventory complete: \(.image_inventory_complete)", "",
        (.images[] | "- \(.names | join(", ")): \(.size_bytes) bytes")
    ' "$report_dir/report.json" > "$report_dir/report.md" || return 1
    (( images_error == 0 ))
}

finish_round() {
    local status=$1 global_status=0
    trap - EXIT
    trap '' INT TERM
    if [[ -n $active_demo ]]; then down_and_verify "$active_demo" || status=1; fi
    if [[ -n $sampler ]]; then
        kill "$sampler" 2>/dev/null || true
        wait "$sampler" 2>/dev/null || true
    fi
    if [[ -s $report_dir/sample-errors ]]; then sample_error=1; status=1; fi
    verify_clean > "$report_dir/verify-clean.txt" || global_status=1
    cat "$report_dir/verify-clean.txt"
    (( global_status == 0 )) || status=1
    write_reports "$status" "$global_status" || status=1
    say "Reports: $report_dir/report.md and $report_dir/report.json"
    exit "$status"
}

round() {
    umask 077
    local work_default demo requested
    work_default=target/demo-env/$(date -u +%Y%m%dT%H%M%SZ)
    report_dir=$(realpath -m -- "${DEMO_ENV_WORK:-$work_default}") || return 1
    for demo in "${DEMOS_ALL[@]}"; do
        case $report_dir/ in
            "$ROOT/${WORK[$demo]}/"*) error 'DEMO_ENV_WORK must be outside demo work directories'; return 1 ;;
        esac
    done
    if ! mkdir -p -- "$report_dir" || [[ ! -O $report_dir ]]; then
        error 'Unable to create an owned report directory'
        return 1
    fi
    local -a existing=("$report_dir"/*)
    if (( ${#existing[@]} )); then error 'DEMO_ENV_WORK must be empty'; return 1; fi
    if ! (set -C; : > "$report_dir/.round") 2>/dev/null; then
        error 'Unable to claim the empty report directory'
        return 1
    fi
    chmod 700 "$report_dir" || return 1

    : > "$report_dir/images-used"
    printf 'epoch_seconds,mem_available_kib,container_memory_bytes,disk_used_kib\n' > "$report_dir/samples.csv" || return 1
    trap 'finish_round $?' EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM

    requested=${DEMOS-p1 p2 p3 p4}
    read -ra selected <<< "${requested//$'\n'/ }"
    local -A seen=()
    if (( ${#selected[@]} == 0 )); then error 'DEMOS must select at least one demo'; return 1; fi
    for demo in "${selected[@]}"; do
        case $demo in p1|p2|p3|p4) ;; *) error 'DEMOS accepts only p1 p2 p3 p4'; return 1 ;; esac
        if [[ ${seen[$demo]:-} ]]; then error "Duplicate demo: $demo"; return 1; fi
        seen[$demo]=1
        if needs_flink "$demo"; then build_flink=1; fi
    done
    case $CHAIN_MODE in
        memory|fisco) ;;
        *) CHAIN_MODE=invalid; error 'CHAIN must be memory or fisco'; return 1 ;;
    esac

    # A round must not slip between another round's preflight and startup.
    # Use a separate lock from the target/ directory P4 itself locks.
    mkdir -p -- target/demo-env || return 1
    exec 8<target/demo-env
    if ! flock -n 8; then error 'Unable to acquire the demo round lock'; return 1; fi
    local preflight_status=0
    preflight > "$report_dir/preflight.log" 2>&1 || preflight_status=1
    cat "$report_dir/preflight.log"
    (( preflight_status == 0 )) || return 1

    sample_loop 8>&- &
    sampler=$!
    if [[ ${SKIP_BUILD:-0} != 1 ]]; then
        round_stage=build
        say 'Building demo modules'
        build_demos > "$report_dir/build.log" 2>&1 || { error 'Build failed; see build.log'; return 1; }
    fi
    for demo in "${selected[@]}"; do
        round_stage=$demo
        run_demo "$demo" || return 1
    done
    round_stage=complete
}

declare -a RECORDED_PIDS=() selected=()
report_dir='' active_demo='' sampler='' round_stage=preflight build_flink=0 sample_error=0
memory_total='' disk_total='' docker_version='' compose_version='' jdk25='' jdk21=''
if (( $# != 1 )); then error "Usage: $0 {round|check|verify-clean}"; exit 2; fi
case $1 in
    round)
        # The caller's Make command-line overrides must not replace the
        # orchestrator's fixed KEEP, SKIP_BUILD and DEMO_WORK on nested calls.
        unset MAKEFLAGS MFLAGS
        round
        ;;
    check)
        case $CHAIN_MODE in memory|fisco) ;; *) error 'CHAIN must be memory or fisco'; exit 2 ;; esac
        local_rows=$(check_health) && code=0 || code=$?
        if [[ -n $local_rows ]]; then health_table <<< "$local_rows" || exit 1; fi
        exit "$code"
        ;;
    verify-clean) verify_clean ;;
    *) error "Usage: $0 {round|check|verify-clean}"; exit 2 ;;
esac
