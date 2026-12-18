package org.yanoproject.x.framework.rest;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessagesProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR-071 T13 (D9): the history routes' typed answers outside a node's windows, and the replay route. */
class AppChainStorageTierResourceTest {
    private static final String ID = "ab".repeat(32);

    @Test
    void anOutcomeOlderThanThePrunedWindowIsGoneWithItsFirstRetainedHeight() {
        AppChainGateway gateway = gateway(7);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.outcomeProof(eq("payments"), any(), any(), any(), anyLong()))
                .thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.PRUNED));

        Response response = resource.outcomeProof("payments", "01", null, false, 3L, 0);

        assertThat(response.getStatus()).isEqualTo(410);
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertThat(body.get("code")).isEqualTo("PRUNED");
        assertThat(body.get("historyRetainedFrom")).isEqualTo(7L);
    }

    @Test
    void aMessageMissOnANodeThatDroppedIdsIsPrunedNotNotFound() {
        AppChainGateway pruned = gateway(7);
        Response gone = new AppChainResource.ChainScopedResource(pruned).messageById(ID);
        assertThat(gone.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) gone.getEntity()).get("code")).isEqualTo("PRUNED");
        assertThat(((Map<?, ?>) gone.getEntity()).get("historyRetainedFrom")).isEqualTo(7L);

        // A full or archive node keeps every id: a miss is a plain 404.
        AppChainGateway full = gateway(1);
        assertThat(new AppChainResource.ChainScopedResource(full).messageById(ID).getStatus()).isEqualTo(404);
    }

    /** ADR-076 D8: a node that advertises a history archive names it in STATE_PRUNED; one that does not, does not. */
    @Test
    void statePrunedNamesTheAdvertisedHistoryArchive() {
        AppChainGateway gateway = gateway(1);
        when(gateway.stateRetained(4)).thenReturn(false);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        assertThat(((Map<?, ?>) resource.stateProof("01", "4").getEntity()).containsKey("archiveUrl")).isFalse();

        when(gateway.stateHistoryPublicUrl()).thenReturn(Optional.of("https://history.example.org/chain"));
        Response pruned = resource.stateProof("01", "4");
        assertThat(pruned.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
        assertThat(((Map<?, ?>) pruned.getEntity()).get("archiveUrl")).isEqualTo("https://history.example.org/chain");
    }

    /** An effect proof at a height whose trie version was pruned is 410 STATE_PRUNED, not a 500 inconsistency. */
    @Test
    void anEffectProofAtAPrunedTrieVersionIsStatePruned() {
        AppChainGateway gateway = gateway(1);
        when(gateway.stateRetained(4)).thenReturn(false);
        when(gateway.stateRetained(9)).thenReturn(true);
        when(gateway.effectProof(anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("Historical state omits effect root"));
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response pruned = resource.effectProof(4, 0);
        assertThat(pruned.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
        assertThat(((Map<?, ?>) pruned.getEntity()).get("height")).isEqualTo(4L);

        // A retained version that fails its cross-checks stays an integrity fault.
        Response inconsistent = resource.effectProof(9, 0);
        assertThat(inconsistent.getStatus()).isEqualTo(500);
        assertThat(((Map<?, ?>) inconsistent.getEntity()).get("code")).isEqualTo("EFFECT_PROOF_INCONSISTENT");
    }

    @Test
    void stateAtAPrunedHeightIsStatePrunedAndAboveTheTipIsUnavailable() {
        AppChainGateway gateway = gateway(1);
        when(gateway.stateRetained(4)).thenReturn(false);
        when(gateway.stateRetained(9)).thenReturn(true);
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response pruned = resource.stateProof("01", "4");
        assertThat(pruned.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
        assertThat(((Map<?, ?>) pruned.getEntity()).get("height")).isEqualTo(4L);
        assertThat(resource.stateEntry("01", "4").getStatus()).isEqualTo(410);

        assertThat(resource.stateProof("01", "9").getStatus()).as("a retained version without the key")
                .isEqualTo(404);
        assertThat(resource.stateProof("01", "11").getStatus()).as("past the tip").isEqualTo(404);
    }

    /**
     * A full node keeps every id but strips old bodies: a finalized message below its body horizon is 410 PRUNED with
     * its height, not a 200 with an empty body; evidence and proof routes that cannot answer say the same.
     */
    @Test
    void aMessageWhoseBodyWasPrunedIsGoneWithItsHeight() {
        AppChainGateway gateway = gateway(1);
        when(gateway.bodiesRetainedFrom()).thenReturn(7L);
        when(gateway.messageHeight(any())).thenReturn(Optional.of(3L));
        when(gateway.evidence(any())).thenReturn(Optional.empty());
        when(gateway.messageInclusionProof(any())).thenReturn(Optional.empty());
        var resource = new AppChainResource.ChainScopedResource(gateway);

        for (Response response : new Response[]{resource.messageById(ID), resource.evidence(ID),
                resource.messageProof(ID)}) {
            assertThat(response.getStatus()).isEqualTo(410);
            Map<?, ?> body = (Map<?, ?>) response.getEntity();
            assertThat(body.get("code")).isEqualTo("PRUNED");
            assertThat(body.get("height")).isEqualTo(3L);
            assertThat(body.get("bodiesRetainedFrom")).isEqualTo(7L);
        }
    }

    /** A pruned node's topic and sender pages from below its history horizon are 410 PRUNED, not an empty page. */
    @Test
    void aTopicOrSenderPageBelowTheHistoryHorizonIsPruned() {
        AppChainGateway gateway = gateway(7);
        when(gateway.messagesByTopic(any(), anyLong(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        when(gateway.messagesBySender(any(), anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response topic = resource.messagesByTopic("t", 0, 100);
        assertThat(topic.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) topic.getEntity()).get("historyRetainedFrom")).isEqualTo(7L);
        assertThat(resource.messagesBySender(ID, 6, 100).getStatus()).isEqualTo(410);
        assertThat(resource.messagesByTopic("t", 7, 100).getStatus()).isEqualTo(200);
        assertThat(resource.messagesBySender(ID, 7, 100).getStatus()).isEqualTo(200);

        // A node that dropped no ids answers every page.
        AppChainGateway full = gateway(1);
        when(full.messagesByTopic(any(), anyLong(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        assertThat(new AppChainResource.ChainScopedResource(full).messagesByTopic("t", 0, 100).getStatus())
                .isEqualTo(200);
    }

    /**
     * D9: a history read that a prune overtakes reads the horizon again and answers 410 PRUNED, not an empty body, an
     * inconsistent index or an incomplete page. Each case's first horizon read is 1 and every later one is 7.
     */
    @Test
    void aHistoryReadOvertakenByAPruneIsPruned() {
        for (String route : List.of("message", "topic", "sender")) {
            assertOvertakenReadIsPruned(route);
        }
    }

    private static void assertOvertakenReadIsPruned(String route) {
        AppChainGateway gateway = gateway(1);
        when(gateway.historyRetainedFrom()).thenReturn(1L, 7L);
        when(gateway.bodiesRetainedFrom()).thenReturn(1L, 7L);
        when(gateway.messageHeight(any())).thenReturn(Optional.of(3L));
        when(gateway.blockMessage(eq(3L), any())).thenReturn(Optional.of(
                AppBlockCodec.lookupMessage(AppBlockCodec.serialize(block(3)), new byte[32])));
        when(gateway.messagesByTopic(any(), anyLong(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        when(gateway.messagesBySender(any(), anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response response = switch (route) {
            case "message" -> resource.messageById(ID);
            case "topic" -> resource.messagesByTopic("t", 0, 100);
            default -> resource.messagesBySender(ID, 0, 100);
        };

        assertThat(response.getStatus()).as(route).isEqualTo(410);
        assertThat(((Map<?, ?>) response.getEntity()).get("code")).isEqualTo("PRUNED");
    }

    /**
     * ADR-076 D11: a node that stripped bodies into its state history archive names the archive on 410 PRUNED, and its
     * block route reports the stub fields of a stripped block's messages with {@code bodiesPruned}.
     */
    @Test
    void aBodyStrippedIntoTheArchiveNamesTheArchive() {
        AppChainGateway gateway = gateway(1);
        when(gateway.bodiesRetainedFrom()).thenReturn(7L);
        when(gateway.messageHeight(any())).thenReturn(Optional.of(3L));
        when(gateway.stateHistoryPublicUrl()).thenReturn(Optional.of("https://history.example.org/chain"));
        AppMessage stub = AppMessage.builder().version(AppMessage.ENVELOPE_VERSION).messageId(new byte[32])
                .chainId("chain").topic("orders").sender(new byte[32]).senderSeq(4).expiresAt(99)
                .body(new byte[0]).authScheme(0).authProof(new byte[0]).build();
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, "chain", 3, new byte[32], 0, new byte[0], 1L,
                new byte[32], new byte[32], List.of(stub), new byte[32],
                org.yanoproject.x.framework.api.appchain.FinalityCert.empty());
        when(gateway.block(3L)).thenReturn(Optional.of(block));
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Map<?, ?> gone = (Map<?, ?>) resource.messageById(ID).getEntity();
        assertThat(gone.get("code")).isEqualTo("PRUNED");
        assertThat(gone.get("archiveUrl")).isEqualTo("https://history.example.org/chain");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> resource.stream(3, null,
                        mock(jakarta.ws.rs.sse.Sse.class), mock(jakarta.ws.rs.sse.SseEventSink.class)))
                .isInstanceOfSatisfying(jakarta.ws.rs.WebApplicationException.class, error -> assertThat(
                        ((Map<?, ?>) error.getResponse().getEntity()).get("archiveUrl"))
                        .isEqualTo("https://history.example.org/chain"));

        Map<?, ?> stripped = (Map<?, ?>) resource.block(3).getEntity();
        assertThat(stripped.get("bodiesPruned")).isEqualTo(true);
        assertThat(stripped.containsKey("messagesPruned")).as("stubs, not dropped messages").isFalse();
        assertThat(stripped.get("archiveUrl")).isEqualTo("https://history.example.org/chain");
        @SuppressWarnings("unchecked")
        Map<String, Object> message = (Map<String, Object>) ((List<?>) stripped.get("messages")).get(0);
        assertThat(message).containsEntry("chainId", "chain").containsEntry("expiresAt", 99L)
                .containsEntry("authScheme", 0).containsEntry("senderSeq", 4L).containsEntry("bodyHex", "");

        when(gateway.stateHistoryPublicUrl()).thenReturn(Optional.empty());
        assertThat(((Map<?, ?>) resource.messageById(ID).getEntity()).containsKey("archiveUrl")).isFalse();
    }

    /** D9: a stream replay from below the history horizon is 410 PRUNED, the same rule as the pages. */
    @Test
    void aStreamFromBelowTheHistoryHorizonIsPruned() {
        AppChainGateway gateway = gateway(7);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        var sse = mock(jakarta.ws.rs.sse.Sse.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> resource.stream(3, null, sse,
                        mock(jakarta.ws.rs.sse.SseEventSink.class)))
                .isInstanceOfSatisfying(jakarta.ws.rs.WebApplicationException.class, gone -> {
                    assertThat(gone.getResponse().getStatus()).isEqualTo(410);
                    Map<?, ?> body = (Map<?, ?>) gone.getResponse().getEntity();
                    assertThat(body.get("code")).isEqualTo("PRUNED");
                    assertThat(body.get("historyRetainedFrom")).isEqualTo(7L);
                    assertThat(body.get("bodiesRetainedFrom")).isEqualTo(7L);
                });
        org.assertj.core.api.Assertions.assertThatCode(() -> resource.stream(7, null, sse,
                mock(jakarta.ws.rs.sse.SseEventSink.class))).doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThatCode(() -> resource.stream(-1, null, sse,
                mock(jakarta.ws.rs.sse.SseEventSink.class))).as("live only").doesNotThrowAnyException();
    }

    /**
     * O3: after a queue overflow the live phase fills the gap from the ledger. A gap block pruned before the fill
     * read it ends the stream, as in the replay, instead of sending a stripped block and moving on.
     */
    @Test
    void aGapFillBlockPrunedBeforeTheFillEndsTheStream() throws Exception {
        AppChainGateway gateway = gateway(1);
        AtomicReference<AppChainGateway.FinalizedBlockListener> live =
                new AtomicReference<>();
        when(gateway.subscribeFinalized(any())).thenAnswer(invocation -> {
            live.set(invocation.getArgument(0));
            return (AutoCloseable) () -> { };
        });
        AppMessage message = AppMessage.builder().version(1).messageId(new byte[32]).chainId("chain").topic("t")
                .body(new byte[]{1}).sender(new byte[32]).senderSeq(1).authScheme(0).authProof(new byte[64]).build();
        when(gateway.block(11)).thenReturn(Optional.of(blockWith(11, List.of(message))));
        var sse = mock(jakarta.ws.rs.sse.Sse.class);
        var events = mock(jakarta.ws.rs.sse.OutboundSseEvent.Builder.class, org.mockito.Answers.RETURNS_SELF);
        when(sse.newEventBuilder()).thenReturn(events);
        var sink = mock(jakarta.ws.rs.sse.SseEventSink.class);

        new AppChainResource.ChainScopedResource(gateway).stream(-1, null, sse, sink);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (live.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        // Live from tip 10; blocks 11 and 12 overflowed the queue, and 11 was pruned before the fill.
        when(gateway.bodiesRetainedFrom()).thenReturn(12L);
        live.get().onFinalized(blockWith(13, List.of(message)), new byte[32]);

        org.mockito.Mockito.verify(sink, org.mockito.Mockito.timeout(5_000)).close();
        org.mockito.Mockito.verify(sink, org.mockito.Mockito.never()).send(any());
    }

    private static AppBlock blockWith(long height, List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, "chain", height, new byte[32], 0, new byte[0], 1234,
                new byte[32], new byte[32], messages, new byte[32], null);
    }

    /**
     * The stream's 410 survives RESTEasy dispatch with {@code Accept: text/event-stream}: a JSON body naming
     * {@code bodiesRetainedFrom}, the height a replay can start from.
     */
    @Test
    void theStreamsPrunedAnswerKeepsItsBodyThroughDispatch() throws Exception {
        AppChainGateway gateway = gateway(4);
        when(gateway.bodiesRetainedFrom()).thenReturn(7L);
        AppChainResource resource = new AppChainResource();
        resource.appChainGateways = new org.yanoproject.x.framework.api.appchain.AppChainGateways() {
            @Override
            public Optional<AppChainGateway> byId(String chainId) {
                return "chain".equals(chainId) ? Optional.of(gateway) : Optional.empty();
            }

            @Override
            public java.util.Collection<AppChainGateway> all() {
                return List.of(gateway);
            }
        };
        resource.pluginCatalog = mock(org.yanoproject.api.plugin.PluginCatalogView.class);
        var dispatcher = org.jboss.resteasy.mock.MockDispatcherFactory.createDispatcher();
        dispatcher.getRegistry().addSingletonResource(resource);
        var request = org.jboss.resteasy.mock.MockHttpRequest.get("/app-chain/chains/chain/stream?fromHeight=5")
                .accept("text/event-stream");
        var response = new org.jboss.resteasy.mock.MockHttpResponse();

        dispatcher.invoke(request, response);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(410);
        assertThat(String.valueOf(response.getOutputHeaders().getFirst("Content-Type")))
                .startsWith("application/json");
        Map<?, ?> body = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(response.getContentAsString(), Map.class);
        assertThat(body.get("code")).isEqualTo("PRUNED");
        assertThat(((Number) body.get("bodiesRetainedFrom")).longValue()).isEqualTo(7L);
        assertThat(((Number) body.get("historyRetainedFrom")).longValue()).isEqualTo(4L);
    }

    /** A pruned node's block kept without its message ids reports the count from its permanent per-block entry. */
    @Test
    void aBlockKeptWithoutItsMessagesCountsThemFromItsEntry() {
        AppChainGateway gateway = gateway(1);
        when(gateway.tipHeight()).thenReturn(3L);
        when(gateway.historyRetainedFrom()).thenReturn(3L);
        when(gateway.block(2)).thenReturn(Optional.of(block(2)));
        when(gateway.block(3)).thenReturn(Optional.of(block(3)));
        when(gateway.stateValue(any())).thenReturn(Optional.of(new FinalizedBlockMessageRootIndex.BlockRecord(
                new byte[32], 5, new byte[32], 0, 1_000, new byte[32]).canonicalBytes()));

        Response response = new AppChainResource.ChainScopedResource(gateway).blocks(2, 2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) ((Map<?, ?>) response.getEntity())
                .get("blocks");
        assertThat(blocks).extracting(block -> block.get("messageCount")).containsExactly(5, 0);
        assertThat(blocks).extracting(block -> block.get("messagesPruned")).containsExactly(true, null);
        Map<?, ?> dropped = (Map<?, ?>) new AppChainResource.ChainScopedResource(gateway).block(2).getEntity();
        assertThat(dropped.get("messages")).asList().isEmpty();
        assertThat(dropped.get("messagesPruned")).isEqualTo(true);
        assertThat(((Map<?, ?>) new AppChainResource.ChainScopedResource(gateway).block(3).getEntity())
                .containsKey("messagesPruned")).isFalse();
    }

    /** A typed proof at a height whose trie version this node pruned is 410 STATE_PRUNED, not a bad request. */
    @Test
    void aTypedProofAtAPrunedHeightIsStatePruned() {
        AppChainGateway gateway = gateway(1);
        when(gateway.stateRetained(4)).thenReturn(false);
        when(gateway.proofSubjectProof(any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("typed historical proof is unavailable"));
        var resource = new AppChainResource.ChainScopedResource(gateway);

        when(gateway.stateClaimProofPackage(any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("typed historical proof is unavailable"));
        String subject = FinalizedBlockMessagesProofSubjectProvider.DESCRIPTOR.subjectId();
        when(gateway.proofSubjects()).thenReturn(List.of(FinalizedBlockMessagesProofSubjectProvider.DESCRIPTOR));
        var atFour = new AppChainResource.ChainScopedResource.TypedProofRequest(Map.of(), "height", 4L, null, false);

        for (Response pruned : new Response[]{resource.typedProof(subject, atFour),
                resource.typedProofPackage(subject, atFour)}) {
            assertThat(pruned.getStatus()).isEqualTo(410);
            assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
            assertThat(((Map<?, ?>) pruned.getEntity()).get("height")).isEqualTo(4L);
        }
        // A subject this chain does not declare is a bad request, not a pruned height.
        assertThat(resource.typedProof("undeclared", atFour).getStatus()).isEqualTo(400);
        assertThat(resource.typedProofPackage("undeclared", atFour).getStatus()).isEqualTo(400);

        when(gateway.stateRetained(9)).thenReturn(true);
        assertThat(resource.typedProof(subject, new AppChainResource.ChainScopedResource.TypedProofRequest(
                Map.of(), "height", 9L, null, false)).getStatus()).isEqualTo(400);

        // A topic-policy proof whose parent state was pruned: the same answer.
        when(gateway.topicPolicyProof(any(), anyLong())).thenReturn(Optional.empty());
        Response topic = resource.topicPolicyProof("t", "5");
        assertThat(topic.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) topic.getEntity()).get("height")).isEqualTo(4L);
        assertThat(resource.topicPolicyProof("t", "10").getStatus()).as("a retained parent").isEqualTo(404);
    }

    private static AppBlock block(long height) {
        return new AppBlock(AppBlock.BLOCK_VERSION, "chain", height, new byte[32], 0, new byte[0], 1234,
                new byte[32], new byte[32], List.of(), new byte[32], null);
    }

    @Test
    void theReplayRouteReportsWhatWasReplayedAndTypesItsFailures() {
        AppChainGateway gateway = gateway(1);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.replayFromArchive("/archive", 0))
                .thenReturn(new AppChainGateway.ArchiveReplay(5, 200, 196, 1_500));
        Response ok = resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/archive", null));
        assertThat(ok.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) ok.getEntity();
        assertThat(body).containsEntry("fromHeight", 5L).containsEntry("toHeight", 200L)
                .containsEntry("blocks", 196L).containsEntry("elapsedMillis", 1_500L);

        when(gateway.replayFromArchive("/pruned", 0))
                .thenThrow(new IllegalStateException("The archive ledger has no replayable block at height 5"));
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/pruned", 0L))
                .getStatus()).isEqualTo(409);
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest(" ", null)).getStatus())
                .isEqualTo(400);
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/archive", -1L))
                .getStatus()).isEqualTo(400);
    }

    /** ADR-076: the queue repair answers the dropped range, 409 when refused, 400 for a bad range or body. */
    @Test
    void dropUnreadableHistoryAnswersTheRangeOrWhyItWasRefused() {
        AppChainGateway gateway = gateway(1);
        when(gateway.dropUnreadableHistory(6, 6)).thenReturn(Map.of("from", 6L, "to", 6L, "reason",
                "dropped-unreadable"));
        when(gateway.dropUnreadableHistory(5, 6)).thenThrow(new IllegalStateException("height 5 reads"));
        when(gateway.dropUnreadableHistory(6, 20)).thenThrow(new IllegalArgumentException("not all queued"));
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response dropped = resource.dropUnreadableHistory(Map.of("from", 6, "to", 6));
        assertThat(dropped.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) dropped.getEntity();
        assertThat(body).containsEntry("chainId", "chain").containsEntry("from", 6L)
                .containsEntry("reason", "dropped-unreadable");
        assertThat(status(() -> resource.dropUnreadableHistory(Map.of("from", 5, "to", 6)))).isEqualTo(409);
        assertThat(status(() -> resource.dropUnreadableHistory(Map.of("from", 6, "to", 20)))).isEqualTo(400);
        assertThat(status(() -> resource.dropUnreadableHistory(Map.of("from", 6)))).isEqualTo(400);
    }

    private static int status(java.util.function.Supplier<Response> call) {
        try {
            return call.get().getStatus();
        } catch (jakarta.ws.rs.WebApplicationException refused) {
            return refused.getResponse().getStatus();
        }
    }

    private static AppChainGateway gateway(long historyRetainedFrom) {
        AppChainGateway gateway = mock(AppChainGateway.class);
        when(gateway.chainId()).thenReturn("chain");
        when(gateway.tipHeight()).thenReturn(10L);
        when(gateway.oldestProvableHeight()).thenReturn(8L);
        when(gateway.historyRetainedFrom()).thenReturn(historyRetainedFrom);
        when(gateway.bodiesRetainedFrom()).thenReturn(historyRetainedFrom);
        when(gateway.latestAnchorCommitment()).thenReturn(Optional.empty());
        when(gateway.stateCommitmentIdentity()).thenReturn(Optional.empty());
        when(gateway.messageHeight(any())).thenReturn(Optional.empty());
        when(gateway.pendingMessageStatus(any())).thenReturn(Optional.empty());
        when(gateway.stateProofEnvelopeAtHeight(anyLong(), any())).thenReturn(Optional.empty());
        when(gateway.outcomeProof(eq("unused"), any(), eq(OptionalLong.empty()), eq(OptionalInt.empty()),
                anyLong())).thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED));
        return gateway;
    }
}
