# Asset controls and KYC on Yaci DevKit (ADR-066 M1 and M1b)

`devkit-controls-demo.sh` stands up a third, independent payments chain on a running Yaci DevKit, next to the ones
`devkit-demo.sh` and `devkit-open-vault-demo.sh` run. Its genesis has a controlled CIP-113 vault with
`AssetControlsV1`. This runbook then drives the ADR-066 M1 drill (issuer controls) and M1b drill (KYC) against
real L1 transactions, step by step, with each step's expected result. It is for QA and demos only. Every key is a
fixed, public devnet key.

## What is separate from the other demos

The chains share only DevKit (L1 at `localhost:3001`, the indexer at `:8080`, the faucet at `:10000`). This chain
has its own:

- chain id (`ctl-devkit-controls-1`), genesis, and vault, shard, anchor and exit-mode scripts and seeds;
- wallets and keys: the script sets `GW_SEED_SALT=a5`, which `GatewayDevnet` XORs into the last byte of every seed.
  No seed of this deployment is then a repeated byte, so it shares no wallet or key with any deployment of
  repeated-byte seeds, whatever its `GW_KEYSET`. The other demos leave `GW_SEED_SALT` unset and keep their keys;
- ports and run directory.

| Node | HTTP | N2N | Role |
|---|---|---|---|
| A | 7500 | 13800 | proposer and anchor leader (script anchoring v2) |
| B | 7501 | 13801 | member and exit relayer |
| C | 7502 | 13802 | member and settlement owner (co-signed `Accept` and `Settle`, CIP-113 included) |

The threshold is 2 of 3.

## The genesis

- The dedicated vaults ADA (index 0) and USDM (index 1), as in `DEVKIT_DEMO.md`.
- **CUSD (index 2)**, a CIP-113 vault of the Yano X test substandard (`yano-x-test`) in its **controlled variant**:
  - The deployment is the pinned v0.0.1 blueprint (`Cip113Devnet.java`'s fixture), derived for this chain's real
    domain and anchor. Its parts:
    - PLB, the dispatcher, the transfer and third-party delegates, and an always-succeeding transfer hook;
    - the custody script `h` and the exit delegate `e`;
    - the programmable shard variant.
  - Its params, registry and token policies are keys of the `cparams`, `creg` and `cissuer` wallets. The params UTxO
    and the registry nodes sit at the `creg` wallet's address.
  - The token's registry node permissions its third-party logic to the `cissuer` key. That is the controlled variant,
    so the ADR-066 listing check passes.
  - `AssetControlsV1`:
    - powers `FREEZE`, `FORCED_TRANSFER`, `PAUSE` and `KYC`;
    - the issuer admin is 2-of-3 (`admin1`-`admin3`);
    - `forcedTransfer` is 2-of-2 (`enforcer1`, `enforcer2`), and the other roles are held by the admin;
    - the KYC policy has one verifier (`verifier`) and neither flag.
  - The wiring observer `awiring` (`asset-cip113-wiring-v1`) runs. It sorts before `deposits`.
- The escape hatch: `forced.*` with the forced-withdrawal observer, and the exit-mode observer.
- `user1`-`user6` are registered, and each holds 1,000 CUSD in its key smart wallet of the deployment.
- The members' reconciliation runs every minute, and with it the doctor's listing check of issuer controls.

## Run it

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/ctl-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/ctl-dist
export DIST=$(ls -d /tmp/ctl-dist/yano-x-jvm-*) RUN=/tmp/ctl-demo
qa/harness/asset-gateway/devkit-controls-demo.sh start   # deploys on the first run, restarts later
```

The first `start` deploys in two phases, and a failed phase resumes on the next `start`.

1. **Phase 0.** The nodes run L1-only. It funds the hub from DevKit's faucet, then:
   - distributes to the drill wallets;
   - derives the scripts;
   - publishes the dedicated vaults' reference scripts;
   - runs `cip-deploy`;
   - mints USDM.

   `cip-deploy` does three things:
   - publishes the seven CIP-113 reference scripts;
   - registers the stake credentials of the dispatcher, the transfer delegate, the hook, `h` and `e`;
   - submits one fixtures transaction. Its outputs are the params UTxO (`#0`), the registry origin (`#1`) and the
     CUSD node (`#2`), and it mints CUSD to the users' smart wallets.
2. **Phase 1.** The payments chain starts, and then:
   - the anchor bootstrap runs;
   - the three vaults' shards and the exit-mode thread are bootstrapped;
   - the floors are topped up;
   - `user1` to `user6` are registered.

A fresh `start` takes about 5 minutes on DevKit, most of it the first L1 sync.

The other commands are `stop`, `status`, `urls`, `reset` (deletes `RUN`), and `gw <args>`, which runs the
`GatewayDevnet` tool against node A with this deployment's environment.

### Run `gw` commands with the demo's environment

The drill below uses these shell helpers:

```bash
H=$PWD/qa/harness/asset-gateway   # from the repository root; absolute, so the helpers work from any directory
gw() { $H/devkit-controls-demo.sh gw "$@"; }
P=http://localhost:7500/api/v1/plugins/org.yanoproject.x.asset-payments/chains/ctl-devkit-controls-1/payments
VAULT=$(grep '^cvault.vault-id=' $RUN/gw/deploy.properties | cut -d= -f2)
acct() { gw account-id "$1"; }
kh() { gw wallets | awk -v w="$1" '$1 == w { print substr($3, 9) }'; }
```

`gw` records what it submits in `$RUN/gw/deploy.properties`. Each command applies only its own changes there, under a
file lock, so several commands may run at once (for example deposits by different users).

### Issue an issuer command

An issuer command takes four calls:
1. `POST $P/issuer-commands/encode` with `{vaultId, notAfterMs, action}`. It answers `bodyHex` and `commandId`.
2. `gw cose <wallet> <bodyHex>` for each signer. It prints `{keyHash, coseSign1Hex, coseKeyHex}`, a CIP-30
   `signData`.
3. `POST $P/issuer-commands/message` with `{bodyHex, signatures}`. This pre-checks the command and answers
   `submitBody`.
4. `POST /api/v1/app-chain/messages` with that body.

The receipt is `GET $P/issuer-receipts/$VAULT/<commandId>`.

```bash
issue() { # <actionJson> <signer>...: prints the commandId once submitted; fails on any refusal, printed to stderr
  local action=$1; shift; local enc body sigs='[]' msg
  enc=$(curl -s -X POST $P/issuer-commands/encode -H 'Content-Type: application/json' -d "$(jq -nc --arg v $VAULT \
    --argjson a "$action" --argjson n $(( $(date +%s) * 1000 + 3600000 )) '{vaultId: $v, notAfterMs: $n, action: $a}')")
  body=$(echo "$enc" | jq -er .bodyHex) || { echo "encode: $enc" >&2; return 1; }
  for w in "$@"; do sigs=$(echo "$sigs" | jq -c --argjson s "$(gw cose $w $body)" '. + [$s | {coseSign1Hex, coseKeyHex}]'); done
  msg=$(curl -s -X POST $P/issuer-commands/message -H 'Content-Type: application/json' \
    -d "$(jq -nc --arg b $body --argjson s "$sigs" '{bodyHex: $b, signatures: $s}')")
  echo "$msg" | jq -e .submitBody >/dev/null || { echo "pre-check: $msg" >&2; return 1; }
  echo "$msg" | jq -c .submitBody | curl -sf -X POST http://localhost:7500/api/v1/app-chain/messages \
    -H 'Content-Type: application/json' -H 'X-API-Key: regression-admin-key' -d @- >/dev/null \
    || { echo "submit failed" >&2; return 1; }
  echo "$enc" | jq -r .commandId
}
receipt() { curl -s $P/issuer-receipts/$VAULT/$1 | jq -c '{found, outcome: .receipt.outcome, reason: .receipt.reason}'; }
```

A KYC attestation works the same way:
1. `POST $P/kyc/attestations/encode` with `{account, verifier, seq, issuedAtMs, expiresAtMs, claimsHash}`.
2. `gw cose verifier <bodyHex>`.
3. `POST $P/kyc/attestations/message` with `{bodyHex, coseSign1Hex, coseKeyHex}`.
4. Post its `submitBody`.

`gw issuer-raw <bodyHex> <wallet>...` and `gw kyc-raw <bodyHex> <wallet>` sign, assemble and submit without the
domain API's pre-check. Use them to show what the node itself does with a message the pre-check refuses.

## The drill

Seed balances first. Run `gw cip-deposit <user> <qty>` with user1 100, user2 100, user3 50 and user5 20 CUSD
(`qty` in base units, 6 decimals). Each deposit is built by `ProgrammableDepositBuilder` from the user's smart
wallet and signed by the user's key. `gw open-deposit <depositId>` shows `CREDITED` about a stability depth later.
Node C's log then shows `accepted (co-signed) N deposits`, the CIP-113 `Accept`.

Transfers use `gw transfer <from> <to> 2 <amount>`. Withdrawals use `gw withdraw <user> 2 <amount> 2000000 <user>
smart`, which pays the user's smart wallet. Read the outcomes with `gw receipt <intentId>`: it verifies the receipt's
outcome proof: `proofValid` says the proof is consistent under the root it used, and `verified` (equal to
`rootL1Matched`, with `root: "anchored"`) is true only when that root is also the live L1 anchor's.

### M1: issuer controls

| # | Step | Expected |
|---|---|---|
| 1 | Run `gw cip-listing`, then grep the node logs for `listing of issuer controls`. | `{"controlsListing":"PASS", ...}` on the live CUSD node. No listing error is logged on A, B or C: the doctor logs only refusals, with each reconciliation pass. |
| 2 | `issue '{"type":"SET_ROLE","role":"FREEZER","holder":{"threshold":1,"keys":["<kh freezer>"]}}' admin1 admin2` | `ACCEPTED`. `vaults/$VAULT/controls` shows `.controls.roles.freezer` 1-of-1. |
| 3 | `issue '{"type":"FREEZE_ACCOUNT","account":"<acct user1>","reasonHash":"<32-byte hex>"}' freezer`. Then transfer user1 → user3, transfer user2 → user1, withdraw by user1, and `gw cip-deposit user1 30000000`. | `ACCEPTED`. `accounts/<user1>/controls` shows `frozen: true`. The transfers are refused `ACCOUNT_FROZEN` and `RECIPIENT_FROZEN`, and the withdrawal `ACCOUNT_FROZEN`. The deposit is `CREDITED` and user1's balance grows. |
| 4 | `gw forced-withdraw user1 2 10000000 user1 smart:user1 submit`, then `gw forced-status <requestId>` and `gw claim <claimId>`. | The request is `RESERVED` with a claim. Node C pays it with a co-signed CIP-113 `Settle` (`asset settlement: confirmed <tx>`), and the claim goes to `PAID`. User1's smart wallet receives the 10 CUSD. |
| 5 | Attest user2 first (M1b step 1). Then `issue '{"type":"FORCED_TRANSFER","from":"<user1>","to":"<user2>","amount":"5000000","reasonHash":"..."}' enforcer1 enforcer2`. | `ACCEPTED`. user1 −5 CUSD and user2 +5 CUSD. `forced-transfers?vault=$VAULT` lists the `ForcedTransferRecordV1`. |
| 6 | Pause in the issuer console (below), or `issue '{"type":"PAUSE_TRANSFERS","paused":true,"reasonHash":"..."}' admin1 admin2`. Transfer and withdraw by user2. Then resume with `"paused":false`. | `ACCEPTED`. Both are refused `ASSET_PAUSED_BY_ISSUER`. After the resume, a transfer is `ACCEPTED`. |
| 7 | `ROTATE_ADMIN` to `{"threshold":2,"keys":[<admin4>,<admin5>]}` (keys ascending), first signed by admin1 and admin2 only. Then signed by admin1, admin2, admin4 and admin5. Then a pause by admin1 and admin2. | The first is refused by the pre-check `NOT_AUTHORIZED`. `gw issuer-raw` of it gets `400 UNAUTHENTICATED` from the node, and no receipt is written. The second is `ACCEPTED` and the admin is 2-of-2. The old-admin pause is refused the same way and writes nothing. |
| 8 | `gw gov hold user3 <reasonHex> http://localhost:7500/api/v1/app-chain/ http://localhost:7501/api/v1/app-chain/`. Transfer from and to user3. Then `gw gov resume user3 <A> <B>`. Then `gw gov relax 2 9 <A> <B>` (FREEZE and KYC), a transfer by user1, `gw gov relax 2 1 <A> <B>`, and `gw gov-history 4`. | The hold gives `held: true`, and the transfers are refused `ACCOUNT_HELD` and `RECIPIENT_HELD`. The resume gives `held: false`. The relax leaves powers `["PAUSE"]` (FREEZE also clears FORCED_TRANSFER). `vaults/$VAULT/frozen` shows `freezeEffective: false`, and user1's transfer is `ACCEPTED`. The second relax is `REFUSED NO_CHANGE` in the history. |
| 9 | Transfer 1 CUSD to user4 (user4 has no min-ADA credit). Then `gw forced-withdraw user4 2 ALL user4 smart:user4 submit`. | The request is `RESERVED`. `withdrawals/<claimId>` shows `vaultLovelace 0` and `lifecycle EXIT_ONLY`. Later Settles never take it, and it waits for the permissionless `Exit` after the 6 h delay floor. |

Run the relax steps of row 8 last: powers are never added back.

### M1b: KYC

Attest with seq `s` and expiry `e`:

1. `POST $P/kyc/attestations/encode` with
   `{"account":"<acct user>","verifier":"<kh verifier>","seq":"s","issuedAtMs":"<now>","expiresAtMs":"e","claimsHash":"<32-byte hex>"}`.
2. Sign the `bodyHex` with `gw cose verifier`.
3. Post it to `kyc/attestations/message`, then submit its `submitBody`.

| # | Step | Expected |
|---|---|---|
| 1 | Attest user2 with seq 1 and a far expiry. | `accounts/<user2>/kyc` shows `verified: true`. `kyc/verifiers` shows the verifier trusted by CUSD. One `ap/kyc/<account>/<verifier>` entry serves every asset that trusts the verifier. |
| 2 | `issue '{"type":"SET_KYC_POLICY","policy":{"requireSender":true,"requireReceiver":false,"verifiers":["<kh verifier>"]}}'` signed by the current admin. Transfer user5 → user2, and user2 → user5. | `ACCEPTED`. The first transfer is refused `KYC_REQUIRED`. The second is `ACCEPTED`: receiving is not gated. |
| 3 | Revoke user2: seq 2, `expiresAtMs` 0. Transfer by user2. Then re-post the seq-1 message, sign a new seq 1, and `gw kyc-raw` it. | `revoked: true` and the transfer is refused `KYC_REQUIRED`. Every seq-1 copy is refused `STALE_SEQ` (pre-check and node), and the entry stays at seq 2. |
| 4 | Attest user3 until now + 45 s. Transfer before and after expiry. | `ACCEPTED` before, `KYC_REQUIRED` after, judged at the block time. `validNow: false` afterwards. |
| 5 | `FORCED_TRANSFER` from user1 to user5 (unverified), signed by enforcer1 and enforcer2. | The receipt is `REJECTED RECIPIENT_KYC_REQUIRED`, and the balances are unchanged. |
| 6 | `gw cip-deposit user5 10000000`, then a withdrawal by user5. | The deposit is `CREDITED`. The withdrawal is `ACCEPTED` and its claim is `PAID` by Settle. KYC never gates deposits, withdrawals, forced withdrawals or exits. |

### Through the apps

Both live specs are skipped unless their variables are set. The issuer console composes a 2-of-N command. Signer one
signs in the browser with an injected CIP-30 test wallet. The co-signer's signature is added from the exported signing
request, as if made on another machine. The console then submits the command and shows the receipt.

```bash
cd examples/issuer-console
ISSUER_NODE_URL=http://localhost:7500 ISSUER_LIVE_CHAIN=ctl-devkit-controls-1 \
  ISSUER_LIVE_SIGNER="$(gw test-key admin1)" \
  ISSUER_LIVE_COSIGNER="$(gw test-key admin2)" \
  npx playwright test e2e/controls-live.spec.ts            # default ISSUER_LIVE_ACTION=pause: toggles the pause
```

The payments client shows a holder's frozen, paused or KYC status and the refused send. It uses a read-only injected
wallet with the holder's address:

```bash
cd examples/payments-client
PAYMENTS_NODE_URL=http://localhost:7500 PAYMENTS_LIVE_ADDRESS=60$(kh user1) PAYMENTS_LIVE_ACCOUNT=$(acct user1) \
  PAYMENTS_LIVE_VAULT=$VAULT PAYMENTS_LIVE_OTHER=$(acct user2) PAYMENTS_LIVE_EXPECT=frozen \
  PAYMENTS_LIVE_CODE=ACCOUNT_FROZEN npx playwright test e2e/controls-live.spec.ts
```

`PAYMENTS_LIVE_EXPECT=paused` with `ASSET_PAUSED_BY_ISSUER`, and `kyc` with `KYC_REQUIRED`, cover the other two cases.
Both specs write screenshots to `test-results/live`; set `ISSUER_LIVE_SHOTS` or `PAYMENTS_LIVE_SHOTS` to change it.
`gw test-key` prints a devnet key's seed. Pass it only through the environment, as above, and never commit it.

## Not run on DevKit

- **A paid `Exit` of the `EXIT_ONLY` claim.** It waits out the 6 h on-chain exit delay floor. This release has no
  relayer `Exit` for CIP-113 vaults (see the capability README).
- **An attestation reused by two controlled assets.** This genesis has one controlled vault. The ledger tests cover
  it, with `ControlsFixture.twoVaults()`.

## Where things live

| Path | Contents |
|---|---|
| `$RUN/gw/deploy.properties` | every derived hash and address (`cvault.*` for CUSD) and every transaction id |
| `$RUN/{a,b,c}/` | each node's `chainstate/` and `appchain/` |
| `$RUN/node-{a,b,c}.log` | node logs |
| `$RUN/node-{a,b,c}.args` | node settings (these contain the fixed devnet keys) |
