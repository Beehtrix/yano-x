package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 T6: the stop-all cutover over real stores. The members run, stop; the offline tool reports, plans and
 * marks the stopped stores; the members start again on the marker. The old build's round state is the one it leaves:
 * for a rebuilt value, a view-1 block built from the recorded old-build block of
 * {@code adr068/v3-rebuilt-recovery.json} and re-rooted on this build.
 */
@Timeout(120)
class AppChainCutoverTest extends ThreeMemberEngineHarness {
    private static final BuildIdentity BUILD = new BuildIdentity(BuildIdentity.DEVELOPMENT, "");

    // ------------------------------------------------------------------
    // T6(a) a rebuilt value prepared on the old build
    // ------------------------------------------------------------------

    /** T6(a). No commit vote at T + 1: the new build re-proposes the rebuilt block's exact bytes and finalizes them. */
    @Test
    void rebuiltValueWithoutCommitVotesIsReproposedExactlyAndFinalized() throws Exception {
        AppBlock rebuilt = oldBuildLeavesTheRebuiltValuePrepared(false);
        JsonNode plan = planAll(null);
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        assertThat(plan.path("targetHeight").asLong()).isZero();
        assertThat(plan.path("legacyHeight").asLong()).isEqualTo(1);
        assertThat(plan.path("legacyBlockHash").asText()).isEqualTo(hex(AppBlockCodec.blockHash(rebuilt)));
        markAllAndRestart(plan);

        finalizeTheLegacyValueInViewTwo(rebuilt);
    }

    /** T6(a). Surviving commit votes at T + 1 that all name the rebuilt block pass the check. */
    @Test
    void rebuiltValueWhoseCommitVotesAllNameItIsReproposedAndFinalized() throws Exception {
        AppBlock rebuilt = oldBuildLeavesTheRebuiltValuePrepared(true);
        JsonNode plan = planAll(null);
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        markAllAndRestart(plan);

        finalizeTheLegacyValueInViewTwo(rebuilt);
    }

    /** T6(a). A view-0 commit vote for the origin block H0 beside the rebuilt H1's certificate halts: no marker. */
    @Test
    void viewZeroCommitVoteForTheOriginBlockHaltsWithNoMarker() throws Exception {
        oldBuildLeavesTheRebuiltValuePrepared(false);
        byte[] originHash = HexFormat.of().parseHex(fixture().path("viewZeroBlockHash").asText());
        withClosedStore(A, store -> store.metaPutBytesSync("consensus_commit_vote_1_0", originHash));

        JsonNode plan = planAll(null);

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("commit vote(s) at height 1 name another block");
        assertThat(plan.has("targetHeight")).isFalse();
        for (int member : List.of(A, B, C)) {
            int self = member;
            assertThatThrownBy(() -> AppChainCutover.mark(storeDir(self), plan, key(self), BUILD))
                    .hasMessageContaining("HALTED");
            assertThat(CutoverMarker.read(storeDir(member))).isNull();
        }
    }

    /**
     * T6(e). Stores holding prepared certificates from different views resolve to the highest view: A holds a view-0
     * certificate for its own block, B and C the recorded rebuilt block's view-1 certificate.
     */
    @Test
    void certificatesFromDifferentViewsResolveToTheHighestView() throws Exception {
        startGroup();
        pools[A].add(message(signers.get(A), "a view-0 value", 1));
        AppBlock viewZero = awaitProposal(A);
        AppBlock legacy = legacyRebuiltValue();
        stopAll();
        AppBlock rebuilt = writeRebuiltValueRecords(legacy, false);
        byte[] hash = AppBlockCodec.blockHash(viewZero);
        byte[] valueHash = AppBlockCodec.valueHash(viewZero);
        byte[] digest = CertifiedConsensusCodec.signingDigest(CertifiedConsensusCodec.Phase.PREPARE, 1, 0,
                viewZero.consensusContextDigest(), hash, valueHash);
        CertifiedConsensusCodec.QuorumCertificate lower = new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, 1, 0, viewZero.consensusContextDigest(), hash, valueHash,
                List.of(new FinalityCert.Signature(signers.get(A).publicKey(), signers.get(A).sign(digest)),
                        new FinalityCert.Signature(signers.get(B).publicKey(), signers.get(B).sign(digest))));
        withClosedStore(A, store -> {
            store.metaPutBytesSync("consensus_highest_prepared_1", CertifiedConsensusCodec.encodeQc(lower));
            store.metaPutBytesSync("consensus_prepared_value_1", AppBlockCodec.serialize(viewZero));
        });

        JsonNode plan = planAll(null);

        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        assertThat(plan.path("legacyBlockHash").asText()).isEqualTo(hex(AppBlockCodec.blockHash(rebuilt)));
    }

    /** A join marker written by {@code adopt} carries the donor's legacy height, hash and bound (C3). */
    @Test
    void adoptCarriesTheLegacyHeight() throws Exception {
        oldBuildLeavesTheRebuiltValuePrepared(false);
        JsonNode plan = planAll(null);
        CutoverMarker donor = AppChainCutover.mark(storeDir(A), plan, key(A), BUILD);
        assertThat(donor.legacyHeight).isEqualTo(1);

        CutoverMarker joined = AppChainCutover.adopt(directory.resolve("joiner"), donor, signer(5).publicKeyHex());

        assertThat(joined.origin).isEqualTo(CutoverMarker.ORIGIN_JOIN);
        assertThat(joined.legacyHeight).isEqualTo(donor.legacyHeight);
        assertThat(joined.legacyBlockHash).isEqualTo(donor.legacyBlockHash);
        assertThat(joined.legacyReproposeMaxBytes).isEqualTo(donor.legacyReproposeMaxBytes);
        assertThat(joined.pruningHeld()).isFalse();
    }

    /**
     * {@code adopt} is idempotent: a retry after a write that renamed the marker but failed to force the directory
     * finds exactly its own marker and succeeds. A marker for another member or another donor still refuses.
     */
    @Test
    void adoptIsIdempotentAndRefusesAnyOtherMarker() throws Exception {
        oldBuildLeavesTheRebuiltValuePrepared(false);
        JsonNode plan = planAll(null);
        CutoverMarker donor = AppChainCutover.mark(storeDir(A), plan, key(A), BUILD);
        java.nio.file.Path joiner = directory.resolve("joiner");
        String member = signer(5).publicKeyHex();

        CutoverMarker first = AppChainCutover.adopt(joiner, donor, member);
        CutoverMarker again = AppChainCutover.adopt(joiner, donor, member);

        assertThat(again.toJson()).isEqualTo(first.toJson());
        assertThatThrownBy(() -> AppChainCutover.adopt(joiner, donor, signer(6).publicKeyHex()))
                .hasMessageContaining("already has a different cutover marker");
        assertThatThrownBy(() -> AppChainCutover.adopt(joiner, CutoverMarker.genesis(CHAIN), member))
                .hasMessageContaining("already has a different cutover marker");

        java.nio.file.Path genesisJoiner = directory.resolve("genesis-joiner");
        AppChainCutover.adopt(genesisJoiner, CutoverMarker.genesis(CHAIN), member);
        assertThat(AppChainCutover.adopt(genesisJoiner, CutoverMarker.genesis(CHAIN), member).origin)
                .isEqualTo(CutoverMarker.ORIGIN_GENESIS);
        assertThatThrownBy(() -> AppChainCutover.adopt(genesisJoiner, donor, member))
                .hasMessageContaining("already has a different cutover marker");
    }

    /**
     * C1. A node that joins from an empty store with a static membership epoch exactly at {@code T + 1} that is not the
     * one the cutover checked reaches {@code T} by catch-up and then stays silent: the gate does not open.
     */
    @Test
    void emptyStoreJoinWithAnotherMembershipAfterTheTargetHaltsAtTheGate() throws Exception {
        startGroup();
        AppBlock one = finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();
        JsonNode plan = planAll(null);
        CutoverMarker donor = AppChainCutover.mark(storeDir(A), plan, key(A), BUILD);
        for (int member : List.of(A, B)) {
            AppChainCutover.mark(storeDir(member), plan, key(member), BUILD);
            reopen(member);
        }
        // C joins from an empty store, with a static epoch at T + 1 raising the threshold to 3.
        java.nio.file.Path joiner = directory.resolve("joiner");
        CutoverMarker joined = AppChainCutover.adopt(joiner, donor, key(C));
        ledgers.set(C, new AppLedgerStore(joiner.toString(), org.mockito.Mockito.mock(org.slf4j.Logger.class),
                TestStateCommitments.MPF));
        createEngine(C);
        groups[C].appendEpoch(2, members, 3);
        engines[C].setCutover(joined.targetHeight, joined.targetHash, 0, 0, joined.membersAfterTarget,
                joined.thresholdAfterTarget);

        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(1).orElseThrow())));
        await("C reaches T", () -> engines[C].tipHeight() == 1);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(one));
        int fromC = outbox.get(C).size();
        pools[A].add(message(signers.get(A), "after T", 2));
        awaitProposal(A);
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        org.mockito.Mockito.verify(loggers[C], org.mockito.Mockito.timeout(5_000)).error(
                org.mockito.ArgumentMatchers.eq("App-chain '{}': voting stays disabled at the cutover target: {}"),
                org.mockito.ArgumentMatchers.eq(CHAIN),
                org.mockito.ArgumentMatchers.contains("membership in effect after the cutover target"));
        for (int tick = 0; tick < 3; tick++) {
            engines[C].proposeTick();
            Thread.sleep(ROUND_TIMEOUT_MS);
        }
        assertThat(topicsSince(C, fromC)).as("C never votes").isEmpty();
    }

    /** The same membership history written in another member order is one membership. */
    @Test
    void theSameEpochsInAnotherMemberOrderAreReady() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();
        List<String> sorted = new ArrayList<>(new TreeSet<>(members));
        List<String> reversed = new ArrayList<>(sorted);
        java.util.Collections.reverse(reversed);
        withClosedStore(A, store -> store.metaPutString("member_epochs", "0|2|" + String.join(",", sorted)));
        withClosedStore(B, store -> store.metaPutString("member_epochs", "0|2|" + String.join(",", reversed)));

        JsonNode plan = planAll(storeDir(A));

        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
    }

    /** Static admin epochs start at each node's own tip, so a past epoch's start height may differ. */
    @Test
    void aPastEpochAtAnotherHeightIsReady() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();
        String keys = String.join(",", new TreeSet<>(members));
        withClosedStore(A, store -> store.metaPutString("member_epochs", "0|2|" + keys + ";1|2|" + keys));
        withClosedStore(B, store -> store.metaPutString("member_epochs", "0|2|" + keys + ";2|2|" + keys));
        withClosedStore(C, store -> store.metaPutString("member_epochs", "0|2|" + keys));

        JsonNode plan = planAll(storeDir(A));

        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
    }

    /** The members on the target must agree on the membership scheduled after it. */
    @Test
    void differentMembershipEpochsOnTheTargetHalt() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();
        withClosedStore(A, store -> store.metaPutString("member_epochs",
                "0|2|" + String.join(",", new TreeSet<>(members)) + ";9|3|" + String.join(",", members)));

        JsonNode plan = planAll(storeDir(A));

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("hold different memberships after it");
    }

    /** A member that never created its store reports tip 0, not a missing report (Fable 3). */
    @Test
    void missingStoreReportsTipZero() {
        JsonNode report = AppChainCutover.report(directory.resolve("never-created"), CHAIN, signer(5).publicKeyHex(),
                BUILD);
        JsonNode tip = report.required("tipHeight");
        assertThat(tip.isIntegralNumber()).isTrue();
        assertThat(tip.asLong()).isZero();
        assertThat(report.path("preparedCertificates")).isEmpty();
    }

    // ------------------------------------------------------------------
    // T6(b) a prepare lock above the tip, no certificate anywhere
    // ------------------------------------------------------------------

    /** T6(b). The check is clean; after the cutover the height finalizes with a fresh value in a later view. */
    @Test
    void prepareLockWithoutACertificateIsCleanAndTheHeightFinalizesAfterTheCutover() throws Exception {
        startGroup();
        AppBlock one = finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        pools[A].add(message(signers.get(A), "locked", 2));
        AppBlock locked = awaitProposal(A);
        deliverLast(A, B, ConsensusCodec.TOPIC_PROPOSE);
        await("B prepares and locks", () -> ledgers.get(B).prepareVoteLock(2).isPresent());
        stopAll();

        JsonNode plan = planAll(null);
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        assertThat(plan.path("targetHeight").asLong()).isEqualTo(1);
        assertThat(plan.path("targetHash").asText()).isEqualTo(hex(AppBlockCodec.blockHash(one)));
        assertThat(plan.path("legacyHeight").asLong()).as("a lock without a certificate is no legacy height")
                .isZero();
        markAllAndRestart(plan);

        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "fresh", 3));
        AppBlock fresh = awaitProposal(B);
        assertThat(AppBlockCodec.blockHash(fresh)).isNotEqualTo(AppBlockCodec.blockHash(locked));
        finalizeLeaderProposalWith(B, C);
        assertThat(engines[C].tipHeight()).isEqualTo(2);
    }

    /** T6(b). On an idle chain every member reports the target tip and no work is pending after the start. */
    @Test
    void idleChainPassesTheSuccessCheckOnTheSameTip() throws Exception {
        startGroup();
        AppBlock one = finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();

        markAllAndRestart(planAll(null));

        for (int member : List.of(A, B, C)) {
            engines[member].proposeTick();
            assertThat(engines[member].tipHeight()).isEqualTo(1);
            assertThat(ledgers.get(member).tipHash()).isEqualTo(AppBlockCodec.blockHash(one));
        }
    }

    // ------------------------------------------------------------------
    // T6(d) the build check
    // ------------------------------------------------------------------

    /** T6(d). A member whose report names another build halts the plan, and a plan of another build marks nothing. */
    @Test
    void anotherBuildIsCaughtByTheBuildCheck() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        stopAll();
        BuildIdentity old = new BuildIdentity("0.1.0-pre6", "ab".repeat(32));
        List<JsonNode> reports = new ArrayList<>();
        reports.add(AppChainCutover.report(storeDir(A), CHAIN, key(A), BUILD));
        reports.add(AppChainCutover.report(storeDir(B), CHAIN, key(B), old));
        reports.add(AppChainCutover.report(storeDir(C), CHAIN, key(C), BUILD));

        JsonNode halted = AppChainCutover.plan(facts(), reports, storeDir(A), BUILD);

        assertThat(halted.path("status").asText()).isEqualTo("HALTED");
        assertThat(halted.path("halts").toString()).contains("reported build 0.1.0-pre6");
        JsonNode ready = planAll(null);
        assertThatThrownBy(() -> AppChainCutover.mark(storeDir(A), ready, key(A), old))
                .hasMessageContaining("is not the build the plan was made with");
        assertThat(CutoverMarker.read(storeDir(A))).isNull();
    }

    // ------------------------------------------------------------------
    // T6(e) halts: a missing report, a scheduled epoch that breaks the floor
    // ------------------------------------------------------------------

    /**
     * T6(e). An origin-bytes legacy value of exactly {@code P} bytes (the old fresh limit), whose commit votes all
     * name it: the check passes, and the view-1 leader re-proposes it in an envelope above {@code P + 64} and within
     * {@code P + R(n) + 64}. A follower prepares it, re-gossips it after a restart, and both finalize it.
     */
    @Test
    void legacyValueOfTheOldBlockLimitIsReproposedAboveTheUsualBoundAndFinalized() throws Exception {
        AppBlock legacy = oldBuildLeavesAMaximalOriginValuePrepared();
        long proposalBytes = blockMaxBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        JsonNode plan = planAll(null);
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        long bound = proposalBytes + AppChainEngine.newViewReserve(3) + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES;
        assertThat(plan.path("legacyReproposeMaxBytes").asLong()).isEqualTo(bound);
        markAllAndRestart(plan);

        installTogether(B, C, 1);
        awaitReproposal(B);
        AppMessageEnvelope reproposal = lastReproposalEnvelope(B);
        assertThat((long) reproposal.bodyLength).as("above P + 64, within P + R(n) + 64")
                .isGreaterThan(proposalBytes + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES)
                .isLessThanOrEqualTo(bound);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        stop(C);
        createEngine(C);
        CutoverMarker marker = CutoverMarker.read(storeDir(C));
        engines[C].setCutover(marker.targetHeight, marker.targetHash, marker.legacyHeight,
                marker.legacyReproposeMaxBytes);
        int afterRestart = outbox.get(C).size();
        engines[C].proposeTick();
        await("C re-gossips its locked re-proposal and prepares again",
                () -> topicsSince(C, afterRestart).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, B, ConsensusCodec.TOPIC_PREPARE);
        await("B commits", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(B, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topicsSince(C, afterRestart).contains(ConsensusCodec.TOPIC_COMMIT));
        deliverLast(C, B, ConsensusCodec.TOPIC_COMMIT);
        deliverLast(B, C, ConsensusCodec.TOPIC_COMMIT);
        await("both finalize", () -> engines[B].tipHeight() == 1 && engines[C].tipHeight() == 1);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(AppBlockCodec.blockHash(legacy));
        assertThat(ledgers.get(B).block(1).orElseThrow().cert().view()).isEqualTo(1);
    }

    /** T6(e) without the legacy bound (the fix): the same re-proposal exceeds {@code P + 64} and is rejected. */
    @Test
    void withoutTheLegacyBoundTheReproposalOfTheOldLimitIsRejected() throws Exception {
        oldBuildLeavesAMaximalOriginValuePrepared();
        markAllAndRestart(planAll(null));
        for (int member : List.of(A, B, C)) {
            engines[member].setCutover(0, new byte[0], 0, 0);
        }

        installTogether(B, C, 1);
        awaitReproposal(B);
        int fromC = outbox.get(C).size();
        deliverLast(B, C, ConsensusCodec.TOPIC_REPROPOSE);
        org.mockito.Mockito.verify(loggers[C], org.mockito.Mockito.timeout(5_000)).warn(
                org.mockito.ArgumentMatchers.eq("Re-proposal exceeds its byte budget ({} > {}) — rejecting"),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.eq(blockMaxBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES
                        + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES));
        assertThat(topicsSince(C, fromC)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);
    }

    /** T6(e). A missing member report leaves the chain halted with no marker. */
    @Test
    void missingReportHalts() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        stopAll();
        List<JsonNode> reports = List.of(
                AppChainCutover.report(storeDir(A), CHAIN, key(A), BUILD),
                AppChainCutover.report(storeDir(C), CHAIN, key(C), BUILD));

        JsonNode plan = AppChainCutover.plan(facts(), reports, storeDir(A), BUILD);

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("missing report(s) from member(s) [" + key(B) + "]");
    }

    /** T6(e). A scheduled membership epoch that would break the D11 floor writes no marker. */
    @Test
    void scheduledEpochBreakingTheFloorHalts() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        stopAll();
        List<String> eight = new ArrayList<>(members);
        for (int fill = 1; fill <= 5; fill++) {
            eight.add(signer(fill).publicKeyHex());
        }
        String epochs = "0|2|" + String.join(",", new TreeSet<>(members)) + ";9|5|" + String.join(",", eight);
        for (int member : List.of(A, B, C)) {
            withClosedStore(member, store -> store.metaPutString("member_epochs", epochs));
        }
        // Three members fit 24 KiB blocks with 8 KiB messages; eight do not.
        AppChainCutover.ChainFacts tight = new AppChainCutover.ChainFacts(CHAIN, members, 2, 64 * 1024, 8 * 1024);
        assertThat(AppChainEngine.reserveFloorViolation(tight.proposalMaxBytes(), tight.maxMessageBytes(), 3))
                .isNull();

        JsonNode plan = AppChainCutover.plan(tight, reports(), storeDir(A), BUILD);

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET");
    }

    /**
     * A pending anchor handoff (ADR-059 D8b) activates once its anchor is final, without a floor check. One whose
     * membership breaks the D11 floor halts the plan, which tells the operator to cancel it first; the voting gate
     * refuses it as well.
     */
    @Test
    void pendingHandoffBreakingTheFloorHalts() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        stopAll();
        Set<String> eight = new TreeSet<>(members);
        for (int fill = 1; fill <= 5; fill++) {
            eight.add(signer(fill).publicKeyHex());
        }
        byte[] handoff = GovernedMembership.encodeHandoff(
                new org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff(1, eight, 5, 1));
        for (int member : List.of(A, B, C)) {
            withClosedStore(member, store -> store.metaPutBytesSync(GovernedMembership.META_HANDOFF, handoff));
        }
        assertPendingHandoffHalts();
    }

    /**
     * Every store on T is checked for a floor-breaking pending handoff, not only one: with two of three stores holding
     * one and the third none, the plan still halts, whichever report it reads last.
     */
    @Test
    void pendingHandoffOnSomeStoresOnlyStillHalts() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        stopAll();
        Set<String> eight = new TreeSet<>(members);
        for (int fill = 1; fill <= 5; fill++) {
            eight.add(signer(fill).publicKeyHex());
        }
        byte[] handoff = GovernedMembership.encodeHandoff(
                new org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff(1, eight, 5, 1));
        // Reports are read in member-key order; the store without the handoff is the last one read.
        List<Integer> order = new ArrayList<>(List.of(A, B, C));
        order.sort(java.util.Comparator.comparing(this::key));
        for (int member : order.subList(0, 2)) {
            withClosedStore(member, store -> store.metaPutBytesSync(GovernedMembership.META_HANDOFF, handoff));
        }
        AppChainCutover.ChainFacts tight = new AppChainCutover.ChainFacts(CHAIN, members, 2, 64 * 1024, 8 * 1024);
        JsonNode plan = AppChainCutover.plan(tight, reports(), storeDir(A), BUILD);
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("anchor handoff committed at height 1");
    }

    private void assertPendingHandoffHalts() throws Exception {
        AppChainCutover.ChainFacts tight = new AppChainCutover.ChainFacts(CHAIN, members, 2, 64 * 1024, 8 * 1024);
        assertThat(AppChainEngine.reserveFloorViolation(tight.proposalMaxBytes(), tight.maxMessageBytes(), 3))
                .isNull();

        JsonNode plan = AppChainCutover.plan(tight, reports(), storeDir(A), BUILD);

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET")
                .contains("anchor handoff committed at height 1").contains("handoff cancel");

        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(signers.get(A)))))
                .memberKeysHex(members).proposerKeyHex(key(A)).threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .blockMaxBytes(64 * 1024).maxMessageBytes(8 * 1024).build();
        GovernedMembership governance = new GovernedMembership(new MemberGroup(members, 2), key(A), 600, 0, true,
                org.mockito.Mockito.mock(org.slf4j.Logger.class));
        withClosedStore(A, governance::restore);
        assertThat(AppChainEngine.pendingHandoffFloorViolation(config, governance)).as("the voting gate's check")
                .contains("anchor handoff committed at height 1");
    }

    // ------------------------------------------------------------------
    // T6(f) unequal tips
    // ------------------------------------------------------------------

    /**
     * T6(f). C is one block behind. It starts with voting off, signs nothing at heights up to T, catches up by
     * certified blocks keeping its own round records, then votes at T + 1 and the group finalizes past T.
     */
    @Test
    void memberOneBlockBehindCatchesUpWithVotingOffThenVotes() throws Exception {
        memberBehindCatchesUpWithVotingOffThenVotes(1);
    }

    /** T6(f). The same, many blocks behind. */
    @Test
    void memberManyBlocksBehindCatchesUpWithVotingOffThenVotes() throws Exception {
        memberBehindCatchesUpWithVotingOffThenVotes(4);
    }

    /** T6(f). A (b) member whose missing heights every (a) store has pruned needs a snapshot resync. */
    @Test
    void laggardWhoseMissingBodiesArePrunedNeedsASnapshotResync() throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        catchUpToOne(B);
        pools[A].add(message(signers.get(A), "two", 2));
        awaitProposal(A);
        finalizeLeaderProposalWith(A, B);
        stopAll();
        // C is at height 1; the (a) stores A and B pruned the bodies through height 2.
        for (int member : List.of(A, B)) {
            withClosedStore(member, store -> store.metaPutLong("prune_body_cursor", 2));
        }

        JsonNode plan = planAll(storeDir(A));

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("classes").path(key(C)).asText()).isEqualTo("b-needs-snapshot-resync");
    }

    /** T6(f). A member on a conflicting certified tip is case (c): the check writes no marker. */
    @Test
    void strandedMemberOnAConflictingCertifiedTipHalts() throws Exception {
        startGroup();
        AppBlock legacy = legacyRebuiltValue();
        byte[] h1 = AppBlockCodec.serialize(legacy.withCert(FinalityCert.of(1, 1, List.of(
                commitSignature(B, legacy, 1), commitSignature(C, legacy, 1)))));
        pools[A].add(message(signers.get(A), "elsewhere", 1));
        AppBlock other = awaitProposal(A);
        AppBlock certified = other.withCert(FinalityCert.of(0, 0, List.of(
                commitSignature(A, other, 0), commitSignature(B, other, 0))));
        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(certified)));
        engines[A].onCertifiedBlocks(List.of(h1));
        engines[B].onCertifiedBlocks(List.of(h1));
        await("all at height 1", () -> engines[A].tipHeight() == 1 && engines[B].tipHeight() == 1
                && engines[C].tipHeight() == 1);
        stopAll();

        JsonNode plan = planAll(storeDir(A));

        assertThat(plan.path("status").asText()).isEqualTo("HALTED");
        assertThat(plan.path("halts").toString()).contains("conflicting certified tips at height 1 (case c)");
        assertThat(CutoverMarker.read(storeDir(C))).isNull();
    }

    // ------------------------------------------------------------------

    private void memberBehindCatchesUpWithVotingOffThenVotes(int behind) throws Exception {
        startGroup();
        finalizeHeightOneWithAAndC();
        // C stays at height 1 while A and B go `behind` blocks further.
        catchUpToOne(B);
        for (long height = 2; height <= 1 + behind; height++) {
            pools[A].add(message(signers.get(A), "h" + height, height));
            awaitProposal(A);
            finalizeLeaderProposalWith(A, B);
        }
        long target = 1 + behind;
        // C's own round record at its open height, which the cutover keeps.
        timeOutToward(C, 1);
        String ownTimeout = "consensus_timeout_2_1_" + key(C);
        assertThat(ledgers.get(C).metaBytes(ownTimeout)).isNotNull();
        stopAll();

        JsonNode plan = planAll(storeDir(A));
        assertThat(plan.path("status").asText()).as(plan.path("halts").toString()).isEqualTo("READY");
        assertThat(plan.path("targetHeight").asLong()).isEqualTo(target);
        assertThat(plan.path("classes").path(key(C)).asText()).isEqualTo("b");
        assertThat(plan.path("classes").path(key(A)).asText()).isEqualTo("a");
        assertThat(plan.path("pruningFloor").asLong()).as("the lowest laggard tip").isEqualTo(1);
        markAllAndRestart(plan);
        assertThat(CutoverMarker.read(storeDir(C)).pruningFloor).isEqualTo(1);
        assertThat(ledgers.get(C).metaBytes(ownTimeout)).as("the cutover keeps C's own consensus records")
                .isNotNull();

        // Below T, C sends nothing: no timeout, vote, proposal or NewView, whatever it is asked.
        int fromC = outbox.get(C).size();
        for (int tick = 0; tick < 5; tick++) {
            engines[C].proposeTick();
            Thread.sleep(ROUND_TIMEOUT_MS / 2);
        }
        pools[A].add(message(signers.get(A), "above", target + 1));
        awaitProposal(A);
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        Thread.sleep(200);
        assertThat(topicsSince(C, fromC)).as("C signs nothing at heights up to T").isEmpty();

        // Certified catch-up from an (a) member; C's own records stay.
        List<byte[]> missing = new ArrayList<>();
        for (long height = 2; height <= target; height++) {
            missing.add(AppBlockCodec.serialize(ledgers.get(A).block(height).orElseThrow()));
        }
        engines[C].onCertifiedBlocks(missing);
        await("C reaches T", () -> engines[C].tipHeight() == target);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(ledgers.get(A).tipHash());
        // C's records stay while their height may still be read (the open height and the two newest committed ones);
        // once height 2 is older than that, the commit that passes it removes them (#137, ConsensusRecordKeys).
        boolean retained = 2 > target - ConsensusRecordKeys.RETAINED_HEIGHTS;
        assertThat(ledgers.get(C).metaBytes(ownTimeout) != null).as("C keeps its own records while retained")
                .isEqualTo(retained);

        // At T, C votes at T + 1 and the group finalizes past T.
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        finalizeLeaderProposalWith(A, C);
        assertThat(engines[C].tipHeight()).isEqualTo(target + 1);
    }

    /**
     * Play the old build's recovery at height 1 on stopped stores: B and C prepared the recorded rebuilt block H1 in
     * view 1 (a certificate signed by both), hold its bytes and are left in view 1 with its NewView. With
     * {@code commitVotes}, B also signed a view-1 commit for H1.
     */
    private AppBlock oldBuildLeavesTheRebuiltValuePrepared(boolean commitVotes) throws Exception {
        startGroup();
        AppBlock legacy = legacyRebuiltValue();
        stopAll();
        return writeRebuiltValueRecords(legacy, commitVotes);
    }

    /**
     * The old build's rebuilt value: a view-1 block at height 1 admitted by B's and C's NewView, with the recorded
     * block's messages and header fields. It is rebuilt and re-rooted on this build: the recorded block's state root
     * holds the consensus profile marker of a build before ADR-073 (D9), so it cannot run on this build (§9). Needs
     * the group running (A executes it for its state root).
     */
    private AppBlock legacyRebuiltValue() throws Exception {
        AppBlock recorded = AppBlockCodec.deserializeCanonical(
                HexFormat.of().parseHex(fixture().path("block").asText()), AppChainConfig.MAX_BLOCK_BYTES);
        assertThat(recorded.view()).isEqualTo(1);
        byte[] context = recorded.consensusContextDigest();
        byte[] newView = CertifiedConsensusCodec.encodeNewView(new CertifiedConsensusCodec.NewViewCertificate(1, 1,
                context, List.of(signedTimeout(B, 1, context), signedTimeout(C, 1, context))));
        AppBlock unrooted = new AppBlock(recorded.version(), recorded.chainId(), 1, context, 1, recorded.prevHash(),
                recorded.l1Slot(), recorded.l1BlockHash(), recorded.timestamp(), recorded.messagesRoot(),
                new byte[32], recorded.messages(), signers.get(B).publicKey(), newView, FinalityCert.empty());
        return withStateRoot(unrooted, stateRootAt(A, unrooted));
    }

    private AppBlock writeRebuiltValueRecords(AppBlock legacy, boolean commitVotes) throws Exception {
        AppBlock rebuilt = legacy.withCert(FinalityCert.empty());
        assertThat(rebuilt.view()).isEqualTo(1);
        byte[] hash = AppBlockCodec.blockHash(rebuilt);
        byte[] valueHash = AppBlockCodec.valueHash(rebuilt);
        byte[] digest = CertifiedConsensusCodec.signingDigest(CertifiedConsensusCodec.Phase.PREPARE, 1, 1,
                rebuilt.consensusContextDigest(), hash, valueHash);
        CertifiedConsensusCodec.QuorumCertificate qc = new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, 1, 1, rebuilt.consensusContextDigest(), hash, valueHash,
                List.of(new FinalityCert.Signature(signers.get(B).publicKey(), signers.get(B).sign(digest)),
                        new FinalityCert.Signature(signers.get(C).publicKey(), signers.get(C).sign(digest))));
        for (int member : List.of(B, C)) {
            withClosedStore(member, store -> {
                store.metaPutBytesSync("consensus_highest_prepared_1", CertifiedConsensusCodec.encodeQc(qc));
                store.metaPutBytesSync("consensus_prepared_value_1", AppBlockCodec.serialize(rebuilt));
                store.putVoteLock(1, 1, hash);
            });
        }
        if (commitVotes) {
            withClosedStore(B, store -> store.metaPutBytesSync("consensus_commit_vote_1_1", hash));
        }
        for (int member : List.of(A, B, C)) {
            withClosedStore(member, store -> store.metaPutAllSync(
                    Map.of("consensus_current_height", 1L, "consensus_current_view", 1L),
                    Map.of("consensus_current_justification", rebuilt.justification())));
        }
        return rebuilt;
    }

    /**
     * Play the old build at height 1 with an origin value of exactly {@code P} bytes (its fresh limit): A proposed it
     * in view 0, A and B prepared it (a certificate both hold, with its bytes) and both signed a view-0 commit for it.
     */
    private AppBlock oldBuildLeavesAMaximalOriginValuePrepared() throws Exception {
        long blockBytes = 650_000L + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        configCustomizer = builder -> builder.blockMaxBytes(blockBytes);
        startGroup();
        long proposalBytes = blockBytes - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> filling =
                messagesFillingBlock(proposalBytes, 65_000);
        AppBlock unrooted = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, new byte[32], 0,
                AppBlock.GENESIS_PREV_HASH, 0, new byte[0], System.currentTimeMillis(),
                AppBlockCodec.messagesRoot(filling), new byte[32], filling, signers.get(A).publicKey(), new byte[0],
                FinalityCert.empty());
        AppBlock legacy = withStateRoot(unrooted, stateRootAt(A, unrooted));
        assertThat((long) AppBlockCodec.serialize(legacy).length).isEqualTo(proposalBytes);
        assertThat((long) AppBlockCodec.serialize(legacy).length).as("above this build's fresh limit")
                .isGreaterThan(engines[A].freshProposalMaxBytes(1));
        stopAll();
        byte[] hash = AppBlockCodec.blockHash(legacy);
        byte[] valueHash = AppBlockCodec.valueHash(legacy);
        byte[] digest = CertifiedConsensusCodec.signingDigest(CertifiedConsensusCodec.Phase.PREPARE, 1, 0,
                legacy.consensusContextDigest(), hash, valueHash);
        CertifiedConsensusCodec.QuorumCertificate qc = new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, 1, 0, legacy.consensusContextDigest(), hash, valueHash,
                List.of(new FinalityCert.Signature(signers.get(A).publicKey(), signers.get(A).sign(digest)),
                        new FinalityCert.Signature(signers.get(B).publicKey(), signers.get(B).sign(digest))));
        for (int member : List.of(A, B)) {
            withClosedStore(member, store -> {
                store.metaPutBytesSync("consensus_highest_prepared_1", CertifiedConsensusCodec.encodeQc(qc));
                store.metaPutBytesSync("consensus_prepared_value_1", AppBlockCodec.serialize(legacy));
                store.putVoteLock(1, 0, hash);
                store.metaPutBytesSync("consensus_commit_vote_1_0", hash);
            });
        }
        return legacy;
    }

    private record AppMessageEnvelope(int bodyLength) {
    }

    private AppMessageEnvelope lastReproposalEnvelope(int member) {
        List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_REPROPOSE.equals(sent.get(index).getTopic())) {
                return new AppMessageEnvelope(sent.get(index).getBody().length);
            }
        }
        throw new AssertionError("no re-proposal from " + member);
    }

    /** B and C move to view 2, which C leads; C re-proposes H1's exact bytes and both finalize them. */
    private void finalizeTheLegacyValueInViewTwo(AppBlock rebuilt) throws Exception {
        timeOutToward(B, 2);
        timeOutToward(C, 2);
        deliverLast(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("view 2 installs", () -> currentView(B) == 2 && currentView(C) == 2);
        CertifiedConsensusCodec.Repropose reproposal = awaitReproposal(C);
        assertThat(reproposal.blockBytes()).as("the exact bytes the old build prepared")
                .isEqualTo(AppBlockCodec.serialize(rebuilt));
        finalizeLeaderProposalWith(C, B, ConsensusCodec.TOPIC_REPROPOSE);
        assertThat(ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(rebuilt));
        FinalityCert cert = ledgers.get(B).block(1).orElseThrow().cert();
        assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
        assertThat(cert.view()).isEqualTo(2);
    }

    private void catchUpToOne(int member) throws InterruptedException {
        engines[member].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(1).orElseThrow())));
        await("member " + member + " catches up to height 1", () -> engines[member].tipHeight() == 1);
    }

    private AppBlock finalizeHeightOneWithAAndC() throws Exception {
        pools[A].add(message(signers.get(A), "one", 1));
        AppBlock one = awaitProposal(A);
        finalizeLeaderProposalWith(A, C);
        return one;
    }

    private FinalityCert.Signature commitSignature(int member, AppBlock block, long view) {
        return new FinalityCert.Signature(signers.get(member).publicKey(),
                signers.get(member).sign(ConsensusDigests.commit(block, view)));
    }

    private void stopAll() throws Exception {
        for (int member : List.of(A, B, C)) {
            stopAndClose(member);
        }
    }

    private interface StoreEdit {
        void apply(AppLedgerStore store) throws Exception;
    }

    /** Edit a stopped member's store (open, write, close), as the old build would have left it. */
    private void withClosedStore(int member, StoreEdit edit) throws Exception {
        AppLedgerStore store = new AppLedgerStore(storeDir(member).toString(),
                org.mockito.Mockito.mock(org.slf4j.Logger.class), TestStateCommitments.MPF);
        try {
            edit.apply(store);
        } finally {
            store.close();
        }
    }

    private List<JsonNode> reports() {
        List<JsonNode> reports = new ArrayList<>();
        for (int member : List.of(A, B, C)) {
            reports.add(AppChainCutover.report(storeDir(member), CHAIN, key(member), BUILD));
        }
        return reports;
    }

    private JsonNode planAll(java.nio.file.Path reference) throws Exception {
        JsonNode plan = AppChainCutover.plan(facts(), reports(), reference, BUILD);
        // Plans travel between hosts as files.
        java.nio.file.Path file = Files.createTempFile(directory, "plan", ".json");
        Files.delete(file);
        AppChainCutover.writeDocument(file, plan);
        return AppChainCutover.readDocument(file);
    }

    private void markAllAndRestart(JsonNode plan) {
        for (int member : List.of(A, B, C)) {
            CutoverMarker marker = AppChainCutover.mark(storeDir(member), plan, key(member), BUILD);
            assertThat(marker.targetHeight).isEqualTo(plan.path("targetHeight").asLong());
        }
        for (int member : List.of(A, B, C)) {
            reopen(member);
            CutoverMarker marker = CutoverMarker.read(storeDir(member));
            engines[member].setCutover(marker.targetHeight, marker.targetHash, marker.legacyHeight,
                    marker.legacyReproposeMaxBytes);
        }
    }

    private AppChainCutover.ChainFacts facts() {
        return new AppChainCutover.ChainFacts(CHAIN, members, 2, blockMaxBytes, AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES);
    }

    private String key(int member) {
        return signers.get(member).publicKeyHex();
    }

    private static String hex(byte[] bytes) {
        return HexUtil.encodeHexString(bytes);
    }

    private JsonNode fixture() throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/adr068/v3-rebuilt-recovery.json")) {
            return new ObjectMapper().readTree(input);
        }
    }
}
