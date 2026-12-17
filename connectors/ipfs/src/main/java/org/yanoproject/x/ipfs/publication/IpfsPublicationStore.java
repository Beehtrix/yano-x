package org.yanoproject.x.ipfs.publication;

import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One {@code ipfs} target: Kubo {@code add} and pin for writes, gateway GETs by CID for reads. */
final class IpfsPublicationStore implements StatePublicationStore {
    /** The fixed {@code add} parameters; they must match the in-house CID computation exactly. */
    static final String ADD_QUERY = "cid-version=1&raw-leaves=true&chunker=size-1048576&hash=sha2-256&pin=true"
            + "&quieter=true&progress=false";
    private static final Duration PIN_TIMEOUT = Duration.ofMinutes(2);
    private static final Pattern PINS = Pattern.compile("\"Pins\"\\s*:\\s*\\[\\s*\"([a-z2-7]{8,128})\"");
    private static final Pattern HASH = Pattern.compile("\"Hash\"\\s*:\\s*\"([a-z2-7]{8,128})\"");
    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    private static final int MAX_RPC_RESPONSE = 1 << 20;

    private final URI api;
    private final URI gateway;
    private final String bearer;
    private final HttpClient http;

    private IpfsPublicationStore(URI api, URI gateway, String bearer) {
        this.api = api;
        this.gateway = gateway;
        this.bearer = bearer;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    static IpfsPublicationStore of(StoreTarget target) {
        URI api = target.setting("api-url").map(value -> url(target, "api-url", value)).orElse(null);
        URI gateway = target.setting("gateway-url").map(value -> url(target, "gateway-url", value)).orElse(null);
        if (api == null && gateway == null) {
            throw new IllegalArgumentException("an ipfs store needs " + target.property("api-url") + " (writes) or "
                    + target.property("gateway-url") + " (reads)");
        }
        String bearer = target.setting("bearer-token-file").map(file -> token(target, file)).orElse(null);
        if (bearer != null && (api == null || !"https".equalsIgnoreCase(api.getScheme()))) {
            // As for the IPFS effect connector: a bearer token is never sent over plain HTTP, loopback included,
            // and allow-insecure-http does not apply.
            throw new IllegalArgumentException(target.property("bearer-token-file") + " is set, so "
                    + target.property("api-url") + " must use https");
        }
        return new IpfsPublicationStore(api, gateway, bearer);
    }

    private static URI url(StoreTarget target, String field, String value) {
        try {
            URI uri = new URI(value.endsWith("/") ? value : value + "/");
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new URISyntaxException(field, "not a plain http(s) URL");
            }
            if (scheme.equals("http") && !loopback(uri.getHost())
                    && !"true".equalsIgnoreCase(target.setting("allow-insecure-http").orElse("false"))) {
                throw new IllegalArgumentException(target.property(field) + " uses plain HTTP to a non-loopback host:"
                        + " use https, or set " + target.property("allow-insecure-http") + "=true for a local demo");
            }
            return uri;
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException(target.property(field)
                    + " must be a plain http(s) URL without credentials, query or fragment");
        }
    }

    private static boolean loopback(String host) {
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (!literal.matches("[0-9.]+|[0-9a-fA-F:]+")) {
            return false;
        }
        try {
            return InetAddress.getByName(literal).isLoopbackAddress();
        } catch (IOException notLiteral) {
            return false;
        }
    }

    private static String token(StoreTarget target, String file) {
        try {
            String value = Files.readString(Path.of(file)).trim();
            if (!value.matches("[A-Za-z0-9\\-._~+/]+=*") || value.length() > 2_048) {
                throw new IllegalArgumentException("the file named by " + target.property("bearer-token-file")
                        + " does not hold a bearer token");
            }
            return value;
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("the file named by " + target.property("bearer-token-file")
                    + " is unreadable");
        }
    }

    @Override
    public boolean canWrite() {
        return api != null;
    }

    @Override
    public boolean canRead() {
        return gateway != null;
    }

    @Override
    public String readEndpointSetting() {
        return "gateway-url";
    }

    /** Calls scale with the object: one minute plus one millisecond per KiB. */
    static Duration timeoutFor(long bytes) {
        return Duration.ofMillis(60_000 + Math.min(bytes, Long.MAX_VALUE / 2) / 1024);
    }

    @Override
    public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
        StatePublicationStore.requireKey(key);
        if (api == null) {
            throw new IOException("this ipfs store target is read-only");
        }
        String boundary = "yano-" + UUID.randomUUID();
        byte[] head = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"object\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(() -> {
                    try {
                        return new SequenceInputStream(Collections.enumeration(List.of(
                                new ByteArrayInputStream(head), Files.newInputStream(file),
                                new ByteArrayInputStream(tail))));
                    } catch (IOException unreadable) {
                        throw new UncheckedIOException(unreadable);
                    }
                }), head.length + size + tail.length);
        String added = rpc("add?" + ADD_QUERY, body, "multipart/form-data; boundary=" + boundary, timeoutFor(size));
        Matcher matcher = HASH.matcher(added);
        String reported = null;
        while (matcher.find()) {
            reported = matcher.group(1);
        }
        if (reported == null) {
            throw new IOException("Kubo add answered without a CID");
        }
        rpc("pin/add?recursive=true&arg=" + reported, HttpRequest.BodyPublishers.noBody(), null, timeoutFor(size));
        return new PutResult(PutResult.Outcome.CREATED, Optional.of(reported), Optional.empty());
    }

    @Override
    public Optional<String> pin(byte[] cid) throws IOException {
        if (api == null) {
            return Optional.empty();
        }
        String text = text(cid);
        String pinned = rpc("pin/add?recursive=true&arg=" + text, HttpRequest.BodyPublishers.noBody(), null,
                PIN_TIMEOUT);
        Matcher matcher = PINS.matcher(pinned);
        // The CID Kubo reports as pinned; a caller compares it with the expected one before declaring a recovery.
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private String rpc(String path, HttpRequest.BodyPublisher body, String contentType, Duration timeout)
            throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(api.resolve("api/v0/" + path)).timeout(timeout)
                .POST(body);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<InputStream> response = send(request.build());
        try (InputStream in = response.body()) {
            byte[] answer = in.readNBytes(MAX_RPC_RESPONSE);
            if (response.statusCode() != 200) {
                throw new IOException("Kubo answered HTTP " + response.statusCode());
            }
            return new String(answer, StandardCharsets.UTF_8);
        }
    }

    private HttpResponse<InputStream> send(HttpRequest request) throws IOException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } catch (IOException unreachable) {
            throw new IOException("the ipfs endpoint is unreachable (" + unreachable.getClass().getSimpleName()
                    + ")");
        }
    }

    @Override
    public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
        StatePublicationStore.requireKey(key);
        if (gateway == null || cid.isEmpty()) {
            return Optional.empty();
        }
        HttpRequest request = HttpRequest.newBuilder(gateway.resolve("ipfs/" + text(cid.get())))
                .timeout(timeoutFor(0)).GET().build();
        HttpResponse<InputStream> response = send(request);
        if (response.statusCode() == 404) {
            response.body().close();
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("the ipfs gateway answered HTTP " + response.statusCode());
        }
        return Optional.of(bounded(response.body(), maxBytes, System.nanoTime() + timeoutFor(maxBytes).toNanos()));
    }

    /** The text form of a binary CIDv1: multibase base32, lowercase, unpadded. */
    static String text(byte[] cid) {
        StringBuilder text = new StringBuilder("b");
        int buffer = 0;
        int bits = 0;
        for (byte value : cid) {
            buffer = (buffer << 8) | (value & 0xff);
            bits += 8;
            while (bits >= 5) {
                text.append(BASE32[(buffer >>> (bits - 5)) & 31]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            text.append(BASE32[(buffer << (5 - bits)) & 31]);
        }
        return text.toString();
    }

    private static InputStream bounded(InputStream in, long limit, long deadlineNanos) {
        return new FilterInputStream(in) {
            private long read;

            private void check() throws IOException {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("the read was cancelled");
                }
                if (System.nanoTime() - deadlineNanos > 0) {
                    throw new InterruptedIOException("the read passed its deadline");
                }
            }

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
        };
    }

    @Override
    public void close() {
        http.close();
    }
}
