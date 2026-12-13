package org.yanoproject.x.composite.bindings;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.testkit.AppChainTestProfiles;
import org.yanoproject.x.composite.CompositeStateKeys;
import org.yanoproject.x.composite.CompositeStateMachine;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Call;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Field;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Literal;
import org.yanoproject.x.composite.contracts.BindingExpressionV1.Scope;
import org.yanoproject.x.composite.contracts.BindingExpressionV1;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingSourceV1;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineResolver;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.OrderedLogKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeclarativeCompositeProviderTest {
    @Test
    void bindingReceiptsAreNotServedByQueries() {
        // ADR-071 D2: receipts are outcome records, served by the framework outcome route, not read from state.
        var machine = new DeclarativeCompositeProvider().create(new Context(document(1, "records.v1")));
        AppQueryContext state = new AppQueryContext() {
            @Override public long committedHeight() { return 1; }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
        };
        String suffix = "2a" + "00".repeat(31);
        for (String path : List.of("composite/binding-receipt-v1/" + suffix,
                "composite/binding-receipt-key-v1/" + suffix)) {
            assertThatThrownBy(() -> machine.query(path, new byte[0], state))
                    .isInstanceOfSatisfying(AppQueryException.class,
                            failure -> assertThat(failure.code()).isEqualTo(AppQueryException.Code.UNSUPPORTED));
        }
    }

    @Test
    void manifestRequiresVerifiedTopicViewApiLevel() throws IOException {
        try (var manifest = getClass().getResourceAsStream(
                "/META-INF/yano/plugins/org.yanoproject.x.composite.json")) {
            assertThat(manifest).isNotNull();
            assertThat(new String(manifest.readAllBytes(), StandardCharsets.UTF_8))
                    .containsPattern("\"minLevel\"\\s*:\\s*13\\b");
        }
    }

    @Test
    void retainedSchemaTwoProfileRejectsChangedIrOnStartup() {
        var provider = new DeclarativeCompositeProvider();
        var original = (CompositeStateMachine) provider.create(new Context(document(1, "records.v1")));
        assertThat(original.profile().schemaVersion()).isEqualTo(2);
        assertThat(original.profile().profileVersion()).isEqualTo("1.3.0");
        assertThat(original.profile().workflows().getFirst().semanticVersion()).isEqualTo("1.3.0");
        byte[] committed = original.profile().canonicalBytes();
        AppStateReader retained = new AppStateReader() {
            @Override public Optional<byte[]> get(byte[] key) {
                return java.util.Arrays.equals(key, CompositeStateKeys.profileMarkerKey())
                        ? Optional.of(committed.clone()) : Optional.empty();
            }
            @Override public byte[] stateRoot() {
                byte[] root = new byte[32];
                root[0] = 1;
                return root;
            }
        };
        var info = new AppChainInfo("chain", "00", 1);
        assertThatCode(() -> provider.create(new Context(document(1, "records.v1"))).init(retained, info))
                .doesNotThrowAnyException();
        var changed = (CompositeStateMachine) provider.create(new Context(document(1, "records.v2")));
        assertThat(changed.profile().canonicalBytes()).isNotEqualTo(committed);
        assertThatThrownBy(() -> changed.init(retained, info)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("retained composite profile marker");
    }

    @Test
    void governedCatalogReusesUnchangedComponentAndSeparatesWorkflowGenerations() {
        var fixture = new Context(document(1, "records.v1"), document(2, "records.v2"));
        assertThatCode(() -> new DeclarativeCompositeProvider().create(fixture)).doesNotThrowAnyException();
        assertThat(fixture.constructions).isEqualTo(1);
    }

    @Test
    void changedProgramCannotRedefineTheSameWorkflowGeneration() {
        var fixture = new Context(document(1, "records.v1"), document(1, "records.v2"));
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(fixture))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("binding changes require a new workflow generation height");
    }

    @Test
    void aReplacementOfAConfigurationPinnedComponentMustKeepItsConfiguration() {
        var changed = new Context(pinned(1), pinned(5));
        changed.configurationIds.addAll(List.of("aa", "bb"));
        assertThatThrownBy(() -> new DeclarativeCompositeProvider().create(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("component records generations at heights 1 and 5 have different"
                        + " asset-payments settings")
                .hasMessageContaining("could not restart");
        var kept = new Context(pinned(1), pinned(5));
        kept.configurationIds.addAll(List.of("aa", "aa"));
        assertThatCode(() -> new DeclarativeCompositeProvider().create(kept)).doesNotThrowAnyException();
        assertThat(kept.constructions).isEqualTo(2);
    }

    @Test
    void componentSettingsAreIsolatedFromNodeSettingsAndNestedResolution() {
        var fixture = new Context(document(1, "records.v1"));
        new DeclarativeCompositeProvider().create(fixture);
        assertThat(fixture.child.settings()).isEmpty();
        assertThat(fixture.child.stateMachineResolver()).isEmpty();
        assertThat(fixture.child.chainId()).isEqualTo("chain");
    }

    @Test
    void workflowCannotStartBeforeItsParticipant() {
        assertThatThrownBy(() -> new BindingIrV1(List.of(new BindingIrV1.Component(
                "records", "ordered-log", "records.v1", Map.of(), 0, 10)), List.of(), BindingIrV1.Limits.DEFAULT, 9))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot precede");
    }

    @Test
    void manifestListsRuleAttachmentsWithSlotStaticnessReadsAndWritesInTheBindingsEntry() {
        var arrivals = new BindingIrV1.AdmissionRule("arrivals", "DIRECT_FORBIDDEN", null, List.of(),
                List.of(clause(new Field(Scope.CONTEXT, "derived"))));
        var positive = new BindingIrV1.AdmissionRule("positive", "NOT_POSITIVE", null,
                List.of(new BindingIrV1.Parameter("limit", BindingIrV1.ParameterType.INTEGER, null)),
                List.of(clause(new Call("gt", List.of(new Field(Scope.PARAMS, "limit"), new Literal(0L))))));
        var records = new BindingIrV1.Component("records", "ordered-log", "records.v1", Map.of(), 0, 1, List.of(
                new BindingIrV1.RuleAttachment("positive", Map.of("limit", new BindingSourceV1.Literal(3L))),
                new BindingIrV1.RuleAttachment("arrivals", Map.of())));
        var document = new BindingIrV1(List.of(records), List.of(arrivals, positive), List.of(),
                BindingIrV1.Limits.DEFAULT, 1);
        var machine = new DeclarativeCompositeProvider().create(new Context(document));
        var entries = machine.capabilityManifest().crossCutting().stream()
                .filter(entry -> entry.capabilityId().equals("declarative-event-bindings")).toList();
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().attributes()).containsEntry("admission.records.00.rule", "positive")
                .containsEntry("admission.records.00.command", "*")
                .containsEntry("admission.records.00.deny", "NOT_POSITIVE")
                .containsEntry("admission.records.00.slot", "admission")
                .containsEntry("admission.records.00.static", "true")
                .containsEntry("admission.records.01.rule", "arrivals")
                .containsEntry("admission.records.01.slot", "admission")
                .containsEntry("admission.records.01.static", "false")
                .containsEntry("admission.records.00.reads", "false")
                .containsEntry("admission.records.00.writes", "false");
    }

    private static BindingIrV1.ExpressionClause clause(BindingExpressionV1.Node condition) {
        return new BindingIrV1.ExpressionClause(new BindingExpressionV1(BindingExpressionV1.Type.BOOLEAN, condition));
    }

    private static BindingIrV1 document(long generation, String topic) {
        return new BindingIrV1(List.of(new BindingIrV1.Component("records", "ordered-log", topic, Map.of(), 0)),
                List.of(), BindingIrV1.Limits.DEFAULT, generation);
    }

    /** A generation of a component whose machine pins its configuration at creation. */
    private static BindingIrV1 pinned(long fromHeight) {
        return new BindingIrV1(List.of(new BindingIrV1.Component("records", "asset-payments", "records.v1", Map.of(),
                0, fromHeight)), List.of(), BindingIrV1.Limits.DEFAULT, fromHeight);
    }

    private static final class Context implements AppStateMachineContext {
        private final Map<String, String> settings = new LinkedHashMap<>();
        /** The manifest configuration id of each construction in turn; the default manifest when empty. */
        private final Deque<String> configurationIds = new ArrayDeque<>();
        private int constructions;
        private AppStateMachineContext child;
        Context(BindingIrV1... documents) {
            settings.put(DeclarativeCompositeProvider.IR_SETTING, HexFormat.of().formatHex(documents[0].encode()));
            settings.put("machines.ordered-log.uncommitted-local-setting", "must-not-leak");
            if (documents.length > 1) {
                settings.put("membership.mode", "governed");
                settings.put("machines.composite.profile-mode", "governed");
            }
            for (int i = 1; i < documents.length; i++) {
                settings.put("machines.composite.binding-ir-catalog[" + (i - 1) + "]",
                        HexFormat.of().formatHex(documents[i].encode()));
            }
        }
        @Override public String chainId() { return "chain"; }
        @Override public Map<String, String> settings() { return Map.copyOf(settings); }
        @Override public Optional<AppChainConsensusProfile> consensusProfile() {
            return Optional.of(AppChainTestProfiles.enabledEffects(10));
        }
        @Override public Optional<AppChainMembershipView> membershipView() {
            return Optional.of(height -> new AppChainMembershipEpoch(0, List.of("01".repeat(32)), 1));
        }
        @Override public Optional<AppStateMachineResolver> stateMachineResolver() {
            return Optional.of((id, context) -> {
                constructions++;
                child = context;
                String configurationId = configurationIds.poll();
                return new AppStateMachine() {
                    // The production contract: the resolver returns the machine it was asked for.
                    @Override public String id() { return id; }
                    @Override public AppCapabilityManifest capabilityManifest() {
                        if (configurationId == null) return AppCapabilityManifest.application(id);
                        return AppCapabilityManifest.builder(id, "1.0.0").component(new AppCapabilityManifest.Component(
                                id, "1.0.0", configurationId, "application/v1", List.of(), List.of(),
                                AppCapabilityManifest.Origin.INTRINSIC)).build();
                    }
                    @Override public Optional<TransitionKernel<?, ?>> transitionKernel() {
                        return Optional.of(new OrderedLogKernel());
                    }
                    @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                                AppEffectEmitter effects) {
                        throw new AssertionError("workflow owns all ingress");
                    }
                };
            });
        }
    }
}
