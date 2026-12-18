# ADR-077 — One-command node bootstrap from a signed ledger snapshot

- **Status:** Proposed (2026-12-18, r4). Design only; no implementation. r2 answers the Fable and Codex reviews of r1
  (`7d7682931`), r3 the Codex review of r2 (`b2ff0224f`) with Fable's rulings, r4 Fable's approval nit and the Codex
  review of r3 (`1e925ac5b`); see the revision history.
- **Builds on:** ADR app-layer/006 E5.3 (ledger snapshot and restore), ADR app-layer/008.1 I1.7 (the signed snapshot
  manifest and the start-time tip check), ADR-068 D7 and §8 (cutover markers, snapshot resync), ADR-071 D9 (storage
  tiers; "a tier is never raised in place"), ADR-076 (PR #230 at `b5db7f1ef`: D1 tiers and archive start, D7 stores,
  D11 "Joining", whose default is a ledger checkpoint, option C, and §11 "Fast sync … a later ADR").
- **Amends:** the snapshot manifest (D2: per-file sizes, the signed membership schedule, three pruning fields and the
  donor's cutover marker, in place at version 2);
  `POST /app-chain/snapshot` (D3: the node chooses the directory); user guide §14.3 (the manual steps become one
  command; the start-time checks are unchanged).
- **Scope:** the `appchain` CLI (`tooling/appchain-cli`), the snapshot routes of `framework/rest`, and
  `SnapshotManifest`/`AppChainCutover` in `framework/core`. MPF chains (D7). No consensus, block, proof, anchor or
  on-chain change.
- **Base:** `integ/all-2026-12` (PR #224) at `3f1f45827`, the base ADR-076 used. Every path and line below was read
  at that commit unless another commit is named. Anchor and trust code is read on `fix/anchor-canonical-reads`
  (PR #237) at `b0972425e`, which stacks on ADR-076 M4 (PR #236); its implementation milestones stack the same way
  (§9 entry gates). The ADR itself does not need ADR-076's file, so it branches from `integ/all-2026-12` like
  ADR-074–076 do.
- **Numbering note:** 074 and 075 are taken by the open PR #228 and 076 by PR #230. 077 is unused in `adr/` on every
  remote branch, in every pull request title (open or closed) and in every commit message on every remote branch
  (checked 2026-12-18).
- **Preview rule:** Yano X has no production deployment. The manifest and the snapshot route change in place; a
  snapshot written before this change is refused by the new build (take a new one). No compatibility path.
- **Risk:** medium. It decides what a new node trusts when it starts from someone else's files. It adds no consensus
  rule, and every start-time check stays. The risks are a wrong acceptance rule and a long transfer that resumes
  wrongly, not finality or funds.

**Notation.** D1–D10 are decisions, I1–I11 invariants (I8 withdrawn in r2), T1–T20 tests, M1–M4 milestones (M3 cut
in r2), Q1–Q6 questions (resolved in r2). `core/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `cli/` is
`tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/`, `rest/` is
`framework/rest/src/main/java/org/yanoproject/x/framework/rest/`. "Snapshot" means a ledger checkpoint
(`AppLedgerStore.createSnapshot`) with its signed manifest, never an ADR-076 archive snapshot. `H` is a snapshot's
height, `A` the newest canonical L1-confirmed anchor height.

## 1. Context

### 1.1 Today's flow (user guide §14.3)

1. On a donor: `POST /api/v1/app-chain/snapshot {"path": "<new dir>"}` (`rest/AppChainResource.java:1793-1815`;
   unannotated POST, so `PRIVILEGED` by `rest/AppChainAccess.java:13-14`).
2. Copy the directory to `<yano.app-chain.storage.path>/<chain-id>/` on the new node.
3. Copy the donor's `<chain-id>.cutover.json` and write the new member's own marker with `appchain cutover adopt`
   (`core/AppChainCutover.java:971-1012`).
4. Start. The node checks the copy before and after opening it (§1.2).

Every step is manual, and nothing in it is suited to a TB-scale copy (§1.4). ADR-076 D11 made this flow the default
way to join a chain whose nodes strip old bodies, and left fast sync to a later ADR (§11). This is that ADR.

### 1.2 What a restore checks today (read, not assumed)

- **Manifest** (`core/SnapshotManifest.java:60-103`). Written by the snapshotting node over the checkpoint's own
  contents (`core/AppLedgerRuntime.java:4554-4576`, which reads tip, root, epochs and anchor from the checkpoint, not
  the live store). It binds: `version` 2, `ledgerFormat` 5, the column families, `chainId`, `height`, `blockHash`,
  `stateRoot`, the state-commitment identity (schema, profile, format fingerprint, genesis id), `memberEpochsHash`
  (Blake2b-256 of the `member_epochs` meta value), the last anchor, `files` (SHA-256 of every file by relative path),
  `createdAtMillis` and `signerKey`. The detached `snapshot-manifest.sig` is the member's Ed25519 signature over the
  manifest bytes. On #237 (`9a3c9d356`) the last anchor is derived from the checkpoint's anchor confirmation journal
  with `AnchorConfirmations.newestConfirmed`, on the writer and the checker alike.
- **Before opening** (`verifyPreOpen`, `:136-202`, called at `core/AppLedgerRuntime.java:5585-5587`): the signer
  must be in `configuredMembers` (`:158-162`; the configured member list, `core/AppLedgerRuntime.java:687`), the
  signature must verify, the chain id must equal the configured one, and the SHA-256 of every file must equal the
  manifest's map exactly (`:180-188`). It then writes `.restore-in-progress`.
- **After opening** (`verifyPostOpen`, `:211-243`, called at `core/AppLedgerRuntime.java:5613`): tip height, tip
  block hash, tip block chain id, stored state root, state identity, the epochs hash and the last anchor must equal
  the manifest's.
- **On every start** (restored or not): the storage tier must not promise history the store lacks
  (`StorageTierSettings.requireStoreHolds`, `core/StorageTierSettings.java:153-169`, called at
  `core/AppLedgerRuntime.java:5595`); `verifyIntegrity` (`:5598`); the tip block's hash recomputes, its consensus
  context equals the context at its height, and its finality certificate holds a threshold of valid, distinct
  signatures of the membership at its height (`verifyTipCert`, `core/AppLedgerRuntime.java:6445-6504`, called at
  `:5642`); the cutover marker is bound to the store (`:5644`).
- **Marker.** Only after all of that, and after a resync sidecar is imported (`:5649`), does `markVerified`
  (`core/SnapshotManifest.java:277-296`) write `.manifest-verified-v2` and remove `.restore-in-progress`; later
  starts skip the manifest checks. A start that finds `.restore-in-progress` without the marker refuses
  (`:143-148`).
- **Offline check.** `appchain cutover verify-snapshot` (`core/AppChainCutover.java:1130-1153`) runs the same
  pre-open check without writing anything and the post-open comparison on a read-only open.

**Is the state root recomputed?** No. `verifyIntegrity` on an MPF chain
(`core/MpfAuthenticatedStateBackend.java:237-250`) checks that the stored committed root equals the tip block's
`stateRoot` (`AppLedgerStore.verifyIntegrity`, `core/AppLedgerStore.java:1334-1344`) and that a node is stored under
the root hash. No trie node below the root is read or rehashed. The trie's contents are bound only by the per-file
SHA-256 of the signed manifest. A root-reachable commitment verifier exists for the separate
authenticated-snapshots capability (`core/SnapshotMpfIntegrity.java:20-70`, used by
`core/AuthenticatedSnapshotRuntime.java:1304-1310`); it rehashes every
reachable node but keeps a set of every verified node in memory.

### 1.3 What the restored node trusts today

| Fact | Bound by today |
|---|---|
| chain id, state identity | the configuration (genesis) and the manifest |
| file contents | SHA-256 in the manifest, signed by one configured member |
| tip `(H, blockHash)` | the manifest, and the tip's finality certificate |
| membership at `H` | the snapshot's own `member_epochs`, bound by the manifest hash; the certificate is checked against it |
| `stateRoot` | the tip header (certified); the trie below the root only by the file hashes |
| blocks below the tip, outcomes, dedupe set, anchor journal, cursors | the file hashes |

So for a chain whose membership never changed, the tip is quorum-certified against keys the new node already
knows. When membership did change, the keys the certificate is checked against come from the snapshot and are bound by
the signing member's manifest. Nothing compares the snapshot with an L1 anchor or with a node the
operator trusts.

### 1.4 Size

A checkpoint is the donor's whole RocksDB: on an `archive` or `prune-proofs` donor that is every block body, outcome
and index since genesis, which ADR-076 §7 puts at roughly 1–2 TB a year at 250 M payments a month. A
`prune-history` donor's checkpoint holds the live state, every header and certificate (ADR-071 D9 floor) and a
window of blocks. No RocksDB file-size option is set (no `targetFileSizeBase` in `framework/core`), so SST files
have RocksDB's default target size (64 MiB): a 1 TB checkpoint is about 16,000 files. The manifest already lists
each file's SHA-256, which is the natural unit of a resumable transfer. `sha256Hex`
(`core/SnapshotManifest.java:347-354`) reads a whole file into memory with `Files.readAllBytes`.

Measured on the author's laptop (Apple M4 Max, `openssl dgst -sha256` of a 1 GiB file from the page cache): 0.49 s,
about 2.2 GB/s. One hashing pass over 1 TB is therefore at least about 8 minutes on one core; on a server the disk's
read rate bounds it. This is an estimate for planning, not a target.

### 1.5 Is this like Mithril? (checked 2026-12-18)

Pages read on mithril.network on 2026-12-18:

- *Mithril protocol* (`/doc/mithril/advanced/mithril-protocol/`): "Mithril is based on the research paper Mithril:
  Stake-based Threshold Multisignatures"; "By leveraging a stake-based threshold signature scheme".
- *Mithril signer* (`/doc/mithril/advanced/mithril-network/signer`): the signer is "a node that works transparently
  on top of the stake pool operators' Cardano nodes", "responsible for independently signing the ledger state".
- *Certificate chain design* (`/doc/mithril/advanced/mithril-protocol/certificates`): the multi-signature is over
  `H(MSG(p,n) || AVK(n-1))`, the AVK being a Merkle root over `H(STAKE(signer) || VK(signer))`; "The first
  certificate in the chain is known as the genesis certificate", signed with a genesis key; "one can recursively
  verify that the earlier certificate is valid in the same manner"; "A certificate chain is considered valid when
  there is at least one valid certificate per epoch".
- *Bootstrap a Cardano node* (`/doc/manual/getting-started/bootstrap-cardano-node`): `mithril-client cardano-db
  download --include-ancillary`; the client verifies the certificate chain and the digests ("Immutable files have
  been successfully verified with Mithril"). "Ancillary files contain files that can't be currently signed by the
  Mithril protocol" (the last ledger state snapshot and the last immutable file); "For additional security,
  ancillary files are signed using `Ed25519` and the signature is checked against the provided
  `ANCILLARY_VERIFICATION_KEY`". The page says nothing about resuming an interrupted download.

What we take from it and where we differ is in §5. In short: the same idea (start from a certified snapshot instead of
replaying from genesis), a different trust root (a threshold of known, permissioned member keys instead of a
stake-weighted lottery chained to a genesis certificate), and a different split: Mithril threshold-certifies the block
history and covers its optional ledger-state files with one Ed25519 key; we bind the state to the quorum-certified
root and recompute it (D6), and bind the block bodies and other data outside the root by the manifest's signer (§3).

## 2. Goals and non-goals

**Goals.**

1. One command on the new node fetches a snapshot, verifies it, installs it with its cutover marker and leaves the
   node ready to start, or starts it (`--start`).
2. The new node accepts `(H, blockHash, stateRoot)` only when a quorum of members whose keys it knows without
   trusting the snapshot certified it, and accepts the state only when it recomputes to that root (D5, D6). For the
   data outside the state root, the joiner trusts the manifest's signer, and the command prints whether that signer
   is the node the operator named as trusted or another member (r3, §3).
3. A TB-scale transfer survives interruption and resumes without refetching verified files (D4).
4. Reuse the snapshot format, the manifest, the start-time checks and the cutover adopt step. No new on-disk format.
   No new node setting.
5. The restored tier never promises history the snapshot's stores lack, and a wrong pairing is refused before the
   transfer starts (D7).

**Non-goals.**

- Fast sync from an ADR-076 archive snapshot (key/value state only). It lacks the ledger metadata a node needs
  (membership, sender floors, consensus records; ADR-076 D9 says the same about replay).
- A partial or "slimmed" ledger checkpoint (dropping bodies on the way out). A lean node picks a lean donor (D7).
- Resyncing a stranded member over its own store (ADR-068 §8, user guide §14.6). The command refuses a non-empty
  store (D8); the sidecar runbook stays.
- Checking bodies, outcome rows or indexes below the tip against their committed roots (§3 table; r2).
- A tool that publishes snapshots to object storage (r2: M3 cut). A published copy is the snapshot directory copied
  with the operator's own tool (D3).
- Reading Cardano directly from the CLI (Q2).
- `classic-jmt` chains (D7).

## 3. Threat model and trust assumptions

- **Permissioned members.** Consensus safety assumes at most `consensus.max-byzantine-members` faulty members
  (`ConsensusQuorum`, `framework/api/.../consensus/ConsensusQuorum.java:13-20`), as elsewhere. A quorum certificate on
  block `H` under the membership in effect at `H` makes `H` the chain's block at that height.
- **The trusted node** (the ADR-076 §3 rule for `appchain history --trust`) is the node the operator names with
  `--trust`, or, without `--trust`, the donor named with `--donor` (r3: donor routes need the full admin key, so a
  donor is the operator's own node, D3). It is believed about headers, its member key and its L1-confirmed anchor
  records; the command does not re-verify them. With a donor and no `--trust`, D5 steps 2 and 4 are confirmed by the
  donor itself. A copy (`--from`) is never a trusted node.
- **Two cases, decided by the manifest's signer (r2, wording r3).** The command prints one of two facts before the
  transfer:
  - **"signed by the node you named as trusted"**: `signerKey` equals the trusted node's member key. The trust the
    operator placed in that node then covers all the data in the snapshot.
  - **"signed by another member <key>"**: `(H, blockHash, stateRoot)` and the state are still bound to a quorum (D5
    steps 2–3, D6), but the data outside the root (table below) rests on that one member, as it does today. Naming
    another organisation's node with `--trust` makes that node trusted for headers; it does not change what the
    operator knows about who runs it.
  - A trusted node cannot vouch for another node's manifest: a checkpoint's files (SST numbering, compaction) differ
    from node to node, so no node can confirm another's file hashes or manifest digest.
- **Donors and files.** A donor or a copy may be faulty: another organisation's node, a bucket, a bad disk. Against
  everything bound to a quorum it can cause only a refusal or a slow start. Against the data outside the root it is
  believed when it is "another member"; the worst cases are in the table.
- **A joiner fed by a faulty donor counts toward the fault bound.** It behaves like a faulty member in the ways the
  table lists, and every joiner restored from the same faulty copy counts toward `consensus.max-byzantine-members`.
  This is why a snapshot signed by the operator's own node is the recommended one.
- **Confidentiality.** A checkpoint holds everything the node holds, message bodies included. Donor routes need the
  full admin key (D3); a copy is exactly as private as where the operator puts it (ADR-076 Q7's rule applies). API
  keys are operator-local and never logged.
- **L1.** A script anchor's datum (chain id, height, block hash, state root, member keys, threshold) advances only
  with the threshold of the datum's members, enforced by the validator back to the one-shot thread mint (user guide
  §5.3, §5.4). A metadata anchor is signed by the anchor wallet only (§5, §5.2) and proves nothing about members. In
  this ADR the anchor only informs a freshness warning (D9); Q2 records why it is not a root in v1.

**Data outside the state root** (r2). "Signer" means bound only by the manifest signature and file hashes; a snapshot
signed by the node the operator named as trusted is trusted for every row.

| Item | Bound by | Worst case if the signer is faulty ("signed by another member") |
|---|---|---|
| Block headers | hash chain `1..H` to the certified tip (D5 step 3) | none: a broken or short chain is refused |
| Finality certificates below `H` | the signer (r3: `blockHash` does not cover the certificate) | peers cannot catch up from this joiner; they check each certificate and refuse the blocks |
| Message bodies | header `messagesRoot` over message ids; bytes by the signer | the joiner serves wrong bodies; a reader that recomputes ids (`EvidenceVerifier`) refuses them, a reader that does not is misled |
| Outcome records | per-block outcome root in state (D6); rows by the signer | wrong or missing outcome answers from the joiner; proof-checking clients refuse them |
| Query index | derived from blocks; the signer | wrong or missing lookups by id, topic or sender |
| State-change records (`app_state_changes`, ADR-076) | reset at the restore's first start (D7) | none |
| Sender sequence floors (`sender_seq_*` meta, `core/AppLedgerStore.java` `senderSeq`) | the signer | raised: the joiner rejects genuine later blocks and stalls; lowered: it may vote for a block that replays a sender sequence |
| Envelope dedupe set (`app_envelope_dedupe_v1`) | the signer | missing ids: it may vote for a replayed envelope; extra ids: it rejects genuine blocks |
| Governed pending approvals and handoff (`GovernedMembership.restore`, `:217-234` at `b0972425e`) | the signer | its governance activations diverge from the chain; it votes against or stalls on the blocks where they differ |
| Membership schedule (`member_epochs`), epoch at `H` | D5 step 2 (configuration, or the trusted header at `H`) | none |
| Membership schedule, completeness after `H` (r3) | the signer: an epoch scheduled after `H` and omitted from the snapshot is not detected (D5 step 2 checks only the epochs present) | the joiner stalls at the first block of the omitted epoch; recover by bootstrapping again from another snapshot |
| Membership schedule, epochs below `H` | the signer | historical certificate checks on the joiner use wrong keys for heights below `H` |
| Observation and fx runtime column families | the observation journal is replaced at the first start (ADR-068 §8, `importResyncSidecar`, `core/AppLedgerRuntime.java:6320-6345`); fx runtime by the signer | the joiner's delivery or effect progress differs; it re-delivers or skips its own deliveries |
| Consensus records above the tip | discarded at the first start for any donor other than the member itself (`importResyncSidecar`) | none |
| Anchor confirmation journal | the signer | wrong anchor status and retention horizon on the joiner until its own L1 view reconciles it |
| Pruning cursors | bound by `verifyPostOpen` to the stored values (D2) | a store whose data was removed while its cursors say 0 is accepted for a tier it cannot serve; the joiner then answers "missing" where the tier promises data |
| Cutover marker | manifest field (D2); `adopt` checks the target block against the store, which the header chain binds | wrong legacy bounds; the joiner refuses to vote at the legacy height |

v1 adds no body, outcome or index checks; a snapshot signed by the trusted node is the remedy.

## 4. Decisions

### D1. One command: `appchain bootstrap`

```
yano.sh appchain bootstrap (--donor <node-url> [--api-key <key>] | --from <dir | file:<dir> | https://<copy>>)
                           [--node-dir yano-node] [--chain <id>]
                           [--trust <node-url>] [--trust-api-key <key>] [--timeout <s>] [--start] [--yes]
```

The source is explicit (r3), and `--donor` and `--from` are mutually exclusive:

- `--donor` names a node of the operator's organisation and its admin key (D3). Without `--trust`, the donor is the
  trusted node (§3).
- `--from` names a copy: a local directory, `file:<dir>`, or an `https://` base URL serving the files with `Range`. A
  copy is never sent an API key and is never a trusted node.
- An explicit `--trust` is the trusted node in both cases, replacing the donor.

The command reads the node directory that
`appchain join` set up (`cli/NodeDir.java`; `yano.app-chain.storage.path` is written by `cli/NodeConfig.java:76`)
for the chain id, configured members and threshold, storage tier, store path and the member's public key. In order:

1. Take the run lock (D8). Refuse unless the node is stopped and `<storage.path>/<chain-id>` is absent or empty, or
   holds an installed, unstarted store from an earlier run (D8).
2. Fetch the manifest and signature; run the checks that need only the signed manifest, the joined configuration,
   the trusted node and the sibling marker **before any file is transferred**: the manifest checks (D5 step 1,
   without file hashes yet), the membership rule on the signed schedule (D5 step 2, D2), the trust case (§3), the
   marker's configuration checks (D8) and the tier check (D7);
   show height, total size (signed, D2), file count, the trust case and the freshness warning (D9), and ask (or
   `--yes`).
3. Transfer the files into the work directory, resumably (D4).
4. Verify the staged copy (D5, D6) and run the marker's store-dependent checks (D8), all before the rename (r4).
5. Install: rename the work directory's `store/` into the store path, then write the member's cutover marker from the
   manifest's (D8).
6. Release the donor's snapshot (D3) and print `Next: yano.sh appchain start`, or, with `--start`, start the node
   (the `start` command's launch, `cli/StartCommand.java`) and wait while the restore makes progress (below).

The first start runs today's checks unchanged (§1.2), so a store installed by the command and one copied by hand are
judged by one rule. That start hashes every file once more before opening (§1.4: minutes per TB), so `--start` does
not use `start`'s fixed 300 s deadline (`cli/StartCommand.java:29`, `waitReady` `:149-176` at `b0972425e`): it waits
while the node process is alive, until the node is ready or the process exits, with no deadline (r3). `--timeout`
(default 300 s) applies only to the wait for the trusted node (D5 step 4).

Rejected: folding this into `appchain join` (a resyncing or rebuilt node needs it without a new `join`); a node-side
"bootstrap on first start" setting (a setting, and a TB transfer inside the node's start-up).

### D2. Format: the existing snapshot and manifest, with fields added in place

- The snapshot stays a RocksDB checkpoint with `snapshot-manifest.json` and `.sig` (no new format). Its directory
  holds RocksDB files only.
- **Per-file length (r2).** `files` maps each relative path to `{"size": <bytes>, "sha256": <hex>}` instead of a bare
  hash, so the signed total is known before transfer and a reader can stop at the signed length.
- **Pruning fields.** The writer adds `bodiesPrunedThrough` (`pruneCursor`, `core/AppLedgerStore.java:1078`),
  `historyPrunedThrough` (`historyPruneCursor`, `:1394`) and `oldestProvableHeight` (the trie watermark,
  `mpfProofPruneWatermark`, `:703`), read from the checkpoint like the tip. `verifyPostOpen` binds them to the
  stored values. They let the command refuse a tier mismatch before transfer (D7); `requireStoreHolds` at start stays
  the authority.
- **Signed schedule (r3).** The manifest carries the encoded `member_epochs` value as `memberEpochs`, replacing
  `memberEpochsHash`; `verifyPostOpen` binds it to the stored value. The command can then apply D5 step 2 before
  transfer.
- **Cutover marker as a field (r2).** The writer (the runtime and the offline `cutover snapshot`) puts its own
  `<chain-id>.cutover.json` document into the manifest as `cutoverMarker`, so the signature covers it and the snapshot
  directory gains no file. Installation adopts from it (D8).
- **Streamed hashing.** `sha256Hex` streams the file (fixed buffer) instead of `Files.readAllBytes`, for writer and
  checker, so memory does not grow with file size and no file-size limit applies.
- A manifest without the new fields is refused at verification (preview rule).

Rejected: a chunked container or archive format (tar, CBOR chunks): the checkpoint's files already are immutable
chunks with hashes; a container would add a format and a re-pack of a TB.

### D3. Where snapshots come from: a donor of the same organisation, or a copy

- **Reserved work directory (r2).** All bootstrap and donor work lives under `<storage.path>/_work/`. A chain id must
  start with a letter or digit (`CHAIN_ID`, `tooling/appchain-formats/.../Names.java:15`), so `_work` can never be a
  chain's store. Inside it, each chain's bootstrap work is one directory, `_work/bootstrap/<chain-id>/` (D4), so no
  file of one chain's run can carry another chain's name (r3).
- **The donor must be a member node (r3).** Its snapshot is signed with its member key, and a signer that is not a
  configured member is refused (D5 step 1); a non-member node cannot donate.
- **On demand from a donor node (the default, `--donor`).** Donor routes are for the operator's own organisation: they need the
  full admin key (`PRIVILEGED`), which no other organisation should hold. Across organisations, use a copy (below).
  `POST /app-chain[/chains/{id}]/snapshot` no longer takes a path: the node writes the checkpoint under
  `<storage.path>/_work/snapshots/<chain-id>/<height>-<id>/` and answers `202` with the id; manifest writing (which
  hashes every file, §1.4) runs off the request thread. New routes, all annotated `@AppChainAccess(PRIVILEGED)` (an
  unannotated GET would be `READ`, `rest/AppChainAccess.java:13-14`):
  - `GET …/snapshots/ledger/{id}`: state (`creating`, `ready`, `failed`) and, when ready, the manifest and signature;
  - `GET …/snapshots/ledger/{id}/files/{name}`: the bytes of a file, with HTTP `Range`. `{name}` must be exactly a
    key of that snapshot's manifest `files` for that chain; anything else is `404` (r2);
  - `DELETE …/snapshots/ledger/{id}`.
- **Donor limits (r2).** One creation at a time per chain: a request while one is being created answers `409 BUSY`
  with its id. The node keeps at most two ready snapshots per chain; a new one replaces the one read least recently.
  A snapshot unread for 24 hours is deleted, and at start any older than that. A checkpoint shares SST files with the
  live store by hard links, so it costs little disk at first but holds compacted-away files; the bound keeps that
  small. These limits are constants, not settings. The joiner records the donor's snapshot id in its work directory
  so a rerun resumes the same snapshot (D4).
- **Which node donates.** A node that does not propose, or an `archive` node that serves history anyway, is the
  recommended donor: checkpoint creation and hashing read the whole store.
- **A copy.** Any snapshot directory (manifest, signature and files under their names), copied by the operator with
  its own tool (rsync, `aws s3 sync`, a shared volume), is a source: `file:<dir>`, or an `https://` base URL that
  serves the files with `Range` (a static web server, a bucket's read URL). Copies are how snapshots cross
  organisations and how a chain publishes them on a schedule. The command adds no publishing tool.

Rejected: periodic publication by the node (a scheduler, settings, store credentials on every validator, and TB
uploads competing with block production); a `snapshot publish` tool with content-addressed objects and retention
(r1's M3; cut in r2: the operator's copy tool does the job, and shared-object retention needs a delete the store SPI
does not have); leases, free-space floors and per-snapshot capabilities for donor routes (more machinery than a
same-organisation route needs); serving the live store's files directly (they change while being read).

### D4. Transfer: per file, resumable, verified before install

- **Work directory** `<storage.path>/_work/bootstrap/<chain-id>/`, on the store's filesystem, so install is a rename
  (r3 layout):
  - `lock`: the run lock (D8);
  - `owner.json`: the ownership record (the chain id, the source, the donor's snapshot id when there is one, and the
    pinned manifest's SHA-256);
  - `store/`: the payload, holding the pinned `snapshot-manifest.json` and `snapshot-manifest.sig` (r4), each
    completed file under its name, and at most one partial file per transfer stream as `<name>.part`.
  Only `store/` is ever renamed (D8), so the manifest and signature arrive with the files: the first start finds them
  (`verifyPreOpen` looks for the manifest in the store, `core/SnapshotManifest.java:145-146` at `b0972425e`) and a
  rerun recognises an installed, unstarted restore. The lock and the ownership record stay in the work directory, so
  an interruption at any point leaves them with the payload. The command deletes a payload only if the ownership
  record names this chain.
- **Path boundary (r2).** A manifest entry is accepted only if its name matches the RocksDB allowlist the offline
  snapshot already uses (`CURRENT`, `IDENTITY`, `MANIFEST-<digits>`, `OPTIONS-<digits>`, `<digits>.sst|log|blob`;
  `AppChainCutover.rocksDbFile`, `core/AppChainCutover.java:1064-1067`): no separator, no `.` or `..`, no restore
  marker (`.restore-in-progress`, `.manifest-verified-v2`, the legacy `.manifest-verified`) or any other control
  file. Files are created with no-follow semantics; a link in the work directory is refused.
- A file is complete when its size and streamed SHA-256 equal the manifest's; it is then renamed from `.part` and
  never fetched again. A `.part` resumes with `Range: bytes=<length>-`; a read never goes past the signed size. A
  finished file whose hash differs is deleted and fetched once more; a second mismatch stops the command naming the
  file. Up to four files are fetched at once (a constant).
- **Resume** is a rerun of the same command. It continues only if the source still serves the pinned manifest (same
  signature bytes, and for a donor the recorded snapshot id); otherwise it says so and, with `--yes`, replaces only
  `store/` and `owner.json` and starts again from a new snapshot. The per-chain directory and its `lock` file stay, so
  the lock the run holds is never unlinked under it (r4).
- Nothing is installed until every file is complete and D5–D8's checks pass; a failure leaves the work directory for a
  rerun and never touches the store path.

Rejected: sub-file chunk hashes (a new format; 64 MiB files make a refetch of one file cheap); rsync or a separate
transfer daemon as the command's transport (a dependency, and the donor would need shell access).

### D5. What the new node trusts

The staged copy is accepted only when all of these hold:

1. **Manifest** (today's pre-open check, `verifyPreOpen` with `recordStart` false, plus D2's fields): signer is a
   configured member key, the signature verifies, the chain id and state identity are the configured ones, every
   file's size and SHA-256 match (r2: the hashes computed while receiving each file are reused, not recomputed; a
   local-directory source is hashed once), and on a read-only open `verifyPostOpen` binds the tip, root, epochs,
   anchor, pruning fields and marker.
2. **Quorum certificate at `H` under a known membership.** `verifyTipCert`'s rule
   (`core/AppLedgerRuntime.java:6445-6504`): the tip hash recomputes, its consensus context equals the context at
   `H`, and its certificate holds a threshold of valid, distinct member signatures. The epoch at `H` must be known
   without trusting the snapshot; the epochs after `H` are checked as the signed schedule lists them (D2), and that
   the list is complete rests on the signer (§3, r3):
   - **Without a trusted node**: the epoch in effect at `H` and every epoch that starts after `H` must equal the
     configured members and threshold. (This also accepts a static chain that rotated and rotated back, and a
     governed chain whose current epoch is the configured one; r1's "genesis epoch only" did not.)
   - **With a trusted node**: the trusted node's header at `H` (step 4) commits to the members and threshold at `H`
     through its consensus context digest (`AppChainEngine.consensusContextDigest`, `core/AppChainEngine.java:405-419`,
     which uses only the epoch at that height). Before transfer the command recomputes that digest from the signed
     schedule's epoch at `H` and the joined configuration and compares it with the trusted node's (r4). Any epoch
     with `fromHeight > H` is refused: no header yet commits to it. The command says to take a newer snapshot or copy.
   - Otherwise the command refuses: "the membership at H differs from this node's configuration; name a node you
     trust with --trust".
3. **Header chain (r2: contiguous).** The snapshot holds a header at every height `1..H`, and each links by
   `prevHash` to the one below, so every stored header is the certified tip's ancestor. (Every tier keeps every
   header, ADR-071 D9 floor.) Certificates below `H` are not checked; a node never needs them to start, and peers
   catching up from this node check each block's certificate themselves.
4. **Trusted node.** The `--trust` node, or the donor when there is no `--trust`: its block at `H` has the same hash,
   state root and consensus context digest as the manifest and the snapshot's tip. These come from the existing
   block route, `GET …/blocks?from=H&limit=1`, which `cli/NodeTrust.java` reads on #237. At `b0972425e` its summaries
   carry `height`, `timestamp`, `stateRoot`, `messageCount` and `certSignatures` (`AppChainResource.java:1001-1006`
   in `framework/rest`) but no block hash or context; M1 adds `blockHash` and `consensusContextDigest` to those
   summaries (r4). No new route. If its tip is below `H` the command
   waits up to `--timeout`, then refuses. Its member key decides which fact §3 prints. With a donor and no `--trust`,
   this step and step 2's header check are confirmed by the donor itself (r3).
5. **State.** The trie below `stateRoot(H)` recomputes (D6).

The manifest signer stays required in both cases: it authenticates the data outside the root (§3). The L1 anchor
informs a warning (D9). Neither alone makes a snapshot acceptable.

Rejected:
- **The manifest signature alone** (today's root for the trie below the stored root): this ADR binds the state to a
  quorum-certified root, recomputed.
- **A manifest digest from the operator's own node** for a snapshot made elsewhere: file sets differ per node (§3).
- **The L1 anchor as the required root.** Only script anchors are threshold-signed; metadata anchors (the default
  mode, user guide §5) carry the wallet's signature only; a snapshot's tip is almost never an anchored height, so the
  anchor would still need the header chain and the membership from the anchor to `H`; and the CLI has no L1 view (Q2).
- **A certificate chain to genesis like Mithril's** (one valid certificate per epoch, each signed by the previous
  epoch's signers): our epoch changes are decided by executed governance, not by certificates, so a chain of
  per-epoch certificates would not show who authorized a change. Known membership plus the tip certificate gives the
  assurance at `H`.

### D6. The state root is recomputed, not just compared

After the read-only open, the command walks the MPF from `stateRoot(H)` and recomputes every reachable node's
commitment with the chain's commitment scheme, as `SnapshotMpfIntegrity` does
(`core/SnapshotMpfIntegrity.java:39-70`, `MpfCommitmentScheme` with Blake2b-256), and refuses on a missing node or a
mismatch, naming the node's path. Two more checks (r2):

- **Leaf keys.** A leaf's stored original key is not part of its commitment (`SnapshotMpfIntegrity.commitment`,
  `:71-96` at `b0972425e`), so each leaf's full path must be 64 nibbles and equal Blake2b-256 of its stored key, the
  check state export already makes (`MpfTrieWalker.entry`, `core/MpfTrieWalker.java:179-187` at `b0972425e`).
- **Depth bound (r3).** The decoder accepts an extension whose path is empty, and following one consumes no nibble.
  So the walk refuses an extension with an empty path, and counts nibbles inside the loop that folds extension chains
  into one commitment (the reference verifier's loop keeps a cycle set instead, `:82-84`), refusing any path longer
  than 64 nibbles. Every step then consumes at least one nibble, so the walk ends within 64 levels and needs no
  visited set.

Unlike `SnapshotMpfIntegrity` it keeps no set of visited nodes: a depth-first walk holds one path of at most 64
nibbles of nodes, so memory is a few MiB whatever the state size, inside the 2 GB heap minimum. Shared subtrees, if
any, are hashed again; that costs time, not memory.

The walk covers every live entry, including every per-block entry (ADR-071 D1–D3: per-block message root, outcome
root, parent state root). It does not read old trie versions. Cost: to be measured in M2 (T13). For scale, ADR-076's
T4 materialized a base at about 71 µs per entry at 1 M entries (`adr/benchmarks/076-m2/T4.md`, 71,480 ms), about
48 minutes for 40 M entries; D6 only reads and hashes, so it is expected to be faster, but that is not measured (r2:
r1 cited an older 20-minute estimate).

The node's own start keeps today's cheaper root-equality check (§1.2); the walk runs in the command, where the files
are new.

Rejected: comparing stored values only (today); a sequential scan of the node column family that hashes every stored
node (also hashes pruned versions, and cannot detect a missing node).

### D7. Tiers

- **The rule is today's** (`requireStoreHolds`, ADR-071 D9 as amended by ADR-076 D1 and D11): a target tier must
  not promise history the snapshot lacks. The command applies it to D2's manifest fields **before transfer** and
  refuses with the tier that would fit:

  | Configured tier | Accepts a snapshot from |
  |---|---|
  | `archive` | a store with no body or history cursor (an `archive` or `prune-proofs` donor); with ADR-076 D11's `archive-bodies`, also a body cursor |
  | `prune-proofs` | no body or history cursor |
  | `prune-history` | any |

  (On the base, `archive` also refuses a trie watermark above 1, `core/StorageTierSettings.java:156-157`; ADR-076 D1
  removes that clause. The command calls the same method as the build it runs from.) The check trusts the cursors as
  §3's table says.
- **Lean nodes take lean snapshots.** A `prune-history` node bootstrapped from a full-block donor would transfer every
  body only to prune it. The command shows the signed size and, when the target is `prune-history` and the snapshot
  has no body cursor, says that a `prune-history` donor would be smaller and asks (or `--yes`). It does not slim the
  checkpoint (non-goal). A chain that expects lean joiners keeps at least one `prune-history` node or copy.
- **`archive` joiners start their history archive at `H + 1` (r2).** A checkpoint carries the donor's
  `app_state_changes` queue and its `history/start` key (`ledgerFormat` 6 on #237, `core/SnapshotManifest.java:80-81`
  at `b0972425e`; `StateHistoryQueue` reloads both, `core/StateHistoryQueue.java:788-799`), and at `b0972425e` the
  sealer and uploader start (`core/AppLedgerRuntime.java:5661-5677`) before the restore is bound (`:5703`). So on a
  restore's first start the node clears that queue and the donor's `history/skipped/*` notes (`SKIP_PREFIX`,
  `core/StateHistoryQueue.java:48` at `b0972425e`; r3) and sets the archive start to `H + 1` in one batch, and starts the
  archive workers only after the restore is bound. Heights up to `H` are then a reported gap until `appchain history
  import` or a shared store prefix fills them (ADR-076 D9, D11 "Joining"). The command prints that next step.
- **MPF only.** `classic-jmt` chains have no D6 walk; the command refuses them and the manual §14.3 flow stays
  for them.

### D8. Installation and the cutover marker

- **Run lock (r2; path r3).** The command holds `_work/bootstrap/<chain-id>/lock` (an OS file lock) for the whole
  run, so two runs for one chain cannot interleave between verification and rename.
- **Target.** The store path must be absent, an empty directory, or an installed, unstarted store from an earlier run
  (a manifest, no `.restore-in-progress`, no `.manifest-verified-v2`, no legacy marker). Anything else is refused,
  naming user guide §14.6 (resync) and §14.3 (move it aside first).
- **Marker checks (r2, r3; split r4).** The command builds the marker `adopt` would write (the prospective local
  marker, from the manifest's `cutoverMarker` and the member's key) and runs on it the same code the node's first start
  runs. M1 moves those checks into one method that both the start and the command call, so they are not restated.
  - **Before transfer (D1 step 2), from the signed manifest, the joined configuration and the sibling marker:**
    `requireCutoverMarker`'s chain and configuration checks (`block.max-bytes`, `max-message-bytes`;
    `core/AppLedgerRuntime.java:6222-6259`), and that no sibling marker exists or that it is exactly the prospective
    one (`alreadyWritten`, `core/AppChainCutover.java:1019-1036`).
  - **Before the rename (D1 step 4), against the staged store:** `verifyCutoverMarker`'s target-block and post-target
    membership checks (`:6268-6290`), and `adopt`'s own rule that the store's tip is at or above the target height
    (`H ≥ targetHeight` for a non-genesis marker, `core/AppChainCutover.java:985` at `b0972425e`). The start alone
    would accept a store below the target, but `adopt` refuses it, so without this check the rename could succeed
    and the marker write then fail (r4).
  `verify-snapshot` runs both parts (D10).
- Install is `rename(_work/bootstrap/<chain-id>/store → <chain-id>)` on one filesystem, then a directory fsync. Only
  the payload moves; the lock and the ownership record stay where they are (D4).
- The member's marker is then written by `AppChainCutover.adopt` from the manifest's `cutoverMarker` and the member's
  public key.
- **No shortcut on a rerun (r2).** If the run stopped before the rename, the rerun finds the complete payload under
  its ownership record and verifies it again before renaming. If it stopped after the rename, a rerun finds an installed, unstarted store and
  verifies it again (D5, D6; the files are unchanged because nothing has opened them read-write) before it adopts. A
  hand-copied store in the same state gets the same full verification.
- The command never writes `.manifest-verified-v2`: only a successful first start does (§1.2).

### D9. Freshness: a warning against the newest anchor

When a source is available, the command shows `A − H`, where `A` is the newest canonical L1-confirmed anchor height
(`AnchorConfirmations.newestConfirmedHeight`, reported as `anchor.canonicalAnchoredHeight` in status on #237,
`40a7a6dd4`), and when `H < A` it warns that the snapshot is behind the newest anchor and asks (or `--yes`). The
source is the trusted node, otherwise the donor node; a copy without `--trust` has none, and the command shows the
snapshot's height and age instead.

A snapshot behind the anchor is not wrong, only older: the node catches up from `H` if a peer still serves those
blocks, and reports otherwise. The anchor needs no setting and is the chain's own clock. r2 withdraws r1's refusal and
its claims that `H ≥ A` guarantees catch-up or anchored proofs: a donor can take a checkpoint before it learns of `A`,
and peers' serving floors follow their own cursors.

### D10. One verifier

`appchain cutover verify-snapshot` and `bootstrap` run the same verification (D5, D6, D7, D8's marker checks), so a
hand copy can be checked with the same rule. r2: since D5–D7 need the joined node's configuration (members,
threshold, state identity, consensus profiles, tier) and a trusted node, `verify-snapshot` takes `--node-dir` and
`--trust` like `bootstrap`, replacing `--chain` and `--members` (`core/AppChainCutover.java:1223`). `cutover snapshot`
(offline) writes the D2 fields like the runtime does.

## 5. Mithril compared

| | Mithril (Cardano node bootstrap, §1.5) | This ADR |
|---|---|---|
| Idea | start from a certified snapshot, not from genesis | the same |
| Signers | stake pool operators, by a stake-weighted lottery (`k`, `m`, `phi_f`) | the chain's permissioned members, a fixed threshold |
| What is signed | a message over the immutable files, chained to the previous certificate's AVK | each block header (finality certificate); the snapshot manifest by one member |
| Block history | the immutable files, i.e. the whole block history, are threshold-certified | headers `1..H` are chained to the certified tip; bodies and other data outside the root are bound by the manifest's signer (r2) |
| Trust root | a genesis certificate signed with a genesis key; the client walks back with at least one certificate per epoch | the configured membership, or a node the operator names as trusted when membership changed (D5) |
| Ledger state | optional "ancillary" files (needed for fast bootstrap) that "can't be currently signed by the Mithril protocol", signed with one Ed25519 key | the state root is in the certified header; the trie is recomputed (D6); the rest is signed by one member key |
| L1 role | none (Mithril certifies L1 itself) | the newest L1 anchor informs a freshness warning (D9); script anchors could become a root later (Q2) |
| Distribution | aggregator and CDN, public | a same-organisation donor's admin routes, or a copy the operator makes (D3) |
| Resume | not described on the bootstrap page | per-file resume (D4) |

The difference that matters: Mithril certifies a stake distribution it learns from the chain, so it chains
certificates back to genesis and certifies the block history itself. Our members are known and few; the new node knows
them from its configuration, and when they changed it asks a node its operator already trusts. For the ledger state,
Mithril binds its ancillary files with one key; here the state is bound to the certified root and recomputed, while
the bodies and other data outside the root are bound by the manifest's signer.

## 6. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| I1 | The command installs nothing, and never writes the store path, unless every check of D5, D6, D7 and D8's pre-rename checks passed on the staged files that are installed. | D4, D5, D6, D7, D8 |
| I2 | A snapshot is accepted only if the certificate of block `H` holds a threshold of the membership at `H`, and that membership is known without the snapshot: equal to the configuration, or committed by the trusted node's header at `H`. The epochs after `H` that the signed schedule lists equal the configuration (without a trusted node) or are absent (with one); that the list is complete rests on the signer (r3). | D5 |
| I3 | The installed trie below `stateRoot(H)` is complete, every reachable node's commitment recomputes, and every leaf's key hashes to its path. | D6 |
| I4 | A file counts as transferred only when its size and SHA-256 equal the pinned manifest's; resume never mixes files of two manifests; no file outside the RocksDB allowlist is written or served. | D3, D4 |
| I5 | The tier check before transfer and `requireStoreHolds` at start agree, because they read the same values through the same method (D2's fields are bound by `verifyPostOpen`). | D2, D7 |
| I6 | The first start after `bootstrap` runs exactly today's restore checks and writes `.manifest-verified-v2` only if they pass. | D1, D8 |
| I7 | Donor snapshot routes need the full admin key and serve only exact manifest entries; a donor creates one snapshot at a time per chain, keeps at most two, and none longer than 24 hours after its last read. | D3 |
| I8 | *(withdrawn in r2: freshness is a warning, D9)* | — |
| I9 | The command's memory does not grow with file size or state size (streamed hashing, bounded transfer buffers, a walk of at most 64 levels). | D2, D4, D6 |
| I10 | Before transfer the command prints either "signed by the node you named as trusted" or "signed by another member <key>", and prints the first only when `signerKey` equals the trusted node's member key. A copy is never sent an API key and is never the trusted node. (r2, r3) | §3, D1, D5 |
| I11 | A restored `archive` node captures write records only for heights above `H`; no donor queue record is sealed or uploaded. (r2) | D7 |

## 7. Compatibility

- **Manifest.** Version 2 changes in place: `files` entries carry a size, `memberEpochs` replaces
  `memberEpochsHash`, three pruning fields and `cutoverMarker` are added. Snapshots written before are refused by the new verifier (preview rule); take a new one.
- **REST.** `POST /snapshot` loses `path` (the QA `appchain-extensions` snapshot step and the user guide change with
  it); three privileged routes are added. No consensus or peer-protocol change; old and new nodes interoperate.
- **CLI.** New verb `bootstrap` (`--donor` or `--from`, r3); `cutover verify-snapshot` takes `--node-dir` and `--trust` instead of `--chain` and
  `--members`, and gains D5–D8's checks.
- **Startup.** A restore's first start resets the donor's history queue and starts the archive workers after binding
  (D7).
- **No settings.** Every limit above is a constant or a command flag.

## 8. Verification

Independent evidence: tampering is produced by editing bytes on disk, not by the code under test; trie checks are
also compared with a node that executed every block (T14).

| ID | Test | Milestone |
|---|---|---|
| T1 | Tampered file: flip one byte in one SST of a staged copy; the command refuses naming the file, installs nothing. I1, I4 | M1 |
| T2 | Tampered trie: rewrite one MPF node value and fix up the manifest hashes and signature with a member key; D6 refuses naming the node's path. Also a leaf whose stored key does not hash to its path, a path deeper than 64 nibbles, an extension with an empty path, and an extension chain that exceeds 64 nibbles inside the folding loop (r3). I3, I9 | M1 |
| T3 | Wrong chain: a snapshot of another chain (different chain id; same id, different genesis id); refused before transfer. | M1 |
| T4 | Signer not a configured member; signature over different bytes; both refused before transfer. | M1 |
| T5 | Changed membership: a governed chain after a member add; without `--trust` refused with D5 step 2's message; with `--trust` accepted. A static chain that rotated a key and rotated back is accepted without `--trust`. I2 | M1 |
| T6 | Certificate below threshold, or with a signer outside the membership at `H`, with a re-signed manifest: refused. I2 | M1 |
| T7 | Header chain: one header's `prevHash` changed, and one height missing below the tip (manifest re-signed): both refused. | M1 |
| T8 | Tier mismatch: `prune-history` snapshot into `archive` and `prune-proofs` nodes refused before transfer with the fitting tier named; into `prune-history` accepted; full-block snapshot into `prune-history` asks. I5 | M1 |
| T9 | Manifest fields lie: a snapshot whose manifest states cursors 0 over a store whose cursors are set is refused at `verifyPostOpen`. I5 | M1 |
| T10 | Interrupted download resumed: kill the command mid-file and mid-set; rerun fetches only missing and partial files (count the bytes served) and installs an identical store. I4 | M2 |
| T11 | Donor snapshot replaced between runs: rerun detects the new manifest or id and does not mix files; a restart with `--yes` keeps the per-chain directory and the same `lock` inode (r4, moved from T16 in r4a). I4 | M2 |
| T12 | Stale snapshot behind the anchor: `H < A` warns with `A − H` and asks, with `--trust` and with a donor source; `--yes` proceeds. (r2: was a refusal) | M2 |
| T13 | Scale: 1 M and 10 M accounts on the 250 M benchmark state; time of transfer, hashing and D6; heap stays flat. I9 | M2 |
| T14 | End to end on the devnet cluster: bootstrap a third node from a member, `--start`, it catches up and votes; its state root at a later height equals the others'; the same with a `prune-history` donor and with a copy read over `https://` and `file:`. I6 | M2 |
| T15 | Donor limits: a second creation while one runs answers `409 BUSY`; a third ready snapshot replaces the least recently read; a 24 h unread snapshot is removed; READ and scoped keys get 403 on every route; a file name not in the manifest gets 404. I7 | M2 |
| T16 | Crash just before the rename (r3): the rerun finds the payload under its ownership record and lock, verifies it and installs it. Crash after the rename and before the marker: the rerun verifies the installed store again (count D6's node reads) and then adopts; a hand-copied unstarted store gets the same verification. Refused before the rename: a pre-existing different sibling marker, a marker whose target block is not in the store, a marker whose `block.max-bytes` or `max-message-bytes` differ from the joined configuration, and (at `H` = target) a post-target membership that differs (r3), and a non-genesis marker whose target height is above `H` (r4). After install the destination holds `snapshot-manifest.json` and `snapshot-manifest.sig` (r4). I1, I6 | M1 |
| T17 | Membership schedule (r2): with `--trust`, a snapshot whose signed schedule lists an epoch starting above `H` is refused before transfer; without `--trust`, a schedule whose epoch at `H` or later differs from the configuration is refused before transfer; a manifest `memberEpochs` that differs from the stored `member_epochs` is refused at `verifyPostOpen` (r3). I2 | M1 |
| T18 | Path boundary (r2): manifest entries `../x`, `a/b.sst`, `.restore-in-progress`, `.manifest-verified`, `LOCK` and a symlinked `.part` are refused before any write; the donor route refuses names outside the manifest. I4 | M1, M2 |
| T19 | Archive restore (r2): an `archive` donor with a non-empty history queue and a skip note through `H`; the joiner's first start seals nothing at or below `H`, reports its archive start as `H + 1`, and a skip of its own at `H + 1` starts a new note rather than extending the donor's (r3). I11 | M1 |
| T20 | Trust case (r2, r3): a snapshot signed by the trusted node prints "signed by the node you named as trusted"; one signed by another member prints its key; `--donor` with `--trust` uses the `--trust` node; `--from` with an `https://` copy sends no API key; `--donor` and `--from` together are a usage error; a run lock held by another run refuses. I10 | M1, M2 |

## 9. Milestones

| ID | Scope | Entry gates | Exit criteria |
|---|---|---|---|
| M1 | D2 (sizes, pruning fields, marker field, streamed hashing), D5, D6, D7 (incl. the archive reset), D8, D10; `bootstrap --from <local dir or file:>`; `--trust` | ADR accepted; ADR-076 M4 (#236) and #237 merged into the stack this builds on (anchor journal, `NodeTrust`, history queue) | T1–T9, T16, T17, T19 pass; T18's manifest-entry and work-directory assertions pass (r4a); T20's local assertions pass (trust-case printing, `--trust` over a local copy, the usage error, the run lock) (r4); `cutover verify-snapshot` uses the same verifier; unit tests under `framework/core` and `tooling/appchain-cli` |
| M2 | D3 donor routes and limits, D4 transfer and resume over a donor and over `https://`, D9, `--start` | M1 | T10–T15 pass; T18's donor-route assertion passes (r4a); T20's donor and `https://` assertions pass (`--donor` with `--trust`, no API key sent to a copy) (r4); T13 recorded in `adr/benchmarks/077-m2/` |
| M3 | *(cut in r2: no publishing tool; copies are made with the operator's own tool, D3)* | — | — |
| M4 | Docs: user guide §14.3 rewritten around the command (manual steps kept as what it does), the trust cases of §3, how to make a copy for another organisation, `www` operations page, QA `appchain-extensions` snapshot step, ADR index | M2 | The docs' commands run as written in the release QA |

## 10. Risks

- **Signed by another member.** A joiner whose snapshot was signed by another organisation's member trusts that member for
  the data outside the root (§3 table) and counts toward the fault bound if that member is faulty. Mitigation: the
  case is printed; the recommended path is a snapshot from the operator's own node.
- **Long verification.** Hashing, D6 and the first start's second hashing pass add minutes to tens of minutes on
  large states (§1.4, T13). Accepted: once per join, before the node serves.
- **Donor disk.** A served checkpoint holds compacted SSTs while it exists. Bounded by two per chain and the 24 h
  rule (I7).
- **Membership changed and no trusted node.** A new organisation joining a chain whose membership has changed needs
  `--trust` (a node its operator chooses to trust) until Q2 adds an L1 path.
- **Wrong trust choice.** `--trust` is believed. Same rule and same responsibility as `appchain history --trust`.
- **Copies are as private as where they are put**; a public copy publishes every message body.

## 11. Related findings (out of scope)

- The manifest signer must be a configured member key (`core/SnapshotManifest.java:158-162`, `configuredMembers`).
  If every configured member has since been removed from the chain, no remaining member can sign a snapshot a fresh
  joiner accepts, and there is no supported fresh bootstrap for that chain (r3). Rejoining reproduces the sealed
  roster, and resealing with the current members changes the genesis id (the sealed settings, members and threshold
  included, feed `SealCommand.chainGenesisId`, `cli/SealCommand.java:238-247`), which D5 step 1 checks (Q3).
- `cutover verify-snapshot` on the base reads the raw `anchor_last_*` metadata; #237 moves it to the confirmation
  journal. M1 builds on #237.
- The legacy `.manifest-verified` marker path (`core/SnapshotManifest.java:40-45`, `:174-179`) predates the preview
  rule; removing it is a separate clean-up.

## 12. Open questions

All six were resolved in the r1 review (maintainer-delegated decision by Fable, 2026-12-18).

- **Q1. Default donor route vs published copy.** *Resolved:* donor routes by default, within one organisation; a copy
  across organisations (D3).
- **Q2. L1 as a trust source in the CLI.** *Resolved: not in v1.* A script-anchor datum gives members and threshold
  at `A`, threshold-chained to the thread mint, and could later root D5 step 2 when membership changed and no trusted
  node exists.
- **Q3. Signer set.** *Resolved:* keep "a configured member"; document that some configured member must still be a
  member to sign a snapshot, and that there is no supported fresh bootstrap once none remains (§11, r3).
- **Q4. Store retention for published copies.** *Moot:* no publishing tool (D3).
- **Q5. Verification depth for a donor of the operator's own organisation.** *Resolved:* D6 always runs.
- **Q6. Command name.** *Resolved:* `bootstrap`.

## 13. Pinned references

- Mithril documentation, mithril.network, read 2026-12-18: `/doc/mithril/advanced/mithril-protocol/` ("Mithril
  protocol"), `/doc/mithril/advanced/mithril-protocol/protocol` ("Protocol phases": `k`, `m`, `phi_f`),
  `/doc/mithril/advanced/mithril-protocol/certificates` ("Certificate chain design"),
  `/doc/mithril/advanced/mithril-network/signer` ("Mithril signer"),
  `/doc/manual/getting-started/bootstrap-cardano-node` ("Bootstrap a Cardano node"; "To enable fast boostrap,
  ancillary files must be downloaded by using the `--include-ancillary` option"; its `-V` example, introduced with
  "You should see something like:", shows `mithril-client 0.7.6`, illustrative only). Quotations in §1.5 are from
  these pages on that date; the site is unversioned, so later readers should re-check them.
- Code: `integ/all-2026-12` at `3f1f45827`; `fix/anchor-canonical-reads` (PR #237) at `b0972425e`; ADR-076 at
  `b5db7f1ef` (PR #230).
- ADR-076 M2 benchmark: `adr/benchmarks/076-m2/T4.md` at `b0972425e` (1,000,000 accounts: materialize 71,480 ms).
- SHA-256 rate: `openssl dgst -sha256` (LibreSSL 3.3.6) on a 1 GiB random file in the page cache, Apple M4 Max,
  2026-12-18: 0.49 s real.

## Revision history

- **r1** (2026-12-18, `7d7682931`): initial proposal.
- **r2** (2026-12-18; responds to the Fable and Codex reviews of `7d7682931`, Fable's merged list final; Codex
  C11, C15 and C16 citations re-checked at `b0972425e`):
  - 1 (C1–C3) → §3, Goal 2, D5, I10, T20: the signer principle; own-organisation vs one-member case, printed; a new
    organisation is always one-member; no node vouches for another's manifest.
  - 2 (C1) → D5 step 2, I2, T5, T17: epoch at `H` and later equal to the configuration without `--trust`; no epoch
    after `H` with it.
  - 3 (C6, C4 in part) → D3, D4, I4, T18: exact manifest entries only; the RocksDB allowlist; no links, separators or
    control files.
  - 4 (C10) → D9, T12: a warning, not a refusal; I8 withdrawn; the catch-up and proof claims removed.
  - 5 → §3: per-item table of data outside the root with worst cases; joiners count toward the fault bound; no new
    body or outcome checks.
  - 6 (C3 in part) → D5 step 3, T7: contiguous headers `1..H`.
  - 7 (C4, C13) → D8, T16: full re-verification on a rerun; marker, target block and sibling marker checked before the
    rename; run lock.
  - 8 (C5) → D3, D4: `_work/` cannot be a chain id; ownership record before deletion.
  - 9 (C11) → D7, I11, T19: the donor's history queue is cleared and the archive starts at `H + 1`, workers after
    binding.
  - 10 (C9) → D2: signed size per file; the cutover marker is a manifest field.
  - 11 (C12) → D3, M3 cut, Q4 moot: no publishing tool; copies with the operator's own tool over `file:` or `https://`.
  - 12 (C7, C8) → D3, I7, T15: donor routes same-organisation only; snapshot id persisted; one creation at a time,
    `409 BUSY`; leases, free-space floors and scoped capabilities rejected.
  - 13 (C14) → D10: `verify-snapshot` takes `--node-dir` and `--trust`.
  - 14 → D5 step 1: transfer hashes reused.
  - 15 (C15) → D6, I3, T2: leaf key check, 64-nibble depth bound, the cost figure corrected (about 48 min per 40 M
    by T4's materialize rate; D6 measured in T13).
  - 16 (C16) → D1: `--start` waits on restore progress, not a fixed deadline.
  - 17 → D3: a non-proposing or `archive` donor recommended.
  - 18 → §5, §13: block-history row; ancillary files optional; "Mithril-style" is one certificate per epoch; the
    0.7.6 output re-checked (illustrative).
  - Q1–Q6 resolved (§12).
- **r3** (2026-12-18; responds to the Codex review of `b2ff0224f`, with Fable's rulings final):
  - 1 (Codex 2) → D1, §3, D5 step 4, I10, T20: `--donor` and `--from` are explicit and exclusive; a copy gets no key
    and is never trusted; an explicit `--trust` replaces the donor; with a donor alone, D5 steps 2 and 4 are confirmed
    by the donor itself; the "own-organisation" label is replaced by the printed facts.
  - 2 (Codex 3) → D2, D1 step 2, T17: the manifest carries the encoded `member_epochs` as `memberEpochs`, bound by
    `verifyPostOpen`; the schedule check runs before transfer.
  - 3 (Codex 1) → §3 table, D5 step 2, I2: completeness of the schedule after `H` rests on the signer (worst case: a
    stall at the omitted epoch's first block, then a new bootstrap); no new trusted-node route.
  - 4 (Codex 4) → D4, D8, T16: `_work/bootstrap/<chain-id>/` holds `lock`, `owner.json` and `store/`; only `store/` is
    renamed; T16 interrupts just before the rename.
  - 5 (Codex 5) → D8, D10, T16: the start's own marker checks run on the prospective marker before the rename and in
    `verify-snapshot`. The configuration limits are in `requireCutoverMarker` and the post-target membership check is
    in `verifyCutoverMarker`; M1 moves both into one method the start and the command share.
  - 6 (Codex 6) → D6, T2: an extension with an empty path is refused; depth is counted inside the folding loop.
  - 7 (Codex 7) → §3: certificates below `H` are bound by the signer (peers cannot catch up from the joiner); the
    fault bound is `consensus.max-byzantine-members`.
  - 8 (Codex 9) → §11, Q3: no supported fresh bootstrap once every configured signer is gone; resealing changes the
    genesis id.
  - 9 → §3, D5 step 2: the trusted node is not believed about the schedule; "take a newer snapshot or copy".
  - 10 → D3: the donor must be a member node.
  - 11 (Codex 8) → D1: `--start` waits while the process is alive until ready or exit; `--timeout` is only the
    trusted-node wait.
  - 12 (Codex 10) → D7, T19: the donor's `history/skipped/*` notes are cleared in the same reset batch.
- **r4** (2026-12-18; Fable approved r3 at `1e925ac5b` with one nit; responds to it and to the Codex review of
  `1e925ac5b`, all points accepted):
  - Codex P1 → D4, D8, T16: `store/` holds the verified `snapshot-manifest.json` and `.sig` before the rename, so the
    first start and a rerun find them.
  - Codex P2 (lock) → D4, T16: `--yes` replaces only `store/` and `owner.json`; the per-chain directory and `lock`
    stay.
  - Codex P2 (adopt) → D8, D10, T16: the `H ≥ targetHeight` check of `adopt` runs before the rename in both commands.
  - Codex P2 and Fable's nit → D1 steps 2 and 4, D8: pre-transfer marker checks are only those possible from the
    signed manifest, the joined configuration and the sibling marker; store-dependent ones run before the rename.
  - Codex P2 (trusted read) → D5 steps 2 and 4: M1 adds `blockHash` and `consensusContextDigest` to the existing
    block-route summaries; D5 reads `H`'s hash and context there, including for the pre-transfer membership check.
  - Codex P3 → §3: the "always in this case" sentence removed.
  - Codex P3 → §9: T20's local assertions gate M1, its donor and `https://` assertions M2.
- **r4a** (2026-12-18; Codex P3 on r4 `be357b44d`): T16's donor `lock`-inode assertion moves to T11 and T18's donor-route assertion gates M2, so M1's gate needs nothing from M2.
