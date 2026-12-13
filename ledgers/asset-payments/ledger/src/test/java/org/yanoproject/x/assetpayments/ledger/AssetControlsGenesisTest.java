package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.C;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.M;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.keys;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.T0;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/**
 * ADR-066 D1, D2 at genesis: {@code AssetControlsV1} as the optional trailing registry element (entries without it
 * keep their bytes), {@code ap/controls/} initialized from it, and every genesis refusal: a native vault, a
 * substandard without a working adapter, no escape hatch, {@code FORCED_TRANSFER} without {@code FREEZE}, a role for
 * an undeclared power, {@code kyc.*} without {@code KYC}, and {@code THRESHOLD_TOO_LOW} (F25).
 */
class AssetControlsGenesisTest {
    static AssetPaymentsSettings parse(Map<String, String> settings) {
        return AssetPaymentsSettings.parse(CHAIN, settings);
    }

    @Test
    void controlsAreTheTrailingRegistryElementAndEntriesWithoutThemKeepTheirBytes() {
        AssetPaymentsSettings controlled = parse(ControlsFixture.settings());
        AssetPaymentsSettings plain = parse(ControlsFixture.uncontrolled());
        PaymentsRecords.RegistryEntryV1 entry = controlled.vaults().get(1);
        PaymentsRecords.RegistryEntryV1 without = plain.vaults().get(1);
        // 0x8c: a twelve-element array; 0x8b and 0x8a as before.
        assertThat(entry.encode()[0] & 0xff).isEqualTo(0x8c);
        assertThat(without.encode()[0] & 0xff).isEqualTo(0x8b);
        assertThat(controlled.vaults().get(0).encode()).isEqualTo(plain.vaults().get(0).encode());
        assertThat(controlled.vaults().get(0).encode()[0] & 0xff).isEqualTo(0x8a);
        assertThat(PaymentsRecords.RegistryEntryV1.decode(entry.encode())).isEqualTo(entry);
        assertThat(PaymentsRecords.RegistryEntryV1.decode(without.encode()).controls()).isEmpty();
        // The entry without controls is exactly the entry with them, less the trailing element.
        assertThat(new PaymentsRecords.RegistryEntryV1(entry.vaultId(), entry.asset(), entry.scriptHash(),
                entry.vaultAddress(), entry.status(), entry.activeFromSlot(), entry.addedAtHeight(), entry.ticker(),
                entry.decimals(), entry.custody()).encode()).isEqualTo(without.encode());
        AssetControlsV1 controls = entry.controls().orElseThrow();
        assertThat(controls.powers()).isEqualTo(AssetControlsV1.FREEZE | AssetControlsV1.FORCED_TRANSFER
                | AssetControlsV1.PAUSE);
        assertThat(controls.admin().threshold()).isEqualTo(2);
        assertThat(controls.admin().keys()).hasSize(3);
        assertThat(controls.roles().forcedTransfer().orElseThrow().threshold()).isEqualTo(2);
        assertThat(controls.roles().kycManager()).isEmpty();
        // The controls are consensus configuration: they change the settings digest.
        assertThat(controlled.digest()).isNotEqualTo(plain.digest());
        // A withStatus (ASSET_STATUS, ASSET_HOLD) keeps the controls.
        assertThat(entry.withStatus(PaymentsRecords.AssetStatus.ISSUER_HOLD).controls()).contains(controls);
    }

    @Test
    void genesisWritesTheCurrentControlsFromTheDeclaration() {
        ControlsFixture.Ledger ledger = new ControlsFixture.Ledger();
        ledger.block();
        assertThat(ledger.controls()).isEqualTo(parse(ControlsFixture.settings()).vaults().get(1).controls()
                .orElseThrow());
        assertThat(ledger.ledger.get(AssetPaymentsContract.controlsKey(ADA_VAULT))).isEmpty();
        PaymentsHarness plain = new PaymentsHarness(ControlsFixture.uncontrolled());
        plain.block(T0);
        assertThat(plain.get(AssetPaymentsContract.controlsKey(USDM_VAULT))).isEmpty();
        assertThat(plain.state.keySet()).noneMatch(key -> key.startsWith(hex("ap/controls/")));
    }

    @Test
    void controlsAreForCip113VaultsOfASubstandardWithAWorkingAdapter() {
        Map<String, String> onNative = ControlsFixture.settings();
        onNative.put(M + "vaults.0.controls.powers", "FREEZE");
        onNative.put(M + "vaults.0.controls.admin.threshold", "1");
        onNative.put(M + "vaults.0.controls.admin.keys", keys(ADMIN1));
        assertThatThrownBy(() -> parse(onNative)).hasMessageContaining("CIP-113 vaults only");
        Map<String, String> otherSubstandard = ControlsFixture.settings();
        otherSubstandard.put(M + "vaults.1.cip113.substandard", "freeze-and-seize");
        assertThatThrownBy(() -> parse(otherSubstandard)).hasMessageContaining("working Yano X adapter");
        // Without controls, the same substandard is accepted as before (ADR-061).
        Map<String, String> plain = ControlsFixture.uncontrolled();
        plain.put(M + "vaults.1.cip113.substandard", "freeze-and-seize");
        assertThat(parse(plain).vaults().get(1).controls()).isEmpty();
    }

    @Test
    void controlsNeedTheEscapeHatch() {
        Map<String, String> settings = ControlsFixture.settings();
        settings.keySet().removeIf(key -> key.startsWith(M + "forced.") || key.equals(M + "exit-mode-observer-id"));
        assertThatThrownBy(() -> parse(settings)).hasMessageContaining("escape hatch");
    }

    @Test
    void powersRolesAndThresholdsAreCheckedAtGenesis() {
        Map<String, String> noFreeze = ControlsFixture.settings();
        noFreeze.put(C + "powers", "FORCED_TRANSFER,PAUSE");
        noFreeze.keySet().removeIf(key -> key.startsWith(C + "roles.freezer."));
        assertThatThrownBy(() -> parse(noFreeze)).hasMessageContaining("FORCED_TRANSFER requires FREEZE");

        // M1b: KYC is declared with its initial policy; its keys need the power.
        Map<String, String> kyc = ControlsFixture.settings();
        kyc.put(C + "powers", "FREEZE,FORCED_TRANSFER,PAUSE,KYC");
        kyc.put(C + "kyc.require-sender", "true");
        kyc.put(C + "kyc.verifiers", keys(ADMIN1));
        AssetControlsV1 declared = parse(kyc).vaults().get(1).controls().orElseThrow();
        assertThat(declared.kyc().orElseThrow().requireSender()).isTrue();
        assertThat(declared.kyc().orElseThrow().requireReceiver()).isFalse();
        assertThat(declared.kyc().orElseThrow().verifiers()).hasSize(1);
        Map<String, String> kycWithoutPower = ControlsFixture.settings();
        kycWithoutPower.put(C + "kyc.require-sender", "true");
        assertThatThrownBy(() -> parse(kycWithoutPower)).hasMessageContaining("needs the KYC power");
        Map<String, String> badFlag = new java.util.HashMap<>(kyc);
        badFlag.put(C + "kyc.require-receiver", "yes");
        assertThatThrownBy(() -> parse(badFlag)).hasMessageContaining("true or false");

        Map<String, String> undeclared = ControlsFixture.settings();
        undeclared.put(C + "powers", "FREEZE,FORCED_TRANSFER");
        assertThatThrownBy(() -> parse(undeclared)).hasMessageContaining("power is not declared");

        Map<String, String> unknownPower = ControlsFixture.settings();
        unknownPower.put(C + "powers", "FREEZE,SEIZE");
        assertThatThrownBy(() -> parse(unknownPower)).isInstanceOf(IllegalArgumentException.class);

        // F25: with FORCED_TRANSFER, a 1-of-N admin or forced-transfer holder is refused.
        Map<String, String> weakAdmin = ControlsFixture.settings();
        weakAdmin.put(C + "admin.threshold", "1");
        assertThatThrownBy(() -> parse(weakAdmin)).hasMessageContaining("THRESHOLD_TOO_LOW");
        Map<String, String> weakEnforcer = ControlsFixture.settings();
        weakEnforcer.put(C + "roles.forced-transfer.threshold", "1");
        assertThatThrownBy(() -> parse(weakEnforcer)).hasMessageContaining("THRESHOLD_TOO_LOW");
        // Without FORCED_TRANSFER a single key may hold the admin.
        Map<String, String> freezeOnly = ControlsFixture.settings();
        freezeOnly.put(C + "powers", "FREEZE");
        freezeOnly.put(C + "admin.threshold", "1");
        freezeOnly.keySet().removeIf(key -> key.startsWith(C + "roles.forced-transfer.")
                || key.startsWith(C + "roles.pauser."));
        assertThat(parse(freezeOnly).vaults().get(1).controls().orElseThrow().admin().threshold()).isEqualTo(1);

        Map<String, String> badThreshold = ControlsFixture.settings();
        badThreshold.put(C + "roles.forced-transfer.threshold", "3");
        badThreshold.put(C + "roles.forced-transfer.keys", keys(ENFORCER1, ADMIN2));
        assertThatThrownBy(() -> parse(badThreshold)).isInstanceOf(IllegalArgumentException.class);
        Map<String, String> duplicate = ControlsFixture.settings();
        duplicate.put(C + "admin.keys", keys(ADMIN1, ADMIN1, ADMIN2));
        assertThatThrownBy(() -> parse(duplicate)).hasMessageContaining("duplicate");
        Map<String, String> noAdmin = ControlsFixture.settings();
        noAdmin.keySet().removeIf(key -> key.startsWith(C + "admin."));
        assertThatThrownBy(() -> parse(noAdmin)).hasMessageContaining("admin");
        Map<String, String> unknownKey = ControlsFixture.settings();
        unknownKey.put(C + "roles.minter.keys", keys(ADMIN1));
        assertThatThrownBy(() -> parse(unknownKey)).hasMessageContaining("unknown vault setting");
    }

    private static String hex(String ascii) {
        return java.util.HexFormat.of().formatHex(ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
}
