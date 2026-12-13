package org.yanoproject.x.objectstore.s3.publication;

import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Endpoint and credential-file rules of the publication stores. HTTPS is required, except for a loopback host or when
 * the target sets {@code allow-insecure-http=true} (a local demo). Credentials come from owner-readable files, so
 * they never appear in settings, logs or status.
 */
final class Endpoints {
    private Endpoints() {
    }

    static URI url(StoreTarget target, String field, boolean directory) {
        return url(target, field, directory, false);
    }

    /**
     * @param credentialed signed requests with credentials go to this URL: plain HTTP is then allowed only to a
     *                     loopback host (the local demo store), and {@code allow-insecure-http} never applies
     */
    static URI url(StoreTarget target, String field, boolean directory, boolean credentialed) {
        String value = target.require(field);
        try {
            URI uri = new URI(directory && !value.endsWith("/") ? value + "/" : value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new URISyntaxException(field, "not a plain http(s) URL");
            }
            if (scheme.equals("http") && !loopback(uri.getHost()) && credentialed) {
                throw new IllegalArgumentException(target.property(field) + " receives credentials: use https"
                        + " (plain HTTP only to a loopback host; allow-insecure-http does not apply)");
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

    static boolean loopback(String host) {
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        try {
            String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            if (!literal.matches("[0-9.]+|[0-9a-fA-F:]+")) {
                return false;
            }
            return InetAddress.getByName(literal).isLoopbackAddress();
        } catch (IOException notLiteral) {
            return false;
        }
    }

    /** Reads a secret from a file named by {@code field}; the message never carries the secret or its path. */
    static String secretFile(StoreTarget target, String field) {
        Path file = Path.of(target.require(field));
        try (InputStream in = Files.newInputStream(file)) {
            String value = new String(in.readNBytes(4_096), StandardCharsets.UTF_8).trim();
            if (value.isEmpty()) {
                throw new IllegalArgumentException("the file named by " + target.property(field) + " is empty");
            }
            return value;
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("the file named by " + target.property(field) + " is unreadable");
        }
    }
}
