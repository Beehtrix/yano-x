package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sink.FinalizedStreamSink;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 §8 resync on real runtimes and stores. A healthy donor's stopped store is snapshotted offline and signed
 * with the donor's key; a stranded member (another key) exports its own records against that snapshot, its store is
 * replaced by the snapshot, and the first start verifies the manifest, binds the store, discards the donor's records
 * above the tip, imports the member's own from its sidecar, and only then writes the verified marker.
 *
 * <p>The member joins the donor after the snapshot's tip ({@code member_epochs}), so one runtime certifies the donor's
 * blocks alone and both keys are configured, trusted members. The donor is the fixed proposer on both nodes, as the
 * consensus profile requires (ADR-073 D9).
 */
@Timeout(120)
class ResyncRestoreTest {
    private static final String CHAIN_ID = "resync";
    private static final long MAGIC = 424244;
    private static final byte[] DONOR_SEED = filled(31);
    private static final String DONOR = key(DONOR_SEED);
    private static final byte[] MEMBER_SEED = filled(32);
    private static final String MEMBER = key(MEMBER_SEED);
    private static final String OTHER = key(filled(33));
    private static final byte[] DONOR_OBSERVATION = "donor-journal".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OWN_OBSERVATION = "own-journal".getBytes(StandardCharsets.UTF_8);
    private static final String SINK = "audit";
    private static final String OTHER_SINK = "ledger-export";
    private static final byte[] DONOR_LOCK_HASH = filled(44);

    @TempDir
    Path directory;
    private StateCommitmentIdentity identity;

    /**
     * A member restores a donor's snapshot: the donor's records above the tip (its promises, delivery cursors and
     * pending anchor round) are gone; the member's own (its timeout, vote lock and prepared certificate, its journal,
     * its sink cursor no later than the tip) are in, and the store passes verification.
     */
    @Test
    void crossMemberRestoreKeepsOnlyTheMembersOwnRecords() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot);

        assertThat(AppChainCutover.verifySnapshot(store, CHAIN_ID, Set.of(DONOR, MEMBER))).isEqualTo(2);
        start(base, MEMBER_SEED);

        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
        assertThat(store.resolve(SnapshotManifest.RESTORE_IN_PROGRESS)).doesNotExist();
        try (AppLedgerStore ledger = open(store)) {
            // The donor's promises and progress above the tip: gone.
            assertThat(ledger.metaBytes("vote_lock_3")).isNull();
            assertThat(ledger.prepareVoteLock(3)).isEmpty();
            assertThat(ledger.metaBytes("consensus_timeout_3_1_" + DONOR)).isNull();
            assertThat(ledger.observationRuntimeGet(DONOR_OBSERVATION)).isNull();
            assertThat(ledger.metaBytes("webhook_cursor_hook")).isNull();
            assertThat(ledger.metaBytes("anchor_pending_v1")).isNull();
            // This member's own, from its sidecar.
            assertThat(ledger.metaBytes("consensus_timeout_3_1_" + MEMBER)).isEqualTo(new byte[]{7});
            assertThat(ledger.metaBytes("vote_lock_4")).isEqualTo(new byte[]{8});
            assertThat(ledger.metaBytes("consensus_highest_prepared_3")).as("its own, not the donor's")
                    .isEqualTo(new byte[]{10});
            assertThat(ledger.observationRuntimeGet(OWN_OBSERVATION)).isEqualTo(new byte[]{9});
            assertThat(ledger.metaLong(SinkRunner.cursorKeyFor(SINK), -1))
                    .as("own cursor 5, never past the tip 2; not the donor's 1").isEqualTo(2);
            assertThat(ledger.metaLong(SinkRunner.cursorKeyFor(OTHER_SINK), -1))
                    .as("own cursor 1; not the tip 2 nor the donor's 0").isEqualTo(1);
        }
    }

    /**
     * The stranded store's own-sequence mark travels in the sidecar, and the restored store keeps the higher of the
     * two marks, so the member never signs a second message under a seq it already used.
     */
    @Test
    void ownSequenceMarkTravelsInTheSidecar() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path stranded = strandedStore();
        String markKey = "own_seq_mark_" + MEMBER;
        try (AppLedgerStore ledger = open(stranded)) {
            ledger.metaPutLongSync(markKey, 500);
        }
        Path store = strandedStoreReplacedBySnapshot(directory.resolve("member-mark"), snapshot);
        ResyncSidecar sidecar = ResyncSidecar.read(store);
        assertThat(sidecar.ownSeqMark).as("exported, and read back from the file").isEqualTo(500);

        try (AppLedgerStore ledger = open(store)) {
            ledger.metaPutLongSync(markKey, 100); // the donor's view of this member's seqs
            ResyncSidecar.apply(ledger, 2, sidecar);
            assertThat(ledger.metaLong(markKey, 0)).as("the stranded store's higher mark").isEqualTo(500);
            ledger.metaPutLongSync(markKey, 900);
            ResyncSidecar.apply(ledger, 2, sidecar);
            assertThat(ledger.metaLong(markKey, 0)).as("a higher retained mark stays").isEqualTo(900);
        }
    }

    /**
     * The own-sequence mark is required (sidecar version 2): a sidecar without it, or of version 1, is refused and the
     * operator is told to export it again from the stranded store; an explicit 0 is a valid mark.
     */
    @Test
    void sidecarWithoutTheOwnSequenceMarkIsRefused() throws Exception {
        ResyncSidecar zero = new ResyncSidecar(CHAIN_ID, MEMBER, 0, new byte[0], 0, Map.of(), Map.of(), Map.of(), 0);
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode root =
                (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(zero.toJson());
        assertThat(root.path("version").asInt()).isEqualTo(2);
        assertThat(ResyncSidecar.fromJson(zero.toJson()).ownSeqMark).as("an explicit 0").isZero();

        root.remove("ownSeqMark");
        assertThatThrownBy(() -> ResyncSidecar.fromJson(json.writeValueAsBytes(root)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("own-sequence mark").hasMessageContaining("stranded member's stopped store");
        root.put("version", 1);
        assertThatThrownBy(() -> ResyncSidecar.fromJson(json.writeValueAsBytes(root)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("version 1").hasMessageContaining("stranded member's stopped store");
    }

    /** A restore of this member's own snapshot keeps its records: nothing is discarded or imported. */
    @Test
    void ownSnapshotRestoreKeepsItsLock() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("donor-again");
        Path store = base.resolve(CHAIN_ID);
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN_ID), DONOR);

        start(base, DONOR_SEED);

        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
        try (AppLedgerStore ledger = open(store)) {
            AppLedgerStore.PrepareVoteLock lock = ledger.prepareVoteLock(3).orElseThrow(
                    () -> new AssertionError("its own lock is gone"));
            assertThat(lock.view()).isEqualTo(1L);
            assertThat(lock.blockHash()).hasSize(32).isEqualTo(DONOR_LOCK_HASH);
            assertThat(ledger.metaBytes("consensus_timeout_3_1_" + DONOR)).isEqualTo(new byte[]{2});
            assertThat(ledger.observationRuntimeGet(DONOR_OBSERVATION)).isEqualTo(new byte[]{5});
        }

        // A sidecar beside its own snapshot would be ignored: the start refuses instead.
        recopy(snapshot, store);
        new ResyncSidecar(CHAIN_ID, DONOR, 2, tipHash(snapshot), 0, Map.of(), Map.of(), Map.of()).write(store);
        assertStartRefused(base, DONOR_SEED, "A sidecar goes with a donor's snapshot");
    }

    /** A sidecar of another member, or exported against another snapshot, refuses the start. */
    @Test
    void sidecarOfAnotherMemberOrAnotherSnapshotIsRefused() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot);
        byte[] tipHash = tipHash(snapshot);

        replaceSidecar(snapshot, store, new ResyncSidecar(CHAIN_ID, OTHER, 2, tipHash, 0, Map.of(), Map.of(),
                Map.of()));
        assertStartRefused(base, MEMBER_SEED, "holds member " + OTHER + "'s records");

        replaceSidecar(snapshot, store, new ResyncSidecar(CHAIN_ID, MEMBER, 1, tipHash, 0, Map.of(), Map.of(),
                Map.of()));
        assertStartRefused(base, MEMBER_SEED, "exported against another snapshot (height 1)");

        byte[] otherHash = tipHash.clone();
        otherHash[0] ^= 1;
        replaceSidecar(snapshot, store, new ResyncSidecar(CHAIN_ID, MEMBER, 2, otherHash, 0, Map.of(), Map.of(),
                Map.of()));
        assertStartRefused(base, MEMBER_SEED, "exported against another snapshot (height 2)");

        replaceSidecar(snapshot, store, new ResyncSidecar(CHAIN_ID, MEMBER, 2, tipHash, 0, Map.of(), Map.of(),
                Map.of()));
        start(base, MEMBER_SEED);
    }

    /** A crash after the import reached disk, before the verified marker: the next start refuses clearly. */
    @Test
    void crashBetweenTheImportAndTheVerifiedMarkerIsRefusedUntilRecopied() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot);

        AppLedgerRuntime crashing = runtime(base, MEMBER_SEED);
        crashing.injectAfterResyncImport(() -> {
            throw new IllegalStateException("crash after the import");
        });
        try {
            assertThatThrownBy(crashing::start).hasStackTraceContaining("crash after the import");
        } finally {
            crashing.close();
        }
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).doesNotExist();
        assertStartRefused(base, MEMBER_SEED, "Move this half-restored directory to an archive path");

        recopy(snapshot, store);
        start(base, MEMBER_SEED);
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
    }

    /** A copied snapshot whose file was changed fails the offline check before any start. */
    @Test
    void verifySnapshotRefusesAChangedFile() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path copy = directory.resolve("copy").resolve(CHAIN_ID);
        copyTree(snapshot, copy);
        try (Stream<Path> files = Files.list(copy)) {
            Path sst = files.filter(file -> file.getFileName().toString().endsWith(".sst")).findFirst()
                    .orElseThrow();
            Files.write(sst, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
        }

        assertThatThrownBy(() -> AppChainCutover.verifySnapshot(copy, CHAIN_ID, Set.of(DONOR, MEMBER)))
                .hasMessageContaining("do not match the manifest");
    }

    /**
     * The export finds where the stranded store forked from the snapshot. After the restore, the member's sink
     * resumes before that height: the first block it delivers is the group's block at the fork height.
     */
    @Test
    void sinkReplaysTheCanonicalBlockAtTheForkHeight() throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 1, "d");
        Path atOne = directory.resolve("snapshot-at-one");
        AppLedgerRuntime donor = runtime(donorBase, DONOR_SEED);
        try {
            donor.start();
            donor.snapshot(atOne.toString());
        } finally {
            donor.close();
        }
        // The stranded copy finalized another block at height 2, and its sink delivered it.
        Path strandedBase = directory.resolve("stranded");
        Path stranded = strandedBase.resolve(CHAIN_ID);
        copyTree(atOne, stranded);
        AppChainCutover.adopt(stranded, CutoverMarker.genesis(CHAIN_ID), DONOR);
        runTo(strandedBase, 2, "forked");
        try (AppLedgerStore ledger = open(stranded)) {
            ledger.metaPutLong(SinkRunner.cursorKeyFor(SINK), 2);
        }
        runTo(donorBase, 2, "canonical");
        handOverAfterTheTip(donorBase.resolve(CHAIN_ID));
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorBase.resolve(CHAIN_ID), snapshot, CHAIN_ID,
                new AppMessageSigner(HexFormat.of().formatHex(DONOR_SEED)));

        ResyncSidecar sidecar = AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot);

        assertThat(sidecar.aboveHeight).isEqualTo(2);
        assertThat(sidecar.forkHeight).isEqualTo(2);
        Path base = directory.resolve("member");
        Path store = base.resolve(CHAIN_ID);
        Files.createDirectories(base);
        Files.move(ResyncSidecar.pathFor(stranded), ResyncSidecar.pathFor(store));
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN_ID), MEMBER);
        start(base, MEMBER_SEED);

        byte[] canonical;
        try (AppLedgerStore group = open(donorBase.resolve(CHAIN_ID))) {
            canonical = AppBlockCodec.blockHash(group.block(2).orElseThrow());
        }
        List<AppBlock> delivered = new ArrayList<>();
        try (AppLedgerStore ledger = open(store)) {
            SinkRunner runner = new SinkRunner(new Recording(delivered), SINK, ledger,
                    LoggerFactory.getLogger(getClass()));
            SinkRunner.initializeCursors(ledger, List.of(runner));
            runner.deliveryTick();
            runner.requestShutdown();
        }
        assertThat(delivered).isNotEmpty();
        AppBlock first = delivered.getFirst();
        assertThat(first.height()).isEqualTo(2);
        assertThat(AppBlockCodec.blockHash(first)).as("the group's block, not the stranded one")
                .isEqualTo(canonical);
        assertThat(new String(first.messages().getFirst().getBody(), StandardCharsets.UTF_8))
                .startsWith("canonical");
    }

    /**
     * #137 with ADR-068 resync (Fable/Codex): a forked store keeps its own consensus records only for its open height
     * and its two newest committed heights. With the snapshot's tip S exactly RETAINED_HEIGHTS below the store's tip
     * T the sidecar is complete; one height further it would silently omit the member's own records at a height the
     * restore reopens, so the export refuses it.
     */
    @Test
    void exportRefusesASnapshotMoreThanTheRetainedHeightsBelowAForkedStoresTip() throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 1, "d");
        Path atOne = directory.resolve("snapshot-at-one");
        AppLedgerRuntime donor = runtime(donorBase, DONOR_SEED);
        try {
            donor.start();
            donor.snapshot(atOne.toString());
        } finally {
            donor.close();
        }
        Path strandedBase = directory.resolve("stranded");
        Path stranded = strandedBase.resolve(CHAIN_ID);
        copyTree(atOne, stranded);
        AppChainCutover.adopt(stranded, CutoverMarker.genesis(CHAIN_ID), DONOR);
        runTo(donorBase, 2, "canonical");
        handOverAfterTheTip(donorBase.resolve(CHAIN_ID));
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorBase.resolve(CHAIN_ID), snapshot, CHAIN_ID,
                new AppMessageSigner(HexFormat.of().formatHex(DONOR_SEED)));

        // T - S = 2: the first height the sidecar needs (S + 1 = 3) is still retained.
        runTo(strandedBase, 4, "forked");
        try (AppLedgerStore ledger = open(stranded)) {
            ledger.metaPutBytesSync("vote_lock_3", new byte[]{3});
        }
        ResyncSidecar complete = AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot);
        assertThat(complete.aboveHeight).isEqualTo(2);
        assertThat(complete.forkHeight).isEqualTo(2);
        assertThat(complete.meta).containsKey("vote_lock_3");
        Files.delete(ResyncSidecar.pathFor(stranded));

        // T - S = 3: the store no longer holds its records at height 3.
        runTo(strandedBase, 5, "forked-further");
        assertThatThrownBy(() -> AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the snapshot from a donor at or above this store's tip - 2")
                .hasMessageContaining("If no such donor exists, the group is behind this member's certified branch; "
                        + "stop and investigate");
        assertThat(ResyncSidecar.pathFor(stranded)).doesNotExist();
    }

    /** The export refuses a sink that would resume below the bodies the snapshot keeps. */
    @Test
    void exportRefusesASinkBelowThePrunedBodies() throws Exception {
        Path snapshot = donorSnapshotWithPromises(2);
        Path stranded = strandedStore();
        try (AppLedgerStore ledger = open(stranded)) {
            ledger.metaPutLong(SinkRunner.cursorKeyFor(SINK), 1);
            ledger.metaPutLong(SinkRunner.cursorKeyFor(OTHER_SINK), 2);
        }

        assertThatThrownBy(() -> AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot))
                .hasMessageContaining("Take the snapshot from a donor that keeps those bodies")
                .hasMessageContaining("--drop-sink-cursor " + SinkRunner.cursorKeyFor(SINK));
        assertThat(ResyncSidecar.pathFor(stranded)).doesNotExist();

        // A sink that is no longer configured: its cursor is left out (OTHER_SINK's resumes at 1, kept bodies).
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot,
                Set.of(SinkRunner.cursorKeyFor(SINK)));
        assertThat(sidecar.sinkCursors).doesNotContainKey(SinkRunner.cursorKeyFor(SINK));
    }

    /** A store on the snapshot's own branch, at or above its tip, is not stranded: the export refuses it. */
    @Test
    void exportRefusesAStoreThatIsNeitherForkedNorBehind() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path sameBranch = directory.resolve("same-branch").resolve(CHAIN_ID);
        copyTree(snapshot, sameBranch);

        assertThatThrownBy(() -> AppChainCutover.exportSidecar(sameBranch, CHAIN_ID, MEMBER, snapshot))
                .hasMessageContaining("not forked from or behind this snapshot")
                .hasMessageContaining("restart the member, or choose a donor at or above its tip");
        assertThat(ResyncSidecar.pathFor(sameBranch)).doesNotExist();
    }

    /** An offline snapshot signed with a key other than the one the store's cutover marker names is refused. */
    @Test
    void offlineSnapshotRefusesAnotherMembersKey() throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 2, "m");
        Path donorStore = donorBase.resolve(CHAIN_ID);
        // The stop-all cutover marked the donor's store for the donor, with the target at its tip.
        new CutoverMarker(CHAIN_ID, CutoverMarker.ORIGIN_CUTOVER, DONOR, 2, tipHash(donorStore), 0, new byte[0], 0,
                -1, Set.of(DONOR), 1, 4_194_304, 65_536, BuildIdentity.current(), "").write(donorStore);

        assertThatThrownBy(() -> AppChainCutover.snapshot(donorStore, directory.resolve("signed-by-member"),
                CHAIN_ID, new AppMessageSigner(HexFormat.of().formatHex(MEMBER_SEED))))
                .hasMessageContaining("cutover marker names member " + DONOR);
        assertThat(directory.resolve("signed-by-member")).doesNotExist();
        assertThat(directory.resolve("signed-by-member.partial")).doesNotExist();
        assertThat(AppChainCutover.snapshot(donorStore, directory.resolve("signed-by-donor"), CHAIN_ID,
                new AppMessageSigner(HexFormat.of().formatHex(DONOR_SEED)))).isEqualTo(2);
    }

    /**
     * An offline snapshot names the newest anchor confirmation still on L1's canonical chain, not one rolled back on
     * L1 that {@code anchor_last_*} still names, and the offline check binds the copy to it.
     */
    @Test
    void offlineSnapshotNamesTheNewestCanonicalAnchor() throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 2, "m");
        Path donorStore = donorBase.resolve(CHAIN_ID);
        try (AppLedgerStore ledger = open(donorStore)) {
            ledger.metaPutAll(Map.of("anchor_last_height", 2L), Map.of(
                    "anchor_last_tx", "bb".repeat(32).getBytes(StandardCharsets.UTF_8),
                    AnchorConfirmations.META_KEY, AnchorConfirmations.encode(List.of(
                            new AnchorConfirmations.Confirmation(1, 1, "aa".repeat(32), 100, filled(1), filled(2)),
                            new AnchorConfirmations.Confirmation(2, 2, "bb".repeat(32), 200, filled(3), null)))));
        }
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorStore, snapshot, CHAIN_ID, new AppMessageSigner(
                HexFormat.of().formatHex(DONOR_SEED)));

        var manifest = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                snapshot.resolve(SnapshotManifest.MANIFEST_FILE).toFile());
        assertThat(manifest.path("lastAnchorTx").asText()).isEqualTo("aa".repeat(32));
        assertThat(manifest.path("lastAnchorToHeight").asLong()).isEqualTo(1);
        assertThat(AppChainCutover.verifySnapshot(snapshot, CHAIN_ID, Set.of(DONOR))).isEqualTo(2);
    }

    /** A signing-key file that is not a 32-byte hex seed is refused, and its text appears in no output. */
    @Test
    void snapshotRefusesAKeyFileThatIsNotASeedWithoutEchoingIt() throws Exception {
        String text = "c0ffee".repeat(10) + "abc"; // 63 hex characters
        Path keyFile = directory.resolve("donor.skey");
        Files.writeString(keyFile, text + "\n");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        int code;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            code = AppChainCutover.run(new String[]{"snapshot", "--store", directory.resolve("none").toString(),
                    "--out", directory.resolve("snap").toString(), "--chain", CHAIN_ID,
                    "--signing-key-file", keyFile.toString()}, new PrintWriter(out, true), new PrintWriter(err, true));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }

        assertThat(code).isNotZero();
        assertThat(err.toString()).contains("the signing-key file does not hold a 32-byte hex seed");
        for (String output : List.of(out.toString(), err.toString(), stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8))) {
            assertThat(output).doesNotContain(text).doesNotContain(text.substring(0, 12));
        }
        assertThat(directory.resolve("snap")).doesNotExist();
    }

    /** Run (or resume) the donor's runtime on {@code base} until its tip reaches {@code height}. */
    private void runTo(Path base, long height, String label) throws Exception {
        AppLedgerRuntime node = runtime(base, DONOR_SEED);
        try {
            node.start();
            identity = node.stateCommitmentIdentity().orElseThrow();
            for (int message = 0; node.tipHeight() < height && message < 50; message++) {
                node.submit("orders", (label + message).getBytes(StandardCharsets.UTF_8));
                long next = node.tipHeight() + 1;
                long deadline = System.currentTimeMillis() + 5_000;
                while (node.tipHeight() < next && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
            }
            assertThat(node.tipHeight()).isEqualTo(height);
        } finally {
            node.close();
        }
    }

    // ------------------------------------------------------------------

    private Path donorSnapshotWithPromises() throws Exception {
        return donorSnapshotWithPromises(0);
    }

    /**
     * The donor runs to height 2, stops, and holds records above its tip (its promises: a vote lock, its own timeout,
     * a prepared certificate), its observation journal, delivery cursors and a pending anchor round; then the member
     * set hands over to the member at height 3 and an offline snapshot of the stopped store is signed by the donor.
     */
    private Path donorSnapshotWithPromises(long prunedThrough) throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 2, "m");
        Path donorStore = donorBase.resolve(CHAIN_ID);
        try (AppLedgerStore ledger = open(donorStore)) {
            ledger.putVoteLock(3, 1, DONOR_LOCK_HASH);
            ledger.metaPutBytesSync("consensus_timeout_3_1_" + DONOR, new byte[]{2});
            ledger.metaPutBytesSync("consensus_highest_prepared_3", new byte[]{3});
            ledger.metaPutLong(SinkRunner.cursorKeyFor(SINK), 1);
            ledger.metaPutLong(SinkRunner.cursorKeyFor(OTHER_SINK), 0);
            ledger.metaPutLong("webhook_cursor_hook", 2);
            ledger.metaPutBytesSync("anchor_pending_v1", new byte[]{4});
            ledger.observationRuntimePutSync(DONOR_OBSERVATION, new byte[]{5});
            if (prunedThrough > 0) {
                ledger.metaPutLong("prune_body_cursor", prunedThrough);
            }
        }
        handOverAfterTheTip(donorStore);
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorStore, snapshot, CHAIN_ID, new AppMessageSigner(
                HexFormat.of().formatHex(DONOR_SEED)));
        return snapshot;
    }

    /**
     * The member set: the donor through height 2, the donor and the member from height 3. The donor stays a member:
     * it is the chain's fixed proposer (ADR-073 D9).
     */
    private void handOverAfterTheTip(Path store) {
        try (AppLedgerStore ledger = open(store)) {
            ledger.metaPutString("member_epochs", "0|1|" + DONOR + ";3|2|" + DONOR + "," + MEMBER);
        }
    }

    /** The stranded member's stopped store, with its own records above the snapshot's tip. */
    private Path strandedStore() throws Exception {
        Path stranded = directory.resolve("stranded-original").resolve(CHAIN_ID);
        if (!Files.exists(stranded)) {
            try (AppLedgerStore ledger = new AppLedgerStore(stranded.toString(), LoggerFactory.getLogger(getClass()),
                    TestStateCommitments.MPF)) {
                ledger.metaPutBytesSync("consensus_timeout_3_1_" + MEMBER, new byte[]{7});
                ledger.metaPutBytesSync("vote_lock_4", new byte[]{8});
                ledger.metaPutBytesSync("vote_lock_2", new byte[]{6}); // at the tip: not exported
                ledger.metaPutBytesSync("consensus_highest_prepared_3", new byte[]{10});
                ledger.metaPutLong(SinkRunner.cursorKeyFor(SINK), 5);
                ledger.metaPutLong(SinkRunner.cursorKeyFor(OTHER_SINK), 1);
                ledger.observationRuntimePutSync(OWN_OBSERVATION, new byte[]{9});
            }
        }
        return stranded;
    }

    /**
     * §8 steps 3 and 4: export the stranded member's own records against the snapshot, copy the snapshot into the
     * store path with the sidecar beside it, and adopt the donor's (genesis) marker.
     */
    private Path strandedStoreReplacedBySnapshot(Path base, Path snapshot) throws Exception {
        Path store = base.resolve(CHAIN_ID);
        Path stranded = strandedStore();
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot);
        assertThat(sidecar.member).isEqualTo(MEMBER);
        assertThat(sidecar.meta).doesNotContainKey("vote_lock_2");
        Files.createDirectories(base);
        Files.move(ResyncSidecar.pathFor(stranded), ResyncSidecar.pathFor(store));
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN_ID), MEMBER);
        return store;
    }

    private void replaceSidecar(Path snapshot, Path store, ResyncSidecar sidecar) throws Exception {
        recopy(snapshot, store);
        Files.deleteIfExists(ResyncSidecar.pathFor(store));
        sidecar.write(store);
    }

    private void recopy(Path snapshot, Path store) throws Exception {
        try (Stream<Path> paths = Files.walk(store)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        copyTree(snapshot, store);
    }

    private byte[] tipHash(Path store) {
        try (AppChainCutover.StoreReader reader = new AppChainCutover.StoreReader(store)) {
            return reader.tipHash();
        }
    }

    private void start(Path base, byte[] seed) throws Exception {
        AppLedgerRuntime member = runtime(base, seed);
        try {
            member.start();
            assertThat(member.tipHeight()).isEqualTo(2);
        } finally {
            member.close();
        }
    }

    private void assertStartRefused(Path base, byte[] seed, String reason) {
        AppLedgerRuntime member = runtime(base, seed);
        try {
            assertThatThrownBy(member::start).hasStackTraceContaining(reason);
        } finally {
            member.close();
        }
    }

    private AppLedgerStore open(Path store) {
        return new AppLedgerStore(store.toString(), LoggerFactory.getLogger(getClass()),
                identity == null ? TestStateCommitments.MPF : identity);
    }

    /**
     * The donor alone certifies through height 2. The member's node configures both keys, so the donor's manifest
     * signature is trusted there.
     */
    private AppLedgerRuntime runtime(Path base, byte[] seed) {
        String self = key(seed);
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(self.equals(DONOR) ? Set.of(DONOR) : Set.of(DONOR, MEMBER))
                .proposerKeyHex(DONOR) // the chain's fixed proposer on every node (ADR-073 D9)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId("resync")
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
        return new AppLedgerRuntime(config, MAGIC, null, new Machine(), base.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }

    private static String key(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] filled(int fill) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    /** A configured sink that records each delivered block. */
    private record Recording(List<AppBlock> delivered) implements FinalizedStreamSink {
        @Override
        public String id() {
            return SINK;
        }

        @Override
        public boolean deliver(AppBlock block) {
            delivered.add(block);
            return true;
        }
    }

    private static final class Machine implements AppStateMachine {
        @Override
        public String id() {
            return "resync";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            context.messages().forEach(message -> writer.put(message.getMessageId(), message.getBody()));
        }
    }
}
