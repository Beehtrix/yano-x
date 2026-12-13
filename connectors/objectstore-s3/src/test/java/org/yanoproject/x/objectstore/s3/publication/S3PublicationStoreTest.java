package org.yanoproject.x.objectstore.s3.publication;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore.PutResult;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 design A.3: the {@code s3} publication store against the in-repo S3 fake. */
class S3PublicationStoreTest {
    private static final String KEY = "v1/" + "ab".repeat(32) + "/cs/" + "00".repeat(32) + "-" + "11".repeat(32)
            + ".ysnap";
    private static final String SECRET = "very-secret-key-material";

    @TempDir
    Path dir;

    @Test
    void conditionalPutsAreCreateOnlyAndReadsAreAnonymous() throws Exception {
        try (S3Fake s3 = new S3Fake(); StatePublicationStore store = store(s3, Map.of())) {
            Path source = file("cs", "change set");
            assertThat(store.canWrite()).isTrue();
            assertThat(store.put(KEY, source, new byte[32], 10, new byte[36]).outcome())
                    .isEqualTo(PutResult.Outcome.CREATED);
            assertThat(s3.objects).containsKey("/pub/demo/" + KEY);
            // A repeated put of the same bytes is a conflict that counts as success.
            assertThat(store.put(KEY, source, new byte[32], 10, new byte[36]).outcome())
                    .isEqualTo(PutResult.Outcome.ALREADY_PRESENT);
            assertThat(s3.conditionalPuts.get()).isEqualTo(2);
            Path other = file("other", "other byte");
            assertThatThrownBy(() -> store.put(KEY, other, new byte[32], 10, new byte[36]))
                    .isInstanceOf(IOException.class).hasMessageContaining("different bytes");
            assertThat(new String(s3.objects.get("/pub/demo/" + KEY))).isEqualTo("change set");

            try (InputStream in = store.open(KEY, Optional.empty(), 100).orElseThrow()) {
                assertThat(new String(in.readAllBytes())).isEqualTo("change set");
            }
            try (InputStream in = store.open(KEY, Optional.empty(), 5).orElseThrow()) {
                assertThatThrownBy(in::readAllBytes).hasMessageContaining("exceeds");
            }
            assertThat(store.open(KEY.replace("-11", "-22"), Optional.empty(), 100)).isEmpty();
        }
    }

    @Test
    void anOutageIsAnIoFailureThatNamesNoCredential() throws Exception {
        try (S3Fake s3 = new S3Fake(); StatePublicationStore store = store(s3, Map.of())) {
            s3.down.set(true);
            Path source = file("cs", "change set");
            assertThatThrownBy(() -> store.put(KEY, source, new byte[32], 10, new byte[36]))
                    .isInstanceOf(IOException.class).hasMessageNotContaining(SECRET);
            assertThatThrownBy(() -> store.open(KEY, Optional.empty(), 100))
                    .isInstanceOf(IOException.class).hasMessageNotContaining(SECRET);
        }
    }

    @Test
    void settingsAreRefusedWithTheExactPropertyName() throws Exception {
        S3PublicationStoreFactory factory = new S3PublicationStoreFactory();
        assertThat(factory.type()).isEqualTo("s3");
        assertThatThrownBy(() -> factory.create(target(Map.of())))
                .hasMessageContaining("yano.app-chain.state-publication-stores.s3.targets.a.read-base-url");
        assertThatThrownBy(() -> factory.create(target(Map.of("read-base-url", "http://bucket.example.com/x"))))
                .hasMessageContaining("allow-insecure-http=true");
        Map<String, String> missingKey = new HashMap<>(Map.of("endpoint", "http://127.0.0.1:1", "bucket", "b",
                "access-key-file", dir.resolve("absent").toString(), "secret-key-file", "x"));
        assertThatThrownBy(() -> factory.create(target(missingKey)))
                .hasMessageContaining("access-key-file").hasMessageNotContaining(dir.toString());
        // G10: credentials never travel over plain HTTP off loopback, whatever allow-insecure-http says.
        Path access = dir.resolve("a-key");
        Path secret = dir.resolve("s-key");
        Files.writeString(access, "AKIDEXAMPLE");
        Files.writeString(secret, SECRET);
        assertThatThrownBy(() -> factory.create(target(Map.of("endpoint", "http://minio.example.com:9000",
                "bucket", "b", "access-key-file", access.toString(), "secret-key-file", secret.toString(),
                "allow-insecure-http", "true"))))
                .hasMessageContaining("endpoint receives credentials: use https").hasMessageNotContaining(SECRET);
        try (StatePublicationStore readOnly = factory.create(target(Map.of("read-base-url",
                "http://127.0.0.1:1/pub")))) {
            assertThat(readOnly.canWrite()).isFalse();
        }
    }

    private StatePublicationStore store(S3Fake s3, Map<String, String> extra) throws IOException {
        Path access = dir.resolve("access");
        Path secret = dir.resolve("secret");
        Files.writeString(access, "AKIDEXAMPLE\n");
        Files.writeString(secret, SECRET + "\n");
        Map<String, String> settings = new HashMap<>(Map.of(
                "endpoint", s3.endpoint(),
                "bucket", "pub",
                "prefix", "demo",
                "access-key-file", access.toString(),
                "secret-key-file", secret.toString(),
                "read-base-url", s3.endpoint() + "/pub/demo"));
        settings.putAll(extra);
        return new S3PublicationStoreFactory().create(target(settings));
    }

    private static StoreTarget target(Map<String, String> settings) {
        return new StoreTarget("c", "s3", "a", "s3/a", false, settings);
    }

    private Path file(String name, String content) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, content);
        return file;
    }
}
