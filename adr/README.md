# Yano X architecture decisions

This directory retains the Yano decisions that define the Yano X repository boundary and its
extension contracts. The files are copied at the repository split boundary so Yano X development
does not require a sibling Yano checkout.

| Decision | Why it is here |
|---|---|
| [ADR-029](029-repository-split-analysis.md) | Original repository-split inventory, options, and rationale |
| [ADR-030](refactoring/030-repository-split-yano-x-execution-plan.md) | Repository ownership, execution phases, naming, packaging, and release gates |
| [ADR-011](app-layer/011-plugin-architecture.md) | Host/plugin SPI, catalog, compatibility, isolation, and lifecycle contract |
| [ADR-008.1.1](app-layer/008.1.1-own-message-sender-seq-order.md) | Accepted, implemented: amends core ADR-008.1 I1.2 with invariant I1.2a — a node takes, signs, pools and relays its own sender-seqs in one ordered step after concurrent admission, so an accepted message is never dropped behind its own later seq on the submitting node (cross-node reordering and loss are ADR-060 scope) |
| [ADR-031](app-layer/031-composable-state-machine-foundation-and-portable-proofs.md) | Reusable state-machine, capability, composition, and portable-proof contract |
| [ADR-031.1](app-layer/031.1-declarative-event-bindings-for-composite-workflows.md) | Implemented (experimental, unreleased): declarative event bindings that compose catalog state machines into atomic cascades through a committed, restricted-CEL binding IR |
| [ADR-031.2](app-layer/031.2-guided-declarative-binding-editor.md) | Implemented (experimental, unreleased): catalog-driven binding authoring in Studio, safe YAML round trips, CLI-authoritative validation and rehearsal explanation; no runtime or deployment authority in the editor |
| [ADR-031.3](app-layer/031.3-policy-plane-declarative-admission-rules.md) | Accepted, in progress (experimental): the policy plane, forbid-only admission rules for composite components, evaluated by the cascade engine with verified kernel facts; one additive host fact contract |
| [ADR-031.4](app-layer/031.4-policy-plane-typed-views-state-reads-and-map-writes.md) | Accepted, in progress (experimental): policy-plane typed views — rules read kernel-decoded state (governed parameters, tiers, statuses) and quantify over authenticated-map writes with verified per-write coverage; host defaults folded into unreleased API level 12 |
| [ADR app-layer/038](app-layer/038-topic-policy-integration-schemas-rules-and-tooling.md) | Implemented and locally qualified (unreleased): the Yano X side of the core topic registry — one schema engine, typed payload and writer rules, topic CLI and Studio, delegated clients |
| [ADR-038](038-yano-x-documentation-site.md) | Public documentation site, its content strategy, and the AI ingestion layer |
| [ADR-039](039-geographically-distributed-deployment-automation.md) | Provider-neutral deployment to Contabo, Hetzner Cloud, DigitalOcean, existing VMs, or mixed placement using a locally promoted showcase ZIP; §19 (proposed) deploys sealed applications |
| [ADR-040](040-product-specific-user-interfaces.md) | Separately deployable Yano X product UIs with runtime node discovery, beginning with EUTxO (scoped by ADR-055) |
| [ADR-041](041-trust-preserving-l1-observation-delivery-and-consensus-recovery.md) | Quorum-certified recovery and durable L1 observation delivery without adding an operator or external oracle as a new authority |
| [ADR-042](042-l1-observation-and-eutxo-settlement-lifecycle.md) | End-to-end L1 observation, different-tip consensus behavior, and EUTxO deposit/withdrawal settlement lifecycle |
| [ADR-043](043-late-bound-l1-epoch-observer-activation.md) | Additive, forward-only activation design for new epoch observers without resetting retained chains |
| [ADR-044](044-yano-x-independent-review-and-gaps.md) | Independent implementation review, closure audit, and remaining gaps |
| [ADR-045](045-yano-x-release-readiness.md) | Release and deployment-posture readiness assessment |
| [ADR-046](046-out-of-the-box-product-portfolio.md) | Candidate out-of-the-box products under `products/`, selection criteria, capability coverage, and sequencing, for discussion (scoped by ADR-055) |
| [ADR-047](047-attestation-and-certificate-service.md) | Attestation and Certificate Service: certificate format, offline verification model, CLI, and browser UI over a stock doc-trail chain (scoped by ADR-055) |
| [ADR-048](048-evidence-desk.md) | Evidence Desk: browser UI for the role workflow and the evidence product, with in-browser actor signing, proof-bound records, and a document-review release adapter (scoped by ADR-055) |
| [ADR-049](049-trust-and-status-registry.md) | Trust and Status Registry: config-only registry chain on the governed authenticated map, proof-answering client and CLI, Bitstring Status List and TRQP service, verifier console (scoped by ADR-055) |
| [ADR-050](050-verifiable-explorer.md) | Verifiable Explorer: verify-on-ingest indexer core and stock modules over the public REST API, content archiver, row and state bundles verified offline, read service, CLI, and console (scoped by ADR-055) |
| [ADR-051](051-digital-product-passport-starter.md) | DPP Starter: configuration-only Digital Product Passport prototype on the governed authenticated map, certification round, committed claims with disclosure, public portal with GS1 Digital Link resolver, operator gateway, offline-verifiable passports, console; not the DPP product of ADR-026 (scoped by ADR-055) |
| [ADR-052](052-data-attestation-feed-starter.md) | Data Attestation Feed Starter: configuration-only observation ledger on the governed authenticated map, source-signed observations, the feed-aggregation-v1 rule recomputed by every verifier, round records closed through an approval round with independent publishers, candidate datum for the deferred Cardano executor, portal, gateway, console; not the oracle pipeline of ADR app-layer/012 (scoped by ADR-055) |
| [ADR-053](053-console-signing-modes-and-guided-operation.md) | Console signing modes and guided operation: a signing gateway and write view for the trust registry, gateway and browser-held-key modes in the trust registry console with the other consoles deferred, guided lifecycle steps derived from the chain, and no sessions or passwords in any product (scoped by ADR-055) |
| [ADR-055](055-first-preview-release-scope.md) | First preview release scope: the product apps and consoles (Attest, Trust Registry, Verifiable Explorer, DPP Starter, Attestation Feed, Evidence Desk) are removed; Evidence, Cardano History and eUTxO remain; the project CLI and Studio follow in later phases |
| [ADR-056](056-simple-app-chain-setup.md) | Proposed: simple app-chain setup. A coordinator creates and seals a chain, operators send public member cards and join; private keys never leave their machines; CLI first, then join links, then a local setup UI; replaces the project CLI and the Studio blueprint page (amends ADR-055 Phases 2–3) |
| [ADR-059](059-cardano-asset-gateway-and-multi-asset-payments.md) | Accepted, in progress: optional Cardano asset gateway (multi-asset deposit observer, anchored-claim vault with co-signed batch settlement and a delayed permissionless proof exit (genesis-selectable PROOF_ONLY mode), L1 maturity/status brake, thread-authenticated payout confirmation, reconciliation), CIP-8 wallet authorization with session grants, and a multi-asset account payment ledger as its first consumer; the EUTxO bridge adopts shared helpers byte for byte (issues #110, #109) |
| [ADR-061](061-cip113-programmable-token-custody.md) | Accepted: custody of CIP-113 programmable tokens in the ADR-059 asset gateway. Each asset's vault is a smart wallet `(programmable_logic_base, custody stake script)` whose withdraw handlers (a custody script and an exit delegate) apply ADR-059's vault rules; julc and Aiken custody backends (julc default, pinned, differentially tested); origin-bound deposits from ordinary transfers or issuance under approved, versioned wiring, so third-party re-spends never credit; payouts to smart wallets; Yano X-built transactions; a per-asset `ISSUER_CONTROLLED` trust label (issuer freeze, seizure, retroactive rules, protocol upgrade authority), with seizure shortfalls flagged by reconciliation and a governed `ISSUER_HOLD` |
| [ADR-065](065-open-asset-vault-and-governed-listing.md) | Accepted: an optional open vault fixed at genesis that can custody any native token in per-asset lanes, credited only after a threshold-governed `ASSET_REGISTER` listing; held deposits of unlisted tokens are claimed by their owner after listing or released for a normal-mode refund; julc and Aiken backends (the smaller is the default), differentially tested |
| [ADR-066](066-asset-controls-and-composable-payments.md) | Proposed: per-account controls in the `asset-payments` ledger — issuer-signed freeze and seizure for CIP-113 vaults that declare them at genesis (mirroring the issuer's L1 powers, never exceeding them), a governed member account hold, and no control that refuses an L1-driven step or the escape hatch; plus a plan-form kernel so the ledger can join declarative composites (bindings, admission rules) while the standalone machine keeps working |
| [Phase evidence](refactoring/baselines/) | Executed baselines and regression evidence for Phases A-F |

The canonical pre-split history remains in the Yano repository. After extraction, decisions owned
by Yano X evolve here; host-contract changes that affect both repositories must be reflected in
both decision sets.

Commands, Gradle paths, and artifact IDs recorded in ADRs before ADR-030 are point-in-time
pre-split evidence. Use the repository [build guide](../docs/BUILD_AND_TEST.md), current
`settings.gradle`, and [artifact inventory](../config/artifacts-v1.json) for executable commands and
published coordinates. Links to core-owned decisions intentionally point to the Yano repository;
the decisions themselves were not duplicated into Yano X.
