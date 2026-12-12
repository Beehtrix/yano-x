#!/bin/bash
# ADR-072 T14: a payments chain and its asset gateway on Yaci DevKit, set up with the standard commands only, then
# used. Runs T10 steps 1-6 and 8: the ceremony (new --network devkit --gateway ... gateway role, through
# asset-gateway/devkit-demo.sh), the members' agreement, deposits of ADA and the token accepted into custody, a
# transfer with a verified receipt, a withdrawal settled by the owner and paid on L1, and a restart of every member.
# The user side signs as a CIP-30 wallet would (GatewayDevnet). T10 step 7, the exit after the 6-hour exit delay, is
# the soak run (qa/adr072/m4b-exit-soak.sh).
#   JAR=/absolute/yano.jar qa/harness/appchain-payments-gateway.sh /new/output/dir
# Needs a running Yaci DevKit (DEVKIT_ADMIN, default http://localhost:10000), which it never resets. GW is the
# GatewayDevnet launcher, built into the output directory when unset. Prints no key or seed.
set -o pipefail
SP=${1:?Usage: JAR=/absolute/yano.jar appchain-payments-gateway.sh /new/output/dir}
case "$SP" in /*) ;; *) echo "Use an absolute output path" >&2; exit 2;; esac
mkdir "$SP" || exit 2
HERE=$(cd "$(dirname "$0")" && pwd)
source "$HERE/common.sh"
export HTTP_A=${GW_HTTP_A:-17791} HTTP_B=${GW_HTTP_B:-17792} HTTP_C=${GW_HTTP_C:-17793}
export N2N_A=${GW_N2N_A:-23461} N2N_B=${GW_N2N_B:-23462} N2N_C=${GW_N2N_C:-23463}
export DEVKIT_ADMIN=${DEVKIT_ADMIN:-http://localhost:10000}
export DIST RUN=$SP/run APP=paydemo TOKEN_TO="user1 user2"
DEMO=$HERE/asset-gateway/devkit-demo.sh
CLI=$DIST/tools/yano-appchain/bin/yano-appchain
[ -x "$CLI" ] || CLI=$(ls "$DIST"/tools/*/bin/yano-appchain 2>/dev/null | head -1)
PLUGIN=api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay
FAILS=()
pass() { echo "  PASS $*"; }
fail() { echo "  FAIL $*"; FAILS+=("$1"); }
check() { local name=$1; shift; if "$@"; then pass "$name"; else fail "$name"; fi; }
finish() {
  local outcome=$?
  trap - EXIT
  set +e
  [ -d "$RUN" ] && "$DEMO" stop >/dev/null 2>&1
  printf '{"schemaVersion":1,"passed":%s,"failures":%s}\n' "$([ ${#FAILS[@]} -eq 0 ] && [ "$outcome" = 0 ] && echo true || echo false)" \
    "$(printf '%s\n' "${FAILS[@]}" | jq -R . | jq -sc 'map(select(length > 0))')" > "$SP/results.json"
  exit "$outcome"
}
trap finish EXIT
shasum -a 256 "$JAR" > "$SP/artifact.sha256"
[ -x "$CLI" ] || { echo "VERDICT: FAIL (no yano-appchain in $DIST/tools)"; exit 1; }
curl -sf -m 5 "$DEVKIT_ADMIN/local-cluster/api/admin/devnet" >/dev/null \
  || { echo "VERDICT: FAIL (no Yaci DevKit at $DEVKIT_ADMIN: start one; this test never resets it)"; exit 1; }
assert_ports_free "$HTTP_A" "$HTTP_B" "$HTTP_C" "$N2N_A" "$N2N_B" "$N2N_C" || exit 1
if [ -z "${GW:-}" ]; then
  OUT=$SP/tool "$HERE/asset-gateway/build-tool.sh" > "$SP/tool-build.log" 2>&1 || { echo "VERDICT: FAIL (GatewayDevnet)"; exit 1; }
  GW=$SP/tool/gw
fi
export GW GW_DIR=$RUN/gw
gw() { GW_L1="http://localhost:$HTTP_A/api/v1/" GW_APP="http://localhost:${GW_NODE:-$HTTP_A}/api/v1/app-chain/" "$GW" "$@"; }
until_true() { local s=$1; shift; for _ in $(seq 1 $(( s / 5 ))); do "$@" && return 0; sleep 5; done; return 1; }
member_status() { (cd "$RUN" && "$CLI" status paydemo --node-dir "$1" --json 2>/dev/null); }
info() { curl -s "http://localhost:$1/$PLUGIN/payments/info"; }

log "T10 steps 1-3: the ceremony with the standard commands (alice lead, bob relayer, carol owner)"
"$DEMO" start > "$SP/ceremony.log" 2>&1
rc=$?
grep -E '^\[|✓' "$SP/ceremony.log" | grep -v 'seed\|key' | head -80
[ "$rc" = 0 ] || { fail "ceremony"; echo "VERDICT: FAIL (the ceremony stopped; see $SP/ceremony.log)"; exit 1; }
pass "new, request x3, gateway prepare, seal, join x3 --expect-fingerprint, start x3, anchor, gateway deploy, verify x3, roles"

for op in alice bob carol; do member_status $op > "$SP/status-$op.json"; done
DIGEST=$(shasum -a 256 "$RUN/manifest/paydemo.pay.exit-manifest.json" | cut -d' ' -f1)
for op in alice bob carol; do
  check "$op: stage Live, no problem" jq -e '.stage == "Live" and (.problems | length == 0)' "$SP/status-$op.json" >/dev/null
done
check "every member: gateway ready, deposits offered, the manifest file's digest" \
  bash -c 'for p in '"$HTTP_A $HTTP_B $HTTP_C"'; do curl -s http://localhost:$p/'"$PLUGIN"'/payments/info |
    jq -e --arg d '"$DIGEST"' ".gateway.ready and .gateway.depositsOffered and .gateway.manifest.digest == \$d" >/dev/null || exit 1; done'
check "roles: carol owner, bob relayer, alice co-signs" bash -c '
  [ "$(curl -s http://localhost:'"$HTTP_C/$PLUGIN"'/payments/info | jq -c .gateway.roles)" = "{\"exitRelayer\":false,\"owner\":true}" ] &&
  [ "$(curl -s http://localhost:'"$HTTP_B/$PLUGIN"'/payments/info | jq -c .gateway.roles)" = "{\"exitRelayer\":true,\"owner\":false}" ] &&
  [ "$(curl -s http://localhost:'"$HTTP_A/$PLUGIN"'/payments/info | jq -c .gateway.roles)" = "{\"exitRelayer\":false,\"owner\":false}" ]'
same_view() { # the members' genesis id, capability digest, and state root at one height
  local h views
  h=$(for p in $HTTP_A $HTTP_B $HTTP_C; do curl -s "http://localhost:$p/api/v1/app-chain/chains/pay/status" | jq -r .tipHeight; done | sort -n | head -1)
  views=$(for p in $HTTP_A $HTTP_B $HTTP_C; do
    s=$(curl -s "http://localhost:$p/api/v1/app-chain/chains/pay/status")
    b=$(curl -s "http://localhost:$p/api/v1/app-chain/chains/pay/blocks/$h")
    jq -nc --argjson s "$s" --argjson b "$b" '[$s.stateCommitment.genesisId, $s.capabilityManifest.manifestDigest, $b.stateRoot]'
  done)
  [ "$(echo "$views" | grep -c '^\[')" = 3 ] || { echo "    at height $h: not every member answered: $views"; return 1; }
  views=$(echo "$views" | sort -u)
  echo "    at height $h: $views"
  [ -n "$h" ] && [ "$h" != null ] && [ -n "$views" ] && [ "$(echo "$views" | wc -l)" -eq 1 ] \
    && ! echo "$views" | grep -q null
}
check "members agree: genesis id, capability digest, state root at a common height" same_view

log "T10 step 4: register; deposit ADA and the token; credited on every member; accepted into custody"
for u in user1 user2; do
  curl -sf -X POST -H 'Content-Type: application/json' -d "$(jq -nc --arg a "$(gw address $u)" '{address: $a, adaAmount: 100}')" \
    "$DEVKIT_ADMIN/local-cluster/api/addresses/topup" >/dev/null || fail "fund $u"
done
sleep 5
for u in user1 user2; do gw register $u > "$SP/register-$u.json" 2>&1 || fail "register $u"; done
gw deposit user1 0 20000000 > "$SP/deposit-ada.json" 2>"$SP/deposit-ada.err" || fail "deposit ADA"
gw deposit user1 1 5000000 3000000 > "$SP/deposit-token.json" 2>"$SP/deposit-token.err" || fail "deposit token"
credited() { # <vault> <file>: CREDITED or ACCEPTED on every member
  local tx; tx=$(grep '^{' "$2" | jq -r .tx)
  for p in $HTTP_A $HTTP_B $HTTP_C; do
    GW_NODE=$p gw deposit-record "$1" "$tx" 0 2>/dev/null | jq -e '.status == "CREDITED" or .status == "ACCEPTED"' >/dev/null || return 1
  done
}
check "the ADA deposit is credited on every member" until_true 600 credited 0 "$SP/deposit-ada.json"
check "the token deposit is credited on every member" until_true 600 credited 1 "$SP/deposit-token.json"
accepted() { for v in 0 1; do [ "$(gw utxos vault:$v | jq '[.[] | select(.inline_datum | startswith("d879"))] | length')" = 0 ] || return 1; done; }
check "Accept moves both deposits into custody" until_true 900 accepted
for v in 0 1; do echo "    user1 vault $v: $(gw balance user1 $v)"; done

log "T10 step 5: transfer to a second registered account; the receipt verifies"
TID=$(gw transfer user1 user2 0 5000000 | grep '^{' | jq -r .intentId)
receipt_ok() { gw receipt "$TID" 2>/dev/null | tee "$SP/transfer-receipt.json" | jq -e '.verified == true and .outcome == "ACCEPTED"' >/dev/null; }
check "the transfer's receipt verifies under the L1-anchored root" until_true 600 receipt_ok
check "user2's balance is 5 ADA on every member" bash -c 'for p in '"$HTTP_A $HTTP_B $HTTP_C"'; do
  [ "$(GW_NODE=$p GW_L1=http://localhost:'"$HTTP_A"'/api/v1/ GW_APP=http://localhost:$p/api/v1/app-chain/ "$GW" balance user2 0 | jq -r .amount)" = 5000000 ] || exit 1; done'

log "T10 step 6: withdraw; reserved, settled by carol's owner with a threshold co-sign, PAID; paid on L1"
before=$(gw claims | jq length)
gw withdraw user1 0 3000000 0 > "$SP/withdraw.json" 2>&1 || fail "withdraw"
paid() { gw claims | jq -e --argjson n "$before" '.[$n:] | length == 1 and .[0].status == "PAID" and .[0].resolvedTx != null' >/dev/null; }
check "the claim is PAID" until_true 900 paid
PAYTX=$(gw claims | jq -r --argjson n "$before" '.[$n].resolvedTx')
in_wallet() { gw utxos "$(gw address user1)" 2>/dev/null | jq -e --arg t "$PAYTX" 'any(.[]; .tx_hash == $t)' >/dev/null; }
check "the payout output is in user1's wallet" until_true 120 in_wallet

log "T10 step 8: restart every member; catch-up; the gateway stays ready; a second deposit credits"
"$DEMO" stop > "$SP/restart.log" 2>&1
"$DEMO" start >> "$SP/restart.log" 2>&1 || fail "restart"
check "the gateway is ready on every member after the restart" until_true 300 bash -c 'for p in '"$HTTP_A $HTTP_B $HTTP_C"'; do
  curl -s http://localhost:$p/'"$PLUGIN"'/payments/info | jq -e ".gateway.ready and .gateway.depositsOffered" >/dev/null || exit 1; done'
check "members agree after the restart" same_view
gw deposit user2 0 7000000 > "$SP/deposit-2.json" 2>&1 || fail "second deposit"
check "the second deposit is credited on every member" until_true 600 credited 0 "$SP/deposit-2.json"

if [ ${#FAILS[@]} -eq 0 ]; then echo "VERDICT: PASS"; else echo "VERDICT: FAIL (${FAILS[*]})"; exit 1; fi
