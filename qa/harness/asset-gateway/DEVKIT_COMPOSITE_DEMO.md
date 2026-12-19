# asset-payments as a composite component on Yaci DevKit (ADR-066 M3)

`devkit-composite-demo.sh` stands up a three-node chain on a running Yaci DevKit whose state machine is a
**declarative composite** with `asset-payments` as one of its components (ADR-066 D8). The composite is compiled from
YAML by the distribution's own `yano.sh appchain bindings compile`. The drill below then runs the M3 cases against real
L1 transactions. It is for QA and demos only. Every key is a fixed, public devnet key.

## What is separate from the other demos

The chain shares only DevKit with the other demos. It has its own chain id, genesis, scripts, member and anchor keys,
ports and run directory. Its wallets are salted with `GW_SEED_SALT=5a`, so it shares no wallet with
`devkit-demo.sh` (unsalted), `devkit-open-vault-demo.sh` (`GW_KEYSET`) or `devkit-controls-demo.sh` (salt `a5`). The
other demos do not set `GW_COMPOSITE`, and their settings, scripts and manifests are unchanged.

| Node | HTTP | N2N | Role |
|---|---|---|---|
| A | 7503 | 13803 | proposer and anchor leader |
| B | 7504 | 13804 | member and exit relayer |
| C | 7505 | 13805 | member and settlement owner (co-signed `Accept` and `Settle`) |

The threshold is 2 of 3.

## The composite

`gw composite-doc` writes the document to `$RUN/composite.yaml` and its compile context to
`$RUN/composite-context.json`. `start` compiles it into `$RUN/gw/composite.ir`. The nodes run
`state-machine=declarative-composite` with that IR (`machines.composite.binding-ir`).

- **`payments`** (`asset-payments`).
  - Its committed configuration is the ledger's genesis settings (the dedicated ADA and USDM vaults, the deposit,
    payout, exit-mode and forced observers, the escape hatch), projected by the ledger's own
    `componentConfigurationOf`.
  - Its ingress topic is `payments.command.v1`. Intents go there, through the kernel and the admission rules.
  - It owns `~l1/deposits`, `~l1/payouts`, `~l1/exitmode`, `~l1/forced`, `~governance/asset-payments`,
    `asset-payments.issuer` and `asset-payments.kyc`.
  - `maxEffectsPerBlock` is 4, for settlement batches.
- **`registry`** (`kv-registry`, ingress `registry.v1`): a test registry, which the rule reads.
- **`marks`** (`ordered-log`, ingress `marks.v1`): deposit marks.
- **Rule `kyc-tier`** (D8's KYC-tier admission rule, over the test registry):
  - It is attached to `payments`.
  - A `TRANSFER` needs the sender's record in `registry`, under the sender's account id.
  - It may move at most `valueLength × 10,000,000` base units, that is 10 USDM per byte of the record's value.
  - Otherwise it is refused with `TIER_LIMIT_EXCEEDED`.
- **Source binding `transfer-record`:** `asset-payments.transfer.accepted.v1` puts `registry[intentId] = to`.
- **After-commit binding `deposit-mark`:** `asset-payments.deposit.recorded.v1` appends the `depositId` to `marks`.

**Scripts.** `GW_COMPOSITE=payments` puts `component-id=payments` into the deployment record at `derive`. Every vault,
forced-inbox and exit-mode script then takes the component's key layout (`ProofKeyLayout.composite("payments")`).
These are physical key prefixes, so the chain has its own script hashes and addresses. The pinned anchor identity
carries the chain's state machine id, `declarative-composite`. The domain id keeps the ledger's application id,
`asset-payments`. The executor's `component-id` names the component. The shard-bootstrap observer is left out, because
no component owns `~l1/shardboot` without an open vault.

**The tool on a composite chain.** `gw` reads the ledger through the component's scoped queries
(`components/payments/...`) and its physical state keys, and submits intents to the ingress topic. `frozen-snapshot`
and `exit-manifest` (`keys.componentId`, `anchor.applicationId`) use the same layout.

## Run it

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/cmp-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/cmp-dist
export DIST=$(ls -d /tmp/cmp-dist/yano-x-jvm-*) RUN=/tmp/cmp-demo
qa/harness/asset-gateway/devkit-composite-demo.sh start
```

The first `start` deploys in two phases.

1. **Phase 0.** The nodes run L1-only. It:
   - funds the hub and distributes to the drill wallets;
   - derives the composite-layout scripts and publishes their reference scripts;
   - mints USDM and sends 1,000 USDM to `user1`-`user4`;
   - compiles the composite.
2. **Phase 1.** The composite chain starts. Then:
   - the anchor is bootstrapped;
   - the shards and the exit-mode thread are bootstrapped;
   - the floors are topped up;
   - `user1`-`user4` are registered through the ingress topic.

The other commands are `stop`, `status`, `urls`, `reset`, `compile` (re-run the compile step) and `gw <args>`.

The drill uses these helpers:

```bash
H=$PWD/qa/harness/asset-gateway
gw() { $H/devkit-composite-demo.sh gw "$@"; }
A=http://localhost:7503/api/v1; CHAIN=cmp-devkit-composite-1
P=$A/plugins/org.yanoproject.x.asset-payments/chains/$CHAIN/payments
q() { curl -s -X POST "$A/app-chain/chains/$CHAIN/query/$1" -H 'Content-Type: application/json' \
  -H 'X-API-Key: regression-admin-key' -d "{\"paramsHex\":\"${2:-}\"}"; }
# A binding receipt is the outcome record of composite.event-bindings keyed by the message id (ADR-071 D2);
# recordCborHex is [height, ordinal, source, lookup-key, body] and the body is the BindingReceiptV1 CBOR.
receipt() { curl -s "$A/app-chain/chains/$CHAIN/outcomes/composite.event-bindings/$1/proof" \
  -H 'X-API-Key: regression-admin-key' | jq -r .recordCborHex; }
```

`curl -s $P/info` shows `componentId: payments` and `intentTopic: payments.command.v1`.

## The drill

| # | Step | Expected |
|---|---|---|
| 1 | `gw deposit user1 1 100000000` (and for user2 and user3), then `gw open-deposit <depositId>`. Read each after-commit receipt: its source id is `blake2b-256("after" ‖ "payments" ‖ u64(eventId))` for event ids 0, 1, …. Also `q components/payments/asset-payments/after-queue`. | Each deposit is `CREDITED` at a height `h`. Every recorded deposit, the floor top-ups' `OPERATIONAL` records included, has one `ACCEPTED` receipt at its own record height, with the step `marks/deposit-mark`. No receipt exists past the last event id. The queue header shows `head == tail`, `count: 0` and `overflow: 0`: each event fired once, after its step committed. |
| 2 | Write tier records. user1 gets 10 bytes (limit 100 USDM) and user2 2 bytes (limit 20 USDM): a kv-registry put `[0, accountId, value]` on `registry.v1`. Then `gw transfer user1 user2 1 10000000`. | The transfer is `ACCEPTED`. The receipt of its message id shows `payments` then `registry/transfer-record`. `registry[intentId]` holds user2's account id, read at its physical key `CompositeCommitmentV1.componentKey("registry", intentId)`. |
| 3 | `gw transfer user2 user1 1 30000000` (over user2's tier), and a transfer by user3 (no record). | No payments receipt is written. The binding receipt is `REJECTED ADMISSION_RULE_DENIED`, with the rule trace `[kyc-tier, 0, TIER_LIMIT_EXCEEDED]`. The balances are unchanged. |
| 4 | `gw withdraw user1 1 20000000 1500000`. | `ACCEPTED`, and the claim is `RESERVED`. Node C accepts the deposits (`accepted (co-signed) N deposits`) and pays the claim with a co-signed `Settle`, which makes it `PAID`. A `Settle` built in the same second as an anchor advance can reference the anchor output that advance spends; it is then not included, times out after `inclusion-timeout-ms`, and is rebuilt. |
| 5 | `gw forced-withdraw user2 1 10000000 submit`. | The request is minted at the composite-layout inbox, recorded `RESERVED` (`gw forced-status`), and paid by `Settle`. |
| 6 | grep node B's log for `exit relayer on`. | Before any reservation: `no reserved claims`. While a claim is reserved: `no claim is EXIT_ELIGIBLE` (found through `components/payments/...`, but before its 6 h delay). |
| 7 | `gw withdraw user3 1 5000000 500000` (an `EXIT_ONLY` claim), then `gw frozen-snapshot $RUN/snap.json user1,user2,user3 vault:0 vault:1`. | `{"mode":"ANCHORED", "present": …}`. Every saved key is a physical key of the component; the status key ends in `ap/domain-status`. |
| 8 | `gw exit-manifest $RUN/exit-manifest.json`, then run the exit app's builder with it (`--port` other than 8787), and call `discover` and `build`. | The manifest carries `keys.componentId: payments` and `anchor.applicationId: declarative-composite`. The exit app must support `anchor.applicationId`: see "Known gap" below. Then `discover` lists the `EXIT_CLAIM` as `NOT_YET` until the exit delay ends, and a `FORCED_WITHDRAW` builds. Sign it with `gw sign-tx <wallet> <unsignedTxCborHex>` and submit it: it is recorded `RESERVED`, then paid. |
| 9 | The payments client against node A, as in `DEVKIT_CONTROLS_DEMO.md`, with a wallet that signs. | It shows the component's balances. A transfer goes to `payments.command.v1` (the topic the node's `intents/message` answers) and is `ACCEPTED`. |
| 10 | `curl -s localhost:750{3,4,5}/api/v1/app-chain/blocks/<h>`. | The same `stateRoot` on all three nodes, and the same genesis id and capability-manifest digest. |

## Known gap: the exit app's anchor application id

The exit app derives the anchor pins of every vault, inbox and exit-mode script from `chain.applicationId`, which is
also the domain id's application. On a composite chain the two differ:
- the domain id is derived from `asset-payments`;
- the anchor datum carries `declarative-composite`.

So the builder refuses the manifest at startup ("the manifest's pinned scripts do not derive from its parameters"). A
manifest that names `anchor.applicationId` is refused as an unknown property. The fix is an optional
`anchor.applicationId` in the manifest, used for the anchor pins. Its default is `chain.applicationId`, so standalone
manifests keep their bytes.

## Not run on DevKit

- **A paid proof `Exit` of the `EXIT_ONLY` claim.** It waits out the 6 h on-chain delay floor. After that, node B's
  relayer, or the user through the exit app, pays it.
- **`BalanceExit`, `RefundUncredited` and the exit-mode actions.** `EXIT` is terminal and its triggers take 24 h or
  more. `CompositeBuildTest` (`examples/exit-app`) builds them against the component's key layout.
