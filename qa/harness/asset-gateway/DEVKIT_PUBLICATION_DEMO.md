# The data-availability drills (ADR-059 M4a criteria 12 to 16)

`devkit-exit-mode-demo.sh` runs these drills with `KIND=published` and `KIND=retention`; the drill steps live in
`publication-drills.sh`. They run on the same private Yano devnet L1 as the exit-mode drills
([`DEVKIT_EXIT_MODE_DEMO.md`](DEVKIT_EXIT_MODE_DEMO.md)), whose time advances on request: exit mode needs the 24 h
heartbeat timeout, and store cleanup needs its 7-day stability rule. They are for QA only, and every key is a fixed,
public devnet key. DevKit is not used.

| Kind | Mode | HTTP L/A/B/C | N2N L/A/B/C | Keyset | L1 metadata proxy | Other services |
|---|---|---|---|---|---|---|
| `published` | `published`, K = 1000 | 7570–7573 | 13870–13873 | `0xc0` | 7580 | Kubo 7590 (API) / 7591 (gateway); static HTTP 7587 (F5); exit app 7586 |
| `retention` | `member-retention`, receipts 365 days | 7575–7578 | 13875–13878 | `0xd0` | 7581 | — |

As in the exit-mode harness, **L** produces the L1, **A** proposes and anchors, **B** relays exits and **C** owns
settlement; the threshold is 2 of 3. App blocks are 250 ms apart, so the K = 1000 checkpoints come within minutes of
steady traffic.

## What the harness adds

- **Chain settings from the environment** (`gw args`, applied by `start_node`):
  - `GW_DA_MODE`, `GW_DA_K`, `GW_RECEIPTS_RETENTION`: the ledger's genesis settings
    (`machines.asset-payments.data-availability.*`, `receipts.retention`), identical on every member;
  - `GW_PUB_STORES` (or `GW_PUB_STORES_<NODE>` for one node): comma-separated store targets, `alias=file:<dir>`,
    `alias=file-url:<readBaseUrl>` (a read-only file target over HTTP) or `alias=ipfs:<apiUrl>|<gatewayUrl>`, each
    with optional `;<field>=<value>` target fields such as `independent=true`. They turn on
    `anchor.publication.enabled` with `anchor.publication.stores`; `GW_PUB_MIN_RETRIEVABLE` (default 2);
  - `EXTRA_APP_ARGS`: more `-D` settings for the next node start (the receipt drill's clock offset).
- **The published kind's stores:** `a` and `b` are `file` stores under `RUN/stores`, and `k` is an IPFS store on a
  local Kubo 0.9.1 started `--offline` in a fresh repository under `RUN/kubo` (`KUBO=<binary>`; the default is the
  binary inside IPFS Desktop, run with its own `IPFS_PATH`, never the user's repository), declared
  `independent=true`. `min-retrievable` is 2.
- **An L1 metadata source for a Yano devnet.** A Yano node's `/api/v1/` serves neither `txs/{h}/cbor` nor
  `txs/{h}/metadata/cbor`, which `gw publication` and the exit app's `--published` read the label-7015 pointers from
  (Yaci Store on DevKit serves `metadata/cbor`, but this L1 is not DevKit). `gw l1-proxy <port> <L's /api/v1/>
  <L's N2N>` forwards every request to L unchanged and answers `GET txs/{h}/metadata/cbor` itself: it finds the
  block through `txs/{h}`, fetches that block from L over node-to-node block fetch, and returns the transaction's
  metadata as Blockfrost rows (a single label's row carries the whole metadata map byte for byte). The readers check
  every object against the pointer they read and the rebuilt root against the anchor datum, so the proxy is trusted
  no further than L1. `GW_INDEXER` and the exit app's `--l1` point at it. `gw publication self-test` covers its rows.
- `gw pointer <tx>` decodes a transaction's pointer; `gw transfer-many` paces transfers (one block each);
  `gw cip30-wallet <user>` is the exit app's build-request wallet, so the exit app is driven headless through its API
  (`/api/discover`, `/api/build`, `gw sign-tx`, `/api/submit`); the exit app builder runs as
  `examples/exit-app/builder` `shadowJar` with `--ui false` (built with `-x bundleWeb -x buildWeb -x npmCi`).
- **`wallet-export/`**: `export.ts` runs the payments client's own proof saving (`buildSavedProofs` over
  `apiSources`, the code behind the "Exit proofs" panel and its Export button) headless and writes the same file;
  `build-export.sh` bundles it with the rolldown an installed payments client already has (offline).
- **A devnet clock offset for receipt retention.** Pruning follows app-block timestamps, and advancing L1 time does
  not move them. `yano.app-chain.consensus.devnet-clock-offset-ms` (framework, test-only) moves the clock the engine
  stamps and skew-checks blocks with; it is refused unless the L1 protocol magic is the devnet's 42, and every
  member must run the same offset.

## Run it

```bash
./gradlew :distribution:jvm:yanoXJvmDistZip -PskipSigning=true -x test
mkdir -p /tmp/pub-dist && unzip -q distribution/jvm/build/distributions/yano-x-jvm-*.zip -d /tmp/pub-dist
export DIST=$(ls -d /tmp/pub-dist/yano-x-jvm-*)
./gradlew :examples:exit-app-builder:shadowJar -x bundleWeb -x buildWeb -x npmCi
OUT=/tmp/pub-tool qa/harness/asset-gateway/build-tool.sh          # GW=/tmp/pub-tool/gw
cp examples/exit-app/builder/build/libs/yano-x-exit-app-builder-*-all.jar /tmp/pub-tool/exit-app.jar
(cd examples/payments-client && npm ci) && OUT=/tmp/pub-tool qa/harness/asset-gateway/wallet-export/build-export.sh
export GW=/tmp/pub-tool/gw
H=qa/harness/asset-gateway
KIND=published RUN=/tmp/pub-published $H/devkit-exit-mode-demo.sh start
for s in pub_prepare pub_traffic pub_verify pub_f1 pub_f2 pub_f3 pub_override pub_f5 \
         pub_handover_planned pub_handover_unplanned pub_handover_stores pub_discover pub_cleanup pub_exit_mode; do
  KIND=published RUN=/tmp/pub-published $H/devkit-exit-mode-demo.sh step $s
done
# NORMAL-mode exits from published data, on a composite (ADR-066) published chain whose relayer B is off, so the
# reserved claim is still there for the user's own Exit once 6 h of L1 time have passed:
export CHAIN=xm-published-2 GW_KEYSET=0xe0 GW_COMPOSITE=payments GW_B_RELAYS=false
KIND=published RUN=/tmp/pub-composite $H/devkit-exit-mode-demo.sh start
KIND=published RUN=/tmp/pub-composite $H/devkit-exit-mode-demo.sh step pub_prepare
TRAFFIC_TO=1150 KIND=published RUN=/tmp/pub-composite $H/devkit-exit-mode-demo.sh step pub_traffic
for s in pub_verify pub_forced_burn pub_advance pub_normal_exits pub_trigger_b; do   # or pub_exit_mode
  ADVANCE_S=25200 KIND=published RUN=/tmp/pub-composite $H/devkit-exit-mode-demo.sh step $s
done
unset CHAIN GW_KEYSET GW_COMPOSITE GW_B_RELAYS
KIND=retention RUN=/tmp/pub-retention $H/devkit-exit-mode-demo.sh start
for s in ret_prepare ret_exit ret_exits ret_prune; do
  KIND=retention RUN=/tmp/pub-retention $H/devkit-exit-mode-demo.sh step $s
done
```

`GW_COMPOSITE=<component id>` compiles the composite with the distribution's `yano.sh appchain bindings compile`
right after the deployment's scripts are published, as `devkit-composite-demo.sh` does. A pub_traffic step needs a
checkpoint attested before verify: traffic until `anchor.publication.attestedCheckpointHeight` is set.
A runner that waits for the anchor to catch up between steps must not wait before `pub_f2` (the outage of `pub_f1`
is still on) or after exit mode (every node is stopped). `pub_exit_accept` accepts the deposit `pub_normal_exits`
made, so it belongs on a chain that ran it. The handovers (`ANCHOR_NODE`, m4-lib.sh) end with A as the leader again.

Each step appends PASS/FAIL lines to `RUN/drill.log`. `stop` keeps the state (and stops Kubo and the proxy);
`reset` deletes `RUN`.

## Summary by ADR-059 criterion

| Criterion | Status | Where |
|---|---|---|
| (12) `published` drills | **Partial.** Passed: publication with byte-identical exports, co-signing, attested checkpoints, `gw publication verify`; offline discovery; NORMAL-mode claim `Exit`, proved `Accept` and forced burn from published data with every node API offline; trigger (b) under heartbeats during a store outage, then `BalanceExit` from the surviving store; two of three stores riding through one outage; the override at one store, then backfill; cleanup, then a restore through IPFS alone; exits in exit mode from published data; standalone and composite. Not drilled live: the stepwise catch-up past the 1 GiB step cap, slow verification with a pinned target (beyond the pinned targets anchored after each outage), an unattestable checkpoint. The mainnet refusal without an independent store cannot be reached on a devnet: the domain's mainnet network id and the devnet L1's magic 42 disagree, so G12 refuses first (now logged with its reason). | Round 2, rounds 1 |
| (13) leader handovers | **Partial.** Passed: planned (A → B), unplanned (B killed, A promoted, B fenced), and a standby writing to stores the members do not read (F9). Not drilled: a handover during a pending membership handoff (below). | Round 2 |
| (14) network gate | **Passed** against the pinned RustFS 1.0.0-beta.9 and Kubo 0.42.0 images (below). | Round 2, `xm-gate-1` |
| (15) `member-retention` | **Passed.** | Round 1, `xm-retention-1` |
| (16) receipts | **Passed.** | Round 1, `xm-retention-1` |

Durable evidence (each run's `drill.log`, step logs and JSON): `/Users/satya/work/bloxbean/yano-x-drill-evidence/m4a/`
(`round1-*`, `round2-*`, `round2-mainnet-probe`).

## Round 2 record (2026-12-02)

ZIP `yano-x-jvm-0.1.0-pre6.zip` built from `feat/m4a-drills` at `3137e281a` (sha256 `ea47c906…f8cb44cf`), with the
round-2 fixes up to the startup-refusal log; Yano `0.1.0-pre20-9370f5a-SNAPSHOT`. Harness scripts at `cfacd4f46`. The
later retry-reason fix (`431a4bdea`) is not in this ZIP, so these runs' members still alternate their PENDING reason
between "read back from 1 of 2" and "read-back in progress (last: …)" on retries.

### `published`, chain `xm-published-3` (standalone, rerun end to end)

Bootstrap `73604ee8…`; checkpoints 1028 and 2041 attested (`94499bc8…`, `fd938f5d…`).

| Drill | Result | Evidence |
|---|---|---|
| (12) published, byte-identical, verified | PASS | Stores `a` and `b` hold the same 41 objects; B and C's own exports equal the leader's; `gw publication verify` from `a`, `b` and from the IPFS gateway alone rebuild height 2201 from checkpoint `8d2c36dc…` (2041). |
| F1 | PASS | Anchored height stays 2201 for 320 s; heartbeats (`anchorUpdatedAtMs` 1796204540000 → 1796204779000); `rootAgeMs` 272,962; the new withdrawal waits. |
| F2 | PASS | The pinned target 2202 anchored 246 s after recovery; the waiting claim `PAID` (`db5456bf…`). |
| F3 | PASS | Kubo down: 2225 → 2230. |
| F4 (override, backfill) | PASS | Override on A only: B and C `lastPendingReason: "read back from 1 of 2 stores (unreadable: k, a)"`; on B too: 2254 → 2261 from store `b`; reduced-guarantee notice; after recovery backfill clears it and IPFS alone rebuilds 2261. |
| F5 (D4) | PASS | Members cut off for 360 s: `"read back from 0 of 2 stores (unreadable: b, a)"`, no advance, heartbeats continue (1796206041000 → 1796206311000); signed 124 s after the server returned (2298 → 2305). |
| (13) F7 planned A → B | PASS | No `pendingHandoffMembers`; A restarted with `anchor.enabled=false`, then B with it: B anchors 2305 → 2312 (its change set read back from 2 stores), `stableAnchoredHeight` 2312; B's `backfillPending` false, `attestedCheckpointHeight` 2041, 0 mismatches; `verify` rebuilds 2312 from checkpoint 2041 and 12 change sets. |
| (13) F7 unplanned | PASS | B (the leader) killed with `kill -9`; A promoted and anchors 2312 → 2313 with C's signature; B restarted fenced (`leader: false`); `verify` rebuilds 2313. |
| (13) F9 standby writing elsewhere | PASS | C made leader writing only to stores `x`, `y`, with A and B not mirroring: C publishes (14 change sets land in `x`), A and B answer PENDING `"read back from 0 of 2 stores (unreadable: b, k, a)"`, no advance for 180 s. C corrected to `a`, `b`, `k`: 2313 → 2326; handover back to A: 2326 → 2327; `verify` rebuilds 2327 (15 change sets); backfill and attestation consistent. No publication doctor exists; the members' `lastPendingReason` is what flags it. |
| (12) offline discovery | PASS | Every operator stopped: the exit app lists `RESERVED` claim `644c1d23…`, not `PAID` claim `3d0aa6ac…`; discovery now reports `proofSource {nodes: false, published: true}`. |
| (12) cleanup, then IPFS alone | PASS | Refused before 7 days; after 605,000 s keeps 2041 and 1028, deletes change sets (52 → 31 per store); the cleaned stores and IPFS alone (55 objects) rebuild 2328. |
| (12) exit mode, BalanceExit from published data | PASS | `EnterExitMode(stale)` `21ee2e99…`, frozen 2328; user5's `BalanceExit` `0a94d7b0…` built by the exit app from published data, every operator offline; `verify` matches the frozen root; cleanup refuses in exit mode. |

### `published`, chain `xm-published-4` (composite, relayer B off)

Bootstrap `b6a9df59…`; checkpoint 1031 attested (`cecef361…`).

| Drill | Result | Evidence |
|---|---|---|
| (12) published on a composite | PASS | Stores `a` and `b` hold the same 26 objects; B and C 24 witnesses each, 0 refusals; `verify` from `a`, `b` (1157) and IPFS alone (1213) from checkpoint `2b3e60d0…`. |
| (12) forced burn from published data | PASS | user1's forced request `c1b1baca…` recorded `RESERVED` at 1214 and anchored (1217); every operator stopped; the exit app lists `FORCED_BURN` `READY` (1,814,510 lovelace) and builds the burn `34954666…`, path `RECORDED`: the request's lovelace back to user1. |
| (12) NORMAL-mode claim `Exit` and proved `Accept` | PASS | 7 h of L1 time later, every node offline: the `Exit` of `RESERVED` claim (`77c3600c…`) and the proved `Accept` of user6's deposit (`9bf1769e…`) from published data. |
| (12) trigger (b) under heartbeats during a store outage, then `BalanceExit` | PASS | Stores `a` and `k` down; user2's forced request `ae6c6221…` recorded in committed state at 1224, anchored height stays 1222. 24 h 10 min of L1 time with every member running: heartbeats keep the anchor fresh (`anchorUpdatedAtMs` 1796229760000 → 1796316838000, `rootAgeMs` 86,960,000). `EnterExitMode(censored)` `870c6358…` freezes the published root 1222 (`bab6ad22…`). Every operator stopped: the exit app, reading store `b` alone, rebuilds the frozen root (checkpoint plus 7 change sets) and builds user3's `BalanceExit` `5734df81…`. |

### The network gate, criterion (14): chain `xm-gate-1`

Images (pulled and started by the coordinator; this run only stopped and started them for the outage step):
`rustfs/rustfs:1.0.0-beta.9@sha256:f75d0bca6ca322c4e59f7125f73dd9ab709b22f71396a42c95bce7f74c99e53b` (container
`m4a-rustfs`, S3 API `127.0.0.1:19100`) and
`ipfs/kubo:v0.42.0@sha256:8907cb0cc1ad5798f6bb1bb1341a800990c268e021cedfa317e8aa1a33864214` (container `m4a-kubo`,
`daemon --offline`, RPC `127.0.0.1:15101`, gateway `127.0.0.1:18181`). ZIP built at `2db69a3e7` (sha256
`ce1ec6eb…3c2f174c`).

**Setup.** Bucket `yano-publication` created with the AWS SDK of the S3 connector's bundle (`S3Setup.java` in the
evidence), path-style, credentials read from the coordinator's files and never printed; a bucket policy grants
anonymous `s3:GetObject` on `yano-publication/*` only, so `read-base-url=http://127.0.0.1:19100/yano-publication/`
serves the published keys anonymously, as an exit app or auditor reads them. Stores: `r` (s3 on RustFS, credential
files, `independent=true`), `k` (ipfs on Kubo 0.42.0, `independent=true`) and `a` (file); `min-retrievable` 2; K = 1000.
`KUBO_EXTERNAL=1` keeps the harness away from a Kubo it did not start.

| Step | Result | Evidence |
|---|---|---|
| Publish, verify, co-sign | PASS | Bootstrap `d6a68543…`. Every node reports `storeUp {r, k, a}` all true; 0 failed writes to `r` or `k` on any node; B and C 22 witnesses each, 0 refusals. |
| Checkpoint attested, parts present | PASS | Checkpoint 1028 attested by `8e444c0f…`; its manifest (537 B) and part 0 (404,101 B) are in RustFS byte for byte. |
| Rebuild from each store alone | PASS | From RustFS alone (anonymous reads), from Kubo 0.42.0's gateway alone (by the CIDs L1 names) and from `a` alone: height 1221 from checkpoint `5b39522c…` plus 3 change sets, `matchesL1Datum`, 42 disclosed entries. |
| CID golden vectors | PASS | Streamed through the real ipfs store (`add?cid-version=1&raw-leaves=true&chunker=size-1048576&hash=sha2-256&pin=true`, POST): 0 B, 1 B, 1 MiB, 1 MiB+1, 174 MiB (182,452,224 B), 174 MiB+1 and 1 GiB+1. Kubo 0.42.0 and Kubo 0.9.1 (a local offline daemon, same program) each report exactly the golden CID, which equals the in-house CID, for every size; every object up to 174 MiB+1 reads back through each gateway byte for byte. Adds of 1 GiB+1: 7.2 s on 0.42.0, 3.6 s on 0.9.1. No fallback to Kubo-reported CIDs is needed. |
| POST-only RPC | PASS | On both versions `GET /api/v0/{version,add,pin/add}` answers 405 and `POST /api/v0/version` 200. |
| Outage of RustFS, recovery | PASS | `docker stop m4a-rustfs`: anchoring continues on `k` and `a` (1263 → 1271), `storeUp.r` false. After `docker start`: the store is up, backfill done, and RustFS alone rebuilds 1284 (7 change sets after the checkpoint, including those written during the outage). The outage was short enough that the leader's backfill pass had not yet flagged the independent store as lagging. |
| Outage of Kubo, recovery | PASS | `docker stop m4a-kubo`: 1284 → 1294 on `r` and `a`; `independentStoreLagging` true and the trust label shows the reduced-guarantee notice. After `docker start`: backfill done, the notice cleared, and RustFS, Kubo and `a` each alone rebuild 1312 (10 change sets). B and C: 28 witnesses each, 0 refusals. |

### Mainnet refusal (criterion 12)

A member of `xm-published-3` restarted with `domain.address-network-id=1` now logs why it refuses:
`asset-payments refuses to start: … the domain's network (…address-network-id=1) and the L1 this node follows
(protocol magic 42) disagree on mainnet`. On a devnet L1 this G12 check always comes first, so the independent-store
rule for mainnet co-signers cannot be reached live; `AssetPaymentsCoSignerStartupTest` and the data-availability tests
cover it.

### A handover during a pending membership handoff (F8): not drilled

The payments harness deploys a static member set (`yano.app-chain.members`, no `membership.mode=governed` or
`membership.anchor-handoff`), and both are chain settings fixed at genesis. Drilling F8 needs a new deployment with
governed membership and anchor handoff, governance-signed member changes driven through the harness (it has none for
payments chains), and a check that the gateway's scripts and the payments ledger accept the anchor's new signer set.
That is a harness extension, not a rerun.

## Round 1 record (2026-12-02)

Distribution and tools built from `feat/m4a-drills` (Yano `0.1.0-pre20-9370f5a-SNAPSHOT`): the fixes listed under
**Bugs found** were in place for every PASS below except where a line says otherwise. Evidence: each run's
`RUN/drill.log` (PASS/FAIL lines with the samples), `RUN/node-*.log`, and the JSON files named below. Lines in a
`drill.log` marked "void" or "aborted" record a harness mistake that was fixed before the step was rerun.

### `published`, chain `xm-published-1` (standalone)

K = 1000; stores `a`, `b` (file) and `k` (IPFS, Kubo 0.9.1 offline, `independent=true`); `min-retrievable` 2.
Anchor bootstrap `2f492b57…`.

| Drill | Result | Evidence |
|---|---|---|
| (12) published and byte-identical | PASS | 37 change sets, 2 checkpoint manifests and 2 parts in each of `a` and `b`, byte for byte the same (41 common objects at P3); members B and C's own exports equal the leader's (each member's signature also requires its own export's hash to equal the pointer's). The leader logs `change set 0..1 (1498 bytes) published and read back from 2 stores`. |
| (12) members verify and co-sign; pointer on L1 | PASS | B and C each sent 36 witnesses with 0 refusals (37 PENDING answers while their own export ran). The first advance `5c298b3b…` carries `{contentHash cd9b4684…, size 1498, cid 01551220 0f7bb16c…, baseRoot 00…00}` under label 7015, read through `gw l1-proxy` (`gw pointer`). |
| (12) checkpoint attested on L1 | PASS | Checkpoints at heights 1071 and 2031, attested by `50229fa3…` and `79035b2e…`; the latter's pointer carries `attestation {root d529da3d…, manifestHash fe31bee9…, size 542, cid 01551220 e9ff315d…}`. |
| (12) `gw publication verify` | PASS | From stores `a`, `b`: target 2164, rebuilt from attested checkpoint `d529da3d…` (height 2031) plus 2 change sets, `matchesL1Datum`, 42 disclosed entries. From the IPFS gateway alone (by the CIDs L1 names): target 2210, 3 change sets, `matchesL1Datum`. |
| (12) offline discovery | PASS | Every operator stopped (NORMAL mode). The exit app (no node, `--published file:stores/a`) rebuilt height 2433 from checkpoint `d529da3d…` and 22 change sets; for user2 it lists the `RESERVED` claim `89ad20d8…` (`NOT_YET`: exit delay), and for user1 it does not list the `PAID` claim `8353f82f…` (paid in `9255505c…`). |
| (12) disclosed set covers exits | PASS | In exit mode, with every operator stopped, the exit app built from published data alone: user5's `BalanceExit` `93b9f3f3…` (17,997,600 USDM; one vault input) and user6's proved `Accept` `a9250646…` of a `CREDITED` deposit the stopped owner never accepted. The NORMAL-mode claim `Exit` and proved `Accept` are on `xm-published-2` below (on this chain the relayer B paid the never-batched claim once its exit delay passed, and the exit app's first proved `Accept` hit the wall-clock bug below). |
| F1: two of three stores down, two required | PASS | Store `a` unreadable (`chmod 000`) and Kubo stopped. Over 320 s: anchored height stays 2321 (no non-heartbeat advance; the leader's target 2354 `FAILED`, `read back from 1 of 2 required stores (unreadable: a, k)`); heartbeats continue (`anchorUpdatedAtMs` 1796198154000 → 1796198394000); `rootAgeMs` reaches 234,869; user4's withdrawal claim `c7c7802d…` stays `RESERVED` above the anchored height; `backfillPending` and `independentStoreLagging` true. |
| F2: recovery | PASS | The pinned target 2354 anchored 156 s after the stores returned (the leader's publication backoff had reached its 5-minute cap during the outage); the waiting claim was then `PAID` (`486c9f31…`). |
| F3: one of three down | PASS | Kubo alone stopped: anchored 2361 → 2385, `storeUp.k` false. |
| F4: the override, then backfill | PASS | Same outage. Override on the leader A only: members B and C answer PENDING, and their status shows `lastPendingReason: "read back from 1 of 2 stores (unreadable: k, a)"` with `lastPendingTargetHeight` 2389. Override on B too: 2387 → 2389 anchored from store `b` alone (`ddf1ee44…`, pointer size 1489), B's `overriddenSignatures` 2 and its WARN `signing anchor target 2389 under the publication override`; C stays PENDING. A's trust label: `reduced guarantee: an independent store lacks recent change sets until backfill completes`. After recovery and `DELETE` of both overrides, backfill ran: `backfillPending` and `independentStoreLagging` false, the notice is gone, and the IPFS store alone rebuilds the anchored root (19 change sets after the checkpoint). |
| F5 (D4): members cannot read, the leader can | PASS | B and C restarted reading `a` and `b` only through a local static HTTP server (read-only `file` targets with `read-base-url`); they verify (2424 → 2426), and B logs the demo warning `every publication store of this node is a local file store`. Server stopped: B answers PENDING, `lastPendingReason: "read back from 0 of 2 stores (unreadable: b, a)"`, retried with backoff, while the leader's `storeUp` stays all true; no advance. Heartbeat `7877e7c1…` (height 2426) was co-signed by B while B still answered PENDING for target 2433. Server back: target 2433 anchored (`d1816518…`) 242 s later, B's reads served at 16:16:56. The drill's first 240-s window ended before the anchor was due in L1 time, so its heartbeat line printed FAIL; the window is now 360 s. The cached-VERIFIED half of D4 is covered by `AnchorPublicationGateTest` (a member that verified signs again with a store down). |
| (12) cleanup, then a restore through IPFS alone | PASS | Dry run before 7 days refused: `the newest kept checkpoint (height 2031) has been L1-stable for 0 h, less than 7 days`. L1 time advanced 605,000 s (the leader kept heartbeating; nobody entered exit mode). Dry run: keeps 2031 and 1071, lists 40 objects; `--yes` deleted 20 change sets from each file store (57 → 37); the cleaned stores still rebuild the anchored root from checkpoint 2031 (23 change sets). `gw publication fetch` from the IPFS gateway alone copied 61 objects, 0 missing, and verified the anchored root. In exit mode: `cleanup refuses: the domain is in exit mode (on L1)`. |
| (12) exit mode: a BalanceExit from published data | PASS | Every operator stopped; L1 time advanced 24 h + 10 min; `EnterExitMode(stale)` `45d3566b…`, frozen height 2439, root `fe0d1b7b…`. The exit app (`--published file:stores/a`, no node) rebuilt the frozen root from checkpoint `d529da3d…` and 24 change sets and built user5's `BalanceExit` `93b9f3f3…`, signed by user5 and submitted through its API. `gw publication verify --checkpoint-interval 1000`: `matchesL1Datum` and `matchesFrozenRoot`. |
| (12) forced burn, trigger (b) during an outage, 1 GiB step cap, slow verification, unattestable checkpoint, handovers (13) | SKIPPED | Not in this run. The unit and integration suites cover the gate rules (G1 step cap, D1, G8); the network-free live drills above do not. |
| (12) mainnet domain without an independent store | NOT CONCLUSIVE | A member restarted with `address-network-id=1` refused to start (`PLUGIN_ACTIVATION_FAILED` from `asset-payments`) both without and with an independent target: the devnet deployment (testnet addresses, magic 42) cannot form a valid mainnet domain, and the refusal reason is not logged. `AssetPaymentsCoSignerStartupTest` covers the rule. |

### `published`, chain `xm-published-2` (composite, relayer B off)

The payments ledger as component `payments` of a declarative composite (`GW_COMPOSITE=payments`; the node reports
state machine `declarative-composite`, and the payments trust view reports `published`, K = 1000). Same stores and
`min-retrievable`. Anchor bootstrap `905bfe54…`.

| Drill | Result | Evidence |
|---|---|---|
| (12) published on a composite | PASS | Stores `a` and `b` hold the same 22 objects; B and C sent 19 witnesses each, 0 refusals; checkpoint 1064 attested by `a2922d59…`; `gw publication verify` from `a`, `b` and from the IPFS gateway alone rebuild height 1118 from checkpoint `80abd1f5…` (`matchesL1Datum`). |
| (12) NORMAL-mode claim `Exit` and proved `Accept` from published data, every node offline | PASS | L1 time advanced 7 h (past the 6 h exit delay). Owner C stopped, user6 deposited (`CREDITED`), then A and B stopped. The exit app (no node; `--published file:stores/b` and the IPFS gateway) rebuilt height 1163 from checkpoint `80abd1f5…` and 3 change sets and built, for user2, the `Exit` of `RESERVED` claim `169a5aa0…` (`a619dc5d…`, NORMAL mode) and, for user6, the proved `Accept` of its own deposit (`0de7e975…`); both on L1 (blocks 1072 and 1076). |
| (12) exit mode on a composite | PASS | 24 h 10 min advanced; `EnterExitMode(stale)` `5367f9d1…`, frozen height 1163; the exit app built user5's `BalanceExit` `705d5fd3…` (20,000,000 USDM) from published data; `gw publication verify` matches the frozen root; cleanup refuses in exit mode. |

### `retention`, chain `xm-retention-1` (standalone)

`member-retention`, `receipts.retention=365`.

| Drill | Result | Evidence |
|---|---|---|
| (16) receipt proved under the L1 anchor | PASS | user3's transfer `e168ecc4…` (height 19): `gw receipt` → `proofValid`, `rootL1Matched`, `verified`. |
| (15) one member organization serves proofs | PASS | Exit mode by trigger (a) (`54d71e15…`, frozen height 23, root `0b7a863d…`) after every operator stopped and 24 h 10 min of L1 time. With only A running, user3's ADA `BalanceExit` `23c9a3bc…` from A's proofs. |
| (15) saved proofs only, Accept then BalanceExit | PASS | Before the freeze, owner C stopped: user2's deposit `4de71253…#0` stayed `CREDITED`, and user2 (10 USDM) and user3 (9 USDM) paid user1, so user1's 29 USDM exceeded the vault's 20 USDM of accepted custody. B stopped (no quorum), and the payments client's own proof saving (`wallet-export`, `buildSavedProofs`) saved user1's set at the anchored height 23, which became the frozen height: 5 proofs, including user2's deposit record. With A, B and C stopped: `balance-exit` before accepting is refused (`the vault's accepted custody does not cover this balance`); `accept-proved` from user1's saved set accepted user2's output (`d5f1a0f6…`); `balance-exit` from the saved set paid 29,000,000 USDM (`5bc7a919…`, three vault inputs, user2's among them). |
| (15) deposit refund from saved proofs (R12) | PASS | user12 (never registered) deposited 2.5 USDM → `UNCREDITED`; its saved set (2 proofs) refunded it with every operator stopped (`7131bcc4…`). |
| (16) retention pruning by app-block time | PASS | A, B and C restarted with `consensus.devnet-clock-offset-ms=31622400000` (366 days). The next block (height 26) is stamped 1827820315687, a year and a day ahead of the wall clock, and pruned the year-old leaves in exit mode (G9). user3's receipt: by id `found: false, status: NOT_INDEXED`; by its saved height 19 and ordinal 0, HTTP 410 `PRUNED` ("a saved proof still verifies against its own anchor"). `~ox/root/19` is `ABSENT` at the tip and still `PRESENT` at the frozen height 23. A `forever` chain keeps no queue: `~ox/queue-meta` is absent on `xm-published-1` and present on `xm-retention-1`. |

### Bugs found and fixed

| Commit | Found by | Fix |
|---|---|---|
| `fix(cardano): reaching min-retrievable stops the wait, not a slower store's write` | The leader logged `publication write to store 'k' failed` on every advance and showed `storeUp.k=false` with Kubo healthy | Once the fast `file` stores counted toward `min-retrievable`, `StatePublicationWorker.publish` cancelled the Kubo `add` in flight, so the third store (here the independent one) got its copy only from backfill and mirrors, and a false store-unreachable alert stood on every advance. The quorum now ends the wait only; the deadline still cancels. Test: `AnchorPublicationGateTest.reachingTheQuorumDoesNotCancelASlowerStoresWrite`. After the fix, `storeUp.k` stays true and no write fails. |
| `fix(exit-app): judge time by the L1 tip where it is ahead of this machine's clock` | P6 on the time-advanced L1: the exit app's proved `Accept` was refused by L1 | The builder took "now" for validity windows, exit delays and trigger readiness from the wall clock, so its window ended 600,000 slots before the L1 tip. It now uses the L1 tip's time where that is ahead (a machine clock behind L1 fails the same way). Test: `L1ClockTest`. |
| `feat(cardano): the anchor status shows a member's standing publication-check PENDING reason` (requested) | The PENDING reason naming unreadable stores was DEBUG-only | `anchor.publication.lastPendingReason`, `lastPendingTargetHeight`, `lastPendingSinceMs`; INFO log when the reason changes; cleared by the next SIGN or REFUSED. Test: `theStatusShowsTheLatestPendingReasonUntilTheMemberSigns`. Used in F4 and F5. |
| `feat(framework): a devnet-only app-block clock offset…` and `fix(framework): the devnet clock offset is consensus.devnet-clock-offset-ms` | Drill F12 needs app-block time past a year | Added `yano.app-chain.consensus.devnet-clock-offset-ms` (design §10.3 names `devnet.clock-offset-ms`, but the runtime forwards only known namespaces, so the first run had no effect). Test: `DevnetClockOffsetTest`. |

| Round 2: `fix(exit-app): discovery reports published data as proofSource.published, not as nodes` | Round 1 observation | A source says whether nodes and whether published data answer; discovery reports both. Test: `PublishedStateTest`. Seen live on `xm-published-3` and `-4`. |
| Round 2: `fix(cardano): a member's first read-back reports "read-back in progress", not "0 of N"` and `…a member's read-back retry keeps its standing PENDING reason` | Coordinator (P7-6); then the round-2 run | Until a read-back finishes the reason is "read-back in progress"; retries keep the last count (the run showed the reason alternating and `lastPendingSinceMs` resetting). Test: `whileTheFirstReadBackRunsTheReasonIsReadBackInProgress`. |
| Round 2: `fix(framework): the devnet clock offset is refused under the standalone operating profile` | Coordinator (P7-3) | Test: `DevnetClockOffsetTest`. |
| Round 2: `fix(asset-payments): a data-availability startup refusal logs its reason` | Round 1's inconclusive mainnet probe | The host logs only the error type; `init` now logs the refusal's message. |
| Round 2: `fix(cardano): the override WARN names the override's end in ms` | Round 1 observation | — |
| Round 2: `qa(asset-gateway): an exit-app build that never confirms fails the drill` (P7-4) | Coordinator | `exit_build_submit` prints `UNCONFIRMED` and returns 1. |

Harness defects found by the runs and fixed in the harness commits: Kubo was stopped through its wrapper's pid
(now by its listening port), F1 picked the wrong claim, and the exit app's jar was replaced under a running builder.

### Observations

- (Fixed in round 2) the exit app's discovery reported published data as `proofSource.nodes`, and the override WARN
  printed `OptionalLong[…]`.
- `gw publication verify` falls back to K = 86,400 when no node answers the trust view; pass
  `--checkpoint-interval` when every node is offline (it then still rebuilds, from the bootstrap, if the change sets
  are there).
- A Yano node's `txs/{h}/utxos` lists no reference inputs and `/api/v1/` serves no transaction CBOR or metadata;
  `gw l1-proxy` fills both for the drills (Yaci Store on DevKit serves `txs/{h}/metadata/cbor`).

### What remains

- **Not drilled live:** the stepwise catch-up past the 1 GiB step cap (F13); slow verification with a pinned target
  (F6, beyond the targets pinned across each outage); an unattestable checkpoint delaying anchoring; a handover during
  a pending membership handoff (F8, above).
