package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRebuilder;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Trusted state roots from the operator's own node (ADR-076 §3): the header root of each height, read from its block
 * routes a page at a time and kept for the last {@link #CACHED} heights. The archive's roots are never used. The
 * messages of a height (D11: the stubs a stripped block keeps) come from its block route; a height the page reports
 * without messages is answered without asking. A height whose messages the node dropped ({@code messagesPruned}, a
 * {@code prune-history} node below its history horizon) is unavailable, never an empty block.
 */
final class NodeTrust implements StateHistoryRebuilder.Trust {
    static final int PAGE = 200;
    static final int CACHED = 20_000;

    private final NodeClient client;
    private final String chainId;
    private final String chainPath;
    private final Map<Long, byte[]> roots = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
            return size() > CACHED;
        }
    };
    private final Map<Long, Integer> messageCounts = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Integer> eldest) {
            return size() > CACHED;
        }
    };

    NodeTrust(NodeClient client, String chainId) {
        this.client = client;
        this.chainId = chainId;
        this.chainPath = "/api/v1/app-chain/chains/" + chainId;
    }

    /** The chain's state commitment identity as the node reports it. */
    JsonNode identity() {
        return client.require(chainPath + "/state/identity");
    }

    /**
     * The root of {@code height}, read with the page of blocks from it. Empty when the node serves no block at that
     * height; the rebuilder then stops with {@link StateHistoryRebuilder.TrustUnavailable}, concluding nothing about
     * the archive. A node that cannot be read throws it here.
     */
    @Override
    public synchronized Optional<byte[]> stateRoot(long height) throws StateHistoryRebuilder.TrustUnavailable {
        byte[] cached = roots.get(height);
        if (cached != null) {
            return Optional.of(cached.clone());
        }
        JsonNode page = read(chainPath + "/blocks?from=" + height + "&limit=" + PAGE);
        for (JsonNode block : page.path("blocks")) {
            String root = block.path("stateRoot").asText("");
            if (root.length() == 64) {
                roots.put(block.path("height").asLong(), HexFormat.of().parseHex(root));
            }
            if (block.path("messageCount").isIntegralNumber() && !block.path("messagesPruned").asBoolean(false)) {
                messageCounts.put(block.path("height").asLong(), block.path("messageCount").asInt());
            }
        }
        byte[] root = roots.get(height);
        return root == null ? Optional.empty() : Optional.of(root.clone());
    }

    /**
     * The node's messages of {@code height} as stubs: id, chain id, topic, sender, sequence, expiry and auth scheme
     * from its block route. A node that does not report the stub fields, or that dropped the height's messages, is
     * unavailable as a trust source for that height's bodies.
     */
    @Override
    public synchronized Optional<List<StateHistoryRebuilder.MessageStub>> messages(long height)
            throws StateHistoryRebuilder.TrustUnavailable {
        Integer count = messageCounts.get(height);
        if (count != null && count == 0) {
            return Optional.of(List.of());
        }
        NodeClient.Reply reply;
        try {
            reply = client.fetch(chainPath + "/blocks/" + height);
        } catch (CliException unreachable) {
            throw new StateHistoryRebuilder.TrustUnavailable(unreachable.getMessage(), unreachable);
        }
        if (reply.status() == 404) {
            return Optional.empty();
        }
        if (reply.status() / 100 != 2) {
            throw new StateHistoryRebuilder.TrustUnavailable(describe() + " answered HTTP " + reply.status()
                    + " for the block at height " + height);
        }
        JsonNode block = reply.body();
        if (block.path("messagesPruned").asBoolean(false)) {
            throw new StateHistoryRebuilder.TrustUnavailable(describe() + " no longer holds the messages of height "
                    + height + " (its history was pruned there); use a node that keeps them");
        }
        List<StateHistoryRebuilder.MessageStub> stubs = new ArrayList<>();
        for (JsonNode message : block.path("messages")) {
            if (!message.path("expiresAt").isIntegralNumber() || !message.path("authScheme").isIntegralNumber()
                    || !message.path("chainId").isTextual()) {
                throw new StateHistoryRebuilder.TrustUnavailable(describe() + " does not report the message stub "
                        + "fields (chainId, expiresAt, authScheme) of height " + height + "; upgrade it");
            }
            try {
                stubs.add(new StateHistoryRebuilder.MessageStub(
                        HexFormat.of().parseHex(message.path("messageId").asText("")),
                        message.path("chainId").asText(), message.path("topic").asText(),
                        HexFormat.of().parseHex(message.path("sender").asText("")),
                        message.path("senderSeq").asLong(), message.path("expiresAt").asLong(),
                        message.path("authScheme").asInt()));
            } catch (IllegalArgumentException malformed) {
                throw new StateHistoryRebuilder.TrustUnavailable(describe() + " reports a malformed message of "
                        + "height " + height, malformed);
            }
        }
        return Optional.of(stubs);
    }

    @Override
    public long tipHeight() throws StateHistoryRebuilder.TrustUnavailable {
        return read(chainPath + "/tip").path("height").asLong();
    }

    private JsonNode read(String path) throws StateHistoryRebuilder.TrustUnavailable {
        try {
            return client.require(path);
        } catch (CliException unreachable) {
            throw new StateHistoryRebuilder.TrustUnavailable(unreachable.getMessage(), unreachable);
        }
    }

    @Override
    public String describe() {
        return "node " + client.base() + " (chain " + chainId + ")";
    }
}
