#!/usr/bin/env bash
# Business smoke test of the dev namespace (T010): one order from placement to a confirmed receivable, through
# gateway-edge as a client would, then the receivable's history read back from the ledger. Touches every hop:
# gateway (JWT, Redis) -> scf-core (MySQL, outbox) -> ledger (MySQL, chain).
#
#   deploy/k8s/smoke.sh        # needs ledger, scf-core and gateway-edge deployed; curl, jq, openssl, kubectl
#
# Every run creates one new synthetic order. The JWT key is read from the cluster and never printed.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
NS=trustscf-dev
PORT=${SMOKE_PORT:-18080}
URL=http://127.0.0.1:$PORT
RUN=smoke-$(date +%s)-$RANDOM
work=$(mktemp -d)
die() { echo "SMOKE FAILED: $*" >&2; exit 1; }

kubectl -n "$NS" port-forward svc/gateway-edge "$PORT:8080" --address 127.0.0.1 > "$work/port-forward.log" 2>&1 &
forward=$!
trap 'kill "$forward" 2>/dev/null || true; rm -rf -- "$work"' EXIT
for _ in {1..50}; do curl -fsS "$URL/readyz" >/dev/null 2>&1 && break; kill -0 "$forward" 2>/dev/null || break; sleep 0.2; done
kill -0 "$forward" 2>/dev/null || die "port-forward ended: $(tail -1 "$work/port-forward.log")"
curl -fsS "$URL/readyz" >/dev/null || die "gateway-edge is not ready"

GATEWAY_JWT_SECRET=$(kubectl -n "$NS" get secret gateway-edge-env -o 'jsonpath={.data.GATEWAY_JWT_SECRET}' | base64 -d)
export GATEWAY_JWT_SECRET
# Headers go through files (mode 600 in a private directory) so that no token shows up in the process list.
umask 077
for party in BUYER SUPPLIER; do
  printf 'Authorization: Bearer %s\n' "$(ROLES=$party "$ROOT/services/gateway-edge/scripts/dev-token.sh" "$party-0001")" > "$work/$party"
done

call() { # expected-status party method path [step [json]]
  local want=$1 party=$2 method=$3 path=$4 step=${5:-} json=${6:-} got
  local args=(-sS -o "$work/body" -w '%{http_code}' -X "$method" -H "@$work/$party")
  [[ -z "$step" ]] || args+=(-H "Idempotency-Key: $RUN-$step")
  [[ -z "$json" ]] || args+=(-H 'Content-Type: application/json' -d "$json")
  got=$(curl "${args[@]}" "$URL$path") || die "$method $path: no answer"
  [[ "$got" == "$want" ]] || die "$method $path: HTTP $got instead of $want: $(head -c 300 "$work/body")"
}
field() { jq -er "$1" "$work/body" || die "no $1 in the answer"; }

[[ "$(curl -sS -o /dev/null -w '%{http_code}' "$URL/api/scf/orders/1")" == 401 ]] || die "a call without a token was not refused"
call 403 BUYER GET /api/ledger/internal/messages?status=DEAD
echo "[1] gateway-edge: no token 401, internal endpoint 403"

order='{"buyerId":"BUYER-0001","supplierId":"SUPPLIER-0001","sku":"FRUIT-CHERRY-5KG","quantity":100,"unitPrice":"86.50"}'
call 201 BUYER POST /api/scf/orders order "$order"
id=$(field .id)
call 200 BUYER POST /api/scf/orders order "$order"
[[ "$(field .id)" == "$id" ]] || die "the replayed request created a second order"
echo "[2] scf-core: order $id placed, the same request again returned the same order"

call 200 SUPPLIER POST "/api/scf/orders/$id/shipment" ship
call 200 BUYER POST "/api/scf/orders/$id/receipt" receive '{"receivedQuantity":100}'
receivable=$(field .receivable.id)
call 200 BUYER POST "/api/scf/receivables/$receivable/confirmation" confirm
[[ "$(field .status)" == CONFIRMED ]] || die "receivable is $(field .status), not CONFIRMED"
echo "[3] scf-core: shipped, received, receivable $receivable confirmed"

for _ in {1..30}; do
  call 200 BUYER GET "/api/ledger/history/RCV-$receivable"
  jq -e 'any(.[]; .to == "CONFIRMED")' "$work/body" >/dev/null && { events=$(field length); break; }
  sleep 1
done
[[ -n "${events:-}" ]] || die "the confirmation did not reach the ledger in 30 s"
echo "[4] ledger: $events events for the receivable, the confirmation is on the chain"
echo "SMOKE PASSED"
