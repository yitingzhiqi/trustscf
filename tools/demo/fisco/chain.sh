#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
VERSION=v3.12.1
IMAGE=fiscoorg/fiscobcos:$VERSION
BUILD_URL=https://github.com/FISCO-BCOS/FISCO-BCOS/releases/download/$VERSION/build_chain.sh
BUILD_SHA=27c180a4621fd19f43a60bd1cae70f25df9e6afa2c51a68c5919dcd3a0e2c7ee
P2P_PORT=30330
RPC_PORT=30220
JAVA=${JAVA_HOME:+$JAVA_HOME/bin/}java
JAR=$ROOT/tools/demo/target/demo-p1-0.1.0-SNAPSHOT.jar

die() { printf 'FISCO: %s\n' "$*" >&2; exit 1; }

[[ $# == 2 ]] || die "usage: $0 {up|down|height} <work directory under target/>"
WORK=$(realpath -m -- "$2")
[[ "$WORK" == "$ROOT/target/"* && "$WORK" != *[[:cntrl:]]* ]] || die "work directory must be under $ROOT/target/"
WORK_HASH=$(printf '%s' "$WORK" | sha256sum)
WORK_HASH=${WORK_HASH%% *}
NAME=trustscf-demo-fisco-${WORK_HASH:0:20}
LABEL=io.github.yitingzhiqi.trustscf.demo.fisco=$WORK_HASH
SDK_HOME=$WORK/home

down() {
  [[ -d "$WORK" ]] || return 0
  [[ -f "$WORK/.trustscf-fisco" ]] || die "refusing to remove an unmarked work directory"
  local container
  container=$(docker ps -aq --filter "label=$LABEL") || return 1
  if [[ -n "$container" ]]; then
    docker rm -fv "$container" >/dev/null || return 1
  fi
  rm -rf -- "$WORK"
}

run_tool() {
  local seconds=$1; shift
  # The SDK can write native data/logs relative to its working directory and user home.
  (cd "$WORK" && timeout --kill-after=2 "${seconds}s" "$JAVA" --enable-native-access=ALL-UNNAMED \
    "-Djava.library.ffipath=$WORK/fisco-native" "-Duser.home=$SDK_HOME" -jar "$JAR" "$@")
}

read_height() {
  local seconds=$1
  rm -f "$WORK/height"
  run_tool "$seconds" fisco-height "$WORK/config.toml" "$WORK/height" >/dev/null 2>&1 &&
    [[ -s "$WORK/height" ]] && [[ $(<"$WORK/height") =~ ^[0-9]+$ ]]
}

toml_path() {
  local value=$1
  value=${value//\\/\\\\}
  printf '%s' "${value//\"/\\\"}"
}

up() {
  local ready_timeout=${FISCO_READY_TIMEOUT:-120}
  [[ "$ready_timeout" =~ ^[1-9][0-9]{0,5}$ ]] || die "FISCO_READY_TIMEOUT must be a positive integer (seconds)"
  [[ -f "$JAR" ]] || die "build tools/demo first"
  local openssl
  openssl=$(command -v openssl) || die "openssl is required"
  docker info --format '{{.ServerVersion}}' >/dev/null || die "Docker is required"
  if ! docker image inspect "$IMAGE" >/dev/null 2>&1 && ! docker pull "$IMAGE" >/dev/null; then
    die "pull failed; try: docker pull mirror.gcr.io/$IMAGE && docker tag mirror.gcr.io/$IMAGE $IMAGE"
  fi

  mkdir -p -- "$(dirname "$WORK")"
  mkdir -m 700 -- "$WORK" || die "work directory already exists; run down before another up"
  touch "$WORK/.trustscf-fisco"
  trap 'status=$?; if (( status != 0 )); then down || printf "FISCO: cleanup failed; run down again\n" >&2; fi' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  mkdir -p "$SDK_HOME/.fisco" "$WORK/fisco-native"
  ln -s "$openssl" "$SDK_HOME/.fisco/tassl-1.1.1b"

  curl -fsSL --max-time 60 "$BUILD_URL" -o "$WORK/build_chain.sh" || die "could not download build_chain.sh"
  printf '%s  %s\n' "$BUILD_SHA" "$WORK/build_chain.sh" | sha256sum --check --status ||
    die "build_chain.sh SHA-256 mismatch"

  local admin
  # The SDK may write to both output streams. Only move the expected public address across this boundary.
  admin=$(run_tool 30 fisco-keygen "$WORK/admin.pem" 2>/dev/null | sed -nE '/^0x[0-9a-fA-F]{40}$/p') ||
    die "administrator key generation failed"
  [[ "$admin" =~ ^0x[0-9a-fA-F]{40}$ ]] || die "administrator address is invalid"
  (cd "$WORK" && HOME="$SDK_HOME" bash build_chain.sh -v "$VERSION" -l 127.0.0.1:1 \
    -p "$P2P_PORT,$RPC_PORT" -D -a "$admin") >/dev/null 2>&1 || die "build_chain.sh failed"

  local node=$WORK/nodes/127.0.0.1/node0 sdk=$WORK/nodes/127.0.0.1/sdk
  local ca=$WORK/nodes/ca
  # OpenSSL 3.5 can emit a v3 root without CA basic constraints from the upstream config.
  # Keep the generated CA key and subject so the node and SDK certificates still chain to it.
  if ! "$openssl" verify -CAfile "$sdk/ca.crt" "$sdk/sdk.crt" "$node/conf/ssl.crt" >/dev/null 2>&1; then
    cat > "$WORK/ca-extensions.cnf" <<'EXTENSIONS'
[ca]
basicConstraints = critical,CA:true
keyUsage = critical,keyCertSign,cRLSign
subjectKeyIdentifier = hash
EXTENSIONS
    "$openssl" x509 -in "$ca/ca.crt" -signkey "$ca/ca.key" -days 365 \
      -extfile "$WORK/ca-extensions.cnf" -extensions ca -out "$WORK/ca.crt" >/dev/null 2>&1 ||
      die "could not add CA constraints to the generated root certificate"
    for certdir in "$sdk" "$node/conf"; do
      cp -- "$WORK/ca.crt" "$certdir/ca.crt"
    done
    "$openssl" verify -CAfile "$sdk/ca.crt" "$sdk/sdk.crt" "$node/conf/ssl.crt" >/dev/null 2>&1 ||
      die "generated node and SDK certificates failed CA verification"
  fi

  local ini=$node/config.ini
  awk '
    /^\[/ { listen = ($0 ~ /^\[(p2p|rpc|web3_rpc)\]$/) }
    listen && /^[[:space:]]*listen_ip[[:space:]]*=/ { sub(/=.*/, "=127.0.0.1"); count++ }
    { print }
    END { if (count != 3) exit 1 }
  ' "$ini" > "$ini.new" || die "could not set all three node listeners to loopback"
  mv -- "$ini.new" "$ini"
  mkdir -p -- "$node/data" "$node/log"
  chmod -R go-rwx -- "$WORK/nodes"

  cat > "$WORK/config.toml" <<CONFIG
[cryptoMaterial]
certPath = "$(toml_path "$sdk")"
[network]
peers = ["127.0.0.1:$RPC_PORT"]
[account]
accountFileFormat = "pem"
accountFilePath = "$(toml_path "$WORK/admin.pem")"
CONFIG
  docker run -d --rm --name "$NAME" --label "$LABEL" --network host --log-driver none \
    --mount "type=bind,src=$node,dst=/data,readonly" --tmpfs /data/data:mode=0700 --tmpfs /data/log:mode=0700 \
    -w /data "$IMAGE" -c config.ini -g config.genesis >/dev/null ||
    die "node container could not start"

  local deadline=$((SECONDS + ready_timeout))
  until read_height "$((deadline - SECONDS > 0 ? deadline - SECONDS : 1))"; do
    (( SECONDS < deadline )) || die "RPC block height unavailable after ${ready_timeout}s"
    sleep 1
  done
  run_tool 60 fisco-deploy "$WORK/config.toml" "$WORK/contract-address" >/dev/null 2>&1 ||
    die "TrustLedger deployment failed"
  read_height 30 || die "could not read block height after deployment"
  printf 'FISCO %s: RPC 127.0.0.1:%s, TrustLedger %s, block %s\n' "$VERSION" "$RPC_PORT" \
    "$(<"$WORK/contract-address")" "$(<"$WORK/height")"
}

case $1 in
  up) up ;;
  down) down ;;
  height)
    [[ -f "$WORK/.trustscf-fisco" ]] || die "chain work directory is missing"
    read_height 30 || die "could not read the current block height"
    cat "$WORK/height"
    ;;
  *) die "usage: $0 {up|down|height} <work directory under target/>" ;;
esac
