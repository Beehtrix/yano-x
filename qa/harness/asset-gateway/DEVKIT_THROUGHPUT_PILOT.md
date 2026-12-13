# The DevKit throughput pilot (ADR-059 M4a)

> **Superseded.** The figures below are from the first laptop run (2026-12-02), before compact proposals, propose-on-commit
> and the later throughput work. For current measured throughput, storage and node sizes, see
> [sizing and performance](../../../docs/appchain/deployment/sizing.md). This page is kept for its method.

`devkit-throughput-pilot.sh` measures the asset-payments chain on Yaci DevKit's L1: payment throughput and finality,
deposit and withdrawal latency, the cost of publication (M4a data availability), and node resources. It is for QA
only; every key is a fixed public devnet key. This file is the record of the first run (2026-12-02). Numbers marked
**extrapolation** are not measurements.

## Summary

Measured on one laptop with all three members, the load generator and DevKit on it:

- **Sustained throughput: about 150 payments/s** in both configurations, with every sampled payment `ACCEPTED`.
  (A) held 149.8/s for 6 minutes (54,000 payments); (B) held 149.4/s for 15 minutes (135,000 payments).
  Submit-to-final p50 2.9–3.2 s, p95 6.5–6.8 s, max 8.8–9.9 s. **The knee is 150–175/s**: at 175/s blocks
  stretch to 2.4–2.5 s and p50 reaches 4.0–4.2 s; at 200/s the backlog grows (p95 66 s); at 400/s the node
  saturates and loses payments (below).
- **Publication does not lower payment throughput** (the ramps of (A) and (B) match within noise), but it
  **adds about 20 s to every withdrawal**: reservation to `Settle` on L1 was 21.5 s p50 (21.9 s max) in (A) and
  41.8 s p50 (62.2 s max) in (B). The cause is the anchor's fixed 10 s tick, not the publication work itself, which
  takes about 1–3 s per anchor (below).
- **Deposit**: L1 block to credited on the ledger, p50 4.7–4.8 s, p95 5.4–5.5 s (stability depth 4 at one L1 block
  a second). **Withdrawal**: reservation to `PAID`, p50 26.7 s in (A), 46.9 s in (B) idle and 47.0 s in (B) under
  50 payments/s.
- **Bottlenecks** (evidence below): (1) every REST submission decodes the whole tip block several times for its
  admission checks, so node A's CPU and heap grow with block size: at 400/s offered it used 6 cores and 22 GB of
  heap; (2) payments the node answered 202 for can be silently dropped ("stale sender-seq"): 5,844 beyond the
  knee, and 1 of 30,000 at 50/s, well below it; after the overload the chain idled through 4 view changes until a
  new payment arrived; (3) unpruned MPF history
  costs about 15–17 KB of disk per payment, and RocksDB keeps up to about 10.7 GB of WAL per node; (4) in
  `published`, anchors come every 30 s instead of every 10 s.
- **The committed-root fix (PR #112, not on this branch) moves the knee to about 200/s**: in a side experiment it
  finalized 192.9/s at 200 offered (p95 8.1 s) and halved node A's CPU per payment. At 250/s it still collapses;
  the remaining limit is the serial engine thread (synchronous RocksDB writes and the wallet Ed25519 checks).
- **200M payments a month** is 77 payments/s on average. That is about half of the measured knee, so the average
  fits on this setup; peaks of 3–5× do not (**extrapolation**, see the last section).

## What was run

| | |
|---|---|
| Code | `feat/m4a-integ` at `c6ed1bf6e`: `8fbb7ff62`, then `3f3f08b48` (ADR-059 r29, documentation only) and `c6ed1bf6e` (the publication timing log lines, logging only) |
| ZIP | `yano-x-jvm-0.1.0-pre6.zip`, sha256 `ed987314e9c65a36371a37c69c3b78eb1c0bec8582c44fe245e34e9a34e4a7f2`; Yano `0.1.0-pre20-9370f5a-SNAPSHOT` |
| Load tool | `GatewayDevnet tp ...` (this commit's `GatewayDevnet.java`), report `throughput-pilot-report.py` |
| Machine | Apple M4 Max (12 performance and 4 efficiency cores), 128 GB RAM, macOS 26.0.1, OpenJDK 25.0.2. The three nodes, the load generator and DevKit share this laptop, which also ran about 20 other Yano JVMs (other chains on ports 7470–7551): load average 6–14 before and during the runs |
| L1 | Yaci DevKit `bloxbean/yaci-cli:0.12.0`: 1 s slots, `activeSlotsCoeff` 1.0, so one L1 block per second; epochs of 600 slots; k = 100 |
| Chain | 3 members (A proposes and anchors, B relays exits, C owns settlement), threshold 2. App block interval 1,000 ms, at most 5,000 messages a block, pool 10,000. Script anchor v2, `anchor.every-blocks=1` (anchor as often as L1 allows), heartbeat 2 min. L1 stability depth 4. Dedicated ADA and USDM vaults (julc shards). Receipts kept 365 days. Proof pruning off (the default). Default JVM heap (no `-Xmx`) |
| (A) `retention` | `data-availability.mode=member-retention`, no publication; chain `tp-retention-1`, HTTP 7570–7572 |
| (B) `published` | `published`, two `file` stores (`a`, `b`, local disk), `min-retrievable` 2, K = 1000; chain `tp-published-1`, HTTP 7575–7577 |

## Method

1. **Deploy** (`start`): the three nodes sync DevKit, fund the hub from DevKit's top-up, derive and publish the
   scripts, bootstrap the anchor, the shards and the exit-mode thread.
2. **Prepare** (`prepare`): register `user1`..`user6`; `user1` deposits a float (200 ADA, 9,000 USDM) on L1;
   1,000 load accounts (keys derived from an index; no L1 funds) register; the first 100 get 0.5 ADA and 50 USDM
   each by ledger transfers.
3. **Load** (`ramp`, `sustain`): `tp load` submits signed `TRANSFER` intents to node A's REST API at a fixed offered
   rate (up to 512 in flight, 8 signing threads). Senders are the 100 funded accounts round-robin, recipients spread
   over the 1,000, the asset alternates ADA and USDM, amount 1 base unit. Five receipts a second are followed on the
   receipts route (polled every 200 ms) until indexed: that is the submit-to-final latency (so it carries up to
   200 ms of polling granularity). Throughput is read from the finalized block summaries in the submit window, not
   from HTTP acceptance. Each ramp step is 90 s.
4. **Deposits** (`deposits`): 2 rounds of 5 ADA and 5 USDM deposits from `user2`..`user6`, each followed until its
   ledger record appears. L1 block time is the slot's start (Yaci Store has the slot, not a time).
5. **Withdrawals** (`withdrawals`): 10 withdrawals, ADA and USDM alternately, 15 s apart, each followed: receipt and
   claim, reservation time (the reserving block), the `Settle` transaction's L1 block, and the first poll (500 ms)
   that sees the claim `PAID`. The anchor that covered each reservation is taken from node A's log.
6. **Publication** (B): the leader's and members' new timing log lines (export, write and read-back), checkpoint
   lines, and `tp pubstats` over store `a` (each change set's bytes and entries).
7. **Resources**: every 10 s, each node's CPU time (`ps`), RSS, heap used (`jcmd GC.heap_info`) and app-chain disk
   (`du`), and the load generator's CPU.

```bash
H=qa/harness/asset-gateway/devkit-throughput-pilot.sh
export DIST=<unpacked yano-x-jvm> GW=<gw launcher> CONFIG=retention RUN=<dir>   # or CONFIG=published
$H start && $H prepare && $H sample-start
$H ramp 50 100 125 150 175             # STEP_S=90
SUSTAIN_S=360 $H sustain 150
$H deposits; WD_LABEL=idle $H withdrawals
$H pubstats                            # published only
$H sample-stop; python3 qa/harness/asset-gateway/throughput-pilot-report.py $RUN > report.json
$H stop
```

What actually ran, in order (2026-12-02, 19:12–20:49 +08):

- **(A)**: a 30 s smoke step at 50/s, then 100, 200 and 400/s (the 400/s step overloaded the chain, and the
  remaining steps were cancelled); a restart of the three nodes; 125, 150 and 175/s; 150/s for 360 s; deposits;
  withdrawals. The (B) nodes were stopped meanwhile.
- **(B)**: 50, 100, 125, 150 and 175/s; 150/s for 900 s (the larger state point); deposits; withdrawals; 50/s for
  600 s (to reach the first checkpoint at K = 1000) with 10 withdrawals during it. The (A) nodes were stopped.
- **The fix experiment** (below), on chain (A) with (B) stopped.

## Results

### 1. Payment throughput and submit-to-final latency

Finalized payments per second are counted from the block summaries inside the submit window. Latency is submit to
the receipt being indexed, from the sampled receipts (5 a second). Every sampled receipt was `ACCEPTED`, except in
the 400/s step and one of 3,000 in the sustained 50/s run (lost, see bottleneck 2).

| Offered (payments/s) | (A) finalized/s | (A) block interval | (A) p50 / p95 / max (s) | (B) finalized/s | (B) block interval | (B) p50 / p95 / max (s) |
|---|---|---|---|---|---|---|
| 50 | 48.8 (30 s step) | 0.99 s | 1.0 / 1.4 / 1.6 | 49.7 | 1.06 s | 1.0 / 2.7 / 4.5 |
| 100 | 99.8 | 1.12 s | 1.4 / 4.3 / 5.9 | 99.9 | 1.06 s | 1.2 / 3.5 / 5.6 |
| 125 | 124.1 | 1.17 s | 1.5 / 3.2 / 4.6 | 124.0 | 1.04 s | 1.2 / 2.8 / 4.9 |
| 150 | 149.2 | 1.82 s | 2.5 / 5.0 / 7.0 | 148.2 | 1.81 s | 2.5 / 3.7 / 5.6 |
| 175 | 171.5 | 2.38 s | 4.0 / 5.5 / 6.1 | 170.7 | 2.51 s | 4.2 / 5.6 / 6.6 |
| 200 (A only, warm heap) | 153.5 | 1.29 s, one 4,181-message catch-up block | 2.1 / 65.9 / 71.8 | — | — | — |
| 400 (A only) | 55.8 (3 blocks in 90 s) | 21.6 s | 90.6 / 101.1 / 106.9; 70 of 143 samples never final | — | — | — |
| **Sustained 150** | **149.8** for 360 s (54,000) | 2.05 s | **2.9 / 6.5 / 8.8** | **149.4** for 900 s (135,000) | 2.34 s | **3.2 / 6.8 / 9.9** |
| Sustained 50 (B, after the 150 run) | — | — | — | 50.0 for 600 s (30,000) | 1.14 s | 1.3 / 3.6 / 6.5 |

- The knee is between 150 and 175 payments/s in both configurations. Below it, blocks come every second; from
  150/s the block interval grows (1.8 s, then 2.4 s at 175/s) while node A uses only 1.5–1.9 cores: the per-chain
  pipeline (propose on a 1 s tick, vote, commit) is serial.
- The (A) 200/s and 400/s steps ran right after the 100/s step without a restart; the 125–175/s steps and the
  sustained run came after a restart of the three nodes. The 200/s step's p95 comes from a backlog: its window
  finalized 153.5/s.
- The REST call itself (`POST /app-chain/messages`) took 2–6 ms at p95 below the knee.
- The load generator was not the bottleneck: it offered the exact target rate with no back-pressure in every step
  up to 175/s, using 0.05–0.13 cores (0.5–1.1 CPU-s per 1,000 payments).
- Even at 100/s, p95 rose to 4.3 s: twice in 90 s a block took 2.3–2.8 s to commit, both times during an anchor
  round and its L1 confirmation (node A's log, 19:25:47 and 19:26:47). This was not investigated further.

### 2. Deposits (20 per configuration, ADA and USDM)

| | (A) p50 / p95 / max | (B) p50 / p95 / max |
|---|---|---|
| Submit to L1 block | 0.3 / 1.0 / 1.0 s | 0.4 / 0.6 / 0.9 s |
| L1 block to credited (ledger record seen) | **4.8 / 5.4 / 6.1 s** | **4.7 / 5.5 / 5.6 s** |
| Submit to credited | 5.0 / 6.3 / 6.4 s | 5.0 / 6.2 / 6.5 s |

All 40 deposits were `CREDITED`. The L1 stability depth is 4 blocks, at one block a second.

### 3. Withdrawals (10 per row, 3 ADA and 1 USDM alternately)

| Stage, p50 / max | (A) idle | (B) idle | (B) under 50 payments/s |
|---|---|---|---|
| Reservation to the covering anchor confirmed (node A's log) | 4.8 / 10.0 s | 27.9 / 42.3 s | 23.0 / 39.1 s |
| Anchor confirmed to `Settle` in an L1 block | 15.9 / 19.9 s | 14.9 / 19.9 s | 8.9 / 20.9 s |
| **Reservation to `Settle` on L1** | **21.5 / 21.9 s** | **41.8 / 62.2 s** | **41.8 / 45.6 s** |
| `Settle` to `PAID` seen | 5.2 / 5.9 s | 5.2 / 5.6 s | 5.2 / 5.6 s |
| Reservation to `PAID` | 26.7 / 27.7 s | 46.9 / 67.4 s | 47.0 / 50.9 s |

All 30 were `PAID`. **What publication adds to reservation-to-`Settle`: about 20 s at p50 and up to 40 s**, all in
the anchor stage. The settlement executor's own wait after the anchor (about 15 s) is the same in both. In (A) the
owner submitted each `Settle` about 21 s after the reservation; the transaction was in the next L1 block.

### 4. Publication (B only)

| Measure | Value |
|---|---|
| Change sets | 85 published to both stores, all read back from 2 stores; 0 failures, 0 mismatches |
| Change-set size per anchor | p50 669 KB, p95 1.29 MB, max 1.37 MB; p50 10,597 entries, p95 21,289 |
| Change-set size per payment | 247 B (3.5 entries) in the first half of the 150/s run, 276 B (4.5 entries) in the second |
| Leader: export | p50 597 ms, p95 1,235 ms, max 1,646 ms |
| Leader: write and read back (2 `file` stores) | p50 22 ms, p95 62 ms, max 142 ms |
| Leader: total publication | p50 641 ms, p95 1,267 ms, max 1,661 ms |
| Member verification (its own export plus read-back) | p50 1,071 ms, p95 3,394 ms, max 5,773 ms (168 checks by B and C) |
| Checkpoint (K = 1000; anchored height 1009, after about 260,000 payments) | 1 part, 68,531 entries, 4.96 MB; export, publish and read-back 3.1 s on the leader, 3.1–3.6 s on the members; attested on L1 17.5 s later |
| Store size at the end | 67.3 MB per store: 84 change sets (62.3 MB) and the checkpoint, about 300 B per payment |
| Anchor cadence | **every 30.0 s** (p50; p95 31.0 s), 15 blocks per anchor (p50); (A): every 10.0 s, 4 blocks |
| Anchor fee | 0.359 ADA with the publication pointer; 0.352 ADA without |
| Receipt record (side store), logical | 141–204 B per receipt (p50 142 B), from the proofs' record CBOR |

**The larger state point.** Between the first half of the 150/s run (state after about 50,000 payments) and the
second half (about 180,000), the change set per anchor grew from 0.90 MB to 1.20 MB, its bytes per payment from
247 to 276, the leader's export from 504 to 989 ms and the members' verification from 857 to 1,969 ms (per-anchor
means). Export cost per payment grew from 0.14 to 0.23 ms. The checkpoint stays small because this workload has only
1,000 accounts and 2 assets; its 68,531 entries were not broken down by kind.

**Why anchors take 30 s in (B).** The script anchor service runs on a fixed 10 s tick
(`AppChainSubsystem.scheduleIntegration`). In `published` each anchor needs three ticks. One example (heights
642..649, node A and B logs, 20:20):

| Time | Event |
|---|---|
| 20:20:12.1 | previous anchor confirmed |
| 20:20:23.4–24.3 | tick: the leader exports and publishes 641..649 (886 ms + 21 ms) |
| 20:20:31.9 | next tick: co-sign round started; the members answer "publication check pending … own change set being exported" |
| 20:20:34.2 | member B's export and read-back done (2,229 ms) |
| 20:20:41.9 | next tick: sign request repeated, witnesses 2/3 and 3/3, transaction submitted |
| 20:20:42.0 | confirmed |

The work takes 1–4 s; the waiting is two extra ticks. In (A) the members sign within the round's first request
(round start to submission p50 6 ms), so anchors follow every tick.

### 5. Resources (all three nodes on one laptop)

Per 1,000 finalized payments, from the sustained runs (CPU time from `ps`; heap from `jcmd`; disk from `du`):

| | (A) node A | (A) B, C | (B) node A | (B) B, C |
|---|---|---|---|---|
| CPU | 10.3 CPU-s | 3.1 CPU-s | 12.0 CPU-s | 3.6 CPU-s |
| Average cores at 150/s | 1.47 | 0.45 | 1.74 | 0.52 |
| Heap used (min–max) | 0.3–2.0 GB | 0.1–0.8 GB | 0.3–2.5 GB | 0.1–1.5 GB |
| RSS max | 3.7 GB | 1.6 GB | 4.1 GB | 2.6–2.7 GB |
| App-chain disk growth | 39.8 MB | 39.1 MB | 41.7 MB | 41.5 MB |

Node A is the proposer and the REST ingress, so it does the admission checks. The disk growth is mostly the
RocksDB write-ahead log and unpruned MPF history:

- **SST at the end**: (A) 1.96 GB per node after about 130,000 payments; (B) 3.67 GB after about 219,000. Both are
  about 15–17 KB per payment, almost all in the `mpf_nodes` column family (1.46 of the first 1.5 GB in (A)). Every
  historical root stays provable, because proof pruning is off by default.
- **WAL**: (A) 2.0 GB, (B) 4.6 GB per node, and still growing. The ledger's RocksDB has `max_total_wal_size=0`
  with 21 column families of 2 × 64 MB write buffers, so RocksDB only forces a flush at about 10.7 GB of WAL.
- The publication spool was 7.5 MB per node.

## Bottlenecks and problems found

1. **Admission decodes the tip block per state read** (performance). Every REST submission
   (`AppLedgerRuntime.validateLocalSubmission`) runs topic write rules and the ledger's `admitIntent` and owner
   checks. Each state read goes through `AppLedgerStore.stateGetAtHeight` → `rootMatchesHeight` and
   `MpfAuthenticatedStateBackend.snapshot`, and both decode the whole tip block (`AppBlockCodec.deserialize`) to read
   its state root, plus `captureCommittedState`. The cost grows with block size, so it feeds itself beyond the knee.
   Evidence: three `jstack` samples of node A at 400/s (`retention/pilot/jstack-a-{1,2,3}.txt`): the top RUNNABLE
   frames are `AppLedgerStore.getMeta`, `.block`, `captureCommittedState` and CBOR decoding under
   `ExpiringQueryContext.get` from `TopicWriteRules.check`, `AssetPaymentsKernel.admitIntent` and `.authorize`;
   node A used 6.0 cores and 22.8 GB of heap. This is the first bottleneck of the 2026-11-25 throughput study, and
   PR #112 (commit `593250290`, `AppLedgerStore.committedStateRoot`) fixes it; that fix is not on this branch.
   The fix experiment below measures it on this ledger.
2. **Accepted payments can be lost, and overload idles the chain** (correctness). At 400/s offered, node A
   answered 429 ("pending pool is full") to 22,198 submissions, which is the intended back-pressure, and 202 to
   11,505. Of all payments node A accepted with 202 during the run, 5,844 never reached a block: node A's log has
   5,844 "dropped: stale sender-seq" lines (35,374 messages finalized against 41,212 submitted). The chain then
   committed height 191, rejected proposals that "replay an already-finalized message identity", and went through
   views 1–4 at height 192 over 2.5 minutes with no proposal, until a new payment arrived and was committed at once.
   It also happened once below the knee: in (B) at 50/s, a payment submitted at 20:37:07.965 and answered 202 was
   dropped at 20:37:10.077 as "stale sender-seq 1796212928489 (floor 1796212928490)" on all three nodes; its
   receipt never appeared. The cause is visible in the code: node A numbers each REST submission
   (`AppLedgerRuntime`, `senderSeq.incrementAndGet()` when the message is built) before admission and pooling, so
   with concurrent submissions seq N+1 can be pooled, proposed and finalized before seq N; the proposer then drops
   N because it is at or below the sender's finalized floor (`AppChainEngine`, "Sender-seq replay floor"), even
   with `message.enforce-sender-seq` off. A client that got 202 must therefore look up its receipt and resubmit.
   This matches the "gaps in a sender's gossip become permanent loss" finding of the same study (ADR-060 and
   PR #114 address the gossip side; neither is on this branch). Not fixed here: the replay floor is a consensus
   rule, so the change is not small.
3. **The anchor tick makes publication cost 20 s per withdrawal** (latency). See "Why anchors take 30 s in (B)".
   Two small changes would remove most of it: run the next anchor tick as soon as the leader's publication job is
   `READY`, and repeat a sign request soon after a member answered "pending" (members could also start their export
   when the advance is committed, not when asked). Not changed here.
4. **Disk** (operations). Unpruned MPF history costs about 15–17 KB per payment per node, and the WAL can reach about
   10.7 GB per node. Setting `max_total_wal_size` on the ledger's RocksDB (for example 512 MB to 1 GB) would bound the
   WAL; MPF reachability pruning (`state.proof-pruning.*`, off by default at the time of this pilot; the opt-in `prune-proofs`
   and `prune-history` storage tiers of ADR-071 D9 now prune) bounds the history. Neither was tried here.
5. **Short commit stalls during anchor rounds** (latency, not root-caused). See section 1.

## The committed-root fix experiment

A side experiment, **not** the branch under test: the same chain (A) restarted on a build of `c6ed1bf6e` plus the
committed-root part of PR #112's commit `593250290` (`AppLedgerStore.committedStateRoot`, its use in
`captureCommittedState`, `rootMatchesHeight` and the MPF and JMT backends' `snapshot`, and its
`PreparedStateCommitRuntimeTest`, 7 tests passing), ZIP sha256
`eff40aecc45c6dc1133dccbf33fa158199cacc76117dac6a1750cbd25f9ce98b`. It was built in a scratch worktree and is not
committed here. Each step lasted 90 s, after a restart; the ramp was stopped after 250/s.

| Offered | Finalized/s | Block interval | Largest block | p50 / p95 / max (s) | Node A CPU per 1,000 | Node A heap max |
|---|---|---|---|---|---|---|
| 150 | 148.0 | 1.76 s | 553 | 2.5 / 4.9 / 6.0 | 5.5 CPU-s (was 9.1) | 0.6 GB (was 1.6) |
| 200 | **192.9** | 1.33 s | 1,003 | 1.9 / 8.1 / 10.5 | 5.0 CPU-s (was 12.7) | 1.4 GB (was 2.3) |
| 250 | 89.5; 7,631 answered 429 | 13.6 s | 5,000 | 68.4 / 102.7 / 108.4 | — | — |

The fix removes the admission cost: node A's REST threads no longer show in `jstack`. The engine thread is then the
limit. In 40 samples of it at 200/s (`retention/pilot-fix/jstack-engine-a.txt`): 14 waiting (between ticks and
votes), 9 in `AppLedgerStore.metaPutBytesSync` (synchronous RocksDB writes from `AppChainEngine.handlePrepared` and
`enterCommit`), 10 in `WalletEd25519.verify` (the JDK's Ed25519, one per intent, from
`AssetPaymentsKernel.authorize` and `validateForBlock` during block processing), and the rest in MPF reads. At 250/s
the backlog filled 5,000-message blocks, each took about 13.6 s, and the chain went through view changes and dropped
23 more accepted payments as stale before it idled; a new payment restarted it at once, as in the 400/s step.

## What it means for 200M payments a month (extrapolation)

These are extrapolations from the measurements above, not measurements.

- **Average load**: 200,000,000 / (30 × 86,400 s) = **77 payments/s**. That is about half of the measured
  sustained 150/s on this laptop, so the average fits with about 2× headroom in both configurations.
- **Peaks** of 3–5× the average (230–390/s) are above the knee of this build. The committed-root fix (above)
  raises the knee to about 200/s, which covers about 2.5× the average. Beyond that, the serial engine needs work:
  verifying the intents' wallet signatures off the engine thread (in parallel, as PR #112 does for block
  envelopes), batching the synchronous consensus writes, and proposing on commit rather than on a 1 s tick. The
  overload behaviour (bottleneck 2) must be fixed before peaks can be allowed to
  exceed the knee at all, since today it loses accepted payments.
- **Nodes**: one laptop ran all three members and DevKit beside about 20 other JVMs. Dedicated hosts give each member
  its own cores, but the proposer's pipeline is serial, so throughput does not scale with cores; the per-node
  numbers above (node A about 10–12 CPU-s and members 3–4 CPU-s per 1,000 payments) mean about 0.8–0.9 of a core for
  node A and 0.3 for each member at 77/s.
- **Disk per node per month** at 200M payments: unpruned MPF history at 15–17 KB per payment is about **3.0–3.4 TB a
  month**, which needs proof pruning in production. Receipt records at about 142–204 B logical are about
  **30–40 GB a month** before index and compression overhead (ADR-059 plans about 80 GB).
- **Published data**: about 250–300 B of change set per payment is about **50–60 GB a month** per store before
  cleanup, and a change set of about 1.2 MB every 30 s at 150/s; at 77/s and one anchor every 30 s it would be about
  0.6 MB. ADR-059's planning figure is 21 MB per 10-minute anchor, which at 77/s is 46,000 payments and, at the
  measured 276 B per payment, about 13 MB.
- **Withdrawals**: reservation to `PAID` is about 27 s in `member-retention` and 47 s in `published` at any of these
  rates; it is set by anchor cadence and L1 stability, not by load.
- **L1 cost of anchoring**: anchors cost about 0.35 ADA each and follow the cadence, not the volume. One every 10 s is
  about 3,000 ADA a day; one every 30 s about 1,000 ADA a day. A production chain would anchor less often, which
  lengthens withdrawals accordingly.

## Raw data

Everything is in `/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/throughput/`:

| Path | Contents |
|---|---|
| `retention/pilot/`, `published/pilot/` | per-step `load-*.json` (generator summary), `samples-*.jsonl` (each followed receipt), `blocks-*.jsonl` (finalized blocks), `steps.jsonl` (one line per step), `resources.tsv` (10 s samples: time, node, CPU %, CPU time, RSS KB, heap used, app-chain disk KB, height), `deposits.jsonl`, `withdrawals-*.jsonl`, `jstack-a-*.txt` (A, 400/s) |
| `published/pilot/` | `pubstats.jsonl` (store `a`), `pub-leader.log`, `pub-member-{b,c}.log`, `pub-checkpoints.log`, `anchor-a.log`, `publication-per-anchor.jsonl` |
| `retention/pilot-fix/` | the fix experiment's steps, samples, blocks and resources |
| `*/node-{a,b,c}.log.gz` | node logs |
| `*/report.json` | `throughput-pilot-report.py` output |
| `retention/pilot-fix/` | also `jstack-a-*.txt`, `jstack-engine-a.txt` (40 samples of the engine thread) and `committed-root.patch` |
| `console/` | the console output of each command, and both ZIP build logs |

`v0-withdrawals-idle-paid-times-invalid.jsonl` (A) is a first withdrawal run whose `PAID` times are wrong (the tool
then followed claims only after all ten were submitted; fixed); its reservation-to-`Settle` times match the rerun.
`v0-withdrawals-load-no-balance.jsonl` (B) was refused `INSUFFICIENT_BALANCE` because it ran before the deposits.
