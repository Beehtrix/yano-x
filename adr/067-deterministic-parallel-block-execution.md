# ADR-067 — Deterministic parallel execution of app-chain blocks

- **Status:** Accepted (2026-12-13, r9) by the maintainer; ships experimental, `mode` off by default. r2 answers the first design review; r3 folds in the second round; r4
  applies Fable's rulings on the third (Fable: accepted). r7 records M2 and M3 as shipped (PR #169, #170:
  experimental, `mode` off by default) in "As shipped (r7)" notes; the decisions above each note are kept as
  written. See the revision history.
- **Prerequisite:** the MPF write-path overlay (`MpfCandidate` buffers a block's writes in a sorted map and flushes
  them once, in key order, at `stateRoot()` and `prepare()`), as designed in the block-burst latency note §3. This
  ADR treats it as milestone M1.
- **Builds on:** ADR-025 (authenticated state backends and candidates), app-layer/031 and 031.1 (`TransitionKernel`,
  `TransitionPlan`), ADR-066 D7 (the plan-form payments kernel), app-layer/008.1.1 (own-message order), ADR-060
  (app-message gossip throughput, PR #114).
- **Upstream dependency:** the parallel flush (D14) uses the batch update in cardano-client-lib's MPF trie
  (`MpfTrie.applyBatch`, cardano-client-lib PR #764, merged 2026-12-08). Yano X takes it from cardano-client-lib
  `0.8.0-pre9-SNAPSHOT`, the Yano host's version; the re-pin to a release is tracked in `future-ideas.md`.
- **Evidence base:** Yano X branch `perf/wallet-signature-verify` at `50aae9b34` (PR #139, the top of the current
  stack). Every Yano X path and line below was read at that commit. Measurements are from the block-burst note
  (`BlockBurstProbe`, a QA probe that is not on this branch) and from the WAN cluster.
- **Numbering note:** core Yano uses 060–065 (065 in draft PR yano#268). Yano X uses 057–061, 065 and 066. 067 is
  unused in both repositories, in every open pull request and in every remote branch.
- **Risk:** high. It changes how every member computes the state root of a block. It changes no consensus format.

**Notation.** D1–D16 are decisions (D5, D10 and D12 were withdrawn in r2 and keep their numbers), I1–I8 invariants,
M1–M4 milestones, Q3, Q5 and Q6 open questions (Q1, Q2, Q4 and Q7 are closed), and F*, P*, W* are audit items.
Cite them elsewhere as 067-D4, 067-I1 and so on. Code paths are abbreviated: `engine/` is
`framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `api/` is
`framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`, `payments/` is
`ledgers/asset-payments/ledger/src/main/java/org/yanoproject/x/assetpayments/ledger/`, `walletauth/` is
`capabilities/cardano-wallet-auth/src/main/java/org/yanoproject/x/walletauth/`, and `assets/` is
`capabilities/asset-gateway-contracts/src/main/java/org/yanoproject/x/assets/contracts/`.

## 1. Context

### 1.1 Block execution is serial, and the machine owns the loop

`AppStateMachine.apply` is called **once per block**, not once per message (`api/AppStateMachine.java:32-35`,
`:253`). The machine iterates the block's messages itself. The payments ledger does so in `applyMessages`
(`payments/AssetPaymentsStateMachine.java:544-583`). The framework therefore cannot split a block into messages on
its own: it does not know where one message's work ends, which writes belong to which message, or which outputs a
message produced. A parallel executor needs the machine's help (D2).

The same serial path runs on the proposer (`engine/AppChainEngine.java:870`), on every member that votes on a
proposal (`:1350`) and on catch-up (`:719`). All three call `applyBlock` (`:2233-2294`), which opens one candidate
(`:2242`), runs the system-input pipeline and the machine on the engine thread (`:2249`), and prepares the commit
(`:2255`). A member cannot vote before it has re-executed the block, so execution sits on the consensus critical
path twice per block: once on the proposer and once on the members.

### 1.2 Measurements

On the WAN cluster payments top out at about 400/s while the host is about 88% idle. The block-burst probe (laptop,
2 GB heap, `tp load`-shaped Owner transfers, values in ms per payment) gives:

| Block | Admission | Apply | Member | Proposer |
|---|---|---|---|---|
| 250 | 0.20 | 0.60 | 0.70 | 0.90 |
| 5,000 | 0.19 | 0.58 | 0.66 | 0.85 |

Cost is flat in block size. Of apply, MPF trie work is about 95%: node hashing 34%, RocksDB reads 30%, node CBOR 22%,
other MPF 8%; state-machine logic is about 6%. About 0.37 ms of the 0.58 ms is the write path and about 0.17 ms is
reads. Each payment makes 7 writes (5 puts, 2 marker deletes) to 4.4–4.75 distinct keys, and 17 reads.

Hardware: the laptop is an M4 Max with 16 cores. `benchmark-vm` has 32 vCPUs and hosts three nodes, so a node has
about 10 cores. 88% idle on 32 vCPUs is about four busy vCPUs for three nodes: each node's engine thread, plus
gossip, consensus and RocksDB work.

### 1.3 What already runs in parallel

- Envelope signatures of a block, from 64 envelopes on, on the common pool (`engine/AppChainEngine.java:2307-2331`).
- The payments ledger's wallet and session signatures. Collecting the checks is stateful and serial: the engine
  thread decodes the intents and reads each session intent's grant from block-start state
  (`payments/AssetPaymentsStateMachine.java:593-626`, grant read at `:615`). Only the verification is parallel and
  pure (`walletauth/WalletSignatureBatch.java:67-86`); its verdicts are bound for the ordered loop through a
  `ScopedValue` (`walletauth/internal/WalletEd25519.java:20`, `:72-74`).

The parallel parts are pure verdicts over bytes that cannot change the block's result, and neither touches state; a
check collected from a grant the block later replaces is simply verified again by the ordered rules.

### 1.4 What the overlay changes, and what it leaves

The overlay (M1) makes the MPF root a single flush of the block's final key set, which was measured to give the same
root as the incremental candidate in 9 of 9 blocks, with 32–37% fewer trie nodes written. Its estimate is apply
≈ 0.25 ms per payment: a serial flush of ≈ 0.19 ms and ≈ 0.06 ms of reads and logic. After M1 the largest serial
part is **the flush** (D14), then the proposer's **admission** (D9.1), then **per-message execution** (D2–D4).

### 1.5 The framework already has a decide-then-commit shape

`TransitionKernel` decides a command into a `TransitionPlan` (mutations, consumptions, receipts, effects, events and
outcome records) without writing (`api/transition/TransitionPlan.java:24-31`). ADR-066 D7 gave the payments ledger
such a kernel, and the standalone driver already runs every intent through it: it decides against a read-only view
(`payments/AssetPaymentsStateMachine.java:1411-1416`), merges the writes through a staged store (`:1440-1452`), and
emits the receipts only after the merge (`:1463`). That is the shape an optimistic executor needs.

## 2. Goals and non-goals

### 2.1 Goals

1. Use the node's idle cores for the deterministic parts of block work: the root flush, the proposer's admission,
   base-state reads and, if measurement justifies it, per-message execution.
2. A result equal to serial execution in block order, byte for byte (I1). The serial path stays the specification:
   every committed history replays serially (I2).
3. No change to the block, envelope or signing format, state encoding, commitment profile, consensus profile,
   capability manifest or genesis (I3).
4. Executor opt-in per state machine, default serial; node-local switches; a serial fallback.
5. The payments ledger as the first machine to opt in.

### 2.2 Non-goals

- Overlapping the execution of block N+1 with the consensus of block N (the block-burst note defers "execution
  overlap" to a later ADR).
- Parallel cascades in a `declarative-composite`, and execution-backed machines (ADR-058) (D15).
- Changing `block.max-messages` or any consensus-profile value.

## 3. What "equal to serial" means

For one block and one base state, the parallel path must produce exactly what the serial path produces, or fail and
let the serial path decide (D7). Compared outputs:

1. The state root and every key/value of the post-block state.
2. Outcome records: their bytes, ordinals and order (`api/outcomes/OutcomeBuffer.java:45-52`), and the `~ox/` leaf.
3. Effect records: their bytes, ordinals and order (`engine/FxKernel.java:399-441`), the effects root, the expiry
   buckets and the open and expired counts (`:266-270`).
4. Observation emissions and their ordinals (`engine/ObservationKernel.java:362`).
5. The block's verdict: applied, or deterministically invalid, which makes a proposal invalid
   (`engine/AppChainEngine.java:1350-1357`) and a local proposal impossible; a local failure is not a verdict (D7).
6. Everything staged with the block: `FxKernel.Result`, `ObservationKernel.Result`, `OutcomeKernel.Result`, and the
   authenticated-snapshot plan (`engine/AuthenticatedSnapshotRuntime.java:667-709`).
7. Node-local, off-consensus outputs, which must also match so operators see the same numbers: the payments
   diagnostics counters (`payments/LedgerDiagnostics.java`) and the WARN lines for dropped transitions.
8. For proposal selection (D9.1): the selected message list, its order, and the pool removals.

## 4. Options for per-message execution

### 4.1 (a) Declared access sets with conflict-free grouping

Each message declares the keys it reads and writes before execution; the executor groups non-conflicting messages
into waves and runs each wave in parallel.

- An under-declared set silently breaks equality with serial execution. Either the framework trusts the declaration
  (unsafe), or it enforces it by refusing undeclared reads, in which case the outcome differs from serial and a
  serial fallback is needed anyway.
- Payments access sets depend on state, not only on the message: `resolve` reads the dedicated vault and then the
  lane (`payments/AssetPaymentsKernel.java:526`, `:696-701`); a session intent reads the grant its envelope names and
  that grant's usage key (`:541-549`); `AUTHORIZE_SESSION` prunes expired grants whose ids are in the account record
  (`:424-478`). Exact sets need state reads, which is most of the execution.
- Waves do nothing for hot keys: a merchant receiving 40% of a block's payments makes 40% of the block one chain.

### 4.2 (b) Optimistic execution with validation (Block-STM style)

Messages execute speculatively in parallel and record what they read; a validation step accepts a result only if
what it read equals what serial execution would have shown it, and otherwise re-executes it. Correctness does not
depend on any declaration. Full Block-STM (multi-version memory, estimate markers, dependency suspension,
concurrent validation) lets speculation read inconsistent mixes of versions; a reduced form, speculation against one
consistent snapshot plus ordered validation and in-order re-execution, avoids that and is much simpler.

### 4.3 (c) Hybrid

Validation-based execution for correctness, plus a cheap, machine-supplied **prediction** of each message's keys that
is used only as advice: to prefetch base values in parallel, and to send messages predicted to depend on an earlier
one straight to ordered execution instead of wasting a speculative run. A wrong prediction costs time, never
correctness.

### 4.4 Comparison

| | (a) Declared sets | (b) Optimistic | (c) Hybrid |
|---|---|---|---|
| Correct if declarations are wrong | No | Yes | Yes |
| State-dependent access (payments) | Needs reads first | Natural | Natural |
| Hot keys | One long wave chain | Re-executions | Routed to ordered path, no wasted speculation |
| Prefetch of cold reads | Yes | No | Yes |
| Complexity | Low executor, high per machine | Medium (reduced) to high (full) | Reduced (b) plus a pure predictor |

### D1. Approach: hybrid, validation-based core

The executor implements (c) in the reduced form of (b) (D4). Correctness rests only on validation. Predictions (D3)
are advisory. The executor is built only if the gate of D16 passes.

## 5. Decisions

### D16. Sequencing and the executor gate

The work lands in this order, each step measured before the next:

1. **M1:** the overlay, then `prefetch` (D6) from the serial driver. These are two PRs: the overlay's implementation
   PR has no prefetch; prefetch is a separate PR with the parallel-execution work, and it is an API and driver
   change (D6).
2. **M1b:** the parallel flush (D14).
3. **Parallel admission** on the proposer (D9.1).
4. **Measure** with the block-burst probe and on the WAN cluster.
5. **M2/M3:** the executor (D2–D4, D6–D8, D13), **only if the gate passes.**

**Executor gate.** M2 is built only if the post-M1b probe shows either:

- serial per-message execution (reads plus logic, on the proposer and the member together) at about **25% or more**
  of proposer + member time per payment; or
- cold reads that `prefetch` cannot predict, measured as the share of apply time spent in base reads that missed the
  prefetch cache, large enough to reach the same 25%.

Steps 1–3 need no executor SPI; only prefetch touches the machine, through one advisory call (D6). They are
deterministic by construction (the flush by the root's definition, the read cache by D6's shadowing, admission by
D9.1).

*As shipped (r7).* WAN run 6 put the gate metric, `f_stm`, in the middle band; M2 and M3 were then built as an
optional, experimental feature at the maintainer's request, to measure the executor's real gain (§10).

### D2. Executor SPI: a capability flag and a block executor

Two additive framework-api changes (names are illustrative; M2 fixes them):

```java
// AppStateMachine: whether apply() may use the block's parallel executor. Default SERIAL.
default ParallelExecutionSupport parallelExecution() { return ParallelExecutionSupport.SERIAL; }

// AppBlockExecutionContext: present only when every condition of D2 holds.
public Optional<ParallelExecutor> parallelExecutor()

public interface ParallelExecutor {
    /** Executes tasks as if one after another in list order; onCommit merges each task's writes, in order. */
    <R> void run(AppStateWriter writer, List<ParallelTask<R>> tasks, CommitHook<R> onCommit);
}

public interface ParallelTask<R> {
    TaskOutput<R> execute(AppStateReader view);                              // D3 contract
    default Collection<byte[]> predictedKeys(AppStateReader base) { return List.of(); }  // advisory (D1)
}

public record TaskOutput<R>(List<StateMutation> writes, R result) { }

public interface CommitHook<R> {
    /** Coordinator thread, block order. Merges the task's writes (and any commit-only writes) through writer.
     *  The default merge applies writes in key order. */
    void committed(int index, List<StateMutation> writes, R result, AppStateWriter writer);
}
```

The machine keeps its `apply` and splits the block itself: serial segments run as today; a run of consecutive
parallel-eligible messages is handed to `run`. A machine must produce the same result with and without the executor;
that is the parity contract the tests check (V2).

The context carries an executor only when all hold:

1. the machine returns a non-`SERIAL` support value;
2. the node's `execution.parallel.mode` is `on` or `shadow` (D11) and has not tripped (D8);
3. the backend can serve concurrent candidate reads (D6); the ClassicJmt backend cannot, so it stays serial;
4. the machine is driven standalone, not as a composite component (D15).

The flag is **not** part of `capabilityManifest()`. The manifest digest is part of a chain's verified identity;
adding a field to it would change existing chains' digests on upgrade, and the flag has no consensus meaning.

*As shipped (r7).* The M2 SPI (PR #169, package `api.appchain.parallel`) differs from the sketch above:

- `ParallelTask.execute` takes a **`TaskView`**: an `AppStateReader` whose values are copies, plus
  `invalidateSpeculation()`, through which a task marks a result the executor must not use speculatively (D4, D13).
  On an in-order execution the call does nothing. `predictedKeys(AppStateReader base)` is as sketched.
- **Commit-only keys are declared by prefix:** `ParallelExecutionSupport.optimistic(commitOnlyKeyPrefixes)` (an
  empty prefix is refused); `optimistic()` declares none, and `SERIAL` stays the default.
- `ParallelExecutor` adds **`attempt()`**, a node-local number of the block attempt that is the same for every
  callback of the attempt and in no digest, and **`onAttemptKept(Runnable)`**, an action the runtime runs on the
  applying thread only once it keeps the attempt (never for an aborted attempt, nor for the parallel attempt of
  `shadow`). Both exist for node-local diagnostics per attempt (D13, P1) and must never change an output.
- `run` takes `List<? extends ParallelTask<R>>`. An abort throws `ParallelExecutionAbortedException` and is
  latched, so a machine that catches it cannot keep the attempt. `CommitHook.merge` is the default key-order merge.
- **Plugin path (M3, PR #170).** `parallelExecution()` is forwarded through the runtime's startup-marking wrapper,
  the host adapter's `StateMachineFacade` and the two finalized-index wrappers; without them every plugin machine
  reported `SERIAL`. `ParallelExecutorFacade` enters the plugin's callback scope, and with it the plugin's class
  loader, around each task, each prediction and each attempt-kept action on whichever thread runs it. Pool workers
  start with the host's class loader and inherit no thread locals from the thread that created them.
- Condition 3 is checked as: the MPF backend, and a pool of at least 2 threads (D11).

### D3. The task contract

A task is one message's execution. It must:

1. read state only through the `view` it is given, and through nothing else (no fields, caches or statics that
   carry state between messages or blocks);
2. write nothing: its writes are its output, applied later by the executor in block order;
3. produce no ordered output: it must not call the outcome, effect or observation emitters, log a dropped
   transition, or count a diagnostic. Those belong in the commit hook, which runs once, for the final execution only,
   in block order;
4. be deterministic in `(message, block, original index, values read)`, the same rule `apply` already has
   (`api/AppStateMachine.java:37-45`);
5. not call `view.stateRoot()` (it depends on every earlier message's writes);
6. not read a **commit-only key**: a key that only commit hooks read and write. The machine declares them through its
   support value. **A commit-only key's value may affect only the hook's own merge (its own writes, or dropping the
   message whole exactly as the serial driver's merge would), never a task's computed writes or result.** That is
   what makes deferring it safe: no task output could have depended on it. A counter whose value ends up in a task's
   writes can therefore never be commit-only; `claimSequenceKey` is the example, since the claim id derived from it
   is written by the withdrawal itself (P15).

Both views a task can get, the speculative view over the frozen reader and the in-order view over the live writer,
return the writer's `committedHeight()` (the candidate's base height, `api/AppStateReader.java:22`), so no task sees
a different height on either path.

**Refusal latch.** A refused operation (rule 5 or 6) throws, and the view also **latches a poison flag** on that
task's execution. A machine that catches `RuntimeException` around its decision (the payments driver drops a failed
intent, `payments/AssetPaymentsStateMachine.java:1458-1461`) cannot swallow the refusal: the coordinator checks the
flag **first**, before the conflict check and before any re-execution, and a set flag always aborts the attempt
(D7). This applies to speculative and in-order executions alike.

A task may throw. An ordinary exception that the machine treats as an outcome is caught inside the task and becomes
its result, as in serial. Anything that escapes the task aborts the run (D7).

*As shipped (r7): a carve-out from rule 1.* A task may consult a **pure, content-keyed verdict memory**: a node-wide
store of the results of a pure function, keyed by the exact bytes it was computed on, whose hit or miss changes only
whether the function runs again, never its answer. The one such memory is the node's `SignatureVerdicts` (PR #168,
`walletauth/internal/SignatureVerdicts.java`): a bounded memory of the `true` or `false` verdicts the pinned Ed25519
verifier returned, keyed by a salted SHA-256 over the length-prefixed signature, message and public key. A verifier
exception is never kept, and a failure of the memory itself is never a verdict: the pinned verifier then decides
alone. It carries no state between messages or blocks in the sense rule 1 forbids, because what it holds can never
change a task's writes or result. Any other cache, field or static that a task reads stays forbidden.

### D4. Executor: snapshot speculation, ordered validation, in-order re-execution

For one run of tasks `t[0..n)` starting from the writer's state `B`:

1. **Freeze.** The executor takes `candidate.concurrentReader()` (D6), a read-only view of `B` that stays valid while
   the candidate is written later. It computes every task's predicted keys against it, prefetches them in parallel,
   and marks as *predicted dependent* every task with a predicted key that an earlier task of the run also predicts.
2. **Speculate.** Worker threads take non-dependent tasks in index order and execute each against a recording view
   over the frozen reader: the task sees `B`, plus its own writes. The view records every key read, absence included.
3. **Commit, on one coordinator thread, in index order.** `dirty` is the key set of the candidate's mutable layer
   opened at freeze (D6), compared by byte content and read through `CandidateState.writtenSinceFreeze`, so a write
   by any path, including a framework kernel's captured writer (F7 cancel), is in `dirty` before task `i + 1` is
   validated. For task `i`:
   - a set poison flag aborts the attempt (D3), before anything else is checked;
   - if a speculative result exists, it is valid (below) and none of its read keys is in `dirty`, it is used;
   - otherwise (predicted dependent, invalid, conflicting, or not yet claimed by a worker) the coordinator executes
     the task itself, against a view over the live writer (its poison flag is checked the same way);
   - the commit hook then merges the writes, and any commit-only writes, through the machine's writer.

   If a worker is executing task `i` when the coordinator reaches it, the coordinator waits for that result; if no
   worker has claimed it, the coordinator claims and executes it. Either choice gives the same result. A speculative
   result is **invalid** when its view saw a failure the machine may have absorbed into its result; the only case
   today is a verifier exception during signature verification, which the authorization layer turns into a rejection
   (`walletauth/internal/WalletEd25519.java:77-83`): the speculative view marks the task, and the coordinator
   re-executes it in order, where the serial rule applies.
4. **Bound.** Each task executes at most twice: once speculatively, once in order (I6).
5. **Exit.** On every exit of a run (normal, abort, exception), the executor stops new claims and joins its workers
   before the candidate's overlay is cleared, the candidate is discarded or the backend's read lease is released.
   While workers are active, a hook's `writer.stateRoot()` cannot start a flush: it is refused and aborts the attempt.

Speculation always reads one consistent state, `B`, so a speculative execution never sees a mix of versions that no
serial execution could produce. It may compute a wrong answer for its index, which validation discards; it cannot
loop or fail because of an impossible state.

*As shipped (r7).* `runtime.appchain.parallel.BlockExecutor` (PR #169) takes the stricter reading wherever the
steps above leave a choice:

- **A hook's `stateRoot()` is refused for the whole run**, not only while workers are active, so whether a run
  aborts never depends on timing (step 5).
- **Task views expire when the task returns.** A later read through a view, a deferred read the task left behind,
  throws and latches the abort, so the attempt is discarded even if the machine catches the exception. An in-order
  task that absorbs a store read failure also aborts the attempt (D7): a local failure is never an outcome.
- **A speculative exception aborts only when the task's reads were clean.** When none of its read keys was written
  since the freeze, the task read exactly what in-order execution would read, so it would fail the same way, and
  the attempt aborts. When its reads were stale, the task executes again in order, and that execution decides: it
  commits, or its exception aborts the attempt. JVM-fatal errors, found anywhere in the cause chain, propagate.
- **Read-ahead is owned by the run.** Step 1's prefetch of predicted keys covers only the predicted-dependent
  tasks; the run's own workers do it once nothing is left to speculate, through the frozen reader, and it ends,
  joined, with the run. It does not use the M1 `prefetch` path.
- **The sealed layer is a copy.** `MpfCandidate.concurrentReader()` copies the write buffer's entries when a run
  starts, instead of sealing it as a layer and opening a new one (D6). Each run therefore costs a copy of the
  block's pending writes, which is why a very low `min-run` costs close to quadratic time (D11).

### D5. Withdrawn in r2

Multi-version Block-STM is listed in §15.

### D6. State-backend hooks

Three additive `CandidateState` defaults:

```java
/** Advisory: read the base values of these keys, in parallel, into a block-scoped read cache. (M1) */
default void prefetch(Collection<byte[]> keys) { }

/** A read-only view of this candidate as it stands now, safe for concurrent get() from many threads. It is not
 *  affected by later writes to the candidate. stateRoot() throws. Empty when the backend cannot provide one. (M2) */
default Optional<AppStateReader> concurrentReader() { return Optional.empty(); }

/** Whether any path (the machine's writer or a framework kernel's captured writer) has put or deleted this key in
 *  the mutable layer opened by the last concurrentReader() call. Coordinator thread only. (M2) */
default boolean writtenSinceFreeze(byte[] key) { throw new UnsupportedOperationException(); }
```

**How the driver reaches it.** A machine sees only its `AppStateWriter` and its context, not the candidate. The
framework adds an advisory `AppBlockExecutionContext.prefetch(Collection<byte[]> keys)` (default no-op), which the
engine binds to the block's candidate; the payments driver calls it once after its prologue with the D13 predicted
keys. That is a framework-api and driver change, and it is counted in M1's prefetch PR.

**M1 read cache.** `prefetch` fills a block-scoped read cache of base values from the pool's threads while the engine
thread reads from it, so the cache must be a concurrent map. It holds values at the block's base root only, and a
read consults it last. Every key changed since block start is shadowed above it: unflushed writes by the write
buffer, and **flushed keys by a sealed value layer** that keeps each flushed key's final value, tombstones included,
for the rest of the block. A cached base value can therefore never be returned for a key the block changed, whether
the change was put after a cached absence or a delete after a cached presence, before or after a flush. Prefetch is
**stopped and joined before every flush and before discard** (no new fill is claimed, and every in-flight fill has
terminated), so no fill runs while the trie moves to a new root or after the candidate is released.

**M2 concurrent reader.** `MpfCandidate` implements `concurrentReader()` by sealing the current write buffer as an
immutable layer and starting a new mutable layer above it; the reader is the sealed write layers, the flushed-value
layer, the read cache and the trie at the root of the last flush. A read none of them answers opens a trie handle
per thread over the durable node store and the flushed node overlay, the pattern
`MpfAuthenticatedStateBackend.get(height, key)` already uses for committed reads
(`engine/MpfAuthenticatedStateBackend.java:110-125`). Today a candidate's `get`, `put` and `delete` go straight to
its one `MpfTrie` (`:434-449`), which must not be shared across threads, and the node overlay is a `LinkedHashMap`
(`:581-619`), which may be read concurrently only while nothing writes it. **The overlay is not written during a
run:** the trie and the node overlay change only at a flush, the executor never flushes during a run (task
`stateRoot()` is refused, D3), and the coordinator's commits go to the new mutable layer. Values are returned as
copies, so no task can change bytes another task sees.

`AuthenticatedStateBackend` needs no new method: a backend opts in by returning a reader, and then answers
`writtenSinceFreeze` from the key set of the mutable layer it opened at that freeze. D4's validation reads `dirty`
through it, so a write by any path counts.

Hooks merge through the **writer the machine received**, not the candidate, so every wrapper still sees the writes
in block order: the reserved-prefix guard (`engine/FxKernel.java:329-380`), the snapshot session's
per-block application budget (`engine/AuthenticatedSnapshotRuntime.java:689-709`) and the machine's own staging.
For reads, the standalone wrapper chain only forwards (`FxKernel.java:348-351`,
`AuthenticatedSnapshotRuntime.java:706`, `payments/StagedStore.java:30-36`), so reading the candidate directly is
equivalent. A wrapper that transforms reads (a composite's routed view) is why D2 condition 4 exists.

*As shipped (r7).* `MpfCandidate.concurrentReader()` (PR #169) reads, in order, the sealed copy of the write buffer
(D4 note), the flushed-value layer (tombstones included), the read cache, and the trie at the last flush root through
one trie handle per reading thread. **A frozen read that reaches the trie fills the block's read cache** with the
base value it found, as a prefetch fill would; a later write shadows it there. Fills by frozen readers are bounded at
**64 MB per candidate** (value bytes plus a fixed allowance per entry), after which reads still answer but no longer
fill. Every root computation, `prepare` and `discard` first retires the reader: it waits for reads in flight, and a
later read throws. `concurrentReader()` returns empty while the store is inside a batch session, which then keeps the
block serial.

### D7. Failure model: abort, discard, decide serially

Any of these aborts the executor's attempt: an exception escaping a task; a latched poison flag (D3); an exception
while committing (a guard, a budget, a store failure, the outcome cap in a commit hook); any `Error` that is not
JVM-fatal. On abort the executor exits (D4 step 5) and rethrows a dedicated exception; `applyBlock` discards the
candidate as it does for any failure (`engine/AppChainEngine.java:2269-2293`) and applies the block again **with
every parallel step off** (`threads=0`). The serial attempt decides; cost is paid only on abort. Block-level
re-application exists only with the executor. The other steps fall back locally:

- An `applyBatch` failure falls back inside the flush: the per-key loop runs from the same root and entries, and the
  subtree buffers are discarded.
- A pre-pass failure makes the ordered loop compute that verdict itself.

Two kinds of failure, as today:

- **Deterministic block invalidity** (a refused topic write, the outcome or effect cap, a reserved-prefix write):
  every honest node reaches it from the block alone, so it is the block's verdict.
- **Local, retryable failure** (a store read or write, an interrupted or rejected pool task, executor
  infrastructure): it says nothing about the block and is never a vote against it. A local failure in a parallel
  attempt aborts to the immediate serial attempt. A local failure in that serial attempt is retried at the next
  round, as today.

JVM-fatal errors (`VirtualMachineError`, `ThreadDeath`, as `engine/AppChainEngine.java:2863-2870` treats them)
propagate on both paths and are never retried serially.

### D8. Mismatch rules and the self-tripping switch

These rules apply to the executor (`mode` `shadow` or `on`). M1b, prefetch and D9.1 get no runtime serial recheck;
they rely on the D14 and V7 gates, minority-first rollout and `threads=0` (§9).

- **Member.** When a member running the executor computes a root different from a proposal's, it re-executes the
  block on the explicit serial path (`threads=0` for this attempt: serial flush, no prefetch, no executor) before
  rejecting it. If the serial root matches, it accepts, counts `execution.parallel.divergence`, logs the height, and
  **trips to `threads=0`** (which also disables the executor) on this node until restart. If the serial root also
  differs, it rejects as today (`engine/AppChainEngine.java:1359-1361`). Catch-up does the same (`:719-723`). A
  member therefore never rejects a valid block because of a parallel bug.
- **Proposer.** When a round the proposer led fails (no certificate before the view changes), the proposer re-applies
  its proposed block on the same explicit serial path. If the serial root differs from the root it proposed, it counts
  the divergence and trips to `threads=0`, so a faulty proposer costs at most one view change before it proposes
  serially.

Both trips are node-local and change no result.

*As shipped (r7).* `ParallelBlockExecution` (PR #169) and the engine hooks (PR #169, #170):

- **Shadow mode counts mismatches but never trips.** It already votes the serial result, so a mismatch is counted
  and logged (`shadowMismatches`), and the node keeps running both attempts.
- **The trip is per node.** One instance serves every chain the node hosts, so a divergence on any chain sends them
  all to the serial path until restart. A tripped node also switches **proposal admission to serial** (D9.1), so
  after a trip nothing of the node's parallel work stays on.
- **Member and catch-up.** A divergence is counted, and the node trips, whenever the serial root differs from the
  executor's, whether or not the serial root matches the block's; the serial result is then judged as before.
- **Proposer.** The serial recheck of a failed round runs **after the new view is installed and persisted**, so it
  never delays the view change. It is a verification replay: its local failures are logged and contained, and the
  machine publishes no diagnostics for it.
- **Diagnostics follow the recheck.** A member or a catch-up keeps an executor attempt, and so publishes its
  node-local diagnostics (D13, P1), only after the D8 recheck: either the root matched, or the serial result that
  replaced it is the one kept. A proposer keeps its executor attempt at once.

### D9. Proposer selection

`selectMessages` keeps its order and its rules (`engine/AppChainEngine.java:906-1049`).

**D9.1 Parallel admission.** The machine's `validateForBlock` is side-effect free and safe for concurrent invocation
by contract (`api/AppStateMachine.java:77-78`) and judges against committed parent state, not the in-block prefix.
The proposer computes the machine verdicts in parallel first, then runs the existing ordered loop (`:1011-1042`),
which reads the precomputed verdict instead of calling the machine. The topic-registry verdict stays in the loop.

What the machine judges is not the raw message but `verdict.machineMessage()` from the topic judge (`:1012`,
`:1028`), and the loop passes the judge the prefix set `statementsInBlock` (`:1008`, `:1039`). Checked at this commit:
the machine message never depends on that set. `TopicRegistryKernel.judge` (`engine/TopicRegistryKernel.java:127-144`)
returns the message itself for `~` topics, which skip machine admission anyway (`AppChainEngine.java:1023`), and
otherwise `TopicPayloadMessage.of(message, write)` (`api/topics/TopicPayloadMessage.java:29-38`), built from the
frame payload, the verified writer and the topic's outcome. `TopicWriteRules.check` reads `earlierStatements` only
at `api/topics/TopicWriteRules.java:120`, to refuse a replayed statement; it never changes an allowed result. So the
pre-pass **derives the machine message without the prefix**: it calls the judge with an empty set, then the
machine's `validateForBlock` on the result. The ordered loop **reuses** that judge result and re-checks only the one
prefix-dependent fact: whether the write's statement hash is already in `statementsInBlock` (refused as a replay, as
`TopicWriteRules.java:120` would). A message the pre-pass refused is refused by the loop too, since a larger set can
only add the replay refusal. The selected list, its order and the pool removals are therefore unchanged (§3 item 8);
only the logged refusal code can differ, for a message that is both replayed and refused for a later check. Registry
commands (`~topics/registry`, judged by `TopicCommandRules.admit`) skip machine admission and keep the full judge in
the loop. A future judge change that lets the prefix alter the machine message must restrict the pre-pass to
messages it does not affect; V7 guards this.

**D9.2 No reordering for conflicts.** The proposer does not reorder messages. Order changes outcomes (a payment can
be refused for balance if it moves after another), the pool's drain order is the fairness rule, and per-sender order
is constrained by sender-seq (I1.2, app-layer/008.1.1).

**D9.3 Selection does not feed execution.** Admission verdicts were taken against the parent state; execution
recomputes everything against the in-block state. The proposer's own `applyBlock` uses the same parallel steps as a
member's.

### D10. Withdrawn in r2

Proposer hints in the block are listed in §15.

### D11. One pool, node-local settings, and the kill switches

One bounded pool per node serves the parallel flush, `prefetch`, the admission pre-pass and the executor. It is not
the common pool the signature checks use (`engine/AppChainEngine.java:2307-2331`). Prefetch overlaps the serial
driver by design; the flush, the admission pre-pass and the executor never run at the same moment for one block.
**The calling thread takes part:** it runs queued items itself while it waits (it is the executor's coordinator, and
it takes a subtree in the flush), so `threads` counts it and the pool has `threads − 1` workers.

| Setting | Default | Meaning |
|---|---|---|
| `execution.parallel.threads` | `min(8, cores / 2)` | threads per step, the caller included; `cores` is `availableProcessors()`; `1` runs the new code paths on the caller alone; `0` runs today's serial code (per-key flush, no prefetch, serial admission, no executor) |
| `execution.parallel.mode` | `off`; never `on` by default (opt-in per node, Q4) | executor only: `off`, `shadow` (execute both, compare, vote with the serial result computed at `threads=0`), `on` |
| `execution.parallel.min-run` | 64 | a shorter run of eligible messages executes serially |

On `benchmark-vm`, where three nodes share 32 vCPUs, the default gives 8 threads per node; an operator who wants a
node to stay inside its ≈ 10-core share sets 5. All settings are node-local: they are excluded from the
consensus-profile digest, the settings digest and the capability manifest, like `pool.local-submit-limit-percent`
(`engine/AppLedgerRuntime.java:242`). `mode` and `threads` can also be switched at runtime through the node-local
admin API (ADR 006 E5.4), taking effect at the next block.

*As shipped in M1b (r6 note).* The first implementation is more conservative than the table: the node setting is
`yano.app-chain.execution.parallel.threads`, default **`0`** (serial) until the M4 measurement, capped at
`availableProcessors()`, range 0–256, and **restart-required** (no admin-API switch yet). `min(8, cores / 2)` is the
recommended value for operators who opt in. Runtime switching through the admin API is deferred to the executor
milestone. Batch fallbacks (D7) are exposed as a node metric so a node that always falls back is visible.

*As shipped in M2/M3 (r7 note).*

- **No executor below 2 pool threads.** With `threads` 0 or 1 the executor would have no worker, so the node binds
  none, and `mode` `on` or `shadow` runs the block on today's path, M1 read-ahead included.
- **`mode` and `min-run` are restart-required**, like `threads`: `yano.app-chain.execution.parallel.mode` (`off`,
  `shadow`, `on`; default `off`) and `yano.app-chain.execution.parallel.min-run` (default 64, at least 1). Both are
  node-local and in no digest. There is no admin-API switch yet.
- **The cost of a very low `min-run`.** Each run copies the block's pending writes when it starts (D4 note), so a
  very low `min-run` on a block split into many short runs (by barrier messages, D13) costs close to quadratic time
  in the block's writes. The user guide and `PRODUCTION_DEPLOYMENT.md` say to keep the default.
- The executor's counters are in each chain's `status` under `parallelExecution.executor` (runs, speculative
  commits, re-executions, aborts, serial retries, shadow mismatches, divergences, tripped). They are not yet
  exported as Prometheus metrics.

**Is the result really identical either way?** For a correct implementation, yes, by I1, and a cluster with mixed
settings is valid. Three caveats, each handled:

- *Timing.* A faster proposer changes which messages are pooled when it builds the next block and its timestamp.
  That is a liveness and content effect like any performance change, not a difference in executing a given block.
- *Non-consensus bytes.* Before M1, the set of trie nodes written to RocksDB (including nodes that end up
  unreachable) depends on write order, though the root does not. After M1 the flush is in key order. With M1b,
  `threads=0` (per-key loop) writes more intermediate nodes than `applyBatch`, but the reachable nodes of every root
  are the same, and `applyBatch` writes the same node set whatever the pool size (D14). Tasks do not log (D3).
- *A deterministic bug shared by a quorum.* If every node runs the same faulty code, they agree on a wrong root and
  certify it; D8 cannot see it, and the chain then no longer replays serially (I2). §9 handles it.

### D12. Withdrawn in r2

Only `min-run` remains (D11); the per-node back-off was cut.

### D13. The payments ledger

Only `asset-intent` messages of the standalone ledger (`payments/AssetPaymentsStateMachine.java:572`) are eligible
for the executor. Everything else stays serial, with the block split as follows:

1. **Serial prologue:** `diagnostics.begin`, `ensureGenesis`, both prunes (`:525-532`), and the L1 observation
   messages (deposits, wiring, payouts, forced requests, gate facts: `:550-571`), which are always a prefix of the
   block (`engine/AppChainEngine.java:1045-1047`).
2. **Runs:** maximal sequences of consecutive intents.
3. **Barriers:** a governance, issuer or KYC message (`payments/AssetPaymentsStateMachine.java:575-580`) ends a run
   and executes serially. They write the registry, domain status, controls, holds, freezes and attestations that
   every intent reads, so a run across one would make every later intent conflict.
4. **Serial epilogue:** `flushSettlementBatches` and `recordBacklog` (`:540-541`).

The intent task is `processIntent` split at its existing seam (`:1399-1465`): decode, authorize and decide against
the view (`:1404-1437`) produce the write list and the receipts; the merge moves to the commit hook; the receipt
emission (`:1463`), the diagnostics counts (`:1408`, `:1427`, `:1431`, `:1464`) and `dropped` (`:1435`, `:1460`) move
to the commit hook.

**Used-intent append at merge, in both modes** (P9). The standalone driver's kernel writes only the marker
`used/<intentId>` and returns the queue entry `(intentId, notAfterMs)` with its decision. At merge, in block order,
the driver opens the intent's private staging buffer over the live state, stages the decision's writes, and builds
the append there against the **live** queue meta, before any of the intent's writes or its receipt is published;
only then does it commit the buffer and emit the receipt. A failure while building the append (a tail at
`Long.MAX_VALUE` that cannot advance) drops the intent whole, exactly as today, where `markUsed` fails inside the
decision. Serial execution uses the same code path as the executor's commit hook, so there is one path and one set of
bytes: the marker, the queue entry at position `tail`, and the final meta are what `markUsed`
(`payments/AssetPaymentsKernel.java:711-718`) writes today. The queue keys are declared commit-only for the executor;
their value decides only the hook's own merge (D3.6). The composite component's
kernel keeps the entry and meta as ordinary plan mutations, as today (`payments/AssetPaymentsKernel.java:282-287`).
This lands with M3; the existing standalone goldens must stay byte-identical, and a fixture with the queue tail at
`Long.MAX_VALUE` must drop the intent with no write and no receipt in both modes.

**Signature verdicts.** In executor mode, speculated intents verify inside their tasks on the workers.
Predicted-dependent intents keep the ahead-of-time batch (`:538-539`, `:593-626`): `verifyOrThrow` on the workers,
returned verdicts into the block map; their in-order execution then follows the serial rule. Only verdicts the
verifier returned (never exceptions, the batch's rule) enter that block-scoped map, which the coordinator binds with
`WalletEd25519.withOutcomes` for in-order executions, so an intent is not verified twice. A verifier exception
during speculation makes that task's whole result invalid (D4), even though the authorization layer catches it, so
the intent is verified again in order.

**Diagnostics.** Counters and WARN events (P1) are buffered per block attempt. The attempt starts before the
effect-result callbacks, which also count (`payments/AssetPaymentsStateMachine.java:1949`), through a node-local
attempt number the context carries; only the attempt the engine keeps (the serial retry after an abort, or the only
attempt) is published. Today `LedgerDiagnostics.begin` keeps an unsealed attempt's counts when the same height runs
again (`payments/LedgerDiagnostics.java:31-40`), so an aborted attempt would otherwise be counted twice.

**Predicted keys** for an intent, from the unverified envelope and the base reader: the sender's account record, the
used marker, the sender's and recipient's exit leaves under the resolved vault, and, for a session intent, the grant
and its usage key. M1's prefetch PR uses the same function for its one `context.prefetch` call (D6).

*As shipped (r7).* M3 (PR #170) is `payments/AssetPaymentsParallelDriver.java`, one driver class with three call
sites in the machine, so it can be removed cleanly. Where it differs from the text above:

- **Signatures go through the node memory of PR #168.** There is no block-scoped verdict map and no
  `WalletEd25519.withOutcomes`; both were removed. In both modes `WalletSignatureBatch` runs ahead of the block's
  messages, as before, and fills the node's `SignatureVerdicts` (D3 note) in parallel. Every ordered or speculative
  check reads that memory and computes only a verdict it does not hold (a grant authorized earlier in the block, or
  an evicted verdict); so the memory is not bound to the coordinator, and a worker reads the same verdicts. A
  verifier exception that the authorization layer absorbs inside a task reaches `TaskView.invalidateSpeculation()`
  through `walletauth/VerifierFailures.java`, so the intent is verified again in order.
- **No predicted keys and no read-ahead under the executor.** Both starved the pool in profiling. The M1
  `context.prefetch` call took every idle pool worker, so the executor got none; it is skipped when an executor is
  bound. Predicting each intent's keys (an envelope decode per intent on the applying thread) cost more than it
  saved, because a predicted-dependent task is read ahead only after the workers finish speculating and so reads
  its keys cold on the applying thread. Intent tasks therefore predict nothing: every task of a run is speculated,
  and a conflicting one (a merchant credited many times, a sender paying twice) fails validation and executes again
  in order.
- **Diagnostics are buffered per attempt** through `ParallelExecutor.attempt()` and `onAttemptKept` (D2 note); only
  the attempt the runtime keeps publishes its counters and WARN lines (D8 note). A **verification replay** (the
  proposer's D8 recheck) publishes nothing and keeps nothing.
- **`decideIntent` and `mergeIntent` share one path in both modes.** `processIntent` is split into
  `decideIntent`, which only reads, and `mergeIntent`, which appends the used-intent queue entry against the live
  queue, commits the writes and emits the receipts; the serial driver calls one after the other. The commit-only
  prefixes are `ap/used-queue/` and `ap/used-queue-meta`, and a queue tail at `Long.MAX_VALUE` drops the intent with
  no write and no receipt in both modes. The standalone goldens are unchanged.

### D14. The parallel flush (M1b)

After M1 the flush is ≈ 0.19 of ≈ 0.25 ms per payment, and it is serial. It applies a sorted key set to a 16-ary
trie whose subtrees under the root's children are disjoint in keys and nodes.

**Owner: cardano-client-lib (CCL).** The framework does not compute subtree roots. CCL adds
`applyBatch(sortedEntries, executor)` inside `MpfTrie.Impl`:

- **Partition by the hashed path.** An MPF path is `Blake2b-256(key)`, and a leaf keeps the original key
  (`engine/MpfTrieWalker.java:184` checks exactly that). `applyBatch` hashes each key exactly once, partitions the
  entries by the **first nibble of the hash**, not of the raw key, and starts each child's update at depth one with
  the hashed path, storing the original key in its leaf as the per-key loop does.
- **Update, then decide.** When the root is a branch, each touched child's subtree is updated serially on its own
  thread. The caller then counts the root's surviving children, untouched ones included. With two or more it builds
  the root branch from the children's hashes in nibble order. With fewer (deletes collapse the root to an extension,
  a leaf or nothing), or when the root was not a branch to begin with, it **discards the batch result** and runs the
  serial loop from the original root.
- **Node writes.** Each subtree writes to its own node buffer, and the caller merges the buffers into
  `OverlayNodeStore` (`engine/MpfAuthenticatedStateBackend.java:581-619`) in nibble order, so the overlay needs no
  concurrent `put` and its contents do not depend on timing. (A concurrent `OverlayNodeStore` is the alternative.)

This is cardano-client-lib PR #764 (merged 2026-12-08). `MpfCandidate`'s flush calls `applyBatch` with the
D11 pool when `threads ≥ 1`; with `threads = 0` (the CCL flag off) it runs today's per-key loop, so behavior is
unchanged.

**Determinism gate.** Full node-set equality with the per-key loop cannot hold: the loop writes intermediate roots
and nodes that a batch never creates. The gates are therefore:

- against the per-key loop: **root parity**; equal reachable node bytes for every retained root; proof parity for
  present and absent keys; and enumeration parity (the same key/value set walked from each root);
- between `applyBatch` on the calling thread alone (`threads=1`) and pooled `applyBatch`: **full node-set parity**,
  the node buffers merged into the overlay included.

Both run over the conformance corpus and random batches, **including batches of deletes that collapse the root** (a
branch left with one child, or none), batches touching one nibble only, empty batches and the empty trie.

### D15. Composites and execution-backed machines stay serial

A composite component never gets an executor (D2 condition 4), and execution-backed machines (ADR-058) stay serial
until their runtime declares the D3 contract; both still benefit from M1, M1b and D9.1.

## 6. Audit

Each item gives its location, the hazard under parallel execution, and its treatment: **safe** (no shared mutable
state), **serial** (runs outside any run), **ordered** (produced only in the commit hook, in block order),
**commit-only** (a key only commit hooks touch, D3.6), or **conflict** (read and written by tasks; validation
handles it).

### 6.1 Framework

| ID | Location | Hazard | Treatment |
|---|---|---|---|
| F1 | `api/AppStateMachine.java:32-35`, `:253` | `apply` is per block; the machine owns the loop | D2: the machine splits the block |
| F2 | `api/outcomes/OutcomeBuffer.java:45-52`, `:10` | ordinal = `records.size()`; cap `MAX_OUTCOMES_PER_BLOCK` (`OutcomeKeys.java:30`) throws; "not thread-safe" | ordered; cap throw aborts → serial verdict (D7) |
| F3 | `engine/OutcomeKernel.java:112-120`, `:136-155` | `retention` reads `stateRoot()` (`:137`) at block start | serial (before the machine); with M1 it flushes a handful of prologue writes |
| F4 | `engine/OutcomeKernel.java:87-105`, `:157-189` | prune and `finish` read and write the expiry queue | serial (around the machine) |
| F5 | `engine/FxKernel.java:399-441`, `:444-446` | effect ordinal = `emitted.size()` (`:416`); per-block caps throw (`:400-413`); `pendingCount` depends on the prefix | ordered; payments emits only in its epilogue (`payments/AssetPaymentsStateMachine.java:1923`) |
| F6 | `engine/FxKernel.java:329-380` | reserved-prefix guard on every put; `stateRoot()` forwarded (`:353-356`) | commit goes through this writer (D6); tasks cannot call `stateRoot()` (D3) |
| F7 | `engine/ObservationKernel.java:209`, `:362` | observation emission ordinal | ordered |
| F8 | `engine/AuthenticatedSnapshotRuntime.java:689-709` | per-block application budget charged on every put | commit through the writer; each message commits the same puts in both modes; a throw aborts → serial verdict |
| F9 | `engine/MpfAuthenticatedStateBackend.java:434-449`, `:581-619` | one trie per candidate; node overlay is a `LinkedHashMap` | D6 sealed-layer reader, no overlay writes during a run; D14 per-subtree buffers |
| F10 | `engine/AppChainEngine.java:2307-2331` | envelope signatures already use the common pool | the D11 pool is separate |
| F11 | `engine/AppChainEngine.java:1008-1042`; `engine/TopicRegistryKernel.java:127-144` | admission loop; `statementsInBlock` depends on the prefix | D9.1: judge with an empty set for the machine message; loop unchanged |
| F12 | `engine/AppChainEngine.java:1350-1361`, `:719-723` | proposal and catch-up root comparison | D8 |
| F13 | `engine/SystemInputKernel.java:76-118` | topic checks, guards, outcome and observation steps around the machine | serial; unchanged |

### 6.2 Payments ledger

| ID | Location | Hazard | Treatment |
|---|---|---|---|
| P1 | `payments/AssetPaymentsStateMachine.java:199`; `payments/LedgerDiagnostics.java:31-60` | node-local counters (synchronized) and WARN lines; a discarded speculation or an aborted attempt would count twice (`begin` keeps an unsealed attempt's counts, `:31-40`) | ordered (commit hook); buffered per block attempt from before the effect-result callbacks, only the kept attempt published (D13) |
| P2 | `:202`, `:245` | `dedicatedIds` `HashSet`, filled in the constructor, then only `contains` | safe |
| P3 | `:206-207`; `payments/AssetPaymentsKernel.java:93-97` | the kernels hold only final configuration | safe |
| P4 | `:527`, `:695-736` | `ensureGenesis` writes genesis records on the first block | serial (prologue) |
| P5 | `:530-532`, `:757-777`, `:785-806` | both prunes delete markers and queue entries and write the queue metas; budget from the block size | serial (prologue); the run's base includes their writes |
| P6 | r7, at PR #170's head `73e5eb4aa`: `payments/AssetPaymentsStateMachine.java:587-594`, `:700-727`; `walletauth/WalletSignatureBatch.java:70`; `walletauth/internal/WalletEd25519.java:28`, `:100`; `walletauth/internal/SignatureVerdicts.java` | verdict pre-pass; grants read from block-start state (`:722`), so a grant authorized earlier in the block is not in it. The `ScopedValue` binding that made verdicts visible only on the bound thread (PR #139) is removed | r7 (D13 note): the pre-pass fills the node's verdict memory (PR #168), which every thread reads; a check the memory lacks is verified where it runs; an absorbed verifier exception invalidates the speculation (`VerifierFailures`) |
| P7 | `:550-571` | L1 observation handlers: deposits credit and write vault counters, payouts confirm claims, gate facts set exit mode | serial (prologue; always a block prefix) |
| P8 | `:575-580` | governance, issuer and KYC commands write state every intent reads | serial barrier |
| P9 | `payments/AssetPaymentsKernel.java:711-718` (from `:309` accepted, `:340` refused) | **global hot key**: every authenticated, unused intent reads and writes `usedQueueMetaKey` (`:713-717`), so every pair of intents conflicts | D13: append at merge in both modes; queue keys commit-only |
| P10 | `payments/AssetPaymentsKernel.java:292` | replay check reads `used/<intentId>`; two copies of one intent in a block | conflict: the second re-executes and is `REPLAYED`, as in serial |
| P11 | `payments/AssetPaymentsKernel.java:519-561`; `assets/AssetAccounts.java:124-140` | transfer reads registry (`:526`), recipient account (`:535`), controls (`:538`), both exit leaves (`:552`, `:556`); writes both leaves (`:560`) | conflict on the sender's leaf (one sender, many messages) and the recipient's leaf (merchant) |
| P12 | `payments/AssetPaymentsKernel.java:541-549` | session usage key per (grant, vault), read-modify-write | conflict (same sender) |
| P13 | `payments/AssetPaymentsKernel.java:400`, `:737` | exit-mode read by every intent | safe: written only by gate observations (prologue) |
| P14 | `payments/AssetPaymentsKernel.java:414-517` | register, authorize and revoke session, rotate owner write the account record and grants | conflict (same account); a payment to an account registered earlier in the block re-executes; a rotation reads every vault's leaf for the account (`:510-512`), so a transfer that created a previously absent leaf earlier in the block conflicts on that absence |
| P15 | `payments/AssetPaymentsStateMachine.java:1521-1539`, `:1742-1751`, `:1757-1763`; `assets/AssetAccounts.java:147-167` | withdrawals: global `claimSequenceKey` (`:1525-1526`, `:1536`) feeds the claim id (`:1529`) that the withdrawal writes; vault counters; settle-queue meta per (vault, shard); global `activeQueues` | conflict among withdrawals; never commit-only (D3.6) |
| P16 | `payments/AssetPaymentsKernel.java:570-634`; `assets/AssetAccounts.java:92-116` | claim and release deposit: deposit record, held index, vault counters | conflict among them (rare) |
| P17 | `payments/AssetPaymentsStateMachine.java:1779-1787`, `:1919-1931` | settlement flush reads every queue, emits effects, writes the batch sequence | serial (epilogue) |
| P18 | `:634-674` | `recordBacklog` reads the post-block state for diagnostics | serial (epilogue) |
| P19 | `payments/AssetPaymentsKernel.java:316-320`, `:348-355` | receipts are outcome records under the intent id | built in the task, emitted ordered |
| P20 | `payments/AssetPaymentsStateMachine.java:1456-1457`, `:1458-1461` | a store failure fails the block; any other exception drops the intent; the catch would also swallow a view refusal | the drop is the task's result; a store failure aborts (D7); a refusal is latched (D3) |
| P21 | payments apply path | `stateRoot()` is never called; the only uses are off-consensus queries in `AssetPaymentsDomainApi.java` (`:659-732`, `:2321`, `:2469`, `:2531`) | safe |
| P22 | `payments/AssetPaymentsStateMachine.java:535`, `:547-548` | after-commit events exist only for a composite component | not eligible (D15) |
| P23 | transfer path | no fee is charged, so there is no fee-account hot key | none today (Q3) |

### 6.3 Wallet authorization

| ID | Location | Hazard | Treatment |
|---|---|---|---|
| W1 | `walletauth/WalletAuthorizer.java:44-45` | two final fields, no per-call state | safe |
| W2 | `walletauth/internal/WalletEd25519.java:18` | one static pinned verifier, already used from many threads (`WalletSignatureBatch.java:73`) | safe |
| W3 | r7: `walletauth/internal/WalletEd25519.java:28`, `:86-100`; `walletauth/internal/SignatureVerdicts.java` (PR #168) | a node-wide verdict memory shared by every thread: bounded, LRU per shard with one lock each, keyed by a salted digest of the exact bytes; keeps only verdicts the pinned verifier returned | safe: a pure, content-keyed verdict memory (D3 note); a hit or a miss changes only whether the rule runs again. The thread-bound lookup it replaces is removed |

## 7. Conflict model

### 7.1 Expected hot keys

| Key | Who touches it | Effect |
|---|---|---|
| `usedQueueMetaKey` | every intent | removed from tasks by the append at merge (P9); without it, no parallelism at all |
| sender's exit leaf, account, grant usage | messages of one sender | a chain: the 2nd..k-th messages of a sender in a run execute in order |
| recipient's exit leaf | payments to one merchant | a chain over the merchant's payments |
| `claimSequenceKey`, vault counters, settle-queue meta, `activeQueues` | withdrawals | a chain over a block's withdrawals |
| `used/<intentId>` | duplicate submissions | the duplicate re-executes and is refused |
| fee account | (none today) | none |

### 7.2 Cost and bounds

With `n` tasks, a conflicting share `c` (predicted, or found by validation), `k` effective workers and per-task
execution cost `E`, a run costs about `E·n·(1−c)/k + E·n·c + n·commit`, and never more than two executions per task
(I6). A load with distinct senders and recipients has `c ≈ 0`; one merchant receiving 40% of the payments gives
`c ≈ 0.4`. Runs shorter than `min-run` execute serially. The real `tp load` shape is Q6.

### 7.3 Commutative credits

Treating a recipient credit as a bound-checked delta would remove the merchant chain; it is Q3.

## 8. Determinism and safety

### 8.1 Why thread timing cannot change the result

**Executor.** By induction over the run. Before the coordinator handles task `i`, the writer holds exactly the serial
state `S(i−1)`, because tasks `0..i−1` were committed in order, each with the writes of an execution equal to its
serial execution, and the commit hooks ran in order.

- If task `i` is committed from a speculative result, every key it read was read from `B` and none of them was
  written by tasks `0..i−1` of the run (no key in `dirty`). So every value it read equals the value in `S(i−1)`.
  Point reads are the only reads the state API offers (`get`, `api/AppStateReader.java:11`), so there is no range
  or phantom to miss. Commit-only keys are never read by tasks, and by D3.6 their values could not have changed a
  task's output. By D3.4 it produces the writes and result serial execution produces.
- Otherwise the coordinator executes it against `S(i−1)` directly, which is serial execution.

Its hook then merges its writes in index order. Every write of the run, by any path, lands in the candidate's
mutable layer and so in `dirty` before task `i + 1` is validated (D4), so no write, commit-only or framework, can be
missed by a later validation. What timing
decides is only *which* of the two paths a task takes: whether a worker finished it, and whether it was predicted
dependent. Both paths give the same writes and result, and a refusal cannot be hidden by the machine (D3 latch).
Workers have no side effects outside their private output; results reach the coordinator through a future's
completion, which orders memory. The shared things workers touch are pure: the frozen reader, the prefetch cache
(base values) and the verdict map (verdicts the rule returned for exact bytes; r7: the node's verdict memory, D3
note). No wall clock, randomness or
environment reaches a task, and nothing about the pool (size, scheduling) is an input. So every interleaving yields
the same sequence of committed writes and hook calls. Ordered outputs (F2, F5, F7, P1, P19) are produced only by
hooks and the serial segments.

**Flush.** The root is a function of the final key set; entries are partitioned by the first nibble of their
hashed path, the trie's own partition; each subtree's update is serial and depends only on its own entries and nodes;
the caller decides branch or fallback from the surviving children and builds the root in nibble order; buffers merge
in nibble order (D14).

**Read cache and admission.** The cache holds base values only, below the write buffer and the flushed-value layer,
so it is consulted only for keys the block has not changed (D6). Admission verdicts are pure functions of the message
and committed state; the ordered loop re-checks only the prefix-dependent statement hash (D9.1).

### 8.2 Invariants

- **I1 Serial equivalence.** For every block and base state, the parallel path yields the outputs of §3 equal byte
  for byte to the serial path's, or fails, and the serial path decides (D7).
- **I2 Serial is the specification.** Every committed history replays with `threads=0` and `mode=off` to the same
  roots. For M1b, prefetch and D9.1 this rests on their parity gates (D14, V7). For the executor it is enforced by a
  serial voter in every quorum through M4; after that it rests on the gates, V4 replay, D8 and the permanent shadow
  member, which detects a violation but cannot prevent its certification (§9 step 4).
- **I3 No consensus surface.** Block, envelope and signing formats, state encoding, commitment profile, consensus
  profile, capability manifest and genesis are unchanged; the D11 settings are in no digest.
- **I4 Tasks are pure.** A task reads only through its view and writes only its output (D3); a commit-only key's
  value reaches only its hook's own merge (D3.6).
- **I5 Ordered outputs only in order.** Outcome records, effects, observations, events, diagnostics and dropped-
  transition logs come only from serial segments and commit hooks.
- **I6 Bounded work.** A task executes at most twice; an abort costs one serial re-application of the block.
- **I7 Funds.** Every authorization, balance check and transfer is decided against exactly the serial state, so no
  one can spend another's funds and no balance differs from serial. Deferral never hides state a decision needs:
  only keys that cannot affect a task's writes or result may be commit-only (D3.6), which excludes every balance,
  account, grant, claim sequence and marker. L1-driven paths (deposits, payouts, forced requests, exit mode: P7)
  never run in parallel. While a serial voter is in every quorum (the executor through M4, §9), an executor fault can
  cost liveness, never a different committed state (D7, D8), so it cannot lock funds. After M4 the executor rests on
  the gates, V4, D8 and the permanent shadow member, and a certified divergence is handled as in §9 step 4; M1b,
  prefetch and D9.1 rest on their parity gates, like any trie change. The exit mechanism (ADR-059 D8g, ADR-065 D18)
  is unchanged; the amount a holder can exit is the exit leaf of the frozen anchored root, so it depends on root
  correctness like every balance.
- **I8 Derived state.** Derived indexes and `appchain-indexers` read committed blocks only; nothing in them changes.

### 8.3 Genesis and versioning

None. No genesis field, no profile change, no state-encoding change, no block version. The framework-api additions
are default methods, so existing machines and plugins are unaffected; a machine that overrides them needs the
framework-api level that introduces them. M1b computes the root M1 computes, by definition and by its gate. The
payments change of D13 keeps the standalone bytes.

## 9. Rollout

**M1b, prefetch and D9.1** are pure functions with parity gates, like any trie change, and need no serial voter. Each
ships with `threads=0` until its gate passes (D14, the M1 prefetch gate, V7), then runs on a minority of members
first, then on all; `threads=0` is its kill switch.

**The executor** needs more. A **serial voter** is a member whose vote comes from the serial path: `threads=0`, or
`mode=shadow` (which votes with its `threads=0` attempt). The count assumes honest serial voters: nodes are
permissioned and the designated serial voters are trusted. To also tolerate `f` Byzantine members among them, keep
`n − q + f + 1` serial voters instead of `n − q + 1` (`q` is the certificate quorum).

1. The executor ships with `mode=off`. `mode=on` is never a default; it is opt-in per node (Q4). Tests run every
   setting.
2. Devnet: a 4-node cluster with mixed settings, payments load, and the AGENTS.md runtime checks (identical height,
   root, profile, genesis and capability-manifest digest; finality certificates; proofs; catch-up and restart).
3. WAN qualification (M4): `shadow` on every member for at least one million payments with zero mismatches; then
   `on` with at least `n − q + 1` serial voters left. Through M4 **every certificate quorum includes a serial
   voter**, so a shared deterministic bug can cost liveness but cannot be certified.
4. After M4 the executor rests on the gates, V4 replay, D8 and **one member that stays in `shadow` permanently**: it
   votes with the serial result and alarms on any mismatch. It detects a shared bug but no longer prevents its
   certification. A mismatch that is already certified is a chain incident, not a node fault: the certified block
   is final; the shadow member cannot follow it and alarms; operators set every node to `threads=0` so nothing more
   is certified from the faulty path; replay or catch-up through the affected heights needs the release and the
   parallel settings that certified them; a `threads=0` node rejects them (D8); and any balance that differs from
   the serial replay is reconciled by a governance decision; this ADR defines no mechanism. A wrong root that is
   anchored and then frozen by exit mode cannot be reconciled by governance; this is the residual risk of running
   the executor without serial voters. Operators of exit-bearing chains may therefore keep `n − q + 1` serial voters
   and accept the throughput cap; this is a documented choice, not a mandate.
5. The kill switches are `mode=off` and `threads=0`, by setting or admin API, per node; D8 trips a node running the
   executor to `threads=0` automatically on a divergence.

## 10. Expected gain

**Every number here is an estimate.** Inputs are the laptop probe values of §1.2 and the block-burst note's
post-overlay estimates. Assumptions:

- After M1: apply ≈ 0.25 ms = flush `F` ≈ 0.19 + per-message execution `E` ≈ 0.06 (reads ≈ 0.025, logic ≈ 0.035).
  The warm read-set measurement (0.05–0.09 ms sequential) suggests reads up to ≈ 0.085, so `E` up to ≈ 0.12;
  brackets give that case.
- Member overhead outside apply ≈ 0.08 ms (commit, checks); proposer overhead ≈ 0.07 ms plus admission `A` ≈ 0.13 ms
  (with Fix A, the block-burst note's admission memo, which is not on PR #139's head).
- The VM's per-payment critical-path cost is calibrated from the note's two points: `a ≈ 1.41 × (P + M)` with `P`
  and `M` in laptop ms (2.05 ms for 1.45 today; 1.1 ms for 0.78 after the overlay).
- Effective speed-up on a parallel part `k ≈ 3` per node on `benchmark-vm`: about 10 cores per node, a pool of 5–8
  threads (D11) shared with the engine, gossip and RocksDB threads, at 60% efficiency. The flush across 16 subtrees
  also gets ≈ 3. On the laptop (16 cores, pool 8) `k ≈ 5`; the table uses the VM's 3 throughout.
- Prefetch parallelizes the read part of `E` only. The executor adds ≈ 0.005 ms of coordinator work per payment.
- Low conflict (`c ≈ 0`); with `c > 0` the executor's gain shrinks by about the share `c`.

| Step (cumulative) | P (ms) | M (ms) | `a` on the VM | Execution ceiling | Serial execution share (gate) | `λa` at 400/s |
|---|---|---|---|---|---|---|
| Today (PR #139 with Fix A) | 0.79 | 0.66 | 2.05 ms | ≈ 490/s | — | 0.82 |
| M1 overlay + prefetch | 0.43 [0.45] | 0.31 [0.33] | 1.05 ms [1.11] | ≈ 950/s [≈ 900/s] | 12% [16%] | 0.42 |
| M1b parallel flush | 0.31 [0.33] | 0.19 [0.21] | 0.69 ms [0.75] | ≈ 1,440/s [≈ 1,330/s] | 17% [24%] | 0.28 |
| + parallel admission (D9.1) | 0.22 [0.24] | 0.19 [0.21] | 0.57 ms [0.63] | ≈ 1,750/s [≈ 1,590/s] | 21% [28%] | 0.23 |
| + executor (M2/M3, only if gated) | 0.20 [0.20] | 0.16 [0.17] | 0.50 ms [0.52] | ≈ 1,990/s [≈ 1,910/s] | — (now parallel) | 0.20 |

How to read it:

- **Amdahl.** After the overlay, `P + M ≈ 0.75 ms`, of which the flush (`2F ≈ 0.38`) is the largest parallel part,
  admission (0.13) the next, and per-message execution (`2E` ≈ 0.09–0.13 after prefetch) the smallest. The rest,
  ≈ 0.15 ms of commit and checks, stays serial, so the ceiling of all four steps together is `1 / 0.2` ≈ 5× at
  unbounded `k`; with `k ≈ 3` the steps give ≈ 2.1× over the overlay.
- **The gate is borderline.** After admission, serial per-message execution is ≈ 21% of `P + M` in the base case and
  ≈ 28% in the bracket case: the post-M1b probe decides. If built, the executor is worth ≈ 1.13–1.20× on top.
- **Queueing.** In the note's model `T* = F_block / (1 − λa)`, so at 400/s the block interval shrinks by about
  `0.77 / 0.18 ≈ 4.3×` from today to the admission step.
- **Beyond execution.** These are execution ceilings. The per-block fixed cost, the RocksDB commit, consensus round
  trips and gossip (ADR-060) are not in them; above roughly 1,000/s the WAN limit is likely set by those. The
  measurement step decides.

*Measured (r7).* The estimates above are kept as written. Two measurements came after them:

- **The gate.** WAN run 6 put `f_stm`, the D16 gate metric, in the middle band: 0.34–0.43 with signature work and
  0.27–0.37 without. The executor was then built as an optional, experimental feature at the maintainer's request,
  to measure its real gain (PR #169, #170).
- **The executor on the payments ledger** (PR #170; `AssetPaymentsExecutorStoreBenchmark`): the laptop of §1.2, the
  MPF store, blocks of 1,000 owner-signed transfers with signatures already verified. µs per payment, wall time,
  medians, `mode` off → on, applying-thread CPU in brackets:

  | Load | 8 threads | 4 threads |
  |---|---|---|
  | Distinct senders | 60.2 → 54.6 (50.5 → 35.9) | 75.3 → 77.8 (66.0 → 46.6) |
  | 40% to one merchant | 57.5 → 51.3 (49.5 → 38.5) | 70.2 → 70.1 (61.3 → 48.3) |
  | 100% to one merchant | 52.4 → 48.9 (44.8 → 40.7) | 59.4 → 60.9 (51.8 → 49.5) |

  At 8 threads wall time falls by 7–11%, and the applying thread's CPU by 22–29% for distinct senders and the 40%
  merchant (9% when every payment goes to one merchant). At 4 threads there is no wall-time gain. Below 2 threads no
  executor is bound (D11). Both modes are limited by **cold MPF trie reads**, about 61 of the roughly 90 µs of
  decide time per payment; a node-level read cache across blocks is the larger, separate lever. The user guide
  advises keeping `mode` off unless a node's own measurement shows a gain.

## 11. Verification

- **V1 Executor properties.** Synthetic tasks with random read and write sets and values over random base states,
  1–16 threads, seeded random worker delays and claim orders, forced aborts and latched refusals (including inside a
  machine that catches `RuntimeException`) at every phase; compare with a serial reference: writes, results, hook
  order, verdict.
- **V2 Payments parity.** Extend `StateMachineConformance` (`engine/StateMachineConformance.java`) with a mode that
  runs every block serially and in parallel (several thread counts and seeds) and compares all §3 outputs at every
  height. Generators: distinct senders and recipients; one merchant at 10%, 40% and 90%; one sender with long seq
  chains; duplicate intents; registrations followed by payments to the new account in the same block; session grants
  hitting their limits; rotations and revocations; a transfer to an account whose leaf was absent, then that
  account's rotation, in one block; withdrawals (claim sequence, settle queues, open-vault active set);
  refusals for balance; malformed and unauthenticated bodies; governance, issuer (freeze, pause) and KYC barriers in
  mid-block; blocks at the outcome cap; the queue tail at `Long.MAX_VALUE`. The D13 append-at-merge change runs
  against the existing standalone goldens. Attempts that abort and retry publish only the kept attempt's diagnostics.
- **V3 Fault parity.** Injected store failures, guard rejections, budget overruns, verifier exceptions, pool
  rejections and interrupts during speculation, commit, the parallel flush, prefetch and the admission pre-pass: the
  block's verdict (valid or invalid) and, when it succeeds, its outputs equal serial; a local failure is not a verdict
  (D7), so a parallel attempt may recover in the same round where a serial node retries at the next; JVM-fatal
  errors propagate; after every exit no worker or prefetch fill is still running (D4 step 5, D6).
- **V4 Replay.** Apply a corpus with every parallel setting on, restart with `threads=0` and `mode=off`, replay from
  genesis: identical roots (I2); and the reverse.
- **V5 Cluster.** §9 step 2, including restart and catch-up of a node under other settings.
- **V6 Probe.** The block-burst probe reports, per step: apply, flush, admission and coordinator time per payment,
  prefetch hit rate and cold-read time, re-execution share, and the D16 gate metric.
- **V7 Flush and admission parity.** M1b: the D14 gate. D9.1: random pools (including topic-registry commands, framed
  protected writes and replayed statements) selected with and without the pre-pass give the same list, order and
  pool removals.

## 12. Milestones

- **M1 — Overlay, then prefetch.** Two PRs. The overlay (the block-burst §3 design; its implementation PR has no
  prefetch). Then prefetch, a separate PR: `CandidateState.prefetch` with the concurrent read cache and the
  flushed-value layer (D6), `AppBlockExecutionContext.prefetch` and its call from the payments driver with the D13
  predicted keys, and the D11 pool. Gate: buffered against incremental root parity over the conformance corpus and
  random put/delete/get sequences with mid-block `stateRoot()`, **with prefetch on**, including a cached absence
  followed by a put and a cached presence followed by a delete across a flush; apply, rollback, replay and restart
  parity on a local cluster; probe ≤ 28 nodes written and ≤ 0.30 ms apply per payment.
- **M1b — Parallel flush.** The CCL `applyBatch` (cardano-client-lib PR #764, merged 2026-12-08) and its use in `MpfCandidate`'s
  flush. Gate: D14's two parity gates, V3, probe flush time. No runtime serial recheck; minority-first rollout and
  `threads=0` (§9).
- **Parallel admission (D9.1).** Engine-only. Gate: V7, V3; rollout as M1b.
- **Measurement.** V6 on the probe and a WAN run after the three steps above. Output: the D16 gate metric, the
  throughput, p50 and p99 latency, CPU, and the commit and consensus share. It decides whether M2 starts.
- **M2 — Framework executor (gated).** D2–D4, D6's `concurrentReader`, D7, D8, `shadow` mode, the conformance parity
  mode. Gate: V1, V3, V4 on a reference machine.
- **M3 — Payments opts in (gated).** D13. Gate: V2, V5, V6.
- **M4 — WAN qualification.** §9 step 3 on the WAN cluster, against the measurement step's baseline; the end of
  the executor's mandatory serial voters. It decides Q3.

*Status (r7).* **M2 and M3: implemented (PR #169, #170), experimental, `mode` off by default.** M2 passed V1 (4,000
seeded scenarios, plus 48 on real MPF candidates), V3 and V4; M3 passed V2 (`AssetPaymentsExecutorParityTest`, mode
off against on at 2, 4 and 8 threads, three seeds, a restart and every V2 generator, diagnostics included) and V6 on
the laptop (§10). V5, the 4-node devnet cluster, is not recorded in either PR. **M4 is not started.**

*Status (r8).* **V5 passed** on PR #170's head `73e5eb4aa` (2026-12-10): a 4-member asset-payments chain (threshold
3 of 4) on a DevKit L1, every node on a different executor setting (off; shadow at 4 threads; on at 8 threads; on at
4 threads with `min-run` 16). 81,820 messages finalized in 521 blocks (507 with 64 or more messages), including hot
merchant load, registrations, session grants and session-signed transfers, and a governance hold and resume
mid-load. At five checkpoints every node had the same state root, block hash, messages root, profile, genesis and
capability-manifest digest; certificates carried 3 signatures, proofs matched, and the final L1 anchor covers
height 521 on all nodes. The executor engaged on the `on` and `shadow` nodes with 0 aborts, 0 serial retries and 0
divergences; the shadow node checked 522 blocks with 0 mismatches and no node tripped. Two nodes restarted under
other settings (on to off, off to on) and caught up with parity. About 30% of tasks were re-executed (recipients
reused as senders, one hot key). M3's gate (V2, V5, V6) is met; **M4 is still not started.**

## 13. Risks

| Risk | Mitigation |
|---|---|
| A machine breaks D3 (hidden state) and still opts in | V2 parity in the conformance harness for every machine that opts in; shadow mode; D8 |
| A machine swallows a view refusal | the D3 latch, checked by the coordinator |
| A deterministic bug certified by an all-parallel quorum | executor: serial voters in every quorum through M4, then the gates, V4 replay, D8 and a permanent shadow member (exit-bearing chains may keep serial voters, §9); M1b, prefetch, D9.1: parity gates and minority-first rollout |
| An `applyBatch` edge case (root collapse) gives another root | D14 gate; serial fallback below two children |
| Abort storms (frequent D7) double the cost | abort count is a metric; `mode=off` |
| Pool threads compete with consensus, gossip and RocksDB threads | one bounded pool, `min(8, cores/2)`, settable per node (D11) |
| Memory: speculative outputs and read sets per run | ≈ 5 keys and a few hundred bytes per message; bounded by `block.max-messages` |
| The overlay's sealed layers grow with barriers | layers are merged at the next flush; runs below `min-run` are serial |

## 14. Open questions

- **Q1 (closed in r2).** M1b lands before M2, and M2 is gated (D16).
- **Q2 (closed in r2).** CCL owns the batch update (D14); a separate upstream PR (cardano-client-lib PR #764, merged 2026-12-08).
- **Q3** Bound-checked commutative credits for merchant-shaped load (and for a future fee), only if M4 shows the need.
- **Q4 (closed in r4).** `mode=on` is never the default; it is opt-in per node (§9).
- **Q5** Parallel cascades for `declarative-composite` chains, one task per root message, are left for a later ADR.
- **Q6** The WAN `tp load` shape (how many senders and recipients, and how skewed), to calibrate `c`.
- **Q7 (closed in r2).** Hardware: the laptop is a 16-core M4 Max; `benchmark-vm` has 32 vCPUs for three nodes
  (§1.2, §10); the pool is bounded by D11.

## 15. Alternatives considered

- **Declared access sets alone (4.1).** Rejected: unsafe if wrong, state-dependent for payments, and no help with
  hot keys.
- **Multi-version Block-STM (former D5).** Not planned: more complex, needs abort checks against inconsistent reads,
  and per-message execution is a small share of the cost; it could replace D4 behind the same SPI if ever needed.
- **Proposer hints in the block (former D10).** Rejected: members compute predictions themselves from the block and
  base state, so hints would change the block format, need a version and validation, and buy nothing.
- **A per-node conflict back-off (former D12).** Cut: `min-run` and predicted-dependent routing cover it without
  another adaptive state.
- **Framework-computed subtree roots for the flush.** Rejected in favor of the CCL batch update (D14), which keeps
  trie logic in one place.
- **Making the used-intent queue commutative by changing its key layout.** Rejected: a state-encoding change that
  needs versioning; the append at merge (D13) gives the same bytes without one.
- **Conflict-aware reordering by the proposer (D9.2).** Rejected: changes outcomes and fairness.
- **Each machine its own parallel scheme.** Rejected: every machine would reimplement validation, fallback and
  parity, and the framework could not offer D7, D8 or D11.

## Revision history

- **r1 (2026-12-08):** first draft.
- **r2 (2026-12-08):** responds to the design review (Fable: approve with changes). New D16: M1 (overlay and
  prefetch), M1b (parallel flush), parallel admission, measurement, then the executor only behind a gate; Q1 closed.
  D14: CCL owns `applyBatch` in `MpfTrie.Impl` (per-nibble subtrees, serial fallback, per-subtree buffers merged in
  nibble order), a separate upstream PR pending approval; root-collapse parity gate; Q2 closed. §10 recomputed for
  the real hardware as one table; Q7 closed. D11: one pool of `min(8, cores/2)` for flush, prefetch, admission and
  executor. D13: the used-queue append happens at merge in both modes. D3.6: a commit-only key may affect only its
  hook's own writes; D3 refusal latch checked by the coordinator. D8: the proposer re-applies serially after a failed
  round. D9.1: checked that the topic judge's machine message does not depend on `statementsInBlock`; the pre-pass
  judges with an empty set. §9: serial voters in every quorum until full rollout, then one permanent shadow member.
  D6: concurrent read cache; no overlay writes during a run. Cut: D5, D10 and D12 to §15 or withdrawn; §7.4, D15,
  Q3 and Q5 to one sentence each.
- **r3 (2026-12-08):** folds in the second review round (Fable: accepted, with three P2s and three P3s; Codex: yes,
  with fixes). D6: flushed keys stay shadowed by a sealed value layer above the read cache, tombstones included;
  prefetch is joined or cancelled before every flush and discard; the driver reaches prefetch through
  `AppBlockExecutionContext.prefetch`, an API and driver change in M1's separate prefetch PR. D14: partition by the
  first nibble of `Blake2b-256(key)`, hashed once, children updated from depth one; the fallback is decided after the
  subtree updates from the surviving children, discarding the batch result; `threads=0` keeps the per-key loop; the
  gate is root, reachable-node, proof and enumeration parity against the loop, and full node-set parity only between
  caller-only and pooled `applyBatch`. D8: the mismatch rules and trips cover every `threads>0` step and trip to
  `threads=0`. §9: a serial voter is `threads=0` with a `mode` other than `on`, counted by the path used for its
  vote, with a serial-flush override for shadow comparisons and D8 retries; the honest-serial-voter assumption is
  stated, with `n − q + f + 1` for Byzantine tolerance; a certified divergence is described; I2 and I7 are qualified
  after full rollout. D4: the hook merges through a tracking writer and everything it writes joins `dirty`; poison is
  checked first and always aborts; a verifier exception invalidates a speculative result; every exit joins the
  workers first; a hook's `stateRoot()` is refused while workers run. D7: deterministic invalidity, local retryable
  failure and JVM-fatal errors are separated, with the same policy on both paths. D9.1: the pre-pass judge result is
  reused and only the statement hash is re-checked. D11: the calling thread takes part and is counted in `threads`.
  D13: the used-queue append is built against live meta in the intent's private staging buffer before anything is
  published (tail at `Long.MAX_VALUE` drops the intent whole); diagnostics are buffered per block attempt. D3: both
  views return the same `committedHeight()`. §1.3 separates stateful check collection from pure verification. P1,
  P14, V2, V3 and the M1 gate extended; the `AppStateReader` citation fixed.
- **r4 (2026-12-08):** applies Fable's acceptance edits and rulings on Codex's r3 review. §9: M1b, prefetch and D9.1
  need no serial voter (parity gates, minority-first rollout, `threads=0`); a serial voter is `threads=0` or
  `mode=shadow`; the executor keeps a serial voter in every quorum only through M4, then rests on the gates, V4, D8
  and a permanent shadow member; a certified divergence needs the certifying release and settings to replay, and is
  reconciled by a governance decision (no mechanism here); an anchored root frozen by exit mode is the residual risk;
  exit-bearing chains may keep serial voters. Q4 closed: `mode=on` is opt-in per node, never a default. D4: `dirty` is
  the key set of the candidate's mutable layer opened at freeze, so writes by any path count; the tracking writer is
  gone (D2, D6, §8.1). D6: prefetch is stopped and joined before every flush and discard. D7: block-level
  re-application only with the executor; `applyBatch` falls back to the per-key loop inside the flush; a pre-pass
  failure is recomputed by the ordered loop; a local failure in a parallel attempt goes to the immediate serial
  attempt, one in the serial attempt is retried at the next round. §3 item 5: a local failure is not a verdict. D8:
  executor only. D13: predicted-dependent intents keep the ahead-of-time batch; the merge moves to the commit hook.
  I2, I4 and I7 reworded (I7: the exit amount depends on root correctness like every balance); §12 and the §13 risk
  row aligned.
- **r5 (2026-12-08):** Codex's r4 review. D6 adds `CandidateState.writtenSinceFreeze(key)`, through which D4 reads
  `dirty`, so writes by any path count. V3 checks verdict parity for valid and invalid blocks only; a local failure is
  not a verdict. Audit row P6 matches D13's retained ahead-of-time batch. The notation line lists Q4 as closed.
- **r6 (2026-12-08):** D11 records the M1b implementation's conservative defaults (`threads` default 0,
  restart-required, capped at the processor count; admin-API switching deferred) and the fallback metric.
- **r7 (2026-12-10):** records M2 (PR #169) and M3 (PR #170) as shipped, and PR #168's node verdict memory, in
  "As shipped (r7)" notes; no decision is renumbered or rewritten. D2: `TaskView` (`invalidateSpeculation()`),
  commit-only keys by prefix, `attempt()` and `onAttemptKept`, forwarding through the plugin wrappers and the
  facade's callback scope on workers. D3: carve-out from rule 1 for a pure, content-keyed verdict memory. D4: a
  hook's `stateRoot()` refused for the whole run; task views expire when the task returns; a speculative exception
  aborts only with clean reads; run-owned read-ahead; the sealed layer is a copy. D6: frozen reads fill the read
  cache, bounded at 64 MB per candidate. D8: shadow never trips; the trip is per node and also makes admission
  serial; the proposer recheck runs after the view is installed; members and catch-up publish diagnostics only after
  the recheck. D11: no executor below 2 pool threads; `mode` and `min-run` restart-required; the cost of a very low
  `min-run`. D13: signatures through the node memory, no coordinator-bound map; no predicted keys and no read-ahead
  under the executor; diagnostics buffered per attempt, verification replays suppressed; one `decideIntent` /
  `mergeIntent` path. D16 and §10: the WAN run-6 gate result and the laptop measurements. Rows P6 and W3 updated;
  §8.1 and the status line aligned. §12: M2 and M3 implemented, experimental, off by default; M4 not started.
- **r8 (2026-12-13):** records the V5 devnet cluster PASS on PR #170's head `73e5eb4aa` (4 members, mixed executor
  settings, 81,820 messages in 521 blocks, parity at five checkpoints, 0 divergences and 0 shadow mismatches,
  restart and catch-up under other settings) in a §12 "Status (r8)" note. No decision changes.
- **r9** (2026-12-13): Accepted by the maintainer. Implemented by #169 (M2) and #170 (M3), experimental and off by default; M4 not started.
