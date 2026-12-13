package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two in-process members (threshold 2) commit heights while committed heights' consensus records are removed. A
 * member that crashes with a vote at the open height restarts, finds that lock (it is never removed), finishes the
 * same block, and never votes for a second value at any height, including old heights whose records are gone.
 */
@Timeout(90)
class ConsensusRecordRestartTest {
    private static final Logger log = LoggerFactory.getLogger(ConsensusRecordRestartTest.class);
    private static final String CHAIN = "consensus-record-restart";

    @TempDir
    Path directory;

    private final Node nodeA = new Node("a", seed(81));
    private final Node nodeB = new Node("b", seed(82));
    private final Set<String> members = Set.of(nodeA.signer.publicKeyHex(), nodeB.signer.publicKeyHex());
    /** Every PREPARE either member ever broadcast, across restarts: node, height, view, block hash. */
    private final List<String[]> prepares = new CopyOnWriteArrayList<>();
    private final List<AppMessage> proposals = new CopyOnWriteArrayList<>();
    private volatile boolean linked = true;

    @AfterEach
    void stop() {
        nodeA.stop();
        nodeB.stop();
    }

    @Test
    void crashAfterCommitAndRemovalRecoversAndNeverVotesTwice() throws Exception {
        start(nodeA, nodeB);
        start(nodeB, nodeA);
        for (long height = 1; height <= 6; height++) {
            commitNext(height);
        }
        for (Node node : List.of(nodeA, nodeB)) {
            for (long height = 1; height <= 4; height++) {
                assertNoRecords(node.ledger, height);
            }
            assertThat(node.ledger.prepareVoteLock(5)).isPresent();
            assertThat(node.ledger.prepareVoteLock(6)).isPresent();
            assertThat(node.ledger.metaBytes(ConsensusRecordKeys.preparedValue(6))).isNotNull();
        }

        // B stops hearing A: A proposes height 7 and spends its one vote, then crashes.
        linked = false;
        submit(7);
        awaitTrue("A locked height 7", () -> nodeA.ledger.prepareVoteLock(7).isPresent());
        byte[] lockedHash = nodeA.ledger.prepareVoteLock(7).orElseThrow().blockHash();
        nodeA.stop();

        // Restart A on the same ledger. Its lock at the open height survived the removals, so it re-gossips the
        // locked proposal instead of building a new block, and the round finishes with exactly that block.
        linked = true;
        startPaused(nodeA, nodeB);
        assertThat(nodeA.ledger.prepareVoteLock(7)).isPresent();

        // Before it ticks, the restarted A is offered a valid competing value for its locked height and view.
        // ADR-070 D10: a compact vote lock keeps the full block beside it; a full lock carries it in the envelope.
        byte[] lockedValue = nodeA.ledger.metaBytes(AppLedgerStore.lockedValueKey(7));
        AppBlock locked = lockedValue != null ? AppBlockCodec.deserialize(lockedValue) : AppBlockCodec.deserialize(
                ConsensusCodec.decodeEnvelope(nodeA.ledger.voteLockEnvelope(7).orElseThrow()).getBody());
        AppBlock competing = new AppBlock(locked.version(), locked.chainId(), locked.height(),
                locked.consensusContextDigest(), locked.view(), locked.prevHash(), locked.l1Slot(),
                locked.l1BlockHash(), locked.timestamp() + 1, locked.messagesRoot(), locked.stateRoot(),
                locked.messages(), locked.proposer(), locked.justification(), locked.cert());
        assertThat(AppBlockCodec.blockHash(competing)).isNotEqualTo(lockedHash);
        nodeA.engine.onConsensusMessage(
                envelope(nodeA, ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(competing)));
        awaitTrue("A refused the competing value", () -> nodeA.engine.splitVotesObserved() == 1);
        startTicker(nodeA);
        awaitTrue("height 7 finalized on both", () -> nodeA.engine.tipHeight() == 7 && nodeB.engine.tipHeight() == 7);
        assertThat(AppBlockCodec.blockHash(nodeA.ledger.block(7).orElseThrow())).isEqualTo(lockedHash);
        assertThat(AppBlockCodec.blockHash(nodeB.ledger.block(7).orElseThrow())).isEqualTo(lockedHash);

        // Old proposals, and a competing value for a height whose records are gone, reach both members again.
        int preparesBeforeReplay = prepares.size();
        List<AppMessage> replay = new ArrayList<>(proposals);
        AppBlock old = nodeA.ledger.block(3).orElseThrow(); // the committed block of the third proposal
        assertThat(old.height()).isEqualTo(3);
        assertNoRecords(nodeA.ledger, 3);
        replay.add(envelope(nodeA, ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(new AppBlock(
                old.version(), old.chainId(), old.height(), old.consensusContextDigest(), old.view(),
                old.prevHash(), old.l1Slot(), old.l1BlockHash(), old.timestamp() + 1, old.messagesRoot(),
                old.stateRoot(), old.messages(), old.proposer(), old.justification(), FinalityCert.empty()))));
        for (AppMessage proposal : replay) {
            nodeA.engine.onConsensusMessage(proposal);
            nodeB.engine.onConsensusMessage(proposal);
        }
        for (long height = 8; height <= 9; height++) {
            commitNext(height); // engine loops are FIFO: the replay was handled before these heights
        }
        assertThat(prepares.subList(preparesBeforeReplay, prepares.size()))
                .allSatisfy(vote -> assertThat(Long.parseLong(vote[1])).isGreaterThanOrEqualTo(8));

        // At most one value per member, height and view over the whole run.
        Map<String, Set<String>> values = new HashMap<>();
        for (String[] vote : prepares) {
            values.computeIfAbsent(vote[0] + "/" + vote[1] + "/" + vote[2], ignored -> new HashSet<>()).add(vote[3]);
        }
        assertThat(values).allSatisfy((slot, hashes) -> assertThat(hashes).as(slot).hasSize(1));
        assertThat(values.keySet()).contains("a/7/0", "b/7/0");

        for (Node node : List.of(nodeA, nodeB)) {
            for (long height = 1; height <= 7; height++) {
                assertNoRecords(node.ledger, height);
            }
            assertThat(node.ledger.prepareVoteLock(8)).isPresent();
            assertThat(node.ledger.prepareVoteLock(9)).isPresent();
        }
        assertThat(nodeA.ledger.stateRoot()).isEqualTo(nodeB.ledger.stateRoot());
    }

    // ------------------------------------------------------------------

    private void commitNext(long height) throws InterruptedException {
        submit(height);
        awaitTrue("height " + height + " finalized on both",
                () -> nodeA.engine.tipHeight() == height && nodeB.engine.tipHeight() == height);
    }

    private void submit(long height) {
        long seq = nodeA.messageSeq.incrementAndGet();
        byte[] body = ("m-" + height).getBytes(StandardCharsets.UTF_8);
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        byte[] signed = AppMessage.signedBodyBytes(CHAIN, "t", nodeA.signer.publicKey(), seq, expiresAt, body);
        AppMessage message = AppMessage.builder()
                .messageId(AppMessage.computeMessageId(CHAIN, "t", nodeA.signer.publicKey(), seq, expiresAt, body))
                .chainId(CHAIN).topic("t").sender(nodeA.signer.publicKey()).senderSeq(seq).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(nodeA.signer.sign(signed))
                .build();
        assertThat(nodeA.pool.add(message)).isEqualTo(AppMsgPool.AddResult.ADDED);
        if (linked) {
            // Gossip: B holds the body too, so it rebuilds A's compact proposal at once (ADR-070) instead of
            // waiting for the need-full fallback.
            nodeB.pool.add(message);
        }
    }

    private void start(Node self, Node peer) {
        startPaused(self, peer);
        startTicker(self);
    }

    private void startPaused(Node self, Node peer) {
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(self.seed))
                .memberKeysHex(members)
                .proposerKeyHex(nodeA.signer.publicKeyHex())
                .threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        self.ledger = new AppLedgerStore(directory.resolve(self.name).toString(),
                LoggerFactory.getLogger("consensus-record-" + self.name), TestStateCommitments.MPF);
        self.pool = new AppMsgPool(100);
        self.engine = new AppChainEngine(config, self.ledger, self.pool, new CountingMachine(), self.signer,
                new MemberGroup(members, 2), new FixedLeader(), 60_000, 100, config.blockMaxBytes(),
                (topic, body) -> broadcast(self, peer, topic, body), log);
        self.engine.setEnvelopeRelay(message -> deliver(peer, message));
    }

    private static void startTicker(Node self) {
        self.ticker = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    self.engine.proposeTick();
                    Thread.sleep(50);
                } catch (InterruptedException stopped) {
                    return;
                } catch (RuntimeException closed) {
                    return;
                }
            }
        }, "ticker-" + self.name);
        self.ticker.setDaemon(true);
        self.ticker.start();
    }

    private AppMessage broadcast(Node self, Node peer, String topic, byte[] body) {
        AppMessage message = envelope(self, topic, body);
        if (ConsensusCodec.TOPIC_PREPARE.equals(topic)) {
            CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(body);
            prepares.add(new String[]{self.name, Long.toString(vote.height()), Long.toString(vote.view()),
                    HexUtil.encodeHexString(vote.blockHash())});
        } else if (ConsensusCodec.TOPIC_PROPOSE.equals(topic) || ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(topic)) {
            proposals.add(message);
        }
        deliver(peer, message);
        return message;
    }

    private void deliver(Node peer, AppMessage message) {
        AppChainEngine engine = peer.engine;
        if (linked && engine != null) {
            try {
                engine.onConsensusMessage(message);
            } catch (RuntimeException stopped) {
                // the peer is restarting
            }
        }
    }

    private static AppMessage envelope(Node self, String topic, byte[] body) {
        long seq = self.envelopeSeq.incrementAndGet();
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        byte[] signed = AppMessage.signedBodyBytes(CHAIN, topic, self.signer.publicKey(), seq, expiresAt, body);
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(CHAIN, topic, self.signer.publicKey(), seq, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(self.signer.publicKey()).senderSeq(seq).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(self.signer.sign(signed))
                .build();
    }

    private static void assertNoRecords(AppLedgerStore ledger, long height) {
        for (byte[] key : ConsensusRecordKeys.exactKeys(height)) {
            assertThat(ledger.metaBytes(new String(key, StandardCharsets.UTF_8)))
                    .as(new String(key, StandardCharsets.UTF_8)).isNull();
        }
        for (byte[] prefix : ConsensusRecordKeys.suffixedPrefixes(height)) {
            assertThat(ledger.metaEntries(new String(prefix, StandardCharsets.UTF_8), 10)).isEmpty();
        }
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    private static byte[] seed(int value) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) value);
        return seed;
    }

    private static final class Node {
        final String name;
        final byte[] seed;
        final AppMessageSigner signer;
        final AtomicLong messageSeq = new AtomicLong();
        final AtomicLong envelopeSeq = new AtomicLong(1_000_000);
        volatile AppLedgerStore ledger;
        volatile AppMsgPool pool;
        volatile AppChainEngine engine;
        volatile Thread ticker;

        Node(String name, byte[] seed) {
            this.name = name;
            this.seed = seed;
            this.signer = new AppMessageSigner(HexUtil.encodeHexString(seed));
        }

        /** Stop like a crash: no graceful hand-off, only the durable ledger survives. */
        void stop() {
            Thread currentTicker = ticker;
            ticker = null;
            if (currentTicker != null) {
                currentTicker.interrupt();
                try {
                    currentTicker.join(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            AppChainEngine currentEngine = engine;
            engine = null;
            if (currentEngine != null) {
                currentEngine.close();
                currentEngine.closeCompletion().toCompletableFuture().orTimeout(10, TimeUnit.SECONDS).join();
            }
            AppLedgerStore currentLedger = ledger;
            ledger = null;
            if (currentLedger != null) {
                currentLedger.close();
            }
        }
    }

    /** Writes one key per message so every block has a distinct state root. */
    private static final class CountingMachine implements AppStateMachine {
        @Override
        public String id() {
            return "consensus-record-counter";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.block().messages()) {
                writer.put(message.getMessageId(), message.getBody());
            }
        }
    }

    /** The configured proposer leads every view-0 height (the engine's built-in fixed mode). */
    private static final class FixedLeader implements SequencerMode {
        @Override
        public String id() {
            return FixedSequencerMode.ID;
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return true;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
