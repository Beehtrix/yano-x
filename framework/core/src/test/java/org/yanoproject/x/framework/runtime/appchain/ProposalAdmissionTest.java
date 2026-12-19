package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateMachine.AdmissionResult;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.topics.TopicCommandRules;
import org.yanoproject.x.framework.api.appchain.topics.TopicKeys;
import org.yanoproject.x.framework.api.appchain.topics.TopicMessageView;
import org.yanoproject.x.framework.api.appchain.topics.TopicRefusal;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.ActiveRevision;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.CommandStatement;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Config;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Create;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Delegation;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.EntryContent;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.EntryRecord;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.KeySet;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Policy;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.RegistryCommand;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Settings;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Signature;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Writers;
import org.yanoproject.x.framework.api.appchain.topics.TopicWireCodec;
import org.yanoproject.x.framework.api.appchain.topics.TopicWriteRules;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-067 D9.1 and V7: the proposer's admission with the parallel pre-pass keeps exactly the serial selection (the
 * kept list and its order, and every refusal, with its code, in order, which is what the engine removes from the
 * pool), and the topic judge's machine message never depends on the statements earlier in the block.
 */
class ProposalAdmissionTest {
    private static final String CHAIN = "parallel-admission";
    private static final String GENERATION = "ab".repeat(32);
    private static final long NOW = 1_800_000_000_000L;
    private static final long MAX_PAYLOAD = 8;
    private static final int[] THREADS = {1, 4, 8};

    private static final AppMessageSigner WRITER_A = signer(1);
    private static final AppMessageSigner WRITER_B = signer(2);
    private static final AppMessageSigner OUTSIDER = signer(3);
    private static final AppMessageSigner OWNER = signer(4);
    private static final AppMessageSigner ISSUER = signer(5);
    private static final AppMessageSigner SESSION = signer(6);
    private static final AppMessageSigner MEMBER = signer(7);

    private static final Map<Integer, ParallelExecution> POOLS = new HashMap<>();

    private final MapState state = parentState();
    private final TopicState topics = new TopicState(state, 65_536);
    private final ProposalAdmission.Judge judge = (message, earlier) ->
            TopicRegistryKernel.judge(message, CHAIN, GENERATION, NOW, topics, earlier);
    private final Fixtures fixtures = new Fixtures();
    private long sequence;

    @AfterAll
    static void closePools() {
        POOLS.values().forEach(ParallelExecution::close);
    }

    private static ParallelExecution pool(int threads) {
        synchronized (POOLS) {
            return POOLS.computeIfAbsent(threads, ParallelExecution::new);
        }
    }

    // ------------------------------------------------------------------ parity

    @Test
    void parityFuzzOverRandomCandidateSets() {
        SplittableRandom random = new SplittableRandom(67);
        ProposalAdmission.Machine machine = ProposalAdmissionTest::machineVerdict;
        Map<Integer, ProposalAdmission> parallel = new HashMap<>();
        for (int threads : THREADS) {
            parallel.put(threads, new ProposalAdmission(pool(threads), 1));
        }
        Set<String> seenCodes = new HashSet<>();
        int replaysInBlock = 0;
        for (int round = 0; round < 250; round++) {
            List<AppMessage> candidates = candidates(random, random.nextInt(0, 121));
            Selection reference = reference(candidates, machine);
            Selection serial = select(new ProposalAdmission(ParallelExecution.SERIAL), candidates, machine);
            assertThat(serial).as("threads=0 against the pre-D9.1 loop, round %d", round).isEqualTo(reference);
            for (int threads : THREADS) {
                assertThat(select(parallel.get(threads), candidates, machine))
                        .as("threads=%d, round %d", threads, round).isEqualTo(reference);
            }
            reference.events().forEach(event -> seenCodes.add(event.code()));
            replaysInBlock += (int) reference.events().stream()
                    .filter(event -> event.code().equals(TopicRefusal.TOPIC_PROOF_REPLAYED.name())).count();
        }
        // The corpus exercised what it is meant to: every kind of refusal, and in-block replays.
        assertThat(seenCodes).contains(TopicRefusal.TOPIC_PROOF_REPLAYED.name(),
                TopicRefusal.TOPIC_PAYLOAD_TOO_LARGE.name(), TopicRefusal.TOPIC_WRITER_DENIED.name(),
                TopicRefusal.TOPIC_PROOF_EXPIRED.name(), TopicRefusal.TOPIC_UNREGISTERED.name(),
                TopicRefusal.TOPIC_RETIRED.name(), TopicRefusal.TOPIC_DELEGATION_INVALID.name(),
                TopicRefusal.TOPIC_COMMAND_INVALID.name(), TopicRefusal.TOPIC_COMMAND_DENIED.name(),
                "machine:R0", "machine:R1");
        assertThat(replaysInBlock).isGreaterThan(100);
        for (int threads : THREADS) {
            ProposalAdmission admission = parallel.get(threads);
            assertThat(admission.prePasses()).as("threads=%d pre-passes", threads).isPositive();
            assertThat(admission.reused()).as("threads=%d reused verdicts", threads).isPositive();
            assertThat(admission.prePassFailures()).isZero();
        }
        assertThat(pool(8).workerTasks()).as("the pool's workers took part").isPositive();
    }

    /**
     * In-block replays. A write repeating a kept write's statement (same payload, nonce and window, another signer) is
     * refused as a replay by the ordered loop, as serial; a refused write's statement never enters the block, so its
     * repeat is refused for the same reason again. A write statement commits to its payload hash, so a replay always
     * has the payload of the write it repeats: the ADR's caveat about a replay that also fails a later payload check
     * cannot arise, and the codes are the serial ones in every case.
     */
    @Test
    void inBlockReplaysAreRefusedAsSerial() {
        byte[] large = new byte[(int) MAX_PAYLOAD + 1];
        AppMessage kept = envelope("prot/orders", fixtures.protectedFrame(new byte[] {1}, 9, NOW + 60_000, WRITER_A));
        AppMessage replayed = envelope("prot/orders",
                fixtures.protectedFrame(new byte[] {1}, 9, NOW + 60_000, WRITER_B));
        AppMessage largeFirst = envelope("prot/orders", fixtures.protectedFrame(large, 11, NOW + 60_000, WRITER_A));
        AppMessage largeAgain = envelope("prot/orders", fixtures.protectedFrame(large, 11, NOW + 60_000, WRITER_B));
        List<AppMessage> candidates = List.of(kept, replayed, largeFirst, largeAgain);
        Selection reference = reference(candidates, message -> AdmissionResult.accept());
        assertThat(reference.kept()).containsExactly(kept.getMessageIdHex());
        assertThat(reference.events()).extracting(Event::code)
                .containsExactly(TopicRefusal.TOPIC_PROOF_REPLAYED.name(),
                        TopicRefusal.TOPIC_PAYLOAD_TOO_LARGE.name(), TopicRefusal.TOPIC_PAYLOAD_TOO_LARGE.name());
        for (int threads : THREADS) {
            assertThat(select(new ProposalAdmission(pool(threads), 1), candidates, message -> AdmissionResult.accept()))
                    .isEqualTo(reference);
        }
    }

    @Test
    void fewerEligibleCandidatesThanTheMinimumStaySerial() {
        ProposalAdmission admission = new ProposalAdmission(pool(4));
        List<AppMessage> belowMinimum = new ArrayList<>();
        for (int i = 0; i < ProposalAdmission.MIN_CANDIDATES - 1; i++) {
            belowMinimum.add(envelope("open/chat", new byte[] {(byte) i}));
        }
        // System topics do not count towards the minimum.
        belowMinimum.add(envelope("~custom/sys", new byte[] {1}));
        belowMinimum.add(fixtures.command(fixtures.create("prot/a/", 1), OWNER));
        Selection serial = reference(belowMinimum, ProposalAdmissionTest::machineVerdict);
        assertThat(select(admission, belowMinimum, ProposalAdmissionTest::machineVerdict)).isEqualTo(serial);
        assertThat(admission.prePasses()).isZero();

        List<AppMessage> atMinimum = new ArrayList<>(belowMinimum);
        atMinimum.add(envelope("open/chat", new byte[] {-1}));
        assertThat(select(admission, atMinimum, ProposalAdmissionTest::machineVerdict))
                .isEqualTo(reference(atMinimum, ProposalAdmissionTest::machineVerdict));
        assertThat(admission.prePasses()).isOne();
    }

    // ------------------------------------------------------------------ pre-pass failures

    @Test
    void aPrePassExceptionIsJudgedInOrderWithTheSerialResult() {
        SplittableRandom random = new SplittableRandom(68);
        for (int threads : THREADS) {
            for (int round = 0; round < 20; round++) {
                List<AppMessage> candidates = candidates(random, 80);
                Selection reference = reference(candidates, ProposalAdmissionTest::machineVerdict);
                // Each chosen candidate's first machine call and first judge call throw, wherever they run.
                // Only pre-passed candidates (not on ~ topics), and never both for one candidate: a judge failure
                // leaves the machine's first call to the ordered loop.
                List<AppMessage> eligible = candidates.stream().filter(m -> !m.getTopic().startsWith("~")).toList();
                Set<String> failMachine = pick(random, eligible, 0.1);
                Set<String> failJudge = pick(random, eligible, 0.1);
                failJudge.removeAll(failMachine);
                Set<String> machineFailed = ConcurrentHashMap.newKeySet();
                Set<String> judgeFailed = ConcurrentHashMap.newKeySet();
                ProposalAdmission.Machine machine = message -> {
                    if (failMachine.contains(message.getMessageIdHex()) && machineFailed.add(message.getMessageIdHex())) {
                        throw new IllegalStateException("injected machine failure");
                    }
                    return machineVerdict(message);
                };
                ProposalAdmission.Judge failingJudge = (message, earlier) -> {
                    if (failJudge.contains(message.getMessageIdHex()) && judgeFailed.add(message.getMessageIdHex())) {
                        throw new IllegalArgumentException("injected judge failure");
                    }
                    return judge.judge(message, earlier);
                };
                ProposalAdmission admission = new ProposalAdmission(pool(threads), 1);
                assertThat(select(admission, candidates, failingJudge, machine))
                        .as("threads=%d, round %d", threads, round).isEqualTo(reference);
                assertThat(admission.prePassFailures()).isEqualTo(machineFailed.size() + judgeFailed.size());
            }
        }
    }

    @Test
    void aVerdictThatAlwaysThrowsThrowsAtTheSamePointAsSerial() {
        alwaysThrowing("state");
        alwaysThrowing("stack");
    }

    private void alwaysThrowing(String kind) {
        // A StackOverflowError is a message's failure, not a JVM-fatal one: it is judged again at its serial position.
        Class<? extends Throwable> type = kind.equals("state") ? IllegalStateException.class : StackOverflowError.class;
        SplittableRandom random = new SplittableRandom(69);
        List<AppMessage> candidates = candidates(random, 90);
        // The 20th message whose machine admission the serial loop reaches.
        List<AppMessage> reached = new ArrayList<>();
        reference(candidates, message -> {
            reached.add(message);
            return machineVerdict(message);
        });
        AppMessage poisoned = reached.get(20);
        ProposalAdmission.Machine machine = message -> {
            if (Arrays.equals(message.getMessageId(), poisoned.getMessageId())) {
                if (kind.equals("state")) {
                    throw new IllegalStateException("state unavailable");
                }
                throw new StackOverflowError("state unavailable");
            }
            return machineVerdict(message);
        };
        List<Event> serialEvents = new ArrayList<>();
        assertThatThrownBy(() -> new ProposalAdmission(ParallelExecution.SERIAL)
                .admit(new ArrayList<>(candidates), judge, machine, recorder(serialEvents)))
                .isInstanceOf(type).hasMessage("state unavailable");
        for (int threads : THREADS) {
            List<Event> events = new ArrayList<>();
            ProposalAdmission admission = new ProposalAdmission(pool(threads), 1);
            assertThatThrownBy(() -> admission.admit(new ArrayList<>(candidates), judge, machine, recorder(events)))
                    .isInstanceOf(type).hasMessage("state unavailable");
            assertThat(events).as("refusals before the failing candidate").isEqualTo(serialEvents);
            assertThat(admission.prePassFailures()).as("counted as a pre-pass failure").isOne();
        }
    }

    @Test
    void aStackOverflowInThePrePassIsJudgedAgainInPlace() {
        List<AppMessage> candidates = candidates(new SplittableRandom(73), 100);
        Selection reference = reference(candidates, ProposalAdmissionTest::machineVerdict);
        for (int threads : THREADS) {
            Set<String> overflowed = ConcurrentHashMap.newKeySet();
            ProposalAdmission.Machine machine = message -> {
                if (Math.floorMod(Arrays.hashCode(message.getMessageId()), 5) == 0
                        && overflowed.add(message.getMessageIdHex())) {
                    throw new StackOverflowError("deep message");
                }
                return machineVerdict(message);
            };
            ProposalAdmission admission = new ProposalAdmission(pool(threads), 1);
            assertThat(select(admission, candidates, machine)).isEqualTo(reference);
            assertThat(overflowed).isNotEmpty();
            assertThat(admission.prePassFailures()).isEqualTo(overflowed.size());
        }
    }

    /**
     * Codex: a helper the pool accepted is joined even when a later submission fails (here an error creating the next
     * thread). The failure propagates only once no helper is running, and no judge or machine call happens after.
     */
    @Test
    void aFailedSubmissionJoinsTheAcceptedHelpersFirst() throws Exception {
        failedSubmission("error");
        failedSubmission("exception");
    }

    private void failedSubmission(String kind) throws Exception {
        List<AppMessage> candidates = candidates(new SplittableRandom(74), 120);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch helperWorking = new CountDownLatch(1);
        ProposalAdmission.Judge slowJudge = (message, earlier) -> {
            inFlight.incrementAndGet();
            calls.incrementAndGet();
            helperWorking.countDown();
            try {
                Thread.sleep(20);
                return judge.judge(message, earlier);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            } finally {
                inFlight.decrementAndGet();
            }
        };
        List<Thread> started = new ArrayList<>();
        Executor acceptsOneThenFails = task -> {
            if (!started.isEmpty()) {
                if (kind.equals("error")) {
                    throw new OutOfMemoryError("unable to create native thread");
                }
                throw new IllegalStateException("executor broken");
            }
            Thread helper = new Thread(task, "admission-test-helper");
            started.add(helper);
            helper.start();
            try {
                // The next submission fails while this helper is judging a candidate.
                assertThat(helperWorking.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
        };
        ProposalAdmission admission = new ProposalAdmission(4, () -> acceptsOneThenFails, 1);
        assertThatThrownBy(() -> admission.admit(new ArrayList<>(candidates), slowJudge,
                ProposalAdmissionTest::machineVerdict, recorder(new ArrayList<>())))
                .isInstanceOf(kind.equals("error") ? OutOfMemoryError.class : IllegalStateException.class);
        assertThat(started).hasSize(1);
        assertThat(inFlight).as("no verdict in flight once admit has thrown").hasValue(0);
        int after = calls.get();
        started.getFirst().join(5_000);
        assertThat(started.getFirst().isAlive()).isFalse();
        assertThat(calls).as("no claim after admit has thrown").hasValue(after);
        assertThat(after).as("only the helper judged; the caller never claimed").isOne();
    }

    @Test
    void aJvmFatalErrorInThePrePassPropagatesAfterTheHelpersStop() {
        SplittableRandom random = new SplittableRandom(70);
        List<AppMessage> candidates = candidates(random, 100);
        ProposalAdmission.Machine machine = message -> {
            if (message.getBody().length > 0 && message.getBody()[0] == 3) {
                throw new OutOfMemoryError("injected");
            }
            return machineVerdict(message);
        };
        List<AppMessage> withFatal = new ArrayList<>(candidates);
        withFatal.add(20, envelope("open/chat", new byte[] {3}));
        assertThatThrownBy(() -> new ProposalAdmission(pool(8), 1)
                .admit(new ArrayList<>(withFatal), judge, machine, recorder(new ArrayList<>())))
                .isInstanceOf(OutOfMemoryError.class);
        // The pool is usable afterwards: no helper is left running.
        assertThat(select(new ProposalAdmission(pool(8), 1), candidates, ProposalAdmissionTest::machineVerdict))
                .isEqualTo(reference(candidates, ProposalAdmissionTest::machineVerdict));
    }

    @Test
    void anInterruptedProposerKeepsTheSerialResultAndItsInterrupt() {
        List<AppMessage> candidates = candidates(new SplittableRandom(71), 100);
        Selection reference = reference(candidates, ProposalAdmissionTest::machineVerdict);
        Thread.currentThread().interrupt();
        try {
            assertThat(select(new ProposalAdmission(pool(4), 1), candidates, ProposalAdmissionTest::machineVerdict))
                    .isEqualTo(reference);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    // ------------------------------------------------------------------ V7

    /**
     * V7: the judge reads the statements earlier in the block only to refuse a write whose own statement is among
     * them, and nothing else about its verdict depends on them. If the judge ever reads the set any other way, or its
     * machine message changes with the set, the parallel pre-pass is no longer equal to serial: this test fails.
     */
    @Test
    void theTopicJudgeReadsEarlierStatementsOnlyForTheWritesOwnReplay() {
        SplittableRandom random = new SplittableRandom(72);
        List<AppMessage> corpus = new ArrayList<>();
        for (int round = 0; round < 6; round++) {
            corpus.addAll(candidates(random, 120));
        }
        corpus.removeIf(m -> m.getTopic().startsWith("~")); // registry commands keep the full judge in the loop
        Set<String> statements = new HashSet<>();
        for (AppMessage message : corpus) {
            TopicRegistryKernel.Verdict verdict = judge.judge(message, Set.of());
            if (verdict.allowed() && verdict.write().framed()) {
                statements.add(verdict.write().statementHash());
            }
        }
        assertThat(statements).hasSizeGreaterThan(10);
        int framed = 0;
        for (AppMessage message : corpus) {
            TopicRegistryKernel.Verdict empty = judge.judge(message, Set.of());
            String own = empty.allowed() && empty.write().framed() ? empty.write().statementHash() : null;
            Set<String> others = new HashSet<>(statements);
            others.remove(own);
            SpySet spy = new SpySet(others);
            TopicRegistryKernel.Verdict withPrefix = judge.judge(message, spy);

            assertThat(sameVerdict(empty, withPrefix)).as("verdict with other statements in the block").isTrue();
            assertThat(spy.otherCalls).as("the judge only asks contains(...)").isEmpty();
            assertThat(spy.contained.size()).as("at most one lookup").isLessThanOrEqualTo(1);
            if (own != null) {
                framed++;
                assertThat(spy.contained).containsExactly(own);
                TopicRegistryKernel.Verdict replayed = judge.judge(message, Set.of(own));
                assertThat(replayed.refusal()).isEqualTo(TopicRefusal.TOPIC_PROOF_REPLAYED);
            } else if (empty.allowed()) {
                assertThat(spy.contained).as("an unframed write never reads the set").isEmpty();
            }
        }
        assertThat(framed).isGreaterThan(20);
    }

    private static boolean sameVerdict(TopicRegistryKernel.Verdict a, TopicRegistryKernel.Verdict b) {
        if (a.refusal() != b.refusal() || !java.util.Objects.equals(a.command(), b.command())) {
            return false;
        }
        if (!a.allowed()) {
            return java.util.Objects.equals(a.detail(), b.detail());
        }
        AppMessage x = a.machineMessage();
        AppMessage y = b.machineMessage();
        TopicWriteRules.Result wa = a.write();
        TopicWriteRules.Result wb = b.write();
        return x.getClass() == y.getClass() && Arrays.equals(x.getMessageId(), y.getMessageId())
                && java.util.Objects.equals(x.getTopic(), y.getTopic()) && Arrays.equals(x.getBody(), y.getBody())
                && Arrays.equals(x.getSender(), y.getSender()) && x.getSenderSeq() == y.getSenderSeq()
                && TopicMessageView.of(x).map(v -> v.writer().orElse(null) + "|" + v.outcome())
                .equals(TopicMessageView.of(y).map(v -> v.writer().orElse(null) + "|" + v.outcome()))
                && java.util.Objects.equals(wa.statementHash(), wb.statementHash())
                && wa.statementNotAfter() == wb.statementNotAfter()
                && java.util.Objects.equals(wa.writer(), wb.writer())
                && java.util.Objects.equals(wa.outcome(), wb.outcome())
                && Arrays.equals(wa.payload(), wb.payload());
    }

    /** A statement set that records how the judge reads it. */
    private static final class SpySet extends AbstractSet<String> {
        private final Set<String> values;
        private final List<Object> contained = new ArrayList<>();
        private final List<String> otherCalls = new ArrayList<>();

        SpySet(Set<String> values) {
            this.values = values;
        }

        @Override
        public boolean contains(Object o) {
            contained.add(o);
            return values.contains(o);
        }

        @Override
        public Iterator<String> iterator() {
            otherCalls.add("iterator");
            return values.iterator();
        }

        @Override
        public int size() {
            otherCalls.add("size");
            return values.size();
        }

        @Override
        public boolean isEmpty() {
            otherCalls.add("isEmpty");
            return values.isEmpty();
        }

        @Override
        public boolean containsAll(Collection<?> c) {
            otherCalls.add("containsAll");
            return values.containsAll(c);
        }

        @Override
        public boolean add(String s) {
            otherCalls.add("add");
            throw new UnsupportedOperationException();
        }
    }

    // ------------------------------------------------------------------ selection and reference

    record Event(String id, String code) {
    }

    record Selection(List<String> kept, List<Event> events) {
    }

    private Selection select(ProposalAdmission admission, List<AppMessage> candidates,
                             ProposalAdmission.Machine machine) {
        return select(admission, candidates, judge, machine);
    }

    private static Selection select(ProposalAdmission admission, List<AppMessage> candidates,
                                    ProposalAdmission.Judge judge, ProposalAdmission.Machine machine) {
        List<AppMessage> working = new ArrayList<>(candidates);
        List<Event> events = new ArrayList<>();
        admission.admit(working, judge, machine, recorder(events));
        return new Selection(working.stream().map(AppMessage::getMessageIdHex).toList(), events);
    }

    private static ProposalAdmission.Refusals recorder(List<Event> events) {
        return new ProposalAdmission.Refusals() {
            @Override
            public void topic(AppMessage message, TopicRegistryKernel.Verdict verdict) {
                events.add(new Event(message.getMessageIdHex(), verdict.refusal().name()));
            }

            @Override
            public void machine(AppMessage message, AdmissionResult result) {
                events.add(new Event(message.getMessageIdHex(), "machine:" + result.reason()));
            }
        };
    }

    /** The engine's selection loop before D9.1, verbatim apart from recording instead of logging. */
    private Selection reference(List<AppMessage> input, ProposalAdmission.Machine machine) {
        List<AppMessage> candidates = new ArrayList<>(input);
        List<Event> events = new ArrayList<>();
        Set<String> statementsInBlock = new HashSet<>();
        candidates.removeIf(m -> {
            TopicRegistryKernel.Verdict verdict = TopicRegistryKernel.judge(m, CHAIN, GENERATION, NOW, topics,
                    statementsInBlock);
            if (!verdict.allowed()) {
                events.add(new Event(m.getMessageIdHex(), verdict.refusal().name()));
                return true;
            }
            if (verdict.command() != null) {
                statementsInBlock.add(verdict.command());
            }
            if (m.getTopic() != null && m.getTopic().startsWith("~")) {
                return false;
            }
            TopicWriteRules.Result write = verdict.write();
            AdmissionResult result = machine.admit(verdict.machineMessage());
            if (!result.isAccepted()) {
                events.add(new Event(m.getMessageIdHex(), "machine:" + result.reason()));
                return true;
            }
            if (write.framed()) {
                statementsInBlock.add(write.statementHash());
            }
            return false;
        });
        return new Selection(candidates.stream().map(AppMessage::getMessageIdHex).toList(), events);
    }

    /** A deterministic, side-effect-free machine admission over what the machine receives. */
    private static AdmissionResult machineVerdict(AppMessage message) {
        int hash = Arrays.hashCode(message.getBody()) * 31 + message.getTopic().hashCode();
        int bucket = Math.floorMod(hash, 7);
        return bucket == 0 ? AdmissionResult.reject("R0") : bucket == 1 ? AdmissionResult.reject("R1")
                : AdmissionResult.accept();
    }

    private static Set<String> pick(SplittableRandom random, List<AppMessage> candidates, double share) {
        Set<String> picked = new HashSet<>();
        for (AppMessage message : candidates) {
            if (random.nextDouble() < share) {
                picked.add(message.getMessageIdHex());
            }
        }
        return picked;
    }

    // ------------------------------------------------------------------ corpus

    /**
     * Random candidates: open writes (some over the payload limit), protected writes from a small statement space
     * (so statements repeat in a block), delegated writes, writes on retired and unregistered topics, registry
     * commands (valid, repeated, forged, malformed) and other system topics.
     */
    private List<AppMessage> candidates(SplittableRandom random, int count) {
        List<AppMessage> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int kind = random.nextInt(100);
            if (kind < 20) {
                out.add(envelope("open/chat", payload(random)));
            } else if (kind < 55) {
                AppMessageSigner signer = random.nextInt(10) == 0 ? OUTSIDER
                        : random.nextBoolean() ? WRITER_A : WRITER_B;
                long notAfter = random.nextInt(15) == 0 ? NOW - 1 : NOW + 60_000;
                byte[] payload = random.nextInt(6) == 0 ? new byte[(int) MAX_PAYLOAD + 1 + random.nextInt(3)]
                        : new byte[] {(byte) random.nextInt(4)};
                out.add(envelope("prot/orders", fixtures.protectedFrame(payload, random.nextInt(6), notAfter,
                        signer)));
            } else if (kind < 65) {
                boolean valid = random.nextInt(5) != 0;
                out.add(envelope("dele/feed", fixtures.delegatedFrame(new byte[] {(byte) random.nextInt(3)},
                        random.nextInt(4), valid)));
            } else if (kind < 70) {
                out.add(envelope("retired/x", payload(random)));
            } else if (kind < 75) {
                out.add(envelope("nowhere/x", payload(random)));
            } else if (kind < 92) {
                int which = random.nextInt(10);
                if (which < 6) {
                    out.add(fixtures.command(fixtures.create("prot/c" + random.nextInt(4) + "/",
                            random.nextInt(3)), OWNER));
                } else if (which < 8) {
                    out.add(fixtures.command(fixtures.create("prot/c" + random.nextInt(4) + "/", 7), OUTSIDER));
                } else if (which < 9) {
                    out.add(envelope(TopicCommandRules.TOPIC, new byte[] {1, 2, 3}));
                } else {
                    out.add(fixtures.command(fixtures.create("prot/used/", 0), OWNER)); // used in the parent
                }
            } else {
                out.add(envelope("~custom/sys", payload(random)));
            }
        }
        return out;
    }

    private static byte[] payload(SplittableRandom random) {
        byte[] payload = new byte[1 + random.nextInt((int) MAX_PAYLOAD + 3)];
        random.nextBytes(payload);
        return payload;
    }

    private AppMessage envelope(String topic, byte[] body) {
        long seq = ++sequence;
        long expiresAt = 4_000_000_000L;
        byte[] signed = AppMessage.signedBodyBytes(CHAIN, topic, MEMBER.publicKey(), seq, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, MEMBER.publicKey(), seq, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(MEMBER.publicKey()).senderSeq(seq).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64])
                .build();
    }

    /** Frames and commands, signed once per distinct content. */
    private final class Fixtures {
        private final Map<String, byte[]> cache = new HashMap<>();
        private final Delegation delegation = delegation(SESSION, NOW + 300_000);
        private final Delegation foreignDelegation = foreignDelegation();

        byte[] protectedFrame(byte[] payload, int nonce, long notAfter, AppMessageSigner signer) {
            String key = "p" + HexUtil.encodeHexString(payload) + nonce + notAfter + signer.publicKeyHex();
            return cache.computeIfAbsent(key, k -> frame("prot/orders", payload, nonce, notAfter, null, signer));
        }

        byte[] delegatedFrame(byte[] payload, int nonce, boolean valid) {
            String key = "d" + HexUtil.encodeHexString(payload) + nonce + valid;
            return cache.computeIfAbsent(key, k -> frame("dele/feed", payload, nonce, NOW + 60_000,
                    valid ? delegation : foreignDelegation, SESSION));
        }

        CommandStatement create(String target, int nonce) {
            return new CommandStatement(CHAIN, GENERATION, target, "prot/", null, nonce(100 + nonce),
                    NOW + 60_000, new Create(keys(OWNER), Policy.INHERIT, null));
        }

        AppMessage command(CommandStatement statement, AppMessageSigner signer) {
            String key = "c" + statement + signer.publicKeyHex();
            byte[] body = cache.computeIfAbsent(key, k -> {
                byte[] bytes = TopicWireCodec.encodeCommandStatement(statement);
                return TopicWireCodec.encodeRegistryCommand(new RegistryCommand(statement,
                        List.of(new Signature(signer.publicKeyHex(), signer.sign(bytes)))));
            });
            return envelope(TopicCommandRules.TOPIC, body);
        }

        private Delegation delegation(AppMessageSigner delegate, long notAfter) {
            Delegation unsigned = new Delegation(delegate.publicKeyHex(), "dele/", notAfter - 60_000, notAfter,
                    ISSUER.publicKeyHex(), new byte[64]);
            byte[] signed = TopicWireCodec.delegationSignedBytes(CHAIN, GENERATION, unsigned);
            return new Delegation(unsigned.delegate(), unsigned.scope(), unsigned.notBefore(), unsigned.notAfter(),
                    unsigned.issuer(), ISSUER.sign(signed));
        }

        /** Issued by a key outside the topic's delegate set. */
        private Delegation foreignDelegation() {
            Delegation unsigned = new Delegation(SESSION.publicKeyHex(), "dele/", NOW - 1_000, NOW + 300_000,
                    OUTSIDER.publicKeyHex(), new byte[64]);
            byte[] signed = TopicWireCodec.delegationSignedBytes(CHAIN, GENERATION, unsigned);
            return new Delegation(unsigned.delegate(), unsigned.scope(), unsigned.notBefore(), unsigned.notAfter(),
                    unsigned.issuer(), OUTSIDER.sign(signed));
        }
    }

    private static byte[] frame(String topic, byte[] payload, int nonce, long notAfter, Delegation delegation,
                                AppMessageSigner signer) {
        String delegationHash = delegation == null ? null
                : TopicWireCodec.delegationHash(CHAIN, GENERATION, delegation);
        byte[] statement = TopicWireCodec.encodeWriteStatement(new TopicWire.WriteStatement(CHAIN, GENERATION,
                topic, TopicWireCodec.blake2b256Hex(payload), nonce(nonce), notAfter, delegationHash));
        return TopicWireCodec.encodeFrame(new TopicWire.Frame(payload, new TopicWire.WriterProof(nonce(nonce),
                notAfter, List.of(new Signature(signer.publicKeyHex(), signer.sign(statement))), delegation)));
    }

    /**
     * The parent state: topics enabled and rejecting unregistered names; {@code open/} open with a payload limit,
     * {@code prot/} written by A or B (owned by OWNER, who may create children), {@code dele/} written by ISSUER's
     * session keys, {@code retired/} retired; one protected statement and one command already used.
     */
    private static MapState parentState() {
        MapState state = new MapState();
        state.put(TopicKeys.config(), TopicWireCodec.encodeConfig(new Config(1, 1,
                new Settings(true, null, false, true, 3_600_000, 3_600_000, 4, 100, 10, 1, 600))));
        state.entry("open/", keys(OWNER), new Policy(Writers.OPEN, null, null, null, MAX_PAYLOAD), false);
        state.entry("prot/", keys(OWNER), new Policy(new Writers(keys(WRITER_A, WRITER_B)), null, null, null,
                MAX_PAYLOAD), false);
        state.entry("dele/", keys(OWNER), new Policy(new Writers(keys(ISSUER)), List.of(ISSUER.publicKeyHex()),
                600_000L, null, null), false);
        state.entry("retired/", keys(OWNER), new Policy(Writers.OPEN, null, null, null, null), true);
        // The statement of protected write (payload {0}, nonce 5, A or B) is already used in the parent.
        TopicRegistryKernel.Verdict used = TopicRegistryKernel.judge(rawEnvelope("prot/orders",
                        frame("prot/orders", new byte[] {0}, 5, NOW + 60_000, null, WRITER_A)), CHAIN, GENERATION, NOW,
                new TopicState(state, 65_536), Set.of());
        state.put(TopicKeys.used(used.write().statementHash()), new byte[] {1});
        CommandStatement usedCommand = new CommandStatement(CHAIN, GENERATION, "prot/used/", "prot/", null,
                nonce(100), NOW + 60_000, new Create(keys(OWNER), Policy.INHERIT, null));
        state.put(TopicKeys.used(TopicCommandRules.statementHash(usedCommand)), new byte[] {1});
        return state;
    }

    private static AppMessage rawEnvelope(String topic, byte[] body) {
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, MEMBER.publicKey(), 0, 4_000_000_000L, body))
                .chainId(CHAIN).topic(topic).sender(MEMBER.publicKey()).senderSeq(0).expiresAt(4_000_000_000L)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64])
                .build();
    }

    private static KeySet keys(AppMessageSigner... signers) {
        return new KeySet(1, Arrays.stream(signers).map(AppMessageSigner::publicKeyHex).sorted().toList());
    }

    private static String nonce(int value) {
        return String.format("%032x", value);
    }

    private static AppMessageSigner signer(int seed) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) seed);
        return new AppMessageSigner(HexUtil.encodeHexString(bytes));
    }

    /** An in-memory committed state, safe for concurrent reads once built. */
    private static final class MapState implements AppStateReader {
        private final Map<String, byte[]> values = new HashMap<>();

        void put(byte[] key, byte[] value) {
            values.put(HexUtil.encodeHexString(key), value.clone());
        }

        void entry(String name, KeySet owners, Policy policy, boolean retired) {
            put(TopicKeys.entry(name), TopicWireCodec.encodeEntryRecord(new EntryRecord(name,
                    new ActiveRevision(1, 1, 1, new EntryContent(owners, policy, retired)), 1, 0, 1)));
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(HexUtil.encodeHexString(key))).map(byte[]::clone);
        }

        @Override
        public byte[] stateRoot() {
            return new byte[32];
        }
    }
}
