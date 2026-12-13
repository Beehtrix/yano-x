package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.LaneTopUpV1;
import org.yanoproject.x.assets.contracts.VaultOutputShape;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.cat;
import static org.yanoproject.x.assets.cardano.support.settlement.PayoutWorld.filled;

/**
 * A complete L1 world for the ADR-065 open vault with two listed lanes: the committed templates of the selected
 * backend applied with this world's parameters by julc (so the scripts, hashes and addresses are the real ones, and
 * {@link OpenVaultBackend} is checked against them), its exit delegate {@code e}, its own 16 shards shared by every
 * lane, the anchor and exit-mode threads, accepted custody per lane, reference-script UTxOs, a fee wallet and the julc
 * phase-2 evaluator over all of them.
 */
final class OpenVaultWorld {
    static final AssetId LANE_A = PayoutWorld.TOKEN;
    static final AssetId LANE_B = AssetId.of(filled(28, 0x7b), "EURM".getBytes(StandardCharsets.US_ASCII));
    static final AssetId UNLISTED = AssetId.of(filled(28, 0x7d), "NEWT".getBytes(StandardCharsets.US_ASCII));
    static final AssetId STRAY = AssetId.of(filled(28, 0x7c), "JUNK".getBytes(StandardCharsets.US_ASCII));
    /** The open vault's shard seed; the shard script is its own thread policy (carrier-token provenance). */
    static final byte[] OPEN_SHARD_SEED = filled(32, 0x75);
    static final byte[] OPEN_SHARD_POLICY = ShardBackend.JULC.derive(OPEN_SHARD_SEED, 0, 0).scriptHash();
    static final byte[] EXIT_PREFIX = ProofKeyLayout.standalone().exitKeyPrefix();
    static final long FLOOR = PayoutWorld.FLOOR;
    static final Hash32 LANE_A_ID = GatewayIds.laneId(PayoutWorld.DOMAIN, LANE_A);
    static final Hash32 LANE_B_ID = GatewayIds.laneId(PayoutWorld.DOMAIN, LANE_B);
    static final Hash32 OPEN_ID = GatewayIds.openVaultId(PayoutWorld.DOMAIN);
    static final byte[] REFUND_KEY = filled(28, 0xc1);
    static final byte[] REFUND_ADDRESS = cat(new byte[] {0x60}, REFUND_KEY);
    static final byte[] HOLDER_KEY = filled(28, 0xd1);
    /** The forced inbox's policy id (and script hash): a fixed stand-in, as the inbox script never runs here. */
    static final byte[] INBOX_POLICY = filled(28, 0x74);
    static final byte[] FORCED_PREFIX = ProofKeyLayout.standalone().forcedKeyPrefix();
    static final long HEARTBEAT = 72 * PayoutWorld.HOUR;
    static final long FORCED_DEADLINE = 72 * PayoutWorld.HOUR;
    private static final Map<String, Program> TEMPLATES = new HashMap<>();

    final OpenVaultBackend backend;
    /** ADR-066 D8: where the ledger's proved records are, standalone or a composite component's. */
    final ProofKeyLayout layout;
    final OpenVaultBackend.Scripts derived;
    final PlutusV3Script vaultScript;
    final PlutusV3Script delegateScript;
    final PlutusV3Script shardScript;
    final byte[] vaultHash;
    final byte[] delegateHash;
    final byte[] shardHash;
    final OpenVaultPins pins;
    final VaultPins laneA;
    final VaultPins laneB;
    final Map<ResolvedOutput.Outpoint, ResolvedOutput> utxos = new LinkedHashMap<>();
    final List<ResolvedOutput> custody = new ArrayList<>();
    final ResolvedOutput[] shards = new ResolvedOutput[16];
    /** The union mirror of each shard: the paid ids of every lane (D12). */
    final ShardMirror[] mirrors = new ShardMirror[16];
    final PayoutWorld.StateTrie state = new PayoutWorld.StateTrie();
    ResolvedOutput anchor;
    ResolvedOutput exitMode;
    final ResolvedOutput vaultRef;
    final ResolvedOutput delegateRef;
    final ResolvedOutput shardRef;
    /**
     * The applied {@code ExitModeThreadValidator} of this world's parameters, the script behind the world's exit-mode
     * thread address (evaluated under the world's pinned {@code EXIT_HASH}, so every vault script keeps its pins), and
     * the reference-script output that carries it.
     */
    final PlutusV3Script exitModeScript;
    final ResolvedOutput exitModeRef;
    final ResolvedOutput fee;
    long anchorHeight = 1_000;
    long anchorUpdatedAtMs = PayoutWorld.NOW_MS - PayoutWorld.HOUR;
    private int nextSeed = 0x90;

    OpenVaultWorld(OpenVaultBackend backend) {
        this(backend, ProofKeyLayout.standalone());
    }

    /**
     * The world of a ledger laid out as {@code layout}: the open vault, its delegate and the exit-mode thread applied
     * with the layout's key parameters, and every record written at its physical key (ADR-066 D8).
     */
    OpenVaultWorld(OpenVaultBackend backend, ProofKeyLayout layout) {
        this.backend = backend;
        this.layout = layout;
        PlutusData[] params = params(layout);
        Program delegate = template(backend == OpenVaultBackend.AIKEN ? "OpenVaultExitDelegateAiken"
                : "OpenVaultExitDelegate").applyParams(params);
        delegateScript = JulcScriptAdapter.fromProgram(delegate);
        delegateHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(delegate));
        PlutusData[] vaultParams = java.util.Arrays.copyOf(params, params.length + 1);
        vaultParams[params.length] = PlutusData.bytes(delegateHash);
        Program vault = template(backend == OpenVaultBackend.AIKEN ? "OpenVaultValidatorAiken"
                : "OpenVaultValidator").applyParams(vaultParams);
        vaultScript = JulcScriptAdapter.fromProgram(vault);
        vaultHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(vault));
        derived = backend.derive(parameters(layout));
        Program shardProgram = template("AssetShardValidator").applyParams(PlutusData.bytes(OPEN_SHARD_SEED),
                PlutusData.integer(0));
        shardScript = JulcScriptAdapter.fromProgram(shardProgram);
        shardHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(shardProgram));
        VaultPins.Anchor anchorPins = new VaultPins.Anchor(PayoutWorld.ANCHOR_POLICY, PayoutWorld.ANCHOR_NAME,
                PayoutWorld.ANCHOR_HASH, PayoutWorld.GENESIS.bytes(), PayoutWorld.APPLICATION, PayoutWorld.PROFILE,
                PayoutWorld.FINGERPRINT);
        pins = new OpenVaultPins(new VaultPins.Open(PayoutWorld.DOMAIN, delegateHash, backend), 0, vaultHash,
                cat(new byte[] {0x70}, vaultHash), OPEN_SHARD_POLICY, shardHash, cat(new byte[] {0x70}, shardHash),
                new ResolvedOutput.Outpoint(Hash32.of(OPEN_SHARD_SEED), 0),
                anchorPins, PayoutWorld.EXIT_POLICY, PayoutWorld.EXIT_HASH, layout.claimKeyPrefix(),
                layout.depositKeyPrefix(), layout.exitKeyPrefix(), layout.domainStatusKey(), BigInteger.valueOf(FLOOR),
                16, 8,
                PayoutWorld.MAX_PAUSE, ShardBackend.JULC);
        laneA = pins.lane(LANE_A);
        laneB = pins.lane(LANE_B);

        // Accepted custody of each lane: a continuation with plenty of the lane asset, and a floor top-up.
        int seed = 0;
        for (AssetId lane : List.of(LANE_A, LANE_B)) {
            Hash32 id = GatewayIds.laneId(PayoutWorld.DOMAIN, lane);
            custody.add(add(new ResolvedOutput(PayoutWorld.outpoint(0x61, seed++), pins.address(),
                    BigInteger.valueOf(60_000_000L), PayoutWorld.assets(lane, 1_000_000),
                    Optional.of(new LaneContinuationV1(id, List.of()).encode()), Optional.empty())));
            custody.add(add(new ResolvedOutput(PayoutWorld.outpoint(0x61, seed++), pins.address(),
                    BigInteger.valueOf(FLOOR), new TreeMap<>(), Optional.of(new LaneTopUpV1(id).encode()),
                    Optional.empty())));
        }
        for (int shard = 0; shard < 16; shard++) {
            mirrors[shard] = new ShardMirror(shard);
            setShard(shard, PayoutWorld.outpoint(0x62, shard), mirrors[shard].root());
        }
        state.put(layout.domainStatusKey(), new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 50, 0,
                PayoutWorld.EXIT_DELAY).encode());
        anchor = add(anchorOutput(PayoutWorld.outpoint(0x63, 0), state.root(), anchorHeight));
        exitMode = add(new ResolvedOutput(PayoutWorld.outpoint(0x64, 0), cat(new byte[] {0x70}, PayoutWorld.EXIT_HASH),
                BigInteger.valueOf(2_000_000), PayoutWorld.assets(AssetId.of(PayoutWorld.EXIT_POLICY,
                        PayoutWorld.EXIT_HASH), 1),
                Optional.of(new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}), Optional.empty()));
        vaultRef = add(reference(0, vaultHash, vaultScript));
        delegateRef = add(reference(1, delegateHash, delegateScript));
        shardRef = add(reference(2, shardHash, shardScript));
        exitModeScript = JulcScriptAdapter.fromProgram(exitModeProgram(layout));
        exitModeRef = add(reference(3, PayoutWorld.EXIT_HASH, exitModeScript));
        fee = add(new ResolvedOutput(PayoutWorld.outpoint(0x60, 0), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(80_000_000), new TreeMap<>(), Optional.empty(), Optional.empty()));
    }

    /** The open vault's parameters as julc applies them (D3): the dedicated vault's without asset and ordinal. */
    static PlutusData[] params() {
        return params(ProofKeyLayout.standalone());
    }

    static PlutusData[] params(ProofKeyLayout layout) {
        return new PlutusData[] {
                PlutusData.bytes(PayoutWorld.DOMAIN.bytes()), PlutusData.integer(0),
                PlutusData.bytes(PayoutWorld.ANCHOR_POLICY), PlutusData.bytes(PayoutWorld.ANCHOR_NAME),
                PlutusData.bytes(PayoutWorld.ANCHOR_HASH), PlutusData.bytes(PayoutWorld.GENESIS.bytes()),
                PlutusData.bytes(PayoutWorld.APPLICATION), PlutusData.bytes(PayoutWorld.PROFILE),
                PlutusData.bytes(PayoutWorld.FINGERPRINT), PlutusData.bytes(OPEN_SHARD_POLICY),
                PlutusData.bytes(PayoutWorld.EXIT_POLICY), PlutusData.bytes(PayoutWorld.EXIT_HASH),
                PlutusData.bytes(layout.claimKeyPrefix()), PlutusData.bytes(layout.depositKeyPrefix()),
                PlutusData.bytes(layout.exitKeyPrefix()), PlutusData.bytes(layout.domainStatusKey()),
                PlutusData.integer(16),
                PlutusData.integer(8), PlutusData.integer(FLOOR), PlutusData.integer(6 * PayoutWorld.HOUR),
                PlutusData.integer(30 * PayoutWorld.DAY), PlutusData.integer(PayoutWorld.MAX_PAUSE)};
    }

    /** The same parameters as the runtime's {@link OpenVaultBackend} takes them. */
    static OpenVaultBackend.Parameters parameters() {
        return parameters(ProofKeyLayout.standalone());
    }

    static OpenVaultBackend.Parameters parameters(ProofKeyLayout layout) {
        return new OpenVaultBackend.Parameters(PayoutWorld.DOMAIN, 0, new VaultPins.Anchor(PayoutWorld.ANCHOR_POLICY,
                PayoutWorld.ANCHOR_NAME, PayoutWorld.ANCHOR_HASH, PayoutWorld.GENESIS.bytes(), PayoutWorld.APPLICATION,
                PayoutWorld.PROFILE, PayoutWorld.FINGERPRINT), OPEN_SHARD_POLICY, PayoutWorld.EXIT_POLICY,
                PayoutWorld.EXIT_HASH, layout.claimKeyPrefix(), layout.depositKeyPrefix(), layout.exitKeyPrefix(),
                layout.domainStatusKey(), 16, 8, BigInteger.valueOf(FLOOR), 6 * PayoutWorld.HOUR, 30 * PayoutWorld.DAY,
                PayoutWorld.MAX_PAUSE);
    }

    VaultPins lane(AssetId asset) {
        return pins.lane(asset);
    }

    // ------------------------------------------------------------------ claims, deposits and anchoring

    /** A reserved user claim of {@code lane} on {@code shard}. */
    ClaimLeafV1 claim(AssetId lane, int shard, int seed) {
        byte[] id = Blake2bUtil.blake2bHash256(("open-claim-" + lane + "-" + seed).getBytes(StandardCharsets.US_ASCII));
        id[31] = (byte) ((id[31] & 0xf0) | shard);
        byte[] recipient = cat(new byte[] {0x60}, filled(28, 0x80 + (seed % 16)));
        return new ClaimLeafV1(Hash32.of(id), GatewayIds.laneId(PayoutWorld.DOMAIN, lane), ClaimKind.USER_WITHDRAWAL,
                AssetValue.single(lane, BigInteger.valueOf(1_000L + seed)), BigInteger.valueOf(1_500_000L),
                recipient, 100 + seed, PayoutWorld.NOW_MS - 2 * PayoutWorld.DAY);
    }

    void anchor(List<ClaimLeafV1> claims, long height) {
        for (ClaimLeafV1 leaf : claims) state.put(cat(layout.claimKeyPrefix(), leaf.claimId().bytes()), leaf.encode());
        reanchor(height);
    }

    void reanchor(long height) {
        reanchor(height, PayoutWorld.NOW_MS - PayoutWorld.HOUR);
    }

    /** Re-anchors the current state at {@code height}, the anchor last updated at {@code updatedAtMs}. */
    void reanchor(long height, long updatedAtMs) {
        anchorHeight = height;
        anchorUpdatedAtMs = updatedAtMs;
        utxos.remove(anchor.outpoint());
        anchor = add(anchorOutput(PayoutWorld.outpoint(0x63, (int) (height % 1000)), state.root(), height));
    }

    /** The exit-mode thread validator applied with this world's parameters (D4 step 3.3), as a deployment does. */
    static Program exitModeProgram() {
        return exitModeProgram(ProofKeyLayout.standalone());
    }

    static Program exitModeProgram(ProofKeyLayout layout) {
        return template("ExitModeThreadValidator").applyParams(PlutusData.bytes(PayoutWorld.EXIT_POLICY),
                PlutusData.bytes(PayoutWorld.ANCHOR_POLICY), PlutusData.bytes(PayoutWorld.ANCHOR_NAME),
                PlutusData.bytes(PayoutWorld.ANCHOR_HASH), PlutusData.bytes(PayoutWorld.GENESIS.bytes()),
                PlutusData.bytes(PayoutWorld.APPLICATION), PlutusData.bytes(PayoutWorld.PROFILE),
                PlutusData.bytes(PayoutWorld.FINGERPRINT), PlutusData.bytes(INBOX_POLICY),
                PlutusData.integer(HEARTBEAT), PlutusData.integer(FORCED_DEADLINE),
                PlutusData.integer(PayoutWorld.MAX_PAUSE), PlutusData.bytes(layout.forcedKeyPrefix()),
                PlutusData.bytes(layout.domainStatusKey()));
    }

    /** The exit-mode pins of this world, with the thread at {@code exitHash}. */
    EnterExitMode.Pins exitPins(byte[] exitHash) {
        return new EnterExitMode.Pins(PayoutWorld.EXIT_POLICY, exitHash, pins.anchor(), INBOX_POLICY, HEARTBEAT,
                FORCED_DEADLINE, PayoutWorld.MAX_PAUSE, layout.forcedKeyPrefix(), layout.domainStatusKey(), 0);
    }

    /** An {@code EnterExitMode} context of the world's thread, referencing the thread validator. */
    EnterExitMode.Context enterContext(long validFromMs) {
        return new EnterExitMode.Context(exitPins(PayoutWorld.EXIT_HASH), exitMode, anchor, Optional.empty(),
                List.of(exitModeRef), new PayoutTxBuilder.Funding(List.of(fee), PayoutWorld.FEE_ADDRESS),
                validFromMs / 1_000, validFromMs / 1_000 + 600,
                validFromMs, PayoutWorld.PARAMS);
    }

    /** Applies an included {@code EnterExitMode}: the thread continues as its {@code EXIT} output. */
    void include(EnterExitMode.Built built) {
        utxos.remove(exitMode.outpoint());
        exitMode = add(built.continuation());
    }

    /** A deposit-shaped output at the open address holding {@code lovelace} and {@code assets}. */
    ResolvedOutput deposit(long lovelace, Map<AssetId, BigInteger> assets) {
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), REFUND_ADDRESS, REFUND_KEY).encode();
        int seed = nextSeed++;
        return add(new ResolvedOutput(PayoutWorld.outpoint(0x90 + seed / 64, seed % 64), pins.address(),
                BigInteger.valueOf(lovelace), new TreeMap<>(assets), Optional.of(datum), Optional.empty()));
    }

    ResolvedOutput deposit(AssetId lane, long quantity, long lovelace) {
        return deposit(lovelace, Map.of(lane, BigInteger.valueOf(quantity)));
    }

    /** The record admission writes for {@code deposit}, under {@code laneOf(value)}. */
    DepositRecordV1 record(ResolvedOutput deposit, long height, DepositRecordV1.Status status,
                           DepositAdmission.Reason reason) {
        Hash32 id = pins.laneOf(deposit.assets());
        Hash32 depositId = GatewayIds.depositId(id, deposit.outpoint().txId(), deposit.outpoint().index());
        boolean credited = status == DepositRecordV1.Status.CREDITED;
        boolean single = deposit.assets().size() == 1;
        BigInteger quantity = single ? deposit.assets().values().iterator().next() : BigInteger.ZERO;
        return new DepositRecordV1(depositId, id, deposit.outpoint().txId(), deposit.outpoint().index(),
                PayoutWorld.NOW_SLOT - 10_000, height, VaultOutputShape.DEPOSIT, status, reason,
                filled(28, 0xa1), quantity, deposit.lovelace(), single ? 0 : deposit.assets().size(),
                Hash32.of(filled(32, 0x5e)), credited ? quantity : BigInteger.ZERO,
                credited ? deposit.lovelace() : BigInteger.ZERO);
    }

    /** Writes {@code record} into the state, so proofs and the anchor can show it. */
    DepositRecordV1 put(DepositRecordV1 record) {
        state.put(cat(layout.depositKeyPrefix(), record.depositId().bytes()), record.encode());
        return record;
    }

    // ------------------------------------------------------------------ contexts

    PayoutTxBuilder.Context payoutContext(VaultPins lane, int shard) {
        return payoutContext(lane, shard, PayoutWorld.PARAMS);
    }

    PayoutTxBuilder.Context payoutContext(VaultPins lane, int shard, ProtocolParams pp) {
        return new PayoutTxBuilder.Context(lane, custody, shards[shard], anchor, exitMode, List.of(vaultRef, shardRef),
                new PayoutTxBuilder.Funding(List.of(fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, pp, 8);
    }

    AcceptTxBuilder.Context acceptContext(VaultPins lane, ProtocolParams pp) {
        return new AcceptTxBuilder.Context(lane, anchor, exitMode, List.of(vaultRef),
                new PayoutTxBuilder.Funding(List.of(fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, pp);
    }

    OpenVaultTxBuilder.Context openContext(ProtocolParams pp) {
        return openContext(pp, BigInteger.ZERO);
    }

    /** The context with the exit delegate's live reward balance, which a delegated action withdraws whole. */
    OpenVaultTxBuilder.Context openContext(ProtocolParams pp, BigInteger delegateRewardBalance) {
        return new OpenVaultTxBuilder.Context(pins, exitMode, Optional.of(anchor), List.of(vaultRef, delegateRef,
                shardRef), new PayoutTxBuilder.Funding(List.of(fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, pp, delegateRewardBalance);
    }

    /** Moves the exit-mode thread to {@code EXIT(root, height, ms)}, freezing the state as it now is. */
    void enterExitMode() {
        utxos.remove(exitMode.outpoint());
        ConstrPlutusData exit = ConstrPlutusData.of(1, BytesPlutusData.of(state.root()),
                BigIntPlutusData.of(anchorHeight), BigIntPlutusData.of(PayoutWorld.NOW_MS - PayoutWorld.HOUR));
        try {
            exitMode = add(new ResolvedOutput(PayoutWorld.outpoint(0x64, 1), exitMode.address(), exitMode.lovelace(),
                    new TreeMap<>(exitMode.assets()), Optional.of(exit.serializeToBytes()), Optional.empty()));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Applies a confirmed payout to the shard UTxO, the union mirror and the lane's custody, as L1 would. */
    void confirm(PayoutTxBuilder.Built built) {
        mirrors[built.shardIndex()].apply(built.shardPlan());
        setShard(built.shardIndex(), new ResolvedOutput.Outpoint(built.txId(), built.claimIds().size() + 1),
                mirrors[built.shardIndex()].root());
        for (ResolvedOutput spent : built.resolvedInputs()) {
            custody.removeIf(out -> out.outpoint().equals(spent.outpoint()));
        }
        var out = built.transaction().getBody().getOutputs().get(built.claimIds().size());
        custody.add(add(new ResolvedOutput(new ResolvedOutput.Outpoint(built.txId(), built.claimIds().size()),
                SettleBodyCheck.addressBytes(out), out.getValue().getCoin(), new TreeMap<>(SettleBodyCheck.assets(out)),
                Optional.of(datum(out)), Optional.empty())));
    }

    static byte[] datum(com.bloxbean.cardano.client.transaction.spec.TransactionOutput out) {
        try {
            return out.getInlineDatum().serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ------------------------------------------------------------------ evaluation

    JulcTransactionEvaluator evaluator() {
        UtxoSupplier supplier = new UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<Utxo> getTxOutput(String txHash, int index) {
                ResolvedOutput out = utxos.get(new ResolvedOutput.Outpoint(Hash32.ofHex(txHash), index));
                return Optional.ofNullable(out).map(PayoutTxBuilder::utxo);
            }
        };
        ProtocolParamsSupplier params = () -> PayoutWorld.PARAMS;
        Map<String, PlutusScript> scripts = Map.of(HexFormat.of().formatHex(vaultHash), vaultScript,
                HexFormat.of().formatHex(delegateHash), delegateScript, HexFormat.of().formatHex(shardHash),
                shardScript, HexFormat.of().formatHex(PayoutWorld.EXIT_HASH), exitModeScript);
        return new JulcTransactionEvaluator(supplier, params, hash -> Optional.ofNullable(scripts.get(hash)),
                PayoutWorld.SLOTS);
    }

    /** Evaluates every script of {@code tx} and fails with the evaluator's message unless all succeed. */
    List<EvaluationResult> evaluate(Transaction tx, byte[] cbor, List<ResolvedOutput> resolved) throws Exception {
        Result<List<EvaluationResult>> result = evaluator().evaluateTx(cbor, PayoutTxBuilder.utxos(resolved));
        if (!result.isSuccessful()) throw new AssertionError("phase-2 evaluation failed: " + result.getResponse());
        PayoutWorld.assertBalanced(tx, resolved);
        return result.getValue();
    }

    Optional<ResolvedOutput> resolve(ResolvedOutput.Outpoint outpoint) {
        return Optional.ofNullable(utxos.get(outpoint));
    }

    // ------------------------------------------------------------------ helpers

    private ResolvedOutput reference(int index, byte[] hash, PlutusV3Script script) {
        return new ResolvedOutput(PayoutWorld.outpoint(0x65, index), PayoutWorld.FEE_ADDRESS,
                BigInteger.valueOf(60_000_000), new TreeMap<>(), Optional.empty(), Optional.of(
                new ResolvedOutput.ReferenceScript(hash, PayoutWorld.scriptBytes(script).length, Optional.empty())));
    }

    void setShard(int shard, ResolvedOutput.Outpoint outpoint, byte[] root) {
        if (shards[shard] != null) utxos.remove(shards[shard].outpoint());
        byte[] datum = cat(new byte[] {(byte) 0xd8, 0x79, (byte) 0x83, 0x01, (byte) shard, 0x58, 0x20}, root);
        shards[shard] = add(new ResolvedOutput(outpoint, pins.shardAddress(), BigInteger.valueOf(2_000_000),
                PayoutWorld.assets(pins.lane(LANE_A).shardToken(shard), 1), Optional.of(datum),
                Optional.empty()));
    }

    private ResolvedOutput anchorOutput(ResolvedOutput.Outpoint outpoint, byte[] root, long height) {
        List<com.bloxbean.cardano.client.plutus.spec.PlutusData> members = new ArrayList<>();
        for (byte[] key : PayoutWorld.MEMBERS) members.add(BytesPlutusData.of(key));
        ConstrPlutusData datum = ConstrPlutusData.of(0, BigIntPlutusData.of(2),
                BytesPlutusData.of(PayoutWorld.ANCHOR_NAME), BytesPlutusData.of(PayoutWorld.GENESIS.bytes()),
                BytesPlutusData.of(PayoutWorld.APPLICATION), BytesPlutusData.of(PayoutWorld.PROFILE),
                BytesPlutusData.of(PayoutWorld.FINGERPRINT), BigIntPlutusData.of(height),
                BytesPlutusData.of(filled(32, 0x66)), BytesPlutusData.of(root), GatewayPlutus.list(members),
                BigIntPlutusData.of(PayoutWorld.THRESHOLD), BigIntPlutusData.of(anchorUpdatedAtMs));
        try {
            return new ResolvedOutput(outpoint, cat(new byte[] {0x70}, PayoutWorld.ANCHOR_HASH),
                    BigInteger.valueOf(2_000_000), PayoutWorld.assets(AssetId.of(PayoutWorld.ANCHOR_POLICY,
                    PayoutWorld.ANCHOR_NAME), 1), Optional.of(datum.serializeToBytes()), Optional.empty());
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    ResolvedOutput add(ResolvedOutput out) {
        utxos.put(out.outpoint(), out);
        return out;
    }

    static synchronized Program template(String name) {
        return TEMPLATES.computeIfAbsent(name, key -> {
            try (InputStream in = Objects.requireNonNull(OpenVaultWorld.class.getResourceAsStream(
                    "/META-INF/plutus/" + key + ".plutus.json"), key)) {
                Matcher matcher = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"")
                        .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                if (!matcher.find()) throw new IllegalStateException("no cborHex in " + key);
                return JulcScriptAdapter.toProgram(matcher.group(1));
            } catch (java.io.IOException failure) {
                throw new IllegalStateException(failure);
            }
        });
    }
}
