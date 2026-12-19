package org.yanoproject.x.framework.runtime.appchain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A state history snapshot (ADR-076 D2, D5): every live entry at {@code height} as canonical CBOR records
 * {@code [key, value]} ordered by key (bytewise) in ZSTD chunks (the codec {@link StateHistoryChunks#CODEC}), in two
 * streams (r16):
 * <ul>
 *   <li>its own <b>state parts</b> {@code snapshots/<height>-<id>/part-<n>.zst}: every live entry except the per-block
 *       entries, rewritten by each fold;</li>
 *   <li>the <b>entry parts</b> it shares with earlier snapshots, {@code entries/<from>-<to>-<sha>.zst}: the per-block
 *       entries {@code blockKey(from..to)} (ADR-071 D1), written once by the fold of their interval and never
 *       deleted locally. {@code <sha>} is the first 16 hex digits of the part's compressed SHA-256, so a name always
 *       means the same bytes.</li>
 * </ul>
 * {@code <id>} is the first 16 hex digits of the SHA-256 of the manifest's bytes. A snapshot is immutable once its
 * directory has its final name, and an entry part once it has its name (H5).
 *
 * <p>The manifest (version 2, M8) records the codec, the chain identity, the height, the header state root of that
 * height as a hint (never a trust root), the snapshot it was folded from ({@code base}: a height and an id, the empty
 * trie at height 0 with an empty id; absent for a snapshot that was not folded here, which is a pinned base, D7), the
 * state parts' entry count, each state part's name, entry count, uncompressed size and SHA-256 (its identity) and
 * compressed size and SHA-256 (the stored object), and, in height order, every entry part the snapshot uses by path,
 * first and last height, row count and the same sizes and checksums. A version 1 manifest (before M8, which held the
 * per-block entries in its own parts) is refused by name: M8 starts from a fresh archive directory and store prefix.</p>
 */
final class StateHistorySnapshot {
    static final String FORMAT = "yano-x/state-history-snapshot";
    static final int VERSION = 2;
    /** The manifest version before M8: per-block entries in the snapshot's own parts. Refused by name. */
    static final int PRE_M8_VERSION = 1;
    /** The directory (and store key prefix) of the shared entry parts. */
    static final String ENTRIES = StateHistorySource.ENTRIES;
    static final String SNAPSHOTS = "snapshots";
    static final String MANIFEST = "manifest.json";
    static final String TEMP_PREFIX = ".tmp-";
    /** The file prefix of snapshot parts. */
    static final String PART = "part";
    private static final Pattern NAME = Pattern.compile("(\\d+)-([0-9a-f]{16})");
    private static final Pattern ENTRY_PART = Pattern.compile("(\\d+)-(\\d+)-([0-9a-f]{16})\\.zst");
    private static final byte[] ENTRY_PREFIX = FinalizedBlockMessageRootIndex.keyPrefix();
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
     * @param rawBytes  its uncompressed size
     * @param rawSha256 the SHA-256 of its uncompressed bytes (its identity)
     * @param bytes     its compressed size (the stored object's)
     * @param sha256    the SHA-256 of its compressed bytes (the stored object's)
     */
    record Part(String name, long rows, long rawBytes, String rawSha256, long bytes, String sha256) {
        Part {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(rawSha256, "rawSha256");
            Objects.requireNonNull(sha256, "sha256");
        }

        static Part of(StateHistoryChunks.Chunk chunk) {
            return new Part(chunk.name(), chunk.records(), chunk.rawBytes(), chunk.rawSha256(), chunk.bytes(),
                    chunk.sha256());
        }
    }

    /**
     * One shared entry part (r16): the per-block entries {@code blockKey(from..to)}, one row per height, in a chunk
     * named {@code <from>-<to>-<sha>.zst} under {@code entries/}.
     *
     * @param rawBytes  its uncompressed size
     * @param rawSha256 the SHA-256 of its uncompressed bytes (its identity)
     * @param bytes     its compressed size (the stored object's)
     * @param sha256    the SHA-256 of its compressed bytes (the stored object's), which its name carries
     */
    record EntryPart(String name, long from, long to, long rows, long rawBytes, String rawSha256, long bytes,
                     String sha256) {
        EntryPart {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(rawSha256, "rawSha256");
            Objects.requireNonNull(sha256, "sha256");
            if (from < 1 || to < from || !name.equals(entryPartName(from, to, sha256))) {
                throw new IllegalArgumentException("entry part " + name + " does not match its heights " + from
                        + ".." + to + " and SHA-256");
            }
        }

        static EntryPart of(StateHistoryChunks.Chunk chunk) {
            return new EntryPart(entryPartName(chunk.firstHeight(), chunk.lastHeight(), chunk.sha256()),
                    chunk.firstHeight(), chunk.lastHeight(), chunk.records(), chunk.rawBytes(), chunk.rawSha256(),
                    chunk.bytes(), chunk.sha256());
        }

        /** Its path relative to the archive root or the store prefix: {@code entries/<name>}. */
        String path() {
            return ENTRIES + "/" + name;
        }
    }
    /**
     * A snapshot's manifest.
     *
     * @param stateRoot      the header root of {@code height} when the snapshot was made; a hint
     * @param base           the snapshot it was folded from; {@code null} for a snapshot not folded here (a pinned
     *                       base)
     * @param rows           the state parts' entry count
     * @param parts          the state parts
     * @param entryParts     the entry parts in height order; {@code null} in a {@link #summary() summary}
     * @param entryPartCount the number of entry parts
     * @param entryPartBytes their compressed bytes
     */
    record Manifest(StateHistorySegment.ChainIdentity chain, long height, byte[] stateRoot, Base base, long rows,
                    List<Part> parts, List<EntryPart> entryParts, int entryPartCount, long entryPartBytes) {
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
            if (entryParts != null) {
                entryParts = List.copyOf(entryParts);
                entryPartCount = entryParts.size();
                entryPartBytes = entryParts.stream().mapToLong(EntryPart::bytes).sum();
            }
        }

        Manifest(StateHistorySegment.ChainIdentity chain, long height, byte[] stateRoot, Base base, long rows,
                 List<Part> parts, List<EntryPart> entryParts) {
            this(chain, height, stateRoot, base, rows, parts, Objects.requireNonNull(entryParts, "entryParts"), 0,
                    0);
        }

        /**
         * The entry parts, in height order. A {@link #summary() summary} (what a scan keeps, H6) has none: the list
         * is read from the manifest in use ({@link StateHistoryArchiveView#entryParts}).
         */
        @Override
        public List<EntryPart> entryParts() {
            if (entryParts == null) {
                throw new IllegalStateException("a scanned snapshot keeps no entry-part list (ADR-076 H6); read it "
                        + "from its manifest");
            }
            return entryParts;
        }

        /** This manifest without its entry-part list, which grows with the snapshot's height (H6). */
        Manifest summary() {
            return entryParts == null ? this : new Manifest(chain, height, stateRoot, base, rows, parts, null,
                    entryPartCount, entryPartBytes);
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
                partNodes.addObject().put("name", part.name()).put("rows", part.rows())
                        .put("rawBytes", part.rawBytes()).put("rawSha256", part.rawSha256()).put("bytes", part.bytes())
                        .put("sha256", part.sha256());
            }
            ArrayNode entryNodes = root.putArray("entries");
            for (EntryPart part : entryParts()) {
                entryNodes.addObject().put("path", part.path()).put("from", part.from()).put("to", part.to())
                        .put("rows", part.rows()).put("rawBytes", part.rawBytes()).put("rawSha256", part.rawSha256())
                        .put("bytes", part.bytes()).put("sha256", part.sha256());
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
            if (root == null || !root.path("format").asText("").equals(FORMAT)) {
                throw new IllegalArgumentException("not a state history snapshot manifest");
            }
            if (root.path("version").asInt(-1) == PRE_M8_VERSION) {
                throw new PreM8Manifest();
            }
            if (root.path("version").asInt(-1) != VERSION) {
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
                Part entry = new Part(name, number(part.path("rows")), number(part.path("rawBytes")),
                        text(part, "rawSha256"), number(part.path("bytes")), text(part, "sha256"));
                StateHistoryChunks.checkListedSizes(name, entry.rawBytes(), entry.bytes());
                parts.add(entry);
            }
            List<EntryPart> entryParts = new ArrayList<>();
            JsonNode entryNodes = root.path("entries");
            if (!entryNodes.isArray()) {
                throw new IllegalArgumentException("manifest field entries is missing");
            }
            for (JsonNode part : entryNodes) {
                String path = text(part, "path");
                if (!path.startsWith(ENTRIES + "/") || !ENTRY_PART.matcher(path.substring(ENTRIES.length() + 1))
                        .matches()) {
                    throw new IllegalArgumentException("manifest names an unexpected entry part " + path);
                }
                String name = path.substring(ENTRIES.length() + 1);
                EntryPart entry = new EntryPart(name, number(part.path("from")), number(part.path("to")),
                        number(part.path("rows")), number(part.path("rawBytes")), text(part, "rawSha256"),
                        number(part.path("bytes")), text(part, "sha256"));
                StateHistoryChunks.checkListedSizes(path, entry.rawBytes(), entry.bytes());
                entryParts.add(entry);
            }
            byte[] stateRoot;
            try {
                stateRoot = HEX.parseHex(text(root, "stateRoot"));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("manifest field stateRoot is not hex", failure);
            }
            return new Manifest(chain, number(root.path("height")), stateRoot, base, number(root.path("rows")),
                    parts, entryParts);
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

    /** A snapshot manifest written before M8 (version 1): refused by name, never read (no migration, preview). */
    static final class PreM8Manifest extends IllegalArgumentException {
        PreM8Manifest() {
            super("a snapshot manifest of version " + PRE_M8_VERSION + ", written before per-block entry parts "
                    + "(ADR-076 M8); M8 starts from a fresh archive directory and store prefix");
        }
    }

    private StateHistorySnapshot() {
    }

    /** {@code <from>-<to>-<sha>.zst}, {@code <sha>} the first 16 hex digits of the compressed SHA-256. */
    static String entryPartName(long from, long to, String sha256) {
        return from + "-" + to + "-" + sha256.substring(0, Math.min(16, sha256.length())) + StateHistoryChunks.SUFFIX;
    }

    /** Whether {@code name} is an entry part's file name, {@code <from>-<to>-<sha>.zst}. */
    static boolean isEntryPartName(String name) {
        return ENTRY_PART.matcher(name).matches();
    }

    /** Whether {@code key} is a per-block entry key: it starts with the entry prefix ({@code KEY_PREFIX}). */
    static boolean isEntryKey(byte[] key) {
        return key.length >= ENTRY_PREFIX.length
                && Arrays.equals(key, 0, ENTRY_PREFIX.length, ENTRY_PREFIX, 0, ENTRY_PREFIX.length);
    }

    /**
     * D5's single-put check (r16a): the write record of {@code height} holds exactly one write to a key with the entry
     * prefix, and it is a put of {@code blockKey(height)}. {@code null} when it holds; otherwise what is wrong.
     */
    static String singlePutViolation(long height, List<StateChangeRecordCodec.Entry> entries) {
        byte[] expected = FinalizedBlockMessageRootIndex.blockKey(height);
        int writes = 0;
        String wrong = null;
        for (StateChangeRecordCodec.Entry entry : entries) {
            if (!isEntryKey(entry.key())) {
                continue;
            }
            writes++;
            if (entry.value() == null) {
                wrong = "deletes a per-block entry key";
            } else if (!Arrays.equals(entry.key(), expected)) {
                wrong = "puts a per-block entry key other than its own height's";
            }
        }
        if (writes == 0) {
            return "holds no put of its per-block entry";
        }
        if (writes > 1) {
            return "holds " + writes + " writes under the per-block entry prefix, not one";
        }
        return wrong;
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
