#!/usr/bin/env bash
# Create .env from .env.example with random secrets. Run on the remote host:
#   sudo trustscf-deps env   (runs it in the root-owned checkout /opt/trustscf/deploy)
# Refuses to overwrite an existing .env (that would orphan existing data volumes,
# whose passwords were set on first start). Prints no secret values.
# Safe under failure and concurrency: secrets are written to a private temp file
# in the same directory, checked, then published with link(2), which is atomic
# and fails if .env already exists. A failed run leaves no half-written .env.
set -euo pipefail
cd "$(dirname "$0")/../.."

if [[ -e .env ]]; then
  echo ".env already exists; not touching it" >&2
  exit 1
fi

rand() { openssl rand -hex 16; }   # 32 hex chars: letters and digits only

umask 077
TMP="$(mktemp .env.tmp.XXXXXX)"
trap 'rm -f -- "$TMP"' EXIT

# Assign before echo: a failing $(...) inside echo's arguments would be ignored
# by set -e and leave an empty secret behind.
while IFS= read -r line; do
  case "$line" in
    *=CHANGE_ME_BASE64) value="$(openssl rand -base64 48)"; value="${value//$'\n'/}" ;;
    *=CHANGE_ME)        value="$(rand)" ;;
    *)                  echo "$line"; continue ;;
  esac
  [[ -n "$value" ]] || { echo "secret generation failed; .env not created" >&2; exit 1; }
  echo "${line%%=*}=$value"
done < .env.example > "$TMP"

# Check before publishing: same number of lines and no placeholder left.
if [[ "$(wc -l < "$TMP")" -ne "$(wc -l < .env.example)" ]] || grep -qE '=CHANGE_ME(_BASE64)?$' "$TMP"; then
  echo "generated file is incomplete; .env not created" >&2
  exit 1
fi

if ! ln -- "$TMP" .env 2>/dev/null; then
  echo ".env was created by another run meanwhile; not touching it" >&2
  exit 1
fi

echo "wrote .env (mode 600) with $(grep -c . .env) lines; secrets not shown"
