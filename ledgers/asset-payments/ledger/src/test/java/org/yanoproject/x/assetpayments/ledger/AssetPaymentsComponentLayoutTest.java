package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.composite.bindings.DeclarativeCompositeProvider;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 D8 items 3 and 4 on the ledger's side: {@code component-id} selects the key layout the scripts are applied
 * with, genesis refuses an id that makes a key parameter longer than 64 bytes, a standalone genesis is unchanged, and
 * the capability manifest declares every query path a composite may scope.
 */
class AssetPaymentsComponentLayoutTest {

    @Test
    void theCompositeAnchorApplicationIsTheDeclarativeProvidersId() {
        assertThat(AssetPaymentsSettings.COMPOSITE_APPLICATION_ID).isEqualTo(DeclarativeCompositeProvider.ID);
    }

    private static final String M = "machines.asset-payments.";

    @Test
    void aStandaloneGenesisKeepsItsLayoutAndDigest() {
        AssetPaymentsSettings standalone = AssetPaymentsSettings.parse(CHAIN, PaymentsHarness.settings());
        assertThat(standalone.componentId()).isEmpty();
        assertThat(standalone.layout()).isEqualTo(ProofKeyLayout.standalone());
        // The ledger's own local keys are the standalone parameters, byte for byte.
        assertThat(standalone.layout().forcedKeyPrefix()).isEqualTo(AssetPaymentsContract.forcedKeyPrefix());
        assertThat(standalone.layout().domainStatusKey()).isEqualTo(AssetPaymentsContract.domainStatusKey());
        // I63: the settings digest (and so the domain record) has no component field.
        Map<String, String> composite = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        AssetPaymentsSettings withHatch = AssetPaymentsSettings.parse(CHAIN, composite);
        composite.put(M + "component-id", "payments");
        AssetPaymentsSettings component = AssetPaymentsSettings.parse(CHAIN, composite);
        assertThat(component.componentId()).contains("payments");
        assertThat(component.layout()).isEqualTo(ProofKeyLayout.composite("payments"));
        assertThat(component.digest()).isNotEqualTo(withHatch.digest());
        composite.remove(M + "component-id");
        assertThat(AssetPaymentsSettings.parse(CHAIN, composite).digest()).isEqualTo(withHatch.digest());
    }

    /** ADR-066 §10 M3: a 22-character component id makes the physical status key 65 bytes, and is refused. */
    @Test
    void genesisRefusesAComponentIdThatMakesAKeyParameterTooLong() {
        Map<String, String> fits = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        fits.put(M + "component-id", "p" + "a".repeat(20));
        assertThat(AssetPaymentsSettings.parse(CHAIN, fits).layout().domainStatusKey()).hasSize(64);
        Map<String, String> tooLong = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        tooLong.put(M + "component-id", "p" + "a".repeat(21));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, tooLong))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(M + "component-id")
                .hasMessageContaining("65 bytes").hasMessageContaining("at most 64");
        Map<String, String> invalid = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        invalid.put(M + "component-id", "Payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, invalid))
                .hasMessageContaining(M + "component-id");
    }

    /** A node that settles derives the prefixes from its executor's component id, which must be the genesis'. */
    @Test
    void aSettlingNodesExecutorNamesTheGenesisComponent() {
        String e = "effects.executors.asset-settlement.";
        Map<String, String> settles = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settles.put(e + "owner", "false");
        settles.put(e + "forced-inbox.policy-id", "f1".repeat(28));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settles).componentId()).isEmpty();
        Map<String, String> executorOnly = new LinkedHashMap<>(settles);
        executorOnly.put(e + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, executorOnly)).hasMessageContaining("differs");
        Map<String, String> genesisOnly = new LinkedHashMap<>(settles);
        genesisOnly.put(M + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, genesisOnly)).hasMessageContaining("differs");
        Map<String, String> both = new LinkedHashMap<>(genesisOnly);
        both.put(e + "component-id", "payments");
        assertThat(AssetPaymentsSettings.parse(CHAIN, both).componentId()).contains("payments");
        both.put(e + "component-id", "other");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, both)).hasMessageContaining("differs");
    }

    /**
     * Codex P1: a settling node's executor derives each dedicated vault from the validator and the key layout; the
     * registry this genesis installs, which the domain API advertises, must name exactly those vaults, matched by
     * domain and asset. A composite registry that still names a standalone vault is refused.
     */
    @Test
    void aSettlingNodeBindsTheRegistrysVaultsToTheExecutorsDerivedOnes() {
        String e = "effects.executors.asset-settlement.";
        Map<String, String> settles = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settles.put(e + "owner", "false");
        settles.put(e + "forced-inbox.policy-id", "f1".repeat(28));
        for (String key : List.of("address-network-id", "network-magic", "genesis-id")) {
            settles.put(e + "domain." + key, settles.get(M + "domain." + key));
        }
        settles.put(e + "domain.chain-id", CHAIN);
        for (int index = 0; settles.containsKey(M + "vaults." + index + ".asset"); index++) {
            for (String key : List.of("asset", "script-hash", "address")) {
                settles.put(e + "vaults." + index + "." + key, settles.get(M + "vaults." + index + "." + key));
            }
        }
        assertThat(AssetPaymentsSettings.parse(CHAIN, settles).vaults()).isNotEmpty();

        // The genesis registers a vault the executor did not derive (as a composite registry naming the
        // standalone vault would, its executor deriving the component's).
        Map<String, String> other = new LinkedHashMap<>(settles);
        other.put(e + "vaults.0.script-hash", "0d".repeat(28));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, other))
                .hasMessageContaining("differs from " + e + "vaults.0.script-hash/address");
        Map<String, String> address = new LinkedHashMap<>(settles);
        address.put(e + "vaults.0.address", settles.get(M + "vaults.1.address"));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, address)).hasMessageContaining("differs");
        // Every dedicated vault of the registry is one the executor derives.
        Map<String, String> missing = new LinkedHashMap<>(settles);
        int last = 0;
        while (missing.containsKey(e + "vaults." + (last + 1) + ".asset")) last++;
        for (String key : List.of("asset", "script-hash", "address")) missing.remove(e + "vaults." + last + "." + key);
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, missing)).hasMessageContaining("has no vault of");
        // The executor's vaults are matched within this domain only.
        Map<String, String> domain = new LinkedHashMap<>(settles);
        domain.put(e + "domain.network-magic", "7");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, domain)).hasMessageContaining("another domain");
    }

    /**
     * The composite drill: the scripts pin the application id the anchor datum carries, the chain's state machine id.
     * A composite settling node whose executor pins {@code asset-payments} would wait for a matching anchor forever,
     * so it fails at startup instead; with a pinned chain anchor, the executor must name its application id.
     */
    @Test
    void aSettlingNodesAnchorApplicationIsTheChainsStateMachineId() {
        String e = "effects.executors.asset-settlement.";
        Map<String, String> composite = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        // A composite's pinned anchor carries the chain's state machine id.
        composite.put("anchor-profile.pinned.application-id", "declarative-composite");
        composite.put("observers." + OpenVaultFixture.ANCHOR + ".anchor.application-id", "declarative-composite");
        composite.put(M + "component-id", "payments");
        composite.put(e + "owner", "false");
        composite.put(e + "component-id", "payments");
        composite.put(e + "forced-inbox.policy-id", "f1".repeat(28));
        composite.put(e + "anchor.application-id", "asset-payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, composite))
                .hasMessageContaining(e + "anchor.application-id (asset-payments)")
                .hasMessageContaining("declarative-composite");
        composite.put(e + "anchor.application-id", "declarative-composite");
        assertThat(AssetPaymentsSettings.parse(CHAIN, composite).componentId()).contains("payments");

        // A chain that pins its anchor binds the executor to the pinned application id, standalone too.
        Map<String, String> standalone = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        standalone.put(e + "owner", "false");
        standalone.put(e + "forced-inbox.policy-id", "f1".repeat(28));
        standalone.put(e + "anchor.application-id", "asset-payments");
        assertThat(AssetPaymentsSettings.parse(CHAIN, standalone).componentId()).isEmpty();
        standalone.put("anchor-profile.pinned.application-id", "other-app");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, standalone))
                .hasMessageContaining("(other-app, the chain's state machine id)");
    }

    /** ADR-066 D8 item 4: every query path is a declared query subject, and each is served. */
    @Test
    void theCapabilityManifestDeclaresEveryQueryPath() {
        AppStateMachine machine = PaymentsHarness.machine(PaymentsHarness.settings());
        AppCapabilityManifest manifest = machine.capabilityManifest();
        assertThat(manifest.applicationId()).isEqualTo(AssetPaymentsContract.STATE_MACHINE_ID);
        assertThat(manifest.applicationVersion()).isEqualTo("1.0.0");
        assertThat(manifest.components()).singleElement().satisfies(component -> {
            assertThat(component.id()).isEqualTo(AssetPaymentsContract.STATE_MACHINE_ID);
            assertThat(component.querySubjects()).containsExactlyInAnyOrderElementsOf(
                    AssetPaymentsStateMachine.QUERY_PATHS).hasSizeLessThanOrEqualTo(64);
            assertThat(component.topics()).contains(AssetPaymentsContract.INTENT_TOPIC);
        });
        AppQueryContext empty = new AppQueryContext() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public long committedHeight() { return 1; }
            @Override public byte[] stateRoot() { return filled(32, 0); }
        };
        for (String path : AssetPaymentsStateMachine.QUERY_PATHS) {
            try {
                machine.query(path, new byte[0], empty);
            } catch (AppQueryException refused) {
                assertThat(refused.code()).as(path).isNotEqualTo(AppQueryException.Code.UNSUPPORTED);
            }
        }
        assertThatThrownBy(() -> machine.query("asset-payments/nothing", new byte[0], empty))
                .isInstanceOf(AppQueryException.class)
                .satisfies(refused -> assertThat(((AppQueryException) refused).code())
                        .isEqualTo(AppQueryException.Code.UNSUPPORTED));
    }
}
