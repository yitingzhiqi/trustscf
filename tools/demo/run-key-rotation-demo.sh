#!/usr/bin/env bash
# T619: rotate a vendor key under load without restarting the gateway. JDK 25 only: no containers, a stand-in
# vendor, made-up keys. SKIP_BUILD=1 reuses the jars. See docs/key-rotation.md.
set -euo pipefail
umask 077

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
MVN=${MVN:-$ROOT/mvnw}
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/}java
"$JAVA" -XshowSettings:properties -version 2>&1 | grep 'java.specification.version = 25$' >/dev/null \
  || { echo 'JDK 25 is required' >&2; exit 1; }

cd "$ROOT"
if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  "$MVN" ${MVN_FLAGS:--B -ntp} -q package -DskipTests -pl services/llm-gateway,tools/demo -am
fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
"$JAVA" -jar tools/demo/target/demo-p1-0.1.0-SNAPSHOT.jar key-rotation \
  services/llm-gateway/target/llm-gateway-0.1.0-SNAPSHOT.jar "$work" \
  || { tail -n 20 "$work/gateway.log" 2>/dev/null >&2; exit 1; }
