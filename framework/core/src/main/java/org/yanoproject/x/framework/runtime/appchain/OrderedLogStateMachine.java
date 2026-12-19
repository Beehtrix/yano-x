package org.yanoproject.x.framework.runtime.appchain;

import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.transition.OrderedLogKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.util.Optional;

/**
 * Built-in default app: an append-only ordered log of opaque messages.
 *
 * <p>It writes no state of its own (ADR-071 D4). The chain's per-block entry at
 * {@code "~yano/finalized-block-messages/v1/block/" || u64be(height)}, which the core kernel writes for every block,
 * commits each block's message root and count; a message's finality is that entry plus the message's path to the
 * root, and its content is the block. The proof is the message proof package, checked by
 * {@code MessageProofVerifier} off-chain or {@code BlockMessageRootOnChainVerifier} on Cardano.</p>
 */
public final class OrderedLogStateMachine implements AppStateMachine {

    public static final String ID = "ordered-log";
    private static final OrderedLogKernel KERNEL = new OrderedLogKernel();

    @Override
    public Optional<TransitionKernel<?, ?>> transitionKernel() {
        return Optional.of(KERNEL);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public void apply(
            AppBlockExecutionContext context,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
        // Nothing to write: the per-block entry is the ordered log's whole authenticated state.
    }
}
