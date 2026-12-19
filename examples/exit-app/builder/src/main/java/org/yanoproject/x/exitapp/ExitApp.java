package org.yanoproject.x.exitapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The exit app's builder service. Flags (each with an environment fallback):
 * <pre>
 *   --manifest &lt;file&gt;         EXIT_APP_MANIFEST       the deployment manifest (yano-x-exit-manifest/v1), required
 *   --l1 &lt;url&gt;               EXIT_APP_L1             a Blockfrost-compatible base URL (a Yano node's /api/v1/,
 *                                                     Blockfrost, Yaci Store), required
 *   --l1-project-id &lt;id&gt;     EXIT_APP_L1_PROJECT_ID  Blockfrost's project_id header, if the API needs one
 *   --node &lt;url&gt;             EXIT_APP_NODES          an app-chain node's /api/v1/app-chain/ base; repeatable
 *                                                     (comma-separated in the environment); optional
 *   --port &lt;n&gt;               EXIT_APP_PORT           default 8787
 *   --bind &lt;address&gt;         EXIT_APP_BIND           default 127.0.0.1
 *   --concurrency &lt;n&gt;        EXIT_APP_CONCURRENCY    concurrent discoveries and builds, default 4
 *   --shard-max-steps &lt;n&gt;    EXIT_APP_SHARD_MAX_STEPS shard spends one rebuild follows, default 100000
 *   --claim-scan-limit &lt;n&gt;   EXIT_APP_CLAIM_SCAN_LIMIT newest node claims a discovery reads, default 256
 *   --ui &lt;true|false&gt;       EXIT_APP_UI             serve the bundled web UI at /, default true
 *   --ui-config &lt;file&gt;      EXIT_APP_UI_CONFIG      an exit-app.json served in place of the bundled one (for
 *                                                     a manifestPin or another fee cap); optional
 *   --published auto|file:&lt;dir&gt; EXIT_APP_PUBLISHED  rebuild the root in use from L1 and published data
 *                                                     (ADR-059 D8g §7): file:&lt;dir&gt; reads a local file store,
 *                                                     auto the stores the L1 pointers name; optional
 *   --published-store &lt;url&gt;  EXIT_APP_PUBLISHED_STORES   an HTTP base URL of published objects; repeatable
 *   --published-gateway &lt;url&gt; EXIT_APP_PUBLISHED_GATEWAYS an IPFS gateway for objects named by CID; repeatable
 *   --published-url-policy public-https|any  EXIT_APP_PUBLISHED_URL_POLICY  which URLs the L1 pointers name
 *                                                     are fetched (auto): https to public hosts only (default), or any
 * </pre>
 * The service holds no key, signs nothing and accepts no private key. It refuses to start when the manifest is not
 * valid, when a pinned script does not re-derive from its parameters, or when the manifest's slot conversion
 * disagrees with the L1 tip by more than {@value #MAX_SLOT_SKEW} slots.
 */
public final class ExitApp {
    private static final Logger LOG = LoggerFactory.getLogger(ExitApp.class);
    static final int MAX_SLOT_SKEW = 5;

    /** The parsed configuration. The project id is never logged. */
    record Config(Path manifest, String l1, Optional<String> projectId, List<String> nodes, int port, String bind,
                  int concurrency, int shardMaxSteps, int claimScanLimit, boolean ui, Optional<Path> uiConfig,
                  Optional<String> published, List<String> publishedStores, List<String> publishedGateways,
                  PublishedStores.UrlPolicy publishedUrlPolicy) {
        @Override
        public String toString() {
            return "Config[manifest=" + manifest + ", l1=" + l1 + ", projectId=" + (projectId.isPresent() ? "set"
                    : "unset") + ", nodes=" + nodes + ", port=" + port
                    + ", bind=" + bind + ", ui=" + ui + uiConfig.map(c -> " (config " + c + ")").orElse("")
                    + published.map(p -> ", published=" + p).orElse("") + "]";
        }
    }

    private ExitApp() {
    }

    public static void main(String[] args) throws Exception {
        Config config;
        try {
            config = parse(args, System.getenv());
        } catch (IllegalArgumentException usage) {
            System.err.println(usage.getMessage());
            System.err.println("usage: exit-app-builder --manifest <file> --l1 <url> [--l1-project-id <id>]"
                    + " [--node <url>]... [--published auto|file:<dir>] [--published-store <url>]..."
                    + " [--published-gateway <url>]... [--published-url-policy public-https|any] [--ui true|false] [--ui-config <file>] [--port 8787]"
                    + " [--bind 127.0.0.1]");
            System.exit(2);
            return;
        }
        LOG.info("starting: {}", config);
        ExitManifest manifest = ExitManifest.read(config.manifest());
        Deployment deployment = Deployment.of(manifest, ManifestDerivations.escapeScripts(manifest));
        List<String> problems = ManifestDerivations.problems(deployment);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("the manifest's pinned scripts do not derive from its parameters:\n - "
                    + String.join("\n - ", problems));
        }
        if (deployment.scripts().exitMode().isEmpty() || deployment.scripts().inbox().isEmpty()) {
            throw new IllegalStateException("the exit-mode or inbox validator does not apply to its pinned hash");
        }
        BlockfrostL1 l1 = new BlockfrostL1(config.l1(), config.projectId().orElse(null));
        checkTime(deployment, l1.tip());
        l1.probe(deployment.exitPins().threadAddress(), deployment.open().map(open -> Codec.scriptReward(
                open.pins().open().exitDelegateHash(), deployment.networkId())));
        Nodes http = config.nodes().isEmpty() ? Nodes.NONE : new Nodes.Http(config.nodes(), manifest.chainId(),
                deployment.layout());
        ExitPlanner planner = new ExitPlanner(deployment, l1, l1Clock(l1, System::currentTimeMillis, 5_000),
                new ExitPlanner.Settings(
                config.shardMaxSteps(), config.claimScanLimit(), ExitPlanner.Settings.DEFAULT.fundingTarget(),
                ExitPlanner.Settings.DEFAULT.maxFundingInputs()));
        probeSources(planner, deployment);
        LOG.info("data availability: {} ({})", deployment.dataAvailability().label(),
                deployment.dataAvailability().meaning());
        Path scratch = Path.of(System.getProperty("java.io.tmpdir"), "exit-app-published");
        // Production rebuilds keep the trie and the disclosed index in files under scratch (Codex E22).
        Optional<PublishedState> published = config.published().map(spec -> new PublishedState(planner,
                PublishedStores.parse(spec, config.publishedStores(), config.publishedGateways(),
                        config.publishedUrlPolicy(), scratch.resolve("objects")), scratch,
                AnchorThreadWalk.DEFAULT_MAX_STEPS, true));
        published.ifPresent(state -> probePublished(state, deployment));
        Nodes nodes = published.<Nodes>map(state -> Nodes.firstOf(state, http)).orElse(http);
        String version = Optional.ofNullable(ExitApp.class.getPackage().getImplementationVersion()).orElse("dev");
        Optional<WebUi> ui = config.ui() ? WebUi.bundled(config.uiConfig()) : Optional.empty();
        if (config.ui() && ui.isEmpty()) LOG.warn("this jar was built without the web UI; serving the API only");
        ApiServer server = new ApiServer(planner, nodes, version, config.concurrency(), ui,
                new ApiServer.Sources(http.configured(), published));
        int port = server.start(config.bind(), config.port());
        LOG.info("exit-app builder {} for chain {} listening on http://{}:{}/api/ ({} node(s))", version,
                manifest.chainId(), config.bind(), port, config.nodes().size());
        ui.ifPresent(served -> LOG.info("exit app UI: http://{}:{}/", config.bind(), port));
    }

    /**
     * Logs whether the L1 API serves source-transaction bytes ({@code txs/{h}/cbor}, the build's {@code inputTxs}).
     * When it does not (a Yano node's REST API, a Yaci Store with CBOR saving off), builds still go out without them and
     * the page warns that it could not verify the inputs the wallet did not report.
     */
    static boolean probeSources(ExitPlanner planner, Deployment deployment) {
        Optional<ResolvedOutput> sample;
        try {
            sample = planner.l1().outputsAt(deployment.exitPins().threadAddress()).stream().findFirst();
        } catch (RuntimeException unavailable) {
            sample = Optional.empty();
        }
        if (sample.isEmpty()) {
            LOG.warn("source transaction bytes: not probed (no output at the exit-mode thread address)");
            return false;
        }
        boolean served = planner.sources().of(sample.get().outpoint().txId()).isPresent();
        if (served) {
            LOG.info("source transaction bytes: served by the L1 API (txs/{h}/cbor)");
        } else {
            LOG.warn("source transaction bytes: the L1 API does not serve txs/{h}/cbor; the page will warn that it"
                    + " cannot verify the inputs a build spends from scripts");
        }
        return served;
    }

    /**
     * Rebuilds the root in use from published data once at startup and logs the outcome. A failure does not stop the
     * builder (a store may come back, or a snapshot may be uploaded): each request reports it plainly.
     */
    static void probePublished(PublishedState published, Deployment deployment) {
        LOG.info("published data: reading {}", published.stores().describe());
        probePointerRoutes(published.planner(), deployment).ifPresent(missing -> LOG.warn("published data: {}",
                missing));
        if (deployment.dataAvailability() != DataAvailabilityMode.PUBLISHED) {
            LOG.warn("published data: the manifest states data availability {}, not PUBLISHED; this chain may publish"
                    + " nothing", deployment.dataAvailability().label());
        }
        try {
            PublishedState.Rebuilt rebuilt = published.current();
            LOG.info("published data: serves height {} (root {})", rebuilt.height(), Codec.hex(rebuilt.root()));
        } catch (RuntimeException unavailable) {
            LOG.warn("published data: not available yet: {}", unavailable.getMessage());
        }
    }

    /**
     * Which route the L1 API lacks for reading anchor pointers (Fable P5-4): {@code txs/{hash}/cbor}, else the
     * fallback {@code txs/{hash}/metadata/cbor}, probed on the live anchor's transaction. Empty when one is served (or
     * there is nothing to probe).
     */
    static Optional<String> probePointerRoutes(ExitPlanner planner, Deployment deployment) {
        Optional<ResolvedOutput> anchor;
        try {
            anchor = planner.liveAnchor().map(ExitPlanner.LiveAnchor::output);
        } catch (RuntimeException unavailable) {
            anchor = Optional.empty();
        }
        if (anchor.isEmpty()) return Optional.empty();
        var txId = anchor.get().outpoint().txId();
        if (planner.l1().transactionCbor(txId).isPresent()) {
            LOG.info("published data: anchor pointers are read from transaction bytes (txs/{hash}/cbor)");
            return Optional.empty();
        }
        if (planner.l1().transactionMetadata(txId).isPresent()) {
            LOG.info("published data: the L1 API does not serve txs/{hash}/cbor; anchor pointers are read from"
                    + " txs/{hash}/metadata/cbor");
            return Optional.empty();
        }
        return Optional.of("the L1 API (--l1) serves neither txs/{hash}/cbor nor txs/{hash}/metadata/cbor, so anchor"
                + " pointers cannot be read: use a Blockfrost-compatible API that serves transaction CBOR (Blockfrost,"
                + " or Yaci Store with CBOR saving on)");
    }

    /** Refuses to start when the manifest's slot conversion is off the L1 tip by more than a few slots (B3). */
    static void checkTime(Deployment deployment, L1.Tip tip) {
        ExitManifest.TimeConfig time = deployment.time();
        long expected = time.slotToMs(tip.slot());
        long skew = Math.abs(expected - tip.timeMs());
        if (skew > MAX_SLOT_SKEW * time.slotLengthMs() + 1_000) {
            throw new IllegalStateException("the manifest's slot conversion puts L1 slot " + tip.slot() + " at "
                    + expected + " ms, but the L1 tip's time is " + tip.timeMs() + " ms: wrong network or slotConfig");
        }
    }

    /**
     * "Now" for discovery and validity windows: the wall clock, or the L1 tip's time where that is ahead (this
     * machine's clock running behind L1, or a devnet whose L1 time was advanced), so a build's validity window always
     * covers the L1 tip and the exit delays and triggers are judged in L1 time as the scripts judge them. The tip is
     * read at most once per {@code refreshMs}; a failed read keeps the last one.
     */
    static LongSupplier l1Clock(L1 l1, LongSupplier wall, long refreshMs) {
        long[] last = {Long.MIN_VALUE, Long.MIN_VALUE}; // read at (wall ms), tip time ms
        return () -> {
            long now = wall.getAsLong();
            synchronized (last) {
                if (last[0] == Long.MIN_VALUE || now - last[0] >= refreshMs) {
                    try {
                        last[1] = l1.tip().timeMs();
                    } catch (RuntimeException unavailable) {
                        // keep the last tip time
                    }
                    last[0] = now;
                }
                return Math.max(now, last[1]);
            }
        };
    }

    static Config parse(String[] args, Map<String, String> env) {
        String manifest = env.get("EXIT_APP_MANIFEST");
        String l1 = env.get("EXIT_APP_L1");
        String projectId = env.get("EXIT_APP_L1_PROJECT_ID");
        List<String> nodes = new ArrayList<>();
        if (env.get("EXIT_APP_NODES") != null && !env.get("EXIT_APP_NODES").isBlank()) {
            nodes.addAll(Arrays.stream(env.get("EXIT_APP_NODES").split(",")).map(String::trim)
                    .filter(n -> !n.isEmpty()).toList());
        }
        int port = integer(env.getOrDefault("EXIT_APP_PORT", "8787"), "port");
        String bind = env.getOrDefault("EXIT_APP_BIND", "127.0.0.1");
        int concurrency = integer(env.getOrDefault("EXIT_APP_CONCURRENCY", "4"), "concurrency");
        int steps = integer(env.getOrDefault("EXIT_APP_SHARD_MAX_STEPS", "100000"), "shard-max-steps");
        int scan = integer(env.getOrDefault("EXIT_APP_CLAIM_SCAN_LIMIT", "256"), "claim-scan-limit");
        String ui = env.getOrDefault("EXIT_APP_UI", "true");
        String uiConfig = env.get("EXIT_APP_UI_CONFIG");
        String published = env.get("EXIT_APP_PUBLISHED");
        List<String> stores = list(env.get("EXIT_APP_PUBLISHED_STORES"));
        List<String> gateways = list(env.get("EXIT_APP_PUBLISHED_GATEWAYS"));
        String urlPolicy = env.getOrDefault("EXIT_APP_PUBLISHED_URL_POLICY", "public-https");
        boolean flagNodes = false;
        boolean flagStores = false;
        boolean flagGateways = false;
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (i + 1 >= args.length) throw new IllegalArgumentException(flag + " needs a value");
            String value = args[++i];
            switch (flag) {
                case "--manifest" -> manifest = value;
                case "--l1" -> l1 = value;
                case "--l1-project-id" -> projectId = value;
                case "--node" -> {
                    if (!flagNodes) nodes.clear();
                    flagNodes = true;
                    nodes.add(value);
                }
                case "--port" -> port = integer(value, "port");
                case "--bind" -> bind = value;
                case "--concurrency" -> concurrency = integer(value, "concurrency");
                case "--shard-max-steps" -> steps = integer(value, "shard-max-steps");
                case "--claim-scan-limit" -> scan = integer(value, "claim-scan-limit");
                case "--ui" -> ui = value;
                case "--ui-config" -> uiConfig = value;
                case "--published" -> published = value;
                case "--published-url-policy" -> urlPolicy = value;
                case "--published-store" -> {
                    if (!flagStores) stores.clear();
                    flagStores = true;
                    stores.add(value);
                }
                case "--published-gateway" -> {
                    if (!flagGateways) gateways.clear();
                    flagGateways = true;
                    gateways.add(value);
                }
                default -> throw new IllegalArgumentException("unknown flag " + flag);
            }
        }
        if (manifest == null) throw new IllegalArgumentException("--manifest is required");
        if (l1 == null) throw new IllegalArgumentException("--l1 is required");
        for (String url : nodes) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                throw new IllegalArgumentException("--node is an http(s) URL: " + url);
            }
        }
        if (port < 0 || port > 65_535 || concurrency < 1 || steps < 1 || scan < 0) {
            throw new IllegalArgumentException("port, concurrency, shard-max-steps or claim-scan-limit out of range");
        }
        if (!ui.equals("true") && !ui.equals("false")) throw new IllegalArgumentException("--ui is true or false");
        Optional<String> publishedSpec = Optional.ofNullable(published).map(String::trim).filter(p -> !p.isEmpty());
        if (publishedSpec.isPresent() && !publishedSpec.get().equals("auto")
                && !publishedSpec.get().startsWith("file:")) {
            throw new IllegalArgumentException("--published is auto or file:<dir>");
        }
        if (publishedSpec.isEmpty() && (!stores.isEmpty() || !gateways.isEmpty())) {
            throw new IllegalArgumentException("--published-store and --published-gateway need --published");
        }
        return new Config(Path.of(manifest), l1, Optional.ofNullable(projectId).filter(p -> !p.isBlank()),
                List.copyOf(nodes), port, bind, concurrency, steps, scan, ui.equals("true"),
                Optional.ofNullable(uiConfig).filter(c -> !c.isBlank()).map(Path::of), publishedSpec,
                List.copyOf(stores), List.copyOf(gateways), PublishedStores.UrlPolicy.of(urlPolicy.trim()));
    }

    private static List<String> list(String value) {
        List<String> out = new ArrayList<>();
        if (value != null && !value.isBlank()) {
            Arrays.stream(value.split(",")).map(String::trim).filter(v -> !v.isEmpty()).forEach(out::add);
        }
        return out;
    }

    private static int integer(String value, String what) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(what + " is an integer");
        }
    }
}
