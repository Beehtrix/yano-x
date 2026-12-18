package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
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
     * @param states    the state at every height: UTF-8 key to UTF-8 value (the {@code acct/} keys only)
     * @param prover    the value and MPF proof of any key at any height, as a node keeping every trie version serves
     * @param messages  each height's messages (ADR-076 D11), empty unless written with a body part
     */
    public record Archive(Path directory, String chainId, String genesisIdHex, String stateProfile, long tipHeight,
                          Map<Long, byte[]> roots, Map<Long, Map<String, String>> states, Prover prover,
                          Map<Long, List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage>> messages) {
    }

    /** A key's value ({@code null} when absent) and its MPF proof wire at a height. */
    public record Proved(byte[] value, byte[] proofWire) {
    }

    /** Proves a key at a height of the archive's chain. */
    @FunctionalInterface
    public interface Prover {
        Proved prove(long height, byte[] key);
    }

    private StateHistoryArchiveFixture() {
    }

    /**
     * Commits {@code heights} blocks of writes to keys {@code acct/0..acct/19} (puts and some deletes), seals segments
     * of {@code segmentHeights} and folds a snapshot every {@code snapshotEvery} heights, then closes the ledger.
     */
    public static Archive write(Path ledgerPath, int heights, long segmentHeights, long snapshotEvery, long seed)
            throws Exception {
        return write(ledgerPath, heights, segmentHeights, snapshotEvery, seed, false);
    }

    /**
     * As {@link #write(Path, int, long, long, long)}; with {@code entries}, every block also writes its per-block entry
     * ({@code entry(H)}, ADR-071 D3) whose {@code parentStateRoot} is the root of H − 1 (32 zero bytes for H = 1), so
     * the ADR-071 Q-A chain can be built over the archive.
     */
    public static Archive write(Path ledgerPath, int heights, long segmentHeights, long snapshotEvery, long seed,
                                boolean entries) throws Exception {
        return write(ledgerPath, heights, segmentHeights, snapshotEvery, seed, entries, false);
    }

    /**
     * As {@link #write(Path, int, long, long, long, boolean)}; with {@code bodies} (ADR-076 D11) every block also
     * carries two signed messages and every segment a body part.
     */
    public static Archive write(Path ledgerPath, int heights, long segmentHeights, long snapshotEvery, long seed,
                                boolean entries, boolean bodies) throws Exception {
        StateHistorySettings settings = StateHistorySettings.DEFAULTS.withSealing(segmentHeights, 1L << 30, 900)
                .withSnapshots(snapshotEvery, 1_000).withArchiveBodies(bodies);
        Map<Long, List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage>> messages = new TreeMap<>();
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
                if (entries) {
                    encoded.put(FinalizedBlockMessageRootIndex.blockKey(height),
                            new FinalizedBlockMessageRootIndex.BlockRecord(new byte[32], 0, new byte[32], 0,
                                    1_700_000_000_000L + height, height == 1 ? new byte[32] : roots.get(height - 1))
                                    .canonicalBytes());
                }
                List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> carried = bodies
                        ? StateHistoryTestChain.signedMessages(CHAIN_ID, "payments", 2 * height - 1, 2, 24)
                        : List.of();
                chain.commit(encoded, carried);
                messages.put(height, carried);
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
                    chain.store.stateCommitmentIdentity().profile().id(), chain.store.tipHeight(), roots, states,
                    (height, key) -> {
                        // The in-memory trie keeps every version; the ledger is not read.
                        com.bloxbean.cardano.vds.mpf.MpfTrie trie = chain.trieAt(height);
                        return new Proved(trie.get(key), trie.getProofWire(key).orElseThrow());
                    }, messages);
        }
    }

    /**
     * Removes every message of {@code height} from the body part of the segment holding it in {@code archive}, under a
     * manifest whose files and digests match (ADR-076 D11 tests: a body part that lost a height's messages).
     */
    public static void dropMessages(Path archive, long height) throws Exception {
        Path segment;
        try (var listed = java.nio.file.Files.list(archive.resolve(StateHistorySegment.SEGMENTS))) {
            segment = listed.filter(path -> StateHistorySegment.parseName(path.getFileName().toString())
                    .map(range -> range[0] <= height && range[1] >= height).orElse(false)).findFirst().orElseThrow();
        }
        TreeMap<Long, List<byte[]>> bodies = StateHistoryTestChain.bodyRecords(segment);
        bodies.remove(height);
        StateHistoryTestChain.rewriteBodies(segment, bodies);
    }
}
