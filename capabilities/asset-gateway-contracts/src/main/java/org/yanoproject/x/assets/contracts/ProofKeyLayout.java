package org.yanoproject.x.assets.contracts;

import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Where the payment ledger's proved records live in the authenticated state (ADR-059 V2, ADR-066 D8 item 3): the one
 * derivation of the fixed key prefixes the vault, forced-inbox, exit-mode and open-vault scripts take as parameters,
 * and of the physical keys and query paths every reader of the ledger uses.
 *
 * <p><b>Standalone.</b> A chain whose state machine is {@code asset-payments} writes its local keys as they are, so each
 * parameter is the ledger's own local prefix: {@code ap/claim/}, {@code ap/deposit/}, {@code ap/x/}, {@code ap/forced/}
 * and the status key {@code ap/domain-status}.
 *
 * <p><b>Composite component.</b> A component's local key is stored at
 * {@link CompositeCommitmentV1#componentKey} {@code = domain ‖ len(id) ‖ id ‖ u16(len(local)) ‖ local}. The length
 * field covers the whole local key, so a fixed physical prefix exists only for a fixed-length suffix: every proved key
 * has one ({@code ClaimId}, {@code DepositId} and {@code RequestId} are 32 bytes; an exit leaf is
 * {@code VaultId ‖ AccountId}, 32 + 28 bytes; the status key has none). The parameter is the physical key of the local
 * key with the suffix left out, so {@code parameter ‖ suffix} is exactly the stored key. The scripts are unchanged: a
 * composite chain applies them with these parameters and so has its own script hashes and addresses.
 *
 * <p>Every parameter is at most {@link #MAX_PARAMETER_BYTES} bytes (the bound the deployment manifest and the tooling
 * hold the scripts' key parameters to); a component id that makes any longer is refused, so a genesis never pins a key
 * no tool can carry. With the composite domain the longest parameter, the status key, is {@code 43 + len(id)} bytes,
 * so a component id is at most 21 characters.
 */
public final class ProofKeyLayout {
    /** The bound on each derived key parameter. */
    public static final int MAX_PARAMETER_BYTES = 64;
    /** The payment ledger's local key prefix. */
    public static final String LEDGER_PREFIX = "ap/";
    /** An account id: the holder part of an exit-leaf key. */
    public static final int ACCOUNT_BYTES = 28;

    /** One proved key parameter: its local prefix and the length of the suffix the scripts append. */
    public enum Parameter {
        CLAIM("claim key prefix", LEDGER_PREFIX + "claim/", Hash32.BYTES),
        DEPOSIT("deposit key prefix", LEDGER_PREFIX + "deposit/", Hash32.BYTES),
        EXIT("exit key prefix", LEDGER_PREFIX + "x/", Hash32.BYTES + ACCOUNT_BYTES),
        FORCED("forced key prefix", LEDGER_PREFIX + "forced/", Hash32.BYTES),
        DOMAIN_STATUS("domain status key", LEDGER_PREFIX + "domain-status", 0);

        private final String label;
        private final byte[] local;
        private final int suffixBytes;

        Parameter(String label, String local, int suffixBytes) {
            this.label = label;
            this.local = local.getBytes(StandardCharsets.US_ASCII);
            this.suffixBytes = suffixBytes;
        }

        public String label() {
            return label;
        }

        /** The standalone (local) prefix. */
        public byte[] local() {
            return local.clone();
        }

        public int suffixBytes() {
            return suffixBytes;
        }
    }

    private static final ProofKeyLayout STANDALONE = new ProofKeyLayout(null);

    private final String componentId;
    private final byte[][] parameters = new byte[Parameter.values().length][];

    private ProofKeyLayout(String componentId) {
        this.componentId = componentId;
        for (Parameter parameter : Parameter.values()) {
            byte[] derived = componentId == null ? parameter.local() : physicalPrefix(componentId, parameter);
            if (derived.length > MAX_PARAMETER_BYTES) {
                throw new IllegalArgumentException("component id " + componentId + " makes the physical "
                        + parameter.label() + " " + derived.length + " bytes; the scripts' key parameters are at most "
                        + MAX_PARAMETER_BYTES + " (ADR-066 D8)");
            }
            parameters[parameter.ordinal()] = derived;
        }
    }

    /** The standalone layout: the ledger's local prefixes. */
    public static ProofKeyLayout standalone() {
        return STANDALONE;
    }

    /**
     * The layout of the payments component {@code componentId} of a composite chain.
     *
     * @throws IllegalArgumentException if the id is not a component id, or makes a parameter longer than
     *                                  {@link #MAX_PARAMETER_BYTES}
     */
    public static ProofKeyLayout composite(String componentId) {
        Objects.requireNonNull(componentId, "componentId");
        // CompositeCommitmentV1 validates the id's form.
        CompositeCommitmentV1.componentKey(componentId, new byte[] {0});
        return new ProofKeyLayout(componentId);
    }

    /** {@link #composite} for a present id, {@link #standalone} otherwise. */
    public static ProofKeyLayout of(Optional<String> componentId) {
        return componentId.map(ProofKeyLayout::composite).orElse(STANDALONE);
    }

    /** The component id, or empty for the standalone layout. */
    public Optional<String> componentId() {
        return Optional.ofNullable(componentId);
    }

    public boolean isComposite() {
        return componentId != null;
    }

    /** The derived parameter. */
    public byte[] parameter(Parameter parameter) {
        return parameters[parameter.ordinal()].clone();
    }

    public byte[] claimKeyPrefix() {
        return parameter(Parameter.CLAIM);
    }

    public byte[] depositKeyPrefix() {
        return parameter(Parameter.DEPOSIT);
    }

    public byte[] exitKeyPrefix() {
        return parameter(Parameter.EXIT);
    }

    public byte[] forcedKeyPrefix() {
        return parameter(Parameter.FORCED);
    }

    public byte[] domainStatusKey() {
        return parameter(Parameter.DOMAIN_STATUS);
    }

    /** Where the ledger's {@code localKey} is stored: itself standalone, its component key in a composite. */
    public byte[] physicalKey(byte[] localKey) {
        Objects.requireNonNull(localKey, "localKey");
        return componentId == null ? localKey.clone() : CompositeCommitmentV1.componentKey(componentId, localKey);
    }

    /** The path that reaches the ledger's query {@code localPath}: itself standalone, scoped to the component. */
    public String queryPath(String localPath) {
        Objects.requireNonNull(localPath, "localPath");
        return componentId == null ? localPath : "components/" + componentId + "/" + localPath;
    }

    private static byte[] physicalPrefix(String componentId, Parameter parameter) {
        byte[] local = parameter.local;
        // The physical key of the local prefix followed by a stand-in suffix, with the stand-in cut off again.
        byte[] key = CompositeCommitmentV1.componentKey(componentId,
                ByteBuffer.allocate(local.length + parameter.suffixBytes).put(local).array());
        return Arrays.copyOf(key, key.length - parameter.suffixBytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ProofKeyLayout layout && Objects.equals(componentId, layout.componentId);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(componentId);
    }

    @Override
    public String toString() {
        return componentId == null ? "standalone" : "component " + componentId;
    }
}
