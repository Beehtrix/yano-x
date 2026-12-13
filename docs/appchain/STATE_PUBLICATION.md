# State publication and data availability

An `asset-payments` app ledger holds customer funds in Cardano vaults. If every operator disappears, customers
leave through the escape hatch: anyone enters exit mode on L1, and each customer proves their balance or claim
against the last anchored root. L1 carries only that root. The proofs themselves come from somewhere else: a
published copy of the state, a member node, or a proof the customer saved earlier. This page explains where they come
from in each **data-availability mode**, and how to run the `published` mode, in which anyone can rebuild the state
from L1 and public stores with no operator left.

The design is ADR-059 D8g §7 (r28) and the M4a design note; the code is the reference for every setting below.
For running the anchor leader, store outages and the override, see the
[anchor leader handover runbook](ANCHOR_LEADER_HANDOVER.md).

Yano is pre-release. `published` mode has passed unit, integration and self-test gates and live devnet drills with
`file` stores, local Kubo, and the pinned RustFS 1.0.0-beta.9 and Kubo 0.42.0 images
([`DEVKIT_PUBLICATION_DEMO.md`](../../qa/harness/asset-gateway/DEVKIT_PUBLICATION_DEMO.md)); a few drills of ADR-059
§8, M4a criteria 12 and 13, are still open.

## At a glance

| | |
|---|---|
| Genesis settings | `machines.asset-payments.data-availability.mode`, `...data-availability.checkpoint-interval-blocks`, `...receipts.retention` |
| Node settings | `anchor.publication.*` and `state-publication-stores.<type>.targets.<alias>.*`, node-local, never consensus |
| Store plugins | `file` (demo only), `s3` (MinIO, RustFS, AWS), `ipfs` (Kubo), all of contribution kind `state-publication-store` |
| What is published | One change set per anchor advance, and a checkpoint of the whole state every `K` blocks |
| What L1 carries | A pointer in metadata label 7015 on each advance: the change set's hash, size, CIDs and base root, and sometimes a checkpoint attestation |
| Who checks | Every co-signing member compares the published bytes with its own before it signs; clients check every object against L1 |
| Library | `framework/publication` (`yano-x-appchain-publication`): formats, codecs, CIDs and the rebuild client, with no node |

## The three modes

The mode is a genesis setting. It always enters the ledger's settings digest, the default included, so two chains
that differ only in their mode never share a digest, and the mode of a running chain cannot change. Choose it before
the chain's genesis. The scripts, exit mode and every exit path are the same in all three modes; only where exit
proofs come from differs.

| Mode | What it guarantees without operators | Trust label |
|---|---|---|
| `published` | Exits work with every operator gone: anyone rebuilds the state at the frozen root from L1 and the data published to independent stores. | `PUBLISHED` |
| `member-retention` (the default) | Exits work while one member organization survives and serves proofs, or with the user's own saved proofs for the frozen root. | `MEMBER_RETENTION` |
| `none` | Exits need an operator's proofs, or the user's own saved proofs for the frozen root. | `OPERATORS_ONLY` |

The sentences in this table are the ones the ledger reports. The payments domain API returns them under
`trust.dataAvailability` of `GET .../payments/info`: `mode`, `label`, `meaning`, `checkpointIntervalBlocks`,
`receiptsRetention`, and `notices`. In `published` mode a node adds notices about its own stores:

| Notice | When |
|---|---|
| `local files only (demo)` | Every store target of this node is a `file` store. |
| `no independent store declared` | No store target of this node has `independent=true`. |
| `reduced guarantee: an independent store lacks recent change sets until backfill completes` | An `independent=true` store lacks a change set since the latest attested checkpoint, for example after the override. |

The notices are node-local: two members can report different notices for the same chain. A node that co-signs
nothing and names no stores adds none.

### Startup checks per mode

The ledger checks this node's settings when it starts. A refusal names the setting to change.

- **`published`**, on a co-signing member:
  - the L1 the node follows must agree with the domain on mainnet: a node on mainnet (protocol magic `764824073`)
    with a domain whose `address-network-id` is not 1, or the reverse, refuses to start;
  - `anchor.publication.enabled=true` is required;
  - `anchor.publication.min-retrievable` must be at least 2;
  - the distinct store targets must number at least `min-retrievable` (on a mainnet domain, `file` targets are not
    counted);
  - on a mainnet domain, at least one target must be `independent=true`;
  - a node that prunes proofs (`state.proof-pruning.enabled=true`) must also set
    `state.proof-pruning.l1-stable-anchor-floor=true`, because its change-set check needs the trie at the spent
    anchor's root.
- **`published`**, on the anchoring node, when the chain has `forced.*` settings:
  `anchor.max-interval-minutes + anchor.publication.publish-timeout-ms + anchor.publication.verify-timeout-ms` must be
  at most a tenth of `min(forced.heartbeat-timeout-ms, forced.deadline-ms)`.
- **`published`** warnings: the node's distinct store targets (counted by `target-id`, and without `file` targets on
  a mainnet domain) number exactly `min-retrievable`, so one store outage halts new withdrawals; every store is a
  `file` store; no store is declared independent; a store has no read endpoint (the warning names the setting to
  add), so it never counts.
- **`member-retention`**: a member that prunes proofs must set the anchor floor. A co-signing node with
  `anchor.publication.enabled=true` refuses to start, because no other member would produce the change sets it
  checks. Configured stores are ignored, with a warning.
- **`none`**: a co-signing node with `anchor.publication.enabled=true` refuses to start. Pruning without the anchor
  floor is only a warning.

A **mainnet domain** here means `machines.asset-payments.domain.address-network-id=1`.

## What is published

### Change sets

Every anchor advance that is not a pure heartbeat has a change set, `state-change-set-v1`: the state entries that
differ between the root of the anchor the advance spends (its base) and the new root. The first advance after
bootstrap has the empty trie as its base, so its change set is the whole published state. Change sets chain by
root: each names its base root, and the next one starts from this one's root.

Each entry is one of:

- a full put, `[0, key, value]`, for an entry under a disclosed prefix;
- a redacted put, `[1, path, valueHash]`, for every other entry;
- a delete, `[2, path]`.

### Checkpoints

A checkpoint, `state-checkpoint-v1`, is the whole state at one root, in the same full or redacted form. It falls on
the new root of an advance from height `s` to `n` when `floor(n / K) > floor(s / K)`, where `K` is
`data-availability.checkpoint-interval-blocks` (default 86,400, at least 1,000). It is a manifest plus parts: path
ranges cut at the first entry boundary at or past 1 GiB, each at most 4 GiB. A checkpoint is exported after its
advance is L1-stable and never holds up anchoring. A checkpoint lets a client start replay from a recent root instead
of from the bootstrap.

### Redaction

Only what exits need is public. For `asset-payments` the disclosed prefixes are `ap/claim/`, `ap/claim-status/`,
`ap/deposit/`, `ap/x/`, `ap/forced/`, `ap/domain-status`, `ap/account/`, `ap/registry/`, `ap/lanes`,
`ap/claim-seq`, `ap/claim-index/`, `ap/held/`, `ap/domain` and `ap/exit-mode`: claims and their statuses, deposit
records, exit leaves (balances), forced requests, the domain status and exit-mode records, accounts, the vault
registry and held deposits. Everything else, such as single-use markers and the framework's outcome leaves, appears
only as a path and a value hash. The root is the same either way.

**Disclosed entries are public.** In `published` mode, anyone can read every account's exit leaf and every claim.
Decide this before choosing the mode.

### Sizes

At 200M payments a month (about 77 a second, anchors every 10 minutes, 1-second blocks), ADR-059 §11 gives these
planning figures:

| Object | Size |
|---|---|
| Change set per anchor | at most about 21 MB |
| Change-set growth while stores are down | about 1.4 GB a day (single-use markers do not dedupe across anchors) |
| Receipts part of a checkpoint after 5 years | about 11 GB under `forever`; about 4.3 GB with 365-day retention |
| Rest of a checkpoint | set by the number of accounts and live markers |

The leader caps each change set at 1 GiB. After a long outage it anchors a lower height that fits and catches up
over several advances; members accept any height at or below their own tip. The format limit is 4 GiB per object.

### No compression

Objects are plain canonical CBOR (RFC 8949 §4.2.1). Most of their bytes are hashes, which do not compress, and
members compare bytes: compressed bytes would have to be identical across members, library versions and settings.
Stores may still apply a transport `Content-Encoding`.

### Where objects live

Every object has a deterministic key under `v1/<namespace>/`, where the namespace is
`blake2b-256(CBOR [chainId, chainGenesisId, applicationId, commitmentProfileId, formatFingerprint])`:

```text
v1/<namespace>/cs/<baseRootHex>-<stateRootHex>.ysnap     a change set
v1/<namespace>/cp/<stateRootHex>/manifest.ysnap          a checkpoint manifest
v1/<namespace>/cp/<stateRootHex>/part-<index>.ysnap      a checkpoint part
```

The same keys work in any S3 bucket, HTTP mirror or directory, so published data can be moved or copied without
changing what L1 says. Each object also has a CID, computed in-house with fixed UnixFS parameters (CIDv1, raw
leaves, 1 MiB chunks, sha2-256), so it can be fetched through any IPFS gateway.

## How it is verified

1. **Members compare bytes before they co-sign.** Before signing an advance, each member computes its own change set
   by diffing its own tries at the base root and the new root. The leader's pointer must name exactly that change
   set's hash, size, base root and CIDs; otherwise the member refuses (`PUBLICATION_MISMATCH`). The member then reads
   the change set from at least `min-retrievable` distinct stores, its own included, and each copy must match its own
   bytes. Until it does, the member does not sign (PENDING) and retries with a backoff from 30 s to 5 min; each read
   attempt is bounded by `verify-timeout-ms`, and the PENDING reason names the stores it could not read: it is logged
   at INFO when it changes and shown as `anchor.publication.lastPendingReason` (with `lastPendingTargetHeight` and
   `lastPendingSinceMs`) until the next signature. The leader runs the same check on itself before it starts a round, and does not sign a target whose
   read-back no longer meets the floor in force, for example after an override ended.
2. **L1 names the bytes.** The advance transaction carries the pointer in metadata label 7015. Pure heartbeats carry
   no metadata.
3. **Checkpoints are attested on L1.** A root check cannot prove disclosure: swapping `[0, key, value]` for
   `[1, path, valueHash]` keeps the root. So a checkpoint counts only once a later advance's pointer names its
   manifest's hash, size and CID, and the members co-sign that only if the manifest equals their own export. The
   leader attaches an attestation only to small change sets (at most 64 MiB, never a catch-up step), only in the first
   two rounds of a target, and gives a checkpoint up after three targets; the next checkpoint supersedes it.
4. **Clients rebuild.** The rebuild client in `framework/publication` walks the anchor thread back from the live
   anchor (or, in exit mode, from the anchor the freeze referenced), collects the pointers, stops at the newest
   attested checkpoint it can verify (or at the bootstrap), checks every object's bytes against its L1 hash, then
   loads the checkpoint, applies the change sets in order and compares each resulting root. The final root must equal
   the anchor datum's (and the frozen root). Proofs served from the rebuilt trie are byte-identical to a node's. A
   store can therefore only be unavailable, never wrong.

The exit app ([`examples/exit-app`](../../examples/exit-app/README.md#published-data-published-mode)) and the QA
tool's `gw publication verify` use this client.

**The guarantee.** From the first advance on, a root never becomes final on L1 while its data exists only on
operator nodes. **The cost:** publication adds latency to anchoring and, because withdrawals are paid only at or below
the anchored height, to withdrawals. A publication outage stops new withdrawals until it ends. Heartbeats continue,
so the anchor stays fresh; see the [runbook](ANCHOR_LEADER_HANDOVER.md#store-outages).

## Stores

A node reads and writes the stores its `anchor.publication.stores` names. The leader publishes; members mirror their
own identical exports (`mirror=true`) and read back. A node reads every store first and writes only to those that
lack the object. Distinct stores are counted by `target-id`, everywhere: in the startup checks, at signing and in
backfill. Writes are create-only everywhere: an object is never replaced, and an existing object with the same bytes
counts as success. Nodes never delete published objects, and store lifecycle rules must not expire them.

A network store call (an S3 write or read, a Kubo add, a gateway or HTTP read) has a time limit of one minute plus
one millisecond per KiB of the object, so a 1 GiB write has about 18 minutes. A whole publication attempt is bounded by `publish-timeout-ms` on the leader and `verify-timeout-ms` on
a member, and is cancelled when it runs over.

All three store bundles (`org.yanoproject.x.publication.file`, `org.yanoproject.x.objectstore.s3`,
`org.yanoproject.x.ipfs`) ship in the `plugins/` directory of the Yano X JVM distribution. A store type whose plugin
is missing refuses startup and names the available types.

### Chain settings

Node-local, under `yano.app-chain.` (or `yano.app-chain.chains[i].` on a node with several chains). A change takes a
restart.

| Setting | Default | Meaning |
|---|---|---|
| `anchor.publication.enabled` | `false` | On a co-signing member, the check before signing; on the leader, publication. Required on co-signers in `published`, refused in the other modes. Needs the `mpf-blake2b256-v1` commitment profile. |
| `anchor.publication.stores` | — | Comma-separated store aliases this node reads, and writes where it can. Required when enabled. |
| `anchor.publication.min-retrievable` | `2` | Distinct store targets a change set must be read back from before signing. `asset-payments` requires at least 2 in `published`. |
| `anchor.publication.mirror` | `true` | On a member, write this node's own exports (change sets, checkpoints and backfill) to its stores. With `false` the member only reads. The leader always writes. |
| `anchor.publication.publish-timeout-ms` | `600000` | One publication attempt on the leader, and one backfill run. |
| `anchor.publication.verify-timeout-ms` | `600000` | One member verification attempt. A pinned leader target is abandoned after twice this. |

### Store target settings

Each target is `yano.app-chain.state-publication-stores.<type>.targets.<alias>.<field>`, where `<alias>` is the name
`anchor.publication.stores` uses. An alias may appear under one type only. Every type has these two fields:

| Field | Default | Meaning |
|---|---|---|
| `target-id` | `<type>/<alias>` | The identity distinct stores are counted by. Give two aliases the same `target-id` when they reach the same storage. |
| `independent` | `false` | The operator declares that someone other than the members runs this store, such as an auditor or a regulator. The node cannot check this. Refused on a `file` target. |

#### `file`: local demos only

| Field | Meaning |
|---|---|
| `directory` | Where objects are written and read. Created if missing. |
| `read-base-url` | Optional: read over plain `http(s)` from a static server that exposes the directory. With no `directory`, the target is read-only. |

The store refuses a key whose path below `directory` passes through a symbolic link, so a link planted in a shared
directory cannot steer a read or a write elsewhere. A `file` store is a directory on one machine. It never outlives the operators, can never be `independent`, and on a
mainnet domain never counts toward `min-retrievable`. Use it for a proof of concept on one machine, where every member
and the exit app share the same directories.

#### `s3`: MinIO, RustFS or AWS S3

| Field | Default | Meaning |
|---|---|---|
| `endpoint` | — | The S3 API origin, for writes. It receives the credentials, so it must be `https`, or plain `http` to a loopback host. |
| `bucket` | — | The bucket, for writes. |
| `prefix` | none | Optional key prefix for writes. |
| `region` | `us-east-1` | |
| `path-style` | `true` | Path-style requests, as MinIO and RustFS expect. Set `false` for virtual-hosted AWS buckets. |
| `access-key-file`, `secret-key-file` | — | Files holding the write credentials. Setting either makes the target writable; then `endpoint` and `bucket` are required. |
| `read-base-url` | — | Where the keys resolve for anonymous reads: `GET <read-base-url><key>`. It must include the bucket and any `prefix`: the store does not add the prefix to reads. |
| `allow-insecure-http` | `false` | Allow plain HTTP to a non-loopback `read-base-url`, for a local demo. It never applies to `endpoint`. Loopback hosts never need it. |

Reads are anonymous GETs on `read-base-url`, exactly what an exit app or auditor without credentials does. **A target
without `read-base-url` is never read back, so it never counts toward `min-retrievable`;** the node warns at startup
and names the setting. The bucket must allow
anonymous reads of the published keys. Writes use `PutObject` with `If-None-Match: *` and a SHA-256 checksum.

#### `ipfs`: Kubo (optional)

| Field | Meaning |
|---|---|
| `api-url` | The Kubo RPC origin, for `add` and pin. Makes the target writable. |
| `gateway-url` | The gateway base for reads, `GET <gateway-url>ipfs/<cid>`. Without it the target is never read back and never counts; the node warns at startup. |
| `bearer-token-file` | Optional: a file holding the RPC bearer token. With a token, `api-url` must be `https`, loopback included. |
| `allow-insecure-http` | Plain HTTP to a non-loopback host, for a local demo. It never lets a bearer token travel over plain HTTP. |

The store adds with `cid-version=1`, raw leaves, 1 MiB chunks and sha2-256, then pins. If Kubo reports a CID other
than the in-house one, that IPFS target is unavailable for that object; nothing else is affected, and the status lists
the alias under `cidMismatch`. When backfill restores an object to a writing IPFS target, the target counts again
only once Kubo's pin reports the expected CID.

### Credentials

S3 keys and the Kubo token are read from files named in the settings, never from the settings themselves. Keep each
file readable only by the node's user, outside the data directory. A credential never appears in state, metadata,
logs or status. An endpoint that receives a credential (the S3 `endpoint` with keys, the Kubo `api-url` with a
token) refuses plain HTTP: S3 allows it only to a loopback host, and a Kubo token needs `https` even there.
`allow-insecure-http=true` relaxes only endpoints that carry no credential.

### Mainnet and test networks

| | Mainnet domain | Other networks |
|---|---|---|
| A co-signer without an `independent=true` target | refuses to start | starts, with a warning and the `no independent store declared` notice |
| `file` targets toward `min-retrievable` | never counted | counted, with the demo warning and notice |
| A co-signer whose L1 (protocol magic) disagrees with the domain's network on mainnet | refuses to start | refuses to start |

The independent store is not needed at signing time, so its outage alone does not halt withdrawals. While it lacks a
change set since the latest attested checkpoint, the status shows `independentStoreLagging` and the trust label
shows the reduced-guarantee notice, until backfill completes.

## Quickstart: a local proof of concept with `file` stores

This runs `published` mode on one machine with two shared directories and `min-retrievable` 2. It is a
demonstration: `file` stores never outlive the operators, and the node and trust label say so.

**What you need.** An `asset-payments` devnet deployment with script anchoring (anchor profile v2), like the one the
QA harness builds on Yaci DevKit ([`DEVKIT_DEMO.md`](../../qa/harness/asset-gateway/DEVKIT_DEMO.md)). The mode is a
genesis setting, so it must be set on every member before the chain's first block: a new deployment, not an existing
one. The steps below add them to each member's settings by hand. The QA harness passes them for you: its time-advanced
devnet drills (`devkit-exit-mode-demo.sh` with `KIND=published`, see
[`DEVKIT_PUBLICATION_DEMO.md`](../../qa/harness/asset-gateway/DEVKIT_PUBLICATION_DEMO.md)) take the mode, the
checkpoint interval and the store targets from `GW_DA_MODE`, `GW_DA_K` and `GW_PUB_STORES`, and serve the pointers on
a Yano devnet L1 through `gw l1-proxy`.

1. Create the two store directories, shared by every member and the exit app:

   ```bash
   DEMO=/tmp/yano-published-demo
   mkdir -p "$DEMO/stores/a" "$DEMO/stores/b"
   ```

2. Add the genesis settings, identical on every member:

   ```properties
   yano.app-chain.machines.asset-payments.data-availability.mode=published
   yano.app-chain.machines.asset-payments.data-availability.checkpoint-interval-blocks=1000
   ```

   `1000` is the smallest interval. A devnet makes blocks only when messages are pending, so it may take a while to
   reach the first checkpoint; until then clients replay from the bootstrap, which is fine for a demo.

3. Add the node settings on every co-signing member and on the anchor leader (absolute paths):

   ```properties
   yano.app-chain.anchor.publication.enabled=true
   yano.app-chain.anchor.publication.stores=a,b
   yano.app-chain.anchor.publication.min-retrievable=2
   yano.app-chain.state-publication-stores.file.targets.a.directory=/tmp/yano-published-demo/stores/a
   yano.app-chain.state-publication-stores.file.targets.b.directory=/tmp/yano-published-demo/stores/b
   ```

   As `-D` system properties, prefix each line with `-D`. A member that prunes proofs also needs
   `yano.app-chain.state.proof-pruning.l1-stable-anchor-floor=true`.

4. Start the members. Each logs `state publication on (2 stores, min-retrievable 2)`, and three expected warnings:
   exactly `min-retrievable` stores, every store a local file store, and no independent store.

5. Submit a transfer or deposit and wait for the next anchor. Then check:

   ```bash
   NODE=http://localhost:7480/api/v1
   CHAIN=<chain id>
   # The publication status of the anchor (leader, or a member once it adopted the anchor identity)
   curl -s "$NODE/app-chain/chains/$CHAIN/status" | jq .anchor.publication
   # The trust label's data-availability field: PUBLISHED, with the two demo notices
   curl -s "$NODE/plugins/org.yanoproject.x.asset-payments/chains/$CHAIN/payments/info" \
     | jq .trust.dataAvailability
   # The published change sets
   find "$DEMO/stores/a" -name '*.ysnap'
   ```

   In the status, `lastPublishedMs` is set on the leader, `storeUp` shows `a` and `b` as `true`,
   `effectiveMinRetrievable` is `2`, and `publicationMismatches` stays `0`. After the advance confirms,
   `.anchor.rootAgeMs` is small and `.anchor.anchoredPausedWhileCommittedActive` is `false`.

6. Rebuild the anchored root from L1 and the stores with the QA tool. The tool reads the label-7015 pointers from a
   Blockfrost-compatible API that serves transaction CBOR (`txs/{hash}/cbor` or `txs/{hash}/metadata/cbor`); a Yano
   node's own `/api/v1/` serves neither. Use a Yaci Store with `store.transaction.cbor-enabled=true`:

   ```bash
   GW_INDEXER=http://localhost:8080/api/v1/ \
     gw publication verify --store file:$DEMO/stores/a --store file:$DEMO/stores/b
   ```

   `gw` is the harness's `GatewayDevnet` launcher with the deployment's `GW_DIR`, `GW_L1` and `GW_APP`. It prints
   `matchesL1Datum` and exits 1 when the rebuild does not verify. See
   [`DEVKIT_EXIT_MODE_DEMO.md`](../../qa/harness/asset-gateway/DEVKIT_EXIT_MODE_DEMO.md#published-state-gw-publication-adr-059-d8g-7)
   for `fetch` and `cleanup`.

7. Serve exits from the published data with the exit app, again with an L1 API that serves transaction CBOR:

   ```bash
   gw exit-manifest exit-manifest.json
   java -jar examples/exit-app/builder/build/libs/yano-x-exit-app-builder-*-all.jar \
     --manifest exit-manifest.json --l1 http://localhost:8080/api/v1/ \
     --published file:$DEMO/stores/a
   ```

   `GET /api/manifest` then reports the published proof source, and the page shows the `PUBLISHED` label with the
   demo notices.

### Optional: a local MinIO store

To try the `s3` store without a cloud bucket, run MinIO on loopback. The image tag is the one the S3 connector's
integration tests use; the first run pulls it, and the repository's automated tests do not use this setup.

```bash
docker run -d --name yano-publication-minio -p 127.0.0.1:19000:9000 \
  -e MINIO_ROOT_USER=yano-demo -e MINIO_ROOT_PASSWORD=yano-demo-secret \
  minio/minio:RELEASE.2025-09-07T16-13-09Z server /data
docker exec yano-publication-minio sh -c 'mc alias set local http://127.0.0.1:9000 yano-demo yano-demo-secret \
  && mc mb local/yano-publication && mc anonymous set download local/yano-publication'
mkdir -p "$DEMO/secrets" && chmod 700 "$DEMO/secrets"
printf yano-demo > "$DEMO/secrets/minio-access"
printf yano-demo-secret > "$DEMO/secrets/minio-secret"
```

Then replace store `b` with it on every member:

```properties
yano.app-chain.anchor.publication.stores=a,minio
yano.app-chain.state-publication-stores.s3.targets.minio.endpoint=http://127.0.0.1:19000
yano.app-chain.state-publication-stores.s3.targets.minio.bucket=yano-publication
yano.app-chain.state-publication-stores.s3.targets.minio.access-key-file=/tmp/yano-published-demo/secrets/minio-access
yano.app-chain.state-publication-stores.s3.targets.minio.secret-key-file=/tmp/yano-published-demo/secrets/minio-secret
yano.app-chain.state-publication-stores.s3.targets.minio.read-base-url=http://127.0.0.1:19000/yano-publication/
```

`gw publication verify` reads it with `--store http://127.0.0.1:19000/yano-publication/`, and the exit app with
`--published auto --published-store http://127.0.0.1:19000/yano-publication/`. The root credentials are demo values;
do not reuse them.

## Production checklist

- **An independent store.** Each co-signing member names at least one store run by someone other than the members,
  such as an auditor, a regulator or a community archive, with `independent=true`. On a mainnet domain the node will
  not start without one. Get the host's agreement to keep the objects, and give clients its read URL.
- **No `file` stores.** On mainnet they never count. Elsewhere they only demonstrate.
- **Three stores, two required.** With `min-retrievable` 2 and only two stores, one outage halts new withdrawals.
- **Mainnet strictness.** The domain's `address-network-id=1` makes the rules above hard refusals. Rehearse on a test
  network with the same store layout first.
- **The anchor floor.** Every co-signing member that prunes proofs sets
  `state.proof-pruning.l1-stable-anchor-floor=true`; the node refuses to start otherwise.
- **Root-age paging.** A fresh anchor no longer means a current root: heartbeats keep the anchor's `updatedAtMs`
  moving while publication is down. Page on root age, the time since the last advance that moved the anchored
  height: `anchor.rootAgeMs` in every member's status. Page also on `anchor.anchoredPausedWhileCommittedActive`.
  There are no gauges for them yet; see the [runbook's monitoring section](ANCHOR_LEADER_HANDOVER.md#what-to-monitor).
- **Timing.** On the anchoring node, keep `anchor.max-interval-minutes` plus both publication timeouts within a tenth
  of the smaller of `forced.heartbeat-timeout-ms` and `forced.deadline-ms`; the node refuses otherwise.
- **Backups and retention.** No node deletes published objects. Turn off lifecycle expiry on buckets, keep IPFS pins,
  and back up the independent store's contents. Each node's spool directory (beside its app-chain ledger directory,
  named `<ledger directory>-publication`) is a cache, not state, and the node removes files it no longer needs.
  Do not delete it on a running deployment: besides costing re-exports, it drops the node's pending backfill
  obligations for every anchor confirmed before the deletion.
- **Cleanup.** Run `gw publication cleanup` only as the runbook describes, keeping at least two attested checkpoints
  (`--keep-checkpoints`, default 2), and never in exit mode. Today it deletes only from `file` stores.
- **Credentials.** Write credentials live in files on each member, separate per store and per member. Readers need
  none.

## Receipts

Receipts are outcome records, not state. A receipt (`ReceiptV1`) is written for an accepted intent, and on a
standalone chain also for a business `REJECTED`. For each block with receipts, the ledger writes one outcome root
under the framework key `~ox/root/<height>`, and the node keeps each receipt body with its index row in a side column
family (`app_outcomes`) of its `appchain-chainstate`. The ledger no
longer writes `ap/receipt/` state. A receipt proof is the record, its Merkle path to the block's outcome root, and a
state proof of `~ox/root/<height>` under a later root, normally the L1-anchored one. Receipts are not published:
`~ox/` leaves are redacted in change sets and checkpoints, and the side store is never published.

- **Retention.** `machines.asset-payments.receipts.retention` is `forever` (the default) or a whole number of days, at
  least 365. It is a genesis setting in the settings digest. With a number of days, pruning follows app-block
  timestamps and removes a height's leaf, its queue entry and its side rows. Replay protection does not depend on
  receipts: it rests on the single-use marker.
- **Lookup.** `GET .../payments/receipts/{intentId}` is the one entry point. It proves the receipt under the latest
  anchored root, or under the committed root (labelled committed, not anchored) when the receipt is newer than the
  anchor.
- **`NOT_INDEXED` is not `PRUNED`.** `found: false` with `status: NOT_INDEXED` means this node has no index row: it is
  not an authenticated absence, because outcome roots cannot prove that a receipt never existed. The response says
  whether the intent's single-use marker is still in state (`used`). `PRUNED` (HTTP 410) answers a request that names
  a `height` and `ordinal` whose rows retention removed; a saved proof still verifies against its own anchor.
  `STATE_PRUNED` (410) means the root's proofs were pruned on this node.
- **Verify receipt and Save proof.** The payments client verifies the outcome proof itself and shows the outcome from
  the verified body. **Save proof** downloads the record and its proof (public data only) for evidence; it verifies
  later against its own anchor. The badge says **Verified on L1** only when the client resolved the anchor
  transaction itself through `l1ApiUrl`; otherwise it says the proof is valid and the root is reported by the node.
  See the [payments client](../../examples/payments-client/README.md).

## Wallet exit proofs

In every mode, the payments client keeps the proofs a wallet's exits need, at each anchored root the node reports,
and in exit mode at the frozen root:

- first the essential set: the exit leaf of every vault the wallet holds value in, the domain status leaf, the
  reserved claims paying the wallet's keys, the deposits refundable to its keys and its pending forced requests;
- then, within 2,000 proofs, every other deposit-shaped output at those vaults: another depositor's credited output
  may have to be accepted by proof before a balance exit has custody to spend.

Each proof is checked against its root before it is kept. An incomplete set never replaces the last complete one.
**Export** writes the exit app's snapshot format; the exit app accepts it as an uploaded proof source.

This matters most outside `published`. In `member-retention`, exits work while one member organization serves
proofs; a user whose saved set covers the frozen root needs no member at all. In `none`, a saved set is the user's
only proof source besides the operators. Export the set and keep it somewhere other than the browser.

## Reusing the publication library

`framework/publication` ([README](../../framework/publication/README.md)) holds everything about published data
that needs no node: the formats and their CDDL (`state-publication-v1.cddl`), the label-7015 pointer, the disclosure
rules and their canonical order, the in-house CIDs, the pre-hashed MPF trie and the rebuild client. It depends only
on `framework/api` and the MPF library, so exit apps, wallets, auditors and tools use the same code as the node.

Another ledger uses the same pipeline by naming its disclosure rules in `AppStateMachine.publicStatePrefixes()` and
its checkpoint interval in `publicationCheckpointIntervalBlocks()`. Every rule starts with a `kind`. Version 1
defines one kind, the prefix rule `[0, component / null, local-prefix]`; inside a composite, each component's rules
carry its component id. A reader refuses a kind it does not know, so a new kind arrives only with the code that
evaluates it. A disclosed entry must fit the format's bounds: a key of at most 1,024 bytes and a value of at most
16 MiB.

A future privacy or ZK ledger can reuse it unchanged: its commitments, nullifiers and encrypted notes reveal nothing,
so it discloses them in full. **Ciphertexts must come from the sender, inside the signed message, never from a
node.** A node that produced them would have to hold plaintext and keys, and publishing would carry what the node
chose instead of what the sender committed to.
