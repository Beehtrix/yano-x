package org.yanoproject.x.framework.api.appchain.genesis;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The inputs of {@link GenesisDerivationProvider#derive}: the chain id, the L1 network magic, the chain's effective
 * genesis id (the configured {@code state.genesis-id} with the framework's application profiles mixed in, as
 * {@code GET /app-chain/state/identity} reports it) and the chain's settings without the derived namespaces, keys
 * relative to the chain prefix.
 */
public record GenesisDerivationInput(String chainId, long networkMagic, byte[] effectiveGenesisId,
                                     Map<String, String> settings) {
    public GenesisDerivationInput {
        Objects.requireNonNull(chainId, "chain id");
        effectiveGenesisId = Objects.requireNonNull(effectiveGenesisId, "effective genesis id").clone();
        if (effectiveGenesisId.length != 32) throw new IllegalArgumentException("effective genesis id is 32 bytes");
        if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) throw new IllegalArgumentException("network magic");
        settings = java.util.Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(settings, "settings")));
    }

    @Override
    public byte[] effectiveGenesisId() {
        return effectiveGenesisId.clone();
    }
}
