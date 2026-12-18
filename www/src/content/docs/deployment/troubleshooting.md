---
title: "Troubleshooting"
description: "Symptoms you are likely to meet when you run an app ledger, what causes them, and how to fix them. Commands assume an extracted yano-x-jvm-<version>.zip…"
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/site/deployment-troubleshooting.md"
---
Symptoms you are likely to meet when you run an app ledger, what causes them,
and how to fix them. Commands assume an extracted `yano-x-jvm-<version>.zip`
and a node set up with the [setup commands](/deployment/configure/). Each
command takes the node directory as `--node-dir` (default `./yano-node`;
`./yano.sh appchain try` puts its nodes in `appchain-try/<name>/yano-node`).
The showcase wraps the same commands as `./showcase.sh <command> --instance <name>`.

Start with these two:

```bash
./yano.sh appchain status --node-dir yano-node   # members online, per-chain height, agreement, anchoring
tail -n 60 yano-node/logs/node.log               # the last lines of this node's log; tail -f follows it
```

Each node's `GET /api/v1/app-chain/chains/{chainId}/status` reports its role,
tip height, state root, pending pool size, peers, and whether it is `stalled`.

## A port is busy

| Symptom | Cause | Fix |
|---|---|---|
| `start` says `Port N is already in use by another program` | A node's HTTP and node ports are fixed when `request` makes its key, and another program holds one of them. | Stop whatever holds the port, or set the node up again with other ports: a new `--node-dir` and `request --http-port <port> --node-port <port>`. |
| `try` used ports other than 8080 and 13337 | `try` gives each node the first free ports from 8080 (HTTP) and 13337 (node), so it skipped ports in use. | Use the ports in the `request` commands it printed, or read one back: `jq -r .httpPort appchain-try/alice/yano-node/node.json`. |
| The showcase fails on port 7070 | The showcase always passes its ports explicitly, defaulting to 7070 and 13337. | Start the instance with free ranges, for example `--http-base 7170 --server-base 9170`. The instance remembers them. |
| `This node is already running` | The node is already up. | Use it, or `./yano.sh appchain stop --node-dir <dir>` first. |

## Accepted, but not final yet

| Symptom | Cause | Fix |
|---|---|---|
| `POST …/messages` returned 202, but `GET …/messages/{id}` answers 404 `No finalized message with id …` | 202 only means one member queued the message. It is final once a block containing it is. | Poll until the lookup returns a height, as in [Configure](/deployment/configure/), and then read the application's result. |
| It never becomes final | Too few members are connected to reach the threshold, or the leader cannot complete rounds. | Check `./yano.sh appchain status` (members online) and the logs. A round that times out moves to the next leader automatically. |
| The message disappeared | Pending messages live in memory. A message expires from the pool after its TTL (10 minutes by default), and one that no other member had received is lost if its member restarts. | Check that it was not finalized, then submit it again. |
| Final, but nothing changed | The command broke a business rule when the block ran: a deterministic no-op on every member. | Read the result, fix the cause, and submit a new message. |

## Members disagree: MISMATCH

`./yano.sh appchain status` prints one line per chain with `members agree` or
`MISMATCH`. `MISMATCH` means the members report different genesis identities
for the chain. It also warns `members report different state roots at height N`
when two members report different roots at the same height. Members at
different heights are not compared, and members that do not answer are
skipped. In the showcase, `./showcase.sh verify all --instance <name>` waits
until every node reports the same tip height and root.

| Cause | How to tell | Fix |
|---|---|---|
| A member joined a different sealed file | `MISMATCH` on the chain's line, and the warning `members report different genesis identities; one of them joined a different sealed file` | Every member must join the same sealed `.chain` file. Compare the chain fingerprint on the first line of each member's `status`. |
| No node reports the chain | The chain is in the configuration file but not hosted, or no node is ready yet | See "A chain is missing" below. |
| A member computes a different root | Its log shows `Proposal state-root mismatch at height … — rejecting`; the member stops voting and stalls | The state machine is not deterministic, or members run different code or configuration. Compare each member's `pluginCatalogFingerprint` from its chain `identity` endpoint; for an application set up with the setup CLI, `./yano.sh appchain status <app>` also flags a member with a different genesis identity, and its `Plugins:` line shows this node's catalog fingerprint for the members to compare. See [Determinism rules](/concepts/determinism-rules/). |

## A chain is missing

| Symptom | Cause | Fix |
|---|---|---|
| `404 {"error":"Unknown app chain: <chainId>"}` | The node does not host that chain id. | Check the spelling: `./yano.sh appchain status` lists the chains of the application this node joined. To host another application's chains on this node, see [Host another application on the same node](/deployment/add-chain/#host-another-application-on-the-same-node). |
| `400 … app chains are hosted — use /app-chain/chains/{chainId}/...` | A route without a chain id was used on a node that hosts several chains. | Use the chain-scoped route `/api/v1/app-chain/chains/{chainId}/…`. |
| `503 App chain is not enabled on this node` | The node hosts no app ledger. | On a joined node, run `./yano.sh appchain join <app>.chain`. On a hand-configured node, add a chain to the node's configuration. |
| The node runs, but status shows `role: follower` and `memberActiveForNextBlock: false`, and the log warns `… is not in the genesis member list (yano.app-chain.members)` | The node's member key is not in the member list, so the node only follows the chain: it never proposes or votes. | On a joined node, the generated `config/consensus.yaml` and `config/node.yaml` say "do not edit": re-run `./yano.sh appchain join <app>.chain` instead of editing them. On a hand-configured node, fix `yano.app-chain.members` or the node's `signing-key`. |
| The node does not start: `… is not selected (available: […])` | The configured `state-machine` id does not match any loaded state machine. | On a joined node, install exactly the sealed plugin bundles in the distribution's `plugins/`; do not edit the generated configuration. On a hand-configured node, fix the id or install the plugin bundle. |
| The node does not start: `Retained state-commitment profile, fingerprint, or genesis id is incompatible` | The ledger on disk belongs to another identity. | Restore the original identity settings. Do not reset retained data; see [Chain identity](/concepts/chain-identity/). |
| The node does not start: `consensus quorums do not intersect in an honest member` | The threshold is too low for the member count and fault bound. | Choose a threshold `t` with `2t − n > f` and `t ≤ n − f`. See [Keys and trust](/concepts/trust-model/#how-many-members-can-fail). |

## HTTP 429 or 503 on submit

| Symptom | Cause | Fix |
|---|---|---|
| `429 … pending pool is full (10000 messages) — retry later` | The member's pending pool is full, 10,000 messages by default. Inbound gossip is dropped and counted too. | Retry with backoff. Raise `pool.max-messages` for the chain (it must be at least `block.max-messages`), or drain faster with a shorter `block.interval-ms` or a larger `block.max-messages`. |
| `429 … pending pool is at its local submission limit (7500 of 10000 messages) — retry later` | The pool holds `pool.local-submit-limit-percent` (75% by default) of its capacity. The rest is kept for relayed copies of other members' messages. | Retry with backoff. The same remedies as a full pool apply; lower the share only if relayed copies are being dropped (`drops.pool_full`). |
| `503 Submissions are paused (admin)` | An operator paused submissions. | Resume them with the privileged `/admin/resume` route. |
| `400` with a code | The state machine refused the command at admission. | Fix the command; nothing was queued. |

## A membership change is refused

| Symptom | Cause | Fix |
|---|---|---|
| `400` with `MEMBERSHIP_QUORUM_INVALID` from `admin/members/add`, `admin/members/remove`, or `admin/threshold`; the message lists the thresholds that would work | The change would leave a `t`-of-`n` that cannot certify blocks: every epoch needs `2t − n > f` and `t ≤ n − f`, where `f` is `consensus.max-byzantine-members` (default 0). Adding a member keeps the current threshold, so 2-of-3 plus one member would be 2-of-4. | Governed mode: change the threshold first, wait until status reports it in `membershipActiveThreshold`, then retry. Static mode: pass the threshold with the change, for example `{"publicKey":"...","threshold":3}`. For an application set up with the setup commands, `./yano.sh appchain approve` raises the threshold first for you, for example from 2-of-3 to 3-of-4. |
| A static-membership node does not start; the start fails with `consensus quorums do not intersect in an honest member` or `consensus threshold must be within membership` | The node's stored membership epoch cannot certify blocks (for example 2-of-4). Earlier builds applied static admin changes without the quorum check. Startup builds the next height's consensus context from that epoch. | Restore the member from a snapshot (user guide §14.6). To avoid this, check `GET admin/members` on every running node before stopping it and fix an invalid `t`-of-`n` with `admin/threshold` while the node runs. |
| `approve` says `No threshold suits both 1 and 2 members` | No threshold certifies both one and two members with `f = 0`. | Set the application up with more members instead. |

## A member is stalled

A member stalls when a peer is ahead and it has made no progress for 60 seconds.
Its log shows `App chain '<id>' appears stalled: local tip …, best peer tip …`,
the node raises `AppChainStalledEvent`, its status shows `stalled`, the
`yano.appchain.stalled` gauge is 1, and the `appchain` health group reports it.

| Cause | Fix |
|---|---|
| It cannot apply certified blocks because it computes a different state root | Look for `Catch-up block state-root mismatch` or `Proposal state-root mismatch` in its log. Fix the non-determinism, or deploy the same plugins and configuration as the other members (compare each node's `pluginCatalogFingerprint` from its chain `identity` endpoint), then restart it. |
| It cannot reach its peers | Check connectivity and the peer list; catch-up resumes on its own once a peer is reachable. |
| Its own view of Cardano is behind | Catch-up pauses until the block's Cardano reference is within its view; let its Cardano node sync. On a node set up with the setup CLI, the `Cardano:` line of `./yano.sh appchain status` shows `syncing: about N hours behind` until it is `up to date`. |
| It is far behind after a long outage | Let catch-up run, or restore a recent [snapshot](/concepts/recovery/#snapshots) and let it catch up the rest. |

Restarting a member is safe: finalized history is immutable and vote locks are
persisted. Never delete `appchain-chainstate/` to "fix" a stall; deleting
`appchain-indexers/` only rebuilds read indexes. See
[Restart, catch-up and snapshots](/concepts/recovery/).
