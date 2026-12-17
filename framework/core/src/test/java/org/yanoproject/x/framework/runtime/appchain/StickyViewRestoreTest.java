package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 T6: the sticky leader survives restart, catch-up, checkpoint snapshot restore and resync, because every
 * member computes it from the committed tip block's header (I1, I2) and nothing else.
 */
@Timeout(300)
class StickyViewRestoreTest extends StickyViewClusterSupport {

    /** A follower and then s itself restart while F is down: both restore their view state and name the same leader. */
    @Test
    void aRestartedFollowerAndARestartedStickyLeaderKeepTheSameLeader() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        idle();
        cluster.takeDown(C);
        cluster.bringUp(C, B);
        assertThat(cluster.stickyOf(C)).isEqualTo(B);
        assertThat(cluster.leaderOf(C)).isEqualTo(cluster.leaderOf(B));

        cluster.takeDown(B);
        cluster.bringUp(B, C);
        assertThat(cluster.stickyOf(B)).as("s from the restored tip block").isEqualTo(B);
        assertThat(cluster.leaderOf(B)).isEqualTo(cluster.leaderOf(D));
        long tip = tip();
        long next = tip + 1;
        cluster.fillNext(5);
        awaitTip(next);
        assertBlock(next, B, next % K == 0 ? 1 : 0);
    }

    /**
     * A member that lags across the sticky period and a hand-back height catches up through the certified blocks (whose
     * view-1 blocks from B are judged by their certificates, D5) and then votes: with D down as well, the chain only
     * moves with its vote.
     */
    @Test
    void aMemberThatLaggedAcrossTheStickyPeriodCatchesUpAndVotes() throws Exception {
        run(cluster(5, 3));
        cluster.startLoad(40);
        awaitTip(2);
        cluster.takeDown(E);
        long failed = failFixedProposer();
        long handBack = nextHandBackAfter(failed);
        awaitTip(handBack + 2);
        assertBlock(handBack, B, 1);

        cluster.bringUp(E, B);
        assertThat(cluster.engines[E].tipHeight()).isGreaterThanOrEqualTo(handBack + 2);
        assertThat(cluster.stickyOf(E)).isEqualTo(B);
        cluster.takeDown(D);
        long tip = tip();
        awaitTip(tip + 3);
        // Any view: tip + 2 can be a hand-back height, which B wins in view 1.
        assertThat(cluster.preparedHashesInAnyView(E, tip + 2)).as("E votes for the committed block")
                .contains(blockHashHex(tip + 2));
        assertThat(cluster.block(B, tip + 2).view()).as("view of height %d", tip + 2)
                .isEqualTo((tip + 2) % K == 0 ? 1 : 0);
        assertBlock(tip + 3, B, (tip + 3) % K == 0 ? 1 : 0);
    }

    /**
     * A member restored from a checkpoint snapshot of another member's store, with its own records imported from its
     * resync sidecar, computes the same s from the restored tip block, catches up and takes part.
     */
    @Test
    void aSnapshotRestoreAndAResyncSidecarComputeTheSameStickyLeader() throws Exception {
        run(cluster(5, 3));
        cluster.startLoad(40);
        awaitTip(3);
        failFixedProposer();
        cluster.takeDown(D); // D falls behind; it is restored from C's snapshot
        awaitTip(tip() + 2);
        idle();

        // The donor (C) is stopped while its store is snapshotted; D's store is replaced by that snapshot.
        cluster.takeDown(C);
        Path snapshot = directory.resolve("snapshot");
        long snapshotTip = AppChainCutover.snapshot(ledgerDir(C), snapshot, EngineCluster.CHAIN,
                cluster.signers.get(C));
        cluster.bringUp(C, B);
        cluster.takeDown(D);
        String self = cluster.signers.get(D).publicKeyHex();
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(ledgerDir(D), EngineCluster.CHAIN, self, snapshot);
        Files.move(ledgerDir(D), directory.resolve("d-archived"));
        copyTree(snapshot, ledgerDir(D));
        cluster.openLedger(D);
        ResyncSidecar.apply(cluster.ledgers.get(D), snapshotTip, sidecar);
        cluster.createEngine(D);
        assertThat(cluster.engines[D].tipHeight()).isEqualTo(snapshotTip);
        int snapshotProposer = cluster.memberOf(cluster.block(D, snapshotTip).proposer());
        assertThat(cluster.stickyOf(D)).as("s of the restored tip").isEqualTo(snapshotProposer);
        cluster.catchUp(D, B);
        cluster.down.remove(D);
        assertThat(cluster.stickyOf(D)).isEqualTo(cluster.stickyOf(B));

        cluster.takeDown(E); // with F and E down, D's vote is needed
        cluster.startLoad(40);
        long tip = tip();
        awaitTip(tip + 3);
        // Any view, as above.
        assertThat(cluster.preparedHashesInAnyView(D, tip + 2)).as("D votes for the committed block")
                .contains(blockHashHex(tip + 2));
        assertThat(cluster.block(B, tip + 2).view()).as("view of height %d", tip + 2)
                .isEqualTo((tip + 2) % K == 0 ? 1 : 0);
        assertSameBlocks(tip + 3);
    }

    /**
     * I9: the sticky view keeps no state of its own. Across a failure of F, a sticky period and a hand-back height, a
     * member's metadata holds only the families the engine kept before ADR-073: the consensus records of open heights,
     * the installed view, sender sequences, the state commitment identity, the ledger format id (ADR-071) and the tip.
     */
    @Test
    void theStickyViewKeepsNoStateOfItsOwn() throws Exception {
        run(cluster(4, 3));
        cluster.startLoad(40);
        awaitTip(K + 2);
        long failed = failFixedProposer();
        awaitTip(nextHandBackAfter(failed) + 2);
        List<String> known = List.of("consensus_commit_vote_", "consensus_current_", "consensus_highest_prepared_",
                "consensus_locked_value_", "consensus_prepared_value_", "consensus_timeout_", "own_seq_mark",
                "ledger_format", "sender_seq_", "state_commitment_", "state_root", "tip_", "vote_lock_");
        for (int member : new int[]{B, C, D}) {
            assertThat(families(member)).as("metadata families of %d", member)
                    .allMatch(family -> known.stream().anyMatch(family::startsWith));
        }
    }

    private String blockHashHex(long height) {
        return HexUtil.encodeHexString(AppBlockCodec.blockHash(block(height)));
    }

    /** {@code member}'s metadata keys with heights and keys abstracted away. */
    private Set<String> families(int member) {
        Set<String> families = new TreeSet<>();
        for (String key : cluster.ledgers.get(member).metaKeys("")) {
            families.add(key.replaceAll("[0-9a-f]{64}", "<key>").replaceAll("[0-9]+", "#"));
        }
        return families;
    }

    /** Stops the load and waits until every up member's pool is empty: an idle chain never changes view. */
    private void idle() throws InterruptedException {
        cluster.stopLoad();
        await("the pools drain", 60_000, () -> Arrays.stream(cluster.upMembers())
                .allMatch(member -> cluster.pools[member].size() == 0));
        long tip = tip();
        awaitTip(tip);
    }

    private Path ledgerDir(int member) {
        return directory.resolve("ledger-" + member);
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
