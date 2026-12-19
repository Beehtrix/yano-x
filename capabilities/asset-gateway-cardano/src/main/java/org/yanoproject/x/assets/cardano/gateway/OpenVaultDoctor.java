package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayDatums;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * ADR-065 C7 (F22): the doctor check of the open vault's bootstraps. The credit gate (D6) opens only on finalized
 * observations of the open vault's shard bootstrap and of the anchor bootstrap, and an observer reports only blocks at
 * or after the chain's L1 start point; a bootstrap that lies before it is never observed, and the open vault never
 * credits. This runtime cannot read the chain's L1 start point, so it checks what it can see: while the ledger has not
 * recorded a bootstrap, its outputs must not already be live on L1 (all 16 open shards at the open shard address, or
 * the pinned live anchor). Live outputs with no recorded bootstrap past the stability window mean the bootstrap lies
 * before the start point (or the observer is misconfigured): the warning names the runbook step (module README,
 * "Open vault bootstrap order").
 *
 * <p>In exit mode it also checks that this node still serves the domain status leaf's proof at the frozen height
 * (ADR-059 D8g §7): every user exit proves under the frozen root, so a node that cannot serve it gives users no
 * proofs.
 */
final class OpenVaultDoctor {
    static final String STARTUP_NOTE = "open vault: the open vault's shard bootstrap and the anchor bootstrap"
            + " transactions must lie at or after the observers' L1 start point, or the credit gate never opens"
            + " (ADR-065 D6, C7); see the asset-gateway-cardano README, \"Open vault bootstrap order\"";

    static final String DELEGATE_NOTE = "open vault: register the exit delegate's reward credential"
            + " (Script(open-vault.exit-delegate-hash)) at bootstrap; every EXIT-only action (RefundAbsent,"
            + " RefundUncredited, BalanceExit, Consolidate) withdraws from it and fails on L1 until it is registered"
            + " (ADR-065 D14); see the asset-gateway-cardano README, \"Open vault bootstrap order\"";

    private OpenVaultDoctor() {
    }

    /** The warnings of one check; empty when nothing is wrong or nothing can be told. */
    static List<String> check(OpenVaultPins open, NodeL1View l1, CommittedClaims committed) {
        return check(open, l1, committed, Optional.empty());
    }

    /** {@link #check} with this node's proof service, for the exit-mode retention check. */
    static List<String> check(OpenVaultPins open, NodeL1View l1, CommittedClaims committed,
                              Optional<NodeStateProofs.AtHeight> proofs) {
        List<String> warnings = new ArrayList<>();
        OptionalLong frozen = committed.exitModeFrozenHeight();
        if (frozen.isPresent() && proofs.isPresent() && !serves(proofs.get(), frozen.getAsLong(),
                open.domainStatusKey())) {
            warnings.add("exit mode: this node cannot serve the domain status leaf's proof at the frozen height "
                    + frozen.getAsLong() + ", so users cannot take their exit proofs from it; proofs pruned before the"
                    + " retention floor applied are gone: point users at a node or a saved snapshot that has them"
                    + " (ADR-059 D8g §7)");
        }
        Optional<CommittedClaims.Gate> gate = committed.openVaultGate();
        if (gate.isEmpty()) return warnings;
        if (!gate.get().shardBootstrap() && allShardsLive(open, l1)) {
            warnings.add("open vault: all 16 shards are live at the open shard address but the ledger has recorded"
                    + " no shard bootstrap; if this persists past the stability window, the bootstrap transaction lies"
                    + " before the shard-bootstrap observer's L1 start point (ADR-065 C7)");
        }
        if (!gate.get().anchorBootstrap() && anchorLive(open, l1)) {
            warnings.add("open vault: the pinned anchor is live on L1 but the ledger has recorded no anchor"
                    + " bootstrap; if this persists past the stability window, the anchor bootstrap lies before the"
                    + " anchor observer's L1 start point (ADR-065 C7)");
        }
        return warnings;
    }

    private static boolean serves(NodeStateProofs.AtHeight proofs, long height, byte[] key) {
        try {
            return proofs.inclusion(height, key).isPresent();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean allShardsLive(OpenVaultPins open, NodeL1View l1) {
        List<ResolvedOutput> outputs = l1.at(open.shardAddress());
        for (int shard = 0; shard < 16; shard++) {
            AssetId token = AssetId.of(open.shardPolicyId(),
                    ShardBackend.shardTokenName(shard,
                            open.scriptHash()));
            int index = shard;
            boolean live = outputs.stream().anyMatch(out -> out.quantityOf(token).equals(BigInteger.ONE)
                    && out.inlineDatum().flatMap(GatewayDatums::shardDatum)
                    .filter(datum -> datum.shardIndex() == index).isPresent());
            if (!live) return false;
        }
        return true;
    }

    private static boolean anchorLive(OpenVaultPins open, NodeL1View l1) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | open.addressNetworkId());
        System.arraycopy(open.anchor().scriptHash(), 0, address, 1, 28);
        AssetId token = AssetId.of(open.anchor().threadPolicyId(), open.anchor().threadAssetName());
        return l1.at(address).stream().anyMatch(out -> out.quantityOf(token).equals(BigInteger.ONE));
    }
}
