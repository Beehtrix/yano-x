# ADR-076 state history archive: measured sizes and costs from real payment state

Measured 2026-12-16 for Yano X ADR-076 ("state history archive": per-block state change sets plus periodic full-state
snapshots, written through DuckDB to compressed files, old proofs rebuilt on demand). Every number below comes from
real asset-payments state: owner-signed USDM transfers applied through the production commit path to one RocksDB
archive-tier store (every trie version kept). Estimates are labelled **estimate**.

## Key numbers

| Measure | 10k wallets | 100k wallets | 1M wallets |
|---|---:|---:|---:|
| Change-set entries per payment (steady state) | 4.04 | 4.04 | 4.04 |
| ... puts / deletes per payment | 3.03 / 1.01 | 3.03 / 1.01 | 3.03 / 1.01 |
| Raw key+value bytes per payment | 424.5 | 424.5 | 424.5 |
| Canonical CBOR (`ChangeSets`) bytes per payment | 432.0 | 432.1 | 432.1 |
| Parquet ZSTD-3, 1,000-block segment, B/payment | 164.1 | 224.2 | 224.9 |
| Parquet ZSTD-3, 10,000-block segment, B/payment | 161.3 | not run | not run |
| Parquet ZSTD-19, 1,000-block segment, B/payment | 133.9 | 220.8 | 221.1 |
| Parquet ZSTD-3, rows sorted by key, 1,000 blocks | 93.8 | 147.2 | 204.2 |
| Native `.duckdb` file, 1,000 blocks, B/payment | 322.6 | 288.5 | 314.7 |
| Snapshot: raw bytes per live account (3 entries) | 457.7 | 459.5 | 461.7 |
| Snapshot: Parquet ZSTD-3 bytes per live account | not split | 227.8 | 233.1 |
| Rebuild: snapshot load, ms per 1k entries | 24.2 | 27.3 | 31.8 |
| Rebuild: heap per loaded entry (all on-heap) | 2,338 B | 2,506 B | 2,844 B |
| Rebuild: ms per applied block (100 payments) | 11.2 | 14.3 (backlog range, 454 entries/block) | 15.0 |
| Rebuild: roots checked / proofs byte-identical | 1,000/1,000, 48/48 | 1,000/1,000, 48/48 | 1,000/1,000, 48/48 |
| Export: trie diff per block, versions recent (durable store) | 7.4 ms, 2,734 nodes | 9.9 ms, 3,157 nodes | 18.1 ms, 3,848 nodes |
| Export: same diff through the node cache | 5.0 ms | 6.0 ms | 8.3 ms |
| Export: same diff re-run after the run (cold) | 109 ms | 35 ms | 93 ms |
| Node apply+commit per block, for scale | 19.4 ms | 18.2 ms | 30.9 ms |

Archive MPF trie today, for comparison: about 8.4 KB per payment (the benchmark node's figure, not re-measured here).
The steady-state change set in Parquet ZSTD-3 is 225 B per payment at 100k and 1M accounts (161 B at 10k), so roughly
37 times smaller (52 times at 10k). In run A's own store (10k wallets) the archived MPF node SST was 3.42 GB after
10,421 blocks, about 3,290 B per payment.

## How measured

- **Code:** yano-x `origin/integ/all-2026-12` at `3f1f458273956471f61331bb81514895d1e0e33c`, scratch worktree
  `<scratch>/wt-adr076-measure`
  (detached; uncommitted scratch code, listed under [Files](#scratch-files)). Yano host `0.1.0-pre23-a865ade-SNAPSHOT`
  (the branch pin), RocksDB JNI 9.11.2, DuckDB JDBC 1.5.1.0 (`duckdb_jdbc`, from `gradle/libs.versions.toml`).
- **Machine:** Apple silicon, 16 cores, 128 GB RAM, macOS 26.0.1, OpenJDK 25.0.2 (G1). The host was shared: load
  average was about 7 to 8 before these runs started, so timings are indicative, not clean-room.
- **Harness:** `Adr076Measure` drives `LargeStateHarness` (the ADR-071 M0 harness: `SystemInputKernel`, the MPF backend on
  RocksDB, parallel flush at 8 threads, archive tier, no pruning). The fixture registers every wallet (owner-signed
  `REGISTER_ACCOUNT`) and funds it with one real L1 deposit through the deposit observer, then applies 100-payment
  blocks of owner-signed USDM transfers, one-second blocks, intents expiring after five minutes. Block `k` uses senders
  `k*100 .. k*100+99` (mod W) and recipients half the wallet ring away, so all W wallets send and receive in turn.
- **Change sets:** after each block commits, the exact trie diff from root(H-1) to root(H) with
  `MpfTrieWalker.diff` (the walk `StateExporter.writeChangeSet` uses), full values, no redaction. Each block's entries
  are encoded with `ChangeSets.write` (a disclosure rule per first key byte, so every entry is `Full`) and appended to a
  DuckDB table `(height BIGINT, ordinal INTEGER, key BLOB, value BLOB)`, value NULL for a delete; a delete row carries
  the deleted key (the walker has it). Parquet files are written with
  `COPY (SELECT ... ORDER BY height, ordinal) TO ... (FORMAT parquet, COMPRESSION zstd[, COMPRESSION_LEVEL n][, ROW_GROUP_SIZE r])`;
  the default DuckDB row group (122,880 rows) unless stated; "ZSTD-default" equals level 3 byte for byte. The native
  file is `ATTACH`, `CREATE TABLE AS SELECT`, `CHECKPOINT`, `DETACH`.
- **Snapshots:** a walk of every entry under a root (`MpfTrieWalker.entries`, as `writeCheckpoint` walks it), into the
  same DuckDB staging database, then Parquet and native files.
- **Rebuild:** `Adr076Rebuild` in a fresh JVM: `read_parquet` of the snapshot into an in-memory `PrehashedTrie`
  (`MemoryNodeStore`), then 1,000 change sets from Parquet in height order, the root compared after every block with the
  node's committed `stateRoot` (`roots.csv`), and 24 proofs at each of two heights (middle and end of the range) compared
  with the node's own `prove(height, key)` proof wire (`proofs.csv`). Heap is `MemoryMXBean` used heap after three
  `System.gc()` calls, minus the baseline.

| Run | Wallets | Warm-up blocks | Measured blocks (heights) | Payments | Notes |
|---|---:|---:|---|---:|---|
| A | 10,000 | 400 | 10,000 (422-10,421) | 1,000,000 | steady state; 1k and 10k segments; rebuild K=1,000 |
| B | 100,000 | 400 | 1,000 (602-1,601) | 100,000 | replay-window sweep backlog (see surprises); used for snapshot and rebuild only |
| B2 | 100,000 | 1,500 | 1,000 (1,702-2,701) | 100,000 | steady state |
| C | 1,000,000 | 400 | 1,000 (1,602-2,601) | 100,000 | sweep backlog; used for snapshot and rebuild only |
| C2 | 1,000,000 | 11,000 | 1,000 (12,202-13,201) | 100,000 | steady state |

Commands (from the worktree; `S` is the scratchpad directory):

```bash
./gradlew :ledgers:asset-payments:ledger:adr076Measure -Padr076Heap=8g \
  -Padr076Props=dir=$S/runA-w10k,wallets=10000,warm=400,blocks=10000,rebuildK=1000,segmentSmall=1000,keepStore=true
./gradlew :ledgers:asset-payments:ledger:adr076Measure -Padr076Heap=8g \
  -Padr076Props=dir=$S/runB2-w100k-steady,wallets=100000,warm=1500,blocks=1000,rebuildK=1000,segmentSmall=1000
./gradlew :ledgers:asset-payments:ledger:adr076Measure -Padr076Heap=16g \
  -Padr076Props=dir=$S/runC2-w1m-steady,wallets=1000000,warm=11000,blocks=1000,rebuildK=1000,segmentSmall=1000
# B and C: the same with warm=400
./gradlew :ledgers:asset-payments:ledger:adr076Rebuild -Padr076Heap=4g  -Padr076Props=dir=$S/runA-w10k,rebuildK=1000
./gradlew :ledgers:asset-payments:ledger:adr076Rebuild -Padr076Heap=24g -Padr076Props=dir=$S/runC-w1m,rebuildK=1000
./gradlew :ledgers:asset-payments:ledger:adr076Rebuild -Padr076Heap=24g -Padr076Props=dir=$S/runC2-w1m-steady,rebuildK=1000
./gradlew :ledgers:asset-payments:ledger:adr076BlockData -Padr076Heap=6g -Padr076Props=dir=$S/runA-w10k,from=422,to=1421
```

## 1. Per-block change sets

### Composition (identical in every steady-state run)

| Key class (key length) | Per payment | Per block | Key B | Value B | What it is |
|---|---:|---:|---:|---:|---|
| `ap/x/` exit leaf (65) | 2.00 puts | 200 | 65 | 76 | sender and recipient balance leaves |
| `ap/rw/.../m/<id>` replay marker (48) | 1.00 put + 1.00 delete | 100 + 100 | 48 | 10 | ADR-071 D6 replay window: insert now, swept five minutes later |
| `ap/rw/.../b/<seq>` replay bucket (24) | 0.01 put + 0.01 delete | 1 + 1 | 24 | 3,412 | one bucket per block, listing the block's 100 replay ids (32 B each) |
| `ap/rw/.../meta` (18) | 0.01 put | 1 | 18 | 8 | window head/tail |
| `~yano/finalized-block-message-root` entry (48) | 0.01 put | 1 | 48 | 117 | ADR-071 M1 per-block entry, never deleted |
| **Total** | **4.04** (3.03 puts, 1.01 deletes) | **404** | avg put 59.0, avg delete 47.8 | avg put 65.1 | |

- Raw bytes per payment (key + value, deletes carrying their key): **424.5 B**; with deletes as a 32-byte path, as
  `StateEntry.Delete` encodes them: 408.6 B.
- Canonical CBOR: **432.0 B per payment**; the header (identity, two roots, disclosure, count) is 221 B per block.
- The replay window accounts for 1.02 puts + 1.01 deletes per payment and about 141 B raw per payment (marker put 58 B,
  marker delete 48 B, the bucket's 3,436 B per block = 34 B per payment, which repeats the marker ids).

### Compressed size, by format and account count

Steady-state runs; B per payment (100 payments per block).

| Format | A 10k, 1k blocks | A 10k, 10k blocks | B2 100k, 1k blocks | C2 1M, 1k blocks |
|---|---:|---:|---:|---:|
| Raw key+value | 424.5 | 424.5 | 424.5 | 424.5 |
| Parquet uncompressed | 353.7 | 343.8 | 458.1 | 458.1 |
| Parquet Snappy | 203.6 | 200.1 | 241.4 | 242.6 |
| Parquet ZSTD level 3 (DuckDB default level) | **164.1** | **161.3** | **224.2** | **224.9** |
| Parquet ZSTD 3, `ROW_GROUP_SIZE 1048576` | 151.1 | 148.4 | 224.0 | 224.7 |
| Parquet ZSTD level 9 | 137.6 | 133.7 | 222.3 | 222.8 |
| Parquet ZSTD level 19 | 133.9 | 130.0 | 220.8 | 221.1 |
| Parquet ZSTD 3, rows ordered by key, then height | 93.8 | 80.6 | 147.2 | 204.2 |
| Native `.duckdb` file after `CHECKPOINT` | 322.6 | 296.5 | 288.5 | 314.7 |

- Row groups: 1,000-block segment = 404,000 rows = 4 row groups; 10,000-block segment = 33 row groups.
- **Compression depends on the account count.** With 10k wallets each account's keys recur about 20 times in a
  1,000-block segment and ZSTD finds them; with 100k and 1M wallets they recur about twice or once, and what is left is
  mostly hash-like bytes (account ids, vault id, replay ids). Size the archive from the 100k/1M columns, not the 10k one.
- In the 10k Parquet file the key column is two thirds of the compressed bytes (10.9 of 16.4 MB per 1,000 blocks);
  the exit-leaf value repeats the account id and vault id that are already in its key.
- Ordering by key clusters each marker's put and its delete five minutes later, and the repeated updates of one leaf;
  it helps while the segment spans the replay window (it does at 1,000 blocks) and accounts recur.
- Write cost: ZSTD-3 COPY of 1,000 blocks 50 to 70 ms; ZSTD-19 1.5 to 2.1 s; 10,000 blocks ZSTD-3 0.3 to 0.45 s.
- The native DuckDB file does not compress BLOBs well: 290 to 320 B per payment, 1.3 to 2.0 times the Parquet ZSTD-3 file.
- Read-back: `read_parquet` returned the same row count, the same byte total and zero rows differing (`EXCEPT ALL`
  against the source rows) for every segment.

## 2. Snapshot at the tip

| Run | Height | Entries | Raw bytes | Parquet ZSTD-3 | ZSTD-9 | ZSTD-19 | Native `.duckdb` | Walk |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| A 10k | 10,421 | 70,837 | 9.08 MB | 5.46 MB (77.0 B/entry) | 5.09 MB | 5.00 MB | 9.97 MB | 2.1 s |
| B2 100k | 2,701 | 333,117 | 49.2 MB | 25.4 MB (76.3 B/entry) | 24.0 MB | 23.2 MB | 41.4 MB | 4.8 s |
| C 1M | 2,601 | 3,152,225 | 475.8 MB | 245.0 MB (77.7 B/entry) | 238.4 MB | 233.2 MB | 406.9 MB | 95 s |
| C2 1M | 13,201 | 3,043,617 | 466.6 MB | 237.2 MB (77.9 B/entry) | 230.7 MB | 225.5 MB | 414.2 MB | 242 s |

What a live account costs: three entries per wallet: `ap/account/` (39 B key, 36-38 B value), `ap/deposit/`
(43 B key, 199-201 B value, one per deposit ever credited; the fixture credits one), `ap/x/` exit leaf (65 B key, 76 B
value). Raw: 459.5 B per account at 100k, 461.7 B at 1M. These three classes alone, written to Parquet by the DuckDB CLI
1.5.5 from the tip snapshot: ZSTD-3 227.8 B per account (100k) and 233.1 B (1M); ZSTD-19 206.5 and 221.7 B.

The rest of the live state is not per account: replay markers for the last five minutes (30,100 markers, about
58 B raw each, at 100 payments/s), 301 buckets (3.4 KB each), and one per-block entry per block ever (165 B raw), which
grows without bound (ADR-071 I7).

**Estimate, 10 M accounts** (one deposit record each, linear in accounts, as 100k and 1M measured):
30 M entries, about 4.6 GB raw, about 2.3 GB Parquet ZSTD-3 (2.2 GB at ZSTD-19), about 3.9 GB as a native DuckDB file
(from 129 B/entry at 1M), plus the window and per-block entries. A snapshot walk of the node's trie took 27 to 30 us per entry at 1M on a
2,600-height store (89 to 95 s for 3.2 M entries) and 80 us per entry on a 13,200-height archive store (242 to 253 s),
so about 15 to 40 minutes at 30 M entries (**estimate**). Accounts with many deposits add one
`ap/deposit/` entry (about 243 B raw) per deposit.

## 3. Rebuild cost

Fresh JVM per run (C2: 24 GB heap); snapshot loaded from Parquet ZSTD (`read_parquet`), 1,000 change sets applied from the 1,000-block
Parquet segment.

| | A 10k | B 100k | C 1M | C2 1M |
|---|---:|---:|---:|---:|
| Snapshot entries (height) | 60,837 (421) | 381,257 (601) | 3,250,425 (1,601) | 3,042,617 (12,201) |
| Load, total | 1.47 s | 10.4 s | 103.3 s | 94.5 s |
| Load, ms per 1k entries (Parquet read + `PrehashedTrie.load`) | 24.2 | 27.3 | 31.8 | 31.1 |
| ... of which the trie (hashing + `MpfTrie.put`) | 23.6 | 26.8 | 31.4 | 30.6 |
| Root after load equals the node's root | yes | yes | yes | yes |
| Heap after load | 142 MB | 956 MB | 9.25 GB | 8.65 GB |
| Heap per entry | 2,338 B | 2,506 B | 2,846 B | 2,844 B |
| Trie nodes per entry | 5.6 | 6.3 | 7.1 | 7.1 |
| Apply, ms per block (100 payments) | 11.2 | 14.3 | 18.7 | 15.0 |
| Change entries per applied block | 404 | 454 (backlog) | 503 (backlog) | 404 |
| Roots checked against the node's `stateRoot` | 1,000 of 1,000 | 1,000 of 1,000 | 1,000 of 1,000 | 1,000 of 1,000 |
| Proofs compared with the node's proof wire | 48, all byte-identical | 48, all byte-identical | 48, all byte-identical | 48, all byte-identical |
| Heap after the 1,000 blocks | 1.31 GB | 2.50 GB | 11.39 GB | 10.26 GB |
| Trie nodes after the 1,000 blocks | 2.24 M | 4.94 M | 26.36 M | 24.17 M |

The proofs cover exit leaves of a sender and a recipient, the per-block entry, 20 keys the last block wrote (exit
leaves, replay markers, the bucket, the meta key) and one absence proof, at the middle and the end of the range.
The DuckDB JDBC connection itself took 4.6 to 6.6 s to open the first time in each JVM (the native library is
extracted from the jar); it is not in the load figures.

- **`PrehashedTrie` is all on-heap.** `MemoryNodeStore` is a `HashMap<ByteBuffer, byte[]>` of every node, and it never
  deletes: each applied block leaves the replaced nodes behind (about 1.2 to 2.1 MB of heap and about 1,900 to 3,400
  nodes per 100-payment block here), so a long replay grows the heap linearly with K as well as with the state.
- Heap per entry grows with trie depth (2.3, 2.5, 2.8 KB at 61k, 381k, 3.25M entries). **Estimate, 10 M accounts:**
  about 30 M entries at about 3.0 to 3.2 KB each, so about **90 to 100 GB of heap** for the snapshot alone, before any
  change sets.
  An in-memory rebuild at that size needs a disk-backed node store or a differently built trie.
- Apply is 11 to 15 ms per steady-state block (19 ms with the sweep backlog), below the node's own apply+commit (19 to
  31 ms), so replaying K blocks costs about K x 15 ms: about 15 s per 1,000 blocks, about 25 minutes for a 100,000-block (about one day at one block per second) gap
  (**estimate**, from the 1,000-block runs). With today's `MemoryNodeStore`, such a replay would also keep about
  1.2 to 2.1 MB per block of replaced nodes, about 120 to 210 GB for 100,000 blocks (**estimate**), so snapshots must
  be close together or the rebuild store must drop replaced nodes.

## 4. Export cost: trie diff vs commit-time capture

Per block of 100 payments, diffed right after it committed (the change set's two versions are the newest):

| | A 10k | B2 100k | C2 1M |
|---|---:|---:|---:|
| Diff on the durable RocksDB node store (as `StateExporter`), mean | 7.4 ms | 9.9 ms | 18.1 ms |
| ... worst block | 62 ms | 32 ms | 36 ms |
| MPF nodes read per block | 2,734 (730 KB) | 3,157 (975 KB) | 3,848 (1.35 MB) |
| Same diff through the node cache | 5.0 ms | 6.0 ms | 8.3 ms |
| Diff of old blocks, re-run after the whole run (200 blocks) | 109 ms | 35 ms | 93 ms |
| Node apply+commit of the block, for scale | 19.4 ms | 18.2 ms | 30.9 ms |

- The diff reads both versions' changed paths: about 6.8 nodes per changed entry at 10k, 7.8 at 100k and 9.5 at 1M.
- While the versions are recent the diff costs about 40 to 60 % of the block's apply time through RocksDB and 25 to 35 %
  through the node cache, and it grows with the trie (7.4, 9.9, 18.1 ms at 10k, 100k, 1M accounts). Once the versions
  are no longer in RocksDB's and the OS's caches it costs 2 to 6 times the block's apply time (35 to 109 ms per block
  here). An async exporter that diffs inside a small retention window keeps up
  only while it stays near the tip; one that falls behind slows down several-fold exactly when it has to catch up.
- The block's write set is already known at commit (the candidate's staged puts and deletes): capturing it there
  costs no trie reads, and it would also be the input for any later rewrite of the archive.

## 5. DuckDB offline check

- DuckDB JDBC 1.5.1.0 (`SELECT version()` = `v1.5.1`), opened with `autoinstall_known_extensions=false`,
  `autoload_known_extensions=false` and `extension_directory` set to a new empty directory.
- `duckdb_extensions()`: loaded and installed are exactly `core_functions`, `icu`, `jemalloc`, `json` and `parquet`,
  all `STATICALLY_LINKED`. Nothing was downloaded; the extension directory stayed empty.
- `COPY ... TO ... (FORMAT parquet, COMPRESSION zstd|snappy|uncompressed, COMPRESSION_LEVEL n, ROW_GROUP_SIZE r)`,
  `read_parquet` and `parquet_metadata` all work with the plain JDBC jar. `read_parquet` read every file back with
  identical rows (section 1).
- DuckLake is not among the built-in extensions, so it would still need the download (bloxbean/yano#137); plain
  Parquet files plus a manifest do not.

## 6. Block data compressibility (bonus)

Run A, the first 1,000 blocks of the range (100,000 payments). `app_blocks` values are 566.9 B per payment (the
benchmark node had about 571 B). `app_outcomes` (records, per-height metas and lookup indexes of the same heights) is
241 B per payment, key + value.

| Codec | `app_blocks`, as stored | `app_blocks`, auth proofs randomised | `app_outcomes` (4 KiB chunks) | `app_outcomes` (16 KiB chunks) |
|---|---:|---:|---:|---:|
| Snappy | 2.22x | **1.75x** | 1.94x | 1.99x |
| ZSTD 3 | 2.48x | **1.93x** | 2.15x | 2.23x |
| ZSTD 9 | 2.48x | 1.93x | | |
| ZSTD 19 | 2.50x | **1.94x** | 2.20x | 2.29x |
| ZSTD 3, whole 1,000-block range as one stream | 2.49x | 1.94x | 2.66x | |
| ZSTD 19, whole range as one stream | 4.85x | 3.12x | 3.57x | |

- Blocks are compressed per value (one block per RocksDB data block at about 57 KB); outcomes in chunks, as RocksDB
  compresses its 4 KiB data blocks. RocksDB's own table properties for this store agree with the "as stored" column:
  `app_blocks` raw values 599.5 MB in 270.1 MB of data blocks (2.22x); `app_outcomes` 269.5 MB of keys and values in
  135.2 MB (1.99x).
- The harness's envelopes carry 64 zero bytes as the sender's auth proof (`LargeStateHarness` signs nothing at the
  envelope level; the payment intents themselves are really signed). With those 100,000 proofs replaced by random
  bytes, as a real node stores real Ed25519 signatures, Snappy gives 1.75x, close to the 1.67x the benchmark node got.
  ZSTD 3 per block gives 1.93x, about 10 % better than Snappy; ZSTD 19 on a whole segment gives 3.1x, but that relies on
  the 10,000 wallets recurring across blocks (public keys and addresses repeat) and will be lower with more accounts.

## Surprises and caveats

1. **Entries per payment: 4.04, not 3.** Every payment adds a replay marker and deletes one five minutes later, and
   every block writes a 3.4 KB replay bucket that repeats its 100 replay ids. The replay window is about a third of the
   raw change-set bytes (141 of 424 B).
2. **Bulk onboarding doubles deletes for a long time.** Registering W wallets at once leaves W replay markers that the
   sweep (at most `max(64, 2 x inserted)` per block) drains at about 100 per block beyond the steady rate: about 1,300
   blocks for 100k wallets and about 10,000 blocks for 1M. During that time a payment produces 5.03 entries (2.0
   deletes). Runs B and C were taken in that phase, so their change-set numbers are not steady state; B2 and C2 are.
3. **Parquet bytes per payment depend on how often accounts recur in a segment**: 164 B at 10k accounts, then a
   plateau at about 225 B (ZSTD-3) at 100k and 1M, where most keys appear once or twice per 1,000 blocks. Higher ZSTD
   levels and bigger row groups buy almost nothing at the plateau (221 to 225 B); ordering by key buys 9 % at 1M.
4. **Diff export slows down sharply once versions are not hot**: 7 to 18 ms per block right after commit,
   35 to 109 ms per block when re-run later. Commit-time capture of the write set avoids the trie reads entirely.
5. **Rebuild heap**: about 2.3 to 2.8 KB of heap per state entry, rising with depth, plus about 1.2 to 2.1 MB per applied block
   that is never freed (`MemoryNodeStore` keeps every node). At 10 M accounts that is roughly 90 to 100 GB for the snapshot alone (**estimate**).
6. **`LiveStateCostBenchmark` no longer builds its fixture on this branch.** Deposits are not credited unless the
   gateway readiness facts (exit thread, shard bootstraps, anchor) were applied first, so `benchmarkAdr071T16`
   fails with "the fixture's wallets were not funded". The scratch harness applies
   `OpenVaultFixture.readinessFacts(settings, [0x11 x 32], 1)` as block 1; the shipped benchmark needs the same fix.
7. The harness's single member key is the sender of every envelope, and envelope auth proofs are zero bytes (see
   section 6); the state itself (keys, values, roots, proofs) is what the production code writes.
8. The host was shared (load average 7 to 8 before the runs); timings are indicative.

## Scratch files

All in the scratch worktree
`<scratch>/wt-adr076-measure`
(uncommitted):

- `ledgers/asset-payments/ledger/src/test/java/org/yanoproject/x/assetpayments/ledger/Adr076Measure.java` - runs,
  change sets, snapshots, Parquet/DuckDB files, offline check, node proofs, block data.
- `ledgers/asset-payments/ledger/src/test/java/org/yanoproject/x/assetpayments/ledger/Adr076Rebuild.java` - rebuild from
  Parquet in a fresh JVM, root and proof checks, heap.
- `ledgers/asset-payments/ledger/src/test/java/org/yanoproject/x/assetpayments/ledger/Adr076BlockData.java` -
  `app_blocks`/`app_outcomes` compressibility, with randomised auth proofs.
- `ledgers/asset-payments/ledger/src/test/java/org/yanoproject/x/framework/runtime/appchain/Adr076Access.java` -
  package-private access (trie walker, node stores, proofs, raw column families).
- `ledgers/asset-payments/ledger/build.gradle` - scratch test dependencies (DuckDB JDBC, RocksDB, MPF RocksDB, Snappy,
  zstd-jni) and the `adr076Measure`, `adr076Rebuild`, `adr076BlockData` tasks.

Raw reports (scratchpad, not durable): `runA-w10k/{report,rebuild-report,blockdata-report}.json`,
`runB-w100k/{report,rebuild-report}.json`, `runB2-w100k-steady/report.json`, `runC-w1m/{report,rebuild-report}.json`,
`runC2-w1m-steady/{report,rebuild-report}.json`, `runA-w10k/blockdata-cf-report.json` (column-family bytes) under
`<scratch>/`.

## 7. DuckDB offline on Linux (T3)

Measured 2026-12-17 with DuckDB JDBC **1.5.5.0** (`version()` `v1.5.5`, source `d8cdaa33fd`; jar sha256
`de664e5f…e6e8e`) and the real `StateHistoryParquet` from the M1b core jar (`feat/adr076-m1b-seal` at `1070e2434`).
The probe writes 40,000 change rows and 1,000 block rows (three change parts and `blocks.parquet`, ZSTD level 3)
through `StateHistoryParquet`, reads them back through the same class and compares row by row. Every container ran
with `--network none`; the x86-64 runs were emulated on Apple silicon.

| Image (platform digest) | Platform, C library | Result |
|---|---|---|
| `eclipse-temurin:25-jdk` (`5eefc99c…dce`) | linux/arm64, glibc 2.43 | pass |
| `eclipse-temurin:25-jdk` (`9732b1c9…b6f`) | linux/amd64, glibc 2.43 | pass |
| `eclipse-temurin:25.0.5.1_2-jre-noble` (scaffold pin; `c23ceded…a97`) | linux/arm64, glibc 2.39 | pass |
| `eclipse-temurin:25.0.5.1_2-jre-noble` (`5136db48…c66`) | linux/amd64, glibc 2.39 | pass |
| `eclipse-temurin:25-jdk-alpine` (`292d8403…478`) | linux/arm64, musl | **JVM crash** (SIGSEGV in DuckDB's jemalloc `malloc_init_hard`, exit 134) |
| `eclipse-temurin:25-jdk-alpine` (`4fd06d9b…17a`) | linux/amd64, musl | clean failure: `UnsatisfiedLinkError` (needs `ld-linux-x86-64.so.2`), reported as `SQLException` |

- On every glibc run the instance had `autoinstall_known_extensions=false`, `autoload_known_extensions=false`,
  `threads=1`, `memory_limit` and `temp_directory` set by the class. Loaded and installed were exactly
  `core_functions`, `icu`, `json` and `parquet`, all `STATICALLY_LINKED`. No extension directory was created and
  nothing was downloaded. Every column chunk is ZSTD.
- Read back: 40,000 of 40,000 change rows (NULL values included) and 1,000 of 1,000 block rows equal. The four files
  are byte-identical on Linux arm64, Linux x86-64 and macOS arm64.
- The jar has no musl library. On Alpine arm64 the library loads and then crashes the process, so the node does not
  survive the way D6 expects for a load failure. The shipped images are glibc (Ubuntu noble and jammy).
- **Handled since (ADR-076 r9):** the archiver does not load DuckDB when the running JVM maps musl's loader
  (`/proc/self/maps`), and sets `FAILED`. Rerunning the probe: Alpine arm64 and x86-64 refuse with that message
  instead of crashing; the glibc images pass, also with a `/lib/ld-musl-*` file present (musl installed on a glibc
  host is not refused).

## 8. Block-data compression in RocksDB (T11, D10)

A fresh store was built with the M0 harness at `3f1f45827`: 100,000 wallets, heights 1 to 4,221. It was generated with
`adr076Measure -Padr076Props=wallets=100000,warm=4000,blocks=20,rebuildK=10,segmentSmall=20,keepStore=true` and measured by a scratch program `T11.java` (not committed)
that copies the families into one fresh database per option set. The steady-state range 1,702 to 4,221 (2,520 blocks, 252,000 payments) of
`app_blocks`, `app_outcomes`, `app_msgs` and `app_query_index` was copied into fresh RocksDB 9.11.2 databases, one per
option set, with the envelope auth proofs replaced by random bytes. Each family was fully compacted
(`kForce` bottommost) and point-read at random with an 8 MiB block cache, files in the OS cache. Sizes are identical
across two runs; CPU and latency are medians of two runs on a shared host.

| Option set | blocks | outcomes | msgs | query index | 4 CFs, B/payment | vs Snappy | compaction CPU | block get p50 | small get p50 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Snappy, 4 KiB (today) | 323.7 | 128.3 | 40.2 | 81.8 | 574.1 | — | 1.39 s | 37 µs | 5 µs |
| ZSTD-3, 4 KiB | 294.0 | 116.3 | 37.5 | 75.5 | 523.4 | −8.8 % | 1.09 s | 13 µs | 3 µs |
| ZSTD-3, dict 32 KiB (train 3.2 MB), 4 KiB | 292.1 | 113.6 | 37.2 | 68.0 | 510.9 | −11.0 % | 2.09 s | 16 µs | 7 µs |
| ZSTD-3, dict 64 KiB (train 6.4 MB), 4 KiB | 292.2 | 113.0 | 37.2 | 67.8 | 510.3 | −11.1 % | 2.58 s | 16 µs | 7 µs |
| ZSTD-3, 16 KiB | 294.0 | 109.9 | 36.4 | 69.6 | 509.9 | −11.2 % | 0.96 s | 13 µs | 6 µs |
| ZSTD-3, dict 64 KiB, 16 KiB | 292.2 | 110.4 | 36.7 | 66.8 | 506.2 | −11.8 % | 2.44 s | 17 µs | 10 µs |
| same, bottommost ZSTD-9 | 293.4 | 106.7 | 34.9 | 66.7 | 501.7 | −12.6 % | 3.17 s | 18 µs | 10 µs |

- **The dictionary's best gain over Snappy is 11.0 to 11.8 % (12.6 % with ZSTD-9 at the bottom), below D10's 15 %
  gate: the dictionary is dropped.** Over plain ZSTD at the same block size the dictionary adds 0.6 to 2.3 points, for 1.9 to
  2.6 times the compaction CPU and twice the small-entry get time.
- `app_blocks` (57 KB values, one compression unit each) gains 9.2 % with plain ZSTD and 9.7 % with a 32 or 64 KiB dictionary.
  M0's 3.1× whole-segment ratio does not carry over to per-value compression.
- Plain ZSTD-3 with 16 KiB blocks reaches 11.2 % at 31 % less compaction CPU than Snappy; ADR-076 r9 adopts it as D10.
- Timings are from the macOS arm64 RocksJava build on a shared host; T10 confirms them on Linux.
- Applied to the benchmark node's figures (343 / 138 / 128 B), plain ZSTD-3 16 KiB would give about 312 / 118 / 111 B
  per payment and the best dictionary about 310 / 119 / 109 B.
