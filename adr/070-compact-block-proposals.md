# ADR-070 — Compact block proposals: send message IDs, not bodies

- **Status:** Accepted (2026-12-13, r7) by the maintainer. r2 answers the r1 review; r3 records the first release as built; r4 removes
  every interaction with ADR-069, which was withdrawn, and records the release's new base; r5 makes compact the only
  proposal format and removes the rollout setting (§17); see the revision history.
- **Builds on:** ADR-060 (app-message gossip throughput and the protocol-100 priority lane), ADR-068 (a recovered
  value keeps its block identity; `~consensus/repropose`; the D11 size bounds), ADR-036 (certified view change).
- **Base (r4, r6):** the first release is PR #184 (`feat/adr-070-compact-proposals-v2`), based on PR #182
  (`perf/engine-slow-task-and-selection-limit`: slow-task WARN, proposer selection cap, early echo drop), which sits
  on PR #173 (the ADR-068 stack plus #155). It contains no ADR-069 code. #182, #173 and #184 are merged into
  `integ/payments-final` (r6).
- **Performance prerequisite (not a correctness one):** the separate **vote lane** (votes, timeouts and NewView ahead
  of proposals; proposals ahead of ordinary gossip), which would need a Yaci change. M3's gate is the vote lane
  merged, or the #135 re-measure shows votes do not wait behind proposal bytes. A vote-lane ADR or design note is
  written before M3; §7 states what this ADR needs from the lane, and Q6 points to that document once it exists.
- **Evidence base.** Line numbers hold only at the commit they cite.
  - Engine and runtime: local branch `perf/run7-perf-line` at `f129f681b` (the run-7 integration line: ADR-069 M2
    and ADR-060 merged). `engine/` paths below are at that commit.
  - Yaci: `yaci-core` `0.5.0-pre18-gossip-31cf9ff-SNAPSHOT`, the version pinned in `gradle/libs.versions.toml` at
    that commit.
  - Measurements: `yano-x-drill-evidence/m4a/wan-cluster/run7/stall-evidence/` (build `2883fc9e9`, phase `off`).
  - ADR-068 at `origin/design/adr-068-block-identity`; `adr/future-ideas.md` at `docs/future-ideas` (`6c58ce476`,
    PR #174).
  - `origin/main` is at `00274933b`.
- **Numbering note:** Yano X uses 057–061 and 065–069 (069 is PR #171). 070 is unused in `adr/` on every remote
  branch, in every pull request (open or closed) and in every remote branch name (checked 2026-12-11).
- **Risk:** high. It changes how a proposal reaches a member and when a member may vote. It changes no block
  header, block hash, value hash, messages root, state root, vote, certificate, stored block, catch-up block,
  proof, anchor datum, consensus context, commitment profile or genesis.

**Notation.** D1–D14 are decisions (D7 is deferred to M6 in r2), I1–I12 invariants, T1–T21 tests (T17–T21 new in
r2), V1–V3 VM/WAN measurements, M0–M6 milestones (M6 new in r2), Q1–Q10 questions (Q10 new in r2). Cite them as
070-D3 and so on. `engine/` is `framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/`, `api/`
is `framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/`. Unqualified line numbers are in
`engine/AppChainEngine.java`. `n` is the membership size, `m` the number of messages in a block, `B` the size of
the canonical full block, `C` the size of its compact form.

## 1. Context

### 1.1 What a proposal carries today

The leader serializes the whole block, header plus every message envelope, and sends it on
`~consensus/propose` (`proposeApplied`, `:1319`: `broadcast.apply(TOPIC_PROPOSE, AppBlockCodec.serialize(block))`).
A member decodes it, checks it (`handleProposal`, `:3096-3368`), re-executes it, persists the proposer's envelope
as its vote-lock envelope (`:3345`) and signs a prepare.

Every message in that block has already travelled to every member once: the ingress node pools it and relays it on
first sighting (`onInboundPooledMessage`, `engine/AppLedgerRuntime.java:1742-1789`, `relay` at `:1782`). A
full-body proposal therefore sends most of its bytes a second time.

Protocol 100 suppresses duplicates per link, and every member relays a consensus envelope to every peer on first
sighting (`engine/AppLedgerRuntime.java:1659-1677`), including back to the proposer. So a proposal of `B` bytes
crosses each directed link of a full mesh about once: about `n(n−1)·B` bytes in total, of which `(n−1)·B` leave
the leader.

### 1.2 Proposals share the priority lane with votes

`AppChainSystemTopics.isPriorityDiffusion` (`engine/AppChainSystemTopics.java:27-30`) puts every `~consensus/`
topic in the protocol-100 priority lane (ADR-060 D2). ADR-060 already noted this in its non-goals: "a vote queued
mid-round still waits for that round's remaining body chunks". A proposal of several MB and a 320-byte vote
(`CertifiedConsensusCodec.MAX_VOTE_BYTES`) wait in the same FIFO.

### 1.3 What run 7 shows

From `run7/stall-evidence/` (phase `off`, 3 nodes, threshold 2; `a` is the laptop, `c` the VM proposer, `d` the VM
ingress member; `c` and `d` share one VM and talk over localhost; `NOTES.txt`):

| Item | Value | Source |
|---|---|---|
| Step-up | 1,200/s passed (1,195.2 finalized); 1,400/s failed (909.6 finalized, 43,616 HTTP 429); 1,300/s failed (886.4) | `stepup-off.txt` |
| Proposals logged by `c` | 1,977; median 247 messages, maximum 4,594; 67 with at least 2,000 and 2 with at least 3,000 | `node-c.log.gz`, grep of `Proposed app block` |
| Stall at height 1715 | `c` proposed 2,016 messages at 16:15:35.428; `d` prepared at 16:15:35.753; `c` timed out view 0 at 16:15:45.951 with **1 of 2** prepares; the view-1 leader `a` produced no block in 20 s; `d` re-proposed in view 2; committed at 16:16:10.0 | `stall-1715-{c,d}-consensus.log` |
| Links | VM→laptop 0.054–0.211 MB/s; laptop→VM 1.1–1.7 MB/s; round trip 0.55–0.62 s | `network-now.txt` |
| Seen-ID cache | "seen-ids hard cap hit — evicted 13743 unexpired entries" on `d` during the stall | `stall-1715-d-consensus.log` |

At height 1715 `d` signed its prepare 0.3 s after the proposal, on the same host as `c`, yet `c` still had only its
own prepare 10 s later. The evidence does not show where `d`'s vote waited. It is consistent with the vote queuing
behind proposal bytes, including `d`'s echo of the 2,016-message proposal back to `c` (§1.1), but that is not proven.

**Reported, not yet in the evidence directory.** The coordinator reports from the run-7 overload phase on
2026-12-11: blocks of 3,000–5,000 messages of several MB each, the proposer committing about 3.5 s after the
members, and no recovery from the overload. `run7/overload-evidence/` did not exist when this ADR was written, so
these figures are **unverified** here. V1 reproduces them.

### 1.4 What the compact form commits to

A message ID identifies a message's signed content; the signature travels beside it. Votes, vote locks and stored
blocks are defined over exact block bytes, so the compact form also commits to the ordered signatures (D3).

### 1.5 What other systems do

- **Bitcoin BIP 152** (compact blocks) sends a header plus short transaction IDs and prefilled transactions; the
  receiver rebuilds from its mempool and asks for missing transactions with `getblocktxn`/`blocktxn`. Version 2
  computes short IDs from the `wtxid` "instead of the txid", so the reference covers witness data (§"Specification
  for version 2"). It notes that a sender "MUST NOT send a cmpctblock message unless they are able to respond to a
  getblocktxn message which requests every transaction in the block". BIP 152 has no voting.
- **Cardano CIP-164** (Ouroboros Linear Leios, status Proposed) adds endorser blocks (EBs) whose structure is an
  "Ordered map from transaction hash to transaction size". Transactions travel through the mempool by
  TxSubmission. A node that "does not already possess a transaction referenced in the EB ... explicitly requests
  that transaction from peers", and "Once a node has successfully secured all of the referenced transactions, it
  can serve the EB to its downstream peers". A stake-based committee votes for an EB only if, among other rules,
  "The EB's transactions form a **valid** extension of the RB that announced it". Enough votes certify the EB, and a
  later ranking block (RB) includes that certificate. It proposes two new mini-protocols, LeiosNotify and LeiosFetch.
- **Narwhal** and **Aptos Quorum Store** (AIP-26) go further: members certify batches before ordering ("Proof of
  Store", 2f+1 signatures that "guarantee the uniqueness and availability of the corresponding batch"), and the
  leader proposes only batch metadata. That is frontier idea 1 of `future-ideas.md`; this ADR is the smaller step.

## 2. Goals and non-goals

**Goals.**

1. A proposal carries the header, the ordered message IDs and only the bodies members cannot have.
2. Members rebuild the exact block bytes from their pool. A member still missing bodies after a short wait for
   gossip asks for today's full proposal.
3. The leader's egress per block is at most today's plus one compact proposal per member (I8).
4. Correctness, safety and liveness are unchanged: same vote rule, same view change, same stored blocks.
5. No Yaci change in the first release. (r5: the upgrade from a full-only build is stop-all, §9.)

**Non-goals.**

- Certified availability of batches before ordering (Narwhal, Quorum Store): a later ADR.
- Reducing gossip bytes. Each member still needs each body once; compact proposals remove the repeated proposal
  copies, not the first copy (§14).
- Targeted fetch of single missing bodies from any peer: designed in D7, deferred to M6 and built only if V1 shows
  it is needed.
- Any change to the block, header, hash, root, certificate, proof or anchor formats.
- Compact re-proposals (D9).

## 3. Threat model and trust assumptions

- **Members** are permissioned and known by Ed25519 key. Up to `f` of them may be faulty or Byzantine, as ADR-036
  allows for the threshold `t`. A faulty leader may withhold bodies, send different compact proposals to different
  members, lie about sizes, or ignore requests for the full proposal. A faulty member may flood
  `~consensus/need-full` requests or relay nothing.
- **Block messages are signed by member keys.** The inbound validator rejects an envelope whose sender is not a
  member now or in a scheduled epoch (`AppLedgerRuntime.verifyEnvelope`, `engine/AppLedgerRuntime.java:1375-1378`),
  and the proposal path checks the member signature of every block message at its height (`:3256-3271`). End users'
  own signatures, where an application has them, are inside the body and covered by the message ID.
- **The network** may delay, drop or reorder; links differ widely (run 7: 0.054 MB/s one way, 1.7 MB/s the other).
  Partial topologies exist: `yano.app-chain.peers` lists `host:port` endpoints per node, not a full mesh by rule.
- **Non-member hosts** may connect to a node's N2N server. They cannot send member envelopes, so they cannot send
  `~consensus/need-full` or proposals.
- **Nothing here is secret.** Pending message bodies are already gossiped to members; finalized ones become public
  through catch-up and proofs. The full proposal sent on request travels to members exactly as today.
- **Trust roots unchanged.** Integrity comes from blake2b-256 over canonical CBOR (the message ID, D3's auth digest,
  the block hash) and from the proposer's Ed25519 signature over the compact envelope. A body is used only after it
  is checked against the current envelope's commitments (D3).
- **Funds and exits.** Compact proposals change no state, root, proof or anchor, so the trustless exit to Cardano L1
  and the rule that funds are never locked are untouched. The worst outcome of a faulty leader is the one it has
  today: no block in its view, then a view change (I6).

## 4. Options

### 4.1 (a) Compact proposals with a full-proposal fallback (this ADR)

The leader sends `[header, ordered IDs, sizes, auth digest, prefilled envelopes]`. Members rebuild from their pool;
a member that cannot asks the proposer for today's full proposal. Either way it then runs today's proposal path on
the full bytes. Header and consensus unchanged.

### 4.2 (b) Full bodies in a lower lane

Keep full-body proposals but give votes their own lane. The vote lane does this (a Yaci change, planned
separately). It removes vote queuing but still sends `(n−1)·B` from the leader and `n(n−1)·B` in total. Necessary, not sufficient.

### 4.3 (c) Erasure-coded or streamed proposals

The leader sends coded chunks so members reconstruct from any `k` (Tendermint-style block parts with erasure
coding). It spreads the leader's upload but still sends about `B` per member and ignores that members already hold
the bodies. Rejected: it optimizes the wrong copy.

### 4.4 (d) Batch certification before ordering (Narwhal, Quorum Store)

Largest gain and largest change: new block format, new messages-root meaning, a stop-all cutover, new proof paths
(`future-ideas.md` §2.1). Kept as the follow-up. In a permissioned BFT chain the prepare QC already certifies that a
quorum held every body of a block (I4), which covers availability at the point it matters: re-proposal (§4.6).

### 4.5 (e) Short IDs (BIP 152 style)

6-byte keyed hashes instead of 32-byte IDs save about 26 bytes per message (estimate: compact entry about 11 B
instead of 37 B). They need collision handling and a fallback on every collision, and they cannot be checked
against `messagesRoot` until every body is held. Rejected: the full ID lets a member check the messages root before
it waits for anything (D4 step 2), and the saving is small next to `B`.

### 4.6 Comparison with CIP-164

The same idea: blocks carry references (hash and size), bodies travel through gossip or the mempool, and a vote is
cast only after the referenced data is held and checked. Leios fetches missing transactions from peers; this ADR's
first release asks the proposer for the full proposal instead and keeps targeted fetch for M6 (D7).

The difference: Leios adds a certification stage. A committee certifies an EB, and a later RB anchors the
certificate, because Praos block producers and voters are different parties and the chain must know the data was
widely available. In Yano X's permissioned BFT the vote **is** that check: a prepare is signed only by a member that
holds and has executed every body (I3), so a prepared QC already certifies that a quorum held them. No separate
certification stage, no extra round and no new certificate type are needed.

### D1. Choice: option (a), after option (b)

Option (a) removes the redundant copy of the block, which is the bulk of the leader's upload and of the cross-link
proposal traffic. Option (b) is the separate vote-lane change, a performance prerequisite: M3 waits for it unless the #135
re-measure shows votes do not wait behind proposal bytes. Option (d) remains the frontier
step if run 8 shows that ordering bandwidth, not body dissemination, is still the limit.

## 5. Decisions

### D2. A new topic, `~consensus/propose-compact`; `~consensus/propose` stays

A compact proposal travels as a protocol-100 envelope on the new topic `~consensus/propose-compact`, signed by the
proposer like a proposal today. `~consensus/propose` (full body) is unchanged and remains:

- the leader's fallback when the compact form would not be smaller than the block (r5: compact is the only format
  a leader chooses; D13);
- the fallback a member asks for when it cannot rebuild (D8), handled by today's code and relayed as today;
- the format any node on an older build understands, for mixed clusters (§9).

r2 adds a second new topic, `~consensus/need-full` (D8).

Both new topics begin with `~consensus/`, so:

- the inbound path routes them to the engine and never pools them (`pooledOnArrival`,
  `engine/AppLedgerRuntime.java:1728-1733`);
- `isDiffusionOnly` keeps them out of any block (`AppChainSystemTopics.java:16-21`);
- an older node that receives one validates it as a member envelope, relays it once and ignores it ("Ignoring
  unknown consensus topic", `:3087`). An unknown `~` topic outside `~consensus/` would instead be pooled as an
  ordinary message by an older node, which is why the prefix is fixed.

Body-size limits in `validEnvelopeBodyProfile` (`engine/AppLedgerRuntime.java:1394-1430`): `proposalMaxBytes` for
`~consensus/propose-compact`, the same as `~consensus/propose`; 128 bytes for `~consensus/need-full`. An older node
applies its default, `maxMessageBytes` (`:1428`), to both, so it drops a compact proposal above that size and does
not relay it (§9). The compact form of a block is never larger than the block (each reference is 37 bytes, against
an envelope overhead of about 220 bytes plus body, `AppMsgPool.ENVELOPE_OVERHEAD_BYTES`, an estimate the pool uses);
if it ever were, the leader sends the full block instead.

**Alternatives.** A new version field inside `~consensus/propose`: rejected, older nodes would try to decode it as
a block and count a rejection. A separate mini-protocol for proposals: rejected, proposals are broadcast and need
the flood relay that protocol 100 already gives.

### D3. The compact format and what it commits to

Illustrative CDDL (the implementation fixes the canonical encoding):

```text
compact-proposal = [
  format       : 1,
  header       : [11 fields of the v3 wire header, as AppBlockCodec.wireHeaderArray],
  proposer     : bstr .size 32,
  justification: bstr,
  ids          : [* bstr .size 32],          ; all m message IDs, in block order
  sizes        : [* uint],                   ; canonical full-envelope size of each, same order
  auth-digest  : bstr .size 32,              ; see below
  prefilled    : [* [index : uint, envelope : app-message]]   ; ascending index
]
auth-digest = blake2b-256( CBOR [* [authScheme, authProof]] )  ; every message, in block order
```

The block hash is computable from the compact body alone (header, proposer, justification digest;
`AppBlockCodec.blockHash`, `:44-50`), so a member knows the proposal's `(height, view, blockHash)` before it holds
any body.

**Rebuilding.** The member builds the full block from the header fields, the proposer, the justification, an empty
certificate, and for each index `i` the envelope `E_i`:

- if `i` is prefilled, `E_i` is the prefilled envelope;
- otherwise `E_i` is a candidate from a source (D5) whose recomputed ID equals `ids[i]`.

It then checks, before it treats the result as the proposal:

1. `messagesRoot(ids) == header.messagesRoot` (done first, before waiting for anything; D4).
2. Each prefilled envelope's recomputed ID equals `ids[index]`.
3. Each `E_i` has `hasValidMessageId()` with ID `ids[i]`, and its canonical size equals `sizes[i]`.
4. `blake2b-256(CBOR [[E_0.authScheme, E_0.authProof], …]) == auth-digest`.

Checks 1–4 always run against the envelope being judged: its `ids`, `sizes` and `auth-digest`. Bodies from the
pool, from durable records or from earlier rebuilds are candidates only (I1).

**Why this fixes the bytes.** For each message:

- the signed fields are fixed by `ids[i]` (blake2b-256 over their canonical CBOR, recomputed);
- `messageId` is `ids[i]` itself;
- `version` is the constant 2 and `authScheme` the constant 0 for any valid block message
  (`validFinalizedMessageProfile`, `:5009-5031`); the auth digest covers `authScheme` anyway;
- `authScheme` and `authProof` are fixed by the auth digest.

The header, proposer and justification are in the compact body, which the proposer signs. So under the collision
resistance of blake2b-256, exactly one full block satisfies checks 1–4 for a given signed compact envelope, and the
member rebuilds it byte for byte (I1). A size mismatch on a body whose ID matches shows that the proposal is wrong
(the ID fixes the content, so it fixes the size): the member rejects the proposal and does not vote.

**When the auth digest does not match.** Some candidate's signature bytes differ from the proposal's. The member
treats this as need-full: it sends `~consensus/need-full` at once (D8), without the gossip wait, and votes only on
the full proposal it receives.

**Alternatives.**

- **IDs only.** Rejected: votes, vote locks and stored blocks are defined over exact block bytes, and those include
  each message's signature.
- **The signature inline per message (96 bytes per entry instead of 37).** No digest and no need-full on a
  signature difference. It makes the compact proposal about 2.6 times larger (estimate: 99 against 37 bytes per
  entry). Rejected for now because the pool copy normally carries the proposal's exact bytes; Q2 keeps the trade
  open.
- **A digest of the whole envelope per message (BIP 152 v2's `wtxid` analogue).** 64 bytes per entry. Rejected for
  the same size reason.

### D4. Member handling order: cheap checks, rebuild, then today's path unchanged

On `~consensus/propose-compact`:

1. **Envelope and header checks that need no bodies**, in today's order where they apply (`:3096-3243`): bounded
   canonical decode; height is the open one (a proposal for `tip + 2` goes to the #155 hold as today, D11); the echo
   guard (a round already open for this `(height, view, blockHash)`, `:3141-3145`, drops it); the envelope sender is
   the block's proposer; the view lead; leadership (`leaderFor` or the custom sequencer); `prevHash`; consensus
   context; view and justification, including today's certified-view install for a higher-view proposal
   (unchanged); the ADR-068 D3 fresh-value rule; timestamp bounds. A failure rejects at once. These checks are
   read-only, so running them again in step 4 is harmless.
2. **Messages root over `ids`** (D3 check 1). A mismatch rejects at once.
3. **Rebuild** (D5, D8): from the sources of D5; otherwise wait for gossip, then need-full. **One rebuild per
   `(height, view)`:** while one is in progress, another compact proposal for the same height and view is ignored;
   a full `~consensus/propose` for the same `(height, view, blockHash)` completes the rebuild (it is handled by
   today's path and the rebuild ends). If nothing completes the rebuild before the view ends, the member does not
   vote (I6).
4. **Run today's `handleProposal` on the rebuilt block**, unchanged, with the compact envelope as the proposer's
   envelope: every message's profile, ID, TTL and member signature (`:3256-3271`), result signers, the L1 reference
   and observations, sender seqs, the reserve floor, the lock rule, execution and the state-root comparison, then the
   lock, the persisted envelope and full bytes (D10) and the prepare.

**One change inside step 4:** the ADR-068 D11 fresh-value limit, which today reads the envelope body
(`:3130-3136`), is judged on the size of the **rebuilt canonical block**, so a compact value always fits its later
full-body re-proposal (I9). The `proposalMaxBytes` check at `:3098-3104` likewise applies to the rebuilt block.

**Early votes during a rebuild (r2).** Other members may prepare, commit and form a prepared QC before this member
has a round; `acceptCertifiedVote` (`:4414-4430`) and `handlePrepared` (`:4255-4267`) drop anything without an
open round. While a rebuild is in progress the member keeps a bounded buffer of the prepares, commits and prepared
QC whose `(height, view, blockHash)` match the proposal being rebuilt: at most `n` votes per phase and one prepared
QC. When the round opens, each goes through the unchanged `acceptCertifiedVote`, `handlePrepared` or commit
handling, signature checks included; the buffer is cleared when the rebuild ends without a round. The buffer is
part of the rebuild itself (r4): no other buffer exists on the release's base.

**Alternative.** A separate compact handler that duplicates the vote checks. Rejected: two copies of the vote rule
drift apart. Running the existing path on rebuilt bytes keeps one rule (I3).

### D5. Where a member finds bodies, in order

1. **Its own durable copy** of this exact block: the full bytes kept with its vote lock (D10). Used after a restart
   and for re-gossip of a locked compact proposal.
2. **The pool**, by ID (a read; nothing is removed).
3. **Prefilled envelopes** in the proposal.
4. **A full `~consensus/propose`** for the same `(height, view, blockHash)`, whether it arrives on its own or answers
   a need-full (D8). It completes the rebuild.

Every candidate from 1–3 passes D3's checks against the current envelope before use (I1, I2).

### D6. Nothing enters the pool; no fetch buffer in the first release

A rebuild only reads. Bodies that arrive inside a full proposal are handled by today's path and do not enter the
pool, as today. The per-block reconstruction buffer of r1 existed for fetched bodies; with fetch deferred (D7) the
first release has none. It returns with M6, with the same bounds (two blocks, `2 × proposalMaxBytes`) and the same
rule that fetched bodies never enter the pool (pool admission applies node-local rules that would refuse some of
them again and again).

### D7. Targeted fetch (deferred to M6)

**Status in r2.** Not part of the first release. Built only if V1 shows that partial misses are frequent (the M6
entry gate).

**Why it would be needed.** Need-full (D8) answers any miss, even one body at one member, with a full proposal that
is relayed to every member: today's cost plus `C` for that block (I8). If V1 shows many blocks where some member
misses a few bodies, the compact saving disappears for those blocks. Targeted fetch would send only the missing
bodies, from any member that holds them, and spread that load beyond the leader.

**Why it needs a mini-protocol.** Protocol 100 cannot address a reply: its server only pulls from its client, and
a node's outbound links are configured as `host:port` with no mapping to member keys (`AppChainConfigParser`, key
`peers`), so a responder cannot pick the link that reaches the requester (in run 7, `c` and `d` share one host).
Broadcasting replies on every link would multiply them by up to `n − 1`. A request/response mini-protocol on the
existing peer sessions (`yano.app-chain.peers`, the dedicated or shared N2N sessions that carry protocols 100 and
103) answers on the requester's own session, with no new addressing or discovery. CIP-164 makes the same choice
(LeiosNotify, LeiosFetch). It is a Yaci change: new messages, a new app-layer handshake version (Yaci gates
protocols 100+ on an app-layer handshake version, `AppProtocolManager.isAppLayerNegotiated`), a release and a re-pin.

**r1 design, kept for M6.** Mutual hello proving member keys; requests `[height, view, blockHash, mode, indices]`
with modes SOME and ALL; replies with status OK, NOT_HELD, BUSY or BUDGET; sources in the order proposer, members
whose prepare was seen, others round-robin; at most 2 requests per block and 1 per session; a responder budget of
`B − C` bytes per `(session, blockHash, view)`; ALL triggers at more than 25% of messages or 1 MiB missing (X, Y,
estimates). Q1, Q7, Q8 and Q9 belong to M6.

### D8. Missing bodies: wait for gossip, then `~consensus/need-full` (rewritten in r2)

**Wait.** A member whose rebuild lacks bodies waits for gossip for a fixed fraction `W` of the round timeout, counted
from the compact proposal's arrival; bodies that reach the pool meanwhile complete the rebuild. Default `W = 0.25`
(estimate: 2.5 s at the run-7 setting of 10 s). Reasoning: ADR-060 sized the protocol-100 window to deliver a link's
traffic within about two round trips (about 0.65 s at 325 ms, estimate), so 2.5 s allows several of them and still
leaves three quarters of the round for a full block, execution and the vote.

**Then need-full.** If bodies are still missing when `W` expires, or at once on an auth-digest mismatch (D3), the
member floods one small signed envelope:

```text
~consensus/need-full  body = [height, view, blockHash]      ; at most 128 bytes, member-signed
```

It is relayed on first sighting like every consensus topic, so it reaches the proposer in a partial topology. A
member sends at most one need-full per `(height, view, blockHash)`.

**The proposer answers once.** On the first valid need-full for a block it sent compact and still holds in full (its
open round, or its vote lock with D10's full bytes), the proposer sends **today's full `~consensus/propose`
envelope** over the same block bytes, once per `(height, view, blockHash)`. A block that went out in full is never
broadcast again:

- it is handled by today's handler and relayed on first sighting as today;
- members that already rebuilt hold a round for that block and drop it at the echo guard (`:3141-3145`);
- a member still rebuilding takes it as the completion of its rebuild (D4 step 3);
- for a held `tip + 2` block, members hold it under #155 like any early proposal (D11).

Later need-full requests for the same block are ignored. A proposer that is gone, or withholds, answers nothing; the
view then times out (I6). The answer is a new envelope over the same block bytes, so it is the same value and the
same block hash.

**Pacemaker.** `followerTimeoutTick` (`:1459-1486`) counts work as `lockedAtHeight || peerTimeoutAboveCurrentView()
|| systemWorkPending()` (`:1461`) or a non-empty pool, and an idle member starts no view timer. With empty pools and
a withholding leader nothing would count. So an **eligible** compact proposal (it passed D4 steps 1–2 for `tip + 1`
in the current view) that is not yet rebuilt counts as `otherWork` until its view ends. The view-timeout rule is
otherwise unchanged, and so is the certified-view install for higher-view proposals.

**Partial topologies.** A member without a session to the proposer receives the compact proposal through relays
(D11), its need-full reaches the proposer through relays, and the full answer comes back the same way. If the
answer never arrives, the member does not vote; that costs a timeout and a view change, as an unreachable member
does today.

### D9. Re-proposals stay full-body

`~consensus/repropose` (ADR-068 D3) keeps carrying the exact origin bytes in full, unchanged:

- **The original proposer may be gone.** The new leader takes the bytes from its stored prepared value or its
  vote-locked full block (`preparedBytes`, `:2808-2848`); with D10 a member that prepared always holds them.
- **A leader without the bytes times out as today.** A view-1 leader that holds the NewView's prepared QC but
  neither the prepared value nor a vote-locked full block gets `preparedBytes == null`, does not propose and times
  out like a follower (`:1150-1162`). A member that never rebuilt a compact proposal is such a leader. Unchanged
  (T19).
- **Members may have lost the bodies.** A re-proposal is exempt from message expiry (`:3451-3458`), so its messages
  may have expired out of every pool.
- **It is rare.** Only a view change with a prepared QC re-proposes; its cost does not set throughput.
- **ADR-068 D11 stays as it is.** `|repropose| ≤ P + 64` holds because the origin block, compact or not when first
  proposed, was at most `P − R(n)` in its full form (I9).

**Alternative.** Compact re-proposals with a fallback to the preparers. Possible later; rejected because it puts a
missing-body path on the recovery path, the one place where the original proposer may be gone.

### D10. The vote lock keeps the full block, in one synced batch

**Member.** Before a member's prepare for a rebuilt block leaves, it writes **one synced batch**:

- the vote lock (today `ledger.putVoteLock`, `:3342`);
- the proposer's compact envelope as the vote-lock envelope (today a separate write, `putVoteLockEnvelope`,
  `:3345`); and
- the rebuilt canonical full block bytes (certificate empty) under a new key `consensus_locked_value_<h>`.

**Leader.** The leader writes its lock and the full bytes in one synced batch before it broadcasts the compact
proposal (today the lock is written at `:1311`, before the broadcast at `:1319`; the envelope is persisted after
it, `:1324`, and stays so).

Consequences:

- `preparedBytes` (`:2808-2848`) reads `consensus_locked_value_<h>` when the vote-lock envelope is compact, and checks
  its block hash and value hash against the QC as today. A member that prepared a compact proposal can therefore
  re-propose it as a leader in a later view (D9) with no other source.
- `regossipLockedProposal` (`:3572-3605`) relays the compact envelope and rebuilds its round from
  `consensus_locked_value_<h>` (D5 step 1), checked against that envelope (I1), so a restart needs nothing else.
- The leader answers need-full from these bytes after a restart (D8), also when it crashed between the lock batch
  and the envelope write: it answers unless its stored envelope shows the block went out in full (r5).
- The new key is a per-height consensus record: it is deleted with the others and listed in the resync sidecar's
  prefixes (`engine/ResyncSidecar.java:64-67`).

**Alternative.** Store only the compact envelope. Rejected: a re-proposal must not depend on the old leader (D9),
and the full bytes are the ones a member voted for.

### D11. Relay on first sighting, as today (reverted in r2)

A `~consensus/propose-compact` envelope is relayed on first sighting, like every consensus topic
(`engine/AppLedgerRuntime.java:1659-1677`). r1's relay-after-rebuild existed so that a relayer could serve fetches;
without fetch (D7) it only adds delay.

**Held next-height proposals.** The #155 hold (`holdNextHeightProposal`) holds compact proposals for `tip + 2` as it
holds full ones, and with the r4 base it holds either only from the member that leads that height and view, seeded
with the block's own parent hash, on the open round's block (§14). A held compact proposal is not rebuilt and sends
no need-full while it is held; once its parent commits, it is handled again at the open height, where the normal
wait `W` and need-full apply. A full answer that reaches a member still one height behind is held by #155 too.

### D12. What the leader prefills, and an optional settle age

**Prefilled.** The leader inlines every message members cannot have from gossip:

- the mandatory L1 inputs and the observation results it builds for this block (`selectMessages`, `:1645-1666`);
  they come from `mandatoryInputProvider` and `observationResultInputProvider` and are signed locally;
- anything else its own policy expects members to lack, within the rule that the compact form stays below the full
  block (D2).

Prefilling is leader policy; members accept any mix of references and inline envelopes, so it is not a validity
rule.

**Settle age (optional, off by default).** The leader may select only pooled messages that arrived at least `s` ms
ago (the pool already records arrival time, `AppMsgPool.arrivedAt`), so gossip has had time to spread them.

- **Latency cost:** up to `s` added to a message's inclusion when the pool is not backlogged. When the pool holds
  more than one block, selection is oldest first (`drainCandidates`), so the oldest messages are already older than
  `s` and the cost is about zero (estimate).
- **Default:** `s = 0`. It is turned on only if V1 shows that need-full is frequent because of fresh messages (a
  trial value of 200 ms is an estimate).

### D13. Settings

| Setting | Values | Default | Scope |
|---|---|---|---|
| `block.compact.gossip-wait-percent` (W) | 0–100 % of the round timeout | 25 | node-local, member side |
| `block.settle-age-ms` | ms | 0 | node-local, leader side |

The names are illustrative. r1's `block.fetch.*` settings move to M6 with D7. r5 removes the rollout setting
`block.proposal-format` (r1–r4): a leader always sends compact, and full only as the fallback of D2. None of these
is in the consensus profile, the genesis or the commitment identity: a block's validity never depends on the format
it arrived in. Every node of a new build always accepts both formats.

### D14. Observability

Per block, in status and metrics, node-local:

- **On every member:** bodies missing after the pool lookup (count and bytes); bodies that arrived during the
  gossip wait; time from compact proposal to rebuilt; auth-digest mismatches; need-full sent; rebuilds completed by
  a full proposal; time from compact proposal to prepare signed; early votes buffered and replayed.
- **On the leader:** egress bytes per block, split into compact proposal, prefilled bytes and need-full answers;
  need-full requests received and answered; proposal transfer time where measurable.
- **On every node:** the build version, so the rollout check of §9 can read it.

V1–V3 report these against run 7. The M6 gate reads the missing-body and need-full counts.

## 6. Leader egress

With `n` members, the leader sends per `(height, view, blockHash)` (ignoring re-gossip, which is as today):

```text
full    :  (n − 1) · B
compact :  (n − 1) · C                    when no member sends need-full
         + (n − 1) · B                    when any member does (one full answer, flooded as today)
worst   :  (n − 1) · (B + C)              = today + (n − 1) · C
```

`C ≈ header + 37·m + 32 + prefilled` (34 bytes per CBOR 32-byte string plus about 3 for its size).

**Illustration (estimate).** Run 7's envelope size is not measured; a 4,594-message block fit under the run's
4 MiB `blockMaxBytes` (`status-now-c.json`), so take 800 bytes per envelope as an estimate. For `n = 3` and a
2,000-message block, `B ≈ 1.6 MB` and `C ≈ 75 KB`. Today the leader sends about 3.2 MB per block. Compact sends
about 150 KB when every member rebuilds from its pool, and about 3.35 MB in the worst case. Network-wide the
proposal traffic falls from about `n(n−1)·B ≈ 9.6 MB` to about `n(n−1)·C ≈ 0.45 MB` when no need-full is sent
(estimate). V1 measures the real values and how often need-full is sent.

**Is the leader busy answering?** At most one full answer per block, the same bytes it sends today on every block.
Spreading answers over other members is what M6 (D7) would add, if V1 shows the need.

## 7. Interaction with the vote lane

The vote lane is specified in its own ADR or design note, written before M3 (Q6); it would need a Yaci change. It
is a performance prerequisite, not a correctness one. This ADR needs from it:

- **Lane order on each link:** votes, prepared and commit certificates, timeouts, NewView and certificate notices
  first; then proposals (`~consensus/propose`, `~consensus/repropose`, `~consensus/propose-compact`) and
  `~consensus/need-full`; then ordinary gossip.
- `~consensus/propose-compact` is in the proposal lane: it is smaller than a full proposal but still up to about
  `37·m` bytes (about 185 KB at 5,000 messages, estimate), far above a 320-byte vote.
- The need-full answer is a full `~consensus/propose` and rides the proposal lane. With the vote lane, that lane is
  ordered behind votes, so a fallback never delays votes.

**Without the vote lane** (M3's alternative gate), a compact proposal or a need-full answer shares the protocol-100
priority queue with votes exactly as a full proposal does today. A compact proposal is smaller than today's, and a
need-full answer is today's full proposal, so it is never worse than today.

Together, with the lane: votes never wait behind proposals, and proposals normally carry no bodies (this ADR), so the
proposal lane drains in about `C` per link instead of `B`.

## 8. Interaction with ADR-069 (removed in r4)

ADR-069 (pipelined execution) was withdrawn: its measurements showed no gain. This ADR has no interaction with it,
and the release's base contains none of its code. The section number is kept so references stay stable.

## 9. Compatibility and versioning

**Unchanged:** block v3 wire format, `blockHash`, `valueHash`, `messagesRoot`, state root, votes, QCs, finality
certificates (both schemes), stored blocks, catch-up (protocol 103) bytes, proofs, anchors, consensus context,
consensus profile, commitment profile, genesis and chain identity. Catch-up never sees a compact proposal. No Yaci
or Yano change in the first release.

**New:** the `~consensus/propose-compact` and `~consensus/need-full` topics (protocol 100); the
`consensus_locked_value_<h>` record; node-local settings.

**Upgrade, stop-all (r5).** Compact is the only format a leader chooses, so an older member would not vote on its
proposals, and an older relay drops a compact proposal larger than its `maxMessageBytes` (D2). The upgrade from a
build without compact proposals therefore stops every node, upgrades them all and starts them again. That is
acceptable before the app-chain feature's first public release. (r1–r4 described a rolling upgrade behind the
`block.proposal-format` setting; r5 removes it.)

**Mixed clusters.** If an older member does run beside a compact leader, it ignores the compact proposal and does not
vote. If the remaining members reach the threshold the block still finalizes, and the older member catches up by
protocol 103; otherwise the view times out.

**Downgrade.** An older binary cannot decode a compact vote-lock envelope as a block: `preparedBytes` would find no
prepared value and the node would time out like a follower (ADR-068 D3), a liveness cost only. On each stopped store,
`appchain cutover downgrade-check --store <dir>` exits 2 while a vote lock above the tip has a compact envelope; it
decides by the envelope's topic, because a leader keeps the full bytes with its lock for a full fallback as well.

**M6 only.** Targeted fetch (D7) adds a Yaci mini-protocol and handshake version, a release and a re-pin, and needs
the Yano host to pass a third app-layer protocol registration through (`AppLedgerManager` registers 100 and 103,
`:112-113`; Q8). The dependency direction stays `yano-x → yano`.

## 10. Invariants

| ID | Invariant | Constrains | Tests |
|---|---|---|---|
| I1 | **Byte-exact rebuild, per signed envelope.** A member treats a signed compact envelope as block `X` only if `X` satisfies D3 checks 1–4 against that envelope's `ids`, `sizes` and `auth-digest`; `serialize(X)` is then the unique canonical full block that envelope describes. Durable, pooled or earlier bodies are candidates only. Any failure means no vote on that envelope. | D3, D4, D5 | T2, T3, T21 |
| I2 | **Integrity of every body used.** No body is used for a compact proposal unless its recomputed ID equals `ids[i]`, its size equals `sizes[i]`, and the block's signature list hashes to the current envelope's `auth-digest`. (r2: there is no fetched data in the first release.) | D3, D5 | T3 |
| I3 | **Vote rule unchanged.** A member signs a prepare only after it holds every body, has run every check of `handleProposal` on the rebuilt or full bytes, and has executed them to the header's state root. Buffered early votes are used only inside that path. | D4, D11 | T4, T18 |
| I4 | **A prepared block is available.** Every member that signed a prepare for a block holds its full bytes durably (D10). | D9, D10 | T5, T8 |
| I5 | **Stored data unchanged, per signed envelope.** The block a member commits after voting on a compact envelope is byte-identical to the full block that envelope describes, and to what a full `propose` over the same bytes would have stored. | D3, D10 | T2, T11 |
| I6 | **Liveness as today.** An eligible, not-yet-rebuilt compact proposal counts as pacemaker work until its view ends. A member that cannot rebuild by then does not vote; the view times out and changes exactly as for a silent leader. Nothing in the rebuild blocks a timeout, NewView or re-proposal. | D8 | T8, T9, T17 |
| I7 | **Re-proposal needs no other source.** A re-proposal is full-body and built from the new leader's own durable bytes; without them the leader times out as today. | D9, D10 | T5, T8, T19 |
| I8 | **Bounded leader egress.** Per `(height, view, blockHash)` the leader sends at most `(n − 1) · (B + C)`: today's `(n − 1) · B` plus one compact proposal per member. (r2: replaces r1's `(n − 1) · B` bound, which relied on targeted fetch.) | D8, §6 | T20 |
| I9 | **Size bounds hold.** The ADR-068 D11 fresh-value limit `P − R(n)` and `proposalMaxBytes` apply to the rebuilt full block, so every compact value fits its full re-proposal within `P + 64`. | D4, D9 | T14 |
| I10 | **Bounded member resources.** At most one rebuild per `(height, view)`; at most one need-full per `(height, view, blockHash)` per member; the early-vote buffer holds at most `n` votes per phase and one prepared QC, matching the block being rebuilt. | D4, D8 | T18, T20 |
| I11 | **Bounded proposer work.** The proposer answers need-full at most once per `(height, view, blockHash)`, only for a block it sent compact and holds in full. (r2: replaces r1's responder bounds, which move to M6.) | D8 | T20 |
| I12 | **Format is not consensus.** Every node accepts both formats at all times; the format a proposal arrives in never changes a block's validity. (r5: a leader always sends compact, full only as the D2 fallback.) | D2, D13, §9 | T11 |

## 11. Verification

### 11.1 Unit and component tests

| Test | What it shows |
|---|---|
| T1 | Compact codec: canonical round trip; bounded decode; size limit `proposalMaxBytes`; a compact form above the full block makes the leader send full. |
| T2 | **Differential rebuild:** for generated blocks (payments, ordered log, governance, observation results) and random pool subsets, `serialize(rebuild(compact(B), pool)) == serialize(B)`. Expected bytes and the auth digest come from an independent script (Python `hashlib.blake2b(digest_size=32)` over CBOR from a separate encoder), not from the code under test. |
| T3 | **Commitment checks:** a body with another ID; a matching ID with another size; a prefilled entry whose ID is not `ids[index]`; a wrong auth digest; a pool copy whose signature bytes differ from the proposal's (leads to need-full and the proposal's exact bytes); `ids` whose root differs from the header; duplicate IDs. Each ends with no vote or with the proposal's exact bytes. |
| T4 | **Vote ordering:** a test seam records the order of rebuild completion, validation, execution and prepare signing; no prepare precedes the last body. |
| T5 | **Vote lock:** lock, compact envelope and `consensus_locked_value_<h>` are one synced batch before the prepare leaves; the leader's lock and full bytes are synced before its broadcast; restart re-gossip rebuilds from them, checked against the envelope; `preparedBytes` re-proposes from them; the resync sidecar carries the key; cleanup deletes it. |
| T6 | (M6) **Fetch client:** chunking, round-robin, one request per session, at most two per block, timeouts, `NOT_HELD`/`BUSY`/`BUDGET` rotation, X and Y fallbacks. |
| T7 | (M6) **Fetch responder:** members-only hello, `NOT_HELD`, the `B − C` budget, one request per session. |
| T8 | **Withholding leader:** the leader sends compact and ignores need-full; members do not vote; view 1 proceeds; with a prepared QC, the view-1 leader re-proposes in full from its own bytes while the old leader is stopped. |
| T9 | **Partial topology:** a member with no session to the leader receives the compact proposal by relay; its need-full reaches the leader by relay; the full answer returns by relay and completes its rebuild; if the answer never arrives, it does not vote and the view still changes. |
| T10 | **Pool eviction:** referenced messages removed by TTL sweep, `pool_full`, the floor purge after a commit, and seen-cache eviction lead to need-full after `W`, and the block finalizes. |
| T11 | **Mixed versions:** old and new builds with `full`; then compact with an older member (still finalizes with the threshold, or times out without it); an older relay dropping a large compact proposal; rollback to `full`; stored blocks equal across formats (I5). |
| T12 | Withdrawn in r4 (ADR-069 withdrawn). |
| T13 | **Settle age:** with `s > 0` younger messages are not selected; with backlog the oldest-first order is unchanged. |
| T14 | **Size bounds:** a compact proposal whose rebuilt block exceeds `P − R(n)` is rejected, **including one whose compact body is under the limit** (r2); a compact value re-proposed in full fits `P + 64`. |
| T15 | **Observability:** every D14 metric is emitted per block. |
| T16 | **Old node behaviour:** an older build relays `~consensus/propose-compact` and `~consensus/need-full` once, ignores them, never pools them; a compact proposal above its `maxMessageBytes` is rejected at its validator and not relayed. |
| T17 | (r2) **Pacemaker with empty pools:** every member's pool is empty, the leader sends a compact proposal and withholds bodies and the full answer; the eligible compact proposal counts as work, members time out, and the next view proceeds. The certified-view install for a higher-view proposal is unchanged. |
| T18 | (r2) **Early votes:** prepares, commits and a prepared QC arriving during a rebuild are buffered (at most `n` per phase, one QC), replayed through `acceptCertifiedVote` and `handlePrepared` once the round opens, rejected if their signatures fail, and cleared when the rebuild ends without a round. |
| T19 | (r2) **Leader without prepared bytes:** a view-1 leader that holds the NewView's prepared QC but no prepared value or vote-locked full block (`preparedBytes == null`) does not propose and times out as today. |
| T20 | (r2) **Need-full:** at most one per member per `(height, view, blockHash)`; the proposer answers once with a full `propose` over the same bytes; members that already rebuilt drop it at the echo guard; a member mid-rebuild completes with it; one rebuild per `(height, view)`; the leader's bytes for the block never exceed `(n − 1)·(B + C)` (I8). |
| T21 | (r2) **Durable candidates:** after a restart, a member rebuilding from `consensus_locked_value_<h>` still runs D3's checks against the re-gossiped envelope; a candidate that does not match that envelope is not used. |

### 11.2 Cluster tests

On the local devnet (3 and 5 nodes, `qa/release-qa.sh` harness where it fits): restart of a member mid-rebuild;
kill of the leader before it answers need-full; a member with an empty pool (restarted with a cleared pool) at
1,000 msg/s; all pools empty with a withholding leader; a partial mesh; a rolling upgrade and switch to compact
under load. Each run checks one height, block hash and state root on every
node, finality certificates, proof retrieval and catch-up, per AGENTS.md.

### 11.3 VM/WAN measurement against run 7

Same layout, harness and measurement rules as run 7 (`wan-vmprop3`, VM-only ingress, 90 s step-up, 300 s
sustained), each phase bracketed by a `full` control.

| Run | Phases | Reports |
|---|---|---|
| V1 | `full` (with the vote lane if merged), `compact`, `full` again | Highest step passed and sustained rate; leader egress bytes per block; proposal-to-prepare time per member; commit lag of the proposer behind members (the reported 3.5 s); recovery after the 1,400/s step; missing bodies per member and block; need-full rate; all D14 metrics |
| V2 | `compact` with members on separate hosts, if available | The same; the run-7 quorum shares one VM |
| V3 | Withdrawn in r4 (ADR-069 withdrawn) | — |

**Pass rule (proposed):** on V1 the leader's egress per block in `compact` is at most 15% of `full` for blocks of
at least 1,000 messages below the knee (estimate of what D3's sizes allow), no safety check fails (one hash and
root per height on every node), and the overload step recovers without a stall longer than one view. Throughput is
reported, not gated: run 7 suggests execution and gossip also limit it.

## 12. Milestones

| ID | Scope | Entry gates | Exit criteria |
|---|---|---|---|
| M0 | Instrumentation only, no behaviour change: leader egress per block, proposal transfer time, proposal-to-prepare time, commit lag, on `full` | ADR accepted | A `full` baseline at run-7 settings with these metrics |
| M1 | Compact codec, rebuild from pool and durable copies, auth digest, the compact handler running today's path on rebuilt bytes, D10 batch; local only | M0 | T1–T5, T14, T21 green; I1, I2, I3, I5, I9 shown |
| M2 | (r2: was the fetch mini-protocol) Need-full and the proposer's single answer, gossip wait, one rebuild per `(height, view)`, the pacemaker work rule, the early-vote buffer | M1 | T8–T10, T17–T20 green; I6, I8, I10, I11 shown |
| M3 | Leader sends compact, prefilled inputs, settings, metrics, old-node behaviour; `full` stays the default | M2; vote-lane ADR or design note written; the vote lane merged, or the #135 re-measure shows votes do not wait behind proposal bytes | T11, T13, T15, T16 green; §11.2 cluster tests pass; I12 shown |
| M4 | Withdrawn in r4 (ADR-069 withdrawn). The downgrade check is part of the first release | — | — |
| M5 | Measurement and defaults: V1 and V2, tune `W` and settle age; decide whether `compact` becomes the default (r5: decided, it is the only format) and whether M6 is needed | M3 | V1 pass rule met; defaults and the M6 decision recorded in an ADR revision |
| M6 | (new in r2) Targeted fetch (D7): Yaci mini-protocol and handshake version, client and responder, budgets | V1 shows frequent partial misses (proposed: need-full sent for more than 5% of blocks below the knee, an estimate to confirm at M5); Q1, Q8 settled; Yaci change reviewed | T6, T7 green; I8 tightened back to `(n − 1)·B` per block; vote delay behind a reply chunk measured |

## 13. Risks

- **A single miss costs a full block.** Any member missing any body leads to one full proposal flooded to all,
  today's cost plus `C` (I8). If that is frequent, compact saves little; V1 measures it and M6 is the remedy.
- **Added latency when pools lag.** A member that misses bodies waits `W` and then a full proposal before it votes.
  Under heavy gossip lag (the run-7 laptop) this is slower than a full proposal that arrives at once. The quorum
  usually does not wait for that member; when it must, `W` bounds the delay. M5 tunes `W`.
- **The seen-ID cache degraded in run 7.** More evictions mean more relayed duplicates, not more misses, but a
  member whose pool dropped messages (`pool_full`) will miss more. T10 and V1 measure it.
- **Rare paths.** Need-full, the auth-digest mismatch path and the early-vote buffer run seldom in healthy clusters;
  they need explicit tests (T3, T17–T20) and fault injection in cluster runs.
- **Older relays** drop large compact proposals (§9); the rollout check guards against it.
- **Compact does not fix a slow member's gossip.** The laptop in run 7 still needs every body once over a
  0.05–0.2 MB/s link. Compact removes its repeated proposal copies; it does not make the link faster.

## 14. Related findings (out of scope)

- **Per-link duplicate suppression (performance note).** Protocol 100 suppresses repeated IDs per link, so a node
  can receive a gossiped message from each peer that relays it, and a member's relay of a proposal also travels back
  to its proposer. A node-wide "already have" check before requesting a body would cut gossip bytes for every
  message; it would be a Yaci change.
- **#155 hold** did not check that the sender leads the held height (`future-ideas.md` §3). Fixed on the r4 branch
  as a separate commit: the hold keeps a next-height proposal only from the member that leads that height and view,
  judged with the block's own parent hash as the seed and, while a round is open, only on that round's block.
- **Run-7 links.** VM→laptop measured 0.054–0.211 MB/s; the laptop member mostly followed by catch-up. As the
  view-1 leader at height 1715 it produced no block in 20 s; at 1790 `c` rejected a proposal in view 1 ("view or
  justification mismatch") and view 1 ended without a block. Leader rotation onto a lagging member costs a view
  regardless of proposal format.

## 15. Open questions

| ID | Question | Options | Lean |
|---|---|---|---|
| Q1 | (M6) Fetch transport details: protocol number, handshake version, and how the Yaci multiplexer interleaves a new mini-protocol with protocol 100. | (a) new mini-protocol, as D7; (b) protocol-100 topics with probe-learned links | (a), measured at M6 entry |
| Q2 | Signature commitment: block-level digest (need-full on a difference), or the signature inline per entry. | (a) digest (37 B/entry); (b) inline (99 B/entry, no need-full on a difference) | (a); revisit if V1 shows digest mismatches |
| Q3 | Defaults for the gossip wait `W` and settle age. | Values in D8, D12 | Keep as estimates; M5 decides |
| Q4 | Withdrawn in r2. | — | — |
| Q5 | Relay a compact proposal after rebuild or on first sighting. | (a) after; (b) first sighting | Answered in r2: (b), D11 |
| Q6 | The vote lane (a performance prerequisite needing a Yaci change): its ADR or design note, written before M3. §7 lists what this ADR needs from it; M3 may instead proceed if the #135 re-measure shows votes do not wait behind proposal bytes. | — | Point §7 to it once written |
| Q7 | (M6) Should fetched bodies enter the pool? | (a) no, D6; (b) yes | (a) |
| Q8 | (M6) Does the Yano host pass a third app-layer protocol registration through unchanged? | — | Check at M6 entry |
| Q9 | (M6) Should fetch serve any session, as protocol 103 does, or members only? | (a) members only, mutual hello (D7); (b) any session | (a) |
| Q10 | (r2) Should the proposer answer need-full more than once per `(height, view, blockHash)`, for example once more after a reconnect? | (a) once, D8; (b) once per round timeout | (a); a lost answer costs one view, as a lost proposal does today |

## 16. Pinned references

- **BIP 152, Compact Block Relay.** `bitcoin/bips`, `bip-0152.mediawiki` at commit
  `b3a069464a8879dd858c392a788c9d19a9f7a075` (2026-04-28). Fetched 2026-12-11. Used: "Specification for version 1"
  (cmpctblock, getblocktxn, blocktxn; the MUST quoted in §1.5), "Specification for version 2" (wtxid).
- **CIP-164, Ouroboros Linear Leios — Greater transaction throughput.** Status: Proposed. `cardano-foundation/CIPs`,
  `CIP-0164/README.md` at commit `86167eae35fbd2f310bc0b55c8dce23f27c09f63` (2026-12-08). Fetched 2026-12-11. Used:
  "Protocol Flow" steps 2–5, "Endorser Blocks (EBs)" (`transaction_references`), "Transaction Diffusion", "EB
  Diffusion" (transaction retrieval), "Leios Mini-Protocols" (LeiosNotify, LeiosFetch), "Transaction References in
  Endorser Blocks", Appendix B CDDL (`endorser_block = omap<hash32, uint .size 4>`). Its voting threshold and timing
  parameters are not used here.
- **Narwhal and Tusk: A DAG-based Mempool and Efficient BFT Consensus.** Danezis, Kokoris Kogias, Sonnino,
  Spiegelman. arXiv:2105.11827 v4 (2022-03-16). Fetched 2026-12-11 (abstract page). Used: "We propose separating the
  task of reliable transaction dissemination from transaction ordering".
- **AIP-26, Quorum Store.** `aptos-foundation/AIPs`, `aips/aip-026-quorum-store.md` at commit
  `bb5b7ebcdb01b29622e968f785b03cd71cfb6c17`, status Accepted. Fetched 2026-12-11. Used: the "Bottlenecks in leader
  broadcasting" and "Duplication in transaction dissemination" paragraphs and the Proof-of-Store description.
- **Yaci** `0.5.0-pre18-gossip-31cf9ff-SNAPSHOT` (`AppMessage`, the protocol-100 agents), and Yaci ADR 0019 as
  summarized in ADR-060.

## 17. As built: the first release (r3, r4)

The first release (M1, M2, M3 and the downgrade check) is on `feat/adr-070-compact-proposals-v2` (r4), based on
PR #182 → PR #173, with no ADR-069 code. It follows D2–D6, D8–D11, D13 and D14, with these deviations:

- **W is an integer percent.** The setting is `block.compact.gossip-wait-percent` (0–100, default 25), because the
  property registry has no fractional type. The D13 names were illustrative.
- **No need-full for a #155-held block until its release.** A member holding a compact proposal for `tip + 2` does
  not send need-full while it is held (D11). After the parent commits, the released proposal is rebuilt and the
  normal wait W and need-full apply.
- **need-full is not answered after commit.** The proposer answers only while the height is open or held
  (`tip + 1`, `tip + 2`). A member that asks after the quorum has committed recovers through catch-up (protocol 103),
  as a lagging member does today.
- **The early-vote buffer lives in the rebuild (r4).** The prepares and commits (the first of each member) and the
  first prepared certificate for exactly the block being rebuilt are kept with the rebuild, and replayed through the
  unchanged handlers when its round opens (D4).
- **The early echo drop covers compact proposals (r4).** #182 drops, at intake, a proposal the engine would discard
  anyway. It also judges `~consensus/propose-compact`, by the same rules: a finalized height, or the pending round
  matched by height, view and the header, proposer and justification bytes (which fix the block hash).
- **Compact is the only format (r5).** Measured on the WAN cluster with a remote member: compact sustained
  1,000 msg/s against 400 msg/s for full, twice, with 30–40× less leader egress per block and no need-full sent.
  `block.proposal-format` is removed. A leader always sends compact, and full only when the compact form would not
  be smaller (D2). `~consensus/propose` stays accepted (the need-full answer and the fallback use it), as do full
  re-proposals (D9), D10 and need-full; `block.compact.gossip-wait-percent` stays. A leader always writes its lock
  with the full bytes. At start a node deletes every `consensus_locked_value_<h>` at or below its tip (the delete at
  commit is not synced). The upgrade from a full-only build is stop-all (§9).
- **Known limitation: the #155 hold at a membership change (r5).** The hold judges the held proposal's leader with
  the membership it knows before the parent commits. When a governed membership change takes effect exactly at the
  held height, that judgement can differ from the leader the height will have, so the hold refuses the proposal; it
  is then handled through the deferral retry or the view times out once. The cost is one view, only at such a
  height.

## Revision history

- **r1** (2026-12-11): initial proposal.
- **r2** (2026-12-11; responds to the r1 review): §1.4 shortened; Q4 withdrawn; §3 states that block messages are
  signed by member keys; the `PROOFS` mode is dropped, and an auth-digest mismatch means need-full; the first release
  has no mini-protocol and no Yaci change: D8 is rewritten (gossip wait `W`, then a flooded `~consensus/need-full`,
  answered once by the proposer with today's full `~consensus/propose`), D7 targeted fetch and its thresholds, budgets
  and handshake move to the new M6 gated on V1, M2's scope changes accordingly, and I8 becomes `(n − 1)·(B + C)`; D11
  reverts to first-sighting relay (Q5 answered); the fallback rides the proposal lane; the vote lane gets its own ADR
  or design note before M3 and is a performance prerequisite: M3's gate is the vote lane merged, or the #135
  re-measure shows votes do not wait behind proposal bytes (header, §4.2, D1, §7, V1, Q6); a full `propose`
  mid-rebuild completes it, one rebuild per `(height, view)` (D4); an eligible unrebuilt compact proposal counts as
  pacemaker work (D8, I6, T17); early votes are buffered and replayed (D4, T18); I1 and I5 hold per signed envelope,
  and durable or pooled bodies are candidates only (D3, D5, T21); D10 writes lock, envelope and full bytes in one
  synced batch, and the leader persists lock and full bytes before broadcasting; a leader with only the NewView QC
  times out as today (D9, T19); ADR-069: need-full for a held block goes through #155 and the publication record feeds
  the answer (D11, §8); the D11 reserve is judged on the rebuilt size (D4, T14 new case); the rollout switches only
  after every node reports the new build, and older relays drop large compact proposals (§9); §14's per-link note kept
  as a neutral performance note; new Q10.
- **r3** (2026-12-11): §17 records the first release as built: W as an integer percent, no need-full for a
  #155-held block until its release, the W overlap for held blocks deferred to V3, and need-full not answered after
  commit (catch-up covers it).
- **r4** (2026-12-11): ADR-069 withdrawn; interactions removed. §8 is now a stub; the ADR-069 sources of D5 and D8
  (the publication record), pre-execution (§1.4, D3, I3, T4), T12, V3 and M4 are removed; D11 states the held-proposal
  rule on the new base, with the #155 hold fixed to the leader of the held height and view (§14); the downgrade check
  is new in this release (§9); §17 restates the base as PR #182 → PR #173 and records the early-vote buffer inside the
  rebuild, the echo drop for compact proposals and the kept format setting.
- **r5** (2026-12-11): compact is the only proposal format. `block.proposal-format` is removed (D2, D13, I12, §17);
  the upgrade from a full-only build is stop-all, and `downgrade-check` decides by the vote-lock envelope's topic
  (§9); a start sweeps committed `consensus_locked_value_<h>` records; the #155 hold at a membership change is
  recorded as a known limitation (§17). Amended: a leader answers need-full from its locked full bytes even with no
  stored envelope (a crash before the envelope write), so that case is no longer a limitation (D10); a mandatory
  observation prefix that is still being produced is retried, not rejected (D4 step 4).
- **r6** (2026-12-13): the Base line records that #182, #173 and #184 are merged into `integ/payments-final`. The
  README row names the only setting, the node-local `block.compact.gossip-wait-percent`. No decision changes.
- **r7** (2026-12-13): Accepted by the maintainer. Implemented by #184 (on #182 and #173).
