# ADR-074 — Payment-chain trust model and settlement assurance profiles

- **Status** — Proposed, 2026-12-15. No runtime or script change in this proposal.
- **Tracking** — [Payments roadmap #227](https://github.com/bloxbean/yano-x/issues/227).
- **Baseline** — [Integration #224](https://github.com/bloxbean/yano-x/pull/224) at `3f1f45827`.
- **Builds on** — [ADR-059](059-cardano-asset-gateway-and-multi-asset-payments.md) §3, D8 and D9,
  [ADR-072](072-asset-gateway-deployment-ceremony.md) and [ADR-075](075-independent-publication-and-verification.md)
  for the proposed publication policy.

## Context

A merchant sees a finalized transfer at height 105. Cardano still anchors height 100. If the gateway
enters exit mode now, the exit proof concerns height 100. A receipt for 105 remains evidence of a
certified payment, but cannot pay the merchant from the frozen root. Even perfect replication of
height 100 cannot close that gap.

There is a second, independent question. If enough members sign a false balance at height 100, a
correct membership proof can faithfully reproduce it. A user needs to know both who can authorize
a payout and how to recover the evidence needed for an exit.

## Decision

### D1. State three guarantees separately

Every payment deployment should describe these three properties. A single “verified” badge hides
which check passed.

| Property | Question | Evidence |
|---|---|---|
| Root validity | Who determines that the new balances follow from authorized transactions? | Current member threshold, or a future transition proof checked on Cardano |
| Vault authorization | What does Cardano require to accept a deposit or spend custody funds? | The deployed validator and the action being taken |
| Exit data | Can a user obtain proofs for the exact root the exit script reads? | Genesis availability mode, retained objects or saved proofs, and a dated reconstruction result |

Assume the intended network, domain, script hashes and genesis identity have been verified. Assume
Cardano remains available and final beyond the selected stability depth. A deeper rollback is an
incident requiring reconciliation. An exit also requires the relevant credentials, fees, valid
inputs and L1 inclusion. Issuer restrictions and governed actions remain part of the asset's rules.
This ADR makes no unconditional promise that every balance is immediately spendable.

### D2. Classify settlement by the weakest permitted custody path

| Profile | Root accepted by Cardano | Normal settlement and acceptance | Remaining trust |
|---|---|---|---|
| Federated (current) | Member threshold | Co-signed `Settle` and `AcceptCosigned` are available alongside proof paths | A signing threshold can approve an invalid root or authorize a false operation |
| Proof-only (proposed direction, ADR-059 D8e) | Member threshold | Require proofs against an eligible root for withdrawals and deposit acceptance. Remove signature-only alternatives | Members can still certify a fabricated root |
| Validity-proven (research) | L1 verifies a proof of the transition from the previous accepted root | Every custody path must follow from authenticated L1 facts and proved state or an equivalent batch proof | Depends on the rule set, proof system, verifier, script integrity and upgrade authority. Data withholding and stalled production remain possible |

Only **federated** is implemented. ADR-059 D8e considers disabling `Settle`. This proposal also
requires removing `AcceptCosigned` before describing the whole vault as proof-only. An existing
vault would need a separately reviewed migration to new scripts, including outstanding claims.

These names describe requirements. They do not introduce a
`settlement.mode` switch. A relayer choosing proof transactions cannot upgrade a vault whose
validator still allows co-signing alone. Classify each vault and disclose the weakest applicable
path for a payment involving multiple vaults. Check delegated scripts and privileged paths, including
refunds, migration, governance and changes of authority, before claiming a stronger guarantee.

For the current reference vault, [AssetVaultValidator](../capabilities/asset-gateway-onchain/src/main/java/org/yanoproject/x/assets/onchain/AssetVaultValidator.java)
checks threshold signatures, claim kind and payout constraints on `Settle`. Members check the
transaction against their own committed state before signing. Cardano does not require claim
inclusion for that action. Proof-based `Exit` checks a claim against the applicable root and the
script's timing, status and duplicate-payment rules. An anchored claim proof cannot establish how
the root was computed.

A conformance test should conserve the total while moving 900 units from Alice to an unrelated
account without her authorization. A balance-sum check passes. A proof of inclusion under the
resulting fabricated root can also pass. A validity verifier must reject that transition even with
all member signatures. This is the distinction the profile labels must preserve.

### D3. Describe progress and recovery independently of the profile

The client should expose the following evidence separately, including height and root where relevant.

1. **Finalized on the app chain.** Verify the certificate and transaction outcome under the pinned
   chain identity. Inclusion alone cannot establish a successful payment.
2. **Covered by an anchor.** Verify the outcome against a root on the canonical Cardano anchor
   thread. Report the L1 confirmation depth separately. A later transfer can change the balance.
3. **Recoverable at a specific root.** Identify the live or frozen root and the relevant balance,
   claim or deposit proofs. Check L1 payout records and eligibility. A saved proof for a different
   root does not qualify. A successful reconstruction describes a point in time.
4. **Paid on Cardano.** Match the actual payout transaction, asset, amount and recipient and apply
   the configured stability rule. A submitted transaction or reserved claim is insufficient.

These observations can occur independently. A merchant can choose to accept app-chain
finality for small purchases, while requiring stable anchored evidence for larger deliveries. The
client must show the unanchored exposure in either case.

### D4. Make availability choices explicit

| Genesis mode | Recovery when member APIs disappear |
|---|---|
| `none` | Depends on already saved, sufficient proofs for the required root |
| `member-retention` (default) | A surviving member can supply retained proofs. With every member gone, the user needs saved proofs |
| `published` | An independent reader can rebuild from the Cardano thread and a complete retrievable object history. It can also use suitable saved proofs |

Published data includes balances and claims. Redacted entries suffice to reconstruct the commitment,
but do not provide a full transaction history for independent execution. Obtain explicit deployment
agreement on disclosure before sealing the chain. Distinguish publication policy from actual
retrievability as specified in ADR-075. A pruning tier is a local storage choice, independent of
the genesis mode.

### D5. Use one failure matrix for qualification and user documentation

The following applies to the current gateway with its forced inbox and exit thread deployed.
The [gateway runbook](../docs/appchain/deployment/payments-gateway-runbook.md) defines the timing
and operational prerequisites.

| Event | Expected outcome | Limit or required action |
|---|---|---|
| Leader unavailable, sufficient members remain | Consensus can change view | Check anchor and settlement roles separately. A new proposer need not own either role |
| All operators stop | After the stale-anchor timeout a participant can submit the exit-mode transaction | Recover at the frozen root with applicable proofs. Later unanchored transfers are outside it |
| A valid claim remains unpaid | A proof exit can become eligible after the delay | Check status and L1 nullifiers. A competing payout must not pay twice |
| Operators ignore a request | Submit a forced request on L1. An unrecorded request past its deadline can support exit mode | Establish eligibility against anchored state. Local submission alone is insufficient |
| An anchored pause persists | The pause trigger can allow exit mode | A local resume must reach the anchor before the deadline to clear that condition |
| Stores fail while heartbeats continue | The root may stop advancing even while the anchor is fresh | Monitor root age and forced deadlines. Heartbeats alone do not guarantee the stale trigger will fire |
| A required object disappears | Try another verified source, earlier checkpoint and deltas, or saved proofs | Report unavailable if reconstruction fails. Missing data is never proof of zero balance |
| A threshold colludes | Current custody can fail even with perfect publication | Independent operators and monitoring reduce exposure. Neither can invalidate a permitted L1 spend |
| A root is valid but data is withheld | Even a future validity proof cannot supply an exit witness | Enforce a separate availability policy and test reconstruction without members |

### D6. Establish the source of each claim

Derive descriptions from the sealed identity and verified script artifacts in the deployment
ceremony. A manifest is a discovery aid. An unknown script, unsupported version or conflicting
identity must leave assurance unknown and prevent a readiness claim. Never infer enforcement from
an operator setting, the latest observed transaction, or a successful proof download.

The CLI, SDKs, payments client and exit app should consume the same interpretation. Include the
domain, applicable threshold, permitted custody paths, availability mode, anchor height, and the
source and time of any live verification. Show unknown or stale evidence explicitly. Do not include
node-local health, store locations or timestamps in consensus state.

## Implementation sequence and acceptance

1. **Current profile.** Add shared conformance fixtures for the existing vault and deployment
   manifest. Demonstrate a co-signed settlement, a delayed proof exit, and exactly one payout when
   they race. Verify all client surfaces give the same classification. An unknown validator and a
   manifest claiming a stronger profile must fail the readiness check.
2. **Recovery.** Reproduce the 105/100 example, stale, censored and paused triggers, a heartbeat
   during a store outage, and a saved proof for the wrong root. Repeat recovery with no member APIs.
   Record the frozen root, reconstructed proof, L1 payout and per-asset reconciliation.
3. **Before proof-only deployment.** Require a separate validator ADR, versioned script identities,
   genesis derivation and cost measurements. Demonstrate rejection of signature-only acceptance
   and settlement even with a full threshold. Document the residual false-root risk.
4. **Before claiming validity.** Specify and independently review authenticated L1 deposit consumption,
   user and session authorization, replay prevention, per-asset conservation, issuer rules, exits,
   nullifiers and every privileged transition. Reject a transfer lacking authorization even when
   totals balance and every member signs. Bind proofs to the domain, prior root, new root and public
   inputs. Benchmark on-chain verification and proving before selecting a proof system.

## Alternatives and consequences

A higher threshold alone leaves the same authority in place. Publishing more replicas improves
recovery but leaves validity unchanged. An optimistic dispute protocol would require a challenge
window, executable witnesses and L1 adjudication. The current redacted publication format alone
cannot support that claim. Defer that choice to a dedicated design.

This proposal retains the federated gateway as the baseline and makes its limitations visible.
It authorizes no deployment and changes no chain identity. A stronger profile requires new
versioned artifacts and qualification against the runbook's mainnet gates.
