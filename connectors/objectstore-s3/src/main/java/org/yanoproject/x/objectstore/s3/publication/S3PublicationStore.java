package org.yanoproject.x.objectstore.s3.publication;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.ProxyConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * One {@code s3} target. Never logs or echoes an endpoint credential. A target with write credentials also lists its
 * objects ({@code ListObjectsV2}, every page) and reads them back with a signed {@code GetObject} (ADR-076 D7).
 */
final class S3PublicationStore implements StatePublicationStore {
    /** A stalled socket read fails after this long; whole calls are bounded per object ({@link #timeoutFor}). */
    private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(60);

    private final S3Client client;
    private final String bucket;
    private final String prefix;
    private final URI readBase;
    private final HttpClient http;

    private S3PublicationStore(S3Client client, String bucket, String prefix, URI readBase) {
        this.client = client;
        this.bucket = bucket;
        this.prefix = prefix;
        this.readBase = readBase;
        this.http = readBase == null ? null : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    static S3PublicationStore of(StoreTarget target) {
        URI readBase = target.setting("read-base-url").map(value -> Endpoints.url(target, "read-base-url", true))
                .orElse(null);
        boolean writes = target.setting("access-key-file").isPresent() || target.setting("secret-key-file").isPresent();
        S3Client client = null;
        String bucket = null;
        String prefix = target.setting("prefix").orElse("");
        if (!prefix.isEmpty() && !prefix.endsWith("/")) {
            prefix = prefix + "/";
        }
        if (writes) {
            URI endpoint = Endpoints.url(target, "endpoint", false, true);
            bucket = target.require("bucket");
            String access = Endpoints.secretFile(target, "access-key-file");
            String secret = Endpoints.secretFile(target, "secret-key-file");
            boolean pathStyle = !"false".equalsIgnoreCase(target.setting("path-style").orElse("true"));
            client = S3Client.builder()
                    .endpointOverride(endpoint)
                    .region(Region.of(target.setting("region").orElse("us-east-1")))
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                    .httpClientBuilder(UrlConnectionHttpClient.builder()
                            .connectionTimeout(Duration.ofSeconds(30))
                            .socketTimeout(SOCKET_TIMEOUT)
                            .proxyConfiguration(ProxyConfiguration.builder().useSystemPropertyValues(false)
                                    .useEnvironmentVariablesValues(false).build()))
                    .overrideConfiguration(override -> override.retryStrategy(RetryMode.STANDARD))
                    // The SHA-256 checksum is computed here and sent as a header, never as a streamed trailer.
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle)
                            .chunkedEncodingEnabled(false).build())
                    .build();
        }
        if (client == null && readBase == null) {
            throw new IllegalArgumentException("an s3 store needs " + target.property("read-base-url")
                    + " for reads, or " + target.property("access-key-file") + " and "
                    + target.property("secret-key-file") + " with " + target.property("endpoint") + " and "
                    + target.property("bucket") + " for writes");
        }
        return new S3PublicationStore(client, bucket, prefix, readBase);
    }

    @Override
    public boolean canWrite() {
        return client != null;
    }

    @Override
    public boolean canRead() {
        return readBase != null;
    }

    /** Store calls scale with the object: one minute plus one millisecond per KiB, so a 1 GiB put has 18 minutes. */
    static Duration timeoutFor(long bytes) {
        return Duration.ofMillis(60_000 + Math.min(bytes, Long.MAX_VALUE / 2) / 1024);
    }

    @Override
    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
        StatePublicationStore.requireKey(key);
        if (client == null) {
            throw new IOException("this s3 store target is read-only");
        }
        byte[] sha256 = sha256(file);
        PutObjectRequest request = PutObjectRequest.builder().bucket(bucket).key(prefix + key)
                .ifNoneMatch("*")
                .checksumSHA256(Base64.getEncoder().encodeToString(sha256))
                .contentLength(size)
                .contentType("application/cbor")
                .overrideConfiguration(override -> override.apiCallTimeout(timeoutFor(size)))
                .build();
        try {
            PutObjectResponse response = client.putObject(request, RequestBody.fromFile(file));
            // S3 checks the bytes against the SHA-256 sent with them (BadDigest on a mismatch) and echoes it. Only an
            // echoed checksum equal to ours confirms the store; an endpoint that does not echo it may have ignored it,
            // so the caller reads the object back.
            String echoed = response.checksumSHA256();
            if (echoed != null && MessageDigest.isEqual(decode(echoed), sha256)) {
                return PutResult.created(sha256);
            }
            return PutResult.created();
        } catch (S3Exception failure) {
            int status = failure.statusCode();
            if (status == 412 || status == 409) {
                return existing(key, sha256, size);
            }
            throw new IOException("the s3 store refused the write (HTTP " + status + ")");
        } catch (SdkException failure) {
            throw new IOException("the s3 store is unreachable (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static byte[] decode(String base64) {
        try {
            return Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException invalid) {
            return new byte[0];
        }
    }

    private PutResult existing(String key, byte[] sha256, long size) throws IOException {
        GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(prefix + key).overrideConfiguration(
                override -> override.apiCallTimeout(timeoutFor(size))).build();
        try (InputStream in = bounded(client.getObject(get), size + 1, deadline(size))) {
            if (MessageDigest.isEqual(sha256(in), sha256)) {
                return PutResult.alreadyPresent(sha256);
            }
        } catch (SdkException failure) {
            throw new IOException("the s3 store refused a conflicting write and its object is unreadable");
        }
        throw new IOException("the object already exists with different bytes");
    }

    @Override
    public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (readBase == null) {
            return Optional.empty();
        }
        HttpRequest request = HttpRequest.newBuilder(readBase.resolve(key)).timeout(timeoutFor(0)).GET().build();
        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the object");
        }
        if (response.statusCode() == 404 || response.statusCode() == 403) {
            // S3 answers 403 for a missing key when listing is not public.
            response.body().close();
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("the read endpoint answered HTTP " + response.statusCode());
        }
        return Optional.of(bounded(response.body(), maxBytes, deadline(maxBytes)));
    }

    @Override
    public boolean canList() {
        return client != null;
    }

    @Override
    public List<Listed> list(String prefix) throws IOException {
        StatePublicationStore.requirePrefix(prefix);
        if (client == null) {
            throw new UnsupportedOperationException("this s3 store target has no credentials to list with");
        }
        List<Listed> listed = new ArrayList<>();
        String token = null;
        try {
            do {
                ListObjectsV2Request.Builder request = ListObjectsV2Request.builder().bucket(bucket)
                        .prefix(this.prefix + prefix)
                        .overrideConfiguration(override -> override.apiCallTimeout(timeoutFor(0)));
                if (token != null) {
                    request.continuationToken(token);
                }
                ListObjectsV2Response page = client.listObjectsV2(request.build());
                for (S3Object object : page.contents()) {
                    String key = object.key();
                    if (key != null && key.startsWith(this.prefix) && object.size() != null) {
                        String relative = key.substring(this.prefix.length());
                        if (StatePublicationStore.KEY.matcher(relative).matches()) {
                            listed.add(new Listed(relative, object.size()));
                        }
                    }
                }
                token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("the listing was cancelled");
                }
            } while (token != null);
        } catch (S3Exception failure) {
            throw new IOException("the s3 store refused the listing (HTTP " + failure.statusCode() + ")");
        } catch (SdkException failure) {
            throw new IOException("the s3 store is unreachable (" + failure.getClass().getSimpleName() + ")");
        }
        return listed;
    }

    @Override
    public Optional<InputStream> get(String key, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (client == null) {
            throw new UnsupportedOperationException("this s3 store target has no credentials to read with");
        }
        GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(prefix + key).overrideConfiguration(
                override -> override.apiCallTimeout(timeoutFor(maxBytes))).build();
        try {
            return Optional.of(bounded(client.getObject(get), maxBytes, deadline(maxBytes)));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) {
                return Optional.empty();
            }
            throw new IOException("the s3 store refused the read (HTTP " + failure.statusCode() + ")");
        } catch (SdkException failure) {
            throw new IOException("the s3 store is unreachable (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static long deadline(long bytes) {
        return System.nanoTime() + timeoutFor(bytes).toNanos();
    }

    /** At most {@code limit} bytes, read before the deadline and not after the reading thread is interrupted. */
    static InputStream bounded(InputStream in, long limit, long deadlineNanos) {
        return new FilterInputStream(in) {
            private long read;

            @Override
            public int read() throws IOException {
                check();
                int value = super.read();
                if (value >= 0 && ++read > limit) {
                    throw new IOException("the object exceeds the expected " + limit + " bytes");
                }
                return value;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                check();
                int n = super.read(buffer, offset, length);
                if (n > 0 && (read += n) > limit) {
                    throw new IOException("the object exceeds the expected " + limit + " bytes");
                }
                return n;
            }

            private void check() throws IOException {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("the read was cancelled");
                }
                if (System.nanoTime() - deadlineNanos > 0) {
                    throw new InterruptedIOException("the read passed its deadline");
                }
            }
        };
    }

    private static byte[] sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return sha256(in);
        }
    }

    private static byte[] sha256(InputStream in) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
        if (http != null) {
            http.close();
        }
    }
}
