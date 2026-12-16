# ADR-076 — State history archive: per-block change sets in DuckDB and Parquet, proofs rebuilt on demand

- **Status:** Proposed (2026-12-16, r1). Design only; no implementation.
- **Builds on:** ADR-071 (bounded live state: the per-block entry with `parentStateRoot`, D3; storage tiers, D9; the
  anchored-version pins, I14; "blocks are the authoritative record", I10), ADR-059 §7 framework addition 14 (the
  `framework/publication` change-set and checkpoint codecs, `PrehashedTrie`, `RebuildClient`, export leases, the
  `state-publication-store` contribution kind), PR #226 (trie-version pruning without pausing the node) and PR #229
  (parallel mark).
- **Amends:** ADR-071 D9: what the `archive` tier keeps, and §5 "who can answer" for historical state (Q-A). The
  `archive` tier stops keeping every trie version and keeps a state history archive instead.
- **Base:** `integ/all-2026-12` (PR #224) at `3f1f45827`. Every path and line below was read at that commit unless
  another commit is named.
- **Numbering note:** 074 and 075 are taken by the open PR #228. 076 is unused in `adr/` on every remote branch and in
  every open pull request (checked 2026-12-16).
- **Preview rule:** Yano X has no production deployment. The tier changes in place; the "every trie version" archive
  is removed, not kept as a mode. New chains only.
- **Risk:** medium. No consensus, block, proof or on-chain format changes. It changes what a node stores, adds a
  native library (DuckDB) and background I/O to a validator process, and moves historical proofs to a rebuild path.
  The risk is availability of history and interference with throughput, not safety of funds or finality.

**Notation.** D1–D10 are decisions, H1–H9 invariants, T1–T14 tests, M0–M4 milestones, Q1–Q8 open questions. `core/`
is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `pub/` is
`framework/publication/src/main/java/org/yanoproject/x/framework/publication/`. "Change set H" is the set of state
entries that differ between `stateRoot(H−1)` and `stateRoot(H)`. All settings named here are node-local,
restart-required, and never part of consensus identity.

## 1. Context

### 1.1 What the benchmark measured

The 250 M payments/month benchmark (December 2026, benchmark-vm, three nodes, 10,000 accounts, build `248ba30f3`)
ran 10,843,055 payments to tip 26,110. Archive node `c` kept every trie version. Its store, broken down by column
family from the live SST files (every file matched to its RocksDB creation event):

| Part | Column families | GiB | Share | Bytes per payment |
|---|---|---:|---:|---:|
| Trie nodes (every historical version) | `mpf_nodes` | 84.81 | 92.9 % | 8,399 |
| Block bodies (header, certificate, signed envelopes) | `app_blocks` | 3.46 | 3.8 % | 343 |
| Outcome records and lookup | `app_outcomes` | 1.39 | 1.5 % | 138 |
| Indexes (id, topic and sender, dedupe) | `app_msgs`, `app_query_index`, `app_envelope_dedupe_v1` | 1.30 | 1.4 % | 128 |
| Consensus records, effects, observations | `app_meta`, `app_fx_*`, `app_observations_v1`, `app_epoch_observations_v1` | < 0.01 | ~0 | < 1 |
| WAL, logs, manifests | — | 0.38 | 0.4 % | 37 |
| **Total** | | **91.33** | | **9,044** |

- Trie nodes average about 430 B and do not compress (Snappy 1.00×): they are mostly 32-byte hashes. About 18 nodes
  are written per payment: the two account paths a transfer rewrites, with their branch nodes.
- Block data (bodies, outcomes, indexes) is about 0.61 KB per payment.
- A pruned node (`prune-proofs`, `retain-heights` 1,000) on the same chain went from 94.8 GB to 7.7–8.2 GB after one
  pass, with proofs verified to the archive's roots inside the window and `STATE_PRUNED` below it.

At 960 payments/s (about 83 M a day), the trie history alone is about 700 GB a day, roughly 255 TB a year. Block data
is about 50 GB a day. A history kept as trie versions is not a workable design for an archive at that rate.

### 1.2 Messages are already outside the trie

The trie holds no per-message state for proofs. Each finalized block writes one permanent record at
`~yano/finalized-block-messages/v1/block/<u64be height>`
(`framework/api/.../transition/FinalizedBlockMessageRootIndex.java`): `messagesRoot`, `messageCount`,
`outcomesRoot`, `outcomeCount`, `timestampMs`, `parentStateRoot`. A message or outcome is proved by a Merkle path to
the record's root plus a state proof of the record (ADR-071 D1–D3). The 8.4 KB per payment is the **history of
entity state** (balances), not messages.

### 1.3 What already exists

- **Trie diff.** `core/StateExporter.java:86` writes the change set between two retained roots through
  `MpfTrieWalker.diff` (`:138-142`) and the `state-change-set-v1` codec (`pub/ChangeSets.java`), canonical CBOR,
  entries strictly ascending by path. It reads committed nodes without the state lock, under export leases.
- **Export leases.** `MpfAuthenticatedStateBackend.acquireExportLease` (`core/…:395`): pruning keeps every height from
  the lowest active lease on, until the lease closes or the tip passes its age bound (`lowestActiveLease`, `:304`).
- **Rebuild.** `pub/PrehashedTrie.java` loads entries as `put(path, valueHash)` and produces roots and proof wires
  equal to a normal trie's (a test pins this). `pub/RebuildClient.java` rebuilds an anchored root from a checkpoint
  plus change sets, checking every base and resulting root.
- **Stores.** `framework/cardano/.../PublicationStores.java`: object-store targets (`file`, `s3`, `ipfs`) created
  through the `state-publication-store` contribution kind, used by the ADR-059 data-availability publisher.
- **DuckDB.** `duckdb_jdbc` 1.5.1.0 is in `gradle/libs.versions.toml:118`. DuckLake is not usable yet: it needs a
  downloaded extension, which Yano does not ship for every JVM platform (`distribution/jvm/jvm-distribution.gradle:95`,
  bloxbean/yano#137).
- **Tiers.** `core/StorageTierSettings.java`: `archive` (default) keeps every trie version; `prune-proofs` keeps a
  window (`state.proof-pruning.retain-heights`, default 10,000) plus anchored versions from the latest L1-stable anchor
  (I14) and all block data; `prune-history` also drops block data below the anchor horizon.

The ADR-059 data-availability publisher is a different thing: it publishes one change set per **anchor**, redacted by
disclosure rules, to independent stores, pinned in genesis, so users can exit without an operator. The history archive
is per **block**, full values, node-local and operator policy. It reuses the codecs, the diff and the store plugins.

## 2. Goals and non-goals

**Goals.**

1. Archive storage for state history of a few hundred bytes per payment instead of 8.4 KB (§7).
2. Nothing lost: the state at any height from the archive's start is reconstructible from the archive alone, and
   every proof a trie-version archive could serve can still be produced, byte for byte (H4, H7).
3. The archive never affects consensus, and its work does not measurably reduce validator throughput (H1, H6, T10).
4. Local files by default; optional, asynchronous upload to S3-compatible object storage (D7).
5. Archive files need no trust: a wrong or tampered file can make history unavailable, never make a wrong proof
   verify (H3).

**Non-goals.**

- Changing blocks, the per-block entry, proofs, anchors or on-chain verifiers.
- Moving block bodies out of RocksDB (Q5). Block bodies stay on every `archive` and `prune-proofs` node for catch-up.
- Querying history with SQL over object storage from the node (needs DuckDB extensions; §11).
- The ADR-059 data-availability publication, which is unchanged.

## 3. Threat model and trust assumptions

- **Verifiers trust only anchored or certified roots**, as in ADR-071 §3. A historical proof is checked against such
  a root and the per-block entry chain (ADR-071 Q-A); the archive is never a trust root.
- **Archive files are untrusted**, local or remote. Anyone with write access to the directory or bucket can delete or
  alter them. Every rebuild checks each change set's resulting root against the block's `stateRoot` and every
  snapshot's root against its height's `stateRoot` (H3), so tampering causes refusal, not a wrong answer.
- **Block roots for those checks** come from the node's certified headers or the per-block entries proved under a
  trusted root; the archive also stores them, but a rebuild that serves a proof re-checks the final root against a
  trusted one (D8).
- **Confidentiality.** The archive holds full state values, the same data a node serves to anyone who may query it.
  On a chain whose state is not public, the bucket must be private and encrypted at rest; that is operator policy
  (Q7). Credentials for object storage are node-local secrets and are never logged.
- **Availability.** A validator must keep finalizing when the archive's disk is full, the bucket is down, or DuckDB
  fails (H1, D6).

## 4. Decisions

### D1. The `archive` tier keeps a state history archive instead of every trie version

ADR-071 D9's tier table changes in place:

| Tier | Trie versions | Block bodies, ids, outcomes, indexes | State history archive |
|---|---|---|---|
| `archive` (default, Q1) | window plus every anchored version from the latest L1-stable anchor (I14) | all | **on**: per-block change sets and snapshots (D2–D7) |
| `prune-proofs` | window plus anchored versions (I14) | all | off |
| `prune-history` | window plus anchored versions (I14) | window | off |

- The mode that keeps every trie version is removed (preview rule). A trie-version archive answers an old proof
  instantly; the history archive answers it after a rebuild (D8). That latency is the trade for 8.4 KB per payment.
- `archive` and `prune-proofs` differ only in the history archive. Both keep every block, so both serve catch-up from
  genesis and both can reconstruct any state by replay (ADR-071 I10). The archive makes that reconstruction fast,
  cheap to store and portable to object storage.
- The startup refusals of ADR-071 D9 stay: a tier is never raised in place. Turning `archive` on for a store that was
  `prune-proofs` is allowed: the archive starts at the next retained height with a base snapshot (D5), and earlier
  history comes from a backfill (D9).

Rejected: keeping the trie-version archive as an extra mode (a second history format to maintain, and the storage
cost is what this ADR removes); making the history archive a separate flag on every tier (three tiers already
express the operator's choice; `prune-history` plus a change-set archive is Q5).

### D2. The history record is per-block change sets plus periodic snapshots

- **Change set H**: every entry that differs between `stateRoot(H−1)` and `stateRoot(H)`, as `MpfTrieWalker.diff`
  yields it: a put with the full key and value, or a delete with the key. It includes the block's own per-block entry
  (ADR-071 D1). Full values, no disclosure rules.
- **Block row H**: height, `stateRoot(H−1)`, `stateRoot(H)`, block hash, timestamp, entry count, and the blake2b-256
  digest of the canonical `state-change-set-v1` encoding of change set H (`pub/ChangeSets.java`, with the chain's
  publication identity and the "all entries full" rule set). The digest makes two archives of the same chain
  comparable without comparing files.
- **Snapshot S**: every live entry at height S, sorted by key, with `stateRoot(S)`.
- Nothing else. Outcomes and messages are in blocks, which every `archive` node keeps.

The state at height H is `snapshot(S) + change sets S+1..H` for the newest snapshot `S ≤ H`.

Rejected: storing trie nodes (the cost this ADR removes); reverse diffs from the tip (Erigon-style; equivalent size,
but a rebuild then needs the tip, which an archive copied to object storage does not have); re-execution only, with no
change sets (needs every block's execution, signature checks included, from the last snapshot: the benchmark's serial
apply ceiling was about 385–560 payments/s, so one day of 960/s history, about 83 M payments, would take 1.7–2.4
days to replay).

### D3. Change sets come from a trie diff of recent retained versions, off the commit path

- An **exporter** task on its own single thread follows the finalized tip. For each height H it holds an export
  lease on H−1 and H, runs `MpfTrieWalker.diff(stateRoot(H−1), stateRoot(H))`, and hands the entries to the archiver
  (D4). It reads committed nodes only; it never takes the state write lock and never runs on a consensus, execution,
  commit or proof-serving thread.
- The diff skips every subtree whose node is the same in both versions (`core/MpfTrieWalker.java:19`), so it reads
  only the nodes on changed paths; those nodes were written moments earlier and are usually in the
  node cache or the RocksDB block cache. M0 measures the cost per block (T1).
- **Pruning gate.** The exporter keeps one lease at its **export watermark** `W`, the newest height whose change set
  is committed to the archive catalog. Pruning keeps every version from `min(window floor, I14 pins, W)` on, as it
  already does for leases. So a trie version is pruned only after the change set that needs it as a base is in the
  archive (H2).
- **Lag bound.** If the exporter falls more than `storage.history.max-lag-heights` (default 50,000, Q6) behind the
  tip, the lease is released, pruning resumes at its normal floor, and the archive records a **gap** from `W+1` to the
  height where export resumes (at a new base snapshot, D5). The node reports the gap in status as `DEGRADED`. A gap is
  filled later by a backfill (D9). Disk on the validator is therefore bounded by the window plus the lag bound, even
  when the archive is broken.

Rejected (for now, Q2): capturing the block's write set at commit, in the commit's RocksDB batch. It is cheaper per
block than a diff, but it puts archive work on the commit path, needs its own normalization (a put of an unchanged
value, a delete of an absent key), and duplicates what the diff already gives canonically. It is the fallback if T1
shows the diff cannot keep up at 960/s.

### D4. Local format: a DuckDB catalog and active segment, sealed segments as Parquet with ZSTD

The archive lives in a directory next to the ledger, `<ledger>-history/` by default
(`storage.history.dir`):

```
<ledger>-history/
  catalog.duckdb                      # catalog and the active segment (DuckDB database file)
  segments/<from>-<to>/changes.parquet  # sealed, immutable: height, ordinal, key, value (NULL = delete)
  segments/<from>-<to>/blocks.parquet   # sealed, immutable: one block row per height (D2)
  segments/<from>-<to>/manifest.json    # file names, sizes, SHA-256, height range, first and last roots
  snapshots/<height>/state.parquet      # sorted by key
  snapshots/<height>/manifest.json
```

- **Catalog** (`catalog.duckdb`): tables `segments`, `snapshots`, `gaps`, `uploads`, and the active segment's
  `changes` and `blocks` tables. Each height's rows and the watermark move in **one DuckDB transaction**, so a crash
  leaves either the whole height or none of it (H8).
- **Sealing.** Every `storage.history.segment-heights` heights (default 10,000, Q6), the archiver writes the active
  segment with `COPY … TO … (FORMAT parquet, COMPRESSION zstd)` to a temporary name, fsyncs, renames into place,
  writes the manifest the same way, records the segment as sealed, and then deletes its rows from the active tables.
  A sealed segment is never rewritten (H5).
- **Why Parquet for sealed data.** It is immutable, columnar and compressed (keys and values compress well by column;
  M0 measures it, T2), readable by DuckDB, Spark, Athena and most data tools, and safe to copy to object storage as
  is. The DuckDB file is used where transactions matter: the catalog and the open segment.
- **DuckDB in the node process** runs only on the archiver's own thread with `threads=1`, a `memory_limit`
  (`storage.history.memory-limit-mb`, default 256), `temp_directory` inside the archive directory,
  `autoinstall_known_extensions=false` and `autoload_known_extensions=false`. Parquet support must come from the JDBC
  jar itself; M0 confirms this on Linux x86-64, Linux arm64 and macOS arm64 (T3). If DuckDB cannot load on the
  platform, a node configured as `archive` refuses to start with the setting to change; nothing falls back silently.
- No DuckLake (bloxbean/yano#137, and a catalog database is enough for one writer).

Rejected: only `.duckdb` files for sealed data (fine locally, but a DuckDB file is a mutable database format tied to
the storage version of the library; Parquet is a stable interchange format for object storage); a RocksDB column
family for change sets (stays on the validator's disk, no columnar compression, no object-storage story); DuckLake
(above).

### D5. Snapshots: one taken from the node at the start, later ones folded from change sets

- **Base snapshot.** When the archive starts (a new chain at genesis, a store switched to `archive`, or the restart
  after a gap), the exporter writes the state at its first height H₀ from the node's trie under a lease
  (`StateExporter.writeCheckpoint`'s walk, full values) into `snapshots/<H₀>/`. On a new chain this is the genesis
  state and is small.
- **Folded snapshots.** Every `storage.history.snapshot-every-heights` heights (default 100,000, Q6), the archiver
  builds `snapshot(S₂)` from `snapshot(S₁)` plus change sets `S₁+1..S₂` in DuckDB: the last write per key wins, deletes
  remove the key, the result is sorted by key. This is a columnar merge on the archiver thread; it reads no trie nodes
  and costs the validator nothing but disk I/O.
- A folded snapshot is **not trusted** until a rebuild loads it and its root equals `stateRoot(S₂)` (D8, H3). The
  history tool's `verify` (D8) checks every snapshot and chain of change sets; a snapshot that fails is marked bad and
  the previous one is used. A sealed segment may be checked the same way after sealing, off the node (T6).

Rejected: a full trie walk on the node at every snapshot (minutes to hours of random reads at 10 M accounts, on the
validator); no snapshots (every rebuild would replay change sets from the archive's start).

### D6. The archive is asynchronous, bounded and cannot stop the validator

- **Threads.** One exporter thread and one archiver thread, both daemon threads below normal priority, plus one
  uploader thread when D7 is on. No archive work runs on, waits for, or holds a lock taken by the consensus, execution,
  commit, gossip or API threads.
- **Hand-off.** The exporter passes each height's entries to the archiver through a bounded queue (by bytes). When
  the queue is full the **exporter** waits; the commit path never does. Lag shows up as a growing distance between the
  tip and `W`, which status reports, and is bounded by D3's lag bound.
- **Failures.** A DuckDB error, a full disk or an I/O error stops archive work, records the error, keeps the lease
  until the lag bound, and retries with backoff. It never throws into the node's lifecycle, and a fatal error in an
  archive thread is logged before anything else (a process-fatal error is still rethrown, as elsewhere).
- **Disk guard.** The archiver stops writing when free space on the archive's volume falls below
  `storage.history.min-free-mb` (default 2,048), so the archive cannot fill the ledger's volume when both share it.
- **Crash safety.** Heights are committed transactionally (D4); sealed files appear only by rename after fsync; after
  a restart the exporter resumes at `W+1`. If `W+1`'s base version was pruned while the node was down (only possible
  past the lag bound), the archive records a gap and restarts with a base snapshot.
- **Status.** `/status` gains `storage.history`: state (`OK`, `LAGGING`, `DEGRADED`, `FAILED`), watermark, lag,
  gaps, last snapshot, last sealed segment, upload backlog, last error. Metrics for the same.

### D7. Optional upload to S3-compatible object storage

- `storage.history.stores` names upload targets created through the existing `state-publication-store` contribution
  kind (D4's files are plain objects; `s3` covers AWS S3, MinIO and RustFS). Default: none, local files only.
- The **uploader** uploads each sealed segment and snapshot, files first and manifest last, under
  `<chain-id>/history/v1/segments/<from>-<to>/…` and `…/snapshots/<height>/…`. It verifies each object (size and
  SHA-256 from the manifest; a read-back when the store cannot return a checksum) before marking it uploaded. Uploads
  are idempotent: an object that already exists with the same checksum counts as uploaded.
- One upload at a time, retried with backoff; an optional rate limit (`storage.history.upload-max-mbps`). An outage
  only grows the local backlog; status shows it.
- **Local retention** (`storage.history.local-retention`): `all` (default) keeps every file locally; a height or
  duration keeps only newer sealed files, and deletes older ones **only after** every configured store holds them
  verified (H5). The catalog, the active segment and the newest snapshot always stay local.

### D8. Historical proofs are rebuilt by a history tool, not by the validator

- A new command group, `appchain history`, reads an archive (a local directory, or a store plus a local cache):
  - `appchain history prove --height H --key K [--anchor A]` rebuilds state H and writes the proof package that
    ADR-071 Q-A describes, including the per-block entry proof against the trusted root;
  - `appchain history state --height H --key K` prints the value;
  - `appchain history verify [--from --to]` checks every snapshot root and change-set chain (H3);
  - `appchain history serve` answers the same queries over read-only HTTP, for operators who want an endpoint.
- **Rebuild.** Load the newest verified snapshot `S ≤ H`, apply change sets `S+1..H`, checking each resulting root
  against the block row, then check `stateRoot(H)` against a trusted source: the node's certified header for H, or
  `entry(H+1).parentStateRoot` proved under an anchor (ADR-071 D3). Only then generate the proof.
- The rebuild uses the node's own MPF code in a temporary on-disk store, so proofs are byte-identical to what a
  trie-version archive would have served (H4, T5). An on-heap `PrehashedTrie` is used only when M0 shows the state
  fits (T4).
- A rebuilt state may be cached and moved forward for nearby queries.
- The node's history routes keep answering `STATE_PRUNED` below the window. They add the configured
  `storage.history.public-url` (Q8), if any, so a client knows where to ask.
- The tool never runs inside the validator process.

### D9. Backfill fills gaps and builds archives for history the archive never saw

`appchain history backfill --from F --to T` re-executes blocks F..T on a stopped copy or a dedicated replay node,
starting from a snapshot at or below F (or genesis), and writes change sets in the same format. This works because
`archive` and `prune-proofs` keep every block body. It fills D3 gaps and builds an archive for a chain that ran
without one. Output is checked like any other segment (H3).

### D10. Block data stays in RocksDB; its bottommost level uses ZSTD

- Block bodies, outcome records and indexes stay in their column families (non-goal; Q5).
- The block-data column families (`app_blocks`, `app_outcomes`, `app_msgs`, `app_query_index`) use ZSTD for the
  bottommost level and LZ4 elsewhere, instead of Snappy everywhere. This is a node-local storage option, not a
  format: RocksDB reads either, and old files change as compaction rewrites them. `mpf_nodes` keeps its current
  setting (hashes do not compress). M0 measures the ratio on benchmark data (T11); if the gain is under 15 %, D10 is
  dropped.

## 5. Queries after this change

| Query | `archive` node | History tool on an archive | `prune-proofs` | `prune-history` |
|---|---|---|---|---|
| Current state | yes | — | yes | yes |
| Q-A state at H, H in window or anchored at/after the latest L1-stable anchor | yes | yes | yes | yes |
| Q-A state at H, older | `STATE_PRUNED` + archive hint | yes, by rebuild | replay | replay above its window |
| Q-B message X, Q-C outcome of X | any H | — | any H | window |
| Serve catch-up | from genesis | — | from genesis | above its window |

## 6. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| H1 | No consensus, execution, admission, validity or vote decision reads the archive, and no archive failure blocks or delays a commit. | D3, D6 |
| H2 | On an `archive` node, a trie version at height h ≥ the archive start is pruned only after change set h+1 is committed to the catalog, or after a gap starting at h+1 is recorded. | D3 |
| H3 | A rebuild serves a value or proof for height H only after every applied change set reproduced its block row's root and `stateRoot(H)` equals a trusted root; any mismatch is a refusal with the failing height, never an answer. | D5, D8 |
| H4 | A proof produced by the history tool for height H is byte-identical to the proof a node holding trie version H produces. | D8 |
| H5 | Sealed segments, snapshots and manifests are immutable once named; an upload is complete only when verified; a local file is deleted only after every configured store holds it verified and the retention rule allows. | D4, D7 |
| H6 | Archive work runs only on its own threads, holds no state or commit lock, and its memory is bounded by the queue bound plus DuckDB's `memory_limit`. | D4, D6 |
| H7 | Without gaps, the state at every height from the archive start is reconstructible from the archive alone; with gaps, from the archive plus a backfill from blocks. | D2, D5, D9 |
| H8 | After a crash at any point, the catalog's watermark names the last fully committed height, and resuming produces the same rows as an uninterrupted run. | D4, D6 |
| H9 | Two `archive` nodes of the same chain record the same change-set digest for every height both hold. | D2 |

## 7. Sizing

> r1 gives estimates; M0 replaces them with measurements (Q6). Estimates are marked.

| Item | Per payment | At 250 M payments/month | At 960 payments/s |
|---|---:|---:|---:|
| Today's archive: trie versions | 8,399 B (measured) | 2.1 TB/month | ~700 GB/day |
| Block data in RocksDB (bodies, outcomes, indexes) | 609 B (measured) | 152 GB/month | ~50 GB/day |
| Change sets, Parquet ZSTD | **M0** (estimate 60–150 B) | 15–38 GB/month | 5–12 GB/day |
| Snapshot, per live account | **M0** (estimate 60–100 B) | 0.6–1 GB per snapshot at 10 M accounts | same |
| Trie window, 1,000 heights at 960 payments per block | — | — | ~8 GB (estimate: 960 k payments × 8.4 KB) |

With the history archive, an `archive` node grows by roughly block data plus change sets, about 0.7 KB per payment,
against about 9 KB today: on the order of 2 TB a year at the 250 M/month average (most of it block data, which D10
reduces) and about 20 TB a year at a sustained 960/s, with old segments movable to object storage.

**The trie window.** Keeping trie versions for two days is not needed for proofs: on-chain proofs target anchored
roots, which I14 pins from the latest L1-stable anchor on, whatever the window. A long window is expensive: the mark
phase of a pruning pass walks every node written inside it (PR #226), about 12 nodes per payment; a two-day window at
960/s is on the order of 2 billion nodes and about 1.4 TB. With the history archive the window only needs to cover
fast recent proofs: `retain-heights` 1,000 is the lean (Q3). Two days of **history** stays local cheaply as block
data and change sets.

## 8. Verification

| ID | Test | Evidence |
|---|---|---|
| T1 | Exporter cost: diff time and node reads per block at 96, 480 and 960 payments per block; it must keep up with the tip at 960/s on benchmark-vm with one thread. | M0 numbers, M4 run |
| T2 | Sizes: change sets and snapshots in Parquet ZSTD and in a DuckDB file, bytes per payment and per account, from real payment state. | M0 numbers |
| T3 | DuckDB loads and writes Parquet with no extension download on Linux x86-64, Linux arm64, macOS arm64. | M0 |
| T4 | Rebuild cost: snapshot load per 1,000 entries, change-set apply per block, heap and disk used. | M0 |
| T5 | Proof identity: for random heights and keys on an `archive` run, the history tool's proof equals the trie-version proof byte for byte (run against a temporary trie-version store in the test). H4 | M2 |
| T6 | Tamper: flip a value, drop a row, reorder rows, swap a snapshot; every case refuses with the failing height. H3 | M2 |
| T7 | Crash injection at each step (mid-height, mid-seal, mid-rename, mid-upload, mid-snapshot fold); restart produces identical catalog rows and files. H8, H5 | M1, M3 |
| T8 | Pruning gate: with the archiver blocked, pruning stops at `W`; past the lag bound, a gap is recorded, pruning resumes, status is `DEGRADED`; a backfill closes the gap and `verify` passes. H2, H7 | M1, M4 |
| T9 | Failure isolation: DuckDB error, disk full, store outage, archive directory removed; the node keeps finalizing and serving. H1, H6 | M1, M3 |
| T10 | Throughput A/B on benchmark-vm: `archive` (new) against `prune-proofs` at 96/s, 480/s and 960/s (par8), each long enough for at least two segment seals and one snapshot fold; throughput and p95 within run-to-run noise (target: under 3 % difference). H1 | M4 |
| T11 | Block-data compression: ZSTD-bottommost ratio and compaction CPU on benchmark data (D10). | M0 |
| T12 | Upload: idempotent re-upload, interrupted upload, checksum mismatch, local retention deletes only verified files. H5 | M3 |
| T13 | Determinism: two `archive` nodes of one chain record equal change-set digests. H9 | M1 |
| T14 | Long run: 24 h at 960/s with upload to a local MinIO, then `verify` over the whole archive and proofs at random old heights checked against the anchors. | M4 |

## 9. Milestones

Each milestone is a PR stacked on the previous one.

| ID | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | Measurements T1–T4, T11 on real payment state; DuckDB platform check. No behaviour change. Updates §7 and the defaults (Q6). | ADR proposed | numbers recorded with commands and commits |
| M1 | Tier change (D1), exporter, pruning gate and lag bound (D3), catalog and segments (D4), base snapshot (D5), isolation and status (D6), D10 if M0 keeps it | ADR accepted; PR #226 merged | T7, T8, T9, T13; H1, H2, H5, H6, H8, H9 |
| M2 | Folded snapshots (D5), `appchain history prove/state/verify/serve` (D8), archive hint on `STATE_PRUNED` | M1 | T5, T6; H3, H4 |
| M3 | Upload and local retention (D7) | M2 | T7 (upload steps), T9 (store outage), T12; H5 |
| M4 | Backfill (D9); qualification on benchmark-vm | M3 | T8 (backfill), T10, T14; H7 |

Every milestone runs `test`, `verifyArtifactInventory` and `verifyJvmOnlyBuild`; M1 and M4 also run
`integrationTest`.

## 10. Risks

- **Throughput interference.** The exporter adds random reads and the archiver adds sequential writes on the
  validator's disk. Mitigation: one thread each, below normal priority, no locks shared with the commit path,
  back-pressure that only grows lag (D6), and the A/B gate T10. If T10 fails at 960/s, the write-set capture of D3's
  rejected alternative is the fallback (Q2).
- **Native library in the validator.** A DuckDB fault could take down the JVM. Mitigation: DuckDB is used only by the
  archiver, with fixed threads and memory; the pinned version is qualified in T3 and T14. If a fault appears, the
  archiver can move to a separate process behind the same catalog (Q4).
- **History unavailable when the archive is broken and not noticed.** Mitigation: status `DEGRADED` and metrics; the
  gap is always recoverable by backfill because blocks are kept (H7).
- **Slow old proofs.** A rebuild applies up to `snapshot-every-heights` change sets. Mitigation: snapshot interval
  chosen from T4; cache in `serve`.
- **Snapshot fold bug.** A folded snapshot with a wrong value would be refused at its first use (H3), not served.
  Mitigation: `verify` after each fold in M2 tests, and the previous snapshot as fallback.

## 11. Related findings (out of scope)

- Block data is now the larger part of an `archive` node's growth (609 B per payment). Moving old block bodies to the
  archive as well, so a `prune-history` validator plus an object-store archive still serves catch-up from genesis, is
  a later decision (Q5).
- SQL over archive segments in object storage from DuckDB needs the `httpfs` extension (same issue as yano#137).
- A process-fatal error in the pruning task currently ends it without a log line before the rethrow (a follow-up
  from the review of PR #226). D6 requires the archive threads to log first.

## 12. Open questions

- **Q1. Default tier.** ADR-071 r4.6 made `archive` the default so nothing is pruned without the operator's choice.
  With D1, `archive` prunes trie versions but loses no history. Lean: keep `archive` as the default.
- **Q2. Diff or write-set capture.** Lean: diff (D3); switch to write-set capture only if T1 or T10 fails.
- **Q3. Default `retain-heights` on an `archive` node.** Lean: 1,000 (proofs against anchors are covered by I14;
  older heights come from the archive). `prune-proofs` keeps 10,000.
- **Q4. In-process archiver or a separate process.** Lean: in-process with the D6 limits; revisit only if T9, T10 or
  T14 show a problem.
- **Q5. Block bodies in the archive.** Lean: not in this ADR. Bodies stay in RocksDB on `archive` and `prune-proofs`.
- **Q6. Defaults** for `segment-heights` (lean 10,000), `snapshot-every-heights` (lean 100,000) and `max-lag-heights`
  (lean 50,000). M0 fixes them from T1, T2 and T4.
- **Q7. Encryption.** Lean: rely on the bucket's encryption at rest and private access; no archive-level encryption
  in v1.
- **Q8. A public history endpoint.** Lean: `appchain history serve` is something an operator chooses to run;
  `storage.history.public-url` only advertises it.

## 13. Pinned references

- DuckDB JDBC `org.duckdb:duckdb_jdbc:1.5.1.0` (`gradle/libs.versions.toml:118`); M0 records the exact Parquet and
  extension behaviour of this version.
- `state-change-set-v1` and checkpoint formats: `framework/publication/src/main/resources/state-publication-v1.cddl`
  at `3f1f45827`.
- Benchmark evidence: 250 M/month benchmark, December 2026, build `248ba30f3`, column-family breakdown of node `c`
  (`yano-x-drill-evidence/bench250/analysis/storage-breakdown.md`).

## Revision history

- **r1** (2026-12-16): initial proposal.
