# ADR-071 M6: storage tiers, scaled-down qualification (T16, T1/T15 after, replay)

Local, scaled-down runs of the M6 qualification. The full-size runs (T15 at 500 M entries, T16 at 250 M payments on
1 M accounts, T18 on the WAN cluster) are not recorded here; [the last section](#what-remains-for-qualification)
lists them with their commands. Raw reports: [`t16-full.json`](t16-full.json), [`t16-pruned.json`](t16-pruned.json),
[`t16-archive.json`](t16-archive.json), [`t1-archive.json`](t1-archive.json), [`t1-full.json`](t1-full.json)
(`<work>` stands for the local work directory).

> **Tier names.** These runs were recorded before the tier set changed (ADR-071 r4.6). The measured `full` tier
> pruned trie versions and block bodies; it no longer exists. Its trie-version numbers (node SST, prune rate, ms per
> payment) are what `prune-proofs` does, but `prune-proofs` keeps every block body. The measured `pruned` tier is
> today's `prune-history`. The raw reports keep the names they were recorded with. A scaled `prune-proofs` T16 run
> is listed under what remains.

## What is measured, and how

`LiveStateCostBenchmark` (asset-payments ledger tests, the M0 harness) applies owner-signed USDM transfers through the
production commit path to one RocksDB store. M6 adds a storage tier to every mode (`-Padr071Tier`, default `archive`
for T1 and T15, which is the M0 behaviour) and a T16 mode. After every window of blocks the harness runs the tier as a
node's schedules would: an anchor every `anchorEvery` blocks (default 60, one minute of block time), the previous one
L1-stable; trie versions below a window of `retain` heights pruned, keeping the version of every anchored height from
the stable anchor on (I14); in `prune-history`, block bodies, message ids and outcome records dropped through the
anchor minus `keepBlocks`. T16 also walks the tip's trie after every window and counts the per-block entries and
every other live key (I7), and reports the bytes of each column family.

Heap 2 GB (the reference spec), MPF node cache at its default bound (256 MB). Apple silicon, 16 cores, macOS 26.0.1,
OpenJDK 25.0.2, RocksDB JNI 9.11.2. Yano host `0.1.0-pre23-gossip-SNAPSHOT`. Code: this branch on `3b0c2d11f`.

## T16: bounded growth, scaled down

300,000 payments in 3,000 blocks of 100 (one-second blocks, 50 minutes of block time, ten intent lifetimes of five
minutes), 201 wallets, trie window 300 heights, `keep-blocks` 300, a tier pass every 150 blocks.

| | `full` | `pruned` | `archive` |
|---|---:|---:|---:|
| Live non-entry keys, from height 602 to the end | 31,014 (flat) | 31,014 (flat) | 31,014 (flat) |
| Live entries at the end (blocks + 2 fixture blocks) | 3,002 | 3,002 | 3,002 |
| MPF node SST at the end | 106.5 MB | 106.5 MB | 956.4 MB |
| MPF node SST per payment | 353 B | 353 B | 2,983 B |
| Disk per payment (whole store, WAL included) | 1,520 B | 1,411 B | 4,510 B |
| Blocks (`app_blocks`) | 46.2 MB | 39.0 MB | 100.9 MB |
| Outcome records and lookup (`app_outcomes`) | 44.0 MB | 22.0 MB | 48.6 MB |
| Id index (`app_msgs`) | 12.9 MB | 8.0 MB | 14.5 MB |
| Topic and sender index (`app_query_index`) | 28.3 MB | 17.0 MB | 33.7 MB |
| E2 dedupe set (`app_envelope_dedupe_v1`) | 23.7 MB | 24.3 MB | 27.9 MB |
| ms per payment (whole run / last window) | 0.234 / 0.239 | 0.202 / 0.147 | 0.173 / 0.160 |
| Tier pass, ms per block of payments | 68.2 | 51.4 | 0 |

- **I7 holds at this scale.** Live non-entry keys reach 31,014 within the second intent lifetime and stay there to the
  end in every tier; entries grow by exactly one per block (`entriesGrowOnePerBlock` in each report). The tier
  changes nothing in the live state: it only bounds history.
- **Trie versions are bounded.** In `full` and `pruned` the MPF node SST settles at about 105 MB from height 600 on
  and stays there (104.3 MB at height 602, 106.5 MB at 3,002); in `archive` it grows linearly (128 MB at height 602,
  896 MB at 2,852).
- **History.** Bodies are stripped below the anchor horizon in `full` and `pruned`; `pruned` also halves the outcome
  store and drops id-index and query-index rows. The rows above the horizon (300 blocks, 30,000 payments) are what
  remains.
- **Disk.** The whole-store figure includes the RocksDB WAL and files waiting for compaction; it moves in a sawtooth
  between about 200 and 700 MB in `full` while the SST total stays flat.

Prune rate: each `full` pass deleted about 163,000 trie nodes in about 10 s (about 16,000 nodes per second), with the
mark over the 300 retained roots (the two anchored versions fall inside the window at these settings).

## T1 scale, before and after (M0 comparison)

500,000 payments in 500 blocks of 1,000, no prefill (M0's T1 shape, a third of its length), window 100 blocks; `full`
with a 100-height trie window. M0's T1 rows are from its 1.4 M-payment run at the same heights (archive behaviour).

| Height | M0 T1 ms/pay | M6 `archive` ms/pay | M6 `full` ms/pay | M0 disk GB | M6 `archive` MPF SST GB | M6 `full` MPF SST GB |
|---:|---:|---:|---:|---:|---:|---:|
| 102 | 0.083 | 0.075 | 0.082 | 0.57 | 0.13 | 0.18 |
| 302 | 0.094 | 0.102 | 0.083 | 1.37 | 0.65 | 0.32 |
| 502 | 0.137 | 0.102 | 0.109 | 2.59 | 1.31 | 0.40 |

| Whole run | M6 `archive` | M6 `full` |
|---|---:|---:|
| MPF updates per payment | 3.41 | 3.41 |
| Hashes per update | 68.0 | 68.0 |
| ns per update | 4,717 | 4,986 |
| ns per state read | 10,755 | 10,310 |
| Node cache hit rate | 0.850 | 0.847 |
| MPF SST per payment | 2,594 B | 778 B |
| Disk per payment | 3,661 B | 2,238 B |
| Tier passes, total | 0 | 156 s over 5 passes |

- MPF updates per payment fell from M0's 5.57 to 3.41 (M3b and M5 moved intents to the D6 window). M0's disk figure
  is the whole store; the M6 columns give the MPF node SST.
- Pruning does not change the per-update cost at this scale (hashes per update are the same; ns per update is within
  noise), and it bounds the trie: 0.40 GB at height 502 against 1.31 GB kept by `archive`.
- **Prune cost grows with the window's churn.** A `full` pass took 16 s at height 102 and 44 s at height 502 (1.1 M
  nodes deleted, about 25,000 nodes per second). The pass marks every retained root; with the default window (10,000
  heights) and interval (one hour) on a busy chain, the pass length should be watched in the T16 run on the VM
  (`stateCommitment.proofPruning.lastCompletedAt` and the log line per pass).

## Replay from a snapshot

`StorageTierRuntimeTest.aNodeRestoredFromASnapshotReplaysTheArchiveToTheSameRecords`: an archive node writes 2,000
messages in 200 blocks of ten after a snapshot at height 4; a node restored from that snapshot replays the archive's
blocks through the catch-up path (`POST /app-chain/replay`). Every block hash, state root, per-block entry and outcome
record matches. Measured: 200 blocks, 2,000 messages in 1,645 ms (122 blocks per second, about 1,200 messages per
second; a test-sized machine on a busy host, one member, no network).

## Commands

```bash
GF=(-PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT \
    -PyanoJvmDist=/path/to/yano-0.1.0-pre23-gossip.zip -PuseMavenLocal=true)

# T16, scaled (defaults: 300,000 payments in blocks of 100, window 150 blocks, tier prune-proofs)
./gradlew :ledgers:asset-payments:ledger:benchmarkAdr071T16 -Padr071Tier=prune-proofs -Padr071Heap=2g "${GF[@]}"

# T1 scale, after
./gradlew :ledgers:asset-payments:ledger:benchmarkAdr071T1 -Padr071Tier=prune-proofs -Padr071Payments=500000 \
    -Padr071Window=100 -Padr071Retain=100 -Padr071Jfr=false -Padr071Heap=2g "${GF[@]}"
```

Tier properties: `-Padr071Tier` (`archive`, `prune-proofs`, `prune-history`), `-Padr071Retain` (trie window, default 300),
`-Padr071KeepBlocks` (default 300), `-Padr071AnchorEvery` (default 60), `-Padr071LiveKeys` (default on for T16).

## What remains for qualification

1. **T15 after at 100 M and 500 M entries.** Same fixture as M0, with the tier:
   `benchmarkAdr071T15 -Padr071Prefill=100000000 -Padr071Payments=1000000 -Padr071Window=100
   -Padr071Tier=prune-proofs -Padr071Retain=10000 -Padr071Heap=8g`, then `-Padr071Prefill=500000000` (about 90 GB of disk, several hours). M0
   used an 8 GB heap for T15; keep it for comparability, and repeat at 2 GB to confirm the reference spec.
2. **T16 at full size on the ledger-sync VM.** 250 M payments at 96 per second (blocks of 96, about 2.6 M blocks) on
   1 M accounts: `benchmarkAdr071T16 -Padr071Prefill=1000000 -Padr071Block=96 -Padr071Payments=249999936
   -Padr071Window=3600 -Padr071Retain=10000 -Padr071KeepBlocks=10000 -Padr071AnchorEvery=600 -Padr071Heap=2g`, once
   per tier. The prefill stands in for the 1 M accounts (account leaves); senders stay `2 × block + 1` wallets.
   Assert the plateau and one-entry-per-block growth from the report's `growth` section; record the column-family
   bytes per tier and the prune pass length.
3. **T18, WAN run comparable to run 7, before and after,** on the multi-VM setup: the same payment load with
   the default `yano.app-chain.storage.tier=archive` (before) and `prune-proofs` (after), throughput runs without any shadow
   mode. Compare throughput, p95 and disk per node; watch the hourly trie-version pass.
4. **T16 scaled for `prune-proofs`** with the command above, to record its body bytes next to the trie bound.
5. **T13 against a live cluster:** one node per tier, then `POST /app-chain/replay` on a node restored from an early
   snapshot with an archive node's snapshot as the source, and the typed answers of the history routes on each.
