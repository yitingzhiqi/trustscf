#!/usr/bin/env bash
# headersHelper for Claude Code (docs/mcp.md): prints {"Authorization": "Bearer <token>"} for one demo persona of
# a throwaway demo environment (make demo-web). Claude Code runs it on every connection and again after a 401, so
# the 15-minute demo tokens renew themselves.
#
#   demo-headers.sh BUYER|SUPPLIER|FUNDER|OPERATOR
#
# Needs curl and jq. The gateway address comes from the server URL Claude Code passes in; TRUSTSCF_GATEWAY_URL
# overrides it. Works only where GATEWAY_DEMO_LOGIN_ENABLED=true (ADR-0010).
set -euo pipefail

persona="${1:?usage: demo-headers.sh BUYER|SUPPLIER|FUNDER|OPERATOR}"
[[ "$persona" =~ ^[A-Z]+$ ]] || { echo "persona must be upper-case letters" >&2; exit 2; }
url="${CLAUDE_CODE_MCP_SERVER_URL:-}"
gateway="${TRUSTSCF_GATEWAY_URL:-${url%/api/mcp}}"
[[ -n "$gateway" ]] || gateway=http://127.0.0.1:38086

curl -fsS --max-time 8 -X POST -H 'Content-Type: application/json' -d "{\"persona\":\"$persona\"}" \
  "$gateway/auth/demo/token" | jq -c '{Authorization: ("Bearer " + .accessToken)}'
