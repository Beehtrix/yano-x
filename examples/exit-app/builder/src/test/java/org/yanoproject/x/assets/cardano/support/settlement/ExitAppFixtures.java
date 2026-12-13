package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import org.julclang.clientlib.JulcScriptAdapter;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.Cip113Wiring;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The exit app's window onto the support module's test worlds ({@link PayoutWorld}, {@link OpenVaultWorld},
 * {@link ProgrammableWorld}): the
 * compiled validators applied with real parameters, the anchored state trie and its proofs, and the julc phase-2
 * evaluator. The exit app's end-to-end build tests reuse these fixtures instead of inventing proof values.
 */
public final class ExitAppFixtures {
    public static final long NOW_MS = PayoutWorld.NOW_MS;
    public static final long NOW_SLOT = PayoutWorld.NOW_SLOT;
    public static final long HOUR = PayoutWorld.HOUR;
    public static final long DAY = PayoutWorld.DAY;
    public static final long MAX_PAUSE = PayoutWorld.MAX_PAUSE;
    public static final long FLOOR = PayoutWorld.FLOOR;
    public static final AssetId TOKEN = PayoutWorld.TOKEN;
    public static final AssetId LANE_A = OpenVaultWorld.LANE_A;
    public static final AssetId LANE_B = OpenVaultWorld.LANE_B;
    public static final Hash32 GENESIS = PayoutWorld.GENESIS;
    public static final Hash32 DOMAIN = PayoutWorld.DOMAIN;
    public static final byte[] ANCHOR_POLICY = PayoutWorld.ANCHOR_POLICY;
    public static final byte[] ANCHOR_NAME = PayoutWorld.ANCHOR_NAME;
    public static final byte[] ANCHOR_HASH = PayoutWorld.ANCHOR_HASH;
    public static final byte[] EXIT_POLICY = PayoutWorld.EXIT_POLICY;
    public static final byte[] EXIT_HASH = PayoutWorld.EXIT_HASH;
    public static final byte[] FINGERPRINT = PayoutWorld.FINGERPRINT;
    public static final byte[] CLAIM_PREFIX = PayoutWorld.CLAIM_PREFIX;
    public static final byte[] DEPOSIT_PREFIX = PayoutWorld.DEPOSIT_PREFIX;
    public static final byte[] EXIT_PREFIX = OpenVaultWorld.EXIT_PREFIX;
    public static final byte[] STATUS_KEY = PayoutWorld.STATUS_KEY;
    public static final byte[] FORCED_PREFIX = OpenVaultWorld.FORCED_PREFIX;
    public static final byte[] STAND_IN_INBOX = OpenVaultWorld.INBOX_POLICY;
    public static final long HEARTBEAT = OpenVaultWorld.HEARTBEAT;
    public static final long FORCED_DEADLINE = OpenVaultWorld.FORCED_DEADLINE;
    public static final byte[] FEE_ADDRESS = PayoutWorld.FEE_ADDRESS;
    public static final byte[] REFUND_KEY = PayoutWorld.REFUND_KEY;
    public static final ProtocolParams PARAMS = PayoutWorld.PARAMS;
    /** The applied forced inbox of these worlds' parameters (mint window {@link #INBOX_WINDOW}). */
    public static final byte[] INBOX_HASH = ForcedRequestsTest.INBOX_HASH;
    public static final PlutusV3Script INBOX_SCRIPT = ForcedRequestsTest.SCRIPT;
    public static final long INBOX_WINDOW = ForcedRequestsTest.WINDOW;

    /** The forced inbox of these worlds' parameters applied with {@code layout}'s forced key prefix. */
    public static PlutusV3Script inboxScript(ProofKeyLayout layout) {
        return JulcScriptAdapter.fromProgram(ForcedRequestsTest.inbox(layout, anchorApplication(layout)));
    }

    /** The policy id of {@link #inboxScript}. */
    public static byte[] inboxHash(ProofKeyLayout layout) {
        return HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(
                ForcedRequestsTest.inbox(layout, anchorApplication(layout))));
    }

    /**
     * The application id a chain's anchor carries: its state machine id, {@code asset-payments} standalone and
     * {@code declarative-composite} for a composite component's ledger.
     */
    public static byte[] anchorApplication(ProofKeyLayout layout) {
        return layout.componentId().isPresent()
                ? "declarative-composite".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
                : PayoutWorld.APPLICATION;
    }

    private ExitAppFixtures() {
    }

    /** What both worlds offer the exit app's fake L1 and proof source. */
    public interface World {
        Map<ResolvedOutput.Outpoint, ResolvedOutput> utxos();

        TransactionEvaluator evaluator();

        byte[] root();

        long anchorHeight();

        ResolvedOutput anchor();

        ResolvedOutput exitMode();

        ResolvedOutput fee();

        void put(byte[] key, byte[] value);

        Optional<NodeStateProofs.NativeProof> nativeProof(byte[] key, long height);

        /** The node's proof wire of {@code key} (inclusion or absence) under the current root. */
        byte[] proofWire(byte[] key);

        void enterExitMode();

        ResolvedOutput add(ResolvedOutput out);
    }

    /** A dedicated vault's world ({@link PayoutWorld}). */
    public static final class Dedicated implements World {
        final PayoutWorld w;

        public Dedicated(AssetId asset) {
            w = new PayoutWorld(asset);
        }

        /**
         * The world of a ledger laid out as {@code layout} (a composite component's, ADR-066 D8). A composite chain's
         * anchor carries its state machine id, {@code declarative-composite}, not the payments application id.
         */
        public Dedicated(AssetId asset, ProofKeyLayout layout) {
            w = new PayoutWorld(asset, ShardBackend.JULC, layout, ExitAppFixtures.anchorApplication(layout));
        }

        /** The application id the anchor datum carries and the scripts pin. */
        public byte[] anchorApplication() {
            return w.anchorApplication.clone();
        }

        public ProofKeyLayout layout() {
            return w.layout;
        }

        public VaultPins pins() {
            return w.pins;
        }

        public ResolvedOutput vaultRef() {
            return w.vaultRef;
        }

        public ResolvedOutput shardRef() {
            return w.shardRef;
        }

        public ClaimLeafV1 claim(int shard, int seed) {
            return w.claim(shard, seed);
        }

        public void anchor(List<ClaimLeafV1> claims, long height) {
            w.anchor(claims, height);
        }

        public ResolvedOutput deposit(int seed) {
            return w.deposit(seed);
        }

        public void credit(List<ResolvedOutput> deposits, long height, long anchorAt) {
            w.credit(deposits, height, anchorAt);
        }

        /** Records {@code deposit} UNCREDITED in the state. */
        public void uncredited(ResolvedOutput deposit) {
            DepositRecordV1 record = w.record(deposit, 900, DepositAdmission.Reason.UNKNOWN_ACTION);
            w.state.put(AcceptTxBuilder.depositKey(w.pins, record.depositId()), record.encode());
        }

        @Override public Map<ResolvedOutput.Outpoint, ResolvedOutput> utxos() { return w.utxos; }
        @Override public TransactionEvaluator evaluator() { return w.evaluator(); }
        @Override public byte[] root() { return w.state.root(); }
        @Override public long anchorHeight() { return w.anchorHeight; }
        @Override public ResolvedOutput anchor() { return w.anchor; }
        @Override public ResolvedOutput exitMode() { return w.exitMode; }
        @Override public ResolvedOutput fee() { return w.fee; }
        @Override public void put(byte[] key, byte[] value) { w.state.put(key, value); }
        @Override public void enterExitMode() { w.enterExitMode(); }
        @Override public ResolvedOutput add(ResolvedOutput out) { return w.add(out); }

        @Override
        public Optional<NodeStateProofs.NativeProof> nativeProof(byte[] key, long height) {
            return present(w.state, key) ? Optional.of(w.state.nativeProof(key, height)) : Optional.empty();
        }

        @Override
        public byte[] proofWire(byte[] key) {
            return wire(w.state, key);
        }
    }

    /** The ADR-065 open vault's world ({@link OpenVaultWorld}). */
    public static final class Open implements World {
        final OpenVaultWorld w;

        public Open(OpenVaultBackend backend) {
            w = new OpenVaultWorld(backend);
        }

        /** A world whose ledger is laid out as {@code layout} (a composite component, ADR-066 D8). */
        public Open(OpenVaultBackend backend, ProofKeyLayout layout) {
            w = new OpenVaultWorld(backend, layout);
        }

        public OpenVaultPins pins() {
            return w.pins;
        }

        public VaultPins laneA() {
            return w.laneA;
        }

        public ResolvedOutput vaultRef() {
            return w.vaultRef;
        }

        public ResolvedOutput delegateRef() {
            return w.delegateRef;
        }

        public ResolvedOutput shardRef() {
            return w.shardRef;
        }

        public ResolvedOutput exitModeRef() {
            return w.exitModeRef;
        }

        public ClaimLeafV1 claim(AssetId lane, int shard, int seed) {
            return w.claim(lane, shard, seed);
        }

        public void anchor(List<ClaimLeafV1> claims, long height) {
            w.anchor(claims, height);
        }

        public void reanchor(long height, long updatedAtMs) {
            w.reanchor(height, updatedAtMs);
        }

        public ResolvedOutput deposit(AssetId lane, long quantity, long lovelace) {
            return w.deposit(lane, quantity, lovelace);
        }

        public void record(ResolvedOutput deposit, DepositRecordV1.Status status, DepositAdmission.Reason reason) {
            w.put(w.record(deposit, 900, status, reason));
        }

        public byte[] refundKey() {
            return OpenVaultWorld.REFUND_KEY.clone();
        }

        public byte[] refundAddress() {
            return OpenVaultWorld.REFUND_ADDRESS.clone();
        }

        @Override public Map<ResolvedOutput.Outpoint, ResolvedOutput> utxos() { return w.utxos; }
        @Override public TransactionEvaluator evaluator() { return w.evaluator(); }
        @Override public byte[] root() { return w.state.root(); }
        @Override public long anchorHeight() { return w.anchorHeight; }
        @Override public ResolvedOutput anchor() { return w.anchor; }
        @Override public ResolvedOutput exitMode() { return w.exitMode; }
        @Override public ResolvedOutput fee() { return w.fee; }
        @Override public void put(byte[] key, byte[] value) { w.state.put(key, value); }
        @Override public void enterExitMode() { w.enterExitMode(); }
        @Override public ResolvedOutput add(ResolvedOutput out) { return w.add(out); }

        @Override
        public Optional<NodeStateProofs.NativeProof> nativeProof(byte[] key, long height) {
            return present(w.state, key) ? Optional.of(w.state.nativeProof(key, height)) : Optional.empty();
        }

        @Override
        public byte[] proofWire(byte[] key) {
            return wire(w.state, key);
        }
    }

    /**
     * A CIP-113 vault's world ({@link ProgrammableWorld}: the pinned CIP-113 v0.0.1 scripts, the julc custody scripts
     * {@code h} and {@code e}, the protocol params and registry on L1), with what the exit app reads besides: accepted
     * custody holding the asset, the vault's 16 empty shards, and the custody and shard reference scripts.
     */
    public static final class Cip113 implements World {
        final ProgrammableWorld w;
        final ResolvedOutput vaultRef;
        final ResolvedOutput shardRef;

        public Cip113() {
            try {
                w = new ProgrammableWorld(ProgrammableBackend.JULC, ShardBackend.JULC, false, false);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
            w.add(new ResolvedOutput(outpoint(0x61, 0), w.vaultWallet(), BigInteger.valueOf(40_000_000),
                    ProgrammableWorld.assets(PayoutWorld.TOKEN, 1_000_000), Optional.of(new byte[] {(byte) 0xd8, 0x7a,
                    (byte) 0x81, (byte) 0x80}), Optional.empty()));
            w.add(new ResolvedOutput(outpoint(0x61, 1), w.vaultWallet(), BigInteger.valueOf(PayoutWorld.FLOOR),
                    new TreeMap<>(), Optional.of(new byte[] {(byte) 0xd8, 0x7b, (byte) 0x80}),
                    Optional.empty()));
            for (int shard = 0; shard < 16; shard++) {
                w.add(new ResolvedOutput(outpoint(0x62, shard), w.shard.address(), BigInteger.valueOf(2_000_000),
                        ProgrammableWorld.assets(AssetId.of(PayoutWorld.SHARD_POLICY, new byte[] {(byte) shard}), 1),
                        Optional.of(ProgrammableVaultTxAssemblerTest.shardDatum(shard, new ShardMirror(shard).root())),
                        Optional.empty()));
            }
            vaultRef = w.add(reference(outpoint(0x66, 0), w.custody.custodyHash()));
            shardRef = w.add(reference(outpoint(0x66, 1), w.shard.scriptHash()));
        }

        private ResolvedOutput reference(ResolvedOutput.Outpoint at, byte[] hash) {
            PlutusV3Script script = (PlutusV3Script) w.scripts.get(HexFormat.of().formatHex(hash));
            return new ResolvedOutput(at, PayoutWorld.FEE_ADDRESS, BigInteger.valueOf(60_000_000), new TreeMap<>(),
                    Optional.empty(), Optional.of(new ResolvedOutput.ReferenceScript(hash,
                    PayoutWorld.scriptBytes(script).length, Optional.empty())));
        }

        public VaultPins pins() {
            return w.pins();
        }

        public Cip113Wiring.ApprovedTuple tuple() {
            return w.tuple;
        }

        public List<byte[]> hooks() {
            return List.of(w.hookA.clone(), w.hookB.clone());
        }

        public ResolvedOutput vaultRef() {
            return vaultRef;
        }

        public ResolvedOutput shardRef() {
            return shardRef;
        }

        /** The smart wallet of this deployment's PLB owned by {@code keyHash}. */
        public byte[] keyWallet(byte[] keyHash) {
            return w.keyWallet(keyHash);
        }

        /** A matured reserved user claim of the vault's token on {@code shard}, paying {@code owner}'s smart wallet. */
        public ClaimLeafV1 claim(int shard, int seed, byte[] owner) {
            byte[] id = filled(32, 0x20 + seed);
            id[31] = (byte) ((id[31] & 0xf0) | shard);
            return new ClaimLeafV1(Hash32.of(id), w.vaultId(), ClaimKind.USER_WITHDRAWAL,
                    AssetValue.single(PayoutWorld.TOKEN, BigInteger.valueOf(500 + seed)), BigInteger.valueOf(1_500_000),
                    w.keyWallet(owner), 100 + seed, NOW_MS - 2 * DAY);
        }

        /** Writes {@code claims} into the anchored state and re-anchors it (the previous anchor leaves L1). */
        public void anchor(List<ClaimLeafV1> claims, long height) {
            Map<byte[], byte[]> entries = new LinkedHashMap<>();
            for (ClaimLeafV1 leaf : claims) entries.put(PayoutWorld.cat(CLAIM_PREFIX, leaf.claimId().bytes()),
                    leaf.encode());
            w.utxos.remove(w.base.anchor.outpoint());
            w.anchor(entries, height);
        }

        @Override public Map<ResolvedOutput.Outpoint, ResolvedOutput> utxos() { return w.utxos; }
        @Override public TransactionEvaluator evaluator() { return w.evaluator(); }
        @Override public byte[] root() { return w.base.state.root(); }
        @Override public long anchorHeight() { return w.base.anchorHeight; }
        @Override public ResolvedOutput anchor() { return w.base.anchor; }
        @Override public ResolvedOutput exitMode() { return w.exitMode; }
        @Override public ResolvedOutput fee() { return w.base.fee; }
        @Override public void put(byte[] key, byte[] value) { w.base.state.put(key, value); }
        @Override public void enterExitMode() { w.enterExitMode(); }
        @Override public ResolvedOutput add(ResolvedOutput out) { return w.add(out); }

        @Override
        public Optional<NodeStateProofs.NativeProof> nativeProof(byte[] key, long height) {
            return present(w.base.state, key) ? Optional.of(w.base.state.nativeProof(key, height)) : Optional.empty();
        }

        @Override
        public byte[] proofWire(byte[] key) {
            return wire(w.base.state, key);
        }
    }

    /** A forced-request datum as the inbox script reads it. */
    public static byte[] forcedDatum(ForcedRequests.Request request, long postedAtMs) {
        try {
            return ForcedRequests.datum(request, postedAtMs).serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    public static ResolvedOutput.Outpoint outpoint(int fill, int index) {
        return PayoutWorld.outpoint(fill, index);
    }

    public static byte[] filled(int length, int value) {
        return PayoutWorld.filled(length, value);
    }

    public static BigInteger lovelace(long value) {
        return BigInteger.valueOf(value);
    }

    /** Every key and value of a dedicated world's state, for publishing it as a change set (ADR-059 D8g §7). */
    public static List<byte[][]> entries(Dedicated world) {
        List<byte[][]> out = new java.util.ArrayList<>();
        for (MpfTrie.Entry entry : trie(world.w.state).getAllEntries()) {
            out.add(new byte[][] {entry.getKey(), entry.getValue()});
        }
        return out;
    }

    /** Every key and value of an open-vault world's state. */
    public static List<byte[][]> entries(Open world) {
        List<byte[][]> out = new java.util.ArrayList<>();
        for (MpfTrie.Entry entry : trie(world.w.state).getAllEntries()) {
            out.add(new byte[][] {entry.getKey(), entry.getValue()});
        }
        return out;
    }

    private static MpfTrie trie(PayoutWorld.StateTrie state) {
        try {
            Field field = PayoutWorld.StateTrie.class.getDeclaredField("trie");
            field.setAccessible(true);
            return (MpfTrie) field.get(state);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static boolean present(PayoutWorld.StateTrie state, byte[] key) {
        return trie(state).get(key) != null;
    }

    private static byte[] wire(PayoutWorld.StateTrie state, byte[] key) {
        return trie(state).getProofWire(key).orElseThrow();
    }
}
