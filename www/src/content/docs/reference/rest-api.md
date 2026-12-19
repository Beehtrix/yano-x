---
title: "REST API"
description: "Base path: <artifact-api-prefix>/app-chain, by default /api/v1/app-chain."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/site/reference-rest-api.md"
---
Base path: `<artifact-api-prefix>/app-chain`, by default `/api/v1/app-chain`.

The prefix is fixed into each JVM, native, or container artifact at build time
with `-PyanoApiPrefix=<path>`. It is not editable launch configuration, and
changing it requires a rebuild.

Yano's API calls an app ledger an *app chain*, so the paths say `app-chain`.

## Chain scoping

Every app ledger endpoint is chain-scoped:

```text
/api/v1/app-chain/chains/{chainId}/...
```

`GET /api/v1/app-chain/chains` lists the hosted chains with their tip height
and state root.

Some endpoints also answer without the `chains/{chainId}` segment, but only
while exactly one chain is configured. With several chains those aliases
return `400`, and with none they return `503`. They are hidden from the
OpenAPI document, and these endpoints have no alias at all: `query`,
`identity`, `admin/members*`, `admin/threshold`, `proof-subjects/*`,
`snapshots/*`, `admin/snapshots/*`, and `observations/*`. **Use
`chains/{chainId}` in every integration.** Swagger UI at `/q/swagger-ui/`
documents the chain-scoped surface; the app-chain OpenAPI group is
`/q/openapi-app-chain` (`/app-chain/chains/{chainId}/...` and
`/plugins/{bundleId}/...`).

## Access

Each endpoint has one access level:

| Level | Who may call it |
|---|---|
| **Read** | Anyone, unless `yano.app-chain.api.auth.enabled=true`; then any configured key. Some reads use POST because they carry parameters. |
| **Submit** | Like a read, except a topic-restricted key (`key=topicA\|topicB`) may submit only to its topics. |
| **Privileged** | Only a full API key from `yano.app-chain.api.keys`, even when broad authentication is off. Without a configured key these calls fail closed. |
| **Snapshot admin** | Only a key from `yano.app-chain.api.snapshot-admin-keys`. |

Send the key in the `X-API-Key` header. An unannotated `GET` is a read and any
other unannotated method is privileged, so a new endpoint is never public by
accident.

<!-- illustration: rest-explorer -->

## Endpoints

All paths below are relative to `/api/v1/app-chain/chains/{chainId}`.

### Chains and status

| Method and path | Access | Purpose |
|---|---|---|
| `GET /status` | Read | Role, tip height, state root, pool size, peer connectivity, counters, anchor and sink progress. |
| `GET /tip` | Read | `{chainId, height, stateRoot}` of the last finalized block. |
| `GET /blocks/{height}` | Read | Hashes, roots, the origin proposer, certificate signature count, `certifiedView` (the view of the certificate this node serves, which can differ between members), and the full message list. |
| `GET /blocks?from=&limit=` | Read | Block summaries, ascending, with `messageCount` and `certSignatures`. Defaults to a window ending at the tip. |
| `GET /state/identity` | Read | The genesis-selected commitment profile and the current root. |
| `GET /state/oldest-provable` | Read | `oldestProvableHeight`: the start of this node's trie-version window. Anchored versions it keeps below that still have proofs. |
| `GET /anchor/commitment` | Read | The newest L1-confirmed anchor of this chain: `anchoredHeight`, `stateRoot`, `blockHash`, `transactionHash`, `l1Slot` and its provenance. `?height=<h>` answers the retained one at exactly that height (the node keeps its last 256 confirmed anchors); `404` `CONFIRMED_ANCHOR_UNAVAILABLE` when there is none. |

### Messages

| Method and path | Access | Purpose |
|---|---|---|
| `POST /messages` | Submit | Body `{"topic":"...","body":"<text>"}` or `{"topic":"...","bodyHex":"<hex>"}`. Returns `202` with the content-derived `messageId`. |
| `GET /messages?limit=100&topic=...` | Read | Recently accepted messages, local and gossiped, with sender, sequence, body hex, and source. |
| `GET /messages/{messageIdHex}` | Read | One finalized message: position (`height`, `index`) plus full content. `404` until it is final. For an id this node re-sequenced, the finalized message under its new id with `resequencedFrom`; `410` `DROPPED_STALE` for an accepted id that can never be final. `410` `PRUNED` for history this node pruned (see [pruned history](#pruned-history)). |
| `GET /messages/by-topic/{topic}?fromHeight=&limit=` | Read | Finalized message references on a topic, ascending. |
| `GET /messages/by-sender/{senderHex}?fromHeight=&limit=` | Read | Finalized message references from a member key, ascending. |
| `GET /stream?fromHeight=&topic=` | Read | Server-sent events of finalized messages: replay from `fromHeight`, then live. |

### Proofs and evidence

| Method and path | Access | Purpose |
|---|---|---|
| `GET /state/proof/{keyHex}` | Read | Profile-tagged inclusion or exclusion proof for a canonical state key at the tip or a retained `?height=`. To prove a message, use `messages/{messageId}/proof-package` or the `finalized-block-messages-v1` typed proof subject at its block's height. A `finalityCertificate` signed in a later view than the block header has `scheme` 1 and its `view`. |
| `GET /state/entry/{keyHex}` | Read | The same lookup without proof bytes. |
| `GET /proof-subjects` | Read | The typed proof subjects this chain offers. |
| `POST /proof-subjects/{subjectId}/proof`, `.../package` | Read | Typed proof in application language. See [State and proofs](/concepts/state-and-proofs/). |
| `GET /messages/{messageIdHex}/proof`, `.../proof-package` | Read | A proof that a finalized message is recorded. |
| `GET /evidence/{messageIdHex}` | Read | A portable, offline-verifiable evidence bundle for a finalized message. |
| `POST /proof/verify` | Read | Verify a proof on the node. |
| `POST /query/{path}` | Read | Run the state machine's read hook against one committed snapshot. |

### Topic registry

On a chain sealed with a `topics:` block. Without one, or before the chain's first
block, `GET /topics/config` answers `{"enabled": false}`. See
[topic policies](/concepts/topic-policies/).

| Method and path | Access | Purpose |
|---|---|---|
| `GET /topics/config` | Read | The committed topic configuration: creation modes, `unregistered-topics` and limits. |
| `GET /topics/entries/{name}` | Read | One registry entry: its active revision (owners, policy, `retired`), `head` and pending count. Encode a namespace's trailing slash, as in `freight%2F`. A field the entry inherits is `null`. `404` if there is none. |
| `GET /topics/resolve?topic=` | Read | A topic's effective outcome at the tip, without proofs: `POLICY` with the policy and the entries it came from, `UNREGISTERED_OPEN`, `UNREGISTERED_REJECT` or `DISABLED`, plus its `effectivePolicyDigest`. |
| `GET /topics/proof?topic=&height=` | Read | `topic-policy-v1`: key proofs, against the root of block `height - 1`, of everything that decides the topic's outcome for block `height` (default: the next block). `height` must be at least 2. A height whose parent state this node pruned answers `410` `STATE_PRUNED`; a future height answers `404`. `topics resolve` verifies it. |
| `GET /topics/schemas/{hash}` | Read | The canonical IR of a payload schema, as `irHex`. |
| `GET /topics/receipts/{messageId}` | Read | The outcome of a registry command, or of the vote that decided a governance command, such as `{"code": "ACCEPTED", "activation": 38}`. Kept for `max-command-ms` after inclusion; other messages answer `404`. |
| `POST /admin/topics/governance` | Privileged | This member's vote on a topic-governance command. Body `{"commandHex":"..."}`; returns `202` with the `messageId`. `topics approve` calls it. |

Owners, registrars and claimants submit their signed commands with
`POST /messages` on the topic `~topics/registry`; `topics submit` does this.

### Effects

| Method and path | Access | Purpose |
|---|---|---|
| `GET /effects?fromHeight=&limit=` | Read | Emitted effect records, ascending. |
| `GET /effects/{height}/{ordinal}`, `.../proof` | Read | One effect record with this node's runtime status, and its proof. |
| `GET /effects/stats` | Read | Effect counters. |
| `POST /effects/claim` | Privileged | An external worker claims effects to execute. |
| `POST /effects/{height}/{ordinal}/report` | Privileged | An external worker reports a result. |
| `POST /effects/{height}/{ordinal}/requeue`, `.../cancel` | Privileged | Operator controls for one effect. |

### Authenticated snapshots

| Method and path | Access | Purpose |
|---|---|---|
| `GET /snapshots?series=&cursor=&limit=`, `GET /snapshots/{series}/{sequence}`, `GET /snapshots/status` | Read | Snapshot descriptors and status. |
| `POST /snapshots/{series}/{sequence}/proof`, `POST /snapshots/proof/verify` | Read | Prove and verify entries of a snapshot. |
| `POST /admin/snapshots/{series}/{sequence}/{archive\|restore\|evict}` | Snapshot admin | Start a lifecycle job. |
| `GET /admin/snapshots/jobs`, `GET /admin/snapshots/jobs/{jobId}` | Snapshot admin | Lifecycle job status. |

### Operations

| Method and path | Access | Purpose |
|---|---|---|
| `GET /identity` | Privileged | Redacted identity digests, including `pluginCatalogFingerprint`, for comparing members. |
| `GET /state/integrity` | Privileged | The node's state integrity check. |
| `POST /snapshot` | Privileged | Atomic ledger snapshot for member onboarding. Body `{"path":"<fresh dir>"}`. |
| `POST /replay` | Privileged | Replay an archive's blocks after a snapshot restore. See [archive replay](#archive-replay). |
| `POST /admin/pause`, `POST /admin/resume` | Privileged | Pause or resume local submissions. |
| `POST /admin/drain-pool` | Privileged | Drop all pending, unfinalized messages. |
| `POST /admin/force-anchor` | Privileged | Anchor the current tip now. |
| `POST /admin/history/drop-unreadable` | Privileged | Drop queued state history heights whose write record is missing a part or cannot be decoded. Body `{"from": H, "to": H}`; `409` if any of them reads, `400` if not all are queued. They become a gap with a `dropped-unreadable` skip note until `appchain history import` fills it. RocksDB file corruption is not repaired this way: restore the ledger. |
| `POST /admin/anchor/bootstrap` | Privileged | One-time script-anchor bootstrap. |
| `GET /admin/members` | Privileged | Effective member set and threshold. |
| `POST /admin/members/add`, `.../remove` | Privileged | Stage a member key in or out. Body `{"publicKey":"...", "threshold": N}`; `threshold` is optional and static mode only, applied in the same epoch. A change whose result cannot certify blocks is a `400` with code `MEMBERSHIP_QUORUM_INVALID`; adding an existing member with a different threshold is a `400` with code `MEMBERSHIP_ALREADY_MEMBER`. |
| `POST /admin/members/reset` | Privileged | Drop the persisted member override and return to the configured list. |
| `POST /admin/threshold` | Privileged | Set the finality threshold. Body `{"threshold": N}`. |
| `POST /observations/reports`, `POST /observations/wake` | Privileged | Observation reports and wake-ups. |

### Archive replay

`POST /api/v1/app-chain/chains/{chainId}/replay` rebuilds older history on a
node restored from a snapshot. It reads the blocks of an archive ledger and
applies those above this node's tip through the catch-up path, which
re-executes and verifies every block. The node ends with the same roots,
per-block entries and outcome records as the archive. It is privileged: only a
full API key may call it. With exactly one chain configured,
`POST /api/v1/app-chain/replay` also works.

On a static-membership chain, a replay cannot cross a membership change made
through the admin API that the node's store does not already hold: restore a
snapshot taken after the latest change first (user guide §14.2).

```json
{"source": "<archive ledger directory>", "toHeight": 0}
```

| Field | Meaning |
|---|---|
| `source` | Required. A ledger directory on this node's host, opened read-only: an archive node's snapshot or a stopped archive store. |
| `toHeight` | The last height to replay. `0` or absent: the archive's tip. A height above the archive's tip is refused. |

The call returns when the replay ends. For example, after a restore from a
snapshot at height 4:

```json
{"chainId": "...", "fromHeight": 5, "toHeight": 204, "blocks": 200, "elapsedMillis": 1645}
```

`blocks` counts the heights `fromHeight` to `toHeight`; it is `0` when the node
already held the target. Before it starts, the replay checks that the archive's
block where it resumes is this node's. It checks each batch after it is applied,
and the block at the target at the end. It does not fill in history at or below
the node's tip: restore a snapshot older than the history you need.

| Response | Meaning |
|---|---|
| `200` | The node holds the archive's blocks through `toHeight`. |
| `400` | `source` is missing or is not a ledger directory, or `toHeight` is negative or above the archive's tip. |
| `409` | The archive's block differs from this node's, the archive has no block at the next height or cannot be opened, the catch-up path rejected a block, a batch made no progress for 30 seconds, or the chain is not running or does not sequence. |

Errors carry `{"error": "..."}`.

### Plugin routes

Plugins contribute domain routes below `/api/v1/plugins/{bundleId}/`. A route
accepts `GET` or `POST` and declares its own access, read or privileged; a
route that is undeclared or internal answers `404`. A `POST` body may hold at
most 65,536 bytes, and errors are `{"code": ..., "error": ...}`. Plugin catalog
and lifecycle status is under `/api/v1/plugin-operations` and is always
privileged.

## Pruned history

In every [storage tier](/reference/configuration/#storage-tiers) a node answers
`410 Gone` with a typed body for what it no longer holds: every tier prunes
trie versions outside its window (`STATE_PRUNED`), and `prune-history` also
drops block history (`PRUNED`). A page read that a prune overtakes answers the
same `410`, never a partial page or an empty body.
`GET /blocks/{height}` still answers `200` below the history window, with the
header and an empty `messages` list.

**`STATE_PRUNED`**: state at a height outside this node's trie-version window
that is not an anchored version it keeps.

```json
{"code": "STATE_PRUNED", "height": 120, "oldestProvableHeight": 9001, "error": "...",
 "archiveUrl": "https://history.example.org"}
```

`archiveUrl` is present when the node sets `storage.history.public-url`: an
`appchain history serve` for this chain answers
`GET /state/proof/{keyHex}?height=` there with the state proof fields (`key`,
`committedHeight`, `presence`, `valueHex`, `stateRoot`, `proofWireHex`), each
rebuilt and checked against the node's root for the height. It does not return
the height's certified header (block and finality certificate); take that from
a node.

| Route | When |
|---|---|
| `GET /state/proof/{keyHex}?height=`, `GET /state/entry/{keyHex}?height=` | The height is pruned. |
| `POST /proof-subjects/{subjectId}/proof`, `.../package` | A declared subject with `view: "height"` at a pruned height. |
| `GET /topics/proof?height=` | The parent state, at `height - 1`, is pruned. `height` in the body is that parent. |
| `GET /outcomes/{source}/{lookupKeyHex}/proof` | The requested root is pruned. This body carries `rootHeight` in place of `height` and `oldestProvableHeight`. |

**`PRUNED`**: history this node dropped, in the `prune-history` tier. Below
the history window the node names only where history starts:

```json
{"code": "PRUNED", "historyRetainedFrom": 9001, "error": "..."}
```

For a short time a message can have its body stripped while the node still
holds its id; it then answers with its position and `currentMessageId`, the id
it is finalized under (the re-sequenced copy's id when an old id was asked):

```json
{"code": "PRUNED", "currentMessageId": "…", "height": 120, "bodiesRetainedFrom": 9001, "historyRetainedFrom": 101, "error": "..."}
```

| Route | When |
|---|---|
| `GET /messages/{messageIdHex}` | An id this node does not hold, once it dropped history: `historyRetainedFrom` only, not `404`, because the node cannot tell an older message from none. A stripped body whose id is still held: the body with `height`. |
| `GET /evidence/{messageIdHex}` | An id this node does not hold, as above. While the id is held, evidence still answers `200`. |
| `GET /messages/{messageIdHex}/proof`, `.../proof-package` | The same, when the proof cannot be built. |
| `GET /messages/by-topic/{topic}`, `GET /messages/by-sender/{senderHex}` | `fromHeight` (default `0`) is below `historyRetainedFrom`. Page from that height. |
| `GET /outcomes/{source}/{lookupKeyHex}/proof` | The record is older than the history window, or a lookup by key alone missed on a node that dropped history. |
| `GET /stream?fromHeight=` | `fromHeight` is given and below `bodiesRetainedFrom`. The answer is JSON with `bodiesRetainedFrom` and `historyRetainedFrom`; stream from `bodiesRetainedFrom`. An open stream that a prune overtakes is closed; reconnect from there. |

An `archive` node with `storage.history.archive-bodies` strips bodies into its
state history archive. Its `PRUNED` answers for a stripped body (the message
routes and `GET /stream`) add `archiveUrl` when it sets
`storage.history.public-url`; `appchain history serve` there answers
`GET /blocks/{height}` with the height's archived messages, each checked
against the node's stubs and then by id and signature. `GET /blocks/{height}`
on the node reports, for every message, `messageId`, `topic`, `sender`,
`senderSeq`, `bodyHex`, `version`, `chainId`, `expiresAt` and `authScheme`;
below the body cursor `bodyHex` is empty and the block carries
`"bodiesPruned": true` (with `archiveUrl` when set). A `prune-history` node
drops a block's messages below `historyRetainedFrom`: there
`GET /blocks/{height}` answers an empty message list with
`"messagesPruned": true`, and `GET /blocks` marks the summary the same way (its
`messageCount` then comes from the block's permanent entry). An empty list
with `messagesPruned` says nothing about what the block held.

`GET /status` reports trie-version pruning under `stateCommitment.proofPruning`:
`enabled`, `retainHeights`, `intervalSeconds`, `markThreads`,
`stableAnchorHeight`, `requestedPins`, `pinnedHeights`, `retentionFloor` (when
the state machine names one), `degraded` (with `failure`), `lastStartedAt`,
`lastCompletedAt`, `lastRetainFrom` and `lastDeleted`. `deferred` is present
while the last pass was deferred because the anchored heights it must keep
could not be read; it says why. A deferred pass prunes nothing and is not a
completed pass; the next one tries again, and an operator prune fails with the
same reason.

`GET /status` reports the tier and its windows under `storage`: `tier`,
`trieVersions`, `retainHeights`, `keepBlocks`, `archivePeers`,
`oldestProvableHeight`, `pinnedHeights`, `bodiesPrunedThrough`,
`historyPrunedThrough`, `warnings` and `history`. `storage.history` describes
the state history archive (ADR-076): `state` (`OK`; `LAGGING` when the oldest
queued range is past twice a sealing threshold; `DEGRADED` on a gap or while
capture is suspended; `FAILED` when a start check or the last seal failed, with
`failure`; or `OFF` with a `reason` outside the `archive` tier or on a
`classic-jmt` chain), `start`, `queueBytes`, `queueMaxBytes`, `queueHeights`,
`captureSuspended` (with `suspendedReason`), `newestSealedHeight`,
`sealLagHeights`, `oldestQueuedAgeMs`, `segments`, `seals`, `lastSealMillis`,
`lastSealBytes`, `lastSealHeights`, `gapCount`, `gapHeights`, `gaps` (the
oldest 100 gap ranges, each `from`, `to` and the `skipNotes` that explain it,
with `gapsTruncated: true` when there are more), `lastError` when there is
one, and `dir`. A skip note's `reason` is `queue-full`, `low-free-space`,
`free-space-sample-stale`, `record-too-large`, `encoding-failed`,
`no-write-record`, `internal` or `dropped-unreadable`.

Uploads to object stores (`storage.history.stores`) and local deletion add:
`storeNamespace` (the chain's namespace in a store; its objects are under
`v1/<storeNamespace>/history/`), `stores` (empty without stores; else one entry
per store with `alias`, `type`, `state` `OK`, `FAILING` or `NOT_LISTED`,
`segments` and `snapshots` it holds, `listedAtMs`, `uploads`, `uploadedBytes`
and `lastError`), `storeKeyPrefix`, `uploadBacklogObjects` and
`uploadBacklogBytes` (not yet uploaded, counted once per store), `uploads`,
`uploadedBytes`, `lastUploadMillis`, `uploadMaxBytesPerSecond`,
`uploadFailure` (the archive is then `DEGRADED`), `localRetention`,
`uploadLocalMismatches` (local objects that do not match their manifests,
skipped), `deletedSegments`, `deletedSegmentBytes`, `heldByStoreCheck` and
`storeCheckFailure` (objects kept because a store's copy did not read back
equal just before the delete; the archive is then `DEGRADED`), and
`awaitingVerifySegments` with `awaitingVerifyBytes`: segments every store
holds and `local-retention` lets go, kept only because no snapshot at or above
them is verified yet. When these
grow, run `appchain history verify`. A height whose only copy is in a store
counts as covered; a part removed from a store, with no local copy, is a gap.
With `storage.history.archive-bodies` it adds `archiveBodies`, `bodyCursor`,
`archivedThrough` and `archivedThroughAtMs`, `bodiesArchivedFrom` (with
`bodiesNotArchived` when bodies below it were stripped before any body part held
them), `bodySegmentsChecked`, `bodySegmentsStoreChecked`,
`bodySegmentsFetched`, `bodySegmentsRefused`, `bodyLastError`, `stripHeld` and
`stripHeldBy` (what holds the strip), and `bodyArchiveDegraded` when no store
is configured (the archive is then `DEGRADED`).

## Submission semantics

**The node signs with its own member key.** The REST caller is trusted local
input — the same model as a wallet talking to its own node. This is why the API
must not be exposed to untrusted callers without authentication.

**The body is opaque.** Use `body` for UTF-8 text or `bodyHex` for arbitrary
bytes. The framework never parses it; only the state machine does. The
exception is a topic protected by the topic registry: there the body is a
canonical CBOR frame that carries the payload and its write proof, which the
[Java and JavaScript clients](/recipes/topic-session-keys/#use-a-browser-session)
build.

| Response | Meaning |
|---|---|
| `202` with `messageId` | Accepted into this node's pending pool. Not final yet. The node keeps it in play until it is final or expires, unless it restarts. |
| `400` with `code` | The application rejected the command at admission, or the topic policy refused it (a `TOPIC_*` code). |
| `429` | The pending pool reached its local submission limit (75% by default) or is full. Back off and retry. |
| `503` | The node cannot accept submissions right now. |

| Limit | Default |
|---|---|
| `max-message-bytes` | 64 KB |
| `default-ttl-seconds` | 600 — an unfinalized message expires out of the pool |
| `pool.max-messages` | 10,000 |

Topics starting with `~` are reserved for consensus and system traffic.

### Backpressure

When the pending pool holds `pool.local-submit-limit-percent` of its capacity
(75% by default), `POST /messages` returns **429** and the message is neither
stored nor relayed. Back off and retry. The rest of the pool is kept for
relayed copies of other members' messages.

### What 202 means

`202` means this node keeps the message in play until it is finalized or its
TTL runs out, unless this node restarts first: pending messages live in memory
only. If gossip drops it and a later message from this node is finalized first,
the node re-sequences it: it signs the same topic, body and expiry again under
a new seq. Its message id then changes, and `GET /messages/{id}` on this node
points to the new id; the proof routes answer `404` with `status` and
`currentMessageId`, so fetch the proof under `currentMessageId`. `RESEQUENCED`
only names the current id; it is not a claim that the message is still
pending. Read the result under `currentMessageId`; the answer there (final,
`404` after expiry = not included under that id, or `410` `PRUNED`) is the
answer for the message. `GET /messages/{id}` is the one resolver of an old id:
every other route keyed by a message id (proofs, `evidence/{id}`,
`topics/receipts/{id}`, and the ledgers' own receipt routes) is keyed by the
current id, and the framework routes answer an old id with the same `404`
`status` and `currentMessageId`. The alias is
per node, in memory, kept past the message's expiry (bounded, oldest out
first) and gone on a restart, so a plain `404` for an id that was answered
`202` does not prove it was not included. Ids
inside the body, such as a payment's intent id, never change; a non-idempotent
application must carry its own idempotency key in the body, or set
`message.resequence.max-attempts: 0` for stable ids. A message admission now
refuses, or one re-sequenced `message.resequence.max-attempts` times (default
3, at most 16), answers `410` with `status: DROPPED_STALE`; resubmit it. When
the network is saturated, the node answers `429` instead of `202`.

Inbound gossip dropped by a full pool is counted in `GET /status` under
`drops.pool_full`. That is not an error — the sender's own node already holds
the message.

### Replay protection

Every envelope carries a per-sender sequence number. A message whose seq is at
or below the sender's last **finalized** seq is a replay and is rejected at
admission on every ledger node, counted as `drops.stale_seq`. After each commit
every node also drops pooled messages at or below the raised floors, counted as
`drops.stale_purged`.

Gaps are allowed and meaningless — seqs are wall-clock seeded, so a restart
never reuses one. **The seq does not define ordering**; the sequencer does.

```yaml
yano.app-chain.message.enforce-sender-seq: true
```

With that flag the rule becomes consensus-visible: followers reject any block
whose per-sender seqs are not strictly increasing above the finalized floor. It
defaults to off for compatibility, and — like the state-machine id — **all
members must agree on it**.

## Clients

Prefer a typed client over raw HTTP where one exists:

| Artifact | What it adds |
|---|---|
| `yano-x-client` | REST, SSE, and client-side proof verification. |
| `yano-x-composite-client` | Governed-profile finality, one-root MPF, epoch-chain, and authorization-policy verification. |
| `yano-x-spring-boot-starter` | Spring Boot auto-configuration for the client SDK. |
| `yano-x-appchain-testkit` | JUnit 5 `@AppChainCluster` embedded clusters. |

## Deeper reading

The exhaustive API, configuration, security, and operations reference is
[section 4 of the app ledger user guide](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md).
The `AppChainResource` class in
[`framework/rest`](https://github.com/bloxbean/yano-x/tree/main/framework/rest)
is the final word on paths and access.
