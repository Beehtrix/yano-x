package org.yanoproject.x.proofs.cbor;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class CborBoundsTest {
    static byte[] hex(String value) {
        return HexFormat.of().parseHex(value.replace(" ", ""));
    }

    /** Headers that declare far more than the few bytes that follow: 2^31-1 (four-byte) and 2^62 (eight-byte). */
    static final List<String> HUGE = List.of(
            "5a 7fffffff 00",              // byte string
            "5b 4000000000000000 00",      // byte string, eight-byte length
            "7a 7fffffff 61",              // text string
            "9a 7fffffff 00",              // array
            "9b 4000000000000000 00",      // array, eight-byte count
            "ba 7fffffff 00 00",           // map
            "bb 4000000000000000 00 00",   // map, eight-byte count
            "5f 5a 7fffffff 00 ff",        // a chunk of an indefinite byte string
            "c2 5a 7fffffff 00");          // a tagged byte string

    @Test
    void aDeclaredLengthBeyondTheInputIsRefusedAtTopLevelAndNested() {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (String header : HUGE) {
                for (String input : List.of(header, "82 01 " + header, "a1 01 81 " + header)) {
                    assertThatThrownBy(() -> CborBounds.requireWithin(hex(input))).as(input)
                            .isInstanceOf(IllegalArgumentException.class);
                }
            }
        });
    }

    @Test
    void wellFormedValuesPass() {
        for (String input : List.of("00", "1b ffffffffffffffff", "20", "43 010203", "63 616263", "80", "a0",
                "83 01 82 02 03 a1 61 61 f5", "5f 41 01 42 0203 ff", "7f 61 61 ff", "9f 01 02 ff",
                "bf 61 61 01 ff", "c2 41 01", "f9 3c00", "fb 3ff0000000000000", "f6", "01 02")) {
            assertThatCode(() -> CborBounds.requireWithin(hex(input))).as(input).doesNotThrowAnyException();
        }
    }

    @Test
    void truncationsBreaksAndReservedHeadersAreRefused() {
        for (String input : List.of("18", "19 01", "82 01", "9f 01", "ff", "1c", "5f 61 61 ff", "5f 5f ff ff",
                "1f", "df")) {
            assertThatThrownBy(() -> CborBounds.requireWithin(hex(input))).as(input)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void nestingAndItemCountAreBounded() {
        byte[] deep = new byte[200];
        java.util.Arrays.fill(deep, (byte) 0x81);
        deep[deep.length - 1] = 0x00;
        assertThatThrownBy(() -> CborBounds.requireWithin(deep)).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> CborBounds.requireWithin(deep, 200, 1_000)).doesNotThrowAnyException();
        byte[] wide = new byte[1 + 2 + 300];
        wide[0] = (byte) 0x99;
        wide[1] = 0x01;
        wide[2] = 0x2c;
        assertThatCode(() -> CborBounds.requireWithin(wide)).doesNotThrowAnyException();
        assertThatThrownBy(() -> CborBounds.requireWithin(wide, 8, 300)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Z7: an indefinite map holds whole key and value pairs. */
    @Test
    void anIndefiniteMapKeyWithoutAValueIsRefused() {
        assertThatThrownBy(() -> CborBounds.requireWithin(hex("bf 00 ff")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CborBounds.requireWithin(hex("bf 01 02 03 ff")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> CborBounds.requireWithin(hex("bf 00 01 ff"))).doesNotThrowAnyException();
        assertThatCode(() -> CborBounds.requireWithin(hex("bf 00 bf 01 02 ff ff"))).doesNotThrowAnyException();
        assertThatCode(() -> CborBounds.requireWithin(hex("bf ff"))).doesNotThrowAnyException();
    }

    /** Z8: a two-byte simple value is at least 32 (RFC 8949 §3.3). */
    @Test
    void aTwoByteSimpleValueBelowThirtyTwoIsRefused() {
        for (String input : List.of("f8 00", "f8 13", "f8 1f")) {
            assertThatThrownBy(() -> CborBounds.requireWithin(hex(input))).as(input)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatCode(() -> CborBounds.requireWithin(hex("f8 20"))).doesNotThrowAnyException();
        assertThatCode(() -> CborBounds.requireWithin(hex("f8 ff"))).doesNotThrowAnyException();
    }

    /** Z9: the frame stack grows as nesting is met, so any depth bound up to Integer.MAX_VALUE is usable. */
    @Test
    void anyDepthBoundIsUsable() {
        byte[] deep = new byte[5_001];
        java.util.Arrays.fill(deep, (byte) 0x81);
        deep[deep.length - 1] = 0x00;
        assertThatCode(() -> CborBounds.requireWithin(deep, Integer.MAX_VALUE, Integer.MAX_VALUE))
                .doesNotThrowAnyException();
        assertThatCode(() -> CborBounds.requireWithin(hex("00"), Integer.MAX_VALUE, Integer.MAX_VALUE))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> CborBounds.requireWithin(deep, 4_999, Integer.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * General Cardano data: nesting and item count are bounded by the input's own size, so nothing a decoder would
     * decode is refused, while a declared length the input cannot hold still is (Z2 step 1, Z6).
     */
    @Test
    void theInputSizeBoundRefusesOnlyDeclaredLengthsTheInputCannotHold() {
        byte[] deep = new byte[201];
        java.util.Arrays.fill(deep, (byte) 0x81);
        deep[deep.length - 1] = 0x00;
        assertThatThrownBy(() -> CborBounds.requireWithin(deep)).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> CborBounds.requireWithinInputSize(deep)).doesNotThrowAnyException();
        int count = CborBounds.DEFAULT_MAX_ITEMS + 1;
        byte[] wide = new byte[5 + count];
        wide[0] = (byte) 0x9a;
        wide[1] = (byte) (count >>> 24);
        wide[2] = (byte) (count >>> 16);
        wide[3] = (byte) (count >>> 8);
        wide[4] = (byte) count;
        assertThatThrownBy(() -> CborBounds.requireWithin(wide)).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> CborBounds.requireWithinInputSize(wide)).doesNotThrowAnyException();
        for (String header : HUGE) {
            assertThatThrownBy(() -> CborBounds.requireWithinInputSize(hex("82 01 " + header))).as(header)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
