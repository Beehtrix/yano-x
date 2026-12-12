package org.yanoproject.x.framework.api.plugin.domain;

import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.util.Optional;

/** Read-only, finalized chain surface available to local read-model plugins. */
public interface FinalizedChainView {
    String chainId();

    long tipHeight();

    Optional<AppBlock> block(long height);

    /**
     * The first height whose block still lists its messages on this node (ADR-071 D9); {@code 1} unless its
     * storage tier ({@code pruned}) dropped message ids. A block below it has an empty message list. Bodies may be
     * stripped above it ({@code full} tier); the message ids remain.
     */
    default long historyRetainedFrom() {
        return 1;
    }

    AppQueryResult query(String path, byte[] request);

    Optional<StateCommitmentIdentity> stateCommitmentIdentity();

    AutoCloseable subscribe(FinalizedBlockListener listener);

    @FunctionalInterface
    interface FinalizedBlockListener {
        void onFinalized(AppBlock block, byte[] blockHash);
    }
}
