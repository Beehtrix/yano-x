package org.yanoproject.x.composite.bindings;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.CompositeStateKeys;
import org.yanoproject.x.composite.CompositeStateMachine;
import org.yanoproject.x.composite.bindings.CascadeHarness.MemoryState;
import org.yanoproject.x.composite.bindings.CascadeHarness.RecordKernel;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingSourceV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineResolver;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.testkit.AppChainTestProfiles;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-066 D8 framework items 1, 2 and 7 through the declarative provider: owned topics reach the component's own
 * apply, chain-level settings are forwarded to the child, and the active profile's subscriptions reach the component
 * per block, so its after-commit events fire in the same block after its step.
 */
class DeclarativeOwnedTopicsTest {
    private static final String EVENT = "deposit.recorded.v1";

    @Test
    void ownedTopicsReachTheComponentAndItsEventsFireAfterItsStep() {
        Fixture fixture = new Fixture(true);
        CompositeStateMachine machine = (CompositeStateMachine) new DeclarativeCompositeProvider().create(fixture);
        assertThat(machine.profile().components().getFirst().topics())
                .containsExactly("vault.deposits", "~governance/vault");
        assertThat(machine.validatePrivilegedSystemSubmission("~governance/vault", new byte[]{1}).isAccepted())
                .isTrue();
        assertThat(machine.validatePrivilegedSystemSubmission("~governance/other", new byte[]{1}).isAccepted())
                .isFalse();

        MemoryState state = new MemoryState();
        AppMessage deposit = message(1, "vault.deposits", new byte[]{9, 9});
        List<OutcomeRecordV1> outcomes = apply(machine, state, 1, deposit);
        assertThat(fixture.vault.routed).containsExactly("vault.deposits");
        // ADR-071 T10: the after-commit cascade leaves its receipt as an outcome record only; the bindings workflow
        // writes no receipt key and no claim key (an owned-topic message reaches the component, not a cascade).
        assertThat(CascadeHarness.receiptBytes(outcomes, deposit.getMessageId())).isEmpty();
        assertThat(CascadeHarness.receiptBytes(outcomes, EventBindingWorkflow.afterSourceId("vault", 0)))
                .isPresent();
        for (String reserved : List.of("~composite/workflow-state/v1/", "~composite/workflow-claim/v1/")) {
            String prefix = HexFormat.of().formatHex(reserved.getBytes(StandardCharsets.US_ASCII));
            assertThat(state.values.keySet()).noneMatch(key -> key.startsWith(prefix));
        }
        assertThat(fixture.vault.subscriptions).containsExactly(
                Optional.of(new AfterCommitEvents.Subscription(Set.of(EVENT), 1)));
        byte[] derived = EventBindingWorkflow.derivedId(EventBindingWorkflow.afterSourceId("vault", 0), "credit", 1);
        assertThat(state.get(CompositeStateKeys.componentKey("ledger", derived))).isPresent();
        assertThat(state.get(CompositeStateKeys.componentKey("vault", AfterCommitEvents.headerKey())))
                .map(bytes -> TransitionScalars.decode(bytes).get("count")).contains(0L);
    }

    @Test
    void withoutASubscribingBindingTheQueueIsNeverWritten() {
        Fixture fixture = new Fixture(false);
        CompositeStateMachine machine = (CompositeStateMachine) new DeclarativeCompositeProvider().create(fixture);
        MemoryState state = new MemoryState();
        apply(machine, state, 1, message(1, "vault.deposits", new byte[]{9}));
        assertThat(fixture.vault.subscriptions).containsExactly(Optional.empty());
        assertThat(state.values.keySet()).noneMatch(key -> key.contains(HexFormat.of().formatHex(
                AfterCommitEvents.PREFIX.getBytes(StandardCharsets.US_ASCII))));
        assertThat(state.get(CompositeStateKeys.componentKey("vault", "deposit".getBytes(StandardCharsets.US_ASCII))))
                .isPresent();
    }

    @Test
    void chainLevelSettingsAreForwardedAndComponentSettingsComeOnlyFromTheProfile() {
        Fixture fixture = new Fixture(true);
        new DeclarativeCompositeProvider().create(fixture);
        Map<String, String> child = fixture.children.get("vault").settings();
        assertThat(child).containsEntry("observers.deposits.type", "asset-vault-deposit-v1")
                .containsEntry("anchor-profile.pinned.genesis-id", "ab")
                .containsEntry("effects.executors.asset-settlement.network", "x")
                .doesNotContainKeys("machines.vault.uncommitted", "unrelated.setting", "membership.mode");
        assertThat(fixture.children.get("vault").anchorMaxIntervalMs()).hasValue(60_000);
        assertThat(fixture.children.get("vault").componentId()).contains("vault");
        assertThat(fixture.children.get("ledger").componentId()).contains("ledger");
        assertThat(DeclarativeCompositeProvider.childSettings(Map.of("observers.a.type", "t", "other", "o"),
                "m", Map.of("bytes", new byte[]{1, 2}, "number", 3L))).containsExactly(
                Map.entry("machines.m.bytes", "0102"), Map.entry("machines.m.number", "3"),
                Map.entry("observers.a.type", "t"));
    }

    /** Codex N11: owned topics are part of a component generation, so changing them needs a new generation. */
    @Test
    void changedOwnedTopicsNeedANewComponentGeneration() {
        BindingIrV1 first = document(true);
        var vault = first.components().getFirst();
        BindingIrV1 moved = new BindingIrV1(List.of(vault.withOwnedTopics(List.of("vault.deposits")),
                first.components().get(1)), List.of(), first.bindings(), first.limits(), 5);
        Fixture fixture = new Fixture(true, moved);
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(fixture))
                .hasMessageContaining("component changes require a new generation height: vault");
    }

    /** Fable M7: an after-commit cascade that can reach an effect needs a workflow effect quota of at least 2. */
    @Test
    void anAfterCommitCascadeReachingAnEffectNeedsTwoEffectSlots() {
        BindingIrV1 base = document(true);
        var notify = new BindingIrV1.Binding("notify", "ledger", "recorded.v1", List.of(),
                new BindingIrV1.EffectTarget("notify", "app-final", "none", 0, BindingIrV1.Mapping.identity()));
        List<BindingIrV1.Binding> bindings = new ArrayList<>(base.bindings());
        bindings.add(notify);
        BindingIrV1 none = new BindingIrV1(base.components(), List.of(), bindings, base.limits(), 1);
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(new Fixture(none)))
                .hasMessageContaining("effect quota of at least 2");
        var ledger = base.components().get(1);
        BindingIrV1 two = new BindingIrV1(List.of(base.components().getFirst(), new BindingIrV1.Component(
                ledger.id(), ledger.machineId(), ledger.ingressTopic(), ledger.configuration(), 2)), List.of(),
                bindings, base.limits(), 1);
        assertThat(new DeclarativeCompositeProvider().create(new Fixture(two))).isInstanceOf(
                CompositeStateMachine.class);
    }

    private static List<OutcomeRecordV1> apply(CompositeStateMachine machine, AppStateWriter state, long height,
                                               AppMessage... messages) {
        AppBlock block = new AppBlock(1, "chain", height, new byte[32], 0, new byte[0], height, new byte[32],
                new byte[32], List.of(messages), new byte[32], FinalityCert.empty());
        OutcomeBuffer buffer = new OutcomeBuffer(height);
        machine.apply(AppBlockExecutionContext.fromValidatedBlock(block).withOutcomes(buffer, machine.id()),
                state, AppEffectEmitter.rejecting("unused"));
        return buffer.records();
    }

    private static AppMessage message(int identity, String topic, byte[] body) {
        return CascadeHarness.message(identity, topic, body);
    }

    private static BindingIrV1 document(boolean bound) {
        List<BindingIrV1.Binding> bindings = new ArrayList<>();
        if (bound) {
            bindings.add(new BindingIrV1.Binding("credit", "vault", EVENT, List.of(),
                    new BindingIrV1.CommandTarget("ledger", "transfer", BindingIrV1.Mapping.fields(List.of(
                            new BindingIrV1.Assignment("amount", new BindingSourceV1.Field("amount")),
                            new BindingIrV1.Assignment("memo", new BindingSourceV1.Literal("deposit")))))));
        }
        return new BindingIrV1(List.of(
                new BindingIrV1.Component("vault", "vault", "vault.command.v1", Map.of(), 0, 1, List.of(), Map.of(),
                        List.of("vault.deposits", "~governance/vault")),
                new BindingIrV1.Component("ledger", "ledger", "ledger.command.v1",
                        Map.of("tier", new BindingSourceV1.Literal("standard")), 0)),
                List.of(), bindings, BindingIrV1.Limits.DEFAULT, 1);
    }

    /** A component whose own apply records a deposit and offers its after-commit event. */
    private static final class Vault implements AppStateMachine {
        final List<String> routed = new ArrayList<>();
        final List<Optional<AfterCommitEvents.Subscription>> subscriptions = new ArrayList<>();
        @Override public String id() { return "vault"; }
        @Override public Optional<TransitionKernel<?, ?>> transitionKernel() {
            return Optional.of(new AfterCommitDrainTest.VaultKernel());
        }
        @Override public AdmissionResult validatePrivilegedSystemSubmission(String topic, byte[] body) {
            return "~governance/vault".equals(topic) ? AdmissionResult.accept() : AdmissionResult.reject("not mine");
        }
        @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                    AppEffectEmitter effects) {
            subscriptions.add(execution.afterCommitSubscription());
            List<AppMessage> messages = execution.messages();
            for (int index = 0; index < messages.size(); index++) {
                AppMessage message = messages.get(index);
                routed.add(message.getTopic());
                state.put("deposit".getBytes(StandardCharsets.US_ASCII), message.getBody());
                Map<String, Object> event = new LinkedHashMap<>();
                event.put("depositId", message.getMessageId());
                event.put("amount", (long) message.getBody().length);
                AfterCommitEvents.offer(AfterCommitEvents.Store.of(state),
                        execution.afterCommitSubscription().orElse(null), EVENT, TransitionScalars.encode(event),
                        new AfterCommitEvents.Origin(message.getSender(), execution.block().height(),
                                execution.originalMessageIndex(index)));
            }
        }
    }

    private static final class Fixture implements AppStateMachineContext {
        final Vault vault = new Vault();
        final Map<String, AppStateMachineContext> children = new LinkedHashMap<>();
        private final Map<String, String> settings = new LinkedHashMap<>();

        Fixture(boolean bound) {
            this(document(bound));
        }

        Fixture(BindingIrV1 document) {
            settings.put(DeclarativeCompositeProvider.IR_SETTING, HexFormat.of().formatHex(document.encode()));
            common();
        }

        /** A governed catalog of the genesis document and one dormant replacement. */
        Fixture(boolean bound, BindingIrV1 replacement) {
            this(document(bound));
            settings.put("membership.mode", "governed");
            settings.put("machines.composite.profile-mode", "governed");
            settings.put("machines.composite.binding-ir-catalog[0]", HexFormat.of().formatHex(replacement.encode()));
        }

        private void common() {
            settings.put("observers.deposits.type", "asset-vault-deposit-v1");
            settings.put("anchor-profile.pinned.genesis-id", "ab");
            settings.put("effects.executors.asset-settlement.network", "x");
            settings.put("machines.vault.uncommitted", "must-not-leak");
            settings.put("unrelated.setting", "must-not-leak");
        }
        @Override public String chainId() { return "chain"; }
        @Override public Map<String, String> settings() { return Map.copyOf(settings); }
        @Override public Optional<AppChainConsensusProfile> consensusProfile() {
            return Optional.of(AppChainTestProfiles.enabledEffects(10));
        }
        @Override public OptionalLong anchorMaxIntervalMs() { return OptionalLong.of(60_000); }
        @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainMembershipView> membershipView() {
            return Optional.of(height -> new org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch(0,
                    List.of("01".repeat(32)), 1));
        }
        @Override public Optional<AppStateMachineResolver> stateMachineResolver() {
            return Optional.of((id, context) -> {
                children.put(id, context);
                if (id.equals("vault")) return vault;
                RecordKernel ledger = new RecordKernel();
                ledger.selfId = "ledger";
                return new AppStateMachine() {
                    @Override public String id() { return "ledger"; }
                    @Override public Optional<TransitionKernel<?, ?>> transitionKernel() {
                        return Optional.of(ledger);
                    }
                    @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                                AppEffectEmitter effects) { }
                };
            });
        }
    }
}
