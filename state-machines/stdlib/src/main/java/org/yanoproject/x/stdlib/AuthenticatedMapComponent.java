package org.yanoproject.x.stdlib;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.composite.ComponentDescriptor;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.roles.contracts.RoleWorkflowIdentifiers;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.util.List;
import java.util.Objects;

/** Isolated state/query owner for the authenticated-map composite assembly. */
public final class AuthenticatedMapComponent implements AppStateMachine {
    public static final String COMPONENT_ID = AuthenticatedMapContract.STATE_MACHINE_ID;

    private static final List<String> BASIC_QUERY_PATHS = List.of(
            AuthenticatedMapContract.POINT_QUERY_PATH,
            AuthenticatedMapContract.CAPABILITIES_QUERY_PATH).stream().sorted().toList();

    private final ComponentDescriptor descriptor;
    private final AuthenticatedMapStateMachine transitions;
    private static final ProofSubjectProvider PROOF_SUBJECT =
            StdlibProofSubjectProviders.authenticatedMap();

    public AuthenticatedMapComponent(
            ComponentDescriptor descriptor,
            AuthenticatedMapStateMachine transitions
    ) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.transitions = Objects.requireNonNull(transitions, "transitions");
        List<String> expectedQueryPaths = transitions.genesis().governedGenesis() == null
                ? BASIC_QUERY_PATHS
                : List.of(AuthenticatedMapContract.POINT_QUERY_PATH,
                AuthenticatedMapContract.CAPABILITIES_QUERY_PATH,
                AuthenticatedMapContract.APPROVAL_CONSUMPTION_QUERY_PATH).stream()
                .sorted().toList();
        if (!COMPONENT_ID.equals(descriptor.componentId())
                || !descriptor.topics().isEmpty()
                || !expectedQueryPaths.equals(descriptor.queryPaths())) {
            throw new IllegalArgumentException("invalid authenticated-map component descriptor");
        }
    }

    public ComponentDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public String id() {
        return descriptor.componentId();
    }

    @Override
    public AppCapabilityManifest capabilityManifest() {
        return StdlibCapabilityManifests.component(COMPONENT_ID, List.of(), BASIC_QUERY_PATHS)
                .proofSubject(StdlibProofSubjectProviders.manifest(
                        PROOF_SUBJECT, "authenticated-map-key-v1"))
                .build();
    }

    @Override
    public List<ProofSubjectProvider> proofSubjectProviders() {
        return List.of(PROOF_SUBJECT);
    }

    @Override
    public void init(AppStateReader ownState, AppChainInfo chain) {
        transitions.init(ownState, chain);
    }

    @Override
    public void apply(
            AppBlockExecutionContext execution,
            AppStateWriter ownState,
            AppEffectEmitter ownedEffects
    ) {
        // The authenticated-map workflow exclusively owns command execution.
    }

    @Override
    public byte[] query(String localPath, byte[] params, AppQueryContext ownState) {
        if (AuthenticatedMapContract.CAPABILITIES_QUERY_PATH.equals(localPath)) {
            if (params == null || params.length != 0) {
                throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                        "authenticated-map capabilities query takes no parameters");
            }
            return AuthenticatedMapContract.encodeGenesis(transitions.genesis());
        }
        if (AuthenticatedMapContract.APPROVAL_CONSUMPTION_QUERY_PATH.equals(localPath)) {
            String proposalId;
            try {
                proposalId = new String(
                        params, java.nio.charset.StandardCharsets.US_ASCII);
                RoleWorkflowIdentifiers.id(proposalId, "proposalId");
            } catch (RuntimeException malformed) {
                throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                        "approval-consumption query requires a canonical proposal id");
            }
            return ownState.get(AuthenticatedMapContract.approvalConsumptionKey(
                    proposalId)).orElse(new byte[0]);
        }
        return transitions.query(localPath, params, ownState);
    }

    AppStateMachine.AdmissionResult validateCommand(AppMessage message) {
        return transitions.validateFinal(message);
    }

    AppStateMachine.AdmissionResult validateCommandForBlock(
            AppMessage message,
            long candidateHeight
    ) {
        return transitions.validateFinalForBlock(message, candidateHeight);
    }

    void applyCommands(AppBlockExecutionContext execution, AppStateWriter ownState) {
        transitions.applyFinal(execution, ownState);
    }

    void applyCommands(
            AppBlockExecutionContext execution,
            AppStateWriter ownState,
            AuthenticatedMapStateMachine.FinalAuthorizationEvaluator authorizer
    ) {
        transitions.applyFinal(execution, ownState, authorizer);
    }

    AuthenticatedMapContract.Genesis genesis() {
        return transitions.genesis();
    }
}
