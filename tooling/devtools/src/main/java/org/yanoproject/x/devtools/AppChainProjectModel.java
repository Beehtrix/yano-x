package org.yanoproject.x.devtools;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** Versioned, data-only contracts used by the initializer, resolver, and renderer. */
final class AppChainProjectModel {
    static final String API_VERSION = "yano.bloxbean.com/v1alpha1";
    static final String BLUEPRINT_KIND = "AppChainProject";
    static final String LOCK_KIND = "AppChainLock";
    static final List<String> DEFAULT_SUPPORTED_NETWORKS =
            List.of("devnet", "devkit", "preview", "preprod", "mainnet");

    private AppChainProjectModel() {
    }

    record Blueprint(String apiVersion, String kind, Metadata metadata, Spec spec) {
    }

    record Metadata(String name) {
    }

    record Spec(
            String yanoVersion,
            String network,
            RuntimeSelection runtime,
            DeploymentSelection deployment,
            List<ChainIntent> chains,
            List<ComponentCatalogRef> componentCatalogs,
            List<String> acknowledgements) {

        Spec(String yanoVersion, String network, RuntimeSelection runtime,
             DeploymentSelection deployment, List<ChainIntent> chains) {
            this(yanoVersion, network, runtime, deployment, chains,
                    List.of(), List.of());
        }

        Spec(String yanoVersion, String network, RuntimeSelection runtime,
             DeploymentSelection deployment, List<ChainIntent> chains,
             List<ComponentCatalogRef> componentCatalogs) {
            this(yanoVersion, network, runtime, deployment, chains,
                    componentCatalogs, List.of());
        }
    }

    record ComponentCatalogRef(
            String path,
            String trustedKeyId,
            String trustedPublicKey) {
    }

    /** Authoring bundle location is project-relative provenance, never a generated node/consensus setting. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record RuntimeSelection(String type, String pluginsDirectory) {
        RuntimeSelection(String type) { this(type, null); }
    }

    record DeploymentSelection(String target) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ChainIntent(
            String chainId,
            String recipe,
            List<String> capabilities,
            Map<String, String> answers,
            Topology topology,
            AuthenticatedMapIntent authenticatedMap,
            JsonNode composite) {

        ChainIntent(String chainId, String recipe, List<String> capabilities, Map<String, String> answers,
                    Topology topology, AuthenticatedMapIntent authenticatedMap) {
            this(chainId, recipe, capabilities, answers, topology, authenticatedMap, null);
        }

        ChainIntent(
                String chainId,
                String recipe,
                List<String> capabilities,
                Map<String, String> answers,
                Topology topology
        ) {
            this(chainId, recipe, capabilities, answers, topology, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapIntent(
            String profile,
            String anchorPolicyCommitment,
            Integer maxBatchItems,
            Integer maxBatchBytes,
            List<AuthenticatedMapCollectionIntent> collections,
            List<AuthenticatedMapSchemaIntent> schemas,
            AuthenticatedMapGovernanceIntent authorizationGovernance,
            AuthenticatedMapGenesisRecordsIntent genesisRecords,
            GovernedAuthorizationLimitsIntent authorizationLimits,
            List<AuthenticatedMapOnboardingIntent> onboarding,
            List<AuthenticatedMapPluginValidatorIntent> validators) {

        AuthenticatedMapIntent(
                String profile,
                String anchorPolicyCommitment,
                Integer maxBatchItems,
                Integer maxBatchBytes,
                List<AuthenticatedMapCollectionIntent> collections,
                List<AuthenticatedMapSchemaIntent> schemas,
                AuthenticatedMapGovernanceIntent authorizationGovernance,
                AuthenticatedMapGenesisRecordsIntent genesisRecords,
                GovernedAuthorizationLimitsIntent authorizationLimits,
                List<AuthenticatedMapOnboardingIntent> onboarding
        ) {
            this(profile, anchorPolicyCommitment, maxBatchItems, maxBatchBytes, collections, schemas,
                    authorizationGovernance, genesisRecords, authorizationLimits, onboarding, List.of());
        }

        AuthenticatedMapIntent(
                String profile,
                String anchorPolicyCommitment,
                Integer maxBatchItems,
                Integer maxBatchBytes,
                List<AuthenticatedMapCollectionIntent> collections,
                List<AuthenticatedMapSchemaIntent> schemas
        ) {
            this(profile, anchorPolicyCommitment, maxBatchItems, maxBatchBytes,
                    collections, schemas, null, null, null, List.of());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapCollectionIntent(
            String id,
            String authorization,
            String authorizationPolicy,
            Boolean restoreAllowed,
            Integer maxKeyBytes,
            Integer maxValueBytes,
            String valueEncoding,
            String validator) {

        AuthenticatedMapCollectionIntent(
                String id,
                String authorization,
                Boolean restoreAllowed,
                Integer maxKeyBytes,
                Integer maxValueBytes,
                String valueEncoding,
                String validator
        ) {
            this(id, authorization, null, restoreAllowed, maxKeyBytes,
                    maxValueBytes, valueEncoding, validator);
        }
    }

    /**
     * A validator implemented by a plugin bundle in the distribution, pinned by that bundle's artifact-closure
     * digest at seal. The node runs it only when the bundle is allow-listed, which seal arranges.
     */
    record AuthenticatedMapPluginValidatorIntent(
            String id,
            String provider,
            String bundle) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapSchemaIntent(
            String id,
            String root,
            String source) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapGovernanceIntent(
            String authorityId,
            Long initialRevision,
            List<String> administratorActors,
            Integer threshold,
            Long maximumMutationLifetimeBlocks) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapGenesisRecordsIntent(
            List<AuthenticatedMapOrganizationIntent> organizations,
            List<AuthenticatedMapActorIntent> actors,
            List<AuthenticatedMapDirectPolicyIntent> directPolicies,
            List<AuthenticatedMapApprovalPolicyIntent> approvalPolicies) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapOrganizationIntent(
            String id,
            Long revision,
            String status,
            String metadataCommitment) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapActorIntent(
            String id,
            Long revision,
            String organization,
            String status,
            List<String> roles,
            List<AuthenticatedMapActorKeyIntent> keys,
            String metadataCommitment) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapActorKeyIntent(
            String id,
            String algorithm,
            String publicKey,
            String proofOfPossession,
            Long validFromHeight,
            Long validUntilHeight,
            String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapDirectPolicyIntent(
            String id,
            Long revision,
            String status,
            String requiredRole,
            Long maximumAuthorizationLifetimeBlocks) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record AuthenticatedMapApprovalPolicyIntent(
            String id,
            Long revision,
            String status,
            List<String> proposerRoles,
            List<AuthenticatedMapApprovalClauseIntent> clauses,
            String rejectionMode,
            Long maximumLifetimeBlocks) {
    }

    record AuthenticatedMapApprovalClauseIntent(
            String id,
            String role,
            Integer minimumCount,
            String distinctBy) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record GovernedAuthorizationLimitsIntent(
            Integer maximumEvidenceItemsPerCommand,
            Integer maximumCoveredIndexesPerEvidence,
            Integer maximumGenesisOrganizations,
            Integer maximumGenesisActors,
            Integer maximumGenesisKeys,
            Integer maximumGenesisPolicies,
            Integer maximumGenesisRecordBytes,
            Integer maximumPendingGovernance,
            Integer maximumPendingApprovals,
            Integer maximumPendingPerActor,
            Integer maximumPendingPerPolicy,
            Integer maximumPendingPerAuthority,
            Integer maximumPendingPerDeadline,
            Integer maximumExpiryWorkPerBlock,
            Integer maximumAuthoritySupersessionWork,
            Integer maximumQueryPageSize,
            Integer maximumCryptoWorkUnitsPerBlock) {
    }

    record AuthenticatedMapOnboardingIntent(
            String kind,
            String id,
            String note) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Topology(
            int members,
            List<String> memberKeys,
            List<String> nodeHosts,
            String finality,
            String sequencing,
            String membership,
            Integer httpPortBase,
            Integer serverPortBase) {
    }

    record CapabilityCatalog(
            String schemaVersion,
            List<Artifact> artifacts,
            List<Capability> capabilities) {
    }

    record Artifact(
            String id,
            String availability,
            String bundleId,
            String nativePosture,
            List<String> runtimeTypes,
            List<String> deploymentTargets) {
    }

    record Capability(
            String id,
            String name,
            String category,
            String availability,
            String maturity,
            String scope,
            Boolean selectable,
            String trustStatement,
            String description,
            List<String> provides,
            List<String> requires,
            List<String> implies,
            List<String> conflicts,
            List<String> runtimeTypes,
            List<String> deploymentTargets,
            List<String> supportedNetworks,
            List<String> artifacts,
            String nativePosture,
            List<String> externalPrerequisites,
            List<String> bootstrapRequirements,
            List<String> nonSecretAnswers,
            Map<String, String> secretReferences,
            Map<String, String> properties,
            String documentation,
            String acceptanceScenario) {

        String effectiveScope() {
            return scope == null || scope.isBlank() ? "chain" : scope;
        }

        boolean effectiveSelectable() {
            return selectable == null || selectable;
        }

        List<String> effectiveSupportedNetworks() {
            return supportedNetworks == null
                    ? DEFAULT_SUPPORTED_NETWORKS : supportedNetworks;
        }
    }

    record RecipeCatalog(String schemaVersion, List<Recipe> recipes) {
    }

    record Recipe(
            String id,
            String version,
            String name,
            String category,
            String availability,
            String maturity,
            String scope,
            Boolean selectable,
            String trustStatement,
            String description,
            String primaryOutcome,
            String firstCommand,
            String verificationQuery,
            List<String> capabilities,
            Map<String, String> recommended,
            List<String> runtimeTypes,
            List<String> deploymentTargets,
            List<String> supportedNetworks,
            List<String> artifacts,
            String nativePosture,
            List<String> externalPrerequisites,
            List<String> bootstrapRequirements,
            List<String> nonSecretAnswers,
            String documentation,
            String acceptanceScenario) {

        String effectiveScope() {
            return scope == null || scope.isBlank() ? "chain" : scope;
        }

        boolean effectiveSelectable() {
            return selectable == null || selectable;
        }

        List<String> effectiveSupportedNetworks() {
            return supportedNetworks == null
                    ? DEFAULT_SUPPORTED_NETWORKS : supportedNetworks;
        }
    }

    record ReleaseIndex(
            String schemaVersion,
            String schemaStatus,
            String stabilizationDecision,
            String yanoVersion,
            String tooling,
            List<String> runtimeTypes,
            List<String> deploymentTargets,
            List<String> recipes,
            List<String> artifacts,
            List<DistributionFlavor> distributions) {
    }

    record ReleaseAcceptanceIndex(
            String schemaVersion,
            String schemaStatus,
            String stabilizationDecision,
            String reviewedOn,
            boolean externalThirdPartyUsage,
            List<String> cleanRoomExercises,
            List<String> knownLimitations,
            Map<String, List<String>> capabilityEvidence,
            List<RecipeAcceptance> recipes) {
    }

    record RecipeAcceptance(
            String id,
            String maturity,
            String availability,
            List<String> runtimeTypes,
            List<String> deploymentTargets,
            String outcomeLevel,
            String acceptanceScenario,
            List<String> evidence) {
    }

    record DistributionFlavor(
            String id,
            String runtimeType,
            String archivePattern,
            String tooling,
            List<String> platforms,
            List<String> artifacts) {
    }

    record Resolution(
            Blueprint blueprint,
            Recipe recipe,
            List<String> selectedCapabilities,
            List<String> impliedCapabilities,
            List<String> artifacts,
            Map<String, String> consensusProperties,
            Map<String, String> nodePropertyTemplate,
            int threshold,
            boolean bootstrapRequired,
            String maturity,
            String validationCoverage,
            List<Resolution> chainResolutions,
            Map<String, String> bindingDigests) {

        Resolution(Blueprint blueprint, Recipe recipe, List<String> selectedCapabilities,
                   List<String> impliedCapabilities, List<String> artifacts,
                   Map<String, String> consensusProperties, Map<String, String> nodePropertyTemplate,
                   int threshold, boolean bootstrapRequired, String maturity, String validationCoverage,
                   List<Resolution> chainResolutions) {
            this(blueprint, recipe, selectedCapabilities, impliedCapabilities, artifacts, consensusProperties,
                    nodePropertyTemplate, threshold, bootstrapRequired, maturity, validationCoverage, chainResolutions,
                    mergeBindingDigests(chainResolutions));
        }

        Resolution(Blueprint blueprint, Recipe recipe, List<String> selectedCapabilities,
                   List<String> impliedCapabilities, List<String> artifacts,
                   Map<String, String> consensusProperties, Map<String, String> nodePropertyTemplate,
                   int threshold, boolean bootstrapRequired, String maturity, String validationCoverage) {
            this(blueprint, recipe, selectedCapabilities, impliedCapabilities, artifacts,
                    consensusProperties, nodePropertyTemplate, threshold, bootstrapRequired,
                    maturity, validationCoverage, List.of());
        }

        private static Map<String, String> mergeBindingDigests(List<Resolution> chains) {
            Map<String, String> result = new java.util.TreeMap<>();
            chains.forEach(chain -> result.putAll(chain.bindingDigests()));
            return Map.copyOf(result);
        }

        List<Resolution> chains() {
            return chainResolutions.isEmpty() ? List.of(this) : chainResolutions;
        }
    }

    record MetadataTrustResult(
            String status,
            int schemaVersion,
            String algorithm,
            String keyId,
            String bundleId,
            String descriptorId,
            String descriptorSha256,
            String runtimeManifestSha256,
            String validationCoverage) {
    }
}
