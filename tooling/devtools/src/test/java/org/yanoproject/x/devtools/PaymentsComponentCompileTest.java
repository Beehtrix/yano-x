package org.yanoproject.x.devtools;

import org.junit.jupiter.api.Test;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineProvider;
import org.yanoproject.x.composite.bindings.DeclarativeCompositeProvider;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcomeCommitment;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-066 D8 (Codex N7, N8): a YAML document with a payments component compiles exactly as the node constructs it:
 * after-commit events are binding sources, and the compiler gives the child its authored component id and owned
 * topics, so a settling node's executor component id agrees and an id too long for the scripts fails at compile time.
 */
class PaymentsComponentCompileTest {
    static final String CHAIN = "payments-1";
    static final String GENESIS = "6c".repeat(32);
    static final String SCRIPT = "01".repeat(28);
    static final String ADDRESS = "addr_test1wqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8q7v5r8s";

    @Test
    void depositPayoutAndForcedBindingsCompileWithTheExecutorsComponentId() {
        BindingCatalogSession session = session();
        BindingIrV1 ir = BindingDocumentCompiler.compile(document("payments"), session);
        assertThat(ir.components().getFirst().ownedTopics()).containsExactly("asset-payments.issuer",
                "asset-payments.kyc", "~governance/asset-payments", "~l1/anchor", "~l1/deposits", "~l1/exitmode",
                "~l1/forced", "~l1/payouts", "~l1/shardboot");
        assertThat(ir.bindings()).extracting(BindingIrV1.Binding::eventId).containsExactly(
                "asset-payments.deposit.recorded.v1", "asset-payments.payout.confirmed.v1",
                "asset-payments.forced.recorded.v1");
        assertThat(session.validate(ir)).isNotNull();
    }

    /**
     * Codex P5 (Fable M12): the authoring catalog probes a document's component as the node constructs it, with its
     * authored id and owned topics, so on a settling node (whose executor names the component) the payments probe is
     * available; and the id is part of the probe's identity.
     */
    @Test
    void theAuthoringCatalogProbesTheComponentWithItsIdOnASettlingNode() {
        var authored = BindingDocumentCompiler.authoredComponents(BindingDocumentCompiler.parseDocument(
                document("payments")));
        List<Map<String, Object>> instances = BindingAuthoringCatalog.instances(session(), authored, List.of(),
                java.util.Set.of(), false);
        assertThat(instances).filteredOn(instance -> "asset-payments".equals(instance.get("machineId")))
                .singleElement().satisfies(instance -> {
                    assertThat(instance.get("status")).as(String.valueOf(instance.get("diagnostic")))
                            .isEqualTo("available");
                    assertThat(instance.get("componentIds")).isEqualTo(List.of("payments"));
                });
        // Another component id is another probe: here its executor names "payments", so it cannot settle.
        var other = BindingDocumentCompiler.authoredComponents(BindingDocumentCompiler.parseDocument(
                document("shop")));
        assertThat(BindingAuthoringCatalog.instances(session(), other, List.of(), java.util.Set.of(), false))
                .filteredOn(instance -> "asset-payments".equals(instance.get("machineId")))
                .singleElement().satisfies(instance -> assertThat(instance.get("status"))
                        .isEqualTo("construction-failed"));
    }

    @Test
    void aComponentIdTooLongForTheScriptsFailsAtCompileTime() {
        assertThatThrownBy(() -> BindingDocumentCompiler.compile(document("payments-component-ids"), session()))
                .hasStackTraceContaining("longer than 21 characters");
    }

    private static String document(String id) {
        return """
                components:
                  - id: %s
                    machine: asset-payments
                    topic: shop.payments.v1
                    ownedTopics: [~l1/deposits, ~l1/payouts, ~l1/exitmode, ~l1/forced, ~l1/anchor, ~l1/shardboot,
                                  ~governance/asset-payments, asset-payments.issuer, asset-payments.kyc]
                    config:
                      domain.address-network-id: 0
                      domain.network-magic: 42
                      domain.genesis-id: "%s"
                      deposit-observer-id: deposits
                      payout-observer-id: payouts
                      exit-mode-observer-id: exitmode
                      forced.observer-id: forced
                      anchor-observer-id: anchor
                      shard-bootstrap-observer-id: shardboot
                      vaults: {bytesHex: "%s"}
                  - {id: marks, machine: ordered-log, topic: marks.v1}
                bindings:
                  - id: deposit-mark
                    from: {component: %s, event: asset-payments.deposit.recorded.v1}
                    to: {component: marks, command: append, rawBody: depositId}
                  - id: payout-mark
                    from: {component: %s, event: asset-payments.payout.confirmed.v1}
                    to: {component: marks, command: append, rawBody: claimId}
                  - id: forced-mark
                    from: {component: %s, event: asset-payments.forced.recorded.v1}
                    to: {component: marks, command: append, rawBody: requestId}
                """.formatted(id, GENESIS, vaults(), id, id, id);
    }

    /** One ADA vault as the component's canonical vault list ({@code vaults}). */
    private static String vaults() {
        byte[] entry = org.yanoproject.x.framework.api.appchain.transition.TransitionScalars.encode(Map.of(
                "asset", "lovelace", "script-hash", SCRIPT, "address", ADDRESS));
        byte[] array = new byte[2 + 2 + entry.length];
        array[0] = (byte) 0x81;
        array[1] = 0x58;
        array[2] = (byte) entry.length;
        System.arraycopy(entry, 0, array, 3, entry.length);
        return java.util.HexFormat.of().formatHex(java.util.Arrays.copyOf(array, 3 + entry.length));
    }

    private static BindingCatalogSession session() {
        Map<String, String> settings = new LinkedHashMap<>(StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF,
                new byte[32]).settings());
        observer(settings, "deposits", "asset-vault-deposit-v1", true);
        observer(settings, "payouts", "asset-vault-payout-v1", true);
        observer(settings, "forced", "asset-forced-withdrawal-v1", false);
        // The gateway readiness observers every payments chain reads: the shard bootstraps and the pinned anchor.
        observer(settings, "shardboot", "asset-shard-bootstrap-v1", true);
        settings.put("observers.anchor.type", "asset-anchor-v1");
        Map.of("thread-policy-id", "51".repeat(28), "thread-asset-name", "7061796d656e7473",
                "script-hash", "52".repeat(28), "genesis-id", GENESIS, "application-id", "declarative-composite",
                "commitment-profile", "mpf-blake2b256-v1", "format-fingerprint", "44".repeat(32))
                .forEach((key, value) -> {
                    settings.put("observers.anchor.anchor." + key, value);
                    settings.put("anchor-profile.pinned." + key, value);
                });
        settings.put("observers.forced.forced-inbox.policy-id", "f1".repeat(28));
        settings.put("observers.exitmode.type", "asset-exit-mode-v1");
        settings.put("observers.exitmode.exit-mode.policy-id", "d1".repeat(28));
        settings.put("observers.exitmode.exit-mode.script-hash", "31".repeat(28));
        // A settling node: its executor names the component whose key layout the scripts use.
        settings.put("effects.executors.asset-settlement.owner", "false");
        settings.put("effects.executors.asset-settlement.component-id", "payments");
        settings.put("effects.executors.asset-settlement.forced-inbox.policy-id", "f1".repeat(28));
        var consensus = new AppChainConsensusProfile(2, 65536, 100, 1048576, 1, 1,
                AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS, false, false, 0, 0, 0, 0,
                FinalityGate.APP_FINAL, EffectOutcomeCommitment.PER_EFFECT, true, List.of());
        return new BindingCatalogSession(new Registry(), new BindingCatalogSession.ContextInput(CHAIN, settings,
                consensus, new AppChainMembershipEpoch(0, List.of("11".repeat(32)), 1)));
    }

    private static void observer(Map<String, String> settings, String id, String type, boolean vaults) {
        String o = "observers." + id + ".";
        settings.put(o + "type", type);
        settings.put(o + "domain.address-network-id", "0");
        settings.put(o + "domain.network-magic", "42");
        settings.put(o + "domain.chain-id", CHAIN);
        settings.put(o + "domain.genesis-id", GENESIS);
        settings.put(o + "min-stability-depth", "1");
        if (vaults) {
            settings.put(o + "vaults.0.asset", "lovelace");
            settings.put(o + "vaults.0.script-hash", SCRIPT);
            settings.put(o + "vaults.0.address", ADDRESS);
        }
    }

    private static final class Registry implements PluginProviderRegistry {
        private final Map<String, AppStateMachineProvider> providers = Map.of(
                BindingCatalogSession.MACHINE, new DeclarativeCompositeProvider(),
                "asset-payments", new AssetPaymentsStateMachineProvider());
        @Override public <P> Optional<P> find(Class<P> type, String selector) {
            return type == AppStateMachineProvider.class
                    ? Optional.ofNullable(providers.get(selector)).map(type::cast) : Optional.empty();
        }
        @Override public <P> List<String> names(Class<P> type) {
            return type == AppStateMachineProvider.class ? providers.keySet().stream().sorted().toList() : List.of();
        }
    }
}
