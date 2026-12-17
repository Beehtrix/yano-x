package org.yanoproject.x.framework.runtime.appchain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A state history snapshot (ADR-076 D2, D5): the directory {@code snapshots/<height>-<id>} holding every live entry at
 * {@code height} as canonical CBOR records {@code [key, value]} ordered by key (bytewise) in ZSTD chunks
 * ({@code part-<n>.zst}, the codec {@link StateHistoryChunks#CODEC}), and {@code manifest.json}. {@code <id>} is the
 * first 16 hex digits of the SHA-256 of the manifest's bytes. A snapshot is immutable once its directory has its final
 * name (H5).
 *
 * <p>The manifest records the codec, the chain identity, the height, the header state root of that height as a hint
 * (never a trust root), the snapshot it was folded from ({@code base}: a height and an id, the empty trie at height 0
 * with an empty id; absent for a snapshot that was not folded here, which is a pinned base, D7), the entry count, and
 * each part's name, entry count, first key, uncompressed size and SHA-256 (its identity) and compressed size and
 * SHA-256 (the stored object).</p>
 */
final class StateHistorySnapshot {
    static final String FORMAT = "yano-x/state-history-snapshot";
    static final int VERSION = 1;
    static final String SNAPSHOTS = "snapshots";
    static final String MANIFEST = "manifest.json";
    static final String TEMP_PREFIX = ".tmp-";
    /** The file prefix of snapshot parts. */
    static final String PART = "part";
    private static final Pattern NAME = Pattern.compile("(\\d+)-([0-9a-f]{16})");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    /** The snapshot a fold started from: the empty trie at height 0 has an empty id. */
    record Base(long height, String id) {
        Base {
            Objects.requireNonNull(id, "id");
            if (height < 0 || (height == 0) != id.isEmpty()) {
                throw new IllegalArgumentException("snapshot base " + height + "/" + id);
            }
        }

        static final Base EMPTY = new Base(0, "");
    }

    /**
     * One part of a snapshot: a chunk of entries.
     *
     * @param firstKey  the key of its first entry; {@code null} for an empty part
     * @param rawBytes  its uncompressed size
     * @param rawSha256 the SHA-256 of its uncompressed bytes (its identity)
     * @param bytes     its compressed size (the stored object's)
     * @param sha256    the SHA-256 of its compressed bytes (the stored object's)
     */
    record Part(String name, long rows, byte[] firstKey, long rawBytes, String rawSha256, long bytes, String sha256) {
        Part {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(rawSha256, "rawSha256");
            Objects.requireNonNull(sha256, "sha256");
        }

        static Part of(StateHistoryChunks.Chunk chunk) {
            return new Part(chunk.name(), chunk.records(), chunk.firstKey(), chunk.rawBytes(), chunk.rawSha256(),
                    chunk.bytes(), chunk.sha256());
        }
    }

    /**
     * A snapshot's manifest.
     *
     * @param stateRoot the header root of {@code height} when the snapshot was made; a hint
     * @param base      the snapshot it was folded from; {@code null} for a snapshot not folded here (a pinned base)
     */
    record Manifest(StateHistorySegment.ChainIdentity chain, long height, byte[] stateRoot, Base base, long rows,
                    List<Part> parts) {
        Manifest {
            Objects.requireNonNull(chain, "chain");
            Objects.requireNonNull(stateRoot, "stateRoot");
            if (height < 1 || rows < 0 || base != null && base.height() >= height) {
                throw new IllegalArgumentException("snapshot at height " + height);
            }
            parts = List.copyOf(parts);
            if (parts.isEmpty()) {
                throw new IllegalArgumentException("a snapshot has at least one part");
            }
        }

        /** Whether this snapshot was folded from another one or from the empty trie; otherwise it is a pinned base. */
        boolean folded() {
            return base != null;
        }

        byte[] encode() {
            ObjectNode root = JSON.createObjectNode();
            root.put("format", FORMAT);
            root.put("version", VERSION);
            root.put("codec", StateHistoryChunks.CODEC);
            ObjectNode chainNode = root.putObject("chain");
            chainNode.put("chainId", chain.chainId());
            chainNode.put("genesisId", chain.genesisId());
            chainNode.put("stateProfile", chain.stateProfile());
            root.put("height", height);
            root.put("stateRoot", HEX.formatHex(stateRoot));
            if (base == null) {
                root.putNull("base");
            } else {
                root.putObject("base").put("height", base.height()).put("id", base.id());
            }
            root.put("rows", rows);
            ArrayNode partNodes = root.putArray("parts");
            for (Part part : parts) {
                ObjectNode node = partNodes.addObject().put("name", part.name()).put("rows", part.rows());
                if (part.firstKey() == null) {
                    node.putNull("firstKey");
                } else {
                    node.put("firstKey", HEX.formatHex(part.firstKey()));
                }
                node.put("rawBytes", part.rawBytes()).put("rawSha256", part.rawSha256()).put("bytes", part.bytes())
                        .put("sha256", part.sha256());
            }
            try {
                return JSON.writeValueAsBytes(root);
            } catch (IOException failure) {
                throw new IllegalStateException("manifest not encodable", failure);
            }
        }

        static Manifest decode(byte[] bytes) {
            JsonNode root;
            try {
                root = JSON.readTree(bytes);
            } catch (IOException failure) {
                throw new IllegalArgumentException("manifest is not JSON", failure);
            }
            if (root == null || !root.path("format").asText("").equals(FORMAT)
                    || root.path("version").asInt(-1) != VERSION) {
                throw new IllegalArgumentException("not a version " + VERSION + " state history snapshot manifest");
            }
            if (!StateHistoryChunks.CODEC.equals(root.path("codec").asText(""))) {
                throw new IllegalArgumentException("the snapshot manifest's codec is not " + StateHistoryChunks.CODEC);
            }
            JsonNode chainNode = root.path("chain");
            StateHistorySegment.ChainIdentity chain = new StateHistorySegment.ChainIdentity(text(chainNode, "chainId"),
                    text(chainNode, "genesisId"), text(chainNode, "stateProfile"));
            JsonNode baseNode = root.path("base");
            Base base = baseNode.isNull() || baseNode.isMissingNode() ? null
                    : new Base(number(baseNode.path("height")), text(baseNode, "id"));
            List<Part> parts = new ArrayList<>();
            JsonNode partNodes = root.path("parts");
            if (!partNodes.isArray()) {
                throw new IllegalArgumentException("manifest field parts is missing");
            }
            for (JsonNode part : partNodes) {
                String name = text(part, "name");
                if (!StateHistoryChunks.isFile(PART, name)) {
                    throw new IllegalArgumentException("manifest names an unexpected file " + name);
                }
                JsonNode firstKey = part.path("firstKey");
                byte[] first;
                try {
                    first = firstKey.isNull() || firstKey.isMissingNode() ? null : HEX.parseHex(text(part, "firstKey"));
                } catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException("manifest field firstKey is not hex", failure);
                }
                parts.add(new Part(name, number(part.path("rows")), first, number(part.path("rawBytes")),
                        text(part, "rawSha256"), number(part.path("bytes")), text(part, "sha256")));
            }
            byte[] stateRoot;
            try {
                stateRoot = HEX.parseHex(text(root, "stateRoot"));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("manifest field stateRoot is not hex", failure);
            }
            return new Manifest(chain, number(root.path("height")), stateRoot, base, number(root.path("rows")),
                    parts);
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.path(field);
            if (!value.isTextual()) {
                throw new IllegalArgumentException("manifest field " + field + " is missing");
            }
            return value.asText();
        }

        private static long number(JsonNode value) {
            if (!value.isIntegralNumber()) {
                throw new IllegalArgumentException("manifest holds a non-integer where a number belongs");
            }
            return value.asLong();
        }
    }

    private StateHistorySnapshot() {
    }

    /** {@code <height>-<id>} for a manifest of {@code manifestBytes}. */
    static String directoryName(long height, byte[] manifestBytes) {
        return height + "-" + StateHistorySegment.id(manifestBytes);
    }

    /** The height and id a snapshot directory name gives; empty for any other name. */
    static Optional<long[]> parseName(String name) {
        Matcher matcher = NAME.matcher(name);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            long height = Long.parseLong(matcher.group(1));
            return height >= 1 ? Optional.of(new long[]{height}) : Optional.empty();
        } catch (NumberFormatException overflow) {
            return Optional.empty();
        }
    }

    /** The id part of a valid snapshot directory name. */
    static String idOf(String name) {
        return name.substring(name.indexOf('-') + 1);
    }

    /** Decodes {@code bytes} as the manifest of the snapshot named {@code name}, checking the name against it. */
    static Manifest readManifest(String name, byte[] bytes) {
        long height = parseName(name).orElseThrow(() ->
                new IllegalArgumentException(name + " is not a snapshot name"))[0];
        if (!StateHistorySegment.id(bytes).equals(idOf(name))) {
            throw new IllegalArgumentException("the manifest of snapshot " + name + " does not match its name");
        }
        Manifest manifest = Manifest.decode(bytes);
        if (manifest.height() != height) {
            throw new IllegalArgumentException("the manifest of snapshot " + name + " is of height "
                    + manifest.height());
        }
        return manifest;
    }
}
