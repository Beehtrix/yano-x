package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Cip113Requirements;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.filled;

/**
 * ADR-066 D1, D2 (061-D12 requirement 1): the listing check for issuer controls. The devnet drill's test-substandard
 * registration carries an empty token-specific third-party credential, which is permissionless and refused; its
 * controlled variant registers a key-gated third-party credential and passes, with the same test-substandard adapter
 * (the transfer hook a deposit, Settle or Exit calls is unchanged). A substandard without an adapter is refused.
 */
class Cip113ControlsListingTest {
    static final byte[] REGISTRY_POLICY = filled(28, 0xe5);
    static final byte[] TOKEN_POLICY = filled(28, 0xf0);
    static final byte[] HOOK = filled(28, 0x4b);
    static final byte[] ISSUER_KEY = filled(28, 0x1a);

    /** The drill's node datum: {@code Constr 0 [key, next, minting, transfer, third_party, unfracking, gs]}. */
    static ResolvedOutput node(ConstrPlutusData thirdParty) throws Exception {
        return node(ConstrPlutusData.of(1, BytesPlutusData.of(HOOK)), thirdParty);
    }

    static ResolvedOutput node(ConstrPlutusData transferHook, ConstrPlutusData thirdParty) throws Exception {
        ConstrPlutusData none = ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0]));
        ConstrPlutusData datum = ConstrPlutusData.of(0, BytesPlutusData.of(TOKEN_POLICY),
                BytesPlutusData.of(filled(30, 0xff)), none, transferHook, thirdParty, none,
                BytesPlutusData.of(new byte[0]));
        return new ResolvedOutput(PayoutWorld.outpoint(0x5a, 0), PayoutWorld.cat(new byte[] {0x60},
                filled(28, 0x01)), BigInteger.valueOf(3_000_000), PayoutWorld.assets(AssetId.of(REGISTRY_POLICY,
                TOKEN_POLICY), 1), Optional.of(datum.serializeToBytes()), Optional.empty());
    }

    static Optional<String> check(String substandard, ResolvedOutput node, List<byte[]> reviewed) {
        return Cip113L1.controlsListingRefusal(substandard, TOKEN_POLICY, node, REGISTRY_POLICY, reviewed);
    }

    @Test
    void theDrillsEmptyThirdPartyCredentialIsPermissionlessAndRefused() throws Exception {
        ResolvedOutput drill = node(ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0])));
        assertThat(Cip113L1.registryNode(drill, REGISTRY_POLICY)).isPresent();
        assertThat(Cip113L1.thirdPartyLogic(drill, REGISTRY_POLICY)).isEmpty();
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, drill, List.of()))
                .contains(Cip113L1.THIRD_PARTY_LOGIC_PERMISSIONLESS);
    }

    @Test
    void theControlledVariantWithAKeyGatedThirdPartyCredentialPasses() throws Exception {
        ResolvedOutput controlled = node(ConstrPlutusData.of(0, BytesPlutusData.of(ISSUER_KEY)));
        assertThat(Cip113L1.thirdPartyLogic(controlled, REGISTRY_POLICY)).hasValueSatisfying(credential -> {
            assertThat(credential.script()).isFalse();
            assertThat(credential.hash()).isEqualTo(ISSUER_KEY);
        });
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, controlled, List.of())).isEmpty();
        // The matching adapter is the test substandard's: the transfer hook of the node, unchanged.
        Cip113Requirements.RegistryNode registered = Cip113L1.registryNode(controlled, REGISTRY_POLICY).orElseThrow();
        assertThat(Cip113L1.adapter(Cip113L1.TEST_SUBSTANDARD, TOKEN_POLICY).call(TOKEN_POLICY, registered))
                .isPresent();
        // Another substandard has no adapter; another asset's node is not this asset's.
        assertThat(check("freeze-and-seize", controlled, List.of())).contains(Cip113L1.NO_ADAPTER);
        assertThat(Cip113L1.controlsListingRefusal(Cip113L1.TEST_SUBSTANDARD, filled(28, 0xf1), controlled,
                REGISTRY_POLICY, List.of())).contains(Cip113L1.NOT_THE_ASSET_NODE);
    }

    /** K3: a key-credential transfer hook, which the assembler refuses, is refused at listing too. */
    @Test
    void aKeyCredentialTransferHookIsRefused() throws Exception {
        ConstrPlutusData keyGated = ConstrPlutusData.of(0, BytesPlutusData.of(ISSUER_KEY));
        ResolvedOutput keyHook = node(ConstrPlutusData.of(0, BytesPlutusData.of(HOOK)), keyGated);
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, keyHook, List.of()))
                .contains(Cip113L1.TRANSFER_HOOK_UNSUPPORTED);
        ResolvedOutput noHook = node(ConstrPlutusData.of(0, BytesPlutusData.of(new byte[0])), keyGated);
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, noHook, List.of()))
                .contains(Cip113L1.TRANSFER_HOOK_UNSUPPORTED);
    }

    @Test
    void aScriptThirdPartyCredentialPassesOnlyOnceReviewed() throws Exception {
        byte[] script = filled(28, 0x3c);
        ResolvedOutput node = node(ConstrPlutusData.of(1, BytesPlutusData.of(script)));
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, node, List.of()))
                .contains(Cip113L1.THIRD_PARTY_LOGIC_NOT_REVIEWED);
        assertThat(check(Cip113L1.TEST_SUBSTANDARD, node, List.of(script))).isEmpty();
    }
}
