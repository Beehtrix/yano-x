package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.runtime.appchain.LargeStateHarness;
import org.yanoproject.x.framework.runtime.appchain.MpfCostCounters;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * ADR-071 M0: the live-state cost baselines, on today's code. Not a test; run through the Gradle tasks
 * {@code benchmarkAdr071T1} and {@code benchmarkAdr071T15} (see {@code adr/benchmarks/071-m0/BASELINE.md}).
 *
 * <ul>
 *   <li><b>T1</b> (run-7 reproduction, local): owner-signed USDM transfers in 1-second blocks through the production
 *       commit path on one RocksDB store, proof pruning off and every trie version and block body kept, as in run 7.
 *       Reports disk per payment, per-message cost over the run, and (with JFR) the share of block work spent in
 *       state-root computation, in Blake2b and in state reads.</li>
 *   <li><b>T15</b> (large state): the same payments after a prefill of {@code prefill} account leaves, keyed and
 *       encoded as payments exit leaves, loaded through the commit path in bulk blocks that each write one
 *       1/4096 slice of the hashed key space (so each node is written about once). Reports per-update hash count,
 *       ns per update, state and store read latency, disk, compaction and the node cache hit rate.</li>
 *   <li><b>T16</b> (ADR-071 M6, bounded growth, scaled down): the same payments in smaller blocks over many intent
 *       lifetimes, with a storage tier applied after every window as a node would (trie versions below the window
 *       and every anchored version from the latest L1-stable anchor on kept; in the {@code prune-history} tier also
 *       bodies, ids and outcome records dropped below the anchor horizon). Reports live non-entry keys, which should
 *       plateau after the first intent lifetime, live per-block entries, which grow by one per block, and the
 *       retained bytes of each column family.</li>
 * </ul>
 *
 * <p>Every mode takes a storage tier ({@code adr071.tier}: {@code archive}, the M0 behaviour and the T1/T15 default,
 * {@code prune-proofs} or {@code prune-history}); anchors are simulated every {@code adr071.anchorEvery} blocks,
 * the previous one L1-stable.</p>
 *
 * <p>The prefilled fixture is built once per size under the work directory and copied (a RocksDB checkpoint) for each
 * run, so a run never changes it.</p>
 */
public final class LiveStateCostBenchmark {
    private static final long T0 = 1_700_000_000_000L;
    /** Intents expire five minutes after their block, inside the ledger's ten-minute {@code max-intent-ttl-ms}. */
    private static final long INTENT_TTL_MS = 300_000;
    private static final int PREFILL_SLICES = 4096;
    private static final String PREFILL_TOPIC = "adr071.prefill";
    private static final BigInteger FUNDED = BigInteger.valueOf(1_000_000_000L);

    private LiveStateCostBenchmark() {
    }

    record Config(String mode, Path workDir, long prefill, int payments, int blockMessages, int threads, int window,
                  boolean jfr, Path report, String nodeCacheBytes, String commit, String tier, long retain,
                  long keepBlocks, long anchorEvery, boolean liveKeys) {
        static Config fromProperties() {
            String mode = System.getProperty("adr071.mode", "t1");
            boolean t1 = "t1".equals(mode);
            boolean t16 = "t16".equals(mode);
            if (!t1 && !t16 && !"t15".equals(mode)) {
                throw new IllegalArgumentException("adr071.mode must be t1, t15 or t16");
            }
            Path work = Path.of(System.getProperty("adr071.dir", "build/adr071")).toAbsolutePath();
            long prefill = Long.parseLong(System.getProperty("adr071.prefill", t1 || t16 ? "0" : "2000000"));
            int payments = Integer.parseInt(System.getProperty("adr071.payments",
                    t1 ? "200000" : t16 ? "300000" : "100000"));
            int block = Integer.parseInt(System.getProperty("adr071.block", t16 ? "100" : "1000"));
            int threads = Integer.parseInt(System.getProperty("adr071.threads", "8"));
            int window = Integer.parseInt(System.getProperty("adr071.window", t16 ? "150" : "20"));
            boolean jfr = Boolean.parseBoolean(System.getProperty("adr071.jfr", t1 ? "true" : "false"));
            Path report = Path.of(System.getProperty("adr071.report",
                    work.resolve(mode + "-report.json").toString())).toAbsolutePath();
            if (payments < block || payments % block != 0) {
                throw new IllegalArgumentException("adr071.payments must be a positive multiple of adr071.block");
            }
            String tier = System.getProperty("adr071.tier", t16 ? "prune-proofs" : "archive");
            if (!List.of("archive", "prune-proofs", "prune-history").contains(tier)) {
                throw new IllegalArgumentException("adr071.tier must be archive, prune-proofs or prune-history");
            }
            long retain = Long.parseLong(System.getProperty("adr071.retain", "300"));
            long keepBlocks = Long.parseLong(System.getProperty("adr071.keepBlocks", "300"));
            long anchorEvery = Long.parseLong(System.getProperty("adr071.anchorEvery", "60"));
            boolean liveKeys = Boolean.parseBoolean(System.getProperty("adr071.liveKeys", t16 ? "true" : "false"));
            if (retain < 1 || keepBlocks < 0 || anchorEvery < 1) {
                throw new IllegalArgumentException("adr071.retain and adr071.anchorEvery must be positive");
            }
            return new Config(mode, work, prefill, payments, block, threads, window, jfr, report,
                    System.getProperty("adr071.node-cache-bytes"), System.getProperty("adr071.commit", "unknown"),
                    tier, retain, keepBlocks, anchorEvery, liveKeys);
        }

        Map<String, String> settings() {
            Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
            if (nodeCacheBytes != null && !nodeCacheBytes.isBlank()) {
                settings.put("state.mpf-node-cache.max-bytes", nodeCacheBytes.trim());
            }
            return settings;
        }
    }

    public static void main(String[] arguments) throws Exception {
        Config config = Config.fromProperties();
        Files.createDirectories(config.workDir());
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("test", "ADR-071 " + config.mode().toUpperCase(java.util.Locale.ROOT));
        report.put("commit", config.commit());
        report.put("startedAt", Instant.now().toString());
        report.put("machine", machine());
        report.put("config", Map.of("prefill", config.prefill(), "payments", config.payments(),
                "messagesPerBlock", config.blockMessages(), "threads", config.threads(),
                "blockIntervalMs", 1000, "intentTtlMs", INTENT_TTL_MS, "window", config.window(),
                "jfr", config.jfr(), "nodeCacheBytes", config.nodeCacheBytes() == null ? "default"
                        : config.nodeCacheBytes()));
        report.put("storage", Map.of("tier", config.tier(), "retainHeights", config.retain(),
                "keepBlocks", config.keepBlocks(), "anchorEvery", config.anchorEvery()));

        int wallets = 2 * config.blockMessages() + 1;
        Path fixture = config.workDir().resolve("fixture-prefill-" + config.prefill() + "-wallets-" + wallets);
        report.put("fixture", fixture(config, fixture, wallets));

        Path run = config.workDir().resolve("run-" + config.mode());
        deleteTree(run);
        LargeStateHarness.checkpoint(fixture.resolve("store"), run, PaymentsHarness.CHAIN, config.settings(),
                maxBlock(wallets));
        report.put("payments", payments(config, run, wallets));
        report.put("finishedAt", Instant.now().toString());

        Files.createDirectories(config.report().getParent());
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(config.report().toFile(), report);
        System.out.println("report: " + config.report());
        deleteTree(run);
    }

    /** A block holds every wallet's registration, or the gateway readiness facts. */
    private static int maxBlock(int wallets) {
        return Math.max(wallets, OpenVaultFixture.READY_MESSAGES);
    }

    /** Builds the fixture once: gateway readiness, wallet registration and funding, then the prefill slices. */
    private static Map<String, Object> fixture(Config config, Path fixture, int wallets) throws IOException {
        Path complete = fixture.resolve("ADR071-FIXTURE.json");
        ObjectMapper json = new ObjectMapper();
        if (Files.exists(complete)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> built = json.readValue(complete.toFile(), Map.class);
            built.put("reused", true);
            System.out.println("fixture reused: " + fixture);
            return built;
        }
        deleteTree(fixture);
        Files.createDirectories(fixture);
        long started = System.nanoTime();
        Map<String, Object> built = new LinkedHashMap<>();
        try (LargeStateHarness harness = LargeStateHarness.open(fixture.resolve("store"), PaymentsHarness.CHAIN,
                config.settings(), config.threads(), maxBlock(wallets))) {
            AppStateMachine payments = harness.machine(new AssetPaymentsIngressConformanceTest.StableChainProvider());
            // ADR-065/066 gateway readiness: the exit thread, shard bootstraps and an anchor carrying the chain's one
            // member; without them deposits are not credited.
            harness.apply(payments, OpenVaultFixture.readinessFacts(PaymentsHarness.settings(),
                            List.of(harness.memberKey()), 1).stream()
                    .map(fact -> new StateMachineConformance.CorpusMessage(fact.topic(), fact.encode())).toList(),
                    time(harness));
            List<TestWallet> all = wallets(wallets);
            List<StateMachineConformance.CorpusMessage> registrations = new ArrayList<>();
            int nonce = 0;
            for (TestWallet wallet : all) {
                registrations.add(intent(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT,
                        ++nonce, T0 + INTENT_TTL_MS));
            }
            harness.apply(payments, registrations, time(harness));
            harness.apply(payments, Arrays.stream(new AssetPaymentsStateMachineTest().l1(all.stream()
                            .map(wallet -> AssetPaymentsStateMachineTest.output(PaymentsHarness.USDM_ADDRESS, wallet,
                                    AssetPaymentsStateMachineTest.lovelace(1_500_000),
                                    AssetPaymentsStateMachineTest.token(PaymentsHarness.USDM, FUNDED.longValue())))
                            .toArray(com.bloxbean.cardano.yaci.core.model.TransactionOutput[]::new)))
                    .map(deposit -> new StateMachineConformance.CorpusMessage(deposit.topic(), deposit.body()))
                    .toList(), time(harness));
            if (balance(harness, all.get(0)).compareTo(FUNDED) != 0) {
                throw new IllegalStateException("the fixture's wallets were not funded");
            }
            built.put("nonce", nonce);
            if (config.prefill() > 0) {
                built.put("prefillSeconds", prefill(harness, config.prefill(), fixture));
            }
            LargeStateHarness.Reading reading = harness.read();
            built.put("height", reading.height());
            built.put("stateRoot", java.util.HexFormat.of().formatHex(harness.stateRoot()));
            built.put("diskBytes", reading.diskBytes());
            built.put("mpfSstBytes", reading.mpfSstBytes());
        }
        built.put("prefill", config.prefill());
        built.put("wallets", wallets);
        built.put("buildSeconds", (System.nanoTime() - started) / 1e9);
        built.put("reused", false);
        json.writeValue(complete.toFile(), built);
        return built;
    }

    /**
     * Writes {@code count} account leaves in {@value #PREFILL_SLICES} blocks, one per 12-bit prefix of the hashed key:
     * a first pass sorts the leaf indices into 256 files by the first byte of their trie path; each file is then
     * split by the next nibble in memory. A block's writes then share only the trie's top three levels with any other
     * block, so the store holds about one copy of each node.
     */
    private static double prefill(LargeStateHarness harness, long count, Path fixture) throws IOException {
        long started = System.nanoTime();
        Path buckets = fixture.resolve("prefill-buckets");
        Files.createDirectories(buckets);
        DataOutputStream[] out = new DataOutputStream[256];
        for (int i = 0; i < 256; i++) {
            out[i] = new DataOutputStream(new BufferedOutputStream(
                    Files.newOutputStream(buckets.resolve(Integer.toString(i))), 1 << 16));
        }
        for (long index = 0; index < count; index++) {
            out[Blake2bUtil.blake2bHash256(leafKey(index))[0] & 0xFF].writeLong(index);
        }
        for (DataOutputStream stream : out) {
            stream.close();
        }
        System.out.printf("prefill: %,d leaves sorted into 256 files in %.1f s%n", count,
                (System.nanoTime() - started) / 1e9);
        List<List<Long>> slice = new ArrayList<>(16);
        for (int i = 0; i < 16; i++) {
            slice.add(new ArrayList<>());
        }
        PrefillMachine machine = new PrefillMachine(slice);
        long written = 0;
        for (int first = 0; first < 256; first++) {
            slice.forEach(List::clear);
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                    Files.newInputStream(buckets.resolve(Integer.toString(first))), 1 << 16))) {
                while (true) {
                    long index;
                    try {
                        index = in.readLong();
                    } catch (EOFException end) {
                        break;
                    }
                    slice.get((Blake2bUtil.blake2bHash256(leafKey(index))[1] & 0xF0) >>> 4).add(index);
                }
            }
            for (int nibble = 0; nibble < 16; nibble++) {
                if (slice.get(nibble).isEmpty()) {
                    continue;
                }
                written += slice.get(nibble).size();
                harness.apply(machine, List.of(new StateMachineConformance.CorpusMessage(PREFILL_TOPIC,
                        ByteBuffer.allocate(4).putInt(nibble).array())), time(harness));
            }
            if (first % 16 == 15) {
                System.out.printf("prefill: %,d of %,d leaves, %.1f s%n", written, count,
                        (System.nanoTime() - started) / 1e9);
            }
        }
        deleteTree(buckets);
        if (written != count) {
            throw new IllegalStateException("prefill wrote " + written + " of " + count + " leaves");
        }
        return (System.nanoTime() - started) / 1e9;
    }

    /** A payments exit leaf of a synthetic account: the key and value shape of a funded payments account. */
    static byte[] leafKey(long index) {
        return PaymentsHarness.KEYS.exitLeafKey(PaymentsHarness.USDM_VAULT, holder(index));
    }

    static byte[] leafValue(long index) {
        return new ExitLeafV1(holder(index), PaymentsHarness.USDM_VAULT, FUNDED.add(BigInteger.valueOf(index % 997)),
                BigInteger.valueOf(1_500_000)).encode();
    }

    private static byte[] holder(long index) {
        byte[] preimage = ("adr071-prefill-" + index).getBytes(StandardCharsets.US_ASCII);
        return Blake2bUtil.blake2bHash224(preimage);
    }

    /** Writes the leaves of the slice its message names; the harness fills the slices before each block. */
    private static final class PrefillMachine implements AppStateMachine {
        private final List<List<Long>> slices;

        private PrefillMachine(List<List<Long>> slices) {
            this.slices = slices;
        }

        @Override
        public String id() {
            return "adr071-prefill";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            context.block().messages().forEach(message -> {
                for (long index : slices.get(ByteBuffer.wrap(message.getBody()).getInt())) {
                    writer.put(leafKey(index), leafValue(index));
                }
            });
        }
    }

    /** The payment blocks on a copy of the fixture, read every {@code window} blocks. */
    private static Map<String, Object> payments(Config config, Path run, int walletCount) throws Exception {
        List<TestWallet> wallets = wallets(walletCount);
        int perBlock = config.blockMessages();
        int blocks = config.payments() / perBlock;
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        JfrSplit.Session jfr = config.jfr() ? JfrSplit.start() : null;
        try (LargeStateHarness harness = LargeStateHarness.open(run, PaymentsHarness.CHAIN, config.settings(),
                config.threads(), maxBlock(walletCount))) {
            AppStateMachine payments = harness.machine(new AssetPaymentsIngressConformanceTest.StableChainProvider());
            LargeStateHarness.Reading start = harness.read();
            LargeStateHarness.Reading previous = start;
            int nonce = 1_000_000;
            long applyNanos = 0;
            long windowNanos = 0;
            long totalPruneNanos = 0;
            for (int block = 0; block < blocks; block++) {
                long timestamp = time(harness);
                List<StateMachineConformance.CorpusMessage> messages = new ArrayList<>(perBlock);
                for (int i = 0; i < perBlock; i++) {
                    TestWallet to = wallets.get(perBlock + (i + block) % perBlock);
                    messages.add(intent(wallets.get(i), AssetPaymentsContract.TRANSFER,
                            new PaymentsBodies.Transfer(PaymentsHarness.USDM, to.accountId(), BigInteger.ONE)
                                    .encode(), ++nonce, timestamp + INTENT_TTL_MS));
                }
                long started = System.nanoTime();
                harness.apply(payments, messages, timestamp);
                long elapsed = System.nanoTime() - started;
                applyNanos += elapsed;
                windowNanos += elapsed;
                if ((block + 1) % config.window() == 0 || block == blocks - 1) {
                    long pruneStarted = System.nanoTime();
                    Map<String, Object> pruned = applyTier(config, harness);
                    long pruneNanos = System.nanoTime() - pruneStarted;
                    totalPruneNanos += pruneNanos;
                    LargeStateHarness.Reading now = harness.read();
                    long windowPayments = (long) perBlock * (now.height() - previous.height());
                    Map<String, Object> row = row(now, previous, windowNanos, windowPayments,
                            (long) perBlock * (block + 1));
                    row.put("pruneMs", pruneNanos / 1e6);
                    row.putAll(pruned);
                    row.put("columnFamilyBytes", harness.columnFamilyBytes());
                    if (config.liveKeys()) {
                        LargeStateHarness.LiveKeys live = harness.liveKeys();
                        row.put("liveEntries", live.entries());
                        row.put("liveNonEntryKeys", live.others());
                        System.out.printf("height %d: live non-entry keys %d, entries %d, prune %.1f ms%n",
                                now.height(), live.others(), live.entries(), pruneNanos / 1e6);
                    }
                    rows.add(row);
                    System.out.printf("height %d: %.3f ms/payment, %.1f hashes/update, %.0f ns/update,"
                                    + " %.0f ns/state read, hit rate %.3f, disk %.1f MB%n", now.height(),
                            windowNanos / 1e6 / windowPayments, now.cost().minus(previous.cost()).hashesPerUpdate(),
                            now.cost().minus(previous.cost()).nanosPerUpdate(),
                            now.cost().minus(previous.cost()).nanosPerStateRead(), hitRate(now, previous),
                            now.diskBytes() / 1e6);
                    previous = now;
                    windowNanos = 0;
                }
            }
            BigInteger received = balance(harness, wallets.get(perBlock)).subtract(FUNDED);
            if (received.signum() <= 0) {
                throw new IllegalStateException("no payment was accepted");
            }
            LargeStateHarness.Reading end = harness.read();
            MpfCostCounters.Snapshot cost = end.cost().minus(start.cost());
            result.put("blocks", blocks);
            result.put("paymentsReceivedByFirstRecipient", received);
            result.put("msPerPayment", applyNanos / 1e6 / config.payments());
            result.put("msPerPaymentFirstWindow", rows.getFirst().get("msPerPayment"));
            result.put("msPerPaymentLastWindow", rows.getLast().get("msPerPayment"));
            result.put("diskBytesStart", start.diskBytes());
            result.put("diskBytesEnd", end.diskBytes());
            result.put("diskBytesPerPayment", (double) (end.diskBytes() - start.diskBytes()) / config.payments());
            result.put("mpfSstBytesPerPayment",
                    (double) (end.mpfSstBytes() - start.mpfSstBytes()) / config.payments());
            result.put("mpfUpdatesPerPayment", (double) cost.updates() / config.payments());
            result.put("hashesPerUpdate", cost.hashesPerUpdate());
            result.put("nsPerUpdate", cost.nanosPerUpdate());
            result.put("nsPerStateRead", cost.nanosPerStateRead());
            result.put("nsPerStoreRead", storeRead(end, start));
            result.put("nodeCacheHitRate", hitRate(end, start));
            result.put("mpfCompactionWriteGb", end.mpfCompactionWriteGb() - start.mpfCompactionWriteGb());
            result.put("mpfCompactionReadGb", end.mpfCompactionReadGb() - start.mpfCompactionReadGb());
            result.put("pendingCompactionBytesEnd", end.pendingCompactionBytes());
            result.put("pruneMsTotal", totalPruneNanos / 1e6);
            result.put("pruneMsPerBlock", totalPruneNanos / 1e6 / blocks);
            result.put("oldestProvableHeight", harness.oldestProvableHeight());
            result.put("columnFamilyBytesEnd", harness.columnFamilyBytes());
            if (config.liveKeys()) {
                result.put("growth", growth(rows, start.height(), INTENT_TTL_MS / 1_000));
            }
            result.put("rows", rows);
        }
        if (jfr != null) {
            result.put("jfr", jfr.stopAndSplit(config.workDir().resolve(config.mode() + ".jfr")));
        }
        return result;
    }

    /**
     * One pass of the storage tier, as the node's schedules would run it: anchors every {@code anchorEvery} blocks,
     * the previous one L1-stable; trie versions below the window, keeping every anchored version from the stable
     * anchor on; in {@code prune-history} also bodies, ids and outcome records through the anchor minus
     * {@code keepBlocks}.
     */
    private static Map<String, Object> applyTier(Config config, LargeStateHarness harness) {
        // ADR-076 D1: every tier prunes trie versions below the window; only prune-history also drops block data.
        Map<String, Object> pass = new LinkedHashMap<>();
        long tip = harness.tipHeight();
        long anchored = tip / config.anchorEvery() * config.anchorEvery();
        long stable = Math.max(0, anchored - config.anchorEvery());
        List<Long> pins = new ArrayList<>();
        for (long height = Math.max(config.anchorEvery(), stable); height <= anchored; height += config.anchorEvery()) {
            pins.add(height);
        }
        long retainFrom = Math.max(0, tip - config.retain() + 1);
        if (retainFrom > 1) {
            pass.put("trieNodesDeleted", harness.pruneTrieVersions(retainFrom,
                    pins.stream().mapToLong(Long::longValue).toArray()));
        }
        long horizon = anchored - config.keepBlocks();
        if (horizon > 0 && "prune-history".equals(config.tier())) {
            pass.put("bodiesPruned", harness.pruneBodies(horizon));
            pass.put("historyPruned", harness.pruneHistory(horizon));
        }
        pass.put("pinnedHeights", pins);
        return pass;
    }

    /**
     * I7 over the run: live non-entry keys after the first intent lifetime (plus one window) against the end, and the
     * entries against the blocks applied.
     */
    private static Map<String, Object> growth(List<Map<String, Object>> rows, long startHeight, long ttlBlocks) {
        Map<String, Object> growth = new LinkedHashMap<>();
        Map<String, Object> last = rows.getLast();
        long lastHeight = ((Number) last.get("height")).longValue();
        long firstEntries = ((Number) rows.getFirst().get("liveEntries")).longValue()
                - (((Number) rows.getFirst().get("height")).longValue() - startHeight);
        long settledMax = 0;
        long settledMin = Long.MAX_VALUE;
        Long settledAt = null;
        for (Map<String, Object> row : rows) {
            long height = ((Number) row.get("height")).longValue();
            if (height - startHeight >= 2 * ttlBlocks) {
                long others = ((Number) row.get("liveNonEntryKeys")).longValue();
                if (settledAt == null) {
                    settledAt = height;
                }
                settledMax = Math.max(settledMax, others);
                settledMin = Math.min(settledMin, others);
            }
        }
        growth.put("entriesBeforeRun", firstEntries);
        growth.put("entriesEnd", ((Number) last.get("liveEntries")).longValue());
        growth.put("entriesGrowOnePerBlock",
                ((Number) last.get("liveEntries")).longValue() - firstEntries == lastHeight - startHeight);
        growth.put("nonEntryKeysEnd", ((Number) last.get("liveNonEntryKeys")).longValue());
        if (settledAt != null) {
            growth.put("settledFromHeight", settledAt);
            growth.put("nonEntryKeysSettledMin", settledMin);
            growth.put("nonEntryKeysSettledMax", settledMax);
            growth.put("nonEntryKeysSettledSpread", settledMax == 0 ? 0 : (double) (settledMax - settledMin) / settledMax);
        }
        return growth;
    }

    private static Map<String, Object> row(LargeStateHarness.Reading now, LargeStateHarness.Reading previous,
                                           long nanos, long payments, long total) {
        MpfCostCounters.Snapshot cost = now.cost().minus(previous.cost());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("height", now.height());
        row.put("payments", total);
        row.put("msPerPayment", nanos / 1e6 / payments);
        row.put("mpfUpdates", cost.updates());
        row.put("hashesPerUpdate", cost.hashesPerUpdate());
        row.put("nsPerUpdate", cost.nanosPerUpdate());
        row.put("flushMsPerPayment", cost.flushNanos() / 1e6 / payments);
        row.put("nsPerStateRead", cost.nanosPerStateRead());
        row.put("nsPerStoreRead", storeRead(now, previous));
        row.put("nodeCacheHitRate", hitRate(now, previous));
        row.put("diskBytes", now.diskBytes());
        row.put("mpfSstBytes", now.mpfSstBytes());
        row.put("pendingCompactionBytes", now.pendingCompactionBytes());
        row.put("runningCompactions", now.runningCompactions());
        row.put("mpfCompactionWriteGb", now.mpfCompactionWriteGb());
        return row;
    }

    private static double hitRate(LargeStateHarness.Reading now, LargeStateHarness.Reading before) {
        long hits = now.cacheHits() - before.cacheHits();
        long reads = hits + now.cacheMisses() - before.cacheMisses();
        return reads == 0 ? 0 : (double) hits / reads;
    }

    private static double storeRead(LargeStateHarness.Reading now, LargeStateHarness.Reading before) {
        long misses = now.cacheMisses() - before.cacheMisses();
        return misses == 0 ? 0 : (double) (now.cacheMissNanos() - before.cacheMissNanos()) / misses;
    }

    private static StateMachineConformance.CorpusMessage intent(TestWallet wallet, String action, byte[] body,
                                                                int nonce, long notAfterMs) {
        IntentEnvelopeV1 envelope = PaymentsHarness.envelope(wallet.accountId(), action,
                new IntentEnvelopeV1.Owner(), nonce, notAfterMs, body);
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                PaymentsHarness.owner(wallet, envelope).encode());
    }

    /** One-second blocks. */
    private static long time(LargeStateHarness harness) {
        return T0 + (harness.tipHeight() + 1) * 1_000;
    }

    private static List<TestWallet> wallets(int count) {
        List<TestWallet> wallets = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            wallets.add(AssetPaymentsExecutorBenchmark.wallet(i));
        }
        return wallets;
    }

    private static BigInteger balance(LargeStateHarness harness, TestWallet wallet) {
        return harness.get(PaymentsHarness.KEYS.exitLeafKey(PaymentsHarness.USDM_VAULT, wallet.accountId()))
                .map(leaf -> ExitLeafV1.decode(leaf).amount()).orElse(BigInteger.ZERO);
    }

    private static Map<String, Object> machine() {
        Map<String, Object> machine = new LinkedHashMap<>();
        machine.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                + System.getProperty("os.arch"));
        machine.put("cpus", Runtime.getRuntime().availableProcessors());
        machine.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        machine.put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        machine.put("jvmArguments", ManagementFactory.getRuntimeMXBean().getInputArguments());
        return machine;
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
