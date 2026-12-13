package org.yanoproject.x.framework.api.appchain;

import org.yanoproject.x.framework.api.appchain.authmap.AuthenticatedMapValidatorResolver;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.util.Map;
import java.util.Optional;

/**
 * Context handed to an {@link AppStateMachineProvider} when a chain creates its
 * state machine, so plugins can read their configuration (ADR app-layer/006).
 * The settings map carries the chain's dynamic plugin config — every
 * {@code yano.app-chain.<prefix>.*} key with the {@code yano.app-chain.} stem
 * stripped (e.g. {@code machines.<machine-id>.<key>}). A machine reads
 * its own namespaced sub-map (e.g. keys under {@code machines.<machine-id>.}).
 */
public interface AppStateMachineContext {

    /** The chain this machine instance belongs to. */
    String chainId();

    /** Dynamic plugin settings (suffix-keyed, e.g. {@code machines.<machine-id>.<key>}). */
    Map<String, String> settings();

    /** Catalog bridge for declared component construction; never call during deterministic execution. */
    default Optional<AppStateMachineResolver> stateMachineResolver() {
        return Optional.empty();
    }

    /**
     * Normalized and authenticated framework consensus profile (ADR-016).
     *
     * <p>The default preserves source/binary compatibility for contexts built
     * outside the Yano runtime. The normal runtime always supplies a value;
     * first-party machines that depend on framework limits fail construction
     * when it is absent.</p>
     */
    default Optional<AppChainConsensusProfile> consensusProfile() {
        return Optional.empty();
    }

    /** Immutable generic-observation definitions and protocol limits. */
    default Optional<ObservationProfileV1> observationProfile() {
        return Optional.empty();
    }

    /**
     * Immutable height-versioned membership view for machines whose own
     * governance must bind one finalized membership epoch.
     */
    default Optional<AppChainMembershipView> membershipView() {
        return Optional.empty();
    }

    /**
     * This node's anchoring cadence ({@link AppChainConfig#anchorMaxIntervalMs()}), empty when it does not anchor or
     * the context is built outside the runtime. It is node configuration, so a machine may only validate against it.
     */
    default java.util.OptionalLong anchorMaxIntervalMs() {
        return java.util.OptionalLong.empty();
    }

    /**
     * ADR-059 §7 framework addition 12: this node's state-publication settings for the chain,
     * empty when the context is built outside the runtime. Node configuration, like
     * {@link #anchorMaxIntervalMs()}: a machine may only validate against it, and a refusal must print the exact
     * setting to change ({@link AnchorPublicationSettings#property}). Read it from the machine's {@code init} on, not
     * in the provider's {@code create}: whether this node co-signs is known only once the runtime has wired its L1
     * access, so each call reports the current value.
     */
    default Optional<AnchorPublicationSettings>
    anchorPublication() {
        return Optional.empty();
    }

    /**
     * ADR-066 D8: the component id when this machine is constructed as a component of a composite, which namespaces
     * its state; empty when it is the chain's own state machine.
     */
    default Optional<String> componentId() {
        return Optional.empty();
    }

    /**
     * ADR-066 D8: the topics a composite routes to this component's own {@code apply} (its committed owned topics),
     * sorted; empty when it is the chain's own state machine or owns none.
     */
    default java.util.List<String> componentOwnedTopics() {
        return java.util.List.of();
    }

    /** Immutable authenticated-state profile and chain-generation identity. */
    default Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
        return Optional.empty();
    }

    /**
     * Narrow host bridge for genesis-pinned authenticated-map validator
     * plugins. The normal runtime supplies it; older embedding contexts retain
     * source compatibility and simply cannot activate plugin validators.
     */
    default Optional<AuthenticatedMapValidatorResolver> authenticatedMapValidatorResolver() {
        return Optional.empty();
    }
}
