# ADR-075 — Independent publication and continuous verification of payment exits

- **Status** — Proposed, 2026-12-15; revised in r2 (2026-12-18, see the revision history). All new settings and
  checks below are design proposals.
- **Risk** — high. It adds a condition to the anchor signing path of the deployments that select it, adds one sealed
  payment setting that joins the settings digest of every payments chain, and makes exit mode the expected outcome
  of a long enough outage of the independent operators (Trade-off).
- **Tracking** — [Payments roadmap #227](https://github.com/bloxbean/yano-x/issues/227).
- **Baseline** — [Integration #224](https://github.com/bloxbean/yano-x/pull/224) at `3f1f45827`.
- **Builds on** — [ADR-059 D8g §7](059-cardano-asset-gateway-and-multi-asset-payments.md),
  [ADR-071 D9](071-bounded-live-state.md), [ADR-072](072-asset-gateway-deployment-ceremony.md)
  and [ADR-074](074-payment-chain-trust-and-settlement.md).
- **Amends** — ADR-059 D8g §7 for deployments that select this policy (`min-independent-retrievable` ≥ 1, D1). For
  those deployments the independent store becomes required at signing time, reversing "The independent store is
  **not** required at signing time, so one store outage cannot halt withdrawals". Subject to Q2, the one-store
  override, which exists so that a store outage cannot stall anchoring, is not available to them. Deployments with
  the default 0 keep ADR-059's rules unchanged. Text to change with the implementation:
  [`docs/appchain/STATE_PUBLICATION.md`](../docs/appchain/STATE_PUBLICATION.md) "Mainnet and test networks" (the
  sentence "The independent store is not needed at signing time …") and the override section of
  [`docs/appchain/ANCHOR_LEADER_HANDOVER.md`](../docs/appchain/ANCHOR_LEADER_HANDOVER.md).
  Also adds one `AppStateMachine` method (D1) and an `operator-id` field on the shared store target definition (D2).

## Problem and scope

Suppose two member-run buckets serve the current change set while the independent IPFS pin is unavailable.
With a read minimum of two, today's members can sign. If both member organizations then disappear
before backfill, an observer may have every object except the one needed for the frozen root.

The [existing publication protocol](../docs/appchain/STATE_PUBLICATION.md) already exports
deterministic change sets, periodically attests checkpoints, verifies reads, and repairs missing
copies. The [devnet evidence](../qa/harness/asset-gateway/DEVKIT_PUBLICATION_DEMO.md) includes
reconstruction through individual stores and exits with node APIs offline. Preserve that work.

We propose two independent checks.

1. Before signing a root advance, did an honest signer retrieve the exact change set from enough
   stores outside the member organizations?
2. From a clean machine today, can a reader reconstruct the required root using only Cardano and
   independent sources?

The first check prevents a known gap at publication time. The second detects lost history,
misconfigured discovery and expired objects. Neither enforces retention forever or validates a
dishonest threshold's state transitions.

## D1. Seal one minimum and keep store details local

Introduce one opt-in sealed payment setting, **I**. The following example shows the proposed settings. It is not a
configuration for the current release. Whether one field or a policy name plus a count is better is open (Q3); this
ADR proposes the single field.

```properties
# Sealed payment settings
machines.asset-payments.data-availability.mode=published
machines.asset-payments.data-availability.min-independent-retrievable=1

# Existing node-local setting
anchor.publication.min-retrievable=2
```

- **Default 0 keeps today's behaviour**: ADR-059 D8g §7 applies unchanged, including the override.
- **I ≥ 1 selects the strict rules** of D2–D4. It is valid only with `mode=published`, and I ≤ 8. Any other
  combination is refused at seal and at node start.
- Under I ≥ 1, each signer uses **T**, its local `anchor.publication.min-retrievable`, which must be at least
  `max(2, I)`, or the node refuses to start. Independent reads are a subset of total reads. Two independent successes
  satisfy both minima when T = 2 and I = 1.

For example, raising only the local `anchor.publication.min-retrievable` to three requires that
signer to read three targets. It leaves the sealed independent minimum unchanged. A client can
rely only on the shared minimum under the honest-signer assumption.

**Digest.** The field always joins the payment settings digest, its default included, as the data-availability mode
and checkpoint interval already do (`AssetPaymentsSettings.digest()`, `DataAvailability.digestFields()`, ADR-059
r28). Every payments chain's settings digest therefore changes once. As with ADR-071 D12, the change applies in place
to new chains only. Existing preview deployments are redeployed, and there is no dual-digest or legacy path. A node
that does not know the key refuses it, as `DataAvailability.parse` already refuses unknown `data-availability.*`
keys. Carry I through preparation, seal, join, component configuration, deployment manifest and client verification
(ADR-072). Add negative vectors for a node that silently omits the setting from its digest. A change to I requires a
new deployment under ADR-072. Do not silently opt a running chain into the strict rules.

**How the value reaches the gate.** Add one `AppStateMachine` method, for example
`int publicationMinIndependentRetrievable()`, with a default of 0. It must be a genesis constant. Wrappers forward it,
as they do `publicationCheckpointIntervalBlocks()` (`AppLedgerKindBindings`, `AppLedgerRuntime`,
`DeclarativeRoleProviders`). A composite returns the **maximum** over its components in `CompositeStateMachine`, so
one shared anchor satisfies every component. `AppChainSubsystem` passes the value to `StatePublicationWorker` and
`AnchorPublicationGate`, next to the existing checkpoint interval.

Endpoints, credentials, target mapping, worker state and live observations stay local. They must never affect
block validity, replay or the MPF root. No new anchor metadata, vault redeemer or L1 check is
implied. A manifest describes what honest signers must do. It cannot prove that they did it.

**Why seal this?** A local flag on one node can be bypassed by another signing quorum. A shared
setting gives every honest signer the same lower bound. Actual independence still requires review
of the organizations controlling the stores.

## D2. Count storage targets and independent operators

**What stays as it is** (ADR-059 D8g §7, `docs/appchain/STATE_PUBLICATION.md` "Store target settings"):
- distinct targets are counted by `target-id` (`AnchorPublicationSettings.Store.targetId()`, default
  `<type>/<alias>`; `StatePublicationWorker` counts read-backs by target id);
- `independent=true` is a per-target declaration, refused on a `file` target;
- `file` targets never count on a mainnet domain;
- a target without a read endpoint never counts (`PublicationStores.open`);
- a mainnet co-signer in `published` refuses to start without an independent target.

**What changes under I ≥ 1:**
- **`operator-id`.** A new field on the shared target definition,
  `state-publication-stores.<type>.targets.<alias>.operator-id`, beside `target-id` and `independent`. It is required
  on every `independent=true` target and names the external organization controlling retention. Count at most one
  independent success per operator, even across providers. ADR-076 history stores (proposed, PR #230), which reuse the target definition
  through `storage.history.stores`, ignore it.
- **`file` targets** never count, on any network. The current file-based demo stays available with I = 0.
- **Explicit `target-id`** on every counted target. Multiple aliases, mirrors of the same bucket and gateways to one
  pin must share it.
- **Conflicting declarations** are refused at startup, for example one `target-id` with two `operator-id` values or
  two `independent` flags.
- **IPFS.** Subject to Q4 (lean: option A), an `ipfs` target counts toward T but never toward I. A gateway read by
  CID (`IpfsPublicationStore.open`) can be served from any node that holds the object, a member's pin included, so it
  does not show that the independent operator retains it.
- **Locatable from L1.** A counted copy must be one that a reader can find from L1 data. An `ipfs` copy is found
  only by the CID in the pointer's field 3, and `RebuildClient.fetch` reads by CID only from the pointer. Today the
  leader writes field 3 only when it has an IPFS target itself (`pointerForRound`, `worker.anyIpfs()`). Under I ≥ 1
  the leader always writes field 3, and a member counts an `ipfs` read only when the pointer carries that CID (members
  already refuse a CID other than their own).
- **Startup feasibility.** Co-signers and leaders must have enough readable, counted targets for both minima: at
  least T distinct `target-id`s, and at least I distinct `operator-id`s among the independent ones. Otherwise the node
  refuses to start. A temporary outage after startup leaves signing pending and permits repair. A read-only observer
  can verify without write credentials.
- **Reviewed mapping.** Record the reviewed mapping between targets, operators, storage accounts and shared failure
  domains in the deployment evidence. Review it again on rotation. A common administrator or deletion authority can
  defeat nominal independence. The software cannot infer ownership from URLs, IP addresses, CIDs or labels.

**Sizing.** Tolerating the outage of one store needs one target more than T. Tolerating the outage of one
independent *operator* needs at least **I + 1** independent operators. For T = 2 and I = 1, use one member target and
two external targets run by two different independent operators. Two member targets and one external target, or two
external targets under one operator, meet the minimum only while that operator is reachable.

## D3. Apply both checks to every non-heartbeat advance

Extend the existing [publication gate](../framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/AnchorPublicationGate.java)
and [worker](../framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/StatePublicationWorker.java).
Keep the existing store plugin boundary. The gate runs for the leader before proposing and again
before signing, and for every co-signer, including retries, catch-up, resume and handover.

1. Compute the canonical local export and compare its identity, base, target, hash, length and
   CIDs with the proposed pointer. A mismatched proposal is refused.
2. Read via the public retrieval path with the existing bounds and verify the bytes. A missing,
   corrupt or timed-out store contributes nothing. Try other targets. Continue after T total
   successes if the independent count is still short.
3. Within one verification attempt, let S be the distinct successful target ids and E the distinct
   external operator ids of the independent targets in S. Permit signing only when
   `size(S) >= T && size(E) >= I` and all other signing checks pass. Otherwise stay pending,
   report which minimum failed and retry with the existing backoff (30 s doubling to 5 min). Preserve the pinned
   target and the existing step-size, timing and abandonment rules.
4. Evidence comes from one verification attempt: the set of target ids that served the bytes. It is keyed as today
   by spent anchor, target root and content hash, and stays usable when the leader asks again. Successes from
   different attempts are never unioned. Restart, a target or operator-mapping change, or a rolled-back spent anchor
   clears it.

**Timing.** A co-sign round ends after 30 s (`ScriptAnchorService.COSIGN_ROUND_TIMEOUT_MS`). One verification
attempt may take up to `anchor.publication.verify-timeout-ms`, 600 s by default
(`AnchorPublicationSettings.DEFAULT_TIMEOUT_MS`). The gate already runs reads off the anchor lock: a member that has
not finished answers PENDING, and the leader asks again in a later nudge or round. A read that completes after its
round, for example after 45 s, is therefore used when the leader next asks for the same spent anchor, target root and
content hash. It is not discarded. The leader abandons a pinned target only after `2 × verify-timeout-ms`, as today.

**The override (subject to Q2).** The lean is to refuse the one-store administrative override under I ≥ 1, and not
to honor a persisted override on startup. Expose the refusal and both effective minima. Restore service by repairing
or replacing targets and re-verifying them, or let the Trade-off's exit-mode outcome take its course. The
[existing override](../docs/appchain/ANCHOR_LEADER_HANDOVER.md) stays unchanged with I = 0.

Pure heartbeats do not change state and keep their current behavior. They must never advance a
verified height or clear a missing-data alarm. If publication stalls, withdrawal progress can
stop while heartbeats continue. Page on root age and approaching forced-request and pause
deadlines, including an anchored pause after a local resume. The stale-anchor trigger alone
cannot resolve every publication outage.

## D4. Preserve a recoverable history

A change set can be available from an independent store while its base checkpoint is missing.
Use the following rules under I ≥ 1.

- **Keep the existing cutoff rule.** `StatePublicationWorker.moveCutoff` moves the backfill cutoff to the newest
  checkpoint attested by an L1-stable advance. That checkpoint must be retrievable, manifest and all parts, from
  `min-retrievable` distinct targets, and every independent target must serve the manifest and all parts
  (`checkpointRetrievable`, `independentsServe`). Under I ≥ 1, the serving set must also meet T and I counted by
  operator (D2). This adds to the current rule and never replaces it: every independent target must still serve.
  Until the cutoff moves, retain the prior recovery path and its obligations.
- **Keep the existing checkpoint flow.** Preserve the asynchronous checkpoint export, disclosure comparison and later
  L1 attestation. Omit an unready optional attestation and continue valid change-set advances under the existing
  bounded retry rules. Co-signers still compare the attested manifest with their own export. No co-signer downloads
  a multi-part checkpoint in the signing loop.
- **No node-side rebuild.** Nodes check coverage; they do not replay history. Full rebuilds are the D5 verifier's.
  A remote verifier report cannot authorize cleanup or move a node's cutoff. Backfill from canonical L1 history even
  after a missed round, restart or leader change. Recheck stored copies periodically. Lag on a redundant target
  remains visible even if the minima are met.
- **Store retirement.** Before retiring a store, copy and verify the retained history on its replacement. Keep the
  old target available until a D5 verifier run that excludes it succeeds. A matching object digest on the latest
  advance alone is insufficient.
- **Cleanup.** Preserve the cleanup rules: at least two attested checkpoints, the seven-day stability delay and the
  exit-mode prohibition. Additionally require both minima for each retained checkpoint and subsequent required delta.
  The operator's own D5 verifier run from the oldest kept checkpoint must succeed against the independent sources
  before anything is deleted. Abort if the canonical target or exit state changes during planning. No automatic
  remote deletion is proposed. Keep bucket expiry disabled and maintain IPFS pins.
- **Exit mode.** Pin the recovery history for the frozen anchor. Do not move the recovery target to a later tip. A
  rollback invalidates evidence derived from an orphaned anchor. Preserve older objects until the canonical path is
  re-established.

A signer need not replay the entire history in the signing loop. Consequently a later loss of an
old object can leave a new advance signable while recovery is degraded. Keep these two facts
separate in status. Do not claim operator-independent recovery while the latest verifier report is stale or failed.

## D5. Verify from outside the operator network

Run an independently operated, read-only verifier. It ships as a `verify` mode of the exit-app builder
(`examples/exit-app/builder`). The builder already walks the anchor thread from L1 (`AnchorThreadWalk`), reads
published stores with every object checked against L1 (`PublishedStores`), and rebuilds through
[RebuildClient](../framework/publication/src/main/java/org/yanoproject/x/framework/publication/RebuildClient.java)
(`PublishedState`). The `verify` mode runs without serving the UI and writes the report below. `gw publication
verify` stays a QA harness command (`qa/harness/asset-gateway/GatewayDevnet.java`) for the drills. No in-node service
is proposed. Do not add a second proof implementation.

1. Pin the chain identity and anchor thread from verified deployment inputs. Obtain the canonical
   stable anchor from an independent Cardano source, or the referenced frozen anchor in exit mode.
   Record its outpoint, height, root, mode and L1 observation point.
2. Start with empty scratch storage. Allow only approved independent sources. Disable member APIs,
   local spools, saved proofs and automatic fallback to the pointers' advisory URLs (the builder's `auto` policy).
   Verify the public discovery path separately. Use bounded reads, disk budgets and cancellation.
3. Walk L1 pointers to a usable attested checkpoint or bootstrap. Verify every object, replay
   deltas in order and check each root. Test a disclosed payment proof against the final root.
   Fall back to earlier history if necessary and report the broken checkpoint separately.
4. Recheck canonicality and exit mode before recording success. If the tip has advanced, retain
   the result for its exact root and queue the newer one. Never relabel old evidence as current.
   A timeout, missing history, or unknown L1 view cannot produce a healthy result.
5. Track each stable advance incrementally and schedule periodic clean rebuilds. Repeat after store
   rotation, handover, recovery and entry into exit mode. Bound the queue by coalescing superseded
   live targets while preserving the frozen target. Require operators to set and rehearse a maximum
   verification age and rebuild duration within their recovery objectives before qualification.

Report whether the union of approved independent sources suffices and which individual providers
can rebuild alone. In particular, meeting the independent minimum for every delta need not give that many complete
replicas. Test loss of each provider separately before advertising single-provider fault tolerance.

**The verification report** is defined once, here. ADR-074 D1, D3 and D6 consume it. It is a canonical JSON document,
schema `exit-data-verification-v1`, with these fields:

| Field | Content |
|---|---|
| `schema` | `exit-data-verification-v1` |
| `chain` | Chain id, genesis id, domain id, anchor thread policy and asset name |
| `anchor` | Outpoint, height, state root, mode (`NORMAL`, or `EXIT` with the frozen height and time) |
| `l1` | Observation point (slot and block hash), the L1 source used, the stability depth applied |
| `sources` | Each approved source: `target-id`, `operator-id`, type. Never URLs or credentials |
| `path` | Checkpoint root and height used, change sets applied, bytes read, any broken checkpoint skipped |
| `union` | Outcome with all approved sources together |
| `perProvider` | Outcome per operator alone: rebuilt, failed at a named height, or not attempted |
| `paymentProof` | Result of the disclosed payment proof test against the final root, when run |
| `startedAt`, `finishedAt`, `durationMs` | Wall-clock times |
| `outcome` | `VERIFIED`, `FAILED` with a reason, or `INCONCLUSIVE` with a reason (timeout, unknown L1 view) |
| `verifier` | Tool name and version, and the verifier operator's name |

**Attribution.** The verifier operator signs the canonical bytes with an Ed25519 key that the deployment evidence
lists for that operator. A client shows an unsigned report, or one signed by an unlisted key, as unattributed. A
report describes one root at one time, and a client shows its date.

Expose the configured and observed minima, pending reason and age, last stable and verified heights,
last successful clean rebuild time and duration, verification lag, root age, backfill and independent
store lag through status and bounded-cardinality Prometheus metrics. Keep exact roots and outpoints
in the report. Avoid account IDs, URLs, credentials, hashes and error text as metric
labels. Alert on missing or stale verifier reports as well as explicit failures. A stopped monitor
must not leave a permanent green status.

## D6. Qualification and rollout

| Test | Required observation |
|---|---|
| T = 2, I = 1, only the two member stores respond | Leader and co-signers remain pending. An independent success releases the gate after recheck |
| Startup with I = 2 but independent targets of only one operator, or with conflicting declarations | The node refuses to start and names the setting. Duplicate aliases never inflate either count |
| I = 2 with two independent operators; one becomes unreachable after startup | Total passes, the independent count is one, signing stays pending and reports the independent minimum. Restoring the operator releases the gate |
| An independent read completes after its co-sign round (for example 45 s against the 30 s round) | The evidence is used when the leader asks again for the same spent anchor, target root and content hash, and the member signs |
| Target A succeeds in one attempt and target B in a later one, neither attempt meeting the minima alone | No signature: successes from different attempts are never unioned |
| A corrupt independent copy, a restart, a target or operator-mapping change, a rolled-back spent anchor | No signature based on earlier evidence. Recovery requires matching fresh reads |
| An override request under I ≥ 1 | Per Q2. With the lean (option A), refused, also when persisted from before a restart |
| An independent `ipfs` target whose gateway fetches the object from a member's pin | It never counts toward I (Q4 option A). It counts toward T only when the pointer carries its CID |
| The leader has no `ipfs` target and a member counts its own `ipfs` copy | Under I ≥ 1 the pointer always carries the CID, and the copy is retrievable by `RebuildClient` from L1 data |
| A checkpoint is missing a part on an independent target, but previous history survives | The cutoff stays put. Earlier reconstruction succeeds and the checkpoint alarm remains |
| Different independent stores hold successive deltas | The report gives union recovery separately from individual failures |
| A required delta disappears everywhere outside the members | The clean rebuild fails even if member APIs work. Repair, verify and record recovery time |
| Heartbeats continue during a store outage, with an unanchored advance pending on the gate and a forced request (or an anchored pause) approaching its deadline | Root age grows, the deadline alert fires before the deadline, and the verifier never reports the tip as covered |
| Every independent operator unreachable (I = 1, one operator) for longer than `forcedDeadlineMs`, with a forced request pending | No root advance. Trigger (b) becomes available and exit mode is entered at the last anchored root. Exits from published data succeed with member APIs offline. Repeat with I + 1 operators and one down: advances continue and the request is recorded |
| L1 rollback or freeze during verification | Discard orphaned evidence and rebuild the canonical or frozen target |
| Every member API is offline | Rebuild from independent stores and L1, generate an eligible exit, verify the L1 payout and reconcile. Repeat with one external provider down |

Implement and review in three increments under #227.

1. Add the setting, the `AppStateMachine` method, identity vectors, CLI and manifest validation, `operator-id`,
   target counting and the signing gate. Verify that I = 0 behaves exactly as today, and that app-ledger replay is
   identical across different local store layouts.
2. Add the operator-aware cutoff, backfill and retention tests, the verifier's `verify` mode with its report, and
   status reporting. Reuse the file demo with I = 0. Exercise I ≥ 1 with S3-compatible and pinned IPFS providers,
   including outage, restoration and handover.
3. Repeat the recovery matrix with independent operators on an authorized test network. Record
   publication and withdrawal latency, storage cost, bytes replayed, recovery time and payout evidence.
   Update the publication guide, handover runbook and client trust labels (ADR-074 D7) before enabling I ≥ 1.

**Trade-off.** A mandatory independent read creates a new reason to stall. Requiring every store to
respond would make each one a veto. A warning alone permits the original failure. The two minima
allow redundancy while making the cost explicit.

The stall has a terminal consequence. If fewer than I independent operators are reachable, no root advances. A forced
request then cannot be recorded before `forcedDeadlineMs` (72 h by default), and an anchored pause cannot be cleared
before `maxPauseMs` (7 d by default). Once either deadline passes, anyone can enter exit mode (ADR-059 D8g §3,
triggers (b) and (c); trigger (a) instead if heartbeats stop too), and exit mode is terminal. Exits then run at the last anchored root, whose data was read from
an independent operator before it was signed. With no forced request or pause pending, withdrawals stop while
heartbeats continue, and any user can post a forced request to reach the same outcome. Under the lean of Q2 this is
the intended safe outcome, and the remedy is sizing: tolerating one operator outage needs at least I + 1 independent
operators (D2).

A colluding threshold can bypass an off-chain gate. Enforcing availability against that adversary requires a separate
L1-verifiable protocol.

## Open questions

- **Q2. The override under I ≥ 1, and exit mode as the outcome of a long independent outage.**
  - *Option A:* no override. A long enough outage of the independent operators ends in exit mode at the last
    anchored root (Trade-off). Operators size for I + 1 operators.
  - *Option B:* a restricted override. It is per member, persisted, at most 24 h, lowers only I to 0 and leaves T
    unchanged. The trust label shows the reduced guarantee until backfill reaches the independent targets. It buys
    liveness during exactly the window in which the guarantee is missing.
  - *Option C:* keep the existing override (a floor of one store) unchanged.
  - *Lean:* A. The point of I is that operators cannot sign around it, and the exit-mode outcome is safe because its
    data was independently read. D3 and D6 are written to the lean and name Q2.
- **Q3. One sealed field, or a policy name plus a count?**
  - *Option A:* one integer, `min-independent-retrievable`, default 0 (D1 as written).
  - *Option B:* r1's `publication-policy=independent-v1` plus the count. A named policy could change rules without a
    new count field.
  - *Lean:* A. One field is simpler, the default is today's behaviour, and any later rule change needs a new
    deployment anyway. This is a preview, so neither option needs a legacy path.
- **Q4. When can an IPFS copy count as independent?**
  - *Option A:* never. `ipfs` targets count toward T only (D2 as written).
  - *Option B:* only when read through the independent operator's own gateway configured not to fetch from the
    network (Kubo `Gateway.NoFetch`), declared and reviewed in the deployment evidence.
  - *Option C:* only after a pin-status check against the operator's pinning service (IPFS Pinning Service API),
    which needs credentials.
  - *Lean:* A now. Add B later if a deployment needs an IPFS-only independent operator.

## Revision history

- **r1** (2026-12-15): initial proposal.
- **r2** (2026-12-18; responds to the review of `bd050869f` by reviewer1 (F1–F14), Fable (P1-1 to P3-10) and Codex
  (C1–C8, numbered in the order given)):
  - F7, P1-1 → **Amends** line for ADR-059 D8g §7 with the guide texts to change; Trade-off states the exit-mode
    outcome and the I + 1 operator sizing; D2 sizing; new D6 drill row.
  - P2-4 → D1: one sealed field, `min-independent-retrievable`, default 0 keeps today's behaviour, always in the
    digest (every payments chain's digest changes once; new chains only); `publication-policy` dropped. Q3 records
    the choice.
  - P2-5, F12, C1 → D3 step 4 replaced by the one evidence rule (reused when the leader asks again, never unioned
    across attempts); the timing paragraph; the late-completion, union and invalidation cases moved to D6.
  - P2-6, F9, C5 → D4 keeps the existing cutoff rule (every independent target serves) and adds T and I by operator;
    the node-side rebuild is dropped; retirement and cleanup use a D5 verifier run.
  - P2-7 → D1: one `AppStateMachine` method, composite maximum; D2: `operator-id` on the shared target definition,
    ignored by ADR-076 history stores.
  - P2-8, F10 → D5: the verifier ships as the exit-app builder's `verify` mode; `gw publication verify` stays QA;
    the report fields and attribution are defined once.
  - P2-3, F13 → Risk line and Open questions Q2–Q4; D1–D3 and D6 name the open questions they depend on.
  - F8 → D2 rewritten as "what stays" (with code references) and "what changes".
  - F11 → opening paragraph made hypothetical.
  - F14 → "app ledger" in prose.
  - C2 → D2: IPFS gateway reads do not count toward I (Q4).
  - C3 → D2: a counted copy must be locatable from L1; the leader always writes the CID under I ≥ 1.
  - C7 → D6: the unreachable duplicate-operator row replaced by a startup refusal row and a second operator lost
    after startup.
  - C8 → D6: the heartbeat row adds an unanchored advance and an approaching forced or pause deadline.
