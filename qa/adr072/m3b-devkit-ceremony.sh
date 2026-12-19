#!/usr/bin/env bash
# ADR-072 M3b DevKit run: the gateway ceremony with three operators on one machine, standard commands only, through
# the roles, the manifest and status (T10 steps 1-3); and the launch rule's transition (T9) on a one-operator ceremony.
# Usage (from an empty run directory): TOKEN_ASSET=<policy>.<name> YANO_HOME=<dist> m3b-devkit-ceremony.sh <step>
# T10 steps in order: setup prepare seal join start anchor deploy verify role restart status manifest; stop ends them.
# T9 steps (APP=t9demo OPERATORS=alice LEAD=alice, one operator, run after T10's nodes stop):
#   setup prepare seal join start t9-request anchor; stop.
#   t9-request mints a forced request at the chain's inbox before the anchor bootstrap (GW = the GatewayDevnet
#   launcher, qa/harness/asset-gateway/build-tool.sh). The node's L1 delivery starts before the inbox exists, so the
#   ledger records the request and anchor's fresh check finds no orphan; while the node's L1 view is stale, anchor
#   waits (forced-inbox-undecided). The orphan refusal needs a request the ledger never observes; tests cover it.
# Never resets DevKit. Ports avoid the reserved ranges. Prints no key or seed.
set -euo pipefail
RUN="${RUN_DIR:-$PWD}"   # the run directory (node directories, draft, records)
APP="${APP:-paydemo}"
: "${YANO_HOME:?set YANO_HOME to the extracted Yano X distribution}"
CLI="$YANO_HOME/tools/yano-appchain/bin/yano-appchain"
[ -x "$CLI" ] || CLI="$(ls "$YANO_HOME"/tools/*/bin/yano-appchain | head -1)"
export YANO_HOME
cd "$RUN"
step() { echo; echo "=== $*"; }
port() { case "$1" in alice) echo "$2"1;; bob) echo "$2"2;; carol) echo "$2"3;; esac; }
LEAD="${LEAD:-alice}"
OPERATORS="${OPERATORS:-alice bob carol}"

case "${1:-all}" in
  setup)
    step "1. new + request"
    "$CLI" new "$APP" --network devkit --operators "$(echo $OPERATORS | tr ' ' ,)" --chain pay=custom-plugin \
      --answer pay.stateMachine=asset-payments \
      --gateway "pay.vaults=lovelace:ADA:6,${TOKEN_ASSET:?set TOKEN_ASSET}:TOK:0" --threshold majority --yes
    for op in $OPERATORS; do
      "$CLI" request "$APP.draft.yaml" --name "$op" --node-dir "$op" --host 127.0.0.1 \
        --node-port "$(port $op 1397)" --http-port "$(port $op 767)" --no-wait --yes
    done
    ;;
  prepare)
    step "2. gateway prepare ($LEAD)"
    "$CLI" gateway prepare "$APP.draft.yaml" --node-dir "$LEAD" --yes
    ;;
  seal)
    step "seal"
    "$CLI" seal "$APP.draft.yaml"
    ;;
  join)
    FP="$("$CLI" inspect "$APP.chain" | sed -n 's/.*[Ff]ingerprint[: ]*\([0-9A-Za-z-]*\).*/\1/p' | head -1)"
    for op in $OPERATORS; do
      [ -d "$op" ] || continue
      step "join $op"
      "$CLI" join "$APP.chain" --node-dir "$op" --expect-fingerprint "$FP" --yes
    done
    ;;
  start)
    for op in $OPERATORS; do
      [ -d "$op" ] || continue
      step "start $op"; "$CLI" start --node-dir "$op" --timeout 2400
    done
    ;;
  t9-request)
    step "T9: a forced request minted after the node started, before the anchor bootstrap"
    : "${GW:?set GW to the GatewayDevnet launcher}"
    python3 - "$RUN" "$LEAD" <<'PY'
import json, pathlib, sys, yaml
run = pathlib.Path(sys.argv[1])
node = yaml.safe_load((run / sys.argv[2] / "config/node.yaml").read_text())
chain = node["yano"]["app-chain"]["chains"][0]
pins = chain["effects"]["executors"]["asset-settlement"]
def flat(prefix, value, out):
    if isinstance(value, dict):
        for k, v in value.items(): flat(f"{prefix}.{k}" if prefix else str(k), v, out)
    else: out[prefix] = str(value)
p = {}; flat("", pins, p)
props = {
    "chain-id": p["domain.chain-id"], "chain-genesis-id": p["domain.genesis-id"],
    "anchor.policy-id": p["anchor.thread-policy-id"], "anchor.asset-name": p.get("anchor.thread-asset-name", ""),
    "anchor.script-hash": p["anchor.script-hash"], "exit.policy-id": p["exit-mode.policy-id"],
    "exit.script-hash": p["exit-mode.script-hash"], "inbox.policy-id": p["forced-inbox.policy-id"],
    "genesis-time-ms": str(int(p["slot.zero-time-ms"]) - int(p["slot.zero-slot"]) * int(p["slot.length-ms"])),
    "slot-length-ms": p["slot.length-ms"],
    "timing.heartbeat-timeout-ms": p["heartbeat-timeout-ms"], "timing.forced-deadline-ms": p["forced-deadline-ms"],
    "timing.max-pause-ms": p["max-pause-ms"],
}
gw = run / "gw-t9"; gw.mkdir(exist_ok=True)
(gw / "deploy.properties").write_text("".join(f"{k}={v}\n" for k, v in sorted(props.items())))
print(json.dumps({"inbox.policy-id": props["inbox.policy-id"], "chain-id": props["chain-id"]}))
PY
    # The harness's third-party wallet, salted so it shares no key with any other deployment on the same DevKit.
    # The lead node's own L1 API (it reads a stable tip faster than a block lands); run once the node has synced.
    export GW_DIR="$RUN/gw-t9" GW_L1="${GW_L1:-http://127.0.0.1:$(port "$LEAD" 767)/api/v1/}" \
      GW_SEED_SALT="${GW_SEED_SALT:-7b}"
    REQUESTER="$("$GW" address thirdparty)"
    curl -sf -X POST -H 'Content-Type: application/json' \
      -d "{\"address\":\"$REQUESTER\",\"adaAmount\":20}" http://localhost:10000/local-cluster/api/addresses/topup >/dev/null
    sleep 10
    "$GW" forced-withdraw thirdparty 0 1000000 submit
    ;;
  anchor)
    step "3. anchor ($LEAD)"
    "$CLI" anchor "$APP" --chain pay --node-dir "$LEAD" --yes
    ;;
  deploy)
    step "gateway deploy ($LEAD)"
    "$CLI" gateway deploy "$APP" --chain pay --node-dir "$LEAD" --yes
    ;;
  verify)
    for op in $OPERATORS; do
      step "gateway verify ($op)"
      "$CLI" gateway verify "$APP.pay.gateway.json" --node-dir "$op" --timeout 2400
    done
    ;;
  role)
    step "gateway role owner (carol)"
    "$CLI" gateway role owner "$APP" --chain pay --node-dir carol
    step "gateway role relayer (bob)"
    "$CLI" gateway role relayer "$APP" --chain pay --node-dir bob
    ;;
  restart)
    for op in $OPERATORS; do
      step "restart $op"; "$CLI" stop --node-dir "$op"; "$CLI" start --node-dir "$op" --timeout 2400
    done
    ;;
  status)
    for op in $OPERATORS; do step "status $op"; "$CLI" status "$APP" --node-dir "$op" || true; done
    ;;
  manifest)
    for op in $OPERATORS; do
      step "gateway manifest ($op)"
      mkdir -p "manifest-$op"
      "$CLI" gateway manifest "$APP" --chain pay --node-dir "$op" --output "manifest-$op"
    done
    ;;
  stop)
    for op in $OPERATORS; do [ -d "$op" ] && "$CLI" stop --node-dir "$op" || true; done
    ;;
  *) echo "usage: $0 setup|prepare|seal|join|start|anchor|deploy|verify|role|restart|status|manifest|stop" \
       "| t9-request" >&2; exit 2;;
esac
