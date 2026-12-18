package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.AgentFactory;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.PendingMessageStatus;
import org.yanoproject.x.framework.api.appchain.PoolFullException;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The re-offer over real protocol-100 sessions (TCP, mux, CBOR, the Yaci client and server agents): the receiving
 * server agent must pull the body of an id it already pulled once on the same session, after the runtime dropped
 * that copy as {@code pool_full}. Members F (the fixed proposer, never started), B (the backup, a pool of six) and I
 * (the ingress). Fails while the server agent keeps a large processed-id cache: the re-offered ids are acknowledged
 * without their bodies and never reach B's runtime.
 */
@Timeout(120)
class ReofferOverTheWireTest {
    private static final String CHAIN = "reoffer-wire";
    private static final String TOPIC = "orders";
    private static final long MAGIC = 424242;

    @TempDir
    Path directory;

    private final List<AutoCloseable> closing = new ArrayList<>();
    /** Inbound sessions each node's server opened: a reconnect opens a new one (and replays I's cache into it). */
    private final Map<Integer, AtomicInteger> sessions = new ConcurrentHashMap<>();

    @AfterEach
    void close() throws Exception {
        for (int index = closing.size() - 1; index >= 0; index--) {
            closing.get(index).close();
        }
    }

    @Test
    void reofferOnTheSameSessionIsAdmittedAfterAPoolFullDrop() throws Exception {
        List<byte[]> seeds = new ArrayList<>(List.of(seed(81), seed(82), seed(83)));
        seeds.sort(Comparator.comparing(ReofferOverTheWireTest::publicKeyHex));
        Set<String> members = Set.of(publicKeyHex(seeds.get(0)), publicKeyHex(seeds.get(1)),
                publicKeyHex(seeds.get(2)));
        String fixed = publicKeyHex(seeds.get(0)); // never started: the burst waits for the view change
        int portB = freePort();
        int portI = freePort();
        AppLedgerRuntime backup = start(seeds.get(1), members, fixed, portB, portI, 6, Map.of());
        AppLedgerRuntime ingress = start(seeds.get(2), members, fixed, portI, portB, 16,
                Map.of(AppLedgerRuntime.LOCAL_SUBMIT_LIMIT_PERCENT_SETTING, "50"));
        awaitTrue("B and I connected both ways", () -> connected(backup) && connected(ingress));

        // The view change is held until B's pool has dropped two copies: the burst lands before any block.
        backup.withholdConsensusForTesting(Set.of(ConsensusCodec.TOPIC_TIMEOUT));
        ingress.withholdConsensusForTesting(Set.of(ConsensusCodec.TOPIC_TIMEOUT));
        List<String> burst = new ArrayList<>();
        int refused = 0;
        for (int index = 0; index < 12; index++) {
            try {
                burst.add(ingress.submit(TOPIC, new byte[] {'a', (byte) index}));
            } catch (PoolFullException overloaded) {
                refused++;
            }
        }
        assertThat(burst).hasSize(8);
        assertThat(refused).isEqualTo(4);
        awaitTrue("B's full pool dropped the last two copies", () -> drops(backup).getOrDefault("pool_full", 0L)
                == 2);
        assertThat(burst).as("nothing finalized before the view change").noneMatch(id -> isFinal(backup, id));
        // Recovery must ride this same I-to-B session: a reconnect would replay I's cache into a fresh server agent.
        int sessionsAtDrop = sessions.get(portB).get();
        assertThat(sessionsAtDrop).isPositive();
        // Released: the timeout votes are sent again, in fresh envelopes, a round timeout later.
        backup.withholdConsensusForTesting(Set.of());
        ingress.withholdConsensusForTesting(Set.of());
        awaitTrue("B finalizes the first six after the view change",
                () -> burst.subList(0, 6).stream().allMatch(id -> isFinal(ingress, id) && isFinal(backup, id)));
        List<String> tail = burst.subList(6, 8);
        for (String id : tail) {
            assertThat(ingress.pendingMessageStatus(hex(id))).hasValueSatisfying(status ->
                    assertThat(status.state()).isEqualTo(PendingMessageStatus.State.PENDING));
            assertThat(ids(backup.pendingMessagesForTesting())).doesNotContain(id);
        }

        ingress.reofferOwnPending(); // marks
        ingress.reofferOwnPending(); // offers both again on the same session to B

        awaitTrue("B admits the re-offered copies and both are finalized",
                () -> tail.stream().allMatch(id -> isFinal(ingress, id) && isFinal(backup, id)), 30);
        for (int index = 0; index < 8; index++) {
            byte[] body = {'a', (byte) index};
            assertThat(finalizedBodies(backup, body)).as("applied once: a%d", index).isEqualTo(1);
            assertThat(finalizedBodies(ingress, body)).as("applied once on I: a%d", index).isEqualTo(1);
        }
        assertThat(((Map<?, ?>) ingress.status().get("ownMessages")).get("resequenced")).isEqualTo(0L);
        assertThat(sessions.get(portB).get()).as("no new session from I to B: the re-offer came on the same one")
                .isEqualTo(sessionsAtDrop);
    }

    private AppLedgerRuntime start(byte[] seed, Set<String> members, String fixed, int port, int peerPort,
                                   int poolMax, Map<String, String> extra) throws Exception {
        Map<String, String> settings = new HashMap<>(Map.of(AppLedgerOperatingProfile.SETTING,
                AppLedgerOperatingProfile.STANDALONE.id(), "consensus.round-timeout-ms", "2000"));
        settings.putAll(extra);
        AppChainConfig config = AppChainConfig.builder(CHAIN).signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(members).proposerKeyHex(fixed).threshold(2).blockIntervalMs(200)
                .maxBlockMessages(4).poolMaxMessages(poolMax)
                .peers(List.of(new AppChainConfig.AppPeer("127.0.0.1", peerPort)))
                .stateMachineId(OrderedLogStateMachine.ID).stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(settings).build();
        SimpleEventBus events = new SimpleEventBus();
        closing.add(events::close);
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, MAGIC, events, new OrderedLogStateMachine(),
                directory.resolve("node-" + port).toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(ReofferOverTheWireTest.class));
        runtime.start();
        closing.add(runtime::close);
        AtomicInteger opened = sessions.computeIfAbsent(port, ignored -> new AtomicInteger());
        List<AgentFactory> factories = runtime.serverAgentFactories();
        AgentFactory gossip = factories.getFirst(); // one protocol-100 server agent per inbound session
        List<AgentFactory> counted = new ArrayList<>(factories);
        counted.set(0, () -> {
            opened.incrementAndGet();
            return gossip.createAgent();
        });
        NodeServer server = NodeServer.appOnly(port, MAGIC, counted);
        Thread thread = Thread.ofPlatform().daemon().name("reoffer-wire-server-" + port).start(server::start);
        closing.add(() -> {
            server.shutdown();
            thread.join(5_000);
        });
        return runtime;
    }

    private static boolean connected(AppLedgerRuntime runtime) {
        Object peers = runtime.status().get("peers");
        return peers instanceof Map<?, ?> map && !map.isEmpty() && map.values().stream().allMatch(Boolean.TRUE::equals);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> drops(AppLedgerRuntime runtime) {
        return (Map<String, Long>) runtime.status().get("drops");
    }

    private static boolean isFinal(AppLedgerRuntime runtime, String id) {
        return runtime.messageHeight(hex(id)).isPresent();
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

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    private static byte[] hex(String id) {
        return HexFormat.of().parseHex(id);
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String publicKeyHex(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static int freePort() throws Exception {
        try (ServerSocket reservation = new ServerSocket(0)) {
            return reservation.getLocalPort();
        }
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
}
