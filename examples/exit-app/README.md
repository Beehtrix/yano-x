# Exit app

A hostable exit app for an asset-payments deployment (ADR-059, ADR-061, ADR-065). Anyone can run it — the user,
a wallet vendor, a community member — with no help from the operators. It takes a user's funds out of the
deployment on Cardano L1. This is the user-facing form of ADR-059 D8g §7: *customers can withdraw their balance and
claims as of the last anchored root, using only L1 and saved or published data.* It also covers the user-side
builders of the support module (`UserExits`, `DedicatedUserExits`, `ProgrammableUserExits`,
`OpenVaultTxBuilder`, `EnterExitMode`, `ForcedRequests`, `ShardHistory`).

The app has two parts:

| Part | What it is |
|---|---|
| [`builder/`](builder) | A small stateless Java service (`:examples:exit-app-builder`). It reads L1 through a Blockfrost-compatible API and state proofs from configured app-chain nodes or from a snapshot file the browser uploads. It returns **unsigned** transactions built by the support module's builders. It holds no key and signs nothing. |
| `web/` | The browser app. It connects a CIP-30 wallet, asks the builder for an unsigned transaction, **decodes and checks it independently**, has the wallet sign it, and submits it. |

The builder jar bundles the web app and serves it at `/`, so one `java -jar` runs both on one origin
(`http://localhost:8787/`). The web app can also be hosted on its own (a static site, IPFS, a wallet vendor) and
pointed at any builder; see [Web app](#web-app).

The exit app keeps working when every operator node is gone. The builder then needs only L1 and a snapshot saved
earlier (`gw frozen-snapshot`, or the SDK's proof saving).

## Trust model

- **The builder holds no key.** It never asks for a private key and never accepts one. It builds unsigned
  transactions and nothing else.
- **Proofs are untrusted.** Proofs from a node or from an uploaded snapshot are checked against the root they are
  used under. That root is taken from L1: the frozen root of the exit-mode thread, or the live anchor's root. A wrong
  or tampered proof only produces a refusal. The scripts check every proof again on chain.
- **Nodes find candidates, never values.** Records the builder reads from a node (claims, registry entries) only name
  what to look at. Every amount comes from a proof checked against an L1 root. Requests cannot name a node: the
  builder fetches only the URLs its hoster configured (no SSRF).
- **The browser trusts the builder for nothing of value.** Before the wallet signs, the web app decodes the
  transaction itself. It refuses unless:
  - the wallet's own inputs only pay the fee, a forced request's deposit and capped top-ups, whatever the payout;
  - output 0 is the payout, to a wallet address (for a balance exit, exactly the address the page chose);
  - every output pays a wallet key address or a script address pinned in the manifest;
  - every input the wallet did not report is a UTxO at a script address pinned in the manifest, with its spend
    redeemer. The page proves the address from the bytes of the transaction that created the input (the builder
    returns them as `inputTxs`): the blake2b-256 of that transaction's body must be the input's tx id, and its
    output at the input's index gives the address. When the builder's L1 API does not serve those bytes
    (`txs/{h}/cbor`), the page cannot prove the address: it shows a warning naming the unverified inputs, and signs
    only after the user accepts it (they trust this builder and its data source, or checked the inputs on an
    explorer). A forced request spends no input the wallet did not report;
  - minting and withdrawals are allow-listed;
  - the required signers are exactly those the chosen kind of action needs, and the wallet's own keys.

  So the page bounds the wallet's value and requires every other input to be a UTxO at a pinned deployment script
  address, proved from the creating transaction's bytes (or, when the L1 API cannot serve them, accepted by the user
  after a warning). It does not model each validator's datum transitions: a
  card that needs the wallet's signature is still a signature the pinned scripts act on.

  For each transaction signed, a dishonest builder can make the wallet lose at most the fee cap plus the 5 ADA
  top-up cap, and the collateral cap if a script fails. That bound assumes every unreported input was proved: a user
  who accepts the unverified-inputs warning trusts the builder and its data source for those inputs. The review shows each amount. A top-up goes to a script
  output and is not returned, even when no script can later spend that output.
- **The trust anchor is the hosted web app and its manifest.** The manifest decides which script addresses count as
  allowed outputs, which reward credentials a transaction may withdraw from, and which script makes an address a
  CIP-113 smart wallet. The builder serves it, so the hoster pins it: `manifestPin` in the web app's
  `exit-app.json` is the manifest's hash, shown on the page, and the page refuses a builder serving any other
  manifest. Without a pin, a link cannot switch the builder (`?builder=` is ignored) and a builder chosen in the
  page is used under a warning. Without a pin the builder chooses the script list. Key-address funds and the user's
  smart wallets stay protected: change and collateral returns must go to wallet key addresses, a smart-wallet
  address is accepted only as the payout, and an input the wallet did not report is refused when its address is
  staked to one of the wallet's keys, whatever the manifest lists. But a false manifest can misdirect the payout,
  for example to a look-alike script, and can name any other script, so anything else the user holds at a script
  that their signature unlocks is not protected. Pin the manifest on any site that real users open. To remove this
  trust, self-host the web app and the builder, with a manifest you verified, and pin it.
- **A link may carry a pin too** (ADR-072 D8). The payments client links here with `?manifestPin=<digest>`, the
  digest of the manifest document its node serves (`payments/deployment`). The page compares it with the served
  manifest without the builder's telemetry and its derived fields (`trustLabel`, `allowLists`,
  `programmableLogicBaseScriptHash`, `vaults`), which is the node's document. That pin can only add a refusal: the
  page refuses a builder serving a different manifest than the link expects, and with the pin it reads the
  deployment from the node's document alone, so nothing the builder adds widens it. It never stands in for the site's
  `manifestPin` and never lets a link change the builder.
- **Whoever serves the page is trusted.** The page's checks protect against the builder only when the page comes
  from someone else. The bundled UI comes from the builder's own jar: running your own jar is fine; opening someone
  else's bundled UI means trusting them as much as their builder. To use a builder you do not trust, open a page
  hosted by someone you do (or yourself), pinned to the manifest, and point it at that builder. The builder re-derives
  every pinned script from its parameters at startup (below).
- **Trust labels** (ADR-059 D8g §9): the custody is `FEDERATED_COSIGNED_WITH_ESCAPE_HATCH`. A CIP-113 asset is also
  `ISSUER_CONTROLLED` (ADR-061): its issuer can freeze or seize the vault, and then no exit of that asset succeeds.
  The label's data-availability field (r28) says how far exits work without the operators. The page reads it from
  the pinned manifest's `dataAvailability.mode` and words it itself: `PUBLISHED` (with every operator gone),
  `MEMBER_RETENTION` (while one member organization serves proofs, or with your saved proofs), `OPERATORS_ONLY`
  (with an operator's proofs or your saved proofs), or `UNSTATED` for a manifest that does not say.

**Publish and save the manifest together with snapshots.** A community hoster needs the manifest once the operators
are gone. It is not on L1.

**Where the manifest comes from.** A chain set up with the launch ceremony (ADR-072) has its manifest built by every
member's node from the sealed plan and the verified reference scripts. Any member writes it with
`yano-appchain gateway manifest <app> --chain <chain>` (the file `<app>.<chain>.exit-manifest.json`), which also
checks its digest against the node's. A node serves the same document at `payments/deployment`, and `payments/info`
names its digest. Start the builder with that file. The site's `manifestPin` is the page's pin of what the builder
serves, which includes the builder's derived fields; copy it from the deployment panel after checking that the
panel's node digest (the pin of the node's document) is the one `payments/info` and `gateway manifest` name.

## Running the builder

```bash
./gradlew :examples:exit-app-builder:shadowJar
java -jar examples/exit-app/builder/build/libs/yano-x-exit-app-builder-*-all.jar \
  --manifest exit-manifest.json \
  --l1 http://localhost:8080/api/v1/ \
  --node http://localhost:7496/api/v1/app-chain/ --node http://localhost:7498/api/v1/app-chain/ \
  --port 8787
# open http://localhost:8787/
```

Building the jar builds the web app too (the node-gradle plugin downloads Node 22 and runs `npm ci` and
`npm run build` in `web/`, as `framework/rest` does for the app-chain console), and `check` runs the web type check
and unit tests.

Every flag can also be set through an environment variable:

| Flag | Environment | Meaning |
|---|---|---|
| `--manifest <file>` | `EXIT_APP_MANIFEST` | The deployment manifest (required). |
| `--l1 <url>` | `EXIT_APP_L1` | A Blockfrost-compatible L1 indexer with the full transaction history: Blockfrost or Yaci Store (required). A Yano node's L1 API (`/api/v1/`) is not enough: it resolves a transaction's inputs from the spent outputs it still retains and prunes those after a window, so it cannot guarantee the complete history of the vault's transactions, which the builder reads to rebuild each shard's paid set. The indexer must answer its tip faster than the network makes blocks: on DevKit's one-second blocks a slow store (as on a long-running DevKit) keeps the builder's address listings from settling (`L1_UNAVAILABLE`). If `discover` keeps answering `L1_UNAVAILABLE`, the store answers its tip more slowly than DevKit makes blocks, and the exit app does not complete on that DevKit in this release. Public networks (about 20 s a block) are not affected. |
| `--l1-project-id <id>` | `EXIT_APP_L1_PROJECT_ID` | Blockfrost's `project_id` header, if the API needs one. It is never logged. |
| `--node <url>` | `EXIT_APP_NODES` (comma-separated) | An app-chain node's `/api/v1/app-chain/` base. Repeatable and optional. Without a node, proofs come only from an uploaded snapshot. The builder reads only the manifest chain's routes (`chains/{chainId}/state/proof/{key}?height=`, `chains/{chainId}/query/...`), so a node may host several chains. |
| `--port <n>` | `EXIT_APP_PORT` | The port, default `8787`. |
| `--bind <address>` | `EXIT_APP_BIND` | The bind address, default `127.0.0.1`. |
| `--concurrency <n>` | `EXIT_APP_CONCURRENCY` | How many discoveries and builds can run at once, default 4. |
| `--shard-max-steps <n>` | `EXIT_APP_SHARD_MAX_STEPS` | The most shard spends one rebuild follows back, default 100000. |
| `--claim-scan-limit <n>` | `EXIT_APP_CLAIM_SCAN_LIMIT` | How many of a node's newest claims one discovery reads, default 256. |
| `--ui <true\|false>` | `EXIT_APP_UI` | Serve the bundled web app at `/`, default `true`. `false` serves only `/api/*` (the page hosted elsewhere). |
| `--ui-config <file>` | `EXIT_APP_UI_CONFIG` | An `exit-app.json` served in place of the bundled one, for example with a `manifestPin` or another fee cap. The bundled one names no builder URL (this origin) and no pin. |
| `--published auto\|file:<dir>` | `EXIT_APP_PUBLISHED` | Rebuild the root in use from L1 and published data ([below](#published-data-published-mode)). `file:<dir>` reads a local `file` store directory; `auto` reads the stores the L1 pointers name. Optional. |
| `--published-store <url>` | `EXIT_APP_PUBLISHED_STORES` (comma-separated) | An HTTP base URL serving published objects under their keys (`GET <url><key>`), such as an S3 bucket's public endpoint or a mirror. Repeatable; needs `--published`. |
| `--published-gateway <url>` | `EXIT_APP_PUBLISHED_GATEWAYS` (comma-separated) | An IPFS gateway for objects named by CID (`GET <url>ipfs/<cid>`). Repeatable; needs `--published`. |
| `--published-url-policy public-https\|any` | `EXIT_APP_PUBLISHED_URL_POLICY` | Which URLs that L1 pointers name `auto` fetches: https to public hosts only (default), or any. |

At startup the builder:

1. Validates the manifest and re-derives every pinned script from its parameters. This covers the forced inbox and
   the exit-mode thread, each dedicated vault, the open vault and its exit delegate, each CIP-113 vault's `h` and
   `e`, and every shard. It also checks every id against its formula, every address against its script hash and
   the network, and the CIP-113 smart wallets. It refuses to start on any mismatch.
2. Checks the manifest's slot conversion against the L1 tip. It refuses to start if they differ by more than a few
   slots.
3. Probes the L1 API for the reads it needs and logs any that is missing: address UTxOs, outpoints, `txs/{h}/utxos`,
   `txs/{h}/cbor`, `txs/{h}`, `accounts/{reward}` and protocol parameters.
4. Logs whether the L1 API serves source-transaction bytes (`inputTxs`, from `txs/{h}/cbor`). If it does not, the
   page warns on every build that spends a script input.

At use, it checks that each pinned reference-script output carries the pinned script.

A reference script's size sets the reference-script fee. A Yano node's `/api/v1/` serves each output's `script_ref`.
Blockfrost serves only `reference_script_hash`, so the builder reads the size once per script from
`scripts/{hash}/cbor`, or from `scripts/{hash}/json` for a native script, and caches it. The size has the same meaning
in both cases: the bytes of the output's script reference. If the API serves neither, the request fails with
`L1_UNAVAILABLE`. The builder never assumes a size of zero, because L1 would reject the fee.

### Published data (`published` mode)

On a chain whose genesis sets `data-availability.mode=published` (ADR-059 D8g §7), every advance's change set, and
periodically a checkpoint, is published to stores that outlive the operators. With `--published`, the builder
rebuilds the state at the root in use (the live anchor's, or in exit mode the frozen root) from L1 and those
objects alone, and serves discovery and every exit from it, with no node:

1. It walks the anchor thread back on L1 from the live anchor output, or in exit mode from the anchor output the
   freeze (`EnterExitMode`) transaction referenced, which must carry the frozen height and root; no live anchor is
   needed then. Each advance's transaction carries a pointer under metadata label 7015 (the change set's hash, size,
   CIDs and base root, and sometimes a checkpoint attestation). It stops at the newest attested checkpoint it can
   verify, or at the height-0 bootstrap.
2. It fetches the checkpoint and change sets from the stores and checks their bytes against the hashes on L1, so a
   store can only be unavailable, never wrong. Every mirror is its own candidate: each is downloaded and checked in
   turn, so a damaged first mirror never hides a good second one.
3. It replays them and requires the rebuilt root to equal the root on L1. Proofs then come from the rebuilt trie,
   byte-identical to a node's, and are checked again against the L1 root like any other.

Only the disclosed state is public (claims, deposits, exit leaves, accounts, the registry); nothing an exit needs is
redacted. The rebuild runs once per root, at startup and when the root in use changes; a failure is logged and each
request reports it plainly. The status in `/api/manifest` never waits behind a rebuild. The trie and the disclosed
index are kept in files under the JVM's temporary directory (`exit-app-published/`), so the builder's memory does
not grow with the state. The checkpoint interval comes from the manifest's
`dataAvailability.checkpointIntervalBlocks` (default 86,400, the genesis default).

**The L1 API (`--l1`) must be a Blockfrost-compatible API that serves transaction CBOR**: `txs/{hash}/cbor` for the
pointers (or at least `txs/{hash}/metadata/cbor`, the fallback the builder reads when the CBOR route is missing) and
`txs/{hash}/utxos` for the anchor outputs each advance spent and the freeze's reference inputs. A Yano node's
`/api/v1/` serves neither CBOR route. Use Blockfrost, or a Yaci Store with transaction CBOR saving on, for example:

```bash
--l1 https://cardano-preprod.blockfrost.io/api/v0/ --l1-project-id <your project id>
--l1 http://localhost:8080/api/v1/        # Yaci Store with store.transaction.cbor-enabled=true
```

At startup the builder logs which route it reads pointers from, or names the missing one.

For a local proof of concept, point the builder at the `file` store directory the nodes publish to (the ledger's
`file` store plugin, or a copy of it), and at an L1 API that serves transaction CBOR, such as a Yaci Store with
CBOR saving on (a Yano node's `/api/v1/` does not serve the pointers):

```bash
java -jar examples/exit-app/builder/build/libs/yano-x-exit-app-builder-*-all.jar \
  --manifest exit-manifest.json --l1 http://localhost:8080/api/v1/ \
  --published file:/path/to/publication-store
# --l1: a Yaci Store with store.transaction.cbor-enabled=true
```

Against real stores, use `--published auto` (the base URLs the pointers advertise) and add your own copies with
`--published-store` and `--published-gateway`. **`auto` fetches URLs that the L1 pointers name**, which anyone who
can get an advance anchored chose. By default (`--published-url-policy public-https`) the builder fetches such a URL
only over https from a host whose every address is public (no loopback, private, link-local, unique-local or carrier
NAT address, checked at each fetch) and follows no redirect from it; `--published-url-policy any` lifts that for a
private deployment. Your own `--published-store` and `--published-gateway` URLs are not restricted. Proof sources are tried in this order: the uploaded snapshot, the
published data, then the configured nodes, so a user's saved proofs stay a source in every mode.

### Writing a manifest

For a deployment made with the QA tool:

```bash
GW_DIR=<deployment dir> gw exit-manifest exit-manifest.json
```

This writes the manifest from `deploy.properties`. It contains no seed, key or credential.

A CIP-113 vault is deployed by its own QA tool, [`Cip113Devnet`](../../qa/harness/asset-gateway/Cip113Devnet.java).
That tool writes the vault's `cip113Vaults[]` entry from its `state.properties`: the pins, the PLB, the approved
wiring tuple and the reference-script outpoints. `gw exit-manifest` includes the entries of the file that
`GW_CIP113_MANIFEST` names:

```bash
CIP113_WORK=<drill dir> java -cp ... Cip113Devnet exit-manifest-vault cip113-vault.json [index]
GW_CIP113_MANIFEST=cip113-vault.json GW_DIR=<deployment dir> gw exit-manifest exit-manifest.json
```

The file holds one entry or a list of entries. `gw exit-manifest` refuses an entry whose vault id does not follow
`vaultId(domain, unit, ordinal)` for this deployment's domain, and an entry whose index is already used. The builder
also re-derives `h` and `e` from the manifest's pins. A CIP-113 vault therefore belongs in the manifest only if it
was derived for that deployment's domain. The drill's fixture vault is derived for the drill's own domain
(`exit-manifest-vault` prints the domain id), so it does not fit a `gw` deployment's manifest.
[`builder/src/test/resources/devnet-exit-manifest.json`](builder/src/test/resources/devnet-exit-manifest.json) is
the manifest of DevKit chain `ov-devkit-forced-1` with its scripts re-derived from the same parameters for the current
artifacts: the forced inbox policy id, every script hash, delegate hash and script address follow from the committed
templates, while the anchor and thread policy ids and the reference-script outpoints are that chain's. A shard script
is its own thread policy (carrier-token provenance), so each shard's policy id is its script hash, derived from a
stand-in seed (the chain's former shard policy id, zero-padded to 32 bytes).

## Manifest (`yano-x-exit-manifest/v1`)

Byte values are lowercase hex. Addresses are bech32. Amounts are decimal strings. Outpoints are `txId#index`.

| Field | Content |
|---|---|
| `format` | `yano-x-exit-manifest/v1` |
| `networkId`, `networkMagic`, `chainId` | The L1 network and the app chain. |
| `slotConfig` | `{zeroTimeMs, zeroSlot, slotLengthMs}`: the Shelley-era slot conversion. |
| `chain` | `{genesisId, applicationId, domainProfile, domainVersion, commitmentProfile, formatFingerprint, domainId}`. The `domainId` must equal `GatewayIds.domainId(...)`. |
| `anchor` | `{policyId, assetName, scriptHash, applicationId?}`: the pinned anchor thread. `applicationId` is the application id the anchor datum carries, which is the chain's state machine id; the scripts pin it. It defaults to `chain.applicationId`, which is right for a standalone `asset-payments` chain. A composite chain's anchor carries `declarative-composite`, so its manifest sets `applicationId` to that, while `chain.applicationId` stays `asset-payments` for the payments domain id. |
| `exitMode` | `{policyId, scriptHash, address, heartbeatTimeoutMs, forcedDeadlineMs, maxPauseMs, referenceScript?}`. |
| `forcedInbox` | `{policyId, address, maxMintWindowMs, referenceScript?}`. |
| `keys` | `{claimPrefix, depositPrefix, exitPrefix, domainStatusKey, forcedPrefix, componentId?}`. `componentId` names the `asset-payments` component of a composite chain and is absent for a standalone ledger; every prefix must be the one derived for it (`ProofKeyLayout`, ADR-066 D8): the ledger's local `ap/...` keys standalone, the component's physical keys otherwise. The builder then reads the ledger through the component's scoped queries (`components/<id>/...`). |
| `profile` | `{maxSettleBatch, maxExitBatch, exitDelayFloorMs, exitDelayCeilingMs, shardBackend}`. |
| `dedicatedVaults[]` | `{index, unit, vaultId, scriptHash, address, continuationFloor, shard {policyId, scriptHash, address, seed}, referenceScripts {vault, shard}}`. A shard is its own thread policy: `policyId` equals `scriptHash`, which must be the profile's `shardBackend` shard of `seed` (`txHash#index`; the CIP-113 variant for a `cip113Vaults[]` entry). |
| `openVault` | `{vaultId, backend, scriptHash, address, exitDelegateHash, continuationFloor, shard, referenceScripts {vault, shard, delegate}, lanes [{unit, laneId}]}` or absent. |
| `dataAvailability` | `{mode, checkpointIntervalBlocks?, notices?}`, optional: the chain's genesis `data-availability.mode` (`published`, `member-retention` or `none`), its checkpoint interval (default 86,400, at least 1,000), and the store notices of the chain's trust label (`info.trust.dataAvailability.notices`, such as `local files only (demo)` and `no independent store declared`; at most 8). The trust label shows the mode and the notices in plain words, and a file-only demo is never described as surviving the operators; without the field the page shows `UNSTATED`. |
| `cip113Vaults[]` | `{index, unit, vaultId, ordinal, backend, scriptHash (h), exitDelegateHash (e), address (the smart wallet), continuationFloor, maxInlineDatumBytes, shard, referenceScripts {vault, shard, delegate?}, deployment {plbHash, paramsPolicy, registryNodePolicy, paramsUtxoAt, registryUtxosAt, substandard, referenceScripts [], hookScriptHashes []}, approvedTuples [{dispatcher, issuanceLogic, transfer, thirdParty, keys, transferDelegate, thirdPartyDelegate, unfrackingDelegate}]}`. |

Naming rule: a script address a user transaction may pay is under a key ending in `address`. L1 locations that the
builder only reads (the CIP-113 params and registry) are named `...UtxoAt`. The anchor's pins are under `anchor`.

## Builder HTTP API

The API speaks JSON. CORS is open (`*`, for `GET`, `POST` and `OPTIONS`). There are no cookies and no
authentication. Request bodies are limited to 16 MiB. Discovery and builds run under a concurrency cap.

Errors have the form `{"error": {"code", "message"}}`:

| Status | Code | Meaning |
|---|---|---|
| 400 | `BAD_REQUEST` | The request is malformed. |
| 404 | `NOT_FOUND` | No such route. |
| 405 | `METHOD_NOT_ALLOWED` | Wrong method for the route. |
| 413 | `TOO_LARGE` | The body is over 16 MiB. |
| 422 | `REFUSED` | A builder refused. The message is its plain reason. |
| 422 | `SUBMIT_REJECTED` | L1 refused the transaction. The message is L1's reason. |
| 500 | `INTERNAL` | The builder failed. |
| 502 | `L1_UNAVAILABLE` | L1 could not be read. |
| 503 | `BUSY` | Too many requests at once. |

For a body over the limit, the server answers 413 on the declared `Content-Length` and closes the connection, so a
client still uploading the body may see the connection close before it reads the reply.

| Method, path | Body | Returns |
|---|---|---|
| `GET /api/manifest` | – | The manifest's fields, plus `builderVersion`, `trustLabel`, `dataAvailabilityLabel {mode, label, meaning, checkpointIntervalBlocks, notices?}`, `proofSources {snapshot, nodes, published, publishedStatus?}`, `l1 {networkId, tipSlot, tipTimeMs}`, `nodes`, `vaults [{kind, index?, unit, vaultId}]` (one entry per dedicated vault, open-vault lane and CIP-113 vault), `programmableLogicBaseScriptHash` (null without CIP-113), and `allowLists {scriptOutputAddresses, smartWalletPaymentScriptHashes, forcedInboxPolicyId, forcedInboxAddress, exitModeThreadAddress, withdrawalScriptHashes}`. The addresses are hex. |
| `GET /api/status` | – | `{mode, frozenHeight?, frozenRoot?, frozenAtMs?, anchor {height, root, postedAtMs, outpoint} \| null, exitModeTriggers, nowMs}`. In `NORMAL`, `exitModeTriggers` is `[{name: stale\|censored\|paused, satisfied, readyAtMs?, reason?}]`. Each evaluated pending forced request gets its own `censored` entry, which also carries `request` (the outpoint), `requestId`, `deadlineMs` and `recorded`. If more requests are pending than are evaluated, one more `censored` entry carries their count in `unevaluated` and has no `request`. In `EXIT`, `exitModeTriggers` is null. One request at a time computes the status. The builder serves the result for 10 s after the computation completes; while a refresh runs, other requests get the last completed status at once. |
| `POST /api/discover` | `{addresses: [hex], accountIds?: [hex], claimIds?: [hex], snapshot?: {...}}` | `{mode, height, root, proofSource {nodes, published, snapshot?}, accounts, exits}`. Each exit is `{id, kind, vault, amount, detail?, state: READY\|NOT_YET\|BLOCKED, readyAtMs?, reason?, signer, action}`. See **Amounts** below. `accountIds` and `claimIds` take at most 16 entries each: 28-byte and 32-byte hex. |
| `POST /api/build` | `{action, wallet: {utxos: [CIP-30 UTxO CBOR hex], changeAddress: hex}, snapshot?}` | `{unsignedTxCborHex, txId, fee, validFromSlot, ttlSlot, requiredSigners: [hex], expected: {payTo, value: {lovelace, assets: [{unit, quantity}]}} \| null, summary, inputTxs: [hex]}`. `inputTxs` is the CBOR of each distinct transaction that created a body input not in `wallet.utxos`, ordered by tx id (empty when every input is the wallet's). Each comes from the L1 API's `txs/{h}/cbor`; one the API does not serve is left out, and the page then warns that it could not verify that input. |
| `POST /api/submit` | `{signedTxCborHex}` | `{txId}`. The builder submits the transaction to L1. |
| `GET /api/tx/{txId}` | – | `{confirmed, slot?}` |

**Identity.** The builder derives the wallet's identity from its addresses:

- its payment keys and stake keys;
- the account ids those keys own: `WalletAuthorizer.accountId`, payment-key and stake-key kinds (ADR-059 D14a);
- the `accountIds` the user entered, for example after an owner rotation.

`accounts` reports each account with its credential kind. A stake-key account cannot fund a forced request from a
CIP-30 wallet, so its `forcedRequests` is `BLOCKED`.

**Discovery.** An exit is `READY` only when its build would not be refused for a reason knowable at discovery. Such
reasons are the mode, the proof source, the exit delay, anchoring, payment on L1 (the shard set is rebuilt from L1)
and the holder key. Deposits and forced requests that the builder finds on L1 are always listed. When no proof covers
them they are `BLOCKED`, with the reason.

- **Claims.** A claim is the wallet's when it pays one of the wallet's payment keys, or, for a CIP-113 vault's claim,
  the smart wallet of that vault's PLB owned by one of the wallet's payment or stake keys. The builder looks in the
  snapshot's claims and in a node's newest claims. It also reads each wallet account's withdrawals, following
  `nextBefore` for up to 10 pages. Each `claimIds` entry is looked up directly, in the snapshot and then the nodes,
  and is always listed. A snapshot serves an entered claim id by its saved proof alone, even when its `claims` index
  does not list the id; the claim's vault is then resolved from the leaf's vault id. An entered claim is `BLOCKED`,
  with the reason, when no source knows it, when it pays someone else, or when it is no longer reserved.
- **Lanes.** The builder probes the manifest's vaults and lanes, plus up to 64 more lanes: one for each token that the
  open vault holds on L1. Each lane's id follows the lane-id formula. A lane created after the manifest was exported
  is therefore found offline too, while the open vault holds its token (see **Limits**).
- **Censored requests.** The builder decodes every inbox entry. It looks up proofs for at most 50 of them: the
  wallet's own requests first, then the oldest. An `ENTER_EXIT_MODE` action with `trigger: "censored"` and any
  `request` outpoint is checked directly at build time, so the web app can submit a request that discovery did not
  evaluate.

**Amounts.** All quantities are decimal strings.

| kind | `amount` |
|---|---|
| `EXIT_CLAIM`, `BALANCE_EXIT` | `{unit, quantity, lovelace}`: the vault's unit and the proved quantity, and the lovelace paid with it. An entered claim id that no source knows has `null`. |
| `REFUND_*`, `FORCED_RELEASE` | `{unit, quantity, lovelace, assets: [{unit, quantity}]}`: the whole deposit output. |
| `FORCED_BURN` | `{unit: "lovelace", quantity, lovelace, assets: [{unit, quantity}]}`. `quantity` and `lovelace` are the request output's lovelace. `assets` lists every token it carries except the inbox token, which the burn destroys. |
| `ACCEPT_PROVED`, `CONSOLIDATE` | `null`. Maintenance pays nobody. `detail` counts what it acts on: `{deposits}` to accept, or `{outputs}` to consolidate. |
| `ENTER_EXIT_MODE` | `null` |

Every payout builder puts the payout at output 0. The wallet's change is a separate, later output.

| kind | mode | `action` fields (besides `kind`) | `signer` |
|---|---|---|---|
| `EXIT_CLAIM` | both | `vault`, `claimId` | none |
| `BALANCE_EXIT` | EXIT | `vault`, `holderAccountId`, `signerKeyHash`, `recipient` (the browser sets it; it is used as given) | holder key (payment or stake) |
| `REFUND_RELEASED` | NORMAL | `outpoint` | refund key |
| `REFUND_UNCREDITED`, `REFUND_ABSENT` | EXIT | `outpoint` | refund key |
| `ACCEPT_PROVED` | both | `vault` | none |
| `CONSOLIDATE` | EXIT | `vault`, `maxInputs` | none |
| `ENTER_EXIT_MODE` | NORMAL | `trigger` (`stale`, `censored` or `paused`), `request` (for `censored`) | none |
| `FORCED_WITHDRAW` | NORMAL | `accountId`, `vaultId`, `amount` (decimal or `ALL`), `recipient`, `requesterKeyHash` | requester |
| `FORCED_RELEASE` | NORMAL | `accountId`, `depositId`, `requesterKeyHash` | requester |
| `FORCED_BURN` | both | `requestId` | none |

**Funding.** The builder funds each transaction from a few of the wallet's lovelace-only, key-locked outputs, largest
first. Each one is resolved on L1. The builders take the fee, the collateral and any min-UTxO top-ups from them, and
send the change to `changeAddress`. A wallet that holds only token-carrying outputs is told to send itself plain ADA
first. A forced request is funded from outputs of the requester's own key.

## Limits

- **Exact-value refunds.** `RefundUncredited` and `RefundAbsent` (dedicated and CIP-113 vaults) pay back the
  deposit's exact value, with no lovelace top-up (ADR-059 D8g, ADR-061 D11). If today's min-UTxO for that output is
  higher than the deposit's lovelace, the refund cannot be built.
- **CIP-113 assets are issuer-controlled** (ADR-061, ADR-059 D8g §7). Every way out runs the issuer's transfer logic.
  While the issuer's substandard refuses the vault, through a freeze or a blacklist, no holder of that asset can
  leave by any path. Only the Yano X test substandard has an adapter in this release.
- **The open vault's exit delegate must be registered.** Exit-mode actions of the open vault withdraw the
  delegate's whole reward balance. The builder refuses them while the reward account is not registered.
- **Proof coverage.**
  - Without a node, the builder can prove only what the uploaded snapshot holds, and only at that snapshot's height
    and root.
  - A snapshot taken at an earlier anchor cannot serve exit mode unless that anchor is the one that was frozen.
  - The builder reads a node's claims newest first, bounded by `--claim-scan-limit`. It also reads up to 10 pages of
    each wallet account's withdrawals and any claim ids the user enters.
  - A snapshot serves a proof only at its own height and root, and only if the proof verifies. Otherwise a node's
    proof is used.
- **L1 API features.** The page proves each input the wallet did not report from the transaction that created it,
  which the builder reads from the L1 API's `txs/{h}/cbor` (Blockfrost serves it). A Yano node's `/api/v1/` does
  not serve it yet, nor does a Yaci Store with CBOR saving off (as on DevKit). Against them builds still go out, and
  the page shows a warning naming the inputs it could not verify; the user signs only after accepting it. Without `txs/{h}/utxos`, the shard sets cannot be rebuilt from L1, and an open-vault claim falls back to a
  node's committed claims.
- **A refund to an address outside the connected wallet.** A deposit's datum can name a refund signing key and a
  separate destination, for example a hot authorization key and a cold receive address. The page accepts a refund's
  output 0 only at an address of the connected wallet, so when the destination belongs to another wallet the refund
  cannot be approved here. Use the CLI (`gw refund-released`, `gw refund-uncredited`, `gw refund-absent`).
- **A deposit created as a collateral return.** A deposit that reached the vault as the collateral return of a
  phase-2-invalid transaction is not handled by the page, which reads only a source transaction's ordinary outputs.
  Use the CLI.
- **A lovelace-only lane created after the manifest export.** Offline, the builder finds a lane that the manifest
  does not list only by a token the open vault holds of it. A lane that holds only lovelace is therefore found only
  when the manifest lists it. Export the manifest together with each snapshot: it lists every lane. With a node, the
  lane resolves through the node's registry.
- **CIP-113 recovery material.** `gw frozen-snapshot` does not save a CIP-113 vault's proofs, and the stock drill
  cannot produce a combined manifest (see [Writing a manifest](#writing-a-manifest)). CIP-113 exits need a node, or
  a snapshot an operator made with the same proof keys.

## Web app

[`web/`](web) is a static Vite + React page. The builder jar serves it at `/`; it can also be built on its own
(`npm run build`) and its `dist/` hosted anywhere, with `builderUrl` naming a builder (the builder's API allows
CORS from any origin; run that builder with `--ui false` if it should serve only the API). It talks to one builder (`builderUrl` in
`exit-app.json`, or, when the site pins its manifest with `manifestPin`, `?builder=<url>` or the field on the page)
and to the user's CIP-30 wallet. See [`web/README.md`](web/README.md) for configuration and tests.

- **Connect.** The page lists the injected CIP-30 wallets and refuses one whose network id differs from the
  manifest's. It shows the deployment: chain, mode (`NORMAL`, or `EXIT` with the frozen height and time), the live
  anchor's age and each exit-mode trigger.
- **Snapshot.** Optionally load a saved snapshot file (`gw frozen-snapshot`). It stays in the browser's memory and is
  sent with every discovery and build. Account ids can be entered too, for example after an owner rotation, and up
  to 16 claim ids to look up directly.
- **Exits.** Discovery's cards, grouped by kind: amount (with every carried token), state (`READY`, `NOT_YET` with a
  countdown, `BLOCKED` with the reason) and an action button. "Help the vault" holds `ENTER_EXIT_MODE`,
  `ACCEPT_PROVED` and `CONSOLIDATE` (with their deposit or output counts), and takes a censored request's outpoint
  to enter exit mode for it. The forced panel posts a forced withdrawal (account, vault or lane, amount or ALL,
  recipient), requested by the key that owns the selected account (for an entered account, the key the user picks;
  a stake-key account cannot request from a CIP-30 wallet); a CIP-113 vault pays the requester's smart wallet. It
  offers each held deposit the builder found for a forced release, and lists old requests to burn.
- **Review.** Every action is built, then decoded and checked by the page before the wallet sees it. The review
  shows what you get, how your wallet changes, the fee, collateral at risk, the validity window, the signers, every
  output marked yours, a deployment script or unknown, and each rule's result. A refused transaction never reaches
  the wallet. After `signTx(tx, true)` the page adds only the wallet's key signatures, checks the id again and
  submits through the wallet, or through the builder if the wallet cannot. It then follows the transaction to
  confirmation.

The checks, by rule (`web/src/lib/txcheck.ts`; the builder is trusted for nothing of value):

| Rule | The page refuses |
|---|---|
| 1 Wallet value | independent of the card: the wallet's key addresses (outputs, not counting a payout's output 0) minus its inputs below −(fee + request deposit + 5 ADA of script top-ups), or any wallet token leaving |
| 2 Fee | a fee above the cap (10 ADA by default, never above 25 ADA) |
| 3 Collateral | collateral the wallet did not report, a collateral return to anything but a wallet key address, too much collateral at risk |
| 4 Payout | for a payout kind, output 0 not paying at least the card's amount and tokens (the build's `expected` only raises it) to a wallet key address, an address on the deployment's network whose payment credential is a wallet payment key (any stake credential), or the wallet's CIP-113 smart wallet under a pinned vault's PLB; for `BALANCE_EXIT`, output 0 not exactly the recipient the page chose (for a CIP-113 vault, the smart wallet under that vault's own PLB) |
| 5 Minting | any mint but one inbox token for a forced request, or burns of inbox tokens for `FORCED_BURN` |
| 6 Signers | signers other than the kind needs: none for `EXIT_CLAIM`, maintenance, `ENTER_EXIT_MODE` and `FORCED_BURN`; at most one wallet key for `BALANCE_EXIT` and `REFUND_*`; exactly the requester for a forced request |
| 7 Network, validity | another network, or a missing or past TTL |
| 8 Transaction id | an id other than blake2b-256 of the body |
| 9 Outputs | an output to anything but a wallet key address, a manifest script address, or (a payout's output 0 only) an address of a wallet payment key or the wallet's CIP-113 smart wallet under a pinned vault's PLB; a forced request pays only its inbox output and wallet key addresses |
| 10 Body | certificates, votes, proposals, treasury fields, auxiliary data, withdrawals not allow-listed, a pre-signed witness set |
| 11 Forced request | an inbox output that is not exactly one request token at the inbox, over 5 ADA, or whose datum differs from what you asked for |
| 12 Inputs | an input the wallet did not report without its spend redeemer, whose source transaction in `inputTxs` lacks its output index, or whose source output is not at a manifest script address or is at an address staked to one of the wallet's keys (a smart wallet; pin or no pin); for a forced request, any input the wallet did not report An input whose source transaction is missing (the L1 API does not serve `txs/{h}/cbor`) is shown as unverified, and signing needs the user to accept that warning. |

After signing, signatures by keys other than those of the spent wallet inputs and the required signers are refused.

### Against DevKit

With the builder running as above (port 8787), open `http://localhost:8787/`. To work on the page with hot reload:

```bash
cd examples/exit-app/web
npm ci
EXIT_BUILDER_URL=http://localhost:8787 npm run dev     # http://localhost:5189
```

Connect a CIP-30 wallet on the DevKit network. `e2e/live.spec.ts` drives the same page end to end against the live
builder, L1 and nodes, with a test-only wallet shim whose key stays in the test process. It is skipped unless its
environment is set:

```bash
EXIT_LIVE_BUILDER=http://localhost:8787 EXIT_E2E_SEED=$(GW_DIR=... GW_KEYSET=... gw seed user1) \
EXIT_LIVE_L1=http://localhost:7497/api/v1/ \
EXIT_LIVE_NODES=http://localhost:7496,http://localhost:7497,http://localhost:7498 \
EXIT_LIVE_WITHDRAW=<vaultId>:<amount> EXIT_LIVE_RELEASE=1 \
  npx playwright test e2e/live.spec.ts
```

Add `EXIT_E2E_BASE_URL=http://localhost:8787` to drive the page the builder jar serves instead of a Vite dev server,
and `EXIT_LIVE_BURN=<requestId>` to burn a request already resolved at the inbox.

It covers discovery, a forced withdrawal followed to `RESERVED` and `PAID` (or `EXIT_ONLY`) on every node and then
its burn, a forced release of a held deposit with its refund and burn, a build tampered in transit that the page
refuses before signing, and (`EXIT_LIVE_PAID_CLAIM=<claimId>`) a paid claim that is not offered as ready. It spends
the wallet's test ADA, so run it only on a devnet, with a drill wallet.
