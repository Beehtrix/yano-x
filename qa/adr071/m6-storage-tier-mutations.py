#!/usr/bin/env python3
"""ADR-071 M6: each rule of the storage tiers (D9) and anchor-bounded pruning (I14) must be caught by a test when it
is removed.

Rules: every tier keeps the trie version of every anchored height from the latest L1-stable anchor on, in addition to
the window, durably, and only anchored versions (I14, T21); archive prunes nothing, prune-proofs prunes trie versions
only and still serves catch-up from genesis, prune-history also drops block bodies, message ids and outcome records
(D9); pruned history drops the id index, the block's message list and the outcome records with their lookup rows,
and answers PRUNED; no node serves a catching-up peer a block it pruned; a replay from an archive refuses a pruned
source and reproduces the archive's records (I13); the REST routes answer STATE_PRUNED and PRUNED; a prune-history
node warns without an archive peer; the history window default is 10,000; archive is the default tier, so pruning is
opt-in.

Review round 1 adds: a tier is refused at startup when it promises history the store pruned; an anchor in flight
is pinned; no held pin is retired while the stable anchor is unknown; a backend that keeps every version refuses an
operator prune; a replay compares the archive's block where it resumes, waits for each batch and refuses a target
above the archive's tip; the EUTxO index fails on a block whose message ids were dropped.

Review round 2 adds: a pass reads its window before its pins; a replay stops at its target and reports it, and waits
while the tip advances; a read that a prune overtakes answers PRUNED (message, topic and sender pages, outcome by
key); a stream from below the history answers PRUNED; a failed index drain does not reschedule itself; the claim
package and topic-policy proofs answer STATE_PRUNED, and only for a declared subject; a co-signing member pins the
target it signed.

Review round 3 adds: a block notified during a failed drain is still indexed; the stream's 410 keeps its JSON body
through dispatch and names bodiesRetainedFrom; a gap-fill block pruned before the fill ends the stream; a member
keeps up to 16 co-signed targets, released below the stable anchor, and a target signed after a stable-anchor
rollback stays pinned.

Review round 4 adds: after a drain, a closed index touches no store, a successful drain continues only while behind
the target it would read, and a failed drain gets one delayed retry with backoff (none for a pruned block).

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m6-storage-tier-mutations.py -PyanoVersion=... [other Gradle flags] > m6-storage-tier-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m6-storage-tier-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

CORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/"
SETTINGS = CORE + "StorageTierSettings.java"
BACKEND = CORE + "MpfAuthenticatedStateBackend.java"
STORE = CORE + "AppLedgerStore.java"
RUNTIME = CORE + "AppLedgerRuntime.java"
CONFIG = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/AppChainConfig.java"
REST = "framework/rest/src/main/java/org/yanoproject/x/framework/rest/AppChainResource.java"
ANCHOR_SERVICE = "framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/AnchorService.java"
SCRIPT_ANCHOR = "framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/ScriptAnchorService.java"
EUTXO_COORDINATOR = "ledgers/eutxo/indexer-core/src/main/java/org/yanoproject/x/eutxo/indexer/EutxoIndexCoordinator.java"

C = ":framework:core:test --tests "
SETTINGS_TEST = C + "*StorageTierSettingsTest"
ANCHORED = C + "*AnchoredVersionRetentionRuntimeTest"
TIERS = C + "*StorageTierRuntimeTest"
ANCHOR_TEST = ":framework:cardano:test --tests *AnchorServiceTest"
EUTXO_TEST = ":ledgers:eutxo:indexer-core:test --tests *EutxoIndexCoordinatorTest"
REST_TEST = ":framework:rest:test --tests *AppChainStorageTierResourceTest"
REPLAY_WAIT = C + "*ArchiveReplayWaitTest"
SCRIPT_ANCHOR_TEST = ":framework:cardano:integrationTest --tests *ScriptAnchorServiceTest"
REGISTRY = "framework/config/src/main/java/org/yanoproject/x/framework/config/AppChainPropertyRegistry.java"
METADATA_TEST = ":tooling:devtools:test --tests *AppChainMetadataExporterTest"

MUTATIONS = [
    ("D9", "a node without a tier setting prunes (the default is not archive)", SETTINGS,
     "Tier tier = configuredTier == null ? Tier.ARCHIVE : Tier.parse(configuredTier);",
     "Tier tier = configuredTier == null ? Tier.PRUNE_PROOFS : Tier.parse(configuredTier);",
     SETTINGS_TEST),
    ("D9", "the property catalog advertises a pruning default", REGISTRY,
     'definitions.add(enumerated(AppChainPropertyKeys.STORAGE_TIER, "archive",',
     'definitions.add(enumerated(AppChainPropertyKeys.STORAGE_TIER, "prune-proofs",',
     METADATA_TEST),
    ("I14", "pins include anchors older than the latest L1-stable one", SETTINGS,
     ".filter(height -> height > 0 && height >= stableAnchorHeight)",
     ".filter(height -> height > 0)",
     SETTINGS_TEST + " --tests *AnchoredVersionRetentionRuntimeTest"),
    ("I14", "a prune keeps no pinned root below the window", BACKEND,
     "            for (long height : pins) {\n"
     "                retained.add(ledger.block(height)",
     "            for (long height : new long[0]) {\n"
     "                retained.add(ledger.block(height)",
     ANCHORED),
    ("I14", "a pinned version is not reported as retained", BACKEND,
     "return height >= oldestProvableHeight() || ledger.mpfProofPinned(height);",
     "return height >= oldestProvableHeight();",
     ANCHORED),
    ("I14", "a pin can bring back a version already pruned", BACKEND,
     "&& (height >= current || Arrays.binarySearch(previousPins, height) >= 0))",
     ")",
     ANCHORED),
    ("I14", "the pinned set is not durable across a restart", STORE,
     "            db.put(metaCf, options, KEY_MPF_PROOF_PINNED_HEIGHTS.getBytes(StandardCharsets.UTF_8),\n"
     "                    encoded.array());",
     "            db.put(metaCf, options, KEY_MPF_PROOF_PINNED_HEIGHTS.getBytes(StandardCharsets.UTF_8),\n"
     "                    new byte[0]);",
     ANCHORED),
    ("I14", "the runtime prunes without the anchored pins", RUNTIME,
     "        long[] pins = StorageTierSettings.pinnedAnchorHeights(anchoredHeights(), stable, held);",
     "        long[] pins = new long[0];",
     ANCHORED),
    ("D9", "the archive tier prunes history", SETTINGS,
     "    boolean prunesHistory() {\n        return tier == Tier.PRUNE_HISTORY;",
     "    boolean prunesHistory() {\n        return true;",
     TIERS),
    ("D9", "the prune-proofs tier drops bodies, message ids and outcome records", SETTINGS,
     "    boolean prunesHistory() {\n        return tier == Tier.PRUNE_HISTORY;",
     "    boolean prunesHistory() {\n        return tier != Tier.ARCHIVE;",
     SETTINGS_TEST + " --tests *StorageTierRuntimeTest"),
    ("D9", "the archive tier accepts an operator prune", RUNTIME,
     "            if (storageTier.tier() == StorageTierSettings.Tier.ARCHIVE) {",
     "            if (false) {",
     ANCHORED),
    ("D9", "the prune-history tier keeps message ids and outcome records", RUNTIME,
     "        if (horizon > currentLedger.historyPruneCursor()) {",
     "        if (false && horizon > currentLedger.historyPruneCursor()) {",
     TIERS),
    ("D9", "pruned history keeps the id index", STORE,
     "                            if (Arrays.equals(db.get(msgsCf, id), heightBytes)) {\n"
     "                                batch.delete(msgsCf, id);",
     "                            if (false) {\n"
     "                                batch.delete(msgsCf, id);",
     TIERS),
    ("D9", "pruned history keeps the block's message list", STORE,
     "                        if (!block.messages().isEmpty()) {\n"
     "                            batch.put(blocksCf, heightKey(h), AppBlockCodec.serialize(withoutMessages(block)));",
     "                        if (false) {\n"
     "                            batch.put(blocksCf, heightKey(h), AppBlockCodec.serialize(withoutMessages(block)));",
     TIERS),
    ("D9", "pruned history keeps the outcome lookup rows", STORE,
     "                if (Arrays.equals(db.get(outcomesCf, indexKey), encodePosition(record.height(), record.ordinal()))) {\n"
     "                    batch.delete(outcomesCf, indexKey);",
     "                if (false) {\n"
     "                    batch.delete(outcomesCf, indexKey);",
     TIERS),
    ("D9", "an id-only outcome miss on a pruned node is NOT_INDEXED", STORE,
     "                return OutcomeProofLookup.of(historyPruneCursor() > 0\n"
     "                        ? OutcomeProofLookup.Status.PRUNED : OutcomeProofLookup.Status.NOT_INDEXED);",
     "                return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);",
     TIERS),
    ("D9", "an outcome below the pruned window is not PRUNED", STORE,
     "    private static boolean historyPruned(long height, long prunedThrough) {\n"
     "        return height <= prunedThrough;",
     "    private static boolean historyPruned(long height, long prunedThrough) {\n"
     "        return false;",
     TIERS),
    ("D9", "a catching-up peer is served pruned blocks", STORE,
     "        return fromHeight > Math.max(pruneCursor(), historyPruneCursor());",
     "        return true;",
     TIERS),
    ("D9", "a prune-proofs node stops serving catch-up below its trie window", STORE,
     "        return fromHeight > Math.max(pruneCursor(), historyPruneCursor());",
     "        return fromHeight > Math.max(Math.max(pruneCursor(), historyPruneCursor()),\n"
     "                stateBackend.oldestProvableHeight() - 1);",
     TIERS),
    ("I13", "an archive replay reads blocks below the source's cursors", STORE,
     "            if (from < firstReplayableHeight()) {\n                return range;",
     "            if (false) {\n                return range;",
     TIERS),
    ("I13", "an archive replay returns before the blocks are applied", RUNTIME,
     "                AppChainEngine.CertifiedBatch batch = awaitReplayedBatch(currentEngine.replayCertifiedBlocks(blocks),\n"
     "                        next, currentLedger::tipHeight, ARCHIVE_REPLAY_STALL_MS);",
     "                currentEngine.onCertifiedBlocks(blocks);\n"
     "                AppChainEngine.CertifiedBatch batch = new AppChainEngine.CertifiedBatch(blocks.size(), 0, 0);",
     TIERS),
    # Review round 1 (Fable triage of the Codex findings).
    ("D9", "a store that pruned restarts as an archive", RUNTIME,
     "            storageTier.requireStoreHolds(config.chainId(), ledgerStore.pruneCursor(),\n"
     "                    ledgerStore.historyPruneCursor(), ledgerStore.stateBackend().oldestProvableHeight());\n",
     "",
     ANCHORED),
    ("D9", "the prune-proofs tier accepts a store that dropped bodies, ids or outcomes", SETTINGS,
     "        } else if (tier == Tier.PRUNE_PROOFS && (bodiesPrunedThrough > 0 || historyPrunedThrough > 0)) {",
     "        } else if (false) {",
     SETTINGS_TEST),
    ("I14", "an anchor pending on L1 is not pinned", ANCHOR_SERVICE,
     "        if (current != null && current.toHeight > 0) heights.add(current.toHeight);",
     "",
     ANCHOR_TEST),
    ("I14", "an unknown stable anchor retires the pins held", SETTINGS,
     "        if (stableAnchorHeight <= 0) {",
     "        if (false) {",
     SETTINGS_TEST + " --tests *AnchoredVersionRetentionRuntimeTest"),
    ("I14", "the runtime prunes without the pins it holds", RUNTIME,
     "        long[] held = currentLedger == null ? new long[0] : currentLedger.mpfProofPinnedHeights();",
     "        long[] held = new long[0];",
     ANCHORED),
    ("D9", "a backend that keeps every version accepts an operator prune", RUNTIME,
     "            if (!storageTier.trieVersionsPrunable()) {",
     "            if (false) {",
     ANCHORED),
    ("I13", "a replay does not compare the block where it resumes", RUNTIME,
     "            requireArchiveBlock(currentLedger, source, Math.min(currentLedger.tipHeight(), target));\n",
     "",
     TIERS),
    ("I13", "a replay accepts an archive block that differs from this node's", RUNTIME,
     "        if (!Arrays.equals(local, archived)) {",
     "        if (false) {",
     TIERS),
    ("I13", "a replay clamps a target above the archive's tip", RUNTIME,
     "            if (toHeight > sourceTip) {",
     "            if (false) {",
     TIERS),
    ("D9", "the EUTxO index records a block whose ids were dropped", EUTXO_COORDINATOR,
     "                if (currentHeight < gateway.historyRetainedFrom()) {",
     "                if (false) {",
     EUTXO_TEST),
    ("Q8", "a prune-proofs node, which still serves catch-up from genesis, warns without an archive peer", SETTINGS,
     "    boolean needsArchivePeer() {\n        return tier == Tier.PRUNE_HISTORY;",
     "    boolean needsArchivePeer() {\n        return tier != Tier.ARCHIVE;",
     SETTINGS_TEST + " --tests *StorageTierRuntimeTest"),
    ("Q8", "no status warning without an archive peer", RUNTIME,
     "            storage.put(\"warnings\", List.of(NO_ARCHIVE_PEER_WARNING));",
     "            storage.put(\"warnings\", List.of());",
     TIERS),
    ("D9", "the history window defaults to every block", CONFIG,
     "DEFAULT_RETENTION_KEEP_BLOCKS = 10_000;",
     "DEFAULT_RETENTION_KEEP_BLOCKS = 0;",
     SETTINGS_TEST),
    ("T13", "state at a pruned height answers 404 instead of STATE_PRUNED", REST,
     "                if (height != null && height <= gateway.tipHeight() && !gateway.stateRetained(height)) {",
     "                if (false) {",
     REST_TEST),
    ("T13", "a message miss on a pruned node answers 404 instead of PRUNED", REST,
     "                if (gateway.historyRetainedFrom() > 1) {",
     "                if (false) {",
     REST_TEST),
    ("T13", "an outcome below the pruned window answers another status", REST,
     "                case PRUNED -> {\n"
     "                    return historyPruned(",
     "                case PRUNED -> {\n"
     "                    if (true) return outcomeBadRequest(\"pruned\");\n"
     "                    return historyPruned(",
     REST_TEST),
    ("I14", "a pass reads its pins before its window", RUNTIME,
     "                long retainFrom = StorageTierSettings.clampToRetentionFloor(\n"
     "                        storageTier.retainFrom(currentLedger.tipHeight()), applicationRetentionFloor(currentLedger));\n"
     "                long[] pins = pinsForPruning();",
     "                long[] pins = pinsForPruning();\n"
     "                long retainFrom = StorageTierSettings.clampToRetentionFloor(\n"
     "                        storageTier.retainFrom(currentLedger.tipHeight()), applicationRetentionFloor(currentLedger));",
     ANCHORED),
    ("I13", "a replay whose target the node already passed reads past the target", RUNTIME,
     "                if (next > target) {\n                    break;",
     "                if (next > target + 1_000_000) {\n                    break;",
     TIERS),
    ("I13", "a replay reports the live tip instead of its target", RUNTIME,
     "            return new ArchiveReplay(from, target, blocks, elapsed);",
     "            return new ArchiveReplay(from, currentLedger.tipHeight(), blocks, elapsed);",
     TIERS),
    ("I13", "a replay fails a slow batch that still makes progress", RUNTIME,
     "                if (now <= seen) {",
     "                if (true) {",
     REPLAY_WAIT),
    ("D9", "a message read that a prune overtook answers without its body", REST,
     "                        if (height < gateway.bodiesRetainedFrom()) {\n"
     "                            return bodyPruned(normalizedId, height);",
     "                        if (false) {\n"
     "                            return bodyPruned(normalizedId, height);",
     REST_TEST),
    ("D9", "a topic page that a prune overtook answers incomplete", REST,
     "            var refs = gateway.messagesByTopic(topic, fromHeight, limit);\n"
     "            // A prune during the scan may have dropped rows the page should hold: read the horizon again.\n"
     "            pruned = refsPruned(fromHeight);",
     "            var refs = gateway.messagesByTopic(topic, fromHeight, limit);\n"
     "            pruned = Optional.empty();",
     REST_TEST),
    ("D9", "a sender page that a prune overtook answers incomplete", REST,
     "            var refs = gateway.messagesBySender(sender, fromHeight, limit);\n"
     "            // A prune during the scan may have dropped rows the page should hold: read the horizon again.\n"
     "            pruned = refsPruned(fromHeight);",
     "            var refs = gateway.messagesBySender(sender, fromHeight, limit);\n"
     "            pruned = Optional.empty();",
     REST_TEST),
    ("D9", "an outcome lookup that a prune overtook answers NOT_INDEXED", STORE,
     "return OutcomeProofLookup.of(historyPruneCursor() > 0",
     "return OutcomeProofLookup.of(historyPrunedThrough > 0",
     TIERS),
    ("D9", "a stream from below the history replays an incomplete history", REST,
     "                Optional<Response> pruned = streamPruned(Math.max(1, fromHeight));",
     "                Optional<Response> pruned = Optional.empty();",
     REST_TEST),
    ("D9", "a block below the history horizon is retried on a timer", EUTXO_COORDINATOR,
     "            } else if (!(failed instanceof HistoryPruned)) {",
     "            } else if (true) {",
     EUTXO_TEST),
    ("T13", "an undeclared typed subject answers STATE_PRUNED", REST,
     "            return declared ? Optional.of(statePruned(height)) : Optional.empty();",
     "            return Optional.of(statePruned(height));",
     REST_TEST),
    ("T13", "a claim package at a pruned height answers 400", REST,
     "                        request.coordinates(), typedView(request), typedClaim(request))).build();\n"
     "            } catch (IllegalArgumentException invalid) {\n"
     "                return typedStatePruned(subjectId, request).orElseGet(() -> badRequest(invalid.getMessage()));",
     "                        request.coordinates(), typedView(request), typedClaim(request))).build();\n"
     "            } catch (IllegalArgumentException invalid) {\n"
     "                return badRequest(invalid.getMessage());",
     REST_TEST),
    ("T13", "a topic-policy proof over a pruned parent answers 404", REST,
     "                if (parent <= gateway.tipHeight() && !gateway.stateRetained(parent)) {",
     "                if (false) {",
     REST_TEST),
    ("I14", "a co-signing member does not pin the target it signed", SCRIPT_ANCHOR,
     "        List<Long> heights = new ArrayList<>(cosignedTargets.heights(stableAnchoredHeight));",
     "        List<Long> heights = new ArrayList<>();",
     SCRIPT_ANCHOR_TEST),
    # Review round 3.
    ("D9", "a failed drain on an idle chain is never retried", EUTXO_COORDINATOR,
     "            } else if (!(failed instanceof HistoryPruned)) {\n"
     "                scheduleRetry();",
     "            } else if (!(failed instanceof HistoryPruned)) {\n"
     "                failed.getClass();",
     EUTXO_TEST),
    ("D9", "a closed index reads its store after a drain", EUTXO_COORDINATOR,
     "    private void afterDrain() {\n        if (closed) {\n            return;\n        }",
     "    private void afterDrain() {",
     EUTXO_TEST),
    ("D9", "a caught-up drain is followed by another", EUTXO_COORDINATOR,
     "                if (store.checkpoint().source().appHeight() < target) {\n"
     "                    schedule();",
     "                if (store.checkpoint().source().appHeight() <= target) {\n"
     "                    schedule();",
     EUTXO_TEST),
    ("D9", "a failing drain is retried without backoff", EUTXO_COORDINATOR,
     "            retryDelayMs = Math.min(retryDelayMs * 2, retryMaxMs);",
     "            retryDelayMs = Math.min(retryDelayMs, retryMaxMs);",
     EUTXO_TEST),
    ("D9", "the stream's 410 loses its body under text/event-stream", REST,
     "                return Optional.of(Response.status(Response.Status.GONE).type(MediaType.APPLICATION_JSON_TYPE)",
     "                return Optional.of(Response.status(Response.Status.GONE)",
     REST_TEST),
    ("D9", "the stream's 410 names the id horizon as its recovery height", REST,
     '                        .entity(Map.of("code", "PRUNED", "bodiesRetainedFrom", retainedFrom,',
     '                        .entity(Map.of("code", "PRUNED", "bodiesRetainedFrom", gateway.historyRetainedFrom(),',
     REST_TEST),
    ("D9", "a gap-fill block pruned before the fill is sent stripped", REST,
     "                            if (h < chainGateway.bodiesRetainedFrom()) {\n"
     "                                // Pruned before the fill read it",
     "                            if (false) {\n"
     "                                // Pruned before the fill read it",
     REST_TEST),
    ("I14", "a co-signed target below the stable anchor is never released", SCRIPT_ANCHOR,
     "            targets.headSet(stableAnchoredHeight).clear();",
     "",
     ":framework:cardano:test --tests *CosignedTargetsTest"),
    ("I14", "a target signed after a stable-anchor rollback is dropped", SCRIPT_ANCHOR,
     "            targets.add(height);\n            // Stale targets sort below live ones",
     "            targets.add(height);\n            targets.headSet(9L).clear();\n            // Stale targets sort below live ones",
     ":framework:cardano:test --tests *CosignedTargetsTest"),
    ("I14", "the co-signed set drops its newest target when full", SCRIPT_ANCHOR,
     "                targets.pollFirst();",
     "                targets.pollLast();",
     ":framework:cardano:test --tests *CosignedTargetsTest"),
]

if __name__ == "__main__":
    run(MUTATIONS)
