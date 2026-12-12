# shellcheck shell=bash
# Shared by the P1–P3 demo launchers. The chain directory identifies a retained FISCO run even when
# demo-pN-down is called without CHAIN in the environment.
CHAIN_MODE=${CHAIN-memory}
FISCO_WORK=$(realpath -m -- "$WORK/fisco")
LEDGER_ENV=(TRUSTSCF_LEDGER_CHAIN_MODE=IN_MEMORY)
LEDGER_JVM=()

check_demo_chain() {
  case "$CHAIN_MODE" in
    memory|fisco) ;;
    *) die "CHAIN must be memory or fisco" ;;
  esac
  [[ ! -e "$FISCO_WORK" ]] || die "FISCO work directory already exists; run the demo's down target first"
}

start_demo_chain() {
  [[ "$CHAIN_MODE" == fisco ]] || return 0
  "$DEMO/fisco/chain.sh" up "$FISCO_WORK" || die "could not start the temporary FISCO chain"
  FISCO_CONTRACT=$(<"$FISCO_WORK/contract-address")
  LEDGER_ENV=(TRUSTSCF_LEDGER_CHAIN_MODE=FISCO "FISCO_CONFIG=$FISCO_WORK/config.toml" FISCO_GROUP=group0
    "TRUSTSCF_LEDGER_CONTRACT_ADDRESS=$FISCO_CONTRACT")
  LEDGER_JVM=(--enable-native-access=ALL-UNNAMED "-Djava.library.ffipath=$FISCO_WORK/fisco-native")
}

down_demo_chain() {
  [[ ! -d "$FISCO_WORK" ]] || "$DEMO/fisco/chain.sh" down "$FISCO_WORK"
}

report_demo_chain() {
  info "Chain mode: $CHAIN_MODE"
  if [[ "$CHAIN_MODE" == fisco ]]; then
    local height
    height=$("$DEMO/fisco/chain.sh" height "$FISCO_WORK") || die "could not read the final FISCO block height"
    info "TrustLedger $FISCO_CONTRACT, final block $height"
  fi
}
