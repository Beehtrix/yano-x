package org.yanoproject.x.composite;

import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** Public, canonical mapping from component-local keys to MPF physical keys. */
public final class CompositeStateKeys {
    public static final int MAX_PHYSICAL_KEY_BYTES = 256;
    private static final byte[] PROFILE_MARKER = "~composite/profile/v1"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] COMPONENT_DOMAIN = "yano-composite-state-v1\0"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EFFECT_OWNER_DOMAIN = "~composite/effect-owner/v1/"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] QUOTA_DOMAIN = "~composite/quota/v1/"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WORKFLOW_QUOTA_DOMAIN = "~composite/workflow-quota/v1/"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WORKFLOW_CLAIM_DOMAIN = "~composite/workflow-claim/v1/"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] GOVERNANCE_CONFIG = "~composite/profile-governance/v1/config"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] GOVERNANCE_ACTIVE = "~composite/profile-governance/v1/active"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] GOVERNANCE_DRAINS = "~composite/profile-governance/v1/drains"
            .getBytes(StandardCharsets.US_ASCII);

    private CompositeStateKeys() {
    }

    /**
     * Maps a workflow-local key into its reserved authenticated namespace.
     * The encoding is the ASCII prefix {@code ~composite/workflow-state/v1/<workflowId>/} followed by the
     * unchanged local bytes. It intentionally excludes the generation height so receipts and one-use state
     * survive governed workflow replacement. Component keys cannot collide with this reserved namespace.
     *
     * @param workflowId validated logical workflow id
     * @param localKey nonempty local key, such as a 32-byte source-message id
     * @return a fresh physical key of at most {@link #MAX_PHYSICAL_KEY_BYTES} bytes
     * @throws IllegalArgumentException if either identifier or combined key length is invalid
     */
    public static byte[] workflowStateKey(String workflowId, byte[] localKey) {
        CompositeValidation.id(workflowId, "workflowId");
        byte[] prefix = ("~composite/workflow-state/v1/" + workflowId + "/")
                .getBytes(StandardCharsets.US_ASCII);
        if (localKey == null || localKey.length == 0 || prefix.length + localKey.length > MAX_PHYSICAL_KEY_BYTES) {
            throw new IllegalArgumentException("workflow state key exceeds bound");
        }
        return ByteBuffer.allocate(prefix.length + localKey.length).put(prefix).put(localKey).array();
    }

    /** Reserved authenticated key containing the canonical effective profile. */
    public static byte[] profileMarkerKey() {
        return CompositeCommitmentV1.profileMarkerKey();
    }

    public static byte[] componentKey(String componentId, byte[] localKey) {
        return CompositeCommitmentV1.componentKey(componentId, localKey);
    }

    /** A read-only view of one component's namespace over the composite's committed state. */
    public static AppStateReader componentReader(
            String componentId, AppStateReader committed) {
        return NamespacedStateViews.reader(componentId, committed);
    }

    public static byte[] governanceConfigKey() {
        return GOVERNANCE_CONFIG.clone();
    }

    public static byte[] activeProposalKey() {
        return GOVERNANCE_ACTIVE.clone();
    }

    public static byte[] retiredGenerationDrainsKey() {
        return GOVERNANCE_DRAINS.clone();
    }

    public static byte[] profileEpochKey(long epochNumber) {
        return CompositeCommitmentV1.profileEpochKey(epochNumber);
    }

    public static byte[] currentProfileEpochKey() {
        return CompositeCommitmentV1.currentProfileEpochKey();
    }

    static boolean isComponentKey(byte[] key) {
        return key != null && key.length > COMPONENT_DOMAIN.length
                && Arrays.equals(COMPONENT_DOMAIN,
                Arrays.copyOfRange(key, 0, COMPONENT_DOMAIN.length));
    }

    static byte[] effectOwnerKey(EffectId effectId) {
        byte[] hash = Objects.requireNonNull(effectId, "effectId").hash();
        return ByteBuffer.allocate(EFFECT_OWNER_DOMAIN.length + hash.length)
                .put(EFFECT_OWNER_DOMAIN).put(hash).array();
    }

    static byte[] quotaKey(long blockHeight, ComponentGeneration generation) {
        if (blockHeight < 1) {
            throw new IllegalArgumentException("blockHeight must be >= 1");
        }
        byte[] suffix = (blockHeight + "/" + generation.componentId() + "/" + generation.fromHeight())
                .getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(QUOTA_DOMAIN.length + suffix.length)
                .put(QUOTA_DOMAIN).put(suffix).array();
    }

    static byte[] workflowQuotaKey(long blockHeight, WorkflowDescriptor workflow) {
        if (blockHeight < 1) {
            throw new IllegalArgumentException("blockHeight must be >= 1");
        }
        byte[] suffix = (blockHeight + "/" + workflow.workflowId() + "/" + workflow.fromHeight())
                .getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(WORKFLOW_QUOTA_DOMAIN.length + suffix.length)
                .put(WORKFLOW_QUOTA_DOMAIN).put(suffix).array();
    }

    static byte[] workflowClaimKey(WorkflowDescriptor workflow, String operationId) {
        String id = CompositeValidation.printable(operationId, "workflow operationId");
        byte[] digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(id.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        byte[] workflowId = (workflow.workflowId() + "/" + workflow.fromHeight() + "/")
                .getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(WORKFLOW_CLAIM_DOMAIN.length + workflowId.length + digest.length)
                .put(WORKFLOW_CLAIM_DOMAIN).put(workflowId).put(digest).array();
    }

    static byte[] encodeGeneration(ComponentGeneration generation) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writeString(out, generation.componentId());
            writeString(out, generation.semanticVersion());
            out.writeLong(generation.fromHeight());
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("in-memory generation encoding failed", impossible);
        }
    }

    static ComponentGeneration decodeGeneration(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length == 0 || encoded.length > 512) {
            throw new IllegalArgumentException("invalid effect-owner generation encoding");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded));
            ComponentGeneration generation = new ComponentGeneration(
                    readString(in), readString(in), in.readLong());
            if (in.available() != 0) {
                throw new IllegalArgumentException("trailing effect-owner generation bytes");
            }
            return generation;
        } catch (IOException | RuntimeException malformed) {
            if (malformed instanceof IllegalArgumentException invalid) {
                throw invalid;
            }
            throw new IllegalArgumentException("invalid effect-owner generation encoding", malformed);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 1 || size > CompositeValidation.MAX_TEXT_BYTES || size > in.available()) {
            throw new IllegalArgumentException("invalid generation string length");
        }
        byte[] bytes = in.readNBytes(size);
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("generation string is not canonical UTF-8");
        }
        return value;
    }
}
