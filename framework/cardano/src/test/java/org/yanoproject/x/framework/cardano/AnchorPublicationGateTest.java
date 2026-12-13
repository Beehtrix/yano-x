package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Check;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Ready;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Verdict;
import org.yanoproject.x.framework.cardano.PublicationTestStores.Backing;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Point;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.FormatLimitExceededException;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.runtime.appchain.PublishedStateChain;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-059 D8g §7 and design §5: every branch of the publish-before-anchoring gate, over real MPF tries. Jobs run on
 * the calling thread ({@link DirectExecutorService}), so each call shows its outcome at once; the clock is the test's.
 * The last tests use the production executors (one virtual thread per job).
 */
class AnchorPublicationGateTest {
    static final Logger LOG = LoggerFactory.getLogger(AnchorPublicationGateTest.class);
    static final String CHAIN = "gate-chain";
    static final byte[] GENESIS = new byte[32];
    static final List<String> PREFIXES = List.of("ap/claim/", "ap/used/");
    static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));
    static final Point EMPTY = new Point(0, new byte[32]);

    @TempDir
    Path dir;

    final AtomicLong clock = new AtomicLong(1_000_000);
    final List<AutoCloseable> closing = new ArrayList<>();
    final Backing a = new Backing(false);
    final Backing b = new Backing(false);
    final Backing c = new Backing(false);
    PublishedStateChain leaderChain;
    PublishedStateChain memberChain;

    @BeforeEach
    void chains() {
        leaderChain = chain("leader");
        memberChain = chain("member");
        for (int i = 0; i < 6; i++) {
            leaderChain.randomBlock(new Random(40 + i), 30, PREFIXES);
            memberChain.randomBlock(new Random(40 + i), 30, PREFIXES);
        }
    }

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable resource : closing.reversed()) {
            resource.close();
        }
    }

    // ------------------------------------------------------------------ member (option B, D4, G2)

    @Test
    void aMemberSignsOnlyBytesItReadBackFromMinRetrievableStoresAndCachesOnlyVerified() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 4));
        assertThat(a.objects).hasSize(1);
        assertThat(b.objects).hasSize(1);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
        a.down.set(true);
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
    }

    @Test
    void aReadFailureStaysPendingWithBackoffNamesTheUnreadableStoresAndIsNeverCached() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 3));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        Check first = member.check(EMPTY, point(memberChain, 3), pointer);
        assertThat(first.verdict()).isEqualTo(Verdict.PENDING);
        assertThat(first.reason()).contains("1 of 2").contains("unreadable: b");
        b.down.set(false);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.PENDING);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(AnchorPublicationGate.backoff(1)).isEqualTo(30_000);
        assertThat(AnchorPublicationGate.backoff(2)).isEqualTo(60_000);
        assertThat(AnchorPublicationGate.backoff(9)).isEqualTo(300_000);
    }

    /** The standing PENDING reason, naming the unreadable stores, is in the status until the next signature. */
    @Test
    void theStatusShowsTheLatestPendingReasonUntilTheMemberSigns() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 3));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        assertThat(member.statusMap()).doesNotContainKey("lastPendingReason");
        long since = clock.get();
        member.check(EMPTY, point(memberChain, 3), pointer);
        clock.addAndGet(1_000);
        member.check(EMPTY, point(memberChain, 3), pointer);
        assertThat(member.statusMap())
                .containsEntry("lastPendingReason", "read back from 1 of 2 stores (unreadable: b)")
                .containsEntry("lastPendingTargetHeight", 3L)
                .containsEntry("lastPendingSinceMs", since);
        b.down.set(false);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(member.statusMap()).doesNotContainKey("lastPendingReason")
                .doesNotContainKey("lastPendingSinceMs");
    }

    /** P7-6: while the first read-back runs there is no count yet, so the reason says so instead of "0 of 2". */
    @Test
    void whileTheFirstReadBackRunsTheReasonIsReadBackInProgress() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 3));
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.block = release;
        try {
            AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab(),
                    AnchorPublicationGate.STEP_CAP_BYTES, Executors.newVirtualThreadPerTaskExecutor(),
                    Executors.newVirtualThreadPerTaskExecutor(), Executors.newVirtualThreadPerTaskExecutor());
            member.check(EMPTY, point(memberChain, 3), pointer);
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();
            Check running = member.check(EMPTY, point(memberChain, 3), pointer);
            assertThat(running.verdict()).isEqualTo(Verdict.PENDING);
            assertThat(running.reason()).isEqualTo("read-back in progress");
            b.block = null;
            release.countDown();
            awaitTrue(() -> member.check(EMPTY, point(memberChain, 3), pointer).verdict() == Verdict.SIGN);
        } finally {
            release.countDown();
        }
    }

    /** G2: lowering the floor never turns an earlier failed read into a signature; a fresh read decides. */
    @Test
    void anOverrideAfterAFailedReadRequiresAFreshRead() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 3));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).reason()).contains("1 of 2");
        a.down.set(true); // the one store that served it is gone too
        member.setOverride(clock.get() + 3_600_000, "b down");
        Check stale = member.check(EMPTY, point(memberChain, 3), pointer);
        assertThat(stale.verdict()).isEqualTo(Verdict.PENDING);
        assertThat(stale.reason()).contains("0 of 1");
        a.down.set(false);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MAX_MS);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.SIGN);
        // A success at floor 1 does not authorize floor 2 once the override ends.
        member.clearOverride();
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MAX_MS);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.PENDING);
    }

    @Test
    void aPointerNamingOtherBytesIsRefusedEveryTime() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 honest = leader.pointerForRound(publish(leader, 4));
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        PublicationPointerV1 wrongHash = PublicationPointerV1.of(new ObjectDigest(new byte[32], honest.size(),
                new byte[] {1}), EMPTY.root(), false);
        Check refused = member.check(EMPTY, point(memberChain, 4), wrongHash);
        assertThat(refused.verdict()).isEqualTo(Verdict.REFUSED);
        assertThat(refused.reason()).contains("PUBLICATION_MISMATCH");
        assertThat(member.check(EMPTY, point(memberChain, 4), honest).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(member.check(EMPTY, point(memberChain, 4), wrongHash).verdict()).isEqualTo(Verdict.REFUSED);
        PublicationPointerV1 wrongCid = new PublicationPointerV1(honest.contentHash(), honest.size(),
                List.of(new byte[] {1, 2, 3}), List.of(), honest.baseRoot(), Optional.empty(), Optional.empty());
        assertThat(member.check(EMPTY, point(memberChain, 4), wrongCid).verdict()).isEqualTo(Verdict.REFUSED);
        assertThat(member.statusMap()).containsEntry("publicationMismatches", 3L);
    }

    @Test
    void aKuboCidMismatchMakesOnlyThatIpfsTargetUnavailable() throws Exception {
        Backing kubo = new Backing(true);
        kubo.reportedCid = "bafkreiwrongwrongwrongwrongwrongwrongwrongwrongwrongwrongwr";
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b), target("k", kubo)));
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 4));
        assertThat(pointer.cids()).hasSize(1);
        assertThat(leader.statusMap().get("cidMismatch")).isEqualTo(List.of("k"));
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b), target("k", kubo)));
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
    }

    @Test
    void theOverrideLowersTheFloorToOneNeverZeroAndOnlyForMatchingBytes() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 5));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        assertThat(member.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.PENDING);
        assertThatThrownBy(() -> member.setOverride(clock.get() + AnchorPublicationGate.OVERRIDE_MAX_MS + 1, "x"))
                .hasMessageContaining("24 hours");
        assertThatThrownBy(() -> member.setOverride(clock.get() - 1, "x")).hasMessageContaining("24 hours");
        assertThatThrownBy(() -> member.setOverride(clock.get() + 60_000, " ")).hasMessageContaining("reason");
        member.setOverride(clock.get() + 3_600_000, "store b outage, incident 7");
        assertThat(member.effectiveMinRetrievable()).isEqualTo(1);
        assertThat(member.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(member.statusMap()).containsEntry("overriddenSignatures", 1L).containsEntry("overrideActive", true);
        PublicationPointerV1 other = PublicationPointerV1.of(new ObjectDigest(new byte[32], 1, new byte[] {1}),
                EMPTY.root(), false);
        assertThat(member.check(EMPTY, point(memberChain, 5), other).verdict()).isEqualTo(Verdict.REFUSED);
        a.down.set(true);
        AnchorPublicationGate fresh = gate(memberChain, "member-2", settings(2), 0, ab());
        fresh.setOverride(clock.get() + 3_600_000, "both down");
        assertThat(fresh.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.PENDING);
        clock.addAndGet(3_600_001);
        assertThat(member.effectiveMinRetrievable()).isEqualTo(2);
        assertThat(member.clearOverride()).isFalse();
    }

    // ------------------------------------------------------------------ leader (D1, G1, G3)

    /** G1: an expired or cleared override stops the leader signing a target read back from one store. */
    @Test
    void theLeaderRechecksTheFloorBeforeEverySignature() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        leader.setOverride(clock.get() + 3_600_000, "b down");
        b.down.set(true);
        Ready ready = publish(leader, 4);
        assertThat(ready.counted()).isEqualTo(1);
        assertThat(leader.floorHolds(ready)).isTrue();
        leader.clearOverride();
        assertThat(leader.floorHolds(ready)).isFalse();
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
        b.down.set(false);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty()))
                .hasValueSatisfying(again -> assertThat(again.counted()).isEqualTo(2));
    }

    @Test
    void d1TheLeaderKeepsItsPinnedTargetWhileMembersVerifyAndAbandonsItOnlyAfterTwiceTheVerifyTimeout()
            throws Exception {
        AnchorPublicationSettings settings = settings(2);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings, 0, ab());
        publish(leader, 4);
        for (long tip = 5; tip <= 6; tip++) {
            clock.addAndGet(settings.verifyTimeoutMs() / 2);
            assertThat(leader.leaderTarget(EMPTY, 0, tip, true, OptionalLong.empty()))
                    .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(4));
        }
        assertThat(leader.leaderTarget(point(leaderChain, 4), 4, 6, true, OptionalLong.empty()))
                .hasValueSatisfying(ready -> {
                    assertThat(ready.base().height()).isEqualTo(4);
                    assertThat(ready.target().height()).isEqualTo(6);
                });
        AnchorPublicationGate other = gate(leaderChain, "leader-2", settings, 0, ab());
        assertThat(other.leaderTarget(EMPTY, 0, 3, true, OptionalLong.empty())).isPresent();
        clock.addAndGet(2 * settings.verifyTimeoutMs() + 1);
        assertThat(other.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()))
                .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(6));
    }

    @Test
    void g1TheLeaderCatchesUpInStepsUnderTheCapAndTheHintComesFirst() throws Exception {
        long whole = changeSetBytes(leaderChain, EMPTY, point(leaderChain, 6));
        long cap = whole / 3;
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab(), cap);
        Point base = EMPTY;
        int steps = 0;
        while (base.height() < 6) {
            Ready ready = leader.leaderTarget(base, base.height(), 6, true, OptionalLong.empty()).orElseThrow();
            assertThat(ready.export().digest().size()).isLessThanOrEqualTo(Math.max(cap,
                    changeSetBytes(leaderChain, base, point(leaderChain, base.height() + 1))));
            assertThat(ready.target().height()).isGreaterThan(base.height());
            base = ready.target();
            steps++;
        }
        assertThat(steps).isGreaterThan(1);
        AnchorPublicationGate hinted = gate(leaderChain, "hinted", settings(2), 0, ab());
        assertThat(hinted.leaderTarget(point(leaderChain, 2), 2, 6, true, OptionalLong.of(3)))
                .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(3));
    }

    /** G3: a measurement past the 4 GiB format limit shrinks the step; a base rollback re-measures. */
    @Test
    void anOversizedBacklogShrinksTheStepAndARolledBackBaseIsRemeasured() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        leader.measureWith((base, target) -> {
            if (target.height() - base.height() > 2) {
                throw new FormatLimitExceededException("change set exceeds the 4 GiB format limit");
            }
            return 1;
        });
        Ready first = leader.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()).orElseThrow();
        assertThat(first.target().height()).isLessThanOrEqualTo(2);
        assertThat(first.catchUp()).isTrue();
        assertThat(leader.statusMap()).containsEntry("publicationFailures", 0L);

        AnchorPublicationGate rebased = gate(leaderChain, "rebased", settings(2), 0, ab());
        Ready pinned = rebased.leaderTarget(point(leaderChain, 1), 1, 6, true, OptionalLong.empty()).orElseThrow();
        assertThat(pinned.target().height()).isEqualTo(6);
        rebased.measureWith((base, target) -> {
            if (target.height() - base.height() > 1) {
                throw new FormatLimitExceededException("change set exceeds the 4 GiB format limit");
            }
            return 1;
        });
        // The base advance rolled back to height 0: the pinned target is measured again from the restored base.
        Ready again = rebased.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()).orElseThrow();
        assertThat(again.base().height()).isZero();
        assertThat(again.target().height()).isEqualTo(1);
    }

    @Test
    void aPublicationOutageLeavesNoTargetReadyAndRetriesWithBackoff() throws Exception {
        a.down.set(true);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
        assertThat(leader.statusMap()).containsEntry("targetState", "FAILED").containsEntry("publicationFailures",
                1L);
        a.down.set(false);
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isPresent();
    }

    /** G16: publication reads first and writes only to targets that lack the object. */
    @Test
    void publicationWritesOnlyToTargetsThatLackTheObject() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        publish(leader, 4);
        assertThat(a.puts.get() + b.puts.get()).isEqualTo(2);
        b.objects.clear();
        AnchorPublicationGate again = gate(leaderChain, "again", settings(2), 0, ab());
        publish(again, 4);
        assertThat(a.puts.get()).isEqualTo(1);
        assertThat(b.puts.get()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ checkpoints and attestation (G8, G14, P4-1)

    @Test
    void g8FieldSevenOnlyInTheFirstTwoRoundsOfAtMostThreeTargetsAndNeverOnACatchUpStep() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Point two = readyCheckpoint(leader, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 first = leader.pointerForRound(next);
        assertThat(first.attestation()).isPresent();
        leader.roundBound(3, "aa".repeat(32), first, null);
        assertThat(leader.pointerForRound(next).attestation()).isPresent();
        PublicationPointerV1 third = leader.pointerForRound(next);
        assertThat(third.attestation()).isEmpty();
        // P4-1: the round without field 7 replaces the binding; its confirmation attests nothing.
        leader.roundBound(3, "cc".repeat(32), third, null);
        leader.anchored(3, 3, point(leaderChain, 3).root(), "cc".repeat(32), 300);
        assertThat(leader.worker().statusMap()).doesNotContainKey("attestedCheckpointHeight");
        // Two more targets may try; the fourth gives up (the next checkpoint supersedes it).
        for (long height = 4; height <= 6; height++) {
            Ready later = new Ready(two, point(leaderChain, height), next.export(), false, 2);
            boolean attached = leader.pointerForRound(later).attestation().isPresent();
            assertThat(attached).as("target " + height).isEqualTo(height < 6);
        }
        AnchorPublicationGate fresh = gate(leaderChain, "fresh", settings(2), 2, ab());
        readyCheckpoint(fresh, 2);
        Ready catchUp = new Ready(two, point(leaderChain, 3), next.export(), true, 2);
        assertThat(fresh.pointerForRound(catchUp).attestation()).isEmpty();
    }

    /** P4-1: only the exact transaction that carried field 7 attests, when it confirms. */
    @Test
    void anAttestationIsBoundToTheTransactionThatCarriedIt() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Point two = readyCheckpoint(leader, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        leader.roundBound(3, "aa".repeat(32), attested, null);
        // Another transaction at that height confirms (a rebuilt round): no attestation.
        leader.anchored(3, 3, point(leaderChain, 3).root(), "bb".repeat(32), 300);
        assertThat(leader.worker().statusMap()).doesNotContainKey("attestedCheckpointHeight");
        AnchorPublicationGate other = gate(leaderChain, "other", settings(2), 2, ab());
        readyCheckpoint(other, 2);
        PublicationPointerV1 bound = other.pointerForRound(next);
        other.roundBound(3, "aa".repeat(32), bound, null);
        other.anchored(3, 3, point(leaderChain, 3).root(), "aa".repeat(32), 300);
        assertThat(other.worker().statusMap()).containsEntry("attestedCheckpointHeight", 2L);
    }

    /** G14: rounds count by spend, so a checkpoint ready only at round 3 waits for the next target. */
    @Test
    void attestationRoundsCountEveryRoundOnTheTarget() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Ready toTwo = publish(leader, 2);
        Point two = toTwo.target();
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        assertThat(leader.pointerForRound(next).attestation()).isEmpty(); // round 1: not ready yet
        assertThat(leader.pointerForRound(next).attestation()).isEmpty(); // round 2
        leader.anchored(1, 2, two.root(), "21".repeat(32), 200);
        leader.tick(2); // now ready
        assertThat(leader.worker().newestReadyCheckpoint()).isPresent();
        assertThat(leader.pointerForRound(next).attestation()).as("round 3").isEmpty();
        Ready later = new Ready(two, point(leaderChain, 4), next.export(), false, 2);
        assertThat(leader.pointerForRound(later).attestation()).isPresent();
    }

    @Test
    void aMemberSignsAnAttestationOfItsOwnExportRefusesAnotherAndHasNoExportForAnUnknownCheckpoint()
            throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Point two = readyCheckpoint(leader, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        assertThat(attested.attestation()).isPresent();
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 2, ab());
        assertThat(member.check(two, point(memberChain, 3), attested).verdict()).isEqualTo(Verdict.NO_EXPORT);
        member.advanceVerified(0, point(memberChain, 2));
        assertThat(member.check(two, point(memberChain, 3), attested).verdict()).isEqualTo(Verdict.SIGN);
        PublicationPointerV1.Attestation forged = new PublicationPointerV1.Attestation(two.root(), new byte[32], 9,
                new byte[] {1});
        PublicationPointerV1 bad = PublicationPointerV1.of(next.export().digest(), two.root(), false)
                .withAttestation(forged);
        assertThat(member.check(two, point(memberChain, 3), bad).verdict()).isEqualTo(Verdict.REFUSED);
        member.roundBound(3, "dd".repeat(32), attested, null);
        member.anchored(3, 3, point(memberChain, 3).root(), "dd".repeat(32), 300);
        assertThat(member.worker().statusMap()).containsEntry("attestedCheckpointHeight", 2L);
    }

    @Test
    void g8AnUnattestableCheckpointDelaysAnchoringByAtMostTheBoundedRounds() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Point two = readyCheckpoint(leader, 2);
        int roundsWithFieldSeven = 0;
        int rounds = 0;
        for (long target = 3; target <= 6; target++) {
            Ready ready = new Ready(two, point(leaderChain, target), leader.worker().exportChangeSet(two,
                    point(leaderChain, target)), false, 2);
            while (true) {
                rounds++;
                if (leader.pointerForRound(ready).attestation().isPresent()) {
                    roundsWithFieldSeven++;
                    continue; // NO_EXPORT everywhere: a failed round
                }
                break;
            }
        }
        assertThat(roundsWithFieldSeven).isEqualTo(AnchorPublicationGate.ATTESTATION_ROUNDS_PER_TARGET
                * AnchorPublicationGate.ATTESTATION_MAX_TARGETS);
        assertThat(rounds - 4).isEqualTo(roundsWithFieldSeven);
    }

    /** G6: an abandoned target's unconfirmed checkpoint lease is dropped once a later advance confirms. */
    @Test
    void anAbandonedTargetsCheckpointIsNeverExported() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        publish(leader, 2); // leases the checkpoint at 2, never confirmed
        assertThat(leader.worker().checkpoint(point(leaderChain, 2).root())).isPresent();
        leader.anchored(1, 3, point(leaderChain, 3).root(), "33".repeat(32), 300);
        leader.tick(3);
        assertThat(leader.worker().checkpoint(point(leaderChain, 2).root())).isEmpty();
        assertThat(leader.worker().newestReadyCheckpoint()).isEmpty();
    }

    // ------------------------------------------------------------------ backfill (G6, G7, G8, G13, G16, P4-3, R16)

    @Test
    void backfillRepublishesEveryRecordedChangeSetAndClearsTheReducedGuarantee() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b), PublicationTestStores.target("c", c, true)));
        c.down.set(true);
        Ready ready = publish(leader, 4);
        assertThat(c.objects).isEmpty();
        leader.worker().backfill();
        assertThat(leader.status().independentStoreLagging()).isTrue();
        assertThat(leader.status().backfillPending()).isFalse();
        c.down.set(false);
        leader.worker().backfill();
        assertThat(c.objects).containsKey(ready.export().key());
        assertThat(leader.status().independentStoreLagging()).isFalse();
    }

    @Test
    void backfillAfterAnOverrideRestoresMinRetrievable() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        leader.setOverride(clock.get() + 3_600_000, "b down");
        b.down.set(true);
        Ready ready = publish(leader, 3);
        leader.worker().backfill();
        assertThat(leader.status().backfillPending()).isTrue();
        assertThat(leader.status().overrideUntilMs()).isPresent();
        b.down.set(false);
        leader.clearOverride();
        leader.worker().backfill();
        assertThat(b.objects).containsKey(ready.export().key());
        assertThat(leader.status().backfillPending()).isFalse();
    }

    /** G16: an object read back correctly is not read again until a failure or requestBackfill. */
    @Test
    void backfillReadsOnlyOutstandingWork() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, ab());
        publish(leader, 4);
        leader.worker().backfill();
        int reads = a.reads.get() + b.reads.get();
        leader.worker().backfill();
        assertThat(a.reads.get() + b.reads.get()).isEqualTo(reads);
        leader.worker().requestBackfill();
        leader.worker().backfill();
        assertThat(a.reads.get() + b.reads.get()).isEqualTo(reads + 2);
    }

    /** G7: an anchored advance this node never signed or saw is an obligation, from L1. */
    @Test
    void backfillCoversAnchoredAdvancesThisNodeNeverSaw() throws Exception {
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        member.anchored(1, 4, point(memberChain, 4).root(), "44".repeat(32), 100);
        String key = PublicationKeys.changeSet(identity(memberChain), EMPTY.root(), point(memberChain, 4).root());
        assertThat(member.worker().obligationKeys()).contains(key);
        a.down.set(true);
        b.down.set(true);
        member.worker().backfill();
        assertThat(member.status().backfillPending()).as("a missing anchored change set is never healthy").isTrue();
        a.down.set(false);
        b.down.set(false);
        member.worker().requestBackfill();
        member.worker().backfill();
        assertThat(a.objects).containsKey(key);
        assertThat(b.objects).containsKey(key);
        assertThat(member.status().backfillPending()).isFalse();
    }

    /** G8: after a restart the local spool comes first; a corrupt spool is replaced only by verified bytes. */
    @Test
    void aRestartedWorkerBackfillsFromItsSpoolAndReplacesACorruptCopyOnlyWithVerifiedBytes() throws Exception {
        AnchorPublicationGate first = gate(leaderChain, "leader", settings(2), 0, ab());
        Ready ready = publish(first, 4);
        first.close();
        closing.remove(first);
        leaderChain.block(List.of("p:ap/claim/x=1"));
        leaderChain.pruneBefore(leaderChain.height()); // height 4 is no longer retained: no re-export
        a.objects.clear();
        b.objects.clear();
        AnchorPublicationGate restarted = gate(leaderChain, "leader", settings(2), 0, ab());
        restarted.worker().backfill();
        assertThat(a.objects).containsKey(ready.export().key());
        assertThat(b.objects).containsKey(ready.export().key());

        Path spooled = dir.resolve("spool-leader").resolve(ready.export().key().replace('/', '_'));
        Files.write(spooled, new byte[] {1, 2, 3});
        a.objects.clear();
        restarted.worker().requestBackfill();
        restarted.worker().backfill();
        assertThat(a.objects).containsKey(ready.export().key());
        assertThat(ObjectDigest.of(Files.readAllBytes(spooled)).sameBytes(ready.export().digest())).isTrue();
    }

    /** G13: an IPFS mirror recovers only with the expected CID pinned; mirror=false followers never write. */
    @Test
    void anIpfsMirrorRecoversOnlyWithTheExpectedPinAndANonMirrorNeverWrites() throws Exception {
        Backing kubo = new Backing(true);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b), PublicationTestStores.target("k", kubo, true)));
        publish(leader, 4);
        kubo.pinnedCid = "bafkreilostlostlostlostlostlostlostlostlostlostlostlostlo";
        leader.worker().requestBackfill();
        leader.worker().backfill();
        assertThat(leader.status().independentStoreLagging()).isTrue();
        kubo.pinnedCid = null;
        leader.worker().requestBackfill();
        leader.worker().backfill();
        assertThat(leader.status().independentStoreLagging()).isFalse();

        AnchorPublicationGate follower = gate(memberChain, "follower", settings(2), 0, ab());
        follower.worker().role(false, false);
        follower.anchored(1, 5, point(memberChain, 5).root(), "55".repeat(32), 100);
        int puts = a.puts.get() + b.puts.get();
        follower.worker().backfill();
        assertThat(a.puts.get() + b.puts.get()).isEqualTo(puts);
    }

    /** G6: the cutoff moves only for a stable, retrievable attested checkpoint, and returns on a rollback. */
    @Test
    void theBackfillCutoffFollowsCanonicalStableRetrievableAttestations() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        Point two = readyCheckpoint(leader, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        leader.roundBound(3, "ab".repeat(32), attested, null);
        leader.anchored(3, 3, point(leaderChain, 3).root(), "ab".repeat(32), 300);
        String firstKey = PublicationKeys.changeSet(identity(leaderChain), EMPTY.root(), two.root());
        leader.tick(2);
        leader.worker().backfill();
        assertThat(leader.worker().backfillCutoff()).as("the attesting advance is not L1-stable yet").isZero();
        leader.tick(3);
        leader.worker().backfill();
        assertThat(leader.worker().backfillCutoff()).isEqualTo(2);
        assertThat(leader.worker().obligationKeys()).doesNotContain(firstKey);
        assertThat(dir.resolve("spool-leader").resolve(firstKey.replace('/', '_'))).doesNotExist();
        leader.onL1Rollback(250);
        assertThat(leader.worker().backfillCutoff()).isZero();
        assertThat(leader.worker().statusMap()).doesNotContainKey("attestedCheckpointHeight");
        assertThat(Files.readString(dir.resolve("spool-leader").resolve("attested.idx"))).isBlank();
    }

    /** P4-3: unrecorded member exports, checkpoint parts and stray files leave the spool. */
    @Test
    void theSpoolIsCleaned() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, ab());
        readyCheckpoint(leader, 2);
        try (Stream<Path> files = Files.list(dir.resolve("spool-leader"))) {
            assertThat(files.map(path -> path.getFileName().toString())).noneMatch(name -> name.contains("-part-"))
                    .anyMatch(name -> name.endsWith("-manifest"));
        }
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, ab());
        PublicationPointerV1 wrong = PublicationPointerV1.of(new ObjectDigest(new byte[32], 1, new byte[] {1}),
                EMPTY.root(), false);
        assertThat(member.check(EMPTY, point(memberChain, 4), wrong).verdict()).isEqualTo(Verdict.REFUSED);
        Path memberSpool = dir.resolve("spool-member");
        String key = PublicationKeys.changeSet(identity(memberChain), EMPTY.root(), point(memberChain, 4).root());
        assertThat(memberSpool.resolve(key.replace('/', '_'))).exists();
        member.anchored(5, 5, point(memberChain, 5).root(), "55".repeat(32), 100);
        assertThat(memberSpool.resolve(key.replace('/', '_'))).doesNotExist();
        Files.writeString(memberSpool.resolve("stray.part"), "x");
        member.close();
        closing.remove(member);
        gate(memberChain, "member", settings(2), 0, ab());
        assertThat(memberSpool.resolve("stray.part")).doesNotExist();
    }

    // ------------------------------------------------------------------ production executors (G4, G9, G18)

    /** G4: a hung store call is cancelled at publish-timeout-ms; the target fails with backoff. */
    @Test
    void aHungStoreIsCancelledAtThePublishTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.block = release;
        try {
            AnchorPublicationGate leader = productionGate(leaderChain, "hung", timeouts(500));
            assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            awaitState(leader, "FAILED");
            awaitTrue(() -> a.interrupts.get() > 0);
        } finally {
            release.countDown();
        }
    }

    /**
     * Found on the published devnet drill: once min-retrievable fast stores counted, the leader cancelled the slower
     * third store's write (a Kubo add) in flight, so that store logged a failed write and showed down on every
     * advance, and got its copy only from backfill. The quorum ends the wait, not the other writes.
     */
    @Test
    void reachingTheQuorumDoesNotCancelASlowerStoresWrite() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        c.entered = new CountDownLatch(1);
        c.block = release;
        try {
            AnchorPublicationGate leader = gate(leaderChain, "slow-third", timeouts(600_000), 0,
                    List.of(target("a", a), target("b", b), target("c", c)), AnchorPublicationGate.STEP_CAP_BYTES,
                    Executors.newVirtualThreadPerTaskExecutor(), Executors.newVirtualThreadPerTaskExecutor(),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
            awaitState(leader, "READY");
            assertThat(c.entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(c.interrupts.get()).as("the slow write is left to finish").isZero();
            release.countDown();
            awaitTrue(() -> c.objects.size() == 1);
            awaitTrue(() -> Map.of("a", true, "b", true, "c", true).equals(leader.statusMap().get("storeUp")));
        } finally {
            release.countDown();
        }
    }

    /** G4/G18: an abandoned job stuck in uninterruptible I/O never blocks the next one. */
    @Test
    void anAbandonedStuckJobNeverBlocksTheNextOne() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AnchorPublicationSettings slow = timeouts(60_000);
        for (Backing backing : List.of(a, b)) {
            backing.entered = new CountDownLatch(1);
            backing.uninterruptible = true;
            backing.block = release;
        }
        try {
            AnchorPublicationGate leader = productionGate(leaderChain, "stuck", slow);
            assertThat(leader.leaderTarget(EMPTY, 0, 3, true, OptionalLong.empty())).isEmpty();
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            a.block = null;
            b.block = null;
            clock.addAndGet(2 * slow.verifyTimeoutMs() + 1);
            awaitTrue(() -> leader.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()).isPresent());
            assertThat(leader.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()).orElseThrow().target()
                    .height()).isEqualTo(6);
            assertThat(release.getCount()).as("the abandoned job is still stuck").isEqualTo(1);
        } finally {
            release.countDown();
        }
    }

    /** G9: closing stops running exports and waits for them, so the ledger never closes under one. */
    @Test
    void closeWaitsForRunningExports() throws Exception {
        for (int i = 0; i < 20; i++) {
            leaderChain.randomBlock(new Random(500 + i), 200, PREFIXES);
        }
        AnchorPublicationGate leader = productionGate(leaderChain, "stopping", timeouts(600_000));
        StatePublicationWorker worker = leader.worker();
        Point tip = point(leaderChain, leaderChain.height());
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> ended = new AtomicReference<>();
        Thread exporter = Thread.ofPlatform().start(() -> {
            try {
                while (true) {
                    started.countDown();
                    worker.changeSetSize(EMPTY, tip);
                }
            } catch (Throwable stop) {
                ended.set(stop);
            }
        });
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        exporter.interrupt(); // what shutdownNow does to a job thread
        leader.close();
        closing.remove(leader);
        assertThat(worker.quiescent()).isTrue();
        exporter.join(10_000);
        assertThat(ended.get()).isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> worker.changeSetSize(EMPTY, tip))
                .isInstanceOf(CancellationException.class);
    }

    /** V-3: under the override the quorum is the effective floor, so one good read is kept despite a hung store. */
    @Test
    void underTheOverrideAHungSecondStoreDoesNotHoldTheTarget() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        b.block = release;
        try {
            AnchorPublicationGate leader = productionGate(leaderChain, "override-hang", timeouts(60_000));
            leader.setOverride(clock.get() + 3_600_000, "b hangs");
            awaitTrue(() -> leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty()).isPresent());
            assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty()).orElseThrow().counted())
                    .isEqualTo(1);
            assertThat(leader.remaining(clock.get(), 60_000)).isEqualTo(55_000);
        } finally {
            release.countDown();
        }
    }

    /** V-1: checkpoint objects wait for every target, so a slow independent store still receives them. */
    @Test
    void checkpointObjectsReachASlowIndependentStore() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        c.block = release;
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                // released below anyway
            }
            release.countDown();
        });
        AnchorPublicationGate leader = gate(leaderChain, "slow-independent", settings(2), 2, List.of(target("a", a),
                target("b", b), PublicationTestStores.target("c", c, true)), AnchorPublicationGate.STEP_CAP_BYTES,
                new DirectExecutorService(), new DirectExecutorService(), Executors.newVirtualThreadPerTaskExecutor());
        Point two = readyCheckpoint(leader, 2);
        assertThat(c.objects).containsKey(PublicationKeys.manifest(identity(leaderChain), two.root()))
                .containsKey(PublicationKeys.part(identity(leaderChain), two.root(), 0));
    }

    /**
     * V-1: the cutoff waits until every independent store serves the checkpoint; meanwhile the obligations and the
     * parts stay, and the guarantee is reduced.
     */
    @Test
    void theCutoffWaitsForEveryIndependentStore() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "independent-cutoff", settings(2), 2, List.of(
                target("a", a), target("b", b), PublicationTestStores.target("c", c, true)));
        c.down.set(true);
        Point two = readyCheckpoint(leader, 2);
        Path spool = dir.resolve("spool-independent-cutoff");
        assertThat(parts(spool)).as("parts kept for the independent store").isNotEmpty();
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        leader.roundBound(3, "ac".repeat(32), attested, two);
        leader.anchored(3, 3, point(leaderChain, 3).root(), "ac".repeat(32), 300);
        leader.tick(3);
        leader.worker().backfill();
        assertThat(leader.worker().backfillCutoff()).isZero();
        assertThat(leader.status().independentStoreLagging()).isTrue();
        String firstKey = PublicationKeys.changeSet(identity(leaderChain), EMPTY.root(), two.root());
        assertThat(leader.worker().obligationKeys()).contains(firstKey);
        c.down.set(false);
        leader.worker().requestBackfill();
        leader.worker().backfill();
        assertThat(c.objects).containsKey(PublicationKeys.part(identity(leaderChain), two.root(), 0));
        assertThat(parts(spool)).as("released once the independent store has them").isEmpty();
        leader.worker().backfill();
        assertThat(leader.worker().backfillCutoff()).isEqualTo(2);
        assertThat(leader.status().independentStoreLagging()).isFalse();
    }

    /** F-1: while an independent store lacks a checkpoint, backfill does not re-read it from healthy stores. */
    @Test
    void aWaitingCheckpointIsNotReReadFromHealthyStores() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "no-reread", settings(2), 2, List.of(target("a", a),
                target("b", b), PublicationTestStores.target("c", c, true)));
        c.down.set(true);
        Point two = readyCheckpoint(leader, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        leader.roundBound(3, "f1".repeat(32), attested, two);
        leader.anchored(3, 3, point(leaderChain, 3).root(), "f1".repeat(32), 300);
        leader.tick(3);
        leader.worker().backfill();
        assertThat(leader.status().independentStoreLagging()).isTrue();
        int reads = a.reads.get() + b.reads.get();
        leader.worker().backfill();
        assertThat(a.reads.get() + b.reads.get()).as("no re-read of the checkpoint or change sets").isEqualTo(reads);
        assertThat(leader.worker().backfillCutoff()).isZero();
        assertThat(leader.status().independentStoreLagging()).isTrue();
    }

    /** V-2: a new object's first (clean) miss never sends every other object back to re-checking. */
    @Test
    void aNewExportDoesNotTriggerAFullReread() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "reread", settings(2), 0, ab());
        Ready first = publish(leader, 3);
        leader.worker().backfill();
        leader.anchored(1, 3, first.target().root(), "a3".repeat(32), 100);
        leader.leaderTarget(first.target(), 3, 5, true, OptionalLong.empty()).orElseThrow();
        int reads = a.reads.get() + b.reads.get();
        leader.worker().backfill();
        assertThat(a.reads.get() + b.reads.get()).isEqualTo(reads);
    }

    static List<String> parts(Path spool) throws Exception {
        try (Stream<Path> files = Files.list(spool)) {
            return files.map(path -> path.getFileName().toString()).filter(name -> name.contains("-part-")).toList();
        }
    }

    AnchorPublicationSettings timeouts(long publishTimeoutMs) {
        return new AnchorPublicationSettings(true, false, true, 2, List.of(), true, publishTimeoutMs, 600_000,
                false, false, OptionalLong.empty());
    }

    AnchorPublicationGate productionGate(PublishedStateChain chain, String name, AnchorPublicationSettings settings)
            throws Exception {
        return gate(chain, name, settings, 0, ab(), AnchorPublicationGate.STEP_CAP_BYTES,
                Executors.newVirtualThreadPerTaskExecutor(), Executors.newVirtualThreadPerTaskExecutor(),
                Executors.newVirtualThreadPerTaskExecutor());
    }

    static void awaitState(AnchorPublicationGate gate, String state) throws InterruptedException {
        awaitTrue(() -> state.equals(gate.statusMap().get("targetState")));
    }

    static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() < deadline).as("condition within 15 s").isTrue();
            Thread.sleep(20);
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Publishes 0 -> {@code height} (a checkpoint root), confirms it on L1 and makes it stable: READY. */
    Point readyCheckpoint(AnchorPublicationGate gate, long height) throws Exception {
        Ready ready = publish(gate, height);
        gate.anchored(1, height, ready.target().root(), "0" + height + "0".repeat(62), 100);
        gate.tick(height);
        assertThat(gate.worker().newestReadyCheckpoint()).isPresent();
        return ready.target();
    }

    Ready publish(AnchorPublicationGate leader, long height) {
        return leader.leaderTarget(EMPTY, 0, height, true, OptionalLong.empty()).orElseThrow();
    }

    List<PublicationStores.Target> ab() {
        return List.of(target("a", a), target("b", b));
    }

    PublishedStateChain chain(String name) {
        PublishedStateChain chain = new PublishedStateChain(CHAIN, dir.resolve(name), GENESIS);
        closing.add(chain);
        return chain;
    }

    static Point point(PublishedStateChain chain, long height) {
        return new Point(height, chain.root(height));
    }

    PublicationStores.Target target(String alias, Backing backing) {
        return PublicationTestStores.target(alias, backing, false);
    }

    AnchorPublicationSettings settings(int minRetrievable) {
        return new AnchorPublicationSettings(true, false, true, minRetrievable, List.of(), true, 600_000, 600_000,
                false, false, OptionalLong.empty());
    }

    static PublicationIdentity identity(PublishedStateChain chain) {
        return new PublicationIdentity(CHAIN, GENESIS, "writer", "mpf-blake2b256-v1",
                chain.store().stateCommitmentIdentity().profile().formatFingerprint());
    }

    AnchorPublicationGate gate(PublishedStateChain chain, String name, AnchorPublicationSettings settings,
                               long checkpointInterval, List<PublicationStores.Target> targets) throws Exception {
        return gate(chain, name, settings, checkpointInterval, targets, AnchorPublicationGate.STEP_CAP_BYTES);
    }

    AnchorPublicationGate gate(PublishedStateChain chain, String name, AnchorPublicationSettings settings,
                               long checkpointInterval, List<PublicationStores.Target> targets, long cap)
            throws Exception {
        return gate(chain, name, settings, checkpointInterval, targets, cap, new DirectExecutorService(),
                new DirectExecutorService(), new DirectExecutorService());
    }

    AnchorPublicationGate gate(PublishedStateChain chain, String name, AnchorPublicationSettings settings,
                               long checkpointInterval, List<PublicationStores.Target> targets, long cap,
                               ExecutorService jobs, ExecutorService background, ExecutorService io)
            throws Exception {
        Path spool = Files.createDirectories(dir.resolve("spool-" + name));
        StatePublicationWorker worker = new StatePublicationWorker(CHAIN, identity(chain), RULES, checkpointInterval,
                chain.store().stateExporter(), new PublicationStores(targets), false, settings.minRetrievable(),
                spool, background, io, clock::get, settings.publishTimeoutMs(), LOG);
        Map<String, Long> longs = new HashMap<>();
        Map<String, byte[]> bytes = new HashMap<>();
        AnchorPublicationGate gate = new AnchorPublicationGate(CHAIN, worker, settings, jobs, clock::get,
                height -> chain.store().block(height).map(block -> block.stateRoot()).orElse(null),
                new AnchorPublicationGate.Meta() {
                    @Override
                    public long getLong(String key, long fallback) {
                        return longs.getOrDefault(key, fallback);
                    }

                    @Override
                    public byte[] getBytes(String key) {
                        return bytes.get(key);
                    }

                    @Override
                    public void put(Map<String, Long> l, Map<String, byte[]> b) {
                        longs.putAll(l);
                        bytes.putAll(b);
                    }
                }, LOG, cap);
        closing.add(gate);
        return gate;
    }

    static long changeSetBytes(PublishedStateChain chain, Point base, Point target) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        chain.store().stateExporter().writeChangeSet(identity(chain), RULES, base.height(), base.root(),
                target.height(), target.root(), out);
        assertThat(ChangeSets.decode(out.toByteArray()).entries()).isNotNull();
        return out.size();
    }
}
