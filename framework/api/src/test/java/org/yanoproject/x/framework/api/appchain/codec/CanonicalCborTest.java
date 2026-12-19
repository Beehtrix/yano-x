package org.yanoproject.x.framework.api.appchain.codec;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.HexFormat;
import java.util.Random;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CanonicalCborTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void writesShortestHeads() {
        assertThat(hex(w -> w.writeUint(0))).isEqualTo("00");
        assertThat(hex(w -> w.writeUint(23))).isEqualTo("17");
        assertThat(hex(w -> w.writeUint(24))).isEqualTo("1818");
        assertThat(hex(w -> w.writeUint(255))).isEqualTo("18ff");
        assertThat(hex(w -> w.writeUint(256))).isEqualTo("190100");
        assertThat(hex(w -> w.writeUint(65_536))).isEqualTo("1a00010000");
        assertThat(hex(w -> w.writeUint(4_294_967_296L))).isEqualTo("1b0000000100000000");
        assertThat(hex(w -> w.writeBytes(new byte[]{1, 2}))).isEqualTo("420102");
        assertThat(hex(w -> w.writeText("a"))).isEqualTo("6161");
        assertThat(hex(w -> w.writeArrayHeader(2).writeNull().writeMapHeader(0))).isEqualTo("82f6a0");
    }

    @Test
    void roundTripsRandomUnsignedIntegers() {
        Random random = new Random(7);
        for (int i = 0; i < 2_000; i++) {
            long value = (random.nextLong() >>> 1) >>> random.nextInt(63);
            byte[] encoded = CanonicalCborWriter.encode(w -> w.writeUint(value));
            CanonicalCborReader reader = CanonicalCborReader.of(encoded);
            assertThat(reader.readUint()).isEqualTo(value);
            reader.requireEnd();
        }
    }

    @Test
    void refusesNonMinimalHeads() {
        for (String hex : new String[]{"1800", "1817", "190001", "1900ff", "1a0000ffff", "1b00000000ffffffff"}) {
            assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex(hex)).readUint())
                    .as(hex).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-minimal");
        }
    }

    @Test
    void refusesIndefiniteReservedTagsFloatsAndWrongTypes() {
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("9f00ff")).readArrayHeader())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("1c")).readUint())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("c240")).readBytes(0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("f93c00")).readNull())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("6161")).readBytes(0, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("1bffffffffffffffff")).readUint())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesInvalidUtf8OversizeTruncationAndTrailingBytes() {
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("62c328")).readText(0, 8))
                .hasMessageContaining("UTF-8");
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("43010203")).readBytes(0, 2))
                .hasMessageContaining("outside");
        assertThatThrownBy(() -> CanonicalCborReader.of(HEX.parseHex("430102")).readBytes(0, 8))
                .isInstanceOf(IllegalArgumentException.class);
        CanonicalCborReader trailing = CanonicalCborReader.of(HEX.parseHex("0000"));
        trailing.readUint();
        assertThatThrownBy(trailing::requireEnd).hasMessageContaining("trailing");
    }

    @Test
    void enforcesTheByteBudgetOnAStream() {
        byte[] encoded = HEX.parseHex("4401020304");
        CanonicalCborReader reader = new CanonicalCborReader(new ByteArrayInputStream(encoded), 3);
        assertThatThrownBy(() -> reader.readBytes(0, 8)).hasMessageContaining("budget");
    }

    @Test
    void trailingBytesPastAnExhaustedBudgetAreRefused() {
        byte[] encoded = HEX.parseHex("4201020304");
        CanonicalCborReader reader = new CanonicalCborReader(new ByteArrayInputStream(encoded), 3);
        reader.readBytes(2, 2);
        assertThatThrownBy(reader::requireEnd).hasMessageContaining("trailing");
        CanonicalCborReader exact = new CanonicalCborReader(new ByteArrayInputStream(HEX.parseHex("420102")), 3);
        exact.readBytes(2, 2);
        exact.requireEnd();
    }

    @Test
    void reportsItsLogicalPosition() {
        CanonicalCborReader reader = CanonicalCborReader.of(HEX.parseHex("8201420102"));
        reader.expectArray(2);
        assertThat(reader.position()).isEqualTo(1);
        reader.readUint();
        reader.readBytes(2, 2);
        assertThat(reader.position()).isEqualTo(5);
        reader.requireEnd();
    }

    @Test
    void refusesUnpairedSurrogatesOnWrite() {
        assertThatThrownBy(() -> CanonicalCborWriter.encode(w -> w.writeText("\ud800")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborWriter.encode(w -> w.writeUint(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String hex(Consumer<CanonicalCborWriter> body) {
        return HEX.formatHex(CanonicalCborWriter.encode(body));
    }
}
