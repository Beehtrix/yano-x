package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.PendingMessageStatus;
import org.yanoproject.x.framework.api.appchain.PoolFullException;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.config.AppChainConfigParser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Messages a node answered 202 for but that were never finalized (ADR 008.1.1, I1.2b and I1.2c): the local soft
 * limit, the purge at commit, re-sequencing of own orphans, and first-sighting order on the inbound path.
 */
@Timeout(180)
class AcceptedMessageLossTest {
    private static final String TOPIC = "orders";

    @TempDir
    Path directory;

    /** I1.2b: a local submission is refused at the soft limit; relayed copies may still fill the pool. */
    @Test
    void localSubmissionsStopAtTheSoftLimitWhileRelayedCopiesStillPool() throws Exception {
        try (Node node = follower("soft-limit", 61, builder -> builder.poolMaxMessages(8).maxBlockMessages(8))) {
            for (int index = 0; index < 6; index++) {
                node.runtime.submit(TOPIC, new byte[] {(byte) index});
            }
            assertThatThrownBy(() -> node.runtime.submit(TOPIC, new byte[] {99}))
                    .isInstanceOf(PoolFullException.class)
                    .hasMessageContaining("local submission limit (6 of 8 messages)");

            AppMessageSigner peer = new AppMessageSigner(HexFormat.of().formatHex(seed(161)));
            for (int seq = 1; seq <= 3; seq++) {
                node.runtime.onInboundMessages(List.of(signed(peer, "soft-limit", seq, new byte[] {(byte) seq})));
            }
            assertThat(node.runtime.pendingMessagesForTesting()).as("relayed copies fill the pool to capacity")
                    .hasSize(8);
            assertThat(drops(node.runtime)).containsEntry("pool_soft_limit", 1L).containsEntry("pool_full", 1L);
            assertThat(node.runtime.status()).containsEntry("poolLocalSubmitLimit", 6);
        }
    }

    /**
     * I1.2c, deterministically: thread 1 has marked N seen and is held before pooling it; thread 2 skips N as a
     * duplicate and must not pool or relay N+1 before thread 1 pooled N. Without the sender stripe thread 2 pools
     * N+1 first, and a block cut then holds N+1 without N.
     */
    @Test
    void inboundCopiesArePooledAndRelayedInFirstSightingOrder() throws Exception {
        try (Node node = follower("sighting-order", 62, builder -> { })) {
            AppMessageSigner peer = new AppMessageSigner(HexFormat.of().formatHex(seed(162)));
            AppMessage first = signed(peer, "sighting-order", 10, new byte[] {1});
            AppMessage second = signed(peer, "sighting-order", 11, new byte[] {2});
            CountDownLatch firstSighted = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            node.runtime.afterInboundSightingForTesting = message -> {
                if (message.getMessageIdHex().equals(first.getMessageIdHex())) {
                    firstSighted.countDown();
                    await(release);
                }
            };
            ExecutorService inbound = Executors.newFixedThreadPool(2);
            try {
                var one = inbound.submit(() -> node.runtime.onInboundMessages(List.of(first)));
                assertThat(firstSighted.await(10, TimeUnit.SECONDS)).isTrue();
                Thread[] two = new Thread[1];
                var other = inbound.submit(() -> {
                    two[0] = Thread.currentThread();
                    node.runtime.onInboundMessages(List.of(first, second));
                });
                awaitTrue("the second thread waits on the sender stripe", () -> {
                    Thread thread = two[0];
                    return thread != null && thread.getState() == Thread.State.WAITING || other.isDone();
                });
                assertThat(ids(node.runtime.pendingMessagesForTesting())).as("N+1 not pooled before N")
                        .doesNotContain(second.getMessageIdHex());
                release.countDown();
                one.get(10, TimeUnit.SECONDS);
                other.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                inbound.shutdownNow();
            }
            assertThat(ids(node.runtime.pendingMessagesForTesting()))
                    .containsExactly(first.getMessageIdHex(), second.getMessageIdHex());
            assertThat(ids(node.transport.relayed(m -> Arrays.equals(m.getSender(), first.getSender()))))
                    .containsExactly(first.getMessageIdHex(), second.getMessageIdHex());
        }
    }

    /**
     * I1.2b end to end on two members: the proposer's full pool drops the relayed copy of the follower's message
     * m1 and the follower's m2 is finalized first. The follower purges the now-stale entries at commit, sequences
     * m1 again under a new seq, and that copy is finalized exactly once; the old id points to it.
     */
    @Test
    void relayedCopyDroppedByAFullPoolIsResequencedAndFinalizedOnce() throws Exception {
        relayedCopyDroppedByAFullPool(false);
    }

    /** The same on a chain with {@code message.enforce-sender-seq}: the new copy is an ordinary envelope. */
    @Test
    void relayedCopyDroppedByAFullPoolIsResequencedOnAnEnforcingChain() throws Exception {
        relayedCopyDroppedByAFullPool(true);
    }

    private void relayedCopyDroppedByAFullPool(boolean enforce) throws Exception {
        String chain = "resequence-" + enforce;
        try (Cluster cluster = new Cluster(chain, 63, enforce)) {
            Node proposer = cluster.proposer;
            Node follower = cluster.follower;
            // A stale-to-be copy only the follower pools: signed by the proposer, below its future floor.
            AppMessageSigner proposerKey = new AppMessageSigner(HexFormat.of().formatHex(seed(63)));
            AppMessage strayCopy = signed(proposerKey, chain, 1_000, new byte[] {'x'});
            cluster.toProposer.drop(m -> m.getMessageIdHex().equals(strayCopy.getMessageIdHex()));
            follower.runtime.onInboundMessages(List.of(strayCopy));
            assertThat(ids(follower.runtime.pendingMessagesForTesting())).contains(strayCopy.getMessageIdHex());

            // m1 reaches the proposer only once its pool is full.
            byte[] bodyOne = {'m', '1'};
            CountDownLatch proposerFull = new CountDownLatch(1);
            cluster.toProposer.holdUntil(m -> Arrays.equals(m.getBody(), bodyOne), proposerFull);
            long tip = awaitNextBlock(proposer.runtime, () -> proposer.runtime.submit(TOPIC, new byte[] {'w'}));
            // The block is readable just before its message leaves the proposer's pool, whose four slots the burst
            // below must fill.
            awaitTrue("w left the proposer's pool", () -> proposer.runtime.pendingMessagesForTesting().isEmpty());
            // No block commits (and frees a slot) until the full pool has dropped m1: the proposer's consensus traffic
            // to the follower, whose votes every block needs, waits for that drop.
            CountDownLatch m1Dropped = new CountDownLatch(1);
            cluster.toFollower.holdUntil(
                    m -> m.getTopic().startsWith(AppChainSystemTopics.CONSENSUS_DIFFUSION_PREFIX), m1Dropped);
            String idOne = follower.runtime.submit(TOPIC, bodyOne);
            for (int index = 0; index < 4; index++) {
                proposer.runtime.submit(TOPIC, new byte[] {'p', (byte) index});
            }
            assertThat(proposer.runtime.tipHeight()).as("still inside one block interval").isEqualTo(tip);
            proposerFull.countDown();
            awaitTrue("the proposer's full pool dropped m1", () -> drops(proposer.runtime).getOrDefault(
                    "pool_full", 0L) >= 1);
            m1Dropped.countDown();
            // Room means the burst has left the proposer's pool, not only that its block is readable: m2's one relayed
            // copy would be dropped too, and nothing from this sender would finalize to show m1 orphaned.
            awaitTrue("the burst finalized and the pool has room again", () -> proposer.runtime.tipHeight() > tip
                    && follower.runtime.tipHeight() > tip && proposer.runtime.pendingMessagesForTesting().isEmpty());

            String idTwo = follower.runtime.submit(TOPIC, new byte[] {'m', '2'});
            awaitTrue("m2 final on both", () -> isFinal(proposer.runtime, idTwo) && isFinal(follower.runtime, idTwo));

            awaitTrue("m1 re-sequenced and final on both", () -> {
                PendingMessageStatus status = follower.runtime.pendingMessageStatus(hex(idOne)).orElse(null);
                return status != null && status.state() == PendingMessageStatus.State.RESEQUENCED
                        && isFinal(proposer.runtime, status.currentMessageId())
                        && isFinal(follower.runtime, status.currentMessageId());
            });
            String idAgain = follower.runtime.pendingMessageStatus(hex(idOne)).orElseThrow().currentMessageId();
            assertThat(idAgain).isNotEqualTo(idOne);
            assertThat(isFinal(follower.runtime, idOne)).as("the orphan itself is never finalized").isFalse();
            AppMessage again = finalizedMessage(follower.runtime, idAgain);
            assertThat(again.getBody()).containsExactly(bodyOne);
            assertThat(again.getSenderSeq()).isGreaterThan(finalizedMessage(follower.runtime, idTwo).getSenderSeq());

            // Exactly once: a few more blocks change nothing.
            for (int index = 0; index < 2; index++) {
                awaitNextBlock(proposer.runtime, () -> proposer.runtime.submit(TOPIC, new byte[] {'z'}));
            }
            assertThat(finalizedBodies(follower.runtime, bodyOne)).isEqualTo(1);
            assertThat(follower.runtime.status().get("ownMessages")).asInstanceOf(
                    InstanceOfAssertFactories.MAP).containsEntry("resequenced", 1L);
            assertThat(drops(follower.runtime)).containsEntry("own_orphaned", 1L)
                    .containsKey("stale_purged");
            assertThat(ids(follower.runtime.pendingMessagesForTesting()))
                    .as("the stale copy was purged at commit").doesNotContain(strayCopy.getMessageIdHex());
            assertThat(isFinal(proposer.runtime, strayCopy.getMessageIdHex())).isFalse();
        }
    }

    /** I1.2b: an orphan is sequenced again once, under a new seq, and its old id aliases the new one. */
    @Test
    void orphanIsResequencedOnceWithAlias() throws Exception {
        try (Node node = proposer("orphan-single", 64, builder -> { })) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(64)));
            // Accepted, then lost everywhere: tracked as own pending but never pooled.
            AppMessage lost = signed(key, "orphan-single", 1_000, new byte[] {'l'});
            node.runtime.ownPendingForTesting().track(lost, null);
            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final", () -> isFinal(node.runtime, trigger));
            awaitTrue("lost re-sequenced and final", () -> node.runtime.pendingMessageStatus(hex(
                    lost.getMessageIdHex())).map(status -> isFinal(node.runtime, status.currentMessageId()))
                    .orElse(false));
            String again = node.runtime.pendingMessageStatus(hex(lost.getMessageIdHex())).orElseThrow()
                    .currentMessageId();
            assertThat(finalizedMessage(node.runtime, again).getSenderSeq()).isGreaterThan(1_000);
            awaitNextBlock(node.runtime, () -> node.runtime.submit(TOPIC, new byte[] {'z'}));
            assertThat(finalizedBodies(node.runtime, new byte[] {'l'})).isEqualTo(1);
            assertThat(resequenced(node.runtime)).isEqualTo(1L);
        }
    }

    /**
     * I1.2b: the old id of a re-sequenced message still resolves to its finalized copy after the message's expiry.
     * The benchmark audit read the accepted ids after their TTL: the expiry sweep had dropped every alias, so the old
     * ids of copies that were finalized and executed answered a plain 404, the same as an unknown id.
     */
    @Test
    void aliasOfAFinalizedCopyOutlivesTheMessageExpiry() throws Exception {
        try (Node node = proposer("orphan-alias-expiry", 67, builder -> { })) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(67)));
            long expiresAt = System.currentTimeMillis() / 1000 + 600;
            AppMessage lost = signed(key, "orphan-alias-expiry", 1_000, new byte[] {'l'}, expiresAt);
            node.runtime.ownPendingForTesting().track(lost, null);
            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final", () -> isFinal(node.runtime, trigger));
            awaitTrue("lost re-sequenced and final", () -> node.runtime.pendingMessageStatus(hex(
                    lost.getMessageIdHex())).map(status -> isFinal(node.runtime, status.currentMessageId()))
                    .orElse(false));
            String again = node.runtime.pendingMessageStatus(hex(lost.getMessageIdHex())).orElseThrow()
                    .currentMessageId();

            // The runtime's periodic sweep, run once past the message's expiry.
            node.runtime.ownPendingForTesting().sweepExpired(expiresAt + 1);

            assertThat(node.runtime.pendingMessageStatus(hex(lost.getMessageIdHex())))
                    .as("the old id still names the finalized copy")
                    .hasValueSatisfying(status -> {
                        assertThat(status.state()).isEqualTo(PendingMessageStatus.State.RESEQUENCED);
                        assertThat(status.currentMessageId()).isEqualTo(again);
                    });
            assertThat(isFinal(node.runtime, again)).isTrue();
        }
    }

    /**
     * Zero loss of 202-accepted messages, end to end on three members: overload, a view change and the expiry sweep.
     * F goes down; a burst at the ingress I gets 202s up to its local limit and 429s after it. The backup B's full
     * pool drops the relayed copies of the last two 202s, and B, leading after the view change, finalizes the rest.
     * I's next messages, finalized by B, orphan those two: I sequences them again; the first new copy is lost on the
     * way to B as well, is orphaned in turn and sequenced a second time. After the sweep runs past every expiry, each
     * id I answered 202 for resolves to a message finalized exactly once, directly or through its current id.
     * Fails without aliases that outlive the expiry: the old ids of the re-sequenced copies answer as unknown.
     */
    @Test
    void everyAcceptedMessageEndsFinalThroughOverloadViewChangeAndExpiry() throws Exception {
        try (Mesh mesh = new Mesh("zero-loss", 74)) {
            AppLedgerRuntime ingress = mesh.ingress().runtime;
            AppLedgerRuntime backup = mesh.backup().runtime;
            Overload overload = overloadThroughAViewChange(mesh);
            Map<String, byte[]> accepted = overload.accepted();
            List<byte[]> refused = overload.refused();
            AppMessage firstOrphan = overload.firstOrphan();
            // The first new copy of the first orphan is lost on its way to B, as in B's full pool.
            AtomicReference<AppMessage> lostCopy = new AtomicReference<>();
            mesh.dropToBackup(message -> Arrays.equals(message.getBody(), firstOrphan.getBody())
                    && message.getSenderSeq() != firstOrphan.getSenderSeq() && lostCopy.compareAndSet(null, message));

            // More load: B finalizes I's later seqs, which orphans the two.
            for (int index = 0; index < 4; index++) {
                byte[] body = {'b', (byte) index};
                accepted.put(ingress.submit(TOPIC, body), body);
            }
            awaitTrue("every 202 resolves to a message finalized on I and B", () -> accepted.keySet().stream()
                    .allMatch(id -> finalizedAs(ingress, id) != null && isFinal(backup, finalizedAs(ingress, id))));
            awaitTrue("nothing left pending on I", () -> ingress.ownPendingForTesting().pendingCount() == 0);
            assertThat(lostCopy.get()).as("the first new copy was lost on its way to B").isNotNull();
            assertThat(resequenced(ingress)).as("two orphans, the first of them twice").isEqualTo(3L);
            assertThat(drops(ingress)).containsEntry("own_orphaned", 3L).doesNotContainKeys("own_dropped_stale",
                    "own_expired");

            // The expiry sweep, run past every accepted message's expiry.
            long lastExpiry = accepted.keySet().stream().mapToLong(id -> finalizedMessage(ingress,
                    finalizedAs(ingress, id)).getExpiresAt()).max().orElseThrow();
            ingress.ownPendingForTesting().sweepExpired(lastExpiry + 1);

            for (Map.Entry<String, byte[]> entry : accepted.entrySet()) {
                String id = entry.getKey();
                String finalId = finalizedAs(ingress, id);
                assertThat(finalId).as("202 id %s resolves to a finalized message after the sweep", id).isNotNull();
                assertThat(finalizedMessage(ingress, finalId).getBody()).isEqualTo(entry.getValue());
                assertThat(isFinal(backup, finalId)).as("finalized on B too").isTrue();
                assertThat(finalizedBodies(ingress, entry.getValue())).as("applied once: %s", id).isEqualTo(1);
                assertThat(finalizedBodies(backup, entry.getValue())).as("applied once on B: %s", id).isEqualTo(1);
            }
            // The first orphan went through two copies: its id and the lost copy's both name the second copy.
            String lostId = lostCopy.get().getMessageIdHex();
            String secondCopy = finalizedAs(ingress, firstOrphan.getMessageIdHex());
            assertThat(isFinal(ingress, lostId)).isFalse();
            assertThat(finalizedAs(ingress, lostId)).isEqualTo(secondCopy);
            assertThat(secondCopy).isNotIn(firstOrphan.getMessageIdHex(), lostId);
            for (byte[] body : refused) {
                assertThat(finalizedBodies(ingress, body)).as("a 429 is never applied").isZero();
            }
        }
    }

    /**
     * I1.2b re-offer, on a busy chain with a quiet ingress: B's own traffic keeps blocks coming, so I's round is never
     * overdue, and I submits nothing more, so nothing raises its floor above its two pending messages. B's full pool
     * dropped their only copies. The re-offer pass sends the same envelopes again: both are finalized under their
     * original ids, once, with nothing sequenced again. Fails without the pass: they stay pending until
     * their expiry.
     */
    @Test
    void quietIngressReoffersItsPendingMessagesOnABusyChain() throws Exception {
        try (Mesh mesh = new Mesh("reoffer-busy", 74)) {
            AppLedgerRuntime ingress = mesh.ingress().runtime;
            AppLedgerRuntime backup = mesh.backup().runtime;
            Overload overload = overloadThroughAViewChange(mesh);
            List<AppMessage> tail = List.of(overload.firstOrphan(), overload.secondOrphan());
            for (int index = 0; index < 5; index++) {
                byte[] body = {'o', (byte) index};
                awaitNextBlock(backup, () -> backup.submit(TOPIC, body));
            }
            for (AppMessage message : tail) {
                assertThat(ingress.pendingMessageStatus(message.getMessageId())).hasValueSatisfying(status ->
                        assertThat(status.state()).isEqualTo(PendingMessageStatus.State.PENDING));
                assertThat(ids(backup.pendingMessagesForTesting())).doesNotContain(message.getMessageIdHex());
                assertThat(isFinal(ingress, message.getMessageIdHex())).isFalse();
            }
            assertThat(resequenced(ingress)).isZero();

            ingress.reofferOwnPending(); // the first pass marks what is pending now
            ingress.reofferOwnPending(); // the next offers what was pending a full pass ago

            awaitTrue("both final on I and B under their original ids", () -> tail.stream().allMatch(message ->
                    isFinal(ingress, message.getMessageIdHex()) && isFinal(backup, message.getMessageIdHex())));
            awaitTrue("nothing left pending on I", () -> ingress.ownPendingForTesting().pendingCount() == 0);
            assertThat(resequenced(ingress)).isZero();
            assertThat(ingress.ownPendingForTesting().aliasCount()).isZero();
            assertThat(drops(ingress)).doesNotContainKeys("own_expired", "own_orphaned", "own_dropped_stale");
            assertAppliedOnce(overload, ingress, backup);
        }
    }

    /**
     * A re-offered copy of a message the receiver still pools is a duplicate there: its pool is unchanged and the body
     * is finalized once. A pass after finality offers nothing.
     */
    @Test
    void reofferedCopyOfAPooledMessageIsADuplicate() throws Exception {
        try (Mesh mesh = new Mesh("reoffer-pooled", 74)) {
            AppLedgerRuntime ingress = mesh.ingress().runtime;
            AppLedgerRuntime backup = mesh.backup().runtime;
            String warmUp = ingress.submit(TOPIC, new byte[] {'w'});
            awaitTrue("warm-up final under F", () -> isFinal(ingress, warmUp) && isFinal(backup, warmUp));
            // F goes down, and the view change is held: B holds both copies pooled.
            mesh.holdViewChange(true);
            mesh.isolate(Mesh.FIXED);
            List<String> pending = List.of(ingress.submit(TOPIC, new byte[] {'p', 1}),
                    ingress.submit(TOPIC, new byte[] {'p', 2}));
            awaitTrue("B pooled both", () -> ids(backup.pendingMessagesForTesting()).containsAll(pending));
            int poolSize = backup.pendingMessagesForTesting().size();
            long duplicates = duplicates(backup);

            ingress.reofferOwnPending();
            ingress.reofferOwnPending();
            awaitTrue("both offered to B twice", () -> pending.stream()
                    .allMatch(id -> mesh.deliveredToBackup(id) == 2));
            awaitTrue("B counted the copies as duplicates", () -> duplicates(backup) >= duplicates + 2);
            assertThat(pending).as("nothing finalized before the view change").noneMatch(id -> isFinal(backup, id));
            assertThat(backup.pendingMessagesForTesting()).as("B's pool is unchanged").hasSize(poolSize);
            mesh.holdViewChange(false);

            awaitTrue("both final after the view change", () -> pending.stream()
                    .allMatch(id -> isFinal(ingress, id) && isFinal(backup, id)));
            awaitTrue("nothing left pending on I", () -> ingress.ownPendingForTesting().pendingCount() == 0);
            ingress.reofferOwnPending();
            ingress.reofferOwnPending();
            awaitNextBlock(backup, () -> backup.submit(TOPIC, new byte[] {'z'}));
            assertThat(pending).as("a pass after finality offers nothing")
                    .allMatch(id -> mesh.deliveredToBackup(id) == 2);
            for (byte[] body : List.of(new byte[] {'p', 1}, new byte[] {'p', 2})) {
                assertThat(finalizedBodies(ingress, body)).isEqualTo(1);
                assertThat(finalizedBodies(backup, body)).isEqualTo(1);
            }
            assertThat(resequenced(ingress)).isZero();
        }
    }

    /**
     * The idle chain: after the drop nothing else is submitted. I's round becomes overdue and I votes for a view
     * change, but B (no pooled work) does not, and with F down one vote is short of the threshold: the timeout does
     * not finalize the two by itself. The re-offer pass does: B pools and proposes them; I, having timed out that
     * view, does not sign its commit, so B times out too and the next view carries the prepared block. They are
     * finalized under their original ids, nothing sequenced again.
     */
    @Test
    void idleChainFinalizesTheReofferedMessages() throws Exception {
        try (Mesh mesh = new Mesh("reoffer-idle", 74)) {
            AppLedgerRuntime ingress = mesh.ingress().runtime;
            AppLedgerRuntime backup = mesh.backup().runtime;
            Overload overload = overloadThroughAViewChange(mesh);
            List<AppMessage> tail = List.of(overload.firstOrphan(), overload.secondOrphan());
            int timeoutVotes = mesh.timeoutVotesFromIngress();
            awaitTrue("I's round is overdue: it votes for a view change, alone",
                    () -> mesh.timeoutVotesFromIngress() > timeoutVotes);
            long tip = ingress.tipHeight();
            assertThat(tail).as("the timeout alone finalizes nothing")
                    .noneMatch(message -> isFinal(ingress, message.getMessageIdHex()));

            ingress.reofferOwnPending();
            ingress.reofferOwnPending();

            awaitTrue("both final on I and B under their original ids", () -> tail.stream().allMatch(message ->
                    isFinal(ingress, message.getMessageIdHex()) && isFinal(backup, message.getMessageIdHex())));
            awaitTrue("nothing left pending on I", () -> ingress.ownPendingForTesting().pendingCount() == 0);
            AppBlock block = ingress.block(ingress.messageHeight(overload.firstOrphan().getMessageId())
                    .orElseThrow()).orElseThrow();
            LoggerFactory.getLogger(AcceptedMessageLossTest.class).info("Idle chain: I voted alone at tip {}; the "
                    + "re-offered messages were finalized at height {} view {} by member {}", tip, block.height(),
                    block.view(), mesh.memberOf(block.proposer()));
            assertThat(resequenced(ingress)).isZero();
            assertThat(drops(ingress)).doesNotContainKeys("own_expired", "own_orphaned", "own_dropped_stale");
            assertAppliedOnce(overload, ingress, backup);
        }
    }

    /** Every 202 of {@code overload} finalized under its own id, once on each node; no 429 body applied. */
    private static void assertAppliedOnce(Overload overload, AppLedgerRuntime... nodes) {
        for (Map.Entry<String, byte[]> entry : overload.accepted().entrySet()) {
            for (AppLedgerRuntime node : nodes) {
                assertThat(isFinal(node, entry.getKey())).as("final under its own id: %s", entry.getKey()).isTrue();
                assertThat(finalizedBodies(node, entry.getValue())).as("applied once: %s", entry.getKey())
                        .isEqualTo(1);
            }
        }
        for (byte[] body : overload.refused()) {
            for (AppLedgerRuntime node : nodes) {
                assertThat(finalizedBodies(node, body)).as("a 429 is never applied").isZero();
            }
        }
    }

    private static long duplicates(AppLedgerRuntime runtime) {
        return ((Number) runtime.status().get("duplicates")).longValue();
    }

    /** What {@link #overloadThroughAViewChange} leaves: every 202 (id to body), the burst's ids, the 429 bodies. */
    private record Overload(Map<String, byte[]> accepted, List<String> burst, List<byte[]> refused,
                            AppMessage firstOrphan, AppMessage secondOrphan) {
    }

    /**
     * A warm-up message final under F; then F goes down and, with the view change held, a burst of twelve overloads
     * I's admission: 202 up to its local limit of eight, 429 after it. B's full pool drops the relayed copies of the
     * last two 202s ({@code firstOrphan}, {@code secondOrphan}); after the view change B leads and finalizes the first
     * six. The two stay pending on I, absent from B's pool.
     */
    private static Overload overloadThroughAViewChange(Mesh mesh) throws InterruptedException {
        AppLedgerRuntime ingress = mesh.ingress().runtime;
        AppLedgerRuntime backup = mesh.backup().runtime;
        Map<String, byte[]> accepted = new LinkedHashMap<>(); // 202: id -> body
        String warmUp = ingress.submit(TOPIC, new byte[] {'w'});
        accepted.put(warmUp, new byte[] {'w'});
        awaitTrue("warm-up final under F", () -> isFinal(ingress, warmUp) && isFinal(backup, warmUp));
        long tip = ingress.tipHeight();
        assertThat(mesh.memberOf(ingress.block(tip).orElseThrow().proposer())).isEqualTo(Mesh.FIXED);

        // F goes down, and the view change is held until B's pool has dropped two copies: nothing is finalized
        // meanwhile, so the burst overloads I's admission.
        mesh.holdViewChange(true);
        mesh.isolate(Mesh.FIXED);
        List<byte[]> refused = new ArrayList<>();
        List<String> burst = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            byte[] body = {'a', (byte) index};
            try {
                String id = ingress.submit(TOPIC, body);
                accepted.put(id, body);
                burst.add(id);
            } catch (PoolFullException overloaded) {
                refused.add(body); // 429
            }
        }
        assertThat(burst).as("202 up to the local limit").hasSize(Mesh.INGRESS_LOCAL_LIMIT);
        assertThat(refused).as("429 after it").hasSize(12 - Mesh.INGRESS_LOCAL_LIMIT);
        awaitTrue("B's full pool dropped the relayed copies of the last two 202s",
                () -> drops(backup).getOrDefault("pool_full", 0L) == 2);
        assertThat(burst).as("B's pool still holds six: nothing of the burst finalized yet")
                .noneMatch(id -> isFinal(backup, id));
        AppMessage firstOrphan = pooled(ingress, burst.get(6));
        AppMessage secondOrphan = pooled(ingress, burst.get(7));

        // View change: B leads and finalizes what its pool holds. The two dropped copies stay pending on I.
        mesh.holdViewChange(false);
        awaitTrue("B finalizes the first six after the view change",
                () -> burst.subList(0, 6).stream().allMatch(id -> isFinal(ingress, id)));
        AppBlock afterViewChange = ingress.block(ingress.messageHeight(hex(burst.get(0))).orElseThrow())
                .orElseThrow();
        assertThat(mesh.memberOf(afterViewChange.proposer())).isEqualTo(Mesh.BACKUP);
        assertThat(afterViewChange.view()).as("proposed after a view change").isPositive();
        assertThat(isFinal(ingress, firstOrphan.getMessageIdHex())).isFalse();
        assertThat(isFinal(ingress, secondOrphan.getMessageIdHex())).isFalse();
        return new Overload(accepted, burst, refused, firstOrphan, secondOrphan);
    }

    /**
     * The id {@code accepted} ends as: itself once finalized, or the copy its current id leads to (as a client follows
     * {@code currentMessageId}, at most four hops). Null while it is not finalized under either.
     */
    private static String finalizedAs(AppLedgerRuntime runtime, String accepted) {
        String id = accepted;
        for (int hop = 0; hop <= 4; hop++) {
            if (isFinal(runtime, id)) {
                return id;
            }
            Optional<PendingMessageStatus> status = runtime.pendingMessageStatus(hex(id));
            if (status.isEmpty() || status.get().currentMessageId().equals(id)) {
                return null;
            }
            id = status.get().currentMessageId();
        }
        return null;
    }

    private static AppMessage pooled(AppLedgerRuntime runtime, String id) {
        return runtime.pendingMessagesForTesting().stream().filter(m -> m.getMessageIdHex().equals(id)).findFirst()
                .orElseThrow();
    }

    /**
     * I1.2b: an id the message index shows finalized is never sequenced again, even when it is (wrongly) still
     * tracked with a seq at or below the floor. Fails without the index check: the body is then finalized twice.
     */
    @Test
    void finalizedIdIsNeverResequenced() throws Exception {
        try (Node node = proposer("orphan-finalized", 66, builder -> { })) {
            String finalized = node.runtime.submit(TOPIC, new byte[] {'f'});
            // The commit callback has run once the id is no longer tracked.
            awaitTrue("finalized and settled", () -> isFinal(node.runtime, finalized)
                    && !node.runtime.ownPendingForTesting().isPending(finalized));
            node.runtime.ownPendingForTesting().track(finalizedMessage(node.runtime, finalized), null);

            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final and the pass done", () -> isFinal(node.runtime, trigger)
                    && !node.runtime.ownPendingForTesting().isPending(finalized));
            // Anything the pass sequenced is pooled before this one, so it is final once this one is.
            String after = node.runtime.submit(TOPIC, new byte[] {'u'});
            awaitTrue("after final, nothing pending", () -> isFinal(node.runtime, after)
                    && node.runtime.ownPendingForTesting().pendingCount() == 0);

            assertThat(finalizedBodies(node.runtime, new byte[] {'f'})).as("never re-sequenced").isEqualTo(1);
            assertThat(resequenced(node.runtime)).isZero();
        }
    }

    /** Codex 1: a full tracker refuses new local submissions with 429 and never evicts an unexpired 202. */
    @Test
    void fullTrackerRefusesLocalSubmissionsInsteadOfEvicting() throws Exception {
        try (Node node = follower("tracker-full", 67, builder -> builder.poolMaxMessages(4).maxBlockMessages(4)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id(),
                        AppLedgerRuntime.LOCAL_SUBMIT_LIMIT_PERCENT_SETTING, "100")))) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(67)));
            // Two tracked messages no longer in the pool (as after a proposer dropped them).
            AppMessage first = signed(key, "tracker-full", 1, new byte[] {'a'});
            node.runtime.ownPendingForTesting().track(first, null);
            node.runtime.ownPendingForTesting().track(signed(key, "tracker-full", 2, new byte[] {'b'}), null);
            node.runtime.submit(TOPIC, new byte[] {'c'});
            node.runtime.submit(TOPIC, new byte[] {'d'});
            assertThat(node.runtime.pendingMessagesForTesting()).as("the pool still has room").hasSize(2);
            assertThatThrownBy(() -> node.runtime.submit(TOPIC, new byte[] {'e'}))
                    .isInstanceOf(PoolFullException.class);
            assertThat(node.runtime.ownPendingForTesting().isPending(first.getMessageIdHex())).isTrue();
            assertThat(node.runtime.ownPendingForTesting().pendingCount()).isEqualTo(4);
        }
    }

    /** Round 2, 1: a full tracker refuses client submissions only; governance is still signed and pooled. */
    @Test
    void fullTrackerStillPoolsGovernanceUntracked() throws Exception {
        try (Node node = follower("tracker-full-gov", 70, builder -> builder.poolMaxMessages(4).maxBlockMessages(4))) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(70)));
            for (int seq = 1; seq <= 4; seq++) {
                node.runtime.ownPendingForTesting().track(signed(key, "tracker-full-gov", seq,
                        new byte[] {(byte) seq}), null);
            }
            assertThat(node.runtime.pendingMessagesForTesting()).isEmpty();
            assertThatThrownBy(() -> node.runtime.submit(TOPIC, new byte[] {'c'}))
                    .isInstanceOf(PoolFullException.class);

            byte[] command = AppLedgerTestFixtures.governanceCommand(1, seed(170), 2, 1);
            String id = node.runtime.submitGovernance("~governance/membership", command);
            assertThat(ids(node.runtime.pendingMessagesForTesting())).containsExactly(id);
            assertThat(node.runtime.ownPendingForTesting().isPending(id)).as("pooled untracked").isFalse();
        }
    }

    /** Round 2, 2: floors cached from a previous ledger are forgotten when a ledger is opened again. */
    @Test
    void restartForgetsCachedFloors() throws Exception {
        try (Node node = follower("floor-restart", 71, builder -> { })) {
            AppMessageSigner peer = new AppMessageSigner(HexFormat.of().formatHex(seed(171)));
            node.runtime.poolForTesting().rememberFloor(peer.publicKey(), 100); // as from a replaced ledger
            node.runtime.onInboundMessages(List.of(signed(peer, "floor-restart", 75, new byte[] {1})));
            assertThat(drops(node.runtime)).containsEntry("stale_seq", 1L);

            node.runtime.stop();
            // The ledger closes after stop() returns; restarting before that hits its RocksDB lock.
            assertThat(node.runtime.awaitStopped(java.time.Duration.ofSeconds(30))).isTrue();
            node.runtime.start();
            AppMessage admitted = signed(peer, "floor-restart", 76, new byte[] {2});
            node.runtime.onInboundMessages(List.of(admitted));
            assertThat(ids(node.runtime.pendingMessagesForTesting())).contains(admitted.getMessageIdHex());
        }
    }

    /** Round 2, 4: a pooled copy of a finalized seq-0 envelope leaves the pool instead of holding its head. */
    @Test
    void finalizedSeqZeroCopyDoesNotHoldThePoolHead() throws Exception {
        try (Node node = proposer("seq-zero-head", 72, builder -> builder.maxBlockMessages(1))) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(72)));
            AppMessage seqZero = signed(key, "seq-zero-head", 0, new byte[] {'0'});
            node.runtime.onInboundMessages(List.of(seqZero));
            awaitTrue("seq-0 final", () -> isFinal(node.runtime, seqZero.getMessageIdHex()));
            // A later block proves the seq-0 commit settled (its pool removal ran) before the copy goes back.
            String settle = node.runtime.submit(TOPIC, new byte[] {'s'});
            awaitTrue("settled", () -> isFinal(node.runtime, settle));
            assertThat(node.runtime.poolForTesting().add(seqZero)).isEqualTo(AppMsgPool.AddResult.ADDED);

            String next = node.runtime.submit(TOPIC, new byte[] {'n'});
            awaitTrue("the next message is final", () -> isFinal(node.runtime, next), 15);
            assertThat(ids(node.runtime.pendingMessagesForTesting())).doesNotContain(seqZero.getMessageIdHex());
        }
    }

    /** Round 2, 5: an orphan whose admission is unavailable is skipped, and does not use up the per-commit bound. */
    @Test
    void unavailableAdmissionDoesNotStarveTheNextOrphan() throws Exception {
        AppChainConfig config = AppChainConfig.builder("orphan-unavailable")
                .signingKeyHex(HexFormat.of().formatHex(seed(73)))
                .memberKeysHex(Set.of(publicKeyHex(seed(73)))).proposerKeyHex(publicKeyHex(seed(73))).threshold(1)
                .blockIntervalMs(20).poolMaxMessages(10_000).stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id(),
                        AppLedgerRuntime.RESEQUENCE_MAX_PER_COMMIT_SETTING, "1"))
                .build();
        try (Node node = new Node(config, directory.resolve("orphan-unavailable").toString(), null, null,
                new RefusingLog(new byte[] {'r'}, new byte[] {'u'})).start()) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(73)));
            AppMessage unavailable = signed(key, "orphan-unavailable", 1_000, new byte[] {'u'});
            AppMessage lost = signed(key, "orphan-unavailable", 1_001, new byte[] {'l'});
            node.runtime.ownPendingForTesting().track(unavailable, null);
            node.runtime.ownPendingForTesting().track(lost, null);
            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final", () -> isFinal(node.runtime, trigger));
            awaitTrue("lost re-sequenced and final", () -> node.runtime.pendingMessageStatus(hex(
                    lost.getMessageIdHex())).map(status -> isFinal(node.runtime, status.currentMessageId()))
                    .orElse(false));
            assertThat(node.runtime.ownPendingForTesting().atOrBelow(1_000, 1)).singleElement()
                    .satisfies(entry -> assertThat(entry.resequenced()).as("not an attempt").isZero());
        }
    }

    /** Fable: a message admission now refuses ends as dropped-stale at once instead of being gossiped again. */
    @Test
    void orphanThatAdmissionNowRefusesIsDroppedStaleWithoutResequencing() throws Exception {
        try (Node node = new Node(proposerConfig("orphan-refused", 68), directory.resolve("orphan-refused")
                .toString(), null, null, new RefusingLog(new byte[] {'r'}, null)).start()) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(68)));
            AppMessage refused = signed(key, "orphan-refused", 1_000, new byte[] {'r'});
            node.runtime.ownPendingForTesting().track(refused, null);
            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final", () -> isFinal(node.runtime, trigger));
            awaitTrue("refused settled", () -> node.runtime.ownPendingForTesting().pendingCount() == 0);
            assertThat(node.runtime.pendingMessageStatus(hex(refused.getMessageIdHex())))
                    .hasValueSatisfying(status -> assertThat(status.state())
                            .isEqualTo(PendingMessageStatus.State.DROPPED_STALE));
            assertThat(resequenced(node.runtime)).isZero();
            assertThat(drops(node.runtime)).containsEntry("own_dropped_stale", 1L);
        }
    }

    /** Codex 3: a non-default setting reaches the runtime through the real configuration parser. */
    @Test
    void settingsReachTheRuntimeThroughTheConfigurationParser() throws Exception {
        byte[] seed = seed(69);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("chain-id", "parsed-settings");
        values.put("signing-key", HexFormat.of().formatHex(seed));
        values.put("members", publicKeyHex(seed));
        values.put("sequencer.proposer", publicKeyHex(seed));
        values.put("threshold", "1");
        values.put("pool.max-messages", "10000");
        values.put("pool.local-submit-limit-percent", "40");
        values.put("consensus.operating-profile", AppLedgerOperatingProfile.STANDALONE.id());
        AppChainConfig parsed = AppChainConfigParser.parse(values);
        AppChainConfig config = AppChainConfig.builder(parsed.chainId()).signingKeyHex(parsed.signingKeyHex())
                .memberKeysHex(parsed.memberKeysHex()).proposerKeyHex(parsed.proposerKeyHex()).threshold(1)
                .poolMaxMessages(parsed.poolMaxMessages()).stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF).pluginSettings(parsed.pluginSettings()).build();
        try (Node node = new Node(config, directory.resolve("parsed-settings").toString(), null, null).start()) {
            assertThat(node.runtime.status()).containsEntry("poolLocalSubmitLimit", 4_000);
        }
    }

    /**
     * A node that is not an active member (retired, or its key never in the member set) neither sequences nor offers
     * its own messages again: peers refuse its sender. Each pass on its own drops every tracked message as stale, so
     * its id answers DROPPED_STALE and the client resubmits through a member; nothing is relayed or signed again.
     */
    @Test
    void aNodeOutsideTheMemberSetDropsItsOwnPendingMessagesAsStale() throws Exception {
        try (Node node = follower("retired-own", 75, builder -> builder
                .memberKeysHex(Set.of(publicKeyHex(seed(175)))).threshold(1))) {
            assertThat(node.runtime.status()).containsEntry("role", "follower");
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(75)));
            AppMessage first = signed(key, "retired-own", 1, new byte[] {'o'});
            AppMessage second = signed(key, "retired-own", 2, new byte[] {'p'});

            // The re-sequencing pass alone (floor 0: no orphan, so only the membership check can drop it).
            node.runtime.ownPendingForTesting().track(first, null);
            node.runtime.resequenceOwnOrphans();
            assertDroppedStale(node.runtime, first);
            assertThat(node.runtime.ownPendingForTesting().pendingCount()).isZero();

            // The re-offer pass alone.
            node.runtime.ownPendingForTesting().track(second, null);
            node.runtime.reofferOwnPending();
            assertDroppedStale(node.runtime, second);
            assertThat(node.runtime.ownPendingForTesting().pendingCount()).isZero();

            assertThat(node.transport.relayed(m -> Arrays.equals(m.getSender(), key.publicKey()))).isEmpty();
            assertThat(resequenced(node.runtime)).isZero();
            assertThat(drops(node.runtime)).containsEntry("own_dropped_stale", 2L);
        }
    }

    /**
     * A node that becomes a member between a pass's first membership check and its read of the tracker (here a static
     * add, as a catch-up block activating its epoch would) keeps the message it accepted meanwhile: the check is made
     * again after the read.
     */
    @Test
    void aNodeThatBecomesAMemberDuringThePassKeepsWhatItAccepted() throws Exception {
        try (Node node = follower("joining-own", 76, builder -> builder
                .memberKeysHex(Set.of(publicKeyHex(seed(176)))).threshold(1))) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(76)));
            AppMessage accepted = signed(key, "joining-own", 1, new byte[] {'a'});
            node.runtime.afterOwnMembershipCheckForTesting = () -> {
                node.runtime.afterOwnMembershipCheckForTesting = () -> { };
                node.runtime.addMember(publicKeyHex(seed(76)), 2);
                node.runtime.ownPendingForTesting().track(accepted, null);
            };

            node.runtime.reofferOwnPending();

            assertThat(node.runtime.status()).containsEntry("role", "member");
            assertThat(node.runtime.pendingMessageStatus(hex(accepted.getMessageIdHex())))
                    .hasValueSatisfying(status -> assertThat(status.state())
                            .isEqualTo(PendingMessageStatus.State.PENDING));
            assertThat(drops(node.runtime)).doesNotContainKey("own_dropped_stale");
        }
    }

    /** A still-tracked message whose id is already finalized is only forgotten by a retired node, never dropped. */
    @Test
    void aRetiredNodeForgetsAFinalizedMessageInsteadOfDroppingIt() throws Exception {
        try (Cluster cluster = new Cluster("retired-final", 77, true)) {
            AppLedgerRuntime follower = cluster.follower.runtime;
            String id = follower.submit(TOPIC, new byte[] {'f'});
            awaitTrue("final on the follower", () -> isFinal(follower, id));
            awaitTrue("settled on the follower", () -> follower.ownPendingForTesting().pendingCount() == 0);
            follower.ownPendingForTesting().track(finalizedMessage(follower, id), null);
            follower.removeMember(publicKeyHex(seed(177)), 1); // static: this node retires itself from tip + 1
            assertThat(follower.status()).containsEntry("role", "follower");

            follower.reofferOwnPending();

            assertThat(follower.ownPendingForTesting().pendingCount()).isZero();
            assertThat(follower.ownPendingForTesting().isDroppedStale(id)).isFalse();
            assertThat(follower.pendingMessageStatus(hex(id))).isEmpty();
            assertThat(drops(follower)).doesNotContainKey("own_dropped_stale");
        }
    }

    private static void assertDroppedStale(AppLedgerRuntime runtime, AppMessage message) {
        assertThat(runtime.pendingMessageStatus(hex(message.getMessageIdHex())))
                .hasValueSatisfying(status -> assertThat(status.state())
                        .isEqualTo(PendingMessageStatus.State.DROPPED_STALE));
    }

    /** I1.2b: an expired orphan is dropped, not sequenced again; with re-sequencing off it reports DROPPED_STALE. */
    @Test
    void expiredOrphanIsDroppedAndDisabledResequencingReportsDroppedStale() throws Exception {
        try (Node node = proposer("orphan-limits", 65, builder -> builder.pluginSettings(Map.of(
                AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id(),
                AppLedgerRuntime.RESEQUENCE_MAX_ATTEMPTS_SETTING, "0")))) {
            AppMessageSigner key = new AppMessageSigner(HexFormat.of().formatHex(seed(65)));
            long now = System.currentTimeMillis() / 1000;
            AppMessage expired = signed(key, "orphan-limits", 1_000, new byte[] {'e'}, now - 1);
            AppMessage stale = signed(key, "orphan-limits", 1_001, new byte[] {'s'}, now + 600);
            node.runtime.ownPendingForTesting().track(expired, null);
            node.runtime.ownPendingForTesting().track(stale, null);

            String trigger = node.runtime.submit(TOPIC, new byte[] {'t'});
            awaitTrue("trigger final", () -> isFinal(node.runtime, trigger));
            awaitTrue("orphans settled", () -> node.runtime.ownPendingForTesting().pendingCount() == 0);

            assertThat(node.runtime.pendingMessageStatus(hex(expired.getMessageIdHex()))).isEmpty();
            assertThat(node.runtime.pendingMessageStatus(hex(stale.getMessageIdHex())))
                    .hasValueSatisfying(status -> assertThat(status.state())
                            .isEqualTo(PendingMessageStatus.State.DROPPED_STALE));
            assertThat(drops(node.runtime)).containsEntry("own_expired", 1L).containsEntry("own_dropped_stale", 1L)
                    .containsEntry("own_orphaned", 1L);
            assertThat(finalizedBodies(node.runtime, new byte[] {'s'})).isZero();
        }
    }

    // ------------------------------------------------------------------ helpers

    private static long awaitNextBlock(AppLedgerRuntime runtime, Runnable submit) throws InterruptedException {
        long before = runtime.tipHeight();
        submit.run();
        awaitTrue("next block", () -> runtime.tipHeight() > before);
        return runtime.tipHeight();
    }

    private static boolean isFinal(AppLedgerRuntime runtime, String id) {
        return runtime.messageHeight(hex(id)).isPresent();
    }

    private static AppMessage finalizedMessage(AppLedgerRuntime runtime, String id) {
        AppBlock block = runtime.block(runtime.messageHeight(hex(id)).orElseThrow()).orElseThrow();
        return block.messages().stream().filter(m -> m.getMessageIdHex().equals(id)).findFirst().orElseThrow();
    }

    private static int finalizedBodies(AppLedgerRuntime runtime, byte[] body) {
        int count = 0;
        for (long height = 1; height <= runtime.tipHeight(); height++) {
            for (AppMessage message : runtime.block(height).orElseThrow().messages()) {
                if (Arrays.equals(message.getBody(), body)) {
                    count++;
                }
            }
        }
        return count;
    }

    private static long resequenced(AppLedgerRuntime runtime) {
        return (Long) ((Map<?, ?>) runtime.status().get("ownMessages")).get("resequenced");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> drops(AppLedgerRuntime runtime) {
        return (Map<String, Long>) runtime.status().get("drops");
    }

    private static byte[] hex(String id) {
        return HexFormat.of().parseHex(id);
    }

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    private static AppMessage signed(AppMessageSigner key, String chain, long seq, byte[] body) {
        return signed(key, chain, seq, body, System.currentTimeMillis() / 1000 + 600);
    }

    private static AppMessage signed(AppMessageSigner key, String chain, long seq, byte[] body, long expiresAt) {
        byte[] signedBody = AppMessage.signedBodyBytes(chain, TOPIC, key.publicKey(), seq, expiresAt, body);
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId(chain, TOPIC, key.publicKey(), seq, expiresAt, body))
                .chainId(chain).topic(TOPIC).sender(key.publicKey()).senderSeq(seq).expiresAt(expiresAt)
                .body(body).authScheme(AuthScheme.ED25519.getValue()).authProof(key.sign(signedBody)).build();
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        awaitTrue(what, condition, 60);
    }

    private static void awaitTrue(String what, BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out: " + what);
            }
            Thread.sleep(5);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String publicKeyHex(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static AppChainConfig.Builder baseConfig(String chainId, byte[] seed) {
        return AppChainConfig.builder(chainId)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .blockIntervalMs(20)
                .poolMaxMessages(10_000)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()));
    }

    private static AppChainConfig proposerConfig(String chainId, int fill) {
        String self = publicKeyHex(seed(fill));
        return baseConfig(chainId, seed(fill)).memberKeysHex(Set.of(self)).proposerKeyHex(self).threshold(1).build();
    }

    /** A single member that proposes: accepted messages finalize. */
    private Node proposer(String chainId, int fill, Consumer<AppChainConfig.Builder> customize) {
        byte[] seed = seed(fill);
        String self = publicKeyHex(seed);
        AppChainConfig.Builder builder = baseConfig(chainId, seed).memberKeysHex(Set.of(self)).proposerKeyHex(self)
                .threshold(1);
        customize.accept(builder);
        return new Node(builder.build(), directory.resolve(chainId).toString(), null, null).start();
    }

    /** Another member proposes, so nothing leaves this node's pool. */
    private Node follower(String chainId, int fill, Consumer<AppChainConfig.Builder> customize) {
        byte[] seed = seed(fill);
        AppChainConfig.Builder builder = baseConfig(chainId, seed)
                .memberKeysHex(Set.of(publicKeyHex(seed), publicKeyHex(seed(fill + 100))))
                .proposerKeyHex(publicKeyHex(seed(fill + 100)))
                .threshold(2)
                .peers(List.of(new AppChainConfig.AppPeer("apphost", 13337)));
        customize.accept(builder);
        Link link = new Link(chainId, "apphost:13337");
        return new Node(builder.build(), directory.resolve(chainId).toString(), link, "apphost:13337").start();
    }

    /**
     * Two members linked in process: the proposer holds a pool of four (one block) so a burst fills it; the follower
     * is the ingress. Each direction is one FIFO link, as a real peer link is.
     */
    private final class Cluster implements AutoCloseable {
        final Node proposer;
        final Node follower;
        final Link toProposer;
        final Link toFollower;

        Cluster(String chainId, int fill, boolean enforce) {
            byte[] proposerSeed = seed(fill);
            byte[] followerSeed = seed(fill + 100);
            Set<String> members = Set.of(publicKeyHex(proposerSeed), publicKeyHex(followerSeed));
            Consumer<AppChainConfig.Builder> common = builder -> builder.memberKeysHex(members)
                    .proposerKeyHex(publicKeyHex(proposerSeed)).threshold(2).blockIntervalMs(1_500)
                    .maxBlockMessages(4).enforceSenderSeq(enforce);
            AppChainConfig.Builder proposerConfig = baseConfig(chainId, proposerSeed)
                    .poolMaxMessages(4)
                    .peers(List.of(new AppChainConfig.AppPeer("follower", 1)))
                    .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                            AppLedgerOperatingProfile.STANDALONE.id(),
                            AppLedgerRuntime.LOCAL_SUBMIT_LIMIT_PERCENT_SETTING, "100"));
            common.accept(proposerConfig);
            AppChainConfig.Builder followerConfig = baseConfig(chainId, followerSeed)
                    .peers(List.of(new AppChainConfig.AppPeer("proposer", 1)));
            common.accept(followerConfig);
            this.toFollower = new Link(chainId, "follower:1");
            this.toProposer = new Link(chainId, "proposer:1");
            this.proposer = new Node(proposerConfig.build(), directory.resolve(chainId + "-p").toString(),
                    toFollower, "follower:1");
            this.follower = new Node(followerConfig.build(), directory.resolve(chainId + "-f").toString(),
                    toProposer, "proposer:1");
            toFollower.target = follower.runtime;
            toProposer.target = proposer.runtime;
            proposer.start();
            follower.start();
        }

        @Override
        public void close() {
            try {
                follower.close();
            } finally {
                proposer.close();
            }
        }
    }

    /**
     * Three members linked in process, every direction one FIFO link. Sorted by key they are F (the fixed proposer),
     * B (the backup: F's successor, so it leads view 1 once F is down) and I (the ingress). B's pool holds six
     * messages, so it drops relayed copies under a burst; I's local submission limit is eight.
     */
    private final class Mesh implements AutoCloseable {
        static final int FIXED = 0;
        static final int BACKUP = 1;
        static final int INGRESS = 2;
        static final int INGRESS_LOCAL_LIMIT = 8;

        private final String[] keys = new String[3];
        private final Node[] nodes = new Node[3];
        private final ExecutorService[][] links = new ExecutorService[3][3];
        private final Set<Integer> isolated = ConcurrentHashMap.newKeySet();
        private volatile Predicate<AppMessage> dropToBackup = message -> false;
        /** While set, timeout votes are lost on every link: no view change can complete. */
        private volatile boolean holdViewChange;
        private final Map<String, Integer> deliveredToBackup = new ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicInteger timeoutVotesFromIngress =
                new java.util.concurrent.atomic.AtomicInteger();

        Mesh(String chainId, int fill) {
            List<byte[]> seeds = new ArrayList<>(List.of(seed(fill), seed(fill + 1), seed(fill + 2)));
            seeds.sort(Comparator.comparing(AcceptedMessageLossTest::publicKeyHex));
            for (int member = 0; member < 3; member++) {
                keys[member] = publicKeyHex(seeds.get(member));
                for (int to = 0; to < 3; to++) {
                    links[member][to] = Executors.newSingleThreadExecutor();
                }
            }
            for (int member = 0; member < 3; member++) {
                Map<String, String> settings = new HashMap<>(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id(), "consensus.round-timeout-ms", "2000"));
                if (member == INGRESS) {
                    settings.put(AppLedgerRuntime.LOCAL_SUBMIT_LIMIT_PERCENT_SETTING, "50");
                }
                List<AppChainConfig.AppPeer> peers = new ArrayList<>();
                Set<String> endpoints = new HashSet<>();
                for (int other = 0; other < 3; other++) {
                    if (other != member) {
                        peers.add(new AppChainConfig.AppPeer("m" + other, 1));
                        endpoints.add("m" + other + ":1");
                    }
                }
                AppChainConfig config = baseConfig(chainId, seeds.get(member)).memberKeysHex(Set.of(keys))
                        .proposerKeyHex(keys[FIXED]).threshold(2).blockIntervalMs(200).maxBlockMessages(4)
                        .poolMaxMessages(member == BACKUP ? 6 : member == INGRESS ? 16 : 10_000).peers(peers)
                        .pluginSettings(settings).build();
                nodes[member] = new Node(config, directory.resolve(chainId + "-" + member).toString(), null, null);
                nodes[member].runtime.wireSharedTransport(new Port(chainId, member, endpoints), endpoints);
            }
            for (Node node : nodes) {
                node.start();
            }
        }

        Node backup() {
            return nodes[BACKUP];
        }

        Node ingress() {
            return nodes[INGRESS];
        }

        int memberOf(byte[] proposer) {
            return Arrays.asList(keys).indexOf(HexFormat.of().formatHex(proposer));
        }

        /** Cut a member off: nothing it sends or is sent arrives. */
        void isolate(int member) {
            isolated.add(member);
        }

        /** Timeout votes (view-change requests) I sent to B. */
        int timeoutVotesFromIngress() {
            return timeoutVotesFromIngress.get();
        }

        /** How many copies of {@code id} I put on its link to B. */
        int deliveredToBackup(String id) {
            return deliveredToBackup.getOrDefault(id, 0);
        }

        /** Hold or release view changes; a released vote is sent again, in a fresh envelope, a round timeout later. */
        void holdViewChange(boolean hold) {
            this.holdViewChange = hold;
        }

        void dropToBackup(Predicate<AppMessage> predicate) {
            this.dropToBackup = predicate;
        }

        @Override
        public void close() {
            try {
                for (int member = 2; member >= 0; member--) {
                    if (nodes[member] != null) {
                        nodes[member].close();
                    }
                }
            } finally {
                for (ExecutorService[] row : links) {
                    for (ExecutorService link : row) {
                        link.shutdownNow();
                    }
                }
            }
        }

        /** One member's side of the mesh. */
        private final class Port extends SharedAppTransport {
            private final int from;

            Port(String chainId, int from, Set<String> endpoints) {
                super(AppMsgSubmissionConfig.builder().chainIds(Set.of(chainId)).build(), endpoints,
                        LoggerFactory.getLogger("in-process-mesh"));
                this.from = from;
            }

            @Override
            boolean isUp(String endpointKey) {
                return true;
            }

            @Override
            AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
                int to = Integer.parseInt(endpointKey.substring(1, endpointKey.indexOf(':')));
                if (isolated.contains(from) || isolated.contains(to)
                        || holdViewChange && ConsensusCodec.TOPIC_TIMEOUT.equals(message.getTopic())
                        || from == INGRESS && to == BACKUP && dropToBackup.test(message)) {
                    return AgentOffer.Result.ACCEPTED; // lost on the way
                }
                if (from == INGRESS && to == BACKUP) {
                    deliveredToBackup.merge(message.getMessageIdHex(), 1, Integer::sum);
                    if (ConsensusCodec.TOPIC_TIMEOUT.equals(message.getTopic())) {
                        timeoutVotesFromIngress.incrementAndGet();
                    }
                }
                AppLedgerRuntime receiver = nodes[to].runtime;
                try {
                    links[from][to].execute(() -> receiver.onInboundMessages(List.of(message)));
                } catch (RejectedExecutionException closing) {
                    // the mesh is closing
                }
                return AgentOffer.Result.ACCEPTED;
            }

            @Override
            boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                                   AppPeerClient.CatchUpHandler handler) {
                return false;
            }
        }
    }

    private static final class Node implements AutoCloseable {
        final AppLedgerRuntime runtime;
        final Link transport;
        private final SimpleEventBus events = new SimpleEventBus();

        Node(AppChainConfig config, String storage, Link transport, String endpoint) {
            this(config, storage, transport, endpoint, new OrderedLogStateMachine());
        }

        Node(AppChainConfig config, String storage, Link transport, String endpoint, AppStateMachine machine) {
            this.transport = transport;
            this.runtime = new AppLedgerRuntime(config, 424242, events, machine, storage,
                    PluginProviderRegistry.empty(), LoggerFactory.getLogger(AcceptedMessageLossTest.class));
            if (transport != null) {
                runtime.wireSharedTransport(transport, Set.of(endpoint));
            }
        }

        Node start() {
            runtime.start();
            return this;
        }

        @Override
        public void close() {
            try {
                runtime.close();
            } finally {
                try {
                    if (transport != null) {
                        transport.link.shutdownNow();
                    }
                } finally {
                    events.close();
                }
            }
        }
    }

    /** The ordered log, with local admission refusing one body and failing (unavailable) for another. */
    private static final class RefusingLog implements AppStateMachine {
        private final OrderedLogStateMachine delegate = new OrderedLogStateMachine();
        private final byte[] refused;
        private final byte[] failing;

        RefusingLog(byte[] refused, byte[] failing) {
            this.refused = refused;
            this.failing = failing;
        }

        @Override
        public String id() { return delegate.id(); }

        @Override
        public AppCapabilityManifest capabilityManifest() { return delegate.capabilityManifest(); }

        @Override
        public Optional<TransitionKernel<?, ?>> transitionKernel() { return delegate.transitionKernel(); }

        @Override
        public List<ProofSubjectProvider> proofSubjectProviders() { return delegate.proofSubjectProviders(); }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            if (failing != null && Arrays.equals(message.getBody(), failing)) {
                throw new IllegalStateException("admission state unavailable");
            }
            return Arrays.equals(message.getBody(), refused) ? AdmissionResult.reject("REFUSED_NOW")
                    : delegate.validateForBlock(message, context);
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            delegate.apply(context, writer, effects);
        }
    }

    /**
     * One FIFO peer link that records what is put on it and, when it has a target, delivers it there on one thread.
     * A test can drop a message or hold one (and everything behind it, as a real link does) until a latch opens.
     */
    private static final class Link extends SharedAppTransport {
        final ExecutorService link = Executors.newSingleThreadExecutor();
        private final List<AppMessage> enqueued = new ArrayList<>();
        private final Map<Predicate<AppMessage>, CountDownLatch> holds = new HashMap<>();
        private volatile Predicate<AppMessage> drop = message -> false;
        volatile AppLedgerRuntime target;

        Link(String chainId, String endpoint) {
            super(AppMsgSubmissionConfig.builder().chainIds(Set.of(chainId)).build(), Set.of(endpoint),
                    LoggerFactory.getLogger("in-process-link"));
        }

        void drop(Predicate<AppMessage> predicate) {
            this.drop = predicate;
        }

        synchronized void holdUntil(Predicate<AppMessage> predicate, CountDownLatch latch) {
            holds.put(predicate, latch);
        }

        synchronized List<AppMessage> relayed(Predicate<AppMessage> filter) {
            return enqueued.stream().filter(filter).toList();
        }

        @Override
        boolean isUp(String endpointKey) {
            return true;
        }

        @Override
        synchronized AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            enqueued.add(message);
            AppLedgerRuntime receiver = target;
            if (receiver == null || drop.test(message)) {
                return AgentOffer.Result.ACCEPTED;
            }
            CountDownLatch hold = holds.entrySet().stream().filter(entry -> entry.getKey().test(message))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            link.execute(() -> {
                if (hold != null) {
                    await(hold);
                }
                receiver.onInboundMessages(List.of(message));
            });
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }
    }
}
