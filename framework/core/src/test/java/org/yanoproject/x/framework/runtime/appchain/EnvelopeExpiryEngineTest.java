package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * ADR-071 D5 on the engine: rule E1 in the candidate builder and in every path that accepts a block (fresh votes,
 * re-proposals, catch-up and replay; a compact proposal is judged on the fresh-vote path once rebuilt), and rule E2,
 * the bounded dedupe set, across restart, catch-up from genesis, a snapshot restore and a discarded round (T7, T8,
 * T12; I6, I12, I13). Expected values are the ADR's boundary cases.
 */
@Timeout(60)
class EnvelopeExpiryEngineTest {

    private static final String CHAIN = "envelope-expiry";
    private static final long TTL = 60;
    private static final String E1_REFUSAL =
            "{} carries an envelope outside its expiry window at its own time — rejecting";
    private static final String E2_REFUSAL = "{} replays an already-finalized message identity — rejecting";

    @TempDir
    Path directory;

    private final AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(filled(41)));
    private final AppMessageSigner other = new AppMessageSigner(HexUtil.encodeHexString(filled(42)));
    private final AtomicLong sequence = new AtomicLong(1);
    private final List<Node> nodes = new ArrayList<>();
    /** A scratch store in which the tests compute the expected state roots. */
    private AppLedgerStore roots;

    private record Node(AppChainEngine engine, AppLedgerStore ledger, AppMsgPool pool, Logger log) {
    }

    @BeforeEach
    void openRoots() {
        roots = new AppLedgerStore(directory.resolve("roots").toString(), mock(Logger.class));
    }

    @AfterEach
    void closeAll() throws Exception {
        for (Node node : nodes) {
            close(node);
        }
        roots.close();
    }

    /**
     * T8 boundary (r3): max-ttl-seconds 60, first inclusion at 100,000 ms (ts 100, expiresAt 160), a replay in a
     * candidate at 160,999 ms (ts 160). E1 admits it there, so only the dedupe set refuses it. Once a block with
     * ts 161 is final the set drops the id, and from then on E1 refuses it.
     */
    @Test
    void theDedupeSetRefusesAReplayAtTheLastSecondE1AdmitsAndE1RefusesItAfter() throws Exception {
        Node node = node("a", 1);
        AppMessage message = message(160);
        AppBlock first = certify(build(null, 100_000, List.of(message)), signer);
        catchUp(node, first, 1);
        assertThat(node.ledger.envelopeDedupeSet()).containsEntry(message.getMessageIdHex(), 160L);

        assertThat(EnvelopeExpiry.admits(message, 160_999, TTL)).isTrue();
        AppBlock replay = build(first, 160_999, List.of(message));
        node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(certify(replay, signer))));
        verify(node.log, timeout(5_000)).warn(E2_REFUSAL, "Catch-up block");
        node.engine.onConsensusMessage(repropose(replay));
        verify(node.log, timeout(5_000)).warn(E2_REFUSAL, "Re-proposal");
        assertThat(node.ledger.tipHeight()).isEqualTo(1);

        AppBlock second = certify(build(first, 160_999, List.of()), signer);
        catchUp(node, second, 2);
        assertThat(node.ledger.envelopeDedupeSet()).containsKey(message.getMessageIdHex());
        AppBlock third = certify(build(second, 161_000, List.of()), signer);
        catchUp(node, third, 3);
        assertThat(node.ledger.envelopeDedupeSet()).doesNotContainKey(message.getMessageIdHex());

        AppBlock late = build(third, 161_000, List.of(message));
        node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(certify(late, signer))));
        verify(node.log, timeout(5_000)).warn(E1_REFUSAL, "Catch-up block");
        assertThat(node.ledger.tipHeight()).isEqualTo(3);
    }

    /** T7 on catch-up and re-proposals: the bounds in seconds against the block's own timestamp. */
    @Test
    void catchUpAndReproposalsApplyE1AtTheBlocksOwnTime() throws Exception {
        Node node = node("a", 1);
        long ts = 1_000;
        for (long expiresAt : new long[] {ts - 1, ts + TTL + 1, 0, Long.MAX_VALUE}) {
            AppBlock invalid = build(null, ts * 1_000 + 999, List.of(message(expiresAt)));
            node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(certify(invalid, signer))));
            node.engine.onConsensusMessage(repropose(invalid));
        }
        verify(node.log, timeout(5_000).times(4)).warn(E1_REFUSAL, "Catch-up block");
        verify(node.log, timeout(5_000).times(4)).warn(E1_REFUSAL, "Re-proposal");
        assertThat(node.ledger.tipHeight()).isZero();

        // Both bounds are inclusive: expiresAt = ts and expiresAt - ts = max-ttl-seconds.
        AppBlock lowest = build(null, ts * 1_000 + 999, List.of(message(ts), message(ts + TTL)));
        node.engine.onConsensusMessage(repropose(lowest));
        verify(node.log, timeout(5_000)).warn("Re-proposal at height {} view {} carries no valid NewView with a "
                + "prepared certificate — rejecting", 1L, 1L);
        catchUp(node, certify(lowest, signer), 1);
    }

    /** T7 on fresh votes: a proposal is refused for E1 although this voter's clock alone would admit it. */
    @Test
    void freshProposalsApplyE1AtTheBlocksOwnTime() throws Exception {
        Node node = node("a", 1);
        long blockMs = (System.currentTimeMillis() / 1_000 + 4) * 1_000;
        node.engine.setWallClock(() -> blockMs);
        long ts = blockMs / 1_000;
        // Each is unexpired on the voter's clock (expiresAt 0 never expires there), so only E1 refuses them.
        for (long expiresAt : new long[] {ts - 1, ts + TTL + 1, 0, Long.MAX_VALUE}) {
            node.engine.onConsensusMessage(proposal(build(null, blockMs, List.of(message(expiresAt)))));
        }
        verify(node.log, timeout(5_000).times(4)).warn(E1_REFUSAL, "Proposal");
        assertThat(node.ledger.tipHeight()).isZero();

        AppMessage lowest = message(ts);
        AppBlock first = build(null, blockMs, List.of(lowest));
        node.engine.onConsensusMessage(proposal(first));
        awaitTip(node, 1);
        AppBlock second = build(first, blockMs, List.of(message(ts + TTL)));
        node.engine.onConsensusMessage(proposal(second));
        awaitTip(node, 2);

        node.engine.onConsensusMessage(proposal(build(second, blockMs, List.of(lowest))));
        verify(node.log, timeout(5_000)).warn(E2_REFUSAL, "Proposal");
        assertThat(node.ledger.tipHeight()).isEqualTo(2);
    }

    /**
     * The builder judges E1 at the candidate's timestamp, which leads this proposer's clock when the parent does: an
     * envelope still live on the clock but expired at the candidate's time is dropped, and one stamped further ahead
     * than max-ttl-seconds stays pooled until a later block can carry it.
     */
    @Test
    void theBuilderSelectsOnlyWhatE1AdmitsAtTheCandidatesOwnTime() throws Exception {
        Node node = node("a", 1);
        long clock = (System.currentTimeMillis() / 1_000) * 1_000;
        AtomicLong wallClock = new AtomicLong(clock);
        node.engine.setWallClock(wallClock::get);
        long parentMs = clock + 3_000;
        AppBlock parent = certify(build(null, parentMs, List.of()), signer);
        catchUp(node, parent, 1);

        long candidate = parentMs / 1_000;
        AppMessage expiredAtCandidate = message(candidate - 1);
        AppMessage admitted = message(candidate + TTL);
        AppMessage tooFar = message(candidate + TTL + 1);
        assertThat(expiredAtCandidate.isExpired(clock / 1_000)).isFalse();
        for (AppMessage pooled : List.of(expiredAtCandidate, admitted, tooFar)) {
            assertThat(node.pool.add(pooled)).isEqualTo(AppMsgPool.AddResult.ADDED);
        }

        node.engine.proposeTick();
        awaitTip(node, 2);
        assertThat(ids(node.ledger.block(2).orElseThrow().messages())).containsExactly(admitted.getMessageIdHex());
        assertThat(node.ledger.block(2).orElseThrow().timestamp()).isEqualTo(parentMs);
        await(() -> node.pool.size() == 1);
        assertThat(node.pool.get(tooFar.getMessageIdHex())).isNotNull();

        wallClock.set(parentMs + 1_000);
        node.engine.proposeTick();
        awaitTip(node, 3);
        assertThat(ids(node.ledger.block(3).orElseThrow().messages())).containsExactly(tooFar.getMessageIdHex());
    }

    /**
     * An envelope stamped too far ahead for the candidate takes no message slot: with room for one message, the
     * builder skips it in the pool and carries the admissible one behind it.
     */
    @Test
    void anEnvelopeTooFarAheadTakesNoSlotInTheCandidate() throws Exception {
        Node node = node(directory.resolve("a"), 1, 1);
        long clock = (System.currentTimeMillis() / 1_000) * 1_000;
        node.engine.setWallClock(() -> clock);
        AppBlock parent = certify(build(null, clock, List.of()), signer);
        catchUp(node, parent, 1);

        long candidate = clock / 1_000;
        AppMessage tooFar = message(candidate + TTL + 1);
        AppMessage admitted = message(candidate + TTL);
        assertThat(node.pool.add(tooFar)).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(node.pool.add(admitted)).isEqualTo(AppMsgPool.AddResult.ADDED);

        node.engine.proposeTick();
        awaitTip(node, 2);
        assertThat(ids(node.ledger.block(2).orElseThrow().messages())).containsExactly(admitted.getMessageIdHex());
        assertThat(node.pool.get(tooFar.getMessageIdHex())).isNotNull();
    }

    /**
     * T8 and T12 (I13): a node restored from a snapshot, a restarted node and a node that replayed from genesis hold
     * the same dedupe set and root, refuse the same replays, and drop the same ids at the same block.
     */
    @Test
    void snapshotRestartAndGenesisReplayHoldTheSameDedupeSet() throws Exception {
        Node origin = node("origin", 1);
        AppMessage longer = message(160);
        AppMessage shorter = message(130);
        AppBlock first = certify(build(null, 100_000, List.of(longer, shorter)), signer);
        catchUp(origin, first, 1);
        SortedMap<String, Long> expected = origin.ledger.envelopeDedupeSet();
        assertThat(expected).containsOnlyKeys(longer.getMessageIdHex(), shorter.getMessageIdHex());

        Path snapshot = directory.resolve("snapshot");
        origin.ledger.createSnapshot(snapshot.toString());
        Node restored = node(snapshot, 1);
        Node replayed = node("replayed", 1);
        catchUp(replayed, first, 1);
        close(origin);
        nodes.remove(origin);
        Node restarted = node("origin", 1);

        AppBlock replay = certify(build(first, 129_999, List.of(shorter)), signer);
        for (Node node : List.of(restored, replayed, restarted)) {
            assertThat(node.ledger.tipHeight()).isEqualTo(1);
            assertThat(node.ledger.envelopeDedupeSet()).isEqualTo(expected);
            assertThat(node.ledger.stateRoot()).isEqualTo(first.stateRoot());
            node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(replay)));
            verify(node.log, timeout(5_000)).warn(E2_REFUSAL, "Catch-up block");
            assertThat(node.ledger.tipHeight()).isEqualTo(1);
        }

        AppBlock second = certify(build(first, 131_000, List.of()), signer);
        for (Node node : List.of(restored, replayed, restarted)) {
            catchUp(node, second, 2);
            assertThat(node.ledger.envelopeDedupeSet()).containsOnlyKeys(longer.getMessageIdHex());
            assertThat(node.ledger.stateRoot()).isEqualTo(second.stateRoot());
        }
    }

    /** T12 rollback: a prepared value that never finalizes leaves nothing in the dedupe set. */
    @Test
    void aDiscardedRoundLeavesTheDedupeSetUnchanged() throws Exception {
        Node node = node("a", 2);
        long blockMs = (System.currentTimeMillis() / 1_000 + 4) * 1_000;
        node.engine.setWallClock(() -> blockMs);
        AppMessage prepared = message(blockMs / 1_000 + 10);
        node.engine.onConsensusMessage(proposal(build(null, blockMs, List.of(prepared))));
        verify(node.log, timeout(5_000)).info("Prepared app block: height={}, view={}, hash={}", 1L, 0L,
                HexUtil.encodeHexString(AppBlockCodec.blockHash(build(null, blockMs, List.of(prepared)))));

        AppBlock certified = certify(build(null, blockMs, List.of()), signer, other);
        catchUp(node, certified, 1);
        assertThat(node.ledger.envelopeDedupeSet()).isEmpty();

        AppBlock carrying = build(certified, blockMs, List.of(prepared));
        node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(certify(carrying, signer, other))));
        awaitTip(node, 2);
        assertThat(node.ledger.envelopeDedupeSet()).containsOnlyKeys(prepared.getMessageIdHex());
    }

    // ------------------------------------------------------------------

    private Node node(String name, int threshold) {
        return node(directory.resolve(name), threshold);
    }

    private Node node(Path path, int threshold) {
        return node(path, threshold, 100);
    }

    private Node node(Path path, int threshold, int maxBlockMessages) {
        Set<String> members = threshold == 1 ? Set.of(signer.publicKeyHex())
                : Set.of(signer.publicKeyHex(), other.publicKeyHex());
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(filled(41)))
                .memberKeysHex(members).proposerKeyHex(signer.publicKeyHex()).threshold(threshold)
                .maxTtlSeconds(TTL)
                // The engine runs the test's own sequencer, so the profile commits its mode (ADR-073 D9).
                .pluginSettings(Map.of("sequencer.mode", SEQUENCER))
                .stateCommitmentIdentity(TestStateCommitments.MPF).build();
        Logger log = mock(Logger.class);
        AppLedgerStore ledger = new AppLedgerStore(path.toString(), log);
        AppMsgPool pool = new AppMsgPool(100);
        AppChainEngine engine = new AppChainEngine(config, ledger, pool, new NoOpMachine(), signer,
                new MemberGroup(members, threshold), new AlwaysSequencer(), 60_000, maxBlockMessages,
                config.blockMaxBytes(),
                (topic, body) -> null, log);
        Node node = new Node(engine, ledger, pool, log);
        nodes.add(node);
        return node;
    }

    private static void close(Node node) throws Exception {
        node.engine.close();
        node.engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        node.ledger.close();
    }

    private AppChainConfig rootsConfig() {
        return AppChainConfig.builder(CHAIN).signingKeyHex(HexUtil.encodeHexString(filled(41)))
                .memberKeysHex(Set.of(signer.publicKeyHex())).proposerKeyHex(signer.publicKeyHex()).threshold(1)
                .maxTtlSeconds(TTL).pluginSettings(Map.of("sequencer.mode", SEQUENCER))
                .stateCommitmentIdentity(TestStateCommitments.MPF).build();
    }

    /**
     * An unsigned block after {@code parent} (null for height 1) whose state root is what a member computes for it:
     * the genesis markers at height 1, then the block's entry (ADR-071 D1); the test machine writes nothing.
     */
    private AppBlock build(AppBlock parent, long timestampMs, List<AppMessage> messages) {
        long height = parent == null ? 1 : parent.height() + 1;
        byte[] parentRoot = parent == null ? new byte[32] : parent.stateRoot();
        MpfTrie trie = parent == null ? new MpfTrie(roots.mpfNodeStore())
                : new MpfTrie(roots.mpfNodeStore(), parentRoot);
        if (parent == null) {
            AppStateWriter writer = TestStateCommitments.writer(trie);
            AppChainConfig config = rootsConfig();
            new StateCommitmentGuard(TestStateCommitments.MPF).apply(1, writer);
            new ConsensusProfileGuard(EffectsSettings.from(config).consensusProfile(config)).apply(1, writer);
            new ObservationProfileGuard(ObservationProfileV1.disabled()).apply(1, writer);
        }
        byte[] messagesRoot = AppBlockCodec.messagesRoot(messages);
        trie.put(FinalizedBlockMessageRootIndex.blockKey(height), new FinalizedBlockMessageRootIndex.BlockRecord(
                messagesRoot, messages.size(), new byte[32], 0, timestampMs, parentRoot).canonicalBytes());
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height,
                parent == null ? AppBlock.GENESIS_PREV_HASH : AppBlockCodec.blockHash(parent), 0, new byte[0],
                timestampMs, messagesRoot, trie.getRootHash(), messages, signer.publicKey(), FinalityCert.empty());
    }

    private static AppBlock certify(AppBlock block, AppMessageSigner... signers) {
        byte[] digest = ConsensusDigests.commit(block, block.view());
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (AppMessageSigner each : signers) {
            signatures.add(new FinalityCert.Signature(each.publicKey(), each.sign(digest)));
        }
        return block.withCert(new FinalityCert(FinalityCert.SCHEME_ED25519, signatures));
    }

    private static void catchUp(Node node, AppBlock block, long expectedTip) throws InterruptedException {
        node.engine.onCertifiedBlocks(List.of(AppBlockCodec.serialize(block)));
        awaitTip(node, expectedTip);
    }

    private AppMessage proposal(AppBlock block) {
        return envelope(ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(block),
                System.currentTimeMillis() / 1_000 + 600);
    }

    /** A re-proposal for view 1 whose NewView is not valid: E1 and E2 are judged before the NewView. */
    private AppMessage repropose(AppBlock block) {
        return envelope(ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(1, new byte[] {1}, AppBlockCodec.serialize(block)),
                System.currentTimeMillis() / 1_000 + 600);
    }

    private AppMessage message(long expiresAt) {
        return envelope("payload", ("m" + sequence.get()).getBytes(StandardCharsets.UTF_8), expiresAt);
    }

    private AppMessage envelope(String topic, byte[] body, long expiresAt) {
        long seq = sequence.getAndIncrement();
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, signer.publicKey(), seq, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, signer.publicKey(), seq, expiresAt, body))
                .chainId(CHAIN).topic(topic).sender(signer.publicKey()).senderSeq(seq).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(signer.sign(signedBody))
                .build();
    }

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    private static void awaitTip(Node node, long expected) throws InterruptedException {
        await(() -> node.ledger.tipHeight() == expected);
        assertThat(node.ledger.tipHeight()).isEqualTo(expected);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static final class NoOpMachine implements AppStateMachine {
        @Override
        public String id() {
            return "envelope-expiry-test";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    private static final String SEQUENCER = "envelope-expiry-test";

    private static final class AlwaysSequencer implements SequencerMode {
        @Override
        public String id() {
            return SEQUENCER;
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
