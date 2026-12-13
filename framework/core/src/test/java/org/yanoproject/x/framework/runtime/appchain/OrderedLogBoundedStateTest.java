package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 M2, T10 and I4 for the ordered log, through the production commit path ({@link LargeStateHarness}: the
 * system-input kernel, the MPF backend on RocksDB). After the first block, which also carries the framework's one-time
 * genesis writes, every block writes exactly one MPF key, its entry, whatever the number of messages; and the keys of
 * the removed finalized-message index (a record per message and a tip, ADR-071 D4) are never written.
 *
 * <p>It prints the state-root work per message from the MPF cost counters (ADR-071 M0) as a {@code COST|} line.</p>
 */
class OrderedLogBoundedStateTest {
    private static final String CHAIN = "ordered-log-bounded";
    private static final String TOPIC = "orders";
    private static final int BLOCKS = 40;
    private static final int MESSAGES = 250;
    /** The harness's envelopes: sender {@code 0x11...}, never expiring, sequence numbers counted from 1. */
    private static final byte[] SENDER = HexFormat.of().parseHex("11".repeat(32));
    private static final long EXPIRES_AT = 4_000_000_000L;
    /** The removed index's namespace, spelled here rather than taken from code (ADR-071 §1.2). */
    private static final byte[] REMOVED_NAMESPACE = "~yano/finalized-message/v1/".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path dir;

    @Test
    void everyBlockWritesOnlyItsEntry() throws Exception {
        try (LargeStateHarness harness = LargeStateHarness.open(dir, CHAIN, Map.of(), 0, MESSAGES)) {
            OrderedLogStateMachine machine = new OrderedLogStateMachine();
            List<byte[]> bodies = new ArrayList<>();
            harness.apply(machine, block(1, bodies), timestamp(1));
            LargeStateHarness.Reading afterGenesis = harness.read();
            for (int height = 2; height <= BLOCKS; height++) {
                MpfCostCounters.Snapshot before = harness.read().cost();
                harness.apply(machine, block(height, bodies), timestamp(height));
                MpfCostCounters.Snapshot block = harness.read().cost().minus(before);
                // T10, I4: one key per block, none per message.
                assertThat(block.updates()).as("MPF keys written by block %d", height).isEqualTo(1);
            }
            MpfCostCounters.Snapshot cost = harness.read().cost().minus(afterGenesis.cost());
            long messages = (long) (BLOCKS - 1) * MESSAGES;
            System.out.printf("COST|ordered-log|blocks %d|messages %d|updates %d|updates/message %.4f"
                            + "|hashes/message %.2f|flush ns/message %.0f%n", BLOCKS - 1, messages, cost.updates(),
                    (double) cost.updates() / messages, (double) cost.updateHashes() / messages,
                    (double) cost.flushNanos() / messages);

            for (long height = 1; height <= BLOCKS; height++) {
                var entry = FinalizedBlockMessageRootIndex.decode(
                        harness.get(FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow());
                assertThat(entry.messageCount()).isEqualTo(MESSAGES);
            }
            // T10 state diff: neither a per-message record nor the tip of the removed index is in the state.
            assertThat(harness.get(removedKey("tip".getBytes(StandardCharsets.US_ASCII)))).isEmpty();
            for (int sequence = 1; sequence <= bodies.size(); sequence++) {
                byte[] messageId = AppMessage.computeMessageId(CHAIN, TOPIC, SENDER, sequence, EXPIRES_AT,
                        bodies.get(sequence - 1));
                assertThat(harness.get(removedKey(messageId))).as("message %d", sequence).isEmpty();
            }
        }
    }

    private static List<StateMachineConformance.CorpusMessage> block(int height, List<byte[]> bodies) {
        List<StateMachineConformance.CorpusMessage> messages = new ArrayList<>(MESSAGES);
        for (int index = 0; index < MESSAGES; index++) {
            byte[] body = ("order-" + height + "-" + index).getBytes(StandardCharsets.UTF_8);
            bodies.add(body);
            messages.add(new StateMachineConformance.CorpusMessage(TOPIC, body));
        }
        return messages;
    }

    private static long timestamp(int height) {
        return 1_700_000_000_000L + height * 1_000L;
    }

    private static byte[] removedKey(byte[] suffix) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(REMOVED_NAMESPACE);
        return digest.digest(suffix);
    }
}
