package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intentId;

/**
 * ADR-067 M3: the payments ledger under the framework's real parallel executor ({@link PaymentsHarness} with
 * {@code executorThreads}), each block compared with the legacy machine by the harness (state, write order, receipts,
 * diagnostics), and the D13 rules one by one.
 */
class AssetPaymentsExecutorTest {
    private static final TestWallet ALICE = TestWallet.of(1);
    private static final TestWallet BOB = TestWallet.of(2);

    private static ControlsFixture.Ledger funded(int threads, TestWallet... wallets) {
        return funded(ControlsFixture.uncontrolled(), threads, wallets);
    }

    private static ControlsFixture.Ledger funded(Map<String, String> settings, int threads, TestWallet... wallets) {
        ControlsFixture.Ledger ledger = new ControlsFixture.Ledger(settings, false);
        ledger.ledger.executorThreads = threads;
        ledger.ledger.executorMinRun = 1;
        ledger.register(wallets);
        ledger.block(java.util.Arrays.stream(wallets).map(wallet -> ledger.usdm(wallet, 1_000))
                .toArray(Message[]::new));
        return ledger;
    }

    private static Map<String, Long> counters(PaymentsHarness harness) {
        @SuppressWarnings("unchecked")
        Map<String, Long> counters = (Map<String, Long>) harness.machine.operationalStatus().get("counters");
        return counters;
    }

    /** The machine under test, behind the harness's provider. */
    private static AssetPaymentsStateMachine machine(PaymentsHarness harness) {
        return (AssetPaymentsStateMachine) harness.machine;
    }

    /** ADR-071 D6: only the replay window's buckets and meta are commit-only; its markers stay ordinary. */
    @Test
    void theStandaloneLedgerOptsInWithOnlyTheWindowBucketsAndMetaCommitOnly() {
        ParallelExecutionSupport support = new PaymentsHarness().machine.parallelExecution();
        assertThat(support.parallel()).isTrue();
        assertThat(support.commitOnly(PaymentsHarness.INTENT_WINDOW.bucketKey(0))).isTrue();
        assertThat(support.commitOnly(PaymentsHarness.INTENT_WINDOW.bucketKey(Long.MAX_VALUE))).isTrue();
        assertThat(support.commitOnly(PaymentsHarness.INTENT_WINDOW.metaKey())).isTrue();
        // D3.6: a task's writes depend on these, so none may be commit-only; a task reads the marker.
        Hash32 id = Hash32.of(PaymentsHarness.filled(32, 7));
        for (byte[] ordinary : List.of(AssetPaymentsContract.intentMarkerKey(id),
                AssetPaymentsContract.claimSequenceKey(),
                AssetPaymentsContract.accountKey(ALICE.accountId()),
                PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, ALICE.accountId()), AssetPaymentsContract.grantKey(id),
                AssetPaymentsContract.usageKey(id, USDM_VAULT), AssetPaymentsContract.issuerUsedQueueMetaKey(),
                AssetPaymentsContract.issuerUsedQueueKey(0), AssetPaymentsContract.exitModeKey())) {
            assertThat(support.commitOnly(ordinary)).as(HexFormat.of().formatHex(ordinary)).isFalse();
        }
    }

    /** D15: a composite component stays serial. */
    @Test
    void aCompositeComponentStaysSerial() {
        PaymentsHarness component = new PaymentsHarness(AssetPaymentsCompositeDomainApiTest.settings());
        assertThat(component.componentMode).isTrue();
        assertThat(component.machine.parallelExecution().parallel()).isFalse();
    }

    /**
     * Many transfers in one block run under the executor: tasks speculate and commit, a hot recipient re-executes, no
     * task ever reads a commit-only key (which would abort the attempt), and the harness finds every block equal to the
     * legacy machine's.
     */
    @Test
    void transfersSpeculateAndCommitWithoutEverReadingTheQueue() {
        List<TestWallet> wallets = new ArrayList<>();
        for (int i = 0; i < 24; i++) wallets.add(TestWallet.of(0x10 + i));
        ControlsFixture.Ledger ledger = funded(4, wallets.toArray(TestWallet[]::new));
        List<Message> transfers = new ArrayList<>();
        for (int i = 1; i < wallets.size(); i++) {
            TestWallet to = i % 3 == 0 ? wallets.getFirst() : wallets.get((i + 1) % wallets.size());
            transfers.add(ledger.chain.owner(wallets.get(i), ledger.transfer(wallets.get(i), USDM, to, 1 + i)));
        }
        ledger.block(transfers.toArray(Message[]::new));
        Map<String, Object> status = ledger.ledger.executorNode.status();
        assertThat((Long) status.get("speculativeCommits")).isPositive();
        assertThat((Long) status.get("aborts")).isZero();
        assertThat(ledger.ledger.executorRetries).isZero();
        assertThat(machine(ledger.ledger).parallelRuns()).isPositive();
        assertThat(counters(ledger.ledger)).containsEntry("intents.accepted.TRANSFER", (long) transfers.size());
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /**
     * Under the executor the ledger asks for no read-ahead: the speculating workers read the intents' keys
     * themselves, and a read-ahead would hold the very pool workers the executor needs (measured: every run then
     * found no idle worker and executed in order). With the executor off it reads ahead as before.
     */
    @Test
    void theLedgerReadsAheadOnlyWithoutTheExecutor() {
        ControlsFixture.Ledger ledger = funded(4, ALICE, BOB);
        AtomicInteger prefetches = new AtomicInteger();
        ledger.ledger.prefetch = keys -> prefetches.incrementAndGet();
        ledger.block(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 1)),
                ledger.chain.owner(BOB, ledger.transfer(BOB, USDM, ALICE, 2)));
        assertThat(machine(ledger.ledger).parallelRuns()).isPositive();
        assertThat(prefetches.get()).isZero();
        ledger.ledger.executorThreads = 0;
        ledger.block(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 3)));
        assertThat(prefetches.get()).isEqualTo(1);
    }

    /**
     * The intents' tasks predict no keys: every task of a run is speculated, and those that conflict (here, payments to
     * one merchant) fail validation and execute again in order, and the block equals the legacy machine's.
     */
    @Test
    void everyIntentIsSpeculatedAndAConflictReExecutes() {
        List<TestWallet> wallets = new ArrayList<>();
        for (int i = 0; i < 12; i++) wallets.add(TestWallet.of(0x30 + i));
        ControlsFixture.Ledger ledger = funded(4, wallets.toArray(TestWallet[]::new));
        List<Message> payments = new ArrayList<>();
        for (int i = 1; i < wallets.size(); i++) {
            payments.add(ledger.chain.owner(wallets.get(i), ledger.transfer(wallets.get(i), USDM, wallets.getFirst(),
                    i)));
        }
        // The workers run on the applying thread, so they claim every speculable task before it commits the first:
        // on a pool, a worker that starts late leaves the tasks it has not claimed to run in order unspeculated.
        ledger.ledger.executorPool = Runnable::run;
        long[] before = executions(ledger.ledger);
        ledger.block(payments.toArray(Message[]::new));
        long[] after = executions(ledger.ledger);
        long inOrder = after[0] - before[0];
        long reexecuted = after[1] - before[1];
        assertThat(reexecuted).as("merchant credits conflict").isPositive();
        // With predicted keys all but the first payment would be predicted dependent, never speculated.
        assertThat(inOrder - reexecuted).as("in order without a speculation first").isZero();
        assertThat(counters(ledger.ledger)).containsEntry("intents.accepted.TRANSFER", (long) payments.size());
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /** The executor's in-order executions and re-executions so far. */
    private static long[] executions(PaymentsHarness harness) {
        Map<String, Object> status = harness.executorNode == null ? Map.of() : harness.executorNode.status();
        return new long[] {(Long) status.getOrDefault("inOrderExecutions", 0L),
                (Long) status.getOrDefault("reexecutions", 0L)};
    }

    /**
     * ADR-071 D6: a window whose bucket sequence cannot advance (at {@code Long.MAX_VALUE}) fails the block at its
     * close, after every intent merged, in both modes alike: nothing of the block is kept, no receipt is published, and
     * the block can be applied again once the cause is gone. The serial retry of a failed executor attempt fails the
     * same way.
     */
    @Test
    void anExhaustedWindowSequenceFailsTheBlockInBothModes() {
        for (int threads : new int[] {0, 4}) {
            ControlsFixture.Ledger ledger = funded(threads, ALICE, BOB);
            byte[] meta = org.yanoproject.x.framework.api.appchain.codec.CanonicalCborWriter.encode(w ->
                    w.writeArrayHeader(3).writeUint(Long.MAX_VALUE).writeUint(0).writeUint(Long.MAX_VALUE));
            ledger.ledger.state.put(HexFormat.of().formatHex(PaymentsHarness.INTENT_WINDOW.metaKey()), meta);
            BigInteger before = ledger.usdmBalance(ALICE);
            var accepted = ledger.transfer(ALICE, USDM, BOB, 5);
            var refused = ledger.transfer(ALICE, USDM, BOB, 1_000_000);
            byte[] digest = ledger.ledger.digest();
            long height = ledger.ledger.height;
            Throwable failure = catchThrowable(() -> ledger.block(ledger.chain.owner(ALICE, accepted),
                    ledger.chain.owner(ALICE, refused)));
            assertThat(failure).as("threads " + threads).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("bucket sequence is exhausted");
            assertThat(ledger.ledger.digest()).as("threads " + threads).isEqualTo(digest);
            assertThat(ledger.ledger.height).isEqualTo(height);
            assertThat(ledger.ledger.get(AssetPaymentsContract.intentMarkerKey(intentId(accepted)))).isEmpty();
            assertThat(ledger.usdmBalance(ALICE)).isEqualTo(before);
            assertThat(ledger.ledger.get(PaymentsHarness.INTENT_WINDOW.metaKey())).contains(meta);
        }
    }

    /**
     * An issuer command whose marker cannot be queued (the issuer queue's tail at {@code Long.MAX_VALUE}) is dropped
     * whole, with a WARN: the diagnostics the next two tests publish or suppress.
     */
    private static Message droppedIssuerCommand(ControlsFixture.Ledger ledger) {
        ledger.ledger.state.put(HexFormat.of().formatHex(AssetPaymentsContract.issuerUsedQueueMetaKey()),
                PaymentsRecords.encodeU64s(Long.MAX_VALUE, Long.MAX_VALUE));
        return ledger.issuer(new org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.FreezeAccount(
                BOB.accountId(), ControlsFixture.REASON), ledger.nextCommand(), ControlsFixture.FREEZER);
    }

    /**
     * P1: {@code shadow} applies each block under the executor and then serially, and publishes the serial attempt
     * only: the dropped issuer command's WARN is logged once and counted once.
     */
    @Test
    void shadowPublishesOnlyTheSerialAttemptWarnIncluded() {
        ControlsFixture.Ledger ledger = funded(ControlsFixture.settings(), 4, ALICE, BOB);
        ledger.ledger.executorShadow = true;
        Message dropped = droppedIssuerCommand(ledger);
        long before = machine(ledger.ledger).diagnosticEventsRun();
        ledger.block(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 5)), dropped);
        assertThat(machine(ledger.ledger).parallelRuns()).isPositive();
        assertThat(machine(ledger.ledger).diagnosticEventsRun() - before).isEqualTo(1);
        assertThat(counters(ledger.ledger)).containsEntry("dropped.issuer", 1L);
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /**
     * P1: an executor attempt that aborts (here a store write failing once inside a commit hook) and is applied again
     * serially is counted once: the harness compares the diagnostics with the legacy machine's after every block.
     */
    @Test
    void anAbortedAttemptAndItsSerialRetryAreCountedOnce() {
        ControlsFixture.Ledger ledger = funded(4, ALICE, BOB);
        // Bob's exit leaf is written by each of the three merges; the second write fails once.
        byte[] leaf = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, BOB.accountId());
        AtomicInteger writes = new AtomicInteger();
        ledger.ledger.failWrite = key -> java.util.Arrays.equals(key, leaf) && writes.incrementAndGet() == 2;
        ledger.block(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 1)),
                ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 2)),
                ledger.chain.owner(BOB, ledger.transfer(BOB, USDM, ALICE, 3)));
        ledger.ledger.failWrite = key -> false;
        assertThat(ledger.ledger.executorRetries).isEqualTo(1);
        assertThat((Long) ledger.ledger.executorNode.status().get("aborts")).isEqualTo(1L);
        assertThat(counters(ledger.ledger)).containsEntry("intents.accepted.TRANSFER", 3L);
        assertThat(ledger.ledger.parityBlocks).isEqualTo(ledger.ledger.height);
    }

    /**
     * D4, D13: a verifier exception that the wallet rules absorb as a rejection marks the task's result as unusable
     * speculatively, on the thread that executes the task; a verdict the verifier returns does not.
     */
    @Test
    void anAbsorbedVerifierExceptionInvalidatesTheTasksSpeculation() {
        ControlsFixture.Ledger ledger = funded(0, ALICE, BOB);
        List<Message> intents = List.of(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 1)),
                ledger.chain.owner(BOB, ledger.transfer(BOB, USDM, ALICE, 2)));
        InlineExecutor throwing = new InlineExecutor();
        WalletEd25519.withVerifierUncached((signature, message, key) -> {
            throw new IllegalStateException("verifier unavailable");
        }, () -> {
            apply(ledger, intents, throwing);
            return null;
        });
        assertThat(throwing.invalidated).isEqualTo(intents.size());
        InlineExecutor verifying = new InlineExecutor();
        WalletEd25519.withVerifierUncached(WalletEd25519::verifyUncached, () -> {
            apply(ledger, intents, verifying);
            return null;
        });
        assertThat(verifying.tasks).isEqualTo(intents.size());
        assertThat(verifying.invalidated).isZero();
    }

    /**
     * Blocks at the outcome cap: an emission past the per-block cap fails the block on the serial path, and under the
     * executor aborts the attempt (the hook emits), whose serial retry then fails the same way.
     */
    @Test
    void anEmissionPastTheOutcomeCapFailsTheBlockInBothModes() {
        ControlsFixture.Ledger ledger = funded(0, ALICE, BOB);
        List<Message> intents = List.of(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 1)),
                ledger.chain.owner(BOB, ledger.transfer(BOB, USDM, ALICE, 2)));
        Throwable serial = catchThrowable(() -> apply(ledger, intents, null, 1));
        assertThat(serial).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outcome");
        Throwable parallel = catchThrowable(() -> apply(ledger, intents, new InlineExecutor(), 1));
        assertThat(parallel).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("outcome");
    }

    /**
     * D13 P1 (Codex review): the runtime's verification-only replay of a block publishes no diagnostics, neither
     * counts nor WARN lines; the same block applied normally does.
     */
    @Test
    void aVerificationReplayPublishesNoDiagnostics() {
        ControlsFixture.Ledger ledger = funded(ControlsFixture.settings(), 0, ALICE, BOB);
        // The issuer command is dropped, with a WARN.
        List<Message> intent = List.of(ledger.chain.owner(ALICE, ledger.transfer(ALICE, USDM, BOB, 1)),
                droppedIssuerCommand(ledger));
        Map<String, Long> before = Map.copyOf(counters(ledger.ledger));
        long events = machine(ledger.ledger).diagnosticEventsRun();
        apply(ledger, intent, null, -1, true);
        assertThat(counters(ledger.ledger)).isEqualTo(before);
        assertThat(machine(ledger.ledger).diagnosticEventsRun()).isEqualTo(events);
        apply(ledger, intent, null, -1, false);
        assertThat(counters(ledger.ledger)).containsEntry("dropped.issuer", 1L);
        assertThat(machine(ledger.ledger).diagnosticEventsRun()).isEqualTo(events + 1);
    }

    // ------------------------------------------------------------------ direct application

    private static void apply(ControlsFixture.Ledger ledger, List<Message> messages, ParallelExecutor executor) {
        apply(ledger, messages, executor, -1);
    }

    /**
     * Applies one block of {@code messages} to the machine directly, on a copy of the harness state, with
     * {@code executor} bound (or none); with {@code room} at least 0, the block's outcome buffer holds only that many
     * more records.
     */
    private static void apply(ControlsFixture.Ledger ledger, List<Message> messages, ParallelExecutor executor,
                              int room) {
        apply(ledger, messages, executor, room, false);
    }

    private static void apply(ControlsFixture.Ledger ledger, List<Message> messages, ParallelExecutor executor,
                              int room, boolean verificationReplay) {
        PaymentsHarness harness = ledger.ledger;
        List<AppMessage> appMessages = new ArrayList<>();
        long sequence = 10_000;
        for (Message message : messages) {
            sequence++;
            appMessages.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(PaymentsHarness.CHAIN, message.topic(), message.sender(),
                            sequence, 4_000_000_000L, message.body()))
                    .chainId(PaymentsHarness.CHAIN).topic(message.topic()).sender(message.sender())
                    .senderSeq(sequence).expiresAt(4_000_000_000L).body(message.body())
                    .authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64]).build());
        }
        long height = harness.height + 1;
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, PaymentsHarness.CHAIN, height, new byte[32], 0,
                new byte[0], ledger.now() + 1_000, AppBlockCodec.messagesRoot(appMessages), new byte[32],
                appMessages, PaymentsHarness.DEFAULT_SENDER, FinalityCert.empty());
        OutcomeBuffer buffer = new OutcomeBuffer(height);
        if (room >= 0) {
            var filler = buffer.emitter("filler");
            for (int i = 0; i < OutcomeKeys.MAX_OUTCOMES_PER_BLOCK - room; i++) {
                filler.emit(new byte[] {(byte) (i >>> 16), (byte) (i >>> 8), (byte) i}, new byte[0]);
            }
        }
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block)
                .withOutcomes(buffer, harness.machine.id());
        if (executor != null) context = context.withParallelExecutor(executor);
        if (verificationReplay) context = context.withVerificationReplay();
        TreeMap<String, byte[]> state = new TreeMap<>(harness.state);
        harness.machine.apply(context, writer(state), null);
    }

    private static AppStateWriter writer(TreeMap<String, byte[]> state) {
        return new AppStateWriter() {
            @Override public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(state.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
            }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public void put(byte[] key, byte[] value) {
                state.put(HexFormat.of().formatHex(key), value.clone());
            }
            @Override public void delete(byte[] key) { state.remove(HexFormat.of().formatHex(key)); }
        };
    }

    /**
     * An executor that executes each task in order on the calling thread through a view over the writer, then its
     * hook, and counts the tasks and their {@link TaskView#invalidateSpeculation} calls. A hook failure propagates as
     * it is (the real executor wraps it in an abort, and the runtime's serial retry then decides).
     */
    private static final class InlineExecutor implements ParallelExecutor {
        int tasks;
        int invalidated;

        @Override
        public <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> run, CommitHook<R> onCommit) {
            for (int index = 0; index < run.size(); index++) {
                tasks++;
                boolean[] invalid = {false};
                TaskView view = new TaskView() {
                    @Override public Optional<byte[]> get(byte[] key) { return writer.get(key); }
                    @Override public byte[] stateRoot() { throw new IllegalStateException("refused"); }
                    @Override public long committedHeight() { return writer.committedHeight(); }
                    @Override public void invalidateSpeculation() { invalid[0] = true; }
                };
                TaskOutput<R> output = run.get(index).execute(view);
                if (invalid[0]) invalidated++;
                onCommit.committed(index, output.writes(), output.result(), writer);
            }
        }

        @Override
        public long attempt() {
            return 1;
        }

        @Override
        public void onAttemptKept(Runnable action) {
        }
    }
}
