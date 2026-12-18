package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-073 cluster scenarios: an {@link EngineCluster} of {@code n} members whose sorted first member A is the fixed
 * proposer F, with a small hand-back interval {@link #K} (a test seam; the protocol constant is 1024) and a round
 * timeout {@link #T}, so hand-back heights and view changes happen within seconds.
 */
abstract class StickyViewClusterSupport {

    /** The hand-back interval of these scenarios. */
    static final long K = 8;
    /** The base round timeout of these scenarios. */
    static final long T = 2_000;
    static final int A = EngineCluster.A;
    static final int B = EngineCluster.B;
    static final int C = EngineCluster.C;
    static final int D = 3;
    static final int E = 4;
    static final int F6 = 5;
    static final int G = 6;

    @TempDir
    Path directory;

    EngineCluster cluster;

    @AfterEach
    void closeCluster() throws Exception {
        if (cluster != null) {
            cluster.close();
        }
    }

    /** The round timeout of this class's clusters; {@link #T} unless a class needs more. */
    long roundTimeoutMs() {
        return T;
    }

    /** A cluster of {@code size} members at {@code threshold}, not yet started. */
    EngineCluster cluster(int size, int threshold) {
        cluster = new EngineCluster(directory, size);
        cluster.threshold = threshold;
        cluster.roundTimeoutMs = roundTimeoutMs();
        cluster.blockIntervalMs = 200;
        cluster.handBackInterval(K);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        return cluster;
    }

    /** Starts the cluster, its ticker and its catch-up. */
    EngineCluster run(EngineCluster cluster) {
        return run(cluster, true);
    }

    /** Starts the cluster and its ticker, and its catch-up if {@code catchUp} (a test can keep a member behind). */
    EngineCluster run(EngineCluster cluster, boolean catchUp) {
        cluster.start();
        cluster.startTicking(50);
        if (catchUp) {
            cluster.startAutoCatchUp();
        }
        return cluster;
    }

    /** The highest tip among the up members. */
    long tip() {
        return Arrays.stream(cluster.upMembers()).mapToLong(member -> cluster.engines[member].tipHeight()).max()
                .orElse(0);
    }

    /** Every up member that is not isolated has committed {@code height}. */
    void awaitTip(long height) throws InterruptedException {
        awaitTip(height, 90_000);
    }

    void awaitTip(long height, long timeoutMs) throws InterruptedException {
        EngineCluster.await("every connected member commits height " + height, timeoutMs,
                () -> Arrays.stream(cluster.upMembers()).filter(member -> !cluster.isolated.contains(member))
                        .allMatch(member -> cluster.engines[member].tipHeight() >= height));
    }

    /** The connected up member with the highest tip (the reference copy of the chain). */
    int reference() {
        return Arrays.stream(cluster.upMembers()).filter(member -> !cluster.isolated.contains(member)).boxed()
                .max(java.util.Comparator.comparingLong(member -> cluster.engines[member].tipHeight())).orElseThrow();
    }

    /**
     * Stops the load (waiting out any top-up in flight), lets the pools drain, then advances one block at a time to the height before the first hand-back
     * height at least {@code minimumAhead} heights above the drained tip; returns that hand-back height.
     */
    long idleJustBeforeAHandBack(long minimumAhead) throws InterruptedException {
        cluster.stopLoad();
        awaitDrained();
        long handBack = nextHandBackAfter(tip() + minimumAhead - 1);
        while (tip() < handBack - 1) {
            long now = tip();
            // One message: with min-interval 0 a larger batch can split across two blocks and overshoot.
            cluster.fillNext(1);
            awaitTip(now + 1);
            awaitDrained();
        }
        assertThat(tip()).isEqualTo(handBack - 1);
        return handBack;
    }

    void awaitDrained() throws InterruptedException {
        EngineCluster.await("the pools drain", 60_000, () -> Arrays.stream(cluster.upMembers())
                .filter(member -> !cluster.isolated.contains(member))
                .allMatch(member -> cluster.pools[member].size() == 0));
        long tip = tip();
        awaitTip(tip);
    }

    AppBlock block(long height) {
        return cluster.block(reference(), height);
    }

    /** The block at {@code height} was proposed by {@code proposer} at view {@code view} (header fields). */
    void assertBlock(long height, int proposer, long view) {
        AppBlock block = block(height);
        assertThat(cluster.memberOf(block.proposer())).as("proposer of height %d", height).isEqualTo(proposer);
        assertThat(block.view()).as("view of height %d", height).isEqualTo(view);
    }

    /** The first height above {@code after} whose block was not proposed by {@code proposer}. */
    long firstHeightNotProposedBy(int proposer, long after, long upTo) {
        for (long height = after + 1; height <= upTo; height++) {
            if (cluster.memberOf(block(height).proposer()) != proposer) {
                return height;
            }
        }
        throw new AssertionError("every height in " + (after + 1) + ".." + upTo + " was proposed by " + proposer);
    }

    /** The first hand-back height above {@code height}. */
    static long nextHandBackAfter(long height) {
        return (height / K + 1) * K;
    }

    /** Every connected up member holds the same block at every height up to {@code height}. */
    void assertSameBlocks(long height) {
        int reference = reference();
        for (int member : cluster.upMembers()) {
            if (cluster.isolated.contains(member)) {
                continue;
            }
            for (long at = 1; at <= height; at++) {
                assertThat(AppBlockCodec.blockHash(cluster.block(member, at))).as("block %d on %d", at, member)
                        .isEqualTo(AppBlockCodec.blockHash(cluster.block(reference, at)));
            }
        }
    }

    /** Takes F (A) down under load and returns the first height proposed by the backup. */
    long failFixedProposer() throws Exception {
        long before = tip();
        cluster.takeDown(A);
        awaitTip(before + 3);
        return firstHeightNotProposedBy(A, before - 1, tip());
    }
}
