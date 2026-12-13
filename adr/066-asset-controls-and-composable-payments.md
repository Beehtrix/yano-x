# ADR-066 — Asset controls in the payment ledger, and `asset-payments` as a composable machine

- **Status:** Proposed (2026-12-03, r16). r2–r4 answer review rounds 1–3 (Fable approved r2 and
  r3); r5 records the maintainer's decisions on Q1–Q7; r6 aligns Part A with the BaFin CIP-113
  substandard and CMTAT; r7 answers review round 4; r8 records Fable's approval of r7; r9 folds in Codex round 5; Fable approved r9, and r10 adds its last two notes (revision history).
- **Extends:** ADR-059 r26 (the asset gateway and the `asset-payments` ledger), ADR-061 r7 (CIP-113
  custody) and ADR-065 r18 (the open vault). All three are Accepted in PR #120.
- **Builds on (Yano X app layer):** app-layer/031.1 (declarative event bindings), app-layer/031.3
  (policy plane: admission rules), app-layer/031.4 (typed views: state reads and map writes),
  app-layer/013.2 (deterministic composites) and app-layer/015 (governed profile evolution).
- **Issues:** [#109](https://github.com/bloxbean/yano-x/issues/109) (multi-asset payments),
  [#110](https://github.com/bloxbean/yano-x/issues/110) (asset ingress and settlement).
- **Evidence base:** Yano X branch `feat/exit-app` at `b0a9bfe9a` (PR #121, the tip of the ADR-059
  stack). Every Yano X path and line below was read at that commit.
- **Numbering note:** core Yano uses 062–064 and Yano X uses 065; 066 is unused in both
  repositories and in every open pull request.
- **Risk:** high. It gives an asset's issuer a signed power to move ledger balances, amends 061-I36,
  and runs a machine that moves real Cardano value inside a composite.

**Notation.** As in ADR-065: `059-D8`, `061-D14`, `065-D6` name items of those ADRs; plain D1, I59
are this ADR's. Invariant numbers continue the shared series (059: I1–I33, 061: I34–I48, 065:
I49–I58). No validator **code** changes; a composite chain instantiates the existing validators with
different parameters (D8).

**Structure.** Part A (D1–D6a, milestones M1 and M1b) adds the controls to the standalone machine
and stands
alone. Part B (D7–D8, milestones M2–M3) makes the machine composable.

## 1. Context

### 1.1 The issuer's rules stop at the vault

A CIP-113 token carries its issuer's rules in its transfer logic and third-party logic, which run
on L1 (CIP-113 l.82-87, l.411-450). The reference stablecoin substandard, freeze-and-seize, uses
them to freeze holders, unfreeze them, and seize their tokens (CIP-113 l.807-811).

Inside the ledger none of that runs. `asset-payments` credits a deposit, and from then on the
balance moves by owner-signed intents (059-D14). So today:

1. **A holder the issuer has frozen on L1 can still send and receive the token in the ledger.** The
   issuer's rule bites only at payout, where the recipient is refused and the claim stays
   `RESERVED` (061-D7, "Issuer refusal"). Every ledger transfer before that is unrestricted.
2. **The issuer's only seizure tool is the pooled vault.** The vault is one smart wallet holding
   every holder's custody. A seizure from it does not change ledger balances (061-I36); it is a
   reserve shortfall whose loss "falls on the last to exit" (061-D14 item 7). A court order against
   one holder therefore hurts other holders.

A regulated issuer will not list a token on a ledger where both hold. The maintainer asked whether
the ledger can apply such rules itself: a blacklisted account cannot transfer, and an asset can be
frozen, when the rules are defined with the app chain.

### 1.2 Operators want deployment policy too

Independently of issuers, an operator may need its own rules: transfer limits, KYC tiers,
allowlists, sanctioned accounts. Yano X already has the general mechanism: **admission rules**
(app-layer/031.3), forbid-only clauses in restricted CEL, committed in the composite profile, which
read command fields, verified facts and (031.4) typed state reads, with limits held in a governed
map collection ("governed parameters", 031.4 §6.1).

They are not available to `asset-payments`:

- Rules attach only to components of a `declarative-composite`. "A chain selected with
  `state-machine=<id>` runs the machine standalone, outside the cascade engine, and has no policy
  plane" (031.3 §5.13).
- A component must expose a `TransitionKernel` (031.1 §5.10 rule 1): decide each command into a
  `TransitionPlan` without writing. An inline-writing machine cannot be a step, and an adapter for
  one was rejected (031.1 §13.10).

### 1.3 Why `asset-payments` is not a kernel today

`AssetPaymentsStateMachine` (`ledgers/asset-payments/ledger/.../AssetPaymentsStateMachine.java`,
1,962 lines) implements `AppStateMachine` directly (l.153) and applies a whole block in `apply`
(l.321-359):

- At block start it writes genesis state (`ensureGenesis`, l.325) and prunes expired single-use
  intent markers (l.326, l.468-479).
- It reads L1 observations through `context.l1ObservationAt(originalMessageIndex)` in five topic
  branches (l.330-350): deposits, CIP-113 wiring, payouts, forced requests, and a gate branch
  (`gateTopic`) for exit mode, shard bootstrap and anchors.
- It handles intents and governance commands in block order, and then flushes settlement batches as
  effects (`flushSettlementBatches`, l.359, l.1634). The flush reacts to the effect emitter: a
  limit refusal parks the queue cursor, and any other refusal drops only that batch's staged writes
  (l.1629-1693).
- Intents authorize themselves: the owner's CIP-8 signature or a session key's signature travels in
  the body (`PaymentsMessageV1`: `Owner`, `Session`, `Rotation`). The envelope sender is the node
  the client posted to, and the machine ignores it for intents; it uses it only for governance
  (l.509).
- An authenticated intent that fails a business check still consumes its single-use marker and
  writes a `REJECTED` receipt (l.977-997, 059-D14 "Receipts").

The framework already has the dual-mode pattern Part B uses. `BalancesStateMachine` exposes its
kernel through `transitionKernel()` (l.69), and its standalone `apply` decodes each message, calls
the same `decide`, and commits with `TransitionPlans.commitIfApproved` (l.103-117).

### 1.4 What already exists at the asset level

Asset-level brakes exist and stay:

- `ASSET_STATUS` moves any vault or lane between `ACTIVE`, `DEPOSITS_PAUSED`, `TRANSFERS_PAUSED`,
  `WIND_DOWN` and `RETIRED` by threshold governance (059-D14, 065-D6). `TRANSFERS_PAUSED` is an
  asset freeze in the ledger.
- `ASSET_HOLD` / `ASSET_RESUME` put a CIP-113 asset in `ISSUER_HOLD` after an issuer event
  (061-D14): deposits are recorded `UNCREDITED(ASSET_HELD)`, transfers and voluntary withdrawals
  are refused, forced withdrawals and proof exits are unchanged.

What is missing is control of **one account**, a forced transfer that lands on that account, an
issuer-controlled pause, and KYC.

### 1.5 The guarantee for issuer-controlled assets is already conditional

For a CIP-113 asset, 061-D14 (decided by the maintainer) already states that the issuer can freeze
the vault and block every exit of that asset, including the min-ADA held with it, and that "the
escape hatch does not override the issuer" (items 1, 6, 9). That is the `ISSUER_CONTROLLED` label,
and this ADR does not change it. It adds no new way for the issuer or anyone else to block an exit
(I62).

## 2. Goals and non-goals

### 2.1 Goals

1. An issuer of a CIP-113 asset can freeze and unfreeze one account for that asset in the ledger,
   force-transfer from it, pause the asset's transfers and require KYC, through an M-of-N admin and
   roles, when the asset declared these powers at genesis (the BaFin substandard and CMTAT model).
2. Members can put one account on hold across the domain by threshold governance.
3. No control refuses or drops an L1-driven step, and none stops the escape hatch.
4. `asset-payments` can be a component of a declarative composite: a binding source, a
   pass-through binding target, and a component that admission rules attach to.
5. The standalone machine keeps working, with the same state, receipts and effects as before for
   everything it already does.

### 2.2 Non-goals

- Any change to validator code or to how L1 enforces an issuer's rules.
- Issuer controls for assets that are not CIP-113 (D1 explains why).
- Burning ("wipe") in the ledger. It changes liabilities and needs a coordinated L1 burn.
- **Conditional payments and program accounts**: a payment that can execute only when another
  component's condition holds, or an account whose debits a component authorizes without a fresh
  user signature. Both need the delegation policy that 031.1 §13.5 deferred, and get their own ADR
  (Q7).
- Converting a running standalone chain into a composite in place. A composite has a different
  state namespace (031.3 §5.13), so that is a new chain.

## 3. Threat model delta

| Actor | New power | Bound |
|---|---|---|
| **Issuer** (the asset's admin and its roles) | Freeze, unfreeze, force-transfer and pause its own asset in the ledger; set its KYC policy; assign roles; rotate its admin. | Only for an asset whose genesis registry entry declares the power (D2). Only with the M-of-N signatures of the role holder or the admin (D3). A forced transfer moves available balance to another registered, unfrozen, verified account; it never mints, burns, or touches reserved claims (D5). Never another asset, never after exit mode (I60). |
| **KYC verifier** | Attest and revoke an account's KYC. | Counts only for assets whose policy trusts it (D6a). Gates transfers only, never deposits, withdrawals or exits. |
| **Members** | Hold one account across the domain; clear an issuer's powers. | Refusals only, in the decision history (D6). They never set the admin, a role, the KYC policy or a power. Members could already censor by not sequencing; this makes it visible. |
| **Composite author** | Bind payment events to other machines; attach admission rules. | Rules only refuse. Bindings carry the originator's authority and the user's signed intent byte for byte (031.1 §5.11). Neither can reach an L1-driven, governance or issuer step (I59). |
| **Holder** | None. | Sees which controls exist on each asset (D9). |

## 4. Pinned references

| Reference | Version | Used for |
|---|---|---|
| CIP-0113 | cardano-foundation/CIPs `e759a4a56c03c87175f3561b136283398fefccfe` (the commit 061 pins) | Substandard components and third-party logic (l.82-87); third-party actions and seizure balance rules (l.411-450); unfracking and per-policy freezes (l.452-462); substandard verification (l.630, l.675); existing substandards and the admin set (l.798-819). |
| BaFin CIP-113 substandard | FluidTokens/fn-bafin-cardano-sc `7ae4ce3db39afeccc47d36740b3c145ef990659e` (2026-08-03) | The role model (`lib/types/power_users.ak`: `is_admin`, `can_force_transfer`, `can_pause`), the admin and `RotateAdmin` with old and new signatures (`validators/global_state.ak`), trusted KYC entities and the sender/receiver KYC flags (`lib/types/global_state.ak`), sender and destination denylist checks (`validators/transfer_logic_script.ak`), forced transfer to verified, non-denylisted holders (`validators/third_party_transfer_logic_script.ak`). |
| CMTAT | CMTA/CMTAT v3.3.0 (2026-11-04) | Roles (`doc/technical/access-control.md`: `DEFAULT_ADMIN_ROLE`, `ENFORCER_ROLE`, `PAUSER_ROLE`, `forcedTransfer`), account freeze restricting sending or receiving (`doc/modules/core/Enforcement/enforcement.md`). |
| app-layer/031.1 | as in this branch | Composability rules (§5.10), cascade atomicity (§1.5, §5.6), effect boundaries (§5.7), authority of derived commands (§5.11), deferred delegation policy (§13.5), rejected adapter (§13.10). |
| app-layer/031.3 | as in this branch | Forbid-only rules (§1.3), inputs (§1.4), slots (§1.5), command view (§5.4), single-machine usage (§5.13). |
| app-layer/031.4 | as in this branch | State reads (§1.1), governed parameters (§1.3, §6.1). |

# Part A — Controls (milestones M1, M1b)

### D1. Two kinds of control, and one principle

The controls follow the role model of the two regulated-token standards an enterprise issuer is
likely to know (§4): the BaFin CIP-113 substandard and CMTAT. In both, one **issuer admin** assigns
**roles** (freeze, forced transfer, pause) and manages KYC; the platform operator holds no override.

| Kind | Examples | Effect on funds |
|---|---|---|
| **Refusal** | Account freeze, issuer pause, missing KYC, account hold, asset `TRANSFERS_PAUSED` | Refuses ledger transfers; freeze, hold and the issuer pause also refuse voluntary withdrawals (the members' `TRANSFERS_PAUSED` refuses transfers only, as today). The holder can always leave through the escape hatch (059-D8g), so the ledger locks nothing; for a CIP-113 asset that exit remains subject to the issuer's L1 rules (§1.5), including an L1 pause such as BaFin's `transfers_paused`, which the trust label lists among the issuer's powers. |
| **Balance change** | Forced transfer | Moves a balance between accounts. Total liabilities of the asset are unchanged. |

**Principle: the ledger mirrors an issuer's L1 powers and does not exceed them.** A balance change
is allowed only for an asset whose own L1 rules already let the issuer move tokens without the
holder's consent, and only by the issuer's own keys (D2). The ledger cannot read L1 authority, so
the principle is kept by the issuer, not enforced: the ledger's admin and roles are the issuer's
declared key sets, and they can diverge from L1 until the issuer rotates them (D3) or members relax
the powers (D6). The trust label states this. For any other asset nobody can move a holder's
balance without the holder's signature, which is 059's guarantee today.

Refusals are allowed for any controlled asset, by the issuer's roles, and for every asset by members
(D6), because they never lock funds.

Consequence: issuer controls (D2–D6a) are offered only for **CIP-113 vaults** whose substandard has
permissioned third-party logic (061-D12 requirement 1) **and has a working Yano X adapter**. Today
the adapter that builds deposits, settlement payouts and holder `Exit`s exists only for the Yano X
test substandard (`Cip113L1.java:113-122`, `Cip113Requirements.java:192-201`); genesis validation
refuses controls, and listing refuses the asset, for any other substandard. A BaFin adapter, which
supplies the denylist non-membership and KYC proofs its transfer logic requires, is a prerequisite
for listing a BaFin token; it is outside this ADR (§15). Open-vault lanes cannot be CIP-113
(065-D6 item 5), so lanes never carry issuer controls.

**Escape hatch required.** A chain may enable issuer controls or `ACCOUNT_HOLD` only when it
configures the complete, pin-checked forced-withdrawal and exit-mode path (059-D8g: `forced.*` and
the exit-mode observer). A dedicated-only chain may omit those settings
(`AssetPaymentsSettings.java:370-394`); on such a chain a refusal could not be escaped, so genesis
validation refuses `AssetControlsV1` there, and `ACCOUNT_HOLD` is decided as refused with reason
`NO_ESCAPE_HATCH`.

### D2. Controls, the issuer admin and roles, declared at genesis

Controls are **per asset and optional** (maintainer decision, Q1). A CIP-113 vault's genesis
registry entry gains an optional trailing `AssetControlsV1`, decoded like the optional `custody`
element (`PaymentsRecords.java:225-227`), so entries without controls keep their bytes:

```
AssetControlsV1 = [
  admin   : Authority,
  powers  : uint,        ; bit 0 FREEZE, bit 1 FORCED_TRANSFER, bit 2 PAUSE, bit 3 KYC
  roles   : Roles,       ; initial role holders; null = only the admin
  kyc     : KycPolicyV1 / null,                ; present iff KYC is set (D6a)
]
Roles     = [freezer : Authority / null, forcedTransfer : Authority / null,
             pauser : Authority / null, kycManager : Authority / null]
Authority = [threshold : uint, keys : [+ bytes .size 28]]       ; M-of-N, 1 <= M <= N <= 8
```

**Wire form.** These formats use the payments codec's strict CBOR subset, which has no `null` and
no booleans: every `X / null` above is encoded as an empty array `[]` when absent, every `bool` as
the integer `0` or `1`, and key lists are strictly ascending. The same applies to `IssuerBodyV1`
(D3) and `KycPolicyV1` (D6a). `IssuerBodyV1.domain` is the 32-byte `GatewayDomain` id (059-D4).

- Absent means no issuer controls; that is the default and today's behaviour.
- **Powers are fixed at genesis and never added or widened.** A holder therefore knows, before
  depositing, the most any control can do. `FORCED_TRANSFER` requires `FREEZE`.
- **The issuer admin** is the asset's top authority, as BaFin's global-state admin and CMTAT's
  `DEFAULT_ADMIN_ROLE` are. It holds every role itself, assigns and removes role holders
  (`SetRole`), and changes itself only by `RotateAdmin`, signed by **both** the current admin and
  the new one, as BaFin's `RotateAdmin` requires (CMTAT hands over by grant and renounce; the
  ledger takes BaFin's stricter form). Governance can never set the admin or any role.
- **Every authority is multi-signature.** An `Authority` is M-of-N key hashes; a command carries one
  CIP-8 signature per signer (D3). M-of-N is this ADR's addition: BaFin's admin is one credential
  (`admin_credential_hash`, which may itself be a script). An issuer can hold each key in an HSM or
  an MPC wallet; an MPC key appears here as one key. A lost key is covered by the threshold, not by
  an operator override: as in BaFin and CMTAT, the ledger has no recovery path for a lost admin, so
  whenever `FORCED_TRANSFER` is set, the admin and every `forcedTransfer` holder need a threshold
  of at least 2, so no single key can move a balance. This is a consensus check, not only a listing
  one: genesis validation, `SetRole` for `forcedTransfer` and `RotateAdmin` each refuse an
  authority with a lower threshold (`THRESHOLD_TOO_LOW`, with a receipt). The client shows each
  authority's M-of-N.
- **Roles**, each held by the admin or by an assigned M-of-N authority:

  | Role | Power bit | What it does | BaFin | CMTAT |
  |---|---|---|---|---|
  | `freezer` | `FREEZE` | Freeze and unfreeze accounts (D4) | power user with `is_admin` (denylist) | `ENFORCER_ROLE` |
  | `forcedTransfer` | `FORCED_TRANSFER` | Move a balance between accounts (D5) | `can_force_transfer` | `forcedTransfer` (admin) |
  | `pauser` | `PAUSE` | Pause and resume transfers of the asset (D5a) | `can_pause` | `PAUSER_ROLE` |
  | `kycManager` | `KYC` | Set the trusted verifiers and the KYC policy (D6a) | admin (trusted entities, KYC flags) | allowlist / rule engine |

  Minting and burning are not mirrored: the ledger never mints.
- The ledger admin and roles are the issuer's **declared** key sets (D1); they are not derived
  from L1. At genesis, members check only that each declared power is one the substandard can
  perform (`FORCED_TRANSFER` only where its third-party logic can move a holder's balance).
  Consensus cannot read L1 logic, so this is a listing check, like 061-D12's registry-node
  baseline.
- **A power is effective only while its bit is set.** Members can clear bits (D6). Clearing `FREEZE`
  lifts every existing freeze of that vault at once (the `ap/frozen/` entries become inert) and
  clears `FORCED_TRANSFER`; clearing `PAUSE` ends a pause; clearing `KYC` ends KYC checks.

The current admin, roles, powers and policy are stored at `ap/controls/<vaultId>`, initialized from
genesis.

### D3. Issuer commands

A new message type, `IssuerCommandV1`, on a new topic `asset-payments.issuer`:

```
IssuerCommandV1 = [
  body       : IssuerBodyV1,
  signatures : [+ [keyHash : bytes .size 28, coseSign1 : bytes, coseKey : bytes]],
]
IssuerBodyV1 = [
  domain    : bytes,                 ; the intent domain (059-D4)
  vaultId   : bytes .size 32,
  action    : Action,
  commandId : bytes .size 32,        ; single-use
  notAfterMs: uint,                  ; within issuerMaxTtlMs of the block time
]
Action = FreezeAccount / UnfreezeAccount / ForcedTransfer / RotateAdmin / SetRole
       / PauseTransfers / SetKycPolicy
FreezeAccount   = [0, account : bytes .size 28, reasonHash : bytes .size 32]    ; freezer
UnfreezeAccount = [1, account : bytes .size 28]                                 ; freezer
ForcedTransfer  = [2, from : bytes .size 28, to : bytes .size 28, amount : uint,
                   reasonHash : bytes .size 32]                                 ; forcedTransfer
RotateAdmin     = [3, newAdmin : Authority]                ; current admin AND newAdmin sign
SetRole         = [4, role : 0..3, holder : Authority / null]                   ; admin
PauseTransfers  = [5, paused : bool, reasonHash : bytes .size 32]               ; pauser
SetKycPolicy    = [6, policy : KycPolicyV1]                                     ; kycManager
```

- Each signature is a CIP-8 `COSE_Sign1` over the canonical `IssuerBodyV1` bytes, verified with the
  059-D13 wallet authorization library. As for intents, the signing address in the CIP-8 header
  must be on the chain's network; a signature from another network does not count. The admin may sign any action in place of its role holder.
- **Expiry window.** Collecting M-of-N signatures across people takes longer than a user intent,
  so issuer commands have their own bound, `controls.issuer-max-ttl-ms` (genesis-fixed, default
  24 hours, at most 7 days), instead of the intents' `maxIntentTtlMs`. Only authenticated commands
  write markers, so the longer window does not let anyone else grow the marker store.
- **Order of checks** (the 059-D14 "Receipts" rule: only an authenticated, unused command writes):
  1. Authenticate: at least the threshold of distinct keys of the action's current authority verify
     (its role holder or the admin; for `RotateAdmin`, both the current admin's threshold and
     `newAdmin`'s). A command that fails, or names a vault with no controls, writes **nothing**: no
     marker, no receipt.
  2. Replay: the single-use marker is keyed by `(vaultId, commandId)` and pruned after
     `notAfterMs`, by the same bounded pruning as intent markers (l.468-479). A replay writes
     nothing.
  3. Then, each refusal with a receipt and the marker consumed: `EXIT_MODE` once exit mode is
     recorded (the existing check, l.1033); `ISSUER_POWER_ABSENT` when the action's power bit is
     not set (`SetRole` for a role whose power is not set; `RotateAdmin` needs any power); and the
     action's own checks.
- Asset status (`ISSUER_HOLD`, `TRANSFERS_PAUSED`, `WIND_DOWN`, `RETIRED`) does not affect issuer
  commands: they act on ledger balances, not on custody.
- `reasonHash` commits to the issuer's off-ledger reason (an order, a case number). The ledger does
  not interpret it; it is kept in the record for audit. It is mandatory here, a Yano X choice: both
  standards treat reason data as optional.

### D4. What a freeze refuses

`FreezeAccount` writes `ap/frozen/<vaultId>/<account>`; `UnfreezeAccount` deletes it. A frozen
account, for that asset only, **neither sends nor receives**, as in BaFin (whose transfer logic
checks every sender and every destination against the denylist, `fn-bafin-cardano-sc` `7ae4ce3d`,
`validators/transfer_logic_script.ak`) and CMTAT (a frozen address is "restricted from sending or
receiving"):

| Activity | While frozen |
|---|---|
| Transfer out (owner- or session-signed) | Refused, `ACCOUNT_FROZEN`. |
| Transfer in | Refused, `RECIPIENT_FROZEN`. |
| Voluntary withdrawal | Refused, `ACCOUNT_FROZEN`. |
| Deposits, `CLAIM_DEPOSIT` and `RELEASE_DEPOSIT` | **Unchanged.** A deposit is credited as today. |
| Forced withdrawal, proof `Exit`, `BalanceExit`, exit mode | **Unchanged** (059-D8g). |
| Session authorize and revoke, owner rotation | Allowed. The freeze is keyed by account id, which a rotation does not change (059-D14a). |
| Other assets of the same account | Unaffected. |

**Why deposits keep crediting.** A control must never decide an L1-driven step (I59).

**A small balance still gets out.** Today a forced `ALL` whose ADA amount, or whose min-ADA credit
alone, is below the payout minimum is refused `BELOW_MINIMUM` (l.1529-1552). An unrestricted
holder can usually consolidate first, but not always: a frozen or held one cannot, a top-up may be
impossible while the vault is `DEPOSITS_PAUSED`, and a forced transfer can leave any account with a
zero token balance and a small min-ADA credit. So for **any** account, a forced `ALL` is reserved
even below the minimum whenever the asset amount **or** the credit is positive, and the payout
transaction adds the missing lovelace from non-vault inputs, which 059-V5 already allows ("the
builder may add more lovelace from non-vault inputs"). No validator changes.

Such a claim is **reserved but never queued** for co-signed settlement: the `Settle` builder leaves
out claims that need a supplement (`PayoutTxBuilder.java:70-72`), so a queued one would only cycle
settlement effects. It is paid by `Exit`, where the relayer or the holder supplements, exactly like
059-Q19's `EXIT_ONLY` token claims. This amends 059-D7 (an ADA claim is at least `minAdaPayout`,
l.562) and 059-D8g R3's `BELOW_MINIMUM` step for every account.

**What a ledger freeze does and does not do.** It stops ledger activity only. A frozen holder can
still post a forced withdrawal; the ledger reserves it (I62), and the tokens go to an L1 smart
wallet the holder names (061-D7, 059-D8g R1). The issuer's own L1 rules then apply to that wallet,
including an L1 freeze or forced transfer of it, without touching the pool. A ledger freeze
therefore makes the ledger agree with the issuer during normal operation; it is not a lock, by
design.

### D5. Forced transfer

`ForcedTransfer(from, to, amount)` on vault `v`, applied only if all hold:

1. `v`'s current powers include `FORCED_TRANSFER`, and exit mode is not recorded;
2. `from` and `to` are registered accounts and differ;
3. `amount` is positive and at most `from`'s **available** balance of `v`'s asset. Amounts reserved
   for claims and forced withdrawals (059-D7, 059-D8g) are never moved. No prior freeze is
   required;
4. `to` is neither frozen for `v` nor held (D6), and, when `v` has `KYC` set, holds a valid
   attestation (D6a), as the BaFin README describes ("to any verified and non-blacklisted
   address"; its code checks the destination's KYC when `requires_receiver_kyc` is set);
5. `to`'s balance can take `amount`: the checked transfer operation refuses a `u64` overflow with
   `BALANCE_OVERFLOW` before writing (l.1182-1192).

It reuses that checked transfer operation. A successful forced transfer writes the two exit leaves
(which are the balances), a `ForcedTransferRecordV1(commandId, from, to, amount, reasonHash,
height)` that the account views and the explorer show, and the issuer command's marker and
receipt.

**Amendment to 061.** 061-I36 says no issuer action changes ledger liabilities. It becomes: no
issuer, third-party or upgrade-authority action **on L1** changes ledger liabilities; the only
ledger-side issuer action that changes a balance is a D5 forced transfer, which leaves the asset's
total liabilities unchanged (I61). The same statement is amended where 061 repeats it: §3 (the
issuer row), D14 label item 2 ("Balances in the ledger stay"), and §13a.

Why this helps holders: a forced transfer in the ledger takes exactly the named holder's available
balance and leaves L1 custody whole. The issuer no longer needs to seize the pooled vault, whose
loss
would fall on the last holders to exit (061-D14 item 7). The issuer still can act on the vault on
L1; nothing in the ledger can stop that, and 061-D14's detection and `ISSUER_HOLD` still apply.

### D5a. Transfer pause

`PauseTransfers(true)` writes `ap/issuer-pause/<vaultId>`; `PauseTransfers(false)` removes it.
While paused, every transfer and voluntary withdrawal of the asset is refused with
`ASSET_PAUSED_BY_ISSUER`, as BaFin's global `transfers_paused` and CMTAT's `pause()` stop every
transfer. Deposits credit; forced withdrawals and exits are unchanged. Forced transfers stay
possible while paused, as CMTAT's `forcedTransfer` is not gated by its pause (BaFin's is), so an
issuer can act on an order during a pause. It is the issuer's counterpart of the members'
`ASSET_STATUS TRANSFERS_PAUSED`; either one refuses.

### D6. Member governance: account hold and relax

Governed actions on 059-D14's privileged governance route, after `AssetRegister` (code 6):

- `ACCOUNT_HOLD(account, reason)`, code 7: writes `ap/account-hold/<account>`;
- `ACCOUNT_RESUME(account)`, code 8: removes it;
- `ASSET_CONTROLS_RELAX(vaultId, powers)`, code 9: clears power bits (D2), never sets one. It is
  the members' lever when the issuer's keys are compromised or no longer match L1.

Members never set the admin, a role, the KYC policy or a power (maintainer decision: as in BaFin and
CMTAT, only the issuer admin manages roles).

A held account is refused exactly as a frozen one (the D4 table), for **every** asset, with codes
`ACCOUNT_HELD` and `RECIPIENT_HELD`. Deposits, claims, releases, forced withdrawals and exits are
unchanged. Each decision is in the governance decision history, so the hold is public and
attributable to the approving members.

This is the native form of an operator blacklist. It needs no composite and works on every
standalone payments chain that meets D1's escape-hatch requirement. Deployment-specific rules
beyond it (limits, tiers, allowlists) are admission rules on the composite form (D8).

### D6a. KYC (optional, per asset)

KYC is optional per asset, as in BaFin (maintainer decision). The ledger stores **attestations**:
statements signed by a trusted verifier that an account passed KYC, until an expiry. It never
stores personal data: the verifier keeps that off-ledger, as BaFin's register keeps holder
identities off-chain and maps them by hash.

```
KycPolicyV1      = [requireSender : bool, requireReceiver : bool,
                    verifiers : [* bytes .size 28]]            ; trusted verifier keys, 0..8
KycAttestationV1 = [domain : bytes, account : bytes .size 28, verifier : bytes .size 28,
                    seq : uint,                   ; per (account, verifier), 0..2^63-1
                    issuedAtMs : uint, expiresAtMs : uint / 0, ; 0 = revocation
                    claimsHash : bytes .size 32,               ; hash of the verifier's own record
                    coseSign1 : bytes, coseKey : bytes]        ; the verifier's CIP-8 signature
```

- **Who is trusted.** The asset's `kycManager` (or admin) sets the policy with `SetKycPolicy`: the
  verifier keys and the two flags, as BaFin's admin manages `trusted_entity_vkeys` and
  `requires_sender_kyc` / `requires_receiver_kyc`. Removing a verifier ends the effect of all its
  attestations for that asset at once.
- **How an attestation arrives.** Anyone (the holder's client, the verifier's service) submits a
  `KycAttestationV1` on the topic `asset-payments.kyc`. The CIP-8 signature covers the canonical
  `[domain, account, verifier, seq, issuedAtMs, expiresAtMs, claimsHash]`. The ledger decodes the
  attestation from the verified payload and requires its `domain` to equal this chain's intent
  domain and its `verifier` to equal the verified credential's key hash
  (`verified.credential().keyHash()`, the hash of the 32-byte public key in `coseKey`), and the
  signing address must be on the chain's network, as for intents and issuer commands.
  - **Order is the verifier's sequence, not time.** Each `(account, verifier)` pair has a
    monotonic `seq` chosen by the verifier; an attestation or revocation is accepted only if its
    `seq` is greater than the stored one. Times decide validity only (`expiresAtMs` against the
    block time), so a clock-skewed attestation can never shadow a later revocation.
  - **Known verifiers.** A verifier key becomes *known* the first time any asset's policy lists it,
    and stays known (`ap/kyc-verifier/<key>`, never deleted). Attestations and revocations from a
    known verifier are stored whether or not any asset trusts it at that moment, so a revocation is
    never lost while its verifier is untrusted, and restoring trust cannot revive an older
    attestation. Messages from an unknown verifier write nothing, so nobody can fill the store with
    self-made keys. The store stays bounded: an attestation is accepted only for a registered
    account, and while a known verifier is trusted by no asset it may only update pairs that
    already have an entry (which still keeps every revocation), so a removed or compromised verifier
    cannot create new entries.
  - It is stored once per `(account, verifier)` at `ap/kyc/<account>/<verifier>` and serves every
    asset that trusts that verifier, so one KYC is reused across assets. A revocation
    (`expiresAtMs = 0`) is stored like an attestation, with its `seq`.
- **One key per verifier; maker-checker stays with the verifier** (maintainer decision). Each
  trusted verifier is a single key, as BaFin's trusted entities each sign KYC proofs with one
  verification key (`trusted_entity_vkeys`). The KYC review itself, including any maker-checker
  step, happens in the verifier's own process before it signs; the ledger sees only the signed
  result. Who may act as a verifier is still M-of-N controlled, through `kycManager`.
- **What it gates.** An account is verified for asset `v` when it holds an attestation from one of
  `v`'s verifiers whose `expiresAtMs` is after the block time. With `requireSender`, a transfer out
  of an unverified account is refused (`KYC_REQUIRED`); with `requireReceiver`, a transfer in to one
  is refused (`RECIPIENT_KYC_REQUIRED`); a forced transfer's destination must always be verified
  (D5). These flags are Yano X policy: they need not equal the L1 substandard's own checks (BaFin's
  pinned code consults `requires_receiver_kyc` for both ordinary checks), and the trust label shows
  the ledger policy and the L1 checks separately. Deposits, voluntary withdrawals (whose L1 payout
  runs the issuer's own transfer logic,
  including its receiver check), forced withdrawals and exits are never gated (I62).

**Why in the payments machine, and when a separate registry.** In the standalone form the check
must live in `asset-payments`: a standalone chain runs one machine and has no policy plane
(031.3 §5.13), and the sender and receiver checks belong to the same transfer decision. In the
composite form (Part B), a chain can add a **shared allowlist** for every app: an
`authenticated-map` collection whose writers are the verifiers (a role-gated collection, 031.3
§6.3),
read by an admission rule on `facts.account` and `facts.toAccount` (031.4 §1.1). That needs no new
machine, only configuration, and other components (an order book, a fund register) read the same
list. It is weaker than native KYC, so it adds to native KYC rather than replacing it: a rule cannot
read the block time, so the list has no expiry (verifiers delete stale entries), and rules see user
transfers only, never issuer commands, so it cannot check a forced transfer's destination. Native
`KYC` is what D5, D6a and I65 promise.

# Part B — Composability (milestones M2, M3)

### D7. A kernel for intents, with the standalone machine kept

Only **intents** become kernel commands. Everything else stays in the machine's own `apply`:

- `AssetPaymentsKernel.decide` decides one intent (`Owner`, `Session` or `Rotation` envelope) into
  a `TransitionDecision`. `transitionKernel()` returns the kernel.
- **Business refusals are `Rejected(code)`.** In standalone `apply`, the driver keeps today's
  behaviour: on `Rejected` from an authenticated intent it writes the single-use marker and the
  `REJECTED` receipt, exactly as now (l.977-997). In a composite, a `Rejected` step rejects the
  cascade (031.1 §5.6); the `BindingReceiptV1` is the record, and the intent is **not** consumed
  there, so it stays submittable until `notAfterMs`. A failed derived payment can therefore never
  count as a successful step. Today's `REJECTED` receipt also carries the asset and amount a refusal
  is about (`Result.about`, l.989-994); the kernel returns that context next to the rejection, and
  the standalone driver writes it into the receipt as now.
- Standalone `apply` keeps its structure: genesis and marker pruning at block start; L1
  observations, governance and issuer commands in block order as today; intents through
  `decide`; settlement flush at block end. Grant expiry stays inside `AUTHORIZE_SESSION`
  (l.1072, l.1088-1110). Chains configured with `state-machine=asset-payments` keep working
  unchanged (I63).

No block-boundary hook and no L1 observation in `TransitionContext` are needed: the composite runs
the same non-intent path through the component's own `apply` (D8).

*(r16, ADR-059 r28)* **Receipts are outcome records, not state writes** (ADR-059 D14 and §7 framework
addition 15).
- `TransitionPlan` keeps its `receipts` list and gains an ordered `outcomes` list through an added
  constructor; the existing constructor passes no outcomes.
- The kernel's accept plan puts the `ReceiptV1` in `outcomes` instead of writing `ap/receipt/<IntentId>`. Its
  replay check reads only the single-use marker.
- The event-binding workflow emits a plan's outcomes, with the component id as source, only when the cascade
  commits. A rejected cascade emits nothing.
- The standalone driver emits accepted and rejected receipts once the intent's writes are final, never from a
  staged store that may be dropped.
- `kernel.admit` gains an overload that receives the committed tip's timestamp, through
  `EventBindingWorkflow`'s ingress. It refuses an intent whose `notAfterMs`, taken from the envelope that
  `authorize` returns, is before that timestamp.
- Components report their retention through `outcomeRetentionMs`, a genesis constant. The framework prunes
  `~ox/` once per block on the outer machine; components never prune it. Marker pruning stays in the component's
  own `apply`, sized to `max(64, 2 × the block's total message count)`.
- **I63 stays as it is**: the historical gate for the D7 kernel extraction (M2), byte parity against the machine
  before D7. The r28 change is checked by its own comparison, run on the same fixtures before and after r28,
  standalone and composite (`AssetPaymentsKernelParityTest`, `Parity`). It compares:
  - the receipt bodies, per intent and source;
  - the payment state, which must be unchanged apart from the removed `ap/receipt/` keys;
  - the effects, which must be identical;
  - the outcome-root leaves expected for each block;
  - pruning, and the composite retention rule (the largest declared value wins).
- `kernel.admit`'s admission context also carries the component's namespaced committed reader, because
  `authorize(..., false)` reads account and grant state.
- The component's marker sweep budget comes from the block's total message count, which its routed view still
  sees. So markers that workflows create are covered (ADR-059 D14).

### D8. `asset-payments` as a composite component

**Two routes into one component.** A composite already runs each component's own `apply` on its
directly owned topics, and only then the workflows (`CompositeStateMachine.java:370-402`). The
payments component uses both:

- **Directly owned topics**, handled by its own `apply`: the configured `~l1/<observer-id>` topics,
  `~governance/asset-payments`, `asset-payments.issuer` and `asset-payments.kyc`. These steps never
  enter the cascade
  engine, so no engine limit (`CAPACITY_EXCEEDED`, `COMMAND_WORK_EXCEEDED`,
  `EFFECT_CAPACITY_EXCEEDED`, `EventBindingWorkflow.java:221-247, 559-577`), no rule and no binding
  can refuse or drop them (I59). Genesis, marker pruning and the settlement flush run there too.
- **The ingress topic**, handled by the event-binding workflow through the kernel: intents only.

Consequences: in a composite block, L1 observations, governance and issuer commands apply before
the block's intents, and a withdrawal reserved by an intent is flushed in the next block. This
differs from the standalone order but is deterministic; a composite is a new chain, so no parity is
claimed.

**Escape hatch required in component mode.** A payments component's intents pass through rules,
bindings and engine limits that can refuse a withdrawal, so a composite payments chain must configure
the complete forced-withdrawal and exit-mode path (D1), whatever its vaults; genesis refuses a
component without it.

**Framework work this needs (Yano X only, no Yano host change, ADR-064):**

1. **Owned topics for a declarative component.** Today a `BindingIrV1.Component` has one
   `ingressTopic` and rejects any starting with `~` (`BindingIrV1.java:110-118`), and the
   declarative provider builds each component descriptor with no topics
   (`DeclarativeCompositeProvider.java:153-166`). The IR gains a bounded list of directly owned
   topics per component, validated like programmatic topics (`CompositeValidation.java:42-53`), so
   the privileged governance submission check (`CompositeStateMachine.java:406-428`) finds its
   owner.
2. **Parent settings for the child.** The payments provider reads chain-level observer, anchor and
   executor settings (`observers.<id>.type`, thread pins, `anchorMaxIntervalMs`) that a composite
   child does not receive today (`DeclarativeCompositeProvider.java:115-145`,
   `AssetPaymentsSettings.java:416-464, 876-883`). The composite forwards those, while the
   component's own settings stay committed in the profile. The YAML compiler builds the kernel too
   (`BindingCatalogSession.java:89-90, 231-248`) and uses the same projection, so a profile with a
   forced inbox compiles. The component configuration is limited to 64 entries
   (`BindingIrV1.java:110-125`), which sixteen vaults with four keys each already fill; the vault
   list is therefore committed as one bounded canonical encoding that the provider expands for the
   existing settings parser, exercised with the 16-vault case at profile construction.
3. **Composite proof keys.** A component's physical key is
   `domain ‖ len(id) ‖ id ‖ u16(len(local)) ‖ local` (`CompositeCommitmentV1.java:51-67`). Every
   proof the vault, inbox and exit-mode scripts check uses fixed key prefixes that are script
   parameters (059-V2), today derived for the standalone layout
   (`AssetPaymentsSettings.java:845-864`, the vault pins,
   `examples/exit-app/.../ManifestDerivations.java:75-147`). A composite chain derives the physical
   prefixes for its component at genesis and instantiates the existing validators with them (new
   script hashes and addresses), and settings validation, the relayer, the user-exit builders,
   snapshots and the exit app use the same derivation. Without this, a composite chain has no
   trustless exit; M3 is gated on it. Genesis validates every derived parameter against its script
   bound (64 bytes) and refuses a component id that makes any too long: with a 22-character id the
   physical `ap/domain-status` key is already 65 bytes.
4. **Domain API.** The payments routes require the top-level machine id `asset-payments`
   (`AssetPaymentsDomainApi.java:164-169`). They resolve the payments component from the committed
   profile and use its scoped query paths (`components/<id>/…`). The payments capability manifest
   declares its query subjects, which a composite requires for every scoped path
   (`CompositeStateMachine.java:765-774`). Responses carry the resolved ingress topic for
   submissions (the compiler defaults it to `<componentId>.command.v1`) and the physical component
   key in every proof link. The settlement executor scopes its `CommittedClaims` queries the same
   way (`AssetSettlementExecutorFactory.java:98-110`), so the relayer discovers reserved claims on
   a composite chain.
5. **Effect quota signal.** The settlement flush parks its queue cursor only on
   `EffectLimitExceededException` (l.1688-1693); the composite's component emitter throws
   `IllegalStateException` on its quota (`CompositeStateMachine.java:948-953`). The component
   emitter raises `EffectLimitExceededException` instead, so 065-D6's round-robin holds on a
   composite chain. The payments component needs a non-zero `maxEffectsPerBlock`.
6. **No retirement of the custody owner.** After exit mode, payments supplies the frozen height as
   the proof-retention floor (l.1846-1859), and a composite asks only active components for floors
   (`CompositeStateMachine.java:474-484`). An ADR-015 profile change that retires a payments
   component is refused, so its floor and its liabilities never leave the profile.
7. **After-commit events.** The active profile's subscribed event ids reach the component's
   `apply` as a field of the routed execution context (`AppBlockExecutionContext`), set by
   `CompositeStateMachine` per block (today it calls `apply` without it, l.388-390). The composite
   keeps a pinned older workflow generation executable until its queue entries are gone. The dense
   per-component queue with stored origins, the capped drain in
   component order before message sources, the deferred outcome and position-based retry, the
   overflow counter, and the ban on `crossesTopicPolicy` for these bindings (above). Components
   without subscribed after-commit events are unchanged.

**Commands and rules.** Payments messages start with a version and the authentication kind
(`[1, kind, …]`); the action, asset and amount are inside the signed payload (`PaymentsMessageV1`,
`IntentEnvelopeV1`). So the kernel publishes descriptors for the three wire kinds with their signed
parts as **evidence**, and exposes the rule inputs as **verified facts**, established after
signature verification (031.3 §1.5 fact slot):

- `action`, `account`, `ownerKeyHash`, `viaSession`, `asset`, `toAccount`, `vaultId`, `recipient`;
- `amount` as a signed 64-bit integer. A composite refuses an intent whose amount exceeds 2^63−1
  with `AMOUNT_UNREPRESENTABLE` before rules run, so no rule ever sees a narrowed value. A user can
  split such a payment. The check lives in the kernel built for component mode (the provider
  constructs it with that flag), never in the standalone driver, so standalone parity holds above
  2^63−1. Tested at 2^63−1, 2^63 and 2^64−1.

Rules are written over facts, command-agnostic, as 031.3 does for the authenticated map. Value
views are exact-key reads (031.4 §1.1): `account` (the registration record), `hold`
(`ap/account-hold/<account>`), `frozen` (`ap/frozen/<vaultId>/<account>`), `kyc`
(`ap/kyc/<account>/<verifier>`) and `balance` (the
balance leaf: available amount and min-ADA credit). There is no reserved-total view, because the
ledger keeps no such total. Both leaf quantities are `u64`, so the view exposes each as a signed
64-bit integer **saturated** at 2^63−1, with a boolean `…Saturated` beside it. Comparisons with
any constant below 2^63−1 are then exact; a rule that must distinguish larger values reads the
flag.

Example, a KYC tier limit held in a governed map collection (the 031.4 §6.1 pattern):

```yaml
composite:
  components:
    - id: payments
      machine: asset-payments
      admission:
        - rule: kyc-tier
    - id: registry
      machine: authenticated-map-component
  rules:
    - id: kyc-tier
      deny: TIER_LIMIT_EXCEEDED
      reads:
        holder: { component: registry, namespace: holders, key: { fact: account } }
      require:
        - expr: 'facts.action != "TRANSFER" || (reads.holder.present
                 && facts.amount <= reads.holder.value.maxTransfer)'
```

**Events.** Declared events only for intent outcomes, for example
`asset-payments.transfer.accepted.v1 {intentId, from, to, asset, amount}`,
`asset-payments.withdrawal.reserved.v1 {claimId, account, asset, amount}`,
`asset-payments.session.authorized.v1 {account, grantId}`. Their account fields are the
**verified** account, never `context.sender` (the submitting node, §1.3).

**After-commit events from L1-driven steps** (maintainer decision, Q6: bindings fire on deposits and
payouts). The component's own `apply` declares three events: `asset-payments.deposit.recorded.v1
{depositId, account?, asset?, amount, status}` (no single asset for a `MIXED_ASSETS` record), `asset-payments.payout.confirmed.v1 {claimId,
recipient, asset, amount, l1TxId}`, emitted once per claim that newly becomes `PAID` (never for a
duplicate or mismatched observation; a claim leaf names the payout recipient, not a ledger
account), and `asset-payments.forced.recorded.v1 {requestId, account?, outcome}` (no account for a
`MALFORMED` request). Quantities are `u64`, so each is carried twice: as a signed 64-bit integer
saturated at 2^63−1 with a `…Saturated` flag, for conditions, and as an exact eight-byte unsigned
`…U64` field, for mappings that copy the amount. Building an event never fails the step. They fire **after** the step commits and can never undo it:

1. **When it enqueues.** Only in component mode, and only for an event that at least one binding of
   the active profile subscribes to. The composite passes the active profile's subscribed event
   ids to the component's `apply` for each block, so the component never relies on a set cached at
   construction. Each entry records the workflow generation it was enqueued under, and is drained
   against that generation's bindings even after a profile change (031.1 §5.9); a profile change
   cannot redirect or drop an already queued event. The standalone machine never writes the queue, and neither
   does a composite with no such binding. The step writes its event to a bounded per-component
   queue in the component's namespace, in the same write set as the step. The queue is dense: a
   header `~after/head` holds `head`, `tail` and `count`, slots are `~after/slot/<i mod 4096>`, and
   each entry carries a monotonic event id (separate from the slot) and its **authenticated
   origin**: the observation message's sender, height and index, kept as provenance separate from
   the execution context. The step's commit does not
   depend on the queue: if the queue is full, the step still commits, the header's overflow counter
   and last dropped id advance, and the doctor alerts.
2. **When it drains.** The event-binding workflow, which runs after the components in the same
   block, takes queued events as cascade sources before the block's message sources, in committed
   component order and then queue order, at most `afterEventsPerBlock` of them per block (a limit
   committed in the profile, default 32). Queued events may consume at most half of each block
   budget (derived commands, expression, crypto work, effects); the other half is reserved for
   message sources, so a stream of deposits cannot starve user payments. The component that drains
   first rotates by block height across components with a non-empty queue, so no component's head
   is deferred forever behind another's.
   Each event's source id is `blake2b-256("after" ‖ componentId ‖ eventId)`, which feeds 031.1
   §5.5's derived command identity. The cascade uses the stored origin's sender; targets see the
   origin height and index as provenance, and every execution-time check uses the draining block's
   height and timestamp.
3. **When it is final.** A cascade that completes or is rejected by a step is final: the event
   leaves the queue, and its `BindingReceiptV1` is the record; the receipt and the dequeue commit
   together. A cascade stopped by any budget (derived-command, expression, crypto work or effect
   capacity) is decided **by position**, against the after-event share of the budgets: if an
   earlier cascade already ran in this block, the
   engine returns a distinct **deferred** outcome before writing any receipt or claim, and the
   event stays at the head for the next block (a receipt would make the replay check skip it for
   good, EBW l.215-218); if it was the block's first cascade, on fresh budgets, it can never fit, so
   it is final, rejected with a receipt, and leaves the queue. So one oversized event cannot block
   the ones behind it, and every event fires
   exactly once unless the queue overflows.
4. **Authority.** 031.1 §1.7 gives a derived command its originator's sender; here that is the
   sender of the L1 observation message, a sequencing node, not a user. Targets that authorize by
   sender therefore see that node, and a binding can do only what it could do directly. The
   committed `crossesTopicPolicy` permission (app-layer/038), which lets a derived step cross a
   topic's writer policy, is forbidden on every step of a cascade whose source is an after-commit
   event: the after-commit origin is carried through the cascade and checked on each edge, not only
   the first, so this equivalence holds. A governed
   delegation policy that names what such bindings may write is the Q7 ADR (031.1 §13.5). M3
   confirms the principal an observation message carries and drills one target it can write.

This is framework item 7 below.

**Payments as a binding source.** For example, `transfer.accepted` to a merchant account marks an
order paid in an `authenticated-map`, atomically with the transfer.

**Payments as a binding target: atomic sequencing only.** A derived payment needs the account
owner's signature, which no binding can make (031.1 §5.11). The supported pattern is pass-through:
the source event exposes the signed message's parts as separate fields (version, authentication
kind, `COSE_Sign1`, `COSE_Key`), the binding copies each into the matching evidence field of the
payments command by direct field copy, and the command's bytes are therefore the user's original
message. Payments verifies it exactly as a direct submission. This gives **atomic sequencing, not
conditionality**: the signed intent is valid on the payments ingress by itself, and it is readable
by anyone who can read the holding component's state, so anyone can submit it directly before the
condition holds. The signer must accept execution at any time before `notAfterMs`. Conditional
release is the separate ADR of Q7.

### D9. Surfaces

- The 059-D18 trust label gains the asset's controls: "Issuer can freeze accounts", "Issuer can
  force transfers", "Issuer can pause transfers", "KYC required to send / to receive", with the
  admin's and each role's M-of-N key hashes and the trusted verifiers. Shown wherever
  `ISSUER_CONTROLLED` is.
- The payments client shows a frozen or held account, the refusal codes in plain words, and
  forced-transfer records, the pause, and the account's KYC status per asset. The domain API serves
  `ap/controls`, `ap/frozen`, `ap/account-hold`, `ap/issuer-pause`, `ap/kyc` and forced-transfer
  records.
- On the standalone form, the exit app needs no change: exits are unaffected (D4). On a composite
  chain it needs D8 item 3's key derivation.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I59 | No issuer control, account hold, admission rule, binding or engine limit refuses, drops or reverses an L1-driven step (deposit observation, payout confirmation, forced request, exit mode, wiring, shard bootstrap or anchor) or a governance command. A deposit is credited regardless of freezes and holds. A binding on an after-commit event runs only after its step has committed, and its outcome never changes that step. | D4, D6, D8 |
| I60 | Issuer controls exist only for a CIP-113 vault whose genesis registry entry declares them, are exercised only with at least the threshold of distinct signatures of the action's role holder or of the admin (both admins for `RotateAdmin`), apply only to that vault's asset, and are refused once exit mode is recorded. Powers are never added after genesis. Governance never sets the admin, a role, the KYC policy or a power. | D1, D2, D3, D6 |
| I61 | A forced transfer moves available balance of one asset between two registered accounts. It never changes the asset's total liabilities and never touches amounts reserved for claims or forced withdrawals. | D5 |
| I62 | A freeze, hold, pause or missing KYC never stops a deposit from crediting, nor the ledger from reserving and processing a forced withdrawal or a forced release (065-I58), nor any exit path of 059-D8g. Controls are enabled only on chains with that path configured. | D1, D4, D5a, D6, D6a |
| I63 | The standalone machine after D7 produces byte-identical state roots, receipts and effects to the machine before D7 for every existing fixture. | D7 |
| I64 | A command derived into `asset-payments` carries the user's signed envelope unchanged, and is verified as a direct submission would be. A derived payment that is refused rejects the whole cascade and consumes nothing. No binding creates payment authority. | D7, D8 |
| I65 | The ledger stores no personal data for KYC: an attestation holds only the account, the verifier, its times and a hash of the verifier's own record. An attestation counts only for assets whose current policy trusts its verifier, and only until its expiry or a later revocation. | D6a |

## 7. Compatibility

The payments formats and the framework are unreleased, so every identifier **stays v1**
(maintainer decision): existing formats (`RegistryEntryV1`, `PaymentsGovernanceV1`,
`BindingIrV1`, `BindingReceiptV1`, the composite profile) are amended in place, and new formats are
born `V1`. Amended structures change arity where needed, so old bytes fail decode instead of being
misread (the 031.3 §1.12 convention). Specifically:

- `RegistryEntryV1` gains the optional trailing `AssetControlsV1`; entries without it keep their
  bytes.
- New: `IssuerCommandV1` and topic `asset-payments.issuer`;
  `KycAttestationV1`, `KycPolicyV1` and topic `asset-payments.kyc`; `ForcedTransferRecordV1`;
  `ap/controls/`, `ap/frozen/`, `ap/account-hold/`, `ap/issuer-pause/`, `ap/kyc/`, the `~after/`
  queue and `AfterEventDroppedV1`; governance actions 7–9; after-commit event descriptors; refusal
  codes
  `ACCOUNT_FROZEN`, `RECIPIENT_FROZEN`, `ACCOUNT_HELD`, `RECIPIENT_HELD`, `ISSUER_POWER_ABSENT`,
  `ASSET_PAUSED_BY_ISSUER`, `KYC_REQUIRED`, `RECIPIENT_KYC_REQUIRED`, `THRESHOLD_TOO_LOW`,
  `NO_ESCAPE_HATCH`,
  and (composite only) `AMOUNT_UNREPRESENTABLE`.
- Framework (Part B): directly owned topics for declarative components, settings forwarding to
  composite children, composite proof-key derivation shared by the ledger, the scripts'
  parameters, the relayer and the exit tooling, component-scoped payments routes, and the
  component emitter's effect-limit exception, a bounded vault-list encoding for component
  configuration, and refusal to retire a payments component. Existing
  composites and kernels are unchanged.
- Existing devnet chains are re-created; no migration is offered.

## 8. Milestones

| Milestone | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| **M1** controls | D1–D6, D9 on the standalone machine | This ADR accepted | I59–I62 tested; DevKit drill with a controlled token of a Yano X test substandard variant whose token-specific third-party logic is permissioned, so the D1 listing check runs and passes, and a 2-of-3 admin: role assignment, freeze, refused transfer in and out, credited deposit, forced withdrawal of a frozen account reserved and paid, forced transfer, pause and resume, `RotateAdmin` with both signatures, account hold, relax. |
| **M1b** KYC | D6a | M1 merged | I65 tested; DevKit drill: an attestation reused by two assets, sender and receiver flags, expiry, revocation and replay of the older attestation, a verifier removed from the policy, a forced transfer to an unverified account refused, exits of an unverified account. |
| **M2** kernel | D7 | M1 merged | I63: byte parity on every existing fixture plus a differential run of random message sequences; standalone DevKit drill unchanged. |
| **M3** composite | D8: framework items 1–7, facts, views, events | M2 merged | On a composite chain on DevKit: the relayer discovers and pays a reserved claim; a forced withdrawal, a proof `Exit`, a `BalanceExit` and a `RefundUncredited` succeed; L1 observations are processed with every block budget exhausted; one rule (KYC tier from a governed map), one source binding, one pass-through target binding, one binding on a credited deposit that fires once after the deposit commits (also with the block budget exhausted, firing in the next block); static rejection of rules and bindings that name non-intent commands; I64 tested. |

M1 and M1b do not depend on M2 or M3.

## 9. Consequences

- A regulated CIP-113 issuer can list on a payments ledger with controls that match L1, applied to
  the named holder instead of the pooled vault.
- Holders of a controlled asset accept a stated issuer power over their ledger balance. Holders of
  every other asset keep 059's guarantee unchanged.
- A ledger freeze does not stop a holder leaving through the forced path. That is the cost of never
  locking funds; the issuer's lever on the exited tokens stays on L1, on the holder's own wallet.
- `asset-payments` joins the composable machines, so operators get the policy plane without a fork.
  A composite payments chain has its own script parameters and addresses.

## 10. Verification

- **Admin and roles:** with `FORCED_TRANSFER` set, `SetRole(forcedTransfer, 1-of-N)` and a
  `RotateAdmin` to a 1-of-N admin are refused `THRESHOLD_TOO_LOW`; an action signed by another
  role's holder writes nothing; the admin may sign
  any action; `SetRole` replaces a holder at the next command; `RotateAdmin` with only the old or
  only the new admin's signatures writes nothing; M-of-N met and not met, duplicate keys; a key
  valid only before a rotation; governance cannot set the admin, a role, the policy or a power.
- **Issuer commands:** an unauthenticated command, or one naming a vault without controls, writes
  nothing; the same `commandId` on two vaults; wrong domain or vault; expired; replayed
  `commandId`; power absent or relaxed; any command after exit mode; a forced transfer above
  available, of reserved funds, to self, to a frozen, held or unverified account, to an
  unregistered account, into an account at `MAX_U64`; pause and resume, with deposits, forced
  withdrawals and exits unaffected while paused.
- **KYC:** an attestation for an unregistered account writes nothing; a removed verifier cannot
  create new entries but its revocation of an existing one is stored; an attestation from an
  unknown verifier writes nothing; one attestation serves two
  assets that trust its verifier; expiry at the block time; a revocation, then a replay of the
  older attestation, which writes nothing; a verifier removed from the policy; each flag alone;
  deposits, voluntary withdrawals and exits of an unverified account.
- **Freeze and hold:** a frozen or held ADA account below the payout minimum in a
  `DEPOSITS_PAUSED` vault leaves by forced `ALL`, its claim paid by `Exit` and never entering a
  settlement batch; relaxing `FREEZE` lifts existing freezes;
  every row of the D4 table, for owner- and session-signed transfers; another
  asset of the same account unaffected; owner rotation does not lift a freeze; a frozen account
  below the forced minimum tops up by deposit and then withdraws everything.
- **I59:** deposits, payouts, forced requests, forced releases and exit mode for frozen and held
  accounts, compared against the unfrozen case.
- **I61:** total liabilities per asset before and after every forced transfer, in a property test
over
  random sequences of intents and issuer commands.
- **I63:** byte parity on the existing fixtures, including two ready settlement queues with one
  effect slot, the 16-grant expiry fixture (`AssetPaymentsStateMachineTest.java:352-366`), and
  business-refused intents that consume their markers, one with a receipt asset and amount and one
  without.
- **After-commit events:** an event fires once after its step commits; a rejected cascade is final;
  a budget-stopped event is retried next block without a receipt; a first-of-block cascade that
  cannot fit is final and does not block the queue (the poison head); the per-block drain cap
  leaves user messages their budget; the overflow record; no queue writes on a standalone chain or
  without a subscribing binding.
- **M3:** the exit drill on a composite chain; a 22-character component id refused; a stored
  balance of 2^63 read through the saturated view; two ready settlement queues with one component
  effect slot; L1 observations under exhausted budgets; a
  pass-through payment refused for insufficient balance rejects the cascade and leaves the intent
  unconsumed; the amount bounds.

## 11. Risks

- **Issuer key compromise** (of at least a threshold of a role's or the admin's keys) lets an
  attacker freeze,
  pause and force-transfer that asset's balances in the ledger until the issuer rotates the role or
  admin or members relax the powers, bounded by I61 (balances move to a registered, verified account
  and can be traced). Mitigation: M-of-N authorities with at least 2 admin keys for
  `FORCED_TRANSFER`, `SetRole`, `RotateAdmin`, `ASSET_CONTROLS_RELAX`, and the stated label.
- **A lost admin** (below its threshold) cannot be recovered, as in BaFin and CMTAT. The roles keep
  working, and members can still relax powers; the asset is otherwise frozen in its last
  configuration. Mitigation: the threshold and the issuer's key custody.
- **Verifier compromise** lets an attacker mark accounts as verified for assets that trust it, which
  only relaxes a refusal. Mitigation: `SetKycPolicy` removes the verifier, voiding its attestations.
- **Ledger authority out of step with L1** (an L1 admin change not mirrored by `RotateAdmin`).
  Mitigation: an onboarding obligation on the issuer to rotate on the ledger with every L1 admin
  change, or ask members to relax. The 061-D14 drift check is only a secondary signal: it watches
  the registry node's logic credentials, and an admin set kept in the substandard's own state need
  not move them.
- **A kernel regression** in M2 could change balances. Mitigation: I63 parity and the differential
  run.
- **Operator abuse of `ACCOUNT_HOLD`**: censorship, now visible in the decision history; exits
  remain (I62).

## 12. Production and audit gates

In addition to 059-§12 and 061's gates: an audit of the issuer command verification, of the
forced-transfer write set and of the KYC attestation checks; M2's parity evidence attached to its
PR; for M3, an audit of the composite
proof-key derivation across the ledger, scripts and exit tooling; the trust-label text reviewed for
every controlled asset before listing.

## 13. Decisions on the open questions

The maintainer decided r4's questions on 2026-12-01, and revised Q1 and Q3 for r6 to follow the
BaFin substandard and CMTAT:

- **Q1. Per asset, optional, configured at genesis; only the issuer admin manages roles** (r6).
  D2: an M-of-N issuer admin that assigns M-of-N role holders and rotates only with old and new
  signatures; no governance replacement and no operator recovery, as in both standards. (r5 had let
  governance replace the freeze authority; withdrawn in r6.)
- **Q2. A duplicate list in the ledger, not automatic mirroring.** Mirroring is not always possible.
  CIP-113 fixes no denylist format: each substandard manages user state its own way (CIP-113
  l.800-803), and an issuer may keep its list partly or wholly off-chain. Even the reference
  freeze-and-seize module, whose denylist is an on-chain sorted linked list of 28-byte credential
  hashes (`BlacklistNode {key, next}`, inserted and removed with the manager's signature,
  `validators/blacklist_mint.ak` at `dd94999e`), lists **L1 credentials**, and a ledger account is
  keyed by an account id whose owner key can rotate and need not be the holder's L1 smart-wallet
  credential. So the issuer keeps the ledger list itself, through D3's commands. A per-substandard
  observer that proposes freezes from an on-chain denylist is a possible later addition.
- **Q3. A frozen account neither sends nor receives; deposits still credit** (r6). As in BaFin and
  CMTAT (D4). r5's receive option is withdrawn.
- **Q8. KYC is optional per asset, as in BaFin** (r6). Native verifier-signed attestations in the
  payments machine, reusable across assets; in the composite form, a shared role-gated registry
  read by an admission rule can be added as an extra allowlist, never in place of native KYC
  (D6a).
- **Q5. Account hold is domain-wide** (D6).
- **Q6. Bindings fire on deposits and payouts** as after-commit events (D8), never able to undo the
  L1-driven step.
- **Q7. Conditional payments, program accounts and a delegation policy for bindings get a separate
  ADR.**

## 14. Alternatives considered

- **Admission rules only, no native controls.** Rejected: rules need the composite form (031.3
  §5.13), so standalone chains would get nothing, and rules cannot express a forced transfer (they
  only refuse).
- **Governance assigning issuer roles** (r5). Rejected in r6: both standards leave role management
  to the issuer admin, and an operator able to name who freezes or moves balances is a power over
  holders that regulated issuers do not grant.
- **KYC as a new state machine.** Rejected: a standalone chain runs one machine, so it could not be
  used there, and in a composite an `authenticated-map` collection with verifier roles already
  provides it (D6a).
- **KYC proofs attached to every transfer** (BaFin's on-chain form). Rejected for the ledger: the
  sender cannot attach the receiver's proof without fetching it, and stored attestations need no
  per-transfer data.
- **Forced transfer through a binding.** Rejected: a binding acts with the originator's authority
(031.1
  §5.11); it cannot debit an account the originator does not own.
- **Leave everything to L1.** Rejected: §1.1's two problems remain.
- **Every payments message as a kernel step, with a block-boundary hook** (r1). Rejected in r2:
  L1-driven steps would run under the cascade engine's limits and failure semantics, which can drop
  them, and the settlement flush cannot be expressed as one pure plan.
- **Deposits to a frozen account recorded `UNCREDITED`** (r1). Rejected in r2: dedicated vaults
  have no holder-driven release in normal mode, so such a deposit could not be recovered.
- **An adapter so the inline machine can be a step.** Rejected by 031.1 §13.10; plan form is the
  contract.
- **Controls for every asset.** Rejected by D1: it would give the operator or an issuer powers that
  the asset itself does not have.

## 15. Related findings (out of scope)

- A BaFin substandard adapter (deposits, settlement payouts and holder `Exit`s with the denylist
  and KYC proofs its transfer logic requires) is needed before a BaFin token can be listed (D1).

- 061-D14 item 7 (a vault seizure's loss falls on the last to exit) remains for seizures made on
  L1. D5 removes the reason to make them but cannot prevent them.

## Revision history

- r1 (2026-12-01): initial draft, from the maintainer's questions on composing `asset-payments` with
  declarative bindings and on CIP-113 blacklist, freeze and seize rules.
- r2 (2026-12-01, responds to review round 1 of `3fae908e7` by Fable, F1–F12, and Codex, C1–C17):
  - Deposits always credit; a freeze or hold refuses transfers and voluntary withdrawals only (F7,
    C2, C3; D4, D6, I59, §14).
  - Controls require the configured escape hatch (C10; D1, I62).
  - Authority follows L1: `RotateAuthority`, and members' clear-only `ASSET_CONTROLS_RELAX` in v1;
    listing check of powers against the substandard (F8, C8; D2, D3, Q4 decided).
  - Issuer commands refused after exit mode; asset status stated; `to` not held; seizure write set
    stated (F11, C9; D3, D5).
  - D4's closing text corrected: a ledger freeze is not a lock, and the forced path's recipient is
    any payable smart wallet (F10).
  - 061 amendment extended to §3, D14 item 2 and §13a (F12).
  - Part B rebuilt: only intents are kernel commands; L1, governance and issuer topics run in the
    component's own `apply`, outside the cascade engine; no block-boundary hook (F1, F6, C6, C13,
    C14; D7, D8).
  - Business refusals are `Rejected`, with the standalone driver keeping marker and receipt, and a
    refused derived payment rejecting the cascade (F4, C12; D7, I63, I64).
  - Framework work listed: owned topics for declarative components, settings forwarding, composite
    proof keys with an M3 exit drill, component-scoped domain API (F2, F3, C4, C5, C7, C17; D8, M3).
  - Rules read verified facts, not command fields; exact-key views; amounts above 2^63−1 refused in
    a composite (F5, C11, C15, C16; D8).
  - Pass-through gives atomic sequencing only; conditional payment moved to Q7 (F9; D8).
  - C1 (exits of a CIP-113 asset depend on the issuer) is the existing 061-D14 label, decided by
    the maintainer; stated in §1.5, no change in this ADR.
  - Nits: observation branches, "two framework additions", optional trailing element, `ISSUER_HOLD`
    wording (F12).
- r3 (2026-12-01, responds to review round 2 of `112170c0f`; Fable APPROVED r2 and decided C1: no
  change, the existing 061-D14 label):
  - F13 → D3 order of checks: authenticate first, write nothing on failure or for a vault without
    controls; marker keyed by `(vaultId, commandId)`; §10.
  - F14 → D7: the kernel returns the receipt's asset and amount with a rejection; §10 fixtures.
  - F15 → D8 framework item 5: the component emitter raises `EffectLimitExceededException`;
    non-zero `maxEffectsPerBlock`; §10 M3 case.
  - F16 → D1: `ACCOUNT_HOLD` refused with `NO_ESCAPE_HATCH`; D8: the amount check lives in the
    component-mode kernel.
  - Codex round 2 (of `112170c0f`):
    - C1 → D1 wording: the escape hatch is subject to the issuer's L1 rules for a CIP-113 asset
      (Fable's decision stands: no design change).
    - C3 → D4: a frozen or held account's forced `ALL` is reserved below the minimum, with the
      payout's missing lovelace added from non-vault inputs (059-V5).
    - C4 → D8 item 3: derived parameters validated against the 64-byte bound.
    - C7, C21 → D8 item 2: the compiler uses the settings projection; vault list as one bounded
      encoding.
    - C11 → D8: pass-through by field copy of the message's parts.
    - C17, C19, C22 → D8 item 4: query subjects declared; resolved ingress and physical keys in
      responses; executor queries scoped.
    - C18 → D2: a freeze is effective only while `FREEZE` is set; `SEIZE ⇒ FREEZE` after relax.
    - C20 → D8 item 6: a payments component is never retired.
    - C23 → D8: saturated balance view with a flag.
    - C24 → D5: checked transfer, `BALANCE_OVERFLOW`, exact write set.
    - C8 (rotation by ledger keys without L1 evidence) **disputed**: the authority is the issuer,
      trusted for its own asset under `ISSUER_CONTROLLED`; L1 evidence of the admin set is
      substandard-specific (Q2's reason), and members' `ASSET_CONTROLS_RELAX` is the remedy when
      the ledger authority and L1 diverge. Left to the final reviewer.
- r4 (2026-12-01, responds to review round 3 of `9df2bfcaa`; Fable APPROVED r3 and decided C8: keep
  the design, no L1 evidence and no disabling):
  - F17 → D4: a sub-minimum forced claim of a frozen or held account is reserved but never queued,
    paid by `Exit`; amends 059-D7 and 059-D8g R3 for those accounts; §10.
  - F18 → D1 and §11: the principle is kept by the issuer, not enforced; the ledger authority can
    diverge from L1; an issuer onboarding obligation, with the drift check as a secondary signal.
- r5 (2026-12-01, maintainer decisions on Q1–Q7):
  - Q1 → D2: controls per asset, optional, genesis-configured; two authorities, the freeze authority
    replaced by governance (`ASSET_FREEZE_AUTHORITY`, code 10), the seize authority only by the
    issuer's `RotateAuthority`; D1, D3, D6, I60, §10.
  - Q2 → §13: a duplicate ledger list kept by issuer commands; why automatic mirroring is not always
    possible, checked against the freeze-and-seize module at `dd94999e`.
  - Q3 → D2, D4: `FREEZE_BLOCKS_RECEIVE`, set by default; account holds always refuse transfers in.
  - Q5 → D6 unchanged (domain-wide).
  - Q6 → D8: after-commit events from deposits, payout confirmations and forced records, through a
    bounded queue drained by the workflow; framework item 7; I59; M3.
  - Q7 → separate ADR, now also covering a delegation policy for bindings.
  - Every identifier stays v1 (§7).
- r6 (2026-12-01, maintainer decision: follow the BaFin CIP-113 substandard and CMTAT):
  - D2 rewritten: an M-of-N issuer admin per controlled asset that holds every role, assigns role
    holders (`freezer`, `forcedTransfer`, `pauser`, `kycManager`) and rotates only with old and new
    signatures; governance never sets the admin or a role (Q1 revised; `ASSET_FREEZE_AUTHORITY`
    withdrawn); listing requires a 2-key admin with `FORCED_TRANSFER`.
  - D3: actions `ForcedTransfer`, `RotateAdmin`, `SetRole`, `PauseTransfers`, `SetKycPolicy`.
  - D4: a frozen account neither sends nor receives (Q3 revised; the receive option withdrawn).
  - D5: seizure renamed forced transfer; destination unfrozen, unheld and, with KYC, verified.
  - D5a new: issuer transfer pause. D6a new: optional per-asset KYC by verifier attestations (Q8).
  - §3, §4 (BaFin substandard and CMTAT pinned), D8 views and topics, D9, I60, I62, new I65, §7,
    M1, new M1b, §10, §11, §12, §13, §14 updated.
- r7 (2026-12-01, responds to review round 4 of `58e68e03b` by Fable, F19–F24, and Codex, C25–C39
  plus C1, C3, C8, C15 reopened):
  - F19, C30, C31 → D8 step 3: retry decided by position; a deferred outcome writes no receipt;
    receipt and dequeue commit together; covers every budget.
  - F20 → D8 step 2: `afterEventsPerBlock` cap. F21 → step 1: enqueue only in component mode and
    only for subscribed events.
  - C32, C34 → D8 steps 1–2: dense queue with header, event ids separate from slots, stored
    authenticated origin, drain in committed component order, execution checks at the draining
    block.
  - C33, C15 → D8 events: payout events per newly `PAID` claim with the recipient, optional
    account, saturated `u64` quantities; building an event never fails the step.
  - C35 → D8 step 4: `crossesTopicPolicy` forbidden on after-commit bindings.
  - F22, C27, C29 → D6a: signed canonical body, domain and verifier bound to the verified payload,
    forward-skew bound, revocations accepted for stored pairs.
  - C28 → D6a: the composite registry is an additional allowlist without expiry or forced-transfer
    checks; native KYC is what D5, D6a and I65 promise.
  - C36 → D6a: flags are Yano X policy; the label shows L1 checks separately.
  - F23, C38 → D2: declared key sets, M-of-N as this ADR's addition, threshold of at least 2 for
    the admin and every forced-transfer holder.
  - F24, C39 → D2, D3, D5, D5a: attributions corrected; forced transfer allowed during a pause, as
    in CMTAT; verified destination cited to the BaFin README.
  - C3 → D4: the supplemented forced `ALL` covers a positive credit and issuer-paused assets.
  - C37, C1 → D1: members' `TRANSFERS_PAUSED` refuses transfers only; an L1 pause is listed among
    the issuer's powers on the label.
  - C25 → D1, M1, §15: controls only for substandards with a working Yano X adapter; a BaFin
    adapter is a prerequisite for a BaFin token; the M1 drill uses the test substandard.
  - §10 after-commit cases; M3 framework items 1–7; I65 moved; §11 threshold wording.
  - Disputed, for the final reviewer: C8 (the admin may sign any role's action, as CMTAT's admin
    holds every role) and C26 (forced transfer during an issuer pause, as in CMTAT).
- r8 (2026-12-01, Fable APPROVED r7 and decided C8 and C26: keep the design):
  - F25 → D2: the threshold of at least 2 for forced-transfer authorities is a consensus check on
    genesis, `SetRole` and `RotateAdmin` (`THRESHOLD_TOO_LOW`); §7, §10.
- r9 (2026-12-01, Codex round 5 of `6f3a8bea3`, C1–C44; C1, C8 and C26 stand as decided by Fable):
  - C3 → D4: the supplemented forced `ALL` applies to every account.
  - C28 → D5, Q8: the composite registry is never a substitute for native KYC.
  - C27, C29, C44 → D6a: the verified key hash; ordering by a verifier sequence; known verifiers
    whose attestations and revocations are always stored.
  - C15, C33 → D8 events: exact `u64` fields beside the saturated ones; optional asset.
  - C31, C32, C35, C41, C42, C43 → D8 after-commit: rotating drain order, origin as provenance,
    the topic-policy ban on every descendant step, half of each budget reserved for messages, the
    workflow generation pinned at enqueue, subscribed ids passed to the component per block.
  - C40 → M1: the drill uses a test substandard variant with permissioned third-party logic.
- r10 (2026-12-01, Fable APPROVED r9):
  - F26 → D6a: attestations only for registered accounts; an untrusted known verifier only updates
    existing pairs; §10.
  - F27 → D8 item 7: the subscribed ids ride the routed execution context; pinned generations stay
    executable until drained.
- r11 (2026-12-02, M1 code review K8): D2 states the wire form (`[]` for an absent value, `0`/`1`
  for a boolean, the 32-byte `GatewayDomain` id), matching the codec.
- r12 (2026-12-02, M1b code review R6): D3 and D6a state the CIP-8 signing-address network rule
  the implementation applies to issuer commands and attestations.
- r13 (2026-12-02, M1b code review J1): `seq` is bounded to 0..2^63−1, the range the codec carries.
- r14 (2026-12-02, UI implementation feedback): issuer commands get their own expiry window,
  `controls.issuer-max-ttl-ms` (default 24 h, at most 7 days), so multi-signature collection across
  people fits (D3).
- r15 (2026-12-03, M3 code review M1): a composite payments component always needs the escape hatch
  (D8), since rules, bindings and limits can refuse its withdrawals.
- r16 (2026-12-03, ADR-059 r28): D7 receipts become outcome records; `TransitionPlan` gains `outcomes`;
  admission refuses expired intents using the tip timestamp; components only report retention; the parity
  harness covers it.
