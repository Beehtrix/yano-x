package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Signed snapshot manifest (ADR app-layer/008.1 I1.7): binds a RocksDB
 * checkpoint to a specific certified tip — chain id, genesis/profile identity,
 * height, tip block hash, state root, membership epochs, last confirmed anchor (the newest confirmation of the
 * checkpoint's anchor confirmation journal still on L1's canonical chain, {@link AnchorConfirmations}),
 * and a sha256 of every file — signed by the snapshotting member's key. Restore verification runs
 * BEFORE the DB is opened (RocksDB mutates files on open); the opened ledger is
 * then bound to the manifest, and only after that binding succeeds does a marker
 * file record success so normal restarts skip re-verification.
 */
final class SnapshotManifest {

    static final String MANIFEST_FILE = "snapshot-manifest.json";
    static final String SIG_FILE = "snapshot-manifest.sig";
    /** Written only after the opened ledger is bound to the manifest. */
    static final String VERIFIED_MARKER = ".manifest-verified-v2";
    /**
     * Marker of earlier builds, written before binding: it may sit on a healthy
     * restored ledger or on a restore those builds refused. It never skips
     * verification; see {@link PreOpen#legacyMarker()}. Excluded from the file hashes.
     */
    static final String LEGACY_VERIFIED_MARKER = ".manifest-verified";
    /**
     * Written once a fresh restore's manifest verifies, before the store is opened; removed with the verified
     * marker. A start that finds it without the verified marker meets a restore that was interrupted after
     * opening: the files no longer match the manifest, and the operator re-copies the snapshot and its sidecar.
     * Excluded from the file hashes.
     */
    static final String RESTORE_IN_PROGRESS = ".restore-in-progress";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SnapshotManifest() {
    }

    /**
     * Write the manifest + detached signature into a freshly created snapshot dir.
     *
     * @param anchorConfirmations the checkpoint's anchor confirmation journal ({@link AnchorConfirmations#META_KEY}),
     *                            or null when it has none
     */
    static void write(Path snapshotDir, String chainId, long height, byte[] tipBlockHash,
                      byte[] stateRoot, byte[] memberEpochsBytes, byte[] anchorConfirmations,
                      List<String> columnFamilies,
                      StateCommitmentIdentity stateIdentity, SignerProvider signer) {
        try {
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("version", 2);
            // Ledger format (ADR-010 FX-M2): the CF set this checkpoint carries,
            // as listed from the checkpoint itself. A build that lists fewer CFs
            // cannot open this snapshot (RocksDB refuses unlisted families) —
            // this field turns that into an operator-readable diagnostic
            // instead of a bare RocksDB error.
            // 4 (ADR-059 addition 15): adds app_outcomes, the outcome records and their lookup index.
            // 5 (ADR-071 D5): adds app_envelope_dedupe_v1, the E2 dedupe set a restored node checks replays against.
            // 6 (ADR-076 D3): adds app_state_changes, the queue of write records for the state history archive.
            manifest.put("ledgerFormat", 6);
            manifest.put("columnFamilies", List.copyOf(columnFamilies));
            manifest.put("chainId", chainId);
            manifest.put("height", height);
            manifest.put("blockHash", tipBlockHash != null ? HexUtil.encodeHexString(tipBlockHash) : "");
            manifest.put("stateRoot", stateRoot != null ? HexUtil.encodeHexString(stateRoot) : "");
            manifest.put("stateCommitmentIdentitySchema", stateIdentity.schemaVersion());
            manifest.put("stateCommitmentProfile", stateIdentity.profile().id());
            manifest.put("stateCommitmentFormatFingerprint",
                    HexUtil.encodeHexString(stateIdentity.profile().formatFingerprint()));
            manifest.put("stateCommitmentGenesisId",
                    HexUtil.encodeHexString(stateIdentity.genesisId()));
            manifest.put("memberEpochsHash", HexUtil.encodeHexString(
                    Blake2bUtil.blake2bHash256(memberEpochsBytes != null ? memberEpochsBytes : new byte[0])));
            AnchorConfirmations.newestConfirmed(anchorConfirmations).ifPresent(anchor -> {
                manifest.put("lastAnchorTx", anchor.txHash());
                manifest.put("lastAnchorToHeight", anchor.toHeight());
            });
            manifest.put("files", hashFiles(snapshotDir));
            manifest.put("createdAtMillis", System.currentTimeMillis());
            manifest.put("signerKey", signer.publicKeyHex());

            byte[] manifestBytes = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
            Files.write(snapshotDir.resolve(MANIFEST_FILE), manifestBytes);
            Files.writeString(snapshotDir.resolve(SIG_FILE),
                    HexUtil.encodeHexString(signer.sign(manifestBytes)));
        } catch (IOException e) {
            throw new RuntimeException("Failed to write snapshot manifest in " + snapshotDir, e);
        }
    }

    /**
     * Result of pre-open verification.
     *
     * @param manifest     the signature-verified manifest the opened ledger is then checked against
     * @param legacyMarker true when the ledger carries only an earlier build's marker: the
     *                     file hashes were not checked (an opened ledger's files have changed),
     *                     and the caller decides from the opened tip whether to bind
     */
    record PreOpen(JsonNode manifest, boolean legacyMarker) {
    }

    /**
     * Pre-open restore verification: manifest signature (by a trusted member
     * key), the signed chain id against the configured one, and every file
     * hash. No manifest, or an existing verified marker, means nothing to do.
     * When only an earlier build's marker is present the file hashes are
     * skipped. This does not write the marker: the caller writes it with
     * {@link #markVerified} once the opened ledger passes its checks.
     *
     * @return the verified manifest when verification JUST ran, or null when skipped
     * @throws IllegalStateException on any verification failure
     */
    static PreOpen verifyPreOpen(Path ledgerDir, Set<String> trustedKeysHex, String expectedChainId,
                                 Logger log) {
        return verifyPreOpen(ledgerDir, trustedKeysHex, expectedChainId, log, true);
    }

    /**
     * As {@link #verifyPreOpen(Path, Set, String, Logger)}; with {@code recordStart} false (the offline check of a
     * copied snapshot) nothing is written into the directory.
     */
    static PreOpen verifyPreOpen(Path ledgerDir, Set<String> trustedKeysHex, String expectedChainId,
                                 Logger log, boolean recordStart) {
        Path manifestPath = ledgerDir.resolve(MANIFEST_FILE);
        if (!Files.exists(manifestPath) || Files.exists(ledgerDir.resolve(VERIFIED_MARKER))) {
            return null;
        }
        boolean legacyMarker = Files.exists(ledgerDir.resolve(LEGACY_VERIFIED_MARKER));
        if (Files.exists(ledgerDir.resolve(RESTORE_IN_PROGRESS))) {
            throw new IllegalStateException("A restore of the snapshot in " + ledgerDir + " was interrupted after "
                    + "the store was opened (ADR-068 §8 first start); its files no longer match the manifest. Move "
                    + "this half-restored directory to an archive path, copy the snapshot into place again (keep "
                    + "the resync sidecar beside it) and start again");
        }
        try {
            byte[] manifestBytes = Files.readAllBytes(manifestPath);
            JsonNode manifest = MAPPER.readTree(manifestBytes);
            int version = manifest.path("version").asInt(-1);
            if (version < 1 || version > 2) {
                throw new IllegalStateException(
                        "Unsupported snapshot manifest version: " + version);
            }

            String signerKey = manifest.path("signerKey").asText("").toLowerCase(Locale.ROOT);
            if (!trustedKeysHex.contains(signerKey)) {
                throw new IllegalStateException("Snapshot manifest signer " + signerKey
                        + " is not a trusted member key");
            }
            String sigHex = Files.readString(ledgerDir.resolve(SIG_FILE)).trim();
            if (!AppMessageSigner.verify(HexUtil.decodeHexString(sigHex), manifestBytes,
                    HexUtil.decodeHexString(signerKey))) {
                throw new IllegalStateException("Snapshot manifest signature verification FAILED");
            }
            String chainId = manifest.path("chainId").asText("");
            if (!chainId.equals(expectedChainId)) {
                throw new IllegalStateException("Snapshot manifest chain id '" + chainId
                        + "' does not match the configured chain '" + expectedChainId + "'");
            }

            if (legacyMarker) {
                log.info("Snapshot manifest signature VERIFIED (signer {}, height {}); file hashes skipped "
                                + "because the ledger carries an earlier build's verification marker",
                        signerKey, manifest.path("height").asLong());
                return new PreOpen(manifest, true);
            }
            Map<String, String> expected = new TreeMap<>();
            manifest.path("files").fields().forEachRemaining(
                    field -> expected.put(field.getKey(), field.getValue().asText()));
            Map<String, String> actual = hashFiles(ledgerDir);
            if (!expected.equals(actual)) {
                throw new IllegalStateException("Snapshot file hashes do not match the manifest "
                        + "(expected " + expected.size() + " files, found " + actual.size()
                        + ") — corrupt or tampered snapshot");
            }

            log.info("Snapshot manifest VERIFIED: {} files, signer {}, height {}",
                    actual.size(), signerKey, manifest.path("height").asLong());
            if (recordStart) {
                Files.writeString(ledgerDir.resolve(RESTORE_IN_PROGRESS),
                        "restore started " + System.currentTimeMillis());
            }
            return new PreOpen(manifest, false);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Snapshot manifest verification failed in " + ledgerDir, e);
        }
    }

    /**
     * Post-open binding (only right after a verified restore): the opened
     * ledger's tip must be exactly the snapshot the manifest attests.
     *
     * @param tipBlockChainId chain id recorded in the stored tip block, or null for an empty ledger
     * @param anchorConfirmations the ledger's anchor confirmation journal, or null when it has none
     */
    static void verifyPostOpen(JsonNode manifest, long tipHeight, byte[] tipBlockHash,
                               String tipBlockChainId, byte[] stateRoot, byte[] memberEpochsBytes,
                               byte[] anchorConfirmations, StateCommitmentIdentity stateIdentity) {
        long height = requireLong(manifest, "height");
        if (tipHeight != height) {
            throw new IllegalStateException("Restored ledger tip " + tipHeight
                    + " != manifest height " + height);
        }
        verifyStateIdentity(manifest, stateIdentity);
        String epochsHash = HexUtil.encodeHexString(
                Blake2bUtil.blake2bHash256(memberEpochsBytes != null ? memberEpochsBytes : new byte[0]));
        if (!epochsHash.equals(manifest.path("memberEpochsHash").asText(""))) {
            throw new IllegalStateException("Restored membership epochs do not match the manifest");
        }
        verifyLastAnchor(manifest, AnchorConfirmations.newestConfirmed(anchorConfirmations).orElse(null));
        // Empty values encode an absent hash or root, as the writer does for an empty ledger
        String blockHashHex = tipBlockHash != null ? HexUtil.encodeHexString(tipBlockHash) : "";
        if (!blockHashHex.equals(manifest.path("blockHash").asText(""))) {
            throw new IllegalStateException("Restored tip block hash does not match the manifest");
        }
        String stateRootHex = stateRoot != null ? HexUtil.encodeHexString(stateRoot) : "";
        if (!stateRootHex.equals(manifest.path("stateRoot").asText(""))) {
            throw new IllegalStateException("Restored state root does not match the manifest");
        }
        if (height == 0) {
            return; // empty-ledger snapshot: no tip block to bind
        }
        if (!manifest.path("chainId").asText("").equals(tipBlockChainId)) {
            throw new IllegalStateException("Restored tip block chain id '" + tipBlockChainId
                    + "' does not match the manifest");
        }
    }

    /** The signed snapshot height. */
    static long height(JsonNode manifest) {
        return requireLong(manifest, "height");
    }

    /** A signed numeric field, refused unless it is an integer that fits a long exactly. */
    private static long requireLong(JsonNode manifest, String field) {
        JsonNode value = manifest.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalStateException("Snapshot manifest field '" + field + "' is not a valid height");
        }
        return value.longValue();
    }

    /** The anchor pair is present exactly when {@link #write} would have written it. */
    private static void verifyLastAnchor(JsonNode manifest, AnchorConfirmations.Confirmation anchor) {
        boolean matches = anchor != null
                ? manifest.path("lastAnchorTx").isTextual()
                        && anchor.txHash().equals(manifest.path("lastAnchorTx").textValue())
                        && requireLong(manifest, "lastAnchorToHeight") == anchor.toHeight()
                : !manifest.has("lastAnchorTx") && !manifest.has("lastAnchorToHeight");
        if (!matches) {
            throw new IllegalStateException("Restored last anchor does not match the manifest");
        }
    }

    /**
     * Record a completed restore verification so later starts skip it. Until then a restore is not complete: a start
     * that stopped before this marker finds {@link #RESTORE_IN_PROGRESS} and refuses until the snapshot is copied in
     * again. The marker and its directory are forced to disk before the in-progress file is removed.
     */
    static void markVerified(Path ledgerDir) {
        try {
            Path marker = ledgerDir.resolve(VERIFIED_MARKER);
            try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(marker,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(
                        ("verified " + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) {
                    out.write(bytes);
                }
                out.force(true);
            }
            forceDirectory(ledgerDir);
            Files.deleteIfExists(ledgerDir.resolve(RESTORE_IN_PROGRESS));
            forceDirectory(ledgerDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to record snapshot verification in " + ledgerDir, e);
        }
    }

    /** Force a directory's entries to disk; a platform that cannot open a directory as a channel skips it. */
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

    private static void verifyStateIdentity(
            JsonNode manifest,
            StateCommitmentIdentity stateIdentity
    ) {
        if (manifest.path("stateCommitmentIdentitySchema").asInt(-1)
                != stateIdentity.schemaVersion()
                || !manifest.path("stateCommitmentProfile").asText("")
                .equals(stateIdentity.profile().id())
                || !manifest.path("stateCommitmentFormatFingerprint").asText("")
                .equals(HexUtil.encodeHexString(stateIdentity.profile().formatFingerprint()))
                || !manifest.path("stateCommitmentGenesisId").asText("")
                .equals(HexUtil.encodeHexString(stateIdentity.genesisId()))) {
            throw new IllegalStateException(
                    "Restored snapshot state commitment identity does not match local genesis");
        }
    }

    /** sha256 per file (sorted relative paths), excluding the manifest trio. */
    private static Map<String, String> hashFiles(Path dir) {
        Map<String, String> hashes = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile).forEach(file -> {
                String relative = dir.relativize(file).toString();
                if (MANIFEST_FILE.equals(relative) || SIG_FILE.equals(relative)
                        || VERIFIED_MARKER.equals(relative) || LEGACY_VERIFIED_MARKER.equals(relative)
                        || RESTORE_IN_PROGRESS.equals(relative)) {
                    return;
                }
                hashes.put(relative, sha256Hex(file));
            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to hash snapshot files in " + dir, e);
        }
        return hashes;
    }

    private static String sha256Hex(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexUtil.encodeHexString(digest.digest(Files.readAllBytes(file)));
        } catch (Exception e) {
            throw new RuntimeException("Failed to hash " + file, e);
        }
    }
}
