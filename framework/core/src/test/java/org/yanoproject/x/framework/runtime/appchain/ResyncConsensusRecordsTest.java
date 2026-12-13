package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ADR-068 §8 on real engines: what a member's own consensus records mean after its view install is gone (a resync
 * deletes the donor's {@code consensus_current_*}, so the member starts in view 0 at its open height).
 */
@Timeout(120)
class ResyncConsensusRecordsTest extends ThreeMemberEngineHarness {

    /**
     * B and C install view 1 and B proposes; its justification moves A to view 1, where A votes for B's value. A
     * then loses its view install and restarts in view 0, where it leads. Its lock is in a later view: it proposes no fresh value and times out like a follower.
     */
    @Test
    void lockInALaterViewKeepsTheRestartedViewZeroLeaderFromProposing() throws Exception {
        startGroup();
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "y", 1));
        awaitProposal(B);
        int fromA = outbox.get(A).size();
        deliverLast(B, A, ConsensusCodec.TOPIC_PROPOSE);
        await("A prepares B's value in view 1", () -> topicsSince(A, fromA).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(ByteBuffer.wrap(ledgers.get(A).metaBytes("vote_lock_view_1")).getLong()).isEqualTo(1L);

        crashLosingTheViewInstall(A);
        assertThat(currentView(A)).isZero();
        pools[A].add(message(signers.get(A), "a fresh value", 2));
        int sinceRestart = outbox.get(A).size();
        long until = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS;
        while (System.currentTimeMillis() < until) {
            engines[A].proposeTick();
            Thread.sleep(25);
        }

        assertThat(topicsSince(A, sinceRestart)).as("no second value at height 1 below its lock's view")
                .doesNotContain(ConsensusCodec.TOPIC_PROPOSE)
                .contains(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(ByteBuffer.wrap(ledgers.get(A).metaBytes("vote_lock_view_1")).getLong()).isEqualTo(1L);
    }

    /**
     * A restarted member whose durable timeout survived resends that timeout's exact signed bytes, even when the
     * prepared records it was built from are gone; it never signs a second timeout for the same view.
     */
    @Test
    void restartedMemberResendsItsDurableTimeoutBytes() throws Exception {
        startGroup();
        proposeAndPrepareWith(B);
        timeOutToward(A, 1);
        byte[] original = lastTimeoutBytes(A);
        assertThat(CertifiedConsensusCodec.decodeTimeout(original).preparedQc()).isNotEmpty();

        stop(A);
        AppLedgerStore ledger = ledgers.get(A);
        for (String key : List.of("consensus_highest_prepared_1", "consensus_prepared_value_1",
                "consensus_current_height", "consensus_current_view", "consensus_current_justification")) {
            ledger.metaDeleteSync(key);
        }
        createEngine(A);
        int sinceRestart = outbox.get(A).size();
        awaitNewTimeout(A, sinceRestart);

        assertThat(lastTimeoutBytes(A)).as("the durable timeout's exact bytes").isEqualTo(original);
        assertThat(ledger.metaBytes(ownTimeoutKey(A, 1))).isEqualTo(original);
    }

    /**
     * A is stranded: from genesis it finalized another block at height 1 with C than the one A and B finalized. At
     * height 2 it prepared X with C, committed, and timed out with that certificate. Its store is replaced by B's
     * snapshot (tip 1) with A's sidecar, and A's first start imports it. A sends the same timeout bytes again, holds
     * its commit vote, and once view 1 installs, its next timeout still reports the prepared certificate.
     */
    @Test
    void timeoutPreparedCertificateAndCommitVoteSurviveAResyncThroughStartup() throws Exception {
        pluginSettings = Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        // The engines run as a runtime of this chain does: its store identity and its consensus context per height,
        // taken from a runtime started once on a fresh genesis store. So a runtime can start on their stores.
        AppLedgerRuntime genesis = runtime(directory.resolve("genesis"), 91);
        java.util.function.LongFunction<byte[]> context;
        try {
            genesis.start();
            storeIdentity = genesis.stateCommitmentIdentity().orElseThrow();
            java.lang.reflect.Field provider = AppChainEngine.class.getDeclaredField("consensusContextProvider");
            provider.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.function.LongFunction<byte[]> runtimeContext =
                    (java.util.function.LongFunction<byte[]>) provider.get(genesis.engine);
            context = runtimeContext;
        } finally {
            genesis.close();
        }
        engineSetup = (member, engine) -> engine.setConsensusContextProvider(context);
        stateMachineFactory = member -> runtimeStateMachine(runtime(directory.resolve("machine-" + member),
                seedOf(signers.get(member))));
        startGroup();
        for (AppLedgerStore ledger : ledgers) {
            // What a runtime's genesis records for a standalone chain.
            ledger.metaPutBytesSync("app-ledger-operating-profile-v1",
                    AppLedgerOperatingProfile.STANDALONE.id().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        stopAndClose(A);
        Path genesisA = directory.resolve("a-at-genesis");
        copyTree(storeDir(A), genesisA);
        reopen(A);
        pools[A].add(message(signers.get(A), "canonical", 1));
        awaitProposal(A);
        finalizeLeaderProposalWith(A, B);
        byte[] canonical = ledgers.get(B).tipHash();

        // A's stranded branch: from genesis again, A and C finalize another block at height 1.
        stopAndClose(A);
        Files.move(storeDir(A), directory.resolve("a-canonical"));
        copyTree(genesisA, storeDir(A));
        reopen(A);
        pools[A].add(message(signers.get(A), "stranded", 2));
        awaitProposal(A);
        finalizeLeaderProposalWith(A, C);
        assertThat(ledgers.get(A).tipHash()).isNotEqualTo(canonical);

        pools[A].add(message(signers.get(A), "x2", 3));
        awaitProposal(A);
        int fromC = outbox.get(C).size();
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, A, ConsensusCodec.TOPIC_PREPARE);
        String commitKey = "consensus_commit_vote_2_0";
        await("A records the prepared certificate and its commit vote",
                () -> ledgers.get(A).metaBytes("consensus_highest_prepared_2") != null
                        && ledgers.get(A).metaBytes(commitKey) != null);
        byte[] commitVote = ledgers.get(A).metaBytes(commitKey);
        timeOutToward(A, 1);
        byte[] original = lastTimeoutBytes(A);
        assertThat(CertifiedConsensusCodec.decodeTimeout(original).preparedQc()).isNotEmpty();

        // Offline: B's stopped store is the snapshot; A exports its own records against it.
        stopAndClose(A);
        stopAndClose(B);
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(storeDir(B), snapshot, CHAIN, signers.get(B));
        String self = signers.get(A).publicKeyHex();
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(storeDir(A), CHAIN, self, snapshot);
        assertThat(sidecar.forkHeight).isEqualTo(1);
        assertThat(sidecar.meta).containsKeys("consensus_highest_prepared_2", "consensus_prepared_value_2",
                "consensus_timeout_2_1_" + self, "vote_lock_2");
        assertThat(sidecar.meta.get(commitKey)).isEqualTo(commitVote);

        // The runbook: archive the stranded store, place the snapshot with the sidecar beside it, adopt, start.
        Path base = directory.resolve("node-a");
        Path restored = base.resolve(CHAIN);
        Files.createDirectories(base);
        Files.move(ResyncSidecar.pathFor(storeDir(A)), ResyncSidecar.pathFor(restored));
        Files.move(storeDir(A), directory.resolve("a-stranded-archived"));
        copyTree(snapshot, restored);
        AppChainCutover.adopt(restored, CutoverMarker.genesis(CHAIN), self);
        AppLedgerRuntime first = runtime(base, seedOf(signers.get(A)));
        try {
            first.start();
            assertThat(first.tipHeight()).isEqualTo(1);
        } finally {
            first.close();
        }
        assertThat(restored.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();

        // A's engine runs on the restored store.
        Files.move(restored, storeDir(A));
        reopen(A);
        reopen(B);
        assertThat(ledgers.get(A).tipHash()).isEqualTo(canonical);
        assertThat(ledgers.get(A).metaBytes(commitKey)).as("its commit vote, imported").isEqualTo(commitVote);
        int sinceRestart = outbox.get(A).size();
        awaitNewTimeout(A, sinceRestart);
        assertThat(lastTimeoutBytes(A)).as("the same signed timeout").isEqualTo(original);

        timeOutToward(B, 1);
        deliverLast(B, A, ConsensusCodec.TOPIC_TIMEOUT);
        await("A installs view 1", () -> currentView(A) == 1);
        timeOutToward(A, 2);
        CertifiedConsensusCodec.Timeout next = lastTimeout(A);
        assertThat(next.targetView()).isEqualTo(2L);
        assertThat(next.preparedQc()).as("A still reports its prepared certificate").isNotEmpty();
        assertThat(CertifiedConsensusCodec.decodeQc(next.preparedQc()).view()).isZero();
    }

    /**
     * C's store is restored at the snapshot's tip (genesis) with a sidecar whose only own timeout, at height 2, targets
     * view 2: an earlier build wrote no view-1 record and no high-water mark. The engine restores the mark only for
     * its open height when it starts, so the import itself must write it: once catch-up opens height 2, C still
     * refuses to commit there in view 0.
     */
    @Test
    void legacyTimeoutAboveTheSnapshotTipForbidsAViewZeroCommitAfterCatchUp() throws Exception {
        startGroup();
        stop(C);
        String self = signers.get(C).publicKeyHex();
        byte[] context = new byte[32]; // the harness engines' consensus context at every height
        CertifiedConsensusCodec.Timeout legacy = new CertifiedConsensusCodec.Timeout(2, 2, context, new byte[0],
                new byte[0], signers.get(C).sign(CertifiedConsensusCodec.timeoutSigningDigest(2, 2, context,
                new byte[0], new byte[0])));
        ResyncSidecar sidecar = new ResyncSidecar(CHAIN, self, 0, new byte[0], 0,
                Map.of("consensus_timeout_2_2_" + self, CertifiedConsensusCodec.encodeTimeout(legacy)),
                Map.of(), Map.of());
        ResyncSidecar.apply(ledgers.get(C), 0, sidecar);
        createEngine(C);

        assertViewZeroCommitRefusedAtHeightTwo();
    }

    /**
     * A store written by an earlier build (resynced by one, say) holds, at height 2, only a timeout toward view 2: no
     * view-1 record and no high-water mark. The member starts at tip 0, so its startup repair covers height 1 only.
     * Once catch-up opens height 2 the mark is repaired before any vote there, and C refuses a view-0 commit.
     */
    @Test
    void timeoutWithoutAMarkAtALaterHeightForbidsAViewZeroCommitOnceItOpens() throws Exception {
        startGroup();
        stop(C);
        byte[] context = new byte[32]; // the harness engines' consensus context at every height
        CertifiedConsensusCodec.Timeout legacy = new CertifiedConsensusCodec.Timeout(2, 2, context, new byte[0],
                new byte[0], signers.get(C).sign(CertifiedConsensusCodec.timeoutSigningDigest(2, 2, context,
                new byte[0], new byte[0])));
        ledgers.get(C).metaPutBytesSync("consensus_timeout_2_2_" + signers.get(C).publicKeyHex(),
                CertifiedConsensusCodec.encodeTimeout(legacy));
        createEngine(C);
        assertThat(ledgers.get(C).metaBytes("consensus_timeout_2_high_" + signers.get(C).publicKeyHex()))
                .as("not repaired at startup: height 2 is not open yet").isNull();
        assertViewZeroCommitRefusedAtHeightTwo();
    }

    /** Height 1 finalizes without C, which catches it up; at height 2 C prepares in view 0 but refuses to commit. */
    private void assertViewZeroCommitRefusedAtHeightTwo() throws Exception {
        // Height 1 finalizes without C, which catches it up: its open height is now 2.
        pools[A].add(message(signers.get(A), "one", 1));
        awaitProposal(A);
        finalizeLeaderProposalWith(A, B);
        engines[C].onCertifiedBlocks(List.of(org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec
                .serialize(ledgers.get(B).block(1).orElseThrow())));
        await("C catches up height 1", () -> engines[C].tipHeight() == 1);

        // Height 2, view 0: C prepares A's value and then receives A's prepared certificate.
        pools[A].add(message(signers.get(A), "two", 2));
        awaitProposal(A);
        int fromA = outbox.get(A).size();
        int fromC = outbox.get(C).size();
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate", () -> topicsSince(A, fromA).contains(ConsensusCodec.TOPIC_PREPARED));
        deliverLast(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("C records the prepared certificate",
                () -> ledgers.get(C).metaBytes("consensus_highest_prepared_2") != null);
        org.mockito.Mockito.verify(loggers[C], org.mockito.Mockito.timeout(5_000)).info(
                "Not signing a commit at height {} view {}: this member has timed out that view", 2L, 0L);
        assertThat(topicsSince(C, fromC)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);
    }

    /** The state machine {@code runtime} runs (the application's, wrapped with the runtime's indexes). */
    private static AppStateMachine runtimeStateMachine(AppLedgerRuntime runtime) {
        try {
            java.lang.reflect.Field field = AppLedgerRuntime.class.getDeclaredField("stateMachine");
            field.setAccessible(true);
            return (AppStateMachine) field.get(runtime);
        } catch (ReflectiveOperationException unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    /** A runtime on {@code base} for the member whose seed is filled with {@code fill}, as the engines run. */
    private AppLedgerRuntime runtime(Path base, int fill) {
        List<String> keys = java.util.stream.IntStream.of(91, 92, 93)
                .mapToObj(each -> signer(each).publicKeyHex()).sorted().toList();
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(fill)))
                .memberKeysHex(java.util.Set.copyOf(keys))
                .proposerKeyHex(keys.getFirst())
                .threshold(2)
                .stateMachineId("consensus-hardening")
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(pluginSettings)
                .build();
        return new AppLedgerRuntime(config, 424_245, null, new Machine(false, false, () -> false), base.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private void awaitNewTimeout(int member, int since) throws InterruptedException {
        await("a timeout from " + member + " after its restart", () -> {
            if (topicsSince(member, since).contains(ConsensusCodec.TOPIC_TIMEOUT)) {
                return true;
            }
            engines[member].proposeTick();
            return false;
        });
    }

    private byte[] lastTimeoutBytes(int member) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_TIMEOUT.equals(sent.get(index).getTopic())) {
                return sent.get(index).getBody();
            }
        }
        throw new AssertionError("no timeout from " + member);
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
}
