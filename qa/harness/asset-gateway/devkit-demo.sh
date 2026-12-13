#!/bin/bash
# The asset gateway on a running Yaci DevKit, set up with the standard commands only (ADR-072 D10): the launch
# ceremony from `yano-appchain new --network devkit --gateway` to `gateway role`, for the payments client with a browser
# wallet and for the user-side drills (QA and demos only; DevKit's keys are public devnet keys). Three operators on one
# machine: alice (the lead: prepares, anchors, deploys), bob (exit relayer) and carol (settlement owner); threshold 2.
# The ADA vault and the drill token's vault (GatewayDevnet token-asset) are deployed by `gateway deploy`.
#
#   DIST=<unpacked yano-x-jvm-<version>> RUN=<state dir> [GW=<GatewayDevnet launcher>] devkit-demo.sh <command>
#
# Commands:
#   start   the first start runs the ceremony (about 12 minutes on a long-running DevKit, most of it the nodes' first
#           sync of DevKit's history); later starts restart the three nodes on the same chain
#   stop    stops the three nodes (the chain and its state stay in RUN)
#   status  yano-appchain status on each member: height, root, anchoring, the gateway's readiness, manifests, roles
#   urls    the node URLs, the manifest digest and the client command
#   reset   stops the nodes and deletes RUN (DevKit is never reset; the vaults' devnet funds stay on DevKit)
#
# Environment (defaults in brackets): APP [paydemo], HTTP_A/B/C [7480/7481/7482], N2N_A/B/C [13750/13751/13752],
# DEVKIT_ADMIN [http://localhost:10000], TOKEN_TO [DevKit wallet accounts 0 and 1: who receives 100 test tokens],
# EXIT_DELAY_MS [21600000: the 6-hour minimum, so an unsettled claim can be exited the same day; the plan's default is
# 24 hours], ANCHOR_EVERY [1] and ANCHOR_MAX_MIN [2]: the demo anchors every app block, and an idle chain every
# 2 minutes plus the validity window, so withdrawals settle within minutes (a chain's defaults are 10 blocks, 60 min).
# GW defaults to RUN/tool/gw, built on first use; GW_DIR is RUN/gw (the chain as GatewayDevnet records it). Prints no
# key or seed.
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
DIST=$(cd "$DIST" && pwd)
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
APP=${APP:-paydemo}
CHAIN=pay
HTTP_A=${HTTP_A:-7480} HTTP_B=${HTTP_B:-7481} HTTP_C=${HTTP_C:-7482}
N2N_A=${N2N_A:-13750} N2N_B=${N2N_B:-13751} N2N_C=${N2N_C:-13752}
DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
export YANO_APPCHAIN_DEVKIT_URL=$DEVKIT_ADMIN # the CLI's DevKit (faucet, L1 view) is the one this script checks
EXIT_DELAY_MS=${EXIT_DELAY_MS:-21600000} ANCHOR_EVERY=${ANCHOR_EVERY:-1} ANCHOR_MAX_MIN=${ANCHOR_MAX_MIN:-2}
CLI="$DIST/tools/yano-appchain/bin/yano-appchain"
[ -x "$CLI" ] || CLI="$(ls "$DIST"/tools/*/bin/yano-appchain 2>/dev/null | head -1)"
[ -x "$CLI" ] || { echo "no yano-appchain in $DIST/tools" >&2; exit 2; }
export YANO_HOME=$DIST
GW=${GW:-$RUN/tool/gw}
export GW_DIR=$RUN/gw
OPERATORS="alice bob carol"
mkdir -p "$GW_DIR"

log() { echo "[$(date +%H:%M:%S)] $*"; }
http_port() { case "$1" in alice) echo "$HTTP_A";; bob) echo "$HTTP_B";; carol) echo "$HTTP_C";; esac; }
n2n_port() { case "$1" in alice) echo "$N2N_A";; bob) echo "$N2N_B";; carol) echo "$N2N_C";; esac; }
gw() { GW_L1="http://localhost:$HTTP_A/api/v1/" GW_APP="http://localhost:$HTTP_A/api/v1/app-chain/" "$GW" "$@"; }
yx() { (cd "$RUN" && "$CLI" "$@"); }

if [ "${1:-}" = reset ]; then
  for op in $OPERATORS; do [ -d "$RUN/$op" ] && yx stop --node-dir "$op" >/dev/null 2>&1; done
  rm -rf "$RUN"; echo "removed $RUN"; exit 0
fi

if [ ! -x "$GW" ]; then
  log "building the GatewayDevnet tool into $(dirname "$GW")"
  OUT=$(dirname "$GW") "$HERE/build-tool.sh" >/dev/null || exit 1
fi

busy() { lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1; }

digest() { curl -s "http://localhost:$HTTP_A/api/v1/plugins/org.yanoproject.x.asset-payments/chains/$CHAIN/payments/info" | jq -r '.gateway.manifest.digest // empty'; }

urls() {
  echo "alice (lead, anchors)     http://localhost:$HTTP_A/api/v1   console http://localhost:$HTTP_A/ui/app-chain/"
  echo "bob   (exit relayer)      http://localhost:$HTTP_B/api/v1"
  echo "carol (settlement owner)  http://localhost:$HTTP_C/api/v1"
  echo "chain $CHAIN of $APP; manifest digest $(digest); manifest file $RUN/manifest/$APP.$CHAIN.exit-manifest.json"
  echo "client: cd examples/payments-client && PAYMENTS_NODE_URL=http://localhost:$HTTP_A PAYMENTS_CLIENT_PORT=5185 \\"
  echo "          npm run dev -- --strictPort"
  echo "        then open http://localhost:5185/?devkit=$DEVKIT_ADMIN/wallet-sdk.js"
}

ceremony() {
  for op in $OPERATORS; do
    for p in "$(http_port $op)" "$(n2n_port $op)"; do busy "$p" && { echo "port $p IS BUSY" >&2; exit 2; }; done
  done
  curl -sf "$DEVKIT_ADMIN/local-cluster/api/admin/devnet" >/dev/null 2>&1 \
    || curl -sf "$DEVKIT_ADMIN/" >/dev/null 2>&1 || { echo "DevKit's admin API at $DEVKIT_ADMIN does not answer" >&2; exit 2; }
  local token; token=$(gw token-asset) || exit 1
  if [ ! -f "$RUN/$APP.chain" ]; then
    log "1. new ($APP, network devkit, gateway: ADA and the drill token $token); request x3"
    yx new "$APP" --network devkit --operators alice,bob,carol --chain "$CHAIN=custom-plugin" \
      --answer "$CHAIN.stateMachine=asset-payments" --gateway "$CHAIN.vaults=lovelace:ADA:6,$token:USDM:6" \
      --gateway "$CHAIN.exit-delay-ms=$EXIT_DELAY_MS" \
      --setting "$CHAIN.anchor.every-blocks=$ANCHOR_EVERY" --setting "$CHAIN.anchor.max-interval-minutes=$ANCHOR_MAX_MIN" \
      --threshold majority --yes || exit 1
    for op in $OPERATORS; do
      yx request "$APP.draft.yaml" --name "$op" --node-dir "$op" --host 127.0.0.1 --node-port "$(n2n_port $op)" \
        --http-port "$(http_port $op)" --no-wait --yes || exit 1
    done
    log "2. gateway prepare (alice); seal"
    yx gateway prepare "$APP.draft.yaml" --node-dir alice --yes || exit 1
    yx seal "$APP.draft.yaml" || exit 1
  fi
  local fp; fp=$(yx inspect "$APP.chain" | sed -n 's/.*[Ff]ingerprint[: ]*\([0-9A-Za-z-]*\).*/\1/p' | head -1)
  for op in $OPERATORS; do
    [ -f "$RUN/$op/apps/$APP.chain" ] && continue
    log "join $op (fingerprint $fp)"
    yx join "$APP.chain" --node-dir "$op" --expect-fingerprint "$fp" --yes || exit 1
  done
  for op in $OPERATORS; do log "start $op"; yx start --node-dir "$op" --timeout 3600 || exit 1; done
  log "3. anchor (alice); gateway deploy (alice); gateway verify x3"
  local tries=0
  until yx anchor "$APP" --chain "$CHAIN" --node-dir alice --yes; do
    tries=$((tries + 1)); [ $tries -ge 6 ] && exit 1
    log "anchor not done yet (the L1 view may still be catching up); again in 60 s"; sleep 60
  done
  yx gateway deploy "$APP" --chain "$CHAIN" --node-dir alice --yes || exit 1
  for op in $OPERATORS; do yx gateway verify "$APP.$CHAIN.gateway.json" --node-dir "$op" --timeout 3600 || exit 1; done
  log "gateway role owner (carol), gateway role relayer (bob)"
  yx gateway role owner "$APP" --chain "$CHAIN" --node-dir carol || exit 1
  yx gateway role relayer "$APP" --chain "$CHAIN" --node-dir bob || exit 1
  # verify and role tell the operator to restart: the settlement executor builds its services at startup.
  for op in $OPERATORS; do yx stop --node-dir "$op" && yx start --node-dir "$op" --timeout 3600 || exit 1; done
  yx status --node-dir alice --wait live --timeout 600 || exit 1
  log "gateway manifest (alice): the chain's yano-x-exit-manifest/v1, recorded for GatewayDevnet"
  mkdir -p "$RUN/manifest"
  yx gateway manifest "$APP" --chain "$CHAIN" --node-dir alice --output "$RUN/manifest" || exit 1
  gw import-manifest "$RUN/manifest/$APP.$CHAIN.exit-manifest.json" || exit 1
  log "the drill token: minted by the harness issuer and sent to DevKit's wallet accounts"
  curl -sf -X POST -H 'Content-Type: application/json' \
    -d "$(jq -nc --arg a "$(gw address issuer)" '{address: $a, adaAmount: 200}')" \
    "$DEVKIT_ADMIN/local-cluster/api/addresses/topup" >/dev/null || exit 1
  sleep 5
  gw mint-token 1000000000000 || exit 1
  local to=${TOKEN_TO:-$(curl -s "$DEVKIT_ADMIN/api/v1/wallet/accounts" | jq -r '[.accounts[]? | select(.id == "0" or .id == "1") | .address] | join(" ")')}
  # shellcheck disable=SC2086
  [ -n "$to" ] && { gw send-token 100000000 $to || exit 1; }
  touch "$RUN/deployed"
  log "ready"
}

case "${1:-}" in
  start)
    if [ -f "$RUN/deployed" ]; then
      for op in $OPERATORS; do yx start --node-dir "$op" --timeout 3600 || exit 1; done
      yx status --node-dir alice --wait live --timeout 600 || exit 1
    else
      ceremony || exit 1
    fi
    urls
    ;;
  stop) for op in $OPERATORS; do [ -d "$RUN/$op" ] && yx stop --node-dir "$op"; done ;;
  status) for op in $OPERATORS; do echo "== $op"; yx status "$APP" --node-dir "$op" || true; done ;;
  urls) urls ;;
  *) sed -n '2,24p' "$0"; exit 2 ;;
esac
