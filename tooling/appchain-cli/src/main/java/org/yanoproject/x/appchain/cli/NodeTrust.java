package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.yanoproject.x.framework.runtime.appchain.StateHistoryRebuilder;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Trusted state roots from the operator's own node (ADR-076 §3): the header root of each height, read from its block
 * routes a page at a time and kept for the last {@link #CACHED} heights. The archive's roots are never used.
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

    NodeTrust(NodeClient client, String chainId) {
        this.client = client;
        this.chainId = chainId;
        this.chainPath = "/api/v1/app-chain/chains/" + chainId;
    }

    /** The chain's state commitment identity as the node reports it. */
    JsonNode identity() {
        return client.require(chainPath + "/state/identity");
    }

    @Override
    public synchronized Optional<byte[]> stateRoot(long height) {
        byte[] cached = roots.get(height);
        if (cached != null) {
            return Optional.of(cached.clone());
        }
        JsonNode page = client.require(chainPath + "/blocks?from=" + height + "&limit=" + PAGE);
        for (JsonNode block : page.path("blocks")) {
            roots.put(block.path("height").asLong(), HexFormat.of().parseHex(block.path("stateRoot").asText()));
        }
        byte[] root = roots.get(height);
        return root == null ? Optional.empty() : Optional.of(root.clone());
    }

    @Override
    public long tipHeight() {
        return client.require(chainPath + "/tip").path("height").asLong();
    }

    @Override
    public String describe() {
        return "node " + client.base() + " (chain " + chainId + ")";
    }
}
