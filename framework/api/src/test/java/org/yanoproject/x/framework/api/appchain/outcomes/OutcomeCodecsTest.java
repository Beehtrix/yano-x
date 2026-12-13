package org.yanoproject.x.framework.api.appchain.outcomes;

import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutcomeCodecsTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void recordHasAPinnedEncoding() {
        OutcomeRecordV1 record = new OutcomeRecordV1(7, 1, "asset-payments", new byte[]{1, 2}, new byte[]{9});
        assertThat(HEX.formatHex(record.encode()))
                .isEqualTo("8507016e61737365742d7061796d656e7473420102" + "4109");
        assertThat(OutcomeRecordV1.decode(record.encode())).isEqualTo(record);
    }

    @Test
    void recordsRoundTripRandomly() {
        Random random = new Random(1);
        for (int i = 0; i < 500; i++) {
            byte[] key = new byte[1 + random.nextInt(64)];
            byte[] body = new byte[random.nextInt(300)];
            random.nextBytes(key);
            random.nextBytes(body);
            OutcomeRecordV1 record = new OutcomeRecordV1(1 + random.nextInt(1 << 30), random.nextInt(1000),
                    "c" + random.nextInt(99), key, body);
            assertThat(OutcomeRecordV1.decode(record.encode())).isEqualTo(record);
        }
    }

    @Test
    void recordDecodeRefusesNonCanonicalAndOutOfBounds() {
        byte[] valid = new OutcomeRecordV1(7, 1, "s", new byte[]{1}, new byte[0]).encode();
        byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        assertThatThrownBy(() -> OutcomeRecordV1.decode(trailing)).isInstanceOf(IllegalArgumentException.class);
        // height 7 as a two-byte head
        byte[] nonMinimal = HEX.parseHex("85180701617340" + "40");
        assertThatThrownBy(() -> OutcomeRecordV1.decode(nonMinimal)).isInstanceOf(IllegalArgumentException.class);
        byte[] longKey = CanonicalCborWriter.encode(w -> w.writeArrayHeader(5).writeUint(1).writeUint(0)
                .writeText("s").writeBytes(new byte[65]).writeBytes(new byte[0]));
        assertThatThrownBy(() -> OutcomeRecordV1.decode(longKey)).isInstanceOf(IllegalArgumentException.class);
        byte[] zeroHeight = CanonicalCborWriter.encode(w -> w.writeArrayHeader(5).writeUint(0).writeUint(0)
                .writeText("s").writeBytes(new byte[]{1}).writeBytes(new byte[0]));
        assertThatThrownBy(() -> OutcomeRecordV1.decode(zeroHeight)).isInstanceOf(IllegalArgumentException.class);
        byte[] emptyKey = CanonicalCborWriter.encode(w -> w.writeArrayHeader(5).writeUint(1).writeUint(0)
                .writeText("s").writeBytes(new byte[0]).writeBytes(new byte[0]));
        assertThatThrownBy(() -> OutcomeRecordV1.decode(emptyKey)).isInstanceOf(IllegalArgumentException.class);
        byte[] fourFields = CanonicalCborWriter.encode(w -> w.writeArrayHeader(4).writeUint(1).writeUint(0)
                .writeText("s").writeBytes(new byte[0]));
        assertThatThrownBy(() -> OutcomeRecordV1.decode(fourFields)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutcomeRecordV1(1, 0, "s", new byte[]{1},
                new byte[OutcomeKeys.MAX_BODY_BYTES + 1])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutcomeRecordV1(1, 0, "x".repeat(129), new byte[]{1}, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootLeafRoundTripsAndRefusesBadShapes() {
        OutcomeRootV1 leaf = new OutcomeRootV1(new byte[32], 3, 1_700_000_000_000L);
        assertThat(OutcomeRootV1.decode(leaf.encode())).isEqualTo(leaf);
        assertThat(HEX.formatHex(leaf.encode())).startsWith("835820");
        byte[] zeroCount = CanonicalCborWriter.encode(w -> w.writeArrayHeader(3).writeBytes(new byte[32])
                .writeUint(0).writeUint(1));
        assertThatThrownBy(() -> OutcomeRootV1.decode(zeroCount)).isInstanceOf(IllegalArgumentException.class);
        byte[] shortRoot = CanonicalCborWriter.encode(w -> w.writeArrayHeader(3).writeBytes(new byte[31])
                .writeUint(1).writeUint(1));
        assertThatThrownBy(() -> OutcomeRootV1.decode(shortRoot)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keysAreReservedAndParseable() {
        assertThat(OutcomeKeys.isReserved("~ox/anything".getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(OutcomeKeys.isReserved("~fx/root".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(OutcomeKeys.isReserved("~ox".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(OutcomeKeys.heightOfRootKey(OutcomeKeys.rootKey(42)).getAsLong()).isEqualTo(42);
        assertThat(OutcomeKeys.heightOfRootKey(OutcomeKeys.queueKey(42))).isEmpty();
        assertThat(OutcomeKeys.isReserved(OutcomeKeys.queueMetaKey())).isTrue();
        byte[] prefix = OutcomeKeys.reservedPrefix();
        prefix[0] = 0;
        assertThat(OutcomeKeys.reservedPrefix()).as("a defensive copy").startsWith((byte) '~');
    }

    @Test
    void bufferStampsSourceAndOrdinalAndEnforcesBounds() {
        OutcomeBuffer buffer = new OutcomeBuffer(5);
        buffer.emitter("a").emit(new byte[]{1}, new byte[]{2});
        buffer.emitter("b").emit(new byte[]{2}, new byte[0]);
        assertThatThrownBy(() -> buffer.emitter("b").emit(new byte[0], new byte[0]))
                .as("an empty key could never be looked up").isInstanceOf(IllegalArgumentException.class);
        assertThat(buffer.records()).extracting(OutcomeRecordV1::source, OutcomeRecordV1::ordinal,
                OutcomeRecordV1::height).containsExactly(
                Tuple.tuple("a", 0, 5L), Tuple.tuple("b", 1, 5L));
        assertThatThrownBy(() -> buffer.emitter("a").emit(new byte[65], new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> buffer.emitter("")).isInstanceOf(IllegalArgumentException.class);
        assertThat(buffer.size()).isEqualTo(2);
    }
}
