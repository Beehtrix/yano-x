# ADR-072 — Deploying the asset gateway with the app-ledger ceremony

- **Status:** Accepted (2026-12-12, by the maintainer); amended in r5 by what M1 settled (§16). Proposed (2026-12-12, r4). Design only; no implementation. r2 answers the review of r1
  (`d5049bb0f`), r3 the re-review of r2 (`5d9379861`) and r4 the check of r3 (`181a54fc3`), by Fable
  and Codex as triaged by Fable
  (revision history).
- **Extends:** ADR-059 (the Cardano asset gateway and the `asset-payments` ledger), ADR-065 (the open
  vault) and ADR-056 (simple app-chain setup: `new`, `request`, `seal`, `join`, `start`, `anchor`).
- **Amends:** ADR-056 D2 (how a payments chain's genesis id is computed, and that `join` re-derives
  the gateway values), 059-D4 (the domain's genesis id is the chain's effective genesis id) and
  065-D6 (one readiness gate for dedicated and open vaults).
- **Related PRs:**
  - #180 (`feat/appchain-cli-payments-settings`, `a5cc9eb35`): seal places and checks a custom-plugin
    chain's settings.
  - #191 (`docs/payments-chain-guide`, `b39c7ec99`): the payments chain guide.
  - #193 (`fix/carrier-token-provenance`, `2bf0aa7e6`): binds the thread and shard token names to
    their scripts. D3's derivation order follows it.
  - "asset-gateway: readiness gates before crediting deposits", stacked on #193: the implementation
    of D6's ledger gates.
  - #186 (ADR-071, `56a301a9a`): bounded live state; its M5 moves payments intents to a replay window.
- **Evidence base:** `origin/integ/payments-final` at `71bc60519`, which merges #180 into the
  payments stack, and #193 at `2bf0aa7e6` for the token naming and shard derivation. Every Yano X path
  and line below was read at `71bc60519` unless `2bf0aa7e6` is named. The guide check's logs (an agent
  following #191 on a three-member devnet with the `yano-x-jvm-0.1.0-pre6` distribution) are quoted
  in §1.1.
- **Numbering note:** Yano X uses 057–061 and 065–071 (067–071 are open PRs #140, #146, #171, #178
  and #186); core Yano uses 062–064. 072 is unused in `adr/` on every remote branch of both
  repositories, in every pull request title (open or closed) and in every remote branch name
  (checked 2026-12-11).
- **Preview rule:** Yano X has no production deployment. Formats change in place: no new version
  numbers and no compatibility path for hand-entered gateway settings (AGENTS.md). New chains only.
- **Stacking:** D6's ledger gates ship first, in the readiness-gates PR, independently of ADR-071
  (M2). Everything else starts after ADR-071 M5 has merged into the payments stack (§8, M0).
- **Risk:** high. It changes how a payments chain's genesis id is computed, sets the consensus rule
  for when a vault credits, and adds operator commands that submit Cardano transactions locking value
  in scripts.

**Notation.** `059-D8b`, `065-D6`, `056-D2` name items of those ADRs; plain D1, I66 are this ADR's.
Invariant numbers continue the shared gateway series (059: I1–I33, 061: I34–I48, 065: I49–I58,
066: I59–I65). This ADR changes no validator; the scripts are those of #193.

## 1. Context

### 1.1 The problem

ADR-056 gave operators one ceremony for an app ledger, and #180 made `seal` place and check a
custom-plugin chain's settings, so an `asset-payments` ledger can now be set up with standard
commands. Its Cardano side is deployed by QA tooling: `qa/harness/asset-gateway/GatewayDevnet.java`
(`derive`, `publish-refs`, `boot-shards`, `boot-exit`, `floor-topup`, state in `deploy.properties`)
driven by `qa/harness/asset-gateway/devkit-demo.sh`. The ceremony has no step for it.

The #191 guide says so (`docs/appchain/deployment/payments-chain.md` at `b39c7ec99`, lines 15 and
326–333). An agent followed it with three operators on a devnet: `new`, `request` ×3, `seal`,
`join` ×3 and `start` ×3 succeeded, and `status` showed `members agree` at height 0 (logs `01-new.log`
to `06-status.log`). The draft carried placeholder gateway values, as the guide's rehearsal path
describes (line 104): a hand-chosen `domain.genesis-id` (`364a2208…`) that differs from the sealed
chain genesis id (`bd50f98f…`), and a vault script hash with no script behind it (`08-info.json`).
Users could register (`partb/run1.log`). Deposits, transfers and withdrawals need the gateway on L1.

The requirements that follow: the ceremony deploys the gateway; every gateway value is derived, not
typed; and a vault is offered for deposits only once its gateway is deployed and committed as ready.

### 1.2 The cycle, exactly

**What the gateway scripts are parameterized with** (`capabilities/asset-gateway-onchain/README.md`
at `2bf0aa7e6`):

| Script | Chain identity it pins | Seeded or derived values it pins |
|---|---|---|
| `AssetVaultValidator` (`AssetVaultValidator.java:72-121`) | `gatewayDomainId`; the anchor identity: `anchorThreadPolicyId`, `anchorThreadAssetName`, `anchorScriptHash`, `chainGenesisId`, `applicationId`, `commitmentProfileId`, `formatFingerprint` | `shardThreadPolicyId` (at `2bf0aa7e6`, the shard script's hash), `exitModeThreadPolicyId`, `exitModeScriptHash` |
| `ForcedInboxValidator` (`ForcedInboxValidator.java:47-68`) | `gatewayDomainId`, the anchor identity | `exitModeThreadPolicyId` |
| `ExitModeThreadValidator` (`ExitModeThreadValidator.java:46-73`) | the anchor identity | `exitModeThreadPolicyId`, `forcedInboxPolicyId` |
| `AssetShardValidator` and its Aiken twin (at `2bf0aa7e6`: one multi-purpose script, its own one-shot policy, tokens `[i] ‖ vaultScriptHash`) | none | a seed outpoint |
| `ExitModeThreadPolicy` (at `2bf0aa7e6`: one token named with the thread validator's hash), the anchor's `AnchorThreadPolicy` | none | a seed outpoint each |

`gatewayDomainId` is `GatewayIds.domainId(network id, magic, chain id, genesis id, application id,
profile id, version)` (059-D4), where the genesis id is the setting `domain.genesis-id`
(`AssetPaymentsSettings.java:516-521`, `DomainSettings.java`). `chainGenesisId` is the genesis id the
anchor datum carries: the chain's **effective** state genesis id, "the configured `state.genesis-id`
with the framework's application profiles mixed in" (`capabilities/asset-gateway-cardano/README.md`,
"The anchor's genesis id"). The runtime folds `withApplicationProfile` over the block-message-root
configuration, the finalized-message index and, when enabled, the snapshot identity
(`AppLedgerRuntime.java:643-660, 753`).

**What goes into the genesis id.** For a chain whose machine does not derive its own id, `seal`
computes the configured id as
`SHA-256("yano-x-appchain-genesis-v1\0" ‖ invite ‖ 0 ‖ chainId ‖ 0 ‖ canonical({settings, composite}))`
over every sealed consensus setting of the chain except the genesis id itself
(`SealCommand.java:102-107`, `SealedApp.java:181-187`, `AppChainProjectResolver.java:771-799`,
056-D2). `machines.*` and `observers.*` are sealed as consensus settings
(`AppChainSealResolver.java:121-137`). An `asset-payments` chain's settings include
`machines.asset-payments.vaults.N.script-hash` and `.address`, and the deposit observer's copies of
them; the address is the canonical enterprise script address of the hash
(`AssetVaultDepositSettings.java:41, 193`).

**The cycle.** vault hash → (vault parameters) → `chainGenesisId` = effective id → configured id →
sealed settings → vault hash. A hash cannot contain itself, so no value satisfies both. The domain
genesis id has the same shape when it is the chain's.

**Seeds come first.** The vault pins `anchorThreadPolicyId` (`AnchorThreadPolicy(seed)`) and the
shard script hash (a script parameterized by its seed). Under ADR-056 the anchor wallet is created by
`appchain anchor`, after `start` (`AnchorCommand.java:109-121`), and the node picks its seed at
bootstrap (`ScriptAnchorService.java:578`). Seeds are UTxOs, so the L1 must exist before the vault hash
can be known.

### 1.3 How the QA tooling orders it

The harness starts every node with a fixed configured `state.genesis-id` (`m4-lib.sh:69`,
`GatewayDevnet.java:128, 2022`), so the effective id is known in advance. `devkit-demo.sh` pins it
(`CHAIN_GENESIS`, line 39), derives the scripts from it and fresh seeds (`gw derive`, line 142;
`GatewayDevnet.java:810-…`), starts the nodes, and stops if the node reports another effective id
(lines 160–165). The seeds are funded before derivation (`gw distribute`). With a fixed id, the
genesis id commits to none of the chain's settings; 056-D2 requires that it does.

### 1.4 Other facts the design builds on

- **Token names bind to scripts (#193).** The exit-mode thread token is named with the thread
  validator's hash and is minted into one token-only output at that validator's address with
  `NORMAL`; each shard script mints `[i] ‖ vaultScriptHash` at its own address with the empty root,
  and the vault reads only the shard tokens that name it.
- **Readiness facts are observed.** `asset-anchor-v1`, `asset-shard-bootstrap-v1` and
  `asset-exit-mode-v1` report the anchor, the shard bootstraps and the exit-mode thread from their
  genesis pins (059-D8b, D8c, D8g §3; 065-D5). The open vault's credit gate reads the first two
  (065-D6, `AssetPaymentsStateMachine.java:1224-1240`). D6 sets one gate for every vault.
- **The launch rule (059-R5, I24).** The forced inbox's policy follows from the domain parameters, a
  request needs no anchor, and L1 delivery starts at a node's tip. Nodes that settle or anchor refuse
  to start while an unrecorded request exists before the first anchor, and the remedy is a new
  ceremony with fresh seeds (`capabilities/asset-gateway-cardano/README.md`, "The forced inbox at
  launch").
- **Vaults are fixed at genesis.** Adding a vault changes the observers' consensus settings and waits
  on framework addition 7, observer profiles versioned by height (059 §7, M4b; 065-§1.2).
- **A pinned anchor identity exists.** `anchor-profile.pinned.*` fixes thread policy, asset name,
  script hash, genesis id, application id, profile and fingerprint; the node then bootstraps only from
  the wallet UTxO whose one-shot policy is the pinned one (`AnchorProfileSettings.java:38-44`,
  `ScriptAnchorService.java:568-600`, 059-D8b).
- **The derivations exist as pure code.** The support library derives the vault, the escape hatch,
  the open vault, CIP-113 custody and the shards from committed templates with no UPLC toolchain
  (`DedicatedVaultScripts`, `EscapeHatchScripts`, `OpenVaultBackend`, `ProgrammableBackend`,
  `ShardBackend`, `FlatTemplates` in `capabilities/asset-gateway-cardano-support`; at `2bf0aa7e6`,
  `ShardBackend.derive(seedTxId, seedIndex, network)`). A settling executor checks the vaults it
  derives against the genesis (`AssetPaymentsSettings.java:745-795`), and the exit app's builder
  re-derives every pinned script from its manifest (`examples/exit-app/builder/.../ManifestDerivations.java`).
- **Seal already runs plugin code.** #180 constructs a custom-plugin chain's machine from the
  distribution's bundles at seal (`AppChainProjectResolver.java:254, 328-…`).
- **Exit timing.** The escape hatch's timeouts have script-enforced minimums (24 h heartbeat and
  forced deadline, 72 h maximum pause) and the exit delay is at least 6 h; DevKit runs on the wall
  clock, so the exit-mode drills run on a private Yano devnet L1 that advances time on request
  (`qa/harness/asset-gateway/devkit-exit-mode-demo.sh:1-10`).

## 2. Goals and non-goals

**Goals**

1. Operators deploy, verify and run a payments chain's Cardano gateway with standard `yano.sh
   appchain` commands, multi-party, on DevKit, preview, preprod and mainnet.
2. The genesis id keeps committing to everything consensus depends on (056-D2).
3. Nothing derivable is typed by hand, and every operator checks every derived value independently
   before joining.
4. Funds are never locked: no vault credits, and no node offers, a deposit before the gateway is
   committed as ready.
5. Users and third parties discover the vaults and the deployment from a node, and can re-derive
   every script themselves.
6. Every step is safe to repeat and to interrupt.

**Non-goals**

- Any validator change beyond #193, or a new custody profile.
- Post-genesis vaults (059 M4b) and vault migration.
- A gateway on the lead-produced devnet (`network: devnet`); DevKit is the local target (Q3).
- CIP-113 vaults and issuer controls through the ceremony; a follow-up (Q6).
- Composite chains' canonical draft source; deferred with Q7 (the component id is supported).
- Sending any transaction to preview, preprod or mainnet as part of this ADR. Public-network steps
  are design; a rehearsal needs the maintainer's authorization.

## 3. Threat model and trust assumptions

**Parties**

| Party | Trusted for | Not trusted for |
|---|---|---|
| Coordinator (runs `new` and `seal`) | liveness of the ceremony | any sealed value: operators re-derive (D4) |
| Deployer (the lead; runs `gateway prepare` and `gateway deploy`, first anchor leader) | paying for and submitting the bootstrap transactions | the result: every operator verifies it, and the ledger credits only after the readiness facts are committed (D4, D6) |
| Operators (members) | a threshold of them, as in 059 §3 (`FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`) | |
| L1 API used before start (Blockfrost-compatible) | nothing for safety; a wrong answer only makes a step fail or stall | |
| A user's node | the user's organization trusts its own node (059 §3) | |
| Users | their own keys | |

**Secrets:** member keys, the anchor wallet, the deployer wallet (`secrets/gateway.key`), fee
wallets of the settlement owner and relayers. All stay in node directories; none is sealed, printed
or sent.

**Requirements and where they are met**

1. Every sealed gateway value is the derived one. Every `join` and every node start re-derives the
   gateway namespaces and requires exact equality (I68). Comparing fingerprints shows that everyone
   has the same file; re-derivation shows that the file is right.
2. The plan's parameters are within the scripts' bounds and visible to every operator: `seal`
   checks the bounds, and `join` prints the gateway summary that operators confirm on the
   fingerprint call (D5).
3. A vault credits only when its anchor, shards and exit-mode thread are committed as placed by
   stable observations (D6, I71). A deployment that does not match the derivation never becomes
   ready; the remedy is a new ceremony (D9).
4. Seeds are spent only by their role's bootstrap (I74). A seed spent otherwise leaves the gateway
   not ready; as 3.
5. The 059-R5 launch rule holds: `anchor` bootstraps only on a fresh, conclusive scan that finds no
   unrecorded forced request (D5), and the existing start check covers a recorded scan.
6. Users find vaults through their own organization's node, which shows vault addresses only once
   the gateway is ready (D8). The exit app pins the manifest digest and re-derives every script.
7. Exits can always reference the scripts they need (an applied vault is 15,452 bytes, near the
   16,384-byte transaction limit, `BUDGETS.md`): reference scripts sit at an unspendable address (D5).

**Assumption:** a deposit sent to a vault address before readiness is recorded uncredited (D6). It
is recoverable once the gateway is ready (exit mode's `RefundUncredited`, a governed sweep when one
exists, or for the open vault the owner's release), and lost only if the gateway is never deployed
(§11, R1).

## 4. Pinned references

Internal only; no external specification is relied on.

- ADR-059 at `71bc60519`: D4 (identifiers and the acyclic derivation order), D8b (pinned anchor
  identity and the deposit gate), D8c (nullifier layout and the bootstrap gate), D8g (escape hatch,
  R1–R5, §8 timeouts), D14 (the ledger's settings), §7 framework addition 7.
- ADR-065 at `71bc60519`: D5 (observers), D6 (the open vault's credit gate), D7–D9 (held deposits).
- ADR-056 at `71bc60519`: D2, D10, D11, D12.
- #193 at `2bf0aa7e6`: the thread and shard derivations and token names.
- ADR-071 at `56a301a9a` (PR #186): §11 M5.
- Costs use the repository's own figures: applied script sizes from
  `capabilities/asset-gateway-onchain/BUDGETS.md` ("Script sizes", at `71bc60519`), the 4,310
  lovelace-per-byte figure used by `AssetPaymentsSettings`, and the reference-output sizing of
  `GatewayDevnet.publishRefs` (`(bytes + 400) × 4,310 + 1,000,000` lovelace). They are estimates, not
  measured on a public network; #193 changes the script bytes slightly.

## 5. Decisions

### D1. The genesis id commits to the gateway's inputs, not to the values derived from them

The cycle is broken by moving the line between what is chosen and what is derived:

- A **gateway plan** (D2) holds every input of the derivation: the assets, the seed transaction, the
  timeouts, the backend, the other script parameters a deployment chooses, and the **derivation
  digest** (*r2*): the digest of the derivation version and of every template envelope it applies.
- The **derived values** are a pure function `Derive(G_eff, plan, S)` of the effective genesis id, the
  plan and the chain's other sealed settings, over the templates of the sealed plugin bundles: the
  domain id and `domain.genesis-id`, every policy id, script hash, address and token name, and the
  gateway blocks of the ledger, the observers, the pinned anchor and the executor (D3 lists them).
  `Derive` refuses unless the templates it applies have the plan's derivation digest.
- The configured genesis id is computed as 056-D2 says, over the sealed settings **with the plan and
  without the derived namespaces**: `G_cfg = SHA-256(domain ‖ invite ‖ 0 ‖ chainId ‖ 0 ‖
  canonical({settings \ derived, composite}))`. `G_eff = Effective(G_cfg, S \ derived)` is the
  runtime's fold (§1.2), extracted into one shared function and computed over the non-derived settings
  only (*r2*, D3). Then `seal` computes `Derive(G_eff, plan, S)` and writes the derived namespaces
  into the sealed settings. The fingerprint covers them.

The genesis id still commits to everything: the derived values are a function of what it covers, so
two chains with the same genesis id have the same gateway. The domain's genesis id is always `G_eff`
(059-D4's "genesis id" is the chain's effective one), so the domain id, the anchor datum and the vault
parameters agree by construction.

Seeds are inputs, so they exist before `seal`: `gateway prepare` creates them in one transaction
(D2). This is the "pre-genesis domain id" option made the chain's own: the vault's `chainGenesisId`
equals the anchor datum's genesis id, which is `G_eff`, so a separate pre-genesis id would have to be
the chain's genesis id anyway.

*Rejected:* a fixed configured id like the harness's (commits to nothing); a two-phase seal (either
the second phase changes the id, which is this decision, or the id does not cover the gateway); a
governed post-genesis binding (needs framework addition 7); a thread token in place of the genesis id
(a script change, and the token's policy is seeded too). §14 has the comparison.

### D2. The gateway plan, and one seed transaction

A payments chain's draft gets a `gateway:` block. Everything in it is chosen; nothing derived may
appear in the draft (I67). Illustrative shape:

```yaml
chains:
  - id: pay
    recipe: custom-plugin
    answers: {stateMachine: asset-payments}
    gateway:
      seed-tx: 5f3c…e1                # written by `gateway prepare` on the lead's node; do not edit
      shard-backend: julc             # julc | aiken
      vaults:                         # dedicated vaults, in order
        - {asset: lovelace, ticker: ADA, decimals: 6}
        - {asset: <policy id>.<asset name hex>, ticker: USDM, decimals: 6}
      open-vault: {backend: aiken}    # optional (ADR-065); its genesis lanes as today
      escape-hatch: {heartbeat-timeout-ms: 259200000, forced-deadline-ms: 259200000,
                     max-pause-ms: 604800000}
      exit-delay-ms: 86400000
```

- The deployer is the lead (Q4). The plan's other script parameters (continuation floor, batch caps,
  exit-delay bounds, mint window, anchor validity window) default to the profile's values, as
  `GatewayDevnet.derive` uses them; a plan may set them within the scripts' bounds. `seal` adds the
  derivation digest of its own distribution. (*r5*: in M1 the batch caps, the exit-delay bounds, the
  mint window and the open vault's lane status are fixed by the derivation version; §16 A1.)
- **One seed transaction.** `gateway prepare` builds one transaction whose outputs are the seeds, in
  a fixed role order: output 0, the anchor thread, paid to the lead's anchor wallet; output 1, the
  exit-mode thread; then one shard seed per dedicated vault in vault order; then the open vault's
  shard seed; each paid to the deployer wallet. The plan records only the transaction id; the roles
  follow from the plan.
- **How `seed-tx` reaches the coordinator** (*r2*). `gateway prepare` writes `seed-tx` into the lead's
  copy of the draft and keeps a prepare record (the seed transaction id and its signed bytes) in the
  lead's node directory. When the coordinator is not the lead, the lead sends the updated draft back,
  as operators send member cards. The lead's own `join` compares the sealed `seed-tx` with its prepare
  record and refuses a difference (D4).
- **Sealed form.** `seal` writes the plan into the chain's sealed settings under a `gateway.`
  namespace that the gateway plugin declares as a consensus extension namespace, so the genesis-id
  input covers it with no new field. The plan has exactly the fields above; CIP-113 vaults, issuer
  controls and composite sources are not part of it (Q6, Q7), and `seal` refuses unknown fields.

### D3. One derivation, used by seal, join, the node, verify, the exit app and QA

- `GatewayDerivation` in `capabilities/asset-gateway-cardano-support` (a pure library) takes
  `(G_eff, plan, S)` and returns every derived value in this order (*r2*, following #193):
  1. the domain: `GatewayDomain` from `G_eff`;
  2. the anchor identity: `AnchorThreadPolicy(seed 0)`, the anchor validator, its thread name, with
     `G_eff`, application id, profile and fingerprint;
  3. the escape hatch: `ExitModeThreadPolicy(seed 1)`, then `ForcedInboxValidator`, then
     `ExitModeThreadValidator` (059-D4 step 3);
  4. per vault: its shard script from its pinned seed (`ShardBackend.derive(seedTxId, seedIndex,
     network)`, by backend and custody type);
  5. per vault: the vault script from that shard hash, its `VaultId` and enterprise address;
  6. per vault: the shard token names `[i] ‖ vaultScriptHash`;
  7. the exit-mode thread token, named with the exit-mode validator's hash;
  8. the open vault and its exit delegate, the same way.
- It also returns the **expansion**: the derived settings in their places:
  - `machines.asset-payments.*`: `domain.*`, `vaults.N.*`, `open-vault.*`, `forced.*`, observer ids;
  - `observers.<id>.*` of `asset-vault-deposit-v1`, `asset-vault-payout-v1`, `asset-anchor-v1`,
    `asset-shard-bootstrap-v1`, `asset-exit-mode-v1` and `asset-forced-withdrawal-v1`;
  - `anchor-profile.version` and `anchor-profile.pinned.*` (*r5*: `anchor.mode` is a sealed input
    that the plan requires to be `script`, not a derived key; §16 A1);
  - the executor's non-secret pins as node-local settings (`effects.executors.asset-settlement.*`
    without `owner`, fee wallets or other keys, which `gateway role` sets, D5).

  The namespaces the expansion writes are **the derived namespaces**. Settings the draft may still set
  (for example `machines.asset-payments.max-intent-ttl-ms`) lie outside them.
- **One identity computation** (*r2*). Seal computes `G_eff` with the settings-only fold over the
  non-derived settings, expands, then constructs the machine once from the expanded settings (as #180
  does) and asserts that the identity the machine context reports equals `G_eff`. `Effective` moves out
  of `AppLedgerRuntime` into one function that the runtime and seal share.
- Seal reaches the derivation through the plugin catalog, as #180 reaches the machine: the gateway
  bundle contributes a seal-time derivation, and `AppChainSealResolver` asks every selected bundle for
  one. The generic seal code knows nothing about payments (AGENTS.md: optional behavior crosses the
  plugin catalog).
- `GatewayDevnet derive` and `boot-*`, and the exit app's manifest checks, call the same library
  (D10).

### D4. Four independent checks of the derived values

Every check compares the **derived namespaces as whole sets** (*r2*): the keys present under them
must equal the expansion's keys exactly, each with the derived value. A missing key, an extra key or a
different value refuses. No layer may override a derived key: not the draft (I67), not
`config/node.yaml`, not `config/local.yaml`.

| Where | What it recomputes | On mismatch |
|---|---|---|
| `seal` | `G_cfg`, `G_eff`, `Derive`, the derivation digest; that no draft key lies in a derived namespace; the plan's bounds | refuses to seal |
| `join` (every operator, offline) | the same, from the sealed file and its own distribution's bundles (whose digests `join` already checks, 056-D2); on the lead, also `seed-tx` against its prepare record | refuses to join |
| node start, when a gateway plan is sealed (*r3*) | the gateway bundle recomputes `Derive` from the runtime's `G_eff` and the sealed plan and compares the derived namespaces as sets; the runtime identity must equal `G_eff`; the ledger checks `domain.genesis-id = G_eff` | refuses to start |
| `gateway verify` (every operator, against its own node's L1 view) | the bootstrap transactions on L1 (D5) | reports, and `status` shows the gateway not verified |

`join` re-deriving extends 056-D2's "join never re-resolves": it re-resolves nothing, it checks a pure
function and refuses; with identical bundles it cannot read the file differently.

### D5. The ceremony: commands, who signs, who pays

A new verb group, `yano.sh appchain gateway`, plus small changes to `new`, `seal`, `join` and
`anchor`. Full sequence for three operators, alice (lead, deployer), bob and carol:

| # | Who | Command | What it does |
|---|---|---|---|
| 1 | coordinator | `new paydemo --network devkit --operators alice,bob,carol --chain pay=custom-plugin --answer pay.stateMachine=asset-payments --gateway pay.vaults=lovelace:ADA:6` | writes the draft with the `gateway:` block |
| 2 | each operator | `request paydemo.draft.yaml` | unchanged |
| 3 | lead | `gateway prepare paydemo.draft.yaml [--chain pay] [--l1 <url>]` | creates `secrets/gateway.key` and the anchor wallet if absent; shows both addresses and the cost; funds them (DevKit's faucet) or waits for funds; builds and signs the seed transaction, persists it in the prepare record, submits it, waits for the network's stability depth; writes `seed-tx` into the draft |
| 4 | coordinator | `seal paydemo.draft.yaml` | D1, D4; prints the gateway summary (assets, vault addresses, deployer, seed transaction, timeouts, derivation digest) after the fingerprint |
| 5 | each operator | `join paydemo.chain --expect-fingerprint …` | D4; on the call, operators also read out the summary's vault addresses |
| 6 | each operator | `start` | unchanged; nodes follow L1 from now on (the launch rule's precondition) |
| 7 | lead | `anchor paydemo --chain pay` | the existing step, with the pinned identity: the bootstrap consumes seed output 0 only. It bootstraps only on a fresh, conclusive forced-inbox scan that finds no unrecorded request (*r2*, *r3*): an unknown or stale scan waits, and a found request refuses (059-R5's remedy). It refuses on any other node until the thread exists |
| 8 | lead | `gateway deploy paydemo --chain pay` | mints the exit-mode thread and each shard set, publishes the reference scripts at the unspendable address, pays each vault's floor top-up; each step first checks L1 and persists its signed transaction before broadcast (D9); writes the public deploy record `paydemo.pay.gateway.json` (the seed, bootstrap and reference-script outpoints) |
| 9 | each operator | `gateway verify paydemo.pay.gateway.json` | with its own node, checks the **bootstrap transactions**, which are immutable, as the observers do (*r2*): each seed spent by its role's transaction; each shard mint producing 16 tokens `[i] ‖ vaultHash` at the derived shard address with the empty root; the thread mint producing the token named with the exit-mode validator hash at that validator's address with `NORMAL`; the anchor bootstrap with the genesis roster and threshold; each reference output holding exactly the derived script bytes at the unspendable address; the floor top-ups. It does not read current datums, which change after first use. Then it waits for the ledger's readiness (D6) and writes the reference-script outpoints into this node's local configuration, then restarts the node, or tells the operator to, because the settlement executor builds its services once at startup (*r4*) |
| 10 | operators | `gateway role owner` (one operator), `gateway role relayer` (one or more) | writes the executor role into `config/local.yaml` (and the reference-script outpoints, when `verify` has not), creates the fee wallet in `secrets/`, funds it (DevKit) or waits; restarts the node, or tells the operator to, for the executor to take the role (*r4*); every member co-signs by default |
| 11 | anyone | `status` | adds `gateway: ready` (from committed facts), the manifest digest to compare, and the roles |
| 12 | anyone | `gateway manifest paydemo --chain pay` | writes the `yano-x-exit-manifest/v1` for the exit app (the node serves the same, D8) |

**Reference-script outpoints are node-local** (*r2*, *r3*). They exist only after `deploy`, are not
part of the sealed file or consensus, and reach each node's configuration through `gateway verify` or
`gateway role`. They are optional executor settings: a node started without them (as every node is
at step 6) runs the forced-inbox guard, reconciliation and anchoring only, and its settlement
(`Settle`, `Accept`, exit relaying) starts once `verify` or `role` has written them. This needs one
code change: `AssetSettlementSettings.parse` requires `vaults.N.script-ref`, `vaults.N.shard-script-ref`
and the open vault's refs (`AssetSettlementSettings.java:353-354, 521`), and accepts their absence
after M3.

**Who signs and who pays**

| Step | Signs | Pays (estimates, §4) |
|---|---|---|
| seed transaction | deployer wallet | fee; the seeds' ADA carries into the mints |
| anchor bootstrap and advances | anchor wallet; advances co-signed by a threshold (059-D8b) | anchor fees (056-D10) |
| exit-mode and shard mints | deployer wallet (seed holder) | per vault 16 shard outputs (the harness uses 2 ADA each) plus fees; the thread outputs stay locked for the deployment's life |
| reference scripts | deployer wallet | about 69 ADA for a 15,452-byte vault and 22 ADA for a 4,562-byte shard, locked at the unspendable address for good |
| floor top-ups | deployer wallet | each vault's continuation floor (2 ADA in the harness), which becomes vault custody |
| `Settle`, `Accept` | owner's fee wallet; `Settle` co-signed by a threshold of members | fees, min-ADA supplements per its settings |
| relayed `Exit`, proved `Accept` | relayer's fee wallet | fees |

No L1 step needs a threshold of operators: the one-shot policies, #193's token names, D4 and D6
together make a single deployer sufficient. Members sign only what they sign today (anchor advances,
`Settle`, `Accept`).

**Networks**

| | DevKit | preview, preprod | mainnet |
|---|---|---|---|
| `network:` value | `devkit` (new, D7) | `preview`, `preprod` | `mainnet` |
| Funding | DevKit's faucet, automatic | operator wallets | operator wallets |
| L1 API before start (`prepare`) | DevKit's Yaci Store | `--l1 <url>`, any Blockfrost-compatible API (the lead's own Yano node in L1-only mode, or a provider) | as preprod |
| Stability depth sealed | 2 (as 056's devnet rule) | 36 (#180's public-network default) | 36 |
| Confirmations | `--yes` allowed | each paying step shows the cost and asks; `--yes` allowed in scripts | each paying step needs the operator to type the network name; never implied by `--yes` |
| Exit drills | wall clock (≥ 6 h exit delay, ≥ 24 h triggers) | wall clock | none |

`gateway verify` always reads L1 through the operator's own node. The lead-produced devnet
(`network: devnet`) gets no gateway (Q3).

### D6. One readiness gate for every vault, in consensus

A vault is **ready** when the ledger has committed all of (*r2*, *r3*):

1. the 059-D8b anchor gate, from `asset-anchor-v1`: the stable anchor bootstrap with the genesis
   roster and threshold, whose datum's anchored height is no greater than the applying height, **and**
   the first stable anchor advance at a strictly higher height that carries the genesis roster. Credit
   therefore never opens on a bootstrap root alone;
2. a `VERIFIED` `asset-shard-bootstrap-v1` observation of the vault's 16 shards;
3. the exit-mode thread verified as placed: a stable `asset-exit-mode-v1` observation of the token
   named with the exit-mode validator hash at that validator's address with `NORMAL`.

The gate applies to dedicated vaults and the open vault alike, and to both ways a deposit becomes a
balance: direct credit at observation, and a claim of a held deposit (`CLAIM_DEPOSIT`, 065-D8). For
the open vault, 065-D6's per-lane conditions still apply on both paths: the lane's floor is funded and
its status enables deposits (*r3*).
Until a vault is ready:

- `payments/info` omits the vault's address and script hash and reports `depositsEnabled: false`,
  with the gateway `ready: false` and its unmet facts; `deposits/build` refuses. (A node adds a
  node-local condition of its own before offering deposits, D8.)
- A deposit observed at a dedicated vault is recorded `UNCREDITED` with the unmet fact as its reason
  (`NOT_ANCHORED`, `NOT_BOOTSTRAPPED`, `EXIT_THREAD_NOT_PLACED`); it leaves as any uncredited
  dedicated-vault deposit does: a governed sweep, or `RefundUncredited` in exit mode
  (`DepositRecovery.java:25-26`). The open vault holds it as 065-D7 does, and its claim waits for the
  gate.

A dedicated vault's floor top-up is not part of the gate: anyone can add it, and `gateway verify`
reports it.

**Implementation.** The readiness-gates PR ("asset-gateway: readiness gates before crediting
deposits", stacked on #193) implements this decision: the gate, the exit-thread placement fact, the
reason codes and the domain API's omission of unready addresses. It ships early, independently of
ADR-071 and of the CLI (M2), and harness-built chains get it too.

### D7. DevKit as a network

`network: devkit` joins `Names.NETWORKS` (`Names.java:10`). Members are L1 clients of DevKit's node,
as `devkit-demo.sh`'s `l1_args` makes them. DevKit's node address and admin URL are node-local (each
operator's `request` records how it reaches DevKit; the defaults are DevKit's). DevKit's genesis files
and slot zero are read from DevKit, as `devkit-demo.sh`'s `genesis()` does (the exact source is set in
M3); the sealed file records DevKit's L1 genesis id, as for public networks.

### D8. What users and clients get

Clients talk to their own organization's node and trust it (§3). The D6 consensus gate is what
makes a ready vault the members' commitment, so the client checks no readiness proof (*r2*; I72
withdrawn). Proof availability for exits stays as ADR-059 defines it.

- **Discovery stays `payments/info`.** Once a vault is ready it lists the vault's address and script
  hash, as today; before, it omits them (D6). It gains a `gateway` section: `ready`, the unmet facts,
  and the deployment manifest's digest and path.
- **The deployment manifest** (`yano-x-exit-manifest/v1`, the format the exit app reads) is served
  at a new domain route `payments/deployment`. The node builds it from its sealed plan, the derived
  values and its node-local reference-script outpoints. It holds no secret. Operators compare its
  digest in `status`.
- **Offering deposits is a node-local rule** (*r3*). A node reports `depositsEnabled: true` and serves
  `deposits/build` for a vault only when the vault is ready (D6) **and** its own manifest has verified
  reference-script outpoints (D5). This is not a consensus gate: it decides what this node offers,
  not what the ledger credits.
- **The payments client** offers a deposit for a vault whose `depositsEnabled` is true, shows the
  manifest digest, and links the exit app with that digest as `manifestPin`.
- **Third parties** re-derive every script from the manifest (the exit app's builder does at startup)
  and can recompute `G_cfg` and `G_eff` from the sealed file if the operators publish it; the manifest
  names the sealed fingerprint.

### D9. Idempotency and recovery

- **Every step reads L1 first.** `prepare` reuses a seed transaction already in its record and on L1;
  `deploy` skips a mint whose tokens exist, a reference script already present, a top-up already
  made. A one-shot mint cannot repeat: its seed is gone.
- **Signed bytes before broadcast** (*r2*). Each step persists its signed transaction before
  broadcasting it, and a retry rebroadcasts the same bytes until the transaction is on L1 or its
  inputs are spent by another. A transaction is **expired** (*r4*) when the block at the stability
  depth below the tip has a slot at or past its TTL and the transaction is not in the chain up to that
  block; it can then never land, and the step builds, persists and broadcasts a replacement (*r3*).
  The rule counts blocks and compares slots, so sparse blocks do not shorten it. A one-shot mint's replacement spends the same seed, so at most one of them
  lands. The journal is just that: one entry per step with its current signed transaction
  (`gateway/<app>/<chain>.journal.json` in the lead's node directory).
- **Seeds are reserved.** No CLI wallet operation selects a seed output as an input, and the deployer
  wallet holds nothing else (I74).
- **What needs a new ceremony** (a new draft or reseal, with fresh seeds; nothing is deleted): a seed
  spent by anything but its role's transaction; a bootstrap that `gateway verify` refuses; the 059-R5
  start check firing; the deployer key lost before every seed is spent by its role. Before `seal`,
  `prepare` simply runs again; after `start`, the gateway stays not ready and users are never offered
  its vaults (D6). A missing reference script or top-up needs only `deploy` again. After the gateway
  is ready, nothing in this ADR needs a new ceremony.

### D10. The QA harness moves onto the ceremony

`devkit-demo.sh` becomes a script of standard commands (`new` … `gateway role`) on `network:
devkit`. `GatewayDevnet` keeps the user-side commands it drills (deposits, transfers, exits, forced
requests, publication). It also keeps `derive`, `distribute`, `publish-refs`, `boot-*` and
`floor-topup` (*r3*), now calling `GatewayDerivation`, for the exit-mode drills on the
time-advanced private L1 (`devkit-exit-mode-demo.sh`), which the ceremony does not target. Those
chains are configured directly and seal no gateway plan, so D4's node-start check does not apply to
them.

### D11. Interaction with ADR-071

ADR-071 M5 moves `asset-payments` intents onto its replay-window helper and changes the domain API's
intent views, the payments client and the gateway QA harness (071 §11). This ADR's CLI, client,
domain API and harness work (M1, M3, M4) changes the same parts and the intent domain's genesis id
(D1), so it starts after 071 M5 has merged: the payments vectors and fixtures are regenerated once,
and D10 rewrites the harness 071 M5 leaves. D6's ledger gates (M2) touch neither and ship first.
Exits keep needing proofs at the latest L1-stable anchor height (059-D8b), which 071 D9 keeps.

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I66 | No key of a derived namespace is an input of `G_cfg` or of `Effective`: `G_eff` is computed over the non-derived settings, and the identity of the machine constructed from the expanded settings equals it. | D1, D3 |
| I67 | No derived value is authored: `seal` refuses a draft that sets any key in a derived namespace, `state.genesis-id`, or an unknown plan field. | D1, D2 |
| I68 | Every derived namespace equals the expansion `Derive(G_eff, plan, S)` exactly, as a set of keys and values, at `seal`, every `join` and every node start; no configuration layer overrides it; the templates have the plan's derivation digest. | D1, D3, D4 |
| I69 | The gateway's genesis ids agree: `domain.genesis-id` = the anchor datum's genesis id = every script's `chainGenesisId` = the node's effective id. | D1, D4 |
| I70 | `Derive` is deterministic and offline: the same inputs and bundles give the same bytes on every machine; it reads no clock, network or environment. | D3 |
| I71 | No vault, dedicated or open, turns a deposit into a balance (by direct credit or by a claim of a held deposit) before it is ready (D6), and `payments/info` shows no address for it until then. | D6, D8 |
| I72 | *(withdrawn in r2)* Clients trust their own organization's node; I71 carries readiness. | — |
| I73 | *(reworded in r3)* A node offers deposits to a vault (`depositsEnabled`, `deposits/build`) only when the vault is ready and the node's manifest has verified reference-script outpoints; from then on every credited deposit has a way out that needs no operator: pinned anchor, verified shards, placed exit-mode thread, the forced inbox, the reference scripts and a published manifest. The reference scripts are not part of the D6 gate, because anyone can publish them; this node-local rule is what protects deposits. | D5, D8 |
| I74 | A seed output is spent only by its role's bootstrap transaction; no tooling selects it for anything else. | D2, D9 |
| I75 | Re-running any gateway step after an interruption broadcasts only the bytes persisted for that step, or, once that transaction is expired (the block at stability depth has a slot at or past its TTL and the transaction is absent from that chain, D9), a persisted replacement; it never mints twice and never pays twice for a confirmed step. | D9 |
| I76 | No step submits a preprod or mainnet transaction without the operator's explicit confirmation of the network and the cost; on mainnet `--yes` does not imply it. | D5 |
| I77 | A new seed set gives a new `G_cfg`: two deployments never share a genesis id. | D1, D2 |

## 7. Compatibility and migration

- **Genesis id.** Payments chains sealed with a gateway get a different `G_cfg` than the same draft
  would before (the plan is in, the derived namespaces are out). Chains without a gateway keep 056-D2
  exactly.
- **Drafts.** Hand-entered `domain.genesis-id`, `vaults.N.script-hash`, `vaults.N.address` and the
  observers' copies are refused (I67). The #191 guide's rehearsal path is replaced by the ceremony on
  DevKit (M4).
- **Ledger.** D6 sets the credit rule for every vault, with new reason codes and an observation fact:
  new chains only, in place, in the readiness-gates PR.
- **Observer identity.** `asset-exit-mode-v1` gains the placement fact, which changes its consensus
  identity bytes: new chains only.
- **Sealed file.** `yano-appchain-chain-v1` keeps its shape; the plan is ordinary chain settings
  under `gateway.`. `Names.NETWORKS` gains `devkit`.
- **Harness chains.** `devkit-demo.sh` deployments are regenerated by M4 (and by #193); retained
  harness state is QA output and is not migrated.
- **Artifacts.** If M1 or M3 adds a module, `config/artifacts-v1.json` and its verification tests
  change with it (AGENTS.md).

## 8. Milestones

| Milestone | Scope | Entry gates | Exit criteria |
|---|---|---|---|
| M0 | Nothing but the base for M1, M3 and M4 | This ADR accepted; ADR-071 M5 merged into the payments stack | The branch for M1 is cut from that merge |
| M1 | `GatewayDerivation` (D3) in #193's order with the derivation digest; the plan format (D2); the shared settings-only `Effective`; seal's catalog contribution, the genesis-id rule, I67 and the set comparison; `join`'s re-derivation and the lead's `seed-tx` check; the node-start check | M0 | T1–T4; `test`, `verifyArtifactInventory`, `verifyJvmOnlyBuild`; I66–I70, I77 |
| M2 | D6, in the readiness-gates PR: the gate for dedicated and open vaults (direct credit and held-deposit claims), the exit-thread placement fact, the reason codes and recovery vectors, the omission of unready addresses from `payments/info` | #193 merged; independent of M0 and ADR-071 | T5, T6's validator-boundary cases, T12; I71 |
| M3 | §16 A1's M3 items; `network: devkit` (D7); `gateway prepare`, `deploy`, `verify` (with its diagnostics), `role`, `manifest` (D5); optional reference outpoints in `AssetSettlementSettings`; `anchor` with the pinned identity and the forced-inbox scan rule; the journal (D9); D8's `gateway` section, node-local deposit rule and `payments/deployment` | M1, M2 | T6's DevKit cases, T7–T9; T10 without the exit soak; I73–I76 |
| M4 | §16 A1's M4 item; payments client and exit app (D8); docs: `payments-chain.md` describes the ceremony; QA harness on the ceremony (D10); release-QA test `appchain-payments-gateway` | M3 | T10 in full (T11's soak run once), T13, T14; smoke of the built ZIP |
| M5 | The preview/preprod rehearsal runbook and the mainnet gates (design; running them needs the maintainer's authorization) | M4 | Runbook reviewed |

## 9. Verification and test plan

Values in vectors come from an independent path, never from the code under test.

- **T1 Derivation vectors.** For a fixed set of plans (ADA only; ADA and a token; with the open vault;
  julc and Aiken shards; a composite component id), every policy id, script hash, address and token
  name computed two ways: by julc `applyParams` over the committed templates (the `GatewayDevnet`
  path at `2bf0aa7e6`) and by `GatewayDerivation`'s flat-template application. Ids (`GatewayDomain`,
  `VaultId`, `OpenVaultId`) are checked by the independent script
  `capabilities/asset-gateway-contracts/scripts/verify-asset-gateway-vectors.py`. A template whose
  digest differs from the plan's is refused.
- **T2 Acyclicity (I66, I67, I77).** Changing any derived key leaves `G_cfg` and `G_eff` unchanged;
  changing any plan field or the seed transaction changes `G_cfg`; the machine constructed from the
  expanded settings reports `G_eff`; a draft with any key in a derived namespace, `state.genesis-id`
  or an unknown plan field is refused.
- **T3 Set equality (I68).** For each derived key, a sealed file with that value changed, with an
  extra key added under a derived namespace, or with a key removed (fingerprint recomputed) is refused
  by `join` and by node start; a `config/local.yaml` setting a derived key is refused at start; the
  lead's `join` refuses a `seed-tx` that is not its prepare record's.
- **T4 Identity agreement (I69).** On a started chain: `domain.genesis-id`, the anchor datum's genesis
  id, the vault parameters' `chainGenesisId` and `GET …/state/identity` are equal.
- **T5 Readiness gate (I71).** For a dedicated vault and the open vault: a deposit before each gate
  fact is not credited (dedicated: `UNCREDITED` with that reason; open: held, and a `CLAIM_DEPOSIT`
  refused with that reason); after all three, credit and claims succeed; a bootstrap datum whose
  anchored height is above the applying height does not count, and a stable bootstrap without the
  strictly higher advance carrying the genesis roster does not open the gate; `payments/info` omits the
  address and `deposits/build` refuses until ready; recovery guidance vectors cover the new reasons.
  *(r3)* After every vault-wide fact has committed, an open-vault deposit on an unfunded lane, or on a
  lane whose status does not enable deposits, is still not credited and its `CLAIM_DEPOSIT` is refused;
  a held claim succeeds only on a funded, enabled lane.
- **T6 Placement (*r2*, aligned with #193; split in *r3*).** The gate opens only for the derived
  placement.
  - *Validator boundary (M2, script evaluation):* every placement the scripts make impossible is
    refused there: a thread or shard mint to any other address, with any other datum, with a
    reference script or extra assets in the carrier, or with a token name inconsistent with its
    actual carrier (*r4*): a thread token not named with the hash of the script it sits at, a shard
    token whose name does not match the shard index and vault it is checked against.
  - *Self-consistent mint for another vault, on DevKit (M3):* a shard mint whose tokens
    `[i] ‖ otherVaultHash` are consistent with their own carrier lands on L1, because the shard script
    cannot pin the vault hash (the vault is derived from the shard's hash, D3). It is refused against
    the sealed deployment: the D6 gate stays closed for the sealed vault and `gateway verify` names the
    case (*r4*). Likewise a thread mint for another thread validator.
- **T7 Idempotency (I75).** Kill `prepare` and `deploy` after persisting, after broadcasting and after
  confirmation of each step; re-run; the L1 state equals an uninterrupted run, each retry broadcasts
  the persisted bytes, and there is no second mint and no duplicate reference output. *(r3)* A
  persisted transaction held back until it is expired (D9) is replaced by a rebuilt, persisted one
  that lands; for a one-shot mint, the expired and the replacement spend the same seed. *(r4)* With
  sparse blocks (few blocks, wide slot gaps), no replacement is built while the block at stability
  depth has a slot before the TTL, even when the tip's slot is past it.
- **T8 Recovery.** Each case of D9's "new ceremony" list, on DevKit: the tool names the remedy and
  deletes nothing.
- **T9 Launch rule.** A forced request minted between `seal` and `start` makes the settling and
  anchoring nodes refuse to start (existing check); a fresh ceremony then starts. *(r3)* The
  transition: a node starts with an unknown scan (the L1 view not yet conclusive), a request is
  minted, and `anchor` then runs: its fresh scan finds the unrecorded request and the bootstrap is
  refused; with an unknown or stale scan it waits and submits nothing.
- **T10 End-to-end on DevKit, standard commands only.** Three operators on one machine, Yaci DevKit
  running:
  1. `new` with `--network devkit` and `--gateway` for ADA and one token vault; `request` ×3.
  2. `gateway prepare` (alice, the lead); `seal`; `join` ×3 with `--expect-fingerprint`; `start` ×3.
  3. `anchor` (alice); `gateway deploy` (alice); `gateway verify` (alice, bob, carol);
     `gateway role owner` (carol), `gateway role relayer` (bob), each restarting its node;
     `status --wait` shows `gateway: ready` on every member, with the same manifest digest, height,
     root, genesis id and capability digest, and shows carol's owner and bob's relayer roles active
     (after their restarts) before any deposit (*r4*).
  4. Payments client (`PAYMENTS_NODE_URL` = a member) with DevKit's browser wallet: register; deposit
     ADA and the token; both credited; `Accept` moves them into custody.
  5. Transfer to a second registered account; balances and proofs verify.
  6. Withdraw; the claim is reserved, settled by carol's owner with a threshold co-sign, observed
     `PAID`; the L1 payout is in the user's wallet.
  7. Exit: a second withdrawal is left unsettled (owner stopped); after the exit delay the claim is
     `EXIT_ELIGIBLE` and the user pays it out with the exit app pinned to the node's manifest digest,
     with no operator action. On DevKit this waits the 6-hour minimum (T11).
  8. Restart every member; catch-up; the gateway stays ready; a second deposit credits.
- **T11 Exit timing.** DevKit cannot advance time, so T10 step 7 is a soak run, nightly and before a
  release (Q8). The exit-mode triggers and `BalanceExit` from a frozen snapshot stay in the existing
  drills on the time-advanced private L1 (`qa/harness/asset-gateway/devkit-exit-mode-demo.sh`), with
  `GatewayDevnet derive` and `boot-*` calling `GatewayDerivation` (D10).
- **T12 Multi-node.** As AGENTS.md requires for runtime changes: identical height, root, profile,
  genesis and capability-manifest digest; finality certificates; proof retrieval; restart and
  catch-up; anchor state.
- **T13 Docs executed.** An agent follows the rewritten `payments-chain.md` from a clean distribution
  on DevKit, as the #191 check did, and reaches T10 step 6.
- **T14 Release QA.** `qa/release-qa.sh --only appchain-payments-gateway` runs T10 steps 1–6 and 8
  against the integrated distribution jar.

## 10. Consequences

- Operators get one ceremony for the ledger and its gateway, on DevKit and the public networks.
- `seal` needs the seed transaction, so the lead acts before sealing, and a gateway chain needs its L1
  before seal.
- Every operator checks the gateway itself at `join` and `gateway verify`; the fingerprint call gains
  the gateway summary.
- Every vault credits under one readiness rule, which ships ahead of the rest.
- The harness and the CLI share one derivation.
- The lead is a single point of liveness until readiness, not of safety.

## 11. Risks

| ID | Risk | Mitigation |
|---|---|---|
| R1 | A deposit sent to a vault that never becomes ready cannot leave. | D6: no node lists the address (it is omitted from `payments/info` until ready, *r2*) and no vault credits; D8: a node offers deposits only once the vault is ready and its reference outpoints are verified (*r3*); `deploy` runs right after `anchor`. The address is known before readiness only to the operators, from the sealed file. |
| R2 | The reference scripts lock tens of ADA each for good (§4 estimates). | Shown before every paying step. |
| R3 | Public-network `prepare` needs an L1 view before the lead's node has synced. | One `--l1` URL, any Blockfrost-compatible API; it is not trusted for safety (§3). |
| R4 | A lead that stalls holds up launch. | A new draft with another lead; D9. |
| R5 | D6 changes a consensus rule on the payments stack. | In place under the preview rule, in its own PR; T5, T6, T12. |
| R6 | DevKit exit tests take hours. | T11 runs the soak nightly and before a release. |

## 12. Production and audit gates

In addition to 059-§12 (the contracts are not audited and must not hold material funds):

1. T1–T14 pass on the release candidate.
2. A preprod rehearsal of the full ceremony with three operators on separate machines, authorized by
   the maintainer, before any mainnet use.
3. The mainnet confirmation rule (I76) reviewed.
4. The deployment manifest and the sealed file are published together before users are invited.

## 13. Open questions

All resolved in r2 by the maintainer's triage.

- **Q1. Where do reference scripts live?** *Resolved (r2):* an unspendable address, on every network.
- **Q2. Gate in consensus or only in the client?** *Resolved (r2):* in consensus (D6).
- **Q3. A gateway on the lead-produced devnet?** *Resolved (r2):* no; gateways on DevKit and the
  public networks only.
- **Q4. Who may be the deployer?** *Resolved (r2):* the lead only.
- **Q5. L1 access before start on public networks.** *Resolved (r2):* one `--l1` URL to any
  Blockfrost-compatible API; `gateway verify` uses the operator's own node.
- **Q6. CIP-113 vaults and issuer controls in the plan.** *Resolved (r2):* a follow-up; the plan has
  no fields for them.
- **Q7. Composite chains.** *Resolved (r2):* the component id now (it only changes the key layout);
  the composite's canonical draft source later.
- **Q8. The 6-hour exit soak on DevKit.** *Resolved (r2):* nightly and before a release.
- **Q9. Should `seal` check the seeds on L1?** *Resolved (r2):* no; `seal` stays offline.

## 14. Alternatives considered

| Option | What it does | Why not |
|---|---|---|
| **A. Inputs in, derived out (chosen, D1)** | The genesis id commits to the plan and seeds; derived values are a checked function of it | Needs seeds before seal, which every option needs (row D) |
| B. Fixed configured genesis id (the harness) | Choose `state.genesis-id` freely, derive scripts from it | The id commits to no setting, so 056-D2 does not hold and two chains can share an id |
| C. Two-phase seal | Seal the ledger, then seal the gateway as an amendment | If the amendment changes the id, it is A with an extra step; if not, the id does not cover the gateway, and the observers' consensus settings are not bound by it |
| D. Thread token instead of the genesis id | Scripts pin a one-shot token, not `chainGenesisId` | Changes every validator; the token's policy is seeded, so seeds are still needed before the vault hash; the genesis id is what binds the anchor's identity |
| E. Governed post-genesis binding | Start without vaults; bind them by a threshold vote | Observers pin vaults in their consensus identity; changing them needs framework addition 7 (059 M4b) |
| F. Fixpoint search | Find settings whose hash yields themselves | Not possible for a cryptographic hash |

## 15. Related findings (out of scope)

- A general re-derivation of every chain's genesis id at `join`, beyond the gateway, is a possible
  follow-up.
- 065-§15's remaining items (min-ADA credit for transfer-received tokens; a ledger path for governed
  sweep claims; dedicated vaults' exact-merge behavior) stay with ADR-065. Until a sweep path exists,
  a pre-ready uncredited dedicated-vault deposit leaves through exit mode.
- DevKit cannot advance time, which keeps exit-mode drills on the private time-advanced L1 (T11).

## 16. Amendments

### A1 (r5). What the M1 implementation settled

M1 (PR #208) settled these points. The decisions and invariants above are unchanged except where a
point names them.

- **The anchor mode is a sealed input.** `anchor.mode` is not in a derived namespace. The plan
  requires it to be `script`: seal refuses a gateway chain whose anchor block names another mode, and
  a gateway chain without an anchor block is sealed with `script`. The derivation pins the anchor
  identity under `anchor-profile.pinned.*` and sets `anchor-profile.version`. The runtime forwards
  `anchor.mode` only to a node that anchors, so the node-start comparison (D4) reads it on no node.
- **Parameters fixed by the derivation version.** In M1 the plan selects the seed transaction, the
  shard backend, the dedicated vaults, the open vault (backend, continuation floor, lanes), the
  escape-hatch timings, the exit delay and the continuation floor. The settle and exit batch caps, the
  exit-delay bounds, the forced-inbox mint window and the open vault's lane status are fixed by the
  derivation version and covered by its derivation digest. Making them selectable within the scripts'
  bounds, as D2 allows, is a follow-up that changes the plan format and the derivation version.
- **Networks and chain kinds.** A plan is sealed on preview, preprod or mainnet in M1; `devkit`
  comes with M3 (D7). A plan is sealed on a standalone `asset-payments` chain only (Q7), and not with
  authenticated snapshots, whose identity profile depends on the constructed machine.
- **Join.** `join` recomputes `G_cfg` from the invite, the chain id and the sealed settings without
  the derived namespaces, and refuses a different sealed genesis id. It refuses a plan in a chain's
  node-local settings and, for a planned chain, any node-local key in a derived namespace.
- **M3 entry items.**
  - The executor's non-secret pins (D3) are written by seal as node-local settings and compared at
    `join` and at node start. M1 derives them but does not write them.
  - The prepare record is the file `<node-dir>/gateway/<application>/<chain>.prepare.json`, whose
    `seedTx` the lead's `join` compares with the sealed `seed-tx`. `gateway prepare` writes it.
  - T4 runs on a started node and reads `GET …/state/identity`. M1 checks the constructed runtime's
    state identity.
- **M4 item.** A payments chain sealed without a plan does not accept hand-entered gateway values
  (§7): seal refuses keys in the derived namespaces when the chain has no plan.

## Revision history

- **r1** (2026-12-11): initial proposal.
- **r2** (2026-12-12; responds to the review of `d5049bb0f` by Fable and Codex, triaged by Fable):
  - Wording: requirements only, throughout §1, §3, §11 and §15.
  - D3, T6: the derivation order follows #193 (anchor identity; each shard from its pinned seed; the
    vault from the shard hash; the shard names `[i] ‖ vaultHash`; the thread named by its validator
    hash); T6 adds the wrong-vault and wrong-thread mint cases.
  - D6: one gate for dedicated and open vaults, for direct credit and held-deposit claims: the anchor
    bootstrap with genesis roster and threshold at a height no greater than the applying height,
    verified shards, the exit thread verified as placed in a stable observation. Implemented by the
    readiness-gates PR on #193; M2 ships it independently of ADR-071 and leaves the M0 gate.
  - D1, D4: the plan carries a derivation digest; derived namespaces are compared as exact sets;
    overrides are refused at every layer. Composite canonical source deferred with Q7.
  - D5: reference-script outpoints are node-local, written by `gateway verify` and `gateway role`;
    `anchor` refuses while the forced-inbox scan has no answer; `gateway verify` checks the immutable
    bootstrap transactions, not current datums.
  - D8: clients trust their own organization's node; the client readiness proof and I72 are
    withdrawn; proof availability stays in ADR-059.
  - D9: signed transactions are persisted before broadcast and the same bytes rebroadcast; the
    journal is reduced to that.
  - Fable's earlier points: P2-3 (settings-only fold, expand, construct the machine once, assert the
    runtime identity equals `G_eff`) in D3 and I66; P2-4 (no vault addresses in `payments/info` until
    ready) in D6, D8, I71 and R1; P2-5 (the lead's `join` compares `seed-tx` with its prepare record;
    how `seed-tx` reaches the coordinator) in D2 and D4; P3-6 wording.
  - Scope cuts: DevKit and the public networks only (no lead-produced devnet; old M5 devnet work
    removed, M5 is the public-network runbook); no reserved plan fields; no `join --check-seeds`; a
    minimal journal.
  - Q1–Q9 resolved as triaged.
- **r3** (2026-12-12; responds to the re-review of `5d9379861` by Fable and Codex, triaged by Fable):
  - D6 item 1: the 059-D8b anchor gate in full: the stable bootstrap with the genesis roster, whose
    datum's anchored height is no greater than the applying height, and the first stable, strictly
    higher advance carrying the genesis roster. The open vault keeps 065-D6's lane floor and enabled
    status on both credit paths. T5 adds the unfunded and disabled lane cases after every vault-wide
    fact.
  - D5: reference outpoints are optional executor settings; without them a node runs the forced-inbox
    guard, reconciliation and anchoring, and settlement starts once `gateway verify` or `gateway role`
    writes them; `AssetSettlementSettings.parse` accepts their absence (M3).
  - D5 step 7, §3, T9: `anchor` bootstraps only on a fresh, conclusive, orphan-free forced-inbox scan;
    T9 covers an unknown scan at start followed by a request found at bootstrap.
  - D8, I73: a node offers deposits (`depositsEnabled`, `deposits/build`) only when the vault is ready
    and its manifest has verified reference outpoints, a node-local rule; I73 reworded to match, says
    the reference scripts stay ungated because anyone can publish them, and moves to M3.
  - D9, I75, T7: once a transaction's TTL is past by the stability depth it is replaced by a rebuilt,
    persisted one.
  - T6 split: impossible placements at the validator boundary (M2); valid wrong-name mints on DevKit
    and `gateway verify` diagnostics (M3).
  - D10, D3, T11, D4: the harness keeps `derive` and `boot-*` on `GatewayDerivation` for the
    time-advanced exit-mode drills (`devkit-exit-mode-demo.sh`); the node-start check applies only when
    a gateway plan is sealed; §1.4 and T11 cite the drill script.
- **r4** (2026-12-12; responds to the check of `181a54fc3`: Codex found every earlier finding
  resolved, and Fable confirmed three text edits):
  - D5 steps 9–10, T10: `gateway verify` and `gateway role` restart the node, or tell the operator to,
    because the settlement executor builds its services once at startup; T10 step 3 checks the active
    roles in `status` before depositing.
  - D9, I75, T7: "expired" is defined by the block at stability depth (its slot at or past the TTL,
    the transaction absent from that chain); T7 adds a sparse-block case.
  - T6: M2 rejects a token name inconsistent with its actual carrier; on DevKit a self-consistent mint
    for another vault lands on L1 and is refused against the sealed deployment by the D6 gate and
    `gateway verify` (M3); the shard script cannot pin the vault hash, which derives from it.
- **r5** (2026-12-12; records what the M1 implementation, PR #208, settled, after its review round 1
  by Fable with Codex's findings triaged):
  - §16 A1: `anchor.mode` is a sealed input required to be `script`, not a derived key (D3's expansion
    list updated).
  - §16 A1, D2: the batch caps, the exit-delay bounds, the mint window and the open vault's lane
    status are fixed by the derivation version in M1; selectable values are a follow-up.
  - §16 A1: `join` recomputes `G_cfg` and keeps plans and derived keys out of node-local settings.
  - §8: M3 gains the executor pins written and compared at `join` and start, the prepare-record file
    name and T4 on a started node; M4 gains the refusal of hand-entered gateway values without a plan.
