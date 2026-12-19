# Yano App Chain — Developer & User Guide

> New to Yano app chains? Begin with the
> [task-oriented tutorial hub](appchain/README.md), then return here for the
> complete API, configuration, security, and operations reference.

Yano can run an **app chain** next to Cardano L1: a sequenced, replicated,
application-specific ledger maintained by a known-member, permissioned group
of Yano nodes. The current pilot posture assumes trusted member operators;
semi-trusted deployments require the additional co-attestation and independent
outcome-auditing controls tracked in the app-layer open-items document. The same
node keeps syncing/serving Cardano L1; the app chain runs
in parallel over the same node-to-node protocol stack (a CIP-137-derived
"appmsg" mini-protocol family), commits its state into a Merkle Patricia
Forestry (MPF) trie, and periodically **anchors the state root to Cardano L1**.

```
        One Yano node, two ledgers
┌──────────────────────────────────────────────┐
│ Cardano L1                 App chain         │
│  chain-sync / block-fetch   protocol 100     │  ← same TCP connection family,
│  tx-submission              protocol 103     │    same handshake
│  RocksDB chain state        RocksDB + MPF    │
│           └────── anchor tx ──────┘          │
│      (state root → metadata/script anchor)   │
└──────────────────────────────────────────────┘
```

Design references: `adr/app-layer/005-yano-app-chain-framework.md` (core
framework), `adr/app-layer/006-appchain-enterprise-extensions-and-zk.md`
(enterprise extensions), and
`adr/app-layer/015-governed-composite-profile-evolution.md` (governed
composite profiles).
Wire format specs (for building compatible implementations in other languages):
yaci `core/src/main/cddl/appmsg/` and Yano-X `framework/api/src/main/cddl/appchain/` and `framework/cardano-api/src/main/cddl/appchain/`.

## Published modules

The default distribution bundles the app-chain core, standard state machines,
generic composite and role products, and the preview evidence product. Client
libraries are application dependencies; Kafka, S3, IPFS and Cardano are
separately installed JVM plugin bundles (group id
`org.yanoproject.x`):

| Artifact | Repo path | Purpose |
|---|---|---|
| `yano-x-stdlib` | `state-machines/stdlib` | Ready state machines, selected by id (§9); ships in the distribution |
| `yano-x-composite` | `composition/runtime` | Deterministic composition/profile framework and experimental catalog-backed `declarative-composite` provider |
| `yano-x-role-workflow` | `capabilities/role-workflow` | Bundled preview `role-approvals` provider and generic role domain API |
| `yano-x-evidence-profile` | `products/evidence/profile` | Bundled preview evidence and role-evidence profiles |
| `yano-x-client` | `sdk/client` | Java client SDK: REST + SSE + client-side proof verification (§16) |
| `yano-x-composite-client` | `composition/client` | Governed-profile finality, one-root MPF, epoch-chain, and authorization-policy verification |
| `yano-x-appchain-testkit` | [`sdk/appchain-testkit`](../sdk/appchain-testkit) | JUnit 5 `@AppChainCluster` embedded clusters for tests (§16) |
| `yano-x-integration-contracts` | `sdk/integration-contracts` | Provider-neutral connector payload, receipt, CDDL, and golden-vector contracts |
| `yano-x-kafka` | `connectors/kafka` | Node plugin: finalized blocks and acknowledged `kafka.publish` effects → Kafka topics (§10, §17) |
| `yano-x-objectstore-s3` | `connectors/objectstore-s3` | Node plugin: immutable/versioned `object.put` effects for tested S3-compatible stores (§17) |
| `yano-x-ipfs` | `connectors/ipfs` | Node plugin: reconciled pin-only `ipfs.pin` effects through a configured Kubo RPC (§17) |
| `yano-x-effects-cardano` | `connectors/effects-cardano` | Node plugin: Cardano payment executor for the effect system (§17) |
| `yano-x-spring-boot-starter` | `tooling/spring-boot-starter` | Spring Boot auto-config for the client SDK (§16) |

---

## 1. What you get out of the box

**Yes for bundled capabilities.** Enable an app chain with configuration flags
and typed commands; no custom state-machine code is required. Optional
connectors still require their release-matched plugin and external service:

- **Built-in state machine: `ordered-log`** (the default). Every submitted
  message is an opaque blob; the chain gives you a tamper-evident, totally
  ordered, replicated log of those blobs. For each finalized message it writes
  `message-id → (height, index, topic, sender)` into the MPF trie, so anyone
  can obtain an **inclusion proof** that a message was finalized at a given
  position — verifiable against the (anchorable) state root without trusting
  any node.
- **Bundled reusable products** — registry, member approvals, balances,
  document trails, generic role approvals, and preview evidence profiles —
  selected through a release-pinned recipe/capability catalog (section 9).
- **REST endpoints** to submit and read messages, browse blocks, and fetch
  proofs (section 4).
- **Sequencing with real finality**: fixed mode prefers one configured proposer
  and keeps a backup leading while it is down; rotating mode draws each
  height's proposer from the consensus context and the parent block. The
  active proposer batches messages into app blocks; every member re-executes the block,
  verifies the state root byte-for-byte and co-signs. A block is final only
  with a threshold **finality certificate** (n-of-members Ed25519 signatures,
  all verified).
- **L1 anchoring** (optional): the node itself builds, signs and submits either
  a metadata commitment or a threshold-co-signed script-anchor transaction,
  then confirms it through its own L1 sync. No external API/provider involved.
- **Catch-up**: a member that joins late or restarts behind fetches finalized
  blocks from peers (protocol 103) and verifies everything (hash chain,
  certificates, re-executed state roots) before committing.
- **Effects**: a finalized state transition can trigger an action *outside*
  the chain by emitting a provable record that an executor reports back
  on-chain (section 17). The webhook executor is bundled. Kafka, S3, IPFS and
  Cardano executors are first-party optional plugins.

Use the [release capability catalog](appchain/CAPABILITIES.md) for exact
availability, maturity, JVM/native posture and artifacts, and the
[optional-connector guide](appchain/OPTIONAL_CONNECTORS.md) before deployment.

Typical uses with zero code: multi-party audit/compliance logs, consortium
message queues with neutral custody, attestation feeds, document/DPP trails —
anything that needs "we all agree on this exact sequence of records, and we
can prove any record against a public Cardano anchor."

---

## 2. Concepts in two minutes

| Term | Meaning |
|---|---|
| **Chain id** | Name of your app chain (`yano.app-chain.chain-id`), encoded as 1–128 valid UTF-8 bytes. One group = one chain id. A node can host several chains (section 8). |
| **Member** | A participant identified by an Ed25519 public key. Only members' messages are accepted; members co-sign blocks. The v1 profile supports at most 32 members. |
| **Sequencer / proposer** | The member that orders messages into blocks: in fixed mode the configured fixed proposer, or the backup that took over while it is down (the sticky view); in rotating mode the member drawn for the height. The `sequencer.leader` status field names it. |
| **Threshold** | How many member signatures a finality certificate needs (e.g. 2 of 2). |
| **App message** | Envelope with an **opaque body** (your bytes — CBOR/JSON/protobuf/anything), signed by the sender. The framework never parses the body. |
| **Topic** | Optional sub-stream label inside a chain (routing/filtering). Names starting with `~` are reserved. |
| **App block** | Ordered batch of messages + post-state MPF root + finality certificate, hash-linked to the previous block. |
| **State root** | MPF (Aiken-compatible Merkle Patricia Forestry) root after applying a block. Identical on every member, anchorable to L1, provable. |
| **State machine** | The only component that interprets message bodies. Built-in: `ordered-log` + the standard library (section 9). Custom ones plug in (section 6). |
| **Anchor leader** | The one node with `anchor.enabled` — it drives L1 anchoring (builds/pays/submits anchor txs). A coordination + fee-paying role, orthogonal to the proposer and NOT a trust point (§5.1); it does not rotate. |

The app-chain status page (`/ui/app-chain/`) includes a bounded inspector for
messages in its live finalized stream. Selecting a row freezes that message in
the inspector while new events continue arriving. The inspector shows envelope
metadata and, when safe, a strict UTF-8 or formatted JSON view; otherwise it
shows bounded hexadecimal bytes. This is a technical view of the opaque
app-chain body, not a domain-document viewer. Documents referenced by a message
remain in their external system (for example object storage or IPFS); a domain
UI must retrieve and verify those bytes under its own authorization policy.

Trust model: **fail closed**. Envelope signatures, membership, vote
signatures, and certificate thresholds are cryptographically verified on every
node, always. A non-member's messages are dropped; a non-sequencer's blocks
are never finalized; a tampered block fails the state-root re-execution check.

For the full developer-level mechanics — the consensus round check by check,
vote locks, rotation math, catch-up/restart semantics, and every built-in
state machine's exact wire format — see Yano's
[consensus & internals guide](APP_CHAIN_CONSENSUS_GUIDE.md).

---

## 3. Quick start: setup CLI or two-node manual setup

This walkthrough uses `java -jar` with `-D` flags (built from source). The
**official distributions** work the same way — only where ordinary runtime
config lives differs:
the release zip (`yano-<ver>.zip`) has a `./yano.sh start:<profile>` launcher
plus `config/application.yml`; the Docker bundle (`yano-docker-<ver>.zip`)
mounts `config/application.yml` and a `plugins/` directory into the
`bloxbean/yano` image; native binaries mirror the zip layout (but cannot load
directory plugin JARs after build; manifested bundles may be included when the
native application is built). See the tutorial's Part 0 for per-distribution
instructions; releases: https://github.com/bloxbean/yano/releases

The public REST prefix is the exception: it is an immutable artifact input,
not a `-D` or YAML launch setting. Build it with `-PyanoApiPrefix` as described
in section 4 and Yano's [distribution guide](https://github.com/bloxbean/yano/blob/main/docs/BUILD_DISTRIBUTIONS.md#artifact-api-prefix).

### 3.0 Recommended: set up an application with `appchain`

The distribution includes the app-chain setup tool behind `yano.sh`. It sets up
an app ledger run by several operators, each holding a private key that never
leaves their machine:

```bash
unzip yano-x-jvm-<version>.zip && cd yano-x-jvm-<version>
./yano.sh appchain try        # rehearse every step on this machine first
./yano.sh appchain recipes
```

The coordinator creates a draft; each operator makes a key and a member card;
the coordinator seals the cards into one file; each operator joins and starts:

```bash
coordinator$ ./yano.sh appchain new product-registry --network preprod \
               --operators alice,bob,carol --chain registry=owned-registry
operator$    ./yano.sh appchain request product-registry.draft.yaml   # → alice.member
coordinator$ ./yano.sh appchain seal product-registry.draft.yaml       # → product-registry.chain
operator$    ./yano.sh appchain join product-registry.chain
operator$    ./yano.sh appchain start
anyone$      ./yano.sh appchain status product-registry
```

`seal` resolves every chain through the release's recipe and capability
catalog once and writes the exact consensus settings, the member keys and the
plugin bundle digests into `product-registry.chain`. Every operator compares
its chain fingerprint and each member's key id on a call before confirming
`join`. `join` writes the node's configuration under its node directory
(default `./yano-node`), and on Linux also a systemd unit file to install. Each
operator deploys only their own node; there is no cluster-wide export. Later,
`approve` adds or removes members, `anchor` optionally anchors a chain to
Cardano, and `status` shows which members are online and whether they report
the same genesis identity. See
[set up an application](appchain/deployment/configure.md) and
[grow and change](appchain/deployment/add-chain.md).

The guarded `configure-yano-appchain` AI skill ships under `skills/` in the
release.

The manual configuration below documents the settings `seal` and `join` write.
Use it to understand them, or to run a node without the setup tool.

### 3.1 Generate member keys

Each member needs an Ed25519 keypair (32-byte seed). Using the integrated jar
(`yano.jar` in the Yano X JVM distribution, or `distribution/jvm/build/yano.jar`
from `./gradlew :distribution:jvm:quarkusBuild`):

```bash
jshell --class-path yano.jar - <<'EOF'
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
byte[] seed = new byte[32]; new java.security.SecureRandom().nextBytes(seed);
System.out.println("private (seed): " + HexUtil.encodeHexString(seed));
System.out.println("public        : " + HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed)));
EOF
```

Run once per member (and once more for the anchor wallet if you enable
anchoring). Keep private seeds secret; collect all **public** keys into the
member list. **Keys are required, explicit configuration** — a node whose own
public key is not in the member list starts as a follower (`role: follower`)
and never votes; check status after it starts.

### 3.2 Configure node A (the sequencer)

All settings live under `yano.app-chain.*` (application.yml or `-D` flags):

```yaml
yano:
  app-chain:
    enabled: true
    chain-id: "acme-audit-log"
    signing-key: "<node A private seed hex>"
    members: "<pubA>,<pubB>"
    peers: "nodeB.example.com:13337"        # other members' N2N server ports
    sequencer:
      proposer: "<pubA>"                    # node A sequences
    threshold: 2                            # 2-of-2 finality certs
    block:
      interval-ms: 2000
      max-messages: 500
```

### 3.3 Configure node B (a member)

Identical, except `signing-key` is B's seed and `peers` points at node A.
`sequencer.proposer` stays `<pubA>` on **every** node — it names the chain's
fixed proposer, not who this node is. It is part of the chain's consensus
profile: every node must name the same key, and it cannot change on a live
chain.

### 3.4 Start and verify

Start both nodes as usual (any network role — devnet producer, relay,
preprod follower; the app chain is independent of the L1 role). Then:

```bash
curl -s http://nodeA:8080/api/v1/app-chain/status
# expect: "running": true, "sequencing": true, "role": "proposer",
#         "peers": {"nodeB...:13337": true}
```

Submit a message on either node and read it (finalized) from the other:

```bash
curl -s -X POST http://nodeA:8080/api/v1/app-chain/messages \
  -H 'Content-Type: application/json' \
  -d '{"topic":"orders","body":"order #1 created"}'
# → {"messageId":"6d1be691...","chainId":"acme-audit-log","topic":"orders"}

curl -s http://nodeB:8080/api/v1/app-chain/tip
# → {"chainId":"acme-audit-log","height":1,"stateRoot":"95edf7..."}  (same on A!)

curl -s http://nodeB:8080/api/v1/app-chain/messages/6d1be691.../proof
# → proof that the message is recorded, against the shared state root
```

Ready-made end-to-end regressions of the setup flow (on devnet, with
anchoring) are the `validate-yano-x-appchain` and `smoke-yano-x-release` skills
under `.agents/skills/`.

> **Devnet tip:** when node B follows a devnet producer for L1, start B with
> `-Dyano.dev-mode=false -Dyano.block-producer.enabled=false` and give it a
> copy of A's shelley genesis taken **after** A started (A rewrites
> `systemStart` into the file it loads).

### 3.5 Or: rehearse a cluster on one machine

The app-chain setup commands write every node's configuration for you.
`./yano.sh appchain try` runs them on one machine: a coordinator and three
operators, alice, bob and carol, each with a node directory under
`./appchain-try/`. It is the fastest way to evaluate everything in this guide
without writing any config:

```bash
cd yano-x-jvm-<version>
./yano.sh appchain try                               # 3-node devnet: alice produces L1 and proposes,
                                                     # one ordered-log chain `orders`
# or choose the chains: ./yano.sh appchain try --chain orders=audit-log --chain registry=owned-registry
./yano.sh appchain status --node-dir appchain-try/alice/yano-node   # members online, heights, agreement
PORT=$(jq -r .httpPort appchain-try/bob/yano-node/node.json)
curl -X POST http://127.0.0.1:$PORT/api/v1/app-chain/chains/orders/messages \
  -H 'Content-Type: application/json' -d '{"topic":"demo","body":"hello"}'
./yano.sh appchain try --clean                       # stop + delete the rehearsal
```

Highlights (full guide: [Set up an application](appchain/deployment/configure.md)):

- **Chains and settings** come from `--chain <id>=<recipe>`, `--answer`,
  `--setting`, or a template file passed with `--from`. `seal` fixes every
  chain setting, the members and the threshold in the sealed `<app>.chain`
  file, and `join` turns it into each node's `config/consensus.yaml` and
  `config/node.yaml`. Node-only settings go in `<node-dir>/config/local.yaml`.
- **Each node** keeps its ports in `node.json`, its API key in
  `secrets/api.key`, its data in `data/` (`chainstate`, `appchain-chainstate`,
  `appchain-indexers`), and its log in `logs/node.log`. Stop and start one
  node with `./yano.sh appchain stop|start --node-dir <dir>`; data is kept.
- **Anchoring**: put an anchor policy on the chain in the template
  (`anchor: {mode: script, every-blocks: 10}`; without one, a chain anchors in
  metadata mode every 10 blocks), then run
  `./yano.sh appchain anchor --node-dir appchain-try/alice/yano-node`. On a
  devnet it funds the wallet from the devnet faucet and bootstraps the thread
  NFT. See [tutorial 7](appchain/tutorials/07-anchors-and-verification.md).
- **Members**: `./yano.sh appchain approve <name>.member` on every existing
  node adds a member, raising the threshold first when needed; see
  [grow and change](appchain/deployment/add-chain.md#add-a-member).
- **Real operators** run the same commands on their own machines: `new`,
  `request`, `seal`, `join`, `start`, `status`.
- **Load tests**: the showcase ships a parallel load driver,
  `./showcase.sh load-test` (in `examples/showcase`); see
  [the showcase](../examples/showcase/README.md).

---

## 4. REST API

Base path: `<artifact-api-prefix>/app-chain` (default
`/api/v1/app-chain`). The prefix is fixed into each JVM/native/container
artifact with strict `-PyanoApiPrefix=<path>`; it is not editable launch
configuration. `/` and canonical paths up to 256 characters are supported.
Changing it requires a rebuild; see
Yano's [`BUILD_DISTRIBUTIONS.md`](https://github.com/bloxbean/yano/blob/main/docs/BUILD_DISTRIBUTIONS.md#artifact-api-prefix).

Every chain endpoint below is also available **chain-scoped** as
`/app-chain/chains/{chainId}/...` on a multi-chain node (section 8). The
chain-less form keeps working while exactly one chain is configured; with
several chains it returns `400` (ambiguous), and `503` when no chain is
enabled. When API-key auth is on (section 12), every request needs `X-API-Key`.

**Swagger UI** (`/q/swagger-ui/`) documents the chain-scoped surface only —
the chain-less aliases are deliberately hidden from the OpenAPI document
(they can only answer 400 on a multi-chain node). Prefer the
`chains/{chainId}` paths in new integrations; the chain-less forms remain as
a single-chain convenience.

| Method & path | Purpose |
|---|---|
| `GET /chains` | Hosted chains: `[{chainId, tipHeight, stateRoot}]`. |
| `POST /messages` | Submit a message. Body: `{"topic": "...", "body": "<text>"}` or `{"topic": "...", "bodyHex": "<hex bytes>"}`. Returns `202` with the content-derived `messageId`: the node keeps the message in play until it is final or expires, unless it restarts (§4). |
| `GET /messages?limit=100&topic=...` | Recently accepted messages (local + peer), with sender, sequence, body hex, source. |
| `GET /messages/{messageIdHex}` | One finalized message: position (`height`, `index`) + full content (§15). For an id this node re-sequenced, the message under its new id with `resequencedFrom`; `404` while not final (with `status` and `currentMessageId` when this node accepted it); `410` `DROPPED_STALE` for an accepted id that can never be final (§4). |
| `GET /messages/by-topic/{topic}?fromHeight=&limit=` | Finalized message refs on a topic, ascending (§15). |
| `GET /messages/by-sender/{senderHex}?fromHeight=&limit=` | Finalized message refs from a member key, ascending (§15). |
| `GET /status` | Chain status: role, tip height, state root, pool size, peer connectivity, counters, anchor + sink progress. |
| `GET /tip` | `{chainId, height, stateRoot}` of the last finalized block. |
| `GET /blocks/{height}` | Finalized block: hashes, roots, proposer, cert signature count, full message list. |
| `GET /blocks?from=&limit=` | Paged block summaries, ascending (default: window ending at the tip) (§15). |
| `GET /state/proof/{keyHex}` | MPF inclusion proof (wire format) for a state key against the committed root. To prove a message, use `messages/{messageId}/proof-package` (its path plus its block's entry) or the `finalized-block-messages-v1` typed proof subject. The endpoint supports retained `?height=` queries. |
| `GET /evidence/{messageIdHex}` | Portable, offline-verifiable evidence bundle for a finalized message (§13). |
| `GET /stream?fromHeight=&topic=` | SSE stream of finalized messages: replay, then live (§10). |
| `POST /snapshot` | Atomic ledger snapshot for fast member onboarding (§14). Body: `{"path": "<fresh dir>"}`. |
| `POST /admin/pause` / `POST /admin/resume` | Pause/resume local submissions (§14). |
| `POST /admin/drain-pool` | Drop all pending (unfinalized) messages (§14). |
| `POST /admin/force-anchor` | Anchor the current tip now (§14). |
| `GET /admin/members` | Effective member set + threshold (§14). |
| `POST /admin/members/add` / `.../remove` | Stage a member key in/out for rotation (§14). Body: `{"publicKey": "...", "threshold": N}`; `threshold` is optional, static mode only (§14.2). |
| `POST /admin/members/reset` | Drop the persisted member override; back to the configured list (§14). |
| `POST /admin/threshold` | Set the finality threshold (§14). Body: `{"threshold": N}`. |
| `POST /admin/membership-handoff/cancel` | Approve cancelling the pending `membership.anchor-handoff` change (§5.3); 400 when none is pending. |

Submission notes:
- The node signs your submission with **its own** member key (the REST caller
  is trusted local input — same model as a wallet talking to its own node).
- The body is opaque: `body` (UTF-8 text) or `bodyHex` (arbitrary bytes).
- Limits: `max-message-bytes` (default 64 KB), TTL `default-ttl-seconds`
  (default 600) — an unfinalized message expires out of the pool after that.
- Topics starting with `~` are reserved (consensus/system traffic).
- **Backpressure**: when the pending pool (`pool.max-messages`, default
  10 000) holds `pool.local-submit-limit-percent` of its capacity (default
  75%), `POST /messages` returns **429** and the message is neither stored
  nor relayed — back off and retry. Counted as `drops.pool_soft_limit`. The
  remaining room is for relayed copies of other members' messages, which may
  fill the pool; inbound gossip dropped by a full pool is counted under
  `drops.pool_full`. Governance, privileged commands and effect results are
  not held to the local limit.
- **What 202 means**: this node checked the message, signed it, holds it in
  memory, has offered it to its peers, and keeps it in play until it is
  finalized or its TTL runs out, unless this node restarts first (pending
  messages are in memory only). If gossip loses it and a later message from
  this node is finalized first, the node signs the same topic, body and
  expiry again under a new seq (counted as `drops.own_orphaned` and
  `ownMessages.resequenced`, logged with the old id and seq). The message id
  then changes. `GET /messages/{id}` on this node answers with the message
  under its new id, and `GET /messages/{id}/proof` and `.../proof-package`
  answer **404** with `status` and `currentMessageId`: fetch the proof under
  `currentMessageId`. The alias is per node, in memory, kept past the
  message's expiry (bounded, oldest out first) and gone on a restart; other
  members never had it.
  A plain 404 for an id this node answered 202 for therefore does **not**
  prove the message was not included. Ids your application puts in the body,
  such as a payment's intent id, never change; an application that is not
  idempotent must carry its own idempotency key in the body, or set
  `message.resequence.max-attempts: 0` to keep message ids stable. A message
  admission now refuses, and one already re-sequenced
  `message.resequence.max-attempts` times (default 3, at most 16), is dropped:
  `GET /messages/{id}` answers **410** `DROPPED_STALE` and you can resubmit
  it. While a message is still pending above the node's floor, the node
  re-offers the same envelope, under the same id, to its peers on its periodic
  sweep (every 30 s, after one full interval pending): a peer whose full pool
  dropped the first copy admits it, and a peer that still holds it, or has
  finalized it, counts a duplicate. The re-offer is best effort and reaches
  this node's direct peers only, so with a fixed proposer run a full mesh (the
  backup leads after a view change); a message that is still not final
  expires at its TTL. A re-offer needs the message to stay pending for 30–60 s,
  so with a TTL below about a minute there is none. 202 is not finality: wait for the message (or for payments the
  receipt by intent id). Before resubmitting a message that is not final
  within its TTL, look it up by its idempotency key, not by its message id.
- **Replay protection (sender-seq)**: every envelope carries a per-sender
  sequence number. A message whose seq is at or below the sender's last
  *finalized* seq is a replay — rejected at admission on every ledger node
  (counted as `drops.stale_seq`). After each commit every node also drops
  pooled messages at or below the floors the block raised
  (`drops.stale_purged`). Gaps are allowed and meaningless (seqs are
  wall-clock-seeded so restarts never reuse one); the seq does **not** define
  ordering — the sequencer does. With `message.enforce-sender-seq: true`
  the rule also becomes consensus-visible: followers reject any block whose
  per-sender seqs are not strictly increasing above the finalized floor
  (default off this release for compatibility; all members must agree on
  this flag, like the state machine id).

---

## 5. L1 anchoring

Anchoring periodically commits the app chain's position — height, block hash
and **state root** — onto Cardano, through the node's own mempool and tx
diffusion, confirmed by the node's own L1 sync. Two modes
(`anchor.mode: metadata | script`):

| | `metadata` (default) | `script` (ADR 008.4) |
|---|---|---|
| Anchor tx | plain tx, anchor payload in tx metadata | Plutus V3 **thread-NFT** UTxO; a validator enforces the datum chain on-chain |
| What L1 enforces | nothing (data-only commitment) | monotonic height, stable chain-id, **m-of-n member signatures** on every advance |
| Signing | anchor wallet only | wallet + threshold co-signed member witnesses |
| Setup | fund the wallet — done | fund + one-time `admin/anchor/bootstrap` per chain |
| Cost | ~0.17–0.2 ADA per anchor | ~0.35 ADA per anchor (script execution) |

Both modes work on the devnet and on public networks (script anchors are
proven on preprod: real Plutus V3 mint + validator-enforced co-signed
advances).

### 5.1 The anchor wallet (both modes)

The anchor wallet is a raw **32-byte Ed25519 seed** (`anchor.signing-key`,
hex); the node derives its **enterprise address** and logs it at startup
(`anchor wallet address: addr...`) — it is also in `/status` under
`anchor.walletAddress`. **Fund that address**; on devnet use
`POST /api/v1/devnet/fund {"address": "...", "ada": 100}`, on a testnet the
[official faucet](https://docs.cardano.org/cardano-testnets/tools/faucet)
can send straight to it.

- A CIP-1852 wallet mnemonic (Eternl/Lace/devkit) can **not** be converted
  into this seed — HD payment keys are extended keys, not seeds. Generate a
  dedicated seed (`openssl rand -hex 32`) and fund its address instead. This
  is good ops hygiene anyway: the key sits in plain config on the node box,
  so treat it as a hot wallet holding fee money only.
- Only the anchor **leader** needs `anchor.*` config (typically node 0 / the
  sequencer host). Script-mode members co-sign and adopt the on-chain
  identity with **zero anchor config** — they verify each advance against
  their own ledger and L1 view before signing.

**The anchor leader role, precisely.** The leader is the node that DRIVES
anchoring: it watches finalized progress, builds the anchor tx when
`every-blocks` accumulate, pays fees/collateral from the anchor wallet,
submits through the node's own tx path and tracks L1 confirmation. It is a
different axis from the sequencer/proposer (which orders app blocks and MAY
rotate) — anchor leadership is fixed to the `anchor.enabled` node and does
not rotate, because there is exactly one thread UTxO to spend and one wallet
paying fees (concurrent leaders would merely race on the same UTxO).

It is **not a trust point** in script mode: every advance needs `threshold`
member co-signatures, each member verifies the proposed range against its
OWN ledger and L1 view before signing, and the on-chain validator re-enforces
the member threshold and monotonic height independently. The worst a dead or
compromised leader can do is *stop anchoring* — a liveness issue, never a
safety one: the app chain keeps finalizing and `lagBlocks` climbs visibly.
Recovery is operational: enable `anchor.*` (with the wallet key) on another
member and restart it — the on-chain identity is persisted on L1 and members
adopt it from sign requests, so the new leader resumes where the old one
stopped. (Metadata mode is the same minus co-signing; its commitment is
data-only, so the leader alone signs — the trust statement is accordingly
weaker.)

#### Sizing, monitoring and topping up the anchor wallet

Anchors matter beyond verification: the anchor pins kept by proof pruning
and the state-history stripping of ADR-076 follow the newest **confirmed**
anchor. If the wallet runs dry, anchoring stops, those pins and the stripping
stay at the last confirmed anchor, and the disk keeps growing (the proof
window itself still follows the tip). Size the wallet for the chain's real
cadence and alert well before it is empty.

**Size it.** The wallet needs

```
fee per anchor × anchors per day × days of runway  + reserve
```

The reserve is what the wallet must still hold to build an anchor: about
1 ADA for metadata anchors (the change output) and about 5 ADA for script
anchors (the collateral). The runway the node reports already keeps it back.

- *Fee per anchor*: about 0.17–0.2 ADA for metadata anchors and about 0.35 ADA
  for script anchors (the table above). After a few anchors the node reports
  its own figure as `avgAnchorFeeLovelace` in `/status` under `anchor`.
- *Anchors per day*: an idle chain anchors once per
  `anchor.max-interval-minutes` (24 a day at the default 60). A busy chain
  anchors every `anchor.every-blocks` blocks, one anchor at a time, so as
  often as Cardano confirms them, which can be every minute or two. Measure
  it: `86400 / avgAnchorIntervalSeconds`.
- Example: script anchors on a busy chain, one every 2 minutes, are 720 a
  day × 0.35 ADA ≈ 252 ADA a day; a 7-day runway needs about 1,800 ADA. The
  same chain when idle needs about 8.4 ADA a day.

**Watch it.** On the anchor leader, the `anchor` block of `/status` reports:

| Field | Meaning |
|---|---|
| `funding` | `OK`; `LOW` when the runway is under 24 hours; `STALLED` when the last anchor build failed because the wallet cannot pay |
| `walletBalanceLovelace` | spendable balance (pure-ADA outputs of at least 1 ADA) at the last anchor build, less the fees paid since |
| `avgAnchorFeeLovelace`, `avgAnchorIntervalSeconds` | average fee and spacing of the node's last 32 anchor transactions |
| `runwayAnchors`, `runwayHours` | how many anchors, and how long, the balance pays for at that fee and cadence |
| `insufficientFundsFailures` | anchor builds that failed for funds since the node started |

The node reads the balance only when it builds an anchor, from its own
Cardano UTxO view: it uses the node's local Cardano view and makes no
external request. Fee and cadence need one and
two anchors after a start, so right after a restart the runway fields are
absent and `funding` is `OK` until then. The balance is read again only at
the next anchor build, so after a top-up `LOW` clears at that build. A
metadata chain builds an anchor only while blocks are pending, so on an idle
metadata chain that waits for the next block. The same values are Prometheus
metrics (§14.4). Each change of `funding` is logged once: a WARN when it
becomes `LOW` (`Anchor wallet ... runway is low: about N h ...`) or
`STALLED` (`Anchor STALLED (insufficient funds): anchor wallet ... cannot pay
the next anchor fee`), and an INFO when it is `OK` again. While stalled,
`lastError` reads `Anchor STALLED (insufficient funds): top up anchor wallet
<address>; anchoring retries on its own`, and the `appchain` health group is
DOWN.

**Alert on it.** Set up at least:

- `yano_appchain_anchor_funding_state >= 1` (runway under 24 h): top up within
  the day.
- `yano_appchain_anchor_funding_state == 2`, or any increase of
  `yano_appchain_anchor_insufficient_funds_total`: anchoring has stopped; top
  up now.
- `yano_appchain_anchor_lag_blocks` climbing for longer than your anchor
  interval: anchoring has stalled for any reason, funds included.
- `GET /q/health/group/appchain` DOWN, with `<chain>.anchorFunding` naming
  `LOW` or `STALLED`. This health group is for alerting only: never use it
  as a liveness, readiness or load-balancer probe, or a low wallet takes the
  node out of service.

For a different warning margin than 24 hours, alert on
`yano_appchain_anchor_runway_hours` directly (it is NaN, not 0, while the
runway is not known yet).

**Top it up.** Send pure ADA to the wallet address (`anchor.walletAddress`
in script mode, `anchor.address` in metadata mode, also logged at startup).
Prefer a few large outputs over many small ones: the node selects fee inputs
from the wallet's first 50 outputs. No restart is needed. While stalled, the
leader retries the due anchor on every anchor tick (every 10 seconds); the
first build after the top-up succeeds, `funding` returns to `OK` and anchoring
carries on without any action.

### 5.2 Metadata anchors

```yaml
yano:
  app-chain:
    anchor:
      enabled: true
      mode: metadata                                    # default
      signing-key: "<anchor wallet Ed25519 seed hex>"   # separate from member keys
      every-blocks: 10                                  # anchor cadence
      max-interval-minutes: 60
      metadata-label: 7014
    l1:
      stability-depth: 36        # L1 depth of the l1-ref carried in app blocks
```

Commits `[chain-id, from-height, to-height, block-hash, state-root]` as tx
metadata (label `7014` by default). Anchors start automatically once the
wallet holds funds. Unconfirmed anchors are resubmitted; an L1 rollback that
undoes an anchor puts it back in pending automatically.

### 5.3 Script anchors (thread NFT + on-chain validator)

```yaml
yano:
  app-chain:
    anchor:
      enabled: true
      mode: script
      signing-key: "<anchor wallet Ed25519 seed hex>"
      every-blocks: 30
      # script.validator / script.thread-policy default to the bundled julc
      # artifacts; an Aiken twin ships in-repo (same ABI, interchangeable):
      #   script:
      #     validator: file:/path/to/anchor-validator.plutus.json
      #     thread-policy: file:/path/to/thread-policy.plutus.json
    l1:
      stability-depth: 36
```

One-time **bootstrap** per chain (leader only, wallet must be funded):

```bash
curl -X POST localhost:7070/api/v1/app-chain/chains/<chain-id>/admin/anchor/bootstrap \
  -H "X-API-Key: $API_KEY"
```

The route is privileged, so it needs the node's API key. On a node set up with
`appchain join`, `./yano.sh appchain anchor` creates the wallet, waits for
funds, and runs this bootstrap for you.

The bootstrap consumes a seed UTxO from the wallet and mints a **one-shot
thread NFT** into the anchor validator's script address with the genesis
datum at app height `0`. This transaction establishes identity only; it does
not unilaterally certify the current app tip. On a non-empty chain the leader
immediately starts the normal threshold-co-sign round for the first real
advance, without waiting for another user transaction or the configured
anchor cadence. That mint defines the chain's permanent on-chain identity:

- **thread policy id** — unique per chain (derived from the consumed seed
  UTxO; can never be minted again). Burning is forbidden by the policy.
- **script address** — the validator is parameterized by the policy id, so
  every chain gets its own address.
- The NFT's **asset name is the first 32 bytes of the chain-id's UTF-8
  encoding** (the whole id when it fits), giving explorers a useful label.
  The full chain id remains in the datum. Identity and uniqueness come from
  the policy id, never the name.

From then on the leader runs threshold **co-sign rounds**: it builds the
advance tx (spending the thread UTxO, writing the next datum), members verify
the proposed range against their OWN ledger + L1 view and return Ed25519
witnesses, and at `threshold` signatures the tx is submitted. The on-chain
validator independently enforces: exactly one continuing thread output,
the exact v1 datum profile on both input and successor (seven fields,
version 1, bounded chain id, non-negative height, 32-byte commitments,
1--32 sorted unique member keys, and a valid threshold), monotonic height,
unchanged chain-id, ≥ threshold signatures of the datum's member set, and no
value drain. Membership changes (§14.2) flow into the datum, so the on-chain
member set tracks the chain's governance.

> **Preview upgrade note:** the July 2026 pre-release v1-profile hardening
> changed both bundled spending-validator hashes. An anchor bootstrapped with
> an earlier preview artifact has a different immutable identity and must be
> re-bootstrapped after cleaning or migrating that disposable preview state.
> The thread policy did not change. Released validator identities will use an
> explicit versioned migration rather than an in-place artifact replacement.

Watch progress in `/status` under `anchor` (`bootstrapped`, `threadPolicyId`,
`scriptAddress`, `walletAddress`, `cosignPending`, `lastAnchorTx`,
`lagBlocks`), or on the `/ui/app-chain/` page's L1 Anchor card.
`lastAnchoredHeight` is the newest anchor this node has seen, and
`lastAnchorTx` and `lastAnchorL1Slot` belong to it. `canonicalAnchoredHeight`
is the newest anchor confirmation still on L1's canonical chain, so it stays
behind an anchor rolled back on L1, and `lagBlocks` (and
`yano_appchain_anchor_lag_blocks`) counts from it. The canonical anchor's
transaction comes from `GET anchor/commitment`. Anchors fire
when at least one NEW block exists and `every-blocks` accumulated since the
last anchor (or `max-interval-minutes` elapsed). The first real advance after
bootstrap is immediate when the app tip is non-zero; an app chain that has
never produced a block remains at height `0` and has nothing to anchor.

Every member checks the advance body before it signs (ADR-059 framework
addition 6). It resolves every input and collateral input in its own L1 UTxO
view and refuses the body when an input is unknown, when any script input other
than the anchor UTxO is spent, when an input is locked by its own member key, or
when the body mints, burns, carries certificates, withdraws, votes or proposes.
The leader applies the same structural checks to its own body before signing.

**UTxO view requirement.** Because every member resolves every input, each
member's L1 UTxO store must hold the anchor thread UTxO *and the anchor
leader's fee and collateral wallet UTxOs*. A member that cannot resolve an input
refuses to co-sign (fail closed); with too many such members the advance never
reaches the threshold and anchoring stalls. With `yano.filters.utxo.enabled=true`
list both the anchor script address and the leader's wallet address (or its
payment credential) in `yano.filters.utxo.addresses` /
`yano.filters.utxo.payment-credentials` on **every** member. Startup fails when
the node's own anchor wallet (leader) or the known anchor script address is
filtered out; on any member with the filter on, anchor status carries
`utxoViewFiltered: true` and a `utxoViewWarning`, since a follower cannot know the
leader's wallet address. Storage filters registered by plugins are not visible to
this check; they must admit the same outputs. Anchor status reports the last
refused co-sign as `lastCosignRefusalKind` — `unresolvable-input` (the member's
view lacks an input: a lagging or filtered view), `hazard` (the body itself is
unsafe) or, on anchor profile v2, `l1-tip-bound`. `l1-tip-bound` means the body's validity
window is not bounded by the member's own L1 tip: there is no tip, or the window opens
too far after it. The member cannot tell a lagging L1 view of its own from a
future-dated body, so check the member's L1 sync before suspecting the leader.
`lastCosignRefusal` and `lastError` give the detail.

#### Anchor profile: v2, pinned identity, membership handoff (opt-in)

These chain-wide settings must be identical on every member, including members
without `anchor.enabled`. Without them a chain anchors exactly as described
above.

```yaml
yano:
  app-chain:
    anchor-profile:
      version: 2                 # anchor v2 (ADR-059 framework addition 5)
      max-window-ms: 600000      # validator parameter, default 10 minutes
      # Required off mainnet, preprod and preview (Shelley slot-to-time):
      slot-zero: 0
      slot-zero-time-ms: 1700000000000
      slot-length-ms: 1000
      pinned:                    # all seven keys or none (framework addition 3)
        thread-policy-id: "<28-byte hex>"
        thread-asset-name: "<hex, 0..32 bytes>"
        script-hash: "<28-byte hex>"
        genesis-id: "<state.genesis-id>"
        application-id: "<state-machine id>"
        commitment-profile: mpf-blake2b256-v1
        format-fingerprint: "<state.format-fingerprint>"
    membership:
      mode: governed
      anchor-handoff: true       # framework addition 4
      anchor-handoff-gate: "<id of the registered membership-handoff-gate>"
```

- **Anchor v2** (`anchor-v2.cddl`) appends `updatedAtMs` to the datum. The
  validator requires `updatedAtMs` to equal the transaction's validity upper
  bound, with a window of at most `max-window-ms`, and allows a *pure
  heartbeat*: the same height, block hash, state root, members and threshold
  with a strictly newer `updatedAtMs`. The leader sends a heartbeat when no
  advance happened for `anchor.max-interval-minutes`. On v2 the time trigger for
  advances and heartbeats runs from the on-L1 anchor's `updatedAtMs`, not from
  the last attempt: a failed round is retried on the next tick while the anchor
  is older than `anchor.max-interval-minutes`. Members also bound the window by
  their own L1 tip: they refuse a body whose window starts more than
  `min(max-window-ms, 5 minutes)` after their tip, has already ended at their
  tip, or is empty, and refuse to co-sign at all without a local L1 tip. A
  leader therefore cannot collect far-future heartbeats to submit later; any
  co-signed body can set `updatedAtMs` at most that skew plus `max-window-ms`
  beyond the time it was signed. The validity window is
  `min(anchor.validity-slots, max-window-ms)` from the current L1 slot, so keep
  it inside the network's forecast horizon. A v2 chain is a new anchor
  identity; it bootstraps its own thread. `anchor-profile.version` cannot change
  on an existing thread: startup fails when the persisted identity's script hash
  differs from the configured validator's (see *Persisted anchor identity* below).
- **Pinned identity**: members install the pinned identity at startup instead
  of adopting one from the first sign request, and only the pinned thread
  token is the anchor. Startup fails when the configured artifact's script
  hash, the chain's genesis id, application id, commitment profile or format
  fingerprint differs from the pin, when the node already holds a different
  identity, or when the anchor leader is not in script mode.
- **Membership handoff**: a governed membership change that reaches its
  approvals is committed as *pending* instead of activating. The next anchor
  advance carries the pending set, co-signed by the anchor datum's current
  members, and the change activates in consensus only when a finalized block
  reports that an L1-stable anchor output carries it. That report comes from a
  `MembershipHandoffGate`, which a capability bundle that observes anchor
  outputs (ADR-059 `asset-anchor-v1`) contributes through the
  `membership-handoff-gate` contribution kind (`MembershipHandoffGateProvider`
  in its plugin manifest). The chain selects it by id with
  `membership.anchor-handoff-gate`; both settings are part of the consensus
  profile, so a new chain is needed to change either, and every member must run
  the bundle. A gate must bind its L1 fact to the specific pending change, for
  example by requiring the anchor datum's height to be at least the change's
  committed height, so a stale anchor output with an equal member set never
  finalizes a re-proposed change. The framework ships no gate, so startup
  **fails** when `membership.anchor-handoff: true` names no gate or a gate no
  installed bundle registers, when the chain anchors in metadata mode, or when
  the node has no L1 access: a pending change could otherwise never activate.
  Further changes are void while one is pending. A pending change that cannot
  finalize is withdrawn by a governed cancel: each approving member calls
  `POST /admin/membership-handoff/cancel` (`AppChainGateway.cancelPendingMembershipHandoff()`);
  the cancel names the pending change's committed height, needs the current
  threshold, and clears only that change. If the
  pending set was already carried by an anchor, the next advance moves the
  anchor back to the current members and needs that pending set's threshold to
  sign. While the anchor datum carries members that are not yet consensus
  members, the leader starts each co-sign round with the datum members that are
  also current members when they meet the datum threshold. Status shows the
  pending change under `membershipHandoff`.

**Persisted anchor identity.** At startup every member with L1 access checks
that the script hash of the anchor identity it already holds (bootstrapped,
adopted or pinned) equals the hash of the configured validator
(`anchor.script.validator` at `anchor-profile.version`), and **fails startup**
when it does not. This catches a version or validator switch on an existing
thread, which would otherwise make the node refuse every advance. The built-in
v1 and v2 validators are pinned by golden script-hash tests, so a framework
upgrade cannot move them silently; a deliberate change to a built-in validator
is a new anchor identity and needs a new thread. To recover from a failed
start, restore the previous `anchor-profile.version` / `anchor.script.validator`.

**Exact handoff keys.** `membership.*` stays open for membership strategy
plugins, but any key starting with `membership.anchor` or `membership.handoff`
must be exactly `membership.anchor-handoff` or `membership.anchor-handoff-gate`.
Other spellings (for example `membership.anchor-handof`,
`membership.anchor.handoff` or `membership.handoff`) fail configuration
parsing instead of silently reading as off.

Every script-anchor member independently reconciles `lastAnchoredHeight`,
`canonicalAnchoredHeight`, `lastAnchorTx`, `lastAnchorL1Slot` and `lagBlocks`
from the authenticated thread UTxO in its own L1 view.  These durable fields should converge across
members.  The page's “Anchors Confirmed/Observed (since restart)” value is a
node-local operational counter and may differ after restarts.

The reconciliation read is accepted only when the UTxO store's committed
slot and block hash exactly match the node's canonical L1 point.  A follower
also keeps a first-seen script identity non-authoritative until an exact
advance transaction that it verified is accepted by the on-chain threshold;
a single member's sign request cannot by itself open evidence or effect gates.

### 5.4 Independent verification (auditors, third parties)

The design goal: **prove a record's inclusion without trusting any Yano
node.** What lives on L1 (readable from any Cardano source — an explorer,
Koios, db-sync, your own node): the thread UTxO's inline datum with
`(version, chain-id, height, block-hash, state-root, member-keys,
threshold)`, and the validator-enforced chain of every advance back to the
one-shot mint.

**Any message (e.g. an order on an ordered-log chain):**

1. `GET /api/v1/app-chain/chains/{chainId}/evidence/{messageIdHex}` — portable
   **evidence material**: the message's block, every block up to the next
   anchored one, finality-cert signatures, claimed member set, and anchor ref.
   A portable segment carries at most 4,096 blocks and at most one configured
   block-byte budget (with a 16 MiB absolute ceiling). If reaching the current
   anchor would exceed either bound, the response intentionally contains only
   the finalized message block and no anchor reference; obtain an archived
   bundle or a future range proof rather than treating the missing reference
   as failed finality.
2. Obtain the expected chain id, member keys, and threshold independently from
   the trusted chain profile or the exact Cardano anchor datum. Verify with
   `EvidenceVerifier.verify(bundle, trustContext)` from `yano-x-appchain-api`. It
   checks message-id inclusion via the recomputed messages-root, the prev-hash
   chain, the independently pinned m-of-n signatures, and the claimed anchor
   block hash. Never derive the trust context only from the bundle.
3. Close the loop on L1: fetch the transaction and outputs, require the expected
   script address and state-thread token, decode the canonical inline datum,
   and match its chain id, height, block hash, state root, member set, and
   threshold. Transaction-hash visibility alone is not anchor verification.

Finality signs the block header, whose messages-root commits ordered message
ids. It does not independently authenticate every serialized message-envelope
field or the stored proposer field. After body pruning, evidence still proves
the retained message id was included but reports that original content was not
verified.

**Any state entry (e.g. a kv-registry key) against the anchored root:**

`GET /api/v1/app-chain/chains/{chainId}/state/proof/{keyHex}` returns an **MPF
inclusion proof** verifiable against the `state-root` in the L1 datum with
any independent MPF implementation (the `vds-mpf` Java library or Aiken's
`merkle-patricia-forestry` — same construction, so on-chain verification in
a validator is also possible). Add `?height={anchoredHeight}` to request a
proof against that exact retained historical post-state root.

The console's portable-verification card can load the latest anchored proof
and verify it with the release-matched bounded verifier. The equivalent
read-class API calls are:

```text
GET  /api/v1/app-chain/chains/{chainId}/anchor/commitment
GET  /api/v1/app-chain/chains/{chainId}/state/proof/{keyHex}?height={height}
POST /api/v1/app-chain/chains/{chainId}/proof/verify
```

The verification request contains `mode` (`inclusion` or `exclusion`),
`expectedRootHex`, `keyHex`, optional inclusion `valueHex`, and
`proofWireHex`. Keys are limited to 256 bytes; values and proof wires are
limited to 1 MiB each. All hex is canonical lowercase. The result establishes
the MPF relationship to the supplied root only. The anchor projection is
explicitly **L1-confirmed by this node**; independently resolve and validate
the shown Cardano transaction before treating its root as an external trust
anchor.

The generic console groups this work under **Proofs**, with separate
**Message**, **State**, **Import and verify**, and **Advanced** workflows.
Typed state subjects are discovered from the immutable capability manifest;
plugins contribute closed data descriptors rather than executable UI code.
See the [Proof Lab guide](appchain/PROOF_LAB.md) for operator,
application-author, plugin-author, independent-verifier, and Cardano-validator
procedures, including the default finalized block-message-root index and the
MPF/JMT trust boundary.

### 5.5 L1 observations (reacting to L1 events)

The reverse direction — the app chain consuming L1 facts — is handled by
**observers** (ADR 008.4 §3): each member watches its own L1 view, and an
observed fact is injected as a framework message on the reserved
`~l1/<observer-id>` topic only after it is `l1.stability-depth` blocks deep.
Followers re-derive the claim from their OWN L1 stream before accepting it,
so a compromised proposer cannot fabricate L1 facts.

```yaml
yano:
  app-chain:
    l1:
      stability-depth: 36          # observers REQUIRE stability-depth > 0
    observation:
      # SHA-256 of the exact Shelley genesis file for this L1 network.
      # Required when any block or epoch observer is configured.
      l1-network-genesis-id: "0123456789abcdef...64 lowercase hex characters"
    observers:
      deposits:
        type: address-deposit      # built-in: watch an address for deposits
        address: "addr_test1..."
      papers:
        type: metadata-label       # built-in: watch a tx metadata label
        label: "20250712"
```

Observer config and `observation.l1-network-genesis-id` must be **identical on
every member** (they are consensus-critical). The genesis id is a 32-byte
network identity encoded as 64 lowercase hex characters; use the SHA-256 of
the exact Shelley genesis file shared by the members. It prevents otherwise
identical observer profiles on different L1 networks from sharing an app-chain
consensus identity. Startup fails when an observer is configured without it.

Custom block observers implement `L1ObserverProvider`; custom epoch observers
implement `L1EpochObserverProvider` (ServiceLoader, same plugin pattern as
state machines). Every custom provider must override
`consensusIdentity(observerId, settings)` and return an
`L1ObserverConsensusIdentity` containing:

- a positive observer ABI version;
- the canonical claim schema identifier;
- a positive canonical ordering version; and
- deterministic, unambiguous identity bytes for every setting that can change
  emitted claims or their order.

Normalize and length-delimit variable fields. Do not include credentials,
URLs, paths, retry limits, timeouts, or other operational settings that cannot
change deterministic observation output. The default SPI method deliberately
throws, so a custom provider cannot start until it declares this contract.

Read observations like any messages:
`GET .../messages/by-topic/~l1%2Fdeposits`.

---

## 6. Custom app chains (your own state machine)

The framework never interprets message bodies — a **state machine** does.
Before writing one, check the standard library (section 9): registry,
approvals, balances and document-trail machines ship in the distribution. The
separate packaged role-workflow bundle supplies generic `role-approvals` for
non-member business actors. The evidence-profile bundle supplies the complete
`role-evidence` preset; see
[Domain Actors and Role-Aware Approvals](APP_CHAIN_DOMAIN_ROLES.md).
For everything else, implement
`org.yanoproject.x.framework.api.appchain.AppStateMachine`:

```java
public class OrderBookStateMachine implements AppStateMachine {
    @Override
    public String id() { return "order-book"; }

    @Override
    public AdmissionResult validate(AppMessage message) {
        // fast, side-effect-free mempool admission (body is your format)
        return AdmissionResult.accept();
    }

    @Override
    public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        // deterministic! called once per finalized block, in order, on every node.
        // everything written here is committed atomically with the block and
        // becomes part of the MPF state root.
        for (AppMessage m : context.messages()) {
            MyOrder order = decode(m.getBody());          // your codec
            writer.put(order.idBytes(), order.toBytes());
        }
    }
}
```

Rules: `apply` must be **deterministic** — every member re-executes it and
the resulting state root must match the proposer's byte-for-byte, or the block
is rejected (and your chain stalls at that height). Forbidden inside
`apply()`: wall-clock time (use `context.block().timestamp()`), randomness, network or
file I/O, environment reads, iteration over unordered collections
(`HashMap`/`HashSet` — use ordered ones), and locale/charset-dependent or
library-default serialization. A block's `view`, `proposer` and
`justification` are those of its first proposal: a value recovered in a later
view is re-proposed with its original block bytes (ADR-068), so reading them is
deterministic. Execution never sees the finality certificate
(`context.block().cert()` is always empty), because members can hold different
certificates for the same block. Note that `validate()` runs at the proposer's
admission only — any rule that must hold by consensus belongs in `apply()`.

**Verify before deploying** with the conformance harness (in `yano-x-appchain-core`,
ADR 008.1 I1.6) — it applies one identical block corpus through the real
ledger commit path in N independent runs plus a kill-and-reopen replay, and
asserts byte-identical roots at every height:

```java
StateMachineConformance.builder(new MyStateMachineProvider())
        .blocks(50).messagesPerBlock(5).seed(42)
        .bodyGenerator((height, index, random) -> myRealisticCommand(random))
        .assertDeterministic();   // AssertionError with the exact divergence height
```

The plugin template ships this test pre-wired (`CounterConformanceTest`).

### 6.1 Deploy as a plugin jar on the default distribution (no rebuild)

1. Implement `AppStateMachineProvider`:
   ```java
   public class OrderBookProvider implements AppStateMachineProvider {
       public String id() { return "order-book"; }
       public AppStateMachine create() { return new OrderBookStateMachine(); }
   }
   ```
2. Add the ServiceLoader entry to your jar:
   `META-INF/services/org.yanoproject.x.framework.api.appchain.AppStateMachineProvider`
   containing the provider class name.
3. Add the bundle manifest
   `META-INF/yano/plugins/<bundle-id>.json`; its contribution kind, name and
   provider class must exactly match the ServiceLoader entry. Package any
   non-host runtime dependencies into the same reproducible bundle JAR; do not
   deploy adjacent thin dependency JARs as one catalog-v1 bundle.
4. For schema-aware tooling, add the data-only descriptor
   `META-INF/yano/appchain-config-metadata-v1.json`. For distribution or CI
   trust, sign the descriptor and exact runtime manifest in
   `META-INF/yano/appchain-config-metadata-v1.sig.json`, then verify with an
   operator-pinned raw Ed25519 public key:
   ```bash
   ./yano.sh appchain metadata verify plugins/order-book.jar \
     --trust-key vendor-release-2026=<64-hex-public-key>
   ```
   Verification authenticates publisher identity and the byte binding only.
   It does not load the plugin or raise third-party metadata above `PARTIAL`
   validation coverage. The envelope schema and canonical payload contract are
   packaged as `appchain-metadata-trust.schema.json` and documented by the
   app-chain developer tool.
5. Before the application is sealed, every operator, the coordinator
   included, copies the identical jar into the extracted distribution's
   `plugins/` directory. The setup draft selects it through the
   `custom-plugin` recipe, with the machine id as the `stateMachine` answer:
   ```bash
   ./yano.sh appchain new orders --chain orders=custom-plugin \
     --answer orders.stateMachine=order-book
   ```
   `seal` records the SHA-256 of every jar in `plugins/`, and `join` and
   `start` refuse a jar that was added, removed, or replaced. To change it
   later, each operator copies the same new jar, runs `appchain stop`, then
   `appchain join <app>.chain --accept-bundles`, then `appchain start`. On a
   hand-configured node, the equivalent is `yano.plugins.directory` (default
   `plugins/`) plus `yano.app-chain.state-machine: "order-book"`. Unknown ids
   fail fast at startup with the list of available machines.
   Compile against the `yano-x-appchain-api` artifact (`AppStateMachine`,
   `AppMessage`, `AppStateWriter` live there / in `yaci-core`).
   A ready Gradle project for this is `scaffolds/plugin-template`.

Runtime activation requires a schema-v1 plugin manifest and passes through
`PluginProviderRegistry`. A ServiceLoader entry alone is not a supported
activation path. The provider entry, manifest contribution, and dependency
closure must agree; the bundle must not embed host SPI classes.

### 6.2 Embed programmatically (library mode)

For fully custom nodes, `AppChainSubsystem` (module `runtime`,
`org.yanoproject.x.framework.cardano`) is a public kernel `Subsystem`
whose constructor accepts your `AppStateMachine` instance directly. A
first-class `YanoAssembly.appChain(spec)` builder is planned; until then the
plugin-jar route is the recommended packaging for custom chains.

---

## 7. Configuration reference

Flat (single-chain) keys. The same suffixes apply per chain under
`yano.app-chain.chains[i].` (section 8):

| Property (`yano.app-chain.`) | Default | Description |
|---|---|---|
| `enabled` | — | See "Enabling" below |
| `chain-id` | — | App-chain identity (required; 1–128 valid UTF-8 bytes, no NUL) |
| `signing-key` | — | This member's Ed25519 private seed, hex, or a `scheme:reference` external-signer spec (§12) |
| `members` | — | Comma-separated member public keys, hex (required; must include own key; at most 32 in v1) |
| `peers` | — | Comma-separated app-group peers `host:port` (their N2N server ports) |
| `sequencer.proposer` | empty | Fixed sequencer's public key F (implies `sequencer.mode: fixed`), the preferred leader of the sticky view (consensus guide §6.1). Committed in the consensus profile with `sequencer.mode`: **must match on all members** and is fixed for the chain's life. No proposer AND no mode = diffusion-only (messages replicate, but no blocks/ledger) |
| `sequencer.mode` | `fixed` | Consensus mode: `fixed` (ADR-005 S1, with the sticky view), `rotating` (S2 — each height's view-0 leader is drawn from the consensus context and the parent block hash; needs no fixed proposer and has no settings), or a plugin `SequencerModeProvider` id. Committed in the consensus profile: **must match on all members**. Finality (threshold certs, one-vote-per-height) is identical in every mode. The `sequencer.leader` status field names the leader in every mode |
| `threshold` | `1` | Finality certificate signatures required |
| `membership.mode` | `static` | `governed` = membership changes are finalized chain transactions requiring threshold-many identical member commands (§14.2, ADR 008.3). **Must match on all members** |
| `membership.approval-window-blocks` | `600` | `governed` only: blocks a half-approved command stays pending before expiring |
| `transport.mode` | `shared` | Outbound app transport (node-global). `shared`: when the L1 upstream is also an app-group peer, protocols 100/103 ride its session — one TCP connection per peer pair, with an automatic dedicated-dial fallback if the session stays down (~15s grace). `dedicated`: always dial a separate app connection (bandwidth isolation from L1 sync). Peers that are not the upstream always use dedicated dials; inbound is unaffected (the server port multiplexes both since v1). Per-peer transport is visible in `status` under `peerTransports` |
| `block.interval-ms` | `2000` | Proposer tick (blocks are only made when messages are pending) |
| `block.propose-on-commit` | `true` | Node-local: when a block commits while messages wait in the pool, the next height's leader proposes on the commit path (after `block.min-interval-ms`) instead of waiting for its next tick, so a block cycle longer than `block.interval-ms` is followed at once rather than at the second tick. The tick stays the idle cadence. `false` restores tick-only proposing |
| `block.min-interval-ms` | `block.interval-ms` | Node-local, commit path only: the earliest a proposal made on commit follows the previous block's timestamp (0..600000 when set; unset, it equals `block.interval-ms`, however long), waiting at most `block.interval-ms`. The default keeps about one block per interval under light load; `0` proposes back to back. The fixed tick ignores it |
| `block.proposer-max-messages` | `block.max-messages` (no cap) | Node-local: the message budget of one proposal this node makes. Mandatory L1 observations take it first and are never cut (they alone may exceed it); observation results and pooled messages share the remainder. Refused above `block.max-messages`, which stays the validity bound every member applies; a proposer may always select fewer, so members with different values interoperate. Leave it unset on a WAN, where larger blocks spread each consensus round trip over more messages (in run 7 a cap of 2,000 halved the ceiling with a 0.4 s member). On a LAN at overload a lower value (for example 2,000) keeps block cycles short and latency smooth, with the same drain throughput |
| `block.compact.gossip-wait-percent` | `25` | Node-local: a leader always proposes in compact form (`~consensus/propose-compact`, ADR-070): the header, the ordered message ids and sizes, a digest over the messages' signature bytes (it makes the rebuild byte-exact) and, inline, the inputs members cannot have from gossip (the leader's L1 inputs and observation results); it sends the full block only when the compact form would not be smaller. Members rebuild the exact block from their pools and judge it on the unchanged proposal path. This setting is how long a member still missing bodies waits for gossip, in percent of the round timeout (0–100), before it floods `~consensus/need-full` (at once when its copies' signature bytes differ); the proposer answers once with the full proposal. Re-proposals stay full. Upgrading a chain from a build without compact proposals is stop-all: stop every node, upgrade them all, start them again. Before a downgrade below this build, stop every node and check each store with `appchain cutover downgrade-check --store <dir>`, which exits 2 while a compact vote lock is outstanding above the tip. Counters are in `sequencer.compactProposals` and the `yano_appchain_compact_*` metrics |
| `block.max-bytes` | `4194304` (4 MiB) | Primary finalized-block-size cap (v1 maximum 16 MiB). The proposer reserves the framework's worst-case 32-member finality-certificate headroom before selecting messages; members reject oversized proposals and finalized blocks. Must exceed `max-message-bytes` by the pinned envelope/certificate headroom. Tune for throughput |
| `block.max-messages` | `5000` | Safety backstop against tiny-message floods (v1 maximum 10,000; the byte cap above is primary) |
| `state-machine` | `ordered-log` | Built-in id, a stdlib id (§9) or a plugin provider id |
| `max-message-bytes` | `65536` | Max opaque body size (v1 maximum = 16 MiB minus the pinned block-envelope and worst-case certificate headroom) |
| `max-ttl-seconds` | `3600` | Max message TTL; must exceed `block-time.max-forward-skew-ms` in whole seconds (the node refuses to start otherwise). Consensus profile (must match on all members): a block is invalid if it carries an envelope that expires before the block's time or more than this many seconds after it (ADR-071 D5) |
| `default-ttl-seconds` | `600`, capped at `max-ttl-seconds` | TTL applied to REST submissions; must not exceed `max-ttl-seconds` |
| `anchor.enabled` | `false` | L1 anchoring on this node (the anchor leader; script-mode members need NO anchor config) |
| `anchor.mode` | `metadata` | `metadata` (data-only tx) or `script` (thread-NFT + on-chain validator, §5.3) |
| `anchor.signing-key` | — | Anchor wallet seed, hex, 32 bytes (required if anchoring; §5.1) |
| `anchor.every-blocks` | `10` | Anchor after this many new app blocks |
| `anchor.max-interval-minutes` | `60` | Anchor at least this often while blocks pend |
| `anchor.metadata-label` | `7014` | Metadata label of anchor txs (metadata mode) |
| `anchor.script.validator` | `builtin:aiken` | Script mode: anchor validator artifact — `builtin:aiken`, `file:/path` (blueprint or raw hex) or `hex:...` |
| `anchor.script.thread-policy` | `builtin:aiken` | Script mode: thread-policy artifact (same forms) |
| `anchor-profile.version` | `1` | `2` selects anchor v2: heartbeats and a bounded `updatedAtMs` (§5.3). Must match on all members |
| `anchor-profile.max-window-ms` | `600000` | Anchor v2 validator parameter: maximum validity window |
| `anchor-profile.slot-zero` / `slot-zero-time-ms` / `slot-length-ms` | built in for mainnet, preprod, preview | Anchor v2 slot-to-POSIX conversion; required on other networks |
| `anchor-profile.pinned.*` | — | Pinned anchor identity (all seven keys or none, §5.3); startup fails closed on a mismatch |
| `membership.anchor-handoff` | `false` | Governed changes wait for an L1-stable anchor handoff (§5.3); consensus profile; requires `membership.mode: governed`, a script anchor with L1 access and `membership.anchor-handoff-gate` |
| `membership.anchor-handoff-gate` | — | Id of the registered `membership-handoff-gate` contribution that finalizes handoffs; required with `membership.anchor-handoff: true`, rejected without it; consensus profile. Keys starting `membership.anchor` / `membership.handoff` must be one of these two exactly |
| `block-time.max-backward-skew-ms` | `0` (off) | Opt-in: voters refuse a fresh proposal more than this many ms behind their clock (consensus profile); 0 or 1000..600000 |
| `storage.tier` | `archive` | Node-local storage tier (ADR-071 D9, ADR-076, §13): `archive` prunes trie versions below `state.proof-pruning.retain-heights`, keeps every block, so it serves catch-up from genesis, and records each committed block's state writes for the state history archive; `prune-proofs` prunes trie versions the same way and keeps every block, without write records; `prune-history` also drops block bodies, message ids and outcome records below the anchor horizon. Every tier keeps the trie version of every anchored height from the latest L1-stable anchor on. Restart required; never in a digest |
| `storage.archive-peers` | — | Comma-separated archive nodes for this chain. Without one, a `prune-history` node reports a status warning (`storage.warnings`) |
| `state.proof-pruning.retain-heights` | `2000` in `archive`, `10000` in the other tiers | Trie-version window behind the tip, in every tier (MPF state only) |
| `state.proof-pruning.interval-seconds` | `3600` | How often the trie-version prune runs; after a start, the first pass runs this long after the last completed one (at least 60 s, or the interval if shorter, after the start) |
| `state.proof-pruning.mark-threads` | `2` | Node-local, 1 to 16: workers that read retained trie nodes in parallel during a prune pass. More workers finish the pass sooner and raise the disk's random-read IOPS while it runs, which blocks and proofs share |
| `storage.history.queue-max-mb` | `16384` | Node-local, `archive` only (ADR-076, §13): bound of the queue of write records. A height whose record would take the queued bytes above it is not captured and becomes a gap with a skip note in the status. Restart required |
| `storage.history.min-free-mb` | `4096` | Node-local, `archive` only: a height is not captured while the ledger volume's free space, sampled once a second, is below this plus the record's size, or while the sample is stale. Restart required |
| `storage.history.max-record-mb` | `64` | Node-local, `archive` only: a block's write record above this is not captured; at most 1,024. Restart required |
| `storage.history.dir` | `<ledger path>-history` | Node-local: directory of the sealed state history archive (`segments/`, `snapshots/`, `markers/`). Restart required |
| `storage.history.segment-heights` | `10000` | Node-local, `archive` only: the oldest queued range is sealed into a segment once it holds this many heights; at most 100,000, so a segment's manifest stays readable from a store. Restart required |
| `storage.history.segment-max-mb` | `512` | Node-local, `archive` only: the oldest queued range is also sealed once it holds this many MiB of write records; a segment holds at most this much. Restart required |
| `storage.history.segment-max-seconds` | `900` | Node-local, `archive` only: the oldest queued range is also sealed once its oldest height has been queued this many seconds. Restart required |
| `storage.history.snapshot-every-heights` | `100000` | Node-local, `archive` only: a snapshot of the whole state is folded from sealed segments at every multiple of this height. Restart required |
| `storage.history.snapshot-keep` | `2` | Node-local, `archive` only: snapshots kept; an older one folded here is deleted, except the newest verified one and the one below it. A snapshot not folded here is a sole copy and follows `local-retention`. Restart required |
| `storage.history.stores` | none | Node-local, `archive` only: comma-separated aliases of `state-publication-stores.<type>.targets.<alias>` targets the archive is uploaded to, each file verified. Only an `s3` target with write credentials or a `file` target qualifies; any other stops the start. Restart required |
| `storage.history.local-retention` | `all` | Node-local, `archive` only: `all`, a number of heights, or a duration (`30d`, `12h`, `P30D`). How long a segment (or a snapshot not folded here) stays locally once every store holds it; each store's copy is read back and compared by checksum just before the delete. Never deletes without stores, the newest segment, or a segment above the newest verified snapshot. Restart required |
| `storage.history.upload-max-mbps` | none | Node-local, `archive` only: the uploader's average rate in megabits per second; unset, no limit. Restart required |
| `storage.history.public-url` | none | Node-local: `http(s)` URL of an `appchain history serve` for this chain; `410 STATE_PRUNED` answers name it as `archiveUrl`. Restart required |
| `storage.history.archive-bodies` | `false` | Node-local, `archive` tier of an MPF chain only: seal each height's messages into the archive and strip old bodies from the ledger once every store holds a checked copy (see the body archive below). Needs `storage.history.stores`. Turning it off after a strip stops the start. Restart required |
| `state.mpf-node-cache.max-bytes` | 256 MiB, or an eighth of the JVM heap if that is less | Node-local, per chain: memory for committed MPF trie nodes kept across blocks, so state reads skip the store; each chain on the node has its own budget. An explicit value is used as given; `0` disables. Changes only speed, never a root, proof or read; in no digest. It holds committed trie nodes and sits below the block-scoped value caches of read-ahead and the parallel executor (`execution.parallel.*`), which it does not replace. `stateCommitment.mpfNodeCache` in the chain status shows the bound in effect (`maxBytes`), the heap it holds (`bytes`) and, since the store opened, node reads answered from it (`hits`), read from the store (`misses`), `hitRate`, and nodes dropped to stay in the bound (`evictions`); also as `yano_appchain_mpf_node_cache_*` metrics (§14.4). A low recent hit rate on a large state, with `bytes` near `maxBytes` and `evictions` rising, suggests raising the bound if heap allows |
| `observers.<id>.type` | — | L1 observer instance (§5.5): `address-deposit`, `metadata-label`, or a plugin provider id. Further `observers.<id>.*` keys are provider settings (e.g. `address`, `label`). Must be identical on all members; requires `l1.stability-depth > 0` |
| `observation.l1-network-genesis-id` | — | Required when any block or epoch observer is configured: 32-byte L1 network genesis identity as 64 lowercase hex characters. Use the SHA-256 of the exact Shelley genesis file and configure the same value on every member (§5.5) |
| `anchor.validity-slots` | `7200` | Anchor tx TTL = current L1 slot + this; a resubmitted anchor can never race a late-landing original |
| `anchor.fallback-fee-lovelace` | `300000` | Anchor tx fee when protocol parameters are unavailable; normally the fee is computed from the node's current params by tx size |
| `l1.stability-depth` | `0` | Depth of the stable L1 reference in app blocks (0 = off). When > 0, followers verify each proposal's L1 ref against their **own** L1 view (monotonic, hash-matched at depth; brief proposer lead is retried, a fabricated ref is rejected fail-closed) and the node refuses to start without an L1 event feed |
| `pool.max-messages` | `10000` | Pending-pool capacity; a full pool returns 429 on submit and drops (counted) inbound gossip (§4) |
| `message.enforce-sender-seq` | `false` | Consensus-visible sender-seq rule: followers reject blocks with stale/duplicate per-sender seqs (§4). Must match on all members |
| `pool.local-submit-limit-percent` | `75` | Node-local: share of `pool.max-messages` at which local submissions get 429; relayed copies may fill the rest (§4) |
| `message.resequence.max-attempts` | `3` | Node-local: how often this node signs one accepted message again after a later own message was finalized first; `0` disables and keeps message ids stable; at most `16` (§4) |
| `message.resequence.max-per-commit` | `256` | Node-local: own orphans re-sequenced per finalized block at most (at least 1); the rest wait for the next block (§4) |
| `effects.enabled` | `false` | Enable the effect system (§17). **Consensus-affecting — must match on all members**; also all `effects.*` caps and gate/commitment keys below |
| `effects.max-per-block` / `max-payload-bytes` / `max-expiry-blocks` / `result-window-blocks` | `256` / `16384` / `100000` / `100000` | Deterministic emission caps and result-incorporation window (§17.1); payload bytes are capped at 16 MiB—use payload-by-hash for larger bodies |
| `effects.default-gate` | `app-final` | `app-final` \| `l1-anchored` \| `zk-settled` — when emitted effects become executable (§17.4) |
| `effects.outcome-commitment` | `per-effect` | `per-effect` (O(1) proofs) \| `per-block` (trie growth O(effectful blocks); ZK-friendly) |
| `effects.strict-reserved-prefix` | `true` | Reject app writes to the `~fx/` trie prefix (consensus-affecting; active even when effects are off) |
| `effects.result.signers` | empty | Restrict who may attest `~fx/result` to these member keys (default: any member; §17.5) |
| `effects.executor.enabled` | `false` | This node RUNS effects (execution plane, §17.3). Node-local — not consensus. When explicitly enabled, invalid settings, missing executors or runtime initialization failure make startup fail; the node never silently drops this role |
| `effects.executor.types` / `tick-ms` / `max-parallel` / `max-attempts` / `backoff-initial-ms` / `backoff-max-ms` | ` ` / `2000` / `4` / `8` / `2000` / `300000` | Executor tuning (§17.3) |
| `effects.executor.identity` | generated node-local sidecar | Stable identity for this node's disposable execution progress. The generated file lives beside the checkpointed chain directory, so member-key rotation preserves work but restoring onto another executor resets/quarantines it. Set an explicit unique value when storage is relocated; never clone it across physical executors (§17.3) |
| `effects.external.enabled` | `false` | Expose the external-executor claim/report REST surface (§17.6) |
| `effects.executors.<scheme>.*` | — | Executor plugin config (built-in `webhook`; `cardano` via the plugin jar) — passed to the executor with the prefix stripped (§17.3) |
| `effects.retention.keep-blocks` | `100000` | Prune resolved effect records older than this behind the tip |
| `machines.approvals.on-approved-effect.enabled` (+ `type` / `gate` / `expiry-blocks`) | `false` | Emit one generic CHAIN-result effect after final approval (§17.3); also requires `machines.approvals.activations.on-approved-effect=<height>` |

The node-local tuning settings, where they go and when to change them are
collected in §7.1.

**Enabling.** Three states, checked in this order:

- An **explicit** `yano.app-chain.enabled: false` always wins: it suppresses
  the app chain entirely, including `chains[i]` auto-enable (operator kill
  switch). Leave the key **absent** unless you mean this.
- Any `chains[i].*` configuration present → the app chain **auto-enables**;
  no `enabled` key needed (section 8).
- Flat keys + `enabled: true` → one chain. This is the classic single-chain
  config and remains fully supported.

Extension settings are documented next to the capability they configure:
`chains[i].*` (§8), `webhooks` and `sinks.*` (§10), `api.auth.enabled` and
`api.keys` (§12), `retention.*` (§13), `effects.*` (§17).

App-chain state has its own node-local storage root:

```yaml
yano:
  app-chain:
    storage:
      path: appchain-chainstate  # default
```

An absolute value is used as-is. A relative value uses the process working
directory, like `yano.storage.path`. With the usual working directory and L1
state at `./chainstate`, the default produces `./appchain-chainstate`. Multi-node
launchers must assign a distinct app-chain storage path to every node.

Rebuildable app-chain read indexes use a third node-local root:

```yaml
yano:
  app-chain:
    indexer:
      storage:
        path: appchain-indexers  # default
```

Never restore this derived index root as part of either authoritative
chainstate. It can be deleted and rebuilt from finalized app-chain blocks.

Parallel block execution has node-wide settings (ADR-067 D11). They are not
per chain: every chain the node hosts shares one bounded thread pool.

```yaml
yano:
  app-chain:
    execution:
      parallel:
        threads: 0    # default: serial
        mode: off     # default: the block executor is off
        min-run: 64   # default
```

| Value | Effect |
|---|---|
| `0` (default) | Today's serial code. The MPF state flush applies a block's writes one key at a time, and nothing is read ahead. |
| `1` | The parallel code paths run on the block's own thread only. |
| `n > 1` | The MPF flush updates the state trie's 16 top-level subtrees on a pool of `n - 1` worker threads plus the block's own thread. While a block runs, the pool's workers also read ahead the state keys the state machine says it will read (the payments ledger names each intent's accounts, balances, grant and used marker), so the machine finds them in memory. A proposer with at least 64 candidates computes their topic and state-machine admission verdicts on the same pool before it selects them in order. Values above the host's processor count are capped at it. |

The setting is node-local. It is in no digest (consensus profile, settings,
capability manifest, genesis), it changes no state root, proof or block, and
members of one chain may use different values. Only the node's own speed
changes. It applies to the MPF state profile; other profiles ignore it.
Changing it needs a restart.

Sizing: the pool competes with the engine, gossip, consensus and RocksDB
threads, so give a node at most about half of its CPU share. ADR-067 suggests
`min(8, cores / 2)` for a host that runs one node. On a host shared by several
nodes, size by each node's share: three nodes on 32 vCPUs have about 10 cores
each, so `threads: 5` keeps a node inside its share. Roll a new value out to
a minority of members first, and use `threads: 0` to go back.

To watch it, each chain's `status` has a `parallelExecution` object
(`threads`, `batchFlushes`, `flushFallbacks`, `admissionPrePasses`,
`admissionReused`, `admissionPrePassFailures`, `workerTasks`,
`rejectedTasks`), and the node
exports the same values as `yano_appchain_parallel_threads`,
`yano_appchain_parallel_flush_total{outcome="batch"|"fallback"}`,
`yano_appchain_parallel_admission_total{outcome="prepass"|"reused"|"failure"}` and
`yano_appchain_parallel_pool_tasks_total{outcome="worker"|"rejected"}`. A
fallback means a batch failed and the block's writes were applied one key at a
time instead; the result is the same, but a fallback count that grows with
every block means the node gets no speed-up and should be investigated. An
admission `prepass` counts proposals that used the pre-pass, `reused` the
candidates whose pre-pass verdicts were used as computed, and `failure` the
candidates whose verdict threw in the pre-pass; the proposer then judged
those in order, as with `threads: 0`. For deterministic state-machine
admission the proposer selects exactly what `threads: 0` would; a transient
failure (a state read that fails once, say) during the pre-pass is retried in
order instead of aborting that proposal attempt.
`workerTasks` and `rejectedTasks` count the node-wide pool (a rejected task is
work the block's own thread kept because no worker was idle).

`mode` switches the parallel block executor (ADR-067 M2), which runs a block's
messages speculatively on the same pool and commits them in block order. Only
a state machine that opts in (`AppStateMachine.parallelExecution()`) is
affected; of the stock machines only the standalone payments ledger opts in
(below). `off` (the default) runs today's
code; `shadow` executes each block both ways, votes the serial result and
counts mismatches; `on` uses the executor. The executor needs `threads` of at
least 2: with fewer it would have no worker, so the node binds none and `on`
or `shadow` runs today's serial path, read-ahead included. With `on`, a failed parallel attempt is discarded and the block is
applied again serially, and a member whose parallel root differs from a block's
re-executes it serially and judges the block by the serial result. Whenever
the serial root differs from the parallel one, the node counts a divergence and
runs every later block serially until restart; a proposer whose parallel round
ends in a view change rechecks its block the same way.
`shadow` never trips: it only counts mismatches, since it already votes the
serial result. The trip is per node: one instance serves every chain the node
hosts, so a divergence on any chain sends them all to the serial path.
`min-run` is the shortest run of eligible messages the executor speculates;
shorter runs execute in order. Each run copies the block's pending writes when
it starts, so a very low `min-run` on blocks split into many short runs (for
example by barrier messages) costs near-quadratic time in the block's writes;
keep the default unless measurements say otherwise. Like `threads`, both settings are node-local,
in no digest, and need a restart; `mode: on` is never a default. The counters
are in each chain's `status`, under `parallelExecution.executor`
(`runs`, `speculativeCommits`, `reexecutions`, `aborts`, `serialRetries`,
`shadowMismatches`, `divergences`, `tripped`).

*As shipped in M2.* Where ADR-067 leaves a choice, the executor takes the
stricter reading:

1. A commit hook's `stateRoot()` is refused for the whole run, not only while
   workers are active, so whether a run aborts never depends on timing.
2. `shadow` counts mismatches and never trips (above).
3. A speculative execution that throws aborts the attempt only if nothing it
   read has changed since the run started; otherwise the task is executed
   again in order, and that execution decides (it commits, or its exception
   aborts the attempt).
4. Read-ahead covers only the tasks predicted to depend on an earlier task,
   and is done by the run's own workers after they finish speculating, through
   the frozen state; it ends with the run.
5. The frozen state is a copy of the block's pending writes taken when a run
   starts, not a layered map (hence the `min-run` note above).

A trip is per node, and a member whose parallel root differs from the serial
root counts a divergence even when the block is rejected anyway. A task's view
expires when the task returns, and a store read failure that a task absorbs
aborts the attempt; both fall back to the serial attempt.

*The payments ledger (ADR-067 M3).* A standalone `asset-payments` chain opts
in; a composite's payments component stays serial. With `mode: off` it runs
exactly as before. Under the executor each run of consecutive intents is one
executor run, and every other message of the ledger (L1 observations,
governance, issuer and KYC commands) is applied serially between runs, since
it writes what every intent reads. An intent's decision runs as a task and its
merge, in block order, commits its writes, records the intent in the block's
replay window (ADR-071 D6) and emits its receipt; the serial path runs the same
steps, so the bytes are the same either way. The window closes once per block,
after every message. Only the window's bucket and meta keys are commit-only;
its markers are ordinary keys that tasks read. The
ledger's node-local diagnostics (`operationalStatus`) count only the attempt
the node keeps: an attempt that aborts, and the parallel attempt of `shadow`,
are not counted, and their WARN lines are not logged.

The opt-in reaches the engine through the plugin facade, and the executor's
tasks run inside the plugin's callback scope and class loader on its workers.

Measured on one 16-core host (blocks of 1,000 owner-signed transfers;
`AssetPaymentsExecutorBenchmark` and `AssetPaymentsExecutorStoreBenchmark` in
the ledger's tests). On the in-memory harness, `mode: on` at 4 or 8 threads cut
the applying thread's CPU per payment by about a quarter with distinct senders
and recipients and by about a tenth with 40% of the payments to one merchant.
Through the MPF store, with the signatures already verified (µs per payment,
medians of 5 to 7 samples, applying-thread CPU in brackets):

| Load | threads | `off` | `on` |
|---|---|---|---|
| distinct senders | 4 | 75.3 (66.0) | 77.8 (46.6) |
| distinct senders | 8 | 60.2 (50.5) | 54.6 (35.9) |
| 40% to one merchant | 4 | 70.2 (61.3) | 70.1 (48.3) |
| 40% to one merchant | 8 | 57.5 (49.5) | 51.3 (38.5) |
| every payment to one merchant | 4 | 59.4 (51.8) | 60.9 (49.5) |
| every payment to one merchant | 8 | 52.4 (44.8) | 48.9 (40.7) |

At 1 thread the node binds no executor (above), so `on` runs the serial path.
Under the executor the ledger skips its read-ahead and its tasks predict no
keys; the remaining wall time is bound by cold MPF trie reads on the workers.
Each sample is the difference of three timed passes, so one slow pass (a GC
pause or a RocksDB compaction) moves it by more than 100 µs either way (one
4-thread sample read 153.7, others below zero); the medians above are
unaffected, and the 4-thread `on` samples stayed within 74.9 to 79.6. Keep
`mode: off` unless your own measurement shows a gain.

Current v1 `effects.*` consensus settings—including `result.signers`, caps,
commitment mode and root/record algorithms—are immutable after chain launch.
Machine activation is implemented, but framework-level effect-setting epochs
from ADR-010.1 D5 are still pending; changing these values on an existing
history can make replay diverge.

Storage: each app ledger is a separate RocksDB at
`<resolved yano.app-chain.storage.path>/<chain-id>/` — blocks, state trie,
indexes and anchor markers commit atomically and are independent of the L1
chain state.
Back it up like any RocksDB directory (node stopped), or use snapshots (§14).
The app chain is append-only after finality; there is no rollback path.

Events (for `@DomainEventListener` plugins): `AppMessageReceivedEvent`,
`AppBlockFinalizedEvent`, `AppChainAnchoredEvent`, `AppChainStalledEvent`.

### 7.1 Node-local tuning

These settings change only this node's speed and memory. None of them is in
the genesis id or any digest, none changes a block, a state root or a proof,
and members of one chain may use different values. Each needs a restart.
`./yano.sh appchain config explain <key>` shows the scope, default and range
of any key.

**Where they go.** On a node made with `yano.sh appchain join`, put them in
the node directory's `config/local.yaml`, which wins over the generated
`config/node.yaml`. A setting given in the draft with `--setting` is routed by
`seal` into every node's `config/node.yaml` as that node's starting value;
`config/local.yaml` overrides it on one node. Per-chain keys sit under that
chain's item of `yano.app-chain.chains`, in the order of
`apps/chain-indexes.json`. Whole-node keys sit directly under
`yano.app-chain`. Nest every part of a key; a dotted YAML key such as
`pool.max-messages:` is not read.

```yaml
# config/local.yaml
yano:
  app-chain:
    execution:            # whole node: every chain on this node
      parallel:
        threads: 4
    chains:
      - block:            # the first chain in apps/chain-indexes.json
          min-interval-ms: 0
          proposer-max-messages: 3000
        state:
          mpf-node-cache:
            max-bytes: 536870912
```

| Key | Applies to | Default | When to change it |
|---|---|---|---|
| `block.propose-on-commit` | chain | `true` | Leave it on. `false` proposes on the `block.interval-ms` tick only, so at most one block per tick |
| `block.min-interval-ms` | chain | `block.interval-ms` | `0` lets the leader propose the next block as soon as one commits while messages wait. Lowers latency under sustained load; the default keeps about one block per interval when load is light |
| `block.proposer-max-messages` | chain | unset: no cap below `block.max-messages` | On a LAN under overload, a cap such as 2,000–3,000 keeps block cycles short and latency smooth. Leave it unset on a WAN, where larger blocks spread each round trip over more messages |
| `block.compact.gossip-wait-percent` | chain | `25` | How long a member rebuilding a compact proposal waits for missing bodies before it sends `~consensus/need-full`, in percent of the round timeout (0–100). Watch `sequencer.compactProposals`: `needFullSent` against `bodiesArrivedDuringWait` |
| `state.mpf-node-cache.max-bytes` | chain | 256 MiB, or an eighth of the heap if less | Raise it on a large state when the recent hit rate is low, `bytes` is near `maxBytes` and evictions rise. It is heap: raise `-Xmx` with it. `0` disables it |
| `pool.max-messages` | chain | `10000` | The pending pool. Raise it with the heap if bursts get 429 while blocks still have room |
| `pool.local-submit-limit-percent` | chain | `75` | The share of the pool at which local submissions get 429; relayed copies may fill the rest |
| `message.resequence.max-attempts` / `max-per-commit` | chain | `3` / `256` | `max-attempts: 0` keeps message ids stable (no re-signing of orphans, §4) |
| `execution.parallel.threads` / `mode` / `min-run` | whole node | `0` / `off` / `64` | Optional and off by default (above). Give the pool at most about half of the node's CPU share; run `mode: shadow` before `on` |

**Watching the node cache.** Each chain's `status` has
`stateCommitment.mpfNodeCache` with `maxBytes` (the bound in effect),
`bytes`, `hits`, `misses`, `hitRate` and `evictions`. The same values are the
`yano_appchain_mpf_node_cache_hits_total`, `_misses_total`, `_evictions_total`,
`_bytes` and `_max_bytes` metrics at `/q/metrics` (§14.4).

**Heap.** `yano.sh appchain start` sets no `-Xmx`, so the JVM's default
applies (on HotSpot, a quarter of the machine's memory). Set it explicitly:
`JAVA_OPTS=-Xmx2g ./yano.sh appchain start`. A node run by its systemd unit
takes it from the unit's environment, for example
`Environment=JAVA_OPTS=-Xmx2g` added with `systemctl edit`. The reference
measurements in the [sizing guide](appchain/deployment/sizing.md) use a 2 GB
heap.

`block.interval-ms`, `block.max-messages` and `block.max-bytes` are sealed
consensus settings, not tuning: every member runs the sealed values.

---

## 8. Multiple chains per node

One Yano node can host several independent app chains — each with its own
ledger, state machine, member set, sequencer and anchor policy — sharing the
node's networking and L1 view. Configuration is the same set of keys, indexed:

```yaml
yano:
  app-chain:
    chains[0]:
      chain-id: "orders-chain"
      signing-key: "<seed hex>"
      members: "<pubA>,<pubB>"
      peers: "nodeB.example.com:13337"
      sequencer:
        proposer: "<pubA>"
      threshold: 2
      anchor:
        enabled: true
        signing-key: "<anchor seed hex>"
    chains[1]:
      chain-id: "audit-chain"
      state-machine: kv-registry
      signing-key: "<seed hex>"
      members: "<pubA>,<pubB>"
      peers: "nodeB.example.com:13337"
      sequencer:
        proposer: "<pubA>"
      threshold: 2
```

- Every per-chain key uses the same suffixes as the flat config — including
  `anchor.*`, `webhooks`, `retention.*` and `sinks.*`. Anchor only
  the chains that need L1 evidence.
- Chains are indexed from 0; `chain-id` is required per entry. Presence of
  any `chains[i]` config auto-enables the app chain (section 7).
- REST: `GET /app-chain/chains` lists hosted chains; address one with
  `/app-chain/chains/{chainId}/...`. The chain-less paths keep working when
  exactly one chain is configured; with several they return `400`.
- Each chain stores its ledger under
  `<resolved yano.app-chain.storage.path>/<chain-id>/`.

---

## 9. Standard-library state machines

`yano-x-stdlib` ships in the default distribution and is inert until a
machine is selected by id — `yano.app-chain.state-machine` (or per chain,
`chains[i].state-machine`). CBOR command formats and client-side command
encoders are documented on the classes in `state-machines/stdlib` and,
field by field, in the
[consensus & internals guide §10](core-host.md). All
machines keep the framework guarantees: deterministic apply, provable state
keys, anchorable roots. All members of a chain must run the same machine id.

**`ordered-log`** (default) — the tamper-evident ordered log of opaque blobs
described in section 1. No configuration needed.

**`kv-registry`** — a replicated registry with **per-key ownership**: the
first writer of a key becomes its owner (owner = the authenticated envelope
sender), and only the owner may update or delete it. Every entry is a provable
`[owner, value]` pair. Use for token registries, DID documents, allow-lists,
shared configuration.

```yaml
yano.app-chain.state-machine: kv-registry
# Optional structural check on PUT values (raw | cbor | utf8, default raw).
# A non-conforming PUT is rejected at admission and is a deterministic no-op
# in apply on every member.
yano.app-chain.machines.kv-registry.value-format: cbor
```

**`approvals`** — k-of-n approval workflows: `propose` / `approve` / `reject`
commands, deduplicated approvers, a single reject closes an item, deadlines
derived from the deterministic block timestamp. The full decision trail per
item is provable. Use for release gates, payment authorization, cross-org
sign-off.

```yaml
yano.app-chain.state-machine: approvals
```

Use `approvals` when app-chain member keys are intentionally the business
approvers. Do not treat a REST API key or relay member as an employee/auditor
identity. For governed organizations, actor-key revisions, roles,
organization-distinct clauses, portable signatures, and the stock evidence
flow, select the separate `role-evidence` preset for a new chain and follow
[the domain-role guide](APP_CHAIN_DOMAIN_ROLES.md). Existing chains require an
ADR-015 governed profile activation rather than a local YAML switch.

**`balances`** — account balances with `mint` / `transfer` commands: a member
spends only its own account, non-negativity is enforced deterministically in
apply (an overdraft is a no-op on every node), and every balance is a provable
state key. Use for netting, loyalty points, internal credits.

```yaml
yano.app-chain.state-machine: balances
# Optional: restrict minting to one member (32-byte hex Ed25519 key).
# Unset = any member may mint (open mode) — set this for production chains.
yano.app-chain.machines.balances.minter: aa11...
```

Machine settings live under `yano.app-chain.machines.<machine-id>.*` (per
chain: `chains[i].machines.<machine-id>.*`) and must be identical on every
member — they are part of the deterministic apply logic, like the machine id
itself.

**`doc-trail`** — append-only per-entity event trails keyed by an external id
(`productId`, `caseId`, ...): each entry advances a chained head
`blake2b(prevHead ‖ entryHash ‖ author)`, so one proof of the head verifies
the whole ordered trail against the anchored root (a `computeHead` verifier is
provided). Use for DPP/supply-chain trails, case management, evidence chains.

```yaml
yano.app-chain.state-machine: doc-trail
```

Each machine also doubles as a reference implementation for custom ones
(section 6).

---

## 10. Consuming finalized messages (SSE, webhooks, Kafka)

Polling `GET /messages` works, but finalized messages are also pushed.

**SSE** — `GET /app-chain/stream?fromHeight=&topic=` streams finalized
messages: it replays history from `fromHeight` (default: live-only from the
current tip), then follows new blocks. Events are named `app-message` with id
`height:index` (usable as `Last-Event-ID` for resumption); `heartbeat` events
keep idle connections alive; `topic` filters server-side.

```bash
curl -N "http://node:8080/api/v1/app-chain/stream?fromHeight=1&topic=orders"
```

**Webhooks** — `yano.app-chain.webhooks=https://...` (comma-separated; also
per chain). Finalized blocks are POSTed as JSON in height order, at-least-once,
with a persisted per-sink cursor — a restart resumes where delivery left off,
and a failing sink halts and retries rather than skipping blocks. Requests
carry `X-App-Chain-Id` / `X-App-Chain-Height` headers; delivery progress and
the last error appear in `/status` under `sinks`.

**Kafka** — for a JVM node, run `./gradlew :connectors:kafka:shadowJar` and copy the resulting
`yano-x-kafka-<version>-bundle.jar` into
`yano.plugins.directory`. Yano X does not publish a native Kafka connector.

```yaml
yano.app-chain.sinks.kafka.bootstrap-servers: broker:9092
yano.app-chain.sinks.kafka.topic: my-appchain-blocks
yano.app-chain.sinks.kafka.security-profile: tls
yano.app-chain.sinks.kafka.tls.truststore-path: /run/secrets/kafka-trust.p12
yano.app-chain.sinks.kafka.tls.truststore-password: ${KAFKA_TRUSTSTORE_PASSWORD}
yano.app-chain.sinks.kafka.tls.truststore-type: PKCS12
```

Blocks are produced as JSON keyed by stable chain id (partition-stable even
for a multi-partition topic) with
synchronous acks, under the same ordered, at-least-once cursor semantics as
webhooks. The same bundle also contributes the independently configured
`kafka.publish` effect executor described in §17. Configuring the sink does
not activate that executor, and the two contributions own separate producers
and shutdown lifecycles. The sink requires an explicit `local-demo`, `tls`,
`mtls`, or `sasl-tls` profile and shares the executor's strict security fields.
`local-demo` is accepted only for exact localhost or canonical private numeric
bootstrap addresses; remote plaintext and partial sink configuration fail
startup.

**Custom sinks** — implement the `FinalizedStreamSink` SPI; ordering, cursor
persistence and at-least-once redelivery come from the framework
(`yano.app-chain.sinks.<scheme>.*` config is passed through to your sink).
In-process consumers can instead subscribe to `AppBlockFinalizedEvent`
(section 7) or `AppChainGateway.subscribeFinalized`.

Sinks *observe* finalized state. To *act on the outside world* from a finalized
transition (submit a payment, call an API) with a result recorded back
on-chain, use **effects** (section 17) — the outbound counterpart to sinks.

---

## 11. Typed messages (codec)

The framework stays blob-first — codecs live strictly at the edges, so wire
format, proofs and anchoring never depend on your object model.

Client side (`yano-x-client`):

```java
record Order(String id, long qty) {}
CborCodec<Order> codec = CborCodec.of(Order.class);
client.submitTyped("orders", new Order("o-1", 5), codec::encode);
client.subscribeTyped(-1, "orders", codec::decode, (order, msg) -> handle(order));
```

Submission acceptance is not application success. The host checks application
admission against a coherent next-candidate height/state before pooling local
messages. A rejection returns HTTP 400 with a bounded symbolic `code` rather
than an accepted message ID; the SDK raises an exception containing that code.
Correct the command before resubmitting. Pool backpressure remains HTTP 429.

After HTTP 202, wait for finalization and inspect the application's outcome.
For declarative composites, a rejected cascade has an authenticated binding
receipt and no committed business changes. Retrying that outcome requires a
fresh signed message ID and corrected preconditions; replaying its original ID
does not execute it again. See [binding submission and retry](appchain/DECLARATIVE_BINDINGS.md#submission-validity-and-retry).

Node side (custom state machines): extend `TypedAppStateMachine<T>` with a
`MessageCodec<T>` — default `JacksonCborCodec`, in framework/api — and implement
typed validate/apply instead of parsing bytes yourself. The client `CborCodec`
and the node `JacksonCborCodec` are wire-compatible.

---

## 12. Security (API-key auth, encrypted bodies, external signers/KMS)

**API-key auth** has two modes. Configuring an unscoped full key protects and
enables privileged admin/effect/plugin operations while reads and submissions
remain public. Enabling broad auth additionally protects the whole
`/app-chain/*` REST surface:

```yaml
yano:
  app-chain:
    api:
      # Full-access key plus a topic-scoped submit key:
      keys: "opsKey123,partnerKey456=orders|invoices"
      # Optional: omit this block to leave READ/SUBMIT public.
      auth:
        enabled: true
```

With broad auth enabled, all requests require the `X-API-Key` header. A key
entry of the form `key=topicA|topicB` restricts *submissions* to the listed
topics; reads stay unrestricted per key. This is the only built-in REST auth today — for
mTLS/OIDC put the API behind your standard gateway/reverse-proxy.

**Encrypted bodies** — client-side envelope encryption with a group key; the
chain carries ciphertext only (ordering, proofs and anchors all work over it),
and per-topic keys give need-to-know inside one chain. AES-256-GCM with the
topic as associated data; `GroupCipher` (client SDK) and `BodyCipher`
(framework/api, for state machines) share the wire format:

```java
byte[] key = Hex.decode(groupKeyHex);
client.submit("settlement", GroupCipher.encrypt(key, "settlement", plaintext));
byte[] plain = GroupCipher.decrypt(key, "settlement", message.body());
```

**External signers / KMS** — `yano.app-chain.signing-key` accepts a
`scheme:reference` value (e.g. `kms:...`) that routes signing to a
`SignerProviderFactory` plugin, so the member key never sits in a config file;
a bare hex seed keeps the default in-config signer. The SPI is sign-only (no
key export). No KMS/HSM/Vault plugins ship in the distribution yet — the SPI
is the supported integration point.

---

## 13. Compliance (audit/evidence export, retention & pruning)

**Evidence export** — one call produces portable verification material for any
finalized message:

```bash
curl localhost:8080/api/v1/app-chain/chains/<chainId>/evidence/<messageIdHex> \
  > evidence.json
```

The bundle carries the containing block(s), its claimed member set/threshold,
and the L1 anchor reference. An auditor supplies an independently trusted
`EvidenceVerifier.TrustContext`; block hashes and messages-roots are
recomputed, certificates are checked at that pinned m-of-n threshold,
message-id inclusion is confirmed, and the hash chain is linked to the claimed
anchor block. The auditor separately verifies the exact Cardano transaction
output and inline datum. A message newer than the last confirmed anchor yields
a finality-only bundle (`anchor: null`) until the next anchor.

**Storage tiers, retention & pruning** (ADR-071 D9) — data minimization with
proofs preserved. Each node picks a tier; it is node-local and never part of the
chain identity:

```yaml
yano.app-chain.storage.tier: prune-proofs  # archive (default) | prune-proofs | prune-history
yano.app-chain.storage.archive-peers: http://archive-1:7070
yano.app-chain.retention.keep-blocks: 10000
yano.app-chain.state.proof-pruning.retain-heights: 10000  # default 2000 in archive
```

| Tier | Trie versions | Block bodies | Message ids | Outcome records and lookup index |
|---|---|---|---|---|
| `archive` | window plus anchored versions | all | all | all |
| `prune-proofs` | window plus anchored versions | all | all | all |
| `prune-history` | window plus anchored versions | window | window | window |

`archive` is the default. It bounds the trie history like `prune-proofs`
(default window 2,000 heights) and keeps every block, so it answers for any
message or outcome and serves catching-up peers from genesis. In place of the
older trie versions it records each committed block's application state writes
(its write record) into a durable, bounded queue for the state history archive
(ADR-076). `prune-proofs` keeps the same blocks with a 10,000-height default
window and no write records. `prune-history` also bounds the block history; it
serves catch-up only above its history window, so name an archive in
`storage.archive-peers` on such a node (without one it reports a status
warning). Keep `archive` on the nodes that run epoch observers (which require
it), serve as replay sources or must keep the full block history.

Write-record capture never stops the chain: a height it cannot capture becomes
a gap, with a skip note, in the status. A height is skipped when its record is
larger than `storage.history.max-record-mb` (default 64), when the queued bytes
would exceed `storage.history.queue-max-mb` (default 16,384), or when the ledger
volume's free space, sampled once a second, is below
`storage.history.min-free-mb` (default 4,096) plus the record's size, or the
sample is stale. Capture resumes once the queue is below half its bound and
free space is above the threshold plus 25 %. The settings are node-local and
need a restart. On a `classic-jmt` chain, `archive` keeps every trie version and
captures nothing; the status says so.

A sealer thread moves the queue into the archive directory
(`storage.history.dir`, default `<ledger path>-history`). Once the oldest
queued range holds `segment-heights` heights (default 10,000), `segment-max-mb`
of records (default 512) or has waited `segment-max-seconds` (default 900), it
is written as an immutable segment, `segments/<from>-<to>-<id>/`: each height's
write record and block row as canonical CBOR, in ZSTD chunks of at most 16 MiB
uncompressed (`changes-<n>.zst`, `blocks-<n>.zst`; a record larger than that is
a chunk of its own), and a `manifest.json` with the chain identity, the range,
the state roots before and after it, each height's digest and, for each chunk,
its heights, its uncompressed size and SHA-256 (its identity) and its stored
size and SHA-256. Each chunk is decoded and checked against its identity before
the segment is renamed in, and the range leaves the queue only after the
segment is durable under its final name. A segment never spans a gap. Sealing
runs on its own thread, in pure Java with one chunk in memory at a time, and
never delays a commit; if it fails, the status reports it and it retries.
Stopping the runtime cancels a seal in progress and
waits for the sealer thread to end before the ledger closes; a sealer blocked in
I/O, for example on a hung archive volume, holds the stop and logs a warning
every 10 seconds until it returns. Before sealing, every segment must belong to this chain and the newest
segment's state root must equal this ledger's header root at its height, at or
below the tip; otherwise the archive is `FAILED`, nothing is sealed, and capture
continues into the bounded queue. A height that is neither queued nor in a
segment whose files are present at their manifest sizes is a gap.

A folder thread folds snapshots of the whole state from sealed segments, never
from the queue. At every multiple of `snapshot-every-heights` (default 100,000)
it builds the snapshot of that height from the newest usable snapshot below it
(or from the empty state, when the archive starts at height 1) and the sealed
rows in between: the last write of each key wins, deletes remove the key, and
the entries are written ordered by key, as `snapshots/<height>-<id>/` with
ZSTD chunks of CBOR `[key, value]` entries (`part-<n>.zst`) and a
`manifest.json` (chain identity, height, the header root as a hint, the base
snapshot, each part's rows, sizes and SHA-256s). The per-block entries
(`~yano/finalized-block-messages/v1/block/<height>`, one per height, never
changed once written) are not copied into each snapshot: a fold writes only
its own interval's entries as shared, append-only parts,
`entries/<from>-<to>-<sha>.zst`, and the manifest lists every part from
height 1 by path, heights, rows, sizes and SHA-256s, the earlier ones by
reference. A snapshot's own bytes therefore stay near the size of the live
state however old the chain is. Every height's write record must hold exactly
one put of its own per-block entry; a fold, `verify` or `import` that reads
one that does not refuses that height. The folder never deletes a local entry
part. One that a snapshot references and that is missing or has the wrong
size holds the next fold (`entryPartMissing` in the status, `DEGRADED`)
until the folder rewrites it from local segments or `import` restores it. A
part damaged without a change of size is not rewritten by the node: a `verify`
that meets it refuses the snapshots referencing it and names the part, without
marking them bad, and `import` restores it. An archive written before entry parts (snapshot
manifest version 1) is refused with `FAILED`, naming the snapshot: start
from a fresh archive directory and store prefix. An archive
that does not start at height 1 folds nothing until a snapshot at or below its
start is imported; the status says so (`foldWaiting`). The folder runs below
normal priority with one chunk in memory per stream, never delays a commit, reports a
failure as `DEGRADED` (`foldFailure`) and retries; a fold the runtime stops is
redone after the restart. A fold writes a scratch delta and a whole snapshot on
the archive volume: it starts only with `min-free-mb` free there, and one in
progress is abandoned, its files deleted, when the free space falls below it.
It keeps the newest `snapshot-keep` snapshots not marked bad (default 2), the
newest verified snapshot and the base it was folded from, and, when the
segments do not reach back to height 1, the oldest good snapshot, from which
the archive's history starts. Other snapshots are deleted, including folded
ones marked bad. `storage.history` reports `newestSnapshotHeight`,
`newestSnapshotVerified`, `snapshots`, `folds` and the last fold's time,
entries and bytes, `lastFoldEntryParts` and `lastFoldEntryPartBytes` (the
entry parts it wrote), `newestSnapshotEntryParts` and
`newestSnapshotEntryPartBytes` (the parts the newest snapshot references),
and `entryPartsRestored`.

A historical query replays up to `snapshot-every-heights` heights above its
base snapshot. With a large live state (millions of keys) an operator may lower
it, for example to 10,000, to shorten that part of a cold query, at the cost of
more folds and snapshots; building the base snapshot into a trie takes time in
proportion to the live state either way. The measurements are in
`adr/benchmarks/076-m2/T4.md`.

`yano.sh appchain history` answers historical state from such an archive, in a
process of its own, for any height the archive holds. It runs from the Yano X
JVM distribution, whose `yano.jar` carries RocksDB:

```bash
./yano.sh appchain history prove  --archive <dir> --chain <chain-id> --trust http://127.0.0.1:<port> \
    --height 120 --key-text acct/42          # or --key <hex>; state prints the value only
./yano.sh appchain history verify --archive <dir> --chain <chain-id> --trust http://127.0.0.1:<port> \
    --from 200001        # one above the newest verified snapshot; advance only after a run that exited 0
./yano.sh appchain history block  --archive <dir> --chain <chain-id> --trust http://127.0.0.1:<port> \
    --height 120         # archived messages, with storage.history.archive-bodies
./yano.sh appchain history serve  --archive <dir> --chain <chain-id> --trust http://127.0.0.1:<port> --port 7690
```

`--trust` names your own node: the chain identity and the state root of every
height come from its block routes, never from the archive. For height `H` the
tool takes the newest snapshot at or below `H`, builds it into a disk-backed
MPF trie in a scratch RocksDB (kept for reuse, `--bases`, default 2), applies
the net change of the heights above it, and answers only when the rebuilt
root equals the trusted root of `H`; the proof is the MPF proof a node keeping
that trie version serves, byte for byte. Otherwise it refuses and names the
height (exit 1); a committed height not yet sealed exits 3. A snapshot that
does not rebuild its height's root is passed over for an older one. When the
node serves no root for a height it needs (while it restarts, or after a
restore without that block), the command stops (exit 1) and concludes nothing:
no snapshot is passed over or marked. A height whose rows hold more than
`--max-record-mb` (default 64, the node's `storage.history.max-record-mb`) is
refused.

`verify` checks every height and every snapshot in range (`--from`, `--to`),
writes `markers/verified/` for the segments and snapshots that passed (removing
an earlier `bad` marker) and `markers/bad/` for snapshots that did not; the
folder never folds from a bad snapshot. A snapshot refused because an entry
part it references is missing or damaged is not marked bad: its `verified`
marker is removed, the part is named and the run exits 1; restore the part
(`import`, below) and run `verify` again. Every segment in range has each of
its files checked against its manifest by size and SHA-256, also one another
segment covers. A segment whose file is missing, of another size, unreadable
or different is named and the run exits 1; move it out of the archive and
import it again if nothing else covers its heights. A store is written files
first, manifest last: a store segment whose manifest is not listed yet is
reported as ignored (its upload may still be in progress), and one whose
manifest is listed but a file is missing or of another size is refused like a
local one. A segment removed while the run is in progress (local retention,
for example) is reported, not refused. It stops at the first height that
fails and checks no segment that starts at or above it.
By default it replays from height 1, which takes longer as the chain
grows: for scheduled runs pass `--from` one above the last height the last
passing run checked (it prints `Checked heights <from>..<to>`), so each run
replays from the snapshot below and checks what is new. Advance a scheduled
`--from` only after a run that exited 0; after a failure, run the same range
again. The production guide has a systemd timer and a cron recipe. It exits 1 when nothing was checked, or
less than an explicit `--to` asked for. An archive that does not start at
height 1 cannot be verified until it holds a snapshot at or below its start.

**The proof package.** `prove` prints the full ADR-071 Q-A package, which a
verifier checks without trusting the archive or the tool:

- `trustedRoot`: a root at a height A at or above H. By default it is the
  certified header of your node's tip (`source: certified-header`, with its
  `block` and `finalityCertificate`). With `--anchor <height>` or
  `--anchor latest` it is an L1 anchor your node confirmed
  (`source: l1-anchor`, with the anchor's `mode`, `blockHash`,
  `transactionHash` and `l1Slot`): check that Cardano transaction and its
  anchor datum yourself before trusting the root. The anchor must be at or
  above H and its root must equal your node's header root at its height;
  otherwise the command refuses. A height with no confirmed anchor is refused
  with `No anchor` (the node keeps its last 256 confirmed anchors).
- `nextEntry`: when A is above H, the MPF proof of the per-block entry
  `entry(H+1)` under `trustedRoot.stateRoot`, its CBOR value and its
  `parentStateRoot`, which is the state root of H. It comes from your node at
  height A (`provenBy: node`) or, when A is outside the node's trie-version
  window, from a second rebuild at A from the archive (`provenBy: archive`);
  both give the same bytes. When A equals H there is no `nextEntry`: the
  trusted root is the state root of H.
- `stateRoot`, `key`, `presence`, `valueHex` and `proofWireHex`: the key's MPF
  proof under the state root of H.

The tool checks the package as a verifier would before printing it: the entry
proof with the release-matched verifier against the trusted root, and the
entry's `parentStateRoot` against the root it rebuilt for H. On Cardano,
`HistoricalStateOnChainVerifier` checks the same chain against an anchor
reference input (see the proof lab). `state` and `serve` answer with the state
proof alone.

**Object stores.** With `storage.history.stores` the node uploads each sealed
segment and snapshot to every store named, under
`v1/<namespace>/history/segments/<from>-<to>-<id>/`,
`…/entries/<from>-<to>-<sha>.zst` and `…/snapshots/<height>-<id>/`
(`<namespace>` is `storeNamespace` in the status), files first and the manifest
last, one object at a time on a thread of its own. Each entry part goes to
each store once, before any snapshot manifest that references it; it is put
again only when the store's listing no longer shows it at its size, and a
snapshot counts as held by a store only while every part it references is
listed there. A store prefix holding a snapshot manifest of version 1 is
refused: give the archive a fresh prefix. Each file is verified (the store's SHA-256, or a read-back) before
`markers/uploaded/<alias>/` records it; an object already in the store with the
same bytes counts as uploaded. A store that fails is retried with backoff and
the archive shows `DEGRADED`; commits, sealing and serving go on. A local file
that does not match its manifest is skipped and reported, and the others are
still uploaded. Each store is listed again every 10 minutes. Once every store
holds a segment, `local-retention` lets the node delete it locally, but only
when a snapshot at or above it is verified (the node never verifies its own
archive, so run `verify` on a schedule; see the production guide), and only
after every store's copy, read back immediately before the delete, matches the
local one by size and SHA-256; otherwise the local copy stays and the status
shows `storeCheckFailure`. A height whose only copy is in a store stays
covered. If a verified snapshot is later marked bad and its segments are no
longer local, copy those segments (or a good copy of the snapshot) back from
the store under the same names so the folder can refold it.

The tool reads from a store as well, or from a store alone after the local
copies are gone. The store takes the fields of the node's
`state-publication-stores.<type>.targets.<alias>.*` settings:

```bash
./yano.sh appchain history verify --store s3 --store-setting endpoint=https://s3.example.org \
    --store-setting bucket=yano-archive --store-setting access-key-file=/etc/yano/s3-access \
    --store-setting secret-key-file=/etc/yano/s3-secret \
    --chain <chain-id> --trust http://127.0.0.1:<port> --from 200001
./yano.sh appchain history prove --store-dir /mnt/archive-copy --archive <dir> \
    --chain <chain-id> --trust http://127.0.0.1:<port> --height 120 --key-text acct/42
```

`--namespace` defaults to `storeNamespace` from the trusted node's status. With
`--archive` as well, the directory is read first and the store fills in what it
lacks; markers are written to the directory. Without it, markers are kept for
the run only; that is also how to bypass a damaged local archive: read from
the store alone. Files fetched from the store go to `--work` and are deleted on
exit; `--cache-mb` (default 4096) bounds them. The same trust rules apply: the
store is never trusted, every answer is checked against your node's roots.

`serve` answers
`GET /api/v1/app-chain/chains/<chain-id>/state/proof/<keyHex>?height=<h>` with
the state proof fields of the node's route for that height (`key`,
`committedHeight`, `presence`, `valueHex` when present, `stateRoot`,
`proofWireHex`), each checked against the node's root. It does not return the
height's certified header (its block and finality certificate): take that from
a node. One rebuild runs at a time; others get `503 BUSY` with `Retry-After`
(`409 REFUSED`, `503 PENDING`, `404 NOT_ARCHIVED` as above). It binds to
`127.0.0.1` unless `--bind` says otherwise; put a proxy or rate limit in front
of a public one. Set `storage.history.public-url` on the node to point clients
at it. A query holds one chunk in memory at a time; scratch space
goes to a directory of the tool's own under `--work` (default the system
temporary directory), deleted on exit, also when the tool is stopped. A
directory left by a killed run is deleted by the next run on the same host;
keep `--work` on a local disk, not shared between hosts or containers.

**Body archive (`storage.history.archive-bodies`).** On an `archive` node of
an MPF chain, `storage.history.archive-bodies=true` adds a body part to every
sealed segment: each height's messages exactly as its block carries them, in
`bodies-<n>.zst` chunks that the manifest lists and checksums like the others.
The node then strips old message bodies from its ledger, as `prune-history`
does with bodies: message ids, outcome records, indexes and each message's
stub (id, chain id, topic, sender, sequence, expiry, auth scheme) stay. It
strips a height only when the archive holds a checked copy of it:

- Every height from the body cursor up to it is in a sealed segment with a
  body part that this node has, in this run, checked against the manifest and
  found equal record by record to its own blocks, and that every store in
  `storage.history.stores` (at least one) holds and returned with matching
  checksums when the segment came within reach of the strip. A segment with no
  local copy (one sealed by the node a checkpoint came from) is fetched whole
  from a store first. The highest such height is `archivedThrough`. It is
  recomputed on every coverage pass (every minute), goes down when a store
  loses an object, and is ignored once older than two passes. Nothing about it
  is persisted.
- The strip horizon is the lowest of: the newest anchor still confirmed on L1
  less `retention.keep-blocks` (no confirmed anchor: nothing is stripped), each
  sink's delivered height, the cutover hold, and `archivedThrough`. The
  retention tick (every 30 s) strips contiguously from the body cursor, at most
  1,000 blocks or about 250 ms per tick; after a restart it resumes from the
  cursor.
- A local segment with heights above the body cursor is never deleted,
  whatever `local-retention` allows.
- Without a store the archive starts `DEGRADED` and nothing is stripped.

The trade-offs:

- After a strip, the bodies below the body cursor exist only in the history
  stores (and in local segments that `local-retention` keeps). Protect the
  stores as you would a backup. At 250 million payments a month each store
  grows by about 1.58 TB a year (bodies about 0.95 TB, write records about
  0.63 TB), while the node's RocksDB grows by about 0.78 TB a year
  (`adr/benchmarks/076-m5/T19.md`).
- The node answers a message below the body cursor with `410 PRUNED` (with
  `archiveUrl` when `storage.history.public-url` is set) and serves no
  catch-up for a range starting at or below the cursor. Until read-back from
  the archive exists (planned), a node replaying from genesis past the
  cursor, and a replay archive node, need a peer that keeps every body: name
  such nodes in `storage.archive-peers`; one plain `archive` or `prune-proofs`
  node per chain is recommended. Without one the status warns.

`storage.history` in the status adds `archiveBodies`, `bodyCursor`,
`archivedThrough` with `archivedThroughAtMs`, `bodiesArchivedFrom` (and
`bodiesNotArchived` when heights below it were stripped before any body part
held them), `bodySegmentsChecked`, `bodySegmentsStoreChecked`,
`bodySegmentsFetched`, `bodySegmentsRefused`, `bodyLastError`, and
`stripHeld` with `stripHeldBy` naming what holds the strip (no anchor, a sink,
a store not yet checked, a gap, a segment without a body part, a check that
failed, a stale value). Metrics: `yano_appchain_storage_history_bodies_cursor`,
`_bodies_archived_through`, `_bodies_strip_held` and
`_bodies_segments_refused`.

The setting on another tier, or on a `classic-jmt` chain, stops the start. A
node whose bodies were stripped does not start as plain `archive` (set the
setting again, or start it as `prune-history`) or as `prune-proofs`. A ledger
checkpoint (§14.3) of a stripping node carries its body cursor: it starts a
`prune-history` node, or an `archive` node with the setting, which strips
nothing until the heights from that cursor up are in its archive and checked.
Point its stores at the donor's store prefix (the node fetches the segments it
lacks) or run `appchain history import` for those heights.

`appchain history block --height <h>` prints height `h`'s archived messages
(`bodyHex`, `authProofHex` and the envelope's CBOR), accepted only when they
match your node's messages of `h` exactly (count, order, id, chain id, topic,
sender, sequence, expiry, auth scheme) and each id and Ed25519 signature
checks; otherwise it refuses and names `h`. A `--trust` node that no longer
holds the messages of `h` (a `prune-history` node below its history horizon,
`"messagesPruned": true`) cannot check them: the command stops (exit 1) and
concludes nothing. It works with `--archive`, the store options, or both.
`verify` checks in the same way the body part of every
segment in range that has one, also where another segment overlaps it, and `serve` also answers
`GET /api/v1/app-chain/chains/<chain-id>/blocks/<h>`.

**Filling a gap: a replay archive node and `import`.** A gap (capture
suspended when the queue or the disk was full, heights below the archive's
start, a range lost locally and in every store) is listed under
`storage.history.gaps`, and the archive stays `DEGRADED` until it is filled.
The node never rewrites its own archive to fill one. Instead:

1. Start a **replay archive node**: a separate node with its own node key and
   node directory, configured for the same chain in tier `archive`, with
   `storage.history.dir` on a volume of its own. It is not a member and is not
   added to the member set; it only catches up (status `"role": "follower"`):
   it never proposes, votes or submits. Start it from an empty store
   (it replays from genesis) or from a ledger snapshot (§14.3) taken at or
   below the gap's first height − 1, never from an archive snapshot, which
   lacks the ledger metadata a replay needs. On a chain with static membership
   whose members were rotated, replay from an empty store is not supported
   yet: start it from a ledger snapshot. Point its `peers` at nodes that
   keep every block above that height (`archive` or `prune-proofs`). It
   catches up through certified catch-up and the normal commit path, so it
   captures and seals the same records your node would have. If your node
   sets `storage.history.archive-bodies`, set it on the replay node too:
   `import` takes no segment without a body part into a node that archives
   bodies, since its body archive could never pass those heights.
2. Wait until its `storage.history.newestSealedHeight` is past the gap's last
   height.
3. On the archive node's host, import from its archive directory, or from the
   store it uploads to:

```bash
./yano.sh appchain history import --archive <your node's storage.history.dir> \
    --from <replay node's storage.history.dir> --chain <chain-id> --trust http://127.0.0.1:<port>
./yano.sh appchain history import --archive <dir> --store-dir /mnt/replay-store \
    --chain <chain-id> --trust http://127.0.0.1:<port>      # or --store s3 --store-setting ...
```

`import` reads the gaps from your node's status (and the heights below its
archive start), and selects the source's segments that overlap them and its
snapshots inside them, of this chain, at or below the node's tip. When the
node reports `"archiveBodies": true`, it leaves out every segment without a
body part and names each (`Not imported: … has no body part`); if that leaves
a gap, it exits 1. It copies
each into a staging directory inside the archive (`.import-…`, which nothing
else reads), checks every file against its manifest by size and SHA-256,
rebuilds the state below each segment from the archive, replays the segment
height by height, and compares every height's root, and the manifest's root
hints, with your node's header roots; a snapshot must rebuild its height's
root. A snapshot brings the entry parts it references that the archive lacks,
each checked against its manifest. Only when every object passes are they
renamed in under their own names, the entry parts into `entries/` (fsynced)
before any snapshot into `snapshots/`; any failure names the height and
installs nothing (exit 1). With or without a gap, `import` first restores in
place every entry part that a snapshot in your archive references and that is
missing or fails its checksum, fetched from the source by name and checked
against your own manifest; a part the source cannot give is named and the
command exits 1. It writes nothing else: no marker and nothing of the node's
ledger. The node's coverage counts the new segments because they are present,
so the gap closes at the node's next archive check without a restart. Run
`appchain history verify` afterwards to mark them verified. If a gap is still
not covered (the replay node has not sealed past it, or its archive lacks the
heights), `import` names it and exits 1; run it again later. One import runs
at a time on an archive (it holds `.import.lock` there and refuses while
another does); a staging directory left by an interrupted one is deleted when
the next starts. A crash while the objects are renamed in leaves a smaller,
valid import of checked objects, and running `import` again completes it. A
directory of an object's name that is in the archive but incomplete stops the
import: move it out of the archive and run it again (the tool never deletes
node data). An archive holding another chain's objects is refused. After
importing heights below the archive's start, `storage.history.start` and the
coverage the status reports still describe [start, tip], while `prove` and
`state` answer below the start from the imported segments. Retire the replay
node once the gap is closed.

The tier is checked against the store at startup: a node that stripped bodies
or dropped message ids or outcome records does not restart as `archive` or
`prune-proofs` ("restore from an archive or keep the lower tier"); pruned trie
versions alone do not block either, so a `prune-proofs` node can switch to
`archive`. `prune-history` accepts any store. A tier is
never raised in place.

The trie-version window is `state.proof-pruning.retain-heights` behind the tip
(MPF state only; a `classic-jmt` chain keeps every version and refuses an
operator prune). Every tier also keeps the trie version of every anchored
height from the latest L1-stable anchor on, so proofs against the anchor L1
references stay servable however far the anchor lags, and an L1 rollback finds
the previous anchor's root. While no stable anchor is known, no anchored version
already kept is released. A node also keeps the version of the anchor it has in
flight (being submitted, pending or observed on L1) until the confirmation is
recorded. On a script anchor, the leader and each co-signing member register the
target before they sign, and a node signs an advance to a new height only while
that height's version is still stored; otherwise it does not sign, and a leader
does not start the round. A heartbeat anchors no new height and is signed either
way. A member keeps the targets of the advances it signed (at most 16, released
once an L1-stable anchor passes them); one that co-signs more than 16 overlapping
rounds before any of them becomes stable releases the lowest target height.

These pins are recorded in ledger meta: the pending metadata anchor, the
co-signed targets, a submit observed on L1, and anchored heights that left the
confirmation journal. A restart keeps them. A prune pass reads them under the
state lock, so a target registered while a pass runs is either kept by that pass
or seen as already gone by the signing check. The window therefore does not
protect anchored versions; it sets how far back the node serves proofs of
heights that no anchor references. The default is 10,000 heights in the prune
tiers and 2,000 in `archive`. The node also records
at most 256 confirmed anchors. Keep fewer than 256 anchors inside one stability
window, so the journal still holds the latest stable anchor; at the default
cadence the chain makes a few. When a pass cannot read the anchored heights (an
unreadable confirmation journal, a journal that no longer holds the stable
anchor because an L1 rollback rewound it meanwhile, or a failed read), it is
deferred: it prunes nothing, and the status reports why under
`stateCommitment.proofPruning.deferred`. The next scheduled pass tries again;
an operator prune fails with the reason. The history window ends `keep-blocks` below the
last confirmed L1 anchor: a chain without anchors prunes no history.

Below the history window, a `prune-history` node strips message **bodies** and
drops the message ids, the id and query indexes and the outcome records; headers,
roots and certificates remain. The block header and the per-block entry still
commit to what was dropped, so proofs issued earlier stay valid. Pruning never runs ahead of the slowest configured
sink (§10), so at-least-once delivery is unaffected.

Queries outside a node's windows answer with a typed 410: `STATE_PRUNED` for a
state, typed, claim-package, topic-policy or outcome proof at a pruned root, and
`PRUNED` for history the node no longer holds. A read that a prune overtakes
answers the same 410, never a partial page or an empty body. A finalized message whose body was stripped answers
`PRUNED` with its `height` and `bodiesRetainedFrom` on the message route (and on
the proof and evidence routes when they cannot answer). On a `prune-history` node a
message or outcome miss, and a topic or sender page starting below its history,
answer `PRUNED` with `historyRetainedFrom` (page from that height), and so
does `/stream` with a `fromHeight` below it (the console then resumes from the
tip); the block
listing reports the message count of a block without its ids from its per-block
entry. An archive node answers all of them. A local read model that derives
records from the message ids of blocks (the EUTxO lifecycle index) fails with
`INDEX_FAILED` instead of indexing a block whose ids were dropped. That failure
is permanent on the node: the index tries again only when another block is
finalized. Rebuild it on an `archive` or `prune-proofs` node. Any other failure
is retried after 1 s, with the delay doubling up to 30 s.

An outcome lookup by key alone answers the first record the node indexed for
that key. A `prune-history` node drops that lookup row with the record, so it answers
`PRUNED` until the source emits the key again, and from then on the record
emitted after the prune, while an archive still answers the first record. Ask by
explicit position (`recordHeight`/`ordinal`) when a particular record matters.

A `prune-history` node does not serve blocks below its history window to
catching-up peers: they catch up from an `archive` or `prune-proofs` peer, or a
snapshot (static chains after a membership change: snapshot only, §14.2).
Pruned trie versions never limit catch-up, since a catching-up peer
re-executes blocks. The chain status reports the tier, the windows and the
pinned anchored heights under `storage`, with a warning when a `prune-history`
node has no archive peer configured. On an `archive` node, `storage.history`
reports the archive: its state (`OK`, `LAGGING`, `DEGRADED`, `FAILED` or
`OFF`), the height capture started from, the queued bytes and heights, whether
capture is suspended, the newest sealed height and the seal lag, the last seal,
the gaps with their skip notes, and the last error.

To rebuild older history, restore a snapshot (§14) and replay an archive's
blocks over it: `POST /app-chain[/chains/{id}]/replay` with
`{"source": "<archive ledger directory>", "toHeight": 0}` opens the archive
read-only (an archive node's snapshot or a stopped archive store) and applies
its blocks through the catch-up path, which re-executes and verifies every
block, so the node ends with the same roots, entries and outcome records. The
replay first checks that the archive's block where it resumes is this node's,
waits for each batch to be applied, and checks the block at the target again at
the end; a retry whose target the node already holds still compares it.
`toHeight: 0` replays to the archive's tip; a `toHeight` above it is refused.
On a static-membership chain, a replay cannot cross a membership change the
node's store does not already hold: restore a snapshot taken after the latest
change (§14.2).
Combined with encrypted bodies (§12), destroying a topic key is
**crypto-shredding**: content becomes unreadable everywhere while the anchored
evidence trail survives.

---

## 14. Operations (admin API, key rotation runbook, snapshots & onboarding, metrics)

### 14.1 Admin API

`POST /app-chain[/chains/{id}]/admin/...` — always privileged and requires a
configured unscoped full API key (§12):

- `pause` / `resume` — stop/allow **local** REST submissions (peers and
  finalized replication are unaffected).
- `drain-pool` — drop all pending (unfinalized) messages; returns the count.
- `force-anchor` — anchor the current tip now instead of waiting for cadence.

### 14.2 Membership changes

**Governed mode (recommended, ADR 008.3)** — with
`yano.app-chain.membership.mode: governed`, membership changes are **chain
transactions**: the same admin endpoints *submit* a governance command on the
reserved `~governance/membership` topic instead of mutating the local node. A
change activates once **threshold-many members submit the identical command**
(each operator runs ONE call on their own node) and takes effect a few blocks
later, identically on every node. No runbook ordering, no way to be
inconsistent — late joiners and catch-up derive the full membership history
from replay. A half-approved command quietly expires after
`membership.approval-window-blocks` (default 600). Guard rails (below-threshold
removals, invalid thresholds, removing a fixed proposer) void deterministically.
The config member list is the **genesis epoch only**; a member added later
starts with the original genesis list and derives its own membership from the
chain. `POST /admin/members/reset` is a loudly logged local trust-model
deviation for ordinary governed-membership chains and is disabled when a
governed composite profile requires authenticated membership continuity.
Do not add a removed key back within `yano.app-chain.max-ttl-seconds` of its
removal: a removed member answers its own pending messages `410` (resubmit)
on the assumption that the key stays out, and a re-added key could still get
such a message finalized after the client resubmitted it.

**Static mode runbook (the property's default; `./yano.sh appchain new`
defaults to `--membership governed`)**: staged and operator-coordinated. The
rotated state persists and overrides config across restarts
(`POST /admin/members/reset` drops the override and returns to the configured
list).

Each admin call starts a new membership epoch at the node's next height. Two
rules keep every node's epochs identical and every epoch able to certify
blocks:

- **Same tip everywhere.** Stop submissions first: blocks are made only on
  messages, so the tip then stays put. Run each step on every node, then
  check that `GET /app-chain/admin/members` and the finalized height and tip
  hash are the same on every member before the next step. A node updated at
  a different tip holds an epoch the chain never used. It refuses the chain's
  blocks from that height on and has to be restored from a snapshot (§14.6).
- **Every epoch valid.** Each epoch must satisfy the quorum rule
  `2t − n > f` and `t ≤ n − f` (consensus guide §6.5; `f` is
  `consensus.max-byzantine-members`, default 0). An admin call whose result
  breaks it is refused with `400 {"code": "MEMBERSHIP_QUORUM_INVALID", …}`,
  which lists the thresholds the new size accepts. `members/add` and
  `members/remove` take an optional `"threshold"` applied in the same epoch.

Rotating member X's key to X′ on a `t`-of-`n` chain (with `f = 0`, for
example 2-of-3):

1. **Add X′ everywhere**, with the smallest threshold the new size accepts
   that is not below `t` (2-of-3 → 3-of-4):
   `POST /app-chain/admin/members/add {"publicKey":"<X′ pub>","threshold":3}`.
   Leave `threshold` out when `t` still works for `n + 1` (2-of-2 → 2-of-3).
2. **Switch X's signer**: on X's node, set `yano.app-chain.signing-key` to
   the new seed, add X′ to its `yano.app-chain.members` list, set its
   `yano.app-chain.threshold` to the threshold now in effect (`GET
   /app-chain/admin/members`), and restart it. A node whose key is not in
   the membership in effect (the persisted epochs once a static change has
   been applied, otherwise the configured list) starts as a follower
   (`role: follower`) and never votes; check status after the restart. The
   configured list and threshold are validated together at start; once
   started, the persisted epochs override both.
   It now signs with X′, which every node already accepts, and the old key
   falls silent.
3. **Retire X everywhere**, back to the original threshold (3-of-4 → 2-of-3):
   `POST /app-chain/admin/members/remove {"publicKey":"<X pub>","threshold":2}`.

Steps 1 and 3 are run on every node; step 2 only on X. Resume submissions
between steps to finalize a block, then stop them again before the next step.
Guard rails: the fixed proposer F can't be removed and the set can't drop below
the threshold. F and the sequencer mode are part of the consensus profile and
fixed for the chain's life: they cannot be changed or removed on a live chain,
and a new F means a new chain (§14.7). A 1-of-1 chain's only member is F, so
its key cannot be rotated; it grows to 2-of-2 in one call:
`members/add {"publicKey":"<pub>","threshold":2}`.

`GET /app-chain/admin/members` shows the effective set + threshold. Use static
mode only when the deployment accepts this operator-coordinated procedure;
new long-lived chains should prefer governed mode.

**Upgrade note.** Earlier builds applied static changes without the quorum
check, so a running node may hold an epoch that cannot certify blocks (for
example 2-of-4). Before stopping any static node, for an upgrade or otherwise,
check that `GET /app-chain/admin/members` shows a valid `t`-of-`n`. If it does
not, fix it with `POST /app-chain/admin/threshold` while the node runs. A
stopped node that holds an invalid epoch does not start, because startup builds
the next height's consensus context from it; it has to be restored from a
snapshot (§14.6).

**Joining a static chain after a membership change: from a snapshot only.** A
static change is kept in each member's own ledger. No block records it; each
block's consensus context only commits to the membership in effect at its
height. A node that starts from an empty store takes its configured list as
the chain's only membership, so it cannot replay a static chain from genesis
once its membership has changed. Catch-up stops at the first block whose
membership differs from that list and keeps logging `Catch-up consensus
context mismatch at height N`. Neither catch-up nor `POST /replay` (§13) can
cross a static change that the store does not already hold. Start a new
member, or rebuild a member's wiped store, from a member's snapshot instead
(§14.3, §14.6). Take that snapshot after the donor has applied the latest
static change: the snapshot carries the membership history up to then, and a
node restored from an older one stalls at the next changed height. A governed
chain has no such limit, because replay derives its membership history from
the chain.

Do not change membership by editing the configured `members` list of an existing
chain: a node checks that its tip block carries the membership of its height, so
a restart after such an edit is refused as a corrupt or tampered ledger. Use the
static runbook above or governed mode instead. The one exception is the signer
switch above: adding X′ to a node's `members` list and setting its `threshold` to
the one in effect, after the admin add has been applied on that node. This only
lets the node start with X′ as its key; its persisted epochs still decide the
membership.

### 14.3 Snapshots & member onboarding

An atomic ledger snapshot lets a new member start without replaying history:

```bash
curl -XPOST localhost:8080/api/v1/app-chain/snapshot \
     -H 'content-type: application/json' -d '{"path":"/backups/snap-1"}'
# copy the directory to the new node's app-chain ledger path
# (<resolved yano.app-chain.storage.path>/<chain-id>/), then start it
```

Every snapshot carries a **signed manifest** (`snapshot-manifest.json` +
`.sig`): the snapshotting member signs the chain id, height, tip block hash,
state root, membership-epoch hash, last confirmed anchor (the newest anchor
confirmation still on L1's canonical chain, so an anchor rolled back on L1 is
never named) and a sha256 of every file. On first start after a restore the node verifies — *before opening the
database* — that the manifest is signed by a configured member key, names the
configured chain id, and that every file hash matches. It then binds the
opened ledger to the attested tip (height, block hash, chain id, state root,
membership, last anchor). Any mismatch refuses to start. Only after binding
succeeds does the node write a `.manifest-verified-v2` marker, which skips
re-verification on later restarts. A start that stopped after the store was
opened but before that marker is refused on every later start until the
snapshot is copied in again (below). Legacy snapshots without a manifest still restore (integrity
checks only). The manifest and markers protect against a corrupt, mismatched or
incomplete restore; they do not protect against someone with write access to the
ledger directory, who could equally remove the manifest. Keep that directory
writable only by the node's operator.

**Ledger format.** A new store is stamped with the ledger format id of the
build that created it (`ledger_format` in its meta), and a snapshot carries it.
Stores written before the ADR-071 formats are refused at open, as is any store
whose id is missing or different: wipe the store and redeploy the chain. There
is no upgrade path.

Older builds wrote a `.manifest-verified` marker before binding. A ledger that
carries only that marker is checked again on its first start after an upgrade:
the manifest signature and chain id are verified, but not the file hashes,
because the files have changed since that ledger was first opened. Then:

- **tip above the manifest height** — the node has committed blocks since its
  restore. It starts and writes the new marker; no action is needed.
- **tip equal to the manifest height** — the ledger is bound to the manifest
  in full, as on a fresh restore.
- **tip below the manifest height** — a restore the older build should have
  refused. The node refuses to start; re-copy the snapshot.

Opening the database changes its files, so a restore must not be reused once
its first start has begun. **If a restore is interrupted** (the node stops
before it reports `Restored snapshot bound to manifest`), move the
half-restored ledger directory to an archive path, **copy the snapshot** into
the ledger path again, and start again.

Independently of manifests, **every** start now recomputes the tip block hash
and verifies the tip's finality certificate against membership-at-height — a
ledger whose stored values merely agree with each other no longer passes.

The restored node catches up from the snapshot height over protocol 103.
Snapshots are also the onboarding path past a `prune-history` horizon (§13).
Peers in the `archive` and `prune-proofs` tiers keep every block and serve
catch-up from genesis; a `prune-history` peer serves only blocks above its
history window. A static-membership chain whose membership has changed
through the admin API can only be joined from a snapshot (§14.2). The donor's
storage tier does not carry over: the restored node starts in the tier it is
configured with, which must not promise history the snapshot no longer holds
(§13).

A store also needs its **cutover marker** beside it (§14.5): this release
refuses to start an existing store without one. Copy the donor's
`<chain-id>.cutover.json` next to the snapshot, then write the new member's own
marker from it before the first start (the donor's names the donor's key):

```bash
./yano.sh appchain cutover adopt --store <storage-path>/<chain-id> \
    --from-marker donor/<chain-id>.cutover.json --member <new member public key>
```

A node that joins from an empty store needs the same marker when the chain
was cut over at a height above 0; without one it is treated as a new chain at
height 0.

### 14.4 Metrics & health

Standard Quarkus Prometheus endpoint `/q/metrics`, per-chain `chain` tag:
`yano_appchain_tip_height`, `yano_appchain_pool_size`,
`yano_appchain_peers_connected`, `yano_appchain_stalled` (0/1),
`yano_appchain_anchor_lag_blocks`, `yano_appchain_sink_lag_blocks{sink}`
(gauges), `yano_appchain_messages_dropped_total{reason}`,
`yano_appchain_blocks_finalized_total`,
`yano_appchain_messages_finalized_total` (counters),
`yano_appchain_block_interval` (timer).

Per peer (`chain`, `peer` tags, ADR-060): `yano_appchain_peer_agent_queue` (messages queued on the
protocol-100 agent's ordinary lane), `yano_appchain_peer_priority_queue` (consensus and anchor envelopes in
its priority lane) and `yano_appchain_peer_held_back` (ordinary messages waiting, in order, for room in the
agent). The same depths, with the reconnect cache size and the copies a full lane refused, are in each chain's
`status` under `peerQueues`.

Chains on the MPF state backend add the node-local MPF node cache
(`state.mpf-node-cache.max-bytes`, §7): `yano_appchain_mpf_node_cache_hits_total`,
`yano_appchain_mpf_node_cache_misses_total` and
`yano_appchain_mpf_node_cache_evictions_total` (counters since the state store
opened), and `yano_appchain_mpf_node_cache_bytes` and
`yano_appchain_mpf_node_cache_max_bytes` (gauges). Use them to size the cache:
the hit rate is `hits / (hits + misses)`; watch its recent rate, for example over
`rate()` of both counters. A low recent hit rate on a large state, with `bytes`
near `max_bytes` and evictions rising, means the working set does not fit; raise
the bound if the heap allows. The default is 256 MiB, or an eighth of the heap
if less, so a 2 GB heap gets about 256 MiB (the JVM's usable heap varies by
garbage collector).
An `archive` node adds the state history archive (ADR-076, `storage.history`
in the status): `yano_appchain_storage_history_queue_bytes`, `_queue_heights`,
`_capture_suspended` (0/1), `_gap_heights`, `_start`, `_sealed_newest`,
`_seal_lag_heights`, `_lagging` (0/1), `_failed` (0/1), `_seal_last_millis`
and `_seal_last_bytes` (gauges), and `_captured_total`, `_skipped_total`,
`_stage_nanos_total` and `_seals_total` (counters). Alert on `_failed`, on
`_lagging` that persists, and on `_gap_heights` above 0. With
`storage.history.stores`: `_upload_backlog_objects`, `_upload_backlog_bytes`,
`_upload_failing` (0/1), `_awaiting_verify_segments` and
`_awaiting_verify_bytes` (gauges), and `_uploads_total`,
`_uploaded_bytes_total` and `_deleted_segments_total` (counters). Alert on
`_upload_failing` that persists; a rising `_awaiting_verify_bytes` means
`appchain history verify` has not run since those segments were uploaded.
Effects add `yano_appchain_effects_open`, `queue_depth`, `in_flight`,
`runtime_status{status}`, `result_backlog`,
`result_backlog_by_type{type}`, `oldest_pending_age_blocks`, and
`oldest_pending_age` gauges; `execution_total{outcome}` and `expired_total`
counters; and `execution_latency_seconds{type}`. Status/outcome tags are fixed.
Type tags come only from the bounded `effects.metrics.types` allowlist (plus
`other`), never from arbitrary workload values. Gauges come from a memoized,
non-truncated operational scan and may span a concurrent transition; counters
and timers are normalized to remain monotonic for the life of the node process.

Each lifecycle-owned executor product also contributes cached, node-local
metrics: `executor_readiness{executor,slot,state}` (one-hot),
`executor_in_flight{executor,slot}`,
`executor_age_bucket_seconds{executor,slot,event}`, and monotonic
`executor_attempts_total`, `executor_successes_total`,
`executor_retryable_failures_total`, and `executor_terminal_failures_total`.
The executor inventory is fixed at startup and bounded to 256 products. These
metrics read a host-owned cache; scrapes never invoke plugin code or contact a
connector. Endpoints, credentials, payloads, and plugin-provided labels or
messages are not part of the snapshot contract.

A ready-made Grafana dashboard ships at `docs/grafana/appchain-dashboard.json`.

**Status page**: a built-in dashboard is served at **`/ui/app-chain/`**
(sibling of the L1 node page at `/ui/status/`, cross-linked): chain selector
(multi-chain), role/health pills, tip + membership hero, consensus/pool/
traffic/anchor/sinks/peers panels, four trend charts, a live SSE message feed
and a recent-blocks table. Query params: `?api=` (API prefix), `?poll=` (ms),
`?noanim=1`. When API-key auth is enabled, set the key via the key button
(stored in the browser; the live feed uses fetch-streaming so the key applies
there too). The `?api=` value only tells this app-chain page where to call; it
does not reconfigure server routing and must match the prefix baked into the
artifact. The privileged plugin dashboard at `/ui/plugins/` does not accept
such an override: it uses immutable `/ui/plugins/api-prefix.json` and fails
closed if discovery is missing or invalid. See
[`core-host.md`](core-host.md).

The page also discovers effects and stock state-machine capabilities. Effect
statistics are grouped into queue, lifecycle, outcome, latency, and executor
summaries; the complete bounded response remains available through **Raw
data**. Portable verification keeps expected payload and proof-value digests
separate, supports pasted proof envelopes, and never labels a node-reported
anchor as independently Cardano-verified.

`GET /status` also reports `lastBlockAtMillis`, `blockIntervalMs` (rolling
average), `stalled`, `drops` (by reason), `anchor.lagBlocks` and per-sink
`lagBlocks`.

**Health**: `/q/health/ready` gates only on the subsystem running (peer
connectivity is deliberately excluded — a two-node bootstrap would deadlock).
For operational alerting use the **health group**
`GET /q/health/group/appchain`: DOWN on stall, anchor error, anchor wallet
funding `LOW` or `STALLED` (`<chain>.anchorFunding`), sink delivery error, or
paused submissions, with per-chain data fields. It is for alerting only;
never back a liveness, readiness or load-balancer probe with it.

**Anchor wallet** (anchor leader only; §5.1, "Sizing, monitoring and topping
up the anchor wallet"): `yano_appchain_anchor_wallet_balance_lovelace`,
`yano_appchain_anchor_fee_avg_lovelace` and `yano_appchain_anchor_runway_hours`
(gauges, NaN while not known), `yano_appchain_anchor_funding_state` (0 `OK`,
1 `LOW`: runway under 24 hours, 2 `STALLED`: insufficient funds; NaN on a
node that does not anchor or when the status cannot be read) and
`yano_appchain_anchor_insufficient_funds_total` (anchor builds that failed for
funds). Alert on `funding_state >= 1` and on any increase of
`insufficient_funds_total`.

---

### 14.5 Upgrading an existing chain: the stop-all cutover

This release changes how a recovered prepared value is re-proposed (ADR-068):
the value keeps its block hash, and its finality certificate records the view
that certified it. Members of one chain must never run different releases: an
old member can finalize one block at a height where new members later certify
the same value under another hash. Every existing chain therefore moves in one
coordinated stop-all cutover, and **once the members are stopped, the old
release is never started again.** Chains created on this release need nothing;
their stores get a genesis marker when they are created.

1. **Drain.** On every member, while the old release still runs:
   `POST /api/v1/app-chain[/chains/{id}]/admin/pause` (§14.1; pauses local
   submissions) and wait until the pool is empty (`status` shows
   `poolSize: 0`); do not use `drain-pool`, which drops messages. Then stop
   every member (stop preserves state).
2. **Install** this release on every member. Do not start it.
3. **Report** on every member, against its stopped store (read-only):

   ```bash
   ./yano.sh appchain cutover build          # version and digest of this node's yano.jar
   ./yano.sh appchain cutover report --store <storage-path>/<chain-id> \
       --chain <chain-id> --member <this member's public key> --out <member>.json
   ```

4. **Plan** once, with every member's report and the chain's genesis
   configuration (members, threshold, `block.max-bytes`, `max-message-bytes`).
   When the tips differ, run it on a member at the highest tip and pass its
   stopped store as `--reference-store`:

   ```bash
   ./yano.sh appchain cutover plan --chain <chain-id> --members <k1>,<k2>,<k3> \
       --threshold 2 --block-max-bytes 4194304 --max-message-bytes 65536 \
       --reports a.json,b.json,c.json [--reference-store <storage-path>/<chain-id>] \
       --out plan.json
   ```

   The plan is `READY` or `HALTED` (exit code 2, every reason listed). It
   halts on a missing report, a report from another build, a member on a
   conflicting certified tip (a stranded member: resync it first, §14.3 and the
   consensus guide §8.4), a laggard whose missing bodies every up-to-date store
   has pruned (resync it from a snapshot), a surviving commit vote at the next
   height that names another block than the highest prepared certificate, a
   prepared value no store can carry, or a membership (current, scheduled, or
   from the pending value) that breaks the reserve floor
   (`REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET`, §7 `block.max-bytes`). A halted
   chain stays stopped; escalate.
5. **Mark** every store with the same `plan.json`, then confirm the build on
   every member (`cutover build` prints the same version and digest
   everywhere) and start all members:

   ```bash
   ./yano.sh appchain cutover mark --store <storage-path>/<chain-id> \
       --plan plan.json --member <this member's public key>
   ```

   `mark` re-reads the store and refuses if it changed since its report. It
   writes `<storage-path>/<chain-id>.cutover.json`, beside the store and
   outside the snapshot manifest's file set.

**What the new release checks at start.** It refuses an existing store with
no marker, a marker written for another member or chain, a marker whose sizes
differ from this node's configuration, a store whose block at the target
height is not the target block, a membership after the target that differs
from the plan's, a build other than the planned one until the store passes
the target, and a membership (now or scheduled) that breaks the reserve
floor.

**Members behind the target.** A member below the target height starts with
voting disabled: it sends no proposal, vote, timeout or NewView, and reaches
the target by certified catch-up, keeping its own store and records. While
any member is below the target, body pruning on every member is held at the
lowest laggard tip. Once `appchain status` shows every member at the target
or above, release the hold on each member (no restart needed):

```bash
./yano.sh appchain cutover release-pruning-hold --store <storage-path>/<chain-id>
```

**Success.** The height advances past the target with equal block hashes on
every member; on an idle chain, every member reports the target tip with no
work pending (submit one message to drive a block if you want to see one).
The consensus guide §8.4 explains each check.

**After the cutover.** Finalize one block past the target before you rotate a
member key or change the membership with the admin API (§14.2). Until then the
marker still binds each node to the member key and membership the cutover
checked, and a direct admin membership, threshold or reset change is refused
with `MEMBERSHIP_CUTOVER_TARGET_NOT_PASSED`.

### 14.6 Resyncing a stranded member

A member whose tip hash differs from the group's at the same height is
stranded (consensus guide §8.5): it repeats `Catch-up block prev-hash mismatch`
and falls behind. It is repaired from a healthy member's snapshot. Never touch
L1 `chainstate`, the member key or the genesis id. Paths below:
`<store>` is `<storage-path>/<chain-id>`.

1. **Stop the stranded member** (stop preserves its stores).
2. **Snapshot a healthy member (the donor).** Choose a donor whose tip is at
   least the stranded store's tip − 2. A member keeps its own consensus records
   only for its open height and its two newest committed heights, so
   `export-sidecar` refuses a snapshot further below the stranded store's tip:
   the sidecar would miss the member's own votes or timeouts at heights the
   restore reopens. If no member is at or above that height, the group is
   behind this member's certified branch: stop and investigate, do not resync.
   - Donor running: `POST /api/v1/app-chain[/chains/{id}]/snapshot` with
     `{"path":"<new directory>"}` (§14.3).
   - Every member stopped (a cutover that halted on case (c), or a member
     that needs a snapshot resync): on the donor's host, from its stopped store,

     ```bash
     ./yano.sh appchain cutover snapshot --store <donor store> --chain <chain-id> \
         --signing-key-file <donor signing-key file> --out <new directory>
     ```

     The key file must be the donor's own signing key: the snapshot's
     signature decides, on the restored node, whether it restores its own
     snapshot or a donor's. The tool refuses a store a running node holds, a
     key file that does not hold a 32-byte hex seed, and a key other than the
     member the store's cutover marker names (checked when the marker names a
     member and the store's tip is at or below the marker's target; a genesis
     marker names no member); it never prints the key file's contents. It writes into `<new directory>.partial` and renames it once
     the manifest is written. A donor whose signer is external
     (`scheme:reference`, no key file) cannot take an offline snapshot. During
     a stop-all cutover, choose a donor with a key file; on a chain that has
     already cut over, the donor can instead be started alone and snapshotted
     with the running snapshot above.
3. **Export the stranded member's own records** from its stopped store,
   against the snapshot that will replace it (a copy on this host):

   ```bash
   ./yano.sh appchain cutover export-sidecar --store <store> --chain <chain-id> \
       --member <this member's public key> --snapshot <snapshot directory>
   ```

   It refuses a snapshot whose tip is below the store's tip − 2 (step 2).
   It takes the member's own records above the snapshot's height (timeouts,
   vote locks, prepared certificates and values, commit votes), finds the
   height where the store's blocks first differ from the snapshot's (the fork
   height, which it prints), and writes `<store>.resync-sidecar.json` beside
   the store, bound to the snapshot's height and tip hash.

   If the export reports a prepared certificate or commit vote (a
   `consensus_highest_prepared_*` or `consensus_commit_vote_*` key under the
   sidecar's `meta`, for example `jq '.meta | keys' <store>.resync-sidecar.json`),
   stop: with intersecting quorums a stranded member cannot hold one above its
   fork, so two quorums have diverged. Do not resync; investigate.

   It refuses a store that is neither forked from the snapshot nor behind it
   (the same blocks up to the snapshot's tip, and at or above it): that member
   is not stranded. On a chain that has already cut over, restart it, or
   choose a donor at or above its tip. During a stop-all cutover, leave it
   stopped and go on with report, plan and mark (§14.5; it is on the target
   or a prefix of it); if the donor's snapshot may predate a suspected
   divergence, take one from a donor at or above this store's tip.

   It also refuses when a sink would resume below the bodies the snapshot
   keeps (its pruning horizon). Take the snapshot from a donor that keeps
   those bodies; on a chain that has already cut over, the stranded node can
   instead be started alone until its sinks have delivered. The refusal names
   the sink's cursor key. A cursor left by a sink that is no longer configured
   on this node has no consumer to protect: leave it out with
   `--drop-sink-cursor <key>` (comma-separated for several) and export again.

   Then **move, do not delete**, the
   stranded store, its `<store>.cutover.json` marker, and the
   chain's `appchain-indexers` directory to an archive path; the indexers are
   derived and rebuild.
4. **Place the snapshot.** Copy it unchanged into `<store>`, leaving the
   sidecar beside it. Check the copy, then give the store its marker:

   ```bash
   ./yano.sh appchain cutover verify-snapshot --store <store> --chain <chain-id> \
       --members <k1>,<k2>,...
   ./yano.sh appchain cutover adopt --store <store> \
       --from-marker <donor store>.cutover.json --member <this member's public key>
   ```

   With every member stopped during a cutover, do not adopt: report, plan and
   mark every member again (§14.5); the restored member is now on the target
   or a prefix of it.
5. **Start the member.** Its first start verifies the manifest, binds the
   store, discards the donor's records above the tip, imports the sidecar, and
   then marks the restore verified (consensus guide §8.5). Keep the original
   snapshot copy and the sidecar until the log shows `Restored snapshot bound
   to manifest`: if the first start stops before that, the next start refuses
   with "A restore ... was interrupted". Move the half-restored `<store>`
   directory to an archive path, copy the snapshot into `<store>` again (the
   sidecar stays beside it) and start again. A sidecar of another member, or
   one exported against another snapshot, refuses the start: export it again
   against this snapshot. A restore with no sidecar logs a WARN naming the
   path it expected. The member then catches up over protocol 103.

   Restoring a member's **own** snapshot (signed by its own key) keeps every
   record in it: nothing is discarded and no sidecar is used. A sidecar beside
   it refuses the start, because a sidecar goes with the donor's snapshot it
   was exported against: place that snapshot instead. An older own snapshot
   holds only the promises made before it was taken: the timeouts, votes and
   locks the member signed after it are dropped, so restore an own snapshot
   only when the member signed nothing at the heights above it.
6. **Success check.** For one height `k` at or above the fork height, every
   member's `GET /api/v1/app-chain/chains/{chainId}/state/proof/{keyHex}?height=k`
   names the same certified `blockHash`, and at `k+1` the block's `prevHash`
   equals it. `appchain status` shows `members agree`.

**Observers and sinks.** The restored member keeps its own observation journal
(from the sidecar; the donor's is bound to the donor's reporter key and is
discarded) and its own sink cursors. Each sink resumes no later than the
snapshot's height, and before the fork height: the stranded member delivered
a block at the fork height that the group never finalized, and the group's
block there is delivered again. Consumers receive some heights twice and must
treat a later delivery of a height as replacing the earlier one. A metadata anchor the stranded member
submitted stays on L1; the next anchor supersedes it.

Without a snapshot, a member can start from an empty store and catch up from
height 1 if the others still serve the whole history and the chain has no
static admin membership epochs; give the empty store its marker with `adopt`
first. Archived directories stay until reviewed.

### 14.7 When the fixed proposer is down

In the `fixed` mode the chain keeps running while the fixed proposer F is down
(consensus guide §6.1). The members time out F's round once, the next member
in canonical order proposes at view 1, and it stays the leader of every
following height: there is no timeout per block. F gets a scheduled
opportunity to lead again every 1024 heights; while it is still down, each such
height costs one round timeout (`T`, by default 10 s) and the backup carries on
at view 1.

The `sequencer` object of the chain status (`GET /api/v1/app-chain/status`) shows the
situation:

| Field | Meaning |
|---|---|
| `leader` | The leader of the open height in the current view |
| `configuredProposer` | F, as committed in the consensus profile |
| `stickyLeader` | The member that proposed the last block, which leads view 0 of the open height (F if that member left) |
| `nextHandBackHeight` | The next height at which F leads view 0 |
| `currentView` | The open height's view; above 0 while a view change is under way |

What to expect and do:

- **F comes back.** Start it as usual. It catches up, follows the sticky
  leader, and takes leadership back at the next hand-back height at which it is
  caught up and has work, or earlier by winning a view change. A light load can
  make that take longer: heights only advance with work.
- **The hand-back is an opportunity, not a deadline.** 1024 heights can take
  up to about 1024 × `T` of wall clock (≈ 2.8 h at the defaults) if a backup
  stretches each height to just under `T`, and longer on a lightly loaded
  chain. While F is down, the backup keeps winning view 1 at every hand-back
  height.
- **A faulty or slow backup.** Remove it by governed membership removal
  (§14.2); the next height is then led by F, or the next member after F. The
  removal needs its approval messages included in blocks. A sticky backup that
  leaves them out delays the removal until another member leads a height (F at
  a hand-back height once it is back, or the next leader after the backup stops
  or fails); the fixed mode has no forced inclusion.
- **Anchoring stops while F is down if the anchor leader runs on the same node
  as F.** The anchor leader is a separate, fixed role (consensus guide §6.4)
  and does not move with the sticky leader. Run it on another node if anchors
  must continue through an outage of F.
- **F cannot be changed or removed on a live chain.** It is part of the
  consensus profile; a governed removal of F is void and an admin removal is
  refused. A new F means a new chain.

## 15. Query surface

Beyond `/proof` and single-block reads, the finalized ledger is directly
queryable:

- `GET /blocks?from=&limit=` — paged block summaries (height, timestamp,
  state root, message count, cert signatures), ascending; default page is the
  window ending at the tip.
- `GET /messages/{messageIdHex}` — one finalized message: `height`, `index`,
  topic, sender and body.
- `GET /messages/by-topic/{topic}?fromHeight=&limit=` — finalized message
  refs on a topic, ascending `(height, index)`.
- `GET /messages/by-sender/{senderHex}?fromHeight=&limit=` — finalized
  message refs from a member public key, ascending.

Topic and sender indexes are written atomically with each block commit;
blocks finalized before a node upgraded to this feature are not retro-indexed.

---

## 16. Client libraries (Java SDK, Spring Boot starter, testkit)

**Java SDK** (`org.yanoproject.x:yano-x-client`) — typed access
with client-side proof verification, dependency-light:

```java
AppChainClient client = AppChainClient.builder("http://node:8080/api/v1")
        .chainId("orders-chain").apiKey("...").build();
var result = client.submitText("orders", "order #1");
client.subscribe(-1, "orders", msg -> handle(msg));      // SSE, auto-reconnect
var pkg = client.messageProofPackage(Hex.decode(result.messageId())).orElseThrow();
boolean ok = MessageProofVerifier.verify(pkg, trustedContext).accepted(); // don't trust, verify
```

The SDK reconnects SSE automatically and dedups replays by `(height, index)`.
A message is proven by its path to its block's `messagesRoot` and the proof of
that block's entry (ADR-071); `MessageProofVerifier` checks both against a chain
identity and root you trust, such as an anchor. `ProofVerifier` checks an MPF
proof of a state key against an (anchored) root locally — tampered proofs fail
closed.

**Spring Boot starter** (`yano-x-spring-boot-starter`) — the SDK,
Spring-shaped:

```yaml
yano.appchain.client.base-url: http://node:8080/api/v1
yano.appchain.client.chain-id: my-chain     # optional (single-chain node)
yano.appchain.client.api-key: ...           # when the node enables auth
```

```java
@Component
class Orders {
    private final AppChainTemplate appChain;
    Orders(AppChainTemplate appChain) { this.appChain = appChain; }

    void place(String order) {
        String id = appChain.send("orders", order);
        appChain.verifiedMessageProof(id);   // fetch the message path + block entry, verify locally
    }

    @AppChainListener(topic = "orders")     // finalized messages, SSE, auto-reconnect
    void onOrder(String body) { ... }
}
```

Listener methods take `StreamedMessage`, `byte[]` or `String`; all beans are
`@ConditionalOnMissingBean`, so anything can be overridden.

**Testkit** (`org.yanoproject.x:yano-x-appchain-testkit`, test scope) —
embedded multi-node chains for CI: generated keys, real sockets, temp ledgers:

```java
@AppChainCluster(nodes = 3)
class OrderFlowTest {
    @Test
    void replicates(AppChainClusterHandle cluster) throws Exception {
        String id = cluster.node(1).submit("orders", body);
        cluster.awaitFinalized(id);
    }
}
```

**Scaffolds** — `scaffolds/docker-compose-cluster` (ready 3-node cluster) and
`scaffolds/plugin-template` (custom state-machine plugin Gradle project).

---

## 17. Effects — acting on the outside world

Everything so far keeps state *inside* the chain. **Effects** (ADR-010) let a
finalized state transition trigger an action *outside* it — submit a Cardano
payment, call an ERP/webhook, pin to IPFS, issue a credential — without
breaking determinism.

The rule that makes it safe: **a state machine never performs the action, it
emits a record describing it.** Emission is part of deterministic `apply()`,
identical on every member and transitively committed through the count-bound
`effectsRoot` leaf into the state root. A separate
**Effect Runtime** (outside consensus, on one designated node or an external
worker) executes finalized effects, and the outcome comes back as an ordinary
sequenced message that the machine records. The guarantee is **exactly-once
incorporation, at-least-once execution** — the external action may run more
than once (so executors must be idempotent), but its outcome lands in chain
state exactly once.

```
apply()  ── emit ──▶  effect record (outbox + effectsRoot, provable, anchored)
                          │  finalized
                          ▼
                 Effect Runtime ── execute ──▶  external system
                          │
        ~fx/result (member-signed, sequenced) ──▶ apply() records the outcome
```

### 17.1 Enable effects

Consensus-affecting — **every member must set the same values** (a mismatch
diverges the state root, exactly like a mismatched state machine). Effects are
off by default.

```yaml
yano.app-chain.effects.enabled: true
# Deterministic caps (consensus parameters):
yano.app-chain.effects.max-per-block: 256          # effects one block may emit
yano.app-chain.effects.max-payload-bytes: 16384    # per-effect payload cap
yano.app-chain.effects.max-expiry-blocks: 100000
yano.app-chain.effects.result-window-blocks: 100000 # results incorporable within this window
# Where an effect's outcome is committed in the trie:
yano.app-chain.effects.outcome-commitment: per-effect  # per-effect | per-block
# Default finality gate for emitted effects (see §17.4):
yano.app-chain.effects.default-gate: app-final     # app-final | l1-anchored | zk-settled
```

Enabling effects reserves the `~fx/` key prefix in the state trie (a state
machine may not write keys starting with `~fx/`). This reservation holds from
genesis regardless of the flag, so effects can be turned on later without
colliding with historical state.

### 17.2 Emit effects from a state machine

Override the three-argument `apply` and call `effects.emit(...)`. The emitter
records intent — it performs no I/O, and everything forbidden in `apply()`
(wall clock, randomness, network) stays forbidden.

```java
public class OrderStateMachine implements AppStateMachine {
    @Override public String id() { return "orders"; }

    @Override
    public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        for (AppMessage m : context.messages()) {
            Order o = decode(m.getBody());
            writer.put(key(o.id()), o.toBytes());          // ordinary state
            if (o.isApproved()) {
                effects.emit(EffectIntent.of("webhook.post", o.fulfilmentJson())
                        .scope("orders/" + o.id())         // app-level idempotency scope
                        .result(ResultPolicy.CHAIN)        // outcome comes back on-chain
                        .gate(FinalityGate.CHAIN_DEFAULT)  // use the chain's default gate
                        .expiryBlocks(1000)                // deterministic timeout (see §17.4)
                        .sourceMessageId(m.getMessageId())
                        .build());
            }
        }
    }

    // Called deterministically when a CHAIN effect's outcome is incorporated.
    @Override
    public void onEffectResult(AppBlockExecutionContext context, EffectResult result,
                               AppStateWriter writer, AppEffectEmitter effects) {
        if (!result.scope().startsWith("orders/")) return;
        String id = result.scope().substring("orders/".length());
        // result.confirmed(), result.outcome() (CONFIRMED/FAILED/CANCELLED/EXPIRED),
        // result.externalRef() (e.g. a tx hash) — committed transitively by the
        // configured outcome root; values written here also enter application state.
        writer.put(fulfilledKey(id), result.externalRef());
    }
}
```

`EffectIntent` fields: **type** (routes to an executor), **payload** (opaque
bytes — never put secrets or PII here; records are replicated and committed),
**scope** (your idempotency handle), **gate** (§17.4), **result**
(`CHAIN` = outcome fed back and delivered to `onEffectResult`; `NONE` =
fire-and-forget, operator-visible only), **expiryBlocks**. Effect ids are
deterministic — `chainId/height/ordinal`, hashed into the idempotency key
handed to every external system.

> **Changing emission logic on a live chain is a hard fork** unless gated. Ship
> emission changes behind a height-activated flag
> (`ActivationSchedule`, ADR-010.1): `yano.app-chain.machines.<id>.activations.<name>=<height>`.
> Verify with the conformance harness's upgrade replay-matrix
> (`StateMachineConformance.upgrade(old, new)`).

### 17.3 Run an executor

The Effect Runtime is **off by default** — turn it on where you want effects
to actually run (typically one node, or a dedicated executor node). Everywhere
else, effects are still emitted and provable; they just wait.

```yaml
yano.app-chain.effects.executor.enabled: true      # this node executes effects
yano.app-chain.effects.executor.types: ""          # empty = all; or "cardano.payment,webhook.post"
# Optional stable override; must be unique per physical executor and survive key rotation:
# yano.app-chain.effects.executor.identity: payments-executor-sg-1
yano.app-chain.effects.executor.tick-ms: 2000
yano.app-chain.effects.executor.max-parallel: 4
yano.app-chain.effects.executor.max-attempts: 8    # then PARKED for operator review
yano.app-chain.effects.executor.backoff-initial-ms: 2000
yano.app-chain.effects.executor.backoff-max-ms: 300000
yano.app-chain.effects.metrics.types: "cardano.payment,webhook.post" # max 32; empty = aggregate only
yano.app-chain.effects.retention.keep-blocks: 100000   # prune resolved effect records
```

Run it on **exactly one node** (or partition types across nodes with
`executor.types`) — the runtime provides no cross-node mutual exclusion by
design; overlap degrades to duplicate *attempts*, which idempotency absorbs.
A late-enabled executor **quarantines** historical open effects rather than
blind-firing them; requeue via REST. Failed effects retry with backoff, then
**park** (never block other effects) for an operator to requeue or cancel.

Runtime attempts, leases, submitted references and the intake cursor are bound
to a fixed-size canonical fingerprint of the executor identity and sorted type
partition. Moving a checkpoint to a different executor, changing
`executor.identity`, changing `executor.types`, or upgrading a legacy
checkpoint with no owner binding discards only that node-local runtime state
and quarantines every historical open effect. Consensus effect records,
closures and state roots are preserved. Review and explicitly requeue each
obligation; an already-submitted external action may otherwise be attempted
again, so executor-side idempotency remains mandatory.

**Built-in `webhook.post` executor** — POSTs the payload with an
`Idempotency-Key` header (the effect's id hash); the target URL lives in
config, not the payload:

```yaml
yano.app-chain.effects.executors.webhook.url: https://erp.example/hooks/yano
yano.app-chain.effects.executors.webhook.timeout-ms: 10000
```

**Kafka publish executor** — the optional `yano-x-kafka` bundle also
handles canonical-CBOR `kafka.publish` effects. Payloads select stable target
and topic aliases; broker endpoints, TLS/SASL credentials, and physical topic
names remain executor-local configuration:

```yaml
yano.app-chain.effects.executors.kafka.targets.primary.target-id: primary-v1
yano.app-chain.effects.executors.kafka.targets.primary.bootstrap-servers: broker:9092
yano.app-chain.effects.executors.kafka.targets.primary.acks: all
yano.app-chain.effects.executors.kafka.targets.primary.security-profile: local-demo
yano.app-chain.effects.executors.kafka.topics.evidence-ready.target: primary
yano.app-chain.effects.executors.kafka.topics.evidence-ready.name: evidence.available.v1
```

The shown `local-demo` profile is plaintext and accepts only local/private
bootstrap hosts. Non-local brokers require the validated `tls`, `mtls`, or
`sasl-tls` profile and its trust/key configuration.

With no Kafka executor settings, or with `enabled: false`, the effect
contribution remains inactive even when the finalized sink is configured.

A confirmation records the destination fingerprint, partition, and offset.
The effect id is injected as lowercase hex in the reserved
`yano-effect-id` header for consumer deduplication. The other frozen v1
headers are `yano-chain-id` (UTF-8), `yano-effect-type`,
`yano-payload-version`, `yano-origin-height`, `yano-origin-ordinal`, and
`yano-content-type` (US-ASCII). Payloads cannot supply a `yano-*` header.
Kafka producer idempotence does not guarantee cross-process exactly-once
delivery after an acknowledgement is lost, so consumers must still
deduplicate where duplicates matter. The frozen payload/receipt schemas,
CDDL, and golden vectors ship in `yano-x-integration-contracts`.

**S3-compatible object executor** — the optional
`yano-x-objectstore-s3` bundle handles canonical `object.put` effects.
The document is pre-staged under an allowlisted source prefix; the command
commits its exact SHA-256 digest and size, while credentials, endpoints,
buckets, encryption, and retention policy stay in the selected target. The
executor verifies the source and uses conditional creation of an immutable,
versioned destination—it does not overwrite or resurrect a conflicting key.
See the module README for the full required target profile and S3-compatible/AWS
examples.

**IPFS pin executor** — the optional `yano-x-ipfs` bundle handles
canonical `ipfs.pin` effects against a configured Kubo node. It pins a known
CID only: it never accepts document bytes or a caller-selected endpoint, and
it never hides CID/chunking choices inside the executor.

```yaml
yano.app-chain.effects.executors.ipfs.enabled: true
yano.app-chain.effects.executors.ipfs.targets.local.target-id: local-kubo-v1
yano.app-chain.effects.executors.ipfs.targets.local.api-url: http://127.0.0.1:5001
yano.app-chain.effects.executors.ipfs.targets.local.security-profile: local-demo
yano.app-chain.effects.executors.ipfs.targets.local.allowed-codecs: raw,dag-pb
yano.app-chain.effects.executors.ipfs.targets.local.recursive: true
yano.app-chain.effects.executors.ipfs.targets.local.replication-policy: demo-single
yano.app-chain.effects.executors.ipfs.targets.local.connect-timeout-ms: 1000
yano.app-chain.effects.executors.ipfs.targets.local.request-timeout-ms: 5000
yano.app-chain.effects.executors.ipfs.targets.local.close-timeout-ms: 1000
```

The Kubo RPC is an administrative interface and must remain private. A
confirmed pin is a point-in-time report from the configured target, not proof
of indefinite global availability or content confidentiality. See
`connectors/ipfs/README.md` for TLS/bearer configuration,
packaging, policy, and real-Kubo test instructions.

### Deterministic composite state machines

Select the first-party stock composition when one chain needs registry,
approval, document-trail, and evidence publication semantics in one atomic
state root:

```yaml
yano:
  app-chain:
    effects:
      enabled: true
      max-per-block: 128
    chains:
      - id: evidence-chain
        state-machine: composite
        machines:
          composite:
            preset: evidence-v1-gated
            profile-mode: governed
        membership:
          mode: governed
```

The profile, ordered components, routes, activations, workflows, query limits,
and quotas are canonically committed under `~composite/profile/v1`. The
generic `composite` selector is therefore not a sufficient proof identity.
Clients must pin the intended domain-separated profile digest, prove that
marker, map logical keys through `CompositeCommitmentV1.componentKey(...)`, and
verify the marker and component leaves at the same height/root. The typed
evidence client performs this sequence and exposes both logical and physical
proof keys.

Custom compositions are ordinary ADR-011 manifested state-machine bundles.
Use `ComposableAppStateMachine.builder(...)` to register ordinary
`AppStateMachine` instances with explicit component descriptors and optional
declared workflows, then export the resulting machine's distinct id from the
provider and manifest. The builder generates the canonical profile and checks
component/workflow reservations against the real `effects.max-per-block`.
There is no second component lifecycle SPI or state-machine adapter. Do not
publish arbitrary profiles under the stock `composite` identity.

For configuration-only coordination of existing kernel-enabled machines, the
experimental `declarative-composite` selector is a separate catalog contribution.
Authors compile a bounded YAML binding document into canonical IR, validate it
against the exact manifested plugin catalog, and commit its normalized component
configuration, event-to-command edges, and limits in a schema-v2 profile.
Restricted CEL expressions provide scalar calculations and conditions; nodes
execute the versioned IR interpreter, not YAML or a general scripting engine.
Bindings cannot add new domain rules or bypass the target machine's authorization.
See the [declarative binding guide](appchain/DECLARATIVE_BINDINGS.md) and
[offline CLI guide](appchain/DECLARATIVE_BINDINGS_CLI.md).

The role/map binding path uses explicit leaf selectors with genesis-fixed actor
registry data; it does not replace the dynamic actor governance of `role-evidence`.
Derived commands are not separately signed finalized-message envelopes, so
legacy certificate verifiers and envelope-replaying product projections do not
automatically support them. The binding guide describes the qualified proof
and product boundaries.

Replacement generations may change a committed `configurationId` only while
retaining the same `stateAndResultCompatibilityId`. Generations with one
component id share a physical namespace and may receive late results, so a
state schema or callback-contract change requires a new component id plus a
deterministic migration/workflow, or a fresh chain. Admission changes likewise
use new versioned topics/query paths.

For long-lived new chains, `profile-mode: governed` commits an authenticated
profile epoch chain. A reviewed bundle may package current and dormant target
catalog entries; members deploy that bundle first, then separately approve and
attest readiness for exact target bytes and a future activation height. Local
YAML/JAR changes never activate semantics. Existing retained fixed chains
cannot switch modes by configuration. See the
[profile-governance operator runbook](APP_CHAIN_PROFILE_GOVERNANCE.md).

The composite provides deterministic isolation and atomic coordination; it
does not add DPP actor policy, regulatory validation, or real-world truth. The
default `evidence-v1-gated` preset exposes only the coordinated
`evidence.release.v1` creation/republish path. Its command-granular
`evidence.command.v1` route accepts only canonical post-publication
notifications. The compatibility `evidence-v1` preset exposes every direct
evidence command; there the release workflow is optional orchestration rather
than a mandatory authorization gate.
See the [composite module guide](../composition/runtime/README.md),
[lightweight contracts guide](../composition/contracts/README.md),
and [ADR-013.2](../adr/app-layer/013.2-deterministic-composite-state-machine.md).

**No-code evidence demo** — the
[ADR-013 evidence-effects demo](../products/evidence/harness/README.md) wires
the Kafka, S3-compatible object-store, and IPFS connectors into one
three-member devnet workflow. It stages an inspection certificate, commits its
digest, archives and pins the exact bytes, publishes the result-gated event,
and verifies deterministic state, proofs, receipts, and a Cardano script
anchor. The same scenario runs through Docker Compose or ordinary host-started
Yano processes; no state-machine or plugin code is required. Its launcher also
demonstrates both legacy explicit and activated direct continuation, retained
restart, explicit executor ownership, guarded cleanup,
private credential files, and the preview/preprod/mainnet safety profiles.
While one cluster remains running, `demo.sh publish` creates version 1 for a
new evidence ID, `demo.sh republish --business-version N` creates only the
exact next immutable version, `demo.sh verify` checks latest or historical
state and connector observations without submitting a message, and
`demo.sh replay` explicitly demonstrates the deterministic no-op boundary.
The compatibility command `demo.sh run` publishes an absent ID, verifies
matching retained bytes, and returns `REPUBLISH_REQUIRED` for changed content.
`demo.sh load --count N --concurrency C --id-prefix P` publishes bounded,
independent version-1 IDs through the same full workflow. Lifecycle mode is
the default: each worker completes an entire item. Optional
`--load-mode pipeline --max-in-flight M` keeps bounded prepare, prerequisite,
approval, release, effects, and verify stages busy across different IDs. It
does not bypass application rules, finality, connector reconciliation, proofs,
or anchoring. The stock profile commits eight releases per block and derives
its release, notification, component, and total effect quotas from that value;
the capacity is authenticated profile identity rather than local tuning.
The runner accepts up to 50,000 items per invocation and 5,000 in-flight
workflow items. In-flight workflows are not a 1:1 mempool-message measure:
each workflow submits several messages across finality-separated stages.

The schema-v2 aggregate records app-message, release, effect, and fully
verified workflow rates, per-stage metrics, in-flight observations, latency
percentiles, and stable failure counts. It is a functional capacity/soak tool
rather than a raw consensus benchmark. L1-gated devnet loads use the existing
force-anchor action through a shared throttle; ordinary commands are
unchanged. Load is disabled for public anchor-enabled profiles to avoid
implicit spending. The disposable devnet scripted anchor remains supported.
See the demo README for complete commands and safe sample-file handling.
The self-contained Compose profile pulls the official digest-pinned,
multi-architecture RustFS beta image selected by ADR-013; Yano does not build
RustFS, Kafka, or Kubo from source. The image is used only as the local
S3-compatible demonstration service. Compose configuration disables RustFS's
upstream startup version check, so the demo does not make that outbound
request. The launcher uses RustFS's built-in
full-admin root only inside the provider and one-shot private bootstrap, then
applies and verifies separate least-privilege runner and executor identities,
an empty service/STS-key inventory, encrypted IAM state, bucket versioning,
and Object Lock. There is deliberately no canned policy for the built-in root,
because RustFS does not enforce one on its owner identity; the fixed one-shot
code, private secret mounts, and isolated connector network are that
administrative path's actual boundaries. Only the runner and executor policies
are described as IAM-enforced. This remains neither a production nor a
high-availability object-storage recommendation.
A production deployment stays provider-neutral and can target
an independently qualified AWS S3 or compatible service without changing the
effect contract or scenario.

**Cardano payment executor** — a JVM node can run
`:connectors:effects-cardano:shadowJar` and copy
`yano-x-effects-cardano-<version>-bundle.jar` into the plugins
directory. Yano X does not publish a native Cardano payment connector. It handles
`cardano.payment` effects with a
`{"to": <bech32>, "lovelace": <n>, "memo"?: <str>}` payload, stamps the effect
id into tx metadata, and confirms by tx hash. Secrets live here, never in
payloads:

```yaml
yano.app-chain.effects.executors.cardano.backend-url: http://localhost:8080/api/v1/    # Blockfrost-compatible
yano.app-chain.effects.executors.cardano.signing-mnemonic: "<payer wallet mnemonic>"   # or signing-account-key
yano.app-chain.effects.executors.cardano.network: preprod                              # mainnet|preprod|preview
yano.app-chain.effects.executors.cardano.metadata-label: 21042
yano.app-chain.effects.executors.cardano.max-lovelace-per-tx: 500000000               # blast-radius cap (0 = uncapped)
```

> **Fund the payer wallet conservatively** and set `max-lovelace-per-tx`: a
> buggy or compromised machine that emits an oversized payment cannot then
> drain the hot wallet in one tx.

**Stdlib approvals → generic effect** — no state-machine code is needed. The
`approvals` machine can emit one exact effect type on final approval. The item
decision remains `APPROVED`; a separate provable effect record moves from
`PENDING` to `CONFIRMED` or `FAILED`. Using `cardano.payment` routes the opaque
proposal payload to the Cardano payment executor.

```yaml
yano.app-chain.state-machine: approvals
yano.app-chain.effects.enabled: true
yano.app-chain.machines.approvals.on-approved-effect.enabled: true
yano.app-chain.machines.approvals.on-approved-effect.type: cardano.payment
yano.app-chain.machines.approvals.on-approved-effect.gate: l1-anchored
yano.app-chain.machines.approvals.on-approved-effect.expiry-blocks: 1000
yano.app-chain.machines.approvals.activations.on-approved-effect: 1
```

The generic type can instead be `webhook.post`, `kafka.publish`, `object.put`,
`ipfs.pin`, or a custom plugin routing type. Configuration selects one action;
multiple or conditional actions belong in a composite/custom state machine.

### 17.4 Finality gates and expiry

A **gate** decides when an emitted effect becomes eligible to execute:

- **`app-final`** — as soon as the block is committed (the chain is
  append-only after finality, so the emission is already irrevocable).
- **`l1-anchored`** — once the effect's height is covered by an anchor
  confirmed in an L1 block at least `l1.stability-depth` blocks below this
  node's L1 tip (the emission is provable against Cardano before you act; an
  anchor that L1 rolls back stops counting).
- **`zk-settled`** — once covered by an accepted validity proof (reserved;
  waits until expiry on chains without validity settlement).

`l1-anchored` needs anchoring enabled (§5) and `l1.stability-depth` above 0;
`effects.default-gate=l1-anchored` without a stability depth fails at startup.
`effects.gate.anchor-margin-blocks` (node-local) holds effects that many blocks
further below the stable anchored height. In metadata mode only the anchor
leader observes anchors, so run `l1-anchored` executors there.

**Expiry is mandatory for CHAIN effects** — a result arriving after the result
window is a deterministic no-op, so every CHAIN effect must provably close. If
you pass `expiryBlocks(0)` the framework defaults it to the result window. When
the expiry height passes with no incorporated result, the effect deterministically
becomes **EXPIRED** (delivered to `onEffectResult`) — the "nobody answered in
time" escape hatch, distinct from **FAILED** ("the target answered no").

### 17.5 The result path and trust

Executed `CHAIN` outcomes re-enter as member-signed `~fx/result` messages,
sequenced like any other. The framework interpreter is fail-closed and
first-result-wins: duplicate, late, malformed, unknown, or out-of-window
results are deterministic no-ops — **a result can never stall the chain.** A
result is a *member attestation*, not an independently verified fact (followers
check the signature and membership, not the external world). Narrow who may
attest with a designated-signer list:

```yaml
# Only these member keys' ~fx/result messages are accepted (default: any member):
yano.app-chain.effects.result.signers: "<hex pubkey of the executor node>"
```

For L1-visible facts (a payment landing), prefer verifying via an L1 observer
(§ config `observers`) over trusting an attestation. `k`-of-`n` result
attestation for high-value effects is designed, not yet shipped.

### 17.6 External executors (claim / report)

To run execution *outside* Yano — a different team, language, or a worker that
holds secrets Yano shouldn't — enable external mode and drive it over REST or
the Java SDK. The node leases effects to a named worker; the worker executes
and reports the outcome, which the node re-signs into a `~fx/result`.

```yaml
yano.app-chain.effects.executor.enabled: true
yano.app-chain.effects.external.enabled: true
```

```java
AppChainClient client = ...;
JsonNode claimed = client.claimEffects("worker-1", List.of("cardano.payment"), 16, 60);
for (JsonNode e : claimed.get("effects")) {
    long height = e.get("height").asLong();
    int ordinal = e.get("ordinal").asInt();
    byte[] idKey = HexUtil.decodeHexString(e.get("idempotencyKey").asText());
    byte[] txHash = executeExternally(e.get("payloadHex").asText(), idKey);  // pass idKey to the target
    client.reportEffect("worker-1", height, ordinal, /*success*/ true, txHash, null);
}
```

Leases are wall-clock and node-local; an expired lease re-opens the effect for
failover. Reports are fenced to the lease holder.

> **Security**: `requeue`/`cancel`/`claim`/`report` move funds or change
> consensus-visible state — they are **privileged**: a submit-only
> (topic-restricted) API key may not call them; only a full key can (§12).
> Configure an unscoped `yano.app-chain.api.keys` full key and keep the
> executor/operator REST surface on a trusted network. Broad READ/SUBMIT auth
> is optional; privileged operations always fail closed without the full key.

### 17.7 Write a custom executor

Any effect type your machines emit can be handled by a plugin implementing two
interfaces — the same ServiceLoader pattern as custom sinks (§10):

```java
public class CredentialIssueExecutor implements AppEffectExecutor {
    private final String issuerUrl;
    private final EffectExecutorOperationsTracker operations =
            new EffectExecutorOperationsTracker();
    CredentialIssueExecutor(Map<String, String> config) {
        this.issuerUrl = config.get("issuer-url");
    }

    @Override public String id() { return "credential-issuer"; }
    @Override public Set<String> effectTypes() { return Set.of("credential.issue"); }
    @Override public boolean supports(String type) { return "credential.issue".equals(type); }

    @Override
    public EffectExecution execute(EffectExecutionContext ctx, PendingEffect effect) throws Exception {
        return operations.observeChecked(() -> executeAttempt(ctx, effect));
    }

    private EffectExecution executeAttempt(EffectExecutionContext ctx, PendingEffect effect)
            throws Exception {
        CredentialRequest request = decodeCredentialRequest(effect.payload());
        // MUST be idempotent on effect.idHash() — the same effect may re-run.
        // ctx.submittedRef() is non-empty on a re-poll of a prior Submitted;
        // probe by it instead of acting again.
        byte[] credentialId = issue(issuerUrl, request, effect.idHash());
        return EffectExecution.confirmed(credentialId);          // or .failed(reason, retryable),
                                                                 // .submitted(ref), .retry(duration)
    }

    @Override public EffectExecutorOperationalSnapshot operationalSnapshot() {
        return operations.snapshot();
    }
}

public class CredentialExecutorFactory implements AppEffectExecutorFactory {
    @Override public String scheme() { return "credential"; }   // config ns: effects.executors.credential.*
    @Override public List<AppEffectExecutor> create(String chainId, Map<String, String> config) {
        return config.containsKey("issuer-url")
                ? List.of(new CredentialIssueExecutor(config)) : List.of();
    }
}
```

Register it via
`META-INF/services/org.yanoproject.x.framework.cardano.api.effects.AppEffectExecutorFactory`
(one line: the factory's fully-qualified name), and add
`META-INF/yano/plugins/com.example.credential.json`:

```json
{
  "schemaVersion": 1,
  "id": "com.example.credential",
  "version": "1.0.0",
  "yanoApi": { "min": 1, "max": 1, "minLevel": 1 },
  "dependencies": [],
  "contributions": [
    {
      "kind": "effect-executor",
      "name": "credential",
      "provider": "com.example.credential.CredentialExecutorFactory"
    }
  ]
}
```

The manifest name must equal its bundle id, and its contribution must match
the ServiceLoader entry and the factory's `scheme()` exactly. For JVM
directory deployment, package the provider and all non-host runtime
dependencies in one self-contained bundle JAR, drop that JAR in the plugin
directory, and configure
`yano.app-chain.effects.executors.credential.issuer-url=...`. Adjacent thin dependency
JARs are separate catalog artifacts, not one bundle. A native deployment must
include and map the manifested bundle at application build time; an existing
native executable cannot load it from the plugin directory.

`effectTypes()` is the authoritative ownership declaration for new executors.
Startup fails before publication if two products declare the same type. The
default empty declaration preserves legacy predicate-based executors, but new
plugins should not rely on discovery order. `operationalSnapshot()` is
optional and defaults to a bounded `UNKNOWN` view; the helper shown above
maintains secret-free fixed counters and age/failure classes without exposing
the connector client.

The framework supplies discovery, finality gating, retries, backoff, the
poison lane, and the result loop — you implement only the one attempt.
Contract: **idempotent on `idHash`**, secrets from config not payloads,
`Confirmed`/`Failed` are definitive, `Submitted` re-polls, throwing means
retry.

Factory schemes are exact and case-sensitive. Sink/effect schemes cannot
contain `.` because the first dot separates the scheme from its configuration
key; signer schemes cannot contain `:` because it separates the key reference.

### 17.8 REST surface

Chain-scoped under `/app-chain/chains/{chainId}/...` (single-chain alias
`/app-chain/...`):

| Endpoint | Purpose |
|---|---|
| `GET effects?fromHeight=&limit=` | emitted effect records (consensus view) |
| `GET effects/{height}/{ordinal}` | one effect + this node's execution status |
| `GET effects/{height}/{ordinal}/proof` | composed record → effects root → historical state-root proof |
| `GET effects/stats` | non-truncated memoized backlog/status/oldest-age plus execution, expiry and latency totals |
| `POST effects/{height}/{ordinal}/requeue` | operator: PARKED/QUARANTINED → PENDING |
| `POST effects/{height}/{ordinal}/cancel?reason=` | operator: cancel an open CHAIN effect |
| `POST effects/claim` | external executor: lease effects |
| `POST effects/{height}/{ordinal}/report` | external executor: report an outcome |

The proof endpoint returns the canonical record CBOR, its ordered Merkle path,
and an MPF proof of `~fx/root/<height>` against that block's historical state
root. Verify it locally with `EffectProofVerifier`, preferably supplying a
state root independently obtained from the certified block at exactly that
emission height:

```java
var lookup = client.effectProof(height, ordinal);
if (lookup.available()) {
    boolean valid = EffectProofVerifier.verifyFor(
            lookup.proof(), stateRootAtEmissionHeight, chainId, height, ordinal);
}
```

An L1 anchor root can be supplied directly only when it anchors that exact
height. For a later anchor, authenticate block H through its threshold
certificate and the certified hash chain to the anchored descendant first;
the MPF proof itself is deliberately against `stateRoot(H)`.

`404` means no such effect/ordinal according to the retained index. `410
EFFECT_PROOF_PRUNED` is an availability signal from this node: its compact
metadata says one or more records needed to reconstruct the path passed
`effects.retention.keep-blocks`. A 410 is not itself a portable proof that the
ordinal existed; only a successfully verified composed proof establishes that.
Archive proofs before that horizon when long-lived portable evidence is
required; a proof already obtained remains verifiable forever.

---

## 18. Troubleshooting

On an application set up with the setup commands, start with
`./yano.sh appchain status <app>` and the
[troubleshooting table](appchain/deployment/configure.md#troubleshooting) of
the setup guide; the items below describe the underlying node.

- **`/status` is your dashboard**: `role`, `tipHeight`, `stateRoot`,
  `poolSize` (pending messages), per-peer connectivity, `anchor` progress,
  sink cursors.
- **Node runs but never votes**: status shows `"role": "follower"` and
  `"memberActiveForNextBlock": false`, and the log warns "this node's key ...
  is not in the genesis member list". The node's key is not a member, so it only
  follows the chain: fix `members` or `signing-key`.
- **Node won't start**: "Unknown app-chain state machine" — wrong
  `state-machine` id or plugin jar not in the plugins directory.
- **Chain-less REST returns 400**: the node hosts more than one chain — use
  `/app-chain/chains/{chainId}/...` (section 8).
- **Messages accepted but no blocks**: check that every node names the same
  `sequencer.proposer`, that `threshold` ≤ member count, and that enough
  members are connected to co-sign. A
  `AppChainStalledEvent` (and warning log) fires when a peer's tip is ahead
  with no local progress for 60s.
- **Submissions return "paused"**: an operator called `/admin/pause` —
  `/admin/resume` re-opens local submissions (section 14).
- **Member behind / fresh member joining**: automatic — it catches up over
  protocol 103 from any connected peer, verifying certificates and state
  roots block by block. For long histories, restore a snapshot first (§14.3)
  (static chains after a membership change: snapshot only, §14.2).
- **Proposer down**: submissions still replicate. A quorum-certified view
  change moves the round to the next member; in the fixed mode that member
  then stays the leader (§14.7). Restart is safe: vote locks are persisted and
  finalized history is immutable.
- **L1 impact**: none — the app protocols are invisible to non-Yano peers
  (capability negotiated in the handshake; a Haskell node simply never
  selects it). Yano's `test-haskell-sync` skill, in the Yano repository, is
  the standard L1 compatibility regression.

## 19. Current limitations

- Permissioned membership is implemented; public/stake-based validator sets,
  slashing, and open participation are not.
- Fixed and L1-clocked rotating proposer modes are implemented. Rotating mode
  is schedule-based, not a general BFT view-change protocol, and anchor-leader
  failover remains an operator action.
- Both static/operator-coordinated and chain-governed membership are
  implemented. Profile governance cannot recover a lost membership-governance
  threshold or bypass membership authority.
- Metadata and threshold-co-signed script anchors are implemented. They commit
  and enforce the anchor chain; they do not by themselves implement a
  domain-specific bridge or withdrawal validator.
- Effect results are member attestations, not independent proof that an
  external system told the truth. Co-attestation policy epochs and a continuous
  independent outcome auditor remain future controls required before claiming
  semi-trusted-member support.
- The Cardano payment executor is a preview/tightly capped-wallet profile; use
  no material funds until the production transaction/reconciliation hardening
  tracked as `FX-002` is complete.
- REST protection is API-key only (section 12); use standard gateway
  infrastructure for mTLS/OIDC.
