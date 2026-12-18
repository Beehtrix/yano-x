package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;
import org.yanoproject.x.framework.runtime.appchain.LargeStateHarness;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * ADR-076 T19 (the first step of M5, before any D11 code): how many bytes lever 5 leaves in RocksDB. Not a test; run
 * through the Gradle task {@code benchmarkAdr076T19} (see {@code adr/benchmarks/076-m5/T19.md}).
 *
 * <p>Owner-signed USDM transfers (CIP-30 {@code signData} by each wallet's own key, a random 16-byte intent nonce, a
 * random amount) between {@code wallets} registered and funded wallets, in blocks of {@code block} payments. Block
 * {@code k} takes senders {@code k*block .. k*block+block-1} (mod wallets) and recipients half the ring away, so every
 * wallet sends and receives again every {@code wallets / block} blocks. Each envelope is signed by the chain's member
 * key and stamped with an expiry five minutes after its block, as a node signs its own submissions. Every block goes
 * through the production commit path ({@link LargeStateHarness}: the payments state machine, {@code SystemInputKernel},
 * {@code AppLedgerStore.commitBlock}) into a RocksDB store with the production column-family options.</p>
 *
 * <p>Measured, each after a forced full compaction, as the growth over the fixture per payment: every column family
 * with full messages; again after {@code AppLedgerStore.pruneBodiesBelow} (the {@code stripBodies} stubs); and again
 * after {@code pruneHistoryBelow}, whose blocks keep only the header (D11's deferred header-only level as far as
 * {@code app_blocks} goes; that call also drops ids, indexes and outcome records, which header-only would keep). The
 * body part D11 would seal is written in the segment format (D4) from the same blocks and measured too.</p>
 *
 * <p>State history capture is on and sealed every 250 blocks (segments of 1,000 heights), so {@code app_state_changes}
 * is the queue a node holds and the sealed write records are measured. Every {@code checkpointEvery} blocks, and at
 * the end, the trie is pruned to the tip's version and every family is compacted and measured: the growth of the live
 * trie between checkpoints (the per-block entries, never deleted) is its lasting cost per payment.</p>
 */
public final class ArchiveBodySizeBenchmark {
    private static final long T0 = 1_700_000_000_000L;
    /** Intents expire five minutes after their block, inside the ledger's ten-minute {@code max-intent-ttl-ms}. */
    private static final long INTENT_TTL_MS = 300_000;
    /** Envelopes too: the node's stamp, well inside the profile's {@code max-ttl-seconds}. */
    private static final long ENVELOPE_TTL_SECONDS = 300;
    private static final BigInteger FUNDED = BigInteger.valueOf(1_000_000_000L);
    private static final int FIXTURE_CHUNK = 1_000;
    private static final long PAYMENTS_PER_YEAR = 3_000_000_000L;
    /** State history segments of 1,000 heights, sealed by height. */
    private static final long SEGMENT_HEIGHTS = 1_000;

    private ArchiveBodySizeBenchmark() {
    }

    record Config(Path dir, int wallets, int block, long payments, int threads, int generators, int pruneEvery,
                  int retain, int sampleEvery, int checkpointEvery, boolean keepStore, String commit) {
        static Config fromProperties() {
            Path dir = Path.of(System.getProperty("adr076.t19.dir", "build/adr076-t19")).toAbsolutePath();
            int wallets = Integer.parseInt(System.getProperty("adr076.t19.wallets", "1000000"));
            int block = Integer.parseInt(System.getProperty("adr076.t19.block", "1000"));
            long payments = Long.parseLong(System.getProperty("adr076.t19.payments", "10000000"));
            int threads = Integer.parseInt(System.getProperty("adr076.t19.threads", "8"));
            int generators = Integer.parseInt(System.getProperty("adr076.t19.generators", "6"));
            int pruneEvery = Integer.parseInt(System.getProperty("adr076.t19.pruneEvery", "250"));
            int retain = Integer.parseInt(System.getProperty("adr076.t19.retain", "50"));
            int sampleEvery = Integer.parseInt(System.getProperty("adr076.t19.sampleEvery", "50"));
            int checkpointEvery = Integer.parseInt(System.getProperty("adr076.t19.checkpointEvery", "2500"));
            boolean keep = Boolean.parseBoolean(System.getProperty("adr076.t19.keepStore", "false"));
            if (wallets < 2 * block + 2) {
                throw new IllegalArgumentException("need at least 2 * block + 2 wallets");
            }
            if (payments < block || payments % block != 0) {
                throw new IllegalArgumentException("payments must be a positive multiple of block");
            }
            return new Config(dir, wallets, block, payments, threads, generators, pruneEvery, retain, sampleEvery,
                    checkpointEvery, keep, System.getProperty("adr076.t19.commit", "unknown"));
        }
    }

    public static void main(String[] arguments) throws Exception {
        Config config = Config.fromProperties();
        Files.createDirectories(config.dir());
        Path store = config.dir().resolve("store");
        Path bodies = config.dir().resolve("bodies");
        deleteTree(store);
        deleteTree(bodies);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("test", "ADR-076 T19");
        report.put("commit", config.commit());
        report.put("startedAt", Instant.now().toString());
        report.put("machine", machine());
        report.put("config", Map.of("wallets", config.wallets(), "paymentsPerBlock", config.block(),
                "payments", config.payments(), "flushThreads", config.threads(), "blockIntervalMs", 1000,
                "intentTtlMs", INTENT_TTL_MS, "envelopeTtlSeconds", ENVELOPE_TTL_SECONDS,
                "trieRetainHeights", config.retain(), "triePruneEvery", config.pruneEvery()));

        long started = System.nanoTime();
        TestWallet[] wallets = new TestWallet[config.wallets()];
        IntStream.range(0, wallets.length).parallel()
                .forEach(i -> wallets[i] = AssetPaymentsExecutorBenchmark.wallet(i));
        System.out.printf("wallets: %,d keys in %.1f s%n", wallets.length, (System.nanoTime() - started) / 1e9);

        Map<String, String> settings = PaymentsHarness.settings();
        byte[] memberSeed = MessageDigest.getInstance("SHA-256")
                .digest("adr076-t19-member".getBytes(StandardCharsets.US_ASCII));
        int maxBlock = Math.max(Math.max(FIXTURE_CHUNK, depositChunk(wallets.length)), config.block());

        long fixtureHeight;
        int nonce;
        started = System.nanoTime();
        try (LargeStateHarness harness = open(store, settings, config, maxBlock, memberSeed)) {
            AppStateMachine payments = harness.machine(new AssetPaymentsIngressConformanceTest.StableChainProvider());
            nonce = fixture(harness, payments, wallets);
            fixtureHeight = harness.tipHeight();
            int checked = 0;
            for (int i = 0; i < wallets.length; i += config.sampleEvery()) {
                if (balance(harness, wallets[i]).compareTo(FUNDED) != 0) {
                    throw new IllegalStateException("wallet " + i + " was not funded");
                }
                checked++;
            }
            // The baseline: the fixture's blocks reduced to headers, its ids and outcomes dropped, so that every
            // later state's growth is the payments' alone.
            harness.pruneBodies(fixtureHeight);
            harness.pruneHistory(fixtureHeight);
            harness.pruneTrieVersions(fixtureHeight, new long[0]);
            report.put("fixture", Map.of("height", fixtureHeight, "seconds", (System.nanoTime() - started) / 1e9,
                    "fundedWalletsChecked", checked));
            System.out.printf("fixture: height %d, %d sampled wallets funded, %.1f s%n", fixtureHeight, checked,
                    (System.nanoTime() - started) / 1e9);
        }
        Map<String, LargeStateHarness.FamilyBytes> base = LargeStateHarness.compactedFamilyBytes(store);
        report.put("baseline", base);

        long[] delta = new long[wallets.length];
        long blocks = config.payments() / config.block();
        long paymentsStarted = System.nanoTime();
        long applyNanos = 0;
        long tip;
        Path history = config.dir().resolve("history");
        deleteTree(history);
        List<Map<String, Object>> checkpoints = new ArrayList<>();
        ExecutorService generators = Executors.newFixedThreadPool(config.generators());
        LargeStateHarness harness = openCapturing(store, settings, config, maxBlock, memberSeed, history);
        try {
            AppStateMachine payments = harness.machine(new AssetPaymentsIngressConformanceTest.StableChainProvider());
            ArrayDeque<Future<Block>> ahead = new ArrayDeque<>();
            long nextToGenerate = 0;
            int nonceBase = nonce;
            long windowStarted = System.nanoTime();
            long prunedBelow = fixtureHeight;
            for (long k = 0; k < blocks; k++) {
                while (nextToGenerate < blocks && ahead.size() < 2 * config.generators()) {
                    long index = nextToGenerate++;
                    long timestamp = T0 + (fixtureHeight + index + 1) * 1_000;
                    ahead.add(generators.submit(() -> block(wallets, config.block(), index, timestamp, nonceBase)));
                }
                Block next = ahead.poll().get();
                if (next.timestamp() != T0 + (harness.tipHeight() + 1) * 1_000) {
                    throw new IllegalStateException("block time out of step at height " + (harness.tipHeight() + 1));
                }
                for (int i = 0; i < next.from().length; i++) {
                    delta[next.from()[i]] -= next.amount()[i];
                    delta[next.to()[i]] += next.amount()[i];
                }
                long t = System.nanoTime();
                harness.apply(payments, next.messages(), next.timestamp());
                applyNanos += System.nanoTime() - t;
                if ((k + 1) % config.pruneEvery() == 0) {
                    long retainFrom = harness.tipHeight() - config.retain() + 1;
                    if (retainFrom > prunedBelow) {
                        harness.pruneTrieVersions(retainFrom, new long[0]);
                        prunedBelow = retainFrom;
                    }
                    harness.sealStateHistory();
                    double seconds = (System.nanoTime() - windowStarted) / 1e9;
                    System.out.printf("height %d: %,d payments, %.0f payments/s over the last %d blocks%n",
                            harness.tipHeight(), (k + 1) * config.block(),
                            config.pruneEvery() * (double) config.block() / seconds, config.pruneEvery());
                    windowStarted = System.nanoTime();
                }
                if (config.checkpointEvery() > 0 && (k + 1) % config.checkpointEvery() == 0 && k + 1 < blocks) {
                    checkpoints.add(checkpoint(harness, store, base, prunedBelow, (k + 1) * config.block()));
                    harness = openCapturing(store, settings, config, maxBlock, memberSeed, history);
                    payments = harness.machine(new AssetPaymentsIngressConformanceTest.StableChainProvider());
                    prunedBelow = harness.tipHeight();
                }
            }
            tip = harness.tipHeight();
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("fromHeight", fixtureHeight + 1);
            run.put("toHeight", tip);
            run.put("blocks", blocks);
            run.put("seconds", (System.nanoTime() - paymentsStarted) / 1e9);
            run.put("applyMsPerBlock", applyNanos / 1e6 / blocks);
            run.put("checks", checks(harness, wallets, delta, fixtureHeight + 1, tip, config.sampleEvery()));

            started = System.nanoTime();
            LargeStateHarness.BodyPart part = harness.writeBodyPart(fixtureHeight + 1, tip, bodies);
            Map<String, Object> bodyPart = new LinkedHashMap<>();
            bodyPart.put("part", part);
            bodyPart.put("seconds", (System.nanoTime() - started) / 1e9);
            bodyPart.put("messageBytesPerPayment", (double) part.messageBytes() / config.payments());
            bodyPart.put("rawBytesPerPayment", (double) part.rawBytes() / config.payments());
            bodyPart.put("bytesPerPayment", (double) part.bytes() / config.payments());
            bodyPart.put("ratio", (double) part.rawBytes() / part.bytes());
            report.put("payments", run);
            report.put("bodyPart", bodyPart);
            System.out.printf("body part: %,d records, %,d raw bytes, %,d bytes in %d chunks (%.1f B/payment)%n",
                    part.messages(), part.rawBytes(), part.bytes(), part.chunks(),
                    (double) part.bytes() / config.payments());
            // The last checkpoint is the full state: trie pruned to the tip's version, queue sealed, compacted.
            checkpoints.add(checkpoint(harness, store, base, prunedBelow, config.payments()));
            harness = null;
        } finally {
            generators.shutdownNow();
            if (harness != null) {
                harness.close();
            }
        }
        deleteTree(bodies);
        deleteTree(history);
        report.put("checkpoints", checkpoints);

        Map<String, Map<String, Object>> states = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, LargeStateHarness.FamilyBytes> fullFamilies =
                (Map<String, LargeStateHarness.FamilyBytes>) checkpoints.getLast().get("families");
        states.put("full", state(base, fullFamilies, config.payments()));
        System.out.println("full: " + states.get("full").get("perPayment"));
        try (LargeStateHarness reopened = open(store, settings, config, maxBlock, memberSeed)) {
            System.out.printf("stripped %d blocks%n", reopened.pruneBodies(tip));
        }
        states.put("stubs", state(base, LargeStateHarness.compactedFamilyBytes(store), config.payments()));
        System.out.println("stubs: " + states.get("stubs").get("perPayment"));
        try (LargeStateHarness reopened = open(store, settings, config, maxBlock, memberSeed)) {
            System.out.printf("reduced %d blocks to headers%n", reopened.pruneHistory(tip));
        }
        states.put("headers", state(base, LargeStateHarness.compactedFamilyBytes(store), config.payments()));
        System.out.println("headers: " + states.get("headers").get("perPayment"));
        report.put("states", states);
        report.put("projection", projection(states, report));
        report.put("finishedAt", Instant.now().toString());

        Path out = config.dir().resolve("t19-report.json");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out.toFile(), report);
        System.out.println("report: " + out);
        if (!config.keepStore()) {
            deleteTree(store);
        }
    }

    /** Opens the store with state history capture on (segments of 1,000 heights under {@code history}). */
    private static LargeStateHarness openCapturing(Path store, Map<String, String> settings, Config config,
                                                   int maxBlock, byte[] memberSeed, Path history) {
        LargeStateHarness harness = open(store, settings, config, maxBlock, memberSeed);
        harness.captureStateHistory(history, SEGMENT_HEIGHTS);
        return harness;
    }

    /**
     * Prunes the trie to the tip's version only (so {@code mpf_nodes} holds the live trie), seals every due segment,
     * closes the harness and measures every column family after a full compaction.
     */
    private static Map<String, Object> checkpoint(LargeStateHarness harness, Path store,
                                                  Map<String, LargeStateHarness.FamilyBytes> base, long prunedBelow,
                                                  long payments) {
        long tip = harness.tipHeight();
        if (tip > prunedBelow) {
            harness.pruneTrieVersions(tip, new long[0]);
        }
        LargeStateHarness.HistorySeal seal = harness.sealStateHistory();
        harness.close();
        Map<String, LargeStateHarness.FamilyBytes> families = LargeStateHarness.compactedFamilyBytes(store);
        Map<String, Object> checkpoint = new LinkedHashMap<>();
        checkpoint.put("height", tip);
        checkpoint.put("payments", payments);
        checkpoint.put("seal", seal);
        checkpoint.put("families", families);
        Map<String, Long> grown = new java.util.TreeMap<>();
        families.forEach((family, bytes) -> grown.put(family, bytes.liveSstBytes()
                - (base.containsKey(family) ? base.get(family).liveSstBytes() : 0)));
        checkpoint.put("grownBytes", grown);
        System.out.printf("checkpoint at height %d (%,d payments): mpf_nodes +%,d, app_state_changes +%,d, "
                        + "%d segments of %d heights, write records %,d bytes%n", tip, payments,
                grown.getOrDefault("mpf_nodes", 0L), grown.getOrDefault("app_state_changes", 0L), seal.segments(),
                seal.sealedHeights(), seal.changeBytes());
        return checkpoint;
    }

    private static LargeStateHarness open(Path store, Map<String, String> settings, Config config, int maxBlock,
                                          byte[] memberSeed) {
        return LargeStateHarness.openSigned(store, PaymentsHarness.CHAIN, settings, config.threads(), maxBlock,
                memberSeed, ENVELOPE_TTL_SECONDS);
    }

    /** The test's L1 tx hash is one counter byte: keep the number of deposit transactions under 200. */
    private static int depositChunk(int wallets) {
        return Math.max(FIXTURE_CHUNK, (wallets + 199) / 200);
    }

    /** Gateway readiness, then every wallet registered (owner-signed) and funded by a real L1 deposit. */
    private static int fixture(LargeStateHarness harness, AppStateMachine payments, TestWallet[] all) {
        int nonce = 0;
        // ADR-065/066: exit thread, shard bootstraps and the anchor of the chain's one member; without them deposits
        // are not credited.
        harness.apply(payments, OpenVaultFixture.readinessFacts(PaymentsHarness.settings(),
                        List.of(harness.memberKey()), 1).stream()
                .map(fact -> new StateMachineConformance.CorpusMessage(fact.topic(), fact.encode())).toList(),
                time(harness));
        SplittableRandom random = new SplittableRandom(76_019);
        for (int from = 0; from < all.length; from += FIXTURE_CHUNK) {
            List<StateMachineConformance.CorpusMessage> registrations = new ArrayList<>();
            for (int i = from; i < Math.min(all.length, from + FIXTURE_CHUNK); i++) {
                registrations.add(intent(all[i], WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT,
                        nonce(random), time(harness) + INTENT_TTL_MS));
                nonce++;
            }
            harness.apply(payments, registrations, time(harness));
        }
        AssetPaymentsStateMachineTest l1 = new AssetPaymentsStateMachineTest();
        int chunk = depositChunk(all.length);
        for (int from = 0; from < all.length; from += chunk) {
            harness.apply(payments, Arrays.stream(l1.l1(Arrays.stream(all, from, Math.min(all.length, from + chunk))
                            .map(wallet -> AssetPaymentsStateMachineTest.output(PaymentsHarness.USDM_ADDRESS,
                                    wallet, AssetPaymentsStateMachineTest.lovelace(1_500_000),
                                    AssetPaymentsStateMachineTest.token(PaymentsHarness.USDM, FUNDED.longValue())))
                            .toArray(com.bloxbean.cardano.yaci.core.model.TransactionOutput[]::new)))
                    .map(deposit -> new StateMachineConformance.CorpusMessage(deposit.topic(), deposit.body()))
                    .toList(), time(harness));
        }
        return nonce;
    }

    /** One payment block's messages and what it moves. */
    private record Block(long timestamp, List<StateMachineConformance.CorpusMessage> messages, int[] from, int[] to,
                         long[] amount) {
    }

    /** Block {@code k}: senders {@code k*P .. k*P+P-1} (mod W), recipients half the ring away, random amounts. */
    private static Block block(TestWallet[] wallets, int perBlock, long k, long timestamp, int nonceBase) {
        int w = wallets.length;
        SplittableRandom random = new SplittableRandom(0x7619L * 1_000_003L + k);
        List<StateMachineConformance.CorpusMessage> messages = new ArrayList<>(perBlock);
        int[] from = new int[perBlock];
        int[] to = new int[perBlock];
        long[] amount = new long[perBlock];
        for (int i = 0; i < perBlock; i++) {
            from[i] = (int) ((k * perBlock + i) % w);
            to[i] = (from[i] + w / 2) % w;
            // Up to 100 USDM at six decimals; a wallet sends about once per W/P blocks, far inside its funding.
            amount[i] = 1 + random.nextLong(100_000_000L);
            messages.add(intent(wallets[from[i]], AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(PaymentsHarness.USDM, wallets[to[i]].accountId(),
                            BigInteger.valueOf(amount[i])).encode(), nonce(random), timestamp + INTENT_TTL_MS));
        }
        return new Block(timestamp, messages, from, to, amount);
    }

    /** A wallet's intent nonce: 16 random bytes, as a client draws it. */
    private static byte[] nonce(SplittableRandom random) {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        return nonce;
    }

    private static StateMachineConformance.CorpusMessage intent(TestWallet wallet, String action, byte[] body,
                                                                byte[] nonce, long notAfterMs) {
        IntentEnvelopeV1 envelope = new IntentEnvelopeV1(PaymentsHarness.INTENT_DOMAIN, action, wallet.accountId(),
                new IntentEnvelopeV1.Owner(), nonce, notAfterMs, body);
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                PaymentsHarness.owner(wallet, envelope).encode());
    }

    /**
     * That the run is what it claims: sampled balances equal the funding plus every applied transfer (so every
     * payment was accepted), and every envelope of sampled heights verifies under the member key.
     */
    private static Map<String, Object> checks(LargeStateHarness harness, TestWallet[] wallets, long[] delta,
                                              long from, long to, int every) {
        int balances = 0;
        for (int i = 0; i < wallets.length; i += every) {
            BigInteger expected = FUNDED.add(BigInteger.valueOf(delta[i]));
            BigInteger actual = balance(harness, wallets[i]);
            if (actual.compareTo(expected) != 0) {
                throw new IllegalStateException("wallet " + i + " holds " + actual + ", expected " + expected);
            }
            balances++;
        }
        long envelopes = 0;
        long heights = 0;
        for (long height = from; height <= to; height += every) {
            AppBlock block = harness.block(height).orElseThrow();
            for (AppMessage message : block.messages()) {
                if (!AppMessageSigner.verifyEnvelope(message)
                        || !Arrays.equals(message.getSender(), harness.memberKey())) {
                    throw new IllegalStateException("an envelope at height " + height + " does not verify");
                }
                envelopes++;
            }
            heights++;
        }
        System.out.printf("checks: %d balances exact, %d envelopes at %d heights verified%n", balances, envelopes,
                heights);
        return Map.of("balancesExact", balances, "envelopesVerified", envelopes, "heightsVerified", heights);
    }

    /** Growth over the baseline, per column family and per payment. */
    private static Map<String, Object> state(Map<String, LargeStateHarness.FamilyBytes> base,
                                             Map<String, LargeStateHarness.FamilyBytes> now, long payments) {
        Map<String, Object> state = new LinkedHashMap<>();
        Map<String, Double> perPayment = new java.util.TreeMap<>();
        Map<String, Double> rawValuePerPayment = new java.util.TreeMap<>();
        now.forEach((family, bytes) -> {
            LargeStateHarness.FamilyBytes before = base.get(family);
            long grown = bytes.liveSstBytes() - (before == null ? 0 : before.liveSstBytes());
            long raw = bytes.rawKeyBytes() + bytes.rawValueBytes()
                    - (before == null ? 0 : before.rawKeyBytes() + before.rawValueBytes());
            if (grown != 0 || raw != 0) {
                perPayment.put(family, (double) grown / payments);
                rawValuePerPayment.put(family, (double) raw / payments);
            }
        });
        state.put("perPayment", perPayment);
        state.put("rawKeyValuePerPayment", rawValuePerPayment);
        state.put("families", now);
        return state;
    }

    /**
     * §7's rows from the measured figures. The trie is counted by its live growth per payment between the last two
     * checkpoints (each pruned to the tip's version): the per-block entries, which are never deleted, and whatever
     * else the live state gains. The trie window, the queue's unsealed tail and the E2 dedupe set are bounded (by the
     * retained heights, the segment size and the envelope TTL), so they are fixed costs, not growth per payment, and
     * are reported but left out of the slope. Write records are the sealed segments' write-record chunks.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> projection(Map<String, Map<String, Object>> states,
                                                  Map<String, Object> report) {
        Map<String, Double> full = (Map<String, Double>) states.get("full").get("perPayment");
        Map<String, Double> stubs = (Map<String, Double>) states.get("stubs").get("perPayment");
        Map<String, Double> headers = (Map<String, Double>) states.get("headers").get("perPayment");
        List<Map<String, Object>> checkpoints = (List<Map<String, Object>>) report.get("checkpoints");
        double blocksFull = full.getOrDefault("app_blocks", 0.0);
        double blocksStubs = stubs.getOrDefault("app_blocks", 0.0);
        double blocksHeaders = headers.getOrDefault("app_blocks", 0.0);
        double outcomes = full.getOrDefault("app_outcomes", 0.0);
        double indexes = full.getOrDefault("app_msgs", 0.0) + full.getOrDefault("app_query_index", 0.0);
        double other = 0;
        for (Map.Entry<String, Double> family : full.entrySet()) {
            if (!List.of("app_blocks", "app_outcomes", "app_msgs", "app_query_index", "app_envelope_dedupe_v1",
                    "mpf_nodes", "app_state_changes").contains(family.getKey())) {
                other += family.getValue();
            }
        }
        Map<String, Object> last = checkpoints.getLast();
        double trieSlope = 0;
        Map<String, Object> trie = new LinkedHashMap<>();
        if (checkpoints.size() >= 2) {
            Map<String, Object> previous = checkpoints.get(checkpoints.size() - 2);
            long grown = ((Map<String, Long>) last.get("grownBytes")).getOrDefault("mpf_nodes", 0L)
                    - ((Map<String, Long>) previous.get("grownBytes")).getOrDefault("mpf_nodes", 0L);
            long paid = (Long) last.get("payments") - (Long) previous.get("payments");
            trieSlope = (double) grown / paid;
            trie.put("slopeFromHeight", previous.get("height"));
            trie.put("slopeToHeight", last.get("height"));
            trie.put("slopeBytes", grown);
        }
        trie.put("liveGrowthPerPaymentLastInterval", trieSlope);
        trie.put("liveGrowthPerPaymentWholeRun", full.getOrDefault("mpf_nodes", 0.0));
        LargeStateHarness.HistorySeal seal = (LargeStateHarness.HistorySeal) last.get("seal");
        long block = (Long) last.get("payments") / ((Long) last.get("height")
                - (Long) ((Map<String, Object>) report.get("payments")).get("fromHeight") + 1);
        double sealedPayments = (double) seal.sealedHeights() * block;
        double writeRecords = sealedPayments == 0 ? 0 : seal.changeBytes() / sealedPayments;
        double bodyPart = (Double) ((Map<String, Object>) report.get("bodyPart")).get("bytesPerPayment");
        Map<String, Object> rows = new LinkedHashMap<>();
        Map<String, Object> components = new LinkedHashMap<>();
        components.put("appBlocksFull", blocksFull);
        components.put("appBlocksStubs", blocksStubs);
        components.put("appBlocksHeaders", blocksHeaders);
        components.put("outcomes", outcomes);
        components.put("indexes", indexes);
        components.put("otherFamilies", other);
        components.put("trie", trie);
        components.put("stateChangesQueueAtEnd", full.getOrDefault("app_state_changes", 0.0));
        components.put("dedupeAtEnd", full.getOrDefault("app_envelope_dedupe_v1", 0.0));
        components.put("bodyPart", bodyPart);
        components.put("writeRecords", writeRecords);
        components.put("writeRecordsRaw", sealedPayments == 0 ? 0 : seal.changeRawBytes() / sealedPayments);
        components.put("blockRows", sealedPayments == 0 ? 0 : seal.blockRowBytes() / sealedPayments);
        rows.put("components", components);
        double local = outcomes + indexes + other + trieSlope;
        rows.put("rocksdbFullBodies", row(blocksFull + local));
        rows.put("rocksdbLever5Stubs", row(blocksStubs + local));
        rows.put("rocksdbHeaderOnly", row(blocksHeaders + local));
        rows.put("everythingLocalNoLever5", row(blocksFull + local + writeRecords));
        rows.put("everythingLocalLever5", row(blocksStubs + bodyPart + local + writeRecords));
        return rows;
    }

    private static Map<String, Double> row(double bytesPerPayment) {
        return Map.of("bytesPerPayment", bytesPerPayment, "tbPerYear", bytesPerPayment * PAYMENTS_PER_YEAR / 1e12);
    }

    private static long time(LargeStateHarness harness) {
        return T0 + (harness.tipHeight() + 1) * 1_000;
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
