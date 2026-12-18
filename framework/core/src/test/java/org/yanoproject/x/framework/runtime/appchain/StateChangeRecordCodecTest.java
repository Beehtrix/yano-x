package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-076 D2, D3: the write record's format, its exact size, its parts and its digest. */
class StateChangeRecordCodecTest {

    @Test
    void aRecordRoundTripsInMapOrderWithItsExactSize() throws Exception {
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put("b", bytes("two"));
        writes.put("a", null);
        writes.put("c", new byte[0]);

        long size = StateChangeRecordCodec.encodedSize(writes(writes));
        // version + count, then (4 + key + tag [+ 4 + value]) per entry.
        assertThat(size).isEqualTo(5 + (4 + 1 + 1 + 4 + 3) + (4 + 1 + 1) + (4 + 1 + 1 + 4));
        List<byte[]> parts = encode(writes(writes), size);

        assertThat(parts).singleElement().satisfies(part -> {
            assertThat(part).hasSize((int) size);
            assertThat(HexFormat.of().formatHex(part)).isEqualTo("01" + "00000003"
                    + "00000001" + "62" + "01" + "00000003" + "74776f"
                    + "00000001" + "61" + "00"
                    + "00000001" + "63" + "01" + "00000000");
        });
        List<StateChangeRecordCodec.Entry> decoded = StateChangeRecordCodec.decode(parts);
        assertThat(decoded).extracting(entry -> new String(entry.key(), StandardCharsets.UTF_8))
                .containsExactly("b", "a", "c");
        assertThat(decoded.get(0).value()).isEqualTo(bytes("two"));
        assertThat(decoded.get(1).delete()).isTrue();
        assertThat(decoded.get(2).value()).isEmpty();
    }

    @Test
    void anEmptyRecordIsItsHeader() throws Exception {
        long size = StateChangeRecordCodec.encodedSize(writes(Map.of()));
        assertThat(size).isEqualTo(5);
        assertThat(StateChangeRecordCodec.decode(encode(writes(Map.of()), size))).isEmpty();
    }

    /** Every part but the last is exactly 4 MiB; a part boundary may fall inside an entry. */
    @Test
    void aLargeRecordIsSplitIntoFourMebibyteParts() throws Exception {
        Random random = new Random(76);
        Map<String, byte[]> writes = new LinkedHashMap<>();
        for (int index = 0; index < 9; index++) {
            byte[] value = new byte[1_000_000 + index];
            random.nextBytes(value);
            writes.put("key-" + index, value);
        }
        long size = StateChangeRecordCodec.encodedSize(writes(writes));
        List<byte[]> parts = encode(writes(writes), size);

        assertThat(parts).hasSize(StateChangeRecordCodec.partCount(size)).hasSize(3);
        assertThat(parts.get(0)).hasSize(StateChangeRecordCodec.PART_BYTES);
        assertThat(parts.get(1)).hasSize(StateChangeRecordCodec.PART_BYTES);
        assertThat(parts.get(2)).hasSize((int) (size - 2L * StateChangeRecordCodec.PART_BYTES));
        List<StateChangeRecordCodec.Entry> decoded = StateChangeRecordCodec.decode(parts);
        assertThat(decoded).hasSize(9);
        for (int index = 0; index < 9; index++) {
            assertThat(decoded.get(index).value()).isEqualTo(writes.get("key-" + index));
        }
    }

    /** A multi-part record decodes without a joined copy of its parts: it allocates about its entries' bytes only. */
    @Test
    void decodingAMultiPartRecordAllocatesNoJoinedCopy() throws Exception {
        Random random = new Random(77);
        Map<String, byte[]> writes = new LinkedHashMap<>();
        for (int index = 0; index < 12; index++) {
            byte[] value = new byte[1 << 20];
            random.nextBytes(value);
            writes.put("key-" + index, value);
        }
        long size = StateChangeRecordCodec.encodedSize(writes(writes));
        List<byte[]> parts = encode(writes(writes), size);
        assertThat(parts).hasSizeGreaterThan(1);
        StateChangeRecordCodec.decode(parts);
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        List<StateChangeRecordCodec.Entry> decoded = StateChangeRecordCodec.decode(parts);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(decoded).hasSize(12);
        // The entries' values are the record's size; a joined copy would double it.
        assertThat(allocated).isLessThan(size + size / 4);
    }

    @Test
    void aRecordOfExactlyOnePartIsOnePart() throws Exception {
        // 5 header + 4 + 1 key + 1 tag + 4 + value = 4 MiB.
        byte[] value = new byte[StateChangeRecordCodec.PART_BYTES - 15];
        Map<String, byte[]> writes = Map.of("k", value);
        long size = StateChangeRecordCodec.encodedSize(writes(writes));
        assertThat(size).isEqualTo(StateChangeRecordCodec.PART_BYTES);
        assertThat(encode(writes(writes), size)).singleElement()
                .satisfies(part -> assertThat(part).hasSize(StateChangeRecordCodec.PART_BYTES));
    }

    @Test
    void encodingRefusesAWrongSizeAndDecodingRefusesBadBytes() {
        Map<String, byte[]> writes = Map.of("k", bytes("v"));
        long size = StateChangeRecordCodec.encodedSize(writes(writes));
        assertThatThrownBy(() -> StateChangeRecordCodec.encode(writes(writes),
                new StateChangeRecordCodec.Size(size + 1, 1), (part, bytes, length) -> { }))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> StateChangeRecordCodec.decode(List.of(new byte[]{2, 0, 0, 0, 0})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StateChangeRecordCodec.decode(List.of(new byte[]{1, 0, 0, 0, 0, 9})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StateChangeRecordCodec.decode(List.of(
                new byte[]{1, 0, 0, 0, 1, 0, 0, 0, 1, 'k', 7}))).isInstanceOf(IllegalArgumentException.class);
        // A length past the record's end, read across two parts.
        assertThatThrownBy(() -> StateChangeRecordCodec.decode(List.of(new byte[]{1, 0, 0}, new byte[]{0, 1, 0, 0},
                new byte[]{0, 9, 'k'}))).isInstanceOf(IllegalArgumentException.class);
    }

    /** D2: the digest is over the entries in key order, so it does not depend on the map's order. */
    @Test
    void theDigestIsCanonicalInKeyOrder() {
        List<StateChangeRecordCodec.Entry> forward = List.of(
                new StateChangeRecordCodec.Entry(bytes("a"), bytes("1")),
                new StateChangeRecordCodec.Entry(new byte[]{(byte) 0x80}, null),
                new StateChangeRecordCodec.Entry(bytes("b"), new byte[300]));
        List<StateChangeRecordCodec.Entry> reversed = new ArrayList<>(forward);
        java.util.Collections.reverse(reversed);

        byte[] digest = StateChangeRecordCodec.digest(forward);
        assertThat(digest).hasSize(32).isEqualTo(StateChangeRecordCodec.digest(reversed));
        assertThat(StateChangeRecordCodec.digest(List.of(
                new StateChangeRecordCodec.Entry(bytes("a"), bytes("2")),
                forward.get(1), forward.get(2)))).isNotEqualTo(digest);
        // A delete and an empty value differ.
        assertThat(StateChangeRecordCodec.digest(List.of(new StateChangeRecordCodec.Entry(bytes("a"), null))))
                .isNotEqualTo(StateChangeRecordCodec.digest(List.of(
                        new StateChangeRecordCodec.Entry(bytes("a"), new byte[0]))));
        // [[h'61', h'31']] in canonical CBOR: 81 82 41 61 41 31.
        assertThat(StateChangeRecordCodec.digest(List.of(new StateChangeRecordCodec.Entry(bytes("a"), bytes("1")))))
                .isEqualTo(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                        HexFormat.of().parseHex("818241614131")));
    }

    @Test
    void queueKeysAreHeightThenPartBigEndian() {
        byte[] key = StateChangeRecordCodec.key(0x0102030405060708L, 9);
        assertThat(HexFormat.of().formatHex(key)).isEqualTo("0102030405060708" + "00000009");
        assertThat(StateChangeRecordCodec.height(key)).isEqualTo(0x0102030405060708L);
        assertThat(StateChangeRecordCodec.part(key)).isEqualTo(9);
        assertThat(Arrays.compareUnsigned(StateChangeRecordCodec.key(1, 5), StateChangeRecordCodec.key(2, 0)))
                .isNegative();
    }

    static StateChangeRecordCodec.Writes writes(Map<String, byte[]> writes) {
        return visitor -> writes.forEach((key, value) -> visitor.accept(bytes(key), value));
    }

    static List<byte[]> encode(StateChangeRecordCodec.Writes writes, long size) throws Exception {
        StateChangeRecordCodec.Size measured = StateChangeRecordCodec.measure(writes);
        assertThat(measured.bytes()).isEqualTo(size);
        List<byte[]> parts = new ArrayList<>();
        int count = StateChangeRecordCodec.encode(writes, measured, (part, bytes, length) -> {
            assertThat(part).isEqualTo(parts.size());
            parts.add(Arrays.copyOf(bytes, length));
        });
        assertThat(count).isEqualTo(parts.size());
        return parts;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
