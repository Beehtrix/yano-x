package org.yanoproject.x.assetpayments.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.AssetRegister;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Command;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-065 OV1 ledger codecs: {@code ASSET_REGISTER}, the deposit-action bodies and the open-vault state records. */
class OpenVaultLedgerCodecsTest {
    static final AssetId NEWT = AssetId.ofHex("e1".repeat(28), "4e455754");

    static Hash32 id(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return Hash32.of(bytes);
    }

    @Test
    void assetRegisterBytesArePinnedAndFitTheCommandBound() {
        byte[] bytes = new Command(4, new AssetRegister(NEWT, "NEWT", 6)).encode();
        assertThat(HexFormat.of().formatHex(bytes)).isEqualTo("830104" + "8406" + "82581c" + "e1".repeat(28)
                + "444e455754" + "644e455754" + "06");
        assertThat(Command.decode(bytes).action()).isEqualTo(new AssetRegister(NEWT, "NEWT", 6));
        // The largest listing (a 32-byte name, a 16-character ticker) fits MAX_COMMAND_BYTES.
        AssetId longest = AssetId.ofHex("e1".repeat(28), "ab".repeat(32));
        assertThat(new Command(Long.MAX_VALUE, new AssetRegister(longest, "X".repeat(16), 19)).encode().length)
                .isLessThan(PaymentsGovernanceV1.MAX_COMMAND_BYTES);
        // The ticker and decimals rules are decided in apply(), so out-of-rule values still decode.
        assertThat(Command.decode(new Command(0, new AssetRegister(AssetId.ADA, "", 20)).encode()).action())
                .isEqualTo(new AssetRegister(AssetId.ADA, "", 20));
        assertThatThrownBy(() -> Command.decode(HexFormat.of().parseHex("830100830682404040")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void depositActionBodiesRoundTrip() {
        PaymentsBodies.DepositRef body = new PaymentsBodies.DepositRef(id(0x33));
        assertThat(HexFormat.of().formatHex(body.encode())).isEqualTo("815820" + "33".repeat(32));
        assertThat(PaymentsBodies.DepositRef.decode(body.encode())).isEqualTo(body);
        assertThatThrownBy(() -> PaymentsBodies.DepositRef.decode(HexFormat.of().parseHex("80")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AssetPaymentsContract.ACTIONS).doesNotContainAnyElementsOf(AssetPaymentsContract.OPEN_VAULT_ACTIONS);
        assertThat(AssetPaymentsContract.SESSION_ACTIONS).doesNotContainAnyElementsOf(
                AssetPaymentsContract.OPEN_VAULT_ACTIONS);
    }

    @Test
    void committedVectorsMatchTheImplementation() throws java.io.IOException {
        java.util.Properties committed = new java.util.Properties();
        try (java.io.InputStream in = getClass().getResourceAsStream(
                "/META-INF/yano/contracts/asset-payments/v1/open-vault-ledger-vectors.properties")) {
            assertThat(in).isNotNull();
            committed.load(in);
        }
        java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
        committed.stringPropertyNames().forEach(name -> map.put(name, committed.getProperty(name)));
        assertThat(map).isEqualTo(OpenVaultLedgerVectorGenerator.vectors());
    }

    @Test
    void openVaultRecordsRoundTripWithinTheirBounds() {
        List<Hash32> lanes = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_LANES; i++) lanes.add(id(i));
        assertThat(PaymentsRecords.decodeLanes(PaymentsRecords.encodeLanes(lanes))).isEqualTo(lanes);
        lanes.add(id(0xff));
        assertThatThrownBy(() -> PaymentsRecords.encodeLanes(lanes)).isInstanceOf(IllegalArgumentException.class);

        List<PaymentsRecords.HeldEntry> held = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_HELD; i++) {
            held.add(new PaymentsRecords.HeldEntry(id(i), id(0x80), NEWT));
        }
        assertThat(PaymentsRecords.decodeHeld(PaymentsRecords.encodeHeld(held))).isEqualTo(held);
        held.add(new PaymentsRecords.HeldEntry(id(0x40), id(0x80), NEWT));
        assertThatThrownBy(() -> PaymentsRecords.encodeHeld(held)).isInstanceOf(IllegalArgumentException.class);

        List<PaymentsRecords.ActiveQueue> active = new ArrayList<>();
        for (int i = 0; i < PaymentsRecords.ActiveQueuesV1.MAX_ENTRIES; i++) {
            byte[] key = new byte[32];
            key[0] = (byte) (i >>> 8);
            key[1] = (byte) i;
            active.add(new PaymentsRecords.ActiveQueue(Hash32.of(key), 0xFFFF));
        }
        PaymentsRecords.ActiveQueuesV1 queues = new PaymentsRecords.ActiveQueuesV1(Optional.of(id(9)), 15, active);
        assertThat(PaymentsRecords.ActiveQueuesV1.decode(queues.encode())).isEqualTo(queues);
        // Entries keep their key order whatever order they become active in.
        PaymentsRecords.ActiveQueuesV1 grown = PaymentsRecords.ActiveQueuesV1.EMPTY.with(id(3), 1).with(id(1), 2)
                .with(id(3), 4);
        assertThat(grown.entries()).containsExactly(new PaymentsRecords.ActiveQueue(id(1), 1 << 2),
                new PaymentsRecords.ActiveQueue(id(3), (1 << 1) | (1 << 4)));
        assertThatThrownBy(() -> new PaymentsRecords.ActiveQueuesV1(Optional.empty(), 0, List.of(
                new PaymentsRecords.ActiveQueue(id(3), 1), new PaymentsRecords.ActiveQueue(id(1), 1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentsRecords.ActiveQueue(id(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentsRecords.ActiveQueuesV1(Optional.empty(), 1, List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        PaymentsRecords.OpenVaultGateV1 gate = PaymentsRecords.OpenVaultGateV1.NONE.withShardBootstrap(id(1))
                .withAnchorBootstrap(id(2), 5);
        assertThat(PaymentsRecords.OpenVaultGateV1.decode(gate.encode())).isEqualTo(gate);
        assertThat(gate.bootstrapped()).isTrue();
        assertThat(gate.anchored()).isFalse();
        assertThat(gate.withAnchorAdvance(id(3)).anchored()).isTrue();
        assertThatThrownBy(() -> new PaymentsRecords.OpenVaultGateV1(Optional.empty(), Optional.empty(), 0,
                Optional.of(id(3)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaymentsRecords.OpenVaultGateV1(Optional.empty(), Optional.empty(), 4,
                Optional.empty())).isInstanceOf(IllegalArgumentException.class);

        PaymentsRecords.ExitModeV1 exit = new PaymentsRecords.ExitModeV1(id(4), id(5), 7, 8, 9);
        assertThat(PaymentsRecords.ExitModeV1.decode(exit.encode())).isEqualTo(exit);
        assertThat(AssetPaymentsContract.heldKey(new byte[28])).startsWith("ap/held/".getBytes(
                java.nio.charset.StandardCharsets.US_ASCII));
    }
}
