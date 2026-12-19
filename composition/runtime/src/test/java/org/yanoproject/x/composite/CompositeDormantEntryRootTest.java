package org.yanoproject.x.composite;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dormant catalog entry (installed ahead of its activation) must not change the state root. On classic
 * JMT a delete of an absent key still changes the root, so per-block quota cleanup must not touch counters
 * of components or workflows that never ran.
 */
class CompositeDormantEntryRootTest {
    private static final String CHAIN = "dormant-entry-root";
    private static final long SEED = 91;
    private static final ComponentDescriptor RECORDS = descriptor("records", "records.v1", 1);
    private static final ComponentDescriptor AUDIT = descriptor("audit", "audit.v1", 1);
    private static final WorkflowDescriptor AUDIT_WORKFLOW = new WorkflowDescriptor(
            "records-audit", "1.0.0", "records.workflow.v1", 1, 0,
            List.of(RECORDS.generation(), AUDIT.generation()), 1);
    private static final CompositeProfile GENESIS = CompositeProfile.of(
            "records", "1", List.of(RECORDS));
    private static final CompositeProfile DORMANT = new CompositeProfile(
            1, "records-audited", "2", List.of(RECORDS, AUDIT), List.of(AUDIT_WORKFLOW),
            List.of(), org.yanoproject.x.composite.contracts.AggregateQueryLimitsV1.DEFAULT);

    @Test
    void classicJmtRootsDoNotDependOnADormantCatalogEntry() {
        Map<Long, String> genesisOnly = roots(false);
        Map<Long, String> withDormant = roots(true);

        assertThat(genesisOnly).containsOnlyKeys(1L, 2L);
        assertThat(withDormant).isEqualTo(genesisOnly);
    }

    private static Map<Long, String> roots(boolean withDormant) {
        byte[] sender = new byte[32];
        new Random(SEED ^ 0x5EED).nextBytes(sender);
        AppChainMembershipEpoch membership = new AppChainMembershipEpoch(
                0, List.of(HexFormat.of().formatHex(sender)), 1);
        Map<String, String> settings = new LinkedHashMap<>(Map.of(
                "effects.enabled", "true",
                "effects.max-per-block", "4",
                "effects.result-window-blocks", "3",
                "membership.mode", "governed",
                "machines.composite.profile-mode", "governed",
                "machines.composite.profile-governance.min-activation-lag", "2",
                "machines.composite.profile-governance.proposal-ttl-blocks", "20",
                "machines.composite.profile-governance.max-epochs", "10"));
        byte[] genesisId = new byte[32];
        Arrays.fill(genesisId, (byte) 0x31);
        settings.putAll(StateCommitmentIdentity.explicit(StateCommitmentProfiles.CLASSIC_JMT, genesisId).settings());

        StateMachineConformance.Result result = StateMachineConformance.builder(
                        new Provider(withDormant, membership))
                .chainId(CHAIN)
                .settings(settings)
                .blocks(2)
                .messagesPerBlock(1)
                .seed(SEED)
                .runs(2)
                // Height 1 emits an effect (a quota counter is written and cleared); height 2 does not.
                .messageGenerator((height, index, random) -> new StateMachineConformance.CorpusMessage(
                        "records.v1", new byte[]{(byte) height}))
                .run();
        assertThat(result.deterministic()).isTrue();
        assertThat(result.outcomesPerRun().getFirst().get(1L).effectHashes()).hasSize(1);
        assertThat(result.outcomesPerRun().getFirst().get(2L).effectHashes()).isEmpty();
        Map<Long, String> roots = new LinkedHashMap<>();
        result.outcomesPerRun().getFirst().forEach((height, outcome) -> roots.put(height, outcome.root()));
        return roots;
    }

    private static ComponentDescriptor descriptor(String id, String topic, int maxEffectsPerBlock) {
        return new ComponentDescriptor(id, "1.0.0", "config", id + "-state-v1",
                1, 0, List.of(topic), List.of("get"), maxEffectsPerBlock);
    }

    private record Provider(boolean withDormant, AppChainMembershipEpoch membership)
            implements AppStateMachineProvider {
        @Override public String id() { return "dormant-entry-root"; }

        @Override
        public AppStateMachine create() {
            throw new IllegalStateException("requires chain context");
        }

        @Override
        public AppStateMachine create(AppStateMachineContext context) {
            AppChainConsensusProfile limits = context.consensusProfile().orElseThrow();
            EffectOnFirstByte records = new EffectOnFirstByte(RECORDS);
            List<CompositeProfileCatalog.Entry> entries = new ArrayList<>();
            entries.add(new CompositeProfileCatalog.Entry(GENESIS, List.of(records), List.of()));
            if (withDormant) {
                entries.add(new CompositeProfileCatalog.Entry(DORMANT,
                        List.of(records, new EffectOnFirstByte(AUDIT)),
                        List.of(new NoopWorkflow(AUDIT_WORKFLOW))));
            }
            CompositeProfileCatalog catalog = new CompositeProfileCatalog(entries,
                    limits.effectsMaxPerBlock(), (int) limits.effectsResultWindowBlocks());
            AppStateMachineContext governed = new AppStateMachineContext() {
                @Override public String chainId() { return context.chainId(); }
                @Override public Map<String, String> settings() { return context.settings(); }
                @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                    return context.consensusProfile();
                }
                @Override public Optional<AppChainMembershipView> membershipView() {
                    return Optional.of(ignored -> membership);
                }
            };
            return CompositeStateMachine.create(id(), governed, catalog, GENESIS.digest());
        }
    }

    /** Records each message and emits one effect for a message whose first byte is 1. */
    private record EffectOnFirstByte(ComponentDescriptor descriptor) implements TestCompositeMachine {
        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state, AppEffectEmitter effects) {
            execution.messages().forEach(message -> {
                state.put(new byte[]{1}, message.getBody());
                if (message.getBody()[0] == 1) {
                    effects.emit(new EffectIntent("test.effect", new byte[]{1}, "records",
                            FinalityGate.APP_FINAL, ResultPolicy.NONE, 0, null));
                }
            });
        }
    }

    private record NoopWorkflow(WorkflowDescriptor descriptor) implements CompositeWorkflow {
        @Override
        public void apply(AppBlockExecutionContext execution, CompositeWorkflowContext context) {
        }
    }
}
