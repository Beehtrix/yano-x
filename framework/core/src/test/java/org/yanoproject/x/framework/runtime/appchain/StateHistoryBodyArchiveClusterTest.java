package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.C;

/**
 * ADR-076 T20: the body archive is node-local. A member that archives and strips its bodies finalizes the same chain,
 * block for block and root for root, as members without the setting, before and after its strip.
 */
@Timeout(120)
class StateHistoryBodyArchiveClusterTest {
    private static final String NAMESPACE = "ab".repeat(32);

    @TempDir
    Path directory;

    private EngineCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
        }
    }

    @Test
    void nodesWithAndWithoutTheSettingFinalizeTogether() throws Exception {
        cluster = new EngineCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        AtomicLong clock = new AtomicLong(1_000_000);
        StateHistorySettings settings = StateHistoryBodyArchiveTest.SETTINGS;
        for (int member : cluster.all()) {
            cluster.openLedger(member);
        }
        AppLedgerStore archiving = cluster.ledgers.get(C);
        archiving.enableStateHistoryForTesting(settings, () -> 100L << 30, clock::get);
        StateHistorySealer sealer = archiving.stateHistorySealer(settings, EngineCluster.CHAIN, clock::get,
                StateHistorySealer.Faults.NONE);
        StateHistoryFolder folder = archiving.stateHistoryFolder(settings, EngineCluster.CHAIN, clock::get,
                () -> Long.MAX_VALUE, StateHistoryFolder.Faults.NONE);
        MemoryHistoryStore store = new MemoryHistoryStore();
        StateHistoryUploader uploader = archiving.stateHistoryUploader(settings, EngineCluster.CHAIN,
                new StateHistoryStores(List.of(new StateHistoryStores.Target("a", "memory", store)), NAMESPACE),
                clock::get, StateHistoryUploader.Faults.NONE);
        for (int member : cluster.all()) {
            cluster.createEngine(member);
        }
        try {
            finalizeHeights(1, 11);
            cluster.sameChain();

            sealer.runOnce();
            uploader.runOnce();
            StateHistoryBodyArchive bodies = sealer.bodies().orElseThrow();
            long tip = archiving.tipHeight();
            bodies.horizon(() -> tip);
            sealer.checkNow();
            long strippable = bodies.strippableThrough(clock.get());
            assertThat(strippable).isGreaterThanOrEqualTo(5);
            assertThat(archiving.pruneBodiesBelow(strippable, 1_000, Long.MAX_VALUE)).isPositive();
            assertThat(archiving.pruneCursor()).isEqualTo(strippable);
            assertThat(cluster.ledgers.get(A).pruneCursor()).isZero();

            long before = cluster.engines[A].tipHeight();
            finalizeHeights(before + 1, before + 3);
            cluster.sameChain();
            assertThat(cluster.block(C, 1).messages()).allMatch(message -> message.getBody().length == 0);
            assertThat(cluster.block(A, 1).messages()).allMatch(message -> message.getBody().length > 0);
        } finally {
            uploader.close();
            folder.close();
            sealer.close();
        }
    }

    private void finalizeHeights(long from, long to) throws InterruptedException {
        for (long height = from; height <= to; height++) {
            cluster.fillNext(3);
            cluster.engines[A].proposeTick();
            cluster.awaitAll("height " + height + " finalizes", height);
        }
    }
}
