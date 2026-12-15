# ADR-075 — Independent publication and continuous verification of payment exits

- **Status** — Proposed, 2026-12-15. All new settings and checks below are design proposals.
- **Tracking** — [Payments roadmap #227](https://github.com/bloxbean/yano-x/issues/227).
- **Baseline** — [Integration #224](https://github.com/bloxbean/yano-x/pull/224) at `3f1f45827`.
- **Builds on** — [ADR-059 D8g §7](059-cardano-asset-gateway-and-multi-asset-payments.md),
  [ADR-071 D9](071-bounded-live-state.md), [ADR-072](072-asset-gateway-deployment-ceremony.md)
  and [ADR-074](074-payment-chain-trust-and-settlement.md).

## Problem and scope

Two member-run buckets serve the current change set. The independent IPFS pin is unavailable.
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

## D1. Seal the minimum and keep store details local

Introduce an opt-in, versioned payment policy for new `published` deployments. The following
example shows the proposed standalone settings. It is not a configuration for the current release.

```properties
# Sealed payment settings
machines.asset-payments.data-availability.mode=published
machines.asset-payments.data-availability.publication-policy=independent-v1
machines.asset-payments.data-availability.min-independent-retrievable=1

# Existing node-local setting
anchor.publication.min-retrievable=2
```

The policy requires at least two total reads and at least **I** independent reads, where **I** is
the sealed positive integer above. Each signer uses **T** equal to its local total minimum, which
must be at least two and at least **I**. Independent reads are a subset of total reads. Two
independent successes satisfy both minima when T = 2 and I = 1.

For example, raising only the local `anchor.publication.min-retrievable` to three requires that
signer to read three targets. It leaves the sealed independent minimum unchanged. A client can
rely only on the shared minimum under the honest-signer assumption.

The policy name and I belong in the canonical payment settings digest and the sealed derivation
inputs. Carry them through preparation, seal, join, component configuration, deployment manifest
and client verification. Reject an unknown policy, a missing or out-of-range I, a count without
the policy, or a policy outside `published`. A node unable to interpret the policy must refuse
the deployment. Add negative vectors for a node that silently omits a setting from its digest.
A composite sharing one anchor must satisfy every selected component's requirements. Refuse
incompatible modes at seal time and use the largest required I for compatible components.

Omitting both fields preserves the current policy and existing digest bytes. Do not silently opt
a running chain into the new policy. A change to the sealed policy requires a new deployment
under ADR-072. Version the affected configuration and manifest schemas explicitly. Endpoints,
credentials, target mapping, worker state and live observations stay local. They must never affect
block validity, replay or the MPF root. No new anchor metadata, vault redeemer or L1 check is
implied. A manifest describes what honest signers must do. It cannot prove that they did it.

**Why seal this?** A local flag on one node can be bypassed by another signing quorum. A shared
policy gives every honest signer the same lower bound. Actual independence still requires review
of the organizations controlling the stores.

## D2. Count storage targets and independent operators

- Accept only readable, non-file targets for both counts under this policy, including on test
  networks. Preserve the current file-based demo under the existing policy.
- Require explicit, stable `target-id` values for counted targets. Multiple aliases, mirrors of the
  same bucket and gateways to one pin count as one target. Reject conflicting declarations for
  the same target. Write success, a CID, or a successful health probe cannot substitute for a read.
- For `independent=true`, require a proposed local `operator-id` identifying the external organization
  controlling retention. Count at most one independent success per operator, even across providers.
  Two gateways serving the same IPFS object do not establish two independent pins. Require evidence
  of separate pin operators and retention agreements during qualification.
- At startup, co-signers and leaders must have a feasible set of configured read endpoints for
  both minima. Missing configuration is fatal. A temporary outage leaves signing pending and
  permits repair. A read-only observer can verify without write credentials.
- Record the reviewed mapping between targets, operators, storage accounts and shared failure
  domains in the deployment evidence. Review it again on rotation. A common administrator or
  deletion authority can defeat nominal independence. The software cannot infer ownership from
  URLs, IP addresses, CIDs or labels.

For T = 2 and I = 1, use one member target and two independently administered external targets
to tolerate any one store outage. Two member targets and one external target meet the minimum
only while the external target is accessible.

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
3. Within one verification attempt, let S be distinct successful target IDs and E the distinct
   external operator IDs represented by independent targets in S. Permit signing only when
   `size(S) >= T && size(E) >= I` and all other signing checks pass. Otherwise stay pending,
   report which minimum failed and retry with bounded backoff. Preserve the pinned target and
   existing step-size, timing and abandonment rules.
4. Replace count-only cache entries for the new policy with successful target identities, the
   target-to-operator mapping generation, and the attempt deadline. Bind results to the domain,
   spent anchor outpoint, target root, complete pointer, signer policy and signing round. Recheck
   both counts before signing. Invalidate on timeout, restart, target change, reorganization or
   reconfiguration. Discard late completions. Never combine successes across rounds or reuse
   a failed read. Reuse of exported bytes is independent of read evidence.

Under `independent-v1`, reject the one-store administrative override. Do not honor a persisted
override on startup. Expose the refusal and both effective minima. Restore service by repairing
or replacing targets and re-verifying them. The [existing override](../docs/appchain/ANCHOR_LEADER_HANDOVER.md)
remains available under the existing policy only.

Pure heartbeats do not change state and keep their current behavior. They must never advance a
verified height or clear a missing-data alarm. If publication stalls, withdrawal progress can
stop while heartbeats continue. Page on root age and approaching forced-request and pause
deadlines, including an anchored pause after a local resume. The stale-anchor trigger alone
cannot resolve every publication outage.

## D4. Preserve a recoverable history

A change set can be available from an independent store while its base checkpoint is missing.
Use the following rules for strict deployments.

- Preserve the existing asynchronous checkpoint export, disclosure comparison and later L1
  attestation. Verify the manifest and **all** parts as a unit from each counted target before
  counting that target toward checkpoint coverage. Apply T and I. Omit an unready optional
  attestation and continue valid change-set advances under the existing bounded retry rules.
  Prepare the coverage check asynchronously on the leader. Co-signers still compare the attested
  manifest with their own export. Each node checks coverage on its own targets before moving its
  cutoff. No co-signer downloads a multi-part checkpoint in the signing loop.
- Advance the backfill cutoff only after the attestation is stable, both minima hold for the
  checkpoint and an independent rebuild verifies its root. Until then retain the prior recovery
  path and its obligations. For this local decision use a background rebuild restricted to the
  node's independent targets. A remote monitoring report cannot authorize cleanup or advance the
  cutoff. Backfill from canonical L1 history even after a missed round, restart
  or leader change. Recheck stored copies periodically. Lag on a redundant target remains visible
  even if the minima are met.
- Before retiring a store, copy and verify the retained history on its replacement. Keep the old
  target available until a clean rebuild succeeds without it. A matching object digest on the
  latest advance alone is insufficient.
- Preserve the cleanup rules, including at least two attested checkpoints, the seven-day stability
  delay and the exit-mode prohibition. Additionally require both minima for each retained checkpoint
  and subsequent required delta, plus a fresh independent rebuild of the target from the retained
  set. Abort if the canonical target or exit state changes during planning. No automatic remote
  deletion is proposed. Keep bucket expiry disabled and maintain IPFS pins.
- In exit mode pin the recovery history for the frozen anchor. Do not move the recovery target to
  a later tip. A rollback invalidates evidence derived from an orphaned anchor. Preserve older
  objects until the canonical path is re-established.

A signer need not replay the entire history in the signing loop. Consequently a later loss of an
old object can leave a new advance signable while recovery is degraded. Keep these two facts
separate in status. Do not claim operator-independent recovery while the rebuild is stale or failed.

## D5. Verify from outside the operator network

Run an independently operated, read-only verifier using [RebuildClient](../framework/publication/src/main/java/org/yanoproject/x/framework/publication/RebuildClient.java)
and the existing `gw publication verify` workflow. Extend the tool where necessary. A standalone
tool needs no host activation. Any optional in-node service must use the plugin catalog and
bounded shutdown. Do not add a second proof implementation.

1. Pin the chain identity and anchor thread from verified deployment inputs. Obtain the canonical
   stable anchor from an independent Cardano source, or the referenced frozen anchor in exit mode.
   Record its outpoint, height, root, mode and L1 observation point.
2. Start with empty scratch storage. Allow only approved independent sources. Disable member APIs,
   local spools, saved proofs and unrestricted automatic fallback to member URLs. Verify the public
   discovery path separately. Use bounded reads, disk budgets and cancellation.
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

Expose the configured and observed minima, pending reason and age, last stable and verified heights,
last successful clean rebuild time and duration, verification lag, root age, backfill and independent
store lag through status and bounded-cardinality Prometheus metrics. Keep exact roots and outpoints
in the dated evidence report. Avoid account IDs, URLs, credentials, hashes and error text as metric
labels. Alert on missing or stale verifier reports as well as explicit failures. A stopped monitor
must not leave a permanent green status.

## D6. Qualification and rollout

| Test | Required observation |
|---|---|
| T = 2, I = 1, two member stores only respond | Leader and co-signers remain pending. An independent success releases the gate after recheck |
| T = 2, I = 2, two buckets under one independent operator | Total passes, independent count is one. Duplicate aliases never inflate either count |
| A corrupt independent copy, a late callback, a restart, or an override request | No signature based on that evidence. Recovery requires matching fresh reads |
| A checkpoint is missing a part, but previous history survives | Cutoff stays put. Earlier reconstruction succeeds and the checkpoint alarm remains |
| Different independent stores hold successive deltas | Report union recovery separately from individual failures |
| A required delta disappears everywhere outside the members | Clean rebuild fails even if member APIs work. Repair, verify and record recovery time |
| Heartbeats continue during an outage | Root age grows, deadline alerts fire, and the verifier never reports the tip as covered |
| L1 rollback or freeze during verification | Discard orphaned evidence and rebuild the canonical or frozen target |
| Every member API is offline | Rebuild from independent stores and L1, generate an eligible exit, verify the L1 payout and reconcile. Repeat with one external provider down |

Implement and review in three increments under #227.

1. Add settings, identity vectors, CLI and manifest validation, target counting and the signing gate.
   Verify unchanged default digests and identical app-chain replay across different local store layouts.
2. Add checkpoint coverage, backfill and retention tests, the external verifier and status reporting.
   Reuse the file demo for the existing policy. Exercise strict mode with S3-compatible and pinned IPFS
   providers, including outage, restoration and handover.
3. Repeat the recovery matrix with independent operators on an authorized test network. Record
   publication and withdrawal latency, storage cost, bytes replayed, recovery time and payout evidence.
   Update the publication guide, handover runbook and client trust labels before enabling the policy.

**Trade-off.** A mandatory independent read creates a new reason to stall. Requiring every store to
respond would make each one a veto. A warning alone permits the original failure. The two minima
allow redundancy while making the cost explicit. A colluding threshold can bypass an off-chain
gate. Enforcing availability against that adversary requires a separate L1-verifiable protocol.
