package org.yanoproject.x.composite;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;
import org.yanoproject.x.composite.contracts.CompositeGovernanceStatusV1;
import org.yanoproject.x.composite.contracts.CompositeProfileEpochV1;
import org.yanoproject.x.composite.contracts.CompositeProfileGovernanceV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.testkit.AppChainTestProfiles;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompositeProfileGovernanceTest {
    private static final String A = hex(1);
    private static final String B = hex(2);
    private static final String C = hex(3);
    private static final byte[] VALUE_KEY = new byte[]{1};

    @Test
    void thresholdAndAllMemberReadinessActivateExactCatalogProfileAtHeight() {
        ComponentDescriptor oldDescriptor = descriptor("records", "1.0.0", 1, "records.v1");
        ComponentDescriptor nextDescriptor = descriptor("records", "2.0.0", 8, "records.v2");
        RecordingComponent oldComponent = new RecordingComponent(oldDescriptor);
        RecordingComponent nextComponent = new RecordingComponent(nextDescriptor);
        CompositeProfile oldProfile = CompositeProfile.of(
                "records-direct", "1", List.of(oldDescriptor));
        CompositeProfile nextProfile = CompositeProfile.of(
                "records-gated", "2", List.of(nextDescriptor));
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(Map.of(
                "effects.enabled", "true", "effects.max-per-block", "4",
                "effects.result-window-blocks", "3"));
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(oldProfile, List.of(oldComponent), List.of()),
                new CompositeProfileCatalog.Entry(nextProfile, List.of(nextComponent), List.of())),
                4, 3);
        CompositeStateMachine machine = CompositeStateMachine.create(context(limits), catalog,
                oldProfile.digest());
        MemoryState state = new MemoryState();

        apply(machine, state, 1);
        CompositeProfileEpochV1 genesis = CompositeProfileEpochV1.decode(machine.query(
                "composite/profile-epoch-v1", new byte[0], state));
        assertThat(genesis.epochNumber()).isZero();
        assertThat(genesis.canonicalProfileBytes()).containsExactly(oldProfile.canonicalBytes());
        assertThat(machine.operationalStatus())
                .containsEntry("currentMembershipDigest",
                        HexFormat.of().formatHex(membership().digest()))
                .containsEntry("currentMembershipThreshold", 2)
                .containsEntry("catalogReady", true);

        byte[] proposalId = filled(9);
        CompositeProfileGovernanceV1.Begin begin = new CompositeProfileGovernanceV1.Begin(
                proposalId, oldProfile.digest(), membership().digest(), nextProfile.digest(),
                nextProfile.canonicalBytes().length, 1, 8, 12);
        apply(machine, state, 2,
                command(A, begin),
                command(A, new CompositeProfileGovernanceV1.Chunk(
                        proposalId, 0, nextProfile.canonicalBytes())));
        apply(machine, state, 3,
                command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));

        byte[] proposalHash = CompositeProfileGovernanceV1.proposalHash("chain", begin);
        apply(machine, state, 4,
                command(A, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(B, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(A, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())),
                command(B, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())));
        CompositeGovernanceStatusV1 waiting = status(machine, state);
        assertThat(waiting.proposal().statusCode()).isEqualTo(1);

        apply(machine, state, 5,
                command(C, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())));
        assertThat(status(machine, state).proposal().statusCode()).isEqualTo(2);

        assertThat(machine.validateForBlock(
                business(A, "records.v1", new byte[]{7}), 7, state).isAccepted()).isTrue();
        assertThat(machine.validateForBlock(
                business(A, "records.v2", new byte[]{7}), 7, state).isAccepted()).isFalse();
        assertThat(machine.validateForBlock(
                business(A, "records.v1", new byte[]{8}), 8, state).isAccepted()).isFalse();
        assertThat(machine.validateForBlock(
                business(A, "records.v2", new byte[]{8}), 8, state).isAccepted()).isTrue();

        apply(machine, state, 7, business(A, "records.v1", new byte[]{7}));
        assertThat(state.get(CompositeStateKeys.componentKey("records", VALUE_KEY)))
                .contains(new byte[]{7});
        apply(machine, state, 8,
                business(A, "records.v1", new byte[]{99}),
                business(A, "records.v2", new byte[]{8}));

        assertThat(state.get(CompositeStateKeys.componentKey("records", VALUE_KEY)))
                .contains(new byte[]{8});
        assertThat(machine.query("composite/active-profile-v1", new byte[0], state))
                .containsExactly(nextProfile.canonicalBytes());
        assertThat(machine.validateForBlock(
                business(A, "records.v1", new byte[]{9}), 9, state).isAccepted()).isFalse();
        assertThat(machine.validateForBlock(
                business(A, "records.v2", new byte[]{9}), 9, state).isAccepted()).isTrue();
        CompositeGovernanceStatusV1 active = status(machine, state);
        assertThat(active.currentEpoch()).isEqualTo(1);
        assertThat(active.activeFromHeight()).isEqualTo(8);
        assertThat(active.proposal()).isNull();
        assertThat(active.drains()).singleElement().satisfies(drain -> {
            assertThat(drain.componentId()).isEqualTo("records");
            assertThat(drain.throughHeight()).isEqualTo(11);
        });
        CompositeProfileEpochV1 epoch = CompositeProfileEpochV1.decode(machine.query(
                "composite/profile-epoch-v1", ByteBuffer.allocate(8).putLong(1).array(), state));
        assertThat(epoch.previousProfileDigest()).containsExactly(oldProfile.digest());
        assertThat(epoch.proposalHash()).containsExactly(proposalHash);
    }

    /**
     * ADR-066 D8, framework item 6: a profile change that retires a component retaining custody is never scheduled.
     * The check reads the target's executables, so it runs once every member has attested READY.
     */
    @Test
    void aProfileChangeThatRetiresACustodyComponentIsRefused() {
        ComponentDescriptor custody = descriptor("vault", "1.0.0", 1, "vault.v1");
        ComponentDescriptor other = descriptor("records", "1.0.0", 1, "records.v1");
        RecordingComponent vault = new RecordingComponent(custody, true);
        RecordingComponent records = new RecordingComponent(other);
        CompositeProfile withVault = CompositeProfile.of("with-vault", "1", List.of(custody, other));
        CompositeProfile withoutVault = CompositeProfile.of("without-vault", "2", List.of(other));
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(Map.of(
                "effects.enabled", "true", "effects.max-per-block", "4",
                "effects.result-window-blocks", "3"));
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(withVault, List.of(vault, records), List.of()),
                new CompositeProfileCatalog.Entry(withoutVault, List.of(records), List.of())), 4, 3);
        CompositeStateMachine machine = CompositeStateMachine.create(context(limits), catalog, withVault.digest());
        MemoryState state = new MemoryState();
        apply(machine, state, 1);
        byte[] proposalId = filled(9);
        CompositeProfileGovernanceV1.Begin begin = new CompositeProfileGovernanceV1.Begin(
                proposalId, withVault.digest(), membership().digest(), withoutVault.digest(),
                withoutVault.canonicalBytes().length, 1, 8, 12);
        apply(machine, state, 2, command(A, begin),
                command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, withoutVault.canonicalBytes())));
        apply(machine, state, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
        approveAndReady(machine, state, begin, withoutVault);
        assertThat(status(machine, state).proposal()).isNull();

        // The same change without the custody flag seals.
        RecordingComponent plain = new RecordingComponent(custody);
        CompositeProfileCatalog plainCatalog = new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(withVault, List.of(plain, records), List.of()),
                new CompositeProfileCatalog.Entry(withoutVault, List.of(records), List.of())), 4, 3);
        CompositeStateMachine control = CompositeStateMachine.create(context(limits), plainCatalog,
                withVault.digest());
        MemoryState controlState = new MemoryState();
        apply(control, controlState, 1);
        apply(control, controlState, 2, command(A, begin),
                command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, withoutVault.canonicalBytes())));
        apply(control, controlState, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
        approveAndReady(control, controlState, begin, withoutVault);
        assertThat(status(control, controlState).proposal().statusCode()).isEqualTo(2);

        // Codex N9: a replacement generation of the custody component that starts after the switch leaves a gap.
        ComponentDescriptor late = descriptor("vault", "2.0.0", 10, "vault.v2");
        CompositeProfile gapped = CompositeProfile.of("gapped", "3", List.of(late, other));
        CompositeProfileCatalog gapCatalog = new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(withVault, List.of(vault, records), List.of()),
                new CompositeProfileCatalog.Entry(gapped, List.of(new RecordingComponent(late, true), records),
                        List.of())), 4, 3);
        CompositeStateMachine gap = CompositeStateMachine.create(context(limits), gapCatalog, withVault.digest());
        MemoryState gapState = new MemoryState();
        apply(gap, gapState, 1);
        CompositeProfileGovernanceV1.Begin gapBegin = new CompositeProfileGovernanceV1.Begin(
                proposalId, withVault.digest(), membership().digest(), gapped.digest(),
                gapped.canonicalBytes().length, 1, 8, 12);
        apply(gap, gapState, 2, command(A, gapBegin),
                command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, gapped.canonicalBytes())));
        apply(gap, gapState, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
        approveAndReady(gap, gapState, gapBegin, gapped);
        assertThat(status(gap, gapState).proposal()).isNull();

        // Codex P3: a same-id replacement that does not retain custody could be retired by a later transition, so
        // a catalog with one is refused at construction; a custody-retaining replacement is accepted.
        ComponentDescriptor next = descriptor("vault", "2.0.0", 8, "vault.v2");
        CompositeProfile replaced = CompositeProfile.of("replaced", "4", List.of(next, other));
        assertThatThrownBy(() -> CompositeStateMachine.create(context(limits), new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(withVault, List.of(vault, records), List.of()),
                new CompositeProfileCatalog.Entry(replaced, List.of(new RecordingComponent(next), records),
                        List.of())), 4, 3), withVault.digest()))
                .hasMessageContaining("keeps it in every later generation: vault 2.0.0 at 8");
        CompositeStateMachine kept = CompositeStateMachine.create(context(limits), new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(withVault, List.of(vault, records), List.of()),
                new CompositeProfileCatalog.Entry(replaced, List.of(new RecordingComponent(next, true), records),
                        List.of())), 4, 3), withVault.digest());
        MemoryState keptState = new MemoryState();
        apply(kept, keptState, 1);
        CompositeProfileGovernanceV1.Begin keptBegin = new CompositeProfileGovernanceV1.Begin(
                proposalId, withVault.digest(), membership().digest(), replaced.digest(),
                replaced.canonicalBytes().length, 1, 8, 12);
        apply(kept, keptState, 2, command(A, keptBegin),
                command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, replaced.canonicalBytes())));
        apply(kept, keptState, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
        approveAndReady(kept, keptState, keptBegin, replaced);
        assertThat(status(kept, keptState).proposal().statusCode()).isEqualTo(2);

        // A catalog profile that ends a custody component is refused at construction.
        ComponentDescriptor ending = new ComponentDescriptor("vault", "1.0.0", "config", "records-state-v1", 1, 9,
                List.of("vault.v1"), List.of("get"), 1);
        CompositeProfile ended = CompositeProfile.of("ended", "1", List.of(ending));
        assertThatThrownBy(() -> CompositeStateMachine.create(context(limits), new CompositeProfileCatalog(List.of(
                new CompositeProfileCatalog.Entry(ended, List.of(new RecordingComponent(ending, true)), List.of())),
                4, 3), ended.digest())).hasMessageContaining("retains custody");
    }

    /**
     * ADR-059 additions 13 and 15: retention and disclosure are genesis-pinned. An activation that keeps them goes
     * through with outcomes outstanding on both sides of the boundary; one that changes either is never scheduled,
     * and a dormant catalog entry never contributes.
     */
    @Test
    void outcomeRetentionAndDisclosureArePinnedAtGenesis() {
        long year = 365L * 86_400_000L;
        List<DisclosureRule> rules =
                List.of(DisclosureRule.prefix("claim/"));
        ComponentDescriptor oldDescriptor = descriptor("records", "1.0.0", 1, "records.v1");
        ComponentDescriptor nextDescriptor = descriptor("records", "2.0.0", 8, "records.v2");
        OutcomeComponent old = new OutcomeComponent(oldDescriptor, OptionalLong.of(year), rules);
        OutcomeComponent same = new OutcomeComponent(nextDescriptor, OptionalLong.of(year), rules);
        OutcomeComponent longer = new OutcomeComponent(nextDescriptor, OptionalLong.of(2 * year), rules);
        OutcomeComponent wider = new OutcomeComponent(nextDescriptor, OptionalLong.of(year),
                List.of(DisclosureRule.prefix("c")));
        CompositeProfile oldProfile = CompositeProfile.of("records-direct", "1", List.of(oldDescriptor));
        CompositeProfile nextProfile = CompositeProfile.of("records-gated", "2", List.of(nextDescriptor));
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(Map.of(
                "effects.enabled", "true", "effects.max-per-block", "4",
                "effects.result-window-blocks", "3"));

        for (OutcomeComponent refused : List.of(longer, wider)) {
            CompositeStateMachine machine = CompositeStateMachine.create(context(limits),
                    new CompositeProfileCatalog(List.of(
                            new CompositeProfileCatalog.Entry(oldProfile, List.of(old), List.of()),
                            new CompositeProfileCatalog.Entry(nextProfile, List.of(refused), List.of())), 4, 3),
                    oldProfile.digest());
            MemoryState state = new MemoryState();
            apply(machine, state, 1);
            assertThat(machine.outcomeRetentionMs(state)).as("a dormant entry never contributes").hasValue(year);
            assertThat(machine.publicStatePrefixes()).containsExactly(rules.getFirst().inComponent("records"));
            byte[] proposalId = filled(9);
            CompositeProfileGovernanceV1.Begin begin = new CompositeProfileGovernanceV1.Begin(
                    proposalId, oldProfile.digest(), membership().digest(), nextProfile.digest(),
                    nextProfile.canonicalBytes().length, 1, 8, 12);
            apply(machine, state, 2, command(A, begin),
                    command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, nextProfile.canonicalBytes())));
            apply(machine, state, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
            assertThat(status(machine, state).proposal().statusCode()).as("sealed").isEqualTo(1);
            approveAndReady(machine, state, begin, nextProfile);
            assertThat(status(machine, state).proposal()).as("refused when every member is ready").isNull();
        }

        CompositeStateMachine machine = CompositeStateMachine.create(context(limits),
                new CompositeProfileCatalog(List.of(
                        new CompositeProfileCatalog.Entry(oldProfile, List.of(old), List.of()),
                        new CompositeProfileCatalog.Entry(nextProfile, List.of(same), List.of())), 4, 3),
                oldProfile.digest());
        MemoryState state = new MemoryState();
        apply(machine, state, 1);
        byte[] proposalId = filled(9);
        CompositeProfileGovernanceV1.Begin begin = new CompositeProfileGovernanceV1.Begin(
                proposalId, oldProfile.digest(), membership().digest(), nextProfile.digest(),
                nextProfile.canonicalBytes().length, 1, 8, 12);
        apply(machine, state, 2, command(A, begin),
                command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, nextProfile.canonicalBytes())));
        apply(machine, state, 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
        byte[] proposalHash = CompositeProfileGovernanceV1.proposalHash("chain", begin);
        apply(machine, state, 4,
                command(A, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(B, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(A, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())),
                command(B, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())),
                command(C, new CompositeProfileGovernanceV1.Ready(proposalHash, nextProfile.digest())));
        var before = applyWithOutcomes(machine, state, 7, business(A, "records.v1", new byte[]{7}));
        var after = applyWithOutcomes(machine, state, 8, business(A, "records.v2", new byte[]{8}));
        assertThat(machine.query("composite/active-profile-v1", new byte[0], state))
                .containsExactly(nextProfile.canonicalBytes());
        assertThat(before.records()).singleElement().satisfies(record -> assertThat(record.source())
                .isEqualTo("records"));
        assertThat(after.records()).singleElement().satisfies(record -> assertThat(record.lookupKey())
                .containsExactly(8));
        assertThat(machine.outcomeRetentionMs(state)).as("unchanged across the activation").hasValue(year);
        assertThat(machine.publicStatePrefixes()).containsExactly(rules.getFirst().inComponent("records"));
    }

    /**
     * ADR-015 7.2: a member may seal, approve and stay SEALED before it deploys the target bundle. Sealing reads
     * only the staged bytes and committed state, never the local catalog, so a member without the target entry
     * commits the same state; checks that need the target's executables wait for every member's READY.
     */
    @Test
    void sealingNeverDependsOnTheLocalCatalog() {
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(Map.of(
                "effects.enabled", "true", "effects.max-per-block", "4",
                "effects.result-window-blocks", "3"));
        // Outcome pins (ADR-059 additions 13 and 15).
        ComponentDescriptor oldDescriptor = descriptor("records", "1.0.0", 1, "records.v1");
        ComponentDescriptor nextDescriptor = descriptor("records", "2.0.0", 8, "records.v2");
        CompositeProfile oldProfile = CompositeProfile.of("records-direct", "1", List.of(oldDescriptor));
        CompositeProfile nextProfile = CompositeProfile.of("records-gated", "2", List.of(nextDescriptor));
        RecordingComponent old = new RecordingComponent(oldDescriptor);
        assertSealsWithoutTargetEntry(limits, oldProfile, nextProfile,
                new CompositeProfileCatalog.Entry(oldProfile, List.of(old), List.of()),
                new CompositeProfileCatalog.Entry(nextProfile,
                        List.of(new RecordingComponent(nextDescriptor)), List.of()));
        // Custody retention (ADR-066 D8): the target keeps the custody component in a new generation.
        ComponentDescriptor vault = descriptor("vault", "1.0.0", 1, "vault.v1");
        ComponentDescriptor nextVault = descriptor("vault", "2.0.0", 8, "vault.v2");
        CompositeProfile withVault = CompositeProfile.of("with-vault", "1", List.of(vault, oldDescriptor));
        CompositeProfile replaced = CompositeProfile.of("replaced", "2", List.of(nextVault, oldDescriptor));
        assertSealsWithoutTargetEntry(limits, withVault, replaced,
                new CompositeProfileCatalog.Entry(withVault,
                        List.of(new RecordingComponent(vault, true), old), List.of()),
                new CompositeProfileCatalog.Entry(replaced,
                        List.of(new RecordingComponent(nextVault, true), old), List.of()));
    }

    private static void approveAndReady(CompositeStateMachine machine,
                                        MemoryState state,
                                        CompositeProfileGovernanceV1.Begin begin,
                                        CompositeProfile target) {
        byte[] proposalHash = CompositeProfileGovernanceV1.proposalHash("chain", begin);
        apply(machine, state, 4,
                command(A, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(B, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                command(A, new CompositeProfileGovernanceV1.Ready(proposalHash, target.digest())),
                command(B, new CompositeProfileGovernanceV1.Ready(proposalHash, target.digest())),
                command(C, new CompositeProfileGovernanceV1.Ready(proposalHash, target.digest())));
    }

    private static void assertSealsWithoutTargetEntry(AppChainConsensusProfile limits,
                                                      CompositeProfile base,
                                                      CompositeProfile target,
                                                      CompositeProfileCatalog.Entry baseEntry,
                                                      CompositeProfileCatalog.Entry targetEntry) {
        CompositeStateMachine deployed = CompositeStateMachine.create(context(limits),
                new CompositeProfileCatalog(List.of(baseEntry, targetEntry), 4, 3), base.digest());
        CompositeStateMachine notYetDeployed = CompositeStateMachine.create(context(limits),
                new CompositeProfileCatalog(List.of(baseEntry), 4, 3), base.digest());
        MemoryState deployedState = new MemoryState();
        MemoryState notYetDeployedState = new MemoryState();
        byte[] proposalId = filled(9);
        CompositeProfileGovernanceV1.Begin begin = new CompositeProfileGovernanceV1.Begin(
                proposalId, base.digest(), membership().digest(), target.digest(),
                target.canonicalBytes().length, 1, 8, 12);
        byte[] proposalHash = CompositeProfileGovernanceV1.proposalHash("chain", begin);
        for (var node : List.of(Map.entry(deployed, deployedState),
                Map.entry(notYetDeployed, notYetDeployedState))) {
            apply(node.getKey(), node.getValue(), 1);
            apply(node.getKey(), node.getValue(), 2, command(A, begin),
                    command(A, new CompositeProfileGovernanceV1.Chunk(proposalId, 0, target.canonicalBytes())));
            apply(node.getKey(), node.getValue(), 3, command(A, new CompositeProfileGovernanceV1.Seal(proposalId)));
            apply(node.getKey(), node.getValue(), 4,
                    command(A, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                    command(B, new CompositeProfileGovernanceV1.Approve(proposalHash)),
                    command(A, new CompositeProfileGovernanceV1.Ready(proposalHash, target.digest())));
            assertThat(status(node.getKey(), node.getValue()).proposal().statusCode()).as("sealed").isEqualTo(1);
        }
        assertThat(notYetDeployedState.values.keySet()).isEqualTo(deployedState.values.keySet());
        deployedState.values.forEach((key, value) ->
                assertThat(notYetDeployedState.values.get(key)).as(key).containsExactly(value));
    }

    private static OutcomeBuffer applyWithOutcomes(
            CompositeStateMachine machine, MemoryState state, long height, AppMessage... messages) {
        state.height = height;
        var buffer = new OutcomeBuffer(height);
        machine.apply(block(height, List.of(messages)).withOutcomes(buffer, machine.id()), state,
                AppEffectEmitter.rejecting("unused"));
        return buffer;
    }

    private static final class OutcomeComponent implements TestCompositeMachine {
        private final ComponentDescriptor descriptor;
        private final OptionalLong retention;
        private final List<DisclosureRule> rules;

        private OutcomeComponent(ComponentDescriptor descriptor, OptionalLong retention,
                                 List<DisclosureRule> rules) {
            this.descriptor = descriptor;
            this.retention = retention;
            this.rules = rules;
        }

        @Override public ComponentDescriptor descriptor() { return descriptor; }
        @Override public OptionalLong outcomeRetentionMs(
                AppStateReader committed) { return retention; }
        @Override public List<DisclosureRule>
        publicStatePrefixes() { return rules; }

        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                          AppEffectEmitter effects) {
            for (AppMessage message : execution.messages()) {
                state.put(VALUE_KEY, message.getBody());
                execution.outcomes().emit(message.getBody(), message.getBody());
            }
        }
    }

    private static CompositeGovernanceStatusV1 status(
            CompositeStateMachine machine, MemoryState state) {
        return CompositeGovernanceStatusV1.decode(
                machine.query("composite/governance-v1", new byte[0], state));
    }

    private static AppStateMachineContext context(AppChainConsensusProfile limits) {
        return new AppStateMachineContext() {
            @Override public String chainId() { return "chain"; }
            @Override public Map<String, String> settings() {
                return Map.of(
                        "membership.mode", "governed",
                        "machines.composite.profile-mode", "governed",
                        "machines.composite.profile-governance.min-activation-lag", "2",
                        "machines.composite.profile-governance.proposal-ttl-blocks", "20",
                        "machines.composite.profile-governance.max-epochs", "10");
            }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                return Optional.of(limits);
            }
            @Override public Optional<org.yanoproject.x.framework.api.appchain.AppChainMembershipView>
            membershipView() {
                return Optional.of(ignored -> membership());
            }
        };
    }

    private static AppChainMembershipEpoch membership() {
        return new AppChainMembershipEpoch(0, List.of(A, B, C), 2);
    }

    private static ComponentDescriptor descriptor(
            String id, String version, long fromHeight, String topic) {
        return new ComponentDescriptor(id, version, "config", "records-state-v1",
                fromHeight, 0, List.of(topic), List.of("get"), 1);
    }

    private static void apply(CompositeStateMachine machine,
                              MemoryState state,
                              long height,
                              AppMessage... messages) {
        state.height = height;
        machine.apply(block(height, List.of(messages)), state,
                AppEffectEmitter.rejecting("unused"));
    }

    private static AppBlockExecutionContext block(long height, List<AppMessage> messages) {
        return AppBlockExecutionContext.fromValidatedBlock(new AppBlock(
                1, "chain", height, new byte[32], 0, new byte[0], height,
                new byte[32], new byte[32], messages, new byte[32], FinalityCert.empty()));
    }

    private static AppMessage command(String sender, CompositeProfileGovernanceV1.Command command) {
        return message(sender, CompositeProfileGovernanceV1.TOPIC, command.encode());
    }

    private static AppMessage business(String sender, String topic, byte[] body) {
        return message(sender, topic, body);
    }

    private static AppMessage message(String sender, String topic, byte[] body) {
        return AppMessage.builder().messageId(filled(4)).chainId("chain").topic(topic)
                .sender(HexFormat.of().parseHex(sender)).senderSeq(1).expiresAt(1_000)
                .body(body).authScheme(1).authProof(new byte[64]).build();
    }

    private static byte[] filled(int value) {
        byte[] result = new byte[32];
        Arrays.fill(result, (byte) value);
        return result;
    }

    private static String hex(int value) {
        return HexFormat.of().formatHex(filled(value));
    }

    private static final class RecordingComponent implements TestCompositeMachine {
        private final ComponentDescriptor descriptor;
        private final boolean custody;

        private RecordingComponent(ComponentDescriptor descriptor) {
            this(descriptor, false);
        }

        private RecordingComponent(ComponentDescriptor descriptor, boolean custody) {
            this.descriptor = descriptor;
            this.custody = custody;
        }

        @Override public boolean retainsCustody() { return custody; }

        @Override public ComponentDescriptor descriptor() { return descriptor; }

        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                          AppEffectEmitter effects) {
            AppBlock block = execution.block();
            for (AppMessage message : execution.messages()) state.put(VALUE_KEY, message.getBody());
        }

        @Override
        public byte[] query(String path, byte[] params, AppQueryContext state) {
            return state.get(VALUE_KEY).orElse(new byte[0]);
        }
    }

    private static final class MemoryState implements AppStateWriter, AppQueryContext {
        private final Map<String, byte[]> values = new HashMap<>();
        private long height;

        @Override public Optional<byte[]> get(byte[] key) {
            byte[] value = values.get(HexFormat.of().formatHex(key));
            return value == null ? Optional.empty() : Optional.of(value.clone());
        }
        @Override public byte[] stateRoot() {
            return values.isEmpty() ? new byte[32] : CompositeCommitmentV1.profileDigest(new byte[]{1});
        }
        @Override public void put(byte[] key, byte[] value) {
            values.put(HexFormat.of().formatHex(key), value.clone());
        }
        @Override public void delete(byte[] key) { values.remove(HexFormat.of().formatHex(key)); }
        @Override public long committedHeight() { return height; }
    }
}
