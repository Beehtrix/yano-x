#!/usr/bin/env bash
# ADR-072 M3 DevKit run: the gateway ceremony with three operators on one machine, standard commands only.
# Usage (from an empty run directory): TOKEN_ASSET=<policy>.<name> YANO_HOME=<dist> m3a-devkit-ceremony.sh <step>
# Steps in order: setup prepare seal join start anchor deploy verify restart status; stop ends the three nodes.
# Never resets DevKit. Ports avoid the reserved ranges. Prints no key or seed.
set -euo pipefail
RUN="${RUN_DIR:-$PWD}"   # the run directory (node directories, draft, records)
: "${YANO_HOME:?set YANO_HOME to the extracted Yano X distribution}"
CLI="$YANO_HOME/tools/yano-appchain/bin/yano-appchain"
[ -x "$CLI" ] || CLI="$(ls "$YANO_HOME"/tools/*/bin/yano-appchain | head -1)"
export YANO_HOME
cd "$RUN"
step() { echo; echo "=== $*"; }
port() { case "$1" in alice) echo "$2"1;; bob) echo "$2"2;; carol) echo "$2"3;; esac; }

case "${1:-all}" in
  setup)
    step "1. new + request x3"
    "$CLI" new paydemo --network devkit --operators alice,bob,carol --chain pay=custom-plugin \
      --answer pay.stateMachine=asset-payments \
      --gateway "pay.vaults=lovelace:ADA:6,${TOKEN_ASSET:?set TOKEN_ASSET}:TOK:0" --threshold majority --yes
    for op in alice bob carol; do
      "$CLI" request paydemo.draft.yaml --name "$op" --node-dir "$op" --host 127.0.0.1 \
        --node-port "$(port $op 1397)" --http-port "$(port $op 767)" --no-wait --yes
    done
    ;;
  prepare)
    step "2. gateway prepare (alice)"
    "$CLI" gateway prepare paydemo.draft.yaml --node-dir alice --yes
    ;;
  seal)
    step "seal"
    "$CLI" seal paydemo.draft.yaml
    ;;
  join)
    FP="$("$CLI" inspect paydemo.chain | sed -n 's/.*[Ff]ingerprint[: ]*\([0-9A-Za-z-]*\).*/\1/p' | head -1)"
    for op in alice bob carol; do
      step "join $op"
      "$CLI" join paydemo.chain --node-dir "$op" --expect-fingerprint "$FP" --yes
    done
    ;;
  start)
    for op in alice bob carol; do step "start $op"; "$CLI" start --node-dir "$op" --timeout 900; done
    ;;
  anchor)
    step "3. anchor (alice)"
    "$CLI" anchor paydemo --chain pay --node-dir alice --yes
    ;;
  deploy)
    step "gateway deploy (alice)"
    "$CLI" gateway deploy paydemo --chain pay --node-dir alice --yes
    ;;
  verify)
    for op in alice bob carol; do
      step "gateway verify ($op)"
      "$CLI" gateway verify paydemo.pay.gateway.json --node-dir "$op" --timeout 1800
    done
    ;;
  restart)
    for op in alice bob carol; do
      step "restart $op"; "$CLI" stop --node-dir "$op"; "$CLI" start --node-dir "$op" --timeout 900
    done
    ;;
  status)
    for op in alice bob carol; do step "status $op"; "$CLI" status paydemo --node-dir "$op" || true; done
    ;;
  stop)
    for op in alice bob carol; do "$CLI" stop --node-dir "$op" || true; done
    ;;
  *) echo "usage: $0 setup|prepare|seal|join|start|anchor|deploy|verify|restart|status|stop" >&2; exit 2;;
esac
