package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D11, T20, H11 on the node: the body part in seals, the node-side check, archived-through and the bounded
 * strip. No body is stripped without a checked copy; each horizon condition, withheld in turn, holds stripping.
 */
@Timeout(300)
class StateHistoryBodyArchiveTest {
    private static final String NAMESPACE = "ab".repeat(32);
    private static final String PREFIX = "v1/" + NAMESPACE + "/history/";
    private static final String CHAIN = "state-history";
    static final StateHistorySettings SETTINGS = StateHistoryFolderTest.SETTINGS
            .withUpload(new StateHistorySettings.Upload(List.of("a"), StateHistorySettings.LocalRetention.parse("1"),
                    0))
            .withArchiveBodies(true);

    @TempDir
    Path directory;

    private final List<AutoCloseable> closing = new ArrayList<>();
    private long senderSeq;

    @AfterEach
    void close() throws Exception {
        for (int index = closing.size() - 1; index >= 0; index--) {
            closing.get(index).close();
        }
    }

    /** D11: the body part holds each height's messages as its block carries them; the decode check covers it. */
    @Test
    void sealsABodyPartEqualToTheBlocks() throws Exception {
        Fixture fixture = fixture("seal", SETTINGS);
        commit(fixture.chain, 6, 3);
        fixture.chain.commit(Map.of()); // a height without messages
        commit(fixture.chain, 3, 2);
        fixture.sealer.runOnce();

        Map<Long, List<byte[]>> archived = new TreeMap<>();
        for (Path segment : fixture.sealer.segmentDirectories().values()) {
            StateHistorySegment.Manifest manifest = StateHistorySegment.readManifest(
                    StateHistorySegment.parseName(segment).orElseThrow());
            assertThat(StateHistorySegment.hasBodies(manifest.files())).isTrue();
            assertThat(StateHistorySegment.verifyFiles(segment, manifest)).isNull();
            archived.putAll(StateHistoryTestChain.bodyRecords(segment));
        }
        assertThat(archived.keySet()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 8L, 9L, 10L);
        archived.forEach((height, messages) -> {
            List<AppMessage> own = fixture.chain.store.block(height).orElseThrow().messages();
            assertThat(messages).hasSize(own.size());
            for (int ordinal = 0; ordinal < own.size(); ordinal++) {
                assertThat(messages.get(ordinal)).isEqualTo(StateHistoryChunks.encodeMessage(own.get(ordinal)));
                assertThat(StateHistoryChunks.decodeMessage(messages.get(ordinal)).getMessageIdHex())
                        .isEqualTo(own.get(ordinal).getMessageIdHex());
            }
        });
    }

    /** T20: a body frame the node wrote damaged before its checksum was recorded is caught by the decode check. */
    @Test
    void aBodyFrameDamagedBeforeTheSealIsCaughtByTheDecodeCheck() throws Exception {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("damaged"), SETTINGS);
        closing.add(chain);
        commit(chain, 5, 4);
        boolean[] armed = {true};
        StateHistorySealer sealer = chain.sealer(CHAIN, step -> {
            if (step == StateHistorySealer.Step.FILES_WRITTEN && armed[0]) {
                armed[0] = false;
                Path segments = StateHistoryFolderTest.archive(chain).resolve(StateHistorySegment.SEGMENTS);
                try (Stream<Path> listed = Files.list(segments)) {
                    Path chunk = listed.filter(path -> path.getFileName().toString()
                            .startsWith(StateHistorySegment.TEMP_PREFIX)).findFirst().orElseThrow()
                            .resolve("bodies-0.zst");
                    byte[] bytes = Files.readAllBytes(chunk);
                    bytes[bytes.length / 2] ^= 0x01;
                    Files.write(chunk, bytes);
                }
            }
        });
        assertThatThrownBy(sealer::runOnce).hasMessageContaining("bodies-0.zst");
        assertThat(sealer.segmentDirectories()).isEmpty();
        sealer.runOnce();
        assertThat(sealer.segmentDirectories()).hasSize(1);
    }

    /** H11: bodies go only through archived-through: checked on the node, held and freshly checked in every store. */
    @Test
    void stripsOnlyBodiesEveryStoreHoldsChecked() throws Exception {
        Fixture fixture = fixture("strip", SETTINGS, new MemoryHistoryStore());
        commit(fixture.chain, 12, 3);
        fixture.sealer.runOnce(); // 1-5, 6-10
        fixture.bodies().horizon(() -> 12);

        // Sealed, not yet in the store: nothing.
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isZero();
        assertThat(fixture.bodies().published().orElseThrow().heldBy()).contains("not yet held by every history store");

        fixture.uploader.runOnce();
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isEqualTo(10);
        Map<String, Object> status = fixture.status();
        assertThat(status).containsEntry("archiveBodies", true).containsEntry("bodyCursor", 0L)
                .containsEntry("archivedThrough", 10L).containsEntry("bodySegmentsChecked", 2)
                .containsEntry("bodySegmentsStoreChecked", 2).containsEntry("bodySegmentsRefused", 0);

        int stripped = fixture.chain.store.pruneBodiesBelow(fixture.strippable(), 1_000, Long.MAX_VALUE);
        assertThat(stripped).isEqualTo(10);
        assertThat(fixture.chain.store.pruneCursor()).isEqualTo(10);
        AppMessage stub = fixture.chain.store.block(4).orElseThrow().messages().get(1);
        assertThat(stub.getBody()).isEmpty();
        assertThat(stub.getAuthProof()).isEmpty();
        assertThat(fixture.chain.store.block(11).orElseThrow().messages().get(0).getBody()).isNotEmpty();
        // The cursor's heights are stubs now; the node check skips them and the walk starts above the cursor.
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isEqualTo(10);
        assertThat(fixture.status()).containsEntry("bodiesArchivedFrom", 1L).doesNotContainKey("bodiesNotArchived");
        // A height above the cursor is sealed only from what the ledger still holds.
        commit(fixture.chain, 3, 1);
        fixture.sealer.runOnce();
        assertThat(fixture.sealer.manifests()).extracting(StateHistorySegment.Manifest::to).contains(15L);
    }

    /** T20: rules 1 and 2 (no anchor, a sink) hold archived-through at the cursor; segments are checked as they enter. */
    @Test
    void theHorizonOfRulesOneAndTwoBoundsTheWalk() throws Exception {
        Fixture fixture = fixture("horizon", SETTINGS, new MemoryHistoryStore());
        commit(fixture.chain, 10, 2);
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();

        fixture.sealer.checkNow(); // no horizon yet: no anchor
        assertThat(fixture.strippable()).isZero();
        assertThat(fixture.status()).containsEntry("bodySegmentsChecked", 0);

        fixture.bodies().horizon(() -> 3); // a sink delivered through 3
        fixture.sealer.checkNow();
        assertThat(fixture.status()).containsEntry("bodySegmentsChecked", 1)
                .containsEntry("bodySegmentsStoreChecked", 1);
        assertThat(fixture.strippable()).isEqualTo(5); // the tick takes min(rules, archived-through) = 3
    }

    /**
     * T20: a body part unequal to the node's blocks (checksums intact) is refused for the run and holds stripping; a
     * forged verified marker does not move the horizon.
     */
    @Test
    void aBodyPartUnequalToTheBlocksHoldsStrippingEvenWhenMarkedVerified() throws Exception {
        Fixture fixture = fixture("unequal", SETTINGS, new MemoryHistoryStore());
        commit(fixture.chain, 10, 2);
        fixture.sealer.runOnce();
        Path first = fixture.segment(1);
        TreeMap<Long, List<byte[]>> bodies = StateHistoryTestChain.bodyRecords(first);
        List<byte[]> swapped = new ArrayList<>(bodies.get(3L));
        java.util.Collections.reverse(swapped);
        bodies.put(3L, swapped);
        Path forged = StateHistoryTestChain.rewriteBodies(first, bodies);
        new LocalStateHistorySource(fixture.archive()).mark(StateHistorySource.VERIFIED,
                StateHistorySource.Kind.SEGMENT, forged.getFileName().toString(),
                "{}".getBytes(StandardCharsets.UTF_8));
        fixture.uploader.runOnce();
        fixture.bodies().horizon(() -> 10);

        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isZero();
        assertThat(fixture.status()).containsEntry("bodySegmentsRefused", 1);
        assertThat(String.valueOf(fixture.status().get("bodyLastError"))).contains("height 3");
        assertThat(fixture.chain.store.pruneBodiesBelow(Math.min(10, fixture.strippable()))).isZero();
    }

    /** T20: a frame damaged after the seal is caught by the node-side check; nothing is stripped. */
    @Test
    void aBodyChunkDamagedAfterTheSealIsCaughtByTheNodeCheck() throws Exception {
        Fixture fixture = fixture("after-seal", SETTINGS, new MemoryHistoryStore());
        commit(fixture.chain, 5, 3);
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();
        Path chunk = fixture.segment(1).resolve("bodies-0.zst");
        byte[] bytes = Files.readAllBytes(chunk);
        bytes[bytes.length / 2] ^= 0x01;
        Files.write(chunk, bytes);
        fixture.bodies().horizon(() -> 5);

        fixture.bodies().pass();
        assertThat(fixture.strippable()).isZero();
        assertThat(fixture.status()).containsEntry("bodySegmentsRefused", 1);
    }

    /** T20: a segment sealed before the setting was on has no body part and holds stripping (a gap of bodies). */
    @Test
    void aSegmentWithoutABodyPartHoldsStripping() throws Exception {
        Path ledger = directory.resolve("no-bodies");
        StateHistoryTestChain before = StateHistoryTestChain.open(ledger, SETTINGS.withArchiveBodies(false));
        commit(before, 5, 2);
        before.sealer().runOnce();
        before.store.close();

        Fixture fixture = fixture(StateHistoryTestChain.open(ledger, SETTINGS), new MemoryHistoryStore());
        commit(fixture.chain, 5, 2);
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();
        fixture.bodies().horizon(() -> 10);
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isZero();
        assertThat(fixture.bodies().published().orElseThrow().heldBy()).contains("has no body part");
        assertThat(fixture.status()).containsEntry("bodySegmentsChecked", 0);
    }

    /**
     * T20: a store that lost a body object since its listing is caught by the fresh store check; with two stores, one
     * that is down holds stripping; archived-through goes down when coverage does and a stale value is ignored.
     */
    @Test
    void storeProblemsHoldStrippingAndArchivedThroughGoesDown() throws Exception {
        MemoryHistoryStore a = new MemoryHistoryStore();
        MemoryHistoryStore b = new MemoryHistoryStore();
        StateHistorySettings two = SETTINGS.withUpload(new StateHistorySettings.Upload(List.of("a", "b"),
                StateHistorySettings.LocalRetention.parse("1"), 0));
        Fixture fixture = fixture("stores", two, a, b);
        commit(fixture.chain, 10, 2);
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();
        fixture.bodies().horizon(() -> 10);

        // Store b loses a body object of 1-5 after it was listed: the listing still says present.
        String lost = b.objects.keySet().stream().filter(key -> key.contains("/1-5-") && key.endsWith("bodies-0.zst"))
                .findFirst().orElseThrow();
        byte[] kept = b.objects.remove(lost);
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).as("a size listing alone never counts").isZero();
        assertThat(String.valueOf(fixture.status().get("bodyLastError"))).contains("not confirmed in every store");

        b.objects.put(lost, kept);
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isEqualTo(10);

        // Store b goes down: coverage no longer holds, archived-through falls back to the cursor.
        b.down.set(true);
        fixture.uploader.relistNow();
        assertThatThrownBy(fixture.uploader::runOnce).hasMessageContaining("store 'b'");
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isZero();

        b.down.set(false);
        fixture.uploader.runOnce();
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isEqualTo(10);
        // Stale: older than two coverage passes on the monotonic clock, the value is ignored; the wall clock plays no
        // part in its age.
        fixture.chain.clock.addAndGet(-TimeUnit.DAYS.toMillis(1));
        assertThat(fixture.strippable()).isEqualTo(10);
        fixture.nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(2 * 60_000) + 1);
        assertThat(fixture.strippable()).isEqualTo(Long.MIN_VALUE);
    }

    /**
     * T20: a node whose archive has no local copy (a shared store prefix) fetches the segment whole, checks it, and a
     * store object damaged after the check loses nothing: the local copy stays (rule 4 and D7 rule 1).
     */
    @Test
    void aSegmentWithNoLocalCopyIsFetchedWholeAndChecked() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fixture = fixture("fetch", SETTINGS, store);
        commit(fixture.chain, 10, 2);
        fixture.sealer.runOnce();
        fixture.uploader.runOnce();
        Path first = fixture.segment(1);
        String name = first.getFileName().toString();
        StateHistorySegment.deleteTree(first);
        fixture.bodies().horizon(() -> 10);

        fixture.bodies().pass();
        assertThat(fixture.strippable()).isEqualTo(10);
        assertThat(fixture.status()).containsEntry("bodySegmentsFetched", 1);
        assertThat(fixture.archive().resolve(StateHistorySegment.SEGMENTS).resolve(name)).isDirectory();

        // A checked segment whose local copy went is fetched and checked again, its store check included.
        StateHistorySegment.deleteTree(fixture.archive().resolve(StateHistorySegment.SEGMENTS).resolve(name));
        fixture.bodies().pass();
        assertThat(fixture.strippable()).isEqualTo(10);
        assertThat(fixture.status()).containsEntry("bodySegmentsFetched", 2).containsEntry("bodySegmentsChecked", 3)
                .containsEntry("bodySegmentsStoreChecked", 3);
        assertThat(fixture.archive().resolve(StateHistorySegment.SEGMENTS).resolve(name)).isDirectory();

        // Damaged in the store after the check: the strip goes ahead on the checked copy, which stays.
        String key = store.objects.keySet().stream().filter(k -> k.contains(name) && k.endsWith("bodies-0.zst"))
                .findFirst().orElseThrow();
        store.objects.get(key)[3] ^= 1;
        assertThat(fixture.chain.store.pruneBodiesBelow(fixture.strippable(), 1_000, Long.MAX_VALUE)).isEqualTo(10);
        fixture.uploader.runOnce();
        fixture.folder.runOnce();
        assertThat(fixture.archive().resolve(StateHistorySegment.SEGMENTS).resolve(name)).isDirectory();
    }

    /**
     * H11: a store segment (a peer's, on a shared prefix) over heights this node still has queued for sealing does not
     * move archived-through, and this node's own seal of those heights then succeeds.
     */
    @Test
    void aStoreSegmentOverHeightsQueuedHereDoesNotMoveArchivedThrough() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture peer = fixture("peer", SETTINGS, store);
        commitByHeight(peer.chain, 10, 3);
        peer.sealer.runOnce(); // 1-5, 6-10
        peer.uploader.runOnce();

        Fixture node = fixture("queued", SETTINGS, store);
        commitByHeight(node.chain, 10, 3); // the same blocks, all still queued here
        node.uploader.runOnce(); // lists the peer's segments
        node.bodies().horizon(() -> 10);
        node.sealer.checkNow();
        assertThat(node.strippable()).isZero();
        assertThat(node.bodies().published().orElseThrow().heldBy()).contains("height 1 is not sealed here yet");
        assertThat(node.status()).containsEntry("bodySegmentsFetched", 0).containsEntry("bodySegmentsChecked", 0);
        assertThat(node.chain.store.pruneCursor()).isZero();

        node.sealer.runOnce();
        assertThat(node.sealer.manifests()).extracting(StateHistorySegment.Manifest::to)
                .containsExactlyInAnyOrder(5L, 10L);
        node.uploader.runOnce();
        node.sealer.checkNow();
        assertThat(node.strippable()).isEqualTo(10);
    }

    /**
     * T20: a joiner whose walk reaches a donor segment ending above its tip treats it as not yet, not as a refusal,
     * and counts it once it has caught up, with no restart; never past a height it still has queued for sealing.
     */
    @Test
    void aSegmentEndingAboveTheTipIsNotYetAndCountsOnceCaughtUp() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture donor = fixture("donor", SETTINGS, store);
        commitByHeight(donor.chain, 10, 2);
        donor.sealer.runOnce(); // 1-5, 6-10
        donor.uploader.runOnce();

        Fixture joiner = fixture("joiner", SETTINGS, store);
        commitByHeight(joiner.chain, 7, 2);
        // Joined from a checkpoint at height 7: those heights are not queued here.
        joiner.chain.queue.deleteRange(1, 7);
        joiner.chain.queue.forget(1, 7);
        joiner.uploader.runOnce();
        joiner.bodies().horizon(() -> 10);
        joiner.sealer.checkNow(); // fetches 1-5; the uploader marks it held on its next pass
        joiner.uploader.runOnce();
        joiner.sealer.checkNow();
        assertThat(joiner.strippable()).isEqualTo(5);
        assertThat(joiner.bodies().published().orElseThrow().heldBy()).contains("ends above this node's tip 7");
        assertThat(joiner.status()).containsEntry("bodySegmentsRefused", 0).containsEntry("bodySegmentsFetched", 1);

        commitByHeight(joiner.chain, 3, 2); // caught up: 8-10, queued here
        joiner.sealer.checkNow(); // fetches 6-10
        joiner.uploader.runOnce();
        joiner.sealer.checkNow();
        assertThat(joiner.strippable()).as("the donor's 6-10, below the heights queued here").isEqualTo(7);
        assertThat(joiner.bodies().published().orElseThrow().heldBy()).contains("height 8 is not sealed here yet");
        assertThat(joiner.status()).containsEntry("bodySegmentsRefused", 0).containsEntry("bodySegmentsFetched", 2)
                .containsEntry("bodySegmentsChecked", 2);
    }

    /**
     * Two overlapping store segments over one height: a pass fetches the first, which then only waits for its store
     * marker, and does not fetch the second for the same height.
     */
    @Test
    void oneFetchPerHeightWhileTheFetchedSegmentWaits() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fives = fixture("fives", SETTINGS, store);
        commitByHeight(fives.chain, 10, 2);
        fives.sealer.runOnce(); // 1-5, 6-10
        fives.uploader.runOnce();
        Fixture fours = fixture("fours", SETTINGS.withSealing(4, 1L << 30, 900), store);
        commitByHeight(fours.chain, 10, 2);
        fours.sealer.runOnce(); // 1-4, 5-8
        fours.uploader.runOnce();

        Fixture node = fixture("overlap", SETTINGS, store);
        commitByHeight(node.chain, 10, 2);
        // Joined from a checkpoint at height 10: those heights are not queued here.
        node.chain.queue.deleteRange(1, 10);
        node.chain.queue.forget(1, 10);
        node.uploader.runOnce();
        node.bodies().horizon(() -> 10);
        node.sealer.checkNow();
        assertThat(node.status()).containsEntry("bodySegmentsFetched", 1).containsEntry("bodySegmentsRefused", 0);
        assertThat(node.strippable()).isZero();

        node.uploader.runOnce();
        node.sealer.checkNow(); // 1-5 counts; height 6 fetches one segment and waits for it the same way
        assertThat(node.strippable()).isEqualTo(5);
        assertThat(node.status()).containsEntry("bodySegmentsFetched", 2);

        node.uploader.runOnce();
        node.sealer.checkNow();
        assertThat(node.strippable()).isEqualTo(10);
        assertThat(node.status()).containsEntry("bodySegmentsFetched", 2);
    }

    /**
     * A local segment without a body part is no candidate: a store segment with a body part over the same heights is
     * still tried.
     */
    @Test
    void aStoreSegmentWithABodyPartIsTriedWhereTheLocalOneHasNone() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture peer = fixture(StateHistoryTestChain.open(directory.resolve("bodies-peer"), SETTINGS), store);
        commitByHeight(peer.chain, 5, 2);
        peer.sealer.runOnce(); // 1-5 with a body part
        peer.uploader.runOnce();

        Path ledger = directory.resolve("local-without-bodies");
        StateHistoryTestChain before = StateHistoryTestChain.open(ledger, SETTINGS.withArchiveBodies(false));
        commitByHeight(before, 5, 2);
        before.sealer().runOnce(); // 1-5 without one
        before.store.close();
        Fixture node = fixture(StateHistoryTestChain.open(ledger, SETTINGS), store);
        node.uploader.runOnce();
        node.bodies().horizon(() -> 5);
        node.sealer.checkNow();
        assertThat(node.status()).containsEntry("bodySegmentsFetched", 1);
        node.uploader.runOnce();
        node.sealer.checkNow();
        assertThat(node.strippable()).isEqualTo(5);
    }

    /** D7 rule 4: with the body archive, a segment above the body cursor stays locally whatever the stores hold. */
    @Test
    void retentionKeepsSegmentsAboveTheBodyCursor() throws Exception {
        Fixture fixture = fixture("rule4", SETTINGS.withSnapshots(5, 2), new MemoryHistoryStore());
        commit(fixture.chain, 21, 1);
        fixture.sealer.runOnce();
        StateHistoryFolder folder = fixture.folder;
        for (int pass = 0; pass < 5; pass++) {
            folder.runOnce();
        }
        fixture.uploader.runOnce();
        fixture.uploader.runOnce();
        for (Path snapshot : StateHistoryFolderTest.snapshots(fixture.chain)) {
            new LocalStateHistorySource(fixture.archive()).mark(StateHistorySource.VERIFIED,
                    StateHistorySource.Kind.SNAPSHOT, snapshot.getFileName().toString(),
                    "{}".getBytes(StandardCharsets.UTF_8));
        }
        fixture.chain.clock.addAndGet(TimeUnit.DAYS.toMillis(30));
        folder.runOnce();
        assertThat(fixture.sealer.segmentDirectories()).as("cursor 0: every segment stays").hasSize(4);

        fixture.bodies().horizon(() -> 21);
        fixture.sealer.checkNow();
        fixture.chain.store.pruneBodiesBelow(10, 1_000, Long.MAX_VALUE);
        folder.runOnce();
        List<String> left;
        try (Stream<Path> listed = Files.list(fixture.archive().resolve(StateHistorySegment.SEGMENTS))) {
            left = listed.map(path -> path.getFileName().toString().split("-")[0]).toList();
        }
        assertThat(left).as("below the cursor retention applies; above it everything stays")
                .doesNotContain("1", "6").contains("11", "16");
    }

    /**
     * T20: each strip stops at 1,000 blocks or its time budget; a partial strip, a crash between seal and strip, and a
     * restart resume from the body cursor with archived-through recomputed, never trusted from before.
     */
    @Test
    void theStripIsBoundedAndResumesFromTheCursorAfterARestart() throws Exception {
        Path ledger = directory.resolve("bounded");
        StateHistorySettings large = SETTINGS.withSealing(2_000, 1L << 30, 900);
        Fixture fixture = fixture(StateHistoryTestChain.open(ledger, large), new MemoryHistoryStore());
        for (int height = 0; height < 2_400; height++) {
            fixture.chain.commit(Map.of(), StateHistoryTestChain.signedMessages(CHAIN, "payments", ++senderSeq, 1, 8));
        }
        fixture.sealer.runOnce(); // 1-2000
        fixture.uploader.runOnce();
        fixture.bodies().horizon(() -> 2_400);
        fixture.sealer.checkNow();
        assertThat(fixture.strippable()).isEqualTo(2_000);

        assertThat(fixture.chain.store.pruneBodiesBelow(2_000, AppLedgerRuntime.BODY_STRIP_MAX_BLOCKS,
                AppLedgerRuntime.BODY_STRIP_BUDGET_NANOS)).isLessThanOrEqualTo(1_000);
        long afterFirst = fixture.chain.store.pruneCursor();
        assertThat(afterFirst).isBetween(1L, 1_000L);
        assertThat(fixture.chain.store.pruneBodiesBelow(2_000, 1_000, 0)).as("a spent budget: one block").isEqualTo(1);
        assertThat(AppLedgerRuntime.BODY_STRIP_MAX_BLOCKS).isEqualTo(1_000);
        assertThat(AppLedgerRuntime.BODY_STRIP_BUDGET_NANOS).isEqualTo(TimeUnit.MILLISECONDS.toNanos(250));

        // Restart mid-strip: nothing of archived-through survives; the cursor does.
        fixture.uploader.close();
        fixture.folder.close();
        fixture.sealer.close();
        StateHistoryTestChain reopened = fixture.chain.reopen();
        Fixture again = fixture(reopened, new MemoryHistoryStore[]{fixture.stores.get(0)});
        assertThat(again.chain.store.pruneCursor()).isEqualTo(afterFirst + 1);
        assertThat(again.strippable()).isEqualTo(Long.MIN_VALUE);
        again.uploader.runOnce();
        again.bodies().horizon(() -> 2_400);
        again.sealer.checkNow();
        assertThat(again.strippable()).isEqualTo(2_000);
        while (again.chain.store.pruneCursor() < 2_000) {
            assertThat(again.chain.store.pruneBodiesBelow(again.strippable(), 1_000, Long.MAX_VALUE)).isPositive();
        }
        assertThat(again.chain.store.pruneCursor()).isEqualTo(2_000);
        assertThat(again.chain.store.block(2_001).orElseThrow().messages().get(0).getBody()).isNotEmpty();
    }

    /**
     * N8: a coverage pass spends at most its time budget on segments it has not checked yet, and always checks one;
     * the next pass continues, so a large backlog is checked over several passes.
     */
    @Test
    void aCoveragePassStopsAtItsTimeBudgetAndTheNextContinues() throws Exception {
        Fixture fixture = fixture("budget", SETTINGS, new MemoryHistoryStore());
        commit(fixture.chain, 22, 2);
        fixture.sealer.runOnce(); // 1-5, 6-10, 11-15, 16-20
        fixture.uploader.runOnce();
        fixture.bodies().horizon(() -> 22);
        // Every reading of the clock is a budget later: each pass makes the one check it always may, then stops.
        fixture.bodies().nanoClock(() -> fixture.nanos().addAndGet(StateHistoryBodyArchive.PASS_BUDGET_NANOS + 1));
        for (long through : new long[]{5, 10, 15}) {
            fixture.sealer.checkNow();
            StateHistoryBodyArchive.Published published = fixture.bodies().published().orElseThrow();
            assertThat(published.through()).isEqualTo(through);
            assertThat(published.heldBy()).contains("time budget is spent at height " + (through + 1));
        }
        fixture.sealer.checkNow();
        assertThat(fixture.bodies().published().orElseThrow().through()).isEqualTo(20);
        assertThat(fixture.bodies().published().orElseThrow().heldBy()).doesNotContain("time budget");
        assertThat(fixture.status()).containsEntry("bodySegmentsChecked", 4).containsEntry("bodySegmentsStoreChecked",
                4);
    }

    /**
     * N8: the budget is weighed once per height, so a candidate that keeps failing does not keep a later candidate of
     * the same height from being tried once the budget is spent.
     */
    @Test
    void aSpentBudgetStillTriesEveryCandidateOfTheHeight() throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Fixture fives = fixture("fives", SETTINGS, store);
        commitByHeight(fives.chain, 10, 2);
        fives.sealer.runOnce(); // 1-5, 6-10
        fives.uploader.runOnce();
        Fixture fours = fixture("fours", SETTINGS.withSealing(4, 1L << 30, 900), store);
        commitByHeight(fours.chain, 10, 2);
        fours.sealer.runOnce(); // 1-4, 5-8
        fours.uploader.runOnce();
        // 1-5, tried first for height 1, cannot be fetched.
        String damaged = fives.segment(1).getFileName().toString();
        String key = store.objects.keySet().stream().filter(k -> k.contains(damaged) && k.endsWith("bodies-0.zst"))
                .findFirst().orElseThrow();
        store.objects.get(key)[3] ^= 1;

        Fixture node = fixture("spent", SETTINGS, store);
        commitByHeight(node.chain, 10, 2);
        // Joined from a checkpoint at height 10: those heights are not queued here.
        node.chain.queue.deleteRange(1, 10);
        node.chain.queue.forget(1, 10);
        node.uploader.runOnce();
        node.bodies().horizon(() -> 10);
        node.bodies().nanoClock(() -> node.nanos().addAndGet(StateHistoryBodyArchive.PASS_BUDGET_NANOS + 1));
        node.sealer.checkNow(); // 1-5 fails; 1-4 is fetched in the same pass
        node.uploader.runOnce();
        node.sealer.checkNow();
        assertThat(node.strippable()).isEqualTo(4);
        assertThat(node.bodies().published().orElseThrow().heldBy()).contains("time budget is spent at height 5");
    }

    /**
     * T20's latency clause: with a cold backlog of large blocks, each strip tick on the runtime's single-thread
     * executor stops at 1,000 blocks or about 250 ms, and a proposal sharing that executor waits at most for one
     * tick; the median proposal waits, and commits, as long as without strips. A wall-clock measurement, so not part
     * of {@code test}: run it with {@code ./gradlew :framework:core:adr076T20Benchmark}.
     */
    @Test
    @Tag("adr076-t20")
    void aColdLargeBacklogKeepsEveryTickBoundedAndProposalsWaitAtMostOneTick() throws Exception {
        int backlog = 2_400;
        StateHistoryTestChain building = StateHistoryTestChain.open(directory.resolve("cold"),
                SETTINGS.withSealing(10_000, 1L << 30, 900));
        for (int height = 0; height < backlog; height++) {
            building.commit(Map.of(), StateHistoryTestChain.signedMessages(CHAIN, "payments", senderSeq + 1, 16,
                    4_096));
            senderSeq += 16;
        }
        // Cold: a restart, so no block of the backlog is in the store's caches.
        StateHistoryTestChain chain = building.reopen();
        closing.add(chain);
        java.util.concurrent.ScheduledExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        closing.add(executor::shutdownNow);
        long proposalPeriodMs = 100;

        List<long[]> baseline = proposals(chain, executor, proposalPeriodMs, 20, null);

        List<long[]> ticks = java.util.Collections.synchronizedList(new ArrayList<>());
        Runnable tick = () -> {
            long before = chain.store.pruneCursor();
            if (before >= backlog) {
                return;
            }
            long started = System.nanoTime();
            chain.store.pruneBodiesBelow(backlog, AppLedgerRuntime.BODY_STRIP_MAX_BLOCKS,
                    AppLedgerRuntime.BODY_STRIP_BUDGET_NANOS);
            ticks.add(new long[]{chain.store.pruneCursor() - before, System.nanoTime() - started});
        };
        List<long[]> stripping = proposals(chain, executor, proposalPeriodMs, Integer.MAX_VALUE,
                () -> chain.store.pruneCursor() >= backlog, tick);

        assertThat(chain.store.pruneCursor()).isEqualTo(backlog);
        assertThat(ticks).as("the backlog takes more than one tick").hasSizeGreaterThan(1);
        for (long[] one : ticks) {
            assertThat(one[0]).as("blocks in one tick").isLessThanOrEqualTo(AppLedgerRuntime.BODY_STRIP_MAX_BLOCKS);
            // About 250 ms: the budget is checked between blocks, so one cold block may run past it.
            assertThat(TimeUnit.NANOSECONDS.toMillis(one[1])).as("one tick, ms").isLessThan(500);
        }
        // A proposal never waits longer than one tick, and the median one meets none. Commit time is gated by its
        // median only: a single commit can stall on an fsync whatever the tick does.
        long slowestTick = ticks.stream().mapToLong(one -> one[1]).max().orElse(0);
        long margin = TimeUnit.MILLISECONDS.toNanos(25);
        assertThat(median(stripping, 0)).as("median proposal wait, ns")
                .isLessThanOrEqualTo(2 * median(baseline, 0) + margin);
        assertThat(max(stripping, 0)).as("longest proposal wait, ns").isLessThanOrEqualTo(
                Math.max(max(baseline, 0), slowestTick) + TimeUnit.MILLISECONDS.toNanos(200));
        assertThat(median(stripping, 1)).as("median commit time, ns")
                .isLessThanOrEqualTo(2 * median(baseline, 1) + margin);
        System.out.printf("T20 latency: %d ticks, slowest %d ms; without a strip: wait p50/max %d/%d ms, commit"
                        + " p50/max %d/%d ms; with strips: wait p50/max %d/%d ms, commit p50/max %d/%d ms%n",
                ticks.size(), millis(slowestTick), millis(median(baseline, 0)), millis(max(baseline, 0)),
                millis(median(baseline, 1)), millis(max(baseline, 1)), millis(median(stripping, 0)),
                millis(max(stripping, 0)), millis(median(stripping, 1)), millis(max(stripping, 1)));
    }

    /**
     * Commits a small block {@code periodMs} after the previous one ended, on {@code executor}, as the runtime
     * schedules its proposal, and returns how long each waited past its due time to start: {@code count} of them, or,
     * with {@code tick} also run on the executor every 20 periods (the retention tick's 30 s against 1 s blocks,
     * scaled), until {@code done}. Each entry is {@code {wait, commit time}} in nanoseconds: a commit's own duration
     * (a slow fsync) is not a wait; only what holds the executor is.
     */
    private List<long[]> proposals(StateHistoryTestChain chain, java.util.concurrent.ScheduledExecutorService executor,
                                 long periodMs, int count, java.util.function.BooleanSupplier done, Runnable... tick)
            throws Exception {
        List<long[]> waits = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        long period = TimeUnit.MILLISECONDS.toNanos(periodMs);
        long[] due = {System.nanoTime() + period};
        java.util.concurrent.ScheduledFuture<?> proposing = executor.scheduleWithFixedDelay(() -> {
            long started = System.nanoTime();
            chain.commit(Map.of(), StateHistoryTestChain.signedMessages(CHAIN, "payments", ++senderSeq, 1, 40));
            long ended = System.nanoTime();
            waits.add(new long[]{Math.max(0, started - due[0]), ended - started});
            due[0] = ended + period;
            if (waits.size() >= count || done != null && done.getAsBoolean()) {
                finished.countDown();
            }
        }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        java.util.concurrent.ScheduledFuture<?> ticking = tick.length == 0 ? null
                : executor.scheduleWithFixedDelay(tick[0], periodMs / 2, 20 * periodMs, TimeUnit.MILLISECONDS);
        assertThat(finished.await(240, TimeUnit.SECONDS)).isTrue();
        proposing.cancel(false);
        if (ticking != null) {
            ticking.cancel(false);
        }
        executor.submit(() -> { }).get(); // the last run has finished
        return new ArrayList<>(waits);
    }

    private static long median(List<long[]> samples, int column) {
        long[] sorted = samples.stream().mapToLong(sample -> sample[column]).sorted().toArray();
        return sorted[sorted.length / 2];
    }

    private static long max(List<long[]> samples, int column) {
        return samples.stream().mapToLong(sample -> sample[column]).max().orElse(0);
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    /** D11: without a store the archive is DEGRADED and nothing is strippable. */
    @Test
    void noStoreIsDegradedAndStripsNothing() throws Exception {
        StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("no-store"), SETTINGS);
        closing.add(chain);
        StateHistorySealer sealer = chain.sealer();
        closing.add(sealer);
        commit(chain, 6, 1);
        sealer.runOnce();
        StateHistoryBodyArchive bodies = sealer.bodies().orElseThrow();
        bodies.horizon(() -> 6);
        sealer.checkNow();
        assertThat(bodies.strippableThrough()).isZero();
        Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(chain.store.tipHeight()));
        sealer.addStatus(status, chain.store.tipHeight());
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("bodyArchiveDegraded",
                StateHistoryBodyArchive.NO_STORE);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private void commit(StateHistoryTestChain chain, int blocks, int messages) {
        for (int block = 0; block < blocks; block++) {
            chain.commit(StateHistoryTestChain.payments(chain.store.tipHeight() + 1, 2, new java.util.Random(block)),
                    StateHistoryTestChain.signedMessages(CHAIN, "payments", senderSeq + 1, messages, 40));
            senderSeq += messages;
        }
    }

    /** Blocks that depend only on their height: two chains committing them hold the same blocks and roots. */
    private static void commitByHeight(StateHistoryTestChain chain, int blocks, int messages) {
        for (int block = 0; block < blocks; block++) {
            long height = chain.store.tipHeight() + 1;
            chain.commit(StateHistoryTestChain.payments(height, 2, new java.util.Random(height)),
                    StateHistoryTestChain.signedMessages(CHAIN, "payments", (height - 1) * messages + 1, messages,
                            40));
        }
    }

    private Fixture fixture(String name, StateHistorySettings settings, MemoryHistoryStore... stores) {
        return fixture(StateHistoryTestChain.withTrieRoots(directory.resolve(name), settings), stores);
    }

    private Fixture fixture(StateHistoryTestChain chain, MemoryHistoryStore... stores) {
        closing.add(chain);
        StateHistorySealer sealer = chain.sealer();
        closing.add(sealer);
        // The monotonic clock of archived-through's age, moved by the test on its own.
        java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        sealer.bodies().ifPresent(bodies -> bodies.nanoClock(nanos::get));
        StateHistoryFolder folder = chain.store.stateHistoryFolder(chain.settings, CHAIN, chain.clock::get,
                () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        closing.add(folder);
        Fixture fixture = new Fixture(chain, sealer, folder, null, List.of(stores), chain.settings, nanos);
        if (stores.length == 0) {
            return fixture;
        }
        StateHistoryUploader uploader = chain.store.stateHistoryUploader(chain.settings, CHAIN, fixture.openStores(),
                chain.clock::get, StateHistoryUploader.Faults.NONE);
        closing.add(uploader);
        return new Fixture(chain, sealer, folder, uploader, List.of(stores), chain.settings, nanos);
    }

    private record Fixture(StateHistoryTestChain chain, StateHistorySealer sealer, StateHistoryFolder folder,
                           StateHistoryUploader uploader, List<MemoryHistoryStore> stores,
                           StateHistorySettings settings, java.util.concurrent.atomic.AtomicLong nanos) {
        StateHistoryBodyArchive bodies() {
            return sealer.bodies().orElseThrow();
        }

        long strippable() {
            return bodies().strippableThrough();
        }

        Path archive() {
            return StateHistoryFolderTest.archive(chain);
        }

        Path segment(long from) {
            return sealer.segmentDirectories().values().stream()
                    .filter(path -> path.getFileName().toString().startsWith(from + "-")).findFirst().orElseThrow();
        }

        StateHistoryStores openStores() {
            List<StateHistoryStores.Target> targets = new ArrayList<>();
            List<String> aliases = settings.upload().stores();
            for (int index = 0; index < stores.size(); index++) {
                targets.add(new StateHistoryStores.Target(aliases.get(index), "memory", stores.get(index)));
            }
            return new StateHistoryStores(targets, NAMESPACE);
        }

        Map<String, Object> status() {
            long tip = chain.store.tipHeight();
            Map<String, Object> status = new LinkedHashMap<>(chain.queue.status(tip));
            sealer.addStatus(status, tip);
            return status;
        }
    }
}
