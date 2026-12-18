package org.yanoproject.x.framework.api.appchain.codec;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.serializers.AppMsgSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A lookup by message id reads one message from the stored block bytes (message status, inclusion proof), and gives
 * what a full decode and a scan of the block give. The last test measures the per-lookup cost on a block of 1,000
 * messages, the shape of a payments block at 1M accounts.
 */
class StoredMessageLookupTest {
    private static final String CHAIN = "lookup-chain";
    private static final int MESSAGES = 1_000;

    @Test
    void everyMessageOfAThousandMessageBlockMatchesAFullDecode() {
        for (AppBlock block : List.of(block(messages(MESSAGES), certifiedView()), stripped(block(messages(MESSAGES),
                FinalityCert.empty())))) {
            byte[] stored = AppBlockCodec.serialize(block);
            AppBlock decoded = AppBlockCodec.deserialize(stored);
            List<byte[]> ids = decoded.messages().stream().map(AppMessage::getMessageId).toList();
            for (int index = 0; index < decoded.messages().size(); index++) {
                AppMessage expected = decoded.messages().get(index);
                AppBlockCodec.MessageLookup lookup = AppBlockCodec.lookupMessage(stored, expected.getMessageId());

                assertThat(lookup.held()).isTrue();
                assertThat(lookup.index()).isEqualTo(index);
                assertSameMessage(lookup.message(), expected);
                assertThat(lookup.chainId()).isEqualTo(decoded.chainId());
                assertThat(lookup.height()).isEqualTo(decoded.height());
                assertThat(lookup.messagesRoot()).isEqualTo(decoded.messagesRoot());
                assertThat(lookup.blockHash()).isEqualTo(AppBlockCodec.blockHash(decoded));
                assertThat(lookup.messageIds()).hasSize(ids.size());
                for (int i = 0; i < ids.size(); i++) {
                    assertThat(lookup.messageIds().get(i)).isEqualTo(ids.get(i));
                }
            }
        }
    }

    @Test
    void anIdTheBlockDoesNotHoldIsNotHeld() {
        byte[] absent = new byte[32];
        Arrays.fill(absent, (byte) 0x5a);
        for (AppBlock block : List.of(block(messages(3), FinalityCert.empty()), block(List.of(),
                FinalityCert.empty()))) {
            AppBlockCodec.MessageLookup lookup = AppBlockCodec.lookupMessage(AppBlockCodec.serialize(block), absent);
            assertThat(lookup.held()).isFalse();
            assertThat(lookup.index()).isEqualTo(-1);
            assertThat(lookup.message()).isNull();
            assertThat(lookup.chainId()).isEqualTo(CHAIN);
            assertThat(lookup.blockHash()).isEqualTo(AppBlockCodec.blockHash(block));
            assertThat(MessageInclusionProof.fromLookup(lookup, absent)).isEmpty();
        }
    }

    @Test
    void theInclusionProofFromALookupIsTheProofFromTheBlock() {
        AppBlock block = block(messages(MESSAGES), certifiedView());
        byte[] stored = AppBlockCodec.serialize(block);
        for (int index : new int[]{0, 1, 499, 998, 999}) {
            byte[] id = block.messages().get(index).getMessageId();
            MessageInclusionProof expected = MessageInclusionProof.fromBlock(block, id).orElseThrow();
            MessageInclusionProof actual = MessageInclusionProof.fromLookup(
                    AppBlockCodec.lookupMessage(stored, id), id).orElseThrow();
            assertThat(actual.chainId()).isEqualTo(expected.chainId());
            assertThat(actual.blockHeight()).isEqualTo(expected.blockHeight());
            assertThat(actual.blockHash()).isEqualTo(expected.blockHash());
            assertThat(actual.messagesRoot()).isEqualTo(expected.messagesRoot());
            assertThat(actual.messageIndex()).isEqualTo(expected.messageIndex());
            assertThat(actual.leafCount()).isEqualTo(expected.leafCount());
            assertThat(actual.siblings()).hasSameSizeAs(expected.siblings());
            for (int i = 0; i < expected.siblings().size(); i++) {
                assertThat(actual.siblings().get(i)).isEqualTo(expected.siblings().get(i));
            }
            assertThat(actual.verifiesRoot()).isTrue();
        }
    }

    @Test
    void malformedStoredBytesAreRefused() {
        byte[] stored = AppBlockCodec.serialize(block(messages(4), FinalityCert.empty()));
        byte[] id = AppBlockCodec.deserialize(stored).messages().get(2).getMessageId();
        assertThatThrownBy(() -> AppBlockCodec.lookupMessage(Arrays.copyOf(stored, stored.length - 1), id))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] trailing = Arrays.copyOf(stored, stored.length + 1);
        assertThatThrownBy(() -> AppBlockCodec.lookupMessage(trailing, id))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppBlockCodec.lookupMessage(new byte[]{(byte) 0x80}, id))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void skipItemSkipsNestedItemsAndKeepsTheRefusals() {
        byte[] encoded = CanonicalCborWriter.encode(writer -> writer.writeArrayHeader(3)
                .writeArrayHeader(2).writeText("nested").writeBytes(new byte[300])
                .writeUint(70_000)
                .writeText("last"));
        CanonicalCborReader reader = CanonicalCborReader.of(encoded);
        reader.expectArray(3);
        reader.skipItem();
        reader.skipItem();
        assertThat(reader.readText(0, 10)).isEqualTo("last");
        reader.requireEnd();

        // A non-minimal head is refused while skipping too.
        assertThatThrownBy(() -> CanonicalCborReader.of(new byte[]{0x18, 0x01}).skipItem())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CanonicalCborReader.of(new byte[]{(byte) 0xc0, 0x01}).skipItem())
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Per-lookup cost on a block of 1,000 messages: the full decode and scan the message route and the inclusion
     * proof did before, against the lookup they do now. And the per-receipt read of a block's 1,000 outcome rows
     * (decode and leaf hash of each), with the 64 KiB reader buffer it allocated per row before and the right-sized
     * one now. Prints the numbers; asserts only a wide margin.
     */
    @Test
    void perLookupCostOnAThousandMessageBlock() {
        AppBlock block = block(messages(MESSAGES), certifiedView());
        byte[] stored = AppBlockCodec.serialize(block);
        byte[][] ids = block.messages().stream().map(AppMessage::getMessageId).toArray(byte[][]::new);

        long fullDecode = nanosPerOp(200, i -> {
            byte[] id = ids[(i * 37) % ids.length];
            AppBlock decoded = AppBlockCodec.deserialize(stored);
            for (AppMessage message : decoded.messages()) {
                if (message.getMessageIdHex().equalsIgnoreCase(HexUtil.encodeHexString(id))) {
                    return message.getSenderSeq();
                }
            }
            return -1;
        });
        long lookup = nanosPerOp(2_000, i -> AppBlockCodec.lookupMessage(stored, ids[(i * 37) % ids.length])
                .message().getSenderSeq());

        List<byte[]> rows = new ArrayList<>();
        for (int ordinal = 0; ordinal < MESSAGES; ordinal++) {
            rows.add(new OutcomeRecordV1(7, ordinal, "payments", ids[ordinal], new byte[120]).encode());
        }
        long rowsWideBuffer = nanosPerOp(50, i -> {
            long sum = 0;
            for (byte[] row : rows) {
                // The reader OutcomeRecordV1.decode built per row before: a stream reader's 64 KiB buffer.
                CanonicalCborReader wide = new CanonicalCborReader(new ByteArrayInputStream(row), row.length);
                wide.expectArray(5);
                long height = wide.readUint();
                int ordinal = (int) wide.readUint();
                OutcomeRecordV1 record = new OutcomeRecordV1(height, ordinal, wide.readText(1, 64),
                        wide.readBytes(1, 64), wide.readBytes(0, 4096));
                wide.requireEnd();
                sum += record.hash()[0] == 0 ? 0 : 1;
            }
            return sum;
        });
        long rowsSized = nanosPerOp(50, i -> {
            long sum = 0;
            for (byte[] row : rows) {
                sum += OutcomeRecordV1.decode(row).hash()[0] == 0 ? 0 : 1;
            }
            return sum;
        });

        System.out.printf("block of %d messages, %d bytes: full decode + scan %.1f us/lookup, lookup %.1f us/lookup"
                        + " (%.0fx)%n", MESSAGES, stored.length, fullDecode / 1e3, lookup / 1e3,
                (double) fullDecode / lookup);
        System.out.printf("%d outcome rows per receipt (decode + leaf hash): 64 KiB reader per row %.1f us,"
                        + " sized reader %.1f us%n", MESSAGES, rowsWideBuffer / 1e3, rowsSized / 1e3);
        assertThat(lookup * 5).as("a lookup is far cheaper than a full decode").isLessThan(fullDecode);
    }

    private interface Op {
        long run(int iteration);
    }

    private static long nanosPerOp(int iterations, Op op) {
        long sink = 0;
        for (int i = 0; i < iterations; i++) {
            sink += op.run(i);
        }
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            sink += op.run(i);
        }
        long elapsed = System.nanoTime() - start;
        assertThat(sink).isNotEqualTo(Long.MIN_VALUE);
        return elapsed / iterations;
    }

    private static void assertSameMessage(AppMessage actual, AppMessage expected) {
        assertThat(actual.getVersion()).isEqualTo(expected.getVersion());
        assertThat(actual.getMessageId()).isEqualTo(expected.getMessageId());
        assertThat(actual.getChainId()).isEqualTo(expected.getChainId());
        assertThat(actual.getTopic()).isEqualTo(expected.getTopic());
        assertThat(actual.getSender()).isEqualTo(expected.getSender());
        assertThat(actual.getSenderSeq()).isEqualTo(expected.getSenderSeq());
        assertThat(actual.getExpiresAt()).isEqualTo(expected.getExpiresAt());
        assertThat(actual.getBody()).isEqualTo(expected.getBody());
        assertThat(actual.getAuthScheme()).isEqualTo(expected.getAuthScheme());
        assertThat(actual.getAuthProof()).isEqualTo(expected.getAuthProof());
        // Re-encoded, the message is byte for byte the stored one.
        assertThat(CborSerializationUtil.serialize(AppMsgSubmissionSerializers.serializeAppMessage(actual)))
                .isEqualTo(CborSerializationUtil.serialize(AppMsgSubmissionSerializers.serializeAppMessage(expected)));
    }

    /** Payments-shaped messages: varied senders, topics, sequences and bodies, each with a 64-byte signature. */
    private static List<AppMessage> messages(int count) {
        List<AppMessage> messages = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] sender = new byte[32];
            sender[0] = (byte) i;
            sender[1] = (byte) (i >>> 8);
            String topic = i % 3 == 0 ? "payments.transfer" : "payments.deposit";
            byte[] body = ("{\"to\":" + (i * 7919) + ",\"amount\":" + (i * 13 + 1) + ",\"asset\":\"ada\",\"memo\":\""
                    + "x".repeat(i % 50) + "\"}").getBytes(StandardCharsets.UTF_8);
            long seq = 1L + i * 1_000_003L;
            long expiresAt = 1_900_000_000L + i;
            byte[] id = AppMessage.computeMessageId(CHAIN, topic, sender, seq, expiresAt, body);
            byte[] signature = new byte[64];
            Arrays.fill(signature, (byte) i);
            messages.add(AppMessage.builder().messageId(id).chainId(CHAIN).topic(topic).sender(sender)
                    .senderSeq(seq).expiresAt(expiresAt).body(body).authScheme(1).authProof(signature).build());
        }
        return messages;
    }

    private static AppBlock block(List<AppMessage> messages, FinalityCert cert) {
        byte[] justification = new byte[700];
        Arrays.fill(justification, (byte) 3);
        byte[] proposer = new byte[32];
        proposer[5] = 9;
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 4_242, filled(1), 6, filled(2), 1_710_000_000L,
                filled(4), 1_710_000_000_123L, AppBlockCodec.messagesRoot(messages), filled(5), messages, proposer,
                justification, cert);
    }

    /** The block a prune of bodies (or the ADR-076 body archive) leaves: ids and fields kept, bodies dropped. */
    private static AppBlock stripped(AppBlock block) {
        List<AppMessage> stubs = block.messages().stream().map(message -> AppMessage.builder()
                .version(message.getVersion()).messageId(message.getMessageId()).chainId(message.getChainId())
                .topic(message.getTopic()).sender(message.getSender()).senderSeq(message.getSenderSeq())
                .expiresAt(message.getExpiresAt()).body(new byte[0]).authScheme(message.getAuthScheme())
                .authProof(new byte[0]).build()).toList();
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(),
                block.view(), block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                block.messagesRoot(), block.stateRoot(), stubs, block.proposer(), block.justification(),
                block.cert());
    }

    private static FinalityCert certifiedView() {
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            byte[] signer = new byte[32];
            signer[0] = (byte) i;
            signatures.add(new FinalityCert.Signature(signer, new byte[64]));
        }
        return new FinalityCert(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW, 7, signatures);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
