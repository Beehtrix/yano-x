package org.yanoproject.x.objectstore.s3.publication;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A path-style S3-compatible fake (the in-repo S3 fake): {@code PUT} with {@code If-None-Match: *} and
 * {@code x-amz-checksum-sha256}, anonymous or signed {@code GET}, and {@code ListObjectsV2} in pages of
 * {@link #pageSize}. Writes and listings need an {@code Authorization} header.
 */
final class S3Fake implements AutoCloseable {
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicInteger conditionalPuts = new AtomicInteger();
    final AtomicBoolean down = new AtomicBoolean();
    final AtomicInteger signedGets = new AtomicInteger();
    final AtomicInteger listPages = new AtomicInteger();
    volatile int pageSize = 1000;
    /** Echoes {@code x-amz-checksum-sha256} in a put's response, as S3 does; some compatible stores do not. */
    volatile boolean echoChecksum = true;
    private final HttpServer server;

    S3Fake() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (down.get()) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            byte[] body = exchange.getRequestBody().readAllBytes();
            String query = exchange.getRequestURI().getRawQuery();
            switch (exchange.getRequestMethod()) {
                case "PUT" -> put(exchange, path, body);
                case "GET" -> {
                    if (query != null && query.contains("list-type=2")) {
                        list(exchange, path, query);
                    } else {
                        get(exchange, path);
                    }
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
        }
    }

    private void put(HttpExchange exchange, String path, byte[] body) throws IOException {
        if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
            error(exchange, 403, "AccessDenied");
            return;
        }
        String checksum = exchange.getRequestHeaders().getFirst("x-amz-checksum-sha256");
        if (checksum == null || !checksum.equals(sha256(body))) {
            error(exchange, 400, "BadDigest");
            return;
        }
        boolean conditional = "*".equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
        if (conditional) {
            conditionalPuts.incrementAndGet();
        }
        if (objects.putIfAbsent(path, body) != null && conditional) {
            error(exchange, 412, "PreconditionFailed");
            return;
        }
        objects.put(path, body);
        exchange.getResponseHeaders().add("ETag", "\"" + sha256(body) + "\"");
        if (echoChecksum) {
            exchange.getResponseHeaders().add("x-amz-checksum-sha256", checksum);
        }
        exchange.sendResponseHeaders(200, -1);
    }

    private void get(HttpExchange exchange, String path) throws IOException {
        if (exchange.getRequestHeaders().getFirst("Authorization") != null) {
            signedGets.incrementAndGet();
        }
        byte[] body = objects.get(path);
        if (body == null) {
            error(exchange, 404, "NoSuchKey");
            return;
        }
        exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
    }

    /** {@code GET /<bucket>?list-type=2&prefix=…&continuation-token=…}: keys in order, a page at a time. */
    private void list(HttpExchange exchange, String path, String query) throws IOException {
        if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
            error(exchange, 403, "AccessDenied");
            return;
        }
        listPages.incrementAndGet();
        String bucket = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        Map<String, String> parameters = new java.util.HashMap<>();
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                parameters.put(pair.substring(0, equals), java.net.URLDecoder.decode(pair.substring(equals + 1),
                        StandardCharsets.UTF_8));
            }
        }
        String prefix = parameters.getOrDefault("prefix", "");
        String after = parameters.get("continuation-token");
        java.util.List<String> keys = objects.keySet().stream()
                .filter(key -> key.startsWith(bucket + "/"))
                .map(key -> key.substring(bucket.length() + 1))
                .filter(key -> key.startsWith(prefix))
                .filter(key -> after == null || key.compareTo(after) > 0)
                .sorted().toList();
        boolean truncated = keys.size() > pageSize;
        java.util.List<String> page = truncated ? keys.subList(0, pageSize) : keys;
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Name>"
                + bucket.substring(1) + "</Name><Prefix>" + prefix + "</Prefix><KeyCount>" + page.size()
                + "</KeyCount><MaxKeys>" + pageSize + "</MaxKeys><IsTruncated>" + truncated + "</IsTruncated>");
        if (truncated) {
            xml.append("<NextContinuationToken>").append(page.getLast()).append("</NextContinuationToken>");
        }
        for (String key : page) {
            xml.append("<Contents><Key>").append(key).append("</Key><Size>")
                    .append(objects.get(bucket + "/" + key).length).append("</Size></Contents>");
        }
        xml.append("</ListBucketResult>");
        byte[] bytes = xml.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/xml");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void error(HttpExchange exchange, int status, String code) throws IOException {
        byte[] xml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + code + "</Code><Message>" + code
                + "</Message></Error>").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/xml");
        exchange.sendResponseHeaders(status, xml.length);
        exchange.getResponseBody().write(xml);
    }

    private static String sha256(byte[] body) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
