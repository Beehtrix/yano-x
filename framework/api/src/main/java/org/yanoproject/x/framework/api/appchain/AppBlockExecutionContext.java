package org.yanoproject.x.framework.api.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.topics.TopicPayloadMessage;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Immutable, block-scoped input to one deterministic state-machine transition.
 *
 * <p>The context contains only facts encoded in the app block. L1 observations
 * are decoded once after runtime admission and retain their original global
 * message indexes. It never exposes a live L1 node or ledger-state handle.</p>
 */
public final class AppBlockExecutionContext {
    private final AppBlock block;
    private final List<Integer> visibleMessageIndexes;
    private final List<SequencedL1Observation> l1Observations;
    private final Map<Integer, SequencedL1Observation> l1ObservationsByIndex;
    /** Payload views (ADR app-layer/039 D7a) by original block index; {@link #block()} keeps the frames. */
    private final Map<Integer, AppMessage> payloadViews;
    /** ADR-066 D8: the active profile's after-commit subscriptions for a composite component, or null. */
    private final AfterCommitEvents.Subscription afterCommit;
    /** ADR-059 addition 15: the block's outcome buffer, attached by the runtime; null outside it. */
    private final OutcomeBuffer outcomeBuffer;
    /** The source the {@link #outcomes()} emitter stamps on records; null until the runtime attaches a buffer. */
    private final String outcomeSource;
    /** True once a composite re-scoped the source: a view can be re-scoped only once, from the runtime's. */
    private final boolean outcomeScoped;
    /** ADR-067 D6: the block candidate's read-ahead, bound by the runtime when it reads ahead; null otherwise. */
    private final Consumer<Collection<byte[]>> prefetcher;
    /** ADR-067 D2: the block's parallel executor, bound by the runtime only for a machine that opts in; else null. */
    private final ParallelExecutor parallelExecutor;
    /** ADR-067 D13 P1: the runtime applies the block only to check its root; the result is never kept. */
    private final boolean verificationReplay;

    private AppBlockExecutionContext(
            AppBlock block,
            List<Integer> visibleMessageIndexes,
            List<SequencedL1Observation> l1Observations,
            Map<Integer, AppMessage> payloadViews,
            AfterCommitEvents.Subscription afterCommit,
            OutcomeBuffer outcomeBuffer,
            String outcomeSource,
            boolean outcomeScoped,
            Consumer<Collection<byte[]>> prefetcher,
            ParallelExecutor parallelExecutor,
            boolean verificationReplay
    ) {
        // Only the full-view factory introduces a block. Routed views share
        // that already-snapshotted value and therefore cannot observe caller
        // mutation or multiply materialize large message bodies.
        this.block = Objects.requireNonNull(block, "block");
        this.visibleMessageIndexes = List.copyOf(Objects.requireNonNull(
                visibleMessageIndexes, "visibleMessageIndexes"));
        int previous = -1;
        for (int index : this.visibleMessageIndexes) {
            if (index <= previous || index >= this.block.messages().size()) {
                throw new IllegalArgumentException(
                        "Visible message indexes must be ordered, unique, and inside the block");
            }
            previous = index;
        }
        this.l1Observations = List.copyOf(Objects.requireNonNull(
                l1Observations, "l1Observations"));
        Map<Integer, SequencedL1Observation> indexed = new LinkedHashMap<>();
        for (SequencedL1Observation observation : this.l1Observations) {
            if (observation.originalMessageIndex() >= block.messages().size()
                    || Collections.binarySearch(this.visibleMessageIndexes,
                    observation.originalMessageIndex()) < 0) {
                throw new IllegalArgumentException("L1 observation message index is outside block");
            }
            if (indexed.put(observation.originalMessageIndex(), observation) != null) {
                throw new IllegalArgumentException("Duplicate L1 observation message index");
            }
        }
        this.l1ObservationsByIndex = Map.copyOf(indexed);
        this.payloadViews = Map.copyOf(payloadViews);
        this.afterCommit = afterCommit;
        this.outcomeBuffer = outcomeBuffer;
        this.outcomeSource = outcomeSource;
        this.outcomeScoped = outcomeScoped;
        this.prefetcher = prefetcher;
        this.parallelExecutor = parallelExecutor;
        this.verificationReplay = verificationReplay;
    }

    /**
     * Build the deterministic execution view after runtime proposal/catch-up
     * verification. Every reserved L1 envelope must be canonical and match its
     * observer topic; malformed inputs fail closed.
     */
    public static AppBlockExecutionContext fromValidatedBlock(AppBlock block) {
        AppBlock safeBlock = snapshot(Objects.requireNonNull(block, "block"));
        List<SequencedL1Observation> observations = new ArrayList<>();
        List<Integer> indexes = new ArrayList<>(safeBlock.messages().size());
        for (int index = 0; index < safeBlock.messages().size(); index++) {
            indexes.add(index);
            AppMessage message = safeBlock.messages().get(index);
            String topic = message.getTopic();
            if (topic == null || !topic.startsWith(L1Observation.TOPIC_PREFIX)) {
                continue;
            }
            L1Observation observation = L1Observation.decode(message.getBody());
            if (observation == null || !topic.equals(observation.topic())) {
                throw new IllegalArgumentException(
                        "Invalid L1 observation at app-block message index " + index);
            }
            observations.add(new SequencedL1Observation(
                    index, message.getMessageId(), observation));
        }
        return new AppBlockExecutionContext(safeBlock, indexes, observations, Map.of(), null, null, null, false, null,
                null, false);
    }

    /**
     * The same execution view with the payload views the topic registry verified (ADR app-layer/039 D7a):
     * {@link #messages()} hands each such message out with its verified payload as the body, under its
     * original identity, while {@link #block()} keeps the finalized framed bytes.
     */
    public AppBlockExecutionContext withPayloadViews(Map<Integer, AppMessage> views) {
        Map<Integer, AppMessage> copy = new LinkedHashMap<>();
        Objects.requireNonNull(views, "views").forEach((index, view) -> {
            AppMessage original = index >= 0 && index < block.messages().size() ? block.messages().get(index) : null;
            if (original == null || !(view instanceof TopicPayloadMessage)
                    || !Arrays.equals(original.getMessageId(), view.getMessageId())) {
                throw new IllegalArgumentException("Payload view does not match the block message at " + index);
            }
            copy.put(index, view);
        });
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, copy, afterCommit,
                outcomeBuffer, outcomeSource, outcomeScoped, prefetcher, parallelExecutor, verificationReplay);
    }

    public AppBlock block() {
        return snapshot(block);
    }

    /** Messages visible to this execution route, in their global block order. */
    public List<AppMessage> messages() {
        return visibleMessageIndexes.stream()
                .map(index -> machineMessage(payloadViews.getOrDefault(index, block.messages().get(index))))
                .toList();
    }

    /** Original global block index for one position in {@link #messages()}. */
    public int originalMessageIndex(int visibleMessageIndex) {
        return visibleMessageIndexes.get(visibleMessageIndex);
    }

    /**
     * Create a restricted route over this same globally authenticated block.
     * Indexes are global, ordered, unique, and must already be visible here.
     * A routed view starts without {@linkplain #prefetch prefetch}: a composite component's keys are namespaced, so
     * the candidate's keys are not the ones it would name. Nor does it carry a parallel executor (ADR-067 D15).
     */
    public AppBlockExecutionContext routeToMessageIndexes(List<Integer> originalIndexes) {
        List<Integer> indexes = List.copyOf(Objects.requireNonNull(
                originalIndexes, "originalIndexes"));
        int previous = -1;
        for (int index : indexes) {
            if (index <= previous) {
                throw new IllegalArgumentException(
                        "Routed message indexes must be ordered, unique, and inside the current view");
            }
            previous = index;
        }
        if (!new LinkedHashSet<>(visibleMessageIndexes).containsAll(indexes)) {
            throw new IllegalArgumentException("Routed messages are outside the current execution view");
        }
        List<SequencedL1Observation> observations = l1Observations.stream()
                .filter(observation -> Collections.binarySearch(
                        indexes, observation.originalMessageIndex()) >= 0)
                .toList();
        return new AppBlockExecutionContext(block, indexes, observations, payloadViews, null,
                outcomeBuffer, outcomeSource, outcomeScoped, null, null, verificationReplay);
    }

    /**
     * ADR-066 D8, framework item 7: the same view carrying the active profile's after-commit subscriptions for one
     * composite component. Only a composite sets it, per block and per component, and only when some binding of the
     * active profile subscribes to one of the component's after-commit events; a standalone machine never sees one.
     * A routed view ({@link #routeToMessageIndexes}) starts without subscriptions. The view carries no parallel
     * executor: a composite component stays serial (ADR-067 D15).
     */
    public AppBlockExecutionContext withAfterCommitSubscription(AfterCommitEvents.Subscription subscription) {
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews,
                Objects.requireNonNull(subscription, "subscription"), outcomeBuffer, outcomeSource, outcomeScoped,
                prefetcher, null, verificationReplay);
    }

    /**
     * ADR-059 §7 framework addition 15: the emitter of this block's outcome records, stamped with this view's
     * source (the machine id, or the component id inside a composite). Present for every machine the runtime
     * drives; a context built outside the runtime refuses every record. Emitting is opt-in: a machine that never
     * emits gets no {@code ~ox/} leaf and no side-store row. See {@link AppOutcomeEmitter} for the rules.
     */
    public AppOutcomeEmitter outcomes() {
        if (outcomeBuffer == null) {
            return AppOutcomeEmitter.unavailable(
                    "Outcome records are available only in blocks applied by the app-chain runtime");
        }
        return outcomeBuffer.emitter(outcomeSource);
    }

    /**
     * Runtime only: the same view with the block's outcome buffer attached, its records stamped with
     * {@code source}. The buffer must belong to this block, and a view gets a buffer only once.
     *
     * @throws IllegalStateException when this view already has a buffer
     */
    public AppBlockExecutionContext withOutcomes(OutcomeBuffer buffer, String source) {
        Objects.requireNonNull(buffer, "buffer");
        if (outcomeBuffer != null) {
            throw new IllegalStateException("the block's outcome buffer is already attached");
        }
        if (buffer.height() != block.height()) {
            throw new IllegalArgumentException("outcome buffer height differs from the block height");
        }
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews,
                afterCommit, buffer, OutcomeRecordV1.requireSource(source), false, prefetcher, parallelExecutor,
                verificationReplay);
    }

    /**
     * Composite dispatcher only: the same view whose {@link #outcomes()} stamps {@code source} (the component id) on
     * its records, into the same block buffer. A view can be re-scoped once, from the source the runtime attached;
     * the composite hands components the re-scoped view, so a component can never re-scope its own records. Outside
     * the runtime the view stays without outcomes. The view carries no parallel executor (ADR-067 D15).
     *
     * @throws IllegalStateException when this view was already re-scoped
     */
    public AppBlockExecutionContext withOutcomeSource(String source) {
        if (outcomeScoped) {
            throw new IllegalStateException("outcome source already scoped to " + outcomeSource);
        }
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews,
                afterCommit, outcomeBuffer, OutcomeRecordV1.requireSource(source), true, prefetcher, null,
                verificationReplay);
    }

    /** The after-commit subscriptions of this component and block; empty outside a subscribing composite. */
    public Optional<AfterCommitEvents.Subscription> afterCommitSubscription() {
        return Optional.ofNullable(afterCommit);
    }

    public List<SequencedL1Observation> l1Observations() {
        return l1Observations;
    }

    public Optional<SequencedL1Observation> l1ObservationAt(int originalMessageIndex) {
        return Optional.ofNullable(l1ObservationsByIndex.get(originalMessageIndex));
    }

    /**
     * ADR-067 D6: advises the state backend that this block is about to read {@code keys}, so it can read their base
     * values ahead, in parallel with the machine. Advisory only: it need not wait for the reads, never fails the
     * block, and never changes what a read returns, so a machine's outputs are the same whether it calls it or not.
     * Without a backend that reads ahead (a context built outside the runtime, a routed view, or a node at
     * {@code execution.parallel.threads = 0}) it does nothing. The keys are copied before it returns. Call it from
     * {@code apply} on the thread that applies the block, like every read and write of the block's state.
     */
    public void prefetch(Collection<byte[]> keys) {
        Objects.requireNonNull(keys, "keys");
        if (prefetcher != null && !keys.isEmpty()) {
            prefetcher.accept(keys);
        }
    }

    /**
     * Whether {@link #prefetch} reaches a backend that reads ahead. A machine may skip computing the keys when it
     * does not; the answer is node-local and must never change a machine's outputs.
     */
    public boolean prefetchAvailable() {
        return prefetcher != null;
    }

    /**
     * Runtime only: the same view with {@link #prefetch} bound to the block's candidate state
     * ({@code CandidateState.prefetch}).
     */
    public AppBlockExecutionContext withPrefetch(Consumer<Collection<byte[]>> prefetcher) {
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews, afterCommit,
                outcomeBuffer, outcomeSource, outcomeScoped, Objects.requireNonNull(prefetcher, "prefetcher"),
                parallelExecutor, verificationReplay);
    }

    /**
     * ADR-067 D2: the block's deterministic parallel executor. Present only when every condition holds: the machine
     * opted in ({@code AppStateMachine.parallelExecution()}), the node runs {@code execution.parallel.mode} {@code on}
     * or {@code shadow} and has not tripped to serial, the state backend serves concurrent reads, and the machine is
     * driven standalone. A routed view or a composite component's view never carries one (D15). The answer is
     * node-local and must never change a machine's outputs.
     */
    public Optional<ParallelExecutor> parallelExecutor() {
        return Optional.ofNullable(parallelExecutor);
    }

    /**
     * ADR-067 D13 P1: whether the runtime applies this block only to check its root (a proposer's serial recheck of a
     * round it proposed with the executor) and will keep nothing of it. A machine publishes no node-local diagnostics
     * for such an application. Node-local; it must never change a machine's outputs.
     */
    public boolean verificationReplay() {
        return verificationReplay;
    }

    /** Runtime only: the same view, marked as a verification-only replay ({@link #verificationReplay()}). */
    public AppBlockExecutionContext withVerificationReplay() {
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews, afterCommit,
                outcomeBuffer, outcomeSource, outcomeScoped, prefetcher, parallelExecutor, true);
    }

    /** Runtime only: the same view with {@link #parallelExecutor()} bound to the block's executor. */
    public AppBlockExecutionContext withParallelExecutor(ParallelExecutor executor) {
        return new AppBlockExecutionContext(block, visibleMessageIndexes, l1Observations, payloadViews, afterCommit,
                outcomeBuffer, outcomeSource, outcomeScoped, prefetcher, Objects.requireNonNull(executor, "executor"),
                verificationReplay);
    }

    private static AppBlock snapshot(AppBlock block) {
        List<AppMessage> messages = block.messages().stream()
                .map(AppBlockExecutionContext::machineMessage)
                .toList();
        return new AppBlock(
                block.version(),
                block.chainId(),
                block.height(),
                block.consensusContextDigest().clone(),
                block.view(),
                block.prevHash().clone(),
                block.l1Slot(),
                block.l1BlockHash().clone(),
                block.timestamp(),
                block.messagesRoot().clone(),
                block.stateRoot().clone(),
                messages,
                block.proposer().clone(),
                block.justification().clone(),
                // ADR-068 D2: execution never sees a certificate. Members can hold different certificates for one
                // block (signer subsets, the view they were signed in), so a value must not depend on one.
                FinalityCert.empty());
    }

    /**
     * The message as a state machine receives it: a defensive copy of its signed fields. Transport
     * authentication is verified before execution and is not part of a message's executable content, so the
     * copy carries the original {@code authScheme} and an empty {@code authProof}. The finalized block keeps
     * the proof; evidence and proof tooling read it from there.
     */
    public static AppMessage machineMessage(AppMessage message) {
        if (message instanceof TopicPayloadMessage payload) {
            return payload.copy();
        }
        return AppMessage.builder()
                .version(message.getVersion())
                .messageId(message.getMessageId().clone())
                .chainId(message.getChainId())
                .topic(message.getTopic())
                .sender(message.getSender().clone())
                .senderSeq(message.getSenderSeq())
                .expiresAt(message.getExpiresAt())
                .body(message.getBody().clone())
                .authScheme(message.getAuthScheme())
                .authProof(new byte[0])
                .build();
    }
}
