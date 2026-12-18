package org.yanoproject.x.framework.rest;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.PendingMessageStatus;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceBundle;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.proof.MessageProofPackageV1;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** GET messages/{id} for ids this node accepted but did not finalize under that id (ADR 008.1.1, I1.2b). */
class AppChainMessageStatusResourceTest {
    private static final String OLD = "aa".repeat(32);
    private static final String NEW = "bb".repeat(32);

    @Test
    void unknownIdStays404() {
        try (Response response = resource(null, Optional.empty()).messageById(OLD)) {
            assertEquals(404, response.getStatus());
        }
    }

    @Test
    void resequencedIdAnswersWithTheFinalizedMessageUnderItsNewId() {
        AppMessage message = message(NEW);
        try (Response response = resource(message, Optional.of(new PendingMessageStatus(OLD,
                PendingMessageStatus.State.RESEQUENCED, NEW))).messageById(OLD)) {
            assertEquals(200, response.getStatus());
            Map<?, ?> body = (Map<?, ?>) response.getEntity();
            assertEquals(OLD, body.get("resequencedFrom"));
            assertEquals(NEW, body.get("messageId"));
            assertEquals(7L, body.get("height"));
        }
    }

    /**
     * A finalized message is answered from its block without decoding the block's other messages (the gateway here
     * refuses a whole-block read), with the same body: id, chain, height, index, topic, sender, sequence and body.
     */
    @Test
    void aFinalizedMessageIsReadWithoutDecodingItsWholeBlock() {
        AppMessage message = message(NEW);
        try (Response response = resource(message, Optional.empty()).messageById(NEW)) {
            assertEquals(200, response.getStatus());
            Map<?, ?> body = (Map<?, ?>) response.getEntity();
            assertEquals(List.of("messageId", "chainId", "height", "index", "topic", "sender", "senderSeq",
                    "bodyHex"), List.copyOf(body.keySet()));
            assertEquals(NEW, body.get("messageId"));
            assertEquals("status-chain", body.get("chainId"));
            assertEquals(7L, body.get("height"));
            assertEquals(0, body.get("index"));
            assertEquals("t", body.get("topic"));
            assertEquals("00".repeat(32), body.get("sender"));
            assertEquals(9L, body.get("senderSeq"));
            assertEquals("01", body.get("bodyHex"));
        }
    }

    @Test
    void resequencedIdStill404WhileTheNewIdIsPending() {
        try (Response response = resource(null, Optional.of(new PendingMessageStatus(OLD,
                PendingMessageStatus.State.RESEQUENCED, NEW))).messageById(OLD)) {
            assertEquals(404, response.getStatus());
            Map<?, ?> body = (Map<?, ?>) response.getEntity();
            assertEquals("RESEQUENCED", body.get("status"));
            assertEquals(NEW, body.get("currentMessageId"));
            assertFalse(body.containsKey("height"));
        }
    }

    @Test
    void droppedStaleIs410() {
        try (Response response = resource(null, Optional.of(new PendingMessageStatus(OLD,
                PendingMessageStatus.State.DROPPED_STALE, OLD))).messageById(OLD)) {
            assertEquals(410, response.getStatus());
            assertEquals("DROPPED_STALE", ((Map<?, ?>) response.getEntity()).get("status"));
        }
    }

    /**
     * F1: a proof route must not answer a bare 404 for an id this node re-sequenced; the body names the id to fetch
     * the proof under, the same body GET messages/{id} gives.
     */
    @Test
    void proofRoutesOfAResequencedIdPointToTheCurrentId() {
        AppChainResource.ChainScopedResource resource = resource(message(NEW), Optional.of(
                new PendingMessageStatus(OLD, PendingMessageStatus.State.RESEQUENCED, NEW)));
        for (Response response : List.of(resource.messageProof(OLD), resource.messageProofPackage(OLD))) {
            try (response) {
                assertEquals(404, response.getStatus());
                Map<?, ?> body = (Map<?, ?>) response.getEntity();
                assertEquals("RESEQUENCED", body.get("status"));
                assertEquals(NEW, body.get("currentMessageId"));
            }
        }
    }

    /** Evidence and topic-command receipts are keyed by the current id; a miss names it, like the proof routes. */
    @Test
    void evidenceAndTopicReceiptOfAResequencedIdPointToTheCurrentId() {
        AppChainResource.ChainScopedResource resource = resource(message(NEW), Optional.of(
                new PendingMessageStatus(OLD, PendingMessageStatus.State.RESEQUENCED, NEW)));
        for (Response response : List.of(resource.evidence(OLD), resource.topicReceipt(OLD))) {
            try (response) {
                assertEquals(404, response.getStatus());
                Map<?, ?> body = (Map<?, ?>) response.getEntity();
                assertEquals("RESEQUENCED", body.get("status"));
                assertEquals(NEW, body.get("currentMessageId"));
            }
        }
        for (Response response : List.of(resource.evidence(NEW), resource.topicReceipt(NEW))) {
            try (response) {
                assertEquals(200, response.getStatus(), "served under the current id");
            }
        }
        AppChainResource.ChainScopedResource unknown = resource(null, Optional.empty());
        for (Response response : List.of(unknown.evidence(OLD), unknown.topicReceipt(OLD))) {
            try (response) {
                assertEquals(404, response.getStatus());
            }
        }
    }

    @Test
    void proofRoutesOfADroppedStaleIdStay404WithItsStatus() {
        AppChainResource.ChainScopedResource resource = resource(null, Optional.of(
                new PendingMessageStatus(OLD, PendingMessageStatus.State.DROPPED_STALE, OLD)));
        try (Response response = resource.messageProof(OLD)) {
            assertEquals(404, response.getStatus());
            assertEquals("DROPPED_STALE", ((Map<?, ?>) response.getEntity()).get("status"));
        }
    }

    @Test
    void proofOfAnUnknownIdIsAPlain404() {
        try (Response response = resource(null, Optional.empty()).messageProof(OLD)) {
            assertEquals(404, response.getStatus());
            assertFalse(((Map<?, ?>) response.getEntity()).containsKey("status"));
        }
    }

    /** Codex 7: a proof finalized between the first read and the status lookup is served, not a bare 404. */
    @Test
    void proofPackageFinalizedDuringTheLookupIsServed() {
        MessageProofPackageV1 proofPackage = mock(MessageProofPackageV1.class);
        int[] reads = {0};
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "messageProofPackage" -> reads[0]++ == 0 ? Optional.empty() : Optional.of(proofPackage);
                    case "pendingMessageStatus" -> Optional.empty();
                    default -> throw new AssertionError("Unexpected gateway operation: " + method.getName());
                });
        try (Response response = new AppChainResource.ChainScopedResource(gateway).messageProofPackage(OLD)) {
            assertEquals(200, response.getStatus());
            assertSame(proofPackage, response.getEntity());
            assertEquals(2, reads[0]);
        }
    }

    /** A gateway whose only finalized message is {@code finalized} at height 7. */
    @SuppressWarnings("unchecked")
    private static AppChainResource.ChainScopedResource resource(AppMessage finalized,
                                                                 Optional<PendingMessageStatus> pending) {
        AppChainGateway gateway = (AppChainGateway) Proxy.newProxyInstance(AppChainGateway.class.getClassLoader(),
                new Class<?>[]{AppChainGateway.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "messageHeight" -> finalized != null
                            && HexUtil.encodeHexString((byte[]) args[0]).equals(finalized.getMessageIdHex())
                            ? Optional.of(7L) : Optional.empty();
                    // The message route reads one message; a whole-block read would be an unexpected operation.
                    case "blockMessage" -> Optional.of(AppBlockCodec.lookupMessage(
                            AppBlockCodec.serialize(block(finalized)), (byte[]) args[1]));
                    case "pendingMessageStatus" -> pending;
                    case "messageInclusionProof", "messageProofPackage" -> Optional.empty();
                    case "evidence" -> finalized != null
                            && HexUtil.encodeHexString((byte[]) args[0]).equals(finalized.getMessageIdHex())
                            ? Optional.of(evidence(finalized)) : Optional.empty();
                    case "readTopics" -> ((Function<TopicState, ?>) args[0]).apply(topics(finalized));
                    case "chainId" -> "status-chain";
                    case "historyRetainedFrom", "bodiesRetainedFrom" -> 1L;
                    default -> throw new AssertionError("Unexpected gateway operation: " + method.getName());
                });
        return new AppChainResource.ChainScopedResource(gateway);
    }

    /** Topic state holding a command receipt for {@code finalized} only. */
    private static TopicState topics(AppMessage finalized) {
        TopicState state = mock(TopicState.class);
        when(state.receipt(anyString())).thenReturn(Optional.empty());
        if (finalized != null) {
            when(state.receipt(finalized.getMessageIdHex())).thenReturn(Optional.of(new TopicWire.Receipt("OK", 0)));
        }
        return state;
    }

    private static EvidenceBundle evidence(AppMessage message) {
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "status-chain", 7, AppBlock.GENESIS_PREV_HASH, 0,
                new byte[0], 1234, new byte[32], new byte[32], List.of(message), new byte[32], FinalityCert.empty());
        return new EvidenceBundle("status-chain", message.getMessageIdHex(), List.of(block), List.of("cc".repeat(32)),
                1, null);
    }

    private static AppBlock block(AppMessage message) {
        return new AppBlock(AppBlock.BLOCK_VERSION, "status-chain", 7, new byte[32], 0, new byte[0], 1234,
                new byte[32], new byte[32], List.of(message), new byte[32], null);
    }

    private static AppMessage message(String id) {
        return AppMessage.builder().messageId(HexUtil.decodeHexString(id)).chainId("status-chain").topic("t")
                .sender(new byte[32]).senderSeq(9).expiresAt(100).body(new byte[] {1}).authScheme(0)
                .authProof(new byte[64]).build();
    }
}
