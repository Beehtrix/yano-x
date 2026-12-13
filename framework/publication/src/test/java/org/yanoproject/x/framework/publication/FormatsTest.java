package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Codec round trips and strict refusals of every published-state format. */
class FormatsTest {
    private static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));

    @Test
    void disclosureRulesAreSortedByEncodingAndRefuseDuplicates() {
        DisclosureRules rules = DisclosureRules.of(List.of(DisclosureRule.prefix("b"),
                DisclosureRule.prefix("a").inComponent("payments"), DisclosureRule.prefix("a")));
        // [0, null, h'61'] < [0, null, h'62'] < [0, "payments", h'61'] by encoding: f6 sorts after 68 ("payments")?
        List<byte[]> encodings = rules.rules().stream().map(DisclosureRules::encode).toList();
        for (int i = 1; i < encodings.size(); i++) {
            assertThat(Arrays.compareUnsigned(encodings.get(i - 1), encodings.get(i))).isNegative();
        }
        assertThatThrownBy(() -> DisclosureRules.of(List.of(DisclosureRule.prefix("a"), DisclosureRule.prefix("a"))))
                .hasMessageContaining("duplicate");
    }

    @Test
    void componentRulesMatchTheCompositeKeyLayout() {
        DisclosureRules rules = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/").inComponent("pay")));
        byte[] claim = CompositeCommitmentV1.componentKey("pay", "ap/claim/1".getBytes());
        byte[] used = CompositeCommitmentV1.componentKey("pay", "ap/used/1".getBytes());
        byte[] other = CompositeCommitmentV1.componentKey("escrow", "ap/claim/1".getBytes());
        assertThat(rules.discloses(claim)).isTrue();
        assertThat(rules.discloses(used)).isFalse();
        assertThat(rules.discloses(other)).isFalse();
        assertThat(rules.discloses("ap/claim/1".getBytes())).isFalse();
        assertThat(RULES.discloses("ap/claim/1".getBytes())).isTrue();
        assertThat(DisclosureRules.none().discloses("ap/claim/1".getBytes())).isFalse();
    }

    @Test
    void changeSetRoundTripsAndIsDeterministic() {
        Random random = new Random(9);
        TreeMap<ByteBuffer, byte[][]> base = TestStates.random(random, 60);
        TreeMap<ByteBuffer, byte[][]> target = TestStates.copy(base);
        TestStates.put(target, "ap/claim/new", new byte[]{1});
        TestStates.put(target, "ap/used/new", new byte[]{2});
        TestStates.remove(target, new String(base.firstEntry().getValue()[0]));
        List<StateEntry> entries = TestStates.diff(base, target, RULES);
        ChangeSetHeader header = TestStates.header(TestStates.normalRoot(base), TestStates.normalRoot(target),
                RULES, entries.size());
        byte[] first = ChangeSets.encode(header, entries);
        byte[] second = ChangeSets.encode(header, new ArrayList<>(entries));
        assertThat(second).isEqualTo(first);
        ChangeSets.Decoded decoded = ChangeSets.decode(first);
        assertThat(decoded.header()).isEqualTo(header);
        assertThat(decoded.entries()).isEqualTo(entries);
        assertThat(ObjectDigest.of(first).cid()).isEqualTo(UnixFsCid.of(first));

        PrehashedTrie trie = PrehashedTrie.inMemory();
        TestStates.checkpointEntries(base, RULES).forEach(trie::load);
        decoded.entries().forEach(trie::apply);
        assertThat(trie.rootHash()).isEqualTo(header.stateRoot());
    }

    @Test
    void changeSetWriterRefusesUnsortedDuplicateAndUndisclosedEntries() {
        StateEntry a = new StateEntry.Redacted(TestStates.filled(1), TestStates.filled(9));
        StateEntry b = new StateEntry.Redacted(TestStates.filled(2), TestStates.filled(9));
        byte[] root = TestStates.filled(7);
        assertThatThrownBy(() -> ChangeSets.encode(TestStates.header(root, root, RULES, 2), List.of(b, a)))
                .hasMessageContaining("ascending");
        assertThatThrownBy(() -> ChangeSets.encode(TestStates.header(root, root, RULES, 2), List.of(a, a)))
                .hasMessageContaining("ascending");
        assertThatThrownBy(() -> ChangeSets.encode(TestStates.header(root, root, RULES, 1),
                List.of(new StateEntry.Full("ap/used/1".getBytes(), new byte[]{1}))))
                .hasMessageContaining("outside");
        assertThatThrownBy(() -> ChangeSets.encode(TestStates.header(root, root, RULES, 3), List.of(a, b)))
                .hasMessageContaining("fewer");
        assertThatThrownBy(() -> ChangeSets.encode(TestStates.header(root, root, RULES, 1), List.of(a, b)))
                .hasMessageContaining("more");
    }

    @Test
    void changeSetReaderRefusesTamperedBytes() {
        StateEntry a = new StateEntry.Redacted(TestStates.filled(1), TestStates.filled(9));
        StateEntry b = new StateEntry.Redacted(TestStates.filled(2), TestStates.filled(9));
        byte[] root = TestStates.filled(7);
        byte[] valid = ChangeSets.encode(TestStates.header(root, root, RULES, 2), List.of(a, b));
        // trailing byte
        byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        assertThatThrownBy(() -> ChangeSets.decode(trailing)).isInstanceOf(IllegalArgumentException.class);
        // unsorted entries, written by hand
        byte[] unsorted = rawChangeSet(RULES, 2, w -> { b.write(w); a.write(w); });
        assertThatThrownBy(() -> ChangeSets.decode(unsorted)).hasMessageContaining("ascending");
        // a count that differs from the array
        byte[] wrongCount = rawChangeSet(RULES, 3, 2, w -> { a.write(w); b.write(w); });
        assertThatThrownBy(() -> ChangeSets.decode(wrongCount)).hasMessageContaining("count");
        // a disclosure array out of order
        byte[] badRules = CanonicalCborWriter.encode(w -> {
            w.writeArrayHeader(4).writeText(PublicationFormat.CHANGE_SET_TAG).writeUint(1).writeArrayHeader(5);
            TestStates.IDENTITY.write(w);
            w.writeBytes(root).writeBytes(root).writeArrayHeader(2);
            w.writeArrayHeader(3).writeUint(0).writeNull().writeBytes("b".getBytes());
            w.writeArrayHeader(3).writeUint(0).writeNull().writeBytes("a".getBytes());
            w.writeUint(0).writeArrayHeader(0);
        });
        assertThatThrownBy(() -> ChangeSets.decode(badRules)).hasMessageContaining("unsorted");
        // an unknown rule kind
        byte[] unknownKind = CanonicalCborWriter.encode(w -> {
            w.writeArrayHeader(4).writeText(PublicationFormat.CHANGE_SET_TAG).writeUint(1).writeArrayHeader(5);
            TestStates.IDENTITY.write(w);
            w.writeBytes(root).writeBytes(root).writeArrayHeader(1);
            w.writeArrayHeader(3).writeUint(1).writeNull().writeBytes("a".getBytes());
            w.writeUint(0).writeArrayHeader(0);
        });
        assertThatThrownBy(() -> ChangeSets.decode(unknownKind)).hasMessageContaining("kind");
        // a wrong tag and a wrong version
        byte[] tag = valid.clone();
        tag[2] ^= 1;
        assertThatThrownBy(() -> ChangeSets.decode(tag)).isInstanceOf(IllegalArgumentException.class);
        // a full entry outside the rules
        byte[] undisclosed = rawChangeSet(RULES, 1,
                w -> new StateEntry.Full("ap/used/1".getBytes(), new byte[]{1}).write(w));
        assertThatThrownBy(() -> ChangeSets.decode(undisclosed)).hasMessageContaining("outside");
        // the reader's byte budget
        assertThatThrownBy(() -> ChangeSets.read(new ByteArrayInputStream(valid), valid.length - 1)
                .forEachRemaining(entry -> { })).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRedactedSubstitutionKeepsTheRootButNotTheBytes() {
        TreeMap<ByteBuffer, byte[][]> base = TestStates.state();
        TreeMap<ByteBuffer, byte[][]> target = TestStates.state();
        TestStates.put(target, "ap/claim/1", new byte[]{1, 2, 3});
        TestStates.put(target, "ap/used/1", new byte[]{4});
        List<StateEntry> honest = TestStates.diff(base, target, RULES);
        List<StateEntry> swapped = honest.stream().map(entry -> entry instanceof StateEntry.Full full
                ? (StateEntry) new StateEntry.Redacted(full.path(), full.valueHash()) : entry).toList();
        ChangeSetHeader header = TestStates.header(new byte[32], TestStates.normalRoot(target), RULES, 2);
        byte[] honestBytes = ChangeSets.encode(header, honest);
        byte[] swappedBytes = ChangeSets.encode(header, swapped);
        PrehashedTrie a = PrehashedTrie.inMemory();
        PrehashedTrie b = PrehashedTrie.inMemory();
        honest.forEach(a::apply);
        swapped.forEach(b::apply);
        assertThat(a.rootHash()).isEqualTo(b.rootHash()).isEqualTo(header.stateRoot());
        PublicationPointerV1 pointer = PublicationPointerV1.of(ObjectDigest.of(honestBytes), new byte[32], true);
        assertThat(pointer.names(ObjectDigest.of(honestBytes))).isTrue();
        assertThat(pointer.names(ObjectDigest.of(swappedBytes))).isFalse();
    }

    @Test
    void checkpointsCutDeterministicallyAndReadStrictly() throws Exception {
        TreeMap<ByteBuffer, byte[][]> state = TestStates.random(new Random(4), 300);
        List<StateEntry> entries = TestStates.checkpointEntries(state, RULES);
        byte[] root = TestStates.normalRoot(state);
        Map<Integer, byte[]> first = new HashMap<>();
        Map<Integer, byte[]> second = new HashMap<>();
        CheckpointManifest manifest = Checkpoints.write(TestStates.IDENTITY, root, RULES, entries::forEach,
                index -> sink(first, index), 2_000);
        CheckpointManifest again = Checkpoints.write(TestStates.IDENTITY, root, RULES, entries::forEach,
                index -> sink(second, index), 2_000);
        assertThat(again.encode()).isEqualTo(manifest.encode());
        assertThat(manifest.parts().size()).isGreaterThan(3).isEqualTo(first.size());
        for (int i = 0; i < first.size(); i++) {
            assertThat(second.get(i)).isEqualTo(first.get(i));
            assertThat(ObjectDigest.of(first.get(i)).sameBytes(manifest.parts().get(i).digest())).isTrue();
        }
        assertThat(CheckpointManifest.decode(manifest.encode())).isEqualTo(manifest);

        PrehashedTrie trie = PrehashedTrie.inMemory();
        for (int i = 0; i < first.size(); i++) {
            Checkpoints.PartReader reader = Checkpoints.readPart(new ByteArrayInputStream(first.get(i)),
                    first.get(i).length, manifest, i);
            reader.forEachRemaining(trie::load);
            assertThat(reader.canonicalCut(i == first.size() - 1, 2_000)).isTrue();
            assertThat(reader.canonicalCut(i == first.size() - 1, 1_000_000)).isEqualTo(i == first.size() - 1);
        }
        assertThat(trie.rootHash()).isEqualTo(root);
        // a part read under another index, and a manifest with overlapping parts
        assertThatThrownBy(() -> Checkpoints.readPart(new ByteArrayInputStream(first.get(1)), first.get(1).length,
                manifest, 0)).isInstanceOf(IllegalArgumentException.class);
        List<CheckpointManifest.PartRef> parts = new ArrayList<>(manifest.parts());
        parts.set(1, parts.get(0));
        assertThatThrownBy(() -> new CheckpointManifest(TestStates.IDENTITY, root, RULES, manifest.entryCount(),
                parts)).isInstanceOf(IllegalArgumentException.class);
        // a checkpoint holds no deletes
        assertThatThrownBy(() -> Checkpoints.write(TestStates.IDENTITY, root, RULES,
                List.<StateEntry>of(new StateEntry.Delete(new byte[32]))::forEach, index -> sink(first, index)))
                .hasMessageContaining("deletes");
    }

    @Test
    void partsAreCutOnTheirWholeEncodedSizeHeadersIncluded() throws Exception {
        List<StateEntry> entries = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            byte[] path = TestStates.filled(i + 1);
            entries.add(new StateEntry.Redacted(path, TestStates.filled(99)));
        }
        byte[] root = TestStates.filled(50);
        long entry = entries.getFirst().encode().length;
        // The first entry alone stays under the target; with the part's headers it reaches it.
        long target = Checkpoints.partPrefixBytes(root, 0) + Checkpoints.uintHeadBytes(1) + entry;
        assertThat(entry).isLessThan(target);
        Map<Integer, byte[]> parts = new HashMap<>();
        CheckpointManifest manifest = Checkpoints.write(TestStates.IDENTITY, root, DisclosureRules.none(),
                entries::forEach, index -> sink(parts, index), target);
        assertThat(manifest.parts().getFirst().entryCount()).isEqualTo(1);
        assertThat(parts.get(0).length).isEqualTo(target);
        for (int i = 0; i < parts.size(); i++) {
            Checkpoints.PartReader reader = Checkpoints.readPart(new ByteArrayInputStream(parts.get(i)),
                    parts.get(i).length, manifest, i);
            reader.forEachRemaining(each -> { });
            assertThat(reader.canonicalCut(i == parts.size() - 1, target)).as("part " + i).isTrue();
            // Counting entries alone, the first part would be cut too early.
            if (i == 0) {
                assertThat(reader.canonicalCut(false, target + 1)).isFalse();
            }
        }
    }

    @Test
    void aSinkThatFailsMidPartHasItsStreamClosed() {
        List<StateEntry> entries = TestStates.checkpointEntries(TestStates.random(new Random(2), 50), RULES);
        boolean[] closed = {false};
        Checkpoints.PartSink failing = index -> new OutputStream() {
            private int written;

            @Override
            public void write(int b) throws IOException {
                if (++written > 200) {
                    throw new IOException("disk full");
                }
            }

            @Override
            public void close() {
                closed[0] = true;
            }
        };
        assertThatThrownBy(() -> Checkpoints.write(TestStates.IDENTITY, TestStates.filled(1), RULES,
                entries::forEach, failing)).hasRootCauseMessage("disk full");
        assertThat(closed[0]).isTrue();
    }

    @Test
    void pointerRoundTripsAndRefusesNonCanonicalForms() {
        ObjectDigest digest = ObjectDigest.of(new byte[]{1, 2, 3});
        PublicationPointerV1 pointer = PublicationPointerV1.of(digest, TestStates.filled(5), true)
                .withPreviousHash(TestStates.filled(6))
                .withBaseUrls(List.of("https://store.example/" + "x".repeat(100)))
                .withAttestation(new PublicationPointerV1.Attestation(TestStates.filled(7), TestStates.filled(8),
                        99, new byte[]{1, 2}));
        assertThat(PublicationPointerV1.decode(pointer.encode())).isEqualTo(pointer);
        assertThat(PublicationPointerV1.decodeAuxiliaryData(pointer.encodeAuxiliaryData())).isEqualTo(pointer);
        PublicationPointerV1 minimal = PublicationPointerV1.of(digest, new byte[32], false);
        assertThat(PublicationPointerV1.decode(minimal.encode())).isEqualTo(minimal);
        assertThat(minimal.previousHash()).isEmpty();

        byte[] withNull = CanonicalCborWriter.encode(w -> w.writeMapHeader(7).writeUint(0).writeUint(1)
                .writeUint(1).writeBytes(new byte[32]).writeUint(2).writeUint(3).writeUint(3).writeArrayHeader(0)
                .writeUint(4).writeArrayHeader(0).writeUint(5).writeBytes(new byte[32]).writeUint(6).writeNull());
        assertThatThrownBy(() -> PublicationPointerV1.decode(withNull)).isInstanceOf(IllegalArgumentException.class);
        byte[] unknownField = CanonicalCborWriter.encode(w -> w.writeMapHeader(7).writeUint(0).writeUint(1)
                .writeUint(1).writeBytes(new byte[32]).writeUint(2).writeUint(3).writeUint(3).writeArrayHeader(0)
                .writeUint(4).writeArrayHeader(0).writeUint(5).writeBytes(new byte[32]).writeUint(9).writeUint(1));
        assertThatThrownBy(() -> PublicationPointerV1.decode(unknownField)).hasMessageContaining("unknown");
        byte[] otherLabel = CanonicalCborWriter.encode(w -> w.writeMapHeader(2).writeUint(674).writeUint(0)
                .writeUint(7015).writeRaw(minimal.encode()));
        assertThatThrownBy(() -> PublicationPointerV1.decodeAuxiliaryData(otherLabel))
                .hasMessageContaining("7015");
        byte[] badSplit = CanonicalCborWriter.encode(w -> w.writeMapHeader(6).writeUint(0).writeUint(1)
                .writeUint(1).writeBytes(new byte[32]).writeUint(2).writeUint(3).writeUint(3).writeArrayHeader(0)
                .writeUint(4).writeArrayHeader(1).writeArrayHeader(2).writeText("a").writeText("b")
                .writeUint(5).writeBytes(new byte[32]));
        assertThatThrownBy(() -> PublicationPointerV1.decode(badSplit)).hasMessageContaining("split");
    }

    @Test
    void identityAndKeysArePinned() {
        PublicationIdentity identity = TestStates.IDENTITY;
        assertThat(PublicationIdentity.decode(identity.encode())).isEqualTo(identity);
        assertThat(identity.namespace()).isEqualTo(Blake2bUtil.blake2bHash256(identity.encode()));
        assertThat(PublicationKeys.changeSet(identity, TestStates.filled(1), TestStates.filled(2)))
                .startsWith("v1/" + identity.namespaceHex() + "/cs/0101").endsWith("0202.ysnap");
        assertThat(PublicationKeys.part(identity, TestStates.filled(3), 2)).endsWith("/part-2.ysnap");
        assertThat(PublicationKeys.manifest(identity, TestStates.filled(3))).endsWith("/manifest.ysnap");
        assertThatThrownBy(() -> new PublicationIdentity("", new byte[32], "a", "b", new byte[32]))
                .isInstanceOf(IllegalArgumentException.class);
        CanonicalCborReader reader = CanonicalCborReader.of(identity.encode());
        assertThat(PublicationIdentity.read(reader)).isEqualTo(identity);
        assertThat(Optional.of(identity)).isPresent();
    }

    private static byte[] rawChangeSet(DisclosureRules rules, long count,
                                       Consumer<CanonicalCborWriter> entries) {
        return rawChangeSet(rules, count, count, entries);
    }

    private static byte[] rawChangeSet(DisclosureRules rules, long count, long arrayCount,
                                       Consumer<CanonicalCborWriter> entries) {
        byte[] root = TestStates.filled(7);
        return CanonicalCborWriter.encode(w -> {
            w.writeArrayHeader(4).writeText(PublicationFormat.CHANGE_SET_TAG).writeUint(1).writeArrayHeader(5);
            TestStates.IDENTITY.write(w);
            w.writeBytes(root).writeBytes(root);
            rules.write(w);
            w.writeUint(count).writeArrayHeader(arrayCount);
            entries.accept(w);
        });
    }

    private static ByteArrayOutputStream sink(Map<Integer, byte[]> parts, int index) {
        return new ByteArrayOutputStream() {
            @Override
            public void close() {
                parts.put(index, toByteArray());
            }
        };
    }
}
