package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Option A: checkpoint plus change sets, checked against L1, reproduce the anchored root. */
class RebuildClientTest {
    /** Advances are 10 blocks apart, so the advance from 10 to 20 makes a checkpoint root. */
    private static final long K = 15;
    private static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));

    @TempDir
    Path scratch;

    private final Map<String, byte[]> byKey = new HashMap<>();
    private final Map<String, byte[]> byCid = new HashMap<>();
    private final List<TreeMap<ByteBuffer, byte[][]>> states = new ArrayList<>();
    private final List<RebuildClient.AnchorStep> thread = new ArrayList<>();

    @BeforeEach
    void publishHistory() {
        Random random = new Random(21);
        TreeMap<ByteBuffer, byte[][]> state = TestStates.state();
        states.add(state);
        thread.add(new RebuildClient.AnchorStep(0, new byte[32], Optional.empty()));
        for (int advance = 1; advance <= 5; advance++) {
            TreeMap<ByteBuffer, byte[][]> next = TestStates.copy(state);
            for (int i = 0; i < 40; i++) {
                byte[] value = new byte[1 + random.nextInt(20)];
                random.nextBytes(value);
                TestStates.put(next, (random.nextBoolean() ? "ap/claim/" : "ap/used/") + random.nextInt(120), value);
            }
            if (next.size() > 10) {
                TestStates.remove(next, new String(next.firstEntry().getValue()[0]));
            }
            byte[] base = TestStates.normalRoot(state);
            byte[] root = TestStates.normalRoot(next);
            List<StateEntry> entries = TestStates.diff(state, next, RULES);
            byte[] bytes = ChangeSets.encode(TestStates.header(base, root, RULES, entries.size()), entries);
            ObjectDigest digest = ObjectDigest.of(bytes);
            store(PublicationKeys.changeSet(TestStates.IDENTITY, base, root), bytes);
            PublicationPointerV1 pointer = PublicationPointerV1.of(digest, base, true);
            if (advance == 3) {
                pointer = pointer.withAttestation(PublicationPointerV1.Attestation.of(checkpoint(states.get(2))));
            }
            thread.add(new RebuildClient.AnchorStep(advance * 10L, root, Optional.of(pointer)));
            thread.add(new RebuildClient.AnchorStep(advance * 10L, root, Optional.empty())); // heartbeat
            states.add(next);
            state = next;
        }
    }

    @Test
    void rebuildsFromTheAttestedCheckpointAndServesNodeIdenticalProofs() {
        TreeMap<ByteBuffer, byte[][]> target = states.getLast();
        DisclosedValues.InMemory disclosed = DisclosedValues.inMemory();
        RebuildClient.Rebuilt rebuilt = client().rebuild(this::newestFirst, TestStates.normalRoot(target),
                new PrehashedTrie.MemoryNodeStore(), disclosed);
        assertThat(rebuilt.checkpointRoot()).hasValueSatisfying(root ->
                assertThat(root).isEqualTo(TestStates.normalRoot(states.get(2))));
        assertThat(rebuilt.changeSetsApplied()).isEqualTo(3);

        MpfTrie normal = new MpfTrie(new PrehashedTrie.MemoryNodeStore());
        target.values().forEach(kv -> normal.put(kv[0], kv[1]));
        byte[][] someEntry = target.lastEntry().getValue();
        assertThat(rebuilt.trie().proofWireForKey(someEntry[0])).contains(normal.getProofWire(someEntry[0])
                .orElseThrow());
        assertDiscoverable(disclosed, target);
    }

    @Test
    void exitDiscoveryReadsTheDisclosedStateAloneAfterReplacementsAndDeletes() {
        // From the empty trie: every change set's puts, replacements and deletes reach the store.
        byKey.keySet().removeIf(key -> key.endsWith("manifest.ysnap"));
        byCid.clear();
        DisclosedValues.InMemory disclosed = DisclosedValues.inMemory();
        disclosed.put(TestStates.filled(9), "stale".getBytes(), new byte[]{1}); // cleared by the rebuild
        client().rebuild(this::newestFirst, TestStates.normalRoot(states.getLast()),
                new PrehashedTrie.MemoryNodeStore(), disclosed);
        assertDiscoverable(disclosed, states.getLast());
        assertThat(disclosed.size()).isEqualTo(claims(states.getLast()).size());
    }

    @Test
    void aMissingOrCorruptPartFallsBackToChangeSets() {
        byte[] checkpointRoot = TestStates.normalRoot(states.get(2));
        String part = PublicationKeys.part(TestStates.IDENTITY, checkpointRoot, 0);
        byte[] original = byKey.get(part);
        byCid.clear();
        byKey.remove(part);
        RebuildClient.Rebuilt missing = client().rebuild(this::newestFirst, TestStates.normalRoot(states.getLast()),
                new PrehashedTrie.MemoryNodeStore(), DisclosedValues.inMemory());
        assertThat(missing.checkpointRoot()).isEmpty();
        assertThat(missing.changeSetsApplied()).isEqualTo(5);

        byte[] corrupt = original.clone();
        corrupt[corrupt.length - 1] ^= 1;
        byKey.put(part, corrupt);
        DisclosedValues.InMemory disclosed = DisclosedValues.inMemory();
        RebuildClient.Rebuilt corrupted = client().rebuild(this::newestFirst,
                TestStates.normalRoot(states.getLast()), new PrehashedTrie.MemoryNodeStore(), disclosed);
        assertThat(corrupted.checkpointRoot()).isEmpty();
        assertDiscoverable(disclosed, states.getLast());
    }

    @Test
    void anAttestationOfARootOutsideTheHeightRuleIsNotUsed() {
        RebuildClient.Rebuilt rebuilt = new RebuildClient(TestStates.IDENTITY, 100, objects(), scratch).rebuild(
                this::newestFirst, TestStates.normalRoot(states.getLast()), new PrehashedTrie.MemoryNodeStore(),
                DisclosedValues.inMemory());
        assertThat(rebuilt.checkpointRoot()).isEmpty();
        assertThat(rebuilt.changeSetsApplied()).isEqualTo(5);
    }

    @Test
    void aZeroBaseMustSpendTheBootstrapAnchor() {
        // A thread whose oldest output is not the height-0 bootstrap (no checkpoint, so the walk reaches it).
        byKey.keySet().removeIf(key -> key.endsWith("manifest.ysnap"));
        byCid.clear();
        thread.set(0, new RebuildClient.AnchorStep(3, new byte[32], Optional.empty()));
        assertThatThrownBy(() -> client().rebuild(this::newestFirst, TestStates.normalRoot(states.getLast()),
                new PrehashedTrie.MemoryNodeStore(), DisclosedValues.inMemory()))
                .isInstanceOf(PublicationException.class).hasMessageContaining("bootstrap");
        thread.remove(0);
        assertThatThrownBy(() -> client().rebuild(this::newestFirst, TestStates.normalRoot(states.getLast()),
                new PrehashedTrie.MemoryNodeStore(), DisclosedValues.inMemory()))
                .isInstanceOf(PublicationException.class);
    }

    @Test
    void anAttestationNamingAnOversizeManifestIsRefused() {
        assertThatThrownBy(() -> new PublicationPointerV1.Attestation(TestStates.filled(1), TestStates.filled(2),
                PublicationFormat.MAX_MANIFEST_BYTES + 1L, new byte[]{1})).isInstanceOf(IllegalArgumentException.class);
    }

    private static List<String> claims(TreeMap<ByteBuffer, byte[][]> state) {
        return state.values().stream().filter(kv -> new String(kv[0]).startsWith("ap/claim/"))
                .map(kv -> new String(kv[0]) + "=" + HexFormat.of().formatHex(kv[1])).sorted().toList();
    }

    private static void assertDiscoverable(DisclosedValues.InMemory disclosed, TreeMap<ByteBuffer, byte[][]> state) {
        assertThat(disclosed.withKeyPrefix("ap/claim/".getBytes()).stream()
                .map(entry -> new String(entry.key()) + "=" + HexFormat.of().formatHex(entry.value())).sorted()
                .toList()).isEqualTo(claims(state));
        assertThat(disclosed.withKeyPrefix("ap/used/".getBytes())).as("redacted entries stay hidden").isEmpty();
    }

    @Test
    void rebuildsFromTheEmptyTrieWhenNoCheckpointIsUsable() {
        byKey.keySet().removeIf(key -> key.endsWith("manifest.ysnap"));
        byCid.clear();
        RebuildClient.Rebuilt rebuilt = client().rebuild(this::newestFirst,
                TestStates.normalRoot(states.getLast()), new PrehashedTrie.MemoryNodeStore(),
                DisclosedValues.inMemory());
        assertThat(rebuilt.checkpointRoot()).isEmpty();
        assertThat(rebuilt.changeSetsApplied()).isEqualTo(5);
    }

    @Test
    void restoresThroughCidsAlone() {
        byKey.clear();
        RebuildClient.Rebuilt rebuilt = client().rebuild(this::newestFirst,
                TestStates.normalRoot(states.getLast()), new PrehashedTrie.MemoryNodeStore(),
                DisclosedValues.inMemory());
        assertThat(rebuilt.checkpointRoot()).isPresent();
    }

    @Test
    void refusesBytesThatDifferFromL1() {
        // Replace the newest change set with its fully redacted form: same root, different bytes.
        TreeMap<ByteBuffer, byte[][]> base = states.get(4);
        TreeMap<ByteBuffer, byte[][]> target = states.get(5);
        List<StateEntry> redacted = TestStates.diff(base, target, DisclosureRules.none());
        byte[] forged = ChangeSets.encode(TestStates.header(TestStates.normalRoot(base),
                TestStates.normalRoot(target), DisclosureRules.none(), redacted.size()), redacted);
        String key = PublicationKeys.changeSet(TestStates.IDENTITY, TestStates.normalRoot(base),
                TestStates.normalRoot(target));
        byKey.put(key, forged);
        byCid.clear();
        assertThatThrownBy(() -> client().rebuild(this::newestFirst, TestStates.normalRoot(target),
                new PrehashedTrie.MemoryNodeStore(), DisclosedValues.inMemory()))
                .isInstanceOf(PublicationException.class)
                .hasMessageContaining("bytes L1 names");
    }

    @Test
    void refusesAnotherRootOrAnotherIdentity() {
        assertThatThrownBy(() -> client().rebuild(this::newestFirst, TestStates.filled(9),
                new PrehashedTrie.MemoryNodeStore(), DisclosedValues.inMemory()))
                .isInstanceOf(PublicationException.class);
        PublicationIdentity other = new PublicationIdentity("chain-b", TestStates.filled(1), "asset-payments",
                "mpf-blake2b256-v1", TestStates.filled(2));
        assertThatThrownBy(() -> new RebuildClient(other, K, objects(), scratch).rebuild(this::newestFirst,
                TestStates.normalRoot(states.getLast()), new PrehashedTrie.MemoryNodeStore(),
                DisclosedValues.inMemory()))
                .isInstanceOf(PublicationException.class);
    }

    private RebuildClient client() {
        return new RebuildClient(TestStates.IDENTITY, K, objects(), scratch);
    }

    private RebuildClient.PublishedObjects objects() {
        return new RebuildClient.PublishedObjects() {
            @Override
            public Optional<InputStream> open(String key) {
                return Optional.ofNullable(byKey.get(key)).map(ByteArrayInputStream::new);
            }

            @Override
            public Optional<InputStream> openByCid(byte[] cid) {
                return Optional.ofNullable(byCid.get(HexFormat.of().formatHex(cid))).map(ByteArrayInputStream::new);
            }
        };
    }

    private Iterator<RebuildClient.AnchorStep> newestFirst() {
        return thread.reversed().iterator();
    }

    private CheckpointManifest checkpoint(TreeMap<ByteBuffer, byte[][]> state) {
        byte[] root = TestStates.normalRoot(state);
        Map<Integer, byte[]> parts = new HashMap<>();
        CheckpointManifest manifest = Checkpoints.write(TestStates.IDENTITY, root, RULES,
                TestStates.checkpointEntries(state, RULES)::forEach, index -> new ByteArrayOutputStream() {
                    @Override
                    public void close() {
                        parts.put(index, toByteArray());
                    }
                });
        parts.forEach((index, bytes) -> store(PublicationKeys.part(TestStates.IDENTITY, root, index), bytes));
        store(PublicationKeys.manifest(TestStates.IDENTITY, root), manifest.encode());
        return manifest;
    }

    private void store(String key, byte[] bytes) {
        byKey.put(key, bytes);
        byCid.put(HexFormat.of().formatHex(UnixFsCid.of(bytes)), bytes);
    }
}
