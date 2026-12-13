# The open vault on Yaci DevKit (ADR-065 OV5)

`devkit-open-vault-demo.sh` stands up a second, independent payments chain on a running Yaci DevKit, next to the
one `devkit-demo.sh` runs. Its genesis has the ADA and USDM dedicated vaults and the ADR-065 **open vault** (Aiken
backend, the default). Its `drill` command then runs the OV5 lifecycle against real L1 transactions. It is for QA
and demos only. Every key is a fixed, public devnet key.

## What is separate from `devkit-demo.sh`

The two chains share only DevKit (L1 at `localhost:3001`, the indexer at `:8080`, the faucet at `:10000`). This
chain has its own:

- chain id (`ov-devkit-open-vault-1`), genesis, and vault, shard, anchor and exit-mode scripts and seeds;
- wallets and keys: `GatewayDevnet` XORs `GW_KEYSET` (default `0x80`) into every drill wallet's seed byte. That covers
  the hub, the fee wallets, the users, the anchor wallet and the three member keys. So this chain never spends
  another deployment's UTxOs and never co-signs for it;
- ports and run directory.

| Node | HTTP | N2N | Role |
|---|---|---|---|
| A | 7490 | 13760 | proposer and anchor leader (script anchoring v2, pinned identity) |
| B | 7491 | 13761 | member and exit relayer |
| C | 7492 | 13762 | member and settlement owner (`Settle`, `Accept`) |

The threshold is 2 of 3.

## The genesis

- The dedicated vaults: ADA, and USDM (the drill token, julc shards). They are the ones in `DEVKIT_DEMO.md`.
- The open vault, with its parameters derived by `OpenVaultBackend` (`GW_OPEN_BACKEND`, default `aiken`):
  - `open-vault.continuation-floor` is 2,500,000 lovelace (`GW_OPEN_FLOOR`). It is at least the 2,314,470-lovelace
    last-holder minimum at 6,465 lovelace per byte.
  - Three reference scripts: the vault, the exit delegate `e` and the shard.
  - The exit delegate's reward credential is registered (a stake registration of `Script(e)`).
  - 16 shards, bootstrapped after the chain started following L1.
- The observers `deposits`, `payouts`, `shardboot` (each with the `open-vault.*` block), `anchor` (`asset-anchor-v1`)
  and `exitmode` (`asset-exit-mode-v1`), with the matching ledger and executor pins.
- The chain's pinned anchor identity (`anchor-profile.pinned.*`, ADR-065 C2).

## Run it

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/ov-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/ov-dist
export DIST=$(ls -d /tmp/ov-dist/yano-x-jvm-*) RUN=/tmp/ov-demo
qa/harness/asset-gateway/devkit-open-vault-demo.sh start   # deploys on the first run, restarts later
qa/harness/asset-gateway/devkit-open-vault-demo.sh drill   # the OV5 lifecycle; evidence in $RUN/drill.log
```

The first `start` deploys in two phases. If phase 1 fails, a second `start` resumes from phase 1.

1. **Phase 0.** The nodes run L1-only. It funds the hub from DevKit's faucet, then:
   - distributes to the drill wallets;
   - derives the scripts;
   - publishes the reference scripts;
   - registers `e`'s credential;
   - mints USDM.
2. **Phase 1.** The payments chain starts. Then:
   - the node bootstraps the anchor (`POST /app-chain/admin/anchor/bootstrap`, minting the pinned thread);
   - the dedicated and open shards and the exit-mode thread are bootstrapped;
   - the floors are topped up;
   - `user1` to `user4` are registered.

The other commands are `stop`, `status`, `urls` and `reset`, as in `DEVKIT_DEMO.md`. `reset` deletes `RUN`.

## The drill

`drill` runs these steps, each with a PASS or FAIL line:

1. It mints `OVNEW` and `OVHOLD` (the `ovissuer` policy) after genesis.
2. It deposits 50 `OVNEW` to the open vault. The deposit is `UNCREDITED(PENDING_LISTING)` on all three nodes and is in
   `user1`'s held index.
3. Members A and B list `OVNEW` with a threshold `ASSET_REGISTER` through the privileged route
   `POST /api/v1/plugins/org.yanoproject.x.asset-payments/chains/<chain>/payments-governance/commands`.
4. It funds the lane with one `LaneTopUpV1` of 2.5 ADA.
5. `user1` claims the held deposit with `CLAIM_DEPOSIT`.
6. `user1` transfers 10 `OVNEW` to `user2`.
7. `user1` withdraws 20 `OVNEW`. Node C settles it with a `Settle`, and the claim goes to `PAID`.
8. A second held deposit (`OVHOLD`, unlisted) is released with `RELEASE_DEPOSIT`. The depositor's `RefundReleased`
   then lands on L1 (`gw refund-released`, built by `OpenVaultTxBuilder`). A mixed deposit (`OVNEW` and USDM) is
   recorded `MIXED_ASSETS`.
9. It restarts node B. All three nodes then show the same state root at one height, the same genesis id and the same
   capability-manifest digest.
10. It records the domain API views: `info`, the account view with held deposits, and deposit instructions by asset.

On DevKit, a fresh `start` takes about 4 minutes (most of it the first L1 sync), and `drill` takes about 7 minutes.
In the drill, the withdrawal's `Settle` landed about 2 minutes after the reservation, because the claimed deposit was
first accepted into the lane's custody at an anchored height.

## The user's trustless way out

These `gw` commands let a user take their funds out with their own key, from L1 data and proofs served by **any** node
(set `GW_PROOFS=http://localhost:7491/api/v1/app-chain/` to take proofs from node B, for example). The scripts check
every proof against the anchored or frozen root, so the node cannot redirect funds. Wrong data can still make a
command refuse, or a submitted transaction fail and cost its collateral. Without `submit` a command only builds and
prints. A refusal prints `{"refused": "<reason>"}`, exits 3 and submits nothing. `exit-claim` prints the claim's
recipient and amounts before it signs. Point `GW_APP` and `GW_PROOFS` at the same node (your own). Commands such as
`frozen-snapshot` read committed records from `GW_APP` and proofs from `GW_PROOFS`, and a lagging second node only
makes them refuse.

Shard sets are rebuilt from L1 history alone (the L1 node's `txs/{hash}/utxos`), so balance exits and claim exits
need no node index. Proofs can come from a file saved earlier with `frozen-snapshot` (`GW_PROOFS=file:<file>`), so
the exit-mode ways out need no operator node at all once that file exists. A pruning node keeps every proof from the
frozen height on once the ledger has recorded exit mode. Proof pruning is off by default. If you enable it on a chain
with an exit-mode thread, also set `state.proof-pruning.l1-stable-anchor-floor=true`, so the proofs under the live
anchor (relayed and user exits, the censored trigger) are never pruned before exit mode.

| Command | When it works |
|---|---|
| `gw exit-mode` | Always: prints `NORMAL`, or `EXIT` with the frozen height and root. |
| `gw refund-released <tx#ix> [submit]` | `NORMAL`. The deposit was released (`RELEASE_DEPOSIT`) and an anchor covers the release. |
| `gw exit-claim <claimId> <feeWallet> [submit]` | `NORMAL`: the claim is `RESERVED` and anchored, its exit delay (at least 6 h) has elapsed, and the anchored status is `ACTIVE`. `EXIT`: the claim is a reserved user withdrawal in the frozen root. Anyone may pay the fee; the claim's recipient is paid. |
| `gw balance-exit <lane> <user> [holderAccountId] [submit]` | `EXIT`: the account's exit leaf of the lane is in the frozen root, and the user's key is its holder key. The account defaults to the user's own; after an owner rotation name the stable account id. |
| `gw accept-proved <lane> <feeWallet> [submit]` | Either mode: up to 12 outstanding deposits of the lane with `CREDITED` records (frozen root in `EXIT`) become lane custody. The batch is halved on a transaction limit or short funding. Anyone may submit it. |
| `gw consolidate <lane> <feeWallet> [maxInputs] [submit]` | `EXIT`: merges up to `maxInputs` (default 8) of the lane's smallest accepted custody outputs into one. Run it when `balance-exit` refuses for fragmented custody. Anyone may submit it. |
| `gw refund-uncredited <tx#ix> [submit]` | `EXIT`: the deposit's record is `UNCREDITED` in the frozen root. |
| `gw refund-absent <tx#ix> [submit]` | `EXIT`: the deposit has no record in the frozen root. |
| `gw enter-exit-mode stale <feeWallet> [submit]` | `NORMAL`: the live anchor has not moved for `heartbeatTimeoutMs` (72 h here). Anyone may submit it. |
| `gw enter-exit-mode censored <tx#ix> <feeWallet> [submit]` | `NORMAL`: the forced request at `<tx#ix>` is past `forcedDeadlineMs` (72 h) in L1 time and in the live anchor's time, and its record is proved absent under the live anchor's root. |
| `gw enter-exit-mode paused <feeWallet> [submit]` | `NORMAL`: the anchored status is `PAUSED` or `HALTED` since at least `maxPauseMs` (7 d). |
| `gw frozen-snapshot <file> <user>[=<accountId>][,...] <name\|unit\|vault:0\|vault:1\|request:tx#ix>...` | A node serves the frozen height (`EXIT`) or the live anchor's height (`NORMAL`; take it again after each anchor). Saves the status leaf, the holders' exit leaves of those lanes and dedicated vaults, their reserved claims, their refundable deposits' records or absences, every outstanding deposit record of those lanes and vaults, and the records of the named pending forced requests. The dedicated-vault commands (`exit-claim`, `balance-exit 0\|1`, `accept-proved 0\|1`, `refund-*`) then run from the file too. Any proof that cannot be fetched or checked aborts it, and the file is left unchanged. |
| `gw shard-set <shard> [maxSteps]` | Always: the open shard's paid ids rebuilt from L1 history, checked against its live root. It replays only from the last verified set in `$GW_DIR/shard-sets/` while that set is still on the thread. |
| `gw forced-withdraw <holder>[=<accountIdHex>] <vault\|lane> <amount\|ALL> [requester] [payout] [submit]` | `NORMAL`: mints an R1 forced request of the holder's account, funded and signed by the requester (default the holder); the claim pays the payout wallet (default the requester), printed before submitting. After an owner rotation, name the account with `=<accountIdHex>` and sign with the new key's wallet. The ledger records it `RESERVED` with the claim a withdrawal would reserve, or `REJECTED(reason)`. |
| `gw forced-release <tx#ix> [requester] [submit]` | `NORMAL`: the ADR-065 D18 request for a held open-vault deposit (`VaultId` = its `DepositId`, `ALL`); recorded `RELEASED`, then `refund-released`. |
| `gw forced-status <requestId>` | Always: the request's `forced/<requestId>` record and its proof key, from the payments route `forced/{request_id}`. |
| `gw forced-burn <requestId> [feeWallet] [submit]` | `NORMAL`: an anchor covers the record (its inclusion proof); `EXIT`: always. Burns the token, refunds its min-ADA to the requester, and the observed burn prunes the record. |

The requester funds and signs its request alone, from outputs of its own key's enterprise address. For a stake-key
account (credential kind 1) that is the enterprise address whose payment credential is the stake key hash: move a
little ADA there first; a base address's outputs are locked by its payment key, which is not the account's key.

`devkit-open-vault-demo.sh forced` (after `drill`) runs the forced-request steps: a forced withdrawal `RESERVED` then
`PAID`, a `REJECTED(NOT_OWNER)` request, a D18 forced release then `RefundReleased`, and every request's burn pruning
its record; evidence in `RUN/forced.log`.

The full preconditions are in the module README (`capabilities/asset-gateway-cardano/README.md`, "The user's
trustless way out").

What was run live on this chain:
- `exit-mode` answers `NORMAL`.
- `exit-claim` of the drill's PAID claim is refused: "is PAID: nothing is left to exit".
- `exit-claim` of a newly reserved claim, with proofs from node B, is refused: "the exit delay … has not elapsed …
  it can exit from <reservation + 6 h>". The claim is 5 OVNEW with a vaultLovelace of 0.5 ADA. That is below
  `min-queued-vault-lovelace`, so the owner never batches it, and it stays exit-only: run the same command after that
  time to pay it.
- `balance-exit`, `refund-uncredited` and `refund-absent` are refused with "runs only after the domain entered exit
  mode".
- `refund-released` of an unreleased deposit is refused.

`UserExitsTest` (`capabilities/asset-gateway-cardano-support`) builds every one of these transactions and evaluates it
against the applied scripts on both backends. It covers the exit-mode ones, which a devnet cannot reach.
`EnterExitModeTest` evaluates each trigger's `EnterExitMode` against the applied exit-mode thread validator, and uses
its `EXIT` continuation for balance and claim exits on both backends. `ShardHistoryTest` rebuilds a shard set from
the recorded history of real claim exits and a balance exit, and refuses tampered histories.

### Demonstrating a user-run Exit live

Node B relays every matured reserved claim with a proof `Exit` (`exit-relayer.enabled=true`, every 20 s). So the
exit-only claim the drill reserves in step 10 is paid by B about a minute after its 6 h delay, not by the user. To
show the user's own `exit-claim` instead, restart node B with its relayer off before the claim matures:

```bash
source qa/harness/asset-gateway/m4-lib.sh   # with the same DIST, RUN, ports, CHAIN and GW_KEYSET as start
stop_node b; GW_B_RELAYS=false start_node b app
```

Then, after the maturity time the drill prints, run `gw exit-claim <claimId> <feeWallet> submit`. Any wallet with a
pure-ADA output can pay the fee. The claim still pays its own recipient. A later plain `start` regenerates node B's
settings with the relayer on again.

## Not run on DevKit

- **A paid permissionless `Exit`.** The claim must wait out the domain's exit delay. Its on-chain floor is 6 hours
  (`EXIT_DELAY_FLOOR`, ADR-059 D8e), and the ledger's `exit-delay-ms` is bounded to [6 h, 30 d]. The refusal above is
  the live part.
- **The exit-mode drill.** `EXIT` is terminal. The heartbeat, forced-request and pause timeouts the scripts accept are
  at least 24 hours. `devkit-exit-mode-demo.sh` runs drills (1)–(11) on a private Yano devnet L1 whose time advances
  on request (`DEVKIT_EXIT_MODE_DEMO.md`). The in-memory exit-mode tests cover the freeze and the `EXIT` actions:
  - `AssetPaymentsOpenVaultTest` and `AssetPaymentsOpenVaultConformanceTest` (`ledgers/asset-payments/ledger`);
  - `OpenVaultSettlementRuntimeTest` (`capabilities/asset-gateway-cardano`);
  - the open-vault conformance suites in `capabilities/asset-gateway-onchain`.

## Inspect

```bash
qa/harness/asset-gateway/devkit-open-vault-demo.sh status
curl -s localhost:7490/api/v1/plugins/org.yanoproject.x.asset-payments/chains/ov-devkit-open-vault-1/payments/info | jq
GW_DIR=$RUN/gw GW_KEYSET=0x80 GW_L1=http://localhost:7490/api/v1/ GW_APP=http://localhost:7490/api/v1/app-chain/ \
  $RUN/tool/gw claims
```

Where things live:

| Path | Contents |
|---|---|
| `$RUN/gw/deploy.properties` | every derived hash and address, and every transaction id |
| `$RUN/{a,b,c}/` | each node's `chainstate/`, `appchain/` (app-chain state) and log file |
| `$RUN/node-{a,b,c}.log` | node logs |
| `$RUN/node-{a,b,c}.args` | node settings (these contain the fixed devnet keys) |
| `$RUN/drill.log` | the drill's evidence |

The payments client can point at node A:

```bash
cd examples/payments-client
PAYMENTS_NODE_URL=http://localhost:7490 PAYMENTS_CLIENT_PORT=5186 npm run dev -- --strictPort
```
