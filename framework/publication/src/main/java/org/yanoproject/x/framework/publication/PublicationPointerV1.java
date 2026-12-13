package org.yanoproject.x.framework.publication;

import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborReader;
import org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The publication pointer an advance carries under transaction metadata label 7015 (ADR-059 D8g §7, §4.2 of the
 * M4a design): a Cardano metadatum map with unsigned keys.
 * <pre>
 * { 0: 1,                                  ; version
 *   1: bstr .size 32,                      ; the change set's content hash
 *   2: uint,                               ; the change set's size
 *   3: [* bstr .size (1..64)],             ; the change set's CIDs
 *   4: [* [* tstr .size (1..64)]],         ; advisory base URLs, each split into 64-byte pieces
 *   5: bstr .size 32,                      ; base-root
 *   ? 6: bstr .size 32,                    ; the previous change set's hash: a locator only, never checked
 *   ? 7: [root, manifest-hash, manifest-size, manifest-cid] }  ; checkpoint attestation
 * </pre>
 * Members check fields 1, 2, 3, 5 and 7 against their own bytes and ignore 4 and 6. Field 6 is omitted, not null,
 * when there is no previous change set: Cardano metadata has no null.
 *
 * @param contentHash    the change set's blake2b-256
 * @param size           the change set's size in bytes
 * @param cids           the change set's in-house CIDs (empty when the leader publishes to no IPFS store)
 * @param baseUrls       advisory base URLs
 * @param baseRoot       the root of the anchor the advance spends
 * @param previousHash   the previous change set's hash, a locator only
 * @param attestation    a checkpoint attestation, when the advance carries one
 */
public record PublicationPointerV1(byte[] contentHash, long size, List<byte[]> cids, List<String> baseUrls,
                                   byte[] baseRoot, Optional<byte[]> previousHash,
                                   Optional<Attestation> attestation) {
    /** The metadata label. */
    public static final long LABEL = PublicationFormat.POINTER_LABEL;
    /** Largest metadatum text or bytes, in bytes. */
    public static final int METADATUM_MAX_BYTES = 64;
    /** Our decode bound on an encoded pointer. */
    public static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_LIST = 32;

    /**
     * A checkpoint attestation: the manifest of the checkpoint at {@code root}.
     *
     * @param root         the checkpoint root
     * @param manifestHash blake2b-256 of the manifest
     * @param manifestSize the manifest's size
     * @param manifestCid  the manifest's in-house CID
     */
    public record Attestation(byte[] root, byte[] manifestHash, long manifestSize, byte[] manifestCid) {
        public Attestation {
            root = hash32(root, "root");
            manifestHash = hash32(manifestHash, "manifestHash");
            if (manifestSize < 1 || manifestSize > PublicationFormat.MAX_MANIFEST_BYTES) {
                throw new IllegalArgumentException("manifest size must be 1.." + PublicationFormat.MAX_MANIFEST_BYTES);
            }
            manifestCid = cid(manifestCid);
        }

        @Override public byte[] root() { return root.clone(); }
        @Override public byte[] manifestHash() { return manifestHash.clone(); }
        @Override public byte[] manifestCid() { return manifestCid.clone(); }

        /** The attestation of {@code manifest}. */
        public static Attestation of(CheckpointManifest manifest) {
            ObjectDigest digest = manifest.digest();
            return new Attestation(manifest.stateRoot(), digest.contentHash(), digest.size(), digest.cid());
        }

        /** True when it names exactly these manifest bytes. */
        public boolean names(ObjectDigest manifest) {
            return Arrays.equals(manifestHash, manifest.contentHash()) && manifestSize == manifest.size();
        }

        @Override public boolean equals(Object o) {
            return o instanceof Attestation a && Arrays.equals(root, a.root)
                    && Arrays.equals(manifestHash, a.manifestHash) && manifestSize == a.manifestSize
                    && Arrays.equals(manifestCid, a.manifestCid);
        }
        @Override public int hashCode() { return Arrays.hashCode(root) * 31 + Arrays.hashCode(manifestHash); }
    }

    public PublicationPointerV1 {
        contentHash = hash32(contentHash, "contentHash");
        if (size < 0 || size > PublicationFormat.MAX_OBJECT_BYTES) {
            throw new IllegalArgumentException("change set size out of range");
        }
        Objects.requireNonNull(cids, "cids");
        Objects.requireNonNull(baseUrls, "baseUrls");
        if (cids.size() > MAX_LIST || baseUrls.size() > MAX_LIST) {
            throw new IllegalArgumentException("too many CIDs or URLs");
        }
        cids = cids.stream().map(PublicationPointerV1::cid).toList();
        baseUrls = List.copyOf(baseUrls);
        baseUrls.forEach(url -> {
            if (url.isEmpty() || url.getBytes(StandardCharsets.UTF_8).length > METADATUM_MAX_BYTES * MAX_LIST) {
                throw new IllegalArgumentException("invalid base URL");
            }
        });
        baseRoot = hash32(baseRoot, "baseRoot");
        Objects.requireNonNull(previousHash, "previousHash");
        previousHash = previousHash.map(hash -> hash32(hash, "previousHash"));
        Objects.requireNonNull(attestation, "attestation");
    }

    /** A pointer to the change set with {@code digest}. */
    public static PublicationPointerV1 of(ObjectDigest changeSet, byte[] baseRoot, boolean withCid) {
        return new PublicationPointerV1(changeSet.contentHash(), changeSet.size(),
                withCid ? List.of(changeSet.cid()) : List.of(), List.of(), baseRoot, Optional.empty(),
                Optional.empty());
    }

    @Override public byte[] contentHash() { return contentHash.clone(); }
    @Override public byte[] baseRoot() { return baseRoot.clone(); }
    @Override public List<byte[]> cids() { return cids.stream().map(byte[]::clone).toList(); }
    @Override public Optional<byte[]> previousHash() { return previousHash.map(byte[]::clone); }

    /** The same pointer with a checkpoint attestation. */
    public PublicationPointerV1 withAttestation(Attestation value) {
        return new PublicationPointerV1(contentHash, size, cids, baseUrls, baseRoot, previousHash,
                Optional.of(value));
    }

    /** The same pointer with a previous change set hash (locator). */
    public PublicationPointerV1 withPreviousHash(byte[] value) {
        return new PublicationPointerV1(contentHash, size, cids, baseUrls, baseRoot, Optional.of(value),
                attestation);
    }

    /** The same pointer with advisory base URLs. */
    public PublicationPointerV1 withBaseUrls(List<String> value) {
        return new PublicationPointerV1(contentHash, size, cids, value, baseRoot, previousHash, attestation);
    }

    /** True when it names exactly these change set bytes (hash and size). */
    public boolean names(ObjectDigest changeSet) {
        return Arrays.equals(contentHash, changeSet.contentHash()) && size == changeSet.size();
    }

    /** The pointer metadatum (the value under label 7015), canonical CBOR. */
    public byte[] encode() {
        return CanonicalCborWriter.encode(this::write);
    }

    /**
     * The whole auxiliary data of an advance that carries only this pointer: the metadata map
     * {@code {7015: pointer}}, canonical CBOR. Its blake2b-256 is the body's {@code auxiliary_data_hash}.
     */
    public byte[] encodeAuxiliaryData() {
        return CanonicalCborWriter.encode(writer -> {
            writer.writeMapHeader(1).writeUint(LABEL);
            write(writer);
        });
    }

    private void write(CanonicalCborWriter writer) {
        int fields = 6 + (previousHash.isPresent() ? 1 : 0) + (attestation.isPresent() ? 1 : 0);
        writer.writeMapHeader(fields);
        writer.writeUint(0).writeUint(1);
        writer.writeUint(1).writeBytes(contentHash);
        writer.writeUint(2).writeUint(size);
        writer.writeUint(3).writeArrayHeader(cids.size());
        cids.forEach(writer::writeBytes);
        writer.writeUint(4).writeArrayHeader(baseUrls.size());
        for (String url : baseUrls) {
            List<String> pieces = split(url);
            writer.writeArrayHeader(pieces.size());
            pieces.forEach(writer::writeText);
        }
        writer.writeUint(5).writeBytes(baseRoot);
        if (previousHash.isPresent()) {
            writer.writeUint(6).writeBytes(previousHash.get());
        }
        if (attestation.isPresent()) {
            Attestation value = attestation.get();
            writer.writeUint(7).writeArrayHeader(4).writeBytes(value.root).writeBytes(value.manifestHash)
                    .writeUint(value.manifestSize).writeBytes(value.manifestCid);
        }
    }

    /** Strict decode of the pointer metadatum. */
    public static PublicationPointerV1 decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > MAX_BYTES) {
            throw new IllegalArgumentException("publication pointer exceeds our decode bounds");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        PublicationPointerV1 pointer = read(reader);
        reader.requireEnd();
        return pointer;
    }

    /** Strict decode of auxiliary data that must hold exactly {@code {7015: pointer}} and nothing else. */
    public static PublicationPointerV1 decodeAuxiliaryData(byte[] auxiliaryData) {
        Objects.requireNonNull(auxiliaryData, "auxiliaryData");
        if (auxiliaryData.length > MAX_BYTES) {
            throw new IllegalArgumentException("auxiliary data exceeds our decode bounds");
        }
        CanonicalCborReader reader = CanonicalCborReader.of(auxiliaryData);
        if (reader.readMapHeader() != 1 || reader.readUint() != LABEL) {
            throw new IllegalArgumentException("auxiliary data must hold exactly label 7015");
        }
        PublicationPointerV1 pointer = read(reader);
        reader.requireEnd();
        return pointer;
    }

    private static PublicationPointerV1 read(CanonicalCborReader reader) {
        long fields = reader.readMapHeader();
        if (fields < 6 || fields > 8) {
            throw new IllegalArgumentException("publication pointer has " + fields + " fields");
        }
        expectKey(reader, 0);
        if (reader.readUint() != 1) {
            throw new IllegalArgumentException("unsupported publication pointer version");
        }
        expectKey(reader, 1);
        byte[] hash = reader.readBytesExact(32);
        expectKey(reader, 2);
        long size = reader.readUint();
        expectKey(reader, 3);
        List<byte[]> cids = new ArrayList<>();
        long cidCount = reader.readArrayHeader();
        if (cidCount > MAX_LIST) {
            throw new IllegalArgumentException("too many CIDs");
        }
        for (long i = 0; i < cidCount; i++) {
            cids.add(reader.readBytes(1, METADATUM_MAX_BYTES));
        }
        expectKey(reader, 4);
        List<String> urls = new ArrayList<>();
        long urlCount = reader.readArrayHeader();
        if (urlCount > MAX_LIST) {
            throw new IllegalArgumentException("too many URLs");
        }
        for (long i = 0; i < urlCount; i++) {
            long pieces = reader.readArrayHeader();
            if (pieces < 1 || pieces > MAX_LIST) {
                throw new IllegalArgumentException("invalid URL pieces");
            }
            StringBuilder url = new StringBuilder();
            List<String> read = new ArrayList<>();
            for (long p = 0; p < pieces; p++) {
                String piece = reader.readText(1, METADATUM_MAX_BYTES);
                read.add(piece);
                url.append(piece);
            }
            if (!read.equals(split(url.toString()))) {
                throw new IllegalArgumentException("URL is not split canonically");
            }
            urls.add(url.toString());
        }
        expectKey(reader, 5);
        byte[] base = reader.readBytesExact(32);
        Optional<byte[]> previous = Optional.empty();
        Optional<Attestation> attestation = Optional.empty();
        long remaining = fields - 6;
        long lastKey = 5;
        while (remaining-- > 0) {
            long key = reader.readUint();
            if (key <= lastKey) {
                throw new IllegalArgumentException("publication pointer keys are unsorted");
            }
            lastKey = key;
            if (key == 6) {
                previous = Optional.of(reader.readBytesExact(32));
            } else if (key == 7) {
                reader.expectArray(4);
                attestation = Optional.of(new Attestation(reader.readBytesExact(32), reader.readBytesExact(32),
                        reader.readUint(), reader.readBytes(1, METADATUM_MAX_BYTES)));
            } else {
                throw new IllegalArgumentException("unknown publication pointer field " + key);
            }
        }
        return new PublicationPointerV1(hash, size, cids, urls, base, previous, attestation);
    }

    /** Splits text into UTF-8 pieces of at most 64 bytes, never inside a code point. */
    static List<String> split(String text) {
        List<String> pieces = new ArrayList<>();
        StringBuilder piece = new StringBuilder();
        int pieceBytes = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            String character = new String(Character.toChars(codePoint));
            int bytes = character.getBytes(StandardCharsets.UTF_8).length;
            if (pieceBytes + bytes > METADATUM_MAX_BYTES) {
                pieces.add(piece.toString());
                piece.setLength(0);
                pieceBytes = 0;
            }
            piece.append(character);
            pieceBytes += bytes;
            i += Character.charCount(codePoint);
        }
        if (!piece.isEmpty()) {
            pieces.add(piece.toString());
        }
        return pieces;
    }

    private static void expectKey(CanonicalCborReader reader, long key) {
        if (reader.readUint() != key) {
            throw new IllegalArgumentException("publication pointer field " + key + " is missing or unsorted");
        }
    }

    private static byte[] hash32(byte[] value, String field) {
        if (value == null || value.length != 32) {
            throw new IllegalArgumentException(field + " must be 32 bytes");
        }
        return value.clone();
    }

    private static byte[] cid(byte[] value) {
        if (value == null || value.length < 1 || value.length > METADATUM_MAX_BYTES) {
            throw new IllegalArgumentException("a CID must be 1..64 bytes");
        }
        return value.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PublicationPointerV1 that && Arrays.equals(encode(), that.encode());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(contentHash);
    }
}
