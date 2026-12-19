package org.yanoproject.x.exitapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;
import org.yanoproject.x.framework.publication.UnixFsCid;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The published-data stores the builder reads ({@code --published}, ADR-059 D8g §7): a local {@code file} store
 * directory, HTTP base URLs and IPFS gateways the hoster configured, and, with {@code auto}, the advisory base URLs
 * the L1 pointers name. Nothing a store serves is trusted: every object's bytes are checked against the hash and
 * size L1 states, so a store can only be unavailable, never wrong.
 *
 * <ul>
 *   <li>{@code file:<dir>}: objects under their deterministic keys ({@code v1/<namespace>/cs/...}) in {@code dir},
 *       as the {@code file} store plugin writes them;</li>
 *   <li>an HTTP base URL: {@code GET <base><key>} (an S3 bucket's public endpoint, a mirror);</li>
 *   <li>an IPFS gateway: {@code GET <gateway>ipfs/<cid>}, for objects the pointer or manifest names by CID.</li>
 * </ul>
 *
 * <p>Every mirror is its own candidate (Codex E12): once the walk has told this class what bytes L1 names for a key
 * or CID (a change set from its pointer, a manifest from its attestation, a part from its verified manifest), each
 * candidate is downloaded to scratch and checked by hash and size, and the first that matches is served. A damaged
 * first mirror therefore never hides a good second one. Without an expectation (never the case in a rebuild) the
 * first answer is served and the rebuild client checks it.</p>
 *
 * <p>URLs named by L1 pointers ({@code auto}) are fetched only under {@link UrlPolicy#PUBLIC_HTTPS} by default: https,
 * to a host whose every address is public (no loopback, private, link-local, unique-local, multicast or wildcard
 * address), checked at each fetch. {@link UrlPolicy#ANY} lifts that for a private deployment.</p>
 */
final class PublishedStores implements RebuildClient.PublishedObjects {
    private static final Logger LOG = LoggerFactory.getLogger(PublishedStores.class);
    /** The most advisory base URLs one builder remembers from L1 pointers. */
    static final int MAX_ADVERTISED = 32;

    /** Which URLs named by L1 pointers the builder fetches. */
    enum UrlPolicy {
        PUBLIC_HTTPS("public-https"), ANY("any");

        final String flag;

        UrlPolicy(String flag) {
            this.flag = flag;
        }

        static UrlPolicy of(String value) {
            for (UrlPolicy policy : values()) {
                if (policy.flag.equals(value)) return policy;
            }
            throw new IllegalArgumentException("--published-url-policy is public-https or any, got " + value);
        }
    }

    /** The bytes L1 names for one object. */
    record Expected(byte[] contentHash, long size) {
        boolean matches(ObjectDigest digest) {
            return digest.size() == size && Arrays.equals(digest.contentHash(), contentHash);
        }
    }

    private final boolean auto;
    private final Optional<Path> dir;
    private final List<String> stores;
    private final List<String> gateways;
    private final UrlPolicy urlPolicy;
    private final Path scratch;
    private final Set<String> advertised = new LinkedHashSet<>();
    private final Map<String, Expected> byKey = new HashMap<>();
    private final Map<String, Expected> byCid = new HashMap<>();
    private final Map<String, PublicationIdentity> manifestKeys = new HashMap<>();
    private PublicationIdentity identity;
    /** For the hoster's own stores and gateways (a gateway may redirect to its subdomain form). */
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    /** For URLs an L1 pointer names: a redirect could leave the checked host, so none is followed. */
    private final HttpClient strict = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    PublishedStores(boolean auto, Optional<Path> dir, List<String> stores, List<String> gateways, UrlPolicy urlPolicy,
                    Path scratch) {
        this.auto = auto;
        this.dir = dir;
        this.stores = stores.stream().map(PublishedStores::base).toList();
        this.gateways = gateways.stream().map(PublishedStores::base).toList();
        this.urlPolicy = urlPolicy;
        this.scratch = scratch;
    }

    /** {@link #parse(String, List, List, UrlPolicy, Path)} with the default policy and a temporary scratch. */
    static PublishedStores parse(String spec, List<String> stores, List<String> gateways) {
        try {
            return parse(spec, stores, gateways, UrlPolicy.PUBLIC_HTTPS, Files.createTempDirectory("exit-app-stores"));
        } catch (IOException e) {
            throw new IllegalStateException("no scratch directory: " + e.getMessage(), e);
        }
    }

    /**
     * Parses {@code --published auto|file:<dir>} with the configured HTTP stores and IPFS gateways.
     *
     * @throws IllegalArgumentException naming what is wrong
     */
    static PublishedStores parse(String spec, List<String> stores, List<String> gateways, UrlPolicy urlPolicy,
                                 Path scratch) {
        for (String url : stores) requireHttp(url, "--published-store");
        for (String url : gateways) requireHttp(url, "--published-gateway");
        if (spec.equals("auto")) {
            return new PublishedStores(true, Optional.empty(), stores, gateways, urlPolicy, scratch);
        }
        if (spec.startsWith("file:") && spec.length() > "file:".length()) {
            Path path = Path.of(spec.substring("file:".length()));
            if (!Files.isDirectory(path)) {
                throw new IllegalArgumentException("--published " + spec + ": " + path + " is not a directory");
            }
            return new PublishedStores(false, Optional.of(path), stores, gateways, urlPolicy, scratch);
        }
        throw new IllegalArgumentException("--published is auto or file:<dir>, got " + spec);
    }

    private static void requireHttp(String url, String flag) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException(flag + " is an http(s) URL: " + url);
        }
    }

    private static String base(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    /** The identity objects are keyed under; set before a rebuild. Clears what earlier rebuilds expected. */
    synchronized void expect(PublicationIdentity identity) {
        if (!identity.equals(this.identity)) {
            byKey.clear();
            byCid.clear();
            manifestKeys.clear();
        }
        this.identity = identity;
    }

    /**
     * Records what a pointer read from L1 names: its change set (key, CIDs), any attested checkpoint manifest, and
     * (with {@code auto}) its advisory base URLs.
     *
     * @param stateRoot the root the pointer's advance produced (the change set's key)
     */
    synchronized void seen(byte[] stateRoot, PublicationPointerV1 pointer) {
        if (identity != null) {
            Expected changeSet = new Expected(pointer.contentHash(), pointer.size());
            byKey.put(PublicationKeys.changeSet(identity, pointer.baseRoot(), stateRoot), changeSet);
            pointer.cids().forEach(cid -> byCid.put(Codec.hex(cid), changeSet));
            pointer.attestation().ifPresent(attestation -> {
                Expected manifest = new Expected(attestation.manifestHash(), attestation.manifestSize());
                String key = PublicationKeys.manifest(identity, attestation.root());
                byKey.put(key, manifest);
                manifestKeys.put(key, identity);
                byCid.put(Codec.hex(attestation.manifestCid()), manifest);
            });
        }
        if (!auto) return;
        for (String url : pointer.baseUrls()) {
            if ((url.startsWith("http://") || url.startsWith("https://")) && advertised.size() < MAX_ADVERTISED
                    && advertised.add(base(url))) {
                LOG.info("published data: L1 names the store {}{}", base(url), allowed(URI.create(base(url)))
                        ? "" : " (not fetched under --published-url-policy " + urlPolicy.flag + ")");
            }
        }
    }

    /** A one-line description of the sources, for logs and the manifest answer. */
    String describe() {
        List<String> parts = new ArrayList<>();
        dir.ifPresent(path -> parts.add("file:" + path));
        stores.forEach(parts::add);
        gateways.forEach(gateway -> parts.add("ipfs gateway " + gateway));
        if (auto) parts.add("the base URLs the L1 pointers name (" + urlPolicy.flag + ")");
        return String.join(", ", parts);
    }

    boolean auto() {
        return auto;
    }

    UrlPolicy urlPolicy() {
        return urlPolicy;
    }

    /** One way to open an object. */
    @FunctionalInterface
    private interface Candidate {
        Optional<InputStream> open() throws IOException;
    }

    @Override
    public Optional<InputStream> open(String key) throws IOException {
        if (!key.matches("[A-Za-z0-9._/-]{1,512}") || key.contains("..") || key.startsWith("/")) {
            throw new IOException("not a publication key: " + key);
        }
        List<String> names = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        if (dir.isPresent()) {
            Path file = dir.get().resolve(key).normalize();
            names.add("file:" + dir.get());
            candidates.add(() -> file.startsWith(dir.get().normalize()) && Files.isRegularFile(file)
                    ? Optional.of(Files.newInputStream(file)) : Optional.empty());
        }
        for (String base : stores) {
            names.add(base);
            candidates.add(() -> get(http, URI.create(base + key)));
        }
        List<String> named;
        synchronized (this) {
            named = new ArrayList<>(advertised);
        }
        for (String base : named) {
            names.add(base);
            candidates.add(() -> {
                URI uri = URI.create(base + key);
                if (!allowed(uri)) return Optional.empty();
                return get(urlPolicy == UrlPolicy.ANY ? http : strict, uri);
            });
        }
        Expected expected;
        synchronized (this) {
            expected = byKey.get(key);
        }
        Optional<InputStream> served = serve(names, candidates, expected, key);
        if (served.isPresent() && expected != null) learnParts(key, served);
        return served;
    }

    @Override
    public Optional<InputStream> openByCid(byte[] cid) throws IOException {
        String text = UnixFsCid.toText(cid);
        List<String> names = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        for (String gateway : gateways) {
            names.add(gateway);
            candidates.add(() -> get(http, URI.create(gateway + "ipfs/" + text)));
        }
        Expected expected;
        synchronized (this) {
            expected = byCid.get(Codec.hex(cid));
        }
        return serve(names, candidates, expected, "CID " + text);
    }

    /**
     * The first candidate whose bytes are the expected ones (downloaded to scratch and checked), or without an
     * expectation the first answer. Throws when none matched and at least one failed, naming each.
     */
    private Optional<InputStream> serve(List<String> names, List<Candidate> candidates, Expected expected,
                                        String what) throws IOException {
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Optional<InputStream> opened;
            try {
                opened = candidates.get(i).open();
            } catch (IOException | IllegalArgumentException unavailable) {
                failures.add(names.get(i) + ": " + unavailable.getMessage());
                continue;
            }
            if (opened.isEmpty()) continue;
            if (expected == null) return opened;
            Path file = Files.createDirectories(scratch).resolve("candidate-" + System.nanoTime());
            ObjectDigest digest;
            try (InputStream in = opened.get(); OutputStream out = Files.newOutputStream(file)) {
                ObjectDigest.Digester digester = new ObjectDigest.Digester(out);
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    if (digester.size() + read > expected.size()) break;
                    digester.write(buffer, 0, read);
                }
                digest = digester.digest();
            } catch (IOException failed) {
                Files.deleteIfExists(file);
                failures.add(names.get(i) + ": " + failed.getMessage());
                continue;
            }
            if (expected.matches(digest)) return Optional.of(deleting(file));
            Files.deleteIfExists(file);
            failures.add(names.get(i) + ": bytes differ from what L1 names");
            LOG.warn("published data: {} serves {} with bytes other than L1 names; trying the next source",
                    names.get(i), what);
        }
        if (!failures.isEmpty()) throw new IOException(String.join("; ", failures));
        return Optional.empty();
    }

    /** Once a verified manifest is served, what its parts must be. */
    private void learnParts(String key, Optional<InputStream> served) throws IOException {
        PublicationIdentity owner;
        synchronized (this) {
            owner = manifestKeys.get(key);
        }
        if (owner == null || !(served.get() instanceof DeletingStream stream)) return;
        CheckpointManifest manifest;
        try {
            manifest = CheckpointManifest.decode(Files.readAllBytes(stream.file));
        } catch (RuntimeException malformed) {
            return;
        }
        synchronized (this) {
            for (int index = 0; index < manifest.parts().size(); index++) {
                CheckpointManifest.PartRef ref = manifest.parts().get(index);
                Expected part = new Expected(ref.contentHash(), ref.size());
                byKey.put(PublicationKeys.part(owner, manifest.stateRoot(), index), part);
                byCid.put(Codec.hex(ref.cid()), part);
            }
        }
    }

    private static InputStream deleting(Path file) throws IOException {
        return new DeletingStream(file);
    }

    /** A verified scratch file, deleted when closed. */
    private static final class DeletingStream extends FilterInputStream {
        private final Path file;

        DeletingStream(Path file) throws IOException {
            super(Files.newInputStream(file));
            this.file = file;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                Files.deleteIfExists(file);
            }
        }
    }

    /** Whether the URL policy lets the builder fetch {@code uri}, a URL an L1 pointer named. */
    boolean allowed(URI uri) {
        if (urlPolicy == UrlPolicy.ANY) return true;
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null) return false;
        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            return addresses.length > 0 && Arrays.stream(addresses).allMatch(PublishedStores::publicAddress);
        } catch (IOException unresolved) {
            return false;
        }
    }

    /** True for an address that is none of loopback, wildcard, link-local, site-local, unique-local or multicast. */
    static boolean publicAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet6Address) return (raw[0] & 0xfe) != 0xfc;
        int a = raw[0] & 0xff;
        int b = raw[1] & 0xff;
        // Carrier-grade NAT 100.64/10 and the 0/8 network are not public either.
        return !(a == 100 && b >= 64 && b < 128) && a != 0;
    }

    private static Optional<InputStream> get(HttpClient client, URI uri) throws IOException {
        try {
            HttpResponse<InputStream> response = client.send(HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMinutes(10)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 200) return Optional.of(response.body());
            response.body().close();
            if (response.statusCode() == 404) return Optional.empty();
            throw new IOException("HTTP " + response.statusCode());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", interrupted);
        }
    }
}
