package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.Cip113L1;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.Cip113Requirements;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ADR-066 D1, D2 (061-D12 requirement 1): the doctor's listing check of issuer controls. For every CIP-113 vault
 * whose committed registry entry declares {@code AssetControlsV1}, it reads the asset's registry node from this node's
 * L1 view and runs {@link Cip113L1#controlsListingRefusal}: the substandard must have a working Yano X adapter and the
 * node must permission its token-specific third-party logic to a designated key. A refused listing is an error that
 * names the vault and the reason, for the members to decide on (for example a governed {@code ASSET_CONTROLS_RELAX}).
 *
 * <p>Node-local and read-only, never consensus: the ledger cannot read L1 logic, so the check informs members and
 * changes nothing. Each vault's outcome is logged when it changes: a pass at INFO, a refusal as an error, and a
 * registry node that is not in this node's view as a warning.
 */
final class ControlsListingDoctor {
    private ControlsListingDoctor() {
    }

    /** One controlled vault's listing check: it passes, it is refused, or its registry node is not in view. */
    record Outcome(Hash32 vaultId, Kind kind, String reason) {
        enum Kind { PASSED, REFUSED, NOT_VISIBLE }

        /** The line the doctor logs for this outcome. */
        String line() {
            return switch (kind) {
                case REFUSED -> message(vaultId, reason);
                case PASSED -> "asset controls: the listing of issuer controls on CIP-113 vault " + vaultId.hex()
                        + " passes (ADR-066 D1, 061-D12 requirement 1; node-local check, never consensus)";
                case NOT_VISIBLE -> "asset controls: the registry node of CIP-113 vault " + vaultId.hex()
                        + " is not in this node's L1 view, so its listing of issuer controls is not checked"
                        + " (node-local check, never consensus)";
            };
        }
    }

    /** The errors of one check, one per refused vault; empty when every controlled vault passes or none is visible. */
    static List<String> check(List<VaultPins> vaults, NodeL1View l1, CommittedClaims committed) {
        return outcomes(vaults, l1, committed).stream().filter(outcome -> outcome.kind() == Outcome.Kind.REFUSED)
                .map(Outcome::line).toList();
    }

    /** The outcome of every controlled CIP-113 vault, in vault order. */
    static List<Outcome> outcomes(List<VaultPins> vaults, NodeL1View l1, CommittedClaims committed) {
        List<Outcome> outcomes = new ArrayList<>();
        for (VaultPins pins : vaults) {
            if (pins.programmable().isEmpty()) continue;
            if (committed.declaredControlPowers(pins.vaultId()).isEmpty()) continue;
            VaultPins.Programmable programmable = pins.programmable().get();
            outcomes.add(outcome(pins.vaultId(), programmable.substandard(), pins.asset().policyId(),
                    programmable.deployment().registryNodePolicy(), l1.at(programmable.registryAddress())));
        }
        return outcomes;
    }

    /**
     * The outcomes to log: each vault's outcome when it differs from {@code previous} (its last logged outcome), so a
     * pass, a refusal or a node out of view is told once, and again only when it changes.
     */
    static List<Outcome> changed(Map<Hash32, Outcome> previous, List<Outcome> outcomes) {
        return outcomes.stream().filter(outcome -> !outcome.equals(previous.get(outcome.vaultId()))).toList();
    }

    /**
     * The listing refusal of a controlled vault of {@code substandard} whose asset policy is {@code assetPolicy}, from
     * the outputs at the registry address; empty when it passes or its node is not among them. A substandard without
     * an adapter is refused whatever the node.
     */
    static Optional<String> refusal(String substandard, byte[] assetPolicy, byte[] registryPolicy,
                                    List<ResolvedOutput> registryOutputs) {
        Outcome outcome = outcome(null, substandard, assetPolicy, registryPolicy, registryOutputs);
        return outcome.kind() == Outcome.Kind.REFUSED ? Optional.of(outcome.reason()) : Optional.empty();
    }

    static Outcome outcome(Hash32 vaultId, String substandard, byte[] assetPolicy, byte[] registryPolicy,
                           List<ResolvedOutput> registryOutputs) {
        if (!Cip113L1.TEST_SUBSTANDARD.equals(substandard)) {
            return new Outcome(vaultId, Outcome.Kind.REFUSED, Cip113L1.NO_ADAPTER);
        }
        Optional<ResolvedOutput> node = registryOutputs.stream()
                .filter(out -> Cip113L1.registryNode(out, registryPolicy).map(Cip113Requirements.RegistryNode::key)
                        .filter(key -> Arrays.equals(key, assetPolicy)).isPresent())
                .findFirst();
        if (node.isEmpty()) return new Outcome(vaultId, Outcome.Kind.NOT_VISIBLE, "");
        return Cip113L1.controlsListingRefusal(substandard, assetPolicy, node.get(), registryPolicy, List.of())
                .map(reason -> new Outcome(vaultId, Outcome.Kind.REFUSED, reason))
                .orElseGet(() -> new Outcome(vaultId, Outcome.Kind.PASSED, ""));
    }

    static String message(Hash32 vaultId, String reason) {
        return "asset controls: the listing of issuer controls on CIP-113 vault " + vaultId.hex()
                + " is refused: " + reason + " (ADR-066 D1, 061-D12 requirement 1; node-local check, never"
                + " consensus: members may relax the asset's powers with ASSET_CONTROLS_RELAX)";
    }
}
