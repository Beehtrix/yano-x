package org.yanoproject.x.framework.runtime.appchain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A sealed state history segment (ADR-076 D4): the directory {@code segments/<from>-<to>-<id>} holding the write
 * records of heights {@code from..to} in ZSTD chunks ({@code changes-<n>.zst}), their block rows ({@code blocks-<n>.zst}),
 * with the body archive (D11) their messages ({@code bodies-<n>.zst}), and {@code manifest.json}, in the codec
 * {@link StateHistoryChunks#CODEC}. {@code <id>} is the first 16 hex digits of
 * the SHA-256 of the manifest's bytes, so different content never gets the same name. A segment is immutable once its
 * directory has its final name (H5).
 *
 * <p>The manifest records the codec, the chain identity, the range, the state roots before and after it, the gaps of
 * the archive known at seal time, each height's write-record digest and row count, and for each chunk its name, first
 * and last height, record count, uncompressed size and SHA-256 (its identity, checked on decode) and compressed size
 * and SHA-256 (the stored object, checked by uploads, retention and {@code verify}). Its roots and digests are hints
 * for comparison, never trust roots (ADR-076 §3).</p>
 */
final class StateHistorySegment {
    static final String FORMAT = "yano-x/state-history-segment";
    static final int VERSION = 1;
    static final String MANIFEST = "manifest.json";
    /** The file prefix of write-record chunks. */
    static final String CHANGES = "changes";
    /** The file prefix of block-row chunks. */
    static final String BLOCKS = "blocks";
    /** The file prefix of body chunks, the optional body part (ADR-076 D11). */
    static final String BODIES = "bodies";
    static final String SEGMENTS = "segments";
    static final String TEMP_PREFIX = ".tmp-";
    private static final Pattern NAME = Pattern.compile("(\\d+)-(\\d+)-([0-9a-f]{16})");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    /** This chain's identity as a manifest records it. */
    record ChainIdentity(String chainId, String genesisId, String stateProfile) {
        ChainIdentity {
            Objects.requireNonNull(chainId, "chainId");
            Objects.requireNonNull(genesisId, "genesisId");
            Objects.requireNonNull(stateProfile, "stateProfile");
        }

        static ChainIdentity of(String chainId, StateCommitmentIdentity identity) {
            return new ChainIdentity(chainId, HEX.formatHex(identity.genesisId()), identity.profile().id());
        }
    }

    /** One height of the segment: its write-record digest (ADR-076 D2) and row count. */
    record HeightDigest(long height, byte[] digest, long rows) {
    }

    /**
     * One chunk file of the segment. The two SHA-256 digests are held as 32 raw bytes: every archive view and store
     * listing keeps an entry per chunk for the archive's life, so hex strings would double what they hold. The hex
     * forms are made on demand, as the manifest and the checks use them.
     *
     * @param first     the first height it holds
     * @param last      the last height it holds
     * @param records   its record count
     * @param rawBytes  its uncompressed size
     * @param rawDigest the SHA-256 of its uncompressed bytes (its identity)
     * @param bytes     its compressed size (the stored object's)
     * @param digest    the SHA-256 of its compressed bytes (the stored object's)
     */
    record FileEntry(String name, long first, long last, long records, long rawBytes, byte[] rawDigest, long bytes,
                     byte[] digest) {
        FileEntry {
            Objects.requireNonNull(name, "name");
            if (rawDigest == null || rawDigest.length != 32 || digest == null || digest.length != 32) {
                throw new IllegalArgumentException("a chunk's SHA-256 digests are 32 bytes");
            }
        }

        /** From the manifest's hex digests; a digest that is not 64 hex digits is refused. */
        FileEntry(String name, long first, long last, long records, long rawBytes, String rawSha256, long bytes,
                  String sha256) {
            this(name, first, last, records, rawBytes, HEX.parseHex(Objects.requireNonNull(rawSha256, "rawSha256")),
                    bytes, HEX.parseHex(Objects.requireNonNull(sha256, "sha256")));
        }

        /** The SHA-256 of its uncompressed bytes, lowercase hex. */
        String rawSha256() {
            return HEX.formatHex(rawDigest);
        }

        /** The SHA-256 of its compressed bytes, lowercase hex. */
        String sha256() {
            return HEX.formatHex(digest);
        }

        @Override
        public byte[] rawDigest() {
            return rawDigest.clone();
        }

        @Override
        public byte[] digest() {
            return digest.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof FileEntry that && name.equals(that.name) && first == that.first
                    && last == that.last && records == that.records && rawBytes == that.rawBytes
                    && bytes == that.bytes && Arrays.equals(rawDigest, that.rawDigest)
                    && Arrays.equals(digest, that.digest);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, first, last, records, rawBytes, bytes) * 31 + Arrays.hashCode(digest);
        }

        @Override
        public String toString() {
            return "FileEntry[" + name + ", " + first + ".." + last + ", " + records + " records, " + rawBytes
                    + " raw bytes " + rawSha256() + ", " + bytes + " bytes " + sha256() + "]";
        }

        static FileEntry of(StateHistoryChunks.Chunk chunk) {
            return new FileEntry(chunk.name(), chunk.firstHeight(), chunk.lastHeight(), chunk.records(),
                    chunk.rawBytes(), chunk.rawSha256(), chunk.bytes(), chunk.sha256());
        }

        /** Whether this is a write-record chunk. */
        boolean changes() {
            return StateHistoryChunks.isFile(CHANGES, name);
        }

        /** Whether this is a body chunk (ADR-076 D11). */
        boolean bodies() {
            return StateHistoryChunks.isFile(BODIES, name);
        }
    }

    /**
     * A segment's manifest.
     *
     * @param prevStateRoot the header root of {@code from - 1}; {@code null} when {@code from} is 1
     * @param stateRoot     the header root of {@code to}
     * @param gaps          the archive's gaps of {@code [history/start, to]} known at seal time, inclusive ranges
     */
    record Manifest(ChainIdentity chain, long from, long to, byte[] prevStateRoot, byte[] stateRoot, long rows,
                    List<long[]> gaps, List<HeightDigest> heights, List<FileEntry> files) {
        Manifest {
            Objects.requireNonNull(chain, "chain");
            Objects.requireNonNull(stateRoot, "stateRoot");
            if (from < 1 || to < from) {
                throw new IllegalArgumentException("segment range [" + from + ", " + to + "]");
            }
            gaps = List.copyOf(gaps);
            heights = List.copyOf(heights);
            files = List.copyOf(files);
        }

        /** The manifest's canonical bytes: the JSON written to {@code manifest.json}. */
        byte[] encode() {
            ObjectNode root = JSON.createObjectNode();
            root.put("format", FORMAT);
            root.put("version", VERSION);
            root.put("codec", StateHistoryChunks.CODEC);
            ObjectNode chainNode = root.putObject("chain");
            chainNode.put("chainId", chain.chainId());
            chainNode.put("genesisId", chain.genesisId());
            chainNode.put("stateProfile", chain.stateProfile());
            root.put("from", from);
            root.put("to", to);
            if (prevStateRoot == null) {
                root.putNull("prevStateRoot");
            } else {
                root.put("prevStateRoot", HEX.formatHex(prevStateRoot));
            }
            root.put("stateRoot", HEX.formatHex(stateRoot));
            root.put("rows", rows);
            ArrayNode gapNodes = root.putArray("gaps");
            for (long[] gap : gaps) {
                gapNodes.addArray().add(gap[0]).add(gap[1]);
            }
            ArrayNode fileNodes = root.putArray("files");
            for (FileEntry file : files) {
                ObjectNode node = fileNodes.addObject();
                node.put("name", file.name());
                node.put("first", file.first());
                node.put("last", file.last());
                node.put("records", file.records());
                node.put("rawBytes", file.rawBytes());
                node.put("rawSha256", file.rawSha256());
                node.put("bytes", file.bytes());
                node.put("sha256", file.sha256());
            }
            ArrayNode heightNodes = root.putArray("heights");
            for (HeightDigest height : heights) {
                ObjectNode node = heightNodes.addObject();
                node.put("height", height.height());
                node.put("digest", HEX.formatHex(height.digest()));
                node.put("rows", height.rows());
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
            if (root == null || !FORMAT.equals(text(root, "format")) || root.path("version").asInt(-1) != VERSION) {
                throw new IllegalArgumentException("not a version " + VERSION + " state history segment manifest");
            }
            if (!StateHistoryChunks.CODEC.equals(root.path("codec").asText(""))) {
                throw new IllegalArgumentException("the segment manifest's codec is not " + StateHistoryChunks.CODEC);
            }
            JsonNode chainNode = root.path("chain");
            ChainIdentity chain = new ChainIdentity(text(chainNode, "chainId"), text(chainNode, "genesisId"),
                    text(chainNode, "stateProfile"));
            JsonNode prev = root.path("prevStateRoot");
            List<long[]> gaps = new ArrayList<>();
            for (JsonNode gap : array(root, "gaps")) {
                gaps.add(new long[]{number(gap.path(0)), number(gap.path(1))});
            }
            List<FileEntry> files = new ArrayList<>();
            for (JsonNode file : array(root, "files")) {
                String name = text(file, "name");
                if (!StateHistoryChunks.isFile(CHANGES, name) && !StateHistoryChunks.isFile(BLOCKS, name)
                        && !StateHistoryChunks.isFile(BODIES, name)) {
                    throw new IllegalArgumentException("manifest names an unexpected file " + name);
                }
                FileEntry entry = new FileEntry(name, number(file.path("first")), number(file.path("last")),
                        number(file.path("records")), number(file.path("rawBytes")), text(file, "rawSha256"),
                        number(file.path("bytes")), text(file, "sha256"));
                StateHistoryChunks.checkListedSizes(name, entry.rawBytes(), entry.bytes());
                files.add(entry);
            }
            List<HeightDigest> heights = new ArrayList<>();
            for (JsonNode height : array(root, "heights")) {
                heights.add(new HeightDigest(number(height.path("height")), hex(height, "digest"),
                        number(height.path("rows"))));
            }
            return new Manifest(chain, number(root.path("from")), number(root.path("to")),
                    prev.isNull() || prev.isMissingNode() ? null : hex(root, "prevStateRoot"),
                    hex(root, "stateRoot"), number(root.path("rows")), gaps, heights, files);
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

        private static byte[] hex(JsonNode node, String field) {
            try {
                return HEX.parseHex(text(node, field));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("manifest field " + field + " is not hex", failure);
            }
        }

        private static Iterable<JsonNode> array(JsonNode node, String field) {
            JsonNode value = node.path(field);
            if (!value.isArray()) {
                throw new IllegalArgumentException("manifest field " + field + " is missing");
            }
            return value;
        }
    }

    /** A segment directory found under {@code segments/}: the range and id its name gives. */
    record Located(Path directory, long from, long to, String id) {
    }

    private StateHistorySegment() {
    }

    /** {@code <from>-<to>-<id>} for a manifest of {@code manifestBytes}. */
    static String directoryName(long from, long to, byte[] manifestBytes) {
        return from + "-" + to + "-" + id(manifestBytes);
    }

    static String id(byte[] manifestBytes) {
        return HEX.formatHex(sha256(manifestBytes)).substring(0, 16);
    }

    /** The segment directories under {@code segmentsDir}, ascending by range; temporary directories excluded. */
    static List<Located> list(Path segmentsDir) throws IOException {
        List<Located> found = new ArrayList<>();
        if (!Files.isDirectory(segmentsDir)) {
            return found;
        }
        try (var entries = Files.list(segmentsDir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                parseName(entry).ifPresent(found::add);
            }
        }
        found.sort((a, b) -> a.from() != b.from() ? Long.compare(a.from(), b.from())
                : a.to() != b.to() ? Long.compare(a.to(), b.to()) : a.id().compareTo(b.id()));
        return found;
    }

    static Optional<Located> parseName(Path directory) {
        Matcher matcher = NAME.matcher(directory.getFileName().toString());
        if (!matcher.matches() || !Files.isDirectory(directory)) {
            return Optional.empty();
        }
        try {
            long from = Long.parseLong(matcher.group(1));
            long to = Long.parseLong(matcher.group(2));
            return from >= 1 && to >= from ? Optional.of(new Located(directory, from, to, matcher.group(3)))
                    : Optional.empty();
        } catch (NumberFormatException overflow) {
            return Optional.empty();
        }
    }

    /**
     * Reads the manifest of {@code located}, checking that it is the one its name was derived from and covers the
     * range the name gives.
     */
    static Manifest readManifest(Located located) throws IOException {
        return readManifest(located.directory().getFileName().toString(),
                Files.readAllBytes(located.directory().resolve(MANIFEST)));
    }

    /** Decodes {@code bytes} as the manifest of the segment named {@code name}, checking the name against it. */
    static Manifest readManifest(String name, byte[] bytes) {
        Matcher matcher = NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(name + " is not a segment name");
        }
        if (!id(bytes).equals(matcher.group(3))) {
            throw new IllegalArgumentException("the manifest of " + name + " does not match its name");
        }
        Manifest manifest = Manifest.decode(bytes);
        if (!(manifest.from() + "-" + manifest.to()).equals(matcher.group(1) + "-" + matcher.group(2))) {
            throw new IllegalArgumentException("the manifest of " + name + " covers [" + manifest.from() + ", "
                    + manifest.to() + "]");
        }
        return manifest;
    }

    /** Whether {@code name} is a segment directory name. */
    static Optional<long[]> parseName(String name) {
        Matcher matcher = NAME.matcher(name);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            long from = Long.parseLong(matcher.group(1));
            long to = Long.parseLong(matcher.group(2));
            return from >= 1 && to >= from ? Optional.of(new long[]{from, to}) : Optional.empty();
        } catch (NumberFormatException overflow) {
            return Optional.empty();
        }
    }

    /** Whether each named file is in {@code directory} at its size, and the manifest is there (D6 presence). */
    static boolean present(Path directory, Map<String, Long> fileSizes) {
        for (Map.Entry<String, Long> file : fileSizes.entrySet()) {
            try {
                if (Files.size(directory.resolve(file.getKey())) != file.getValue()) {
                    return false;
                }
            } catch (NoSuchFileException missing) {
                return false;
            } catch (IOException unreadable) {
                return false;
            }
        }
        return Files.isRegularFile(directory.resolve(MANIFEST));
    }

    /** Whether a segment of these files has a body part (ADR-076 D11). */
    static boolean hasBodies(List<FileEntry> files) {
        return files.stream().anyMatch(FileEntry::bodies);
    }

    /** The manifest's file names with their sizes, in manifest order. */
    static Map<String, Long> fileSizes(Manifest manifest) {
        Map<String, Long> sizes = new java.util.LinkedHashMap<>();
        for (FileEntry file : manifest.files()) {
            sizes.put(file.name(), file.bytes());
        }
        return java.util.Collections.unmodifiableMap(sizes);
    }

    /** {@code null} when every file of {@code manifest} has its manifest size and SHA-256; otherwise what differs. */
    static String verifyFiles(Path directory, Manifest manifest) throws IOException {
        for (FileEntry file : manifest.files()) {
            Path path = directory.resolve(file.name());
            if (!Files.isRegularFile(path)) {
                return file.name() + " is missing";
            }
            if (Files.size(path) != file.bytes()) {
                return file.name() + " has " + Files.size(path) + " bytes, not " + file.bytes();
            }
            if (!sha256Hex(path).equals(file.sha256())) {
                return file.name() + " does not match its SHA-256";
            }
        }
        return null;
    }

    static String sha256Hex(Path file) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(file)) {
            for (int read; (read = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, read);
            }
        }
        return HEX.formatHex(digest.digest());
    }

    /** Forces {@code path}'s content (a file) or entries (a directory) to stable storage. */
    static void fsync(Path path) throws IOException {
        boolean directory = Files.isDirectory(path);
        try (FileChannel channel = FileChannel.open(path,
                directory ? StandardOpenOption.READ : StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** Deletes {@code directory} and everything in it. */
    static void deleteTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            List<Path> paths = walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static byte[] sha256(byte[] bytes) {
        return sha256().digest(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
