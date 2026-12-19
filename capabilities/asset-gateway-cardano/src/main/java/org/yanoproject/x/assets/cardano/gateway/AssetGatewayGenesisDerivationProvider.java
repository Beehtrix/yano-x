package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivation;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationInput;
import org.yanoproject.x.framework.api.appchain.genesis.GenesisDerivationProvider;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The asset gateway's genesis derivation (ADR-072 D1-D4), contribution {@code asset-gateway} of kind
 * {@code genesis-derivation}: a chain whose sealed settings carry a {@code gateway.} plan gets its ledger's gateway
 * blocks, the six gateway observers and the pinned script anchor from {@link GatewayDerivation}, which seal writes and
 * join and every node start recompute and compare.
 */
public final class AssetGatewayGenesisDerivationProvider implements GenesisDerivationProvider {
    public static final String ID = "asset-gateway";
    public static final String PLAN = "gateway.";
    static final String STATE_MACHINE = "asset-payments";
    static final String MIN_STABILITY_DEPTH = GatewayDerivation.LEDGER + "min-stability-depth";
    static final String ANCHOR_MAX_WINDOW = "anchor-profile.max-window-ms";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String planNamespace() {
        return PLAN;
    }

    @Override
    public List<String> derivedNamespaces() {
        return GatewayDerivation.DERIVED_NAMESPACES;
    }

    @Override
    public Map<String, String> sealPlan(String chainId, long networkMagic, Map<String, String> settings) {
        Map<String, String> fields = plan(settings);
        if (fields.containsKey("derivation-digest")) {
            throw new IllegalArgumentException("gateway.derivation-digest is written by seal from this distribution's"
                    + " templates; remove it from the draft");
        }
        requireLedger(settings);
        if (!"true".equals(settings.get("effects.enabled"))) {
            throw new IllegalArgumentException("a gateway chain runs the settlement executor on every member, which"
                    + " needs effects.enabled true; this chain's effects.enabled is " + settings.get("effects.enabled"));
        }
        if (!"script".equals(settings.get("anchor.mode"))) {
            throw new IllegalArgumentException("a gateway chain anchors with anchor.mode script, whose pinned identity"
                    + " the gateway derives; this chain's anchor mode is " + settings.get("anchor.mode"));
        }
        GatewayDerivation.Plan plan = GatewayDerivation.Plan.parse(fields)
                .withDerivationDigest(GatewayDerivation.derivationDigest());
        // The chain inputs the derivation reads must be valid now, so the draft fails here and not at derive; the
        // commitment profile and fingerprint are seal's own and come later.
        Map<String, String> withIdentity = new TreeMap<>(settings);
        withIdentity.putIfAbsent(StateCommitmentIdentity.PROFILE_SETTING, "mpf-blake2b256-v1");
        withIdentity.putIfAbsent(StateCommitmentIdentity.FINGERPRINT_SETTING, "00".repeat(32));
        chain(chainId, networkMagic, new byte[32], withIdentity);
        Map<String, String> sealed = new TreeMap<>();
        plan.toSettings().forEach((key, value) -> sealed.put(PLAN + key, value));
        return sealed;
    }

    @Override
    public GenesisDerivation derive(GenesisDerivationInput input) {
        Map<String, String> settings = input.settings();
        requireLedger(settings);
        GatewayDerivation.Plan plan = GatewayDerivation.Plan.parse(plan(settings));
        if (plan.derivationDigest().isEmpty()) {
            throw new IllegalArgumentException("the sealed gateway plan has no gateway.derivation-digest");
        }
        GatewayDerivation.Derived derived = GatewayDerivation.derive(
                chain(input.chainId(), input.networkMagic(), input.effectiveGenesisId(), settings), plan);
        int depth = minStabilityDepth(settings);
        return new GenesisDerivation(GatewayDerivation.consensusSettings(derived, depth),
                GatewayDerivation.executorPins(derived), GatewayDerivation.summary(derived));
    }

    /**
     * The plan's fields, keys relative to {@code gateway.}.
     */
    static Map<String, String> plan(Map<String, String> settings) {
        Map<String, String> fields = new TreeMap<>();
        settings.forEach((key, value) -> {
            if (key.startsWith(PLAN)) fields.put(key.substring(PLAN.length()), value);
        });
        return fields;
    }

    /** ADR-072 Q7: a plan is sealed on a standalone asset-payments chain; a composite's plan is a later step. */
    private static void requireLedger(Map<String, String> settings) {
        String machine = settings.get("state-machine");
        if (!STATE_MACHINE.equals(machine)) {
            throw new IllegalArgumentException("a gateway plan needs the asset-payments state machine, not " + machine
                    + " (a composite chain's gateway plan is not supported yet)");
        }
    }

    private static GatewayDerivation.Chain chain(String chainId, long networkMagic, byte[] effectiveGenesisId,
                                                 Map<String, String> settings) {
        String profile = settings.get(StateCommitmentIdentity.PROFILE_SETTING);
        String fingerprint = settings.get(StateCommitmentIdentity.FINGERPRINT_SETTING);
        if (profile == null || fingerprint == null) {
            throw new IllegalArgumentException("a gateway plan needs the chain's state commitment profile and format"
                    + " fingerprint");
        }
        long window;
        try {
            window = Long.parseLong(settings.getOrDefault(ANCHOR_MAX_WINDOW, "600000").trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(ANCHOR_MAX_WINDOW + " must be a whole number", invalid);
        }
        minStabilityDepth(settings);
        return new GatewayDerivation.Chain(chainId, networkMagic, effectiveGenesisId, STATE_MACHINE, profile.trim(),
                HexFormat.of().parseHex(fingerprint.trim()), window, ProofKeyLayout.standalone());
    }

    private static int minStabilityDepth(Map<String, String> settings) {
        String value = settings.getOrDefault(MIN_STABILITY_DEPTH, "1").trim();
        try {
            int depth = Integer.parseInt(value);
            if (depth < 1 || depth > 100_000) throw new NumberFormatException();
            return depth;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(MIN_STABILITY_DEPTH + " must be within [1, 100000]", invalid);
        }
    }
}
