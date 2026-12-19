package org.yanoproject.x.appchain.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A sealed chain's gateway, derived again from its sealed plan (ADR-072 D3) with the programs the deployment mints
 * with and publishes, and refused unless the derived settings are the sealed ones.
 */
public final class SealedPlan {
    static final String PLAN = "gateway.";
    static final String ANCHOR_MAX_WINDOW = "anchor-profile.max-window-ms";
    static final String MIN_STABILITY_DEPTH = GatewayDerivation.LEDGER + "min-stability-depth";

    private SealedPlan() {
    }

    /**
     * @param settings          the chain's sealed consensus settings, keys relative to the chain prefix
     * @param effectiveGenesisId the chain's effective genesis id (G_eff), as join computed it
     */
    public static GatewayDerivation.Derived derive(String chainId, long networkMagic, byte[] effectiveGenesisId,
                                                   Map<String, String> settings) {
        Map<String, String> fields = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (key.startsWith(PLAN)) fields.put(key.substring(PLAN.length()), value);
        });
        GatewayDerivation.Plan plan = GatewayDerivation.Plan.parse(fields);
        String profile = settings.get("state.commitment-profile");
        String fingerprint = settings.get("state.format-fingerprint");
        if (profile == null || fingerprint == null) {
            throw new IllegalArgumentException("chain " + chainId + " has no sealed state commitment profile");
        }
        GatewayDerivation.Chain chain = new GatewayDerivation.Chain(chainId, networkMagic, effectiveGenesisId,
                "asset-payments", profile.trim(), HexFormat.of().parseHex(fingerprint.trim()),
                Long.parseLong(settings.getOrDefault(ANCHOR_MAX_WINDOW, "600000").trim()), ProofKeyLayout.standalone());
        GatewayDerivation.Derived derived = GatewayDerivation.derive(chain, plan);
        int depth = Integer.parseInt(settings.getOrDefault(MIN_STABILITY_DEPTH, "1").trim());
        List<String> differences = new ArrayList<>();
        GatewayDerivation.consensusSettings(derived, depth).forEach((key, value) -> {
            if (!value.equals(settings.get(key))) differences.add(key);
        });
        if (!differences.isEmpty()) {
            throw new IllegalArgumentException("chain " + chainId + ": the sealed gateway differs from this"
                    + " distribution's derivation at " + String.join(", ", differences.subList(0,
                    Math.min(3, differences.size()))) + "; join refuses such a chain");
        }
        return derived;
    }
}
