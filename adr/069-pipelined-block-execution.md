# ADR-069 — Pipelined block execution: build the next block while members verify this one

- **Status:** Withdrawn (2026-12-11, r10) after measurement. Implementation PRs #175, #176 and #177 closed.
  - Before r10 (kept as the record): Proposed (2026-12-10, r8). r2 answers the r1 review and r3 the r2 review
    (Fable decides, ready for PR at r2; Codex). r4 records D2c, M1's entry task, done on the merged engine, and r5
    answers its review. r6 records M1 as built (branch `feat/adr-069-m1`) and its review. r7 records M2 as built
    (branch `feat/adr-069-m2`) and its review. r8 records M3 as built (branch `feat/adr-069-m3`) and its review.
    r9 adds the `fast-commit` start barrier. See the revision history.
- **Prerequisites.** Every one of these must be merged before M2 starts (M1's entry gate lists them again):
  - #144: no commit after a timeout.
  - #145: run a follower's view timer only while work is pending.
  - #146: ADR-068, accepted.
  - #148: consensus hardening.
  - ADR-068 M1–M3: #154, #159 and #163 (the round view, `~consensus/repropose` and the cutover voting gate).
  - #155: propose-on-commit, which holds a proposal for the height after the open one.
  - The M4a line, `feat/m4a-integ` (#130): the backward-skew bound, the outcome staging and the admission timestamp.
- **Builds on:** ADR-036 (certified view change), ADR-068 (one block hash per height), ADR-067 (parallel execution,
  its D2 capability flag and D8 serial rechecks), and ADR-025 (authenticated state backends and candidates).
- **Evidence base.** Line numbers hold only at the commit they are cited at. D2c re-derived D2's inputs and D4's
  barrier on the merged engine in r4; D2, D2a, D2c, D4, D5 and D6 cite it as `base:<line>` (r5 completed D2 items
  3–4, D2a, D5 and D6). D3, D3a and D6a–D7 still cite the ADR-068 stack at `17eae9ed1`.
  - **Merged engine (r4):** local branch `feat/adr-069-base` at `fef9960ec`: `origin/feat/adr-068-m0-runbook`
    (`17eae9ed1`) with `origin/perf/propose-on-commit` (`174a0420d`, which carries #145 and the M4a line) merged
    into it. `base:<line>` is `engine/AppChainEngine.java` at that commit; other files at that commit are cited by
    path. The merge commit message lists every conflict and its resolution. It pins Yano `0.1.0-pre22` (the
    ADR-068 stack pinned `0.1.0-pre20-9370f5a-SNAPSHOT`). `base:` always means `fef9960ec`, also after the review
    fixes committed on that branch since.
  - Engine: `origin/feat/adr-068-m0-runbook` at `17eae9ed1`, the top of the ADR-068 stack. It contains #144, #148,
    #154, #159 and #163. Unqualified line numbers are in `engine/AppChainEngine.java` at that commit.
  - Propose-on-commit: `origin/perf/propose-on-commit` at `174a0420d`, cited as `poc:<line>`.
  - M4a line: `origin/feat/m4a-integ` at `5f6db4da2`, cited as `m4a:<line>` (same file).
  - Measurements: WAN run 6, local branch `perf/m4a-wan-cluster-run6` at `0f9cc2f71`
    (`qa/harness/asset-gateway/WAN_CLUSTER_PILOT.md`, "Sixth run"), and the evidence directory
    `yano-x-drill-evidence/m4a/wan-cluster/run6/`. Every derived figure comes from
    `console/adr069-phase-shares.py` in that directory. Its output is saved beside it as `adr069-phase-shares.out`.
  - `origin/main` is at `00274933b`.
- **Numbering note:** Yano X uses 057–061 and 065–068 (067 is PR #140, 068 is PR #146). Core Yano uses up to 064.
  069 is unused in both repositories, in every open pull request and in every remote branch (checked 2026-12-10).
- **Risk:** high. It changes when a node executes a block and on which state. It changes no wire message, block
  header, block hash, vote, certificate, state root, consensus context, genesis or anchor datum.

## Outcome (r10): measured and withdrawn

WAN run 7 measured M1–M3 against `off` and found no setting in which `leader` was faster. The decision is
withdrawn; the rest of this ADR is kept unchanged as the record of what was designed and built.

**Evidence.** Run-7 harness `wan7/` (`STATUS.md`, `console/*-steps.log`, `console/*-sustain.log`, the `run-*/pilot-*`
directories) and `yano-x-drill-evidence/m4a/wan-cluster/run7/`. Every phase below ran the third run-7 build
(`6df5bb95b`, ZIP sha256 `84712e30…`), which predates the r9 `fast-commit` barrier. Step rates are finalized
messages per second in a 90 s window; a step passes or fails by the run-5 rule, and every accepted message in
every step reached FINAL.

| Cluster | Phase | Result |
| --- | --- | --- |
| `wan-vm3-7b`: 3 nodes on one VM, threshold 2 | 1,400/s step | `off` 1,395.0/s, `leader` 1,305.4/s, exec+`leader` 1,291.5/s |
| | block interval at 1,400/s | `off` 344 ms, `leader` 1,161 ms (exec+`leader` 1,400 ms) |
| | `min-interval` 0, last good step | `off-mi0` 1,400/s, `leader-mi0` 400/s |
| `wan-vm3l-7`: laptop member not in the quorum (3 of 4) | 1,400/s step | `off` 1,376.1/s, `leader` 1,331.9/s |
| `wan-geo3-7`: laptop + 2 VM nodes, threshold 3 of 3, WAN round trip (~0.41 s) inside every quorum | last good step | `geo-off` 900/s, `geo-leader` 400/s |
| | sustained 640/s for 300 s, submit-to-final p50 | `off` 2.68 s, `leader` 3.78 s |
| `wan-geo3r-7`: as `wan-geo3-7`, rotating leader | last good step | `geo-rot-off` 900/s, `geo-rot-leader` 400/s; sustained 640/s p50 3.12 s vs 3.98 s, p95 5.92 s vs 9.52 s; with rotation about 72 % of attempts stop at the `not-leader` barrier, since the next height belongs to another node |

**Correctness held.** Zero divergence in every phase (the speculation and executor counters on every node, and the
parity check of height, root and message root after every step). The shadow qualification phase (`Q`: `shadow`,
executor off) passed with zero divergence and no trip on any node.

**Why it did not pay off.**

- **The lane was slower than the serial path.** The speculative build ran about 2× slower than a serial build: at
  1,400/s the leader's lane spent 49,310 ms executing 77 blocks (about 640 ms each), while the members executed
  the same blocks in about 310 ms each. The lane is serial and has no read-ahead, and speculative selection
  serialised the engine thread.
- **Early selection delays late messages.** A speculative child carries the messages selected at its start, during
  the parent's round. Messages that arrive during that round wait one more block. Blocks came more often but held
  fewer messages each (`wan-geo3-7` at 640/s: 195 blocks at 1,502 ms against `off`'s 172 at 1,729 ms; at
  `min-interval` 0 and 400/s: 71 ms against 98 ms), so latency rose and the ceiling fell. On the VM at 1,400/s the
  slow lane stretched the interval instead (1,161 ms against 344 ms).
- **No round trip to hide.** Below about 2× the build time the commit round trip leaves nothing to overlap. The r9
  `fast-commit` barrier bounds the loss there by not speculating, but it cannot create a gain, and where the
  round trip is long (`wan-geo3-7`) the slow lane and late selection still lost.

**What would be needed to revisit it.**

- A lane build as fast as a serial build: parallel admission and read-ahead on the chained candidate.
- Selection at publication time, not at the parent's proposal, so a child carries the messages that arrived
  during the parent's round.
- Evidence from a multi-VM WAN, not one VM plus a laptop.

Compact block proposals (ADR-070) and the other run-7 fixes (the ADR-060 gossip priority lane and vote lane, #135,
#137, #138, the selection cap, the early echo drop) do not depend on this ADR and stand without it.

**Notation.** D1–D11 are decisions; r2 adds D2a–D2c, D3a and D6a–D6d. I1–I12 are invariants (I11 and I12 are new in
r2), T1–T16 tests (T13–T15 new in r2, T16 in r3), V1–V3 WAN measurements, M1–M4 milestones and Q1–Q8
questions (all answered in r2). Cite them as 069-D3 and so on.

Paths are abbreviated:

- `engine/` is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`;
- `api/` is `framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`.

**N** is the block in the open round and **N+1** the next one. B, P and R are the three serial phases of §1.1.

## 1. Context

### 1.1 One block cycle is three serial phases

Every block passes through three phases, one after another:

1. **Build (B), on the leader.** `doProposeTick` (`:888-1070`) selects messages from the pool (`selectMessages`,
   `:1072-1211`), executes them on a candidate of the committed state (`applyBlock`, `:1036`, `:3007-3068`) and
   writes the state root into the header. Only then does it lock, sign its prepare and broadcast the proposal
   (`:1048-1062`).
2. **Prepare (P), on the members.** `handleProposal` (`:1530-1766`):
   - checks the proposal against the committed tip (`prevHash == tipHash`, `:1604`);
   - checks every message's profile, TTL and member signature (`:1663-1677`);
   - re-executes the block (`:1714`) and compares the root byte for byte (`:1722`);
   - locks and votes (`:1741-1749`).

   A prepared QC follows (`maybePrepare`, `:2569-2591`).
3. **Commit (R).** Commit votes (`enterCommit`, `:2619-2640`), the certificate (`maybeFinalize`, `:2727-2749`) and the
   durable write (`commitRound`, `:2860-2880`).

The proposal for N+1 can start only once N commits. With propose-on-commit (#155), the leader starts N+1 right after
the commit (`scheduleProposalAfterCommit`, `poc:1005`, called at `poc:2544`). Before #155 it waited for the next fixed
tick (`engine/AppLedgerRuntime.java:4736-4737`). So the B, P and R of consecutive blocks never overlap. All consensus
work, and all execution, runs on one thread per chain (`app-chain-engine-<chain>`, a `ScheduledThreadPoolExecutor(1)`,
`:668-669`).

### 1.2 What WAN run 6 measured

These are run-6 figures, mostly from the 3-node `vmprop3` chain in the `on250` phase. Every derived number comes from
`console/adr069-phase-shares.py`.

- **One large block.** Height 3,597 (1,918 payments): build 876 ms, prepare quorum 846 ms after the proposal, commit
  residual 189 ms and wait 10 ms, for a cycle of 1,921 ms.
- **Idle engine threads.** Over the 58,775 ms JFR window of the sustained 1,140/s step (`gate.json`):
  - the proposer built for 25,124 ms (0.427 of the window);
  - the members' prepare quorum took 24,340 ms (0.414).

  The proposer's engine thread waits during the members' prepare, and a member's waits during the build, so each is
  idle about 40% of the time on this path.
- **Phase shares of the sustained interval.** Build 0.348, prepare quorum 0.328, commit residual 0.141, wait 0.183.
  The 5-node `on250` sustained step gives 0.374, 0.344, 0.158 and 0.123. These are wall-time shares of the block
  interval. They are not the README's `f_stm` figures (0.345 and 0.334, the state machine's share of engine CPU),
  which measure something else.
- **The prepare phase is not all execution.** It includes the member's validation: message profiles, TTLs and
  member signatures (`:1663-1677`), plus the L1 and observation checks. In M3 that validation still runs after the
  parent commits (D6c). Only execution moves earlier. V1 and V2 measure the two parts separately (D11).
- **Long gaps.** The 2–9 s gaps are large-block cycles of 3,100–3,700 messages: build 1.2–1.9 s, prepare quorum
  1.0–1.7 s and commit residual 0.27–0.93 s. A long cycle lets the backlog grow, so the next block is larger
  (run-6 README).
- **Propose-on-commit is already in.** Against the `off` control it raised the last good step ×1.04–1.13 (run-6
  README).
- **The leader signs almost every certificate.** The leader `c` signed all but 2 of the 7,715 certificates in the
  block breakdowns of all eight phases. Both exceptions are in an `offb` phase.
- **The ordered log.** It is not execution-free: `OrderedLogKernel` writes a `FinalizedMessageIndex` record and a tip
  record per message into the MPF state (`api/transition/OrderedLogKernel.java`, `decide`). From the node logs of
  `orders3` (437 full blocks of 5,000 messages, all phases), the p50 figures are:
  - from commit to the next proposal: 1,066 ms (the build, plus the tick wait in `off`);
  - from the proposal to member `d` prepared: 787 ms;
  - from prepared to commit: 206 ms;
  - the whole cycle: 2,050 ms.

### 1.3 Modelled ceilings (estimates, not measurements)

**Every figure in this section is modelled.** The script replays each recorded block's B, P and R through the
dependency rules of an option and compares the result with the recorded serial work path. The model assumes that:

- the leader always has work waiting;
- blocks keep their recorded size;
- per-block costs do not change;
- overlapped work gets its own core;
- the whole prepare phase can move before the parent's commit.

None of these holds exactly. Blocks shrink when cycles shrink, fixed costs then weigh more, and the validation part
of P stays after the commit (§1.2). The real gains will be lower.

| Option (§3) | Cycle model | All 29 `on`/`on250` steps | The 4 sustained steps | Height 3,597 |
|---|---|---|---|---|
| Serial (today) | B + P + R | 1 | 1 | 1,911 ms |
| (d) M2: the leader builds N+1 during N's prepare and commit | max(B, P + R) | ×1.67–1.87 | ×1.74–1.78 | 1,039 ms |
| (d) M3: members also pre-execute N+1 (depth 1) | ≈ max(B, P, R) | ×1.82–1.98 | ×1.96–1.97 | 960 ms |
| (d) at depth 2 (rejected, D2) | ≈ max(B, P, R) | ×2.10–2.37 | ×2.26–2.31 | 881 ms |
| (b) stream the body before the root | max(B, P) + R | ×1.60–1.74 | ×1.63–1.65 | — |
| (a) chained votes, or (c) decoupled execution | ≈ max(B, P) | ×2.12–2.44 | ×2.25–2.32 | — |

The ordered log's work path gives ×1.88 under the M2 model.

The "about ×1.7" in this ADR is the M2 row. It is **modelled, not measured**.

**ADR-067 and ADR-069 gains are not additive.** ADR-067 shortens B and P by running parts of them on a thread pool;
this ADR overlaps B with P and R. Both draw on the same executor pool and the same cores, and a shorter B and P leaves
less to overlap. V1 runs with run 6's `threads` settings, so its result already includes ADR-067's M1 paths.

## 2. Goals and non-goals

**Goals:**

- Overlap the leader's build of N+1 with the members' prepare and commit of N.
- Later, also overlap the members' execution of N+1 with the commit of N.
- Keep the consensus protocol unchanged. That includes:
  - what a vote attests;
  - every wire message and format;
  - ADR-068's identity guarantees;
  - the commit-after-timeout rule.
- Make the change node-local, so that it can be switched off on any node at any time.

**Non-goals:**

- Changing the fault model, the per-height three-phase protocol, the leader rotation, or what a header commits to.
- Lowering the latency of one block on an idle chain. Option (d) cuts queueing under load, not the B + P + R of a
  single block.
- Speculating for composites or execution-backed machines (ADR-067 D15 keeps them serial).

## 3. Options

### 3.1 (a) Chained, HotStuff-style votes on an uncertified parent

The leader proposes N+1 on N's uncommitted candidate, and members vote for N+1 before N has a certificate. A vote for
N+1 then also vouches for N, and the commit of N follows from QCs on its descendants.

- **What a vote attests.** "This block extends a chain whose uncertified prefix I accept." That is a new meaning.
- **Safety.** A new commit rule. It must be proved again against:
  - ADR-036's view change;
  - ADR-068 D3: a prepared value is re-proposed with its exact bytes, and a fresh value is allowed only without a
    prepared QC;
  - the #144 gate.

  A NewView would carry a chain of prepared values, and the gate would have to cover descendants.
- **Liveness.** A view change at N invalidates every uncertified descendant.
- **Wire and format.** Either the header gains a justify field, which means `BLOCK_VERSION` 4
  (`api/AppBlock.java:50`), or the vote format changes. Either way, the consensus context moves to protocol 4:
  `ConsensusContext` accepts only protocol version 3 (`api/consensus/ConsensusContext.java`, constructor).
- **Versioning.** Protocol 4 at an activation height, through an ADR-068-style stop-all cutover.
- **Complexity.** The highest of the four options.
- **Gain.** The highest modelled ceiling (×2.12–2.44), about ×1.1–1.2 above (d) M3 (modelled).

### 3.2 (b) Stream the ordered body before the root

The leader sends the selected messages first, and the header with the state root later. Members execute while the
leader is still executing.

- **What a vote attests.** Unchanged: votes are on the header.
- **Wire.** New: a body message, a header message, and their binding through the messages root.
- **Gain.** It overlaps two executions of the same block, which cuts the latency of a single block. Its throughput
  ceiling is the lowest (×1.60–1.74): the commit phase stays serial, and N+1 still waits for N's commit.
- **Complexity.** Medium, plus a wire version.

### 3.3 (c) Decouple ordering from execution (Aptos, Monad)

Consensus orders block bodies only, and execution and state roots follow k blocks later. Monad's proposals
"don't include the merkle root of the state trie"; they carry the root from "`D` blocks ago", with `D` set to 3
(§13 R2). For Yano X this means:

- **Header and identity.** The state root leaves N's value (`AppBlockCodec.valueHash`,
  `api/codec/AppBlockCodec.java:71-83`), or becomes the root of N−k. That needs `BLOCK_VERSION` 4, a new meaning for
  `valueHash`, and an activation height in every verifier.
- **Proofs.** A state proof at height h is checked against a root first certified at h+k. Every proof subject,
  `ProofVerifier`, `EvidenceVerifier`, snapshot proof bundles, the on-chain proof libraries and the SDKs change: every
  row of ADR-068 §5.2 except the cert notice.
- **Receipts and outcome records.** A "final" payment is ordered but not executed for k more blocks. Its receipt, and
  the DA outcome-root receipts of ADR-059 M4a, wait k blocks. Clients and the exit app need a second notion of
  finality.
- **Anchors** can name only an executed root, so they lag k blocks, and the datum's meaning changes.
- **Effects.** Effects such as L1 settlements lag k blocks.
- **Divergence after finality.** Members that compute different roots for an ordered block cannot revise the order,
  so the chain halts. Today a divergent root never reaches a prepare quorum.
- **The trustless exit** keeps working, but every exit waits k more blocks.
- **Gain.** About the same as (a). Execution throughput is still bounded by each node's own serial execution.

### 3.4 (d) Speculate locally, vote only on committed parents

The leader builds N+1 on a candidate chained on N's prepared candidate while N is being voted. Later, members also
pre-execute N+1 on their own prepared N.

**No signature is ever produced for a block whose parent is not the signer's committed tip.** Speculation is a
node-local cache of execution results, keyed by the exact inputs. Every check and every vote runs at the same point,
against the same committed parent, as today.

- **What a vote attests.** Unchanged (D5, I1).
- **Wire, format, versioning.** None change. Members that do not speculate see ordinary proposals. In M3 a proposal
  may arrive before its parent commits; #155 already holds such proposals (`poc:1493`, `poc:2239-2265`), and D6b
  buffers the early votes.
- **Safety.** Unchanged: the protocol is unchanged and speculation signs nothing. A result is reused only when its
  inputs are the serial inputs (D4, D6c, I3). Once a block has been announced, the leader proposes only its bytes
  (D6a, I5).
- **Liveness.** A wrong speculation costs at most a serial re-execution. An announced block that later fails its
  publication checks costs one view change (D6a).
- **Complexity.** Contained in the engine, the MPF backend and one SPI flag.
- **Gain.** Modelled at ×1.74–1.78 (M2) and ×1.96–1.97 (M3) for the sustained steps.

Zaptos describes the members' half of this idea for Aptos: "optimistically running the execution stage" when the
proposal arrives. If the block is not ordered, "the computed block state becomes obsolete" (§13 R3). Option (d) keeps
Yano's stronger rule: a vote waits for the committed parent.

### 3.5 Comparison

| | (a) chained votes | (b) streamed body | (c) decoupled | (d) local speculation |
|---|---|---|---|---|
| What a vote attests | new: an uncertified prefix | unchanged | the ordered body only | unchanged |
| Wire change | yes | yes | yes | no |
| Header and `BLOCK_VERSION` | 4 | 3 | 4 | 3 |
| Consensus context protocol | 4 | 3 | 4 | 3 |
| Proofs, anchors, receipts, effects | unchanged | unchanged | all lag k blocks | unchanged |
| Rollout on an existing chain | stop-all cutover | a mixed-version design | stop-all cutover plus SDKs | node-local setting |
| ADR-068 interplay | new chain-recovery rules | none | identity redefined | bound by block bytes (D6a, D7) |
| Modelled ceiling, sustained (§1.3) | ×2.25–2.32 | ×1.63–1.65 | ×2.25–2.32 | ×1.74–1.78 (M2), ×1.96–1.97 (M3) |

### D1. Choice: option (d), in two steps

Option (d) gets most of the modelled gap without changing the protocol. It ships in two steps:

- **M2 (the leader only)** targets the modelled ×1.7. It changes nothing on the members, which still execute serially,
  so they reject any wrong block from a leader speculation bug.
- **M3 (members pre-execute)** adds the rest. It ships behind its own setting, after M2's shadow evidence, and its
  first release needs one serial member per chain (D10).

Options (a) and (c) are rejected for now (§12); V3 has a numeric trigger for revisiting (a). Option (b) is deferred:
it addresses single-block latency, not throughput.

## 4. Threat model and trust assumptions

- **Members.** Permissioned and known (ADR-008.x). The design target is crash faults and honest nodes with bugs.
  Up to `max-byzantine-members` Byzantine members are tolerated as today, and no quorum rule changes. Clients trust
  their own organization's node. Funds must never be locked, and the trustless exit must keep working.
- **A faulty leader** can publish blocks that are wrong for their parent:
  - Members execute on their committed parent (M2) or reuse only an execution whose inputs are exact (M3), so a wrong
    block gets no prepare quorum.
  - A leader that sends two different fresh proposals at one height and view is equivocating. Honest leaders cannot
    do this under I5. Against a faulty leader, members' vote locks keep it safe, as today.
- **A faulty member** in M3 can send early proposals that name itself as proposer, or early votes. D6 pre-executes
  only proposals from the next height's view-0 leader. D6b buffers at most one vote per member, and only for the
  node's own held block. The worst case is wasted work.
- **Secrets.** Nothing new. Speculation signs nothing and persists no secret.
- **The trust boundary that moves.** Today a member's vote rests on a fresh execution on its committed state. In M3
  it may rest on an execution done earlier, on a prepared parent that has since become the committed tip. The two
  are identical only under D4's and D6c's exactness conditions.
  - **The risk:** a correlated bug in which the leader's and the members' speculative executions agree on a root that
    serial execution would not produce.
  - **Detection:** catch-up and replay always run serially (I7), and the required serial member in M3's first
    release raises an alert (D10). Such a bug would surface as a block that the serial member rejects, or as a
    certified block that a replaying node rejects (§11).

## 5. Decisions

### D2. The leader speculates one block ahead, off the engine thread

Speculation starts only when all of these hold:

1. **Settings.** The node's `block.speculation` is `leader`, `full` or `shadow` (D10), and `block.propose-on-commit`
   is on.
2. **The leader is idle on N.** The open round N is its own fresh proposal or re-proposal, in the current view.
3. **It leads N+1.** The node is `leaderFor(N+1, 0)`, computed with N's block hash as the parent seed. Today
   `leaderFor` reads `ledger.tipHash()` (`base:2863-2878`, seed at `base:2871`); it gains a parent-hash parameter.
   Custom sequencer modes at view 0 (`shouldProposeNow`, `base:988-990`) are excluded.
4. **The gates are open.** `votingAllowed()` (`base:388-418`) and `votingHealthy()` (`base:2277-2286`) hold.
   Speculation never runs below an ADR-068 cutover target.
5. **The parent is plain.** N passes the barrier (D4).
6. **There is work.** The pool holds selectable messages beyond N's.
7. **No contention.** The child can take its backend read stamp without waiting (D3a).
8. **No announcement yet.** No publication record exists for `(N+1, 0)` (D6a).

**When it starts.** At `max(N proposed, N.timestamp + block.min-interval-ms)` (Q1, answered). The default of
`block.min-interval-ms` equals `block.interval-ms` (`base:642-651`), which on run 6's chains is 1,000 ms. Since
`N.timestamp` is stamped before N's build, that default overlaps only the part of N's cycle after
`N.timestamp + 1,000 ms`. Real gains need a low explicit value, such as run 6's `on250` (250 ms). The user guide says
so (M4).

**r9: fast-commit start barrier.** The leader speculates only while the mean proposal-to-commit time of its own last
8 rounds exceeds the mean lane-path build time (selection plus lane execution; until measured, 2× the serial build),
counted as `speculation.barrier{fast-commit}`. Documented operating rule: keep `off` on low-latency clusters.

**Depth is 1.** A leader speculates only on the open round, never on a speculative block. D3's operation is written
so that longer parent chains remain possible (Q5, answered).

**It runs on a separate execution lane (D8), not on the engine thread.** Height 3,597's build took 876 ms, and the
leader's own commit vote is in all but 2 of 7,715 run-6 certificates (§1.2). A build on the engine thread would
delay N's commit by the whole build.

**Inputs.** The build is `doProposeTick`'s fresh-value path (`base:1022-1104`) with these inputs replaced. D2c's
full table (r4) lists every input with its class; these are the ones the speculative build replaces.

| Input on the merged engine | Speculative input |
|---|---|
| `prevHash = ledger.tipHash()` (`base:1033`) | `blockHash(N)` |
| the parent timestamp `ledger.tipTimestamp()`, tip metadata, read twice: the proposer's forward-skew self-check (`base:1038-1041`, `base:1057-1060`) and `validateForBlock`'s `parentTimestamp` (`base:1480`) | `N.timestamp`, for both reads |
| the L1 reference from `l1RefSupplier` (`base:1022-1032`) | sampled at build time, and at least N's `l1Slot`: followers require a monotonic reference (`verifyProposalL1Ref`, `base:3829-3876`, parent slot at `base:3839`) |
| a candidate on the committed state (`stateBackend.beginCandidate`, `base:3395`) | a candidate chained on N's prepared commit (D3) |
| `CommittedStateReader` (`base:4152-4168`) for topic admission (`TopicState`, `base:1475`) and `validateForBlock` (`base:1497-1499`) | a read-only view of the chained candidate before any write, which is the state after N |
| `validateForBlock(..., new AdmissionContext(height, committed reader, parentTimestamp))` (`base:1497-1499`) | the chained view and `N.timestamp` |
| the finalized-message dedupe (`ledger.messageHeight`, `base:1410`) | also excludes N's message ids |
| the sender-seq floor (`ledger.senderSeq`, `base:1446`) | the maximum of the committed floor and N's highest seq per domain (ticks included: `AppLedgerStore.senderSeqDomain`) |
| the pool, mutated during selection (`pool.drainCandidates` and `prunePooled`, `base:1385-1516`) | a read-only scan; removals deferred to publication (D2a) |
| mandatory inputs (`base:1042`, which drains with `consume = true`) and observation results (`base:1044-1050`) | none: the barrier requires none ready (D4.2), checked with the read-only probe |
| the fresh limit `P − R(n)` at N+1 (`freshProposalMaxBytes`, `base:1635-1637`, read at `base:1063` and `base:1088`) | unchanged: the membership at N+1 is fixed (D4.3) |
| the header view and justification (`currentView`, `currentJustification`, `base:1529`, `base:1538`) | view 0 and an empty justification, passed explicitly (D2b) |
| the timestamp `max(now, parent)` (`base:1057-1061`) | `max(now, N.timestamp)`, sampled after inputs are gathered, as #155 does |
| the floor-breaking governance filter (`floorBreakingCommands`, `base:1070-1084`, `base:1609-1621`) | not reached: the scan leaves `~governance/*` messages out, and a pending one makes N+1 build serially (D2a, r5) |
| outcome records staged at N's commit (`ledger.stageOutcomes`, `base:3241`) | no row needed (r4, D2c): N+1's validation and execution never read `app_outcomes` |

`validateForBlock` is specified as "side-effect free and safe for concurrent invocation", over "the committed state at
`candidateHeight - 1`" (`api/AppStateMachine.java`). The state after N is that state; it is only not yet durable.

The result is a **speculative block**: an `AppliedBlock` (`base:4108`), its hash, the parent hash and root it was built
on, and the deferred pool removals (D2a). It is held in memory only. Building it writes nothing durable, takes no vote
lock, signs nothing and broadcasts nothing.

### D2a. Speculation never mutates the pool or the observation queues (new in r2; F3, C5)

`selectMessages` removes rejected messages from the pool as it goes. This happens:

- for L1 observation and result topics (`base:1391-1407`);
- for already finalized messages (`base:1410`);
- for invalid, expired or non-member messages (`base:1416-1428`);
- in the sender-seq floor loop (`base:1440-1457`);
- for unauthorized results (`base:1461-1469`);
- for topic and admission refusals (`base:1481-1511`);
- for the approvals of a floor-breaking governed command, after selection (`base:1070-1084`).

`drainCandidates` leaves the messages it selects in the pool, but it first calls `sweepExpired()`, which removes
expired messages (`AppMsgPool.java:222-224`; `sweepExpired` at `:310`, also called from `add` at `:108`). It
therefore mutates the pool too. `selectMessages` is also the follower's pacemaker judgement since #145
(`pooledWorkOverdue`, `base:1258-1282`), so the read-only scan is a separate path, not a mode of `selectMessages`.
The speculative path:

- **Scans without removing (r3: genuinely read-only).** It uses a new pool operation that takes the pool's monitor,
  copies a bounded snapshot of the pending messages in pool order, and returns. It calls neither `sweepExpired()` nor
  `remove()`. Expired messages in the snapshot are skipped, not removed. The scan excludes N's message ids
  **before** applying the count and byte limits, so N's messages do not use up N+1's budget.
- **Leaves governance out (r5).** The scan skips every `~governance/*` message. If the serial selection would take
  one, speculation stops for N+1 (`speculation.barrier{governance}`) and N+1 is built serially after N commits.
  Whether such a message is kept depends on the pending approvals, which every commit rewrites (D2c row 21), so a
  governance message never rides in a speculative block.
- **Collects removals.** It records the removals that the serial path would make. They are applied only at
  publication (D6), and only for messages still pooled.
- **Peeks at observations.** The mandatory-input provider drains its queue
  (`mandatoryObservationFacts(..., true)` → `drainInjectable`, `cardano/AppChainSubsystem.java:382-396`, `:1276`).
  The speculative path does not call it; it checks readiness with the peek variant (`consume = false`, `:388`, the
  path validation already uses at `:456` and the #145 probe at `:1110`). If anything is ready, the barrier applies
  (D4.2).
- **Does not call the result provider.** The observation result provider allocates sequence numbers and signs
  envelopes (`buildDurableGenericObservationInput`, `engine/AppLedgerRuntime.java:2041-2060`). The speculative path
  never calls it. If results are ready, the barrier applies.

A discarded speculation therefore leaves the pool, the observation queue and the journal exactly as they were (I11).

**r6: as built in M1** (`AppChainEngine.selectSpeculative`, `AppMsgPool.snapshotCandidates`):

- **Governance stays in the window.** A `~governance/*` message is not skipped before the limits. It goes through
  the same checks as on the serial path; if the serial selection would keep it, the scan selects nothing and
  reports `speculation.barrier{governance}`. The outcome is the rule above, and the window is exactly the serial
  one.
- **Expired messages are skipped, not collected.** The serial path's sweep removes them at its next drain, so they
  are not among the deferred removals.
- **N's floor purge is applied read-only, before the limits.** At N's commit the runtime's finalized callback
  (`reconcilePoolAfterCommit` → `commitFloors`) removes pooled copies at or below N's highest seq per sender. The
  scan leaves those out before the count and byte limits, as it does N's own messages, so stale copies never use up
  window budget and the scan reaches the message the serial selection would.
- **An empty selection means no speculation** (D2 item 6): nothing is built or held, and N+1 is built after N
  commits.
- **Refusals log at DEBUG** on the speculative path; it removes nothing.
- **Thread (M2):** the selection runs on the engine thread; only the execution goes on the lane (D8).

### D2b. A child carries view 0 and no justification (new in r2; C3)

`buildCandidateBlock` takes the header view and justification from `currentView` and `currentJustification`
(`:1221`, `:1230`). Suppose N was re-proposed in view 1 (ADR-068 D3). While N's round is open, `currentView` is 1 and
`currentJustification` is N's NewView, and a child built from those fields would be invalid at N+1.

The speculative build therefore passes view 0 and an empty justification explicitly. At N+1 the view resets to 0 in
`finishHeight` (`:2889-2890`), so this is the header an ordinary fresh view-0 proposal has. T14 checks that the child
passes ordinary fresh-proposal validation.

### D2c. Re-derive the inputs on the merged engine (new in r2; F5)

D2's input table and D4's barrier were derived from the ADR-068 stack (with #155 and the M4a line read beside it), not
from the engine that will be merged. **M1's entry task** is to re-derive both on the merged engine, which is the
ADR-068 stack plus the M4a line plus #155. The task:

- lists every read that `doProposeTick`, `selectMessages`, `handleProposal` and `applyBlock` make outside the
  candidate;
- lists every write that `commitRound` makes outside the candidate, including `ledger.stageOutcomes`;
- shows that each pair is either overlaid on the parent or listed as a barrier condition.

The result goes into this ADR as a revision before M2 starts.

**r4: the result.** Done on `feat/adr-069-base` (Evidence base). Two classes:

- **Fixed:** fixed once N's bytes are known. Either it is a pure function of N's bytes, or it is a function of
  N's bytes and of node configuration that a running node does not change.
- **Changes:** can change between N prepared and N committed: it is written at N's commit, or it is node-local and
  moves with time or ingress. Every such row is overlaid on the parent, made a barrier condition (D4), or rechecked
  at publication (D6d).

| # | Input of the leader's build of N+1 | Read at | Class | Speculative treatment |
|---|---|---|---|---|
| 1 | Parent hash and height: `ledger.tipHash()`, `ledger.tipHeight()` | `base:1033`, `base:963` | Changes (tip meta, `AppLedgerStore.java:1329`) | Overlay: `blockHash(N)`, `N.height` |
| 2 | Parent state: the candidate base and every `AppStateReader` read in execution | `base:3392-3396` | Changes (MPF, at N's commit) | D3 chained candidate |
| 3 | Parent state for admission: `CommittedStateReader` in `TopicState` and `validateForBlock` | `base:1475`, `base:1497-1499`, `base:4152-4168` | Changes | The chained view before any write |
| 4 | Parent timestamp: `ledger.tipTimestamp()` (meta `tip_timestamp`) | `base:1038`, `base:1480`; `AppLedgerStore.java:663`, written at `:1330` | Changes | Overlay: `N.timestamp` |
| 5 | Block timestamp `max(now, parent)`, stamped after inputs are gathered | `base:1057-1061` | Changes (wall clock) | Sampled at build; rechecked at publication (D6d) |
| 6 | Forward-skew bound: the proposer's self-check and the voter's rule, which now defers instead of rejecting (#155) | `base:1146-1157`, `base:1965-1970` | Changes (both clocks) | Self-check on `N.timestamp`; D6d recheck |
| 7 | Backward-skew bound (M4a, opt-in) | `base:1975-1980` | Changes (the voter's clock at vote time) | D6d recheck with a margin; `full` refused (D10) |
| 8 | L1 reference: the stable point from `l1RefSupplier` | `base:1022-1032` | Changes (node-local L1 view) | Sampled at build, at least `N.l1Slot` (`base:3839`); D6d recheck |
| 9 | L1 window verdict of the reference (`l1RefValidator.check`) | `base:3846-3848` | Changes (window moves) | D6d recheck |
| 10 | Mandatory L1 prefix: `mandatoryInputProvider.inputs`, `consume = true` writes journal state | `base:1042`; `cardano/AppChainSubsystem.java:1275-1278`, `:382-396` | Changes (journal moves at N's commit, `blockCommitHook` → `stageFinalized`, `base:3242`) | Never called; D4.2 with the read-only peek (`consume = false`, `AppChainSubsystem.java:388`) |
| 11 | Observation results (signed with a fresh own seq) | `base:1044-1050`; `AppLedgerRuntime.java:5333-5339`, `:2041-2060` | Changes | Never called; D4.2 |
| 12 | Readiness of either (the #145 system-work probe: a read-only L1 peek and generic results or due ticks) | `AppChainSubsystem.java:1102-1110`; `AppLedgerRuntime.java:7467-7478` | Changes | The D4.2 check: speculation starts only while it reports nothing |
| 13 | Pool contents (ingress at any time; `removeFinalized` and tick floors at N's commit; `commitFloors` purge in the finalized callback) | `base:1385`; `AppMsgPool.java:222-243`, `:261-277`, `:186`; `base:3266`; `AppLedgerRuntime.java:6785` | Changes | Read-only scan (D2a) excluding N's ids; removals deferred |
| 14 | Message TTL (`isExpired(now)`) | `base:1420`, `base:1993` | Changes (clock) | Skipped in the scan; D6d recheck |
| 15 | Finalized-message dedupe (`app_msgs`) | `base:1410`; written `AppLedgerStore.java:1336` | Changes | Overlay: N's ids |
| 16 | Sender-seq floors (meta) | `base:1446`, `base:3891-3920`; written `AppLedgerStore.java:1356` | Changes | Overlay: max with N's seqs per domain |
| 17 | Membership, threshold and epochs at N+1 (the in-memory `MemberGroup`, mutated by `governanceWrites` → `processBlock` → `appendEpoch` at N's commit) | `group` reads at `base:1385`, `base:1420`, `base:1635`, `base:2863-2878`, `base:329-341`; `GovernedMembership.java:259-341` | Changes only if N's commit activates an epoch at N+1 | D4.3, extended in r4 to a pending handoff |
| 18 | Consensus context `consensusContextProvider.apply(N+1)` | `base:1528`, `base:1924`, `base:329-341` | Fixed when row 17 is | — |
| 19 | Leader of `(N+1, 0)`: `leaderFor` seeds non-fixed modes with `ledger.tipHash()` | `base:2863-2878`, seed `base:2871` | Changes (tip hash) | `blockHash(N)` as seed (D2 item 3) |
| 20 | D11 fresh limit `P − R(n)` | `base:1635-1637` | Fixed when row 17 is | — |
| 21 | Governance simulation for the floor filter (pending approvals) | `base:1609-1621`, `GovernedMembership.java:198` | Changes (expiry at every commit: `processBlock` drops approvals past their window and rewrites `gov_pending`, `GovernedMembership.java:281-283`) | Not reached: the scan leaves `~governance/*` messages out (D2a, r5) |
| 22 | Effects: `fxReader` (`app_fx_records`) in execution, and effect-result admission | `base:704`, `base:3402-3403`, `base:1462` | Changes (`stageFx`, `base:3239`) | D4.1 |
| 23 | Generic observations: `observationReader` (`app_observation_runtime`) | `base:705`, `base:3402-3403` | Changes (`stageObservations`, `base:3240`) | D4.1 |
| 24 | Outcome retention and the expiry queue (MPF keys, read from the parent state) | `SystemInputKernel.java:93`, `OutcomeKernel.java:112-176` | Changes (MPF) | D3 chained candidate |
| 25 | Outcome records and lookup index (`app_outcomes`) | read only by `stageOutcomes` at the block's own commit, `AppLedgerStore.java:1501-1541` | Changes (`base:3241`), but N+1 reads it only at its own commit, after N's batch is durable | None (D4.6) |
| 26 | Authenticated snapshot session: writes into the block batch | `base:3399-3406` | Changes | D4.4 |
| 27 | Framework state hook (L1 cursors into MPF), state-commitment, consensus-profile and observation-profile guards | `base:3397`, `base:3407`; `L1ObservationJournal.java:593`; `SystemInputKernel.java:94-95` | Changes (MPF) | D3 chained candidate |
| 28 | Header view and justification | `base:1529`, `base:1538` | Changes (view change at N) | D2b |
| 29 | Gates: `votingAllowed()` (tip vs cutover target) and `votingHealthy()` (L1 delivery health) | `base:388-417`, `base:2277-2286` | Changes | Checked at start (D2 item 4) and again at publication (D6d) |
| 30 | Operating profile (`AppLedgerOperatingProfile.accepts`, context binding) | `base:3830`, `base:340` | Fixed (node configuration) | — |
| 31 | Custom sequencer mode at view 0 | `base:988-990` | Changes (mode-defined) | D4.5 |
| 32 | `block.propose-on-commit` and `block.min-interval-ms` | `base:1174-1192` | Fixed (read at start) | D2 item 1 and "When it starts" |

**Commit writes, paired with their readers.** `commitRound` (`base:3231-3252`) and the catch-up path
(`base:920-932`) both end in `finishHeight` (`base:3260-3284`), which on the merged engine is the one place that
removes N's messages from the pool, calls the finalized listener, releases held next-height proposals and schedules
the propose-on-commit task:

| Write at N's commit | Who reads it for N+1 | Resolution |
|---|---|---|
| `stageFx` (`base:3239`) | the execution's `fxReader`; effect-result admission | D4.1 |
| `stageObservations` (`base:3240`) | the execution's `observationReader` | D4.1 |
| `stageOutcomes` (`base:3241`) | nothing before N+1's own commit | none (D4.6) |
| `blockCommitHook` → `L1ObservationService.stageFinalized` (`base:3242`, `AppChainSubsystem.java:1251-1256`) | the mandatory prefix expected for N+1 | D4.2 |
| `governanceWrites` → `processBlock` (`base:3244`, `base:2343-2354`): epochs, approvals, the pending handoff | rows 17–21 | D4.3 |
| `commitBlock` tip hash, height, timestamp, state root (`AppLedgerStore.java:1325-1331`) | rows 1, 2, 4, 19 | overlay or D3 |
| `commitBlock` `app_msgs` and sender-seq floors (`AppLedgerStore.java:1336`, `:1356`) | rows 15, 16 | overlay |
| `commitBlock` query index | no validation or execution read | none |
| `finishHeight`: `pool.removeFinalized`, view reset, `onBlockFinalized` (pool `commitFloors`, orphan re-sequencing, effect and observation runtimes) | rows 12, 13, 28 | D2a scan; D4.2 for ready results; D2b |

**What r4 changed in D2 and D4.** Row 25 needs no overlay and no barrier, so D4.6 is resolved. Row 17 found a
membership change that D4.3 missed: on a handoff-gated chain (ADR-059 D8b), `processBlock` activates a pending
handoff when the gate accepts N (`GovernedMembership.java:267-279`), even when N carries no `~governance/*` message.
D4.3 now covers it. Row 12 gives D4.2 its read-only check: the #145 probe already peeks without draining. Row 6
records that #155 made the voter defer a block ahead of its clock rather than reject it.

### D3. A candidate chained on a prepared parent (MPF only)

`MpfAuthenticatedStateBackend.beginCandidate` refuses any base other than the finalized head ("candidate base differs
from the finalized MPF head", `MpfAuthenticatedStateBackend.java:73`). The classic JMT backend does the same (`:66`)
and also takes an exclusive update lease.

M1 adds a backend operation that opens a candidate whose base is a prepared, uncommitted commit. The parent may itself
be chained, so depth 1 is a policy of D2, not a limit of the API. The name is illustrative:

```text
CandidateState beginCandidateOn(PreparedStateCommit parent, long targetHeight)  // targetHeight = parent.targetHeight + 1
```

- **Reads.** The child's overlay reads its own mutations, then each ancestor's prepared mutation map, nearest first,
  then the durable node store. Nodes are addressed by hash, so a node read from any layer has the same bytes.
- **The parent's map stays valid.** Today `MpfPreparedCommit.close()` clears its mutation map (`:427`). Under D3 the
  map is immutable once prepared and shared by reference. Closing the parent drops its reference without clearing
  the map, so a child keeps reading it after the parent closes, whether the parent committed or was discarded.
- **Prepare.** The child's prepared commit records base height N and base root `root(N)`. Once N commits, that is the
  finalized head, so the child stages and commits through the unchanged path (`commitRound`, `:2867-2872`).
- **Exactness (I3).** The child's root, its mutation set and everything persisted when it commits must equal what a
  serial candidate opened on the committed N produces. T1 checks this.
- **The classic JMT backend** does not get the operation, so chains on it run with speculation off (like ADR-067 D2
  item 3).

**r6: as built in M1** (`MpfAuthenticatedStateBackend.tryBeginCandidateOn`):

- **A closed parent opens no child.** The operation returns "not opened" (counted as `lock`) instead of failing:
  the engine discarding N just as the lane reaches N+1 is a normal race.
- **Durable layers are dropped.** A layer whose height and root are the committed tip, and every older one, is in
  the node store. Once N commits, its promoted child N+1 therefore parents N+2 at depth 1, so consecutive heights
  chain under the depth policy.
- **The layer list is published through a volatile reference** and read without the prepared commit's monitor,
  which staging holds across native batch writes, so a child holding a stamp never waits for its parent's staging.

### D3a. Lock order and resource release (new in r2; F4, C6)

The backend's `StampedLock` (`:38`) is taken for reading by every candidate (`:68`) and prepared commit, and for
writing by proof pruning (`pruneBefore`, `:174`). A chained child must never wait behind a queued writer while that
writer waits for the parent's stamp, and the parent's commit waits for the lane to drain. That cycle is a deadlock.
The rules are:

1. **The child never blocks.** It takes its read stamp with `tryReadLock`. If that fails, or a prune is pending (a
   flag the pruner sets before it requests the write lock), the child is not opened: speculation is skipped for this
   block and counted (`speculation.barrier{lock}`).
2. **Discard order.** Every discard closes the parent round first (`discardRound`, which releases the parent's
   stamp), then cancels and joins the lane, then closes the child. A pending pruner therefore always makes progress
   after a discard.
3. **Every path releases native resources.** Every discard, failure and shutdown path closes each `AppliedBlock` it
   owns, including the child's prepared commit, its stamp and its native `WriteBatch`. This is ADR-068's
   `closeAppliedAfterFailure` and `discardRoundAfterFailure` discipline, applied to the lane (I12).
4. **Shutdown.** `close()` stops the lane before the engine executor terminates, then closes any held speculative
   block.

**r6: lock behaviour on current JDKs.** On current JDKs `StampedLock.readLock` barges past a queued writer while
the lock is in read mode, so the deadlock above does not reproduce with a plain `readLock`. That behaviour is
unspecified, so rule 1 stays normative: `tryReadLock` plus the prune-pending counter. The counter also prevents
pruner starvation, which barging readers would otherwise cause. `tryReadLock` matters in the race where the parent
has closed and a prune holds the write lock.

**r6: the lane never closes a result** (`SpeculativeTask`). It deposits what the work produced and signals
completion, also once a discard has begun; the discarder closes the parent round, joins, closes the result, and
reports any close failure. So the child is always closed after the parent (rule 2), and no failure is swallowed.

### D4. The pipeline barrier: speculate only across a plain parent

Some of N's effects on N+1 are not in the MPF state, so a speculative N+1 could read stale data for them. The rule is
exact: **N is plain only if its commit changes nothing outside the MPF state that the next block's validation or
execution reads.** Concretely, N is plain when all of these hold:

1. **No effects or observation records.** N's system inputs staged no effect records and no observation records. Both
   are staged at commit (`ledger.stageFx`, `ledger.stageObservations`, `base:3239-3240`) and read by the next
   block's system-input kernel through `fxReader` and `observationReader` (`base:704-705`, `base:3402-3403`).
2. **No observation facts or results.** N carries no L1 observation, mandatory input or observation result, and
   nothing is ready for N+1. The observation journal moves these at commit (`blockCommitHook`, `base:3242`;
   `AppChainSubsystem.java:1251-1256`), and the prefix completeness rule depends on that. **(r4)** "Nothing is
   ready" is the #145 system-work probe (`AppChainSubsystem.java:1102-1110`, `AppLedgerRuntime.java:7467-7478`):
   it peeks the L1 journal with `consume = false` and checks generic results and due ticks, and signs or drains
   nothing (D2a). **(r6)** Observation ticks (`~obs/tick/v1`) carried in N are a barrier too: everything under
   `~l1/` and `~obs/` is.
3. **No governance or topic-registry message, and no pending handoff.** N carries no `~governance/*` message and no
   topic-registry command. A governed activation takes effect `max(1, activation-lag)` blocks later
   (`GovernedMembership.java:367`), so it can change the membership, the threshold and the consensus context at
   N+1. **(r4)** On a chain with the anchor handoff gate (ADR-059 D8b), no membership handoff is pending: the gate
   can finalize one at N's commit with no governance message in N (`GovernedMembership.java:267-279`), and the
   epoch starts `activation-lag` blocks later. All of these act through `governanceWrites` at commit
   (`base:3244`), which mutates the in-memory `MemberGroup` that every membership read for N+1 uses (D2c row 17).
4. **No authenticated snapshot session** is configured. Its writes go into the block batch (`base:3399-3406`), not
   into the candidate.
5. **No custom sequencer mode** at view 0.
6. **Outcome records: no condition (resolved in r4).** N+1's validation and execution read no `app_outcomes` row:
   the outcome kernel reads only MPF keys from the parent state (D2c row 24), which the chained candidate provides.
   `stageOutcomes` reads the durable index and pruned rows only while staging its own block (D2c row 25), and the
   child stages after N's batch is durable (D3). T1(b) still checks the persisted result.

A block that is not plain is not an error. The leader builds N+1 after N commits, as today, and the reason is
counted (D11). Payments and the ordered log are plain in the common case. Deposits, withdrawals and exits carry
observations or effects and serialize their own cycle. The barrier stays conservative (Q4, answered), and V1 reports
the barred rate on the gateway chain.

### D5. What a vote attests: unchanged, and stated

A prepare vote for `(h, view, ctx, blockHash, valueHash)` attests that the voter:

- has durably committed height `h − 1` with hash `prevHash`;
- has checked the proposal against that committed tip by every rule of `handleProposal` (`base:1838-2034`) or
  `handleRepropose` (`base:2100-2224`);
- has an execution of exactly these canonical block bytes, without the certificate, on exactly that committed state,
  and its root equals the header's;
- holds no conflicting lock (`base:2020-2033`).

A commit vote attests that the voter holds the round's prepared QC and has not timed out the round view (#144,
`base:2990-3004`, with the high-water mark at `base:3018-3020`).

Speculation changes only how the voter obtained the execution in the third point (D6c, I3).

### D6. Publication, and the members' pre-execution cache

**M2: publish at the parent's commit.** When N commits on the leader (`commitRound` → `finishHeight` →
`scheduleProposalAfterCommit`; on the merged engine `finishHeight`, `base:3260-3284`, schedules it after a live
commit, a certified catch-up block and a reconciled height alike), a held speculative N+1 goes through the
publication rechecks (D6d). The task's own gate (`proposeAfterCommit`, `base:1194-1207`) requires view 0, no open
round, a non-empty pool and leadership, and publication runs inside it.
If they pass:

1. the deferred pool removals are applied (D2a);
2. the unchanged tail of `doProposeTick` runs: publish the pending round (`base:1115`), persist the lock
   (`base:1118`), sign the prepare, and broadcast and persist the envelope (`base:1119-1128`).

If the rechecks fail, the speculative block is discarded and `doProposeTick` builds serially, as today. Members see a
normal proposal whose parent is their tip.

**M3: announce early, and pre-execute.** Under `block.speculation = full`, the leader runs every D6d check it can run
before N commits. If they all pass, it announces N+1 (D6a) as soon as the block is built. Announcing means writing
the publication record and sending the proposal envelope. The leader does not sign a prepare, take a vote lock or join
the round. At its own commit of N, it reruns D6d against the committed parent and then runs the M2 steps on the same
bytes.

A member handles an early proposal for `tip + 2` in this order:

1. **Hold it.** #155 holds it (`base:1871-1873`, at most 8, `base:108`) and replays it through `handleProposal` once
   N commits (`releaseNextHeightProposals`, `base:2898-2914`, called from `finishHeight`). Every vote check
   therefore runs, unchanged, against the committed parent.
2. **Pre-execute it.** The member pre-executes the block on the lane (D8) when all of these hold:
   - its own `block.speculation` is `full`;
   - it holds a pending round for N that it has executed;
   - the early block's `prevHash` equals that round's block hash;
   - its sender is `leaderFor(N+1, 0)`, seeded with that hash.

   The pre-execution runs on a candidate chained on the member's own prepared N (D3), under the D4 barrier applied to
   its own N. The result goes into the pre-execution cache (D6c), which holds at most one entry per height and two in
   total.
3. **Buffer early votes** (D6b).
4. **Use the cache.** When `handleProposal` or `handleRepropose` reaches execution (`base:2041`, `base:2232`), it
   may take the cached result under D6c. A root mismatch on a cached result discards the entry and re-executes
   serially before any verdict. That is ADR-067 D8's member rule applied to speculation, so speculation never
   causes a rejection (I4).

A member with speculation off, or on an older build with #155, behaves as it does today: it holds the proposal and
validates it after the commit.

### D6a. Once announced, those bytes or nothing (new in r2; F1, C1)

Today `doProposeTick` builds a fresh value whenever no round is open, and `broadcast.apply` signs and relays in one
call (`buildAndDiffuse`, `engine/AppLedgerRuntime.java:1691-1696`). The envelope is persisted only afterwards
(`:1053-1058`). With early announcement, a restart, a tick, a catch-up or a discard could otherwise lead the same
leader to send a second, different fresh proposal at `(N+1, 0)`. The rules are:

1. **The record is written before signing.** Before `buildAndDiffuse` signs and relays an announced block, the leader
   durably writes a **publication record** under `(N+1, view 0)` with the canonical block bytes (certificate empty)
   and its `prevHash`. After the relay it adds the returned envelope to the same record.
2. **The record is authoritative.** While a record for `(tip + 1, 0)` exists and its `prevHash` equals the committed
   tip hash, the only proposal the leader may make at `(tip + 1, 0)` is the recorded bytes. This applies on every path
   that can propose at that height and view:
   - the propose tick and the propose-on-commit path;
   - after catch-up of N;
   - after a restart;
   - after `block.speculation` changes, including to `off`;
   - after an ADR-068 re-proposal of N, which keeps N's block hash, so the record still names a valid child;
   - after a D7 discard of the in-memory speculation;
   - after an age-out under the skew bound.
3. **Re-sending.** To send the block again, the leader re-sends the stored envelope. Only when the stored envelope is
   missing (a crash between the write and the relay) or has expired (the engine's broadcast uses a TTL of
   `max(60, maxTtlSeconds / 6)` seconds, `AppLedgerRuntime.java:4570`) does it sign a new envelope over the
   **same** bytes. It never re-signs over different bytes.
4. **Executing the recorded bytes, and checking the root (r3).** If the in-memory speculation is gone, the leader
   executes the recorded bytes serially on the committed N. It compares the resulting root with the recorded
   header's **before it signs anything**. The block is deterministic, so the roots should be equal. On a mismatch, the
   leader:
   - signs nothing;
   - trips speculation to `off` and raises the divergence alert;
   - keeps the publication restriction, so rule 5 applies.
5. **Those bytes or nothing (r3: what "nothing" means).** If the recorded bytes fail a D6d recheck at publication (an
   age-out, an L1 or TTL change) or rule 4's root check, the leader proposes nothing at `(N+1, 0)`. "Nothing" means
   the leader **signs no prepare** for those bytes and sends no other fresh value at `(N+1, 0)`.
   - **If the other members finalize the bytes anyway** (they passed the members' own checks), the leader still tracks
     that round from their votes, or takes the certified block by catch-up, as any member does.
   - **Otherwise the view times out**, and view 1 proceeds under ADR-068: a fresh value if no prepared QC exists.

   This costs one view, which is why every check runs before the announcement.

   **No stall (r3).** An unpublishable record is **pending pacemaker work**. Once the announced messages expire before
   anyone prepares, the leader has no open round and no lock, and #145's idle followers might never start a timer.
   So, while such a record exists for `(tip + 1, 0)`:
   - the leader's tick treats the height as having work;
   - at the round deadline (`heightStartedAt` + `currentRoundTimeoutMs()`), the leader broadcasts its normal timeout
     for view 1 (`broadcastTimeout`, `:2027`), with whatever prepared evidence it holds (none, in this case);
   - followers then see a peer's timeout for a higher view, which is pending work under #145's rule, and join.
6. **When the record becomes void (r3: precisely).** The record is void only once a block N′ at height N, whose hash
   differs from the record's `prevHash`, is **durably committed** on this node. That happens when a fresh N′ finalized
   after a view change. Until N′ is durable, the record binds. No member can ever vote for the recorded bytes once N′
   is committed (D5: `prevHash` must equal the voter's tip), and ADR-068 I1 allows one block hash per height. Once the
   record is void:
   - leadership of `(N+1, 0)` is **recomputed with N′'s hash** as the seed (`leaderFor`, `:2522-2538`);
   - only if this node leads under N′ may it propose a fresh child of N′.

   This proposal has a different `prevHash`, so it lies outside I5.
7. **Cleanup.** The record is deleted when N+1 commits, or when it becomes void, together with that height's consensus
   records.
8. **Downgrade (r3).** A binary without this ADR ignores the record and could send a second fresh proposal with the
   same `prevHash`. The runbook therefore requires that no publication record is outstanding before a leader is
   downgraded:
   - `block.speculation=off` stops new announcements;
   - the operator waits until the record's height has committed or the record is void;
   - the node exposes the outstanding record in its status, and the offline store tool refuses the downgrade while
     one exists.

I5 states the guarantee, and T13 tests these failure paths:

- a crash between the record write and the relay;
- a recheck failure after the announcement;
- a root mismatch on re-execution;
- an expired, unpublishable record, which must still lead to a view change.

**r7: D6a on the M2 publication path, as built.** M2 announces nothing early, so the record is written at
publication, durably, after the round is published and before anything is written to the vote lock, signed or
relayed. The review added:

- **The record is also written in `shadow`** (reading accepted by Fable): it covers any publication of a
  speculative selection. A `shadow` node that trips before publishing writes none, which is intended (ruling).
- **A restart with the matching view-0 lock goes through the record.** A view-0 vote lock whose block hash is the
  record's block, and an echo of the leader's own recorded proposal, are routed to record recovery instead of the
  vote-lock re-gossip or the member's proposal path: the lock hash is verified, D6d and rule 4 run, and only then is
  the stored envelope (the record's, else the vote lock's with the same bytes) re-sent; otherwise rule 5 applies.
  The stored envelope is never relayed before the root check and the freshness checks pass, so a block that aged
  past half the backward-skew bound while the leader was down is never sent again.
- **A failing replay keeps the record and times out.** A non-fatal failure of the rule-4 replay keeps the record and
  counts as unpublishable (`execution`), so the rule-5 deadline check runs on every failed attempt.
- **Sharing the vote-lock batch (ruling).** Writing the record in the same synced batch as the vote lock is allowed
  in M2 and saves one fsync per leader block; it is deferred until V1 shows the cost.
- **Rule 8** is the store tool `appchain cutover downgrade-check --store <dir>` (exit 2 while a record is
  outstanding), the status field `sequencer.speculation.publicationRecords`, and a metric.

**r8: D6 and D6a in M3, as built** (`AppChainEngine.announceSpeculation`, `announcementRecheck`,
`takeAnnouncedExecution`, `adoptRecordedBlockCertificate`):

- **When the leader announces.** Under `full`, the lane's completion hands the built child to the engine thread.
  It is announced only while its parent's round is still open; otherwise the M2 publication at the parent's commit
  applies. `announcementRecheck` runs every D6d check that does not need the parent's commit, against the open
  parent round: parent hash and root, view-0 leadership seeded with the parent's hash, both gates, the height's
  context, the fresh-value limit, no ready system work, the clock bounds, the pool, the L1 reference and window,
  the operating profile and sender seqs. A check that fails announces nothing (`announceRefused{reason}`), and the
  child waits for the M2 path.
- **The TTL horizon.** At the announcement every message must be unexpired one round timeout ahead
  (`now + consensus.round-timeout-ms`). A block whose messages would expire before its parent is likely to commit is
  not announced, since a TTL failure after the announcement costs a view (rule 5).
- **Record, then send.** The record is written durably, and only then is the envelope signed and sent. The leader
  signs no prepare, takes no vote lock and opens no round. Its own echo of the early proposal is not held: the
  record publishes it.
- **At the parent's commit.** The record path publishes the lane's result without a second execution when the held
  speculation is the recorded block on the committed parent (same hash and root). Otherwise it replays the
  recorded bytes (rule 4).
- **The re-send (reading accepted, Fable ruling).** At publication the stored envelope is relayed again (rule 3), so
  a member that restarted, or lost its hold, still gets the block. This costs a second upload of the block from the
  proposer. M3 keeps it; V2 reports the proposer's uplink bytes per block.
- **Inputs on the record path (changed after review, Fable 1).** A recorded block is refused (rule 5) only when a
  mandatory L1 input is due at or below its own L1 reference, read without draining
  (`mandatoryObservationFacts(slot, false)`): the rule its members apply. Ready system work no longer refuses it.
  An input that becomes ready after the announcement goes into the next block, which the D4.2 barrier builds
  serially. Without this, every deposit-bearing L1 block on a payments chain would cost a view.
  `announcementRecheck` and the unannounced M2 publication keep `systemWorkPending()`, where a discard is free.
- **"Keeps tracking the round" (rule 5), read as certificate adoption.** A leader that signs nothing for its
  recorded block opens no round. If the other members finalize the bytes, the leader takes their certificate notice
  for its recorded block and commits it through the catch-up checks (`applyCertifiedBlock`: every check and a
  serial execution, I7). Catch-up remains the fallback.
- **Not taken (Codex 1).** At publication the announced block is not required to still be pooled. Pool membership
  is the leader's policy; members judge TTL and sender seqs, and the record path checks both.

### D6b. Buffer prepare votes for the next height (new in r2; F2)

`acceptCertifiedVote` rejects a vote unless it matches the open `pendingRound` (`:2751-2767`), and `handlePrepare`
drops it (`:2559-2563`). In M3, members that commit N vote for N+1 immediately. A node whose own commit of N, or
whose own publication of N+1, comes a moment later drops those votes, and the round then waits for re-sends.

Each node therefore keeps a **next-height prepare buffer**:

- **What is buffered.** At most one prepare vote per member for height `tip + 2` (or `tip + 1` while that round is not
  yet open), and only when the vote's block hash equals the block this node holds for that height: its own announced
  or speculative block on the leader, or its #155-held early proposal on a member.
- **What is not.** A vote for any other hash is not buffered.
- **Replay.** When the round for that height opens, the buffered votes go through the unchanged
  `acceptCertifiedVote`, including the signature check at the round view, and the buffer is cleared.
- **Clearing (r3).** Committing N is a height change, but it must not drop the N+1 prepares that this buffer exists
  for. At N's commit, entries are kept if their height is N+1, their parent is the newly committed N, and their block
  hash is the held child's. They stay until that child's round opens and they are replayed. Every other entry is
  cleared at a height change. All entries for a held block are cleared when that block is discarded or its record
  becomes void.

The buffer adds nothing a vote does not already carry.

**r8: as built** (`NextHeightPrepareBuffer`):

- **Mode.** The buffer runs in every mode (reading accepted). It changes no signed message: buffered votes are
  replayed through the unchanged checks.
- **Targets.** A member's targets are its #155-held proposals. The leader's are its announced block, and its record
  at the next height after a restart.
- **The held certificate notice.** One certificate notice for a held block is kept in two cases, and handled again
  later:
  - **at `tip + 2`:** the notice is handled again once the parent commits. With a threshold below the membership,
    the other members can finalize the child before this node commits the parent; its commit votes are then lost to
    this node.
  - **at `tip + 1` (review, Codex 3):** no round is open yet, because the released proposal is still queued. The
    notice is handled again once that round opens, after its buffered prepares.

  Either way the node commits without a view timeout.

### D6c. The cache is bound to the exact execution bytes, and validation stays (new in r2; C2)

`blockHash` covers the header, the proposer and the justification digest. The header's `messagesRoot` commits only
to the ordered message ids (`AppBlockCodec.java:22-29`, `messagesRoot`, `:90-111`). Early pre-execution runs before
`handleProposal`'s body, id and signature checks (`:1663-1677`). So the cache key binds the full input, not only the
hash:

- **The key** is `(parent blockHash, parent state root, blockHash, digest of the canonical certificate-free block
  bytes)`. The entry also keeps those bytes.
- **On reuse**, `handleProposal` or `handleRepropose` compares the stored bytes with the canonical certificate-free
  bytes of the block it is validating (`block.withCert(FinalityCert.empty())`, the bytes D2 of ADR-068 executes). Any
  difference is a cache miss.
- **No check is skipped.** Every validation step runs in its normal order: the profile, the size limits, the leader,
  `prevHash`, the messages root, the context, the view and justification, timestamps, the L1 reference and
  observations, each message's profile, TTL and member signature, result signers, sender seqs, the reserve floor and
  the lock. The cache replaces only the `applyBlock` call at `:1714` (and its counterpart in `handleRepropose`).
- **A failed check discards the entry.** A block that fails validation never reaches the cache, and its entry is
  discarded.

**r8: as built** (`PreExecution`, `maybePreExecute`, `takePreExecution`, `executeForVote`):

- **The key on use.** The entry's parent hash and root are compared with the committed tip, then its block hash,
  then the Blake2b-256 digest of the certificate-free bytes, then the bytes themselves. A difference is a miss. A
  cached root that differs from the header's is discarded, and the block executes serially before any verdict (I4).
  If the serial root then differs from the cached one, the lane diverged and speculation trips (D9).
- **Discards.** An entry is consumed on first use. It is discarded:
  - with its parent round, after that round (D3a);
  - at every height change, except a child of the committed block;
  - before any engine-thread execution (I6);
  - on a trip;
  - at shutdown;
  - on every outcome of judging its block except a live deferral (review, Codex 2). That covers a rejection, an
    exhausted deferral and a vote with a serial execution. The block counts as judged once it decodes at the open
    height in an envelope its proposer sent, so an entry never keeps its read stamp on an idle chain.
- **`shadow` members (D10).** A `shadow` member pre-executes as `full` does, and also executes serially at the normal
  point. It compares the root and the staged system-input writes, uses the serial result, and trips on a
  difference. The qualification phase pairs a `full` leader with `shadow` members.

### D6d. Publication rechecks against the committed parent (new in r2; C4)

Before the leader locks and signs a speculative or announced block, it reruns the fresh-value checks its members will
run, against the committed parent:

- `prevHash` equals the tip hash, and the base root equals the tip root;
- the node is in view 0 at N+1 and leads it with the real tip;
- `votingAllowed()` and `votingHealthy()` hold;
- the height-specific consensus context, `consensusContextProvider.apply(N+1)`, equals the block's;
- the timestamp is at least N's, the forward-skew bound holds (`:1651`), and the backward-skew bound holds with a
  margin where the chain has one (M4a line, `m4a:1289-1294`; Q2);
- every message is unexpired (the TTL rule, `:1663-1667`);
- the L1 reference is at least N's slot and in the local stable window, as `verifyProposalL1Ref` requires (`m4a:2617`),
  and its mandatory prefix is empty, per D4.2;
- the block is within the ADR-068 D11 fresh limit `P − R(n)` at N+1.

In M3, the checks that do not depend on N's commit run before the announcement. After the announcement, a failed
recheck means D6a rule 5: those bytes or nothing.

**r7: M2 as built, and the review's publication rules** (`AppChainEngine.publishSpeculation`,
`publicationRecheck`, `freshnessRecheck`, `proposeUnderPublicationRecord`):

- **"Its inputs still equal what a serial build would use" (reading accepted by Fable).** The committed tip is the
  child's parent (hash and base root), and the height's consensus context and fresh-value limit are the ones it was
  built with; no mandatory L1 prefix or observation result is ready (a serial build would include it); every
  message is still pooled, above its sender's committed floor, and, for an observation tick, still within the
  retention the serial sweep applies, judged under the pool monitor with the sweep's own monotonic-clock predicate.
  The leader's own choices, its timestamp and its L1 reference, are judged by the rechecks its members will run.
- **A closed gate stops the tick.** When the recheck finds `votingAllowed()` or `votingHealthy()` false, the child is
  discarded and the tick ends: it does not fall through to a serial build. Every publication path (fresh, speculative
  and recorded) checks both gates again after publishing the round and before it writes, locks or signs anything.
- **Freshness is checked again after any serial execution.** In `shadow`, and in record recovery after the rule-4
  replay, the time-sensitive part of D6d runs again immediately before publication: TTL, both clock bounds (the
  backward one at half the bound), and the readiness of mandatory and result inputs. On a failure an unpublished
  child is discarded and the height is built serially; an existing record falls under rule 5.
- **`shadow` releases the child before the serial execution.** The values compared are captured first, the state
  root and the canonical writes the system inputs stage at commit (effect, observation and outcome rows, staged into
  a scratch batch), and the child's result, with its read stamp, is closed before the serial candidate opens, so
  the serial execution never waits behind a pruner queued for the child's stamp.
- **Ownership until the hand-over.** The record is built and the deferred removals applied while the engine still
  owns the result; only then is it handed to the proposal tail, so a failure on the way closes it.

**r8:** on the record path the input check is the members' L1-prefix rule (D6a r8), not ready system work.

### D7. View changes, catch-up and restarts mid-pipeline

| Event | Speculative state |
|---|---|
| N's round is discarded (`installNewView` → `discardRound`, `:2507`, or any other `discardRound`) | The leader's speculative N+1 and the members' cache entries derived from N are discarded, in D3a's order. A speculation never outlives its parent's `AppliedBlock`. A publication record (D6a) survives. |
| The NewView carries N's prepared QC, and N is re-proposed with the same bytes (ADR-068 D3, `:1376-1445`) | N's block hash is unchanged. If a publication record exists, its bytes stay the only view-0 proposal for N+1 (D6a). Otherwise a new speculation may start on the re-executed N under D2, with D2b's explicit view 0. |
| The NewView carries no prepared QC, and a fresh N′ is proposed | The in-memory speculation is gone. Once N′ commits, a publication record for N's child is void (D6a rule 6). No honest member ever votes for its bytes. |
| A view change at N+1, after N commits | Normal rules. A re-proposal of a prepared N+1 carries the same bytes (ADR-068 D3). A member's cache entry, if still present, matches by D6c's key and **is consumed on first use**. A fresh value misses and executes serially. |
| A certified block arrives by catch-up (`onCertifiedBlocks`, `:758-785`) | Speculation and cache entries are discarded before `applyCertifiedBlock` (`:787`), which always executes serially (I7). A publication record survives and binds if N's hash matches. |
| N's commit fails (`reconcileAfterFailedCommit`, `:2934`) | Discarded in D3a's order. |
| Restart | Only the publication record survives (D6a, I5). The prepare buffer and the cache are in memory and empty after a restart. |
| The proposal was sent, got no quorum, and the view changed (`:894-900`) | The leader re-applies its proposed block serially, per ADR-067 D8's proposer rule. A differing root trips it to `off` (D9). |
| Shutdown | The lane stops before the engine executor, and everything held is closed (D3a rule 4). |

**ADR-068's identity guarantees are kept.** Pipelining never builds a second block for a value. It only builds the
child of a value whose bytes are fixed, and an announced child is itself fixed (D6a). The leader's re-proposal path
(`repropose`) is never speculative.

**The commit-after-timeout rule (#144, ADR-068 D10) is kept.** Speculation signs no timeout, prepare or commit.
`enterCommit`'s gate (`:2625`) and the durable timeout records and high-water mark (`:2647-2714`) are untouched.
Buffered votes (D6b) are replayed only into an open round, through the normal checks. A held early proposal does not
start or extend a view timer (#145).

### D8. One execution lane per node

At most one state-machine execution runs at a time on a node. It is one of:

- `applyBlock` on the engine thread;
- a speculative build;
- a member pre-execution.

Speculation runs on a dedicated lane thread (`app-chain-exec-<chain>`). Before any engine-thread execution (a
proposal, a re-proposal, catch-up, or a serial fallback), the engine cancels the lane's queued work and waits for any
running execution to finish, then discards it, in D3a's order.

A state machine's `apply` loops over the block itself (ADR-067 §1.1), so an execution cannot be interrupted
mid-block. The wait is therefore at most one block's execution, and it happens only off the happy path. Committing
(staging and writing a batch) does not take the lane. The ADR-067 executor pool is shared with the lane, as it is
with the engine thread today (§1.3).

### D9. State machines opt in

A machine is speculated only if it declares two things about its `apply`:

- it reads state only through the writer and context it is handed;
- it carries no instance state from one call to the next that a discarded execution could leave behind.

The flag is a separate default-`false` boolean method (Q7, answered). Like ADR-067's `parallelExecution()`, it is not
part of `capabilityManifest()`. The ordered log and the payments ledger opt in first. Composites and execution-backed
machines stay serial (ADR-067 D15).

**r6:** M1 opts in the ordered log only. The payments ledger opts in during M2, gated on T1 passing on the payments
ledger and an audit that its `apply` leaves no instance state behind after a discard.

A leader trips to `off` when its speculative block is rejected (no quorum, then a view change) and its serial
re-application gives another root, as in ADR-067 D8. Any node in `shadow` mode trips to `off` when it sees a mismatch.

### D10. Settings and rollout

`block.speculation` is a node-local setting, read at start. It is not part of the consensus profile, the genesis or
the capability manifest.

| Value | Behaviour |
|---|---|
| `off` (default through M4, Q3) | Today's engine. A publication record left from an earlier run still binds (D6a). |
| `shadow` | Speculates as `full` would, and also executes serially at the normal point. It always uses the serial result, compares the two, counts divergence, and trips to `off` on a mismatch. It does not announce early. |
| `leader` | M2: speculative build, published at the parent's commit. |
| `full` | M3: `leader`, plus early announcement, member pre-execution and the vote buffer. |

**r6: the catalog lists exactly what the build runs:** `off` in M1; `off`, `shadow` and `leader` in M2; `full` added
in M3. The runtime parses all four values and applies the refusals below; a value the build does not run is refused
at start.

**Start-time refusals.** The node refuses to start:

- with any value other than `off` when `block.propose-on-commit` is off;
- with `full` when the chain's consensus profile sets `block-time.max-backward-skew-ms` above 0 (Q2, answered). The
  setting exists only on the M4a line and #155's lineage (`AppChainConsensusProfile.java:72`, minimum 1,000 ms at
  `:76`).

**No versioning or genesis change.** No consensus context, header, certificate or wire format changes, and the
ADR-068 M3 cutover marker is untouched.

**Existing chains.**

- The chain must already have completed the ADR-068 M3 cutover and run past its target `T`. Until then
  `votingAllowed()` keeps speculation off.
- Values are then changed by rolling restart, using today's stop and start.
- Nodes with different values interoperate, because each signs exactly what it would sign with `off`.
- Turning speculation off is always safe; a remaining publication record keeps binding until its height commits
  (D6a).

**Requirements for `full`:**

- every member runs a build with #155's hold; otherwise early proposals go through the older 500 ms deferral
  (`deferProposal`, `:2545-2557`);
- for M3's first release, every chain keeps at least one member on `leader` (a serial verifier), with an alert on any
  root mismatch it sees (Q6, answered).

**Rolling back** to a build without this ADR ignores the publication record, so such a leader could send a second
fresh value with the same `prevHash`. D6a rule 8 therefore refuses a leader's downgrade while a record is
outstanding. If that rule is bypassed, members' vote locks still keep it safe, and it costs at most a view (§11).

**r8: as built.**

- `full` runs. It is refused at start on a chain with a backward-skew bound (Q2), and a `full` node warns at start
  that its chain needs a serial member.
- A `leader` member raises the serial-verifier alert, logged at ERROR and counted in `serialVerifierAlerts`, on any
  state-root mismatch in a proposal, a re-proposal or a catch-up block.
- Every node counts `rootMismatches`.

### D11. Observability

Engine status and metrics carry these counters (r9: `.barrier{fast-commit}` counts the D2 start barrier):

- `speculation.built`, `.announced`, `.published`, `.discarded{reason}`, `.barrier{reason}` (including `lock`),
  `.cache.hit`, `.cache.miss`, `.divergence`, `.votes.buffered`, `.votes.replayed` and `.lane.waitMs`;
- per block: the speculative build's start and end, the announcement and publication times, whether the member's
  execution was a cache hit, and the member's validation time and execution time recorded separately.

The last pair splits P into the part M3 can move before the commit (execution) and the part it cannot (validation),
for V1 and V2.

## 6. Compatibility

- **Wire.** No new topic or message format. In M3 a proposal, and the prepare votes for it, can arrive before its
  parent commits. Members on any build hold or defer the proposal; older members drop early votes, as they do
  today.
- **Formats.** The block header, `blockHash`, `valueHash`, state root, finality certificate (schemes 0 and 1), votes,
  QCs, NewView and repropose are unchanged. `BLOCK_VERSION` stays 3, and the consensus context protocol stays 3.
- **Storage.** One new meta record: the leader's publication record for `(h, 0)` (D6a). It is deleted when `h`
  commits, together with that height's consensus records.
- **API.** Additive only: the backend operation of D3 (core-internal) and the opt-in boolean of D9 on
  `AppStateMachine`, default `false`. No REST, SDK, console or sink change.
- **Proofs, anchors, receipts, effects, outcome records and exits** read committed blocks only (`onBlockFinalized`,
  `AppLedgerRuntime.java:5855-5893`; ADR-068 §5.2), and do not change.
- **Derived indexes** (`appchain-indexers`) read committed blocks only and never advance beyond authoritative state.

## 7. Invariants

- **I1 Votes attest committed parents.** No prepare, commit or timeout is signed for height `h` unless the signer's
  durable tip is `h − 1` with hash `prevHash` (for votes), and every check of D5 has passed against that tip.
  (D5, D6, D6b)
- **I2 Consensus is unchanged.** With any `block.speculation` value, every message a node signs and sends has the
  format and meaning it has with `off`. The only observable difference is that, in M3, a proposal and its prepare
  votes can arrive before the parent commits. (D1, D10)
- **I3 Exact reuse.** A speculative result is used for a vote or a proposal only when all of these hold:
  - the parent block hash and the parent state root equal the committed tip's;
  - its canonical certificate-free block bytes equal the block's;
  - the parent passed the D4 barrier;
  - the machine opted in (D9).

  Its root, staged mutations, system-input results, outcome records and batch bytes then equal those of a serial
  execution of the same bytes on the committed parent. (D3, D4, D6c)
- **I4 Speculation never rejects.** A cache miss, or a root mismatch on a cached result, falls back to a serial
  execution on the committed parent before any verdict. (D6, ADR-067 D8)
- **I5 No two fresh proposals with the same `prevHash` (reworded in r3).** A leader never sends two different fresh
  blocks at `(h, 0)` that have the same `prevHash`. Once it has announced or published one, every later send at
  `(h, 0)` with that `prevHash` carries the identical block bytes, and a re-signed envelope only wraps those bytes.
  This holds across ticks, catch-up, restarts, setting changes, ADR-068 re-proposals of the parent, discards,
  age-outs and a root mismatch on re-execution.

  A fresh child of a different committed parent N′ (D6a rule 6) has another `prevHash`, so it falls outside I5.
  (D6a)
- **I6 One execution lane.** At most one state-machine execution runs at a time on a node. (D8)
- **I7 Catch-up and replay are serial.** `applyCertifiedBlock` never uses a speculative result, and certified history
  replays to identical roots on any node, with any setting. (D7)
- **I8 Nothing durable from speculation.** Speculation writes no store record, vote lock, timeout or prepared value.
  The only exception is the publication record, which holds block bytes and an envelope but no vote. (D2, D6a)
- **I9 ADR-068 and #144 hold.** ADR-068 I1–I8, the commit-after-timeout gate and its high-water mark hold with any
  setting. A speculation never outlives its parent's round. (D7)
- **I10 Funds and downstream data.** No state root, anchor datum, validator, MPF proof, receipt, effect, outcome or
  exit path changes. Funds are never locked by this change, and the trustless exit keeps working. (§6)
- **I11 No side effects before publication** (new in r2; r3: the scan is genuinely read-only). A speculative build
  calls no pool operation that removes or sweeps messages; it does not call `drainCandidates`, `sweepExpired` or
  `remove`. A speculative build that is discarded leaves the pool, the observation queues, the observation journal
  and the result runtime exactly as concurrent ingress and finalization alone would have left them. (D2a)
- **I12 No deadlock and no leak** (new in r2). A speculation never waits on a backend lock, and every discard,
  failure and shutdown path releases every stamp and closes every `AppliedBlock` and native batch it owns. A pending
  prune completes after any discard. (D3a)

## 8. Rollout and versioning

1. **Order.** M1, then M2 (`leader`, after `shadow` on the cluster), then M3 (`full`, after `shadow` evidence).
2. **Defaults.** The default stays `off` through M4 (Q3, answered). Changing it afterwards is a separate decision that
   needs V1 and V2 evidence.
3. **Existing chains.** On an existing chain:
   1. run the ADR-068 M3 stop-all cutover;
   2. let the chain run past `T`;
   3. run `shadow` on all nodes for at least one WAN run;
   4. switch to `leader` by rolling restart;
   5. switch to `full` once every member has #155, keeping one `leader` member per chain for M3's first release.
4. **New chains** start with ADR-068 applied, and can enable a value from the start.

## 9. Verification

### 9.1 Tests

Execution parity is checked against an independent reference: a serial execution of the same bytes, committed on a
fresh store. It is never checked against values derived from the speculative path.

- **T1 Chained-candidate parity (strengthened in r2, C7).** Over random and recorded payment and ordered-log pairs
  (N, N+1), **commit both paths**: chained (N+1 opened on N's prepared commit, then N and N+1 committed) and serial
  (N committed, then N+1 opened and committed). Compare:
  - the persisted state roots, the MPF node sets and the block records;
  - the persisted receipts, effect records, observation records and outcome records (M4a line);
  - not only the prepared roots.

  The pairs include one that reads and writes the same key in N and N+1. Repeat with N's prepared commit closed in
  the middle of the child's reads (D3).

  The two retention mechanisms are tested separately (r3):

  - **(a) Proof pruning.** The child's prepared commit holds an MPF read stamp. A prune of the proof history is queued
    while it is held, the test asserts that the prune does not run while the stamp is held and completes after the
    child is committed or discarded, and the chained and serial stores agree on every retained root afterwards.
  - **(b) Outcome indexes (M4a line).** The same outcome lookup key is repeated across N, N+1 and later blocks, and the
    sequence crosses that key's timestamp-based expiry. The test compares the persisted index lookups and deletions on
    the chained and the serial path. This exercises `ledger.stageOutcomes`' first-record and expiry behaviour
    (`m4a:2149`).
- **T2 Barrier.** One case per D4 condition. Each condition stops the build, the build then happens after the commit,
  and the counter names the reason. A plain block speculates.
- **T3 Leader M2.** Three engines over the in-memory network of `AppChainEngineCommitAfterTimeoutTest` (#144). The
  speculative N+1 is published at N's commit, and members (with speculation `off`) prepare it on a fresh execution.
  The leader's commit vote for N is not delayed by the build: its timing is asserted against a build stub that
  sleeps.
- **T4 Discards and locks (extended in r2, F4).** Each of these cases discards the speculation:
  - a view change at N with a prepared QC (an ADR-068 re-proposal);
  - a view change without one (a fresh N′);
  - catch-up of a certified N;
  - a failed commit of N;
  - a leader restart;
  - a **queued writer**: a prune that requests the write lock while a parent and a child are open;
  - catch-up arriving while the lane is executing;
  - **shutdown** while the lane is executing.

  In every case: the speculation is discarded in D3a's order, **the prune completes after the discard**, every native
  batch is closed (an instrumented `WriteBatch` factory counts open batches), nothing is signed for a child of a block
  that did not commit, and all nodes agree on height, hash and root.
- **T5 Votes.** A stub transport records every signed message. Under `leader` and `full`, no prepare or commit for `h`
  is signed before the signer's durable tip is `h − 1` (I1). The #144 cases still produce no commit: an empty timeout,
  then a late QC.
- **T6 Lane.** A proposal that arrives while a speculative build runs waits for the lane and is decided correctly. Two
  executions never overlap (instrumented). The wait is bounded by one block's execution.
- **T7 Members M3 (extended in r2, F2).** An early proposal is held, pre-executed, and used as a cache hit after the
  parent commits, and the resulting vote equals a fresh-execution vote. Each of these is checked:
  - A cache root mismatch (fault injected) re-executes serially, still votes correctly, and does not reject.
  - An early proposal from a non-leader, or with a `prevHash` that is not the pending round's hash, is not
    pre-executed.
  - **Early prepare votes** for the held block arrive before the node's own round opens: they are buffered (one per
    member), replayed when it opens, and complete the QC without re-sends.
  - Votes for another hash are not buffered.
  - A second vote from the same member replaces nothing.
  - **(r3)** The prepares for N+1 that arrive before N's commit on this node **survive** that commit, which is a
    height change. They are replayed when N+1's round opens. Entries for any other parent or hash are cleared at the
    commit.
- **T8 Restart and I5.** The leader announces N+1, restarts before N commits, and after N commits re-sends the stored
  envelope: identical bytes, and no new signature unless the envelope expired. With the record deleted (a rollback
  simulation), members' locks prevent two prepares in that view.
- **T9 Shadow and trips.** Injected divergence trips `shadow` to `off`. A rejected speculative leader block trips the
  leader (D9). The required `leader` member raises the mismatch alert (D10).
- **T10 Time rules.** Under the M4a line's backward-skew bound (1,000 ms) with `leader`:
  - a speculative block whose parent commits after half the bound is discarded, and a serial block is proposed
    instead; voters do not reject it;
  - `full` refuses to start on that chain;
  - the forward-skew and parent-timestamp rules pass for speculative blocks.
- **T11 Size and membership.** A speculative N+1 respects `P − R(n)` at N+1. A block carrying a governed membership
  change with activation lag 1 is not speculated across (D4.3). **(r7)** On the cluster the test asserts the barrier
  (`parent-governance` or `governance`, summed over the nodes) rather than speculation around it: the blocks there
  are too large for a second build (reading accepted by Fable).
- **T12 Cluster** (AGENTS.md). On a real multi-node devnet cluster, with each setting:
  - identical height, root, profile, genesis and capability-manifest digest;
  - finality certificates and proof retrieval;
  - catch-up after a restart;
  - anchor advance;
  - a forced view change mid-pipeline;
  - and, for `full`, a member restarted while it holds a pre-executed block.
- **T13 Announcement failures (new in r2, F1, C1).**
  1. **A crash after the record and before the relay.** On restart the leader signs one envelope over the recorded
     bytes and never builds another fresh value at `(N+1, 0)`. A test transport asserts that no second distinct block
     is ever signed at that height and view. This includes after `block.speculation` is set to `off`, after catch-up
     of N, and after an ADR-068 re-proposal of N.
  2. **A recheck failure after the announcement.** An L1 or TTL recheck fails, or the block ages out at the skew
     margin. The leader proposes nothing at `(N+1, 0)`, the view times out, and view 1 finalizes a block.
  3. **A void record.** A fresh N′ commits durably. Only then is the record void, and only the node that leads
     `(N+1, 0)` under N′'s hash proposes a child of N′. Before N′ is durable (it is prepared but not committed), the
     record still binds.
  4. **(r3) Root mismatch on re-execution.** A fault is injected so that serial re-execution of the recorded bytes
     gives another root. The leader signs nothing, trips to `off`, keeps the restriction, and the view changes.
  5. **(r3) An expired, unpublishable record.** The announced messages expire before anyone prepares. The leader
     holds no round and no lock, and every follower is idle under #145. The leader's tick treats the record as
     pending work and broadcasts its view-1 timeout at the deadline, and the chain finalizes at view 1.
  6. **(r3) "Nothing" still finalizes.** The other members prepare the recorded bytes, but the leader's recheck
     fails. The leader signs no prepare, and the block finalizes from the other members' votes. The leader commits it
     from their votes or by catch-up.
  7. **(r3) Downgrade refused.** While a publication record is outstanding, the store tool refuses the downgrade, and
     node status reports the record.
- **T14 Child header (new in r2, C3).** N is re-proposed in view 1 and commits. The child built during that round
  carries view 0 and an empty justification, and passes ordinary fresh-proposal validation on a member with
  speculation `off`.
- **T15 Cache binding (new in r2, C2).** An early block whose bytes differ from the later proposal's, with the same
  `blockHash` construction inputs except message bodies or signatures, is a cache miss. A block that fails a member
  signature check is rejected by the normal validation even though its pre-execution succeeded.
- **T16 Pool untouched (new in r3).** Concurrent ingress, block finalization and repeated speculative builds that are
  discarded run against a pool instrumented to record every mutation and its caller. No mutation comes from the
  speculative path, including no `sweepExpired`. The pool's final contents equal those of a run without speculation
  under the same ingress and finalization (I11).

**M3 exit gate (new in r2, C8).** T5 is re-run at M3 with four extra cases:

1. an actual cache hit;
2. a closed cutover gate (`votingAllowed()` false, nothing signed);
3. a recovered block whose origin view and round view differ;
4. after a restart, a late QC: `enterCommit` still honours the durable timeout high-water mark for the round view.

### 9.2 WAN measurement plan against run 6

The setup is run 6's cluster layout and harness:

- `wan-vmprop3`, `wan-vmprop5`, the gateway chain with deposits and effects, and the ordered log, with fresh seed
  salts;
- VM-only ingress;
- `threads=8` (3 nodes), 5/4 (5 nodes);
- `block.propose-on-commit=true` with `block.min-interval-ms=250`;
- 90 s step-up until finalized falls below 90% of offered or the drain exceeds 30 s, then 300 s sustained;
- JFR on `c` and `d` during the sustained step;
- the run-6 measurement rules (finalized/s from the proposer's commits inside the window, and the drain rule).

| | Phases | What is compared | Pass |
|---|---|---|---|
| **V1** | `off` (control, same run), then `shadow`, `leader`, and `offb` (bracket) | last good step; sustained finalized/s at 1,140 / 960 and at the new knee; p50 and p95; 429s; the cycle breakdown (B, P split into validation and execution, R, and the overlap); engine and lane CPU; lane wait; the barred rate by reason on the gateway chain | zero divergence in `shadow`; for `leader`, last good step ≥ ×1.25 against **both** `off` and `offb` (Q3); all audits `FINAL`; parity at every restart |
| **V2** | `leader` (control), then `full` | as V1, plus the cache hit rate, the vote-buffer hits, and the member's reusable-execution share of P | cache hit rate ≥ 90% of plain blocks; the gain over `leader` reported (no fixed threshold) |
| **V3** | `full` at the knee | the remaining serial part per block: the cycle minus max(B, P) | trigger for revisiting (a) |

**V3 trigger.** Option (a) is revisited if, at the V3 knee, the median of (cycle − max(B, P)) is **25% or more of the
median cycle**. That is the share that only chained votes could remove (§1.3).

Each phase also runs the ordered log at 3,000–6,000/s. Run 6's figures are the baseline: 2,300–2,650/s, in full
5,000-message blocks every 1.8–2.1 s. Gains are reported against run 6 and against the same run's control, because
state size drifts across phases (run-6 problem 2).

## 10. Milestones

- **M1 Chained candidate, input derivation and exactness harness.**
  - **Entry:** this ADR accepted. Merged to `main`: #144, #145, #148, ADR-068 M1–M3 (#154, #159, #163), #155 and the
    M4a line (#130). D2c's re-derivation of D2's inputs and D4's barrier on the merged engine is done and added to
    this ADR as a revision.
  - **Scope:** D3 and D3a in the MPF backend; the D9 opt-in flag; the D4 barrier predicate as a pure function; D2a's
    read-only selection and observation peek; the serial reference harness for T1.
  - **Exit:** T1, T2, T16; `verifyArtifactInventory`; v3 goldens unchanged.
- **M2 Leader speculation.**
  - **Entry:** M1.
  - **Scope:** D2, D2b, D6 (M2 publication), D6d, D7, D8; D10 (`off`, `shadow`, `leader`); D11.
  - **Carried over from M1 (r6):** the payments ledger opts in (D9), gated on T1 on the payments ledger and an audit
    that `apply` leaves no instance state after a discard; the speculative selection runs on the engine thread and
    only execution goes on the lane.
  - **Exit:** T3–T6, T9–T11, T14; `integrationTest`; T12 with `shadow` and `leader`; V1 run and reported.
- **M3 Early announcement and member pre-execution.**
  - **Entry:** M2, and V1 showed zero divergence in `shadow`.
  - **Scope:** D6 (M3), D6a, D6b, D6c, `full`, and the `leader`-member alert.
  - **Exit:** T7, T8, T13, T15; the M3 exit gate (T5 re-run with its four cases); T12 with `full`; V2 run and
    reported.
- **M4 Qualification and docs.**
  - **Entry:** M3.
  - **Scope:**
    - the consensus guide (§4.1 cadence and a new speculation section);
    - the user guide: the settings, and that `block.min-interval-ms` defaults to `block.interval-ms`, so gains need a
      low explicit value;
    - the cluster release-QA ids (`appchain-cluster`, `appchain-extensions`), each run once with `leader` and once
      with `full`;
    - the showcase script and distribution contracts;
    - the smoke-release ZIP gate.
  - **Exit:** all of the above green. The default stays `off`.

## 11. Risks

- **A correlated speculative bug (M3).** If the leader's and the members' speculative executions agree on a root that
  serial execution would not produce, a quorum certifies it. A node that replays serially (I7) then rejects the
  certified block, and joining nodes halt. Mitigations:
  - I3, D6c and T1;
  - `shadow` as M3's gate;
  - M3 behind its own setting;
  - one `leader` member per chain, with its alert, for M3's first release (D10);
  - M2 keeps every member serial.
- **Barrier rate.** On chains with frequent effects, observations, governance or outcome records, few blocks are
  plain, and the gain shrinks. D11 counts it, and V1 reports it for the gateway chain.
- **CPU contention.** Run 6 co-locates the quorum on one VM, so overlapping puts the leader's build and the members'
  prepare on the same host at the same time. The model in §1.3 assumes idle cores. The host's idle capacity was last
  measured in run 4 (6–12% user CPU of 32 vCPUs); V1 records it again.
- **Backward-skew chains.** The bound exists only on the M4a line and #155's lineage (D10). A speculative block is
  stamped at the start of its build, so under `leader` a parent that commits late makes it age out at half the bound
  (Q2). `full` refuses to start on such chains.
- **min-interval.** With the default (equal to `block.interval-ms`), much of the overlap is lost (D2). Operators must
  set a low value.
- **Rotating sequencer.** The next leader may be another member, which can build N+1 only after its own prepare of N,
  so only R is overlapped. The run-6 chains use a fixed proposer.
- **An announcement that cannot be published** costs one view (D6a rule 5). D6d moves every check it can before the
  announcement, and V2 counts these events.
- **Restart and rollback.** D6a rule 8 refuses a leader's downgrade while a publication record is outstanding. A
  bypassed refusal can cost one view (D10). It is never a safety issue, because of the vote locks.
- **Engine size.** `AppChainEngine.java` is 3,763 lines on the stack. Speculation adds state that every path in D7's
  table must discard; T4 enumerates those paths.
- **Hold eviction.** #155 holds 8 proposals and evicts the oldest first. In M3 a faulty member can push the leader's
  early proposal out. The member then validates the leader's proposal after the commit, from its re-gossip (liveness
  only).

## 12. Alternatives considered

- **(a) Chained votes.** Rejected for now. It needs a new vote meaning, a new commit rule (proved against ADR-036,
  ADR-068 D3 and #144), a header or vote format change, and protocol 4 with a stop-all cutover, for a modelled
  ×1.1–1.2 over (d) M3. It is revisited on the V3 trigger.
- **(b) Streamed body.** Deferred, on demand (Q8, answered). It needs a wire change for the lowest ceiling, and it is
  the right tool only if single-block latency becomes the goal.
- **(c) Decoupled ordering and execution.** Rejected. It redefines block identity, every proof subject, and the
  timing of receipts, anchors and effects, and it allows divergence after finality.
- **Speculation at depth 2 or more.** Rejected for now (D2, Q5). D3's API keeps it possible.
- **Members pre-execute, but the leader does not speculate.** Rejected: the members' execution of N+1 starts only
  after the leader has built it.
- **Layered effect and observation readers in place of the barrier.** Deferred (Q4). Exactness is harder to show, and
  V1 measures the barred rate first.
- **The leader builds on the engine thread.** Rejected: the leader's commit vote is in all but 2 of 7,715 run-6
  certificates (D2).
- **A blocking read lock for the child.** Rejected in r2 (D3a): it can deadlock behind a queued prune.
- **Re-sign a fresh envelope on every re-send.** Rejected in r2 (D6a): it risks sending different bytes. Re-sending
  stores and reuses the envelope, and a new envelope may only carry the same bytes.
- **Carry a speculation across N's view change when N is re-proposed with the same bytes.** Rejected for simplicity
  (D7). A publication record already carries an announced child across.
- **A rule that each quorum includes a serial verifier.** Rejected (Q6, answered): the protocol cannot enforce it.
  The first-release operating rule of D10 is used instead.

## 13. Pinned references

- **R1 HotStuff.** M. Yin, D. Malkhi, M. K. Reiter, G. Golan Gueta, I. Abraham, "HotStuff: BFT Consensus in the Lens
  of Blockchain", arXiv:1803.05069v6, 23 Jul 2019 (a shorter version appeared at PODC 2019). Title, authors and
  version were fetched from the arXiv abstract page on 2026-12-10. **Nothing is quoted from it.** Its Chained
  HotStuff section and commit rule are **unverified**, because the PDF could not be read here. Option (a) is
  described from the general idea, not from a quoted section.
- **R2 Monad.** "Asynchronous Execution", `docs.monad.xyz/monad-arch/consensus/asynchronous-execution`, fetched
  2026-12-10 (the page shows no date). Quoted:
  - "moving execution out of the hot path of consensus into a separate, slightly-lagged swim lane";
  - "block proposals don't include the merkle root of the state trie";
  - proposals carry the merkle root from "`D` blocks ago";
  - "`D` is a systemwide parameter (currently set in testnet and mainnet to `3`)".
- **R3 Aptos pipeline (Zaptos).** Z. Xiang, Z. Li, B. Arun, T. Zhang, A. Spiegelman, "Zaptos: Towards Optimal
  Blockchain Latency", arXiv:2501.10612v1, 18 Jan 2025. The HTML version (`arxiv.org/html/2501.10612v1`) was
  downloaded on 2026-12-10, and these phrases were matched verbatim in its text:
  - §1.1 "Technical overview": "Once a block advances to the next stage, the subsequent block can begin the current
    stage."
  - §4.1 "Optimistic Execution": "by optimistically running the execution stage".
  - §4.5 "Discussion", paragraph "Unhappy Path": "the computed block state becomes obsolete".

  Aptos's own documentation of decoupled execution was not fetched and is **unverified**.

## 14. Questions (answered in r2 by Fable)

- **Q1 Start time and min-interval.** Honour `block.min-interval-ms`. Document that it defaults to
  `block.interval-ms`, so gains need a low explicit value (D2, M4).
- **Q2 Backward-skew chains.** Under `leader`, discard the speculative block at half the skew bound. Under `full`,
  refuse to start on chains whose bound is above 0 (D6d, D10, T10).
- **Q3 Default and pass threshold.** The default stays `off` through M4. V1 passes at ×1.25 against both `off` and
  `offb` (§8, §9.2).
- **Q4 Barrier scope.** Keep the conservative barrier, and measure the barred rate on the gateway chain, with its
  deposits and effects (D4, V1).
- **Q5 Depth.** Depth 1, with D3's `beginCandidateOn` written so that longer parent chains stay possible (D2, D3).
- **Q6 A serial verifier per quorum.** No per-quorum rule. For M3's first release, require one serial (`leader`)
  member per chain, with an alert on root mismatch (D10).
- **Q7 Opt-in.** A separate boolean (D9).
- **Q8 Option (b).** On demand (§12).

## 15. Related findings (out of scope)

- **(r8: fixed in M3)** The hold now keeps a `tip + 2` proposal only from `leaderFor(h, view, block.prevHash)`, and
  while a round is open only on that round's block. Custom sequencer modes at view 0 are held as before. That
  leaves hold occupancy under a custom mode open (Codex 4, not taken): it is liveness only, it needs a faulty member,
  and custom modes are barred from speculation (D4.5).
- **#155's hold does not check leadership.** It keeps a `tip + 2` proposal when the envelope sender equals the block's
  proposer (`poc:1493`), without checking that the proposer leads that height, and evicts the oldest of 8. A member
  can therefore evict another member's held proposal (liveness only). D6 adds the leader check for pre-execution,
  and the hold itself could adopt it.
- **Today's prepare votes can also race their proposal.** A vote that arrives before its proposal is dropped
  (`:2751-2767`), even without pipelining. D6b's buffer covers the next height only.
- **The ordered log's 8 s first gap after a restart** (run-6 problem 3) is unrelated to pipelining.

## Revision history

- **r1 (2026-12-10):** initial proposal.
- **r2 (2026-12-10; answers the r1 review, Fable F1–F5 and Codex C1–C9, Fable deciding):** option (d) kept; IDs
  stable, new IDs added.
  - **F1 + C1, equivocation** → new D6a. A durable publication record is written before `buildAndDiffuse` signs and
    relays. It is authoritative across ticks, catch-up, restarts, setting changes, ADR-068 re-proposals, discards and
    age-outs, and is void only when another block commits at the parent height. The stored envelope is re-sent, and a
    new signature may only cover the same bytes. "Those bytes or nothing." Every check runs before the announcement.
    I5 tightened; T13 added (both failure paths, plus the void case); §3.4, D2 item 8, D7, D10, §11 and §12 updated.
  - **F2, early prepares dropped** → new D6b: a next-height prepare buffer (one vote per member, own held block hash
    only), replayed when the round opens. T7 extended; §15 notes the existing race.
  - **F3 + C5, pool mutation** → new D2a: a read-only scan that excludes N's messages before the limits; removals
    deferred to publication; peek instead of `drainInjectable`; the result provider is never called. New I11.
  - **F4 + C6, lock order** → new D3a: `tryReadLock`, skip on contention or a pending prune, close the parent round
    before joining the lane, and close every `AppliedBlock` and batch on every path. New I12; T4 adds a queued
    writer, catch-up and shutdown, and asserts that the prune completes.
  - **F5, inputs on the merged engine** → new D2c, now an M1 entry task. D2's table gains rows for the L1 reference,
    `ledger.stageOutcomes` and `validateForBlock`'s `parentTimestamp`; D4 gains item 6.
  - **C2, cache key** → new D6c: entries bound to the canonical certificate-free bytes and compared on reuse; all
    validation kept. I3 and D5 updated; T15 added.
  - **C3, child view** → new D2b: view 0 and an empty justification passed explicitly. T14 added.
  - **C4, publication rechecks** → new D6d: both clock bounds, TTL, L1 reference and prefix, height context and the
    D11 reserve rerun against the committed parent; after an announcement, D6a applies.
  - **C7, T1** → T1 commits both paths, repeats a key across N and N+1, crosses a retention boundary, and compares
    persisted receipts, effects, observations, outcomes and roots.
  - **C8, M3 exit gate** → T5 re-run at M3 with a cache hit, a closed cutover gate, a recovered block with differing
    origin and round views, and a late QC after a restart against the high-water mark.
  - **C9, phrasing** → ×1.7 is called modelled everywhere. §1.2 and D11 split P into validation and reusable
    execution, measured in V1 and V2.
  - **Rulings Q1–Q8** recorded in §14 and applied in D2, D3, D4, D6d, D9, D10, §8, §9.2 and §12. V3 gains a numeric
    trigger for revisiting (a). §1.3 states that the gains of ADR-067 and ADR-069 are not additive.
  - **Factual fixes:**
    - prerequisites now list #144, #145, #146, #148 and the M4a line, and line numbers are stated to hold only at the
      cited commits (now three, including `m4a`);
    - the phase shares are recomputed by `console/adr069-phase-shares.py` (committed to the evidence directory with
      its output) and distinguished from the README's `f_stm`;
    - the §1.3 ranges are restated from that script;
    - D7 row 4: a cache entry is consumed on first use;
    - R3's quotes are verified verbatim against the HTML, with section numbers; R1 quotes nothing;
    - the skew bound's lineage is noted in D6d, D10, T10 and §11.
- **r3 (2026-12-10; answers the r2 review: Fable, ready for PR, with clarifications; Codex):** both reviewers
  accepted D6a rule 6.
  - **Fable 1** → D6a rule 5: "nothing" means the leader signs no prepare; if the other members finalize the bytes,
    the leader tracks the round or takes the certificate by catch-up. T13.6.
  - **Fable 2** → I5 reworded as "no two fresh proposals with the same `prevHash`"; a child of N′ is visibly outside
    it.
  - **Codex 3** → D6a rule 6: void only once N′ is durably committed, with leadership recomputed using N′'s hash;
    T13.3.
  - **Codex 4** → D6a rule 4: compare the re-executed root with the recorded header before signing; on a mismatch,
    trip to `off` and keep the restriction (T13.4). New rule 8: the runbook drains outstanding publication records
    before a leader is downgraded, and the store tool refuses the downgrade while one exists (T13.7).
  - **Codex 5** → D6a rule 5: an unpublishable record is pending pacemaker work, and the leader broadcasts its normal
    timeout at the deadline (T13.5).
  - **Codex 6** → D6b: the commit of N keeps the entries for the newly committed parent's held child until its round
    opens; T7 extended.
  - **Codex 7** → D2a and I11: `drainCandidates` calls `sweepExpired()`, so the speculative scan is a new read-only
    pool snapshot; new T16 (no pool mutation under concurrent ingress and finalization); M1 exit.
  - **Codex 8** → T1 splits retention into (a) proof pruning held off by the child's read stamp and (b) outcome-index
    lookups, deletions and expiry across a repeated key.
- **r4 (2026-12-10; D2c, M1's entry task):** D2's inputs and D4's barrier re-derived on the merged engine,
  `feat/adr-069-base` at `fef9960ec` (the ADR-068 stack with #155, #145 and the M4a line merged in). IDs stable.
  - **Evidence base:** the merged engine added, cited as `base:<line>`.
  - **D2:** the input table re-cited on the merged engine. New rows: the two reads of the tip-timestamp metadata
    (the proposer's forward-skew self-check and `validateForBlock`), the floor-breaking governance filter, and the
    outcome row resolved.
  - **D2c:** the result added: 32 inputs, each marked fixed once N's bytes are known or able to change between N
    prepared and N committed, and every commit write paired with its readers.
  - **D4.2:** "nothing is ready" is the read-only #145 system-work probe.
  - **D4.3:** extended to a pending membership handoff on a handoff-gated chain (ADR-059 D8b), which can change the
    membership at N+1 with no governance message in N.
  - **D4.6:** resolved: outcome records need neither an overlay nor a barrier condition.
  - **D6:** publication hooks into `finishHeight`, which on the merged engine schedules propose-on-commit after a live
    commit, a catch-up block and a reconciled height.
- **r5 (2026-12-10; answers the review of r4 and of `fef9960ec`, Fable deciding):** IDs stable.
  - **D2a:** the speculative scan leaves `~governance/*` messages out; a pending one stops speculation and N+1 is
    built serially. The list of pool mutations is re-cited and gains the finalized-message drop and the floor filter.
    The scan is a separate path, because `selectMessages` is also #145's follower judgement.
  - **D2c row 21:** reclassified: the pending approvals change at every commit (approval-window expiry rewrites
    `gov_pending`), and the row is not reached because governance messages are out of the scan.
  - **D2:** the floor-filter cell no longer contradicts itself; items 3–4, "When it starts" and the speculative
    block re-cited on the base branch.
  - **D5, D6:** re-cited on the base branch; the D6 `poc:` citations are gone.
  - **Evidence base:** `base:` stays `fef9960ec`; D3, D3a and D6a–D7 still cite `17eae9ed1`.
- **r6 (2026-12-10; M1 as built on `feat/adr-069-m1`, and its review: Fable approved, Codex items):** IDs stable.
  - **D2a:** governance stays in the scan window and bars when the serial selection would keep it; expired messages
    are skipped, not collected; N's commit-time floor purge is applied read-only before the limits (Codex 1); an
    empty selection means no speculation; refusals log at DEBUG on the speculative path; the selection runs on the
    engine thread in M2.
  - **D3:** a closed parent opens no child; durable ancestor layers are dropped, so a promoted child parents the
    next height at depth 1 (Codex 2); the layer list is a volatile publication read without the staging monitor
    (Codex 3).
  - **D3a:** current JDKs let `readLock` barge past a queued writer, so the deadlock does not reproduce; this is
    unspecified, and `tryReadLock` plus the prune-pending counter stay normative and prevent pruner starvation. The
    lane deposits its result and the discarder closes it after the parent round, reporting failures (Codex 4).
  - **D4.2:** observation ticks in N are named as a barrier.
  - **D9, M2:** the payments ledger opts in during M2, gated on T1 on the payments ledger and an apply audit.
  - **D10:** the catalog lists exactly the values the build runs (`off` in M1; `shadow` and `leader` in M2; `full` in
    M3).
- **r7 (2026-12-10; M2 as built on `feat/adr-069-m2`, and its review: Fable approved with rulings, Codex items):**
  IDs stable.
  - **Readings accepted:** "inputs still equal" is the parent, its root and the height's context, with the leader's
    timestamp and L1 reference judged by the members' rechecks (D6d); the D6a record is also written in `shadow`
    (D6a); T11 asserts the barrier on the cluster.
  - **Rulings:** writing the record in the vote lock's batch is allowed in M2 but deferred until V1 measures the
    fsync; no record after a `shadow` trip is intended.
  - **D6a (Codex 1, 5):** a matching view-0 lock and the leader's own echo go through record recovery, and the
    stored envelope is relayed only after the root check and the freshness checks; a failing replay keeps the
    record and runs the rule-5 deadline.
  - **D6d (Codex 2, 3, 4, 6, 7):** `shadow` closes the child before the serial candidate opens and compares the
    root and the canonical staged system-input writes; a closed gate stops the tick, and every publication path
    checks the gates before it locks or signs; the freshness checks repeat after any serial execution; a tick is
    rechecked with the serial sweep's monotonic predicate.
- **r8 (2026-12-10; M3 as built on `feat/adr-069-m3`, and its review: Fable found no safety issue and triaged
  Codex):** IDs stable.
  - **D6, D6a:** the announcement point, the pre-announcement checks and the TTL horizon of one round timeout. The
    lane's result is published from the record path. Rule 5's "keeps tracking" is read as certificate adoption.
  - **D6a, Fable 1 (changed):** on the record path a recorded block is refused only for a mandatory L1 input due at
    or below its own L1 reference, not for ready system work.
  - **Readings and rulings:**
    - keep the re-send at publication in M3, and have V2 report the proposer's uplink bytes per block;
    - the buffer and the hold check run in every mode (accepted).
  - **D6b:** the held certificate notice at `tip + 2`, and at `tip + 1` until the round opens (Codex 3).
  - **D6c:** the entry ends on every outcome but a live deferral (Codex 2). A `shadow` member pre-executes and
    compares.
  - **D10:** `full` runs, and a `leader` member raises the serial-verifier alert.
  - **§15:** the hold checks leadership.
  - **Not taken:**
    - Codex 1 (pool check at publication): pool membership is leader policy, and members judge TTL and sender seqs.
    - Codex 4 (custom-sequencer hold occupancy): liveness only, a faulty member, and custom modes are barred from
      speculation.
  - **T12 (Codex 5):** the member restart now really holds a pre-execution.
- **r9 (2026-12-11; WAN run 7: `leader` slowed a low-latency cluster, Fable's option (b)):** IDs stable. D2 gains the
  `fast-commit` start barrier: the leader speculates only when the commit round-trip exceeds the lane build time
  (D11 counts it). Documented operating rule: keep `off` on low-latency clusters.
- **r10 (2026-12-11; WAN run 7 measured, decision withdrawn):** IDs stable; no decision text changed. Status set to
  Withdrawn; implementation PRs #175, #176 and #177 closed. New "Outcome" section near the top: run 7's
  measurements (`leader` never beat `off`, on the VM, with a laptop member outside the quorum, or with the WAN
  round trip inside every quorum), zero divergence and a passed shadow qualification, why it did not pay off (a
  lane about 2× slower than serial, early selection, no round trip to hide below about 2× the build time) and what
  a revisit would need. ADR-070 and the other run-7 fixes stand without it. `geo-rot-leader` is pending.
