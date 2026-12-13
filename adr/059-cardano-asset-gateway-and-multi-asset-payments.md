# ADR-059 — Cardano asset gateway, with a multi-asset payment ledger as its first consumer

- **Status:** Accepted (2026-12-01, r26), M4a complete (r29). Design approved by reviewer3 (r8), review A, Fable (r11), and review B, Codex (r13). Approved by reviewer3 (r8) and by review A, Fable (r11). The maintainer decided D8 in r3 and the open questions in r4. r15 to r23 record the rules settled while implementing M4, and r25 those settled while implementing M4a's forced requests (see the revision history). r28 records the design of M4a's data availability (modes, publication, outcome roots for receipts) and the leader handover runbook, approved by Fable after review with Codex. r30 names the exit-mode thread and the shard tokens after their scripts (carrier-token provenance).
- **Issues:**
  - [#110](https://github.com/bloxbean/yano-x/issues/110): generic Cardano asset ingress and
    settlement framework.
  - [#109](https://github.com/bloxbean/yano-x/issues/109): multi-asset, account-based payment app
    ledger backed by Cardano L1.

  This ADR covers milestone 1 of both issues ("ADR and inventory / threat model").
- **Evidence base:** `origin/main` at `00274933` (2026-11-17). Every Yano X path and line below
  was read at that commit.
- **Related (Yano X):**
  - ADR-041: trust-preserving L1 observation delivery
  - ADR-042: L1 observation and EUTxO settlement lifecycle
  - app-layer/utxo/001: EUTxO ledger and Cardano bridge
  - app-layer/utxo/009: claim settlement and vault conditions
  - app-layer/011: plugin architecture
  - app-layer/031 and 031.1: composable state machines and event bindings
  - app-layer/031.3: policy plane
  - app-layer/038: topic policies and session keys
  - ADR-057: framework extraction
  - ADR-058: execution runtime SPI (open PR #107)
- **Related (Yano core):**
  - app-layer/039: topic registry, which lists CIP-8 as a v1 non-goal at l.166
  - ADR-063: standalone application ledger and host API
- **Fulfils:** ADR app-layer/utxo/001 l.368-370 says: "A future generic L1 transaction co-signing
  SPI is permitted only through a separate ADR after the bridge implementation demonstrates a
  reusable need." This ADR is that separate ADR, and it covers settlement as a whole.
- **Risk:** high. The design moves real Cardano value, adds on-chain validators, and adds a
  consensus path that verifies end-user wallet signatures.

## 1. Context

Issue #110 asks for one reusable layer that brings Cardano assets into an app ledger and pays
them back out, so application authors write business logic instead of another bridge. Issue
#109 asks for the first account-based application on that layer: users deposit ADA or
registered native tokens, transfer them with wallet-signed or session-signed intents, and
withdraw part or all of a balance while the ledger keeps running.

Yano X already has one bridge: the EUTxO Cardano bridge (`ledgers/eutxo/bridge-cardano`,
`ledgers/eutxo/bridge-onchain`). This ADR starts from what that code actually does, not from
the component list in #110.

### 1.1 What exists today

Reusable framework pieces (all in Yano X since ADR-057):

| Piece | Where | Relevance |
|---|---|---|
| Block-scoped L1 observers | `L1ObserverProvider` / `L1Observer` (`framework/api/.../appchain/l1view/`). `observe(slot, blockHash, Block)` returns `List<L1Observation>` (`L1Observer.java:42`) | Ingress and confirmation observation. Every validator recomputes; the proposer injects stability-deep facts as `~l1/<id>` messages; followers verify (`L1ObservationService.java:333-370`). The observer sees only the parsed block, not resolved inputs. |
| Observation identity and order | `L1Observation(observerId, anchor, eventOrdinal, slot, blockHash, claim)`. `key()` includes `eventOrdinal` (`L1Observation.java:43, 224-226`). Canonical order is slot, block hash, observer id, anchor, ordinal (`L1Observation.java:228-256`), not position in the block | One transaction may carry several observations. The order of facts within a block is not L1 transaction order. |
| Consensus-pinned observer identity | `L1ObserverProvider.consensusIdentity(...)` (`L1ObserverProvider.java:26`) | Claim schema and ABI changes fail startup instead of forking silently. |
| Durable observation journal | `L1ObservationJournal`, wired at `AppChainSubsystem.java:1115` | Delivery metadata. A deep rollback below a finalized observation quarantines the node; it does not undo state. ADR-041 is still marked Proposed even though the journal exists. |
| Stability depth | `yano.app-chain.l1.stability-depth`. Observers refuse to start when it is 0 (`AppChainSubsystem.java:1124-1130`) | One depth per chain. No per-observer depth. |
| Deterministic effects | `AppEffectEmitter.emit(EffectIntent)`; executors through `AppEffectExecutorFactory` (`framework/cardano-api/.../effects/AppEffectExecutorFactory.java:17`) | Outbox for settlement. Delivery is at least once, so the executor must be idempotent on `idHash`. |
| Effect results | `~fx/result`. The check is at `FxKernel.java:288`; the rule (any member, or a designated signer list) is in `EffectsSettings.java:56-58` | One member's attestation. It must never confirm value movement. |
| Script anchoring | `ScriptAnchorService` (`framework/cardano/.../ScriptAnchorService.java:80-101`) advances a thread-NFT UTxO under `anchor.ak` (`framework/cardano-onchain/aiken/validators/anchor.ak`) | The anchor is an L1-visible state root. The rules that matter here: a threshold of the **input** datum's members must sign (`anchor.ak:91-99`); height increases strictly; identity fields are preserved. Followers adopt the anchor identity from the first sign request (`ScriptAnchorService.adoptOrMatchIdentity`, l.938). |
| On-chain proof library | `sdk/proof-onchain`: `MpfAnchorLib.acceptedAnchor(...)` returns `AnchorRoot(stateRoot)` only (`MpfAnchorLib.java:18`). `MpfOnChainVerifier.verifyInclusion(proof, root)` takes key and value from the proof (`MpfOnChainVerifier.java:29-52`) | A script can authenticate the anchored root and verify inclusion. Binding the key and value is the caller's job (`sdk/proof-onchain/README.md`). Measured cost of one inclusion with two folds: 445,952,815 CPU and 1,462,219 memory units (`README.md:9`). |
| State proof retention | Proof pruning keeps proofs from a height derived from the tip (`AppLedgerRuntime.java:4072-4082`) | A proof at the latest L1 anchor's height can be pruned while that anchor is still the one in use. |
| Delegated session keys | Topic registry: `TopicWire.Delegation(...)` (`TopicWire.java:371`); `WriteStatement(..., delegationHash)` (l.392); single-use statement entries; revocation in `TopicRegistryKernel` (l.325) | Ed25519 session keys scoped to a topic namespace, with expiry and revocation, but no amount limits. |
| Atomic multi-machine transitions | Java `CompositeWorkflow` and declarative `EventBindingWorkflow` (ADR-031.1). Component state keys are `CompositeCommitmentV1.componentKey(componentId, localKey)` (`CompositeCommitmentV1.java:50-66`) | Two machines can commit in one block transaction. Inside a composite, physical keys are namespaced per component. |
| Block time | `AppBlock.timestamp` is the proposer's clock. Voters reject a timestamp more than `maxForwardSkewMs` ahead (`AppChainEngine.java:1269`) | This is the consensus clock for intent expiry. |
| Plugin catalog | 15 contribution kinds: 4 core plus 11 from the Yano X framework (`AppLedgerContributionKindsTest.java:19-46`). `effect-executor` comes from `framework/cardano-api` | Activation is always explicit through configuration. |

### 1.2 The EUTxO bridge, measured

**Wired at runtime**
- Three observers: `eutxo-vault-deposit-v1`, `eutxo-withdrawal-confirmation-v1` and
  `eutxo-batch-withdrawal-confirmation-v1`.
- The `eutxo-settlement` effect executor. `EutxoSettlementExecutorFactory` builds
  `QuickTxSettlePipeline`, `SettlementCosignService` (which implements the nested
  `BatchSettlementExecutor.ThresholdCosigner`) and `PipelinedSettlementExecutor`.
- A domain API.
- Manifest: `ledgers/eutxo/bridge-cardano/src/main/resources/META-INF/yano/plugins/org.yanoproject.x.eutxo.bridge.cardano.json`.

**Never constructed by the runtime**
- `WithdrawalCoordinator`, `FileSettlementJournal`, `HttpExternalSettlementSigner`,
  `BatchSettlementExecutor` (the class itself), `VaultWithdrawalTransactionBuilder`,
  `DepositAcceptanceBuilder`, `BridgeRollbackGuard` and `BridgeDoctor`. Of these, only tests and
  READMEs reference them.
- `ProofWithdrawalTransactionBuilder` is also never constructed, but it has a main-source caller,
  `ProofWithdrawalRelayClient.prepare` (l.31-39). That client is itself unwired.

**ADA only**
- The deposit observer rejects outputs that carry a native asset
  (`AcceptedVaultDepositObserver.java:210-226`).
- The confirmation observers reject native assets (`BatchWithdrawalConfirmationObserver.java:188-203`).
- The co-signer's custody check rejects multi-asset bodies (`SettlementClaimsView.java:124-126`).
- The vault validator checks lovelace equality positionally (`SettlementVaultValidator.java:229-233, 267-278`).
- ADR-042 §15.2 item 5 makes ADA-only a property of the initial settlement profile.

**Settlement journal on the wired path**
- It is in memory (`EutxoSettlementExecutorFactory.java:85, 96-99`).
- Restart safety comes from re-reading committed state and the on-chain nullifier.

**Protocol-neutral parts**
- `SettlementCosignService` and `SettlementCosigner`. The custody check is passed in as a
  `Predicate<byte[]>`.
- `CardanoSettlementBackend`, `NodeSettlementBackend` and `CclNodeAdapters`.
- `ValidTransactions`, `BridgeDatumPreflight`, `ObserverConsensusIdentity` and `BridgeRollbackGuard`.
- The journals. `FileSettlementJournal` uses claim-id keys with a 32-byte-hex rule;
  `BatchSettlementJournal` uses effect keys.
- The on-chain MPF library.

**EUTxO-bound parts**
- Every claim record and datum in `ledgers/eutxo/contracts`.
- The claim-id derivation.
- `SettlementClaimsView`.
- The ledger's `importDeposit` and `confirmWithdrawal`.

**Vault (ADR app-layer/utxo/009, implemented)**
- `SettlementVaultValidator` has two paths:
  - a threshold-signed Settle path;
  - a permissionless Exit path, armed only after a fallback delay. It proves claims against a
    bridge-specific root thread.
- Payout claim ids must equal, in order, the ids inserted into exactly one paired nullifier shard
  (l.157-161, 339-359).
- The continuation output carries a batch marker datum.
- Nullifiers live in 16 shard threads under a one-shot policy (`ShardThreadPolicy`).
- ADR-UTXO-009 §13 records two gaps:
  - the fallback-delay floor is not enforced on chain;
  - with `updatedAtMillis = 0`, Exit is armed from genesis.
- No runtime service advances the bridge root thread.

### 1.3 What does not exist

- **A native-asset or multi-asset observer.** `address-deposit` reports lovelace only.
- **A native-asset payout executor.** `cardano.payment` (`connectors/effects-cardano`) builds ADA
  outputs only.
- **A multi-asset ledger.** Stdlib `balances` is a single-unit account ledger. It has `MINT`, has
  no burn, and spending is bound to the member who sends the envelope (`BalancesContract.java:16-28, 40-44`).
- **CIP-8 / COSE_Sign1 verification**, in either repository.
  - `EutxoL2SessionKey.fromCip8Signature` derives a key from a signature; it does not verify one.
  - cardano-client-lib 0.8.0-pre7 ships `cardano-client-cip8` and `cardano-client-cip30`.
    `CIP30DataSigner.verify(DataSignature)` checks the signature and the address. It takes no
    expected account, domain, nonce or expiry.
- **A general end-user account-key SPI.** Users who are not members authorize through topic
  writer proofs, ADR-019 actor keys, or application-specific keys. These always arrive inside a
  member-signed envelope.
- **In-script verification of the app ledger's `FinalityCert`.**
- **A public write class for domain APIs.** `DomainApiAccess` offers `READ`, `PRIVILEGED` and the
  reserved `INTERNAL`. Message submit needs `SUBMIT` (`AppChainResource.java:142`).

## 2. Goals and non-goals

**Goals**

1. One optional, plugin-packaged Cardano asset gateway for ADA and native fungible assets. It
   covers deposit observation, settlement execution, payout confirmation and reconciliation.
2. A small deterministic contract that any state machine can consume, whatever its execution
   model: accounts, virtual UTxOs or pools.
3. A reference custody profile in which any relayer can pay out a certified, matured claim
   without custody keys, with an L1-visible brake.
4. Reusable Cardano wallet authorization: CIP-8 through CIP-30 `signData`, plus owner-authorized
   session keys.
5. The #109 payment ledger as the first consumer. A named second consumer that does not use
   accounts (D17a) validates the contract before it is frozen. The EUTxO bridge adopts shared
   helpers with no change in behaviour.

**Non-goals**

These follow #110 §14 and #109's non-goals:
- trustless exit against a colluding threshold. The escape hatch (D8g) covers operators that are absent, censoring or keep the domain paused. *(r28)* Without operators, it works unconditionally only in `published` mode; in `member-retention`, while one member organization serves proofs or the user has saved proofs; in `none`, with operator or saved proofs (D8g §7);
- a universal vault script;
- liquidity shared across applications;
- swaps, issuance or lending;
- a DEX product;
- changes to EUTxO bridge semantics or script hashes;
- a new contribution kind or host SPI in v1, except the framework's `membership-handoff-gate`
  kind (§7 item 4, r16) and *(r28)* the `state-publication-store` kind (§7 item 14);
- production funds before §12's gates close.

**Scope reductions, stated explicitly:**
- Owner recovery after the owner loses the wallet key (owner rotation itself is in D14a).
- Automatic refunds of uncreditable deposits (D6, Q3).
- Per-asset confirmation depth (D5).
- Consolidation without a payout outside exit mode (Q8; `Consolidate` exists in exit mode, r15).

## 3. Threat model and trust assumptions

### Parties

**Cardano consensus**
- Assumed honest.
- Treated as final beyond the chain's stability depth.
- Deeper rollbacks are incidents (D15b).

**App ledger members** (n keys, threshold t)
- They certify blocks and advance the anchored root.
- A colluding threshold can anchor a fabricated root, and once claims mature (D8a) it can
  authorize payouts from the reference vault. This is the custody assumption; it restates
  ADR-UTXO-009 §7.2 and §13.3.
- The quorum can also censor users and can engage the brake.
- A minority below threshold cannot move funds or forge facts.
- Liveness follows the framework's consensus threshold. With the illustrative 3-of-4, one faulty
  member is tolerated.

**Liveness-only parties.** These can delay or stop progress but have no authority over facts or
funds:
- the scheduled proposer and the anchor leader (the node with `anchor.enabled`), per ADR-042 §3;
- the settlement relayer, per ADR-UTXO-009 §11.3;
- the application gateway, which relays user intents.

**End users**
- Untrusted.
- They sign intents with wallet keys or session keys.
- A stolen session key is limited by its grant until the grant is revoked.

**Anyone on L1**
- Untrusted.
- They can author any output, datum or token, and any payment to a vault address.
- They can submit **any `Exit` transaction the vault script accepts**. The `Exit` path has no
  co-signer, so its safety rests on the script (D8) and on the consumer accepting only
  script-authenticated facts (D10).
- A `Settle` transaction needs the threshold's signatures. Its safety rests on the members' body
  check (D9) plus the shared script rules V4-V8.

### Secrets

- member signing keys and anchor co-signing keys;
- relayer fee wallets, which hold no custody authority;
- user wallet keys, which never leave the wallet;
- session private keys, which stay in the client as non-extractable WebCrypto keys where
  available.

### Trust boundaries

1. **L1 → observer → finalized `~l1/*` message.** Operators never author facts (ADR-042).
2. **User intent → state machine.** Only the state machine decides.
3. **Finalized state → anchored root → L1 vault script.** Only the script releases value.
4. **Local executor → L1 transaction.** The executor has liveness only.

### Trust labels (D18)

The reference profile is labelled `FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`. Every chain uses it in
v1 (D8e):
- the threshold co-signs payouts;
- once a reserved, anchored claim is older than `exitDelayMs` (L1 time), anyone can pay it.

The label also carries the escape hatch (D8g):
- if operators censor a forced withdrawal or stop anchoring, anyone can put the vault into exit
  mode;
- in exit mode, every user withdraws their balance as of the last anchored root.
- *(r28)* how far that works without operators depends on the data-availability mode (D8g §7):
  unconditionally in `published`; in `member-retention`, while one member organization serves proofs or the
  user has saved proofs; in `none`, with operator or saved proofs.

The label also states two limits:
- a colluding threshold can still steal by anchoring a false root. A future ZK validity profile
  removes this (§13a);
- if the threshold's keys are lost, the anchor stops advancing. The heartbeat timeout then lets
  users exit through exit mode (§11).

## 4. Pinned references

| Ref | Version | Used for |
|---|---|---|
| CIP-0008 Message Signing | cardano-foundation/CIPs `86b89208` (2026-06-04), Status: Active | COSE_Sign1 layout and `Sig_structure` (l.103-120). The `hashed` unprotected header, which l.253-262 says MUST be present. |
| CIP-0030 dApp-Wallet Web Bridge | cardano-foundation/CIPs `695efa05` (2026-10-13), Status: Active | `api.signData` profile (l.350-368, quoted below). `api.getNetworkId` (l.273-277). |
| RFC 8152 (COSE) | §§3-4.4, as cited by CIP-0008 | `Sig_structure` is signed over the received protected-header bytes. |
| RFC 8949 | §4.2.1 | Core deterministic encoding: map keys are sorted by bytewise order of their encodings. |
| Conway ledger CDDL | IntersectMBO/cardano-ledger `9ef91412` (2026-07-19), `eras/conway/impl/cddl/data/conway.cddl` | `asset_name = bytes .size (0 .. 32)` (l.52); `value = coin / [coin, multiasset<positive_coin>]` (l.174); `multiasset<a0> = {* policy_id => {+ asset_name => a0}}` (l.178); `positive_coin = 1 .. max_word64` (l.193). The value grammar puts no bound on the number of assets. |
| cardano-client-lib | 0.8.0-pre7 (`gradle/libs.versions.toml:4`) | A differential oracle for the cryptographic step only (D13). |

CIP-0030 `signData`, from l.354-368:

- **Key selection:** "The payment key from `addr` will be used for base, enterprise and pointer
  addresses to determine the EdDSA25519 key used. The staking key will be used for reward
  addresses."
- **`COSE_Sign1` headers:**
  - `alg` (1) must be `EdDSA` (-8);
  - `kid` is optional;
  - `"address"` must be the raw address bytes.
- **Payload:** "The payload is not hashed and no `external_aad` is used."
- **`COSE_Key`:** must have `kty` OKP (1), `alg` EdDSA (-8), `crv` Ed25519 (6) and `x` (-2), the
  public key.

**Conflict between the two CIPs.** CIP-0008 requires the `hashed` header and prescribes hashing
in two hardware-wallet cases. CIP-0030 says the payload is not hashed. D13 accepts an absent
`hashed` header as an interoperability exception, rejects `hashed: true`, and leaves the
hardware-wallet case as Q5.

## 5. Decisions

### D1. An optional capability built only from existing contribution kinds

The gateway is a set of libraries plus one runtime bundle. The bundle contributes only existing
kinds:
- `l1-observer` (CONSENSUS);
- `effect-executor` (PRIVILEGED_LOCAL);
- `domain-api` (PRIVILEGED_LOCAL), offering read routes and unsigned-transaction builders.

The consuming application ships its own `app-state-machine`.

The gateway introduces no new contribution kind and no new host SPI. *(r28)* The framework adds one more
kind for publication stores, `state-publication-store` (§7 item 14); `framework/publication` is a pure library
and the stores are plugin contributions. Framework additions are
listed in §7: an additive `MpfAnchorLib` result, a proof-retention floor, and a membership handoff
gate. The handoff gate is the one exception: the framework adds a `membership-handoff-gate`
contribution kind (CONSENSUS tier) for it, recorded as a decision under §7 item 4 (r16). Each
addition needs its own API-level review.

Nothing activates because a bundle is installed:
- observers activate through `observers.<id>.type`;
- the executor through `effects.executors.<scheme>.*`;
- the machine through the chain's recipe (ADR app-layer/011 P4/P5).

*Alternatives considered:*
- A new `asset-gateway` contribution kind. Rejected: it needs an API-level bump and a second
  activation path.
- Building the gateway into the framework. Rejected by #110 §3.1 and by the AGENTS.md
  catalog-boundary rule.

### D2. Modules and dependency direction

Names are provisional and are settled in M1 (Q11).

| Module | Kind | Contents |
|---|---|---|
| `capabilities/asset-gateway-contracts` | pure library | Asset and value types, identifiers, CDDL and canonical codecs, deposit/claim/payout/receipt records, the accounting helper (D12), invariant checkers, test vectors. No Cardano client dependency. |
| `capabilities/asset-gateway-cardano-support` | pure library (no manifest) | Protocol-neutral helpers lifted from the EUTxO bridge (D16), plus the vault and shard transaction builder and the shard mirror (D9). |
| `capabilities/asset-gateway-cardano` | runtime plugin bundle | Observers (D5, D10), relayer executor (D9), domain API (deposit instructions, unsigned deposit builder, claim and shard witnesses, reconciliation report, doctor). |
| `capabilities/asset-gateway-onchain` | on-chain artifacts | Julc sources and checked `plutus.json` for: the vault, the shard validator (its own thread policy, r30), the exit-mode thread validator and policy, `ForcedInboxValidator` (minting and spending). *(r23)* Also the Aiken shard backend (`aiken/`, with its checked blueprint and artifact). `anchor.ak` v2 stays in `framework/cardano-onchain` (D8, D8c, D8g). |
| `capabilities/cardano-wallet-auth` | pure library plus a JS SDK piece | CIP-8 verifier, account credentials, intent envelope, session grants (D13). |
| `ledgers/asset-payments/{contracts,ledger,client}` | contracts library, state-machine bundle, client | The #109 payment ledger (D14). |
| `examples/asset-escrow` | example state-machine bundle | The second consumer (D17a). |
| `examples/asset-payments-client` | example | Reference web client and recipe. |

Dependency rules:
- Deterministic modules (`*-contracts`, `cardano-wallet-auth`, the payment ledger, the escrow
  example) never depend on `asset-gateway-cardano` or on network code.
- The EUTxO bridge embeds `asset-gateway-cardano-support`. It never depends on the gateway
  bundle.
- All modules follow `yano-x → yano` and are registered in `config/artifacts-v1.json`.

### D3. Canonical assets and amounts

**`AssetId`**
- Shape: `(policyId: 0 or 28 bytes, assetName: 0..32 bytes)`.
- ADA is `(empty, empty)`. An empty policy with a non-empty name is rejected.
- Names are raw bytes, never tickers or hex.

**Encoding**
- All structures use RFC 8949 §4.2.1 core deterministic encoding with definite lengths. Decoders
  reject non-canonical bytes.
- There is **one ordering**, used for both business logic and the wire: bytewise order of the
  canonical encoding. That order is length-first for byte strings: under one policy, the name
  `ff` sorts before `00 00`.
- r1 defined a second, raw-lexicographic order. It is withdrawn.

**Quantities and counters**
- A `Quantity` is an unsigned 64-bit integer, matching L1 `positive_coin`.
- Balances, reservations and per-claim amounts are checked u64. Overflow rejects only the
  offending command.
- Lifetime counters (`credited`, `paid`) are checked **u128**. Recirculating a fixed supply can
  push them past u64; a u128 counter cannot overflow within any feasible lifetime. A
  deposit-credit transition therefore cannot fail on counter width.

**`AssetValue`**
- A canonical map from `AssetId` to a positive `Quantity`, with no zero entries.
- Its entry count is bounded by the profile; the default is 16.
- L1 values may exceed that bound. D5 defines the bounded summary used for them.

**Display data.** Decimals and tickers are display metadata in the registry. They never enter
arithmetic or identity.

**Vectors.** M1 publishes exact CDDL, tags and byte vectors (V1, V2).

### D4. Domains and identifiers

Every identifier is `blake2b-256(tag ‖ canonical CBOR of its fields)`. Each tag is a distinct
ASCII string ending in `\0`.

| Id | Fields |
|---|---|
| `GatewayDomain` | Address network id, network magic, app ledger chain id, genesis id, application id, profile id, profile version |
| `VaultId` | `GatewayDomain`, `AssetId`, vault ordinal |
| `DepositId` | `VaultId`, accepted L1 tx id, output index |
| `ClaimId` | `GatewayDomain`, `VaultId`, claim kind, application withdrawal key, recipient address bytes, `AssetValue`, `vaultLovelace`, sequence |
| `IntentId` | the hash of the exact signed `IntentEnvelopeV1` bytes (D13) |

**Derivation order, which must be acyclic (resolves the r1 cycle).** Each item depends only on
the items before it:
1. one-shot seeds;
2. `GatewayDomain`;
3. the domain-level scripts (moved here in r8, R7-F1). Neither needs the vault's hash:
   - the exit-mode thread policy and validator, from their seed;
   - **`ForcedInboxValidator(GatewayDomain, anchor identity, exitModeThreadPolicyId)`**: one
     multi-purpose Plutus V3 script. Its policy id equals its script hash, which gives both the
     request-token policy and the exact enterprise inbox address with no cycle;
   - the escape-hatch timeouts.

   The order inside this step is strict:
   1. `exitModeThreadPolicy(seed)`;
   2. `ForcedInboxValidator(…, exitModeThreadPolicyId)`;
   3. `ExitModeThreadValidator(exitModeThreadPolicyId, anchor identity, forcedInboxPolicyId,
      timeouts)`.

   *(r30)* The thread token is named with `ExitModeThreadValidator`'s hash and minted at that
   script's enterprise address (D8g §3), so the name follows step 3 and no parameter changes.

   Trigger (b) can then pin the inbox policy id without a cycle. This order was reviewer3's M4a
   note.
4. `VaultId`, then the shard script `NullifierShardValidator(seed)`, one per vault *(r30)*. It is
   one multi-purpose script and its own one-shot thread policy, so `shardThreadPolicyId` is the
   shard script hash and the shard address is its enterprise address;
5. vault script parameters: the `VaultId` fields, the anchor identity, **`shardThreadPolicyId`**
   (the shard script hash), `exitModeThreadPolicyId`, the claim key prefix and profile parameters;
6. vault script hash, and the vault's **enterprise** address (no stake credential);
7. the shard tokens, minted by the shard script at bootstrap: shard `i` is named
   `[i] ‖ vaultScriptHash` (D8c).

The shard never takes the vault's hash as a parameter: its tokens name the vault, and a shard
spend requires an input at the vault its token names. The vault pins the shard script hash and
reads only the shard tokens that name it. The derivation therefore has no
`vaultScriptHash ↔ shardScriptHash` cycle (R3-F1).

The script hash is **not** part of `VaultId`. It is recorded in the registry next to it.

**When ids are fixed.**
- `ClaimId` is fixed when funds are reserved. Finality evidence and anchors never feed into it.
- `DepositId` is the permanent key that guarantees exactly-once processing (ADR-041 §10).

### D5. Ingress: one generic multi-asset deposit observer; custom observers allowed

The bundle ships observer type `asset-vault-deposit-v1`.

**Settings.** These feed `consensusIdentity`:
- one `GatewayDomain`;
- the vault set: `VaultId`, asset, script hash and address;
- datum bounds: 16 KiB, depth 16 (as in ADR-042);
- the profile's minimum stability depth. Startup fails if the chain's
  `l1.stability-depth` is lower.

**Output shapes.** The vault script guarantees that the shapes are disjoint (D8, rule V7):

| Output at a vault address | Datum | Meaning |
|---|---|---|
| Deposit | `DepositDatumV1(beneficiaryAccount, refundAddress, refundKeyHash, …)`, with its own constructor tag | Creditable if admitted (D6). Spendable by `Settle` or `Exit` only after `Accept` (D8f). |
| Continuation | `VaultContinuationV1(claimIds)`, a different tag | Created by `Settle`, `Exit` or `Accept`. Anyone may also donate one (D8f). Never a deposit. |
| Migration in | `MigrationInV1(sourceVaultId, ClaimId)` | M4b only (D8d). Accepted custody of the target vault from M4b. Until then the observer classifies it but admission records it `UNATTRIBUTED(NOT_A_DEPOSIT)`, and the vault script does not accept it (r15). |
| Floor top-up | `FloorTopUpV1` | Operational ADA, lovelace alone. Never credited. A top-up carrying any token is `UNATTRIBUTED(MIXED_ASSETS)` off chain and is not accepted custody on chain (V10, r15). |
| Anything else | none, or any other datum | Unattributed custody. Never credited. An output with no datum, or with only a datum hash, is spendable too and is recovered by `SWEEP_UNATTRIBUTED` (D8d; the vault's spend entrypoint takes no datum argument, r16). |

**Classification (r15).** The script only ever sees the decoded datum, so the observer classifies an
output by its decoded Plutus Data structure, in any serialization the ledger accepts (compact
constructor tags, the general `102 [index, fields]` form, indefinite lists, chunked byte strings,
non-minimal heads), never by raw tag bytes. A datum whose outermost value is constructor 0 is a
deposit attempt in every encoding, even when its fields cannot be decoded (then it is recorded as
malformed). A `DepositDatumV1` whose `refundAddress` is a pointer address in non-canonical form
(a non-shortest variable-length natural, trailing bytes, or a component beyond the Conway limits)
is malformed too, because the script
can only rebuild the canonical form (D7), so the deposit takes the malformed path to a governed
sweep (D8d).

A vault-spending transaction may not create any output at the vault address other than its single
continuation. This rule is in the script (rule V7). A deposit-shaped output therefore never comes
from a vault spend, and the observer can classify outputs without resolving inputs. This answers
r1's open problem of recirculated custody.

**Per block.**
- Only phase-2-valid transactions are read.
- One observation is emitted per output at a configured vault address, with
  `eventOrdinal = output index`.
- The claim is `AssetDepositClaimV1`:
  - `DepositId` and `VaultId`;
  - the outpoint;
  - the shape;
  - the decoded beneficiary, or a `MALFORMED` reason;
  - a **bounded value summary**:
    - the quantity of the vault's registered asset;
    - lovelace;
    - the count of other assets;
    - `blake2b-256` of the full value CBOR.

  The full value stays on L1 for reconciliation. Every output therefore yields a bounded
  observation, whatever its asset count.
- The observer reports facts and does not decide whether a deposit is creditable (D6).
- It never throws on L1 content (ADR-042 amendment of 2026-10-10).

**Creditable deposit.** All of the following hold:
- the deposit shape;
- exactly one registered asset, the vault's own;
- no other assets;
- a positive quantity.

For a native-token vault, the lovelace in the output becomes the depositor's account-bound
min-ADA credit in that vault (D11). For the ADA vault, all lovelace is credited.

**Flooding.** Each vault output costs its author at least min-ADA on L1. A dust flood is bounded
by that cost and by the journal's back-pressure, which halts intake rather than losing a fact
(ADR-041). §11 records the residual liveness risk.

**Custom observers.** An application with its own datum or staging protocol writes its own
`L1ObserverProvider`. It reuses the support helpers and must emit `AssetDepositClaimV1` through
the same path, so consumers stay unchanged. No callback or webhook can create a deposit
(ADR-041 §7.1, l.402-404).

**Vault set (revised in r5, R3-F4).** In v1 the vault set is **fixed at genesis**.

Adding a vault after genesis would mean changing the observer settings. That changes
`observerProfileDigest`, and on restart `L1ObservationJournal` refuses to start ("L1 observation
journal profile differs from configuration", l.104). `AppChainEngine` also binds a single static
observer digest for every height.

Post-genesis vault addition, and with it the activation of a `MIGRATE` target, therefore waits on
framework addition 7 (§7): observer profiles versioned by height, plus a journal profile
transition. When that exists, a governed `ASSET_REGISTER` commits **before** the new vault's
`activeFromSlot`, and admission checks `observation.slot ≥ entry.activeFromSlot`.

A vault binding is never changed in place (D14).

*Alternatives considered:*
- A runtime codec SPI inside the observer. Rejected for v1: it enlarges the consensus surface.
- Classifying outputs by whether the transaction spends tracked custody. Rejected: the observer
  cannot resolve inputs, and same-block ordering is not L1 order (A-F1, B-F4).

### D6. Exactly-once credit belongs to the consumer; the library makes it hard to get wrong

The consuming machine credits in its own `apply()`.
`DepositAdmission.admit(reader, writer, sequencedObservation, registry)` performs these steps in
one pass over the staged writer:

1. **Check the envelope:**
   - the observer id is the configured one;
   - the anchor equals the claim tx id;
   - `eventOrdinal` equals the output index;
   - slot and block hash match.
2. **Recompute `DepositId`** from the verified domain and outpoint, and compare it with the
   claim's.
3. **Check that `deposit/<DepositId>` is absent.** The check reads staged writes, so two outputs
   of one transaction in one block are handled.
4. **Apply the shape rule, the creditability rule and the registry status.**
5. **Write the deposit record:**
   - `CREDITED`;
   - `UNCREDITED(reason)`;
   - `UNATTRIBUTED`, for non-deposit shapes;
   - `OPERATIONAL`, for top-ups.
6. **Return a credit instruction**, which the caller must apply in the same transition.

The record and the credit commit together or not at all. A replayed observation is a no-op (I1).

**Uncreditable inputs are never errors.** These include:
- unregistered or paused assets;
- malformed datums;
- the wrong domain;
- mixed assets;
- a zero amount.

They are recorded and counted as unattributed custody (D15). The v1 profile has no automatic
refund. Unattributed custody can leave the vault only through a governed sweep claim (D8d). Q3
covers a later staging profile with depositor refunds.

**Deep rollback.** A deep L1 rollback below a credited deposit triggers the journal quarantine
(`DEEP_L1_ROLLBACK_BELOW_FINALIZED_OBSERVATION`) and the incident procedure in D15b. ADR-042 §1
item 8 says: "a rollback behind finalized value halts and reconciles". Nothing compensates
automatically.

### D7. Settlement starts with an effect at the reserving transition; effect results never confirm

When a consumer authorizes a withdrawal, the same `apply()` does the following:

1. **Feasibility.** It checks that the claim can be paid, and rejects it otherwise:
   - the recipient is a Shelley **payment** address on the domain's network, never a reward address;
   - the recipient address is not a script address;
   - a pointer recipient is in canonical form: slot, transaction index and certificate index as
     shortest CIP-19 variable-length naturals and nothing after them (r15), within the Conway
     ledger's limits, slot below 2^32 and both indexes below 2^16 (r16). The vault script
     rebuilds a payout's raw address bytes and never decodes the recipient, so a padded pointer
     could never be paid. `CardanoAddresses.payableRecipient` is the shared check, and builders
     emit only the canonical form;
   - an ADA claim is at least the governed `minAdaPayout`.
2. **Reservation.** It moves the amount from available to reserved.
3. **Claim records.** It writes:
   - `claim/<ClaimId>` with status `RESERVED`;
   - the **claim leaf** at the key the vault script derives (D8, rule V2).

   The leaf value is `ClaimLeafV1(ClaimId, VaultId, claim kind, AssetValue, vaultLovelace,
   recipient, reservedHeight, reservedAtMs)`. `reservedAtMs` is the reserving block's
   `AppBlock.timestamp`. It is immutable. Status lives under a separate key, and the leaf
   is never deleted.
4. **Effect** (revised in r5 and r6, R3-F9). Claims queue per shard. The ledger emits one `asset.settlement.batch`
     effect per batch, triggered by a soft cap or by elapsed time. It is `APP_FINAL` and
     `ResultPolicy.CHAIN`, as the EUTxO `l1.settlement` effect is. *(r19)* Whatever result closes
     a batch, `CONFIRMED`, `FAILED` or `EXPIRED`, re-queues every claim of it still `RESERVED` in
     committed state. Only a committed payout observation takes a claim out of settlement, so a
     `Settle` that was included and then rolled back is batched again. A batch holds at most
     `settlement.batch-size` claims and at most what the chain's effect payload limit carries; its
     expiry must lie within the chain's effect expiry window, checked at startup. With the default
     `settlement.batch-wait-ms` of 0 a claim is batched in the block that reserves it; a non-zero
     wait is judged only when a later block runs, so it needs regular traffic. *(r20)* A token claim
     whose `vaultLovelace` is below `settlement.min-queued-vault-lovelace` (default 1,300,000, the
     min-UTxO of any single-asset payout at 4,310 lovelace per byte) is never queued: it stays
     `RESERVED` and payable by `Exit`, and churns no effects (D11). *(r24)* The domain API reports
     such a claim's lifecycle as `EXIT_ONLY`, and `GET info` reports the threshold as
     `minQueuedVaultLovelace`, so a client can refuse the withdrawal before it is signed.
   - **Effect results never change claim status** (D10).

**Who authors a claim.** Every field of a claim comes from finalized state. A relayer chooses
none of them.

**Confirmation.** Only the payout observer (D10) confirms. `~fx/result` is one member's
attestation (`FxKernel.java:288`), so it may drive local telemetry but never claim status
(ADR app-layer/011 §12).

**Claim status.**
- Consensus lifecycle: `RESERVED → PAID`, or `PAID_MISMATCH`, which halts (D10).
- Derived views:
  - `EXIT_ELIGIBLE`: the claim is anchored, `reservedAtMs + exitDelayMs ≤` the current L1 time,
    and either the domain status leaf is `ACTIVE` under that anchor, or this is a user claim past
    its maximum age, `reservedAtMs + exitDelayMs + maxPauseMs ≤` L1 time (V3, D8a);
  - `SETTLEMENT_PENDING`: waiting for a co-signed batch.
- `SUBMITTED` is relayer telemetry only.

**No release in v1.** A reserved claim is never returned to a balance, because it stays payable on
L1 (I8). Expiry with enforceable invalidation is Q7.

### D8. Reference custody profile: `anchored-claim-vault-v1` (rewritten in r3)

**Decided by the maintainer** (2026-11-24 in r3; simplified 2026-11-25 in r6). **Every chain**
uses co-signed batch settlement on the normal path, with a per-claim proof exit as the fallback.
v1 has no mode switch. A later, opt-in `PROOF_ONLY` option is recorded in D8e.

**Vault layout**
- Each registered asset has its own vault script, parameterized as described in D4.
- Each vault has its own 16 nullifier shard threads (D8c).
- A vault may hold many UTxOs.

**Redeemers.**
- `Settle(claims[k], shardIndex)` is the co-signed fast path, with 1 ≤ k ≤ `maxSettleBatch`.
  Every batch, `Settle` or `Exit`, is also capped on chain at 64 claims, the bound of a
  continuation's id list, whatever the profile says (r16).
- `Exit(claims[k], shardIndex)` is the proof path, with 1 ≤ k ≤ `maxExitBatch`.

**Rules for both redeemers.** These are the safety rules shared by the two paths:

- **V4 — nullifier bijection.** Exactly one input carries a token of this vault's
  `shardThreadPolicyId`. It is the shard named by `shardIndex`, holding the token
  `[shardIndex] ‖ vaultScriptHash` *(r30)*. Spending it necessarily runs the shard validator.
  - All claim ids route to that shard by their last nibble.
  - The ordered list of ids inserted by the shard redeemer **equals** the ordered list of claim
    ids paid. No insert is missing and none is extra.
  - The shard validator folds each exclusion proof over the previous insert's root.
  - Both paths use the **same** shards and the **same** `ClaimId`. A claim paid on one path can
    never be paid on the other.
- **V5 — payouts.** Output `i < k` pays `claim[i].recipient`.
  - Its value contains exactly `claim[i].AssetValue` of the vault's asset, plus at least
    `claim[i].vaultLovelace` lovelace.
  - The builder may add more lovelace from non-vault inputs. For the ADA vault, too, the vault's debit is exact and the payout may carry more than the claim.
  - Recipients are never script addresses, with one exception: a governed `MIGRATE` claim pays
    the registered target vault's exact address, carrying `MigrationInV1` (D8d).
  - **ADA vault.** `vaultLovelace` is always 0, and V6 reduces to a single lovelace equation,
    `in − out = Σ claim.AssetValue`.
  - **Withdrawing only a min-ADA credit.** From a token vault, a claim with an empty
    `AssetValue` and `vaultLovelace = amount` withdraws the credit alone. `REQUEST_WITHDRAWAL`
    names the `VaultId` explicitly (R3-F9).
- **V6 — exact vault value equation.** Write `in` for the sum of all vault inputs and `out` for
  the continuation output. Then:
  - for the vault's asset: `in − out = Σ claim.AssetValue`;
  - for lovelace: `in − out = Σ claim.vaultLovelace`;
  - every other asset in `in` is preserved exactly in `out`;
  - `out` lovelace is at least the profile's `continuationFloor`.
- **V7 — output shape.**
  - Output `k` is the only output at this vault's address.
  - Its datum is `VaultContinuationV1(claimIds in order)`.
  - It carries no reference script (r16).
  - No other output in the transaction pays this vault's address.
- **V8 — script inputs.**
  - The only script inputs are this vault's own UTxOs and the one input that carries the shard
    thread token. Any other script input is rejected, including the anchor, another vault, or
    dust at the shard address.
  - `mint` must not contain `shardThreadPolicyId`. Certificates and withdrawals must be empty.
  - **Exact addresses (R3-F6).** The continuation output's address must equal the pinned
    enterprise vault address exactly, so a stake credential cannot be swapped in. No other output
    may have this vault's script hash as its payment credential. The shard validator applies the
    same rules to its own continuation, which also keeps at least the spent shard's lovelace (so a
    payout cannot drain the shard's min-ADA into its fee), holds only lovelace and the one thread
    token, and carries no reference script (r16).
  - The anchor is used as a reference input only.
  - Fees and collateral come from non-script inputs.

**Rule for `Settle` only:**

- **V9 — threshold.** At least `t` of the member keys in the **current anchor datum** appear as L1
  required signers, and the ledger has verified their witnesses.
  - The script reads the anchor reference input pinned under V1, but proves no claim against it.
  - Using the anchor datum's member set, rather than a separate settlement root thread, means
    membership handoff (D8b) rotates both paths at once.
  - Whether a claim in a `Settle` is real is **not** checked on chain. Each member checks it
    before signing (D9), as in ADR-UTXO-009 §13.3.

**Rules for `Exit` only:**

- **V1 — anchor.**
  - Exactly one reference input carries the pinned anchor thread token (policy and asset name) at
    the pinned anchor script hash.
  - Its datum matches the pinned genesis id, application id, commitment profile
    (`mpf-blake2b256-v1`) and format fingerprint.
  - This is `MpfAnchorLib.acceptedAnchor`, extended additively to also return the anchored
    `height`, the member keys and the threshold.
  - The script reads every pinned value from parameters, never from the redeemer.
  - `Settle` uses the same check to locate the member set.
- **V2 — claim key and value bound.** For each claim, the script itself computes two values:
  - the expected physical key, `claimKeyPrefix ‖ ClaimId`. `claimKeyPrefix` is a script
    parameter:
    - for a payment ledger running standalone, it is the ledger's own local prefix;
    - for one running inside a composite, it is the `CompositeCommitmentV1.componentKey`
      encoding for the component id pinned at genesis.
  - the expected value: the canonical `ClaimLeafV1` bytes of the redeemer's claim fields.

  It then requires all three of:
  - `proof.key == expectedKey`;
  - `proof.value == expectedValue`;
  - `MpfOnChainVerifier.verifyInclusion(proof, stateRoot)`.

  A proof of any other key or value fails, even where two components write identical bytes
  (B-F1, A-F3).

  **Vault binding (r7).** The script also requires `leaf.VaultId == ` its own pinned `VaultId`.
  Every other proved key (deposit, forced, exit, status) uses a script-computed, pinned prefix as
  well.
- **V3 — exit delay and brake.**
  - Each claim must satisfy `claim.reservedAtMs + exitDelayMs ≤ lowerBound(tx validity
    range)`.
    - The delay is **L1 time**, not app-ledger height. App ledgers produce blocks only when
      there are messages, and anchors only advance with height. A height-based delay would
      therefore never elapse once operators stop the chain, which is exactly when `Exit` is
      needed (r4).
    - `exitDelayMs` is read from the status leaf. The script enforces it against floor and
      ceiling parameters (D8e).
  - One extra inclusion proof, at a pinned key, must show that the domain status leaf under the
    same root is `ACTIVE` (D8a).
  - **Maximum claim age (r9; made consistent in r13, Codex r7 F3).** The status leaf is still
    proved, because it is where `exitDelayMs` comes from. But once
    `lb ≥ claim.reservedAtMs + exitDelayMs + maxPauseMs`, a **user** claim no longer needs that
    leaf's status to be `ACTIVE`. Toggling `PAUSE` and `RESUME` therefore cannot block an anchored
    user claim forever. Governed claims always need `ACTIVE`. `maxPauseMs` is a script parameter.

**Why two paths**

- **`Settle` serves normal operation.**
  - The script only checks threshold signatures and nullifier inserts, with no per-claim Merkle
    proof. That fits about 16 claims per transaction, the cap ADR-UTXO-009 already ships and
    tests.
  - It waits only until an anchor covers the reservation (V12), so settlement latency is about one anchor interval. It does not wait out the exit delay.
  - The brake is the members themselves: they refuse to sign while the domain is not `ACTIVE`.
- **`Exit` serves the case where `Settle` does not happen.** Examples: the owner node is down,
  operators stop co-signing, or one user's claim is skipped.
  - Once a claim has been anchored and `exitDelayMs` has passed since it was reserved, anyone can pay it with a proof against
    the threshold-signed anchor, and no custody keys are needed.
  - The delay is counted **per claim**, in L1 time from `reservedAtMs`. This is stronger
    than ADR-UTXO-009's Exit, which opens only when the whole root has gone stale and therefore
    does not help a user whose claim is selectively skipped while anchoring continues.
- **The escape hatch (D8g) covers what `Exit` alone does not:** a quorum that refuses to reserve,
  stops anchoring, keeps the domain paused, or loses its keys. In each case customers withdraw
  their balance as of the last anchored root.

**What the dual path adds to the threat model (§3)**

1. **Common-mode bugs.** A bug in the member body check, running in the same software on every
   honest member, could sign a wrong `Settle`. The script cannot catch it, because `Settle`
   proves nothing against the root. The check must stay small and get its own independent review
   (§12). The payout observer halts on any mismatch (D10).
2. **Burning a real claim's nullifier.** A colluding or buggy threshold can insert a real claim's
   nullifier while paying the wrong recipient. That claim can then no longer be paid by `Exit`.
   This sits within the custody assumption, and the confirmation observer detects it (D10).
3. **The owner node.** It builds `Settle` bodies. It is liveness-only, because members verify each
   body before signing (ADR-UTXO-009 §11.3).

**Cost**

- **`Exit`.** One two-fold inclusion costs a measured 445,952,815 CPU and 1,462,219 memory
  (`sdk/proof-onchain/README.md:9`). A transaction has a limit of 16,500,000 memory and
  10,000,000,000 CPU (mainnet, epoch 669). Memory is the binding limit. Each claim needs:
  - a state inclusion at the real tree depth;
  - a shard exclusion;
  - a shard insert.

  Each transaction also needs one status-leaf inclusion. **Measured in M4** (r16;
  `capabilities/asset-gateway-onchain/BUDGETS.md`, 20,000-leaf state trie, full transaction size):
  9 claims fit, bound by the 16,384-byte transaction size at 66% of the memory limit; the profile
  sets 8. That is acceptable for a fallback.
- **`Settle`.** Measured: 21 claims fit, bound by transaction size; the profile keeps the ADR's 16
  (57% of the memory limit, 12.4 KB).
- **Anchor advances.** Each advance spends the anchor UTxO that `Settle` and `Exit` reference, so
  in-flight transactions built against the old anchor must be rebuilt.

*Alternatives considered:*

- **Proof-only as the only design (r1/r2).** Rejected as the normal path, because its throughput
  cost is too high. Recorded as a future opt-in option (D8e).
- **On-chain Ed25519 verification of a per-claim threshold certificate.** Rejected for v1. Signer
  epochs would have to be verified on chain, which duplicates the anchor.
- **The EUTxO bridge's separate settlement root thread.** Rejected. The generic anchor already
  carries both the members and the root, and nothing advances the bridge's root thread at
  runtime.
- **A two-level withdrawal root, to make `Exit` cheaper.** Kept as an optimization (Q15).

### D8a. The L1 brake: maturity plus a domain status leaf (new in r2; answers Q4)

r1 left the anchored claims always payable. Under r1, a ledger bug that wrongly created claims
became irreversible within one anchor interval (A-F5). r2 adds a brake that L1 can see:

- **Status leaf.** The consumer keeps a domain status leaf at a pinned key:
  `DomainStatusV1(status ∈ {ACTIVE, PAUSED, HALTED}, sinceHeight, sinceMs, exitDelayMs)`. Governance (`PAUSE`,
  `RESUME`) and the deterministic halts in D10 and D15 update it.
- **Scope of the brake.** The brake is enforced on chain for `Exit` (V3). For `Settle`, the brake
  is the members themselves: the co-sign check refuses to sign unless the domain is `ACTIVE`
  (D9).
- **Limit of the brake (r13).** The brake holds a **user** claim for at most `maxPauseMs` past its
  exit delay. After that, the claim is payable by `Exit` whatever the status (V3, maximum claim
  age). Governed claims stay braked.
- **What V3 requires.** Two conditions:
  - `reservedAtMs + exitDelayMs` must be no later than the transaction's validity lower bound,
    which is L1 time;
  - the status leaf must be `ACTIVE` under the same root.


- **How the brake takes effect.**
  - A pause committed at height `h` takes effect on L1 at the first anchor of height `h` or
    later. That anchor spends the previous one, so older roots can no longer be referenced.
  - Claims reserved within the last `exitDelayMs` before the pause stay protected, provided
    `exitDelayMs` is greater than the anchor interval plus detection time.
  - Claims that were already matured and anchored before the pause stay payable until the next
    anchor. After that they are payable only once the domain is `ACTIVE` again, or, for a user
    claim, once it reaches its maximum age (V3).
- **Parameters.** The delay is carried in the status leaf, so governance can change it without a migration. The script enforces a floor and a ceiling taken from its parameters (D8e). M4 confirms the floor
  from measured anchor intervals.
- **What the brake does not do.** Claims that are matured, anchored and paid are irrevocable. The
  brake does not prevent theft by a colluding threshold, which can unpause. It contains bugs and
  gives operators response time.

**Answer to Q4.** The always-armed lean from r1 is withdrawn, as reviewer A argued in F5.

### D8b. Anchor identity, handoff, staleness and proof availability (new in r2)

**Pinned identity**
- The profile pins the full anchor identity in genesis consensus configuration:
  - thread policy id;
  - thread asset name;
  - anchor script hash;
  - genesis id;
  - application id;
  - commitment profile;
  - format fingerprint.
- Startup fails closed if:
  - the chain's commitment profile is not `mpf-blake2b256-v1`;
  - the anchor mode is not script mode;
  - the node's anchor settings differ from the pinned identity.
- Followers no longer adopt the identity from the first sign request for these chains.
- Deposits are not admitted until an anchor observer has finalized two facts:
  - the stable bootstrap;
  - a first verified advance carrying the approved initial members.

**Readiness gates** *(r31)*. The ledger credits a deposit, to a dedicated vault or a lane, and a claim of a held
deposit, only once the gateway's L1 setup is verified by finalized, stability-gated observations. Every chain
configures the observers they need (`anchor-observer-id`, `shard-bootstrap-observer-id`, `exit-mode-observer-id`, and
with it `forced.*` and a payout observer), and a membership view:
1. **Anchor.** The bootstrap is recorded only if its datum carries exactly the genesis membership (`epochAt(0)`: member
   set and threshold) and an anchored height no greater than the app height of the block applying it. Then the first
   advance above it must carry the genesis membership too (above). The anchor script authorizes an advance against
   the members of the output it spends, so the genesis threshold signs that first advance, and a bootstrap's own root
   never backs a credit.
2. **Shards.** The deposit's vault has a verified shard bootstrap (`asset-shard-bootstrap-v1`, event ordinal the
   vault's index; a lane's is the open vault's, ordinal 16).
3. **Exit-mode thread.** The thread is placed: `asset-exit-mode-v1` reports, for the transaction that mints the pinned
   thread policy, the output holding the token named with the pinned thread validator's hash at that validator's
   enterprise address with exactly `NORMAL` (claim `ExitThreadPlacementV1`).

The ledger records these facts once (`ap/open-vault-gate` for the anchor and the open vault's shards,
`ap/ready/shards/<VaultId>`, `ap/ready/thread`). A lane's credit gate (ADR-065 D6) checks its floor, then these gates;
its status (gate 4) is checked beside it, on direct credit and on `CLAIM_DEPOSIT`.

**Deposits before readiness.** They are recorded, never credited, and never locked:
- A dedicated vault records one `UNCREDITED(DEPOSITS_PAUSED)`; its record never changes. In normal mode it leaves by a
  governed sweep (D8d); in exit mode by `RefundUncredited` from the frozen root (D8g). The domain API refuses deposit
  instructions to a vault that is not ready (`NEVER_CREDITED`).
- An open-vault deposit is held (`UNCREDITED(PENDING_LISTING)`, ADR-065 D7). Its owner claims it once the gates hold,
  or releases it for a `RefundReleased` once an anchor covers the release (ADR-065 D9); in exit mode it is refunded
  from the frozen root.
- Caveat: these paths need the anchor and the exit-mode thread, so a deposit made before readiness becomes recoverable
  once the gateway's L1 setup completes, not before.

Before launch (no live anchor), a settling or anchoring node also refuses to start when its forced-inbox check cannot
decide (the L1 view or committed state cannot be read), after waiting for it, so the anchor bootstrap never follows an
unchecked inbox (R5).

**Membership handoff.** `anchor.ak` requires a threshold of the input datum's members
(`anchor.ak:91-99`). Governed membership can change faster than the L1 anchor can follow
(B-F6). For chains that run this profile:
1. A membership change is proposed and committed as **pending**.
2. The next anchor advance carries the new member set. It is signed by at least the threshold of
   the old set.
3. The anchor observer finalizes the stable L1 output carrying the new set.
4. Only then does the new membership activate in consensus.

Old keys may be retired only after step 3. If a handoff is interrupted, it is retried with the
old set, which keeps authority.

This needs a framework gate on governed membership activation (§7, Q14). Until that gate exists,
the doctor (D15a) and the `appchain` CLI enforce an operational rule: never remove more than
`n_old − t_old` old members before the handoff is stable.

**Staleness and rollback**
- An old anchor UTxO that has been spent cannot be referenced.
- A stale anchor that has not been spent is still a valid root. Age alone does not invalidate a
  claim, because leaves are immutable and nullifiers persist.
- An L1 rollback of an anchor advance restores the previous anchor UTxO, which is also
  threshold-signed. In-flight payouts against the rolled-back anchor fail on L1 and are rebuilt.
- Losing the pinned identity is a halt. The thread token is gone or burned only if the anchor
  script allowed it, which it does not.
- Replacing the anchor identity is a migration (D8d).

**Proof availability.** Nodes running this profile must retain state proofs at the latest
**L1-stable** anchor height, as finalized by `asset-anchor-v1`. That is a pruning floor:

`retainFrom = min(tip-derived retention, latest L1-stable anchor height)`

This is a framework change (§7). The domain API serves claim proofs only from roots that an L1
anchor still references.

### D8c. Nullifier layout (new in r2)

**Threads** *(r30)*
- Each vault has 16 shard threads.
- The shard script is parameterized by its seed only, in the D4 order. It is one multi-purpose
  script and its own one-shot thread policy: its hash is `shardThreadPolicyId`, which the vault
  pins, and the shard address.
- The token of shard `i` is `[i] ‖ vaultScriptHash` (29 bytes). A shard spend requires an input at
  the vault its token names (the CIP-113 variant: `Script(h)` among the withdrawals, ADR-061 D5),
  and the vault reads only the tokens `[i] ‖ ownHash`. A vault therefore never accepts another
  vault's shard, and a payout can never insert into another vault's nullifier set (A-F9, B-F3).

**Backends** *(r23)*
- The shard validator has two interchangeable backends with the same parameters, datum,
  redeemer and rules: julc (`AssetShardValidator`, the default) and Aiken (`asset_shard.ak`:
  aiken-lang/merkle-patricia-forestry v2.1.0 behind Yano X's own proof-shape checks, the same
  rules as the julc backend's `isWellFormed` and `excludedTerminalIsUnambiguous`).
- The deployment profile selects one with `shard-backend` (`julc` or `aiken`). The choice is part
  of the pinned script identity: it changes the shard script hash and address, every member's
  observer identity includes it, and a node whose pinned shard hash is not the selected backend's
  shard of the pinned shard seed fails startup *(r30)*: the native shard, or the CIP-113 variant
  for a CIP-113 vault. The exit app checks the same against its manifest.
- A differential suite runs both backends on the same transactions, the mint included, and
  requires identical verdicts.

**Bootstrap**
- Bootstrap mints all 16 tokens with the shard script's own mint, which spends the seed *(r30)*.
  The mint is exactly 16 tokens `[i] ‖ V` of one vault `V`, at +1. Every output that receives a
  token sits at the shard script's own enterprise address, holds lovelace and exactly that one
  token, has no reference script, and carries the inline datum `ShardDatumV1(1, i, 32 zero
  bytes)`. The bootstrap observer also checks that the tokens name the pinned vault and that all 16
  shards have their output.
- An observer verifies the bootstrap before deposits are admitted to that vault (D8b gate).

**Batching**
- A `Settle` or `Exit` transaction batches only claims of one shard (V4).
- Both redeemers use the same shards.
- The relayer groups claims by shard, as `QuickTxSettlePipeline` does today (l.98-143).

**Continuity**
- Shard threads have no upgrade path in v1.
- A new shard design requires a new vault version and a migration (D8d).

### D8d. Governed sweep and migration claims (new in r2)

Under D8, value can leave a vault only against a claim leaf. Some custody belongs to no user
claim:
- unattributed custody;
- the operational floor;
- liabilities that must move to a replacement vault.

For these, a threshold-governed transition (the same governance as the asset registry, D14)
creates a governed claim leaf:
- `SWEEP_UNATTRIBUTED(outpoint, sweepValue, recipient)`. It names the **exact unattributed
  UTxO** and its full value, including any foreign tokens. That UTxO was never accepted (V10), so
  it was never merged into custody. The spend takes that one input and sends `sweepValue` to the
  recipient. V6 preservation does not apply to that input (R3-F5).
- `SWEEP_OPERATIONAL(amount, recipient)`. The amount is above the floor.
- `MIGRATE(targetVaultId, AssetValue)`. It pays the registered target vault's exact address,
  with a `MigrationInV1(sourceVaultId, ClaimId)` datum, which is D5's fifth output shape. The
  target's observer treats that output as **accepted custody** for the migrated liabilities,
  never as a deposit credit.
  - It requires framework addition 7, so it is not available until then.


Governed claims:
- are payable **only through `Exit`**, never through `Settle`, so they are always subject to the
  on-chain delay and the brake;
- follow the same V1-V8 rules;
- are subject to maturity and the brake, which makes them publicly visible before they are
  payable;
- appear in I3/I4 as explicit terms.

**Accounting (R3-F5).**
- At reservation, governed claims move value into **separate** reserved counters:
  - `reservedUnattributed`;
  - `reservedOperational`;
  - `migratingOut(V_old)`.

  User liabilities and I4 are unaffected.
- `MIGRATE` moves the liability backing to `V_new` only **when its payout is confirmed**
  (`migratingOut → migratingIn → V_new` liabilities). Reconciliation therefore never sees a false
  deficit, and never forces a `PAUSE` that would block the migration itself.

**Enforcement against a colluding threshold.**
- `Settle` enforces `claimKind == USER_WITHDRAWAL`, both in the script (the redeemer carries the
  kind) and in the D9 body check. `Settle` proves nothing against the root.
- So against a colluding threshold, I22 holds on chain only for `Exit`, and fully only in
  a future `PROOF_ONLY` option (D8e). §3 says so.

**Limits.** If the threshold's keys are lost, no governed claim or migration is possible. Users
still leave through the escape hatch (D8g, trigger (a)). The floor and unattributed value stay
in the vault. #110 §3.1 asks for a safe migration plan: this section and M4b are that plan.

**Terminal sweep withdrawn (r7).** A `RETIRED` vault keeps its operator floor UTxO, which is
about the min-ADA, and needs no special drain path. Draining a retired vault's floor is out of v1.
(`SWEEP_UNATTRIBUTED` spends one unaccepted outpoint whole and also leaves no continuation; that
is in v1, r16.)

**`SWEEP_UNATTRIBUTED` input exception.** It may spend exactly its named outpoint, even though
that outpoint is not accepted (V10). It is allowed only through `Exit`, only in `NORMAL`, and
only for a claim leaf that commits to the outpoint and its full value.

**Sweep commitment and payout (r15).**
- The commitment is canonical (`SweepCommitment`): `withdrawalKey` is the outpoint's CBOR; for a
  token vault, `AssetValue` holds every native asset of the output (the vault asset among them)
  and `vaultLovelace` its lovelace; for the ADA vault, `AssetValue` holds the lovelace as its ADA
  entry plus every native asset, and `vaultLovelace` is 0. The script rebuilds `ClaimId` and the
  leaf from the spent input.
- The outpoint must not be accepted custody (the one V10 rule).
- Output 0 pays the recipient exactly the outpoint's native assets and **at least** its lovelace,
  so the builder can add the min-ADA that the output's datum needs. The commitment and the vault's
  debit stay exact.
- Output 0 carries the inline datum `SweepPaidV1(claimId)` (D10).
- An output whose value has more than 16 entries (17 or more assets, or 16 native assets on the
  ADA vault) exceeds `AssetValue`'s bound and cannot be committed. It stays as stranded donor dust.
  It was never custody, so it has no solvency impact.

### D8e. One settlement configuration for every chain; `PROOF_ONLY` is a future option (rewritten in r6)

**v1.** The maintainer decided on 2026-11-25 that every chain uses the same design:
- co-signed `Settle` on the normal path;
- delayed proof `Exit` as the fallback;
- the escape hatch (D8g).

There is no `settlement.mode` setting, no mode parameter in the vault script, and one trust label.
This keeps one validator, one effect policy (batch effects, D7) and one executor shape.

**Exit delay.**
- Default 24 h, within on-chain bounds of [6 h, 30 d]. These follow ADR-UTXO-009 §9.
- The floor and ceiling are script parameters. The current value is carried in the status leaf.
- `exitDelayMs` must exceed the fast path's settlement deadline, so exits fire only when the fast
  path has failed. If the two paths do race, the second transaction simply fails (V4).

**Future option: `PROOF_ONLY`.** This is recorded, not implemented. A later revision may let a
deployment disable `Settle`. The design would be:
- a vault script parameter that rejects `Settle`, which makes the choice part of the script
  hash so that L1 can verify it;
- a short maturity delay in place of the 24 h exit delay;
- per-claim relay effects;
- its own trust label.

Changing an existing chain to that option would need a new vault and governed `MIGRATE` claims
(D8d), so it depends on framework addition 7. Nothing in v1 prevents adding it later. Rules V1–V8
and V10, V11 and V13 already hold for `Exit` alone. V12 is a member-enforced rule for `Settle` and
would not apply.

### D8f. Deposit acceptance and refund (rewritten in r7)

**Why acceptance is needed.** Exit mode (D8g) pays from the last anchored root. That root must
therefore account for every value that payouts can spend. A deposit that arrived after the root
and was merged into a `Settle` change output would be unaccounted for.

**V12. Settle covers only anchored reservations.** Defined here in r10, referenced since r5.
`Settle` pays only claims whose `reservedHeight` is at or below the referenced anchor's height.
Members enforce it in the D8h body check; the script does not, because `Settle` proves nothing
against the root. Exit-mode solvency (D8g §6) relies on it under the threshold assumption.

**V10. What payouts may spend.** `MigrationInV1` custody is added to the accepted shapes with
M4b.
- `Settle` and `Exit` may spend only **accepted** vault UTxOs: those whose datum is
  `VaultContinuationV1` holding only the vault's asset and lovelace, or `FloorTopUpV1` holding
  lovelace alone (r15, matching admission). Relayers skip any other UTxO. This one acceptance
  rule, judged on the decoded datum, also governs `Consolidate` and the sweep exclusion.
- Anyone can create an output that carries one of these datums. That is a donation and is
  counted as surplus. Junk-bearing look-alikes are never selected, so they can leave only through
  `SWEEP_UNATTRIBUTED` (D8d).
- A deposit-shaped UTxO becomes spendable only through `Accept`.

**V13. Every vault input carries the same redeemer (new in r7).**
- Within one transaction, every input at this vault's address must carry the identical redeemer.
  The script checks this through `txInfo.redeemers`.
- **`Follow` exception (r15).** The lead (the first vault input in ledger order) carries the
  action and runs the full check over every vault input. Every other vault input carries either
  the identical redeemer or the 4-byte `Follow` marker, and only checks that the lead carries an
  action. Exactly one action still applies, and large proofs appear once per transaction instead
  of once per input.
- `Refund` and `BalanceExit` must each be the transaction's only vault redeemer.

**`DepositId` is computed on chain.** `Accept` and `Refund` compute `DepositId` from each spent
input's own `outRef` and the pinned `VaultId`. They then require
`proof.key == depositKeyPrefix ‖ DepositId`. The redeemer never supplies a `DepositId`.

Deposit records are written once and never change (D6).

| Redeemer | When | Rules |
|---|---|---|
| `Accept`, co-signed | `NORMAL`, everyday path | Threshold of the referenced anchor's members (V9). Inputs: only deposit-shaped UTxOs of this vault. No shard input, no claims. Output: one `VaultContinuationV1([])` at the exact vault address, whose value equals the sum of the inputs. The continuation floor does not apply. Members sign only for deposits recorded `CREDITED` at or below the referenced anchor's height. That is the `Accept` variant of the D8h §1 body check. Batches of about 16 or more. |
| `Accept`, proved | `NORMAL` fallback when no co-sign round completes, or `EXIT` | Same outputs. Per input, an inclusion proof of `deposit/<DepositId> = CREDITED` under the referenced anchor's root, or under `frozenRoot` in `EXIT`. Anyone may submit. |
| `Refund` | `EXIT` only | One deposit-shaped input. It must have either an **exclusion** proof of `deposit/<DepositId>` or an **inclusion** proof of `deposit/<DepositId> = UNCREDITED(_)` under `frozenRoot`. The output pays the input's **exact value** to `DepositDatumV1.refundAddress`. `refundKeyHash` must be in `extraSignatories`. No other script input. No status-leaf check. |

A credited deposit can therefore never be refunded: the proof would fail. An uncredited deposit
can never be accepted: its record is not `CREDITED`.

Acceptance does not delay credit. Credit happens on the finalized observation (D6). Acceptance
only moves value into spendable custody, and relayers batch it routinely. *(r20)* No ledger
effect asks for it: the owner batches credited deposits on a timer, co-signed first and proved
when no quorum answers, under the same assembly lock and pending-spend holds as `Settle` (D9).
*(r21)* The proved `Accept` takes its validity interval after the co-sign round, not before it.
A node with `exit-relayer.enabled` that is not the owner also submits proved `Accept`s, with its
own fee wallet and assembly, so a relayer still has custody to pay `Exit`s from while the owner
is down. *(r22)* It proves only deposits whose L1 output is at least `accept.relayer-delay-ms`
old (by default three `Accept` intervals), so it does not race a healthy owner. Each pass reads one window of at most 5,000 vault outputs and moves to the next window
on the next pass, wrapping around, so every credited deposit is eventually reached.

### D8g. Escape hatch: forced withdrawal and exit mode (rewritten in r7)

**Purpose.** The escape hatch protects customers against operators who disappear, stop
anchoring, censor a withdrawal, or keep the domain paused. It does not protect against a
colluding threshold that fabricates a root. §13a covers that case and the later ZK profile.

**1. Anchor v2 (framework addition 5).**
- The anchor datum gains `updatedAtMs`.
- A **pure heartbeat** is an advance where `next.height == current.height`, the block hash and
  root are the same, membership is the same, and `next.updatedAtMs > current.updatedAtMs`. Any
  other advance must have `next.height > current.height`.
- The validator requires both of these:
  - `updatedAtMs == upperBound(validity)`;
  - `upperBound − lowerBound ≤ maxAnchorWindowMs`, default 10 min.

  This stops both backdating and future-dating.
- `ScriptAnchorService` sends a heartbeat whenever no advance has happened for
  `anchor.max-interval-minutes`. `verifyAdvance` checks the same rules on the member side.
- The anchor observer identifies a heartbeat by `(height, updatedAtMs)`.
- **Leader failover.** Losing the single anchor leader for longer than `heartbeatTimeoutMs`
  ends the domain. A documented manual handover, in which another member turns on
  `anchor.enabled`, is an M4a exit criterion.

  *(r28)*
  - **The runbook** is `docs/appchain/ANCHOR_LEADER_HANDOVER.md`. It covers:
    - planned and unplanned handover, and fencing the old leader;
    - a standby fee wallet that every member's UTxO filter admits;
    - in `published` mode, standby writes to stores the members read;
    - a pending membership handoff (D8b), and the settlement owner;
    - coordinating the publication override, offline store cleanup, and the local demo stores.
  - **The anchor's age is measured in L1 time**, as trigger (a) measures it.
  - **With publication (§7), a fresh `updatedAtMs` no longer implies a current root.** Root age, the time since
    the last non-heartbeat advance, is a mandatory paging alert on every member, in every mode.
  - **The first advance.** Heartbeats start once the anchor height is at least 1, so the first advance after
    bootstrap must land within `heartbeatTimeoutMs`. Deposits wait for it anyway (D8b).

**2. Forced-withdrawal requests: rules R1–R5.**
- **R1. `ForcedInboxValidator`, minting purpose.** It is one script with two purposes (D4 step 3).
  A mint creates exactly one token, under these conditions:
  - the token name is `requestId = blake2b-256("forced\0" ‖ the first spent input's outRef)`;
  - the token goes to the inbox address in one output, which *(r30)* holds lovelace and the
    request token only, with a well-formed and size-bounded
    `ForcedWithdrawalV1(AccountId, VaultId, amount | ALL, recipient, requesterKeyHash,
    postedAtMs)` datum, an exact amount being `1 .. 2^64 − 1` (r16);
  - `postedAtMs == upperBound(validity)`, with a window of at most `maxMintWindowMs` (10 min);
  - `requesterKeyHash` is in `extraSignatories`. The script cannot read app-ledger state, so it
    does not check ownership. The ledger compares `requesterKeyHash` with the account's
    **current** owner credential and records `REJECTED(NOT_OWNER)` on a mismatch (R3, R7-F2).

  **Burns** are the token's only other mint action: −1 per spent inbox input, with no positive
  mint in the same transaction. A burn is valid only together with the R2 spend.

  *(r25)* **The observer claim.** `asset-forced-withdrawal-v1` reports claim schema
  `asset-forced-withdrawal-claim-v1` (CDDL in `asset-gateway-settlement-v1.cddl`):
  `[1, kind, domain_id, tx_id, event_ordinal, slot, block_hash, request_id, request]`.
  - **kind 0, request.** One observation per output at the exact inbox address (the enterprise
    address of the inbox hash on the domain network) that carries exactly one token of the inbox
    policy, with a 32-byte name and quantity 1. `event_ordinal` is the output index. `request` is
    `[account_id, vault_id, amount, recipient, requester_key_hash, posted_at_ms]`, where
    `amount = 0` means `ALL`. If the inline datum is missing or not a well-formed
    `ForcedWithdrawalV1`, `request` is `[]` and the ledger records `MALFORMED`. Well-formed means
    exactly what the inbox script accepts, with one extra limit: `postedAtMs < 2^63`.
  - **kind 1, burn.** One observation per burned request token (a negative mint entry of the
    policy with a 32-byte name). `event_ordinal` is the transaction's output count plus the token's
    position among the burned names in ascending byte order, so it never collides with an output's.
    `request` is `[]`.
  - `domain_id` is the observer's pinned domain. The observer's settings are `domain.*`,
    `forced-inbox.policy-id` (the inbox hash) and `min-stability-depth`. It is a pure function of
    the block and never throws on L1 content (I2).

  *(r25)* **Funding.** The requester funds and signs its mint alone, from its key's enterprise
  address. For a `STAKE_KEY` account that is the enterprise address whose payment credential is the
  stake key hash, as for R2's burn.
- **R2. `ForcedInboxValidator`, spending purpose.** It never lets the token move. It allows only
  a **burn** of the token, in two cases (listed below). The min-ADA goes back to an address whose
  payment credential is `requesterKeyHash`. **(r15)** The outputs to that key must hold at least
  the summed lovelace of every inbox input of that requester in the transaction, and the
  transaction may spend no script input other than this inbox's own address, so one refund output
  never covers two requests, of this domain or another. A relayer or wallet that burns requests
  must therefore pay the fee (and collateral) from a key-held input: a script or native-script
  multisig fee input fails the spend (r16). For a `STAKE_KEY` account, that is the enterprise
  address of the stake key hash, which the stake key can spend. M4a may add an optional
  `refundAddress` to `ForcedWithdrawalV1` if wallets do not show such UTxOs; this was reviewer3's
  M4a note. The two cases:
  - an inclusion proof shows `forced/<requestId>` under the referenced anchor's root;
  - the exit-mode thread is `EXIT`: *(r30)* a reference input holding exactly one token of the
    thread policy, at the enterprise script address whose hash is that token's name. The inbox
    cannot pin the thread hash (that validator takes the inbox policy id); the thread policy mints
    its token only at the script its name names.
- **R3. The ledger processes every request.** For every finalized inbox observation, the
  consumer writes exactly one record:
  - either `forced/<requestId> = RESERVED(ClaimId)`, which happens even while `PAUSED`;
  - or `forced/<requestId> = REJECTED(reason)`. The reason list is exhaustive: `MALFORMED`,
    `WRONG_DOMAIN`, `UNKNOWN_ACCOUNT`, `NOT_OWNER`, `UNKNOWN_VAULT` (the `VaultId` is not in
    this domain), `INFEASIBLE_RECIPIENT` (a script or reward address, D7), `BELOW_MINIMUM`,
    `INSUFFICIENT_BALANCE`, `DOMAIN_FROZEN`.

  **No registry status rejects a forced withdrawal** (r10). `DEPOSITS_PAUSED`,
  `TRANSFERS_PAUSED` and `WIND_DOWN` all still reserve it.

  Processing a request is a separate step from paying it. A `PAUSED` or `HALTED` domain still
  processes requests, and trigger (c) covers the payout.

  *(r25)* **The record.** It is stored at `forcedKeyPrefix ‖ requestId`; for a standalone ledger
  the prefix is `ap/forced/`. Its shape is `ForcedRecordV1 = [1, outcome, id, reason, height]`,
  where `height` is the app height that wrote it:

  | outcome | id | reason |
  |---|---|---|
  | 0 `RESERVED` | `ClaimId` | 0 `NONE` |
  | 1 `REJECTED` | empty | the code below |
  | 2 `RELEASED` (ADR-065 D18) | `DepositId` | 0 `NONE` |

  Reason codes: 1 `MALFORMED`, 2 `WRONG_DOMAIN`, 3 `UNKNOWN_ACCOUNT`, 4 `NOT_OWNER`,
  5 `UNKNOWN_VAULT`, 6 `INFEASIBLE_RECIPIENT`, 7 `BELOW_MINIMUM`, 8 `INSUFFICIENT_BALANCE`,
  9 `DOMAIN_FROZEN`, 10 `NOT_RELEASABLE` (ADR-065 D18).

  *(r25)* **Checks, in order.** The first that applies decides:
  1. `WRONG_DOMAIN`: the observation's domain is not the ledger's. The settings check makes this
     unreachable; the code keeps the reason list exhaustive.
  2. `MALFORMED`: the observation carries no request.
  3. `DOMAIN_FROZEN`: exit mode is recorded.
  4. If `VaultId` names a registry entry (a dedicated vault or a listed lane), it is a withdrawal:
     `UNKNOWN_ACCOUNT`; `NOT_OWNER` (`requesterKeyHash` is not the account's current owner key
     hash); `INFEASIBLE_RECIPIENT` (D7 feasibility, the same function `REQUEST_WITHDRAWAL` uses);
     `BELOW_MINIMUM`; `INSUFFICIENT_BALANCE`; otherwise `RESERVED`.
  5. Otherwise it is ADR-065 D18 on a chain with an open vault, or `UNKNOWN_VAULT` without one.

  *(r25)* **Amounts.** The datum carries no `vaultLovelace`, so:
  - `ALL` resolves to the account's available balance in that vault;
  - ADA vault: the claim's `vaultLovelace` is 0, and the amount must be at least
    `min-ada-payout`;
  - token vault, amount > 0: `vaultLovelace = min(min-ADA credit, payout-lovelace-cap)`;
  - token vault, amount 0 (only `ALL` with no tokens): a credit-only claim of the whole credit, or
    `BELOW_MINIMUM` if the credit is under `min-ada-payout`.

  A `RESERVED` request reserves exactly the claim a `REQUEST_WITHDRAWAL` with these values would:
  the claim id, the leaf, the status, the index entry and the settlement queue entry.

  *(r25)* **One record always.**
  - Malformed L1 content is decided at the codec boundary. A claim that does not decode, or whose
    envelope disagrees with the observation, is ignored (the observer never emits one). A request
    without a well-formed datum is `MALFORMED`.
  - Deciding catches every runtime exception except a store failure and records `MALFORMED`: a
    value out of range, a stored record that does not decode, or any other deterministic fault of
    the input. Its partial writes are dropped, so every node and every replay decides the same.
  - Store and commit failures are not decisions. The transition runs over a guarded store, so any
    exception the store raises, whatever its type, is a store failure, which the catch above never
    takes for bad request data. It propagates, so the block's application fails as a whole and a
    replay decides the request exactly once.
  - A re-delivered request whose record exists changes nothing.
  - The same split holds for every `asset-payments` observation handler: deposit credit, CIP-113
    wiring, payout confirmation, the gate facts (the exit-mode freeze, the open vault's shard
    bootstrap and anchor gate) and forced requests. Malformed input is decided by the decoders and
    dropped or recorded deterministically; a store or commit failure fails the block, so a transient
    failure can never drop a fact such as the freeze.
- **R4. Pruning.** `asset-forced-withdrawal-v1` also reports burns of the policy's tokens. A record
  is deleted after the token burn is observed. A burned token can never
  be referenced again, so pruning cannot re-arm trigger (b), and state stays bounded. *(r25)* A burn
  of a token that has no record changes nothing. **Known limit:** in exit mode, a request minted
  and burned in the same L1 block can leave a stale `DOMAIN_FROZEN` record when its burn
  observation is applied before its request observation. It has no effect on funds, and the domain
  is terminal.
- **R5. Doctor check.** The doctor and genesis validation require that `forcedDeadlineMs` is at
  least 10 × (stability-depth time + anchor interval).

  *(r27)* **Known limit, guarded by the nodes.** A request minted before the chain's first L1 baseline is
  never observed (delivery starts at the tip, with no backfill), so I24 fails for it and trigger (b) can use
  it after the deadline. Nodes that settle or anchor refuse to start before the first anchor while the inbox
  holds any request without a committed record; after launch, a request unrecorded past the stability window
  plus a margin is an alert in every reconciliation pass. The launch ceremony publishes no domain parameters
  before the nodes follow L1, and is redone with fresh seeds if the check fires.

  *(r25)* **Where it is checked.** The genesis settings are `machines.asset-payments.forced.*`:
  `observer-id`, `deadline-ms` and `heartbeat-timeout-ms`. Each timing defaults to 72 h and must lie
  in [24 h, 30 d] (§8). R5 reads `deadline-ms ≥ 10 × (d × 20 s + anchor interval)`, where `d` is
  the larger of `min-stability-depth` and the consensus profile's `l1.stability-depth`:
  - the depth term is consensus and is checked on every node;
  - the anchor-interval term (`anchor.max-interval-minutes`) is checked only on a node that
    anchors. A follower cannot know the leader's cadence and must not refuse a valid chain;
  - the state-machine context passes both values (framework addition 11), because the plugin
    settings never carry them.

  The three settings join the settings digest only when present, so a chain without them keeps its
  digest (ADR-065 I55).

  *(r25)* **When `forced.*` is required.** It is required whenever an exit-mode observer or an open
  vault is configured, because the exit-mode thread script takes the inbox policy and the deadline.
  `forced.*` in turn requires the payout and exit-mode observers to be defined (a reserved forced
  claim is confirmed like any claim; the freeze decides `DOMAIN_FROZEN`). The exit-mode observer's
  thread pins are required, and on a settling node they must equal the executor's thread. The
  forced observer must pin this domain and depth.

  *(r25)* **Derivation check.** A settling node's `asset-settlement` executor carries
  `forced-inbox.policy-id`, `heartbeat-timeout-ms`, `forced-deadline-ms`, `forced-key-prefix` and
  `max-mint-window-ms`. At startup it derives `ForcedInboxValidator` and `ExitModeThreadValidator`
  from these values plus the domain, the pinned anchor, the exit-mode policy, `max-pause-ms` and the
  status key, and refuses to start unless the derived scripts are the pinned inbox policy and
  exit-mode script hash. The ledger requires the executor's policy id, timings, key prefix and status
  key to equal its genesis values. So R5 holds for the values the scripts enforce, and no separate
  doctor command is needed.

  Each request costs its author a transaction fee plus min-ADA locked until the burn. The
  journal's back-pressure halts intake rather than dropping requests (ADR-041). The 72 h default
  deadline leaves room for any realistic backlog.

**3. Exit-mode thread and triggers.**
- **Thread.** There is one `ExitModeV1` thread per domain: a one-shot token at a pinned address,
  created with `mode = NORMAL` (the policy requires the receiving output to carry `NORMAL`, r16).
  *(r30)* The token is named with the 28-byte hash of the script it is minted into: the policy
  mints exactly one token, into exactly one output at the enterprise script address of that name,
  holding lovelace and the token only, with no reference script. `ExitModeThreadValidator` keeps
  the name equal to its own hash. The `EXIT` continuation holds only lovelace and the thread token
  and carries no reference script (r16). V11 requires every vault redeemer to reference it and to
  check the pinned policy, the token named with the pinned thread hash, that hash's enterprise
  address and the datum shape. This is the same authentication V1 applies to the anchor.
- **Entering exit mode.** `EnterExitMode` is permissionless. It moves the thread to
  `EXIT(frozenRoot, frozenHeight, frozenAtMs)`, taken from the referenced anchor. It is valid if
  any one trigger holds:

| Trigger | Condition (with `lb = lowerBound(validity)`) |
|---|---|
| (a) Stale anchor | `lb ≥ anchor.updatedAtMs + heartbeatTimeoutMs` |
| (b) Censored request | All of: a reference input at the exact inbox address carrying a token of `ForcedInboxValidator`'s policy; `requestId = token name`; `lb ≥ postedAtMs + forcedDeadlineMs`; `anchor.updatedAtMs ≥ postedAtMs + forcedDeadlineMs`; and an **exclusion** proof of `forcedPrefix ‖ requestId` under the anchor's root. |
| (c) Prolonged pause (R5-F1) | The anchored `DomainStatusV1` is `PAUSED` or `HALTED`, and `lb ≥ status.sinceMs + maxPauseMs` |

Exit mode is terminal in v1 (Q17).

**4. Spending in `EXIT`.** These rules apply to every redeemer:
- **Proofs.** Every exit-mode proof is checked against `ExitModeV1.frozenRoot`. None needs the live
  anchor as a reference input, so anchor churn cannot starve exits.
- **Shard routing.** Escape nullifiers go to a shard by their last nibble, like claim ids.
- **`Settle`, co-signed `Accept`, and governed claims** are rejected. Governed claims are never
  paid in exit mode (I22).
- **`Exit`** pays user claims that are `RESERVED` in `frozenRoot`:
  - no delay and **no status check**: liveness wins, and the timeouts are the detection window;
  - the nullifier still protects the claim.
- **`BalanceExit(AccountId, recipient)`**, where `recipient` must be a non-script Shelley payment
  address. It proves one **exit leaf**,
  `ExitLeafV1(holderKeyHash, VaultId, amount, vaultLovelace)`, at the script-computed key
  `exitKeyPrefix ‖ VaultId ‖ holderId` under `frozenRoot`. It requires:
  - `holderKeyHash` in `extraSignatories`;
  - a shard insert list that **equals exactly** the singleton
    `[blake2b-256("escape\0" ‖ VaultId ‖ holderId)]`, computed by the script, so one exit can
    never burn another holder's entitlement (r9, I17);
  - one output paying `amount` of the vault asset plus at least `vaultLovelace`;
  - the vault value equation V6 for the rest.

  That is one state proof plus one shard proof. For the ADA vault, `vaultLovelace` is always 0
  (V5).
- **Proved `Accept` and `Refund`** follow D8f.
- **`Consolidate` (r15)** is permissionless and EXIT-only. It merges two or more accepted, clean
  vault UTxOs into one exact `VaultContinuationV1([])`, with no shard input and no payout, so
  fragmented custody never blocks a `BalanceExit` by transaction size. In `NORMAL` it would let
  anyone invalidate in-flight `Settle` and `Exit` transactions every round by donating a top-up
  and consolidating it with live custody, and `Settle` already merges its inputs.
  - **Accepted trade-off (r16).** The same contention remains in exit mode: a griefer can merge
    live custody each round, which costs them about one min-ADA donation plus a fee per round. The
    users affected rebuild their `BalanceExit` or `Exit` on the merged UTxO, which holds the same
    value; nothing can be lost or blocked for longer than the griefer keeps paying.

**5. Exit leaves.** Exit leaves are consumer-neutral and form a partition (I25):
- Every consumer that wants the escape-hatch trust label maintains exactly one exit leaf per
  `(holder, VaultId)` covering **all** value attributable to that holder that is not in a claim.
- **`asset-payments`.** The exit leaf is the account-and-vault leaf itself:
  `amount = available + any locked compartments`, `vaultLovelace = minAdaCredit`. Storing it this
  way means `BalanceExit` needs one proof, and a zero credit is simply 0.
- **`asset-escrow`.** An open escrow keeps an exit leaf for its depositor's refund key.
- **No exit leaves.** A consumer that cannot partition its liabilities this way must not
  advertise the escape hatch.
- **Assets.** v1 has exactly one vault per `AssetId` (I29), so a balance exits once.
- **Owner rotation.** `ROTATE_OWNER` updates `holderKeyHash`. A rotation after the frozen root
  is void, so a compromised old key can still exit that balance. The trust label states this.

**6. Why exit mode stays solvent (I25), per vault and unit.**
- **Custody** is all UTxOs at the vault address at the exit L1 point: accepted ones plus
  unaccepted deposits.
- **The frozen root obliges** the following. These are liabilities only:
  - Σ exit leaves, minus those whose escape nullifier is already on L1;
  - Σ claims `RESERVED` in the frozen root, minus those whose nullifier is already on L1.
- **Backing for those liabilities** is accepted custody plus each `CREDITED` but unaccepted
  deposit UTxO. That UTxO counts once, as backing. Its liability already sits in the holder's exit
  leaf or claim. A proved `Accept` changes the form of the backing, not the obligation (r9).
- **Uncredited or absent deposits** are refunded from their own UTxO and are outside the
  equation.
- **The argument.** Under V12, every `Settle` before the freeze paid a claim reserved at or below
  some anchored height, which is ≤ `frozenHeight`. So that claim is `RESERVED` or `PAID` in the
  frozen root, never counted in an exit leaf, and its nullifier blocks a second payment. Accepted
  custody plus credited-but-unaccepted deposits therefore equals the obligations plus surplus,
  where surplus is the floor, donations and unattributed value.
- **What is left.** The floor and unattributed value remain stranded in a terminal exit-mode
  vault. That is stated.

**7. Data availability without operators (R5-F9).**
- *(r28)* **Data-availability mode.** Each deployment pins `data-availability.mode` in genesis. It always
  enters the settings digest, the default included, and the trust label carries it (§9). The scripts, exit
  mode and every exit path are the same in all modes. **How far the escape hatch works without operators
  depends on the mode:**
  - **`published`: unconditionally.** Change sets and checkpoints are published to independent stores
    (below). Anyone can rebuild the state at every root covered by retained published history, from the
    oldest kept checkpoint on, the frozen root included, from L1 and published data.
  - **`member-retention`** (the default): while at least one member organization serves proofs, or for a user
    who holds the proofs for the frozen root.
  - **`none`:** with the operators' proofs, or the user's own saved proofs.

  L1 alone never supplies an exit-leaf proof: it comes from published data, a member or a saved proof.
- *(r28)* **Proof retention per mode** (each a startup check in `asset-payments`, through framework addition
  12):
  - **`published`:** a co-signing node that prunes proofs must run `state.proof-pruning.l1-stable-anchor-floor
    =true`, because its change-set check needs the trie at the spent anchor's root.
  - **`member-retention`:** every member that prunes proofs must run the anchor floor. With it, a member keeps
    proofs from the latest L1-stable anchor on (D8b), and framework addition 10 keeps everything from the frozen
    height once exit mode is recorded.
  - **`none`:** no check. The r25 warning below remains.
- **State proofs.** In every mode, after each L1-stable anchor, the client SDK saves the latest proofs a
  user's exits need. These are the keys `FrozenSnapshotPlan` collects for each vault where the user holds a
  balance or a claim:
  - the user's exit leaves;
  - the claims paying the user's keys;
  - the record or verified absence of every deposit refundable to the user's keys;
  - **the record of every deposit-shaped output at that vault's address**, including credited deposits that
    other users made. A holder may need to `Accept` those by proof before a `BalanceExit` has custody to spend.
- *(r28)* **Published data (`published` only).**
  - **Where it lives.** The formats (`state-publication-v1.cddl`) and the pointer codec live in a pure library,
    `framework/publication`. It depends only on `framework/api` and the MPF library. Its rebuild client reaches
    L1 and the stores through interfaces the caller supplies.
  - **Encoding.** Objects are uncompressed canonical CBOR (RFC 8949 §4.2.1): they are mostly hashes, and
    members compare bytes. Stores may use transport encoding.
  - **Change sets.** Every non-heartbeat advance has a change set, `state-change-set-v1`: the entries that
    differ between the root of the anchor the advance spends (`base-root`) and its own root.
    - Entries are strictly ascending by path, one per path, with no no-ops.
    - A full put is `[0, key, value]`, a redacted put is `[1, path32, valueHash32]`, and a delete is
      `[2, path32]`.
    - The bootstrap's zero root is the empty trie. Change sets chain by root.
  - **Checkpoints.** `state-checkpoint-v1` holds the full state at the new root of every advance from height
    `s` to `n` with `floor(n / K) > floor(s / K)`. `K = checkpoint-interval-blocks` is a genesis setting,
    always in the settings digest, at least 1,000, default 86,400.
    - It is a manifest plus path-range parts. A part is cut at the first entry boundary at or past 1 GiB, and
      is at most 4 GiB; each carries a hash and a CID.
    - It is exported after the advance is L1-stable, under a lease taken when the leader builds the advance or a
      member's `verifyAdvance` passes. The lease is released, and the checkpoint skipped, after about `2 × K`
      blocks.
    - It never gates anchoring.
  - **Redaction.** Entries under the disclosed prefixes are written in full:
    - those the exit scripts prove: claims and claim statuses, deposits, exit leaves, forced records and the
      status leaf;
    - those exit discovery reads: accounts, the registry, lanes, `ap/claim-seq`, `ap/claim-index/`, held
      deposits, and the domain and exit-mode records.

    All other entries are redacted. The rules come from the state machine (§7 framework addition 13).
    - Each rule starts with a `kind`. v1 defines the prefix rule `[0, component / null, local-prefix]`, and a
      reader refuses a kind it does not know.
    - The rules are sorted ascending by the bytewise order of each rule's full canonical CBOR encoding, and
      duplicates are refused.
    - **Disclosed entries are public.**
  - **Binding.**
    - A client checks every object's bytes against L1: change sets against their advance's pointer, checkpoint
      manifests against an attestation in a later advance's pointer, parts against the manifest. These byte
      checks, not the root, prove what is disclosed, because a redacted form has the same root.
    - Then, as a separate step, the client loads the checkpoint (or the empty trie) into an `MpfTrie` in
      pre-hashed form, applies the change sets in order checking each `base-root` and resulting root, and
      compares the final root with the L1 anchor datum (in exit mode, also with `frozenRoot`).
  - **Lookup.**
    - Deterministic keys under `v1/<namespace>/`, where `namespace = blake2b-256(CBOR [chainId,
      chainGenesisId, applicationId, commitmentProfileId, formatFingerprint])`.
    - The pointer in the advance transaction's metadata, label 7015, carries: the change set's hash, size and
      CID; advisory URLs; `base-root`; the previous change set's hash, as a locator only; and optionally a
      checkpoint attestation (root, manifest hash, size and CID).
    - A reader walks back along the anchor thread to the transaction carrying label 7015. A frozen root's
      pointer cannot change, but its CIDs and keys work wherever the objects are hosted.
  - **CIDs** are computed in-house with fixed UnixFS parameters, so members can compare them.
    - If a node's Kubo reports a different CID, only that IPFS target is unavailable; an advance is never
      refused for it.
    - Golden vectors are checked against both pinned Kubo versions. If either disagrees, CIDs become
      unverified locators outside the compared bytes, which is safe because clients check bytes against L1.
  - **Stores.** `state-publication-store` plugin contributions: S3, IPFS (optional), and a local `file` store
    for demos. The leader publishes and members mirror; at least one store should outlive the operators.
  - **Independent stores.** Each co-signing member declares, for its own store targets, which are operated
    independently of the members (`independent=true`), such as by an auditor or a regulator.
    - On a mainnet domain (the network id is pinned in the domain), a co-signing node in `published` refuses to
      start unless at least one of its own targets is independent, and `file` targets never count toward
      `min-retrievable` there.
    - On other networks it starts with a warning, and the trust label carries the demo text, so a `file` proof
      of concept needs no extra flags.
    - A `file` target can never be declared independent.
    - The independent store is **not** required at signing time, so one store outage cannot halt withdrawals.
      While an independent store lacks any change set since the latest attested checkpoint, including under the
      override, an alert stays up and the trust label shows the reduced guarantee, until backfill completes.
  - **Size.** The leader caps a change set at 1 GiB. When the change set to its tip is larger, for example
    after a store outage, it anchors a lower height that fits and catches up over several advances.
  - **Retention.** Nodes delete nothing, and store lifecycle rules must not expire published objects. An
    offline tool keeps the newest `keep-checkpoints` attested checkpoints (at least 2). Before it deletes
    anything:
    - each kept checkpoint must verify from at least `min-retrievable` distinct stores;
    - the newest kept checkpoint must have been L1-stable for 7 days;
    - the domain must not be in exit mode.

    It may then delete only older checkpoints, and change sets older than the oldest kept checkpoint.
- **Publish before anchoring (r9, Codex r7 F5; mechanism r28, `published` only).**
  - **Sign request v2** (`framework/cardano`) is `[2, body, policyId, scriptHash, auxData / null]`. It replaces
    v1. What a member requires depends on the advance and on its own node (G15):
    - **Publication enabled on this node, and the advance is not a pure heartbeat:** the pointer is required.
      `auxData` is present, `blake2b-256(auxData)` equals the body's `auxiliary_data_hash`, and the auxiliary data
      holds exactly label 7015, with no other label and no script, and a well-formed pointer.
    - **Otherwise** (publication off on this node, in any mode): `auxData` is null and the body has no
      `auxiliary_data_hash`.
    - **A pure heartbeat**, in every mode: no auxiliary data at all.

    A member refuses any request outside its case.
  - **The check.** Before a member co-signs an advance that is not a pure heartbeat, it computes its own change
    set by diffing its own tries at `base-root` and the new root. It reads the change set from at least
    `min-retrievable` (at least 2) of its read endpoints, its own mirror included, each matching its own bytes.
    The pointer must name exactly the hash, size, base and CIDs of the bytes it verified.
  - **Attestation.** The leader attaches a checkpoint attestation only:
    - after its own publication and read-back of that checkpoint;
    - to a change set of at most 64 MiB, never a catch-up step;
    - in the **first** two rounds of a target.

    After three targets without success, the checkpoint is given up and the next one supersedes it.
    - A member signs an attestation only if the manifest matches its own export.
    - A member with no export and no way to make one records the local reason `NO_EXPORT` and does not sign. No
      reply message is sent, so the leader sees only the round's timeout; it counts that round as a failed
      attestation round, and the two-round bound is unchanged.
    - So an unattestable checkpoint delays anchoring by at most two rounds per target, over at most three
      targets.
  - **Failures.** A failed read only defers the signature, with backoff. A mismatch is refused.
  - **The leader** applies the same check to itself, and keeps one target until it is anchored or abandoned.
  - **The guarantee.** From the first advance on, a root never becomes final on L1 while its data exists only
    on operator nodes.
  - **The cost.** Publication latency adds to anchoring and, because `Settle` pays only claims at or below the
    anchored height (V12), to withdrawal latency. A publication outage halts new withdrawals.
  - **Policy.** The check is node-local co-sign policy. `asset-payments` refuses to start a co-signing node
    without it in `published` mode (§7 framework addition 12). Outside `published`, a co-signing node refuses to start with
    `anchor.publication.enabled=true`, so a node never runs a check its chain's mode does not define.
- *(r28)* **Stall safety (`published`).**
  - **Trigger (a).** After the first advance, pure heartbeats bypass the check. The leader sends one whenever the
    anchor is due and no newer target is published, even while its tip is ahead, and after a failed round. So a
    store outage never fires trigger (a).
  - **Trigger (b).** A forced request behind a stale root lets anyone enter exit mode after about
    `forcedDeadlineMs`. That freezes a published root.
  - **Trigger (c).** An outage can keep a `PAUSED` status anchored after the chain has resumed. If it lasts past
    `maxPauseMs` from the pause, trigger (c) fires.
    - The status change alone does not make a small change set: a change set holds every change since the
      anchored root.
    - So when the anchored status is `PAUSED` and the committed status is `ACTIVE`, the leader's next target is
      the resume height, the smallest advance that clears the pause, before catching up further. The resume
      height yields to the 1 GiB step cap: when the change set to it is larger, the leader catches up in capped
      steps toward it first.
    - A paging alert, "anchored status PAUSED while committed ACTIVE", runs on every member (§11).
  - **Alerts.** Root age, the time since the last non-heartbeat advance, is a mandatory paging alert on every
    member.
  - **Mitigations:** three stores with two required; relocation; stepwise catch-up; and, on anchoring nodes,
    `max-interval + publish-timeout + verify-timeout ≤ min(heartbeatTimeoutMs, forcedDeadlineMs) / 10`.
  - **The override.** There is no automatic grace. A member's operator may set a time-boxed override (at most
    24 h, persisted, logged, coordinated by the runbook) that lowers that member's `min-retrievable` to 1,
    never 0. After recovery, the leader and mirrors backfill every change set since the latest retrievable
    checkpoint to all their stores, and an alert stays up until that is done.
- **Shard witnesses.** The SDK **rebuilds each shard trie from L1 alone**, by replaying shard
  spends from the bootstrap. Their redeemers carry the inserted ids, readable through any
  Cardano chain indexer. It then checks the result against the live shard root. No operator API
  is needed.
- **Mass exit.** Throughput is one shard spend per shard per block for each vault: 16 parallel
  lanes. M4a reports the measured figure.
- *(r25)* **Node retention of exit proofs (framework addition 10).** Once the ledger has recorded
  exit mode, `asset-payments` names the frozen height as its proof-retention floor, so a node that
  prunes MPF proofs keeps every proof from the frozen root on: the status leaf, exit leaves,
  reserved claims, deposit records and the absences user exits prove. After the freeze the ledger
  refuses every intent, reservation and credit, so the state kept stays bounded. The floor is
  node-local: it has no effect on consensus, chain identity or the settings digest. Proofs pruned
  before exit mode was recorded are gone, so a chain with an exit-mode thread whose nodes prune
  should set `state.proof-pruning.l1-stable-anchor-floor=true` (D8b). Two warnings cover this: at
  startup, `asset-payments` warns when proof pruning is on without the anchor floor on a chain with
  an exit-mode observer; in exit mode, the open vault's doctor warns when this node cannot serve the
  status leaf's proof at the frozen height. *(r28)* The startup warning becomes a startup failure in
  `published` (for co-signing nodes) and in `member-retention` (for members); only `none` keeps the
  warning (§7 above).
- *(r25)* **User-side tools, as built.** In `asset-gateway-cardano-support`, each builder checks its
  preconditions, refuses with a plain reason, and evaluates every script before returning:
  - `EnterExitMode`: triggers (a), (b) and (c). The continuation is `EXIT(frozenRoot,
    frozenHeight, frozenAtMs)` from the referenced live anchor; other tokens on the thread go to
    the fee payer, and a min-UTxO top-up of the `EXIT` datum stays in the terminal thread.
  - `ShardHistory`: a shard's paid-id set rebuilt from L1 history alone. It follows the shard
    thread from the live output back to its bootstrap and reads each spend's ids from its shard
    redeemer, or from the vault continuation the scripts require to list the same ids, or from a
    `SweepPaidV1` output. Every step must reproduce that step's shard datum root, so any history
    that omits, adds or reorders an insert is refused. A saved checkpoint is used only if its
    outpoint is still on the thread and its ids fold to its root; a step bound limits the walk.
  - Every exit path for every vault kind: `DedicatedUserExits` (dedicated native vaults, the ADA
    vault included), `UserExits` (open-vault lanes, ADR-065) and `ProgrammableUserExits` (CIP-113
    vaults, ADR-061). Each builds the claim `Exit` and the proved `Accept` (D8f) in `NORMAL` under
    the live anchor or in `EXIT` under the frozen root, and `BalanceExit`, `Consolidate` (§4) and the
    refunds (D8f) in `EXIT`. Only the fee payer signs, plus the holder key for `BalanceExit` and the
    refund key for a refund. A dedicated vault is a spend validator that forbids withdrawals, so no
    reward account is involved. An exit-mode action delegated to an exit delegate (the open vault,
    CIP-113) withdraws the delegate's live reward balance in full, as Conway requires of a
    withdrawal; the QA tool reads it from the user's L1 node and refuses when the node cannot tell.
  - **Script limits of the dedicated vault**, found while building these:
    - an output at a dedicated vault whose datum is not a `Constr 0` of exactly three fields with
      a 28-byte refund key has no `EXIT`-mode path: neither refund accepts it;
    - the ADA vault's `BalanceExit` rejects an exit leaf carrying vault lovelace (V5). The
      `asset-payments` ADA leaf always carries 0, so this does not bind that ledger;
    - `RefundUncredited` and `RefundAbsent` pay the deposit's exact value, with no lovelace top-up
      (unlike the open vault's V25, ADR-065). If the L1 minimum UTxO of the refund output rises
      above the deposit's lovelace, that refund cannot be built until a future script version. The
      same limit holds for CIP-113 vaults (ADR-061 D11).
  - `ForcedRequests`: the R1 mint (a withdrawal, or an ADR-065 D18 release) and the R2 burn of one
    requester's requests, either with each record's inclusion proof under the live anchor or with
    the thread in `EXIT`. The burn builder returns, with the summed lovelace, every other token the
    request outputs carry; R1 and R2 constrain only the inbox policy's tokens and the lovelace.

  The QA tool (`qa/harness/asset-gateway/GatewayDevnet.java`) exposes them as `gw` commands. Its
  `frozen-snapshot` command saves the proofs named users need (at the frozen height, or at the
  live anchor's height in `NORMAL`), for open-vault lanes, dedicated vaults (`vault:N` targets) and
  pending forced requests. `FrozenSnapshotPlan` (support module) names the keys per vault: each
  holder's exit leaf, the reserved claims paying the holder's key, and the record or verified
  absence of each deposit at the vault address. Each proof is checked for its key, height, root
  and inclusion or absence, and nothing is written if any fails. The exit commands read such a file as their proof
  source (`GW_PROOFS=file:<file>`). This is proof saving by an explicit command, not the SDK's
  automatic saving at every L1-stable anchor.
- *(r25)* **Not built yet.** The data-availability modes, publication (change sets, checkpoints, stores,
  the publish-before-anchoring check) and the outcome roots for receipts, all designed in r28; the manual
  leader handover runbook (§1). *(r27)* Exit-mode relaying by the node
  (D9) is built, and the mass-exit throughput is measured (§8, M4a).
  *(r28, M4a P1–P6)* **Now built:**
  - the three data-availability modes, with their genesis settings, startup checks and trust-label field;
  - `framework/publication`: the formats, the label-7015 pointer, in-house CIDs and the rebuild client;
  - change-set and checkpoint export under export leases (`framework/core`);
  - the `state-publication-store` kind, with the `file`, `s3` and `ipfs` stores;
  - the publication worker and the publish-before-anchoring check (`framework/cardano`): sign request v2, the
    pinned target and 1 GiB step cap, checkpoint attestation, the override endpoint and backfill;
  - outcome roots for receipts, with optional retention;
  - the exit app's rebuild from published data; the payments client's receipt verification, **Save proof** and
    automatic exit-proof saving after each anchor; the QA tool's `gw publication verify|fetch|cleanup`;
  - the guide `docs/appchain/STATE_PUBLICATION.md` and the runbook `docs/appchain/ANCHOR_LEADER_HANDOVER.md`.

  *(M4a P7, 2026-12-02)* **Drilled** on a time-advanced devnet L1 (`DEVKIT_PUBLICATION_DEMO.md`): criteria (14),
  (15) and (16) passed; (12) passed in part and (13) in part (§8, M4a).

  **Still open:**
  - F8, a leader handover during a pending membership handoff: deferred behind the gate in §8 (M4a), since it
    needs a governed-membership payments deployment and harness support for governance member changes;
  - the alert gauges and thresholds of the runbook (root age, publication, stores, override); the two mandatory
    pages, root age and the paused root, are status fields on every member (`anchor.rootAgeMs`,
    `anchor.anchoredPausedWhileCommittedActive`), and the runbook alerts on status fields until the gauges exist;
  - cleanup deletes only from `file` stores.

**8. Parameters.** All are script parameters with on-chain bounds:

| Parameter | Default | Bounds |
|---|---|---|
| `heartbeatTimeoutMs` | 72 h | [24 h, 30 d] |
| `forcedDeadlineMs` | 72 h | [24 h, 30 d] |
| `maxPauseMs` | 7 d | [72 h, 30 d] |

**9. Trust label.** `FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`. If operators disappear, censor or keep
the domain paused, customers can withdraw their balance and claims as of the last anchored root,
using only L1 and saved or published data. A colluding threshold can still steal by anchoring a
false root, or by recording a false rejection. ZK removes the first (§13a).

*(r28)* The label carries the data-availability mode:
- `PUBLISHED`: exits work with every operator gone. It adds "no independent store declared" when no store is
  `independent=true`, and "local files only (demo)" when every store is `file`.
- `MEMBER_RETENTION`: exits work while one member organization survives, or with the user's saved proofs for
  the frozen root.
- `OPERATORS_ONLY`.

In `published`, the disclosed state is public: balances by account, claims and their statuses, deposits,
forced records, accounts and the registry. A fresh anchor no longer means a current root: new withdrawals
wait until a published root is anchored.

### D8h. Co-sign safety, handoff, observers and the shard mirror (new in r5, review round 3)

**1. Body checks must resolve every input (R3-F2).**

The problem: members' keys are required signers for both `anchor.ak` and `Settle`, and an L1
witness signs the whole body hash. A co-sign request that carries only the body would let a
"liveness-only" owner smuggle the live anchor UTxO into a `Settle`-looking transaction and
capture the anchor.

The rule for **every** co-sign service (`Settle`, co-signed `Accept`, and anchor advances): a
member signs only after doing all of the following. The **owner applies the same checks before
it signs itself** (r7).
0. **Signing data (r7).** *(r28: this rule applies to the vault co-sign services, `Settle` and co-signed
   `Accept`. Anchor co-signing uses sign request v2, D8g §7; `ScriptAnchorService.java:1254-1271, 2904-2911`.)*
   The request carries the full unsigned transaction: the body plus a
   witness set that holds redeemers and datums but no vkey witnesses. The member recomputes
   `script_data_hash` and refuses to sign on a mismatch. It can therefore inspect the claim ids
   and shard inserts in the redeemers. *(r19)* The member also refuses a request that does not
   re-serialize to its own bytes, so the hash it signs is the id of the transaction it received,
   and bounds the validity interval by its own L1 time: a TTL is required, at most 15 minutes past
   its tip (the owner's window of at most 10 minutes plus 5 minutes of skew), and the validity
   start at most 5 minutes past it. Every member therefore needs the slot clock. *(r20)* Every
   member's clock must be within about 5 minutes of the owner's; a member whose clock lags further
   refuses honest bodies as `l1-tip-bound`, which its co-sign status reports as degraded.
1. Resolve every `body.inputs` entry, including collateral inputs, against its own
   `l1UtxoView()`. If any input is unknown, refuse to sign. Refuse also if any input is locked by
   the **member's own** key hash, so the member's witness authorizes nothing else.
2. Check, for vault spends:
   - at least one input is at this vault's pinned address;
   - no script input other than this vault's own and, for `Settle` only, the shard input of step 5;
   - for anchor advances, the only script input is the anchor UTxO.
3. Check that `mint`, certificates and withdrawals are empty. For vault spends, also check that
   `reference_inputs` include the pinned live anchor (and the exit-mode thread, V11).
4. **For `Accept`:** check that the inputs are only deposit-shaped, there is no shard input and
   no claims, there is one exact continuation, and each deposit is `CREDITED` at or below the
   referenced anchor's height.
5. **For `Settle`:** check that exactly one input carries this vault's shard thread token, and *(r19)*
   that its native assets are exactly that token. Check that exactly one output pays the shard
   script: at the exact shard address, holding only lovelace (at least the input's) and the thread
   token, with no reference script, and with the datum whose root is the fold of the redeemer's
   inserts from the input's root. *(r20)* Each insert's proof must also pass the shard script's
   own shape rules (`isWellFormed`, `excludedTerminalIsUnambiguous`), so the member accepts
   exactly the proofs the script accepts. *(r23)* Both shard backends enforce these rules, so the
   fold check is the same for either; only the pinned shard hash and address differ. Check the outputs against V5–V7. Every claim must be one of the member's own `RESERVED`
   claims with `USER_WITHDRAWAL` kind and exact fields, at a reservation height at or below the
   referenced anchor's height (V12). The domain must be `ACTIVE` and the exit-mode thread
   `NORMAL`.
6. *(r21)* **For `Accept` and `Settle`:** the required signers must name at least the referenced
   anchor's threshold of distinct members (V9), so a member never signs a body that its quorum's
   signatures could not make pass on L1.

The anchor side needs its own fix. `ScriptAnchorService.verifyAdvance` must apply the same
"no other script input, no mint, certificates or withdrawals" rule. That is framework
addition 6 (§7), and §12 gate 2 covers it.

**2. Membership handoff (R3-F7).**

`ScriptAnchorService` (l.877-885) refuses a datum whose members differ from the node's *current*
epoch, which blocks D8b step 2. Framework addition 4 therefore also makes the leader and the
followers recognize a **committed pending** membership epoch as the anchor's next member set.

During the window between step 2 and step 4:
- `Settle` signers are taken from the **referenced anchor datum's** member set (V9), not from
  `context.members()`;
- the co-sign round collects from that set.

**3. New observers** (R3-F7; listed in D2, §7 and V5 as of r7). Each has a claim schema and a consensus
identity:

| Observer | Reports |
|---|---|
| `asset-anchor-v1` | Stable anchor outputs: height, `updatedAtMs`, member set, threshold, state root. It feeds the D8b deposit gate, the handoff step 3, and the proof floor. |
| `asset-shard-bootstrap-v1` | The 16 shard outputs per vault, each with an empty root and exactly one thread token and *(r19)* no other native asset. It feeds the D8c deposit gate. *(r23)* It and the payout observer read the pinned shard address, so they serve either shard backend. |
| `asset-exit-mode-v1` | The exit-mode thread moving to `EXIT`. The ledger then freezes: no further intents, reservations or credits. Deposits that arrive later are refunded through `Refund`. |
| `asset-forced-withdrawal-v1` | Inbox outputs carrying a token of the pinned policy (D8g R1). It reports a bounded summary, so a malformed datum yields `MALFORMED`, never silence. |

Each of these observers gets fixtures in V5: authentic and spoofed outputs, malformed datums,
same-block ordering, and rollback.

**4. Payout authentication hardening (R3-F6).** `asset-vault-payout-v1` accepts a transaction only
when all of these hold:
- `shardThreadPolicyId` does not appear in `tx.mint`;
- **exactly one** output sits at the shard address;
- that output carries exactly one token of the policy.

The shard bootstrap transaction, which mints, can therefore never be read as a payout.

**5. Proof floor (R3-F7).** `retainFrom` is tied to the **L1-stable** anchor height, as finalized
by `asset-anchor-v1`, not to the tip-confirmed height. A rolled-back anchor advance therefore
never leaves the restored anchor without proofs.

**6. Shard mirror source (R3-F9).** The executor's mirror is built from three sources:
- confirmed inserts, taken from `PAID` claims in committed state, and *(r19)* from
  `PAID_MISMATCH` claims, whose nullifiers are on L1 too. An insert of an id the ledger never
  reserved is recovered only by the L1-only shard rebuild (D8g §7);
- its **own** submitted inserts that are not yet stable. The executor built them, so it can apply
  them optimistically. That lets it chain batches on one shard without waiting a stability
  window;
- a check against the live shard datum root in `UtxoState`.

If that check finds a mismatch, the executor drops the optimistic part and waits for
confirmations. A mismatch means a third-party `Exit` or a rollback.

The domain API serves witnesses from the confirmed part, plus the live root. Throughput is 16
shards in parallel, each chaining its own batches.

**7. One executor per chain.** `AppChainEffectContext` has a single `BridgeDiffusionHandler`, and
the last registration wins. So one `asset-settlement` executor serves every vault of a chain, and
it cannot share a chain with the EUTxO bridge unless the handler is multiplexed.

**8. Anchor datum validation (R3-F10).** `MpfAnchorLib` (V1, V9) checks two things before using
the member set, as `anchor.ak` and `SettlementVaultValidator` do:
- `member_keys` are strictly ascending, unique, and 32 bytes each;
- `1 ≤ threshold ≤ count`.

**9. Accounting units (R3-F9, R3-F10).**
- `paid_lovelace` increases by `claim.vaultLovelace`, never by the lovelace actually in the
  output, because a builder may have supplemented it.
- D15's per-unit equations cover exactly `u ∈ {A, lovelace}`.
- Foreign tokens on L1 are reported separately as unattributed.

### D9. Settlement executors: the co-sign owner and the exit relayer

**Co-signed path.** The bundle's `asset-settlement` executor follows
`EutxoSettlementExecutorFactory`:
- **Members.** Every member registers a co-sign handler, reusing `SettlementCosignService`.
- **Owner.** The owner node builds `Settle` batches per shard from the claims in the committed
  `asset.settlement.batch` effect (D7).
- **Before signing**, each member, and the owner itself, runs the **body check** in D8h §1
  against its own committed state.

  This check stays small, and it gets its own review (§12). When the batch closes, on any
  result, the ledger re-batches the claims still `RESERVED` (D7 step 4).
- **What the owner builds** *(r19)*:
  - **Input selection.** Accepted vault custody (V10) is taken one input at a time by what is
    still needed: while the vault-asset debit is uncovered, the input with the most vault asset
    (then lovelace, then outpoint); after that *(r20)*, the input with the most lovelace (then
    outpoint). Selection stops once the inputs cover the debit plus the continuation's real
    requirement: the larger of the floor and the min-UTxO of the continuation as serialized, with
    its ids, remaining asset and *(r20)* actual lovelace. The selected inputs are then spent in
    canonical outpoint order, which redeemer indexes refer to. Dust at low outpoints therefore
    never fills `maxVaultInputs`.
  - **Supplements.** The fee wallet adds at most `max-supplement-per-payout` (default 0) to one
    payout's min-UTxO (D11). A claim that needs more is left out of the co-signed batch and stays
    `RESERVED` for `Exit`, where the relayer or the user supplements it. A batch of only such
    claims waits until its effect expires.
  - **Size.** The executor pays at most `max-settle-batch` claims of a batch and halves the batch
    when the transaction exceeds a per-transaction limit: size, units, *(r20)* a script out of
    budget, or more vault inputs than `max-vault-inputs`. Declared execution units, margins
    included, never exceed the protocol limits, and the size is measured with placeholder vkey
    witnesses of the final count. *(r20)* A claim that alone exceeds a limit is left `RESERVED`
    for `Exit` and the next claims are tried. The unpaid remainder stays `RESERVED` and is
    re-queued.
  - **Signers.** The required signers are the owner, when it is an anchor member, then *(r20)*
    the members that answered the effect's previous round, and for the rest the members not yet
    tried in this pass, then a new pass in key order. When every member has been tried, the pass
    ends and the next one starts from the responders alone, so a member that missed an earlier
    request is asked again. A member that does not answer is replaced while those that answered
    stay, so any healthy quorum is reached. The memory is dropped when the effect ends at the
    executor and is capped (LRU) for effects that end by expiry. The round accepts replies
    only from the members named in that attempt.
  - **Confirmation.** The executor reports `Confirmed` only once *(r20)* every claim of the
    transaction is `PAID` by that very transaction in committed state, never on tip inclusion. A
    claim resolved by another transaction, or as `PAID_MISMATCH`, closes the effect as superseded
    (`Failed`, non-retryable); past the inclusion deadline it is `Failed` too. The deadline and
    *(r20)* a bitmap of the batch positions the transaction pays are persisted with the
    transaction id in the effect's submitted reference, so a restart waits on the same claims
    until the same deadline. The inclusion timeout must exceed the stability window, checked at
    startup; the validity window is checked on the owner only.
  - **Concurrency** *(r20)*. The effect runtime runs several batches at once, so the owner
    serializes assembly (L1 read, selection, build, co-sign, submit). The inputs a pending
    submission spends are not selected again until it closes; a batch short of free custody or
    fee funds waits. A batch whose shard input a pending submission spends waits for its inclusion
    instead of building a conflicting `Settle`; chaining on the predicted shard output is a later
    optimization. The fee wallet must not hold the member key.
  - **Hold lifetime** *(r22, replacing r21)*. Holds are released only on L1 evidence, never by
    the wall clock or by a guess that a transaction is dead. The inputs of a `Settle`, `Accept` or
    `Exit` stay held until the node's applied L1 tip slot is strictly past the transaction's TTL
    slot, even once it has landed: a landed transaction's inputs are spent anyway, its change
    outputs are new outpoints, and holding to the TTL keeps a rollback of its own inclusion safe.
    A stale view whose tip does not move keeps the hold. A payout's nullifier inserts stay in the
    shard mirror until committed state accounts for them (each claim `PAID` or `PAID_MISMATCH`) or
    the tip is past the TTL and a readable view definitely holds none of the transaction's outputs,
    spent or unspent; a read that cannot answer never retires them. The host answers a failed point
    read with empty, so an empty answer counts as an absence only while the applied tip can be
    read. If the host has pruned a landed payout's spent outputs, its inserts retire early and the
    mirror waits for the payout observer, which costs liveness only. Inserts no longer end with the
    input hold. The input hold
    is not the `Settle` journal's: a confirmation timeout closes the journal entry and the effect,
    and the hold stays under this rule. A journal entry is also evicted when its input hold is
    released, never waiting for a probe; a later probe recovers it from the persisted reference.
    The validity window is at most 10 minutes on every node that builds: the owner and a relaying
    non-owner.
  - **Startup grace** *(r22, replacing r21)*. Holds live in memory. Before each submission the
    node persists the transaction's TTL slot durably (the temporary file synced, moved atomically,
    its directory synced where the platform allows), as the larger of the stored and the new slot,
    to a node-local file per chain and fee wallet: `<pending-ttl-file>.<chainId>.<walletHash8>`
    under its data directory. It does not submit if that write fails. After a start or restart, an
    owner or relayer assembles nothing new until its applied L1 tip is past the persisted slot.
    Without a valid file (missing, unreadable, negative, or further past the applied tip than the
    longest permitted window plus the slack) it waits the longest permitted validity window (10
    minutes) plus 2 minutes, whatever its current window setting, and until its applied tip is
    past its start slot plus 10 minutes. A `Settle` submitted before the restart is still probed
    from its persisted reference. *Known limit:* pending inserts are not persisted, so after a
    restart the next payout on a shard whose last payout is still unconfirmed waits for the payout
    observer, about the stability window. That costs liveness only.
- **Shared fixes** from the EUTxO stack carry over:
  - a durable journal;
  - a node-local operator wallet for fees;
  - a fail-closed round timeout.

**Exit relayer.** Any node, or any third party, works through claims in this order:
1. Wait until the claim is `EXIT_ELIGIBLE`, as defined in D7.
2. Fetch the claim proof and the status-leaf proof at the referenced anchor's height. *(r21)* A
   node's relayer references the live anchor. Its height is at or above the latest L1-stable
   anchor's, so it lies within the proof floor (D8b), and every proof is bound to that anchor's
   height, root and key. *(r20)* The relayer reads the domain status from the status-leaf proof,
   not from its committed state. A transaction whose referenced anchor rolls back fails on L1 and
   is rebuilt (D8b), once the L1 view is past its TTL. *(r21 corrects r20, which
   waited until the live anchor was L1-stable: on a chain that keeps anchoring, the live anchor is
   always newer than the stability window, so the relayer and the proved `Accept` starved.)* Fetch
   the
   shard exclusion witnesses from the shard mirror (D8h §6). Without operators, the SDK rebuilds
   that mirror from L1 alone (D8g §7). A mismatch with the shard's on-chain root stops the relayer
   for that shard.
3. Group claims by shard. Select vault UTxOs most useful first, as the co-signed path does, spend
   them in canonical outpoint order, and select again on contention. *(r27, replacing r19)* In exit
   mode the relayer pays every user claim `RESERVED` in the frozen root: it references no anchor,
   proves each claim and the status leaf at exactly the frozen height and root (which the node
   retains, D8g §7), and applies no delay and no status check (D8g §4, I30); governed claims are never
   paid (I22). Its validity window starts at the node's applied L1 tip and ends one window past the
   later of the wall clock and that tip. The node's batcher, in exit mode, submits only proved
   `Accept`s of deposits `CREDITED` in the
   frozen root. Refunds, `BalanceExit` and `Consolidate` stay user-side: the first two need the refund
   or holder key, and `Consolidate` pays no obligation and would invalidate the holders' in-flight
   exits (§4). *Known limit:* a `BalanceExit` inserts an escape id that committed state cannot
   enumerate, so once one lands on a shard the node's mirror misses that shard's root and the relayer
   stops the shard (step 2); the holders pay the claims left there with the L1-only shard rebuild
   (D8g §7). A CIP-113 vault is not relayed by the node in either mode. *(r21)* Custody that no
   pending submission spends and that does not cover a batch is split on like a per-transaction
   limit, and *(r22)* so is fee funding or collateral that does not cover it; a claim that alone
   does not fit is skipped to the next. *(r22)* Payout custody, for `Settle` and `Exit`, is
   collected from every page of the vault address, up to 100,000 outputs, and the builder's
   usefulness selection chooses from all of it within `max-vault-inputs`. A shard's turn in a pass is spent
   only by a successful submission, so an unpayable claim does not starve the next one. One
   vault's failure does not stop the others, and the committed claim index is walked once per
   pass.
4. Build and submit the transaction with the relayer's own fee wallet. Supplement payout
   lovelace when protocol parameters require it.
5. Poll until the transaction is included.

**What the relayer can and cannot do.** The relayer has liveness power only. A malicious relayer
can fail to pay. It cannot pay the wrong amount, pay the wrong recipient, or pay twice (I5-I7,
I19).

**Journal**
- The journal is durable and keyed by L1 transaction id, mapping each transaction to its ordered
  claim ids and shard.
- It is a cache, not a trust root. After a restart, committed claim status plus on-chain
  nullifiers decide what is still payable.
- If a claim's nullifier is already present on L1, the relayer treats it as paid by someone else
  and drops it. A third-party relayer can win that race.
- An L1 rollback of a payout removes the nullifier. The claim becomes payable again (D10).

**Third-party relaying.** The domain API serves exactly what a third party needs:
- the claim proof;
- the status proof;
- the anchor reference;
- the shard witnesses;
- the vault UTxO set.

The client SDK carries the same builder. Each node selects its own executor (D17).

### D10. Confirmation is authenticated by the shard thread, not by tracked custody (rewritten in r2)

**Why r1's custody gate is replaced.** r1 required at least one spent vault outpoint to be tracked
custody, a gate inherited from ADR-042. For a permissionless `Exit`, that gate is unsound:
- a payout from a fresh, not-yet-tracked deposit UTxO could be ignored forever (A-F2);
- same-block parent and child payouts can be applied in the wrong order (B-F5).

**What replaces it.** The `asset-vault-payout-v1` observer emits a `PayoutObservationV1` for a
phase-2-valid transaction only when the transaction **has an output carrying one of this vault's
shard thread tokens at the pinned shard script address**. The policy is one-shot and the tokens
never leave the shard script, so their presence proves that the shard validator, and therefore
the vault validator (V4), accepted this transaction.

**Which output names the paid claims (r15).** On a transaction authenticated by its shard
thread output, the observer reads the claim ids from the vault's `VaultContinuationV1` output
whenever one is present (`Settle`, `Exit`; a `BalanceExit` continuation holds an escape
nullifier instead, see below). Only when there is no vault
continuation, which is a `SweepExit` (D8d), does it read output 0's `SweepPaidV1(claimId)`, which
the script requires there for the very id it inserts into the shard. A `SweepPaidV1` on output 0
of any other transaction is ignored.

The observation carries:
- the L1 tx id;
- the ordered claim ids from the `VaultContinuationV1` datum, which V7 forces to be exact (for a
  `SweepExit`, the one claim id of output 0's `SweepPaidV1`);
- per payout output: recipient, quantity of the vault asset, and lovelace;
- the continuation outpoint and its value summary, which are **optional**: a valid one-input
  `SweepExit` leaves no continuation, so its observation has none (r16).

**Balance exits (r16).** A `BalanceExit` continuation lists one id, but it is an escape nullifier,
`blake2b-256("escape\0" ‖ VaultId ‖ holderId)`, not a `ClaimId`. The observer therefore emits a
separate balance-exit observation (tx id, escape nullifier, recipient, vault-asset quantity and
lovelace of output 0). The consumer records the escape nullifier as redeemed for that exit leaf;
it is never looked up as a claim and causes no `RESERVED → PAID` transition. The discriminator is
the vault redeemer: `BalanceExit` is only valid in exit mode, and its redeemer names the holder.
*(r18)* The observer reads only the redeemer's prefix: outer constructor 7, then a first field
`h` of 1–64 bytes. It emits a balance-exit observation only when `escapeNullifier(VaultId, h)`
equals the continuation's single id at output 1. This is because the validator reads fields by
position and ignores trailing ones, and because the observer cannot attribute a redeemer to its
input, since the block lacks the spent outputs. The nullifier binding makes either
misclassification need a blake2b collision. An authenticated transaction with no spend redeemer
gives no observation.

**Recipients are reported as the script rebuilds them (r18).** The vault script compares the
claim's recipient with bytes it rebuilds from the Plutus address. For a pointer address it writes
the three naturals in shortest form, and the ledger accepts padded naturals. The observer
therefore reports a pointer recipient in that rebuilt form (`CardanoAddresses.scriptRebuiltForm`),
so a padded-pointer payout of a canonical claim confirms instead of halting.

No tracked custody is needed.

**How the consumer applies it.** The consumer calls `PayoutConfirmation.apply(...)`, which keys
confirmations by `(GatewayDomain, L1 tx id, ClaimId)` and handles three cases:
- **The claim is `RESERVED`, and the script-enforced fields match** (claim id, recipient, exact
  asset quantity, lovelace ≥ `vaultLovelace`): the claim becomes `PAID`, and `paid(A)` increases.
  For the ADA vault, the vault debit is exact and the payout's lovelace may exceed the claim
  because a builder supplemented it (r7). `paid` grows by the claim amount, never by the output's
  lovelace.
- **The claim is already `PAID`** (a replay, or a re-payment after a rolled-back payout): no-op,
  recorded.
- **A thread-authenticated payout disagrees with a claim on a script-enforced field:**
  `PAID_MISMATCH`. The domain's status leaf moves to `HALTED`. For `Exit`, this can only happen
  through a validator or ledger bug. For `Settle`, it can also come from a colluding threshold or
  a common-mode bug in the member body check (D8, D9). That case can have burned a real claim's
  nullifier, so the incident procedure (D15) must resolve the affected claim by governance.

The consumer validates the whole observation before mutating anything. Fields the script does not
enforce, such as extra lovelace that a builder added, are never compared. A look-alike
transaction without the thread token is ignored and never halts (I2).

**Rollback of a confirmed payout** (A-F11). The L1 nullifier and payout disappear, but the ledger
still shows `PAID`. The claim leaf is immutable and still anchored, so anyone can pay it again.
The second confirmation is a no-op in the ledger, and L1 ends with exactly one payout. Until then,
reconciliation shows a surplus equal to the claim (D15).

**Custody tracking** is kept for reconciliation only. It is a set of vault outpoints, derived from
deposit, continuation and top-up observations.

### D11. Fees, min-ADA and operational ADA (rewritten in r2)

In r1, an operational-ADA allowance could be drained by many small token withdrawals, and the
destination of the allowance was not enforced (A-F4, B-F2). r2 makes each withdrawer fund their
own min-ADA:

- **Fees and collateral** always come from the relayer's own inputs.
- **Account-bound min-ADA credit.** In a native-token vault, the lovelace of a creditable deposit
  becomes `minAdaCredit(account, VaultId)`. It is a lovelace liability of that vault and is not a
  spendable payment balance:
  - it cannot be transferred;
  - it can be spent only as `vaultLovelace` on the account's own claims from that vault;
  - the account can withdraw it on its own as a lovelace claim from that vault, if the amount is
    at least `minAdaPayout`.
- **`vaultLovelace` on a token claim.** It is fixed at reservation, at most
  `min(minAdaCredit, profile.payoutLovelaceCap)`, and debited from the credit in the same
  transition. V5 and V6 then bind it exactly to the payout output.
- **When the credit is short.** If the account's credit is below the min-UTxO of the payout
  output, the claim still reserves. Whoever relays it must add the missing lovelace from their
  own inputs. The user can self-relay. The claim stays payable and is never stranded. *(r19)* The
  co-signed executor adds at most `max-supplement-per-payout` (default 0) per payout, so many
  unfunded token withdrawals cannot drain the operator's fee wallet; a claim that needs more goes
  to `Exit`. *(r20)* The ledger does not even queue a token claim whose `vaultLovelace` is below
  `settlement.min-queued-vault-lovelace`, a genesis setting, because protocol parameters are not
  consensus state; the default covers any single-asset payout at today's 4,310 lovelace per byte.
- **Operational floor.** Each vault keeps an operator-funded `continuationFloor` so that a
  continuation output always exists. That covers withdrawing the last liability from the last
  UTxO (B-F9). The floor is operator-owned operational ADA. It is never a user liability, and it
  can leave only through `SWEEP_OPERATIONAL` (D8d).
  - `FloorTopUpV1` outputs add to the floor. Anyone may author one; that donates lovelace and
    creates no credit.
- **ADA vault.** Customer ADA is the payout. Claims below `minAdaPayout` are rejected at
  reservation. The floor is kept separate in the accounting.
- **No cross-asset charges.** No fee or charge is ever taken from another asset. v1 has no
  relayer bounty (Q10).

**Q1 and Q2, decided in r4** (§13). Treating incidental lovelace as an account-bound min-ADA credit
departs from r1's "operational ADA" lean. #109's wording "incidental ADA must not create credits"
is read as "must not create spendable payment balance". The maintainer confirmed that reading
in r4.

### D12. Optional accounting is a deterministic library, not a state machine

`AssetAccounts` lives in the contracts module. Its single-leaf layout was revised in r10 to match
D8g §5, and M1 implements exactly this layout:
- **One leaf per `(holderId, VaultId)`.** It is exactly `ExitLeafV1(holderKeyHash, VaultId,
  amount, vaultLovelace)` at `prefix ‖ "x/" ‖ VaultId ‖ holderId`.
  - `amount` is the spendable balance, plus any app-defined `locked` compartment, which the
    consumer folds in when it writes the leaf. The leaf stores `amount`; the script never sums
    anything.
  - `vaultLovelace` is the min-ADA credit.
  - For `asset-payments`, `holderId` is the `AccountId`.
  - `reserved` value is never in a leaf. It lives in claims and in the per-vault counters.
- **Per-vault counters** at `prefix ‖ "c/" ‖ VaultId`: eight u128 values, `credited`, `paid`,
  `available` and `reserved` for the vault asset and for lovelace;
- these primitives:
  - `credit(admission)`;
  - `transfer`;
  - `reserve(claim)`;
  - `consumeReserved(confirmation)`;
  - `release(claim)`, which is not usable in v1 (D7);
- checked arithmetic;
- an invariant check;
- a key layout under the consumer's own namespace.

Rules the library enforces:
- `credit` requires a `DepositAdmission` credit instruction;
- `transfer` preserves the total of every asset;
- no primitive increases total liabilities except a deposit credit (I3).

**Why a library and not a state machine.** As a library, business state and balances commit in
one machine's `apply()`, which is atomic by construction. A separate accounting machine would need
an ADR-031.1 cascade for every action, and its kernel would expose debit and credit commands to
other machines.

**Later.** A `TransitionKernel` wrapper can follow when a second consumer needs cross-machine
composition.

### D13. Cardano wallet authorization library (rewritten in r2)

**1. COSE acceptance profile** (a byte-exact profile; B-F13, A-F8)

**Input.** The input is the received `COSE_Sign1` and `COSE_Key` bytes.

**Parsing.**
- Bounded: at most 16 KiB total and depth 8.
- Definite lengths only.
- No duplicate map keys.
- An optional leading tag 18 is accepted. No other tag is accepted.

**`COSE_Sign1` protected header.** This is a byte string holding a map, and it must contain:
- `alg = -8`;
- `"address"`, a byte string;
- no `crit` (label 2);
- no label outside `{1, 4, "address"}`.

**Unprotected header.**
- `hashed` may be absent (an interoperability exception to CIP-0008) or `false`.
- `hashed = true` is rejected (Q5).
- Other unprotected labels are ignored. They are not signed.

**Payload.**
- It must be attached, so a nil payload is rejected.
- It must equal the exact canonical bytes of an `IntentEnvelopeV1`.

**Signature.** The signature is verified over
`Sig_structure = ["Signature1", <received protected bytes>, h'', payload]`:
- it is encoded canonically;
- `external_aad` is fixed to empty by the verifier;
- the protected bytes are **never** re-encoded.

**`COSE_Key`.**
- `kty = 1`, `alg = -8`, `crv = 6`, and a 32-byte `x`.
- `kid` is ignored. It adds no security, and requiring equality would reject real wallets.

**Ed25519 rules.** Ed25519 verification uses the framework's existing member-signature verifier.
M2 records that verifier's exact acceptance rules: non-canonical `S`, non-canonical point
encodings, and small-order points. The CCL and non-JVM oracles must agree on the cryptographic
step, and a corpus records any case where they disagree. Application policy is tested
separately (V3).

*(Revision note, 2026-12-03.)* `WalletEd25519` (and `RoleWorkflowEd25519`) now verify with one
pinned verifier, CCL's `BouncyCastleEd25519Verifier`, instead of the earlier two-verifier profile.
The acceptance is unchanged under CCL's default configuration: a differential test against the earlier profile, over the RFC 8032,
Wycheproof, ed25519-speccheck and libsodium-verdict vectors and a seeded random and mutated corpus,
finds no input on which they disagree.

**2. Credential binding and accounts** (B-F12)

**Deriving the signer's credential from the protected `address`.**
- **Base, enterprise and pointer addresses:** the payment credential must be a key hash, and the
  credential kind is `PAYMENT_KEY`. A base address with a key payment part and a **script** stake
  part is accepted as `PAYMENT_KEY`.
- **Reward addresses:** the stake credential must be a key hash, and the kind is `STAKE_KEY`.
- **Rejected:** script payment credentials and Byron addresses.

**Binding the signature to the account.**
- The verifier requires `blake2b-224(x) == keyHash`.
- It requires the address network id to equal the domain's address network id. The network
  magic and the genesis id are checked separately through the envelope. Several test networks
  share network id 0.
- The derived `(kind, keyHash)` must equal the **registered owner credential** of the account
  named in the envelope. A valid signature by account A over an envelope naming account B fails.
- **Exception for `ROTATE_OWNER` (R3-F8).** It carries **two** COSE signatures over the same
  envelope. One must verify against the current owner credential and the other against the new
  credential named in the body (D14a).
- `AccountId` is stable: `blake2b-224("acct\0" ‖ initial credential kind ‖ keyHash)`, fixed at
  `REGISTER_ACCOUNT`. The current owner credential is stored separately, which allows rotation
  (D14a).
- **Display form.** An `AccountId` is not a Cardano address and cannot be paid on L1. Clients
  show it as BIP-173 bech32 over its 28 bytes, with HRP `acct` when the intent domain's address
  network id is 1 and `acct_test` otherwise, and refuse an id with the other network's HRP. The
  wire format, state keys and APIs keep the raw bytes or hex, and clients still accept hex. The
  owner credential is shown as its L1 bech32: a payment key as an enterprise address (CIP-19
  type 6), a stake key as a reward address.

**3. Intent envelope and replay** (A-F7, B-F14)

**`IntentEnvelopeV1` binds all of the following:**
- the tag `yano-intent-v1`;
- the network magic and address network id;
- the chain id, genesis id and application id;
- the action type and `AccountId`;
- the **authorizer**: `OWNER`, or `SESSION(grantId)`;
- a 16-byte random nonce;
- `notAfter`;
- the canonical action body.

Every executed field must come from the verified envelope.

**Replay protection**
- Replay protection is **single-use** and follows the topic registry's pattern. `IntentId` is
  written under `used/<IntentId>` and retained until `notAfter`. *(superseded by ADR-071 M5: the marker is the
  intents' replay-window marker `rw/intents/m/<IntentId>`, swept once a block's time is past its bucket's latest
  `notAfter`; the window's span is `maxIntentTtl`)*
- `notAfter` must be no later than block time plus `maxIntentTtl`.
- There is no shared counter, so a session cannot lock out the owner, and parallel devices do
  not collide.

**Clock**
- Expiry is checked against `AppBlock.timestamp`: the intent is valid while
  `timestamp ≤ notAfter`.
- `maxIntentTtl` must exceed `maxForwardSkewMs` (`AppChainEngine.java:1269`).

**Receipts and deduplication** are keyed by `IntentId`, never by message bytes. The message bytes
include unsigned COSE parts.

**4. Session grants**

**Registration.** An owner-signed `AUTHORIZE_SESSION` registers a grant.
- `grantId` is the `IntentId` of that authorizing intent. It is unique because intents are
  single-use, so re-granting identical permissions still yields a new id (r7).
- A session-signed intent must name a `grantId` whose grant is registered, not revoked and not
  expired, and its session key must verify the signature (I10).

The grant holds:
- an Ed25519 session key;
- allowed actions. By default, withdrawal and further delegation are excluded;
- an asset allowlist;
- a per-payment limit and a cumulative limit per asset;
- an optional recipient allowlist;
- `notAfter`.

**Using a session.** A session-signed intent names `SESSION(grantId)` and carries a plain Ed25519
signature by the session key over the envelope bytes.

**Revocation.**
- `REVOKE_SESSION(grantId)` takes effect when it is finalized.
- An intent processed after the revocation in the same block fails.
- Granting the same key again creates a new `grantId`, so intents signed under the old grant
  stay invalid.

**Limits.** Cumulative usage is read and written through the staged writer (read-your-writes
within the block). Two payments of 6 against a limit of 10 in one block therefore fail the second
time. Nonce use, usage, balances and the receipt commit atomically.

**Key storage.** The client keeps session keys as non-extractable WebCrypto keys where it can.
After a compromise, losses are limited by the grant's limits and stop when the grant is revoked.

**Alternatives considered:**
- **Reusing topic-registry delegations.** Rejected for v1: their scope is a namespace, they have
  no amount limits, and their issuer is a policy writer rather than a wallet credential. The
  grant record is shaped so that it could later become a topic delegation profile.
- **Using CCL's verifier as the verifier of record.** Rejected: it accepts no expected account,
  domain, nonce or expiry. It remains a cryptographic oracle in tests.

**Ingress of user intents.** An application gateway submits the intent as the body of a
member-signed message through the existing `SUBMIT` route. The gateway can censor or delay. It
cannot alter the intent (Q6).

### D14. The #109 payment ledger: `asset-payments`

**State.** The ledger keeps all of the following in the authenticated root:
- chain domain;
- asset registry;
- accounts and their owner credentials;
- session grants;
- used intents;
- balances and min-ADA credits (D12);
- deposit records (D6);
- claims and claim leaves (D7);
- the domain status leaf (D8a);
- the custody set and the operational floor accounts (D10, D11);
- per-asset counters;
- receipts *(superseded in r28: receipts are outcome records under per-block outcome roots, below)*.

**Asset registry.** Each entry holds `AssetId`, `VaultId`, script hash, display metadata,
status, `activeFromSlot` and `addedAtHeight`.

| Status | Meaning |
|---|---|
| `ACTIVE` | Normal operation. |
| `DEPOSITS_PAUSED` | Deposits are not credited. |
| `TRANSFERS_PAUSED` | Transfers are refused. |
| `WIND_DOWN` | Withdrawals only. |
| `RETIRED` | Requires zero liabilities, zero unresolved deposits and zero unpaid claims. The operator floor UTxO stays (D8d). |

Registry changes:
- Genesis supplies the initial set.
- Later changes are governed commands, submitted identically by a threshold of members, the same
  pattern as governed membership. Vault additions follow D5.
- `AssetId` and the `VaultId` binding are immutable once created. A vault is replaced only by
  migration (D8d).

**Commands.** All are user-signed unless noted.

| Command | Effect |
|---|---|
| `REGISTER_ACCOUNT` | Proves the credential with CIP-8 and creates the account. Idempotent. |
| `AUTHORIZE_SESSION` / `REVOKE_SESSION` | Owner only. See D13. |
| `ROTATE_OWNER` | See D14a. |
| `TRANSFER` | One asset. Checks D13 authorization, asset status, a positive amount, sufficient available balance and optional enterprise rules. Debits and credits atomically. |
| `REQUEST_WITHDRAWAL` | Owner only by default. One asset, one exact recipient. Checks feasibility (D7), reserves, creates the claim and leaf, and emits the effect. |
| deposit credit | Not a command. Only a finalized deposit observation credits (D6). |
| payout confirmation | Not a command. Only a thread-authenticated payout observation confirms (D10). |
| `ASSET_*`, `PAUSE` / `RESUME`, governed claims | Threshold-governed. |

There is no administrative mint, no balance override and no withdrawal bypass (I3).

**Enterprise rules.** Merchant allowlists and per-account spending limits are deterministic
machine configuration. They can only forbid. Integration with the ADR-031.3 policy plane is
follow-up work, because it requires the machine to expose a `TransitionKernel`.

**Receipts (revised in r5, R3-F8).**
- Only an **authenticated, not-yet-used** intent writes anything. It writes both of these:
  - `used/<IntentId>` *(ADR-071 M5: the replay-window marker `rw/intents/m/<IntentId>`)*;
  - `receipt/<IntentId>` once, whether its outcome is `ACCEPTED` or a business `REJECTED`. *(superseded
    in r28: the receipt is an outcome record, not a state write)*
- An intent that is unauthenticated, expired or replayed writes nothing. It is dropped at
  `validate` or skipped in `apply`, so a receipt can never be overwritten or pre-poisoned.
- `used/` entries are pruned deterministically once `notAfter + maxForwardSkewMs` has passed. The
  pruning is bounded per block. *(superseded in r28: the bound is `max(64, 2 × the block's total message
  count)`, below)*
- Receipts are kept. Each tenfold growth adds less than one MPF level, since a level is 16-way,
  and that depth feeds the `Exit` budget (Q15). *(superseded in r28: receipts leave the state)*

A receipt holds
`ReceiptV1(IntentId, AccountId, action, AssetId, amount, outcome, height)`. *(superseded in r28 by the
outcome-proof contract below)* A typed **state** proof of that key against a finalized root proves both the
outcome and the balance effect. A message-inclusion proof would not: it proves inclusion, not the outcome
(B-F17; `MessageProofVerifier.java:38-83`).

*(r28)* **Receipts are outcomes, not state.** This supersedes the lines marked *(superseded in r28)* above.
- **What changes.** The ledger emits each `ReceiptV1` (`PaymentsRecords.java:418`) as an outcome record (§7
  framework addition 15), keyed by its `IntentId`, once the intent's writes are final. That covers an accepted
  intent, and in standalone also a business `REJECTED`. The ledger no longer writes `ap/receipt/<IntentId>`.
- **What stays in state.** The `intent-claim/<IntentId>` link. Deposit records and withdrawal claims stay in
  state and are not pruned in this revision; a pruning option with an index can come later.
- **The outcome-proof contract.** A receipt's proof is:
  - the record;
  - its Merkle path to the block's outcome root;
  - a state proof of `~ox/root/<height>` under a chosen root, normally the latest L1-anchored one.

  The verifier takes the expected source and the expected intent id as inputs, checks them against the
  authenticated record, and binds the height and ordinal to the proof. The client shows the outcome from the
  verified `ReceiptV1` body, after checking that its inner intent id is the one requested. A saved proof
  verifies against its own anchor; binding it to another root needs a fresh outer state proof. This replaces
  the typed state proof of `receipt/<IntentId>`.
- **Lookups.** The route is `GET /app-chain/chains/{chainId}/outcomes/{source}/{lookupKeyHex}/proof`, with
  `rootHeight=<h>` or `anchored=true` choosing the state root (the latest committed one by default), and
  `recordHeight` with `ordinal` for a saved receipt. The node classifies every answer; the route only maps it.
  - A lookup by intent id alone that finds no index row is `NOT_INDEXED`. That is not an authenticated absence.
  - `PRUNED` applies only to a request that carries a height and an ordinal (from a saved receipt) whose rows
    retention has removed.
  - `PRUNED` needs an in-range ordinal whose leaf the requested root still holds.
  - A requested root whose state proofs this node pruned, before or during the read, is `STATE_PRUNED`.
  - A leaf whose rows are missing although retention has not pruned them is an integrity error.
- **Replay protection rests on the single-use marker alone.** A marker is deleted only in a block whose
  timestamp is past the intent's `notAfterMs` plus the forward skew. Block timestamps never decrease, so every
  later block refuses the intent as expired.
- **Admission.** Admission refuses an intent whose `notAfterMs` is before the committed tip's timestamp. It
  reads `notAfterMs` from the envelope that `authorize(..., false)` returns, after its signature check. The TTL
  cap stays in `apply`.
  - That `authorize` also reads account and grant state. So a composite's workflow admission context carries the
    component's namespaced committed reader as well as the tip timestamp (`CompositeStateMachine.java:348-363`,
    `EventBindingWorkflow.java:171-183`, §7 framework addition 16).
- **The marker sweep.** The per-block budget is `max(64, 2 × the block's total message count)`.
  - The count is read from the full `AppBlock`. A composite component's routed view keeps the full block
    (`AppBlockExecutionContext.java:139-167`), even though it excludes payment ingress. So the budget covers
    markers that workflows create, and the component's sweep, which runs before the workflow, still has enough.
  - The queue is FIFO by insertion and stops at its first unexpired entry. A marker written at block time `t`
    becomes removable no later than `t + maxIntentTtlMs + maxForwardSkewMs`.
  - With this budget each block can remove at least twice the markers it writes, so at the supported rate the
    expired backlog does not grow, and state holds about the markers written in the last
    `maxIntentTtlMs + maxForwardSkewMs`, plus one block's worth. A burst above the budget only delays removals.
  - Issuer markers follow the same rule.
  - This bounds state size only. A slower sweep keeps markers longer, which never weakens replay safety.
- **Retention.** `receipts.retention` (genesis, always in the settings digest) is `forever` (the default) or a
  whole number of days, at least 365.
  - It is a genesis constant.
  - The framework prunes outcome leaves and their side rows whose block time plus the retention has passed, at
    most 64 leaves per block.
  - Under `forever` there is no expiry queue and no pruning.
  - Exit mode does not pause pruning: no exit reads receipts, and framework addition 10 keeps every proof from the
    frozen height on.
- **Migrations, with their fixtures:**
  - the domain API route `receipts/{intentId}` is the only entry point for receipts. It resolves through the
    node's outcome index and returns the record with its proof, by default under the latest L1-anchored root with
    the anchor reference, and under the committed root, labelled "committed, not anchored", when the chain has no
    anchor or the receipt is newer. The ledger's machine query `asset-payments/receipt` (`PaymentsViewQueries`
    l.89-93) is retired without a shim: a state-machine query cannot reach the side store. Its place in the view
    queries is taken by `asset-payments/intent-used`, the single-use marker;
  - the payments client: `explorer.ts:655` (`receiptKeyHex`, removed) and `:817-841` (`receiptOutcome`), with
    "Verify receipt" and a new "Save proof";
  - `gw receipt` (`GatewayDevnet.java:4360`);
  - `BundleSmoke.java:149`, which captures the emitted receipt and asserts there are no legacy leaves.
- **Exits.** No exit path or exit tool reads receipts.

### D14a. Owner rotation (new in r2)

`ROTATE_OWNER(newCredential)` must be signed twice:
- by the current owner, through CIP-8;
- by the new credential, through CIP-8 over the same envelope.

The rotation:
- replaces the stored owner credential while `AccountId` stays the same, and rewrites
  `holderKeyHash` in every one of the account's exit leaves, one per vault;
- revokes every session grant on the account.

After the rotation, only intents from the new owner are valid.

v1 has no recovery after the owner key is lost. That is a stated scope reduction.

### D15. Reconciliation (rewritten in r2)

**Consensus counters**

Per `VaultId` V, with asset A:

| Unit | Counters |
|---|---|
| A | `credited`, `paid` (u128); `available`, `reserved` (sums); `unattributed` |
| Lovelace | `minAdaCredit`; reserved `vaultLovelace`; `floor`; `unattributedLovelace` |

**Consensus invariant (I4).** At every finalized height, for each unit:

`credited − paid = available + reserved`

For lovelace in a token vault, the deposit-lovelace credits and the paid `vaultLovelace` take the
places of `credited` and `paid`.

**L1 reconciliation (local, not consensus)**

1. Scan **every** UTxO at each vault address, not only tracked ones, at a named L1 point (slot,
   block hash).
2. Take the finalized app height whose observations cover that point.
3. For each unit, check:

   `L1(V,u) = available + reserved + unattributed + floor + depositsInFlight − payoutsInFlight`

   - `depositsInFlight` is outputs observed on L1 but not yet finalized. They are already on L1
     and not yet counted.
   - `payoutsInFlight` is payouts L1 has seen whose confirmation is not yet finalized. They have
     left L1 and are still counted.
   - Units are never mixed. A surplus in one unit never offsets a deficit in another.

**Incidents**

An unexplained discrepancy:
- raises an alert;
- obliges members, under the runbook, to submit a governed `PAUSE` of the domain, as #109
  requires;
- through D8a, stops further claims from maturing into payability on L1.

Already-matured claims stay payable until the next anchor. A deterministic `PAID_MISMATCH` (D10)
sets `HALTED` with no human step.

No code path "fixes" a discrepancy by writing balances.

### D15a. Observability and diagnostics (new in r2; A-F13)

**Metrics (domain API and the metrics contribution), per vault and unit:**
- reserves against liabilities;
- in-flight deposits and payouts;
- oldest `RESERVED` claim;
- claims that are matured but unpaid;
- anchor age;
- observer lag;
- journal state;
- relayer failures by reason;
- unattributed totals.

**Doctor (the `BridgeDoctor` role, generalized).** It checks:
- anchor identity pinning and mode;
- the proof-retention floor;
- shard bootstrap;
- handoff safety (D8b);
- stability depth against the profile minimum;
- relayer wallet funding;
- trust label display.

### D15b. Deep L1 rollback (new in r2; A-F11)

**Scope.** A rollback deeper than the configured stability depth is outside the threat model
(§3). The steps below are an incident procedure, not a guarantee. If such a rollback reverts an
`EnterExitMode`, L1 shows `NORMAL` while the ledger is frozen. Recovery is then a governed
restart from canonical L1, which is an M6 drill.

**Below a credited deposit.**
1. The journal quarantines the node.
2. The members' runbook submits `PAUSE`.
3. If the deposit is gone from the canonical chain, a governed correcting transition debits the
   credited account. If the account's balance is short, the shortfall is recorded as a deficit
   against the operator.

**Below a confirmed payout.** See D10. No ledger change is needed, and the claim can be paid
again.

Both cases are drills in M6.

### D16. The EUTxO bridge adopts shared helpers incrementally, byte for byte

**What moves.** Only the protocol-neutral classes listed in §1.2 move to
`asset-gateway-cardano-support`, and the bridge then depends on them.

**Golden gates.** Each move is gated by golden tests showing no change to:
- observer claim bytes;
- `consensusIdentity` bytes;
- ledger state roots over the existing E2E fixtures;
- compiled script hashes.

No bridge validator changes.

**What stays.** EUTxO claims, datums, the ledger and the lovelace-only profile stay where they
are.

**What the bridge does not prove.** The bridge adopts helpers. It does not consume the deposit,
claim or confirmation contract, so it does not count as a second consumer of that contract
(D17a does).

**Classes nobody constructs.** The bridge owner decides, in a separate PR, whether to keep or
delete the unconstructed classes listed in §1.2.

### D17. Replaceable providers and conformance

| #110 role | Mechanism | How it is replaced | Consensus-relevant? |
|---|---|---|---|
| L1 observation | `l1-observer` type | A custom provider that emits `AssetDepositClaimV1` / `PayoutObservationV1` | Yes, pinned |
| Vault/deposit protocol | profile id, datum tags, script hashes | A new profile version | Yes |
| Settlement executor | `effect-executor` scheme | Any executor or external relayer | No |
| L1 tx construction | builder in the support library or SDK | Any builder, because the script checks the transaction | No |
| Signing provider | none for custody. Anchor co-signing keeps `signer-provider` | Existing SPI | No |
| Settlement journal | journal interface | Any durable implementation | No |
| Action authorization | `cardano-wallet-auth` inside the machine | Another library inside another machine | Yes |
| Accounting | `AssetAccounts` | Custom state, or none | Yes |

**Pinning.** Consensus-relevant choices are pinned at genesis or changed by governed activation.
Startup fails closed on any mismatch, and nothing falls back to a weaker profile.

**Conformance kit** (M5). It runs:
- vectors;
- observer replay;
- adversarial fixtures;
- the validator negative suite;
- an executor crash, contention and race script.

**Substitution tests** in M5 cover two cases:
- a compatible substituted executor passes;
- an incompatible configuration fails closed. Examples: a mismatched observer identity, or a
  missing anchor pin.

### D17a. The second consumer is named now: `asset-escrow` (new in r2; A-F13, B-F17)

`asset-escrow` is a minimal state machine with no accounts:
- A deposit's datum names an `escrowId`, a recipient and an arbiter Ed25519 key.
- Admission creates `escrow/<escrowId>` holding the deposit's value.
- A `RELEASE` signed by the arbiter emits a claim to the recipient.
- A `REFUND` signed by the arbiter after a deadline emits a claim to the depositor-named refund
  address.

It does not use `AssetAccounts` or the wallet-auth library. The M1 contract freeze is reviewed
against both `asset-payments` and `asset-escrow`.

### D18. Trust labels are data

The profile descriptor carries the machine-readable trust label
`FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`.

These surfaces display it:
- the capability catalog;
- the `appchain` CLI;
- the domain API `info` route;
- the reference client.

The wording follows ADR app-layer/utxo/001 l.350-352: the threshold can censor withdrawals, and
can authorize an invalid root. The surfaces also state:
- the exit delay, in L1 time;
- the escape-hatch timeouts.
- what happens if the threshold's keys are lost.
- *(r28)* the data-availability mode and what it guarantees without operators (D8g §7, §9), with the
  "no independent store declared" and "local files only (demo)" texts where they apply.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I1 | A deposit credit happens only for a finalized deposit observation whose `DepositId` was never processed. Total liabilities never increase otherwise. Re-delivery, rescan and restart are no-ops. *(r2: worded around liabilities; a transfer recipient's balance may increase.)* | D5, D6 |
| I2 | Invalid or unauthenticated L1 content never makes an observer or `apply()` throw, halt or credit. Valid deposits are credited. Only a thread-authenticated mismatch halts. *(r2 rewording.)* | D5, D6, D10 |
| I3 | Total liabilities of a unit change only by a deposit credit (+), a payout confirmation (−), or a governed claim (−, explicit). `TRANSFER` preserves per-asset totals. No mint, no override, no cross-asset effect. | D8d, D12, D14 |
| I4 | For each vault and unit, at every finalized height: `credited − paid = available + reserved`. Amounts are non-negative, and arithmetic is checked (u64 for balances, u128 for lifetime counters). | D3, D12, D15 |
| I5 | `Exit` pays a claim only if all of these hold: its exact leaf (V2: key and value computed by the script) is under the pinned anchor's root; the claim is older than `exitDelayMs` in L1 time; and the status leaf is `ACTIVE` (V3). Two exceptions: exit mode (D8g §4), and a user claim past its maximum age (V3). In that second case the status leaf is still proved, but its status is ignored. `Settle` pays only with a threshold of the current anchor datum's members (V9), each of whom checked the claim against its own state (D9). | D8, D8a, D8b, D9 |
| I6 | Each `ClaimId` is paid at most once: the nullifier insert happens in the same transaction. | D8, D8c |
| I7 | A payout cannot move another asset, or another `VaultId`'s UTxOs or shards. The value equation V6 holds exactly. Lovelace leaves the vault only as the claims' `vaultLovelace`. | D8, D11 |
| I8 | Reserved funds are never released while the claim may be redeemable. v1 has no release. | D7 |
| I9 | Rotation of membership or the anchor never makes a reserved claim permanently unpayable, and never adds a spend path that bypasses I5-I7. Handoffs follow D8b. | D8b |
| I10 | A user intent takes effect only if its signature verifies under D13's profile, the signer's credential equals the named account's owner credential, or the intent is session-signed under a registered, unrevoked and unexpired `grantId` whose limits it respects, and the envelope binds every executed field. Replay across network, chain, application, action, account, authorizer or time fails. | D13 |
| I11 | A session never exceeds its limits, allowlists or expiry, including within one block. It never acts after its grant is revoked or replaced, and never withdraws or delegates unless explicitly granted. | D13 |
| I12 | Effect results, operator commands, the executor and the domain API never change deposit or claim status. | D7, D9, D10 |
| I13 | Identical genesis and observed L1 produce identical state roots on every member. Nothing consensus-relevant depends on local configuration. | D1, D5, D8b, D17 |
| I14 | A chain that does not select gateway contributions behaves exactly as today. EUTxO bridge bytes and script hashes are unchanged. | D1, D16 |
| I15 | Fees and collateral never come from a vault. Operational floor, min-ADA credits and customer ADA are separate accounts. | D11 |
| I16 | *(new)* Outputs created by `Settle` or `Exit` are never deposit-shaped, and only deposit-shaped outputs are ever credited. | D5, D8 (V7) |
| I17 | *(new; r9)* The ordered nullifier inserts of a vault-spending transaction equal its ordered paid claim ids, within one shard of that vault. For `BalanceExit`, the list is exactly the one script-derived escape id. | D8c, D8g |
| I18 | *(new)* A payout confirmation is accepted only from a transaction carrying the vault's shard thread token. A confirmation of an already-`PAID` claim is a no-op. | D10 |
| I19 | *(new)* Every reserved claim is payable by someone: the recipient is valid (for a pointer address, canonical and within the Conway limits, r16), ADA claims meet the minimum, and token payouts can be supplemented. | D7, D11 |
| I20 | *(new in r3)* Both redeemers share one nullifier set and one `ClaimId`, and the output-shape rules V5-V8 apply to both. A claim is paid at most once, whichever path pays it. | D8, D8c |
| I21 | *(r3; reworded in r6)* Every vault in v1 accepts both `Settle` and `Exit`. No node-local setting can disable `Exit`. | D8, D8e |
| I22 | *(r3; r7)* Governed claims are payable only through `Exit`, only in `NORMAL`, and never in exit mode. | D8d, D8g |
| I23 | *(r5; r7)* `Settle` and `Exit` spend only accepted UTxOs (V10). `Accept` and `Refund` compute `DepositId` from the spent outpoint. A credited deposit can never be refunded, and an uncredited one can never be accepted. One action applies to every vault input of a transaction: each carries the lead's redeemer or the `Follow` marker (V13, r15). | D8f |
| I24 | *(r5; r7)* Every request token that trigger (b) can reference gets exactly one record (R1–R3), even while `PAUSED`. Exit mode is triggered only by a stale anchor, a request unprocessed past its deadline, or a pause longer than `maxPauseMs`. | D8g |
| I25 | *(r5; rewritten in r7)* Exit leaves partition all non-claim value of an escape-hatch consumer. At the exit L1 point, per vault and unit, custody covers: the exit leaves and frozen `RESERVED` claims, each net of nullifiers already on L1, with each credited but unaccepted deposit UTxO counted once, as backing. The remainder is surplus. Uncredited deposits are refunded from their own UTxO. Each exit leaf is redeemed at most once. | D8f, D8g |
| I26 | *(new in r5)* `Settle` pays only claims reserved at or below the referenced anchor's height (V12). | D8g |
| I27 | *(new in r7)* Every proved claim, exit and deposit leaf is bound to its vault (its `VaultId` equals the pinned value). Every proved key, including the domain status leaf's, is computed by the script from a pinned prefix. | D8 |
| I28 | *(new in r7)* No co-signing member signs a body whose inputs, redeemers or datums it has not resolved and checked. That includes the owner. | D8h |
| I29 | *(new in r7)* v1 has exactly one vault per `AssetId`. | D5 |
| I30 | *(new in r7)* In exit mode, a reserved user claim or an exit leaf is payable regardless of the frozen status leaf. Governed claims never are. | D8g |
| I31 | *(new in r15)* Every absent key has an absence proof, and no present key has one: a conflicting leaf's suffix differs from the key's own and never reads as a branch, and a conflicting branch's prefix leaves the key's path. | §7 item 9 |
| I32 | *(new in r15)* A sweep spends only its named, non-accepted outpoint and pays its recipient exactly that outpoint's native assets and at least its lovelace, marked with `SweepPaidV1(claimId)`. Accepted custody is judged by one rule everywhere: a clean continuation, or a lovelace-only top-up. `Consolidate` runs only in exit mode. | D8d, D8f, D8g |
| I33 | *(new in r15)* A forced-inbox burn refunds each requester at least the summed lovelace of their burned requests, in a transaction with no other script input. | D8g |

## 7. Compatibility

**New formats.** All are versioned with explicit tags:
- `AssetId`, `AssetValue`, `GatewayDomain`, `VaultId`, `DepositId`, `ClaimId`, `IntentId`;
- `AssetDepositClaimV1`, `PayoutObservationV1`, `SettlementIntentV1`, `ClaimLeafV1`,
  `DomainStatusV1`;
- `DepositDatumV1`, `VaultContinuationV1`, `FloorTopUpV1`, `MigrationInV1` (M4b);
- `ExitLeafV1`, `ForcedWithdrawalV1`, `ExitModeV1`, anchor datum v2;
- the claims of the four new observers (D8h §3);
- `IntentEnvelopeV1`, session grants, `ReceiptV1` (*(r28)* now an outcome body);
- *(r28)* `state-change-set-v1`, `state-checkpoint-v1`, `state-checkpoint-part-v1`, the publication pointer
  (metadata label 7015) and anchor sign request v2, in `framework/publication`;
- *(r28)* `OutcomeRecordV1` and `OutcomeRootV1`.

Their CDDL lives beside the contracts. A change needs a new version, plus either a governed
activation height or a new profile id.

**Existing formats.** None change. The EUTxO bridge, `balances` and `cardano.payment` keep their
bytes and behaviour (I14).

*(r28)* Three framework-level formats change:
- anchor sign request v1 is replaced by v2 (D8g §7);
- the snapshot manifest's `ledgerFormat` goes from 3 to 4 (the `app_outcomes` column family);
- every `asset-payments` genesis settings digest changes, because `data-availability.mode`,
  `checkpoint-interval-blocks` and `receipts.retention` always enter it.

The implementing PR regenerates the affected fixtures and goldens.

**Framework additions.** Each needs its own review and API-level decision:
1. `MpfAnchorLib` additionally returns the anchored height, member keys and threshold. This is additive, in an on-chain
   library.
2. A proof-retention floor at the latest L1-stable anchor height (D8b).
3. Pinned anchor identity for followers, instead of adopting it from the first sign request
   (D8b).
4. Governed-membership activation gated on an L1-stable anchor handoff (D8b, Q14).
   **Decision (r16, framework re-review).** The framework implements the gate as a new
   contribution kind, `membership-handoff-gate`, at the CONSENSUS tier, and commits the selected
   gate id in the consensus profile through the setting `membership.anchor-handoff-gate: <id>`
   (encoded as flag `0x10`, a length byte and the id). This is the one new contribution kind; D1's
   rejection of a new kind concerns the gateway itself. The rules:
   - every member must run the same gate (the profile commitment makes a different gate a
     different consensus identity);
   - a gate is total: it returns false, and never throws, on any input;
   - the gate binds the L1 fact (the L1-stable anchor handoff) to the specific pending membership
     change, not to any change;
   - a pending change that never becomes gated is cancelled by governance, operation 3.
5. `anchor.ak` v2: `updatedAtMs == upperBound` with a bounded window, and pure heartbeats at
   equal height. `ScriptAnchorService` sends heartbeats, and `verifyAdvance` checks them (D8g §1).
6. `ScriptAnchorService.verifyAdvance` rejects any script input other than the anchor, and any
   mint, certificate or withdrawal (D8h).
7. Observer profiles versioned by height, with a journal profile transition, so vaults can be
   added after genesis and `MIGRATE` targets activated (D5, D8d). Until it lands, the vault set
   is fixed at genesis and `MIGRATE` is unavailable.
8. A **backward** clock bound on block timestamps. Voters reject a fresh proposal whose timestamp
   is earlier than `now − maxBackwardSkewMs`. Without it, a proposer on an idle chain could
   backdate `reservedAtMs` and shorten the exit delay and the brake (r7).
9. A public `MpfOnChainVerifier.verifyAbsence`, lifted from `MpfPairOnChainVerifier`'s private
   helper. It is needed for `Refund` and trigger (b). **(r15)** It accepts three terminals, which
   cover every absent key: an empty slot, a conflicting leaf, and a branch whose compressed
   prefix leaves the key's path. A conflicting leaf's authenticated suffix must differ from the
   key's own suffix at that depth, and an odd leaf suffix must have a raw byte above 15, so that a
   real branch on the key's path can never pass as a leaf (leaf and branch commitments carry no
   domain tag). The same leaf rules are fixed in the shipped verifiers by PR #113. **(r17)**
   Conversely, at an odd depth a conflicting branch must not start with nibble 0 at exactly the
   odd-leaf length `2 + (63 - depth) / 2`, so the key's own leaf (raw path bytes all below 16) can
   never pass as a branch that leaves its path. The nullifier shards' copy of the bridge MPF
   library applies both directions to `miss()` (a terminal leaf that reads as a branch, a terminal
   fork that reads as the excluded id's own leaf) and bounds fork neighbor prefixes above the leaf
   level, as PR #113 does for the bridge.
10. *(r25)* A node-local **proof-retention floor** named by the state machine:
    `AppStateMachine.proofRetentionFloor(committedState)`, empty by default. `AppLedgerRuntime`
    reads it from committed state before every prune and clamps both prune sites to it (the
    scheduled pass and operator pruning), then reads it again under the MPF backend's write lock,
    so a block that records a floor while a prune is under way still stops that prune. A read that
    fails keeps every proof for that pass. The floor never enters consensus, chain identity or the
    settings digest. A composite names the lowest floor of its components, each read through its
    own namespace, and the indexing and role-workflow wrappers forward it. `asset-payments` returns
    the frozen height once exit mode is recorded (D8g §7).
11. *(r25)* `AppStateMachineContext.anchorMaxIntervalMs()`: this node's anchoring cadence, empty
    when it does not anchor. It is node configuration, so a state machine may only validate against
    it (D8g R5).
12. *(r28)* `AppStateMachineContext.anchorPublication()`: this node's publication and proof-pruning settings
    (co-signing, enabled, `min-retrievable`, store count, types and independence, mirror, timeouts, proof
    pruning, anchor floor), and the domain's network. It is node configuration, like item 11; a state machine may
    only validate against it (D8g §7). Every startup refusal built on it prints the exact setting to change.
13. *(r28)* `AppStateMachine.publicStatePrefixes()`: the disclosure rules of published data, fixed by code and
    genesis, empty by default (everything redacted). Wrappers forward it; a composite names each component's
    rules with its id.
14. *(r28)* Anchor publication, active in `published` mode:
    - **`framework/publication`**, a new pure library: the formats, CDDL, disclosure order, CIDs, pointer codec,
      pre-hashed trie loader, verifier and rebuild client. It depends only on `framework/api` and the MPF
      library, and the rebuild client reaches L1 and the stores through interfaces the caller supplies.
    - **In `framework/core`:** the trie walk and diff, and the checkpoint exporter, with export leases that the
      prune recheck honors under the write lock (no lease for the empty trie).
    - **The `state-publication-store` contribution kind**, with S3, IPFS and `file` stores in plugin bundles.
    - **In `framework/cardano`:**
      - a publication worker (publisher, mirror, checkpoint and backfill) as its own component behind a narrow
        interface;
      - sign request v2;
      - in `ScriptAnchorService`, only target selection (the pinned target, the 1 GiB step cap, heartbeats while
        the tip is ahead) and the sign-time check (pointer, bounded attestation, backoff, override).
    - The artifact inventory gains the new modules when they are built.

    In every mode, the anchor's age is measured in L1 time, as trigger (a) measures it.
15. *(r28)* **Outcome commitments**, an opt-in helper modelled on effects (`FxKeys`, `FxKernel`):
    - `AppBlockExecutionContext.outcomes()` emits records, from final writes only.
    - After `apply`, on the effects-enabled and effects-disabled paths alike, the framework writes
      `~ox/root/<height>` (`[root, count, blockTimeMs]`, a count-bound list root with its own domain) only for
      blocks with outcomes.
    - It keeps the record bodies and a lookup index in the `app_outcomes` column family of `appchain-chainstate`,
      committed with the block and rebuildable by replay.
    - `~ox/` is reserved unconditionally.
    - `AppStateMachine.outcomeRetentionMs(committed)` declares a retention: empty for no opinion,
      `Long.MAX_VALUE` for forever, a genesis constant otherwise. The largest declared value wins.
    - The framework prunes once per block on the outer machine, at most 64 leaves, and keeps an expiry queue only
      when the value is finite.
    - Proofs bind a record to a chosen state root.

    Machines that emit nothing (OrderedLog, the authenticated map, the stdlib machines) are unaffected. The
    snapshot manifest's `ledgerFormat` goes from 3 to 4.
16. *(r28)* Admission context:
    - The committed tip's block timestamp is available to admission on local submission, proposal selection and
      composite ingress.
    - A composite workflow's admission context also carries the component's namespaced committed reader.
    - So a state machine can refuse expired messages early. Admission stays advisory.

Without 1–6, 8 and 9, the profile is not safe to fund. Items 1–4, 6, 8 and 9 are M4 entry gates. Item 5, anchor v2, is an M4 **deliverable**, so the M4 vault pins the final anchor hash. Item 7 gates M4b only. *(r25)* Items 10 and 11 were delivered within M4a. *(r28)* Items 12–16 are M4a deliverables.

**Distribution.** The bundles join the JVM ZIP like other optional bundles and stay off until
selected. The ZIP and Central size budget is checked when they are added.

## 8. Milestones

| ID | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | This ADR | — | Accepted. D8 (r3) and Q1, Q2, Q3, Q5, Q6, Q7 and Q14 decided. |
| M1 | Contracts: types, ids, codecs, CDDL, `AssetAccounts`, invariant checker | M0 | V1 (synthetic and negative vectors; the real-preprod vectors run in M3 with the observer), V2 and V4 pass. Property tests for I3 and I4. Contract freeze reviewed against `asset-payments` and `asset-escrow` (D17a). Module names fixed. |
| M2 | `cardano-wallet-auth` | M1 (codecs) | V3 passes. The cryptographic oracles agree, or every disagreement is recorded. I10 and I11. |
| M3 | Ingress: deposit observer, `DepositAdmission`, payment ledger without withdrawals, `asset-escrow` deposits | M1, M2 | On devnet, ADA and two native tokens are credited exactly once across restart and rescan. Every V5 fixture meets its stated expected outcome. A9 and A10 credit exactly the genuine deposits; the others never credit or halt. I1, I2, I13, I16, I29. |
| M4 | Settlement: vault (`Settle`, `Exit`, `Accept`, governed claims), shard and policy validators; payout observer; relayer; brake; anchor v2, pinning, handoff and proof floor | M3; framework additions 1–4, 6, 8 and 9 (§7). Anchor v2 (item 5) is delivered within M4. | Co-signed `Settle` path, with each member running the body check. V6 negative suite for both redeemers. Measured `Settle` and `Exit` batch caps and costs. On devnet, an `Exit` after the owner node is stopped. A `Settle` racing an `Exit` on the same claim: exactly one succeeds. Partial and full devnet withdrawals in each asset while transfers continue. A third-party relayer pays a claim. The last liability is withdrawn from the last UTxO. A sub-minimum ADA request is rejected. A token payout supplemented by the builder succeeds. *(r16)* The claim reservation's feasibility check calls `CardanoAddresses.payableRecipient` (canonical pointer within the Conway limits, key payment credential, domain network), with a test (I19). *(r15)* The absence verifier's malformed-proof and completeness suites pass; measured caps cover units and full transaction size, with several vault inputs (`Follow`). Sustained `Settle` throughput and p95 latency are measured under the configured anchor interval. I5-I9, I12, I15, I17-I23, I26-I29. |
| M4a | *(r5; r7)* Escape hatch: forced-withdrawal inbox, policy and observer; exit-mode thread and triggers (a)–(c); `Refund` and `BalanceExit`; exit leaves; snapshot publication; SDK proof saving and L1-only shard rebuild; leader handover runbook. *(r19)* Exit-mode relaying: claims proved against the frozen root with no exit delay and no live anchor; until then the M4 relayer refuses in exit mode ("exit-mode relaying is M4a"). *(r25)* **Status: in progress.** Built: the forced-withdrawal observer and ledger processing (R1–R5) with the `forced.*` genesis settings and the executor's derivation check; the `EnterExitMode` builder for triggers (a)–(c); the user-side forced-request mint and burn; every user-side exit path (claim `Exit`, proved `Accept`, `BalanceExit`, `Consolidate`, the refunds) for dedicated vaults, open-vault lanes and CIP-113 vaults; the L1-only shard rebuild; proof saving to a file (`frozen-snapshot`, dedicated vaults included); and the node's proof-retention floor (framework addition 10). Not built: the items listed in D8g §7. The devnet forced-request drill (`devkit-open-vault-demo.sh forced`, steps F1–F4: a forced withdrawal `RESERVED` then `PAID`, a `REJECTED(NOT_OWNER)` request, a D18 release then `RefundReleased`, each burn pruning its record) passed on DevKit chain `ov-devkit-forced-1` together with the open-vault drill. *(r27)* Exit-mode relaying by the node is built (D9). The exit-mode drills (1)–(11) passed on fresh chains (`devkit-exit-mode-demo.sh`, `DEVKIT_EXIT_MODE_DEMO.md`): on a private Yano devnet L1 whose time advances on request, since the scripts bound the timeouts to at least 24 h, 24 h and 72 h and DevKit's L1 runs on the wall clock. They covered the dedicated ADA and USDM vaults and an open-vault lane; CIP-113 vaults were not covered. A `BalanceExit` of one vault input measured 1.76–1.86 M memory and 535–563 M CPU steps (1.7–1.8 KB); a mass exit of 37 holders exited 35 in 9 blocks, at most 12 in one block: one spend per shard per block bounds a vault to 16 exits per block, and exits in one block need distinct custody outputs. *(r28)* M4a P1–P6 built the data-availability modes, publication with its stores, gate, override and backfill, outcome roots for receipts, the clients' use of them, the publication guide and the leader handover runbook (D8g §7, "Now built"). *(P7)* The drills ran on a time-advanced devnet L1 (`DEVKIT_PUBLICATION_DEMO.md`), standalone and composite. (15) and (16) passed. (12) passed in part: publication with byte-identical member exports, co-signing and attested checkpoints; offline discovery; NORMAL-mode claim `Exit`, proved `Accept` and forced burn from published data with every node API offline; trigger (b) under heartbeats during a store outage, then `BalanceExit` from the surviving store; two of three stores riding through; the override, then backfill; cleanup, then a restore through IPFS alone; exits in exit mode from published data. Not drilled live: the 1 GiB stepwise catch-up, slow verification, an unattestable checkpoint, and the mainnet refusal (unreachable on a devnet L1, where G12 refuses the mismatch first). (13) passed in part: planned and unplanned handovers, and a standby writing to stores the members do not read (members PENDING until it writes where they read); the handover during a pending membership handoff was not drilled (the harness deploys static membership). (14) passed: on the pinned RustFS 1.0.0-beta.9 and Kubo 0.42.0 images, advances published to an `s3` store on RustFS and an `ipfs` store on Kubo 0.42.0 (with a `file` store) and co-signed from them, a checkpoint attested with its parts in RustFS, a rebuild from each store alone, one outage of each store ridden through and backfilled; the CID golden vectors from 0 B to 1 GiB+1 match the in-house CIDs on Kubo 0.42.0 and 0.9.1 alike, with the fixed `add` flags and POST-only RPC on both. *(r29)* **Status: complete.** Criteria (14), (15) and (16) passed live. Criterion (12) is met by the live drills listed above, plus tests for three leader-side rules that were not drilled live because they only bound or delay anchoring and no exit depends on them: the stepwise catch-up past the 1 GiB step cap (G1), slow verification with a pinned target (D1), and an unattestable checkpoint delaying anchoring by at most the bounded rounds (G8), all in `AnchorPublicationGateTest`. The mainnet refusal without an independent store is met by `AssetPaymentsCoSignerStartupTest`: on a devnet L1 the network-mismatch check (G12) refuses first, and that refusal was observed live. Criterion (13) is met for planned and unplanned handovers and for a standby writing to other stores. A handover during a pending membership handoff (F8) is deferred: M4a's payments domains have static membership, so it cannot occur on them. **Gate:** before any payments domain enables `membership.mode=governed` with `membership.anchor-handoff`, F8 must be drilled live on a governed-membership deployment; until then the runbook's precondition (no `pendingHandoffMembers`) and U4 apply. | M4 | Devnet drills. (1) Stop all operators: after the heartbeat timeout anyone enters exit mode, and every account exits its frozen balance, every reserved claim is paid, every credited-but-unaccepted deposit is accepted by proof, and every uncredited deposit is refunded. Then the vault holds only the floor and unattributed value. (2) Censor one forced request: exit mode is triggered by trigger (b). (3) An honestly processed forced request cannot trigger exit mode. (4) A second `BalanceExit` fails. (5) `Settle` is rejected in exit mode. (6) Keep the domain paused: trigger (c) fires after `maxPauseMs`. Also the toggle case: `PAUSE`, then `RESUME`/`PAUSE` before `maxPauseMs`. A user `Exit` succeeds once the claim reaches its maximum age, proving the `PAUSED` status leaf, whose status is ignored. (7) Refund an `UNCREDITED` deposit, and fail to refund a credited one. (8) Two holders on the same shard redeem with **every operator API offline**, using only L1 and saved or published data. (9) Measured `BalanceExit` budget and mass-exit throughput. *(r15)* (10) Fragmented custody (hundreds of small accepted UTxOs) is consolidated in exit mode, then exited. (11) Several forced requests of one requester are burned in one transaction with one summed refund. *(r28)* (12) `published` drills on the time-advanced devnet: NORMAL-mode proved `Accept`, forced burn and claim `Exit` from attested checkpoints plus change sets with every node API offline; offline discovery from published data (`ap/claim/`, `ap/claim-status/`, `ap/claim-seq`, `ap/claim-index/`) lists a `RESERVED` claim and excludes a `PAID` one; on a mainnet-pinned domain, a co-signing node without an independent store refuses to start; trigger (b) under heartbeats during a store outage, then `BalanceExit` from published data; an outage with stepwise catch-up past the 1 GiB cap; two of three stores riding through one outage; the override at one store, then backfill; slow verification with a pinned target; an unattestable checkpoint delaying anchoring by at most the bounded rounds; cleanup followed by a restore through IPFS alone. (13) Planned and unplanned leader handovers, one during a pending membership handoff, one with the standby writing to different stores. (14) The publication drill against the pinned RustFS and Kubo 0.42.0 images, with the CID golden vectors. (15) `member-retention`: exits, including a deposit refund, after the operator nodes but one are stopped, and with only saved proofs, including a `BalanceExit` whose custody is another depositor's credited UTxO, accepted by proof first. (16) Receipts: a verified outcome proof under an anchored root, and retention pruning driven by app-block timestamps. I24, I25, I30, I32, I33. |
| M4b | *(new in r5)* `MIGRATE` and post-genesis vault addition. Its full spending and confirmation rules are specified in an ADR revision before work starts. | Framework addition 7 | Devnet: migrate a vault, with both its liabilities and its custody, to a new vault while transfers continue. Reconciliation shows no false deficit. |
| M5 | Second consumer end to end, conformance kit, EUTxO helper adoption | M4a | `asset-escrow` passes the kit. EUTxO golden bytes unchanged (I14). Substitution passes, and an incompatible configuration fails closed. |
| M6 | Hardening and qualification | M5 | Drills: multi-node failure, deep rollback (both D15b cases), relayer, signer and anchor outages, handoff under an anchor outage, contention. Wallet interoperability report covering Lace, Eternl, Yoroi and hardware wallets, mobile, user rejection, and unsupported `signData`. Metrics (D15a) running. Throughput, p50/p95/p99 finality latency, resource use and L1 costs reported for single-asset and multi-asset workloads. Trust and operations documentation. |
| M7 | Production gate | M6 | §12. Not part of this experiment's acceptance. |

## 9. Consequences

**Positive**
- One audited path for deposits, payouts and confirmation, instead of one per application.
- The normal path settles batches of about 16 with no proof cost.
- Certified, anchored claims can be paid without the operators after `exitDelayMs`, even if the app ledger has stopped producing blocks.
- One configuration for every chain keeps v1 simple. `PROOF_ONLY` stays a recorded future option.
- The L1 brake contains bugs.
- The payment ledger and other consumers share code but not custody, state or liquidity.

**Costs**
- Two spending paths to audit, plus the co-sign service.
- A common-mode bug in the member body check can pay out wrongly. The
  script does not catch it.
- `Exit` waits at least the delay plus one anchor interval,
  and is bounded by the MPF proof cost.
- Every anchor advance invalidates in-flight payout transactions.
- Sixteen additions to the framework (§7). *(r25 and r28 added items 10–16.)*
- Six to eight new modules.
- An application gateway is needed to relay intents, and it can censor them.
- The custody assumption is unchanged: a colluding threshold can steal. If the threshold's keys
  are lost, governed operations stop, and users leave through exit mode. These are stated, not
  solved.
- Exit mode is terminal. A long outage of the single anchor leader ends the domain, so leader
  handover is documented (D8g §1).

## 10. Verification and test vectors

Evidence must be independent of the code under test.

**V1 — asset and value encoding**
- Vectors come from real preprod transaction outputs carrying native tokens.
- They are decoded by an independent tool, `cardano-cli` or `cardano-multiplatform-lib`.
- Cases: empty names, 32-byte names, the `ff` vs `00 00` ordering, more than 16 assets (bounded
  summary), and an empty policy with a non-empty name (rejected).

**V2 — identifiers**
- Each tagged hash is computed outside the JVM, with Python `hashlib.blake2b` and `cbor2` in
  canonical mode.
- Non-canonical encodings are rejected.
- *(r25)* Forced requests: `forced-vectors.properties` holds the request id, the
  `ForcedWithdrawalV1` datum (an exact amount and `ALL`) and the `asset-forced-withdrawal-claim-v1`
  forms (request, `ALL` request, malformed request, burn); `open-vault-ledger-vectors.properties`
  holds `record.forced-*` (`RESERVED`, `REJECTED`, `RELEASED`). Both are recomputed from the
  documented formulas by `verify-asset-gateway-vectors.py`, and the Java codecs are checked against
  them.

**V3 — wallet authorization**
- **Positive vectors** come from real wallets through CIP-30 `signData`: base, enterprise and
  reward addresses, and a base address with a script stake part.
- **Cryptographic oracles:** CCL, plus `@emurgo/cardano-message-signing` or `pycose`.
- **Policy negatives:**
  - payload changed by one byte;
  - swapped `address`;
  - wrong `crv` or `alg`;
  - `hashed = true`;
  - a signature made with non-empty AAD;
  - re-serialized protected headers;
  - duplicate labels, `crit`, nil payload, indefinite lengths;
  - script address;
  - stake key used for a payment account, and the reverse;
  - wrong network id, and two testnets that share network id 0;
  - wrong magic, chain, application or action;
  - a valid signature by account A naming account B;
  - signed account disagreeing with the outer command;
  - expired intent, replayed intent.
- **Session negatives:**
  - concurrent 6 + 6 against a limit of 10 in one block;
  - revoke and pay in one block;
  - the same key granted again;
  - payment by an old grant after rotation.

**V4 — accounting**
- Model-based property tests of credit, transfer, reserve and confirm.
- Overflow at `2^64 − 1` for balances.
- Turnover of lifetime counters beyond `2^64`.

**V5 — observer fixtures A1-A10**
- A1: unsolicited ADA.
- A2: mixed assets in one output.
- A3: unregistered token.
- A4: malformed or oversized datum.
- A5: wrong network or chain.
- A6: phase-2-invalid transaction.
- A7: a fake continuation or payout without a thread token.
- *(r15)* A4 also covers every encoding of each shape: the same datum in compact, general-form
  (`102`), indefinite and chunked serializations classifies the same, and the vault script accepts
  exactly the classified custody shapes (`GatewayShapeCrossTest`).
- A8: a continuation output, never credited.
- A9: two deposits in one transaction.
- A10: a deposit and a vault spend (`Settle` or `Exit`) in the same block, in both hash orders.

**V6 — validators.** Each script-enforced rule (V1–V11, V13) has at least one negative test, and
V12 has a member body-check test. They include these review
round 3 cases:
- cross-protocol co-sign confusion: a `Settle`-looking body that spends the anchor UTxO, which
  members must refuse;
- a continuation output whose stake credential has been swapped;
- a second output with the vault's payment credential;
- dust at the shard address used as an extra input;
- a spoofed payout in a bootstrap mint;
- a governed claim in `Settle`;
- a `MIGRATE` to an unregistered address;
- a replayed intent overwriting a receipt.

And these cases:
- `Settle` spending a deposit that was never accepted;
- co-signed `Accept` in exit mode;
- `Refund` of a deposit that was credited;
- `BalanceExit` without the owner's signature, twice, or against a non-frozen root;
- `EnterExitMode` with a fresh anchor and no censored request;
- `EnterExitMode` using a request that was processed;
- *(r15)* an absence proof of a present key: a conflicting key hash that differs only above the
  terminal (several depths), and a real branch on the key's path read as a conflicting leaf, in
  `Refund` and `EnterExitMode`; completeness over random absent keys, including keys that leave a
  branch prefix;
- *(r15)* `Consolidate` in `NORMAL`; a lead carrying `Follow`; a follower carrying another action;
- *(r15)* a `FloorTopUpV1` carrying a token spent as custody; a sweep of accepted custody; a sweep
  payout with fewer lovelace or another asset, and a min-ADA output swept with added lovelace;
- *(r15)* two inbox burns, of one or two domains, sharing one refund output;
- *(r15)* a non-canonical pointer refund address or recipient;
- a backdated `postedAtMs`;
- `Settle` with `reservedHeight` above the anchor's height.

The earlier cases remain:
- `Settle` below threshold;
- `Settle` signed by members of an older anchor datum;
- a `Settle` payout whose claim id was already exited;
- a governed claim paid through `Settle`;
- `Exit` before `exitDelayMs`;
- a validity range whose lower bound is before `reservedAtMs + exitDelayMs`;
- a status-leaf delay outside the script's bounds;
- forged root;
- spent anchor;
- wrong anchor identity;
- proof of the same bytes under another component's key, at the same root;
- proof of a wrong value;
- immature claim;
- `PAUSED` status;
- missing, extra or reordered insert;
- shard of another vault;
- mixed-shard batch;
- wrong shard bootstrap;
- double pay within one transaction and across transactions;
- wrong recipient, quantity or asset;
- lovelace diverted below or above `vaultLovelace`;
- a second output at the vault address;
- a deposit-shaped continuation;
- fee taken from the vault;
- another script input.

Budgets are measured, not estimated.

**V7 — end to end**
- The payout observer re-derives every paid claim from L1.
- Restart and replay yield identical roots.
- Payout from a UTxO that was never tracked.
- Parent and child payouts in one block, in both hash orders.
- A prefix split across a restart.
- An external relayer racing the local executor.
- A rolled-back payout, paid again.

*(r28)* **V8 — published data and outcome roots**
- Golden and refusal vectors for the change set, checkpoint, part and pointer, including the canonical
  disclosure order and an unknown rule kind.
- The pre-hashed `MpfTrie` against a normal trie (roots and proof wires).
- Member byte comparison against client apply-and-compare, on random and real states, standalone and
  composite.
- A disclosed entry swapped for its redacted form keeps the root and is caught by the byte check.
- In-house CIDs at 0 B, 1 B, 1 MiB, 1 MiB + 1, 174 MiB, 174 MiB + 1 and a multi-GiB part, against both pinned
  Kubo versions.
- Replay from the empty trie and from a checkpoint; a base rollback.
- Outcome list roots and proofs, including pass-through shapes and the binding of source, key, height and
  ordinal; retention order and limits; `BalanceExit`, `RefundAbsent` and trigger (b) with proofs from
  published data.

## 11. Risks

| Risk | Mitigation |
|---|---|
| A colluding member threshold steals | Stated trust label (D18). The brake makes theft visible but does not prevent it. A validity-proof profile is future work. |
| Threshold keys are lost | Users exit through trigger (a). Governed sweeps and migration become impossible. Key-management drills in M6. |
| Blind signing of intents | The client shows the decoded intent. Short TTL with single-use ids. Session limits. Documentation. |
| Batch size limited by the MPF budget | Affects only `Exit`. The co-signed `Settle` default avoids it. Measured in M4 (Q15). |
| Anchor stalls or anchor churn | A stall longer than `heartbeatTimeoutMs` triggers terminal exit mode, so the anchor leader is **custody-relevant for liveness**. Mitigations: leader handover runbook (`docs/appchain/ANCHOR_LEADER_HANDOVER.md`), anchor-age and *(r28)* mandatory root-age alerts. Each anchor advance invalidates in-flight `Settle` chains; aligning advances to batch boundaries reduces this, and M4 measures it. *(r28)* In `published`, heartbeats bypass the publish check; a store outage halts new withdrawals, is followed by a stepwise catch-up, and can end the domain through trigger (b) after about `forcedDeadlineMs`, at a published root. |
| *(r28)* Publication stores down or expired | Two of three stores, at least one outliving the operators; one declared independent per co-signing member, required to start on mainnet (a `file` store is never independent); relocation through deterministic keys and CIDs; no automatic or lifecycle deletes; root-age paging; an override down to one store, never zero, then backfill, with an alert and a reduced trust label until the independent store has every change set since the latest attested checkpoint. |
| *(r28)* A store outage keeps a `PAUSED` status anchored after the chain resumes | Trigger (c) can fire after `maxPauseMs`. The leader targets the resume height first, the smallest advance that clears the pause, and every member pages on "anchored status PAUSED while committed ACTIVE". |
| *(r28)* Data unavailable with every operator gone | Guaranteed only in `published`. In `member-retention`, exits need one surviving member or the user's saved proofs; in `none`, the operators or saved proofs. The trust label states which. |
| *(r28)* Disclosure substituted by redaction | Clients check every change set's bytes against its L1 pointer, and checkpoints against an L1 attestation; members compare bytes before co-signing. |
| *(r28)* State growth at high throughput | At 200M payments a month over 5 years, receipts in state would be 12B leaves (about 3 TB of MPF nodes, about 840 GB redacted in a checkpoint). As outcome roots they are at most 158M leaves under `forever` (about 40 GB of nodes, about 11 GB redacted), or a year of leaves plus queue entries with 365-day retention (about 16 GB, 4.3 GB redacted). The outcome bodies (about 80 GB a month per node, a planning figure) live in a side store outside state, checkpoints and change sets. Change sets stay at about 21 MB per 10-minute anchor. Deposit and withdrawal records stay in state and are not pruned in this revision. |
| *(r28)* A change set or a checkpoint part outgrows its bound | The leader's 1 GiB step cap with stepwise catch-up; 4 GiB format limit per object; a page at 50%; P0 measures; content-addressed node deltas as a later format version. |
| Handoff mistakes strand claims | D8b gate and doctor check. Drill under an anchor outage. |
| Dust flood to vault or inbox addresses | Costs the attacker min-ADA and a fee per output. Journal back-pressure. Forced records are pruned after burn (R4). Metric. |
| Extraction changes EUTxO behaviour | Byte-identical golden gates (D16). |
| Scope creep | Non-goals. Two named consumers. |

## 12. Production and audit gates

No real-value deployment until all of these are done:
1. independent review of every on-chain script, covering all redeemers and the policies:
   - the vault (`Settle`, `Exit`, `Accept`, `Refund`, `BalanceExit`, governed claims);
   - the shard validator and the shard thread policy;
   - the exit-mode thread validator and its policy;
   - `ForcedInboxValidator`, both purposes;
   - `anchor.ak` v2;
1a. independent review of the co-sign body checks (D8h §1), which are custody-critical;
2. independent review of `anchor.ak` and the `ScriptAnchorService` co-sign checks, which become
   custody-critical under D8; *(r28)* including the publish check, the pinned target and step cap, the
   heartbeat rules, the pointer and attestation checks, and the outcome-root writer and pruning;
3. independent review of the observers, `DepositAdmission` and `PayoutConfirmation`;
4. independent review of the D13 verifier;
5. custody, handoff, deep-rollback and incident drills;
6. reconciliation running in production shape;
7. trust labels visible on every user surface.

Passing tests and benchmarks is not evidence of security. These gates are in addition to FX-002
(`adr/app-layer/open_item.md` l.74).

## 13. Open questions

**Points needing a maintainer decision:** all decided as of r4, except Q19 (new in r24).

| ID | Question | Options | Lean |
|---|---|---|---|
| D8 | Reference vault paths | — | **Decided by the maintainer in r3:** co-signed `Settle` as the default normal path, with a per-claim delayed `Exit` as the fallback. **Simplified in r6:** every chain uses both paths. `PROOF_ONLY` is a recorded future option (D8e). |
| Q1 | Who owns a token deposit's incidental lovelace? | — | **Decided by the maintainer in r4:** (b), an account-bound min-ADA credit (D11). It is not spendable as payment balance. |
| Q2 | Who funds payout min-ADA? | — | **Decided in r4:** (b), the account's own credit. The builder may supplement it. |
| Q3 | Direct deposits or staging and acceptance? | — | **Decided in r4, refined in r5:** direct deposits at the vault address, plus an acceptance step (D8f). No separate staging address. A deposit that was never credited can be refunded in exit mode. |
| Q4 | Delay on the proof path? | — | **Decided in r2:** maturity plus status-leaf brake (D8a). |
| Q5 | Accept `hashed: true` (hardware wallets)? | — | **Decided in r4:** (a), reject in v1. Revisit with the M6 interoperability results. |
| Q6 | How do public users submit intents? | — | **Decided in r4:** (a), an application gateway with a `SUBMIT` credential. |
| Q7 | Withdrawal expiry or cancellation? | — | **Decided in r4:** (a), none in v1. |
| Q19 | *(new in r24)* A token balance received by `TRANSFER` carries no min-ADA credit (D11 binds the credit to the depositing account), so its owner cannot withdraw it through `Settle`: the claim is below `settlement.min-queued-vault-lovelace` and is `EXIT_ONLY`. Found on the DevKit demo: a 5 USDM transfer, then its withdrawal, stayed reserved. | (a) Keep it. The recipient deposits the same asset from L1 to gain credit, or self-relays `Exit` with their own lovelace; clients refuse the withdrawal and label the claim. (b) Let a token withdrawal take its lovelace from the account's ADA-vault balance. That needs lovelace to move between vaults in `Settle`, which breaks per-vault custody (V5, V6). (c) Let `TRANSFER` of a token carry an optional, sender-chosen `vaultLovelace`, moved from the sender's credit to the recipient's in the same vault; the credit stays account-bound and never becomes payment balance (Q1). A new `TRANSFER` body field. (d) The operator funds the payout min-UTxO (`max-supplement-per-payout`), priced by a fee in the token. | **Open.** Lean (c), keeping (a)'s client checks. (b) changes the custody model; (d) needs a fee schedule and reopens the fee-wallet drain D11 closes. |
| Q14 | How is the membership handoff (D8b) enforced? | — | **Decided in r4:** (a), a framework gate. The CLI and doctor rule applies only until the gate lands, and the gate is an M4 entry gate. |

**Open, not blocking M1:**

| ID | Question | Lean |
|---|---|---|
| Q8 | Consolidation without a payout | In NORMAL, out of v1: a vault spend with k ≥ 1 already merges inputs. In exit mode, the permissionless `Consolidate` redeemer exists (r15, D8g §4). |
| Q9 | Owner recovery after losing the owner key | Out of v1. Rotation is D14a. |
| Q10 | Relayer bounty | None in v1. |
| Q11 | Module names and placement | **Decided in r4:** the D2 names, under `capabilities/`, `ledgers/` and `examples/`. M1 may rename only for artifact-inventory conflicts. |
| Q12 | ADR-041's status versus code that already exists | Flagged for an ADR-041 status update. |
| Q13 | — | **Decided in r2:** V2 binds the key and the value, with the composite key derivation pinned. |
| Q15 | Use a two-level withdrawal root to make `Exit` cheaper? | **Decided in r4:** v1 ships a single-level `Exit`, which is simpler to audit, and `Exit` is only a fallback. If M4 measures fewer than 4 claims per `Exit` transaction, a two-level root becomes a profile version under its own review. |
| Q17 | Make exit mode recoverable? | **Not in v1.** Exit mode is terminal, and its timeouts are generous. Recorded option: let a fresh anchor before the first exit-mode spend cancel the exit. That would cut the cost of false triggers. |
| Q18 | *(new in r5)* Data-availability providers for snapshots | Two independent stores by default (the S3 and IPFS connectors). Revisit in the ZK PR. **Decided in r28:** a data-availability mode per deployment (D8g §7). `published` needs two of the member's stores (three recommended; one outliving the operators; one declared independent for production), each checked byte for byte against the member's own change set, and one under an explicit override. |
| Q16 | Exit delay | **Decided in r4:** L1 time (`exitDelayMs`), read from the status leaf and bounded by script parameters. 24 h, within [6 h, 30 d]. |

## 13a. Guarantees, and the future ZK validity profile (new in r5)

### What this ADR guarantees

| Threat | Guarantee | How |
|---|---|---|
| A relayer, an owner node, or anyone on L1 tries to pay the wrong amount, the wrong recipient, or pay twice | **Prevented on chain** | V4-V8, the nullifier bijection, and the exact value equation |
| A minority of members (below threshold) tries to move funds | **Prevented** | V9 threshold. The anchor threshold. |
| Operators go offline, stop anchoring, keep the domain paused, or censor by **omission** | **Funds are not locked** | Proof `Exit` for anchored claims. Forced-withdrawal inbox. Triggers (a), (b) and (c). `BalanceExit` with L1 data plus proofs: *(r28)* published data in `published` mode, a surviving member's or saved proofs in `member-retention`, operator or saved proofs in `none` (D8g §7). |
| A quorum records a **false rejection** of a forced request | **Not prevented** | It is a fabricated transition, so it falls under the colluding-threshold row below. |
| A ledger bug pays out a claim that differs from the ledger's record | **Contained** | The observer halts on the mismatch. The brake on `Exit`. |
| A ledger bug creates a wrong but internally consistent claim | **Not contained on `Settle`** | Honest members running the same bug would sign it. Mitigation: code review, conformance tests, and the `Exit` delay. |
| A **colluding threshold** anchors a fabricated root, or co-signs a false `Settle` or `Accept` | **Not prevented**: stated trust assumption | Reduced by independent operators, HSM-held keys, a high threshold and public monitoring. The ZK profile below removes it **only** if that profile also disables proof-free `Settle` and co-signed `Accept`, and authenticates deposits on chain. |
| Every copy of the state data is lost | **Not guaranteed** | Client-side proof saving, plus *(r28)* published checkpoints and change sets in `published` mode (D8g §7). Revisited with ZK. |

The documentation and every user surface must state the last two rows plainly (D18).

### The future ZK validity profile (separate ADR and PR)

**Goal.** Remove the colluding-threshold theft assumption. L1 accepts a new anchored root only
with a validity proof that it follows from the previous root under the ledger's rules. Those
rules include every user signature check, so a quorum can no longer fabricate balances or
claims.

**Compatibility conditions for the ZK PR (r7).** A vault that promises to remove threshold theft must do all of the following:
- drop proof-free `Settle` and co-signed `Accept`, or replace them with batch proofs;
- fold accepted deposits into an **on-chain deposit accumulator** that the proved transition consumes. A proof-verifying anchor cannot see off-chain observations, and `Accept` is where that accumulator naturally sits, so the `Accept` ABI must stay extensible;
- budget for the Blake2b MPF commitment and in-circuit CBOR, which are among the hard parts.

**What carries over unchanged**, so that this ADR does not paint ZK into a corner:
- `ClaimLeafV1`, the claim key layout (V2), the nullifier shards, and the vault value rules
  (V4-V8).
- `Exit`, `Accept`, `Refund` and `BalanceExit`. The only change is that the root they prove
  against becomes proof-validated.
- The escape hatch (D8g). It stays necessary, because ZK proves that roots are correct but
  cannot force operators to produce them. With ZK, exit mode becomes fully trustless, apart from
  data availability.
- Deposit observation, admission and accounting. These are deterministic and already shaped as
  pure transitions.

**What ZK adds**
- **An anchor validator that verifies a proof.** It checks a Groth16 proof over BLS12-381 using
  Plutus V3 builtins, alongside or instead of the member threshold.
- **A circuit for the payment-ledger transition**, covering:
  - balance updates and per-asset conservation;
  - nonce and intent single-use;
  - session limits;
  - **wallet-signature verification**.
- **A trusted-setup ceremony.**
- **Data availability that is enforced** rather than best effort: for example, state diffs
  posted to L1 or to an attested DA layer, as `ledgers/eutxo-zk/Z5_DATA_AVAILABILITY.md`
  explores.
- **Proving infrastructure and latency budgets.**

**Prior art in the repository.** `ledgers/eutxo-zk`: a ZeroJ Groth16 validity-root pipeline for
the EUTxO ledger. It covers batch circuit, prover, validity root, proof withdrawals and data
availability (Z0–Z6). It is excluded from the build and is pre-production. ADR app-layer/utxo/001
names "a direct ZeroJ validity proof" as the selected long-term settlement direction.

**Known hard parts**
- Verifying Ed25519 and CIP-8 COSE signatures in a circuit is expensive. Options:
  - an in-circuit Ed25519 gadget;
  - a zkVM;
  - session keys on a SNARK-friendly curve, with only `AUTHORIZE_SESSION` signed by the wallet.
- Proving latency against withdrawal latency.
- Ceremony and audit cost.

**Path**
1. This ADR's M1-M6 land first.
2. A follow-up ADR then specifies the circuit, the setup and data availability, reusing the
   contracts and vault ABI defined here.
3. Moving existing chains to the ZK profile follows the governed `MIGRATE` path, because the
   anchor and vault identities change.

## 14. Alternatives considered (overall)

- **A payment-specific bridge for #109.** Rejected by both issues.
- **Generalizing the EUTxO bridge in place.** Rejected: it would change a shipped profile's
  semantics and script hashes (ADR-042, D16).
- **Extending stdlib `balances` with an asset dimension.** Rejected: it has `MINT` and spending
  bound to the member who sends the envelope. The new ledger reuses its patterns, not its
  commands.
- **Writing consumers on ADR-058 guest runtimes.** Possible later. Guests cannot yet read L1
  observations, verify Ed25519 or join cascades (ADR-058 Q7). The contracts stay runtime-neutral.

## 15. Related findings (out of scope)

1. The EUTxO bridge classes that the runtime never constructs (§1.2).
2. The Javadoc at `EutxoBatchWithdrawalConfirmation.java:13-21` says observations are keyed by
   `observerId/txHash/slot`. `L1Observation.key()` now includes `eventOrdinal`.
3. `docs/site/reference-configuration.md:80-81` lists the deposit and v1 withdrawal-confirmation
   observers, but not `eutxo-batch-withdrawal-confirmation-v1`, which the v3 showcase uses.
4. Nothing advances the EUTxO bridge root thread at runtime. Together with ADR-UTXO-009
   §13.1/§13.2, this means its Exit path is armed from genesis.
5. `adr/README.md` has no rows for ADR-057 or `047-cohesive-application-deployment.md`.
6. ADR app-layer/utxo/006 and 007 are cited by 008 and 009 but are not in the repository.

## Revision history

- **r1** (2026-11-24): Initial proposal.
- **r2** (2026-11-24): Responds to two independent reviews of `55c3d9fc`: review A (Fable) and
  review B (Codex).
  - **Vault safety**
    - A-F1, B-F4: disjoint output shapes enforced by script rule V7 (D5, D8, I16).
    - B-F1, A-F3: the script computes and binds key and value (V2). Composite key pinned.
      Q13 decided.
    - A-F2, B-F5: confirmation authenticated by the shard thread token instead of tracked
      custody (D10, I18).
    - B-F3, A-F9: per-vault shards, insert bijection, verified bootstrap (D8c, I17).
    - B-F2, A-F4, B-F9: account-bound min-ADA, exact value equation V6, continuation floor,
      payout feasibility (D7, D11, I19). Q1 and Q2 leans changed.
    - A-F5: L1 brake through maturity and the status leaf (D8a). Q4 decided. Anchor leader added
      to the threat model; `anchor.ak` added to the review gates.
  - **Anchor, migration and rollback**
    - B-F6, B-F7: pinned anchor identity, membership handoff, staleness, rollback, proof floor
      (D8b, Q14, §7 framework additions).
    - A-F6, B-F10: governed sweep and migration claims, bounded value summary (D5, D8d).
    - A-F11: payout rollback (D10, D15b). ADR-042 §14 citation corrected to §1 item 8.
    - B-F8: acyclic derivation and vault addition procedure (D4, D5).
  - **Wallet authorization**
    - B-F12: the signer's credential must equal the account owner; address network id checked
      separately from magic (D13).
    - B-F13, A-F8: byte-exact COSE profile; `kid` ignored; receipts keyed by `IntentId`.
    - A-F7, B-F14: single-use intents, authorizer named in the envelope, grant ids,
      staged-writer limits, consensus clock (D13).
  - **Accounting, gates and scope**
    - B-F15: one canonical ordering, u128 lifetime counters (D3).
    - B-F11, A-F10: per-unit reconciliation with a full scan and signed in-flight terms,
      mandatory pause (D15).
    - B-F16: shard mirror, journal keying, third-party race (D9).
    - B-F17, A-F13: receipt state proofs (D14); I1 and I2 rewritten; second consumer named (D17a);
      owner rotation (D14a); observability and doctor (D15a); milestones mapped to
      invariants and vectors; M2 entry gate fixed; scope reductions listed in §2.
    - A-F12: measured proof cost and throughput caveats (D8).
  - **Inventory corrections**
    - B-F18, A-F14: contribution-kind count, unconstructed-class wording,
      `ProofWithdrawalRelayClient`, `ThresholdCosigner`, `FxKernel` / `EffectsSettings` lines,
      `AppEffectExecutorFactory:17`, `SettlementClaimsView` lines, ADR-041 §7.1, the
      reference-configuration wording, ADR repository labels, the `EutxoL2SessionKey` note,
      and unused required signers removed from the deposit claim.
- **r3** (2026-11-24): Maintainer decision on D8.
  - The default is now co-signed `Settle` batches (rule V9: a threshold of the current anchor
    datum's members) plus a per-claim delayed `Exit` with proofs.
  - `PROOF_ONLY` is a genesis-pinned vault script parameter, `settlement.mode` (new D8e). Changing
    mode requires a new vault and governed `MIGRATE` claims.
  - Rules V4-V8 are shared between the two redeemers, as are the nullifiers.
  - Governed claims are paid only through `Exit`.
  - D9 is split into the co-sign owner and the exit relayer, with a member body check.
  - The threat model now covers common-mode bugs and nullifier burning.
  - Trust labels depend on the mode.
  - D7 derived views updated.
  - New invariants I20-I22. M4 and V6 updated.
  - New open questions Q15 (two-level withdrawal root) and Q16 (exit-delay defaults).
- **r4** (2026-11-24): The maintainer decided the open questions with the author's leans.
  - Q1/Q2: an account-bound min-ADA credit.
  - Q3: direct deposits.
  - Q5: `hashed: true` rejected.
  - Q6: an application gateway.
  - Q7: no expiry.
  - Q11: the D2 names.
  - Q14: a framework gate.
  - Q15: a single-level `Exit` in v1, with a measured trigger for a two-level root.
  - Q16: the exit delay moves from app-ledger height to **L1 time**.
    - Exit used to depend on app-ledger heights. Heights stop advancing when the chain stops,
      which would have disabled `Exit` exactly when it is needed.
    - `ClaimLeafV1` now carries `reservedAtMs`.
    - V3 checks the transaction's validity lower bound.
    - The delay lives in the status leaf, with an on-chain floor and ceiling. This also enforces
      on chain the delay floor that ADR-UTXO-009 §13.1 lacks.
- **r5** (2026-11-25): The maintainer requires that customers are never locked out. ZK validity
  is deferred to a later PR. This revision adds:
  - D8f, deposit acceptance (V10). It keeps exit mode solvent.
  - D8g, an escape hatch, made up of:
    - an anchor v2 heartbeat (framework addition 5);
    - a forced-withdrawal inbox with deterministic processing;
    - a permissionless `EnterExitMode`, triggered by a stale anchor or a censored forced
      request;
    - `BalanceExit` with per-account nullifiers;
    - a proved `Accept` and an exclusion-proved `Refund`;
    - V11 (every vault redeemer reads the exit-mode thread) and V12 (`Settle` only for claims at
      or below the anchor height);
    - snapshot publication and SDK proof saving for data availability.
  - Invariants I23-I26, milestone M4a, and the matching V6 cases.
  - Q3 refined. New open questions Q17 and Q18.
  - Trust labels now name the escape hatch.
  - New §13a: a guarantee table that states plainly what is and is not prevented, and the future ZK validity profile (what carries over, what it adds, prior art in `ledgers/eutxo-zk`, the hard parts, and the path to it).
  - **Review round 3** (reviewer3, of `286d6861`):
    - R3-F1: acyclic derivation, with the vault parameterized by `shardThreadPolicyId` only (D4,
      V4, D8c).
    - R3-F2: body checks resolve every input; anchor `verifyAdvance` hardened (D8h §1, framework
      addition 6).
    - R3-F3: already fixed in r4, where the delays moved to L1 time.
    - R3-F4: the vault set is fixed at genesis; vault addition and `MIGRATE` gated on framework
      addition 7, with milestone M4b.
    - R3-F5: `SWEEP_UNATTRIBUTED` names an exact UTxO including foreign tokens; terminal sweep
      makes `RETIRED` reachable; `MIGRATE` uses the `MigrationInV1` shape and moves backing on
      confirmation; separate reserved counters; `Settle` restricted to `USER_WITHDRAWAL`.
    - R3-F6: exact enterprise addresses; mint excluded from payout authentication.
    - R3-F7: handoff recognized by the anchor service; `Settle` signs with the anchor datum's set;
      new anchor, shard-bootstrap and exit-mode observers; L1-stable proof floor.
    - R3-F8: receipts written once, only for authenticated intents; `used/` pruning.
    - R3-F9: effect policy per mode; shard mirror source; ADA-vault and credit-only claim rules;
      one executor per chain.
    - R3-F10: stale lines fixed; delays surfaced; units stated; anchor datum validation.
- **r6** (2026-11-25): Maintainer simplification. Every chain uses co-signed `Settle` plus proof
  `Exit` plus the escape hatch. The `settlement.mode` setting, the mode parameter in the vault
  script, per-claim relay effects and the second trust label are removed. `PROOF_ONLY` is
  recorded as a future opt-in option (D8e rewritten). I21 reworded, and M4, V6, §9, §11 and §13
  updated to match.
- **r7** (2026-11-25): Responds to the re-reviews of r5 (`f6a03ffb`) by reviewer3 (R5-F1–F5),
  Fable (review A, R5-F1–F14) and Codex (review B, F1–F17). Overlapping findings are merged.
  Codex findings were triaged for concrete failure paths, as the maintainer asked.
  - **D8f rewritten.**
    - `DepositId` is computed on chain from the spent outpoint.
    - `Refund` accepts either absence or an `UNCREDITED` record, and needs no status proof.
    - `Accept` has its own rules: no shard input, exact conservation, no floor.
    - V13: every vault input in a transaction carries one redeemer.
    - V10 names its donation and junk caveats.
  - **D8g rewritten.**
    - Anchor v2 allows equal-height heartbeats, with `updatedAtMs == upperBound` and a bounded
      window.
    - Forced-request rules R1–R5: the policy binds the inbox and the time; the inbox validator
      only burns; processing is exhaustive, even while paused; records are pruned after burn.
    - New trigger (c) for a prolonged pause.
    - Exit-mode spend rules: no status check for user value; never governed claims.
    - Consumer-neutral `ExitLeafV1`, with one proof per `BalanceExit`.
    - A corrected solvency argument.
    - An L1-only shard rebuild.
    - A leader handover runbook.
  - **D8h.** A co-sign data contract covering redeemers, datums and `script_data_hash`. The
    owner self-checks. Member key inputs are refused. An `Accept` body-check variant. Observer
    fixtures.
  - **Vault binding** for every proved leaf (I27).
  - **Terminal sweep withdrawn.** The `SWEEP_UNATTRIBUTED` input exception is specified.
  - **Payout amounts.** ADA payouts may be supplemented. Recipients must be payment addresses.
  - `grantId` is the authorizing `IntentId`.
  - **Framework additions 8 and 9:** a backward timestamp bound and a public `verifyAbsence`.
  - **Milestones.** Anchor v2 and `Accept` moved into M4. M5 now depends on M4a.
  - **Gates.** §12 now lists every script.
  - **Guarantees.** §13a rows corrected. ZK compatibility conditions added: drop proof-free
    paths, and an on-chain deposit accumulator.
  - **Deep rollback.** Declared out of model, with an incident procedure.
  - Stale wording fixed (Fable R5-F13). New invariants I27–I30.
- **r8** (2026-11-25): Responds to reviewer3's review of r7 (`d6b3c81d`).
  - **R7-F1.** The request policy and the inbox validator merge into one multi-purpose
    `ForcedInboxValidator`, whose policy id equals its script hash. D4 is reordered so the
    domain-level scripts come before the vault's parameters.
  - **R7-F2.** `requesterKeyHash` is added to `ForcedWithdrawalV1` and checked on chain as a
    signer. The ledger compares it with the current owner (`NOT_OWNER`). The burn branch is
    explicit, and the observer reports burns so R4 pruning can run.
  - **R7-F3.**
    - The shard-input check moves to the `Settle` step of D8h §1.
    - `RETIRED` keeps the floor.
    - The `BalanceExit` recipient must be a payment address, and the ADA vault has
      `vaultLovelace = 0`.
    - The trust label is described in the singular.
- **r9** (2026-11-25): Responds to Codex's re-review of r7 (review B). F1 and F4 were already
  fixed in r8.
  - F2: the `BalanceExit` insert list is exactly the single script-derived escape id (I17).
  - F3: a maximum claim age, after which a user claim's `Exit` needs no status proof.
  - F5: snapshots are published before members co-sign an anchor advance.
  - F6: I25 counts each credited but unaccepted deposit once, as backing.
  - I10 gains a session branch.
- **r10** (2026-11-25): Responds to Fable's re-review of r7 (review A, R7-F1–F6).
  - R7-F1: the `RESUME`/`PAUSE` toggle was already closed in r9 by the maximum claim age, since a
    forced request becomes a user claim.
  - R7-F2: `ASSET_NOT_ACTIVE` is replaced by `UNKNOWN_VAULT` and `INFEASIBLE_RECIPIENT`. No
    registry status rejects a forced withdrawal.
  - R7-F3: fixed in r8.
  - R7-F4: fixed in r8, and `postedAtMs` is now listed in the datum.
  - R7-F5: D12 and D14a now describe the single exit-leaf layout that M1 implements.
  - R7-F6:
    - V12 is defined, as a rule members enforce.
    - V6 coverage is restated per rule.
    - The terminal-sweep test is removed.
    - Leftover mode wording is removed.
    - Exit-mode proofs run against `frozenRoot`, with no live anchor reference.
    - Escape-nullifier shard routing is stated.
    - I27 is scoped.
    - V10 notes `MigrationInV1` for M4b.
- **r11** (2026-11-25): Records reviewer3's two non-blocking M4a notes from their approval of r8:
  the strict order for instantiating the domain scripts in D4 step 3, and the burn refund address
  for `STAKE_KEY` owners (D8g R2).
- **r12** (2026-11-25): Fable's three P3 notes from approving r11.
  - Anchor v2 is worded as an M4 deliverable, not an M4 entry gate.
  - I5 names the maximum-claim-age exception.
  - M4a drill 6 adds the `PAUSE`/`RESUME` toggle case.
- **r13** (2026-11-25): Completes Codex r7 F3, from its confirmation of r11. The aged-claim branch
  still proves the status leaf, so `exitDelayMs` comes from it as everywhere else, but it ignores
  the status value. D7 `EXIT_ELIGIBLE` and the D9 relayer use the same rule, so an aged user claim
  is relayed even while the domain is `PAUSED`. D8a and I5 now say the same.
- **r14** (2026-11-25): Codex's two P3 wording notes from approving r13. M4a drill 6 now proves
  the `PAUSED` status leaf, and D8a names the aged-user exception.
- **r15** (2026-11-25): Rules settled while implementing the M4 on-chain code, after the Codex and
  Fable re-review of `13b870ca`.
  - V13: the `Follow` exception. Non-lead vault inputs may carry a 4-byte marker; the lead carries
    the action and runs the full check.
  - D10: the observer reads claim ids from the vault continuation when there is one, and from
    output 0's `SweepPaidV1` only when there is none.
  - D8g §4: `Consolidate`, permissionless and EXIT-only.
  - V10 and D5: `FloorTopUpV1` is accepted custody only with lovelace alone, as admission
    requires; one acceptance rule everywhere; `MigrationInV1` is not accepted before M4b.
  - D8d: the canonical sweep commitment; the payout carries exactly the native assets and at
    least the lovelace, with `SweepPaidV1`; outputs over 16 value entries stay stranded donor dust.
  - D5 and D7: classification by decoded structure in every encoding, and the canonical pointer
    rule for recipients and refund addresses.
  - §7 item 9: three absence terminals; a conflicting leaf must differ from the key's own suffix
    and must not read as a branch (also fixed in the shipped verifiers by PR #113).
  - D8g R2: inbox refunds are summed per requester, with no other script input in the transaction.
  - New invariants I31–I33; V5, V6 and the M4/M4a exit criteria extended.
- **r16** (2026-11-25): The Codex and Fable re-review of `496e3a53`, and the framework re-review.
  - D7, D5, I19: pointer recipients and refund addresses must also lie within the Conway limits
    (slot < 2^32, indexes < 2^16); the reservation milestone requires the shared check.
  - D10: continuation fields are optional (a `SweepExit` has none); a balance-exit observation
    records the escape nullifier with no claim transition. D8d: only draining a retired vault's
    floor is out of v1.
  - Stale text: the scope list and Q8 now admit exit-mode `Consolidate`; the `Exit` estimate is
    replaced by the measured caps.
  - Rules the code enforces, now stated: no reference script on vault, shard and exit-thread
    continuations; the shard keeps its lovelace; the exit-thread continuation holds only lovelace
    and the token; the thread policies' minted-output datums; the on-chain cap of 64 claims; the
    forced amount below 2^64; datumless and datum-hash-only vault outputs are sweepable.
  - D8g R2: burn fees come from a key-held input. D8g §4: exit-mode `Consolidate` contention is an
    accepted trade-off.
  - §7 item 4: the framework's `membership-handoff-gate` contribution kind is recorded as a
    decision, and §2 and D1 are amended to match.
- **r17** (2026-11-25): reviewer3 M4-F1: the nullifier-shard MPF copy rejects a branch read as the
  terminal leaf and bounds fork neighbor prefixes; in the other direction it rejects a terminal
  fork that reads as the excluded id's own odd leaf, and `MpfOnChainVerifier.verifyAbsence` (with
  the off-chain normalized proof) rejects the same shape as a conflicting branch (§7 item 9). The
  applied token vault is 15,452 bytes, under the 15,500 guard; `BUDGETS.md` is re-measured and no
  cap changed.
- **r18** (2026-11-26): M4 part 2 stage 1 (the observers, `PayoutConfirmation` and the handoff
  gate), following Fable's review of the stage:
  - D10 records two rules: the payout observer reports recipients in the script's rebuilt
    form, and it recognises a balance exit by a redeemer-prefix read bound to the escape
    nullifier.
  - A halt of an already `PAUSED` domain keeps its since-point.
  - The `asset-anchor-handoff-v1` gate requires the pinned anchor identity (D8b).
  - The claim status lives under `claim-status/<ClaimId>`. The claim leaf stays immutable under
    `claim/<ClaimId>`.
- **r19** (2026-11-26): M4 part 2 stage 2 review fixes, from the Fable and Codex reviews of the
  settlement executor, builders and batching:
  - D11, D9: the co-signed executor supplements a payout's min-UTxO by at most
    `max-supplement-per-payout` (default 0); a claim needing more stays `RESERVED` for `Exit`, so
    unfunded token withdrawals cannot drain the fee wallet.
  - D8h §1, §3: a shard holds only its thread token. The bootstrap observer rejects a bootstrap
    whose shard output carries another asset, and the builder and the member check refuse such a
    shard input.
  - D9: input selection is by usefulness (vault-asset quantity, then lovelace, then outpoint),
    skips inputs that add nothing needed, stops on the debit plus the serialized continuation's
    min-UTxO, and spends the selected inputs in canonical order; this replaces "canonical outpoint
    order", which let dust block every payout.
  - D7, D9: any batch result re-queues the claims still `RESERVED`; the executor confirms only on
    committed status and fails past a deadline that a restart keeps; the inclusion timeout must
    exceed the stability window.
  - D9: the required signer subset rotates with the attempt number; the executor splits at its
    cap and on per-transaction limits; declared units stay within the protocol limits and the
    size is measured with the final witness count.
  - D7: one shard's refused emission no longer stops the others; the batch cap follows the effect
    payload limit; the batch expiry is checked against the effect window; the default batch wait
    is 0.
  - D8h §1: the member check verifies the shard continuation (address, token, lovelace, no
    reference script, post-insert root), refuses a request that does not re-serialize to its own
    bytes, and bounds the validity interval by its own L1 time.
  - D8h §6: `PAID_MISMATCH` claims are part of the mirror source.
  - M4a: exit-mode relaying is recorded there; the M4 relayer refuses in exit mode.
- **r20** (2026-11-27): the Fable and Codex re-reviews of the r19 fixes:
  - D9: on retry the required signers keep the members that answered the previous round and
    replace only the missing ones with the next untried members, so a 3-of-5 with two members
    down still reaches the healthy quorum.
  - D8h §1: the member's shard fold applies the script's proof shape rules, so it accepts exactly
    the proofs the shard validator accepts.
  - D9: once the asset debit is covered, inputs are chosen by lovelace; the continuation is priced
    with its actual lovelace; a script out of budget and an exhausted vault-input cap are
    splittable limits; a claim that alone exceeds a limit is left for `Exit`.
  - D9: the submitted reference carries a bitmap of the claims the transaction pays; a claim
    resolved by another transaction or as `PAID_MISMATCH` supersedes the effect instead of
    confirming it; only the owner's validity window is checked.
  - D7, D11: `settlement.min-queued-vault-lovelace` keeps unfundable token claims out of the
    settlement queues.
  - D8h §1: members' clocks must be within about 5 minutes of the owner's; a tip-bound refusal is
    reported apart and shows as degraded co-sign status.
  - Codex's confirmation pass: a new signer pass resets the tried set to the responders, so a
    member that returns is reached (2-of-3 with B down and C back reaches {A, C}); the bitmap's
    excess-bit check applies only below 64 claims, so a full 64-claim batch recovers; the signer
    memory is bounded; the owner's passing check clears an earlier tip-bound refusal, so its status
    recovers; `max-settle-batch` is every signing member's setting, at least the owner's cap.
  - reviewer3 M4S2-F1: the owner serializes settlement assembly, excludes outpoints spent by pending
    submissions, and never rebuilds over a pending shard input.
  - M4 part 2 stage 3a (`Accept` and the runtime exit relayer):
    - D8f: the owner batches `CREDITED` deposits on a timer (no ledger effect), at most 16 per
      co-signed and 12 per proved `Accept`; without a quorum it falls back to the proved `Accept`.
      Proved acceptance in exit mode is M4a, as is exit-mode relaying.
    - D8h §1 step 4: the co-signed `Accept` body check reads each deposit's record through a new
      committed query (`asset-gateway/deposit`); it does not require the domain to be `ACTIVE`,
      because acceptance pays nobody.
    - D8b, D9: effect executors read state proofs at a height and the L1-stable anchor frontier
      through the effect context. The relayer and the proved `Accept` reference the live anchor
      only once it is L1-stable.
    - D9: the `Accept` batcher and a relayer on the owner share the `Settle` executor's assembly
      lock, fee wallet and pending-spend holds; an `Accept` or relayed `Exit` holds its inputs until
      its inclusion timeout. A relaying non-owner has its own fee wallet.
- **r21** (2026-11-27): M4 part 2 stage 3a review fixes, from the Fable and Codex reviews of the
  `Accept` batcher and the runtime exit relayer. Neither found a safety defect; these are
  liveness and robustness fixes:
  - D9 step 2, D8b (Fable P1): the relayer and the proved `Accept` reference the live anchor and
    prove at its height; they no longer wait until it is L1-stable, which starved both on a chain
    that keeps anchoring. The proof floor keeps every height from the L1-stable anchor's on. A
    transaction whose anchor rolls back fails on L1 and is rebuilt; this also covers a same-height
    heartbeat. The effect context no longer exposes the L1-stable anchor frontier.
  - D9 (Codex P1-1, P2-6; Fable P2-1, P3-1): every hold expires one validity window plus a
    2-minute slack after its successful submission, and is released earlier once its transaction
    is provably dead; the `Settle` journal entry is evicted with its hold; the validity window is
    bounded on the owner and on relaying non-owners.
  - D9 step 3 (Codex P1-2): short free custody is a splittable outcome for the relayer, and a
    shard's turn is spent only by a successful submission.
  - D8f (Codex P2-4): the proved `Accept` fallback takes its validity interval after the co-sign
    round.
  - D9 (Codex P2-5): a startup grace of one hold's lifetime replaces the pending-spend protection
    a restart loses; `Settle` journal recovery stays.
  - D8f (Codex P2-7): the `Accept` batcher carries a scan cursor across passes over the vault's
    outputs, wrapping around.
  - D8h §1 step 6 (Codex P3-8): the `Accept` and `Settle` body checks require the required
    signers to name at least the anchor's threshold of distinct members.
  - D8f (Fable P2-2): a relaying non-owner also submits proved `Accept`s.
  - D9 (Fable P3-2 to P3-5): one vault's failure no longer stops a pass for the others; the task
    timer survives any failure but a `VirtualMachineError`; the relayer walks the claim index once
    per pass; the two MPF proof normalizers point at each other.
- **r22** (2026-11-27): the Fable and Codex re-reviews of the r21 fixes. Fable approved with one
  P2 and three P3s; Codex confirmed most fixes and found edge cases in the hold mechanism. Most
  share one root: holds and inserts were released by the wall clock and by "provably dead"
  guesses. One rule replaces them:
  - D9 hold lifetime: an input hold is released only when the node's applied L1 view is past the
    transaction's TTL slot or shows the transaction landed; a view that cannot answer, or a stale
    one, keeps it. The wall-clock expiry and the "anchor or input gone" heuristic are removed.
    This covers Codex's rollback revival (the anchor moves and is restored), the stale view, and
    a `Settle` whose confirmation times out while it can still land, which now keeps its fee input.
  - D9: pending nullifier inserts stay in the mirror until committed state accounts for them or
    the transaction can never land (Codex: a landed payout's inserts lost once its outputs are
    spent; Fable P2-1: a `Settle`'s inserts expiring with its spend hold, stalling the shard).
  - D9 startup grace: the latest submitted TTL slot is persisted to `pending-ttl-file`, and a
    restart waits until the L1 view is past it; without the file, the longest permitted window
    plus the slack. This covers Codex's restart with a shorter `validity-window-slots`, and ends
    Fable P3-1's fixed 12-minute outage when the file shows nothing pending.
  - D9 (Codex P1): `Settle` and `Exit` custody is read page by page through the vault address
    until it covers the batch.
  - D9 step 3 (Codex P2): fee funding or collateral short of a batch is split on, like short
    custody.
  - D8f (Fable P3-2): a relaying non-owner proves only deposits at least
    `accept.relayer-delay-ms` old.
  - D9 (Fable P3-3): the settlement timer rethrows only `OutOfMemoryError` and `InternalError`;
    a `StackOverflowError` of one pass is logged.
  - Codex confirmation pass, the last round for stage 3a:
    - input holds end only when the applied tip is past the TTL; landed detection is kept for
      pending inserts only, so a rollback of a transaction's own inclusion is safe (#2);
    - a read that cannot answer never retires a pending insert; only committed `PAID` or
      `PAID_MISMATCH`, or a tip past the TTL with a definite absence, does (#3);
    - payout custody is collected from every page (up to 100,000 outputs) and the builder chooses
      within `max-vault-inputs`, instead of stopping at a sufficient prefix (#1);
    - the no-file grace also waits for the applied tip to pass the start slot plus the longest
      permitted window (#7);
    - the TTL file is per chain and fee wallet, a write keeps the larger slot, the write is synced
      and moved atomically before submission, and a negative or impossible stored slot falls back
      to the no-file grace;
    - deferred, as a known limit: pending inserts lost on a restart before the observer confirms
      them make the next payout on that shard wait about one stability window.
- **r23** (2026-11-27): a second shard backend.
  - D8c: the nullifier-shard validator has two interchangeable backends, julc (default) and Aiken
    (aiken-lang/merkle-patricia-forestry v2.1.0 behind Yano X's own proof-shape checks, the same
    rules as the julc backend). The deployment profile selects one with `shard-backend`, and the
    choice is part of the pinned script identity.
  - D8h §1 step 5 and §3: the member's fold check and the observers are backend-independent,
    because both backends enforce identical semantics; they read the pinned shard hash and address.
  - D2: `asset-gateway-onchain` also carries the Aiken backend. Its costs are in `BUDGETS.md`; the
    `Settle` and `Exit` caps are unchanged.
- **r24** (2026-11-29): the payments reference client on the DevKit demo found that tokens received
  by transfer cannot be withdrawn through `Settle` (Q19, open). D7: the domain API reports an
  unqueued token claim as `EXIT_ONLY` and `GET info` reports `minQueuedVaultLovelace`. These are
  read-only views; consensus and wire formats are unchanged.
- **r25** (2026-11-30): records what the M4a forced-request work built, after its Fable and Codex
  reviews. The on-chain scripts are unchanged.
  - D8g R1: the `asset-forced-withdrawal-v1` claim, its two kinds and event ordinals, and the
    well-formedness limit `postedAtMs < 2^63`; the requester funds its mint from its key's
    enterprise address.
  - D8g R3: the `ForcedRecordV1` shape and reason codes, the order of the checks, the amount rules
    (the datum carries no `vaultLovelace`), and the one-record rule: every runtime exception while
    deciding except a store failure is `MALFORMED`; store failures (over a guarded store) fail the
    block, as in every observation handler.
  - D8g R4: a burn without a record changes nothing; the known limit of a same-block mint and burn
    in exit mode.
  - D8g R5: the `forced.*` genesis settings; the depth term checked on every node and the anchor
    interval only on an anchoring node; `forced.*` required with an exit-mode observer or an open
    vault; the executor's startup derivation of the inbox and the exit-mode thread replaces a
    separate doctor command.
  - D8g §7: the node-local proof-retention floor (§7 framework additions 10 and 11), the anchor-floor
    recommendation and its two warnings; the user-side tools as built, for every vault kind
    (`DedicatedUserExits`, `FrozenSnapshotPlan`), with the delegate's live reward balance withdrawn
    in full; the dedicated vault's script limits, including exact-value refunds with no top-up;
    what is not built yet.
  - §8: M4a status, with the forced-request drill passed on DevKit. §10 V2: the forced-request
    vectors.
- **r26** (2026-12-01): status Proposed → Accepted, by the maintainer. M4a stays in progress: the
  items D8g §7 lists as not built and the exit-mode drills (1)–(11) remain. No design change.
- **r27** (2026-12-02): records the M4a exit-mode relaying and the exit-mode drills. No design change.
  - D9 step 3: the relayer in exit mode (frozen-root claims, no anchor, no delay, a window starting at
    the applied L1 tip), the batcher's
    proved `Accept` in exit mode, what stays user-side, and the escape-id limit of the node's mirror.
  - D8g §7 and §8 (M4a): relaying built; drills (1)–(11) passed on a time-advanced devnet L1, with the
    measured `BalanceExit` budget and mass-exit throughput.
  - R5 and I24: a known limit and its guard. L1 delivery starts at a node's tip with no backfill, the inbox
    policy follows from the domain parameters before the chain exists, and the mint references no anchor, so
    a request minted before the chain's first L1 baseline is never recorded (I24 fails for it) and, after
    `forcedDeadlineMs`, anyone can enter exit mode with it by trigger (b). No script changes. Every node that
    settles or anchors refuses to start while the chain has no live anchor and the inbox holds any request
    with no committed `forced/<requestId>` record (read through the scoped view, so a composite's physical
    key); after launch a request unrecorded past the stability window plus a margin is a loud alert at
    startup and in every reconciliation pass's outcome. Launch rule: do not publish domain parameters before the nodes follow
    L1; if the check fires, redo the ceremony with fresh seed outpoints (a new inbox policy).
- **r28** (2026-12-02): the design of M4a's data availability for high throughput, and the leader handover
  runbook, after Fable's and Codex's reviews and the maintainer's decisions. Fable approved it.
  - **D8g §7 and §9:** data-availability modes (`published`, `member-retention` the default, `none`), pinned in
    genesis, always in the settings digest, and carried by the trust label. Trustless exit with every operator
    gone holds only in `published`. Saved proofs include deposit inclusion and absence proofs.
  - **`published`:**
    - per-advance change sets chained by root, with a 1 GiB step cap and stepwise catch-up;
    - checkpoints at height-rule roots, attested on L1 by a later pointer with bounded retries;
    - redaction outside the exit-relevant prefixes, with extensible rule kinds and byte checks against L1;
    - in-house CIDs, with a Kubo fallback;
    - a publish check that compares the member's own change set byte for byte;
    - stall safety with heartbeats, trigger (b) as the residual risk, an override down to one store, and
      backfill;
    - offline cleanup keeping at least two attested checkpoints;
    - S3, IPFS and a demo-only `file` store; an independent store required for production;
    - a new pure library, `framework/publication`.
  - **D8g §1:** the handover runbook, the anchor's age in L1 time, mandatory root-age paging.
  - **D14:**
    - receipts become outcome records under per-block outcome roots, with optional retention of at least 365
      days, a genesis constant;
    - replay protection rests on the single-use marker;
    - admission refuses expired intents;
    - the marker sweep keeps pace with the supported rate;
    - deposit and withdrawal records stay in state.
  - **§7:** framework additions 12–16. **§8:** M4a criteria (12)–(16). **§10:** V8. **§11:** rows, with sizes at
    200M payments a month. **§12** gate 2. **Q18** decided. **ADR-066 r16:** the kernel note.
  - **Review fixes to the r28 text** (Fable G11–G14, Codex R16–R31):
    - every guarantee names the data-availability mode (§2, §3, D18, §13a);
    - the independent-store rules (refused start on mainnet, not required at signing, a reduced label until
      backfill);
    - the library's boundaries and the publication worker;
    - sign request v2 specified, with D8h rule 0 scoped to the vault co-sign services;
    - the attestation conditions and the local `NO_EXPORT`;
    - byte-determinism rules;
    - `ap/claim-seq` named, and the offline discovery test;
    - the anchor-floor startup rule per mode;
    - the paused-root case of trigger (c);
    - saved proofs include the deposits backing a balance;
    - composite admission gets the namespaced reader;
    - a marker sweep budget from the block's total message count, with its FIFO bound;
    - `NOT_INDEXED` versus `PRUNED`;
    - receipts marked superseded in D14, the outcome-proof contract, the named migrations;
    - the compatibility notes (sign request v1 replaced, `ledgerFormat` 4, digest fixtures);
    - sixteen framework additions.
  - **Fixes to the r28 text** (Fable G15, G16), with the M4a P1/P2 implementation:
    - sign request v2 has three cases: publication enabled on the node and a non-heartbeat advance require the
      pointer; otherwise `auxData` is null and the body has no `auxiliary_data_hash`; a pure heartbeat never
      carries auxiliary data;
    - the resume-height target of trigger (c) yields to the 1 GiB step cap;
    - `NO_EXPORT`: the leader sees only the round's timeout; the two-round bound is unchanged;
    - the marker sweep claim is softened to what the budget guarantees at the supported rate;
    - ADR-066 D7 sizes the component's sweep by the block's total message count.
  - **P3 review fixes** (Fable, Codex): the domain route `receipts/{intentId}` is the only receipt entry point, and
    the machine query `asset-payments/receipt` is retired (D14 migrations).
  - **M4a drills (P7, 2026-12-02)**: (14), (15) and (16) passed; (12) and (13) passed in part, as §8's M4a status
    lists. The network gate ran on the pinned RustFS 1.0.0-beta.9 and Kubo 0.42.0 images; the in-house CIDs need no
    fallback to Kubo-reported locators. The drills found and fixed: a leader that cancelled a slower store's write
    once `min-retrievable` was reached; an exit app that judged time by the wall clock behind a time-advanced L1; and
    smaller reporting fixes (the PENDING reason in the anchor status, discovery's proof source, startup refusals'
    reasons in the log). A test-only `consensus.devnet-clock-offset-ms` drives receipt retention by app-block time.
  - **M4a status after P1–P6** (2026-12-02): D8g §7 gains "Now built" and "Still open", and §8's M4a status
    records P1–P6. The design is unchanged. Still open: the live drills (12), (13), (15), (16), the network gate
    (14), and the alert gauges. P4 was under final review when this was recorded. Its review fixes then added the
    root-age and paused-root status fields, distinct-target store counting, backfill from confirmed L1 anchors that
    honours `mirror=false`, and one mainnet policy (the L1 protocol magic must agree with the domain's network id).
- **r29** (2026-12-02): M4a closed. §8 records which parts of criteria (12) and (13) are met by tests rather than live
  drills, and gates governed membership on payments domains on the F8 drill. The design is unchanged. Closure
  decided by Fable after the P7 round-2 drills and the network gate (14).
- **r30** (2026-12-11): the exit-mode thread and shard tokens are named after their scripts
  (carrier-token provenance). The thread token is named with the thread validator's hash and minted
  at that script's enterprise address; the vaults, the exit delegates and the inbox look it up by
  that name (D8g §3, R2). A shard script is its own one-shot thread policy, parameterized by its
  seed; its tokens are `[i] ‖ vaultScriptHash`, minted at its own address with the empty root, and
  the vault pins its hash (D4, D8c). Settlement and observer settings pin each shard's seed, and
  startup and the exit app re-derive the shard from it. A forced-request carrier holds lovelace and
  the request token only (R1). Every vault, exit-delegate, inbox, thread and shard script hash
  changes, so deployments are redeployed. Reviewed by Fable and Codex (yano-x#193).
- **r31** (2026-12-12): readiness gates (D8b). A deposit, to a dedicated vault or a lane, and a held-deposit claim are
  credited only once the anchor bootstrap with the genesis membership and a first advance under it, the vault's shard
  bootstrap and the exit-mode thread's placement are finalized; every chain configures the anchor, shard-bootstrap
  and exit-mode observers. The exit-mode observer reports the thread's placement. Before launch an undecided
  forced-inbox check refuses the start. How deposits made before readiness are recovered is recorded in D8b.
  Review: the shard-bootstrap observer's shard pins are bound to the executor's; an inbox scan that reaches its page
  limit is undecided; the chain counts as launched once committed state records the anchor bootstrap, and committed
  state is readable while executors start; a lane deposit before the thread is placed is reported as held.
