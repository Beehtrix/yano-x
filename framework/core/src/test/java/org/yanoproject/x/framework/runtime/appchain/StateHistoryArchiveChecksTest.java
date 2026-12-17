package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 D6, H1, H2, H10: the sealer's start checks (T17), coverage from the queue and present segments, a stopped
 * sealer with a bounded queue (T8), and failure isolation from the commit path (T9 in part).
 */
class StateHistoryArchiveChecksTest {
    private static final StateHistorySettings SETTINGS = StateHistorySettings.DEFAULTS.withSealing(5, 1L << 30, 900);

    @TempDir
    Path directory;

    private final List<StateHistoryTestChain> chains = new ArrayList<>();

    @AfterEach
    void close() {
        chains.forEach(StateHistoryTestChain::close);
    }

    @Test
    void anArchiveOfAnotherChainFailsAndNothingIsSealedWhileCaptureContinues() throws Exception {
        StateHistoryTestChain chain = chain("ledger", SETTINGS, "roots");
        chain.commitPayments(10, 3, new Random(1));
        chain.sealer().runOnce();
        chain.store.stopStateHistorySealerForTesting();
        chain.commitPayments(10, 3, new Random(2));

        StateHistorySealer other = chain.sealer("another-chain", StateHistorySealer.Faults.NONE);
        other.runOnce();

        assertThat(other.checkFailure()).contains("belongs to chain state-history");
        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, other);
        // Another chain's segments do not count as this chain's coverage.
        assertThat(status).containsEntry("state", "FAILED").containsEntry("newestSealedHeight", 0L);
        assertThat(other.coverage()).isEmpty();
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{11, 20});
        chain.commitPayments(1, 3, new Random(3));
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{11, 21});
    }

    /** D6: a manifest that could not be read is read again at the next check, not remembered as unreadable. */
    @Test
    void anUnreadableManifestIsReadAgainAtTheNextCheck() throws Exception {
        StateHistoryTestChain chain = chain("ledger", SETTINGS, "roots");
        chain.commitPayments(15, 3, new Random(16));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        Path middle = sealer.segmentDirectories().values().stream()
                .filter(path -> path.getFileName().toString().startsWith("6-10-")).findFirst().orElseThrow();
        Path manifest = middle.resolve(StateHistorySegment.MANIFEST);
        byte[] bytes = Files.readAllBytes(manifest);
        Path saved = directory.resolve("saved").resolve(middle.getFileName());
        StateHistorySealerRecoveryTest.copyTree(middle, saved);
        StateHistorySegment.deleteTree(middle);
        sealer.checkNow();

        StateHistorySealerRecoveryTest.copyTree(saved, middle);
        Files.write(manifest, "{".getBytes());
        sealer.checkNow();
        assertThat(chain.queue.gaps(15)).containsExactly(new long[]{6, 10});

        Files.write(manifest, bytes);
        sealer.checkNow();
        assertThat(chain.queue.gaps(15)).isEmpty();
        assertThat(sealer.coverage()).hasSize(3);
    }

    @Test
    void aNewestSealedHeightAboveTheTipFails() throws Exception {
        Path archive = directory.resolve("archive");
        StateHistorySettings settings = withDir(archive);
        StateHistoryTestChain longer = chain("longer", settings, "roots");
        longer.commitPayments(10, 3, new Random(4));
        longer.sealer().runOnce();
        longer.close();
        chains.remove(longer);

        StateHistoryTestChain shorter = chain("shorter", settings, "roots");
        shorter.commitPayments(7, 3, new Random(4));
        StateHistorySealer sealer = shorter.sealer();
        sealer.runOnce();

        assertThat(sealer.checkFailure()).contains("newest sealed height 10 is above the tip 7");
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(5L, 10L);
        assertThat(shorter.queue.queuedRanges()).containsExactly(new long[]{1, 7});
        assertThat(StateHistorySealerRecoveryTest.status(shorter, sealer)).containsEntry("state", "FAILED");
    }

    @Test
    void aRootMismatchFailsUntilTheArchiveMatchesAgain() throws Exception {
        Path archive = directory.resolve("archive");
        StateHistorySettings settings = withDir(archive);
        StateHistoryTestChain first = chain("first", settings, "roots");
        first.commitPayments(5, 3, new Random(5));
        first.sealer().runOnce();
        first.close();
        chains.remove(first);

        StateHistoryTestChain second = chain("second", settings, "other-roots");
        second.commitPayments(8, 3, new Random(5));
        StateHistorySealer sealer = second.sealer();
        sealer.runOnce();

        assertThat(sealer.checkFailure()).contains("state root at height 5 differs");
        assertThat(second.queue.queuedRanges()).containsExactly(new long[]{1, 8});

        // The operator removes the foreign archive: the check passes and sealing proceeds.
        StateHistorySegment.deleteTree(archive);
        sealer.checkNow();
        sealer.runOnce();
        assertThat(sealer.checkFailure()).isNull();
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::to).containsExactly(5L);
    }

    @Test
    void aDeletedMiddleSegmentIsAGapUntilItIsPresentAgain() throws Exception {
        StateHistoryTestChain chain = chain("ledger", SETTINGS, "roots");
        chain.commitPayments(15, 3, new Random(6));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();
        Path middle = sealer.segmentDirectories().values().stream()
                .filter(path -> path.getFileName().toString().startsWith("6-10-")).findFirst().orElseThrow();
        Path saved = directory.resolve("saved").resolve(middle.getFileName());
        StateHistorySealerRecoveryTest.copyTree(middle, saved);

        StateHistorySegment.deleteTree(middle);
        sealer.checkNow();

        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, sealer);
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("gapCount", 1)
                .containsEntry("gapHeights", 5L).containsEntry("newestSealedHeight", 15L);
        assertThat(chain.queue.gaps(15)).containsExactly(new long[]{6, 10});

        // A segment whose part lost bytes is not present either.
        StateHistorySealerRecoveryTest.copyTree(saved, middle);
        Path part = middle.resolve("changes-0.parquet");
        byte[] bytes = Files.readAllBytes(part);
        Files.write(part, java.util.Arrays.copyOf(bytes, bytes.length - 1));
        sealer.checkNow();
        assertThat(chain.queue.gaps(15)).containsExactly(new long[]{6, 10});

        // An import closes the gap by being present.
        StateHistorySegment.deleteTree(middle);
        StateHistorySealerRecoveryTest.copyTree(saved, middle);
        sealer.checkNow();
        assertThat(chain.queue.gaps(15)).isEmpty();
        assertThat(StateHistorySealerRecoveryTest.status(chain, sealer)).containsEntry("state", "OK");
    }

    @Test
    void aLostArchiveDirectoryIsAGapAndSealingGoesOn() throws Exception {
        StateHistoryTestChain chain = chain("ledger", SETTINGS, "roots");
        chain.commitPayments(10, 3, new Random(7));
        StateHistorySealer sealer = chain.sealer();
        sealer.runOnce();

        StateHistorySegment.deleteTree(SETTINGS.directory(chain.ledgerPath.toString()));
        sealer.checkNow();
        chain.commitPayments(5, 3, new Random(8));
        sealer.runOnce();

        assertThat(chain.queue.gaps(15)).containsExactly(new long[]{1, 10});
        assertThat(sealer.manifests()).extracting(StateHistorySegment.Manifest::from).containsExactly(11L);
        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, sealer);
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("newestSealedHeight", 15L);
    }

    @Test
    void aStoppedSealerFillsTheQueueThenSealingLetsCaptureResume() throws Exception {
        // T8: room for two records of about 4 KB; capture suspends, the node keeps committing, skip notes explain
        // the gap, and once the sealer drains the queue below half its bound capture resumes.
        StateHistorySettings settings = new StateHistorySettings(12_000, 0, 12_000, java.util.Optional.empty())
                .withSealing(5, 1L << 30, 900);
        StateHistoryTestChain chain = chain("ledger", settings, "roots");
        for (int block = 0; block < 30; block++) {
            chain.commitPayments(1, 10, new Random(block));
        }
        assertThat(chain.store.tipHeight()).isEqualTo(30);
        assertThat(chain.queue.suspended()).isTrue();
        long captured = chain.records.size();
        assertThat(captured).isLessThan(30);
        Map<String, Object> suspended = chain.queue.status(30);
        assertThat(suspended).containsEntry("state", "DEGRADED").containsEntry("captureSuspended", true);
        assertThat(StateHistoryQueueTest.gapNotes(suspended))
                .containsExactly(List.of(captured + 1, 30L, "queue-full"));

        StateHistorySealer sealer = chain.sealer();
        chain.clock.addAndGet(900_000);
        chain.queue.sampleFreeSpace();
        sealer.runOnce();
        assertThat(chain.queue.queuedBytes()).isZero();
        chain.commitPayments(1, 10, new Random(31));

        assertThat(chain.queue.suspended()).isFalse();
        assertThat(chain.records).containsKey(31L);
        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, sealer);
        assertThat(status).containsEntry("state", "DEGRADED").containsEntry("captureSuspended", false);
        assertThat(chain.queue.gaps(31)).containsExactly(new long[]{captured + 1, 30});
    }

    @Test
    void aFailingSealerNeverReachesTheCommitPath() throws Exception {
        StateHistoryTestChain chain = chain("ledger", SETTINGS, "roots");
        AtomicLong attempts = new AtomicLong();
        StateHistorySealer sealer = chain.store.stateHistorySealer(SETTINGS, "state-history", chain.clock::get,
                step -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("archive volume unavailable");
                });
        sealer.start("isolation");
        for (int block = 0; block < 40; block++) {
            chain.commitPayments(1, 5, new Random(block));
        }
        long deadline = System.currentTimeMillis() + 20_000;
        while (attempts.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        assertThat(chain.store.tipHeight()).isEqualTo(40);
        assertThat(attempts.get()).isPositive();
        Map<String, Object> status = StateHistorySealerRecoveryTest.status(chain, sealer);
        assertThat(status).containsEntry("state", "FAILED");
        assertThat((String) status.get("failure")).contains("archive volume unavailable");
        assertThat(chain.queue.queuedRanges()).containsExactly(new long[]{1, 40});
        assertThat(chain.queuedHeights()).hasSize(40);
    }

    private StateHistorySettings withDir(Path archive) {
        return new StateHistorySettings(SETTINGS.queueMaxBytes(), SETTINGS.minFreeBytes(), SETTINGS.maxRecordBytes(),
                java.util.Optional.of(archive.toString()), SETTINGS.segmentHeights(), SETTINGS.segmentMaxBytes(),
                SETTINGS.segmentMaxSeconds(), SETTINGS.memoryLimitBytes());
    }

    private StateHistoryTestChain chain(String name, StateHistorySettings settings, String rootSeed) {
        StateHistoryTestChain chain = StateHistoryTestChain.open(directory.resolve(name), settings,
                new AtomicLong(1_000_000), rootSeed);
        chains.add(chain);
        return chain;
    }
}
