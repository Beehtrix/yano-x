package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import java.util.List;
import java.util.Map;

/**
 * Service-loaded provider of the {@code asset-payments} state machine (ADR-059 D14). Selected by a
 * chain's {@code state-machine: asset-payments} and configured under
 * {@code machines.asset-payments.*} (see {@link AssetPaymentsSettings}). Startup fails closed without
 * the chain's consensus profile, or when its {@code l1.stability-depth} is below the profile minimum
 * (D5). Reserved claims are batched into {@code asset.settlement.batch} effects only when the
 * profile enables effects; without them claims stay payable by the proof {@code Exit} (D8). With effects, a batch
 * holds at most what {@code effects.max-payload-bytes} carries, and startup fails when the batch expiry lies outside
 * the chain's effect expiry window.
 */
public final class AssetPaymentsStateMachineProvider implements AppStateMachineProvider {
    @Override
    public String id() {
        return AssetPaymentsContract.STATE_MACHINE_ID;
    }

    /**
     * ADR-059 D8g §7 (r28): the data-availability startup checks against this node's publication settings
     * (node-local, never consensus), read when the machine's {@code init} runs: the context reports whether
     * this node co-signs only from then on. A refusal names the exact setting to change.
     */
    static DataAvailability.Startup dataAvailability(AssetPaymentsSettings settings, AppStateMachineContext context) {
        return DataAvailability.check(settings, context.anchorPublication(), context.settings(),
                context.anchorMaxIntervalMs());
    }

    /** ADR-066 D8: the longest component id whose physical key parameters fit the scripts' 64-byte bound. */
    static final int MAX_COMPONENT_ID = 21;
    static final String COMPONENT_ID = AssetPaymentsSettings.PREFIX + "component-id";

    /**
     * ADR-066 D8: the settings the ledger is parsed from. As a composite component, the committed configuration is
     * expanded ({@link AssetPaymentsSettings#expandComponentConfiguration}) and {@code component-id} is the id the
     * composite gives it: a configured value that differs is refused, and so is an id longer than
     * {@value #MAX_COMPONENT_ID} characters, whose key parameters could not fit the scripts. Standalone, the settings
     * are used as they are.
     */
    static Map<String, String> settings(AppStateMachineContext context) {
        Map<String, String> expanded = AssetPaymentsSettings.expandComponentConfiguration(context.settings());
        if (context.componentId().isEmpty()) {
            // Codex N4: only a composite gives the ledger a component id; a standalone chain configuring one would
            // derive another chain's script parameters.
            if (expanded.containsKey(COMPONENT_ID)) {
                throw new IllegalArgumentException(COMPONENT_ID + " is set only by a composite for its payments"
                        + " component; a standalone chain configures none (ADR-066 D8)");
            }
            return expanded;
        }
        String id = context.componentId().get();
        if (id.length() > MAX_COMPONENT_ID) {
            throw new IllegalArgumentException("asset-payments component id '" + id + "' is longer than "
                    + MAX_COMPONENT_ID + " characters: its physical proof-key prefixes would exceed the scripts'"
                    + " 64-byte parameter bound (ADR-066 D8)");
        }
        String configured = expanded.get(COMPONENT_ID);
        if (configured != null && !configured.equals(id)) {
            throw new IllegalArgumentException(COMPONENT_ID + " (" + configured + ") differs from the component id ("
                    + id + ") the composite gives this ledger (ADR-066 D8)");
        }
        Map<String, String> withId = new java.util.LinkedHashMap<>(expanded);
        withId.put(COMPONENT_ID, id);
        return withId;
    }

    /**
     * ADR-066 D8 (Codex N5): a payments component owns every topic its own {@code apply} handles, so no observation,
     * governance, issuer or KYC message can reach the binding workflow instead; and it never owns the standalone intent
     * topic, whose intents a composite takes only through its ingress and the kernel.
     */
    static void checkOwnedTopics(AssetPaymentsSettings settings, AppStateMachineContext context) {
        if (context.componentId().isEmpty()) return;
        List<String> owned = context.componentOwnedTopics();
        if (owned.contains(AssetPaymentsContract.INTENT_TOPIC)) {
            throw new IllegalArgumentException("a payments component cannot own " + AssetPaymentsContract.INTENT_TOPIC
                    + ": intents enter a composite through its ingress topic (ADR-066 D8)");
        }
        List<String> missing = settings.componentOwnedTopics().stream().filter(topic -> !owned.contains(topic))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("payments component " + context.componentId().get()
                    + " must own the topics its ledger handles; missing " + missing + " (ADR-066 D8)");
        }
    }

    /**
     * ADR-072 D1, D4: on a chain whose gateway is derived from a sealed plan, the domain's genesis id is the chain's
     * effective genesis id, the one the machine context reports, so the domain id, the anchor datum and every script's
     * {@code chainGenesisId} agree (I69).
     */
    static void checkGatewayGenesis(AssetPaymentsSettings settings, AppStateMachineContext context) {
        if (context.settings().keySet().stream().noneMatch(key -> key.startsWith("gateway."))) return;
        byte[] effective = context.stateCommitmentIdentity().orElseThrow(() -> new IllegalArgumentException(
                "a gateway plan needs the chain's state commitment identity")).genesisId();
        if (!java.util.Arrays.equals(settings.genesisId().bytes(), effective)) {
            throw new IllegalArgumentException(AssetPaymentsSettings.PREFIX + "domain.genesis-id "
                    + settings.genesisId().hex() + " is not the chain's effective genesis id "
                    + java.util.HexFormat.of().formatHex(effective) + " (ADR-072 I69)");
        }
    }

    @Override
    public AppStateMachine create() {
        throw new IllegalArgumentException("asset-payments requires its machines.asset-payments.* configuration");
    }

    @Override
    public AppStateMachine create(AppStateMachineContext context) {
        AppChainConsensusProfile profile = context.consensusProfile().orElseThrow(() ->
                new IllegalArgumentException("asset-payments requires the chain's consensus profile"));
        // ADR-059 D8g R5: the depth term on every node, the cadence term only where this node anchors (R8); the plugin
        // settings carry neither.
        // ADR-066 D8: a composite child's committed configuration is expanded for the parser, with the component id
        // the composite gives it; standalone settings pass unchanged.
        AssetPaymentsSettings settings = AssetPaymentsSettings.parse(context.chainId(), settings(context),
                new AssetPaymentsSettings.FrameworkTiming(profile.l1StabilityDepth(), context.anchorMaxIntervalMs()));
        java.util.function.Supplier<DataAvailability.Startup> startupCheck = () -> dataAvailability(settings, context);
        checkOwnedTopics(settings, context);
        checkGatewayGenesis(settings, context);
        if (profile.l1StabilityDepth() < settings.minStabilityDepth()) {
            throw new IllegalArgumentException("asset-payments requires l1.stability-depth >= "
                    + settings.minStabilityDepth());
        }
        // D7 step 4: settlement batches are effects, so they are emitted only on a chain with effects enabled.
        // The profile is consensus configuration, so every member makes the same choice.
        // Governed commands are decided against the membership epoch at each block's height (D14).
        AppChainMembershipView membership = context.membershipView().orElse(null);
        if (!profile.effectsEnabled()) {
            return new AssetPaymentsStateMachine(settings, profile.blockMaxForwardSkewMs(), false,
                    settings.settlement().batchSize(), membership, startupCheck);
        }
        AssetPaymentsSettings.Settlement settlement = settings.settlement();
        int payloadCap = SettlementBatchV1.maxClaimsWithin(profile.effectsMaxPayloadBytes());
        if (payloadCap < 1) {
            throw new IllegalArgumentException("effects.max-payload-bytes (" + profile.effectsMaxPayloadBytes()
                    + ") cannot carry one asset.settlement.batch");
        }
        long expiryWindow = Math.min(profile.effectsMaxExpiryBlocks(), profile.effectsResultWindowBlocks());
        if (settlement.expiryBlocks() > expiryWindow) {
            // The runtime would refuse every batch effect at emission, so no claim would ever be batched.
            throw new IllegalArgumentException("machines.asset-payments.settlement.expiry-blocks ("
                    + settlement.expiryBlocks() + ") exceeds the chain's effect expiry window (" + expiryWindow + ")");
        }
        return new AssetPaymentsStateMachine(settings, profile.blockMaxForwardSkewMs(), true,
                Math.min(settlement.batchSize(), payloadCap), membership, startupCheck);
    }
}
