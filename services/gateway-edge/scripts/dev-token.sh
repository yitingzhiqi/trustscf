#!/usr/bin/env bash
# Mint a short-lived HS256 JWT for calling gateway-edge in a throwaway environment
# (make dev-run S=gateway-edge, CI). Not an identity provider: see ADR-010.
#
#   export GATEWAY_JWT_SECRET=$(openssl rand -base64 32)   # once, before starting the gateway
#   TOKEN=$(services/gateway-edge/scripts/dev-token.sh partner-a)
#   curl -H "Authorization: Bearer $TOKEN" localhost:8080/api/scf/...
#
# The token goes to stdout only; do not paste it into logs, PRs or chats.
set -euo pipefail

sub="${1:?usage: dev-token.sh <caller-id> [ttl-seconds]}"
ttl="${2:-900}"
: "${GATEWAY_JWT_SECRET:?export GATEWAY_JWT_SECRET (Base64, >= 32 bytes) first}"
iss="${GATEWAY_JWT_ISSUER:-trustscf-dev}"
aud="${GATEWAY_JWT_AUDIENCE:-trustscf-api}"

if [[ ! "$sub" =~ ^[A-Za-z0-9._-]{1,64}$ ]]; then
  echo "caller id must match [A-Za-z0-9._-]{1,64}" >&2
  exit 2
fi

b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
now=$(date +%s)
header=$(printf '{"alg":"HS256","typ":"JWT"}' | b64url)
payload=$(printf '{"iss":"%s","aud":"%s","sub":"%s","iat":%d,"exp":%d}' "$iss" "$aud" "$sub" "$now" "$((now + ttl))" | b64url)
key_hex=$(printf '%s' "$GATEWAY_JWT_SECRET" | openssl base64 -d -A | od -An -vtx1 | tr -d ' \n')
signature=$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -mac HMAC -macopt "hexkey:$key_hex" -binary | b64url)
printf '%s.%s.%s\n' "$header" "$payload" "$signature"
