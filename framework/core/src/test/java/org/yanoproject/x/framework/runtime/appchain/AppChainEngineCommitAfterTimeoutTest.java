package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * A member that has signed a timeout for a view never signs a commit in that view. Without this, in a 2-of-3
 * group, B's empty timeout plus C's forms a NewView admitting a fresh value while a late prepared certificate
 * lets B commit X with A, and B could then also prepare and commit a different value at the next view.
 *
 * <p>Three engines share an in-memory network whose deliveries each test chooses. A (sorted first) is the fixed
 * proposer.
 */
@Timeout(60)
class AppChainEngineCommitAfterTimeoutTest {

    private static final String CHAIN = "commit-after-timeout";
    private static final long ROUND_TIMEOUT_MS = 300;
    private static final int A = 0;
    private static final int B = 1;
    private static final int C = 2;

    @TempDir
    Path directory;

    private final List<AppMessageSigner> signers = new ArrayList<>();
    private final List<AppLedgerStore> ledgers = new ArrayList<>();
    private final AppChainEngine[] engines = new AppChainEngine[3];
    /** Every envelope each member broadcast, in order. */
    private final List<List<AppMessage>> outbox = List.of(
            new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    private final AtomicLong sequence = new AtomicLong(1_000);
    private Set<String> members;

    @AfterEach
    void tearDown() throws Exception {
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
        for (AppLedgerStore ledger : ledgers) {
            ledger.close();
        }
    }

    @Test
    void memberThatTimedOutWithoutAPreparedCertificateSignsNoCommitYetFinalizes() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        timeOut(B);
        assertThat(lastTimeout(B).preparedQc()).as("B timed out holding no prepared certificate").isEmpty();

        deliver(A, B, ConsensusCodec.TOPIC_PREPARED); // the late prepared certificate
        awaitCommitDecision(B);
        assertThat(topics(B)).as("B signs no commit in the view it left").doesNotContain(ConsensusCodec.TOPIC_COMMIT);

        commitWithoutB();
        await("B finalizes X from A's and C's commits", () -> engines[B].tipHeight() == 1);
        assertThat(ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }

    @Test
    void timeoutGateSurvivesARestart() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        timeOut(B);
        restart(B);
        int before = outbox.get(B).size();

        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE); // re-gossiped proposal: B re-enters the round
        await("B prepares again after the restart",
                () -> topicsSince(B, before).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        awaitCommitDecision(B);
        assertThat(topicsSince(B, before)).as("the durable timeout still forbids a commit")
                .doesNotContain(ConsensusCodec.TOPIC_COMMIT);

        commitWithoutB();
        await("B finalizes X after its restart", () -> engines[B].tipHeight() == 1);
        assertThat(ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }

    @Test
    void commitThenTimeoutCarriesThePreparedCertificateAndANewViewRejectsAFreshValue() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits before any timeout", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        timeOut(B);
        CertifiedConsensusCodec.Timeout fromB = lastTimeout(B);
        assertThat(fromB.preparedQc()).as("the timeout carries the prepared certificate").isNotEmpty();
        timeOut(C);
        CertifiedConsensusCodec.Timeout fromC = lastTimeout(C);
        assertThat(fromC.preparedQc()).isEmpty();

        CertifiedConsensusCodec.NewViewCertificate certificate = new CertifiedConsensusCodec.NewViewCertificate(
                1, 1, fromB.contextDigest(), List.of(
                new CertifiedConsensusCodec.SignedTimeout(signers.get(B).publicKey(), fromB),
                new CertifiedConsensusCodec.SignedTimeout(signers.get(C).publicKey(), fromC)));
        AppMessage other = message(signers.get(C), "a different value", 7);
        AppBlock y = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, x.consensusContextDigest(), 1, x.prevHash(),
                x.l1Slot(), x.l1BlockHash(), x.timestamp(), AppBlockCodec.messagesRoot(List.of(other)),
                x.stateRoot(), List.of(other), signers.get(B).publicKey(),
                CertifiedConsensusCodec.encodeNewView(certificate), FinalityCert.empty());
        assertThat(freshValueAdmitted(engines[B], y)).as("a fresh value cannot follow a prepared one").isFalse();
        AppBlock xAgain = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, x.consensusContextDigest(), 1, x.prevHash(),
                x.l1Slot(), x.l1BlockHash(), x.timestamp(), x.messagesRoot(), x.stateRoot(), x.messages(),
                signers.get(B).publicKey(), CertifiedConsensusCodec.encodeNewView(certificate), FinalityCert.empty());
        // ADR-068 D3: nor may the prepared value be rebuilt under a new hash; it is re-proposed with its origin bytes.
        assertThat(freshValueAdmitted(engines[B], xAgain)).as("a rebuilt prepared value is not a propose").isFalse();
    }

    @Test
    void timedOutMemberFinalizesFromTheCertificateNoticeAlone() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        timeOut(B);
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        awaitCommitDecision(B);
        // A and C finalize X; B receives none of their commit votes.
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topics(C).contains(ConsensusCodec.TOPIC_COMMIT));
        deliver(A, C, ConsensusCodec.TOPIC_COMMIT);
        await("C finalizes and publishes the certificate", () -> topics(C).contains(ConsensusCodec.TOPIC_CERT));
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);
        assertThat(engines[B].tipHeight()).isZero();
        deliver(C, B, ConsensusCodec.TOPIC_CERT); // the only finality evidence B ever receives
        await("B finalizes X from the certificate notice", () -> engines[B].tipHeight() == 1);
        assertThat(ledgers.get(B).tipHash()).isEqualTo(AppBlockCodec.blockHash(x));
    }

    @Test
    void survivorsWhoseFirstTimeoutsWereLostStillChangeViewOnceDeliveryResumes() throws Exception {
        startGroup();
        // A is gone with work pending. B and C each time out view 0; the network loses both first envelopes.
        poolOf(B).add(message(signers.get(A), "pending", 1));
        poolOf(C).add(message(signers.get(A), "pending", 1));
        timeOut(B);
        timeOut(C);
        int fromB = outbox.get(B).size();
        int fromC = outbox.get(C).size();
        assertThat(currentView(B)).isZero();
        assertThat(currentView(C)).isZero();
        // Delivery resumes: every envelope sent from now on arrives.
        boolean leftB = false;
        boolean leftC = false;
        long deadline = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS + 2_000;
        while (System.currentTimeMillis() < deadline && !(leftB && leftC)) {
            engines[B].proposeTick();
            engines[C].proposeTick();
            Thread.sleep(50);
            // Snapshot the ends first, so an envelope sent while delivering is picked up next round.
            int toB = outbox.get(B).size();
            int toC = outbox.get(C).size();
            deliverRange(B, C, fromB, toB);
            deliverRange(C, B, fromC, toC);
            fromB = toB;
            fromC = toC;
            leftB |= leftViewZero(B);
            leftC |= leftViewZero(C);
        }
        assertThat(leftB).as("B moves past view 0 on the re-sent votes").isTrue();
        assertThat(leftC).as("C moves past view 0 on the re-sent votes").isTrue();
    }

    @Test
    void preparedValueWhoseMessageExpiredIsProposedAgainAndFinalizes() throws Exception {
        startGroup();
        long expiresAt = System.currentTimeMillis() / 1_000 + 2;
        AppBlock x = proposeAndPrepare(signed(signers.get(A), "orders", "short-lived".getBytes(StandardCharsets.UTF_8),
                1, expiresAt));
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits X in view 0", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        waitUntilExpired(expiresAt);
        // A is gone before finalizing. B and C leave view 0; B's timeout carries X's prepared certificate.
        timeOut(B);
        timeOut(C);
        assertThat(lastTimeout(B).preparedQc()).isNotEmpty();
        int fromB = outbox.get(B).size() - 1;
        int fromC = outbox.get(C).size() - 1;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && (engines[B].tipHeight() < 1 || engines[C].tipHeight() < 1)) {
            engines[B].proposeTick();
            engines[C].proposeTick();
            Thread.sleep(25);
            int sentB = outbox.get(B).size();
            int sentC = outbox.get(C).size();
            deliverSince(B, C, fromB);
            deliverSince(C, B, fromC);
            fromB = sentB;
            fromC = sentC;
        }
        assertThat(engines[B].tipHeight()).as("B finalizes the re-proposed prepared value").isEqualTo(1);
        assertThat(engines[C].tipHeight()).as("C accepts it although its message expired").isEqualTo(1);
        AppBlock finalized = ledgers.get(C).block(1).orElseThrow();
        // ADR-068: the recovered value keeps its origin block; the certificate records the later view it was signed
        // in. A loaded machine may time out view 1 too; the same block then finalizes in a later view.
        assertThat(AppBlockCodec.blockHash(finalized)).isEqualTo(AppBlockCodec.blockHash(x));
        assertThat(finalized.view()).isZero();
        assertThat(finalized.cert().scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
        assertThat(finalized.cert().view()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void freshValueWithAnExpiredMessageIsStillRejected() throws Exception {
        startGroup();
        long expiresAt = System.currentTimeMillis() / 1_000 + 2;
        engines[A].proposeTick();
        poolOf(A).add(signed(signers.get(A), "orders", "short-lived".getBytes(StandardCharsets.UTF_8), 1, expiresAt));
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        waitUntilExpired(expiresAt);
        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE); // arrives only after its message expired
        verify(loggers[C], timeout(5_000)).warn("Proposal contains an invalid message at height {} — rejecting block",
                1L);
        assertThat(topics(C)).doesNotContain(ConsensusCodec.TOPIC_PREPARE);
    }

    private static void waitUntilExpired(long expiresAt) throws InterruptedException {
        while (System.currentTimeMillis() / 1_000 <= expiresAt + 1) {
            Thread.sleep(100);
        }
    }

    // ------------------------------------------------------------------

    /** In a later view now, or already finalized height 1 in one (a commit resets the view to 0). */
    private boolean leftViewZero(int member) {
        return currentView(member) >= 1
                || ledgers.get(member).block(1).map(block -> block.view() >= 1).orElse(false);
    }

    private long currentView(int member) {
        return (Long) engines[member].sequencerStatus().get("currentView");
    }

    /** Everything {@code from} sent since {@code index}: delivery has resumed. */
    private void deliverRange(int from, int to, int start, int end) {
        List<AppMessage> sent = outbox.get(from);
        for (AppMessage envelope : new ArrayList<>(sent.subList(start, end))) {
            engines[to].onConsensusMessage(envelope);
        }
    }

    private void deliverSince(int from, int to, int index) {
        List<AppMessage> sent = outbox.get(from);
        for (AppMessage envelope : new ArrayList<>(sent.subList(index, sent.size()))) {
            engines[to].onConsensusMessage(envelope);
        }
    }

    /** A proposes X; B and C prepare; A forms the prepared certificate from A and B and commits. */
    private AppBlock proposeAndPrepare() throws Exception {
        return proposeAndPrepare(message(signers.get(A), "x", 1));
    }

    private AppBlock proposeAndPrepare(AppMessage value) throws Exception {
        engines[A].proposeTick(); // nothing pooled yet: no block
        // The tick is queued; wait until the engine thread ran it, or it could propose X and the next tick, meant
        // to propose, would time that round out once the round timeout had passed.
        engines[A].heldNextHeightProposalIds();
        poolOf(A).add(value);
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("B and C prepare", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE)
                && topics(C).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(B, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate and commits",
                () -> topics(A).contains(ConsensusCodec.TOPIC_PREPARED)
                        && topics(A).contains(ConsensusCodec.TOPIC_COMMIT));
        AppMessage proposal = outbox.get(A).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())).findFirst().orElseThrow();
        return AppBlockCodec.deserializeCanonical(proposal.getBody(), blockMaxBytes);
    }

    /** C learns the prepared certificate and commits; B receives A's and C's commits. */
    private void commitWithoutB() throws Exception {
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        await("C commits", () -> topics(C).contains(ConsensusCodec.TOPIC_COMMIT));
        deliver(A, C, ConsensusCodec.TOPIC_COMMIT);
        deliver(A, B, ConsensusCodec.TOPIC_COMMIT);
        deliver(C, B, ConsensusCodec.TOPIC_COMMIT);
    }

    private void timeOut(int member) throws Exception {
        Thread.sleep(ROUND_TIMEOUT_MS + 100);
        long deadline = System.currentTimeMillis() + 5_000;
        while (!topics(member).contains(ConsensusCodec.TOPIC_TIMEOUT) && System.currentTimeMillis() < deadline) {
            engines[member].proposeTick();
            Thread.sleep(25);
        }
        assertThat(topics(member)).as("timeout from " + member).contains(ConsensusCodec.TOPIC_TIMEOUT);
    }

    private CertifiedConsensusCodec.Timeout lastTimeout(int member) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_TIMEOUT.equals(sent.get(index).getTopic())) {
                return CertifiedConsensusCodec.decodeTimeout(sent.get(index).getBody());
            }
        }
        throw new AssertionError("no timeout from " + member);
    }

    private void deliver(int from, int to, String topic) {
        for (AppMessage envelope : outbox.get(from)) {
            if (topic.equals(envelope.getTopic())) {
                engines[to].onConsensusMessage(envelope);
            }
        }
    }

    private List<String> topics(int member) {
        return outbox.get(member).stream().map(AppMessage::getTopic).toList();
    }

    private List<String> topicsSince(int member, int from) {
        List<AppMessage> sent = outbox.get(member);
        return sent.subList(from, sent.size()).stream().map(AppMessage::getTopic).toList();
    }

    /** Reads the engine's fresh-value rule directly; the engine is idle while the test holds every delivery. */
    private static boolean freshValueAdmitted(AppChainEngine engine, AppBlock block) throws Exception {
        Method method = AppChainEngine.class.getDeclaredMethod("freshValueAdmitted", AppBlock.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(engine, block);
    }

    private void startGroup() {
        List<AppMessageSigner> created = List.of(signer(81), signer(82), signer(83));
        signers.addAll(created.stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex())).toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            ledgers.add(new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class)));
            createEngine(member);
        }
    }

    private void restart(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        createEngine(member);
    }

    private final AppMsgPool[] pools = new AppMsgPool[3];
    private final Logger[] loggers = new Logger[3];
    private long blockMaxBytes;

    private AppMsgPool poolOf(int member) {
        return pools[member];
    }

    private void createEngine(int member) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(signers.get(A).publicKeyHex())
                .threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        blockMaxBytes = config.blockMaxBytes();
        pools[member] = new AppMsgPool(100);
        loggers[member] = mock(Logger.class);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], new Machine(), self,
                new MemberGroup(members, 2), new FixedMode(), ROUND_TIMEOUT_MS, 10, config.blockMaxBytes(),
                (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    outbox.get(member).add(envelope);
                    return envelope;
                }, loggers[member]);
        // Proposals are routed by topic on the full-proposal path, which the ADR-070 D2 fallback still uses.
        engines[member].forceFullFallbackForTesting(true);
    }

    /**
     * B recorded the late prepared certificate and its engine reached the commit decision: the prepared record is
     * written first, then the gate logs its refusal on the same engine thread.
     */
    private void awaitCommitDecision(int member) throws InterruptedException {
        await("prepared certificate recorded",
                () -> ledgers.get(member).metaBytes("consensus_highest_prepared_1") != null);
        verify(loggers[member], timeout(5_000)).info(
                "Not signing a commit at height {} view {}: this member has timed out that view", 1L, 0L);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    private static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "orders", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        return signed(sender, topic, body, sequence, System.currentTimeMillis() / 1_000 + 600);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence,
                                     long expiresAt) {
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

    private static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    private static int seedOf(AppMessageSigner signer) {
        for (int fill = 81; fill <= 83; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    private static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static final class Machine implements AppStateMachine {
        @Override
        public String id() {
            return "commit-after-timeout";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
    private static final class FixedMode implements SequencerMode {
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
