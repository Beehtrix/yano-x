package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-065 OV1: the committed open-vault vectors equal the implementation and round-trip byte for byte. */
class OpenVaultVectorTest {
    private static final String BASE = "/META-INF/yano/contracts/asset-gateway/v1/";

    @Test
    void committedVectorsMatchTheImplementation() throws IOException {
        Properties committed = load();
        Map<String, String> committedMap = new LinkedHashMap<>();
        committed.stringPropertyNames().forEach(name -> committedMap.put(name, committed.getProperty(name)));
        assertThat(committedMap).isEqualTo(OpenVaultVectorGenerator.vectors());
    }

    @Test
    void committedCodecsRoundTripByteForByte() throws IOException {
        Properties committed = load();
        HexFormat hex = HexFormat.of();
        for (String name : committed.stringPropertyNames()) {
            byte[] bytes = hex.parseHex(committed.getProperty(name));
            if (name.startsWith("claim.open-payout") || name.startsWith("claim.open-balance-exit")
                    || name.startsWith("claim.open-sweep")) {
                assertThat(PayoutClaimV1.decode(bytes).encode()).as(name).isEqualTo(bytes);
                assertThat(PayoutClaimV1.decode(bytes).openVault()).as(name).isTrue();
            } else if (name.startsWith("claim.exit-mode")) {
                assertThat(ExitModeObservationV1.decode(bytes).encode()).as(name).isEqualTo(bytes);
            } else if (name.startsWith("claim.")) {
                assertThat(OpenDepositClaimV1.decode(bytes).encode()).as(name).isEqualTo(bytes);
            } else if (name.startsWith("record.")) {
                assertThat(DepositRecordV1.decode(bytes).encode()).as(name).isEqualTo(bytes);
            } else if (name.equals("datum.lane-top-up")) {
                assertThat(LaneTopUpV1.decode(bytes).orElseThrow().encode()).as(name).isEqualTo(bytes);
                assertThat(VaultOutputShape.classifyOpen(bytes)).isEqualTo(VaultOutputShape.LANE_TOP_UP);
            } else if (name.startsWith("datum.lane-continuation")) {
                assertThat(LaneContinuationV1.decode(bytes).orElseThrow().encode()).as(name).isEqualTo(bytes);
                assertThat(VaultOutputShape.classifyOpen(bytes)).isEqualTo(VaultOutputShape.LANE_CONTINUATION);
            }
        }
    }

    private Properties load() throws IOException {
        Properties properties = new Properties();
        try (InputStream in = getClass().getResourceAsStream(BASE + "open-vault-vectors.properties")) {
            assertThat(in).isNotNull();
            properties.load(in);
        }
        return properties;
    }
}
