package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * The chain identity every published object repeats: the anchor datum's {@code chain-id}, {@code chain-genesis-id},
 * {@code application-id}, {@code commitment-profile} and {@code format-fingerprint}. A client checks each object's
 * identity against the anchor datum it trusts.
 *
 * <p>Encoded as {@code [chain-id: tstr, chain-genesis-id: bstr .size 32, application-id: tstr,
 * commitment-profile: tstr, format-fingerprint: bstr .size 32]}; the store namespace is the blake2b-256 of that
 * encoding.</p>
 */
public record PublicationIdentity(String chainId, byte[] chainGenesisId, String applicationId,
                                  String commitmentProfileId, byte[] formatFingerprint) {
    /** Largest text field, as in the anchor datum. */
    public static final int MAX_TEXT_BYTES = 128;

    public PublicationIdentity {
        requireText(chainId, "chainId");
        requireText(applicationId, "applicationId");
        requireText(commitmentProfileId, "commitmentProfileId");
        chainGenesisId = requireHash(chainGenesisId, "chainGenesisId");
        formatFingerprint = requireHash(formatFingerprint, "formatFingerprint");
    }

    @Override public byte[] chainGenesisId() { return chainGenesisId.clone(); }
    @Override public byte[] formatFingerprint() { return formatFingerprint.clone(); }

    /** Canonical CBOR bytes. */
    public byte[] encode() {
        return CanonicalCborWriter.encode(this::write);
    }

    void write(CanonicalCborWriter writer) {
        writer.writeArrayHeader(5).writeText(chainId).writeBytes(chainGenesisId).writeText(applicationId)
                .writeText(commitmentProfileId).writeBytes(formatFingerprint);
    }

    static PublicationIdentity read(CanonicalCborReader reader) {
        reader.expectArray(5);
        String chainId = reader.readText(1, MAX_TEXT_BYTES);
        byte[] genesis = reader.readBytesExact(PublicationFormat.HASH_BYTES);
        String applicationId = reader.readText(1, MAX_TEXT_BYTES);
        String profile = reader.readText(1, MAX_TEXT_BYTES);
        byte[] fingerprint = reader.readBytesExact(PublicationFormat.HASH_BYTES);
        return new PublicationIdentity(chainId, genesis, applicationId, profile, fingerprint);
    }

    /** Strict decode. */
    public static PublicationIdentity decode(byte[] encoded) {
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        PublicationIdentity identity = read(reader);
        reader.requireEnd();
        return identity;
    }

    /** {@code blake2b-256} of the encoded identity: the store namespace. */
    public byte[] namespace() {
        return Blake2bUtil.blake2bHash256(encode());
    }

    /** The namespace in lower-case hex, as it appears in store keys. */
    public String namespaceHex() {
        return HexFormat.of().formatHex(namespace());
    }

    private static void requireText(String value, String field) {
        Objects.requireNonNull(value, field);
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (value.isEmpty() || bytes > MAX_TEXT_BYTES || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(field + " must be 1.." + MAX_TEXT_BYTES + " UTF-8 bytes without NUL");
        }
    }

    private static byte[] requireHash(byte[] value, String field) {
        if (value == null || value.length != PublicationFormat.HASH_BYTES) {
            throw new IllegalArgumentException(field + " must be 32 bytes");
        }
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PublicationIdentity that && chainId.equals(that.chainId)
                && Arrays.equals(chainGenesisId, that.chainGenesisId) && applicationId.equals(that.applicationId)
                && commitmentProfileId.equals(that.commitmentProfileId)
                && Arrays.equals(formatFingerprint, that.formatFingerprint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(chainId, Arrays.hashCode(chainGenesisId), applicationId, commitmentProfileId,
                Arrays.hashCode(formatFingerprint));
    }

    @Override
    public String toString() {
        return "PublicationIdentity[chainId=" + chainId + ", applicationId=" + applicationId
                + ", commitmentProfile=" + commitmentProfileId + "]";
    }
}
