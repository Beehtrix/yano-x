# ADR-071 M0: live-state cost baselines (T1, T15)

Measurements on today's code, before any ADR-071 behaviour change. They are the "before" of T15 (M6) and the
local stand-in for T1 (run 7). Raw reports: [`t1-1.4m.json`](t1-1.4m.json), [`t15-100m.json`](t15-100m.json)
(`<work>` stands for the local work directory).

## What is measured, and how

`LiveStateCostBenchmark` (asset-payments ledger tests) applies owner-signed USDM transfers through the production
commit path (`SystemInputKernel`, the MPF backend on RocksDB, the parallel flush and read-ahead at 8 threads) to one
store on disk, using `LargeStateHarness` (core test fixtures). There is no consensus or network: per-message cost is
apply-and-commit time only. Blocks are 1,000 payments, one per second of block time; every intent expires five
minutes after its block, so the replay markers reach a steady state of about 300,000. Proof pruning is off and every
trie version and block body is kept, as in run 7.

The MPF cost counters (`stateCommitment.mpfCost` and `mpfNodeCache` in the status, and the matching Micrometer
counters) give, per window of blocks:

- hashes per update: Blake2b-256 calls made by a flush (key hashing included) over the keys it put or deleted;
- ns per update: flush wall time (the state-root computation) over those keys;
- ns per state read: candidate reads that reached the trie; ns per store read: node-cache misses;
- the node-cache hit rate, disk (all files under the store), MPF SST bytes and RocksDB compaction (cumulative
  compaction writes of the MPF node column family, pending compaction bytes).

T1 also records an in-process JFR profile of the payment phase and splits the samples of block work (the applier's
thread and pool workers inside the MPF batch update) into state-root computation, Blake2b inside it, and state reads.

### Limits of these numbers

- **State reads.** The runs apply blocks with `execution.parallel.mode` off, so no parallel executor and no frozen
  reader was used: every trie read was the applying thread's and is in the counters. (The counters now also count a
  frozen reader's trie reads; that path was not exercised here.)
- **Running compactions.** `num-running-compactions` is a database-wide RocksDB property. The harness used for these
  runs summed it over the column families, so the `runningCompactions` field in the JSON rows is inflated by their
  number (21); the harness now reads it once. No other field is affected.
- **The per-block record.** The harness applies the machine without the block-message wrapper that a node adds, so
  these runs omit its one write per block: about 1 in 5,400 MPF updates here (1,000 payments of about 5.4 updates
  each). That is below the noise of these measurements, so the baselines are not regenerated for it.
- **500 M entries.** The ADR asks for T15 at 100 M and 500 M entries. Only 100 M is recorded here; the 500 M run is
  deferred to before M6, where it is compared with the bounded live state.

## Commands

```bash
GF=(-PyanoVersion=0.1.0-pre23-gossip-SNAPSHOT \
    -PyanoJvmDist=/path/to/yano-0.1.0-pre23-gossip.zip -PuseMavenLocal=true)

# T1: 1.4 M payments, run 7's count (default 200,000)
./gradlew :ledgers:asset-payments:ledger:benchmarkAdr071T1 -Padr071Payments=1400000 -Padr071Window=100 "${GF[@]}"

# T15: 100 M prefilled account leaves, then 1 M payments (defaults: 2 M leaves, 100,000 payments)
./gradlew :ledgers:asset-payments:ledger:benchmarkAdr071T15 -Padr071Prefill=100000000 \
    -Padr071Payments=1000000 -Padr071Window=100 -Padr071Heap=8g "${GF[@]}"
```

Other properties: `-Padr071Dir` (work directory; the prefilled fixture is kept there and reused),
`-Padr071Block`, `-Padr071Threads`, `-Padr071Jfr`, `-Padr071NodeCacheBytes`, `-Padr071Report`. For 500 M leaves pass
`-Padr071Prefill=500000000` (about 90 GB of disk and several hours here).

## Environment

Apple silicon, 16 cores, macOS 26.0.1, OpenJDK 25.0.2, RocksDB JNI 9.11.2, CCL MPF `0.8.0-pre9` (batch update).
T1 heap 4 GB, T15 heap 8 GB; the MPF node cache at its default bound (256 MB). Yano host
`0.1.0-pre23-gossip-SNAPSHOT`.

Commits: T1 at `c7bf31d4c`; the T15 fixture was built at `c7bf31d4c` and its payment phase run at `8bb019569` (the
same measured code). The T15 payment phase was run again on an idle machine; the first run overlapped other builds
and is not reported.

## T1: run-7 reproduction (local, 1.4 M payments, no prefill)

| | Local T1 | Run 7 (reported, WAN cluster) |
|---|---|---|
| Disk per payment | 5.3 KB (MPF SST 4.6 KB) | about 6.2 KB |
| Per-message cost, first and last 100 blocks | 0.083 → 0.144 ms | 0.22 → 0.28 ms |
| State-root computation share | 67% of block-work samples | 27% of engine time |
| Blake2b inside it | 39% | 19% |
| State reads | 11% | 10% |

Per window of 200 blocks:

| Height | ms/payment | hashes/update | ns/update | ns/state read | ns/store read | hit rate | disk GB |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 102 | 0.083 | 64.6 | 3,917 | 7,815 | 3,804 | 0.847 | 0.57 |
| 302 | 0.094 | 73.8 | 5,015 | 11,617 | 9,949 | 0.858 | 1.37 |
| 502 | 0.137 | 72.7 | 5,787 | 22,304 | 11,379 | 0.818 | 2.59 |
| 902 | 0.141 | 72.5 | 5,849 | 24,094 | 12,652 | 0.818 | 5.09 |
| 1302 | 0.143 | 72.5 | 5,959 | 24,510 | 12,718 | 0.819 | 6.93 |

Over the whole run: 5.57 MPF updates per payment, 72.2 hashes per update, 5.6 µs per update, 23 µs per state read,
11 µs per store read, hit rate 0.82, 37 GB of MPF compaction writes for 7.5 GB of data.

The cost per message rises as the trie and the retained versions grow, as in run 7. The shares differ because the
local run has no consensus, signatures, network or admission around execution: block work here is almost all
execution, and state-root computation dominates it.

## T15: 100 M prefilled leaves, then 1 M payments

Prefill: 100,000,000 payments exit leaves (`ap/x/<vault>/<holder>`, the payments account leaf shape), loaded in
4,096 blocks of one 12-bit slice of the hashed key space each, in 58 minutes; the fixture holds 18.3 GB (17.9 GB of
MPF SST).

| Height | ms/payment | hashes/update | ns/update | ns/state read | ns/store read | hit rate | disk GB | compaction writes GB |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 4198 | 0.304 | 104.5 | 22,196 | 257,529 | 86,367 | 0.844 | 19.9 | 3.7 |
| 4398 | 0.207 | 104.6 | 16,952 | 127,964 | 57,392 | 0.850 | 21.1 | 14.7 |
| 4598 | 0.666 | 102.5 | 24,635 | 291,870 | 76,516 | 0.793 | 23.8 | 39.2 |
| 4798 | 0.725 | 102.4 | 25,597 | 331,904 | 79,164 | 0.793 | 25.5 | 67.7 |
| 4998 | 0.698 | 102.5 | 24,899 | 312,337 | 76,494 | 0.793 | 28.5 | 93.1 |
| 5098 | 0.699 | 102.5 | 25,103 | 310,734 | 76,019 | 0.793 | 30.2 | 106.1 |

Over the 1 M payments: 0.55 ms per payment (0.30 in the first 100 blocks, 0.70 in the last), 5.39 MPF updates per
payment, 102.9 hashes per update, 24 µs per update, 292 µs per state read, 75 µs per store read, hit rate 0.81,
12.2 KB of disk per payment (10.4 KB MPF SST), 106 GB of MPF compaction writes and 96 GB of reads.

Against T1's 2,000-account state the same payments cost about 4.5 times as much per message (0.70 against 0.14 ms in
steady state): each update makes about 30 more hashes (a path depth of about 7 against about 5), takes about four times as long, and
a state read that reaches the trie takes over ten times as long, because with 100 M leaves most of the path is not in
the 256 MB node cache and comes from RocksDB under heavy compaction. These are the numbers M6 compares against with
the bounded live state, and the related MPF engine work (D13) can be measured on the same fixture.
