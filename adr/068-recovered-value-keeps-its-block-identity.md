# ADR-068 — A recovered prepared value keeps its block identity

- **Status:** Accepted (2026-12-13, r14) by the maintainer. r2–r10 fold in nine review rounds
  (Fable accepted r8; Codex); see the revision history.
- **Prerequisite:** the commit-after-timeout safety fix (D10), branch `fix/no-commit-after-timeout` (PR #144, head
  `73e13eb4c`), merged into `integ/payments-final`. ADR-068 must not land before it.
- **Amends:** core Yano ADR app-layer/036 §4.2 (a value carried into a higher view is re-proposed with the higher
  view, a new proposer and a new justification) and §4.7 (every finalized view > 0 block carries its new-view
  justification). Since ADR-064 the application ledger is owned by Yano X, so the amendment is made here. A
  one-line pointer in the Yano docs is a separate, non-blocking PR (Q3).
- **Builds on:** ADR-036 (certified view change, protocol v2, app-block v3), ADR-008.2 §2.4 (certified history is
  mode-independent; the certificate is the legitimacy proof), ADR-041 (Yano X recovery analysis).
- **Evidence base:** `origin/main` at `00274933b`. Every path and line below was read at that commit. The PR stack
  top `origin/fix/accepted-message-loss` at `2fa579186` was also read (§5.4).
- **Numbering note:** Yano X uses 057–061 and 065–067 (067 is PR #140); core Yano uses up to 065. 068 is unused in
  both repositories, in every open pull request and in every remote branch.
- **Risk:** high. It changes how consensus re-proposes a recovered value and what a finality certificate carries.
  It changes no block header, block hash, value hash, state root, anchor datum or proof subject.

**Notation.** D1–D11 are decisions, I1–I8 invariants, T1–T11 tests, M0–M3 milestones, Q1–Q3 questions (all
answered). Cite them as 068-D3 and so on. `engine/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `api/` is
`framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`, `cardano/` is
`framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/`, and `sdk/` is
`sdk/client/src/main/java/org/yanoproject/x/client/`. Unqualified line numbers are in `engine/AppChainEngine.java`.

## 1. Context

### 1.1 How recovery works today

A block's identity is `blockHash`: blake2b-256 over the canonical v3 header plus the proposer and the digest of the
justification (`api/codec/AppBlockCodec.java:44-57`, header fields `:219-232`). The header contains `view`. The
`valueHash` covers version, chain id, height, context digest, `prevHash`, L1 reference, timestamp, messages root and
state root, and excludes view, proposer and justification (`:71-83`). Both hashes are in every vote:
`commit(h, view, ctx, blockHash, valueHash)` (`api/consensus/ConsensusDigests.java:17-20`, `:45-61`).

When a view times out and the new-view certificate carries a prepared QC, the next leader must carry that value.
`recoveryCandidate` loads the persisted prepared block and checks it against the QC's `blockHash` (`:1060-1077`),
then **rebuilds** it with `currentView`, `signer.publicKey()` and `currentJustification` (`:1078-1082`). The new
block has the same `valueHash` and a new `blockHash`. A follower accepts it as `PREPARED_VALUE` when the QC's
`valueHash` equals the proposal's (`:1741`); when it holds the prepared bytes it also checks those bytes against the
QC, not against the proposal (`:1742-1747`). Catch-up accepts the rebuilt block on the same `valueHash` rule
(`validHistoricalJustification`, `:1689-1720`). ADR-036 §4.2 chose this on purpose: "the new proposal and final block
record the higher view and its justification".

### 1.2 The fork

A 2-of-3 group A, B, C at height `h`:

1. View 0. A and B prepare and commit block X. A receives both commits, builds the certificate
   (`maybeFinalize`, `:1980-2001`), finalizes X with hash H0 (`commitRound`, `:2112-2128`) and broadcasts the cert
   notice. A then becomes unreachable, so B and C never receive the notice.
2. B and C time out. B's timeout carries its prepared QC for X. B, the view-1 leader, re-proposes X through
   `recoveryCandidate`: view 1, proposer B, justification NewView(1). Its hash is H1 ≠ H0.
3. C accepts on `valueHash` (`:1741`). B and C prepare, commit and finalize at H1.
4. All three state roots at `h` are equal. Tip hash, every later `prevHash`, the rotating-leader seed (which hashes
   `ledger.tipHash()`, `:1868`) and everything else bound to `blockHash` differ. A cannot reconcile:
   - live proposals for `h+1` fail A's prev-hash check (`:1220`);
   - catch-up skips heights at or below the tip (`:623`) and requires `prevHash == tipHash` at `tip+1` (`:642-650`);
   - cert notices at or below the tip are dropped (`:2065-2066`).
5. A stays at `h` until an operator resyncs it (§8).

If A is reachable when B and C time out, `handleTimeout` answers with A's finality (`:1500-1502`,
`respondWithKnownFinality`, `:1530-1569`), B and C adopt H0 (`adoptFinality`, `:1599-1615`), and no fork occurs.
The fork needs A to finalize and then be cut off before any timeout reaches it.

### 1.3 What the fork does and does not do

Two **different values** are never finalized at one height: both blocks carry the same `valueHash`, so the same
messages, L1 reference, timestamp and state root. The damage is a stranded member: lost liveness for A, and a
disagreeing `blockHash` at `h` in everything A derives from or publishes about that block. Until this ADR lands,
A's REST answers, sink events, eUTxO index rows (`app_block_hash`), state and message proofs, and any metadata
anchor A submits itself name H0 while the group names H1. In the §1.2 delivery order (A is cut off before any other
member holds H0), script anchors cannot carry H0, because each co-signer compares the datum with its own block
(`cardano/ScriptAnchorService.java:871`, `:919-922`). Other delivery orders are not covered by that argument.

### 1.4 Why fix the identity, not the symptom

Any rule that lets the same value acquire a second `blockHash` reintroduces a split whenever finality reaches one
member and not the others. The fix must make "one value, one block" true by construction, for every member, without
rewriting finalized blocks.

## 2. Goals and non-goals

Goals: at most one `blockHash` is finalized per height; stranded members cannot arise from recovery; existing v3
history stays valid byte for byte; votes keep binding their view; the smallest change to wire, storage and SDKs.

Non-goals: repairing members already stranded on v3 (§8 covers them by resync); changing the fault model, leader
selection, prepared-value safety or new-view rules; L1 anchor or exit design; mixed-version operation (D7).

## 3. Options

### 3.1 (a) Re-propose the exact original block; carry the higher view outside the block

The leader of view `v` sends the original prepared block bytes unchanged, plus `v` and NewView(v) in a separate
envelope. Prepare and commit votes sign `(h, v, ctx, blockHash, valueHash)` where `blockHash` is the original H0.
The finality certificate records `v`, because a verifier can no longer read the voting view from the header.

**Feasibility: does the signature need view, proposer and justification from the header?** No. The vote digest
needs the *round* view, so that a view-1 vote never counts as a view-0 vote (ADR-036 §4.2). That view is already a
separate input of the digest (`ConsensusDigests.java:51-55`); it only happens to be read from the header today
(`certifiedVoteDigest`, `:2043-2047`). Proposer and justification digest are in the vote only through `blockHash`.
Safety needs neither in the vote: the proposer's legitimacy and the new-view evidence are checked by each honest
voter before it votes (`:1192-1260`), and a commit quorum is the legitimacy proof for history (ADR-008.2 §2.4,
catch-up comment at `:658-660`). So the header can keep its original view, proposer and justification. The only
format change is that a certificate must say which view it was signed in when that differs from the header view.
That certificate lives outside `blockHash` (`AppBlockCodec.java:22-29`, CDDL `finality-cert`), and certificate
bytes already differ between members today, since each member finalizes with whichever threshold subset of commits
it collected (`maybeFinalize`, `:1980-1994`). Nothing may depend on certificate bytes being identical, so a member
whose certificate says view 0 and one whose certificate says view 1 for the same H0 are already within that rule.

### 3.2 (b) `valueHash` as the chain identity

Tip, `prevHash`, the leader seed, anchors, proofs, receipts, snapshots and indexes use `valueHash`; votes and QCs
keep `(view, blockHash)`. This fixes linkage, but members still store different header bytes, proposers and
certificates at the same height, so "the block at height h" stays node-dependent. Every consumer of `blockHash`
must switch (§5.3: about 48 main-source files on `origin/main`, 4 more on the stack, plus the anchor datum meaning
and every proof subject), `prevHash` changes meaning so `BLOCK_VERSION` must become 4, and existing chains need an
activation height in every verifier and SDK.

### 3.3 (c) Adopt a later certificate for the same value

A member that finalized H0 replaces its tip with a later certificate's block (H1) for the same `valueHash` at the
same height. This needs a rule for which hash wins, rewrites a finalized block and its `blockHash`-keyed records,
and cannot recall what A already published (finalized events, sinks, webhooks, receipts, a metadata anchor). It
repairs the symptom after the fact and leaves two finalized hashes in the world.

### 3.4 Comparison

| | (a) original bytes | (b) value identity | (c) adopt later cert |
|---|---|---|---|
| Prevents the split | yes, by construction | yes, for linkage only | no; repairs afterwards |
| One header per height on all members | yes | no | eventually |
| Block header, `blockHash`, `valueHash` | unchanged | `prevHash` meaning changes | unchanged |
| `BLOCK_VERSION` | stays 3 | 4 | stays 3 |
| Anchor datum, on-chain scripts, proof subjects | unchanged | meaning of `blockHash` field changes | unchanged |
| Rewrites finalized data | no | no | yes |
| Main-source files touched | about 17 (§5.1) | about 52 (§5.3) | engine, store, indexers, sinks |
| Existing v3 chains | one drained cutover (D7) | activation height everywhere | continue |

### D1. Choice: option (a)

Option (a) is the simplest correct option: it removes the only source of a second `blockHash` for a value, keeps
every identity external parties depend on, and needs no header or `BLOCK_VERSION` change. (b) and (c) are rejected
(§12). Both reviewers accepted (a); it replaces the earlier `valueHash` proposal.

## 4. Decisions

### D2. A value's block is fixed at its first proposal; execution never sees a certificate

The block bytes (header, messages, proposer, justification; certificate empty) of a value are fixed by the view in
which it was first proposed, its **origin view**. Every later re-proposal of that value carries those bytes exactly.
The header's `view`, `proposer` and `justification` therefore mean "origin view, origin proposer, origin evidence".
`blockHash` and `valueHash` keep their current definitions.

Every execution path builds its context from the block with `FinalityCert.empty()`: the proposer (`:863`), a
follower voting on a proposal (already so, `:1297-1298`), recovery, catch-up and replay. Today catch-up executes the
block with its certificate (`:684`, `:713`), so a state machine that read the certificate (the context snapshots
it, `api/AppBlockExecutionContext.java:163-187`) could compute a different root on a scheme-0 holder and a scheme-1
holder of H0. The actual certificate is verified (D6) and persisted with the block separately (`:2128`). A recovered
value is thus executed exactly as when it was first prepared.

### D3. Re-proposal message

A new system topic `~consensus/repropose` (beside `ConsensusCodec.java:34-40`) carries

```text
repropose = [ target-view : uint, justification : bstr  ; canonical new-view certificate for target-view
            , block : app-block ]                         ; origin bytes, certificate empty
```

A follower handles it in this order. Steps 1–8 are read-only: they mutate no view, round, lock or pool state, so a
non-leader, stale or invalid `repropose` (including one from the right leader with a valid NewView and a bad block)
leaves the previous round intact.

1. Bounded canonical decode (size bounds in D11).
2. The envelope sender is `leaderFor(h, target-view)` (`:1860-1876`, a pure function of height, view and tip; today's
   rule at `:1214-1218`), `h` is `tip + 1`, and `target-view ≥ currentView` and within the future-view lead
   (`:1197`). Equality is normal: the standalone NewView may have been installed first, or the leader re-gossips
   after a restart.
3. The embedded certificate is a valid NewView for exactly `(h, ctx, target-view)` with no finality reference
   (`validateNewView`, `:1650`, which only verifies), and its highest prepared QC exists. It is **not** installed
   yet; the round view is `target-view`, read from the certificate.
4. Duplicate check: an existing pending round is kept only if it has the same `(h, roundView, blockHash)`; the
   message is then an echo. Today the check is on `blockHash` alone (`:1189-1191`), which would drop a view-1
   re-proposal of the view-0 H0 as an echo.
5. `blockHash(block)` **and** `valueHash(block)` equal the QC's (today `valueHash` alone, `:1741`).
6. `block.prevHash == tipHash` and parent-timestamp monotonicity hold; messages root, context digest, structural
   profile, size (D11) and message signatures pass, as for any proposal.
7. The origin header is legitimate: view 0 with empty justification, or `validHistoricalJustification` for its
   origin view (`:1689-1720`); its proposer is a member at `h`.
8. The time, expiry, L1-reference and observation rules below pass.
9. Only now: install the NewView if `target-view > currentView` (`installNewView`, `:1836-1851`, as a standalone
   `~consensus/new-view` would; it is already installed otherwise), replace a lower-view round (a same-view round
   with another `blockHash` is refused by the lock rule, `:1307-1318`), re-execute and compare the state root (D2),
   persist the lock and vote. A failure in this step leaves the member in the new view with no round, the same state a
   standalone NewView produces.

**Time, expiry and L1 rules.** Parent-timestamp monotonicity applies to every proposal. Forward skew (`:1266-1273`),
the stack's backward skew (stack `:1290-1296`) and live message expiry (`isExpired`, `:1285`) apply to fresh
proposals only; an exact QC-certified prepared value is exempt from all three. Branch `fix/idle-view-change`
(`a6cb831a8`) adds the expiry exemption to the current engine. For the L1 reference, the `UNKNOWN` exemption
(`:2611-2620`) applies to `repropose` only; a fresh `propose` at `view > 0` gets the view-0 rule (not voting),
where today any `view > 0` block is exempt (`:2612`). For the mandatory observation prefix
(`verifyProposalObservations`, `:2433-2441`) and for each observation (`:2472-2503`), which today refuse
`UNKNOWN` for every proposal, a `repropose` follows one rule: `UNKNOWN` (the point is outside the local live window,
typically older than it) is accepted on the strength of the prepared QC, `AHEAD` defers, `MISMATCH` rejects. Fresh
proposals keep today's verdicts.

For a `repropose` the prefix **completeness** rule (a missing expected observation that would still fit is
`MISMATCH`, `cardano/AppChainSubsystem.java:426-440`) is not re-run: the bytes are exactly the QC-certified value,
and a quorum already judged completeness when it prepared them. The included observations are still checked for
structure, order and real L1 contradiction (`MISMATCH`), evaluated at the block's own L1 reference, not the latest
L1 block (epoch eligibility today uses `latestAppliedBlockNumber`, `cardano/L1EpochObservationCoordinator.java:306-311`,
reached from `cardano/AppChainSubsystem.java:416-429`). So a local epoch job that became `READY` after the prepare
cannot turn the unchanged block into `MISMATCH`.

Validation reads are side-effect free. Today the prefix lookup goes through `mandatoryObservationFacts`
(`cardano/AppChainSubsystem.java:341-345`): on the non-journal path `drainInjectable` removes entries
(`cardano/L1ObservationService.java:338-348`), and on the journal path it persists `SEEN_UNSTABLE → STABLE_PENDING`
(`:338-340`, `cardano/L1ObservationJournal.java:228-240`) before any verdict. M2 removes both effects from
validation.

The prepared hook `markPrepared` (`cardano/L1ObservationJournal.java:296-319`) today throws when a prepared
observation has no journal row. For a `repropose`, a QC-backed observation without a row (it was accepted as
`UNKNOWN`) is recorded as prepared instead; a row with different bytes is still rejected (`:316-318`), and fresh
proposals still require the row.

**Fresh proposals at `view > 0`.** `~consensus/propose` with `view > 0` remains valid only as a fresh value, when
the certificate has no prepared QC; a `propose` whose certificate carries one is rejected.

**A leader without the prepared bytes.** The leader looks up the value in `consensus_prepared_value_<h>` and then in
its own durable vote-lock envelope (`voteLockEnvelope`, `:1403-1407`), using the latter only if the envelope's
block has the QC's `blockHash`. This lookup ignores the envelope's TTL (unlike re-gossip, `:1408`): the bytes are
certified by the QC, not by the envelope. A member that voted prepare but never saw the QC holds only that envelope.
If the bytes are still missing it does not build a fresh value (today it does, `:801-835`, and followers reject it);
it behaves like a follower at the view deadline and broadcasts its timeout (`:783-787`), so the view keeps
advancing.

### D4. The round view is separate from the header view

`PendingRound` (`:2825-2838`) gains `view`. Every vote, QC, lock and record uses it instead of `block.view()`:
prepare and commit digests (`certifiedVoteDigest`, `:2043-2047`; `broadcastCertifiedVote`, `:2053-2061`), vote
acceptance (`:2003-2019`), `matchesPending` (`:2021-2028`), the prepared QC (`:1922-1925`), the commit-vote record
(`:1962-1963`), the durable prepare lock (`:873-875`, `:1307-1318`, `:1354`), the duplicate check (D3 step 4), the
commit-after-timeout gate (D10) and the re-gossip envelope (`:880-885`, `:1357`). The lock rule is unchanged:
never two prepares in one `(height, view)`, never a lock moved backwards. A re-proposal of H0 in view 2 by a member
locked on `(1, H0)` is "the same value" under ADR-036 §4.5.

### D5. Finality certificate scheme 1 records the certifying view

```text
finality-cert = [ 0, signatures ]          ; certifying view = header view (unchanged, all existing blocks)
              / [ 1, view : uint, signatures ]  ; certifying view > header view (recovered values only)
```

Scheme 1 is canonical only when `view > header.view`; a scheme-1 certificate whose view equals the header view is
rejected, so every certificate has exactly one encoding. `FinalityCert` (`api/FinalityCert.java:15-24`) gains the
view; the codec and its bounded canonical decoder (`AppBlockCodec.java:199-215`, `:235-260`) follow. The CDDL
(`framework/api/src/main/cddl/appchain/app-block.cddl`) documents both schemes and that scheme 1 carries the view.
Scheme-0 bytes, and therefore every stored v3 block, are unchanged. The certificate adds at most 9 bytes, inside
`MAX_FINALITY_CERT_HEADROOM_BYTES` (`api/AppChainConfig.java:107-108`).

### D6. One verification rule

Every certificate check uses `certView = scheme == 1 ? cert.view : header.view` in
`commit(h, certView, ctx, blockHash, valueHash)`. The commit digest formula and its domain
`yano-appchain-commit-v2` do not change. Call sites: `verifyCert` (`:2083-2110`) for live, cert-notice
(`:2075`) and catch-up (`:703`); `finalityQc` (`:1592-1597`); `respondWithKnownFinality` (`:1533-1534` compare the
timeout's target with `certView`); startup tip check (`engine/AppLedgerRuntime.java:4852-4879`);
`ConsensusDigests.commit(AppBlockHeader)` (`:33-37`) and `AppBlockHeader.commitDigest()`
(`api/AppBlockHeader.java:50`), which gain the certifying view; `EvidenceVerifier`
(`api/evidence/EvidenceVerifier.java:200`, `:328`); `EvidenceBundleCodec` (`:361`); and the SDK `ProofVerifier`
(`sdk/ProofVerifier.java:316-326`, which accepts only scheme 0 today at `:321`). Old verifiers fail closed on
scheme 1.

`adoptFinality` (`:1599-1615`) matches a finality QC to the pending round or the stored prepared value on
`(height, blockHash, valueHash)`, not on the view, because a QC from another view for the same block is the same
finality. The certificate's scheme comes from the QC: scheme 0 if `qc.view` equals the header view, scheme 1 with
`qc.view` otherwise.

### D7. Versioning and cutover

- `BLOCK_VERSION` stays 3 (`api/AppBlock.java:45`). The header, `blockHash`, `valueHash`, the consensus context and
  its protocol version 3 (`api/consensus/ConsensusContext.java:29`), genesis id, consensus profile, commitment
  profile and format fingerprint are unchanged (Q1: no context bump).
- The versioned objects are the new certificate scheme (1) and the new topic (`~consensus/repropose`).
- **Existing v3 history** stays valid: every v3 block, including blocks rebuilt by the old recovery, has a scheme-0
  certificate whose view is its header view, and passes D6 and `validHistoricalJustification`. Replay and catch-up
  of v3 history are byte-identical.
- **Mixed versions are not supported.** A rolling upgrade is not safe for I1: an old member can finalize H0 while
  new members hold a prepared, rebuilt H1 and later re-propose it exactly, which is the §1.2 fork. Every existing
  chain moves to this version in one coordinated, stop-all cutover. **Once the members are stopped, the old build is
  never started again**: restarting it would re-gossip a locked value, sign fresh commits and rebuild it under a new
  hash, which can recreate the fork.
  1. While the old build still runs, run `admin/pause` (`AppChainResource.java:356`; it pauses local submissions) on
     every member and wait until the pool is empty. Then stop all members (stop preserves state).
  2. Install the new build on every member. Its **offline, read-only cutover check** reads each stopped store and
     reports its tip height, `tip_hash`, any `consensus_highest_prepared_<h>` or `consensus_prepared_value_<h>`
     (written at `:1927-1929`, `:1946-1949`) for `h > tip`, and every `consensus_commit_vote_<tip+1>_<view>` record
     with the `blockHash` it names. The operators collect the reports of all members. **Clean:** equal `tip_hash`
     everywhere and no prepared record above it. **Legacy height:** equal `tip_hash` everywhere and prepared records
     for `tip + 1`. **Unequal tips:** see below. A missing report halts the cutover.
  3. **Commit-vote check** (legacy height only). Take the highest-view prepared QC for height `T + 1` across all
     stores (stores can hold QCs from different views). The new build may resolve the height only if every surviving
     commit-vote record at `T + 1` (`T` is the target tip, step 4), on every store, names that QC's `blockHash`,
     whether it is an origin block or a block rebuilt by the old build. This is the only rule; otherwise the chain
     stays halted (see below). The check also evaluates the D11 floor for the current membership, every membership
     epoch already scheduled, and the membership effect of the legacy block, and writes no marker if any fails.
  4. The **target tip** `T` is the agreed `tip_hash` (with unequal tips, the most advanced certified tip, see below).
     The tool writes a cutover marker file beside each store directory, outside the manifest's file set (like the §8
     sidecar), recording `T`, refusing if the store's tip is not `T` or an ancestor of it, and recording a legacy
     height at `T + 1` and its QC's `blockHash` if there is one. Confirm the build (version and binary digest) on
     every member, then start all members on the new build. Success: the height advances past `T` with equal hashes on
     every member (§8 success check), or, on an idle chain, no work is pending and every member reports tip `T`. The
     runbook may submit one no-op message to drive a block.
  5. The new build refuses its first start on a store with no cutover marker file beside it. New stores get the marker
     at genesis. Because the marker is outside the manifest's file set, a store restored from a snapshot (§8) still
     verifies, and the refusal still finds the marker that the tool writes beside the restored store.

  Prepare locks and unfinished rounds above the tip are not checked, and need not be. A member signs a commit only
  after it holds a prepared QC (`enterCommit`, `:1955`, follows `maybePrepare`/`handlePrepared`), and it persists that
  QC and value before committing (`:1927-1929`, `:1946-1949`). If no store holds a prepared QC above the tip, no
  member committed there, nothing is finalized there, and the next NewView carries no prepared QC, so a fresh value is
  allowed after the cutover. A leftover lock can only cost a view.

  **Legacy-height resolution.** The new build starts on the legacy height and re-proposes the exact persisted bytes
  named by the highest-view prepared QC (D3). Why this cannot fork: every store is stopped at the same `tip_hash`, and
  a member commits a block (`commitRound`) before it broadcasts the certificate (`maybeFinalize`, `:1994-2000`), so no
  member finalized `tip + 1` and no certificate for it was sent. A commit vote is recorded durably before it is
  broadcast (`enterCommit`, `:1960-1965`: sign, record, broadcast), so the surviving records cover every commit
  signature that left a member, and the check proves they all name the QC's hash. The new build never rebuilds a
  block, so carrying the exact QC bytes cannot create a second hash for the value. From the restart on, the new build
  continues the persisted round state (QC, locks, commit and timeout records) under its own rules, with D10 in force.

  If the check fails (a record names another hash, such as a view-0 commit for H0 beside a highest QC for a rebuilt
  H1), or the envelope cannot be carried: abandoning a prepared value needs a consensus-context change and is out of
  scope; the chain stays halted and operators escalate.

  For the one legacy height the `repropose` body bound is `P + R(n) + 64` (the block itself stays within `P`). The
  marker records the height and the bound, and three limits admit it there: `maxMessageSize` in `transportConfig`
  (`AppLedgerRuntime.java:1113-1121`; the shared transport takes the maximum over chains,
  `AppLedgerManager.java:160-176`), the shared inbound validator, which today caps every `~` topic at `blockMaxBytes`
  (`verifyByChain`, `AppLedgerManager.java:174`, `:194-207`), and the per-topic check
  (`AppLedgerRuntime.java:1193-1210`). The vote-lock envelope decoder (`ConsensusCodec.java:29-32`) takes the same
  bound so re-gossip after a restart works. Whether the host's app-message transport (yaci) applies its own frame cap
  beyond `maxMessageSize` is not verified here; M2's entry gate checks it against the pinned yaci version, and T6(e)
  sends the largest legacy envelope end to end.

  **Unequal tips.** No store is copied. The most advanced certified tip is the highest tip whose block carries a valid
  certificate for the membership at its height (the certificate proves the signing threshold, so no count of holders
  is needed). Each member is classified by its tip, using the block hash at that height in a store on the most
  advanced tip:
  - **(a)** on the most advanced certified tip `T`;
  - **(b)** a strict prefix: its tip is an ancestor of `T`;
  - **(c)** on a conflicting certified tip at or above a fork height (a stranded member, §1.2). Two conflicting
    certified tips at any height are case (c).

  If any member is in (c), the chain stays halted and operators escalate; there is no automatic restore. Repairing a
  stranded member is the §8 resync, a deliberate operator action.

  If every member is in (a) or (b), all members start on the new build with **voting disabled at every height up to
  `T`**: until its own tip is `T`, a member sends no proposal, `repropose`, prepare, prepared QC, commit, timeout or
  NewView at a height ≤ `T`; finality responses for its own finalized heights and catch-up serving are unaffected. A
  member in (b) reaches `T` by ordinary certified catch-up (protocol 103) from a member in (a), the same mechanism a
  joining node uses (D11). It keeps its own store and all signer-specific state: `consensus_*` and `vote_lock_*`
  records, the observation journal (bound to its own reporter key), sink cursors, and, once #136 lands, its own-seq
  marks. Catch-up applies only certified blocks, so these heights finalize exactly as `T`'s chain says.

  **Pruned history.** Protocol 103 serves blocks whose message bodies a source has pruned
  (`AppLedgerStore.pruneBodiesBelow`, `:747`) without them, and catch-up rejects such blocks, so a (b) member can
  catch up only if at least one (a) member still retains bodies for every height above the member's tip. The offline
  classification checks this for each (b) member against each (a) store's body-retention floor. A (b) member that no
  (a) store can serve is classed as **needing a snapshot resync**: it is brought to `T` by the §8 procedure (with the
  offline snapshot of a stopped (a) store) before the marker is written, and keeps its own signer records through the
  §8 sidecar. An (a) member chosen as a source because it retains those bodies must not prune them before serving
  them: while any member is below `T` in catch-up mode, body pruning on every (a) member is held (its pruning floor is
  pinned at the lowest laggard tip), and the hold lifts once every member has reached `T`. The marker records the
  pruning floor (lowest laggard tip); the hold lifts when the operator clears it after `appchain status` shows every
  member at `T` or above.


  Voting must stay off below `T` because the heights up to `T` are already finalized on the (a) members, and the
  members below `T` carry round state from the old build. That build may predate D10, so a member there could have
  signed an empty timeout and then committed in the same view; a NewView built from such timeouts can admit a fresh
  value. If the (b) members voted at their own tip + 1 and formed a quorum, they could finalize a different value at a
  height an (a) member has already finalized. With voting off, those heights are reached only through certificates.

  The legacy-height check needs no wait: a member votes only at its own tip + 1, so a (b) member holds no prepared or
  commit-vote record at `T + 1`, and the offline commit-vote check at `T + 1` (step 3) is already complete over all
  stores. Once a member's tip is `T`, it votes; the legacy height, if any, is resolved by the commit-vote rule.
- New chains start on this version and need no cutover.

### D8. Interfaces show the certifying view

REST certificate JSON (`framework/rest/src/main/java/org/yanoproject/x/framework/rest/AppChainResource.java:2440-
2449`), the SDK certificate type and its strict field check (`sdk/AppChainClient.java:141`, `:784-807`), the
console proof types (`framework/rest/console/src/lib/api/types.ts`) and `tooling/devtools/src/main/java/org/
yanoproject/x/devtools/AppChainStateCli.java:387` add `view` only when `scheme == 1`, so scheme-0 JSON is unchanged.
REST block JSON (`AppChainResource.java:907-918`) adds `certifiedView`: the view of the certificate this node is
serving, which may differ between members for the same block. Wherever a block's `view` and `proposer` are shown,
they mean origin view and origin proposer. The leader of a historical view `v` at height `h` is derived from
`block.prevHash()` (the seed `leaderFor` uses, `:1866-1871`), the consensus context, membership and sequencer
policy at `h`; that rule covers the views `leaderFor` selects (every view > 0, and view 0 under the built-in fixed
and rotating modes). For a custom sequencer mode's view 0, the block's recorded origin proposer is authoritative.
*Amended by ADR-073 (r13):* in `fixed` mode the leader of `(h, v)` is no longer seeded by `prevHash`; it follows from
the parent block's proposer (the sticky view), the fixed proposer committed in the consensus profile and the
hand-back heights (073-D1–D3, D9). `rotating` keeps the hash seed above; its L1-slot window rule is removed (073-D7).
Historical blocks are judged by their certificate, not by re-deriving the leader, in every built-in mode (073-D5).
Webhook and Kafka payloads (`api/sink/AppBlockJson.java`, used by `WebhookSink` and
`KafkaStreamSink`) are unchanged. The SDK and the exit app ship in the same release as the node. An old SDK rejects
the extra field and fails closed.

### D9. Members already stranded are resynced

This ADR does not repair v3 forks. A member stranded before the cutover is resynced from a healthy member (§8). No
automatic adoption of another hash is added (§3.3).

### D10. Prerequisite: no commit after a timeout

I1 relies on "a fresh value is proposed only when no value can have been finalized at that height". That fails on
`origin/main` for this delivery order: a member broadcasts an empty timeout for view `v` (no prepared QC), then a
late prepared QC for X in view `v` arrives and it signs a commit (`enterCommit`, `:1955-1966`); X can finalize in
view `v` while the NewView for `v+1`, built from the empty timeouts, lets a fresh Y be proposed. Branch
`fix/no-commit-after-timeout` closes this: `enterCommit` refuses to sign a commit in a view for which the member has
durably timed out, and the timeout is persisted before it is recorded or sent (`2eef55b76`, `73e13eb4c`). Prepare
votes are not gated; that is not needed for safety (Fable's earlier ruling). ADR-068 lands only after that fix.

Under ADR-068 the gate binds the **round** view. The fix checks `timedOutView(round.block.height(),
round.block.view())`, which reads the record `consensus_timeout_<h>_<view+1>_<signer>`; ADR-068 changes it to
`timedOutView(h, PendingRound.view)`. With the header view, a member that timed out origin view 0 would refuse every
later commit for the recovered block, and a member that timed out view 1 would still sign a late view-1 commit for a
view-0 block.

### D11. Size bounds

Let `n` be the membership size at height `h`, `P = proposalMaxBytes` (`AppChainConfig.java:299-301`, `blockMaxBytes`
minus the certificate headroom), `MAX_TIMEOUT_BYTES` as in `CertifiedConsensusCodec.java:28-29` (9,216 bytes), and

```text
R(n) = n × (MAX_TIMEOUT_BYTES + 48) + 64          ; normative NewView reserve; R(32) = 296,512 bytes
W    = 64                                         ; repropose framing: array, target-view, bstr headers
```

- **NewView.** Every canonical NewView for `n` members encodes to at most `R(n)` bytes. M2 and T10 assert it.
- **Fresh proposals.** A fresh proposal (view 0, or view > 0 without a prepared QC) is valid only if its serialized
  bytes are at most `P − R(n)`. The proposer trims to that limit (`fitToBlockBytes`, `:1090-1116`, called at
  `:847`), and **followers enforce it** in place of `P` (`:1158-1163`). The mandatory-prefix completeness check
  (`cardano/AppChainSubsystem.java:426-440`, which today compares with `config.proposalMaxBytes()`) uses the same
  `P − R(n)`, so a correctly trimmed proposal never gets `MISMATCH`. Catch-up of certified history keeps today's
  bound, `blockMaxBytes` (`:612-616`), so certified blocks above `P − R(n)` stay valid (I4).
- **Re-proposals.** The origin block of any QC-eligible value was a fresh proposal under this limit (the D7 cutover
  leaves at most one older prepared value, at the legacy height, which has its own bound in D7; an older locked
  proposal above the limit is refused when re-gossiped), so
  `|repropose body| ≤ |block| + |NewView| + W ≤ (P − R(n)) + R(n) + 64 = P + 64`. The transport body limit for
  `~consensus/repropose` is `P + 64` (`AppLedgerRuntime.java:1193-1210`); the message-size limit (`:1113-1121`,
  `blockMaxBytes` + 64 KiB) already covers it. The persisted vote-lock envelope decoder (`ConsensusCodec.java:29-32`,
  `:110-131`) accepts it, so restart re-gossip (`:1398-1418`) works. The current failure
  `PREPARED_VALUE_WITH_NEW_VIEW_EVIDENCE_EXCEEDS_BLOCK_LIMIT` (`:842-846`) is removed.
- **Floor.** A fresh view > 0 block also carries its own QC-less NewView (any prepared QC would make it a
  re-proposal). A QC-less signed timeout encodes to about 160 bytes; the bound used is 192, and M2 and T10 assert
  it. So the floor is

  ```text
  P − R(n) ≥ maxMessageBytes + BLOCK_ENVELOPE_HEADROOM_BYTES + (n × 192 + 64)    ; headroom = 1,024 bytes
  ```

  which keeps one maximal message in a fresh block at every view (`AppChainConfig.java:103`). The error is
  `REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET`. Where it applies:
  - **Creating a chain** refuses to start, and the **cutover check** (D7) refuses to write a marker, if the floor
    fails for the current membership, any scheduled membership epoch, or a legacy block's membership effect.
  - **Live membership changes.** A member does not vote for a fresh proposal containing a governed membership change
    that would break the floor; direct admin changes (`addMember` and `applyEpoch`,
    `AppLedgerRuntime.java:3480-3492`, `:3411-3416`) apply the same check before persisting. All inputs are in the
    authenticated consensus profile and membership, so every member decides alike.
  - **Joining existing history** does not apply it. Replay and catch-up apply certified membership history
    (`governanceWrites`, `:1437`, applied at `:722` and `:2129`) unconditionally. A joining node is given the agreed
    cutover tip (height and hash, from the cutover marker file copied beside the snapshot, or from the operator for an
    empty store), replays certified blocks with voting disabled until it reaches that tip, and checks the floor there
    before it votes. A membership epoch written by a direct admin `applyEpoch` or rotation exists only in the local
    `member_epochs` metadata, not in any block, so it cannot be replayed: a node joins a chain that has static admin
    epochs only from a snapshot that carries `member_epochs`, never from an empty store.


## 5. Impact and consumer inventory

`git grep -E 'blockHash|tipHash|block_hash|tip_hash|BlockHash\('` over `*/src/main/*` on `origin/main` lists 86
files. About 38 of them handle **Cardano L1** block hashes (observers, `L1Point`, `L1Observation*`, epoch spool,
eUTxO L1 confirmations, `SnapshotSourceBoundary`) and are out of scope. The rest handle the app block.

### 5.1 Files that change under (a)

| Area | Files |
|---|---|
| Certificate format | `api/FinalityCert.java`, `api/codec/AppBlockCodec.java`, CDDL `app-block.cddl`, `api/AppBlockExecutionContext.java:167-186` (copies the certificate) |
| Digests | `api/consensus/ConsensusDigests.java`, `api/AppBlockHeader.java` |
| Consensus | `engine/AppChainEngine.java` (D2–D4, D6, D11), `engine/ConsensusCodec.java` (topic, envelope decode), `engine/CertifiedConsensusCodec.java` (repropose body) |
| Transport and startup | `engine/AppLedgerRuntime.java:1193-1210` (body limit), `:4852-4879` (tip check), D11 floor, D7 cutover check and marker |
| Observation prefix | `cardano/AppChainSubsystem.java:426-440` (reduced limit), `:341-345` (side-effect-free read) |
| Evidence and snapshot proofs | `api/evidence/EvidenceVerifier.java`, `api/evidence/EvidenceBundleCodec.java`, `api/snapshot/AuthenticatedSnapshotProofBundleCodec.java:117-138` (encodes scheme and signatures) |
| REST, console, SDK, tools | `AppChainResource.java`, console `types.ts`, `sdk/AppChainClient.java`, `sdk/ProofVerifier.java`, `AppChainStateCli.java` |
| Docs | `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §8, the CDDL header comment, the operator guide (§8 runbook, D7 cutover) |

### 5.2 Consumers that do not change

| Consumer | What it binds | References |
|---|---|---|
| Tip and linkage | `tip_hash` = `blockHash`; `prevHash` | `engine/AppLedgerStore.java:664`, `:1117`; `:648`, `:1220`; leader seed `:1868` |
| Catch-up (protocol 103) | `tip+1`, `prevHash`, cert | `:610-707`; only the cert check (D6) and the execution context (D2) change |
| Cert notice | height, `blockHash`, cert bytes | `engine/ConsensusCodec.java:46-81`; `:2063-2081` |
| Metadata anchor | `blockHash`, state root in tx metadata | `cardano/AnchorService.java:288-289`, `cardano/AnchorDatumCodec.java` |
| Script anchor v1, v2 | datum field `blockHash`; same-height heartbeat requires equal hash | `framework/cardano-api/.../anchor/AnchorDatumV1.java`, `framework/cardano-onchain/.../AnchorValidator.java`; stack `AnchorDatumV2`, `AnchorValidatorV2.progresses` |
| Anchor co-signing and confirmation | local `blockHash` equals datum | `ScriptAnchorService.java:871`, `:919-922`; `cardano/AppChainSubsystem.java:493-522` |
| On-chain proof libraries | read datum `blockHash` (length check only) | `sdk/proof-onchain/.../MpfAnchorLib.java:74-85`, `AuthenticatedSnapshotOnChainVerifier.java:117-125` |
| Asset gateway (stack) | anchored height, `blockHash`, state root | `AnchorObservationV1`, `AnchorHandoffGate.java:121` |
| State and message proofs | trusted block `blockHash`, cert | `api/state/StateProofEnvelope.java`, `api/evidence/MessageInclusionProof.java`, `sdk/PortableProofBundle.java`, `sdk/MessageProofVerifier.java`, `sdk/proof-contracts/.../FinalizedAppCommitmentV1.java` |
| DA outcome-root receipts (stack) | height and state root only | `api/outcomes/OutcomeProof.java`, `framework/proof-verifier/.../OutcomeProofVerifier.java` |
| Snapshots | manifest tip hash; snapshot proof bundle `blockHash` | `engine/SnapshotManifest.java:60`, `:159-160`; `api/snapshot/AuthenticatedSnapshotProofBundleV1.java:42` |
| Events and sinks | `onBlockFinalized(block, blockHash)`; sink JSON | `api/events/AppBlockFinalizedEvent.java`, `api/plugin/domain/FinalizedChainView.java:25`, `api/appchain/AppChainGateway.java:164`, `:547`, `api/sink/AppBlockJson.java` |
| Indexers | `app_block_hash` per source row | `ledgers/eutxo/indexer-core/.../EutxoIndexCoordinator.java:275`, `ledgers/eutxo/indexer-jdbc/.../SqliteEutxoIndexStore.java:280`, `:626` |
| Products and tools | anchor/trusted-root `blockHash` | `products/cardano-history/{client,cli}`, `products/evidence/demo-runner`, `tooling/devtools/.../TopicAuthorshipVerifier.java` |

Once the fork cannot happen, proof subjects, receipts and anchors name H0, the only hash of the block on every
member. Their signatures, datums and on-chain scripts are untouched, so no script hash or anchor address changes.
Funds paths (deposits, withdrawals, forced requests and user exits of ADR-059 M4a and ADR-065 D18) read anchored
state roots and MPF proofs, none of which change.

### 5.3 What option (b) would touch

Every row of §5.2 except the DA receipts, plus §5.1: about 48 app-block files on `origin/main` and 4 on the stack
(`AnchorDatumV2`, `AnchorValidatorV2`, `AnchorObservationV1`, `AnchorHandoffGate`), the meaning of an on-chain datum
field, every SDK trusted-root type, and an activation height in each verifier.

### 5.4 Overlap with the PR stack and pending fixes

`origin/fix/accepted-message-loss` changes `AppChainEngine.java` by +59/−8 lines (signature batching, outcome
staging, ADR-059 addition 8 backward-skew rule). It does not touch recovery, votes or certificates. The backward-skew
exemption for `PREPARED_VALUE` (stack `:1290-1296`) must cover `repropose` (D3). Line numbers above shift by up to
about 25 on the stack (`recoveryCandidate` is at stack `:1072`, `verifyCert` at `:2106`). The stack's v2 anchor datum
and asset-gateway anchor observation are in §5.2 as unchanged. Pending local branches that touch the same code:
`fix/no-commit-after-timeout` (D10, prerequisite), `fix/idle-view-change` (expiry exemption, D3) and
`fix/snapshot-manifest-from-checkpoint` (§8).

## 6. Invariants

- **I1 One block per height.** With every member on this version and D10 in place, at most one `blockHash` is
  finalized at any height. Within one view, quorum intersection allows one prepared `blockHash`; across views, a
  re-proposal carries the exact bytes named by the highest prepared QC (D3), and a fresh value is allowed only when
  no prepared QC exists, which with D10 implies nothing was finalized at that height (ADR-036 §3, §4.5).
- **I2 Byte-identical re-proposal.** A re-proposed block, with the certificate removed, is byte-identical to the
  block whose `blockHash` the selected prepared QC certifies.
- **I3 Votes bind their round.** Every prepare, commit, QC and certificate binds `(h, roundView, ctx, blockHash,
  valueHash)`. A scheme-0 certificate's view is the header view; a scheme-1 certificate's view is greater.
- **I4 v3 history is untouched.** Every block valid on `origin/main` is valid under this ADR with the same bytes,
  `blockHash`, `valueHash` and state root; replay and catch-up of it are byte-identical. Catch-up keeps the
  `blockMaxBytes` bound and applies certified membership history without the D11 floor.
- **I5 Linkage agrees.** At equal height, all members have the same tip hash; `prevHash(h+1)` is the one finalized
  `blockHash` at `h`.
- **I6 Execution is certificate-free.** Every execution path runs on the block with an empty certificate (D2), so a
  recovered value yields its origin state root and every holder of H0 replays to the same roots.
- **I7 Funds and downstream data.** No state root, anchor datum, validator, MPF proof or exit path changes. Funds are
  never locked by this change, the trustless exit keeps working, and no value is finalized twice, so no double-spend
  is possible. "Downstream data agrees across members" holds only once the fork cannot happen: before the cutover, a
  stranded member's anchors, eUTxO index and proofs can name H0 (§1.3) until it is resynced (§8).
- **I8 No mixed versions.** After the cutover stop, the old build never runs again and no store is copied. The new
  build starts on an existing store only with a cutover marker file beside it (outside the manifest's file set) naming
  the target tip `T`, written after the offline check has found every tip on `T` or an ancestor of it, no stranded
  member, and either no prepared QC or value above `T`, or a legacy height at `T + 1` whose surviving commit votes all
  name the highest-view QC's `blockHash` (D7). No member votes at any height up to `T`. Every member runs the same
  build. A lock without a QC may remain.


## 7. Verification

- **T1 Fork regression, A unreachable.** Three engines, 2-of-3, in the multi-engine harness used by
  `framework/cardano/src/test/java/org/yanoproject/x/framework/cardano/AppChainStaleLockTest.java`. Script §1.2:
  drop A's outbound messages after its commit, finalize on A in view 0, time out B and C, recover in view 1,
  reconnect A. Assert: B and C finalize H0 (scheme 1, view 1), A holds H0 (scheme 0, view 0), A applies `h+1` live
  and by catch-up with no operator step, and all three agree on tip height, hash and state root. On `origin/main`
  the same test must reproduce the stranding (red before, green after). Second order (D10): a member sends an empty
  timeout for view `v`, then receives a late prepared QC for X in `v`; it must not commit, and no fresh Y can be
  certified in `v+1` beside X. Round-view gate, both directions: in a 2-of-2 recovery where both members timed out
  origin view 0, the view-1 commits are signed and the block finalizes; a member that timed out view 1 does not
  sign a late view-1 commit for a view-0 block.
- **T2 Byte vectors.** Fixed scheme-0 and scheme-1 certificate encodings and commit digests, computed by an
  independent encoder from the CDDL, not by the code under test; non-canonical scheme 1 (view equal to the header
  view, extra items) is rejected.
- **T3 Replay.** A v3 ledger recorded on `origin/main` that contains a rebuilt recovery block (a view-1 recovery
  in which no member finalized in view 0) replays and catches up under the new code with identical hashes and
  roots. Replay of the same history from a scheme-0 holder and from a scheme-1 holder of H0 gives identical roots,
  including with a test state machine that would read the certificate if it were present (D2).
- **T4 Re-proposal handling.** Rejected: a block with the QC's `valueHash` but another `blockHash`; a `propose`
  with a prepared QC in its certificate; a fresh value from a leader lacking the prepared bytes. Accepted: a
  `repropose` that arrives before the standalone NewView. A non-leader, stale or invalid `repropose` leaves an
  existing pending round intact. A `repropose` is accepted when the standalone NewView was installed first
(`target-view == currentView`). 2-of-2: B holds only the view-0 proposal envelope and its own prepare vote; as
  view-1 leader it recovers the bytes from its vote-lock envelope and finalizes. A leader with no copy at all times
  out and the view advances.
- **T5 Restart mid-recovery.** Restart a member after its view-1 prepare and after its view-1 commit; it re-gossips
  the `repropose` envelope and never signs two prepares in one view. Restart a leader after its vote-lock envelope
  has expired; it still recovers the bytes from it (D3). After a restart at an unchanged view, the leader's
  re-gossiped `repropose` (equal `target-view`) is accepted by followers that already installed that view.
- **T6 Cutover.** (a) A rebuilt H1 prepared on the old build but not finalized. With no commit-vote record at
  `tip + 1`, or with records that all name H1, the new build re-proposes H1's exact bytes and finalizes them. With a
  view-0 commit-vote record for H0, the check fails and the chain stays halted with no marker. The old build is
  never restarted in either case. (b) Only a prepare lock above the tip, no QC
  anywhere: the check is clean; after the cutover the height finalizes (a fresh value or the locked one), and on an
  idle chain the success check passes on "no work pending, same tip", or after one no-op message. (c) The new build
  refuses its first start without a marker. (d) A member on the old build is caught by the build check. (e) A legacy
  prepared block of size `P`, or an origin-bytes legacy value with commit votes that all name its hash: the
  commit-vote check passes, the new build starts on the legacy
  height, re-proposes the exact bytes of the highest-view QC in an envelope of `P + R(n) + 64` through the shared
  inbound validator, network ingress and a restart, and finalizes them. Stores holding QCs from different views
  resolve to the highest-view one. Variants: a commit-vote record naming another hash, or a missing member report,
  leaves the chain halted with no marker; a scheduled membership epoch that breaks the floor writes no marker.
  (f) Unequal tips. A member one block (and, separately, many blocks) behind: the marker names `T`, the member starts
  with voting off, signs nothing at heights up to `T`, catches up by protocol 103 keeping its own store, `consensus_*`
  and `vote_lock_*` records, observation journal and sink cursors, then votes at `T + 1`; the group finalizes past
  `T`. While that member is below `T`, body pruning on the (a) source is held (a forced prune attempt leaves the
  needed bodies) and resumes once every member is at `T`. A (b) member whose missing heights every (a) store has
  pruned is classed as needing a snapshot resync, not catch-up. A member stranded on a conflicting certified tip: the
  check reports case (c), writes no marker, and the chain stays halted until the §8 resync, which uses the offline
  snapshot of a stopped (a) store because no member may be started.
- **T7 Stranded-member catch-up.** A fresh member and a resynced member (§8) catch up across a scheme-1 block.
- **T8 Verifiers.** (a) A message-inclusion proof over a scheme-1 block still verifies, old and new. (b) A
  certificate-authenticated state proof or evidence bundle over a scheme-1 block verifies in the new
  `ProofVerifier`/`EvidenceVerifier` and is rejected by verifiers built from `origin/main`. (c) Snapshot proof
  bundles built from a scheme-0 and a scheme-1 holder of H0 make the same statement (height, `blockHash`, state
  root) and have different bundle commitments.
- **T9 Cluster.** Per AGENTS.md, on a real multi-node devnet cluster: force a view change with one member cut off
  after finalizing; check identical height, root, profile, genesis and capability-manifest digest, finality
  certificates, proof retrieval, catch-up after restart, and anchor advance across the recovered height.
- **T10 Size.** For each `n` up to 32, the largest NewView encodes to at most `R(n)`. A fresh block of exactly
  `P − R(n)` bytes is prepared, recovered through a `repropose` over network ingress (transport validator,
  `AppLedgerRuntime.java:1193-1210`), finalized, and re-gossiped after a restart. A fresh block above `P − R(n)`
  (valid under the old limit `P`) is rejected by followers. A mandatory prefix whose next observation lands at the
  boundary gets the same verdict on proposer and follower. Startup refuses with
  `REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET` when the floor fails, and a live membership change that would break it is
  refused on every member, as is a direct admin `addMember` that would break it. A fresh view > 0 block with one
  maximal message and its QC-less NewView fits under the floor for each `n`. A joining node catches up over a
  certified membership change that predates the floor, applies it with voting disabled, reaches the same roots, and
  checks the floor only at the cutover tip; creating a chain that fails the floor is refused. A chain with a static
  admin epoch: an empty-store join is refused, and a join from a snapshot carrying `member_epochs` succeeds.
- **T11 Time and L1.** A `repropose` whose prepared value contains a message now past its TTL is accepted; a fresh
  `propose` at `view > 0` with an `UNKNOWN` L1 reference is not voted. One block exercises both observation checks
  (prefix and per observation): as a `repropose` it is accepted with `UNKNOWN`, deferred with `AHEAD` and rejected
  with `MISMATCH`. A follower that validated X in view 0 validates the `repropose` of X in view 1 as OK, including
  when an epoch observation became eligible after the prepare: a local epoch job that is `READY` only after the
  prepare causes no `MISMATCH` at X's L1 reference, because completeness is not re-run for exact bytes. A recovered
  observation accepted as `UNKNOWN` with no journal row is recorded as prepared; one whose row has different bytes is
  rejected; a fresh proposal with a missing row is still refused.
  Validating a proposal leaves the non-journal injection queue and the journal (no `SEEN_UNSTABLE →
  STABLE_PENDING` write) unchanged.

## 8. Operator recovery until the fix lands

A member stranded by §1.2 cannot heal itself; its state is correct but its tip hash is not the group's.

**Detect.** The member's tip height stops at `h` while the others advance. Its log repeats
`Catch-up block prev-hash mismatch at height h+1` (`:649`) and `Proposal prev-hash mismatch` (`:1221`).
`appchain status` shows the member behind. Equal state roots do **not** rule this fork out: compare hashes.

**Resync from a healthy member.**

1. Stop the stranded member. Stop preserves its stores.
2. Snapshot a healthy member. With the donor running, `POST /api/v1/app-chain/chains/{chainId}/snapshot` with
   `{"path":"<fresh directory>"}` (user guide §14.3); the donor must run a build that includes
   `fix/snapshot-manifest-from-checkpoint`. Older builds checkpoint the store and then read the live tip and anchor
   fields for the manifest (`engine/AppLedgerRuntime.java:3658-3672`), so their manifests can disagree with their
   checkpoints; they are not used. When every member is stopped (the D7 case (c) or a (b) member that needs a resync,
   where the old build may not be started and no member has a marker), the new build's offline cutover tool creates the
   snapshot from the donor's **stopped** store: a stopped store is a consistent checkpoint, and the tool writes the same
   checkpoint-derived manifest. Before starting the restored member, open the copied checkpoint read-only and compare it
   with the manifest: height, tip hash, state root, membership-epoch digest, `lastAnchorTx` and `lastAnchorToHeight`
   (`engine/SnapshotManifest.java:68-74`).
3. Export the stranded member's own signer-specific records that lie above the snapshot's tip into a **sidecar file**
   next to the store directory, outside the manifest's file set: its `consensus_timeout_*` records (D10 relies on them;
   a member that timed out a view must not later commit in it), its `vote_lock_*` records (so it never signs two
   prepares in one view), and, once #136 lands, its `own_seq_mark_<own key>`. Then move, do not delete, the stranded
   member's `appchain-chainstate/<chain-id>` directory and that chain's `appchain-indexers` directory to an archive
   path. The indexers are derived and may hold rows keyed by H0 (the eUTxO index `app_block_hash`); they rebuild. Never
   touch L1 `chainstate`, the member key or the genesis id.
4. Copy the snapshot unchanged into `<yano.app-chain.storage.path>/<chain-id>/`, place the sidecar beside it, and start
   the member on the new build. When every member is stopped, only place the snapshot and sidecar; the cutover tool then
   re-runs the check and writes the marker, and the first-start sequence runs at the common start. An aborted first
   start requires re-copying the snapshot, because opening the store changes the hashed files. First start runs in this
   order: **verify** the manifest signature and file hashes before opening the store; **bind** the opened store to the
   manifest (tip block hash and tip certificate, `verifyTipCert`, `engine/AppLedgerRuntime.java:4432`, `:4852-4879`);
   **discard** the donor's `consensus_*` and `vote_lock_*` records above the snapshot's tip, since they are the donor's
   promises, not this member's; **import** the sidecar records; then **write the verified marker**. A sidecar record
   that conflicts with an existing record under the same key aborts the start. If first start stops after the discard or
   import reached disk but before the verified marker was written, the store no longer matches the manifest and the next
   start rejects it: the operator keeps the original snapshot copy and sidecar until the marker exists, and on such a
   rejection recopies the snapshot and retries from this step. The member then catches up over protocol 103. A snapshot
   also carries the donor's signer-bound state that is not consensus state, such as an observation journal bound to the
   donor's reporter key and the donor's sink cursors. This ADR does not verify how a restored member handles them; M0
   runs the runbook with observers and a webhook sink configured and the runbook states the required steps.
5. **Success check.** For one height `k` at or above the old fork height, on every member, read `GET
   /api/v1/app-chain/chains/{chainId}/state/proof/{keyHex}?height=k` and compare the certified `blockHash`
   (`AppChainResource.java:2108`); all must be equal. Then read the same at `k+1` and check that its `block.prevHash`
   (`AppChainResource.java:2111`, `:2416-2431`) equals that hash. `appchain status` must show `members agree`.

Without a snapshot, the member can start with an empty app-chain store and catch up from height 1, if the healthy
members still serve the whole history and the chain has no static admin membership epochs (D11). The member's own
signatures above `h` were all for blocks whose parent no other member accepts, so they cannot join any certificate
after the resync. A metadata anchor that the stranded member submitted for H0 stays on L1; the next anchor supersedes
it, and the state root it names is correct. Archived directories are kept until the operator has reviewed them, per
the retained-state rules.

## 9. Milestones

- **M0 Runbook and recovery tooling.** §8 in `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §8 and the operator guide, plus the
  offline snapshot of a stopped store (checkpoint-derived manifest), the sidecar export, and the first-start order
  verify, bind, discard the donor's records above the tip, import the sidecar, write the verified marker; the sidecar
  and the cutover marker live beside the store, outside the manifest's file set. Exit: a reviewer follows it on a
  devnet cluster with a manually stranded member, observers and a webhook sink, once with a running donor and once
  with every member stopped (offline snapshot); the restored store passes manifest verification with the sidecar
  present; a sidecar record that conflicts with an existing key aborts the start; the success check passes.
- **M1 Certificate and verifiers.** Entry: ADR accepted. Scope: D5, D6 outside the engine, D8. Exit: T2, T8; v3
  goldens unchanged; `verifyArtifactInventory`.
- **M2 Engine.** Entry: M1, and D10 merged to `main`. Scope: D2–D4, D6 in the engine, D10 round-view gate, D11
  (reserve, follower limit, prefix limit, floor); remove the rebuild path, the `valueHash`-only acceptance and the
  fresh-value fallback. Exit: T1, T3, T4, T5, T10, T11; `integrationTest`.
- **M3 Cutover and qualification.** Entry: M2. Scope: the offline cutover check with its clean, legacy-height and
  unequal-tip reports (classification into (a), (b), (c)), the commit-vote and floor checks, the marker file with
  target tip beside the store (outside the manifest's file set) and first-start refusal, the body-pruning hold during
  catch-up, the voting-disabled catch-up mode up to `T`, the legacy-height bound in all three limits (including the
  shared inbound validator), and the build check (D7). Exit: T6, T7, T9; retained deployments pass the D11 floor;
  showcase script and distribution contracts; the smoke-release ZIP gate; consensus guide, CDDL and operator guide
  updated. Retained deployments cut over per D7.

*Status (r13).* M0–M3 are implemented: M1 in #154, M2 in #159, M3 in #163 and M0 in #167 (a stack in that order),
all merged into `integ/payments-final` together with the D10 prerequisite (#144). The decisions above are unchanged.

## 10. Risks

- **Round view versus header view.** Any call site left on `block.view()` signs or checks the wrong view. M2 greps
  every `block.view()` in the engine (31 occurrences on `origin/main`, including the L1 `UNKNOWN` rule at
  `:2612`) and the gate's timeout lookup (`timedOutView`, D10), and classifies each as origin view or round view.
- **Cutover discipline.** Restarting the old build after the stop, starting a member on the old build, or letting a
  member vote below the target tip can reopen the fork. The offline check, the voting-disabled catch-up, the
  first-start refusal and the build check (D7) are gates, not advice. A legacy height that fails the commit-vote
  check or cannot be carried, or a stranded member (case (c)), leaves the chain halted; abandoning a prepared value is
  out of scope (it needs a consensus-context change), and repairing a stranded member is the §8 operator action.
- **Reserve sizing.** `R(n)` is normative and asserted by T10. If a codec change ever let a NewView exceed it, a
  maximal re-proposal would exceed the envelope bound and the height would stall (liveness only).
- **Smaller fresh blocks.** Followers now refuse fresh blocks above `P − R(n)`; with 32 members that is about 290 KiB
  less than today. The D11 floor keeps at least one maximal message per block.
- **Origin proposer in explorers.** A recovered block names the origin proposer, who may not have led the
  certifying view. D8 labels `certifiedView` and states how the certifying leader is derived.

## 11. Questions (answered in r2)

- **Q1 Hard gate.** Bump the consensus context protocol to 4 at an activation height? **No** (Fable). D7's drained
  cutover replaces it.
- **Q2 Evidence of the certifying view.** Should scheme 1 also carry NewView(certView), up to 512 KiB? **No**
  (Fable). The certificate is the legitimacy proof; the NewView stays local consensus evidence until compaction.
- **Q3 Core ADR pointer.** **Yes**, as a separate one-line pointer in a Yano docs PR; it does not block this ADR.

## 12. Alternatives considered

- **(b) `valueHash` identity.** Rejected: two header encodings per height remain, about 52 files and an on-chain
  datum meaning change, `BLOCK_VERSION` 4 and an activation height everywhere (§3.2, §5.3).
- **(c) Adopt a later certificate.** Rejected: rewrites finalized data and cannot recall published H0 (§3.3).
- **Commit votes sign the header view.** Rejected: votes from different views become interchangeable, which ADR-036
  §4.2 rules out.
- **Keep both recovery paths for v3 chains.** Rejected: v3 history needs only verification, which D6 keeps;
  keeping the rebuild path would keep the fork.
- **Scheme 1 on every certificate.** Rejected: changes the bytes of every block and every certificate JSON for no
  safety gain; scheme 0 stays the common case.
- **Rolling upgrade.** Rejected in r2: it can re-propose a rebuilt H1 while an old member holds H0 (D7).
- **A larger transport limit for re-proposals.** Rejected: the follower-enforced reserve (D11) keeps every
  re-proposal within `P + 64`, inside today's message-size limit, except the one legacy height (D7).
- **A proposer-only reserve (r2).** Rejected in r3: a Byzantine or old proposer could get a block above `P − R(n)`
  prepared, and its re-proposal would not fit.
- **A drain mode with lock and pending-round conditions (r2).** Rejected in r3: an offline check of stopped stores is
  simpler, and a lock without a QC is safe (D7).

## Revision history

- **r1 (2026-12-08):** initial proposal.
- **r2 (2026-12-08):** answers Fable (approve with changes) and Codex (blockers).
  - D10 (new): the commit-after-timeout fix is a prerequisite (Codex blocker 1); T1 adds that delivery order.
  - D7: rolling upgrade removed; drained, coordinated stop-all cutover with drain and build checks (Fable P2-3,
    Codex blocker 2); T6 covers a prepared rebuilt H1 at upgrade time. §1.3 co-signer claim limited to the §1.2
    order.
  - D11 (new): NewView reserve for fresh proposals, envelope bound, transport body limit and persisted-envelope
    decoding (Fable P1-1, Codex major 3); T10.
  - D3: sender and NewView authenticated before any round change; duplicate check on `(h, roundView, blockHash)`
    (Fable P1-2, Codex major 5); vote-lock-envelope lookup and timeout-like behaviour for a leader without bytes
    (Codex major 4, Fable P3); skew and TTL for fresh proposals only, `UNKNOWN` exemption for `repropose` only,
    observation-prefix rule (Codex major 6, Fable P2-1); T4, T11.
  - D2: one certificate-free execution context on every path (Codex major 7); T3.
  - D6: `adoptFinality` matches `(height, blockHash, valueHash)`, scheme from the QC (Fable P2-2).
  - §8: snapshot manifest caveat and quiesced snapshot, corrected verification order, hash-based success check
    (Codex 8, 11).
  - D8: `certifiedView` labelled; historical leader derivation; sink payloads unchanged; SDK and exit app ship
    together (Codex 9, Fable P3). D5: CDDL documents scheme 1. T8 split into three cases (Codex 10).
  - I7 qualified for the pre-fix stranded member (Codex); I1, I6, I8 restated. Q1–Q3 answered.
- **r3 (2026-12-08):** answers the r2 reviews (Fable: changes requested; Codex: not accepted).
  - D7: cutover is pause and drain the pool, stop all, offline read-only check of every store (equal `tip_hash`, no
    prepared QC or value above the tip), retry on the old builds if it fails, build check, first-start refusal
    without a marker. Lock and pending-round conditions and the M3 drain mode removed, with the reasoning that a
    lock without a QC is safe (Fable 1, Codex). I8, T6 (lock-only case), M3 and §10 updated.
  - D11: `R(n)` normative; followers enforce `P − R(n)` for fresh proposals; full inequality with framing and a
    `P + 64` repropose body limit; prefix completeness uses the same limit; floor with a named error (Fable 3, 4;
    Codex blocker and majors). T10 extended.
  - D10, D4: the commit gate reads the round view; T1 tests both directions; §10 audit includes the lookup (Codex).
  - D3: steps 1–8 are read-only; the NewView is installed only after the block is validated (Codex).
  - D3: one `UNKNOWN`/`AHEAD`/`MISMATCH` rule for the prefix and per-observation checks; side-effect-free
    `mandatoryObservationFacts` (Fable 2, Codex); T11 extended. Vote-lock lookup ignores TTL; T5 (Fable P3).
  - §8 step 2: quiesced snapshot only, or full-manifest comparison after open. D8: `leaderFor` rule limited to the
    views it selects; custom view 0 uses the recorded proposer.
- **r4 (2026-12-08):** answers the r3 reviews (Fable: one blocker, two edits; Codex: eight items).
  - D3 step 2: `target-view ≥ currentView`; step 9 installs only when greater and leaves same-view conflicts to the
    lock rule (Fable blocker, Codex 1–3); T4 and T5 cases at an equal view.
  - D11 and I4: catch-up keeps `blockMaxBytes`, not `P` (Fable). Floor adds a fresh view > 0 block's QC-less NewView,
    `n × 192 + 64` (Fable). Floor is a live rule only; replay and catch-up of `governanceWrites` are unconditional
    (Codex 4); T10 cases.
  - D7: success on an idle chain (same tip, or one no-op message) (Codex 5). Legacy-height resolution by the new
    build with the message-limit bound, and halt-and-resync as the last fallback, with reasoning for reviewers
    (Codex 6). Marker written by the check tool; I8 and T6 (a, b, e) updated.
  - D3 observations: validation side-effect free on journal and non-journal paths; prefix evaluated at the block's
    own L1 reference for `repropose` (Codex 7); T11 cases.
  - §8 step 2: source build with the manifest fix or quiesced source; manifest comparison includes the anchor
    fields (Codex 8).
- **r5 (2026-12-08):** answers the r4 reviews (Fable: one blocker, two edits; Codex: blocker and five items).
  - Halt-and-resync removed from D7, T6(e), M3 and §10: archiving records does not revoke commit signatures already
    sent. Replaced by "the chain stays halted and operators escalate" (Fable, Codex).
  - D7 legacy height: commit-vote records at `tip + 1` must all name the QC's hash (Codex); body bound
    `P + R(n) + 64` with `maxMessageSize` and the vote-lock envelope decoder raised to match, host frame cap
    flagged for M2 (Fable). Cutover check also evaluates scheduled epochs and the legacy block against the floor.
  - D11 floor: applies to creating a chain, the cutover check and live changes including admin `addMember` and
    `applyEpoch`; a joining node replays with voting disabled to the cutover tip and checks it there (Codex 1, 2).
  - D3: no completeness re-check for exact QC-certified bytes, contradictions still rejected; `markPrepared` records
    a QC-backed observation without a journal row (Codex 3, 4). T6, T10, T11 extended.
  - §8 step 2: checkpoint-derived manifest required, quiescence must stop anchor writers, comparison against the
    opened checkpoint before start (Codex 5).
- **r6 (2026-12-08):** Fable accepted r5; answers Codex's r5 review and Fable's nits.
  - D7: the old-build retry is allowed only with no `consensus_commit_vote_<tip+1>_*` record on any store; otherwise
    the new build resolves the height under the commit-vote check, or the chain halts (Codex). A rebuilt-H1 legacy
    height fails that check whenever a view-0 commit vote survives, so it drains only on the old build with zero
    commit votes (Fable). T6(a) covers both; T6(e) adds the commit-votes-exist path.
  - D7: the highest-view prepared QC across all stores, with its `blockHash` in the marker; §12 notes the legacy
    exception (Fable).
  - D7, M3, T6(e): the legacy bound is also admitted by the shared inbound validator (Codex).
  - D11, §8, T10: a chain with static admin membership epochs is joined only from a snapshot carrying
    `member_epochs` (Codex).
  - §8 step 2: the checkpoint-derived manifest build is mandatory; the quiesced old-build alternative is removed
    (Codex).
- **r7 (2026-12-08):** answers Codex's r6 review (items 2–4 accepted).
  - D7: the old build is never restarted after the cutover stop. Every legacy height goes to the new build under the
    commit-vote check, which is now the only rule: every surviving record names the highest-view QC's `blockHash`
    (a rebuilt H1 included), or the chain halts. The contradictory rebuilt-H1 paragraph is removed; the reasoning
    (the new build never rebuilds, so exact QC bytes cannot make a second hash) is stated.
  - D7: unequal tips halt for reconciliation: laggards and stranded members are restored from a cold copy of the most
    advanced stopped store or a checkpoint-derived snapshot, copied `consensus_*` records are discarded, and the
    check reruns. T6(f) added.
  - I8, T6(a), T6(e), M3 and §10 updated. The pre-stop drain is unchanged.
- **r8 (2026-12-08):** answers both r7 reviews (everything accepted except the D7 reconciliation).
  - D7 unequal tips: no store copying. Members are classified as on the most advanced certified tip (a), a strict
    prefix of it (b), or on a conflicting certified tip (c). Any (c) halts for the §8 operator resync. With only (a)
    and (b), all start on the new build with voting disabled up to the target tip `T`; (b) members catch up by
    protocol 103 and keep all signer-specific state. The reason voting stays off is stated. The "most advanced
    certified tip" is defined by a valid tip certificate (Fable, Codex).
  - Cold-copy and snapshot restore removed from D7; T6(f), I8, M3 and §10 updated.
  - §8: the resync carries the member's own `consensus_timeout_*` and `vote_lock_*` records above the snapshot tip
    and, once #136 lands, `own_seq_mark_<own key>`; the donor's `consensus_*` and `vote_lock_*` records above the
    tip are discarded (Fable).
- **r9 (2026-12-08):** Fable accepted r8 with two nits; answers Codex's three recovery-path defects.
  - D7: the voting-off rule names every message a member does not send at a height ≤ `T`, and keeps finality
    responses and catch-up serving (Fable). Step 3 takes the highest-view QC for `T + 1` (Fable).
  - D7: a (b) member whose missing bodies every (a) store has pruned is classed as needing a snapshot resync;
    T6(f) (Codex 1).
  - §8: with every member stopped, the offline cutover tool snapshots a stopped donor store with a
    checkpoint-derived manifest; T6(f), M0 (Codex 2).
  - §8: the member's own records go to a sidecar outside the manifest; first start verifies, binds, imports, then
    writes the marker; a conflicting sidecar record aborts the start; M0 (Codex 3). M0 now includes this tooling.
- **r10 (2026-12-08):** Codex's three ordering fixes.
  - D7: body pruning on (a) members is held at the lowest laggard tip while any member is below `T`; T6(f).
  - §8: order is verify, bind, discard the donor's `consensus_*` and `vote_lock_*` above the tip, import the
    sidecar, write the verified marker; the discard moved out of the pre-verification export step; M0.
  - D7, I8, M3, M0: the cutover marker is a file beside the store, outside the manifest's file set, so a restored
    store verifies and the first-start refusal still finds it.
- **r11 (2026-12-08):** Codex's r10 review: §8 step 4 states recovery from an interrupted first start (keep the
  original snapshot copy and sidecar until the verified marker exists; recopy and retry on rejection).
- **r12 (2026-12-08):** Fable's r10 acceptance edits, verbatim: the voting-off list includes the prepared QC; the
  marker records the pruning floor and the operator clears the hold after every member is at `T`; §8 step 4 defers to
  the cutover tool when every member is stopped and notes that an aborted first start needs a fresh snapshot copy.
- **r13 (2026-12-13):** records that M0–M3 shipped (#154 M1, #159 M2, #163 M3, #167 M0) and that the D10
  prerequisite (`fix/no-commit-after-timeout`, #144) is merged into `integ/payments-final`; the header drops "design
  only" and "PR to main pending". D8 notes that ADR-073 amends how a historical view's leader is derived in `fixed`
  mode and removes the rotating L1-slot window rule. No decision changes.
- **r14** (2026-12-13): Accepted by the maintainer. Implemented by #154 (M1), #159 (M2), #163 (M3) and #167 (M0).
