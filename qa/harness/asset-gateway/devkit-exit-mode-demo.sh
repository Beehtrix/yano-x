#!/bin/bash
# ADR-059 M4a exit-mode drills (1)-(11) on fresh payments chains (QA only; every key is a fixed public devnet key).
#
# Exit mode is terminal and its triggers wait on script-bounded timeouts: heartbeatTimeoutMs and forcedDeadlineMs lie
# in [24 h, 30 d] and maxPauseMs in [72 h, 30 d] (D8g §8), and the claim exit delay is at least 6 h (D8e). Yaci DevKit's
# L1 runs on the wall clock and cannot move its time forward, so these drills run on a private Yano devnet L1 whose
# block producer advances L1 time on request (POST /api/v1/devnet/time/advance): node L produces the L1 and runs no app
# chain; the members A (proposer, anchor leader), B (exit relayer) and C (settlement owner) follow it. Stopping every
# operator (A, B, C) leaves the L1 running. The drills use the shortest timeouts the scripts accept (24 h, 24 h, 72 h,
# 6 h) and advance L1 time past them; nothing on the vault, shard, inbox or exit-mode scripts is changed.
#
# One chain per trigger, since exit mode is terminal (KIND):
#   stale      trigger (a) after stopping every operator; drills 1, 4, 5, 7, 8, 9, 10 (ADA and USDM dedicated vaults
#              and an open-vault lane)
#   censored   trigger (b): every operator runs the forced observer on another policy, so no request is ever
#              recorded; drills 2 and 11 (dedicated vaults)
#   paused     trigger (c), the PAUSE / RESUME toggle and a user Exit at maximum claim age; drills 3 and 6
#
#   DIST=<unpacked yano-x-jvm-<version>> RUN=<state dir> KIND=<stale|censored|paused> [GW=<GatewayDevnet launcher>] \
#     devkit-exit-mode-demo.sh <start|drill|stop|status|reset>
#
# start deploys (L1 node, phase 0 funding and derivation, phase 1 payments chain); drill runs the kind's drills with
# PASS/FAIL lines in RUN/drill.log; stop keeps the state; reset deletes RUN.
#
# Environment (defaults in brackets): ports HTTP base [stale 7540, censored 7544, paused 7548] for L, A, B, C and
# N2N base [13840, 13844, 13848]; CHAIN [xm-<kind>-1]; GW_KEYSET [stale 0x90, censored 0xa0, paused 0xb0]; GW_USERS
# [stale 40, others 12]; JAVA [java].
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
KIND=${KIND:?KIND must be stale, censored, paused, published or retention}
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar
case $KIND in
  stale) BASE=7540; N2N=13840; KEYSET=0x90; USERS=40 ;;
  censored) BASE=7544; N2N=13844; KEYSET=0xa0; USERS=12 ;;
  paused) BASE=7548; N2N=13848; KEYSET=0xb0; USERS=12 ;;
  # The data-availability drills (ADR-059 M4a criteria 12, 15, 16; publication-drills.sh).
  published) BASE=7570; N2N=13870; KEYSET=0xc0; USERS=12 ;;
  retention) BASE=7575; N2N=13875; KEYSET=0xd0; USERS=12 ;;
  *) echo "KIND must be stale, censored, paused, published or retention" >&2; exit 2 ;;
esac
export HTTP_L=${HTTP_L:-$BASE} HTTP_A=${HTTP_A:-$((BASE + 1))} HTTP_B=${HTTP_B:-$((BASE + 2))} HTTP_C=${HTTP_C:-$((BASE + 3))}
export N2N_L=${N2N_L:-$N2N} N2N_A=${N2N_A:-$((N2N + 1))} N2N_B=${N2N_B:-$((N2N + 2))} N2N_C=${N2N_C:-$((N2N + 3))}
CHAIN=${CHAIN:-xm-$KIND-1}
export GW_KEYSET=${GW_KEYSET:-$KEYSET} GW_USERS=${GW_USERS:-$USERS}
[ "$KIND" = stale ] && export GW_OPEN_VAULT=1
# The shortest timeouts the scripts accept (ADR-059 D8g §8), recorded by derive.
export GW_HEARTBEAT_MS=86400000 GW_FORCED_DEADLINE_MS=86400000 GW_MAX_PAUSE_MS=259200000
GW=${GW:-$RUN/tool/gw}
CHAIN_GENESIS=${CHAIN_GENESIS:-0a04d7419f326ef4da40938bfe817404f4525fbbdd2611c01f78e99b5e4182a8}
# One-second L1 slots and one-hour epochs; anchors every app block, validity windows of 2 minutes.
export SLOT_MS=1000 ANCHOR_VALIDITY_SLOTS=120 ANCHOR_EVERY=1 ANCHOR_MAX_MIN=2 EPOCH_LENGTH=3600
BUNDLE=org.yanoproject.x.asset-payments
L=http://localhost:$HTTP_L/api/v1
export GW_L1=$L/

# Per-kind services beside the nodes (the published kind's Kubo and L1 metadata proxy); no-ops otherwise.
kind_services() { :; }
kind_stop() { :; }
kind_app_args() { :; }
kind_after_derive() { :; }
case $KIND in published|retention) source "$HERE/publication-drills.sh" ;; esac

if [ "${1:-}" = reset ]; then
  kind_stop
  for n in l a b c; do pid=$(cat "$RUN/node-$n.pid" 2>/dev/null) && kill "$pid" 2>/dev/null; done
  sleep 5; rm -rf "$RUN"; echo "removed $RUN"; exit 0
fi

if [ ! -x "$GW" ]; then
  echo "building the GatewayDevnet tool into $(dirname "$GW")"
  OUT=$(dirname "$GW") "$HERE/build-tool.sh" >/dev/null || exit 1
fi

source "$HERE/m4-lib.sh"
[ -f "$RUN/l1-genesis-id" ] && export L1_GENESIS_ID=$(cat "$RUN/l1-genesis-id")

SEED_A=$(gw seed memberA); SEED_B=$(gw seed memberB); SEED_C=$(gw seed memberC); SEED_ANCHOR=$(gw seed anchor)
PUB_A=$(gw pub memberA); PUB_B=$(gw pub memberB); PUB_C=$(gw pub memberC)

http_port() { case $1 in l) echo $HTTP_L ;; a) echo $HTTP_A ;; b) echo $HTTP_B ;; c) echo $HTTP_C ;; esac; }
n2n_port() { case $1 in l) echo $N2N_L ;; a) echo $N2N_A ;; b) echo $N2N_B ;; c) echo $N2N_C ;; esac; }

make_genesis() { # <genesis-time-ms>: 1 s slots, one-hour epochs
  local iso; iso=$(jq -nr --argjson t $(( $1 / 1000 )) '$t | todate')
  jq --arg s "$iso" --argjson e "$EPOCH_LENGTH" '.epochLength = $e | .slotLength = 1 | .systemStart = $s' \
    "$DIST/config/network/devnet/shelley-genesis.json" > "$RUN/genesis.json"
  python3 -c "import hashlib,sys; print(hashlib.blake2b(open(sys.argv[1],'rb').read(), digest_size=32).hexdigest())" \
    "$RUN/genesis.json" > "$RUN/l1-genesis-id"
}

l1_args() { # <node l|a|b|c>: L produces the L1 (and advances its time); A, B and C follow it
  echo "-Dquarkus.profile=devnet -Dyano.genesis.shelley-genesis-file=$RUN/genesis.json"
  echo "-Dyano.history.projection.enabled=false"
  # Spent outputs stay readable across the advanced days (txs/{hash}/utxos resolves inputs from them): the L1-only
  # shard rebuild (ShardHistory) walks every shard spend back to its bootstrap.
  echo "-Dyano.utxo.rollbackWindow=5000000"
  echo '-Dquarkus.log.category."org.yanoproject.x.assets".level=DEBUG'
  if [ "$1" = l ]; then
    echo "-Dyano.block-producer.genesis-timestamp=$(cat "$RUN/genesis-time-ms")"
    # A time advance places one empty block every 200 slots (below the 3k/f = 300-slot stability window).
    echo "-Dyano.block-producer.backfill-block-interval-slots=200"
  else
    echo "-Dyano.block-producer.enabled=false -Dyano.dev-mode=false -Dyano.client.enabled=true"
    echo "-Dyano.remote.host=localhost -Dyano.remote.port=$N2N_L"
  fi
}

# The members' settings as m4-lib writes them, then this kind's overrides (a later -D wins).
eval "$(declare -f app_args | sed '1s/app_args/base_app_args/')"
app_args() {
  if [ "$KIND" = censored ]; then
    # Censorship by every operator: each node's forced observer watches another policy, so no request is ever
    # recorded (R3 never runs); no node settles, since a settling node must watch the pinned inbox (FW1).
    base_app_args "$1" | grep -v -- '-Dyano.app-chain.effects.executors.asset-settlement.' \
      | sed -E "s/(observers\.forced\.forced-inbox\.policy-id=).*/\1$(printf 'ce%.0s' $(seq 1 28))/"
    echo "-Dyano.app-chain.effects.executor.enabled=false"
    return
  fi
  base_app_args "$1"
  case "$1" in
    c) echo "-Dyano.app-chain.effects.executors.asset-settlement.accept.interval-ms=2000"
       [ "$KIND" = stale ] && echo "-Dyano.app-chain.effects.executors.asset-settlement.accept.max-batch=1"
       [ "$KIND" = stale ] && echo "-Dyano.app-chain.effects.executors.asset-settlement.accept.max-proved-batch=1" ;;
    b) # The stale drill keeps every deposit its own accepted output (drills 9 and 10): one deposit per Accept.
       [ "$KIND" = stale ] && echo "-Dyano.app-chain.effects.executors.asset-settlement.accept.max-proved-batch=1" ;;
  esac
  kind_app_args "$1"
}

running() { local pid; pid=$(cat "$RUN/node-$1.pid" 2>/dev/null) && kill -0 "$pid" 2>/dev/null; }

l1_slot() { yano_tip "$HTTP_L" | jq -r '.slot // 0'; }

wait_synced() { # <node> [timeout_s]: until the node's L1 tip is within 10 slots of L's
  local p s d i; p=$(http_port "$1")
  for i in $(seq 1 $(( ${2:-600} / 3 ))); do
    s=$(yano_tip "$p" | jq -r '.slot // 0' 2>/dev/null); d=$(l1_slot)
    if [ "${s:-0}" -gt 0 ] && [ $(( d - s )) -le 10 ]; then return 0; fi
    sleep 3
  done
  log "node $1 NOT synced (slot ${s:-0} of $d)"; return 1
}

api() { curl -s "http://localhost:$(http_port "$1")/api/v1/plugins/$BUNDLE/chains/$CHAIN/payments/$2"; }

deploy() {
  [ -f "$RUN/phase0-done" ] && { phase1; return; }
  assert_ports_free $HTTP_L $N2N_L $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  local T; T=$(( $(date +%s) * 1000 )); echo $T > "$RUN/genesis-time-ms"; make_genesis $T
  export L1_GENESIS_ID; L1_GENESIS_ID=$(cat "$RUN/l1-genesis-id")
  log "deploy $KIND: chain $CHAIN, keyset $GW_KEYSET, L1 genesis $T ($L1_GENESIS_ID)"
  start_node l l1only; wait_ready $HTTP_L 120 || exit 1
  kind_services
  HUB=$(gw address hub)
  O=$(fund "$L" "$HUB" 30000 | jq -r '"\(.tx_hash)#\(.index)"'); log "hub $O"
  GW_ANCHOR_ADA=500 gw distribute "$O" || exit 1
  # Many small fee outputs: each Accept or Exit spends up to three of its wallet's outputs into one change output and
  # holds them until L1 passes its TTL (ADR-059 D9 hold lifetime), so a wallet of a few outputs accepts one deposit
  # per validity window. The faucet's credit is local to L, so it is split by real L1 transactions the members see.
  local of rf; of=$(gw address ownerfee); rf=$(gw address relayfee)
  for i in $(seq 1 $([ "$KIND" = stale ] && echo 5 || echo 1)); do
    fund "$L" "$of" 600 >/dev/null; sleep 2; gw pay-many ownerfee ownerfee 120 4 || exit 1
  done
  fund "$L" "$rf" 300 >/dev/null; sleep 2; gw pay-many relayfee relayfee 50 5 || exit 1
  GW_CHAIN_GENESIS=$CHAIN_GENESIS GW_SLOT_MS=$SLOT_MS GW_VALIDITY_SLOTS=120 gw derive "$CHAIN" "$T" julc || exit 1
  gw publish-refs || exit 1
  if [ "$KIND" = stale ]; then gw publish-open-refs || exit 1; gw register-delegate || exit 1; fi
  kind_after_derive || exit 1
  for w in c:ownerfee b:relayfee; do
    kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
    echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
  done
  gw mint-token 1000000000000 || exit 1
  local users=(); for u in $(seq 1 "$GW_USERS"); do users+=("user$u"); done
  for ((i = 0; i < ${#users[@]}; i += 12)); do gw send-token 100000000 "${users[@]:i:12}" || exit 1; done
  touch "$RUN/phase0-done"
  phase1
}

phase1() {
  assert_ports_free $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  running l || { start_node l l1only; wait_ready $HTTP_L 120 || exit 1; }
  kind_services
  export L1_GENESIS_ID; L1_GENESIS_ID=$(cat "$RUN/l1-genesis-id")
  log "phase 1: the payments chain on A, B and C"
  start_node a app; wait_ready $HTTP_A 120 || exit 1
  sleep 2; start_node b app; start_node c app
  wait_ready $HTTP_B 120 || exit 1; wait_ready $HTTP_C 120 || exit 1
  for n in a b c; do wait_synced $n 300 || exit 1; done
  GEN=$(curl -s "$A/app-chain/state/identity" | jq -r .genesisId)
  [ "$GEN" = "$CHAIN_GENESIS" ] || { echo "effective state genesis id $GEN, not $CHAIN_GENESIS" >&2; exit 1; }
  BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
  for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
  grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
  local boots=("boot-shards 0" "boot-shards 1" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000")
  [ "$KIND" = stale ] && boots=("boot-shards 0" "boot-shards 1" "boot-open-shards" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000")
  for c in "${boots[@]}"; do
    # shellcheck disable=SC2086
    gw $c || exit 1
  done
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

# ------------------------------------------------------------------ drill helpers

EVIDENCE=$RUN/drill.log
note() { echo "$*" | tee -a "$EVIDENCE"; }
pass() { note "  PASS  $*"; }
fail() { note "  FAIL  $*"; FAILS+=("$*"); }

until_true() { # <timeout_s> <command...>
  local t=$1 i; shift
  for i in $(seq 1 $(( t / 3 ))); do "$@" && return 0; sleep 3; done
  return 1
}

# The intent applied: its receipt's proof is valid under the root the node names. A fresh receipt is newer than the
# latest anchor, so it is not L1-matched yet (.verified); anchoring is checked separately.
receipt_applied() { gwn a receipt "$1" 2>/dev/null | jq -e '.proofValid == true and .outcome == "ACCEPTED"' >/dev/null; }

committed_height() { st a | jq -r '.tipHeight // 0'; }

anchored_at_least() { curl -s "$A/app-chain/status" | jq -e --argjson h "$1" '(.anchor.lastAnchoredHeight // 0) >= $h' >/dev/null; }

anchored_now() { # waits until the anchor covers A's committed height
  local h; h=$(committed_height); until_true 300 anchored_at_least "$h"
}

spent_on_l1() { [ "$(curl -s -o /dev/null -w '%{http_code}' "$L/utxos/${1%#*}/${1#*#}")" != 200 ]; }

mode_is() { gw exit-mode 2>/dev/null | jq -e --arg m "$1" '.mode == $m' >/dev/null; }

l1_time_ms() { echo $(( $(cat "$RUN/genesis-time-ms") + $(l1_slot) * 1000 )); }

advance() { # <seconds>: advances L1 time on L, at most 99,000 slots per request, then lets the members catch up
  local left=$1 n
  note "    L1 time before: $(l1_time_ms) ms (slot $(l1_slot)); advancing $1 s"
  while [ "$left" -gt 0 ]; do
    n=$(( left > 99000 ? 99000 : left ))
    note "    $(post "$L/devnet/time/advance" "{\"seconds\":$n}")"
    left=$(( left - n ))
  done
  note "    L1 time after: $(l1_time_ms) ms (slot $(l1_slot)); wall clock $(( $(date +%s) * 1000 )) ms"
  for n in a b c; do running $n && wait_synced $n 600; done
  return 0
}

anchor_datum() { # the live anchor's height and updatedAtMs, from A's status
  curl -s "$A/app-chain/status" | jq -c '.anchor | {lastAnchoredHeight, anchoredCount, lastError}'
}

claims_of() { gw claims 2>/dev/null | jq -c "[.[] | select(.vault == $1 or .vaultId == \"$2\")]"; }

refused() { # <expected text> <gw args...>: the command must refuse with that reason
  local want=$1 out reason; shift
  out=$(gw "$@" 2>/dev/null)
  reason=$(echo "$out" | jq -r 'select(.refused) | .refused' 2>/dev/null | head -1)
  if [ -n "$reason" ] && [[ "$reason" == *"$want"* ]]; then pass "gw $1 refused: $(echo "$reason" | cut -c1-240)"
  else fail "gw $* did not refuse with '$want': $(echo "$out" | tail -3 | cut -c1-400)"; fi
}

submitted_tx() { echo "$1" | jq -r 'select(.confirmed) | .confirmed' 2>/dev/null | tail -1; }

# ------------------------------------------------------------------ shared drill steps

deposit_status() { # <vault> <tx> [index]: the deposit record's status on A
  gw deposit-record "$1" "$2" "${3:-0}" 2>/dev/null | jq -r '.status // "ABSENT"'
}

vault_outputs() { # <vault:0|vault:1|open>: the outputs at the vault address, as JSON
  local a
  case $1 in open) a=$(grep '^open.address=' "$GW_DIR/deploy.properties" | cut -d= -f2) ;;
    vault:*) a=$(grep "^vault.${1#vault:}.address=" "$GW_DIR/deploy.properties" | cut -d= -f2) ;; esac
  local p=1 all='[]' page
  while :; do
    page=$(curl -s "$L/addresses/$a/utxos?count=100&page=$p")
    [ "$(echo "$page" | jq 'length' 2>/dev/null || echo 0)" -gt 0 ] || break
    all=$(jq -c -n --argjson a "$all" --argjson b "$page" '$a + $b'); p=$((p + 1))
  done
  echo "$all"
}

unaccepted() { # <vault:N|open>: how many deposit-shaped outputs (datum Constr 0) the vault address holds
  # A vault always holds its floor top-up, so an empty listing is a failed read, never "none".
  vault_outputs "$1" | jq 'if length == 0 then 999 else [.[] | select((.inline_datum // "") | startswith("d879"))] | length end'
}

custody_summary() { # <vault:N|open>
  vault_outputs "$1" | jq -c '{outputs: length,
    lovelace: ([.[] | .amount[] | select(.unit == "lovelace") | .quantity | tonumber] | add),
    tokens: ([.[] | .amount[] | select(.unit != "lovelace") | .quantity | tonumber] | add // 0),
    deposits: ([.[] | select((.inline_datum // "") | startswith("d879"))] | length),
    continuations: ([.[] | select((.inline_datum // "") | startswith("d87a"))] | length),
    topups: ([.[] | select((.inline_datum // "") | startswith("d87b"))] | length)}'
}

claims_json() { gw claims 2>/dev/null | jq -c '[.[] | {claimId, vault, vaultId, shard, kind, value, vaultLovelace, reservedHeight, status, resolvedTx}]'; }

claims_paid() { # <file with claim ids, one per line>: every one PAID
  local id
  while read -r id; do
    [ -z "$id" ] && continue
    gw claim "$id" 2>/dev/null | jq -e '.status == "PAID"' >/dev/null || return 1
  done < "$1"
}

start_members() { # <nodes...>
  local n
  for n in "$@"; do running $n || start_node $n app; done
  for n in "$@"; do wait_ready "$(http_port $n)" 120 && wait_synced $n 600; done
}

stop_members() { local n; for n in "$@"; do stop_node $n; done; }

frozen() { gw exit-mode 2>/dev/null; }

enter() { # <trigger args...>: EnterExitMode by the third-party wallet; PASS when the thread reads EXIT
  local out tx
  out=$(gw enter-exit-mode "$@" thirdparty submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -4)"
  tx=$(submitted_tx "$out")
  if [ -n "$tx" ] && until_true 60 mode_is EXIT; then
    pass "EnterExitMode ($1) confirmed in $tx; thread $(frozen)"; echo "$tx" > "$RUN/enter-exit-tx"; return 0
  fi
  fail "EnterExitMode ($1): $(echo "$out" | tail -2)"; return 1
}

ledger_frozen() { api a info | jq -e '.exitMode.frozen == true' >/dev/null; }

l1_tx() { curl -s "$L/txs/$1/utxos" | jq -c '{inputs: [.inputs[] | {address: .address[0:20], amount: [.amount[] | "\(.quantity) \(.unit[0:12])"]}], outputs: [.outputs[] | {address: .address[0:20], amount: [.amount[] | "\(.quantity) \(.unit[0:12])"]}]}' 2>/dev/null | cut -c1-900; }

# ------------------------------------------------------------------ KIND=stale: drills 1, 4, 5, 7, 8, 9, 10

drill_stale() {
  FAILS=(); : > "$EVIDENCE"
  note "ADR-059 M4a exit-mode drills, kind stale, chain $CHAIN ($(date -u +%FT%TZ))"
  note "L1: private Yano devnet (producer L :$HTTP_L, time advance); heartbeat 24 h, forced deadline 24 h, maxPause 72 h, exit delay 6 h"
  local n=$GW_USERS users=() u i
  for i in $(seq 1 $((n - 1))); do users+=("user$i"); done
  local stranger=user$n
  stale_prepare && stale_freeze && stale_exits
  [ ${#FAILS[@]} -eq 0 ] && note "DRILL stale: PASS" || note "DRILL stale: FAIL (${FAILS[*]})"
}

stale_prepare() {
  note "S1: register ${#users[@]} accounts ($stranger stays unregistered)"
  for u in "${users[@]}"; do gw register "$u" 2>/dev/null | jq -r .intentId; done > "$RUN/register.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/register.ids")" && pass "accounts registered" || fail "registration"

  note "S2: an open-vault lane (OVX): mint, list by a threshold ASSET_REGISTER, fund its floor"
  gw mint-new OVX 1000000000 >> "$EVIDENCE" 2>&1; gw send-new OVX 100000000 user1 user2 user3 >> "$EVIDENCE" 2>&1
  gw mint-new OVH 1000000000 >> "$EVIDENCE" 2>&1; gw send-new OVH 100000000 user3 >> "$EVIDENCE" 2>&1
  LANE=$(gw lane-id OVX); echo "$LANE" > "$RUN/lane"
  gw gov-register OVX OVX 6 "$A/app-chain/" "$B/app-chain/" >> "$EVIDENCE" 2>&1
  until_true 120 lane_listed "$LANE" && pass "lane $LANE listed" || fail "lane listing"
  gw lane-topup OVX 2500000 >> "$EVIDENCE" 2>&1
  until_true 120 lane_funded "$LANE" && pass "lane funded" || fail "lane funding"

  note "S3: deposits accepted one per Accept by the owner (accept.max-batch=1): USDM by every account, ADA by user1-8,"
  note "    OVX by user1-3, and 360 deposits of 1.5 ADA by user9-11 (fragmented custody for drill 10)"
  for i in "${!users[@]}"; do
    gw deposit "${users[$i]}" 1 $(( 5000000 + i * 100000 )) 2000000 2>/dev/null | tail -1 >> "$RUN/deposits-usdm.jsonl"
  done
  for i in 1 2 3 4 5 6 7 8; do gw deposit user$i 0 20000000 2>/dev/null | tail -1 >> "$RUN/deposits-ada.jsonl"; done
  for i in 1 2 3; do gw deposit-open user$i 2000000 OVX 20000000 2>/dev/null | tail -1 >> "$RUN/deposits-lane.jsonl"; done
  for u in user9 user10 user11; do
    for i in 1 2; do gw deposit-many $u 0 60 1500000 2>/dev/null | tail -1 >> "$RUN/deposits-fragments.jsonl"; done
  done
  gw floor-topup 1 3000000 40 >> "$EVIDENCE" 2>&1
  note "    deposits submitted: USDM $(wc -l < "$RUN/deposits-usdm.jsonl"), ADA $(wc -l < "$RUN/deposits-ada.jsonl"), lane $(wc -l < "$RUN/deposits-lane.jsonl"), fragment txs $(wc -l < "$RUN/deposits-fragments.jsonl")"
  for v in vault:0 vault:1 open; do
    if until_true 2400 no_unaccepted "$v"; then
      pass "$v: every deposit accepted: $(custody_summary $v)"
    else fail "$v still holds unaccepted deposits: $(custody_summary $v)"; fi
  done
  note "    user1 balances: USDM $(gw balance user1 1 2>/dev/null) ADA $(gw balance user1 0 2>/dev/null) OVX $(gw lane-balance user1 OVX 2>/dev/null)"
  note "    user10 ADA balance: $(gw balance user10 0 2>/dev/null)"

  stale_hold
}

stale_hold() {
  note "S4: the owner (C) stops and B's relayer is off: claims stay RESERVED, credited deposits stay unaccepted"
  stop_node c; stop_node b; GW_B_RELAYS=false start_node b app; wait_ready $HTTP_B 120; wait_synced b 300
  { gw withdraw user1 1 1000000 1500000; gw withdraw user2 1 2000000 1000000; gw withdraw user3 0 5000000 0
    gw withdraw user4 0 3000000 0; gw withdraw-lane user1 OVX 5000000 1500000; } 2>/dev/null | jq -r .intentId > "$RUN/withdraw.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/withdraw.ids")" || fail "withdrawal receipts"
  claims_json | jq -r '.[] | select(.status == "RESERVED") | .claimId' > "$RUN/reserved.ids"
  note "    reserved claims: $(claims_json | jq -c '[.[] | select(.status == "RESERVED") | {claimId: .claimId[0:16], vault, shard, value}]')"
  [ "$(wc -l < "$RUN/reserved.ids")" -ge 5 ] && pass "$(wc -l < "$RUN/reserved.ids") claims RESERVED with no Settle" || fail "reserved claims"
  gw deposit user5 1 3000000 2000000 2>/dev/null | tail -1 > "$RUN/credited-usdm.json"
  gw deposit user6 1 4000000 2000000 2>/dev/null | tail -1 >> "$RUN/credited-usdm.json"
  gw deposit user7 0 15000000 2>/dev/null | tail -1 > "$RUN/credited-ada.json"
  gw deposit-open user2 2000000 OVX 7000000 2>/dev/null | tail -1 > "$RUN/credited-lane.json"
  gw deposit "$stranger" 1 2500000 2000000 2>/dev/null | tail -1 > "$RUN/uncredited-usdm.json"
  gw deposit-open user3 2000000 OVH 5000000 2>/dev/null | tail -1 > "$RUN/uncredited-lane.json"
  local t; t=$(jq -r .tx < "$RUN/uncredited-usdm.json")
  until_true 180 deposit_is 1 "$t" UNCREDITED \
    && pass "$stranger's deposit $t#0 UNCREDITED: $(gw deposit-record 1 "$t" 0 2>/dev/null)" || fail "uncredited deposit"
  for t in $(jq -r .tx < "$RUN/credited-usdm.json"); do
    until_true 180 deposit_is 1 "$t" CREDITED && pass "deposit $t#0 CREDITED, unaccepted" || fail "credited deposit $t"
  done
  until_true 180 deposit_is 0 "$(jq -r .tx < "$RUN/credited-ada.json")" CREDITED && pass "ADA deposit CREDITED, unaccepted" || fail "credited ADA deposit"
  note "    lane deposits: credited $(gwn a open-deposit "$(jq -r .depositId < "$RUN/credited-lane.json")") held $(gwn a open-deposit "$(jq -r .depositId < "$RUN/uncredited-lane.json")")"
  anchored_now && pass "the anchor covers committed height $(committed_height)" || fail "anchor"
  note "    anchor: $(anchor_datum)"
  claims_json > "$RUN/claims-before-freeze.json"
  return 0
}

deposit_is() { [ "$(deposit_status "$1" "$2")" = "$3" ]; }
no_unaccepted() { [ "$(unaccepted "$1")" = 0 ]; }
lane_listed() { api a info | jq -e --arg l "$1" '[.. | objects | select(.laneId? == $l or .vaultId? == $l)] | length > 0' >/dev/null; }
lane_funded() { api a info | jq -e --arg l "$1" '[.. | objects | select((.laneId? == $l or .vaultId? == $l) and .funded? == true)] | length > 0' >/dev/null; }

stale_freeze() {
  note "S5: drill 1 begins: every operator (A, B, C) is stopped; only the L1 producer runs"
  stop_members a b c
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/q/health/ready" >/dev/null && fail "node $n still answers"; done
  pass "A, B and C are offline"
  note "    before the heartbeat timeout:"
  refused "" enter-exit-mode stale thirdparty
  note "T: L1 time advances 24 h + 10 min past the anchor's last update (heartbeatTimeoutMs = 24 h)"
  advance 87000
  enter stale || return 1
  note "    frozen: $(frozen)"
  return 0
}

stale_exits() {
  fee_topup
  note "E0: A and B (relayer off, no executor task) restart: a quorum records the freeze, and A serves the frozen root"
  start_members a; GW_B_RELAYS=false start_members b
  until_true 300 ledger_frozen && pass "the ledger recorded the freeze: $(api a info | jq -c '.exitMode | del(.proof)' | cut -c1-300)" \
    || fail "freeze not recorded: $(api a info | jq -c .exitMode | cut -c1-300)"
  note "    frozen-snapshot of every account (drill 8's saved data), dedicated vaults and the lane"
  local all; all=$(IFS=,; echo "${users[*]}")
  gw frozen-snapshot "$RUN/frozen-snapshot.json" "$all" vault:0 vault:1 OVX 2>&1 | grep -v SLF4J | tail -3 | tee -a "$EVIDENCE"
  [ -s "$RUN/frozen-snapshot.json" ] && pass "snapshot saved ($(wc -c < "$RUN/frozen-snapshot.json") bytes)" || fail "snapshot"

  note "E1: drill 7: refunds in exit mode"
  local ut ct out
  ut=$(jq -r .tx < "$RUN/uncredited-usdm.json"); ct=$(jq -r .tx < "$RUN/credited-usdm.json" | head -1)
  refused "CREDITED" refund-uncredited "$ct#0"
  refused "" refund-absent "$ct#0"
  out=$(gw refund-uncredited "$ut#0" submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -3)"
  [ -n "$(submitted_tx "$out")" ] && pass "UNCREDITED deposit $ut#0 refunded in $(submitted_tx "$out"): $(l1_tx "$(submitted_tx "$out")")" || fail "refund-uncredited"
  out=$(gw refund-uncredited "$(jq -r .tx < "$RUN/uncredited-lane.json")#0" submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2)"
  [ -n "$(submitted_tx "$out")" ] && pass "held lane deposit (OVH, PENDING_LISTING) refunded in $(submitted_tx "$out")" || fail "lane refund"

  note "E2: drill 5: Settle is rejected in exit mode"
  local rc; rc=$(head -1 "$RUN/reserved.ids")
  out=$(gw settle-probe 1 "$rc" 2>/dev/null | tail -1); note "    $out"
  echo "$out" | jq -e '.settle == "rejected"' >/dev/null && pass "the vault script rejects a co-signed Settle in EXIT: $(echo "$out" | jq -r .reason | cut -c1-200)" || fail "settle probe"
  start_members c
  until_true 120 grep -q 'Settle stops\|exit-mode freeze' "$RUN/node-c.log" \
    && pass "the owner's Settle executor stops: $(grep -m1 'Settle stops\|exit-mode freeze' "$RUN/node-c.log" | cut -c1-260)" \
    || note "    (no Settle effect was pending on the owner; its executor refuses on the recorded freeze)"

  note "E3: drill 1: the owner's acceptor proves credited deposits under the frozen root; B relays the reserved claims"
  if until_true 300 no_unaccepted_credited; then pass "credited deposits accepted by proof: $(grep 'accepted (proved, exit mode)' "$RUN/node-c.log" | cut -c1-200 | tail -3 | tr '\n' ' ')"
  else fail "credited deposits not accepted: vault:0 $(custody_summary vault:0) vault:1 $(custody_summary vault:1) open $(custody_summary open)"; fi
  stop_node b; GW_B_RELAYS=true GW_RELAY_INTERVAL_MS=5000 start_node b app; wait_ready $HTTP_B 120; wait_synced b 300
  if until_true 600 claims_paid "$RUN/reserved.ids"; then
    pass "every reserved claim PAID by the node relayer: $(grep 'exit mode, frozen height' "$RUN/node-b.log" | grep -o 'relayed .*' | cut -c1-200 | tr '\n' ' ')"
  else fail "reserved claims not all PAID: $(claims_json | jq -c '[.[] | {c: .claimId[0:12], status}]')"; fi

  note "E4: drill 8: two holders on the same shard redeem with every operator API offline"
  local shard pair=()
  for u in "${users[@]:9}"; do echo "$(gw escape-shard 1 "$u" 2>/dev/null) $u"; done | sort -n > "$RUN/escape-shards"
  shard=$(awk '{print $1}' "$RUN/escape-shards" | uniq -d | head -1)
  read -r -a pair <<< "$(awk -v s="$shard" '$1 == s {print $2}' "$RUN/escape-shards" | head -2 | tr '\n' ' ')"
  note "    shard $shard holders: ${pair[*]}"
  stop_members a b c
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" >/dev/null && fail "node $n answers"; done
  for u in "${pair[@]}"; do
    out=$(GW_PROOFS=file:$RUN/frozen-snapshot.json GW_APP=http://localhost:9/api/v1/app-chain/ gw balance-exit 1 "$u" submit 2>&1 | grep -v SLF4J)
    note "$(echo "$out" | tail -3)"
    [ -n "$(submitted_tx "$out")" ] && pass "$u's balance exit on shard $shard, operators offline: $(submitted_tx "$out")" || fail "offline balance exit $u"
    echo "$out" | grep '"balance-exit"' | head -1 >> "$RUN/balance-exit-budgets.jsonl"
  done
  note "E5: drill 4: a second BalanceExit of the same balance fails"
  out=$(GW_PROOFS=file:$RUN/frozen-snapshot.json GW_APP=http://localhost:9/api/v1/app-chain/ gw balance-exit 1 "${pair[0]}" submit 2>/dev/null)
  echo "$out" | jq -e '.refused | test("already exited")' >/dev/null 2>&1 && pass "second balance exit refused: $(echo "$out" | jq -r .refused)" || fail "second balance exit: $out"
  start_members a b c

  note "E7: drill 9: mass exit of every remaining USDM holder (measured)"
  local rest=(); for u in "${users[@]}"; do [[ " ${pair[*]} " == *" $u "* ]] || rest+=("$u"); done
  gw mass-exit 1 "${rest[@]}" > "$RUN/mass-exit.json" 2> "$RUN/mass-exit.err"
  note "    $(tail -40 "$RUN/mass-exit.json" | jq -c . 2>/dev/null | tail -1 | cut -c1-1500)"
  grep -q '"exited"' "$RUN/mass-exit.json" && pass "mass exit measured (RUN/mass-exit.json)" || fail "mass exit: $(tail -3 "$RUN/mass-exit.err")"

  note "E8: drill 1 completion: every other balance exits (ADA, lane); the vaults end with only floor and unattributed value"
  for u in user1 user2 user3 user4 user5 user6 user7 user8 user9; do
    out=$(gw balance-exit 0 "$u" submit 2>&1 | grep -v SLF4J)
    [ -n "$(submitted_tx "$out")" ] && pass "$u ADA exited" || note "    $u ADA: $(echo "$out" | tail -1 | cut -c1-200)"
  done
  for u in user1 user2 user3; do
    out=$(gw balance-exit OVX "$u" submit 2>&1 | grep -v SLF4J)
    [ -n "$(submitted_tx "$out")" ] && pass "$u lane OVX exited: $(submitted_tx "$out")" || note "    $u OVX: $(echo "$out" | tail -1 | cut -c1-200)"
  done
  stale_drill10
  stale_final
}

fee_topup() { # every account gets a pure-ADA output for its own exit fees (gw reads the L1 through L)
  local u; for u in "${users[@]}"; do fund "$L" "$(gw address "$u")" 20 >/dev/null; done
}

stale_drill10() {
  note "E9: drill 10: user11's ADA balance (120 accepted outputs of 1.5 ADA; the large outputs have left the vault)"
  note "    custody: $(custody_summary vault:0)"
  local out i
  out=$(gw balance-exit 0 user11 2>/dev/null | tail -1); note "    $(echo "$out" | cut -c1-300)"
  echo "$out" | jq -e '.refused | test("fragmented")' >/dev/null 2>&1 && pass "balance exit refused: custody too fragmented"     || fail "user11's balance exit was not refused as fragmented"
  for i in $(seq 1 30); do
    out=$(gw consolidate 0 thirdparty 30 submit 2>&1 | grep -v SLF4J)
    [ -n "$(submitted_tx "$out")" ] || { note "    consolidate stops: $(echo "$out" | tail -1 | cut -c1-200)"; break; }
    echo "$out" | grep '"consolidate"' >> "$RUN/consolidate-budgets.jsonl"
    note "    consolidate $i: $(echo "$out" | grep merged) in $(submitted_tx "$out"); custody $(custody_summary vault:0)"
    out=$(gw balance-exit 0 user11 2>/dev/null | tail -1)
    echo "$out" | jq -e '.refused | test("fragmented")' >/dev/null 2>&1 || break
  done
  out=$(gw balance-exit 0 user11 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2)"
  [ -n "$(submitted_tx "$out")" ] && pass "user11's ADA balance exited after consolidation: $(submitted_tx "$out")" || fail "user11 ADA exit"
  echo "$out" | grep '"balance-exit"' | head -1 >> "$RUN/balance-exit-budgets.jsonl"
}

no_unaccepted_credited() { # no deposit-shaped output left at the vaults except the refunded/uncredited ones
  [ "$(unaccepted vault:0)" = 0 ] && [ "$(unaccepted vault:1)" = 0 ] && [ "$(unaccepted open)" = 0 ]
}

stale_final() {
  note "F: final state"
  for v in vault:0 vault:1 open; do note "    $v custody: $(custody_summary $v)"; done
  local left=0 u v out
  for u in "${users[@]}"; do
    for v in 0 1; do
      out=$(gw balance-exit $v "$u" 2>/dev/null | jq -r '.refused // "BUILDABLE"' 2>/dev/null)
      case "$out" in *"already exited"*|*"held nothing"*|*"empty"*) ;; *) left=$((left + 1)); note "    $u vault $v: $out" ;; esac
    done
  done
  [ $left = 0 ] && pass "no account has an unexited balance in a dedicated vault" || fail "$left balances not exited"
  note "    claims: $(claims_json | jq -c 'group_by(.status) | map({status: .[0].status, n: length})')"
  [ "$(claims_json | jq '[.[] | select(.status == "RESERVED" and .kind == "USER_WITHDRAWAL")] | length')" = 0 ] \
    && pass "no user claim RESERVED" || note "    RESERVED claims remain (reserved above the frozen height are in exit leaves instead)"
}

# ------------------------------------------------------------------ KIND=censored: drills 2 and 11

drill_censored() {
  FAILS=(); : > "$EVIDENCE"
  note "ADR-059 M4a exit-mode drills, kind censored, chain $CHAIN ($(date -u +%FT%TZ))"
  note "Every operator's forced observer watches another policy (every operator censors); no node settles"
  local u out r tx
  for u in user1 user2 user3 user4; do gw register $u 2>/dev/null | jq -r .intentId; done > "$RUN/register.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/register.ids")" && pass "accounts registered" || fail "registration"
  for u in user1 user2 user3 user4; do gw deposit $u 1 20000000 2000000 2>/dev/null | tail -1; done > "$RUN/deposits.jsonl"
  until_true 180 deposit_is 1 "$(tail -1 "$RUN/deposits.jsonl" | jq -r .tx)" CREDITED && pass "deposits CREDITED" || fail "deposits"

  note "C1: user1 posts three forced withdrawals; none is ever recorded"
  : > "$RUN/requests.jsonl"
  for i in 1 2 3; do
    out=$(gw forced-withdraw user1 1 1000000 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | head -1)"
    echo "{\"requestId\":\"$(echo "$out" | head -1 | jq -r .requestId)\",\"tx\":\"$(submitted_tx "$out")\"}" >> "$RUN/requests.jsonl"
  done
  sleep 30; anchored_now
  for r in $(jq -r .requestId < "$RUN/requests.jsonl"); do
    gw forced-status "$r" 2>/dev/null | jq -e '.found == false' >/dev/null && pass "forced/$r absent at height $(committed_height)" || fail "request $r recorded"
  done
  tx=$(head -1 "$RUN/requests.jsonl" | jq -r .tx)
  local idx; idx=$(curl -s "$L/txs/$tx/utxos" | jq -r --arg p "$(grep '^inbox.policy-id=' "$GW_DIR/deploy.properties" | cut -d= -f2)" \
    '[.outputs[] | select([.amount[] | .unit | startswith($p)] | any)][0].output_index')
  echo "$tx#$idx" > "$RUN/censored-request"
  note "C2: drill 2: before the deadline trigger (b) is refused"
  refused "" enter-exit-mode censored "$tx#$idx" thirdparty
  note "    L1 time advances 24 h + 10 min (forcedDeadlineMs = 24 h); an app block then makes the leader anchor again"
  advance 87000
  gw register user5 2>/dev/null | jq -r .intentId > "$RUN/after.ids"
  until_true 120 receipt_applied "$(cat "$RUN/after.ids")"; anchored_now
  note "    anchor after the deadline: $(anchor_datum)"
  enter censored "$tx#$idx" || return
  note "C3: drill 11: the three requests are burned in one transaction with one summed refund"
  out=$(gw forced-burn "$(jq -r .requestId < "$RUN/requests.jsonl" | paste -sd, -)" user1 submit 2>&1 | grep -v SLF4J)
  note "$out"
  tx=$(submitted_tx "$out")
  if [ -n "$tx" ]; then
    pass "burn of 3 requests in $tx, refund $(echo "$out" | grep '"burned"' | jq -c '{requests, lockedLovelace, refund}')"
    note "    L1: $(l1_tx "$tx")"
  else fail "multi-burn: $(echo "$out" | tail -2)"; fi
  note "C4: the holders leave: accept-proved then balance exits"
  out=$(gw accept-proved 1 thirdparty submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2)"
  for u in user1 user2 user3 user4; do
    out=$(gw balance-exit 1 $u submit 2>&1 | grep -v SLF4J)
    [ -n "$(submitted_tx "$out")" ] && pass "$u balance exit $(submitted_tx "$out")" || note "    $u: $(echo "$out" | tail -1 | cut -c1-200)"
  done
  [ ${#FAILS[@]} -eq 0 ] && note "DRILL censored: PASS" || note "DRILL censored: FAIL (${FAILS[*]})"
}

# ------------------------------------------------------------------ KIND=paused: drills 3 and 6

domain_status() { api a info | jq -c '.domainStatus | del(.proof)' 2>/dev/null; }

drill_paused() {
  FAILS=(); : > "$EVIDENCE"
  note "ADR-059 M4a exit-mode drills, kind paused, chain $CHAIN ($(date -u +%FT%TZ))"
  local u out x r t1 t2 now target
  stop_node b; GW_B_RELAYS=false start_node b app; wait_ready $HTTP_B 120; wait_synced b 300
  for u in user1 user2 user3 user4; do gw register $u 2>/dev/null | jq -r .intentId; done > "$RUN/register.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/register.ids")" && pass "accounts registered" || fail "registration"
  for u in user1 user2 user3 user4; do gw deposit $u 1 20000000 2000000 2>/dev/null | tail -1; done > "$RUN/deposits.jsonl"
  until_true 300 no_unaccepted vault:1 && pass "deposits accepted" || fail "deposits"

  note "P1: an exit-only claim X (0.5 ADA vault lovelace, below min-queued-vault-lovelace: never batched)"
  gw withdraw user1 1 1000000 500000 2>/dev/null | jq -r .intentId > "$RUN/x.id"
  until_true 120 receipt_applied "$(cat "$RUN/x.id")"
  x=$(claims_json | jq -r '[.[] | select(.status == "RESERVED")] | last | .claimId'); echo "$x" > "$RUN/claim-x"
  note "    X: $(gw claim "$x" 2>/dev/null)"
  note "P2: drill 3 setup: an honest forced request R, processed by the ledger"
  out=$(gw forced-withdraw user2 1 1000000 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | head -1)"
  r=$(echo "$out" | head -1 | jq -r .requestId); local rtx; rtx=$(submitted_tx "$out")
  until_true 180 forced_found "$r" && pass "forced/$r recorded: $(gw forced-status "$r" 2>/dev/null | jq -c .record)" || fail "R not recorded"
  local idx; idx=$(curl -s "$L/txs/$rtx/utxos" | jq -r --arg p "$(grep '^inbox.policy-id=' "$GW_DIR/deploy.properties" | cut -d= -f2)" \
    '[.outputs[] | select([.amount[] | .unit | startswith($p)] | any)][0].output_index')

  note "P3: PAUSE (t1), RESUME, PAUSE again (t2): the toggle"
  gw gov-domain pause "$A/app-chain/" "$B/app-chain/" >> "$EVIDENCE" 2>&1
  until_true 120 paused_now && pass "PAUSED: $(domain_status)" || fail "pause"
  t1=$(domain_since)
  sleep 60
  gw gov-domain resume "$A/app-chain/" "$B/app-chain/" >> "$EVIDENCE" 2>&1
  until_true 120 active_now && pass "RESUMED: $(domain_status)" || fail "resume"
  sleep 120
  gw gov-domain pause "$A/app-chain/" "$B/app-chain/" >> "$EVIDENCE" 2>&1
  until_true 120 paused_now && pass "PAUSED again: $(domain_status)" || fail "second pause"
  t2=$(domain_since); anchored_now
  note "    t1=$t1 t2=$t2 (t2 - t1 = $(( (t2 - t1) / 1000 )) s); anchor $(anchor_datum)"
  note "P4: drill 6 toggle: L1 time inside [t1 + 72 h, t2 + 72 h): trigger (c) is refused (the pause restarted at t2)"
  target=$(( t1 + 259200000 + (t2 - t1) / 2 + 30000 ))
  advance $(( (target - $(l1_time_ms)) / 1000 ))
  refused "" enter-exit-mode paused thirdparty
  note "P5: past t2 + 72 h and X's maximum age (reservedAtMs + 6 h + 72 h)"
  local xa; xa=$(gw claim "$x" 2>/dev/null | jq -r .reservedAtMs)
  target=$(( (t2 > xa + 21600000 ? t2 : xa + 21600000) + 259200000 + 180000 ))
  advance $(( (target - $(l1_time_ms)) / 1000 ))
  gw register user5 2>/dev/null >/dev/null; sleep 20; anchored_now; note "    anchor: $(anchor_datum)"
  note "    the user's Exit of X proves the PAUSED status leaf, ignored at maximum age"
  out=$(gw exit-claim "$x" user1 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -3)"
  [ -n "$(submitted_tx "$out")" ] && pass "X paid by the user's Exit in NORMAL while PAUSED: $(submitted_tx "$out")" || fail "exit-claim X"
  note "P6: drill 3: the processed request cannot trigger exit mode (deadline long past, anchor fresh)"
  refused "" enter-exit-mode censored "$rtx#$idx" thirdparty
  note "P7: trigger (c)"
  enter paused
  [ ${#FAILS[@]} -eq 0 ] && note "DRILL paused: PASS" || note "DRILL paused: FAIL (${FAILS[*]})"
}

forced_found() { gw forced-status "$1" 2>/dev/null | jq -e '.found == true' >/dev/null; }
paused_now() { api a info | jq -e '.domainStatus.status == "PAUSED"' >/dev/null; }
active_now() { api a info | jq -e '.domainStatus.status == "ACTIVE"' >/dev/null; }
domain_since() { api a info | jq -r '.domainStatus.sinceMs // 0'; }

case "${1:-}" in
  start)
    if [ -f "$RUN/deployed" ]; then
      running l || { start_node l l1only; wait_ready $HTTP_L 120 || exit 1; }
      kind_services
      for n in a b c; do running $n || start_node $n app; done
      for n in a b c; do wait_ready "$(http_port $n)" 120 || exit 1; done
    else
      deploy || exit 1
    fi
    ;;
  drill) "drill_$KIND" ;;
  eval) shift; eval "$*" ;;
  step) # <function>: one stage of a drill (stale_prepare, stale_freeze, stale_exits, stale_final), evidence appended
    FAILS=(); users=(); for i in $(seq 1 $((GW_USERS - 1))); do users+=("user$i"); done; stranger=user$GW_USERS
    "$2"; [ ${#FAILS[@]} -eq 0 ] && note "STEP $2: PASS" || note "STEP $2: FAIL (${FAILS[*]})" ;;
  stop) for n in a b c l; do stop_node $n; done; kind_stop ;;
  restart-l1) stop_node l; start_node l l1only; wait_ready $HTTP_L 120 ;;
  status)
    echo "L1 slot $(l1_slot), L1 time $(l1_time_ms) ms, wall $(( $(date +%s) * 1000 )) ms; mode $(gw exit-mode 2>/dev/null)"
    for n in a b c; do
      if ! running $n; then echo "node $n: stopped"; continue; fi
      echo "node $n: L1 $(l1tip $n) app $(curl -s "http://localhost:$(http_port $n)/api/v1/app-chain/status" \
        | jq -c '{height: .tipHeight, anchor: (.anchor // {} | {lastAnchoredHeight, lastError})}')"
    done
    ;;
  *) sed -n '2,27p' "$0"; exit 2 ;;
esac
