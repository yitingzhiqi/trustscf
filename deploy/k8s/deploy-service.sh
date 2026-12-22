#!/usr/bin/env bash
# Roll out one service to the dev namespace with Helm, smoke-test it, and go back to the last good revision if
# the test fails (T010). Used by `make k8s-deploy` and by the Jenkins deploy stage, so both do the same thing.
#
#   deploy/k8s/deploy-service.sh <service> <image-tag>
#
#   IMAGE_REGISTRY     image prefix ending in '/', default trustscf/ (images imported into k3s directly)
#   IMAGE_PULL_SECRET  name of an existing docker-registry secret, for private images
#   REGISTRY_MIRROR    prefix ending in '/' for the busybox image of the smoke test
#   HELM               helm command, default helm (version 4)
set -euo pipefail

service=${1:?usage: deploy-service.sh <service> <image-tag>}
tag=${2:?usage: deploy-service.sh <service> <image-tag>}
NS=trustscf-dev
HELM=${HELM:-helm}
CHART=$(cd "$(dirname "$0")/../helm/trustscf-service" && pwd)
values=$CHART/values-$service.yaml
[[ "$service" =~ ^[a-z][a-z-]*$ && -f "$values" ]] || { echo "unknown service '$service': no $values" >&2; exit 2; }

args=(--set "image.repository=${IMAGE_REGISTRY:-trustscf/}$service" --set-string "image.tag=$tag"
      --set "testImage=${REGISTRY_MIRROR:-}busybox:1.37")
[[ -z "${IMAGE_PULL_SECRET:-}" ]] || args+=(--set "imagePullSecrets[0]=$IMAGE_PULL_SECRET")

# Last good revision, empty on the first install. --rollback-on-failure only covers the upgrade itself; a smoke
# test that fails afterwards is rolled back below.
previous=$("$HELM" history "$service" -n "$NS" 2>/dev/null | awk -F'\t' '$3 ~ /^ *deployed *$/ {gsub(/ /, "", $1); r = $1} END {print r}') || true

"$HELM" upgrade --install "$service" "$CHART" -n "$NS" -f "$values" "${args[@]}" --rollback-on-failure --timeout 5m
if "$HELM" test "$service" -n "$NS" --logs --timeout 2m; then
  echo "$service $tag deployed"
  exit 0
fi
if [[ -n "$previous" ]]; then
  echo "Smoke test failed: rolling $service back to revision $previous" >&2
  "$HELM" rollback "$service" "$previous" -n "$NS" --wait --timeout 5m
  status=$("$HELM" status "$service" -n "$NS")
  grep -q '^STATUS: deployed$' <<< "$status" || echo "rollback of $service did not finish, check it by hand" >&2
else
  # Nothing to go back to. The release stays so its pods and logs can be inspected.
  echo "Smoke test failed on the first install; remove it with: helm uninstall $service -n $NS" >&2
fi
exit 1
