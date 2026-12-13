package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 V2, ADR-066 D8 item 3: the one derivation of the scripts' key parameters, standalone and composite. */
class ProofKeyLayoutTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theStandaloneLayoutIsTheLedgersLocalPrefixesByteForByte() {
        ProofKeyLayout layout = ProofKeyLayout.standalone();
        assertThat(layout.claimKeyPrefix()).isEqualTo(ascii("ap/claim/"));
        assertThat(layout.depositKeyPrefix()).isEqualTo(ascii("ap/deposit/"));
        assertThat(layout.exitKeyPrefix()).isEqualTo(ascii("ap/x/"));
        assertThat(layout.forcedKeyPrefix()).isEqualTo(ascii("ap/forced/"));
        assertThat(layout.domainStatusKey()).isEqualTo(ascii("ap/domain-status"));
        assertThat(layout.componentId()).isEmpty();
        assertThat(layout.isComposite()).isFalse();
        byte[] local = ascii("ap/registry/x");
        assertThat(layout.physicalKey(local)).isEqualTo(local);
        assertThat(layout.queryPath("asset-gateway/claim")).isEqualTo("asset-gateway/claim");
        assertThat(ProofKeyLayout.of(Optional.empty())).isEqualTo(layout);
    }

    /** Each parameter followed by its fixed-length suffix is exactly the component key of the local key. */
    @Test
    void aCompositeParameterFollowedByItsSuffixIsTheComponentKeyOfTheLocalKey() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        byte[] claimId = filled(32, 0x11);
        byte[] vaultId = filled(32, 0x22);
        byte[] account = filled(28, 0x33);
        assertThat(cat(layout.claimKeyPrefix(), claimId)).isEqualTo(
                CompositeCommitmentV1.componentKey("payments", cat(ascii("ap/claim/"), claimId)));
        assertThat(cat(layout.depositKeyPrefix(), claimId)).isEqualTo(
                CompositeCommitmentV1.componentKey("payments", cat(ascii("ap/deposit/"), claimId)));
        assertThat(cat(layout.exitKeyPrefix(), vaultId, account)).isEqualTo(
                CompositeCommitmentV1.componentKey("payments", cat(ascii("ap/x/"), vaultId, account)));
        assertThat(cat(layout.forcedKeyPrefix(), claimId)).isEqualTo(
                CompositeCommitmentV1.componentKey("payments", cat(ascii("ap/forced/"), claimId)));
        assertThat(layout.domainStatusKey()).isEqualTo(
                CompositeCommitmentV1.componentKey("payments", ascii("ap/domain-status")));
        // AssetAccounts and PayoutConfirmation write exactly those local keys.
        AssetAccounts accounts = new AssetAccounts(ascii(ProofKeyLayout.LEDGER_PREFIX), new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        });
        assertThat(layout.physicalKey(accounts.exitLeafKey(Hash32.of(vaultId), account)))
                .isEqualTo(cat(layout.exitKeyPrefix(), vaultId, account));
        assertThat(layout.physicalKey(ascii("ap/lanes")))
                .isEqualTo(CompositeCommitmentV1.componentKey("payments", ascii("ap/lanes")));
        assertThat(layout.queryPath("asset-gateway/claim")).isEqualTo("components/payments/asset-gateway/claim");
        assertThat(layout.componentId()).contains("payments");
        assertThat(ProofKeyLayout.of(Optional.of("payments"))).isEqualTo(layout);
    }

    /** Pinned bytes: {@code "yano-composite-state-v1\0" ‖ 08 ‖ "payments" ‖ u16(len) ‖ local}. */
    @Test
    void theCompositePrefixesArePinned() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        String header = HEX.formatHex(ascii("yano-composite-state-v1\0")) + "08" + HEX.formatHex(ascii("payments"));
        assertThat(HEX.formatHex(layout.claimKeyPrefix())).isEqualTo(header + "0029" + HEX.formatHex(
                ascii("ap/claim/")));
        assertThat(HEX.formatHex(layout.depositKeyPrefix())).isEqualTo(header + "002b" + HEX.formatHex(
                ascii("ap/deposit/")));
        assertThat(HEX.formatHex(layout.exitKeyPrefix())).isEqualTo(header + "0041" + HEX.formatHex(ascii("ap/x/")));
        assertThat(HEX.formatHex(layout.forcedKeyPrefix())).isEqualTo(header + "002a" + HEX.formatHex(
                ascii("ap/forced/")));
        assertThat(HEX.formatHex(layout.domainStatusKey())).isEqualTo(header + "0010" + HEX.formatHex(
                ascii("ap/domain-status")));
    }

    /** ADR-066 §10 M3: a 22-character id makes the physical status key 65 bytes, and is refused; 21 fits. */
    @Test
    void aComponentIdThatMakesAParameterLongerThanSixtyFourBytesIsRefused() {
        String fits = "p" + "a".repeat(20);
        assertThat(fits).hasSize(21);
        assertThat(ProofKeyLayout.composite(fits).domainStatusKey()).hasSize(64);
        String tooLong = "p" + "a".repeat(21);
        assertThat(CompositeCommitmentV1.componentKey(tooLong, ascii("ap/domain-status"))).hasSize(65);
        assertThatThrownBy(() -> ProofKeyLayout.composite(tooLong)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("domain status key 65 bytes").hasMessageContaining("at most 64");
        assertThatThrownBy(() -> ProofKeyLayout.composite("Payments")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProofKeyLayout.composite("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parametersAreCopies() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        byte[] prefix = layout.claimKeyPrefix();
        Arrays.fill(prefix, (byte) 0);
        assertThat(layout.claimKeyPrefix()).isNotEqualTo(prefix);
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static byte[] cat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }
}
