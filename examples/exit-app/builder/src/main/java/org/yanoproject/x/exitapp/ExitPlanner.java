package org.yanoproject.x.exitapp;

import org.yanoproject.x.proofs.cbor.CborBounds;
import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.Cip113L1;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableSettlement;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableVaultTxAssembler;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardHistory;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Drives the support module's user-exit builders for one deployment, as the QA tool's exit commands do, with the
 * user's CIP-30 wallet in place of a seed wallet and the {@link Deployment} in place of {@code deploy.properties}:
 * the live anchor and exit-mode thread from L1, the validity window, funding from the wallet's own outputs, the shard
 * sets rebuilt from L1 history, and proofs from the configured nodes or the uploaded snapshot. Each support builder
 * checks its preconditions, refuses with a plain reason ({@link UserExits.Refused}) and evaluates every script before
 * a transaction is returned; this class never signs anything and holds no key.
 */
public final class ExitPlanner {
    private static final Logger LOG = LoggerFactory.getLogger(ExitPlanner.class);
    static final ObjectMapper JSON = new ObjectMapper();
    /** How often a build is retried when an output it read was spent before evaluation. */
    static final int STALE_READ_ATTEMPTS = 3;
    static final long STALE_READ_BACKOFF_MS = 2_000;

    /**
     * @param shardMaxSteps     the most shard spends one rebuild follows back (B4, {@code GW_SHARD_MAX_STEPS})
     * @param claimScanLimit    the most recent claims a node scan reads, newest first
     * @param fundingTarget     the lovelace the selected funding should reach (fee, collateral, supplements)
     * @param maxFundingInputs  the most wallet outputs a transaction spends
     */
    public record Settings(int shardMaxSteps, int claimScanLimit, BigInteger fundingTarget, int maxFundingInputs) {
        public static final Settings DEFAULT = new Settings(ShardHistory.DEFAULT_MAX_STEPS, 2_000,
                BigInteger.valueOf(15_000_000), 4);
    }

    /** The wallet a build spends from: its CIP-30 UTxOs and its change address (raw bytes). */
    public record Wallet(List<Cip30Utxo> utxos, byte[] changeAddress) {
        public Wallet {
            utxos = List.copyOf(utxos);
            changeAddress = changeAddress.clone();
        }

        @Override
        public byte[] changeAddress() {
            return changeAddress.clone();
        }
    }

    /** The live anchor output and its accepted v2 datum. */
    public record LiveAnchor(ResolvedOutput output, AnchorObservationV1.Anchored anchored) {
    }

    /** The domain's mode and the root an exit proves under. */
    public record ChainView(ResolvedOutput thread, UserExits.Mode mode, Optional<LiveAnchor> anchor) {
        public boolean exit() {
            return mode.exit();
        }

        /** The height proofs are taken at: the frozen height, or the live anchor's. */
        public long height() {
            return mode.exit() ? mode.frozenHeight() : anchor.orElseThrow(() -> new UserExits.Refused(
                    "no live anchor of this chain on L1")).anchored().height();
        }

        public byte[] root() {
            return mode.exit() ? mode.frozenRoot() : anchor.orElseThrow(() -> new UserExits.Refused(
                    "no live anchor of this chain on L1")).anchored().stateRoot().bytes();
        }
    }

    /** The validity window of a user transaction, as the QA tool sets it. */
    public record Window(long validFrom, long ttl, long validFromMs, long ttlMs) {
    }

    /**
     * A built, unsigned transaction and what the browser checks it against. {@code inputTxs} is the CBOR of each
     * distinct transaction that created a body input the wallet did not report, ordered by tx id: the browser
     * authenticates each such input from those bytes (the body's hash is the outpoint's tx id) before it signs.
     */
    public record Built(byte[] cbor, Hash32 txId, BigInteger fee, long validFromSlot, long ttlSlot,
                        List<byte[]> requiredSigners, Optional<Expected> expected, ObjectNode summary,
                        List<byte[]> inputTxs) {
        public Built {
            inputTxs = List.copyOf(inputTxs);
        }

        Built withInputTxs(List<byte[]> sources) {
            return new Built(cbor, txId, fee, validFromSlot, ttlSlot, requiredSigners, expected, summary, sources);
        }
    }

    /** The payout a transaction must make: at least {@code lovelace} and {@code assets} to {@code payTo}. */
    public record Expected(byte[] payTo, BigInteger lovelace, Map<AssetId, BigInteger> assets) {
    }

    private final Deployment deployment;
    private final L1 l1;
    private final LongSupplier clock;
    private final Settings settings;
    private final SourceTxs sources;
    private final Map<String, ShardHistory.Checkpoint> checkpoints = new ConcurrentHashMap<>();

    public ExitPlanner(Deployment deployment, L1 l1, LongSupplier clock, Settings settings) {
        this.deployment = deployment;
        this.l1 = l1;
        this.clock = clock;
        this.settings = settings;
        this.sources = new SourceTxs(l1);
    }

    public Deployment deployment() {
        return deployment;
    }

    public L1 l1() {
        return l1;
    }

    public Settings settings() {
        return settings;
    }

    SourceTxs sources() {
        return sources;
    }

    public long now() {
        return clock.getAsLong();
    }

    // ------------------------------------------------------------------ L1 reads

    /** The exit-mode thread: the one output at the pinned thread address carrying the pinned thread token. */
    public ResolvedOutput exitModeThread() {
        AssetId token = deployment.exitModeToken();
        return l1.outputsAt(deployment.exitPins().threadAddress()).stream()
                .filter(out -> out.quantityOf(token).equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("no exit-mode thread on L1"));
    }

    /** The live anchor: the pinned thread output whose datum is this chain's accepted v2 anchor. */
    public Optional<LiveAnchor> liveAnchor() {
        VaultPins.Anchor a = deployment.anchor();
        AssetId thread = deployment.anchorToken();
        LiveAnchor live = null;
        for (ResolvedOutput out : l1.outputsAt(deployment.anchorAddress())) {
            if (!out.quantityOf(thread).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(), a.genesisId(), a.applicationId(),
                    a.commitmentProfile(), a.formatFingerprint());
            if (datum.isPresent()) live = new LiveAnchor(out, datum.get());
        }
        return Optional.ofNullable(live);
    }

    public ChainView chain() {
        ResolvedOutput thread = exitModeThread();
        UserExits.Mode mode = UserExits.mode(thread);
        return new ChainView(thread, mode, mode.exit() ? liveAnchorIfAny() : liveAnchor());
    }

    private Optional<LiveAnchor> liveAnchorIfAny() {
        try {
            return liveAnchor();
        } catch (RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /** The validity window around now: 30 slots back, at most 600 slots or two minutes ahead (the QA tool's). */
    public Window window() {
        ExitManifest.TimeConfig time = deployment.time();
        long slot = time.msToSlot(now());
        long from = Math.max(0, slot - 30);
        long ttl = slot + Math.min(600, Math.max(1, 120_000 / time.slotLengthMs()));
        return new Window(from, ttl, time.slotToMs(from), time.slotToMs(ttl));
    }

    /** An unspent output by outpoint, or a refusal naming it. */
    ResolvedOutput output(ResolvedOutput.Outpoint outpoint, String what) {
        return l1.unspent(outpoint).orElseThrow(() -> new UserExits.Refused(what + " " + outpoint + " is not an"
                + " unspent output on L1"));
    }

    /** A pinned reference-script output; refused unless it carries the expected script. */
    ResolvedOutput reference(ResolvedOutput.Outpoint outpoint, byte[] scriptHash, String what) {
        ResolvedOutput out = output(outpoint, "the " + what + " reference script");
        boolean carries = out.referenceScript().map(script -> Arrays.equals(script.scriptHash(), scriptHash))
                .orElse(false);
        if (!carries) {
            throw new UserExits.Refused("the " + what + " reference script output " + outpoint + " does not carry"
                    + " script " + Codec.hex(scriptHash));
        }
        return out;
    }

    /** The live output of {@code shard} of {@code pins}' shard set. */
    public ResolvedOutput shard(VaultPins pins, int shard) {
        AssetId token = pins.shardToken(shard);
        return l1.outputsAt(pins.shardAddress()).stream().filter(out -> out.quantityOf(token).equals(BigInteger.ONE))
                .findFirst().orElseThrow(() -> new UserExits.Refused("shard " + shard + " of vault "
                        + pins.shardSetId().hex() + " is not on L1"));
    }

    // ------------------------------------------------------------------ funding (B1)

    /**
     * A small set of the wallet's lovelace-only, key-locked outputs (largest first) reaching the funding target: the
     * builders spend every funding input and take fee, collateral and supplements from them. Each is resolved on L1;
     * an output the wallet reports but L1 does not show unspent at the same address is skipped.
     *
     * @param requiredKey when present, only outputs whose payment key is this (a forced request's requester)
     */
    public PayoutTxBuilder.Funding funding(Wallet wallet, Optional<byte[]> requiredKey) {
        byte[] change = wallet.changeAddress();
        int type = (change[0] & 0xff) >>> 4;
        if (change.length < 29 || (type != 0 && type != 2 && type != 4 && type != 6)
                || (change[0] & 0x0f) != deployment.networkId()) {
            throw new BadRequest("the change address is not a key address of network " + deployment.networkId());
        }
        List<Cip30Utxo> candidates = wallet.utxos().stream()
                .filter(u -> u.assets().isEmpty() && !u.datumOrScript() && keyPayment(u.address())
                        .filter(key -> requiredKey.map(required -> Arrays.equals(required, key)).orElse(true))
                        .isPresent())
                .sorted(Comparator.comparing(Cip30Utxo::lovelace).reversed()).toList();
        List<ResolvedOutput> chosen = new ArrayList<>();
        BigInteger total = BigInteger.ZERO;
        for (Cip30Utxo candidate : candidates) {
            if (chosen.size() >= settings.maxFundingInputs() || total.compareTo(settings.fundingTarget()) >= 0) break;
            Optional<ResolvedOutput> resolved = l1.unspent(candidate.outpoint());
            if (resolved.isEmpty() || !resolved.get().sameAddress(candidate.address())
                    || !resolved.get().assets().isEmpty() || resolved.get().inlineDatum().isPresent()
                    || resolved.get().referenceScript().isPresent()) {
                continue;
            }
            chosen.add(resolved.get());
            total = total.add(resolved.get().lovelace());
        }
        if (chosen.isEmpty()) {
            throw new UserExits.Refused(requiredKey.map(key -> "the wallet holds no plain-ADA output (lovelace only,"
                    + " no datum) at the requester key " + Codec.hex(key) + ": a forced request is funded from the"
                    + " requester's own key; send plain ADA to an address of that key first")
                    .orElse("the wallet holds no plain-ADA output (lovelace only, no tokens, no datum) at a key"
                            + " address: send yourself plain ADA first"));
        }
        return new PayoutTxBuilder.Funding(chosen, change);
    }

    static Optional<byte[]> keyPayment(byte[] address) {
        if (address.length < 29) return Optional.empty();
        int type = (address[0] & 0xff) >>> 4;
        return type == 0 || type == 2 || type == 4 || type == 6
                ? Optional.of(Arrays.copyOfRange(address, 1, 29)) : Optional.empty();
    }

    // ------------------------------------------------------------------ shard sets (B4)

    /** The shard history the L1 API shows: the spent shard input and the ids each spend inserted. */
    ShardHistory.L1 history(byte[] vaultAddress, int shard, byte[] shardPolicy) {
        AssetId token = AssetId.of(shardPolicy, new byte[] {(byte) shard});
        return out -> {
            try {
                Optional<L1.TxIo> tx = l1.transaction(out.outpoint().txId());
                if (tx.isEmpty() || tx.get().inputs().isEmpty()) return Optional.empty();
                Optional<ResolvedOutput> previous = tx.get().inputs().stream()
                        .filter(in -> in.quantityOf(token).equals(BigInteger.ONE)).findFirst();
                if (previous.isEmpty()) return Optional.of(new ShardHistory.Creation(Optional.empty(), List.of()));
                List<Hash32> ids = l1.transactionCbor(out.outpoint().txId())
                        .flatMap(cbor -> ShardHistory.fromRedeemer(cbor, previous.get().outpoint()))
                        .orElseGet(() -> ShardHistory.fromContinuations(tx.get().outputs(), vaultAddress, shard));
                return Optional.of(new ShardHistory.Creation(previous, ids));
            } catch (RuntimeException unavailable) {
                return Optional.empty();
            }
        };
    }

    /**
     * The paid-id set of {@code shard} of {@code pins}' shard set, rebuilt from L1 history and checked against its
     * live root, starting from the last set verified for that shard when it is still on the thread. For the open
     * vault, the committed claims of a node are the fallback when L1 cannot show the history.
     */
    public ShardMirror mirror(VaultPins pins, int shard, ResolvedOutput shardInput, Nodes nodes) {
        String cacheKey = Codec.hex(pins.shardPolicyId()) + "/" + shard;
        try {
            ShardMirror mirror = ShardHistory.rebuild(shard, pins.shardPolicyId(), pins.shardAddress(), shardInput,
                    history(pins.vaultAddress(), shard, pins.shardPolicyId()), settings.shardMaxSteps(),
                    Optional.ofNullable(checkpoints.get(cacheKey)));
            checkpoints.put(cacheKey, new ShardHistory.Checkpoint(shardInput.outpoint(), mirror.ids()));
            return mirror;
        } catch (UserExits.Refused fromL1) {
            if (!pins.openVault() || !nodes.configured()) throw fromL1;
            try {
                return nodeOpenMirror(shard, shardInput, nodes);
            } catch (UserExits.Refused fromNode) {
                throw new UserExits.Refused(fromL1.getMessage() + "; and from the node's committed claims: "
                        + fromNode.getMessage());
            } catch (RuntimeException nodeUnavailable) {
                throw fromL1;
            }
        }
    }

    /** The open vault's fallback mirror: the committed claims of every lane no longer RESERVED (no escape ids). */
    private ShardMirror nodeOpenMirror(int shard, ResolvedOutput shardInput, Nodes nodes) {
        List<Hash32> paid = new ArrayList<>();
        long total = SettlementQueries.decodeCount(query(nodes, SettlementQueries.CLAIM_COUNT, new byte[0]));
        for (long i = 0; i < total; i++) {
            Hash32 id = Hash32.of(query(nodes, SettlementQueries.CLAIM_BY_SEQUENCE,
                    SettlementQueries.encodeSequence(i)));
            if ((id.bytes()[31] & 0x0f) != shard) continue;
            var view = SettlementQueries.decodeClaim(id, query(nodes, SettlementQueries.CLAIM, id.bytes()));
            if (view.isEmpty()) continue;
            boolean open = deployment.dedicated().stream().noneMatch(d -> d.pins().vaultId()
                    .equals(view.get().leaf().vaultId())) && deployment.cip113(view.get().leaf().vaultId()).isEmpty();
            if (open && view.get().status().status() != SettlementRecords.ClaimStatus.RESERVED) paid.add(id);
        }
        ShardMirror mirror = ShardMirror.of(shard, paid);
        var live = shardInput.inlineDatum().flatMap(GatewayDatums::shardDatum)
                .orElseThrow(() -> new UserExits.Refused("open shard " + shard + " has no shard datum"));
        if (!mirror.matches(live.nullifierRoot())) {
            throw new UserExits.Refused("open shard " + shard + "'s live root is not explained by the " + paid.size()
                    + " committed paid ids (a balance exit's escape nullifier is in no claim record)");
        }
        return mirror;
    }

    static byte[] query(Nodes nodes, String path, byte[] params) {
        return nodes.query(path, params).orElseThrow(() -> new UserExits.Refused("no configured node answered the"
                + " query " + path));
    }

    // ------------------------------------------------------------------ claims and lanes

    /** A claim to exit: its leaf, its vault and its committed status. */
    public record ClaimView(ClaimLeafV1 leaf, Deployment.Target target, SettlementRecords.ClaimStatus status) {
    }

    /**
     * The claim from the uploaded snapshot (its leaf is its saved proof's value, its lane the saved unit checked by
     * formula, and it reads as RESERVED: one already paid on L1 is refused by the shard set rebuilt from L1), else
     * from a saved PRESENT proof of the claim that the snapshot's claims index does not list (its vault resolved from
     * the leaf's vault id), else from a node's committed claim, its lane through the committed registry. A saved proof
     * is verified at the root in use when the transaction is built. An index-less saved leaf that does not decode or
     * names another claim falls through to the node when one is configured.
     */
    public ClaimView claimView(Hash32 claimId, Proofs proofs) {
        Optional<Snapshot> snapshot = proofs.snapshot();
        String saved = snapshot.map(s -> s.claims().get(claimId.hex())).orElse(null);
        var proof = snapshot.map(s -> s.proofs().get(Codec.hex(Codec.concat(deployment.claimPrefix(),
                claimId.bytes())))).orElse(null);
        if (saved != null) {
            if (proof == null) throw new UserExits.Refused("the snapshot holds no proof of claim " + claimId.hex());
            ClaimLeafV1 leaf = savedLeaf(proof, claimId);
            Deployment.Target target = savedTarget(saved, leaf);
            if (!leaf.claimId().equals(claimId) || !target.vaultId().equals(leaf.vaultId())) {
                throw new UserExits.Refused("the snapshot's lane of claim " + claimId.hex() + " is not its lane");
            }
            return new ClaimView(leaf, target, SettlementRecords.ClaimStatus.RESERVED);
        }
        if (proof != null && proof.path("presence").asText().equals("PRESENT")) {
            // Not in the snapshot's claims index, but its proof is saved: the leaf names its vault. A saved leaf that
            // does not decode or names another claim never hides a node's claim: with a node, the node is asked.
            UserExits.Refused unusable = null;
            ClaimLeafV1 leaf = null;
            try {
                leaf = savedLeaf(proof, claimId);
            } catch (UserExits.Refused malformed) {
                unusable = malformed;
            }
            if (leaf != null && !leaf.claimId().equals(claimId)) {
                unusable = new UserExits.Refused("the snapshot's proof of claim " + claimId.hex()
                        + " holds another claim");
            }
            if (unusable == null) {
                return new ClaimView(leaf, target(leaf.vaultId(), proofs.nodes()),
                        SettlementRecords.ClaimStatus.RESERVED);
            }
            if (!proofs.nodes().configured()) throw unusable;
            LOG.warn("{}; asking the node for the claim", unusable.getMessage());
        }
        if (!proofs.nodes().configured()) {
            throw new UserExits.Refused("the snapshot holds no reserved claim " + claimId.hex()
                    + ", and no node is configured");
        }
        var view = SettlementQueries.decodeClaim(claimId, query(proofs.nodes(), SettlementQueries.CLAIM,
                claimId.bytes())).orElseThrow(() -> new UserExits.Refused("the node has no committed claim "
                + claimId.hex()));
        return new ClaimView(view.leaf(), target(view.leaf().vaultId(), proofs.nodes()), view.status().status());
    }

    private static ClaimLeafV1 savedLeaf(JsonNode proof, Hash32 claimId) {
        try {
            return ClaimLeafV1.decode(Codec.HEX.parseHex(proof.path("valueHex").asText("")));
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the snapshot's claim leaf of " + claimId.hex() + " does not decode");
        }
    }

    private Deployment.Target savedTarget(String saved, ClaimLeafV1 leaf) {
        if (saved.startsWith("vault:")) {
            int index = Integer.parseInt(saved.substring("vault:".length()));
            return deployment.targets().stream().filter(t -> t.kind() != Deployment.VaultKind.OPEN_LANE
                    && t.index() == index).findFirst().orElseThrow(() -> new UserExits.Refused("the snapshot names"
                    + " vault " + index + ", which this deployment does not have"));
        }
        AssetId asset = Codec.unit(saved, "the snapshot's lane unit");
        return deployment.target(leaf.vaultId()).filter(t -> t.asset().equals(asset))
                .or(() -> deployment.lane(asset))
                .orElseThrow(() -> new UserExits.Refused("the snapshot's lane " + saved + " is not of this"
                        + " deployment"));
    }

    /** The most lanes found in the open vault's custody that discovery probes beyond the manifest's. */
    static final int MAX_CUSTODY_LANES = 64;

    /**
     * The distinct tokens held at the open vault's address, in unit order: the candidate lanes a lane created after
     * the manifest was exported is found by, offline too. Empty without an open vault.
     */
    public List<AssetId> custodyUnits() {
        if (deployment.open().isEmpty()) return List.of();
        TreeSet<AssetId> units = new TreeSet<>();
        for (ResolvedOutput out : l1.outputsAt(deployment.open().get().pins().address())) {
            units.addAll(out.assets().keySet());
        }
        return List.copyOf(units);
    }

    /**
     * Every vault and lane discovery probes: the manifest's, then up to {@value #MAX_CUSTODY_LANES} further lanes of
     * the tokens the open vault holds on L1 (each lane's id is its formula's, {@code laneId(domain, unit)}).
     */
    public List<Deployment.Target> targets() {
        List<Deployment.Target> out = new ArrayList<>(deployment.targets());
        int added = 0;
        for (AssetId unit : custodyUnits()) {
            if (added >= MAX_CUSTODY_LANES) break;
            Optional<Deployment.Target> lane = deployment.lane(unit);
            if (lane.isEmpty() || out.stream().anyMatch(t -> t.vaultId().equals(lane.get().vaultId()))) continue;
            out.add(lane.get());
            added++;
        }
        return out;
    }

    /**
     * The vault whose id is {@code vaultId}: a dedicated or CIP-113 vault, a lane the manifest lists, a lane of a
     * token the open vault holds on L1 (matched by the lane-id formula), or (through a node's committed registry,
     * checked by formula) any other lane of the open vault.
     */
    public Deployment.Target target(Hash32 vaultId, Nodes nodes) {
        Optional<Deployment.Target> known = deployment.target(vaultId);
        if (known.isPresent()) return known.get();
        if (deployment.open().isEmpty()) {
            throw new UserExits.Refused("vault " + vaultId.hex() + " is no vault of this deployment");
        }
        var openPins = deployment.open().get().pins();
        for (AssetId unit : custodyUnits()) {
            if (openPins.laneId(unit).equals(vaultId)) return deployment.lane(unit).orElseThrow();
        }
        byte[] answer = nodes.query(SettlementQueries.REGISTRY, vaultId.bytes()).orElseThrow(() ->
                new UserExits.Refused("vault " + vaultId.hex() + " is not listed in the manifest and no node can"
                        + " name its lane"));
        if (answer.length == 0) throw new UserExits.Refused("vault " + vaultId.hex() + " has no registry entry");
        PaymentsRecords.RegistryEntryV1 entry;
        try {
            entry = PaymentsRecords.RegistryEntryV1.decode(answer);
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the registry entry of " + vaultId.hex() + " does not decode");
        }
        var open = deployment.open().get();
        if (!entry.vaultId().equals(vaultId) || entry.asset().isAda()
                || !open.pins().laneId(entry.asset()).equals(vaultId)
                || !Arrays.equals(entry.scriptHash(), open.pins().scriptHash())) {
            throw new UserExits.Refused("vault " + vaultId.hex() + " is not a lane of this open vault");
        }
        return deployment.lane(entry.asset()).orElseThrow();
    }

    /** The target an action names: by kind and index, or by vault id, or (an open lane) by unit. */
    public Deployment.Target target(ExitAction.VaultRef ref, Nodes nodes) {
        if (ref == null || ref.kind() == null) throw new BadRequest("action.vault with its kind is required");
        return switch (ref.kind()) {
            case DEDICATED -> deployment.dedicated(requireIndex(ref)).map(d -> new Deployment.Target(
                    Deployment.VaultKind.DEDICATED, d.index(), d.pins().asset(), d.pins()))
                    .orElseThrow(() -> new BadRequest("no dedicated vault " + ref.index()));
            case CIP113 -> deployment.cip113(requireIndex(ref)).map(c -> new Deployment.Target(
                    Deployment.VaultKind.CIP113, c.index(), c.pins().asset(), c.pins()))
                    .orElseThrow(() -> new BadRequest("no CIP-113 vault " + ref.index()));
            case OPEN_LANE -> {
                if (ref.unit() == null) throw new BadRequest("an open-vault lane is named by its unit");
                AssetId asset;
                try {
                    asset = Codec.unit(ref.unit(), "action.vault.unit");
                } catch (IllegalArgumentException invalid) {
                    throw new BadRequest(invalid.getMessage());
                }
                yield deployment.lane(asset).orElseThrow(() -> new BadRequest("this deployment has no open-vault"
                        + " lane of " + ref.unit()));
            }
        };
    }

    private static int requireIndex(ExitAction.VaultRef ref) {
        if (ref.index() == null) throw new BadRequest("action.vault.index is required for a " + ref.kind() + " vault");
        return ref.index();
    }

    // ------------------------------------------------------------------ CIP-113 context

    /** The CIP-113 build context of {@code pins} from this builder's L1 view and the manifest's approved tuples. */
    ProgrammableSettlement.Cip113 cip113(Deployment.Cip113 vault) {
        VaultPins.Programmable programmable = vault.pins().programmable().orElseThrow();
        ProgrammableVaultTxAssembler.Deployment d = programmable.deployment();
        ResolvedOutput params = Cip113L1.params(l1.outputsAt(programmable.paramsAddress()), d.paramsPolicy())
                .orElseThrow(() -> new UserExits.Refused("the CIP-113 protocol-params output is not on L1"));
        ProgrammableVaultTxAssembler.LiveWiring wiring;
        try {
            wiring = ProgrammableVaultTxAssembler.LiveWiring.of(d, params, vault.tuples());
        } catch (PayoutTxBuilder.BuildException drift) {
            throw new UserExits.Refused(drift.getMessage());
        }
        ProgrammableVaultTxAssembler.L1 registry = Cip113L1.l1(l1.outputsAt(programmable.registryAddress()),
                d.registryNodePolicy(), l1::unspent);
        return new ProgrammableSettlement.Cip113(wiring, registry, Cip113L1.adapter(programmable.substandard(),
                vault.pins().asset().policyId()), hash -> l1.rewardBalance(Codec.scriptReward(hash,
                deployment.networkId())).orElse(BigInteger.ZERO));
    }

    /** The reference scripts of a CIP-113 vault transaction: {@code h}, the shard when it runs, {@code e}, the rest. */
    List<ResolvedOutput> cip113Refs(Deployment.Cip113 vault, boolean shard) {
        List<ResolvedOutput> refs = new ArrayList<>();
        refs.add(reference(vault.vaultRef(), vault.pins().vaultScriptHash(), "CIP-113 custody"));
        if (shard) refs.add(reference(vault.shardRef(), vault.pins().shardScriptHash(), "CIP-113 shard"));
        vault.delegateRef().ifPresent(ref -> refs.add(reference(ref, vault.pins().programmable().orElseThrow()
                .exitDelegateHash(), "CIP-113 exit delegate")));
        for (ResolvedOutput.Outpoint outpoint : vault.deploymentRefs()) {
            if (refs.stream().noneMatch(r -> r.outpoint().equals(outpoint))) {
                refs.add(output(outpoint, "the CIP-113 deployment reference script"));
            }
        }
        return refs;
    }

    /** {@code e}'s live reward balance, which a delegated open-vault action withdraws whole (D14). */
    BigInteger delegateRewardBalance() {
        byte[] reward = Codec.scriptReward(deployment.open().orElseThrow().pins().open().exitDelegateHash(),
                deployment.networkId());
        return l1.rewardBalance(reward).orElseThrow(() -> new UserExits.Refused("the exit delegate's reward account "
                + Codec.bech32(reward) + " is not registered on L1: every exit-mode action of the open vault"
                + " withdraws from it"));
    }

    // ------------------------------------------------------------------ build

    /** Builds {@code action} from the wallet's funds; refuses with the builders' plain reason. */
    public Built build(ExitAction action, Wallet wallet, Proofs proofs) {
        if (action == null || action.kind() == null) throw new BadRequest("action.kind is required");
        for (int attempt = 1; ; attempt++) {
            try {
                Built built = buildOnce(action, wallet, proofs);
                return built.withInputTxs(inputTxs(built.cbor(), wallet));
            } catch (PayoutTxBuilder.BuildException refused) {
                // An input or reference (above all the live anchor) can be spent between this read and evaluation.
                if (attempt < STALE_READ_ATTEMPTS && String.valueOf(refused.getMessage()).contains("UTXO not found")) {
                    LOG.info("an input was spent since it was read; rebuilding ({} of {})", attempt + 1,
                            STALE_READ_ATTEMPTS);
                    sleep(STALE_READ_BACKOFF_MS);
                    continue;
                }
                throw refused;
            }
        }
    }

    private Built buildOnce(ExitAction action, Wallet wallet, Proofs proofs) {
        return switch (action.kind()) {
            case EXIT_CLAIM -> exitClaim(action, wallet, proofs);
            case BALANCE_EXIT -> balanceExit(action, wallet, proofs);
            case REFUND_RELEASED -> refundReleased(action, wallet, proofs);
            case REFUND_UNCREDITED, REFUND_ABSENT -> refundExitMode(action, wallet, proofs);
            case ACCEPT_PROVED -> acceptProved(action, wallet, proofs);
            case CONSOLIDATE -> consolidate(action, wallet);
            case ENTER_EXIT_MODE -> enterExitMode(action, wallet, proofs);
            case FORCED_WITHDRAW -> forcedWithdraw(action, wallet, proofs);
            case FORCED_RELEASE -> forcedRelease(action, wallet);
            case FORCED_BURN -> forcedBurn(action, wallet, proofs);
        };
    }

    /**
     * The CBOR of each distinct transaction that created a body input of {@code cbor} not among the wallet's UTxOs,
     * ordered by tx id, as the L1 API's {@code txs/{h}/cbor} serves them ({@link SourceTxs}). A transaction the API does
     * not serve is left out: the page then warns that it could not verify that input, and the user decides.
     */
    List<byte[]> inputTxs(byte[] cbor, Wallet wallet) {
        Set<ResolvedOutput.Outpoint> own = new HashSet<>();
        wallet.utxos().forEach(utxo -> own.add(utxo.outpoint()));
        Transaction tx;
        try {
            CborBounds.requireWithinInputSize(cbor);
            tx = Transaction.deserialize(cbor);
        } catch (Exception undecodable) {
            throw new IllegalStateException("the built transaction does not decode", undecodable);
        }
        TreeMap<Hash32, ResolvedOutput.Outpoint> sources = new TreeMap<>();
        for (TransactionInput input : tx.getBody().getInputs()) {
            var outpoint = new ResolvedOutput.Outpoint(Hash32.ofHex(input.getTransactionId().toLowerCase(Locale.ROOT)),
                    input.getIndex());
            if (!own.contains(outpoint)) sources.putIfAbsent(outpoint.txId(), outpoint);
        }
        List<byte[]> served = new ArrayList<>();
        sources.forEach((txId, outpoint) -> this.sources.of(txId).ifPresentOrElse(served::add, () ->
                LOG.debug("the L1 API does not serve txs/{}/cbor (input {}); the page will warn", txId.hex(),
                        Codec.outpoint(outpoint))));
        return served;
    }

    /** The checked proofs under the root in use, or a refusal naming why no source covers it. */
    private StateProof.Source proofsAt(ChainView chain, Proofs proofs) {
        long height = chain.height();
        byte[] root = chain.root();
        if (!proofs.covers(height, root)) throw new UserExits.Refused(proofs.uncovered(height, root));
        return proofs.at(height, root);
    }

    private Built exitClaim(ExitAction action, Wallet wallet, Proofs proofs) {
        Hash32 claimId = hash32(action.claimId(), "action.claimId");
        ClaimView view = claimView(claimId, proofs);
        ChainView chain = chain();
        StateProof.Source source = proofsAt(chain, proofs);
        ResolvedOutput reference = chain.exit() ? chain.thread() : chain.anchor().orElseThrow().output();
        long anchorHeight = chain.height();
        Deployment.Target target = view.target();
        VaultPins pins = target.pins();
        int shard = claimId.bytes()[31] & 0x0f;
        ResolvedOutput shardInput = shard(pins, shard);
        List<ResolvedOutput> custody = l1.outputsAt(pins.vaultAddress()).stream()
                .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
        List<ResolvedOutput> refs = switch (target.kind()) {
            case DEDICATED -> dedicatedRefs(target.index(), true);
            case OPEN_LANE -> openRefs(true, true, false);
            case CIP113 -> cip113Refs(deployment.cip113(target.index()).orElseThrow(), true);
        };
        Window w = window();
        PayoutTxBuilder.Context context = new PayoutTxBuilder.Context(pins, custody, shardInput, reference,
                chain.thread(), refs, funding(wallet, Optional.empty()), w.validFrom(), w.ttl(), l1.protocolParams(),
                Math.max(1, custody.size()));
        boolean reserved = view.status() == SettlementRecords.ClaimStatus.RESERVED;
        ShardMirror mirror = reserved ? mirror(pins, shard, shardInput, proofs.nodes()) : ShardMirror.of(shard,
                List.of());
        TransactionEvaluator evaluator = l1.evaluator();
        PayoutTxBuilder.Built built = switch (target.kind()) {
            case DEDICATED -> DedicatedUserExits.exitClaim(context, view.leaf(), view.status(), anchorHeight, source,
                    mirror, w.validFromMs(), evaluator);
            case OPEN_LANE -> UserExits.exitClaim(context, view.leaf(), view.status(), anchorHeight, source, mirror,
                    w.validFromMs(), evaluator);
            case CIP113 -> ProgrammableUserExits.exitClaim(context, cip113(deployment.cip113(target.index())
                    .orElseThrow()), view.leaf(), view.status(), anchorHeight, source, mirror, w.validFromMs(),
                    evaluator);
        };
        Expected expected = claimPayout(view.leaf());
        ObjectNode summary = summary(action, chain, target);
        summary.put("claimId", claimId.hex());
        return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.of(expected), summary);
    }

    /** The payout a claim's leaf proves: its value and vault lovelace to its recipient. */
    static Expected claimPayout(ClaimLeafV1 leaf) {
        BigInteger lovelace = leaf.vaultLovelace();
        Map<AssetId, BigInteger> assets = new TreeMap<>();
        for (var entry : leaf.value().entries().entrySet()) {
            if (entry.getKey().isAda()) lovelace = lovelace.add(entry.getValue());
            else assets.merge(entry.getKey(), entry.getValue(), BigInteger::add);
        }
        return new Expected(leaf.recipient(), lovelace, assets);
    }

    private Built balanceExit(ExitAction action, Wallet wallet, Proofs proofs) {
        Deployment.Target target = target(action.vault(), proofs.nodes());
        byte[] holder = hex(action.holderAccountId(), 28, 28, "action.holderAccountId");
        byte[] signer = hex(action.signerKeyHash(), 28, 28, "action.signerKeyHash");
        byte[] recipient = hex(action.recipient(), 29, 128, "action.recipient");
        ChainView chain = chain();
        if (!chain.exit()) {
            throw new UserExits.Refused("balance-exit runs only after the domain entered exit mode, and the exit-mode"
                    + " thread is NORMAL: withdraw, or exit-claim a matured reserved claim, instead");
        }
        StateProof.Source frozen = proofsAt(chain, proofs);
        byte[] exitKey = Codec.concat(deployment.exitPrefix(), target.vaultId().bytes(), holder);
        Optional<ExitLeafV1> leaf = frozen.inclusion(exitKey).flatMap(p -> {
            try {
                return Optional.of(ExitLeafV1.decode(p.value()));
            } catch (RuntimeException malformed) {
                return Optional.empty();
            }
        });
        VaultPins pins = target.pins();
        Window w = window();
        PayoutTxBuilder.Funding funding = funding(wallet, Optional.empty());
        TransactionEvaluator evaluator = l1.evaluator();
        ProtocolParams pp = l1.protocolParams();
        Transaction tx;
        byte[] cbor;
        Hash32 txId;
        BigInteger fee;
        switch (target.kind()) {
            case DEDICATED -> {
                int shard = DedicatedUserExits.balanceExitShard(pins, holder);
                ResolvedOutput shardInput = shard(pins, shard);
                List<ResolvedOutput> custody = l1.outputsAt(pins.vaultAddress()).stream()
                        .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
                var context = new PayoutTxBuilder.Context(pins, custody, shardInput, chain.thread(), chain.thread(),
                        dedicatedRefs(target.index(), true), funding, w.validFrom(), w.ttl(), pp,
                        Math.max(1, custody.size()));
                var built = DedicatedUserExits.balanceExit(context, deployment.exitPrefix(), holder, signer,
                        recipient, mirror(pins, shard, shardInput, proofs.nodes()), frozen, evaluator);
                tx = built.transaction();
                cbor = built.cbor();
                txId = built.txId();
                fee = built.fee();
            }
            case OPEN_LANE -> {
                var open = deployment.open().orElseThrow();
                int shard = UserExits.balanceExitShard(open.pins(), target.asset(), holder);
                ResolvedOutput shardInput = shard(pins, shard);
                var context = new OpenVaultTxBuilder.Context(open.pins(), chain.thread(), Optional.empty(),
                        openRefs(true, true, true), funding, w.validFrom(), w.ttl(), pp, delegateRewardBalance());
                List<ResolvedOutput> custody = l1.outputsAt(open.pins().address());
                var built = UserExits.balanceExit(context, target.asset(), holder, signer, recipient, custody,
                        shardInput, mirror(pins, shard, shardInput, proofs.nodes()), frozen,
                        Math.max(1, custody.size()), evaluator);
                tx = built.transaction();
                cbor = built.cbor();
                txId = built.txId();
                fee = built.fee();
            }
            case CIP113 -> {
                var vault = deployment.cip113(target.index()).orElseThrow();
                int shard = ProgrammableUserExits.balanceExitShard(pins, holder);
                ResolvedOutput shardInput = shard(pins, shard);
                List<ResolvedOutput> custody = l1.outputsAt(pins.vaultAddress()).stream()
                        .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
                var context = new PayoutTxBuilder.Context(pins, custody, shardInput, chain.thread(), chain.thread(),
                        cip113Refs(vault, true), funding, w.validFrom(), w.ttl(), pp, Math.max(1, custody.size()));
                var built = ProgrammableUserExits.balanceExit(context, cip113(vault), deployment.exitPrefix(), holder,
                        signer, recipient, mirror(pins, shard, shardInput, proofs.nodes()), frozen, evaluator);
                tx = built.transaction();
                cbor = built.cbor();
                txId = built.txId();
                fee = built.fee();
            }
            default -> throw new IllegalStateException();
        }
        ExitLeafV1 proved = leaf.orElseThrow(() -> new IllegalStateException("built a balance exit without its leaf"));
        Map<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace = proved.vaultLovelace();
        if (target.asset().isAda()) lovelace = lovelace.add(proved.amount());
        else if (proved.amount().signum() > 0) assets.put(target.asset(), proved.amount());
        ObjectNode summary = summary(action, chain, target);
        summary.put("holderAccountId", Codec.hex(holder));
        return result(tx, cbor, txId, fee, Optional.of(new Expected(recipient, lovelace, assets)), summary);
    }

    private Built refundReleased(ExitAction action, Wallet wallet, Proofs proofs) {
        var open = deployment.open().orElseThrow(() -> new UserExits.Refused("this deployment has no open vault:"
                + " only an open-vault deposit is released"));
        ResolvedOutput deposit = output(outpoint(action.outpoint(), "action.outpoint"), "the deposit");
        ChainView chain = chain();
        if (chain.exit()) {
            throw new UserExits.Refused("the domain is in exit mode: a held deposit leaves by refund-uncredited or"
                    + " refund-absent instead");
        }
        StateProof.Source source = proofsAt(chain, proofs);
        Window w = window();
        var context = new OpenVaultTxBuilder.Context(open.pins(), chain.thread(),
                Optional.of(chain.anchor().orElseThrow().output()), openRefs(true, false, false),
                funding(wallet, Optional.empty()), w.validFrom(), w.ttl(), l1.protocolParams(), BigInteger.ZERO);
        var built = OpenVaultTxBuilder.refundReleased(context, deposit, source, l1.evaluator());
        return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.of(refund(deposit,
                OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow()).refundAddress())),
                summary(action, chain, null).put("outpoint", Codec.outpoint(deposit.outpoint())));
    }

    private Built refundExitMode(ExitAction action, Wallet wallet, Proofs proofs) {
        boolean absent = action.kind() == ExitAction.Kind.REFUND_ABSENT;
        ResolvedOutput deposit = output(outpoint(action.outpoint(), "action.outpoint"), "the deposit");
        ChainView chain = chain();
        if (!chain.exit()) {
            throw new UserExits.Refused((absent ? "refund-absent" : "refund-uncredited") + " runs only after the"
                    + " domain entered exit mode, and the exit-mode thread is NORMAL: a released deposit leaves"
                    + " through refund-released instead");
        }
        if (deposit.inlineDatum().isEmpty()) throw new UserExits.Refused("the output has no inline datum");
        StateProof.Source frozen = proofsAt(chain, proofs);
        long height = chain.height();
        byte[] root = chain.root();
        Window w = window();
        PayoutTxBuilder.Funding funding = funding(wallet, Optional.empty());
        TransactionEvaluator evaluator = l1.evaluator();
        ProtocolParams pp = l1.protocolParams();
        DepositVault target = depositVault(deposit);
        ObjectNode summary = summary(action, chain, null).put("outpoint", Codec.outpoint(deposit.outpoint()))
                .put("vaultKind", target.kind().name());
        switch (target.kind()) {
            case DEDICATED -> {
                VaultPins pins = deployment.dedicated(target.index()).orElseThrow().pins();
                var context = new AcceptTxBuilder.Context(pins, null, chain.thread(),
                        dedicatedRefs(target.index(), false), funding, w.validFrom(), w.ttl(), pp);
                var built = absent ? DedicatedUserExits.refundAbsent(context, deposit, proofs.absence(height, root,
                        DedicatedUserExits.depositKey(pins, deposit)), evaluator)
                        : DedicatedUserExits.refundUncredited(context, deposit, frozen, evaluator);
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.of(refund(
                        deposit, OpenVaultTxBuilder.refundPins(deposit.inlineDatum().get()).refundAddress())),
                        summary);
            }
            case OPEN_LANE -> {
                var open = deployment.open().orElseThrow();
                var context = new OpenVaultTxBuilder.Context(open.pins(), chain.thread(), Optional.empty(),
                        openRefs(true, false, true), funding, w.validFrom(), w.ttl(), pp, delegateRewardBalance());
                var built = absent ? UserExits.refundAbsent(context, deposit, proofs.absence(height, root,
                        OpenVaultTxBuilder.depositKey(open.pins(), deposit)), evaluator)
                        : UserExits.refundUncredited(context, deposit, frozen, evaluator);
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.of(refund(
                        deposit, OpenVaultTxBuilder.refundPins(deposit.inlineDatum().get()).refundAddress())),
                        summary);
            }
            case CIP113 -> {
                var vault = deployment.cip113(target.index()).orElseThrow();
                VaultPins pins = vault.pins();
                var context = new AcceptTxBuilder.Context(pins, null, chain.thread(), cip113Refs(vault, false),
                        funding, w.validFrom(), w.ttl(), pp);
                var built = absent ? ProgrammableUserExits.refundAbsent(context, cip113(vault), deposit,
                        proofs.absence(height, root, ProgrammableUserExits.depositKey(pins, deposit)), evaluator)
                        : ProgrammableUserExits.refundUncredited(context, cip113(vault), deposit, frozen, evaluator);
                var datum = ProgrammableDepositDatumV1.depositShaped(deposit.inlineDatum().get(),
                        pins.programmable().orElseThrow().deployment().plbHash(), deployment.networkId())
                        .orElseThrow();
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.of(refund(
                        deposit, datum.refundAddress())), summary);
            }
            default -> throw new IllegalStateException();
        }
    }

    /** The vault whose exact address holds {@code deposit}: its kind and (dedicated, CIP-113) index. */
    record DepositVault(Deployment.VaultKind kind, int index) {
    }

    DepositVault depositVault(ResolvedOutput deposit) {
        for (Deployment.Dedicated d : deployment.dedicated()) {
            if (deposit.sameAddress(d.pins().vaultAddress())) {
                return new DepositVault(Deployment.VaultKind.DEDICATED, d.index());
            }
        }
        for (Deployment.Cip113 c : deployment.cip113()) {
            if (deposit.sameAddress(c.pins().vaultAddress())) {
                return new DepositVault(Deployment.VaultKind.CIP113, c.index());
            }
        }
        if (deployment.open().isPresent() && deposit.sameAddress(deployment.open().get().pins().address())) {
            return new DepositVault(Deployment.VaultKind.OPEN_LANE, -1);
        }
        throw new UserExits.Refused("output " + deposit.outpoint() + " is at no vault of this deployment");
    }

    private static Expected refund(ResolvedOutput deposit, byte[] refundAddress) {
        return new Expected(refundAddress, deposit.lovelace(), deposit.assets());
    }

    private Built acceptProved(ExitAction action, Wallet wallet, Proofs proofs) {
        Deployment.Target target = target(action.vault(), proofs.nodes());
        VaultPins pins = target.pins();
        ChainView chain = chain();
        StateProof.Source source = proofsAt(chain, proofs);
        List<ResolvedOutput> credited = credited(target, source, AcceptTxBuilder.MAX_PROVED);
        if (credited.isEmpty()) {
            throw new UserExits.Refused("no outstanding deposit of " + Codec.unit(target.asset()) + " has a CREDITED"
                    + " record this proof source can prove");
        }
        Window w = window();
        List<ResolvedOutput> refs = switch (target.kind()) {
            case DEDICATED -> dedicatedRefs(target.index(), false).subList(0, 1);
            case OPEN_LANE -> openRefs(true, false, false);
            case CIP113 -> cip113Refs(deployment.cip113(target.index()).orElseThrow(), false);
        };
        var context = new AcceptTxBuilder.Context(pins, chain.exit() ? null : chain.anchor().orElseThrow().output(),
                chain.thread(), refs, funding(wallet, Optional.empty()), w.validFrom(), w.ttl(), l1.protocolParams());
        TransactionEvaluator evaluator = l1.evaluator();
        AcceptTxBuilder.Built built = null;
        int size = credited.size();
        while (built == null) {
            List<ResolvedOutput> batch = credited.subList(0, size);
            try {
                built = switch (target.kind()) {
                    case DEDICATED -> DedicatedUserExits.acceptProved(context, batch, source, evaluator);
                    case OPEN_LANE -> UserExits.acceptProved(context, batch, source, evaluator);
                    case CIP113 -> ProgrammableUserExits.acceptProved(context, cip113(deployment.cip113(
                            target.index()).orElseThrow()), batch, source, evaluator);
                };
            } catch (PayoutTxBuilder.LimitExceeded | PayoutTxBuilder.FundingShort tooLarge) {
                if (size == 1) throw tooLarge;
                size = size / 2;
            }
        }
        ObjectNode summary = summary(action, chain, target);
        summary.put("deposits", size);
        return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.empty(), summary);
    }

    /** Up to {@code limit} unaccepted deposits of {@code target} whose records {@code source} proves CREDITED. */
    List<ResolvedOutput> credited(Deployment.Target target, StateProof.Source source, int limit) {
        return credited(target, source, limit, l1.outputsAt(target.pins().vaultAddress()));
    }

    /** As {@link #credited(Deployment.Target, StateProof.Source, int)}, over the vault's outputs already read. */
    List<ResolvedOutput> credited(Deployment.Target target, StateProof.Source source, int limit,
                                  List<ResolvedOutput> outputs) {
        List<ResolvedOutput> credited = new ArrayList<>();
        for (ResolvedOutput out : outputs) {
            if (credited.size() >= limit) break;
            Optional<byte[]> key = depositRecordKey(target, out);
            if (key.isEmpty()) continue;
            boolean isCredited = source.inclusion(key.get()).map(proof -> {
                try {
                    return DepositRecordV1.decode(proof.value()).status() == DepositRecordV1.Status.CREDITED;
                } catch (RuntimeException malformed) {
                    return false;
                }
            }).orElse(false);
            if (isCredited) credited.add(out);
        }
        return credited;
    }

    /** The record key of {@code out} when it is an unaccepted deposit {@code Accept} can take into custody. */
    Optional<byte[]> depositRecordKey(Deployment.Target target, ResolvedOutput out) {
        VaultPins pins = target.pins();
        if (target.kind() == Deployment.VaultKind.CIP113) {
            return ProgrammableSettlement.depositId(pins, out).map(id -> Codec.concat(pins.depositKeyPrefix(),
                    id.bytes()));
        }
        if (!AcceptTxBuilder.depositShaped(out, pins)) return Optional.empty();
        return Optional.of(AcceptTxBuilder.depositKey(pins, AcceptTxBuilder.depositId(pins, out.outpoint())));
    }

    private Built consolidate(ExitAction action, Wallet wallet) {
        Deployment.Target target = target(action.vault(), Nodes.NONE);
        int maxInputs = action.maxInputs() == null ? 8 : action.maxInputs();
        if (maxInputs < 2 || maxInputs > 64) throw new BadRequest("action.maxInputs is 2 to 64");
        ChainView chain = chain();
        VaultPins pins = target.pins();
        Window w = window();
        PayoutTxBuilder.Funding funding = funding(wallet, Optional.empty());
        TransactionEvaluator evaluator = l1.evaluator();
        ProtocolParams pp = l1.protocolParams();
        List<ResolvedOutput> outputs = l1.outputsAt(pins.vaultAddress());
        ObjectNode summary = summary(action, chain, target);
        switch (target.kind()) {
            case DEDICATED -> {
                var context = new AcceptTxBuilder.Context(pins, null, chain.thread(),
                        dedicatedRefs(target.index(), false).subList(0, 1), funding, w.validFrom(), w.ttl(), pp);
                var built = DedicatedUserExits.consolidate(context, outputs, maxInputs, evaluator);
                summary.put("merged", built.deposits().size());
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.empty(), summary);
            }
            case OPEN_LANE -> {
                var open = deployment.open().orElseThrow();
                var context = new OpenVaultTxBuilder.Context(open.pins(), chain.thread(), Optional.empty(),
                        openRefs(true, false, true), funding, w.validFrom(), w.ttl(), pp, delegateRewardBalance());
                var built = UserExits.consolidate(context, target.asset(), outputs, maxInputs, evaluator);
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.empty(), summary);
            }
            case CIP113 -> {
                var vault = deployment.cip113(target.index()).orElseThrow();
                var context = new AcceptTxBuilder.Context(pins, null, chain.thread(), cip113Refs(vault, false),
                        funding, w.validFrom(), w.ttl(), pp);
                List<ResolvedOutput> fragments = outputs.stream().filter(out -> PayoutTxBuilder.accepted(out, pins))
                        .sorted(Comparator.comparing((ResolvedOutput out) -> out.quantityOf(pins.asset()))
                                .thenComparing(ResolvedOutput::lovelace).thenComparing(ResolvedOutput::outpoint))
                        .limit(maxInputs).toList();
                var built = ProgrammableUserExits.consolidate(context, cip113(vault), fragments, evaluator);
                summary.put("merged", built.deposits().size());
                return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.empty(), summary);
            }
            default -> throw new IllegalStateException();
        }
    }

    private Built enterExitMode(ExitAction action, Wallet wallet, Proofs proofs) {
        String trigger = action.trigger() == null ? "" : action.trigger();
        EnterExitMode.Pins pins = deployment.exitPins();
        ChainView chain = chain();
        if (chain.exit()) throw new UserExits.Refused("the domain is already in exit mode");
        LiveAnchor live = chain.anchor().orElseThrow(() -> new UserExits.Refused("no live anchor of this chain on"
                + " L1"));
        long height = live.anchored().height();
        byte[] root = live.anchored().stateRoot().bytes();
        EnterExitMode.Trigger chosen = switch (trigger) {
            case "stale" -> new EnterExitMode.StaleAnchor();
            case "paused" -> {
                if (!proofs.covers(height, root)) throw new UserExits.Refused(proofs.uncovered(height, root));
                yield new EnterExitMode.ProlongedPause(proofs.at(height, root).inclusion(pins.domainStatusKey()));
            }
            case "censored" -> {
                ResolvedOutput request = output(outpoint(action.request(), "action.request"), "the request");
                Hash32 requestId = EnterExitMode.requestId(pins, request);
                if (!proofs.covers(height, root)) throw new UserExits.Refused(proofs.uncovered(height, root));
                yield new EnterExitMode.CensoredRequest(request, proofs.absence(height, root,
                        pins.forcedKey(requestId)));
            }
            default -> throw new BadRequest("action.trigger is stale, censored or paused");
        };
        Window w = window();
        List<ResolvedOutput> refs = deployment.exitModeRef().map(ref -> List.of(reference(ref,
                pins.exitScriptHash(), "exit-mode thread"))).orElse(List.of());
        var context = new EnterExitMode.Context(pins, chain.thread(), live.output(), refs.isEmpty()
                ? deployment.scripts().exitMode() : Optional.empty(), refs, funding(wallet, Optional.empty()),
                w.validFrom(), w.ttl(), w.validFromMs(), l1.protocolParams());
        var built = EnterExitMode.build(context, chosen, l1.evaluator());
        ObjectNode summary = summary(action, chain, null);
        summary.put("trigger", trigger);
        summary.put("frozenHeight", built.frozen().frozenHeight());
        summary.put("frozenRoot", built.frozen().frozenRoot().hex());
        summary.put("frozenAtMs", built.frozen().frozenAtMs());
        return result(built.transaction(), built.cbor(), built.txId(), built.fee(), Optional.empty(), summary);
    }

    private ForcedRequests.Context forcedContext(PayoutTxBuilder.Funding funding) {
        Window w = window();
        List<ResolvedOutput> refs = deployment.inboxRef().map(ref -> List.of(reference(ref,
                deployment.forcedPins().inboxPolicyId(), "forced inbox"))).orElse(List.of());
        return new ForcedRequests.Context(deployment.forcedPins(), refs.isEmpty() ? deployment.scripts().inbox()
                : Optional.empty(), refs, funding, w.validFrom(), w.ttl(), w.validFromMs(), w.ttlMs(),
                l1.protocolParams());
    }

    private byte[] requester(ExitAction action, Wallet wallet) {
        if (action.requesterKeyHash() != null) return hex(action.requesterKeyHash(), 28, 28, "action.requesterKeyHash");
        return keyPayment(wallet.changeAddress()).orElseThrow(() -> new BadRequest("action.requesterKeyHash is"
                + " required: the change address has no payment key"));
    }

    private Built forcedWithdraw(ExitAction action, Wallet wallet, Proofs proofs) {
        byte[] account = hex(action.accountId(), 28, 28, "action.accountId");
        Deployment.Target target = action.vaultId() != null ? target(hash32(action.vaultId(), "action.vaultId"),
                proofs.nodes()) : target(action.vault(), proofs.nodes());
        Optional<BigInteger> amount;
        if ("ALL".equals(action.amount())) {
            amount = Optional.empty();
        } else if (action.amount() != null && action.amount().matches("[1-9][0-9]{0,19}")) {
            amount = Optional.of(new BigInteger(action.amount()));
        } else {
            throw new BadRequest("action.amount is a positive decimal or ALL");
        }
        byte[] requester = requester(action, wallet);
        byte[] payTo = action.recipient() == null ? wallet.changeAddress() : hex(action.recipient(), 29, 128,
                "action.recipient");
        ChainView chain = chain();
        if (chain.exit()) {
            throw new UserExits.Refused("the domain is in exit mode: forced requests are no longer processed; leave"
                    + " by balance-exit or exit-claim instead");
        }
        var minted = ForcedRequests.mint(forcedContext(funding(wallet, Optional.of(requester))),
                ForcedRequests.Request.withdrawal(account, target.vaultId(), amount, payTo, requester),
                l1.evaluator());
        ObjectNode summary = summary(action, chain, target);
        summary.put("requestId", minted.requestId().hex());
        summary.put("lockedLovelace", minted.request().lovelace().toString());
        return result(minted.transaction(), minted.cbor(), minted.txId(), minted.fee(), Optional.empty(), summary);
    }

    private Built forcedRelease(ExitAction action, Wallet wallet) {
        var open = deployment.open().orElseThrow(() -> new UserExits.Refused("this deployment has no open vault"));
        Hash32 depositId = hash32(action.depositId(), "action.depositId");
        ResolvedOutput deposit = l1.outputsAt(open.pins().address()).stream().filter(out -> {
            try {
                return out.inlineDatum().isPresent() && OpenVaultTxBuilder.depositId(open.pins(), out)
                        .equals(depositId);
            } catch (RuntimeException notADeposit) {
                return false;
            }
        }).findFirst().orElseThrow(() -> new UserExits.Refused("deposit " + depositId.hex() + " is not at the open"
                + " vault on L1"));
        byte[] beneficiary;
        try {
            beneficiary = DepositDatumV1.decode(deposit.inlineDatum().orElseThrow()).beneficiaryAccount();
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the deposit has no well-formed deposit datum");
        }
        if (action.accountId() != null && !Arrays.equals(hex(action.accountId(), 28, 28, "action.accountId"),
                beneficiary)) {
            throw new UserExits.Refused("deposit " + depositId.hex() + "'s beneficiary is account "
                    + Codec.hex(beneficiary) + ", not " + action.accountId());
        }
        byte[] requester = requester(action, wallet);
        ChainView chain = chain();
        if (chain.exit()) {
            throw new UserExits.Refused("the domain is in exit mode: a held deposit leaves by refund-uncredited or"
                    + " refund-absent instead");
        }
        var minted = ForcedRequests.mint(forcedContext(funding(wallet, Optional.of(requester))),
                ForcedRequests.Request.release(deployment.forcedPins(), beneficiary, depositId, requester),
                l1.evaluator());
        ObjectNode summary = summary(action, chain, null);
        summary.put("requestId", minted.requestId().hex());
        summary.put("depositId", depositId.hex());
        summary.put("lockedLovelace", minted.request().lovelace().toString());
        return result(minted.transaction(), minted.cbor(), minted.txId(), minted.fee(), Optional.empty(), summary);
    }

    private Built forcedBurn(ExitAction action, Wallet wallet, Proofs proofs) {
        Hash32 requestId = hash32(action.requestId(), "action.requestId");
        ForcedRequests.Pins pins = deployment.forcedPins();
        AssetId token = AssetId.of(pins.inboxPolicyId(), requestId.bytes());
        ResolvedOutput request = l1.outputsAt(pins.inboxAddress()).stream()
                .filter(out -> out.quantityOf(token).equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("request " + requestId.hex() + " is not at the inbox: it was"
                        + " burned, or never minted"));
        byte[] requester = request.inlineDatum().flatMap(ForcedWithdrawalDatumV1::decode)
                .orElseThrow(() -> new UserExits.Refused("the request's datum is malformed")).requesterKeyHash();
        ChainView chain = chain();
        ForcedRequests.BurnPath path;
        if (chain.exit()) {
            path = new ForcedRequests.InExitMode(chain.thread());
        } else {
            LiveAnchor live = chain.anchor().orElseThrow(() -> new UserExits.Refused("no live anchor of this chain"
                    + " on L1"));
            path = new ForcedRequests.Recorded(live.output(), proofsAt(chain, proofs));
        }
        var burned = ForcedRequests.burn(forcedContext(funding(wallet, Optional.empty())), List.of(request), path,
                l1.evaluator());
        TreeMap<AssetId, BigInteger> carried = new TreeMap<>();
        request.assets().forEach((asset, quantity) -> {
            if (!Arrays.equals(asset.policyId(), pins.inboxPolicyId())) carried.put(asset, quantity);
        });
        ObjectNode summary = summary(action, chain, null);
        summary.put("requestId", requestId.hex());
        summary.put("path", chain.exit() ? "EXIT_MODE" : "RECORDED");
        return result(burned.transaction(), burned.cbor(), burned.txId(), burned.fee(), Optional.of(new Expected(
                pins.keyAddress(requester), burned.refund(), carried)), summary);
    }

    // ------------------------------------------------------------------ helpers

    private List<ResolvedOutput> dedicatedRefs(int index, boolean shard) {
        Deployment.Dedicated d = deployment.dedicated(index).orElseThrow();
        List<ResolvedOutput> refs = new ArrayList<>();
        refs.add(reference(d.vaultRef(), d.pins().vaultScriptHash(), "vault " + index));
        if (shard) refs.add(reference(d.shardRef(), d.pins().shardScriptHash(), "shard of vault " + index));
        return refs;
    }

    private List<ResolvedOutput> openRefs(boolean vault, boolean shard, boolean delegate) {
        var open = deployment.open().orElseThrow();
        List<ResolvedOutput> refs = new ArrayList<>();
        if (vault) refs.add(reference(open.vaultRef(), open.pins().scriptHash(), "open vault"));
        if (delegate) refs.add(reference(open.delegateRef(), open.pins().open().exitDelegateHash(),
                "open-vault exit delegate"));
        if (shard) refs.add(reference(open.shardRef(), open.pins().shardScriptHash(), "open-vault shard"));
        return refs;
    }

    private ObjectNode summary(ExitAction action, ChainView chain, Deployment.Target target) {
        ObjectNode summary = JSON.createObjectNode();
        summary.put("kind", action.kind().name());
        summary.put("mode", chain.exit() ? "EXIT" : "NORMAL");
        summary.put("height", chain.exit() ? chain.mode().frozenHeight()
                : chain.anchor().map(a -> a.anchored().height()).orElse(0L));
        if (target != null) summary.set("vault", JSON.valueToTree(ExitAction.VaultRef.of(target)));
        return summary;
    }

    /** The response of a build; the payout is checked to be in the transaction (a self-check, never a trust). */
    private Built result(Transaction tx, byte[] cbor, Hash32 txId, BigInteger fee, Optional<Expected> expected,
                         ObjectNode summary) {
        expected.ifPresent(e -> {
            boolean paid = tx.getBody().getOutputs().stream().anyMatch(out -> pays(out, e));
            if (!paid) throw new IllegalStateException("the built transaction does not make the proved payout");
        });
        List<byte[]> signers = tx.getBody().getRequiredSigners() == null ? List.of()
                : tx.getBody().getRequiredSigners().stream().map(byte[]::clone).toList();
        Long ttl = tx.getBody().getTtl() == 0 ? null : tx.getBody().getTtl();
        long from = tx.getBody().getValidityStartInterval();
        return new Built(cbor, txId, fee, from, ttl == null ? 0 : ttl, signers, expected, summary, List.of());
    }

    static boolean pays(TransactionOutput out, Expected expected) {
        if (!Arrays.equals(addressBytes(out), expected.payTo())) return false;
        if (out.getValue().getCoin().compareTo(expected.lovelace()) < 0) return false;
        Map<AssetId, BigInteger> assets = assets(out);
        return expected.assets().entrySet().stream().allMatch(entry -> assets.getOrDefault(entry.getKey(),
                BigInteger.ZERO).compareTo(entry.getValue()) >= 0);
    }

    static byte[] addressBytes(TransactionOutput out) {
        return new com.bloxbean.cardano.client.address.Address(out.getAddress()).getBytes();
    }

    static Map<AssetId, BigInteger> assets(TransactionOutput out) {
        Map<AssetId, BigInteger> assets = new TreeMap<>();
        if (out.getValue().getMultiAssets() == null) return assets;
        for (var multi : out.getValue().getMultiAssets()) {
            for (var token : multi.getAssets()) {
                assets.merge(AssetId.of(Codec.HEX.parseHex(multi.getPolicyId()), token.getNameAsBytes()),
                        token.getValue(), BigInteger::add);
            }
        }
        return assets;
    }

    static Hash32 hash32(String value, String what) {
        try {
            return Codec.hash32(value, what);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest(invalid.getMessage());
        }
    }

    static byte[] hex(String value, int min, int max, String what) {
        try {
            return Codec.hex(value, min, max, what);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest(invalid.getMessage());
        }
    }

    static ResolvedOutput.Outpoint outpoint(String value, String what) {
        try {
            return Codec.outpoint(value, what);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest(invalid.getMessage());
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
