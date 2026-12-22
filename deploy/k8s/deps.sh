#!/usr/bin/env bash
# Prepare the dev namespace on the k3s cluster (T010): namespace, random secrets, MySQL, Redis and Kafka.
#
#   deploy/k8s/deps.sh up      # idempotent: existing secrets and data are kept
#   deploy/k8s/deps.sh down    # DELETES the namespace trustscf-dev with every service, secret and volume in it
#
# Uses the current kubectl context, administrator rights needed. Never against a cluster on a laptop (AGENTS.md
# 5.1). WITH_EMQX=1 also starts the MQTT broker iot-ingest needs. TRUSTSCF_DASHSCOPE_API_KEY, when set, goes into the secrets of the services that call a model. Secrets
# reach kubectl through file descriptors, not the command line, and are never printed.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
NS=trustscf-dev
k() { kubectl -n "$NS" "$@"; }
rand() { openssl rand -hex 16; }
has_secret() { k get secret "$1" >/dev/null 2>&1; }
create_secret() { k create secret generic "$1" --from-env-file=/dev/stdin >/dev/null; echo "secret $1 created"; }

case "${1:-}" in
  up) ;;
  down) kubectl delete namespace "$NS" --ignore-not-found --timeout=5m; exit ;;
  *) echo "usage: $0 up|down" >&2; exit 2 ;;
esac

kubectl apply -f "$ROOT/deploy/k8s/namespace-dev.yaml"

# MySQL reads these only when it initialises an empty volume, so an existing secret is never replaced.
if ! has_secret trustscf-deps; then
  {
    echo "MYSQL_ROOT_PASSWORD=$(rand)"
    for s in LEDGER SCF_CORE RECONCILE KNOWLEDGE RISK_AGENT LLM_GATEWAY; do echo "MYSQL_${s}_PASSWORD=$(rand)"; done
  } | create_secret trustscf-deps
fi
from_deps() { k get secret trustscf-deps -o "jsonpath={.data.$1}" | base64 -d; }

# One secret per service: each pod only sees its own database password.
for service in ledger scf-core reconcile knowledge risk-agent llm-gateway; do
  has_secret "$service-env" && continue
  account=${service^^}
  {
    echo "SPRING_DATASOURCE_PASSWORD=$(from_deps "MYSQL_${account//-/_}_PASSWORD")"
    case "$service" in
      scf-core) echo "TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN=$(rand)$(rand)" ;;
      knowledge|risk-agent|llm-gateway)
        [[ -z "${TRUSTSCF_DASHSCOPE_API_KEY:-}" ]] || echo "TRUSTSCF_DASHSCOPE_API_KEY=$TRUSTSCF_DASHSCOPE_API_KEY" ;;
    esac
  } | create_secret "$service-env"
done
has_secret gateway-edge-env || echo "GATEWAY_JWT_SECRET=$(openssl rand -base64 32)" | create_secret gateway-edge-env

# The same account script as compose: one least-privilege account per service database.
k create configmap mysql-init --from-file="$ROOT/deploy/compose/mysql/init/02-service-accounts.sh" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
k apply -f "$ROOT/deploy/k8s/deps-dev.yaml"
workloads=(statefulset/mysql deployment/redis statefulset/kafka)
if [[ "${WITH_EMQX:-0}" == 1 ]]; then
  k apply -f "$ROOT/deploy/k8s/emqx-dev.yaml"
  workloads+=(deployment/emqx)
fi
for w in "${workloads[@]}"; do k rollout status "$w" --timeout=5m; done
