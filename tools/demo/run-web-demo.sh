#!/usr/bin/env bash
# Web demo environment (T605): every backend the browser pages need, gateway-edge with the demo login, and the
# built web/ pages, started with one command and left running. See docs/demo/web.md.
#
#   make demo-web          # build, start dependencies, services, data, gateway and pages; keeps running
#   make demo-web-smoke    # Playwright smoke test (web/e2e/) against the running environment
#   make demo-web-down     # stop everything this started and delete its containers
#   SKIP_BUILD=1 make demo-web   # reuse the jars of the previous build
#
# The backend is started by run-p3-demo.sh with WEB_DEMO=1 (same dependencies, ports and compose project as
# demo-p3, so the two cannot run at the same time; work directory target/demo-web). On top of it:
#   - recon-datagen puts one batch with every kind of discrepancy into reconcile (BATCH-00002)
#   - llm-gateway on 127.0.0.1:38087 between knowledge and the models, and two writes the ledger refuses, so that
#     the admin page (T621) has usage, cache results and failed messages to show
#   - mcp-server on 127.0.0.1:38088, so that an MCP client can query the same data (T626, docs/mcp.md)
#   - gateway-edge on 127.0.0.1:38086 with GATEWAY_DEMO_LOGIN_ENABLED=true, routes to the services
#   - web/ built with npm ci && npm run build, served by `vite preview` on 127.0.0.1:4173, which forwards /api
#     and /auth to the gateway (same origin, ADR-0031)
#
# Where: a cloud session or a remote host with ~10 GB free memory and Docker. Never on a laptop (AGENTS.md
# 5.1). Needs what demo-p3 needs (JDK 25, JAVA21_HOME, docker compose, curl, jq, TRUSTSCF_DASHSCOPE_API_KEY)
# plus Node 26 and npm. The demo login hands out every role to anyone who reaches the gateway: the gateway, the
# pages and (in this mode) the services listen on 127.0.0.1 only. Secrets stay in target/demo-web/secrets.env (600) and are never printed.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=$ROOT/target/demo-web
P3=$ROOT/tools/demo/run-p3-demo.sh
PORT_GATEWAY=38086 PORT_MCP=38088 PORT_WEB=4173
RECON_BATCH=BATCH-00002

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
info() { printf '  %s\n' "$*"; }
die() { printf 'DEMO FAILED: %s\n' "$*" >&2; exit 1; }
start_time() { [[ -r "/proc/$1/stat" ]] && sed 's/.*) //' "/proc/$1/stat" | cut -d' ' -f20; }
listening() { (:</dev/tcp/127.0.0.1/"$1") 2>/dev/null; }
node_major() { node -v 2>/dev/null | sed -n 's/^v\([0-9]*\).*/\1/p'; }

down() { WEB_DEMO=1 "$P3" down; }

smoke() {
  [[ -f "$WORK/secrets.env" ]] || die "no running web demo (start it with make demo-web)"
  curl -fsS "http://127.0.0.1:$PORT_WEB/" >/dev/null 2>&1 || die "the pages do not answer on :$PORT_WEB"
  [[ "$(node_major)" -ge 26 ]] 2>/dev/null || die "Node 26 is required (web/.nvmrc)"
  # Only the operator token is handed over, through the environment of the test process; it is never printed.
  local token
  token=$(sed -n 's/^DEMO_SCF_OPERATOR_TOKEN=//p' "$WORK/secrets.env")
  [[ -n "$token" ]] || die "no operator token in $WORK/secrets.env"
  cd "$ROOT/web"
  [[ -x node_modules/.bin/playwright ]] || npm ci --no-audit --no-fund
  TRUSTSCF_E2E_BASE_URL=http://127.0.0.1:$PORT_WEB TRUSTSCF_E2E_SCF_URL=http://127.0.0.1:38081 \
    TRUSTSCF_E2E_OPERATOR_TOKEN=$token TRUSTSCF_E2E_OUTPUT=$WORK/e2e \
    npx playwright test --config e2e/playwright.config.ts
}

case "${1:-up}" in
  down) down; exit ;;
  smoke) smoke; exit ;;
  up) ;;
  *) die "usage: $0 [up|smoke|down]" ;;
esac

# ---------------------------------------------------------------------------------------------- checks
[[ "$(node_major)" -ge 26 ]] 2>/dev/null || die "Node 26 is required for the pages (web/.nvmrc)"
command -v npm >/dev/null || die "npm is required"
[[ ! -f "$WORK/pids" ]] || die "a web demo seems to be running already (stop it with make demo-web-down)"
for port in 38080 38081 38082 38083 38084 38085 38087 $PORT_MCP $PORT_GATEWAY $PORT_WEB; do
  ! listening "$port" || die "127.0.0.1:$port is in use (is demo-p3 running? make demo-p3-down)"
done

# From here on a failure tears everything down again.
trap 'status=$?; if (( status != 0 )); then printf "Cleaning up, logs are in %s\n" "$WORK" >&2; down >/dev/null 2>&1 || true; fi' EXIT

# ---------------------------------------------------------------------------------------------- backend
WEB_DEMO=1 MVN="${MVN:-$ROOT/mvnw}" "$P3"
[[ -f "$WORK/pids" && -f "$WORK/secrets.env" ]] || die "the backend did not leave its pid and secrets files"
set -a; . "$WORK/secrets.env"; set +a
JAVA25=$JAVA_HOME/bin/java
jar_of() { ls "$ROOT/$1"/target/*-0.1.0-SNAPSHOT.jar | grep -v original | head -1; }
remember() { echo "$1 $(start_time "$1")" >> "$WORK/pids"; }

say "6. Reconciliation data: recon-datagen anchors and submits $RECON_BATCH with every kind of discrepancy"
"$JAVA25" -Dstdout.encoding=UTF-8 -jar "$(jar_of tools/recon-datagen)" --batch $RECON_BATCH \
  --ledger-url http://127.0.0.1:38080 --reconcile-url http://127.0.0.1:38082 --run \
  > "$WORK/recon-datagen.log" 2>&1 || die "recon-datagen failed, see $WORK/recon-datagen.log"
info "$RECON_BATCH reconciled; the 四方对账 page shows its findings"

say "6b. Failed messages for the admin page: two writes the ledger refuses, as a careless integration would send them"
# Both confirm a receivable that was never created: a replay is rejected again, discarding settles them.
for n in 1 2; do
  code=$(curl -s -o "$WORK/refused.json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
    -d "{\"businessKey\":\"DEMO-ADMIN-$n\",\"requestId\":\"demo-confirm\",\"from\":\"CREATED\",\"to\":\"CONFIRMED\"}" \
    http://127.0.0.1:38080/api/ledger/state-changes)
  [[ "$code" == 409 ]] || die "ledger answered HTTP $code instead of 409, see $WORK/refused.json"
done
info "two state mismatches wait for an operator"

say "6c. mcp-server on :$PORT_MCP: the same data for MCP clients, read-only (T626, docs/mcp.md)"
env SERVER_ADDRESS=127.0.0.1 SERVER_PORT=$PORT_MCP TRUSTSCF_MCP_LEDGER_BASE_URL=http://127.0.0.1:38080 \
  TRUSTSCF_MCP_SCF_CORE_BASE_URL=http://127.0.0.1:38081 TRUSTSCF_MCP_RECONCILE_BASE_URL=http://127.0.0.1:38082 \
  TRUSTSCF_MCP_IOT_INGEST_BASE_URL=http://127.0.0.1:38083 TRUSTSCF_MCP_KNOWLEDGE_BASE_URL=http://127.0.0.1:38084 \
  "$JAVA25" -Xmx256m -jar "$(jar_of services/mcp-server)" > "$WORK/mcp-server.log" 2>&1 &
remember $!
for _ in $(seq 1 120); do
  curl -fsS "http://127.0.0.1:$PORT_MCP/readyz" >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS "http://127.0.0.1:$PORT_MCP/readyz" >/dev/null 2>&1 || die "mcp-server did not become ready, see $WORK/mcp-server.log"
info "mcp-server ready; clients connect through the gateway: http://127.0.0.1:$PORT_GATEWAY/api/mcp"

say "7. gateway-edge on :$PORT_GATEWAY with the demo login (throwaway environments only)"
# Loopback only: the demo login hands out every role to anyone who reaches this port (ADR-0010).
env SERVER_ADDRESS=127.0.0.1 SERVER_PORT=$PORT_GATEWAY SPRING_DATA_REDIS_HOST=127.0.0.1 SPRING_DATA_REDIS_PORT=36379 \
  GATEWAY_JWT_SECRET="$DEMO_GATEWAY_JWT_SECRET" GATEWAY_DEMO_LOGIN_ENABLED=true \
  LEDGER_URI=http://127.0.0.1:38080 SCF_CORE_URI=http://127.0.0.1:38081 RECONCILE_URI=http://127.0.0.1:38082 \
  IOT_INGEST_URI=http://127.0.0.1:38083 KNOWLEDGE_URI=http://127.0.0.1:38084 RISK_AGENT_URI=http://127.0.0.1:38085 \
  LLM_GATEWAY_URI=http://127.0.0.1:38087 MCP_SERVER_URI=http://127.0.0.1:$PORT_MCP \
  "$JAVA25" -Xmx256m -jar "$(jar_of services/gateway-edge)" > "$WORK/gateway-edge.log" 2>&1 &
remember $!
for _ in $(seq 1 120); do
  curl -fsS "http://127.0.0.1:$PORT_GATEWAY/readyz" >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS "http://127.0.0.1:$PORT_GATEWAY/readyz" >/dev/null 2>&1 || die "gateway-edge did not become ready, see $WORK/gateway-edge.log"
info "gateway-edge ready; POST /auth/demo/token hands out BUYER, SUPPLIER, FUNDER and OPERATOR tokens (15 minutes)"

say "8. Pages: npm ci, vite build, vite preview on :$PORT_WEB (forwards /api and /auth to the gateway)"
(cd "$ROOT/web" && npm ci --no-audit --no-fund && npm run build) > "$WORK/web-build.log" 2>&1 \
  || die "the web build failed, see $WORK/web-build.log"
# Started through node directly (not npx), so that the recorded pid is the server itself.
(cd "$ROOT/web" && exec env TRUSTSCF_GATEWAY_URL=http://127.0.0.1:$PORT_GATEWAY \
  node node_modules/vite/bin/vite.js preview --host 127.0.0.1 --port $PORT_WEB --strictPort) \
  > "$WORK/web-preview.log" 2>&1 &
remember $!
for _ in $(seq 1 30); do
  curl -fsS "http://127.0.0.1:$PORT_WEB/" >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS "http://127.0.0.1:$PORT_WEB/" >/dev/null 2>&1 || die "vite preview did not start, see $WORK/web-preview.log"
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
  -d '{"persona":"BUYER"}' "http://127.0.0.1:$PORT_WEB/auth/demo/token")
[[ "$code" == 200 ]] || die "demo login through the pages answered HTTP $code, see $WORK/gateway-edge.log"
info "demo login through the pages works (token not shown)"

say "Web demo ready: http://127.0.0.1:$PORT_WEB  (a remote host: ssh -L $PORT_WEB:127.0.0.1:$PORT_WEB ...)"
info "Smoke test: make demo-web-smoke    Stop: make demo-web-down"
info "Batches: BATCH-00000 stays cold, BATCH-00001 has a warm spell, $RECON_BATCH holds the reconciliation findings"
