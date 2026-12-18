package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * {@code n} engines (three by default) over an in-memory network that delivers every broadcast to the others, unless
 * a rule drops, holds or delays it, or the receiver is down. A (sorted first) is the fixed proposer, so with A as the
 * sticky leader B leads view 1 and C view 2. Each member's plugin settings and config can differ. A member can be
 * stopped (it neither sends nor receives) and started again on its retained ledger.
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
    final int size;
    final List<AppLedgerStore> ledgers;
    final AppChainEngine[] engines;
    final AppMsgPool[] pools;
    final Machine[] machines;
    /** Each member's membership (governed chains append epochs to it). */
    final MemberGroup[] groups;
    /** Each member's engine logger: a mock, unless {@link #realLogs}. */
    final Logger[] loggers;
    /** Per member, the hand-back interval K its engine uses (0: the protocol constant). */
    final long[] handBackIntervals;
    /** Governed membership on every member, with A as the fixed proposer (ADR 008.3). */
    boolean governed;
    /** Members compute the real consensus context digest instead of the default zero digest. */
    boolean realContext;
    /** Each member's effective configuration, as its engine was last created with. */
    final AppChainConfig[] configs = new AppChainConfig[MAX_SIZE];
    /** Each member's sequencer mode (the fixed mode by default). */
    volatile IntFunction<SequencerMode> modes = member -> new FixedMode();
    /** Runs on every new engine, after the cluster wired it. */
    volatile BiConsumer<Integer, AppChainEngine> engineSetup = (member, engine) -> { };
    final List<Sent> sent = new CopyOnWriteArrayList<>();
    final Set<String> members;
    final List<Map<String, String>> settings = new ArrayList<>();
    final AtomicLong sequence = new AtomicLong(1_000);
    /** Members whose system-work probe reports pending work. */
    final Set<Integer> systemWorkPending = ConcurrentHashMap.newKeySet();
    /** Every native write batch the engines created, per member, in creation order. */
    final List<List<WriteBatch>> batches = new ArrayList<>();
    /** Envelopes a member relayed as they were (a stored envelope re-sent, never newly signed), per member. */
    final List<List<AppMessage>> relayed = new ArrayList<>();
    /** Members that are stopped: nothing is delivered to them and they send nothing. */
    final Set<Integer> down = ConcurrentHashMap.newKeySet();
    /** Members that run but are cut off from the network: nothing reaches them or leaves them, no catch-up. */
    final Set<Integer> isolated = ConcurrentHashMap.newKeySet();
    /** When each member committed each height (nanos), for the blocks-per-minute meter. */
    final List<Map<Long, Long>> commitNanos = new ArrayList<>();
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
    /** Engines log through SLF4J instead of a mock (for diagnosis). */
    boolean realLogs;

    EngineCluster(Path directory) {
        this(directory, 3);
    }

    /** {@code size} members, sorted by key: index 0 (A) is the fixed proposer. */
    EngineCluster(Path directory, int size) {
        if (size < 1 || size > MAX_SIZE) {
            throw new IllegalArgumentException("size must be 1.." + MAX_SIZE);
        }
        this.directory = directory;
        this.size = size;
        this.ledgers = new ArrayList<>(Arrays.asList(new AppLedgerStore[size]));
        this.engines = new AppChainEngine[size];
        this.pools = new AppMsgPool[size];
        this.machines = new Machine[size];
        this.groups = new MemberGroup[size];
        this.loggers = new Logger[size];
        this.handBackIntervals = new long[size];
        List<AppMessageSigner> created = new ArrayList<>();
        for (int member = 0; member < size; member++) {
            created.add(signer(FIRST_SEED + member));
        }
        signers.addAll(created.stream().sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex()))
                .toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < size; member++) {
            machines[member] = new Machine();
            settings.add(new HashMap<>());
            batches.add(new CopyOnWriteArrayList<>());
            relayed.add(new CopyOnWriteArrayList<>());
            commitNanos.add(new ConcurrentHashMap<>());
        }
    }

    static final int FIRST_SEED = 91;
    static final int MAX_SIZE = 16;

    /** Every member index. */
    int[] all() {
        int[] all = new int[size];
        for (int member = 0; member < size; member++) {
            all[member] = member;
        }
        return all;
    }

    /** Sets {@code key=value} on {@code on} (all members when none are named). */
    EngineCluster set(String key, String value, int... on) {
        for (int member : on.length == 0 ? all() : on) {
            settings.get(member).put(key, value);
        }
        return this;
    }

    void start() {
        for (int member = 0; member < size; member++) {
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
        groups[member] = new MemberGroup(members, threshold);
        loggers[member] = realLogs ? LoggerFactory.getLogger("engine-" + member) : mock(Logger.class);
        AppChainConfig config = config(member, UnaryOperator.identity());
        configs[member] = config;
        blockMaxBytes = Math.max(blockMaxBytes, config.blockMaxBytes());
        pools[member] = new AppMsgPool(1_000);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], machines[member], self,
                groups[member], modes.apply(member), roundTimeoutMs, maxBlockMessages,
                config.blockMaxBytes(), (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    sent(member, envelope);
                    return envelope;
                }, loggers[member], () -> {
                    WriteBatch batch = new WriteBatch();
                    batches.get(member).add(batch);
                    return batch;
                });
        engines[member].setSystemWorkProbe(() -> systemWorkPending.contains(member));
        engines[member].setEnvelopeRelay(envelope -> {
            relayed.get(member).add(envelope);
            deliverToOthers(member, envelope);
        });
        engines[member].setOnBlockFinalized((block, hash) ->
                commitNanos.get(member).putIfAbsent(block.height(), System.nanoTime()));
        if (handBackIntervals[member] > 0) {
            engines[member].setHandBackIntervalForTesting(handBackIntervals[member]);
        }
        if (realContext) {
            AppChainEngine engine = engines[member];
            engine.setConsensusContextProvider(height -> engine.configuredConsensusContextDigest(height,
                    new byte[32]));
        }
        if (governed) {
            // ADR-073 D9: the fixed proposer whose governed removal is void is the committed one.
            GovernedMembership governance = new GovernedMembership(groups[member],
                    EffectsSettings.from(config).consensusProfile(config).fixedProposer(),
                    GovernedMembership.DEFAULT_APPROVAL_WINDOW_BLOCKS, 0, mock(Logger.class));
            governance.restore(ledgers.get(member));
            engines[member].setGovernance(governance);
        }
        engineSetup.accept(member, engines[member]);
    }

    /** Every member uses hand-back interval {@code interval} (a test seam: the protocol constant is 1024). */
    EngineCluster handBackInterval(long interval) {
        Arrays.fill(handBackIntervals, interval);
        return this;
    }

    /** {@code member}'s configuration, with {@code override} applied last (a test can derive another profile). */
    AppChainConfig config(int member, UnaryOperator<AppChainConfig.Builder> override) {
        AppMessageSigner self = signers.get(member);
        return override.apply(memberConfig.apply(member, configCustomizer.apply(AppChainConfig.builder(CHAIN)
                        .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                        .memberKeysHex(members)
                        .proposerKeyHex(signers.get(A).publicKeyHex())
                        .threshold(threshold)
                        .blockIntervalMs(blockIntervalMs)
                        .pluginSettings(new HashMap<>(settings.get(member)))
                        .stateCommitmentIdentity(TestStateCommitments.MPF))))
                .build();
    }

    /** Stops {@code member}'s engine (its ledger stays open). */
    void stop(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /**
     * Takes {@code member} down as a crash does: from now on nothing is delivered to it or from it, its engine stops
     * and its ledger closes. {@link #bringUp} starts it again on that ledger.
     */
    void takeDown(int member) throws Exception {
        down.add(member);
        stop(member);
        ledgers.get(member).close();
    }

    /**
     * Starts a member that {@link #takeDown} stopped, on its retained ledger, and catches it up from {@code source}'s
     * certified blocks before it rejoins the network.
     */
    void bringUp(int member, int source) throws Exception {
        openLedger(member);
        createEngine(member);
        catchUp(member, source);
        down.remove(member);
        catchUp(member, source); // the heights that finalized while it caught up
    }

    /**
     * While running, every member that is up and behind the highest up member for more than a second and a half is
     * fed the certified blocks it lacks, as the runtime's catch-up does.
     */
    void startAutoCatchUp() {
        Map<Integer, Long> behindSince = new ConcurrentHashMap<>();
        catchUpTicker.scheduleWithFixedDelay(() -> {
            try {
                int[] up = upMembers();
                int highest = up[0];
                for (int member : up) {
                    if (engines[member].tipHeight() > engines[highest].tipHeight()) {
                        highest = member;
                    }
                }
                long top = engines[highest].tipHeight();
                for (int member : up) {
                    if (isolated.contains(member) || engines[member].tipHeight() >= top) {
                        behindSince.remove(member);
                        continue;
                    }
                    long since = behindSince.computeIfAbsent(member, ignored -> System.currentTimeMillis());
                    if (System.currentTimeMillis() - since > 1_500) {
                        feed(member, highest, engines[member].tipHeight() + 1, top);
                        behindSince.remove(member);
                    }
                }
            } catch (RuntimeException closing) {
                // a member going down or the cluster closing
            }
        }, 200, 200, TimeUnit.MILLISECONDS);
    }

    private final ScheduledExecutorService catchUpTicker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "engine-cluster-catch-up");
        thread.setDaemon(true);
        return thread;
    });

    private void feed(int member, int source, long from, long to) {
        List<byte[]> blocks = new ArrayList<>();
        for (long height = from; height <= to; height++) {
            blocks.add(AppBlockCodec.serialize(ledgers.get(source).block(height).orElseThrow()));
        }
        for (int index = 0; index < blocks.size(); index += 64) {
            engines[member].onCertifiedBlocks(blocks.subList(index, Math.min(blocks.size(), index + 64)));
        }
    }

    private final ScheduledExecutorService loader = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "engine-cluster-load");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger nextMessage = new AtomicInteger(1);
    private final AtomicBoolean loading = new AtomicBoolean();
    private volatile ScheduledFuture<?> load;

    /** Continuous load: every up member's pool is topped up to above {@code floor} messages. */
    void startLoad(int floor) {
        if (loading.compareAndSet(false, true)) {
            load = loader.scheduleAtFixedRate(() -> {
                try {
                    int lowest = Arrays.stream(upMembers()).map(member -> pools[member].size()).min().orElse(0);
                    if (lowest < floor) {
                        fill(nextMessage.getAndAdd(floor), floor);
                    }
                } catch (RuntimeException closing) {
                    // a pool replaced by a restart
                }
            }, 0, 20, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Stops the load; the pools drain as blocks commit. Returns only after any top-up already running on the loader
     * thread has finished, so no load message reaches a pool after this call.
     */
    void stopLoad() {
        if (loading.compareAndSet(true, false)) {
            load.cancel(false);
            try {
                loader.submit(() -> { }).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while stopping the load", interrupted);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                throw new IllegalStateException("the load did not stop", failure);
            }
        }
    }

    /** The next message index {@link #fillNext} uses: filled messages never repeat an index. */
    int fillNext(int count) {
        int first = nextMessage.getAndAdd(count);
        fill(first, count);
        return first;
    }

    /** Adds {@code count} new messages to the pools of {@code on} only. */
    int fillNextOnly(int count, int... on) {
        int first = nextMessage.getAndAdd(count);
        fillOnly(first, count, on);
        return first;
    }

    /** The committed block at {@code height} on {@code member}. */
    AppBlock block(int member, long height) {
        return ledgers.get(member).block(height).orElseThrow();
    }

    /** The member index whose key is {@code key}. */
    int memberOf(byte[] key) {
        String hex = HexUtil.encodeHexString(key);
        for (int member = 0; member < size; member++) {
            if (signers.get(member).publicKeyHex().equalsIgnoreCase(hex)) {
                return member;
            }
        }
        throw new IllegalArgumentException("not a member: " + hex);
    }

    /** The member that proposed (recorded in the header of) the block at {@code height}, as {@code member} holds it. */
    int proposerOf(int member, long height) {
        return memberOf(block(member, height).proposer());
    }

    /** {@code member}'s status field {@code key}. */
    Object status(int member, String key) {
        return engines[member].sequencerStatus().get(key);
    }

    /** The member index {@code member}'s status names as the leader of the open height and view. */
    int leaderOf(int member) {
        return memberOf(HexUtil.decodeHexString((String) status(member, "leader")));
    }

    /** The member index {@code member}'s status names as the sticky leader of the open height. */
    int stickyOf(int member) {
        return memberOf(HexUtil.decodeHexString((String) status(member, "stickyLeader")));
    }

    /** Feeds {@code member} every certified block {@code source} holds above {@code member}'s tip. */
    void catchUp(int member, int source) throws InterruptedException {
        long target = ledgers.get(source).tipHeight();
        long from = engines[member].tipHeight() + 1;
        List<byte[]> blocks = new ArrayList<>();
        for (long height = from; height <= target; height++) {
            blocks.add(AppBlockCodec.serialize(ledgers.get(source).block(height).orElseThrow()));
        }
        for (int index = 0; index < blocks.size(); index += 64) {
            engines[member].onCertifiedBlocks(blocks.subList(index, Math.min(blocks.size(), index + 64)));
        }
        await("member " + member + " catches up to " + target, 60_000,
                () -> engines[member].tipHeight() >= target);
    }

    /** Stops {@code member} and starts a new engine on the same ledger, as a restart does. */
    void restart(int member) throws Exception {
        stop(member);
        ledgers.get(member).close();
        openLedger(member);
        createEngine(member);
    }

    private volatile ScheduledFuture<?> ticks;

    /** Stops the ticks (propose-on-commit still runs); {@link #startTicking} starts them again. */
    void stopTicking() {
        if (ticking.compareAndSet(true, false)) {
            ticks.cancel(false);
        }
    }

    /** Ticks every engine every {@code periodMs}: the fixed proposer tick and every member's pacemaker. */
    void startTicking(long periodMs) {
        if (ticking.compareAndSet(false, true)) {
            ticks = ticker.scheduleAtFixedRate(() -> {
                for (int member = 0; member < size; member++) {
                    if (down.contains(member)) {
                        continue;
                    }
                    try {
                        engines[member].proposeTick();
                    } catch (RuntimeException ignored) {
                        // a stopped engine
                    }
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }
    }

    private void sent(int from, AppMessage envelope) {
        if (down.contains(from)) {
            return; // a stopped member's late send never leaves it
        }
        AppLedgerStore ledger = ledgers.get(from);
        Sent record = new Sent(from, envelope, ledger.tipHeight(), ledger.tipHash(), System.nanoTime());
        sent.add(record);
        onSend.accept(record);
        deliverToOthers(from, envelope);
    }

    private void deliverToOthers(int from, AppMessage envelope) {
        if (down.contains(from)) {
            return;
        }
        for (int to = 0; to < size; to++) {
            if (to == from || down.contains(to) || isolated.contains(from) || isolated.contains(to)
                    || dropRule.test(from, to, envelope)) {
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
                    if (!down.contains(receiver) && !isolated.contains(receiver)
                            && !dropRule.test(from, receiver, envelope)) {
                        engines[receiver].onConsensusMessage(envelope);
                    }
                }, delay, TimeUnit.MILLISECONDS);
                continue;
            }
            engines[receiver].onConsensusMessage(envelope);
        }
    }

    /**
     * Blocks per minute that {@code member} committed between the commits of heights {@code fromHeight} and
     * {@code toHeight}: {@code (toHeight - fromHeight)} blocks over the time between those two commits.
     */
    double blocksPerMinute(int member, long fromHeight, long toHeight) {
        Long start = commitNanos.get(member).get(fromHeight);
        Long end = commitNanos.get(member).get(toHeight);
        if (start == null || end == null || toHeight <= fromHeight) {
            throw new IllegalArgumentException("no commits recorded for " + fromHeight + ".." + toHeight);
        }
        return (toHeight - fromHeight) * 60_000_000_000.0 / Math.max(1, end - start);
    }

    /** The members that are up. */
    int[] upMembers() {
        return Arrays.stream(all()).filter(member -> !down.contains(member)).toArray();
    }

    void releaseHeld() {
        List<Runnable> pending = new ArrayList<>(held);
        held.clear();
        pending.forEach(Runnable::run);
    }

    /**
     * The expiry of every message {@link #fill} makes, fixed per cluster: a message's id covers its expiry, so the
     * same index is always the same message, also when a pool is refilled after a restart. Epoch seconds; a run
     * longer than ten minutes raises it before {@link #start}.
     */
    long fillExpiresAt = System.currentTimeMillis() / 1_000 + 600;

    /** Adds {@code count} messages from A to every member's pool, numbered from {@code first}. */
    void fill(int first, int count) {
        for (int index = first; index < first + count; index++) {
            AppMessage message = message(index);
            for (AppMsgPool pool : pools) {
                pool.add(message);
            }
        }
    }

    /** The message {@link #fill} makes for {@code index}. */
    AppMessage message(int index) {
        return signed(signers.get(A), "orders", ("m" + index).getBytes(StandardCharsets.UTF_8), index,
                fillExpiresAt);
    }

    /** Adds {@code count} messages, numbered from {@code first}, to the pools of {@code on} only. */
    void fillOnly(int first, int count, int... on) {
        for (int index = first; index < first + count; index++) {
            AppMessage message = message(index);
            for (int member : on) {
                pools[member].add(message);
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
        await(what, () -> Arrays.stream(upMembers()).allMatch(member -> engines[member].tipHeight() >= height));
    }

    /**
     * Every member holds the same chain, block for block, and the same state root, once the work drained: every pool
     * is empty and every tip is equal.
     */
    void sameChain() throws InterruptedException {
        int reference = upMembers()[0];
        await("the cluster drains its pools and agrees on a tip", 30_000, () -> {
            long first = engines[reference].tipHeight();
            return Arrays.stream(upMembers()).allMatch(member -> pools[member].size() == 0
                    && engines[member].tipHeight() == first);
        });
        AppLedgerStore expected = ledgers.get(reference);
        long tip = expected.tipHeight();
        for (int member : upMembers()) {
            assertThat(ledgers.get(member).tipHeight()).as("tip of %d", member).isEqualTo(tip);
            assertThat(ledgers.get(member).tipHash()).as("tip hash of %d", member).isEqualTo(expected.tipHash());
            assertThat(ledgers.get(member).stateRoot()).isEqualTo(expected.stateRoot());
            for (long height = 1; height <= tip; height++) {
                assertThat(AppBlockCodec.blockHash(ledgers.get(member).block(height).orElseThrow()))
                        .isEqualTo(AppBlockCodec.blockHash(expected.block(height).orElseThrow()));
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
        return preparedHashes(member, height, voteView -> voteView == view);
    }

    /** Every prepare at {@code height} that {@code member} signed in any view, as block hashes (hex). */
    Set<String> preparedHashesInAnyView(int member, long height) {
        return preparedHashes(member, height, voteView -> true);
    }

    private Set<String> preparedHashes(int member, long height, java.util.function.LongPredicate view) {
        Set<String> hashes = new HashSet<>();
        for (Sent record : sent) {
            if (record.from() == member && ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())) {
                CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(record.envelope().getBody());
                if (vote.height() == height && view.test(vote.view())) {
                    hashes.add(HexUtil.encodeHexString(vote.blockHash()));
                }
            }
        }
        return hashes;
    }

    /** Every native write batch any engine created is closed (after the engines stopped). */
    void assertEveryBatchClosed() {
        for (int member = 0; member < size; member++) {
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
        loader.shutdownNow();
        catchUpTicker.shutdownNow();
        ticker.shutdownNow();
        delivery.shutdownNow();
        for (int member = 0; member < size; member++) {
            AppChainEngine engine = engines[member];
            if (engine != null && !down.contains(member)) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
        for (int member = 0; member < size; member++) {
            AppLedgerStore ledger = ledgers.get(member);
            if (ledger != null && !down.contains(member)) {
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
        for (int fill = FIRST_SEED; fill < FIRST_SEED + MAX_SIZE; fill++) {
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

    /** The fixed mode: the engine owns its leader rule (ADR-073). */
    static final class FixedMode implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public void init(SequencerContext context) {
        }
    }
}
