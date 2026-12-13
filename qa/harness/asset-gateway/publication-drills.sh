#!/bin/bash
# ADR-059 M4a data-availability drills (criteria 12, 15, 16; QA only; every key is a fixed public devnet key).
# Sourced by devkit-exit-mode-demo.sh for KIND=published and KIND=retention; see DEVKIT_PUBLICATION_DEMO.md.
#
#   published  data-availability.mode=published, K = 1000, stores a and b (file, $RUN/stores/a|b) and k (IPFS: a
#              local offline Kubo, KUBO=<binary>, API :7590, gateway :7591), min-retrievable 2. HTTP L/A/B/C
#              7570-7573, N2N 13870-13873, L1 metadata proxy :7580.
#   retention  data-availability.mode=member-retention, receipts.retention=365. HTTP 7575-7578, N2N 13875-13878, L1
#              metadata proxy :7581.
#
# A Yano node's REST API serves neither txs/{h}/cbor nor txs/{h}/metadata/cbor, so the label-7015 pointers are read
# through `gw l1-proxy`, which forwards to L and answers txs/{h}/metadata/cbor from the block, fetched from L over
# node-to-node (GW_INDEXER and the exit app's --l1 point at it).

case $KIND in
  published)
    PROXY_PORT=${PROXY_PORT:-7580}
    KUBO_API=${KUBO_API:-7590}; KUBO_GW=${KUBO_GW:-7591}
    export GW_DA_MODE=published GW_DA_K=${GW_DA_K:-1000}
    export GW_PUB_STORES=${GW_PUB_STORES:-a=file:$RUN/stores/a,b=file:$RUN/stores/b,k=ipfs:http://127.0.0.1:$KUBO_API|http://127.0.0.1:$KUBO_GW/;independent=true}
    export GW_PUB_MIN_RETRIEVABLE=${GW_PUB_MIN_RETRIEVABLE:-2}
    export GW_PUBLICATION_STORES=${GW_PUBLICATION_STORES:-file:$RUN/stores/a,file:$RUN/stores/b}
    ;;
  retention)
    PROXY_PORT=${PROXY_PORT:-7581}
    export GW_DA_MODE=member-retention GW_RECEIPTS_RETENTION=${GW_RECEIPTS_RETENTION:-365}
    ;;
esac
export GW_INDEXER=http://127.0.0.1:$PROXY_PORT/api/v1/
KUBO=${KUBO:-/Applications/IPFS Desktop.app/Contents/Resources/app.asar.unpacked/node_modules/go-ipfs/go-ipfs/ipfs}
mkdir -p "$RUN/stores/a" "$RUN/stores/b"

# App blocks every 250 ms, so the K = 1000 checkpoints come within minutes of steady traffic.
kind_app_args() {
  echo "-Dyano.app-chain.block.interval-ms=${BLOCK_MS:-250}"
  echo "${EXTRA_APP_ARGS:-}" | tr ' ' '\n' | grep -v '^$'
}

# GW_COMPOSITE=<component id>: the payments ledger as a component of a declarative composite (ADR-066), compiled by
# the distribution's CLI right after derive, as devkit-composite-demo.sh does; the data-availability settings become
# the component's committed configuration.
kind_after_derive() {
  [ -n "${GW_COMPOSITE:-}" ] || return 0
  gw composite-doc "$RUN/composite.yaml" "$RUN/composite-context.json" || return 1
  (cd "$DIST" && ./yano.sh appchain bindings compile "$RUN/composite.yaml" --plugins-directory "$DIST/plugins" \
    --context "$RUN/composite-context.json") > "$GW_DIR/composite.ir.tmp" 2> "$RUN/composite-compile.log" \
    || { cat "$RUN/composite-compile.log" >&2; return 1; }
  grep -Eo '^[0-9a-f]{64,}$' "$GW_DIR/composite.ir.tmp" | tail -1 > "$GW_DIR/composite.ir"
  rm -f "$GW_DIR/composite.ir.tmp"
  [ -s "$GW_DIR/composite.ir" ] || { echo "the compiler printed no IR (see $RUN/composite-compile.log)" >&2; return 1; }
  log "compiled the composite: component $GW_COMPOSITE, $(wc -c < "$GW_DIR/composite.ir") hex characters of binding IR"
}

# L1 time advances ADVANCE_S seconds (the NORMAL-mode exits need the 6 h exit delay behind them).
pub_advance() {
  note "L1 time advances ${ADVANCE_S:?} s"
  advance "$ADVANCE_S"
  until_true 300 anchor_fresh && note "    anchor after the advance: $(anchor_view a)"
}

kind_services() {
  if ! { pid=$(cat "$RUN/proxy.pid" 2>/dev/null) && kill -0 "$pid" 2>/dev/null; }; then
    "$GW" l1-proxy "$PROXY_PORT" "http://localhost:$HTTP_L/api/v1/" "localhost:$N2N_L" >> "$RUN/proxy.log" 2>&1 &
    echo $! > "$RUN/proxy.pid"; log "L1 metadata proxy on :$PROXY_PORT (pid $!)"
  fi
  [ "$KIND" = published ] && kubo_start
  return 0
}

kind_stop() {
  local pid
  pid=$(cat "$RUN/proxy.pid" 2>/dev/null) && kill "$pid" 2>/dev/null
  [ "$KIND" = published ] && kubo_stop
  return 0
}

kubo() { IPFS_PATH=$RUN/kubo "$KUBO" "$@"; }

kubo_start() { # a fresh offline Kubo repository of this run only; never the user's IPFS Desktop repository
  [ -n "${KUBO_EXTERNAL:-}" ] && return 0 # a Kubo this harness did not start (the network gate's container)
  kubo_pid >/dev/null && return 0
  if [ ! -f "$RUN/kubo/config" ]; then
    kubo init --profile=test --empty-repo >/dev/null || return 1
    kubo config Addresses.API "/ip4/127.0.0.1/tcp/$KUBO_API" && kubo config Addresses.Gateway "/ip4/127.0.0.1/tcp/$KUBO_GW"
  fi
  IPFS_PATH=$RUN/kubo "$KUBO" daemon --offline >> "$RUN/kubo.log" 2>&1 &
  for _ in $(seq 1 30); do curl -s -X POST "http://127.0.0.1:$KUBO_API/api/v0/version" >/dev/null && break; sleep 1; done
  log "Kubo $(kubo version 2>/dev/null) offline: API :$KUBO_API gateway :$KUBO_GW (pid $(kubo_pid))"
}

kubo_pid() { # the daemon listening on this run's API port (ours only: the port is this run's)
  lsof -nP -iTCP:"$KUBO_API" -sTCP:LISTEN -t 2>/dev/null | head -1 | grep .
}

kubo_stop() {
  [ -n "${KUBO_EXTERNAL:-}" ] && return 0 # never signal a process this harness did not start
  local pid; pid=$(kubo_pid) || return 0
  kill "$pid" 2>/dev/null; for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
  log "Kubo stopped ($pid)"
}

# ------------------------------------------------------------------ shared helpers

pubst() { # <node>: that node's anchor.publication status
  curl -s "http://localhost:$(http_port "$1")/api/v1/app-chain/status" | jq -c '.anchor.publication // {}'
}

anchor_view() { # <node>: height, anchor, root age
  curl -s "http://localhost:$(http_port "$1")/api/v1/app-chain/status" | jq -c '{tip: .tipHeight,
    anchored: .anchor.lastAnchoredHeight, count: .anchor.anchoredCount, lastRootAdvanceL1Ms: .anchor.lastRootAdvanceL1Ms,
    rootAgeMs: .anchor.rootAgeMs, pausedWhileActive: .anchor.anchoredPausedWhileCommittedActive}'
}

trust_da() { api "$1" info | jq -c '.trust.dataAvailability'; }

store_objects() { # <dir>: change sets, manifests and parts in a file store
  echo "cs=$(find "$1" -path '*/cs/*' -name '*.ysnap' 2>/dev/null | wc -l | tr -d ' ')" \
    "manifests=$(find "$1" -name 'manifest.ysnap' 2>/dev/null | wc -l | tr -d ' ')" \
    "parts=$(find "$1" -name 'part-*.ysnap' 2>/dev/null | wc -l | tr -d ' ')"
}

pubgw() { GW_PUBLICATION_STORES=${PUB_READ:-$GW_PUBLICATION_STORES} gw publication "$@"; }

# ------------------------------------------------------------------ KIND=published: criterion 12, F1-F5, cleanup

# P1: accounts, deposits, a PAID claim and a RESERVED one (0.5 ADA of vault lovelace: never batched).
pub_prepare() {
  note "P1: register ${#users[@]} accounts; deposits; one claim PAID, one left RESERVED"
  for u in "${users[@]}"; do gw register "$u" 2>/dev/null | jq -r .intentId; done > "$RUN/register.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/register.ids")" && pass "accounts registered" || fail "registration"
  for u in user1 user2 user3 user4 user5 user6; do
    gw deposit $u 1 20000000 2000000 2>/dev/null | tail -1; done > "$RUN/deposits-usdm.jsonl"
  for u in user1 user2 user3; do gw deposit $u 0 30000000 2>/dev/null | tail -1; done > "$RUN/deposits-ada.jsonl"
  until_true 600 no_unaccepted vault:1 && until_true 300 no_unaccepted vault:0 \
    && pass "deposits accepted: vault:0 $(custody_summary vault:0) vault:1 $(custody_summary vault:1)" || fail "deposits"
  gw withdraw user1 1 3000000 1500000 2>/dev/null | jq -r .intentId > "$RUN/paid.id"
  until_true 120 receipt_applied "$(cat "$RUN/paid.id")"
  claims_json | jq -r '[.[] | select(.status == "RESERVED")] | last | .claimId' > "$RUN/claim-paid"
  gw withdraw user2 1 1000000 500000 2>/dev/null | jq -r .intentId > "$RUN/reserved.id"
  until_true 120 receipt_applied "$(cat "$RUN/reserved.id")"
  claims_json | jq -r --arg p "$(cat "$RUN/claim-paid")" '[.[] | select(.status == "RESERVED" and .claimId != $p)] | last | .claimId' \
    > "$RUN/claim-reserved"
  until_true 600 claim_is "$(cat "$RUN/claim-paid")" PAID && pass "claim $(cat "$RUN/claim-paid") PAID: $(gw claim "$(cat "$RUN/claim-paid")" 2>/dev/null | jq -c '{status, resolvedTx}')" \
    || fail "claim not PAID: $(gw claim "$(cat "$RUN/claim-paid")" 2>/dev/null)"
  note "    claim left RESERVED (never batched): $(gw claim "$(cat "$RUN/claim-reserved")" 2>/dev/null | jq -c '{claimId, status, vaultLovelace}')"
}

claim_is() { gw claim "$1" 2>/dev/null | jq -e --arg s "$2" '.status == $s' >/dev/null; }

# P2: traffic past two checkpoint boundaries (K = 1000): transfers every 250 ms, one block each.
pub_traffic() { # [target height, default TRAFFIC_TO or 2 K + 200]
  local want=${1:-${TRAFFIC_TO:-$(( 2 * GW_DA_K + 200 ))}} h
  note "P2: transfers until the committed height passes $want (checkpoint boundaries every K = $GW_DA_K)"
  while h=$(committed_height); [ "$h" -lt "$want" ]; do
    # Two paced streams: one block each per 250 ms block interval at most, so the height climbs about twice as fast.
    gw transfer-many user1 user2 1 1 200 250 >/dev/null 2>&1 &
    gw transfer-many user3 user4 1 1 $(( (want - h) < 400 ? (want - h) + 20 : 400 )) 250 2>/dev/null | tail -1 >> "$RUN/traffic.jsonl"
    wait
    note "    height $(committed_height), anchor $(anchor_view a)"
  done
  pass "committed height $(committed_height)"
}

# ------------------------------------------------------------------ KIND=retention: criteria 15 and 16

EXPORT_JS=${EXPORT_JS:-$(dirname "$GW")/export.mjs}

key_hash() { gw wallets 2>/dev/null | awk -v w="$1" '$1 == w { sub("keyhash=", "", $3); print $3 }'; }

wallet_export() { # <user> <file> [node]: the payments client's proof saving for that wallet, against a node
  node "$EXPORT_JS" "http://localhost:$(http_port "${3:-a}")/api/v1" "$CHAIN" "$L/" "$(gw account-id "$1")" \
    "$(key_hash "$1")" "$2"
}

# R1: accounts and deposits; a payment whose receipt is proved under the L1 anchor (criterion 16, first half).
ret_prepare() {
  note "R1: register ${#users[@]} accounts ($stranger stays unregistered); USDM deposits by user1 and user3; ADA by user3"
  for u in "${users[@]}"; do gw register "$u" 2>/dev/null | jq -r .intentId; done > "$RUN/register.ids"
  until_true 120 receipt_applied "$(tail -1 "$RUN/register.ids")" && pass "accounts registered" || fail "registration"
  gw deposit user1 1 10000000 2000000 2>/dev/null | tail -1 > "$RUN/deposit-user1.json"
  gw deposit user3 1 10000000 2000000 2>/dev/null | tail -1 > "$RUN/deposit-user3.json"
  gw deposit user3 0 30000000 2>/dev/null | tail -1 > "$RUN/deposit-user3-ada.json"
  until_true 600 no_unaccepted vault:1 && until_true 300 no_unaccepted vault:0 \
    && pass "deposits accepted: vault:1 $(custody_summary vault:1) vault:0 $(custody_summary vault:0)" || fail "deposits"
  note "R2: criterion 16: a payment's receipt, proved under the L1-anchored root"
  gw transfer user3 user4 1 1000000 2>/dev/null | jq -r .intentId > "$RUN/payment.id"
  until_true 120 receipt_applied "$(cat "$RUN/payment.id")"; anchored_now
  local r; r=$(gwn a receipt "$(cat "$RUN/payment.id")" 2>/dev/null); echo "$r" > "$RUN/payment-receipt.json"
  note "    $(echo "$r" | jq -c '{verified, proofValid, rootL1Matched, outcome, height, anchoredHeight, anchorTx}' 2>/dev/null)"
  echo "$r" | jq -e '.proofValid == true and .rootL1Matched == true' >/dev/null \
    && pass "receipt of $(cat "$RUN/payment.id"): proofValid and rootL1Matched" || fail "receipt not L1-matched: $(echo "$r" | cut -c1-400)"
}

# R3-R6: criterion 15. user2's deposit stays CREDITED but unaccepted (the owner C is stopped) and user2 and user3 pay
# user1, so user1's balance exceeds the accepted custody: user1's BalanceExit needs user2's output accepted by proof
# first. user1 saves its proofs with the payments client's own code; then every operator stops and exit mode starts.
ret_exit() {
  note "R3: owner C stops; user2's deposit stays CREDITED (unaccepted); user2 and user3 pay user1; $stranger's deposit is UNCREDITED"
  stop_node c
  gw deposit user2 1 10000000 2000000 2>/dev/null | tail -1 > "$RUN/deposit-user2.json"
  gw deposit "$stranger" 1 2500000 2000000 2>/dev/null | tail -1 > "$RUN/deposit-stranger.json"
  until_true 180 deposit_is 1 "$(jq -r .tx < "$RUN/deposit-user2.json")" CREDITED \
    && pass "user2's deposit $(jq -r .tx < "$RUN/deposit-user2.json")#0 CREDITED, unaccepted" || fail "user2 deposit not CREDITED"
  until_true 180 deposit_is 1 "$(jq -r .tx < "$RUN/deposit-stranger.json")" UNCREDITED \
    && pass "$stranger's deposit $(jq -r .tx < "$RUN/deposit-stranger.json")#0 UNCREDITED" || fail "stranger deposit"
  gw transfer user2 user1 1 10000000 2>/dev/null | jq -r .intentId > "$RUN/pay1.id"
  gw transfer user3 user1 1 9000000 2>/dev/null | jq -r .intentId > "$RUN/pay2.id"
  until_true 120 receipt_applied "$(cat "$RUN/pay2.id")" && until_true 120 receipt_applied "$(cat "$RUN/pay1.id")" \
    || fail "transfers"
  anchored_now && pass "anchored at $(anchor_datum)" || fail "anchor"
  note "    balances: user1 USDM $(gw balance user1 1 2>/dev/null) user2 $(gw balance user2 1 2>/dev/null) user4 $(gw balance user4 1 2>/dev/null)"
  note "    vault:1 custody $(custody_summary vault:1)"
  note "R4: B stops (no quorum, no new block or anchor); the payments client saves user1's, user3's and $stranger's proofs from A"
  stop_node b
  local u out
  for u in user1 user3 "$stranger"; do
    out=$(wallet_export "$u" "$RUN/export-$u.json" a 2>&1); note "    $u: $(echo "$out" | tail -1 | cut -c1-400)"
  done
  note "    user1's set holds user2's deposit record: $(jq --arg t "$(jq -r .tx < "$RUN/deposit-user2.json")" \
    '[.proofs | to_entries[] | select(.value.presence == "PRESENT" and ((.value.valueHex // "") | contains($t)))] | length' "$RUN/export-user1.json") entries naming its tx"
  note "    live anchor: $(anchor_datum)"
  note "R5: every operator stops; L1 time advances 24 h + 10 min; a third party enters exit mode"
  stop_members a
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" >/dev/null && fail "node $n answers"; done
  advance 87000
  enter stale || return 1
  note "    frozen: $(frozen); user1's saved set: height $(jq .height "$RUN/export-user1.json") root $(jq -r .stateRoot "$RUN/export-user1.json")"
  fee_topup; fund "$L" "$(gw address "$stranger")" 20 >/dev/null
}

# R6: one member organization (A) serves proofs: user3 exits its ADA balance; then A stops too, and user1 and the
# stranger leave with their saved sets alone.
ret_exits() {
  local out
  note "R6: only A runs (one member organization): user3's ADA balance exits with A's proofs"
  start_members a
  out=$(gw balance-exit 0 user3 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2 | cut -c1-400)"
  [ -n "$(submitted_tx "$out")" ] && pass "user3's ADA balance exit with A's proofs: $(submitted_tx "$out")" || fail "user3 ADA exit"
  stop_members a
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" >/dev/null && fail "node $n answers"; done
  pass "A, B and C are offline"
  note "R7: user1 with its saved set only: the BalanceExit needs more custody than is accepted"
  local saved="GW_PROOFS=file:$RUN/export-user1.json GW_APP=http://localhost:9/api/v1/app-chain/"
  out=$(env $saved "$GW" balance-exit 1 user1 2>&1 | grep -v SLF4J | tail -1); note "    before accepting: $(echo "$out" | cut -c1-300)"
  out=$(env $saved "$GW" accept-proved 1 user1 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2 | cut -c1-400)"
  [ -n "$(submitted_tx "$out")" ] && pass "user2's CREDITED output accepted by proof from user1's saved set: $(submitted_tx "$out")" \
    || fail "accept-proved from the saved set"
  sleep 5
  out=$(env $saved "$GW" balance-exit 1 user1 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2 | cut -c1-400)"
  [ -n "$(submitted_tx "$out")" ] && pass "user1's BalanceExit from its saved set, operators offline: $(submitted_tx "$out") $(l1_tx "$(submitted_tx "$out")")" \
    || fail "user1's balance exit from the saved set"
  note "R8: $stranger refunds its UNCREDITED deposit with its saved set only (R12)"
  out=$(GW_PROOFS=file:$RUN/export-$stranger.json GW_APP=http://localhost:9/api/v1/app-chain/ "$GW" refund-uncredited \
    "$(jq -r .tx < "$RUN/deposit-stranger.json")#0" submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -2 | cut -c1-400)"
  [ -n "$(submitted_tx "$out")" ] && pass "$stranger's deposit refunded from its saved set: $(submitted_tx "$out")" || fail "refund from the saved set"
}

spool() { echo "$RUN/$1/appchain/$CHAIN-publication"; }

same_bytes() { # <dir1> <dir2>: every .ysnap present in both has the same bytes; prints "<common> <differing>"
  local common=0 differ=0 f rel
  while read -r f; do
    rel=${f#"$1"/}
    [ -f "$2/$rel" ] || continue
    common=$((common + 1)); cmp -s "$f" "$2/$rel" || differ=$((differ + 1))
  done < <(find "$1" -name '*.ysnap' -type f)
  echo "$common $differ"
}

# P3: criterion 12 on the running chain.
pub_verify() {
  local out tx n
  note "P3: criterion 12: published, byte-identical, co-signed, pointed to on L1, attested, rebuilt"
  note "    leader publication status: $(pubst a | jq -c 'del(.checkpoints)')"
  note "    stores: a $(store_objects "$RUN/stores/a"); b $(store_objects "$RUN/stores/b")"
  read -r n out <<< "$(same_bytes "$RUN/stores/a" "$RUN/stores/b")"
  [ "$n" -gt 0 ] && [ "$out" = 0 ] && [ -z "$(diff -rq "$RUN/stores/a" "$RUN/stores/b")" ] \
    && pass "stores a and b hold the same $n objects, byte for byte" || fail "stores a and b differ ($n common, $out differ)"
  for m in b c; do
    read -r n out <<< "$(same_bytes "$(spool a)" "$(spool $m)")"
    [ "$n" -gt 0 ] && [ "$out" = 0 ] && pass "member $m's own exports equal the leader's: $n common objects, 0 differ" \
      || fail "member $m's exports differ from the leader's ($n common, $out differ)"
    read -r n out <<< "$(same_bytes "$(spool $m)" "$RUN/stores/a")"
    note "    member $m's spool vs store a: $n common, $out differ"
  done
  for m in b c; do
    note "    member $m: $(grep -c 'witness sent' "$RUN/node-$m.log") witnesses sent; $(grep -c 'publication check pending' "$RUN/node-$m.log") pending answers; $(grep -c 'co-sign refused' "$RUN/node-$m.log") refusals"
  done
  tx=$(curl -s "$A/app-chain/status" | jq -r .anchor.lastAnchorTx)
  note "    pointer of the latest anchor tx: $(gw pointer "$tx" 2>/dev/null)"
  note "    checkpoints: $(pubst a | jq -c '{checkpoints, attestedCheckpointHeight}')"
  out=$(pubgw verify 2>/dev/null); echo "$out" > "$RUN/verify-files.json"
  note "    $(echo "$out" | jq -c 'del(.stores)')"
  echo "$out" | jq -e '.verified and .matchesL1Datum and .checkpointRoot != null' >/dev/null \
    && pass "gw publication verify (stores a, b): rebuilt from attested checkpoint $(echo "$out" | jq -r .checkpointRoot | cut -c1-16)… plus $(echo "$out" | jq .changeSetsApplied) change sets; matchesL1Datum" \
    || fail "gw publication verify: $(echo "$out" | jq -c . | cut -c1-300)"
  out=$(GW_PUBLICATION_STORES=ipfs:http://127.0.0.1:$KUBO_GW/ gw publication verify 2>/dev/null); echo "$out" > "$RUN/verify-ipfs.json"
  echo "$out" | jq -e '.verified and .matchesL1Datum' >/dev/null \
    && pass "gw publication verify through the IPFS gateway alone (the CIDs L1 names): $(echo "$out" | jq -c '{targetHeight, checkpointRoot, changeSetsApplied, disclosedEntries}')" \
    || fail "IPFS-only verify: $(echo "$out" | jq -c . | cut -c1-300)"
}

EXIT_APP_JAR=${EXIT_APP_JAR:-$(dirname "$GW")/exit-app.jar}
EXIT_PORT=${EXIT_PORT:-7586}
XA=http://127.0.0.1:$EXIT_PORT/api

exit_app_start() { # [extra flags...]: the exit app builder, API only, on L1 (through the metadata proxy) and published data
  exit_app_stop
  [ -f "$RUN/exit-manifest.json" ] || { echo "no exit manifest" >&2; return 1; }
  java -jar "$EXIT_APP_JAR" --manifest "$RUN/exit-manifest.json" --l1 "$GW_INDEXER" --port "$EXIT_PORT" --ui false \
    "$@" >> "$RUN/exit-app.log" 2>&1 &
  echo $! > "$RUN/exit-app.pid"
  for _ in $(seq 1 60); do curl -s "$XA/manifest" >/dev/null && break; sleep 1; done
  for _ in $(seq 1 120); do
    curl -s "$XA/manifest" | jq -e '.proofSources.publishedStatus.height != null' >/dev/null && break
    sleep 2
  done
  note "    exit app on :$EXIT_PORT: $(curl -s "$XA/manifest" | jq -c '{proofSources, dataAvailabilityLabel}' | cut -c1-600)"
}

exit_app_stop() { local pid; pid=$(cat "$RUN/exit-app.pid" 2>/dev/null) && kill "$pid" 2>/dev/null; sleep 1; return 0; }

discover() { # <user>: the exit app's discovery for that wallet
  local w; w=$(gw cip30-wallet "$1" 2>/dev/null)
  curl -s -X POST "$XA/discover" -H 'Content-Type: application/json' \
    -d "$(jq -nc --arg a "$(echo "$w" | jq -r .changeAddress)" --arg id "$(gw account-id "$1")" '{addresses: [$a], accountIds: [$id]}')"
}

# P4: offline discovery from published data alone (every node API offline, NORMAL mode).
pub_discover() {
  note "P4: discovery from L1 and published data alone, every operator stopped (NORMAL mode)"
  gw exit-manifest "$RUN/exit-manifest.json" >/dev/null 2>&1 || fail "exit manifest"
  stop_members a b c
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" >/dev/null && fail "node $n answers"; done
  exit_app_start --published "file:$RUN/stores/a"
  local d1 d2 paid reserved
  paid=$(cat "$RUN/claim-paid"); reserved=$(cat "$RUN/claim-reserved")
  d2=$(discover user2); echo "$d2" > "$RUN/discover-user2.json"; note "    user2: $(echo "$d2" | jq -c '{mode, height, proofSource, exits: [.exits[]? | {id: .id[0:28], kind, amount, state, reason}]}' | cut -c1-900)"
  d1=$(discover user1); echo "$d1" > "$RUN/discover-user1.json"; note "    user1: $(echo "$d1" | jq -c '{mode, height, proofSource, exits: [.exits[]? | {id: .id[0:28], kind, amount, state}]}' | cut -c1-900)"
  echo "$d2" | jq -e --arg c "EXIT_CLAIM:$reserved" '[.exits[]? | select(.id == $c)] | length == 1' >/dev/null \
    && pass "the RESERVED claim ${reserved:0:16}… is listed from published data (proof source $(echo "$d2" | jq -r .proofSource))" \
    || fail "RESERVED claim not listed: $(echo "$d2" | cut -c1-300)"
  echo "$d1" | jq -e --arg c "EXIT_CLAIM:$paid" '[.exits[]? | select(.id == $c)] | length == 0' >/dev/null \
    && pass "the PAID claim ${paid:0:16}… is not listed" || fail "PAID claim listed"
  exit_app_stop
  start_members a b c
}

# ------------------------------------------------------------------ F1-F5 and the override

store_down() { chmod 000 "$RUN/stores/$1"; }
store_up() { chmod 755 "$RUN/stores/$1"; }

override() { # <node> <set|clear> [minutes]
  local url="http://localhost:$(http_port "$1")/api/v1/app-chain/chains/$CHAIN/admin/anchor/publication-override"
  if [ "$2" = set ]; then
    curl -s -X POST "$url" -H 'Content-Type: application/json' -H "X-API-Key: $APIKEY" \
      -d "$(jq -nc --argjson u $(( ($(date +%s) + ${3:-60} * 60) * 1000 )) '{untilMs: $u, reason: "F4 drill: stores a and k down"}')"
  else
    curl -s -X DELETE "$url" -H "X-API-Key: $APIKEY"
  fi
}

pub_sample() { # <label>: one line of evidence per node
  local n
  note "    [$1] $(date -u +%T) A $(anchor_view a)"
  note "      A pub $(pubst a | jq -c '{storeUp, targetHeight, targetState, publicationFailures, backfillPending, independentStoreLagging, effectiveMinRetrievable, overrideActive, overriddenSignatures, lastPendingReason}')"
  for n in b c; do
    running $n || continue
    note "      $n pub $(pubst $n | jq -c '{storeUp, effectiveMinRetrievable, overrideActive, overriddenSignatures, lastPendingReason, lastPendingTargetHeight, lastPendingSinceMs}')"
  done
}

anchored_height() { curl -s "$A/app-chain/status" | jq -r '.anchor.lastAnchoredHeight // 0'; }
anchor_updated() { curl -s "$A/app-chain/status" | jq -r '.anchor.anchorUpdatedAtMs // 0'; }

# F1: stores a and k fail (two of three; two required); traffic and a withdrawal continue.
pub_f1() {
  local h0 u0 i
  note "F1: stores a (made unreadable) and k (Kubo stopped) fail; b stays: two of three stores down, two required"
  store_down a; kubo_stop
  h0=$(anchored_height); u0=$(anchor_updated)
  gw withdraw user4 1 2000000 1500000 2>/dev/null | jq -r .intentId > "$RUN/f1-withdraw.id"
  gw transfer-many user3 user4 1 1 40 250 >/dev/null 2>&1
  until_true 60 receipt_applied "$(cat "$RUN/f1-withdraw.id")"
  claims_json | jq -r --arg old "$(cat "$RUN/claim-reserved")" \
    '[.[] | select(.status == "RESERVED" and .claimId != $old)] | max_by(.reservedHeight) | .claimId' > "$RUN/f1-claim"
  note "    anchored height $h0 at the outage; withdrawal claim $(cat "$RUN/f1-claim" | cut -c1-16)… reserved at committed height $(committed_height)"
  for i in 1 2 3 4 5 6 7 8; do sleep 40; pub_sample "outage +$((i * 40)) s"; done
  [ "$(anchored_height)" = "$h0" ] && pass "no non-heartbeat advance during the outage (anchored height stays $h0)" || fail "the anchored height moved"
  [ "$(anchor_updated)" -gt "$u0" ] && pass "heartbeats continue: anchorUpdatedAtMs $u0 -> $(anchor_updated)" || fail "no heartbeat"
  [ "$(curl -s "$A/app-chain/status" | jq '.anchor.rootAgeMs // 0')" -gt 120000 ] && pass "rootAgeMs grows: $(curl -s "$A/app-chain/status" | jq .anchor.rootAgeMs)" || fail "root age"
  claim_is "$(cat "$RUN/f1-claim")" RESERVED && pass "the new withdrawal waits (RESERVED above the anchored height)" || fail "withdrawal not waiting"
}

# F2: the stores return; the pinned target is verified within one backoff and anchored.
pub_f2() {
  local t0 h0 i
  note "F2: store a and Kubo come back"
  h0=$(anchored_height); store_up a; kubo_start; t0=$(date +%s)
  for i in $(seq 1 60); do [ "$(anchored_height)" -gt "$h0" ] && break; sleep 5; done
  pub_sample "recovered"
  [ "$(anchored_height)" -gt "$h0" ] && pass "the target anchored $(( $(date +%s) - t0 )) s after recovery (height $h0 -> $(anchored_height)); backoff is 30 s doubling to 5 min" \
    || fail "no advance after recovery"
  until_true 600 claim_is "$(cat "$RUN/f1-claim")" PAID && pass "the waiting withdrawal is PAID once its height is anchored: $(gw claim "$(cat "$RUN/f1-claim")" 2>/dev/null | jq -c '{status, resolvedTx}')" \
    || fail "withdrawal not paid after recovery"
}

# F3: only Kubo fails: two of three stores ride through.
pub_f3() {
  local h0
  note "F3: Kubo alone stops (stores a and b up): no stall"
  kubo_stop; h0=$(anchored_height)
  gw transfer-many user3 user4 1 1 40 250 >/dev/null 2>&1
  until_true 240 anchored_at_least $(( h0 + 1 )) && pass "anchored $h0 -> $(anchored_height) with k down" || fail "stalled with one of three stores down"
  pub_sample "k down"
  kubo_start
}

# F4: the override during an outage, then backfill.
pub_override() {
  local h0 i
  note "F4: stores a and k fail again; the override sets a floor of 1 on the leader A, then on member B"
  store_down a; kubo_stop; h0=$(anchored_height)
  gw transfer-many user3 user4 1 1 40 250 >/dev/null 2>&1
  sleep 30
  note "    override on A: $(override a set 60)"
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1
  for i in 1 2 3; do sleep 30; pub_sample "override on A only +$((i * 30)) s"; done
  [ "$(anchored_height)" = "$h0" ] && pass "with only the leader overriding, members B and C do not sign (PENDING): $(pubst b | jq -r .lastPendingReason)" \
    || note "    anchored height moved to $(anchored_height)"
  note "    override on B: $(override b set 60)"
  until_true 300 anchored_at_least $(( h0 + 1 )) && pass "anchored $h0 -> $(anchored_height) from one store under the override (A and B sign)" \
    || fail "no advance under the override"
  pub_sample "anchored under the override"
  note "    trust label on A: $(trust_da a)"
  trust_da a | jq -e '[.notices[]? | test("reduced guarantee")] | any' >/dev/null && pass "A's trust label shows the reduced guarantee" \
    || fail "no reduced-guarantee notice: $(trust_da a)"
  note "F4 recovery: store a and Kubo return; the overrides end"
  store_up a; kubo_start
  note "    clear A: $(override a clear) B: $(override b clear)"
  for i in $(seq 1 40); do
    pubst a | jq -e '.backfillPending == false and .independentStoreLagging == false' >/dev/null && break; sleep 15
  done
  pub_sample "after backfill"
  note "    trust label on A: $(trust_da a)"
  pubst a | jq -e '.backfillPending == false and .independentStoreLagging == false' >/dev/null \
    && ! trust_da a | jq -e '[.notices[]? | test("reduced guarantee")] | any' >/dev/null \
    && pass "backfill restored the stores; the reduced-guarantee notice is gone" || fail "backfill did not complete"
  local out; out=$(GW_PUBLICATION_STORES=ipfs:http://127.0.0.1:$KUBO_GW/ gw publication verify 2>/dev/null)
  echo "$out" | jq -e .verified >/dev/null && pass "the IPFS store alone rebuilds the anchored root after backfill: $(echo "$out" | jq -c '{targetHeight, changeSetsApplied}')" \
    || fail "IPFS-only verify after backfill: $(echo "$out" | jq -c . | cut -c1-300)"
}

# ------------------------------------------------------------------ cleanup, IPFS-only restore, exits

CLEANUP_STORES=(--store "file:$RUN/stores/a" --store "file:$RUN/stores/b")

# P5: cleanup (dry run, the 7-day rule, --yes) and a restore through IPFS alone (criterion 12's last item; R4).
pub_cleanup() {
  local out
  note "P5: gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 on the file stores"
  out=$(gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 "${CLEANUP_STORES[@]}" 2>/dev/null)
  echo "$out" > "$RUN/cleanup-dry-1.json"; note "    dry run, before 7 days: $(echo "$out" | jq -c . | cut -c1-1200)"
  echo "$out" | jq -e '.refused // "" | test("7 days|stable")' >/dev/null \
    && pass "refused before the newest kept checkpoint has been L1-stable for 7 days: $(echo "$out" | jq -r .refused | cut -c1-200)" \
    || fail "the 7-day rule did not refuse"
  note "    L1 time advances 7 days (the drill does not let anyone enter exit mode; the leader heartbeats on)"
  advance 605000
  until_true 300 anchor_fresh && note "    anchor after the advance: $(anchor_view a)"
  out=$(gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 "${CLEANUP_STORES[@]}" 2>/dev/null)
  echo "$out" > "$RUN/cleanup-dry-2.json"; note "    dry run: $(echo "$out" | jq -c '{refused, kept: .kept, delete: (.delete | length), newestKeptStableAtMs, sample: (.delete[0:3])}' 2>/dev/null | cut -c1-1200)"
  [ -z "$(echo "$out" | jq -r '.refused // empty')" ] && pass "the dry run lists what it keeps and deletes ($RUN/cleanup-dry-2.json)" \
    || fail "dry run refused: $(echo "$out" | jq -r .refused)"
  note "    stores before: a $(store_objects "$RUN/stores/a"); b $(store_objects "$RUN/stores/b")"
  out=$(gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 --yes "${CLEANUP_STORES[@]}" 2>/dev/null)
  echo "$out" > "$RUN/cleanup-yes.json"; note "    --yes: $(echo "$out" | jq -c 'del(.kept) | del(.checks)' | cut -c1-800)"
  note "    stores after: a $(store_objects "$RUN/stores/a"); b $(store_objects "$RUN/stores/b")"
  out=$(pubgw verify 2>/dev/null); note "    verify from the cleaned file stores: $(echo "$out" | jq -c 'del(.stores)')"
  echo "$out" | jq -e .verified >/dev/null && pass "the cleaned stores still rebuild the anchored root (from a kept checkpoint)" || fail "verify after cleanup"
  rm -rf "$RUN/restore-ipfs"
  out=$(gw publication fetch "$RUN/restore-ipfs" --store "ipfs:http://127.0.0.1:$KUBO_GW/" 2>/dev/null)
  echo "$out" > "$RUN/restore-ipfs.json"
  note "    IPFS-only restore: copied $(echo "$out" | jq '.copied | length'), missing $(echo "$out" | jq '.missing | length'); verify $(echo "$out" | jq -c '.verify | del(.stores)')"
  echo "$out" | jq -e '.verify.verified' >/dev/null && pass "after cleanup, a restore through IPFS alone rebuilds the anchored root" || fail "IPFS-only restore"
}

anchor_fresh() { # the anchor's updatedAtMs is within 10 minutes of L1 time
  [ $(( $(l1_time_ms) - $(anchor_updated) )) -lt 600000 ]
}

exit_build_submit() { # <user> <action json>: build through the exit app, sign as the user, submit; prints the tx id
  local w body built signed tx
  w=$(gw cip30-wallet "$1" 2>/dev/null)
  body=$(jq -nc --argjson a "$2" --argjson w "$w" '{action: $a, wallet: $w}')
  built=$(curl -s -X POST "$XA/build" -H 'Content-Type: application/json' -d "$body")
  echo "$built" > "$RUN/build-last.json"
  if ! echo "$built" | jq -e .unsignedTxCborHex >/dev/null 2>&1; then echo "BUILD-FAILED $(echo "$built" | cut -c1-300)"; return 1; fi
  signed=$(gw sign-tx "$1" "$(echo "$built" | jq -r .unsignedTxCborHex)" 2>/dev/null | jq -r .signedTxCborHex)
  tx=$(curl -s -X POST "$XA/submit" -H 'Content-Type: application/json' -d "$(jq -nc --arg s "$signed" '{signedTxCborHex: $s}')" | jq -r '.txId // empty')
  [ -n "$tx" ] || { echo "SUBMIT-FAILED"; return 1; }
  local confirmed=false
  for _ in $(seq 1 30); do
    curl -s "$XA/tx/$tx" | jq -e '.confirmed == true' >/dev/null && { confirmed=true; break; }
    sleep 2
  done
  [ "$confirmed" = true ] || { echo "UNCONFIRMED $tx"; return 1; }
  echo "$tx $(echo "$built" | jq -c '{fee, summary}' | cut -c1-300)"
}

exit_of() { # <discovery json> <jq filter on one exit>: the first matching exit's action
  echo "$1" | jq -c "[.exits[]? | select($2)][0].action // empty"
}

# P6: NORMAL-mode exits from published data with every node API offline: the RESERVED claim's Exit (past its exit
# delay after the 7-day advance) and a proved Accept of a deposit the stopped owner never accepted.
pub_normal_exits() {
  local d a out ok
  note "P6: NORMAL-mode exits from L1 and published data alone"
  stop_node c
  gw deposit user6 1 5000000 2000000 2>/dev/null | tail -1 > "$RUN/deposit-user6.json"
  until_true 180 deposit_is 1 "$(jq -r .tx < "$RUN/deposit-user6.json")" CREDITED && pass "user6's deposit CREDITED, unaccepted (owner stopped)" || fail "user6 deposit"
  gw transfer-many user3 user4 1 1 4 250 >/dev/null 2>&1
  anchored_now && note "    anchored: $(anchor_view a)"
  gw exit-manifest "$RUN/exit-manifest.json" >/dev/null 2>&1
  stop_members a b
  for n in a b c; do curl -s -m 2 "http://localhost:$(http_port $n)/api/v1/app-chain/status" >/dev/null && fail "node $n answers"; done
  fund "$L" "$(gw address user2)" 20 >/dev/null; fund "$L" "$(gw address user6)" 20 >/dev/null; sleep 3
  exit_app_start --published "file:$RUN/stores/b" --published-gateway "http://127.0.0.1:$KUBO_GW/"
  d=$(discover user2); echo "$d" > "$RUN/discover-user2-normal.json"
  note "    user2: $(echo "$d" | jq -c '{mode, height, proofSource, exits: [.exits[]? | {id: .id[0:28], kind, state, reason}]}' | cut -c1-700)"
  a=$(exit_of "$d" ".id == \"EXIT_CLAIM:$(cat "$RUN/claim-reserved")\" and .state == \"READY\"")
  if [ -n "$a" ]; then
    out=$(exit_build_submit user2 "$a") && ok=1 || ok=0; note "    claim Exit: $out"
    [ "$ok" = 1 ] && pass "the RESERVED claim's Exit built from published data, nodes offline: ${out%% *}" || fail "claim Exit: $out"
  else fail "no READY exit for the RESERVED claim"; fi
  d=$(discover user6); echo "$d" > "$RUN/discover-user6-normal.json"
  note "    user6: $(echo "$d" | jq -c '{exits: [.exits[]? | {id: .id[0:28], kind, state, reason}]}' | cut -c1-700)"
  a=$(exit_of "$d" '.kind == "ACCEPT_PROVED" and .state == "READY"')
  if [ -n "$a" ]; then
    out=$(exit_build_submit user6 "$a") && ok=1 || ok=0; note "    proved Accept: $out"
    [ "$ok" = 1 ] && pass "proved Accept of user6's CREDITED deposit from published data, nodes offline: ${out%% *}" || fail "proved Accept: $out"
  else fail "no READY accept for user6's deposit"; fi
  exit_app_stop
}

# P7: drill 6: every operator stops; exit mode; a holder exits from published data alone through the exit app.
pub_exit_mode() {
  local d a out ok
  note "P7: every operator stopped; L1 time advances 24 h + 10 min; a third party enters exit mode"
  stop_members a b c
  advance 87000
  enter stale || return 1
  fee_topup
  pub_exit_published
}

# P8: in exit mode, with every operator stopped, a holder exits through the exit app from published data alone.
pub_exit_published() {
  local d a out ok
  exit_app_start --published "file:$RUN/stores/a"
  note "    status: $(curl -s "$XA/status" | jq -c '{mode, frozenHeight, frozenRoot}')"
  d=$(discover user5); echo "$d" > "$RUN/discover-user5-exit.json"
  note "    user5: $(echo "$d" | jq -c '{mode, height, root: .root[0:16], proofSource, exits: [.exits[]? | {kind, vault, amount, state, reason}]}' | cut -c1-800)"
  a=$(exit_of "$d" '.kind == "BALANCE_EXIT" and .state == "READY"')
  if [ -n "$a" ]; then
    out=$(exit_build_submit user5 "$a") && ok=1 || ok=0; note "    BalanceExit: $out"
    [ "$ok" = 1 ] && pass "user5's BalanceExit in exit mode, built from published data with every operator offline: ${out%% *} $(l1_tx "${out%% *}")" \
      || fail "BalanceExit through the exit app: $out"
  else fail "no READY balance exit for user5"; fi
  exit_app_stop
  # Every node is offline, so K comes from the flag (the domain API's trust view is not there to read).
  out=$(gw publication verify --checkpoint-interval "$GW_DA_K" "${CLEANUP_STORES[@]}" 2>/dev/null)
  note "    verify in exit mode: $(echo "$out" | jq -c 'del(.stores)')"
  echo "$out" | jq -e '.verified and .matchesFrozenRoot' >/dev/null && pass "gw publication verify rebuilds the frozen root" || fail "frozen-root verify"
  out=$(gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 --yes "${CLEANUP_STORES[@]}" 2>/dev/null)
  echo "$out" | jq -e '.refused | test("exit mode")' >/dev/null && pass "cleanup refuses in exit mode: $(echo "$out" | jq -r .refused)" || fail "cleanup in exit mode: $out"
}

# R9: criterion 16, second half: receipt retention (365 days) pruned by app-block time. The members run the devnet
# clock offset (yano.app-chain.consensus.devnet-clock-offset-ms, the same on all three), so the next block lands a year and a day
# later; the chain is in exit mode, where pruning continues (G9) and exit proofs stay served from the frozen height.
OX_ROOT_HEX=7e6f782f726f6f742f # "~ox/root/"

ox_root_key() { printf '%s%016x' "$OX_ROOT_HEX" "$1"; }

state_proof() { # <node> <keyHex> [height]
  curl -s "http://localhost:$(http_port "$1")/api/v1/app-chain/chains/$CHAIN/state/proof/$2${3:+?height=$3}"
}

receipt_route() { # <node> <intentId> [height ordinal]
  local q=""; [ -n "${3:-}" ] && q="?height=$3&ordinal=$4"
  curl -s -w '\n%{http_code}' "http://localhost:$(http_port "$1")/api/v1/plugins/$BUNDLE/chains/$CHAIN/payments/receipts/$2$q"
}

ret_prune() {
  local id h r code tip frozen offset=$(( 366 * 86400000 ))
  id=$(cat "$RUN/payment.id"); h=$(jq -r .height < "$RUN/payment-receipt.json")
  note "R9: criterion 16: receipt retention 365 days, app-block time moved a year and a day (devnet clock offset)"
  start_members a b c
  until_true 300 ledger_frozen && pass "the ledger recorded the freeze: $(api a info | jq -c '.exitMode | {frozen, frozenHeight}')" || fail "freeze not recorded"
  frozen=$(api a info | jq -r .exitMode.frozenHeight)
  r=$(receipt_route a "$id"); echo "$r" | sed "\$d" > "$RUN/receipt-before.json"
  note "    before: $(echo "$r" | sed "\$d" | jq -c '{found, status, height: .proof.height, ordinal: .proof.ordinal, stateHeight: .proof.stateHeight}') HTTP $(echo "$r" | tail -1)"
  note "    ~ox/root/$h at the tip: $(state_proof a "$(ox_root_key "$h")" | jq -c '{presence, committedHeight}')"
  stop_members a b c
  EXTRA_APP_ARGS="-Dyano.app-chain.consensus.devnet-clock-offset-ms=$offset" start_members a b c
  grep -h 'devnet test clock offset' "$RUN/node-a.log" | tail -1 | cut -c1-220 | sed 's/^/    /' | tee -a "$EVIDENCE"
  tip=$(committed_height)
  note "    an L1 event makes the next block: user4's USDM balance exit with A's proofs"
  local out; out=$(gw balance-exit 1 user4 submit 2>&1 | grep -v SLF4J); note "$(echo "$out" | tail -1 | cut -c1-300)"
  until_true 300 bash -c "[ \$(curl -s $A/app-chain/status | jq -r .tipHeight) -gt $tip ]" || fail "no new block"
  note "    tip block: $(curl -s "$A/app-chain/blocks/$(committed_height)" | jq -c '{height, timestamp}' 2>/dev/null) (wall clock $(( $(date +%s) * 1000 )))"
  r=$(receipt_route a "$id"); code=$(echo "$r" | tail -1)
  note "    id-only lookup: $(echo "$r" | sed "\$d" | jq -c '{found, status, used}') HTTP $code"
  echo "$r" | sed "\$d" | jq -e '.status == "NOT_INDEXED"' >/dev/null && pass "the pruned receipt answers NOT_INDEXED by id (not an authenticated absence)" || fail "id lookup after pruning: $r"
  r=$(receipt_route a "$id" "$h" 0); code=$(echo "$r" | tail -1)
  note "    lookup by its saved height $h and ordinal 0: $(echo "$r" | sed "\$d" | jq -c .) HTTP $code"
  [ "$code" = 410 ] && echo "$r" | sed "\$d" | jq -e '.error == "PRUNED" or .status == "PRUNED"' >/dev/null \
    && pass "with the saved height and ordinal: 410 PRUNED" || fail "PRUNED lookup: $r"
  note "    ~ox/root/$h at the tip: $(state_proof a "$(ox_root_key "$h")" | jq -c '{presence, committedHeight}'); at the frozen height $frozen: $(state_proof a "$(ox_root_key "$h")" "$frozen" | jq -c '{presence, committedHeight}')"
  state_proof a "$(ox_root_key "$h")" | jq -e '.presence == "ABSENT"' >/dev/null && pass "the outcome leaf of height $h is pruned at the tip" || fail "leaf not pruned"
  state_proof a "$(ox_root_key "$h")" "$frozen" | jq -e '.presence == "PRESENT"' >/dev/null \
    && pass "the frozen height still proves it (exit proofs stay served from the frozen height)" || fail "frozen-height proof"
}

# F5 (D4): the members read the stores over HTTP (read-only file targets on a local static server) and lose them; the
# leader, which reads the directories, does not.
STATIC_PORT=${STATIC_PORT:-7587}

static_start() {
  python3 -m http.server "$STATIC_PORT" --bind 127.0.0.1 --directory "$RUN/stores" >> "$RUN/static.log" 2>&1 &
  echo $! > "$RUN/static.pid"; sleep 1
}
static_stop() { local pid; pid=$(cat "$RUN/static.pid" 2>/dev/null) && kill "$pid" 2>/dev/null; sleep 1; }

pub_f5() {
  local h0 u0 t0 i via
  note "F5 (D4): members B and C read stores a and b only over HTTP (:$STATIC_PORT); the leader reads the directories"
  via="a=file-url:http://127.0.0.1:$STATIC_PORT/a/,b=file-url:http://127.0.0.1:$STATIC_PORT/b/"
  static_start
  stop_members b c
  GW_PUB_STORES_B=$via GW_PUB_STORES_C=$via start_members b c
  h0=$(anchored_height)
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1
  until_true 400 anchored_at_least $(( h0 + 1 )) && pass "members verify over HTTP: anchored $h0 -> $(anchored_height)" || fail "no advance with HTTP readers"
  note "    the static server stops: members cannot reach the stores"
  static_stop; h0=$(anchored_height); u0=$(anchor_updated)
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1
  for i in 1 2 3 4 5 6 7 8 9; do sleep 40; pub_sample "members cut off +$((i * 40)) s"; done
  [ "$(anchored_height)" = "$h0" ] && pass "no advance while the members cannot read: $(pubst b | jq -c '{lastPendingReason, lastPendingSinceMs}')" || fail "advanced without member reads"
  [ "$(anchor_updated)" -gt "$u0" ] && pass "heartbeats continue: anchorUpdatedAtMs $u0 -> $(anchor_updated)" || fail "no heartbeat while members are cut off"
  note "    member B's pending log (INFO when the reason changes): $(grep 'publication check pending' "$RUN/node-b.log" | tail -3 | cut -c1-40,90-260 | tr '\n' '|')"
  static_start; t0=$(date +%s)
  until_true 600 anchored_at_least $(( h0 + 1 )) && pass "signed after recovery: anchored $h0 -> $(anchored_height), $(( $(date +%s) - t0 )) s after the stores came back (backoff 30 s doubling to 5 min)" \
    || fail "no advance after the members' stores came back"
  pub_sample "members' stores back"
  stop_members b c; static_stop
  start_members b c
}

# P9: in exit mode, user6's CREDITED deposit (never accepted: the owner was stopped) is accepted by proof through the
# exit app from published data, every operator offline.
pub_exit_accept() {
  local d a out ok
  exit_app_start --published "file:$RUN/stores/b"
  d=$(discover user6); echo "$d" > "$RUN/discover-user6-exit.json"
  note "    user6: $(echo "$d" | jq -c '{mode, height, exits: [.exits[]? | {kind, state, reason}]}' | cut -c1-500)"
  a=$(exit_of "$d" '.kind == "ACCEPT_PROVED" and .state == "READY"')
  if [ -n "$a" ]; then
    out=$(exit_build_submit user6 "$a") && ok=1 || ok=0; note "    proved Accept: $out"
    [ "$ok" = 1 ] && pass "user6's CREDITED deposit accepted by proof in exit mode from published data, operators offline: ${out%% *} $(l1_tx "${out%% *}")" \
      || fail "proved Accept: $out $(cut -c1-300 "$RUN/build-last.json")"
  else fail "no READY accept for user6's deposit"; fi
  exit_app_stop
}

# ------------------------------------------------------------------ criterion 13: leader handovers (F7, F9)
# The anchor leader is the node named by ANCHOR_NODE (m4-lib.sh; default a, `none` for no leader). A stays the app-block
# proposer throughout; every node shares the anchor fee wallet (the standby's wallet is admitted by every member).

leader_of() { # prints the node whose status says leader
  local n; for n in a b c; do running $n || continue
    curl -s "http://localhost:$(http_port $n)/api/v1/app-chain/status" | jq -e '.anchor.leader == true' >/dev/null && echo $n
  done
}

advance_by() { # <node> <timeout>: traffic until the anchored height moves and <node>'s log shows its own round
  local h0; h0=$(anchored_height)
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1
  until_true "$2" anchored_at_least $(( h0 + 1 )) || return 1
  grep -q 'Script-anchor co-sign round started' "$RUN/node-$1.log"
}

handover_check() { # <label> <leader>: anchoring, publication, backfill and attestation state after a handover
  local out
  note "    [$1] leader $(leader_of | tr '\n' ' ') anchor $(anchor_view "$2")"
  note "      $2 pub $(pubst "$2" | jq -c '{storeUp, targetHeight, targetState, lastPublishedMs, backfillPending, independentStoreLagging, backfillCutoffHeight, attestedCheckpointHeight, publicationFailures, publicationMismatches}')"
  out=$(pubgw verify 2>/dev/null)
  note "      verify: $(echo "$out" | jq -c '{targetHeight, verified, matchesL1Datum, checkpointRoot: (.checkpointRoot // "" | .[0:16]), changeSetsApplied}')"
  echo "$out" | jq -e '.verified' >/dev/null
}

# F7 planned: A -> B, by the runbook (A stops anchoring and restarts; then B starts anchoring).
pub_handover_planned() {
  local h0
  note "F7 (criterion 13): planned handover A -> B"
  note "    1. no membership handoff pending on A: $(curl -s "$A/app-chain/status" | jq -c '.anchor | {pendingHandoffMembers}')"
  note "    2. B healthy: $(pubst b | jq -c '{storeUp, lastPendingReason}')"
  h0=$(anchored_height)
  ANCHOR_NODE=none start_node_fresh a
  until_true 120 bash -c "[ \"\$(curl -s http://localhost:$HTTP_B/api/v1/app-chain/status | jq .anchor.lastAnchoredHeight)\" -ge $h0 ]"
  note "    3. A restarted with anchor.enabled=false; A leader? $(curl -s "$A/app-chain/status" | jq -c '.anchor.leader')"
  ANCHOR_NODE=b start_node_fresh b
  note "    4. B restarted with anchor.enabled=true: leader $(leader_of | tr '\n' ' ')"
  advance_by b 600 && pass "B anchors as leader: anchored $h0 -> $(anchored_height); $(grep 'published and read back' "$RUN/node-b.log" | tail -1 | cut -c120-260)" \
    || fail "no advance from B"
  until_true 300 bash -c "[ \"\$(curl -s http://localhost:$HTTP_B/api/v1/app-chain/status | jq '.anchor.stableAnchoredHeight // 0')\" -gt $h0 ]" \
    && pass "5. B's advance is L1-stable: stableAnchoredHeight $(curl -s "http://localhost:$HTTP_B/api/v1/app-chain/status" | jq .anchor.stableAnchoredHeight)" \
    || fail "B's advance not stable"
  handover_check "after planned handover" b && pass "publication, backfill and the attested checkpoint hold after the handover" \
    || fail "verify after the planned handover"
}

start_node_fresh() { # <node>: stop and start one node with the current ANCHOR_NODE (and GW_PUB_STORES_<N> etc.)
  stop_node "$1"; start_node "$1" app; wait_ready "$(http_port "$1")" 180; wait_synced "$1" 600
}

# F7 unplanned: the leader B is killed; A is promoted (U1-U6); B comes back fenced (anchor.enabled=false).
pub_handover_unplanned() {
  local h0 pid
  note "F7 (criterion 13): unplanned handover: the leader B is killed (kill -9) and A is promoted"
  h0=$(anchored_height)
  pid=$(cat "$RUN/node-b.pid"); kill -9 "$pid"; sleep 2
  kill -0 "$pid" 2>/dev/null && fail "B still runs" || note "    U1/U2: B (pid $pid) is down; it restarts only with anchor.enabled=false"
  ANCHOR_NODE=a start_node_fresh a
  note "    U3: A promoted: leader $(leader_of | tr '\n' ' ')"
  advance_by a 600 && pass "A anchors after B's loss (B and its signature gone; A and C sign): anchored $h0 -> $(anchored_height)" \
    || fail "no advance after the unplanned handover"
  ANCHOR_NODE=a start_node_fresh b
  note "    U6: B back as a member: leader flag on B $(curl -s "http://localhost:$HTTP_B/api/v1/app-chain/status" | jq -c .anchor.leader)"
  handover_check "after unplanned handover" a && pass "publication, backfill and the attested checkpoint hold after the unplanned handover" \
    || fail "verify after the unplanned handover"
}

# F9: the standby C becomes leader writing only to stores x and y, which the members do not read; members mirror
# nothing (anchor.publication.mirror=false), so they cannot find the change set; then C's stores are corrected.
pub_handover_stores() {
  local h0 i misplaced="x=file:$RUN/stores/x,y=file:$RUN/stores/y"
  note "F9 (criterion 13): planned handover A -> C, C writing to stores x and y that A and B do not read (mirror off)"
  mkdir -p "$RUN/stores/x" "$RUN/stores/y"
  h0=$(anchored_height)
  ANCHOR_NODE=c EXTRA_APP_ARGS="-Dyano.app-chain.anchor.publication.mirror=false" start_node_fresh a
  ANCHOR_NODE=c EXTRA_APP_ARGS="-Dyano.app-chain.anchor.publication.mirror=false" start_node_fresh b
  ANCHOR_NODE=c GW_PUB_STORES_C=$misplaced start_node_fresh c
  note "    leader $(leader_of | tr '\n' ' '); C's stores $(pubst c | jq -c .storeUp)"
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1
  for i in 1 2 3 4; do sleep 45; pub_sample "C misconfigured +$((i * 45)) s"; note "      c pub $(pubst c | jq -c '{storeUp, targetHeight, targetState, lastPublishedMs}')"; done
  [ "$(anchored_height)" = "$h0" ] && pass "misconfigured standby: no advance; members PENDING: B $(pubst b | jq -c .lastPendingReason)" \
    || fail "advanced although the members cannot read C's stores (anchored $(anchored_height))"
  note "    x holds $(store_objects "$RUN/stores/x"); a holds the newest? $(ls "$RUN"/stores/a/v1/*/cs | wc -l | tr -d ' ') change sets"
  note "    corrected: C restarts writing to a, b and k"
  ANCHOR_NODE=c start_node_fresh c
  advance_by c 900 && pass "corrected standby: C anchors, anchored $h0 -> $(anchored_height)" || fail "no advance after correcting C"
  handover_check "C leader, corrected" c || fail "verify with C as leader"
  note "    handover back C -> A (members mirror again)"
  ANCHOR_NODE=a start_node_fresh c
  ANCHOR_NODE=a start_node_fresh b
  ANCHOR_NODE=a start_node_fresh a
  h0=$(anchored_height)
  advance_by a 900 && pass "back to A: anchored $h0 -> $(anchored_height)" || fail "no advance after the handover back"
  handover_check "A leader again" a && pass "publication, backfill and attestation consistent after F9 and the handover back" \
    || fail "verify after the handover back"
}

# ------------------------------------------------------------------ criterion 12: forced burn, trigger (b) in an outage

inbox_index() { # <tx>: the output index of the forced request at the inbox
  curl -s "$L/txs/$1/utxos" | jq -r --arg p "$(grep '^inbox.policy-id=' "$GW_DIR/deploy.properties" | cut -d= -f2)" \
    '[.outputs[] | select([.amount[] | .unit | startswith($p)] | any)][0].output_index'
}
forced_found() { gw forced-status "$1" 2>/dev/null | jq -e '.found == true' >/dev/null; }

# P10: a forced request of user1 is recorded and anchored; with every operator stopped, user1 burns it (taking back the
# request's lovelace) through the exit app from published data.
pub_forced_burn() {
  local out r tx d a ok
  note "P10: a forced burn from published data (NORMAL mode, every operator stopped)"
  out=$(gw forced-withdraw user1 1 1000000 submit 2>&1 | grep -v SLF4J); note "    $(echo "$out" | head -1 | cut -c1-300)"
  r=$(echo "$out" | head -1 | jq -r .requestId); tx=$(submitted_tx "$out"); echo "$r $tx" > "$RUN/forced-burn.request"
  until_true 300 forced_found "$r" && pass "forced/$r recorded: $(gw forced-status "$r" 2>/dev/null | jq -c .record | cut -c1-200)" \
    || { fail "request not recorded"; return 1; }
  gw transfer-many user3 user4 1 1 4 250 >/dev/null 2>&1; anchored_now; note "    anchored: $(anchor_view a)"
  gw exit-manifest "$RUN/exit-manifest.json" >/dev/null 2>&1
  stop_members a b c
  exit_app_start --published "file:$RUN/stores/a"
  d=$(discover user1); echo "$d" > "$RUN/discover-user1-burn.json"
  note "    user1: $(echo "$d" | jq -c '{mode, height, proofSource, exits: [.exits[]? | select(.kind == "FORCED_BURN") | {id: .id[0:28], state, reason, amount: .amount.lovelace}]}' | cut -c1-600)"
  a=$(exit_of "$d" ".kind == \"FORCED_BURN\" and .state == \"READY\" and .id == \"FORCED_BURN:$r\"")
  if [ -n "$a" ]; then
    out=$(exit_build_submit user1 "$a") && ok=1 || ok=0; note "    burn: $out"
    [ "$ok" = 1 ] && pass "user1's forced request burned from published data, operators offline: ${out%% *} $(l1_tx "${out%% *}")" \
      || fail "forced burn: $out"
  else fail "no READY forced burn for $r"; fi
  exit_app_stop
  start_members a b c
}

# P11: trigger (b) under heartbeats during a store outage: stores a and k fail, user2's forced request is recorded but
# its root cannot be anchored (heartbeats only); a day later anyone enters exit mode with it, and user3 exits from the
# surviving store b alone.
pub_trigger_b() {
  local out r tx idx d a ok u0
  note "P11: trigger (b) under heartbeats during a store outage, then a BalanceExit from published data"
  start_members a b c
  store_down a; kubo_stop
  out=$(gw forced-withdraw user2 1 1000000 submit 2>&1 | grep -v SLF4J); note "    $(echo "$out" | head -1 | cut -c1-300)"
  r=$(echo "$out" | head -1 | jq -r .requestId); tx=$(submitted_tx "$out"); idx=$(inbox_index "$tx")
  echo "$r $tx#$idx" > "$RUN/trigger-b.request"
  until_true 300 forced_found "$r" && pass "forced/$r recorded in committed state at height $(committed_height)" || fail "not recorded"
  u0=$(anchor_updated)
  note "    anchored height stays $(anchored_height) (no store quorum); L1 time advances 24 h + 10 min with every member running"
  advance 87000
  until_true 600 bash -c "[ \$(curl -s $A/app-chain/status | jq -r '.anchor.anchorUpdatedAtMs // 0') -gt $u0 ]" \
    && pass "heartbeats continue across the day: anchorUpdatedAtMs $u0 -> $(anchor_updated), anchored height $(anchored_height), rootAgeMs $(curl -s "$A/app-chain/status" | jq .anchor.rootAgeMs)" \
    || fail "no heartbeat after the advance"
  note "    status: $(pubst a | jq -c '{storeUp, targetState, publicationFailures}')"
  enter censored "$tx#$idx" || return 1
  fee_topup
  stop_members a b c
  exit_app_start --published "file:$RUN/stores/b"
  d=$(discover user3); echo "$d" > "$RUN/discover-user3-trigger-b.json"
  note "    user3: $(echo "$d" | jq -c '{mode, height, proofSource, exits: [.exits[]? | {kind, state, reason, amount: .amount.quantity}]}' | cut -c1-700)"
  a=$(exit_of "$d" '.kind == "BALANCE_EXIT" and .state == "READY"')
  if [ -n "$a" ]; then
    out=$(exit_build_submit user3 "$a") && ok=1 || ok=0; note "    BalanceExit: $out"
    [ "$ok" = 1 ] && pass "user3's BalanceExit after trigger (b), from store b alone, operators offline: ${out%% *} $(l1_tx "${out%% *}")" \
      || fail "BalanceExit after trigger (b): $out"
  else fail "no READY balance exit for user3"; fi
  exit_app_stop
}

# ------------------------------------------------------------------ criterion 14: the network gate
# Stores r (s3 on a RustFS container) and k (ipfs on a Kubo 0.42.0 container), both independent=true, plus a (file).
# GATE_S3_READ is r's anonymous read base, GATE_IPFS_GW the Kubo gateway; the containers are not this harness's: it
# stops and starts them (docker stop/start) only for the outage step, and never signals their processes otherwise.

gate_verify_each() { # [label]: a rebuild of the anchored root from each store alone, and the store status on every node
  local spec out n
  note "    store status: A $(pubst a | jq -c .storeUp) B $(pubst b | jq -c .storeUp) C $(pubst c | jq -c .storeUp)"
  for spec in "$GATE_S3_READ" "ipfs:$GATE_IPFS_GW" "file:$RUN/stores/a"; do
    out=$(gw publication verify --store "$spec" 2>/dev/null)
    note "    ${1:-} from $spec alone: $(echo "$out" | jq -c '{targetHeight, verified, matchesL1Datum, checkpointRoot: (.checkpointRoot // "none" | .[0:16]), changeSetsApplied, disclosedEntries, reason}')"
    echo "$out" | jq -e '.verified and .checkpointRoot != null' >/dev/null \
      && pass "${1:-} rebuild from $spec alone, from the attested checkpoint" || fail "${1:-} rebuild from $spec alone"
  done
  for n in b c; do
    note "    member $n: $(grep -c 'witness sent' "$RUN/node-$n.log") witnesses, $(grep -c 'co-sign refused' "$RUN/node-$n.log") refusals"
  done
}

gate_parts() { # the attested checkpoints' manifests and parts, read from RustFS by key and from Kubo by CID
  local root key cid size ok=0 total=0 m
  for m in $(find "$RUN/stores/a" -name manifest.ysnap); do
    root=$(basename "$(dirname "$m")")
    for key in $(cd "$RUN/stores/a" && find . -path "*cp/$root/*" -name '*.ysnap' | sed 's#^\./##'); do
      total=$((total + 1))
      size=$(wc -c < "$RUN/stores/a/$key" | tr -d ' ')
      if [ "$(curl -s "$GATE_S3_READ$key" | shasum -a 256 | cut -c1-64)" = "$(shasum -a 256 < "$RUN/stores/a/$key" | cut -c1-64)" ]; then
        ok=$((ok + 1)); note "      RustFS has $key ($size bytes, same bytes)"
      else note "      RustFS lacks $key"; fi
    done
  done
  [ "$total" -gt 0 ] && [ "$ok" = "$total" ] && pass "every attested checkpoint object ($total: manifests and parts) is in RustFS, byte for byte" \
    || fail "checkpoint objects in RustFS: $ok of $total"
}

gate_publish() { # G1: publish, verify and co-sign from these stores; a checkpoint attested
  note "G1 (criterion 14): stores r (RustFS 1.0.0-beta.9, s3), k (Kubo 0.42.0, ipfs), a (file); min-retrievable 2"
  note "    leader publication status: $(pubst a | jq -c 'del(.checkpoints)')"
  note "    checkpoints: $(pubst a | jq -c '{checkpoints, attestedCheckpointHeight}')"
  note "    latest pointer: $(gw pointer "$(curl -s "$A/app-chain/status" | jq -r .anchor.lastAnchorTx)" 2>/dev/null)"
  grep -h "write to store '[rk]' failed" "$RUN"/node-*.log | wc -l | xargs -I{} note "    failed writes to r or k on any node: {}"
  gate_parts
  gate_verify_each "G1"
}

gate_outage() { # <container> <alias>: one outage of that store, anchoring rides through on the other two, then recovery
  local c=$1 alias=$2 h0 out
  note "G2 (criterion 14): outage of $alias ($c)"
  docker stop "$c" >/dev/null && note "    docker stop $c"
  h0=$(anchored_height)
  gw transfer-many user3 user4 1 1 12 250 >/dev/null 2>&1
  until_true 300 anchored_at_least $(( h0 + 1 )) && pass "$alias down: anchoring continues on the other two stores ($h0 -> $(anchored_height))" \
    || fail "stalled with $alias down"
  gw transfer-many user3 user4 1 1 12 250 >/dev/null 2>&1; anchored_now
  note "    during: A $(pubst a | jq -c '{storeUp, backfillPending, independentStoreLagging}') label $(trust_da a | jq -c .notices)"
  docker start "$c" >/dev/null && note "    docker start $c"
  until_true 120 gate_probe "$alias"
  until_true 900 bash -c "curl -s $A/app-chain/status | jq -e '.anchor.publication | .backfillPending == false and .independentStoreLagging == false and .storeUp.$alias == true' >/dev/null" \
    && pass "$alias recovered: backfill done, $(pubst a | jq -c '{storeUp, backfillPending, independentStoreLagging}')" \
    || fail "$alias not recovered: $(pubst a | jq -c .)"
  gw transfer-many user3 user4 1 1 8 250 >/dev/null 2>&1; anchored_now
  gate_verify_each "after the $alias outage"
}

gate_probe() { # <alias>: the store answers HTTP again (any 2xx-4xx)
  local url; [ "$1" = r ] && url=${GATE_S3_READ}probe || url=${GATE_IPFS_GW}ipfs/bafkreihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku
  curl -s -m 3 -o /dev/null -w '%{http_code}' "$url" | grep -q '^[2-4]'
}
gate_outage_r() { gate_outage "${GATE_RUSTFS:-m4a-rustfs}" r; }
gate_outage_k() { gate_outage "${GATE_KUBO:-m4a-kubo}" k; }
