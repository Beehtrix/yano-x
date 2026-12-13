package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.core.nibbles.Nibbles;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.Checkpoints;
import org.yanoproject.x.framework.publication.DisclosedValues;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PrehashedTrie;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;
import org.yanoproject.x.framework.publication.StateEntry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 addition 14 in framework/core: the trie walk and diff, the exporters, and export leases. */
class StateExporterTest {
    private static final String CHAIN = "export-chain";
    private static final PublicationIdentity IDENTITY = new PublicationIdentity(CHAIN, new byte[32], "writer",
            "mpf-blake2b256-v1", new byte[32]);
    private static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));
    private static final byte[] ZERO = new byte[32];

    @Test
    void theWalkMatchesTheTrieAndTheDiffMatchesEveryRootTransition(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(3), 12);
            MpfTrieWalker walker = new MpfTrieWalker(chain.store.mpfNodeStore());
            for (long height = 1; height <= chain.height; height++) {
                byte[] root = chain.root(height);
                List<String> walked = new ArrayList<>();
                walker.entries(root, entry -> walked.add(hex(entry.path()) + "=" + hex(entry.value())));
                List<String> expected = new MpfTrie(chain.store.mpfNodeStore(), root).getAllEntries().stream()
                        .map(entry -> hex(Blake2bUtil
                                .blake2bHash256(entry.getKey())) + "=" + hex(entry.getValue()))
                        .sorted().toList();
                assertThat(walked).isSorted().isEqualTo(expected);
            }
            StateExporter exporter = chain.store.stateExporter();
            for (long base = 0; base <= chain.height; base += 3) {
                for (long target = Math.max(base, 1); target <= chain.height; target += 2) {
                    PrehashedTrie trie = PrehashedTrie.inMemory();
                    if (base > 0) {
                        loadCheckpoint(exporter, base, chain.root(base), trie);
                    }
                    byte[] changes = changeSet(exporter, base, base == 0 ? ZERO : chain.root(base), target,
                            chain.root(target));
                    ChangeSets.Decoded decoded = ChangeSets.decode(changes);
                    decoded.entries().forEach(trie::apply);
                    assertThat(trie.rootHash()).as(base + "->" + target).isEqualTo(chain.root(target));
                    if (base == target) {
                        assertThat(decoded.entries()).isEmpty();
                    }
                }
            }
        }
    }

    @Test
    void twoIndependentExportersWriteIdenticalBytes(@TempDir Path dir) {
        try (Chain first = new Chain(dir.resolve("a")); Chain second = new Chain(dir.resolve("b"))) {
            first.randomBlocks(new Random(5), 8);
            second.randomBlocks(new Random(5), 8);
            byte[] a = changeSet(first.store.stateExporter(), 2, first.root(2), 8, first.root(8));
            byte[] b = changeSet(second.store.stateExporter(), 2, second.root(2), 8, second.root(8));
            assertThat(b).isEqualTo(a);
            Map<Integer, byte[]> partsA = new HashMap<>();
            Map<Integer, byte[]> partsB = new HashMap<>();
            CheckpointManifest manifestA = checkpoint(first.store.stateExporter(), 8, first.root(8), partsA);
            CheckpointManifest manifestB = checkpoint(second.store.stateExporter(), 8, second.root(8), partsB);
            assertThat(manifestB.encode()).isEqualTo(manifestA.encode());
            assertThat(partsB.get(0)).isEqualTo(partsA.get(0));
            assertThat(ChangeSets.decode(a).entries()).anyMatch(entry -> entry instanceof StateEntry.Full)
                    .anyMatch(entry -> entry instanceof StateEntry.Redacted);
        }
    }

    @Test
    void checkpointPlusChangeSetsRebuildTheAnchoredRoot(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(8), 9);
            StateExporter exporter = chain.store.stateExporter();
            Map<String, byte[]> store = new HashMap<>();
            List<RebuildClient.AnchorStep> thread = new ArrayList<>();
            thread.add(new RebuildClient.AnchorStep(0, ZERO, Optional.empty()));
            long[] anchors = {3, 5, 9};
            long previous = 0;
            CheckpointManifest checkpoint = null;
            for (long anchor : anchors) {
                byte[] base = previous == 0 ? ZERO : chain.root(previous);
                byte[] bytes = changeSet(exporter, previous, base, anchor, chain.root(anchor));
                store.put(PublicationKeys.changeSet(IDENTITY, base, chain.root(anchor)), bytes);
                PublicationPointerV1 pointer = PublicationPointerV1.of(ObjectDigest.of(bytes), base, false);
                if (anchor == 5) {
                    Map<Integer, byte[]> parts = new HashMap<>();
                    checkpoint = checkpoint(exporter, 3, chain.root(3), parts);
                    parts.forEach((index, part) -> store.put(PublicationKeys.part(IDENTITY, chain.root(3), index),
                            part));
                    store.put(PublicationKeys.manifest(IDENTITY, chain.root(3)), checkpoint.encode());
                    pointer = pointer.withAttestation(PublicationPointerV1.Attestation.of(checkpoint));
                }
                thread.add(new RebuildClient.AnchorStep(anchor, chain.root(anchor), Optional.of(pointer)));
                previous = anchor;
            }
            RebuildClient client = new RebuildClient(IDENTITY, 2, new RebuildClient.PublishedObjects() {
                @Override
                public Optional<InputStream> open(String key) {
                    return Optional.ofNullable(store.get(key)).map(ByteArrayInputStream::new);
                }
            }, dir);
            DisclosedValues.InMemory disclosed = DisclosedValues.inMemory();
            RebuildClient.Rebuilt rebuilt = client.rebuild(() -> thread.reversed().iterator(), chain.root(9),
                    new PrehashedTrie.MemoryNodeStore(), disclosed);
            assertThat(disclosed.get(bytes("ap/claim/0")).orElseThrow())
                    .isEqualTo(chain.store.stateGet(bytes("ap/claim/0")).orElseThrow());
            assertThat(rebuilt.checkpointRoot()).isPresent();
            assertThat(rebuilt.changeSetsApplied()).isEqualTo(2);
            byte[] claim = bytes("ap/claim/0");
            assertThat(rebuilt.trie().proofWireForKey(claim))
                    .contains(chain.store.stateProofWire(claim).orElseThrow());
        }
    }

    @Test
    void aLeaseKeepsItsHeightThroughAConcurrentPrune(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(1), 10);
            StateExporter exporter = chain.store.stateExporter();
            try (StateExporter.Lease lease = exporter.lease(4, 100)) {
                chain.store.pruneStateProofsBefore(9);
                assertThat(chain.store.stateBackend().oldestProvableHeight()).isEqualTo(4);
                assertThat(lease.active()).isTrue();
                byte[] changes = changeSet(exporter, 4, chain.root(4), 10, chain.root(10));
                assertThat(changes).isNotEmpty();
            }
            // once the lease is closed, pruning proceeds and the height can no longer be leased
            chain.store.pruneStateProofsBefore(9);
            assertThat(chain.store.stateBackend().oldestProvableHeight()).isEqualTo(9);
            assertThatThrownBy(() -> exporter.lease(4, 100)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("not retained");
            assertThatThrownBy(() -> changeSet(exporter, 4, chain.root(4), 10, chain.root(10)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void anExpiredLeaseNoLongerHoldsBackPruning(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(2), 6);
            StateExporter.Lease lease = chain.store.stateExporter().lease(2, 2);
            chain.randomBlocks(new Random(4), 3); // the tip passes the lease's age
            chain.store.pruneStateProofsBefore(8);
            assertThat(chain.store.stateBackend().oldestProvableHeight()).isEqualTo(8);
            assertThat(lease.active()).isFalse();
            lease.close();
        }
    }

    @Test
    void theFirstAdvanceLeasesOnlyItsTargetAndNeedsNoPrunedBase(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(6), 7);
            chain.store.pruneStateProofsBefore(7);
            StateExporter exporter = chain.store.stateExporter();
            byte[] whole = changeSet(exporter, 0, ZERO, 7, chain.root(7));
            PrehashedTrie trie = PrehashedTrie.inMemory();
            ChangeSets.decode(whole).entries().forEach(trie::apply);
            assertThat(trie.rootHash()).isEqualTo(chain.root(7));
            assertThat(ChangeSets.decode(whole).entries()).noneMatch(entry -> entry instanceof StateEntry.Delete);
            assertThatThrownBy(() -> changeSet(exporter, 0, chain.root(7), 7, chain.root(7)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> changeSet(exporter, 7, chain.root(6), 7, chain.root(7)))
                    .hasMessageContaining("differs");
        }
    }

    @Test
    void theBootstrapDiffStreamsInsteadOfHoldingTheState(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            for (int b = 0; b < 6; b++) {
                List<String> bodies = new ArrayList<>();
                for (int i = 0; i < 500; i++) {
                    bodies.add("p:ap/used/" + b + "-" + i + "=" + i);
                }
                chain.block(bodies);
            }
            int[] loads = {0};
            int[] loadsAtFirstChange = {-1};
            NodeStore nodes = chain.store.mpfNodeStore();
            MpfTrieWalker walker = new MpfTrieWalker(new NodeStore() {
                @Override public byte[] get(byte[] key) { loads[0]++; return nodes.get(key); }
                @Override public void put(byte[] key, byte[] value) { throw new UnsupportedOperationException(); }
                @Override public void delete(byte[] key) { throw new UnsupportedOperationException(); }
            });
            long[] changes = {0};
            walker.diff(ZERO, chain.root(6), change -> {
                if (loadsAtFirstChange[0] < 0) {
                    loadsAtFirstChange[0] = loads[0];
                }
                changes[0]++;
            });
            assertThat(changes[0]).isGreaterThan(3_000);
            // A bounded-memory walk emits its first change after one root-to-leaf path, not the whole state.
            assertThat(loadsAtFirstChange[0]).isLessThan(16).isLessThan(loads[0] / 100);
        }
    }

    @Test
    void manyKeysWithSmallAndLargeValuesExportAndRebuildExactly(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            Random random = new Random(12);
            for (int b = 0; b < 4; b++) {
                List<String> bodies = new ArrayList<>();
                for (int i = 0; i < 800; i++) {
                    int size = random.nextBoolean() ? 24 : 256 + random.nextInt(800);
                    String key = (random.nextInt(3) == 0 ? "ap/claim/" : "ap/used/") + random.nextInt(3_000);
                    bodies.add("p:" + key + "=" + "v".repeat(size));
                }
                chain.block(bodies);
            }
            StateExporter exporter = chain.store.stateExporter();
            PrehashedTrie trie = PrehashedTrie.inMemory();
            loadCheckpoint(exporter, 2, chain.root(2), trie);
            ChangeSets.decode(changeSet(exporter, 2, chain.root(2), 4, chain.root(4))).entries()
                    .forEach(trie::apply);
            assertThat(trie.rootHash()).isEqualTo(chain.root(4));
        }
    }

    @Test
    void anOversizeDisclosedKeyIsRefusedByName(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            String key = "ap/claim/" + "k".repeat(1_100);
            chain.block(List.of("p:" + key + "=1"));
            assertThatThrownBy(() -> changeSet(chain.store.stateExporter(), 0, ZERO, 1, chain.root(1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(hex(bytes(key))).hasMessageContaining("1024");
        }
    }

    @Test
    void aKeylessLeafFailsTheExportClosed(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            // A single leaf persisted without its key: [hp, value].
            int[] nibbles = Nibbles.toNibbles(new byte[32]);
            byte[] node = CanonicalCborWriter.encode(w -> w
                    .writeArrayHeader(2)
                    .writeBytes(Nibbles.packHP(true, nibbles))
                    .writeBytes(new byte[]{1}));
            byte[] fakeRoot = new byte[32];
            fakeRoot[0] = 7;
            chain.store.mpfNodeStore().put(fakeRoot, node);
            MpfTrieWalker walker = new MpfTrieWalker(chain.store.mpfNodeStore());
            assertThatThrownBy(() -> walker.entries(fakeRoot, entry -> StateExporter.published(entry, RULES)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("keyless");
        }
    }

    @Test
    void leaseExpiryIsVisibleFromTheTipBeforeAnyPrune(@TempDir Path dir) {
        try (Chain chain = new Chain(dir)) {
            chain.randomBlocks(new Random(9), 3);
            StateExporter exporter = chain.store.stateExporter();
            StateExporter.Lease lease = exporter.lease(2, 2);
            assertThat(lease.expiresAfterTip()).isEqualTo(5);
            chain.randomBlocks(new Random(10), 2);
            assertThat(lease.active()).isTrue();
            chain.randomBlocks(new Random(11), 1);
            assertThat(lease.active()).as("the tip passed the deadline").isFalse();
            assertThatThrownBy(() -> exporter.writeCheckpoint(IDENTITY, RULES, lease, chain.root(2),
                    index -> sink(new HashMap<>(), index))).hasMessageContaining("no longer active");
            lease.close();
        }
    }

    private static byte[] changeSet(StateExporter exporter, long base, byte[] baseRoot, long target,
                                    byte[] targetRoot) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ObjectDigest digest = exporter.writeChangeSet(IDENTITY, RULES, base, baseRoot, target, targetRoot, out);
        assertThat(digest.sameBytes(ObjectDigest.of(out.toByteArray()))).isTrue();
        return out.toByteArray();
    }

    private static void loadCheckpoint(StateExporter exporter, long height, byte[] root, PrehashedTrie trie) {
        Map<Integer, byte[]> parts = new HashMap<>();
        CheckpointManifest manifest = checkpoint(exporter, height, root, parts);
        for (int i = 0; i < manifest.parts().size(); i++) {
            Checkpoints.readPart(new ByteArrayInputStream(parts.get(i)), parts.get(i).length, manifest, i)
                    .forEachRemaining(trie::load);
        }
        assertThat(trie.rootHash()).isEqualTo(root);
    }

    private static CheckpointManifest checkpoint(StateExporter exporter, long height, byte[] root,
                                                 Map<Integer, byte[]> parts) {
        try (StateExporter.Lease lease = exporter.lease(height, 100)) {
            return exporter.writeCheckpoint(IDENTITY, RULES, lease, root, index -> sink(parts, index));
        }
    }

    private static ByteArrayOutputStream sink(Map<Integer, byte[]> parts, int index) {
        return new ByteArrayOutputStream() {
            @Override
            public void close() {
                parts.put(index, toByteArray());
            }
        };
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }

    /** Bodies {@code p:<key>=<value>} put and {@code d:<key>} delete. */
    static final class Writer implements AppStateMachine {
        @Override public String id() { return "writer"; }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                if (body.startsWith("p:")) {
                    int eq = body.indexOf('=');
                    writer.put(bytes(body.substring(2, eq)), bytes(body.substring(eq + 1)));
                } else if (body.startsWith("d:") && writer.get(bytes(body.substring(2))).isPresent()) {
                    writer.delete(bytes(body.substring(2)));
                }
            }
        }
    }

    static final class Chain implements AutoCloseable {
        final AppLedgerStore store;
        final SystemInputKernel kernel;
        final AppStateMachine machine = new Writer();
        byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
        long height;
        long sequence;

        Chain(Path dir) {
            this.store = new AppLedgerStore(dir.toString(), LoggerFactory.getLogger(StateExporterTest.class));
            String member = "11".repeat(32);
            AppChainConfig config = AppChainConfig.builder(CHAIN).signingKeyHex("22".repeat(32))
                    .memberKeysHex(Set.of(member)).proposerKeyHex(member).maxBlockMessages(500)
                    .stateCommitmentIdentity(TestStateCommitments.MPF).build();
            EffectsSettings effects = EffectsSettings.from(config);
            this.kernel = new SystemInputKernel(effects, new ConsensusProfileGuard(effects.consensusProfile(config)),
                    new ObservationProfileGuard(ObservationProfileV1.disabled()));
        }

        void randomBlocks(Random random, int count) {
            for (int b = 0; b < count; b++) {
                List<String> bodies = new ArrayList<>();
                for (int i = 0; i < 25; i++) {
                    String key = (random.nextBoolean() ? "ap/claim/" : "ap/used/") + random.nextInt(60);
                    bodies.add(random.nextInt(4) == 0 ? "d:" + key : "p:" + key + "=" + random.nextInt(1000));
                }
                block(bodies);
            }
        }

        void block(List<String> bodies) {
            height++;
            List<AppMessage> messages = new ArrayList<>();
            for (String body : bodies) {
                byte[] sender = Arrays.copyOf(bytes("sender"), 32);
                long seq = ++sequence;
                byte[] payload = bytes(body);
                byte[] id = AppMessage.computeMessageId(CHAIN, "t", sender, seq, 4_000_000_000L, payload);
                messages.add(AppMessage.builder().messageId(id).chainId(CHAIN).topic("t").sender(sender)
                        .senderSeq(seq).expiresAt(4_000_000_000L).body(payload).authScheme(0)
                        .authProof(new byte[64]).build());
            }
            AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prevHash, 0, new byte[0],
                    1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages), new byte[32], messages,
                    new byte[32], FinalityCert.empty());
            prevHash = FxBlockApplier.applyAndCommit(store, kernel, machine, block).blockHash();
        }

        byte[] root(long at) {
            return store.block(at).orElseThrow().stateRoot();
        }

        @Override
        public void close() {
            store.close();
        }
    }
}
