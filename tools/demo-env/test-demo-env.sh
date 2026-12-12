#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

SOURCE=$(cd "$(dirname "$0")" && pwd)
FIXTURE=$(mktemp -d)
ROOT=$FIXTURE/repo
BIN=$FIXTURE/bin
export STATE=$FIXTURE/state
export REAL_SLEEP
REAL_SLEEP=$(command -v sleep)
export FAKE_SECRET='synthetic.+[demo]-scan-fixture'
export TRUSTSCF_DASHSCOPE_API_KEY='synthetic-model-fixture'
unset TRUSTSCF_OPENAI_API_KEY TRUSTSCF_ANTHROPIC_API_KEY TRUSTSCF_DEEPSEEK_API_KEY
unset KEEP CHAIN DEMOS DEMO_WORK DEMO_ENV_WORK SKIP_BUILD MAKEFLAGS MFLAGS MVN_FLAGS

mkdir -p "$ROOT/tools/demo-env" "$ROOT/target" "$BIN" "$STATE"
cp "$SOURCE/run-demo-env.sh" "$ROOT/tools/demo-env/"
SCRIPT=$ROOT/tools/demo-env/run-demo-env.sh
export PATH="$BIN:$PATH"
export MIN_MEM_GB=0 MIN_DISK_GB=0
export JAVA_HOME=$FIXTURE/jdk-25 JAVA21_HOME=$FIXTURE/jdk-21
export MVN=$BIN/mvn
mkdir -p "$JAVA_HOME/bin" "$JAVA21_HOME/bin"

cleanup() {
    local pid
    if [[ -f $STATE/children ]]; then
        while read -r pid; do kill "$pid" 2>/dev/null || true; done < "$STATE/children"
    fi
    wait 2>/dev/null || true
    rm -rf -- "$FIXTURE"
}
trap cleanup EXIT

cat > "$BIN/docker" <<'STUB'
#!/usr/bin/env bash
set -eu
printf '%s\n' "$*" >> "$STATE/docker-calls"
case $1 in
    info) echo 29.0.0 ;;
    compose)
        if [[ $2 == version ]]; then echo 2.40.0; exit; fi
        [[ $2 == -p && $4 == ps && $5 == --all && $6 == --format && $7 == json ]]
        [[ -f $STATE/compose ]] && cat "$STATE/compose"
        ;;
    ps)
        [[ $2 == -a && $3 == --format ]]
        cat "$STATE/containers"
        ;;
    volume|network)
        [[ $2 == ls && $3 == --filter ]]
        [[ ! -f $STATE/$1 || $4 != "$(cat "$STATE/$1")" ]] || echo "fixture-$1"
        ;;
    stats) echo '2.5MiB / 1GiB' ;;
    image)
        [[ $2 == inspect ]]
        echo '{"Id":"sha256:fixture","Size":12345}'
        ;;
    *) exit 2 ;;
esac
STUB

cat > "$BIN/curl" <<'STUB'
#!/usr/bin/env bash
set -eu
url=${!#}
if [[ -f $STATE/health-down && $url == *":$(cat "$STATE/health-down")/"* ]]; then
    echo '{"status":"DOWN"}'
else
    echo '{"status":"UP"}'
fi
STUB

cat > "$BIN/make" <<'STUB'
#!/usr/bin/env bash
set -eu
printf '%s %s %s %s\n' "$1" "${KEEP:-}" "${CHAIN:-}" "${SKIP_BUILD:-}" >> "$STATE/make-calls"
demo=${1#demo-}
if [[ $demo == *-down ]]; then
    if [[ -f $DEMO_WORK/pids ]]; then
        read -r pid _ < "$DEMO_WORK/pids"
        if [[ ! -f $STATE/retain-process ]]; then kill "$pid" 2>/dev/null || true; fi
        rm -- "$DEMO_WORK/pids"
    fi
    if [[ -f $DEMO_WORK/pid ]]; then
        read -r pid _ < "$DEMO_WORK/pid"
        kill "$pid" 2>/dev/null || true
        rm -- "$DEMO_WORK/pid"
    fi
    rm -f -- "$DEMO_WORK/secrets.env"
    rm -rf -- "$DEMO_WORK/fisco"
    : > "$STATE/containers"
    exit 0
fi
[[ $KEEP == 1 && $SKIP_BUILD == 1 ]]
mkdir -p "$DEMO_WORK"
if [[ $demo == p1 || $demo == p3 ]]; then [[ -s $DEMO_WORK/flink.classpath ]]; fi
project=trustscf-demo
[[ $demo == p1 ]] || project+=-$demo
[[ $COMPOSE_PROJECT_NAME == "$project" ]]
printf '%s-mysql-1|%s|running||fixture:mysql\n' "$project" "$project" > "$STATE/containers"
printf '[{"Name":"%s-mysql-1","Service":"mysql","State":"running","Health":"healthy"}]\n' "$project" > "$STATE/compose"
if [[ $demo == p1 || $demo == p3 ]]; then
    printf '{"Name":"%s-emqx-1","Service":"emqx","State":"exited","Health":""}\n' "$project" >> "$STATE/compose"
fi
if [[ $CHAIN == fisco && $demo != p4 ]]; then
    mkdir "$DEMO_WORK/fisco"
    hash=$(printf '%s' "$DEMO_WORK/fisco" | sha256sum)
    printf 'trustscf-demo-fisco-fixture||running|%s|fixture:fisco\n' "${hash%% *}" >> "$STATE/containers"
fi
if [[ -f $STATE/run-fail ]]; then
    if [[ -f $STATE/model-leak ]]; then printf '%s\n' "$TRUSTSCF_DASHSCOPE_API_KEY" > "$DEMO_WORK/failure.log"; fi
    exit 23
fi

sleep 60 </dev/null >/dev/null 2>&1 &
pid=$!
echo "$pid" >> "$STATE/children"
start=$(sed 's/.*) //' "/proc/$pid/stat" | cut -d' ' -f20)
pidfile=pids
[[ $demo != p4 ]] || pidfile=pid
printf '%s %s\n' "$pid" "$start" > "$DEMO_WORK/$pidfile"
printf 'DEMO_FIXTURE_PASSWORD=%s\n' "$FAKE_SECRET" > "$DEMO_WORK/secrets.env"
if [[ -f $STATE/leak ]]; then
    mkdir -p "$DEMO_WORK/nested"
    printf 'private line 1\n%s\n' "$FAKE_SECRET" > "$DEMO_WORK/nested/story.log"
fi
echo 'Synthetic story passed'
STUB

cat > "$BIN/sleep" <<'STUB'
#!/usr/bin/env bash
if [[ $1 =~ ^1[0-5]$ ]]; then
    printf '%s %s\n' "$PPID" "$$" >> "$STATE/sampler-pids"
fi
exec "$REAL_SLEEP" "$@"
STUB

cat > "$BIN/mvn" <<'STUB'
#!/usr/bin/env bash
set -eu
printf '%s %s\n' "${JAVA_HOME##*/}" "$*" >> "$STATE/mvn-calls"
for arg in "$@"; do
    if [[ $arg == -Dmdep.outputFile=* ]]; then echo fake-classpath > "${arg#*=}"; fi
done
STUB

for jdk in "$JAVA_HOME" "$JAVA21_HOME"; do
    printf '#!/usr/bin/env bash\nprintf "    java.version = %%s.0.2\\n" "%s"\n' "${jdk##*-}" > "$jdk/bin/java"
    chmod 700 "$jdk/bin/java"
done
chmod 700 "$BIN/"*

cd "$ROOT"
output=$FIXTURE/output
report=$FIXTURE/report
passed=0 skipped=0
start_seconds=$SECONDS

pass() { (( passed += 1 )); printf 'PASS %s\n' "$*"; }
skip() { (( skipped += 1 )); printf 'SKIP %s\n' "$*"; }
fail() { printf 'FAIL %s\n' "$*" >&2; exit 1; }

run() {
    local expected=$1 arg=$2 status=0
    "$SCRIPT" "$arg" > "$output" 2>&1 || status=$?
    if [[ $expected == pass ]]; then
        (( status == 0 )) || fail "$arg should pass (exit $status)"
    else
        (( status != 0 )) || fail "$arg should fail"
    fi
}

expect_text() { grep -Fq -- "$1" "$2" || fail "missing expected text: $1"; }

reset() {
    rm -rf -- target "$report"
    rm -f -- "$STATE"/{compose,volume,network,health-down,mvn-calls,make-calls,docker-calls,run-fail,leak,model-leak,retain-process,sampler-pids}
    mkdir -p target/demo-p2
    : > "$STATE/containers"
    export DEMOS=p2 CHAIN=memory SKIP_BUILD=1 DEMO_ENV_WORK=$report
}

healthy_fixture() {
    local project=trustscf-demo-p2
    printf '%s-mysql-1|%s|running||fixture:mysql\n' "$project" "$project" > "$STATE/containers"
    printf '{"Name":"%s-mysql-1","Service":"mysql","State":"running","Health":"healthy"}\n' "$project" > "$STATE/compose"
    printf '%s %s\n' "$$" "$(sed 's/.*) //' "/proc/$$/stat" | cut -d' ' -f20)" > target/demo-p2/pids
}

listen_on() {
    local port=$1 ready=$FIXTURE/listening-$1 pid
    python3 - "$port" "$ready" >/dev/null 2>&1 <<'PY' &
import socket
import sys
with socket.socket() as sock:
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", int(sys.argv[1])))
    sock.listen()
    open(sys.argv[2], "w").close()
    while True:
        conn, _ = sock.accept()
        conn.close()
PY
    pid=$!
    echo "$pid" >> "$STATE/children"
    for _ in {1..40}; do
        if [[ -e $ready ]]; then listener=$pid; return 0; fi
        kill -0 "$pid" 2>/dev/null || return 1
        sleep 0.05
    done
    return 1
}

reset
run pass verify-clean
pass 'clean system'

for state in running exited; do
    reset
    # Running uses the project label; exited exercises the container-name fallback.
    if [[ $state == running ]]; then
        echo 'fixture|trustscf-demo-p2|running||fixture:mysql' > "$STATE/containers"
    else
        echo 'trustscf-demo-p2-mysql-1||exited||fixture:mysql' > "$STATE/containers"
    fi
    run fail verify-clean
    expect_text "($state)" "$output"
    expect_text 'make demo-p2-down' "$output"
    pass "$state container residue"
done

for kind in volume network; do
    reset
    echo 'label=com.docker.compose.project=trustscf-demo-p4' > "$STATE/$kind"
    run fail verify-clean
    expect_text "fixture-$kind" "$output"
    pass "$kind residue"
done

reset
if command -v python3 >/dev/null && listen_on 39408; then
    run fail verify-clean
    expect_text '127.0.0.1:39408' "$output"
    kill "$listener"
    wait "$listener" || true
    pass 'loopback port residue'
else
    skip 'loopback port residue (Python or loopback listener unavailable)'
fi

for file in pids pid secrets.env fisco; do
    reset
    if [[ $file == fisco ]]; then mkdir target/demo-p2/fisco; else : > "target/demo-p2/$file"; fi
    run fail verify-clean
    expect_text "target/demo-p2/$file" "$output"
    pass "$file residue"
done

reset
: > target/demo-p2/orphan.log
bash -c 'exec -a java tail -f target/demo-p2/orphan.log' >/dev/null 2>&1 &
orphan=$!
echo "$orphan" >> "$STATE/children"
for _ in {1..40}; do
    if [[ $(<"/proc/$orphan/comm") == tail ]]; then break; fi
    sleep 0.05
done
run fail verify-clean
expect_text "Java demo process PID $orphan" "$output"
kill "$orphan"
wait "$orphan" || true
pass 'Java process without PID file'

reset
printf '%s\n' 'trustscf-obs-grafana-1|trustscf-obs|running||fixture:obs' \
    'trustscf-pc2-mysql-1|trustscf-pc2|exited||fixture:pc2' > "$STATE/containers"
run pass verify-clean
[[ ! -e $STATE/make-calls ]] || fail 'read-only verify called make'
pass 'observability and PC2 are outside cleanup scope'

reset
echo 'temporary-chain||exited|fixture-hash|fixture:fisco' > "$STATE/containers"
run fail verify-clean
expect_text 'FISCO container temporary-chain (exited)' "$output"
pass 'labelled FISCO residue'

reset
healthy_fixture
run pass check
expect_text '| p2 | knowledge :28083 | UP | UP | PASS |' "$output"
[[ ! -e $STATE/make-calls ]] || fail 'read-only health check called make'
pass 'healthy KEEP environment'

reset
healthy_fixture
sed -i 's/"healthy"/"unhealthy"/' "$STATE/compose"
run fail check
expect_text 'running/unhealthy' "$output"
pass 'unhealthy Compose container'

reset
healthy_fixture
printf '%s 0\n' "$$" > target/demo-p2/pids
run fail check
expect_text 'starttime mismatch' "$output"
pass 'process starttime mismatch'

reset
healthy_fixture
echo 28083 > "$STATE/health-down"
run fail check
expect_text '| p2 | knowledge :28083 | UP | DOWN or unavailable | FAIL |' "$output"
pass 'DOWN service health'

reset
run fail check
expect_text '无运行中的演示' "$output"
pass 'no running demo'

reset
healthy_fixture
mv target/demo-p2 target/demo-p1
sed -i 's/trustscf-demo-p2/trustscf-demo/g' "$STATE/containers" "$STATE/compose"
run fail check
expect_text '| p1 | Compose emqx | exited | missing | FAIL |' "$output"
pass 'missing expected stopped EMQX'

reset
DEMOS='p1 p2 p3 p4' SKIP_BUILD=0 COMPOSE_PROJECT_NAME=trustscf-obs run pass round
jq -e '.result == "PASS" and (.demos | length) == 4 and .image_total_bytes == 12345 and
       (.demos[0].health | map(select(.result == "EXPECTED_STOPPED")) | length) == 2 and
       (.demos[2].health | any(.object == "iot-ingest :38083" and .result == "PASS")) and
       (.demos | all(.sample_count >= 1 and .peak_container_memory_bytes == 2621440))' \
    "$report/report.json" >/dev/null || fail 'successful round report fields'
[[ $(grep -c '^jdk-25 .* install ' "$STATE/mvn-calls") == 1 ]] || fail 'single JDK 25 build'
[[ $(grep -c '^jdk-21 .* package ' "$STATE/mvn-calls") == 1 ]] || fail 'single JDK 21 build'
[[ $(grep -c '^jdk-21 .* dependency:build-classpath ' "$STATE/mvn-calls") == 1 ]] || fail 'single classpath generation'
[[ $(stat -c %a target/demo-p3/flink.classpath) == 600 ]] || fail 'classpath permissions'
[[ $(grep -c '^demo-p[1-4] 1 memory 1$' "$STATE/make-calls") == 4 ]] || fail 'nested make controls'
shopt -s nullglob
patterns=("$report"/.secret-pattern.*)
(( ${#patterns[@]} == 0 )) || fail 'temporary pattern files remain'
[[ -s $STATE/sampler-pids ]] || fail 'no background sampling process observed'
while read -r sampler sleeper; do
    if kill -0 "$sampler" 2>/dev/null || kill -0 "$sleeper" 2>/dev/null; then fail 'sampling processes remain'; fi
done < "$STATE/sampler-pids"
pass 'successful four-demo round, expected stops, one build and reports'

reset
DEMOS=p1 run fail round
expect_text 'rerun without SKIP_BUILD' "$output"
[[ ! -e $STATE/make-calls ]] || fail 'make ran with incomplete Flink cache'
pass 'incomplete Flink cache fails preflight'

reset
: > target/demo-p2/secrets.env
run fail round
expect_text 'make demo-p2-down' "$output"
[[ ! -e $STATE/make-calls ]] || fail 'dirty preflight launched or cleaned a demo'
jq -e '.result == "FAIL" and .stage == "preflight" and .global_cleanup.exit_code != 0' "$report/report.json" >/dev/null
pass 'dirty preflight refuses to run or clean'

reset
: > "$STATE/run-fail"
: > "$STATE/model-leak"
run fail round
expect_text 'demo-p2-down ' "$STATE/make-calls"
[[ $(grep -c 'volume ls --filter label=com.docker.compose.project=trustscf-demo-p2 ' "$STATE/docker-calls") == 3 ]] ||
    fail 'preflight, local and global verify should run'
jq -e '.result == "FAIL" and .global_cleanup.exit_code == 0 and
      (.demos[0] | .exit_code == 23 and .cleanup.exit_code == 0 and .scan.generated_secrets == "REMOVED_BY_FAILED_DEMO"
      and .scan.matches[0].variable == "TRUSTSCF_DASHSCOPE_API_KEY")' "$report/report.json" >/dev/null
if grep -Fq -- "$TRUSTSCF_DASHSCOPE_API_KEY" "$output" "$report/report.json" "$report/report.md"; then
    fail 'model key printed by diagnostics'
fi
pass 'failed demo scans model key, calls down, verifies, and reports'

reset
: > "$STATE/retain-process"
run fail round
expect_text 'Recorded service PID' "$output"
while read -r pid; do kill "$pid" 2>/dev/null || true; done < "$STATE/children"
pass 'recorded process survives down after PID file removal'

reset
: > "$STATE/leak"
run fail round
expect_text 'target/demo-p2/nested/story.log DEMO_FIXTURE_PASSWORD 2' "$output"
if grep -Fq -- "$FAKE_SECRET" "$output" "$report/report.json" "$report/report.md"; then fail 'secret printed by diagnostics'; fi
jq -e '.result == "FAIL" and .demos[0].scan.matches ==
      [{file:"target/demo-p2/nested/story.log",variable:"DEMO_FIXTURE_PASSWORD",line:2}]' "$report/report.json" >/dev/null
grep -Fq -- "$FAKE_SECRET" target/demo-p2/nested/story.log || fail 'original log was changed'
patterns=("$report"/.secret-pattern.*)
(( ${#patterns[@]} == 0 )) || fail 'temporary pattern files remain after hit'
pass 'literal secret match reports file, name and line without the value'

reset
if command -v python3 >/dev/null && listen_on 30220; then
    healthy_fixture
    mkdir target/demo-p2/fisco
    hash=$(printf '%s' "$ROOT/target/demo-p2/fisco" | sha256sum)
    printf 'temporary-chain||running|%s|fixture:fisco\n' "${hash%% *}" >> "$STATE/containers"
    CHAIN=fisco run pass check
    expect_text '| p2 | FISCO RPC :30220 | reachable | reachable | PASS |' "$output"
    kill "$listener"
    wait "$listener" || true
    CHAIN=fisco run fail check
    expect_text '| p2 | FISCO RPC :30220 | reachable | unreachable | FAIL |' "$output"
    pass 'FISCO health requires labelled node and reachable RPC'
else
    skip 'FISCO RPC health (Python or loopback listener unavailable)'
fi

reset
CHAIN=fisco run fail round
expect_text 'demo-p2 1 fisco 1' "$STATE/make-calls"
[[ ! -e target/demo-p2/fisco ]] || fail 'FISCO directory still exists'
jq -e '.demos[0].health | any(.object == "FISCO container" and .result == "PASS")' "$report/report.json" >/dev/null
pass 'FISCO mode is passed through and cleaned even when RPC health fails'

printf '%s cases, %s passed, %s skipped, %ss\n' "$((passed + skipped))" "$passed" "$skipped" "$((SECONDS - start_seconds))"
