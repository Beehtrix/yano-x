---
title: "Payments gateway runbook: public networks"
description: "A rehearsed deployment with its evidence recorded, the monitoring an operator keeps on it, and the recovery, membership, user-exit and mainnet procedures…"
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/deployment/payments-gateway-runbook.md"
---
- **Goal:** set up, check and run an `asset-payments` chain and its Cardano
  gateway on preview or preprod, with operators on separate machines, and know
  what must hold before any mainnet use.
- **Before you start:** run the DevKit walk-through in
  [run a payments chain](/deployment/payments-chain/) once; this page uses the same
  commands and does not repeat what they print. Each operator runs their node
  on their own server, as in [run your node on a server](/deployment/operators/).
- **Outcome:** a rehearsed deployment with its evidence recorded, the
  monitoring an operator keeps on it, and the recovery, membership, user-exit
  and mainnet procedures in one place.

Yano is pre-release. The payments ledger and its Cardano gateway are under
active development, and their scripts have not been audited: a deployment must
not hold material funds. Nothing on this page has been run on a public
network yet. Its commands, flags, files and messages are those of the current
release, which the DevKit walk-through exercises. The project's own preprod
rehearsal of this runbook is authorized by the Yano X maintainer, and
[the mainnet gates](#11-mainnet-gates) apply before any mainnet use.

## 1. What changes on a public network

| | DevKit | preview, preprod | mainnet |
|---|---|---|---|
| `new --network` | `devkit` | `preview`, `preprod` | `mainnet` |
| Funding | DevKit's faucet, automatic | each command prints an address and waits for the operator's funds | as preprod |
| L1 API for `gateway prepare` and `gateway deploy` | DevKit's, found for you | `--l1 <url>`, required | as preprod |
| L1 API for `gateway verify` | this node's own | this node's own | this node's own |
| L1 API for `gateway role` | DevKit's | this node's own, or `--l1 <url>` | as preprod |
| L1 stability depth | 2 blocks | 36 blocks (sealed by `seal`; `gateway prepare` always waits 36) | 36 blocks |
| Validity window of each gateway step | 150 slots | 7,200 slots (2 hours) | 7,200 slots |
| Paying steps | no prompt | the cost is shown and confirmed; `--yes` confirms in scripts | the operator types `mainnet`; `--yes` never confirms it |
| Exit by proof | after `exit-delay-ms`, on the wall clock | after `exit-delay-ms`, on the wall clock | not drilled |

At about 20 seconds per block, 36 blocks are about 12 minutes, so every L1
step on a public network takes that long to become stable. The gateway
commands give up after `--timeout` seconds (900 by default; `anchor` 600).
Pass `--timeout 3600` on a public network. Running a command again after a
timeout is always safe (section 6).

**The `--l1` endpoint.** `gateway prepare` runs before any node exists, so the
lead needs a Blockfrost-compatible API on the application's network. The
command sends no usable provider key, so a hosted Blockfrost project refuses
it: use an endpoint that accepts requests without one, for example a Yaci Store
or another Yano node that you run against preprod. The command reads the
endpoint's network magic first and refuses an endpoint on another network
before it reads, signs or pays anything. The L1 API is not trusted for the
deployment's correctness: every operator checks the result through their own
node at `gateway verify`. The lead's own payments rely on what it reports
(whether a transaction is on L1 and stable decides whether a step is
confirmed or replaced), so the lead runs it or trusts whoever does.

**This release deploys dedicated vaults only.** `gateway prepare` refuses a
plan with an open vault, and CIP-113 vaults and issuer controls are not part of
the plan. The vault set is fixed at genesis: adding a vault later needs a new
application.

## 2. Who holds what

| Role | Who | Holds, in their node directory | Pays for |
|---|---|---|---|
| Coordinator | runs `new` and `seal`; usually an operator | the draft and the sealed `.chain` file (public), in the directory where `new` ran (or its `--output`); `seal` writes the sealed file beside the draft | nothing |
| Lead (deployer) | the first operator in `--operators` | `secrets/gateway.key` (deployer wallet), `secrets/anchor.key` (anchor wallet), `gateway/<app>/<chain>.prepare.json`, `gateway/<app>/<chain>.journal.json` | the seed transaction, the gateway deployment, the anchor bootstrap and anchors |
| Operators | every member | `secrets/` (member key, API key), `gateway/<app>/<chain>.node.json` (written by `gateway verify` and `gateway role`) | nothing; every member co-signs anchors and `Settle` |
| Settlement owner | exactly one member | `secrets/settlement-fee.key` | `Settle` and `Accept` fees and collateral |
| Exit relayer | one or more members | `secrets/settlement-fee.key` | relayed `Exit` and proved `Accept` fees |
| Users | anyone with a CIP-30 wallet | their own keys | their own deposits, forced requests and exits |

No key is sealed, printed or sent; only public files travel: the draft, member
cards, the sealed file, the deploy record `<app>.<chain>.gateway.json` and the
manifest `<app>.<chain>.exit-manifest.json`. The prepare record and the deploy
journal hold signed transactions, never keys.

**Back up** each node directory as [run your node on a server](/deployment/operators/#what-to-back-up-and-monitor)
says, with these files in it, and the coordinator's draft and sealed file from
the directory where `new` ran (a joined node keeps its own copy of the sealed
file at `yano-node/apps/paydemo.chain`). The lead's member key matters for the
application's whole life: with the default fixed sequencing the lead is the
chain's fixed proposer, which cannot be removed, so losing that key means a
new application, even after the gateway is ready
([add-chain](/deployment/add-chain/#recover-from-a-lost-key)). The lead's
`secrets/anchor.key` matters until the anchor thread is confirmed (step 7);
after that, anchoring can move to a new anchor wallet, as when the anchor
leader moves (section 7); with deploy steps still pending, the lead runs
`anchor` again first, which creates a replacement anchor wallet on the lead. `secrets/gateway.key` matters until the deployment
is complete. Losing either before then means a new ceremony (section 6).

## 3. Pre-flight

Go through this list before the coordinator runs `new`. Record each answer;
the rehearsal evidence in section 5 refers to it.

**Every operator**

- [ ] The same extracted Yano X JVM release as the coordinator, Java 25,
      `curl` and `jq`. After `start`, the `Plugins:` line of `status` must
      match on every member.
- [ ] A server with a host name the other members reach, the node-to-node and
      HTTP ports open between members (default `13337` and `8080`), and
      systemd available: `join` writes the service unit, so the node is
      installed as a service after step 5
      ([run your node on a server](/deployment/operators/)).
- [ ] The system clock synchronized (NTP). Members check the validity
      interval of each transaction they co-sign against their own L1 tip:
      they refuse one whose validity start is more than 5 minutes ahead of it,
      or whose end is more than 15 minutes ahead of it.
- [ ] Room for the node to sync the public network: on preview, preprod or
      mainnet every node syncs Cardano itself after `start`, and `status`
      shows `syncing: about N hours behind` until `up to date`.
- [ ] Monitoring from section 9 ready to switch on, and someone on call.
- [ ] A backup location for the node directory.

**The lead**

- [ ] A `--l1` endpoint on the network that needs no API key (section 1).
- [ ] The budget in section 4, in a wallet the lead controls, ready to send
      to the addresses `gateway prepare` and `anchor` print, and approved by
      whoever pays for it.
- [ ] Time to run the steps 3, 7 and 8 of section 5 without long gaps: the
      gateway is not ready, and no deposit is offered, until `gateway deploy`
      has run after `anchor`.

**The coordinator and the operators together**

- [ ] The plan: the vault list (`lovelace:ADA:6`, plus each token as
      `<policy id>.<asset name hex>:<ticker>:<decimals>`), `exit-delay-ms`
      and the escape-hatch timeouts. Their defaults and bounds are in
      [the plan table](/deployment/payments-chain/#1-choose-the-plan). For a rehearsal,
      `exit-delay-ms=21600000` (the 6-hour minimum) lets the exit drill finish
      the same day.
- [ ] Who is the settlement owner (exactly one) and who relays exits.
- [ ] Where the sealed file and the manifest will be published for users, and
      who hosts an exit app with a pinned manifest (section 8). Publish
      nothing about the deployment beyond the operators until every node has
      started (step 6): a forced request minted before the nodes follow L1
      blocks the launch.
- [ ] No membership change is planned before the gateway is ready (section 7).
- [ ] A call for the fingerprint and gateway summary comparison (step 5).

## 4. Budget

Amounts are estimates from the release's own sizing, before fees; each
paying command prints what it still needs. For `N` dedicated vaults:

| Wallet | Asked for by | Amount | Where it goes |
|---|---|---|---|
| Deployer (`secrets/gateway.key`) | `gateway prepare` | the seed outputs, `20 + 45 × N` ADA, plus about `95 × N` ADA for the deployment, plus 20 ADA headroom for fees: 180 ADA for one vault, 320 ADA for two | 10 ADA of seed output 0 goes to the anchor wallet. Each vault's 16 shard outputs hold 2 ADA each and the exit-mode thread output 2 ADA, locked for the deployment's life. Each vault's reference script (about 69 ADA) and shard reference script (about 22 ADA) stay locked at an unspendable address for good. Each vault's floor top-up (`continuation-floor`, 2 ADA by default) becomes vault custody. The rest returns to the deployer as change |
| Anchor (`secrets/anchor.key`) | `anchor` | seed output 0 (10 ADA, from the seed transaction), plus a separate pure-ADA amount the lead sends when `anchor` prints the wallet address, before the bootstrap: 100 ADA, as DevKit's faucet sends | seed output 0 becomes the anchor thread output. The separate amount pays the bootstrap's fee and collateral and then each anchor's fee, about 0.35 ADA per anchor; without it the bootstrap refuses with `pinned-wallet-unfunded`. A chain anchors every 10 blocks by default, and an idle one every 60 minutes: about 8.4 ADA a day when idle, more when busy. Its balance is its spending limit |
| Fee wallet of the owner and of each relayer (`secrets/settlement-fee.key`) | `gateway role` | 50 ADA each | `Settle`, `Accept` and relayed `Exit` fees, collateral, and min-ADA supplements |

`gateway deploy` pays from the deployer's free funds and never selects a seed
output: seeds stay reserved for their own step. Before a mass exit, split each
relaying or accepting fee wallet into at least 16 outputs per vault: each
`Accept` or `Exit` holds up to three of its wallet's outputs until L1 passes
its validity window.

## 5. The ceremony on preprod, as a rehearsal

Three operators on separate machines: alice (the lead), bob and carol. Each
uses the default node directory `yano-node` and the default ports. Replace
`<l1-url>` with the lead's endpoint (section 1) and the host names with your
own. The **Check** column is what each step's operator records as evidence.

| # | Who | Command | Check |
|---|---|---|---|
| 1 | coordinator | `./yano.sh appchain new paydemo --network preprod --operators alice,bob,carol --chain pay=custom-plugin --answer pay.stateMachine=asset-payments --gateway pay.vaults=lovelace:ADA:6 --gateway pay.exit-delay-ms=21600000 --threshold majority` | `paydemo.draft.yaml` written, `3 operators, 2 signatures per block` |
| 2 | each operator | `./yano.sh appchain request paydemo.draft.yaml --name alice --host node-a.example.com` (bob and carol with their own name and host) | each `<name>.member` card sent to the coordinator; keys stay in `secrets/` |
| 3 | alice | `./yano.sh appchain gateway prepare paydemo.draft.yaml --l1 <l1-url> --timeout 3600` | the deployer and anchor wallet addresses; the cost confirmed; the funds sent; `seed-transaction: persisted`, `broadcast`, `confirmed`; `Seed transaction … is stable; wrote seed-tx into paydemo.draft.yaml`. alice sends the updated draft to the coordinator when she is not the coordinator |
| 4 | coordinator | `./yano.sh appchain seal paydemo.draft.yaml` (every card beside the draft) | the chain fingerprint and the `pay gateway:` summary: domain, seed transaction, thread policies, vault addresses, timeouts, derivation digest |
| 5 | each operator | `./yano.sh appchain join paydemo.chain --expect-fingerprint <fingerprint>` | on the call: the fingerprint, each key id, and the `pay gateway (derived here, compare with the others):` lines, which must read the same on every machine. alice's `join` also checks the sealed seed transaction against her prepare record. `join` writes the systemd unit and prints how to install it: install it now ([run your node on a server](/deployment/operators/)) |
| 6 | each operator | `./yano.sh appchain start --timeout 3600` | `✓ Node … is up`; then `status` shows `Cardano: preprod block …, up to date` before step 7 |
| 7 | alice | `./yano.sh appchain anchor paydemo --chain pay --timeout 3600`; when it prints the anchor wallet address, send that wallet 100 ADA (section 4) | the cost per anchor; the anchor wallet address; the funds sent; `✓ This node anchors pay (anchor thread confirmed)` |
| 8 | alice | `./yano.sh appchain gateway deploy paydemo --chain pay --l1 <l1-url> --timeout 3600` | what is still to pay, confirmed; for each step `persisted`, `broadcast`, `confirmed`; `✓ Deployed; wrote the deploy record ./paydemo.pay.gateway.json`; no warning that the record names no anchor bootstrap |
| 9 | each operator | `./yano.sh appchain gateway verify paydemo.pay.gateway.json --timeout 7200` | one `ok` line per check, then `✓ The bootstrap transactions match the sealed gateway`, `✓ Every vault is ready on this node's ledger`, `✓ Wrote the reference-script outpoints into this node's configuration` |
| 10 | carol; bob | `./yano.sh appchain gateway role owner paydemo --chain pay --timeout 3600`; `./yano.sh appchain gateway role relayer paydemo --chain pay --timeout 3600` | the fee wallet created, the amount to send, the funds sent; `✓ This node is the gateway's owner: …` and `✓ This node is an exit relayer: …` |
| 11 | each operator | `./yano.sh appchain stop`, then `./yano.sh appchain start --timeout 3600` | each node up again |
| 12 | anyone | `./yano.sh appchain status paydemo --wait live --timeout 600` | `members agree`; `gateway: ready`; all three members listed under manifests with one digest (a member without one shows as `bob=none`); `roles {alice=co-signs, bob=relayer, carol=owner}`; no problem lines |
| 13 | any operator | `./yano.sh appchain gateway manifest paydemo --chain pay --output manifest` | `✓ Wrote manifest/paydemo.pay.exit-manifest.json  digest …`, the digest `status` shows |

**Readiness takes time.** `gateway verify` waits for the ledger to commit, from
stable observations, the anchor bootstrap, the first anchor advance after it,
each vault's 16 shards and the exit-mode thread. At the default anchor cadence
that can take an hour or more on preprod. If `verify` stops with
`The gateway is not ready on this node yet (unmet: …); run gateway verify again later`
(exit code 3), its L1 checks have passed: run it again later.

**Rehearsal acceptance.** Record these; items 3, 5 and 6 run after step 13:

1. The transaction ids of the seed transaction, the anchor bootstrap and every
   deploy step (`paydemo.pay.gateway.json` names them), and the ADA each
   wallet actually spent against section 4.
2. Each member's `tipHeight` and `stateRoot` from its chain-status endpoint
   (section 9), the `status` lines (`members agree`, the gateway line), and
   each member's `payments/info` `gateway` section: `ready: true`, `unmet`
   empty, `depositsOffered: true`, the same `manifest.digest`.
3. A user, with the payments client pointed at one member and a CIP-30 wallet
   on preprod, registers, deposits ADA (`CREDITED`, then accepted into custody
   by carol's owner), transfers to a second account (`ACCEPTED`), and
   withdraws (`RESERVED`, `SETTLING`, `PAID` with the L1 payout in the
   wallet). See [Part B of the guide](/deployment/payments-chain/#part-b-users).
4. **Interrupted deploy step** (done during step 8): stop `gateway deploy`
   with Ctrl-C after a step prints `broadcast`, and run it again. The rerun
   prints `done` or `confirmed` for that step's transaction, and L1 holds one
   thread, one shard set per vault and one output per reference script.
5. **Restart:** stop and start every member. The gateway stays ready, members
   agree after catch-up, and a second deposit is credited. A withdrawal made
   right after the restart is settled once the owner's wait (section 6) is
   over.
6. **Exit by proof:** stop carol's node, make a withdrawal, and wait the
   6-hour exit delay. The claim becomes `EXIT_ELIGIBLE` and bob's relayer pays
   it by proof. For the user's own exit, make the withdrawal while bob runs,
   wait until an anchor covers its reserving block (anchors need two
   signatures, so alice alone cannot advance them), then stop bob before the
   delay ends; the user pays the claim with the exit app pinned to the
   manifest, its builder started with `--node` pointing at a member that
   stays up (alice's `http://<alice-host>:8080/api/v1/app-chain/`) and `--l1`
   pointing at an L1 indexer with full transaction history, such as a Yaci
   Store or a Blockfrost-compatible service. A node's own L1 API is not enough
   here: the builder rebuilds each shard's paid set from its L1 history and
   reports `BLOCKED` when the source cannot show a transaction's inputs.
   Start carol and bob again afterwards.

Do not drill exit mode on a rehearsal you want to keep: entering exit mode is
final for the deployment. The exit-mode triggers are drilled separately, on a
private network whose time can be advanced.

## 6. Interruptions, restarts and recovery

### Every step is safe to run again

Each step of `gateway prepare` and `gateway deploy` reads L1 first, persists
its signed transaction before broadcasting it, and on a rerun broadcasts the
same bytes until they are on L1.
A transaction counts as expired only when the block at the stability depth
below the tip has a slot at or past its validity window's end and the
transaction is not in the chain up to that block; only then is a replacement
built. A step whose transaction is on L1 is never paid again, and a one-shot
mint's replacement spends the same seed, so at most one of them lands. The
anchor bootstrap is the node's own step: the node submits it and then records
it, and it too spends a seed, so at most one bootstrap lands.

| Interrupted | Run again | What the rerun does |
|---|---|---|
| `gateway prepare` | the same command | reuses the seed transaction in the prepare record, or the draft's `seed-tx`, once L1 shows it fits the plan; otherwise rebroadcasts or replaces it |
| `seal`, `join` | the same command | offline; nothing on L1 |
| `anchor` | the same command | the node mints the pinned anchor thread from seed output 0 only, once: a rerun finds the thread already bootstrapped, or waits for the submitted bootstrap, and submits nothing twice |
| `gateway deploy` | the same command | skips the steps L1 shows done; rebroadcasts or replaces the one in flight; with every step done, `Every step of paydemo/pay's gateway is done on L1; nothing is paid`, and it writes the deploy record again |
| `gateway verify` | the same command | checks L1 again and writes the reference-script outpoints only once the vaults are ready |
| `gateway role` | the same command | reuses the fee wallet in `secrets/` and waits for its funds |

A step whose transaction failed its scripts on L1 (only its collateral is
taken) says so and builds a replacement on the next run.

### Lost files

| Lost | Effect | Remedy |
|---|---|---|
| The prepare record, before `seal` | none yet, if the draft already holds `seed-tx` | run `gateway prepare` again: it finds that seed transaction on L1. If the seed transaction was already broadcast but the draft has no `seed-tx` yet (an interrupted `prepare`), a rerun without the record pays for a second seed transaction; the first one's outputs stay in the lead's wallets. Restore the record from a backup first if you can |
| The prepare record, after `seal` | alice's `join` refuses: `this lead node has no prepare record` | with the sealed `seed-tx` still in the draft and the same `secrets/gateway.key` and `secrets/anchor.key`, run `gateway prepare paydemo.draft.yaml --l1 <l1-url>` again: it finds the seed transaction on L1, checks it against the plan and the wallets, and writes the record without paying; then `join` |
| The deploy journal | none while the deployment runs; a rerun of `gateway deploy` is where it matters | restore the journal from a backup. If you only need the deploy record to verify, take it from any operator instead of rerunning. Otherwise wait until any transaction the lost journal had broadcast has landed or expired (its validity window is 2 hours on a public network), then run `gateway deploy` again, with an `--l1` endpoint that serves address transaction history: it rebuilds the journal from L1. Running it sooner could pay a reference script or a floor top-up twice; and once the deployment is in use, a rerun without the journal can pay a vault's floor top-up again, because the vault has since spent the first one. If that rerun reports a seed output `spent by another transaction` on a deployment that is in use, do not start a new ceremony: the endpoint lacks the history, so run it again with one that has it |
| The deploy record `paydemo.pay.gateway.json` | operators cannot verify | take it from any operator; or, with the journal intact, run `gateway deploy` again (it pays nothing) and send the record again |
| A node's `gateway/<app>/<chain>.node.json` | none while the node runs; the node stops offering deposits and settling once a command that rewrites the node configuration has run and the node restarts | restore the file from a backup, then run `gateway verify` again (it rewrites the node configuration), and `gateway role` again if the backup predates it, and restart the node; without a backup, run `gateway verify` again, then `gateway role` again on the owner and relayers, and restart |
| A node's `data/` | the chain state, and the owner's or relayer's record of its last submission | restore from a backup, or recover the chain state as [recovery](/concepts/recovery/) describes. A restored record may predate the node's later submissions: after restoring `data/` from a backup, move the restored `data/settlement-pending-ttl.<chain>.*` file aside before starting an owner or relayer. With no record, the node makes its own 12-minute wait (below) |
| `secrets/settlement-fee.key` | the fee wallet's funds | run `gateway role` again: it creates and funds a new fee wallet; restart. The new wallet waits 12 minutes after its first start |
| A member key other than the lead's | that member | [recover from a lost key](/deployment/add-chain/#recover-from-a-lost-key), then section 7 |
| The lead's member key | the chain's fixed proposer: no new blocks | a new application (below); the runtime refuses to remove the fixed proposer, and moving the anchor leader does not change that. Users leave by the paths in section 8 |
| The sealed file or the manifest | nothing | any operator has the sealed file; `gateway manifest` writes the manifest again |

### What needs a new ceremony

A new ceremony is a new application: a new application name and a new chain
id, from a new draft that `new` writes, with no `seed-tx` in it. Never reseal
the old draft. `gateway prepare` under the old name and chain reuses the seed
transaction in the old prepare record, and on a node that has run the old
application `join` refuses a different sealed file under the same name, and a
chain id the node already runs. Fresh node directories avoid both. On the
existing node directories:

1. On the lead, stop the old chain's anchoring first:
   `./yano.sh appchain anchor <old app> --chain <old chain> --stop`, which
   restarts the lead's node. The lead has one anchor wallet
   (`secrets/anchor.key`), so it anchors one gateway chain at a time. Skip
   this step if `anchor` was never run for the old chain: the command needs
   the old application joined and its node running (`Start this node first`).
   A lead whose member key is lost starts from a fresh node directory instead,
   because `request` reuses the identity a node directory already has.
2. The coordinator runs `new` with the new name and chain id; each operator
   runs `request <new app>.draft.yaml` in their existing node directory, which
   keeps their member key and address.
3. Then section 5 from step 3: `gateway prepare` makes a new seed transaction
   and a new prepare record, `seal`, `join`, a restart of each node, and the
   rest.

Nothing is deleted. Before readiness the old deployment's vaults never become
ready, so users are never offered them. After readiness (the lead's member
key lost), users of the old deployment leave by the paths in section 8.

A new ceremony is needed for:

- A seed output spent by anything but its own step:
  `seed output … for the … was spent by another transaction, so the … can no longer be minted. The gateway needs a new ceremony`.
- Seed output 0 gone from the anchor wallet with no anchor thread on L1:
  `… so this gateway can never anchor. Nothing was paid; the gateway needs a new ceremony.`
- `gateway verify` refusing the current deployment:
  `The deployment does not match the sealed gateway. Do not use its vaults; …`.
  If a check says a transaction is not on L1, first confirm that this
  member's node shows `up to date` and run `gateway verify` again: a lagging
  L1 view is not a refusal. If it still says so, check with
  `gateway verify --l1 <an endpoint you trust>`. Then run `gateway deploy` again on the lead: with every step done it pays
  nothing and writes the deploy record again, with the anchor bootstrap in
  it. Verify that record. Only a refusal of the current record needs a new
  ceremony; an older record, for example one written before `anchor` had
  confirmed, can be refused while the deployment is sound.
- A forced request the ledger never recorded, found before the first anchor
  (the start refusal, or the anchor bootstrap's `forced-inbox-orphan`
  refusal). A request younger than the stability window may still be recorded:
  run `anchor` again before deciding.
- The lead's `secrets/gateway.key` or `secrets/anchor.key` lost before every
  seed output was spent by its step.
- The lead's member key lost, at any time: the lead is the chain's fixed
  proposer and cannot be removed or replaced
  ([add-chain](/deployment/add-chain/#recover-from-a-lost-key)).
- Another vault count after `gateway prepare`: `gateway prepare` refuses and
  asks for a new draft with a new chain id (and a new name too once any node
  has joined the old one); the earlier seed outputs stay in the lead's
  wallets.
  Before `seal`, any other plan change, such as `exit-delay-ms`, keeps the
  recorded seed transaction and needs no new one.

Once the gateway is ready, of the cases on this page only the loss of the
lead's member key needs a new ceremony.

### Restart behaviour

- **Every start re-derives the gateway.** A node rebuilds every derived
  setting from the sealed plan with its own release and refuses to start on
  any difference. An upgrade must therefore derive the same gateway; agree and
  rehearse it on preprod first ([upgrade Yano X on a node](/deployment/add-chain/#upgrade-yano-x-on-a-node)).
- **Before the first anchor**, a node that settles or anchors scans the forced
  inbox at start and refuses to start on an unrecorded request, or when its
  L1 view cannot decide yet (`Start the node again once it follows L1`).
- **The owner and the relayers wait after a restart.** Each records, in
  `data/`, the end of the validity window of its latest submission, and builds
  nothing until its L1 view is past it: at most one validity window, which is
  600 slots (10 minutes) on a public network. If the record is missing (its
  `data/` was lost, or its fee wallet is new on a chain that had one), it waits
  the longest window allowed plus 2 minutes (12 minutes), and until its L1 tip
  is 10 minutes past its start. A fee wallet that `gateway role` has just
  created has submitted nothing and does not wait. Meanwhile deposits stay
  `CREDITED` and withdrawals `SETTLING`; this is expected.
- **Reference scripts and roles** are read when the node starts. After
  `gateway verify` or `gateway role`, restart the node.

## 7. Members and roles

**Make no membership change before `status` shows `gateway: ready` on every
member.** A vault opens only after the first anchor advance after the
bootstrap that carries the sealed members and threshold; an advance carrying
another member set does not count.

After readiness, members change as on any chain
([grow and change your application](/deployment/add-chain/)), with these additions for a
gateway chain. Member changes on a gateway chain are not yet tested in this
release: run each one first on a deployment you can discard (a DevKit or
preprod copy of the application), and rely on it only after that.

| Change | Steps |
|---|---|
| Add a member | the new operator runs `request paydemo.chain`; each existing operator runs `approve <name>.member`; the new operator runs `join paydemo.chain` and `start`, waits for `up to date`, then `gateway verify paydemo.pay.gateway.json` (any operator sends the record) and restarts. `status` must show the new member with the same manifest digest |
| Remove a member | each other operator runs `approve --remove <name>` (on a node with more than one application, name it: `approve --remove <name> --app paydemo`). If the member led anchoring or held the owner role, move that role first (below). The lead (alice) cannot be removed: with fixed sequencing she is the chain's fixed proposer, and `approve --remove alice` is refused |
| Replace a member (lost key, new host) | for any member but the lead, remove it and add it under a new name, as in [recover from a lost key](/deployment/add-chain/#recover-from-a-lost-key). The lead's lost key means a new application (section 6) |
| Move the anchor leader | the current leader runs `anchor paydemo --chain pay --stop` (the application is named, as a node may run more than one); the new leader runs `anchor paydemo --chain pay`, which creates and asks you to fund its own anchor wallet. If the old leader is gone for good, the new one adds `--take-over`. Check before and after as the [anchor leader handover runbook](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/ANCHOR_LEADER_HANDOVER.md) lists; a slow leader is not a gone one. Moving the anchor leader away from alice does not make her removable: she stays the fixed proposer |
| Move the settlement owner | stop the current owner's node; wait until anything it submitted has landed or expired on L1: the old owner's `data/settlement-pending-ttl.pay.*` file holds the last slot of its latest submission's validity window, so wait until the L1 tip slot is past it (elapsed time alone is not the check); when that file cannot be read, wait 12 minutes instead. Make sure the new owner's node shows `up to date`; then, on the new owner, `gateway role owner paydemo --chain pay`, fund the fee wallet, restart. Exactly one member may run as owner: `status` reports `… all run as the gateway's owner; exactly one may` otherwise. This release has no command that takes the owner role back from a node: move it when the old owner leaves for good, and ask the maintainers before moving it between two members that both stay |
| Add a relayer | `gateway role relayer paydemo --chain pay` on that member, fund, restart |

## 8. Users: deposits, exits and the forced inbox

**What operators publish.** Once every member shows `gateway: ready` with one
manifest digest, publish the sealed `paydemo.chain` file and the manifest
together, before users are invited. Host an
[exit app](https://github.com/bloxbean/yano-x/blob/main/examples/exit-app/README.md)
(or name one users can reach) started with that manifest, and pin it: its
README explains how the site's `manifestPin` relates to the digest
`status` shows. Set `exitAppUrl` in the payments client's `payments-client.json`
so the client links users to it with the digest their own node serves.

**Before readiness** a node shows no address for a vault that is not ready
and offers no deposit to it. Visibility is per vault: one vault's address can
appear while another vault still waits. A vault's unmet gates (`NOT_ANCHORED`,
`NOT_BOOTSTRAPPED`, `THREAD_NOT_PLACED`) are listed in `payments/info`
(section 9). A deposit sent to a dedicated vault that is not ready (the
operators know the address from the sealed file) is recorded `UNCREDITED` with
the reason `DEPOSITS_PAUSED`, and a dedicated vault's uncredited record never
changes. The node's recovery guidance names a governed sweep for such a
deposit in normal mode, but this release has no command that carries one out,
so the deposit stays in the vault while the chain runs normally. It leaves
only through exit mode's refund of uncredited deposits (`REFUND_UNCREDITED`),
and only once the gateway is deployed. Users therefore deposit only through a
node that offers deposits, built as
[the payments guide](/deployment/payments-chain/#deposit-from-cardano) describes.

**A user's ways out.** The user signs each request in their own wallet; a
normal payout needs no second signature from them:

| Situation | What happens | Who acts |
|---|---|---|
| Normal withdrawal | `RESERVED`, then `SETTLING` while the claim is in a settlement batch (which does not by itself show that the owner has submitted `Settle`), then `PAID` once the ledger records the L1 payout | the owner builds and pays for `Settle`; a threshold of members co-signs |
| A claim not settled within `exit-delay-ms` | it becomes `EXIT_ELIGIBLE`, and anyone pays it by proof with an `Exit` | a relayer automatically, or the user in the exit app (`EXIT_CLAIM`) |
| The operators do not process a user | the user posts a forced withdrawal request to the inbox on L1 (the exit app's forced panel, `FORCED_WITHDRAW`); the ledger records it and pays it | the operators' nodes, automatically |
| A forced request not recorded by `forced-deadline-ms`, an anchor older than `heartbeat-timeout-ms`, or a pause longer than `max-pause-ms` | anyone may put the deployment into exit mode (`ENTER_EXIT_MODE` with `censored`, `stale` or `paused`); the last anchored root is frozen | anyone |
| Exit mode | each user withdraws their balance by proof against the frozen root (`BALANCE_EXIT`); an unpaid claim leaves by `EXIT_CLAIM`, an uncredited deposit by `REFUND_UNCREDITED`, and a deposit the frozen root does not hold by `REFUND_ABSENT` | users, and relayers for claims |

Exit mode is final for the deployment. Operators avoid it by keeping the
anchor fresh (an anchor, or an idle chain's heartbeat, within
`heartbeat-timeout-ms` of the last one), and by getting each forced request
recorded, and each pause resumed, in a block that an anchor covers before the
deadline (`forced-deadline-ms`, `max-pause-ms`): the triggers read the
anchored state, so a record or a resume not yet anchored does not count
(section 9). A user's forced request can be followed on any member at
`/api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay/payments/forced/<requestId>`.

## 9. Monitoring and verification checks

Base URLs below are a member's HTTP port, `http://<host>:8080`. Reads need no
API key ([which calls need the API key](/deployment/payments-chain/#13-check)).

| Check | Where | Healthy | Act when |
|---|---|---|---|
| Members agree | `./yano.sh appchain status paydemo` | `members online 3/3`, `members agree` (the members report the same genesis identity), the same `Plugins:` line | a member is offline or behind; fewer than the threshold online stops finality. Plain `status` prints the highest height reported and no state root: compare those with the next rows |
| Gateway | the `gateway:` line of `status` | `ready`; all three members listed under manifests with one digest; one `owner`; the relayers you set | `not ready on …`; a member missing from the manifests, or shown as `bob=none` (that node has not restarted since `verify`); two digests or two owners, which `status` also lists as problems |
| This node's gateway view | `GET /api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay/payments/info`, field `gateway` | `ready: true`, `unmet: {}`, `depositsOffered: true`, `manifest.digest` as above | `depositsNotOffered` gives the reason; `unmet` lists each vault's missing facts |
| Height and root | each member's `GET /api/v1/app-chain/chains/pay/status`, fields `tipHeight`, `stateRoot`, `stalled` | equal on every member at the same height, `stalled` false | they differ, or `stalled` is true |
| Anchor freshness | the same status, under `anchor`: `anchorUpdatedAtMs`, and `lastAnchoredHeight`, `stableAnchoredHeight` | `anchorUpdatedAtMs` refreshed at the chain's cadence. On an idle chain the anchored height stays the same and `rootAgeMs` keeps growing while the heartbeat still refreshes `anchorUpdatedAtMs`, so neither is the heartbeat check | now minus `anchorUpdatedAtMs` reaches a tenth of `heartbeat-timeout-ms`: alert; move the leader (section 7) long before it reaches the timeout |
| Co-signing | the same status, `anchor.lastCosignRefusalKind` | absent | present: that member refused an anchor; read its log |
| Forced inbox | each node's log | no `forced inbox … holds … request(s) the ledger never recorded` | page at once: past launch the node keeps running and alerts, and the request's deadline runs |
| Exit-mode triggers | an exit app builder's `GET /api/status`: `mode`, `anchor`, `exitModeTriggers` | `mode: NORMAL`, `anchor` present (a live anchor), and every trigger `satisfied: false` | any trigger nears `readyAtMs`. A builder with no live anchor, or without its proofs, also shows `satisfied: false`, so the check counts only with `mode: NORMAL` and `anchor` present. A missing result is unknown, not healthy: a `censored` entry with `recorded: null`, a `paused` entry without `status`, or an entry marked `unevaluated` (more than 50 pending requests). Investigate it |
| Forced requests and pauses | the same `exitModeTriggers`: each `censored` entry's `deadlineMs` and `recorded`; and any pause | each forced request recorded, and each pause resumed, in a block an anchor covers well before `forced-deadline-ms` or `max-pause-ms` runs out | a request or a resume not yet anchored as its deadline nears: get it anchored now |
| Wallets | the anchor wallet (`anchor.walletAddress` in the status) and each fee wallet (printed by `gateway role`) on any L1 explorer | the anchor wallet's pure ADA above 30 ADA (more than three days of idle anchors); each fee wallet's pure ADA above 25 ADA | below either: top the anchor wallet up to 100 ADA, a fee wallet up to 50 ADA |
| Clocks | NTP on every member | synchronized | drift; members then refuse honest `Settle` intervals |
| Node health | `yano-node/logs/yano.log`; the console output, which goes to `journalctl -u yano-appchain-<name>.service` under systemd and to `yano-node/logs/node.log` for a node started without it; disk, process | — | as for any node ([what to back up and monitor](/deployment/operators/#what-to-back-up-and-monitor)) |

**Re-verify after any change** to the deployment's L1 side or a node's
gateway files: `gateway verify` reads the immutable bootstrap transactions
again and refuses any difference, so it is cheap to repeat.

## 10. Troubleshooting

The [guide's table](/deployment/payments-chain/#troubleshooting) covers the ceremony
itself. On a public network you may also see:

| You see | What it means and what to do |
|---|---|
| `Name a Blockfrost-compatible L1 API for preprod with --l1 <url> …` | `gateway prepare` and `gateway deploy` need `--l1` off DevKit (section 1). |
| `The L1 API … serves network magic …, but the application runs on preprod …; nothing was read or signed` | The endpoint is on another network. Use one on the application's network. |
| `Cannot tell which network … serves: …` | The endpoint did not answer its genesis query, or needs an API key. Use an endpoint without one. |
| `The lead (alice) prepares the seed transaction, on its own node` | Only the first operator of the draft runs `gateway prepare` and `gateway deploy`, in their own node directory. |
| `gateway prepare deploys dedicated vaults; this plan has an open vault, …` | Remove the open vault from the plan; this release deploys dedicated vaults only. |
| `Not confirmed; nothing was paid` | The cost prompt was declined (on mainnet: anything but `mainnet` typed). Run again. |
| `The wallet … holds … ADA, not the … ADA needed; run the command again once it arrives` (exit code 3) | The funds have not arrived within `--timeout`. Send them and run again. |
| `…: transaction … has not reached the stability depth (36 blocks); run the command again` | Expected with a short `--timeout` on a public network. Run again; nothing is paid twice. |
| `…: transaction … is not on L1 yet (L1 refused it: …); run the command again, …` | L1 has not taken the transaction yet. Run again: the same bytes are sent until they land or expire. |
| `The record names no anchor bootstrap: run  yano.sh appchain anchor …  first` | `gateway deploy` ran before `anchor` had confirmed. Run `anchor`, then `gateway deploy` again (nothing is paid), or name the bootstrap with `--anchor-bootstrap <tx>`. |
| `Cannot verify through …; start this node first` | `gateway verify` reads L1 through this node by default. Start it and wait for `up to date`. |
| `This node has not verified the gateway's reference scripts (…); run  yano.sh appchain gateway verify …  first` | Run `gateway verify` on this node before `gateway role`. |
| `This node serves a different manifest (digest …) than its configuration gives (…); restart it …` | Restart the node, then run `gateway manifest` again. |
| `forced inbox … could not be checked (…)` at start or from `anchor` | The node's L1 view is not decided yet (still syncing, or stale). Wait for `up to date`; `anchor` waits and submits nothing meanwhile. |
| `… holds 1 request(s) the ledger never recorded …` from `anchor` (`forced-inbox-orphan`) | A request was minted before the chain followed L1. Run `anchor` again once; if it stays, start a new ceremony (section 6). |

## 11. Mainnet gates

**Before `gateway prepare` on mainnet** (step 3, which pays the seed transaction), every item holds:

1. The project's production and audit gates are met, and until they are the
   deployment holds no material funds:
   - independent review of every on-chain script (the vault, the shard
     validator and its thread policy, the exit-mode thread and its policy,
     the forced inbox, and the anchor script), of the members' co-sign
     checks for anchors and `Settle`, of the observers that credit deposits
     and confirm payouts, and of the proof verifier;
   - custody, leader handoff, deep-rollback and incident drills;
   - reconciliation running in production shape;
   - trust labels visible on every user surface.
2. The release candidate passes the project's full gateway test plan, from the
   derivation vectors to the release-QA run of the ceremony on DevKit.
3. A preprod rehearsal of the full ceremony (section 5), with three operators
   on separate machines, has passed its acceptance list, authorized by the
   Yano X maintainer.
4. The mainnet confirmation rule has been reviewed: on `mainnet`, `gateway
   prepare` and `gateway deploy` before paying, and `anchor` before the
   bootstrap, ask the operator to type `mainnet`; `--yes` never confirms it.
   `gateway role` pays only from the fee wallet it creates, once the operator
   has sent funds to the address it prints.
5. The pre-flight (section 3) is complete, and the budget (section 4) is
   approved.

**Before users are invited**, after the ceremony:

6. Every member shows `gateway: ready` with one manifest digest, and the
   manifest and the sealed file are published together, with a pinned exit
   app (section 8).
7. The owner's and each relayer's fee wallets are funded, after
   `gateway verify` (section 4), and each node restarted.
8. Monitoring (section 9) is live, with someone on call.
