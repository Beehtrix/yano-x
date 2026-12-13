package org.yanoproject.x.framework.runtime.appchain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-070 T1 (codec), T2 (differential rebuild against an independent encoder) and T3 (commitment checks) at the
 * codec and rebuilder level.
 */
class CompactProposalCodecTest {

    private static final String CHAIN = "compact-codec";
    private static final AppMessageSigner A = EngineCluster.signer(91);
    private static final AppMessageSigner B = EngineCluster.signer(92);

    // ------------------------------------------------------------------ T1

    @Test
    void canonicalRoundTripAndRebuild() {
        AppBlock block = block(List.of(message(A, "orders", "one", 1), message(B, "orders", "two", 2),
                message(A, "~l1/utxo", "three", 3)));
        byte[] body = CompactProposalCodec.encode(block, message -> message.getTopic().startsWith("~"));
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(body, 1 << 20);
        assertThat(compact.messageCount()).isEqualTo(3);
        assertThat(compact.prefilled()).containsOnlyKeys(2);
        assertThat(compact.blockHash()).isEqualTo(AppBlockCodec.blockHash(block));
        assertThat(compact.rootMatchesIds()).isTrue();
        CompactRebuilder.Result result = new CompactRebuilder(compact).attempt(List.of(source(block.messages())));
        assertThat(result.outcome()).isEqualTo(CompactRebuilder.Outcome.COMPLETE);
        assertThat(result.bytes()).isEqualTo(AppBlockCodec.serialize(block));
        assertThat(CompactProposalCodec.describes(body, AppBlockCodec.serialize(block), 1 << 20)).isTrue();
    }

    @Test
    void decodeIsBoundedAndCanonicalOnly() {
        AppBlock block = block(List.of(message(A, "orders", "one", 1), message(B, "orders", "two", 2)));
        byte[] body = CompactProposalCodec.encode(block, message -> false);
        assertThatThrownBy(() -> CompactProposalCodec.decode(body, body.length - 1))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] trailing = java.util.Arrays.copyOf(body, body.length + 1);
        assertThatThrownBy(() -> CompactProposalCodec.decode(trailing, 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
        // A non-minimal integer encoding of the format field.
        byte[] nonCanonical = new byte[body.length + 1];
        nonCanonical[0] = body[0];
        nonCanonical[1] = 0x18;
        nonCanonical[2] = 0x01;
        System.arraycopy(body, 2, nonCanonical, 3, body.length - 2);
        assertThatThrownBy(() -> CompactProposalCodec.decode(nonCanonical, 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CompactProposalCodec.decode(new byte[0], 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void duplicateIdsAndDescendingInlineIndicesAreRefused() {
        AppMessage one = message(A, "orders", "one", 1);
        AppBlock duplicated = block(List.of(one, one));
        assertThatThrownBy(() -> CompactProposalCodec.decode(
                CompactProposalCodec.encode(duplicated, message -> false), 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
        AppBlock block = block(List.of(one, message(A, "orders", "two", 2)));
        CompactProposalCodec.Compact compact = CompactProposalCodec.decode(
                CompactProposalCodec.encode(block, message -> true), 1 << 20);
        // Re-encode with the two inline entries swapped: a descending index.
        Array root = (Array) CborSerializationUtil.deserializeOne(CompactProposalCodec.encode(block, m -> true));
        Array inline = (Array) root.getDataItems().get(7);
        Array swapped = new Array();
        swapped.add(inline.getDataItems().get(1));
        swapped.add(inline.getDataItems().get(0));
        root.getDataItems().set(7, swapped);
        assertThatThrownBy(() -> CompactProposalCodec.decode(CborSerializationUtil.serialize(root), 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(compact.prefilled()).hasSize(2);
    }

    /** The sizes together are bounded too: a list whose sum exceeds the budget is refused at decode. */
    @Test
    void summedSizesAboveTheBudgetAreRefusedAtDecode() {
        AppBlock block = block(List.of(message(A, "orders", "one", 1), message(B, "orders", "two", 2)));
        Array root = (Array) CborSerializationUtil.deserializeOne(CompactProposalCodec.encode(block, m -> false));
        Array sizes = new Array();
        sizes.add(new UnsignedInteger(600_000));
        sizes.add(new UnsignedInteger(600_000)); // each within 1 MiB, together above it
        root.getDataItems().set(5, sizes);
        byte[] body = CborSerializationUtil.serialize(root);
        assertThatThrownBy(() -> CompactProposalCodec.decode(body, 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(CompactProposalCodec.decode(body, 2 << 20).totalSizes()).isEqualTo(1_200_000);
    }

    @Test
    void anotherFormatIsRefused() {
        AppBlock block = block(List.of(message(A, "orders", "one", 1)));
        Array root = (Array) CborSerializationUtil.deserializeOne(CompactProposalCodec.encode(block, m -> false));
        root.getDataItems().set(0, new UnsignedInteger(2));
        assertThatThrownBy(() -> CompactProposalCodec.decode(CborSerializationUtil.serialize(root), 1 << 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void needFullRoundTripIsBounded() {
        CompactProposalCodec.NeedFull request = new CompactProposalCodec.NeedFull(9, 2, hash(5));
        byte[] encoded = CompactProposalCodec.encodeNeedFull(request);
        assertThat(encoded.length).isLessThanOrEqualTo(CompactProposalCodec.MAX_NEED_FULL_BYTES);
        CompactProposalCodec.NeedFull decoded = CompactProposalCodec.decodeNeedFull(encoded);
        assertThat(decoded.key()).isEqualTo(request.key());
        assertThatThrownBy(() -> CompactProposalCodec.decodeNeedFull(new byte[129]))
                .isInstanceOf(IllegalArgumentException.class);
        byte[] trailing = java.util.Arrays.copyOf(encoded, encoded.length + 1);
        assertThatThrownBy(() -> CompactProposalCodec.decodeNeedFull(trailing))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ T2

    /** Random blocks and random pool subsets: a complete rebuild is always the block's own bytes. */
    @Test
    void differentialRebuildOverRandomPoolSubsets() {
        Random random = new Random(70);
        for (int round = 0; round < 40; round++) {
            List<AppMessage> messages = new ArrayList<>();
            int count = 1 + random.nextInt(30);
            for (int index = 0; index < count; index++) {
                AppMessageSigner sender = random.nextBoolean() ? A : B;
                String topic = switch (random.nextInt(4)) {
                    case 0 -> "payments";
                    case 1 -> "orders";
                    case 2 -> "~governance/member-add";
                    default -> "~l1/utxo";
                };
                messages.add(message(sender, topic, "r" + round + "-" + index + "-" + random.nextInt(), 1 + index));
            }
            AppBlock block = block(messages);
            Set<Integer> inline = new HashSet<>();
            Set<Integer> pooled = new HashSet<>();
            for (int index = 0; index < count; index++) {
                if (random.nextInt(5) == 0) {
                    inline.add(index);
                } else if (random.nextInt(4) != 0) {
                    pooled.add(index);
                }
            }
            byte[] body = CompactProposalCodec.encode(block, message -> inline.contains(messages.indexOf(message)));
            CompactRebuilder rebuilder = new CompactRebuilder(CompactProposalCodec.decode(body, 1 << 22));
            List<AppMessage> pool = new ArrayList<>();
            pooled.forEach(index -> pool.add(messages.get(index)));
            CompactRebuilder.Result first = rebuilder.attempt(List.of(source(pool)));
            int expectedMissing = count - (int) java.util.stream.IntStream.range(0, count)
                    .filter(index -> inline.contains(index) || pooled.contains(index)).count();
            if (expectedMissing == 0) {
                assertThat(first.outcome()).isEqualTo(CompactRebuilder.Outcome.COMPLETE);
                assertThat(first.bytes()).isEqualTo(AppBlockCodec.serialize(block));
                continue;
            }
            assertThat(first.outcome()).isEqualTo(CompactRebuilder.Outcome.MISSING);
            assertThat(first.missing()).isEqualTo(expectedMissing);
            CompactRebuilder.Result second = rebuilder.attempt(List.of(source(messages)));
            assertThat(second.outcome()).isEqualTo(CompactRebuilder.Outcome.COMPLETE);
            assertThat(second.bytes()).isEqualTo(AppBlockCodec.serialize(block));
            assertThat(rebuilder.missingAtFirstLookup()).isEqualTo(expectedMissing);
        }
    }

    /**
     * T2 against {@code adr070/compact_golden.py}, an independent encoder (cbor2 and hashlib.blake2b): the message
     * ids, messages root, sizes, auth digest, full block and compact form computed here equal its bytes exactly, and a
     * rebuild from its pool subset plus the full set yields its full block.
     */
    @Test
    void matchesTheIndependentEncoder() throws Exception {
        JsonNode golden;
        try (InputStream in = getClass().getResourceAsStream("/adr070/compact_golden.json")) {
            golden = new ObjectMapper().readTree(in);
        }
        assertThat(golden.path("cases").size()).isEqualTo(4);
        for (JsonNode testCase : golden.path("cases")) {
            List<AppMessage> messages = new ArrayList<>();
            for (JsonNode m : testCase.path("messages")) {
                messages.add(new AppMessage(m.path("version").asInt(), hex(m, "id"), m.path("chain").asText(),
                        m.path("topic").asText(), hex(m, "sender"), m.path("seq").asLong(), m.path("expires").asLong(),
                        hex(m, "body"), m.path("scheme").asInt(), hex(m, "proof")));
            }
            JsonNode h = testCase.path("header");
            AppBlock block = new AppBlock(h.path("version").asInt(), h.path("chain").asText(),
                    h.path("height").asLong(), hex(h, "context"), h.path("view").asLong(), hex(h, "prev"),
                    h.path("l1Slot").asLong(), hex(h, "l1Hash"), h.path("timestamp").asLong(),
                    hex(h, "messagesRoot"), hex(h, "stateRoot"), messages, hex(h, "proposer"),
                    hex(h, "justification"), FinalityCert.empty());
            JsonNode expected = testCase.path("expected");
            String name = testCase.path("name").asText();
            for (int index = 0; index < messages.size(); index++) {
                assertThat(messages.get(index).hasValidMessageId()).as("%s id %d", name, index).isTrue();
                assertThat(CompactProposalCodec.envelopeSize(messages.get(index)))
                        .isEqualTo(expected.path("sizes").get(index).asLong());
            }
            assertThat(AppBlockCodec.messagesRoot(messages)).as(name).isEqualTo(hex(expected, "messagesRoot"));
            assertThat(AppBlockCodec.serialize(block)).as(name).isEqualTo(hex(expected, "full"));
            assertThat(CompactProposalCodec.authDigest(messages)).as(name).isEqualTo(hex(expected, "authDigest"));
            Set<Integer> inline = new HashSet<>();
            testCase.path("inline").forEach(node -> inline.add(node.asInt()));
            byte[] compact = CompactProposalCodec.encode(block, message -> inline.contains(messages.indexOf(message)));
            assertThat(compact).as(name).isEqualTo(hex(expected, "compact"));
            List<AppMessage> pool = new ArrayList<>();
            testCase.path("pool").forEach(node -> pool.add(messages.get(node.asInt())));
            CompactRebuilder rebuilder = new CompactRebuilder(CompactProposalCodec.decode(compact, 1 << 22));
            CompactRebuilder.Result partial = rebuilder.attempt(List.of(source(pool)));
            if (partial.outcome() != CompactRebuilder.Outcome.COMPLETE) {
                partial = rebuilder.attempt(List.of(source(messages)));
            }
            assertThat(partial.bytes()).as(name).isEqualTo(hex(expected, "full"));
        }
    }

    // ------------------------------------------------------------------ T3

    @Test
    void aBodyWithAnotherIdIsNotUsed() {
        AppMessage one = message(A, "orders", "one", 1);
        AppMessage other = message(A, "orders", "other", 9);
        CompactRebuilder rebuilder = rebuilder(block(List.of(one)), m -> false);
        CompactRebuilder.Result result = rebuilder.attempt(List.of(id -> other));
        assertThat(result.outcome()).isEqualTo(CompactRebuilder.Outcome.MISSING);
    }

    @Test
    void aMatchingIdWithAnotherSizeRejectsTheProposal() {
        AppMessage one = message(A, "orders", "one", 1);
        AppBlock block = block(List.of(one));
        CompactProposalCodec.Compact honest = CompactProposalCodec.decode(
                CompactProposalCodec.encode(block, m -> false), 1 << 20);
        CompactProposalCodec.Compact lying = new CompactProposalCodec.Compact(honest.header(), honest.ids(),
                new long[]{honest.sizes()[0] + 1}, honest.authDigest(), honest.prefilled());
        CompactRebuilder.Result result = new CompactRebuilder(lying).attempt(List.of(source(List.of(one))));
        assertThat(result.outcome()).isEqualTo(CompactRebuilder.Outcome.INVALID);
        assertThat(result.reason()).isEqualTo("size");
    }

    @Test
    void anInlineEnvelopeWhoseIdIsNotItsIndexRejectsTheProposal() {
        AppMessage one = message(A, "orders", "one", 1);
        AppMessage two = message(A, "orders", "two", 2);
        CompactProposalCodec.Compact honest = CompactProposalCodec.decode(
                CompactProposalCodec.encode(block(List.of(one, two)), m -> false), 1 << 20);
        CompactProposalCodec.Compact swapped = new CompactProposalCodec.Compact(honest.header(), honest.ids(),
                honest.sizes(), honest.authDigest(), Map.of(0, two));
        CompactRebuilder.Result result = new CompactRebuilder(swapped).attempt(List.of(source(List.of(one, two))));
        assertThat(result.outcome()).isEqualTo(CompactRebuilder.Outcome.INVALID);
        assertThat(result.reason()).isEqualTo("prefilled-id");
    }

    @Test
    void idsWhoseRootIsNotTheHeadersRejectTheProposal() {
        AppMessage one = message(A, "orders", "one", 1);
        AppMessage two = message(A, "orders", "two", 2);
        CompactProposalCodec.Compact honest = CompactProposalCodec.decode(
                CompactProposalCodec.encode(block(List.of(one, two)), m -> false), 1 << 20);
        CompactProposalCodec.Compact reordered = new CompactProposalCodec.Compact(honest.header(),
                List.of(honest.ids().get(1), honest.ids().get(0)), honest.sizes(), honest.authDigest(), Map.of());
        assertThat(reordered.rootMatchesIds()).isFalse();
        assertThat(new CompactRebuilder(reordered).attempt(List.of(source(List.of(one, two)))).reason())
                .isEqualTo("messages-root");
    }

    /**
     * A held copy whose id and size match but whose signature bytes differ (a second valid signature by the same
     * key): the rebuild does not complete with it, because the bytes would not be the proposal's.
     */
    @Test
    void aCopyWithOtherSignatureBytesDoesNotRebuild() {
        AppMessage one = message(A, "orders", "one", 1);
        AppMessage resigned = resigned(one, EngineCluster.seed(91));
        assertThat(resigned.getMessageIdHex()).isEqualTo(one.getMessageIdHex());
        assertThat(resigned.getAuthProof()).isNotEqualTo(one.getAuthProof());
        assertThat(AppMessageSigner.verify(resigned.getAuthProof(), resigned.signedBodyBytes(), A.publicKey()))
                .isTrue();
        AppBlock block = block(List.of(one));
        CompactRebuilder.Result result = rebuilder(block, m -> false).attempt(List.of(source(List.of(resigned))));
        assertThat(result.outcome()).isEqualTo(CompactRebuilder.Outcome.AUTH_MISMATCH);
        assertThat(CompactProposalCodec.describes(CompactProposalCodec.encode(block, m -> false),
                AppBlockCodec.serialize(block(List.of(resigned))), 1 << 20)).isFalse();
    }

    // ------------------------------------------------------------------ helpers

    static AppMessage resigned(AppMessage message, byte[] seed) {
        byte[] signature = AlternateNonceSigner.sign(seed, message.signedBodyBytes(),
                "alternate-nonce".getBytes(StandardCharsets.UTF_8));
        return new AppMessage(message.getVersion(), message.getMessageId(), message.getChainId(), message.getTopic(),
                message.getSender(), message.getSenderSeq(), message.getExpiresAt(), message.getBody(),
                message.getAuthScheme(), signature);
    }

    private static CompactRebuilder rebuilder(AppBlock block, java.util.function.Predicate<AppMessage> inline) {
        return new CompactRebuilder(CompactProposalCodec.decode(CompactProposalCodec.encode(block, inline), 1 << 20));
    }

    private static Function<byte[], AppMessage> source(List<AppMessage> messages) {
        Map<String, AppMessage> byId = new HashMap<>();
        messages.forEach(message -> byId.put(message.getMessageIdHex(), message));
        return id -> byId.get(HexUtil.encodeHexString(id));
    }

    private static byte[] hex(JsonNode node, String field) {
        return HexUtil.decodeHexString(node.path(field).asText());
    }

    private static AppMessage message(AppMessageSigner sender, String topic, String body, long sequence) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        long expiresAt = 4_000_000_000L;
        byte[] signed = AppMessage.signedBodyBytes(CHAIN, topic, sender.publicKey(), sequence, expiresAt, bytes);
        return new AppMessage(AppMessage.ENVELOPE_VERSION,
                AppMessage.computeMessageId(CHAIN, topic, sender.publicKey(), sequence, expiresAt, bytes), CHAIN,
                topic, sender.publicKey(), sequence, expiresAt, bytes, 0, sender.sign(signed));
    }

    private static AppBlock block(List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 4, hash(1), 0, hash(2), 0, new byte[0],
                1_765_000_000_000L, AppBlockCodec.messagesRoot(messages), hash(3), messages, A.publicKey(),
                new byte[0], FinalityCert.empty());
    }

    private static byte[] hash(int fill) {
        byte[] hash = new byte[32];
        java.util.Arrays.fill(hash, (byte) fill);
        return hash;
    }
}
