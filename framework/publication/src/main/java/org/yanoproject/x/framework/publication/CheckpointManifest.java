package org.yanoproject.x.framework.publication;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * A {@code state-checkpoint-v1} manifest: the full (redacted) state at one root, split into contiguous path-range
 * parts. {@code ["yano-x/state-checkpoint", 1, [identity, state-root, disclosure, entry-count], [+ part]]} with
 * {@code part = [first-path, last-path, entry-count, content-hash, size, cid]}.
 *
 * <p>A checkpoint counts only once a later advance's pointer attests its manifest's hash on L1: the root check
 * alone does not prove what is disclosed.</p>
 *
 * @param identity   the chain identity
 * @param stateRoot  the checkpoint's root
 * @param disclosure the disclosure rules the parts follow
 * @param entryCount the total entries over all parts
 * @param parts      the parts, in path order
 */
public record CheckpointManifest(PublicationIdentity identity, byte[] stateRoot, DisclosureRules disclosure,
                                 long entryCount, List<PartRef> parts) {

    /** One part's range and digest. */
    public record PartRef(byte[] firstPath, byte[] lastPath, long entryCount, byte[] contentHash, long size,
                          byte[] cid) {
        public PartRef {
            firstPath = hash32(firstPath);
            lastPath = hash32(lastPath);
            contentHash = hash32(contentHash);
            if (entryCount < 1 || size < 1 || size > PublicationFormat.MAX_OBJECT_BYTES
                    || Arrays.compareUnsigned(firstPath, lastPath) > 0
                    || (entryCount == 1) != Arrays.equals(firstPath, lastPath)) {
                throw new IllegalArgumentException("invalid checkpoint part reference");
            }
            Objects.requireNonNull(cid, "cid");
            if (cid.length < 1 || cid.length > PublicationFormat.MAX_CID_BYTES) {
                throw new IllegalArgumentException("invalid part CID");
            }
            cid = cid.clone();
        }

        @Override public byte[] firstPath() { return firstPath.clone(); }
        @Override public byte[] lastPath() { return lastPath.clone(); }
        @Override public byte[] contentHash() { return contentHash.clone(); }
        @Override public byte[] cid() { return cid.clone(); }

        /** The part's content hash and size. */
        public ObjectDigest digest() {
            return new ObjectDigest(contentHash, size, cid);
        }
    }

    public CheckpointManifest {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(disclosure, "disclosure");
        stateRoot = hash32(stateRoot);
        parts = List.copyOf(Objects.requireNonNull(parts, "parts"));
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("a checkpoint has at least one part");
        }
        long total = 0;
        for (int i = 0; i < parts.size(); i++) {
            total = Math.addExact(total, parts.get(i).entryCount());
            if (i > 0 && Arrays.compareUnsigned(parts.get(i - 1).lastPath, parts.get(i).firstPath) >= 0) {
                throw new IllegalArgumentException("checkpoint parts overlap or are out of order");
            }
        }
        if (total != entryCount) {
            throw new IllegalArgumentException("checkpoint entry count differs from its parts");
        }
    }

    @Override public byte[] stateRoot() { return stateRoot.clone(); }

    /** Canonical CBOR bytes. */
    public byte[] encode() {
        return CanonicalCborWriter.encode(writer -> {
            writer.writeArrayHeader(4).writeText(PublicationFormat.CHECKPOINT_TAG)
                    .writeUint(PublicationFormat.VERSION);
            writer.writeArrayHeader(4);
            identity.write(writer);
            writer.writeBytes(stateRoot);
            disclosure.write(writer);
            writer.writeUint(entryCount);
            writer.writeArrayHeader(parts.size());
            for (PartRef part : parts) {
                writer.writeArrayHeader(6).writeBytes(part.firstPath).writeBytes(part.lastPath)
                        .writeUint(part.entryCount).writeBytes(part.contentHash).writeUint(part.size)
                        .writeBytes(part.cid);
            }
        });
    }

    /** The manifest's own digest: what an attestation pins. */
    public ObjectDigest digest() {
        return ObjectDigest.of(encode());
    }

    /** Strict decode. */
    public static CheckpointManifest decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > PublicationFormat.MAX_MANIFEST_BYTES) {
            throw new IllegalArgumentException("checkpoint manifest exceeds our decode bounds");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(4);
        if (!PublicationFormat.CHECKPOINT_TAG.equals(reader.readText(1, 64))) {
            throw new IllegalArgumentException("not a state checkpoint manifest");
        }
        if (reader.readUint() != PublicationFormat.VERSION) {
            throw new IllegalArgumentException("unsupported checkpoint version");
        }
        reader.expectArray(4);
        PublicationIdentity identity = PublicationIdentity.read(reader);
        byte[] root = reader.readBytesExact(32);
        DisclosureRules disclosure = DisclosureRules.read(reader);
        long entryCount = reader.readUint();
        long partCount = reader.readArrayHeader();
        if (partCount < 1 || partCount > PublicationFormat.MAX_MANIFEST_BYTES / 100) {
            throw new IllegalArgumentException("checkpoint part count exceeds our decode bounds");
        }
        List<PartRef> parts = new ArrayList<>();
        for (long i = 0; i < partCount; i++) {
            reader.expectArray(6);
            parts.add(new PartRef(reader.readBytesExact(32), reader.readBytesExact(32), reader.readUint(),
                    reader.readBytesExact(32), reader.readUint(),
                    reader.readBytes(1, PublicationFormat.MAX_CID_BYTES)));
        }
        reader.requireEnd();
        return new CheckpointManifest(identity, root, disclosure, entryCount, parts);
    }

    private static byte[] hash32(byte[] value) {
        if (value == null || value.length != 32) {
            throw new IllegalArgumentException("hashes and paths must be 32 bytes");
        }
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CheckpointManifest that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(stateRoot);
    }
}
