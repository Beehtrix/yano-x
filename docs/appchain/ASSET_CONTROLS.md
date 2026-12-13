# Asset controls in the payments ledger

The `asset-payments` machine (ADR-059) lets an issuer of a CIP-113 token apply the token's rules inside the ledger,
and lets the ledger's members put one account on hold. This page is the reference for what ADR-066 milestones M1
and M1b add to a standalone payments chain: the genesis settings, issuer commands, KYC attestations, what each
control refuses, the members' governance actions, the domain API, the refusal codes and the trust labels.

## At a glance

| | |
|---|---|
| Who controls | The asset's **issuer admin** (M-of-N keys) and the role holders it assigns: `freezer`, `forcedTransfer`, `pauser`, `kycManager` |
| Which assets | CIP-113 vaults of a substandard with a working Yano X adapter (today `yano-x-test`) that declare `vaults.N.controls.*` at genesis |
| Powers | `FREEZE` (bit 0), `FORCED_TRANSFER` (bit 1, needs `FREEZE`), `PAUSE` (bit 2), `KYC` (bit 3) |
| Issuer topic | `asset-payments.issuer`, message body `IssuerCommandV1` |
| KYC topic | `asset-payments.kyc`, message body `KycAttestationV1`, signed by a trusted verifier |
| Members' actions | `ACCOUNT_HOLD` (7), `ACCOUNT_RESUME` (8), `ASSET_CONTROLS_RELAX` (9) on `~governance/asset-payments` |
| State | `ap/controls/<VaultId>`, `ap/frozen/<VaultId>/<AccountId>`, `ap/issuer-pause/<VaultId>`, `ap/account-hold/<AccountId>`, `ap/issuer-receipt/<VaultId><CommandId>`, `ap/forced-transfer/<u64>`, `ap/kyc/<AccountId>/<verifier>`, `ap/kyc-verifier/<verifier>` |

No control refuses or drops a deposit, a payout confirmation, a forced withdrawal, a forced release, exit mode, wiring
or a governance command. Every holder can always leave through the escape hatch, so controls are allowed only on a
chain that configures it (`forced.*` and `exit-mode-observer-id`). For a CIP-113 asset that exit stays subject to the
issuer's own L1 rules, as the `ISSUER_CONTROLLED` label states.

## Genesis settings

Controls are per asset and optional. They are consensus configuration under `machines.asset-payments.`, part of the
settings digest, and stored as the twelfth element of the vault's `RegistryEntryV1`. A vault without them keeps its
registry bytes.

| Key | Meaning |
|---|---|
| `vaults.N.controls.powers` | Required. Comma-separated `FREEZE`, `FORCED_TRANSFER`, `PAUSE`, `KYC`. |
| `vaults.N.controls.admin.threshold` | Required. M of the admin's M-of-N, 1 ≤ M ≤ N ≤ 8. |
| `vaults.N.controls.admin.keys` | Required. Comma-separated 28-byte key hashes, lowercase hex. |
| `controls.issuer-max-ttl-ms` | Chain-wide, only with controls: how far past the block time an issuer command's `notAfterMs` may lie. Default 24 hours, at most 7 days, so signatures can be collected across people. |
| `vaults.N.controls.roles.<role>.threshold`, `.keys` | Optional initial holder of `freezer`, `forced-transfer`, `pauser` or `kyc-manager`. Absent means only the admin. |
| `vaults.N.controls.kyc.require-sender`, `.require-receiver` | With `KYC`: the initial policy's flags, `true` or `false` (default `false`). |
| `vaults.N.controls.kyc.verifiers` | With `KYC`: up to 8 trusted verifier key hashes, comma-separated lowercase hex (default none). |

Genesis is refused when:

- the vault is not a CIP-113 vault, or its `cip113.substandard` has no working Yano X adapter;
- the chain has no escape hatch (`forced.*` and `exit-mode-observer-id`);
- `FORCED_TRANSFER` is declared without `FREEZE`, a role holder is given for a power that is not declared, or
  `kyc.*` is given without `KYC`;
- with `FORCED_TRANSFER`, the admin or the `forced-transfer` holder has a threshold below 2 (`THRESHOLD_TOO_LOW`), so
  no single key can move a balance.

Example:

```properties
machines.asset-payments.vaults.1.controls.powers=FREEZE,FORCED_TRANSFER,PAUSE
machines.asset-payments.vaults.1.controls.admin.threshold=2
machines.asset-payments.vaults.1.controls.admin.keys=<key1>,<key2>,<key3>
machines.asset-payments.vaults.1.controls.roles.forced-transfer.threshold=2
machines.asset-payments.vaults.1.controls.roles.forced-transfer.keys=<key4>,<key5>
machines.asset-payments.vaults.1.controls.roles.pauser.threshold=1
machines.asset-payments.vaults.1.controls.roles.pauser.keys=<key6>
```

Powers are fixed at genesis: no command adds or widens one. The ledger cannot read L1 logic, so members also run a
**listing check** before they admit such a genesis: the substandard's adapter must serve the asset's registry node,
whose transfer hook must be a script, and the node must permission its token-specific third-party logic to a
designated key (061-D12 requirement 1). The `asset-settlement` reconciliation task runs this
check (`Cip113L1.controlsListingRefusal`) and logs an error naming the vault and the reason when a listing fails, for
example `THIRD_PARTY_LOGIC_PERMISSIONLESS`, `TRANSFER_HOOK_UNSUPPORTED` or `NO_ADAPTER`. The devnet drill runs the
same check (`Cip113Devnet controls-listing`, part of `all`). It is node-local and never consensus; the members' remedy
is `ASSET_CONTROLS_RELAX`.

`qa/harness/asset-gateway/DEVKIT_CONTROLS_DEMO.md` runs the whole M1 and M1b drill on a three-node Yaci DevKit chain
with a controlled CIP-113 vault, step by step with each expected result.

## Issuer commands

An issuer command is the body of an ordinary message on `asset-payments.issuer`, in the strict contract CBOR subset.
An absent value is the empty array `[]` and a flag is `0` or `1`.

```
IssuerCommandV1 = [body, [+ [key_hash(28), cose_sign1, cose_key]]]       ; 1-16 signatures, one per key
IssuerBodyV1    = [domain_id(32), vault_id(32), action, command_id(32), not_after_ms]
action = [0, account(28), reason_hash(32)]                   FreezeAccount    freezer
       / [1, account(28)]                                    UnfreezeAccount  freezer
       / [2, from(28), to(28), amount, reason_hash(32)]      ForcedTransfer   forcedTransfer
       / [3, new_admin : Authority]                          RotateAdmin      current admin and new admin
       / [4, role : 0..3, holder : Authority / []]           SetRole          admin
       / [5, paused : 0 / 1, reason_hash(32)]                PauseTransfers   pauser
       / [6, policy : KycPolicyV1]                           SetKycPolicy     kycManager
KycPolicyV1 = [require_sender : 0 / 1, require_receiver : 0 / 1, [* verifier(28)]]   ; 0-8 verifiers, ascending
Authority = [threshold, [+ key_hash(28)]]                    ; keys ascending
```

- `domain_id` is the chain's `GatewayDomain` id. Each signature is a CIP-30 `signData` (`COSE_Sign1`) over the exact
  body bytes, by a key whose hash is `key_hash`.
- The action's role holder, or the admin, must reach its threshold with distinct keys; key sets never combine. The
  admin may sign any action. `SetRole` needs the admin, and `RotateAdmin` needs both the current admin's threshold and
  the new admin's.
- `reason_hash` commits to the issuer's off-ledger reason, such as a court order. The ledger stores it and does not
  interpret it.

**Order of checks.** A command that does not decode, names another domain or a vault without controls, has expired,
lies further out than `controls.issuer-max-ttl-ms`, or misses its threshold writes **nothing**. A replay of the same
`(vault_id, command_id)` writes nothing. Every other command consumes a single-use marker and writes one
`IssuerReceiptV1`, applied or refused, which keeps the signed `reason_hash` of a freeze, a forced transfer, a pause
or a resume: `EXIT_MODE` once exit mode is recorded, `ISSUER_POWER_ABSENT` when the action's
power is not set (`RotateAdmin` needs any power), then the action's own checks. The asset's status (`ISSUER_HOLD`,
`TRANSFERS_PAUSED`, ...) does not affect issuer commands.

**Freeze.** A frozen account neither sends nor receives the asset, and cannot withdraw it voluntarily. The issuer may
freeze any account id, registered or not, so a sanctioned holder can be frozen before it first appears.

**Forced transfer.** Moves available balance between two registered, different accounts through the same checked
transfer as a user payment. It never touches amounts reserved for claims, refuses a frozen or held destination and a
`u64` overflow (`BALANCE_OVERFLOW`), works during an issuer pause, and writes a `ForcedTransferRecordV1`. The asset's
total liabilities never change.

**Pause.** `PauseTransfers(true)` refuses every transfer and voluntary withdrawal of the asset until
`PauseTransfers(false)`. Forced transfers stay possible.

**KYC policy.** `SetKycPolicy` replaces the asset's flags and trusted verifiers. Removing a verifier ends the effect of
all its attestations for that asset at once.

A freeze, a pause or a KYC policy is effective only while its power bit is set: when members relax `FREEZE`, every
existing freeze of that vault becomes inert, and relaxing `KYC` ends the KYC checks.

## KYC attestations

A trusted verifier states that an account passed its KYC, until an expiry. The ledger stores no personal data: an
attestation holds the account, the verifier, a sequence number, two times and a hash of the verifier's own record.

```
KycAttestationV1 = [domain_id(32), account(28), verifier(28), seq, issued_at_ms, expires_at_ms, claims_hash(32),
                    cose_sign1, cose_key]
```

- The verifier's CIP-30 `signData` covers the first seven elements as one canonical array. `domain_id` is the chain's
  `GatewayDomain` id, `verifier` the hash of the signing key, and `expires_at_ms = 0` a revocation.
- **Order is the verifier's `seq`, never time.** Each `(account, verifier)` pair keeps its latest entry; a new one is
  accepted only with a greater `seq`. Times decide validity only, so a clock-skewed attestation cannot shadow a later
  revocation, and replaying an older attestation writes nothing.
- **Known verifiers.** A verifier becomes known when any asset's policy first lists it, at genesis or by
  `SetKycPolicy`, and stays known. A message from an unknown verifier writes nothing. An attestation is accepted only
  for a registered account. While no asset trusts a known verifier, it may only update pairs that already have an
  entry, so its revocations are never lost but it cannot create new entries.
- One entry at `ap/kyc/<account>/<verifier>` serves every asset that trusts the verifier.
- `seq` and the times are `0..2^63-1`.
- The asset's controls show the ledger's flags (`ledgerRequireSender`, `ledgerRequireReceiver`) apart from the
  substandard's own L1 KYC checks (`l1Kyc`, `NONE` for `yano-x-test`).

An account is **verified** for an asset when it holds an entry from one of the asset's current verifiers whose
`expires_at_ms` is after the block time. With `require_sender`, a transfer out of an unverified account is refused
`KYC_REQUIRED`; with `require_receiver`, a transfer in to one is refused `RECIPIENT_KYC_REQUIRED`. A forced transfer's
destination must always be verified. Deposits, voluntary withdrawals, `CLAIM_DEPOSIT`, `RELEASE_DEPOSIT`, forced
withdrawals and releases, and exits are never gated.

## What a control refuses

| Activity | Freeze (one asset) or hold (every asset) | Issuer pause |
|---|---|---|
| Transfer out, owner- or session-signed | `ACCOUNT_FROZEN` / `ACCOUNT_HELD` | `ASSET_PAUSED_BY_ISSUER` |
| Transfer in | `RECIPIENT_FROZEN` / `RECIPIENT_HELD` | `ASSET_PAUSED_BY_ISSUER` |
| Voluntary withdrawal | `ACCOUNT_FROZEN` / `ACCOUNT_HELD` | `ASSET_PAUSED_BY_ISSUER` |
| Deposits, `CLAIM_DEPOSIT`, `RELEASE_DEPOSIT` | unchanged | unchanged |
| Forced withdrawal, proof `Exit`, `BalanceExit`, exit mode | unchanged | unchanged |
| Session authorize and revoke, owner rotation | allowed; a rotation keeps the freeze | allowed |

A missing KYC refuses only transfers, and only the side its flag names (`KYC_REQUIRED`, `RECIPIENT_KYC_REQUIRED`).

**Small balances.** A forced `ALL` whose amount or min-ADA credit is positive but below `min-ada-payout` is reserved
anyway, for any account. Such a claim is never queued for a co-signed `Settle`; it is paid by the permissionless
`Exit`, whose builder adds the missing lovelace from its funding inputs. An exact amount below the minimum, or `ALL` of
an empty balance, is still `BELOW_MINIMUM`. The withdrawals route reports such a claim with lifecycle `EXIT_ONLY`.

## Members' governance

These are governed commands on `~governance/asset-payments`, decided by the membership threshold like the existing
`ASSET_*` actions. Each decision is kept in the governance history.

| Code | Command | Effect |
|---|---|---|
| 7 | `[7, account(28), reason_hash(32)]` `ACCOUNT_HOLD` | Holds the account for every asset. Refused `NO_ESCAPE_HATCH` without `forced.*`, `ALREADY_HELD` when held. It may name any account id, registered or not. |
| 8 | `[8, account(28)]` `ACCOUNT_RESUME` | Lifts the hold; `NOT_HELD` otherwise. |
| 9 | `[9, vault_id, powers]` `ASSET_CONTROLS_RELAX` | Clears the given power bits, never sets one. Clearing `FREEZE` also clears `FORCED_TRANSFER`, and clearing `PAUSE` ends a pause. `NO_CONTROLS` or `NO_CHANGE` otherwise. |

Members never set the admin, a role, the KYC policy or a power.

## Domain API

These routes sit beside the other payments routes under `chains/{chain_id}/payments/`. All are read-only, and each
fact carries its state key and proof path.

| Route | Answers |
|---|---|
| `GET vaults/{vault_id}/controls` | The declared and current controls: powers, the admin's and each role's M-of-N (`heldByAdmin` when unassigned), the issuer pause, the trust labels |
| `GET accounts/{account_id}/controls` | The account's hold, and per controlled asset whether it is frozen, paused or KYC-verified now; `transfersEnabled`, `canSend` and `canReceive` combine the members' status, the issuer pause, the freeze, the hold and the KYC flags |
| `GET accounts/{account_id}/kyc` | Per controlled asset: the KYC policy's flags, each trusted verifier's entry (`seq`, times, revoked) with its proof, and whether the account counts as verified |
| `GET kyc/verifiers?before=&limit=` | The known verifiers, newest first, each with the assets whose current policy trusts it |
| `GET kyc/entries/{account_id}/{verifier}` | The stored entry of one account and verifier (`seq`, `issuedAtMs`, `expiresAtMs`, `claimsHash`, `revoked`) with its proof, whether the verifier is known and which assets trust it now; it is read whether or not the verifier is still trusted, and is 404 `KYC_ENTRY_NOT_FOUND` when the pair has no entry |
| `POST kyc/attestations/encode` | The `bodyHex` a verifier signs, from `{account, verifier, seq, issuedAtMs, expiresAtMs, claimsHash}` |
| `POST kyc/attestations/message` | The assembled attestation from `bodyHex`, `coseSign1Hex` and `coseKeyHex`, pre-checked as the ledger will: signature and network, a known verifier, a registered account, a greater `seq`, and an untrusted verifier only updating an existing pair |
| `GET forced-transfers?account=&vault=&before=&limit=` | Forced-transfer records, newest first, for one account and/or one vault, or all |
| `GET vaults/{vault_id}/frozen?before=&limit=` | The accounts the vault's issuer froze and that stay frozen, most recently first frozen first (a refreeze keeps an account's place), with `freezeEffective` (the `FREEZE` power still set) |
| `GET vaults/{vault_id}/issuer-receipts?before=&limit=` | The vault's issuer receipts, newest first, each with its plain-words reason |
| `GET issuer-receipts/{vault_id}/{command_id}` | An issuer command's receipt: outcome, reason and its plain-words text |
| `GET refusal-codes` | The refusal codes in plain words |
| `POST issuer-commands/encode` | The `bodyHex` every signer signs, from a JSON action such as `{"type": "FREEZE_ACCOUNT", "account": ..., "reasonHash": ...}` |
| `POST issuer-commands/message` | The assembled message from `bodyHex` and each signer's `{coseSign1Hex, coseKeyHex}`, pre-checked against the controls committed now |

Like `intents/message`, the message routes never submit. KYC validity in these routes is judged at the timestamp of
the committed block they read (`checkedAtBlockTimeMs`, `checkedAtHeight`), as a transition at that height would judge
it. If a node cannot give that block's time at a committed height, `verified`, `validNow` and the KYC part of
`canSend` and `canReceive` are `null` (unknown), never `false`; a freeze, hold or pause still answers `false`. The
encode routes take unsigned values as JSON integers or decimal strings and refuse fractions and exponents with a 400;
`seq`, `issuedAtMs`, `expiresAtMs` and `notAfterMs` are `0..2^63-1`, and a well-formed larger one, of any length, is
refused `OUT_OF_RANGE` (422). The client
posts `submitBody` to the host's ordinary messages route. The `info` route also shows a controlled vault's current controls and, on a chain with controls,
`issuerMaxTtlMs`.

## Refusal codes

| Code | Meaning |
|---|---|
| `ACCOUNT_FROZEN` / `RECIPIENT_FROZEN` | The issuer froze the sender or the recipient for this asset |
| `ACCOUNT_HELD` / `RECIPIENT_HELD` | Members hold the sender or the recipient, for every asset |
| `ASSET_PAUSED_BY_ISSUER` | The issuer paused the asset's transfers and withdrawals |
| `ISSUER_POWER_ABSENT` | The asset does not give its issuer this power, or members removed it |
| `THRESHOLD_TOO_LOW` | With `FORCED_TRANSFER`, the admin or a `forcedTransfer` holder below 2-of-N |
| `NO_ESCAPE_HATCH` | `ACCOUNT_HOLD` on a chain without the forced-withdrawal path |
| `KYC_REQUIRED` / `RECIPIENT_KYC_REQUIRED` | The asset requires a valid KYC attestation from the sender or the recipient (a forced transfer's destination always) |

Issuer receipts can also carry `EXIT_MODE`, `NOT_FROZEN`, `NOT_PAUSED`, `SELF_TRANSFER`, `UNKNOWN_ACCOUNT`,
`UNKNOWN_RECIPIENT`, `BAD_AMOUNT`, `INSUFFICIENT_BALANCE` and `BALANCE_OVERFLOW`, and the members' decisions on the
controls `NO_CONTROLS`, `NO_CHANGE`, `ALREADY_HELD` and `NOT_HELD`. `refusal-codes` gives each of them in plain words.

## Trust labels

A controlled asset keeps `ISSUER_CONTROLLED` and adds one label for each power:
`ISSUER_CAN_FREEZE_ACCOUNTS`, `ISSUER_CAN_FORCE_TRANSFERS`, `ISSUER_CAN_PAUSE_TRANSFERS` and `KYC_POLICY`. A
vault's entry shows the powers declared at genesis. The `controls` view shows the ones still set, with the admin's and
each role's M-of-N key hashes.

## Read more

- [ADR-066](../../adr/066-asset-controls-and-composable-payments.md): the decision, invariants I59-I65, and M2-M3
- [Asset gateway, Cardano runtime plugin](../../capabilities/asset-gateway-cardano/README.md): CIP-113 vaults,
  the escape hatch and the reconciliation task
