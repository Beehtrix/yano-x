package org.yanoproject.x.framework.runtime.appchain;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * A state history archive (ADR-076) written by the real capture, sealer and folder over a ledger whose header roots are
 * the MPF roots of its writes: for the {@code appchain history} tool's tests, which play the trusted node from
 * {@link Archive#roots()}.
 */
public final class StateHistoryArchiveFixture {
    /** The chain id the archive belongs to. */
    public static final String CHAIN_ID = "state-history";

    /**
     * The archive and what a trusted node would serve for it.
     *
     * @param directory the archive directory ({@code segments/}, {@code snapshots/})
     * @param roots     the header state root of every height, by height
     * @param states    the state at every height: UTF-8 key to UTF-8 value
     */
    public record Archive(Path directory, String chainId, String genesisIdHex, String stateProfile, long tipHeight,
                          Map<Long, byte[]> roots, Map<Long, Map<String, String>> states) {
    }

    private StateHistoryArchiveFixture() {
    }

    /**
     * Commits {@code heights} blocks of writes to keys {@code acct/0..acct/19} (puts and some deletes), seals segments
     * of {@code segmentHeights} and folds a snapshot every {@code snapshotEvery} heights, then closes the ledger.
     */
    public static Archive write(Path ledgerPath, int heights, long segmentHeights, long snapshotEvery, long seed)
            throws Exception {
        StateHistorySettings settings = StateHistorySettings.DEFAULTS.withSealing(segmentHeights, 1L << 30, 900)
                .withSnapshots(snapshotEvery, 1_000);
        Random random = new Random(seed);
        Map<Long, byte[]> roots = new TreeMap<>();
        Map<Long, Map<String, String>> states = new TreeMap<>();
        TreeMap<String, String> state = new TreeMap<>();
        try (StateHistoryTestChain chain = StateHistoryTestChain.withTrieRoots(ledgerPath, settings)) {
            for (int block = 0; block < heights; block++) {
                long height = chain.store.tipHeight() + 1;
                Map<String, String> writes = new LinkedHashMap<>();
                for (int write = 0; write < 4; write++) {
                    String key = "acct/" + random.nextInt(20);
                    writes.put(key, random.nextInt(5) == 0 ? null : "value-" + height + "-" + write);
                }
                Map<byte[], byte[]> encoded = new LinkedHashMap<>();
                writes.forEach((key, value) -> encoded.put(key.getBytes(StandardCharsets.UTF_8),
                        value == null ? null : value.getBytes(StandardCharsets.UTF_8)));
                chain.commit(encoded);
                writes.forEach((key, value) -> {
                    if (value == null) {
                        state.remove(key);
                    } else {
                        state.put(key, value);
                    }
                });
                roots.put(height, chain.root(height));
                states.put(height, Map.copyOf(state));
            }
            chain.sealer().runOnce();
            StateHistoryFolder folder = chain.store.stateHistoryFolder(settings, CHAIN_ID, chain.clock::get,
                    StateHistoryFolder.Faults.NONE);
            for (long fold = snapshotEvery; fold <= heights; fold += snapshotEvery) {
                folder.runOnce();
            }
            return new Archive(settings.directory(ledgerPath.toString()), CHAIN_ID,
                    HexFormat.of().formatHex(chain.store.stateCommitmentIdentity().genesisId()),
                    chain.store.stateCommitmentIdentity().profile().id(), chain.store.tipHeight(), roots, states);
        }
    }
}
