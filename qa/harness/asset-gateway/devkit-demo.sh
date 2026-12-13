#!/bin/bash
# The full ADR-059 asset gateway on a running Yaci DevKit devnet, for the payments reference client with a browser
# wallet (QA and demos only; every key is a fixed public devnet key). The M4 drill topology with DevKit as L1:
# three members A, B, C (threshold 2) are L1 clients of DevKit's cardano-node. A proposes and anchors (script
# anchoring v2, slot zero pinned to DevKit's systemStart), C owns settlement (co-signed Settle, Accept), B relays
# proof Exits. The ADA vault and a token vault are deployed and bootstrapped on DevKit (julc shard backend, reference
# scripts, 2 x 16 shard threads, the exit-mode thread, floor top-ups); no account is registered.
#
#   DIST=<unpacked yano-x-jvm-<version>> RUN=<state dir> [GW=<GatewayDevnet launcher>] devkit-demo.sh <command>
#
# Commands:
#   start   the first start deploys the gateway (about 10 minutes, most of it the nodes' first L1 sync); later starts
#           restart the three nodes on the same deployment
#   stop    stops the three nodes (the deployment and its state stay in RUN)
#   status  L1 sync, anchor and payments summary of every node, and the withdrawal claims
#   urls    the node URLs and the client command
#   reset   stops the nodes and deletes RUN (the vaults' devnet funds stay locked on DevKit)
#
# Environment (defaults in brackets): HTTP_A/B/C [7480/7481/7482], N2N_A/B/C [13750/13751/13752],
# CHAIN [payments-gateway-devkit-1], DEVKIT_CONTAINER [node1-yaci-cli-1], DEVKIT_HOST [localhost], DEVKIT_PORT [3001],
# DEVKIT_ADMIN [http://localhost:10000], DEVKIT_STORE [http://localhost:8080/api/v1], TOKEN_TO [DevKit wallet
# accounts 0 and 1: who receives 100 test tokens], JAVA [java]. GW defaults to RUN/tool/gw, built on first use.
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar
export HTTP_A=${HTTP_A:-7480} HTTP_B=${HTTP_B:-7481} HTTP_C=${HTTP_C:-7482}
export N2N_A=${N2N_A:-13750} N2N_B=${N2N_B:-13751} N2N_C=${N2N_C:-13752}
CHAIN=${CHAIN:-payments-gateway-devkit-1}
DEVKIT_CONTAINER=${DEVKIT_CONTAINER:-node1-yaci-cli-1}
DEVKIT_HOST=${DEVKIT_HOST:-localhost}
DEVKIT_PORT=${DEVKIT_PORT:-3001}
DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
DEVKIT_STORE=${DEVKIT_STORE:-http://localhost:8080/api/v1}
GW=${GW:-$RUN/tool/gw}
# The effective state genesis id the anchor datum carries and the gateway scripts pin (m4-setup.sh); checked below.
CHAIN_GENESIS=${CHAIN_GENESIS:-0a04d7419f326ef4da40938bfe817404f4525fbbdd2611c01f78e99b5e4182a8}
# DevKit: 1 s slots, so the anchor's and the payouts' validity windows are 2 minutes (well inside the L1's time
# horizon of about 3k/f = 300 slots). Deposits are accepted and withdrawals settled only at an anchored height, so the
# demo anchors every app block (an idle chain still anchors every ANCHOR_MAX_MIN plus the validity window).
export SLOT_MS=1000 ANCHOR_VALIDITY_SLOTS=120 ANCHOR_EVERY=${ANCHOR_EVERY:-1} ANCHOR_MAX_MIN=${ANCHOR_MAX_MIN:-2}

if [ "${1:-}" = reset ]; then
  for n in a b c; do
    pid=$(cat "$RUN/node-$n.pid" 2>/dev/null) && kill "$pid" 2>/dev/null
  done
  sleep 5; rm -rf "$RUN"; echo "removed $RUN"; exit 0
fi

genesis() { # DevKit's genesis files, the slot-zero time and the L1 network genesis id
  if [ ! -f "$RUN/genesis/shelley-genesis.json" ]; then
    mkdir -p "$RUN/genesis"
    for file in shelley byron alonzo conway; do
      docker cp "$DEVKIT_CONTAINER:/clusters/nodes/default/node/genesis/$file-genesis.json" "$RUN/genesis/" >/dev/null \
        || { echo "cannot copy DevKit's $file genesis from container $DEVKIT_CONTAINER" >&2; exit 2; }
    done
  fi
  python3 - "$RUN/genesis/shelley-genesis.json" > "$RUN/genesis-time-ms" <<'PY'
import datetime, json, sys
start = json.load(open(sys.argv[1]))["systemStart"]
print(int(datetime.datetime.fromisoformat(start.replace("Z", "+00:00")).timestamp() * 1000))
PY
  python3 -c "import hashlib,sys; print(hashlib.blake2b(open(sys.argv[1],'rb').read(), digest_size=32).hexdigest())" \
    "$RUN/genesis/shelley-genesis.json" > "$RUN/l1-genesis-id"
}
genesis
export L1_GENESIS_ID; L1_GENESIS_ID=$(cat "$RUN/l1-genesis-id")

if [ ! -x "$GW" ]; then
  echo "building the GatewayDevnet tool into $(dirname "$GW")"
  OUT=$(dirname "$GW") "$HERE/build-tool.sh" >/dev/null || exit 1
fi

source "$HERE/m4-lib.sh"

# DevKit is L1: every member follows DevKit's cardano-node with DevKit's own genesis files (m4-lib's l1_args runs a
# Yano devnet with A as the block producer).
l1_args() { # <node a|b|c>
  echo "-Dquarkus.profile=devnet -Dyano.history.projection.enabled=false"
  for file in shelley byron alonzo conway; do echo "-Dyano.genesis.$file-genesis-file=$RUN/genesis/$file-genesis.json"; done
  echo '-Dquarkus.log.category."org.yanoproject.x.assets".level=DEBUG'
  echo "-Dyano.block-producer.enabled=false -Dyano.dev-mode=false -Dyano.client.enabled=true"
  echo "-Dyano.remote.host=$DEVKIT_HOST -Dyano.remote.port=$DEVKIT_PORT"
}

devkit_slot() { curl -s "$DEVKIT_STORE/blocks/latest" | jq -r '.slot // 0'; }

wait_synced() { # <node> [timeout_s]: until the node's L1 tip is within 10 slots of DevKit's
  local p s d i; p=$(http_port "$1")
  for i in $(seq 1 $(( ${2:-1200} / 5 ))); do
    s=$(yano_tip "$p" | jq -r '.slot // 0' 2>/dev/null); d=$(devkit_slot)
    if [ "${s:-0}" -gt 0 ] && [ $(( d - s )) -le 10 ]; then log "node $1 synced with DevKit (slot $s)"; return 0; fi
    [ $(( i % 12 )) = 0 ] && log "node $1 syncing: slot ${s:-0} of $d"
    sleep 5
  done
  log "node $1 NOT synced"; return 1
}

running() { local pid; pid=$(cat "$RUN/node-$1.pid" 2>/dev/null) && kill -0 "$pid" 2>/dev/null; }

lovelace_at() { # <address>: the largest pure-ADA UTxO at an address, as txhash#index lovelace (DevKit's indexer)
  curl -s "$DEVKIT_STORE/addresses/$1/utxos?count=100" \
    | jq -r '[.[]? | select((.amount | length) == 1)] | sort_by(.amount[0].quantity | tonumber) | last
             | select(. != null) | "\(.tx_hash)#\(.output_index) \(.amount[0].quantity)"'
}

urls() {
  echo "node A (proposer, anchors)   http://localhost:$HTTP_A/api/v1   app-chain console http://localhost:$HTTP_A/ui/app-chain/"
  echo "node B (exit relayer)        http://localhost:$HTTP_B/api/v1"
  echo "node C (settlement owner)    http://localhost:$HTTP_C/api/v1"
  echo "chain $(grep '^chain-id=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "vaults: ADA $(grep '^vault.0.address=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "        token $(grep '^vault.1.address=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "client: cd examples/payments-client && PAYMENTS_NODE_URL=http://localhost:$HTTP_A PAYMENTS_CLIENT_PORT=5185 \\"
  echo "          npm run dev -- --strictPort"
  echo "        then open http://localhost:5185/?devkit=$DEVKIT_ADMIN/wallet-sdk.js"
}

deploy() {
  assert_ports_free $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  curl -sf "$DEVKIT_STORE/blocks/latest" >/dev/null || { echo "DevKit's indexer at $DEVKIT_STORE does not answer" >&2; exit 2; }
  log "deploy on DevKit: chain $CHAIN, slot zero at $(cat "$RUN/genesis-time-ms") ms, L1 genesis id $L1_GENESIS_ID"
  log "phase 0: the three nodes follow DevKit as L1 only (first sync)"
  for n in a b c; do start_node $n l1only; done
  for n in a b c; do wait_ready "$(http_port $n)" 120 || exit 1; done
  for n in a b c; do wait_synced $n || exit 1; done
  HUB=$(gw address hub)
  read -r O L <<< "$(lovelace_at "$HUB")"
  if [ -z "${O:-}" ] || [ "${L:-0}" -lt 10000000000 ]; then
    log "funding the hub $HUB from DevKit's faucet"
    curl -sf -X POST "$DEVKIT_ADMIN/local-cluster/api/addresses/topup" -H 'Content-Type: application/json' \
      -d "$(jq -nc --arg a "$HUB" '{address: $a, adaAmount: 20000}')" | jq -c . || exit 1
    for i in $(seq 1 30); do read -r O L <<< "$(lovelace_at "$HUB")"; [ "${L:-0}" -ge 10000000000 ] && break; sleep 2; done
  fi
  log "hub UTxO $O ($L lovelace)"
  for i in $(seq 1 30); do curl -sf "$A/utxos/${O%#*}/${O#*#}" >/dev/null && break; sleep 2; done
  # The anchor's seed must be the anchor wallet's largest pure-ADA UTxO (an earlier deployment may have left change).
  local prior; read -r _ prior <<< "$(lovelace_at "$(gw address anchor)")"
  GW_ANCHOR_ADA=$(( ${prior:-0} / 1000000 + 100 > 500 ? ${prior:-0} / 1000000 + 100 : 500 )) gw distribute "$O" || exit 1
  GW_CHAIN_GENESIS=$CHAIN_GENESIS GW_SLOT_MS=$SLOT_MS GW_VALIDITY_SLOTS=120 \
    gw derive "$CHAIN" "$(cat "$RUN/genesis-time-ms")" julc || exit 1
  gw publish-refs || exit 1
  # A brand-new deployment has submitted nothing: a TTL file of 0 ends the builders' startup grace at once.
  for w in c:ownerfee b:relayfee; do
    kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
    echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
  done
  gw mint-token 1000000000000 || exit 1
  local to=${TOKEN_TO:-$(curl -s "$DEVKIT_ADMIN/api/v1/wallet/accounts" | jq -r '[.accounts[] | select(.id == "0" or .id == "1") | .address] | join(" ")')}
  # shellcheck disable=SC2086
  [ -n "$to" ] && { gw send-token 100000000 $to || exit 1; }
  for n in a b c; do stop_node $n; done

  log "phase 1: the payments chain on A, B and C"
  start_node a app; wait_ready $HTTP_A 120 || exit 1
  sleep 2; start_node b app; start_node c app
  wait_ready $HTTP_B 120 || exit 1; wait_ready $HTTP_C 120 || exit 1
  for n in a b c; do wait_synced $n 300 || exit 1; done
  GEN=$(curl -s "$A/app-chain/state/identity" | jq -r .genesisId)
  if [ "$GEN" != "$CHAIN_GENESIS" ]; then
    echo "the effective state genesis id is $GEN, not the pinned $CHAIN_GENESIS: reset and rerun with CHAIN_GENESIS=$GEN" >&2
    exit 1
  fi
  BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
  for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
  grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
  POL=$(echo "$BS" | jq -r .threadPolicyId)
  grep -q "^anchor.policy-id=$POL" "$GW_DIR/deploy.properties" \
    || { echo "the anchor thread policy $POL is not the derived one" >&2; exit 1; }
  for c in "boot-shards 0" "boot-shards 1" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000"; do
    # shellcheck disable=SC2086
    gw $c || exit 1
  done
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

case "${1:-}" in
  start)
    if [ -f "$RUN/deployed" ]; then
      for n in a b c; do running $n && { echo "node $n is already running"; continue; }; start_node $n app; done
      for n in a b c; do wait_ready "$(http_port $n)" 120 || exit 1; done
      for n in a b c; do wait_synced $n 600 || exit 1; done
    else
      for n in a b c; do running $n && { echo "node $n is running from an unfinished deploy; run stop or reset" >&2; exit 2; }; done
      deploy || exit 1
    fi
    urls
    ;;
  stop) for n in a b c; do stop_node $n; done ;;
  status)
    echo "DevKit slot $(devkit_slot)"
    for n in a b c; do
      p=$(http_port $n)
      if ! running $n; then echo "node $n: stopped"; continue; fi
      echo "node $n: L1 $(l1tip $n) app $(curl -s "http://localhost:$p/api/v1/app-chain/status" \
        | jq -c "{height: .tipHeight, anchor: (.anchor // {} | {lastAnchoredHeight, lastError})}")"
    done
    running a && { gw claims | jq -c '.[] | {sequence, vault, value, status, resolvedTx}'; } 2>/dev/null
    ;;
  urls) urls ;;
  *) sed -n '2,25p' "$0"; exit 2 ;;
esac
