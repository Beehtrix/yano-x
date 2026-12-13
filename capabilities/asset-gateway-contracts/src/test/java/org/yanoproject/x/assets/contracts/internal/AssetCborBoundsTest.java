package org.yanoproject.x.assets.contracts.internal;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** Declared CBOR lengths are checked against the remaining input before any contract value is decoded. */
class AssetCborBoundsTest {
    static byte[] hex(String value) {
        return HexFormat.of().parseHex(value.replace(" ", ""));
    }

    @Test
    void aDeclaredLengthBeyondTheInputIsRefusedAtTopLevelAndNested() {
        List<String> headers = List.of("5a 7fffffff 00", "5b 4000000000000000 00", "7a 7fffffff 61",
                "9a 7fffffff 00", "9b 4000000000000000 00", "ba 7fffffff 00 00");
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (String header : headers) {
                for (String input : List.of(header, "84 01 00 " + header + " 40", "82 81 " + header + " 01")) {
                    assertThatThrownBy(() -> AssetCbor.decodeArray(hex(input))).as(input)
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageStartingWith("invalid asset-gateway contract value");
                    assertThatThrownBy(() -> AssetCbor.requireDeclaredLengthsWithin(hex(input))).as(input)
                            .isInstanceOf(IllegalArgumentException.class);
                }
            }
        });
    }

    @Test
    void contractValuesStillDecode() {
        byte[] value = AssetCbor.encode(new co.nstant.in.cbor.model.Array().add(AssetCbor.uint(1))
                .add(AssetCbor.bstr(new byte[] {1, 2, 3})).add(new co.nstant.in.cbor.model.Array()));
        AssetCbor.requireDeclaredLengthsWithin(value);
        assertThat(AssetCbor.decodeArray(value, 3).getDataItems()).hasSize(3);
        // Eight levels are the contracts' bound; a ninth is refused before decoding.
        byte[] eight = hex("81818181818181 80");
        AssetCbor.requireDeclaredLengthsWithin(eight);
        assertThatThrownBy(() -> AssetCbor.requireDeclaredLengthsWithin(hex("8181818181818181 80")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AssetCbor.requireDeclaredLengthsWithin(hex("80 00")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
