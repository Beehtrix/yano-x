# Composable State Machines and Portable Proofs

This guide is the supported application-development model introduced by ADR-031. A deployable
application is always an `AppStateMachine`, whether it runs one stock machine, assembles several
machines, or directly uses reusable transition capabilities.

## Choose the smallest reusable layer

| Need | Use | Why |
|---|---|---|
| One stock data model | Standalone stock `AppStateMachine` | Minimal configuration and audit surface |
| Several stock models with routed topics | `ComposableAppStateMachine` | One normal state machine with isolated namespaces |
| Custom rules around one stock mutation | A `TransitionCapability` inside a custom `AppStateMachine` | Reuses deterministic business logic without inheriting a lifecycle |
| Reusable actor/role authorization | `RoleAuthorizationCapability` | One verifier and one-use consumption plan shared by applications |
| Independent message finalization | `MessageInclusionProof` / `PortableProofBundle` | Proves the message id against a certified block's messages root |
| Independent application fact | `StateProofSubject` plus a state proof | Derives and decodes the exact authenticated physical key |
| Cardano validator consumption | MPF plus `MpfProofConverter` / `MpfOnChainVerifier` | Bounded normalized inclusion proof tied to an anchor reference input |

## Standalone application

Select a stock machine ID in the chain configuration. The runtime calls the single deterministic
entry point:

```java
void apply(AppBlockExecutionContext context,
           AppStateWriter writer,
           AppEffectEmitter effects)
```

The context contains the finalized app block and accepted, position-preserving L1 observations.
It never exposes a live ledger database, clock, network, filesystem, or historical-state handle.
Stock ordered-log, document-trail, key/value, and other machines delegate their mutations to the
same transition capabilities available to custom applications.

## Composed application

`ComposableAppStateMachine.builder(...)` registers ordinary `AppStateMachine` instances. The
result is itself an `AppStateMachine`; there is no second component lifecycle SPI. Each descriptor
commits the component generation, namespace, routes, query surface, effect ownership, limits, and
observer subscriptions into the composite profile.

```java
AppStateMachine application = ComposableAppStateMachine
        .builder("shipment-application", context, "shipment-profile", "1.0.0")
        .machine(orderDescriptor, orderLog)
        .machine(documentDescriptor, documentTrail)
        .workflow(shipmentReleaseWorkflow)
        .build();
```

The builder routes restricted execution contexts to children while preserving original global
message indexes. Component writers/readers are namespaced. Cross-component behavior belongs in an
explicit workflow or in a custom machine using transition capabilities; a child must not derive a
sibling's physical key and access it directly.

## Capability-level reuse

A `TransitionCapability<C, F>` is a pure decision function over a decoded command, explicit facts,
and a bounded `TransitionContext`. It returns either a rejection or a `TransitionPlan`. Planning
does not mutate state. The owning application validates all plans first, then applies their ordered
state mutations and effect intents atomically.

Use this layer when a custom application needs stock semantics but a different message schema or
workflow. Available kernels include ordered-log message recording, document-trail, key/value, and
the consolidated actor/role authorization decision path. Application bindings still own semantic
coverage, replay keys, and receipt meaning.

## Off-chain proof verification

The proof endpoint returns only the certified, profile-tagged `StateProofEnvelope` baseline. A
proof includes the exact commitment identity, finalized height/root, block hash, native proof,
block header, and finality certificate. Historical lookup succeeds only at retained heights; use
`oldestProvableHeight` to distinguish an unknown fact from pruned proof material.

Verification has an explicit trust boundary:

1. `ProofVerifier.verifyInternalConsistency(proof)` checks only proof math against the root carried
   by the same response. It does not authenticate that root.
2. `ProofVerifier.verify(proof, TrustedStateRoot)` additionally pins chain, genesis, profile,
   fingerprint, height, and root obtained independently.
3. `ProofVerifier.verifyCertified(proof, FinalityTrustContext)` authenticates the finalized block
   with pinned genesis, profile, member/threshold policy and height-specific consensus-context
   digest. Resolve the digest independently from trusted configuration and membership history;
   never copy it from the untrusted response. API level 8 supplies the complete block-v3 header
   (including view, context, proposer and justification digest). Verification uses the shared
   `AppBlockHeader` COMMIT digest; obsolete headers and bare-block-hash signatures fail closed.
4. `PortableProofBundle` can combine a messages-root proof, optional supplied signed message, and
   an optional typed state fact. It deliberately reports that data availability is not proven.

Use `ProofSubjects` instead of manually constructing storage keys. It provides release-matched
subjects for finalized messages, document heads, authenticated-map entries, approval outcomes,
epoch protocol parameters/stake records, and composite profiles.

Classic `jmt-blake2b256-v1` is an off-chain proof profile. Its versioned proofs and pruning
watermark are supported by the client, but configuration rejects it when
`state.l1-proof-consumption-required=true`.

MPF reachability pruning follows the node's storage tier (ADR-071 D9, `storage.tier`; see the
[user guide](../APP_CHAIN_USER_GUIDE.md) §13). It is node-local and does not change the commitment
identity. Every tier prunes trie versions outside its window: `archive` (the default, a 2,000-height window) keeps
every block and records each block's state writes for the state history archive (ADR-076), `prune-proofs` (a
10,000-height window) keeps every block, and `prune-history` also prunes block history:

```yaml
storage:
  tier: prune-proofs
state:
  proof-pruning:
    retain-heights: 10000
    interval-seconds: 3600
```

The node retains every root in the configured contiguous height horizon, advances
`oldestProvableHeight` before destructive work, and verifies each retained root after the sweep. The
pass runs in the background: blocks, reads and proofs do not wait for it. Disk space comes back as
RocksDB's automatic compaction processes the deletes, so the MPF column family shrinks after the pass
completes, not at its end. A failure disables further pruning for that runtime generation and
is reported under `stateCommitment.proofPruning`; consensus continues. A pass that cannot read the
anchored heights it must keep (below) is deferred instead: it prunes nothing, `deferred` says why,
and the next pass tries again. Cardano History is
append-only, so a recent retained root still proves facts from older epochs even when the node no
longer generates a proof against an older anchor height. Already-issued proofs remain verifiable.

Pruning also keeps the trie version of **every anchored height from the latest L1-stable anchor on**
(ADR-071 I14), in addition to the window: the stable anchor and every pending anchor, which is whatever an
L1 rollback can restore. The L1-stable anchor height is the highest app height covered by an anchor confirmed
at least `l1.stability-depth` L1 blocks below this node's tip, the same frontier the `L1_ANCHORED` effect gate
uses; the anchored heights come from the node's confirmation journal (256 entries). Until an anchor is
L1-stable, every anchored height in the journal is kept. Only anchored versions are pinned, not every version
since the stable anchor, so a stalled anchor does not grow the store without bound. Proofs against the
anchor L1 references, which claim and exit proofs target, stay servable on every node in every tier.
Operator pruning through `AppChainGateway.pruneStateProofsBefore` keeps the same versions. The status reports
the stable height and the kept versions under `stateCommitment.proofPruning` (`stableAnchorHeight`,
`pinnedHeights`) and `storage.pinnedHeights`. A pin cannot bring back a version that was already pruned.

A state machine can also name a **proof-retention floor** (`AppStateMachine.proofRetentionFloor`, read
from committed state before every prune). While it names one, pruning keeps every proof from that
height onward, on top of the settings above, for the scheduled pass and operator pruning alike: a
floor at or below 0 keeps everything, a floor below what was already pruned is a no-op, and a floor
that cannot be read keeps everything for that pass. It is node-local, like the rest of pruning: it
never enters consensus, the chain identity or the settings digest, and the default names none. The
status reports it as `retentionFloor`. The asset-payments ledger names the frozen height once it has
recorded exit mode (ADR-059 D8g §7), so nodes keep serving every proof the user exits prove under the
frozen root. Everything from the frozen height on is kept, not only that height: after the freeze the
ledger refuses every intent, reservation and credit, so the state kept above it stays bounded.

## MPF proof verification in a Cardano validator

The on-chain path is intentionally MPF-specific:

1. Configure `mpf-blake2b256-v1`, its exact `state.format-fingerprint`, a fresh 32-byte
   `state.genesis-id`, and `state.l1-proof-consumption-required=true` at chain genesis.
2. Fetch the typed state proof at the anchored height and convert it with `MpfProofConverter`.
   Conversion verifies the native `mpf-proof-wire-v1` proof and enforces on-chain bounds.
3. Supply the normalized proof and semantic claim to the application validator.
4. The validator uses `MpfOnChainVerifier` and reads exactly one configured state-thread reference
   input at the anchor script address.
5. It matches chain genesis, application ID, commitment profile, format fingerprint, physical key,
   and reconstructed root before interpreting the value.

The release anchor datum also binds chain ID, height, block hash, members, and threshold. A proof
against a root supplied only by the redeemer is not authenticated and must be rejected.

## Historical L1 epoch facts

ADR-028 builds on the replay-safe ADR-031 execution boundary. An epoch observer reads an ephemeral,
epoch-pinned L1 view asynchronously after the first block of a new epoch, emits canonical claims,
and the application consumes only claims sequenced into an app block. The live ledger handle is
never available inside `apply`. Protocol parameters, stake `[coin,poolHash]`, proposal lifecycle,
and DRep voting stake are independently selectable stdlib components.

Large immutable epoch datasets may opt into the generic authenticated-snapshot capability. Their
small descriptors remain in primary app-chain state while each dataset has an independently
archivable MPF or JMT root. See [Authenticated snapshots](AUTHENTICATED_SNAPSHOTS.md) for storage,
proof, endpoint, retention, and operational details.

## Testing checklist

- Run the same command standalone and composed; compare decisions, writes, effects, and roots.
- Test multi-write rejection to prove no partial state/effect application.
- Test namespace, route, query, observer, and effect-ownership isolation.
- Test restart, rollback/replay, snapshot restore, follower catch-up, and root agreement.
- Test proof inclusion, exclusion/tombstone, profile substitution, historical retention boundary,
  finality substitution, and anchor identity substitution.
- For on-chain MPF consumers, mutate every claim/key/value/fold/root/profile/anchor field and keep a
  published execution-budget vector.


Certified proof verification requires a release-matched version-3 header. Pin the
consensus-context digest in `FinalityTrustContext` together with the chain,
profile, genesis, member keys, and threshold. Obtain this digest from the reviewed
consensus configuration or another independently trusted source, not from the
proof being verified. The SDK uses Yano's shared header codec and domain-separated
commit digest; a signature over the raw block hash is not a current commit certificate.
