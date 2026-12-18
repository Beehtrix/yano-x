# App Chain — Consensus & Internals Guide

How the app chain works end to end, at the level a developer needs to extend
it, debug it, or audit it. Companion docs are the
[core app-chain guide](appchain/README.md), the
[plugin query/domain API contract](APP_CHAIN_PLUGIN_QUERY_AND_DOMAIN_API.md),
and the core ADRs under `adr/app-layer/`.

Code pointers refer to the [framework modules](../framework):
[`AppChainEngine`](../framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/AppChainEngine.java)
for consensus, [`framework/api`](../framework/api/src/main/java/org/yanoproject/x/framework/api/appchain)
for SPI and codecs, and
[`OrderedLogStateMachine`](../framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/OrderedLogStateMachine.java)
for the built-in machine. Its transition logic is
[`OrderedLogKernel`](../framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/transition/OrderedLogKernel.java).

---

## 1. Architecture map

```
                    one Yano node
┌───────────────────────────────────────────────────────┐
│  Cardano L1 (sync / relay / block production)         │
│      │  L1 events: blocks, slots, rollbacks           │
│      ▼                                                │
│  AppChainManager  ── one per node ────────────────────│
│   │  shared INBOUND transport (appmsg, protocol 100)  │
│   │  shared catch-up server  (protocol 103)           │
│   │  per-chain dispatch by chain-id                   │
│   ▼                                                   │
│  AppChainSubsystem ── one per chain ──────────────────│
│   ├─ message pool (admission, backpressure)           │
│   ├─ AppChainEngine (consensus, single-threaded)      │
│   ├─ AppLedgerStore (RocksDB: blocks, MPF, indexes)   │
│   ├─ AppStateMachine (your application logic)         │
│   ├─ MemberGroup (static or governed membership)      │
│   └─ anchor services, observers, sinks (optional)     │
└───────────────────────────────────────────────────────┘
        ▲ outbound app-peer connections: per chain
          (transport.mode=shared rides the L1 upstream session — one TCP
           connection per peer pair — with dedicated dials as fallback)
```

- **One inbound front, many chains.** All app-message agents share protocol
  id 100, so a session cannot carry one agent per chain. The manager installs
  ONE gossip agent scoped to the union of hosted chain ids and dispatches
  every verified envelope to the owning chain. Outbound connections are
  per-chain (each chain has its own peer list). The union transport is
  permissive (max of all chains' size/TTL limits); each chain's own limits
  are re-applied per message — with one carve-out: bodies on reserved `~`
  topics may be as large as `block.max-bytes`, because a full proposal, a
  re-proposal or the answer to a `~consensus/need-full` request carries a
  whole serialized block. A fresh proposal is normally compact: block header,
  message ids and inline L1 inputs only (§4.1.1).
- **Everything per-chain is independent**: ledger, state machine, member
  set, sequencer mode, block cadence, anchor policy. Chains share only the
  node's networking and its L1 view.
- **The engine is a serial event loop.** All consensus entry points — the
  propose tick, inbound `~consensus/*` messages, catch-up batches — hop onto
  one single-threaded executor per chain. There is no locking inside the
  consensus logic; ordering is the concurrency model.

## 2. Message lifecycle

```
submit (REST / SDK / gossip)
  → local submit: this node must be a member at the next height (else 503)
  → envelope auth: Ed25519 signature by a member now or in a scheduled
     epoch, message-id integrity
  → transport limits: size (chain max-message-bytes), TTL cap; expiresAt 0 is
     refused on non-durable topics, and an envelope that expires before the
     committed tip's time is refused (E1 would refuse it in every later block)
  → local sequenced submission: validateForBlock(next height, committed snapshot)
     on a provisional envelope (final topic/body/expiry; no seq or signature yet)
                                 ← declared application rejection = 400
  → in one short ordered step: take the next own sender-seq, sign, pool
     (backpressure: full pool = 429 + counted gossip drops), queue to every
     app peer — so own messages are pooled and gossiped in sender-seq order
  → gossip to app peers (dedup by message-id)
  → proposer selects into a block  (applies the follower checks at the
     candidate height; drops: finalized dupes, invalid/expired/non-member,
     stale sender-seqs, machine-rejected; keeps pooled: senders whose epoch
     is scheduled but not active yet; revalidates at actual candidate
     height/state; ~system topics bypass ordinary application admission)
  → consensus round (§4)          ← the only place messages become canonical
  → finalized: indexed by id/topic/sender, applied to state, streamed to
     SSE/webhooks/Kafka, provable via MPF, eventually anchored to L1
```

Two distinct rejection tiers exist by design (§8.2): *admission* keeps junk
out of blocks (node-local, fast, can be re-tried), while *apply* is
consensus-enforced and never rejects — a finalized message that violates a
business rule is a **deterministic no-op** on every member.

A node numbers its own messages only after admission and pools and relays them
in that order; each link to a peer keeps that order. If a slow admission could let seq N+1 be pooled before N, the
proposer could finalize N+1 first and the replay floor would then drop N,
although its submitter already had a 202 (ADR-008.1.1, I1.2a). Every node also
marks seen, pools and relays an inbound message under a per-sender lock, so it
pools and relays one sender's messages in the order it first saw them (I1.2c).
Across nodes, gossip is still best-effort: with three or more members a
receiver can see one sender's messages out of order, and a link or a full pool
can lose messages. The node that answered 202 therefore watches its own
messages: when a later message of its own is finalized first, it signs the lost
one again under a new seq and keeps an alias from the old id (I1.2b). None of
this changes block validity; a re-sequenced message is an ordinary envelope.

The early application callback applies to local submissions on every sequenced
machine, not inbound gossip or explicit diffusion-only mode. **202** is only a
local acceptance acknowledgement; unexpected callback failures produce generic
**503**, and submissions at the local pool limit remain **429**. See the
[submission API contract](appchain/submission.md) for safe rejection codes,
snapshot lifetime, and retry semantics.

## 3. Block anatomy

`AppBlock` fields (CBOR, `AppBlockCodec`):

| Field | Notes |
|---|---|
| `version` | block format version (3) |
| `chainId` | chain identity |
| `height` | genesis = 1 |
| `consensusContextDigest` | commits genesis, membership, quorum, and consensus/observer profiles |
| `view` | certified-consensus view at this height |
| `prevHash` | 32 zero bytes at height 1 |
| `l1Slot`, `l1BlockHash` | the stable L1 reference (§6), 0/empty when disabled |
| `timestamp` | millis stamped by the proposer as `max(localNow, parent.timestamp)` — the ONLY time a state machine may use. Every block's timestamp is ≥ its parent's (block validity, re-checked on catch-up), and a member votes for a fresh proposal only if it is at most `block-time.max-forward-skew-ms` (consensus profile, default 5,000, at most 600,000) ahead of its own clock; a re-proposed prepared value keeps its timestamp (ADR app-layer/039 D12). Opt-in: with `block-time.max-backward-skew-ms` set (1,000..600,000; unset or 0 = off, the default), a member also refuses a fresh proposal more than that far behind its own clock, with the same prepared-value exemption (ADR-059 framework addition 8). The setting joins the consensus profile only when set, so chains without it keep their profile bytes and digest |
| `messagesRoot` | binary blake2b-256 merkle root over the ordered **message ids** (odd width duplicates the last node; empty list = 32 zero bytes) |
| `stateRoot` | MPF root AFTER applying this block (§7) |
| `messages` | the full ordered message envelopes |
| `proposer` | Ed25519 public key |
| `justification` | empty in view 0; canonical `NewViewCertificate` in higher views |
| `cert` | finality certificate: `(scheme=ed25519, [(signer, signature)...])` |

**The block hash covers the header only** — blake2b-256 over
the v3 consensus identity, value fields, proposer, and justification digest.
Messages are bound via `messagesRoot`, history via `prevHash`; only the cert is
outside the hash, so it can be attached with `withCert`.

## 4. The consensus round

Consensus messages are ordinary signed envelopes on `propose-compact`,
`propose`, `need-full`, `repropose`, `prepare`, `prepared`, `commit`,
`timeout`, `new-view`, and `cert` topics under `~consensus/`. Votes and certificates use canonical, bounded CBOR and
domain-separated signatures.

### 4.1 Proposing

Every member ticks every `block.interval-ms`; the framework computes the same
leader from committed context on every node, so only that member proceeds:

1. If a round times out, broadcast a durable signed timeout for the next view.
2. The framework derives the leader of each `(height, view)` from finalized
   data and the committed consensus profile, identically on every member: in
   the `fixed` mode by the sticky view (§6.1), in the `rotating` mode from the
   consensus context and the parent block hash (§6.2). A custom sequencer mode
   decides view 0 itself; every higher view uses the framework's rule.
3. Select the mandatory durable L1 prefix, then ordinary messages: cap by
   `block.max-bytes` (primary; the
   serialized block is trimmed to fit) and `block.max-messages` (backstop);
   apply the follower's per-message checks (§4.2 item 10) at the candidate
   height, judging expiry (rule E1, §4.2.1) at the candidate's own timestamp,
   which leads this node's clock when the parent does; an envelope stamped
   further ahead than `max-ttl-seconds` stays pooled for a later block;
   drop ids still in the dedupe set (rule E2), messages that fail those checks, stale
   per-sender seqs, and messages the state machine's `validate()` rejects.
   A message whose sender joins in a scheduled epoch stays pooled, without
   taking a slot, until the sender is a member at the candidate height.
   Reserved `~` topics bypass application admission — a state machine cannot
   veto governance or consensus traffic.
4. Build and **apply locally** to compute the real `stateRoot`, persist the
   `(height, view, blockHash)` prepare lock, broadcast the compact proposal
   (§4.1.1) and PREPARE.

No pending messages → no block. An idle chain produces nothing.

When a block commits while messages are still pooled, the view-0 leader of the
next height runs these steps from the commit instead of waiting for its next
tick (`block.propose-on-commit`, node-local, on by default). It waits until
`block.min-interval-ms` after the committed block's timestamp, at most
`block.interval-ms` in all; the minimum defaults to `block.interval-ms`, and `0`
proposes back to back. The minimum applies only to this commit path; the fixed
tick ignores it. A lightly loaded chain therefore keeps about one block per
interval, and a block cycle longer than the interval is followed at once instead
of at the second tick. Each block stays bounded by `block.max-bytes` and
`block.max-messages`. This is only timing: members apply the same checks to
the proposal whenever it arrives. No rule depends on the time since the parent
block: a timestamp may equal its parent's, the skew bounds compare it with the
voter's clock, and the L1 reference may repeat its parent's. A member that receives
the next height's proposal before it has committed the current one holds it
and handles it again as soon as that height commits, by consensus or by
certified catch-up. A fresh proposal that is only past the voter's
forward-skew bound (its parent was stamped by a faster clock) is retried within
the bounded proposal retry, re-checking the bound each time, instead of being
dropped. The leader applies the same bound to its own fresh block against its
own clock before it gathers inputs or signs anything; if its clock has stepped
back behind the parent's stamp, it does not propose until the clock catches up.

### 4.1.1 Compact proposals (ADR-070)

A fresh proposal goes out in **compact form** on `~consensus/propose-compact`.
It is the only proposal format; there is no setting that turns it off. Members
already hold almost every message of the block, because the messages were
gossiped to every member before the leader selected them. The compact form
therefore carries:

- the block header, proposer and justification, which fix the block hash, so a
  member knows `(height, view, blockHash)` before it holds any body;
- every message id and its size, in block order;
- a digest over every message's signature bytes, so exactly one full block
  matches the proposal and the rebuild is byte-exact;
- inline, the messages members cannot have from gossip: the leader's L1
  inputs and observation results, and any other message its own pool does not
  hold.

The leader sends the full block on `~consensus/propose` instead only when the
compact form would not be smaller: a block whose messages would all be inlined
anyway, such as a block of only the leader's L1 observations, where the ids,
sizes and digest would only add bytes.

A member that receives a compact proposal:

1. runs the checks that need no bodies (height, leader, `prevHash`,
   `messagesRoot` recomputed from the ids, the size and count limits);
2. rebuilds the block from its own durable copies and its pool, looking again
   every 50 ms while bodies are missing;
3. once the block is complete, judges the rebuilt bytes on the unchanged path
   of §4.2, so a compact proposal is accepted exactly when the same full
   block would be.

A member still missing bodies after the gossip wait floods one
`~consensus/need-full` request `[height, view, blockHash]`. The wait is
`block.compact.gossip-wait-percent` of the current round timeout (default
25, range 0–100), counted from the proposal's arrival. The member asks at once
when a body it holds has different signature bytes from the ones in the
proposal's digest. The proposer answers each `(height, view, blockHash)` at
most once, with the full proposal. The setting is node-local; members may
use different values.

Re-proposals after a view change (§4.4) always carry the full block. A
member's vote lock on a compact proposal stores the compact envelope and the
full block bytes together, so the value survives a restart.

Compact proposals change the wire format. Upgrading a chain from a build
without them is a stop-all cutover (§8.4): stop every node,
upgrade them all, start them again. Before a downgrade below this build, stop
every node and run `appchain cutover downgrade-check --store <dir>` on each
store; it exits 2 while a compact vote lock is outstanding above the tip.
Counters are in each chain's status under `sequencer.compactProposals`
(`sent`, `received`, `rebuilt`, `bodiesMissing`, `needFullSent`,
`needFullAnswered`, `formatFallbacks`, `rejected` and others), and in the
`yano_appchain_compact_*` metrics.

### 4.2 Follower validation — every check, in order

A member votes for a proposal only after ALL of:

1. decodes as a block (a compact proposal is first rebuilt into one, §4.1.1);
   height not already finalized;
2. height is exactly `tip+1` (a block from the future is *deferred* and
   retried, not dropped — the transport never re-delivers);
3. `block.proposer == envelope sender` (proposer authenticity);
4. the framework accepts this leader for the block's height and view;
5. `prevHash` equals the local tip hash;
6. `messagesRoot` recomputes from the message list;
7. serialized size ≤ `block.max-bytes` (counted + rejected loudly);
8. the L1 ref is monotonic and consistent with the node's OWN L1 view
   (§6.3) — mismatch rejects, "proposer slightly ahead" defers;
9. every `~l1/*` observation message re-derives from the node's own L1
   stream (fail-closed);
10. every message: valid message-id, rule E1 at the block's own timestamp and
    not in the dedupe set (rule E2, §4.2.1), also unexpired on this voter's
    clock (an extra vote filter, not a validity rule), member-signed
    (membership evaluated **at this height**), body ≤ `max-message-bytes`;
11. per-sender seqs strictly increasing above the finalized floor (when
    `message.enforce-sender-seq` is on);
12. no conflicting prepare lock in this view and no newer durable lock;
13. **independent re-execution**: the follower applies the block itself and
    requires byte-identical `stateRoot`.

Then and only then: persist the prepare lock and broadcast a domain-separated
PREPARE. Check 13 is the heart of the system — *state is never trusted,
always recomputed*. A nondeterministic state machine stalls its chain right
here.

### 4.2.1 Envelope expiry and the dedupe set (ADR-071 D5)

Expiry is a block-validity rule that reads only the block header and the
consensus profile, never a clock:

- **E1.** With `ts = floor(block.timestamp / 1000)`, every envelope on a
  non-durable topic must have `expiresAt >= ts` and
  `expiresAt - ts <= max-ttl-seconds`. The comparison is in whole seconds and
  the subtraction runs only once the first bound holds, so it cannot
  overflow. A block that breaks E1 is invalid on every path that builds or
  accepts it: the proposer's selection, fresh votes, re-proposals (which keep
  the origin timestamp), compact rebuilds (judged on the fresh-vote path),
  catch-up and replay. `max-ttl-seconds` is part of the consensus profile and
  must be positive.
- **E2.** A finalized non-durable id stays in the dedupe set until a block
  with `ts > expiresAt` is finalized; from that block on E1 refuses the id.
  The set is retained by block time, independent of height windows (proof
  pruning, body retention), is committed atomically with each block in its
  own column family (`app_envelope_dedupe_v1`, never in a root), and travels
  with snapshots and resyncs. A block carrying an id in the set is invalid.
- **Durable topics** are exempt from E1, keep their own replay domains, and
  their ids stay in the set forever (low rate). They are exactly the
  framework inputs stamped `expiresAt = Long.MAX_VALUE`: `~l1/*` L1
  observations (the mandatory prefix, identified by the observation bytes),
  `~obs/result/v1` observation results and `~obs/tick/v1` ticks (each in its
  own sender-seq domain). Every other topic a block can carry is non-durable.

### 4.3 Finality

Any member holding the round aggregates PREPARE votes. At `threshold`, it
persists and broadcasts a `PreparedQC`; members then sign COMMIT. At a COMMIT
quorum, the holder assembles `FinalityCert`, commits, and broadcasts `cert`.

Cert verification never trusts the sender: the scheme must be Ed25519, and a
certificate is rejected as a whole if any signer is not a member at that
height, any signer appears twice, or any signature fails over the
commit-domain digest. The count of distinct valid signers must reach the
threshold at that height.

A block is **APP_FINAL** once committed with a threshold cert — via own
votes, a received cert notice, or catch-up (§8.1). The ledger is
append-only; there is no rollback path below finality.

### 4.4 Timeouts and partial rounds

A timeout never deletes a lock. A quorum of signed timeout records forms a
`NewViewCertificate`. When it carries a PreparedQC, the next leader sends
`~consensus/repropose` = `[target-view, NewView, block]`: the **exact origin
bytes** of the highest prepared value, from its stored prepared value or its
vote-locked envelope (ADR-068 D3). The block keeps its origin view, proposer
and justification, so the value keeps its one block hash; the round votes in
the target view, and the finality certificate (scheme 1) records that
certifying view. A leader that holds neither copy proposes nothing and times
out. Without a PreparedQC the leader may build a fresh value.

Sizes (ADR-068 D11): a fresh proposal is at most `P - R(n)` bytes (`P` is
`block.max-bytes` minus the certificate headroom, `R(n) = n * (9216 + 48) + 64`
the NewView reserve), so a re-proposal fits `P + 64`. A chain refuses to start
when `P - R(n)` leaves no room for one maximal message and its NewView
(`REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET`), for its membership and every
scheduled epoch. Timeouts back off exponentially within configured bounds.

## 5. Vote locks — the safety core

Before PREPARE, a member persists `(height, view, blockHash)`. It never prepares
two values in one view or moves a lock backwards. PreparedQCs and their complete
values are also durable across restart and must cross every higher view.

There is no stale-lock deletion endpoint. Expired proposals recover only via a
quorum-certified higher view; L1-invalidated prepared values quarantine rather
than unlock.

## 6. Sequencer modes and membership

Each chain selects its sequencer with `sequencer.mode`: `fixed`, `rotating`,
or the id of a sequencer-mode plugin. A chain that sets only
`sequencer.proposer` uses `fixed`. Membership is selected with
`membership.mode`: `static` (the default) or `governed`. Both keys sit under
the chain's `yano.app-chain` block (for example
`yano.app-chain.chains[0].sequencer.mode`).

### 6.1 Fixed: the sticky view (ADR-073)

`sequencer.proposer` names the fixed proposer F, the preferred leader. The
sequencer mode and F are part of the chain's consensus profile (ADR-016), so
every member must be configured with the same mode and F, and F is fixed for
the chain's life: a member configured otherwise refuses its retained store and
takes no part in the chain.

Each height `h` has one leader order `P(h)`, a permutation of the sorted member
list `M(h)`, and view `v` is led by `P(h)[v mod n]`:

- The **sticky leader** `s` is the proposer recorded in the header of block
  `h − 1`, or F at height 1 and whenever that proposer is no longer a member
  at `h`.
- `P(h)` is `M(h)` rotated to start at `s`.
- At every **hand-back height** (`h mod 1024 == 0`) with `s ≠ F`, F is moved to
  the front: F leads view 0 and `s` view 1.

While F is healthy it proposes every block, so `s = F` and the rule is the
classic one: F at view 0, then the next members in canonical order. If F cannot
complete a round, a quorum-certified timeout advances the view and the next
member in `P(h)` proposes; it is recorded in that block's header and so leads
view 0 of the following heights. The chain pays one view change when F fails,
not one per height. F gets a scheduled opportunity to take leadership back
every 1024 heights (a protocol constant); if it is up, caught up and has work
there, it proposes at view 0 and is the sticky leader again. A failed
opportunity costs one round timeout. F (or any member) also becomes the sticky
leader at once by winning a later view at any height. No configuration change
or lock deletion is needed. The leader is not part of any vote, block hash or
certificate: a disagreement about it could only stall a view, never fork.

Historical blocks (catch-up, and the origin header of a re-proposed prepared
value) are judged by their certificates and justification evidence, not by the
leader rule, in every mode.

### 6.2 Rotating

The view-0 leader is derived from the committed consensus context and parent
block hash. Higher views advance through the canonically sorted member list.
This gives every member the same leader even when their newest L1 tips differ.
The L1 reference remains proposal data and is verified independently (§6.3);
it is not the leader clock.

Both fixed and rotating policies require a quorum to advance a failed round.
Choose a threshold that matches the stated fault model (§4), not merely the
number of normally-online nodes.

### 6.3 The L1 reference (both modes)

With `l1.stability-depth > 0`, every block carries an `(l1Slot, l1BlockHash)`
reference at least that many blocks below the L1 tip. Followers verify it
against their **own** L1 view: a fabricated ref is rejected fail-closed, a
ref slightly ahead of the local view is deferred and retried, and slots must
be monotonic across blocks. This pins app-chain history to L1 time — it is
what makes observation stability (user guide §5.5) and
anchor recency meaningful.

### 6.4 Proposer vs anchor leader (don't conflate them)

Rotation applies to the **proposer** only. The **anchor leader** — the node
with `anchor.enabled` that builds and pays for L1 anchor txs — is a separate,
fixed role that does not rotate (one thread UTxO, one fee wallet), and it is
not a trust point: script-mode advances require threshold member
co-signatures verified against each member's own ledger (user guide §5.1).
A rotating chain with anchoring therefore has a rotating proposer AND a
fixed anchor leader at the same time.

### 6.5 Membership epochs

Membership is either static config or **governed** (ADR 008.3): membership
changes are themselves finalized chain transactions requiring
threshold-many identical member commands. Internally the group keeps
*member epochs* — every consensus check above says "member **at height h**",
so blocks from before a rotation verify against the membership that was
current then. Governance commands ride reserved `~governance/*` topics
(which bypass state-machine admission) and their effects persist atomically
with the block that finalizes them.

Every epoch must be able to certify blocks. Each block's consensus context
pins `ConsensusQuorum(n, t, f)`, where `f` is
`consensus.max-byzantine-members` (default 0). It requires `2t − n > f` (any
two quorums share an honest member) and `t ≤ n − f` (a quorum survives `f`
silent members). A governed add, remove or set-threshold whose resulting
`t`-of-`n` breaks either rule is **void** at activation on every member: it is
logged and no epoch is appended, exactly like an out-of-range threshold. In
governed mode the admin endpoints (`admin/members/add|remove`,
`admin/threshold`) refuse such a change before submitting the command, with
`400 {"code": "MEMBERSHIP_QUORUM_INVALID", "error": …}`. Static mode applies
admin changes locally at the next height and refuses an invalid result with
the same coded 400. A static `members/add` or `members/remove` takes an
optional `threshold` applied in the same epoch, so a change such as 1-of-1 →
2-of-2 or 2-of-3 → 3-of-4 is one valid step.

An add keeps the current threshold, so with `f = 0` a 2-of-3 chain cannot add
a fourth member directly (2-of-4 fails `2t − n > 0`). Grow it in two governed
steps:

1. Set the threshold to 3 (3-of-3). Wait until that epoch is active: status
   `membershipActiveThreshold` reads 3.
2. Add the member. All three members must now approve; the result is 3-of-4.

Activation evaluates the epoch in effect at the activating height, so a
change approved before an earlier one takes effect is computed without it.
That is why step 2 waits. To shrink, run the steps the other way: lower the
threshold first when a removal would leave `t > n − f`.

**Anchor handoff (opt-in, ADR-059 D8b).** With `membership.anchor-handoff:
true` and `membership.anchor-handoff-gate: <id>` (both in the consensus
profile) an approved change does not append an epoch. It is persisted as one
pending handoff; the script anchor carries the pending set, and the epoch is
appended `activation-lag` blocks after the first finalized block for which the
selected gate (a `membership-handoff-gate` plugin contribution) reports an
L1-stable anchor output carrying exactly that set for that change. Gates are
deterministic functions of the finalized block and must bind the fact to the
change (for example anchor height ≥ the change's committed height). They must
also be total: return false on any block without the fact and never throw,
because the gate runs inside the block commit and a throwing or unloaded gate
fails it (fail-stop, as with a state machine). While a
handoff is pending, other changes are void; a governed cancel (op 3, naming the
committed height, current threshold) withdraws it. Startup fails without a
registered gate, a script anchor or L1 access. Script-anchor co-signing also
requires each member's UTxO view to resolve every input of the leader's body,
including the leader's fee and collateral inputs (see the user guide).

A joining node refuses local submissions with 503 until it is a member at
the next height (status `memberActiveForNextBlock`). Members already admit
gossip from it, and a message of its that reaches the pool early waits there,
outside block selection, until its epoch is active at the candidate height.
It still expires after its TTL, so an idle chain that does not reach the
activation height in time drops it.

### 6.6 Topic registry (ADR app-layer/039)

A governed chain can turn its topics into a registry: namespaces with owners,
per-topic writer policies, short-lived session keys and optional schemas,
enforced as block validity by every member. Static chains have no registry and
refuse `topics.mode: enabled`. With `mode: disabled` (the default) nothing
changes.

| Key (`plugin-settings`) | Default | Meaning |
|---|---|---|
| `topics.mode` | `disabled` | `enabled` seeds the registry while applying block 1 |
| `topics.creation.governance` | `true` | top-level names are created by a vote at the consensus threshold |
| `topics.creation.registrars.keys` / `.threshold` | none | comma-separated registrar keys, k-of-n |
| `topics.creation.open-claims` | `false` | first-come single-segment claims |
| `topics.unregistered-topics` | `reject` | `reject` or `open` for topics no entry covers |
| `topics.max-delegation-ms` / `topics.max-command-ms` | 3,600,000 / 604,800,000 | credential and receipt retention, at most 365 days |
| `topics.max-pending-per-entry`, `topics.max-entries`, `topics.max-entries-per-namespace` | 4, 100,000, 1,000 | registry bounds |
| `topics.activation-lag` | 10 | blocks between inclusion and activation |
| `topics.governance-window-blocks` | 600 | approval window of topic governance |

The YAML is a genesis seed: it is read only while applying block 1, so writes
and owner commands in block 1 are ungoverned (governance commands in block 1 are
already judged under the seed) and the seed governs everything from block 2. After that only committed
configuration counts; a restart with a different `topics:` block logs a warning
and changes nothing. Governance changes the configuration with a `GovConfigure`
command, and can enable topics on a running governed chain the same way.

- **Owner commands** ride `~topics/registry`, the one `~` topic ordinary
  submission accepts; they are owner-signed, checked against the committed
  registry at REST and gossip ingress, and judged again in the block.
- **Governance** rides `~governance/topics` through
  `POST …/admin/topics/governance` (privileged API key); each member submits its
  copy and the command applies at the consensus threshold, counted over current
  members. A member's approvals may be on an equal share of the 64 pending
  commands (64 ÷ members).
- **Writes** to a protected topic carry a frame (`topics.cddl`) with the
  writers' signatures or a session-key signature under an issuer's delegation.
  Machines receive the verified payload under the original message id
  (`TopicMessageView.of(message)` gives the writer); the block keeps the frame.
- **Reads and proofs**: `GET …/topics/config`, `topics/entries/{name}`,
  `topics/resolve?topic=`, `topics/schemas/{hash}`, `topics/receipts/{messageId}`
  and `topics/proof?topic=&height=` (`topic-policy-v1`, verified offline by
  `TopicPolicyProofVerifier`; heights from 2). Chain info carries `generationId`,
  which every signed statement binds.
- Changes activate at block heights, and the proposer makes no empty blocks:
  on an idle chain a pending change takes effect with the next message.

Authoring tools, client libraries and typed topic views are in `tooling/devtools` and `sdk/`.

## 7. State, the MPF trie, and proofs

Each chain's ledger is one RocksDB instance
(`<resolved yano.app-chain.storage.path>/<chain-id>/`) holding column families for
blocks, framework metadata, the message index, query indexes, and the **MPF
trie nodes** (Merkle Patricia Forestry — the same construction as Aiken's
`merkle-patricia-forestry`, so proofs are on-chain-verifiable).

The split of responsibilities:

- **The state machine and framework-authenticated keys share the trie.** Every
  `writer.put(key, value)` /
  `delete(key)` in `apply()` is an MPF entry — individually provable against
  the resulting root. The framework additionally writes reserved observation
  cursor keys before commit, so delivery progress is covered by the same root.
- **The framework owns everything else**: tip metadata, per-message and
  topic/sender indexes, per-sender replay floors, vote locks, governance
  epochs — all in RocksDB CFs *outside* the state commitment.
- **Per-height consensus records are bounded.** A member's vote lock, the
  locked proposal or re-proposal, the full block of a compact vote lock, the
  prepared certificate and value, and its own commit votes and timeouts (with
  the per-height timeout high-water mark) are read only at and above the open
  height (tip + 1): by recovery, re-proposal, need-full answers, the cutover
  report and plan and the resync sidecar export. The batch that commits
  height `h` removes those of height `h − 2`, so a member keeps them for the
  open height and the two newest committed heights. Each start also sweeps,
  in the background, any older records a ledger still holds.
- **One atomic batch per block.** `apply()` stages trie writes into a
  RocksDB WriteBatch; `commitBlock` writes block + tip + indexes + trie
  nodes + new root in a single atomic commit. A crash mid-block leaves the
  previous height fully intact.

`stateRoot` is therefore a pure, reproducible commitment to the state
machine's data — recomputed and byte-compared by every member on every
block (§4.2 check 13), committed on-chain by anchoring (user guide §5), and
queryable per key: `GET .../state/proof/{keyHex}` returns the value and an MPF
inclusion proof any independent implementation can verify against an
anchored root.

## 8. Catch-up, restart, snapshots

### 8.1 Catch-up (sync protocol 103)

Gossip never re-delivers: a missed proposal is gone from the transport. A
lagging member recovers through the dedicated block-range sync protocol —
every 5s it asks one connected peer for `tip+1 .. tip+50` and applies what
comes back through the same verification gauntlet as live consensus, minus
what no longer applies:

- height/prev-hash chain intact, messages-root recomputed;
- proposer must have been the deterministic built-in leader at that height and
  view (custom extension modes retain their own view-0 validation);
- L1 ref monotonic + consistent with the local L1 window (a ref ahead of the
  local view pauses the batch, it does not fail it);
- observations re-verified fail-closed; message signatures re-verified;
  rules E1 and E2 (§4.2.1) re-checked against the block's own timestamp (no
  clock is read);
- **the threshold cert is fully verified**, and the block is re-applied with
  a required byte-identical state root.

A certified block at a height with a local in-flight round supersedes the
round. If a peer is ahead but local progress stalls, an
`AppChainStalledEvent` fires (visible in status as `stalled`).

### 8.2 Restart semantics

Persisted (RocksDB, all atomic with their block): blocks + certs, tip
metadata, MPF trie + root, message/query indexes, per-sender floors, per-view
prepare locks, prepared certificates + canonical proposal envelopes,
membership epochs and pending governance. In-memory (lost on restart, by
design): the pending pool, active round aggregation (reconstructed from
persisted evidence), gossip
dedup/counters, pending anchor rounds.

Startup re-verifies rather than trusts:

0. the **cutover marker** beside the store (§8.4): an existing store without
   one is refused, and the marker must be this chain's, this member's and this
   configuration's — before RocksDB touches anything;
1. snapshot manifest signatures/hashes (if restoring) — before RocksDB
   touches anything;
2. ledger integrity: committed root equals the tip block's recorded root;
3. persisted membership epochs override static config;
4. **tip-cert verification**: the tip block re-hashes to the stored tip hash
   AND its cert carries ≥ threshold valid member-at-height signatures — a
   snapshot whose contents merely self-agree is rejected;
5. own sender-seq floor restored so a restarted member never reuses a
   finalized sequence number;
6. at or above the cutover target: the block at the target is the target
   block, and the reserve floor holds for the membership after the tip and
   every scheduled epoch (§4.4);
7. with L1 access, the persisted script-anchor identity's script hash equals the
   configured validator's (`anchor-profile.version`, `anchor.script.validator`),
   or startup fails: an existing anchor thread keeps its validator. The built-in
   validator hashes are golden-tested, so an upgrade cannot trip this check.

### 8.3 Snapshots

`POST .../snapshot` (body `{"path":"<fresh directory>"}`) produces a RocksDB checkpoint (hard links — cheap) with a
member-signed manifest binding tip height/hash, state root and member
epochs. New-member onboarding = copy checkpoint, verify manifest, start,
catch up the delta (user guide §14.3). The cutover marker is not part of the
checkpoint: copy the donor's beside the snapshot and write the new member's own
with `appchain cutover adopt` (§8.4).

### 8.4 The stop-all cutover (ADR-068 D7)

A release that changes consensus semantics cannot run beside the one before
it. Under the previous release, a recovered prepared value was rebuilt under a
new block hash, so a member that finalized the origin block and members that
later certified the rebuilt one could hold different blocks at one height.
This release never rebuilds; mixing the two could recreate that fork. Every
existing chain therefore moves in one stop-all cutover (user guide §14.5), and
the old release never runs again after the stop.

**The offline check** reads every stopped store read-only
(`appchain cutover report`) and plans over all of them (`cutover plan`). The
tool runs from the node's own `yano.jar`, so the build it records is the one
the node runs.

- **Target tip `T`**: the highest tip whose block carries a valid certificate
  for the membership at its height.
- **Classes**: (a) on `T`; (b) a strict prefix of `T`'s chain; (c) on a
  conflicting certified tip. Any (c) halts: a stranded member is repaired by a
  resync from a healthy member's snapshot, never automatically. A (b) member
  whose missing bodies every (a) store has pruned needs a snapshot resync too.
- **Legacy height**: a prepared certificate at `T + 1` that the old release
  left. The new release may resolve it only if every surviving commit vote at
  `T + 1`, on every store, names the block of the highest-view prepared
  certificate there, and some store holds its bytes. When a NewView carries
  that certificate, the leader re-proposes the value's exact bytes: the block
  may be up to `P` (the old fresh limit), so its re-proposal may need
  `P + R(n) + 64` bytes, which the transport limit, the inbound validator and
  the topic check admit until that height finalizes. Otherwise (the members
  holding the certificate are slow or down when the view changes) a fresh value
  may finalize at `T + 1` instead; that is safe, because the check proved no
  commit quorum ever formed for any other block. The marker's
  `legacyBlockHash` is informational. A commit vote for any other block halts
  the chain: abandoning a prepared value needs a consensus-context change. A
  prepare lock without a certificate is not checked; it can only cost a view.
- **Floor**: the membership after `T`, every scheduled epoch, and every
  member the legacy block's governed commands could add must pass the reserve
  floor.
- **Build**: every report names the same build, the planner's own.

**The marker** (`<storage>/<chain-id>.cutover.json`, version 1) sits beside
the store, outside the snapshot manifest's file set, and records `T` and its
hash, the member, the planned build, the floor inputs and membership after
`T`, the legacy height and its bound, and the pruning hold. A new store gets a
genesis marker (`T = 0`) when it is created.

**Voting below `T`.** Until its own tip is `T` and the block there is the
target block, a member sends no proposal, re-proposal, vote, prepared
certificate, timeout or NewView; it answers finality questions for heights it
has finalized and serves catch-up. A (b) member reaches `T` by certified
catch-up only, keeping its own store and its own consensus, vote-lock,
observation-journal and sink records, and votes from `T + 1`. While any member
is below `T`, every member holds body pruning at the lowest laggard tip; the
operator releases the hold once every member is at `T` or above.

### 8.5 Recovering a stranded member (ADR-068 §8)

A member that finalized a block the rest of the group never adopted is
*stranded*: its state is internally correct, but its tip hash is not the
group's, and it can no longer apply their blocks. This could happen with the
release before ADR-068 (a recovered value rebuilt under a new hash); a
stranded member is repaired by a resync from a healthy member, never
automatically.

**Detect.** Its tip stops at `h` while the others advance; its log repeats
`Catch-up block prev-hash mismatch at height h+1` and `Proposal prev-hash
mismatch`. Equal state roots do **not** rule a fork out: compare block hashes.

**The snapshot.** Taken from a healthy member: with the donor running,
`POST .../snapshot`; with every member stopped (the cutover's case (c), or a
(b) member that needs a snapshot resync), `appchain cutover snapshot` takes it
from the donor's stopped store. Both write the same manifest, built from the
checkpoint itself (§8.3), signed by the donor's key. `appchain cutover
verify-snapshot` checks a copy before its first start: signature, file hashes,
and the copy opened read-only against the manifest (height, tip hash, chain
id, state root, membership epochs, last anchor).

**The sidecar.** The snapshot carries the donor's own promises, which are not
this member's; the stranded member's own promises must survive the resync.
`appchain cutover export-sidecar` reads them from its stopped store, against
the snapshot, above the snapshot's tip, into a file beside the store
directory, outside the manifest's file set (`<chain-id>.resync-sidecar.json`).
The file records the snapshot's tip height and hash, and the fork height, the
first height where the member's blocks differ from the snapshot's:

- its `consensus_timeout_*` records (a member that timed out a view never
  commits in it, and resends that timeout's signed bytes rather than signing
  another), its `vote_lock_*` records (never two prepares in one view), and
  its prepared certificates and values and commit votes (the certificate it
  reports in its next timeout);
- its observation journal, bound to its own reporter key (never two reports
  for one round);
- its sink cursors, so its own consumers miss no block. The export refuses
  when a sink would resume below the snapshot's pruned bodies.

The export refuses a store that is neither forked from the snapshot nor
behind it: a member at or above the snapshot's tip on the same branch is not
stranded. On a chain that has already cut over, the remedy is a restart, or a
donor at or above its tip. During a stop-all cutover, leave the member
stopped and go on with report, plan and mark (it is on the target or a
prefix of it); if the donor's snapshot may predate a suspected divergence,
take one from a donor at or above this store's tip.

The offline snapshot refuses a signing key other than the member its store's
cutover marker names, since the signature decides own snapshot or donor's.
The check applies when the marker names a member and the store's tip is at
or below the marker's target; a genesis marker names no member.

**First start of the restored store**, in this order:

1. **verify** the manifest signature and every file hash before RocksDB opens
   the store;
2. **bind** the opened store to the manifest (tip height and hash, chain id,
   state root, membership, last anchor) and check the tip certificate;
3. **discard** the donor's records above the tip: its consensus and vote-lock
   records, its view at the open height, its observation journal, its sink
   and webhook cursors and its pending anchor round;
4. **import** this member's own records from the sidecar. A sink cursor
   resumes no later than the snapshot's tip and before the fork height, so the
   group's blocks are delivered again from there. A sidecar for another chain
   or member, or one exported against another snapshot (another tip height or
   hash), aborts the start; a restore with no sidecar logs a WARN naming the
   path it expected;
5. **write the verified marker**, forced to disk with its directory.

A restore of the member's own snapshot (the manifest is signed by its own key)
keeps every record in it and skips steps 3 and 4. An older own snapshot drops
the promises the member made after it was taken.

A member restarted without its view install (a resync deletes the donor's)
starts in view 0 at its open height. A vote lock there in a later view keeps
it from proposing a fresh value as leader: it times out like a follower until
the view catches up.

Steps 3 and 4 are one synchronous batch. A start that stops after the store
was opened but before the verified marker leaves files that no longer match
the manifest: the next start refuses with "A restore ... was interrupted".
The operator moves the half-restored directory to an archive path, copies the
snapshot into place again (the sidecar stays beside it) and starts again. A
half-imported store never starts.

**Success check.** For one height `k` at or above the old fork height, every
member's state proof at `k` names the same certified `blockHash`, and at
`k+1` the block's `prevHash` equals it; `appchain status` shows `members
agree`.

**With the cutover (§8.4).** A stranded member is case (c): the plan halts.
Resync it with every member stopped: take an offline snapshot of an (a)
member's stopped store, export the stranded member's sidecar, replace its
store, then report, plan and mark again; the restored member is now (a) or
(b). A (b) member that needs a snapshot resync follows the same steps. With
intersecting quorums, a stranded member cannot hold a prepared certificate or
commit vote above its fork. If its sidecar export reports one, two quorums
have diverged: stop, do not resync, and investigate. With a
running donor (after the cutover), write the restored store's marker from the
donor's with `appchain cutover adopt`.

## 9. State machines — the SPI

`org.yanoproject.x.framework.api.appchain.AppStateMachine`:

| Method | When | Contract |
|---|---|---|
| `id()` | — | stable identifier, matched against `state-machine` config |
| `init(AppStateReader, AppChainInfo)` | once at start | read-only warm-up; `info` = (chainId, own member key, member count) |
| `AdmissionResult validateForBlock(AppMessage, long candidateHeight, AppStateReader committedState)` | admission (local submission + block selection) | height- and state-aware; defaults to `validate(AppMessage)`. Fast, side-effect-free, MAY run concurrently, must not retain the reader; envelope auth already done; reject keeps the message out of blocks. `~` system topics bypass it |
| `void apply(AppBlockExecutionContext, AppStateWriter, AppEffectEmitter)` | exactly once per finalized block, in height order, on EVERY member | the deterministic transition; all writes via `writer.put/delete` (= MPF entries); effects only through the `AppEffectEmitter` |
| `byte[] query(String path, byte[] params, AppQueryContext)` | committed reads | invoked through the chain-scoped REST `/query/{path}` route; state proofs remain available through `state/proof/{keyHex}` |

**Determinism is the contract.** Inside `apply()`: no wall clock (use
`block.timestamp()`), no randomness, no I/O, no environment reads, no
iteration over unordered collections, no locale-dependent serialization.
Violations don't corrupt anything — they *stall the chain*, because
followers reject the proposer's state root (§4.2). Test with
`StateMachineConformance` (`org.yanoproject.x.framework.runtime.appchain`, in
`yano-x-appchain-core`): it applies an identical seeded
block corpus in N independent runs plus a kill-and-reopen replay and asserts
byte-identical roots at every height.

**The two-tier rule** (worth internalizing): `validate` rejects; `apply`
never does. Anything that reaches `apply` is already consensus-final, so a
business-rule violation there must be a silent, deterministic no-op —
re-check every rule you checked at admission. Every conforming state machine
must follow this pattern.

Convenience: `TypedAppStateMachine<T>` + `MessageCodec<T>` decode bodies at
the edge (undecodable → reject at admission / skip at apply);
`JacksonCborCodec.of(Class)` is the batteries-included codec.

## 10. Built-in state machine

| id | Module | One-liner |
|---|---|---|
| `ordered-log` | runtime (built-in) | append-only log of opaque messages; per-message inclusion proofs |

### 10.1 `ordered-log`

The default. Bodies are fully opaque — nothing is validated, everything
finalizes. It writes no state of its own (ADR-071 D4). Every chain, whatever
its machine, writes one entry per block at
`"~yano/finalized-block-messages/v1/block/" || uint64-be(height)` →
`cbor([1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs,
parentStateRoot])`. A message's proof is its path to the block's
`messagesRoot` (`messages/{messageId}/proof`) plus the entry's proof under a
state root (the `finalized-block-messages-v1` typed proof subject);
`messages/{messageId}/proof-package` returns both, and `MessageProofVerifier`
checks them.

Additional state machines are ServiceLoader plugins under
[`state-machines/`](../state-machines). Their wire formats, typed clients,
proofs, and operational guidance are in the
[state-machine references](appchain/state-machines/README.md); they are not
built into the framework.

## 11. Writing your own state machine

1. Implement `AppStateMachine` (or extend `TypedAppStateMachine<T>`), obey
   §9's determinism rules and the two-tier validate/no-op pattern.
2. Implement `AppStateMachineProvider` — `id()` matches the `state-machine`
   config value; override `create(AppStateMachineContext)` if you need
   settings (`context.settings()` is the `yano.app-chain.*` map with the
   stem stripped, e.g. `machines.my-machine.foo`).
3. **Plugin mode** (default distribution, no rebuild): register the provider
   in `META-INF/services/org.yanoproject.x.framework.api.appchain.AppStateMachineProvider`,
   and add `META-INF/yano/plugins/<bundle-id>.json`. The manifest declares an
   `app-state-machine` contribution whose `name` equals the provider `id()`
   and whose `provider` is the same fully-qualified class as the ServiceLoader
   entry. For example:

   ```json
   {
     "schemaVersion": 1,
     "id": "com.example.my-machine",
     "version": "1.0.0",
     "yanoApi": { "min": 3, "max": 3, "minLevel": 11 },
     "dependencies": [],
     "contributions": [
       {
         "kind": "app-state-machine",
         "name": "my-machine",
         "provider": "com.example.MyMachineProvider"
       }
     ]
   }
   ```

   `yanoApi` is the plugin API range, not a release version: `min`/`max`
   bound the supported API major and `minLevel` is the lowest additive API
   level the bundle needs. The sample matches plugin API major 3, level 11;
   use the values of your target release (`PluginApiVersion` or its release
   notes), or the host rejects the bundle at load.

   Package one self-contained bundle JAR, drop it into the JVM node's
   `plugins/` directory, and set `state-machine: my-machine`. An unknown id
   fails fast listing available ids. App chains run on the JVM only; Yano's
   native executable has no application-ledger support.
4. **Library mode**: pass the machine instance straight to the
   `AppChainSubsystem` constructor — no provider or services file needed.
5. Start from the
   [plugin template](../scaffolds/plugin-template) (a complete counter machine +
   provider + ServiceLoader entry + bundle manifest), and gate your machine with
   `StateMachineConformance` before trusting it with a multi-node chain.
   The full walkthrough is user guide §6 / tutorial Part 2.
6. **Replay protection for signed statements** (ADR-071 D6): a machine that
   must accept each signed user statement once uses the
   `ReplayWindow` library (`org.yanoproject.x.framework.api.appchain.replay`)
   instead of a permanent marker per statement:

   ```java
   ReplayWindow window = ReplayWindow.of(ns, "intents", ExpiryDomain.TIME_MS, maxIntentTtlMs);
   ReplayWindow.BlockWork work = window.open(ReplayWindow.Store.of(writer),
           ExpiryDomain.TIME_MS.now(block.timestamp(), block.height()));
   // per statement, derived commands included, once its other checks pass and its writes are final:
   switch (work.insert(statementDigest, notAfterMs)) {
       case ADMITTED -> commit(statement);
       case EXPIRED, TOO_FAR, REPLAYED -> refuse(statement);
   }
   work.close();  // once, at the end of the block's work
   ```

   The id is the 32-byte digest of the complete signed statement (never a
   caller-chosen identifier), and that digest covers the expiry field.
   `TIME_MS` compares expiries with the block timestamp, `HEIGHT` with the
   block height; a statement is admitted while `expiry >= now` and `expiry -
   now <= maxSpan` (otherwise `EXPIRED` or `TOO_FAR`). An admitted id is
   recorded at once, so call `insert` only when the statement will not be
   refused afterwards. Keys live under the machine's own namespace `ns`: a
   marker per live id (`rw/<windowId>/m/<id>`), one bucket per block that
   inserted ids (`rw/<windowId>/b/<seq>`, numbered densely, ids sorted by their
   bytes) and a meta key. Closing sweeps buckets from the head while `maxExpiry
   < now`, at most `max(64, 2 × ids inserted this block)` markers per block,
   resuming inside a bucket on the next block. Replay safety rests only on the
   expiry check and that strict sweep condition: once a marker is gone, the
   statement's own expiry refuses it in every later block. `maxSpan` bounds
   state size: live markers are the ids of one span plus a swept-behind backlog
   that the budget drains, at most about two spans of ids after the insert rate
   drops. `check(...)` answers the same question read-only, for admission
   against committed state. The `asset-payments` ledger is the reference user:
   its intents' window is `ap/rw/intents/`, keyed by `IntentId`, with
   `maxSpan = max-intent-ttl-ms`; a standalone chain closes it once per block, a
   composite's payments component once per committing intent (the window is
   carried in the intent's plan).

## 12. Where to go deeper

- **Anchoring internals** (thread NFT, co-sign rounds, on-chain validator,
  independent verification): user guide §5 and `adr/app-layer/008.4-*`.
- **Rotation & governed membership design**: `adr/app-layer/008.2-*`,
  `008.3-*`.
- **Wire ABIs** (anchor datum, evidence bundle, observations):
  [framework API CDDL](../framework/api/src/main/cddl/appchain)
  and the [Cardano anchor CDDL](../framework/cardano-api/src/main/cddl/appchain/anchor-v1.cddl).
- **Live regressions** that exercise everything in this guide on a real
  devnet: the `qa/harness/appchain-*.sh` release-QA harnesses and their
  `test-app-chain-*` skills under `.claude/skills/`.
