package org.yanoproject.x.deployment;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yanoproject.catalog.CatalogDigests;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.schema.CborSchema;
import org.yanoproject.x.roles.contracts.ActorKeyEpochV1;
import org.yanoproject.x.roles.contracts.ActorKeyProofV1;
import org.yanoproject.x.roles.contracts.ActorRecordV1;
import org.yanoproject.x.roles.contracts.AdministratorAuthorityV1;
import org.yanoproject.x.roles.contracts.ApprovalPolicyV1;
import org.yanoproject.x.roles.contracts.DirectRolePolicyV1;
import org.yanoproject.x.roles.contracts.GenesisActorV1;
import org.yanoproject.x.roles.contracts.GovernedAuthorizationLimitsV1;
import org.yanoproject.x.roles.contracts.GovernedGenesisV1;
import org.yanoproject.x.roles.contracts.OrganizationRecordV1;
import org.yanoproject.x.roles.contracts.RecordStatus;
import org.yanoproject.x.stdlib.AuthenticatedMapGenesisFactory;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds the release-matched authenticated-map geneses of the VM showcase profile. The deployment tool runs it in a
 * separate JVM on the deployed release's own jars, so the genesis matches that release.
 */
public final class ShowcaseAuthenticatedMapConfig {
    static final String CHAIN_ID = "authenticated-map-chain";
    static final String JMT_CHAIN_ID = "authenticated-map-jmt-chain";
    static final String VALIDATOR_BUNDLE_ID =
            "org.yanoproject.x.authenticated-map-validators";
    static final String VALIDATOR_PROVIDER_ID = "gs1-gtin-v1";
    static final String VALIDATOR_DESCRIPTOR_ID = "gtin-v1";
    static final String CATALOG_ENTRY = "META-INF/yano-plugin-index-v1.json";
    static final String PREFIX = "yano.app-chain.chains[8].";
    static final String JMT_PREFIX = "yano.app-chain.chains[9].";

    private static final String SHA256_PREFIX = "sha256:";
    private static final int MAX_CATALOG_BYTES = 1_048_576;
    private static final byte[] EMPTY_CBOR_MAP = {(byte) 0xa0};
    private static final ObjectMapper JSON = new ObjectMapper();

    private ShowcaseAuthenticatedMapConfig() {
    }

    public static void main(String[] arguments) {
        try {
            Options options = Options.parse(arguments);
            Map<String, String> settings;
            String prefix;
            byte[] closureDigest = validatorArtifactClosure(options.validatorBundle());
            if (JMT_CHAIN_ID.equals(options.chainId())) {
                settings = jmtSettings(options.chainId(), options.members(),
                        options.threshold(), options.sequencerMode(), options.proposer(), closureDigest);
                prefix = JMT_PREFIX;
            } else {
                settings = settings(options.chainId(), options.members(),
                        options.threshold(), options.sequencerMode(), options.proposer(), closureDigest);
                prefix = PREFIX;
            }
            settings.forEach((key, value) -> System.out.println(prefix + key + "=" + value));
        } catch (IllegalArgumentException | IOException failure) {
            System.err.println("error: " + failure.getMessage());
            System.exit(2);
        }
    }

    static Map<String, String> jmtSettings(String chainId, List<String> members, int threshold,
                                           String sequencerMode, String fixedProposer) {
        return jmtSettings(chainId, members, threshold, sequencerMode, fixedProposer, new byte[32]);
    }

    /** Same governed business profile as MPF, with only the proof backend changed. */
    static Map<String, String> jmtSettings(String chainId, List<String> members, int threshold,
                                           String sequencerMode, String fixedProposer,
                                           byte[] validatorArtifactClosure) {
        if (!JMT_CHAIN_ID.equals(chainId)) {
            throw new IllegalArgumentException("unexpected authenticated-map JMT chain id");
        }
        AppChainConfig config = unsignedConfig(chainId, members, threshold, sequencerMode, fixedProposer);
        Profile profile = businessProfile(validatorArtifactClosure);
        AuthenticatedMapContract.Genesis genesis = AuthenticatedMapGenesisFactory.classicJmt(
                config,
                new byte[32],
                32,
                AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES,
                profile.collections(), profile.validators(), List.of(),
                governedGenesis(chainId));
        return Collections.unmodifiableMap(
                new TreeMap<>(AuthenticatedMapGenesisFactory.settings(genesis)));
    }

    static Map<String, String> settings(
            String chainId,
            List<String> members,
            int threshold,
            String sequencerMode,
            String fixedProposer,
            byte[] validatorArtifactClosure
    ) {
        if (!CHAIN_ID.equals(chainId)) {
            throw new IllegalArgumentException("unexpected authenticated-map showcase chain id");
        }
        AppChainConfig config = unsignedConfig(chainId, members, threshold, sequencerMode, fixedProposer);

        Profile profile = businessProfile(validatorArtifactClosure);
        AuthenticatedMapContract.Genesis genesis = AuthenticatedMapGenesisFactory.mpf(
                config,
                new byte[32],
                32,
                AppChainConfig.DEFAULT_MAX_MESSAGE_BYTES,
                profile.collections(), profile.validators(), List.of(),
                governedGenesis(chainId));
        return Collections.unmodifiableMap(
                new TreeMap<>(AuthenticatedMapGenesisFactory.settings(genesis)));
    }

    /**
     * The unsigned chain configuration the genesis is derived from. ADR-073 D9: the consensus profile, and so the
     * genesis, commits the sequencer mode and the fixed mode's proposer, which the nodes configure identically.
     */
    static AppChainConfig unsignedConfig(String chainId, List<String> members, int threshold,
                                         String sequencerMode, String fixedProposer) {
        List<String> normalizedMembers = normalizedMembers(members);
        if (threshold < 1 || threshold > normalizedMembers.size()) {
            throw new IllegalArgumentException(
                    "authenticated-map threshold must be between 1 and the member count");
        }
        String proposer = fixedProposer == null ? "" : fixedProposer;
        switch (sequencerMode == null ? "" : sequencerMode) {
            case "fixed" -> {
                if (!normalizedMembers.contains(proposer)) {
                    throw new IllegalArgumentException("authenticated-map fixed proposer must be a member");
                }
            }
            case "rotating" -> {
                if (!proposer.isEmpty()) {
                    throw new IllegalArgumentException("the rotating sequencer mode has no proposer");
                }
            }
            default -> throw new IllegalArgumentException("sequencer mode must be fixed or rotating");
        }
        return AppChainConfig.builder(chainId)
                .signingKeyHex("00".repeat(32))
                .memberKeysHex(new LinkedHashSet<>(normalizedMembers))
                .proposerKeyHex(proposer)
                .threshold(threshold)
                .blockIntervalMs(1_000)
                .stateMachineId(AuthenticatedMapContract.STATE_MACHINE_ID)
                .pluginSettings(Map.of("membership.mode", "governed", "sequencer.mode", sequencerMode))
                .build();
    }

    private static Profile businessProfile(byte[] validatorArtifactClosure) {
        AuthenticatedMapContract.ValidatorDescriptor productSchema =
                AuthenticatedMapContract.ValidatorDescriptor.schema(
                        "product-v1", productSchemaDefinition());
        AuthenticatedMapContract.ValidatorDescriptor gtinValidator =
                AuthenticatedMapContract.ValidatorDescriptor.plugin(
                        VALIDATOR_DESCRIPTOR_ID, VALIDATOR_PROVIDER_ID,
                        validatorArtifactClosure, EMPTY_CBOR_MAP);
        List<AuthenticatedMapContract.CollectionDescriptor> collections = List.of(
                collection("attachments", AuthenticatedMapContract.AUTH_OWNER,
                        64, 32_768, AuthenticatedMapContract.VALUE_ENCODING_OPAQUE, ""),
                collection("canonical-events", AuthenticatedMapContract.AUTH_MEMBER,
                        64, 16_384, AuthenticatedMapContract.VALUE_ENCODING_CANONICAL_CBOR, ""),
                collection("gtins", AuthenticatedMapContract.AUTH_OWNER,
                        14, 15, AuthenticatedMapContract.VALUE_ENCODING_CANONICAL_CBOR,
                        VALIDATOR_DESCRIPTOR_ID),
                collection("products", AuthenticatedMapContract.AUTH_OWNER,
                        64, 4_096, AuthenticatedMapContract.VALUE_ENCODING_CANONICAL_CBOR,
                        productSchema.id()),
                new AuthenticatedMapContract.CollectionDescriptor(
                        "governed-catalog", AuthenticatedMapContract.AUTH_GOVERNED_ROLE,
                        DIRECT_POLICY_ID, false, 64, 4_096,
                        AuthenticatedMapContract.VALUE_ENCODING_OPAQUE, ""),
                new AuthenticatedMapContract.CollectionDescriptor(
                        "released-products", AuthenticatedMapContract.AUTH_APPROVAL,
                        APPROVAL_POLICY_ID, false, 64, 4_096,
                        AuthenticatedMapContract.VALUE_ENCODING_OPAQUE, ""));
        return new Profile(collections, List.of(gtinValidator, productSchema));
    }

    static final String DIRECT_POLICY_ID = "issuer-write";
    static final String APPROVAL_POLICY_ID = "product-release";
    static final String AUTHORITY_ID = "registry-admins";
    static final List<String> DEMO_ACTOR_IDS = List.of(
            "registry-admin-a", "issuer-a", "auditor-a", "auditor-b");

    /**
     * Demo-only deterministic Ed25519 seed shared with showcase.sh, which
     * derives the same value via `printf 'yano-showcase-demo-actor:%s' <id> |
     * shasum -a 256`. Never reuse outside the packaged showcase.
     */
    static byte[] demoActorSeed(String actorId) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(
                    ("yano-showcase-demo-actor:" + actorId)
                            .getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    /**
     * ADR-025.2 Phase F: the direct-role collection is writable by the issuer
     * role, and the approval collection requires two auditor approvals from
     * distinct organizations before an approved action executes.
     */
    static GovernedGenesisV1 governedGenesis(String chainId) {
        return governedGenesis(chainId, List.of(new DirectRolePolicyV1(
                        DIRECT_POLICY_ID, 1, RecordStatus.ACTIVE, "issuer", 100)),
                APPROVAL_POLICY_ID);
    }

    private static GovernedGenesisV1 governedGenesis(
            String chainId,
            List<DirectRolePolicyV1> directPolicies,
            String approvalPolicyId
    ) {
        OrganizationRecordV1 manufacturer = new OrganizationRecordV1(
                "acme-manufacturing", 1, RecordStatus.ACTIVE, new byte[0]);
        OrganizationRecordV1 guildA = new OrganizationRecordV1(
                "auditor-guild-a", 1, RecordStatus.ACTIVE, new byte[0]);
        OrganizationRecordV1 guildB = new OrganizationRecordV1(
                "auditor-guild-b", 1, RecordStatus.ACTIVE, new byte[0]);
        List<GenesisActorV1> actors = List.of(
                genesisActor(chainId, "registry-admin-a",
                        manufacturer.organizationId(), List.of("registry-admin")),
                genesisActor(chainId, "issuer-a",
                        manufacturer.organizationId(), List.of("issuer")),
                genesisActor(chainId, "auditor-a",
                        guildA.organizationId(), List.of("auditor")),
                genesisActor(chainId, "auditor-b",
                        guildB.organizationId(), List.of("auditor")));
        AdministratorAuthorityV1 authority = new AdministratorAuthorityV1(
                AUTHORITY_ID, 1, List.of("registry-admin-a"), 1, 1_000);
        ApprovalPolicyV1 approvalPolicy = new ApprovalPolicyV1(
                approvalPolicyId, 1, RecordStatus.ACTIVE, List.of("issuer"),
                List.of(new ApprovalPolicyV1.RequiredClause(
                        "independent-auditors", "auditor", 2,
                        ApprovalPolicyV1.DistinctBy.ORGANIZATION)),
                ApprovalPolicyV1.RejectionMode.ANY_ELIGIBLE, 600);
        return new GovernedGenesisV1(
                chainId, authority, List.of(manufacturer, guildA, guildB), actors,
                directPolicies, List.of(approvalPolicy),
                GovernedAuthorizationLimitsV1.defaults());
    }

    private static GenesisActorV1 genesisActor(
            String chainId, String actorId, String organizationId, List<String> roles) {
        byte[] seed = demoActorSeed(actorId);
        ActorKeyEpochV1 key = new ActorKeyEpochV1(
                actorId + "-k1", KeyGenUtil.getPublicKeyFromPrivateKey(seed),
                1, 0, RecordStatus.ACTIVE);
        ActorRecordV1 actor = new ActorRecordV1(
                actorId, organizationId, 1, RecordStatus.ACTIVE,
                roles, List.of(key), new byte[0]);
        return new GenesisActorV1(actor, List.of(
                ActorKeyProofV1.sign(chainId, actorId, 1, key, seed)));
    }

    static byte[] catalogArtifactClosure(Path runtimeJar, String bundleId) throws IOException {
        try (ZipFile archive = new ZipFile(runtimeJar.toFile())) {
            ZipEntry entry = archive.getEntry(CATALOG_ENTRY);
            if (entry == null || entry.isDirectory() || entry.getSize() < 1
                    || entry.getSize() > MAX_CATALOG_BYTES) {
                throw new IllegalArgumentException(
                        "runtime JAR has no bounded authoritative plugin catalog");
            }
            byte[] encoded;
            try (InputStream input = archive.getInputStream(entry)) {
                encoded = input.readNBytes(MAX_CATALOG_BYTES + 1);
            }
            if (encoded.length > MAX_CATALOG_BYTES) {
                throw new IllegalArgumentException("runtime plugin catalog exceeds its bound");
            }
            return catalogArtifactClosure(encoded, bundleId);
        }
    }

    static byte[] validatorArtifactClosure(Path validatorBundle) throws IOException {
        CatalogDigests.Digest closure = CatalogDigests.artifactClosure(
                List.of(CatalogDigests.artifact(validatorBundle)));
        return HexFormat.of().parseHex(closure.value().substring(SHA256_PREFIX.length()));
    }

    static byte[] catalogArtifactClosure(byte[] encodedCatalog, String bundleId) {
        try {
            JsonNode root = JSON.readTree(encodedCatalog);
            if (root == null || root.path("schemaVersion").asInt(-1) != 1
                    || !root.path("bundles").isArray()) {
                throw new IllegalArgumentException("runtime plugin catalog is malformed");
            }
            List<JsonNode> matches = new ArrayList<>();
            for (JsonNode bundle : root.path("bundles")) {
                if (bundleId.equals(bundle.path("manifest").path("id").asText())) {
                    matches.add(bundle);
                }
            }
            if (matches.size() != 1) {
                throw new IllegalArgumentException(
                        "runtime plugin catalog must contain exactly one " + bundleId);
            }
            JsonNode selected = matches.getFirst();
            if (!"ARTIFACT_CLOSURE".equals(selected.path("digestMode").asText())) {
                throw new IllegalArgumentException(
                        "authenticated-map validator is not backed by ARTIFACT_CLOSURE evidence");
            }
            String digest = selected.path("digest").asText();
            if (!digest.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalArgumentException(
                        "authenticated-map validator catalog digest is malformed");
            }
            return HexFormat.of().parseHex(digest.substring(SHA256_PREFIX.length()));
        } catch (IOException malformed) {
            throw new IllegalArgumentException("runtime plugin catalog is malformed", malformed);
        }
    }

    private static AuthenticatedMapContract.CollectionDescriptor collection(
            String id,
            int authorization,
            int maximumKeyBytes,
            int maximumValueBytes,
            int valueEncoding,
            String validatorId
    ) {
        return new AuthenticatedMapContract.CollectionDescriptor(
                id, authorization, false, maximumKeyBytes, maximumValueBytes,
                valueEncoding, validatorId);
    }

    private static byte[] productSchemaDefinition() {
        CborSchema.MapNode product = new CborSchema.MapNode(List.of(
                new CborSchema.MapField("sku", true,
                        new CborSchema.TextNode(1, 32, null)),
                new CborSchema.MapField("quantity", true,
                        new CborSchema.IntegerNode(
                                CborSchema.INTEGER_UINT,
                                BigInteger.ZERO,
                                BigInteger.valueOf(1_000_000))),
                new CborSchema.MapField("status", true,
                        new CborSchema.ChoiceNode(List.of(
                                CborSchema.TextNode.literal("active"),
                                CborSchema.TextNode.literal("held"),
                                CborSchema.TextNode.literal("retired")))),
                new CborSchema.MapField("note", false,
                        new CborSchema.TextNode(0, 256, null))));
        return CborSchema.of(product).definition();
    }

    private static List<String> normalizedMembers(List<String> members) {
        if (members == null || members.isEmpty() || members.size() > AppChainConfig.MAX_MEMBERS) {
            throw new IllegalArgumentException("authenticated-map members must contain 1-32 keys");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String member : members) {
            if (member == null || !member.matches("[0-9a-f]{64}") || !unique.add(member)) {
                throw new IllegalArgumentException(
                        "authenticated-map members must be unique lowercase 32-byte keys");
            }
        }
        return List.copyOf(unique);
    }

    private record Profile(
            List<AuthenticatedMapContract.CollectionDescriptor> collections,
            List<AuthenticatedMapContract.ValidatorDescriptor> validators) {
    }

    private record Options(Path validatorBundle, String chainId,
                           List<String> members, int threshold, String sequencerMode, String proposer) {
        private static Options parse(String[] arguments) {
            Path validatorBundle = null;
            String chainId = CHAIN_ID;
            List<String> members = null;
            Integer threshold = null;
            String sequencerMode = null;
            String proposer = "";
            for (int index = 0; index < arguments.length; index += 2) {
                if (index + 1 >= arguments.length) {
                    throw usage();
                }
                String value = arguments[index + 1];
                switch (arguments[index]) {
                    case "--validator-bundle" -> validatorBundle = Path.of(value);
                    case "--chain-id" -> chainId = value;
                    case "--members" -> members = List.of(value.split(",", -1));
                    case "--sequencer-mode" -> sequencerMode = value;
                    case "--proposer" -> proposer = value;
                    case "--threshold" -> {
                        try {
                            threshold = Integer.parseInt(value);
                        } catch (NumberFormatException malformed) {
                            throw usage();
                        }
                    }
                    default -> throw usage();
                }
            }
            if (validatorBundle == null || members == null || threshold == null || sequencerMode == null) {
                throw usage();
            }
            return new Options(validatorBundle, chainId, members, threshold, sequencerMode, proposer);
        }

        private static IllegalArgumentException usage() {
            return new IllegalArgumentException("usage: ShowcaseAuthenticatedMapConfig "
                    + "--validator-bundle <bundle.jar> --chain-id <id> "
                    + "--members <public-key,...> --threshold <n> --sequencer-mode fixed|rotating "
                    + "[--proposer <public-key>]");
        }
    }
}
