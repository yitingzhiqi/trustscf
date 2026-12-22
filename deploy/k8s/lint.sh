#!/usr/bin/env bash
# Lint and render the service chart with every values-<service>.yaml. Needs Helm 4, no cluster.
# HELM may be a whole command, e.g. a `docker run ... alpine/helm:4.3.2`; paths are relative to the repository.
set -euo pipefail

cd "$(dirname "$0")/../.."
read -ra helm <<< "${HELM:-helm}"
chart=deploy/helm/trustscf-service
for values in "$chart"/values-*.yaml; do
  service=$(basename "$values" .yaml)
  service=${service#values-}
  [[ -d "services/$service" ]] || { echo "$values: there is no services/$service" >&2; exit 1; }
  "${helm[@]}" lint --strict --quiet "$chart" -f "$values"
  "${helm[@]}" template "$service" "$chart" -n trustscf-dev -f "$values" > /dev/null
  echo "ok $service"
done
