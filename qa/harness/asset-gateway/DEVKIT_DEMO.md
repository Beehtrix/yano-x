# The asset gateway on Yaci DevKit

`devkit-demo.sh` stands up the full ADR-059 asset gateway on a running [Yaci DevKit](https://devkit.yaci.xyz)
devnet. The payments reference client (`examples/payments-client`) can then show the whole lifecycle with DevKit's
browser wallet: a deposit lands in the real vault and is credited, and a withdrawal goes RESERVED → SETTLING → PAID
with a real L1 payout transaction. It is for QA and demos only. Every key is a fixed, public devnet key.

## Topology

`devkit-demo.sh` sets the chain up with the standard commands only (ADR-072 D10), as
[Run a payments chain](../../../docs/appchain/deployment/payments-chain.md) describes, with three operators on one
machine:

| Node | HTTP | N2N | Role |
|---|---|---|---|
| alice | 7480 | 13750 | the lead: `gateway prepare`, `anchor`, `gateway deploy`; the client's node |
| bob | 7481 | 13751 | member and exit relayer (`gateway role relayer`) |
| carol | 7482 | 13752 | member and settlement owner (`gateway role owner`): it builds `Accept` and `Settle` |

- The threshold is 2 of 3 (`--threshold majority`).
- The plan has an ADA vault and a vault for the drill token (`USDM`, the drill's 32-byte asset name, minted by the
  harness issuer). `gateway deploy` creates the vaults, their reference scripts, the nullifier shards and the
  exit-mode thread.
- The exit delay is the 6-hour minimum (`EXIT_DELAY_MS`), so an unsettled claim can be exited the same day.
- The demo anchors every app block, and a quiet chain every 2 minutes (`ANCHOR_EVERY`, `ANCHOR_MAX_MIN`). Deposits
  are accepted, and withdrawals settled, only at an anchored height.

The operators' fees come from DevKit's faucet (`gateway prepare`, `anchor`, `gateway role`). Up to 100 test tokens
go to DevKit wallet accounts 0 and 1 (`TOKEN_TO`), so the token vault can be tried too. No account is registered:
users register from the browser.

## Run it

Build the distribution and unpack it, then start the demo:

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/gw-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/gw-dist
export DIST=$(ls -d /tmp/gw-dist/yano-x-jvm-*) RUN=/tmp/gw-demo
qa/harness/asset-gateway/devkit-demo.sh start
```

The first `start` runs the ceremony and took about 12 minutes on a long-running DevKit:

1. `new --network devkit --gateway`, `request` ×3, `gateway prepare`, `seal`, `join --expect-fingerprint` ×3;
2. `start` ×3 (the nodes' first sync of DevKit's chain is most of the time);
3. `anchor`, `gateway deploy`, `gateway verify` ×3;
4. `gateway role owner` and `relayer`, a restart, `status --wait live`;
5. `gateway manifest` into `$RUN/manifest/`, which `GatewayDevnet import-manifest` records in `$RUN/gw` for the
   API-level drills.

It prints the URLs at the end. The ceremony's files are in `$RUN` (the draft, `paydemo.chain`, the deploy record),
each operator's node directory is `$RUN/{alice,bob,carol}`, and the node logs are in their `logs/`.

Commands:

```bash
qa/harness/asset-gateway/devkit-demo.sh status   # yano-appchain status on each member
qa/harness/asset-gateway/devkit-demo.sh stop     # stops the nodes; the chain stays in RUN
qa/harness/asset-gateway/devkit-demo.sh start    # restarts the same chain (catches up with DevKit in seconds)
qa/harness/asset-gateway/devkit-demo.sh urls
qa/harness/asset-gateway/devkit-demo.sh reset    # stops the nodes and deletes RUN; vault funds stay on DevKit
```

The release-QA test `appchain-payments-gateway` (`qa/harness/appchain-payments-gateway.sh`) runs this demo on its own
ports and drives deposits, a transfer, a withdrawal and a restart through `GatewayDevnet`.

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
- **On an idle chain** the anchor heartbeat is `ANCHOR_MAX_MIN` plus the anchor validity window.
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

It also offers `balance`, `deposit-record` and the other commands in `gw help`. Fund a drill wallet (`user1`..`user12`;
`gw address user1` prints its address) from DevKit's faucet before it registers or deposits.
