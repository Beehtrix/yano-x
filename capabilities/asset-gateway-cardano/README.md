# Asset gateway, Cardano runtime plugin

This module is the runtime bundle `org.yanoproject.x.asset-gateway.cardano` of ADR-059. It contributes the gateway's
L1 observers (`asset-vault-deposit-v1`, `asset-vault-payout-v1`, `asset-anchor-v1`, `asset-shard-bootstrap-v1`,
`asset-exit-mode-v1`, `asset-forced-withdrawal-v1`), the
`asset-anchor-handoff-v1` membership-handoff gate, the `asset-settlement` effect executor, and the `asset-gateway`
genesis derivation. The settlement builders, the members' body check and the gateway derivation itself
(`GatewayDerivation`) live in the pure support library `asset-gateway-cardano-support`.

## The genesis derivation

`asset-gateway` (ADR-072 D2-D4) reads a chain's `gateway.*` plan. At seal it checks the plan, writes it in canonical
form with `gateway.derivation-digest` (the SHA-256 of the derivation version and its twelve script templates), and
then derives from the plan and the chain's effective genesis id every setting under `machines.asset-payments.domain.`,
`vaults.`, `open-vault.` and `forced.`, the ledger's observer ids and exit delay, the six gateway observers and the
pinned script anchor. A gateway chain anchors with `anchor.mode: script`. Join and node start derive the same settings
again and refuse any change, addition or removal. A plan is sealable on preview, preprod and mainnet.

## The forced-withdrawal observer

`asset-forced-withdrawal-v1` (ADR-059 D8g R1, R4) takes the shared `domain.*` keys, `forced-inbox.policy-id` (the
`ForcedInboxValidator` hash, which is both the request-token policy and the inbox's enterprise address on the domain
network) and `min-stability-depth`. For every phase-2-valid transaction it reports each inbox output carrying exactly
one request token (event ordinal = output index) with its decoded `ForcedWithdrawalV1` datum, or with no request when
the datum is not well formed, so the ledger records `MALFORMED` rather than nothing; and each burned request token
(event ordinal = output count + position among the burned names), which prunes the ledger's `forced/<requestId>`
record. Claim schema `asset-forced-withdrawal-claim-v1` (`asset-gateway-settlement-v1.cddl`). The payments ledger
reads it through `machines.asset-payments.forced.observer-id`.

A node that settles also sets `effects.executors.asset-settlement.forced-inbox.policy-id`, `heartbeat-timeout-ms`,
`forced-deadline-ms` (72 h each by default) and `max-mint-window-ms` (600000). At startup the executor derives the
`ForcedInboxValidator` and the `ExitModeThreadValidator` from them (with the domain, the pinned anchor,
`exit-mode.policy-id`, `max-pause-ms` and the forced key prefix and status key of its key layout, below) and refuses
to start unless they are
the pinned inbox policy and `exit-mode.script-hash`; the payments ledger requires these keys to equal its genesis
values on a chain with a forced inbox, so the timings it validates (D8g §8, R5) are the ones the scripts enforce.
The user-side builders are `ForcedRequests` (request mint, recorded and exit-mode burns) in the support library. The
requester alone funds and signs a request, from its key's enterprise address; a stake-key account funds it from the
enterprise address whose payment credential is the stake key hash.

## The `asset-settlement` executor

One executor serves every vault of a chain, configured under `effects.executors.asset-settlement.*`. Every member
registers the co-sign service, which signs a `Settle` only after its own body check (ADR-059 D8h §1); exactly one
node, `owner=true`, builds, collects signatures and submits. The settings are node-local, not consensus settings;
`AssetSettlementSettings` lists them all.

| Setting | Nodes | Meaning |
|---|---|---|
| `slot.zero-time-ms`, `slot.zero-slot`, `slot.length-ms` | every node | The L1 slot clock. The owner sets validity intervals with it; every member bounds the interval it signs by its own clock: a TTL at most 15 minutes past its tip and a start at most 5 minutes past it. |
| `validity-window-slots` (600) | owner, relayer | The validity window of every `Settle`, `Accept` and relayed `Exit`, at most 10 minutes. A pending transaction holds its inputs until the node's applied L1 tip is past its TTL. |
| `pending-ttl-file` | owner, relayer | Optional base path, under the node's data directory. The file `<base>.<chain id>.<fee wallet key hash, 4 bytes hex>` holds the latest TTL slot this chain and wallet submitted; a restart builds nothing until the L1 view is past it. Without a valid file, a restart waits 12 minutes and until the applied tip is 10 minutes past its start. |
| `max-settle-batch` (16) | every signing member | Claims per `Settle`. The owner splits larger batches, and every member refuses a `Settle` with more claims, so members must allow at least the owner's cap. |
| `max-vault-inputs` (8) | owner, relayer | Vault inputs per payout; a batch that needs more is split. |
| `max-supplement-per-payout` (0) | owner | The most lovelace the fee wallet adds to one payout's min-UTxO. A claim that needs more stays `RESERVED` for `Exit`. |
| `stability-window-ms` (600000), `inclusion-timeout-ms` (900000) | owner (window: also relayer) | How long a payout or a deposit takes to be observed after inclusion, and how long a submitted `Settle` may take to be confirmed; the timeout must exceed the window. |
| `fee-wallet.key-file` | owner | The fee wallet's 32-byte Ed25519 seed (hex). |
| `round-timeout-ms` (30000) | every node | The fail-closed co-sign round timeout. |
| `component-id` | every node | Absent when `asset-payments` is the chain's state machine. On a composite chain, the payments component's id: the scripts' key prefixes (claim, deposit, exit, forced, status) are then that component's physical keys (`ProofKeyLayout`, ADR-066 D8), and the executor reads the ledger through the component's scoped queries (`components/<id>/...`). It must equal the genesis' `machines.asset-payments.component-id`. No prefix is configured on its own. |
| `accept.interval-ms` (60000) | owner, relayer | How often the owner batches credited deposits into an `Accept`, and a relaying non-owner into a proved `Accept`; 0 disables it. |
| `accept.max-batch` (16), `accept.max-proved-batch` (12) | owner, relayer | Deposits per co-signed and per proved `Accept`. |
| `accept.relayer-delay-ms` (3 × `accept.interval-ms`) | relaying non-owner | How long ago a deposit must have become creditable (its L1 output's time plus `stability-window-ms`) before the relayer proves it, so it does not race a healthy owner. |
| `exit-relayer.enabled` (false), `exit-relayer.interval-ms` (60000) | any node | Relay `EXIT_ELIGIBLE` claims by proof `Exit`. |
| `exit-relayer.fee-wallet.key-file` | relaying non-owner | The relayer's own fee wallet; the owner relays with `fee-wallet.key-file`. |

**Clocks.** Every member's clock must be within about 5 minutes of the owner's. A member whose clock lags further
refuses honest bodies as `l1-tip-bound`; its co-sign product then reports `DEGRADED` with a `CONFIGURATION` failure in
its operational status, and the owner's rounds stay incomplete until enough other members answer.

**The anchor's genesis id.** `anchor.genesis-id` (and the `chainGenesisId` the vault, exit-mode and inbox scripts are
parameterized with) is the genesis id the anchor datum carries: the chain's effective state genesis id, which
`GET /app-chain/state/identity` reports as `genesisId`. It is the configured `state.genesis-id` with the framework's
application profiles mixed in, so it differs from the configured value. Pinning the configured value derives scripts
that never find the live anchor.

## The shard backend

The nullifier-shard validator has two interchangeable backends (ADR-059 D8c, r23): `julc` (the default) and `aiken`
(aiken-lang/merkle-patricia-forestry v2.1.0 behind Yano X's own proof-shape checks, the same rules as the julc
backend). Both enforce the same rules on the same datum and redeemer; they differ only in the shard script hash and
address. The setting is the same key in the settings of the `asset-vault-payout-v1` and `asset-shard-bootstrap-v1`
observers and of the `asset-settlement` executor:

| Setting | Nodes | Meaning |
|---|---|---|
| `shard-backend` (`julc`) | every node | `julc` or `aiken`: which shard validator the vaults' shard threads run. A shard script is its own one-shot thread policy, so every `vaults.N.shard-script-hash` must equal its `shard-policy-id` (and `shard-address` be its enterprise address), and it must be the selected backend's shard (the native shard, or the CIP-113 variant for a `cip113` vault) of `vaults.N.shard-seed` (`txHash#index`), or startup fails. The open vault pins `open-vault.shard-seed` the same way. |

**Choosing.** Pick the backend before the vaults are bootstrapped; it is fixed for the life of the vaults, as the
shard threads have no upgrade path (D8c). Derive each vault's shard from its seed outpoint with the chosen backend
(`ShardBackend.derive(seedTxId, seedIndex, networkId)` in `asset-gateway-cardano-support`, or the matching template
in `asset-gateway-onchain`): its hash is the vault's shard policy id, which the vault takes as a parameter. Publish
that shard's reference script, bootstrap the 16 threads with the shard script's own mint (each token named
`[i] ‖ vaultScriptHash`, carrier-token provenance), and give every member the same `shard-backend` and pins. The value is part of each observer's consensus
identity, so members with different backends disagree at startup. `julc` is the default and the measured baseline;
`aiken` builds the shard on the upstream Aiken MPF library at about the same cost (`BUDGETS.md`: the `Settle` and
`Exit` caps are unchanged). The members' body checks, the builders and the observers read only the pinned shard hash
and address, so they serve either backend unchanged.

## CIP-113 vaults (ADR-061)

A vault whose asset is a CIP-113 programmable token sets `vaults.N.custody = cip113` in the deposit and payout
observers, with the pinned deployment's `vaults.N.cip113.plb-hash` (and, for the deposit observer,
`vaults.N.cip113.params-policy`). Its `script-hash` is the custody script `h` and its `address` the vault smart wallet
`base(Script(PLB), Script(h))`; startup fails on any other address. Native vaults keep their settings, claims and
identity bytes.

- The deposit observer reports every output at a CIP-113 vault's smart wallet as a `ProgrammableDepositClaimV1` of
  raw facts: the shape by the shared deposit-shaped predicate, the datum and whether its origin is one of the
  transaction's inputs, the value summary, every script withdrawal with the outer constructor of its reward
  redeemer, a positive-mint flag for the asset's policy, and the reference inputs. The ledger classifies them.
- `asset-cip113-wiring-v1` (`params-policy`, `domain.*`, `min-stability-depth`) reports each output carrying the
  deployment's `ProtocolParams` token, with its L1 position and wiring fields. Its id must sort before the deposit
  observer's (the ledger's `cip113.wiring-observer-id`), so a block's wiring is recorded before its deposits.
- The payout observer reads a CIP-113 vault's continuation at the full smart-wallet address and its `BalanceExit`
  from the custody script's own reward redeemer; its `shard-script-hash` is the shard binding variant
  (`ShardBackend.deriveProgrammable` of its seed), whose tokens are named `[i] ‖ h`.

Every CIP-113 observer also pins `vaults.N.cip113.exit-delegate-hash` (the exit delegate `e`) and, once per domain,
`programmable-backend` (`julc` by default, or `aiken`); both are part of its consensus identity.

The `asset-settlement` executor runs CIP-113 vaults too. Beside the payout observer's settings, such a vault takes
`vaults.N.cip113.params-policy`, `cip113.registry-node-policy`, `cip113.max-inline-datum-bytes` (1024),
`cip113.params-address` and `cip113.registry-address` (where the live protocol-params UTxO and the registry nodes
sit), `cip113.reference-scripts` (the PLB, dispatcher, transfer-delegate and hook reference-script UTxOs) and
`cip113.substandard`, and the exit key prefix of the key layout. At startup the selected backend's `h` and `e`
for the vault's parameters must be the pinned `script-hash` and `exit-delegate-hash`, and `max-settle-batch` and
`max-exit-batch` must fit the continuation's 29-id cap, or startup fails.

- The owner's `Settle` and co-signed `Accept` are built by `ProgrammableSettlement` through
  `ProgrammableVaultTxAssembler`, under the live params UTxO and the approved tuple of its dispatcher read from
  committed state. Deposits are found by their origin-keyed `DepositId`, so a re-created output is still accepted.
- Members check a CIP-113 request whole with `ProgrammableBodyCheck` (`checkSettle`, `checkAccept`), and refuse a
  `Settle` while the asset is in `ISSUER_HOLD`.
- The reconciliation counts only spendable custody (`VaultReconciliation.reconcileProgrammable`).
- The user's ways out of a CIP-113 vault are built by `ProgrammableUserExits` (see "The user's trustless way out").
- Not yet in this release: the proved CIP-113 `Accept`, the relayer's CIP-113 `Exit`, live reward-balance reads
  (the runtime withdraws zero, and a positive balance makes the transaction fail on L1 until it is rebuilt), and an
  adapter for any substandard other than the Yano X test substandard (`yano-x-test`).

A CIP-113 vault may also declare issuer controls (ADR-066): freeze, forced transfer and pause in the ledger, with an
M-of-N issuer admin and roles. The reconciliation task then runs the listing check of each controlled vault
(`ControlsListingDoctor`, `Cip113L1.controlsListingRefusal`): its registry node must permission the token's
third-party logic to a designated key, and its substandard must have an adapter. A refused listing is logged as an
error naming the vault and the reason. The check is node-local and never consensus. See
[Asset controls](../../docs/appchain/ASSET_CONTROLS.md).

The user deposit is built by `ProgrammableDepositBuilder`. `qa/harness/asset-gateway/Cip113Devnet.java` runs a
deposit, an `Accept` and a `Settle` on Yaci DevKit; with `CIP113_CONTROLLED=true` it registers the controlled
variant, whose token node permissions its third-party logic to the issuer's key.

## `Accept` and the exit relayer

Deposits become spendable custody only through `Accept` (ADR-059 D8f). The owner looks for deposit-shaped outputs at
each vault address every `accept.interval-ms`, keeps those its committed state records `CREDITED` at or below the live
anchor's height, and builds a co-signed `Accept`. Every member checks it against its own committed deposit records
before signing (D8h §1 step 4), including that the required signers reach the anchor's threshold. Without a quorum,
the owner falls back to the proved `Accept`, with inclusion proofs from its node at the live anchor's height and a
validity interval taken after the co-sign round. Each pass reads one window of at most 5,000 vault outputs and the
next pass the next window, wrapping around, so every credited deposit is reached.

A node with `exit-relayer.enabled` pays `EXIT_ELIGIBLE` claims by proof `Exit` (D9). It references the live anchor and
proves at its height: the live anchor is never older than the latest L1-stable one, so every node keeps its trie version
in every storage tier (ADR-071 D9). A transaction whose anchor then rolls back fails on L1 and is
rebuilt. Payout custody is collected from every page of the vault address (up to 100,000 outputs), and the builder
picks the most useful inputs from all of it. When the free
custody or the fee funding does not cover a batch, the relayer tries smaller ones and skips a claim that does not fit
alone. A relaying non-owner also submits proved `Accept`s of deposits creditable for at least `accept.relayer-delay-ms`, so
custody keeps flowing while the owner is down.

In exit mode (ADR-059 D8g §4, M4a) the same relayer pays every user withdrawal `RESERVED` in the frozen root: it
references no anchor, proves each claim and the status leaf at exactly the thread's frozen height and root (which a
pruning node keeps once the ledger has recorded exit mode), and applies no exit delay and no status check. The batcher,
on the owner and on a relaying non-owner alike, then submits only proved `Accept`s of deposits whose `CREDITED` record
the frozen root holds, so credited value the operators never accepted becomes custody the holders' exits can spend.
Their validity window starts at the node's applied L1 tip (a later lower bound, such as the wall clock, which usually
runs ahead of the last block, would not be valid yet) and ends one validity window past the later of the wall clock
and that tip; while the tip cannot be read they wait. A pass submits at most one `Exit` per shard and vault. Neither signs as a member. Refunds,
`BalanceExit` and `Consolidate` stay with the users (`DedicatedUserExits`, `UserExits`, `ProgrammableUserExits`):
the first two need the refund or holder key, and `Consolidate` pays no obligation and would invalidate the holders'
in-flight exits. A CIP-113 vault is not relayed in either mode. Known limit: a `BalanceExit` inserts an escape id
that committed state cannot enumerate, so the relayer stops a shard once one lands on it and says so; the claims left
on that shard are paid by their holders' `exit-claim`, which rebuilds the shard from L1 (`ShardHistory`).

Before a mass exit, fan each relaying or accepting fee wallet out to at least 16 outputs per vault (one per shard
lane): every `Accept` or `Exit` spends up to three of its wallet's outputs into one change output and holds them
until L1 passes its TTL, so a wallet of a few outputs builds one transaction per validity window.

**The forced inbox at launch (ADR-059 R5, I24).** L1 delivery starts at a node's tip with no backfill, the inbox
policy follows from the domain parameters, and a request needs no anchor to mint. A request minted before the chain
follows L1 is therefore never recorded, and after `forced-deadline-ms` anyone can enter exit mode with it (trigger b).
A node that settles or anchors (any node with this executor and `forced-inbox.policy-id`) scans the inbox at startup.
While the chain has no live anchor, any request with no committed `forced/<requestId>` record (read through the
ledger's scoped view on a composite chain) refuses the start, whatever its age. Once the chain has an anchor, a
request still unrecorded `stability-window-ms` plus 10 minutes after its output is logged as an error at startup, and
every reconciliation pass repeats the check and appends the finding (or that the scan could not decide) to its
outcome, which the task status shows; this needs a non-zero `reconciliation.interval-ms` (the default is 300000). Do
not publish domain parameters before the nodes follow L1; if the check fires at launch, redo the ceremony with fresh
seed outpoints.

On the owner, the `Settle` executor, the `Accept` batcher and the relayer share one assembly lock, one fee wallet and
one set of pending-spend holds: none selects an output that another's pending transaction spends, and a payout never
builds over a shard input a pending payout spends. A relaying non-owner has its own fee wallet and holds.

**Hold lifetime and restarts.** Holds end only on L1 evidence, never by the wall clock. A pending transaction's inputs
stay held until the node's applied L1 tip is past the transaction's TTL slot, even once it has landed, so a rollback
of its inclusion cannot free them early. A view that cannot answer, or that is stuck, keeps the hold. A payout's
nullifier inserts stay in the shard mirror until committed state has the claims `PAID` or `PAID_MISMATCH`, or until
the tip is past the TTL and a readable view definitely holds none of its outputs; a read that fails never retires
them. A `Settle` whose confirmation times out closes its effect but keeps its input hold.

Holds live in memory. Before each submission the transaction's TTL slot is written durably (synced, moved atomically,
directory synced) to the chain's and wallet's `pending-ttl-file`, keeping the larger of the stored and the new slot;
after a start or restart, an owner or relayer builds nothing new until its applied L1 tip is past that slot. Without a
valid file (missing, unreadable, negative, or further ahead of the tip than any TTL can be) it waits 12 minutes and
until its applied tip is 10 minutes past its start slot. A `Settle` submitted before the restart is still followed
from the reference the effect runtime persisted. Pending inserts are not persisted: after a restart, the next payout on
a shard whose payout is still unconfirmed waits for the payout observer, about the stability window.

## The open vault (ADR-065)

One genesis open vault holds any listed native token in lanes. Node settings name only the open vault; every lane's
pins are derived at runtime from the committed registry (`asset-payments/lanes` and each lane's registry entry).

- **Observers.** The deposit, payout and shard-bootstrap observers take an optional `open-vault.*` block
  (`script-hash`, `address`, `shard-policy`, `shard-address`, `backend`), exactly the keys the payments ledger
  compares with its genesis. The block is part of each observer's consensus identity; without it the identity bytes
  are unchanged. The deposit observer emits `OpenDepositClaimV1` (lane-clean continuations are custody and skipped;
  lovelace-only top-ups are keyed by their datum lane, everything else by `laneOf(value)`); the payout observer reports
  the open forms (paid ids from `LaneContinuationV1` or `SweepPaidV1`, the lane quantity found by hashing each payout
  asset, the swept-assets digest, the balance-exit form); the bootstrap observer reports the open vault's shards under
  `OpenVaultId` at event ordinal 16. `asset-exit-mode-v1` (`exit-mode.policy-id`, `exit-mode.script-hash`,
  `min-stability-depth`) reports the exit-mode thread moving to `EXIT`, and, in the transaction that mints it, the
  thread placed with `NORMAL` at its validator's enterprise address (`ExitThreadPlacementV1`, a readiness gate of the
  payments ledger). All are pure functions of the L1 block.
- **Executor.** `effects.executors.asset-settlement.open-vault.*` adds `exit-delegate-hash`, `continuation-floor` (the
  genesis value) and the three reference-script outpoints (`script-ref`, `shard-script-ref`,
  `exit-delegate-script-ref`). At startup the selected backend's exit delegate and open vault for the configured
  parameters must equal the pins, and each applied script must be below the 15,500-byte guard (otherwise select
  `open-vault.backend = aiken`). One executor scope serves every lane; batches are per `(lane, shard)` and submissions
  are serialised per shard by the shared assembly; a shard mirror is the union of every lane's paid ids. Members check
  a lane request against the lane its lead redeemer names, which must be listed in their own state. After the ledger
  records the exit-mode freeze, or while the flag cannot be confirmed (any failed read on a domain with an open vault;
  any failure but a confirmed `UNSUPPORTED` on a domain without one), no `Settle` or co-signed `Accept` is built or
  signed.
- **Builders.** `OpenVaultTxBuilder` builds `RefundReleased`, `RefundUncredited`, `RefundAbsent`, `Consolidate` and
  `BalanceExit` (the last four through the exit delegate's withdrawal). Refunds need the deposit's refund key and a
  `BalanceExit` the holder's key, so they are user transactions; the relayer relays lane `Exit`s.
- **Reconciliation.** Each listed lane is reconciled like a dedicated vault against its own counters: its backing is
  its datum-bound accepted custody plus its live `CREDITED` deposits; every other output at the open address goes to
  one open-vault bucket (held, released, malformed, unattributed, operational, in flight) that never alerts. A pass
  reads one committed height, resolves exactly the lanes it listed, and retries its committed reads when the height or
  the lane list moved; a listed lane it cannot resolve, or an address the pass's L1 snapshot could not read whole,
  makes the pass `UNAVAILABLE`. A lane's in-flight payouts are only its reserved claims whose nullifiers, with the
  committed inserts, the live lane continuations' paid ids and this node's own pending inserts, explain the shard's
  live root; a shard that cannot be explained (for example chained payouts of one lane) falls back, for that shard
  only, to counting its reserved claims as possibly in flight, with a note. Only accepted custody of a listed lane is
  payout evidence, and this node's pending inserts count one transaction at a time. Those pending inserts are
  captured before the pass's L1 snapshot and never change during it; retiring the ones committed state accounts for,
  or that can never land, is the executor's and relayer's job, not the reconciliation's.
- **One L1 point per pass.** Every L1 read of a pass (the exit-mode thread, every dedicated vault address, the open
  vault address and the shard addresses) is taken inside ONE call of the host's point-pinned read
  (`readAtLatestAppliedPoint`), so all of them share one named point (slot and block hash) by construction. Each
  address is read through the host's consistent address listing (`openUtxoReadView`), which reports a failure instead
  of ending early; an address is read whole only when its listing reached its end without an error. A view without
  that listing, a listing error, the host's own listing bounds (100,000 outputs and 5 s per address in Yano
  0.1.0-pre20), or more than `reconciliation.max-address-outputs` outputs make that address unreadable: its reports
  are `UNAVAILABLE` with the reason, never computed from a truncated read. The setting defaults to the host's bound
  (100,000); the lower of the two always applies, so a higher setting only matters on a host with a higher bound. The
  payout builder's custody selection keeps its own cap. An output created after the named slot, or a listing no longer
  current while the store names a known, different applied point (another slot, or the same slot with two known and
  different block hashes), means an apply, or an apply and a rollback back to the same point, intervened: the whole
  read is taken again, at most 3 times, before every report is `UNAVAILABLE`. A listing's final check that fails while
  the applied point stands or cannot be told (its deadline, a missing hash, an unreadable point) makes that address
  alone unreadable. A view that cannot be acquired, or that names no point, fails the snapshot: every report is
  `UNAVAILABLE` (a failed pass never keeps the previous pass's verdicts), and when the ledger flag establishes exit
  mode each custody address is an `UNAVAILABLE` row with the reason and no point. Every row carries the point of the
  snapshot its attempt acquired, `UNAVAILABLE` rows included, and no point when that attempt acquired none. The open
  vault's bootstrap doctor runs once per pass, after the checked reports are published and outside the retakes. The
  host holds L1 apply while the pinned read runs, so a pass delays block application for the time it takes to list
  those addresses: its size is bounded by the outputs at the thread, vault, open-vault and shard addresses, at most
  the per-address cap each. Keep `reconciliation.interval-ms` well above that time on a vault that holds many outputs,
  and consolidate custody that grows without bound.
- **Committed state against the snapshot.** The committed height is read immediately before the snapshot; committed
  state at that height reflects only L1 observations that were stable before the snapshot, so the snapshot covers it.
  Committed reads are not part of the pinned read: in normal mode they are pinned per vault to one committed height.
  When any report is an alerting shortfall (`DISCREPANCY` or `FLOOR_SHORT`) computed from committed state above that
  height, for example a deposit credited after the snapshot, the WHOLE pass is taken again (a new covered height, a
  new full snapshot, a new mode decision and every report), at most 3 times, and otherwise every report is
  `UNAVAILABLE` ("committed state newer than the L1 snapshot"). A retake reads the vaults (or the open vault) whose
  shortfall triggered it first, right after its snapshot, so it converges while blocks keep landing. `IN_FLIGHT` is
  not an alert and stands at any height. So every row of a pass has one L1 point and one mode. Known limit: when one
  snapshot takes longer than the app block interval and traffic keeps committing blocks, even the retake's first reads
  can land above its covered height, and a persistent alert then shows as `UNAVAILABLE`. A unit (a dedicated vault, or
  the open vault) still triggering when a pass exhausts its retakes, as it was when the previous pass exhausted them,
  is persistent: the vaults or lanes whose shortfall it is are marked `persistent` in their notes and in the task
  summary (a lane names its open vault as the persistent unit and itself as this pass's trigger), never their healthy
  siblings; an exhausted pass reports one row per row of its final attempt, without reading the lane list again, and
  the unit's transition is logged once at WARN; any pass that does not exhaust its retakes resets this. Operators
  should treat a persistent unit like the alert. A covered height that cannot be read also retakes and ends
  `UNAVAILABLE`, with the reason "covered height unknown", but never counts toward persistence: only a shortfall whose
  two heights are known and ordered does. In exit mode the committed height is informational only and never
  invalidates the raw L1 totals.
- **Exit mode.** Exit mode is the ledger's recorded freeze, or the exit-mode thread verified in `EXIT` in the pass's
  snapshot by the exit-mode observer's own strict decoder (a 32-byte frozen root and in-range height and timestamp; a
  malformed datum is neither `EXIT` nor `NORMAL`). Then every pass reports, per address (each dedicated vault's and
  the open vault's), the raw custody at the snapshot's point: the address, the L1 point, the output count, the
  lovelace and every native asset unit with its total, unclassified, with status `EXIT_MODE` and no verdict (ADR-065
  D16 r12); the normal-mode accounting fields (asset, liabilities, accepted custody, difference) are left out of those
  rows. An address the snapshot could not read whole is a row of its own: status `UNAVAILABLE`, the address, the
  snapshot's point and the reason, with no totals. Normal mode needs the thread verified `NORMAL` and the ledger flag
  confirmed not recorded; otherwise the mode cannot be established and every report is `UNAVAILABLE`. The flag
  follows the members' rule, by the query's failure code: on a domain with an open vault any failed read fails
  closed; on a domain without one, a consumer that confirms it does not serve the exit-mode query (`UNSUPPORTED`) is
  not frozen (`asset-payments` always serves it), while `BUSY`, `TIMEOUT` and every other failure are unknown and
  leave no verdict. The flag is read again by the same rule after a normal pass: recorded, the same snapshot is
  reported in exit mode; unconfirmed, every report is `UNAVAILABLE`. There is no redemption index; the ledger's
  escape records are unchanged.
- **Relayer delay.** A relaying non-owner proves a lane deposit only `accept.relayer-delay-ms` after its credit: the
  credit height, mapped to when this node first saw that committed height. The node keeps those observations until
  the delay has elapsed for them (at most delay / pass interval + 2 of them), so any delay expires.
- **Reward balances.** As for CIP-113 vaults, the runtime cannot read the exit delegate's reward balance and builds
  with zero; anyone can credit that balance, and a positive one makes the transaction fail on L1 until it is rebuilt
  with the live balance.

### The user's trustless way out

`UserExits` (`asset-gateway-cardano-support`) builds the transactions a user can submit without an operator or a member
signature:
- They are built from L1 outputs and from state proofs that any node can serve.
- The scripts check every proof against the referenced anchor's root (`NORMAL`) or the exit-mode thread's frozen root
  (`EXIT`).
- The user signs with their own key and pays the fee from their own key-locked, pure-ADA outputs.
- Each builder first checks its preconditions and refuses with a plain reason. It then evaluates every script before
  returning, so a refused or failing transaction is not submitted.
- The QA tool `qa/harness/asset-gateway/GatewayDevnet.java` exposes them as `gw` commands.

**What the serving node can and cannot do.** A node cannot redirect funds:
- every payout's recipient, amount and refund address come from the proved leaves and the deposit's own datum;
- a forged proof fails on chain.

Wrong or stale L1 data or proofs can still make the tool refuse, or make a submitted transaction fail phase 2, which
costs the collateral. A command never submits after a local evaluation fails. `exit-claim` prints the claim's
recipient, value and vault lovelace before it signs. The exit-mode thread must be the authenticated one: the output at
the pinned exit-mode address that carries the pinned thread token.

**What works today**

| Command | Mode | Preconditions | Signed by |
|---|---|---|---|
| `refund-released <tx#ix>` | `NORMAL` | The deposit's record is `UNCREDITED(RELEASED)` (after `RELEASE_DEPOSIT`) under the live anchor's root, so an anchor at or above the release height. | the deposit's refund key |
| `exit-claim <claimId> <feeWallet>` | `NORMAL` | The claim is `RESERVED` and anchored (`reservedHeight <=` the live anchor's height). Its exit delay has elapsed (`reservedAtMs + exitDelayMs <=` the transaction's validity start, with the anchored status leaf's delay of 6 h to 30 d). The anchored domain status is `ACTIVE`, or the user claim is past `exitDelayMs + maxPauseMs`. Its nullifier is not on L1. The lane is resolved from the claim's vault id through the committed registry, so a credit-only (lovelace) lane withdrawal exits too. | anyone (the fee payer) |
| `exit-claim <claimId> <feeWallet>` | `EXIT` | The claim is a `RESERVED` user withdrawal in the frozen root; no delay, no live anchor referenced. | anyone |
| `balance-exit <lane> <user> [holderAccountId]` | `EXIT` | The account's exit leaf of the lane is in the frozen root, non-empty, its holder key is the signer, and its escape nullifier is not on L1. The account defaults to the user's own; after an owner rotation, name the stable account id and sign with the new key. | the leaf's holder key |
| `accept-proved <lane> <feeWallet>` | either | Up to 12 outstanding deposits of the lane whose records are `CREDITED` under the frozen root (`EXIT`, no anchor referenced) or the live anchor's root (`NORMAL`). They become lane custody, so a balance exit is not short of custody with the operators offline (ADR-059 D8f). The batch is halved on a transaction limit or short funding. | anyone (the fee payer) |
| `consolidate <lane> <feeWallet> [maxInputs]` | `EXIT` | Two or more accepted custody outputs of the lane. It merges up to `maxInputs` (default 8) of the smallest into one continuation, with the open vault's `Consolidate`. `balance-exit` names it when the lane's custody needs more inputs than its cap. | anyone (the fee payer) |
| `refund-uncredited <tx#ix>` | `EXIT` | The deposit's record is `UNCREDITED` in the frozen root (held, released, mixed, unlisted, malformed beneficiary). | the deposit's refund key |
| `refund-absent <tx#ix>` | `EXIT` | The deposit has no record in the frozen root (a non-membership proof of its key). | the deposit's refund key |
| `exit-claim <claimId> <feeWallet>` (dedicated vault) | `NORMAL`, `EXIT` | As for a lane: the claim's vault id names dedicated vault 0 or 1, whose own custody, shard and reference scripts are used (`DedicatedUserExits.exitClaim`). | anyone (the fee payer) |
| `balance-exit <vaultIndex> <user> [holderAccountId]` | `EXIT` | The account's exit leaf of dedicated vault 0 or 1 (`ap/x/ ‖ vaultId ‖ holder`) is in the frozen root, non-empty, its holder key signs, and its escape id is not on L1; for the ADA vault the leaf's amount is lovelace. Output 0 pays it, output 1 is the continuation listing the escape id, and the vault's shard inserts it. | the leaf's holder key |
| `accept-proved <vaultIndex> <feeWallet>` | either | As for a lane: the vault's deposits whose records (`DepositId` of the outpoint) are `CREDITED` merge into one `VaultContinuationV1([])`. | anyone (the fee payer) |
| `consolidate <vaultIndex> <feeWallet> [maxInputs]` | `EXIT` | Two or more accepted custody outputs of the dedicated vault merge into one `VaultContinuationV1([])` (its `Consolidate`). | anyone (the fee payer) |
| `refund-uncredited <tx#ix>`, `refund-absent <tx#ix>` (dedicated vault) | `EXIT` | The output sits at dedicated vault 0 or 1 with a three-field deposit datum; its record is `UNCREDITED` in, or absent from, the frozen root. It goes back whole, every token included, to the datum's refund address. | the deposit's refund key |
| `enter-exit-mode stale <feeWallet>` | `NORMAL` | Trigger (a): the live anchor's `updatedAtMs + heartbeatTimeoutMs <=` the transaction's validity start. | anyone (the fee payer) |
| `enter-exit-mode censored <tx#ix> <feeWallet>` | `NORMAL` | Trigger (b): the output is a forced request at the exact inbox address, with one inbox token (its name is the request id) and a well-formed `ForcedWithdrawalV1` datum. Its deadline `postedAtMs + forcedDeadlineMs` is at or before the validity start and at or before the live anchor's `updatedAtMs`. A node (or a snapshot at the live anchor) proves `forced/<requestId>` absent under the live anchor's root. | anyone |
| `enter-exit-mode paused <feeWallet>` | `NORMAL` | Trigger (c): the domain status leaf proved under the live anchor's root is `PAUSED` or `HALTED`, and `sinceMs + maxPauseMs <=` the validity start. | anyone |
| `frozen-snapshot <file> <user>[=<accountId>][,...] <lane\|vault:N\|request:tx#ix>...` | either | A node serves proofs at the frozen height (`EXIT`) or at the live anchor's height (`NORMAL`). | nobody (reads only) |
| `shard-set <shard>` | either | The L1 node serves `txs/{hash}/utxos` with resolved inputs for every spend of the shard. | nobody (reads only) |

Notes on these commands:
- The `EXIT`-mode actions of the open vault need the exit delegate's registered reward credential (bootstrap order,
  below). A dedicated vault (`DedicatedUserExits`) runs every action in its own spend validator, which forbids
  withdrawals, so it needs no reward account.
- Every proof comes from `GW_PROOFS`: any node that still serves the needed height, or a `frozen-snapshot` file.
- **Entering exit mode.** `EnterExitMode` (support module) spends the exit-mode thread with the trigger's redeemer and
  continues it as `EXIT(frozenRoot, frozenHeight, frozenAtMs)` from the referenced live v2 anchor's root, height and
  `updatedAtMs`. It needs no signature but the fee payer's and pays nobody. If the larger `EXIT` datum needs more
  min-UTxO than the thread holds, the fee payer tops up the continuation, and that top-up stays in the terminal
  thread. The `gw` command derives the applied thread
  validator from the deployment, checks its hash against the pinned one and carries it in the witness set. A trigger
  that does not hold yet is refused with the time it would hold from. Exit mode is terminal.
- **Shard sets come from L1.** `exit-claim` and `balance-exit` rebuild the shard's paid-id set from L1 alone
  (`ShardHistory`, ADR-059 D8g §7). They follow the shard thread from the live output back to its bootstrap through
  the L1 node's `txs/{hash}/utxos`. The ids each spend inserted come from its shard redeemer when the indexer serves
  the transaction CBOR (`GW_INDEXER`, a Blockfrost-compatible base with `txs/{hash}/cbor`; default `GW_L1`), and
  otherwise from the spend's vault continuation, which the scripts require to list the same ids. A `SweepExit` leaves
  no vault output, so its one id comes from output 0's `SweepPaidV1`. The walk follows at most `GW_SHARD_MAX_STEPS`
  spends (default 100000, or `shard-set <shard> <maxSteps>`). It stops early at the last set the tool verified for
  that shard (`$GW_DIR/shard-sets/`), but only if that output is still on the thread and its ids fold to its root. Each step must
  reproduce that step's shard datum root, so any history that leaves out, adds or reorders an insert is refused,
  whoever served it. This covers balance-exit escape nullifiers, which no claim record shows. Only when the L1 source
  cannot show the history do the commands fall back to a node's committed paid claims.
- **Proofs from a saved file.** `frozen-snapshot` saves, while some node still serves them, every proof the named users
  need:
  - the domain status leaf;
  - always, in every vault of the deployment (the open vault and each dedicated vault), even with no target named:
    - the claims reserved to the user's key, with their lanes;
    - the record, or its absence, of each deposit refundable to the user's key;
  - for each named dedicated vault (`vault:0`, `vault:1`): each holder's exit leaf, and the record of every deposit
    at the vault address, for `accept-proved`;
  - for each named open-vault lane: each holder's exit leaf in the lane, and the record of every outstanding deposit
    of the lane, for `accept-proved`.
  - The holder is the user's own account, or `=<accountId>` after an owner rotation. Claims are matched by network
    and payment credential. `FrozenSnapshotPlan` (support module) names these keys.
  - for each `request:<tx#ix>`, the record (or its absence) of that pending forced request, whose id is read from its
    inbox token. Taken at the live anchor, it lets `enter-exit-mode censored` run from the file.

  Each proof is fetched once, and that exact envelope is checked for its key, height and root and its inclusion or
  absence. If any requested proof cannot be fetched or checked, nothing is written and an existing file is left
  unchanged. The exit commands read the file with
  `GW_PROOFS=file:<file>`. The file serves only the height it was saved at, and the scripts check every proof again.
  In `EXIT` the file is at the frozen height. Taken in `NORMAL`, it is at the live anchor's height, and serves exit
  mode only if that anchor is the one later frozen, so take it again after each anchor. With a snapshot,
  `exit-claim` needs no node at all, for a lane or a dedicated vault. The claim leaf is the proof's value, and the
  lane is checked by formula (`laneId(asset) == vaultId`, or the dedicated vault's id). A claim already paid is
  refused by the L1 shard set.

**Node retention.** A node prunes proofs by its storage tier (`storage.tier`, ADR-071 D9, ADR-076). Every tier keeps
trie versions in a window behind the tip (by default 2,000 heights in `archive`, 10,000 in the other tiers). Beyond the
window, a node keeps:
- the trie version of every anchored height from the latest L1-stable anchor on, so proofs under the live anchor
  (relayed and user exits, the censored trigger) are served by every node;
- once the ledger has recorded exit mode, every proof from the frozen height on. This is the asset-payments ledger's
  proof-retention floor, which is node-local and changes no identity. After the freeze the ledger refuses every
  intent, so what is kept stays bounded.

Proofs at heights that were never anchored and fell out of the window before exit mode was recorded are gone; users
then need a saved snapshot. In exit mode, the open vault's doctor warns when this node cannot serve
the status leaf's proof at the frozen height.

**CIP-113 vaults (ADR-061).** `ProgrammableUserExits` builds the same ways out for a vault whose custody is the
vault smart wallet `base(Script(PLB), Script(h))`, with the same preconditions and refusals as `UserExits`. There is
no `refund-released`: an uncredited CIP-113 deposit leaves in `NORMAL` only by a governed sweep.

| Method | Mode | Script | Signed by |
|---|---|---|---|
| `exitClaim` | `NORMAL`, `EXIT` | `h`'s `Exit` | anyone (the fee payer) |
| `acceptProved` | `NORMAL` (under the referenced live anchor), `EXIT` (under the frozen root, no anchor) | `h`'s `AcceptProved`: unaccepted deposits holding only the asset, each record `CREDITED` under its origin-keyed `DepositId`, merge into one `VaultContinuationV1([])` | anyone (the fee payer) |
| `consolidate` | `EXIT` | `e`'s `Consolidate`: two or more accepted custody outputs merge into one `VaultContinuationV1([])` | anyone (the fee payer) |
| `balanceExit` | `EXIT` | `e`'s `BalanceExit`; `h` withdraws with the action, `e` with `DelegatedActionV1(h, action)` | the leaf's holder key |
| `refundUncredited` | `EXIT` | `e`'s `RefundUncredited` | the deposit's refund key |
| `refundAbsent` | `EXIT` | `e`'s `RefundAbsent` | the deposit's refund key |

`acceptProved` turns a credit that the operators never accepted into custody, and `consolidate` merges fragmented
custody in batches, so a `balanceExit` (bounded in vault inputs) can always be backed without operators.

Each one is a CIP-113 transfer (`TransferAct`) laid out by `ProgrammableVaultTxAssembler`, so beyond the proofs and
the vault's own outputs it needs the user's own L1 view of:
- the live protocol-params UTxO, authenticated by its `ProtocolParams` token, whose dispatcher must be in an approved
  wiring tuple (saved with the user's proofs; a re-pointed dispatcher fails closed until the user accepts it, D10
  rule 6);
- the registry node of every policy in the spent vault outputs (the covering node of an unregistered one), and the
  substandard adapter's hook redeemer and state of every registered policy;
- the reference scripts it runs: PLB, the dispatcher, the transfer delegate, the hooks, `h`, `e` (for the
  `EXIT`-only actions) and the shard;
- the live reward balance of each withdrawn credential (each withdrawal takes it whole; it goes to the change).

`balanceExit` also takes the domain's exit key prefix (`ap/x/`). A token payout goes to a key-owned smart wallet of
the deployment (a lovelace-only one may go to a key address); a refund pays the deposit's exact value, every token
included, to its datum's refund smart wallet. The `gw` user-exit commands do not drive a CIP-113 vault yet.
The QA tool deploys one only for the ADR-066 controls demo
(`qa/harness/asset-gateway/DEVKIT_CONTROLS_DEMO.md`): deposits, co-signed `Accept` and `Settle`, issuer commands and
KYC. `Cip113Devnet.java` runs the L1-only deposit, `Accept` and `Settle` drill.

**The issuer can block these ways out.** Every one runs the asset's transfer logic. While the issuer's substandard
refuses the vault (a freeze or blacklist of the custody credential, or rewritten transfer logic), the builder's
evaluation fails and nothing is built, so no holder of that asset can leave, by any path, until the issuer lifts it;
the protocol upgrade authority can re-wire the deployment likewise. Exits of every other vault are unaffected. This is
the `ISSUER_CONTROLLED` label (ADR-061 D11, D14): the escape hatch protects against operators, never against the
issuer.

**Not built yet.** Snapshot publication to external stores (D8g §7) is not part of this tool.

### Open vault bootstrap order

Register the exit delegate's reward credential (`Script(open-vault.exit-delegate-hash)`, a stake registration that
`e`'s publish handler accepts) as part of the open vault's bootstrap. Every `EXIT`-only action (`RefundAbsent`,
`RefundUncredited`, `BalanceExit`, `Consolidate`) withdraws from it and fails on L1 until it is registered; the
runtime logs this note at startup.

The chain pins its anchor identity (`anchor-profile.pinned.*`, ADR-065 C2), derived from one seed UTxO in the anchor
wallet. The anchor leader still mints that pinned thread once, with `POST /app-chain/admin/anchor/bootstrap`:
- It consumes the wallet UTxO whose one-shot policy is the pinned one, whatever its size, found in one consistent read
  of the wallet:
  - if that read cannot be made, the bootstrap fails with "the pinned seed could not be read from the anchor wallet's
    current view";
  - if a complete read finds no such UTxO, it fails: the pinned seed is absent from the configured anchor wallet's
    current view.
- It mints only when a consistent read of the pinned validator address shows no token of the pinned policy. If that
  read cannot be made, it fails with "pinned thread state unknown: L1 view unreadable".
- In each of these failures it submits nothing. The admin route answers HTTP 409, and the node log and `lastError`
  name a fixed reason code:
  - `pinned-thread-state-unknown` and `pinned-seed-unreadable`: retry once the node's L1 view is readable;
  - `pinned-seed-missing`: the pinned seed is absent from the configured anchor wallet's current view. Verify the
    wallet address (anchor signing key) and the seed outpoint before concluding it was spent; a spent seed means the
    pin can no longer be minted;
  - `pinned-thread-policy-mismatch`, `pinned-validator-hash-mismatch` or `pinned-thread-name-mismatch`: the
    configuration is wrong.

The credit gate opens only on finalized observations of the open vault's shard bootstrap and of the anchor bootstrap
(ADR-065 D6). An observer reports blocks at or after the chain's L1 start point only, so both bootstrap transactions
must land **after** that start point: configure the chain's L1 start point before the bootstraps, or re-bootstrap
behind it. The runtime cannot read the start point; it logs this note at startup and, on every reconciliation pass,
warns when the 16 open shards or the pinned anchor are live on L1 while the ledger has recorded no bootstrap.
