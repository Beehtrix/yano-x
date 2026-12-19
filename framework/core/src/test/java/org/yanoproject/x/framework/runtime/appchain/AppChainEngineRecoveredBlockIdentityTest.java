package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * ADR-068 engine tests: a recovered prepared value keeps its block identity. The view-1 leader re-proposes the exact
 * origin bytes of the prepared value on {@code ~consensus/repropose}; votes, QCs and certificates bind the round view;
 * execution never sees a certificate.
 *
 * <p>Three engines share an in-memory network whose deliveries each test chooses. A is the fixed view-0 proposer, so
 * B leads view 1 and C leads view 2.
 */
@Timeout(90)
class AppChainEngineRecoveredBlockIdentityTest extends ThreeMemberEngineHarness {

    // ------------------------------------------------------------------
    // T1: the §1.2 fork cannot happen
    // ------------------------------------------------------------------

    /**
     * T1. A finalizes X in view 0 and is cut off before its certificate notice leaves it; B and C recover X in view 1.
     * All three hold X under one block hash, and A follows the group at h+1 by catch-up and at h+2 live, where B, which
     * won view 1 at h+1, is the sticky leader (ADR-073).
     */
    @Test
    void memberThatFinalizedAndWasCutOffAgreesWithTheRecoveredBlock() throws Exception {
        AppBlock x = finalizeXAtAOnly();
        byte[] h0 = AppBlockCodec.blockHash(x);
        installTogether(B, C, 1);
        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(B);
        assertThat(reproposal.targetView()).isEqualTo(1);
        assertThat(reproposal.blockBytes()).as("the exact origin bytes").isEqualTo(AppBlockCodec.serialize(x));
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);

        for (int member : List.of(A, B, C)) {
            assertThat(ledgers.get(member).tipHash()).as("member %d tip", member).isEqualTo(h0);
        }
        FinalityCert atA = ledgers.get(A).block(1).orElseThrow().cert();
        assertThat(atA.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519);
        for (int member : List.of(B, C)) {
            FinalityCert cert = ledgers.get(member).block(1).orElseThrow().cert();
            assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
            assertThat(cert.view()).isEqualTo(1L);
        }

        // h+1 by catch-up: B and C finalize height 2 without A (A leads view 0, so they change view first).
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "y", 2));
        AppBlock y = awaitProposal(B);
        assertThat(y.prevHash()).isEqualTo(h0);
        finalizeLeaderProposalWith(B, C);
        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(2).orElseThrow())));
        await("A catches up height 2", () -> engines[A].tipHeight() == 2);

        // h+2 live: B won view 1 at h+1, so it leads h+2 at view 0 (ADR-073); A votes, C catches it up.
        pools[B].add(message(signers.get(B), "z", 3));
        AppBlock z = awaitProposal(B);
        assertThat(z.view()).isZero();
        finalizeLeaderProposalWith(B, A);
        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(3).orElseThrow())));
        await("C catches up height 3", () -> engines[C].tipHeight() == 3);
        for (int member : List.of(A, B, C)) {
            assertThat(ledgers.get(member).tipHash()).isEqualTo(ledgers.get(A).tipHash());
            assertThat(ledgers.get(member).stateRoot()).isEqualTo(ledgers.get(A).stateRoot());
        }
    }

    // ------------------------------------------------------------------
    // T7: stranded-member catch-up across a scheme-1 block
    // ------------------------------------------------------------------

    /** T7. A fresh member (empty store) catches up across the scheme-1 block and the height after it. */
    @Test
    void freshMemberCatchesUpAcrossASchemeOneBlock() throws Exception {
        recoverHeightOneThenFinalizeHeightTwoWithBAndC();
        restartWithEmptyLedger(A, "fresh");

        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow()),
                AppBlockCodec.serialize(ledgers.get(B).block(2).orElseThrow())));

        await("the fresh member reaches height 2", () -> engines[A].tipHeight() == 2);
        assertThat(ledgers.get(A).block(1).orElseThrow().cert().scheme())
                .isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
        assertThat(ledgers.get(A).tipHash()).isEqualTo(ledgers.get(B).tipHash());
        assertThat(ledgers.get(A).stateRoot()).isEqualTo(ledgers.get(B).stateRoot());
    }

    /**
     * T7. A member resynced (§8) from a checkpoint of a scheme-1 holder: the restored store's tip is the scheme-1
     * block, and the member catches up the next height from another member.
     */
    @Test
    void resyncedMemberCatchesUpFromASchemeOneTip() throws Exception {
        recoverHeightOneThenFinalizeHeightTwoWithBAndC();
        java.nio.file.Path checkpoint = directory.resolve("checkpoint-b");
        // The donor's snapshot at height 1: a store holding B's scheme-1 block as its tip, checkpointed.
        restartWithEmptyLedger(A, "donor-at-one");
        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(B).block(1).orElseThrow())));
        await("the donor copy holds the scheme-1 block", () -> engines[A].tipHeight() == 1);
        ledgers.get(A).createSnapshot(checkpoint.toString());
        stop(A);
        ledgers.get(A).close();
        ledgers.set(A, new AppLedgerStore(checkpoint.toString(), mock(Logger.class), TestStateCommitments.MPF));
        createEngine(A);
        assertThat(ledgers.get(A).block(1).orElseThrow().cert().scheme())
                .isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);

        engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(C).block(2).orElseThrow())));

        await("the resynced member reaches height 2", () -> engines[A].tipHeight() == 2);
        assertThat(ledgers.get(A).tipHash()).isEqualTo(ledgers.get(C).tipHash());
        assertThat(ledgers.get(A).stateRoot()).isEqualTo(ledgers.get(C).stateRoot());
    }

    /** §1.2 recovery at height 1 (B and C hold scheme 1), then B and C finalize height 2 without A. */
    private void recoverHeightOneThenFinalizeHeightTwoWithBAndC() throws Exception {
        finalizeXAtAOnly();
        installTogether(B, C, 1);
        awaitReproposal(B);
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "after", 2));
        awaitProposal(B);
        finalizeLeaderProposalWith(B, C);
        assertThat(ledgers.get(B).block(1).orElseThrow().cert().scheme())
                .isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
    }

    /**
     * T1 round-view gate (D10), first direction: B and C both timed out the origin view 0, yet both sign their
     * view-1 commits for the recovered block, and it finalizes.
     */
    @Test
    void membersThatTimedOutTheOriginViewCommitTheRecoveredBlockInTheRoundView() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits X in view 0", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        stop(A);
        installTogether(B, C, 1);
        assertThat(ledgers.get(B).metaBytes(ownTimeoutKey(B, 1))).as("B timed out view 0").isNotNull();
        assertThat(ledgers.get(C).metaBytes(ownTimeoutKey(C, 1))).as("C timed out view 0").isNotNull();
        awaitReproposal(B);
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(ledgers.get(C).metaBytes("consensus_commit_vote_1_1"))
                .as("C's view-1 commit names X").isEqualTo(AppBlockCodec.blockHash(x));
    }

    /** T1 round-view gate (D10), second direction: a member that timed out view 1 signs no late view-1 commit. */
    @Test
    void memberThatTimedOutTheRoundViewSignsNoLateCommitForTheRecoveredBlock() throws Exception {
        finalizeXAtAOnly();
        installTogether(B, C, 1);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        int fromB = outbox.get(B).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares in view 1", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        timeOutToward(C, 2); // before the view-1 prepared certificate reaches C
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the view-1 prepared certificate",
                () -> topicsSince(B, fromB).contains(ConsensusCodec.TOPIC_PREPARED));
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        verify(loggers[C], timeout(5_000)).info(
                "Not signing a commit at height {} view {}: this member has timed out that view", 1L, 1L);
        assertThat(topicsSince(C, fromC)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);
    }

    // ------------------------------------------------------------------
    // T3 (D2): execution never sees the certificate
    // ------------------------------------------------------------------

    /**
     * T3. A scheme-0 holder (A) and a scheme-1 holder (B) of the same block replay it to the same root, though the
     * state machine records whatever certificate it is shown.
     */
    @Test
    void schemeZeroAndSchemeOneHoldersReplayTheBlockToTheSameRoot() throws Exception {
        certDependentState = true;
        AppBlock x = finalizeXAtAOnly();
        installTogether(B, C, 1);
        awaitReproposal(B);
        finalizeLeaderProposalWith(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        AppBlock schemeZero = ledgers.get(A).block(1).orElseThrow();
        AppBlock schemeOne = ledgers.get(B).block(1).orElseThrow();
        assertThat(schemeZero.cert().scheme()).isZero();
        assertThat(schemeOne.cert().scheme()).isEqualTo(1);

        int replica = 0;
        for (AppBlock held : List.of(schemeZero, schemeOne)) {
            restartWithEmptyLedger(C, "replica-" + replica++);
            engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(held)));
            await("the replica applies the block", () -> engines[C].tipHeight() == 1);
            assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
            assertThat(ledgers.get(C).stateRoot()).isEqualTo(x.stateRoot());
        }
    }

    /**
     * T3, after ADR-073 §9. A height-1 block recorded on the pre-ADR-068 build (#148, f6d8850b8), a value prepared in
     * view 0 and rebuilt in view 1, no longer catches up: its state root commits the consensus profile marker of a
     * build before the sequencer binding (ADR-073 D9), so this build computes another root. Chains are redeployed on
     * this build, not carried across it. The rebuilt shape itself still catches up when built on this build
     * ({@code AppChainCutoverTest}).
     */
    @Test
    void blockRecordedBeforeTheSequencerBindingNoLongerCatchesUp() throws Exception {
        com.fasterxml.jackson.databind.JsonNode fixture;
        try (var input = getClass().getResourceAsStream("/adr068/v3-rebuilt-recovery.json")) {
            fixture = new com.fasterxml.jackson.databind.ObjectMapper().readTree(input);
        }
        byte[] encoded = java.util.HexFormat.of().parseHex(fixture.get("block").asText());
        AppBlock recorded = AppBlockCodec.deserializeCanonical(encoded, AppChainConfig.MAX_BLOCK_BYTES);
        assertThat(recorded.view()).as("a rebuilt view-1 block").isEqualTo(1);
        startGroup();
        for (int member : List.of(A, B, C)) {
            engines[member].onCertifiedBlocks(List.of(encoded));
        }
        Thread.sleep(500);
        for (int member : List.of(A, B, C)) {
            assertThat(engines[member].tipHeight()).as("member %d", member).isZero();
        }
    }

    // ------------------------------------------------------------------
    // T4: re-proposal handling
    // ------------------------------------------------------------------

    /** T4. A re-proposal carrying the QC's value hash under another block hash is rejected. */
    @Test
    void reproposalOfTheSameValueUnderAnotherBlockHashIsRejected() throws Exception {
        AppBlock x = finalizeXAtAOnly();
        installTogether(B, C, 1);
        AppBlock rebuilt = rebuiltAtViewOne(x);
        assertThat(AppBlockCodec.valueHash(rebuilt)).isEqualTo(AppBlockCodec.valueHash(x));
        int fromC = outbox.get(C).size();
        engines[C].onConsensusMessage(signed(signers.get(B), ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(1, lastNewView(B), AppBlockCodec.serialize(rebuilt)),
                sequence.incrementAndGet()));
        verify(loggers[C], timeout(5_000)).warn("Re-proposal at height {} view {} is not the block its prepared "
                + "certificate names — rejecting", 1L, 1L);
        assertThat(topicsSince(C, fromC)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);
    }

    /** T4. A {@code propose} whose NewView carries a prepared QC is rejected, even for the certified value. */
    @Test
    void proposeCarryingAPreparedCertificateIsRejected() throws Exception {
        AppBlock x = finalizeXAtAOnly();
        installTogether(B, C, 1);
        int fromC = outbox.get(C).size();
        engines[C].onConsensusMessage(signed(signers.get(B), ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(rebuiltAtViewOne(x)), sequence.incrementAndGet()));
        verify(loggers[C], timeout(5_000)).warn(
                "Proposal at height {} view {} violates the prepared-value rule — rejecting", 1L, 1L);
        assertThat(topicsSince(C, fromC)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);
    }

    /** T4. A re-proposal that arrives before the standalone NewView installs it and is prepared. */
    @Test
    void reproposalArrivingBeforeTheStandaloneNewViewIsAccepted() throws Exception {
        AppBlock x = finalizeXAtAOnly();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        awaitReproposal(B);
        assertThat(currentView(C)).as("C never received the NewView").isZero();
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(currentView(C)).isEqualTo(1L);
        assertThat(ledgers.get(C).prepareVoteLock(1).orElseThrow().blockHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }

    /**
     * T4 and T5. A re-proposal whose target view the follower already installed (the standalone NewView came first,
     * or the leader re-gossips after a restart at an unchanged view) is accepted.
     */
    @Test
    void reproposalAtTheAlreadyInstalledViewIsAccepted() throws Exception {
        finalizeXAtAOnly();
        installTogether(B, C, 1);
        assertThat(currentView(C)).isEqualTo(1L);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        // An echo of the same (height, round view, block hash) is ignored: no second prepare.
        int prepares = count(C, ConsensusCodec.TOPIC_PREPARE);
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        Thread.sleep(300);
        assertThat(count(C, ConsensusCodec.TOPIC_PREPARE)).isEqualTo(prepares);
    }

    /**
     * T4. A non-leader, a stale and an invalid re-proposal (right leader, valid NewView, wrong block) leave the
     * follower's existing round intact: it still forms the prepared certificate and commits.
     */
    @Test
    void nonLeaderStaleOrInvalidReproposalLeavesTheExistingRoundIntact() throws Exception {
        AppBlock x = reachViewTwoWithAViewOneCertificate();
        awaitReproposal(C);
        int fromA = outbox.get(A).size();
        deliverLast(C, A, ConsensusCodec.TOPIC_REPROPOSE);
        await("A prepares in view 2", () -> topicsSince(A, fromA).contains(ConsensusCodec.TOPIC_PREPARE));
        byte[] viewTwo = lastNewView(C);

        // Non-leader: B does not lead view 2.
        engines[A].onConsensusMessage(signed(signers.get(B), ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(2, viewTwo, AppBlockCodec.serialize(x)),
                sequence.incrementAndGet()));
        verify(loggers[A], timeout(5_000)).warn(eq("Re-proposal at height {} for view {} is not from that view's "
                + "leader or not within the view lead — rejecting"), eq(1L), eq(2L));
        // Stale: B's view-1 re-proposal, below A's current view.
        deliverLast(B, A, ConsensusCodec.TOPIC_REPROPOSE);
        verify(loggers[A], timeout(5_000)).warn(eq("Re-proposal at height {} for view {} is not from that view's "
                + "leader or not within the view lead — rejecting"), eq(1L), eq(1L));
        // Invalid: the right leader and NewView, another block.
        engines[A].onConsensusMessage(signed(signers.get(C), ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(2, viewTwo, AppBlockCodec.serialize(rebuiltAtViewOne(x))),
                sequence.incrementAndGet()));
        verify(loggers[A], timeout(5_000)).warn("Re-proposal at height {} view {} is not the block its prepared "
                + "certificate names — rejecting", 1L, 2L);
        assertThat(currentView(A)).isEqualTo(2L);

        int beforeCommit = outbox.get(A).size();
        deliverLast(C, A, ConsensusCodec.TOPIC_PREPARE);
        await("A's view-2 round forms its prepared certificate and commits",
                () -> topicsSince(A, beforeCommit).contains(ConsensusCodec.TOPIC_COMMIT));
        assertThat(ledgers.get(A).metaBytes("consensus_commit_vote_1_2")).isEqualTo(AppBlockCodec.blockHash(x));
    }

    // ------------------------------------------------------------------
    // T5: restart mid-recovery
    // ------------------------------------------------------------------

    /**
     * T5. A member restarted after its view-1 prepare re-gossips the re-proposal from its vote-lock envelope and
     * prepares the same block again; after its view-1 commit it still finalizes. It never prepares two blocks in a
     * view.
     */
    @Test
    void memberRestartedMidRecoveryRegossipsTheReproposalAndFinalizes() throws Exception {
        AppBlock x = finalizeXAtAOnly();
        byte[] h0 = AppBlockCodec.blockHash(x);
        installTogether(B, C, 1);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares in view 1", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));

        stop(C);
        createEngine(C);
        assertThat(currentView(C)).isEqualTo(1L);
        int afterPrepareRestart = outbox.get(C).size();
        engines[C].proposeTick(); // the lock is in the current view: re-gossip it
        await("C prepares the re-gossiped re-proposal",
                () -> topicsSince(C, afterPrepareRestart).contains(ConsensusCodec.TOPIC_PREPARE));
        assertPreparesOnlyFor(C, 1, h0);

        int fromB = outbox.get(B).size();
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the view-1 prepared certificate",
                () -> topicsSince(B, fromB).contains(ConsensusCodec.TOPIC_PREPARED));
        int beforeCommit = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits in view 1", () -> topicsSince(C, beforeCommit).contains(ConsensusCodec.TOPIC_COMMIT));

        stop(C);
        createEngine(C);
        int afterCommitRestart = outbox.get(C).size();
        engines[C].proposeTick();
        await("C rebuilds its view-1 round",
                () -> topicsSince(C, afterCommitRestart).contains(ConsensusCodec.TOPIC_PREPARE));
        assertPreparesOnlyFor(C, 1, h0);
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT);
        await("C finalizes X", () -> engines[C].tipHeight() == 1);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(h0);
        assertThat(ledgers.get(C).block(1).orElseThrow().cert().view()).isEqualTo(1L);
    }

    /** T5. A leader whose only copy is an expired vote-lock envelope still re-proposes the certified bytes. */
    @Test
    void leaderWithAnExpiredVoteLockEnvelopeStillReproposesTheBytes() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare(); // B voted for X; only A holds the prepared certificate and value
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        stop(A);
        AppMessage locked = ConsensusCodec.decodeEnvelope(ledgers.get(B).voteLockEnvelope(1).orElseThrow());
        AppMessage expired = AppMessage.builder().version(locked.getVersion()).messageId(locked.getMessageId())
                .chainId(locked.getChainId()).topic(locked.getTopic()).sender(locked.getSender())
                .senderSeq(locked.getSenderSeq()).expiresAt(System.currentTimeMillis() / 1_000 - 60)
                .body(locked.getBody()).authScheme(locked.getAuthScheme()).authProof(locked.getAuthProof()).build();
        ledgers.get(B).putVoteLockEnvelope(1, ConsensusCodec.encodeEnvelope(expired));
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1")).isNull();

        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(B);
        assertThat(reproposal.blockBytes()).isEqualTo(AppBlockCodec.serialize(x));
    }

    // ------------------------------------------------------------------
    // T10 (D11): fresh-value limit and re-proposal size
    // ------------------------------------------------------------------

    /**
     * D11: the fresh limit is judged at the open height only, whose membership is final. A proposal for a height
     * above it, whose parent has not committed here, is deferred like any ahead-of-tip proposal, even when it is
     * above the limit the current membership gives that height.
     */
    @Test
    void proposalAheadOfTheTipIsDeferredBeforeTheFreshLimitIsJudged() throws Exception {
        long blockBytes = 9 * 70_000L + AppChainEngine.newViewReserve(3)
                + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        configCustomizer = builder -> builder.blockMaxBytes(blockBytes);
        startGroup();
        long proposalBytes = blockBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        long limit = engines[C].freshProposalMaxBytes(2);
        List<AppMessage> oversized = messagesFillingBlock(limit + 1);
        AppBlock ahead = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 2, new byte[32], 0, new byte[32], 0,
                new byte[0], System.currentTimeMillis(), AppBlockCodec.messagesRoot(oversized), new byte[32],
                oversized, signers.get(A).publicKey(), new byte[0], FinalityCert.empty());
        int size = AppBlockCodec.serialize(ahead).length;
        assertThat((long) size).isGreaterThan(limit).isLessThanOrEqualTo(proposalBytes);

        engines[C].onConsensusMessage(signed(signers.get(A), ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(ahead), sequence.incrementAndGet()));
        verify(loggers[C], timeout(5_000)).debug("Proposal at height {} deferred: {}", 2L,
                "ahead of local tip (expected 1)");
        assertThat(engines[C].oversizedProposalsRejected()).as("not judged before its parent commits").isZero();
        verify(loggers[C], never()).warn(eq("Proposal exceeds the fresh proposal limit ({} > {}) at height {} "
                + "— rejecting"), any(Object[].class));
    }

    /**
     * T10. A fresh block of exactly {@code P - R(n)} bytes is prepared, recovered through a re-proposal within
     * {@code P + 64}, re-gossiped after a restart and finalized; one byte more is rejected by followers.
     */
    @Test
    void freshBlockAtTheReserveLimitIsRecoveredAndOneByteMoreIsRejected() throws Exception {
        long blockBytes = 9 * 70_000L + AppChainEngine.newViewReserve(3)
                + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        configCustomizer = builder -> builder.blockMaxBytes(blockBytes);
        startGroup();
        long proposalBytes = blockBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        long limit = engines[A].freshProposalMaxBytes(1);
        assertThat(limit).isEqualTo(proposalBytes - AppChainEngine.newViewReserve(3));

        // A's pool selection keeps a per-message margin, so A's own proposal of exactly the limit is built here and
        // sent in A's name.
        List<AppMessage> exact = messagesFillingBlock(limit);
        AppBlock unrooted = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, new byte[32], 0,
                AppBlock.GENESIS_PREV_HASH, 0, new byte[0], System.currentTimeMillis(),
                AppBlockCodec.messagesRoot(exact), new byte[32], exact, signers.get(A).publicKey(), new byte[0],
                FinalityCert.empty());
        AppBlock x = withStateRoot(unrooted, stateRootAt(A, unrooted));
        assertThat((long) AppBlockCodec.serialize(x).length).as("the fresh block fills the limit").isEqualTo(limit);

        List<AppMessage> oversized = messagesFillingBlock(limit + 1);
        AppBlock tooLarge = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, new byte[32], 0,
                AppBlock.GENESIS_PREV_HASH, 0, new byte[0], x.timestamp(), AppBlockCodec.messagesRoot(oversized),
                x.stateRoot(), oversized, signers.get(A).publicKey(), new byte[0], FinalityCert.empty());
        engines[C].onConsensusMessage(signed(signers.get(A), ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(tooLarge), sequence.incrementAndGet()));
        verify(loggers[C], timeout(5_000)).warn("Proposal exceeds the fresh proposal limit ({} > {}) at height {} "
                + "— rejecting", AppBlockCodec.serialize(tooLarge).length, limit, 1L);

        AppMessage proposal = signed(signers.get(A), ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(x),
                sequence.incrementAndGet());
        engines[B].onConsensusMessage(proposal);
        engines[C].onConsensusMessage(proposal);
        await("B and C prepare", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE)
                && topics(C).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B forms the prepared certificate", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARED));
        await("B records it", () -> storedPreparedValue(B) != null);
        stop(A);
        installTogether(B, C, 1);
        awaitReproposal(B);
        AppMessage reproposal = lastSent(B, ConsensusCodec.TOPIC_REPROPOSE);
        assertThat((long) reproposal.getBody().length).as("within P + W")
                .isLessThanOrEqualTo(proposalBytes + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES)
                .isGreaterThan(limit);

        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        stop(C);
        createEngine(C);
        int afterRestart = outbox.get(C).size();
        engines[C].proposeTick();
        await("C re-gossips and prepares again",
                () -> topicsSince(C, afterRestart).contains(ConsensusCodec.TOPIC_PREPARE));
        finishPreparedRound(B, C);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
        assertThat(ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }

    /**
     * T10 live membership rule. A fresh proposal that would activate a governed change breaking the reserve floor
     * gets no vote, and an honest leader leaves those commands out.
     */
    @Test
    void governedChangeBreakingTheReserveFloorIsRefusedAndLeftOut() throws Exception {
        long blockBytes = floorHoldsForThreeNotFour();
        configCustomizer = builder -> builder.maxMessageBytes(1_024).blockMaxBytes(blockBytes);
        engineSetup = (member, engine) -> {
            // Three members at threshold 3, so a fourth member keeps a valid quorum (4 at 3) but breaks the floor.
            groups[member].appendEpoch(1, members, 3);
            engine.setGovernance(new GovernedMembership(groups[member],
                    signers.get(A).publicKeyHex(), 600, 0, mock(Logger.class)));
        };
        startGroup();
        byte[] command = GovernedMembership.encodeCommand(GovernedMembership.OP_ADD, seed(44), 0, 10);
        List<AppMessage> approvals = List.of(signed(signers.get(A), GovernedMembership.TOPIC, command, 1),
                signed(signers.get(B), GovernedMembership.TOPIC, command, 1),
                signed(signers.get(C), GovernedMembership.TOPIC, command, 1));
        // A harmless change in the same block: threshold 2 of the same three members.
        byte[] threshold = GovernedMembership.encodeCommand(GovernedMembership.OP_SET_THRESHOLD, null, 2, 10);
        List<AppMessage> harmless = List.of(signed(signers.get(A), GovernedMembership.TOPIC, threshold, 3),
                signed(signers.get(B), GovernedMembership.TOPIC, threshold, 3),
                signed(signers.get(C), GovernedMembership.TOPIC, threshold, 3));
        AppMessage ordinary = message(signers.get(A), "ordinary", 2);

        AppBlock crafted = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, new byte[32], 0, AppBlock.GENESIS_PREV_HASH,
                0, new byte[0], System.currentTimeMillis(), AppBlockCodec.messagesRoot(approvals),
                new byte[32], approvals, signers.get(A).publicKey(), new byte[0], FinalityCert.empty());
        engines[B].onConsensusMessage(signed(signers.get(A), ConsensusCodec.TOPIC_PROPOSE,
                AppBlockCodec.serialize(crafted), sequence.incrementAndGet()));
        verify(loggers[B], timeout(5_000)).warn("Proposal at height {} activates a governed membership change "
                + "that breaks the reserve floor — not voting ({} command(s))", 1L, 1);
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);

        approvals.forEach(pools[A]::add);
        harmless.forEach(pools[A]::add);
        pools[A].add(ordinary);
        AppBlock proposed = awaitProposal(A);
        assertThat(proposed.messages()).as("only the floor-breaking command's approvals are left out")
                .extracting(AppMessage::getMessageIdHex).containsExactlyInAnyOrderElementsOf(
                        java.util.stream.Stream.concat(harmless.stream(), java.util.stream.Stream.of(ordinary))
                                .map(AppMessage::getMessageIdHex).toList());
        assertThat(pools[A].size()).as("the proposed messages stay pooled until they finalize").isEqualTo(4);
    }

    /**
     * #145 with the D11 live rule: a follower judges the leader's selection with the leader's floor filter, so
     * approvals no leader may propose (their change would break the reserve floor) are no work. With only those
     * pooled, B never times the leader out, and the approvals leave its pool.
     */
    @Test
    void followerDoesNotTimeOutALeaderForFloorBreakingApprovals() throws Exception {
        long blockBytes = floorHoldsForThreeNotFour();
        configCustomizer = builder -> builder.maxMessageBytes(1_024).blockMaxBytes(blockBytes);
        engineSetup = (member, engine) -> {
            groups[member].appendEpoch(1, members, 3);
            engine.setGovernance(new GovernedMembership(groups[member],
                    signers.get(A).publicKeyHex(), 600, 0, mock(Logger.class)));
        };
        startGroup();
        byte[] command = GovernedMembership.encodeCommand(GovernedMembership.OP_ADD, seed(44), 0, 10);
        for (int member : List.of(A, B, C)) {
            pools[B].add(signed(signers.get(member), GovernedMembership.TOPIC, command, 1));
        }
        int fromB = outbox.get(B).size();
        long until = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS + 500;
        while (System.currentTimeMillis() < until) {
            engines[B].proposeTick();
            Thread.sleep(25);
        }
        assertThat(topicsSince(B, fromB)).as("no timeout for approvals no leader may propose")
                .doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(pools[B].size()).as("the floor-breaking approvals left the pool").isZero();
    }

    /**
     * #145 with ADR-068 D3: a leader whose view requires a prepared value it does not hold counts that value as work.
     * A and C prepared X and hold its certificate; B never saw it and leads view 1; no pool holds anything and no
     * member has system work. A is gone. B's own ticks time it out toward view 2, so B and C install it and C
     * re-proposes X.
     */
    @Test
    void leaderLackingTheRequiredPreparedValueTimesOutWithoutOtherWork() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepareWith(C);
        deliverLast(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("C records the prepared certificate",
                () -> ledgers.get(C).metaBytes("consensus_highest_prepared_1") != null);
        installTogether(A, C, 1);
        deliverLast(C, B, ConsensusCodec.TOPIC_NEW_VIEW);
        await("B installs view 1", () -> currentView(B) == 1);
        stop(A);
        systemWorkPending.clear(); // only the prepared value is left to drive the view change
        assertThat(pools[B].size()).isZero();
        assertThat(pools[C].size()).isZero();

        long until = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS + 2_000;
        while (!sentTimeoutToward(B, 2) && System.currentTimeMillis() < until) {
            engines[B].proposeTick();
            Thread.sleep(25);
        }
        assertThat(sentTimeoutToward(B, 2)).as("B, the view-1 leader without the value, times out").isTrue();
        until = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS + 2_000;
        while (!sentTimeoutToward(C, 2) && System.currentTimeMillis() < until) {
            engines[C].proposeTick();
            Thread.sleep(25);
        }
        assertThat(sentTimeoutToward(C, 2)).as("C, which holds a lock, times out").isTrue();
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("view 2 installs", () -> currentView(B) == 2 && currentView(C) == 2);
        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(C);
        assertThat(reproposal.blockBytes()).as("the exact origin bytes").isEqualTo(AppBlockCodec.serialize(x));
    }

    // ------------------------------------------------------------------
    // T11: time, expiry and L1 rules
    // ------------------------------------------------------------------

    /** T11. A fresh {@code propose} at view &gt; 0 with an UNKNOWN L1 reference is not voted. */
    @Test
    void freshProposeAtALaterViewWithAnUnknownL1ReferenceIsNotVoted() throws Exception {
        L1Verdicts verdicts = withL1(List.of());
        startGroup();
        verdicts.reference[C] = AppChainEngine.L1RefVerdict.UNKNOWN;
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "fresh", 1));
        AppBlock fresh = awaitProposal(B);
        assertThat(fresh.view()).isEqualTo(1);
        deliverLast(B, C, ConsensusCodec.TOPIC_PROPOSE);
        verify(loggers[C], timeout(5_000)).warn(
                "Proposal L1 ref (slot {}) is outside our independently verified live window — not voting", 100L);
        assertThat(topics(C)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);
    }

    /**
     * T11. A re-proposal is judged under the exact-value rules: an UNKNOWN L1 reference and observation are accepted
     * on the prepared QC, the completeness of the observation prefix is not re-run (an epoch job that became
     * eligible since the prepare does not turn the unchanged block into MISMATCH), AHEAD defers and MISMATCH
     * rejects.
     */
    @Test
    void reproposalFollowsTheExactValueObservationRules() throws Exception {
        L1Observation observation = L1Observation.transaction("observer", seed(61), 0, 50, seed(62), new byte[]{7});
        L1Verdicts verdicts = withL1(List.of(observation));
        startGroup();
        AppBlock x = proposeAndPrepare();
        assertThat(x.messages().getFirst().getTopic()).isEqualTo(observation.topic());
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        // Since the prepare, the L1 window moved past X and a new epoch fact became due.
        for (int member : List.of(A, C)) {
            verdicts.reference[member] = AppChainEngine.L1RefVerdict.UNKNOWN;
            verdicts.freshPrefix[member] = AppChainEngine.L1RefVerdict.MISMATCH;
        }
        verdicts.observation[C] = AppChainEngine.L1RefVerdict.UNKNOWN;
        installTogether(B, C, 1);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares the re-proposal", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(verdicts.certifiedChecks[C]).as("the prefix was judged as a certified value").isPositive();

        int fromA = outbox.get(A).size();
        verdicts.observation[A] = AppChainEngine.L1RefVerdict.MISMATCH;
        deliverLast(B, A, ConsensusCodec.TOPIC_REPROPOSE);
        verify(loggers[A], timeout(5_000)).warn("Re-proposal at height {} contradicts this member's L1 view "
                + "— rejecting", 1L);
        verdicts.observation[A] = AppChainEngine.L1RefVerdict.AHEAD;
        deliverLast(B, A, ConsensusCodec.TOPIC_REPROPOSE);
        Thread.sleep(300);
        assertThat(topicsSince(A, fromA)).as("AHEAD defers").doesNotContain(ConsensusCodec.TOPIC_PREPARE);
        verdicts.observation[A] = AppChainEngine.L1RefVerdict.OK;
        await("the deferred re-proposal is retried and prepared",
                () -> topicsSince(A, fromA).contains(ConsensusCodec.TOPIC_PREPARE));
    }

    /**
     * Fix round, Codex P1: a member whose epoch-observation jobs have a hole at the recovered value's epoch (it
     * restarted with jobs before and after it) verifies the re-proposal in certified-history mode: the missing
     * historical job is UNKNOWN, not MISMATCH, so it prepares and the height does not stall.
     */
    @Test
    void reproposalWithAnEpochFactMissingFromTheLocalJobsIsVerifiedAsHistory() throws Exception {
        L1Observation observation = L1Observation.transaction("observer", seed(61), 0, 50, seed(62), new byte[]{7});
        L1Verdicts verdicts = withL1(List.of(observation));
        startGroup();
        proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        verdicts.historicalGap[C] = true;
        installTogether(B, C, 1);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares the re-proposal", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
    }

    /**
     * Fix round, Codex P1: the re-proposing leader runs the exact-value L1 checks before it locks or signs. AHEAD
     * waits for its L1 view; once the view is OK it re-proposes.
     */
    @Test
    void leaderWaitsForItsL1ViewBeforeReproposing() throws Exception {
        L1Verdicts verdicts = withL1(List.of());
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        installTogether(B, C, 1);
        verdicts.reference[B] = AppChainEngine.L1RefVerdict.AHEAD;
        for (int tick = 0; tick < 3; tick++) {
            engines[B].proposeTick();
            Thread.sleep(50);
        }
        assertThat(topics(B)).as("B waits while its L1 view is behind").doesNotContain(ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(ledgers.get(B).prepareVoteLock(1).orElseThrow().view()).as("no view-1 lock yet").isZero();
        verdicts.reference[B] = AppChainEngine.L1RefVerdict.OK;
        assertThat(awaitReproposal(B).blockBytes()).isEqualTo(AppBlockCodec.serialize(x));
    }

    /**
     * Fix round, Codex P1: a leader whose own L1 view contradicts the recovered value does not lock, sign or
     * re-propose it; it times out like a follower.
     */
    @Test
    void leaderWhoseL1ViewContradictsTheRecoveredValueTimesOut() throws Exception {
        L1Verdicts verdicts = withL1(List.of());
        startGroup();
        proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        installTogether(B, C, 1);
        verdicts.reference[B] = AppChainEngine.L1RefVerdict.MISMATCH;
        timeOutToward(B, 2);
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(ledgers.get(B).prepareVoteLock(1).orElseThrow().view()).as("no view-1 lock").isZero();
    }

    /**
     * Fix round, Fable P3: when re-executing the recovered value fails locally, the leader remembers it for the view,
     * does not re-execute on every tick, and times out like a follower.
     */
    @Test
    void leaderWhoseReExecutionFailsLocallyTimesOut() throws Exception {
        startGroup();
        proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        installTogether(B, C, 1);
        applyFails[B] = true;
        timeOutToward(B, 2);
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_REPROPOSE);
        verify(loggers[B], timeout(5_000).times(1)).error(eq("Not re-proposing at height {} view {}: re-executing "
                + "the prepared value failed here (errorType={})"), eq(1L), eq(1L), (Object) any());
        verify(loggers[B], never()).error(eq("App-chain propose tick failed (errorType={})"), (Object) any());
    }

    /**
     * Final M2 round (Fable): an observation source that turns unhealthy while the leader re-executes the recovered
     * value stops the leader before it locks, signs or publishes; the view deadline still times it out.
     */
    @Test
    void leaderThatTurnsUnhealthyDuringReExecutionDoesNotPublishAndTimesOut() throws Exception {
        startGroup();
        proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        installTogether(B, C, 1);
        java.util.concurrent.atomic.AtomicBoolean healthy = new java.util.concurrent.atomic.AtomicBoolean(true);
        engines[B].setVotingHealth(healthy::get);
        onApply[B] = () -> healthy.set(false);
        Thread.sleep(2 * ROUND_TIMEOUT_MS + 100); // the view-1 deadline has passed when B re-executes
        int fromB = outbox.get(B).size();
        engines[B].proposeTick();
        await("B times out toward view 2", () -> sentTimeoutToward(B, 2));
        assertThat(topicsSince(B, fromB)).doesNotContain(ConsensusCodec.TOPIC_REPROPOSE)
                .doesNotContain(ConsensusCodec.TOPIC_PREPARE);
        assertThat(ledgers.get(B).prepareVoteLock(1).orElseThrow().view()).as("no view-1 lock").isZero();
    }

    /**
     * Final M2 round (Fable): a non-fatal {@link Error} while the leader re-executes the recovered value is a local
     * fault like an exception: logged once, never re-executed every tick, and the leader times out.
     */
    @Test
    void leaderWhoseReExecutionFailsWithAnErrorTimesOutOnce() throws Exception {
        startGroup();
        proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B records X", () -> storedPreparedValue(B) != null);
        installTogether(B, C, 1);
        applyFailsWithError[B] = true;
        timeOutToward(B, 2);
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_REPROPOSE);
        verify(loggers[B], timeout(5_000).times(1)).error(eq("Not re-proposing at height {} view {}: re-executing "
                + "the prepared value failed here (errorType={})"), eq(1L), eq(1L), eq("java.lang.AssertionError"));
        verify(loggers[B], never()).error(eq("App-chain propose tick failed (errorType={})"), (Object) any());
    }

    // ------------------------------------------------------------------

    /** Mutable per-member L1 verdicts the engines consult. */
    private static final class L1Verdicts {
        final AppChainEngine.L1RefVerdict[] reference = filledVerdicts();
        final AppChainEngine.L1RefVerdict[] observation = filledVerdicts();
        final AppChainEngine.L1RefVerdict[] freshPrefix = filledVerdicts();
        /** Members with a hole in their epoch-observation jobs: MISMATCH when fresh, UNKNOWN in history mode. */
        final boolean[] historicalGap = new boolean[3];
        final int[] certifiedChecks = new int[3];

        private static AppChainEngine.L1RefVerdict[] filledVerdicts() {
            AppChainEngine.L1RefVerdict[] verdicts = new AppChainEngine.L1RefVerdict[3];
            Arrays.fill(verdicts, AppChainEngine.L1RefVerdict.OK);
            return verdicts;
        }
    }

    /** Every engine runs with a stable L1 reference (slot 100); A injects {@code observations} at view 0. */
    private L1Verdicts withL1(List<L1Observation> observations) {
        L1Verdicts verdicts = new L1Verdicts();
        configCustomizer = builder -> builder.l1StabilityDepth(1);
        engineSetup = (member, engine) -> {
            engine.setL1RefSupplier(() -> new AppChainEngine.L1Ref(100, seed(63)));
            engine.setL1RefValidator((slot, hash) -> verdicts.reference[member]);
            engine.setObservationValidator((sequenced, history) -> verdicts.historicalGap[member]
                    ? (history ? AppChainEngine.L1RefVerdict.UNKNOWN : AppChainEngine.L1RefVerdict.MISMATCH)
                    : verdicts.observation[member]);
            engine.setObservationPrefixValidator((context, certified) -> {
                if (certified) {
                    verdicts.certifiedChecks[member]++;
                    return AppChainEngine.L1RefVerdict.OK;
                }
                return verdicts.freshPrefix[member];
            });
            if (member == A) {
                engine.setMandatoryInputProvider(reference -> observations.stream()
                        .map(observation -> signed(signers.get(A), observation.topic(), observation.encode(), 0))
                        .toList());
            }
        };
        return verdicts;
    }

    /** {@code follower} already prepared {@code leader}'s round: exchange the remaining votes until both finalize. */
    private void finishPreparedRound(int leader, int follower) throws Exception {
        long height = engines[leader].tipHeight() + 1;
        int fromLeader = outbox.get(leader).size();
        int fromFollower = outbox.get(follower).size();
        deliverLast(follower, leader, ConsensusCodec.TOPIC_PREPARE);
        await("the leader commits", () -> topicsSince(leader, fromLeader).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(leader, follower, ConsensusCodec.TOPIC_PREPARED);
        await("the follower commits",
                () -> topicsSince(follower, fromFollower).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(follower, leader, ConsensusCodec.TOPIC_COMMIT);
        deliverLast(leader, follower, ConsensusCodec.TOPIC_COMMIT);
        await("both finalize", () -> engines[leader].tipHeight() == height
                && engines[follower].tipHeight() == height);
    }

    /** §1.2 order: A finalizes X in view 0 from A's and B's commits, and nothing from A reaches anyone after. */
    private AppBlock finalizeXAtAOnly() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits X in view 0", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(B, A, ConsensusCodec.TOPIC_COMMIT);
        await("A finalizes X", () -> engines[A].tipHeight() == 1);
        // A enqueues its certificate notice just after its tip moves; the harness never delivers it.
        await("A's certificate notice never leaves A", () -> topics(A).contains(ConsensusCodec.TOPIC_CERT));
        return x;
    }

    /** The same value as {@code x}, rebuilt in view 1 by B with B's NewView: another block hash. */
    private AppBlock rebuiltAtViewOne(AppBlock x) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, x.height(), x.consensusContextDigest(), 1, x.prevHash(),
                x.l1Slot(), x.l1BlockHash(), x.timestamp(), x.messagesRoot(), x.stateRoot(), x.messages(),
                signers.get(B).publicKey(), lastNewView(B), FinalityCert.empty());
    }

    private byte[] lastNewView(int member) {
        return lastSent(member, ConsensusCodec.TOPIC_NEW_VIEW).getBody();
    }

    private AppMessage lastSent(int member, String topic) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (topic.equals(sent.get(index).getTopic())) {
                return sent.get(index);
            }
        }
        throw new AssertionError("no " + topic + " from " + member);
    }

    /** Every prepare {@code member} sent in {@code view} names {@code blockHash}. */
    private void assertPreparesOnlyFor(int member, long view, byte[] blockHash) {
        for (AppMessage envelope : outbox.get(member)) {
            if (ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())) {
                CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
                if (vote.view() == view) {
                    assertThat(vote.blockHash()).isEqualTo(blockHash);
                }
            }
        }
    }

    /** Replace {@code member}'s store with an empty one and start a new engine on it. */
    private void restartWithEmptyLedger(int member, String name) throws Exception {
        stop(member);
        ledgers.get(member).close();
        ledgers.set(member, new AppLedgerStore(directory.resolve(name).toString(), mock(Logger.class),
                TestStateCommitments.MPF));
        createEngine(member);
    }

    /** A block size whose reserve floor holds for three members and fails for four (1,024-byte messages). */
    private static long floorHoldsForThreeNotFour() {
        for (long blockBytes = 20_000; blockBytes < 200_000; blockBytes += 256) {
            AppChainConfig config = floorProbe(blockBytes);
            if (AppChainEngine.reserveFloorViolation(config, 3) == null
                    && AppChainEngine.reserveFloorViolation(config, 4) != null) {
                return blockBytes;
            }
        }
        throw new AssertionError("no block size separates three and four members");
    }

    private static AppChainConfig floorProbe(long blockBytes) {
        String key = signer(91).publicKeyHex();
        return AppChainConfig.builder(CHAIN).signingKeyHex(java.util.HexFormat.of().formatHex(seed(91)))
                .memberKeysHex(java.util.Set.of(key)).proposerKeyHex(key).threshold(1)
                .maxMessageBytes(1_024).blockMaxBytes(blockBytes)
                .stateCommitmentIdentity(TestStateCommitments.MPF).build();
    }
}
