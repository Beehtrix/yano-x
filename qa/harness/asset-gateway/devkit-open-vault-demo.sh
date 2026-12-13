#!/bin/bash
# ADR-065 OV5 on a running Yaci DevKit (QA and demos only; every key is a fixed public devnet key). A second,
# independent payments chain beside devkit-demo.sh's: its own chain id, genesis, wallets (GatewayDevnet GW_KEYSET),
# member and anchor keys, vault scripts and seeds, ports and RUN directory, on the same DevKit L1.
#
# The genesis has the ADA and USDM dedicated vaults of devkit-demo.sh plus the ADR-065 open vault (Aiken backend by
# default): its reference scripts (vault, shard, exit delegate e), its exit delegate's registered reward credential,
# its 16 shards, the anchor bootstrap, and the observers the credit gate and the freeze read (deposits, payouts,
# shardboot, anchor, exitmode) with the chain's pinned anchor identity. Three members A, B, C (threshold 2): A proposes
# and anchors, C owns settlement, B relays proof Exits.
#
#   DIST=<unpacked yano-x-jvm-<version>> RUN=<state dir> [GW=<GatewayDevnet launcher>] devkit-open-vault-demo.sh <cmd>
#
# Commands:
#   start   the first start deploys (phase 0: L1 only, funding, derivation, reference scripts, delegate registration;
#           phase 1: the payments chain, anchor and shard bootstraps); later starts restart the same deployment
#   drill   the OV5 lifecycle on the running chain (new token, held deposit, governed listing, lane top-up, claim,
#           transfer, withdrawal to PAID, release and RefundReleased, restart parity); evidence in RUN/drill.log
#   forced  the ADR-059 M4a forced-request drill, after drill (the OVNEW lane listed and funded): a forced withdrawal
#           RESERVED then PAID, a REJECTED(NOT_OWNER) request, an ADR-065 D18 forced release then RefundReleased on L1,
#           and each request's burn pruning its record; evidence in RUN/forced.log
#   stop | status | urls | reset    as in devkit-demo.sh
#
# Environment (defaults in brackets): HTTP_A/B/C [7490/7491/7492], N2N_A/B/C [13760/13761/13762],
# CHAIN [ov-devkit-open-vault-1], GW_KEYSET [0x80], GW_OPEN_BACKEND [aiken], GW_OPEN_FLOOR [2500000],
# DEVKIT_CONTAINER [node1-yaci-cli-1], DEVKIT_HOST [localhost], DEVKIT_PORT [3001], DEVKIT_ADMIN
# [http://localhost:10000], DEVKIT_STORE [http://localhost:8080/api/v1], JAVA [java].
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar
export HTTP_A=${HTTP_A:-7490} HTTP_B=${HTTP_B:-7491} HTTP_C=${HTTP_C:-7492}
export N2N_A=${N2N_A:-13760} N2N_B=${N2N_B:-13761} N2N_C=${N2N_C:-13762}
CHAIN=${CHAIN:-ov-devkit-open-vault-1}
export GW_KEYSET=${GW_KEYSET:-0x80} GW_OPEN_VAULT=1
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

# This deployment's own member and anchor keys (GW_KEYSET), so it shares no key or wallet with devkit-demo.sh.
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

api() { # <node> <payments route>: the payments domain API of node n
  curl -s "http://localhost:$(http_port "$1")/api/v1/plugins/$BUNDLE/chains/$CHAIN/payments/$2"
}

urls() {
  echo "node A (proposer, anchors)   http://localhost:$HTTP_A/api/v1   app-chain console http://localhost:$HTTP_A/ui/app-chain/"
  echo "node B (exit relayer)        http://localhost:$HTTP_B/api/v1"
  echo "node C (settlement owner)    http://localhost:$HTTP_C/api/v1"
  echo "chain $CHAIN; payments API http://localhost:$HTTP_A/api/v1/plugins/$BUNDLE/chains/$CHAIN/payments/info"
  echo "vaults: ADA   $(grep '^vault.0.address=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "        USDM  $(grep '^vault.1.address=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "        open  $(grep '^open.address=' "$GW_DIR/deploy.properties" 2>/dev/null | cut -d= -f2)"
  echo "client: cd examples/payments-client && PAYMENTS_NODE_URL=http://localhost:$HTTP_A PAYMENTS_CLIENT_PORT=5186 \\"
  echo "          npm run dev -- --strictPort"
}

deploy() {
  assert_ports_free $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  [ -f "$RUN/phase0-done" ] && { log "phase 0 already done; resuming phase 1"; phase1; return; }
  curl -sf "$DEVKIT_STORE/blocks/latest" >/dev/null || { echo "DevKit's indexer at $DEVKIT_STORE does not answer" >&2; exit 2; }
  log "deploy on DevKit: chain $CHAIN, keyset $GW_KEYSET, slot zero at $(cat "$RUN/genesis-time-ms") ms"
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
  local prior; read -r _ prior <<< "$(lovelace_at "$(gw address anchor)")"
  GW_ANCHOR_ADA=$(( ${prior:-0} / 1000000 + 100 > 500 ? ${prior:-0} / 1000000 + 100 : 500 )) gw distribute "$O" || exit 1
  GW_CHAIN_GENESIS=$CHAIN_GENESIS GW_SLOT_MS=$SLOT_MS GW_VALIDITY_SLOTS=120 \
    gw derive "$CHAIN" "$(cat "$RUN/genesis-time-ms")" julc || exit 1
  gw publish-refs || exit 1
  gw publish-open-refs || exit 1
  gw register-delegate || exit 1
  for w in c:ownerfee b:relayfee; do
    kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
    echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
  done
  gw mint-token 1000000000000 || exit 1
  gw send-token 100000000 user1 user2 || exit 1
  for n in a b c; do stop_node $n; done
  touch "$RUN/phase0-done"
  phase1
}

phase1() {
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
  # The anchor and the open shards are bootstrapped after the chain started following L1, so their observations
  # (the open vault's credit gate, ADR-065 D6) lie after the observers' start point.
  BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
  echo "$BS" | jq -e '.txHash' >/dev/null || { echo "the anchor bootstrap submitted no transaction" >&2; exit 1; }
  for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
  grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
  POL=$(echo "$BS" | jq -r .threadPolicyId)
  echo "$BS" | jq -r .txHash > "$RUN/anchor-bootstrap-tx"
  grep -q "^anchor.policy-id=$POL" "$GW_DIR/deploy.properties" \
    || { echo "the anchor thread policy $POL is not the derived one" >&2; exit 1; }
  for c in "boot-shards 0" "boot-shards 1" "boot-open-shards" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000"; do
    # shellcheck disable=SC2086
    gw $c || exit 1
  done
  for u in user1 user2 user3 user4; do gw register $u >> "$RUN/intents.jsonl" || exit 1; done
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

# ------------------------------------------------------------------ the OV5 drill

EVIDENCE=$RUN/drill.log
note() { echo "$*" | tee -a "$EVIDENCE"; }
pass() { note "  PASS  $*"; }
fail() { note "  FAIL  $*"; FAILS+=("$*"); }

until_true() { # <timeout_s> <command...>: polls every 3 s until the command succeeds
  local t=$1 i; shift
  for i in $(seq 1 $(( t / 3 ))); do "$@" && return 0; sleep 3; done
  return 1
}

record_on() { # <node> <depositId> <jq predicate>
  gwn "$1" open-deposit "$2" 2>/dev/null | jq -e "$3" >/dev/null
}

record_on_all() { # <depositId> <jq predicate>
  record_on a "$1" "$2" && record_on b "$1" "$2" && record_on c "$1" "$2"
}

# The intent applied: its receipt's proof is valid under the root the node names. A fresh receipt is newer than the
# latest anchor, so it is not L1-matched yet (.verified); anchoring is checked separately.
receipt_applied() { gwn a receipt "$1" 2>/dev/null | jq -e '.proofValid == true and .outcome == "ACCEPTED"' >/dev/null; }

lane_listed() { api a info | jq -e --arg l "$1" '[.. | objects | select(.laneId? == $l or .vaultId? == $l)] | length > 0' >/dev/null; }

lane_funded() { api a info | jq -e --arg l "$1" '[.. | objects | select((.laneId? == $l or .vaultId? == $l) and .funded? == true)] | length > 0' >/dev/null; }

claim_of() { # <laneId>: the newest committed claim of the lane, as JSON
  gw claims 2>/dev/null | jq -c --arg l "$1" '[.[] | select(.vaultId == $l)] | last'
}

claim_status() { claim_of "$1" | jq -e --arg s "$2" '.status == $s' >/dev/null; }

anchored_at_least() { # <height>
  curl -s "$A/app-chain/status" | jq -e --argjson h "$1" '(.anchor.lastAnchoredHeight // 0) >= $h' >/dev/null
}

spent_on_l1() { [ "$(curl -s -o /dev/null -w '%{http_code}' "$A/utxos/${1%#*}/${1#*#}")" != 200 ]; }

parity() { # identical block root at one height, genesis id and capability-manifest digest on all three nodes
  local h ref cur n
  h=$(for n in a b c; do st $n | jq -r .tipHeight; done | sort -n | head -1)
  ref=""
  for n in a b c; do
    cur="$(curl -s "http://localhost:$(http_port $n)/api/v1/app-chain/blocks/$h" | jq -r .stateRoot) \
$(st $n | jq -r '[.stateCommitment.genesisId, .capabilityManifest.manifestDigest] | @tsv')"
    note "    node $n at height $h: $cur"
    [ -n "$ref" ] || ref=$cur
    [ "$ref" = "$cur" ] || return 1
  done
}

drill() {
  FAILS=()
  : > "$EVIDENCE"
  note "OV5 drill on chain $CHAIN ($(date -u +%FT%TZ))"
  note "open vault $(grep '^open.address=' "$GW_DIR/deploy.properties" | cut -d= -f2) id $(grep '^open.vault-id=' "$GW_DIR/deploy.properties" | cut -d= -f2)"

  note "step 2: mint a new native token after genesis"
  gw mint-new OVNEW 1000000000 | tee -a "$EVIDENCE" || { fail "mint"; return 1; }
  gw send-new OVNEW 100000000 user1 user2 user3 | tee -a "$EVIDENCE" || { fail "send"; return 1; }
  gw mint-new OVHOLD 1000000000 | tee -a "$EVIDENCE" || { fail "mint 2"; return 1; }
  gw send-new OVHOLD 100000000 user3 | tee -a "$EVIDENCE" || { fail "send 2"; return 1; }
  LANE=$(gw lane-id OVNEW); UNIT=$(gw unit OVNEW)
  pass "minted $UNIT (lane $LANE)"

  note "step 3: deposit the unlisted token to the open vault: held on all three nodes"
  D=$(gw deposit-open user1 2000000 OVNEW 50000000 | tail -1); note "  $D"
  D1=$(echo "$D" | jq -r .depositId); D1TX=$(echo "$D" | jq -r .tx)
  if until_true 120 record_on_all "$D1" '.status == "UNCREDITED" and .reason == "PENDING_LISTING"'; then
    pass "deposit $D1 is UNCREDITED(PENDING_LISTING) on A, B and C"
  else fail "held deposit"; fi
  for n in a b c; do note "    $n: $(gwn $n open-deposit "$D1")"; done
  note "    held index of user1: $(api a "accounts/$(gw account-id user1)" | jq -c '.held | {entries: [.entries[]? | {depositId, laneId}], full}')"
  note "    instructions for the unlisted token: $(api a "assets/$UNIT/deposit-instructions?address=$(gw address user1)" \
    | jq -c '{resolution, held, kind, vaultAddress, warnings}' | cut -c1-600)"

  note "step 4: list it by a threshold ASSET_REGISTER (members A and B)"
  gw gov-register OVNEW OVNEW 6 "$A/app-chain/" "$B/app-chain/" | tee -a "$EVIDENCE"
  if until_true 90 lane_listed "$LANE"; then pass "lane $LANE listed"; else fail "listing"; fi
  note "    governance: $(curl -s "$A/plugins/$BUNDLE/chains/$CHAIN/payments-governance" | jq -c '{sequence, open: (.openProposals | length)}')"

  note "step 5: fund the lane floor with one LaneTopUpV1"
  gw lane-topup OVNEW 2500000 | tee -a "$EVIDENCE"
  if until_true 120 lane_funded "$LANE"; then pass "lane funded"; else fail "lane funded"; fi
  note "    info: $(api a info | jq -c '{openVault, lanes: [.. | objects | select(.kind? == "LANE")]}' | cut -c1-1200)"

  note "step 6: CLAIM_DEPOSIT by the owner"
  I=$(gw claim-deposit user1 "$D1" | jq -r .intentId)
  if until_true 60 receipt_applied "$I" && until_true 60 record_on_all "$D1" '.status == "CREDITED"'; then
    pass "claimed: $(gwn a open-deposit "$D1")"
  else fail "claim: $(gwn a receipt "$I")"; fi
  note "    user1 lane balance: $(gw lane-balance user1 OVNEW)"

  note "step 7: TRANSFER 10 OVNEW to user2"
  I=$(gw transfer-lane user1 user2 OVNEW 10000000 | jq -r .intentId)
  if until_true 60 receipt_applied "$I"; then
    pass "transfer: user1 $(gw lane-balance user1 OVNEW | jq -c '{amount, vaultLovelace}') user2 $(gw lane-balance user2 OVNEW | jq -c '{amount, vaultLovelace}')"
  else fail "transfer: $(gwn a receipt "$I")"; fi

  note "step 8: REQUEST_WITHDRAWAL of 20 OVNEW, Settle, PAID"
  I=$(gw withdraw-lane user1 OVNEW 20000000 1500000 | jq -r .intentId)
  if until_true 60 receipt_applied "$I"; then pass "withdrawal reserved: $(claim_of "$LANE")"; else fail "withdrawal: $(gwn a receipt "$I")"; fi
  if until_true 600 claim_status "$LANE" PAID; then
    C=$(claim_of "$LANE"); pass "claim PAID: $C"
    note "    Settle on L1: $(curl -s "$A/txs/$(echo "$C" | jq -r .resolvedTx)" | jq -c '{hash, block_height: (.block_height // .blockHeight), slot}')"
  else fail "claim not PAID: $(claim_of "$LANE")"; fi
  note "    deposit custody accepted (input spent): $(spent_on_l1 "$D1TX#0" && echo yes || echo no)"

  note "step 9: a second held deposit (another unlisted token), RELEASE_DEPOSIT, RefundReleased on L1"
  D=$(gw deposit-open user3 2000000 OVHOLD 5000000 | tail -1); note "  $D"
  D2=$(echo "$D" | jq -r .depositId); D2TX=$(echo "$D" | jq -r .tx)
  until_true 120 record_on_all "$D2" '.reason == "PENDING_LISTING"' && pass "held: $(gwn a open-deposit "$D2")" || fail "second held deposit"
  D=$(gw deposit-open user2 2000000 OVNEW 1000000 usdm 1000000 | tail -1); note "  mixed: $D"
  DM=$(echo "$D" | jq -r .depositId)
  until_true 120 record_on_all "$DM" '.reason == "MIXED_ASSETS"' && pass "mixed: $(gwn a open-deposit "$DM")" || fail "mixed deposit"
  I=$(gw release-deposit user3 "$D2" | jq -r .intentId)
  if until_true 60 receipt_applied "$I" && until_true 60 record_on_all "$D2" '.reason == "RELEASED"'; then
    pass "released: $(gwn a open-deposit "$D2")"
  else fail "release: $(gwn a receipt "$I")"; fi
  RH=$(gwn a open-deposit "$D2" | jq -r .height)
  until_true 300 anchored_at_least "$RH" || fail "no anchor covers the release height $RH"
  gw refund-released "$D2TX#0" submit | tee -a "$EVIDENCE"
  if spent_on_l1 "$D2TX#0"; then pass "RefundReleased confirmed; deposit $D2TX#0 spent"; else fail "refund"; fi

  note "step 10: the user's trustless way out (gw user-exit commands; proofs from node B)"
  refused() { # <expected text> <gw args...>: the command must refuse with that reason, submitting nothing
    local want=$1 out; shift
    out=$(GW_PROOFS=http://localhost:$HTTP_B/api/v1/app-chain/ gw "$@" 2>/dev/null)
    local reason; reason=$(echo "$out" | jq -r 'select(.refused) | .refused' 2>/dev/null)
    if [ -n "$reason" ] && [[ "$reason" == *"$want"* ]]; then
      pass "gw $1 refused: $(echo "$reason" | cut -c1-220)"
    else fail "gw $* did not refuse with '$want': $out"; fi
  }
  note "    mode: $(gw exit-mode)"
  refused "nothing is left to exit" exit-claim "$(claim_of "$LANE" | jq -r .claimId)" user1 submit
  I=$(gw withdraw-lane user1 OVNEW 5000000 500000 | jq -r .intentId)
  until_true 60 receipt_applied "$I" || fail "exit-only withdrawal: $(gwn a receipt "$I")"
  XC=$(claim_of "$LANE" | jq -r .claimId)
  note "    exit-only claim (0.5 ADA, below min-queued-vault-lovelace): $(claim_of "$LANE")"
  until_true 120 anchored_at_least "$(claim_of "$LANE" | jq -r .reservedHeight)"
  refused "exit delay" exit-claim "$XC" user1 submit
  refused "exit mode" balance-exit OVNEW user1 submit
  refused "exit mode" refund-uncredited "$(echo "$D" | jq -r .tx)#0" submit
  refused "exit mode" refund-absent "$(echo "$D" | jq -r .tx)#0" submit
  note "    a paid permissionless Exit needs the 6 h on-chain delay floor (ADR-059 D8e): after it, run"
  note "    gw exit-claim $XC user1 submit"

  note "step 11: restart node B; identical root, genesis id and capability-manifest digest"
  stop_node b; sleep 3; start_node b app; wait_ready $HTTP_B 120 && wait_synced b 300
  sleep 15
  if until_true 60 parity; then pass "parity after restart"; else fail "parity"; fi

  note "step 12: domain API"
  note "    info: $(api a info | jq -c '{committed, openVault: (.openVault | del(.lanesProof, .gate.proof)), exitMode: (.exitMode | del(.proof)),
    vaults: [.vaults[] | {vaultId, ticker, kind, listing, funded, creditable, creditBlockedBy}]}')"
  note "    user1: $(api a "accounts/$(gw account-id user1)" | jq -c '{balances: [.balances[] | {ticker, kind, available,
    minAdaCredit, reserved}], held: .held.entries}' | cut -c1-1500)"
  for token in OVNEW OVHOLD usdm; do
    note "    instructions $token: $(api a "assets/$(gw unit $token)/deposit-instructions?address=$(gw address user1)" \
      | jq -c '{resolution, held, kind, ticker, listing, vaultAddress, warnings}' | cut -c1-600)"
  done
  [ ${#FAILS[@]} -eq 0 ] && note "DRILL: PASS" || note "DRILL: FAIL (${FAILS[*]})"
}

forced_status() { gw forced-status "$1" 2>/dev/null; }

forced_recorded() { # <requestId> <jq predicate on the record>
  forced_status "$1" | jq -e ".found and (.record | $2)" >/dev/null
}

forced_pruned() { forced_status "$1" | jq -e '.found == false' >/dev/null; }

claim_paid() { gw claim "$1" 2>/dev/null | jq -e '.status == "PAID"' >/dev/null; }

forced_drill() {
  FAILS=()
  EVIDENCE=$RUN/forced.log
  : > "$EVIDENCE"
  note "M4a forced-request drill on chain $CHAIN ($(date -u +%FT%TZ)); run after drill (lane OVNEW listed and funded)"

  note "step F1: a forced withdrawal of a credited lane balance is RESERVED, then PAID by Settle"
  D=$(gw deposit-open user3 2000000 OVNEW 5000000 | tail -1); note "  $D"
  DF=$(echo "$D" | jq -r .depositId)
  until_true 120 record_on_all "$DF" '.status == "CREDITED"' || fail "user3 credit: $(gwn a open-deposit "$DF")"
  OUT=$(gw forced-withdraw user3 OVNEW ALL submit); echo "$OUT" >> "$EVIDENCE"
  R1=$(echo "$OUT" | head -1 | jq -r .requestId)
  if until_true 180 forced_recorded "$R1" '.outcome == "RESERVED"'; then
    pass "forced/$R1 RESERVED: $(forced_status "$R1" | jq -c .record)"
  else fail "forced withdrawal not RESERVED: $(forced_status "$R1")"; fi
  C1=$(forced_status "$R1" | jq -r .record.claimId)
  for n in a b c; do note "    $n: $(gwn $n forced-status "$R1" | jq -c '{found, record}')"; done
  if until_true 600 claim_paid "$C1"; then pass "forced claim $C1 PAID: $(gw claim "$C1")"
  else fail "forced claim not PAID: $(gw claim "$C1")"; fi

  note "step F2: a request signed by another wallet than the account's owner is REJECTED(NOT_OWNER)"
  OUT=$(gw forced-withdraw user3 OVNEW 1000000 user1 submit); echo "$OUT" >> "$EVIDENCE"
  R2=$(echo "$OUT" | head -1 | jq -r .requestId)
  if until_true 180 forced_recorded "$R2" '.outcome == "REJECTED" and .reason == "NOT_OWNER"'; then
    pass "forced/$R2 REJECTED(NOT_OWNER)"
  else fail "NOT_OWNER: $(forced_status "$R2")"; fi

  note "step F3: an ADR-065 D18 forced release of a held deposit, then RefundReleased on L1"
  D=$(gw deposit-open user3 2000000 OVHOLD 5000000 | tail -1); note "  $D"
  D3=$(echo "$D" | jq -r .depositId); D3TX=$(echo "$D" | jq -r .tx)
  until_true 120 record_on_all "$D3" '.reason == "PENDING_LISTING"' || fail "held: $(gwn a open-deposit "$D3")"
  OUT=$(gw forced-release "$D3TX#0" submit); echo "$OUT" >> "$EVIDENCE"
  R3=$(echo "$OUT" | head -1 | jq -r .requestId)
  if until_true 180 forced_recorded "$R3" '.outcome == "RELEASED"' \
      && until_true 60 record_on_all "$D3" '.reason == "RELEASED"'; then
    pass "forced/$R3 RELEASED($D3): $(gwn a open-deposit "$D3")"
  else fail "forced release: $(forced_status "$R3")"; fi
  until_true 300 anchored_at_least "$(gwn a open-deposit "$D3" | jq -r .height)" || fail "no anchor covers the release"
  gw refund-released "$D3TX#0" submit | tee -a "$EVIDENCE"
  if spent_on_l1 "$D3TX#0"; then pass "RefundReleased confirmed; deposit $D3TX#0 spent"; else fail "refund"; fi

  note "step F4: each request's burn (R2, the record's inclusion proof) refunds its min-ADA and prunes the record"
  for R in "$R1" "$R2" "$R3"; do
    H=$(forced_status "$R" | jq -r '.record.height // 0')
    until_true 300 anchored_at_least "$H" || fail "no anchor covers forced/$R (height $H)"
    gw forced-burn "$R" submit | tee -a "$EVIDENCE"
    if until_true 180 forced_pruned "$R"; then pass "forced/$R pruned after its burn"
    else fail "forced/$R not pruned: $(forced_status "$R")"; fi
  done
  note "    a pruned token cannot be burned again: $(gw forced-burn "$R1" 2>/dev/null | jq -c .)"
  [ ${#FAILS[@]} -eq 0 ] && note "FORCED DRILL: PASS" || note "FORCED DRILL: FAIL (${FAILS[*]})"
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
  drill) drill ;;
  forced) forced_drill ;;
  stop) for n in a b c; do stop_node $n; done ;;
  status)
    echo "DevKit slot $(devkit_slot)"
    for n in a b c; do
      p=$(http_port $n)
      if ! running $n; then echo "node $n: stopped"; continue; fi
      echo "node $n: L1 $(l1tip $n) app $(curl -s "http://localhost:$p/api/v1/app-chain/status" \
        | jq -c "{height: .tipHeight, root: .stateRoot, anchor: (.anchor // {} | {lastAnchoredHeight, lastError})}")"
    done
    running a && { gw claims | jq -c '.[] | {sequence, vaultId, value, status, resolvedTx}'; } 2>/dev/null
    ;;
  urls) urls ;;
  *) sed -n '2,27p' "$0"; exit 2 ;;
esac
