# The exit-mode drills (ADR-059 M4a drills 1–11)

`devkit-exit-mode-demo.sh` runs the M4a exit-mode drills on fresh payments chains, one chain per trigger, since exit
mode is terminal. It is for QA only. Every key is a fixed, public devnet key.

## Why the L1 is not Yaci DevKit

The escape hatch's timeouts are script parameters with on-chain bounds (ADR-059 D8g §8):

| Parameter | Shortest the scripts accept |
|---|---|
| `heartbeatTimeoutMs` (trigger a) | 24 h |
| `forcedDeadlineMs` (trigger b) | 24 h |
| `maxPauseMs` (trigger c, and a claim's maximum age) | 72 h |
| `exitDelayMs` | 6 h |

Yaci DevKit's L1 runs on the wall clock and cannot move its time forward, so a drill on DevKit waits a full day for
triggers (a) and (b) and three days for (c). These drills therefore run on a **private Yano devnet L1** whose block
producer advances L1 time on request (`POST /api/v1/devnet/time/advance`, empty blocks, one every 200 slots). The
scripts, their parameters and their bounds are unchanged: the drills use the shortest timeouts the scripts accept and
advance L1 time past them. DevKit is not used, and nothing on it is touched.

Each chain has four nodes. **L** produces the L1 and runs no app chain, so "every operator offline" leaves the L1
running. **A** proposes and anchors, **B** relays exits, **C** owns settlement; A, B and C are L1 clients of L. The
threshold is 2 of 3.

| Kind | Trigger | Drills | Vaults | HTTP L/A/B/C | N2N L/A/B/C | Keyset |
|---|---|---|---|---|---|---|
| `stale` | (a) stale anchor | 1, 4, 5, 7, 8, 9, 10 | ADA, USDM (dedicated), open-vault lane `OVX` | 7540–7543 | 13840–13843 | `0x90` |
| `censored` | (b) censored request | 2, 11 | ADA, USDM (dedicated) | 7544–7547 | 13844–13847 | `0xa0` |
| `paused` | (c) prolonged pause | 3, 6 | ADA, USDM (dedicated) | 7548–7551 | 13848–13851 | `0xb0` |

On this time-advanced L1 the members bound co-signed `Settle` and `Accept` bodies by their wall clock, which
the L1 has left behind, so after an advance only the proved paths (proved `Accept`, `Exit`, the user's exits) work.

Settings on every chain: 1 s L1 slots and one-hour epochs; the anchor advances every app block with a 2-minute
validity window; `yano.utxo.rollbackWindow=5000000`, so spent outputs stay readable across the advanced days (the
L1-only shard rebuild resolves every shard spend back to its bootstrap).

## Launch rule: no domain parameters before the nodes follow L1

The forced inbox's policy follows from the domain parameters, and a request needs no anchor to mint. L1 delivery
starts at a node's tip with no backfill, so a request minted before the chain follows L1 is never recorded, and
after `forcedDeadlineMs` anyone can end the domain with it by trigger (b) (ADR-059 R5, I24). Derive and publish the
domain parameters only once the nodes follow L1 (here phase 0 derives them on a private L1 and nothing outside the
script knows them until the chain follows L1 in phase 1).
Every node that settles or anchors refuses to start, before the chain's first anchor, while the inbox holds any
request with no committed record; after launch, a request unrecorded past the stability window plus 10 minutes is
an error at startup and in every reconciliation pass's outcome. If it fires at launch, redo the ceremony with fresh seed
outpoints, which give a new inbox policy.

## Fee wallets before a mass exit

Each `Accept` or `Exit` spends up to three of its fee wallet's outputs into one change output and holds them until
L1 passes its TTL. Fan every fee wallet that relays or accepts out to at least 16 outputs per vault (one per shard
lane) before a mass exit, or it builds one transaction per validity window. `gw pay-many <wallet> <wallet> <n> <ada>`
does it in one L1 transaction; a devnet faucet's direct credit is visible only to the faucet node.

## Run it

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/xm-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/xm-dist
export DIST=$(ls -d /tmp/xm-dist/yano-x-jvm-*)
for k in stale censored paused; do
  KIND=$k RUN=/tmp/xm-$k qa/harness/asset-gateway/devkit-exit-mode-demo.sh start   # deploy
  KIND=$k RUN=/tmp/xm-$k qa/harness/asset-gateway/devkit-exit-mode-demo.sh drill   # evidence in RUN/drill.log
done
```

`step <function>` runs one stage of the stale drill (`stale_prepare`, `stale_freeze`, `stale_exits`, `stale_final`),
`status` prints the L1 time against the wall clock and each member's state, `stop` keeps the state, and `reset`
deletes `RUN`.

## What each kind does

### `stale` (trigger a)

1. 39 accounts register (`user40` stays unregistered). An open-vault lane `OVX` is listed by a threshold
   `ASSET_REGISTER` and funded.
2. Deposits, each accepted on its own (`accept.max-batch=1`, `accept.max-proved-batch=1`), so custody stays many
   outputs: USDM by every account, ADA by user1–8, `OVX` by user1–3, and 360 deposits of 1.5 ADA by user9–11; 40
   lovelace-only top-ups at the USDM vault.
3. The owner C stops and B restarts without its relayer. Five withdrawals (two USDM, two ADA, one `OVX`) stay
   `RESERVED`; deposits of user5–7 and user2's `OVX` deposit stay `CREDITED` but unaccepted; `user40`'s USDM deposit
   is `UNCREDITED(UNKNOWN_BENEFICIARY)` and user3's unlisted `OVH` deposit is held (`PENDING_LISTING`).
4. **Drill 1.** A, B and C stop. `EnterExitMode(stale)` is refused before the timeout. L1 time advances 24 h + 10 min,
   and a third party enters exit mode.
5. A restarts alone and serves the frozen root. `frozen-snapshot` saves every account's proofs.
6. **Drill 7.** The `UNCREDITED` USDM deposit and the held lane deposit are refunded; refunds of a `CREDITED` deposit
   are refused.
7. **Drill 5.** `settle-probe` builds a co-signed `Settle` against the `EXIT` thread and asks the L1 node to evaluate
   it: the vault script rejects it. The owner C restarts; its `Settle` executor stops on the recorded freeze.
8. **Drill 1, node side (M4a relaying).** C's batcher proves the `CREDITED` deposits under the frozen root; B restarts
   with its relayer and pays every reserved claim from the frozen root.
9. **Drills 8 and 4.** Two holders whose escape ids share a shard redeem their USDM balances with A, B and C offline,
   from the snapshot file and the L1-only shard rebuild; a second `BalanceExit` of one of them is refused.
10. **Drill 9.** `gw mass-exit 1 <holders>` exits every remaining USDM holder, measured (below).
11. **Drill 1, completion.** The ADA and `OVX` holders exit.
12. **Drill 10.** user11's ADA balance, 120 accepted outputs of 1.5 ADA once the large outputs have left, is refused as
    too fragmented; `consolidate` merges the vault's 30 smallest outputs (40 measured 16,566,135 memory units, above
    the 16,500,000 limit); the balance exit then succeeds. The last ADA holder does the same until the vault holds only
    its floor.

### `censored` (trigger b)

Every operator runs its forced observer on another policy, so no request is ever recorded: censorship by every
operator (R3 never runs). A node that settles must watch the pinned inbox (FW1), so no node settles on this chain.

1. Four accounts register and deposit USDM.
2. user1 posts three forced withdrawals; none is recorded at the anchored height.
3. **Drill 2.** Trigger (b) is refused within the deadline. L1 time advances 24 h + 10 min, an app block makes the
   leader anchor again, and trigger (b) enters exit mode.
4. **Drill 11.** The three requests are burned in one transaction, with one refund of their summed lovelace.

### `paused` (trigger c)

1. Four accounts register and deposit USDM. B's relayer is off.
2. Claim X is reserved with 0.5 ADA of vault lovelace, below `min-queued-vault-lovelace`, so it is never batched.
3. A forced request R is recorded `RESERVED`.
4. **Drill 6.** `PAUSE` (t1), `RESUME`, `PAUSE` again (t2). L1 time advances into [t1 + 72 h, t2 + 72 h): trigger (c)
   is refused, because the pause restarted at t2. L1 time then advances past t2 + 72 h and past X's maximum age; the
   user's `Exit` of X, in `NORMAL`, proves the `PAUSED` status leaf, which is ignored at maximum age.
5. **Drill 3.** Trigger (b) with the processed request R is refused (no absence proof: the ledger recorded it), with
   its deadline long past and the anchor fresh.
6. **Drill 6.** Trigger (c) enters exit mode.

## Published state (`gw publication`, ADR-059 D8g §7)

On a chain in `published` mode, `gw publication` reads the label-7015 pointers of the anchor thread on L1 (through
`GW_INDEXER`, a Blockfrost-compatible API that serves `txs/{h}/cbor` or `txs/{h}/metadata/cbor`; the Yano node's own
`/api/v1/` serves neither) and checks every published object against them. Stores are `--store file:<dir>`,
`--store http(s)://<read-base-url>/` or `--store ipfs:<gatewayUrl>`, repeatable, or `GW_PUBLICATION_STORES`.

- `gw publication verify [<dir>] --store ...` rebuilds the live anchor's root (in exit mode, the frozen root) from
  the newest attested checkpoint that verifies plus the change sets after it, and prints `matchesL1Datum`
  (and `matchesFrozenRoot`); it exits 1 when the rebuild does not verify. Each object is served by the first store
  whose bytes match L1, so a damaged mirror is skipped. `K` is read from the domain API's trust view, else
  `--checkpoint-interval`. The rebuild keeps its trie nodes and disclosed entries in scratch files under `GW_DIR`.
- `gw publication fetch <dir> --store ...` copies every change set and attested checkpoint L1 names into `<dir>`
  (file-store layout), each checked against L1 before it is written, then verifies the same target from `<dir>`
  alone, and exits 1 when that does not verify.
- `gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 --store file:<dir> ...` is a dry run that prints
  what it would keep and delete; `--yes` deletes. It refuses in exit mode, with fewer than two kept checkpoints, when a
  kept checkpoint does not verify from `--min-retrievable` distinct stores, or when the newest kept one's attestation
  has been L1-stable (past the deployment's stability depth) for less than 7 days (L1 time).
  - Stores are counted by canonical identity: a file store by its real path (a symlink or `./` names the same
    store), a remote one by its normalized URL.
  - It deletes only checkpoints older than the oldest kept one and change sets whose root precedes it, never an
    object the retained history still needs (a transition that recurs after the oldest kept checkpoint is one file),
    and only from `file:` stores.
  - With `--yes` it reads the exit-mode thread on L1 again right before deleting and every 8 deletions, and stops
    (`stopped`) on any change.
- `gw publication self-test` checks these rules offline: on a synthetic thread, and on a synthetic published chain
  with real objects in scratch file stores (a damaged first mirror, store aliases, a recurring transition, the
  stability rule, exit mode during cleanup, a real deletion, fetch, and a restore through an in-process IPFS gateway
  alone).

## The record of the run (2026-12-02)

Distribution built from this branch (Yano `0.1.0-pre20-9370f5a-SNAPSHOT`). Evidence: `RUN/drill.log` of each chain,
with `mass-exit.json`, `balance-exit-budgets.jsonl` and `frozen-snapshot.json` beside it.

| Drill | Result | Chain | Evidence |
|---|---|---|---|
| 1 | PASS | `xm-stale-2` | `EnterExitMode(stale)` refused before the timeout ("becomes stale at … (heartbeat timeout 24 h)"), then `e9fcefa3…` after a 24 h 10 min advance, frozen height 157, root `6e7a2b3e…`. The owner proved 7 `CREDITED` deposits under the frozen root (`accepted (proved, exit mode)`, e.g. `b111edc1…`); B relayed all 5 reserved claims (2 USDM, 2 ADA, 1 `OVX` lane) from the frozen root (`673c3391…`, `383becc1…`, `c7ab86b5…`, `c2d54473…`, `5b1eb13f…`), each `PAID` in committed state; every account's balance exited. End state: ADA vault 2 ADA (its floor); USDM vault no tokens and 122 ADA (the 2 ADA floor plus 40 donated top-ups, unattributed); open vault 2.5 ADA (the lane floor). |
| 2 | PASS | `xm-censored-1` | Three requests never recorded (every operator's forced observer on another policy); trigger (b) refused within the deadline; after the advance and one anchor, `EnterExitMode(censored)` `66f10e1d…`, frozen height 12. |
| 3 | PASS | `xm-paused-1` | Request `ef93e2ac…` recorded `RESERVED`; 78 h later, with the anchor fresh, trigger (b) refused: "no absence proof under the anchored root … the ledger recorded it". |
| 4 | PASS | `xm-stale-2` | A second `BalanceExit` of user29: "this balance has already exited: its escape id is on L1". |
| 5 | PASS | `xm-stale-2` | `settle-probe`: the L1 node's evaluation of a co-signed `Settle` against the `EXIT` thread fails in the vault script; the owner logs "Settle stops: the ledger has recorded the exit-mode freeze". |
| 6 | PASS | `xm-paused-1` | `PAUSE` t1, `RESUME`, `PAUSE` t2 (188 s apart); at L1 time t1 + 72 h + 94 s trigger (c) refused ("the pause becomes prolonged at t2 + 72 h"); X (reserved before the pause) paid by the user's `Exit` in `NORMAL`, proving the `PAUSED` leaf (`e11f1d7e…`); `EnterExitMode(paused)` `40a0e533…`. |
| 7 | PASS | `xm-stale-2` | `UNCREDITED(UNKNOWN_BENEFICIARY)` USDM deposit refunded (`be38f331…`, exact value back) and the held lane deposit (`b8612871…`); refunds of a `CREDITED` deposit refused ("is CREDITED at the frozen root: it is custody"). |
| 8 | PASS | `xm-stale-2` | user29 and user34 (shard 0) exited with A, B and C stopped, proofs from `frozen-snapshot.json`, shards rebuilt from L1 (`c8c2af86…`, `563a0d80…`). |
| 9 | PASS | `xm-stale-2` | Measured, below. |
| 10 | PASS | `xm-stale-2` | user11 refused as fragmented (28,897,661 memory units); one `Consolidate` of 30 outputs (`1332dabe…`); exit `3eec189d…` with 27 vault inputs. The last holder (300 ADA over 201 outputs): six `Consolidate`s, then `415666a1…`. |
| 11 | PASS | `xm-censored-1` | One burn `a7a19e35…` of three requests: inbox inputs 3 × 1,814,510 lovelace, one refund output of 5,443,530 to the requester. |

CIP-113 vaults were not covered: this harness deploys dedicated vaults and the open vault only.

### Measured budgets (execution units as the L1 node evaluated them)

Conditions: the frozen state of a chain at height 157 with 39 accounts, 3 vaults and lanes, and over 400 deposit
records; single-key MPF proofs at that size.

| Transaction | Size | Memory | CPU steps | Fee |
|---|---|---|---|---|
| `BalanceExit`, dedicated USDM, one vault input | 1,747–1,821 B | 1.76–1.86 M (vault 1.41 M, shard 0.34–0.45 M) | 535–563 M | 0.68 ADA |
| `BalanceExit`, 35 holders of `mass-exit` (1–3 vault inputs) | 1,637–2,086 B | 1.74–2.56 M, mean 2.17 M | 530–793 M | 0.67–0.75 ADA |
| `BalanceExit`, 27 vault inputs (after one consolidation) | 3,030 B | 11.78 M | 4.38 G | 1.59 ADA |
| `BalanceExit`, open-vault lane (delegated) | 3,074 B | 2.27 M | 825 M | 0.84 ADA |
| `Consolidate`, 30 inputs | 2,117–2,154 B | 11.6–11.8 M | 4.4–4.5 G | 1.47 ADA |
| `Exit` of one claim, `NORMAL`, at maximum age | 2,050 B | 2.42 M | 726 M | 0.74 ADA |
| `RefundUncredited`, dedicated | 1,324 B | 0.93 M | 274 M | 0.52 ADA |
| `EnterExitMode` | 8,145–8,561 B | 0.36–0.70 M | 104–207 M | 0.54–0.59 ADA |
| burn of three forced requests | 11,384 B | 2.16 M | 655 M | 0.83 ADA |

Protocol limits of this devnet: 16.5 M memory and 10 G steps per transaction; 72 M memory, 20 G steps and 90,112
bytes per block.

### Mass exit (drill 9)

Method: `gw mass-exit 1 <37 holders>` queues the holders by escape shard. Each round builds, for every shard with a
holder waiting, that holder's `BalanceExit` on the shard's live output, with custody no other exit of the round spends
(the best-fitting output holding the asset, then lovelace-only outputs for the continuation floor), each signed and
paid by its holder; the whole round is submitted at once, and the next round starts when every transaction is on L1.

Result: 35 of 37 holders exited in 9 rounds, 9 blocks and 10 s; 15 of the 16 shards had holders; the most exits in one
block was 12 (blocks: 12, 8, 5, 4, 2, 1, 1, 1, 1); each exit was on L1 about 1 s after submission. The other two
holders had no pure-ADA output for their fee; they exited later.

What bounds it:
- **Shards.** One spend per shard per block: at most 16 exits per vault per block, and a shard's next exit waits for
  the block that holds the previous one. The last rounds were single holders left on the busiest shards.
- **Custody.** Exits in one block must spend different custody outputs. In round 1, 15 shards had a holder but free
  custody covered only 12: the vault held 34 accepted outputs holding USDM for 37 holders. Holders that build independently, each
  choosing the largest outputs, contend for the same ones and must rebuild.
- **Block budget.** Not binding here: at 2.2 M memory, 0.66 G steps and 1.9 KB per exit, a block holds about 32
  exits by memory, 30 by steps and 47 by size, so the 16 shard lanes bind first.
