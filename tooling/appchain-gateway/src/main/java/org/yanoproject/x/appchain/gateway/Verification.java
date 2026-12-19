package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.common.model.Network;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;

import java.math.BigInteger;
import org.yanoproject.x.framework.cardano.api.anchor.AnchorDatumV1;
import org.yanoproject.x.framework.cardano.api.anchor.AnchorDatumV2;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code gateway verify} (ADR-072 D5 step 9): checks a deployment record's bootstrap transactions on L1 against the
 * operator's own derivation, as the observers do. The bootstrap transactions are immutable, so current datums, which
 * change after first use, are not read. Each finding names what was checked; any failed one refuses.
 */
public final class Verification {
    private static final HexFormat HEX = HexFormat.of();

    /** One check: {@code ok}, or a failure; a {@code note} is reported and never fails the verification. */
    public record Finding(boolean ok, boolean note, String text) {
        public Finding(boolean ok, String text) {
            this(ok, false, text);
        }

        static Finding note(String text) {
            return new Finding(true, true, text);
        }
    }

    /** The sealed anchor set a bootstrap datum must carry: the members' public keys (hex) and the threshold. */
    public record AnchorSet(List<String> memberKeysHex, int threshold) {
        public AnchorSet {
            memberKeysHex = memberKeysHex.stream().map(key -> key.toLowerCase(java.util.Locale.ROOT)).sorted()
                    .toList();
        }
    }

    private final GatewayL1 l1;
    private final GatewayDerivation.Derived d;
    private final Network network;
    private final AnchorSet sealed;
    private final List<Finding> findings = new ArrayList<>();
    /** The reference-script outpoints this verification checked and found holding the derived script. */
    private final Map<String, String> checkedReferences = new java.util.TreeMap<>();

    public Verification(GatewayL1 l1, GatewayDerivation.Derived d, Network network, AnchorSet sealed) {
        this.l1 = l1;
        this.d = d;
        this.network = network;
        this.sealed = java.util.Objects.requireNonNull(sealed, "sealed anchor set");
    }

    /** Checks every bootstrap transaction a record names; {@code record} maps the record's step names to tx hashes. */
    public List<Finding> verify(DeploymentRecord record) {
        if (d.openVault().isPresent()) {
            throw new IllegalArgumentException("gateway verify checks dedicated vaults; this plan has an open vault,"
                    + " which a later release deploys and verifies");
        }
        String seedTx = HEX.formatHex(d.plan().seedTxId());
        Optional<GatewayL1.Transaction> seed = l1.transaction(seedTx);
        check(seed.isPresent() && seed.get().outputs().size() >= d.plan().seedOutputs(), "seed transaction "
                + seedTx + (seed.isPresent() ? " has " + seed.get().outputs().size() + " outputs, the plan needs "
                + d.plan().seedOutputs() : " is not on L1"));
        record.anchorBootstrap().ifPresentOrElse(this::anchor,
                () -> findings.add(new Finding(false, "the record names no anchor bootstrap transaction")));
        thread(record.transactions().get("exit-mode-thread"));
        for (int v = 0; v < d.vaults().size(); v++) shards(v, record.transactions().get("shards-" + v));
        references(record.references());
        for (int v = 0; v < d.vaults().size(); v++) floor(v, record.transactions().get("floor-" + v));
        return List.copyOf(findings);
    }

    /**
     * The reference-script outpoints this verification checked, under their canonical executor keys
     * ({@code vaults.N.script-ref}, {@code vaults.N.shard-script-ref}): only these are written to a node.
     */
    public Map<String, String> checkedReferences() {
        return Map.copyOf(checkedReferences);
    }

    /**
     * Anyone can add a floor top-up and the readiness gate does not wait for it, so it is reported only: ok when the
     * named transaction made an output {@link Deployment#isFloorOutput} accepts, a note otherwise.
     */
    private void floor(int v, String hash) {
        GatewayDerivation.Vault vault = d.vaults().get(v);
        boolean made = hash != null && l1.transaction(hash).map(tx -> tx.outputs().stream().anyMatch(output ->
                Deployment.isFloorOutput(output, vault.address(), d.plan().continuationFloor()))).orElse(false);
        findings.add(made ? new Finding(true, "vault " + v + " floor top-up " + hash + " pays the continuation floor"
                + " with the top-up datum") : Finding.note("vault " + v + " floor top-up "
                + (hash == null ? "not made yet" : hash + " holds no floor output") + "; run gateway deploy"));
    }

    public static boolean passed(List<Finding> findings) {
        return findings.stream().allMatch(Finding::ok);
    }

    private void anchor(String hash) {
        Optional<GatewayL1.Transaction> tx = applied("anchor bootstrap " + hash, hash);
        if (tx.isEmpty()) return;
        check(tx.get().inputs().contains(d.anchorSeed()), "anchor bootstrap " + hash + " spends seed output 0 ("
                + d.anchorSeed() + ")");
        String unit = HEX.formatHex(d.anchor().threadPolicyId()) + HEX.formatHex(d.anchor().threadAssetName());
        String anchorAddress = enterprise(d.anchor().scriptHash());
        Optional<GatewayL1.Output> placed = tx.get().outputs().stream().filter(output ->
                output.address().equals(anchorAddress) && BigInteger.ONE.equals(output.amounts().get(unit)))
                .findFirst();
        check(placed.isPresent(), "anchor bootstrap " + hash + " places the pinned anchor thread token at the"
                + " anchor validator");
        placed.ifPresent(output -> findings.add(anchorDatum(hash, output.inlineDatum())));
    }

    /** D5 step 9: the bootstrap datum names this chain and carries the sealed members and threshold. */
    private Finding anchorDatum(String hash, String inlineDatum) {
        String what = "anchor bootstrap " + hash + "'s datum names chain " + d.chain().chainId() + " and its sealed "
                + sealed.memberKeysHex().size() + " members with threshold " + sealed.threshold();
        if (inlineDatum == null) return new Finding(false, what + ": it has no inline datum");
        String chainId;
        byte[] genesisId;
        List<String> members;
        int threshold;
        try {
            byte[] cbor = HEX.parseHex(inlineDatum);
            if (AnchorDatumV2.versionOf(cbor) == AnchorDatumV2.ABI_VERSION) {
                AnchorDatumV2 datum = AnchorDatumV2.decode(cbor);
                chainId = datum.chainId();
                genesisId = datum.chainGenesisId();
                members = datum.memberKeysHex();
                threshold = datum.threshold();
            } else {
                AnchorDatumV1 datum = AnchorDatumV1.decode(cbor);
                chainId = datum.chainId();
                genesisId = datum.chainGenesisId();
                members = datum.memberKeysHex();
                threshold = datum.threshold();
            }
        } catch (RuntimeException undecodable) {
            return new Finding(false, what + ": the datum is not an anchor datum");
        }
        List<String> sortedMembers = members.stream().map(key -> key.toLowerCase(java.util.Locale.ROOT)).sorted()
                .toList();
        if (!chainId.equals(d.chain().chainId())) return new Finding(false, what + ": it names chain " + chainId);
        if (!java.util.Arrays.equals(genesisId, d.chain().effectiveGenesisId())) {
            return new Finding(false, what + ": it names genesis " + HEX.formatHex(genesisId) + ", not "
                    + HEX.formatHex(d.chain().effectiveGenesisId()));
        }
        if (!sortedMembers.equals(sealed.memberKeysHex())) {
            return new Finding(false, what + ": it carries other members (" + sortedMembers.size() + ")");
        }
        if (threshold != sealed.threshold()) return new Finding(false, what + ": its threshold is " + threshold);
        return new Finding(true, what);
    }

    private void thread(String hash) {
        if (hash == null) {
            findings.add(new Finding(false, "the record names no exit-mode thread mint"));
            return;
        }
        Optional<GatewayL1.Transaction> tx = applied("exit-mode thread mint " + hash, hash);
        if (tx.isEmpty()) return;
        check(tx.get().inputs().contains(d.exitSeed()), "exit-mode thread mint " + hash + " spends seed output 1 ("
                + d.exitSeed() + ")");
        String policy = HEX.formatHex(d.exitPolicyId());
        String unit = policy + HEX.formatHex(d.exitThreadTokenName());
        String normal = Deployment.canonical(GatewayPlutus.normalMode().serializeToHex());
        boolean placed = false;
        for (GatewayL1.Output output : tx.get().outputs()) {
            for (String token : output.amounts().keySet()) {
                if (!token.startsWith(policy)) continue;
                if (!token.equals(unit)) {
                    findings.add(new Finding(false, "exit-mode thread mint " + hash + " carries token " + token
                            + ", not the token named with the sealed exit-mode validator "
                            + HEX.formatHex(d.exitScriptHash()) + ": a thread for another validator"));
                } else if (output.address().equals(d.exitAddress()) && output.amounts().size() == 2
                        && normal.equals(Deployment.canonical(output.inlineDatum()))) {
                    placed = true;
                }
            }
        }
        check(placed, "exit-mode thread mint " + hash + " places the thread token at the exit-mode validator "
                + d.exitAddress() + " with NORMAL and nothing else");
    }

    private void shards(int v, String hash) {
        GatewayDerivation.Vault vault = d.vaults().get(v);
        if (hash == null) {
            findings.add(new Finding(false, "the record names no shard mint for vault " + v));
            return;
        }
        Optional<GatewayL1.Transaction> tx = applied("vault " + v + " shard mint " + hash, hash);
        if (tx.isEmpty()) return;
        check(tx.get().inputs().contains(vault.shardSeed()), "vault " + v + " shard mint " + hash
                + " spends its seed output " + vault.shardSeed());
        String policy = HEX.formatHex(vault.shardScriptHash());
        String vaultHash = HEX.formatHex(vault.scriptHash());
        Set<Integer> placed = new TreeSet<>();
        List<String> foreign = new ArrayList<>();
        for (GatewayL1.Output output : tx.get().outputs()) {
            for (String token : output.amounts().keySet()) {
                if (!token.startsWith(policy)) continue;
                String name = token.substring(policy.length());
                if (name.length() != 2 + vaultHash.length() || !name.substring(2).equals(vaultHash)) {
                    foreign.add(name);
                    continue;
                }
                int index = Integer.parseInt(name.substring(0, 2), 16);
                String datum = Deployment.canonical(GatewayPlutus.shardDatum(index, new byte[32]).serializeToHex());
                if (output.address().equals(vault.shardAddress()) && output.amounts().size() == 2
                        && datum.equals(Deployment.canonical(output.inlineDatum()))
                        && BigInteger.ONE.equals(output.amounts().get(token))) {
                    placed.add(index);
                }
            }
        }
        if (!foreign.isEmpty()) {
            findings.add(new Finding(false, "vault " + v + " shard mint " + hash + " mints shard tokens "
                    + String.join(", ", foreign.subList(0, Math.min(2, foreign.size())))
                    + (foreign.size() > 2 ? " …" : "") + " named for another vault, not the sealed vault " + vaultHash
                    + " (a self-consistent mint for another vault; the readiness gate stays closed for this vault)"));
        }
        check(placed.size() == Deployment.SHARDS, "vault " + v + " shard mint " + hash + " places " + placed.size()
                + " of " + Deployment.SHARDS + " shard tokens [i] || " + vaultHash + " at " + vault.shardAddress()
                + " with the empty root");
    }

    private void references(Map<String, String> references) {
        String unspendable = Wallets.unspendableAddress(network);
        for (int v = 0; v < d.vaults().size(); v++) {
            GatewayDerivation.Vault vault = d.vaults().get(v);
            reference("vaults." + v + ".script-ref", references, unspendable, vault.scriptHash(),
                    "vault " + v + " reference script");
            reference("vaults." + v + ".shard-script-ref", references, unspendable, vault.shardScriptHash(),
                    "vault " + v + " shard reference script");
        }
    }

    private void reference(String key, Map<String, String> references, String unspendable, byte[] hash,
                           String what) {
        String outpoint = references.get(key);
        if (outpoint == null || !outpoint.matches("[0-9a-f]{64}#[0-9]{1,5}")) {
            findings.add(new Finding(false, "the record names no " + what));
            return;
        }
        String[] parts = outpoint.split("#");
        Optional<GatewayL1.Output> output = applied(what + " " + outpoint, parts[0]).flatMap(tx -> tx.outputs().stream()
                .filter(candidate -> candidate.index() == Integer.parseInt(parts[1])).findFirst());
        boolean ok = output.isPresent() && output.get().address().equals(unspendable)
                && HEX.formatHex(hash).equals(output.get().referenceScriptHash());
        if (ok) checkedReferences.put(key, outpoint);
        check(ok, what + " " + outpoint + " holds the derived script " + HEX.formatHex(hash)
                        + " at the unspendable address");
    }

    private String enterprise(byte[] scriptHash) {
        return com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(scriptHash), network).getAddress();
    }

    /**
     * The transaction when L1 applied it; otherwise a failed finding: absent, or included with failed scripts (phase
     * 2), which spent only its collateral and made none of its outputs.
     */
    private Optional<GatewayL1.Transaction> applied(String what, String hash) {
        Optional<GatewayL1.Transaction> tx = l1.transaction(hash);
        if (tx.isEmpty()) {
            findings.add(new Finding(false, what + " is not on L1"));
            return Optional.empty();
        }
        if (!tx.get().valid()) {
            findings.add(new Finding(false, what + " failed its scripts on L1 (phase 2): only its collateral was"
                    + " taken, and none of its outputs exist"));
            return Optional.empty();
        }
        return tx;
    }

    private void check(boolean ok, String text) {
        findings.add(new Finding(ok, text));
    }
}
