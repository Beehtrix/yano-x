package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Three engines over an in-memory network that delivers every broadcast to the other two, unless a rule drops, holds
 * or delays it. A (sorted first) is the fixed view-0 proposer, so B leads view 1 and C view 2. Each member's plugin
 * settings and config can differ.
 *
 * <p>Every signed send is recorded with the signer's durable tip at that moment, the state machine counts concurrent
 * executions per member, and every native write batch is tracked, so a test can require that all are closed.</p>
 */
final class EngineCluster implements AutoCloseable {
    static final String CHAIN = "engine-cluster";
    static final int A = 0;
    static final int B = 1;
    static final int C = 2;

    /** One signed send, with the signer's durable tip and tip hash when it sent it. */
    record Sent(int from, AppMessage envelope, long tipAtSend, byte[] tipHashAtSend, long nanos) {
    }

    @FunctionalInterface
    interface Route {
        boolean test(int from, int to, AppMessage envelope);
    }

    final Path directory;
    final List<AppMessageSigner> signers = new ArrayList<>();
    final List<AppLedgerStore> ledgers = new ArrayList<>(Arrays.asList(null, null, null));
    final AppChainEngine[] engines = new AppChainEngine[3];
    final AppMsgPool[] pools = new AppMsgPool[3];
    final Machine[] machines = new Machine[3];
    final List<Sent> sent = new CopyOnWriteArrayList<>();
    final Set<String> members;
    final List<Map<String, String>> settings = new ArrayList<>(List.of(new HashMap<>(), new HashMap<>(),
            new HashMap<>()));
    final AtomicLong sequence = new AtomicLong(1_000);
    /** Members whose system-work probe reports pending work. */
    final Set<Integer> systemWorkPending = ConcurrentHashMap.newKeySet();
    /** Every native write batch the engines created, per member, in creation order. */
    final List<List<WriteBatch>> batches = List.of(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
            new CopyOnWriteArrayList<>());
    /** Envelopes a member relayed as they were (a stored envelope re-sent, never newly signed), per member. */
    final List<List<AppMessage>> relayed = List.of(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
            new CopyOnWriteArrayList<>());
    volatile Route dropRule = (from, to, envelope) -> false;
    /** Deliveries held back while this is true for them; {@link #releaseHeld()} delivers them in order. */
    volatile Route holdRule = (from, to, envelope) -> false;
    final List<Runnable> held = new CopyOnWriteArrayList<>();
    /** Every delivery is delayed by this much (in order, on one delivery thread), like a network hop; 0 = at once. */
    volatile long deliveryDelayMs;
    private final ScheduledExecutorService delivery = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "engine-cluster-delivery");
        thread.setDaemon(true);
        return thread;
    });
    volatile Consumer<Sent> onSend = ignored -> { };
    long roundTimeoutMs = 10_000;
    long blockIntervalMs = 2_000;
    int maxBlockMessages = 10;
    int threshold = 2;
    UnaryOperator<AppChainConfig.Builder> configCustomizer = builder -> builder;
    /** Per member, after {@link #configCustomizer} (a test can give one member other block bounds). */
    BiFunction<Integer, AppChainConfig.Builder, AppChainConfig.Builder> memberConfig = (member, builder) -> builder;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "engine-cluster-ticker");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean ticking = new AtomicBoolean();
    long blockMaxBytes;

    EngineCluster(Path directory) {
        this.directory = directory;
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream().sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex()))
                .toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            machines[member] = new Machine();
        }
    }

    /** Sets {@code key=value} on {@code on} (all three when none are named). */
    EngineCluster set(String key, String value, int... on) {
        for (int member : on.length == 0 ? new int[]{A, B, C} : on) {
            settings.get(member).put(key, value);
        }
        return this;
    }

    void start() {
        for (int member = 0; member < 3; member++) {
            openLedger(member);
            createEngine(member);
        }
    }

    void openLedger(int member) {
        ledgers.set(member, new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class),
                TestStateCommitments.MPF));
    }

    void createEngine(int member) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = memberConfig.apply(member, configCustomizer.apply(AppChainConfig.builder(CHAIN)
                        .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                        .memberKeysHex(members)
                        .proposerKeyHex(signers.get(A).publicKeyHex())
                        .threshold(threshold)
                        .blockIntervalMs(blockIntervalMs)
                        .pluginSettings(new HashMap<>(settings.get(member)))
                        .stateCommitmentIdentity(TestStateCommitments.MPF)))
                .build();
        blockMaxBytes = Math.max(blockMaxBytes, config.blockMaxBytes());
        pools[member] = new AppMsgPool(1_000);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], machines[member], self,
                new MemberGroup(members, threshold), new FixedMode(), roundTimeoutMs, maxBlockMessages,
                config.blockMaxBytes(), (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    sent(member, envelope);
                    return envelope;
                }, mock(Logger.class), () -> {
                    WriteBatch batch = new WriteBatch();
                    batches.get(member).add(batch);
                    return batch;
                });
        engines[member].setSystemWorkProbe(() -> systemWorkPending.contains(member));
        engines[member].setEnvelopeRelay(envelope -> {
            relayed.get(member).add(envelope);
            deliverToOthers(member, envelope);
        });
    }

    /** Stops {@code member}'s engine (its ledger stays open). */
    void stop(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Stops {@code member} and starts a new engine on the same ledger, as a restart does. */
    void restart(int member) throws Exception {
        stop(member);
        ledgers.get(member).close();
        openLedger(member);
        createEngine(member);
    }

    /** Ticks every engine every {@code periodMs}: the fixed proposer tick and every member's pacemaker. */
    void startTicking(long periodMs) {
        if (ticking.compareAndSet(false, true)) {
            ticker.scheduleAtFixedRate(() -> {
                for (AppChainEngine engine : engines) {
                    try {
                        engine.proposeTick();
                    } catch (RuntimeException ignored) {
                        // a stopped engine
                    }
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }
    }

    private void sent(int from, AppMessage envelope) {
        AppLedgerStore ledger = ledgers.get(from);
        Sent record = new Sent(from, envelope, ledger.tipHeight(), ledger.tipHash(), System.nanoTime());
        sent.add(record);
        onSend.accept(record);
        deliverToOthers(from, envelope);
    }

    private void deliverToOthers(int from, AppMessage envelope) {
        for (int to = 0; to < 3; to++) {
            if (to == from || dropRule.test(from, to, envelope)) {
                continue;
            }
            int receiver = to;
            if (holdRule.test(from, to, envelope)) {
                held.add(() -> engines[receiver].onConsensusMessage(envelope)); // the engine running at the release
                continue;
            }
            long delay = deliveryDelayMs;
            if (delay > 0) {
                delivery.schedule(() -> {
                    if (!dropRule.test(from, receiver, envelope)) {
                        engines[receiver].onConsensusMessage(envelope);
                    }
                }, delay, TimeUnit.MILLISECONDS);
                continue;
            }
            engines[receiver].onConsensusMessage(envelope);
        }
    }

    void releaseHeld() {
        List<Runnable> pending = new ArrayList<>(held);
        held.clear();
        pending.forEach(Runnable::run);
    }

    /**
     * The expiry of every message {@link #fill} makes, fixed per cluster: a message's id covers its expiry, so the
     * same index is always the same message, also when a pool is refilled after a restart.
     */
    private final long fillExpiresAt = System.currentTimeMillis() / 1_000 + 600;

    /** Adds {@code count} messages from A to every member's pool, numbered from {@code first}. */
    void fill(int first, int count) {
        for (int index = first; index < first + count; index++) {
            AppMessage message = signed(signers.get(A), "orders", ("m" + index).getBytes(StandardCharsets.UTF_8),
                    index, fillExpiresAt);
            for (AppMsgPool pool : pools) {
                pool.add(message);
            }
        }
    }

    /**
     * The sends from index {@code from} on, as a snapshot. The engines keep appending to {@link #sent} on their own
     * threads, so a live sub-list view of it throws {@link java.util.ConcurrentModificationException} once one does.
     */
    List<Sent> sentSince(int from) {
        List<Sent> snapshot = List.copyOf(sent);
        return snapshot.subList(Math.min(from, snapshot.size()), snapshot.size());
    }

    long heightOf(AppMessage envelope) {
        return switch (envelope.getTopic()) {
            case ConsensusCodec.TOPIC_PROPOSE ->
                    AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes).height();
            case ConsensusCodec.TOPIC_PROPOSE_COMPACT ->
                    CompactProposalCodec.decode(envelope.getBody(), blockMaxBytes).header().height();
            case ConsensusCodec.TOPIC_NEED_FULL -> CompactProposalCodec.decodeNeedFull(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.decodeVote(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_CERT -> ConsensusCodec.decodeCertNotice(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_TIMEOUT -> CertifiedConsensusCodec.decodeTimeout(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_PREPARED -> CertifiedConsensusCodec.decodeQc(envelope.getBody()).height();
            default -> -1;
        };
    }

    /** The block (full) or its header (compact, ADR-070) a fresh proposal envelope carries. */
    AppBlock proposedHeader(AppMessage envelope) {
        return ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())
                ? CompactProposalCodec.decode(envelope.getBody(), blockMaxBytes).header()
                : AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes);
    }

    /** A fresh proposal: full or compact (ADR-070). */
    boolean isFreshProposal(AppMessage envelope) {
        return ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic());
    }

    /** The fresh proposals {@code member} sent, as blocks (full) or headers (compact), in send order. */
    List<AppBlock> proposals(int member) {
        return sent.stream().filter(record -> record.from() == member && isFreshProposal(record.envelope()))
                .map(record -> proposedHeader(record.envelope()))
                .toList();
    }

    long currentView(int member) {
        return (Long) engines[member].sequencerStatus().get("currentView");
    }

    void awaitAll(String what, long height) throws InterruptedException {
        await(what, () -> Arrays.stream(engines).allMatch(engine -> engine.tipHeight() >= height));
    }

    /**
     * Every member holds the same chain, block for block, and the same state root, once the work drained: every pool
     * is empty and every tip is equal.
     */
    void sameChain() throws InterruptedException {
        await("the cluster drains its pools and agrees on a tip", 30_000, () -> {
            long first = engines[A].tipHeight();
            return Arrays.stream(pools).allMatch(pool -> pool.size() == 0)
                    && Arrays.stream(engines).allMatch(engine -> engine.tipHeight() == first);
        });
        long tip = ledgers.get(A).tipHeight();
        for (int member = 1; member < 3; member++) {
            assertThat(ledgers.get(member).tipHeight()).as("tip of %d", member).isEqualTo(tip);
            assertThat(ledgers.get(member).tipHash()).as("tip hash of %d", member).isEqualTo(ledgers.get(A).tipHash());
            assertThat(ledgers.get(member).stateRoot()).isEqualTo(ledgers.get(A).stateRoot());
            for (long height = 1; height <= tip; height++) {
                assertThat(AppBlockCodec.blockHash(ledgers.get(member).block(height).orElseThrow()))
                        .isEqualTo(AppBlockCodec.blockHash(ledgers.get(A).block(height).orElseThrow()));
            }
        }
    }

    /**
     * Every prepare, commit and timeout for height {@code h} was signed while the signer's durable tip was
     * {@code h - 1}, and every fresh proposal at {@code h} was sent on the signer's tip as its parent.
     */
    void assertVotesAttestCommittedParents() {
        for (Sent record : sent) {
            String topic = record.envelope().getTopic();
            if (ConsensusCodec.TOPIC_PREPARE.equals(topic) || ConsensusCodec.TOPIC_COMMIT.equals(topic)
                    || ConsensusCodec.TOPIC_TIMEOUT.equals(topic)) {
                assertThat(record.tipAtSend()).as("%s from %d at height %d", topic, record.from(),
                        heightOf(record.envelope())).isEqualTo(heightOf(record.envelope()) - 1);
            } else if (ConsensusCodec.TOPIC_PROPOSE.equals(topic)
                    || ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(topic)) {
                AppBlock block = proposedHeader(record.envelope());
                assertThat(record.tipAtSend()).as("proposal from %d at height %d", record.from(), block.height())
                        .isEqualTo(block.height() - 1);
                assertThat(block.prevHash()).isEqualTo(record.tipHashAtSend());
            }
        }
    }

    /** Every prepare at {@code (height, view)} that {@code member} signed, as block hashes (hex). */
    Set<String> preparedHashes(int member, long height, long view) {
        Set<String> hashes = new HashSet<>();
        for (Sent record : sent) {
            if (record.from() == member && ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())) {
                CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(record.envelope().getBody());
                if (vote.height() == height && vote.view() == view) {
                    hashes.add(HexUtil.encodeHexString(vote.blockHash()));
                }
            }
        }
        return hashes;
    }

    /** Every native write batch any engine created is closed (after the engines stopped). */
    void assertEveryBatchClosed() {
        for (int member = 0; member < 3; member++) {
            assertThat(batches.get(member)).as("open write batches of %d", member)
                    .noneMatch(WriteBatch::isOwningHandle);
        }
    }

    /** No two state-machine executions ever overlapped on one member. */
    void assertOneExecutionAtATime() {
        for (Machine machine : machines) {
            assertThat(machine.maxConcurrent.get()).as("concurrent executions").isLessThanOrEqualTo(1);
        }
    }

    @Override
    public void close() throws Exception {
        ticker.shutdownNow();
        delivery.shutdownNow();
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
        for (AppLedgerStore ledger : ledgers) {
            if (ledger != null) {
                ledger.close();
            }
        }
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        await(what, 15_000, condition);
    }

    static void await(String what, long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(5);
        }
    }

    static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        return signed(sender, topic, body, sequence, expiresAt);
    }

    static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence, long expiresAt) {
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(sender.publicKey())
                .senderSeq(sequence)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(sender.sign(signedBody))
                .build();
    }

    static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    static int seedOf(AppMessageSigner signer) {
        for (int fill = 91; fill <= 93; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    /** Writes every ordinary message under {@code k:<body>} and counts concurrent executions. */
    static final class Machine implements AppStateMachine {
        final AtomicInteger concurrent = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();

        @Override
        public String id() {
            return "engine-cluster";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                Map<String, byte[]> writes = new LinkedHashMap<>();
                for (AppMessage message : context.messages()) {
                    if (message.getTopic() != null && !message.getTopic().startsWith("~")) {
                        String body = new String(message.getBody(), StandardCharsets.UTF_8);
                        byte[] previous = writer.get(("k:" + body).getBytes(StandardCharsets.UTF_8))
                                .orElse(new byte[0]);
                        writes.put("k:" + body, (new String(previous, StandardCharsets.UTF_8) + "+"
                                + context.block().height()).getBytes(StandardCharsets.UTF_8));
                    }
                }
                writes.forEach((key, value) -> writer.put(key.getBytes(StandardCharsets.UTF_8), value));
            } finally {
                concurrent.decrementAndGet();
            }
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
    static final class FixedMode implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return false;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
