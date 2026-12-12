#!/bin/bash
# ADR-072 M4 exit criterion "smoke of the built ZIP": unpack the integrated distribution ZIP and run the ceremony's
# offline commands with its own CLI and bundles on Yaci DevKit (new --gateway, request, gateway prepare, seal, join
# with the gateway re-derived), then check that start refuses a chain sealed without plugins that carries a gateway
# value but no plan (ADR-072 I67). Starts no node: the refused start stops before launching.
#   ZIP=<yano-x-jvm-*.zip> WORK=<new dir> m4b-zip-smoke.sh
# Needs a running Yaci DevKit (gateway prepare pays its seed transaction from DevKit's faucet). Prints no key or seed.
set -u
: "${ZIP:?}" "${WORK:?}"
mkdir "$WORK" || exit 2
WORK=$(cd "$WORK" && pwd)
FAILS=()
pass() { echo "  PASS $*"; }
fail() { echo "  FAIL $*"; FAILS+=("$1"); }
unzip -q "$ZIP" -d "$WORK/dist" || exit 2
DIST=$(ls -d "$WORK"/dist/yano-x-jvm-*)
CLI=$DIST/tools/yano-appchain/bin/yano-appchain
[ -x "$CLI" ] && pass "the ZIP unpacks with its CLI ($(basename "$DIST"))" || { fail "no CLI"; exit 1; }
echo "    $(shasum -a 256 "$ZIP" | cut -c1-16)…  $(ls "$DIST"/plugins | wc -l | tr -d ' ') plugin bundles"

export YANO_HOME=$DIST
mkdir -p "$WORK/app" && cd "$WORK/app" || exit 2
"$CLI" new smoke --network devkit --operators alice,bob --chain pay=custom-plugin \
  --answer pay.stateMachine=asset-payments --gateway pay.vaults=lovelace:ADA:6 --threshold majority --yes \
  > "$WORK/new.log" 2>&1 && pass "new --network devkit --gateway" || fail "new"
for op in alice bob; do
  port=$([ $op = alice ] && echo 1 || echo 2)
  "$CLI" request smoke.draft.yaml --name $op --node-dir $op --host 127.0.0.1 --node-port 1398$port \
    --http-port 768$port --no-wait --yes >> "$WORK/request.log" 2>&1 || fail "request $op"
done
"$CLI" gateway prepare smoke.draft.yaml --node-dir alice --yes > "$WORK/prepare.log" 2>&1 \
  && grep -q 'Seed transaction [0-9a-f]\{12\}' "$WORK/prepare.log" \
  && pass "gateway prepare: $(grep -o 'Seed transaction [0-9a-f]\{12\}' "$WORK/prepare.log") … stable" || fail "prepare"
"$CLI" seal smoke.draft.yaml > "$WORK/seal.log" 2>&1 && [ "$(grep -c '^    ' "$WORK/seal.log")" -gt 0 ] \
  && pass "seal derives the gateway: $(grep -c '^    ' "$WORK/seal.log") derived lines" || fail "seal"
FP=$("$CLI" inspect smoke.chain | sed -n 's/.*[Ff]ingerprint[: ]*\([0-9A-Za-z-]*\).*/\1/p' | head -1)
for op in alice bob; do
  "$CLI" join smoke.chain --node-dir $op --expect-fingerprint "$FP" --yes > "$WORK/join-$op.log" 2>&1 \
    && grep -q "gateway (derived here" "$WORK/join-$op.log" && pass "join $op re-derives the gateway" || fail "join $op"
done

# A chain sealed where no plugin could be read, with a hand-entered vault: seal warns; start refuses it.
mkdir -p "$WORK/bare" && cp -R "$DIST"/. "$WORK/bare/" && rm -rf "$WORK/bare/plugins" && mkdir "$WORK/bare/plugins"
mkdir -p "$WORK/hand" && cd "$WORK/hand" || exit 2
YANO_HOME=$WORK/bare "$CLI" new hand --network devkit --operators alice,bob --chain pay=custom-plugin \
  --answer pay.stateMachine=asset-payments --setting pay.machines.asset-payments.vaults.0.asset=lovelace \
  --setting "pay.machines.asset-payments.vaults.0.script-hash=$(printf '00%.0s' $(seq 28))" --threshold majority --yes \
  > "$WORK/hand-new.log" 2>&1 || fail "new (hand-entered)"
for op in alice bob; do
  port=$([ $op = alice ] && echo 1 || echo 2)
  YANO_HOME=$WORK/bare "$CLI" request hand.draft.yaml --name $op --node-dir $op --host 127.0.0.1 \
    --node-port 1399$port --http-port 769$port --no-wait --yes >> "$WORK/hand-request.log" 2>&1 || fail "request $op (hand)"
done
YANO_HOME=$WORK/bare "$CLI" seal hand.draft.yaml > "$WORK/hand-seal.log" 2>&1
grep -q "settings not checked for hand-entered gateway values" "$WORK/hand-seal.log" \
  && pass "a seal without plugins says it checked nothing: $(grep -o '! chain pay: settings not checked[^:]*' "$WORK/hand-seal.log")" \
  || fail "seal warning"
FP=$("$CLI" inspect hand.chain | sed -n 's/.*[Ff]ingerprint[: ]*\([0-9A-Za-z-]*\).*/\1/p' | head -1)
# The operator's distribution has the bundles the seal lacked; it accepts them at join.
"$CLI" join hand.chain --node-dir alice --expect-fingerprint "$FP" --accept-bundles --yes > "$WORK/hand-join.log" 2>&1 \
  || fail "join (hand)"
"$CLI" start --node-dir alice --timeout 30 > "$WORK/hand-start.log" 2>&1
rc=$?
if [ $rc != 0 ] && grep -q "without a gateway plan" "$WORK/hand-start.log"; then
  pass "start with the ZIP's bundles refuses it: $(grep -o 'Not started: chain pay of hand sets [^;]*' "$WORK/hand-start.log")"
else
  fail "start refusal (exit $rc)"; tail -5 "$WORK/hand-start.log"
fi
"$CLI" stop --node-dir alice > /dev/null 2>&1
if [ ${#FAILS[@]} -eq 0 ]; then echo "VERDICT: PASS"; else echo "VERDICT: FAIL (${FAILS[*]})"; exit 1; fi
