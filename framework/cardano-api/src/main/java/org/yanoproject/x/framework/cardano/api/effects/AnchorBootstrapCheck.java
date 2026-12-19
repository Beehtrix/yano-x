package org.yanoproject.x.framework.cardano.api.effects;

import java.util.Objects;
import java.util.Optional;

/**
 * A check the anchor leader runs inside its script-anchor bootstrap, just before it builds and submits the bootstrap
 * transaction (ADR-072 T9). A chain's executors register it through
 * {@link AppChainEffectContext#registerAnchorBootstrapCheck}. With none registered, a pinned anchor's bootstrap waits
 * (reason {@code bootstrap-check-missing}) and any other bootstrap proceeds as before.
 * The check is not consulted once the anchor thread exists.
 */
@FunctionalInterface
public interface AnchorBootstrapCheck {

    /** Empty to proceed; otherwise why the bootstrap is refused now. Nothing is built or submitted on a refusal. */
    Optional<Refusal> check();

    /**
     * A refusal: {@code reason} is a fixed code, {@code message} what the operator reads. A {@code retryable} refusal
     * clears once the node's view decides (the caller waits and asks again); any other needs the operator.
     */
    record Refusal(String reason, String message, boolean retryable) {
        public Refusal {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(message, "message");
        }
    }
}
