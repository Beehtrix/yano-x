package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.VkeyWitness;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.clientlib.eval.SlotConfig;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.api.TxEvaluationGateway;
import org.yanoproject.api.model.TxEvaluationResult;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.SettleBodyCheck;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation;
import org.yanoproject.x.assets.contracts.AssetAccounts;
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
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.LaneTopUpV1;
import org.yanoproject.x.assets.contracts.PayoutClaimV1;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.PayoutObservationV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectExecutor;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecution;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectRecord;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.effects.PendingEffect;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.l1view.BridgeDiffusionHandler;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.cardano.api.effects.AppChainEffectContext;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-065 OV3 end to end through the settlement runtime: the ledger's {@code asset.settlement.batch} effects of two
 * lanes on one shard, the open-vault executor (owner) and every member's co-sign service through the real factory, the
 * members' body check against their own committed state and L1 view, phase-2 evaluation of every built transaction
 * against the open vault's applied scripts (julc's application of the shipped envelopes), the payout observer on the
 * real signed bytes, and {@link PayoutConfirmation}. Then a refusal (a claim leaf of lane B under lane A's redeemer)
 * and a co-signed {@code Accept} of a lane deposit.
 */
class OpenVaultSettlementRuntimeTest {
    static final String CHAIN = "payments-1";
    static final String GENESIS = "6c".repeat(32);
    static final Hash32 DOMAIN = GatewayIds.domainId(0, 42, CHAIN, Hash32.ofHex(GENESIS), "asset-payments",
            "anchored-claim-vault-v1", 1);
    static final byte[] ANCHOR_NAME = CHAIN.getBytes(StandardCharsets.US_ASCII);
    static final String ANCHOR_POLICY = "c1".repeat(28);
    static final byte[] ANCHOR_HASH = filled(28, 0x21);
    static final String EXIT_POLICY = "d1".repeat(28);
    static final byte[] EXIT_HASH = filled(28, 0x31);
    static final String FINGERPRINT = "fa".repeat(32);
    /** The open vault's shard seed; the shard script is its own thread policy (carrier-token provenance). */
    static final byte[] OPEN_SHARD_SEED = filled(32, 0xa9);
    static final String OPEN_SHARD_POLICY = HexFormat.of().formatHex(ShardBackend.JULC.derive(OPEN_SHARD_SEED, 0, 0)
            .scriptHash());
    static final long OPEN_FLOOR = 2_000_000;
    static final AssetId LANE_A = AssetId.ofHex("7a".repeat(28), "55534454");
    static final AssetId LANE_B = AssetId.ofHex("7b".repeat(28), "45555254");
    static final Hash32 LANE_A_ID = GatewayIds.laneId(DOMAIN, LANE_A);
    static final Hash32 LANE_B_ID = GatewayIds.laneId(DOMAIN, LANE_B);
    // ADR-066 D8 (Codex N3): the dedicated vault its pins derive, which a settling node checks at startup.
    static final byte[] DEDICATED_HASH = DedicatedVaults.hash(DedicatedVaults.USDM,
            SettlementFixtures.shardPolicy(0xa2), ANCHOR_NAME,
            org.yanoproject.x.assets.contracts.ProofKeyLayout.standalone(), 16, 8, 2_000_000, 7 * DedicatedVaults.DAY);
    static final String DEDICATED_SHARD_POLICY = SettlementFixtures.shardPolicy(0xa2);
    static final long NOW = 1_764_000_000_000L;
    static final long SLOT_NOW = NOW / 1_000;
    static final byte[] OWNER_SEED = filled(32, 0x41);
    static final byte[] MEMBER_SEED = filled(32, 0x42);
    static final byte[] FEE_SEED = filled(32, 0x43);
    static final int SHARD = 3;
    static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

    @TempDir
    Path temp;

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    static String enterprise(byte[] scriptHash) {
        return AddressProvider.getEntAddress(Credential.fromScript(scriptHash), Networks.testnet()).getAddress();
    }

    static byte[] publicKey(byte[] seed) {
        return KeyGenUtil.getPublicKeyFromPrivateKey(seed);
    }

    // ------------------------------------------------------------------ the open vault's real scripts (D15)

    OpenVaultBackend backend;
    byte[] vaultHash;
    byte[] delegateHash;
    byte[] shardHash;
    final Map<String, PlutusScript> scripts = new HashMap<>();

    /** Applies the selected backend's templates with this world's parameters, as the julc evaluator runs them. */
    OpenVaultSettlementRuntimeTest init(OpenVaultBackend backend) {
        this.backend = backend;
        org.julclang.core.PlutusData[] params = julcParams();
        Program delegate = template(backend == OpenVaultBackend.AIKEN ? "OpenVaultExitDelegateAiken"
                : "OpenVaultExitDelegate").applyParams(params);
        delegateHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(delegate));
        org.julclang.core.PlutusData[] withDelegate = Arrays.copyOf(params, params.length + 1);
        withDelegate[params.length] = org.julclang.core.PlutusData.bytes(delegateHash);
        Program vault = template(backend == OpenVaultBackend.AIKEN ? "OpenVaultValidatorAiken"
                : "OpenVaultValidator").applyParams(withDelegate);
        vaultHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(vault));
        Program shard = template("AssetShardValidator").applyParams(
                org.julclang.core.PlutusData.bytes(OPEN_SHARD_SEED), org.julclang.core.PlutusData.integer(0));
        shardHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(shard));
        scripts.put(HexFormat.of().formatHex(vaultHash), JulcScriptAdapter.fromProgram(vault));
        scripts.put(HexFormat.of().formatHex(delegateHash), JulcScriptAdapter.fromProgram(delegate));
        scripts.put(HexFormat.of().formatHex(shardHash), JulcScriptAdapter.fromProgram(shard));
        // The runtime derives the same scripts from the shipped envelopes (C3).
        return this;
    }

    /** The open vault's parameters as the executor's settings name them (D3 order). */
    static org.julclang.core.PlutusData[] julcParams() {
        return new org.julclang.core.PlutusData[] {
                org.julclang.core.PlutusData.bytes(DOMAIN.bytes()), org.julclang.core.PlutusData.integer(0),
                org.julclang.core.PlutusData.bytes(HexFormat.of().parseHex(ANCHOR_POLICY)),
                org.julclang.core.PlutusData.bytes(ANCHOR_NAME), org.julclang.core.PlutusData.bytes(ANCHOR_HASH),
                org.julclang.core.PlutusData.bytes(HexFormat.of().parseHex(GENESIS)),
                org.julclang.core.PlutusData.bytes("asset-payments".getBytes(StandardCharsets.UTF_8)),
                org.julclang.core.PlutusData.bytes("mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII)),
                org.julclang.core.PlutusData.bytes(HexFormat.of().parseHex(FINGERPRINT)),
                org.julclang.core.PlutusData.bytes(HexFormat.of().parseHex(OPEN_SHARD_POLICY)),
                org.julclang.core.PlutusData.bytes(HexFormat.of().parseHex(EXIT_POLICY)),
                org.julclang.core.PlutusData.bytes(EXIT_HASH),
                org.julclang.core.PlutusData.bytes("ap/claim/".getBytes(StandardCharsets.US_ASCII)),
                org.julclang.core.PlutusData.bytes("ap/deposit/".getBytes(StandardCharsets.US_ASCII)),
                org.julclang.core.PlutusData.bytes("ap/x/".getBytes(StandardCharsets.US_ASCII)),
                org.julclang.core.PlutusData.bytes("ap/domain-status".getBytes(StandardCharsets.US_ASCII)),
                org.julclang.core.PlutusData.integer(16), org.julclang.core.PlutusData.integer(8),
                org.julclang.core.PlutusData.integer(OPEN_FLOOR),
                org.julclang.core.PlutusData.integer(AssetSettlementSettings.EXIT_DELAY_FLOOR_MS),
                org.julclang.core.PlutusData.integer(AssetSettlementSettings.EXIT_DELAY_CEILING_MS),
                org.julclang.core.PlutusData.integer(604_800_000L)};
    }

    private static Program template(String name) {
        try (InputStream in = Objects.requireNonNull(OpenVaultSettlementRuntimeTest.class.getResourceAsStream(
                "/META-INF/plutus/" + name + ".plutus.json"), name)) {
            Matcher matcher = CBOR_HEX.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + name);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ------------------------------------------------------------------ the shared L1

    final Map<String, Utxo> l1 = new LinkedHashMap<>();
    final List<AppMessage> bus = new ArrayList<>();
    final List<byte[]> submitted = java.util.Collections.synchronizedList(new ArrayList<>());
    /** Every transaction the nodes' evaluator ran, and whether all of its scripts succeeded. */
    final List<Boolean> evaluations = java.util.Collections.synchronizedList(new ArrayList<>());
    long now = NOW;
    int nextTx = 0x10;
    /** An address whose page reads fail in this node's view (Q19). */
    String unreadable;
    /** Outputs an apply adds to one read of {@code injectAt}, rolled back right after it (Q32). */
    String injectAt;
    final List<Utxo> injectOnce = new ArrayList<>();
    int injected;
    /** Every read of {@code injectAt} adds an output created after the named point (Q42: an apply on every read). */
    boolean injectAlways;
    /** The point-pinned reads this node's view served (Q40). */
    int pinnedReads;
    /** A store without the consistent address listing (Q48). */
    boolean noListing;
    /** An address whose listing's final check fails, the applied point unchanged (Q54: its deadline). */
    String staleListingAt;
    /** An address whose listing's final check fails once because the applied point moved (Q54). */
    String movedListingAt;
    /** The store names no block hash, so no snapshot can be taken (Q55). */
    boolean noPoint;
    /** An address whose listing's final check fails while the store stops naming its block hash (Q56). */
    String hashLostAt;
    /** An address whose listing's final check fails while the store names a malformed hash at the same slot (Q61). */
    String hashMalformedAt;
    String hashOverride;
    /** Acquiring the L1 view throws (Q58). */
    boolean viewThrows;
    /** Runs once right after the next pinned read (O19). */
    Runnable afterPinnedRead;
    /** An address holding {@code bigPages} full pages of outputs (Q38). */
    String bigAddress;
    int bigPages;

    void put(Utxo utxo) {
        l1.put(utxo.outpoint().txHash() + "#" + utxo.outpoint().index(), utxo);
    }

    static Utxo utxo(String txHash, int index, String address, long lovelace, List<AssetAmount> assets, byte[] datum,
                     String scriptHash) {
        return new Utxo(new Outpoint(txHash, index), address, BigInteger.valueOf(lovelace), assets, null, datum,
                scriptHash == null ? null : "00".repeat(5_000), scriptHash, false, 100, 10, "bb".repeat(32));
    }

    static List<AssetAmount> asset(AssetId asset, long quantity) {
        return List.of(new AssetAmount(HexFormat.of().formatHex(asset.policyId()),
                HexFormat.of().formatHex(asset.assetName()), BigInteger.valueOf(quantity)));
    }

    static byte[] serialize(PlutusData data) {
        try {
            return data.serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    String feeAddress() {
        return AddressProvider.getEntAddress(Credential.fromKey(Blake2bUtil.blake2bHash224(publicKey(FEE_SEED))),
                Networks.testnet()).getAddress();
    }

    /** The world: each lane's custody, the open vault's 16 shards, the anchor, the exit-mode thread, refs, fees. */
    void seed(long anchorHeight) {
        String open = enterprise(vaultHash);
        put(utxo("61".repeat(32), 0, open, 60_000_000, asset(LANE_A, 1_000_000),
                new LaneContinuationV1(LANE_A_ID, List.of()).encode(), null));
        put(utxo("61".repeat(32), 1, open, OPEN_FLOOR, List.of(), new LaneTopUpV1(LANE_A_ID).encode(), null));
        put(utxo("61".repeat(32), 2, open, 60_000_000, asset(LANE_B, 1_000_000),
                new LaneContinuationV1(LANE_B_ID, List.of()).encode(), null));
        put(utxo("61".repeat(32), 3, open, OPEN_FLOOR, List.of(), new LaneTopUpV1(LANE_B_ID).encode(), null));
        for (int shard = 0; shard < 16; shard++) {
            put(utxo("62".repeat(32), shard, enterprise(shardHash), 2_000_000,
                    asset(AssetId.ofHex(OPEN_SHARD_POLICY, String.format("%02x",
                            shard) + HexFormat.of().formatHex(vaultHash)), 1),
                    serialize(ConstrPlutusData.of(0, BigIntPlutusData.of(1), BigIntPlutusData.of(shard),
                            BytesPlutusData.of(new byte[32]))), null));
        }
        List<PlutusData> members = new ArrayList<>();
        TreeMap<String, byte[]> keys = new TreeMap<>();
        for (byte[] seed : List.of(OWNER_SEED, MEMBER_SEED)) {
            keys.put(HexFormat.of().formatHex(publicKey(seed)), publicKey(seed));
        }
        keys.values().forEach(key -> members.add(BytesPlutusData.of(key)));
        PlutusData anchor = ConstrPlutusData.of(0, BigIntPlutusData.of(2), BytesPlutusData.of(ANCHOR_NAME),
                BytesPlutusData.of(HexFormat.of().parseHex(GENESIS)), BytesPlutusData.of("asset-payments".getBytes()),
                BytesPlutusData.of("mpf-blake2b256-v1".getBytes()), BytesPlutusData.of(HexFormat.of().parseHex(
                        FINGERPRINT)), BigIntPlutusData.of(anchorHeight), BytesPlutusData.of(filled(32, 0x66)),
                BytesPlutusData.of(filled(32, 0x55)), ListPlutusData.builder().plutusDataList(members).build(),
                BigIntPlutusData.of(2), BigIntPlutusData.of(NOW - 60_000));
        put(utxo("63".repeat(32), 0, enterprise(ANCHOR_HASH), 2_000_000,
                asset(AssetId.of(HexFormat.of().parseHex(ANCHOR_POLICY), ANCHOR_NAME), 1), serialize(anchor), null));
        put(utxo("64".repeat(32), 0, enterprise(EXIT_HASH), 2_000_000,
                asset(AssetId.ofHex(EXIT_POLICY, HexFormat.of().formatHex(EXIT_HASH)), 1),
                        HexFormat.of().parseHex("d87980"), null));
        put(utxo("66".repeat(32), 0, feeAddress(), 40_000_000, List.of(), null, HexFormat.of().formatHex(vaultHash)));
        put(utxo("66".repeat(32), 1, feeAddress(), 20_000_000, List.of(), null, HexFormat.of().formatHex(shardHash)));
        put(utxo("66".repeat(32), 2, feeAddress(), 30_000_000, List.of(), null,
                HexFormat.of().formatHex(delegateHash)));
        put(utxo("60".repeat(32), 0, feeAddress(), 80_000_000, List.of(), null, null));
        put(utxo("60".repeat(32), 1, feeAddress(), 80_000_000, List.of(), null, null));
    }

    /** Applies a landed transaction to the L1: its inputs are spent and its outputs are new UTxOs. */
    void land(byte[] signed) throws Exception {
        Transaction tx = Transaction.deserialize(signed);
        String txId = TransactionUtil.getTxHash(tx);
        for (TransactionInput input : tx.getBody().getInputs()) {
            l1.remove(input.getTransactionId() + "#" + input.getIndex());
        }
        List<TransactionOutput> outputs = tx.getBody().getOutputs();
        for (int i = 0; i < outputs.size(); i++) {
            TransactionOutput out = outputs.get(i);
            List<AssetAmount> assets = new ArrayList<>();
            if (out.getValue().getMultiAssets() != null) {
                for (MultiAsset multi : out.getValue().getMultiAssets()) {
                    for (Asset token : multi.getAssets()) {
                        assets.add(new AssetAmount(multi.getPolicyId(), HexFormat.of().formatHex(
                                token.getNameAsBytes()), token.getValue()));
                    }
                }
            }
            put(utxo(txId, i, out.getAddress(), out.getValue().getCoin().longValueExact(), assets,
                    out.getInlineDatum() == null ? null : serialize(out.getInlineDatum()), null));
        }
    }

    interface TippedView extends UtxoState, org.yanoproject.api.rollback.RollbackCapableStore {
        @Override default String storeName() { return "test-utxo"; }

        @Override default long getRollbackFloorSlot() { return 0; }

        @Override default void rollbackToSlot(long slot) { throw new UnsupportedOperationException(); }
    }

    UtxoState view() {
        if (viewThrows) throw new IllegalStateException("the L1 view is not available");
        return new TippedView() {
            @Override public long getLatestAppliedSlot() { return now / 1_000; }

            @Override
            public AppliedPoint getLatestAppliedPoint() {
                return new AppliedPoint(now / 1_000, noPoint ? null
                        : hashOverride != null ? hashOverride : String.format("%064x", now / 1_000));
            }

            @Override
            public org.yanoproject.api.utxo.UtxoReadView openUtxoReadView(String subject, boolean credential,
                                                                          boolean descending) {
                if (noListing) throw new UnsupportedOperationException("Consistent UTxO listing unavailable");
                return new PagedReadView(this, subject, () -> {
                    if (subject.equals(staleListingAt)) {
                        throw new IllegalStateException("UTxO query time limit exceeded");
                    }
                    if (subject.equals(hashMalformedAt)) {
                        hashOverride = "zz"; // the same slot, a malformed hash: inconclusive
                        throw new IllegalStateException("UTxO read view is no longer current");
                    }
                    if (subject.equals(hashLostAt)) {
                        noPoint = true; // the same slot, its hash unknown: inconclusive
                        throw new IllegalStateException("UTxO read view is no longer current");
                    }
                    if (subject.equals(movedListingAt)) {
                        movedListingAt = null;
                        now += 1_000; // an apply landed: the applied point moved
                        throw new IllegalStateException("Canonical chain changed; retry UTxO query");
                    }
                });
            }

            @Override
            public <T> T readAtLatestAppliedPoint(java.util.function.Function<AppliedPoint, T> read) {
                pinnedReads++;
                T result = read.apply(getLatestAppliedPoint());
                Runnable after = afterPinnedRead;
                afterPinnedRead = null;
                if (after != null) after.run();
                return result;
            }

            @Override
            public List<Utxo> getUtxosByAddress(String address, int page, int count) {
                if (address.equals(unreadable)) throw new IllegalStateException("page read failed");
                if (address.equals(bigAddress)) {
                    if (page > bigPages) return List.of();
                    List<Utxo> full = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        full.add(new Utxo(new Outpoint(String.format("%064x", page), i), address,
                                BigInteger.valueOf(2_000_000), List.of(), null, null, null, null, false, 100, 10,
                                "bb".repeat(32)));
                    }
                    return full;
                }
                if (page > 1) return List.of();
                if (address.equals(injectAt) && injectAlways) {
                    injected++;
                    List<Utxo> listed = new ArrayList<>(l1.values().stream().filter(u -> u.address().equals(address))
                            .toList());
                    listed.add(new Utxo(new Outpoint("6d".repeat(32), injected), address, BigInteger.valueOf(2_000_000),
                            List.of(), null, null, null, null, false, now / 1_000 + 1, 101, "cd".repeat(32)));
                    return listed;
                }
                if (address.equals(injectAt) && !injectOnce.isEmpty()) {
                    // An apply landed during this read and is rolled back right after it (Q32).
                    List<Utxo> listed = new ArrayList<>(l1.values().stream().filter(u -> u.address().equals(address))
                            .toList());
                    listed.addAll(injectOnce);
                    injectOnce.clear();
                    injected++;
                    return listed;
                }
                return l1.values().stream().filter(u -> u.address().equals(address)).toList();
            }

            @Override public List<Utxo> getUtxosByPaymentCredential(String credential, int page, int count) {
                return List.of();
            }

            @Override public Optional<Utxo> getUtxo(Outpoint outpoint) {
                return Optional.ofNullable(l1.get(outpoint.txHash() + "#" + outpoint.index()));
            }

            @Override public List<Utxo> getOutputsByTxHash(String txHash) {
                return l1.values().stream().filter(u -> u.outpoint().txHash().equals(txHash)).toList();
            }

            @Override public boolean isEnabled() { return true; }
        };
    }

    ProtocolParams params() {
        ProtocolParams pp = new ProtocolParams();
        pp.setMinFeeA(44);
        pp.setMinFeeB(155_381);
        pp.setMaxTxSize(16_384);
        pp.setPriceMem(new java.math.BigDecimal("0.0577"));
        pp.setPriceStep(new java.math.BigDecimal("0.0000721"));
        pp.setMaxTxExMem("16500000");
        pp.setMaxTxExSteps("10000000000");
        pp.setCollateralPercent(new java.math.BigDecimal(150));
        pp.setCoinsPerUtxoSize("4310");
        pp.setMinFeeRefScriptCostPerByte(new java.math.BigDecimal(15));
        pp.setMaxCollateralInputs(3);
        pp.setProtocolMajorVer(11);
        pp.setProtocolMinorVer(0);
        LinkedHashMap<String, List<Long>> raw = new LinkedHashMap<>();
        // The devnet's PlutusV3 cost model (protocol version 11), which prices every builtin the scripts use.
        raw.put("PlutusV3", AssetSettlementTasksTest.PLUTUS_V3_COSTS);
        pp.setCostModelsRaw(raw);
        return pp;
    }

    /** The julc phase-2 evaluator over this L1 and the open vault's applied scripts; one slot per second from 0. */
    Result<List<EvaluationResult>> evaluate(byte[] cbor) throws Exception {
        Transaction tx = Transaction.deserialize(cbor);
        Set<com.bloxbean.cardano.client.api.model.Utxo> resolved = new HashSet<>();
        List<TransactionInput> all = new ArrayList<>(tx.getBody().getInputs());
        if (tx.getBody().getReferenceInputs() != null) all.addAll(tx.getBody().getReferenceInputs());
        for (TransactionInput input : all) {
            Utxo utxo = l1.get(input.getTransactionId() + "#" + input.getIndex());
            if (utxo != null) resolved.add(PayoutTxBuilder.utxo(NodeL1View.convert(utxo)));
        }
        UtxoSupplier supplier = new UtxoSupplier() {
            @Override
            public List<com.bloxbean.cardano.client.api.model.Utxo> getPage(String address, Integer count,
                                                                         Integer page, OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<com.bloxbean.cardano.client.api.model.Utxo> getTxOutput(String txHash, int index) {
                return Optional.ofNullable(l1.get(txHash + "#" + index)).map(NodeL1View::convert)
                        .map(PayoutTxBuilder::utxo);
            }
        };
        ProtocolParamsSupplier pp = this::params;
        return new JulcTransactionEvaluator(supplier, pp, hash -> Optional.ofNullable(scripts.get(hash)),
                new SlotConfig(0, 0, 1_000)).evaluateTx(cbor, resolved);
    }

    // ------------------------------------------------------------------ committed state

    /** A node's committed state, as the payments ledger answers the settlement and open-vault queries. */
    final class Ledger {
        final Map<Hash32, ClaimLeafV1> leaves = new LinkedHashMap<>();
        final Map<Hash32, SettlementRecords.ClaimStatusV1> status = new HashMap<>();
        final Map<Hash32, DepositRecordV1> deposits = new HashMap<>();
        /** The committed height the counters are read at; {@code onIndex} runs when the claim index is walked. */
        long height = 7;
        Runnable onIndex = () -> { };
        boolean exitMode;
        boolean exitModeUnreadable;
        boolean countersUnreadable;
        /** The vault whose counters name the covered height, which then cannot be read (Q65). */
        Hash32 coveredFrom;
        int flagReads;
        /** From this many exit-mode flag reads on, the lane list cannot be read (Q67). */
        int lanesFailFromFlagRead = Integer.MAX_VALUE;
        /** How often the doctor's gate was read (Q59), and what runs then (Q64). */
        int gateReads;
        Runnable onGate = () -> { };
        /** Runs when the record of {@code depositHook} is looked up (O22: a block landing mid-pass). */
        Hash32 depositHook;
        Runnable onDeposit = () -> { };
        final Set<Hash32> unresolvable = new HashSet<>();
        List<Hash32> lanes = List.of(LANE_A_ID, LANE_B_ID);
        final Map<Hash32, org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters> counters = new HashMap<>();

        void reserve(ClaimLeafV1 leaf) {
            leaves.put(leaf.claimId(), leaf);
            status.put(leaf.claimId(), SettlementRecords.ClaimStatusV1.reserved(leaf.claimId(), leaf.reservedHeight()));
        }

        void resolve(Hash32 claimId, SettlementRecords.ClaimStatus to, Hash32 txId) {
            status.put(claimId, status.get(claimId).resolve(to, txId, 600));
        }

        byte[] answer(String path, byte[] request) {
            return switch (path) {
                case SettlementQueries.CLAIM -> {
                    Hash32 id = Hash32.of(request);
                    yield SettlementQueries.encodeClaim(Optional.ofNullable(leaves.get(id)).map(ClaimLeafV1::encode),
                            Optional.ofNullable(status.get(id)).map(SettlementRecords.ClaimStatusV1::encode));
                }
                case SettlementQueries.DOMAIN_STATUS ->
                        new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 0, 0, 86_400_000L).encode();
                case SettlementQueries.CLAIM_COUNT -> {
                    onIndex.run();
                    yield SettlementQueries.encodeCount(leaves.size());
                }
                case SettlementQueries.VAULT_COUNTERS -> {
                    if (countersUnreadable) throw new IllegalStateException("unavailable");
                    // Q65: the read that names the covered height (the dedicated vault's counters, before any flag
                    // read of the attempt) fails.
                    if (Hash32.of(request).equals(coveredFrom) && flagReads % 2 == 0) {
                        throw new IllegalStateException("unavailable");
                    }
                    yield SettlementQueries.encodeCounters(height, counters.getOrDefault(Hash32.of(request),
                            org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters.ZERO));
                }
                case SettlementQueries.CLAIM_BY_SEQUENCE -> new ArrayList<>(leaves.keySet())
                        .get((int) SettlementQueries.decodeSequence(request)).bytes();
                case SettlementQueries.DEPOSIT -> {
                    if (Hash32.of(request).equals(depositHook)) onDeposit.run();
                    yield Optional.ofNullable(deposits.get(Hash32.of(request))).map(DepositRecordV1::encode)
                            .orElse(new byte[0]);
                }
                case SettlementQueries.REGISTRY -> registry(Hash32.of(request));
                case OpenVaultQueries.LANES -> {
                    if (flagReads >= lanesFailFromFlagRead) throw new IllegalStateException("unavailable");
                    yield PaymentsRecords.encodeLanes(lanes);
                }
                case OpenVaultQueries.EXIT_MODE -> {
                    flagReads++;
                    if (exitModeUnreadable) throw new IllegalStateException("unavailable");
                    yield exitMode ? new PaymentsRecords.ExitModeV1(Hash32.of(filled(32, 9)), Hash32.of(filled(32, 8)),
                            400, NOW - 1_000, 9).encode() : new byte[0];
                }
                case OpenVaultQueries.OPEN_VAULT_GATE -> {
                    gateReads++;
                    onGate.run();
                    yield new byte[0];
                }
                default -> new byte[0];
            };
        }

        byte[] registry(Hash32 id) {
            if (unresolvable.contains(id)) return new byte[0];
            AssetId asset = id.equals(LANE_A_ID) ? LANE_A : id.equals(LANE_B_ID) ? LANE_B : null;
            if (asset == null) return new byte[0];
            return new PaymentsRecords.RegistryEntryV1(id, asset, vaultHash, enterprise(vaultHash),
                    PaymentsRecords.AssetStatus.ACTIVE, 0, 3, asset == LANE_A ? "USDT" : "EURT", 6).encode();
        }
    }

    final class Node implements AppChainEffectContext {
        final byte[] seed;
        final Ledger ledger = new Ledger();
        BridgeDiffusionHandler handler;

        Node(byte[] seed) {
            this.seed = seed;
        }

        @Override public String chainId() { return CHAIN; }

        @Override
        public void diffuse(String topic, byte[] body) {
            synchronized (bus) {
                bus.add(AppMessage.builder().chainId(CHAIN).topic(topic).sender(publicKey(seed)).body(body).build());
            }
        }

        @Override
        public SignerProvider memberSigner() {
            return new SignerProvider() {
                @Override public byte[] sign(byte[] message) {
                    return CryptoConfiguration.INSTANCE.getSigningProvider().sign(message, seed);
                }

                @Override public byte[] publicKey() { return OpenVaultSettlementRuntimeTest.publicKey(seed); }
            };
        }

        @Override public Supplier<Set<String>> members() { return Set::of; }

        @Override public IntSupplier threshold() { return () -> 2; }

        @Override
        public AppQueryResult query(String path, byte[] request) {
            return new AppQueryResult(CHAIN, "asset-payments", 1, new byte[32], ledger.answer(path, request));
        }

        @Override public Supplier<UtxoState> l1UtxoView() { return OpenVaultSettlementRuntimeTest.this::view; }

        @Override
        public Supplier<ProtocolParams> protocolParams() {
            return OpenVaultSettlementRuntimeTest.this::params;
        }

        @Override
        public TxEvaluationGateway txEvaluation() {
            return new TxEvaluationGateway() {
                @Override public boolean isTransactionEvaluationAvailable() { return true; }

                @Override
                public List<TxEvaluationResult> evaluateTransaction(byte[] cbor) throws Exception {
                    Result<List<EvaluationResult>> result = evaluate(cbor);
                    evaluations.add(result.isSuccessful());
                    if (!result.isSuccessful()) throw new IllegalStateException(result.getResponse());
                    List<TxEvaluationResult> out = new ArrayList<>();
                    for (EvaluationResult units : result.getValue()) {
                        out.add(new TxEvaluationResult(units.getRedeemerTag().name().toLowerCase(java.util.Locale.ROOT),
                                units.getIndex(), units.getExUnits().getMem().longValueExact(),
                                units.getExUnits().getSteps().longValueExact()));
                    }
                    return out;
                }
            };
        }

        @Override
        public String submitTx(byte[] transactionCbor) {
            submitted.add(transactionCbor);
            try {
                return TransactionUtil.getTxHash(transactionCbor);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public void registerBridgeDiffusionHandler(BridgeDiffusionHandler handler) {
            this.handler = handler;
        }
    }

    // ------------------------------------------------------------------ settings, effects, co-sign bus

    Map<String, String> config(boolean owner) throws Exception {
        byte[] dedicatedShard = HexFormat.of().parseHex(DEDICATED_SHARD_POLICY);
        Map<String, String> config = new LinkedHashMap<>();
        config.put("domain.address-network-id", "0");
        config.put("domain.network-magic", "42");
        config.put("domain.chain-id", CHAIN);
        config.put("domain.genesis-id", GENESIS);
        config.put("vaults.0.asset", "f0".repeat(28) + ".5553444d");
        config.put("vaults.0.script-hash", HexFormat.of().formatHex(DEDICATED_HASH));
        config.put("vaults.0.address", enterprise(DEDICATED_HASH));
        config.put("vaults.0.shard-policy-id", DEDICATED_SHARD_POLICY);
        config.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(dedicatedShard));
        config.put("vaults.0.shard-address", enterprise(dedicatedShard));
        config.put("vaults.0.shard-seed", SettlementFixtures.seed(0xa2));
        config.put("vaults.0.script-ref", "67".repeat(32) + "#0");
        config.put("vaults.0.shard-script-ref", "67".repeat(32) + "#1");
        config.put("anchor.thread-policy-id", ANCHOR_POLICY);
        config.put("anchor.thread-asset-name", HexFormat.of().formatHex(ANCHOR_NAME));
        config.put("anchor.script-hash", HexFormat.of().formatHex(ANCHOR_HASH));
        config.put("anchor.genesis-id", GENESIS);
        config.put("anchor.application-id", "asset-payments");
        config.put("anchor.commitment-profile", "mpf-blake2b256-v1");
        config.put("anchor.format-fingerprint", FINGERPRINT);
        config.put("exit-mode.policy-id", EXIT_POLICY);
        config.put("exit-mode.script-hash", HexFormat.of().formatHex(EXIT_HASH));
        config.put("continuation-floor", "2000000");
        config.put("round-timeout-ms", "2000");
        config.put("slot.zero-time-ms", "0");
        config.put("slot.zero-slot", "0");
        config.put("slot.length-ms", "1000");
        config.put("open-vault.script-hash", HexFormat.of().formatHex(vaultHash));
        config.put("open-vault.address", enterprise(vaultHash));
        config.put("open-vault.shard-policy", OPEN_SHARD_POLICY);
        config.put("open-vault.shard-address", enterprise(shardHash));
        config.put("open-vault.shard-seed", SettlementFixtures.seed(0xa9));
        config.put("open-vault.backend", backend.id());
        config.put("open-vault.exit-delegate-hash", HexFormat.of().formatHex(delegateHash));
        config.put("open-vault.continuation-floor", Long.toString(OPEN_FLOOR));
        config.put("open-vault.script-ref", "66".repeat(32) + "#0");
        config.put("open-vault.shard-script-ref", "66".repeat(32) + "#1");
        config.put("open-vault.exit-delegate-script-ref", "66".repeat(32) + "#2");
        if (owner) {
            Path key = temp.resolve("fee.skey");
            Files.writeString(key, HexFormat.of().formatHex(FEE_SEED));
            config.put("owner", "true");
            config.put("fee-wallet.key-file", key.toString());
        }
        return config;
    }

    /** A product started an hour before {@code now}: past its startup grace, so it assembles at once. */
    AppEffectExecutor product(Node node, boolean owner) throws Exception {
        long at = now;
        now = at - 3_600_000L;
        try {
            return AssetSettlementExecutorFactory.create(config(owner), node, () -> now).getFirst();
        } finally {
            now = at;
        }
    }

    static PendingEffect effect(SettlementBatchV1 batch, int ordinal) {
        return PendingEffect.of(new EffectRecord(EffectRecord.RECORD_VERSION, CHAIN, 5, ordinal,
                SettlementBatchV1.EFFECT_TYPE, batch.encode(), SettlementBatchV1.scope(0), FinalityGate.APP_FINAL,
                ResultPolicy.CHAIN, 100, null));
    }

    static EffectExecutionContext attempt(int number, byte[] submittedRef) {
        return new EffectExecutionContext() {
            @Override public String chainId() { return CHAIN; }

            @Override public long tipHeight() { return 10; }

            @Override public long anchoredHeight() { return 10; }

            @Override public int attempt() { return number; }

            @Override public byte[] submittedRef() { return submittedRef; }

            @Override public Map<String, String> settings() { return Map.of(); }
        };
    }

    void pump(Node... nodes) {
        Thread pump = new Thread(() -> {
            long until = System.currentTimeMillis() + 60_000;
            int delivered = 0;
            while (System.currentTimeMillis() < until) {
                List<AppMessage> pending;
                synchronized (bus) {
                    pending = new ArrayList<>(bus.subList(delivered, bus.size()));
                }
                for (AppMessage message : pending) {
                    for (Node node : nodes) {
                        if (!Arrays.equals(publicKey(node.seed), message.getSender())) {
                            node.handler.onBridgeMessage(message);
                        }
                    }
                }
                delivered += pending.size();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        });
        pump.setDaemon(true);
        pump.start();
    }

    // ------------------------------------------------------------------ claims and the payout consumer

    /** A user claim of {@code lane} routed to {@code shard}: its real ClaimId, reserved at height 400. */
    static ClaimLeafV1 claim(AssetId lane, int shard, int seed) {
        Hash32 laneId = GatewayIds.laneId(DOMAIN, lane);
        byte[] recipient = new byte[29];
        recipient[0] = 0x60;
        System.arraycopy(filled(28, 0x80 + seed), 0, recipient, 1, 28);
        AssetValue value = AssetValue.single(lane, BigInteger.valueOf(100L + seed));
        BigInteger lovelace = BigInteger.valueOf(1_500_000);
        for (long sequence = 1_000L * seed; ; sequence++) {
            Hash32 id = GatewayIds.claimId(DOMAIN, laneId, ClaimKind.USER_WITHDRAWAL, new byte[] {1}, recipient, value,
                    lovelace, sequence);
            if (SettlementBatchV1.shardOf(id) == shard) {
                return new ClaimLeafV1(id, laneId, ClaimKind.USER_WITHDRAWAL, value, lovelace, recipient, 400,
                        NOW - 86_400_000L);
            }
        }
    }

    /** The payments ledger's payout side: PayoutConfirmation over both lanes, open-vault forms enabled. */
    static final class Consumer {
        final TreeMap<String, byte[]> state = new TreeMap<>();
        final AssetAccounts.Store store = new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(state.get(HexFormat.of().formatHex(key)));
            }

            @Override public void put(byte[] key, byte[] value) {
                state.put(HexFormat.of().formatHex(key), value);
            }

            @Override public void delete(byte[] key) {
                state.remove(HexFormat.of().formatHex(key));
            }
        };
        final byte[] prefix = "ap/".getBytes(StandardCharsets.US_ASCII);
        final PayoutConfirmation confirmation = new PayoutConfirmation(prefix, "payouts", DOMAIN, 86_400_000L,
                id -> id.equals(LANE_A_ID) ? Optional.of(new PayoutConfirmation.VaultBinding(LANE_A_ID, LANE_A))
                        : id.equals(LANE_B_ID) ? Optional.of(new PayoutConfirmation.VaultBinding(LANE_B_ID, LANE_B))
                        : Optional.empty(), true);
        final AssetAccounts accounts = new AssetAccounts(prefix, store);

        void reserve(ClaimLeafV1 leaf) {
            byte[] holder = filled(28, 0xa1);
            BigInteger amount = leaf.value().quantityOf(leaf.vaultId().equals(LANE_A_ID) ? LANE_A : LANE_B);
            accounts.credit(leaf.vaultId(), holder, holder, amount, leaf.vaultLovelace());
            accounts.reserve(leaf.vaultId(), holder, amount, leaf.vaultLovelace());
            confirmation.writeReserved(store, leaf);
        }

        List<PayoutConfirmation.Result> apply(List<L1Observation> observations, long height) {
            List<PayoutConfirmation.Result> results = new ArrayList<>();
            for (L1Observation observation : observations) {
                results.add(confirmation.apply(store, new PayoutConfirmation.ObservedPayout(observation.observerId(),
                        observation.transactionAnchor().transactionHash(), observation.eventOrdinal(),
                        observation.slot(), observation.blockHash(), observation.claim()), height, NOW));
            }
            return results;
        }
    }

    /** The payout observer's settings: the dedicated vault and the open-vault block. */
    Map<String, String> payoutSettings() throws Exception {
        Map<String, String> settings = new LinkedHashMap<>();
        config(false).forEach((key, value) -> {
            if (key.startsWith("domain.") || (key.startsWith("vaults.0.") && !key.endsWith("-ref"))) {
                settings.put(key, value);
            }
        });
        settings.put("open-vault.script-hash", HexFormat.of().formatHex(vaultHash));
        settings.put("open-vault.address", enterprise(vaultHash));
        settings.put("open-vault.shard-policy", OPEN_SHARD_POLICY);
        settings.put("open-vault.shard-address", enterprise(shardHash));
        settings.put("open-vault.shard-seed", SettlementFixtures.seed(0xa9));
        settings.put("open-vault.backend", backend.id());
        return settings;
    }

    /** The payout observer's observations of {@code signed}, parsed from real block bytes by the node's parser. */
    List<L1Observation> observe(byte[] signed, long blockNumber) throws Exception {
        byte[] bytes = L1BlockBytes.blockOf(blockNumber, SLOT_NOW + blockNumber, List.of(signed));
        Block block = L1BlockBytes.parse(bytes);
        assertThat(block.getTransactionBodies().getFirst().getTxHash())
                .isEqualTo(TransactionUtil.getTxHash(signed));
        return new AssetVaultPayoutObserver("payouts", payoutSettings()).observe(SLOT_NOW + blockNumber,
                filled(32, (int) blockNumber), block);
    }

    // ------------------------------------------------------------------ the scenario

    record Lane(List<ClaimLeafV1> claims, Hash32 txId) {
    }

    /** One lane batch from effect to PAID: build, co-sign, evaluate, submit, land, observe, confirm. */
    Lane settle(AppEffectExecutor executor, Node owner, Node member, Consumer consumer, AssetId lane, int ordinal,
                int seed, long blockNumber) throws Exception {
        List<ClaimLeafV1> claims = List.of(claim(lane, SHARD, seed), claim(lane, SHARD, seed + 1));
        for (ClaimLeafV1 leaf : claims) {
            owner.ledger.reserve(leaf);
            member.ledger.reserve(leaf);
            consumer.reserve(leaf);
        }
        PendingEffect effect = effect(new SettlementBatchV1(GatewayIds.laneId(DOMAIN, lane), SHARD,
                claims.stream().map(ClaimLeafV1::claimId).toList()), ordinal);
        int before = submitted.size();
        EffectExecution first = executor.execute(attempt(1, new byte[0]), effect);
        assertThat(first).as(((AssetSettlementExecutor) executor).lastOutcome())
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(submitted).hasSize(before + 1);
        byte[] signed = submitted.getLast();
        Transaction tx = Transaction.deserialize(signed);
        byte[] bodyHash = HexFormat.of().parseHex(TransactionUtil.getTxHash(tx));
        // Both members and the fee wallet signed the exact body; the anchor's members are the required signers.
        List<VkeyWitness> witnesses = tx.getWitnessSet().getVkeyWitnesses();
        assertThat(witnesses).hasSize(3);
        for (VkeyWitness witness : witnesses) {
            assertThat(CryptoConfiguration.INSTANCE.getSigningProvider().verify(witness.getSignature(), bodyHash,
                    witness.getVkey())).isTrue();
        }
        // The signed transaction, as submitted, passes every applied script.
        Result<List<EvaluationResult>> evaluation = evaluate(signed);
        assertThat(evaluation.isSuccessful()).as(String.valueOf(evaluation.getResponse())).isTrue();
        // Lane-bound: the redeemer and the continuation name the lane.
        TransactionOutput continuation = tx.getBody().getOutputs().get(claims.size());
        assertThat(LaneContinuationV1.decode(serialize(continuation.getInlineDatum()))).contains(
                new LaneContinuationV1(GatewayIds.laneId(DOMAIN, lane), claims.stream().map(ClaimLeafV1::claimId)
                        .toList()));

        land(signed);
        List<L1Observation> observations = observe(signed, blockNumber);
        assertThat(observations).singleElement().satisfies(observation -> {
            PayoutObservationV1 claim = (PayoutObservationV1) PayoutClaimV1.decode(observation.claim());
            assertThat(claim.openVault()).isTrue();
            assertThat(claim.vaultId()).isEqualTo(GatewayIds.laneId(DOMAIN, lane));
            assertThat(claim.shardIndex()).isEqualTo(SHARD);
        });
        List<PayoutConfirmation.Result> results = consumer.apply(observations, 600 + blockNumber);
        assertThat(results.getFirst().claims()).extracting(PayoutConfirmation.ClaimResult::outcome)
                .containsOnly(PayoutConfirmation.Outcome.PAID);
        for (ClaimLeafV1 leaf : claims) {
            assertThat(consumer.confirmation.claimStatus(consumer.store, leaf.claimId()).orElseThrow().status())
                    .isEqualTo(SettlementRecords.ClaimStatus.PAID);
            owner.ledger.resolve(leaf.claimId(), SettlementRecords.ClaimStatus.PAID, Hash32.of(bodyHash));
            member.ledger.resolve(leaf.claimId(), SettlementRecords.ClaimStatus.PAID, Hash32.of(bodyHash));
        }
        byte[] ref = ((EffectExecution.Submitted) first).externalRef();
        assertThat(executor.execute(attempt(2, ref), effect)).isInstanceOf(EffectExecution.Confirmed.class);
        return new Lane(claims, Hash32.of(bodyHash));
    }

    @Test
    void twoLaneBatchesOnOneShardSettleThroughTheRuntimeAndConfirmPaid() throws Exception {
        init(OpenVaultBackend.AIKEN).runTwoLanes();
    }

    @Test
    void twoLaneBatchesSettleOnTheJulcBackendToo() throws Exception {
        init(OpenVaultBackend.JULC).runTwoLanes();
    }

    void runTwoLanes() throws Exception {
        seed(500);
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        AppEffectExecutor executor = product(owner, true);
        product(member, false);
        pump(owner, member);
        Consumer consumer = new Consumer();

        Lane a = settle(executor, owner, member, consumer, LANE_A, 0, 1, 1);
        // Lane B's batch on the same shard spends the shard output lane A's Settle left: its mirror is the union.
        Lane b = settle(executor, owner, member, consumer, LANE_B, 1, 5, 2);
        Transaction second = Transaction.deserialize(submitted.getLast());
        Utxo shardAfterA = l1.values().stream().filter(u -> u.outpoint().txHash().equals(a.txId().hex())
                && u.address().equals(enterprise(shardHash))).findFirst().orElse(null);
        assertThat(shardAfterA).as("lane B spent the shard output of lane A's Settle").isNull();
        assertThat(second.getBody().getInputs()).anyMatch(input -> input.getTransactionId().equals(a.txId().hex()));
        assertThat(b.txId()).isNotEqualTo(a.txId());
        assertThat(evaluations).isNotEmpty().allMatch(Boolean::booleanValue);
    }

    @Test
    void aMemberRefusesASettleWhoseClaimLeafIsOfAnotherLaneUnderTheLanesRedeemer() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        AppEffectExecutor executor = product(owner, true);
        product(member, false);
        pump(owner, member);
        ClaimLeafV1 leaf = claim(LANE_A, SHARD, 9);
        owner.ledger.reserve(leaf);
        // The member's committed leaf for this claim id names lane B: under lane A's redeemer it is refused.
        member.ledger.reserve(new ClaimLeafV1(leaf.claimId(), LANE_B_ID, leaf.kind(), leaf.value(),
                leaf.vaultLovelace(), leaf.recipient(), leaf.reservedHeight(), leaf.reservedAtMs()));
        PendingEffect effect = effect(new SettlementBatchV1(LANE_A_ID, SHARD, List.of(leaf.claimId())), 0);
        EffectExecution result = executor.execute(attempt(1, new byte[0]), effect);
        assertThat(result).isInstanceOf(EffectExecution.Failed.class);
        assertThat(((EffectExecution.Failed) result).reason()).contains("co-sign round incomplete");
        assertThat(submitted).isEmpty();

        // The member's own check of the owner's request names the reason.
        byte[] request = bus.stream().filter(message -> Arrays.equals(message.getSender(), publicKey(OWNER_SEED)))
                .filter(message -> AssetCosignService.TOPIC_SIGN.equals(message.getTopic()))
                .map(AppMessage::getBody).findFirst().map(AssetCosignService::decodeRequest).orElseThrow();
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config(false));
        NodeL1View view = new NodeL1View(this::view);
        CommittedClaims memberState = new CommittedClaims((path, body) -> member.ledger.answer(path, body));
        SettleBodyCheck.Outcome outcome = AssetSettlementExecutorFactory.bodyCheck(settings, view, memberState,
                Blake2bUtil.blake2bHash224(publicKey(MEMBER_SEED)), member, () -> now).apply(request);
        assertThat(outcome).isInstanceOf(SettleBodyCheck.Refused.class);
        assertThat(((SettleBodyCheck.Refused) outcome).refusal().detail()).contains("another lane");
    }

    @Test
    void aLaneDepositIsAcceptedThroughTheCosignPath() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true);
        product(member, false);
        pump(owner, member);
        String deposit = "68".repeat(32);
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), new Address(feeAddress()).getBytes(), filled(28, 0xc1))
                .encode();
        put(utxo(deposit, 0, enterprise(vaultHash), 1_400_000, asset(LANE_B, 700), datum, null));
        Hash32 depositId = GatewayIds.depositId(LANE_B_ID, Hash32.ofHex(deposit), 0);
        DepositRecordV1 record = new DepositRecordV1(depositId, LANE_B_ID, Hash32.ofHex(deposit), 0, SLOT_NOW - 600,
                450, VaultOutputShape.DEPOSIT, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE,
                filled(28, 0xa1), BigInteger.valueOf(700), BigInteger.valueOf(1_400_000), 0, Hash32.of(filled(32, 5)),
                BigInteger.valueOf(700), BigInteger.valueOf(1_400_000));
        owner.ledger.deposits.put(depositId, record);
        member.ledger.deposits.put(depositId, record);

        String outcome = executor.acceptor().orElseThrow().runOnce();
        assertThat(outcome).contains("accepted (co-signed) 1 deposits");
        byte[] signed = submitted.getLast();
        Transaction tx = Transaction.deserialize(signed);
        assertThat(tx.getWitnessSet().getVkeyWitnesses()).hasSize(3);
        Result<List<EvaluationResult>> evaluation = evaluate(signed);
        assertThat(evaluation.isSuccessful()).as(String.valueOf(evaluation.getResponse())).isTrue();
        TransactionOutput continuation = tx.getBody().getOutputs().getFirst();
        assertThat(LaneContinuationV1.decode(serialize(continuation.getInlineDatum())))
                .contains(new LaneContinuationV1(LANE_B_ID, List.of()));
        // V25: the 1,400,000 deposit does not cover the continuation's min-UTxO; the fee wallet adds the rest.
        assertThat(continuation.getValue().getCoin()).isGreaterThanOrEqualTo(BigInteger.valueOf(1_400_000));
        assertThat(continuation.getValue().getMultiAssets()).singleElement().satisfies(multi -> assertThat(
                multi.getAssets().getFirst().getValue()).isEqualTo(BigInteger.valueOf(700)));
    }

    // ------------------------------------------------------------------ review round 1 (Q1, Q9, Q10, O4)

    /** Q1: after the freeze, or with an unreadable flag on this open-vault domain, members refuse any request. */
    @Test
    void membersRefuseEveryRequestOnceTheFreezeIsRecordedOrUnreadable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        AppEffectExecutor executor = product(owner, true);
        product(member, false);
        pump(owner, member);
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config(false));
        NodeL1View view = new NodeL1View(this::view);
        CommittedClaims memberState = new CommittedClaims((path, body) -> member.ledger.answer(path, body));
        var check = AssetSettlementExecutorFactory.bodyCheck(settings, view, memberState,
                Blake2bUtil.blake2bHash224(publicKey(MEMBER_SEED)), member, () -> now);
        // The check refuses before it even decodes the request: dedicated vault or lane alike.
        member.ledger.exitMode = true;
        assertThat(((SettleBodyCheck.Refused) check.apply(new byte[] {0x00})).refusal().detail())
                .contains("exit-mode freeze");
        member.ledger.exitMode = false;
        member.ledger.exitModeUnreadable = true;
        assertThat(((SettleBodyCheck.Refused) check.apply(new byte[] {0x00})).refusal().detail())
                .contains("cannot be confirmed");

        // The owner stops building Settles, recorded or unreadable alike.
        ClaimLeafV1 leaf = claim(LANE_A, SHARD, 3);
        owner.ledger.reserve(leaf);
        owner.ledger.exitMode = true;
        EffectExecution stopped = executor.execute(attempt(1, new byte[0]), effect(new SettlementBatchV1(LANE_A_ID,
                SHARD, List.of(leaf.claimId())), 0));
        assertThat(stopped).isInstanceOf(EffectExecution.Retry.class);
        assertThat(((AssetSettlementExecutor) executor).lastOutcome()).contains("Settle stops");
        assertThat(submitted).isEmpty();
    }

    ReconciliationTask reconciliation(Node node) throws Exception {
        return reconciliation(node, Map.of());
    }

    ReconciliationTask reconciliation(Node node, Map<String, String> extra) throws Exception {
        Map<String, String> config = config(false);
        config.putAll(extra);
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config);
        return new ReconciliationTask(new NodeL1View(this::view),
                new CommittedClaims((path, body) -> node.ledger.answer(path, body)), settings.pins(), Optional.empty(),
                () -> now, Optional.of(settings));
    }

    static org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters owes(long quantity, long lovelace) {
        return new org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters(BigInteger.valueOf(quantity),
                BigInteger.ZERO, BigInteger.valueOf(quantity), BigInteger.ZERO, BigInteger.valueOf(lovelace),
                BigInteger.ZERO, BigInteger.valueOf(lovelace), BigInteger.ZERO);
    }

    /** Q9: committed state that moves during the open-vault pass is read again, never compared across heights. */
    @Test
    void anOpenVaultPassIsReadAtOneCommittedHeight() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        int[] walks = {0};
        node.ledger.onIndex = () -> {
            if (walks[0]++ == 1) node.ledger.height++; // the first open-vault walk races a new block
        };
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        List<VaultReconciliation.Report> open = task.lastReports().stream()
                .filter(report -> report.vaultId().equals(LANE_A_ID) || report.vaultId().equals(LANE_B_ID)).toList();
        assertThat(open).as(open.toString()).extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.BALANCED);
        assertThat(open).allMatch(report -> report.height() == node.ledger.height);
        assertThat(walks[0]).isGreaterThan(2);
    }

    /** Q10 (O2): a listed lane this node cannot resolve makes the whole open-vault pass UNAVAILABLE. */
    @Test
    void anUnresolvableListedLaneMakesTheOpenVaultUnavailable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.unresolvable.add(LANE_B_ID);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        Hash32 dedicated = settingsDedicatedId();
        List<VaultReconciliation.Report> open = task.lastReports().stream()
                .filter(report -> !report.vaultId().equals(dedicated)).toList();
        assertThat(open).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(open).extracting(VaultReconciliation.Report::vaultId).contains(LANE_A_ID, LANE_B_ID);
    }

    Hash32 settingsDedicatedId() throws Exception {
        return AssetSettlementSettings.parse(config(false)).pins().getFirst().vaultId();
    }

    /**
     * O4: a relaying non-owner counts its delay for a lane deposit from when it first saw the record CREDITED (a
     * CLAIM_DEPOSIT can credit a deposit long after it landed), not from the deposit's L1 slot.
     */
    @Test
    void aRelayersDelayForAClaimedDepositCountsFromTheCredit() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node relayer = new Node(MEMBER_SEED);
        Map<String, String> config = config(false);
        Path key = temp.resolve("relayer.skey");
        Files.writeString(key, HexFormat.of().formatHex(filled(32, 0x47)));
        config.put("exit-relayer.enabled", "true");
        config.put("exit-relayer.fee-wallet.key-file", key.toString());
        config.put("accept.interval-ms", "60000");
        config.put("accept.relayer-delay-ms", "600000");
        long at = now;
        now = at - 3_600_000L;
        AssetSettlementExecutorFactory.CosignOnly product;
        try {
            product = (AssetSettlementExecutorFactory.CosignOnly) AssetSettlementExecutorFactory.create(config,
                    relayer, () -> now).getFirst();
        } finally {
            now = at;
        }
        DepositAcceptor acceptor = product.acceptor().orElseThrow();
        relayer.ledger.height = 440;
        assertThat(acceptor.runOnce()).isNotEmpty(); // the relayer has watched committed height 440 from now on
        // 80 lane deposits that landed a day ago, all claimed (credited) at height 450, after a minute.
        now += 60_000;
        relayer.ledger.height = 450;
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), new Address(feeAddress()).getBytes(), filled(28, 0xc1))
                .encode();
        for (int i = 0; i < 80; i++) {
            String deposit = String.format("%064x", 0x6900 + i);
            put(utxo(deposit, 0, enterprise(vaultHash), 2_000_000, asset(LANE_A, 70 + i), datum, null));
            Hash32 depositId = GatewayIds.depositId(LANE_A_ID, Hash32.ofHex(deposit), 0);
            relayer.ledger.deposits.put(depositId, new DepositRecordV1(depositId, LANE_A_ID, Hash32.ofHex(deposit),
                    0, SLOT_NOW - 86_400, 450, VaultOutputShape.DEPOSIT, DepositRecordV1.Status.CREDITED,
                    DepositAdmission.Reason.NONE, filled(28, 0xa1), BigInteger.valueOf(70 + i),
                    BigInteger.valueOf(2_000_000), 0, Hash32.of(filled(32, 5)), BigInteger.valueOf(70 + i),
                    BigInteger.valueOf(2_000_000)));
        }
        // One outcome per vault: the dedicated vault, lane A, lane B. The credit is fresh, whatever the L1 slot...
        assertThat(acceptor.runOnce().split("; ")[1]).isEqualTo("nothing to accept");
        now += 300_000;
        relayer.ledger.height = 460;
        assertThat(acceptor.runOnce().split("; ")[1]).isEqualTo("nothing to accept");
        // ...and the delay counts from the pass that first saw height 450, for every one of the 80 deposits.
        now += 300_001;
        assertThat(acceptor.runOnce().split("; ")[1]).isNotEqualTo("nothing to accept");
    }

    @Test
    void theHeightClockMapsACreditHeightToTheFirstPassThatSawIt() {
        DepositAcceptor.HeightClock clock = new DepositAcceptor.HeightClock();
        long delay = 1_000_000;
        clock.observe(10, 1_000, delay);
        clock.observe(10, 2_000, delay);
        clock.observe(15, 3_000, delay);
        assertThat(clock.timeOf(10, 9_000)).isEqualTo(1_000);
        assertThat(clock.timeOf(12, 9_000)).isEqualTo(3_000);
        assertThat(clock.timeOf(16, 9_000)).isEqualTo(9_000);
        assertThat(clock.timeOf(3, 9_000)).isEqualTo(1_000);
    }

    /**
     * Q27: a 7-day relayer delay with 1-minute passes. The credit's observation is kept until its delay has elapsed,
     * so the delay does expire, and the retained observations stay within delay / interval + 2.
     */
    @Test
    void aSevenDayDelayExpiresWithOneMinutePasses() {
        DepositAcceptor.HeightClock clock = new DepositAcceptor.HeightClock();
        long delay = 7 * 86_400_000L;
        long interval = 60_000;
        long t0 = 1_000_000_000L;
        long creditHeight = 100;
        long now = t0;
        long height = creditHeight;
        int passes = (int) (delay / interval) + 1;
        for (int pass = 0; pass <= passes + 50; pass++) {
            clock.observe(height++, now, delay);
            assertThat(clock.size()).isLessThanOrEqualTo((int) (delay / interval) + 2);
            boolean elapsed = clock.timeOf(creditHeight, now) + delay <= now;
            assertThat(elapsed).isEqualTo(now - t0 >= delay);
            now += interval;
        }
    }

    /** The exit-mode decision (D16 r12): in EXIT every address reports EXIT_MODE, never a shortfall verdict. */
    @Test
    void anExitModePassReportsExitModeAndNeverADiscrepancy() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        // Counters that custody could never cover: in NORMAL this would be a DISCREPANCY.
        node.ledger.counters.put(LANE_A_ID, owes(9_000_000, 600_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(9_000_000, 600_000_000));
        node.ledger.exitMode = true;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).notes().getFirst()).contains("frozen at height 400");
        node.ledger.exitMode = false;
        task.runOnce();
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
    }

    /** Q18: with no lane listed, the open vault's bucket reports the real committed height. */
    @Test
    void zeroLanesReportTheRealHeight() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.lanes = List.of();
        node.ledger.height = 42;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        VaultReconciliation.Report bucket = task.lastReports().stream()
                .filter(r -> r.vaultId().equals(GatewayIds.openVaultId(DOMAIN))).findFirst().orElseThrow();
        assertThat(bucket.height()).isEqualTo(42);
        assertThat(bucket.verdict()).isNotEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
    }

    /** Q19: a shard address this node cannot read whole makes the pass UNAVAILABLE, never a silent skip. */
    @Test
    void anUnreadableShardAddressIsUnavailable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        unreadable = enterprise(shardHash);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(task.lastReports().stream().filter(r -> r.vaultId().equals(LANE_A_ID)).findFirst().orElseThrow()
                .verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
    }

    VaultReconciliation.Report report(ReconciliationTask task, Hash32 id) {
        return task.lastReports().stream().filter(r -> r.vaultId().equals(id)).findFirst().orElseThrow();
    }

    /** Puts the exit-mode thread in EXIT in this node's own L1 view. */
    void threadInExit() {
        PlutusData exit = ConstrPlutusData.of(1, BytesPlutusData.of(filled(32, 0x55)), BigIntPlutusData.of(400),
                BigIntPlutusData.of(NOW - 1_000));
        put(utxo("64".repeat(32), 0, enterprise(EXIT_HASH), 2_000_000, asset(AssetId.ofHex(EXIT_POLICY,
                HexFormat.of().formatHex(EXIT_HASH)), 1),
                serialize(exit), null));
    }

    /** D16 r12: the exit-mode report of the open address is its raw custody per unit, deposits and junk included. */
    @Test
    void anExitModePassReportsRawCustodyPerAddress() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.exitMode = true;
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), new Address(feeAddress()).getBytes(), filled(28, 0xc1))
                .encode();
        AssetId unlisted = AssetId.ofHex("7d".repeat(28), "4e455754");
        put(utxo("6a".repeat(32), 0, enterprise(vaultHash), 2_000_000, asset(LANE_A, 70), datum, null));
        put(utxo("6b".repeat(32), 0, enterprise(vaultHash), 3_000_000, asset(unlisted, 5), datum, null));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        VaultReconciliation.Report open = report(task, GatewayIds.openVaultId(DOMAIN));
        assertThat(open.verdict()).isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(open.outputs()).isEqualTo(6);
        Map<String, BigInteger> totals = new TreeMap<>();
        open.units().forEach(unit -> totals.put(unit.unit(), unit.l1Total()));
        assertThat(totals).containsEntry(LANE_A.toString(), BigInteger.valueOf(1_000_070))
                .containsEntry(LANE_B.toString(), BigInteger.valueOf(1_000_000))
                .containsEntry(unlisted.toString(), BigInteger.valueOf(5))
                .containsEntry("lovelace", BigInteger.valueOf(2 * 60_000_000L + 2 * OPEN_FLOOR + 5_000_000));
        assertThat(report(task, settingsDedicatedId()).verdict()).isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
    }

    /** D16 r12: in exit mode a failed read of one address makes only that address UNAVAILABLE. */
    @Test
    void inExitModeAFailedAddressReadIsUnavailableAlone() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.exitMode = true;
        unreadable = enterprise(DEDICATED_HASH);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(report(task, settingsDedicatedId()).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).verdict())
                .isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        // Q50: an address-scoped row with the point and the reason, and no totals or accounting fields.
        Map<String, Object> row = report(task, settingsDedicatedId()).toMap();
        assertThat(row).containsEntry("status", "UNAVAILABLE")
                .containsEntry("address", HexFormat.of().formatHex(new Address(enterprise(DEDICATED_HASH)).getBytes()))
                .containsEntry("l1Slot", now / 1_000).containsKey("reason")
                .doesNotContainKeys("units", "lovelace", "outputs", "verdict", "asset");
        assertThat((String) row.get("reason")).contains("page read failed");
    }

    /**
     * Q23 (O14): the exit mode is read at the pass's height. This node's own L1 view of the thread in EXIT is exit
     * mode too; a flag that cannot be read and an L1 thread in NORMAL leave no verdict at all; a flag that moves during
     * the pass is read again.
     */
    @Test
    void theExitModeIsEstablishedAtThePassesHeightOrNoVerdictIsGiven() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(9_000_000, 600_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(9_000_000, 600_000_000));
        ReconciliationTask task = reconciliation(node);

        node.ledger.exitModeUnreadable = true;
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);

        threadInExit();
        task.runOnce();
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).verdict())
                .isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(task.lastReports()).extracting(VaultReconciliation.Report::verdict)
                .doesNotContain(VaultReconciliation.Verdict.DISCREPANCY);
    }

    @Test
    void anExitModeFlagThatMovesDuringThePassIsReadAgain() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(9_000_000, 600_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(9_000_000, 600_000_000));
        int[] walks = {0};
        node.ledger.onIndex = () -> {
            if (walks[0]++ == 0) node.ledger.exitMode = true; // the freeze lands mid-pass
        };
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).verdict())
                .isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(walks[0]).isGreaterThan(0);
    }

    /** Q30: a thread lookup that cannot complete, with the ledger flag not set, suppresses every verdict. */
    @Test
    void anUnknownThreadWithoutTheLedgerFlagSuppressesEveryVerdict() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(9_000_000, 600_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(9_000_000, 600_000_000));
        unreadable = enterprise(EXIT_HASH);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
        // The ledger's recorded freeze alone establishes exit mode.
        node.ledger.exitMode = true;
        task.runOnce();
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).verdict())
                .isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
    }

    /**
     * Q32: an apply that lands during the open address's read and is rolled back to the same point P right after it
     * leaves the point unchanged before and after; the output it created post-dates P, so the read is detected and
     * taken again, and the lane balances instead of showing the apply's output.
     */
    @Test
    void anApplyAndRollbackToTheSamePointDuringAReadIsDetected() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        injectAt = enterprise(vaultHash);
        injectOnce.add(new Utxo(new Outpoint("6c".repeat(32), 0), enterprise(vaultHash),
                BigInteger.valueOf(5_000_000), asset(LANE_A, 9),
                null, new LaneContinuationV1(LANE_A_ID, List.of()).encode(), null, null, false, now / 1_000 + 1,
                101, "cc".repeat(32)));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(injected).isEqualTo(1);
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        assertThat(report(task, LANE_A_ID).units().getFirst().accepted()).isEqualTo(BigInteger.valueOf(1_000_000));
    }

    /**
     * Q40 (Q25, O16): every L1 read of a pass (the thread, the dedicated vault and its shards, the open address and its
     * shards) is taken inside ONE point-pinned read, in normal mode and in exit mode.
     */
    @Test
    void everyL1ReadOfAPassSharesOnePinnedRead() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        assertThat(pinnedReads).isEqualTo(1);
        node.ledger.exitMode = true;
        task.runOnce();
        assertThat(report(task, GatewayIds.openVaultId(DOMAIN)).verdict())
                .isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(pinnedReads).isEqualTo(2);
    }

    /**
     * Q38, Q48, O21: an address is read until exhaustion inside the one pinned read, up to the configured per-address
     * cap; over the default cap (the host listing's own bound) it is unreadable with the reason, never truncated.
     */
    @Test
    void aPinnedSnapshotReadsEveryPageWithoutACap() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        bigAddress = enterprise(DEDICATED_HASH);
        bigPages = NodeL1View.MAX_CUSTODY_SCAN / NodeL1View.PAGE + 2;
        byte[] raw = new Address(bigAddress).getBytes();
        Optional<NodeL1View.L1Snapshot> snapshot = new NodeL1View(this::view).snapshot(List.of(raw), 1_000_000);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().at(raw).orElseThrow()).hasSize(bigPages * NodeL1View.PAGE);
        assertThat(pinnedReads).isEqualTo(1);
        NodeL1View.L1Snapshot capped = new NodeL1View(this::view).snapshot(List.of(raw)).orElseThrow();
        assertThat(capped.at(raw)).isEmpty();
        assertThat(capped.failure(raw)).contains("more than 100000 outputs");
    }

    /**
     * O19 (Q51): a deposit credited between the L1 snapshot and lane A's committed reads (committed state newer than
     * the height the snapshot covers) is not a DISCREPANCY: lane A is read again against a fresh snapshot, which holds
     * the deposit. Without the deposit on L1 at all, the newer shortfall is UNAVAILABLE, never an alert.
     */
    @Test
    void aDepositCreditedAfterTheSnapshotIsNoDiscrepancy() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        String deposit = "6e".repeat(32);
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), new Address(feeAddress()).getBytes(), filled(28, 0xc1))
                .encode();
        Hash32 depositId = GatewayIds.depositId(LANE_A_ID, Hash32.ofHex(deposit), 0);
        Runnable credit = () -> {
            put(utxo(deposit, 0, enterprise(vaultHash), 1_400_000, asset(LANE_A, 700), datum, null));
            node.ledger.deposits.put(depositId, new DepositRecordV1(depositId, LANE_A_ID, Hash32.ofHex(deposit), 0,
                    SLOT_NOW - 600, 8, VaultOutputShape.DEPOSIT, DepositRecordV1.Status.CREDITED,
                    DepositAdmission.Reason.NONE, filled(28, 0xa1), BigInteger.valueOf(700),
                    BigInteger.valueOf(1_400_000), 0, Hash32.of(filled(32, 5)), BigInteger.valueOf(700),
                    BigInteger.valueOf(1_400_000)));
            node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
            node.ledger.height = 8;
        };
        afterPinnedRead = credit;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(report(task, LANE_A_ID).verdict()).as(report(task, LANE_A_ID).toString())
                .isEqualTo(VaultReconciliation.Verdict.BALANCED);
        assertThat(pinnedReads).isGreaterThan(1);
    }

    /**
     * O19: a shortfall whose committed state is newer than every snapshot taken (the ledger advances between each
     * snapshot and the committed reads) is UNAVAILABLE after a bounded retry, never a DISCREPANCY.
     */
    @Test
    void aNewerShortfallTheSnapshotNeverCoversIsUnavailable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node other = new Node(MEMBER_SEED);
        other.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        other.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        Runnable[] advance = new Runnable[1];
        advance[0] = () -> {
            other.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
            other.ledger.height++;
            afterPinnedRead = advance[0];
        };
        afterPinnedRead = advance[0];
        ReconciliationTask lagging = reconciliation(other);
        lagging.runOnce();
        assertThat(report(lagging, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(lagging, LANE_A_ID).notes())
                .anyMatch(note -> note.contains("committed state newer than the L1 snapshot"));
        assertThat(pinnedReads).isEqualTo(ReconciliationTask.ATTEMPTS);
        assertThat(report(lagging, LANE_A_ID).notes()).noneMatch(note -> note.contains("persistent"));
        // O24: the same unit exhausting the retakes on consecutive passes is marked persistent.
        String summary = lagging.runOnce();
        assertThat(report(lagging, LANE_A_ID).notes()).anyMatch(note -> note.contains("persistent"));
        assertThat(report(lagging, settingsDedicatedId()).notes()).noneMatch(note -> note.contains("persistent"));
        // Q63: the task summary names the persistence.
        // Q66: by unit, naming the lane; its healthy sibling lane is never described as persistent.
        assertThat(summary).contains("vault " + LANE_A_ID + " UNAVAILABLE (persistent, open vault "
                + GatewayIds.openVaultId(DOMAIN) + ")");
        assertThat(summary).doesNotContain("vault " + LANE_B_ID + " UNAVAILABLE (persistent");
        assertThat(report(lagging, LANE_B_ID).notes()).noneMatch(note -> note.contains("persistent"));

        // Q62: a converged pass (traffic pauses; the shortfall is then read at the covered height) resets it, so the
        // next exhausted pass is not persistent, and the one after it is again.
        afterPinnedRead = null;
        lagging.runOnce();
        assertThat(report(lagging, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
        afterPinnedRead = advance[0];
        lagging.runOnce();
        assertThat(report(lagging, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(lagging, LANE_A_ID).notes()).noneMatch(note -> note.contains("persistent"));
        lagging.runOnce();
        assertThat(report(lagging, LANE_A_ID).notes()).anyMatch(note -> note.contains("persistent"));
    }

    /**
     * Q67, Q68: an exhausted pass builds its UNAVAILABLE rows from its final attempt's reports, so a lane list that can
     * no longer be read afterwards drops no row, persistence WARN or summary marker; the lane's note names its open
     * vault as the persistent unit and the lane as this pass's trigger.
     */
    @Test
    void anExhaustedPassKeepsEveryRowOfItsFinalAttempt() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        Runnable[] advance = new Runnable[1];
        advance[0] = () -> {
            node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
            node.ledger.height++;
            afterPinnedRead = advance[0];
        };
        afterPinnedRead = advance[0];
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        // The second pass exhausts its retakes; the lane list fails right after its final attempt's last flag read.
        node.ledger.lanesFailFromFlagRead = node.ledger.flagReads + 2 * ReconciliationTask.ATTEMPTS;
        String summary = task.runOnce();
        Hash32 open = GatewayIds.openVaultId(DOMAIN);
        assertThat(task.lastReports()).extracting(VaultReconciliation.Report::vaultId)
                .contains(LANE_A_ID, LANE_B_ID, open);
        assertThat(report(task, LANE_A_ID).notes()).contains(ReconciliationTask.PERSISTENT + "the open vault " + open
                + " has been short above the L1 snapshot on consecutive passes; this lane triggered the retake on"
                + " this pass");
        assertThat(report(task, LANE_B_ID).notes()).noneMatch(note -> note.startsWith(ReconciliationTask.PERSISTENT));
        assertThat(summary).contains("vault " + LANE_A_ID + " UNAVAILABLE (persistent, open vault " + open + ")");
    }

    /**
     * Q65: a covered height that cannot be read keeps the conservative UNAVAILABLE with its own reason, and never
     * counts toward persistence, however many passes it lasts.
     */
    @Test
    void anUnknownCoveredHeightIsUnavailableButNeverPersistent() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000)); // a credit no L1 output backs
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        node.ledger.coveredFrom = settingsDedicatedId();
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(ReconciliationTask.ATTEMPTS);
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).notes()).anyMatch(note -> note.contains("covered height unknown"));
        String summary = task.runOnce();
        assertThat(report(task, LANE_A_ID).notes()).noneMatch(note -> note.contains("persistent"));
        assertThat(summary).doesNotContain("persistent");
    }

    /**
     * Q60: an attempt whose snapshot fails after an earlier attempt acquired one leaves no point on the rows: a
     * discarded attempt's point is never reported.
     */
    @Test
    void aFailedRetakeCarriesNoDiscardedPoint() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        afterPinnedRead = () -> {
            node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
            node.ledger.height = 8;
            noPoint = true; // the retake's snapshot cannot name its point
        };
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(2);
        assertThat(task.lastReports()).isNotEmpty().allSatisfy(report -> {
            assertThat(report.verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
            assertThat(report.l1Point()).isEmpty();
        });
    }

    /** Q64: the checked reports are published before the doctor runs, so the doctor sees this pass's reports. */
    @Test
    void theReportsArePublishedBeforeTheDoctorRuns() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        node.ledger.exitMode = true;
        List<VaultReconciliation.Verdict> seenByDoctor = new ArrayList<>();
        node.ledger.onGate = () -> task.lastReports().forEach(report -> seenByDoctor.add(report.verdict()));
        task.runOnce();
        assertThat(seenByDoctor).isNotEmpty().containsOnly(VaultReconciliation.Verdict.EXIT_MODE);
    }

    /** Q48, O20: an address over the per-address cap is UNAVAILABLE with the reason, never a silent truncation. */
    @Test
    void anAddressOverThePerAddressCapIsUnavailable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        ReconciliationTask task = reconciliation(node, Map.of("reconciliation.max-address-outputs", "3"));
        task.runOnce();
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).notes()).anyMatch(note -> note.contains("more than 3 outputs"));
    }

    /**
     * Q54: a listing whose final check fails while the applied point stands (its deadline) makes that address alone
     * unreadable; one whose applied point moved retakes the snapshot.
     */
    @Test
    void aListingFailureIsLocalUnlessTheAppliedPointMoved() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        staleListingAt = enterprise(DEDICATED_HASH);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(1);
        assertThat(report(task, settingsDedicatedId()).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, settingsDedicatedId()).notes()).anyMatch(note -> note.contains("time limit"));
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        // Q57: the UNAVAILABLE row carries the pass's snapshot point too.
        assertThat(report(task, settingsDedicatedId()).l1Point()).isPresent()
                .isEqualTo(report(task, LANE_A_ID).l1Point());

        staleListingAt = null;
        movedListingAt = enterprise(vaultHash);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(3);
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        assertThat(report(task, LANE_A_ID).l1Point().orElseThrow().slot()).isEqualTo(now / 1_000);
    }

    /**
     * Q56: a final check that fails while the store names the same slot but no block hash is inconclusive: that
     * address alone is unreadable, the others are kept, and the snapshot is not retaken.
     */
    @Test
    void aFinalCheckWithAnUnknownPointIsAddressLocal() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        hashLostAt = enterprise(DEDICATED_HASH);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(1);
        assertThat(report(task, settingsDedicatedId()).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
    }

    /** Q61: at the same slot, a malformed hash is inconclusive too: that address alone is unreadable. */
    @Test
    void aFinalCheckWithAMalformedHashIsAddressLocal() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        hashMalformedAt = enterprise(DEDICATED_HASH);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(1);
        assertThat(report(task, settingsDedicatedId()).verdict()).isEqualTo(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
    }

    /** Q58: a view that cannot be acquired fails the snapshot, and no verdict of the previous pass is kept. */
    @Test
    void aViewThatCannotBeAcquiredReplacesThePreviousVerdicts() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(report(task, LANE_A_ID).verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        viewThrows = true;
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).notes()).anyMatch(note -> note.contains("could not be acquired"));
    }

    /** Q59: the doctor runs once per pass, after the reads and outside the retake loop. */
    @Test
    void theDoctorRunsOncePerPassOutsideTheRetakes() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        blockAfterTheFirstVaultsReads(node);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(2);
        assertThat(node.ledger.gateReads).isEqualTo(1);
    }

    /**
     * Q55: with exit mode established by the ledger flag and no snapshot at all, each custody address is an
     * address-scoped UNAVAILABLE row with the reason, no point and no accounting fields.
     */
    @Test
    void aFailedSnapshotInExitModeGivesAddressScopedRows() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.exitMode = true;
        noPoint = true;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        Map<String, Object> row = report(task, GatewayIds.openVaultId(DOMAIN)).toMap();
        assertThat(row).containsEntry("status", "UNAVAILABLE").containsKeys("address", "reason")
                .doesNotContainKeys("l1Slot", "l1BlockHash", "units", "lovelace", "outputs", "verdict");
        assertThat(report(task, settingsDedicatedId()).toMap()).containsEntry("address",
                HexFormat.of().formatHex(new Address(enterprise(DEDICATED_HASH)).getBytes()));
    }

    /** O19 with Q52: a retaken pass whose snapshot verifies the thread in EXIT reports the whole pass in exit mode. */
    @Test
    void aRetakenPassThatSeesExitReportsExitModeForEveryRow() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        afterPinnedRead = () -> {
            node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000));
            node.ledger.height = 8;
            threadInExit();
        };
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(2);
        assertThat(task.lastReports()).extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(task.lastReports()).extracting(VaultReconciliation.Report::l1Point).containsOnly(
                report(task, GatewayIds.openVaultId(DOMAIN)).l1Point());
    }

    /** Q48: a view without the consistent address listing cannot establish completion: no verdict at all. */
    @Test
    void aViewWithoutAConsistentListingGivesNoVerdict() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        noListing = true;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
    }

    /** Q42: an apply landing during every attempt of the pinned read leaves no verdict, after a bounded retry. */
    @Test
    void anApplyOnEveryPinnedReadIsRetriedThenUnavailable() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        node.ledger.exitMode = true;
        injectAt = enterprise(vaultHash);
        injectAlways = true;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(NodeL1View.SNAPSHOT_ATTEMPTS);
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
    }

    /** Q39: a thread datum shaped like EXIT but failing the observer's strict checks is UNKNOWN, never exit mode. */
    @Test
    void aMalformedExitThreadIsUnknown() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_000, 60_000_000));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        PlutusData shortRoot = ConstrPlutusData.of(1, BytesPlutusData.of(filled(31, 0x55)), BigIntPlutusData.of(400),
                BigIntPlutusData.of(NOW - 1_000));
        put(utxo("64".repeat(32), 0, enterprise(EXIT_HASH), 2_000_000, asset(AssetId.ofHex(EXIT_POLICY,
                HexFormat.of().formatHex(EXIT_HASH)), 1),
                serialize(shortRoot), null));
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(task.lastReports()).isNotEmpty().extracting(VaultReconciliation.Report::verdict)
                .containsOnly(VaultReconciliation.Verdict.UNAVAILABLE);
        assertThat(report(task, LANE_A_ID).notes()).anyMatch(note -> note.contains("thread UNKNOWN"));
    }

    /** Q43: in exit mode the committed height is informational; unreadable, it never invalidates the L1 totals. */
    @Test
    void inExitModeAnUnreadableCommittedHeightKeepsTheRawTotals() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.exitMode = true;
        node.ledger.countersUnreadable = true;
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        VaultReconciliation.Report open = report(task, GatewayIds.openVaultId(DOMAIN));
        assertThat(open.verdict()).isEqualTo(VaultReconciliation.Verdict.EXIT_MODE);
        assertThat(open.height()).isEqualTo(-1);
        assertThat(open.outputs()).isEqualTo(4);
        Map<String, Object> row = open.toMap();
        assertThat(row).containsEntry("status", "EXIT_MODE").containsKeys("address", "l1Slot", "l1BlockHash",
                "outputs", "lovelace", "units").doesNotContainKeys("verdict", "asset");
        assertThat(row.get("lovelace")).isEqualTo(String.valueOf(2 * 60_000_000L + 2 * OPEN_FLOOR));
    }

    /**
     * Q37 (Q28 through the production path): S1 and S2 landed (S2 spent S1's continuation) and S3 is still pending,
     * all three recorded in this node's real OwnerAssembly. The reconciliation's attribution, fed by its
     * insertGroups(), explains the shard with S1 and S2 exactly; merged into one group it could not, and would count
     * S3 as in flight under the conservative fallback.
     */
    @Test
    void ownPendingInsertsReachTheAttributionOneTransactionAtATime() throws Exception {
        VaultReconciliation.Report laneA = ownInserts(false);
        assertThat(laneA.verdict()).as(laneA.toString()).isEqualTo(VaultReconciliation.Verdict.IN_FLIGHT);
        assertThat(laneA.notes()).noneMatch(note -> note.contains("cannot attribute"));
    }

    /**
     * O22: a block landing between the first vault's committed reads and the open vault's while a lane is IN_FLIGHT:
     * IN_FLIGHT is not an alert and stands, so the pass is not retaken and does not end UNAVAILABLE.
     */
    @Test
    void inFlightAboveTheCoveredHeightStandsUnderTraffic() throws Exception {
        VaultReconciliation.Report laneA = ownInserts(false, true);
        assertThat(laneA.verdict()).as(laneA.toString()).isEqualTo(VaultReconciliation.Verdict.IN_FLIGHT);
        assertThat(laneA.height()).isEqualTo(8);
        assertThat(pinnedReads).isEqualTo(1);
    }

    /**
     * O22: a lane DISCREPANCY read above the covered height while a block lands after the first vault's reads on
     * every pass converges on the retake: the retake reads the open vault first, right after its snapshot, at the
     * covered height, so the (here genuine) DISCREPANCY stands instead of the pass ending UNAVAILABLE.
     */
    @Test
    void aDiscrepancyAboveTheCoveredHeightConvergesOnTheRetake() throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        node.ledger.counters.put(LANE_A_ID, owes(1_000_700, 61_400_000)); // a credit no L1 output backs
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        blockAfterTheFirstVaultsReads(node);
        ReconciliationTask task = reconciliation(node);
        task.runOnce();
        assertThat(pinnedReads).isEqualTo(2);
        VaultReconciliation.Report laneA = report(task, LANE_A_ID);
        assertThat(laneA.verdict()).as(laneA.toString()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
        assertThat(laneA.height()).isEqualTo(8);
        assertThat(task.lastReports()).extracting(VaultReconciliation.Report::verdict)
                .doesNotContain(VaultReconciliation.Verdict.UNAVAILABLE);
    }

    /**
     * Q49: this node's pending insert groups are captured BEFORE the L1 snapshot; transactions recorded after it are
     * not candidates of that pass, so the shard falls back to the conservative note.
     */
    @Test
    void pendingInsertsRecordedAfterTheSnapshotAreNotUsedByThatPass() throws Exception {
        VaultReconciliation.Report laneA = ownInserts(true);
        assertThat(laneA.notes()).anyMatch(note -> note.contains("cannot attribute"));
    }

    /** The Q37 scenario; {@code afterSnapshot} records the pending transactions only after the pass's pinned read. */
    VaultReconciliation.Report ownInserts(boolean afterSnapshot) throws Exception {
        return ownInserts(afterSnapshot, false);
    }

    /**
     * A junk output at the dedicated vault address whose record lookup (a committed read of the first vault, before
     * the open vault's) lands one block: the committed height moves past the height the snapshot covers, once after
     * every pinned read.
     */
    void blockAfterTheFirstVaultsReads(Node node) throws Exception {
        String junk = "6f".repeat(32);
        put(utxo(junk, 0, enterprise(DEDICATED_HASH), 1_000_000, List.of(), null, null));
        node.ledger.depositHook = GatewayIds.depositId(settingsDedicatedId(), Hash32.ofHex(junk), 0);
        boolean[] armed = {false};
        node.ledger.onDeposit = () -> {
            if (armed[0]) {
                armed[0] = false;
                node.ledger.height++;
            }
        };
        Runnable[] arm = new Runnable[1];
        arm[0] = () -> {
            armed[0] = true;
            afterPinnedRead = arm[0];
        };
        afterPinnedRead = arm[0];
    }

    VaultReconciliation.Report ownInserts(boolean afterSnapshot, boolean blockMidPass) throws Exception {
        init(OpenVaultBackend.AIKEN).seed(500);
        Node node = new Node(MEMBER_SEED);
        int shard = 11;
        ClaimLeafV1 s1 = claim(LANE_A, shard, 81);
        ClaimLeafV1 s2 = claim(LANE_A, shard, 82);
        ClaimLeafV1 s3 = claim(LANE_A, shard, 83);
        for (ClaimLeafV1 leaf : List.of(s1, s2, s3)) node.ledger.reserve(leaf);
        long q1 = s1.value().quantityOf(LANE_A).longValueExact();
        long q2 = s2.value().quantityOf(LANE_A).longValueExact();
        long q3 = s3.value().quantityOf(LANE_A).longValueExact();
        // S1 and S2 paid on L1: lane A's live continuation is S2's, and the shard root holds both nullifiers.
        put(utxo("61".repeat(32), 0, enterprise(vaultHash), 60_000_000 - 3_000_000,
                asset(LANE_A, 1_000_000 - q1 - q2), new LaneContinuationV1(LANE_A_ID, List.of(s2.claimId()))
                        .encode(), null));
        put(utxo("62".repeat(32), shard, enterprise(shardHash), 2_000_000,
                asset(AssetId.ofHex(OPEN_SHARD_POLICY, String.format("%02x",
                        shard) + HexFormat.of().formatHex(vaultHash)), 1),
                serialize(ConstrPlutusData.of(0, BigIntPlutusData.of(1), BigIntPlutusData.of(shard),
                        BytesPlutusData.of(org.yanoproject.x.assets.cardano.support.settlement.ShardMirror.of(shard,
                                List.of(s1.claimId(), s2.claimId())).root()))), null));
        node.ledger.counters.put(LANE_A_ID, new org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters(
                BigInteger.valueOf(1_000_000), BigInteger.ZERO, BigInteger.valueOf(1_000_000 - q1 - q2 - q3),
                BigInteger.valueOf(q1 + q2 + q3), BigInteger.valueOf(60_000_000), BigInteger.ZERO,
                BigInteger.valueOf(60_000_000 - 4_500_000), BigInteger.valueOf(4_500_000)));
        node.ledger.counters.put(LANE_B_ID, owes(1_000_000, 60_000_000));
        OwnerAssembly assembly = new OwnerAssembly(now, new AssetSettlementSettings.SlotClock(0, 0, 1_000),
                Optional.empty());
        Hash32 open = GatewayIds.openVaultId(DOMAIN);
        Runnable record = () -> {
            int tx = 0x71;
            for (ClaimLeafV1 leaf : List.of(s1, s2, s3)) {
                assembly.hold("settle:" + tx, new OwnerAssembly.Pending(Hash32.of(filled(32, tx++)), Set.of(), 3,
                        SLOT_NOW + 600, open, shard, List.of(leaf.claimId())));
            }
        };
        if (afterSnapshot) {
            afterPinnedRead = record;
        } else if (blockMidPass) {
            record.run();
            blockAfterTheFirstVaultsReads(node);
        } else {
            record.run();
            assertThat(assembly.pendingGroups(open).get(shard)).hasSize(3);
        }
        ReconciliationTask task = reconciliation(node);
        task.useAssembly(assembly);
        task.runOnce();
        VaultReconciliation.Report laneA = report(task, LANE_A_ID);
        if (!afterSnapshot) {
            assertThat(laneA.claimsPendingOnL1()).containsExactlyInAnyOrder(s1.claimId(), s2.claimId());
        }
        return laneA;
    }
}
