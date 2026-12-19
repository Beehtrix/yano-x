# ADR-065 — Open asset vault: one genesis vault for any native token, credited only after a governed listing

- **Status:** Accepted (2026-12-01, r18). r2–r6 answer review rounds 1–5; r7–r14 are implementation-review clarifications by Fable and Codex;
  r17 records the D18 implementation; r18 records acceptance (revision history).
- **Extends:** ADR-059 r25 (the Cardano asset gateway, custody profile `anchored-claim-vault-v1`, and
  the `asset-payments` ledger, PR #111) and ADR-061 r5 (CIP-113 custody, PR #115).
- **Issues:** [#110](https://github.com/bloxbean/yano-x/issues/110) (generic Cardano asset ingress
  and settlement), [#109](https://github.com/bloxbean/yano-x/issues/109) (multi-asset payments).
- **Evidence base:** Yano X PR #117 head `a51ef587` (branch `feat/cip113-custody`, the tip of the
  ADR-059 stack). Every Yano X path and line below was read at that commit. No new external
  specification is relied on; the Cardano limits used are the ones ADR-059 §4 already pins.
- **Related (Yano X):** ADR-059 (D4, D5, D6, D8, D8c, D8d, D8f, D8g, D8h, D10, D11, D14, D15),
  ADR-061 (D2, D3, D14), app-layer/011 (plugin architecture).
- **Numbering note:** Yano X's own series ends at ADR-061, and core Yano uses 062–064, which Yano X
  documents cite (`AGENTS.md` cites core ADR-064). This ADR takes 065 so that no number names two
  documents.
- **Risk:** high. It adds a second custody script that holds many assets at one address, makes two
  ADR-059 records mutable, and adds a governed command that opens new custody lanes after genesis.

**Notation.** ADR-059 items are written `059-D8`, `059-V6`, `059-I25`; ADR-061 items `061-D3`. Plain
D1, V19 and I49 are this ADR's. Rule and invariant numbers continue the shared series (059: V1–V13,
I1–I33; 061: V14–V18, I34–I48), so each name means one thing across all three ADRs.

## 1. Context

### 1.1 The problem

A payments chain fixes its vault set at genesis (059-D5, "Vault set", r5). A chain started with ADA
and USDM can never hold a third token: there is no governed command that adds an asset
(`PaymentsGovernanceV1.java:26-28` lists `ASSET_STATUS`, `PAUSE`, `RESUME`; ADR-061 added
`ASSET_HOLD`, `ASSET_RESUME`, `ASSET_REWIRE`), and adding a vault would change the observers'
settings. ADR-059 defers post-genesis vaults to M4b, which waits on framework addition 7 (observer
profiles versioned by height and a journal profile transition).

The maintainer asked for a way to accept new native tokens after genesis without that framework
change, and decided its shape (2026-11-29):

1. **Open custody, governed credit.** One vault script, fixed at genesis, can hold any native token.
   The ledger credits a token only after governance has listed it. A token that is not listed never
   reaches a balance.
2. **Owner claims.** A deposit that arrives before its token is creditable is held. Once it is
   creditable, the beneficiary's owner credits it with one signed command (`CLAIM_DEPOSIT`). Listing
   does not credit held deposits by itself. The owner can instead release a held deposit for refund.
3. **Two backends.** The new vault ships as a julc script and an Aiken script with the same
   parameters, redeemers and rules. The default is whichever applied script is smaller (Aiken is
   expected to be). Either can be selected. What a deployment pins is the compiled script.

### 1.2 Why one fixed address removes the blocker

Three observers are consensus code, and each pins its vaults in its identity: the deposit observer
(`AssetVaultDepositSettings.java:237-273`, `AssetVaultDepositObserver.java:77-80`), the payout
observer and the shard-bootstrap observer (`AssetVaultShardSettings.java:209-238`). Changing those
settings changes `observerProfileDigest`, and the observation journal refuses to start (059-D5).
Per-asset vault addresses cannot be derived later from a template either: each vault's script takes
its own seeded shard thread policy id (`AssetVaultValidator.java:97`, 059-D4 step 4), so every new
asset would need its own shard bootstrap and a new address.

An open vault has one script hash, one address and one shard set, all in the genesis settings. A
token listed later arrives at the same address and settles through the same shards, so no
observer's settings change. Every observer stays a pure function of the L1 block. Listing is ledger
state, and only ledger application reads it (I51).

### 1.3 What the current code assumes

These are the places where "one asset per vault script" is built in (all at `a51ef587`):

| Assumption | Where |
|---|---|
| The vault script's asset is a parameter. Payout, continuation, clean-value and input checks read it. | `AssetVaultValidator.java:75-77`, uses at `:299,412,435,773,822,825` |
| The pinned `VaultId` is computed once from those parameters and bound into every proved leaf. | `AssetVaultValidator.java:199`; leaf, sweep, deposit, exit-leaf and escape uses at `:290-300,511-515,616-627,662,675-677` |
| Lovelace-only accepted UTxOs (`FloorTopUpV1`, a drained continuation) are accepted for the vault. | `AssetVaultValidator.java:787-788`; `PayoutTxBuilder.java:507-516` |
| A `Settle` claim carries no `AssetValue` and no vault id; only the body check binds it to the vault. | `AssetVaultValidator.java:124-126,228-237`; `SettleBodyCheck.java:305` |
| Settings: at most 16 vaults, ordinal 0, distinct addresses and distinct script hashes. | `AssetVaultDepositSettings.java:157-203`; `AssetPaymentsSettings.java:191-224` |
| `TRANSFER` finds an asset's vault as `vaultId(asset, 0)`. | `AssetPaymentsStateMachine.java:816` |
| Per-vault loops iterate the genesis vault list: backlog, settlement flush, owner rotation, views. | `AssetPaymentsStateMachine.java:300,801,964`; `PaymentsViewQueries.java:99,116,252,277` |
| Governed commands are checked at submission against the genesis vault list. | `AssetPaymentsStateMachine.java:227-251` |
| The payout observer summarises payouts against each vault's asset. | `AssetVaultPayoutObserver.java:97-119,238-256` |
| The deposit claim carries no asset id; the summary is against the vault's asset. | `AssetDepositClaimV1.java:24-25`; observer `:135-138` |
| Deposit records are write-once. | 059-D8f ("Deposit records are written once and never change"); `DepositRecordV1.java:13` |
| Off-chain shard mirrors, assembly locks and queues are keyed per vault. | `AssetSettlementExecutor.java:500-518`, `OwnerAssembly.java:257-265`, `AssetPaymentsStateMachine.java:947-953` |

The applied token vault script is 15,452 bytes against the 15,500-byte guard
(`capabilities/asset-gateway-onchain/BUDGETS.md`, "Script sizes"; `GatewayBudgetTest.java:347-368`).
So the open vault must be a **new script**, not a mode of `AssetVaultValidator`. Changing the existing
script would also change every shipped native vault hash, which ADR-061 kept fixed (061-§2 lists
changes to the native vault and any shipped script hash as non-goals, and "vaults that hold several
assets" too, which this ADR now decides separately; see the amendments table in §7).

## 2. Goals and non-goals

**Goals**
- G1. A genesis may configure one **open vault**. After genesis, a threshold-governed
  `ASSET_REGISTER` lists a native token as a **lane** of that vault, with no observer, settings or
  framework change and no restart.
- G2. A listed lane behaves like a dedicated ADR-059 vault: deposits, min-ADA credit, transfers,
  withdrawals through `Settle` and `Exit`, governed status, reconciliation, and the escape hatch.
- G3. Custody of one lane can never pay a claim, exit or refund of another lane, or be moved into
  another lane.
- G4. *(r2, F8)* A deposit of an unlisted token is held, then credited by its owner or released for
  refund in `NORMAL`. It is never credited twice, and it is always refundable from its own UTxO in
  `EXIT`. §3 states the `NORMAL`-mode censorship limit.
- G5. Chains without an open vault are unaffected byte for byte: the same scripts, observer
  identities, settings digest, state keys and records.
- G6. Two backends (julc, Aiken) with identical verdicts; the smaller is the default.

**Non-goals**
- An ADA lane. ADA stays in its dedicated vault. A lovelace-only deposit to the open vault is never
  creditable (D7).
- CIP-113 programmable tokens. They cannot be paid to the open vault's enterprise address (061-§1.1)
  and keep ADR-061's custody, including `ASSET_HOLD` and `ASSET_RESUME`, which stay CIP-113 only.
- Changing `AssetVaultValidator`, the shard scripts, or any dedicated vault.
- Post-genesis **dedicated** vaults, and `MIGRATE` (059-M4b). Moving a lane to a dedicated vault
  later is Q4.
- Normal-mode refunds for dedicated vaults (059-Q3). Released deposits exist only in the open vault.
- Unlisting. A lane is wound down with `ASSET_STATUS` (`WIND_DOWN`, `RETIRED`), never deleted.

## 3. Threat model delta

The parties, secrets and trust boundaries of 059-§3 apply unchanged. This ADR adds:

| Threat | Who | Answer |
|---|---|---|
| Junk tokens sent to the open address | anyone | Each output costs its author at least the L1 min-ADA and yields one deposit record, exactly as junk sent to a dedicated vault does today. No balance is created. The per-account held index is bounded (D7). |
| A look-alike of a listed token | anyone | Identity is the `AssetId`, never the ticker (059-D3). `ASSET_REGISTER` refuses a ticker that equals an existing one, ignoring ASCII case (D6). Clients show the policy id and the listing source (D13). |
| A payout of lane A spending lane B's custody, or lane B's lovelace | relayer, any submitter | Every accepted UTxO names its lane in its datum and holds only that lane's asset and lovelace. A transaction acts on one lane (V19). |
| A `Settle` of lane A that names a claim of lane B | buggy or colluding threshold | The script cannot see a `Settle` claim's lane, as it cannot see whether the claim is real (059-D8 "what the dual path adds", item 2). The body check binds every claim leaf to `laneId(redeemer.lane)` (D12). A breach burns lane B's nullifier in the shared shard. That is the same class as 059's "burning a real claim's nullifier", within the custody assumption, and the payout observer reports it (D12). |
| A refund that proves absence under the wrong `DepositId` | depositor | Refunds and sweeps derive the lane from the spent value, never from the redeemer (V20). |
| A held deposit that is both credited and refunded | depositor, owner | The record's two transitions are one-way and terminal, and an L1 outpoint is spent once (D10, I52). |
| A credit that the anchored root does not yet show, merged into custody before an exit freeze | owner node | A claimed record's height becomes the credit height, and members sign `Accept` only for records credited at or below the anchor height (D10, I56). |
| A lane that owes lovelace before its floor exists, or before its shards exist | owner, timing | A lane credits nothing until finalized `LaneTopUpV1` outputs fund a floor that covers a last-holder exit continuation, and the open vault's shard bootstrap is committed (D6, I57). |
| A refund address that can never be paid | depositor | An open-vault deposit whose refund address is not payable by the vault is malformed at admission, before it can be credited, held or released (D7). |
| An L1 byte-price rise between deposit and exit | protocol parameters | Merges and refunds may add lovelace from outside, never take it (V25). |
| A listing that collides with a dedicated vault | governance | Lane ids use ordinal 1, dedicated vaults ordinal 0, and `ASSET_REGISTER` refuses any asset already in the registry (I29 kept, D2). |
| A malicious listing (a worthless or hostile token) | colluding threshold | It affects only its own lane: no other lane's custody, balance or counter can change (I49). Listing is visible and governed like every other registry change. |
| Shard contention across lanes | anyone with a listed lane | All lanes share the open vault's 16 shards. Users can only create claims on listed lanes, and the executor serialises per shard (D12). |
| Censorship of `CLAIM_DEPOSIT` or `RELEASE_DEPOSIT` | members | *(r2, F8; r15)* These are ordinary intents, but a held deposit also has a forced release through the inbox (D18): members must record it, or trigger (b) opens exit mode, where the deposit is refunded. If the beneficiary is not the depositor, only the beneficiary's owner can request the release. |

The custody assumption (a threshold of members) is unchanged.

## 4. Pinned references

- ADR-059 r24 and ADR-061 r5, as on branch `feat/cip113-custody` at `a51ef587`.
- Cardano limits as pinned by 059-§4: maximum transaction size 16,384 bytes, maximum value size
  5,000 bytes, mainnet execution limits (16,500,000 memory, 10,000,000,000 CPU).
- Aiken v1.1.21, `aiken-lang/stdlib` v2.2.0 and `aiken-lang/merkle-patricia-forestry` v2.1.0, the
  toolchain the existing Aiken project pins (`capabilities/asset-gateway-onchain/aiken/aiken.toml`).

## 5. Decisions

### D1. One optional open vault per domain (decided by the maintainer)

- A genesis may configure **at most one** open vault, next to its dedicated vaults. A chain without
  one is unchanged (G5, I55).
- The open vault has its own script, its own enterprise address, its own shard script (its own
  one-shot thread policy) and its own 16 nullifier shards, bootstrapped and gated exactly as
  059-D8c requires.
- The shard validator is the native one: `AssetShardValidator(seed)`, either 059-D8c backend
  *(r19)*. Its tokens are `[i] ‖ openVaultScriptHash`.
- Derivation order (059-D4, r30): steps 1–3 unchanged; step 4 adds the open vault's shard script,
  from its seed, whose hash is `openShardThreadPolicyId`; step 5 the open vault's parameters (D3),
  and, under the D14 layout, the exit delegate before it; step 6 its hash and enterprise address;
  step 7 the shard tokens `[i] ‖ openVaultScriptHash`, minted by the shard script. The order stays
  acyclic.

### D2. Lanes and identifiers

- **Lane.** A lane is `(open vault, AssetId)` for a native asset (policy of 28 bytes). There is no
  ADA lane.
- **`laneId(asset) = VaultId(GatewayDomain, asset, 1)`**, the 059-D4 `VaultId` formula and tag with
  ordinal **1**. Dedicated vaults use ordinal 0, which settings enforce
  (`AssetVaultDepositSettings.java:163`, `AssetPaymentsSettings.java:216`). A lane id therefore never
  equals a dedicated vault id, even for the same asset. This matters: if a lane and a dedicated vault
  shared an id, one claim leaf would be provable against both scripts, whose nullifier sets are
  separate, and could be paid twice.
- **`OpenVaultId = blake2b-256("yano-asset-gateway-open-vault-v1\0" ‖ canonical CBOR [GatewayDomain])`.**
  It names outputs at the open address that do not carry exactly one native asset. It is never a
  registry entry and never holds a balance.
- **`laneOf(value)`**, used identically by the observers, the ledger, the builders and the scripts:
  - exactly one native asset `(p, n)` with `p` non-empty, any positive quantity: `laneId((p, n))`;
  - otherwise (lovelace only, or two or more native assets): `OpenVaultId`.

  `laneOf` gives the lane of a **deposit** (and of a swept or refunded outpoint). Accepted custody
  is bound by its datum instead (D4).
- `DepositId`, `ClaimId` and the exit-leaf and escape ids are the 059-D4 formulas with the lane id
  (or `OpenVaultId`) in the `VaultId` position. A lane therefore has the full ADR-059 identity of a
  vault.
- **I29 is kept:** across dedicated vaults and lanes, each `AssetId` has at most one registry entry.
- *(r2, F2)* **Resolving an asset.** `TRANSFER` and every lookup by asset read
  `registry(vaultId(asset, 0))`, then `registry(laneId(asset))`. I29 guarantees at most one hit. No
  asset index is stored, so a chain without an open vault keeps today's state keys.

### D3. The open vault script

- `OpenVaultValidator` (julc) and `open_vault.ak` (Aiken), with the same parameters in the same order
  and the same Data types. The parameters are `AssetVaultValidator`'s (059-D4 step 5,
  `AssetVaultValidator.java:73-120`) **without** `assetPolicyId`, `assetName` and `vaultOrdinal`.
  The lane ordinal 1 is a constant of the script. Under the D14 layout, the exit delegate's hash is
  appended last.
- Every 059 rule (V1–V13) applies with two readings: "the vault's asset" means the transaction's
  lane asset, and "the pinned `VaultId`" means that lane's `laneId`, except where V19–V25 say
  otherwise.

*(r2, F6)* **Redeemers.** The constructor indexes and leading fields of `AssetVaultValidator`'s
redeemers are kept, so the existing off-chain readers keep working (the payout observer finds a
`BalanceExit` as constructor 7 with a 1–64-byte first field, `GatewayDatums.java:20,53-58`). `lane`
is appended **last**:

| Index | Redeemer | Fields |
|---|---|---|
| 0 | `Settle` | `claims, shardIndex, lane` |
| 1 | `Exit` | `exits, statusProof, shardIndex, lane` |
| 2 | `SweepExit` | as `AssetVaultValidator` (no lane; V20) |
| 3 | `AcceptCosigned` | `lane` |
| 4 | `AcceptProved` | `proofs, lane` |
| 5 | `RefundAbsent` | as `AssetVaultValidator` (no lane; V20) |
| 6 | `RefundUncredited` | as `AssetVaultValidator` (no lane; V20) |
| 7 | `BalanceExit` | `holderId, holderKeyHash, amount, vaultLovelace, recipient, proof, shardIndex, lane` |
| 8 | `Consolidate` | `lane` |
| 9 | `Follow` | none; never an action |
| 10 | `RefundReleased` | `proof` (no lane; V20) |

`lane` is `AssetId` as Plutus Data `Constr 0 [policyId: bytes, assetName: bytes]`. An action is any
redeemer with index 0–8 or 10. A non-lead vault input carries the identical redeemer or `Follow`
(059-V13).

### D4. Output shapes at the open address

| Output at the open address | Datum (Plutus Data) | Record shape code | Meaning |
|---|---|---|---|
| Deposit | `DepositDatumV1`, `Constr 0` (unchanged) | 0 | Its lane is `laneOf(value)`. Credit follows D7. |
| Lane continuation | `LaneContinuationV1 = Constr 4 [laneId: bytes(32), claimIds: list<bytes(32)>]`, at most 64 ids | 5 | Accepted custody of `laneId` if its value is lane-clean. Created by `Settle`, `Exit`, `Accept`, `BalanceExit`, `Consolidate`. Anyone may donate one. |
| Lane top-up | `LaneTopUpV1 = Constr 5 [laneId: bytes(32)]` | 6 | Operational lovelace of `laneId`. Lovelace only. Never credited. |
| Anything else | none, a datum hash, any other datum, including `VaultContinuationV1` (1), `FloorTopUpV1` (2) and `MigrationInV1` (3) | 4 (`OTHER`) | Unattributed. Never accepted at the open vault. |

- **Lane-clean value:** lovelace, plus optionally a positive quantity of the lane asset, and nothing
  else.
- **Accepted custody of lane L:** a `LaneContinuationV1(L, _)` output with a lane-clean value for L,
  or a `LaneTopUpV1(L)` output holding lovelace alone.
  *(r9)* `L` is whatever 32-byte id the datum names, listed or not, including `OpenVaultId`. A
  lovelace-only output whose datum names an id that never becomes a listed lane is therefore custody of
  that id: no payout can spend it and no sweep may take it. It is a stranded donation, the same class
  059-D8f accepts for donated top-ups, and it is never a liability. This replaces 059-V10's acceptance rule for
  the open vault, including in 059-I32's sweep exclusion ("accepted custody of the lane its own datum
  names").
- The lane is bound by the **datum**, not inferred from the value. A lane can hold zero tokens and
  still owe min-ADA credit (059-D11 credit-only withdrawals), so a lovelace-only continuation must
  still belong to exactly one lane. Without the binding, lovelace-only UTxOs would form one pool
  that any lane could drain with credit-only claims, and an exit-mode `Consolidate` could move it
  into one lane's token UTxO.
- The disjointness rule of 059-V7 holds: a vault spend creates exactly one output at the open
  address, its continuation, so a deposit-shaped output never comes from a vault spend.

**Rules (on chain).** *(r2, OV-06: stated per redeemer.)*

- **V19 — one lane per transaction.** For the redeemers that carry `lane`, the script requires a
  28-byte policy, computes `laneId(lane)`, and requires exactly one output at the open address, the
  continuation, with datum `LaneContinuationV1(laneId, ids)` and a lane-clean value. Per redeemer:

  | Redeemer | Spent open-vault inputs | Lane binding of proofs and claims |
  |---|---|---|
  | `Settle` | accepted custody of the lane | Each claim's quantity is of the lane asset (V5). A `Settle` claim carries no lane, so the binding of each claim to the lane is the D12 body check. |
  | `Exit` | accepted custody of the lane | Each claim leaf names `laneId` (059-V2 vault binding). The status leaf stays the one pinned domain key. |
  | `BalanceExit` | accepted custody of the lane | The exit leaf names `laneId` (D16). |
  | `AcceptCosigned` | deposit-shaped, `laneOf(value) == laneId` | Members sign only for deposits of that lane `CREDITED` at or below the anchor height (D12). |
  | `AcceptProved` | deposit-shaped, `laneOf(value) == laneId` | Each proof is `deposit/<DepositId> = CREDITED` with `DepositId` from `laneId`. |
  | `Consolidate` (`EXIT`) | accepted custody of the lane, two or more | none |

  A transaction can therefore never take value from two lanes, and never put one lane's value into
  another lane's continuation.
- **V20 — value-derived lanes for refunds and sweeps.** `RefundAbsent`, `RefundUncredited`,
  `RefundReleased` and `SweepExit` take no lane from the redeemer. They compute the id from the one
  spent input as `laneOf(value)`. A redeemer-chosen lane would let a refunder prove the absence of
  `deposit/<DepositId>` under a lane where that id was never written, and refund a credited deposit.
- **V21 — no foreign shapes.** The open vault never accepts `VaultContinuationV1`, `FloorTopUpV1` or
  `MigrationInV1` custody, and never creates them.
- **V22 — `RefundReleased` (`NORMAL`).** One deposit-shaped input and nothing else from the vault:
  - an inclusion proof, under the referenced anchor's root (059-V1), of `deposit/<DepositId>` with
    status `UNCREDITED` **and** reason `RELEASED`, where `DepositId` uses `laneOf(value)` (V20);
  - output 0 pays `DepositDatumV1.refundAddress` exactly the input's native assets and **at least** its
    lovelace *(r4, OV-17)*;
  - `refundKeyHash` is in `extraSignatories`;
  - no other script input, no shard input, no output with the vault's payment credential.

  It needs no exit delay, no status leaf and no nullifier: the record is terminal (D10) and the L1
  outpoint is spent once. In `EXIT` the existing `RefundUncredited` covers released deposits,
  because their status is `UNCREDITED`.
- **V23 — floor per lane, on payouts only.** *(r2, OV-11)* The 059-V6 floor (`out` lovelace ≥
  `continuationFloor`) applies to the continuation of `Settle`, `Exit` and `BalanceExit`. `Accept`
  and `Consolidate` have no floor, as in 059-D8f and `AssetVaultValidator.java:577-583`.
- **V25 — lovelace may be added, never taken** *(r4, OV-17)*. In the open vault, the continuation of
  `AcceptCosigned`, `AcceptProved` and `Consolidate` holds exactly the inputs' native assets and **at
  least** their lovelace; the output 0 of `RefundReleased`, `RefundUncredited` and `RefundAbsent`
  pays exactly the input's native assets and at least its lovelace (the 059-D8d sweep convention).
  The extra lovelace comes from non-script inputs. *Why:* a deposit made at one L1 byte price may need
  more lovelace as an output at a higher price. An exact merge or refund could then never be built,
  and the deposit, credited (no refund) or released (no accept), would be stranded. Extra lovelace in
  a continuation is surplus, never a liability.
- **V24 — the exit delegate (D14 layout only).** *(r3, OV-02)* If the D14 layout is used, the
  delegation rule is the native one stated in D14, not 061-D2's (which binds a custody **withdraw**
  script). The delegate follows 061-D2's handler table and reward-balance rule.

### D5. Observers

*(r2, F1, OV-04, OV-11)* All three gateway observers stay pure functions of the L1 block. None reads
ledger state, and listing never changes their settings (I51).

- **Settings.** `asset-vault-deposit-v1`, `asset-vault-payout-v1` and `asset-shard-bootstrap-v1`
  each take an optional `open-vault` block: the open vault's script hash, address, shard thread
  policy and shard address, and the backend. The block is part of each observer's
  `consensusIdentity`. When it is absent, the identity bytes are exactly today's (G5).
- **Deposit observer.** For each phase-2-valid output at the open address it emits one observation
  with the new claim schema `OpenDepositClaimV1`, unless the output is a lane continuation with a
  lane-clean value (custody, skipped as today at `AssetVaultDepositObserver.java:136-138`). The v1
  claim stays byte for byte for dedicated vaults, as 061-D6 kept it for CIP-113. The new claim
  carries:
  - `DepositId` and its id: the **datum's** `laneId` for a lovelace-only lane top-up, and
    `laneOf(value)` for every other output, including a lane top-up or continuation look-alike that
    carries a token *(r3, F18, OV-16)*;
  - the sole native asset `(policy, name)`, or none;
  - the outpoint and the shape (D4);
  - the decoded beneficiary and refund address, or a `MALFORMED` reason;
  - the bounded value summary: the sole asset's quantity, lovelace, the native asset count, and
    `blake2b-256` of the full value CBOR.
- **Payout observer.** It watches the open vault's shard set from its genesis pins. *(r3, F15,
  F16, OV-13, OV-15)* For each transaction that spends an open-vault shard it reports, as today
  (`AssetVaultPayoutObserver.java:152-166`):
  - the paid ids from the continuation datum (`LaneContinuationV1.claimIds`), or, for `SweepExit`,
    the claim id of output 0's `SweepPaidV1`. It never guesses which spend redeemer is the shard's;
  - the `laneId` from the continuation datum (`Settle`, `Exit`, `BalanceExit`); for `SweepExit`,
    `laneOf(output 0 value)` (output 0 carries exactly the outpoint's native assets, so this is the
    spent input's id);
  - per payout output: its lovelace, and the **lane quantity**: the quantity of the one asset `a` in
    that output with `laneId(a)` equal to the continuation's `laneId`, or 0 if none. The observer
    hashes each native asset of the output to find it, so extra tokens in a payout output (which
    059-V5 allows: the script checks only the lane asset's quantity) never hide the lane quantity.

  `PayoutConfirmation`, during ledger application, *(r5, OV-15)* first dispatches on the
  authenticated payout form. Only a spend of a thread-authenticated open-vault shard produces an
  observation, so a donated output never reaches these rules.
  - **Sweep form** (output 0 carries `SweepPaidV1`): it confirms the claim id against the reserved
    governed claim, its value-derived scope (`laneOf(output 0 value)`, which may be `OpenVaultId` or an
    unlisted lane, D11) and its committed sweep value, with no registry lookup.
  - **Balance-exit form** *(r6, OV-20)* (a `BalanceExit`, recognised as today, `GatewayDatums.java:53-58`
    and `PayoutConfirmation.java:289-294`): the inserted id is an escape nullifier, never a claim id. It
    takes the existing redemption branch: it checks that the nullifier is
    `blake2b-256("escape\0" ‖ laneId ‖ holderId)` for the reported `laneId`, records the redemption once,
    and never looks the id up as a claim.
  - **Ordinary form** (a `LaneContinuationV1` continuation of `Settle` or `Exit`):
    - *(r4, OV-19)* it resolves the paid ids **before** the lane: if any paid id is a known claim
      whose `vaultId` differs from the reported `laneId`, or the `laneId` has no registry entry while a
      paid id is a known claim, it records `PAID_MISMATCH(WRONG_VAULT)` and applies the existing halt
      rule;
    - only when no paid id is known and the `laneId` is unlisted is the observation `IGNORED`;
    - otherwise it confirms the claims by id, resolving `laneId` to its registry entry and comparing
      each claim's quantity with the reported lane quantity.
- **Shard-bootstrap observer.** It verifies the open vault's 16 shard outputs once, as for any vault.
  *(r3, OV-14)* Unlike today's dedicated vaults (§15), the ledger consumes this observation for the
  open vault: it is part of the credit gate (D6).
- **Exit-mode observer.** *(r3, OV-03)* `asset-exit-mode-v1` (059-D8g §3) is a prerequisite of the
  open vault: a genesis with an open vault must also configure it, and OV1 builds it if it is still
  missing (§15). It reports the domain's exit-mode thread moving to `EXIT`, from the genesis pins.
- *(r5, F24)* **All four are required.** Genesis validation refuses an open vault unless the
  shard-bootstrap, anchor (`asset-anchor-v1`) and exit-mode observers are configured next to the deposit
  and payout observers, because the credit gate (D6) and the freeze (D16) read their facts.

### D6. Governed listing: `ASSET_REGISTER` (decided by the maintainer)

- **Command.** Governed action 6 of `PaymentsGovernanceV1`: `[6, asset, ticker, decimals]`. It rides
  the governance topic and the threshold rules of 059-D14 like every other governed command. It fits
  `MAX_COMMAND_BYTES` (256).
- **Applied only if all hold:**
  1. the genesis configured an open vault;
  2. `asset` has a 28-byte policy (no ADA);
  3. neither `vaultId(asset, 0)` nor `laneId(asset)` has a registry entry (I29);
  4. the lane count is below `open-vault.max-lanes`;
  5. the asset's policy is not the policy of any registry entry with CIP-113 custody (061-D1);
  6. `ticker` is 1–16 printable ASCII characters without spaces (0x21–0x7E) and equals no existing
     entry's ticker, ignoring ASCII case (only `A`–`Z` fold) *(r7)*; `decimals` is 0–19;
  7. the domain status is not `HALTED`.

  Otherwise the command is decided as **refused**, with the reason in its `DecisionV1` history
  record, and nothing else changes.
- **Effect.** It writes one registry entry: `RegistryEntryV1(laneId, asset, openVaultScriptHash,
  openVaultAddress, ACTIVE, activeFromSlot = 0, addedAtHeight = height, ticker, decimals)`, with
  no custody field, and appends `laneId` to `ap/lanes`.
- **Never changes an existing entry.** Lane identity is the asset itself. There is no command that
  rebinds a lane's asset, script or address, and no unlisting.
- *(r2, OV-08, F4, F5)* **Status of a lane.** Lanes use `ASSET_STATUS` and the native lifecycle
  statuses (`ACTIVE`, `DEPOSITS_PAUSED`, `TRANSFERS_PAUSED`, `WIND_DOWN`, `RETIRED`). `ASSET_HOLD` and
  `ASSET_RESUME` stay CIP-113 only. A governed command's submission check
  (`AssetPaymentsStateMachine.java:227-251`) becomes structural for its vault id; whether the id
  names a registry entry is decided in `apply()` against committed state, which `PaymentsGovernance`
  already reads (`PaymentsGovernance.java:230-234`). So a lane listed after genesis can be braked.
- *(r2, OV-01; r3, OV-01, F17, OV-14)* **The credit gate.** A listed lane is **creditable** only
  when all of these hold; until then deposits to it are held (D7) and `CLAIM_DEPOSIT` is refused.
  This applies to genesis lanes too.
  1. **Funded.** `ap/lane-floor/<laneId>` holds the lovelace of every finalized lovelace-only
     `LaneTopUpV1(laneId)` observation (D7), and that sum is at least `open-vault.continuation-floor`.
     A top-up sent before the listing counts, so an operator can fund a lane before governance lists
     it.
  2. **Bootstrapped.** The ledger has committed a successful `asset-shard-bootstrap-v1` observation
     of all 16 open-vault shards. One gate serves every lane. The observation carries `OpenVaultId`
     as its vault id and `eventOrdinal` 16 (dedicated vaults use 0–15) *(r4, F21)*. Genesis
     validation and the doctor check that the bootstrap transaction lies at or after the observers'
     start point, so its observation is emitted *(r4, F22)*.
  3. **Anchored.** *(r4, OV-18)* The 059-D8b deposit gate holds: the ledger has committed a stable
     `asset-anchor-v1` bootstrap and the first verified advance carrying the approved initial
     members. At `a51ef587` the ledger does not read these facts for dedicated vaults either (§15);
     OV1 adds that consumption for the open vault's gate.
  4. **Enabled.** The lane's status has deposits enabled.

  **The floor is a genesis value.** `open-vault.continuation-floor` is a setting of the open-vault
  block, stored in the domain record, so the gate is consensus logic with one value on every node.
  Node startup checks it against the `continuationFloor` parameter of the pinned open-vault script.
  Genesis validation requires it to be at least the min-UTxO of the largest **last-holder**
  continuation: `LaneContinuationV1(laneId, [one 32-byte id])` holding lovelace and one lane asset with
  a 32-byte name, at `open-vault.coins-per-utxo-byte-bound` (a genesis setting, default 6,465: 1.5 ×
  today's 4,310 lovelace per byte, because protocol parameters are not consensus state, the reason
  059-D11 r20 gives for `min-queued-vault-lovelace`). The doctor warns when the L1 parameter exceeds
  the bound. Larger continuations (many paid ids) only shrink batches; a batch of one always fits.

  *Why.* In `EXIT`, a `BalanceExit` or a one-claim `Exit` must leave a continuation of at least the
  floor (V23) that is also a valid L1 output, and its lovelace equation (059-V6) cannot take the
  difference from a fee input. A lane whose liabilities were anchored before such a floor, or before
  its shards existed, could leave its last holder unable to exit without a donation, or route an exit
  to a shard that does not exist.
- **Genesis lanes.** The genesis may list initial lanes (`open-vault.lanes.N.asset`, `ticker`,
  `decimals`, `status`). The same checks apply at genesis validation.
- **New state** (all in the authenticated root, and only when an open vault is configured):
  - `ap/lanes` → the ordered list of listed lane ids, bounded by `max-lanes`;
  - `ap/lane-floor/<laneId>` → the lane's recorded top-up lovelace (D6 floor gate);
  - `ap/held/<AccountId>` → the account's held index (D7).
- **Loops over vaults.** *(r2, F3, F13)* Every per-vault loop iterates the dedicated vaults and then
  `ap/lanes`:
  - the backlog and views;
  - `ROTATE_OWNER`, which rewrites the holder key in the account's exit leaf of every dedicated vault
    and every lane, at a cost of up to `max-lanes` extra leaf writes per rotation;
  - the settlement flush. Here the ledger keeps a bounded set of non-empty `(id, shard)` queues,
    `ap/active-queues`, so the per-block reads scale with the queues that hold work rather than with
    the lane count. The flush visits that set in a deterministic round-robin from a stored cursor,
    so later lanes are not starved by effect-limit refusals.
- **Bounds.** `open-vault.max-lanes` is a genesis setting, default 64, at most 256.

### D7. Deposits at the open vault

`DepositAdmission` gains an open-vault path. It decides with the registry as committed at the height
the observation is applied. *(r2, OV-05)* A deposit that landed on L1 before a listing but whose
observation is applied after it is therefore credited directly. That is deterministic on every node
and is what the depositor asked for.

For an output at the open address:

| Case | Record (under the id `laneOf(value)`, or the datum's `laneId` for a top-up) |
|---|---|
| Deposit-shaped, datum valid (below), one native asset, lane listed and creditable (D6 gate) | `CREDITED`, exactly as 059-D6 (the lovelace becomes the min-ADA credit of the lane) |
| Same, lane listed but deposits paused | `UNCREDITED(DEPOSITS_PAUSED)`, as today |
| Same, lane listed and enabled but not yet funded or bootstrapped, or lane **not listed** | `UNCREDITED(PENDING_LISTING)`, a **held** deposit (new reason 16) |
| Same, but the asset has a dedicated vault (it can never be listed, I29) | `UNCREDITED(DEDICATED_ASSET)` (new reason 19) |
| Same, but the credit is refused by the counter checks (`refuseCredit`: unknown beneficiary, balance overflow) | `UNCREDITED(UNKNOWN_BENEFICIARY)` or `UNCREDITED(BALANCE_OVERFLOW)`, as today |
| Deposit-shaped, datum valid, lovelace only | `UNCREDITED(NOT_A_TOKEN)` under `OpenVaultId` (new reason 18) |
| Deposit-shaped, datum valid, two or more native assets | `UNCREDITED(MIXED_ASSETS)` under `OpenVaultId` |
| Deposit-shaped, datum malformed or refund address not payable (below) | `UNCREDITED(DATUM_MALFORMED)`, as today: governed sweep in `NORMAL`. *(r8)* In `EXIT`, where governed sweeps never run, `RefundUncredited` may refund it if its refund address and refund key are valid (only its beneficiary was malformed): that pays the depositor's own address, signed by its own key, and is the only way the value is not stranded. |
| Lane top-up (lovelace only) | `OPERATIONAL` under its datum's `laneId`, listed or not; its lovelace is added to `ap/lane-floor/<laneId>` |
| Anything else, including a lane top-up or continuation look-alike carrying a token | `UNATTRIBUTED` under `laneOf(value)`, as today; sweepable (D11) |

- *(r2, OV-09; r3, F19; r4, OV-09 reopened)* **A payable refund address.** For **every** open-vault
  deposit, the datum is valid only if `refundAddress` is a payment-bearing Shelley address (header
  types 0–7, pointers in canonical form; never a reward address) of the domain's network id whose
  payment credential is not the open vault's script hash, and `refundKeyHash` is 28 bytes *(r5, F23)*.
  Otherwise the deposit is `UNCREDITED(DATUM_MALFORMED)` and takes the governed-sweep path. A credited
  deposit also needs a payable refund address: if exit mode freezes at a root before its credit, its
  only recovery is `RefundAbsent`, which pays that address. r3's exemption for deposits credited at
  admission is withdrawn. *Trade-off:* a depositor who names an unpayable refund address loses the
  credit and waits for a governed sweep. Builders and the client never produce such a datum.
- A held deposit is unattributed custody in the counters (059-D15). It is not a liability of any
  lane, because it has not been credited.
- **Held index.** Every `PENDING_LISTING` record is appended to the beneficiary's `ap/held/<AccountId>`
  with its `DepositId`, lane id and `AssetId` (the deposit record has no asset), at most 32 entries.
  Beyond that the deposit is still recorded and still claimable; it is only missing from the index.
  A client finds it by outpoint through the existing deposit route
  (`vaults/{vault_id}/deposits/{tx_id}/{output_index}`, `AssetPaymentsDomainApi.java:98`), with
  `vault_id = laneOf(value)`. Claiming or releasing removes the entry.

### D8. `CLAIM_DEPOSIT` (decided by the maintainer)

- **Command.** A user command, owner-signed (059-D13), never carried by a session grant:
  `CLAIM_DEPOSIT(depositId)`.
- **Applied only if all hold:**
  - the ledger has not recorded exit mode (D16);
  - `deposit/<depositId>` exists with status `UNCREDITED` and reason `PENDING_LISTING`;
  - its beneficiary is the signer's account;
  - its id is a listed lane that is creditable (D6 gate: funded, bootstrapped, anchored, enabled);
  - the credit passes the same counter checks as a deposit credit (`refuseCredit`).
- **Effect**, in one transition:
  - the record is rewritten with status `CREDITED`, reason `NONE`, `credited_amount =
    registered_quantity`, `credited_lovelace = lovelace`, and `height` = **the claim's height**;
  - the account is credited exactly as 059-D6 would have credited the deposit (amount and min-ADA
    credit of that lane);
  - the held-index entry is removed.
- Listing does not credit held deposits by itself (maintainer decision). The client offers one
  click per held deposit (D13).

### D9. `RELEASE_DEPOSIT`

- **Command.** Owner-signed, never by session: `RELEASE_DEPOSIT(depositId)`.
- **Applied only if all hold:** the ledger has not recorded exit mode; the record exists with status
  `UNCREDITED`; its id is a lane id or `OpenVaultId` (an open-vault record); its beneficiary is the
  signer's account; and its reason is **releasable**: `PENDING_LISTING`, `DEDICATED_ASSET`,
  `NOT_A_TOKEN`, `MIXED_ASSETS`, `DEPOSITS_PAUSED`, `UNKNOWN_BENEFICIARY` or `BALANCE_OVERFLOW`.
  *(r2, F11)* For `UNKNOWN_BENEFICIARY`, the owner first registers the account.
- **Effect:** the reason becomes `RELEASED` (new reason 17), the status stays `UNCREDITED`, `height`
  becomes the release height, and any held-index entry is removed.
- The refund itself is an L1 transaction with `RefundReleased` (V22), signed by the deposit's
  `refundKeyHash`, once an anchor covers the release. It pays the datum's refund address, which the
  depositor fixed when depositing; the beneficiary cannot redirect it.
- *(r2, OV-07)* **Retirement.** Held deposits do not block a lane's `RETIRED` status. Once a lane is
  `WIND_DOWN` or `RETIRED`, `CLAIM_DEPOSIT` is refused (deposits disabled), and its held deposits stay
  releasable. The 059-D14 "zero unresolved deposits" condition counts only records that could still
  become liabilities of the lane, and a held deposit of a lane that no longer accepts deposits cannot.

### D10. Amendment to 059-D6 and 059-D8f: two one-way record transitions

ADR-059 says deposit records are written once and never change. For open-vault records only, this
ADR allows exactly two transitions, both terminal:

| From | To | By |
|---|---|---|
| `UNCREDITED(PENDING_LISTING)` | `CREDITED` | `CLAIM_DEPOSIT` |
| `UNCREDITED(r)`, `r` releasable (D9) | `UNCREDITED(RELEASED)` | `RELEASE_DEPOSIT` |

No other transition exists: `CREDITED` and `UNCREDITED(RELEASED)` never change, and
`UNCREDITED(PENDING_LISTING)` can take only one of the two. Dedicated-vault records stay
write-once.

**Why this cannot pay twice.** Each L1 path that spends a deposit outpoint checks one record value:

| Path | Requires | Under |
|---|---|---|
| `AcceptCosigned` | `CREDITED` at or below the anchor height (members' check) | live state |
| `AcceptProved` | `CREDITED` | an anchor root, or `frozenRoot` |
| `RefundReleased` | `UNCREDITED(RELEASED)` | an anchor root |
| `RefundUncredited` (`EXIT`) | `UNCREDITED(_)` | `frozenRoot` |
| `RefundAbsent` (`EXIT`) | absent | `frozenRoot` |
| `SweepExit` | a governed sweep claim, only for an outpoint D11 makes eligible (its record is `UNCREDITED(DATUM_MALFORMED)` or `UNATTRIBUTED`, which includes a decodable datum that fails D7's refund-address rule) | an anchor root |

- `CREDITED` and `UNCREDITED(RELEASED)` are terminal and exclusive. So for any two roots of the same
  chain, a proof of one excludes a proof of the other: no deposit is both accepted into custody and
  refunded through `RefundReleased`.
- In `EXIT`, every proof uses `frozenRoot`, where the record has one value. If it is `CREDITED`,
  the credit is inside an exit leaf or claim, and the refunds fail. If it is `UNCREDITED`, no exit
  leaf includes it, and only the refunds can spend it.
- *(r2, OV-03)* **Credits after the freeze.** A `CLAIM_DEPOSIT` applied after the last anchor but
  before the ledger records exit mode is not in `frozenRoot`. It cannot be paid on L1: in `EXIT`
  every payout proves against `frozenRoot`, and `Settle` and co-signed `Accept` are rejected
  (059-D8g §4). The deposit is refunded from its own UTxO through `RefundUncredited`. So I52 is
  stated at the frozen root, and D8, D9 refuse once the freeze is recorded.
- Whatever the proofs, the outpoint is spent at most once on L1.
- **The credit height.** `CLAIM_DEPOSIT` sets the record's `height` to the claim's height. Members
  and the owner sign `AcceptCosigned` only for records `CREDITED` at or below the referenced anchor's
  height (059-D8f; `DepositAcceptor.java:237-238`, `AcceptBodyCheck.java:168`). Without the rewrite, a
  deposit observed long ago but claimed after the anchor would look anchored. Members could then merge
  it into custody while the anchored root still shows it held. An exit frozen at that root would find
  no deposit UTxO to refund, and no exit leaf with the credit: the depositor would lose it.
- *(r2, F14)* The relayer delay of a proved `Accept` (059-D8f r22) counts from the credit for a
  claimed record, not from the L1 slot (`DepositAcceptor.java:239`), so a relayer does not race the
  owner on a deposit that was claimed long after it landed.

### D11. Sweeps at the open vault

- `SweepExit` works as in 059-D8d, with the id from `laneOf(value)` (V20). The ledger does not
  create sweep claims today, so this changes no behaviour in v1.
- *(r2, OV-12, F9; r3, OV-16)* **What a future governed sweep may target at the open vault:** only an
  outpoint whose record is `UNCREDITED(DATUM_MALFORMED)` or `UNATTRIBUTED`. Never a deposit with a
  valid datum (every such record is credited, held or releasable; a datum that decodes but fails D7's
  refund-address rule is `DATUM_MALFORMED`, so it is eligible) *(r6, OV-21)*, never an output that D4 accepts as
  custody (judged on datum **and** value, the one predicate 059-V10 and 059-I32 use, so a token-bearing
  lane top-up look-alike stays sweepable), and never an outpoint with no record. Otherwise a sweep could
  race a claim or a refund (I52). A sweep's id is `laneOf(value)` on both sides (V20, D5).

### D12. Off-chain settlement

- **Lanes come from committed state.** The executor, acceptor, exit relayer and reconciliation read
  the listed lanes from the committed registry. Their per-lane pins (`VaultPins`) are derived at
  runtime: the open vault's pins with the lane asset and `laneId`. Node settings list only the open
  vault. Observers never do this (D5).
- **One executor scope per open vault** (`asset-settlement/<OpenVaultId>`). Batches are per
  `(lane, shard)`. Because the lanes share shard UTxOs, the executor serialises submissions per
  shard, not per lane.
- **Shard mirrors are per shard set.** The mirror of an open-vault shard is the union of the paid
  ids of every lane. A per-lane mirror would build wrong exclusion proofs and roots.
- **Ledger queues** are keyed `(laneId, shard)` and flushed through `ap/active-queues` (D6).
- **Body check** (059-D8h), per redeemer *(r2, OV-06, F7)*:
  - `Settle`: every input is accepted custody of `redeemer.lane`; every claim's committed leaf has
    `vaultId == laneId(redeemer.lane)`, kind `USER_WITHDRAWAL`, and the other 059-D8h checks; the
    continuation is `LaneContinuationV1(laneId, ids)` with the paid ids.
  - `AcceptCosigned`: every input is deposit-shaped with `laneOf(value) == laneId(redeemer.lane)`,
    and its record is `CREDITED` at or below the anchor height. *(r5, OV-17)* The continuation holds
    exactly the inputs' native assets and **at least** their lovelace (V25), and every other input is
    a non-script input of the builder. This replaces the dedicated vaults' exact-value comparison
    (`AcceptBodyCheck.java:187-195`) for the open vault.
  - A member resolves every input and refuses anything else.
- **Acceptor and refund builders:** `Accept` batches only deposits of one lane. *(r5, OV-17)* When the
  continuation (or a refund output) needs more lovelace than its vault inputs hold at the current L1
  byte price, the builder adds the shortfall from its fee wallet as a non-script input, keeping the
  native assets exact (V25). It never fails for that reason, as `AcceptTxBuilder.java:219-229` does
  today for dedicated vaults.
- **Floor:** to fund a lane (D6 credit gate), the owner posts one lovelace-only `LaneTopUpV1(laneId)`
  of at least `open-vault.continuation-floor` from its fee wallet, before or after the listing. It is operational ADA,
  recoverable only by `SWEEP_OPERATIONAL`.
- *(r2, OV-10)* **Reconciliation** (059-D15) runs per lane with the D16 backing definition: the
  lane's accepted custody plus every live `CREDITED` deposit UTxO of the lane not yet accepted. One
  open-vault bucket holds held, released, malformed and unattributed outputs; claiming moves a
  deposit's value from that bucket to its lane.
- **Payout observer:** see D5. It is not a committed-state reader.

### D13. Domain API and client

- `info` lists dedicated vaults and lanes. Each entry gains `kind` (`DEDICATED` or `LANE`),
  `listing` (`GENESIS`, or `GOVERNED` with its height) and, for a lane, `funded`. An `openVault`
  block gives the address, `OpenVaultId`, `maxLanes` and the lane count. The view decoders' 16-vault
  cap (`PaymentsViewQueries.java:252,277`) becomes the dedicated count plus `max-lanes`.
- Deposit instructions by asset: for a listed, funded lane they are a normal deposit to the open
  address. For an unlisted token the response says the deposit will be held until governance lists
  it, and can be released for refund. For an asset with a dedicated vault it points to that vault.
- The account view lists held deposits from `ap/held/<AccountId>`, with the token, and **Claim**
  (when the lane is listed, funded and enabled) and **Release** actions.
- The client shows the policy id and the listing source next to every ticker, and never identifies a
  lane by ticker alone.
- *(r13; r14)* **Trust model of the reference client.** Nodes are permissioned, and each
  organization runs its own node and client pair: a client connects only to its own organization's
  trusted node, never to another organization's. The client therefore trusts its configured node for what it
  displays: it verifies records through that node's proof verifier against that node's committed root,
  and renders the node's recovery guidance. It is not a trustless light client. What the user signs is
  bound locally: the deposit transaction is checked against the request, and the deposit id of a claim
  or release is recomputed from the reviewed outpoint. Stronger display integrity against a dishonest
  node is follow-up work listed in the client README. What never depends on any node or operator is the
  user's way out: funds can always leave through the trustless paths (permissionless `Exit` after the
  delay, and in exit mode `BalanceExit`, `RefundUncredited` and `RefundAbsent` against the frozen
  root, D16), so a user's funds are never locked forever.

### D14. Script size and budget

- **Gate.** Each backend's applied open-vault script must be at most 15,500 bytes (the guard of
  `GatewayBudgetTest`), and the `Settle` and `Exit` batch sizes of 059-D8 must still fit, measured on
  the same 20,000-leaf state trie. `BUDGETS.md` records both backends.
- **Layout if a backend does not fit.** *(r2, OV-02; r3, OV-02)* Move the `EXIT`-only redeemers
  (`RefundAbsent`, `RefundUncredited`, `BalanceExit`, `Consolidate`) into an exit delegate `e`. It
  takes 061-D2's handler table and reward rule, with a **native** delegation rule, because here the
  custody script is a spend script, not a withdraw script:
  - `e` is a multi-purpose script: its `withdraw` handler runs the action, its `publish` handler
    accepts only `RegisterCredential`, and `spend` and every other purpose fail. Its credential is
    registered once at bootstrap. `e` is derived before the open vault, which takes `e`'s hash as its
    last parameter, so there is no cycle.
  - **Spend side.** For an action in `e`'s list, the open vault's lead input (059-V13) requires
    `Withdraw(Script(e))` among the withdrawals, with `e`'s redeemer equal to
    `DelegatedActionV1(openVaultScriptHash, its own redeemer)`, and then checks only V11 (the
    exit-mode thread is `EXIT`). No other withdrawal is allowed.
  - **Delegate side.** `e` reads `openVaultScriptHash` and the action from its redeemer, finds the
    transaction's inputs whose payment credential is that hash, requires that the lead one's spend
    redeemer equals the action (so the spend side ran and agrees), checks V11 itself, and runs the
    action's full rules over those inputs at the exact enterprise address. Run against a foreign hash,
    `e` only adds constraints to that script's transaction and authorizes nothing of this vault.
  - Neither script constrains the withdrawal's **amount** or destination, because Cardano requires a
    withdrawal to take the full reward balance and anyone can credit that balance. That balance is
    never custody, backing or liability (061-D2 r3).

  059-V8's "no withdrawals" becomes "exactly `e`'s withdrawal" for those actions. The choice is made
  at OV2 by measurement and applies to both backends.

### D15. Two backends; the smaller one is the default (decided by the maintainer)

- `open-vault-backend: aiken | julc` is a genesis setting and part of the pinned script identity,
  like 059-D8c's `shard-backend`. A node whose pinned open-vault hash is not the selected backend's
  script for its parameters fails startup.
- **Default:** whichever backend's applied script is smaller, measured at OV2 and recorded in
  `BUDGETS.md`. Aiken is expected to be smaller. Both stay selectable.
- **What ships is the compiled script.** As today, the build never runs the Aiken compiler: the
  blueprint `aiken/plutus.json` and the `META-INF/plutus/*.plutus.json` envelopes are the artifacts.
  A build check proves each envelope equals its blueprint validator, and `verifyAikenShard` (with the
  pinned toolchain) proves the blueprint is reproducible.
- The Aiken script reuses the project's Yano X libraries (`yano_x/codec`, `gateway_tx`, `anchor`,
  `state_proof`, `shard`) and MPF verification behind Yano X's own proof-shape checks, as the shard
  and the CIP-113 scripts do.
- **Differential suite.** Both backends run the same transaction corpus, positive and negative, and
  must return identical verdicts (I53).

### D16. Exit mode per lane

- **The ledger freeze.** *(r2, OV-03; r3, OV-03, F20)* On a finalized `asset-exit-mode-v1`
  observation the ledger records exit mode and refuses every intent, reservation and credit afterwards
  (059-D8g §3 table). At `a51ef587` neither the observer nor its consumer exists (§15). Both are
  prerequisites of the open vault and part of OV1 (D5): unit tests inject the observation, and OV5
  verifies that a real finalized L1 exit makes the running ledger refuse the next claim and release.
  D10's no-double-payment argument does not depend on the flag (L1 pays only from `frozenRoot`); the
  flag keeps the live ledger honest about what can still be paid.
- `BalanceExit` carries the lane and proves `ExitLeafV1(holderKeyHash, laneId, amount,
  vaultLovelace)` at `exitKeyPrefix ‖ laneId ‖ holderId`. Its escape nullifier is
  `blake2b-256("escape\0" ‖ laneId ‖ holderId)`, so one balance exits once per lane.
- `Consolidate` merges accepted custody of one lane only.
- `RefundUncredited` and `RefundAbsent` use the value-derived id (V20), so held, released, mixed and
  lovelace-only deposits are refundable in `EXIT`.
- **Solvency (059-I25) per lane.** The custody of lane L at the exit point is its accepted custody
  (D4) plus every `CREDITED` but unaccepted deposit UTxO with `laneOf(value) = L`. Datum binding and
  V19 make these sets disjoint across lanes, and no transaction moves value between them. The credit
  gate (D6) guarantees that a lane with liabilities in any root has a floor that covers a last-holder
  continuation and a bootstrapped shard set. So 059-D8g §6's
  argument holds lane by lane. Held, released and unattributed outputs are outside every lane's
  equation.
- **Reconciliation in exit mode** *(r11; r12)*. Once exit mode is established (the ledger has recorded
  the freeze, or the node's own L1 view has verified the exit-mode thread in `EXIT`), reconciliation
  reports `EXIT_MODE` with the raw custody of each address at one named L1 point (per asset unit and
  lovelace), without classifying it into lanes or deposits, and no shortfall verdict. An unknown mode
  suppresses every verdict. Exit
  mode is terminal and every payout proves against `frozenRoot`, so the verdict's only use (recommending
  `PAUSE`, 059-D15) no longer applies. This holds for dedicated vaults too.
- **Mass exit.** All lanes share 16 shards, so exit throughput across the open vault is one shard
  spend per shard per block for all lanes together. Dedicated vaults keep their own 16.

### D17. Trust label

Lanes carry the domain's trust label (`FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`), with the §3
`NORMAL`-mode censorship limit on held deposits stated. The registry entry's listing source
(`GENESIS`, or `GOVERNED` at a height) is display data. It never enters arithmetic or identity.

### D18. Forced release of a held deposit (r15; answers Q6, decided by the maintainer)

A held deposit leaves in `NORMAL` only through `RELEASE_DEPOSIT` (or a claim), an ordinary intent. Live
members could keep anchoring and never include it, and none of the exit-mode triggers would fire. The
maintainer's rule is that a user's funds are never locked, so a held deposit gets the forced path that
balances already have (059-D8g R1–R5), with **no script change**:

- **The request.** The beneficiary's owner mints an ordinary forced-inbox request (059-D8g R1) whose
  `ForcedWithdrawalV1.VaultId` field is the **`DepositId`** of the held deposit, `amount = ALL`, and any
  well-formed `recipient` (it is ignored). The inbox script already accepts this datum: it checks shape,
  bounds, `postedAtMs` and the requester's signature, not what the 32-byte field names. A `DepositId`
  never equals a vault or lane id (distinct `blake2b-256` tags, 059-D4), so the ledger can tell them apart.
- **Processing (059-D8g R3, extended).** For every finalized inbox observation whose `VaultId` field is
  not a vault or lane id, the ledger looks it up as a deposit and writes exactly one record:
  - `forced/<requestId> = RELEASED(DepositId)` when the deposit is an open-vault record that
    `RELEASE_DEPOSIT` would release (D9), and `requesterKeyHash` equals the beneficiary account's current
    owner credential; the deposit record then becomes `UNCREDITED(RELEASED)` exactly as D9 does;
  - otherwise `forced/<requestId> = REJECTED(reason)`: `UNKNOWN_VAULT` (no such deposit), `NOT_OWNER`,
    `NOT_RELEASABLE`, or `DOMAIN_FROZEN`; *(r17)* also `MALFORMED` (FR5).

  Like every forced request, it is processed even while `PAUSED`.
- **Escalation is unchanged.** If no record for the request is anchored by `forcedDeadlineMs`, trigger
  (b) lets anyone enter exit mode, where `RefundUncredited` returns the deposit to its refund address
  (D16). A released deposit is refunded in `NORMAL` by `RefundReleased` (V22).
- **Pruning (R4) and the burn (R2)** are unchanged; the requester's min-ADA comes back on the burn.
- **Who pays.** The request costs its author a fee and min-ADA until the burn, as for balances.
- *(r16, FR2, FR3)* **Request fields.** The datum's `AccountId` must equal the deposit record's
  beneficiary, and `requesterKeyHash` must be that account's owner: its current owner credential if the
  account is registered, or else the payment key whose account id (059-D13, kind 0) equals the beneficiary,
  so an unregistered beneficiary can still release without a censorable registration. Otherwise
  `REJECTED(NOT_OWNER)`. *(r17: a stake key matches too, FW3 below.)*
- *(r16, FR5)* An exact `amount` is `REJECTED(MALFORMED)`; the withdrawal checks (`INFEASIBLE_RECIPIENT`,
  `BELOW_MINIMUM`, `INSUFFICIENT_BALANCE`) do not apply to a release request.
- *(r16, FR6)* On a chain without an open vault the outcome stays `REJECTED(UNKNOWN_VAULT)` with no
  deposit lookup, so I55 holds.
- *(r16, FR4)* **Out of scope.** A deposit recorded `DATUM_MALFORMED` is not releasable: it leaves through a
  governed sweep in `NORMAL`, or `RefundUncredited` in exit mode when its refund fields are valid (D7).
- *(r17)* **Check order.** After 059-D8g R3's shared checks (`WRONG_DOMAIN`, `MALFORMED` for a request
  without a well-formed datum), a request whose `VaultId` names no registry entry is decided by the
  first that applies:
  1. `DOMAIN_FROZEN` (shared with R3): exit mode is recorded;
  2. `UNKNOWN_VAULT`: no deposit record exists under the id;
  3. `MALFORMED`: the request has an exact amount (FR5);
  4. `NOT_RELEASABLE`: the record is one `RELEASE_DEPOSIT` would refuse, either not `UNCREDITED` with a
     releasable reason, or not an open-vault record. This covers a deposit already `RELEASED`;
  5. `NOT_OWNER`: the datum's `AccountId` is not the beneficiary, or `requesterKeyHash` is not its owner;
  6. otherwise `RELEASED(DepositId)`.
- *(r17, FW3)* **Owner of an unregistered beneficiary.** This replaces r16's payment-key-only rule. If the
  beneficiary account is registered, the owner is its current owner credential. If it is unregistered,
  the owner is any key `k` for which the account id of `k` as a payment credential (059-D13, kind 0) or
  as a stake credential (kind 1) equals the beneficiary. A key can match only one way, because the kind
  is part of the id preimage.
- *(r17)* **The transition.** A release is the `RELEASE_DEPOSIT` transition itself (D9, D10): the same
  refusal function and the same `UNCREDITED(RELEASED)` rewrite at the release height, with the held-index
  entry removed. The record is then `RELEASED(DepositId)`.
- *(r17)* **Burns and other tokens.** R1 and R2 constrain only the inbox policy's tokens and the
  lovelace, so a request output may carry other tokens. The burn builder (`ForcedRequests.burn`)
  returns every such token to the requester together with the refunded lovelace.
- *(r17)* **Funding a request.** The requester funds and signs its mint alone, from its key's enterprise
  address (059-D8g R1). For an account whose credential is a stake key, that is the enterprise address
  whose payment credential is the stake key hash.
- *(r16, FR1; r17)* **Prerequisite.** D18 reuses 059-D8g R1–R5, whose observer (`asset-forced-withdrawal-v1`)
  and ledger processing (R3, R4) are ADR-059 M4a work. *(r17)* They are built, and `forced.*` is now
  required on every chain with an open vault or an exit-mode observer (059-D8g R5), so trigger (b) is
  never live without a ledger recording requests, and I58 holds on such a chain. What remains of M4a
  that bears on I58 is data availability: snapshot publication to external stores and the
  publish-before-anchoring check are not built. Until they are, the proofs that trigger (b) and the
  exit-mode refund need come from a node that still serves those heights (a pruning node keeps the
  frozen height, 059-D8g §7) or from the user's own saved file. The r16 rule stands: no deployment
  beyond devnet runs before M4a lands. The devnet forced-request drill, whose step F3 is a D18 release
  of a held deposit followed by `RefundReleased` on L1, passed on DevKit chain `ov-devkit-forced-1`.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I49 | No open-vault transaction moves value from one lane's custody to another lane, or pays an `Exit` claim, exit leaf or refund of one lane from another lane's custody. For `Settle`, the binding of each claim to its lane is the members' body check (D12). | D4, V19, V20, D12 |
| I50 | Lane ids, dedicated vault ids and `OpenVaultId` are pairwise distinct, and each `AssetId` has at most one registry entry (I29 kept). | D2, D6 |
| I51 | Listing never changes any observer's settings or identity, the consensus identity, or any existing registry entry. Every observer is a function of the L1 block alone. | D5, D6 |
| I52 | At the frozen root and on L1, an open-vault deposit is credited at most once, refunded at most once, and never both. `CREDITED` and `UNCREDITED(RELEASED)` are terminal; only `UNCREDITED(PENDING_LISTING)` can become `CREDITED`; no governed sweep targets a deposit with a valid datum. | D8, D9, D10, D11 |
| I53 | The julc and Aiken open-vault backends accept and reject exactly the same transactions. | D15 |
| I54 | A held deposit is never a liability of any lane, and is refundable in `EXIT` from its own UTxO. | D7, D16 |
| I55 | A chain without an open vault has byte-identical scripts, observer identities, settings digest, state keys and records to one built before this ADR. *(r11: the r10 exception is withdrawn.)* | D1, D2, D5 |
| I56 | A record credited by `CLAIM_DEPOSIT` carries the claim's height, so no co-signed `Accept` merges a deposit that the referenced anchor does not show as credited. | D10 |
| I57 | A lane credits nothing, by deposit or by claim, before finalized lane top-ups of at least `open-vault.continuation-floor` are recorded for it, the open vault's shard bootstrap is committed, and the 059-D8b anchor gate holds. That floor covers a last-holder exit continuation at the genesis byte-cost bound. | D6, D7, D8, D16 |
| I58 | *(r15; r16: once 059-M4a is built; r17: holds on every chain with an open vault, which requires `forced.*`, given the proofs of 059-D8g §7)* A held open-vault deposit (any releasable reason; not `DATUM_MALFORMED`) always has a path out that live members cannot block: a forced release request is either recorded (released, or rejected for a stated reason) or, after `forcedDeadlineMs`, lets anyone enter exit mode, where the deposit is refundable from its own UTxO. | D18, D16 |

## 7. Compatibility

- **Chains without an open vault:** no change (I55). `TRANSFER` resolves an asset by formula (D2), so
  no index is written.
- **Wire and records** (all additive):
  - new datums `LaneContinuationV1` (constructor 4) and `LaneTopUpV1` (constructor 5), and record
    shape codes 5 and 6;
  - the open-vault redeemer table (D3), with `RefundReleased` at index 10;
  - new claim schema `OpenDepositClaimV1` and the open-vault payout claim fields (D5);
  - new deposit reasons `PENDING_LISTING` (16), `RELEASED` (17), `NOT_A_TOKEN` (18) and
    `DEDICATED_ASSET` (19);
  - new governed action 6 and user commands `CLAIM_DEPOSIT` and `RELEASE_DEPOSIT`;
  - new state keys `ap/lanes`, `ap/lane-floor/`, `ap/held/`, `ap/active-queues` and the exit-mode
    freeze flag, written only when an open vault is configured (the freeze flag on every chain once
    exit mode is observed, as 059-D8g already requires);
  - `info` fields `kind`, `listing`, `funded` and `openVault`.

  The CDDL files and golden vectors grow additively.
- **Open-vault genesis settings:** the vault's pins and backend, `max-lanes`, `continuation-floor`,
  `coins-per-utxo-byte-bound`, and optional initial lanes. A genesis with an open vault must also
  configure the shard-bootstrap, anchor and exit-mode observers (D5).
- **Settings:** the "distinct script hashes" check (`AssetPaymentsSettings.java:205-207`) applies to
  dedicated vaults. Lanes share the open vault's hash by design.

**Amendments to ADR-059 and ADR-061** *(r2, F10)*. For the open vault only:

| Rule | Amended reading |
|---|---|
| 059-D6, 059-D8f "write-once records" | Two terminal transitions of open-vault records (D10). |
| 059-I1 "a deposit credit happens only for a finalized deposit observation" | Or for an owner-signed `CLAIM_DEPOSIT` of a finalized, held deposit observation, once (D8). |
| 059-I3 "liabilities change only by a deposit credit, a payout or a governed claim" | A `CLAIM_DEPOSIT` is a deposit credit, deferred (D8). |
| 059-V10, 059-I32 (one acceptance rule) | Accepted custody is lane-bound by datum (D4). |
| 059-I23 (`DepositId` from the outpoint) | And from `laneOf(value)` (V20). |
| 059-I25 (solvency per vault and unit) | Per lane (D16). |
| 059-D14 "zero unresolved deposits" before `RETIRED` | Held deposits of a lane that no longer accepts deposits are not counted (D9). |
| `PaymentsGovernance.java:42-45` "no deposit awaits a decision" | Held deposits await an owner decision, not a governance one. |
| 061-§2 non-goal "vaults that hold several assets" | Decided by this ADR for native tokens. CIP-113 vaults stay single-asset. |

## 8. Milestones

| ID | Scope | Entry | Exit criteria |
|---|---|---|---|
| OV1 | Contracts and ledger: ids and `laneOf`, new datums, shapes and reasons, `OpenDepositClaimV1`, open-vault admission (with refund-address validity), `ASSET_REGISTER`, the floor gate, `CLAIM_DEPOSIT`, `RELEASE_DEPOSIT`, the state keys, `TRANSFER` by formula, structural governance submission, lane loops (incl. `ROTATE_OWNER`), active queues, the exit-mode observer and freeze, shard-bootstrap and anchor-gate consumption, payout confirmation by `laneId` and sweep claim id, genesis settings (incl. `continuation-floor` and its byte-cost bound). | ADR accepted | Unit tests for every D6–D10 rule and refusal. Golden vectors for `laneId` and `OpenVaultId` computed by an independent implementation. Replay and root parity on two nodes. I50–I52, I55–I57. |
| OV2 | On chain: `OpenVaultValidator` and `open_vault.ak`, conformance per redeemer, the negative suite (§10), the differential suite, budgets, the D14 layout decision and the backend default. | OV1 codecs | Every §10 on-chain case passes on both backends with identical verdicts. Applied sizes and batch budgets recorded. I49, I53. |
| OV3 | Off chain: the three observers' `open-vault` blocks, executor, builders, body check, acceptor, exit relayer, reconciliation. | OV2 scripts | Unit tests per component. A two-lane `PayoutWorld` test with shared shards. |
| OV4 | Domain API and reference client. | OV1 | API tests. Client tests for held deposits, claim, release and listing display. |
| OV5 | Devnet. | OV3, OV4 | On Yaci DevKit with three nodes: genesis with ADA and USDM vaults plus an open vault; mint a new token after genesis; deposit it (held); list it by threshold; fund its floor; claim; transfer; withdraw to `PAID` through `Settle`; release and refund another deposit; one `Exit`; restart; identical roots on all nodes. Exit mode runs in a separate drill: trigger a real L1 exit, wait for its finalized observation, check that the next claim and release are refused, then a minimally funded lane's last holder exits in full with `BalanceExit` and a held deposit is refunded with `RefundUncredited`. |

## 9. Consequences

**Positive**
- New native tokens can be listed on a running chain by governance, with no restart, no observer
  change and no framework addition 7.
- Users never lose a deposit of an unlisted token: it is held, then credited or refunded.
- Dedicated vaults are untouched, so ADA and existing tokens keep their audited scripts and their
  own shards.

**Negative**
- A second custody script to review and audit, in two backends.
- All lanes share 16 shards, so lane throughput and mass-exit parallelism are lower than with
  dedicated vaults, and a body-check failure in `Settle` can burn another lane's nullifier.
- Each lane needs an operator-funded floor before it credits anything.
- Deposit records are no longer write-once in the open vault. D10 bounds this to two terminal
  transitions.
- Held deposits use ledger state until they are claimed or released, as unattributed outputs already
  do, and their `NORMAL`-mode release depends on members including the intent.

## 10. Verification

**Independent evidence.** `laneId` and `OpenVaultId` vectors are computed with an implementation
outside the code under test (for example Python `hashlib.blake2b` with `cbor2` canonical encoding).
The differential suite compares the two backends on every transaction below. Nothing is checked
against values the code under test produced.

**On-chain negative cases** (each must fail on both backends):
1. A `Settle` naming lane A that spends a lane-B continuation, a lane-B top-up, or a lovelace-only
   lane-B continuation.
2. A continuation whose datum names another lane, or whose value carries a second asset.
3. A payout whose quantity is of another asset; an `Exit` claim leaf that names another lane.
4. `VaultContinuationV1`, `FloorTopUpV1` or `MigrationInV1` custody at the open address.
5. A `RefundAbsent` whose deposit holds one asset, proving absence under `OpenVaultId` (or the
   reverse); a `RefundUncredited` of a credited deposit.
6. `RefundReleased` with a `PENDING_LISTING` or `CREDITED` record, with a record of another
   `DepositId`, without the refund key, with a second script input, with a shard input, with a
   changed native asset, or with less lovelace than the input (more is valid, V25).
7. `AcceptProved` of a held deposit (its record is not `CREDITED`), or mixing two lanes' deposits.
8. An exit-mode `Consolidate` across lanes; a `BalanceExit` for lane A against lane B custody.
9. A lane asset with an empty policy (an ADA lane).
10. A lane id built with ordinal 0, which equals a dedicated vault's id.
11. A `Settle`, `Exit` or `BalanceExit` whose continuation is below the floor; an `Accept` or
    `Consolidate` whose continuation changes a native asset quantity or holds less lovelace than its
    vault inputs (more is valid, V25).
12. Under the D14 layout: an `EXIT`-only action without `e`'s withdrawal, with a second withdrawal,
    with a `DelegatedActionV1` naming another script hash or another action, or a delegate
    registration that delegates; and the positive case of a withdrawal of a non-zero reward balance.
13. A payout output carrying an extra token next to the exact lane quantity (valid on chain; the
    ledger case below must confirm it).
14. V25: an `Accept`, `Consolidate` or refund that takes lovelace (fails), and one that adds lovelace
    from a non-script input (passes); a deposit made at 4,310 lovelace per byte accepted and refunded
    at the genesis bound, built by the open-vault builders and signed through the members' body check.

**Ledger cases:**
- `ASSET_REGISTER` refusals: no open vault, ADA, duplicate asset (dedicated or lane), cap reached,
  CIP-113 policy, ticker clash (ignoring case), bad decimals, `HALTED`. Each refusal leaves the
  root unchanged except the decision record.
- `ASSET_STATUS` on a lane listed after genesis: submission passes, `apply()` decides it.
- The credit gate: deposits and claims held until top-ups reach `continuation-floor` and the shard
  bootstrap is committed; a top-up before the listing counts; genesis rejects a floor below the
  last-holder continuation minimum; a token-bearing top-up look-alike is `UNATTRIBUTED` under
  `laneOf(value)`.
- Admission *(r5, OV-09)*: an unpayable refund address (another network, the open vault's own
  credential, a reward address) gives `UNCREDITED(DATUM_MALFORMED)` and zero credit, both in a
  creditable lane and in a lane that would otherwise hold the deposit.
- `CLAIM_DEPOSIT`: success; lane not listed; not funded; lane paused or `WIND_DOWN`; wrong signer;
  session-signed; after `RELEASE_DEPOSIT`; twice; after the exit-mode freeze; the record's height
  becomes the claim height.
- `RELEASE_DEPOSIT`: each releasable reason; after `CLAIM_DEPOSIT`; twice; after the freeze; a
  dedicated-vault record.
- Admission: refund address of the other network or of the open vault's credential is malformed; an
  observation delayed across a listing is credited; a dedicated-vault asset is `DEDICATED_ASSET`.
- The held index at 32 entries; claim by id beyond the index.
- `TRANSFER` resolved by formula for a dedicated vault and for a lane.
- `ROTATE_OWNER` rewrites the holder key in every lane's exit leaf.
- Payout confirmation of a lane payout, a credit-only payout, a payout output with an extra token,
  and a sweep confirmed by its `SweepPaidV1` id under `OpenVaultId`; an unknown `laneId` with no known
  paid id is ignored; a known claim paid under another or an unlisted lane is `WRONG_VAULT` and halts.
- The credit gate before and after the first verified anchor advance.
- Retirement of a lane with held deposits; release after retirement.
- Replay, rollback, restart and root parity across nodes.

**Off chain:** two lanes settling on the same shard one after another; union shard mirror;
body-check refusals for each V19 breach, including a `Settle` claim leaf of another lane;
reconciliation of a two-lane open vault with held, credited-unaccepted and unattributed outputs; the
three observers producing identical claims on two nodes at different ledger heights.

## 11. Risks

| Risk | Mitigation |
|---|---|
| The julc script exceeds the size guard. | D14 delegate layout; Aiken default if smaller (D15). |
| A lane rule missed in the members' body check (`Settle` proves nothing). | V19 is on chain where it can be; the body check is small, per redeemer (D12), and gets its own review (059-§12). |
| Shared-shard contention slows payouts for popular lanes. | Executor serialises per shard; a busy token can later move to a dedicated vault (Q4). |
| The two backends diverge. | Differential suite (I53) in every build. |
| Governance lists a look-alike. | Ticker uniqueness, policy id display, governed history (D6, D13). |
| Members censor a held deposit's claim or release. | Exit mode refunds it; Q6 asks for a forced-inbox release. |

## 12. Production and audit gates (in addition to 059-§12)

- An independent review of both open-vault backends against V19–V25 and D16.
- The differential suite and the §10 negative suite pass on the shipped envelopes.
- OV5 passes on a three-node devnet, including the exit drill.

## 13. Open questions

| ID | Question | Options | Lean |
|---|---|---|---|
| Q1 | Default and cap of `max-lanes`. | (a) 64 / 256; (b) 16 / 64. | (a): the lane list is one bounded value, and the flush uses active queues. |
| Q2 | Should dedicated vaults get `RELEASE_DEPOSIT` too (059-Q3)? | (a) later, with a dedicated-vault script change; (b) now. | (a): it would change shipped script hashes. |
| Q3 | Is ticker uniqueness enough against look-alikes? | (a) yes, plus policy display; (b) also pin an off-chain metadata hash in the listing. | (a) for v1. |
| Q4 | Can a busy lane move to a dedicated vault? | (a) through `MIGRATE` when 059-M4b lands; (b) never. | (a). |
| Q5 | Is `ASSET_REGISTER` allowed while `PAUSED`? | (a) yes (it moves no funds); (b) only `ACTIVE`. | (a). |
| Q6 | Should a held deposit have a censorship-resistant release in `NORMAL`? | (a) no: exit mode refunds it; (b) a forced-inbox release request. | **Decided (r15): (b)**, see D18. |

## 14. Alternatives considered

- **A literal wildcard: credit any token on first deposit.** Rejected by the maintainer: junk and
  look-alike tokens would become balances, and nothing would screen a hostile token.
- **Post-genesis dedicated vaults (059-M4b).** Kept for `MIGRATE`, but it needs framework
  addition 7 and a shard bootstrap per asset.
- **Deriving per-asset vault addresses from a template.** Not possible: each vault takes its own
  seeded shard policy id, so addresses cannot be derived, and every asset would need a bootstrap.
- **One open vault with the lane taken from the value only.** Rejected: lovelace-only custody would
  form a pool shared by all lanes (D4).
- **Crediting held deposits automatically on listing.** Rejected by the maintainer: the work per
  listing would be unbounded, or capped, and the cap could be filled by spam.
- **An ADA lane.** Rejected: it would change the ADA-vault value rules (`vaultLovelace = 0`) and make
  lovelace-only outputs ambiguous.
- **Making `AssetVaultValidator` lane-aware.** Rejected: it has 48 bytes of headroom, and any change
  alters every shipped native vault hash.
- *(r2)* **A stored asset index (`ap/asset/`).** Withdrawn: resolution by formula is enough under
  I29, and the index would change the state of chains without an open vault.
- *(r2)* **An L1 activation slot for listings** (so that a deposit landing before a listing stays
  held even if observed after it). Not adopted: admission is deterministic at the applied height,
  and crediting is the outcome the depositor asked for (D7).
- *(r2)* **On-chain lane binding of `Settle` claims** (recomputing `ClaimId` as `SweepExit` does).
  Not adopted: it costs redeemer bytes and execution in a script with little headroom, and the class
  of failure it closes is the one 059-D8 already accepts under the custody assumption.

## 15. Related findings (out of scope)

- Tokens received by transfer carry no min-ADA credit (059-Q19). Lanes inherit the same gap.
- No ledger path creates governed sweep claims yet (D11).
- The D8c shard-bootstrap gate and the D8b anchor gate are observed but not yet read by the payments
  ledger for dedicated vaults. The open vault reads both (D6).
- *(r4)* Dedicated vaults have OV-17's exact-merge and exact-refund exposure to an L1 byte-price rise.
  V25 fixes it for the open vault only, because changing the native vault changes its shipped hash.
- *(r2; r3)* No `asset-exit-mode-v1` observer is registered at `a51ef587`, and the payments ledger
  has no freeze, so 059-D8g's ledger freeze is not implemented for dedicated vaults either. OV1 builds
  both, as prerequisites of the open vault (D5, D16); they then serve dedicated vaults too.
- *(r2)* Dedicated vaults have the same ordering need as D6's floor gate: their floor top-up must
  exist before liabilities are anchored. Today the operator's bootstrap order provides it.

## Revision history

- r1 (2026-11-29): initial draft. The maintainer decided open custody with governed listing, owner
  claims for held deposits, and two backends with the smaller as the default.
- r2 (2026-11-29, responds to review round 1 of `db6fc987` by Codex, OV-01–OV-12, and Fable,
  F1–F14):
  - OV-01 → D6 floor gate, I57, D16; OV-02 → D14 rewritten on 061-D2's delegate rules, V24, §10
    case 12; OV-03 → D16 ledger freeze, D8/D9 refuse after it, I52 at the frozen root, §15;
    OV-04, F1 → D5 rewritten (all three observers block-pure, open-vault payout claim, confirmation
    resolves the lane in `apply()`), I51; OV-05 → **disputed**, behaviour stated in D7 and §14
    (deterministic, credits what the depositor asked for); OV-06 → V19 per redeemer, D12 body check
    per redeemer; OV-07 → D9 retirement rule and the 059-D14 amendment (counter not adopted: a held
    deposit stays releasable, and a count would let pre-listing spam block retirement); OV-08, F4,
    F5 → D6 lane status, structural submission, hold stays CIP-113; OV-09 → D7 refund-address
    validity; OV-10 → D12 reconciliation backing; OV-11, F9 → V23 floor on payouts only, D5/D7
    top-ups emitted and recorded under their datum lane; OV-12 → D11 sweep targets.
  - F2 → D2 resolution by formula, the asset index withdrawn (§14), I55 includes state keys; F3 →
    D6 lane loops incl. `ROTATE_OWNER`; F6 → D3 redeemer table, D4 datum forms and shape codes;
    F7 → §3, I49 and D12 state the `Settle` binding as a body check, on-chain binding considered and
    not adopted (§14); F8 → G4 narrowed, §3 censorship row, Q6; F10 → §7 amendments table; F11 →
    D9 releasable reasons; F12 → `DEDICATED_ASSET`, the held index stores the asset, lookup beyond the
    index; F13 → `ap/active-queues` with a round-robin cursor; F14 → D10 relayer delay.
- r3 (2026-11-29, responds to review round 2 of `3a9bc924` by Codex, OV-01–OV-16, and Fable,
  F15–F20; Codex accepted the OV-05 dispute):
  - OV-01, F17 → D6 credit gate: the floor is the genesis `open-vault.continuation-floor`, stored in
    the domain record, checked at startup against the script parameter, and validated at genesis to
    cover a last-holder continuation at `coins-per-utxo-byte-bound`; I57, §10, OV5 drill.
  - OV-02 → D14 native delegation rule (`DelegatedActionV1(openVaultScriptHash, action)`, the
    delegate checks the lead spend), V24, §10 case 12.
  - OV-03, F20 → the exit-mode observer and the ledger freeze are prerequisites built in OV1 (D5,
    D16); unit tests inject the observation, OV5 uses a real L1 exit; §15.
  - OV-13, F15 → the payout observer reports the lane quantity by hashing each asset of a payout
    output; §10 case 13 and ledger case.
  - OV-14 → the shard bootstrap is part of the credit gate (D5, D6, I57).
  - OV-15, F16 → paid ids from the continuation datum or `SweepPaidV1`; sweeps confirmed by claim id
    without the registry; an unknown `laneId` is `IGNORED`, as today.
  - OV-16, F18 → sweep exclusion is D4's datum-and-value predicate; only a lovelace-only top-up is
    keyed by its datum lane; look-alikes are `UNATTRIBUTED` under `laneOf(value)` (D5, D7, D11).
  - F19 → the refund-address rule applies only to deposits not credited at admission (D7).
- r4 (2026-11-29, responds to review round 3 of `11252a1a`: Fable APPROVED with F21–F22 (P3);
  Codex OV-17–OV-19 and OV-09 reopened):
  - OV-17 → V25: open-vault merges and refunds may add lovelace, never take it; V22 aligned; §3 row,
    §10 case 14, §15 note for dedicated vaults.
  - OV-09 (reopened) → D7 refund-address validity for every open-vault deposit; r3's F19 exemption
    withdrawn with the trade-off stated.
  - OV-18 → D6 credit gate adds the 059-D8b anchor gate; I57; §10; §15.
  - OV-19 → D5 confirmation resolves paid ids before the lane; a known claim under a wrong or unlisted
    lane is `WRONG_VAULT`.
  - F21 → the bootstrap observation's id and ordinal; F22 → genesis and doctor check of the bootstrap
    position.
- r5 (2026-11-29, responds to review round 4 of `95101904`: Fable APPROVED with F23–F24 (P3);
  Codex OV-09, OV-17 partially resolved, OV-15 regressed, OV-18 and OV-19 resolved):
  - OV-09 → the §10 admission case now requires `DATUM_MALFORMED` and zero credit in every lane state.
  - OV-17 → V25 carried into the `AcceptCosigned` body check and the open-vault builders (D12); §10
    cases 6, 11 and 14 narrowed to native-asset changes and lovelace decreases.
  - OV-15 → D5 confirmation dispatches on the payout form; sweeps are confirmed before the OV-19 rule.
  - F23 → refund addresses must be payment-bearing (types 0–7), never reward addresses.
  - F24 → genesis requires the shard-bootstrap, anchor and exit-mode observers with an open vault.
- r6 (2026-11-29, responds to review round 5 of `8a8f9b98` by Codex; OV-09, OV-15, OV-17 resolved):
  - OV-20 → D5 gives `BalanceExit` its own redemption branch (escape nullifier, never a claim id);
    the OV-19 claim lookup applies to `Settle` and `Exit` only.
  - OV-21 → D10's sweep row and D11 agree: a decodable datum that fails the refund-address rule is
    `DATUM_MALFORMED` and sweep-eligible.
- r7 (2026-11-30, from the OV1 implementation review): D6 tickers exclude spaces, because a space makes
  look-alikes such as `USDM ` easy, and only `A`–`Z` fold for the clash check, so the result never
  depends on Unicode tables.
- r8 (2026-11-30, from the OV2 implementation review): D7 states that in `EXIT` a deposit recorded
  `DATUM_MALFORMED` only for its beneficiary is refundable by `RefundUncredited` to its own valid refund
  address; the governed-sweep path applies in `NORMAL`. The scripts already behave this way, like the
  dedicated vault's refund.
- r9 (2026-11-30, from the OV2 implementation review): D4 states that a lane datum's id is taken as
  written, so a lovelace-only output naming an id that is never listed (including `OpenVaultId`) is
  stranded donor custody, not sweepable.
- r10 (2026-11-30, from the OV3 implementation review): I55 states its one exception, the exit-mode
  redemption index that every chain writes for a confirmed `BalanceExit`. Without it reconciliation in
  exit mode reports a false deficit after a balance exit; this also fixes ADR-059 dedicated vaults.
- r11 (2026-11-30, from the OV3 implementation review, round 2): the r10 redemption index is withdrawn
  and I55 holds without exception. D16 states instead that reconciliation reports `EXIT_MODE` without a
  shortfall verdict once the freeze is recorded, for every vault.
- r12 (2026-11-30, from the OV3 implementation review, round 4): the exit-mode report is raw custody per
  address and asset unit at one L1 point, unclassified; exit mode may also be established by the node's
  own verified L1 view of the thread, and an unknown mode suppresses every verdict.
- r13 (2026-11-30, from the OV4 implementation review): D13 states the reference client's trust model:
  display trusts the configured node, signing is bound locally.
- r14 (2026-11-30, maintainer direction): D13's trust model states that nodes are permissioned and each
  organization's client connects only to its own trusted node, and that the trustless exit paths keep
  user funds from ever being locked, whatever a node displays.
- r15 (2026-11-30, maintainer decision on Q6): D18 adds a forced release of a held deposit through the
  existing forced inbox, with no script change (the request's `VaultId` field names the `DepositId`);
  I58; §3 censorship row and Q6 updated.
- r16 (2026-11-30, from the D18 design review): D18 names its prerequisite (059-M4a forced-request
  processing), fixes the account field and the owner check (including an unregistered beneficiary), the
  exact-amount case, chains without an open vault, and excludes `DATUM_MALFORMED` deposits; I58 scoped.
- r17 (2026-11-30, from the D18 implementation and its Fable and Codex reviews): D18 records the check
  order (`MALFORMED` for an exact amount added to the rejection list), the owner of an unregistered
  beneficiary by either credential kind (FW3, replacing r16's payment key only), the shared
  `RELEASE_DEPOSIT` transition, the burn builder returning other tokens, and funding from the key's
  enterprise address. The prerequisite paragraph and I58 now state that 059-M4a R1–R5 are built and
  `forced.*` is required with an open vault, and that the remaining deployment caveat is 059-D8g §7's
  data availability; the devnet D18 drill step passed. No script changes.
- **r18** (2026-12-01): status Proposed → Accepted, by the maintainer. No design change.
- **r19** (2026-12-11): follows ADR-059 r30 (carrier-token provenance). The open vault's shard is
  its own one-shot thread policy, from its seed, with tokens `[i] ‖ openVaultScriptHash`; the
  derivation steps 4 and 7 are updated. The open vault's parameter list is unchanged.
