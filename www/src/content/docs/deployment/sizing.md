---
title: "Sizing and performance"
description: "To tune a node or add another chain. - Read first: set up an application. The settings named here are in the node-local tuning table."
editUrl: "https://github.com/bloxbean/yano-x/edit/main/docs/appchain/deployment/sizing.md"
---
- **Goal:** choose node sizes, know what one app ledger sustains, and know when
  to tune a node or add another chain.
- **Read first:** [set up an application](/deployment/configure/). The settings named here
  are in the
  [node-local tuning table](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#71-node-local-tuning).

Every figure on this page is a measurement under stated conditions, not a
promise. Your throughput depends on the state machine, the message size, the
members' hardware and the network between them. Measure your own load before
you commit to a figure.

## The reference setup

Unless a row says otherwise, every measurement below used:

| | |
|---|---|
| Members | 3 member nodes, each on its own virtual machine |
| JVM heap | `-Xmx2g` |
| MPF node cache | the default, 256 MiB (`state.mpf-node-cache.max-bytes` unset) |
| Proposals | compact (ADR-070), the only format |
| Build | the integration build of the payments and throughput work, December 2026 |

## Measured throughput

### Payments (`asset-payments`)

| Scenario | Result | Conditions |
|---|---|---|
| **Aged chain, 30-minute soaks** | 600/s and 800/s hold solidly: p95 submit-to-final 0.41 s and 0.61 s | chain already holding 6–8 million payments |
| Aged chain, 1,000/s | Holds, at the edge: p95 up to 1.43 s | same chain, 30-minute soak |
| Fresh chain | Up to about 1,400/s | empty state at the start of the run |
| 5 members, threshold 3 of 5 | 960/s sustained; the last good step was 1,088/s | 5 member nodes |
| WAN, step-up | Offered 1,200/s, finalized 1,097/s (fixed proposer); 1,000/s, finalized 943/s (rotating) | 3 members on 2 VMs, a 200 ms round trip inside every quorum (threshold 3 of 3) |
| WAN, 15-minute soaks | 1,200/s (fixed) and 1,000/s (rotating) did **not** hold | as above |
| WAN, sustained | **800/s**: 99.7 % finalized over 15 minutes, no rejections, p95 5.5–6.9 s | as above, rotating proposer |

**Recommended sustained figure: 800 payments/s** for one payments ledger at the
reference setup. It is the highest rate that held with margin on an aged chain.
Treat 1,000/s as the edge, not a planning figure.

A fresh chain is faster than an aged one because its state trie is shallow and
fits the node cache. Plan with the aged-chain figures: every chain that runs
for a while becomes one.

### Ordered log (`ordered-log`)

| Scenario | Result | Conditions |
|---|---|---|
| Fresh chain, sustained | About 3,000 messages/s | reference setup |

The ordered log does far less work per message than the payments ledger,
which is why it goes faster.

## Storage

A payments ledger uses about **6.2 KB per payment on each node**. This was
measured **unpruned**: proof pruning off, every version of the state trie kept,
and every block body kept. Treat it as the unpruned figure for this setup, not
a bound: a larger state uses more per payment.

Each ledger's write-ahead log stays at about 512 MiB at most (the store
flushes once it passes that). Every member
stores its own copy, so add up the members' disks for the whole application.

### How storage tiers change disk use

Each node's storage tier
([configuration reference](/reference/configuration/#storage-tiers))
decides how much history it keeps:

- `archive`, the default, keeps trie versions only in a window behind the tip
  (2,000 heights by default), plus anchored versions, so the trie no longer
  grows with every update, only with the live state. The trie history it no
  longer keeps was about 8.4 KB per payment on the 250-million-payment
  benchmark's archive node (ADR-076 §1.1). It keeps
  every block body, message id and outcome record, so that history still
  grows. It also queues each block's state write record for the state history
  archive: about 425 B per payment raw in the same M0 measurement, and about
  197 B once sealed into the archive's ZSTD chunks (ADR-076 §1.3a). The queue is
  bounded by `storage.history.queue-max-mb` (default 16,384 MiB). The archive
  directory also holds folded snapshots of the whole state, each about the live
  state's size compressed, `snapshot-keep` (default 2) of them plus the newest
  verified one and its base, and the oldest one when the archive does not
  start at height 1. With `storage.history.stores` and a
  `local-retention`, segments every store holds leave the local disk once a
  snapshot above them is verified; without stores the archive only grows.
  `appchain history` needs scratch disk for
  the snapshots it materializes as tries (about the live state's size each,
  `--bases`, default 2); it holds one chunk (at most 16 MiB, or one larger
  record) in memory at a time.
- `prune-proofs` keeps the same, with a 10,000-height default window and no
  write records.
- `prune-history` also keeps block bodies, message ids and outcome records only
  for `retention.keep-blocks` below the last anchored height.

A scaled-down local run measured the difference between keeping every trie
version and `prune-history`:
300,000 payments in 3,000 blocks of 100, a trie window of 300 heights,
`keep-blocks` 300, a 2 GB heap and the default node cache.

| | Every trie version kept | `prune-history` |
|---|---:|---:|
| MPF trie nodes at the end | 956.4 MB, growing linearly | 106.5 MB, about flat from height 600 on |
| MPF trie nodes per payment | 2,983 B | 353 B |
| Disk per payment, whole store | 4,510 B | 1,411 B |
| Blocks | 100.9 MB | 39.0 MB |
| Outcome records and lookup | 48.6 MB | 22.0 MB |

`archive` and `prune-proofs` bound the trie the same way, but keep every
block. Their whole-store figures, and the full-size runs at 250 million
payments, are not recorded yet. The whole-store figure includes the
write-ahead log and files waiting for compaction, so it moves in a sawtooth.
The pruning passes cost time too: a pass took 16 to 44 seconds in a
500,000-payment run with a 100-height window.

## What limits throughput

**Per-message execution.** The leader builds a block by executing its
messages, and every other member executes the same block again before it
votes. The two happen one after the other, so roughly:

> throughput ≈ 1 / (2 × per-message execution time)

**Large blocks under overload.** When more arrives than the chain finalizes,
blocks grow, and per-message execution grows with them. It measured about
0.25 ms per payment in steady small blocks, and 0.7–0.9 ms in blocks of
3,000–4,000 messages. A proposer cap (`block.proposer-max-messages`, for
example 3,000) keeps blocks smaller on a LAN; leave it unset on a WAN.

**WAN round trips.** Every block needs two rounds of votes. With a 200 ms round
trip in every quorum, the round trips set a floor on the block time, so each
block must carry more messages to keep the same rate. Compact proposals keep
the leader's upload small, and proposing on commit (`block.propose-on-commit`,
on by default) removes the wait for the next tick.

**Garbage collection on ingress nodes.** With a 2 GB heap, the nodes that
accept client submissions spend noticeably more time in garbage collection
above about 1,000 payments/s. Give ingress nodes a larger heap if you plan to
run near that rate.

**State size.** As the state grows, the trie gets deeper and more reads miss
the node cache. Watch `stateCommitment.mpfNodeCache` in the chain status; raise
`state.mpf-node-cache.max-bytes`, and the heap with it, when the recent hit rate
falls.

## Node sizes (to be confirmed)

These tiers are a starting point. They are **to be confirmed** by further
measurement.

| Tier | vCPU | RAM | JVM heap | Notes |
|---|---|---|---|---|
| Minimum | 2 | 4 GB | 2 GB | Default node cache; serial execution |
| Recommended | 4 | 8 GB | 2–4 GB | SSD storage |
| High | 8 or more | 16 GB or more | 4–8 GB | Raise the node cache; consider `execution.parallel.threads` |

`yano.sh appchain start` sets no heap limit, so set one:
`JAVA_OPTS=-Xmx2g ./yano.sh appchain start`. The
[tuning table](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#71-node-local-tuning) says how
under systemd.

## Worked example: 250 million payments a month

1. **Average rate.** 250,000,000 payments ÷ (30 days × 86,400 s) ≈ **96
   payments/s** on average.
2. **Peaks.** Traffic is not flat. Peaks of up to about 5–6 times the average
   (480–580/s) fit one payments ledger, inside the 800/s sustained figure.
   Peaks beyond that need more than one chain: split the accounts across
   several payments ledgers, each with its own members and limits.
3. **Nodes.** The recommended tier above, with the reference 2 GB heap or more.
4. **Storage.** At the unpruned figure, 250 million × 6.2 KB ≈ 1.55 TB per
   node per month. Every tier prunes trie versions, so no node keeps that
   figure: run most nodes in `prune-proofs` or `prune-history`, and keep an
   `archive` node for the full block history.
   The full-size run per tier is not recorded yet, so measure before you
   commit to a disk figure.

## How to measure your own load

- The [first tutorial](/tutorials/01-first-app-chain/#a-run-a-small-ordered-log-load-test)
  runs a small `ordered-log` load test with the bundled load driver and
  explains its submit and finalize rates.
- Each chain's `status` and the metrics at `/q/metrics` give the tip height,
  pool size, compact-proposal counters (`sequencer.compactProposals`) and the
  node cache. See the user guide's
  [metrics section](https://github.com/bloxbean/yano-x/blob/main/docs/APP_CHAIN_USER_GUIDE.md#144-metrics--health).
- Record the inputs with every result: hardware, heap, members and threshold,
  network round trip, build, settings, load shape and duration.

Earlier studies, kept for their method and now superseded by this page:
[the DevKit throughput pilot](https://github.com/bloxbean/yano-x/blob/main/qa/harness/asset-gateway/DEVKIT_THROUGHPUT_PILOT.md)
and [the November 2026 throughput study](https://github.com/bloxbean/yano-x/blob/main/perf-test/RESULTS-2026-11-25.md).
