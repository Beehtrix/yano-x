# Future ideas: app-chain performance and architecture

- **Status:** Backlog (2026-12-11). Not a decision record.
- **Scope:** app-chain throughput, latency and state growth after WAN run 7, the withdrawal of ADR-069 and compact
  block proposals (ADR-070).

This is a backlog of ideas we want to plan and revisit later. Nothing here is decided. Each item needs its own ADR,
reviewed and accepted, before any work starts. Every number is labelled **measured** (with where and when) or
**estimated**. Measured numbers hold only for the build, hardware and load they were taken on.

## 1. Where we stand

### 1.1 WAN run 6 (measured, 2026-12-10, propose-on-commit)

Source: `yano-x-drill-evidence/m4a/wan-cluster/run6/README.md`. Payments chains, VM-only ingress, 90 s step-up, then
300 s sustained. "Highest step passed" is the last step that finalized at least 90% of the offered load.

| Chain | Highest step passed, finalized/s | Sustained, finalized/s |
|---|---|---|
| Payments, 3 nodes | about 1,300–1,400 (1,300.8 `off`, 1,358.5 `on`, 1,393.8 `on250`) | 1,134–1,139 at 1,140 offered |
| Payments, 5 nodes | about 1,000–1,100 (990.5 `off`, 1,121.2 `on`, 1,029.5 `on250`) | 945–957 at 960 offered |
| Ordered log, 3 nodes | about 2,600–3,000 (2,999/s for 30 s and 2,644/s for 90 s with `off`; 2,300–2,650/s in full 5,000-message blocks with `on`) | — |

Also measured in run 6:

- **Block cycle** ([ADR-069 §1.2](069-pipelined-block-execution.md#12-what-wan-run-6-measured), height 3,597, 1,918 payments): build 876 ms, prepare quorum 846 ms, commit residual
  189 ms. Each engine thread is idle about 40% of the time, waiting for the other side.
- **Engine-thread profile** (JFR on `c` and `d`, `on250` sustained step): MPF and trie work is 38–48% of the engine
  thread's block-path samples. Signature verification is about 17% on the 3-node proposer, mostly at admission.
- **Correctness:** 5,640,857 accepted payments audited, all `FINAL`; one height and root on every node.

**Caveat.** In these runs the whole certificate quorum runs on one VM (the laptop node signed 1 of 849 certificates in
one step and none elsewhere). Network round trips inside the quorum are local, and members share cores. Results on
separately hosted members will differ.

### 1.2 Since run 6 (pull requests)

| PR | Change | Result |
|---|---|---|
| #168 | Each signature is verified once per node | Leader apply engine CPU −10–15% (measured: single JVM, M4 Max, 2,000-message blocks) |
| #169, #170 | Block-STM executor, experimental and off by default | −7–10% wall per payment at 8 threads; no gain at 4 or fewer (measured: 16-core laptop, MPF store) |
| #172 | MPF node cache across blocks | CPU −14–17%; wall −19–30% at 1M accounts (measured: 16-core laptop) |
| #171 | [ADR-069](069-pipelined-block-execution.md), pipelined execution | **Withdrawn** (ADR-069 r10). Modelled ×1.7–2.0; measured in run 7, it lost (below) |
| #184 | ADR-070, compact block proposals | **Done**; the only proposal format. 1,000/s against 400/s for full proposals, with 30–40× less leader egress (measured, run 7, a WAN member about 0.4 s away in every quorum) |

**ADR-069 is withdrawn (measured, WAN run 7).** `leader` speculation lost to `off` in every layout: on the VM,
1,305/s against 1,395/s; with a WAN member in every quorum, 400/s against 900/s, with both a fixed and a rotating
leader. Correctness held: 0 divergence. The earlier estimate of 2,500–3,000 payments/s after ADR-069 is withdrawn
with it.

### 1.3 WAN run 7 baseline (measured, 2026-12-11)

- **Reference node:** a 2 GB heap and the default 256 MiB node cache.
- **Aged chain:** 3 VM nodes, 6–8M payments already on the chain. In 30-minute soaks, 600/s and 800/s are solid;
  1,000/s holds but at the edge (p95 up to 1.43 s).
- **Fresh chain:** about 1,400/s.

## 2. Top priorities after run 7

### 2.1 Bounded live state

- **Problem.** Per-payment records stay in live MPF state forever. Disk use is about 6.2 KB per payment
  per node (measured unpruned: proof pruning off, every block and trie version kept). A target use case of 250M
  payments a month is about 96/s on average and about 3B payments a year (estimated), so live state cannot grow
  with history.
- **Shape.** Retention or archiving: keep balances in state, and move payment history to a separate archive or
  indexer.
- **Done: [ADR-071](071-bounded-live-state.md)** (design #186): current state stays in the MPF, history is proven
  from blocks. Implemented in #194 (M0), #195 (M1), #196 (M1b), #199 (M2), #200 (M3a), #202 (M3b), #205 (M4a),
  #209 (M4b), #206 (M5), #215 (M6) and #211 (store-format check).

### 2.2 MPF cost per update

- **Problem.** A JFR on a member during big blocks shows state-root computation at 27% of engine time (Blake2b 19%)
  and state reads at 10% (measured). Per-message cost rises with block size under overload: 0.25 ms in steady
  small blocks against 0.7–0.9 ms in blocks of 3,000–4,000 messages (measured). The leader's build and the
  members' execution are serial, so throughput is roughly 1 / (2 × per-message execution cost) (estimated).
- **Plan.** Cut the per-update cost (see also 3.2), and test on a large pre-filled state of hundreds of millions of
  entries.

### 2.3 Multi-chain horizontal scaling

For peaks beyond about 800/s per chain: spread load across several chains instead of growing one.

### 2.4 Sticky view

Keep the view-change leader across heights. **Done: [ADR-073](073-sticky-view-for-fixed-leader-selection.md)**
(design #198), implemented in #201 (M0), #203 (M1a), #204 (M1b) and #207 (M2).

## 3. Frontier ideas, in order of value

1. **Separate data spreading from ordering.** Members share and certify batches of messages, and the leader orders
   only their digests (in the style of Narwhal or Quorum Store). This is the largest structural gain, and it removes
   the leader-bandwidth limit.
2. **A cheaper state commitment.** Fewer hashes per block, or a flatter store designed for merkleization.
3. **Lower consensus latency,** by chaining or pipelining votes. This is ADR-069's option (a); with ADR-069
   withdrawn, it needs its own trigger.

Each of these needs its own ADR. Run 7 showed full-body proposals limiting a quorum with a remote member (fixed by
ADR-070), and MPF work as the largest engine cost (2.2).

### 3.1 Separate data spreading from ordering

- **Problem.** The leader builds the block and sends its full body to every member, so its outbound traffic grows with
  block size times member count. In run 6 the leader signed all but 2 of 7,715 certificates (measured,
  [ADR-069 §1.2](069-pipelined-block-execution.md#12-what-wan-run-6-measured)). The ordered log, which does little execution, settles into full 5,000-message blocks every 1.8–2.1 s
  (measured, run 6). That points at a limit outside execution. The leader's bandwidth has **not been measured**
  directly; with compact proposals (ADR-070) leader egress fell 30–40× (measured, run 7).
- **Shape.** Each member groups the messages it admits into batches and spreads them to its peers. Peers store a
  batch and sign its digest; a quorum of signatures certifies that the batch is available. The leader orders
  certified batch digests only. Members fetch any batch they lack from its signers, then execute as today.
- **What it touches.**
  - Wire: new batch, batch-signature and batch-fetch messages; ADR-060 gossip may be replaced or reused.
  - Block format: the body becomes a list of batch references, so a new `BLOCK_VERSION` and messages-root meaning.
  - Versioning: activation height and a stop-all cutover, as in ADR-068.
  - Proofs: message-inclusion proofs go through the batch digest. State proofs are unchanged if the state root is.
  - Anchors: unchanged if the header still commits to the same state root.
  - Admission: duplicates across batches, TTLs, per-sender order (app-layer/008.1.1), back-pressure and 429s.
- **Main risks.** The largest consensus change of the three. A missing batch can stall a height. Batch authors gain
  influence over inclusion and order. At low load, the extra round adds latency. It must compose with
  propose-on-commit and ADR-070.
- **What would justify starting it.** Later runs record leader egress bytes per second and the proposal transfer
  time (proposal sent to proposal received) per block. Start if, at the knee after ADR-070, leader egress is near
  link capacity or transfer is a large share of the cycle. The ADR fixes the exact threshold.
- **Step taken first, done (2026-12-11, #184): compact proposals, ADR-070.** Run 7 (measured, on the VM) showed
  full-body proposals sharing the consensus priority lane with votes, and a chain that did not recover after
  overload. Two smaller steps come first. A separate vote lane keeps votes, timeouts and NewView ahead of proposals.
  Compact proposals (ADR-070) put message IDs in the proposal; members fetch any missing bodies, check each against
  its ID, and vote only with every body present. That covers most of what certified batches would give:
  - proposals become small;
  - the ingress gossip already spreads the data;
  - the BFT quorum certificate already shows that a quorum held every body.

  The batch-digest design (Aptos Quorum Store style) is deferred. Revisit it only if, after ADR-070:
  - body misses or fetch latency are a large share of the cycle;
  - or the leader's work receiving and checking gossip becomes the limit;
  - or parallel proposers are needed.

  Cardano's CIP-164 (Linear Leios: endorser blocks referencing transactions, committee votes on availability) is the
  closest public analogue.

  Result (measured, run 7, a WAN member about 0.4 s away in every quorum): 1,000/s against 400/s for full
  proposals, with 30–40× less leader egress. Compact proposals are now the only proposal format.

### 3.2 A cheaper state commitment

- **Problem.** State commitment is the largest single cost on the engine thread.
  - MPF and trie work is 38–48% of engine-thread block-path samples (measured, run 6 JFR). That includes reads,
    node encoding and hashing.
  - Of apply, node hashing was 34%, store reads 30% and node CBOR 22% (measured, laptop block-burst probe, before
    the write overlay; ADR-067 §1.2).
  - The MPF is 16-ary over RocksDB. A payment loads about 47 trie nodes (measured, #172) and writes about 26–28
    after the write overlay (measured, #142).
  - State-root computation is 27% of member engine time (Blake2b 19%) in big blocks (measured, member JFR; 2.2).
- **Shape.** Options for the ADR to compare:
  - hash less per block: cache child hashes, and hash each changed node once per block;
  - a flatter store designed for merkleization: values in a flat key-value layout, with a compact authenticated
    index over them;
  - a different tree arity or node encoding.
- **What it touches.**
  - State encoding and the commitment profile: a new, versioned profile, and so a new chain identity
    (`commitment-profile, format-fingerprint, genesis-id`).
  - Proofs: every proof subject, `ProofVerifier`, the SDKs and the on-chain proof validators used with anchors.
  - Anchors: the datum's root meaning, if the root changes.
  - Snapshots, restore, retained-root checks and pruning.
  - Migration: retained chains keep their profile; a new profile needs a new chain or a defined re-commit.
- **Main risks.** On-chain proof verification cost and compatibility. Crash recovery of a new store. The gain may
  shrink once #172 is in.
- **What would justify starting it.** Start if, after #172, hashing plus node encoding is still about 30% or more of
  engine CPU at the knee (estimated threshold). The member JFR in 2.2 puts state-root computation alone at 27%
  (measured).

### 3.3 Lower consensus latency: chained votes

- **Problem.** The three phases of a block run back to back. In run 6 the commit residual is 0.141–0.158 of the
  sustained block interval (measured, [ADR-069 §1.2](069-pipelined-block-execution.md#12-what-wan-run-6-measured)). ADR-069 option (d), which overlapped build with prepare and
  commit, is withdrawn (measured slower in run 7).
- **Shape.** [ADR-069 §3.1](069-pipelined-block-execution.md#31-a-chained-hotstuff-style-votes-on-an-uncertified-parent), option (a): HotStuff-style chained votes. A vote for N+1 also vouches for N, and N
  commits from certificates on its descendants.
- **What it touches.** What a vote attests; a justify field in the header (`BLOCK_VERSION` 4) or a new vote format;
  consensus-context protocol 4; a stop-all cutover; ADR-036 view change; ADR-068 D3; the #144 gate.
- **Main risks.** A new commit rule that needs a new safety argument. A view change invalidates every uncertified
  descendant. The highest complexity of ADR-069's options.
- **Gain.** ×2.12–2.44 over today (modelled, [ADR-069 §1.3](069-pipelined-block-execution.md#13-modelled-ceilings-estimates-not-measurements)). ADR-069's modelled gains did not hold in run 7, so treat
  this as unproven.
- **What would justify starting it.** Its own ADR sets the trigger; [ADR-069](069-pipelined-block-execution.md)'s V3 went with the withdrawal. A starting
  point: the median of (cycle − max(build, prepare)) is 25% or more of the median cycle.

## 4. Smaller follow-ups already identified

| Item | Note |
|---|---|
| RocksDB tuning | A separate PR, measured with the #172 node cache in front: bloom filter with `optimizeFiltersForHits`, a bounded off-heap block cache, pinned L0 index and filter blocks |
| Node-cache budget | One budget shared across the chains of a node, instead of one per chain (#172) |
| Members verify gossiped signatures early | Verify a gossiped message's signature before its block arrives. Needs a hook on gossip receive. #168 measured +1–2.6 µs per message on a member that never saw the messages |
| Proposer admission signatures | The calling thread still verifies its own share of the batch. In run 6, before #168, admission verification was 0.11–0.15 of the proposer's engine block-path samples |
| ADR-069 | Withdrawn (r10, #171); M2, M3 and M4 will not be built. See 1.2 |
| Block-STM M4 qualification | On WAN: `shadow` on every member for 1M payments with zero mismatches, then `on` with serial voters (ADR-067 §9) |
| #155 next-height hold | Does not check that the sender leads that height; a faulty member can evict the leader's held proposal. Liveness only |
| Open gap issues | #153 finalized-block notification skipped after a crash; #156 governance approval lost on restart after a retried block write; #157 peer connection does not recover after a stalled first attempt; #158 L1-observation bookkeeping under deep rollback or a full journal; #160 per-height consensus records never deleted; #161 cutover plan size with many members; #162 first block after idle costs view changes; #164 ADR-068 resync follow-ups; #165 fixed sequencer mode, later-view leaders do not propose; #166 restart-race test flakes; #152 a prepared value can stall when state depends on the block's view, proposer or justification. All open on 2026-12-13. ADR-068 M0–M3 (#154, #159, #163, #167) are merged into `integ/payments-final` |
| 82 s stall | WAN run 5: no block for 82 s after the 400/s step, serial (`threads=0`), large 3-node state. Not yet explained |
| Simulation harness | Deterministic simulation of consensus and recovery scenarios (view changes, restarts, partitions) |
| CCL re-pin | Re-pin to the cardano-client-lib release before any Yano X release |

## 5. Measurement plan

Run 7 is done (1.2, 1.3); run 8 is dropped. Run 7 used run 6's layout and harness: `wan-vmprop3`, `wan-vmprop5`
and the ordered log, fresh seed salts, VM-only ingress, 90 s step-up, then 300 s sustained, the run-6 measurement
rules and JFR on `c` and `d`. Each run has an `off` control at its start and an `offb` bracket at its end, because
state size drifts across phases (run 6, problem 2). Gains are reported against run 6 and against the same run's
`off` and `offb`.

| Run | Build | Phases | Records, in addition to run 6 |
|---|---|---|---|
| 7 | #168, #172, #169/#170 | `off` (cache and signature fix in, executor off), executor `shadow`, executor `on`, `offb` | CPU-time sampling (`jdk.CPUTimeSample`); node-cache hit rate; hashing, read and encoding shares; leader egress bytes; proposal transfer time |
| 8 | Run 7 plus ADR-069 M2 | Dropped: ADR-069 is withdrawn | — |

Next: a run on a large pre-filled state of hundreds of millions of entries (2.2). Re-rank sections 2 and 3 by what
limits the cycle at the knee.
