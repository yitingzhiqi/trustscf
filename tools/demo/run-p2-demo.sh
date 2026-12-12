#!/usr/bin/env bash
# P2 end-to-end demo (T208): the contracts and policies behind the cold-chain fruit story, imported with their
# hashes on chain, searched (vector + BM25 + rerank) and answered with verified citations; then one original
# is edited in S3 and the same question no longer uses it. See docs/demo/p2.md.
#
#   make demo-p2                 # build, start throwaway dependencies and services, run, tear down
#   CHAIN=fisco make demo-p2   # start a temporary FISCO BCOS node
#   KEEP=1 make demo-p2          # leave everything running afterwards (stop with: make demo-p2-down)
#   SKIP_BUILD=1 make demo-p2    # reuse the jars of the previous build
#
# Where: a cloud session or a remote host with ~3 GB free memory and Docker (measured peak about 2.4 GB). Never on a laptop (AGENTS.md 5.1).
# Needs JDK 25 in JAVA_HOME, docker compose, curl, jq, and TRUSTSCF_DASHSCOPE_API_KEY in the environment
# (Qwen embeddings, rerank and answers; about 40 model calls per run).
#
# Secrets (MySQL, S3, Elasticsearch, Milvus) are random per run, kept in a 600 file under the work directory
# and never printed. The model key is passed to knowledge through its environment only.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DEMO=$ROOT/tools/demo
WORK=${DEMO_WORK:-$ROOT/target/demo-p2}
MVN=${MVN:-$ROOT/mvnw}
COMPOSE=(docker compose -f "$DEMO/compose-p2.yml")
CONTRACTS=${CONTRACTS:-2}         # documents per contract kind (purchase, factoring, warehousing)
POLICIES=${POLICIES:-1}           # documents per policy kind (financing, cold chain, confirmation)

PORT_LEDGER=28080 PORT_KNOWLEDGE=28083
LEDGER_URL=http://127.0.0.1:$PORT_LEDGER
KNOWLEDGE_URL=http://127.0.0.1:$PORT_KNOWLEDGE
SECRET_VARS=(DEMO_MYSQL_ROOT_PASSWORD DEMO_MYSQL_LEDGER_PASSWORD DEMO_MYSQL_KNOWLEDGE_PASSWORD DEMO_S3_ACCESS_KEY
             DEMO_S3_SECRET_KEY DEMO_ELASTIC_PASSWORD DEMO_MILVUS_ROOT_PASSWORD)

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
[[ -n "${TRUSTSCF_DASHSCOPE_API_KEY:-}" ]] || die "TRUSTSCF_DASHSCOPE_API_KEY must be set (Qwen embeddings, rerank, answers)"
JAVA25=$JAVA_HOME/bin/java

mkdir -p "$WORK"
chmod 700 "$WORK"
PIDS=()

cleanup() {
  local status=$?
  if [[ "${KEEP:-0}" == 1 && $status == 0 ]]; then
    printf '\nKEEP=1: services and dependencies keep running (pids in %s/pids). Stop: make demo-p2-down\n' "$WORK"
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
    printf 'FISCO cleanup failed, retry make demo-p2-down\n' >&2
    (( status != 0 )) || exit "$chain_status"
  fi
}
trap cleanup EXIT

# ---------------------------------------------------------------------------------------------- build
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  say "0. Build (JDK 25)"
  "$MVN" -B -ntp -q install -DskipTests -pl services/ledger,services/knowledge,tools/doc-datagen,tools/demo -am
fi
jar_of() { ls "$ROOT/$1"/target/*-0.1.0-SNAPSHOT.jar | grep -v original | head -1; }

# ---------------------------------------------------------------------------------------------- secrets
rand() { head -c 64 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c "${1:-24}"; }
umask 077
cat > "$WORK/secrets.env" <<SECRETS
DEMO_MYSQL_ROOT_PASSWORD=$(rand)
DEMO_MYSQL_LEDGER_PASSWORD=$(rand)
DEMO_MYSQL_KNOWLEDGE_PASSWORD=$(rand)
DEMO_S3_ACCESS_KEY=demo$(rand 12)
DEMO_S3_SECRET_KEY=$(rand 32)
DEMO_ELASTIC_PASSWORD=$(rand)
DEMO_MILVUS_ROOT_PASSWORD=$(rand)
SECRETS
umask 022
set -a; . "$WORK/secrets.env"; set +a

# ---------------------------------------------------------------------------------------------- dependencies
say "1. Throwaway dependencies (MySQL, SeaweedFS, Elasticsearch, Milvus)"
"${COMPOSE[@]}" --env-file "$WORK/secrets.env" up -d --wait --quiet-pull > "$WORK/compose.log" 2>&1 \
  || die "dependencies did not become healthy, see $WORK/compose.log"
info "all healthy"

# ---------------------------------------------------------------------------------------------- services
start_service() { # name port extra-env...
  local name=$1 port=$2; shift 2
  local jvm=()
  [[ "$name" != ledger ]] || jvm=("${LEDGER_JVM[@]}")
  env SERVER_PORT="$port" "$@" "$JAVA25" -Xmx384m "${jvm[@]}" -jar "$(jar_of "services/$name")" > "$WORK/$name.log" 2>&1 &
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
  echo SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:23306/$1" SPRING_DATASOURCE_USERNAME="$1" \
    SPRING_DATASOURCE_PASSWORD="$2"
}

start_demo_chain
say "2. Services: ledger ($CHAIN_MODE chain) and knowledge"
# shellcheck disable=SC2046
start_service ledger $PORT_LEDGER $(mysql_env trustscf_ledger "$DEMO_MYSQL_LEDGER_PASSWORD") \
  "${LEDGER_ENV[@]}"
# shellcheck disable=SC2046
start_service knowledge $PORT_KNOWLEDGE $(mysql_env trustscf_knowledge "$DEMO_MYSQL_KNOWLEDGE_PASSWORD") \
  TRUSTSCF_ENV=demo TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL=$LEDGER_URL \
  S3_ENDPOINT=http://127.0.0.1:28333 S3_ACCESS_KEY="$DEMO_S3_ACCESS_KEY" S3_SECRET_KEY="$DEMO_S3_SECRET_KEY" \
  MILVUS_URL=http://127.0.0.1:29530 MILVUS_TOKEN="root:$DEMO_MILVUS_ROOT_PASSWORD" \
  ELASTICSEARCH_URL=http://127.0.0.1:29200 ELASTIC_PASSWORD="$DEMO_ELASTIC_PASSWORD"
wait_ready ledger $PORT_LEDGER
wait_ready knowledge $PORT_KNOWLEDGE

# ---------------------------------------------------------------------------------------------- import
say "3. Import: doc-datagen writes the synthetic contracts and policies and posts each version to knowledge"
rm -rf "$WORK/docs"
"$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/doc-datagen)" --contracts "$CONTRACTS" --policies "$POLICIES" \
  --revise 1 --out "$WORK/docs" --knowledge-url "$KNOWLEDGE_URL" > "$WORK/doc-datagen.log" 2>&1 \
  || die "doc-datagen failed, see $WORK/doc-datagen.log"
MANIFEST=$WORK/docs/manifest.json
info "$(jq '.documents | length' "$MANIFEST") versions imported (originals to S3, hashes to the ledger as DOC:<docId>:v<n>)"
"$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/doc-datagen)" --contracts "$CONTRACTS" --policies "$POLICIES" \
  --revise 1 --out "$WORK/docs-replay" --knowledge-url "$KNOWLEDGE_URL" > "$WORK/doc-datagen-replay.log" 2>&1 \
  || die "doc-datagen replay failed, see $WORK/doc-datagen-replay.log"
info "the same import again is a replay: knowledge answers with the stored versions and anchors nothing twice"

driver() { "$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/demo)" p2 --knowledge-url "$KNOWLEDGE_URL" \
  --ledger-url "$LEDGER_URL" --manifest "$MANIFEST" "$@"; }
driver --phase story || die "story steps failed"

# ---------------------------------------------------------------------------------------------- tampering
DOC=$(jq -r '[.documents[] | select((.docId | startswith("contract-purchase-")) and .version > 1)][0]
             | "\(.docId) \(.version)"' "$MANIFEST")
read -r DOC_ID DOC_V <<<"$DOC"
PRICE=$(jq -r --arg d "$DOC_ID" --argjson v "$DOC_V" '.documents[] | select(.docId == $d and .version == $v)
             | .facts[] | select(.key == "unit_price") | .value' "$MANIFEST" | grep -oE '^[0-9]+')
EDITED=$((PRICE * 9 / 10))
say "C. Tampering: someone lowers the unit price in the stored original of $DOC_ID v$DOC_V ($PRICE -> $EDITED)"
HASH=$(curl -fsS "$KNOWLEDGE_URL/api/knowledge/documents/$DOC_ID/versions/$DOC_V" | jq -r .contentHash)
OBJECT="trustscf-knowledge/documents/$DOC_ID/$HASH"
s3() { # method path [data-file]; credentials go through a curl config on stdin, never the command line
  local extra=()
  [[ -n "${3:-}" ]] && extra=(--data-binary "@$3" -H 'Content-Type: text/markdown; charset=UTF-8')
  printf 'user = "%s:%s"\n' "$DEMO_S3_ACCESS_KEY" "$DEMO_S3_SECRET_KEY" | \
    curl -fsS -K - --aws-sigv4 "aws:amz:us-east-1:s3" -X "$1" "${extra[@]}" "http://127.0.0.1:28333/$2"
}
s3 GET "$OBJECT" > "$WORK/original.md"
grep -q "$PRICE" "$WORK/original.md" || die "the original does not state $PRICE"
sed "s/$PRICE/$EDITED/g" "$WORK/original.md" > "$WORK/tampered.md"
s3 PUT "$OBJECT" "$WORK/tampered.md" >/dev/null
info "overwrote s3://$OBJECT: $(grep -c "$EDITED" "$WORK/tampered.md") line(s) now say $EDITED; the index and the chain are untouched"

driver --phase tampered --tampered-value "$EDITED" || die "tampering steps failed"

report_demo_chain
say "Done: documents anchored and indexed -> answers with verified citations, a side-by-side conflict and a refusal,
   and the edited original was caught before its figure reached an answer."
