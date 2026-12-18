# ADR-074 — Payment-chain trust model and settlement assurance profiles

- **Status** — Proposed, 2026-12-15; revised in r2 and r3 (2026-12-18, see the revision history). No runtime or
  script change in this proposal.
- **Risk** — medium. It changes no consensus rule, script or wire format. It defines the trust claims that every
  client surface shows and the classification they are derived from, so a wrong mapping would misstate custody to
  users.
- **Tracking** — [Payments roadmap #227](https://github.com/bloxbean/yano-x/issues/227).
- **Baseline** — [Integration #224](https://github.com/bloxbean/yano-x/pull/224) at `3f1f45827`.
- **Builds on** — [ADR-059](059-cardano-asset-gateway-and-multi-asset-payments.md) §3, D8, D8d, D8e, D8g and D9,
  [ADR-066](066-asset-controls-and-composable-payments.md) D5 and D9, [ADR-071](071-bounded-live-state.md) D2 and D3,
  [ADR-072](072-asset-gateway-deployment-ceremony.md), and [ADR-075](075-independent-publication-and-verification.md)
  for the proposed publication rule.
- **Amends** — ADR-059 D18 and D8g §9 (the trust label). D7 maps the existing labels to this ADR's vocabulary, moves
  the source of a client's custody classification from the node's `info.trust` to the sealed identity and verified
  script hashes, and qualifies the `published` wording of ADR-059 §3 ("unconditionally in `published`") and D8g §9.

## Context

A merchant sees a finalized transfer at height 105. Cardano still anchors height 100. If the gateway
enters exit mode now, the exit proof concerns height 100. A receipt for 105 remains evidence of a
certified payment, but cannot pay the merchant from the frozen root. Even perfect replication of
height 100 cannot close that gap.

There is a second, independent question. If enough members sign a false balance at height 100, a
correct membership proof can faithfully reproduce it. A user needs to know both who can authorize
a payout and how to recover the evidence needed for an exit.

## Decision

**What is new here.** This ADR adds:
- the three-property vocabulary (D1);
- classification of a vault by its weakest permitted custody path, with the inventory of those paths (D2);
- the client progress levels (D3);
- one failure matrix shared by qualification and user documentation (D5);
- one classifier, with shared vectors, as the source of every claim (D6);
- the mapping to the existing D18 labels (D7).

The rest restates ADR-059 and is cited, not changed: the federated reference profile (D8, D18), `PROOF_ONLY` as a
future option (D8e), the escape-hatch triggers (D8g §3), the data-availability modes (D8g §7) and the guarantee table
(§13a, which already says that a ZK profile helps only if it also disables proof-free `Settle` and co-signed
`Accept`).

### D1. State three guarantees separately

Every payment deployment should describe these three properties. A single “verified” badge hides
which check passed.

| Property | Question | Evidence |
|---|---|---|
| Root validity | Who determines that the new balances follow from authorized transactions? | Current member threshold, or a future transition proof checked on Cardano |
| Vault authorization | What does Cardano require to accept a deposit or spend custody funds? | The deployed validator and the action being taken (D2 inventory) |
| Exit data | Can a user obtain proofs for the exact root the exit script reads? | Genesis availability mode, retained objects or saved proofs, and a dated verification report ([ADR-075 D5](075-independent-publication-and-verification.md)) |

Assume the intended network, domain, script hashes and genesis identity have been verified. Assume
Cardano remains available and final beyond the selected stability depth. A deeper rollback is an
incident requiring reconciliation. An exit also requires the relevant credentials, fees, valid
inputs and L1 inclusion. Issuer restrictions and governed actions remain part of the asset's rules
(ADR-066 D9 labels them per asset). This ADR makes no unconditional promise that every balance is
immediately spendable.

### D2. Classify settlement by the weakest permitted custody path

| Profile | D18 custody label | Root accepted by Cardano | Normal settlement and acceptance | Remaining trust |
|---|---|---|---|---|
| Federated (current) | `FEDERATED_COSIGNED_WITH_ESCAPE_HATCH` | Member threshold | Co-signed `Settle` and `AcceptCosigned` are available alongside proof paths | A signing threshold can approve an invalid root or authorize a false operation |
| Proof-only (future opt-in option, ADR-059 D8e) | Its own label (D8e), named by the proof-only validator ADR | Member threshold | Require proofs against an eligible root for withdrawals, and for deposit acceptance if Q1 is decided that way. Remove the signature-only alternatives | Members can still certify a fabricated root |
| Validity-proven (research) | None yet | L1 verifies a proof of the transition from the previous accepted root | Every custody path must follow from authenticated L1 facts and proved state or an equivalent batch proof | Depends on the rule set, proof system, verifier, script integrity and upgrade authority. Data withholding and stalled production remain possible |

Only **federated** is implemented. ADR-059 D8e records disabling `Settle` as a future option. Whether proof-only must
also remove `AcceptCosigned` is open (Q1). Until Q1 is decided, a proof-only claim must say whether it covers
withdrawals only or acceptance as well. An existing vault would need a separately reviewed migration to new scripts,
including outstanding claims (ADR-059 D8d `MIGRATE`, which needs framework addition 7).

**What proof-only buys.** Proof-only does not stop a colluding threshold, because members still certify the root.
It changes where a false payout must appear: every payout must be proven under an anchored, threshold-signed root
before L1 releases value. A false payout is then attributable to the signers of one specific anchored root. It does
**not** guarantee a public-visibility window before payment. In NORMAL mode the vault measures maturity from the
claim's own `reservedAtMs` (`AssetVaultValidator.claimsProved`), a value the root asserts, so a fabricated claim can
already be mature when it is first anchored. In EXIT mode user claims carry no maturity check at all. A window
measured from first anchoring would need an L1 record of when each claim was first anchored, which the scripts do
not keep. This ADR does not propose one. Detecting that the root itself is false needs executable publication: full
transactions that a third party can re-execute. The redacted publication of D4 does not provide that, and this ADR
defers it to a dedicated design (see Alternatives).

These names describe requirements. They do not introduce a
`settlement.mode` switch. A relayer choosing proof transactions cannot upgrade a vault whose
validator still allows co-signing alone. Classify each vault and disclose the weakest applicable
path for a payment involving multiple vaults. Every path in the inventory below must be checked,
including refunds, migration, governance and changes of authority, before a stronger guarantee is claimed.

**Custody path inventory.** These are the redeemers of every script that spends or gates custody in the current
reference gateway. The dedicated vault is
[AssetVaultValidator](../capabilities/asset-gateway-onchain/src/main/java/org/yanoproject/x/assets/onchain/AssetVaultValidator.java)
(actions dispatched in `actionValid`). The open vault (`OpenVaultValidator`, ADR-065) and the CIP-113 vault
(`ProgrammableVaultValidator`, ADR-061) apply the same rules per lane or through their withdraw handler. Their
EXIT-only actions run in `OpenVaultExitDelegate` and `ProgrammableVaultExitDelegate` under the same requirements.
The open vault adds `RefundReleased`.

| Script · redeemer | Mode | What L1 requires | Federated | Proof-only |
|---|---|---|---|---|
| Anchor thread (`AnchorValidatorV2`) · advance, heartbeat, member handoff (ADR-059 D8b) | — | Threshold of the anchored member set | Permitted | Permitted. This is the root-validity assumption, not a custody path |
| Vault · `Settle` | NORMAL | Threshold signatures (V9); `USER_WITHDRAWAL` claims only; no proof; one shard insert per claim | Permitted | Removed (D8e) |
| Vault · `Exit` | NORMAL | Claim leaf under the anchor root; `reservedAtMs + exitDelayMs` elapsed and status `ACTIVE`, or a user claim past its maximum age; governed `SWEEP_OPERATIONAL` only with `ACTIVE`; no user signature (it pays the claim's recipient) | Permitted | Permitted (proof-backed; delay per D8e) |
| Vault · `Exit` | EXIT | User claims under the frozen root; no delay or status check; no user signature | Permitted | Permitted (user path) |
| Vault · `SweepExit` | NORMAL | Governed `SWEEP_UNATTRIBUTED` claim under the anchor root for one unaccepted outpoint; `ACTIVE` and `exitDelayMs` elapsed | Permitted | Permitted (proof-backed) |
| Vault · `AcceptCosigned` | NORMAL | Threshold signatures; deposit-shaped inputs merge into custody; no proof | Permitted | Removed under Q1 option A; kept under option B |
| Vault · `AcceptProved` | NORMAL, EXIT | Credit record under the anchor root (NORMAL) or the frozen root (EXIT) | Permitted | Permitted |
| Open vault · `RefundReleased` | NORMAL | `UNCREDITED(RELEASED)` record under the anchor root (ADR-065); the deposit's `refundKeyHash` signs | Permitted | Permitted |
| Vault · `RefundAbsent`, `RefundUncredited` | EXIT | Absence, or an `UNCREDITED` record, under the frozen root; the deposit's `refundKeyHash` signs | Permitted | Permitted (user path) |
| Vault · `BalanceExit` | EXIT | Exit leaf under the frozen root; one escape-id insert; the holder's `holderKeyHash` signs | Permitted | Permitted (user path) |
| Vault · `Consolidate` | EXIT | Permissionless merge of accepted inputs; no payout | Permitted | Permitted (no value leaves custody) |
| Vault · `Follow` | — | Never an action | — | — |
| Shard (`AssetShardValidator`, `ProgrammableShardValidator`) · `InsertBatch` | Any | Only with its vault's spend; ids absent, then inserted | Follows the vault action | Follows the vault action |
| Forced inbox (`ForcedInboxValidator`) · request mint, burn | Any | The requester signs the mint; a burn returns the requester's lovelace once the record is under the anchor root, or in EXIT | Permitted | Permitted (moves no vault custody) |
| Exit-mode thread (`ExitModeThreadValidator`) · `EnterExitMode` | NORMAL → EXIT | Permissionless: (a) stale anchor; (b) an inbox request absent under the anchor root past its deadline; (c) an anchored `PAUSED` or `HALTED` status past `maxPauseMs` | Permitted | Permitted |
| Governed claims (ADR-059 D8d) | NORMAL | Created by a threshold-governed ledger transition; payable only through `Exit` or `SweepExit`; `MIGRATE` is not yet available | Permitted | Permitted. Creation stays with the threshold: part of the residual false-root risk |
| CIP-113 issuer actions (ADR-061) | Any | The issuer's token logic, outside the vault scripts | Asset rule (`ISSUER_CONTROLLED`) | Unchanged by the profile |

Proof-only therefore means that every row is proof-backed, a user path, or moves no custody. The exceptions are the
anchor advance and the creation of governed claims, which remain the threshold's: that is the residual false-root
risk. Acceptance step 1 fixtures cover every row of this table.

For the current reference vault, `Settle` checks threshold signatures, claim kind and payout
constraints. Members check the transaction against their own committed state before signing.
Cardano does not require claim inclusion for that action. Proof-based `Exit` checks a claim against
the applicable root and the script's timing, status and duplicate-payment rules. An anchored claim
proof cannot establish how the root was computed.

A conformance test should conserve the total while moving 900 units from Alice to an unrelated
account without her authorization. Use an asset whose controls grant no `FORCED_TRANSFER` power and
issue no issuer command: a valid ADR-066 D5 forced transfer is an authorized movement
(`AssetControlsIssuerTest.aForcedTransferMovesAvailableBalanceAndWritesItsRecord`). A balance-sum
check passes. A proof of inclusion under the resulting fabricated root can also pass. A validity
verifier must reject that transition even with all member signatures. This is the distinction the
profile labels must preserve.

### D3. Describe progress and recovery independently of the profile

The client should expose the following evidence separately, including height and root where relevant.

1. **Finalized on the app ledger.** Verify the certificate and transaction outcome under the pinned
   chain identity. Inclusion alone cannot establish a successful payment.
2. **Covered by an anchor.** Verify the outcome against a root on the canonical Cardano anchor
   thread. Block 105's outcome root sits in its per-block entry, which stays in state and is provable under any later
   root, such as the anchored root at 110 ([ADR-071 D2](071-bounded-live-state.md)). State at height 105 itself is
   proven through `entry(106)` under that later root (ADR-071 D3). Clients use the SDK verifiers:
   `OutcomeProofVerifier.verifyFor` (`framework/proof-verifier`, used with `AppChainClient.outcomeProof`) and
   `verifyOutcomeProof` in the payments client (`examples/payments-client/src/lib/outcomes.ts`). Report the L1
   confirmation depth separately. A later transfer can change the balance.
3. **Recoverable at a specific root.** Identify the live or frozen root and the relevant balance,
   claim or deposit proofs. Check L1 payout records and eligibility. A saved proof for a different
   root does not qualify. A successful reconstruction describes a point in time: show the ADR-075 D5
   report it comes from, with its height, root and date.
4. **Paid on Cardano.** Match the actual payout transaction, asset, amount and recipient and apply
   the configured stability rule. A submitted transaction or reserved claim is insufficient.

These observations can occur independently. A merchant can choose to accept app-ledger
finality for small purchases, while requiring stable anchored evidence for larger deliveries. The
client must show the unanchored exposure in either case.

### D4. Make availability choices explicit

| Genesis mode | D18 label | Recovery when member APIs disappear |
|---|---|---|
| `none` | `OPERATORS_ONLY` | Depends on already saved, sufficient proofs for the required root |
| `member-retention` (default) | `MEMBER_RETENTION` | A surviving member can supply retained proofs. With every member gone, the user needs saved proofs |
| `published` | `PUBLISHED` | An independent reader can rebuild from the Cardano thread while a complete history stays retrievable from a store that outlives the operators. It can also use suitable saved proofs |

In `published`, exits without operators are therefore conditional on that history staying retrievable. ADR-059 §3
and D8g §9 word this as unconditional. D7 amends that wording. ADR-075 adds an opt-in minimum of independent reads at
signing time (D1–D3 there) and an external verifier (D5 there). Neither makes retention permanent.

Published data includes balances and claims. Redacted entries suffice to reconstruct the commitment,
but do not provide a full transaction history for independent execution. Obtain explicit deployment
agreement on disclosure before sealing the chain. Distinguish publication policy from actual
retrievability as specified in ADR-075. A pruning tier is a local storage choice, independent of
the genesis mode.

### D5. Use one failure matrix for qualification and user documentation

The following applies to the current gateway with its forced inbox and exit thread deployed.
The [gateway runbook](../docs/appchain/deployment/payments-gateway-runbook.md) defines the timing
and operational prerequisites. The timeouts are ADR-059 D8g §8 script parameters: `heartbeatTimeoutMs` and
`forcedDeadlineMs` default to 72 h, `maxPauseMs` to 7 d. An exit-mode trigger opens an **eligibility window**:
`EnterExitMode` checks it against the anchor current at the time of entry, and exit mode, once entered, is terminal.

| Event | Expected outcome | Limit or required action |
|---|---|---|
| Leader unavailable, sufficient members remain | Consensus can change view | Check anchor and settlement roles separately. A new proposer need not own either role |
| All operators stop | After `heartbeatTimeoutMs` a participant can submit the exit-mode transaction | Recover at the frozen root with applicable proofs. Later unanchored transfers are outside it |
| A valid claim remains unpaid | A proof exit can become eligible after the delay | Check status and L1 nullifiers. A competing payout must not pay twice |
| Operators ignore a request | Submit a forced request on L1. Once its deadline passes, and while the current anchored root still lacks its record, anyone can enter exit mode (trigger b) | Establish eligibility against anchored state; trigger (b) also needs an anchor update after the deadline, otherwise trigger (a) applies once the anchor is stale. Local submission alone is insufficient. A record anchored later closes the window if nobody has entered exit mode |
| An anchored pause persists | Once `sinceMs + maxPauseMs` passes while the anchored status is `PAUSED` or `HALTED`, anyone can enter exit mode (trigger c) | A resume anchored after that point still closes the window if nobody has entered exit mode yet (`ExitModeThreadValidator.pausedValid` reads the current anchor's root). Anchor the resume before the deadline to avoid the window |
| Stores fail while heartbeats continue | The root may stop advancing even while the anchor is fresh | Monitor root age and forced and pause deadlines. Heartbeats alone keep trigger (a) from firing; triggers (b) and (c) still can |
| A required object disappears | Try another verified source, earlier checkpoint and deltas, or saved proofs | Report unavailable if reconstruction fails. Missing data is never proof of zero balance |
| A threshold colludes | Current custody can fail even with perfect publication | Independent operators and monitoring reduce exposure. Neither can invalidate a permitted L1 spend |
| A root is valid but data is withheld | Even a future validity proof cannot supply an exit witness | Enforce a separate availability policy and test reconstruction without members |

### D6. Establish the source of each claim

Derive descriptions from the sealed identity and verified script artifacts in the deployment
ceremony. The identity may come from the sealed file, a manifest pinned by digest, or a node of the client's own
organisation (the [ADR-076 §3](076-state-history-archive.md) trusted-node rule). The label is always computed from that
identity, never copied from `info.trust`. An unpinned manifest is a discovery aid. An unknown script, unsupported version or conflicting
identity must leave assurance unknown and prevent a readiness claim. Never infer enforcement from
an operator setting, the latest observed transaction, or a successful proof download.

**One classifier.** One deterministic Java classifier is the single source. It lives in
`capabilities/asset-gateway-cardano-support`, next to `GatewayDerivation`, which the `appchain gateway` commands and
the exit-app builder already share. Its inputs are the sealed identity, the verified script hashes and, for the
threshold, verified anchor evidence: the canonical anchor datum (member keys and threshold) at a stated L1
observation point. Genesis and script hashes give only the initial roster, because an ADR-059 D8b handoff changes the
member set and threshold without changing any script hash (`AnchorValidatorV2` authorizes an advance against the
spent datum; `MpfAnchorLib.signedByThreshold` checks `Settle` and `AcceptCosigned` against the referenced anchor's
members). Its output is:
- the custody label (D7);
- the permitted custody paths per the D2 inventory;
- the data-availability mode, with ADR-075's independent minimum;
- the domain, and the applicable threshold with the anchor height and L1 point it was read at.

A versioned vector file in that module's test resources is asserted by the Java test. The TypeScript clients import
the same file and test their mirror of the classifier against it, as they do today with
`receipt-proof-vectors-v1.json` (`examples/payments-client/src/test/receiptVectors.ts`). An unknown script hash, an
unsupported classifier or vector schema version, or a conflicting identity yields `UNKNOWN`. It never falls back to
the node's label.

The CLI, SDKs, payments client and exit app show the classifier's result. Include the
domain, applicable threshold, permitted custody paths, availability mode, anchor height, and the
source and time of any live verification. Show unknown or stale evidence explicitly. Do not include
node-local health, store locations or timestamps in consensus state.

### D7. Map the existing D18 labels; derive, do not trust, the custody classification (new in r2)

The D18 names stay the only machine-readable labels. The D2 profile names are prose for documentation. No second
wire vocabulary is introduced.

| Existing label (ADR-059 D18) | Where it appears today | This ADR |
|---|---|---|
| `FEDERATED_COSIGNED_WITH_ESCAPE_HATCH` | `info.trust.label`, a constant (`AssetPaymentsDomainApi.TRUST_LABEL`); payments client `src/lib/trust.ts`; exit-app builder `ApiServer` | Federated profile (D2) with the escape hatch deployed (D5). Name unchanged |
| A proof-only label | Not yet defined | ADR-059 D8e gives proof-only its own label. The proof-only validator ADR names it |
| A validity-proven label | Not yet defined | Research only |
| `PUBLISHED` | `info.trust.dataAvailability.label`; the exit app derives it from the pinned manifest (`examples/exit-app/web/src/lib/trust.ts`) | D4 `published`. The field also states ADR-075's independent minimum, and the wording becomes conditional (D4) |
| `MEMBER_RETENTION` | As above | D4 `member-retention` |
| `OPERATORS_ONLY` | As above | D4 `none` |
| `ISSUER_CONTROLLED`, `ISSUER_CAN_FREEZE_ACCOUNTS`, `ISSUER_CAN_FORCE_TRANSFERS`, `ISSUER_CAN_PAUSE_TRANSFERS`, `KYC_POLICY` | Per vault, `trustLabels` in the vault and controls views | Asset rules (D1). Unchanged. Shown per asset next to the profile |

**What carries the classification.** The classifier (D6) computes the custody label and the data-availability mode
from the identity (D6: the sealed file, a manifest pinned by digest, or a node of the client's own organisation) and
the verified script hashes. The label is always computed from that identity, never copied from `info.trust`. `info.trust` remains the node's statement. It also carries
the node-local notices that only the node can know, such as `independentStoreLagging` and "no independent store
declared"; clients keep showing those as the node's observations. The exit app already words the data-availability
label from the pinned manifest rather than from the builder. The payments client changes from rendering
`info.trust` to rendering the classifier's result.

**When they disagree.** A client shows its own classification and marks the node's label as disagreeing. The
readiness check fails, and the client never upgrades a claim on the node's word. When the client cannot classify,
because of an unknown script hash or no verified identity, it shows `UNKNOWN` and presents the node's label only as
an unverified statement.

**Wording to change with the implementation.** ADR-059 §3 ("unconditionally in `published`") and D8g §9 ("exits
work with every operator gone"), the `PUBLISHED` meaning in `DataAvailability.Mode`, and `DATA_AVAILABILITY_TEXT` in
the payments client. Each becomes conditional on retrievable history, as the exit app's text already is ("for as long
as a store keeps that data").

## Implementation sequence and acceptance

1. **Current profile.** Add the D6 classifier, its vector file and shared conformance fixtures for
   the existing vault and deployment manifest, covering every row of the D2 inventory. Demonstrate a
   co-signed settlement, a delayed proof exit, and exactly one payout when they race. Run the vectors
   on the CLI, the Java SDK, the payments client and the exit app, and require identical results. An
   unknown validator and a manifest claiming a stronger profile must fail the readiness check. A
   node label that disagrees with the classification must show as disagreeing (D7).
2. **Recovery.** Reproduce the 105/100 example, stale, censored and paused triggers, including a
   record or resume anchored after a deadline and before anyone enters exit mode, a heartbeat
   during a store outage, and a saved proof for the wrong root. Repeat recovery with no member APIs.
   Record the frozen root, reconstructed proof, L1 payout and per-asset reconciliation.
3. **Before proof-only deployment.** Decide Q1. Require a separate validator ADR, versioned script identities,
   genesis derivation, its D18 label and cost measurements. Demonstrate rejection of signature-only settlement,
   and of signature-only acceptance if Q1 is decided that way, even with a full threshold. Document the residual
   false-root risk.
4. **Before claiming validity.** Specify and independently review authenticated L1 deposit consumption,
   user and session authorization, replay prevention, per-asset conservation, issuer rules, exits,
   nullifiers and every privileged transition. Reject a transfer lacking authorization even when
   totals balance and every member signs. Bind proofs to the domain, prior root, new root and public
   inputs. Benchmark on-chain verification and proving before selecting a proof system.

## Alternatives and consequences

A higher threshold alone leaves the same authority in place. Publishing more replicas improves
recovery but leaves validity unchanged. An optimistic dispute protocol would require a challenge
window, executable witnesses and L1 adjudication. The current redacted publication format alone
cannot support that claim. Defer that choice, and executable publication generally, to a dedicated design.

A second set of wire labels next to D18 was rejected (D7): two vocabularies would drift, which is the failure D1 warns
about.

This proposal retains the federated gateway as the baseline and makes its limitations visible.
It authorizes no deployment and changes no chain identity. A stronger profile requires new
versioned artifacts and qualification against the runbook's mainnet gates.

## Open questions

- **Q1. Should proof-only cover deposit acceptance too?**
  - *Option A:* yes. Proof-only removes `AcceptCosigned` as well as `Settle`. Acceptance then needs `AcceptProved`
    against an anchored credit record. Cost: one MPF proof per deposit input, and acceptance waits for the credit to
    be anchored.
  - *Option B:* no. Proof-only covers withdrawals only. Its label states that acceptance stays co-signed, so a
    colluding threshold can still merge a deposit into custody without an anchored record.
  - *Lean:* A. The profile then means one thing: every movement of custody value is proven under an anchored root
    first. The cost is acceptance latency: a deposit waits until its credit is in an anchored root. That wait is not
    bounded by the anchor interval, because heartbeats can continue while root advances stall (ADR-059 D8g §7: "A
    fresh anchor no longer means a current root"). Decide no later than the proof-only validator ADR.
    D2, the inventory table and acceptance step 3 are written to stay valid under either option.

## Revision history

- **r1** (2026-12-15): initial proposal.
- **r2** (2026-12-18; responds to the review of `bd050869f` by reviewer1 (F1–F14), Fable (P1-1 to P3-10) and Codex
  (C1–C8, numbered in the order given)):
  - F1, P1-2 → new D7: the D18 label mapping, the classifier as the source of the custody classification, the
    behaviour when it disagrees with `info.trust`, and the conditional `published` wording. **Amends** line added.
    D2 and D4 tables gain a D18 label column.
  - F2 → D6: one Java classifier next to `GatewayDerivation`, plus a shared vector file; `UNKNOWN` rules;
    acceptance step 1 runs the vectors on every surface.
  - F3 → D2: custody path inventory covering every redeemer of every custody-relevant script.
  - F4 → D2 "What proof-only buys": attributability, its limit, and executable publication deferred.
  - F5 → D3 level 2 cites ADR-071 D2 and D3 and the SDK verifiers.
  - F6 → "What is new here" at the top of the Decision.
  - F10 → D1, D3 and D6 reference the report defined in ADR-075 D5.
  - F13, P2-3 → Risk line and Open questions (Q1). D2 and acceptance step 3 made consistent with Q1 being open.
  - F14 → "app ledger" in prose.
  - P3-9 → D2: "Proof-only (future opt-in option, ADR-059 D8e)".
  - C4 → D2 conformance fixture: an asset without the `FORCED_TRANSFER` power and no issuer command.
  - C6 → D5: trigger (b) and (c) rows rewritten as eligibility windows; the pause deadline is not irreversible.
    Acceptance step 2 adds the late-record and late-resume cases.
- **r3** (2026-12-18; responds to the review of `136228a07`: Fable approved the design with nits; Codex raised two
  P1, three P2 and three P3, numbered C9–C16 across both ADRs in the order given; Fable's are F-P2-2 to F-P3-8):
  - C9 (P1) → D2 "What proof-only buys": maturity runs from the root-asserted `reservedAtMs`
    (`AssetVaultValidator.claimsProved`), EXIT has no maturity check, so proof-only gives attributability, not a
    visibility window. No validator change is proposed.
  - C11 (P2) → D6: verified anchor evidence is a classifier input for the threshold, which D8b handoffs change
    without changing script hashes.
  - F-P2-3 → D6, D7: the identity may come from the sealed file, a digest-pinned manifest or an own-organisation node
    (ADR-076 §3); the label is always computed, never copied from `info.trust`.
  - F-P3-7 → "What is new here": §13 → §13a.
  - C14 (P3) → D2 inventory: the user signatures (`refundKeyHash` on refunds, `holderKeyHash` on `BalanceExit`).
  - C15 (P3) → Q1 lean: acceptance latency is not bounded by the anchor interval.
