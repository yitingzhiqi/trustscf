#!/usr/bin/env bash
# Create .env from .env.example with random secrets. Run on the remote host:
#   cd /opt/trustscf/repo && deploy/remote/gen-env.sh
# Refuses to overwrite an existing .env (that would orphan existing data volumes,
# whose passwords were set on first start). Prints no secret values.
set -euo pipefail
cd "$(dirname "$0")/../.."

if [[ -e .env ]]; then
  echo ".env already exists; not touching it" >&2
  exit 1
fi

rand() { openssl rand -hex 16; }   # 32 hex chars: letters and digits only

umask 077
while IFS= read -r line; do
  case "$line" in
    *=CHANGE_ME_BASE64) echo "${line%%=*}=$(openssl rand -base64 48 | tr -d '\n')" ;;
    *=CHANGE_ME)        echo "${line%%=*}=$(rand)" ;;
    *)                  echo "$line" ;;
  esac
done < .env.example > .env

echo "wrote .env (mode 600) with $(grep -c . .env) lines; secrets not shown"
