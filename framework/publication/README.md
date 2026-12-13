# Published app-chain state

The pure library behind ADR-059's `published` data-availability mode: the formats of
published state, their canonical codecs, the disclosure rules, in-house IPFS CIDs,
the pre-hashed MPF trie and a rebuild client. It needs no node, so the exit app,
wallets, auditors, the QA tool and a future ZK ledger use the same code as the node.

## Artifact

`org.yanoproject.x:yano-x-appchain-publication` (`library`).

## Key contents

Package `org.yanoproject.x.framework.publication`; the formats are specified in
[`state-publication-v1.cddl`](src/main/resources/state-publication-v1.cddl).

- `ChangeSets`, `ChangeSetHeader`: `state-change-set-v1`, the entries between two
  anchored roots, written and read as streams.
- `Checkpoints`, `CheckpointManifest`: `state-checkpoint-v1`, the whole state as a
  manifest plus path-range parts cut deterministically at 1 GiB.
- `StateEntry`: full `[0, key, value]`, redacted `[1, path, valueHash]` and delete
  `[2, path]` entries.
- `DisclosureRules`: the canonical, sorted disclosure array and rule evaluation,
  composite component keys included.
- `PublicationPointerV1`: the label-7015 pointer and its checkpoint attestation.
- `UnixFsCid`, `ObjectDigest`: a CID that equals Kubo's (golden vectors from Kubo
  0.9.1 up to 4 GiB), and the blake2b-256 content hash L1 pins.
- `PrehashedTrie`: an MPF trie loaded as `put(path, valueHash)`, whose roots and
  proof wires equal a normal trie's.
- `RebuildClient`: walks the anchor thread back, checks every object's bytes against
  L1, loads the latest attested checkpoint (or the empty trie), applies the change
  sets and compares roots. L1 and the stores are interfaces the caller supplies.

## Dependencies / boundaries

`framework/api` and the cardano-client MPF library; BouncyCastle (already on the MPF
library's runtime path) for streaming blake2b-256. No Quarkus, RocksDB, store client
or node runtime. `framework/core` exports through these codecs.

## Build & test

```bash
./gradlew :framework:publication:check
```
