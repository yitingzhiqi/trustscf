#!/usr/bin/env bash
# Rebuild, switch, roll back and drop the knowledge search index (T617, ADR-0041) through the operator API.
#
#   index.sh status
#   index.sh rebuild [--no-switch]   build an index with the current rules and settings, wait, switch searches to it
#   index.sh rollback                switch back to the index that answered before
#   index.sh drop                    delete the standby index (no rollback to it afterwards)
#
# KNOWLEDGE_URL            default http://localhost:8083; or the gateway, e.g. http://localhost:8080
# TRUSTSCF_OPERATOR_TOKEN  JWT with role OPERATOR for the gateway. Without it the caller headers the gateway would
#                          set are sent, which only works directly against knowledge on a trusted network
# INDEX_WAIT_SECONDS       how long rebuild waits, default 1800. The build goes on in the service afterwards;
#                          run rebuild again to keep waiting
set -euo pipefail

base="${KNOWLEDGE_URL:-http://localhost:8083}/api/knowledge/ops/index"
wait_seconds="${INDEX_WAIT_SECONDS:-1800}"
poll_seconds="${INDEX_POLL_SECONDS:-2}"

die() { echo "knowledge-index: $*" >&2; exit 1; }

for tool in curl jq; do
  command -v "$tool" > /dev/null || die "$tool is required"
done

# Prints the body; a refusal ends the script with the service's own explanation. The token goes to curl on
# standard input, so it never shows up in the process list.
api() {
  local method="$1" path="$2" out code
  if ! out=$({
    if [[ -n "${TRUSTSCF_OPERATOR_TOKEN:-}" ]]; then
      printf 'header = "Authorization: Bearer %s"\n' "$TRUSTSCF_OPERATOR_TOKEN"
    else
      printf 'header = "X-Caller-Id: make-index"\nheader = "X-Caller-Roles: OPERATOR"\n'
    fi
  } | curl -sS --max-time 60 -K - -X "$method" -w '\n%{http_code}' "$base$path"); then
    die "cannot reach $base"
  fi
  code="${out##*$'\n'}"
  out="${out%$'\n'*}"
  if [[ "$code" != 2* ]]; then
    die "$method $path answered $code: $(jq -r '[.code, .detail] | map(select(. != null)) | join(": ")' \
      <<< "$out" 2> /dev/null || true)"
  fi
  printf '%s\n' "$out"
}

status() {
  api GET "" | jq -r '
    "configured: \(.configured | tojson)",
    (if .upToDate then "searches use an index built with these rules and settings"
     else "searches use an index built with OTHER rules or settings: run make index-rebuild" end),
    (.generations[] | "generation \(.index.generation)  \(.index.status)  \(.index.spec | tojson)"
      + (if (.versions | length) == 0 then ""
         else "\n    versions: \(.versions | tojson), documents behind: \(.behindCount)"
           + (if ((.missingVectors // {}) | length) == 0 then ""
              else "\n    vectors still missing: \(.missingVectors | tojson); they are added once that embedding model works"
              end) end))'
}

# The one standby generation, or nothing.
standby() { api GET "" | jq -c '[.generations[] | select(.index.status == "STANDBY")][0] // empty'; }

rebuild() {
  local switch=yes answer outcome id deadline view behind pending missing
  case "${1:-}" in
    "") ;;
    --no-switch) switch=no ;;
    *) die "unknown option $1" ;;
  esac
  answer=$(api POST /rebuild)
  outcome=$(jq -r .outcome <<< "$answer")
  id=$(jq -r .index.generation <<< "$answer")
  if [[ "$outcome" == UP_TO_DATE ]]; then
    echo "generation $id already has the current rules and settings; nothing to do"
    return
  fi
  echo "$outcome generation $id"
  deadline=$((SECONDS + wait_seconds))
  while true; do
    view=$(api GET "" | jq -c --argjson id "$id" '.generations[] | select(.index.generation == $id)')
    behind=$(jq -r .behindCount <<< "$view")
    pending=$(jq -r '.versions.PENDING // 0' <<< "$view")
    missing=$(jq -r '[(.missingVectors // {})[]] | add // 0' <<< "$view")
    echo "generation $id: $pending version(s) waiting, $missing without the vectors of one model, $behind document(s) behind"
    [[ "$behind" == 0 ]] && break
    if [[ "$pending" == 0 && "$missing" == 0 ]]; then
      die "generation $id cannot be completed: $(jq -r '.behind | join(", ")' <<< "$view"). Their originals are" \
        "missing or altered: restore them (or import a new version) and run rebuild again. Searches did not change"
    fi
    ((SECONDS < deadline)) || die "still building after ${wait_seconds}s; run rebuild again to keep waiting." \
      "If nothing moves, check whether an embedding model is down (service log)"
    sleep "$poll_seconds"
  done
  if [[ "$switch" == no ]]; then
    echo "generation $id is complete; run rebuild without --no-switch to switch searches to it"
    return
  fi
  api POST "/generations/$id/activate" > /dev/null
  echo "searches now use generation $id; the previous one is kept (make index-rollback, or make index-drop to delete it)"
}

rollback() {
  local view id
  view=$(standby)
  [[ -n "$view" ]] || die "there is no standby index to go back to"
  id=$(jq -r .index.generation <<< "$view")
  # A rebuild in progress is a standby too, but going "back" to it would be a switch forward.
  [[ "$(jq -r .index.activatedAt <<< "$view")" != null ]] \
    || die "generation $id never answered searches; it is a rebuild, not a previous index"
  api POST "/generations/$id/activate" > /dev/null
  echo "searches are back on generation $id"
}

drop() {
  local view id
  view=$(standby)
  [[ -n "$view" ]] || die "there is no standby index to drop"
  id=$(jq -r .index.generation <<< "$view")
  api DELETE "/generations/$id" > /dev/null
  echo "generation $id is being deleted"
}

command="${1:-status}"
[[ $# -gt 0 ]] && shift
case "$command" in
  status | rebuild | rollback | drop) "$command" "$@" ;;
  *) die "usage: index.sh status|rebuild [--no-switch]|rollback|drop" ;;
esac
