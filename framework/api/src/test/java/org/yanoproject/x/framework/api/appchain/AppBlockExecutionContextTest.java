package org.yanoproject.x.framework.api.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.topics.TopicMessageView;
import org.yanoproject.x.framework.api.appchain.topics.TopicPayloadMessage;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.EffectiveOutcome;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.OutcomeKind;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.ResolvedPolicy;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire.Writers;
import org.yanoproject.x.framework.api.appchain.topics.TopicWriteRules;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppBlockExecutionContextTest {

    @Test
    void decodesL1ObservationsOnceAtTheirGlobalPositions() {
        AppMessage ordinary = message(1, "orders", new byte[]{1});
        L1Observation first = observation("epoch", 10, 2);
        L1Observation second = observation("stake", 11, 3);
        AppMessage firstEnvelope = message(2, first.topic(), first.encode());
        AppMessage secondEnvelope = message(3, second.topic(), second.encode());

        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(
                block(ordinary, firstEnvelope, secondEnvelope));

        assertThat(context.messages()).hasSize(3);
        assertThat(context.l1Observations())
                .extracting(SequencedL1Observation::originalMessageIndex)
                .containsExactly(1, 2);
        assertThat(context.l1ObservationAt(1)).get()
                .extracting(SequencedL1Observation::messageId)
                .isEqualTo(firstEnvelope.getMessageId());
        assertThat(context.l1ObservationAt(0)).isEmpty();
    }

    @Test
    void prefetchIsAnAdvisoryNoOpUntilTheRuntimeBindsIt() {
        AppBlock source = block(message(1, "orders", new byte[]{1}), message(2, "documents", new byte[]{2}));
        AppBlockExecutionContext plain = AppBlockExecutionContext.fromValidatedBlock(source);
        assertThat(plain.prefetchAvailable()).isFalse();
        plain.prefetch(List.of(new byte[]{1}));
        assertThatThrownBy(() -> plain.prefetch(null)).isInstanceOf(NullPointerException.class);

        List<List<byte[]>> seen = new java.util.ArrayList<>();
        AppBlockExecutionContext bound = plain.withPrefetch(keys -> seen.add(List.copyOf(keys)));
        assertThat(bound.prefetchAvailable()).isTrue();
        bound.prefetch(List.of());
        bound.prefetch(List.of(new byte[]{7}));
        assertThat(seen).hasSize(1);
        assertThat(seen.getFirst().getFirst()).isEqualTo(new byte[]{7});
        // Kept by the runtime's own derivations; dropped by a routed view, whose keys a composite namespaces.
        assertThat(bound.withOutcomes(new OutcomeBuffer(source.height()), "machine").prefetchAvailable()).isTrue();
        assertThat(bound.withOutcomes(new OutcomeBuffer(source.height()), "machine").withOutcomeSource("component")
                .prefetchAvailable()).isTrue();
        assertThat(bound.withPayloadViews(Map.of()).prefetchAvailable()).isTrue();
        assertThat(bound.routeToMessageIndexes(List.of(0)).prefetchAvailable()).isFalse();
        assertThatThrownBy(() -> plain.withPrefetch(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void theParallelExecutorIsBoundOnlyByTheRuntimeAndNeverReachesAComposite() {
        AppBlock source = block(message(1, "orders", new byte[]{1}), message(2, "documents", new byte[]{2}));
        AppBlockExecutionContext plain = AppBlockExecutionContext.fromValidatedBlock(source);
        assertThat(plain.parallelExecutor()).isEmpty();
        ParallelExecutor executor = new ParallelExecutor() {
            @Override
            public <R> void run(AppStateWriter writer, List<? extends ParallelTask<R>> tasks,
                                CommitHook<R> onCommit) {
            }

            @Override
            public long attempt() {
                return 1;
            }

            @Override
            public void onAttemptKept(Runnable action) {
            }
        };
        AppBlockExecutionContext bound = plain.withParallelExecutor(executor);
        assertThat(bound.parallelExecutor()).containsSame(executor);
        // Kept by the runtime's own derivations (D2) ...
        AppBlockExecutionContext withOutcomes = bound.withOutcomes(new OutcomeBuffer(source.height()), "machine");
        assertThat(withOutcomes.parallelExecutor()).containsSame(executor);
        assertThat(bound.withPayloadViews(Map.of()).parallelExecutor()).containsSame(executor);
        assertThat(bound.withPrefetch(keys -> { }).parallelExecutor()).containsSame(executor);
        // ... and dropped by every view a composite hands a component (D15).
        assertThat(bound.routeToMessageIndexes(List.of(0)).parallelExecutor()).isEmpty();
        assertThat(withOutcomes.withOutcomeSource("component").parallelExecutor()).isEmpty();
        assertThat(bound.withAfterCommitSubscription(new AfterCommitEvents.Subscription(Set.of("event"), 1))
                .parallelExecutor()).isEmpty();
        assertThatThrownBy(() -> plain.withParallelExecutor(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void aMachineIsSerialUnlessItOptsIn() {
        AppStateMachine machine = new AppStateMachine() {
            @Override
            public String id() {
                return "serial";
            }

            @Override
            public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                              org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter effects) {
            }
        };
        assertThat(machine.parallelExecution()).isSameAs(ParallelExecutionSupport.SERIAL);
        assertThat(machine.parallelExecution().parallel()).isFalse();
    }

    @Test
    void routedViewRetainsOriginalBlockIdentityAndIndexes() {
        L1Observation observation = observation("epoch", 10, 2);
        AppBlock source = block(
                message(1, "orders", new byte[]{1}),
                message(2, observation.topic(), observation.encode()),
                message(3, "documents", new byte[]{3}));
        AppBlockExecutionContext routed = AppBlockExecutionContext
                .fromValidatedBlock(source)
                .routeToMessageIndexes(List.of(1, 2));

        assertThat(routed.block().height()).isEqualTo(source.height());
        assertThat(routed.block().messagesRoot()).isEqualTo(source.messagesRoot());
        assertThat(routed.messages()).extracting(AppMessage::getTopic)
                .containsExactly(observation.topic(), "documents");
        assertThat(routed.originalMessageIndex(0)).isEqualTo(1);
        assertThat(routed.originalMessageIndex(1)).isEqualTo(2);
        assertThat(routed.l1Observations()).singleElement()
                .extracting(SequencedL1Observation::originalMessageIndex)
                .isEqualTo(1);
    }

    @Test
    void snapshotsAreDefensiveAndRoutesCannotEscapeTheirParent() {
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(
                block(message(1, "orders", new byte[]{7})));
        AppBlock returned = context.block();
        returned.prevHash()[0] = 9;
        returned.messages().getFirst().getBody()[0] = 9;

        assertThat(context.block().prevHash()[0]).isZero();
        assertThat(context.messages().getFirst().getBody()).containsExactly(7);
        AppBlockExecutionContext routed = context.routeToMessageIndexes(List.of(0));
        assertThatThrownBy(() -> routed.routeToMessageIndexes(List.of(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside");
        assertThatThrownBy(() -> context.routeToMessageIndexes(List.of(0, 0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ordered, unique");
    }

    @Test
    void payloadViewsReplaceBodiesUnderTheOriginalIdentityAndSurviveRouting() {
        AppMessage framed = message(1, "acme/orders", new byte[]{1, 2, 3});
        AppMessage other = message(2, "documents", new byte[]{4});
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block(framed, other));
        EffectiveOutcome open = new EffectiveOutcome(OutcomeKind.POLICY,
                new ResolvedPolicy(Writers.OPEN, List.of(), 3_600_000, "", 4_096, false), 1L, List.of());
        AppMessage view = TopicPayloadMessage.of(framed,
                new TopicWriteRules.Result(null, null, open, new byte[]{9}, null, null, 0));

        AppBlockExecutionContext viewed = context.withPayloadViews(Map.of(0, view));
        AppMessage delivered = viewed.messages().getFirst();
        assertThat(delivered.getBody()).containsExactly(9);
        assertThat(delivered.getMessageId()).isEqualTo(framed.getMessageId());
        assertThat(TopicMessageView.of(delivered)).as("the snapshot keeps the view").isPresent();
        assertThat(viewed.messages().get(1).getBody()).containsExactly(4);
        assertThat(viewed.block().messages().getFirst().getBody()).containsExactly(1, 2, 3);
        assertThat(viewed.routeToMessageIndexes(List.of(0)).messages().getFirst().getBody()).containsExactly(9);

        assertThatThrownBy(() -> context.withPayloadViews(Map.of(1, view)))
                .as("another message's identity").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> context.withPayloadViews(Map.of(2, view)))
                .as("outside the block").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> context.withPayloadViews(Map.of(0, framed)))
                .as("not a payload view").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void malformedOrTopicMismatchedL1EnvelopeFailsClosed() {
        assertThatThrownBy(() -> AppBlockExecutionContext.fromValidatedBlock(block(
                message(1, "~l1/epoch", new byte[]{1, 2, 3}))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("index 0");

        L1Observation observation = observation("stake", 10, 2);
        assertThatThrownBy(() -> AppBlockExecutionContext.fromValidatedBlock(block(
                message(1, "~l1/epoch", observation.encode()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("index 0");
    }

    @Test
    void outcomesAreRefusedOutsideTheRuntimeAndStampedWithTheRoutedSource() {
        AppBlock block = block(message(1, "a", new byte[]{1}), message(2, "b", new byte[]{2}));
        AppBlockExecutionContext plain = AppBlockExecutionContext.fromValidatedBlock(block);
        assertThatThrownBy(() -> plain.outcomes().emit(new byte[]{1}, new byte[0]))
                .isInstanceOf(IllegalStateException.class);

        OutcomeBuffer buffer =
                new OutcomeBuffer(block.height());
        AppBlockExecutionContext outer = plain.withOutcomes(buffer, "composite");
        outer.outcomes().emit(new byte[]{1}, new byte[]{1});
        AppBlockExecutionContext component = outer.routeToMessageIndexes(List.of(1)).withOutcomeSource("payments");
        component.outcomes().emit(new byte[]{2}, new byte[]{2});
        outer.withPayloadViews(Map.of()).outcomes().emit(new byte[]{3}, new byte[]{3});

        assertThat(buffer.records()).extracting(r -> r.source() + "/" + r.ordinal())
                .containsExactly("composite/0", "payments/1", "composite/2");
        // a component's view cannot be re-scoped, nor given another buffer
        assertThatThrownBy(() -> component.withOutcomeSource("other")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> component.routeToMessageIndexes(List.of()).withOutcomeSource("other"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> component.withOutcomes(new org.yanoproject.x.framework.api.appchain.outcomes
                .OutcomeBuffer(block.height()), "other")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> plain.withOutcomes(
                new OutcomeBuffer(block.height() + 1), "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static L1Observation observation(String id, long slot, int value) {
        return L1Observation.transaction(id, filled(value), slot, filled(value + 1),
                new byte[]{(byte) value});
    }

    private static AppMessage message(int id, String topic, byte[] body) {
        return AppMessage.builder()
                .version(1)
                .messageId(filled(id))
                .chainId("chain")
                .topic(topic)
                .sender(filled(9))
                .senderSeq(id)
                .expiresAt(Long.MAX_VALUE)
                .body(body)
                .authScheme(0)
                .authProof(new byte[64])
                .build();
    }

    private static AppBlock block(AppMessage... messages) {
        return new AppBlock(
                AppBlock.BLOCK_VERSION,
                "chain",
                7,
                new byte[32],
                20,
                filled(8),
                100,
                filled(6),
                filled(7),
                List.of(messages),
                filled(9),
                FinalityCert.empty());
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
