# ADR-077 — One-command node bootstrap from a signed ledger snapshot

- **Status:** Proposed (2026-12-18, r1). Design only; no implementation.
- **Builds on:** ADR app-layer/006 E5.3 (ledger snapshot and restore), ADR app-layer/008.1 I1.7 (the signed snapshot
  manifest and the start-time tip check), ADR-068 D7 and §8 (cutover markers, snapshot resync), ADR-071 D9 (storage
  tiers; "a tier is never raised in place"), ADR-076 (PR #230 at `b5db7f1ef`: D1 tiers and archive start, D7 stores,
  D11 "Joining", whose default is a ledger checkpoint, option C, and §11 "Fast sync … a later ADR").
- **Amends:** the snapshot manifest (D2: three pruning fields and the donor's cutover marker, in place at version 2);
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

**Notation.** D1–D10 are decisions, I1–I9 invariants, T1–T16 tests, M1–M4 milestones, Q1–Q6 open questions. `core/` is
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
stake-weighted lottery chained to a genesis certificate), and the same split Mithril itself makes for the ledger
state: Mithril's ledger-state file is covered by one Ed25519 key, not by the threshold signature; ours is covered by
the quorum-certified state root and recomputed (D6).

## 2. Goals and non-goals

**Goals.**

1. One command on the new node fetches a snapshot, verifies it, installs it with its cutover marker and leaves the
   node ready to start, or starts it (`--start`).
2. The new node accepts a snapshot only when its `(H, blockHash, stateRoot)` is certified by a quorum of members whose
   keys it knows without trusting the snapshot, and the state below the root recomputes to that root (D5, D6).
   Optionally, a node of the operator's own organisation confirms the tip and the newest L1 anchor (D5, D9).
3. A TB-scale transfer survives interruption and resumes without refetching verified files (D4).
4. Reuse the snapshot format, the manifest, the start-time checks, the cutover adopt step and ADR-076's store
   targets. No new on-disk format. No new node setting.
5. The restored tier never promises history the snapshot lacks, and a wrong pairing is refused before the transfer
   starts (D7).

**Non-goals.**

- Fast sync from an ADR-076 archive snapshot (key/value state only). It lacks the ledger metadata a node needs
  (membership, sender floors, consensus records; ADR-076 D9 says the same about replay).
- A partial or "slimmed" ledger checkpoint (dropping bodies on the way out). A lean node picks a lean donor (D7).
- Resyncing a stranded member over its own store (ADR-068 §8, user guide §14.6). The command refuses a non-empty
  store (D8); the sidecar runbook stays.
- Reading Cardano directly from the CLI (Q2).
- `classic-jmt` chains (D7).

## 3. Threat model and trust assumptions

- **Permissioned members.** Consensus safety assumes fewer than a threshold of faulty members, as elsewhere. A quorum
  certificate on block `H` under the membership in effect at `H` makes `H` the chain's block at that height.
- **The operator trusts its own organisation's node** (the ADR-076 §3 rule for `appchain history --trust`). A node
  named with `--trust` is believed about headers and its own L1-confirmed anchor records; the command does not
  re-verify them.
- **The donor and the files are untrusted** in what they can make the new node accept: the donor may be another
  organisation's node, a store anyone can write, or a disk that went bad. The worst a donor may achieve is a refusal
  or a slow start, never an accepted state that a quorum did not certify. A donor can always refuse service.
- **The state is bound to a quorum, not to one key.** The manifest signature stays (it authenticates the data
  outside the state root, below) but acceptance of `(H, blockHash, stateRoot)` and the state rests on the quorum
  certificate and the recomputed trie (D5, D6).
- **Data outside the state root** (blocks below the tip, outcome records, the dedupe set, consensus records, the anchor
  journal, the pruning cursors) is authenticated by the member's manifest signature and the file hashes, and the
  headers additionally by their hash chain to the certified tip (D5). A wrong value here can affect only the restored
  node's own behaviour, which the protocol already tolerates from any faulty member; it cannot make a quorum certify
  anything. Peers check every block they catch up from it by its certificate.
- **Confidentiality.** A checkpoint holds everything the node holds, message bodies included. Donor routes are
  privileged (D3); a published copy is exactly as private as its bucket (ADR-076 Q7's rule applies). Store and API
  credentials are node- or operator-local and never logged.
- **L1.** A script anchor's datum (chain id, height, block hash, state root, member keys, threshold) advances only
  with the threshold of the datum's members, enforced by the validator back to the one-shot thread mint (user guide
  §5.3, §5.4). A metadata anchor is signed by the anchor wallet only (§5, §5.2) and proves nothing about members. In
  this ADR an anchor bounds freshness (D9); it is not the acceptance root (§5 explains why and Q2 keeps the direct L1
  check open).

## 4. Decisions

### D1. One command: `appchain bootstrap`

```
yano.sh appchain bootstrap --from <source> [--node-dir yano-node] [--chain <id>]
                           [--trust <node-url>] [--api-key <key>] [--trust-api-key <key>] [--timeout <s>]
                           [--start] [--yes]
```

`<source>` is a donor node (`https://host:port`, D3), a published copy (`s3://bucket/prefix`, an `https://` read URL,
or `file:<dir>`, D3) or a local snapshot directory. The command reads the node directory that `appchain join` set
up (`cli/NodeDir.java`; `yano.app-chain.storage.path` is written by `cli/NodeConfig.java:76`) for the chain id,
configured members and threshold, storage tier, store path and the member's public key. In order:

1. Refuse unless the node is stopped and `<storage.path>/<chain-id>` is absent or empty (D8).
2. Fetch the manifest and signature; run the manifest checks (D5 step 1) and the tier check from the manifest (D7)
   **before any file is transferred**; show height, size, file count, donor tier fields and the freshness check (D9),
   and ask (or `--yes`).
3. Transfer the files into a staging directory, resumably (D4).
4. Verify the staged copy (D5, D6).
5. Install: rename the staging directory to the store path, then write the member's cutover marker from the donor's
   (D8).
6. Release the donor's snapshot (D3) and print `Next: yano.sh appchain start`, or start the node (`--start`, the
   `start` command's path, `cli/StartCommand.java`) and wait for `Restored snapshot bound to manifest`.

The first start then runs today's checks unchanged (§1.2), so a store installed by the command and one copied by hand
are judged by one rule.

Rejected: folding this into `appchain join` (a resyncing or rebuilt node needs it without a new `join`); a node-side
"bootstrap on first start" setting (a setting, and a TB transfer inside the node's start-up).

### D2. Format: the existing snapshot and manifest, three fields added, the cutover marker carried

- The snapshot stays a RocksDB checkpoint with `snapshot-manifest.json` and `.sig` (no new format).
- **Pruning fields (in place, manifest version 2).** The writer adds `bodiesPrunedThrough` (`pruneCursor`,
  `core/AppLedgerStore.java:1078`), `historyPrunedThrough` (`historyPruneCursor`, `:1394`) and
  `oldestProvableHeight` (the trie watermark, `mpfProofPruneWatermark`, `:703`), read from the checkpoint like the
  tip. `verifyPostOpen` binds them, so a manifest never misstates them. They let the command refuse a tier mismatch
  before transfer (D7); `requireStoreHolds` at start stays the authority.
- **Cutover marker.** Before writing the manifest, the snapshotting node (and the offline `cutover snapshot`) copies
  its own `<chain-id>.cutover.json` into the snapshot directory as `cutover-marker.json`, so the file hashes and the
  signature cover it. Installation adopts from it (D8). RocksDB ignores the extra file; it stays in the store, so the
  first start's file-hash check still matches.
- **Streamed hashing.** `sha256Hex` streams the file (fixed buffer) instead of `Files.readAllBytes`, for both writer
  and checker, so memory does not grow with file size and no file-size limit applies.
- A manifest without the new fields is refused at verification (preview rule).

Rejected: a chunked container or archive format (tar, CBOR chunks): the checkpoint's files already are immutable
chunks with hashes; a container would add a format and a re-pack of a TB.

### D3. Where snapshots come from: on demand from a donor, or a published copy

- **On demand from a donor node (the default).** `POST /app-chain[/chains/{id}]/snapshot` no longer takes a path: the
  node writes the checkpoint under `<storage.path>/snapshots/<chain-id>/<height>-<id>/` and answers `202` with the
  id; manifest writing (which hashes every file, §1.4) runs off the request thread. New routes, all annotated
  `@AppChainAccess(PRIVILEGED)` (an unannotated GET would be `READ`, `rest/AppChainAccess.java:13-14`):
  - `GET …/snapshots/ledger/{id}`: state (`creating`, `ready`, `failed`) and, when ready, the manifest and signature;
  - `GET …/snapshots/ledger/{id}/files/{relative-path}`: the file's bytes, with HTTP `Range`;
  - `DELETE …/snapshots/ledger/{id}`.
  The node keeps at most two served snapshots per chain (a third request deletes the oldest) and deletes one 24 hours
  after its last read, and at start any older than that. A checkpoint shares SST files with the live store by hard
  links, so it costs little disk at first but holds compacted-away files; the bound keeps that small. These limits
  are constants, not settings.
- **A published copy (optional).** `yano.sh appchain snapshot publish --from <donor-url> --to <store>
  [--keep 2]` runs the donor half of D1 and writes the copy to a `file` or `s3` target through the
  `state-publication-store` contribution kind (ADR-076 D7: create-only, `list` and authenticated `get`). Keys:
  `v1/<namespace>/ledger-snapshots/<height>-<id>/snapshot-manifest.json` and `.sig`, and each file under
  `v1/<namespace>/ledger-snapshots/files/<sha256>`. Content addressing fits the store key rule
  (`StatePublicationStore.KEY`, `v[0-9]+(/[a-z0-9][a-z0-9._-]*)+`, which RocksDB names such as `CURRENT` and
  `MANIFEST-000005` do not), and an SST present in an earlier copy is not uploaded again. Manifest last, as in
  ADR-076 D7. Periodic publication is a scheduled run of this command (cron or a timer), not a node feature.
  `--keep` deletes older manifests and the files no kept manifest names (Q4).
- A `file:` or `https://` source reads the same layout. A plain local directory (a hand copy) is read as is.

Rejected: periodic publication by the node (a scheduler, settings, store credentials on every validator, and TB
uploads competing with block production); unprivileged donor routes (a checkpoint holds more than a READ key may
see); serving the live store's files directly (they change while being read).

### D4. Transfer: per file, resumable, verified before install

- Staging directory `<storage.path>/<chain-id>.bootstrap/` on the store's filesystem, so install is a rename. It holds
  the pinned manifest and signature, each completed file under its relative name, and at most one partial file per
  transfer stream as `<name>.part` (outside the final names).
- A file is complete when its size and streamed SHA-256 equal the manifest's; it is then renamed from `.part` and
  never fetched again. A `.part` resumes with `Range: bytes=<length>-`. A finished file whose hash differs is deleted
  and fetched once more; a second mismatch stops the command naming the file. Up to four files are fetched at once
  (a constant).
- **Resume** is a rerun of the same command. It continues only if the source still serves the pinned manifest (same
  signature bytes); otherwise it says so and, with `--yes`, discards the staging directory and starts again from a new
  snapshot.
- Nothing is installed until every file is complete and D5–D7 pass; a failure leaves the staging directory for a
  rerun and never touches the store path.

Rejected: sub-file chunk hashes (a new format; 64 MiB files make a refetch of one file cheap); rsync or a separate
transfer daemon (a dependency, and the donor would need shell access).

### D5. What the new node trusts

The staged copy is accepted only when all of these hold. Steps 1–3 run with nothing but the node's configuration;
step 4 runs when `--trust` is given.

1. **Manifest** (today's pre-open check, `verifyPreOpen` with `recordStart` false, plus D2's fields): signer is a
   configured member key, the signature verifies, the chain id and state identity are the configured ones, every
   file's SHA-256 matches, and on a read-only open `verifyPostOpen` binds the tip, root, epochs, anchor and the pruning
   fields.
2. **Quorum certificate at `H`.** `verifyTipCert`'s rule (`core/AppLedgerRuntime.java:6445-6504`): the tip hash
   recomputes, its consensus context equals the context at `H`, and its certificate holds a threshold of valid,
   distinct member signatures. **The membership at `H` must be known without trusting the snapshot:** either the
   snapshot's `member_epochs` hold only the genesis epoch and it equals the configured members and threshold, or
   `--trust` confirms the header at `H` (step 4), whose consensus context digest commits to the members and threshold
   at `H` (`AppChainEngine.consensusContextDigest`, `core/AppChainEngine.java:405-420`). Otherwise the command
   refuses: "membership changed since genesis; name a node you trust with --trust".
3. **Header chain.** Every retained header from the lowest the snapshot holds up to `H` links by `prevHash` to the
   next, so every stored header is the certified tip's ancestor. (Every tier keeps every header, ADR-071 D9 floor.)
   Signatures below `H` are not checked; a node never needs them to start, and peers catching up from this node check
   each block's certificate themselves.
4. **Trusted node (optional, recommended).** The `--trust` node's block at `H` has the same hash and state root (its
   block routes, as `cli/NodeTrust.java` reads them on #237). If its tip is below `H` the command waits up to its
   `--timeout` (default 300 s, as `start`) for it, then refuses.
5. **State.** The trie below `stateRoot(H)` recomputes (D6).

The manifest signer stays required: it authenticates data outside the state root (§3). The L1 anchor bounds
freshness (D9). Neither one alone can make a snapshot acceptable.

Rejected:
- **The manifest signature alone** (today's root for the trie below the stored root): this ADR wants the state bound
  to a quorum-certified root, recomputed.
- **The L1 anchor as the required root.** Only script anchors are threshold-signed; metadata anchors (the default
  mode, user guide §5) carry the wallet's signature only; a snapshot's tip is almost never an anchored height, so the
  anchor would still need the header chain and the membership from the anchor to `H`; and the CLI has no L1 view (Q2).
- **Checking every certificate from genesis** (a Mithril-style chain): at one block a second it is tens of millions
  of signature checks a year of history, and it still does not authorize a membership change, which is decided by
  executed governance, not by headers. Known membership plus the tip certificate gives the same assurance at `H`.

### D6. The state root is recomputed, not just compared

After the read-only open, the command walks the MPF from `stateRoot(H)` and recomputes every reachable node's
commitment with the chain's commitment scheme, as `SnapshotMpfIntegrity` does
(`core/SnapshotMpfIntegrity.java:39-70`, `MpfCommitmentScheme` with Blake2b-256), and refuses on a missing node or a
mismatch, naming the node's path. Unlike that class it keeps no set of visited nodes: a depth-first walk holds one
path of nodes (MPF nodes are addressed by their commitment, so the walk cannot loop without a hash collision), which
keeps memory to a few MiB whatever the state size, inside the 2 GB heap minimum. Shared subtrees, if any, are hashed
again; that costs time, not memory.

The walk covers every live entry, including every per-block entry (ADR-071 D1–D3: per-block message root, outcome
root, parent state root), so outcome records stored outside the trie are checkable against verified roots afterward.
It does not read old trie versions. Cost, an estimate to be measured in M1 (T13): one random read and one Blake2b per
node; ADR-076 §8 T4 suggests about 20 minutes to materialize 40 M entries on the disk path, the same order.

The node's own start keeps today's cheaper root-equality check (§1.2); the walk runs once, in the command, where the
files are new.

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
  removes that clause. The command uses whatever `requireStoreHolds` says on the build it runs from, through the same
  method.)
- **Lean nodes take lean snapshots.** A `prune-history` node bootstrapped from a full-block donor would transfer every
  body only to prune it. The command shows the snapshot's size and, when the target is `prune-history` and the
  snapshot has no body cursor, says that a `prune-history` donor would be smaller and asks (or `--yes`). It does not
  slim the checkpoint (non-goal). A chain that expects lean joiners runs or publishes from at least one
  `prune-history` node.
- **`archive` joiners.** ADR-076 D1: a node's state history archive starts at the first height it commits after a
  snapshot install, so heights up to `H` are a reported gap until `appchain history import` or a shared store prefix
  fills them (ADR-076 D9, D11 "Joining"). The command prints that next step; it does not import.
- **MPF only.** `classic-jmt` chains have no D6 walk; the command refuses them and the manual §14.3 flow stays
  for them.

### D8. Installation and the cutover marker

- The store path must be absent or an empty directory. A non-empty store is refused, naming user guide §14.6 (resync)
  and §14.3 (move it aside first).
- Install is `rename(<chain-id>.bootstrap → <chain-id>)` on one filesystem, then a directory fsync; the staging-only
  files (`.part`, the pinned manifest copy) are gone before the rename.
- The member's marker is written with today's `AppChainCutover.adopt` from the carried `cutover-marker.json` and the
  member's public key (from the node directory). `adopt` already checks that the store's tip is at or above the
  donor's target and on the target block (`core/AppChainCutover.java:983-998`) and is idempotent on retry
  (`alreadyWritten`, `:1019-1036`).
- A crash after the rename and before the marker leaves a store with a manifest and neither marker file; a rerun
  recognises it (manifest present, no `.restore-in-progress`, no `.manifest-verified-v2`, staging absent) and only
  adopts.
- The command never writes `.manifest-verified-v2`: only a successful first start does (§1.2).

### D9. Freshness: not behind the newest anchor

When a freshness source is available the command refuses a snapshot with `H < A`, where `A` is the newest canonical
L1-confirmed anchor height (`AnchorConfirmations.newestConfirmedHeight`, reported as `anchor.canonicalAnchoredHeight`
in status on #237, `40a7a6dd4`). The source is the `--trust` node, otherwise the donor node when the source is a node;
a published copy without `--trust` has none, and the command shows the snapshot's height and age instead.

Why the anchor and not a maximum age: it is the chain's own clock and needs no setting; with `H ≥ A`, every peer,
`prune-history` ones included, serves catch-up from `H` until the anchor moves more than
`retention.keep-blocks` (user guide §13) past `H`, because a peer's horizon is its anchor less `keep-blocks`
(ADR-071 D9, ADR-076 D11 rule 1); and the restored node then holds the trie version of
the anchored height, which the donor pinned (ADR-071 I14), so it serves proofs against the current anchor at once. A
stale snapshot is not wrong, only slow, so the donor is a sufficient source here.

### D10. One verifier

`appchain cutover verify-snapshot` and `bootstrap` run the same verification (D5 steps 1–3, D6, D7), so a hand copy
can be checked with the same rule. `cutover snapshot` (offline) writes the D2 manifest fields and the marker file like
the runtime does.

## 5. Mithril compared

| | Mithril (Cardano node bootstrap, §1.5) | This ADR |
|---|---|---|
| Idea | start from a certified snapshot, not from genesis | the same |
| Signers | stake pool operators, by a stake-weighted lottery (`k`, `m`, `phi_f`) | the chain's permissioned members, a fixed threshold |
| What is signed | a message over the immutable files, chained to the previous certificate's AVK | each block header (finality certificate); the snapshot manifest by one member |
| Trust root | a genesis certificate signed with a genesis key; the client walks the chain back | the configured genesis membership, or a node of the operator's own organisation when membership changed (D5) |
| Ledger state | in "ancillary" files that "can't be currently signed by the Mithril protocol", signed with one Ed25519 key | the state root is in the certified header; the trie is recomputed (D6); the rest is signed by one member key |
| L1 role | none (Mithril certifies L1 itself) | the newest L1 anchor bounds freshness (D9); script anchors are threshold-signed and could become a root later (Q2) |
| Distribution | aggregator and CDN, public | the donor's privileged routes, or a store the operator chooses (D3) |
| Resume | not described on the bootstrap page | per-file resume (D4) |

The difference that matters: Mithril must certify a stake distribution it learns from the chain, so it chains
certificates to genesis. Our members are known and few; the new node knows them from its sealed chain file, and when
they changed it asks a node its operator already trusts. Mithril binds its ancillary ledger-state files with one
key; here the state is bound to the certified root and recomputed.

## 6. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| I1 | The command installs nothing, and never writes the store path, unless every check of D5 (steps 1–3, and 4 when `--trust` is given), D6 and D7 passed on the staged files that are installed. | D4, D5, D6, D7, D8 |
| I2 | A snapshot is accepted only if the certificate of block `H` holds a threshold of the membership at `H`, and that membership is the configured genesis epoch or is committed by a header the trusted node serves. | D5 |
| I3 | The installed trie below `stateRoot(H)` is complete and every reachable node's commitment recomputes. | D6 |
| I4 | A file counts as transferred only when its size and SHA-256 equal the pinned manifest's; resume never mixes files of two manifests. | D4 |
| I5 | The tier check before transfer and `requireStoreHolds` at start agree, because they read the same values through the same method (D2's fields are bound by `verifyPostOpen`). | D2, D7 |
| I6 | The first start after `bootstrap` runs exactly today's restore checks and writes `.manifest-verified-v2` only if they pass. | D1, D8 |
| I7 | Donor snapshot routes are privileged; a donor keeps at most two served snapshots per chain and none longer than 24 hours after its last read. | D3 |
| I8 | With a freshness source, `H ≥ A`. | D9 |
| I9 | The command's memory does not grow with file size or state size (streamed hashing, bounded transfer buffers, a path-bounded trie walk). | D2, D4, D6 |

## 7. Compatibility

- **Manifest.** Version 2 changes in place: three fields and one carried file. Snapshots written before are refused by
  the new verifier (preview rule); take a new one.
- **REST.** `POST /snapshot` loses `path` (the QA `appchain-extensions` snapshot step and the user guide change with
  it); three privileged routes are added. No consensus or peer-protocol change; old and new nodes interoperate.
- **CLI.** New verbs `bootstrap` and `snapshot publish`; `cutover verify-snapshot` gains D5–D7's checks.
- **Stores.** New keys under `v1/<namespace>/ledger-snapshots/`; ADR-076's `history/` keys are untouched. `--keep`
  needs a `delete` on `file` and `s3` (Q4).
- **No settings.** Every limit above is a constant or a command flag.

## 8. Verification

Independent evidence: tampering is produced by editing bytes on disk, not by the code under test; trie checks are
also compared with a node that executed every block (T14).

| ID | Test | Milestone |
|---|---|---|
| T1 | Tampered file: flip one byte in one SST of a staged copy; the command refuses naming the file, installs nothing. I1, I4 | M1 |
| T2 | Tampered trie: rewrite one MPF node value and fix up the manifest hashes and signature with a member key; D6 refuses naming the node's path. I3 | M1 |
| T3 | Wrong chain: a snapshot of another chain (different chain id; same id, different genesis id); refused before transfer. | M1 |
| T4 | Signer not a configured member; signature over different bytes; both refused before transfer. | M1 |
| T5 | Changed membership: a governed chain after a member add; without `--trust` refused with the message of D5 step 2; with `--trust` accepted. I2 | M1 |
| T6 | Certificate below threshold, or with a signer outside the membership at `H`, with a re-signed manifest: refused. I2 | M1 |
| T7 | Header chain broken below the tip (one header's `prevHash` changed, manifest re-signed): refused. | M1 |
| T8 | Tier mismatch: `prune-history` snapshot into `archive` and `prune-proofs` nodes refused before transfer with the fitting tier named; into `prune-history` accepted; full-block snapshot into `prune-history` asks. I5 | M1 |
| T9 | Manifest fields lie: a snapshot whose manifest states cursors 0 over a pruned store is refused at `verifyPostOpen`. I5 | M1 |
| T10 | Interrupted download resumed: kill the command mid-file and mid-set; rerun fetches only missing and partial files (count the bytes served) and installs an identical store. I4 | M2 |
| T11 | Donor snapshot replaced between runs: rerun detects the new manifest and does not mix files. I4 | M2 |
| T12 | Stale snapshot behind the anchor: `H < A` refused with `--trust` and with a node source. I8 | M2 |
| T13 | Scale: 1 M and 10 M accounts on the 250 M benchmark state; time of transfer, hashing and D6; heap stays flat. I9 | M2 |
| T14 | End to end on the devnet cluster: bootstrap a third node from a member, `--start`, it catches up and votes; its state root at a later height equals the others'; the same with a `prune-history` donor and with a published `file` copy. I6 | M2, M3 |
| T15 | Donor limits: a third request evicts the oldest; a 24 h unread snapshot is removed; READ keys get 403 on every route. I7 | M2 |
| T16 | Crash between rename and marker: rerun only adopts; first start binds and marks. I6 | M1 |

## 9. Milestones

| ID | Scope | Entry gates | Exit criteria |
|---|---|---|---|
| M1 | D2 (fields, carried marker, streamed hashing), D5 steps 1–3, D6, D7, D8, D10; `bootstrap --from <local dir or file:>`; `--trust` header check | ADR accepted; ADR-076 M4 (#236) and #237 merged into the stack this builds on (anchor journal, `NodeTrust`) | T1–T9, T16 pass; `cutover verify-snapshot` uses the same verifier; unit tests under `framework/core` and `tooling/appchain-cli` |
| M2 | D3 donor routes and expiry, D4 transfer and resume, D9, `--start` | M1 | T10–T15 pass; T13 recorded in `adr/benchmarks/077-m2/` |
| M3 | `appchain snapshot publish`, store sources, content-addressed keys, `--keep` | M2; the store SPI `delete` decision (Q4) | T14 from an `s3` (MinIO) and a `file` store; an unchanged SST is not uploaded twice |
| M4 | Docs: user guide §14.3 rewritten around the command (manual steps kept as what it does), `www` operations page, QA `appchain-extensions` snapshot step, ADR index | M3 | The docs' commands run as written in the release QA |

## 10. Risks

- **Long first verification.** D6 and hashing add minutes to tens of minutes on large states (§1.4, T13). Accepted: it
  runs once, before the node starts, and the transfer dominates.
- **Donor disk.** A served checkpoint holds compacted SSTs while it exists. Bounded by two per chain and the 24 h
  rule (I7).
- **Membership changed and no trusted node.** A new organisation joining a governed chain whose membership has
  changed needs `--trust` (any node its operator chooses to trust) until Q2 adds an L1 path.
- **Wrong trust choice.** `--trust` is believed. Same rule and same responsibility as `appchain history --trust`.
- **Published copies are as private as their bucket**; a public bucket publishes every message body.

## 11. Related findings (out of scope)

- The start-time pre-open check accepts only configured member keys as manifest signers
  (`core/SnapshotManifest.java:158-162`, `configuredMembers`), so a member added later by governance cannot be a donor
  for nodes whose configuration predates it. Q3.
- `cutover verify-snapshot` on the base reads the raw `anchor_last_*` metadata; #237 moves it to the confirmation
  journal. M1 builds on #237.
- The legacy `.manifest-verified` marker path (`core/SnapshotManifest.java:40-45`, `:174-179`) predates the preview
  rule; removing it is a separate clean-up.

## 12. Open questions

- **Q1. Default donor route vs published copy.** Lean: on demand from a donor is the default (no new background work,
  no retention); `snapshot publish` for chains that want unattended joins or cross-organisation distribution.
- **Q2. L1 as a trust source in the CLI.** A script-anchor datum gives members and threshold at `A`, threshold-chained
  to the thread mint: a root for D5 step 2 when membership changed and no trusted node exists. It needs an L1 read
  path in the CLI (the node's Cardano view, or a configured query service) and the header chain from `A` to `H` with
  no membership change between. Lean: not in v1; revisit when a governed chain needs joins without a trusted node.
- **Q3. Signer set.** Lean: keep "a configured member" for the manifest signature (today's rule) and document that a
  donor's key must be in the joiner's configured members; widen to "members at `H`" only together with Q2.
- **Q4. Store retention for published copies.** Content-addressed files need deletion by reference (`--keep`), so
  the store SPI gains `delete` for `file` and `s3`. Alternative: per-snapshot prefixes and bucket lifecycle rules,
  with no dedupe (a full re-upload per publication). Lean: content addressing with `delete`.
- **Q5. Verification depth for a same-organisation donor.** With the donor equal to the `--trust` node, D6 still runs.
  Lean: keep it always; one path, and it also catches a bad disk.
- **Q6. Command name.** `appchain bootstrap` (top-level, beside `join`/`start`) or `appchain snapshot fetch` (beside
  `publish`). Lean: `bootstrap`, with `snapshot publish` for donors.

## 13. Pinned references

- Mithril documentation, mithril.network, read 2026-12-18: `/doc/mithril/advanced/mithril-protocol/` ("Mithril
  protocol"), `/doc/mithril/advanced/mithril-protocol/protocol` ("Protocol phases": `k`, `m`, `phi_f`),
  `/doc/mithril/advanced/mithril-protocol/certificates` ("Certificate chain design"),
  `/doc/mithril/advanced/mithril-network/signer` ("Mithril signer"),
  `/doc/manual/getting-started/bootstrap-cardano-node` ("Bootstrap a Cardano node"; its example output shows
  `mithril-client 0.7.6`). Quotations in §1.5 are from these pages on that date; the site is unversioned, so later
  readers should re-check them.
- Code: `integ/all-2026-12` at `3f1f45827`; `fix/anchor-canonical-reads` (PR #237) at `b0972425e`; ADR-076 at
  `b5db7f1ef` (PR #230).
- SHA-256 rate: `openssl dgst -sha256` (LibreSSL 3.3.6) on a 1 GiB random file in the page cache, Apple M4 Max,
  2026-12-18: 0.49 s real.

## Revision history

- **r1** (2026-12-18): initial proposal.
