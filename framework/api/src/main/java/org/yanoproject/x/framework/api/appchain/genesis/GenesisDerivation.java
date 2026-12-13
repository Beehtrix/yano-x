package org.yanoproject.x.framework.api.appchain.genesis;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The result of {@link GenesisDerivationProvider#derive}.
 *
 * @param consensus the derived consensus settings, keys relative to the chain prefix, every key in a derived namespace
 * @param nodeLocal derived node-local settings that later commands write into a node's configuration (they are not
 *                  sealed); empty when there are none
 * @param summary   lines an operator reads out and compares (assets, addresses, seeds, timeouts, digest)
 */
public record GenesisDerivation(Map<String, String> consensus, Map<String, String> nodeLocal, List<String> summary) {
    public GenesisDerivation {
        consensus = java.util.Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(consensus,
                "consensus")));
        nodeLocal = java.util.Collections.unmodifiableMap(new TreeMap<>(nodeLocal == null ? Map.of() : nodeLocal));
        summary = List.copyOf(summary == null ? List.of() : summary);
    }
}
