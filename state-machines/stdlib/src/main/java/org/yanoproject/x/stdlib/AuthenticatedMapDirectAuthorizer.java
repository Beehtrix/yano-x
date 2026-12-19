package org.yanoproject.x.stdlib;

import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.roles.GovernedCryptoWork;
import org.yanoproject.x.roles.RoleAuthorizationCapability;
import org.yanoproject.x.roles.contracts.GovernedAuthorizationLimitsV1;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract.*;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Stateful direct-role evidence verifier for the final authenticated-map workflow. */
final class AuthenticatedMapDirectAuthorizer {
    private static final ReplayWindow DIRECT_WINDOW = AuthenticatedMapContract.directAuthorizationWindow();
    private final byte[] genesisId;
    private final GovernedAuthorizationLimitsV1 limits;
    private final RoleAuthorizationCapability authorization;

    AuthenticatedMapDirectAuthorizer(
            String chainId,
            byte[] genesisId,
            GovernedAuthorizationLimitsV1 limits
    ) {
        java.util.Objects.requireNonNull(chainId, "chainId");
        this.genesisId = java.util.Objects.requireNonNull(genesisId, "genesisId").clone();
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
        if (genesisId.length != 32) {
            throw new IllegalArgumentException("authenticated-map genesis id must be 32 bytes");
        }
        this.authorization = new RoleAuthorizationCapability(chainId);
    }

    AuthorizationResult authorize(
            AuthenticatedMapCommandV1 command,
            long height,
            byte[] messageId,
            AppStateWriter actorState,
            AppStateWriter approvalState,
            AppStateWriter mapState
    ) {
        int cryptoUnits = command.cryptoWorkUnits();
        if (cryptoUnits > 0 && !GovernedCryptoWork.reserve(actorState, height,
                cryptoUnits, limits.maximumCryptoWorkUnitsPerBlock())) {
            return AuthorizationResult.rejected(
                    AuthenticatedMapContract.ERROR_CRYPTO_WORK_EXCEEDED);
        }

        return authorizeReserved(command, height, messageId, actorState, approvalState, mapState);
    }

    /**
     * Verifies evidence and constructs map-owned consumption plans after the caller has reserved crypto work.
     * Readers may be cascade overlays; no authorization record or replay marker is changed by this method. A
     * direct authorization is consumed into the map's replay window (ADR-071 D6) by the caller, from its
     * {@link DirectUse}; an approval reference keeps its per-proposal consumption record.
     */
    AuthorizationResult authorizeReserved(
            AuthenticatedMapCommandV1 command,
            long height,
            byte[] messageId,
            AppStateReader actorState,
            AppStateReader approvalState,
            AppStateReader mapState
    ) {

        List<RoleAuthorizationCapability.ConsumptionPlan> consumptions = new ArrayList<>();
        List<DirectUse> directUses = new ArrayList<>();
        Set<Integer> governedIndexes = new LinkedHashSet<>();
        List<RoleAuthorizationCapability.DirectFacts> directFacts = new ArrayList<>();
        List<DirectCoverage> directCoverage = new ArrayList<>();
        Set<Integer> approvalIndexes = new LinkedHashSet<>();
        int approvalCount = 0;
        for (AuthorizationEvidenceV1 evidence : command.evidence()) {
            if (evidence instanceof MapActorAuthorizationV1 actor) {
                var verified = authorization.verifyDirect(
                        actor,
                        genesisId,
                        AuthenticatedMapAuthorizationContract.actionCommitment(command.action()),
                        height,
                        // ADR-071 D6: the window holds the statement digest while the statement can still be used.
                        DIRECT_WINDOW.check(mapState::get, actor.statementDigest(), actor.deadlineHeight(),
                                height) == ReplayWindow.Admission.REPLAYED,
                        actorState,
                        approvalState);
                if (!verified.accepted()) {
                    return AuthorizationResult.rejected(errorCode(verified.failure()));
                }
                governedIndexes.addAll(actor.coveredMutationIndexes());
                RoleAuthorizationCapability.DirectFacts facts = verified.value();
                directFacts.add(facts);
                directCoverage.add(new DirectCoverage(actor.coveredMutationIndexes(), facts));
                DirectConsumptionV1 receipt = new DirectConsumptionV1(
                        actor.actorId(), actor.authorizationId(),
                        actor.actionCommitment(), height, messageId,
                        actor.coveredMutationIndexes(), actor.policyId(),
                        actor.policyRevision(), actor.actorRevision(),
                        facts.organization().organizationId(),
                        facts.organization().revision(),
                        facts.policy().requiredRole(), actor.keyId(),
                        actor.statementDigest(), sha256(actor.signature()));
                directUses.add(new DirectUse(actor.statementDigest(), actor.deadlineHeight(), receipt.encode()));
            } else {
                MapApprovalReferenceV1 approval =
                        (MapApprovalReferenceV1) evidence;
                var verified = authorization.verifyApproval(
                        approval,
                        AuthenticatedMapAuthorizationContract.APPROVAL_PAYLOAD_DOMAIN,
                        AuthenticatedMapAuthorizationContract.approvalPayloadHash(
                                genesisId, approval.actionCommitment()),
                        AuthenticatedMapAuthorizationContract.actionCommitment(command.action()),
                        height,
                        mapState.get(AuthenticatedMapContract.approvalConsumptionKey(
                                approval.proposalId())).isPresent(),
                        approvalState);
                if (!verified.accepted()) {
                    return AuthorizationResult.rejected(errorCode(verified.failure()));
                }
                governedIndexes.addAll(approval.coveredMutationIndexes());
                approvalIndexes.addAll(approval.coveredMutationIndexes());
                approvalCount++;
                ApprovalConsumptionV1 receipt = new ApprovalConsumptionV1(
                        approval.proposalId(), approval.actionCommitment(), height,
                        messageId, approval.coveredMutationIndexes(),
                        approval.policyId(), approval.policyRevision());
                consumptions.add(authorization.planApprovalConsumption(verified,
                        AuthenticatedMapContract.approvalConsumptionKey(
                                approval.proposalId()), receipt.encode()));
            }
        }
        return new AuthorizationResult(AuthenticatedMapContract.ERROR_NONE, governedIndexes, consumptions,
                directUses, directFacts, approvalCount, directCoverage, approvalIndexes);
    }

    private static int errorCode(RoleAuthorizationCapability.Failure failure) {
        return switch (failure) {
            case WRONG_APPLICATION -> AuthenticatedMapContract.ERROR_WRONG_GENESIS;
            case AUTHORIZATION_DEADLINE ->
                    AuthenticatedMapContract.ERROR_AUTHORIZATION_DEADLINE;
            case UNKNOWN_POLICY -> AuthenticatedMapContract.ERROR_UNKNOWN_POLICY;
            case WRONG_REVISION -> AuthenticatedMapContract.ERROR_WRONG_REVISION;
            case POLICY_INACTIVE -> AuthenticatedMapContract.ERROR_POLICY_INACTIVE;
            case ACTOR_INELIGIBLE -> AuthenticatedMapContract.ERROR_ACTOR_INELIGIBLE;
            case INVALID_SIGNATURE -> AuthenticatedMapContract.ERROR_ACTOR_SIGNATURE;
            case DIRECT_REPLAY -> AuthenticatedMapContract.ERROR_DIRECT_AUTHORIZATION_REPLAY;
            case APPROVAL_NOT_APPROVED -> AuthenticatedMapContract.ERROR_APPROVAL_NOT_APPROVED;
            case APPROVAL_MISMATCH -> AuthenticatedMapContract.ERROR_APPROVAL_MISMATCH;
            case APPROVAL_REPLAY -> AuthenticatedMapContract.ERROR_APPROVAL_REPLAY;
        };
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * One verified direct authorization to consume: its statement digest (the replay-window id), its deadline height
     * (the window expiry) and its encoded {@code DirectConsumptionV1} (the outcome record body).
     */
    record DirectUse(byte[] statementDigest, long deadlineHeight, byte[] consumption) {
        DirectUse {
            statementDigest = statementDigest.clone();
            consumption = consumption.clone();
        }

        @Override public byte[] statementDigest() { return statementDigest.clone(); }
        @Override public byte[] consumption() { return consumption.clone(); }
    }

    /**
     * The mutations one verified direct-actor evidence item covers, with that actor's verified records (ADR-031.4
     * write coverage reads them without verifying again).
     */
    record DirectCoverage(List<Integer> indexes, RoleAuthorizationCapability.DirectFacts facts) {
        DirectCoverage {
            indexes = List.copyOf(indexes);
        }
    }

    /**
     * Outcome of verifying one command's evidence.
     *
     * @param errorCode map error code, {@code ERROR_NONE} when every evidence item verified
     * @param governedMutationIndexes mutation indexes covered by verified evidence
     * @param consumptions one-use consumption plans of the verified approval references
     * @param directUses the verified direct authorizations to consume into the replay window, in evidence order
     * @param directFacts the verified records of each direct-actor evidence item, in evidence order
     *                    (ADR-031.3 rule facts read them without verifying again)
     * @param approvalCount the number of verified approval-reference evidence items
     * @param directCoverage the mutations each verified direct actor covers, in evidence order
     * @param approvalIndexes the mutations verified approval references cover
     */
    record AuthorizationResult(
            int errorCode,
            Set<Integer> governedMutationIndexes,
            List<RoleAuthorizationCapability.ConsumptionPlan> consumptions,
            List<DirectUse> directUses,
            List<RoleAuthorizationCapability.DirectFacts> directFacts,
            int approvalCount,
            List<DirectCoverage> directCoverage,
            Set<Integer> approvalIndexes
    ) {
        AuthorizationResult {
            governedMutationIndexes = Set.copyOf(governedMutationIndexes);
            consumptions = List.copyOf(consumptions);
            directUses = List.copyOf(directUses);
            directFacts = List.copyOf(directFacts);
            directCoverage = List.copyOf(directCoverage);
            approvalIndexes = Set.copyOf(approvalIndexes);
        }

        static AuthorizationResult accepted(
                Set<Integer> indexes,
                List<RoleAuthorizationCapability.ConsumptionPlan> consumptions,
                List<RoleAuthorizationCapability.DirectFacts> directFacts,
                int approvalCount
        ) {
            return new AuthorizationResult(AuthenticatedMapContract.ERROR_NONE,
                    indexes, consumptions, List.of(), directFacts, approvalCount, List.of(), Set.of());
        }

        static AuthorizationResult rejected(int errorCode) {
            return new AuthorizationResult(
                    errorCode, Set.of(), List.of(), List.of(), List.of(), 0, List.of(), Set.of());
        }

        boolean accepted() {
            return errorCode == AuthenticatedMapContract.ERROR_NONE;
        }
    }

}
