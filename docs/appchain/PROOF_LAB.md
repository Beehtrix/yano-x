# App-chain Proof Lab

The generic console exposes **Operations**, **Capabilities**, and **Proofs**. Proofs has four
workflows: **Message**, **State**, **Import and verify**, and **Advanced**. The first two describe a
fact in application language; Advanced retains the physical-key diagnostic endpoint.

## What each result means

Keep these statements separate:

| Result | Meaning |
|---|---|
| Message inclusion | The message ID is a leaf under one app block's `messagesRoot`. |
| Finality certificate | A caller-pinned membership threshold signed the block. |
| Authenticated block record | Finalized state contains `[height, messagesRoot, messageCount]`. |
| State recording | The application wrote a typed fact under its canonical state key. |
| Anchor binding | A trusted Cardano output commits the selected application identity/root. |
| Claim satisfied | The proof-carried canonical value satisfies the selected bounded predicate. |
| Locally retained | This node has the bytes now; durable availability remains `NOT_PROVEN`. |

A proof that reconstructs the root is only `INTERNAL_CONSISTENCY_ONLY` until the root is pinned by
the caller, a pinned finality policy, or an independently checked Cardano script output. A
node-reported anchor is labelled `NODE_CONFIRMED_L1_REFERENCE`, not independently trusted L1 truth.

## Operator guide

Every chain writes one permanent entry per block (`state-index:finalized-block-messages-v1`). There is
no setting: the core kernel writes it on every block, after the block's outcome step, and nothing
changes or deletes it. The key and value are:

```text
entryKey(H) = "~yano/finalized-block-messages/v1/block/" || uint64-be(H)
entry(H)    = [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]
```

`messagesRoot` and `messageCount` are header H's message tree; `outcomesRoot` and `outcomeCount`
commit the block's outcome records (32 zero bytes and 0 when it has none); `timestampMs` is header
H's timestamp; `parentStateRoot` is header H−1's state root (the genesis state root for H = 1). The
key binds the height, so the value carries none, and every verifier derives the key from the height
it checks. The entry format is part of the chain's state identity: a database written with another
format fails startup.

The key is 48 bytes and the canonical value 115–121 bytes, depending on integer widths: about
165–170 logical bytes per block before MPF/JMT nodes and RocksDB amplification. The raw-key/value
projection is approximately:

| Block interval | Entries/day | Raw logical growth/day |
|---|---:|---:|
| 1 second | 86,400 | 14 MiB |
| 5 seconds | 17,280 | 2.8 MiB |
| 20 seconds | 4,320 | 0.7 MiB |

Capacity planning must measure backend node amplification, compaction, snapshots, and retained proof
history on the intended workload. Monitor `oldestProvableHeight`; a pruned proof is unavailable, not
evidence that the fact was absent.

## Application-author guide

Implement `ProofSubjectProvider` next to the module that owns the canonical key and value codec.
Each descriptor is closed data: coordinates, fact fields, claims, completeness, verification targets,
retention hints, and fixed bounds. Put its `descriptorDigest` in the capability manifest. The runtime
activates the provider only when subject ID, version, component ID, and digest all match.

Resolution must be deterministic and side-effect free. Derive the canonical key from normalized
coordinates, decode only the value carried by the verified proof, and evaluate only declared claims.
Do not expose a business-level absence predicate unless a marker, paired subject, or authenticated
snapshot descriptor proves dataset completeness.

Stock v1 subjects cover finalized block messages, finalized message records, balances, registry
entries, document heads, basic approval outcomes, authenticated-map entries, actor roles, role
approval outcomes, and composite profile markers. Composite subjects are automatically rebound to
their component namespace and get component-qualified IDs.

## Plugin-author guide

A plugin may return data-only providers from `AppStateMachine.proofSubjectProviders()`. It cannot
inject JavaScript, HTML, styles, URLs, expressions, or code locations into the console. Startup
rejects undeclared subjects, descriptor digest mismatch, collisions, excessive descriptor counts,
duplicate coordinates/claims, oversized fields, and hostile presentation text. Plugin lifecycle
callbacks remain isolated by the existing plugin facade.

## Independent-verifier guide

For `appchain-message-proof-v1`, discard `verification`, recompute the binary message path, bind the
message ID/content, verify the authenticated block record or signed block segment, pin membership and
commitment identity, then independently resolve the Cardano thread-token output when L1 authenticity
is required. Availability is always a separate observation.

For `appchain-state-claim-proof-v1`, discard `verification` and presentation fields. Match the
descriptor digest to release-matched code, rederive the logical and physical key from coordinates,
verify MPF/JMT against the caller's exact identity/root/height, decode the proof-carried bytes, verify
completeness when required, and evaluate the claim. A false claim over an authentic proof is rejected.

The server endpoints are:

```text
GET  /api/v1/app-chain/chains/{chain}/proof-subjects
POST /api/v1/app-chain/chains/{chain}/proof-subjects/{subject}/proof
POST /api/v1/app-chain/chains/{chain}/proof-subjects/{subject}/package
POST /api/v1/app-chain/chains/{chain}/proof-subjects/{subject}/onchain-export
GET  /api/v1/app-chain/chains/{chain}/messages/{messageId}/proof-package
```

The browser recomputes compact message paths and normalized MPF exports. Java clients use
`MessageProofVerifier` and `StateClaimProofVerifier`. JMT subjects are explicitly off-chain only.

## Cardano-validator guide

`BlockMessageRootAnchorValidator` is the reference nested MPF validator. It selects the unique
expected anchor thread-token output, checks script/application/genesis/profile/fingerprint binding,
derives the entry key on-chain from the claimed height
(`"~yano/finalized-block-messages/v1/block/" || uint64-be height`), verifies the MPF inclusion of the
entry value at that key, strictly decodes the canonical seven-field entry, takes `messagesRoot` and
`messageCount` from it, then verifies the bounded Blake2b-256 binary message path. The claim carries
no key: `[entryProof [value, leafSuffix, folds], height, messageId, messageIndex, siblings]`.

The entry sits under the reserved `~yano/` prefix. The framework writes it after the application
transition and the outcome step; application state writes under that prefix are refused.

With certificate evidence instead of a block-record proof, `MessageProofVerifier` accepts the evidence
only when its first block, the one carrying the message, has the inclusion proof's height, messages
root and message count.

Released bounds are 256 key bytes, 8 KiB value bytes, 32 MPF folds, 10,000 messages, and 14 binary
path levels. Odd message levels duplicate the final leaf and the sibling must equal the current node.
The export endpoint verifies native MPF before normalization and labels output
`NOT_YET_EXECUTED_ON_CHAIN`; transaction construction and evaluation must still enforce the target
network's current size/CPU/memory limits.

Two more on-chain libraries read the same entry, through the same anchor check
(`MpfAnchorLib.acceptedAnchorState`, v1 and v2 anchor datums):

- `BlockOutcomeOnChainVerifier` proves an application outcome. The claim carries the entry proof, the
  height, and the record's fields (`ordinal`, `source`, `lookupKey`, `body`) with its list path, one
  `[side, sibling]` step per level (0 left, 1 right, 2 pass-through with an empty sibling). The script
  encodes the canonical `OutcomeRecordV1` itself, folds the path with the outcome list rule (an odd last
  node passes through), binds the root to the domain `yano:ox:list-root:v1` and to the entry's
  `outcomeCount`, and compares it with the entry's `outcomesRoot`. The calling validator compares
  `source` and `lookupKey` with its parameters; `BlockOutcomeAnchorValidator` fixes both as parameters.
- `HistoricalStateOnChainVerifier` proves a key's value, or its absence, at a past height H: the MPF
  inclusion of `entry(H+1)` under the anchored root gives `parentStateRoot = stateRoot(H)`, and a second
  MPF proof checks the key under that root. Generate the `entry(H+1)` path from the anchored height's
  trie version, not from the tip: a path generated at the tip folds to the tip's root.
  `HistoricalStateAnchorValidator` fixes the state key as a parameter.

Measured through the reference validators against a 20,000-account state (12-level message and outcome
paths), each verifier uses about 4% of the transaction CPU limit and 9–10% of its memory limit
(`EntryVerifierBudgetTest`). An outcome body of the full 16,384 bytes fits the execution units but not the
16,384-byte transaction size, so a validator that acts on such a record needs a smaller body.

## Presenter scenarios

1. Prove a finalized message and point out inclusion, signed finality, state-root binding, anchor
   provenance, content binding, and `NOT_PROVEN` availability separately.
2. Prove a document head digest and revision; then change only the expected digest to demonstrate an
   authentic proof with a false semantic claim.
3. Prove balance minimum/maximum and an approval status or quorum result.
4. Prove an authenticated-map entry's status/revision/value digest.
5. Prove a block's entry and read its message root, outcome root, timestamp and parent state root;
   compare it with the optional per-message index. Explain that MPF supports qualified on-chain
   export while JMT is off-chain only.
