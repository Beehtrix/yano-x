# Anchor leader handover and store incidents

This runbook is for operators of an `asset-payments` app ledger with script anchoring (anchor profile v2) and an
escape hatch (ADR-059 D8g). One member, the **anchor leader** (`yano.app-chain.anchor.enabled=true`), builds every
anchor advance and heartbeat on Cardano; the other members co-sign. If no advance or heartbeat lands for
`forced.heartbeat-timeout-ms`, anyone can put the domain into exit mode, which is terminal. The leader is therefore
custody-relevant for liveness, and losing it must be handled within a known time.

The runbook covers handing the leader role to a **standby** member, store outages in `published` mode, the
publication override, backfill, store cleanup, and what to monitor. Publication itself is described in
[State publication and data availability](STATE_PUBLICATION.md).

Yano is pre-release. The procedures below follow ADR-059 D8g §1 and §7 and the code; the live handover and store
drills (ADR-059 §8, M4a criteria 12 and 13) have not been run yet.

## By mode

| Mode | What a handover involves |
|---|---|
| `published` | Everything below, including the store steps, the override, backfill and cleanup. |
| `member-retention` | Anchoring only. Also check that the standby either does not prune proofs or prunes with `state.proof-pruning.l1-stable-anchor-floor=true` (it refuses to start otherwise). |
| `none` | Anchoring only. |

## Standby prerequisites

Check these on the standby (B) before you need it:

1. **The pinned anchor identity.** B has the same `anchor-profile.*` settings as the leader, including the pinned
   identity, and has adopted the anchor (its status shows `anchor.identityPinned: true`).
2. **A funded fee wallet.** B's `anchor.signing-key` names a wallet with enough ADA for many anchors. Every member
   with a UTxO storage filter (`yano.filters.utxo.enabled=true`) must admit B's wallet address or payment credential
   in `yano.filters.utxo.addresses` or `yano.filters.utxo.payment-credentials`. A member that cannot resolve B's fee
   input refuses to co-sign with `lastCosignRefusalKind: unresolvable-input`.
3. **In `published`: stores the members read.** B has write settings (`access-key-file`/`secret-key-file`, or
   `api-url`, or `directory`) for at least `min-retrievable` of the stores the members name in their own
   `anchor.publication.stores`, with the same `read-base-url` or `gateway-url`, counted by distinct `target-id`. A
   standby that writes elsewhere publishes data the members never find: they stay PENDING and B anchors nothing but
   heartbeats. B also follows the same L1 network as the domain: a co-signer whose L1 protocol magic disagrees with
   the domain's network on mainnet refuses to start.
4. **The same cadence.** B has the leader's `anchor.every-blocks` and `anchor.max-interval-minutes`.
5. **For asset gateway chains:** B has the same `machines.asset-payments.forced.*` settings, and the anchor floor on
   if it prunes. In `published`, B's `anchor.max-interval-minutes` plus both publication timeouts must stay within a
   tenth of the smaller exit-mode timeout; B refuses to start as leader otherwise.

There is no automated check of this list yet; go through it by hand.

## Bootstrap checklist

Heartbeats start only once the anchor height is at least 1. The first advance after bootstrap must land well within
`forced.heartbeat-timeout-ms`. Deposits wait for it anyway. In `published`, the first advance's change set is the
whole published state, so check that it published (`anchor.publication.lastPublishedMs` on the leader) and that the
members signed it.

## Planned handover (A to B)

1. No membership handoff is pending: the anchor status of A shows no `pendingHandoffMembers`.
2. B is healthy: its L1 tip is current, its UTxO view holds the anchor output and B's fee wallet, and its co-sign
   status shows no recent refusal. In `published`, B's last read-backs succeeded (`anchor.publication.storeUp` all
   `true` on B) and B can write to the stores the members read.
3. On A: set `yano.app-chain.anchor.enabled=false` and restart. Wait until A's last advance is visible on L1 (B's
   `anchor.lastAnchoredHeight` and `anchor.anchorUpdatedAtMs` match A's last round), or 120 s.
4. On B: set `yano.app-chain.anchor.enabled=true` with its `anchor.signing-key`, and restart.
5. Check that an advance from B is L1-stable (`anchor.stableAnchoredHeight` moves) and that the members' refusal and
   publication fields are clear.
6. If A is leaving the consortium, hand over first, then remove A by governance.

## Unplanned handover

- **U1.** Confirm that A is down, not slow: its node, its L1 view and its last anchor time. A slow leader that comes
  back next to a new one wastes rounds and fees: both race for the same anchor output.
- **U2.** Fence A so it cannot restart as leader: stop its service, and set `anchor.enabled=false` in its
  configuration before anyone restarts it.
- **U3.** Promote B, as in steps 4 and 5 above.
- **U4.** A pending membership handoff stays pending and is carried by B. Remove no member early.
- **U5.** If A's last advance was in flight, B's first round fails or waits; B retries after that transaction lands
  or expires (`anchor.validity-slots`).
- **U6.** Keep A at `anchor.enabled=false` until a planned handover back.
- **U7.** The settlement owner (`effects.executors.asset-settlement.owner=true`) is a separate role. Move it
  separately if A held it; a new owner whose fee wallet `gateway role` has just created does not wait, so stop A and
  wait until its last submission has landed or expired before promoting B; an owner restarted with an existing fee
  wallet waits out its own last submission (its startup grace).

## Store outages

In `published` mode, a member signs an advance only after reading its change set back from `min-retrievable`
distinct stores. When too few stores answer:

- **Only heartbeats land.** The leader keeps one pinned target until it publishes; it never anchors an unpublished
  root. Heartbeats need no stores, so the anchor stays fresh and exit-mode trigger (a) does not fire. Each failed
  attempt logs `publication of anchor target <h> failed (...); heartbeats continue`.
- **New withdrawals wait.** Settlement pays only claims at or below the anchored height, so the anchored height
  stops and so do new payouts. Deposits are accepted only at an anchored height too.
- **Root age grows.** The anchor's `updatedAtMs` keeps moving, but the anchored height does not. Every member's
  `anchor.rootAgeMs` grows; that is the signal to page on, not anchor age.
- **Trigger (b) is the residual risk.** If a user's forced withdrawal request waits behind the stale root for about
  `forced.deadline-ms`, anyone can enter exit mode. That freezes a published root, so exits still work, but the
  domain ends.
- **After recovery** the leader anchors its pinned target. If the change set from the anchored root to the tip is
  over 1 GiB, it anchors a lower height first and catches up in steps (`targetCatchUp: true` in the status). A 3-day
  backlog at 200M payments a month takes about 5 steps.

Members whose stores are down see the same: they answer PENDING (no signature) and retry with a backoff from 30 s to
5 min, each read bounded by `verify-timeout-ms`. The PENDING reason names the store aliases the member could not
read, for example `read back from 1 of 2 stores (unreadable: b)`; before the member's first read-back finishes it is
`read-back in progress`. The member logs it at INFO whenever it changes and shows it in its own status as
`anchor.publication.lastPendingReason`, with `lastPendingTargetHeight` and `lastPendingSinceMs`, until its next
signature or refusal. A member never signs bytes it has not read back, and never refuses bytes that match its own.

**Act on the outage, in this order:** fix the store; or relocate (O1 below); or, if neither is possible in time,
coordinate the override.

### The paused root

A store outage can also keep a `PAUSED` domain status anchored after the members have resumed the domain. If the
anchored status is still `PAUSED` `maxPauseMs` after the pause began, anyone can enter exit mode through trigger (c).
The leader handles this by targeting the resume height first, the smallest advance that clears the pause, before
catching up further (within the 1 GiB step cap). It still needs publication to anchor it.

Every member reports the case: `anchor.anchoredPausedWhileCommittedActive` is `true` when the domain status in the
state at the anchored height is `PAUSED` and the committed status is `ACTIVE` with a `sinceHeight` above the anchored
height. It is a mandatory page. It is only ever `true` in `published` mode, the only mode with a resume-height target.
Treat it as urgent: use the override if the stores cannot be fixed before `maxPauseMs`.

## The override (`published`)

The override lowers **one member's** `min-retrievable` to 1 for a limited time. It is never 0: the member still
compares the pointer with its own change set and still reads the bytes back from one store. It is per member,
persisted in the node's ledger metadata (it survives a restart), and expires by itself.

```bash
# Set: untilMs is epoch milliseconds, at most 24 h ahead of this node's clock; reason is 1-256 characters.
UNTIL=$(( ($(date +%s) + 6 * 3600) * 1000 ))
curl -s -X POST "$NODE/app-chain/chains/$CHAIN/admin/anchor/publication-override" \
  -H "X-API-Key: $ADMIN_KEY" -H 'Content-Type: application/json' \
  -d "{\"untilMs\": $UNTIL, \"reason\": \"INC-1234: store b unreachable\"}"
# -> {"chainId": "...", "overrideUntilMs": ...}

# End it early
curl -s -X DELETE "$NODE/app-chain/chains/$CHAIN/admin/anchor/publication-override" -H "X-API-Key: $ADMIN_KEY"
# -> {"chainId": "...", "overrideWasActive": true}
```

`$NODE` is the node's `/api/v1` base and `$ADMIN_KEY` an unscoped full API key. A node without
`anchor.publication.enabled=true` answers 409. An `untilMs` that is not within the next 24 hours, or a missing
reason, is 400. A new `POST` replaces the earlier override. While it is active, the status shows `overrideActive`,
`overrideUntilMs`, `overrideReason` and `effectiveMinRetrievable: 1`, each overridden signature logs a warning, and
`overriddenSignatures` counts them.

**Coordination.** The override is useful only when enough members set it, and every one of them lowers the data
guarantee. Run it as an incident:

- **O1.** Prefer relocation. Add a working store to the members' and the leader's `anchor.publication.stores` (a
  restart each). Published keys and CIDs work in any store.
- **O2.** Otherwise the incident lead declares one `untilMs` (at most 24 h) and one reason, and sends both to every
  member organization.
- **O3.** At least threshold-many members, plus the leader, set it. Fewer than threshold-many signers cannot anchor
  anyway.
- **O4.** Each member checks that at least one store serves the leader's target: its status shows
  `anchor.publication.effectiveMinRetrievable: 1`, and the leader's `anchor.cosignPending` fills. Setting the
  override makes the member read again at once; an earlier failed read never turns into a signature without a fresh
  read.
- **O5.** After recovery, each member deletes its override. Then wait for backfill: the incident is closed only when
  `backfillPending` and `independentStoreLagging` are `false` on the leader and on every member.
- **O6.** Record the declaration, the members that set it, and the roots anchored under it (`targetHeight` values
  and their L1 transactions).

## Backfill

A change set signed under the override, or during an outage, may exist on only one store. Backfill brings it to the
other stores.

- **Obligations.** Every change set anchored on L1 above the **backfill cutoff** is an obligation on every node,
  including advances the node never saw or signed: they come from the confirmed L1 anchors. The cutoff
  (`backfillCutoffHeight`) is the newest checkpoint that an L1-stable advance attested and that is retrievable from
  `min-retrievable` of the node's stores. `backfillObligations` counts what is outstanding.
- **Bytes.** A node uses its spool copy, exports the change set again from its own tries if both roots are still
  retained, or copies it from another of its stores after checking the bytes.
- **Who writes.** The leader always writes; a member writes only with `mirror=true`. A member with `mirror=false`
  still checks and reports.
- **When.** About once a minute, each run bounded by `publish-timeout-ms`. An object already read back correctly
  from a store is not read again until that store fails; once an hour, a revalidation re-reads up to 512 MiB of
  them per run. Setting or clearing the override, or a failed publication, re-checks every store at the next tick.
  An IPFS target counts again only once Kubo's pin reports the expected CID.

The flags:

- `backfillPending: true`: some obligation is readable from fewer than `min-retrievable` of this node's distinct
  store targets, or its bytes are not known yet.
- `independentStoreLagging: true`: an `independent=true` store lacks an obligation. The trust label shows the
  reduced-guarantee notice until it clears.

**Do not delete the spool directory** (`<ledger directory>-publication`) to fix a backfill problem. It is a cache,
but it holds the recorded obligations: deleting it drops those of every anchor confirmed before the deletion, and
the node no longer backfills them. The node already removes spool files it no longer needs: change sets at or below
the cutoff, checkpoint parts once published, and, at startup, any file its index does not name.

## Store cleanup (offline, never in exit mode)

Nodes never delete published objects. Over years, old checkpoints and change sets can be removed with the QA tool,
keeping the newest attested checkpoints and everything after the oldest kept one. It reads L1 and the stores, and
refuses outright if the domain is in exit mode.

- **C1.** Dry run (the default):

  ```bash
  gw publication cleanup --keep-checkpoints 2 --min-retrievable 2 \
    --store file:/srv/stores/a --store https://archive.example/yano/
  ```

  It lists the attested checkpoints it would keep, each fetched from `--min-retrievable` distinct stores and
  verified, and the keys it would delete. `--keep-checkpoints` is at least 2.
- **C2.** Review the list against L1: the exit-mode thread is `NORMAL`, and the newest kept checkpoint's attestation
  has been L1-stable for 7 days. The tool refuses otherwise.
- **C3.** Run the same command with `--yes`. It reads the exit-mode thread again right before deleting and every 8
  deletions, and stops (`stopped`) if anything changed.
- **C4.** Record the run: the kept roots and the deleted keys and CIDs.

Today the tool deletes only from `file:` stores. For S3 and IPFS it prints a note and deletes nothing; remove those
objects (or unpin them) by hand from the reviewed list. The command's flags are described in
[`DEVKIT_EXIT_MODE_DEMO.md`](../../qa/harness/asset-gateway/DEVKIT_EXIT_MODE_DEMO.md#published-state-gw-publication-adr-059-d8g-7).

## Local demo stores

For a demo, use the `file` store with two shared directories, or a local MinIO; see the
[quickstart](STATE_PUBLICATION.md#quickstart-a-local-proof-of-concept-with-file-stores).

## Timing budget

- **Leader loss** is survivable for `forced.heartbeat-timeout-ms` minus one `anchor.max-interval-minutes`.
- **A store outage** halts new withdrawals at once, and is survivable for about `forced.deadline-ms` while a forced
  request waits, or `maxPauseMs` from a pause in the paused-root case.

Aim to fix either within 10% of its budget. The startup check on the anchoring node keeps the publication timeouts
within that margin.

## What to monitor

Design note A.8 lists the alerts this runbook assumes. The two mandatory pages, root age and the paused root, are
status fields on every member. The A.8 gauges and their thresholds **do not exist yet**: there is no Prometheus
metric for root age, anchor age, publication, stores or the override. Until they exist, poll the status endpoint and
alert on its fields:

```bash
curl -s "$NODE/app-chain/chains/$CHAIN/status" | jq '.anchor'
```

The `anchor` object appears on the leader, and on a member once it has adopted the anchor identity.

| Alert (A.8) | Available today |
|---|---|
| Root age (mandatory, every member) | `anchor.rootAgeMs`: the node's L1 time (the later of its clock and its L1 tip) minus `anchor.lastRootAdvanceL1Ms`, the anchor datum's `updatedAtMs` at the last confirmed advance that moved the height. Heartbeats do not change it; it is persisted across restarts. Both fields are absent until this node has recorded such an advance. Page at 10% of `forced.deadline-ms` (A.8; no built-in threshold). |
| Paused root (mandatory, every member) | `anchor.anchoredPausedWhileCommittedActive`: `true` when the anchored domain status is `PAUSED` and the committed one is `ACTIVE` (`published` mode). Page on `true`. |
| Anchor age | `anchor.anchorUpdatedAtMs`, the anchor datum's `updatedAtMs` (moved by every advance and heartbeat). |
| Anchor lag | The Prometheus gauge `yano_appchain_anchor_lag_blocks{chain}`, and `anchor.lagBlocks`. |
| Fee wallet | Not exposed; watch the wallet's balance on L1. |
| Anchor floor off on a pruning member | A startup failure in `member-retention` and on `published` co-signers. |
| Publication failing | `anchor.publication.publicationFailures` (a count), `targetHeight` and `targetState` (`NEW`, `WORKING`, `READY` or `FAILED`), and the log line above. |
| Member verification pending | `anchor.cosignPending` on the leader during a round (signatures collected / signers); on a member, `anchor.publication.lastPendingReason` (and the INFO log) names the unreadable stores, with `lastPendingSinceMs`. |
| `PUBLICATION_MISMATCH` | `anchor.publication.publicationMismatches` (a count), `lastPublicationRefusal`, and `lastCosignRefusalKind: publication` on members. Page on any increase. |
| Store unreachable | `anchor.publication.storeUp.<alias>`: `false` when the last read-back from that store did not return the expected bytes. `cidMismatch` lists IPFS aliases whose Kubo reported another CID. |
| Store count equals `min-retrievable` | A startup warning only, counted by distinct `target-id`. A store without a read endpoint is a separate startup warning. |
| Override active | `anchor.publication.overrideActive`, `overrideUntilMs`, `overriddenSignatures`, and `effectiveMinRetrievable` (1 under the override, else `minRetrievable`). |
| Checkpoint progress | `anchor.publication.checkpoints` (each `height` and `state`: `LEASED`, `EXPORTING`, `READY` or `FAILED`), `attestedCheckpointHeight`, and `lastNoExport` on members. |
| Backfill pending | `anchor.publication.backfillPending`, `independentStoreLagging`, `backfillObligations` (outstanding change sets) and `backfillCutoffHeight`. |
| Every store is `file` | A startup warning and the `local files only (demo)` trust-label notice. |
| Change-set size | `anchor.publication.changeSetBytes` (the last export), and `targetCatchUp` while the leader steps through a backlog. |

`lastPublishedMs` and `overrideUntilMs` are wall-clock times on the node; `anchorUpdatedAtMs` and
`lastRootAdvanceL1Ms` are anchor datum times, which follow L1.
