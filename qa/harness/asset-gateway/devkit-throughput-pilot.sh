#!/bin/bash
# The DevKit throughput pilot of the asset-payments chain (ADR-059 M4a data availability; QA only, every key is a
# fixed public devnet key). A three-member standalone payments chain on Yaci DevKit's L1 with the dedicated ADA and
# USDM vaults, in one of two configurations:
#   CONFIG=retention   data-availability member-retention, no publication     HTTP 7570-7572, N2N 13870-13872
#   CONFIG=published   published, file stores a and b, min-retrievable 2, K=1000  HTTP 7575-7577, N2N 13875-13877
# Both keep receipts 365 days. A proposes and anchors (script anchoring v2, every block), C owns settlement, B relays
# exits; threshold 2 of 3. Results are in DEVKIT_THROUGHPUT_PILOT.md.
#
#   CONFIG=<retention|published> DIST=<unpacked yano-x-jvm> RUN=<state dir> [GW=<launcher>] devkit-throughput-pilot.sh <cmd>
#
# Commands:
#   start            deploy on the first start (L1 sync, funding, scripts, bootstraps), restart later
#   prepare          register user1..user6 and LOAD_ACCOUNTS load accounts, deposit user1's float, fund the load
#                    accounts with ledger transfers
#   ramp <rate>...   a STEP_S-second load step at each offered rate (payments/s), 100 senders by default
#   sustain <rate>   a SUSTAIN_S-second run at one offered rate
#   deposits         DEPOSIT_ROUNDS rounds of five L1 deposits (ADA, then USDM), each followed to its ledger record
#   withdrawals      WITHDRAWALS withdrawals (ADA and USDM alternately, WITHDRAW_SPACING_MS apart), each followed
#                    through reservation, Settle on L1 and PAID
#   pubstats         (published) change-set and checkpoint sizes from the stores, and the publication log lines
#   sample-start | sample-stop   the resource sampler (CPU, RSS, heap, disk of every node, every 10 s)
#   status | stop | reset
# Environment (defaults in brackets): SENDERS [100], RECIPIENTS [1000], LOAD_ACCOUNTS [max(SENDERS, RECIPIENTS)],
# STEP_S [90], SUSTAIN_S [360], SAMPLE_PER_S [5] (receipts followed per second), PILOT_OUT [RUN/pilot] (results),
# DEVKIT_* as in devkit-demo.sh.
set -u
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
: "${DIST:?DIST must be an unpacked yano-x-jvm distribution}" "${RUN:?RUN must be a state directory}"
: "${CONFIG:?CONFIG must be retention or published}"
mkdir -p "$RUN"
RUN=$(cd "$RUN" && pwd)
export JAR=$DIST/yano.jar
case $CONFIG in
  retention) BASE=7570; N2N=13870; SALT=71; export GW_DA_MODE=member-retention ;;
  published) BASE=7575; N2N=13875; SALT=72; export GW_DA_MODE=published GW_DA_K=${GW_DA_K:-1000}
             export GW_PUB_STORES=${GW_PUB_STORES:-a=file:$RUN/stores/a,b=file:$RUN/stores/b}
             export GW_PUB_MIN_RETRIEVABLE=${GW_PUB_MIN_RETRIEVABLE:-2}
             export GW_PUBLICATION_STORES=${GW_PUBLICATION_STORES:-file:$RUN/stores/a,file:$RUN/stores/b} ;;
  *) echo "CONFIG must be retention or published" >&2; exit 2 ;;
esac
export GW_RECEIPTS_RETENTION=${GW_RECEIPTS_RETENTION:-365}
export HTTP_A=$BASE HTTP_B=$((BASE + 1)) HTTP_C=$((BASE + 2)) N2N_A=$N2N N2N_B=$((N2N + 1)) N2N_C=$((N2N + 2))
CHAIN=${CHAIN:-tp-$CONFIG-1}
export GW_KEYSET=${GW_KEYSET:-0} GW_SEED_SALT=${GW_SEED_SALT:-$SALT}
DEVKIT_CONTAINER=${DEVKIT_CONTAINER:-node1-yaci-cli-1}
DEVKIT_HOST=${DEVKIT_HOST:-localhost}
DEVKIT_PORT=${DEVKIT_PORT:-3001}
DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
export DEVKIT_STORE=${DEVKIT_STORE:-http://localhost:8080/api/v1}
export GW_INDEXER=${GW_INDEXER:-$DEVKIT_STORE/}
GW=${GW:-$RUN/tool/gw}
CHAIN_GENESIS=${CHAIN_GENESIS:-0a04d7419f326ef4da40938bfe817404f4525fbbdd2611c01f78e99b5e4182a8}
export SLOT_MS=1000 ANCHOR_VALIDITY_SLOTS=120 ANCHOR_EVERY=${ANCHOR_EVERY:-1} ANCHOR_MAX_MIN=${ANCHOR_MAX_MIN:-2}
SENDERS=${SENDERS:-100}
RECIPIENTS=${RECIPIENTS:-1000}
LOAD_ACCOUNTS=${LOAD_ACCOUNTS:-$(( SENDERS > RECIPIENTS ? SENDERS : RECIPIENTS ))}
STEP_S=${STEP_S:-90}
SUSTAIN_S=${SUSTAIN_S:-360}
SAMPLE_PER_S=${SAMPLE_PER_S:-5}
OUT=${PILOT_OUT:-$RUN/pilot}
mkdir -p "$OUT"

if [ "${1:-}" = reset ]; then
  for n in a b c; do pid=$(cat "$RUN/node-$n.pid" 2>/dev/null) && kill "$pid" 2>/dev/null; done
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

# This deployment's own member and anchor keys (GW_SEED_SALT), so it shares no key or wallet with another deployment.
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

deploy() {
  assert_ports_free $HTTP_A $N2N_A $HTTP_B $N2N_B $HTTP_C $N2N_C || exit 2
  curl -sf "$DEVKIT_STORE/blocks/latest" >/dev/null || { echo "DevKit's indexer at $DEVKIT_STORE does not answer" >&2; exit 2; }
  if [ ! -f "$RUN/phase0-done" ]; then
    log "deploy $CONFIG on DevKit: chain $CHAIN, seed salt $GW_SEED_SALT, slot zero at $(cat "$RUN/genesis-time-ms") ms"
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
    for w in c:ownerfee b:relayfee; do
      kh=$(gw wallets | awk -v w="${w#*:}" '$1 == w { print substr($3, 9, 8) }')
      echo 0 > "$GW_DIR/node-${w%%:*}-pending-ttl.$CHAIN.$kh"
    done
    gw mint-token 1000000000000 || exit 1
    gw send-token 10000000000 user1 user2 user3 user4 user5 user6 || exit 1
    for n in a b c; do stop_node $n; done
    touch "$RUN/phase0-done"
  fi
  log "phase 1: the payments chain on A, B and C ($GW_DA_MODE)"
  mkdir -p "$RUN/stores/a" "$RUN/stores/b"
  start_node a app; wait_ready $HTTP_A 120 || exit 1
  sleep 2; start_node b app; start_node c app
  wait_ready $HTTP_B 120 || exit 1; wait_ready $HTTP_C 120 || exit 1
  for n in a b c; do wait_synced $n 300 || exit 1; done
  GEN=$(curl -s "$A/app-chain/state/identity" | jq -r .genesisId)
  [ "$GEN" = "$CHAIN_GENESIS" ] || { echo "effective state genesis id $GEN, not $CHAIN_GENESIS" >&2; exit 1; }
  BS=$(curl -s -H "X-API-Key: $APIKEY" -X POST "$A/app-chain/admin/anchor/bootstrap"); log "anchor bootstrap: $BS"
  for i in $(seq 1 60); do grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" && break; sleep 2; done
  grep -q 'Script-anchor bootstrap CONFIRMED on L1' "$RUN/node-a.log" || { echo "anchor bootstrap not confirmed" >&2; exit 1; }
  for c in "boot-shards 0" "boot-shards 1" "boot-exit" "floor-topup 0 2000000" "floor-topup 1 2000000"; do
    # shellcheck disable=SC2086
    gw $c || exit 1
  done
  touch "$RUN/deployed"
  log "deployed; deployment record $GW_DIR/deploy.properties"
}

# ------------------------------------------------------------------ measurements

app_height() { curl -s "http://localhost:$HTTP_A/api/v1/app-chain/status" | jq -r '.tipHeight // 0'; }

wait_receipt() { # <intentId> [timeout_s]: until the receipt is indexed on A
  local i; for i in $(seq 1 $(( ${2:-120} * 2 ))); do
    gw receipt "$1" 2>/dev/null | jq -e '.proofValid == true' >/dev/null && return 0; sleep 0.5
  done; return 1
}

step_done() { [ -f "$OUT/.prepared-$1" ]; }
prepare() { # each step once (a marker per step), so a failed prepare resumes
  if ! step_done users; then
    log "prepare: register user1..user6"
    for u in 1 2 3 4 5 6; do gw register user$u >> "$OUT/intents.jsonl"; done
    wait_receipt "$(tail -1 "$OUT/intents.jsonl" | jq -r .intentId)" || { echo "registration not final" >&2; exit 1; }
    touch "$OUT/.prepared-users"
  fi
  if ! step_done float-ada; then
    log "prepare: user1 deposits the ADA float (200 ADA)"
    gw tp deposits "$OUT/float-deposits.jsonl" user1:0:200000000 >/dev/null || exit 1
    touch "$OUT/.prepared-float-ada"
  fi
  if ! step_done float-usdm; then
    log "prepare: user1 deposits the USDM float (9,000 USDM)"
    gw tp deposits "$OUT/float-deposits.jsonl" user1:1:9000000000 >/dev/null || exit 1
    touch "$OUT/.prepared-float-usdm"
  fi
  if ! step_done accounts; then
    log "prepare: register $LOAD_ACCOUNTS load accounts"
    gw tp register 0 "$LOAD_ACCOUNTS" 200 | tee -a "$OUT/prepare.jsonl" | jq -c '{submitted, acceptedHttp, httpStatuses}'
    sleep 10
    touch "$OUT/.prepared-accounts"
  fi
  if ! step_done fund; then
    log "prepare: fund the $SENDERS senders (0.5 ADA and 50 USDM each, from user1)"
    gw tp fund user1 0 "$SENDERS" 500000 50000000 200 | tee -a "$OUT/prepare.jsonl" \
      | jq -c '{submitted, acceptedHttp, httpStatuses}'
    sleep 15
    touch "$OUT/.prepared-fund"
  fi
  gw balance user1 0; gw balance user1 1
}

sample_every() { awk -v r="$1" -v s="$SAMPLE_PER_S" 'BEGIN { e = int(r / s); print (e < 1 ? 1 : e) }'; }

load_step() { # <rate> <seconds> <label>
  local rate=$1 secs=$2 label=$3 h0 h1
  h0=$(app_height)
  log "load $label: $rate/s for $secs s, $SENDERS senders, $RECIPIENTS recipients (app height $h0)"
  gw tp load "$secs" "$rate" "$SENDERS" "$RECIPIENTS" "$(sample_every "$rate")" "$OUT/samples-$label.jsonl" "$label" \
    > "$OUT/load-$label.json"
  sleep 5; h1=$(app_height)
  gw tp blocks "$h0" "$h1" "$OUT/blocks-$label.jsonl"
  summarize "$label"
}

summarize() { # <label>: one line of steps.jsonl from the run's summary and the blocks it spanned
  python3 - "$OUT/load-$1.json" "$OUT/blocks-$1.jsonl" <<'PY' | tee -a "$OUT/steps.jsonl"
import json, sys
run = json.load(open(sys.argv[1]))
blocks = [json.loads(l) for l in open(sys.argv[2]) if l.strip()]
def ts(b):
    for k in ("timestampMs", "timestamp", "time"):
        if k in b: return int(b[k])
    return 0
def count(b):
    for k in ("messageCount", "messages", "txCount"):
        if k in b: return b[k] if isinstance(b[k], int) else len(b[k])
    return 0
start, end = run["startMs"], run["submitEndMs"]
inside = [b for b in blocks if start <= ts(b) <= end]
msgs = sum(count(b) for b in inside)
span = (max(ts(b) for b in inside) - min(ts(b) for b in inside)) / 1000 if len(inside) > 1 else 0
alls = sum(count(b) for b in blocks)
out = {"label": run["label"], "targetRate": run["targetRate"], "offeredPerS": round(run["offeredPerS"], 1),
       "httpAccepted": run["acceptedHttp"], "submitted": run["submitted"], "httpStatuses": run["httpStatuses"],
       "finalizedInWindowPerS": round(msgs / ((end - start) / 1000), 1), "blocksInWindow": len(inside),
       "blockIntervalMs": round(1000 * span / max(1, len(inside) - 1)), "maxBlockMessages": max([count(b) for b in blocks] or [0]),
       "messagesAllBlocks": alls, "submitToFinalMs": run["submitToFinalMs"], "postMs": run["postMs"],
       "sampleOutcomes": run["sampleOutcomes"], "generatorBackpressure": run["generatorBackpressure"],
       "receiptRecordBytes": run["receiptRecordBytes"]}
print(json.dumps(out))
PY
}

pubstats() { # change sets and checkpoints in store a, and the publication log lines of every node
  gw tp pubstats "$RUN/stores/a" > "$OUT/pubstats.jsonl"
  grep -h 'published and read back from' "$RUN/node-a.log" > "$OUT/pub-leader.log"
  for n in b c; do grep -h 'own change set .* read back from' "$RUN/node-$n.log" > "$OUT/pub-member-$n.log"; done
  grep -h 'checkpoint at height .* exported' "$RUN"/node-?.log > "$OUT/pub-checkpoints.log"
  grep -h 'checkpoint at height .* attested' "$RUN"/node-?.log >> "$OUT/pub-checkpoints.log"
  grep -h 'Script-anchor tx submitted\|Script-anchor co-sign round started' "$RUN/node-a.log" > "$OUT/anchor-a.log"
  wc -l "$OUT"/pub-*.log "$OUT/anchor-a.log"
}

sampler() { # every 10 s: per node pid, CPU %, cumulative CPU, RSS, heap used, app-chain disk
  while true; do
    local t; t=$(date +%s)
    for n in a b c; do
      local pid; pid=$(cat "$RUN/node-$n.pid" 2>/dev/null) || continue
      kill -0 "$pid" 2>/dev/null || continue
      local ps heap disk h
      ps=$(ps -o %cpu=,time=,rss= -p "$pid" | awk '{print $1"\t"$2"\t"$3}')
      heap=$(jcmd "$pid" GC.heap_info 2>/dev/null | awk '/garbage-first heap|total/ { for (i=1;i<=NF;i++) if ($i == "used") { print $(i+1); exit } }')
      disk=$(du -sk "$RUN/$n/appchain" 2>/dev/null | cut -f1)
      h=$(curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" | jq -r '.tipHeight // ""')
      printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$t" "$n" "$ps" "$heap" "$disk" "$h" >> "$OUT/resources.tsv"
    done
    pgrep -f 'GatewayDevnet tp load' | while read -r g; do
      printf '%s\tgen\t%s\n' "$t" "$(ps -o %cpu=,time=,rss= -p "$g" | awk '{print $1"\t"$2"\t"$3}')" >> "$OUT/resources.tsv"
    done
    sleep 10
  done
}

case "${1:-}" in
  start)
    if [ -f "$RUN/deployed" ]; then
      for n in a b c; do running $n && { echo "node $n is already running"; continue; }; start_node $n app; done
      for n in a b c; do wait_ready "$(http_port $n)" 120 || exit 1; done
      for n in a b c; do wait_synced $n 600 || exit 1; done
    else
      deploy || exit 1
    fi
    ;;
  prepare) prepare ;;
  ramp) shift; for r in "$@"; do load_step "$r" "$STEP_S" "ramp-$r"; sleep 20; done ;;
  sustain) load_step "$2" "$SUSTAIN_S" "sustain-$2" ;;
  summarize) summarize "$2" ;;
  deposits)
    for i in $(seq 1 "${DEPOSIT_ROUNDS:-2}"); do
      gw tp deposits "$OUT/deposits.jsonl" user2:0:20000000 user3:0:20000000 user4:0:20000000 user5:0:20000000 \
        user6:0:20000000 | jq -c '{user, vault, l1BlockToCreditedMs, l1SeenToCreditedMs, status}'
      gw tp deposits "$OUT/deposits.jsonl" user2:1:10000000 user3:1:10000000 user4:1:10000000 user5:1:10000000 \
        user6:1:10000000 | jq -c '{user, vault, l1BlockToCreditedMs, l1SeenToCreditedMs, status}'
    done
    ;;
  withdrawals)
    specs=(); for i in $(seq 0 $(( ${WITHDRAWALS:-10} - 1 ))); do
      u=user$(( 2 + i % 5 )); if [ $(( i % 2 )) = 0 ]; then specs+=("$u:0:3000000:0"); else specs+=("$u:1:1000000:1500000"); fi
    done
    gw tp withdrawals "$OUT/withdrawals${WD_LABEL:+-$WD_LABEL}.jsonl" "${WITHDRAW_SPACING_MS:-15000}" "${specs[@]}" \
      | jq -c '{user, vault, status, reservedToSettleMs, settleToPaidSeenMs, reservedToPaidSeenMs, submitToPaidSeenMs}'
    ;;
  pubstats) pubstats ;;
  sample-start)
    [ -f "$OUT/sampler.pid" ] && kill -0 "$(cat "$OUT/sampler.pid")" 2>/dev/null && { echo "sampler running"; exit 0; }
    sampler > /dev/null 2>&1 &
    echo $! > "$OUT/sampler.pid"; echo "sampler pid $!"
    ;;
  sample-stop) kill "$(cat "$OUT/sampler.pid")" 2>/dev/null; rm -f "$OUT/sampler.pid" ;;
  stop) for n in a b c; do stop_node $n; done ;;
  status)
    echo "DevKit slot $(devkit_slot)"
    for n in a b c; do
      running $n || { echo "node $n: stopped"; continue; }
      echo "node $n: L1 $(l1tip $n) app $(curl -s "http://localhost:$(http_port $n)/api/v1/app-chain/status" \
        | jq -c '{height: .tipHeight, anchor: (.anchor // {} | {lastAnchoredHeight, lastError, publication})}')"
    done
    ;;
  *) sed -n '2,30p' "$0"; exit 2 ;;
esac
