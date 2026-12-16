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
        }
        byte[] root = roots.get(height);
        return root == null ? Optional.empty() : Optional.of(root.clone());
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
