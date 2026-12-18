# ADR-076 — State history archive: per-block write records in compressed CBOR chunks, proofs rebuilt on demand

- **Status:** Accepted (2026-12-17, r15h; accepted by the maintainer after Fable and Codex approval); **r16**
  (2026-12-18, approved by the maintainer; r16a applies Fable's review rulings) adds append-only per-block entry parts
  to snapshots and milestone M8, and restates T4. Implementation in progress: M1–M3 merged (PRs #232–#234); M6 is
  PR #235, M4 PR #236, M5 PR #239; M8 is implemented in PR #255 (open, reviewed); M7 is deferred by maintainer
  decision. r2 answers the Fable and Codex reviews of r1
  (`98336c05c`; Codex findings triaged by Fable) and records the M0 measurements; r3 answers their reviews of r2
  (`e553364e2`); r4 applies Fable's approval notes on r3 (`9599fe47c`) and Codex's r3 review; r5 answers Codex's review of r4
  (`3232ba745`, Fable approved r4); r6 answers Codex's review of r5 (`c732b4937`, Fable approved r5); r7 answers Codex's review of r6
  (`a26d20727`, Fable approved r6); r8 aligns with the M1b review; r9 records T3 and T11 (D10 changed); r10 aligns D5, D8 and H6 with the M2 implementation review; r11 records the maintainer's budget decision; r12 the DuckLake and lever-5 directions; r13 adds the optional body
  archive (D11, lever 5) and M5, r13b applies Fable's net list on its reviews; r14 replaces Parquet with CBOR records in
  ZSTD chunks (D4, M6); r15 applies Fable's net list on its reviews (D11's record-level check, r13's sealing); r16
  answers the snapshot growth found after acceptance (§1.5); see the revision history.
- **Builds on:** ADR-071 (bounded live state: the per-block entry with `parentStateRoot`, D3; storage tiers, D9; the
  anchored-version pins, I14; "blocks are the authoritative record", I10), ADR-059 §7 framework addition 14 (the
  `framework/publication` codecs, `PrehashedTrie`, the `state-publication-store` contribution kind), PR #226
  (trie-version pruning without pausing the node) and PR #229 (parallel mark).
- **Amends:** ADR-071 D9: what the `archive` tier keeps, its startup rule, and §5 "who can answer" for historical
  state (Q-A). The `archive` tier stops keeping every trie version and keeps a state history archive instead.
- **Scope:** a framework feature of every MPF chain, in `framework/core` and the `appchain` CLI. Nothing in it is
  specific to payments; payments is the first heavy user and the source of the measurements.
- **Base:** `integ/all-2026-12` (PR #224) at `3f1f45827`. Every path and line below was read at that commit unless
  another commit is named. r16's references marked "M5" are at `feat/adr076-m5-body-archive` (PR #239) `8ac60477c`.
- **Numbering note:** 074 and 075 are taken by the open PR #228. 076 is unused in `adr/` on every remote branch and in
  every open pull request (checked 2026-12-16).
- **Preview rule:** Yano X has no production deployment. The tier changes in place; the "every trie version" archive
  is removed, not kept as a mode. New chains only.
- **Risk:** medium. No consensus, block, proof or on-chain format changes. It adds one append to the block's commit
  batch, a pure-Java ZSTD codec used off the commit path (r14; r1–r13 used DuckDB), and background I/O to a
  validator, and it moves old historical proofs to a rebuild path. The risk is availability of history and
  interference with throughput, not safety of funds or finality.

**Notation.** D1–D11 are decisions, H1–H11 invariants, T1–T23 tests, M0–M8 milestones, Q1–Q12 open questions. `core/`
is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `pub/` is
`framework/publication/src/main/java/org/yanoproject/x/framework/publication/`. "Write record H" is the set of
application state writes of block H (D2). All settings named here are node-local, restart-required, and never part of
consensus identity.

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
  are **written** per payment (191.7 M rows for 10.84 M payments); a pruning pass **reaches** about 12 per payment of
  window. Both figures are at 10,000 accounts; a deeper trie at more accounts writes more.
- A `prune-proofs` node (`retain-heights` 1,000) on the same chain went from 94.8 GB to 7.7–8.2 GB after one pass.

At 250 M payments a month (3 billion a year), today's `archive` grows about 27 TB a year; at a sustained 960/s, about
255 TB a year of trie history alone. That is not a workable design for an archive.

### 1.2 Messages are already outside the trie

Each finalized block writes one permanent record at `~yano/finalized-block-messages/v1/block/<u64be height>`
(`framework/api/.../transition/FinalizedBlockMessageRootIndex.java`): `messagesRoot`, `messageCount`, `outcomesRoot`,
`outcomeCount`, `timestampMs`, `parentStateRoot`. A message or outcome is proved by a Merkle path to that record plus
a state proof of the record (ADR-071 D1–D3). The 8.4 KB per payment is the **history of entity state** (balances,
replay windows), not messages. Message bodies live in `app_blocks`, outcome records in `app_outcomes`.

### 1.3 M0: what a change-based history costs (measured)

`adr/benchmarks/076-m0/RESULTS.md`: real asset-payments transfers through the production commit path at
`3f1f45827`, 100 payments per block, 10k, 100k and 1M wallets, Apple silicon, JDK 25, DuckDB JDBC 1.5.1.0.

| Measure | 10k | 100k | 1M |
|---|---:|---:|---:|
| State entries changed per payment (puts / deletes) | 4.04 (3.03 / 1.01) | 4.04 | 4.04 |
| Raw key+value bytes per payment | 424.5 | 424.5 | 424.5 |
| Parquet ZSTD-3, 1,000-block segment, bytes per payment | 164 | 224 | 225 |
| Snapshot, Parquet ZSTD-3, bytes per live account | — | 228 | 233 |
| Trie diff of a just-committed block, ms (vs apply+commit) | 7.4 (19.4) | 9.9 (18.2) | 18.1 (30.9) |
| Same diff later, cold, ms | 109 | 35 | 93 |
| Rebuild with `PrehashedTrie`: roots matched, proofs byte-identical | 1,000/1,000, 48/48 | same | same |
| `PrehashedTrie` heap per loaded entry (all on-heap) | 2,338 B | 2,506 B | 2,844 B |

- A third of the change bytes is the ADR-071 replay-window marker (a put, and a delete five minutes later).
- A trie diff costs 40–60 % of the block's apply time while the versions are hot, and 2–6× when cold. An exporter
  that diffs trie versions cannot catch up once it lags. This decides D3.
- `PrehashedTrie` keeps everything on heap and never frees replaced nodes: about 90–100 GB at 10 M accounts
  (estimate). The rebuild path needs a disk-backed trie (D8).
- DuckDB writes and reads Parquet with no extension: `parquet` is statically linked in the JDBC jar, and nothing was
  downloaded with auto-install and auto-load off (macOS arm64). (r14 removes DuckDB from the archive.)
- Block bodies: 567 B raw per payment; ZSTD-3 1.93× per block against Snappy 1.75×, 3.1× over a whole segment.
  Outcomes: 241 B raw, about 2×.

### 1.3a r14 format POC: CBOR records in ZSTD chunks (measured)

M0's change sets and snapshot re-encoded as D4's canonical CBOR records (`[height, entries]`; snapshot `[key, value]`)
in chunks of 4 or 16 MiB, each one ZSTD frame: libzstd 1.5.6 through python-zstandard (default parameters: window
log 21 at level 3, 22 at level 9), and aircompressor-v3 3.17 pure Java on the same chunks (macOS arm64, JDK 25.0.2;
every frame decoded back and compared). The script and outputs are not yet in the repository; M6 adds them under
`adr/benchmarks/076-m0/`.

| Write records, bytes per payment | 10k accounts, 10,000 heights | 100k, 1,000 heights | 1M, 1,000 heights |
|---|---:|---:|---:|
| Parquet ZSTD-3 (M1–M2 format) | 161.3 | 224.2 | 224.9 |
| CBOR, libzstd level 3, 4 or 16 MiB chunks | 196.5 | 196.4 | 197.3 |
| CBOR, libzstd level 9, 16 MiB chunks | 101.9 | 194.2 | 194.6 |
| **CBOR, aircompressor pure Java (fixed level 3), 16 MiB chunks** | **196.5** | **196.5** | **197.4** |

- Snapshot at 1 M accounts, bytes per account: Parquet 236.7; CBOR 4 MiB chunks, libzstd level 3 195.4, level 9
  191.8, level 19 185.4; aircompressor 195.4. Level 19 takes 20–70× the time of levels 3 and 9 for at most 3 % fewer
  bytes (0.2–1.6 % on write records at the reference loads).
- The 10k run's 10,000-height segments repeat a small working set within a few MiB, which level 9's 4 MiB window
  finds (142.9 B with 4 MiB chunks, 101.9 B with 16 MiB) and level 3's 2 MiB window does not; Parquet's columns also
  gain there. The reference loads (100k and 1M accounts) show no such effect, and no gain from a keys-then-values
  layout (193–224 B).

### 1.4 What already exists

- **The block's write set at commit.** The MPF candidate stages every state write of a block, the kernel's per-block
  entry included, in `pending` (`core/MpfAuthenticatedStateBackend.java` `put` `:759`, `delete` `:769`); `flush()`
  moves them to `flushed` (`:946`) on both the per-key and the parallel `applyBatch` branch. `prepare()` computes the
  root (`:977`) and then clears them (`releaseReads()`, `:980`).
- **One commit point.** Every production block commit goes through `AppLedgerStore.commitBlock(block, hash,
  StagedStateCommit, batch, metaWrites)` (`core/AppLedgerStore.java:1993-2001`), which stages the state commit into
  the block's synced RocksDB batch. Its callers are `AppChainEngine.java:1173` (certified catch-up), `:4380`
  (finalization) and `FxBlockApplier.java:121` (replay). The root-only overloads at `:1975` and `:1984` have no
  main-source caller.
- **Rebuild pieces.** `pub/PrehashedTrie.java` (proof wires equal to a normal trie's; a test pins this),
  `core/MpfTrieWalker.java` (`diff`, used here only as a test oracle).
- **Stores.** `framework/cardano/.../PublicationStores.java`: `file`, `s3`, `ipfs` targets through the
  `state-publication-store` contribution kind, create-only and immutable, keys `v<digits>/…`
  (`StatePublicationStore.KEY`); S3 reads go through an unsigned GET on `read-base-url` (`S3PublicationStore.java:156-161`).
- **Tiers.** `core/StorageTierSettings.java`: `archive` (default) keeps every trie version and refuses a store with
  `oldestProvableHeight > 1` (`:156-157`); `prune-proofs` keeps a window (`retain-heights`, default 10,000) plus the
  anchored versions from the latest L1-stable anchor (I14) and all block data; `prune-history` also drops block data
  below the anchor horizon. A `classic-jmt` chain keeps every version in every tier.

### 1.5 Snapshot growth and old-proof time (found after acceptance, r16)

- **Every snapshot holds every height's per-block entry.** The kernel writes one entry per block and never changes or
  deletes it (ADR-071 D1; `entryKey(H)` is a 40-byte prefix plus `u64be(H)`,
  `framework/api/.../transition/FinalizedBlockMessageRootIndex.java:20-24`). One entry costs about 106 B in D4's codec
  (r16's **estimate**: a synthetic entry of three 32-byte hashes and a 48-byte key, CBOR and ZSTD-3); M8 measured
  107.6 B per height (T22, r16b). A snapshot at height H is therefore about the account part (174 MB at 1 M accounts
  on payment state, M4 qualification; T22's synthetic shape of one 36-byte key and 100-byte value per account gives
  104.8 MB, r16b) plus 107.6 B × H.
- **The bucket keeps every snapshot.** The uploader copies every snapshot to every store (M5:
  `StateHistoryUploader.java:29-31`, `:268-272`), and a store has no delete (`StatePublicationStore.java:14`). So r15h's
  snapshot bytes in a store grow with the square of chain age. At 1 M accounts and one block a second (31.5 M heights a
  year), each store gains:

  | `snapshot-every-heights` | Year 1 | Year 3 | Year 10 | Total after 10 years |
  |---|---:|---:|---:|---:|
  | 100,000 (default) | ~0.58 TB | ~2.7 TB | ~10 TB | ~53 TB |
  | 5,000 | ~11.6 TB | ~54 TB | ~200 TB | ~1,070 TB |

  The table uses r16's figures (174 MB, 106 B); M8's measured 107.6 B per entry moves each cell by about 1.5 %.
  §7 did not count this. r15h's D5 already noted that "a later optimisation can keep them in their own append-only
  parts"; r16 makes it a decision (D5, M8).
- **Old proofs are slow (qualification T4/Q6, 96/s, 1 M accounts, run under contention; report
  `bench250-work/adr076-qual/REPORT.md`).** Materializing a base took 251–474 s. A proof above a base took 0.6 s at
  +1 height, 5.8 s at +50, 26 s at +200, 63 s at +500 and 186 s at +999; in the heavy fund phase (about 900 transfers
  per height), 54 s at +100, 224 s at +300, 437 s at +600 and 706 s at +999. Materialization also grows with the
  per-block entries, so at year 5 (about 158 M entries) a cold old-balance proof takes more than an hour whatever
  the snapshot interval: about 1.3 hours at M0's on-heap rate (about 20 minutes per 40 M entries), and about 11–21
  hours at the disk path's rate measured above (251–474 s for about 1 M entries, under contention). `verify` checks a
  snapshot by the same materialization, and so does import's check of a base, so both grow with chain age too
  (r16a).
- **M8 measured materialization (r16b, T4).** Materializing the snapshot at 10 M heights (11,000,100 entries at 1 M
  accounts) took 4,100 s (68 minutes), 372.7 µs an entry; at 3,000,100 entries it was 154.9 µs (contended with other
  benchmark runs). The cost per entry rises with the entry count. `verify` is estimated from it, not measured: a
  year-5 snapshot (157.7 M heights, about 158.7 M entries) takes about 16.4 hours at that rate (more if the cost per
  entry keeps rising; conditions in T4), above D5's trigger of about 14 hours, so **D5's trigger is taken as fired**
  (Q10).

## 2. Goals and non-goals

**Goals.**

1. State history on an `archive` node costs about 197 B per payment (measured in r14's format on M0's data; 225 B
   in Parquet) instead of 8.4 KB.
2. Nothing lost: the state at every height from the archive's start is reconstructible from the archive, and every
   proof a trie-version archive could serve can still be produced, byte for byte (H4, H7). With D11, old message
   bodies move to the archive, never lost (H11).
3. The archive never affects consensus; its only commit-path cost is one read-free append to the block's batch, and
   it does not measurably reduce throughput (H1, T10).
4. Local files by default; optional, asynchronous upload to S3-compatible object storage (D7).
5. Archive files need no trust: a wrong or tampered file can make history unavailable, never make a wrong answer
   verify (H3).
6. **Disk budget** (maintainer goal): total local disk of an `archive` node at 250 M payments a month of **at most
   1.5 TB a year**, stretch 1 TB, without weakening any guarantee. §7 says what is counted, gives the honest estimate,
   and lists the levers; M4 gates on a measured figure. r11: with levers 3 and 4 declined, the expected figure is about
   1.6 TB a year with write records in object storage and about 2.2 TB with everything local (§7, r14); the goal is not
   met by D1–D10 alone. r13: with the optional body archive (D11, lever 5) and write records and bodies in object
   storage, the estimate is about 1.0–1.3 TB a year (§7; T19 measures it).

**Non-goals.**

- Changing blocks, the per-block entry, proofs, anchors or on-chain verifiers.
- Moving outcome records or indexes out of RocksDB. Moving old message bodies out is the optional D11 (r13, off by
  default); without it every `archive` and `prune-proofs` node keeps all block data and serves catch-up from genesis.
- Fast sync from a state snapshot (§11).
- The ADR-059 data-availability publication, which is unchanged.

## 3. Threat model and trust assumptions

- **Verifiers trust only anchored or certified roots**, as in ADR-071 §3. A historical proof is checked against such
  a root and the per-block entry chain (ADR-071 Q-A); the archive is never a trust root.
- **Archive files are untrusted**, local or remote. Anyone with write access can delete or alter them. A rebuild
  serves an answer only after the rebuilt root equals a trusted root, and `verify` checks every height against the
  trusted header root of that height (H3), and writes a verified marker only when every listed file also has its
  manifest's compressed size and SHA-256. Tampering causes refusal, not a wrong answer.
- **Archived message bodies** (D11) are archive files like any other: untrusted, and checked on read against the
  trusted node's stubs of their height, then by id and signature. A bad body part refuses that height. Before it
  strips, the node checks a body part against its own blocks (D11).
- **Trusted roots for the history tool** come from a node of the operator's own organisation (its committed
  block headers, which the tool does not re-verify; `archive` and `prune-proofs` keep every header) or from an L1
  anchor plus the per-block entry chain (M4). The tool takes the anchor from the trusted node's own L1-confirmed
  anchor records (an anchor whose L1 inclusion was rolled back is not offered) and does not read L1 itself; the
  package carries the Cardano transaction reference so a verifier can check it on L1. The tool refuses without one (D8); a trusted root the source cannot
  supply is an error that stops the command, never evidence against the archive. Roots stored in the archive's own files are hints, never trusted.
- **Confidentiality.** The archive holds full state values, the same data a node serves to anyone who may query it.
  On a chain whose state is not public, the bucket must be private and encrypted at rest (Q7). Store credentials are
  node-local secrets and are never logged. With D11 the message bodies and signatures also leave the node into the
  bucket: D11 is a storage lever, not ADR 006 E4.4's data minimisation, and the same Q7 rule applies to messages.
- **Availability.** A validator must keep finalizing when the archive's disk is full, the bucket is down, or the
  archiver fails (H1, D6).

## 4. Decisions

### D1. The `archive` tier keeps a state history archive instead of every trie version

ADR-071 D9's tier table changes in place:

| Tier | Trie versions | Block bodies, ids, outcomes, indexes | State history archive |
|---|---|---|---|
| `archive` (default, Q1) | window plus every anchored version from the latest L1-stable anchor (I14) | all (old message bodies optionally in the archive, D11) | **on** (D2–D8) |
| `prune-proofs` | window plus anchored versions (I14) | all | off |
| `prune-history` | window plus anchored versions (I14) | window | off |

- The mode that keeps every trie version is removed (preview rule). Trie versions on `archive` are pruned like on
  `prune-proofs`; the window default for `archive` is Q3.
- `archive` and `prune-proofs` keep every block, so both serve catch-up from genesis and both can reconstruct any state
  by replay (ADR-071 I10). The archive makes that reconstruction fast and portable to object storage. An `archive`
  node with D11 keeps every block but serves catch-up only above its body cursor (D11).
- **Deployment (r16).** Run at least two nodes per chain that keep every block, for example one `archive` and one
  `prune-proofs`; other members may run `prune-history`. An `archive` node that strips bodies (D11) does not count
  toward the two.
- **Startup rule (replaces ADR-071's).** `archive` refuses a store whose body or history cursor is above 0 (it was a
  `prune-history` store); D11 allows a body cursor with `archive-bodies`. A trie watermark is allowed. Manual and
  scheduled trie pruning run on `archive` as on `prune-proofs`.
- **Archive start.** The archive covers heights from its **start**: genesis for a new chain (base: the empty trie at
  height 0, no export needed); otherwise the first height committed after the tier was switched to `archive` or after
  a state-snapshot install. Heights below the start are a gap until imported (D9).
- **`classic-jmt` chains** keep every trie version in `archive`, as today, and have no history archive (the exporter
  and the proof encoding are MPF-specific). Status says so.
- **Entry gate (C3).** The tier change ships only after the pending anchor-pin follow-up PR has merged, because the
  default tier starts pruning trie versions with this ADR.

Rejected: keeping the trie-version archive as an extra mode (a second history format, and the cost this ADR
removes); a history flag on every tier (`prune-history` plus a history archive is Q5).

### D2. The history record: per-block write records, block rows, snapshots

- **Write record H**: every application state write of block H, as the winning candidate holds it at `prepare()`: for
  each key, its final value or a delete. It includes the kernel's per-block entry write. It may include no-ops (a put
  of an unchanged value, a delete of an absent key); the loader tolerates them (D8).
- **Entries** in the archive: one record per height, its entries `(key, value)` with `value` null for a delete (D4's
  codec, r14; r1–r13 stored them as rows `(height, ordinal, key, value)`). Keys of any length the MPF backend accepts
  are stored as is. The trie path is `blake2b-256(key)` and is **derived, not stored** (r3: a stored path would add
  about 129 B per payment of incompressible bytes). Entries of one height are ordered by key (bytewise). Trie loading
  does not depend on their order.
- **Block row H**: height, block hash, timestamp, `stateRoot(H)` and `stateRoot(H−1)` as hints, the row count, and a
  **digest**: blake2b-256 over the canonical CBOR array of `[key, value / null]` in key order. The digest is a
  comparison aid between archives, not a trust root and not consensus (H9).
- **Snapshot S**: every live entry at height S as `(key, value)` ordered by key, in parts (D5): state parts of its own
  and the per-block entry parts it shares with earlier snapshots (r16).
- Nothing else: messages are in `app_blocks`, outcomes in `app_outcomes`, both kept by `archive`. The one exception is
  D11's optional body part.

The state at height H is `snapshot(S) + write records S+1..H` for the newest snapshot `S ≤ H`.

Rejected: storing trie nodes (the cost this ADR removes); reverse diffs from the tip (a copy in object storage has no
tip); re-execution only (the benchmark's serial apply ceiling of about 385–560 payments/s would replay one day at
960/s, about 83 M payments, in 1.7–2.4 days); `ChangeSets` `Full` entries (a 1,024 B key limit and a disclosure rule
set that cannot express "all keys").

### D3. Write records are captured at commit, into a durable queue

- **Capture without copying.** When capture is on, `prepare()` takes ownership of the candidate's `flushed` map after
  the root is computed (`:977`) and before `releaseReads()` (`:980`), giving the candidate a fresh empty map: no copy,
  no clone, no sort. Discarded proposals and shadow or serial rechecks drop it with their prepared commit.
- **Staging.** Only `MpfPreparedCommit.stage(batch)`, i.e. only the winning commit, serializes the map into the column
  family `app_state_changes`, keys `u64be(H) ‖ u32be(part)` with parts of at most 4 MiB, in the **same synced batch**
  as the block. The record is durable exactly when the block is. The record's exact encoded size, framing included, is
  computed before encoding; a record above `storage.history.max-record-mb` (default 64, at most 1,024) is not captured. Otherwise the
  record is encoded part by part with one 4 MiB buffer, after a `WriteBatch` save point; if encoding fails, the batch is
  rolled back to the save point, so no partial record remains. In both cases H is simply not captured, which the
  coverage rule (below) reports as a gap, and the commit proceeds.
- **Where capture is on.** Only the runtime's own ledger on an `archive` MPF node, in the engine's commit paths
  (`AppChainEngine.java:1173` certified catch-up, `:4380` finalization). Offline tools that commit into their own
  destination stores (`FxBlockApplier`, `ObservationLedgerRebuilder`) do not capture; the state-machine conformance
  harness captures into its own test stores only to compare digests across execution modes (T13).
- **One commit point.** The root-only `commitBlock` overloads at `AppLedgerStore.java:1975` and `:1984` are deleted
  (or moved to test fixtures) in M1, so no future caller commits a block without passing the capture point.
- **The queue is the durable buffer**, not trie versions. Trie-version pruning is independent of the archive: no
  lease, no gate, no watermark in the pruner.
- **Bound: when the queue is full, new heights are not captured.** The node keeps an exact byte counter of queued
  record bytes: rebuilt from the column family at start, charged when a record is staged, uncharged if that commit's
  durable write fails, and lowered at seal and by a drop (below). It is an admission bound, not a correctness input. A record of size `r` is admitted only if
  `counter + r ≤ storage.history.queue-max-mb` (default 16,384) and the ledger volume's free space is at least
  `storage.history.min-free-mb` (default 4,096) plus `r`, from a sample no older than five seconds; a stale or
  unavailable sample counts as low space. Otherwise the commit batch writes no record; it opens or extends a
  **skip note** (`app_meta` `history/skipped/<from>` → `to`) for that height, which records why the height is missing. Capture resumes when the counter is below half the bound and free space is
  above the threshold plus 25 % (hysteresis, so a full queue does not flap into many small gaps). Nothing is ever
  trimmed, so the sealer never races a deletion, and the decision costs the commit thread one counter read and one
  free-space value refreshed once a second by a small timer of its own (not by the sealer, which may be busy or
  `FAILED`).
- **Coverage is computed, not stored.** A height from `history/start` to the tip is **covered** if it is in the queue
  or in a sealed segment that is present (D6); every other height is a **gap**. Skip notes only explain gaps, so a lost
  segment or a lost repair becomes a gap by itself, and an import closes one by being present: no record has to be
  written or edited for coverage to be right, and no writer can race another.
- **Dropping unreadable queued records (r16b, PR #249).** A queued record that cannot be read stops sealing at its
  height on every pass. An operator drops queued heights whose write record cannot be read with
  `POST …/admin/history/drop-unreadable {from,to}` (privileged; an admin route, because the node holds the RocksDB
  lock). A height is unreadable when its own parts, read one by one until a part is absent or its read reports
  corruption, are none or do not decode whole; a damaged neighbour never makes a height unreadable. A range with a
  readable or unqueued height is refused. Drops run one at a time. One synced batch deletes the range and writes the
  skip note `dropped-unreadable`. The byte counter drops by exactly the queue bytes deleted, measured under the
  same RocksDB snapshot as the checks; if they cannot be measured it drops by nothing, staying above the bytes held
  (never below) until a restart recounts them. The range is then a gap that status reports as `DEGRADED`
  (D6), also after a restart, until `appchain history import` fills it (D9). The drop repairs records only: corruption in RocksDB's own files means restoring the ledger.
- **Write stalls.** `app_state_changes` shares the ledger's WAL and write path. Its write volume is about 5 % of the
  bytes each block already writes. Its L0 and pending-compaction stall triggers (`level0_slowdown/stop_writes_trigger`,
  `soft/hard_pending_compaction_bytes_limit`) are disabled so that this column family alone can never stop the
  database's writes; its physical size is bounded instead by the queue bound plus the sealed ranges awaiting
  compaction, which the sealer reclaims after each seal with `DeleteFilesInRange` plus a non-exclusive `CompactRange` limited to
  the deleted range, on its own thread. The
  memtable-count stall cannot be disabled; it is shared by every column family and is not specific to the archive
  (accepted; T9 measures it). Options: ZSTD, no bloom
  filter. Sealed ranges are removed with `DeleteRange`. T9 measures commit latency while the queue fills, while it is full, and while seals
  delete large ranges.
- Commit-path cost: one serialization of the winning write set (about 425 B raw per payment, about 5 % of the bytes
  the MPF already writes per payment) and no reads. T1 measures it per committed and per attempted block.

Rejected (r1's D3): an exporter that diffs trie versions behind the tip. M0 measured it at 40–60 % of apply time when
hot and 2–6× when cold, so a lagging exporter cannot recover; it also needed a pruning gate whose durability and
release rules were the r1 reviews' main P1s. Rejected (r2): trimming the oldest queued heights when full (it raced the
sealer and needed its own accounting; skipping capture of new heights gives the same recoverability more simply).

### D4. Local format: sealed segments of CBOR records in ZSTD chunks, identified by height range (r14)

```
<ledger>-history/
  segments/<from>-<to>-<id>/changes-<n>.zst      # write records (D2), one ZSTD frame per chunk
  segments/<from>-<to>-<id>/blocks-<n>.zst       # block rows (D2)
  segments/<from>-<to>-<id>/bodies-<n>.zst       # D11 only: records (height, ordinal, message)
  segments/<from>-<to>-<id>/manifest.json        # chain identity, range, first/last state roots, gaps known at
                                                 #   seal time, codec version, per chunk: identity and object
  snapshots/<height>-<id>/part-<n>.zst           # state parts: every live entry except per-block entries (D5)
  snapshots/<height>-<id>/manifest.json          #   also references the entry parts below (r16)
  entries/<from>-<to>-<sha>.zst                  # per-block entry parts: written once, shared by snapshots, never
                                                 #   deleted locally (D5)
  markers/verified/<segments|snapshots>/<name>   # written by `appchain history verify` (D5)
  markers/bad/snapshots/<name>                   # a snapshot whose root did not match (D5)
  markers/uploaded/<store-alias>/<object>        # one per verified upload (D7)
```

`<id>` is the first 16 hex digits of the manifest's digest, so two archives (a node and a replay node, D9) never
produce the same name for different content. An entry part's `<sha>` is the first 16 hex digits of its compressed
SHA-256 and `<from>-<to>` its first and last height, so the same name always means the same bytes (r16). The manifest includes compressed checksums, so two compressor versions
give different names for the same heights; that is an overlap, which is allowed (below).

- **Codec `cbor-zstd-v1`.** Every record is canonical CBOR (RFC 8949 core deterministic encoding):
  - write record: `[height, entries]`, `entries` being `[[key, value / null], …]` in bytewise key order, which is
    exactly D2's digest preimage. The queue's own encoding keeps entries in map order (M2:
    `StateChangeRecordCodec.java:24-25`), so it is not canonical; the sealer already decodes and sorts each record
    (M2: `StateHistorySealer.java:736-738`) and re-encodes it;
  - block row: `[height, blockHash, timestampMs, stateRoot, prevStateRoot, rowCount, digest]`;
  - body record (D11): `[height, ordinal, message]`, `message` the envelope's CBOR array as the block carries it
    (`AppMsgSubmissionSerializers.serializeAppMessage`, used by `AppBlockCodec.serialize`,
    `framework/api/.../codec/AppBlockCodec.java:118`);
  - snapshot entry: `[key, value]`, in bytewise key order, in state parts and in entry parts alike (an entry part
    holds only per-block entries, whose keys order by height).

  Records of one kind are appended in order to chunks: a chunk closes before a record that would take it past
  16 MiB uncompressed, and a record larger than that is a chunk of its own (the part bound; a record is never
  split). Each chunk is one ZSTD frame in its own file. Archives are compared per height by D2's digest, and bodies
  per record (D11), never by chunk bytes.
- **Manifest, per chunk:** the file name, its first and last height and record count (snapshots: row count), the uncompressed size
  and SHA-256 (the decode check, and the content's identity across recompression) and the compressed size and SHA-256
  (the stored object, which may differ between compressor versions). A snapshot manifest also lists, in height order,
  every entry part the snapshot uses, by path (`entries/<name>`, relative to the archive root or the store prefix), first
  and last height, row count and the same sizes and checksums (r16). A snapshot manifest's `rows` counts its
  state-part rows only; each entry part carries its own row count (r16b). That list repeats in every later manifest,
  so a manifest grows with its snapshot's height, about 285 B per listed entry part (§7, r16a; measured in T23,
  r16b); the whole manifest must stay under the bucket reader's 64 MiB manifest read cap, which nothing enforces
  (D5). Uploads, D7 and D11 check stored objects by the
  compressed checksum. Coverage lists objects by size (D6), so a damaged object of the right size counts as present
  until `verify` or a read finds it; that read refuses and names it (H3).
- **Compressor.** aircompressor-v3 (§13), pure Java only (`ZstdJavaCompressor`, `ZstdJavaDecompressor`); the archive
  loads no native library. Its compressor has one level: it implements only zstd's `DFAST` strategy and always uses
  level 3 (`CompressionParameters.DEFAULT_COMPRESSION_LEVEL`). Level 9 needs native libzstd (zstd-jni, or
  aircompressor's `ZstdNativeCompressor`), whose Linux builds are glibc-only. Measured cost of staying pure Java
  (§1.3a): 197.4 against 194.6 B per payment at 1 M accounts (+1.4 %); only the 10k-account run, whose whole working set
  fits level 9's 4 MiB window, showed more (196.5 against 101.9 B). The frames are standard ZSTD (libzstd reads them,
  and aircompressor reads libzstd's), and the identity is the uncompressed hash, so a node-local level 9 can be added
  later without a format change.
- **Archive start** is recorded durably in `app_meta` (`history/start`), once, in the batch of the first block
  committed in tier `archive`, whether or not that block's record is captured; it never moves. Coverage from the start
  is computed (D3, H2).
- **Sealing** (r13's rule, restored in r15). The archiver seals the oldest queued range when it reaches
  `storage.history.segment-heights` (default 10,000), `segment-max-mb` (default 512 of queued record bytes, the unit of
  the queue's counter, as in M1) or `segment-max-seconds` (default 900). It reads the range under one RocksDB snapshot
  and checks that every height of the range has a record; a segment never spans a gap. It writes each stream chunk by
  chunk, so its memory is one chunk per stream at any segment size, and before the rename it decodes each chunk it wrote
  and checks it against the manifest's uncompressed SHA-256. Then, in order: write everything into `segments/.tmp-<…>/`,
  fsync each file, fsync that directory, rename it to its final name, fsync `segments/`, and only then `DeleteRange` the
  queue range and lower the byte counter.
- **Recovery at start.** Temporary directories are deleted. For a complete segment whose heights are still queued (a
  crash after the rename, before the `DeleteRange`), the sealer checks its files against its manifest **and**
  recomputes each height's digest from the segment's records, one height at a time, and compares it with the
  digest of the queued record for that height; only if all match does it fsync the segment's files, its directory and
  `segments/` and then remove exactly that range from the queue. A segment that does not match is deleted (an error is
  logged and reported) and the range sealed anew, but only after a full pass has shown that the queue holds a complete,
  decodable record for every height of it; an error reading the queue keeps the segment and fails the seal for a
  retry, and a range no longer queued keeps the segment.
- **Continuity is by height range and roots.** The reader assembles history from manifests by height: a manifest
  covers `[from, to]` with `stateRoot(from−1)` and `stateRoot(to)`; overlapping segments are allowed (a replay
  node's, D9) and the reader takes each height from one verified segment. There is no predecessor digest, so a
  repair joins without rewriting anything (H5).
- **Unsealed heights** are in the queue. A height that is unsealed **and** already below the trie window is not
  provable until its seal; the tool reports it as `PENDING`. While the archiver is healthy that is at most
  `segment-max-seconds`; Q3's window default is chosen to exceed it. The bound holds at the normal block rate; during
  catch-up or sealer lag a height can be `PENDING`, and status shows `LAGGING`.

Rejected: an active DuckDB database file or a catalog database (r1; a second durable store to keep in step with the
queue); a manifest chain by predecessor digest (r2; a repair could not join without rewriting an immutable manifest);
sealed `.duckdb` files (a mutable format tied to the library's storage version); DuckLake (needs a downloaded extension,
bloxbean/yano#137). **Parquet through DuckDB** (r1–r13, rejected in r14): a native library on the node (DuckDB has no
musl build and crashed the JVM on Alpine arm64, T3), a memory limit to tune, and about 14 % larger write records at the
reference loads (224–225 against 196–197 B, §1.3a). Parquet won only on the 10k-account run (161 against 196.5 B).
**Aligned windows without early seals** (r14, withdrawn in r15): a full queue could then skip the same heights on every
node, an idle chain's last window could not seal (so a repair could not be exported), and `PENDING` was not bounded
during catch-up; comparing per height (D2's digest) makes equal chunk bytes unnecessary. **Level 9 through native
libzstd** (r14): 1.4 % smaller at the reference loads, at the cost of a glibc-only native library; possible later as a
node-local option.

### D5. Snapshots: folded from write records, in parts, with their own retention

- **Base.** The empty trie at height 0 for a chain archived from genesis; otherwise an imported snapshot or segments
  from a replay archive node (D9). The node never walks its trie for the archive.
- **Folding.** Every `storage.history.snapshot-every-heights` (default 100,000, Q6), a second archiver thread builds
  `snapshot(S₂)` from `snapshot(S₁)` plus the sealed write records `S₁+1..S₂`: the entries are applied in height order
  into a temporary RocksDB (the last write per key wins, deletes kept) and merged in key order with `snapshot(S₁)`'s
  state parts as they stream, then written as snapshot entries in D4's chunks with a manifest, by the same
  temporary-directory, fsync and rename steps as a segment; per-block entries go to entry parts instead (below). The
  fold reads and writes one chunk per stream at a time; its only scratch store is the temporary RocksDB (r10 had
  rejected sorting in DuckDB; r14 removes DuckDB). Folds never delay seals (their own thread).
  A fold checks the archive volume's free space against `storage.history.min-free-mb` before it starts and while it
  writes (by bytes written, not only entries), and is abandoned below it, so a fold never takes the ledger volume's
  reserve. A `bad` snapshot is not folded from; retention deletes a folded `bad` snapshot, and if it was the newest the
  folder folds that height again from an older good base, which repairs a snapshot damaged after it was written.
- **Verification has one owner: `appchain history verify`** (D8), run by the operator or a scheduler next to the node,
  with the node as its trust source. It loads a snapshot, checks its root against the trusted `stateRoot(S)`, and
  writes `markers/verified/…`. A fold from an unverified predecessor is allowed and is itself unverified until
  checked. A snapshot whose root does not match gets a `bad` marker and is not used (a later match clears it); a root
  the trust source cannot supply stops `verify` without marking anything.
- **Per-block entry parts (r16).** A snapshot is its own state parts, which each fold rewrites, plus per-block entry
  parts, which are written once and referenced by every later snapshot's manifest (D4). Below, `blockKey(H)` is
  `entryKey(H)`: `FinalizedBlockMessageRootIndex.KEY_PREFIX` followed by `u64be(H)` (ADR-071 D1, §1.5).
  - **Fold.** Before reusing `snapshot(S₁)`'s entry-part list, the fold checks that each listed part exists at its
    manifest size (r16a); a missing or wrong-size part is rewritten from the local segments when they hold its
    heights (below), otherwise the fold waits, as for a gap, and reports the part (r16b). Each height's write record is
    checked as it is read (r16a): it holds exactly one write to a key with the entry prefix
    (`FinalizedBlockMessageRootIndex.KEY_PREFIX`; not all of `~yano/`, which also holds mutable framework keys such as
    `~yano/obs/…`), and that write is a put of `blockKey(H)` for its own height H; anything else fails the fold (an
    error, nothing published), as ADR-071 D1 never changes or deletes an entry. The single-put check is applied
    wherever a height's write record is read (fold, `verify`, import's check), so a record the fold would reject is
    never verified or installed. These puts are not merged into the state parts: they are written, in
    height order, as new entry parts for `S₁+1..S₂` only, and the new manifest lists `snapshot(S₁)`'s entry parts,
    not read, then the new ones. New parts go through `entries/.tmp-…`, are decoded and checked, fsynced and renamed;
    then `entries/` itself is fsynced, before the snapshot directory is renamed (r16a; import does the same, D9). A
    name already present with the same compressed SHA-256 is reused, so a fold redone after an abandoned one reuses
    its parts; a name present with other bytes is a damaged file and is replaced, as a damaged snapshot directory is
    (M5: `StateHistoryFolder.java:327-336`).
  - **Reading** (materialize, `verify`, import's check, `serve`). Each stream is checked before the merge (r16a): the
    state parts hold no key with the entry prefix (`FinalizedBlockMessageRootIndex.KEY_PREFIX`); each entry part
    decodes to exactly `blockKey(H)` for every H of its `from..to`, consecutively, with its manifest row count; and the listed entry parts cover `1..S` with no gap
    or overlap. The reader then merges both streams in key order and checks that keys are strictly ascending, as it
    does across parts today (M5: `StateHistoryArchiveView.java:518-521`). The trie, the root and the proofs are those
    of the whole snapshot, which still verifies as a whole against `stateRoot(S)`; `verify` checks every file the
    manifest lists, referenced entry parts included, by compressed size and SHA-256 before it writes a verified marker.
  - **Local entry parts are never deleted (r16a).** They take about 3.39 GB a year of chain age in all (T23, r16b),
    so retention leaves them: no reference counting, no collection. Stores never delete either (D7).
  - **A damaged entry part is a damaged file, not a `bad` snapshot (r16a).** A referenced part that is missing, has
    the wrong size or fails its checksum makes `verify` refuse each snapshot that references it and name the part.
    `verify` lists every readable manifest for this, also one whose parts are missing (M5's scan leaves such a
    snapshot out of its list, `StateHistoryArchiveView.java:182-190`). The part is restored in place, by name and
    SHA-256. The folder rewrites only a missing or wrong-size part (r16b), from the local segments `from..to` when
    they are present and the result matches the manifest's compressed SHA-256. Damage that keeps the size is caught
    by `verify` (or a read) and restored by import. If the segments are absent, or the rewrite does not match (another
    compressor version), status names the part and the operator runs `appchain history import --from <store | dir>`,
    which restores it (D9; M8, PR #255). A part lost after its local segments were deleted (D7), before any snapshot that
    references it reached a store, holds the fold until the segments are copied back (r16b). Every snapshot that
    references it is then whole again. When `verify` refuses a snapshot
    for a damaged part it removes that snapshot's `verified` marker; pins are unaffected (they depend on `bad` only);
    the next successful `verify` writes it again. `bad` stays for root mismatches only. A pinned base with a damaged
    part stays pinned, and its healthy parts are kept.
  - **Refusal scope (r16b).** A rebuild (D8) skips a snapshot refused for an entry part for that query only, so a
    long-running `serve` uses it again once the part is restored; a snapshot whose root does not match is excluded
    for the rest of that `serve` instance's life (H3).
  - **Cost.** A fold writes the entries of its own interval instead of all of them: 10.76 MB at 100,000 heights
    (107.6 B a height, T22, r16b). At the default interval that is **two** entry parts a fold (99,864 rows and 136
    rows): 100,000 entries of about 168 B raw exceed D4's 16 MiB chunk bound. At 5,000 a fold writes one. Snapshot
    payload bytes in a store become about (snapshots × account part) + 3.39 GB of entries a year (T23); the manifests,
    which repeat the part list, add a term that grows with chain age (§7).
  - **Manifest bound (r16b).** A manifest lists every entry part since genesis, about 285 B each. T23 fitted the
    manifest of snapshot *i* as 2,414 + 570 · *i* bytes at the default interval (two parts a fold) and 600 + 282 · *i*
    at 5,000 (one part). The whole manifest, base included, must stay under the bucket reader's 64 MiB manifest read
    cap (M5: `StoreStateHistorySource.java:36`): base + bytes per snapshot × snapshots since genesis ≤ 64 MiB (the reader rejects only a manifest above the cap). At
    year 10 the largest manifest is 1.8 MB at the default and 17.8 MB at 5,000. Nothing enforces the bound: the
    folder writes a manifest of any size, and `snapshot-every-heights` has no floor. At one block a second the cap is
    reached after about 373 years at the default, 37.7 years at 5,000, about 7.5 years at 1,000 and about 9 months at
    100 (one entry part a fold at 5,000 and below). Past it, the bucket reader cannot read that manifest, so later
    snapshots cannot be read from a store (Q11).
- The account part is about 195 B per live account (r14 format on M0's payment state, 1 M accounts; Parquet was
  237 B): about 2 GB at 10 M accounts. T22's synthetic shape (one 36-byte key and 100-byte value per account) gives
  104.8 MB at 1 M accounts; payment state measured 174 MB (M4 qualification). The payload figures below give both
  (r16b).
- **Interval (r16, maintainer): `snapshot-every-heights` stays 100,000.** An old-balance proof is an offline, rare
  auditor operation. It takes minutes to hours, depending on chain age (materialization grows with the per-block
  entries) and on the distance from the nearest snapshot (§1.5, T4). Payment and message inclusion proofs are
  unaffected: they come from block data in milliseconds. Operators who want faster old proofs lower the interval;
  each extra snapshot costs one account part in every store (at 1 M accounts about 0.55 TB a year at 10,000
  and 1.1 TB at 5,000 with the 174 MB payment-state part; 0.33 TB and 0.66 TB with T22's 104.8 MB part; r16b), a fold (13–34 s in the qualification; 3.7 s each in T23's
  run A) and one `verify` of it, and at 5,000 the manifests grow fastest (§7, Q11). `verify` and import's check
  materialize the snapshot, so their time grows with chain age like a cold proof's (§1.5): M8 measured 68 minutes
  of materialization for the snapshot at 10 M heights at 1 M accounts (T4, r16b; `verify` is estimated from it), and
  the cost per entry rises with the entry count.
  **Trigger (r16a):** if M8's projected per-snapshot `verify` at year 5 exceeds half the snapshot interval (about
  14 hours at the default and one block a second), a revision follows. It is judged on M8's uncontended figure, not
  the contended 11–21 hours of §1.5, and firing it does not block M8's merge. The candidate is an incremental verify
  (advance the verified `S₁` trie by the write records `S₁+1..S₂` and compare with `stateRoot(S₂)`), with two open
  points: it does not read `S₂`'s own files, and it needs a persistent base that advances. **The trigger is taken
  as fired (r16b, M8's T4):** materialization at 372.7 µs an entry at 11,000,100 entries (conditions in T4 and Q10)
  puts a year-5 `verify` (about 158.7 M entries) at about 16.4 hours at that rate, more if the cost per entry keeps
  rising, above about 14 hours: the cost per entry rose 2.4 times from 3 M to 11 M entries, and year 5 holds 14 times
  more entries. Scheduling that revision is a maintainer decision (Q10); this revision does not design it.
- **Retention** (`storage.history.snapshot-keep`, default 2): see D7's deletion rule. Write records preserve "nothing
  lost"; snapshots only shorten rebuilds, except the **base** of a covered interval that does not start at genesis,
  which is pinned. The pin is computed from coverage (every usable snapshot that present segments do not reach from
  the previous usable snapshot, or from the empty trie for the first), not read from a manifest, because an imported snapshot has a fold base
  of its own. Besides the newest `snapshot-keep`, the newest verified snapshot and the one it was folded from are
  kept; `bad` snapshots do not count toward `snapshot-keep` and folded ones are deleted. Local entry parts are never
  deleted (above).

### D6. Asynchronous, bounded, isolated

- **Threads.** Per chain: a sealer thread, a folder thread and an uploader thread (D7), daemon, below normal priority.
  None runs on, waits for, or holds a lock taken by the consensus, execution, commit, gossip or API threads. They read
  the queue under RocksDB snapshots.
- **Failures.** A codec or I/O error or a full archive volume
  sets the archive to `FAILED` or `DEGRADED`, logs the error first (a process-fatal error is still rethrown, as
  elsewhere), and retries with backoff. The node keeps running: the queue bound (D3) protects its disk and its
  commits.
- **Lifecycle.** On runtime stop or restart, archive threads are stopped and joined **before** the ledger closes; a
  seal or fold in progress is abandoned and redone.
- **Start checks and coverage**, in two parts so that nothing on the archive volume sits in front of a commit:
  1. **Before the first capture** of a runtime generation: nothing. Capture needs no check, because coverage is
     computed (D3); heights committed while the tier was not `archive` are simply absent and so are gaps.
  2. **On the sealer thread**, without blocking capture: every manifest's chain identity is this chain's and the newest
     manifest's last root equals the ledger's header root at its height, which is at most the tip (otherwise `FAILED`;
     capture continues into the bounded queue, nothing is sealed, H10). Then the coverage of `[history/start, tip]` is
     computed from the queued height ranges and the present segments. The queued ranges are kept in memory, updated at
     commit and at seal, and rebuilt once at start with one seek per height; the queue's values are never scanned for
     coverage. Coverage means presence, not validity: a file of the right size with wrong content counts as covered
     until `verify` rejects it. a segment is present if its files are local with their manifest sizes, or if every part
     is listed at its manifest size in a configured store (an upload marker alone is not presence; sizes only, so damage
     is found by `verify` or on read, D4). Each store is listed in full at start and then at a fixed interval (M3: every
     10 minutes), so a lost or restored object is noticed without a restart. Any gap sets status `DEGRADED` and is reported with its skip note, if any (for example D3's `dropped-unreadable`, r16b). The computation repeats
     periodically; an import (D9) closes a gap by being present.
  Heights below `history/start` are outside the archive until imported.
- **Status.** `/status` gains `storage.history`: state (`OK`, `LAGGING`, `DEGRADED`, `FAILED`, `OFF`), start, newest
  sealed height, queue bytes and heights, capture suspended or not, gaps (details for the first 100, with
  `gapsTruncated` set when there are more; `DEGRADED` counts every gap, r16b), newest snapshot and whether it is verified,
  upload backlog, last error; metrics for the same.

### D7. Optional upload to S3-compatible object storage

- `storage.history.stores` names targets created through the `state-publication-store` contribution kind. Default:
  none.
- **SPI.** Two optional store methods are added: `list(prefix)` and an authenticated `get`. The history archive
  accepts only stores that implement both (`s3` with SigV4 GET and ListObjectsV2, `file`) and refuses others (`ipfs`)
  at start with the setting to change.
- **Keys** follow the store contract and the publisher's namespace: `v1/<namespace>/history/segments/<from>-<to>-<id>/…`
  and `…/snapshots/<height>-<id>/…`, with `<namespace>` from `PublicationIdentity.namespace()`, and `…/entries/<name>`
  for entry parts (r16). The `<id>` suffix lets a node and a replay node share a bucket without a create-only conflict;
  an entry part's name is content-derived (D4), so two archives that write the same part share one object.
- **Uploader.** Files first, manifest last. Each object is verified (size and SHA-256; a read-back through the
  authenticated `get` when the store returns no checksum) before its marker is written. An existing object with the
  same checksum counts as uploaded. One upload at a time, backoff, an optional rate limit in the uploader
  (`storage.history.upload-max-mbps`). Objects stay below a single PutObject's limit because parts are capped (D4, D5).
  **Entry parts (r16)** are uploaded once per store, each verified and marked on its own
  (`markers/uploaded/<alias>/entries/<name>`), before any manifest that references them. A snapshot's upload skips
  an entry part only when its marker exists **and** the store's listing has it at its manifest size, as for segments
  and snapshots today (M5: `StateHistoryUploader.java:314-318`); it sends any other referenced part, then its state
  parts, then its manifest (r16a). A store holds a snapshot when its
  listing has the manifest, the state parts and every referenced entry part at their manifest sizes (D6's presence
  rule).
- **Local deletion** (`storage.history.local-retention`: `all` by default, or a height or duration). A local file is
  deleted only if **all** hold:
  1. for a segment or a pinned base snapshot (sole copies): at least one store is configured and **every** configured
     store holds it, verified, so each store alone can serve a bucket-only rebuild (with no store, these are never
     deleted). Immediately before deleting a sole copy locally, retention re-checks its manifest and every object in
     every configured store by checksum (the store's checksum, or a read-back as the uploader does); a failure keeps
     the local copy and is reported (r15b). A folded snapshot is derived data (rebuildable from its base and the write
     records): beyond `snapshot-keep` it is deleted locally with or without a store;
  2. it is not a segment newer than the newest verified snapshot, nor that snapshot or its predecessor;
  3. it is not the base snapshot of a covered interval that does not start at genesis;
  4. with D11 on, it is not a segment with heights above the body cursor. (D11's horizon-entry store check gates the
     strip only; the local delete uses condition 1's check, made at delete time.)
  The newest manifest, the queue and local entry parts (D5, r16a) are never deleted by retention (H5). Condition 1's
  checks of a snapshot cover every file its manifest lists, referenced entry parts included, so each store alone can
  serve it. A local entry part is rebuilt from local segments only (D5): a part lost after its segments were deleted
  locally, before any snapshot that references it reached a store, holds the fold until the segments are copied back
  (r16b).
- **Bucket-only reading.** The history tool lists manifests under the chain's prefix and assembles history by height
  (D4), so an archive can be read and rebuilt from the bucket alone (T12).

### D8. Historical proofs are rebuilt by `appchain history`, not by the validator

- Commands (a separate process, never inside the validator):
  - `appchain history prove --height H --key K --trust <node-url> [--anchor <A|latest>]`: the ADR-071 Q-A proof
    package (M2 returns the key, height, trusted root and proof bytes; M4 adds the trusted root, the certified tip
    header by default or with `--anchor` an L1 anchor the trusted node confirmed, and the proof of `entry(H+1)` under
    that root);
  - `appchain history state --height H --key K --trust …`;
  - `appchain history verify [--from --to] --trust …`: every height's root checked against the trusted header root of
    that height, every snapshot (writes the verified markers, D5);
  - `appchain history block --height H --trust …`: block H with its archived messages (D11);
  - `appchain history serve --trust …`: the same queries over read-only HTTP; a proof answer is `prove`'s Q-A
    package, and `&anchor=<height>|latest` selects an L1 anchor as `--anchor` does (400 for a bad value, 404 for no
    anchor, 409 for a refusal) (r16b, PR #249);
  - `appchain history import` (D9).
  The source is a local directory or a store (plus a local cache).
- **Rebuild.** A disk-backed MPF (CCL `MpfTrie` over a temporary RocksDB node store), not `PrehashedTrie`. For height
  H the tool picks the newest snapshot `S ≤ H` (the empty trie at genesis if none), materializes it into a disk trie
  (kept in an LRU cache of materialized bases, rebuilt from the snapshot rather than advanced, so replaced nodes never
  accumulate), takes a hard-link checkpoint, folds the net delta `S+1..H` (the last write per key, in a temporary
  RocksDB fed from the segments' chunks), applies it once, checks the root against the trusted `stateRoot(H)`, answers,
  and discards the checkpoint. Materialization grows with the snapshot's entries, per-block entries included (§1.5),
  and is paid once per base while the LRU keeps it; folding the delta grows with the write records `S+1..H`; applying
  it grows with the keys the delta changes: the live keys touched since S, one per-block entry put per height, and
  the net deletes (r16a).
- **Deletes of keys absent from the base are skipped (r16) (withdrawn in r16b).** M8's T4 re-run showed no
  demonstrated gain: the skip was slower at +1, +1,000 and +10,000 heights above the base and 1.5 % faster at
  +99,999, in runs whose two materializations of the same base differed by 48 % (109.5 s and 73.8 s), so the numbers
  show no gain and no loss. As this bullet required, the skip is dropped: `TrieWriter` is unchanged and the rebuilder
  applies the net delta as before (PR #255). The r16 text follows for the record. In `TrieWriter.add` only (M5:
  `StateHistoryRebuilder.java:1052-1056`, which applies the net delta above a base for a query and for the check
  before an import, `:412-416` and `:890-892`), a delete is first looked up in the checkpoint and dropped if the key
  is absent. **Correctness:** the
  net delta holds one entry per key, its final value or a delete, so when a key is looked up the checkpoint still holds
  the base's value for it; if the base lacks the key, the state at H lacks it with or without the delete, and the MPF
  root depends only on the final key/value set, so the root and every proof would be unchanged. **Saving:** in the
  payments workload every payment's replay-window marker is created and deleted five minutes later (§1.3), so in a
  delta longer than that almost every marker is a net delete of a key the base lacks. Each net delete still costs a
  lookup; the saving is the trie writes avoided for absent keys: in the pinned CCL (0.8.0-pre9) a delete of an absent
  key re-persists every node on its path (`DeleteOperationVisitor.visitLeaf`, `visitBranch`), while the lookup only
  reads (r16a). The per-height replay of `verify` and of import's check (`replayChecked`,
  `:752-784`) applies each record as it is, and a fold already writes nothing for a delete (M5:
  `StateHistoryFolder.java:425-433`). M8's T4 re-run measures the gain, separating these writes from the lookups and
  the per-height entry puts; if it shows none, the skip is dropped.
- **Trusted roots** (§3): from the operator's node (`--trust <url>`: its committed headers; M2) or from an anchor
  (M4). For
  `prove --anchor A` with `A > H`, the proof of `entry(H+1)` under `stateRoot(A)` comes from the node (version A is
  pinned by I14 when A is at or after the latest L1-stable anchor) or from a second rebuild at A.
- **Concurrency.** `serve` answers one rebuild at a time, each from its own checkpoint fixed at one height, so its
  memory is one rebuild's; while busy it answers 503 with `Retry-After`. A public `serve` belongs behind a proxy or
  rate limit.
- **Packaging.** The tool runs with the Yano host's jar on its classpath (RocksDB, the MPF RocksDB store), so the
  distribution carries one copy of each; the archive format adds no native library. The host does not carry
  `aircompressor-v3` (none in the `yano.jar` of Yano 0.1.0-pre23-a865ade, the M2 pin), so M6 ships it with Yano X,
  once: it is a dependency of `:framework:core`, so it is inside the integrated `yano.jar`, which the node loads and
  which `appchain history` always has on its classpath; `tools/lib` carries no second copy. Size budget: the jar is
  about 2.5 MB (it also bundles native libraries the archive never loads), so the JVM ZIP grows by about 2.5 MB; M6
  records the sizes and extends `verifyYanoXJvmDistribution` to check that `yano.jar` carries it. `aircompressor-v3` is an ordinary dependency of
  `:framework:core`, never shaded into the thin jar, so the Maven Central deployment gains a POM dependency and no
  bytes (only thin jars reach Central, `gradle/publishing.gradle:217-227`); M6 compares the Central bundle size with
  the previous release.
- Proofs are byte-identical to a trie-version archive's (H4); T5 pins it on the disk path.
- The node's history routes keep answering `STATE_PRUNED` below the window and add `storage.history.public-url`, if
  configured, so a client knows where to ask (Q8).

### D9. Gaps and backfill: a replay archive node

- A gap (capture suspended, heights below the archive start, a lost local range) is filled by a **replay archive
  node**: a node started from genesis or from a full ledger snapshot (`AppLedgerStore.createSnapshot`) at or before the
  gap's start − 1, in tier `archive`, catching up by normal certified catch-up through the engine's commit path. Its
  commits capture the same records (D3). On a chain running D11, until read-back (M7) exists, its peers must keep
  every body above that start (D11, Joining).
- The replay node is a non-member follower (PR #243): it never proposes or votes.
- On a static-membership chain whose membership was changed through the admin API, a node cannot replay across the
  change from an empty store; it joins from a member's ledger snapshot taken after the latest change (user guide
  §14.2, PR #244). Governed chains are unaffected. So on a static-membership chain, a gap at or below the latest
  admin-API membership change cannot be refilled by replay (no checkpoint is both before the gap and after the
  change); it is refilled only by importing segments captured earlier, from another archive node or a store (D1's
  two nodes).
- `appchain history import --from <dir | store>` copies its segments and snapshots that overlap the gap, after
  checking every imported height's root against the trusted header root; the segments keep their own names and
  ranges (D4). The tool does not write the node's ledger: the imported segments are present, so the node's coverage
  computation (D6) no longer reports the gap. An imported snapshot brings every entry part it references that the
  archive lacks (a part already there under its name, with the same checksum, counts as present); they are staged and
  checked with it and installed before its directory, and `entries/` is fsynced after their renames and before the
  directory's rename (D5, r16a). Whenever import installs a snapshot it fsyncs `entries/` before any snapshot
  rename, whether or not it staged parts, so a rerun after a crash between the parts' renames and that fsync still
  makes them durable first (r16b, PR #255). Import applies D5's single-put check to every record it checks, so a record the
  fold would reject is never installed.
- **Restoring entry parts (M8 work, PR #255; the import before M8 does not do it).** With or without a gap, `appchain history
  import --from <store | dir>` also restores every entry part that a local manifest references and that is missing
  or fails its checksum: fetched by name, checked against the local manifest's size and SHA-256, installed in place.
  T6 runs this through the CLI.
- An archive snapshot never seeds a replay: replay needs ledger metadata (membership, sender floors) that a state
  snapshot does not carry.

### D10. Block data stays in RocksDB, compressed with ZSTD in 16 KiB blocks (dictionary dropped by T11)

- Block bodies, outcome records and indexes stay in their column families (non-goal); old message bodies move to the
  archive only with the optional D11.
- r2 proposed ZSTD with a trained dictionary for `app_blocks`, `app_outcomes`, `app_msgs` and `app_query_index`, with
  a 15 % gate. T11 (RESULTS §8, 252,000 steady-state payments at 100k accounts) measured the best dictionary set
  (64 KiB dictionary, 16 KiB blocks) at 11.8 % fewer bytes than Snappy with 4 KiB blocks (12.6 % with ZSTD-9 at the
  bottom). That is below the gate, so **the dictionary is dropped**: it adds only 0.6 to 2.3 points over plain ZSTD,
  for about twice the compaction CPU and twice the small-entry read time. Block bodies (about 57 KB values, mostly
  signatures and hashes, each its own compression unit) gain 9.2 % with plain ZSTD and 9.7 % with the dictionary.
- **Instead, the four families use plain ZSTD (level 3) with 16 KiB blocks**: 11.2 % fewer bytes, 31 % less
  compaction CPU than Snappy, and faster block reads (13 µs against 37 µs median; small entries about 5 → 6 µs; macOS arm64 RocksJava build on a
  shared host, T10 confirms on Linux).
  It is a node-local storage option, not a format: old files are read as they are and rewritten by compaction.
  `mpf_nodes` is unchanged (hashes do not compress).

### D11. Optional body archive: old message bodies move from RocksDB into the segments (lever 5, r13)

Off by default; when off, nothing in D1–D10 changes. It adds one setting and a body part in each segment, and
otherwise reuses what exists: ADR 006 E4.4's body stripping and its tick, D4's segments, D7's stores, and checkpoint
onboarding. Lines are at the base unless marked M2 (PR #233 head `5f98fa3a0`).

- **One setting, one way.** `storage.history.archive-bodies` (`false` by default; node-local, restart-required).
  Once a body is stripped the switch cannot be turned off (below). Start refuses it, naming the setting, unless the
  node is tier `archive` on an MPF chain (so the history archive is on, D1).
- **What it changes.** No block, id, root or proof changes, so nodes with and without it interoperate. Two things do
  change on the node: it no longer serves catch-up or bodies below its body cursor (Reads, Joining), and the L1
  evidence scan treats heights at or below the body cursor as settled, exactly as on `prune-history`
  (`framework/cardano/.../AppChainSubsystem.java:951-960`); horizon rule 1 keeps them below an L1 anchor less
  `retention.keep-blocks`. §10 states both.
- **No `retention.enabled`.** That key does not exist at the base: ADR-071 M6 (`31b3d23d1`) replaced it with the
  `prune-history` tier, whose 30 s tick (`core/AppLedgerRuntime.java:5941-5942`, `retentionTickWithinGeneration`
  `:6075`) strips bodies and also drops ids and outcomes (`pruneHistoryBelow`, `core/AppLedgerStore.java:1408`). So
  `archive-bodies` neither requires nor implies another switch: on `archive` it schedules the same tick, which calls
  only `pruneBodiesBelow` with the horizon below and never `pruneHistoryBelow`. `retention.keep-blocks` keeps its
  meaning. One switch, so there is no combination with stripping on and the archive off. (`main`, before ADR-071,
  still gates the tick on `retention.enabled`.)
- **Startup rule (amends D1).** `archive` with `archive-bodies` accepts a body cursor above 0; the history cursor and
  trie rules are unchanged (`StorageTierSettings.requireStoreHolds`, `core/StorageTierSettings.java:153`). Without the
  setting the existing refusal stands, so turning it off after a strip is refused: the store no longer holds every
  body.
- **Body part.** The sealer already reads each height's block from the ledger for its block row (M2:
  `StateHistorySealer.java:746`, `headerBlock` `:829`). With the setting on it also writes that block's messages in
  full (body and `authProof`) as records `(height, ordinal, message)` in the segment's format (D4), in block order, in
  chunks listed in the manifest like every file. Chunks follow D4's part bound: a record is never split, and a record
  larger than the bound makes a chunk of its own. Nothing is added to the commit path or the queue: until stripped, the
  bodies stay in `app_blocks`, which is their durable buffer, so D3's bound is unchanged.
- **Strip horizon.** Each tick strips `(body cursor, h]`, `h` the minimum of:
  1. `anchor_last_height − retention.keep-blocks` (existing, `core/AppLedgerRuntime.java:6080-6081`); with no anchor
     nothing strips;
  2. every sink cursor and the cutover cap (existing, `:6085-6088`);
  3. **archived-through**: the highest height such that every height from the body cursor + 1 to it is in a sealed
     segment whose body part passes the node-side check below and whose objects every configured store holds, as
     checked below;
  4. as far as the tick gets within its budget: it stops after 1,000 blocks or about 250 ms, checked between blocks,
     whichever comes first, and the next tick continues. The tick shares one single-thread executor with `proposeTick`
     and `catchUpTick` (`core/AppLedgerRuntime.java:5841`, `:5903-5906`, `:5942`), and each stripped block is already
     one batch with the cursor, so stopping anywhere is safe. The strip stays on that executor, not on the archiver
     thread.
- **Node-side check, before any strip.** The node still holds the bodies, so it checks a segment against its own blocks,
  not against a marker. A segment with no local copy is first fetched whole (manifest and all files) into the local
  archive, as `import` does, and then checked like any local segment; D7 rules 4 and 1 then keep and re-check it like
  any other. Once per segment per process run, on the sealer thread, it reads the segment's local body chunks one at a
  time, checks each chunk's compressed SHA-256 and its decoded uncompressed SHA-256 against the manifest, and compares
  the records one by one with its own `app_blocks`, for heights above the body cursor only (below it the blocks are
  already stubs). Nothing is persisted, and every segment is treated alike, whoever sealed it. `verify` and `appchain
  history block` keep their read-side checks (Reads) but no marker gates stripping.
- **Fresh store check.** When a segment first enters the horizon (rules 1 and 2 reach it), the sealer thread re-checks
  its body objects in every configured store by compressed checksum: the store's own checksum, or an authenticated
  read-back as the uploader does (D7). Only then does archived-through count the segment; D7's local delete makes its
  own check at delete time (D7 rule 1). It runs once per segment as it enters, not on the tick and not on every pass. A
  size listing never counts.
- **Recomputed, never trusted stale.** The sealer recomputes archived-through from scratch on every coverage pass
  (D6) and publishes it with its time; the value may go down (a store lost an object, a segment was removed). The
  tick ignores a value older than two coverage passes. After a restart it starts at the body cursor. While
  `archive-bodies` is on, D7 never deletes a local segment with heights above the body cursor. The rule is contiguous
  and a segment never spans a gap, so a gap (D9) or a segment without a body part (sealed before the setting was on)
  holds stripping there.
- **Pass budget (r16b, PR #249).** A coverage pass has a 15 s budget for segments it has not checked yet (fetching and
  checking new segments in the strip horizon, above), so a large backlog does not hold the sealer thread for minutes.
  Before each height that has a candidate segment not yet checked, the pass stops if 15 s have passed and an
  earlier height in this pass also had one (even if that height passed on an already-checked candidate). Heights
  whose candidates are all checked already never stop it. A height's candidates are tried in turn until the first
  passes (or a store candidate already fetched and checked is only waiting). So a large backlog is checked over
  several passes. The pass publishes the archived-through it reached, and the next pass continues
  from the memoized checks (`StateHistoryBodyArchive.java:265-292` at `9ae97b316`).
- **Stores.** With no store configured, or a store list emptied after a strip, the node starts, strips nothing and
  reports `DEGRADED` with the reason. Two independent stores are recommended, not required: after a strip a single
  store holds the only copy of those bodies, so it should have bucket versioning or object lock. A `file` store on
  the node's own volume gives neither a saving nor redundancy.
- **Status.** `storage.history` adds the body cursor, archived-through, "bodies archived from height X", and why
  stripping is held (no anchor, a sink, no store, a store not yet checked, a gap, a segment without a body part).
  Heights at or below the cursor with no body part in the archive (for example below a joined node's archive start)
  are shown as not archived.
- **Crash safety.** Stripping is the existing `pruneBodiesBelow` (`core/AppLedgerStore.java:1358`): each stripped
  block and the body cursor are written in one batch, and a rerun is idempotent. A crash between seal and strip leaves
  the bodies in both places; no crash strips a body that the node had not already found in a durable, checked copy
  (H11).
- **What stays local.** `stripBodies`'s stub (`core/AppLedgerStore.java:1471`): version, id, chain id, topic, sender,
  sender sequence, expiry and auth scheme, with empty body and `authProof`; the header with `messagesRoot`,
  `stateRoot` and certificate is unchanged. Block hashes, the prev-hash chain, inclusion proofs, the id, topic and
  sender indexes, outcome records and receipts stay local, and evidence bundles accept the stub as a canonical
  retention tombstone (`framework/api/.../evidence/EvidenceVerifier.java:287`). Exits and settlement use state, message
  and outcome proofs, which need no body, so they never depend on the archive.
- **Reads.**
  - `appchain history block --height H` (D8; local directory or store) returns block H with its archived messages.
    It accepts H only if the archived messages match the trusted node's stubs (D8's trust source) exactly: the same
    count, the same order, and equal id, chain id, topic, sender, sequence, expiry and auth scheme. Then each id
    recomputes from its fields (`hasValidMessageId()`, the id computation of `core/AppLedgerRuntime.java:2079`; the id
    does not cover `authProof`), and each `authProof` passes the check admission used for its scheme (only Ed25519 is
    admitted, `core/AppLedgerRuntime.java:1339`). These are `EvidenceVerifier`'s message checks
    (`validFullMessage`, `framework/api/.../evidence/EvidenceVerifier.java:271`), reused. A mismatch refuses H and
    names it (H3). `serve` answers the same, and `verify` applies the same check to body parts.
  - The node answers below the body cursor as today: the REST routes' 410 `PRUNED` (`bodyPruned`, `streamPruned`,
    `framework/rest/.../AppChainResource.java:1096`, `:1118`), which add `archiveUrl` (`storage.history.public-url`)
    as D8 does for `STATE_PRUNED`; catch-up serving returns no blocks for a range starting at or below the body cursor
    (`replayableFrom`, `core/AppLedgerStore.java:1072`).
  - **Read-back** (maintainer option A) is optional, off by default, and comes in M7 after M5; joining from a ledger
    checkpoint (option C) stays the default. It does not put archive reads on a validator's API or catch-up serving
    paths, which D8 keeps in a separate process: a node replaying from genesis past a strip horizon takes the bodies
    of stripped heights from the archive, each checked as above against the trusted stubs of its height and then by id
    and signature, and applies them through the normal certified commit path. Its exact shape is designed in M7's
    revision before any code; M5 has no read-back setting.
- **Joining.** The default is a ledger checkpoint (`AppLedgerStore.createSnapshot`, `core/AppLedgerStore.java:1096`,
  through the runtime's `snapshot` with its signed manifest, `core/AppLedgerRuntime.java:4554-4568`; ADR 006 E5.3),
  then catch-up above it. A checkpoint of a stripping node carries its body cursor, so it starts a `prune-history` node
  or an `archive` node with `archive-bodies`; `prune-proofs` and plain `archive` refuse it (D1), as they promise every
  body. Such a new `archive` node strips nothing until the heights from that cursor to its own archive start are
  present and checked in its archive: point it at the donor's store prefix (D7) or run `appchain history import`
  (D9) for those heights. Until read-back (M7) exists, replay from genesis past a strip horizon, and so a D9 replay archive
  node, needs a peer that keeps every body: `storage.archive-peers` must name such full-body nodes, and D1 recommends
  at least two per chain (r16). Without one, a gap stays reported and holds
  stripping; no block or body is lost meanwhile.

Rejected or deferred:
- **Header-only** (archive whole messages, keep only the header): about 0.7 TB a year of RocksDB (§7), but inclusion
  proofs and old id, topic and sender lookups, and through them exits, would depend on the archive. Deferred until T19
  shows the stub level is not enough.
- **Body pruning without an archive** (`prune-history`, E4.4): loses the bodies.
- **Body files outside the segments**: a second format with its own manifests, coverage and retention.
- **Capturing bodies at commit into the queue**: copies bytes `app_blocks` already holds durably, and shares D3's
  bound with the write records.
- **A `verify` marker as the strip gate** (r13): the node can check its own blocks directly, so a marker adds a
  dependency on an external run and something to forge.

## 5. Queries after this change

| Query | `archive` node | `appchain history` on an archive | `prune-proofs` | `prune-history` |
|---|---|---|---|---|
| Current state | yes | — | yes | yes |
| Q-A state at H, H in window or anchored at/after the latest L1-stable anchor | yes | yes | yes | yes |
| Q-A state at H, older | `STATE_PRUNED` + archive hint | yes, by rebuild (`PENDING` until sealed) | replay | replay above its window |
| Q-B message X, Q-C outcome of X | any H (with D11, an old body from the archive) | old bodies (D11) | any H | window |
| Serve catch-up | from genesis (with D11, above the body cursor) | — | from genesis | above its window |

## 6. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| H1 | No consensus, execution, admission, validity or vote decision reads the archive or its queue. The commit path's only archive work is one read-free append of the block's write record to its batch; no archive failure blocks or delays a commit. | D3, D6 |
| H2 | A height is removed from the queue only after a segment holding it is durable (files, directory entry and parent fsynced) and matches it, or by an operator's drop of heights whose record cannot be read, which leaves a noted gap (D3, r16b); coverage of `[start, tip]` is computed from the queue and present segments, so every committed height from the start that is in neither is reported as a gap. | D3, D4, D6 |
| H3 | `prove`, `state` and `serve` answer for height H only after the rebuilt root equals a trusted `stateRoot(H)`; `verify` reports a height verified only after its root equals that height's trusted header root. Any mismatch is a refusal naming the height. A snapshot refused for a damaged entry part is skipped for that query only; one whose root does not match is excluded for the rest of the `serve` instance's life (D5, r16b). | D5, D8 |
| H4 | A proof produced by `appchain history` for height H is byte-identical to the proof a node holding trie version H produces. | D8 |
| H5 | A sealed segment or snapshot is immutable once its directory has its final name, and an entry part once it has its name; an upload counts only when verified; a local file is deleted only under D7's deletion rule, which never removes the only copy, a needed base, or an entry part (local entry parts are never deleted). | D4, D5, D7 |
| H6 | Archive work runs only on its own threads, holds no state or commit lock, is joined before the ledger closes, and its memory is bounded by one chunk per stream being read or written (16 MiB uncompressed, or one record larger than that, at most `max-record-mb`) plus its compressed form, and a fold's temporary RocksDB caches (about 48 MB native); the sealer and the folder keep only a small summary per segment in memory, never per-height digests; a scan keeps a small summary per snapshot (name, height, markers, sizes), never its entry-part list, which is read from the one manifest in use (r16a, M8). The archive loads no native library of its own. | D3, D4, D5, D6 |
| H7 | Without gaps, the state at every height from the archive start is reconstructible from the archive alone; a gap is reconstructible by importing a replay archive node's segments, which with D11 needs a full-body peer until read-back exists (M7), except on a static-membership chain for a gap at or below its latest admin-API membership change, which cannot be refilled by replay and is refilled only by importing segments captured earlier, from another archive node or a store (D1's two nodes; D9). | D2, D5, D9, D11 |
| H8 | A crash at any point leaves every committed height either in the queue or in a complete sealed segment (or, after an operator's drop, D3, in a noted gap); resuming produces the same records. | D3, D4 |
| H9 | On the same release, two `archive` nodes of the same chain record the same digest for every height both hold, whether a block was finalized or applied by certified catch-up, serially or in parallel. (Digests include no-ops, so they compare only within a release; offline replay tools do not capture.) | D2, D3 |
| H10 | The archive seals only when its manifests match this chain and this ledger's header roots. | D6 |
| H11 | A message body is stripped from RocksDB only when it has a checked durable copy: every height from the body cursor to its own is in a sealed segment whose body chunks this node has read in this process run, checked against the manifest and found equal record by record to its own blocks, and whose stored body objects this node has freshly checked by compressed checksum in every configured store (at least one) as the segment entered the horizon. Stripping is contiguous from the body cursor, never passes a gap, and never acts on a stale archived-through. | D7, D11 |

## 7. Disk budget and sizing

**What counts.** The local disk of an `archive` node: block data, segments and snapshots kept locally, the
trie (live state plus window), and the queue. Copies in object storage are not counted (they are the point of D7);
with `local-retention: all`, everything is local and counts.

**Per payment, at 250 M payments a month (3 B a year):**

| Item | Today | r14 (measured: T11, §1.3a) | With levers 2–3 (analysis; lever 3 not taken, r11; lever 2 moot, r14) |
|---|---:|---:|---:|
| Trie history | 8,399 B (measured) | 0 (window only) | 0 |
| Write records (D4 codec) | — | ~197 B (§1.3a, at 100k–1M accounts; Parquet was 225 B) | ~197 B |
| Block bodies | 343 B (Snappy) | ~312 B (ZSTD, 16 KiB blocks; T11) | ~312 B |
| Outcome records and lookup | 138 B | ~118 B (T11) | ~118 B |
| Indexes | 128 B | ~111 B (T11) | ~40 B (query index off, lever 3) |
| **Total per payment** | **~9.0 KB** | **~740 B** | **~665 B** |
| **Per year** | **~27 TB** | **~2.2 TB** | **~2.0 TB** (about 1.8 TB with lever 4) |

The r2 estimate (~740 B, ~2.2 TB) assumed ZSTD gains on block data that T11 measured lower (11 %, not 15–30 %); r9
had ~765 B and ~2.3 TB with Parquet write records; r14's format brings the total back to ~740 B.

Fixed costs on top: the live trie and its window (about 8 GB for 1,000 heights at 960 payments per block, estimate),
two local snapshots' account parts (174 MB each at 1 M accounts on payment state; 104.8 MB in T22's synthetic shape;
about 2 GB at 10 M) plus
the per-block entry parts they share (about 3.39 GB per year of chain age in all, T23; r15h held 107.6 B × H in each
snapshot, about 34 GB each at year 10), the queue (up to its bound).

**Honest position.** D1–D10 take the archive from about 27 TB to about 2.2 TB a year, a 12× reduction. Lever 3
would bring it to about 2.0 TB and lever 4 to about 1.8 TB. **The 1.5 TB goal (500 B per payment) is not reachable
while block data stays in RocksDB**: block data alone is about 470 B per payment with lever 3, which leaves 30 B for
write records that take at least 130–150 B even with levers 2 and 4 (600–620 B in all). With everything local, lever 5
(now the optional D11, r13) is necessary but not sufficient on its own: with M0's upper bound for bodies in a
segment (567 B raw at 3.1×, about 183 B, an estimate with recurring accounts), 183 + 118 + 40 + 130–225 B is about
470–565 B per payment, 1.4–1.7 TB a year, so 1.5 TB is met only with levers 2–5 together and that ratio holding.
(That r9 sum also leaves out the stub D11 keeps in RocksDB.)
The 1 TB stretch (333 B per payment) is further below.
M4 measures the figure (T18); the lever decision is made (r11, below).
In r11 the maintainer declined levers 3 and 4 (below). With write records in object storage the node's own disk grows
about 1.6 TB a year, just above the 1.5 TB goal; with everything local, about 2.2 TB (r14).

**Levers, in order** (each keeps every guarantee):

1. ~~D10 dictionary compression for block data~~: dropped by T11 (11.8 % < 15 %); plain ZSTD with 16 KiB blocks is
   in D10 and already counted above.
2. Write records sorted by key within a segment, ZSTD-19 (this ADR, M0 shows 147–221 B; the archiver's CPU, not the
   validator's). **Moot in r14**: CBOR records are ~197 B, and neither a keys-then-values layout nor level 19 gains
   more than about 2 % at the reference loads (§1.3a).
3. ~~A per-chain option to turn off the topic/sender query index~~ (about 71 B per payment with D10; 84 B with
   Snappy): **not taken** (maintainer, r11). The gain does not justify removing `messages/by-sender` and
   `messages/by-topic` (Q9).
4. ~~The ADR-071 replay-window marker outside the trie~~ (about 75 B per payment of write records): **not taken**
   (maintainer, r11). Its saving lands only in the write records, which can move to object storage (D7).
5. Old message bodies to the archive and out of RocksDB: **the optional D11** (r13; maintainer, 2026-12-17). Bodies
   in a segment are about 183 B per payment (**estimate** from M0's 567 B raw of whole block values at 3.1×, with
   recurring accounts; T19 measures it in the segment format) and go to the bucket. RocksDB keeps the `stripBodies`
   stub, so it saves the body and signature share of the ~312 B, not all of it: the stub is about 100–200 B per
   payment (**estimate**: ids, senders and sequences are mostly hashes and compress little; T19 measures it).

**Decision (maintainer, r11).** Levers 3 and 4 are not taken. Lever 1 is done (D10). Lever 2 remains available but is
not implemented: M1 and M2 write ZSTD-3 in height order, the 225 B end of the range, and key-sorted segments would need
a format and reader change. r14 replaces that format (D4, ~197 B), which makes lever 2 moot. Expected sizes at 3 B
payments a year (estimates from the measured per-payment figures above; T18 measures them):

| Archive node local disk | Per payment | Year 1 | Year 2 |
|---|---:|---:|---:|
| Everything local (`local-retention: all`) | ~740 B | ~2.2 TB | ~4.4 TB |
| Write records in object storage, short `local-retention` (D7): RocksDB block data | ~541 B | ~1.6 TB | ~3.25 TB |
| Lever 5 (D11, r13): write records and bodies in object storage; RocksDB block data with stubs | 259 B (T19, measured) | ~0.78 TB | ~1.55 TB |

**T19 measured the lever-5 row** (`adr/benchmarks/076-m5/T19.md`, with both runs' JSON reports): 1 M wallets, 10 M
real owner-signed payments at 1,000 per block through the production commit path into a store with the production
options, measured after full compaction. RocksDB growth per payment: stub 35.3 B (the r13 estimate was 100–200 B:
chain id, topic, sender, expiry and auth scheme repeat within a block, so mainly the 32-byte id remains), outcomes
115.3 B, indexes 108.1 B, and the live trie about 0.36 B (about 330 B per block from the per-block entry, about 3 B per
payment at 100 per block), 259.0 B in all (260.9 B at 100 per block), inside goal 6 with about 240 B to spare. The
state-history queue does not grow (the sealer drains it; it holds at most one segment's unsealed tail). Full blocks
measured 312.8 B and header-only 0.11 B, so a header-only node would be about 224 B, ~0.67 TB a year (deferred). The
body part in the segment format is 315.1 B per payment (the r13 estimate of ~183 B assumed ZSTD-19 over 10,000
wallets; at 1 M wallets a 16 MiB chunk holds few repeats), so with everything local D11 costs slightly more than full
blocks, about 784 B against 746 B (~2.35 TB a year). Write records measured 209.9 B per payment at 1,000 per block
and 201.8 B at 100 per block (§1.3a's 197.4 B was at 100 per block). Under lever 5 each store grows by about 525 B per
payment, ~1.58 TB a year (bodies 0.95 TB, write records 0.63 TB). T18 measures the total on a cluster.

**Snapshots in the stores (r16; measured in r16b).** The figures above leave out snapshots, which every store also
keeps (§1.5). Bytes each store gains from snapshots, at one block a second (31.5 M heights a year). The r15h column
is r16's arithmetic (account part 174 MB at 1 M accounts, 195 B per account at 10 M, 106 B per per-block entry); M8's
measured 107.6 B per entry moves it by about 1.5 %. The r16b column gives T23's payload for T22's synthetic account
shape and, beside it, the same arithmetic with the 174 MB payment-state part:

| Accounts, `snapshot-every-heights` | r15h: year 1 / year 3 / year 10 (total after 10 years) | r16b payload: every year (T22 shape / payment state) |
|---|---|---:|
| 1 M, 100,000 (default) | ~0.58 / ~2.7 / ~10 TB (~53 TB) | 0.036 TB / ~0.06 TB |
| 1 M, 10,000 | ~5.8 / ~27 / ~100 TB (~530 TB) | ~0.33 TB / ~0.55 TB |
| 1 M, 5,000 | ~11.6 / ~54 / ~200 TB (~1,070 TB) | 0.66 TB / ~1.1 TB |
| 10 M, 100,000 (default) | ~1.1 / ~3.3 / ~10.6 TB (~59 TB) | — / ~0.6 TB (estimate, 195 B per account) |

The payload is (snapshots a year × account part) + 3.39 GB of entry parts (T23): at the default 315 × 104.8 MB ≈
33.0 GB plus 3.39 GB, 36.4 GB a year (T23 projection: run A measured 11.56 GB over 10 M heights, 10,484,237,169 B
of state parts plus 1,075,738,351 B of entry parts, scaled to 31.5 M heights); at 5,000, 664 GB (T23 extrapolated). With the 174 MB
payment-state part the same arithmetic gives 0.06 TB and 1.1 TB (r16). Its
**payload** is flat with chain age; r15h's grows with its square. The manifests are not flat (r16a): manifest *i*
lists every entry part below it, about 285 B each, so their total grows with the square of the snapshot count. T23
measured them (r16b; the 5,000 column is extrapolated from 10,000 accounts and 2 M heights):

| | 100,000 (default) | 5,000 |
|---|---:|---:|
| Entry parts per fold | 2 | 1 |
| Manifest of snapshot *i* (bytes, fitted) | 2,414 + 570 · *i* | 600 + 282 · *i* |
| Largest manifest at year 10 | 1.8 MB | 17.8 MB |
| Manifests written in year 10 alone | 0.5 GB | 106 GB |
| **Manifests, ten years in all** | **2.8 GB** | **560 GB** |

At the default the two entry parts per fold (D5) double r16a's descriptor count: about 2.8 GB in ten years, not
about 1 GB. At 5,000 it is hundreds of GB over ten years, as r16a expected (Q11). Both largest manifests pass the
bucket reader's 64 MiB manifest read cap (M5: `StoreStateHistorySource.java:36`); D5 states the bound (the whole
fitted manifest, base included, at most 64 MiB), that nothing enforces it, and when lower intervals reach it. A scan keeps a small summary per snapshot (name, height, markers,
sizes), never its entry-part list; the list is read from the one manifest in use (H6). T23 measured peak heap at a
cold start and a store scan of 649–692 MB, garbage included, under an 8 GB maximum, with 15–19 MB live after a GC.

All rows grow linearly because an `archive` node keeps every block. The second row leaves out the write records
(~197 B per payment), which are in the bucket. All rows leave out the fixed costs above; in the second row the
node also still holds the files D7 keeps locally (the newest verified snapshot, its predecessor, and the segments after
it). The second row assumes `appchain history verify` runs regularly (for example from a timer): D7 rule 2 never
deletes a segment newer than the newest verified snapshot, so without it the node drifts to the first row. RocksDB
needs compaction headroom on top. Only lever 5 (D11) changes the slope of the second row. Stripping does not wait
for `verify` (D11 checks its own blocks), so the lever-5 row needs `verify` only for the write records, as the
second row does.

**The trie window.** Keeping trie versions for two days is not needed for proofs: on-chain proofs target anchored
roots, which I14 pins from the latest L1-stable anchor on, whatever the window. A long window is expensive: a pruning
pass's mark walks every node written in the window, and two days at 960/s is about 2 billion nodes and 1.4 TB. Two days
of **history** stay local cheaply as block data and write records.

## 8. Verification

| ID | Test | Milestone |
|---|---|---|
| T1 | Commit-path cost of the capture: bytes and ms added per committed block, and retained bytes per attempted block (view change, retry, shadow recheck), at 96, 480 and 960 payments per block. | M1 |
| T2 | Sizes on real payment state (done in M0); repeated at ≥1 M accounts for M4's budget figure. | M0, M4 |
| T3 | r14: codec portability, replacing the DuckDB platform test (done in M0, RESULTS §7: glibc passes, musl refused; no longer needed). A segment written on any of Linux x86-64 and arm64 (glibc and musl) and macOS arm64 reads back and passes its decode checks on the others; frames written by aircompressor decode with libzstd (`zstd -d`) and frames written by libzstd at levels 3 and 9 decode with aircompressor; an oversized record makes a chunk of its own; no native library is loaded. | M0, M6 |
| T4 | Rebuild on the disk path, timed separately: snapshot materialization (once per base; M0's on-heap rate suggests about 20 minutes for 40 M entries), checkpoint, net-delta fold and apply, prove; at 1 M and 10 M accounts (10 M may be extrapolated from 1 M). M2 measured 1 M accounts on a laptop and extrapolates 10 M (`adr/benchmarks/076-m2/T4.md`); the M4 qualification measured materialization at 251–474 s and proofs from +1 to +999 heights above a base, under contention (§1.5). r16 sets no time target: an old-balance proof is an offline, rare auditor operation of minutes to hours, and the default interval stays 100,000 (D5). M8 re-runs T4 at +1, +1,000, +10,000 and +99,999 heights above a base; it records materialization and per-snapshot `verify` time at two chain ages and projects `verify` at year 5 against D5's trigger. **M8 measured (r16b, `adr/benchmarks/076-m8/T22-T23-T4.md`):** materialization measured, `verify` estimated from it (the benchmark used synthetic header roots and compared against no trusted root): 154.9 µs an entry at 3,000,100 entries (465 s, contended with runs B and C) and 372.7 µs at 11,000,100 entries (4,100 s, 68 minutes; alone among the benchmark's own runs, other builds on the laptop at a load average of about 5; scratch trie 34 GB), rising with the entry count; projected year-5 `verify` about 16.4 hours at that rate, more if the cost per entry keeps rising, so D5's trigger is taken as fired (Q10). Queries above a base at 100,000 (1 M accounts, contended, plain apply): 4 ms at +1, 1,298 ms at +1,000, 12,904 ms at +10,000 and 128,520 ms at +99,999, after a cold materialization of the base's 1,100,100 entries (73.8 s and 109.5 s in two runs). The skip of absent deletes showed no demonstrated gain and is withdrawn (D8, r16b); the query runs were not repeated uncontended. | M2, M4, M8 |
| T5 | Proof identity on the disk path: random heights and keys, tool proof equals the trie-version proof byte for byte. H4 | M2 |
| T6 | Tamper: flip a value, drop or reorder entries or records, swap a snapshot chunk, damage, truncate, delete or swap a shared entry part (`verify` lists every readable manifest, refuses each snapshot that references the part and names it, marks none `bad`; restoring the part in place, from the segments by the folder (a missing or wrong-size part only) or by `appchain history import --from <store | dir>` run through the CLI (fetched by name, checked against the local manifest's size and SHA-256; also same-size damage), makes them whole again; a query skips a snapshot refused for a part for that query only, and a running `serve` uses it again once the part is restored (r16b); the refused snapshot's `verified` marker is removed and the next successful `verify` writes it again; a record that fails the single-put check is refused by `verify` and import; a pinned base stays pinned and keeps its healthy parts), an imported snapshot with a mutable key moved into an entry part or an entry part with a missing, extra or out-of-range height (refused by the stream checks), forge a block-row root that converges later (C8); every case refuses with the failing height. H3 | M2, M8 |
| T7 | Crash and power-loss injection at every seal step (each fsync, the directory rename, the parent fsync, before and after `DeleteRange`, and during recovery), a forged older segment overlapping queued heights (ignored, queue kept), serialization failure mid-record (gap, no partial record), mid-fold (also between a fold's entry parts and its snapshot directory, and before `entries/` is fsynced: a published snapshot never references a lost part name, and the fold redone reuses the parts already written), mid-import of entry parts (a rerun with the parts already in place still fsyncs `entries/` before any snapshot rename, r16b), mid-upload; restart yields identical records (ranges may differ) and no uncovered height; a seal at the maximum segment size, and a segment holding a record larger than a chunk; a chunk damaged after writing is caught by the decode check before the rename. H2, H5, H8 | M1, M3, M6, M8 |
| T8 | Queue bound and low space: archiver stopped; capture is suspended with a skip note in each commit batch; the gap is reported; status `DEGRADED`; the node keeps finalizing; capture resumes; a replay archive node's overlapping segments imported close the gap; `verify` passes. H2, H7 | M1, M4 |
| T9 | Failure isolation: codec error (corrupt frame), an unreadable queued record (sealing stops at its height; `drop-unreadable` turns it into a noted gap, sealing goes on, and a range with a readable height is refused; r16b, PR #249), archive volume full or unresponsive at start, ledger volume near full (admission with the record's size, stale space sample), store outage, archive directory removed, runtime stop during a seal or fold, queue full for hours (commit latency unchanged, no write stall); the node keeps finalizing and serving. H1, H6 | M1, M3 |
| T10 | Throughput A/B on benchmark-vm with at least 1 M accounts (10 M if the run fits): `archive` against `prune-proofs` at 96/s, 480/s and 960/s (par8), each covering a seal and a fold; throughput and p95 within 3 %. Report the peak queue lag during a fold. H1 | M4 |
| T11 | D10 dictionary compression in RocksDB on benchmark data: ratio, compaction CPU. Done: RESULTS §8 (dictionary dropped; plain ZSTD 16 KiB adopted). | M0 |
| T12 | Upload and retention: idempotent re-upload, interrupted upload, checksum mismatch, retention never deletes a fold input; entry parts uploaded once per store and before the manifests that reference them; an entry part lost by the store after its upload is put again before any later manifest (marker and listing); retention never deletes a local entry part; local directory deleted, then `verify` and `prove` from a private bucket only. H5, H7 | M3, M8 |
| T13 | Determinism: equal digests on two nodes, for blocks finalized and applied by certified catch-up, serial and parallel, including an L1-observation-cursor block and an authenticated-snapshot-session block. H9 | M1 |
| T14 | Long run: 24 h at 960/s with upload to a local MinIO, then `verify` over the archive and proofs at random old heights against the anchors. | M4 |
| T15 | Oracle: for N blocks, the write record with no-ops removed equals `MpfTrieWalker.diff` of the two roots. | M1 |
| T16 | Limits: the largest key the MPF backend accepts, a 1 MiB value, and a block whose write record spans several 4 MiB parts round-trip through queue, chunks, fold and proof. | M1, M2, M6 |
| T17 | Start checks: archive of another chain, newest sealed height above tip, root mismatch; each `FAILED`, nothing appended. Coverage: tier switched away and back, archive directory lost, archive directory restored from an older copy, a middle segment deleted, an imported repair deleted, a remote part deleted after local retention; each is reported as a gap and `DEGRADED`, and an import closes it. H2, H10 | M1 |
| T18 | Budget: the archive node's local disk per payment at ≥1 M accounts with the actual capture schema, reported against goal 6 and the r11 estimates (§7), with and without write records in object storage. | M4 |
| T19 | Lever-5 size, the first step of M5: on benchmark payment data (≥1 M accounts, recurring accounts), `app_blocks` bytes per payment with full messages and with `stripBodies` stubs (D10's ZSTD, 16 KiB blocks), header-only for comparison, and the body part's bytes per payment in the segment format; projected RocksDB per year at 3 B payments against §7's lever-5 estimate and goal 6. Runs before any D11 code. | M5 |
| T20 | Body archive (D11): no body stripped without a checked copy, each horizon condition withheld in turn (body part unequal to the node's blocks, one store not checked or missing an object, a size listing only, no body part, a gap, a sink, no anchor); a forged `verified` marker with a bad body part does not move the horizon; archived-through goes down when a store loses an object, and a stale value is ignored; crash between seal and strip and during a strip; store outage holds stripping; with a large backlog of cold large blocks each tick stops at 1,000 blocks or about 250 ms and proposal latency is unchanged (r16b, PR #249: measured by `adr076T20Benchmark`, not part of `test`: every tick strips at most 1,000 blocks in about 250 ms; gates: a proposal's maximum wait ≤ max(baseline maximum, slowest tick) + 200 ms and its median wait ≤ 2 × the baseline median + 25 ms; commit time is gated by its median only); a coverage pass with a large backlog of unchecked segments stops once its 15 s budget is spent, as D11 states, and later passes continue from the memoized checks (r16b); a partial strip followed by a restart resumes from the body cursor; a frame the node wrote itself damaged before its checksum was recorded is caught by the sealer's decode check, and one damaged after the seal by the node-side check, and nothing is stripped; a store losing a body object before the strip is caught by the fresh store check and holds stripping; a tampered body part (changed body, dropped, duplicated or reordered message, changed stub field or `authProof`, another auth scheme) is refused by `verify` and `block` with the height; `block` from a bucket only; read-back off (the only mode in M5): 410 `PRUNED` with `archiveUrl`, catch-up below the body cursor returns no blocks; a new node joins from a stripped node's checkpoint (refused as `prune-proofs` and plain `archive`), catches up, and strips only after the donor's segments are present and checked, including through a shared store prefix with no local body chunks (the segment is fetched whole first, and a store object damaged after the node-side check and before the strip loses nothing: the fetched local copy remains and D7 rule 1 refuses the delete); start refusals (wrong tier, setting turned off after a strip); no store configured: starts `DEGRADED`, strips nothing; nodes with and without the setting finalize together. H11 | M5 |
| T21 | Read-back (M7): on a chain where every node strips bodies and no full-body peer exists, a node replays from genesis with bodies taken from the archive (local or a bucket) and records the same digest for every height as a full-body replay (H9); a tampered, missing or reordered archived body refuses that height and nothing is committed for it; read-back off by default and a node without it behaves as in M5. H7, H11 | M7 |
| T22 | Snapshot growth (D5, r16): on a synthetic chain of at least 1 M heights over a fixed account set, folded snapshot after snapshot, the bytes a fold writes and a snapshot's own bytes (state parts plus its new entry parts) do not grow with old heights; every snapshot materializes to its `stateRoot(S)`; a write record with no write to a key with the entry prefix (`FinalizedBlockMessageRootIndex.KEY_PREFIX`), two of them, a mutable `~yano/` key outside that prefix in an entry part (refused), a delete of one, or a put of another height's `blockKey` (also one repeating the same value) fails the fold; a referenced part missing (or of the wrong size) before a fold is first rewritten from the local segments, and if the rewritten part matches the manifest's SHA-256 it is installed and the fold goes on in the same pass; the fold holds only when that repair fails (r16b); local entry parts survive every retention pass. (r16's last clause, the same root and proofs with and without D8's skip of absent deletes, is withdrawn in r16b with the skip.) **M8 measured (r16b):** 100 folds at 1 M accounts to 10 M heights; each fold's own payload (state parts plus its own entry parts) stayed at 115.6 MB (state parts 104.8 MB within 0.01 %, entry parts 10.76 MB in two parts), while the entry parts it references grew to 200 parts and 1,075,738,351 B; the manifest is separate and grows (2,984 B at the first fold, 59,370 B at 10 M heights, §7); at 5,000, 400 folds at 10,000 accounts each wrote 1.05 MB of state parts and one entry part of about 537 KB; 107.6 B a height. The run used T22's synthetic account shape and synthetic header roots; it measured bytes and did not check every measured fold's root against a trusted root. H3, H5 | M8 |
| T23 | Bucket cost (§7, r16): a long synthetic chain (at least 10 M heights at 1 M accounts, folded at the default interval and at 5,000) uploaded to a local MinIO; the payload bytes in the store match §7's r16 arithmetic (one account part per snapshot plus each height's entry once) and r15h's growth is gone; manifest bytes are measured separately and projected to ten years at both intervals, and the largest manifest is checked against the bucket reader's 64 MiB cap; peak heap is recorded at cold start and at a relist (per-snapshot summaries only, H6). **M8 measured (r16b):** a directory store with create-only puts stood in for MinIO (none was available; payload and manifest bytes do not depend on the store type); the 5,000 run used 10,000 accounts and 2 M heights, extrapolated to 1 M accounts. Payload 36.4 GB a year at the default (projected from run A's 11.56 GB over 10 M heights) and 664 GB at 5,000; manifests 2,414 + 570 · *i* and 600 + 282 · *i* bytes, 2.8 GB and 560 GB over ten years, largest 1.8 MB and 17.8 MB (cap passes); peak heap 649–692 MB garbage included, 15–19 MB live (§7). The payload matches §7's accounting formula; its projections changed in T22's synthetic shape (0.06 → 0.036 TB a year at the default, 1.1 → 0.66 TB at 5,000), and with the 174 MB payment-state part they stay 0.06 and 1.1 TB. | M8 |

## 9. Milestones

Each milestone is a PR stacked on the previous one, except: M6 (r14's format) is stacked on M3, M4 and M5 are
each stacked on M6 and independent of each other, and M8 (r16) is stacked on M5 and independent of M7. The
maintainer authorized implementation once the Fable and Codex design reviews have no open P0 or P1.

| ID | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | Measurements (done: `adr/benchmarks/076-m0/RESULTS.md`, T3 and T11 in §7–8) | — | numbers recorded with commands and commits |
| M1 | Tier change and startup rule (D1), capture and queue with bound, skip notes and computed coverage (D3), root-only `commitBlock` overloads removed, sealing and manifests (D4), isolation, lifecycle, start checks and status (D6), D10 | design reviews clean; stacked on PR #229 (PR #226's pruning); the anchor-pin follow-up merged (D1) | T1, T7, T8 (suspended capture), T9, T13, T15, T16, T17; H1, H2, H5, H6, H8, H9, H10 |
| M2 | Folded snapshots with retention (D5), `appchain history prove/state/verify/serve` on the disk path with node trust (D8), archive hint on `STATE_PRUNED` | M1 | T4 (1 M measured, 10 M extrapolated), T5, T6, T16; H3, H4 |
| M3 | Store SPI `list` and authenticated `get`, upload and local retention (D7) | M2 | T7 (upload), T9 (store outage), T12; H5 |
| M4 | `appchain history import` and the replay archive node procedure (D9); anchor trust and the full Q-A package for `prove` (D8); qualification on benchmark-vm | M6 | T8 (import), T10, T14, T18; H7 |
| M5 | Optional body archive (D11), T19 first: `archive-bodies` and its start checks, the body part in seals, the node-side check and archived-through, the bounded strip on the existing tick, body checks in `verify` and `appchain history block`, status, `archiveUrl` on `PRUNED` | M6; T19 runs before any D11 code and projects the lever-5 row within goal 6 (≤ 1.5 TB a year); otherwise T19's figures go to the maintainer before any further work | T19, T20; H11 |
| M6 | r14's format (D4): CBOR records in ZSTD chunks replace Parquet in place in the M1 and M2 code (sealer, recovery, folder, rebuilder, `appchain history`), a format-only change (M1's sealing rule and `segment-*` settings stay); per-chunk checksums in the manifest and the decode check before the rename; DuckDB, its musl guard and `memory-limit-mb` removed from the archive; `aircompressor-v3` shipped in the node plugin and `tools/lib` within the size budgets (D8); no shims (preview); the POC script and outputs committed under `adr/benchmarks/076-m0/` | M3 | T3, T7, T16, and M1's and M2's tests on the new format; H2, H6, H8 |
| M7 | Optional read-back (maintainer option A, D11): a node replaying from genesis past a strip horizon takes stripped bodies from the archive, each checked against the trusted stubs of its height and by id and signature, through the normal certified commit path; off by default, option C (checkpoint join) stays the default; no archive reads on a validator's API or catch-up serving path; designed in its ADR revision before code | M5 | T21; H7, H9, H11 |
| M8 | Append-only per-block entry parts in snapshots (r16, r16a; D4, D5): the fold checks each height's single `blockKey(H)` put, writes only its own interval's entries as shared entry parts, fsyncs `entries/` before publishing, and references the earlier parts by path and SHA-256 after checking they exist; the reader checks each stream, then merges state and entry parts; local entry parts are never deleted; upload sends each entry part once per store (marker and listing); `verify` lists every readable manifest, names a damaged part and removes the refused snapshot's `verified` marker; the single-put check in fold, `verify` and import's check; import installs referenced parts and, with or without a gap, restores missing or damaged referenced entry parts in place; scans keep per-snapshot summaries, not entry-part lists (H6); D8's skip of deletes of keys absent from the base (dropped if T4 shows no gain; withdrawn in r16b: T4 showed no gain). Preview rule (r16a): M8 starts from a fresh archive directory and store prefix, and a pre-M8 snapshot manifest is refused at start, by name; no migration of pinned bases | r16a design reviews clean (Fable and Codex, no open P0 or P1); M5 | T22 (a later snapshot's bytes do not grow with old heights), T23 (bucket cost, payload and manifests, re-measured on a long synthetic chain), T4 re-run uncontended with materialization and per-snapshot `verify` at two chain ages against D5's trigger (r16b: materialization measured in PR #255, `verify` estimated from it; the trigger is taken as fired, Q10; the 3 M-entry run and the query runs were contended), T6, T7 and T12 on shared parts; H3, H4, H5 |

Every milestone runs `test`, `verifyArtifactInventory` and `verifyJvmOnlyBuild`; M1 and M4 also run
`integrationTest`.

## 10. Risks

- **Commit-path cost.** One serialization per committed block in the synced batch. Mitigation: no reads, no sort, no
  clone, ownership of the map instead of a copy; the queue cannot stall writes (D3); T1, T9 and T10.
- **Codec library (r14).** The archive no longer loads a native library (r1–r13's DuckDB had no musl build and
  crashed the JVM on Alpine arm64). aircompressor's pure-Java ZSTD uses `sun.misc.Unsafe` memory access, which JDK 25
  reports with a warning at first use (observed) and a future JDK removes; the pin is tracked, and the frames are
  standard ZSTD, so another implementation can replace it without a format change. Its compressor has a single level
  (3): 1.4 % more bytes than level 9 at the reference loads (§1.3a).
- **Unnoticed broken archive.** Status and metrics; gaps are always recoverable by a replay archive node because
  blocks are kept (H7); with D11, only while some peer keeps every body (below), until M7. Exception: on a
  static-membership chain, a gap at or below the latest admin-API membership change cannot be refilled by replay; it
  is refilled only by importing segments captured earlier, from another archive node or a store (D1's two nodes, D9).
- **Slow old proofs and `verify` (r16).** An old-balance proof takes minutes to hours: materialization grows with the
  per-block entries (at year 5 about 1.3 hours at M0's rate, about 11–21 hours at the contended disk rate, and about
  16.4 hours at M8's measured 372.7 µs an entry, more if the cost per entry keeps rising; conditions in T4; r16b) and the delta with the distance from the base, up to
  100,000 heights at the default (§1.5, T4). `verify` and import's check use the same materialization and grow the
  same way (68 minutes of materialization for the snapshot at 10 M heights, T4). D5's trigger asks for a revision
  (incremental verify) if M8 projects a per-snapshot `verify` above half the interval at year 5; it is taken as fired
  on M8's projection (r16b), and
  scheduling the revision is open (Q10). Accepted: it is an offline, rare auditor operation; inclusion proofs come
  from block data in milliseconds. Mitigation: `serve` keeps materialized bases (D8), and an operator can lower
  `snapshot-every-heights` at one account part per snapshot in every store (§7). (r16's skip of absent deletes is
  withdrawn in r16b: no demonstrated gain, D8.)
- **Snapshot bytes in the stores (r16).** Without shared entry parts they grow with the square of chain age (about
  10 TB in year 10 at the default, §1.5). M8 makes the payload 0.036–0.06 TB a year at 1 M accounts (104.8 MB
  synthetic part, T23; 174 MB payment-state part), flat with chain age (r16b); the manifests add about 2.8 GB over ten years at the default and about 560 GB at 5,000 (§7, Q11). Until M8
  ships, a long-lived chain with a store accumulates r15h's growth (preview: no production chain runs yet).
- **Budget.** About 2.2 TB a year with everything local (r14); levers 3 and 4 are not taken (r11). With write records in
  object storage the node's disk is about 1.6 TB a year of block data. A lower slope needs old bodies out of RocksDB
  (lever 5, the optional D11: about 0.78 TB a year, measured by T19). §7 states the levers and the decision.
- **Bodies only in object storage (D11).** After a strip, old bodies exist only in the stores (and in local segments
  until D7 retention removes them). A single store then holds the only copy; a store that later loses objects loses
  those bodies unless another store holds them, and coverage reports the loss as a gap. Mitigation: stripping needs
  every configured store to hold a checked copy; two independent stores, or bucket versioning or object lock, are
  recommended; off by default.
- **Joining and repair with D11.** Peers cannot catch up below a stripping node's body cursor: new nodes join from a
  checkpoint, and until read-back (M7) exists, from-genesis replay and D9 repair need a peer that keeps every body (D11);
  `storage.archive-peers` must name such nodes.
- **Stripping stalls (D11)** with no anchor, at a gap, with no store, or during a store outage; RocksDB then grows as
  without D11, and status shows the height and why. Safe by design (H11), visible in status.
- **Stated differences of a D11 node.** No block, id, root or proof changes. It serves no catch-up and no bodies below
  its body cursor, and its L1 evidence scan treats heights at or below the body cursor as settled, exactly as on
  `prune-history` (`framework/cardano/.../AppChainSubsystem.java:951-960`): horizon rule 1 keeps them below an L1
  anchor less `retention.keep-blocks`.
- **Strip load on the runtime executor (D11).** The retention tick shares one thread with block proposal; a tick
  stops after 1,000 blocks or about 250 ms, and T20 checks proposal latency with a backlog of cold large blocks
  (measured in PR #249, r16b; gates: a proposal's maximum wait ≤ max(baseline maximum, slowest tick) + 200 ms, its
  median wait ≤ 2 × the baseline median + 25 ms).

## 11. Related findings (out of scope)

- **Fast sync.** Sync from genesis re-executes every block; at the benchmark's serial apply rate, a year of 96/s
  history takes roughly 2–3 months on a new node. A verified state snapshot plus later blocks is the usual fix; the
  archive's snapshots are a natural base. A later ADR. Automated snapshot restore is a separate ADR (ADR-077, in
  progress).
- Block data is the larger part of an `archive` node's growth once trie history is gone (§7).
- **DuckLake over the archive: not planned (maintainer, r12).** r14 removes Parquet from the archive, so a DuckLake
  catalog (which registers existing Parquet files) or SQL over the archive would first need a Parquet export: an
  optional read-side tool, gated on shipping the extension for offline use (yano#137). Correctness never depends on
  one.
- **Lever 5 and catch-up.** Lever 5 is the optional D11 (r13). Joining nodes start from a ledger checkpoint by default
  (maintainer, 2026-12-17, option C); fast sync from a verified state snapshot (above) stays a later ADR. Read-back
  (option A: a node replaying from genesis takes the bodies of stripped heights from the archive, checked against the
  trusted stubs) is an operator option the maintainer approved; it is milestone M7 after M5, off by default, with
  archive reads kept off the validator's serving paths (D11). Until then, from-genesis replay on a chain where every
  body holder strips needs a peer that keeps every body (accepted for M5).

## 12. Open questions

- **Q1. Default tier.** Lean: keep `archive` as the default; it now prunes trie versions but loses no history.
- **Q2. Capture method.** **Resolved in r2: capture at commit** (D3), from M0's measurements.
- **Q3. Default `retain-heights` on `archive`.** Lean: the larger of 1,000 heights and two `segment-max-seconds` of
  blocks, so unsealed heights stay provable from the node while the archiver is healthy (proofs against anchors are
  covered by I14; older heights come from the archive). `prune-proofs` keeps 10,000.
- **Q4. In-process sealing and folding.** Lean: in-process with D6's limits; a separate process only if T9, T10 or T14
  show a problem.
- **Q5. Block bodies in the archive.** **Resolved in r13: the optional D11** (maintainer, 2026-12-17): off by
  default, stub level first (header-only deferred until T19), joining from a checkpoint by default, read-back
  optional in M7 (D11).
- **Q6. Defaults** for `segment-heights` (10,000), `snapshot-every-heights` (100,000), `queue-max-mb` (16,384):
  fixed by T4 and T10. **`snapshot-every-heights` resolved in r16: it stays 100,000** (maintainer; D5); the others
  stay with T10.
- **Q7. Encryption.** Lean: the bucket's encryption at rest and private access; no archive-level encryption in v1.
- **Q8. A public history endpoint.** Lean: `appchain history serve` is the operator's choice;
  `storage.history.public-url` only advertises it.
- **Q9. Optional query index** (budget lever 3). **Resolved in r11: the index stays** (maintainer); lever 4 is not
  taken either (§7).

**Points needing a maintainer decision (r16b, from M8, PR #255).**

- **Q10. The revision D5's trigger calls for.** The candidate is D5's incremental verify. The trigger is taken as
  fired. Evidence (T4, `adr/benchmarks/076-m8/T22-T23-T4.md`): materialization, on a laptop, took 154.9 µs an entry
  at 3,000,100 entries (465 s, contended with the benchmark's other runs) and 372.7 µs an entry at 11,000,100
  entries (the snapshot at 10 M heights, 1 M accounts: 4,100 s, 68 minutes; alone among the benchmark's own runs,
  with other builds on the machine at a load average of about 5); the scratch trie reached 34 GB. `verify` is
  estimated from materialization, not measured. Year 5 at one block a second is 157.7 M heights, about 158.7 M
  entries, so a per-snapshot `verify` takes about 16.4 hours at that rate, above half the default interval (about
  14 hours). It is taken as fired because the cost per entry rose 2.4 times from 3 M to 11 M entries and year 5
  holds 14 times more entries. Per D5 this does not block M8. When to schedule the revision is open; this ADR does
  not design it.
- **Q11. Low snapshot intervals.** At 5,000 the manifests total about 560 GB over ten years and grow with the square
  of chain age (106 GB in year 10 alone; largest manifest 17.8 MB at year 10; §7, T23). Nothing enforces the 64 MiB
  manifest read cap (D5); at one block a second it is reached after about 373 years at the default, 37.7 years at
  5,000, about 7.5 years at 1,000 and about 9 months at 100, after which later snapshots cannot be read from a store.
  Options: leave it as documented; add an operator warning for low intervals; set a floor on
  `snapshot-every-heights`.
- **Q12. Commit throughput and meta-column tombstones (pre-existing, outside this ADR).** In M8's benchmark (the
  ledger on a RAM disk, blocks committed back to back), each ledger commit's range deletes of consensus records left
  tombstones in the meta column family, and commit throughput fell from about 1,000 (a figure from PR #255's
  description) to about 170 heights a second within 100,000 heights, until the benchmark compacted that column
  family every 10,000 heights. Not measured at production block rates; not caused by the archive. Open: a separate
  investigation of the hot commit path.

## 13. Pinned references

- ZSTD: `io.airlift:aircompressor-v3:3.17` (Maven Central, the latest release when checked on 2026-12-17; targets Java
  25; pure Java `ZstdJavaCompressor`/`ZstdJavaDecompressor` only). Checked and not chosen:
  `com.github.luben:zstd-jni:1.6.0-2` (any level; native, its Linux builds link glibc, no musl build) and
  aircompressor-v3's `ZstdNativeCompressor` (any level through a bundled glibc libzstd). M6 pins it and ships it with
  Yano X (the Yano host does not carry it; D8).
- r14 POC (§1.3a): libzstd 1.5.6 through python-zstandard; aircompressor-v3 3.17 on JDK 25.0.2.
- DuckDB JDBC `org.duckdb:duckdb_jdbc:1.5.5.0` was the archive's Parquet engine in r1–r13 (M1 pinned it,
  `compileOnly`); M6 removes it from the archive.
- Benchmark evidence: 250 M/month benchmark, December 2026, build `248ba30f3`, column-family breakdown of node `c`
  (`yano-x-drill-evidence/bench250/analysis/storage-breakdown.md`).
- M0: `adr/benchmarks/076-m0/RESULTS.md` at `3f1f45827`.

## Revision history

- **r1** (2026-12-16): initial proposal.
- **r2** (2026-12-16; responds to the Fable review and the Codex review of `98336c05c`, Codex triaged by Fable, and
  to M0):
  - M0 → §1.3, §7: measured write-record, snapshot, diff and rebuild costs; `adr/benchmarks/076-m0/RESULTS.md`.
  - F1, C1, C2, C11 → D3: the trie-diff exporter and its pruning gate are replaced by write records captured at commit
    into `app_state_changes`; trie pruning is independent; queue trim and gap record in one batch; H2 rewritten;
    Q2 resolved.
  - F2, C4 → D2: rows keyed by path with the full key, no `Full`-entry limits; digest over canonical
    `[path, key, value]`; T16.
  - F3, C12 → D7: keys under `v1/<namespace>/history/`, optional `list` and authenticated `get`, bucket-only reading
    through the manifest chain; T12.
  - F4 → D7: retention never deletes fold inputs.
  - F5 → D1, D5, D9: no node trie walk; base is the empty trie at genesis or imported files.
  - F6, C7 → D3: the queue is bounded by bytes and free space, never the trie; trimming does not wait on the archiver.
  - F7, C9 → D8: disk-backed rebuild with a net-delta fold and a final root check; per-request checkpoints in `serve`.
  - F8, C8 → §3, D8: named trusted-root sources; `verify` checks every height against its trusted header root; T6.
  - F9 → D4, D6: no catalog database; DuckDB only as an in-memory Parquet writer and fold engine; load failure is
    `FAILED`, not a start refusal; threads joined before close.
  - F10 → D6, H10, T17: start checks.
  - F11, C5, C10 → D1: new startup rule, `classic-jmt` behaviour, genesis base.
  - F12 → T10, T18: at least 1 M accounts.
  - F13 → §1.1 (written vs reached nodes), D2 (path and key), D4/D5 (part caps), H5 ("named"), D4 (per-chain memory).
  - C3 → D1: neutral entry gate on the pending anchor-pin follow-up.
  - C6 → D4: fsync and directory-fsync order before the queue is deleted.
  - C13 → D9: gaps filled by a replay archive node, not by seeding replay from a Parquet snapshot.
  - C14 → D5, §7: snapshots include per-block entries; parts and retention.
  - Maintainer goal → goal 6, §7: disk budget with what counts, the estimate, the levers; T18.
- **r3** (2026-12-16; responds to the Fable review and the Codex review of `e553364e2`):
  - F14, Codex P1-2 → D4, D6, H2, H10, T17: the archive start is durable; at start every uncovered range since it (tier
    switched away and back, lost or restored directory, deleted segment) gets a gap record and `DEGRADED`.
  - Codex P1-1 → D4, H2, T7: seal in a temporary directory, fsync, rename, fsync `segments/`, then `DeleteRange`;
    recovery removes exactly a complete segment's range from the queue.
  - Codex P1-3 → D5, D7: local deletion needs a verified copy in a store, and never removes fold inputs, the newest
    verified snapshot or its predecessor, or the base of an interval that does not start at genesis.
  - F16, Codex P1-4 → D4, D7, D9: continuity by height range and roots, no predecessor digest; overlapping segments
    allowed; `<id>` suffix in names; imported repairs join without rewriting anything.
  - Codex P1-5, F15 → D3, H6, T9: when the queue is full or space is low, new heights are not captured (gap record in
    the commit batch) instead of trimming; exact byte counter; the queue's stall triggers are disabled; records in
    4 MiB parts; a serialization failure becomes a gap, never a failed commit.
  - F17 → D5: `appchain history verify` owns snapshot verification; deletion waits for it.
  - F18 → D4, T7: rows streamed to 64 MB Parquet parts.
  - F19 → §7, T18: lever column as ranges from M0 at 1 M accounts; 1.5 TB likely needs lever 4; M4 reports, the
    maintainer decides.
  - F20 → D4 and Q3 (`PENDING` bound, window default), H9 (same release), T7 (identical rows), T4 (materialization
    timed separately), D3 (record parts), D5 (fold growth).
  - Codex P2 (path column) → D2: the path is derived from the key, not stored (about 129 B per payment saved).
  - Codex P2 (capture cost before finality) → D3: `prepare()` takes ownership of the map, no copy; only the winning
    commit serializes; T1.
  - Codex P2 (offline replay, no-op digests) → D3, H9, T13: capture only in the engine's commit paths; H9 within a
    release.
  - Codex P2 (query ahead of its base) → D8: the base is the newest snapshot `S ≤ H`, materialized per base in an LRU.
  - Codex P2 (seal reads) → D4: one RocksDB snapshot per seal, every height checked.
  - C4 → D2: keys of any length the MPF backend accepts.
- **r4** (2026-12-16; Fable approved r3 `9599fe47c` with P2 notes; Codex reviewed r3, triaged by Fable):
  - F21 → D7: folded snapshots are derived data, deleted beyond `snapshot-keep` with or without a store; only segments
    and pinned bases need a verified store copy before deletion.
  - F22 → D6, T9: the pre-capture check reads RocksDB only (`history/sealed-through`); manifest reconciliation runs on
    the sealer thread and never delays a commit; it also closes gaps that imports cover.
  - F23 → D2/D5 and §7 (order by key), D3 (resume hysteresis, free-space timer, memtable stall caveat), H6, D4 (a
    segment never spans a gap; `sealed-through` advanced with the `DeleteRange`), D9 (the node closes imported gaps).
  - Codex r3-1 → D4: recovery fsyncs `segments/` again before deleting a recovered range.
  - Codex r3-2 → D3, H6, T9: the queue keeps RocksDB's default stall triggers (r3 disabled some); T9 measures commit
    latency while filling, full and sealing.
  - Codex r3-3 → D3, T9: admission counts the incoming record's size; a stale or missing free-space sample counts as low.
  - Codex r3-4 → D4, T7: recovery deletes a queued range only when the segment's per-height digests match the queued
    records.
  - Codex r3-5 → D3: the byte counter is charged after the durable write and recounted every minute.
  - Codex r3-6 → D3, T7: a record is fully encoded before any part enters the batch.
  - Codex r3-7 → D6: uploaded segments count as covered; `history/start` is written once.
  - Codex r3-8 → D7: deleting a sole copy needs every configured store to hold it.
  - F24 → D3: the periodic counter correction uses `GetApproximateSizes`, not a scan of the queue.
- **r5** (2026-12-16; Fable approved r4 `3232ba745`; Codex reviewed r4):
  - F24 → D3 (recorded above).
  - Codex r4-1 → D3: the queue column family's L0 and pending-compaction stall triggers are disabled again, so it alone
    can never stop the database's writes; physical size is bounded by the queue bound and a `CompactRange` after each
    sealed `DeleteRange`.
  - Codex r4-2 → D6: reconciliation never edits a gap record; it writes `history/gap-covered/…`, so a commit extending
    a gap concurrently is never lost.
  - Codex r4-3 → D6: remote coverage requires every part listed at its manifest size; an upload marker alone is not
    coverage.
  - Codex r4-4 → D3: records above `max-record-mb` become gaps; encoding uses one 4 MiB buffer after every check.
  - Codex r3-4 (residual) → D4: recovery recomputes each height's digest from the segment's change rows.
- **r6** (2026-12-16; Fable approved r5 `c732b4937` with P3 notes; Codex reviewed r5):
  - Codex r5 P1-1 and P1-2, F25 → D3, D6, D9, H2, H10, T17: **coverage is computed, not stored.** A height from the
    archive start to the tip is covered if it is in the queue or in a present segment; anything else is a gap. Gap
    records and `gap-covered` records are removed; skip notes only explain gaps. A lost segment or lost repair becomes a
    gap by itself, and an import closes one by being present; there is no writer to race.
  - Codex r4-4 residual, F28 → D3: the exact encoded size, framing included, is checked first; encoding runs after a
    `WriteBatch` save point and rolls back on failure.
  - Codex r4-1 residual → D3: the memtable-count stall is shared by every column family and accepted (Fable's triage:
    a tuning choice, T9 decides).
  - F26 → D3: `DeleteFilesInRange` plus a non-exclusive `CompactRange` limited to the deleted range.
  - F27 → D3: an exact counter, uncharged if the commit's write fails; no periodic correction.
  - F28 → D6: the store is listed in full at start, then only for segments missing locally.
- **r7** (2026-12-16; Fable approved r6 `a26d20727` with a P3 note; Codex reviewed r6):
  - Codex r6 P1 → D4: `history/start` is written in the batch of the first block committed in tier `archive`, even
    when that block's record is not captured, so a skipped first height is reported as a gap.
  - F29 → D6: coverage uses in-memory queued height ranges (rebuilt once at start), never a scan of queued values;
    coverage means presence, not validity.
- **r8** (2026-12-16; aligns the text with the M1b implementation review):
  - D4: recovery compares one height at a time, fsyncs the matched segment before removing the queue range, and deletes
    a mismatching segment only after proving the queue holds a complete replacement; queue errors keep the segment.
  - D4, H6: Parquet parts are at most `min(64 MB, memory_limit / 8)`; `memory-limit-mb` ≥ 4 × `max-record-mb`; the
    sealer holds per-segment summaries only.
  - D3: the conformance harness captures into its own stores to compare digests (T13).
- **r9** (2026-12-17; records the remaining M0 measurements, RESULTS §7–8):
  - T3: DuckDB 1.5.5.0 writes Parquet offline on Linux x86-64 and arm64 (glibc); on musl it is never loaded (D4, §10),
    because on Alpine arm64 it crashes the JVM.
  - T11 → D10: the trained dictionary gains 11.8 % (< 15 %) and is dropped; the block-data families use plain ZSTD with
    16 KiB blocks (11.2 %, less compaction CPU). §7 updated with measured figures: ~765 B / ~2.3 TB a year, 2.0–2.1 TB
    with levers 2–3; 1.5 TB needs lever 5 (Q5) together with levers 2–4.
  - Fable's r9 notes: lever 5 necessary but not sufficient (§7); lever 3 at about 71 B under D10; latency platform
    stated; musl is detected from the running process's mappings, so a glibc host with musl installed is not refused.
- **r10** (2026-12-17; aligns the text with the M2 implementation review, Fable with Codex triaged):
  - D5: the fold applies rows into a temporary RocksDB and merges with the base in key order; DuckDB only reads and
    writes Parquet; snapshot parts at most `min(512 MB, memory_limit / 8)`; a fold respects `min-free-mb`; `bad`
    snapshots are not folded from, a later match clears the marker, and a missing trusted root marks nothing.
  - D5, D7 rule 3: the pinned base is computed from coverage, not from the manifest; the verified snapshot's base is
    kept; `bad` snapshots do not count toward `snapshot-keep`.
  - D4: marker layout. §3, D8: node trust uses the node's committed headers; anchor trust and the full Q-A package
    move to M4; `serve` is one rebuild at a time with 503 when busy; the tool reuses the host's jar.
  - H6: snapshot part bound, shared `memory_limit` of a fold, temporary RocksDB caches; no per-height digests in the
    folder either. T4: M2 exits on 1 M measured plus a 10 M extrapolation; the default interval comes from M4.
  - Round 3: the pinned base is every snapshot after a gap (not only the oldest); a fold checks free space by bytes;
    a `bad` snapshot is refolded from an older good base after retention deletes it.
- **r11** (2026-12-17; maintainer decisions on the budget):
  - §7, Q9: levers 3 (optional query index) and 4 (replay marker outside the trie) are not taken; the query index stays.
    §7 gives the expected sizes for year 1 and year 2, with everything local and with write records in object storage;
    the second needs a regular `verify` (D7 rule 2). Lever 2 is stated as not implemented. Goal 6 and T18 updated.
  - §11: DuckLake as a future read-side catalog over the archive, gated on yano#137; catch-up options if lever 5 ever
    moves block bodies out of RocksDB.
  - Status: M2 is PR #233.
- **r12** (2026-12-17; maintainer directions): §11: DuckLake is not planned (optional read-side tool later only if it
  brings a concrete benefit); if lever 5 is taken up, fast sync from a state snapshot is the default way to join and
  archive read-back an operator option (Q5).
- **r13** (2026-12-17; maintainer decisions on lever 5, kept to the simplest design):
  - D11: optional body archive, one setting `storage.history.archive-bodies` (off by default; `archive` tier on an MPF
    chain with at least one store). The sealer writes each height's full messages into a body part of the segment; the
    existing body-stripping tick strips to the minimum of the anchor horizon, the sink cursors and the contiguous
    height whose segments are verified (`verify`'s segment marker, which now checks bodies) and held by every store
    (D7 rule 1). `stripBodies`'s stub stays local; proofs, indexes, receipts and exits never need the archive. No
    `retention.enabled` (removed by ADR-071 M6); the archive tier accepts a body cursor with the setting (D1).
    Joining from a ledger checkpoint by default; read-back left to a later revision; header-only deferred until T19.
  - H11, T19, T20, M5 (stacked on M3; entry gate T19). §2, §3 (archived bodies untrusted; they leave the node, Q7),
    D1, D2, D4, D8, D10, §5, §7 (lever-5 row: about 1.0–1.3 TB a year of RocksDB, an estimate), §10, §11, Q5 resolved.
- **r13b** (2026-12-17; Fable's net list on the Fable and Codex reviews of r13 `6ce7ca1a2`):
  - P1 → D11, H11, T20: no marker gates the strip; the node checks a segment's body part against its own `app_blocks`
    and the stored objects' checksums against the manifest; `verify` and `block` keep read-side checks. §7 and §10
    drop the "needs a regular `verify`" caveat for stripping.
  - P1 → D11, §10, T20: a tick strips at most 1,000 blocks; it shares the runtime's single-thread executor with
    `proposeTick` and `catchUpTick`, and stays there.
  - P2 → D11: a store counts only after this node checked the checksums (own verified upload or authenticated read),
    never by a size listing; the reader matches the trusted node's stubs in count, order and every field, then the
    id and the scheme's proof check, reusing `EvidenceVerifier`'s message checks.
  - P2 → goal 2, D1, D9, H7, D11 Joining: a D11 node serves catch-up only above its body cursor; replay and repair
    need a full-body peer; `storage.archive-peers` names full-body nodes; one plain `archive` or `prune-proofs` node
    per chain recommended.
  - P2 → D4, D11, §7, T19: the body part is records `(height, ordinal, message)` in the segment's format; 183 B is an
    estimate T19 measures.
  - P2 → D7 rule 4, D11: archived-through is recomputed on every pass and may go down; stale values are ignored; D7
    keeps local segments above the body cursor.
  - P2 → D11, §10: stated differences (catch-up and bodies below the cursor; the L1 evidence scan's settled heights,
    as on `prune-history`).
  - P3 → D11: the switch is one way; no store means `DEGRADED` and no strip rather than a start refusal; no anchor
    holds stripping; a `file` store on the node's volume; status fields; oversized records.
  - Rulings: full-body peer accepted for M5; joined nodes strip after the shared-prefix or import step; two stores
    recommended, not required, plus bucket versioning or object lock; T19 gates M5 and runs before any D11 code.
- **r14** (2026-12-17; maintainer approved a simpler format; POC on M0's data):
  - D4: segments and snapshots are canonical CBOR records (`[height, entries]`, block rows, D11 body records,
    `[key, value]`) in chunks of at most 16 MiB uncompressed, one ZSTD frame each; a record is never split. The
    manifest gives each chunk's uncompressed SHA-256 (the content identity, equal on every node) and its compressed
    size and SHA-256 (the stored object), plus the codec version. Windows are aligned to `segment-heights` (default
    1,000) with no early seals; `segment-max-mb` and `segment-max-seconds` are removed. Parquet through DuckDB is
    rejected.
  - Compressor: aircompressor-v3 3.17, pure Java, at its single level 3 (checked on Maven Central and in its
    sources; measured on the POC chunks: ~197 B per payment against 194.6 B at libzstd level 9). zstd-jni and
    aircompressor's native path take any level but bring glibc-only native code.
  - §1.3a (POC results), goal 1 (~197 B), D2, D5 (fold without DuckDB; ~195 B per account), D6, D8, D9, D11 (the
    node-side check compares hashes computed from `app_blocks`, no file read), H6 (memory by chunk; no native
    library), §7 (~740 B and ~2.2 TB with everything local; lever 2 moot), T3 (codec portability), T6, T7, T9, T16,
    M6 (the format PR, stacked on M3; M4 and M5 stack on it), §10, §11, Q3 (two windows), Q6, §13.
- **r15** (2026-12-17; Fable's net list on the r14 reviews, Codex findings E1–E8):
  - D11 node-side check (E1, E3): r13b's rule restored. Once per segment per process run the node reads the local body
    chunks, checks each chunk's compressed SHA-256 and decoded identity against the manifest, and compares record by
    record with its own `app_blocks` above the body cursor only; nothing persisted, no case for segments it sealed.
    The sealer decodes each chunk it wrote and checks its identity before the rename (D4).
  - Fresh store check (E2): when a segment first enters the strip horizon the sealer thread re-checks its body objects
    in every store by compressed checksum; D7's local delete of that segment uses the same check (D7 rule 4, H11).
  - Sealing (E4, E6, E7): r13's rule restored (`segment-heights` 10,000, `segment-max-mb`, `segment-max-seconds`; no
    alignment). Archives compare per height by D2's digest and bodies per record, not by chunk bytes; the uncompressed
    SHA-256 stays as the decode check and recompression identity. D4 "Unsealed heights" notes `PENDING` and
    `LAGGING` during catch-up or sealer lag. Q3, Q6 and T7 back to r13's text; M6 is format-only; §7 fixed costs.
  - Tick budget (E5): 1,000 blocks or about 250 ms, checked between blocks (D11, §10); T20 measures proposal latency
    with cold large blocks.
  - Packaging: the host `yano.jar` (Yano 0.1.0-pre23-a865ade) has no aircompressor, so M6 ships `aircompressor-v3`
    for the node plugin and `tools/lib`, about 5 MB in the JVM ZIP (D8, M6, §13).
  - Wording (E8): uploads, D7 and D11 check by compressed checksum, coverage lists by size, and a damaged object is
    found by `verify` or on read (D4, D6, H3).
  - T20: a partial strip then a restart resumes; a damaged frame the node wrote itself; a store losing an object
    before the strip.
- **r15b** (2026-12-17; Fable's r15 review with Codex F1–F2): D7 rule 1 re-checks every store immediately before a
  sole copy is deleted locally, and rule 4 keeps only "not above the body cursor" (F1); D11's node-side check fetches a
  segment with no local copy whole into the local archive first, then checks it like a local one, so a node joined
  through a shared prefix can strip and keeps a local copy until D7 allows the delete (F2; Codex G1); D8
  states that Central gains a POM dependency and no bytes; D4's `segment-max-mb` unit is queued record bytes.
- **r15d** (2026-12-17; M3 implementation review): D6 lists each store at a fixed interval, not only for segments
  missing locally, so a store that loses or regains an object is noticed without a restart.
- **r15e** (2026-12-17; M6 implementation review, Fable with Codex N1–N8): the snapshot manifest drops the per-chunk
  first key, which no reader used (D4); a write-record chunk's decoded first and last height and record count must
  equal its manifest entry, so recovery keeps the queue otherwise; a manifest listing a chunk larger than its frame
  bound is unreadable; a segment that fails `verify` loses its verified marker; `appchain history verify` checks every listed file by
  compressed size and SHA-256 before it writes a verified marker; `max-record-mb` is at most 1,024 (D3);
  `aircompressor-v3` ships once, inside `yano.jar`, which `appchain history` always loads (D8); an archive in the
  earlier format is not read and shows as gaps, so a preview node upgrading removes it or redeploys.
- **r15f** (2026-12-17; M4 implementation review, Fable with Codex): D8 writes `prove`'s flags as implemented
  (`--trust <node-url>` with an optional `--anchor`); §3 states that the anchor comes from the trusted node's
  L1-confirmed records, never a rolled-back one, and that the tool does not read L1.
- **r15g** (2026-12-17; maintainer, with Fable's consistency check): read-back (option A) becomes milestone M7 after M5, optional and off by
  default, with joining from a ledger checkpoint (option C) still the default. A node replaying from genesis past a
  strip horizon takes stripped bodies from the archive, checked against the trusted stubs, so it no longer needs a
  full-body peer; no archive reads go on a validator's serving paths. T21 tests it.
- **r15h** (2026-12-17; T19 measured, Fable reviewed): §7's lever-5 row becomes 259 B per payment, ~0.78 TB a year
  (estimate was 330–430 B); the stub is 35 B and the body part 315 B; with everything local D11 costs about 38 B per
  payment more than full blocks; each store grows ~1.58 TB a year under lever 5; write records measured 202–210 B. The
  M5 gate passes.
- **r16** (2026-12-18; maintainer decisions after the M4 qualification found snapshot growth, §1.5):
  - D4, D5, D7, D9, H5: per-block entries move into append-only entry parts (`entries/<from>-<to>-<sha>.zst`), written
    once by the fold of their interval and referenced by later manifests by path and SHA-256; snapshots keep their own
    state parts. The reader merges both in key order and a snapshot still verifies as a whole against `stateRoot(S)`.
    A part is deleted only when no kept manifest references it (retention collects under the import lock); upload
    sends each part once per store; `verify`, import, D7's checks and `bad` markers cover referenced parts.
  - §1.5, §7: r15h's snapshot bytes in a store grew with the square of chain age (~0.58 TB in year 1, ~10 TB in year
    10 at the default, 1 M accounts; 106 B per entry is an estimate); r16's are ~0.06 TB a year at 1 M accounts and
    ~0.6 TB at 10 M. Local snapshots share the entry parts.
  - D5, T4, Q6, §10: `snapshot-every-heights` stays 100,000. An old-balance proof is an offline, rare auditor
    operation of minutes to hours; the qualification's T4/Q6 figures are recorded; lowering the interval costs one
    account part per snapshot in every store. T4's 10-minute target is removed.
  - D8: the net delta skips deletes of keys absent from the base (no-ops; the replay-window markers created and
    deleted inside the delta).
  - §9: M8 (stacked on M5) with T22, T23 and an uncontended T4 re-run. D1, D11: at least two nodes per chain keep
    every block. §11: automated snapshot restore is ADR-077 (in progress).
- **r16a** (2026-12-18; Fable's rulings on the Fable and Codex reviews of r16 `bc3b5f21e`):
  - R1 → D5, D9, T6: a missing, wrong-size or corrupt entry part is a damaged file, not a `bad` snapshot. `verify`
    lists every readable manifest, refuses and names the part; it is restored in place by name and SHA-256 from a store,
    by import, or from the segments. `bad` is for root mismatches only; a pinned base stays pinned with its healthy
    parts.
  - R2 → D5, D7, H5, T7, T12: local entry parts are never deleted (about 3.3 GB a year); the collection, D7 condition 5
    and the import-lock coupling are removed; a fold redone reuses the parts under the same names.
  - R3 → D5, T22: two stream rules replace the net-delta rule. Reading: state parts hold no entry key; entry parts
    hold exactly consecutive `blockKey(H)` over `from..to` and their row count, and cover `1..S`. Fold: each height's
    write record holds exactly one entry-key write, a put of `blockKey(H)`.
  - R4 → D5, D9, T7: `entries/` is fsynced after the part renames and before the snapshot directory's rename, in fold
    and import.
  - R5 → D7, T12: an entry part is skipped on upload only when its marker exists and the store listing has it at its
    size.
  - R6 → §1.5, D5, §10, T4, M8: the disk-rate figure (about 11–21 hours at year 5, contended) next to M0's;
    `verify` and import's check grow with chain age; M8's T4 records materialization and per-snapshot `verify` at two
    chain ages; a revision (incremental verify, with its two open points) follows if year-5 `verify` would exceed half
    the interval.
  - R7 → D4, §7, T23: "flat" is the payload; manifests repeat the part list, a quadratic term (negligible at 100,000,
    hundreds of GB over ten years at 5,000); T23 measures manifests and the 64 MiB cap.
  - R8 → D8, T4: the delta also holds one entry put per height and each net delete costs a lookup; the saving is the
    avoided writes; the skip is in `TrieWriter.add` only and is dropped if T4 shows no gain.
  - R9 → D5: a fold checks that S₁'s referenced parts exist at their sizes before reusing the list.
  - R10 → M8: a fresh archive directory and store prefix; a pre-M8 snapshot manifest is refused at start by name; no
    migration of pinned bases (preview).
  - D9 (coordinator, after the qualification): the replay node is a non-member follower (PR #243); on a
    static-membership chain after an admin-API membership change it joins from a member snapshot taken after the
    latest change, not from genesis (user guide §14.2, PR #244); governed chains are unaffected.
  - Fable's P3 notes on r16a (approved): "the entry prefix" (`KEY_PREFIX`) replaces "reserved prefix" in D5 and T22;
    the folder rewrites a damaged part from local segments, else status names it and the operator imports it; the
    trigger is judged on M8's uncontended figure and does not block M8's merge; on a static-membership chain a gap
    below the latest admin-API change is recovered only by import (D9, H7).
  - Codex round 2 on r16a, Fable's wording: import restores missing or damaged referenced entry parts in place with
    or without a gap (D9, T6; M8 work, not today's import); a refused snapshot loses its `verified` marker, pins
    depend on `bad` only (D5); the single-put check applies in fold, `verify` and import's check (D5, D9); scans keep
    per-snapshot summaries, never entry-part lists, and T23 records peak heap (H6, §7, T23; M8 work); a gap at or
    below the latest admin-API membership change on a static-membership chain is refilled only by importing earlier
    segments (D9, H7, §10).
- **r16b** (2026-12-18; follow-ups from PR #249 at `9ae97b316` and M8's measurements from PR #255 at `44afedf74`,
  `adr/benchmarks/076-m8/T22-T23-T4.md`; text only):
  - PR #249 → D3, D6, H2, H8, T9: `POST …/admin/history/drop-unreadable {from,to}` (privileged) drops queued heights
    whose own parts are none or do not decode whole (a damaged neighbour never counts), one drop at a time, in one
    synced batch with the skip note `dropped-unreadable`; the byte counter drops by exactly the bytes deleted, or by
    nothing if they cannot be measured; the range is a `DEGRADED` gap until import fills it; RocksDB
    file damage still means restoring the ledger.
  - PR #249 → D11, T20: a coverage pass has a 15 s budget for unchecked segments, so a large backlog is checked over
    several passes, each continuing from the memoized checks.
  - PR #249 → D8: `serve` returns `prove`'s Q-A package; `&anchor=<height>|latest` (400, 404, 409).
  - PR #249 → T20, §10: measured by `adr076T20Benchmark`, not part of `test`; ticks of at most 1,000 blocks in about
    250 ms; gates on a proposal's wait: maximum ≤ max(baseline maximum, slowest tick) + 200 ms, median ≤ 2 × the
    baseline median + 25 ms; commit time gated by its median only.
  - PR #249 → §11: the `LiveStateCostBenchmark` T16 fixture bullet is removed (fixed). The D9 static-membership
    caveat from the PR #244 review was already in r16a's D9 and is unchanged.
  - M8 → D8, T4, T22, §10, M8: D8's skip of absent deletes is withdrawn (kept, marked): the skip was slower at +1,
    +1,000 and +10,000 and 1.5 % faster at +99,999, in runs whose identical base materializations differed by 48 %;
    `TrieWriter` is unchanged. T22's last clause and T4's "with D8's skip" are removed; the skip bullet no longer
    cites H3 and H4, and T22 now cites H3 and H5.
  - M8 → D4, D5, §7: at 100,000 a fold writes two entry parts (100,000 entries of about 168 B raw exceed the 16 MiB
    chunk bound); a manifest grows about 285 B a part, 570 B a snapshot at the default and 282 B at 5,000; ten years
    of manifests are about 2.8 GB at the default (not about 1 GB) and 560 GB at 5,000; D5 states the 64 MiB manifest
    read cap as a bound. The manifest's `rows` counts state-part rows only (D4).
  - M8 → §1.5, D5, §7, §10: T22's synthetic account shape (one 36-byte key and 100-byte value per account) gives a
    104.8 MB account part beside the 174 MB measured on payment state (M4 qualification), and a per-block entry is
    107.6 B (estimate ~106 B); the payload is 0.036–0.06 TB a year at the default and 0.66–1.1 TB at 5,000 (T22
    shape / payment state), flat with chain age; entry parts 3.39 GB a year.
  - M8 → §1.5, D5, §10, T4, Q10: D5's trigger is taken as fired (materialization at 372.7 µs an entry at 11 M
    entries; year-5 `verify` about 16.4 hours at that rate, above about 14 hours); materialization of the
    10 M-height snapshot took 68 minutes, replacing "about 7 minutes per snapshot early on". Scheduling the
    incremental verify is open (Q10), not designed here.
  - M8 → D5, D7, T6: the folder rewrites only a missing or wrong-size part; same-size damage is caught by `verify`
    and restored by import; a part lost after its local segments were deleted, before any snapshot referencing it
    reached a store, holds the fold until the segments are copied back.
  - M8 → D5, H3, T6: a snapshot refused for an entry part is skipped for that query only; a root mismatch excludes it
    for the `serve` instance's life.
  - M8 → D9, T7: import fsyncs `entries/` before any snapshot rename whenever it installs a snapshot, whether or not
    it staged parts.
  - M8 → T22, T23, §7: results recorded (a directory store stood in for MinIO; the 5,000 run extrapolated from
    10,000 accounts); peak heap recorded (H6).
  - §12: points needing a maintainer decision added as Q10 (schedule D5's incremental verify), Q11 (a stronger
    warning or a floor for the 5,000 interval) and Q12 (commit throughput and meta-column tombstones, pre-existing,
    a separate investigation).
  - **r16b round 1** (Fable: changes requested; Codex: 3 P2, 5 P3; PR #255 re-pinned to `44afedf74`, docs-only on
    `fb382e1d9`):
    - Fable P1-1 → §1.5, D5, §7, §10, T23, history: 104.8 MB is T22's synthetic account shape (one 36-byte key and
      100-byte value per account), not a correction of the 174 MB measured on payment state; both are given, and the
      §7 payload column reads T22 shape / payment state (0.036 / ~0.06, ~0.33 / ~0.55, 0.66 / ~1.1 TB a year).
    - Fable P2-1, Codex P2 → §1.5, D5, §10, T4, T22, M8, Q10: materialization is measured and `verify` estimated
      from it (synthetic header roots, no trusted-root comparison); about 16.4 hours at that rate, more if the cost
      per entry keeps rising; the trigger is taken as fired; Q10 states the run conditions; the 465 s run was
      contended with runs B and C; T22 did not check every measured fold's root.
    - Fable P2-2, Codex P3 → D4, D5, §7, Q11: the 64 MiB cap applies to the whole manifest, base included; nothing
      enforces it; horizons at one block a second: about 373 years at the default, 37.7 at 5,000, about 7.5 at 1,000,
      about 9 months at 100.
    - Fable P3 → Q10, Q11, Q12: Q10 is titled "The revision D5's trigger calls for"; Q11 lists the three options;
      Q12 states its conditions.
    - Codex P2 → D11, T20: the pass budget is weighed between heights and can overrun by one height's fetches and
      checks; a height's candidates are tried until the first passes.
    - Codex P2 → T22: a missing part is first rewritten from local segments and, if it matches, the fold goes on in
      the same pass; it holds only when that repair fails.
    - Codex P3 → D6 (gap details for the first 100, `gapsTruncated`, `DEGRADED` counts every gap), T20 and §10 (the
      actual latency gates), T23 (matches §7's formula; projections changed in T22's shape).
  - **r16b round 2** (Fable approved; Codex one P2, three P3):
    - Codex P2 → D11, T20, history: the pass budget is described as `StateHistoryBodyArchive.pass()` applies it at
      `9ae97b316`: before a height with an unchecked candidate, the pass stops after 15 s if an earlier height in the
      pass also had one, even when no new check was made; heights whose candidates are all checked go on. A large
      backlog is checked over several passes.
    - Codex P3 → T22: the flat claim is the fold's own payload; the manifest grows (2,984 B to 59,370 B in run A).
    - Codex P3 → §7, T23: 36.4 GB a year is a projection from run A's 11.56 GB over 10 M heights.
    - Codex P3 → D5, §7: the manifest bound is ≤ 64 MiB; the reader rejects only above the cap.
