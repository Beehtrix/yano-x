---
title: "Grow and change your application"
description: "The new member finalizes blocks with the others, and no chain was reset."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/deployment/add-chain.md"
---
- **Goal:** add or remove a member of a running application, follow a chain
  from a read-only node, recover from a lost key, host another application on
  the same nodes, and upgrade a node.
- **Before you start:** a live application from
  [Set up an application](/deployment/configure/), with every existing operator able to
  run one command on their own node.
- **Time:** a few minutes per operator; each change waits for the chain to
  make about ten blocks.
- **Outcome:** the new member finalizes blocks with the others, and no chain
  was reset.

Members are fixed at seal, but a `governed` application (the default) can
change them later. Every existing operator runs `approve` once; it does the
whole quorum-safe procedure on every chain of the application.

<!-- illustration: member-change -->
1. **Request.** The new operator runs `request supply.chain` and sends the
   card to every existing operator.
2. **Approve.** Each existing operator runs `approve dave.member` once, in any
   order.
3. **Raise the threshold.** If the new member count needs it, `approve` first
   raises the threshold and waits until that is active.
4. **Add.** It then adds the member and waits until that is active.
5. **Restart.** It adds the new peer to the operator's node and restarts the
   node once.
6. **Join and start.** The new operator runs `join supply.chain` and `start`;
   the node catches up.
<!-- /illustration -->

## Add a member

The new operator, dave, needs the same Yano X release and the sealed
`supply.chain` file. On his machine:

```bash
./yano.sh appchain request supply.chain
```

> **✓ You should see** `✓ Wrote ./dave.member  (key id ee22fe112c2e69cb, …)`
> and `Next: send dave.member to the existing operators`.

Each existing operator, with their node running, then runs:

```bash
./yano.sh appchain approve dave.member
```

> **✓ You should see**
>
> ```text
> Adding dave (key ee22fe112c2e69cb, 127.0.0.1:15450) to supply
> orders: first raising the threshold from 2 to 3 (4 members)
> orders: waiting for threshold 3 (it activates once enough operators approve and each chain makes 10 more blocks)
> ✓ orders: dave is a member
> Restarting this node to connect to dave …
> ```

Check the key id against the one dave reads out to you before you approve.

- **Why the threshold rises.** Two of three is a majority; two of four is not.
  So while a three-member application grows, it runs at three of four for a
  while, and one offline member stops it. `approve` refuses to raise the
  threshold unless enough members are online.
- **Why it waits.** A change activates ten blocks after enough operators
  approve, and a chain only makes blocks when it has messages. On an idle
  chain running `ordered-log` (the `audit-log` recipe), `kv-registry`
  (`owned-registry`), or the stock `approvals` machine, `approve` offers to send
  small heartbeat messages (`--heartbeat` in scripts); on an ordered log each
  one is a permanent entry. Other chains need ordinary traffic.
- **Safe to run again.** If `approve` is interrupted or times out, run it
  again: it skips what is done and reports what is still waiting.
  Approvals expire after 600 blocks.

When every operator has approved, dave joins and starts:

```bash
./yano.sh appchain join supply.chain
./yano.sh appchain start
./yano.sh appchain status supply
```

`join` says `you join later as dave`.

> **✓ You should see** four members online and `members agree` for every
> chain.

## Follow a chain without joining it

A node can follow a `governed` application without being a member. There is no
separate observer role: it is a node that has made a card and joined, but that
nobody has approved. It keeps a full copy of the chain and answers reads, and
it does not vote, so it never counts toward the threshold.

Use the same Yano X release and the sealed `supply.chain` file, with ports not
used by another node on that machine:

```bash
./yano.sh appchain request supply.chain --name erin --host 127.0.0.1 \
  --node-port 15341 --http-port 9195
./yano.sh appchain join supply.chain
./yano.sh appchain start
```

Do not send `erin.member` to the operators. To check that the observer has the
same chain, compare its height and state root with a member's (use each node's
HTTP port):

```bash
curl -fsS http://127.0.0.1:9195/api/v1/app-chain/chains/orders/status \
  | jq '{tipHeight, stateRoot, memberActiveForNextBlock}'
```

> **✓ You should see** the member's `tipHeight` and `stateRoot`, with
> `memberActiveForNextBlock` set to `false`.

Submitting through the observer is refused with HTTP `503`:

```json
{"error":"This node is not an active member of app-chain 'orders'; it follows the chain and cannot submit, govern, cancel effects or sign snapshots"}
```

This `503` does not clear with time, so applications must submit through a
member and must not retry this refusal.

Keep these points in mind:

- **Nothing approves an observer.** Anyone with the sealed file and access to a
  member's node port can follow the chain and read its full history. Restrict
  who can reach those ports if the chain's data is private.
- **`status` is written for a joining member.** On the observer it shows the
  `Starting` step, `waiting for approval`, and a `Next:` line that suggests
  `approve`. Those are expected. Its member list holds the sealed members and
  the observer itself, so it omits later members and its `members online` count
  is not the chain's. The `members 4, 3 signatures` part of the chain line does
  come from the chain. Members do not list the observer in their own `status`.
- **It reads from the sealed peers.** The observer connects to the addresses in
  the sealed file, and to any you set with `join --peer`, so at least one of
  them must stay reachable for it to keep following.
- **Static membership is not supported.** `join` refuses an application that
  uses `static` membership.

To make the observer a member later, send `erin.member` to every operator and
follow [Add a member](#add-a-member). Keep `yano-node/secrets/member.key`,
because the card is tied to that key.

## Remove a member

Each remaining operator runs:

```bash
./yano.sh appchain approve --remove carol
```

`approve` lowers the threshold if needed, removes carol on every chain, drops
her as a peer, and restarts the operator's node once. It lowers the threshold
only when the old one would be unsafe, so it does not return to the sealed
policy: after growing to four members (three signatures) and removing one, the
chain runs at three of three, and one offline member stops it. `status` shows
the current `members N, T signatures`. With `sequencing:
fixed` (the default) the lead cannot be removed: the runtime refuses to
remove the fixed proposer. An application sealed with `sequencing: rotating`
has no fixed proposer, so its lead can be removed like any other member
(on a devnet the lead's node still produces the Cardano devnet).

## Recover from a lost key

If carol loses her node directory, **remove her first, then add her again**:

1. The other operators each run `approve --remove carol`. The chain keeps
   finalizing without her.
2. Carol makes a fresh node directory and runs `request supply.chain` under a
   **new name**, for example `--name carol-2`, which creates a new key and
   card. The sealed roster keeps the name `carol` for her old key, so
   `request` refuses to reuse it.
3. The others run `approve carol-2.member`; carol runs `join supply.chain` and
   `start`.

Adding first would raise the threshold to a level the lost key can never help
reach. With fixed sequencing the lead's key is the exception: losing it
means sealing a new application, so the lead must back up their node
directory.

## Host another application on the same node

An operator can run several applications on one node. Each one is a separate
setup: the coordinator runs `new` and `seal` for it, and each operator runs
`request` and `join` with the new files. Keep each application's files in a
folder of its own: the coordinator creates the draft with `new documents
--output documents-app`, and each operator runs `request` with `--output
<folder>`, so the new cards neither overwrite nor mix with the first
application's cards. In an existing node directory, `request` reuses your
member key and addresses. Adding a chain to a running node
still needs a stop and start:

```bash
./yano.sh appchain join documents.chain
./yano.sh appchain stop
./yano.sh appchain start
```

`join` refuses a chain id the node already runs, and node-wide settings that
differ from those of the applications it already hosts. On a devnet, the
applications on one node must share the same lead.

A chain's state machines are fixed at its genesis. To add a new chain to an
existing application, seal a new application with the same operators.

## Upgrade Yano X on a node

`start` checks the plugin bundles against the ones the node accepted at
`join`. After installing a newer Yano X release, it refuses with
`Plugin bundles changed since this node joined supply`. Agree the upgrade with
the other operators first, then accept the new bundles:

```bash
./yano.sh appchain join supply.chain --accept-bundles
./yano.sh appchain start
```

`join --accept-bundles` lists the changed bundles and records the new set.
Once every node runs again, the `Plugins:` line of `status` must show the same
catalog fingerprint on every member.
Changing what a state machine computes is a consensus change, not a rolling
upgrade; see [consensus rules](/plugins/consensus-rules/#evolving-a-live-chain).

## Change an address

A peer's address is outside the chain fingerprint, so it can change without a
new chain. If bob moves, each other operator runs:

```bash
./yano.sh appchain join supply.chain --peer bob=node-b.example:13337
./yano.sh appchain stop && ./yano.sh appchain start
```

## Troubleshooting

| You see | What it means and what to do |
|---|---|
| `This node must be running; run  yano.sh appchain start  first` | `approve` talks to your own node. Start it first. |
| `orders: only 2 members are online with their active key, but the new threshold needs 3; bring the others online first so the chain cannot stall` | Ask the offline operators to start their nodes, then run `approve` again. |
| `orders: still waiting for …` and exit code 3 | The chain has not made enough blocks yet, or other operators have not approved. Send traffic, or run again later. |
| `dave.member was made for another application (invite …)` | The card was made for a different `.chain`. Ask dave to run `request supply.chain`. |
| `The sealed roster of supply already lists carol` from `request` | A replacement node cannot reuse a sealed name. Remove the old member, then request under a new name such as `carol-2`. |
| `This node is not an active member of app-chain 'orders'; it follows the chain and cannot submit, govern, cancel effects or sign snapshots` (HTTP `503`) | This node is an [observer](#follow-a-chain-without-joining-it), a member that was removed, or a member added by governance that has not yet caught up to the block that adds it. Submit through a member, or wait for catch-up. |
| `alice is the fixed proposer of orders; the runtime refuses to remove it.` | With fixed sequencing the lead cannot be removed. Losing the lead's key means sealing a new application. |

**Next:** [run your node on a server](/deployment/operators/).
