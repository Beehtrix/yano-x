package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * ADR-068 D7 cutover marker, version 1: a JSON file beside an app-chain store directory, outside the snapshot
 * manifest's file set. It names the target tip {@code T} the store was cut over at; this build refuses to start an
 * existing store without one.
 *
 * <ul>
 *   <li>{@code genesis}: written by this build when it creates a store ({@code T = 0}).</li>
 *   <li>{@code cutover}: written by the offline cutover tool from a plan over every member's report. It records the
 *       member, the planned build, the floor inputs and membership at {@code T + 1}, the legacy height if any and
 *       the pruning hold while a member is below {@code T}.</li>
 *   <li>{@code join}: written by the tool from a donor's marker, for an empty store that joins a chain cut over at
 *       {@code T} or a restored snapshot. It carries the donor's legacy height, if any.</li>
 * </ul>
 *
 * <p>The node binds a {@code cutover} or {@code join} marker to its own configuration at start. The floor inputs
 * must be its own; at or above {@code T} the block at {@code T} must carry the target hash. The bindings that
 * describe the cutover itself (the member key, the membership after {@code T} and, for a cutover member, the build)
 * hold only while the tip is at or below {@code T}, so key rotation and membership changes after it work as
 * usual.</p>
 */
final class CutoverMarker {
    static final String FORMAT = "yano-x.app-chain.cutover-marker";
    static final int VERSION = 1;
    static final String SUFFIX = ".cutover.json";
    static final String ORIGIN_GENESIS = "genesis";
    static final String ORIGIN_CUTOVER = "cutover";
    static final String ORIGIN_JOIN = "join";
    /** A marker is small; anything larger is not one. */
    private static final int MAX_MARKER_BYTES = 64 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    final String chainId;
    final String origin;
    /** Lower-case member key the marker was written for; empty for a genesis marker. */
    final String member;
    final long targetHeight;
    final byte[] targetHash;
    /** {@code T + 1} when the old build left one prepared value there, else 0. */
    final long legacyHeight;
    final byte[] legacyBlockHash;
    /** {@code P + R(n) + 64} for the legacy height, else 0. */
    final long legacyReproposeMaxBytes;
    /** The lowest laggard tip while body pruning is held, else -1. */
    final long pruningFloor;
    /** Membership in effect at {@code T + 1} that the plan used; empty for a genesis marker. */
    final Set<String> membersAfterTarget;
    final int thresholdAfterTarget;
    /** Floor inputs the plan used; 0 for a genesis marker. */
    final long blockMaxBytes;
    final int maxMessageBytes;
    /** The build that planned the cutover; null for a genesis marker. */
    final BuildIdentity build;
    final String planDigest;

    CutoverMarker(String chainId, String origin, String member, long targetHeight, byte[] targetHash,
                  long legacyHeight, byte[] legacyBlockHash, long legacyReproposeMaxBytes, long pruningFloor,
                  Set<String> membersAfterTarget, int thresholdAfterTarget, long blockMaxBytes,
                  int maxMessageBytes, BuildIdentity build, String planDigest) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.origin = Objects.requireNonNull(origin, "origin");
        this.member = member == null ? "" : member.toLowerCase(Locale.ROOT);
        this.targetHeight = targetHeight;
        this.targetHash = targetHash == null ? new byte[0] : targetHash.clone();
        this.legacyHeight = legacyHeight;
        this.legacyBlockHash = legacyBlockHash == null ? new byte[0] : legacyBlockHash.clone();
        this.legacyReproposeMaxBytes = legacyReproposeMaxBytes;
        this.pruningFloor = pruningFloor;
        this.membersAfterTarget = membersAfterTarget == null ? Set.of() : Set.copyOf(new TreeSet<>(membersAfterTarget));
        this.thresholdAfterTarget = thresholdAfterTarget;
        this.blockMaxBytes = blockMaxBytes;
        this.maxMessageBytes = maxMessageBytes;
        this.build = build;
        this.planDigest = planDigest == null ? "" : planDigest;
        validate();
    }

    static CutoverMarker genesis(String chainId) {
        return new CutoverMarker(chainId, ORIGIN_GENESIS, "", 0, new byte[0], 0, new byte[0], 0, -1,
                Set.of(), 0, 0, 0, null, "");
    }

    /** The marker path beside {@code storeDir}: {@code <parent>/<store-dir-name>.cutover.json}. */
    static Path pathFor(Path storeDir) {
        Path name = storeDir.toAbsolutePath().normalize().getFileName();
        if (name == null) {
            throw new IllegalArgumentException("A store directory has a name: " + storeDir);
        }
        return storeDir.toAbsolutePath().normalize().resolveSibling(name + SUFFIX);
    }

    boolean pruningHeld() {
        return pruningFloor >= 0;
    }

    CutoverMarker withoutPruningHold() {
        return new CutoverMarker(chainId, origin, member, targetHeight, targetHash, legacyHeight, legacyBlockHash,
                legacyReproposeMaxBytes, -1, membersAfterTarget, thresholdAfterTarget, blockMaxBytes,
                maxMessageBytes, build, planDigest);
    }

    private void validate() {
        boolean known = ORIGIN_GENESIS.equals(origin) || ORIGIN_CUTOVER.equals(origin) || ORIGIN_JOIN.equals(origin);
        if (!known || chainId.isBlank() || targetHeight < 0 || pruningFloor < -1
                || pruningFloor > targetHeight || legacyHeight < 0 || legacyReproposeMaxBytes < 0) {
            throw invalid("fields out of range");
        }
        if (ORIGIN_GENESIS.equals(origin)) {
            if (targetHeight != 0 || targetHash.length != 0 || legacyHeight != 0 || pruningFloor != -1
                    || !member.isEmpty() || build != null) {
                throw invalid("a genesis marker names no target, member or build");
            }
            return;
        }
        if (!member.matches("[0-9a-f]{64}") || build == null || blockMaxBytes <= 0 || maxMessageBytes <= 0
                || membersAfterTarget.isEmpty() || thresholdAfterTarget < 1
                || thresholdAfterTarget > membersAfterTarget.size()
                || membersAfterTarget.stream().anyMatch(key -> !key.matches("[0-9a-f]{64}"))) {
            throw invalid("a cutover or join marker names its member, build, floor inputs and membership");
        }
        if (targetHeight > 0 ? targetHash.length != 32 : targetHash.length != 0) {
            throw invalid("the target hash is 32 bytes above genesis");
        }
        boolean legacy = legacyHeight > 0;
        if (legacy && (legacyHeight != targetHeight + 1 || legacyBlockHash.length != 32
                || legacyReproposeMaxBytes <= 0)
                || !legacy && (legacyBlockHash.length != 0 || legacyReproposeMaxBytes != 0)) {
            throw invalid("a legacy height is T + 1 with its block hash and bound");
        }
    }

    // ------------------------------------------------------------------ JSON

    byte[] toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("chainId", chainId);
        root.put("origin", origin);
        root.put("member", member);
        root.put("targetHeight", targetHeight);
        root.put("targetHash", HexUtil.encodeHexString(targetHash));
        root.put("legacyHeight", legacyHeight);
        root.put("legacyBlockHash", HexUtil.encodeHexString(legacyBlockHash));
        root.put("legacyReproposeMaxBytes", legacyReproposeMaxBytes);
        root.put("pruningFloor", pruningFloor);
        ArrayNode members = root.putArray("membersAfterTarget");
        new TreeSet<>(membersAfterTarget).forEach(members::add);
        root.put("thresholdAfterTarget", thresholdAfterTarget);
        root.put("blockMaxBytes", blockMaxBytes);
        root.put("maxMessageBytes", maxMessageBytes);
        if (build != null) {
            root.set("build", build.toJson(JSON));
        } else {
            root.putNull("build");
        }
        root.put("planDigest", planDigest);
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static CutoverMarker fromJson(byte[] bytes) {
        if (bytes.length > MAX_MARKER_BYTES) {
            throw invalid("larger than " + MAX_MARKER_BYTES + " bytes");
        }
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException malformed) {
            throw invalid("not JSON");
        }
        if (root == null || !root.isObject() || !FORMAT.equals(text(root, "format"))) {
            throw invalid("not a cutover marker");
        }
        if (!root.path("version").isIntegralNumber() || root.path("version").asInt() != VERSION) {
            throw invalid("unsupported version " + root.path("version"));
        }
        List<String> members = new ArrayList<>();
        JsonNode array = root.path("membersAfterTarget");
        if (!array.isArray()) {
            throw invalid("membersAfterTarget");
        }
        array.forEach(node -> members.add(node.asText()));
        if (new TreeSet<>(members).size() != members.size()) {
            throw invalid("duplicate member");
        }
        JsonNode build = root.path("build");
        try {
            return new CutoverMarker(text(root, "chainId"), text(root, "origin"), text(root, "member"),
                    number(root, "targetHeight"), hex(root, "targetHash"), number(root, "legacyHeight"),
                    hex(root, "legacyBlockHash"), number(root, "legacyReproposeMaxBytes"),
                    number(root, "pruningFloor"), new TreeSet<>(members),
                    Math.toIntExact(number(root, "thresholdAfterTarget")), number(root, "blockMaxBytes"),
                    Math.toIntExact(number(root, "maxMessageBytes")),
                    build.isNull() ? null : BuildIdentity.fromJson(build), text(root, "planDigest"));
        } catch (ArithmeticException | IllegalArgumentException invalidField) {
            throw invalid(invalidField.getMessage());
        }
    }

    /** The marker beside {@code storeDir}, or null when there is none. */
    static CutoverMarker read(Path storeDir) {
        Path path = pathFor(storeDir);
        if (!Files.exists(path)) {
            return null;
        }
        try {
            if (Files.size(path) > MAX_MARKER_BYTES) {
                throw invalid("larger than " + MAX_MARKER_BYTES + " bytes");
            }
            return fromJson(Files.readAllBytes(path));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read the cutover marker " + path, failure);
        }
    }

    /** Write atomically beside {@code storeDir} (a temporary file, then a rename). */
    void write(Path storeDir) {
        Path path = pathFor(storeDir);
        try {
            Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
            try {
                try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(temporary,
                        java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                    java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(toJson());
                    while (bytes.hasRemaining()) {
                        out.write(bytes);
                    }
                    out.force(true);
                }
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            forceDirectory(path.getParent());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot write the cutover marker " + path, failure);
        }
    }

    /** Force the marker beside {@code storeDir} and its directory to disk again (a retried write that found it). */
    void forceExisting(Path storeDir) {
        Path path = pathFor(storeDir);
        try {
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(path,
                    java.nio.file.StandardOpenOption.READ)) {
                channel.force(true);
            }
            forceDirectory(path.getParent());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot write the cutover marker " + path, failure);
        }
    }

    /**
     * Make the rename durable: force the directory entry. A platform that cannot open a directory as a channel
     * skips it; a failure to force an opened directory is a failure to write the marker.
     */
    private static void forceDirectory(Path directory) throws IOException {
        java.nio.channels.FileChannel channel;
        try {
            channel = java.nio.channels.FileChannel.open(directory, java.nio.file.StandardOpenOption.READ);
        } catch (IOException | UnsupportedOperationException cannotOpen) {
            return;
        }
        try (channel) {
            channel.force(true);
        }
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.path(field);
        if (!node.isTextual()) {
            throw invalid(field);
        }
        return node.asText();
    }

    private static long number(JsonNode root, String field) {
        JsonNode node = root.path(field);
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid(field);
        }
        return node.asLong();
    }

    private static byte[] hex(JsonNode root, String field) {
        String value = text(root, field);
        if (!value.matches("([0-9a-f]{2})*")) {
            throw invalid(field);
        }
        return HexUtil.decodeHexString(value);
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid cutover marker: " + reason);
    }

    @Override
    public String toString() {
        return new String(toJson(), StandardCharsets.UTF_8);
    }
}
