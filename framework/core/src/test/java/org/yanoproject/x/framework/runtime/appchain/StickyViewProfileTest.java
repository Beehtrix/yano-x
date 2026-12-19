package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T11, D9 and I11: the sequencer mode and F are committed in the consensus profile. A member configured with
 * another F or mode refuses to start on a retained store and takes no part on a fresh one (its context differs). At
 * tip 0, a store whose height-1 consensus records were written under another profile is refused, while a store of this
 * profile stopped at tip 0 starts and finishes height 1. The marker case (tip 1 or more) is in
 * {@link ConsensusProfileGuardTest}.
 */
@Timeout(180)
class StickyViewProfileTest extends StickyViewClusterSupport {

    private static final String MISMATCH = "retained consensus profile is incompatible";

    /** A retained store refuses a member restarted with another F, or with another mode. */
    @Test
    void aMemberConfiguredWithAnotherProposerOrModeRefusesItsRetainedStore() throws Exception {
        run(cluster(4, 3));
        cluster.fillNext(5);
        awaitTip(1);
        cluster.takeDown(C);
        cluster.memberConfig = (member, builder) -> member == C
                ? builder.proposerKeyHex(cluster.signers.get(B).publicKeyHex()) : builder;
        cluster.openLedger(C);
        assertThatThrownBy(() -> cluster.createEngine(C)).hasMessageContaining(MISMATCH);
        cluster.ledgers.get(C).close();

        cluster.memberConfig = (member, builder) -> builder;
        cluster.set("sequencer.mode", "rotating", C);
        cluster.modes = member -> member == C ? new Named("rotating") : new EngineCluster.FixedMode();
        cluster.openLedger(C);
        assertThatThrownBy(() -> cluster.createEngine(C)).hasMessageContaining(MISMATCH);
        cluster.ledgers.get(C).close();
    }

    /** On a fresh store, a member configured with another F has another context: it prepares none of the blocks. */
    @Test
    void aMemberConfiguredWithAnotherProposerTakesNoPartOnAFreshStore() throws Exception {
        EngineCluster created = cluster(4, 3);
        created.realContext = true;
        created.memberConfig = (member, builder) -> member == D
                ? builder.proposerKeyHex(created.signers.get(B).publicKeyHex()) : builder;
        created.start();
        created.startTicking(50);
        for (int height = 1; height <= 3; height++) {
            created.fillNext(5);
            int target = height;
            await("A, B and C commit height " + height, 30_000, () -> Arrays.stream(new int[]{A, B, C})
                    .allMatch(member -> created.engines[member].tipHeight() >= target));
        }
        assertThat(created.engines[D].configuredConsensusContextDigest(1, new byte[32]))
                .isNotEqualTo(created.engines[A].configuredConsensusContextDigest(1, new byte[32]));
        assertThat(created.engines[D].tipHeight()).isZero();
        for (long height = 1; height <= 3; height++) {
            assertThat(created.preparedHashes(D, height, 0)).as("D's prepares at %d", height).isEmpty();
        }
    }

    /**
     * At tip 0 there is no marker. Height-1 consensus records written under another profile (here a chain whose F is
     * B: a vote lock and locked envelope, a prepared value and certificate, timeouts) are refused; the same store
     * checked against its own profile's context starts, and its members finish height 1.
     */
    @Test
    void retainedHeightOneRecordsOfAnotherProfileAreRefusedAtTipZero() throws Exception {
        EngineCluster created = cluster(3, 2);
        created.realContext = true;
        created.memberConfig = (member, builder) -> builder.proposerKeyHex(created.signers.get(B).publicKeyHex());
        created.dropRule = (from, to, envelope) -> ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic());
        created.start();
        created.startTicking(50);
        created.fillNext(5);
        await("C holds a vote lock, a prepared certificate and a timeout at height 1", 30_000, () -> {
            AppLedgerStore ledger = created.ledgers.get(C);
            return ledger.prepareVoteLock(1).isPresent()
                    && ledger.metaBytes(ConsensusRecordKeys.highestPrepared(1)) != null
                    && !ledger.metaEntriesAfter(ConsensusRecordKeys.TIMEOUT + "1_", null, 4).isEmpty();
        });
        byte[] ownContext = created.engines[C].configuredConsensusContextDigest(1, new byte[32]);
        assertThat(contextOf(created.configs[C], C)).as("the helper computes the engine's context")
                .isEqualTo(ownContext);
        // This build's chain with F = A: the profile the store is now started under.
        byte[] otherContext = contextOf(created.config(C, builder -> builder
                .proposerKeyHex(created.signers.get(A).publicKeyHex())), C);
        assertThat(otherContext).isNotEqualTo(ownContext);
        for (int member : created.all()) {
            created.takeDown(member);
        }
        AppLedgerStore store = new AppLedgerStore(directory.resolve("ledger-" + C).toString(),
                mock(Logger.class), TestStateCommitments.MPF);
        try {
            assertThat(store.tipHeight()).isZero();
            ConsensusProfileGuard guard = new ConsensusProfileGuard(profileOf(created.configs[C]));
            assertThatThrownBy(() -> guard.verifyRetainedPreFinality(store, EngineCluster.CHAIN, () -> otherContext,
                    created.blockMaxBytes)).hasMessageContaining(MISMATCH)
                    .hasMessageContaining("another consensus context");
            assertThatCode(() -> guard.verifyRetainedPreFinality(store, EngineCluster.CHAIN, () -> ownContext,
                    created.blockMaxBytes)).doesNotThrowAnyException();
        } finally {
            store.close();
        }

        created.dropRule = (from, to, envelope) -> false;
        for (int member : created.all()) {
            created.bringUp(member, member);
        }
        await("height 1 finishes", 60_000, () -> Arrays.stream(created.all())
                .allMatch(member -> created.engines[member].tipHeight() >= 1));
    }

    /**
     * A store of this profile whose only height-1 record is an installed view (A, the idle view-0 leader, adopted the
     * NewView of B's and C's timeouts without voting) starts: the NewView carries the context digest. The same store
     * checked against another profile's context is refused.
     */
    @Test
    void aStoreHoldingOnlyAnInstalledViewStarts() throws Exception {
        EngineCluster created = cluster(3, 2);
        created.realContext = true;
        created.dropRule = (from, to, envelope) -> to == A && created.isFreshProposal(envelope);
        created.start();
        created.startTicking(50);
        created.fillNextOnly(5, B, C);
        await("A installs view 1 from B's and C's timeouts", 30_000, () -> created.currentView(A) == 1);
        byte[] ownContext = created.engines[A].configuredConsensusContextDigest(1, new byte[32]);
        byte[] otherContext = contextOf(created.config(A, builder -> builder
                .proposerKeyHex(created.signers.get(B).publicKeyHex())), A);
        created.takeDown(A);
        AppLedgerStore store = new AppLedgerStore(directory.resolve("ledger-" + A).toString(),
                mock(Logger.class), TestStateCommitments.MPF);
        try {
            assertThat(store.tipHeight()).isZero();
            assertThat(store.prepareVoteLock(1)).isEmpty();
            assertThat(store.metaEntriesAfter(ConsensusRecordKeys.TIMEOUT + "1_", null, 4)).isEmpty();
            assertThat(store.metaBytes(ConsensusRecordKeys.highestPrepared(1))).isNull();
            assertThat(store.metaLong("consensus_current_height", 0)).isEqualTo(1);
            assertThat(store.metaBytes("consensus_current_justification")).isNotNull();
            ConsensusProfileGuard guard = new ConsensusProfileGuard(profileOf(created.configs[A]));
            assertThatCode(() -> guard.verifyRetainedPreFinality(store, EngineCluster.CHAIN, () -> ownContext,
                    created.blockMaxBytes)).doesNotThrowAnyException();
            assertThatThrownBy(() -> guard.verifyRetainedPreFinality(store, EngineCluster.CHAIN,
                    () -> otherContext, created.blockMaxBytes)).hasMessageContaining(MISMATCH);
        } finally {
            store.close();
        }
        created.dropRule = (from, to, envelope) -> false;
        created.bringUp(A, B);
    }

    /** I11: the mode and F are inputs of the profile digest, so of every consensus context. */
    @Test
    void theModeAndTheFixedProposerChangeTheProfileDigest() {
        cluster(3, 2);
        AppChainConfig config = AppChainConfig.builder(EngineCluster.CHAIN).signingKeyHex("01".repeat(32))
                .memberKeysHex(cluster.members).proposerKeyHex(cluster.signers.get(A).publicKeyHex()).threshold(2)
                .build();
        AppChainConsensusProfile fixed = profileOf(config);
        assertThat(fixed.sequencerMode()).isEqualTo("fixed");
        assertThat(fixed.fixedProposer()).isEqualTo(cluster.signers.get(A).publicKeyHex());
        String other = cluster.signers.get(B).publicKeyHex();
        assertThat(AppChainConsensusProfileCommitment.digest(fixed))
                .isNotEqualTo(AppChainConsensusProfileCommitment.digest(fixed.withSequencer("fixed", other)))
                .isNotEqualTo(AppChainConsensusProfileCommitment.digest(fixed.withSequencer("rotating", "")));
    }

    private static AppChainConsensusProfile profileOf(AppChainConfig config) {
        return EffectsSettings.from(config).consensusProfile(config);
    }

    /** The height-1 consensus context of {@code config} on {@code member}'s store, as its engine computes it. */
    private byte[] contextOf(AppChainConfig config, int member) {
        MemberGroup group = new MemberGroup(cluster.members, cluster.threshold);
        return AppChainEngine.consensusContextDigest(config, group,
                cluster.ledgers.get(member).stateBackend().identity().genesisId(), profileOf(config), new byte[32],
                ObservationSettings.from(config, group).profile().digest(), 1);
    }

    /** A sequencer mode with the given id that the engine never asks (a built-in id). */
    private record Named(String id) implements SequencerMode {
        @Override
        public void init(SequencerContext context) {
        }
    }
}
