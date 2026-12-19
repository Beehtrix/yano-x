# ADR-073 — Sticky view for the fixed leader-selection mode

- **Status:** Accepted (2026-12-12, by the maintainer; design as of r4).
  r2 answers the Fable and Codex reviews of r1; r3 answers their review of r2
  (Fable approved r2 with nits); r4 records the numbers measured in M0, M1 and M2 (§7.6); see the revision history.
  Implemented in #201 (M0), #203 (M1a), #204 (M1b) and #207 (M2).
- **Builds on:** core Yano ADR app-layer/005 (S1, the fixed sequencer), ADR app-layer/008.2 (§2.4: certified history is
  mode-independent; the certificate is the legitimacy proof), ADR app-layer/016 (the consensus profile), ADR
  app-layer/036 (certified view change), ADR-068 (a recovered prepared value keeps its block identity; finality
  certificate scheme 1), ADR-070 (compact proposals and need-full), #145 (a follower's view timer runs only while work
  is pending) and #155 (propose on commit).
- **Amends:** the fixed-mode leader rule described in `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.1 and implemented in
  `leaderFor`; the consensus profile of ADR-016 (D9). Nothing else in ADR-036 or ADR-068 changes, except D5 (historical
  blocks are judged by their certificates, not by the leader rule), which applies ADR-008.2 §2.4 to the two places that
  still re-check the leader.
- **Base and evidence:** `origin/integ/payments-final` at `71bc60519`. Every path and line below was read at that
  commit. ADR-068 is read at `origin/design/adr-068-block-identity`.
- **Numbering note:** Yano X ADR files use up to 066 on `integ/payments-final`; 067–072 are open design PRs (#140,
  #146, #171, #178, #186, #192). 073 is unused in `adr/` on every remote branch, in every pull request title (open or
  closed) and in every remote branch name of both repositories (checked 2026-12-12).
- **Risk:** high. It changes which member leads a height in `fixed` mode and adds the sequencer mode and the fixed
  proposer to the consensus profile, so it is consensus-changing. It changes no block header, block hash, value hash,
  vote, quorum certificate, finality certificate, timeout, NewView or wire message. The consensus profile bytes, and
  through them the consensus context digest, change for every chain (D9).

**Preview policy (maintainer instruction).** Yano X is in preview. This ADR changes the v1 consensus behaviour in
place. It adds no setting to turn the behaviour on or off, keeps no legacy leader rule, supports no mixed-version
operation and introduces no versioned leader derivation. The old fixed-mode rule is removed, not kept beside the new
one. Existing chains are redeployed fresh in the same stop-all release; there is no store migration, profile-marker
migration or other compatibility path (§9).

**Notation.** D1–D9 are decisions (D9 new in r2), I1–I11 invariants (I11 new in r2), T1–T13 tests (T2 withdrawn in
r2, T13 new in r2), V1–V3 cluster drills, M0–M3 milestones, Q1–Q5 questions (all resolved in r2). Cite them as
073-D2 and so on. `engine/` is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `api/`
is `framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`. Unqualified line numbers are in
`engine/AppChainEngine.java`. `F` is the fixed proposer (`sequencer.proposer`, committed in the consensus profile by
D9), `M(h)` the sorted member list in effect at height `h`, `n = |M(h)|`, `T` the base round timeout, and `K` the
hand-back interval of D3.

## 1. Context

### 1.1 How the leader of `(height, view)` is chosen today

`leaderFor(height, view, parentHash)` (`:3795-3811`) sorts `group.membersAt(height)` and picks an initial index:

- `fixed`: the index of `config.proposerKeyHex()` in that list (`:3798-3800`); the engine throws if it is not a
  member.
- `rotating`: `Math.floorMod(ByteBuffer.wrap(blake2b256(context ‖ parentHash)).getLong(), n)` (`:3801-3808`), where
  `context` is `consensusContextProvider.apply(height)` and `parentHash` is the tip hash, or
  `AppBlock.GENESIS_PREV_HASH` (32 zero bytes) at height 1 (`engine/AppLedgerStore.java:831-835`,
  `api/AppBlock.java:51`). `getLong()` reads the first 8 bytes of the digest as a signed big-endian `long`.

It then returns `members[(initial + view mod n) mod n]` (`:3809-3810`). Custom sequencer modes are asked at view 0
through `SequencerMode.shouldProposeNow` / `checkProposal`; every view above 0 uses `leaderFor` for every mode
(`usesCustomSequencerMode`, `:3813-3815`).

`FixedSequencerMode` (`engine/FixedSequencerMode.java`) still answers `shouldProposeNow = self` and
`checkProposal = (proposer == F)`, but the engine never calls those methods for `fixed`: both call sites are guarded
by `usesCustomSequencerMode()` (`:1176-1178`, `:1341-1343`, `:2148-2150`, `:2509-2511`). The same holds for
`rotating`: its view-0 leader is the hash rule above, not the L1-slot window of
`framework/cardano/.../RotatingSequencerMode.java`, whose window rule now only feeds `status()`
(`currentProposer`, `:92`). `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.2 describes the hash rule.

### 1.2 Where the leader is checked

The leader is not part of any signed digest. A vote signs `(phase, height, view, contextDigest, blockHash,
valueHash)` (`engine/CertifiedConsensusCodec.java:267-283`). The block hash covers the header, including `view` and
`proposer`, plus the justification digest (`api/codec/AppBlockCodec.java:44-50`, header fields `:223-236`). The leader
rule is a precondition that each member checks before it acts:

| Where | Check | Lines |
|---|---|---|
| Proposer tick and propose-on-commit | this member is `leaderFor(h, currentView)` | `:1176-1178`, `:1340-1344`, `:1375-1381` |
| Full proposal | `block.proposer == leaderFor(h, block.view)` | `:2160-2165` |
| Compact proposal (ADR-070) | `header.proposer == leaderFor(h, header.view)` | `:2519-2523` |
| Re-proposal (ADR-068 D3), step 2 | sender is `leaderFor(h, targetView)` | `:2999-3003` |
| Re-proposal, step 7 (origin header) | `validHistoricalJustification` | `:3060-3064` |
| Catch-up of a certified block | `validHistoricalJustification` | `:1060-1063` |
| #155 hold of a next-height proposal | `leadsHeldHeight` | `:3824-3838` |
| Status | `leader` field | `:892` |

`validHistoricalJustification` (`:3560-3589`) requires a view-0 block to have an empty justification and, for the
built-in modes, `proposer == leaderFor(h, 0)`; a block above view 0 must carry a valid NewView for its view and, for
the built-in modes, `proposer == leaderFor(h, view)`. The catch-up path states the opposite intent in its own comment
(`:1042-1044`): "Certified history is mode-independent (ADR 008.2 §2.4): the threshold cert is the legitimacy proof;
the proposer just has to be a member at that height."

### 1.3 The view clock

Every height starts at view 0 (`finishHeight`, `:4248`). A view ends with a quorum of timeout votes, assembled into a
NewView and installed by `installNewView` (`:3754-3778`), which persists `consensus_current_height/view/justification`
before it switches. A restart restores that view only for `tip + 1` (`:858-863`). The timeout of view `v` is
`T · 2^min(v, consensus.timeout-max-exponent)` (`currentRoundTimeoutMs`, `:3780-3785`), with `T` defaulting to
`max(5 · block.interval-ms, 10 000)` ms (`engine/AppLedgerRuntime.java:5405-5406`); with the default
`block.interval-ms = 2000` (`api/AppChainConfig.java:80`) that is 10 s.

Since #145 a follower's timer runs only while it has work: pooled messages, a lock, a peer's higher timeout, system
inputs or a compact round (`followerTimeoutTick`, `:1406-1433`). With only pooled work, it votes once the oldest
message the leader would propose has waited a full `T` (`pooledWorkOverdue`, `:1442-1467`). An idle chain never
changes view.

### 1.4 The problem

With `F` down, every height opens at view 0 with `F` as leader. The followers wait `T`, time out, install view 1, and
`members[idx(F) + 1]` proposes. The next height opens at view 0 with `F` again. Every height pays at least `T`.
With the defaults that is at least 10 s per block instead of about one `block.min-interval-ms` (2 s by default, down
to the round trip with `0`): roughly 5× to 30× fewer blocks while `F` is down (estimate from the defaults; M0
measured 26.7× and 35.1× fewer in process, §7.6). Nothing recovers until `F` returns. `FixedSequencerMode`'s javadoc
states the current position: "liveness = ops runbook if the proposer dies" (`engine/FixedSequencerMode.java:13`).

The member that leads view 1 is the same at every height while `F` is down (`members[idx(F) + 1]`, if it is up). So
the chain already depends on one backup for every height; it only pays a timeout to reach it each time.

### 1.5 What members hold identically

After finality, every honest member holds the same block at each height: header, proposer and justification are in
the block hash, and ADR-068 keeps the origin header of a recovered value. The **finality certificate is not
identical**: each member finalizes with the commits it collected, and a scheme-1 certificate records the view it was
signed in, which can differ between members for the same block (ADR-068 §3.1). Node-local view state
(`consensus_current_view`) is per member and is reset each height. So a rule that every member must evaluate the
same way can use the parent block's header, the membership and the committed consensus profile, and nothing else.

### 1.6 `F` is node-local configuration today

`F` comes from each node's `sequencer.proposer` (`engine/AppLedgerRuntime.java:975-1014`). The consensus profile
(`api/AppChainConsensusProfile.java:45-65`) does not contain the sequencer mode or `F`, so neither the profile marker
written at height 1 (`engine/ConsensusProfileGuard.java:54-72`) nor the consensus context digest (`:395-410`) commits
to them. Replay already depends on `F`: `GovernedMembership` voids a governed removal of `fixedProposerHex`
(`engine/GovernedMembership.java:388-390`), and `fixedProposerHex` is the node's configured value
(`engine/AppLedgerRuntime.java:5519-5521`). A member configured with a different `F` would apply a different
membership history. Under D1–D3 the leader rule depends on `F` at every height, which makes this gap matter more.

## 2. Goals and non-goals

Goals:

1. While `F` is down, the chain runs at normal speed under a backup, paying one view change when `F` fails, not one
   per height.
2. `F` gets a deterministic, safe hand-back opportunity once it is back, without a down `F` being retried on every
   height and without flapping.
3. Every honest member derives the same leader for every `(h, v)` from finalized data and the committed consensus
   profile, across restart, catch-up, snapshot restore and resync.
4. No new persisted state beyond two consensus-profile fields, no new header field, wire message or setting.

Non-goals: changing `rotating`'s leader rule or custom modes; censorship resistance (the fixed mode has none today,
§7.4); a mechanism to change `F` on a live chain; mixed-version operation.

## 3. Decision summary

| ID | Decision |
|---|---|
| D1 | The sticky state is a leader **key**: the proposer recorded in the parent block's header. No offset, no index, no node-local memory |
| D2 | One permutation per height: `M(h)` rotated to start at `s`, with `F` moved to the front at hand-back heights; `leader(h, v) = P(h)[v mod n]` |
| D3 | Hand-back opportunity at heights `h ≡ 0 (mod K)`, `K = 1024`, a protocol constant |
| D4 | `s` falls back to `F` at height 1 and when the parent's proposer is not a member at `h` |
| D5 | Historical blocks (catch-up, re-proposal origin header) are judged by their certificate and justification evidence, not by the leader rule, in every built-in mode |
| D6 | The #155 hold judges a next-height proposal only against a parent header this member holds: its open round or its open compact round |
| D7 | The old fixed rule and the stale built-in sequencer answers are removed; status, docs and the operator guide change |
| D8 | Scope: `fixed` mode only |
| D9 | `sequencer.mode` and `sequencer.proposer` are committed in the consensus profile; `F` is fixed for the chain's life (new in r2) |

## 4. Decisions

### D1. What is sticky: the parent block's proposer key

**Decision.** For height `h ≥ 2`, the sticky leader is

```
s(h) = proposer(block(h − 1))     if that key is in M(h)
       F                          otherwise, and at h = 1          (D4)
```

`proposer` is the header field (`api/AppBlock.java`), not the certificate's view or signer set.

**Why it works.** While `F` is healthy, every block is proposed by `F`, so `s = F` and nothing changes (I4). When a
view change at height `H` elects `B` at view `v ≥ 1`, block `H` records `proposer = B`, so `s(H + 1) = B` and `B`
leads view 0 at `H + 1`. The state carries itself forward one block at a time, with no history walk.

**Alternatives considered.**

| Option | Deterministic from finalized data | Survives membership change | Extra state | Verdict |
|---|---|---|---|---|
| (a) parent's proposer key (chosen) | yes: header field in the block hash | yes: a key, not a position | none | chosen |
| (b) cumulative view offset, `offset(h+1) = offset(h) + view(h)` | yes, but needs every header since genesis, or a stored running value | no: an index means a different member after an add or remove | a stored offset or a history walk | rejected |
| (c) parent's header view only, `leader(h+1, 0) = M[idx(F) + view(h)]` | yes | no | none | rejected: it forgets the offset after one view-0 block, so the next height returns to `F` |
| (d) the view of the parent's finality certificate | **no**: certificate views differ between members (ADR-068 §3.1) | — | none | rejected: leader disagreement |
| (e) node-local "last installed view" or "last good leader" | **no**: lost on restart, absent after catch-up or snapshot | — | memory | rejected |
| (f) a new header field carrying the sticky leader | yes | yes | header change, `BLOCK_VERSION`, every verifier | rejected: the proposer field already carries it |

### D2. The fixed-mode leader rule: one permutation per height

**Decision.** With `s = s(h)` from D1, `F` from D9 and `handBack(h)` from D3, each height has one leader order
`P(h)`, a permutation of `M(h)`:

```
R(h)  = M(h) rotated to start at s            [s, next(s), …, wrapping round]
P(h)  = [F] ++ (R(h) without F)               if handBack(h) and s ≠ F
        R(h)                                  otherwise
leader(h, v) = P(h)[v mod n]
```

`leaderFor(height, view, parentHash)` becomes `leaderFor(height, view, parent)`, where `parent` is the parent block's
header (`tipBlock()`, `:3641-3648`, or an open round's header for the #155 hold, D6), or none at height 1. The
`rotating` branch keeps its seed and formula unchanged (§1.1): `parent`'s block hash, or `GENESIS_PREV_HASH` at height
1. The function stays pure: same inputs, same answer, on every member.

**Properties.**

- Views `0 … n − 1` name every member of `M(h)` exactly once (I3).
- With `s = F`, `P(h) = R(h)` and `P(h)[v mod n] = M(h)[(idx(F) + v) mod n]`: exactly today's rule (I4).
- At a hand-back height with `s ≠ F`, view 0 is `F` and view 1 is `s`. A failed hand-back costs exactly one round
  timeout `T`; it does not walk through the members between `F` and `s`, which may also be down. (With a plain walk
  from `F`, `k` down members between `F` and `s` would cost `T · (2^(k+1) − 1)` at every hand-back.)
- Views 2 and later at a hand-back height follow `s` round the ring, skipping `F`, which already had view 0.

Rejected: special-casing only view 0 and leaving views ≥ 1 on the walk from `F`. That puts the backup order back on
the members after `F`, which are the ones that already failed, and breaks the "one view change per failure" goal.
Rejected (r1 form): `leader(h, v) = M[(idx(s) + v − 1) mod n]` for `v ≥ 1` at a hand-back height. It names `F` twice
in `n + 1` views and is not a permutation; the r2 form gives exactly `n` views of coverage.

### D3. Hand-back: a fixed height lattice

**Decision.** `handBack(h) = (h mod K == 0)`, with `K = 1024` a protocol constant in the engine (Q1). At those
heights `F` leads view 0 (D2). If `F` is up, caught up and has the work, it proposes, block `h` records
`proposer = F`, and `s(h + 1) = F`: the chain is back on `F` with no extra view change. If `F` is still down, the
height pays one `T` and continues under `s` at view 1.

**What K bounds.** `K` bounds hand-back **opportunities**, counted in heights, not a wall-clock delay. A height under a
backup can take up to just under `T` without any member timing out, so `K` heights can take up to about `K · T` of
wall clock: 1024 × 10 s ≈ 2.8 h at the defaults. A lightly loaded chain advances heights only when there is work, so
it can take longer. An opportunity can also be missed while `F` is up (§7.5).

**Cost while F is down.** One `T` per `K` heights. At 2 s blocks that is 10 s every ~34 min (~0.5 %); at 0.3 s blocks,
10 s every ~5 min (~3 %) (estimates from the defaults; M0/M1 measure them). An idle chain neither advances heights nor
pays the cost.

**Scope of the lattice.** The lattice governs **scheduled view-0 hand-backs** only, as I5 and I6 state. Under D2, `F`
is also in every height's permutation at some view `≥ 1` (I3). A recovered `F` that wins such a view at any height,
after the members before it in `P(h)` fail, proposes a fresh block there and becomes `s` at once, earlier than the next
lattice height. That is an ordinary view change, not a scheduled hand-back.

**Anti-flapping.** Leadership moves away from `F` only through a quorum-certified view change. It moves back to `F`
either at a lattice height (scheduled, view 0) or through a quorum-certified view change that `F` wins. So `F` gains
leadership by schedule at most once per `K` heights, and a flaky `F` costs at most one scheduled view change per `K`
heights beyond its actual failures (plus the cost at the next height if it fails right after preparing, §7.2). A down
`F` is never the view-0 leader at a non-lattice height (I6).

**Alternatives considered.**

| Option | Verdict |
|---|---|
| (a) height lattice `h mod K == 0` (chosen) | No state, no history, cannot be steered: heights advance by one per block |
| (b) after `N` blocks since the sticky period began | Needs the start height: a stored value, a header field or a history walk. Rejected |
| (c) at an L1 slot or epoch boundary | `l1Slot` is 0 in the standalone operating profile (`api/AppLedgerOperatingProfile.java:48-58` rejects L1 settings there), and the fixed mode is valid in that profile. Rejected |
| (d) at a block-timestamp period boundary | The proposer sets the timestamp. The backward-skew bound is off by default (`api/AppChainConsensusProfile.java` javadoc), so a backup could keep every timestamp inside one period and never reach a hand-back. Rejected |
| (e) an explicit "resume" message from `F`, included by the sticky leader | Zero overhead while `F` is down and faster hand-back, but a new reserved topic, admission and validation rules, and the sticky leader must include it. Not now (Q2) |
| (f) a governance message (operator reassigns the leader) | Governance covers membership only, and D9 fixes `F` for the chain's life. Out of scope |
| (g) no hand-back (`F` leads again only when the walk wraps round) | The maintainer requires a hand-back. Rejected |
| (h) exponential back-off of hand-back attempts | Needs the count of failed attempts: state or a history walk. Rejected |

### D4. Fallbacks

- **Height 1** has no parent: `s(1) = F`.
- **The parent's proposer is not a member at `h`** (a governed removal of that member takes effect at `h`):
  `s(h) = F`. `F` is always a member: config validation requires it (`framework/config/.../AppChainConfigSemantics.java:27-31`),
  a governed removal of `F` is void (`engine/GovernedMembership.java:388-390`), an admin removal is refused
  (`engine/AppLedgerRuntime.java:4293-4296`), and `leaderFor` already throws otherwise (`:3800`).
- A membership **add** or a removal of another member changes `M(h)` and `n`, so `R(h)` visits a different order;
  `s` itself stays the same member because it is a key.

### D5. Historical blocks are judged by their certificate, not by the leader rule

**Decision.** `validHistoricalJustification` keeps its evidence checks (an empty justification at view 0; at view
`> 0`, a canonical NewView for exactly `(h, view, context)` with valid evidence) and stops comparing the proposer with
`leaderFor`, in every built-in mode (Q3). Both callers already require the proposer to be a member at `h`
(`:1045-1049`, `:3060-3061`). This applies to the two historical callers only: catch-up (`:1060`) and the re-proposal
origin header (`:3060`). Every live check in §1.2 keeps the leader rule.

**Why.**

1. **It is redundant under the fault model.** A finality certificate (catch-up) or a prepared QC (re-proposal) holds
   at least `threshold` signatures of members at `h`. `ConsensusQuorum` requires `2·threshold − n > f`
   (`api/consensus/ConsensusQuorum.java:17-19`), so `threshold > f` and every certificate includes an honest member.
   That member checked the leader live before voting. A quorum of colluding signers, beyond the fault model, can
   already sign any header with any `proposer` value, because the proposer field is attested only by the certificate
   signers, not by the proposer's own signature. The historical check adds no protection in either case.
2. **It keeps history independent of the leader rule.** Verifying a block never needs to know which rule led it, so
   no rule version is ever needed to read history.
3. **It removes a stall path.** A re-proposed value must be accepted whenever its prepared QC is valid (ADR-068 D3).
   If step 7 re-derived the origin leader and any member derived it differently, every honest member would reject
   the only value the NewView allows, and the height would never finalize.
4. It matches the stated intent: ADR-008.2 §2.4 and the catch-up comment (`:1042-1044`), and what ADR-068 already
   does for a custom mode's view 0 ("the block's recorded origin proposer is authoritative").

r1 also argued from catch-up of old-rule history and from a value prepared across an in-place upgrade. Since r2
redeploys existing chains fresh (§9), neither case arises; points 1–4 stand without them.

### D6. The #155 hold

`leadsHeldHeight` (`:3824-3838`) judges a proposal for `tip + 2` before `tip + 1` commits. Under D2 the expected
leader of `tip + 2` depends on the proposer of block `tip + 1`. **Decision:** the hold judges the proposal against a
parent header this member holds for `tip + 1` whose block hash equals the proposal's `prevHash`:

- the open `pendingRound`'s block (the existing condition at `:3828-3831`), or
- the open `compactRound`'s header. `CompactRound` today keeps the height, view and block hash
  (`:2384-2390`); it also keeps the decoded header's proposer for this check.

With neither, it does not hold the proposal; there is no cache of candidate parents. The envelope is still deferred
(`:2117`, `:2459`), and the leader re-gossips its locked proposal on its tick (`:1168-1170`). This is a latency
fallback, never a correctness change: the full checks run when the height opens.

**Latency case.** If block `tip + 1` activates the governed removal of its own proposer at `tip + 2`, the hold judges
with `M(tip + 1)` while the height will open with `M(tip + 2)`, where D4 makes `s = F`. The hold then keeps the wrong
proposal or drops the right one. The proposal of `F` is re-gossiped on its tick; the cost is at most one tick.

### D7. Remove the old rule and the stale answers

- `leaderFor`'s fixed branch is replaced, not kept beside the new one.
- `SequencerMode.shouldProposeNow` and `checkProposal` become custom-only: default methods that fail if called, which
  custom modes override (Q4). The engine calls them only for custom modes at view 0, as today. `FixedSequencerMode`
  deletes its implementations ("only `F` proposes") and keeps `id`, `init` and `status`; its javadoc no longer says
  "liveness = ops runbook". `RotatingSequencerMode`'s L1-window answers are deleted in the separate rotating PR below.
- **Rotating status and window rule (a separate PR within M1).** `RotatingSequencerMode.status()` stops reporting the
  window `currentProposer` (`framework/cardano/.../RotatingSequencerMode.java:86-93`), which can differ from the
  engine's `leader`. With its last reader gone, the window rule, its `shouldProposeNow` / `checkProposal`
  implementations and the `sequencer.window-slots` and `sequencer.lookback-windows` settings are removed, with their
  references in `docs/APP_CHAIN_USER_GUIDE.md:1009`, `tooling/deployment/.../DeploymentRenderer.java:809`,
  `qa/harness/appchain-rotation-governance.sh:3-10` and the devtools capability catalog. This lands as its own PR
  (M1b) because it changes the `appchain-rotation-governance` QA harness and no fixed-mode behaviour. The engine's
  `leader` is then the one status field that names a leader in every mode.
- **Status** (`sequencerStatus`, `:884-898`) keeps `leader` and adds `configuredProposer` (`F`), `stickyLeader` (`s`
  at `tip + 1`) and `nextHandBackHeight`. `FixedSequencerMode.status()`'s `proposer` field is renamed to
  `configuredProposer` so it is not read as the current leader.
- The engine comment at `:1396` ("the first block after an idle gap comes from the configured leader") becomes "from
  the view-0 leader".
- **Docs.** `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §4.1 item 2 (`:151`) and §6.1 (`:274-279`) describe D1–D4 and D9.
  The operator guide gets a short "fixed proposer down" section: what the status fields show, that hand-back
  opportunities come every `K` heights, that a persistently faulty backup is removed by governance once the approvals
  are included in a block, which a backup that omits them delays until another member leads a height (§7.4), and that
  **anchoring stops while `F` is down if the anchor leader runs on the same node as `F`** (the anchor leader is a
  separate fixed role, `docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.4).
- The admin-removal refusal message (`engine/AppLedgerRuntime.java:4294-4296`), which suggests rotating the proposer
  key "via config + restart + admin/members/reset", says instead that the fixed proposer is part of the chain's
  consensus profile (D9).

### D8. Scope: fixed mode only

`rotating` derives a fresh view-0 leader per height from the context and parent hash (§1.1). A down member there
leads about `1/n` of the heights and costs one timeout on each; a sticky rule would replace rotation with a stable
leader, which defeats the reason to choose that mode. Skipping down members in `rotating` would need liveness facts
in committed state, a separate design. Custom modes decide view 0 themselves. So this ADR changes `fixed` only
(Q5); D5 applies to every built-in mode because it removes a check, not because it changes a rule.

### D9. The sequencer mode and `F` are committed in the consensus profile (new in r2)

**Decision.** `AppChainConsensusProfile` gains two fields, encoded by `AppChainConsensusProfileCommitment`: the
sequencer mode id (`sequencer.mode`, after the runtime's default of `fixed` for a bare `sequencer.proposer`,
`engine/AppLedgerRuntime.java:983-984`) and the fixed proposer key (32 bytes; empty unless the mode is `fixed`). The
encoding is changed in place: no reader of the previous bytes is kept.

**Effect.**

- The profile marker written at height 1 (`engine/ConsensusProfileGuard.java:54-72`) and the consensus context
  digest (`:395-410`, through `AppChainConsensusProfileCommitment.digest`) commit to the mode and `F`.
- A member whose configured mode or `F` differs from the chain's refuses to start on a retained store
  (`verifyRetained`, `engine/ConsensusProfileGuard.java:33-52`), and on a fresh store its consensus context differs,
  so its proposals and votes are rejected (`:2174-2175`, `:2528`).
- **Retained pre-finality state.** `verifyRetained` accepts a store at tip 0 with no marker
  (`engine/ConsensusProfileGuard.java:37-43`), even if the store already holds height-1 consensus records (a vote
  lock, a locked envelope, a prepared value, a commit vote, a timeout, the current view; `engine/ConsensusRecordKeys.java`)
  written under another profile. Startup therefore also checks, at tip 0, every retained height-1 record that carries
  a consensus context digest (the locked proposal or re-proposal envelope, the compact locked value, the prepared value,
  the highest prepared QC, commit votes and timeouts): each must equal the effective height-1 context digest. If one
  differs, or if height-1 records are present and none of them carries a digest, startup refuses with the same
  profile-mismatch error. A store of the new build that stopped before height 1 committed starts normally. No new
  metadata key is added.
- `F` is fixed for the chain's life. A new `F` means a new chain, or a future governed mechanism that this ADR does
  not design.
- `GovernedMembership` and the engine read `F` from the committed profile, so replay of a governed removal no longer
  depends on node configuration (§1.6).

**Alternatives considered.** (a) Leave `F` in node configuration: a misconfigured member applies a different
membership history and disagrees on every leader; rejected. (b) Commit `F` in a genesis setting outside the profile:
the profile is already the place for "settings that affect app-block validity or deterministic state application"
(`api/AppChainConsensusProfile.java:16-21`); rejected. (c) Make `F` governed state now: a new governance operation
and its activation rules, beyond this ADR; left to a future mechanism.

## 5. Invariants

- **I1 Determinism (D1, D2, D3, D4).** `leader(h, v)` in fixed mode is a pure function of `F` (from the committed
  profile), `M(h)`, the proposer field of block `h − 1`, `h`, `v` and `K`. It reads no certificate, clock, L1 view,
  node configuration, metadata key or in-memory state.
- **I2 Agreement (D1, D2, D9).** Two honest members holding the same block at `h − 1` compute the same leader for every
  `(h, v)`.
- **I3 Coverage (D2).** For every `h`, `v ↦ leader(h, v)` restricted to `v = 0 … n − 1` is a bijection onto `M(h)`.
- **I4 Healthy `F` is unchanged (D2).** If block `h − 1` was proposed by `F`, `leader(h, v) = M(h)[(idx(F) + v) mod n]`
  for every `v`: today's rule.
- **I5 Hand-back opportunity (D3).** At every height with `h mod K == 0`, `leader(h, 0) = F`.
- **I6 No per-height retry (D2, D3).** At a height with `h mod K ≠ 0` and `s ≠ F`, `F` is not the view-0 leader.
- **I7 Safety does not depend on the leader rule (D2, D5, D9).** Which member leads `(h, v)` is not an input to any
  vote digest, block hash, value hash or certificate. The rule's configuration inputs, `F` and the sequencer mode, are
  inputs to the consensus context through the profile (D9), so members configured differently never count each
  other's votes. Among members on one context, a disagreement about the leader can stall a height; it cannot finalize
  two blocks at one height.
- **I8 History (D5).** A catch-up block or a re-proposal origin header is accepted or refused independently of the
  leader rule; it is still refused without a valid certificate (or prepared QC), a valid view-`> 0` justification, or
  a proposer that is a member at `h`.
- **I9 No new state beyond the profile (D1, D3, D7, D9).** No new metadata key, header field, wire message or setting.
  The only new committed data are the two consensus-profile fields of D9.
- **I10 Fallback (D4).** `s(1) = F`; if the parent's proposer is not in `M(h)`, `s(h) = F`.
- **I11 `F` is committed (D9).** `F` and the sequencer mode are read from the consensus profile; a member configured
  otherwise cannot take part in the chain.

## 6. Safety argument

**Agreement on the leader.** The inputs of I1 are identical on every honest member that holds block `h − 1`: the
block is finalized and its header (with `proposer`) is in its hash, so finality safety makes it identical; ADR-068
keeps the origin header of a recovered value; `M(h)` is already derived identically (it is in the consensus context
digest, `:395-410`); `F` is in the committed consensus profile (D9); `K` is a constant. A member that does not yet
hold block `h − 1` is not at height `h`: it defers proposals for `h` (`:2110-2118`) and catches up first.

**No fork.** Safety comes from one vote per phase per `(h, v)`, durable vote locks, prepared-value carry-over
(ADR-068 D3) and quorum intersection in an honest member. None of these reads the leader rule (I7). An honest member
votes only for a proposal from the leader it computes, so even a (hypothetical) leader disagreement could only leave a
view without a quorum; the view then times out.

**Restart.** The rule reads only the tip block (`tipBlock()`, which already must exist: catch-up and selection use it,
`:1036`, `:1447`), the restored view (`:858-863`) and the profile (verified at startup). Nothing new is persisted
outside the profile, so nothing new can be lost.

**Catch-up.** A member catching up applies certified blocks in order, each judged by D5 without the leader rule. When
it reaches the tip, it computes `s` from the tip header like everyone else.

**Snapshot restore and resync.** A checkpoint snapshot must contain the block at its tip height
(`engine/AppLedgerStore.java:960-965` refuses one without it), and the resync sidecar carries the view state keys
(`engine/ResyncSidecar.java:69`). The profile marker is in the restored state and is verified at startup. The
restored member computes `s` from the restored tip block.

**ADR-068 recovered values.** A recovered value keeps its origin header: origin view `v0` and origin proposer `P`.
Its re-proposer must be `leader(h, targetView)` under D2, computed from the same parent on every member (`:2999-3003`).
After it finalizes, `s(h + 1) = P`, the origin proposer, not the re-proposer, because certificate views differ between
members (§1.5). If `P` crashed after preparing, `h + 1` costs one extra timeout before a live member proposes a fresh
block at view 1 and becomes `s`. This is bounded and deterministic.

**Compact proposals and need-full (ADR-070).** A compact proposal is checked against the same `leaderFor`
(`:2519-2523`). A need-full is answered only by the member that proposed that `(height, view, blockHash)` and still
holds it in its open round or vote lock (`handleNeedFull`, `:2830-2856`; `fullBytesProposedHere`, `:2862-`); no leader
computation is involved, so D2 changes nothing there.

**Propose-on-commit (#155).** After committing `h − 1`, a member runs `proposeAfterCommit(h)` only if it is
`localLeader(h)` (`:1375-1381`). Under D2 that is `s`, the member that just proposed `h − 1`, so the steady state under
a backup is the same as under `F`.

## 7. Liveness

### 7.1 Steady state

Assume partial synchrony after GST and at least `threshold` honest, connected members (`threshold ≤ n − f`,
`ConsensusQuorum.java:20-23`). At any height, views `0 … n − 1` name every member once (I3) with growing timeouts, so
an up member leads within at most `n` views, as today. Once an up member `L` finalizes a fresh block at `h`,
`s(h + 1) = L`, and `L` leads every following height at view 0 until it fails or a hand-back height passes view 0 to
`F`.

### 7.2 Cost of failures

| Event | Today | With this ADR |
|---|---|---|
| `F` down for `D` heights | ≥ `T` per height (measured, §7.6) | one `T` at the failure, plus one `T` per hand-back height (measured, §7.6) |
| Backup `s` fails while `F` is down | — (`F + 1` is the backup every height) | one `T` if the member after `s` is live; in general `T·(2^(j+1) − 1)` once, for `j` down members directly after `s` |
| `F` and the `k` members after it down | `T·(2^(k+1) − 1)` per height (capped exponent) | that cost once, then one `T` per hand-back height |
| `F` comes back | at once | at the next hand-back opportunity it wins (§7.5), or earlier through a view `≥ 1` it wins (D3) |
| `F` flaky | ≥ `T` per height it is down | ≤ one extra view change per `K` heights |
| `F` prepares at a hand-back height, then dies | — | the value is recovered at view 1 with origin proposer `F`, so `s(h + 1) = F` and `R(h + 1)` starts at `F`. If the member after `F` is live: one extra `T` at `h + 1`, and it becomes `s`. In general `T·(2^(j+1) − 1)` at `h + 1`, for `F` and the `j` down members directly after it in `R(h + 1)` |
| Recovered value whose origin proposer `P` crashed | — | the same at the next height, with `P` in place of `F`: one extra `T` if the member after `P` is live, else `T·(2^(j+1) − 1)` (§6) |

**Example (cascade after a failed hand-back).** A 5-of-7 chain whose sorted members are `[F, A, B, C, D, E, G]`; `s = B`
and `A` is down. At a hand-back height `h`, `P(h) = [F, B, C, D, E, G, A]`. `F` proposes at view 0, a quorum prepares,
and `F` dies before commit. `B` leads view 1 and recovers the value, whose origin proposer is still `F`. At `h + 1`,
`s = F`, `P(h + 1) = R(h + 1) = [F, A, B, …]`: view 0 (`F`, down) costs `T`, view 1 (`A`, down) costs `2T`, and `B`
proposes at view 2 and becomes `s`. Height `h + 1` costs `T + 2T`. T5 covers this case.

Every "one `T`" figure in this table assumes the next member in the permutation is live; with `j` down members in a
row the cost is `T·(2^(j+1) − 1)` once (capped exponent), after which the sticky leader skips them.

### 7.3 Partitions

A side without a quorum cannot form a NewView and cannot finalize, as today. After the partition heals, members on
the same tip compute the same leader; a member behind catches up through certified blocks (D5) first. A partition that
isolates `s` is a failure of `s` (one view change). A partition that isolates `F` at a hand-back height costs one `T`.

### 7.4 A faulty backup: the conditional guarantee

The fixed mode trusts its leader for liveness and offers no censorship resistance: a proposer that produces a block
within `T` resets the followers' timers (`heightStartedAt` per height, `:1425-1427`). With `F` down, the old rule
already made `M[idx(F) + 1]` the leader of every height (§1.4), so a faulty backup already had that role.

What this ADR guarantees is conditional:

- A backup gains the role only through a quorum of honest timeouts, and it cannot propose at view 0 of a hand-back
  height (I5).
- `F` gets a hand-back opportunity every `K` heights, which is up to about `K · T` of wall clock (≈ 2.8 h at the
  defaults) if the backup stretches each height to just under `T`.
- **While `F` is down, the backup keeps winning view 1 at every hand-back height** (D2 puts `s` at view 1), so a
  faulty but live backup keeps the role for as long as `F` stays down. This is the same exposure as today's fixed
  `F + 1`, without today's per-height timeout.

**Remedy, and its limit.** A persistently faulty or slow `s` is removed by governed membership removal; D4 then gives
`s = F` at the activation height, and the next view after a failed `F` goes to the member after `F` in `R(h)`. The
removal needs its approval messages included in blocks. A sticky backup that omits them while `F` is down delays the
removal until another member leads a height: `F` at a hand-back height once it is back, or the next leader after the
backup stops or fails. Fixed mode has no forced inclusion, so this ADR cannot shorten that delay. The operator guide
states the remedy with this limit (D7).

### 7.5 An `F` that is up but misses its hand-back

`F` proposes only when it is caught up and has proposable work (an idle leader proposes nothing, consensus guide
§4.1). It can miss an opportunity while up:

- **Behind.** An `F` that is still catching up at a hand-back height cannot propose there; the height pays one `T`.
- **No work yet.** A follower's timer also runs on non-pool work, including a peer's timeout for a higher view
  (`peerTimeoutAboveCurrentView`, `:1408-1409`). In a 3-of-4 group, two followers that hold work can time out view 0;
  the third follower, idle, then times out on their timeout votes, and the three votes install view 1 before the
  messages reach `F`'s pool, so `s` proposes at view 1. T13 covers this case.

In both cases `F` gets the next scheduled opportunity `K` heights later, or wins an earlier view `≥ 1` (D3).

### 7.6 Measured (r4)

Evidence in `qa/adr073/` of the implementation branches: `m0-baseline.md`, `m1-outage.md`, `m2-v1-outage.md`,
`m2-v2-redeploy.md`.

**In process (M0 and M1 T3).** `FixedLeaderOutageTest` on the in-process `EngineCluster` (RocksDB ledgers, macOS),
continuous load, `T = 5 s`, `block.interval-ms = 200`, `block.min-interval-ms = 0`, `K = 1024`. The "today" column is
the rule before this ADR at `71bc60519` with the M0 harness, `F` down for 60 s after height 220; the sticky-view
column is M1a, with `F` down from height 221 to past the third hand-back height (3974). Each run measures its own
healthy rate over the 200 heights before `F` stops; the slowdown in §1.4 is the M0 run's healthy rate over its `F`-down
rate.

| Members | Threshold | Healthy, M0 run | `F` down, today | Slowdown | Healthy, M1 run | `F` down, sticky view | View changes with `F` down (sticky view) |
|---|---|---:|---:|---:|---:|---:|---|
| 4 | 3 | 275.1 | 10.3 | 26.7× | 305.3 | 357.8 | 4: the failure and 1024, 2048, 3072 |
| 3 | 2 | 378.6 | 10.8 | 35.1× | 362.7 | 542.2 | 4: the failure and 1024, 2048, 3072 |

Rates are blocks/min. Today every height with `F` down was proposed at view 1 (one `T` per height). Under the sticky
view the `F`-down rate is above the healthy one because the in-process cluster has one member fewer to sign, store and
verify each block.

**DevKit (M2 V1).** Four nodes on Yaci DevKit's L1, threshold 3, `T` 10 s (default), block interval 1,000 ms,
continuous load of about 4 messages/s; `F` stopped for 65.2 minutes; one member restarted 30 minutes into the outage;
`F` restarted after the fourth hand-back height. Blocks/min is blocks over the whole window.

| Window | Blocks/min |
|---|---:|
| healthy, `F` up | 56.0 |
| `F` down, whole outage | 55.9 |
| `F` down, member restarted (5 min) | 48.0 |
| `F` back, until its hand-back block | 56.6 |
| from `F`'s hand-back block to the end | 56.8 |

Six heights had a view `> 0` while `F` was down: one at the failure (567), one at each hand-back height (1024, 2048,
3072, 4096; about 12 s each), and one (2239) when the member restart left the group below the threshold and the
prepared value was recovered at view 1 (ADR-068). `F` came back about 3,650 heights behind, caught up in about 7
minutes and led view 0 at the next hand-back height (5120) with no view change; every later block is `F`'s. All four
members ended with the same state root.

**DevKit (M2 V2).** PASS in two runs (the second with the hardened script on the M1b head build): the new build
refuses a base-build store at tip `≥ 1` (marker mismatch) and at tip 0 with retained height-1 records
(`vote_lock_env_1`, `consensus_locked_value_1`, a timeout), naming the records; the chain redeployed fresh commits,
and a member started from an empty store catches up from genesis to the same state root.

## 8. Governance and configuration

- **Membership changes.** Handled by D4: a key, not an index; fallback to `F` if `s` leaves.
- **Removing `F`.** Remains void (governed) and refused (admin) (D4). This ADR does not change that.
- **Changing `F` or the mode.** Not possible on a live chain (D9). A new `F` means a new chain, or a future governed
  mechanism.
- **Removing a faulty backup.** Governed removal of `s` (§7.4).
- **Threshold changes.** No interaction: the leader rule does not read the threshold.

## 9. Compatibility and upgrade

- **Consensus-changing:** yes: the leader rule (D1–D3) and the consensus profile bytes (D9).
- **Upgrade:** one stop-all release. Existing chains are redeployed fresh on it. A store created by an earlier build
  refuses to start on the new build, because its profile marker no longer matches the effective local profile
  (`verifyRetained`, `engine/ConsensusProfileGuard.java:33-52`), or, at tip 0, because its retained height-1
  consensus records carry another context digest (D9). There is no profile-marker migration, store
  migration, cutover marker or tool.
- **Unchanged:** block format and `BLOCK_VERSION`, block hash, value hash, votes, QCs, finality certificates (both
  schemes), timeouts, NewView, stored record formats, REST block and certificate JSON, SDK, proofs, anchors.
- **Changed:** the consensus profile encoding and digest, and hence the consensus context digest and the profile marker
  (D9); the status map (D7: new fields, `proposer` renamed in the fixed mode's status, the window fields removed from
  the rotating status); the `SequencerMode` SPI defaults (D7); the rotating window settings (removed, D7); the
  consensus and operator guides.

## 10. Verification

All tests are new unless stated. Expected values come from the rule as written in D2–D4 (a table computed by hand in
the test), never from `leaderFor` itself.

- **T1 Rule table.** Pure unit tests of the derivation, with every expected leader written out by hand: `h = 1`;
  `s = F`; `s ≠ F` at a non-hand-back height (views 0, 1, `n − 1`, `n`, `2n`); a hand-back height with `s ≠ F` (views
  0, 1, 2, `n − 1`, `n`); `s ∉ M(h)`; `n = 1`; `n = 2`; an add that shifts indices; `K` boundaries (`K − 1`, `K`,
  `K + 1`, `2K`); for every row, that views `0 … n − 1` are a permutation of `M(h)`. The table is built so that each
  of these wrong rules fails at least one row: `s` from the finality certificate's view; `s` as an index instead of a
  key; no hand-back; `F` at every view of a hand-back height; view `≥ 1` at a hand-back height walking from `F`; the
  r1 form (`F` twice in `n + 1` views); hand-back on `(h − 1) mod K`; fallback to `M[0]` instead of `F`. I1, I3–I6, I10.
- **T2 (withdrawn in r2).** The separate mutation seam is dropped; T1's hand-computed table kills the same mutants.
  The kept-historical-check mutant is covered by T11, the hold mutant by T8.
- **T3 Long outage, throughput.** In-process cluster (M0 extends `EngineCluster` to `n` members and to stopping and
  restarting one): 4 members, threshold 3, and 3 members, threshold 2. Continuous load; stop `F` at `h0` for at least
  `3K` heights. Assert: exactly one view change at `h0`, one per hand-back height, none elsewhere; every member reports
  the same `leader` at every height. Record blocks per minute healthy, with `F` down on the base commit (M0) and with
  `F` down on the new rule.
- **T4 Hand-back.** Restart `F` mid-outage. It catches up, follows `s`, and proposes at view 0 at the next hand-back
  height; no view change at that height; `s = F` afterwards. Variants: `F` behind at the hand-back height (one `T`,
  §7.5); **`F` prepares at the hand-back height and then dies**: the value finalizes at view 1 with origin proposer
  `F`; with the member after `F` live, `h + 1` pays one extra `T` and that member becomes `s` (§7.2). Variant: `F`
  wins a view `≥ 1` at a non-hand-back height after the members before it fail, and becomes `s` there (D3).
- **T5 Cascades.** Stop `s` while `F` is down with the member after `s` live (one view change, new `s`); stop `k = 2`
  consecutive members after `F` (the cost is paid once, §7.2); bring them back (no change until they win a view change
  or the hand-back). **Cascade after a failed hand-back (§7.2 example):** 7 members, threshold 5, sorted
  `[F, A, B, C, D, E, G]`, `s = B`, `A` down; `F` prepares at a hand-back height `h` and dies; `B` recovers the value at
  view 1; at `h + 1` views 0 and 1 time out (`T + 2T`) and `B` proposes at view 2 and becomes `s`.
- **T6 Restart, catch-up, snapshot, resync.** Restart a follower and `s` mid-outage (view state restored, same leader);
  a member that lags across a sticky period and a hand-back height catches up and then votes; a checkpoint snapshot
  restore and a resync sidecar restore compute the same `s`.
- **T7 ADR-068.** Prepared value from `s` at view 0, `s` crashes, re-proposed at view 1 by `leader(h, 1)`; finalizes;
  `s(h + 1)` is the origin proposer; one extra `T` with the member after the origin proposer live, `T + 2T` with that
  member also down; a re-proposal from a member that is not `leader(h, targetView)` is rejected.
- **T8 ADR-070 and #155.** Compact proposals from `s` are accepted, from `F` at a non-hand-back height rejected;
  need-full is answered by `s`; the hold keeps the sticky leader's next-height proposal when the parent's full round or
  compact round is open, and does not hold it without either (D6); a hold that judges with the parent hash instead of
  the parent header fails this test; the D6 latency case (the parent removes its own proposer) costs at most one tick;
  propose-on-commit runs on `s`.
- **T9 Governance.** A governed removal of `s` taking effect at `h` gives `leader(h, 0) = F`; a governed add keeps `s`;
  a governed removal of `F` stays void, judged against the committed `F`.
- **T10 Adversarial.** A view-0 proposal from `F` at a non-hand-back height with `s ≠ F` is rejected; one from `s` at
  view 0 of a hand-back height is rejected; a view-`> 0` block without a valid NewView is refused live and in catch-up
  (existing tests stay green).
- **T11 History check (D5) and profile binding (D9).** A certified block whose proposer is a member but not the leader
  the rule names is accepted in catch-up and as a re-proposal origin header; an uncertified block, a bad view-`> 0`
  justification or a non-member proposer is still refused. A member configured with a different `F` or mode refuses
  to start on a retained store, and on a fresh store its proposals and votes are rejected by the context check. A store
  from the base build refuses to start on the new build, both at tip `≥ 1` (marker mismatch) and **at tip 0 with retained
  height-1 consensus records** (a vote lock and locked envelope, a prepared value, a timeout) written under the old
  profile (D9). A new-build store stopped at tip 0 with its own height-1 records starts and finishes height 1.
- **T12 Idle.** With `F` down and the chain idle, no member times out; the first work after the gap is proposed by `s`
  at view 0. Variant: `F` stopped and the first height with work is a hand-back height: after one `T`, `s` proposes at
  view 1.
- **T13 Idle hand-back with a peer timeout (new in r2).** 4 members, threshold 3. `F` returns and is caught up; at a
  hand-back height work is given to **only two followers**; they time out view 0, and the **idle third follower's
  timeout vote**, prompted by their timeouts, is required to reach the quorum that installs view 1 (the test asserts it
  is in the NewView); `s` proposes at view 1 and stays `s`; `F` leads view 0 at the next hand-back height when it has
  the work.

Cluster drills (real nodes):

- **V1 DevKit cluster.** Four nodes on devnet (the `appchain-cluster` QA setup extended to four members), continuous
  load, `F` stopped for at least one hour: blocks per minute before, during and after; view changes per hand-back
  height; restart `F` and observe hand-back; restart a lagging member during the outage.
- **V2 Redeploy rehearsal.** A chain built on the base commit is stopped, once after some blocks and once before
  height 1 committed with a height-1 prepare lock persisted; the new build refuses both stores (D9); the chain is
  redeployed fresh on the new build, and a new member catches up from genesis.
- **V3 WAN (optional).** The multi-VM WAN cluster with `F` down for at least two hours under the payments load:
  throughput against the healthy baseline, hand-back after `F` returns, a lagging member restarted mid-outage.

## 11. Milestones

- **M0 Harness and baseline.** Entry: this ADR accepted. Work: extend `EngineCluster` (or `ThreeMemberEngineHarness`)
  to `n` members with stop and restart of one member and a blocks-per-minute meter; run T3's outage on the base commit.
  Exit: the "today" column of §7.2 measured and recorded in this ADR.
- **M1 Rule, history check, profile binding, cleanup.** Entry: M0. Two PRs:
  - **M1a:** D1–D6, D9 and D7 except the rotating window removal: the engine, the consensus profile and its tip-0
    check, `GovernedMembership`, the sequencer SPI and `FixedSequencerMode`, status, the consensus and operator guides.
    Exit: T1 and T3–T13 green; existing engine, catch-up, profile, ADR-068 and ADR-070 suites green; I1–I11 each named
    by at least one test.
  - **M1b:** D7's rotating status and window-rule removal (the window settings, their docs, the deployment renderer,
    the `appchain-rotation-governance` QA harness and the capability catalog). Entry: M1a. Exit: the rotation suites
    and the `appchain-rotation-governance` harness green without the window settings.
- **M2 DevKit drills.** Entry: M1a and M1b. Exit: V1 and V2 pass; numbers recorded. Status moves to Accepted on the
  maintainer's call.
- **M3 WAN drill (optional).** Entry: M2. Exit: V3 passes; numbers recorded.

## 12. Consequences

- A fixed-mode chain survives a long outage of `F` at close to normal speed, and returns to `F` without operator
  action once `F` wins a hand-back opportunity or a view `≥ 1`.
- `F` is the preferred leader, not the only one. Operators read `stickyLeader` to see who leads.
- `F` and the sequencer mode are part of the chain's identity (D9). Changing `F` means a new chain.
- Historical blocks are judged by certificates only, in every built-in mode (D5). This removes one redundant check.
- The engine owns the leader rule for both built-in modes; the built-in sequencer classes no longer give answers the
  engine does not use, and the rotating window settings are gone.

## 13. Risks

- **R1 Mixed versions.** A member left on the old build cannot join the redeployed chain: its profile and context
  differ. Mitigation: the stop-all redeploy procedure (§9), V2.
- **R2 Hand-back is an opportunity, not a deadline.** `K` bounds hand-back opportunities, about `K · T` of wall clock
  (≈ 2.8 h at the defaults) and longer on a lightly loaded chain. An up `F` can miss one (§7.5), and while `F` is down
  a live backup keeps winning view 1 at every hand-back height (§7.4). Mitigation: governed removal of a faulty or slow
  `s`, which needs its approvals included in blocks; a backup that omits them delays the removal until another member
  leads a height (§7.4). The operator guide says so.
- **R3 Repeated recovered values from one origin proposer.** If `s` keeps preparing at view 0 and failing to commit,
  each height pays a timeout and `s` stays sticky through ADR-068's origin header. The old rule has the same per-height
  cost with `F` in that state, so this is no worse than today; T7 covers the single case.
- **R4 Status consumers.** Tools that read the fixed mode's `proposer` or the rotating `currentProposer` status field as
  "the leader" must read `leader`.

## 14. Questions (all resolved in r2)

- **Q1 `K` and its form.** Resolved: `K = 1024`, a protocol constant. No setting.
- **Q2 An explicit resume.** Resolved: not now. The lattice is the only hand-back path.
- **Q3 D5 scope.** Resolved: the historical leader check is dropped for every built-in mode.
- **Q4 SPI shape.** Resolved: `shouldProposeNow` and `checkProposal` become custom-only default methods; the built-in
  modes' stale answers are deleted (D7).
- **Q5 Rotating.** Resolved: `rotating` stays per-height (D8).

## 15. Related findings (out of scope)

- `AppLedgerOperatingProfile` rejects `rotating` in the standalone profile citing the L1 slot clock
  (`api/AppLedgerOperatingProfile.java:54-56`), although the engine's rotating rule does not read L1. Whether to lift
  that restriction once the window rule is removed (D7) is a separate decision.
- The anchor leader is a separate fixed role (`docs/APP_CHAIN_CONSENSUS_GUIDE.md` §6.4). The operator guide notes that
  anchoring stops while `F` is down if both run on one node (D7); this ADR does not change the anchor role.
- (r1 listed the missing profile binding of `sequencer.mode` and `sequencer.proposer` here; r2 adopts it as D9.)

## Revision history

- r1 (2026-12-12): initial version.
- r2 (2026-12-12, responds to the Fable and Codex reviews of `f26b6ef08`, merged into one list):
  item 1 (P1) → new D9 and I11 bind `sequencer.mode` and `F` into the consensus profile; §1.6 states why (replay of
  governed removals depends on `F`); I9, §8, §9 and §15 amended; the guidance on changing `sequencer.proposer`
  removed; existing chains are redeployed fresh, with no marker migration; D5's upgrade arguments rewritten
  accordingly; T11 and V2 reworked.
  Item 2 (P2) → D2 rewritten as one permutation per height (`P(h)[v mod n]`); I3, §7.1, T1 updated.
  Item 3 (P2) → D3, §7.4, §7.5 and R2 state the conditional guarantee (`K` bounds opportunities, ≈ `K · T`; a backup
  keeps winning view 1 while `F` is down; governed removal of `s` as the remedy); new T13.
  Item 4 (P3) → D6 accepts the open compact round's header; latency case noted; no candidate cache.
  Item 5 (P3) → §7.2 row and T4 variant for `F` preparing at a hand-back height and then dying.
  Item 6 (P3) → §1.1 states the rotating formula exactly, with the genesis parent hash.
  Item 7 (P3) → T2 withdrawn (folded into T1); V3 and M3 optional; rotating status mismatch fixed in D7 (window rule
  and settings removed); operator-guide line on anchoring added.
  Item 8 → Q1–Q5 resolved as listed in §14.
- r3 (2026-12-12, responds to the Fable approval with nits and the Codex clarifications on `ba538ee80`):
  item 1 → I7 reworded: the leader's identity is in no digest, while `F` and the mode are context inputs through D9.
  Item 2 → §7.2 "`F` comes back" row says "next hand-back opportunity". Item 3 → D7's rotating window removal moves to
  its own PR, M1b; M1 split into M1a and M1b. Item 4 → D3 "Scope of the lattice": the lattice governs scheduled
  view-0 hand-backs; `F` can win a view `≥ 1` at any height and become `s` earlier; anti-flapping text and §7.5
  adjusted; T4 variant. Item 5 → §7.2 qualifies every one-timeout figure on a live successor, adds the 5-of-7 cascade
  example (`T + 2T`); T4, T5 and T7 qualified, T5 gains the cascade test. Item 6 → §7.4, R2 and the operator-guide line
  state that removing `s` needs its approvals included, which a sticky backup can delay while `F` is down. Item 7 →
  T12 variant (`F` stopped at a hand-back height: `s` at view 1 after `T`); T13 gives work to two followers and
  requires the idle third follower's timeout vote in the quorum; §7.5 example aligned. Item 8 → D9 adds the tip-0
  check of retained height-1 consensus records against the effective context digest; T11 and V2 cover it.
- r4 (2026-12-12): measured numbers recorded (§7.6, referenced from §1.4 and §7.2): the M0 "today" column (10.3 and
  10.8 blocks/min in process with `F` down), the M1 T3 results under the sticky view (357.8 and 542.2), and the M2
  DevKit drills V1 (55.9 blocks/min over a 65-minute outage against 56.0 healthy; view changes only at the failure,
  the hand-back heights and a quorum loss; hand-back at view 0) and V2 (PASS). No design change. Status stays
  Proposed; Accepted is the maintainer's call.
- Accepted (2026-12-12): the maintainer accepted the design as of r4. No text change besides the status line.
