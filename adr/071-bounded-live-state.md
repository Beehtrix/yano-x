# ADR-071 — Bounded live state: current state in the MPF, history proven from blocks

- **Status:** Accepted (2026-12-12, by the maintainer). Proposed (2026-12-11, r4). Design only; no implementation. r2 answers the combined Fable and Codex
  review of r1 (`b0d38be5f`); r3 answers the re-review of r2 (`bfa78b02d`); r4 applies the two text fixes from the
  verification of r3 (`0d673c98e`); see the revision history.
- **Builds on:** ADR app-layer/037 (the per-block message-root entry, `finalized-block-messages-v1`, and the
  optional finalized-message index), ADR app-layer/025 (the MPF commitment), ADR-059 D14 r28 and §7 framework
  addition 15 (outcome records and per-block outcome roots), ADR-066 D3 (issuer single-use markers), ADR
  app-layer/008.1 (sender-seq replay floor).
- **Amends:** ADR-059 addition 15 (where the outcome root lives and how long it lives, D2) and app-layer/037 §12.4
  (the finalized-message index is removed, not just non-default, D4).
- **Related PRs:** #187 (`fix/block-record-key-from-height`) brings the entry and its verifiers to D1 and D4 ahead
  of M1: at `5dfe452ab` it has the literal reserved key, the kernel writer and the certificate binding (I15), and a
  block-hash binding is being added. #188 (`fix/block-message-anchor-v1-v2`, at `4fbd9a042`) moves the message-root
  validator to `MpfAnchorLib.acceptedAnchorState`, which reads v1 and v2 anchor datums (D11).
- **Base:** PR #184, `feat/adr-070-compact-proposals-v2` at `2303d7c5a`, which sits on PR #182 and PR #173 and
  carries the asset gateway, the `asset-payments` ledger and the composite-payments framework. Every path and line
  below was read at that commit unless another commit is named. `origin/main` is at `00274933b`.
- **Numbering note:** Yano X uses 057–061 and 065–070 (067–070 are open PRs #140, #146, #171 and #178); core Yano
  uses 062–064. 071 is unused in `adr/` on every remote branch, in every pull request (open or closed), in every
  remote branch name, and in the core Yano `adr/` directory (checked 2026-12-11).
- **Preview rule:** Yano X has no production deployment. Every format here changes **in place** at version 1: no
  new version numbers, no compatibility shims, no dual paths (AGENTS.md: "Remove obsolete adapters ... do not
  preserve accidental compatibility"). New chains only; existing development chains are regenerated (§7).
- **Risk:** high. It changes a block-validity rule (D5), the key and value of a consensus-written record (D1), what
  stock machines commit to state, proof bundles and on-chain verifiers.

**Notation.** D1–D13 are decisions, I1–I15 invariants (I14–I15 new in r2), T1–T26 tests (T21–T25 new in r2,
T26 in r3), milestones M0, M1, M1b, M2, M3a, M3b, M4, M5, M6 (M1b, M3a and M3b split in r2), Q1–Q12 open
questions. `api/` is
`framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`, `core/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `ap/` (as a path) is
`ledgers/asset-payments/`. "Entry" means the per-block entry at `entryKey(H)` (D1). "Event-bounded" means a key
count that grows with the number of messages ever processed; "entity-bounded" means it grows with the number of live
accounts, assets, documents or other entities.

## 1. Context

### 1.1 The target and what run 7 shows

The target workload is 250 million payments a month: about 96 per second on average, 3 billion a year. IoT
telemetry and digital product passports have the same shape: many small events against a much smaller set of
entities.

The maintainer reports these figures from run 7 (WAN cluster, payments). They are **not** in
`yano-x-drill-evidence/m4a/wan-cluster/run7/` at the time of writing (that directory holds `overload-evidence/`,
`stall-evidence/` and `stall2-evidence/` only), so they are recorded as reported; T1 reproduces them.

| Item | Reported value |
|---|---|
| Disk per payment per node | about 6.2 KB, with proof pruning off and every trie version and block body kept |
| JFR during large blocks | state-root computation 27% of engine time (Blake2b 19%); state reads 10% |
| Per-message execution cost | 0.22 → 0.28 ms over 1.4 M payments at steady load; 0.7–0.9 ms in 3,000–4,000-message blocks |

Two separate costs are visible. Disk per payment is dominated by retained trie versions (every update rewrites the
nodes on its path, and none are pruned). CPU per message rises because the live trie grows: deeper paths mean more
hashing per update and more node reads per lookup (§9). Proof pruning addresses the first. Only a bounded live state
addresses the second.

### 1.2 What already exists

**The per-block entry.** `api/transition/FinalizedBlockMessageRootIndex.java` writes one key per block:

- key `blockKey(H) = sha256("~yano/finalized-block-messages/v1/" ‖ "block/" ‖ u64be(H))` (`:107-112`, namespace
  `:28`);
- value `cbor[1, H, messagesRoot, messageCount]` (`BlockRecord.canonicalBytes`, `:78-85`);
- plus a config key `sha256(namespace ‖ "config")` written at height 1 (`:32`).

`FinalizedBlockMessageRootIndexedStateMachine` wraps the application machine and writes the entry after the
machine's `apply` (`apply`, `:148-160`; `index`, `:175`). It is enabled by default (`ENABLED_SETTING` default
`"true"`, `:53`). The runtime wraps every machine with it (`core/AppLedgerRuntime.java:731-735` and again at
`:749-753`; `maybeFinalizedBlockMessageRootIndexed`, `:1194`).

**The message tree.** `api/codec/AppBlockCodec.messagesRoot` (`:90-111`) is a binary blake2b-256 Merkle tree over
the ordered message ids; an odd level duplicates its last node; an empty block gives 32 zero bytes. The header
commits it, and `blockHash` hashes the canonical header (`:44`).

**The on-chain verifier.** `sdk/proof-onchain/.../BlockMessageRootAnchorValidator.java` authenticates the anchored
state root (`MpfAnchorLib.acceptedAnchor`) and calls `BlockMessageRootOnChainVerifier.verifyAtRoot`
(`BlockMessageRootOnChainVerifier.java:27-63`): it checks the MPF inclusion of the block record under that root,
decodes the value, binds the height and `messageCount` to it, and folds the message id through the sibling path with
the duplicate-last rule.

**The SDK verifier.** `sdk/client/.../MessageProofVerifier.java` derives the block key from the inclusion proof's
height (`:35`), and treats the per-message record (`stateRecordProof`, `:48`) as optional. Acceptance needs the
inclusion proof and either the bound block record or a valid certificate (`:60-77`).

**The finalized-message index (FMI).** `api/transition/FinalizedMessageIndex.java`: one MPF key per message,
`sha256("~yano/finalized-message/v1/" ‖ messageId)` (`:26`, `:126`), value `[1, height, index, topic, sender]`,
plus a tip key. Writers:

- `core/OrderedLogStateMachine.java:44`, `:75` (all messages, intrinsic);
- `api/transition/OrderedLogKernel.java:35-36` (the composite ordered-log component);
- `state-machines/zk/.../ZkGateStateMachine.java:78-81` (each verified message);
- the optional wrapper `FinalizedMessageIndexedStateMachine` (off by default, `:52`), wired at
  `core/AppLedgerRuntime.java:733` and `:1179`.

**Per-block outcome roots (on this base).** ADR-059 addition 15 is implemented here:

- a machine emits `TransitionPlan.Outcome(lookupKey, body)` (`api/transition/TransitionPlan.java:100`);
- `core/OutcomeKernel.finish` (`:87-105`) builds the list root over `OutcomeRecordV1` hashes
  (`[height, ordinal, source, lookupKey, body]`, `api/outcomes/OutcomeRecordV1.java:52`) and writes
  `~ox/root/<u64be H>` → `OutcomeRootV1 [root, count, blockTimeMs]` (`:98`; `api/outcomes/OutcomeKeys.java:47`,
  `:61-66`), only for a block with outcomes. The body cap is `OutcomeKeys.MAX_BODY_BYTES` = 16,384 (`:36`);
- the kernel step runs on both block pipelines: `core/SystemInputKernel.java:114` and `core/FxBlockApplier.java:42`
  call `outcomeBlock.finish(state)`;
- the tree is `api/effects/ListCommitment` with domain `"yano:ox:list-root:v1"` (`OutcomeKeys.java:50`): an odd
  node passes through (no duplication) and the root is bound to the count, `blake2b-256(domain ‖ u32 count ‖ raw)`
  (`ListCommitment.java:18-21`, `:253-256`);
- record bodies live in the node-local column family `app_outcomes` (`core/AppLedgerStore.java:102`);
- with a finite `receipts.retention`, `~ox/queue/<seq>` and `~ox/queue-meta` drive deletion of old roots, at most
  64 per block (`OutcomeKernel.java:157-189`, `OutcomeKeys.MAX_PRUNED_PER_BLOCK`, `:42`);
- verifiers: `framework/proof-verifier/.../OutcomeProofVerifier.java`, `examples/payments-client/src/lib/outcomes.ts`;
  REST route `outcomes/{source}/{lookupKeyHex}/proof` (`framework/rest/.../AppChainResource.java:321`).

So the framework already has "prove a per-event fact without a per-event key". Payments uses it for receipts
(ADR-059 D14 r28, `adr/059-...md:2292`). No on-chain verifier reads `~ox` today.

**Reserved keys.** The application writer refuses keys under `~yano/` (`AppChainConsensusProfileCommitment`
`RESERVED_PREFIX`, `:50`, `isReserved`, `:62`) and `~ox/`, and under `~fx/` in strict mode
(`core/FxKernel.java:363-375`). Framework kernels write past that guard.

**Replay protection today.** Three mechanisms exist, at three layers:

1. **Envelope ids, node-local.** The block-validity check rejects a block containing a message id that is already
   finalized: `ledger.messageHeight(id).isPresent()` (`core/AppChainEngine.java:4494-4497`), backed by the
   node-local column family `app_msgs` (id → height, `core/AppLedgerStore.java:74`, `:1063`). It grows with every
   message and is never pruned.
2. **Envelope expiry, wall clock.** A fresh proposal is rejected if a message `isExpired(now)` with
   `now = System.currentTimeMillis()/1000` (`AppChainEngine.java:2210-2214`); in yaci-core
   `0.5.0-pre16-f57fc88-SNAPSHOT` `isExpired(now)` is `expiresAt > 0 && now > expiresAt` (bytecode checked), so
   `expiresAt = 0` never expires. A re-proposal and catch-up do not apply it. Ingress caps `expiresAt` at
   `now + max-ttl-seconds` (`core/AppLedgerManager.java:203-206`; default 3,600 s, `AppChainConfig.java:78`; a
   configured value `<= 0` falls back to the default, `:152-153`). Framework-durable inputs use
   `expiresAt = Long.MAX_VALUE` (`core/AppLedgerRuntime.java:2101`, `framework/cardano/.../AppChainSubsystem.java:359`,
   `:515`).
3. **Sender sequence numbers.** The envelope sender is a **member key**, not an end user. The replay floor is the
   highest finalized `senderSeq` per sender (and per observation topic domain), stored node-locally in `app_meta`
   (`AppLedgerStore.java:1011-1060`). Admission drops `seq <= floor` (`core/AppLedgerRuntime.java:1884-1890`); with
   `message.enforce-sender-seq` (default `false`, `AppChainPropertyKeys.java:101`), a block whose per-sender seqs
   are not strictly increasing above the floor is invalid (`AppChainEngine.verifySenderSeqs`, `:4852`). It is a
   high-water mark, not a gap-free counter.

Application-level replay (a user-signed intent re-wrapped in a new envelope, hence a new message id) is each
machine's job. Payments does it with TTL markers (below); AuthenticatedMap with per-message receipts and consumption
keys; role workflows with per-message command results; composite bindings with a per-source claim.

### 1.3 Survey: per-event MPF writes at `2303d7c5a`

In scope (first-release machines):

| Machine | Event-bounded MPF keys | Role | Bounded today? |
|---|---|---|---|
| OrderedLog (`core/OrderedLogStateMachine.java`, `api/transition/OrderedLogKernel.java`) | FMI record per message | finality record | no |
| AuthenticatedMap (`state-machines/stdlib/.../AuthenticatedMapStateMachine.java:253`, `:294`) | `receiptKey(msgId)` for every message, including rejected (`stdlib-contracts/.../AuthenticatedMapContract.java:241`) | receipt **and** replay guard (`:254`) | no |
| AuthenticatedMap with role authorization (`AuthenticatedMapDirectAuthorizer.java:83-133`) | `directConsumptionKey(actor, authId)` (`AuthenticatedMapContract.java:247`); `approvalConsumptionKey(proposalId)` (`:263`) | single use of a signed authorization / approval | no; direct authorizations carry `deadlineHeight` (`capabilities/role-workflow/.../RoleAuthorizationCapability.java:52-54`) |
| Role workflow and domain actor registry (`capabilities/role-workflow/.../DomainActorRegistryComponent.java:177-187`, `GovernedRoleApprovalWorkflow.java:100-101`) | `r/c/<msgId>` command result (`role-workflow-contracts/.../RoleWorkflowKeys.java:79-83`) | result **and** replay guard | no |
| Role workflow | `…/r/<rev>` revision keys (`RoleWorkflowKeys.java:13-43`) | governed record history | grows with governance changes (low rate) |
| Composite event bindings (`composition/runtime/.../bindings/EventBindingWorkflow.java`) | binding receipt at `workflowStateKey("event-bindings", sourceMsgId)` (`:400`, `:629`; `CompositeStateMachine.java:781`); claim at `workflowClaimKey(workflow, hex(sourceMsgId))` (`EventBindingWorkflow.java:575`; `CompositeStateMachine.java:1189-1200`; `CompositeStateKeys.java:130`) | receipt; idempotency guard | no |
| `asset-payments` (`ap/ledger/.../AssetPaymentsKernel.java`, `AssetPaymentsStateMachine.java`) | see below | | partly |

`asset-payments` (key builders in `ap/contracts/.../AssetPaymentsContract.java`, prefix `ap/` at `:157`; gateway
library keys in `capabilities/asset-gateway-contracts/.../PayoutConfirmation.java:69-80` and
`DepositAdmission.java:41`):

| Key | Written per | Deleted? | Role |
|---|---|---|---|
| `used/<IntentId>` (`:182`), `used-queue/<u64>` (`:186`), `used-queue-meta` (`:190`) | intent (accepted or refused) | yes, FIFO after `notAfterMs` + skew, budget `max(64, 2 × messages)` (`:134`; `AssetPaymentsStateMachine.java:528-530`, `:705`) | replay guard |
| `issuer-used/…` (`:325`), `issuer-used-queue/…` (`:329`), `-meta` (`:333`) | issuer command | yes, same rule (`AssetPaymentsStateMachine.java:733`) | replay guard |
| `issuer-receipt/<vault><cmd>` (`:337`), `issuer-receipt-index/…` (`:378`), `-seq` (`:374`) | issuer command | never (`AssetPaymentsStateMachine.java:788`, `:827`) | receipt; permanent replay guard (`:460`, `:778`) |
| `intent-claim/<IntentId>` (`:212`) | withdrawal intent | never (`AssetPaymentsKernel.java:687`) | receipt → claim link |
| `claim/`, `claim-status/`, `payout/`, `escape/` (`PayoutConfirmation.java:77-80`) | withdrawal / payout / escape | never | `claim/` **proved on-chain** |
| `deposit/<DepositId>` (`DepositAdmission.java:41`) | deposit | never | exactly-once credit; **proved on-chain** |
| `claim-seq` (`:216`), `claim-index/<u64>` (`:220`) | withdrawal | never (`AssetPaymentsStateMachine.java:1474-1484`) | the sequence feeds `GatewayIds.claimId` (`capabilities/asset-gateway-contracts/.../GatewayIds.java:153-155`); the index serves `SettlementQueries.CLAIM_BY_SEQUENCE` (`AssetPaymentsStateMachine.java:2175`), which operator-independent exit discovery reads from published state (`examples/exit-app/builder/.../PublishedState.java:176`, `Discovery.java:526`) |
| `gov-seq` (`:240`), `gov-history/<u64>` (`:248`) | governance decision | never (`PaymentsGovernance.java:187`) | history |
| `forced-transfer/<u64>` (`:386`) | forced transfer | never | history |
| `frozen-index/…`, `kyc-verifier-index/…` (`:349-370`) | freeze / verifier listing | never | dense index |
| `receipt/<IntentId>` (`:203`) | — | not written on this base | retired by ADR-059 r28 |

An accepted transfer therefore writes its entity keys (exit leaves `x/…`, counters) plus three replay keys
(`used/`, `used-queue/`, `used-queue-meta`), and a later block deletes two. The receipt costs no MPF key. Every other
event-bounded payments key above is written at the withdrawal, deposit, governance or issuer rate, not the payment
rate. The keys the gateway validators prove (`claim/`, `deposit/`, `x/`, `domain-status`, `forced/`;
`capabilities/asset-gateway-onchain/.../AssetVaultValidator.java`, `ExitModeThreadValidator.java`,
`ForcedInboxValidator.java`) are entities or low-rate lifecycle records.

Entity-bounded, no change needed: KvRegistry (`KvRegistryContract.put/delete`), Balances
(`BalancesContract.accountKey`, `:40`), DocTrail (`DocTrailContract.entityKey`, `:40`; the head is
`[count, headHash]`, a hash chain, `:47-52`), Approvals (`ApprovalsContract.itemKey`, `ae/s/`, `ae/p/`, `:58-60`;
one item per proposal). All are affected by D1–D5 only through the framework.

Checked briefly:

- **Evidence registry** (`products/evidence/registry/.../EvidenceRegistryStateMachine.java:243-255`): a head per
  evidence id and a record per business version. Versions are low-rate document revisions the product certifies and
  stay as entities (Q7, resolved). It is affected through the role workflow (`r/c/`) and D1–D5.
- **Cardano history** (`products/cardano-history/runtime/.../CardanoHistoryStateMachines.java`): a composite of the
  epoch machines, which grow per L1 epoch by design. Affected only through D1–D5.

**Out of scope — experimental, not refactored by this ADR.** The EUTXO and EUTXO-ZK ledgers (`ledgers/eutxo`,
`ledgers/eutxo-zk`) and ZkGate (`state-machines/zk`). Their per-event growth remains (EUTXO `a/`, `summary/*`,
`t/`, `validity/transition/*`; ZkGate's FMI records). ZkGate keeps `FinalizedMessageIndex` as its private record
(D4). ZkMembership nullifiers are permanent entities and stay.

## 2. Goals and non-goals

**Goals.**

1. Live MPF size is `O(entities + replay windows) + O(blocks)`, and the non-entry part is independent of the total
   number of events (I7), for every in-scope machine.
2. Every per-event fact that is provable today stays provable, off-chain and on Cardano, from the per-block entry
   plus a Merkle path (§5).
3. One MPF, Cardano-verifiable, as today. No MMR, no second tree.
4. Replay protection that is deterministic, consensus-safe and bounded (D5, D6).
5. Clear storage tiers: what every node keeps, what a pruned node may drop, what an archive keeps (D9).

**Non-goals.**

- MPF engine performance (caching, batched hashing, parallel flush). Related follow-up (D13).
- The experimental machines listed in §1.3.
- Changing the message tree rule or the block header (Q3).
- Historical **absence** proofs for messages ("X was never finalized"); accepted as lost (Q4, resolved).

## 3. Threat model and trust assumptions

- **Members** are permissioned and known by Ed25519 key; up to `f` may be Byzantine (ADR-036 threshold). A faulty
  member may try to include a replayed envelope, an expired envelope, or a re-wrapped user intent.
- **Clients and end users** are untrusted. They sign intents or authorizations inside message bodies and may replay
  them in new envelopes.
- **Verifiers** (off-chain clients and Cardano validators) trust only an anchored or certified state root and the
  chain identity `(commitment-profile, format-fingerprint, genesis-id)`.
- **Trust roots are unchanged.** blake2b-256 over canonical CBOR for message ids, block hashes, list roots and MPF
  nodes; Ed25519 for envelopes and certificates. The entry key is a literal reserved key (D1), so no hash is part of
  its derivation.
- **Determinism is the safety property.** Every expiry and pruning decision depends only on the block header
  (height, timestamp) and committed state, never on a wall clock (I6). Block timestamps never decrease
  (`AppChainEngine.java:2179`) and lead a voter's clock by at most the profile skew (`maxForwardSkewMs`, `:97`).
- **Funds and exits.** Keys that a Cardano exit or withdrawal validator proves stay in state until the L1 event that
  retires them is final (I9). This ADR deletes none of them. Proof pruning never removes the trie version of an
  anchored height at or after the latest L1-stable anchor (I14).
- **Nothing here is secret.** Outcome bodies and message ids are already served to anyone who may query the chain.

## 4. Decisions

### D1. The per-block entry is the message-finality proof for every chain

- **Writer (r2).** The core kernel writes the entry for **every** block of **every** chain, after
  `outcomeBlock.finish`, on both pipelines (`core/SystemInputKernel.java:114` and `core/FxBlockApplier.java:42`).
  The engine passes in the parent state root. The write goes past the application writer guard, like the other
  framework kernels (§1.2). `FinalizedBlockMessageRootIndexedStateMachine` and its runtime wiring are deleted, with
  the settings `machines.finalized-block-message-root.enabled`, `.max-messages-per-block` and `.retention-profile`
  and the config key `CONFIG_KEY`. The capability manifest still declares the proof subject.
- **Key (r2).** A literal reserved key, with no hash:

  ```
  entryKey(H) = "~yano/finalized-block-messages/v1/block/" ‖ u64be(H)
  ```

  It lies under `~yano/`, which the application writer already refuses (`AppChainConsensusProfileCommitment`, `:50`),
  so no machine can write it. The MPF hashes every key to its path, so a literal key costs nothing extra. PR #187
  adopts this key in the on-chain and SDK verifiers.
- **Value (r2),** changed **in place**, still schema version 1:

  ```
  entry(H) = cbor[1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]
  ```

  `messagesRoot` and `messageCount` as today; `outcomesRoot`/`outcomeCount` per D2; `timestampMs` is header H's
  timestamp; `parentStateRoot` per D3. The height is not in the value: the key binds it, and every verifier derives
  the key from the height (I11; Q2, resolved). `timestampMs` lets a verifier, on-chain included, read when a fact
  happened without the header.
- **Derivation everywhere.** `MessageProofVerifier` derives the key from the proof's height (`:35`). The on-chain
  `BlockMessageRootOnChainVerifier` builds `prefix ‖ integerToByteString(BE, 8, H)` with the prefix as a script
  constant; it takes no key from the redeemer. `integerToByteString(boolean, long, long)` is in the pinned julc stdlib
  `0.1.0-pre20` (checked in the jar). Tools that already derive the key from the height drop any separate height
  check on the decoded value (for example `tooling/devtools/.../ObservationQualificationMembership.java:254`).
- The entry is never modified or deleted (I1). It is the only per-block MPF key a chain needs for history (D9).

Rejected: keeping the entry optional (a chain without it can prove old messages only through a header chain or a
certificate, which app-layer/037 §12.5 already found impractical on-chain); one entry per N blocks (fewer keys, but a
proof would need a second Merkle level and the entry could no longer carry per-block outcome and parent fields);
keeping the wrapper as the writer (r2: one kernel step on both pipelines with the parent root passed in is simpler and
cannot be bypassed by machine composition).

### D2. The per-block entry carries the outcome root: the framework's per-block application facts

- `outcomesRoot` is ADR-059 addition 15's list root over the block's `OutcomeRecordV1` hashes, unchanged
  (`ListCommitment`, domain `"yano:ox:list-root:v1"`, pass-through odd nodes, count-bound). An empty block or a block
  with no outcomes has `outcomeCount = 0` and `outcomesRoot` = 32 zero bytes (the `ListCommitment` empty value).
- `~ox/root/<H>`, `~ox/queue/<seq>` and `~ox/queue-meta` are removed. The root is part of the permanent entry, so
  there is nothing to expire in state. `receipts.retention` stops being a genesis constant; record-body retention
  becomes a node-local tier policy (D9). The `~ox/` reserved prefix stays reserved.
- This is the one framework mechanism for "event X happened with outcome Y" (Q-C, §5). A machine emits
  `TransitionPlan.Outcome(lookupKey, body)`; it writes no per-event key. Composite components emit with their own
  `source` id, as today. A body is at most `OutcomeKeys.MAX_BODY_BYTES` (16,384); a machine whose record can be
  larger caps it at that size (D10: binding receipts).
- The proof of an outcome is: the record, its `ListCommitment` path to `entry(H).outcomesRoot`, and an MPF proof of
  `entry(H)` under a trusted root. A new on-chain library, `BlockOutcomeOnChainVerifier`, verifies it (D11).

Rejected: a separate per-block key for outcomes (a second MPF proof for every outcome claim, and a second key per
block); outcomes in the block header (a header format change and a vote-path change for a fact that only execution
produces).

### D3. The entry links each block to its parent state: a historical-state accumulator

- `parentStateRoot` = header(H−1).`stateRoot`, the root the block's execution starts from; for H = 1 it is the
  genesis state root. The engine passes it to the kernel (D1).
- With it, `entry(H+1)` proven under any later trusted root authenticates `stateRoot(H)`. A verifier can then prove
  any key's value **at height H** with a second MPF proof under `stateRoot(H)` (Q-A, §5), on-chain included, without
  a header chain and without a certificate for H.
- The field is computed by every member during execution; it is as trustworthy as the root that proves the entry.
- r2 removes the r1 field `parentBlockHash`: no query in §5 needs it, and `parentStateRoot` alone serves Q-A.

Rejected: proving historical state through the header chain (`O(A − H)` headers to the anchored height A; off-chain
only); through a certificate for H (needs the membership at H, which rotation changes; not practical on-chain); a
block-hash MMR or a second accumulator tree (excluded by the maintainer).

### D4. The finalized-message index is removed

- `FinalizedMessageIndexedStateMachine` and its three settings (`machines.finalized-message-index.*`) are deleted,
  with its wiring in `core/AppLedgerRuntime.java` (`:642` identity, `:733`, `:751`, `:1179-1192`).
- `OrderedLogStateMachine` and `OrderedLogKernel` write no state: no per-message key and no tip key (r4.1). Each
  message's finality is the entry plus the message path, and its content is the block. The `ordered-log` event the
  kernel emits is unchanged.
- `MessageProofPackageV1` drops `stateRecordProof`; `MessageProofVerifier` drops the `directRecorded` result;
  `ProofSubjects.finalizedMessage` (`sdk/client/.../ProofSubjects.java:29-47`) and
  `FinalizedMessageProofSubjectProvider` leave the framework API. `AppLedgerRuntime`'s message-proof path
  (`:3086`) stops building a direct proof.
- **Certificate path (r2).** With the per-message record gone, a package accepted on certificate finality alone
  stays bound to the message path: `MessageProofVerifier` requires that the evidence block is the block at the
  inclusion proof's height and that its `messagesRoot` and message count equal the inclusion proof's root and leaf
  count (I15). PR #187 adds this binding.
- **ZkGate is experimental and not refactored.** `FinalizedMessageIndex` moves into `state-machines/zk` as ZkGate's
  private record, with its proof subject. ZkGate's per-message growth remains.

### D5. Envelope expiry is a block-validity rule; the envelope-id set is bounded

- **Rule E1 (r2).** Let `ts = floorDiv(H.timestampMs, 1000)`, the timestamp of the block being built or checked. For
  every message on a non-durable topic: `expiresAt ≥ ts` and `expiresAt − ts ≤ max-ttl-seconds`. The comparison is
  in seconds and the subtraction is evaluated only after `expiresAt ≥ ts` holds, so it cannot overflow. A block that
  breaks E1 is invalid.
- **Where E1 applies (r2):**
  - in the candidate builder, against the candidate block's own timestamp, so an honest proposer never builds a block
    that breaks it;
  - in every validation path: fresh-proposal votes (`handleProposal`), re-proposed prepared values (ADR-068 keeps the
    original timestamp, so the result is the same), catch-up and replay.
- **Zero and configuration (r2).** Ingress rejects `expiresAt = 0` on non-durable topics, and no internal producer
  emits it there. `max-ttl-seconds` must be `> 0`; a value `<= 0` is a configuration error, not a fallback to the
  default (today's fallback, `AppChainConfig.java:152-153`, is removed). `max-ttl-seconds` becomes part of the
  consensus profile, as `enforce-sender-seq` is today.
- **Durable topics** are the framework inputs that use `expiresAt = Long.MAX_VALUE` today: L1 observations
  (`~l1/*`, identity derived from the observation bytes) and the generic observation result and tick inputs, which
  have their own sender-seq domains (`AppLedgerStore.senderSeqDomain`). They keep their current replay domains. M3a's
  entry gate lists the exact set from the code.
- **Rule E2 (r3).** The duplicate-id check (`AppChainEngine.java:4494`) keeps a finalized non-durable id in the
  dedupe set until a block with `ts > expiresAt` (whole seconds, `ts` as in E1) is finalized. From that block on, E1
  refuses the id as expired, so the set may drop it. There is no millisecond cutoff and no skew term: the comparison
  is the same whole-second comparison E1 uses.
- **The E2 dedupe set (r2)** is retained by that rule, independent of every height-based window
  (proof pruning, body retention, tiers). Durable ids are kept forever (low rate). A snapshot carries the dedupe set,
  so a node restored from a snapshot applies E2 exactly like a node that replayed. The id → height lookup used to
  serve proofs is a separate tier store (D9).
- The wall-clock `isExpired(now)` check at proposal time stays as an extra vote filter; E1 is the safety rule.

### D6. A replay-window library helper for application replay ids

Machines whose replay guard is a per-message or per-intent record use one library helper instead of their own
markers and queues.

- **Library, not framework (r2).** The helper is a deterministic library a machine or composite component calls
  inside its own transitions, with keys under the **component's own namespace**. There is no reserved prefix, no
  genesis declaration and no framework sweep. Each use names a `windowId` and an expiry domain: `TIME_MS` (against
  `block.timestamp`) or `HEIGHT` (against `block.height`).
- **Replay id (r2).** The id is the digest of the **complete signed statement**, never a caller-chosen identifier:
  for payments intents, `IntentId` (a tagged hash of the signed envelope bytes, `GatewayIds.intentId`, `:171`); for
  direct authorizations, `statementDigest` (SHA-256 of the complete unsigned statement the actor signs,
  `AuthenticatedMapAuthorizationContract.java:321`). Identifiers such as `(vaultId, commandId)` or
  `(actorId, authorizationId)` are not used as window ids. Requirement (r3): the digest covers every field the
  expiry is read from, so `statementDigest` covers `deadlineHeight`; M4 checks this before it starts (T26).
- **Keys** under the component namespace `ns`:
  - marker `ns ‖ rw/<windowId>/m/<id32>` → `cbor[expiry]`;
  - bucket `ns ‖ rw/<windowId>/b/<u64be seq>` → `cbor[maxExpiry, [id32 …]]`, one per block that inserted at least
    one id, its ids sorted by their bytes (r4.3). Buckets are numbered densely (r3), so the sweep never probes heights
    with no bucket;
  - meta `ns ‖ rw/<windowId>/meta` → `cbor[headSeq, headOffset, tailSeq]`.
- **Insert(id, expiry)** in a transition: the caller first refuses an expired statement (`expiry < now`, with `now =
  block.timestamp` or `H`). Each window has a required `maxSpan` (r4.3): an expiry more than `maxSpan` after `now` is
  refused (the subtraction runs only once `expiry >= now`). A present marker means the machine refuses the replay.
  Otherwise the marker is written and the id is appended to this block's bucket. The insert comes after the
  statement's other checks, once its staged writes are final.
- **Sweep (r2)** at the end of the component's block work: walk buckets from the head while
  `bucket.maxExpiry < now` (strictly earlier), deleting markers, with a per-block budget of
  `max(64, 2 × ids inserted in this block)`. The count includes ids inserted by derived commands (composite cascades,
  multi-authorization messages), so markers cannot accumulate faster than they are removed. A resumable offset inside
  a bucket carries a partial sweep to the next block.
- **Plan-carried windows (r4.4).** A window whose writes travel in a transition plan opens and closes once per
  committing command, not once per block. The authenticated map's direct-authorization window works this way (M4), so
  its markers, bucket, meta and sweep commit only with the command that inserted. Such a window closes per committing
  command; the sweep budget applies per close, so a block can write several buckets; idle blocks do not sweep, and
  expired markers stay until the next committing command. The residue is bounded by I7: every close sweeps at least
  twice what it inserted, and the window's state changes only at those closes.
- **Safety inputs (r2).** Replay safety rests only on the caller's expiry check and the strict `maxExpiry < now`
  sweep condition (I5). The window's `maxSpan` (for example `max-intent-ttl-ms`) and an optional extra time margin
  bound state size only; they are not safety inputs.
- **Cost.** Per id: one put, one delete. Per block and window: one bucket write and one meta write. Today's payments
  intent markers cost three puts and two deletes per intent (§1.3).

Rejected: per-machine queues (today's payments code; three keys per id); a framework-owned window with a reserved
prefix and genesis declarations (r1; more surface, no safety benefit); a single-key Bloom filter (not exact; false
positives refuse honest intents).

### D7. Sender sequence numbers are not the application replay pattern

`enforce-sender-seq` stays as it is. It is not adopted as the bounded replay pattern because:

- the envelope sender is a member node, so it does not identify the end user who signed an intent;
- its floor is a high-water mark, so one node's messages must finalize in sequence order
  (`AppChainEngine.java:960-975` on `main`), which does not fit concurrent intents from many users;
- its floor lives in node-local `app_meta`, not in the MPF, so a machine cannot prove it.

A machine whose users act strictly sequentially may still keep a **per-account nonce** as part of the account entity
(entity-bounded: one key per account). That is allowed and needs no framework support. The default for intents
signed by end users is D6 with `TIME_MS` expiry.

### D8. Events leave state; indexes leave consensus where nothing depends on them

- Per-event receipts and results become outcome records (D2): bodies in the node-local outcome store, roots in the
  entry.
- A derived index answers "where is X" (height, ordinal); the proof is always the entry plus a Merkle path. A
  derived index is never a source of truth, is never read by `apply` or a validity rule, and never sits below L1
  `chainstate` (AGENTS.md).
- **Kept in state (r2):** a sequence or index that feeds a consensus identifier or that exit tooling must read from
  published state without trusting an operator (payments `claim-seq` and `claim-index`), and every low-rate
  governance, issuer or history record (payments `gov-seq`, `gov-history`, `forced-transfer`, `frozen-index`,
  `kyc-verifier-index`, `issuer-receipt*`; role revisions; approval items; approval consumptions; evidence
  versions). None is on the payment-rate path.

### D9. Storage tiers

**Always kept by every node (the floor).**

- the live MPF at the tip, including every per-block entry (`O(blocks)` small keys);
- every block header and finality certificate;
- the E2 dedupe set, by the E2 retention rule (D5);
- the trie version of **every anchored height from the latest L1-stable anchor onward** (r4), in addition to the
  normal window (I14): the stable anchor, every pending (not yet stable) anchor, and so whatever an L1 rollback can
  restore, since a rollback cannot go below the stable anchor. Versions of earlier anchors need no pin. Proofs
  against the current anchor, which on-chain proofs target, stay servable however far the anchor lags. Only anchored
  versions are pinned, not every version since the stable anchor, so a stalled anchor does not grow disk without
  bound. Machine retention floors stay as they are.

**Tiers** (a node-local profile, `yano.app-chain.storage.tier`, default `archive` (r4.6); it never enters consensus
identity, like `state.proof-pruning.*`, `core/StateProofPruningSettings.java:23-27`):

| Tier | Trie versions | Block bodies | Message ids per block | Outcome records and lookup index |
|---|---|---|---|---|
| `archive` (default) | all | all | all | all |
| `prune-proofs` | window (`state.proof-pruning.retain-heights`, default 10,000) plus every anchored version from the latest L1-stable anchor onward | all | all | all |
| `prune-history` | window plus every anchored version from the latest L1-stable anchor onward | window (`retention.keep-blocks`) | window | window |

- **Archive is the default; the pruning tiers are opt-in (r4.6).** A node keeps all history until its operator sets
  `prune-proofs` or `prune-history`. Nothing is pruned without that choice.
- **`prune-proofs` prunes only trie versions (r4.6).** It keeps every block body, message id, outcome record and the
  outcome lookup index, so it answers Q-B and Q-C for any height (Q5) and still serves catch-up from genesis: a
  catching-up peer re-executes blocks and needs no old trie version, and catch-up serving is gated only by the body
  and history cursors. The r2 `full` tier, which also stripped bodies, is removed.
- **`prune-history`** (r2's `pruned`, renamed in r4.6) also drops block bodies, message ids, the id and query
  indexes and outcome records below the anchor horizon less `retention.keep-blocks`. It serves catch-up only above
  that horizon.
- An archive is what makes "nothing is lost" hold for bodies and old trie versions (I10). Running one is operator
  policy; a `prune-history` node, which no longer serves catch-up from genesis, reports a status warning when it
  cannot find an archive peer configured for the chain (Q8, resolved).
- A tier is never raised in place: at startup `archive` refuses a store with any pruning (trie watermark, body or
  history cursor), `prune-proofs` one with a body or history cursor above 0, and `prune-history` accepts any store.
- **Trie-version pruning runs in the background (r4.7).** A pass holds the exclusive state lock only briefly at its
  start: it fixes the retained heights at the tip, advances the watermark and the pins, and starts recording the
  node keys later blocks write. It then marks the retained roots and sweeps unmarked nodes with no state lock held,
  in short delete steps that skip every node a block wrote since the pass began. Admission reads and proofs do not
  wait for it; a block waits at most for the one delete step in progress (milliseconds; the lock is fair). The mark
  phase reads nodes with parallel workers (`state.proof-pruning.mark-threads`, node-local, 1 to 16, default 2),
  because its random node reads wait on the disk: more workers mark faster and raise the disk's random-read IOPS. It
  never reads or marks a node twice, and a failure in any worker fails the pass before anything is deleted. A pass uses up to 256 MiB of native cache for its temporary marks. A pass with nothing
  below height 1 completes without a sweep.
- **A stop ends a pass; the next start runs one soon (r4.9).** A runtime stop interrupts a running pass: the mark
  or the sweep ends within a step, which is not a failure (pruning is not degraded). Everything it deleted is
  unreachable from the retained roots, the watermark has already moved, and the next pass marks again and completes
  the sweep: there is no checkpoint and the mark does not resume, so a pass completes only if the node stays up for
  one whole pass. A completed pass records when it ended (node-local meta, in the same synced write as its completed
  watermark); a start schedules its first pass one `interval-seconds` after that, at least `min(60 s,
  interval-seconds)` after the start and at most one interval, so restarts neither postpone pruning nor repeat a
  recent pass.
- A pruned node rebuilds older state by replaying from a snapshot (`AppLedgerStore.createSnapshot`) with bodies
  from an archive. Replay is deterministic, so it reproduces the same roots and outcome records.
- Body pruning (`AppLedgerStore.pruneBodiesBelow`, `:955`) already keeps ids, header fields and certificates; it is
  reused unchanged.

### D10. Per-machine changes

§6 is the table. The pattern for every in-scope machine: entity keys stay; replay ids move to D6 or rely on D5;
receipts and results move to D2; low-rate histories and consensus-relevant indexes stay (D8).

### D11. SDK and on-chain changes, aligned per milestone

- **Anchor input (r3).** All three on-chain proof paths (message root, outcome, historical state) authenticate the
  anchored root with `MpfAnchorLib.acceptedAnchorState`, which accepts v1 and v2 anchor datums. PR #188 does this for
  the message-root path.
- `BlockMessageRootOnChainVerifier`: derives the literal key from the height (D1), decodes the new value, and folds
  the message path as today. `BlockMessageRootAnchorValidator` keeps its parameters; the claim carries no key.
- New `BlockOutcomeOnChainVerifier` (same module): MPF inclusion of `entry(H)` + `ListCommitment` path verification
  (pass-through steps, domain and count binding) to `outcomesRoot`, then the record's `source` and `lookupKey`
  compared with script parameters or the redeemer as the calling validator requires.
- New `HistoricalStateOnChainVerifier`: MPF inclusion of `entry(H+1)` under the anchored root, then MPF inclusion
  (or absence) of a key under `entry(H+1).parentStateRoot`.
- Off-chain: `MessageProofVerifier` (including the certificate binding, D4), `MessageProofPackageV1`,
  `PortableProofBundle`, `ProofSubjects`, `OutcomeProofVerifier`, `AuthenticatedMapProofBundle`, the console verifiers
  (`framework/rest/console/src/lib/appchain/verification.ts`, `capabilities.ts`) and the payments client
  (`examples/payments-client/src/lib/outcomes.ts`) change with the same milestone as the format they verify.
- The asset-gateway validators do **not** change: every key they prove stays in state (§1.3, I9).

### D12. Migration: in place, new chains only

No version bump, no shim, no dual reader. Existing development chains, goldens, Studio fixtures, compiled validator
hashes and recorded vectors are regenerated in the milestone that changes them. The retained local deployment
(`devnet-cluster-x`) is not touched by this ADR; regenerating it needs the user's explicit authorization (AGENTS.md).

### D13. MPF performance is a related follow-up

Bounding the live state caps depth and working set; it does not make each update cheaper. Node caching, batched
hashing of shared upper nodes, and parallel flush (ADR-067 M1b, PR #143) are separate work. M0 measures them on the
same large-state fixture so the two can be compared.

## 5. History queries after this change

**Invariant first (I10).** Blocks remain the authoritative record. Every fact that leaves the live MPF is either in
a block (messages), reproducible by deterministic replay of blocks (state at H, outcome records), or committed by a
permanent per-block entry (roots). Nothing is lost; it is moved to blocks, archives and derived indexes.

### Q-A. "What was account A's balance at block H?"

**Proof chain.**

1. A trusted root at height A ≥ H+1: an L1 anchor (the datum carries `height`, `blockHash`, `stateRoot`;
   `framework/cardano/.../AnchorDatumCodec.java:14-47`) or a certified header.
2. MPF proof of `entry(H+1)` under that root (key derived from H+1) → `parentStateRoot = stateRoot(H)`.
3. MPF proof of A's key under `stateRoot(H)`.

If H = A, step 2 is skipped: the anchor holds `stateRoot(A)`. Without D3, step 2 would be the header chain from H
to A (off-chain only) or a certificate for H checked against the membership at H.

**Who can answer.** Step 3 needs trie version H: an `archive` node always; any node when H is an anchored height at
or after the latest L1-stable anchor (I14); a `prune-proofs` or `prune-history` node inside its `retain-heights`
window; outside it,
any node after replaying from a snapshot at or below H. Step 2 (r4) is generated from the trie version of the trusted
root actually used (the anchor's version at A), not from the tip: a path generated from the tip verifies only
against the tip root. Because entries are permanent, every node that holds version A can serve it, which by I14 is
every node when A is an anchored height at or after the latest L1-stable anchor. The same holds for every MPF proof
against a trusted root in Q-B and Q-C.

**On Cardano.** `HistoricalStateOnChainVerifier` (D11): the anchor reference input read with
`MpfAnchorLib.acceptedAnchorState` (v1 and v2 datums), two MPF inclusion proofs, one CBOR decode. T14 measures the
budget.

### Q-B. "Did message X happen, and at which block and position?"

**Proof chain.** The message id; height H and position i (from the node's id index); the sibling path to
`messagesRoot` (duplicate-last rule, `AppBlockCodec.java:90-111`); MPF proof of `entry(H)` under a trusted root;
`messageCount` from the entry bounds i and the path length. `entry(H).timestampMs` gives the time.

**Who can answer.** Any node that holds block H's message ids: `archive` and `prune-proofs` always,
`prune-history` inside its window. A proof already issued stays valid forever against the anchor it names, because
the entry is permanent.

**On Cardano.** `BlockMessageRootAnchorValidator`, with the key derived from the height (D1, D11).

### Q-C. "What was the outcome of payment or event X?"

**Proof chain.** The `OutcomeRecordV1` (height, ordinal, source, lookupKey, body); its `ListCommitment` path to
`entry(H).outcomesRoot` (count from the entry); MPF proof of `entry(H)` under a trusted root. The verifier checks
`source` and `lookupKey` (for payments: `IntentId`), as ADR-059 r28's outcome-proof contract already requires.

**Already provided for payments?** Yes, except where the root lives: payments emits each `ReceiptV1` as an outcome
(`AssetPaymentsKernel.java:316-320`) and the client verifies it against `~ox/root/<H>` today. D2 moves the root into
the entry; the record, path and lookup are unchanged.

**Who can answer.** `archive` and `prune-proofs` for any height (r2, r4.6); `prune-history` inside its window. An
archive or a replaying node can regenerate any record by re-executing block H on state H−1.

**On Cardano.** `BlockOutcomeOnChainVerifier` (D11). No validator needs it in the first release; it exists so a
contract can act on an application fact.

### Node tiers and queries

| Query | `archive` | `prune-proofs` | `prune-history` |
|---|---|---|---|
| Current state (any key) | yes | yes | yes |
| Q-A state at H | any H | H in window or an anchored height at/after the latest L1-stable anchor, else replay | same as `prune-proofs` |
| Q-B message X | any | any | H in window |
| Q-C outcome of X | any | any | H in window |
| Re-verify a saved proof | yes (no node needed) | yes | yes |
| Serve catch-up | from genesis | from genesis | above its history window |

## 6. Per-machine changes

| Machine | Per-event keys that go | Bounded replacement | Affected tools, SDK, on-chain |
|---|---|---|---|
| OrderedLog (standalone and kernel) | FMI record and tip writes | entry + message path (Q-B); no state of its own (r4.1) | `MessageProofVerifier`, `MessageProofPackageV1`, `ProofSubjects`, console `verification.ts`, showcase catalog and `showcase.sh`, devtools `ObservationQualificationConfig` / `ObservationQualificationMembership`, Studio fixtures |
| AuthenticatedMap | `receiptKey(msgId)` | receipt as outcome record (`source = authenticated-map`, `lookupKey = msgId`); replay guard is D5 (the envelope id cannot finalize twice). Receipt size (r3) follows the binding-receipt rule: a batch whose encoded receipt would exceed 16,384 bytes (`OutcomeKeys.MAX_BODY_BYTES`) is refused deterministically before any write; with `MAX_BATCH_ITEMS` = 128 and `MAX_APPLICATION_KEY_BYTES` = 128 (`AuthenticatedMapContract.java:56-58`) such batches exist (T23) | `AuthenticatedMapProofBundle` (receipt fact → outcome proof), `AuthenticatedMapDomainApi` receipt query, console panels, Studio fixtures |
| AuthenticatedMap with direct authorizations | `directConsumptionKey(actor, authId)` | D6 window, `HEIGHT` domain, id = `statementDigest`, expiry = `deadlineHeight`; the `DirectConsumptionV1` fact becomes an outcome record | `AuthenticatedMapProofBundle` direct-consumption fact, `AuthenticatedMapAuthorizationCli` |
| AuthenticatedMap approvals | none (`approvalConsumptionKey` stays: one per approval proposal, governance rate) | — | — |
| Role workflow, domain actor registry | `r/c/<msgId>` | result as outcome record; replay guard is D5 | `RoleApprovalsDomainApi`, `RoleProofSubjectProviders`, evidence role presets |
| Role workflow revisions | none (`…/r/<rev>` stay: governance rate) | — | — |
| Composite event bindings | binding receipt at `workflowStateKey("event-bindings", sourceMsgId)`; claim at `workflowClaimKey(workflow, hex(sourceMsgId))` (r2) | `BindingReceiptV1` as outcome record (`source = composite.event-bindings`), with `BindingReceiptV1.MAX_BYTES` lowered from 65,536 (`composition/contracts/.../BindingReceiptV1.java:26`) to 16,384 (`OutcomeKeys.MAX_BODY_BYTES`); a larger receipt takes the existing `RECEIPT_CAPACITY_EXCEEDED` path (`EventBindingWorkflow.java:496`, `:566`, `:610-612`). Envelope sources rely on D5. After-commit sources (`afterSourceId(component, eventId)`, `expiresAt = Long.MAX_VALUE`, `EventBindingWorkflow.java:331-336`, `:348`) are idempotent through the after-commit queue head: each entry is drained once and the head advances in the same transition (`api/transition/AfterCommitEvents.java:26-28`, `Header`, `:91`) (I13 extended, T22) | `CompositeStateMachine` binding-receipt queries (`:753-782`), Studio binding fixtures, `CompositeOutcomePins`. The generic `CompositeWorkflowContext.claim` API stays for release workflows keyed by low-rate entity ids (`EvidenceReleaseWorkflow.java:133`, `ShowcaseReleaseWorkflow.java:111`) |
| `asset-payments` intents | `used/`, `used-queue/`, `used-queue-meta` | D6 window, `TIME_MS`, id = `IntentId`, expiry = `notAfterMs` | `AssetPaymentsDomainApi` replay/intent views, payments client, gateway QA harness (`qa/harness/asset-gateway/GatewayDevnet.java`, `publication-drills.sh`) |
| `asset-payments` receipts | none (already outcomes) | root moves into the entry (D2); `receipts.retention` becomes tier policy | `OutcomeProofVerifier`, payments client `outcomes.ts`, REST outcome route, `DataAvailability.java` |
| `asset-payments` kept (r2) | none: issuer commands (`issuer-used*`, `issuer-receipt*`) stay on their permanent receipt guard (low rate, high consequence); `claim-seq`, `claim-index`, `gov-seq`, `gov-history`, `forced-transfer`, `frozen-index`, `kyc-verifier-index` stay (D8); `x/`, `c/`, `claim/`, `claim-status/`, `payout/`, `escape/`, `deposit/`, `intent-claim/`, `forced/`, controls, grants stay | — | gateway validators unchanged |
| KvRegistry, Balances, DocTrail, Approvals | none | — | regenerated goldens only |
| EUTXO, EUTXO-ZK, ZkGate | **experimental, not refactored; per-event growth remains** | — | — |

Framework-wide (every chain): D1–D3 entry, D5 validity rule, D9 tiers. Tools: REST (`AppChainResource` outcome and
message-proof routes), the generic console, the appchain CLI (`NewCommand`/`SealCommand` chain settings: removed
`machines.finalized-*` keys, `max-ttl-seconds` in the profile, the storage tier), devtools, Studio fixtures
(`tooling/studio/src/test/fixtures`, `StudioFixturesIT`), the showcase scripts and catalog, and the docs that name
the removed settings (`docs/appchain/PROOF_LAB.md`, `docs/appchain/state-machines/ordered-log.md`,
`docs/site/concepts-state-and-proofs.md`, showcase docs).

## 7. Compatibility and migration

- **Wire and storage formats changed in place:** the entry key and value (D1–D3); the removal of `~ox/root`,
  `~ox/queue*`, FMI keys and the listed per-machine keys; D6 keys under component namespaces; the block-validity rule
  E1/E2 (D5); `MessageProofPackageV1`, `AuthenticatedMapProofBundle` and outcome-proof shapes; the on-chain claim of
  `BlockMessageRootAnchorValidator`; `BindingReceiptV1.MAX_BYTES`.
- **Unchanged:** block header and hash, `messagesRoot`, state-root algorithm, votes, certificates, anchor datum,
  genesis identity rules, asset-gateway validators, the `OutcomeRecordV1` and `ListCommitment` formats.
- **Chain identity (r4.5).** The state-commitment format fingerprint is unchanged by this ADR. The refusal comes
  from a node-local ledger format id instead: the store meta key `ledger_format`, value `yano-x-app-ledger/adr-071`,
  checked when a store opens, before `AppLedgerStore.verifyRetainedStateIdentity`. A store with blocks whose id is
  missing or different is refused, with a message to wipe it and redeploy; there is no upgrade path. A store with no
  block is treated as new and is stamped. The offline cutover tools refuse such a source store the same way.
  Snapshots are checkpoints of a store and carry the id. The id is not part of the state root, the genesis identity
  or any on-chain digest. A stale chain therefore fails at start, not mid-run.
- **Settings removed:** `machines.finalized-block-message-root.*`, `machines.finalized-message-index.*`,
  `receipts.retention` (genesis); the `max-ttl-seconds <= 0` fallback. **Added:** `yano.app-chain.storage.tier`
  (node-local), `max-ttl-seconds` in the consensus profile.
- **Migration:** new chains only. Development chains, goldens, fixtures and compiled script hashes are regenerated
  per milestone (D12).

## 8. Invariants

| ID | Invariant | Constrains |
|---|---|---|
| I1 | Every finalized block H ≥ 1 has exactly one entry at `entryKey(H)`, written by the core kernel while executing H, never changed or deleted; no application write can reach that key. | D1 |
| I2 | `entry(H).messagesRoot`/`messageCount` equal header H's `messagesRoot` and message count; `outcomesRoot`/`outcomeCount` equal the `ListCommitment` over H's outcome records in ordinal order; `timestampMs` equals header H's timestamp. | D1, D2 |
| I3 | `entry(H).parentStateRoot = header(H−1).stateRoot` (genesis state root for H = 1). | D3 |
| I4 | No in-scope machine writes an MPF key per message other than an entity update or a D6 marker. | D4, D6, D8, D10 |
| I5 | An id accepted into a D6 window at block H is refused in every later block: by marker presence while the marker exists, and by the caller's expiry check after the sweep deletes it, which happens only when `maxExpiry < now`. | D6 |
| I6 | Every expiry, sweep and validity decision uses only header fields and committed state; never a wall clock. | D5, D6 |
| I7 | Live non-entry MPF keys are bounded by `entities + Σ windows`, flat in the number of events at a constant rate; a window holds the ids of one `maxSpan` while the sweep budget covers what expires, and at most about two spans of ids after the insert rate drops (r4.3); entries grow by exactly one per block. | all |
| I8 | Derived indexes and the outcome body store are never read by `apply`, admission or a validity rule, and are rebuildable from blocks. | D8, D9 |
| I9 | A key proved by a Cardano exit or withdrawal validator is deleted only after the L1 event that retires it is final. This ADR deletes none. | D10, D11 |
| I10 | Blocks are the authoritative record: every removed per-event fact is in a block, reproducible by replay, or committed by an entry. | D8, D9 |
| I11 | Every verifier, on-chain included, derives the entry key from the height; no verifier accepts a key from its input. | D1, D11 |
| I12 | A non-durable envelope in block H satisfies E1 against H's own timestamp in every path that builds or accepts H; a finalized non-durable id stays in the dedupe set until a block with `ts > expiresAt` is finalized; no non-durable id appears in two finalized blocks. | D5 |
| I13 | Replay from genesis or a snapshot reproduces every state root, entry, outcome record, E2 dedupe set and D6 window bit for bit; an after-commit cascade source is processed at most once. | D2, D5, D6, D9, D10 |
| I14 | Proof pruning keeps the normal window and never removes the trie version of an anchored height at or after the latest L1-stable anchor (stable and pending anchors). (new in r2; revised in r3 and r4) | D9 |
| I15 | A message-proof package accepted on certificate finality binds the certified block to the inclusion proof's height, `messagesRoot` and leaf count. (new in r2) | D4, D11 |

## 9. MPF cost

**Model (estimate).** In an MPF the key is hashed to a 64-nibble path and each branch node commits to its 16 children
through a 4-level binary Merkle tree. One update therefore recomputes, per level on its path, about 4 sibling-pair
hashes plus the node hash, and one leaf hash. With N live keys the path depth is about `log16 N`:

| Live keys N | Depth ≈ log16 N | Blake2b per isolated update (≈ 5 per level + 2) |
|---|---|---|
| 10^6 | 5 | ≈ 27 |
| 10^8 | 6.6 | ≈ 35 |
| 10^9 | 7.5 | ≈ 40 |
| 3 × 10^9 (one year of per-event keys) | 7.9 | ≈ 42 |

These are estimates from the scheme, not measurements of the pinned CCL `0.8.0-pre7` MPF; M0 measures them. Within a
block, updates share upper levels, so the per-update cost falls as blocks grow; reads walk the same depth through
RocksDB, and the cache-miss rate rises with N (run 7: state reads 10%).

**What bounding changes.** Hash count per update grows only logarithmically, so the CPU gain from bounding is
moderate (≈ 40 → ≈ 30 hashes per update at payments scale, estimate). The larger gains are:

- **fewer updates per event:** payments intents drop from three replay puts and two later deletes to one put and one
  delete; AuthenticatedMap drops its receipt put; role workflows drop their result put; bindings drop their receipt
  and claim puts;
- **a working set that fits in cache:** a bounded trie keeps upper levels and hot accounts resident, where an
  ever-growing trie does not;
- **disk:** with proof pruning on (D9), retained versions are bounded by the window, so disk per payment stops
  accumulating in the trie. Retained history (bodies, ids, outcome records) grows by tier and is measured separately
  (T16).

**Per-block entry cost.** One update per block (blocks are built only when there are messages,
`AppChainEngine.java:1228-1230`). At one block per second that is about 31.5 M entries a year, about 1% of the
3 B per-event keys it replaces (estimate).

## 10. Verification

Independent evidence only: no expected value is derived from the code under test.

**Unit and component.**

- **T1** Run-7 reproduction: disk per payment, JFR split and per-message cost on today's code (baseline for M0).
- **T2** Entry value vectors: hand-built CBOR for a 1-, 2-, 3- and 4,096-message block with and without outcomes,
  computed by an independent script (Python `hashlib.blake2b`), checked against the Java encoder and the julc
  verifier.
- **T3** I2/I3 property test over random blocks on both pipelines: entry fields equal header fields, the parent
  root and the independent list root; an application write to `entryKey(H)` is refused.
- **T4** On-chain key derivation: `prefix ‖ u64be(H)` in Plutus equals the Java key for H = 1, 2^32 and 2^63−1; a
  record at any other key fails for the claimed height.
- **T5** Outcome path on-chain: pass-through steps, count binding, domain binding; negative: wrong count, wrong
  domain, swapped sides, record with wrong `source`.
- **T6** Historical state on-chain: balance at H via `entry(H+1)`; negative: `entry(H)` used instead of `entry(H+1)`,
  wrong height. (r4) With distinct anchor and tip roots, the `entry(H+1)` path generated from the anchor's trie
  version verifies against the anchor root, and the path generated from the tip is rejected against it.
- **T7** E1 boundaries in seconds: `expiresAt = ts` accepted, `ts − 1` rejected; `expiresAt − ts = max-ttl-seconds`
  accepted, one more rejected; `expiresAt = 0` rejected at ingress and in a block on a non-durable topic;
  `expiresAt = Long.MAX_VALUE` on a non-durable topic rejected without overflow; durable topics exempt;
  `max-ttl-seconds = 0` refused at configuration. Applied in the builder, fresh votes, re-proposals and catch-up.
- **T8** E2: a replayed id inside the window is rejected; outside it E1 rejects it; a node restored from a snapshot
  rejects the same replays as a node that replayed from genesis. Boundary (r3): with `max-ttl-seconds` = 60, an id
  first included in a block at 100,000 ms (`ts` = 100, `expiresAt` = 160) and replayed in a candidate at 160,999 ms
  (`ts` = 160) is refused: the id is still in the set and E1 does not yet reject it.
- **T9** D6 window: replay inside the window refused; deletion only when `maxExpiry < now`; budget and resumable
  offset; dense bucket numbering, with no reads of heights that inserted nothing (r3); HEIGHT domain at the
  `deadlineHeight` boundary; the id is the statement digest, so two statements with the same caller identifiers but
  different content are distinct ids.
- **T10** Per machine: the removed keys are never written (state-diff assertion) and every former receipt is provable
  as an outcome.

**Cluster and durability.**

- **T11** Multi-node cluster: identical height, root, profile, genesis and capability-manifest digest; finality
  certificates; message, outcome and historical-state proofs from every node.
- **T12** Restart, catch-up, rollback and replay from a snapshot: root parity, identical outcome records, identical
  window contents and dedupe set (I13).
- **T13** Tiers: a `prune-history` node refuses an out-of-window Q-A/Q-C with a typed `STATE_PRUNED`/`PRUNED`
  answer; `prune-proofs` answers Q-B and Q-C for any height and serves catch-up from height 1 after its trie versions
  are pruned; `archive` answers everything; a replaying node regenerates the same
  record.
- **T14** On-chain budgets for D11's three verifiers under the protocol-parameter limits current at test time, each
  with a v1 and a v2 anchor datum read through `acceptedAnchorState` (r3).

**Large state.**

- **T15** Prefill fixture: 100 M and 500 M MPF entries loaded directly into RocksDB (accounts with realistic key
  distribution), then 1 M payments: per-update hash count, ns per update, read latency, disk, compaction, cache hit
  rate; with and without D6 (M0, then M6).
- **T16** Bounded-growth run (r2): payments at 96/s for a simulated month (250 M payments) on 1 M accounts. Asserts
  that live **non-entry** keys plateau after the first window and that entries grow by one per block (I7). Retained
  history bytes (block bodies, id lists, outcome records, trie versions) are measured and reported separately per
  tier.
- **T17** Burst: 5,000-message blocks for 10 minutes; the window backlog drains after the burst.
- **T18** WAN run comparable to run 7, before and after.
- **T19** Showcase script and distribution contracts; `verifyArtifactInventory`, `verifyJvmOnlyBuild`.
- **T20** Packaged smoke test of the built ZIP (`.agents/skills/smoke-yano-x-release/scripts/smoke_release_zip.sh`).

**New in r2.**

- **T21** Anchor lag (narrowed in r3): with `retain-heights` smaller than the distance to the latest L1-stable
  anchor, the anchored version is kept and versions between it and the window are pruned; a state proof (Q-A step 2
  or 3) against the current anchor is served by any node, and a message proof (Q-B) by nodes that hold that block's
  message ids. An L1 rollback to the previous anchor still finds its root (I14). (r4) With a stable anchor at 100
  and a pending anchor at 200: a proof at 200 is served before 200 is stable; after a rollback, a proof at 100 is
  served; when 200 is promoted to stable after leaving the normal window, its version is still there.
- **T22** After-commit idempotency: a drained after-commit entry is never cascaded twice, across restart, catch-up and
  replay, with the binding claim key removed (I13).
- **T23** Largest receipts: binding receipts at exactly 16,384 bytes are accepted and provable as outcomes; one byte
  more takes `RECEIPT_CAPACITY_EXCEEDED` deterministically on every node. AuthenticatedMap (r3): a batch of 128
  mutations with 128-byte keys, whose encoded receipt exceeds 16,384 bytes, is refused on every node before any
  write, and the largest accepted batch is provable as an outcome.
- **T24** Sustained fan-out after expiry: messages that each insert many window ids (up to the 32-authorization
  case) for longer than the expiry span. While each block's budget covers the ids expiring in it, the live marker
  count stays bounded by the ids of one span plus one block's budget. (r4.3) After a rate drop (640 ids per block for
  one span, then 20 per block) the budget falls below what expires: the sweep carries an offset forward (64 at the
  first low-rate block), live markers stay within the ids of the current span plus one earlier span (about two spans),
  and the backlog drains (I7).
- **T25** Certificate path: a package with a valid certificate for a different block, or with a different
  `messagesRoot` or count, is rejected (I15).
- **T26** (r3) `statementDigest` covers `deadlineHeight`: two authorizations that differ only in `deadlineHeight`
  have different digests, and a statement re-signed with a later deadline is a distinct window id that cannot extend
  the life of a consumed one.

## 11. Milestones

Each milestone is a PR stacked on this ADR's branch, in order, and changes the format together with **every** reader
of it (SDK, on-chain, client, console, CLI, devtools, Studio fixtures, docs), so no milestone leaves a tool reading a
format that no longer exists.

| ID | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | Measurement: T1 baseline, the T15 prefill fixture and harness, MPF cost counters. No behaviour change. | ADR accepted | T1 and T15 baseline recorded with commands and commits |
| M1 | Entry in place (D1–D3): kernel writer on both pipelines, literal key, new value; wrapper and settings deleted; outcome root folded in (D2); `~ox/root`/`~ox/queue` and `receipts.retention` removed; `BlockMessageRootOnChainVerifier` on the literal key and new value; `MessageProofVerifier` (with the I15 binding), `OutcomeProofVerifier`, `PortableProofBundle`, payments client `outcomes.ts`, console, REST, CLI settings, showcase, devtools, Studio fixtures regenerated | M0; PR #187 at `5dfe452ab` or later merged or folded in, with T4 and T25 passing against it; PR #188 | T2–T4, T11 (proofs), T25; I1–I3, I11, I15 |
| M1b | (split in r2) New on-chain verifiers `BlockOutcomeOnChainVerifier` and `HistoricalStateOnChainVerifier` on `acceptedAnchorState`, with their conformance vectors | M1 | T5, T6, T14 |
| M2 | FMI removed (D4) from OrderedLog, `OrderedLogKernel`, the wrapper and the runtime; `MessageProofPackageV1`, `ProofSubjects`, console, devtools `ObservationQualification*`, showcase catalog, docs; FMI moved into `state-machines/zk` for ZkGate | M1 | T10 (ordered log), T11; I4 for the ordered log |
| M3a | (split in r2) Envelope rules E1/E2 (D5): builder and every validation path, ingress zero rejection, `max-ttl-seconds > 0` in the consensus profile, bounded dedupe set carried by snapshots | M1; the durable-topic list written from the code | T7, T8, T12; I6, I12, I13 (dedupe set) |
| M3b | (split in r2) The D6 library helper with its sweep | M3a | T9, T24; I5 |
| M4 | Stdlib and composition: AuthenticatedMap (receipt → outcome with the receipt cap, direct consumption → window), role workflow and domain actor registry (`r/c/` → outcome), composite event bindings (receipt → outcome, claim key removed, receipt cap); `AuthenticatedMapProofBundle`, domain APIs, `AuthenticatedMapAuthorizationCli`, console panels, Studio fixtures, evidence presets | M3b; `statementDigest` covers `deadlineHeight` (T26) | T10 per machine, T11, T12, T22, T23, T26; I4, I13 |
| M5 | (narrowed in r2) `asset-payments` intents on D6; domain API intent views, payments client, gateway QA harness. Issuer commands and every index and history stay | M3b, M4 | T10 (payments), T11, T12, T16, T17; I4, I9 |
| M6 | Storage tiers (D9): `storage.tier` profile, anchor-bounded proof pruning, body pruning, outcome-store and id-index retention, replay-from-snapshot tool, typed tier answers on the history routes, archive status warning; then qualification | M5 | T13, T15 after, T16, T18–T21; I7, I10, I13, I14 |

Every milestone runs `test`, `verifyArtifactInventory` and `verifyJvmOnlyBuild`; M1, M4, M5 and M6 also run the
showcase contracts and `integrationTest`; M1, M1b and M3a run `cryptoTest`.

## 12. Risks

- **E1 rejects honest messages** if a client's TTL choice is at the edge. Mitigation: ingress already refuses
  `expiresAt` beyond the TTL bound; M3a adds an admission refusal of `expiresAt < ts(tip)`, for peer envelopes and
  local submissions alike, so a client learns at submission. E1's upper bound is relative to the block timestamp,
  so a message stamped at exactly `now + max-ttl-seconds` by a node whose clock leads the proposer's could exceed
  it. M3a therefore stamps every local TTL (submissions, consensus, observations, anchors) at most
  `max-ttl-seconds` less `maxForwardSkewMs` in whole seconds, and `default-ttl-seconds` may not exceed the bound.
  There is no separate ingress cap: a peer envelope stamped beyond a candidate's bound stays pooled, takes no
  block slot, and is carried once a block's time admits it. T7.
- **Sweep backlog under sustained overload.** The budget is twice the ids inserted, so the backlog drains; after a
  rate drop it can hold up to about one span of expired ids while it drains (r4.3). Replay safety never depends on
  the sweep (I5). T17, T24.
- **Losing history if no archive exists.** Bodies and old trie versions outside every node's window are gone. Operator
  policy with a status warning (Q8).
- **Proof-serving cost moves to archives.** Old Q-A answers need an archive or a replay. Documented in the tier table.
- **Order of landing with the open payments and composite PRs.** Mitigated by stacking on #184 (base) and changing
  each reader in the same milestone.
- **Plutus budget for two MPF proofs** (Q-A on-chain). T14; if it exceeds limits, Q-A on-chain is limited to
  heights near the anchor and documented.

## 13. Related findings (out of scope)

- `app_msgs` grows per message on every node today (§1.2); D5 bounds it for non-durable ids.
- The effects kernel writes `~fx/root/<H>` and `~fx/results/<H>` per block with effects and, in `per-effect` mode,
  `~fx/done/<idHash>` per effect (`api/effects/FxKeys.java:31-49`). Folding them into the entry is Q10.
- The two Merkle rules differ: `messagesRoot` duplicates the last node; `ListCommitment` passes it through and binds
  the count. The entry binds `messageCount`, and the on-chain verifier checks it. Q3.
- `asset-payments` deposits, claims, payouts, escapes and `intent-claim/` are never pruned (ADR-059: "not pruned in
  this revision"). Their rate is the withdrawal and deposit rate, not the payment rate. Folding `intent-claim/` into
  the receipt is deferred with them (Q6).

## 14. Open questions

- **Q1. Sequencing with ADR-059's open PRs.** This ADR stacks on #184. If #130 or #170 change outcome code before
  M1, M1 rebases on them. Lean: no action needed beyond stacking.
- **Q2. Keep the height in the entry value?** **Resolved in r2: remove.** The key binds it (D1, I11).
- **Q3. Unify `messagesRoot` with `ListCommitment`?** It changes the header and vote path. Lean: no; the entry's
  count binding covers it.
- **Q4. Historical absence of a message.** **Resolved in r2: accepted as lost.** A machine that needs absence keeps
  an entity or a D6 marker for it.
- **Q5. Default tier.** **Resolved in r4.6: `archive`; pruning tiers are opt-in** (D9). r2 had chosen `full`,
  which r4.6 removes. `prune-proofs` is the tier that keeps ids, outcome records and the lookup index forever.
- **Q6. Lifecycle pruning of withdrawal and deposit records** (payments `claim/`, `deposit/`, `payout/`, `escape/`,
  `intent-claim/`). **Resolved in r2: a later ADR.**
- **Q7. Evidence registry versions.** **Resolved in r2: they stay as entities.**
- **Q8. Archive requirement.** **Resolved in r2: operator policy plus a status warning** (D9). Since r4.6 every
  node is an archive unless its operator opts into pruning, and only a `prune-history` node reports the warning.
- **Q9. D6 HEIGHT windows and governed authorization lifetimes.** **Resolved in r2:** the genesis cap on
  `maximumAuthorizationLifetimeBlocks` is a size limit only, and governance moves the lifetime freely below it. It is
  not a safety input (D6).
- **Q10. Fold `~fx/root`, `~fx/results` into the entry?** Lean: a later ADR, after effects volume is measured.
- **Q11. Validators compiled before M1.** `BlockMessageRootAnchorValidator` scripts compiled with an earlier claim
  shape exist only on development chains; they are recompiled, with no compatibility path. Lean: no action.
- **Q12. Per-account nonces in `asset-payments`.** Intents are concurrent (random nonce, TTL), so D6 stays the
  default. Lean: no nonce option in this ADR.

## 15. Pinned references

- Yano X `feat/adr-070-compact-proposals-v2` at `2303d7c5a` (all paths unless stated); `origin/main` at `00274933b`
  (lines marked "on `main`"); PR #187 at `5dfe452ab` (r2 cited `4111b7aac`); PR #188 at `4fbd9a042`.
- yaci-core `0.5.0-pre16-f57fc88-SNAPSHOT` (`gradle/libs.versions.toml`): `AppMessage.isExpired(long)` read from the
  jar's bytecode.
- julc stdlib `0.1.0-pre20` (`gradle/libs.versions.toml`): `Builtins.integerToByteString(boolean, long, long)`
  present in the jar.
- cardano-client-lib `0.8.0-pre7` (MPF implementation, `com.bloxbean.cardano.vds.mpf`).
- ADR-059 `adr/059-cardano-asset-gateway-and-multi-asset-payments.md` at the base commit, D14 r28 (line 2292) and §7
  addition 15.
- ADR app-layer/037 §2.4, §12.4, §12.5.
- Run-7 evidence directory `yano-x-drill-evidence/m4a/wan-cluster/run7/` (the figures in §1.1 are reported, not
  there).

## Revision history

- **r1** (2026-12-11): initial proposal.
- **r2** (2026-12-11; responds to the combined Fable and Codex review of `b0d38be5f`, triaged by Fable):
  - F1 → D1: the core kernel writes the entry after `outcomeBlock.finish` on both pipelines, with the parent state
    root passed in, under the literal reserved key `~yano/finalized-block-messages/v1/block/` ‖ u64be(H), past the
    application writer guard; the wrapper is deleted; PR #187 cited; I1, T3, T4, M1.
  - F2 → D5: E1 applies against the candidate block's own timestamp in the builder and every validation path,
    including fresh votes; ingress and internal producers reject `expiresAt = 0`; `max-ttl-seconds > 0`; E1 in
    seconds without overflow; I12, T7, M3a.
  - F3 → §1.3, §6: `workflowClaimKey(workflow, sourceMsgId)` listed as removed; after-commit cascades idempotent
    through the queue head; I13, T22, M4.
  - F4 → §6: `BindingReceiptV1.MAX_BYTES` lowered to `OutcomeKeys.MAX_BODY_BYTES` (16,384) with the existing
    `RECEIPT_CAPACITY_EXCEEDED` path; T23, M4.
  - F5 → D9: `full` keeps outcome records and the lookup index forever and prunes only trie versions and block
    bodies; the E2 dedupe set is retained by block time and travels with snapshots; §5, T8, T13, Q5.
  - F6 → D4: the certificate path stays bound to the message path (evidence block at the proof's height, equal
    `messagesRoot` and count); PR #187; new I15, new T25, M1.
  - F7 → D6: the replay id is the digest of the complete signed statement; issuer commands stay on the permanent
    `issuer-receipt` guard, reversing their inclusion in M5; §6, D8, T9.
  - F8 → D6: sweep budget `max(64, 2 × ids inserted this block)`, counting derived commands; new T24.
  - F9 → D8, §6, M5: `claim-seq`, `claim-index`, `gov-seq`, `gov-history`, `forced-transfer`, `frozen-index` and
    `kyc-verifier-index` stay in state; M5 covers intents only.
  - F10 → D1, D3: `timestampMs` added to the entry; `parentBlockHash` removed; height removed from the value (Q2);
    the redundant height check at `ObservationQualificationMembership.java:254` dropped; I2, I3.
  - F11 → D6: a library helper under the component's own namespace; no reserved prefix, genesis declaration or
    framework sweep; the time margin and maximum span are not safety inputs; I5, Q9.
  - F12 → D9: pruning never passes the latest anchored height, and on-chain proofs target the current anchor; new
    I14, new T21, M6.
  - F13 → T16 asserts a plateau of non-entry live keys with entries growing one per block, and measures retained
    history bytes separately; I7.
  - F14 → §11: M1 split into M1 and M1b (the two new on-chain verifiers); M3 split into M3a (E1, E2) and M3b (D6).
  - Not accepted in r2: moving `ap/intent-claim` into the receipt; deferred with Q6.
  - Q2, Q4, Q5, Q6, Q7, Q8 and Q9 marked resolved with the reviewers' answers.
- **r3** (2026-12-11; responds to the re-review of `bfa78b02d`, triaged by Fable):
  - D5 E2, I12, T8: a non-durable id stays in the dedupe set until a block with `ts > expiresAt` (whole seconds) is
    finalized; the millisecond cutoff and the skew term are removed; T8 adds the 60 s boundary case (first inclusion
    at 100,000 ms, candidate at 160,999 ms, refused).
  - M1 gate, header, §15: PR #187 pinned at `5dfe452ab` or later (literal key, kernel writer, certificate binding);
    T4 and T25 pass against it.
  - D11, T14, §5, M1b: all three on-chain proof paths use `acceptedAnchorState` and are tested with v1 and v2 datums;
    PR #188 cited for the message-root path.
  - D9, I14, T21, §3, §5: the pruning floor is the latest L1-stable anchored height, kept as one version in addition
    to the normal window (not every version since the anchor), so an L1 rollback to the previous anchor still finds
    its root and a stalled anchor does not grow disk; machine retention floors unchanged; T21 adds the rollback and
    separates state proofs (any node) from message proofs (nodes holding the block's ids).
  - D2/§6, T23: AuthenticatedMap follows the binding-receipt rule; a batch whose encoded receipt would exceed 16,384
    bytes is refused before any write; tested with 128 mutations and 128-byte keys.
  - D6, T9: buckets numbered densely, `b/<seq>`, head and tail sequence in meta.
  - D6, M4, new T26: `statementDigest` must cover `deadlineHeight`, checked before M4.
- **r4** (2026-12-11; text fixes from the verification of `0d673c98e`, confirmed by Fable):
  - D9, I14, §3, §5, T21: pruning never removes the trie version of any anchored height from the latest L1-stable
    anchor onward (the stable anchor, pending anchors, and so anything an L1 rollback can restore); earlier anchors
    need no pin; T21 adds a proof at a pending anchor, a proof at 100 after rollback, and promotion of 200 to stable
    after it left the normal window.
  - §5 Q-A step 2: the `entry(H+1)` path is generated from the trie version of the trusted root used, not the tip;
    the serving wording is corrected; T6 adds the anchor-generated versus tip-generated pair.
  - Notation lines wrapped to 120 characters.
- **r4.1** (2026-12-12; text alignment with M2, after acceptance): D4 and §6 say the ordered log writes no state; the
  tip key goes with the per-message records.
- **r4.2** (2026-12-12; text alignment with M3a, after acceptance): §12 describes the local stamping headroom
  (`max-ttl-seconds` less the forward skew) and drops the separate ingress cap.
- **r4.3** (2026-12-12; text alignment with the M3b review, after acceptance): D6 gives every window a required
  `maxSpan` (an expiry further ahead is refused) and sorts a bucket's ids; the insert follows the statement's other
  checks. T24 and I7 state the honest bound: one span of ids while the budget covers what expires, about two spans
  after a rate drop, with the rate-drop case in T24.
- **r4.4** (2026-12-12; text alignment with the M4a review, after acceptance): D6 describes plan-carried windows. Such
  a window closes per committing command, the budget is per close, idle blocks do not sweep, and the residue is
  bounded by I7.
- **r4.5** (2026-12-12; text alignment with the store-format check, after acceptance): §7 "Chain identity" says the
  format fingerprint is unchanged and that stores written before the ADR-071 formats are refused through the
  node-local `ledger_format` meta id (`yano-x-app-ledger/adr-071`), checked at open before
  `verifyRetainedStateIdentity`; a store with no block is treated as new.
- **r4.6** (2026-12-12; maintainer decisions during the M6 review, after acceptance):
  - `archive` is the default storage tier, and pruning is opt-in (D9, Q5, Q8). A node keeps all history unless its
    operator chooses to prune.
  - The tiers are `archive`, `prune-proofs` and `prune-history`; `full` is removed, with no alias. `prune-proofs` is
    new: it prunes trie versions only, keeps every block and serves catch-up from genesis. `prune-history` is r2's
    `pruned`. The archive-peer warning applies to `prune-history` only. The startup refusal of a raised tier follows
    the new set (D9). Q-A to Q-C, the node table and T13 use the new names.
- **r4.7** (2026-12-15; implementation alignment): D9 says how trie-version pruning runs. It no longer holds the
  exclusive state lock across the mark phase; it takes it briefly at the start of a pass and sweeps in short steps.
- **r4.8** (2026-12-16; implementation alignment): D9 says the mark phase reads nodes with parallel workers, set by
  `state.proof-pruning.mark-threads`.
- **r4.9** (2026-12-18; implementation alignment): D9 says a stop ends a running pass without failing it, that the
  mark does not resume across restarts (a node must stay up for one whole pass), and that a start schedules its first
  pass one interval after the last completed pass.
