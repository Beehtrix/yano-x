package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-076 T4 at size: {@code adr076.accounts} accounts loaded in blocks of 10,000, then payment blocks of
 * {@code adr076.writes} balance writes up to {@code adr076.heights}, segments of 1,000 heights and a snapshot every
 * half of the heights. Times the folds and the rebuild phases of a cold and a warm query at the far end of the
 * snapshot interval and of one just above the snapshot. Run with {@code ./gradlew :framework:core:adr076RebuildBenchmark}.
 */
@Tag("adr076-benchmark")
class StateHistoryRebuildBenchmark {
    private static final int LOAD_BLOCK = 10_000;

    @TempDir
    Path directory;

    @Test
    void rebuildAtSize() throws Exception {
        int accounts = Integer.getInteger("adr076.accounts", 1_000_000);
        int heights = Integer.getInteger("adr076.heights", 10_000);
        int writes = Integer.getInteger("adr076.writes", 40);
        long every = heights / 2;
        StateHistorySettings settings = StateHistorySettings.DEFAULTS.withSealing(1_000, 1L << 30, 900)
                .withSnapshots(every, 2);
        Random random = new Random(76);
        try (StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(directory.resolve("ledger"),
                settings)) {
            long started = System.nanoTime();
            for (int first = 0; first < accounts; first += LOAD_BLOCK) {
                Map<byte[], byte[]> block = new TreeMap<>(Arrays::compareUnsigned);
                for (int account = first; account < Math.min(accounts, first + LOAD_BLOCK); account++) {
                    block.put(account(account), value(random));
                }
                chain.commit(block);
            }
            while (chain.store.tipHeight() < heights) {
                Map<byte[], byte[]> block = new TreeMap<>(Arrays::compareUnsigned);
                for (int write = 0; write < writes; write++) {
                    block.put(account(random.nextInt(accounts)), value(random));
                }
                chain.commit(block);
            }
            long commitMs = millis(started);
            started = System.nanoTime();
            chain.sealer().runOnce();
            long sealMs = millis(started);
            StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, "state-history", chain.clock::get,
                    StateHistoryFolder.Faults.NONE);
            started = System.nanoTime();
            folder.runOnce();
            long firstFoldMs = millis(started);
            started = System.nanoTime();
            folder.runOnce();
            long secondFoldMs = millis(started);
            Path archive = settings.directory(chain.ledgerPath.toString());
            System.out.printf("T4 setup: %,d accounts, %,d heights, %,d writes per payment block, snapshot every %,d;"
                            + " commits %,d ms, seal %,d ms, fold %d from 0 %,d ms, fold %d from %d %,d ms; archive "
                            + "%,d bytes%n", accounts, heights, writes, every, commitMs, sealMs, every, firstFoldMs,
                    2 * every, every, secondFoldMs, size(archive));

            try (StateHistoryRebuilder rebuilder = new StateHistoryRebuilder(StateHistorySource.local(archive),
                    "state-history", java.util.HexFormat.of().formatHex(
                    chain.store.stateCommitmentIdentity().genesisId()),
                    chain.store.stateCommitmentIdentity().profile().id(), StateHistoryRebuilderTest.trust(chain),
                    directory.resolve("work"), 256L * 1024 * 1024, 2,
                    StateHistoryRebuilder.DEFAULT_MAX_HEIGHT_BYTES)) {
                for (long height : new long[]{2 * every - 1, 2 * every - 2, every + 1}) {
                    byte[] key = account(random.nextInt(accounts));
                    started = System.nanoTime();
                    StateHistoryRebuilder.Answer answer = rebuilder.state(height, key);
                    long totalMs = millis(started);
                    assertThat(answer.proofWire()).isEqualTo(chain.trieAt(height).getProofWire(key).orElseThrow());
                    System.out.printf("T4 query at %,d (base %,d): total %,d ms, %s%n", height, answer.baseHeight(),
                            totalMs, answer.timings());
                }
            }
        }
    }

    private static byte[] account(int id) {
        byte[] key = new byte[36];
        key[0] = 'b';
        ByteBuffer.wrap(key, 28, 8).putLong(id);
        return key;
    }

    private static byte[] value(Random random) {
        byte[] value = new byte[100];
        random.nextBytes(value);
        return value;
    }

    private static long millis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static long size(Path directory) throws Exception {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
        }
    }
}
