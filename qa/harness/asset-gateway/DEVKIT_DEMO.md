# The asset gateway on Yaci DevKit

`devkit-demo.sh` stands up the full ADR-059 asset gateway on a running [Yaci DevKit](https://devkit.yaci.xyz)
devnet. The payments reference client (`examples/payments-client`) can then show the whole lifecycle with DevKit's
browser wallet: a deposit lands in the real vault and is credited, and a withdrawal goes RESERVED → SETTLING → PAID
with a real L1 payout transaction. It is for QA and demos only. Every key is a fixed, public devnet key.

## Topology

The topology is the M4 drill cluster (`m4-lib.sh`), with DevKit's cardano-node as L1 instead of a Yano devnet:

| Node | HTTP | N2N | Role |
|---|---|---|---|
| A | 7480 | 13750 | app-chain proposer and anchor leader (script anchoring v2); the client's node |
| B | 7481 | 13751 | member and non-owner exit relayer |
| C | 7482 | 13752 | member and settlement owner: it builds, co-signs and submits `Accept` and `Settle` |

- The members' threshold is 2 of 3, as in the M4 drills.
- All three members are L1 clients of DevKit (`localhost:3001`, magic 42). They use DevKit's four genesis files,
  copied from the container `node1-yaci-cli-1`.
- The anchor profile's slot zero is pinned to DevKit's `systemStart`, with 1-second slots, and so is the executor's
  slot clock.
- The anchor and payout validity windows are 120 slots (2 minutes), well inside the L1 time horizon.
- The demo anchors every app block (`ANCHOR_EVERY=1`). Deposits are accepted, and withdrawals settled, only at an
  anchored height.

The deployment includes:

- an ADA vault and a token vault, both on the julc shard backend;
- their reference scripts;
- the 2 × 16 nullifier-shard threads and the exit-mode thread;
- a 2 ADA floor top-up per vault.

The hub wallet is funded from DevKit's faucet (`/local-cluster/api/addresses/topup`). Up to 100 test tokens
(`USDM`, the drill's 32-byte asset name) go to DevKit wallet accounts 0 and 1, so the token vault can be tried too.
No account is registered: users register from the browser.

## Run it

Build the distribution and unpack it, then start the demo. No `-PuseMavenLocal` is needed, because the pinned Yano
snapshot resolves from the BloxBean snapshot repository.

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/gw-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/gw-dist
export DIST=$(ls -d /tmp/gw-dist/yano-x-jvm-*) RUN=/tmp/gw-demo
qa/harness/asset-gateway/devkit-demo.sh start
```

The first `start` takes about 4 minutes:

- it builds the `GatewayDevnet` tool into `$RUN/tool`;
- the three nodes sync DevKit's chain for the first time (about 90k blocks, about 1.5 minutes);
- it funds, derives, publishes and bootstraps the gateway;
- it restarts the nodes with the payments chain.

It prints the URLs at the end. The deployment, with every transaction hash, is recorded in
`$RUN/gw/deploy.properties`. The node logs are `$RUN/node-{a,b,c}.log`.

Commands:

```bash
qa/harness/asset-gateway/devkit-demo.sh status   # L1 tip, app height and anchor per node; the withdrawal claims
qa/harness/asset-gateway/devkit-demo.sh stop     # stops the nodes; the deployment stays in RUN
qa/harness/asset-gateway/devkit-demo.sh start    # restarts the same deployment (catches up with DevKit in seconds)
qa/harness/asset-gateway/devkit-demo.sh urls
qa/harness/asset-gateway/devkit-demo.sh reset    # stops the nodes and deletes RUN; vault funds stay on DevKit
```

After a restart, the owner builds nothing until its L1 tip is past the TTL of its last submitted transaction, which
takes at most 2 minutes. A fresh deployment after `reset` can reuse the same DevKit. The script raises the anchor
seed above any change an earlier deployment left in the anchor wallet.

## The client

```bash
cd examples/payments-client
PAYMENTS_NODE_URL=http://localhost:7480 PAYMENTS_CLIENT_PORT=5185 npm run dev -- --strictPort
```

Open `http://localhost:5185/?devkit=http://localhost:10000/wallet-sdk.js`, connect the DevKit wallet, register,
deposit, and then withdraw.

## Timings on DevKit

These times come from the drill below:

- **Deposit:** the deposit is CREDITED a few seconds after its L1 block (L1 stability depth 4, at 1 block per
  second).
- **Withdrawal:** the withdrawal shows SETTLING within about 3 seconds. It is PAID 30 to 50 seconds after it is
  signed. In that time:
  1. the reservation block is anchored;
  2. the owner waits for the anchor, then builds and co-signs the `Settle` and submits it;
  3. the payout observer commits the confirmation.
- **The first withdrawal after a deposit:** that deposit must first be accepted into vault custody (an `Accept` at an
  anchored height), and the next `Accept` pass runs within 15 seconds.
- **On an idle chain** the anchor heartbeat is `ANCHOR_MAX_MIN` plus the validity window, 4 minutes in all.
- **With `ANCHOR_EVERY=4`** (the M4 setting), a withdrawal on a quiet chain waits for that heartbeat and took
  112 seconds.

## The browser drill

`devkit-demo-e2e/` holds a Playwright spec that drives the reference client with the DevKit wallet:

1. register;
2. deposit 25 ADA and wait for CREDITED;
3. withdraw 5 ADA and follow the new claim to PAID;
4. print the deposit and payout transaction ids.

It reuses the client's installed `node_modules` and needs a client dev server running at `PAYMENTS_CLIENT_URL`:

```bash
cd qa/harness/asset-gateway/devkit-demo-e2e
ln -sfn ../../../../examples/payments-client/node_modules node_modules
PAYMENTS_CLIENT_URL=http://localhost:5185 ./node_modules/.bin/playwright test --config playwright.config.ts
```

It uses DevKit wallet account 0 (set `DEVKIT_ACCOUNT` to choose another) and makes that account the active one.

## API-level checks

The M4 tool reads and drives the same deployment:

```bash
GW_DIR=$RUN/gw GW_L1=http://localhost:7480/api/v1/ GW_APP=http://localhost:7480/api/v1/app-chain/ $RUN/tool/gw claims
```

It also offers `balance`, `deposit-record` and the other commands in `gw help`. Its drill wallets (`user1`..`user12`)
are funded on DevKit too.
