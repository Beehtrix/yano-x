package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;

import java.util.Set;

/**
 * Offers one message to a protocol-100 agent and tells a full queue, which the link retries in order before
 * anything newer (ADR 008.1.1), from a refusal the agent would repeat forever, which the link drops so it
 * cannot block the messages behind it.
 *
 * <p>The bound applies to the agent's ordinary lane only (ADR-060 D2). A consensus or anchor envelope goes to the
 * priority lane and is never held back behind ordinary messages: if that lane is full the copy is refused, and the
 * link's replay cache and the engine's re-gossip recover it.</p>
 */
final class AgentOffer {

    enum Result {
        /** Queued on the agent. */
        ACCEPTED,
        /** Not queued now (full ordinary queue, or the session is down); offer it again before anything newer. */
        RETRY,
        /** Never accepted: expired, outside the negotiated chains or the size limit, already queued, or a priority
         *  envelope whose lane is full. */
        REJECTED
    }

    private AgentOffer() {
    }

    static Result offer(AppMsgSubmissionAgent agent, AppMessage message, int queueLimit) {
        if (message.isExpired(System.currentTimeMillis() / 1000)) {
            return Result.REJECTED;
        }
        Set<String> negotiated = agent.getNegotiatedChainIds();
        if (negotiated != null && !negotiated.contains(message.getChainId())) {
            return Result.REJECTED;
        }
        if (AppChainSystemTopics.isPriorityDiffusion(message.getTopic())) {
            return agent.enqueueMessage(message) ? Result.ACCEPTED : Result.REJECTED;
        }
        if (ordinaryQueueSize(agent) >= queueLimit) {
            return Result.RETRY;
        }
        if (agent.enqueueMessage(message)) {
            return Result.ACCEPTED;
        }
        // Refused below the bound: a duplicate still queued, an oversized message or an unconfigured chain.
        // Only a queue another link filled meanwhile (the shared agent) is worth another offer.
        return ordinaryQueueSize(agent) >= queueLimit ? Result.RETRY : Result.REJECTED;
    }

    /** Messages in the agent's ordinary lane: its queue size counts both lanes. */
    static int ordinaryQueueSize(AppMsgSubmissionAgent agent) {
        return Math.max(0, agent.getQueueSize() - agent.getPriorityQueueSize());
    }
}
