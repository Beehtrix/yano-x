---
title: "Run a payments chain"
description: "A live payments chain whose members agree, a deployed gateway that every member checked on L1, and a user's deposit, transfer and paid withdrawal."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/deployment/payments-chain.md"
---
- **Goal:** set up an `asset-payments` app ledger and its Cardano gateway with
  other operators, check that every member agrees, and take a user through
  register, deposit, pay and withdraw.
- **Before you start:** read [set up an application](/deployment/configure/). This page
  uses the same ceremony (`new`, `request`, `seal`, `join`, `start`) and adds
  the gateway steps: `gateway prepare`, `anchor`, `gateway deploy`,
  `gateway verify`, `gateway role` and `gateway manifest`. Every operator needs
  the same extracted Yano X JVM release, Java 25, `curl` and `jq`. The
  walk-through runs on a [Yaci DevKit](https://devkit.yaci.xyz) devnet on this
  machine. For Part B you also need a source checkout of the same release (the
  payments client is not in the distribution), Node 22 and npm.
- **Outcome:** a live payments chain whose members agree, a deployed gateway
  that every member checked on L1, and a user's deposit, transfer and paid
  withdrawal.

Yano is pre-release. The payments ledger and its Cardano gateway are under
active development; read the [production guide](/deployment/production/)
before any real funds are involved.

## What you build

<!-- illustration: payments-topology -->
- **Three members**, a threshold of 2: every block needs two signatures.
- **Member A** (alice, the lead) proposes blocks, deploys the gateway and
  anchors the ledger's root on Cardano.
- **Member B** (bob) also relays exits: it pays claims that became eligible
  for an exit by proof.
- **Member C** (carol) also owns settlement: it builds the `Accept` and
  `Settle` transactions and collects the other members' signatures.
- **Cardano L1** holds the vault scripts with the users' deposits, the anchor
  thread and the forced-withdrawal inbox.
- **Users** sign every action in their own Cardano wallet, through the
  payments client. The **exit app** gets their funds out with no operator.
- **Independent stores** (optional) hold published state in the `published`
  data-availability mode.
<!-- /illustration -->

The chain and its gateway are set up together. The vault and exit scripts are
built with the chain's genesis identity, and the chain's settings name the
vault scripts, so nobody types a script hash or a vault address. The
coordinator writes a **gateway plan** (which vaults, which timeouts), the lead
pays a **seed transaction** on L1, and `seal` derives every script, address and
setting from the plan and that transaction. Each operator's `join` derives
them again on their own machine and refuses any difference.

## Part A: operators

<!-- illustration: payments-setup -->
1. **New.** The coordinator creates a draft with one `custom-plugin` chain that
   runs `asset-payments`, and a gateway plan: its vaults and timeouts.
2. **Request.** Each operator makes a key and a member card.
3. **Prepare.** The lead pays the seed transaction on L1; `gateway prepare`
   writes its id into the draft.
4. **Seal.** The coordinator seals. `seal` derives the gateway from the plan
   and the seed, and prints what it derived.
5. **Join.** Everyone compares the fingerprint, the key ids and the derived
   gateway, then joins. `join` derives the gateway again and refuses any
   difference.
6. **Start.** Each operator starts their node.
7. **Anchor.** The lead bootstraps the anchor thread on L1.
8. **Deploy.** The lead deploys the gateway: its threads, reference scripts
   and vault floors.
9. **Verify.** Every operator checks the deployment on L1 through their own
   node.
10. **Roles.** carol becomes the settlement owner and bob the exit relayer;
    every node restarts.
11. **Status.** `status` shows the gateway ready on every member, with one
    manifest digest.
<!-- /illustration -->

The commands below run alice, bob and carol on one machine, each with their
own node directory (`yano-node-alice`, `yano-node-bob`, `yano-node-carol`),
node ports 13960–13962 and HTTP ports 7660–7662. On separate machines each
operator uses their own host name, the default ports and the default node
directory, `yano-node`.

Start Yaci DevKit and its devnet node first (see the
[DevKit documentation](https://devkit.yaci.xyz)) and leave them running. On
`--network devkit` every command finds DevKit at `http://localhost:10000` and
pays test ADA from its faucet. On a public test
network the same commands take `--network preview` or `--network preprod`,
`gateway prepare` and `gateway deploy` take `--l1 <Blockfrost-compatible URL>`,
and each command prints the address to fund and waits for the funds. The
[payments gateway runbook](/deployment/payments-gateway-runbook/) covers a public
network end to end: pre-flight, budget, a preprod rehearsal, recovery,
membership changes, monitoring and the mainnet gates.

### 1. Choose the plan

The gateway plan is the only gateway input anyone writes. Give it at `new`
with `--gateway <chain>.<field>=<value>`:

| Plan field | Default | What it is |
|---|---|---|
| `vaults` | (required) | The fixed vault set, in order: `<asset>:<ticker>:<decimals>`, comma-separated. The asset is `lovelace`, or `<policy id>.<asset name hex>` for a token |
| `exit-delay-ms` | 86400000 (24 hours) | How long an unsettled withdrawal claim waits before anyone may pay it by proof. Between 6 hours and 30 days |
| `escape-hatch.heartbeat-timeout-ms` | 259200000 (72 hours) | How stale the anchor may get before anyone may put the gateway into exit mode |
| `escape-hatch.forced-deadline-ms` | 259200000 (72 hours) | How long the ledger has to record a forced withdrawal request |
| `escape-hatch.max-pause-ms` | 604800000 (7 days) | How long the ledger may stay paused |
| `shard-backend` | `julc` | The nullifier shard scripts' implementation |
| `continuation-floor` | 2000000 | The lovelace each vault keeps as its floor |

The chain's other settings, such as `data-availability.mode` (see
[state publication](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/STATE_PUBLICATION.md)) and node-local tuning, are given
with `--setting`, as on any chain.

**Nothing in the gateway's namespaces is typed by hand.** The domain, the
vaults' script hashes and addresses, the observers (`observers.deposits`,
`payouts`, `anchor`, `exitmode`, `forced`, `shardboot`) and the anchor pins are
derived. `seal` refuses a draft that sets one, and `start` refuses a sealed
chain that carries one without a plan.

### 2. The coordinator creates the draft

```bash
./yano.sh appchain new paydemo --network devkit --operators alice,bob,carol \
  --chain pay=custom-plugin --answer pay.stateMachine=asset-payments \
  --gateway pay.vaults=lovelace:ADA:6 \
  --gateway pay.exit-delay-ms=21600000 \
  --setting pay.anchor.every-blocks=1 --setting pay.anchor.max-interval-minutes=2 \
  --threshold majority --yes
```

`exit-delay-ms=21600000` is the 6-hour minimum, so that an exit can be tried
the same day on DevKit; leave it out for the 24-hour default. The two
`anchor.*` settings anchor every block, and a quiet chain every 2 minutes, so
that a withdrawal is paid within minutes on DevKit. A withdrawal is settled
only after its block is anchored, and a chain's defaults (every 10 blocks, or
60 minutes on a quiet chain) suit a public network. For a token
vault too, add it to `vaults`, for example
`lovelace:ADA:6,<policy id>.<asset name hex>:USDM:6`.

> **✓ You should see** `✓ Wrote ./paydemo.draft.yaml`, then `3 operators, 2
> signatures per block`.

### 3. Each operator makes a key and a member card

```bash
./yano.sh appchain request paydemo.draft.yaml --name alice --host 127.0.0.1 \
  --node-port 13960 --http-port 7660 --node-dir yano-node-alice --no-wait --yes
./yano.sh appchain request paydemo.draft.yaml --name bob --host 127.0.0.1 \
  --node-port 13961 --http-port 7661 --node-dir yano-node-bob --no-wait --yes
./yano.sh appchain request paydemo.draft.yaml --name carol --host 127.0.0.1 \
  --node-port 13962 --http-port 7662 --node-dir yano-node-carol --no-wait --yes
```

Each operator sends their `<name>.member` card to the coordinator. The private
key stays in the node directory's `secrets/`.

### 4. The lead prepares the seed transaction

The lead (alice, the first operator) pays the seed transaction. Its outputs
seed the gateway's one-shot scripts, so its id is part of the plan:

```bash
./yano.sh appchain gateway prepare paydemo.draft.yaml --node-dir yano-node-alice --yes
```

> **✓ You should see**
>
> ```text
> ✓ Created the gateway deployer wallet key in …/yano-node-alice/secrets/gateway.key
> ✓ Created the anchor wallet key in …/yano-node-alice/secrets/anchor.key
> Gateway deployer wallet: addr_test1vz0d595d…
> Anchor wallet:           addr_test1vp6csqx0…  (receives seed output 0, the anchor thread's seed)
> The seed transaction makes 3 seed outputs (65.0 ADA plus the fee); gateway deploy later pays about 95.0 ADA for the reference scripts and floor top-ups.
> ✓ Funded the deployer with 181 test ADA from DevKit's faucet
>   seed-transaction: persisted e3846c4d3ac80ba9d927a15eb9e56284c8e51e2628d2af6c69d1063fa3ea7f89
>   seed-transaction: broadcast e3846c4d3ac80ba9d927a15eb9e56284c8e51e2628d2af6c69d1063fa3ea7f89
>   seed-transaction: confirmed e3846c4d3ac80ba9d927a15eb9e56284c8e51e2628d2af6c69d1063fa3ea7f89
> ✓ Seed transaction e3846c4d3ac80ba9d927a15eb9e56284c8e51e2628d2af6c69d1063fa3ea7f89 is stable; wrote seed-tx into paydemo.draft.yaml
> ```
>
> Your addresses and ids differ. The deploy estimate is an upper bound:
> `gateway deploy` prints what is still to pay when it starts.

The deployer and anchor wallet keys never leave alice's node directory.

### 5. The coordinator seals

With every card beside the draft:

```bash
./yano.sh appchain seal paydemo.draft.yaml
```

> **✓ You should see** the application, its members, the chain fingerprint and
> the derived gateway (hashes shortened here; `seal` prints them in full):
>
> ```text
> ✓ Sealed …/paydemo.chain
> Application paydemo on devkit (Yano …, Yano X …)
>   3 members, 2 signatures per block, governed membership
>   alice        key 01f447901e3439b5  127.0.0.1:13960  (lead)
>   bob          key c390b8e6de4fe013  127.0.0.1:13961
>   carol        key 28e5cef37815316a  127.0.0.1:13962
>   chain pay            custom-plugin          genesis dd93679b2a99a705…
>   chain fingerprint d579-6d2c-ece9-3913-5f05-5659-73a0-d720
>   pay gateway:
>     gateway domain 4d2dffeb… on network magic 42, genesis 5b2dc73b…
>     seed transaction e3846c4d…7f89 with 3 seed outputs (0 anchor, 1 exit-mode thread, then the shards)
>     anchor thread policy e91a607f…, validator 7040dcec…
>     exit-mode thread policy c3768051…, validator 4f968624…, forced inbox dc16f6f1…
>     vault ADA (lovelace) addr_test1wp0uzjpj…, shard 5a89f3d1… from e3846c4d…7f89#2
>     timeouts: heartbeat 259200000 ms, forced deadline 259200000 ms, max pause 604800000 ms, exit delay 21600000 ms
>     derivation digest ec94e827…
> ```
>
> The derivation digest identifies the derivation itself (its version and
> script templates), not this deployment: every operator on the same release
> prints the same one.

`seal` checks the name of every setting against the configuration reference
and places it:

| Kind of setting | Example | Where `seal` and `join` put it |
|---|---|---|
| Gateway plan | `gateway.*` | Sealed in the genesis, with everything derived from it |
| Derived | `machines.asset-payments.domain.*`, `vaults.*`, `observers.*`, `anchor-profile.*` | Sealed in the genesis; never typed. Each node's executor pins go to `config/node.yaml` |
| Consensus | `block.interval-ms`, `l1.stability-depth`, `machines.asset-payments.data-availability.mode` | Sealed in the genesis; `join` writes it to `config/consensus.yaml` |
| Node-local | `block.min-interval-ms`, `block.proposer-max-messages`, `state.mpf-node-cache.max-bytes` | Each node's starting value, in `config/node.yaml` |
| Whole node | `execution.parallel.*` | Refused: each operator sets it in `config/local.yaml` |
| Connector or secret | `effects.executors.*`, any key or seed | Refused: an operator's own, in `config/local.yaml` or the environment |
| Unknown | a typo, or a removed setting | Refused: no node would read it. `seal` suggests the nearest setting when one is close |

A refusal names the chain and the setting. Fix the draft and seal again; the
operators' cards stay valid.

### 6. Compare, then join

On a call, the coordinator reads out the chain fingerprint and each operator
their key id; `join` prints the gateway it derives on each machine, which
must read the same. Then each operator joins, with the compared fingerprint:

```bash
for op in alice bob carol; do
  ./yano.sh appchain join paydemo.chain \
    --expect-fingerprint d579-6d2c-ece9-3913-5f05-5659-73a0-d720 \
    --node-dir yano-node-$op --yes
done
```

On separate machines each operator runs only their own `join`.

> **✓ You should see** `pay gateway (derived here, compare with the others):`
> with the same lines as `seal` printed, then
> `✓ Joined paydemo (d579-6d2c-…) in …/yano-node-alice`, and the same for bob
> and carol.

`join` writes the node's configuration:

| File | What it holds | Who changes it |
|---|---|---|
| `config/consensus.yaml` | The sealed settings, exactly | Nobody; `join` again |
| `config/node.yaml` | Ports, peers, storage paths, the L1 connection (DevKit's node), the executor pins, and the node-local settings from the draft | Nobody; `join` again |
| `config/local.yaml` | This operator's own settings. It wins over `node.yaml`; `start` refuses it if it changes a sealed setting | The operator |

### 7. Tune your own node (optional)

Tuning goes in `config/local.yaml`. Whole-node settings sit directly under
`yano.app-chain`; a chain's own sit under its item of `yano.app-chain.chains`
(the first chain is the first item). For example, parallel execution on this
node, and a larger node cache for the `pay` chain:

```yaml
yano:
  app-chain:
    execution:
      parallel:
        threads: 4
    chains:
      - state:
          mpf-node-cache:
            max-bytes: 536870912
```

Members may use different values; a change takes effect at the next `start`.
Every key, its default and when to change it are in the
[node-local tuning table](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#71-node-local-tuning).
For measured throughput and node sizes, see
[sizing and performance](/deployment/sizing/). Set the JVM heap explicitly, for example
`JAVA_OPTS=-Xmx2g`; `start` sets none.

### 8. Start

```bash
for op in alice bob carol; do
  ./yano.sh appchain start --node-dir yano-node-$op --timeout 3600
done
```

> **✓ You should see** `✓ Node alice is up at http://127.0.0.1:7660`, and the
> same for bob and carol.

Each node follows DevKit's chain from its start. On a DevKit that has run for
a while, the first sync of its history takes minutes; the next steps wait for
it.

### 9. The lead anchors

```bash
./yano.sh appchain anchor paydemo --chain pay --node-dir yano-node-alice --yes
```

Run it once every member's `start` has printed `✓ Node … is up`: the members
co-sign the anchor, and `anchor` refuses while a member cannot be reached.

`anchor` funds alice's anchor wallet from DevKit's faucet, restarts her node
with anchoring on, and bootstraps the anchor thread on L1. While alice's node
is still catching up with DevKit, the bootstrap waits and pays nothing; run
`anchor` again if its timeout runs out first.

> **✓ You should see** the anchoring cost and the restart, then
>
> ```text
> Anchor wallet: addr_test1vp6csqx0…
> ✓ Funded it with 100 test ADA from DevKit's faucet
> ✓ This node anchors pay (anchor thread confirmed)
> ```

### 10. The lead deploys the gateway

```bash
./yano.sh appchain gateway deploy paydemo --chain pay --node-dir yano-node-alice --yes
```

`gateway deploy` submits, in a fixed order, the exit-mode thread, each vault's
nullifier shards, the vault and shard reference scripts, and each vault's floor
top-up, and waits for each to be stable. It keeps a journal, so running it
again after an interruption resumes and pays for nothing twice.

> **✓ You should see** what is still to pay, three lines per step (persisted,
> broadcast, confirmed), for example
> `  shards-0: confirmed a51e9158…`, then
> `✓ Deployed; wrote the deploy record ./paydemo.pay.gateway.json`.

Send `paydemo.pay.gateway.json` to every operator.

### 11. Every operator verifies

Each operator checks the deployment on L1 through their own node, once the
node has caught up with DevKit (`status` shows `Cardano: devkit block …, up to
date`). A node still syncing has not seen the bootstrap transactions yet, and
`verify` reports them as not on L1:

```bash
for op in alice bob carol; do
  ./yano.sh appchain gateway verify paydemo.pay.gateway.json --node-dir yano-node-$op --timeout 3600
done
```

> **✓ You should see**, for each operator, one `ok` line per check, for
> example `ok vault 0 floor top-up e00e5c7f… pays the continuation floor with the
> top-up datum`, then
>
> ```text
> ✓ The bootstrap transactions match the sealed gateway
> ✓ Every vault is ready on this node's ledger
> ✓ Wrote the reference-script outpoints into this node's configuration
> ```

`verify` reads every bootstrap transaction from L1 and compares it with what
this operator's own `join` derived. A vault is ready once the ledger has seen
its shards and floor on L1 and an anchor has advanced after the bootstrap;
until then the node offers no deposit to it.

### 12. Roles, then restart

carol becomes the settlement owner and bob the exit relayer. Each command
creates a settlement fee wallet key in the node's `secrets/` and funds it from
DevKit's faucet:

```bash
./yano.sh appchain gateway role owner paydemo --chain pay --node-dir yano-node-carol
./yano.sh appchain gateway role relayer paydemo --chain pay --node-dir yano-node-bob
```

> **✓ You should see** `✓ This node is the gateway's owner: it builds and
> submits Settle and Accept, …; every member still co-signs` on carol's, and
> `✓ This node is an exit relayer: it relays eligible exits, …` on bob's.

The settlement executor reads the reference scripts and its role when the node
starts, so restart every node.

After a restart the owner and the relayer build nothing until every
transaction they submitted before it has landed or expired. Each records the
expiry slot of its latest submission in its node's `data/` and waits until
DevKit is past it, at most one validity window (about 5 minutes on DevKit). A
fee wallet `gateway role` has just created has submitted nothing, so the
restart in this step has nothing to wait for. A node whose record is missing,
for example after its `data/` was lost, waits the longest window allowed plus
2 minutes (12 minutes).

```bash
for op in alice bob carol; do
  ./yano.sh appchain stop --node-dir yano-node-$op
  ./yano.sh appchain start --node-dir yano-node-$op --timeout 3600
done
```

### 13. Check

```bash
./yano.sh appchain status paydemo --node-dir yano-node-alice --wait live --timeout 600
```

> **✓ You should see**
>
> ```text
>   Draft ─ Members ─ Sealed ─ Starting ─ [Live]
>   members online 3/3
>   chain pay            height 13     members agree  members 3, 2 signatures  anchoring: led by alice, last anchored height 12
>         gateway: ready  manifest {alice=4abdfec1…8031, bob=4abdfec1…8031, carol=4abdfec1…8031}  roles {alice=co-signs, bob=relayer, carol=owner}
>   Cardano: devkit block 316425, up to date
> ```
>
> `status` prints the digests in full.

Every member must show the same manifest digest. Check that every member has
the same height and state root, through each member's own node:

```bash
for port in 7660 7661 7662; do
  curl -fsS "http://127.0.0.1:$port/api/v1/app-chain/chains/pay/status" \
    | jq -c '{tipHeight, stateRoot}'
done
```

The payments domain API shows the gateway as this node sees it:

```bash
curl -fsS http://127.0.0.1:7660/api/v1/plugins/org.yanoproject.x.asset-payments/chains/pay/payments/info | jq .gateway
```

> **✓ You should see** `"ready": true`, `"unmet": {}`, `"depositsOffered": true`,
> `"roles"` (this node's own roles: alice has none) and
> `"manifest": {"digest": "<the same digest>", "path": "payments/deployment"}`.

**Which calls need the API key.** A node set up with `join` has an API key
(`<node-dir>/secrets/api.key`) but leaves broad API authentication off. Reads,
such as the chain status and the payments domain API, and message submissions
are then public. Privileged operations, such as the admin API (pause, resume,
force-anchor, members) and the effect operations, need the node's full key in
`X-API-Key`. Read it without printing it:
`API_KEY=$(cat yano-node-alice/secrets/api.key)`.

### 14. Publish the manifest

The deployment manifest (`yano-x-exit-manifest/v1`) is what the exit app needs
to build a user's exit: the vault, shard, exit-mode and inbox addresses, the
anchor and the timeouts. It holds no key. Every node serves it at
`payments/deployment`; write it to a file with:

```bash
./yano.sh appchain gateway manifest paydemo --chain pay --node-dir yano-node-alice --output manifest
```

> **✓ You should see** `✓ Wrote manifest/paydemo.pay.exit-manifest.json  digest 4abdfec1…8031`,
> the digest `status` showed.

Publish the file where users can find it, for example next to a hosted exit
app. Anyone can check it: its sha256 is the digest every member's `status`
and `payments/info` show.

## Part B: users

Users never run a node. They use a Cardano wallet that supports CIP-30 and the
[payments reference client](https://github.com/bloxbean/yano-x/blob/main/examples/payments-client/README.md),
a web app that talks to one member's node. Run it from a source checkout of
the same release (Node 22 and npm) against a member's HTTP port:

```bash
cd examples/payments-client
npm ci --legacy-peer-deps
PAYMENTS_NODE_URL=http://127.0.0.1:7660 npm run dev   # http://localhost:5174
```

The dev server exits if port 5174 is already in use; choose another with
`PAYMENTS_CLIENT_PORT`, for example `PAYMENTS_CLIENT_PORT=5175`.

Open `http://localhost:5174/?devkit=http://localhost:10000/wallet-sdk.js` to
use DevKit's browser wallet. The wallet must be on the chain's Cardano
network: the client refuses a wallet whose network id differs from the
chain's.

<!-- illustration: payments-deposit -->
1. **Register.** Connect the wallet and register. The wallet signs a register
   intent; there is no L1 transaction and no fee. The account id comes from
   the wallet's key.
2. **Build.** For a deposit, the client fetches the vault address and datum
   and an unsigned transaction built from the wallet's own UTxOs, and checks
   that transaction itself before anything is signed.
3. **Sign and submit.** The wallet signs and submits the deposit to Cardano.
4. **Observe.** Once the L1 block is stable, the deposit observation goes into
   an app block, and every member checks it against its own L1 view.
5. **Credited.** The deposit's record reads `CREDITED` and the balance is
   available, with a proof.
6. **Transfer.** To pay another account, the wallet signs a transfer intent.
   Once final, the receipt reads `ACCEPTED`, or `REJECTED` with a reason.
<!-- /illustration -->

### Register an account

Connect the wallet and choose **Register**. The wallet shows a `signData`
payload; the client's review sheet shows what it means. The account id, such
as `acct_test1…`, is fixed at registration and is not an L1 address. Anyone
can pay it by the account id or by any address of the same key.

Once registered, the **Ledger** tab's **Gateway** block shows whether the
gateway is ready, whether this node offers deposits, and the manifest digest,
which must be the one `status` showed.

### Deposit from Cardano

Choose **Deposit**, the asset and the amount. The client reads
`deposit-instructions` and `deposits/build` from the domain API, decodes the
transaction, and refuses it unless it pays exactly the vault it read at
startup, with the datum it computed and change back to the wallet. The wallet
signs (`signTx`) and submits it. The **Activity** card follows the deposit to
`CREDITED`, a few seconds after its L1 block is stable. carol's owner then
moves it into the vault's custody with a co-signed `Accept`.

If the node does not offer deposits yet, the deposit sheet says why: a vault
that is not ready names what it waits for, and a node that does not offer
deposits gives its reason.

### Transfer

Choose **Send**, give the recipient's account id or address and the amount,
check the review and sign. The receipt is `ACCEPTED` once the block is final.
A **session key** lets the browser pay small amounts within limits you set,
without a wallet prompt; it can never withdraw.

### Withdraw

<!-- illustration: payments-withdrawal -->
1. **Request.** The wallet signs a withdraw intent for an amount and a Cardano
   address.
2. **Reserve.** The ledger reserves the amount and records a claim,
   `RESERVED`, which joins a settlement batch (`SETTLING`).
3. **Settle.** Once the reserving block is anchored, the settlement owner
   builds a `Settle` transaction; every member checks it before it co-signs.
4. **Paid.** The payout observer sees the payout on L1, and the claim becomes
   `PAID` with the L1 transaction id.
<!-- /illustration -->

Choose **Withdraw**, the amount and the destination address. The tracker shows
`RESERVED`, `SETTLING` and `PAID`, with a link to the L1 payout. On DevKit a
withdrawal is paid within a minute of being signed (after a restart, once the
owner's wait in section 12 is over). A token withdrawal
too small to pay its own minimum ADA is refused before signing, and an
existing one is shown as **Payable by exit**.

### Exit without the operators

A user never depends on the operators to get funds out:

- **A claim that is not settled** stays `RESERVED` in the anchored state. After
  the exit delay (`exit-delay-ms`, 6 hours in this walk-through), anyone can
  pay it by proof with an `Exit` transaction, which the vault script checks on
  chain. bob's exit relayer does this automatically.
- **If the operators stop**, a user posts a forced withdrawal request to the
  inbox on L1. If the ledger does not record it by its deadline, or the anchor
  goes stale past its heartbeat timeout, or the ledger stays paused too long,
  anyone can put the deployment into **exit mode** on L1. The last anchored
  root is frozen, and each user withdraws their balance by proof against it,
  signing with their own key.

The [exit app](https://github.com/bloxbean/yano-x/blob/main/examples/exit-app/README.md)
builds these transactions from L1 and from proofs: proofs the payments client
saved in the browser (on by default), proofs served by any node that still
runs, or, in the `published` mode, proofs rebuilt from the
[published state](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/STATE_PUBLICATION.md). It holds no key; the user's wallet
signs. Its builder starts with the manifest file from step 14. Its `--l1` is
an L1 indexer with the full transaction history, here DevKit's Yaci Store; a
node's `/api/v1/` is not enough, because it does not show the inputs of the
vault's transactions, which the builder reads to rebuild each shard's paid
set. The indexer must also answer its tip faster than the network makes
blocks: on DevKit's one-second blocks, a store slow to answer (as on a
long-running DevKit) keeps the builder's address listings from settling, and
`discover` answers `L1_UNAVAILABLE`. If `discover` keeps answering
`L1_UNAVAILABLE`, the store answers its tip more slowly than DevKit makes
blocks, and this step does not complete on that DevKit in this release.
Public networks (about 20 s a block) are not affected:

```bash
java -jar yano-x-exit-app-builder-<version>-all.jar \
  --manifest manifest/paydemo.pay.exit-manifest.json \
  --l1 http://localhost:8080/api/v1/ --node http://127.0.0.1:7660/api/v1/app-chain/
```

A deployment that hosts an exit app names it as `exitAppUrl` in the payments
client's `payments-client.json`. The client then links to it with
`?manifestPin=<digest>`, the digest the user's node serves, and the exit app
refuses a builder that serves a different manifest. The exit app's own
`manifestPin`, set by whoever hosts it, is checked first; a link can only add
a refusal.

## Troubleshooting

| You see | What it means and what to do |
|---|---|
| `Chain pay: setting … is not a setting of this distribution` from `seal` | A typo or a removed setting. Fix it in the draft (`seal` suggests the nearest setting when one is close) and seal again. |
| `… derived from a gateway plan and cannot be set by hand` from `seal`, or `Not started: … without a gateway plan` from `start` | A setting in the gateway's derived namespaces was typed by hand. Remove it, give the plan with `--gateway`, and run the ceremony. |
| `Not joined: …` naming a derived setting or the seed transaction | This operator's distribution derives a different gateway from the sealed file. Install the release the coordinator sealed with and join again; never edit the sealed file. |
| `anchor` waits, naming a stale L1 view | The node is still catching up with DevKit. It submits nothing until its view is fresh; run `anchor` again if its timeout runs out. |
| `… cannot be reached and may be leading anchoring for pay` from `anchor` | A member is stopped. Start every member, then run `anchor` again. Use `--take-over` only for a member that is gone for good. |
| `gateway verify` prints `FAILED  seed transaction … is not on L1` | This node is still syncing DevKit's history and has not seen the bootstrap transactions. Wait until `status` shows `up to date`, then run `verify` again. |
| `gateway verify` reports a vault not ready | The ledger has not yet seen the vault's shards and floor, or no anchor has advanced since the bootstrap. Wait and run `verify` again. |
| `status` shows different manifest digests, or `manifest none` | A node has not restarted since `gateway verify`. Restart it. |
| `config/local.yaml changes sealed consensus settings: …` from `start` | Your local file sets a sealed setting. Remove it. |
| Members show different heights or roots | Compare `status` on every member. A member with different plugins or settings cannot agree; install the sealed release and `join` again. |
| A deposit stays uncredited | The L1 block is not stable yet, the account was not registered, or the deposit did not pay a configured vault with the exact datum. The deposit's record (`vaults/{vaultId}/deposits/{txId}/{index}`) says which. |
| A withdrawal stays `RESERVED` | Its reserving block is not anchored yet, or the owner (carol) is stopped. After the exit delay it can be paid by proof. |
| A deposit stays `CREDITED`, or a withdrawal `SETTLING`, just after a restart | The owner waits out what it submitted before the restart (section 12): at most one validity window, or 12 minutes if its record in `data/` was lost. Wait. |

**Next:** the [payments gateway runbook](/deployment/payments-gateway-runbook/) for
preview, preprod and mainnet, [sizing and performance](/deployment/sizing/), the
[production guide](/deployment/production/), and
[asset controls](https://github.com/bloxbean/yano-x/blob/main/docs/appchain/ASSET_CONTROLS.md) for issuer-controlled tokens.
