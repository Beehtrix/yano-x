#!/bin/bash
# ADR-072 T10 step 7 / T11: the exit soak on Yaci DevKit, after qa/harness/appchain-payments-gateway.sh has run with
# the same RUN and ports. A withdrawal is left unsettled (the owner, carol, stopped); once it is anchored, bob (the
# exit relayer) stops too, so no operator acts. After the exit delay (6 hours at least) the user pays the claim out
# through the exit app's builder, whose served manifest must match the node's manifest digest (the payments client's
# ?manifestPin= link check); then bob and carol start and the claim is observed PAID.
#   DIST=<unpacked distribution> RUN=<the test's run dir> GW=<GatewayDevnet launcher> EXIT_APP_JAR=<builder -all.jar>
#   HTTP_A/B/C=<the test's ports> [EXIT_L1=<L1 indexer /api/v1/>] m4b-exit-soak.sh
# EXIT_L1 is the builder's --l1: an L1 indexer with the full transaction history (default DevKit's Yaci Store). A
# node's /api/v1/ does not show the inputs of the vault's transactions, which the builder reads to rebuild each
# shard's paid set. On a long-running DevKit whose store answers blocks/latest in seconds, the builder's address
# listings do not settle; there, run m4b-split-l1-proxy.py (txs/* from the store, the rest from the node) and point
# EXIT_L1 at it, as the recorded run did.
# Never resets DevKit. Prints no key or seed.
set -u
: "${DIST:?}" "${RUN:?}" "${GW:?}" "${EXIT_APP_JAR:?}" "${HTTP_A:?}" "${HTTP_B:?}" "${HTTP_C:?}"
EXIT_PORT=${EXIT_PORT:-7674}
EXIT_L1=${EXIT_L1:-http://localhost:8080/api/v1/}
export GW_DIR=$RUN/gw
CLI=$DIST/tools/yano-appchain/bin/yano-appchain
[ -x "$CLI" ] || CLI=$(ls "$DIST"/tools/*/bin/yano-appchain | head -1)
export YANO_HOME=$DIST
PLUGIN=api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay
XA=http://127.0.0.1:$EXIT_PORT/api
FAILS=()
log() { echo "[$(date +%H:%M:%S)] $*"; }
pass() { echo "  PASS $*"; }
fail() { echo "  FAIL $*"; FAILS+=("$1"); }
check() { local name=$1; shift; if "$@"; then pass "$name"; else fail "$name"; fi; }
gw() { GW_L1="http://localhost:$HTTP_A/api/v1/" GW_APP="http://localhost:$HTTP_A/api/v1/app-chain/" "$GW" "$@"; }
until_true() { local s=$1; shift; for _ in $(seq 1 $(( s / 5 ))); do "$@" && return 0; sleep 5; done; return 1; }
yx() { (cd "$RUN" && "$CLI" "$@"); }

log "start the test's chain again (its exit trap stopped the nodes) and wait for Live"
for op in alice bob carol; do yx start --node-dir $op --timeout 3600 || { echo "VERDICT: FAIL (start $op)"; exit 1; }; done
yx status --node-dir alice --wait live --timeout 600 > /dev/null || { echo "VERDICT: FAIL (not live)"; exit 1; }

log "T10 step 7: stop carol (the owner); withdraw; the claim stays RESERVED"
yx stop --node-dir carol || fail "stop carol"
before=$(gw claims | jq length)
WID=$(gw withdraw user1 0 2000000 0 | grep '^{' | jq -r .intentId)
reserved() { gw claims | jq -e --argjson n "$before" '.[$n].status == "RESERVED"' >/dev/null; }
check "the claim is RESERVED with the owner stopped" until_true 300 reserved
CLAIM=$(gw claims | jq -r --argjson n "$before" '.[$n].claimId')
echo "    claim $CLAIM: $(gw claims | jq -c --argjson n "$before" '.[$n] | {status, value, reservedAtMs}')"
anchored() { gw receipt "$WID" 2>/dev/null | jq -e '.verified == true' >/dev/null; }
check "the reservation is under the L1-anchored root" until_true 900 anchored
log "stop bob (the exit relayer): from here on no operator acts; alice alone makes no block"
yx stop --node-dir bob || fail "stop bob"
DIGEST=$(curl -s "http://localhost:$HTTP_A/$PLUGIN/payments/info" | jq -r .gateway.manifest.digest)

log "the exit app's builder on alice's node and the L1 indexer $EXIT_L1, with the manifest file from gateway manifest"
java -jar "$EXIT_APP_JAR" --manifest "$RUN/manifest/paydemo.pay.exit-manifest.json" --l1 "$EXIT_L1" \
  --node "http://localhost:$HTTP_A/api/v1/app-chain/" --port "$EXIT_PORT" --ui false > "$RUN/exit-app.log" 2>&1 &
XPID=$!
trap 'kill $XPID 2>/dev/null' EXIT
until_true 120 curl -sf "$XA/manifest" -o /dev/null
SERVED_PIN=$(curl -s "$XA/manifest" | python3 -I -c '
import hashlib, json, sys
EXCLUDED = {"l1", "builderVersion", "nodes", "proofSources", "dataAvailabilityLabel",
            "trustLabel", "allowLists", "programmableLogicBaseScriptHash", "vaults"}
view = {k: v for k, v in json.load(sys.stdin).items() if k not in EXCLUDED}
print(hashlib.sha256(json.dumps(view, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest())')
echo "    node digest $DIGEST; the builder serves document pin $SERVED_PIN"
check "the builder's manifest matches the node's digest (the ?manifestPin= link check)" [ "$SERVED_PIN" = "$DIGEST" ]
# As the pinned link does, nothing is signed against a builder that serves another manifest.
[ "$SERVED_PIN" = "$DIGEST" ] || { echo "VERDICT: FAIL (${FAILS[*]})"; exit 1; }

discover() {
  local w; w=$(gw cip30-wallet user1 2>/dev/null)
  curl -s -X POST "$XA/discover" -H 'Content-Type: application/json' \
    -d "$(jq -nc --arg a "$(echo "$w" | jq -r .changeAddress)" --arg id "$(gw account-id user1)" --arg c "$CLAIM" \
      '{addresses: [$a], accountIds: [$id], claimIds: [$c]}')"
}
ready_exit() { discover > "$RUN/discover.json"; jq -e --arg id "EXIT_CLAIM:$CLAIM" 'any(.exits[]?; .id == $id and .state == "READY")' "$RUN/discover.json" >/dev/null; }
log "waiting for the exit delay (6 hours at least; the exit app shows the claim as waiting until then)"
first=1
for _ in $(seq 1 96); do
  ready_exit && break
  [ $first = 1 ] && { echo "    $(jq -c --arg id "EXIT_CLAIM:$CLAIM" '[.exits[]? | select(.id == $id) | {kind, state, reason}]' "$RUN/discover.json" | cut -c1-400)"; first=0; }
  sleep 300
done
check "the claim's exit is READY in the exit app after the delay" ready_exit
ACTION=$(jq -c --arg id "EXIT_CLAIM:$CLAIM" '[.exits[] | select(.id == $id)][0].action' "$RUN/discover.json")
BUILT=$(curl -s -X POST "$XA/build" -H 'Content-Type: application/json' \
  -d "$(jq -nc --argjson a "$ACTION" --argjson w "$(gw cip30-wallet user1 2>/dev/null)" '{action: $a, wallet: $w}')")
echo "    built: $(echo "$BUILT" | jq -c '{fee, summary}' | cut -c1-300)"
SIGNED=$(gw sign-tx user1 "$(echo "$BUILT" | jq -r .unsignedTxCborHex)" 2>/dev/null | jq -r .signedTxCborHex)
EXITTX=$(curl -s -X POST "$XA/submit" -H 'Content-Type: application/json' \
  -d "$(jq -nc --arg s "$SIGNED" '{signedTxCborHex: $s}')" | jq -r '.txId // empty')
confirmed() { curl -s "$XA/tx/$EXITTX" | jq -e '.confirmed == true' >/dev/null; }
check "the user's exit transaction confirms on L1, signed by the user's wallet alone ($EXITTX)" until_true 300 confirmed
kill $XPID 2>/dev/null

log "start bob and carol; the ledger observes the payout"
yx start --node-dir bob --timeout 3600 || fail "start bob"
yx start --node-dir carol --timeout 3600 || fail "start carol"
paid() { gw claims | jq -e --argjson n "$before" --arg t "$EXITTX" '.[$n].status == "PAID" and .[$n].resolvedTx == $t' >/dev/null; }
check "the claim is PAID by the user's exit transaction" until_true 1800 paid
CLAIMED=$(gw claims | jq -r --argjson n "$before" '.[$n].value | capture("lovelace=(?<l>[0-9]+)").l')
in_wallet() { gw utxos "$(gw address user1)" 2>/dev/null | jq -e --arg t "$EXITTX" --arg q "$CLAIMED" \
  'any(.[]; .tx_hash == $t and any(.amount[]; .unit == "lovelace" and .quantity == $q))' >/dev/null; }
check "an output of the exit transaction at user1's address holds the claimed $CLAIMED lovelace" until_true 120 in_wallet
if [ ${#FAILS[@]} -eq 0 ]; then echo "VERDICT: PASS"; else echo "VERDICT: FAIL (${FAILS[*]})"; exit 1; fi
