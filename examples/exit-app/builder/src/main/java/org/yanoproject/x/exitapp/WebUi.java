package org.yanoproject.x.exitapp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The exit app's web UI, bundled in this jar under {@value #ROOT} (built from {@code examples/exit-app/web}) and
 * served by the builder at {@code /}, so one {@code java -jar} runs both on one origin. The bundled
 * {@code exit-app.json} names no builder URL, so the page calls this same origin. A hoster can serve their own
 * {@code exit-app.json} instead (for a {@code manifestPin}), or turn the UI off and host the static build elsewhere.
 *
 * <p>Whoever serves the page serves the code that checks every transaction, so it is trusted: running your own jar
 * is fine; using someone else's bundled UI means trusting them.
 */
final class WebUi {
    static final String ROOT = "META-INF/yano/exit-app/web/";
    /** A path this site serves: plain segments, no dot segment, a known extension. */
    private static final Pattern PATH = Pattern.compile("/(?:[A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*");
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"), Map.entry("js", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"), Map.entry("json", "application/json"),
            Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("ico", "image/x-icon"),
            Map.entry("woff2", "font/woff2"), Map.entry("txt", "text/plain; charset=utf-8"));

    /** A file to send: its bytes, content type and cache policy. */
    record Asset(byte[] bytes, String contentType, String cacheControl) {
    }

    private final ClassLoader loader;
    private final String root;
    private final Optional<byte[]> config;

    /**
     * @param config the hoster's {@code exit-app.json}, served in place of the bundled one; empty for the bundled one
     */
    WebUi(ClassLoader loader, String root, Optional<Path> config) {
        this.loader = loader;
        this.root = root;
        this.config = config.map(file -> {
            try {
                return Files.readAllBytes(file);
            } catch (IOException unreadable) {
                throw new UncheckedIOException("cannot read the UI config " + file, unreadable);
            }
        });
    }

    /** The UI bundled in this jar, or empty when the jar was built without it. */
    static Optional<WebUi> bundled(Optional<Path> config) {
        ClassLoader loader = WebUi.class.getClassLoader();
        if (loader.getResource(ROOT + "index.html") == null) return Optional.empty();
        return Optional.of(new WebUi(loader, ROOT, config));
    }

    /** The asset at request path {@code path}; empty when this site has none ({@code /} is the index page). */
    Optional<Asset> asset(String path) {
        String file = path.equals("/") ? "/index.html" : path;
        if (!PATH.matcher(file).matches()) return Optional.empty();
        int dot = file.lastIndexOf('.');
        String type = dot < 0 ? null : TYPES.get(file.substring(dot + 1));
        if (type == null) return Optional.empty();
        // Vite names everything under assets/ by its content hash; the page and its config are re-read each load.
        String cache = file.startsWith("/assets/") ? "public, max-age=31536000, immutable" : "no-store";
        if (file.equals("/exit-app.json") && config.isPresent()) {
            return Optional.of(new Asset(config.get().clone(), type, cache));
        }
        try (InputStream in = loader.getResourceAsStream(root + file.substring(1))) {
            if (in == null) return Optional.empty();
            return Optional.of(new Asset(in.readAllBytes(), type, cache));
        } catch (IOException unreadable) {
            return Optional.empty();
        }
    }
}
