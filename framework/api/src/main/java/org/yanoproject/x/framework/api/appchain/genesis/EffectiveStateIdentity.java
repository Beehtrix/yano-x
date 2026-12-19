package org.yanoproject.x.framework.api.appchain.genesis;

import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.util.Map;
import java.util.Objects;

/**
 * The settings-only fold of a chain's state identity (ADR-072 D1, D3): the configured {@code state.genesis-id} with the
 * per-block entry's format (ADR-071 D1) mixed in, as on every chain. The runtime, seal and join compute a chain's
 * effective identity with this one function. An authenticated-snapshot capability adds a further profile that depends
 * on the constructed machine; the runtime mixes that in after this fold.
 */
public final class EffectiveStateIdentity {
    private EffectiveStateIdentity() {
    }

    /** @param settings the chain's settings, keys relative to the chain prefix */
    public static StateCommitmentIdentity of(Map<String, String> settings) {
        Objects.requireNonNull(settings, "settings");
        return StateCommitmentIdentity.fromSettings(settings)
                .withApplicationProfile(FinalizedBlockMessageRootIndex.formatDigest());
    }
}
