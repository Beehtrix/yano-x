package org.yanoproject.x.roles;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.bindings.BindingCommandView;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.RuleFact;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlans;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.framework.api.appchain.transition.TransitionWorkAccounting;
import org.yanoproject.x.roles.contracts.ActorKeyEpochV1;
import org.yanoproject.x.roles.contracts.ActorKeyProofV1;
import org.yanoproject.x.roles.contracts.ActorRecordV1;
import org.yanoproject.x.roles.contracts.ActorStatementV1;
import org.yanoproject.x.roles.contracts.AdministratorAuthorityV1;
import org.yanoproject.x.roles.contracts.ApprovalPolicyV1;
import org.yanoproject.x.roles.contracts.ApprovalProposalV1;
import org.yanoproject.x.roles.contracts.GenesisActorV1;
import org.yanoproject.x.roles.contracts.GovernedAuthorizationLimitsV1;
import org.yanoproject.x.roles.contracts.GovernedGenesisV1;
import org.yanoproject.x.roles.contracts.OrganizationRecordV1;
import org.yanoproject.x.roles.contracts.RecordStatus;
import org.yanoproject.x.roles.contracts.RoleWorkflowKeys;
import org.yanoproject.x.roles.contracts.SignedActorCommandV1;
import org.yanoproject.x.roles.contracts.StagedActorCommandV1;

import java.util.Arrays;
import java.util.OptionalLong;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class DeclarativeRoleProvidersTest {
    private static final String CHAIN = "declarative-roles";
    private static final byte[] ISSUER_SEED = repeated(1);
    private static final byte[] AUDITOR_SEED = repeated(2);
    private static final byte[] ACTION = {1, 2, 3};
    private static final AppEffectEmitter NO_EFFECTS = AppEffectEmitter.rejecting("no role effects");

    @Test
    void stagesExactProposalActionThenEmitsApprovalOnceAndDeletesStaging() {
        Fixture fixture = new Fixture();
        var propose = command(ActorStatementV1.Action.PROPOSE, "release", 20, ACTION);
        TransitionPlan proposed = fixture.apply(propose, 2);
        assertThat(proposed.events()).isEmpty();
        assertThat(fixture.approvals.get(StagedActorCommandV1.stateKey("release"))).contains(ACTION);
        assertThat(fixture.apply(propose, 3).mutations()).isEmpty();
        TransitionPlan approved = fixture.apply(command(ActorStatementV1.Action.APPROVE,
                "release", 20, new byte[0]), 4);
        assertThat(approved.events()).singleElement().satisfies(event -> {
            assertThat(event.eventId()).isEqualTo(DeclarativeRoleProviders.APPROVED_EVENT);
            var payload = TransitionScalars.decode(event.payload());
            assertThat(payload).containsEntry("proposalId", "release").containsEntry("decisionCount", 1L);
            assertThat((byte[]) payload.get("action")).isEqualTo(ACTION);
        });
        assertThat(fixture.approvals.get(StagedActorCommandV1.stateKey("release"))).isEmpty();
        assertThat(fixture.proposal("release").status()).isEqualTo(ApprovalProposalV1.ProposalStatus.APPROVED);
        // The terminal proposal retains its signed hash, not the deleted transport action; it cannot restage.
        assertThat(fixture.decide(propose, 5)).isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                rejected -> assertThat(rejected.rejection().code()).isEqualTo("CONFLICT"));
        assertThat(fixture.decide(command(ActorStatementV1.Action.APPROVE,
                "release", 20, new byte[0]), 5)).isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                rejected -> assertThat(rejected.rejection().code()).isEqualTo("TERMINAL"));
    }

    @Test
    void changedActionReplayRejectsWithoutReplacingAuthorizedProposalBytes() {
        Fixture fixture = new Fixture();
        fixture.apply(command(ActorStatementV1.Action.PROPOSE, "release", 20, ACTION), 2);
        byte[] proposalBefore = fixture.approvals.get(RoleWorkflowKeys.proposal("release")).orElseThrow();
        assertThat(fixture.decide(command(ActorStatementV1.Action.PROPOSE,
                "release", 20, new byte[]{9}), 3)).isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                rejected -> assertThat(rejected.rejection().code()).isEqualTo("CONFLICT"));
        assertThat(fixture.approvals.get(RoleWorkflowKeys.proposal("release"))).contains(proposalBefore);
        assertThat(fixture.approvals.get(StagedActorCommandV1.stateKey("release"))).contains(ACTION);
    }

    @Test
    void rejectionCancellationAndEmptyBlockExpiryReclaimStagedAction() {
        for (var terminal : List.of(ActorStatementV1.Action.REJECT, ActorStatementV1.Action.CANCEL)) {
            Fixture fixture = new Fixture();
            fixture.apply(command(ActorStatementV1.Action.PROPOSE, "terminal", 20, ACTION), 2);
            assertThat(fixture.apply(command(terminal, "terminal", 20, new byte[0]), 3).events()).isEmpty();
            assertThat(fixture.approvals.get(StagedActorCommandV1.stateKey("terminal"))).isEmpty();
        }
        Fixture expired = new Fixture();
        expired.apply(command(ActorStatementV1.Action.PROPOSE, "expired", 4, ACTION), 2);
        expired.approvalMachine.apply(block(5), expired.approvals, NO_EFFECTS);
        assertThat(expired.approvals.get(StagedActorCommandV1.stateKey("expired"))).isEmpty();
        assertThat(expired.proposal("expired").status()).isEqualTo(ApprovalProposalV1.ProposalStatus.EXPIRED);
    }

    @Test
    void actorLeafOwnsSharedBudgetAndFreshSignatureEvidenceRemainsExplicit() {
        Fixture fixture = new Fixture();
        var actorKernel = fixture.actorMachine.transitionKernel().orElseThrow();
        assertThat(actorKernel.workBudgets()).singleElement().satisfies(budget -> {
            assertThat(budget.id()).isEqualTo(GovernedCryptoWork.BUDGET_ID);
            assertThat(budget.key()).isEqualTo(RoleWorkflowKeys.cryptoWork());
        });
        assertThat(actorKernel.commands()).isEmpty();
        assertThat(actorDecision(actorKernel, fixture.actors))
                .isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                        rejected -> assertThat(rejected.rejection().code())
                                .isEqualTo("ACTOR_GOVERNANCE_ROUTE_REQUIRED"));
        assertThat(fixture.approvalMachine.transitionKernel().orElseThrow().commands().getFirst().fields())
                .anySatisfy(field -> {
                    assertThat(field.name()).isEqualTo("signedCommand");
                    assertThat(field.role()).isEqualTo(CommandDescriptor.Role.EVIDENCE);
                });
        var invalid = command(ActorStatementV1.Action.PROPOSE, "invalid", 20, ACTION);
        invalid = new StagedActorCommandV1(
                SignedActorCommandV1.sign(invalid.command().statement(), AUDITOR_SEED), ACTION);
        assertThat(fixture.decide(invalid, 2)).isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                rejected -> assertThat(rejected.rejection().code()).isEqualTo("INVALID_SIGNATURE"));
        assertThat(fixture.actors.get(RoleWorkflowKeys.cryptoWork())).isPresent();
        assertThat(fixture.approvals.get(RoleWorkflowKeys.proposal("invalid"))).isEmpty();
    }

    /**
     * ADR-031.3 §5.4 conformance: the approval kernel declares one opcode command, so it is command-selectable. Its
     * view round-trips every staged command byte for byte and exposes only the opaque action bytes; the signed
     * command is evidence and never readable by a rule.
     */
    @Test
    void approvalCommandsHaveACanonicalViewExposingOnlyTheActionBytes() {
        var kernel = new Fixture().approvalMachine.transitionKernel().orElseThrow();
        assertThat(BindingCommandView.selectable(kernel.commands())).isTrue();
        for (var staged : List.of(command(ActorStatementV1.Action.PROPOSE, "release", 20, ACTION),
                command(ActorStatementV1.Action.APPROVE, "release", 20, new byte[0]))) {
            var view = BindingCommandView.decode(kernel.commands(),
                    staged.encode());
            assertThat(view.command().commandName()).isEqualTo("actor-command");
            assertThat(view.data()).containsOnlyKeys("action");
            assertThat((byte[]) view.data().get("action")).containsExactly(staged.action());
        }
    }

    /**
     * ADR-031.3 §5.5: the approval kernel's facts are the signer's verified eligibility records and the signed
     * statement. They exist for every approved decision, including an exact replay of the same signed statement
     * in a new message, which {@code decide} verifies again before approving an empty plan.
     */
    @Test
    void approvalFactsAreTheVerifiedSignerRecordsAndTheSignedStatement() {
        Fixture fixture = new Fixture();
        var kernel = fixture.approvalMachine.transitionKernel().orElseThrow();
        assertThat(kernel.ruleFacts()).extracting(RuleFact::name, RuleFact::type).containsExactly(
                tuple("actorId", RuleFact.Type.TEXT), tuple("organizationId", RuleFact.Type.TEXT),
                tuple("roles", RuleFact.Type.TEXT_SET), tuple("action", RuleFact.Type.TEXT),
                tuple("policyId", RuleFact.Type.TEXT), tuple("policyRevision", RuleFact.Type.INTEGER));
        var propose = command(ActorStatementV1.Action.PROPOSE, "release", 20, ACTION);
        Map<String, Object> proposer = Map.of("actorId", "issuer", "organizationId", "org-issuer",
                "roles", List.of("issuer", "registry-admin"), "action", "PROPOSE", "policyId", "release-policy",
                "policyRevision", 1L);
        assertThat(fixture.ruleFacts(propose, 2)).isEqualTo(proposer);
        fixture.apply(propose, 2);
        assertThat(fixture.ruleFacts(propose, 3)).isEqualTo(proposer);
        assertThat(fixture.ruleFacts(command(ActorStatementV1.Action.APPROVE, "release", 20, new byte[0]), 4))
                .isEqualTo(Map.of("actorId", "auditor", "organizationId", "org-auditor",
                        "roles", List.of("auditor", "registry-admin"), "action", "APPROVE",
                        "policyId", "release-policy", "policyRevision", 1L));
    }

    /**
     * A bad signature, a revoked key, an inactive actor, and an inactive or unknown organization all reject in
     * {@code decide}. The engine's verified-fact slot runs only after an approval, so no fact is established.
     */
    @Test
    void unverifiableSignersAreRejectedBeforeAnyFactExists() {
        var propose = command(ActorStatementV1.Action.PROPOSE, "release", 20, ACTION);
        var forged = new StagedActorCommandV1(SignedActorCommandV1.sign(propose.command().statement(),
                AUDITOR_SEED), ACTION);
        assertThat(new Fixture().decide(forged, 2)).isInstanceOfSatisfying(TransitionDecision.Rejected.class,
                rejected -> assertThat(rejected.rejection().code()).isEqualTo("INVALID_SIGNATURE"));
        Map<String, Consumer<Fixture>> tampered = new LinkedHashMap<>();
        tampered.put("revoked key", fixture -> fixture.rewriteIssuer(RecordStatus.ACTIVE, RecordStatus.REVOKED,
                "org-issuer"));
        tampered.put("inactive actor", fixture -> fixture.rewriteIssuer(RecordStatus.SUSPENDED, RecordStatus.ACTIVE,
                "org-issuer"));
        tampered.put("unknown organization", fixture -> fixture.rewriteIssuer(RecordStatus.ACTIVE,
                RecordStatus.ACTIVE, "org-nowhere"));
        tampered.put("inactive organization", fixture -> fixture.actors.put(
                RoleWorkflowKeys.organizationRevision("org-issuer", 1),
                new OrganizationRecordV1("org-issuer", 1, RecordStatus.SUSPENDED, new byte[0]).encode()));
        tampered.forEach((name, tamper) -> {
            Fixture fixture = new Fixture();
            tamper.accept(fixture);
            assertThat(fixture.decide(propose, 2)).as(name).isInstanceOfSatisfying(
                    TransitionDecision.Rejected.class, rejected ->
                            assertThat(rejected.rejection().code()).isEqualTo("UNAUTHORIZED_ACTOR"));
        });
    }

    private static StagedActorCommandV1 command(ActorStatementV1.Action action, String id,
                                               long deadline, byte[] bytes) {
        boolean issuer = action == ActorStatementV1.Action.PROPOSE || action == ActorStatementV1.Action.CANCEL;
        String actor = issuer ? "issuer" : "auditor";
        var statement = new ActorStatementV1(action, CHAIN, id, "release-policy", 1,
                "test.action.v1", repeated(7), deadline, actor, 1, actor + "-key", issuer ? "" : "audit");
        return new StagedActorCommandV1(
                SignedActorCommandV1.sign(statement, issuer ? ISSUER_SEED : AUDITOR_SEED), bytes);
    }

    private static <C, F> TransitionDecision actorDecision(TransitionKernel<C, F> kernel, MemoryState state) {
        C command = kernel.codec().decode(new byte[]{1});
        var context = new TransitionContext(2, 0, 0, new byte[32], "actors", new byte[32]);
        return kernel.decide(command, context, kernel.facts(command, context, state));
    }

    private static GovernedGenesisV1 genesis() {
        var policy = new ApprovalPolicyV1("release-policy", 1, RecordStatus.ACTIVE, List.of("issuer"),
                List.of(new ApprovalPolicyV1.RequiredClause("audit", "auditor", 1,
                        ApprovalPolicyV1.DistinctBy.ACTOR)), ApprovalPolicyV1.RejectionMode.ANY_ELIGIBLE, 100);
        return new GovernedGenesisV1(CHAIN,
                new AdministratorAuthorityV1("admins", 1, List.of("issuer"), 1, 100),
                List.of(new OrganizationRecordV1("org-issuer", 1, RecordStatus.ACTIVE, new byte[0]),
                        new OrganizationRecordV1("org-auditor", 1, RecordStatus.ACTIVE, new byte[0])),
                List.of(actor("issuer", ISSUER_SEED), actor("auditor", AUDITOR_SEED)),
                List.of(), List.of(policy), GovernedAuthorizationLimitsV1.defaults());
    }

    private static GenesisActorV1 actor(String id, byte[] seed) {
        var key = new ActorKeyEpochV1(id + "-key", KeyGenUtil.getPublicKeyFromPrivateKey(seed),
                1, 0, RecordStatus.ACTIVE);
        var actor = new ActorRecordV1(id, "org-" + id, 1, RecordStatus.ACTIVE,
                List.of(id, "registry-admin"), List.of(key), new byte[0]);
        return new GenesisActorV1(actor, List.of(ActorKeyProofV1.sign(CHAIN, id, 1, key, seed)));
    }

    private static AppBlockExecutionContext block(long height) {
        return AppBlockExecutionContext.fromValidatedBlock(new AppBlock(1, CHAIN, height,
                new byte[32], 0, new byte[0], height, new byte[32], new byte[32], List.of(),
                new byte[32], FinalityCert.empty()));
    }

    private static byte[] repeated(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class Fixture {
        final MemoryState actors = new MemoryState();
        final MemoryState approvals = new MemoryState();
        final AppStateMachine actorMachine = new DeclarativeRoleProviders.Actors().create(context());
        final AppStateMachine approvalMachine = new DeclarativeRoleProviders.Approvals().create(context());

        Fixture() {
            actorMachine.apply(block(1), actors, NO_EFFECTS);
            approvalMachine.apply(block(1), approvals, NO_EFFECTS);
        }

        TransitionDecision decide(StagedActorCommandV1 command, long height) {
            return evaluate(approvalMachine.transitionKernel().orElseThrow(), command.encode(), height);
        }

        private <C, F> TransitionDecision evaluate(TransitionKernel<C, F> kernel, byte[] bytes, long height) {
            var context = new TransitionContext(height, 0, 0, new byte[32], "reviews", new byte[32]);
            C command = kernel.codec().decode(bytes);
            kernel.workRequest(command, context).ifPresent(request -> {
                var budget = actorMachine.transitionKernel().orElseThrow().workBudgets().getFirst();
                assertThat(TransitionWorkAccounting.reserve(actors, budget, height, request.units())).isTrue();
            });
            return kernel.decide(command, context, kernel.facts(command, context, approvals, Map.of("actors", actors)));
        }

        /** Decides one command, requires approval, and returns the rule facts from the approving facts. */
        Map<String, Object> ruleFacts(StagedActorCommandV1 command, long height) {
            return ruleFacts(approvalMachine.transitionKernel().orElseThrow(), command.encode(), height);
        }

        private <C, F> Map<String, Object> ruleFacts(TransitionKernel<C, F> kernel, byte[] bytes, long height) {
            var context = new TransitionContext(height, 0, 0, new byte[32], "reviews", new byte[32]);
            C command = kernel.codec().decode(bytes);
            kernel.workRequest(command, context).ifPresent(request -> {
                var budget = actorMachine.transitionKernel().orElseThrow().workBudgets().getFirst();
                assertThat(TransitionWorkAccounting.reserve(actors, budget, height, request.units())).isTrue();
            });
            F facts = kernel.facts(command, context, approvals, Map.of("actors", actors));
            assertThat(kernel.decide(command, context, facts)).isInstanceOf(TransitionDecision.Approved.class);
            return kernel.ruleFactValues(command, context, facts);
        }

        /** Replaces the issuer's genesis actor revision, keeping its key material. */
        void rewriteIssuer(RecordStatus actorStatus, RecordStatus keyStatus, String organizationId) {
            var key = new ActorKeyEpochV1("issuer-key", KeyGenUtil.getPublicKeyFromPrivateKey(ISSUER_SEED), 1, 0,
                    keyStatus);
            actors.put(RoleWorkflowKeys.actorRevision("issuer", 1), new ActorRecordV1("issuer", organizationId, 1,
                    actorStatus, List.of("issuer", "registry-admin"), List.of(key), new byte[0]).encode());
        }

        TransitionPlan apply(StagedActorCommandV1 command, long height) {
            TransitionDecision decision = decide(command, height);
            assertThat(decision).isInstanceOf(TransitionDecision.Approved.class);
            TransitionPlan plan = ((TransitionDecision.Approved) decision).plan();
            TransitionPlans.commit(plan, approvals, NO_EFFECTS);
            return plan;
        }

        ApprovalProposalV1 proposal(String id) {
            return ApprovalProposalV1.decode(approvals.get(RoleWorkflowKeys.proposal(id)).orElseThrow());
        }

        private static AppStateMachineContext context() {
            String genesis = HexFormat.of().formatHex(genesis().encode());
            return new AppStateMachineContext() {
                @Override public String chainId() { return CHAIN; }
                @Override public Map<String, String> settings() {
                    return Map.of("machines.domain-actors-component.genesis-cbor-hex", genesis,
                            "machines.governed-role-approvals.genesis-cbor-hex", genesis);
                }
                @Override public Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
                    return Optional.of(StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, repeated(9)));
                }
            };
        }
    }

    private static final class MemoryState implements AppStateWriter {
        final Map<String, byte[]> values = new HashMap<>();
        @Override public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
        }
        @Override public byte[] stateRoot() { return new byte[32]; }
        @Override public void put(byte[] key, byte[] value) {
            values.put(HexFormat.of().formatHex(key), value.clone());
        }
        @Override public void delete(byte[] key) { values.remove(HexFormat.of().formatHex(key)); }
    }

    /** RT1: the declarative leaf forwards its delegate's node-local proof-retention floor, like every wrapper. */
    @Test
    void theLeafForwardsTheProofRetentionFloor() throws Exception {
        AppStateMachine floored = new AppStateMachine() {
            @Override public String id() { return "floored"; }
            @Override public OptionalLong proofRetentionFloor(AppStateReader committedState) {
                return OptionalLong.of(5);
            }
            @Override public void apply(AppBlockExecutionContext execution, AppStateWriter state,
                                        AppEffectEmitter effects) { }
        };
        Class<?> leaf = Class.forName("org.yanoproject.x.roles.DeclarativeRoleProviders$Leaf");
        var constructor = leaf.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        AppStateMachine machine = (AppStateMachine) constructor.newInstance("leaf", floored, null, null);
        assertThat(machine.proofRetentionFloor(null)).hasValue(5);
    }
}
