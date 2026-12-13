package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-059 M4a: the committed forced-withdrawal vectors equal the implementation and round-trip byte for byte, the
 * datum decoder accepts exactly what the inbox script's well-formedness check accepts, and the claim codec is strict.
 */
class ForcedVectorTest {
    private static final String BASE = "/META-INF/yano/contracts/asset-gateway/v1/";
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void committedVectorsMatchTheImplementation() throws IOException {
        Properties committed = load();
        Map<String, String> committedMap = new LinkedHashMap<>();
        committed.stringPropertyNames().forEach(name -> committedMap.put(name, committed.getProperty(name)));
        assertThat(committedMap).isEqualTo(ForcedVectorGenerator.vectors());
    }

    @Test
    void committedClaimsRoundTripAndTheDatumsDecodeToTheirRequests() throws IOException {
        Properties committed = load();
        for (String name : committed.stringPropertyNames()) {
            byte[] bytes = HEX.parseHex(committed.getProperty(name));
            if (name.startsWith("claim.")) {
                assertThat(ForcedWithdrawalObservationV1.decode(bytes).encode()).as(name).isEqualTo(bytes);
            }
        }
        ForcedWithdrawalObservationV1 exact = ForcedWithdrawalObservationV1.decode(
                HEX.parseHex(committed.getProperty("claim.forced-request")));
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(committed.getProperty("datum.forced-exact"))))
                .isEqualTo(exact.request());
        assertThat(exact.request().orElseThrow().amount()).contains(BigInteger.valueOf(40));
        ForcedWithdrawalObservationV1 all = ForcedWithdrawalObservationV1.decode(
                HEX.parseHex(committed.getProperty("claim.forced-request-all")));
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(committed.getProperty("datum.forced-all"))))
                .isEqualTo(all.request());
        assertThat(all.request().orElseThrow().all()).isTrue();
        assertThat(ForcedWithdrawalObservationV1.decode(HEX.parseHex(committed.getProperty("claim.forced-malformed")))
                .request()).isEmpty();
        ForcedWithdrawalObservationV1 burn = ForcedWithdrawalObservationV1.decode(
                HEX.parseHex(committed.getProperty("claim.forced-burn")));
        assertThat(burn.kind()).isEqualTo(ForcedWithdrawalObservationV1.Kind.BURN);
        assertThat(burn.requestId().hex()).isEqualTo(committed.getProperty("id.forced-request"));
    }

    @Test
    void theDatumDecoderRefusesWhatTheInboxScriptRefuses() {
        byte[] account = new byte[28];
        byte[] requester = new byte[28];
        Hash32 vault = Hash32.of(new byte[32]);
        byte[] recipient = HEX.parseHex(ForcedVectorGenerator.RECIPIENT);
        // Accepted at the bounds: an exact amount of 2^64 - 1 and a 128-byte recipient.
        assertThat(ForcedWithdrawalDatumV1.decode(ForcedVectorGenerator.datum(account, vault,
                Optional.of(Quantities.MAX_U64), new byte[128], requester, 0))).isPresent();
        String good = HEX.formatHex(ForcedVectorGenerator.datum(account, vault, Optional.of(BigInteger.ONE),
                recipient, requester, 5));
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good))).isPresent();
        // An exact amount of 0 is neither exact (1 .. 2^64 - 1) nor ALL.
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good.replace("d8799f01ff", "d8799f00ff")))).isEmpty();
        // ALL with a field, an amount constructor 2, a wrong outer constructor, a short account, an empty recipient.
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good.replace("d8799f01ff", "d87a9f01ff")))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good.replace("d8799f01ff", "d87b80")))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex("d87a" + good.substring(4)))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(ForcedVectorGenerator.datum(new byte[27], vault,
                Optional.of(BigInteger.ONE), recipient, requester, 5))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(ForcedVectorGenerator.datum(account, vault,
                Optional.of(BigInteger.ONE), new byte[0], requester, 5))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(ForcedVectorGenerator.datum(account, vault,
                Optional.of(BigInteger.ONE), new byte[129], requester, 5))).isEmpty();
        // A seventh field, trailing bytes, nothing at all.
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good.substring(0, good.length() - 2) + "00ff")))
                .isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good + "00"))).isEmpty();
        assertThat(ForcedWithdrawalDatumV1.decode(null)).isEmpty();
        // The general constructor form (102 [0, fields]) is the same Data, so it is accepted like the compact one.
        String general = "d86682009f" + good.substring(6);
        assertThat(ForcedWithdrawalDatumV1.decode(HEX.parseHex(general)))
                .isEqualTo(ForcedWithdrawalDatumV1.decode(HEX.parseHex(good)));
    }

    @Test
    void theClaimCodecIsStrict() {
        Hash32 id = Hash32.of(new byte[32]);
        ForcedWithdrawalObservationV1 burn = ForcedWithdrawalObservationV1.burn(id, id, 3, 9, id, id);
        assertThat(ForcedWithdrawalObservationV1.decode(burn.encode())).isEqualTo(burn);
        String hex = HEX.formatHex(burn.encode());
        // A third kind, another version, a request on a burn.
        assertThatThrownBy(() -> ForcedWithdrawalObservationV1.decode(HEX.parseHex(
                hex.replaceFirst("890101", "890102")))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ForcedWithdrawalObservationV1.decode(HEX.parseHex(hex.replaceFirst("8901", "8902"))))
                .isInstanceOf(IllegalArgumentException.class);
        ForcedWithdrawalDatumV1 datum = new ForcedWithdrawalDatumV1(new byte[28], id, Optional.empty(), new byte[1],
                new byte[28], 0);
        assertThatThrownBy(() -> new ForcedWithdrawalObservationV1(ForcedWithdrawalObservationV1.Kind.BURN, id, id,
                0, 0, id, id, Optional.of(datum))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForcedWithdrawalDatumV1(new byte[28], id, Optional.of(BigInteger.ZERO),
                new byte[1], new byte[28], 0)).isInstanceOf(IllegalArgumentException.class);
    }

    private Properties load() throws IOException {
        Properties properties = new Properties();
        try (InputStream in = getClass().getResourceAsStream(BASE + "forced-vectors.properties")) {
            assertThat(in).isNotNull();
            properties.load(in);
        }
        return properties;
    }
}
