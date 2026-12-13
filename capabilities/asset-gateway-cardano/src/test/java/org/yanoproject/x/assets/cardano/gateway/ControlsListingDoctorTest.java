package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.Cip113L1;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-066 D1 (061-D12 requirement 1): the member doctor's listing check of issuer controls. It reads the declared
 * controls from the committed registry entry (its twelfth element) and refuses, naming the vault and the reason, a
 * CIP-113 asset whose registry node leaves the token's third-party logic permissionless, or whose substandard has no
 * adapter; the controlled test-substandard registration passes. Node-local: it reads and writes nothing else.
 */
class ControlsListingDoctorTest {
    static final byte[] REGISTRY_POLICY = filled(28, 0xe5);
    static final byte[] TOKEN_POLICY = filled(28, 0xf0);
    static final Hash32 VAULT = Hash32.of(filled(32, 0x11));

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    static ResolvedOutput node(ConstrPlutusData thirdParty) throws Exception {
        ConstrPlutusData none = ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0]));
        ConstrPlutusData datum = ConstrPlutusData.of(0, BytesPlutusData.of(TOKEN_POLICY),
                BytesPlutusData.of(filled(30, 0xff)), none,
                ConstrPlutusData.of(1, BytesPlutusData.of(filled(28, 0x4b))), thirdParty, none, BytesPlutusData.of(new byte[0]));
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        assets.put(AssetId.of(REGISTRY_POLICY, TOKEN_POLICY), BigInteger.ONE);
        byte[] address = new byte[29];
        address[0] = 0x60;
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.of(filled(32, 0x5a)), 0), address,
                BigInteger.valueOf(3_000_000), assets, Optional.of(datum.serializeToBytes()), Optional.empty());
    }

    @Test
    void aPermissionlessOrAdapterlessListingIsAnErrorNamingTheVault() throws Exception {
        ResolvedOutput drill = node(ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0])));
        ResolvedOutput controlled = node(ConstrPlutusData.of(0, BytesPlutusData.of(filled(28, 0x1a))));
        assertThat(ControlsListingDoctor.refusal(Cip113L1.TEST_SUBSTANDARD, TOKEN_POLICY, REGISTRY_POLICY,
                List.of(drill))).contains(Cip113L1.THIRD_PARTY_LOGIC_PERMISSIONLESS);
        assertThat(ControlsListingDoctor.refusal(Cip113L1.TEST_SUBSTANDARD, TOKEN_POLICY, REGISTRY_POLICY,
                List.of(controlled))).isEmpty();
        assertThat(ControlsListingDoctor.refusal("freeze-and-seize", TOKEN_POLICY, REGISTRY_POLICY,
                List.of(controlled))).contains(Cip113L1.NO_ADAPTER);
        // A node that is not in this node's view tells nothing.
        assertThat(ControlsListingDoctor.refusal(Cip113L1.TEST_SUBSTANDARD, TOKEN_POLICY, REGISTRY_POLICY,
                List.of())).isEmpty();
        assertThat(ControlsListingDoctor.message(VAULT, Cip113L1.THIRD_PARTY_LOGIC_PERMISSIONLESS))
                .contains(VAULT.hex()).contains(Cip113L1.THIRD_PARTY_LOGIC_PERMISSIONLESS).contains("never consensus");
    }

    /** Each vault's outcome is told once and again only when it changes: a pass, a refusal, a node out of view. */
    @Test
    void eachOutcomeIsLoggedOnlyWhenItChanges() throws Exception {
        ResolvedOutput controlled = node(ConstrPlutusData.of(0, BytesPlutusData.of(filled(28, 0x1a))));
        ResolvedOutput drill = node(ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0])));
        ControlsListingDoctor.Outcome passed = ControlsListingDoctor.outcome(VAULT, Cip113L1.TEST_SUBSTANDARD,
                TOKEN_POLICY, REGISTRY_POLICY, List.of(controlled));
        ControlsListingDoctor.Outcome hidden = ControlsListingDoctor.outcome(VAULT, Cip113L1.TEST_SUBSTANDARD,
                TOKEN_POLICY, REGISTRY_POLICY, List.of());
        ControlsListingDoctor.Outcome refused = ControlsListingDoctor.outcome(VAULT, Cip113L1.TEST_SUBSTANDARD,
                TOKEN_POLICY, REGISTRY_POLICY, List.of(drill));
        assertThat(passed.kind()).isEqualTo(ControlsListingDoctor.Outcome.Kind.PASSED);
        assertThat(passed.line()).contains(VAULT.hex()).contains("passes");
        assertThat(hidden.kind()).isEqualTo(ControlsListingDoctor.Outcome.Kind.NOT_VISIBLE);
        assertThat(hidden.line()).contains(VAULT.hex()).contains("not in this node's L1 view");
        assertThat(refused.kind()).isEqualTo(ControlsListingDoctor.Outcome.Kind.REFUSED);
        assertThat(refused.line()).isEqualTo(ControlsListingDoctor.message(VAULT,
                Cip113L1.THIRD_PARTY_LOGIC_PERMISSIONLESS));
        assertThat(ControlsListingDoctor.changed(java.util.Map.of(), List.of(passed))).containsExactly(passed);
        assertThat(ControlsListingDoctor.changed(java.util.Map.of(VAULT, passed), List.of(passed))).isEmpty();
        assertThat(ControlsListingDoctor.changed(java.util.Map.of(VAULT, passed), List.of(hidden)))
                .containsExactly(hidden);
        assertThat(ControlsListingDoctor.changed(java.util.Map.of(VAULT, hidden), List.of(refused)))
                .containsExactly(refused);
    }

    @Test
    void theDeclaredPowersAreReadFromTheCommittedRegistryEntry() {
        PaymentsRecords.Cip113Custody custody = new PaymentsRecords.Cip113Custody(filled(32, 1), filled(28, 2),
                filled(28, 3), REGISTRY_POLICY, 1024, "julc", filled(28, 4), Cip113L1.TEST_SUBSTANDARD, 1,
                Hash32.of(filled(32, 5)), 0, filled(28, 6), filled(28, 7), filled(28, 8), filled(28, 9),
                filled(28, 10), filled(28, 11), filled(28, 12), filled(28, 13), new byte[0]);
        AssetControlsV1 controls = new AssetControlsV1(AssetControlsV1.Authority.of(1, filled(28, 0x21)),
                AssetControlsV1.FREEZE | AssetControlsV1.PAUSE, AssetControlsV1.Roles.NONE, Optional.empty());
        AssetId asset = AssetId.of(TOKEN_POLICY, new byte[] {0x55});
        PaymentsRecords.RegistryEntryV1 plain = new PaymentsRecords.RegistryEntryV1(VAULT, asset, filled(28, 0x31),
                "addr_test1vqx", PaymentsRecords.AssetStatus.ACTIVE, 0, 0, "T", 0, Optional.of(custody));
        PaymentsRecords.RegistryEntryV1 controlled = new PaymentsRecords.RegistryEntryV1(VAULT, asset,
                filled(28, 0x31), "addr_test1vqx", PaymentsRecords.AssetStatus.ACTIVE, 0, 0, "T", 0,
                Optional.of(custody), Optional.of(controls));
        assertThat(committed(controlled.encode()).declaredControlPowers(VAULT))
                .hasValue(AssetControlsV1.FREEZE | AssetControlsV1.PAUSE);
        assertThat(committed(plain.encode()).declaredControlPowers(VAULT)).isEmpty();
        assertThat(committed(new byte[0]).declaredControlPowers(VAULT)).isEmpty();
        assertThat(committed(controlled.encode()).declaredControlPowers(Hash32.of(filled(32, 0x12)))).isEmpty();
    }

    static CommittedClaims committed(byte[] registry) {
        return new CommittedClaims((path, request) -> SettlementQueries.REGISTRY.equals(path) ? registry : null);
    }
}
