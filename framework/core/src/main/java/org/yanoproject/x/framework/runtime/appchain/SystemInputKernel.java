package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.observation.AppObservationEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.topics.TopicCommandRules;

import java.util.Objects;

/**
 * Single deterministic framework pipeline shared by production and
 * conformance. Phase 0 installs both profile markers and preserves effect
 * ordering; later phases add result incorporation and scheduling here.
 */
final class SystemInputKernel {
    record Result(FxKernel.Result effects, ObservationKernel.Result observations, OutcomeKernel.Result outcomes) {
        Result {
            Objects.requireNonNull(outcomes, "outcomes");
        }
    }

    private final ConsensusProfileGuard consensusProfileGuard;
    private final ObservationProfileGuard observationProfileGuard;
    private final FxKernel effects;
    private final OutcomeKernel outcomes = new OutcomeKernel();
    private final ObservationKernel observations;
    /** The topic registry (ADR app-layer/039); null on chains that cannot enable topics. */
    private final TopicRegistryKernel topics;

    SystemInputKernel(EffectsSettings effectsSettings,
                      ConsensusProfileGuard consensusProfileGuard,
                      ObservationProfileGuard observationProfileGuard) {
        this(effectsSettings, consensusProfileGuard, observationProfileGuard, null, null);
    }

    SystemInputKernel(EffectsSettings effectsSettings,
                      ConsensusProfileGuard consensusProfileGuard,
                      ObservationProfileGuard observationProfileGuard,
                      ObservationKernel observations) {
        this(effectsSettings, consensusProfileGuard, observationProfileGuard,
                Objects.requireNonNull(observations, "observations"), null);
    }

    /**
     * @param observations null when generic observations are disabled
     * @param topics       null on chains that cannot enable topics
     */
    SystemInputKernel(EffectsSettings effectsSettings,
                      ConsensusProfileGuard consensusProfileGuard,
                      ObservationProfileGuard observationProfileGuard,
                      ObservationKernel observations,
                      TopicRegistryKernel topics) {
        this.consensusProfileGuard = Objects.requireNonNull(
                consensusProfileGuard, "consensusProfileGuard");
        this.observationProfileGuard = Objects.requireNonNull(
                observationProfileGuard, "observationProfileGuard");
        this.effects = new FxKernel(Objects.requireNonNull(effectsSettings, "effectsSettings"));
        this.observations = observations;
        this.topics = topics;
    }

    Result apply(AppStateMachine machine, AppBlockExecutionContext context,
                 AppStateWriter state, FxKernel.FxReader reader, byte[] parentStateRoot) {
        return apply(machine, context, state, reader, null, parentStateRoot);
    }

    /**
     * Applies one block's system inputs and machine.
     *
     * @param parentStateRoot header H−1's state root, the root the candidate {@code state} starts from (the genesis
     *                        state root for H = 1); it goes into the block's entry (ADR-071 D3)
     */
    Result apply(AppStateMachine machine, AppBlockExecutionContext context,
                 AppStateWriter state, FxKernel.FxReader reader,
                 ObservationKernel.Reader observationReader, byte[] parentStateRoot) {
        Objects.requireNonNull(parentStateRoot, "parentStateRoot");
        AppBlock block = context.block();
        long height = block.height();
        block.messages().forEach(message -> {
            String topic = message.getTopic();
            if (topics == null && (TopicCommandRules.TOPIC.equals(topic)
                    || TopicCommandRules.GOVERNANCE_TOPIC.equals(topic))) {
                throw new IllegalArgumentException("topic registry is not available on this chain: " + topic);
            }
            if (ObservationTopics.isReserved(topic)) {
                if (!ObservationTopics.isAllowed(topic)) {
                    throw new IllegalArgumentException("unknown reserved observation topic: " + topic);
                }
                if (!observationProfileGuard.profile().enabled()) {
                    throw new IllegalArgumentException(
                            "observation system input is disabled for this chain");
                }
            }
        });
        consensusProfileGuard.apply(height, state);
        observationProfileGuard.apply(height, state);
        AppBlockExecutionContext topicContext = topics != null ? topics.beforeMachine(context, state) : context;
        // ADR-059 addition 15: its own step around the machine, on the effects-enabled and -disabled paths alike.
        OutcomeKernel.Block outcomeBlock = outcomes.begin(machine, topicContext);
        AppBlockExecutionContext machineContext = outcomeBlock.context();
        FxKernel.Result effectResult;
        ObservationKernel.Result observationResult;
        if (observations == null) {
            AppObservationEmitter rejecting = AppObservationEmitter.rejecting(
                    "Generic observations are disabled for this chain");
            effectResult = effects.apply(machine, machineContext, state, reader, rejecting);
            observationResult = ObservationKernel.Result.NONE;
        } else {
            ObservationKernel.BlockSession session = observations.begin(
                    machine, machineContext, state, Objects.requireNonNull(
                            observationReader, "observationReader"));
            effectResult = effects.apply(machine, machineContext, state, reader, session);
            observationResult = session.finish();
        }
        OutcomeKernel.Result outcomeResult = outcomeBlock.finish();
        // ADR-071 D1: the block's entry, after the outcome step, past the application writer guard.
        BlockEntryKernel.write(block, outcomeResult, parentStateRoot, state);
        Result result = new Result(effectResult, observationResult, outcomeResult);
        if (topics != null) {
            topics.afterMachine(height, block.timestamp(), state);
        }
        return result;
    }

    byte[] observationProfileDigest() {
        return observationProfileGuard.digest();
    }
}
