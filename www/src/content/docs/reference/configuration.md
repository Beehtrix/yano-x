---
title: "Configuration reference"
description: "Yano X plugins declare their configuration as typed metadata, not as prose. That metadata is what makes appchain config validate and appchain config…"
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/site/reference-configuration.md"
---
Yano X plugins declare their configuration as **typed metadata**, not as prose.
That metadata is what makes `appchain config validate` and
`appchain config explain` work, and it is what this page is generated from at
documentation build time.

Source:
`tooling/devtools/src/main/resources/appchain-dx/v1alpha1/appchain-first-party-metadata.json`.

:::caution[Read the scope column first]
`CONSENSUS_SHARED` means **every member must set the identical value**. A
mismatch diverges the state root and the chain stops finalizing — the same
failure as a mismatched state machine, and just as hard to spot after the fact.

Node-local values — ports, storage paths, credentials, executor placement — are
safe to differ, and generally *should* differ.
:::

## Change policy

| Policy | What it means |
|---|---|
| `GOVERNED_ACTIVATION` | Change only through the supported, approved activation procedure; all members must apply the same committed change. |
| `NEW_CHAIN_REQUIRED` | The value is part of chain identity. Changing it requires a new chain; a YAML edit or generic governance action cannot override that constraint. |

Anything genesis-selected — a commitment profile, a state encoding, a proof
subject descriptor, an enabled state index — falls into this class. See
[Consensus rules for plugins](/plugins/consensus-rules/).

## Coverage

Each property reports how well its constraints are known:

- **`FULL`** — the constraint is verified against the runtime.
- **`PARTIAL`** — derived, but not exhaustively verified. Treat third-party
  plugin metadata as `PARTIAL` unless Yano reports `FULL`, and verify the signed
  metadata and its runtime-manifest binding before trusting it.

## Properties by owner

<!-- catalog:configuration-start -->

### `yano-x-first-party/stdlib`

| Property | Type | Default | Allowed | Scope | Change policy | Description |
|---|---|---|---|---|---|---|
| `yano.app-chain.machines.approvals.on-approved-effect.enabled` | `BOOLEAN` | `false` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Emit one generic deterministic effect when a proposal is approved |
| `yano.app-chain.machines.approvals.on-approved-effect.expiry-blocks` | `LONG` | — | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Generic on-approved effect expiry in app-chain blocks |
| `yano.app-chain.machines.approvals.on-approved-effect.gate` | `STRING` | — | `chain-default`, `app-final`, `l1-anchored`, `zk-settled` | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Finality gate for the generic on-approved effect |
| `yano.app-chain.machines.approvals.on-approved-effect.type` | `STRING` | — | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Exact executor routing type emitted after approval |
| `yano.app-chain.machines.balances.minter` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Optional 32-byte hexadecimal member identity allowed to mint balances |
| `yano.app-chain.machines.kv-registry.value-format` | `STRING` | `raw` | `raw`, `cbor`, `utf8` | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Encoding accepted by the packaged key-value registry state machine |

### `yano-x-first-party/composite`

| Property | Type | Default | Allowed | Scope | Change policy | Description |
|---|---|---|---|---|---|---|
| `yano.app-chain.machines.composite.evidence-capacity-per-block` | `INTEGER` | `8` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Maximum evidence workflows evaluated in one block |
| `yano.app-chain.machines.composite.preset` | `STRING` | `evidence-v1-gated` | `evidence-v1`, `evidence-v1-gated` | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Packaged deterministic composite profile preset |
| `yano.app-chain.machines.composite.profile-governance.max-epochs` | `INTEGER` | `1024` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Maximum retained composite profile epochs |
| `yano.app-chain.machines.composite.profile-governance.min-activation-lag` | `INTEGER` | `20` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Minimum blocks between profile approval and activation |
| `yano.app-chain.machines.composite.profile-governance.proposal-ttl-blocks` | `INTEGER` | `600` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Lifetime of a composite profile proposal |
| `yano.app-chain.machines.composite.profile-mode` | `STRING` | `fixed` | `fixed`, `governed` | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Fixed or governed composite profile evolution |
| `yano.app-chain.machines.composite.roles.maximum-mutation-lifetime-blocks` | `INTEGER` | `1000` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Maximum lifetime of role-governance mutations |

### `yano-x-first-party/eutxo-bridge-cardano`

| Property | Type | Default | Allowed | Scope | Change policy | Description |
|---|---|---|---|---|---|---|
| `yano.app-chain.machines.eutxo.bridge.confirmation-observer-id` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Configured exact stable withdrawal-confirmation observer instance |
| `yano.app-chain.machines.eutxo.bridge.epoch` | `LONG` | `0` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Bridge migration epoch bound into every withdrawal claim |
| `yano.app-chain.machines.eutxo.bridge.max-pending-withdrawals` | `INTEGER` | `1024` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Maximum committed pending withdrawal claims |
| `yano.app-chain.machines.eutxo.bridge.max-withdrawal-lovelace` | `LONG` | `45000000000000000` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Hard per-claim lovelace withdrawal limit |
| `yano.app-chain.machines.eutxo.bridge.observer-id` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Configured exact vault-deposit observer instance |
| `yano.app-chain.machines.eutxo.bridge.vault-address` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Exact Cardano vault address accepted by the EUTxO ledger |
| `yano.app-chain.machines.eutxo.bridge.vault-script-hash` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Pinned 28-byte bridge vault script hash |
| `yano.app-chain.machines.eutxo.bridge.withdrawal-address` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | L2 sink address whose signed outputs become irrevocable withdrawal claims |
| `yano.app-chain.machines.eutxo.bridge.withdrawals-paused` | `BOOLEAN` | `false` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Fail-closed consensus switch for new withdrawal claims |
| `yano.app-chain.observers.bridge-deposits.type` | `STRING` | `eutxo-vault-deposit-v1` | `eutxo-vault-deposit-v1` | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Exact accepted-vault deposit observer type |
| `yano.app-chain.observers.bridge-withdrawals.type` | `STRING` | `eutxo-withdrawal-confirmation-v1` | `eutxo-withdrawal-confirmation-v1` | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Exact stable Cardano withdrawal-confirmation observer type |

### `yano-x-first-party/eutxo-ledger`

| Property | Type | Default | Allowed | Scope | Change policy | Description |
|---|---|---|---|---|---|---|
| `yano.app-chain.machines.eutxo.bridge.params.fallback-delay-slots` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis fallback arming delay in L1 slots (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.fee-basis-points` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis basis-point executor bounty (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.fee-flat-lovelace` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis flat executor bounty (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.min-withdrawal-lovelace` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis minimum withdrawal payout (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.rooting-blocks` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis rooting cadence in L2 blocks (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.rooting-seconds` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis rooting cadence in seconds (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.bridge.params.soft-batch-cap` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Genesis soft settlement batch cap (governed thereafter) (ADR-UTXO-009, v3 profiles only) |
| `yano.app-chain.machines.eutxo.expected-profile-digest` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Expected digest of every consensus-relevant EUTxO profile field |
| `yano.app-chain.machines.eutxo.genesis.address` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Testnet address receiving the first no-real-funds genesis allocation |
| `yano.app-chain.machines.eutxo.genesis.inline-datum-hex` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Optional canonical lowercase Plutus datum CBOR for genesis output zero |
| `yano.app-chain.machines.eutxo.genesis.l2-address` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Key-controlled L2 address registered without creating virtual funds |
| `yano.app-chain.machines.eutxo.genesis.l2-key-epoch` | `LONG` | `1` | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Initial consensus key epoch for the registered L2 Jubjub key |
| `yano.app-chain.machines.eutxo.genesis.l2-public-key` | `STRING` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Lowercase 32-byte Jubjub public key registered for the initial L2 address |
| `yano.app-chain.machines.eutxo.genesis.lovelace` | `LONG` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Positive no-real-funds lovelace allocated to genesis output zero |
| `yano.app-chain.machines.eutxo.profile` | `STRING` | `yano-eutxo-v2-plutus-v3` | `yano-eutxo-v1`, `yano-eutxo-v2-plutus-v3`, `yano-eutxo-v3-bridge-settlement` | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Pinned deterministic EUTxO ledger profile |

### `yano-x-first-party/evidence-registry`

| Property | Type | Default | Allowed | Scope | Change policy | Description |
|---|---|---|---|---|---|---|
| `yano.app-chain.machines.evidence-registry.issuers` | `STRING_LIST` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Member public keys allowed to issue evidence |
| `yano.app-chain.machines.evidence-registry.notification-expiry-blocks` | `LONG` | `0` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Evidence notification effect expiry in app-chain blocks |
| `yano.app-chain.machines.evidence-registry.notify-senders` | `STRING_LIST` | — | — | `CONSENSUS_SHARED` | `NEW_CHAIN_REQUIRED` | Member public keys allowed to emit notifications |
| `yano.app-chain.machines.evidence-registry.storage-expiry-blocks` | `LONG` | `0` | — | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Evidence storage effect expiry in app-chain blocks |
| `yano.app-chain.machines.evidence-registry.storage-gate` | `STRING` | `app-final` | `app-final`, `l1-anchored`, `app_final`, `l1_anchored` | `CONSENSUS_SHARED` | `GOVERNED_ACTIVATION` | Finality gate required before evidence storage execution |

<!-- catalog:configuration-end -->

## Host configuration

The properties above are the ones **Yano X plugins** own. Core app ledger
configuration — chain id, members, threshold, sequencing, block cadence,
storage, API authentication, anchoring, effects caps, retention — belongs to the
app-chain framework and is documented in
[section 7 of the app ledger user guide](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md).

Frequently needed host values:

| Property | Notes |
|---|---|
| `yano.app-chain.chain-id` | 1–128 valid UTF-8 bytes. One group of participants = one chain id. |
| `yano.app-chain.state-machine` | The selected machine or profile id. Consensus-shared. |
| `yano.plugins.directory` | Where bundles are loaded from. **Not** `yaci.plugins.directory`. |
| `yano.app-chain.storage.path` | Authoritative app-chain RocksDB root, default `appchain-chainstate`, process-relative and separate from `yano.storage.path`. Environment: `YANO_APP_CHAIN_STORAGE_PATH`; concurrently running nodes need distinct values. |
| `yano.plugins.required` | Bundle ids activated from the host class path regardless of `yano.plugins.enabled`; the integrated distribution sets the X root `org.yanoproject.x.app-ledger`. |
| `yano.app-chain.effects.*` | Enablement and deterministic caps. All consensus-shared — see [Effects](/concepts/effects/). |
| `yano.app-chain.anchor.*` | Anchor leader only — see [Cardano anchoring](/concepts/anchoring/). |
| `yano.app-chain.message.enforce-sender-seq` | Consensus-visible when on; all members must agree. |

### Storage tiers

Each node chooses how much history it keeps. The tier is node-local and never
part of the chain identity, so members of one chain may use different tiers. These settings are per chain, and a change takes effect at
the next start.

| Property | Default | Values and rules |
|---|---|---|
| `yano.app-chain.storage.tier` | `archive` | `archive`, `prune-proofs` or `prune-history`. Any other value is refused at startup. |
| `yano.app-chain.storage.archive-peers` | — | Comma-separated archive nodes for this chain, such as `http://archive-1:7070`. The node does not fetch from them; the list tells operators where the full history is. Without one, a `prune-history` node logs a warning at start and reports it in its status under `storage.warnings`. |
| `yano.app-chain.state.proof-pruning.retain-heights` | `2000` in `archive`, `10000` in the other tiers | Heights, a positive integer. The trie-version window behind the tip, in every tier. MPF state only. |
| `yano.app-chain.state.proof-pruning.interval-seconds` | `3600` | Seconds, a positive integer. The delay between trie-version prune passes. After a start, the first pass runs this long after the last completed pass, and at least 60 seconds (or the interval, if shorter) after the start. |
| `yano.app-chain.state.proof-pruning.mark-threads` | `2` | Workers, 1 to 16. How many workers read retained trie nodes in parallel during a prune pass. More workers finish the pass sooner and raise the disk's random-read IOPS while it runs, which blocks and proofs share. |
| `yano.app-chain.retention.keep-blocks` | `10000` | Blocks. In `prune-history`, block bodies, message ids and outcome records are kept for this many blocks below the last anchored height. A negative value counts as `0`. The history pass runs every 30 seconds. |
| `yano.app-chain.storage.history.queue-max-mb` | `16384` | MiB, a positive integer. In `archive`, the bound of the queue of state write records. A height whose record would take the queued bytes above it is not captured: it becomes a gap with a skip note in the status. |
| `yano.app-chain.storage.history.min-free-mb` | `4096` | MiB, `0` or more. In `archive`, a height is not captured while the ledger volume's free space, sampled once a second, is below this plus the record's size, or while the sample is stale. |
| `yano.app-chain.storage.history.max-record-mb` | `64` | MiB, 1 to 1,024. In `archive`, a block's write record larger than this is not captured. Lowering it below the size of records already sealed makes the folder refuse those heights (`DEGRADED`) until it is raised again. |
| `yano.app-chain.storage.history.dir` | `<ledger path>-history` | The directory of the sealed state history archive. Segments are written under `segments/`, snapshots under `snapshots/`, and `appchain history verify` writes its markers under `markers/`. |
| `yano.app-chain.storage.history.segment-heights` | `10000` | Heights, 1 to 100,000. In `archive`, the oldest queued range is sealed into a segment (canonical CBOR records in ZSTD chunks of at most 16 MiB) once it holds this many heights. The limit keeps a segment's manifest well under the 64 MiB a store reader accepts. |
| `yano.app-chain.storage.history.segment-max-mb` | `512` | MiB, a positive integer. In `archive`, the oldest queued range is also sealed once it holds this many MiB of write records; a segment holds at most this much. |
| `yano.app-chain.storage.history.segment-max-seconds` | `900` | Seconds, a positive integer. In `archive`, the oldest queued range is also sealed once its oldest height has been queued this many seconds. |
| `yano.app-chain.storage.history.snapshot-every-heights` | `100000` | Heights, a positive integer. In `archive`, a snapshot of the whole state is folded from sealed segments at every multiple of this height. A historical query replays up to this many heights above its snapshot; with a large live state it may be lowered to shorten queries, at the cost of more folds. Each snapshot's manifest lists every per-block entry part below it, so the manifests a store keeps grow with the square of chain age: about 2.8 GB over ten years at one block a second at the default, about 560 GB at 5,000 (`adr/benchmarks/076-m8/T22-T23-T4.md`). A manifest grows by about 285 B per entry part (about 570 B per snapshot at the default, which writes two parts a fold, and about 285 B at 5,000), and must stay under the 64 MiB manifest read cap: snapshots since genesis × bytes per snapshot. |
| `yano.app-chain.storage.history.snapshot-keep` | `2` | A positive integer. In `archive`, the newest this many snapshots not marked bad are kept, with the newest snapshot `appchain history verify` verified and the base it was folded from, and, when the segments do not reach back to height 1, the oldest good snapshot. Other snapshots folded on this node are deleted, including ones marked bad. A snapshot copied in from elsewhere is a sole copy: it follows `local-retention`. |
| `yano.app-chain.storage.history.stores` | none | Comma-separated aliases of `state-publication-stores.<type>.targets.<alias>` targets. In `archive`, sealed segments and snapshots are uploaded to every one, each file verified before the upload is recorded. Only stores that list and read back their objects qualify: an `s3` target with `endpoint`, `bucket`, `access-key-file` and `secret-key-file`, or a `file` target with a `directory`. Any other (an `ipfs` target, a read-only `s3` target), or a `file` target whose directory holds the archive directory or lies inside it, stops the start with a message naming this setting. Each store is listed again every 10 minutes. |
| `yano.app-chain.storage.history.local-retention` | `all` | `all`, a number of heights, or a duration (`30d`, `12h`, or ISO-8601 such as `P30D`). How long a segment, or a snapshot not folded here, stays on local disk once every store in `stores` holds it: older than this many heights below the tip, or committed longer ago than the duration. Immediately before the delete, every store's copy is read back and compared by size and SHA-256 with the local one; any difference keeps the local copy. `all` keeps everything locally. Without stores nothing of this kind is deleted, whatever the value. A segment newer than the newest verified snapshot, and the newest segment, stay in any case. |
| `yano.app-chain.storage.history.upload-max-mbps` | none | Megabits per second, a positive integer. Caps the uploader's average rate (bytes sent plus bytes read back to verify); unset, no limit. |
| `yano.app-chain.storage.history.public-url` | none | An `http` or `https` URL where `appchain history serve` answers for this chain. When set, `410 STATE_PRUNED` answers, and `410 PRUNED` answers of a node that stripped bodies into its archive, name it as `archiveUrl`. |
| `yano.app-chain.storage.history.archive-bodies` | `false` | `true` or `false`; `archive` tier of an MPF chain only, otherwise the start stops. Seals each height's messages into a body part of its segment and strips old message bodies from the ledger (ids, outcome records, indexes and message stubs stay), only below the newest L1-confirmed anchor less `retention.keep-blocks`, every sink and the cutover hold, and only heights whose segments this node checked against its own blocks and every store in `stores` returned with matching checksums. At most 1,000 blocks or about 250 ms per retention tick. Without a store nothing is stripped and the archive is `DEGRADED`. After a strip the bodies exist only in the stores, the node serves no catch-up below its body cursor, and it does not start again as plain `archive` or `prune-proofs`. |

What each tier keeps:

| Tier | Trie versions | Block bodies | Message ids | Outcome records and lookup index |
|---|---|---|---|---|
| `archive` | window plus anchored versions | all | all | all |
| `prune-proofs` | window plus anchored versions | all | all | all |
| `prune-history` | window plus anchored versions | window | window | window |

- `archive` is the default. It keeps every block, so it serves catching-up
  peers from genesis, and it records each committed block's state writes (its
  write record) in a bounded queue for the state history archive (ADR-076).
  Capture is skipped for a height, which the status reports as a gap, when the
  queue or the disk is near its limit; it resumes once the queue is below half
  its bound and free space is above `min-free-mb` plus 25 %.
- `prune-proofs` also keeps every block and serves catching-up peers from
  genesis, with a wider default trie window and no write records.
- `prune-history` serves catch-up only above its history window. Name an
  archive in `storage.archive-peers`.
- Every tier keeps the trie version of every anchored height from the latest
  L1-stable anchor on.
- A `classic-jmt` chain keeps every trie version in every tier, and records
  no write records; its status says so.
- A chain without anchors prunes no block history; trie versions are still
  pruned.
- L1 epoch observers require `archive`.

The tier is checked against the store at startup. A node that stripped bodies
or dropped message ids or outcome records does not restart as `archive` or
`prune-proofs`; pruned trie versions alone do not block either. `prune-history`
accepts any store. Pruned history is never restored in place: it comes back
only from an archive.

On a node set up with `join`, a value given in the draft with `--setting`
starts in `config/node.yaml`; otherwise the default applies. Change them in
`config/local.yaml`, under the chain's item of `yano.app-chain.chains` (in the
order of `apps/chain-indexes.json`), nesting every part of the key:

```yaml
yano:
  app-chain:
    chains:
      - storage:
          tier: prune-history
          archive-peers: http://archive-1:7070
        retention:
          keep-blocks: 10000
        state:
          proof-pruning:
            retain-heights: 10000
```

Queries outside a node's windows answer `410` with `STATE_PRUNED` or
`PRUNED`; see [the REST API](/reference/rest-api/#pruned-history). For
the full rules, see
[section 13 of the app ledger user guide](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#13-compliance-auditevidence-export-retention--pruning).

## Working with configuration safely

```bash
# Check an application's draft, member card or sealed file.
./yano.sh appchain inspect <app>.chain

# What one property means: owner, type, default, scope, and change policy.
./yano.sh appchain config explain yano.app-chain.block.max-bytes
./yano.sh appchain config explain --format json yano.app-chain.block.max-bytes

# The values a node would resolve from its files, with secrets redacted.
./yano.sh appchain config effective --mode resolved \
  --config yano-node/config/consensus.yaml \
  --config yano-node/config/node.yaml \
  --config yano-node/config/local.yaml --show-sources

# Check that every member is online and reports the same genesis identity;
# compare the Plugins: and Cardano: lines with the other members.
./yano.sh appchain status <app>
```

`config explain` takes one property and no file. Add
`--metadata <descriptor|plugin.jar>` to explain a property that a plugin
declares. It prints `UNKNOWN_PROPERTY` and the nearest known key for a
misspelling. `config effective` reads only the files you pass with `--config`,
in order, with later files winning; environment variables and system
properties are left out unless you add `--include-environment` or
`--include-system-properties`.

For an application set up with the setup CLI, edit only the setup draft
before `seal`. The sealed `<app>.chain` file and the node configuration that
`join` writes under `yano-node/config/` (`consensus.yaml` and `node.yaml`) are
derived output. The exception is `yano-node/config/local.yaml`: `join` creates
it and never rewrites it, so put this node's own `NODE_LOCAL` settings there,
such as connector endpoints. Its values win over `node.yaml`, and `start`
refuses it if it sets any key the sealed `consensus.yaml` sets.

### Secrets

Five secret classes, five blast radii — keep them separate:

1. member signing keys,
2. business-actor keys,
3. API keys,
4. effect and connector credentials, and
5. anchor wallet funds.

Never place a credential in consensus-shared configuration or in a replicated
effect payload — both are visible to every member and provable to anyone holding
a proof. Use node-local overlays (`config/local.yaml` for a node set up with
`join`) or a secret provider, and refer to secrets by documented
environment-variable or provider names only.

For private per-node connector configuration on a node set up with the setup
commands, use that node's `<node-dir>/config/local.yaml`. The tool creates it
at `join` and never rewrites it, and its settings win over `config/node.yaml`.
It cannot change sealed consensus settings: `start` refuses a `local.yaml` that
sets one. After editing it, restart the node with
`./yano.sh appchain stop --node-dir <dir>` and `start --node-dir <dir>`. See
[Set up an application](/deployment/configure/).
