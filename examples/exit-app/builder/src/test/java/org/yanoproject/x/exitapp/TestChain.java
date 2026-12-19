package org.yanoproject.x.exitapp;

import co.nstant.in.cbor.CborBuilder;
import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * The exit app's test chain: an in-memory {@link L1} over a support-module world, a node serving that world's state
 * proofs as {@code state/proof} envelopes, manifests describing the world's deployment, and CIP-30 encodings.
 */
final class TestChain {
    static final ObjectMapper JSON = new ObjectMapper();

    private TestChain() {
    }

    /** {@link L1} over a world's outputs; its evaluator is the julc phase-2 evaluator over the compiled scripts. */
    static final class FakeL1 implements L1 {
        final ExitAppFixtures.World world;
        final java.util.Map<String, BigInteger> rewards = new HashMap<>();
        final List<byte[]> submitted = new ArrayList<>();
        /** Successful phase-2 evaluations of built transactions. */
        int evaluated;
        /** Address listings served. */
        final java.util.concurrent.atomic.AtomicInteger listings = new java.util.concurrent.atomic.AtomicInteger();
        boolean down;
        /** Runs before each address listing (a test's slow L1). */
        volatile Runnable beforeListing;
        /** Whether {@code txs/{h}/cbor} is served. */
        boolean servesCbor = true;
        final List<Hash32> cborRequests = new java.util.concurrent.CopyOnWriteArrayList<>();

        FakeL1(ExitAppFixtures.World world) {
            this.world = world;
        }

        private void check() {
            if (down) throw new Unavailable("the L1 API is unreachable: test");
        }

        @Override
        public Tip tip() {
            check();
            return new Tip(NOW_SLOT, NOW_MS, "tip");
        }

        @Override
        public List<ResolvedOutput> outputsAt(byte[] address) {
            check();
            Runnable hook = beforeListing;
            if (hook != null) hook.run();
            listings.incrementAndGet();
            return world.utxos().values().stream().filter(out -> out.sameAddress(address)).toList();
        }

        @Override
        public Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint) {
            check();
            return Optional.ofNullable(world.utxos().get(outpoint));
        }

        @Override
        public ProtocolParams protocolParams() {
            return PARAMS;
        }

        @Override
        public TransactionEvaluator evaluator() {
            TransactionEvaluator evaluator = world.evaluator();
            return (cbor, utxos) -> {
                var result = evaluator.evaluateTx(cbor, utxos);
                if (result.isSuccessful()) evaluated++;
                return result;
            };
        }

        @Override
        public Optional<BigInteger> rewardBalance(byte[] rewardAddress) {
            return Optional.ofNullable(rewards.get(Codec.hex(rewardAddress)));
        }

        /** A bootstrap: every output of the transaction, spending one plain input (no shard token). */
        @Override
        public Optional<TxIo> transaction(Hash32 txId) {
            List<ResolvedOutput> outputs = world.utxos().values().stream()
                    .filter(out -> out.outpoint().txId().equals(txId)).toList();
            if (outputs.isEmpty()) return Optional.empty();
            ResolvedOutput seed = new ResolvedOutput(outpoint(0x01, 0), FEE_ADDRESS, BigInteger.valueOf(5_000_000),
                    new java.util.TreeMap<>(), Optional.empty(), Optional.empty());
            return Optional.of(new TxIo(List.of(seed), outputs));
        }

        /**
         * A stand-in for a creating transaction's CBOR ({@link #sourceCbor}): the world's outputs have no real
         * creating transactions, and the builder passes these bytes through without reading them.
         */
        @Override
        public Optional<byte[]> transactionCbor(Hash32 txId) {
            check();
            cborRequests.add(txId);
            return servesCbor ? Optional.of(sourceCbor(txId)) : Optional.empty();
        }

        @Override
        public Hash32 submit(byte[] signedCbor) {
            check();
            submitted.add(signedCbor);
            return Hash32.of(Blake2bUtil.blake2bHash256(signedCbor));
        }

        @Override
        public Optional<Long> confirmedSlot(Hash32 txId) {
            return txId.bytes()[0] == 0 ? Optional.of(NOW_SLOT) : Optional.empty();
        }
    }

    /** The bytes {@link FakeL1} serves as the CBOR of transaction {@code txId}. */
    static byte[] sourceCbor(Hash32 txId) {
        return Codec.concat(ascii("source-of:"), txId.bytes());
    }

    /**
     * A node serving the world's state as {@code state/proof} envelopes at any height asked. ADR-059 D8g §7
     * (completeness): exits must work from published data alone, so every key an exit path reads must be one a
     * {@code published} chain discloses in full; a read of a redacted key fails the test.
     */
    static final class FakeNodes implements Nodes {
        final ExitAppFixtures.World world;

        FakeNodes(ExitAppFixtures.World world) {
            this.world = world;
        }

        @Override
        public boolean configured() {
            return true;
        }

        @Override
        public Optional<JsonNode> proof(long height, byte[] key) {
            Disclosure.requireDisclosed(key);
            return Optional.of(envelope(world, key, height));
        }

        @Override
        public Optional<byte[]> query(String path, byte[] params) {
            return Optional.empty();
        }

        @Override
        public Optional<JsonNode> plugin(String path) {
            return Optional.empty();
        }
    }

    /** The node's envelope of {@code key} at {@code height} under the world's current root. */
    static ObjectNode envelope(ExitAppFixtures.World world, byte[] key, long height) {
        ObjectNode node = JSON.createObjectNode();
        node.put("key", Codec.hex(key));
        node.put("chainId", "payments-1");
        node.put("stateRoot", Codec.hex(world.root()));
        node.put("committedHeight", height);
        var proof = world.nativeProof(key, height);
        if (proof.isPresent()) {
            node.put("presence", "PRESENT");
            node.put("valueHex", Codec.hex(proof.get().value()));
            node.put("proofWireHex", Codec.hex(proof.get().wire()));
        } else {
            node.put("presence", "ABSENT");
            node.put("proofWireHex", Codec.hex(world.proofWire(key)));
        }
        return node;
    }

    /** A frozen-snapshot file of {@code keys} (each disclosed) at the world's current root and {@code height}. */
    static ObjectNode snapshot(ExitAppFixtures.World world, long height, String mode, List<byte[]> keys,
                               java.util.Map<String, String> claims) {
        ObjectNode file = JSON.createObjectNode();
        file.put("version", 1);
        file.put("mode", mode);
        file.put("height", height);
        file.put("stateRoot", Codec.hex(world.root()));
        ObjectNode proofs = file.putObject("proofs");
        for (byte[] key : keys) {
            // ADR-059 D8g §7: a saved snapshot holds what exits prove, all of it disclosed in published data.
            Disclosure.requireDisclosed(key);
            proofs.set(Codec.hex(key), envelope(world, key, height));
        }
        ObjectNode claimNode = file.putObject("claims");
        claims.forEach(claimNode::put);
        file.putObject("requests");
        return file;
    }

    // ------------------------------------------------------------------ manifests

    /** The fields every test deployment shares: the worlds' chain, anchor, exit-mode thread and keys. */
    static ObjectNode base(byte[] inboxHash, Optional<ResolvedOutput> exitModeRef) {
        return base(inboxHash, exitModeRef, ProofKeyLayout.standalone());
    }

    /** {@link #base} of a ledger laid out as {@code layout}: its key prefixes and component id (ADR-066 D8). */
    static ObjectNode base(byte[] inboxHash, Optional<ResolvedOutput> exitModeRef, ProofKeyLayout layout) {
        ObjectNode m = JSON.createObjectNode();
        m.put("format", ExitManifest.FORMAT);
        m.put("networkId", 0);
        m.put("networkMagic", 42);
        m.put("chainId", "payments-1");
        m.putObject("slotConfig").put("zeroTimeMs", 0).put("zeroSlot", 0).put("slotLengthMs", 1000);
        ObjectNode chain = m.putObject("chain");
        chain.put("genesisId", GENESIS.hex());
        chain.put("applicationId", "asset-payments");
        chain.put("domainProfile", "anchored-claim-vault-v1");
        chain.put("domainVersion", 1);
        chain.put("commitmentProfile", "mpf-blake2b256-v1");
        chain.put("formatFingerprint", Codec.hex(FINGERPRINT));
        chain.put("domainId", DOMAIN.hex());
        m.putObject("anchor").put("policyId", Codec.hex(ANCHOR_POLICY)).put("assetName", Codec.hex(ANCHOR_NAME))
                .put("scriptHash", Codec.hex(ANCHOR_HASH));
        ObjectNode exit = m.putObject("exitMode");
        exit.put("policyId", Codec.hex(EXIT_POLICY));
        exit.put("scriptHash", Codec.hex(EXIT_HASH));
        exit.put("address", Codec.bech32(Codec.enterpriseScript(EXIT_HASH, 0)));
        exit.put("heartbeatTimeoutMs", HEARTBEAT);
        exit.put("forcedDeadlineMs", FORCED_DEADLINE);
        exit.put("maxPauseMs", MAX_PAUSE);
        exitModeRef.ifPresent(ref -> exit.put("referenceScript", Codec.outpoint(ref.outpoint())));
        ObjectNode inbox = m.putObject("forcedInbox");
        inbox.put("policyId", Codec.hex(inboxHash));
        inbox.put("address", Codec.bech32(Codec.enterpriseScript(inboxHash, 0)));
        inbox.put("maxMintWindowMs", INBOX_WINDOW);
        ObjectNode keys = m.putObject("keys").put("claimPrefix", Codec.hex(layout.claimKeyPrefix()))
                .put("depositPrefix", Codec.hex(layout.depositKeyPrefix()))
                .put("exitPrefix", Codec.hex(layout.exitKeyPrefix())).put("domainStatusKey",
                        Codec.hex(layout.domainStatusKey())).put("forcedPrefix", Codec.hex(layout.forcedKeyPrefix()));
        layout.componentId().ifPresent(id -> keys.put("componentId", id));
        m.putObject("profile").put("maxSettleBatch", 16).put("maxExitBatch", 8).put("exitDelayFloorMs", 6 * HOUR)
                .put("exitDelayCeilingMs", 30 * DAY).put("shardBackend", "julc");
        m.putArray("dedicatedVaults");
        m.putArray("cip113Vaults");
        return m;
    }

    static ObjectNode dedicatedManifest(ExitAppFixtures.Dedicated d) {
        return dedicatedManifest(d, STAND_IN_INBOX);
    }

    /** A dedicated vault's deployment with the forced inbox {@code inboxHash}, in the world's key layout. */
    static ObjectNode dedicatedManifest(ExitAppFixtures.Dedicated d, byte[] inboxHash) {
        ObjectNode m = base(inboxHash, Optional.empty(), d.layout());
        String anchorApplication = new String(d.anchorApplication(), java.nio.charset.StandardCharsets.US_ASCII);
        if (!anchorApplication.equals("asset-payments")) {
            ((ObjectNode) m.get("anchor")).put("applicationId", anchorApplication);
        }
        var pins = d.pins();
        ObjectNode vault = ((ArrayNode) m.get("dedicatedVaults")).addObject();
        vault.put("index", 0);
        vault.put("unit", Codec.unit(pins.asset()));
        vault.put("vaultId", pins.vaultId().hex());
        vault.put("scriptHash", Codec.hex(pins.vaultScriptHash()));
        vault.put("address", Codec.bech32(pins.vaultAddress()));
        vault.put("continuationFloor", Long.toString(FLOOR));
        vault.putObject("shard").put("policyId", Codec.hex(pins.shardPolicyId()))
                .put("scriptHash", Codec.hex(pins.shardScriptHash())).put("address", Codec.bech32(pins.shardAddress()))
                .put("seed", pins.shardSeed().toString());
        vault.putObject("referenceScripts").put("vault", Codec.outpoint(d.vaultRef().outpoint()))
                .put("shard", Codec.outpoint(d.shardRef().outpoint()));
        return m;
    }

    static ObjectNode openManifest(ExitAppFixtures.Open o, byte[] inboxHash) {
        ObjectNode m = base(inboxHash, Optional.of(o.exitModeRef()));
        var pins = o.pins();
        ObjectNode open = m.putObject("openVault");
        open.put("vaultId", pins.openVaultId().hex());
        open.put("backend", pins.open().backend().id());
        open.put("scriptHash", Codec.hex(pins.scriptHash()));
        open.put("address", Codec.bech32(pins.address()));
        open.put("exitDelegateHash", Codec.hex(pins.open().exitDelegateHash()));
        open.put("continuationFloor", Long.toString(FLOOR));
        open.putObject("shard").put("policyId", Codec.hex(pins.shardPolicyId()))
                .put("scriptHash", Codec.hex(pins.shardScriptHash())).put("address", Codec.bech32(pins.shardAddress()))
                .put("seed", pins.shardSeed().toString());
        open.putObject("referenceScripts").put("vault", Codec.outpoint(o.vaultRef().outpoint()))
                .put("shard", Codec.outpoint(o.shardRef().outpoint()))
                .put("delegate", Codec.outpoint(o.delegateRef().outpoint()));
        ArrayNode lanes = open.putArray("lanes");
        for (AssetId lane : List.of(LANE_A, LANE_B)) {
            lanes.addObject().put("unit", Codec.unit(lane)).put("laneId", pins.laneId(lane).hex());
        }
        return m;
    }

    /** A deployment of one CIP-113 vault (index 1) of the test substandard, with no deployment reference scripts. */
    static ObjectNode cip113Manifest(ExitAppFixtures.Cip113 c) {
        ObjectNode m = base(STAND_IN_INBOX, Optional.empty());
        var pins = c.pins();
        var programmable = pins.programmable().orElseThrow();
        ObjectNode vault = ((ArrayNode) m.get("cip113Vaults")).addObject();
        vault.put("index", 1);
        vault.put("unit", Codec.unit(pins.asset()));
        vault.put("vaultId", pins.vaultId().hex());
        vault.put("ordinal", 0);
        vault.put("backend", programmable.backend().id());
        vault.put("scriptHash", Codec.hex(pins.vaultScriptHash()));
        vault.put("exitDelegateHash", Codec.hex(programmable.exitDelegateHash()));
        vault.put("address", Codec.bech32(pins.vaultAddress()));
        vault.put("continuationFloor", Long.toString(FLOOR));
        vault.put("maxInlineDatumBytes", programmable.deployment().maxInlineDatumBytes());
        vault.putObject("shard").put("policyId", Codec.hex(pins.shardPolicyId()))
                .put("scriptHash", Codec.hex(pins.shardScriptHash())).put("address", Codec.bech32(pins.shardAddress()))
                .put("seed", pins.shardSeed().toString());
        vault.putObject("referenceScripts").put("vault", Codec.outpoint(c.vaultRef().outpoint()))
                .put("shard", Codec.outpoint(c.shardRef().outpoint()));
        ObjectNode d = vault.putObject("deployment");
        d.put("plbHash", Codec.hex(programmable.deployment().plbHash()));
        d.put("paramsPolicy", Codec.hex(programmable.deployment().paramsPolicy()));
        d.put("registryNodePolicy", Codec.hex(programmable.deployment().registryNodePolicy()));
        d.put("paramsUtxoAt", Codec.bech32(programmable.paramsAddress()));
        d.put("registryUtxosAt", Codec.bech32(programmable.registryAddress()));
        d.put("substandard", programmable.substandard());
        d.putArray("referenceScripts");
        ArrayNode hooks = d.putArray("hookScriptHashes");
        c.hooks().forEach(hook -> hooks.add(Codec.hex(hook)));
        var tuple = c.tuple();
        vault.putArray("approvedTuples").addObject()
                .put("dispatcher", Codec.hex(tuple.fields().dispatcher()))
                .put("issuanceLogic", Codec.hex(tuple.fields().issuanceLogic()))
                .put("transfer", Codec.hex(tuple.fields().transfer()))
                .put("thirdParty", Codec.hex(tuple.fields().thirdParty()))
                .put("keys", tuple.fields().keys())
                .put("transferDelegate", Codec.hex(tuple.transferDelegate()))
                .put("thirdPartyDelegate", Codec.hex(tuple.thirdPartyDelegate()))
                .put("unfrackingDelegate", Codec.hex(tuple.unfrackingDelegate()));
        return m;
    }

    static Deployment deployment(ObjectNode manifest, Deployment.EscapeScripts scripts) {
        try {
            return Deployment.of(ExitManifest.parse(JSON.writeValueAsBytes(manifest)), scripts);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** A planner over {@code world} at the worlds' now (window from {@code NOW_SLOT}). */
    static ExitPlanner planner(Deployment deployment, FakeL1 l1) {
        return new ExitPlanner(deployment, l1, () -> NOW_MS + 30_000, ExitPlanner.Settings.DEFAULT);
    }

    static ExitAppFixtures.Open open() {
        return new ExitAppFixtures.Open(OpenVaultBackend.AIKEN);
    }

    // ------------------------------------------------------------------ CIP-30

    /** The CIP-30 {@code TransactionUnspentOutput} of {@code out} (post-Alonzo map output). */
    static String cip30(ResolvedOutput out) {
        Array input = new Array();
        input.add(new ByteString(out.outpoint().txId().bytes()));
        input.add(new UnsignedInteger(out.outpoint().index()));
        Map output = new Map();
        output.put(new UnsignedInteger(0), new ByteString(out.address()));
        if (out.assets().isEmpty()) {
            output.put(new UnsignedInteger(1), new UnsignedInteger(out.lovelace()));
        } else {
            Array value = new Array();
            value.add(new UnsignedInteger(out.lovelace()));
            Map policies = new Map();
            java.util.Map<String, Map> byPolicy = new java.util.TreeMap<>();
            out.assets().forEach((asset, quantity) -> byPolicy.computeIfAbsent(Codec.hex(asset.policyId()),
                    p -> new Map()).put(new ByteString(asset.assetName()), new UnsignedInteger(quantity)));
            byPolicy.forEach((policy, names) -> policies.put(new ByteString(Codec.HEX.parseHex(policy)), names));
            value.add(policies);
            output.put(new UnsignedInteger(1), value);
        }
        if (out.inlineDatum().isPresent()) {
            Array datum = new Array();
            datum.add(new UnsignedInteger(1));
            datum.add(new ByteString(out.inlineDatum().get()));
            output.put(new UnsignedInteger(2), datum);
        }
        Array pair = new Array();
        pair.add(input);
        pair.add(output);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            new CborEncoder(bytes).encode(new CborBuilder().add(pair).build());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        return Codec.hex(bytes.toByteArray());
    }

    static ExitPlanner.Wallet wallet(ExitAppFixtures.World world) {
        return new ExitPlanner.Wallet(List.of(Cip30Utxo.decode(cip30(world.fee()))), FEE_ADDRESS);
    }

    static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
