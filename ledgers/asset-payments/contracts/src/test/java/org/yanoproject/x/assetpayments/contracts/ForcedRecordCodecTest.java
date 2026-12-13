package org.yanoproject.x.assetpayments.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedReason;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ForcedRecordV1;
import org.yanoproject.x.assets.contracts.Hash32;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 D8g R3, ADR-065 D18: {@code ap/forced/<RequestId>} and its record. */
class ForcedRecordCodecTest {
    static final Hash32 ID = OpenVaultLedgerCodecsTest.id(0x91);

    @Test
    void theKeyIsTheScriptsForcedKeyPrefixAndTheRequestId() {
        assertThat(new String(AssetPaymentsContract.forcedKeyPrefix(), StandardCharsets.US_ASCII))
                .isEqualTo("ap/forced/");
        assertThat(HexFormat.of().formatHex(AssetPaymentsContract.forcedKey(ID)))
                .isEqualTo(HexFormat.of().formatHex("ap/forced/".getBytes(StandardCharsets.US_ASCII)) + ID.hex());
    }

    @Test
    void everyOutcomeAndReasonRoundTrips() {
        assertThat(ForcedRecordV1.decode(ForcedRecordV1.reserved(ID, 3).encode())).isEqualTo(
                ForcedRecordV1.reserved(ID, 3));
        assertThat(ForcedRecordV1.decode(ForcedRecordV1.released(ID, 4).encode())).isEqualTo(
                ForcedRecordV1.released(ID, 4));
        for (ForcedReason reason : ForcedReason.values()) {
            if (reason == ForcedReason.NONE) continue;
            assertThat(ForcedRecordV1.decode(ForcedRecordV1.rejected(reason, 5).encode()).reason()).isEqualTo(reason);
        }
    }

    @Test
    void inconsistentRecordsAreRefused() {
        assertThatThrownBy(() -> ForcedRecordV1.rejected(ForcedReason.NONE, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForcedRecordV1(PaymentsRecords.ForcedOutcome.RESERVED, Optional.empty(),
                ForcedReason.NONE, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForcedRecordV1(PaymentsRecords.ForcedOutcome.RELEASED, Optional.of(ID),
                ForcedReason.NOT_OWNER, 1)).isInstanceOf(IllegalArgumentException.class);
        // A rejection with an id, an unknown reason, an unknown outcome, another version.
        for (String hex : new String[] {"8501015820" + ID.hex() + "040d", "85010140630d", "85010340000d",
                "85020140040d"}) {
            assertThatThrownBy(() -> ForcedRecordV1.decode(HexFormat.of().parseHex(hex)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
