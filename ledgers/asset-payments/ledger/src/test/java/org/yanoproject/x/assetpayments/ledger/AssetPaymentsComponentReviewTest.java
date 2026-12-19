package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.plugin.spi.PluginCallbackScope;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.composite.CompositeProfileCatalog;
import org.yanoproject.x.composite.CompositeStateMachine;
import org.yanoproject.x.composite.bindings.DeclarativeCompositeProvider;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineResolver;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.host.AppLedgerKindBindings;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/** ADR-066 D8 (M3 review): the payments component's construction and step-staging safeguards. */
class AssetPaymentsComponentReviewTest {
    static final String M = "machines.asset-payments.";

    /** Fable M1: a payments component always configures the escape hatch. */
    @Test
    void aComponentWithoutTheEscapeHatchIsRefused() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsPayoutTest.settings());
        settings.keySet().removeIf(key -> key.startsWith(M + "forced."));
        settings.put(M + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings))
                .hasMessageContaining("a composite payments component needs the escape hatch");
        Map<String, String> hatch = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        hatch.put(M + "component-id", "payments");
        assertThat(AssetPaymentsSettings.parse(CHAIN, hatch).componentId()).contains("payments");
    }

    /** Codex N4, Fable M6: only a composite gives the ledger a component id. */
    @Test
    void aStandaloneChainCannotConfigureAComponentId() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put(M + "component-id", "payments");
        AppStateMachineContext standalone = new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return settings; }
        };
        assertThatThrownBy(() -> AssetPaymentsStateMachineProvider.settings(standalone))
                .hasMessageContaining("is set only by a composite");
    }

    /** Codex N5, Fable M4: owned topics cover the ledger's topics and never include the intent topic. */
    @Test
    void ownedTopicsMustCoverTheLedgersTopicsAndExcludeTheIntentTopic() {
        Map<String, String> settings = AssetPaymentsCompositeTest.chainSettings();
        List<String> owned = AssetPaymentsCompositeTest.owned(settings);
        assertThat(owned).contains("~l1/deposits", "~l1/payouts", "~l1/forced", "~l1/" + OpenVaultFixture.EXIT,
                "~governance/asset-payments", "asset-payments.issuer", "asset-payments.kyc")
                .doesNotContain(AssetPaymentsContract.INTENT_TOPIC);
        List<String> missing = new ArrayList<>(owned);
        missing.remove("~l1/payouts");
        assertThatThrownBy(() -> construct(settings, missing)).hasStackTraceContaining("missing [~l1/payouts]");
        List<String> withIntents = new ArrayList<>(owned);
        withIntents.add(AssetPaymentsContract.INTENT_TOPIC);
        assertThatThrownBy(() -> construct(settings, withIntents.stream().sorted().toList()))
                .hasStackTraceContaining("cannot own " + AssetPaymentsContract.INTENT_TOPIC);
        assertThat(construct(settings, owned)).isNotNull();
    }

    /** Codex N5: in component mode the machine's own apply never executes an intent. */
    @Test
    void aComponentIgnoresTheIntentTopicInItsOwnApply() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put(M + "component-id", "payments");
        AppStateMachine component = PaymentsHarness.machine(settings);
        AppStateMachine standalone = PaymentsHarness.machine(AssetPaymentsForcedWithdrawalTest.dedicated());
        TestWallet alice = TestWallet.of(1);
        byte[] register = owner(alice, envelope(alice.accountId(),
                org.yanoproject.x.walletauth.WalletAuthorizer.REGISTER_ACCOUNT,
                new org.yanoproject.x.walletauth.IntentEnvelopeV1.Owner(), 1, T0 + 60_000,
                org.yanoproject.x.assetpayments.contracts.PaymentsBodies.REGISTER_ACCOUNT)).encode();
        Memory componentState = new Memory();
        Memory standaloneState = new Memory();
        AppBlockExecutionContext block = block(1, message(AssetPaymentsContract.INTENT_TOPIC, register));
        var componentOutcomes = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer(1);
        var standaloneOutcomes = new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer(1);
        component.apply(block.withOutcomes(componentOutcomes, "payments"), componentState,
                AppEffectEmitter.rejecting("unused"));
        standalone.apply(block.withOutcomes(standaloneOutcomes, standalone.id()), standaloneState,
                AppEffectEmitter.rejecting("unused"));
        // ADR-059 r28: the standalone ledger emits the receipt; the component's own apply emits nothing.
        assertThat(standaloneOutcomes.records()).hasSize(1);
        assertThat(componentOutcomes.records()).isEmpty();
        assertThat(standaloneState.get(AssetPaymentsContract.accountKey(alice.accountId()))).isPresent();
        assertThat(componentState.get(AssetPaymentsContract.accountKey(alice.accountId()))).isEmpty();
    }

    /** Codex N6, Fable M2: a store failure while queueing an event fails the block; it is never a dropped event. */
    @Test
    void aStoreFailureWhileQueueingAnEventFailsTheBlock() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put(M + "component-id", "payments");
        AppStateMachine machine = PaymentsHarness.machine(settings);
        TestWallet alice = TestWallet.of(1);
        Memory state = new Memory();
        machine.apply(block(1), state, AppEffectEmitter.rejecting("unused"));
        AssetPaymentsStateMachineTest deposits = new AssetPaymentsStateMachineTest();
        Message deposit = deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 5)))[0];
        var subscription = new AfterCommitEvents.Subscription(Set.of(AssetPaymentsKernel.DEPOSIT_RECORDED), 1);
        RuntimeException unavailable = new IllegalStateException("store unavailable");
        state.failing = AfterCommitEvents.headerKey();
        state.failure = unavailable;
        AppBlockExecutionContext context = block(2, message(deposit.topic(), deposit.body()))
                .withAfterCommitSubscription(subscription);
        assertThatThrownBy(() -> machine.apply(context, state, AppEffectEmitter.rejecting("unused")))
                .isSameAs(unavailable);
    }

    /** Codex N14: a governed claim reported in governed() too fires once, from its PAID claim result. */
    @Test
    void aPayoutEventComesOnlyFromPaidClaimResults() {
        Hash32 claimId = Hash32.of(filled(32, 0x44));
        ClaimLeafV1 leaf = new ClaimLeafV1(claimId, USDM_VAULT, ClaimKind.USER_WITHDRAWAL,
                AssetValue.single(USDM, BigInteger.TEN), BigInteger.ZERO, filled(29, 0x61), 1, T0);
        var result = new PayoutConfirmation.Result(PayoutConfirmation.Disposition.RECORDED, List.of(
                new PayoutConfirmation.ClaimResult(claimId, PayoutConfirmation.Outcome.PAID, null,
                        Optional.of(leaf))), List.of(new PayoutConfirmation.GovernedPayout(leaf)), false, "confirmed");
        assertThat(AssetPaymentsStateMachine.newlyPaid(result)).containsExactly(leaf);
    }

    /**
     * Codex N2: through the host's catalog facade, the payments machine still retains custody and still needs an
     * effect slot, so a composite built from the installed plugin refuses a zero effect quota.
     */
    @Test
    void theInstalledPluginKeepsTheCompositeSafeguards() {
        var installed = new AppLedgerKindBindings.StateMachine().facade(new AssetPaymentsStateMachineProvider(),
                new IdentityScope());
        Map<String, String> settings = AssetPaymentsCompositeTest.chainSettings();
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        BindingIrV1.Component zero = AssetPaymentsCompositeTest.paymentsComponent(configuration, List.of());
        BindingIrV1.Component one = new BindingIrV1.Component(zero.id(), zero.machineId(), zero.ingressTopic(),
                zero.configuration(), 1, 1, List.of(), Map.of(), zero.ownedTopics());
        List<AppStateMachine> built = new ArrayList<>();
        AppStateMachineResolver resolver = (id, context) -> {
            AppStateMachine machine = installed.create(context);
            built.add(machine);
            return machine;
        };
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(context(settings, zero, resolver)))
                .hasMessageContaining("needs maxEffectsPerBlock >= 1");
        assertThat(new DeclarativeCompositeProvider().create(context(settings, one, resolver))).isNotNull();
        assertThat(built).allSatisfy(machine -> {
            assertThat(machine.retainsCustody()).isTrue();
            assertThat(machine.requiredEffectsPerBlock()).isEqualTo(1);
        });
    }

    /**
     * A replacement payments generation with other settings would execute on a fresh node, but its {@code init}
     * refuses the domain record the first generation wrote, so the chain could not restart: the catalog is refused.
     */
    @Test
    void aReplacementGenerationWithOtherSettingsIsRefusedAtConstruction() {
        Map<String, String> settings = AssetPaymentsCompositeTest.chainSettings();
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        BindingIrV1.Component genesis = generation(configuration, 1);
        Map<String, Object> changed = new LinkedHashMap<>(configuration);
        changed.put("exit-delay-ms", String.valueOf(48L * 3_600_000));
        AppStateMachineResolver resolver = (id, context) -> new AssetPaymentsStateMachineProvider().create(context);
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(context(settings, resolver,
                document(genesis), document(generation(changed, 5)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("component payments generations at heights 1 and 5 have different"
                        + " asset-payments settings");
        assertThat(new DeclarativeCompositeProvider().create(context(settings, resolver, document(genesis),
                document(generation(configuration, 5))))).isNotNull();
    }

    /**
     * A domain bundle may assemble each entry on its own and build the catalog itself: the catalog refuses the
     * replacement with other settings there too, and accepts one with the same settings.
     */
    @Test
    void independentlyAssembledEntriesAreCheckedByTheCatalog() {
        Map<String, String> settings = AssetPaymentsCompositeTest.chainSettings();
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        Map<String, Object> changed = new LinkedHashMap<>(configuration);
        changed.put("exit-delay-ms", String.valueOf(48L * 3_600_000));
        AppStateMachineResolver resolver = (id, context) -> new AssetPaymentsStateMachineProvider().create(context);
        BindingIrV1 genesis = document(generation(configuration, 1));
        BindingIrV1 kept = document(generation(configuration, 5));
        BindingIrV1 other = document(generation(changed, 5));
        AppStateMachineContext host = context(settings, resolver, genesis);
        int maxEffects = host.consensusProfile().orElseThrow().effectsMaxPerBlock();
        CompositeProfileCatalog.Entry first = DeclarativeCompositeProvider.entry(host, genesis);
        assertThatThrownBy(() -> new CompositeProfileCatalog(
                List.of(first, DeclarativeCompositeProvider.entry(host, other)), maxEffects))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("component payments generations at heights 1 and 5 have different"
                        + " asset-payments settings");
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(
                List.of(first, DeclarativeCompositeProvider.entry(host, kept)), maxEffects);
        assertThat(CompositeStateMachine.create(context(settings, resolver, genesis, kept), catalog,
                first.profile().digest())).isNotNull();
    }

    private static BindingIrV1.Component generation(Map<String, Object> configuration, long fromHeight) {
        BindingIrV1.Component zero = AssetPaymentsCompositeTest.paymentsComponent(configuration, List.of());
        return new BindingIrV1.Component(zero.id(), zero.machineId(), zero.ingressTopic(), zero.configuration(), 1,
                fromHeight, List.of(), Map.of(), zero.ownedTopics());
    }

    private static BindingIrV1 document(BindingIrV1.Component component) {
        return new BindingIrV1(List.of(component), List.of(), BindingIrV1.Limits.DEFAULT, component.fromHeight());
    }

    private static AppStateMachine construct(Map<String, String> settings, List<String> owned) {
        Map<String, Object> configuration = AssetPaymentsSettings.componentConfigurationOf(settings);
        BindingIrV1.Component zero = AssetPaymentsCompositeTest.paymentsComponent(configuration, List.of(), owned);
        BindingIrV1.Component component = new BindingIrV1.Component(zero.id(), zero.machineId(), zero.ingressTopic(),
                zero.configuration(), 1, 1, List.of(), Map.of(), zero.ownedTopics());
        return new DeclarativeCompositeProvider().create(context(settings, component,
                (id, context) -> new AssetPaymentsStateMachineProvider().create(context)));
    }

    private static AppStateMachineContext context(Map<String, String> chain, BindingIrV1.Component component,
                                                  AppStateMachineResolver resolver) {
        return context(chain, resolver,
                new BindingIrV1(List.of(component), List.of(), BindingIrV1.Limits.DEFAULT, 1));
    }

    /** The genesis document first; any further documents form a governed catalog. */
    private static AppStateMachineContext context(Map<String, String> chain, AppStateMachineResolver resolver,
                                                  BindingIrV1... documents) {
        Map<String, String> settings = new LinkedHashMap<>();
        chain.forEach((key, value) -> {
            if (!key.startsWith("machines.")) settings.put(key, value);
        });
        settings.put(DeclarativeCompositeProvider.IR_SETTING, HexFormat.of().formatHex(documents[0].encode()));
        if (documents.length > 1) {
            settings.put("membership.mode", "governed");
            settings.put("machines.composite.profile-mode", "governed");
        }
        for (int index = 1; index < documents.length; index++) {
            settings.put("machines.composite.binding-ir-catalog[" + (index - 1) + "]",
                    HexFormat.of().formatHex(documents[index].encode()));
        }
        return new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return Map.copyOf(settings); }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                return Optional.of(profile(1, true));
            }
            @Override public Optional<AppChainMembershipView> membershipView() { return Optional.of(MEMBERSHIP); }
            @Override public Optional<AppStateMachineResolver> stateMachineResolver() {
                return Optional.of(resolver);
            }
        };
    }

    private static AppBlockExecutionContext block(long height, AppMessage... messages) {
        return AppBlockExecutionContext.fromValidatedBlock(new AppBlock(1, CHAIN, height, new byte[32], height,
                new byte[32], T0 + height * 1_000, new byte[32], new byte[32], List.of(messages), new byte[32],
                FinalityCert.empty()));
    }

    private static AppMessage message(String topic, byte[] body) {
        byte[] id = new byte[32];
        id[0] = (byte) topic.length();
        id[31] = (byte) body.length;
        return AppMessage.builder().messageId(id).chainId(CHAIN).topic(topic).sender(DEFAULT_SENDER).senderSeq(1)
                .expiresAt(Long.MAX_VALUE).body(body).authScheme(0).authProof(new byte[]{1}).build();
    }

    /** An in-memory state whose put of one key fails as an unavailable store would. */
    private static final class Memory implements AppStateWriter {
        final TreeMap<String, byte[]> values = new TreeMap<>();
        byte[] failing;
        RuntimeException failure;
        @Override public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
        }
        @Override public void put(byte[] key, byte[] value) {
            if (failing != null && java.util.Arrays.equals(key, failing)) throw failure;
            values.put(HexFormat.of().formatHex(key), value.clone());
        }
        @Override public void delete(byte[] key) { values.remove(HexFormat.of().formatHex(key)); }
        @Override public byte[] stateRoot() { return new byte[32]; }
    }

    /** An identity callback scope, as the catalog's scope behaves for an in-process bundle. */
    private static final class IdentityScope implements PluginCallbackScope {
        @Override public String bundleId() { return "org.yanoproject.x.asset-payments"; }
        @Override public String selector() { return AssetPaymentsContract.STATE_MACHINE_ID; }
        @Override public ClassLoader loader() { return getClass().getClassLoader(); }
        @Override public <T, X extends Throwable> T call(Callback<T, X> callback) throws X { return callback.get(); }
        @Override public <X extends Throwable> void run(Action<X> action) throws X { action.run(); }
        @Override public <X extends Throwable> void runCleanup(Action<X> action) throws X { action.run(); }
        @Override public <T> T activation(String action, Supplier<T> supplier) { return supplier.get(); }
        @Override public <T> T product(T product, UnaryOperator<T> wrap) { return wrap.apply(product); }
        @Override public <T> List<T> products(List<T> products, UnaryOperator<T> wrap) {
            return products.stream().map(wrap).toList();
        }
    }
}
