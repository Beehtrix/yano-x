package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.jar.JarFile;

/**
 * ADR-068 D7 build check: the Yano X version and the SHA-256 digest of the jar this code runs from. The offline
 * cutover tool runs from the node's own integrated {@code yano.jar}, so a report, a plan, a marker and the node that
 * starts on that marker all name the same file. Code that does not run from a jar (a build tree, a test) is the
 * {@code development} build with no digest.
 */
record BuildIdentity(String version, String digest) {
    static final String DEVELOPMENT = "development";

    BuildIdentity {
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(digest, "digest");
        if (version.isBlank() || version.length() > 128 || !digest.matches("([0-9a-f]{64})?")) {
            throw new IllegalArgumentException("Invalid build identity");
        }
    }

    private static volatile BuildIdentity current;

    /** The identity of the build this class was loaded from (computed once). */
    static BuildIdentity current() {
        BuildIdentity known = current;
        if (known == null) {
            known = of(codeSource());
            current = known;
        }
        return known;
    }

    /** The identity of the jar at {@code location}, or the development build when it is not a jar file. */
    static BuildIdentity of(Path location) {
        if (location == null || !Files.isRegularFile(location)) {
            return new BuildIdentity(DEVELOPMENT, "");
        }
        String version;
        try (JarFile jar = new JarFile(location.toFile())) {
            var manifest = jar.getManifest();
            String attribute = manifest == null ? null : manifest.getMainAttributes().getValue("Yano-X-Version");
            if (attribute == null && manifest != null) {
                attribute = manifest.getMainAttributes().getValue("Implementation-Version");
            }
            version = attribute == null || attribute.isBlank() ? "unversioned" : attribute.trim();
        } catch (IOException notAJar) {
            return new BuildIdentity(DEVELOPMENT, "");
        }
        return new BuildIdentity(version, sha256(location));
    }

    private static Path codeSource() {
        CodeSource source = BuildIdentity.class.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return null;
        }
        try {
            return Path.of(source.getLocation().toURI());
        } catch (URISyntaxException | IllegalArgumentException | java.nio.file.FileSystemNotFoundException other) {
            return null;
        }
    }

    private static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
            return HexUtil.encodeHexString(digest.digest());
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot digest the build " + file, failure);
        }
    }

    ObjectNode toJson(ObjectMapper json) {
        ObjectNode node = json.createObjectNode();
        node.put("version", version);
        node.put("digest", digest);
        return node;
    }

    static BuildIdentity fromJson(JsonNode node) {
        if (node == null || !node.isObject() || !node.path("version").isTextual() || !node.path("digest").isTextual()) {
            throw new IllegalArgumentException("Invalid build identity");
        }
        return new BuildIdentity(node.path("version").asText(), node.path("digest").asText());
    }

    @Override
    public String toString() {
        return digest.isEmpty() ? version : version + " (sha256 " + digest + ")";
    }
}
