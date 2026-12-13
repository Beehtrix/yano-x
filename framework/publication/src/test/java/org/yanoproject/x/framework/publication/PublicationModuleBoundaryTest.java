package org.yanoproject.x.framework.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The module is an inventoried pure library: no bundle, and no node runtime on its classpath. */
class PublicationModuleBoundaryTest {

    @Test
    void isInventoriedAsALibrary() throws Exception {
        Path inventory = repositoryRoot().resolve("config/artifacts-v1.json");
        JsonNode entry = null;
        for (JsonNode artifact : new ObjectMapper().readTree(inventory.toFile()).get("artifacts")) {
            if (":framework:publication".equals(artifact.get("modulePath").asText())) {
                entry = artifact;
            }
        }
        assertThat(entry).isNotNull();
        assertThat(entry.get("directory").asText()).isEqualTo("framework/publication");
        assertThat(entry.get("artifactId").asText()).isEqualTo("yano-x-appchain-publication");
        assertThat(entry.get("publicationType").asText()).isEqualTo("library");
        assertThat(entry.get("pluginBundleId").isNull()).isTrue();
        assertThat(entry.get("bundleArtifactId").isNull()).isTrue();
    }

    @Test
    void needsNoNodeRuntime() {
        for (String runtimeClass : new String[]{
                "org.yanoproject.x.framework.runtime.appchain.AppLedgerStore",
                "org.yanoproject.x.framework.cardano.AppChainSubsystem",
                "org.rocksdb.RocksDB",
                "io.quarkus.runtime.Quarkus"}) {
            assertThat(isOnClasspath(runtimeClass)).as(runtimeClass).isFalse();
        }
    }

    private static boolean isOnClasspath(String name) {
        try {
            Class.forName(name, false, PublicationModuleBoundaryTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static Path repositoryRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("config/artifacts-v1.json"))) {
            dir = dir.getParent();
        }
        assertThat(dir).as("repository root").isNotNull();
        return dir;
    }
}
