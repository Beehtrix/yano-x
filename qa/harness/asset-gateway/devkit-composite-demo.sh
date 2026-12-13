#!/bin/bash
# ADR-066 M3 on a running Yaci DevKit (QA and demos only; every key is a fixed public devnet key): asset-payments as
# the payments component of a declarative composite. An independent chain beside the other demos: its own chain id,
# genesis, member and anchor keys, salted wallets (GW_SEED_SALT), scripts, ports and RUN directory.
#
# Genesis: a composite compiled from YAML by the distribution's `yano.sh appchain bindings compile`
# (GatewayDevnet composite-doc writes the document): the payments component `payments` (GW_COMPOSITE) with the
# dedicated ADA and USDM vaults and the escape hatch (forced inbox, exit-mode observer) as its committed configuration,
# owning its observer, governance, issuer and KYC topics, with the KYC-tier admission rule over a kv-registry test
# registry; an ordered-log of deposit marks; a source binding (transfer.accepted -> registry put) and an after-commit
# binding (deposit.recorded -> marks append). Every vault, inbox and exit-mode script takes the component's key layout
# (ProofKeyLayout), and the settlement executor names the component. Three members A, B, C (threshold 2): A proposes
# and anchors, B relays proof Exits, C owns settlement.
#
#   DIST=<unpacked yano-x-jvm-<version>> RUN=<state dir> [GW=<GatewayDevnet launcher>] devkit-composite-demo.sh <cmd>
#
# Commands: start | stop | status | urls | reset | gw <args>, as in devkit-controls-demo.sh; the drill is in
# DEVKIT_COMPOSITE_DEMO.md.
#
# Environment (defaults in brackets): HTTP_A/B/C [7503/7504/7505], N2N_A/B/C [13803/13804/13805],
# CHAIN [cmp-devkit-composite-1], GW_COMPOSITE [payments], GW_KEYSET [0], GW_SEED_SALT [5a], DEVKIT_CONTAINER
# [node1-yaci-cli-1], DEVKIT_HOST [localhost], DEVKIT_PORT [3001], DEVKIT_ADMIN [http://localhost:10000],
# DEVKIT_STORE [http://localhost:8080/api/v1], JAVA [java].
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd "$HERE/../../.." && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar JAVA=${JAVA:-java}
export HTTP_A=${HTTP_A:-7503} HTTP_B=${HTTP_B:-7504} HTTP_C=${HTTP_C:-7505}
export N2N_A=${N2N_A:-13803} N2N_B=${N2N_B:-13804} N2N_C=${N2N_C:-13805}
CHAIN=${CHAIN:-cmp-devkit-composite-1}
export GW_KEYSET=${GW_KEYSET:-0} GW_SEED_SALT=${GW_SEED_SALT:-5a} GW_COMPOSITE=${GW_COMPOSITE:-payments}
DEVKIT_CONTAINER=${DEVKIT_CONTAINER:-node1-yaci-cli-1}
DEVKIT_HOST=${DEVKIT_HOST:-localhost}
DEVKIT_PORT=${DEVKIT_PORT:-3001}
DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
DEVKIT_STORE=${DEVKIT_STORE:-http://localhost:8080/api/v1}
GW=${GW:-$RUN/tool/gw}
CHAIN_GENESIS=${CHAIN_GENESIS:-0a04d7419f326ef4da40938bfe817404f4525fbbdd2611c01f78e99b5e4182a8}
export SLOT_MS=1000 ANCHOR_VALIDITY_SLOTS=120 ANCHOR_EVERY=${ANCHOR_EVERY:-1} ANCHOR_MAX_MIN=${ANCHOR_MAX_MIN:-2}
BUNDLE=org.yanoproject.x.asset-payments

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

# This deployment's own member and anchor keys (salted), so it shares no key or wallet with the other demos.
SEED_A=$(gw seed memberA); SEED_B=$(gw seed memberB); SEED_C=$(gw seed memberC); SEED_ANCHOR=$(gw seed anchor)
PUB_A=$(gw pub memberA); PUB_B=$(gw pub memberB); PUB_C=$(gw pub memberC)

l1_args() { # <node a|b|c>: DevKit is L1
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
  echo "chain $CHAIN; payments component $GW_COMPOSITE, ingress topic $GW_COMPOSITE.command.v1"
  echo "payments API http://localhost:$HTTP_A/api/v1/plugins/$BUNDLE/chains/$CHAIN/payments/info"
  echo "payments client: cd examples/payments-client && PAYMENTS_NODE_URL=http://localhost:$HTTP_A PAYMENTS_CLIENT_PORT=5197 \\"
  echo "                   npm run dev -- --strictPort"
}

compile_composite() { # the composite document, compiled by the distribution's CLI against its own plugin bundles
  gw composite-doc "$RUN/composite.yaml" "$RUN/composite-context.json" || return 1
  (cd "$DIST" && ./yano.sh appchain bindings compile "$RUN/composite.yaml" --plugins-directory "$DIST/plugins" \
    --context "$RUN/composite-context.json") > "$GW_DIR/composite.ir.tmp" 2> "$RUN/composite-compile.log" \
    || { cat "$RUN/composite-compile.log" >&2; return 1; }
  grep -Eo '^[0-9a-f]{64,}$' "$GW_DIR/composite.ir.tmp" | tail -1 > "$GW_DIR/composite.ir"
  rm -f "$GW_DIR/composite.ir.tmp"
  [ -s "$GW_DIR/composite.ir" ] || { echo "the compiler printed no IR (see $RUN/composite-compile.log)" >&2; return 1; }
  log "compiled the composite: $(wc -c < "$GW_DIR/composite.ir") hex characters of binding IR"
}

phase0() {
  assert_ports_free $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  curl -sf "$DEVKIT_STORE/blocks/latest" >/dev/null || { echo "DevKit's indexer at $DEVKIT_STORE does not answer" >&2; exit 2; }
  log "deploy on DevKit: chain $CHAIN, slot zero at $(cat "$RUN/genesis-time-ms") ms"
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
  # Each step is skipped when the deployment record shows it done, so a failed phase 0 resumes. The distribution is
  # done only once its seed outpoints are recorded: a recorded transaction without them is reconciled by distribute.
  grep -q '^seed.anchor=' "$GW_DIR/deploy.properties" 2>/dev/null || { gw distribute "$O" || exit 1; }
  grep -q '^component-id=' "$GW_DIR/deploy.properties" 2>/dev/null || {
    GW_CHAIN_GENESIS=$CHAIN_GENESIS GW_SLOT_MS=$SLOT_MS GW_VALIDITY_SLOTS=120 \
      gw derive "$CHAIN" "$(cat "$RUN/genesis-time-ms")" julc || exit 1; }
  grep -q '^ref.shard.1=' "$GW_DIR/deploy.properties" || { gw publish-refs || exit 1; }
  # A brand-new deployment has submitted nothing: a TTL file of 0 ends the builders' startup grace at once.
  for w in c:ownerfee b:relayfee; do
    kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
    echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
  done
  grep -q '^tx.mint-token=' "$GW_DIR/deploy.properties" || { gw mint-token 1000000000000 || exit 1; }
  grep -q '^tx.send-token-user1=' "$GW_DIR/deploy.properties" || { gw send-token 1000000000 user1 user2 user3 user4 || exit 1; }
  compile_composite || exit 1
  for n in a b c; do stop_node $n; done
  touch "$RUN/phase0-done"
}

step() { # <tx key regex> <gw command>: confirm a recorded transaction, or run the command once
  local tx
  tx=$(grep -E "^tx\.$1=" "$GW_DIR/deploy.properties" 2>/dev/null | tail -1 | cut -d= -f2)
  if [ -n "$tx" ]; then
    if [ "$(gw wait-tx "$tx" 120)" = true ]; then log "$2: already done ($tx)"; return 0; fi
    echo "$2: the recorded transaction $tx is not on L1 yet; it may still be in a mempool. Rerun start later;" \
      "do not resubmit it (its one-shot inputs may be spent), or reset" >&2
    exit 1
  fi
  # shellcheck disable=SC2086
  gw $2 || exit 1
}

phase1() {
  log "phase 1: the payments chain on A, B and C"
  start_node a app; wait_ready $HTTP_A 180 || exit 1
  sleep 2; start_node b app; start_node c app
  wait_ready $HTTP_B 180 || exit 1; wait_ready $HTTP_C 180 || exit 1
  for n in a b c; do wait_synced $n 300 || exit 1; done
  GEN=$(curl -s "$A/app-chain/state/identity" | jq -r .genesisId)
  if [ "$GEN" != "$CHAIN_GENESIS" ]; then
    echo "the effective state genesis id is $GEN, not the pinned $CHAIN_GENESIS: reset and rerun with CHAIN_GENESIS=$GEN" >&2
    exit 1
  fi
  # Each step resumes from its confirmed state, so a failed phase 1 can be rerun: a step whose transaction is recorded
  # is only confirmed (never resubmitted: its one-shot inputs may be spent), and a done step is skipped.
  if [ ! -f "$RUN/anchor-bootstrap-tx" ]; then
    BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
    if echo "$BS" | jq -e '.alreadyBootstrapped == true' >/dev/null; then
      log "the anchor is already bootstrapped"
      echo "${BS}" | jq -r '.txHash // "already-bootstrapped"' > "$RUN/anchor-bootstrap-tx"
    else
      echo "$BS" | jq -e '.txHash' >/dev/null || { echo "the anchor bootstrap submitted no transaction" >&2; exit 1; }
      for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
      grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
      echo "$BS" | jq -r .txHash > "$RUN/anchor-bootstrap-tx"
    fi
  fi
  step "boot-shards-0" "boot-shards 0"
  step "boot-shards-1" "boot-shards 1"
  step "boot-exit" "boot-exit"
  step "floor-0-[0-9]+" "floor-topup 0 2000000"
  step "floor-1-[0-9]+" "floor-topup 1 2000000"
  for u in user1 user2 user3 user4; do
    [ -f "$RUN/registered.$u" ] && continue
    gw register $u >> "$RUN/intents.jsonl" || exit 1
    touch "$RUN/registered.$u"
  done
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

case "${1:-}" in
  start)
    if [ -f "$RUN/deployed" ]; then
      for n in a b c; do running $n && { echo "node $n is already running"; continue; }; start_node $n app; done
      for n in a b c; do wait_ready "$(http_port $n)" 180 || exit 1; done
      for n in a b c; do wait_synced $n 600 || exit 1; done
    else
      for n in a b c; do running $n && { echo "node $n is running from an unfinished deploy; run stop or reset" >&2; exit 2; }; done
      [ -f "$RUN/phase0-done" ] || phase0
      phase1
    fi
    urls
    ;;
  stop) for n in a b c; do stop_node $n; done ;;
  status)
    echo "DevKit slot $(devkit_slot)"
    for n in a b c; do
      p=$(http_port $n)
      if ! running $n; then echo "node $n: stopped"; continue; fi
      app=$(curl -s "http://localhost:$p/api/v1/app-chain/status" \
        | jq -c '{height: .tipHeight, root: .stateRoot, anchor: (.anchor // {} | {lastAnchoredHeight, lastError})}')
      echo "node $n: L1 $(l1tip $n) app $app"
    done
    ;;
  urls) urls ;;
  gw) shift; gw "$@" ;;
  compile) compile_composite ;;
  *) sed -n '2,24p' "$0"; exit 2 ;;
esac
