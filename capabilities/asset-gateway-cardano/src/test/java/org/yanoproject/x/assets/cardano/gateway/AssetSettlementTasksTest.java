package org.yanoproject.x.assets.cardano.gateway;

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
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.clientlib.eval.SlotConfig;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.api.TxEvaluationGateway;
import org.yanoproject.api.model.TxEvaluationResult;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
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
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectExecutor;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecution;
import org.yanoproject.x.framework.api.appchain.effects.EffectExecutionContext;
import org.yanoproject.x.framework.api.appchain.effects.EffectRecord;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.effects.PendingEffect;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.l1view.BridgeDiffusionHandler;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;
import org.yanoproject.x.framework.cardano.api.effects.AppChainEffectContext;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-059 M4 part 2 stage 3a at runtime, through the real factory, over an L1 whose vault and shard scripts are the
 * compiled, parameterized validators: every transaction the owner or a relayer builds is priced by running them
 * (julc), and every submitted one is evaluated again before it counts.
 * <ul>
 *   <li>{@code Accept} (D8f): the owner batches CREDITED-but-unaccepted deposits into a co-signed {@code Accept} that
 *       every member checks; deposits credited above the anchor, uncredited or unknown are left; without a quorum it
 *       falls back to proofs at the live anchor's height.</li>
 *   <li>Exit relayer (D9): an eligible claim is relayed by proof {@code Exit} with proofs from the node at the
 *       live anchor's height, however far that anchor is past the L1-stable one; ineligible claims are not; it refuses
 *       in exit mode.</li>
 *   <li>Concurrency (D9): the relayer and the {@code Accept} batcher on the owner share the {@code Settle}
 *       executor's assembly lock and pending-spend holds, so no two pending transactions spend one outpoint and a
 *       payout never builds over a pending one's shard input.</li>
 * </ul>
 */
class AssetSettlementTasksTest {
    static final String CHAIN = "payments-1";
    static final String GENESIS = "6c".repeat(32);
    static final AssetId USDM = AssetId.ofHex("f0".repeat(28), "5553444d");
    static final byte[] ANCHOR_HASH = filled(28, 0x21);
    static final String ANCHOR_POLICY = "c1".repeat(28);
    static final byte[] EXIT_HASH = filled(28, 0x31);
    static final String EXIT_POLICY = "d1".repeat(28);
    /** The shard's seed; the shard script is its own thread policy (carrier-token provenance). */
    static final byte[] SHARD_SEED = filled(32, 0xa2);
    static final String SHARD_POLICY = HexFormat.of().formatHex(ShardBackend.JULC.derive(SHARD_SEED, 0, 0)
            .scriptHash());
    static final String FINGERPRINT = "fa".repeat(32);
    static final Hash32 DOMAIN = GatewayIds.domainId(0, 42, CHAIN, Hash32.ofHex(GENESIS), "asset-payments",
            "anchored-claim-vault-v1", 1);
    static final Hash32 VAULT = GatewayIds.vaultId(DOMAIN, USDM, 0);
    static final long NOW = 1_764_000_000_000L;
    static final long HOUR = 3_600_000L;
    static final long DAY = 24 * HOUR;
    static final long ANCHORED = 1_000;
    static final byte[] OWNER_SEED = filled(32, 0x41);
    static final byte[] MEMBER_SEED = filled(32, 0x42);
    static final byte[] FEE_SEED = filled(32, 0x43);
    static final byte[] RELAYER_FEE_SEED = filled(32, 0x47);
    static final byte[] CLAIM_PREFIX = "ap/claim/".getBytes(StandardCharsets.US_ASCII);
    static final byte[] DEPOSIT_PREFIX = "ap/deposit/".getBytes(StandardCharsets.US_ASCII);
    static final byte[] STATUS_KEY = "ap/domain-status".getBytes(StandardCharsets.US_ASCII);
    static final SlotConfig SLOTS = new SlotConfig(0, 0, 1_000);

    static final PlutusV3Script VAULT_SCRIPT;
    static final byte[] VAULT_HASH;
    static final PlutusV3Script SHARD_SCRIPT;
    static final byte[] SHARD_HASH;

    static {
        Program vault = vaultProgram(ProofKeyLayout.standalone());
        VAULT_SCRIPT = JulcScriptAdapter.fromProgram(vault);
        VAULT_HASH = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(vault));
        Program shard = shardProgram(VAULT_HASH);
        SHARD_SCRIPT = JulcScriptAdapter.fromProgram(shard);
        SHARD_HASH = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(shard));
    }

    /** The vault applied with {@code layout}'s key parameters (ADR-066 D8: a composite component's own script). */
    static Program vaultProgram(ProofKeyLayout layout) {
        return vaultProgram(layout, 8);
    }

    /** The vault applied with {@code layout}'s key parameters and an Exit batch cap of {@code maxExit}. */
    static Program vaultProgram(ProofKeyLayout layout, int maxExit) {
        return template("AssetVaultValidator").applyParams(PlutusData.bytes(DOMAIN.bytes()),
                PlutusData.bytes(USDM.policyId()), PlutusData.bytes(USDM.assetName()), PlutusData.integer(0),
                PlutusData.integer(0), PlutusData.bytes(HexFormat.of().parseHex(ANCHOR_POLICY)),
                PlutusData.bytes(new byte[0]), PlutusData.bytes(ANCHOR_HASH),
                PlutusData.bytes(HexFormat.of().parseHex(GENESIS)),
                PlutusData.bytes("asset-payments".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes("mpf-blake2b256-v1".getBytes(StandardCharsets.US_ASCII)),
                PlutusData.bytes(HexFormat.of().parseHex(FINGERPRINT)),
                PlutusData.bytes(HexFormat.of().parseHex(SHARD_POLICY)),
                PlutusData.bytes(HexFormat.of().parseHex(EXIT_POLICY)), PlutusData.bytes(EXIT_HASH),
                PlutusData.bytes(layout.claimKeyPrefix()), PlutusData.bytes(layout.depositKeyPrefix()),
                PlutusData.bytes(layout.exitKeyPrefix()), PlutusData.bytes(layout.domainStatusKey()),
                PlutusData.integer(16), PlutusData.integer(maxExit), PlutusData.integer(2_000_000),
                PlutusData.integer(6 * HOUR), PlutusData.integer(30 * DAY), PlutusData.integer(7 * DAY));
    }

    /** The shard, from its seed; it is the same script for every vault (its tokens name the vault). */
    static Program shardProgram(byte[] vaultHash) {
        return template("AssetShardValidator").applyParams(PlutusData.bytes(SHARD_SEED), PlutusData.integer(0));
    }

    /** Where this world's ledger keeps its records, and the vault and shard applied for it (standalone by default). */
    ProofKeyLayout layout = ProofKeyLayout.standalone();
    PlutusV3Script vaultScript = VAULT_SCRIPT;
    byte[] vaultHash = VAULT_HASH;
    PlutusV3Script shardScript = SHARD_SCRIPT;
    byte[] shardHash = SHARD_HASH;

    /**
     * ADR-066 D8 (Codex N3): the Exit batch cap is a vault script parameter, so a world whose relayer caps exits lower
     * runs a vault applied for that cap; call before {@link #seed}.
     */
    void useExitCap(int maxExit) {
        Program vault = vaultProgram(layout, maxExit);
        vaultScript = JulcScriptAdapter.fromProgram(vault);
        vaultHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(vault));
        Program shard = shardProgram(vaultHash);
        shardScript = JulcScriptAdapter.fromProgram(shard);
        shardHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(shard));
    }

    /** Lays this world out as {@code layout}: call before {@link #seed}. */
    void useLayout(ProofKeyLayout layout) {
        this.layout = layout;
        Program vault = vaultProgram(layout);
        vaultScript = JulcScriptAdapter.fromProgram(vault);
        vaultHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(vault));
        Program shard = shardProgram(vaultHash);
        shardScript = JulcScriptAdapter.fromProgram(shard);
        shardHash = HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(shard));
    }

    @TempDir
    Path temp;

    /** One L1 seen identically by every node. */
    final Map<String, Utxo> l1 = Collections.synchronizedMap(new LinkedHashMap<>());
    final List<AppMessage> bus = new ArrayList<>();
    final List<byte[]> submitted = Collections.synchronizedList(new ArrayList<>());
    /** The anchored state: claim leaves, deposit records and the domain status, as the app ledger commits them. */
    final MpfTrie trie = new MpfTrie(new MapNodeStore());
    long now = NOW;
    /** How long before {@code now} a product starts: past its startup grace, so it assembles at once. */
    long startedAgoMs = HOUR;
    long anchorHeight = ANCHORED;
    String exitModeDatum = "d87980";
    /** Addresses whose lookups fail in the L1 view. */
    final Set<String> brokenAddresses = Collections.synchronizedSet(new HashSet<>());

    // ------------------------------------------------------------------ the L1

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    static String enterprise(byte[] scriptHash) {
        return AddressProvider.getEntAddress(Credential.fromScript(scriptHash), Networks.testnet()).getAddress();
    }

    static String keyAddress(byte[] seed) {
        return AddressProvider.getEntAddress(Credential.fromKey(Blake2bUtil.blake2bHash224(publicKey(seed))),
                Networks.testnet()).getAddress();
    }

    static byte[] publicKey(byte[] seed) {
        return KeyGenUtil.getPublicKeyFromPrivateKey(seed);
    }

    static Utxo utxo(String txHash, int index, String address, long lovelace, List<AssetAmount> assets, byte[] datum,
                     String scriptHash) {
        return new Utxo(new Outpoint(txHash, index), address, BigInteger.valueOf(lovelace), assets, null, datum,
                scriptHash == null ? null : "00".repeat(5_000), scriptHash, false, 100, 10, "bb".repeat(32));
    }

    static List<AssetAmount> asset(String policy, String name, long quantity) {
        return List.of(new AssetAmount(policy, name, BigInteger.valueOf(quantity)));
    }

    void put(Utxo utxo) {
        l1.put(utxo.outpoint().txHash() + "#" + utxo.outpoint().index(), utxo);
    }

    static byte[] serialize(com.bloxbean.cardano.client.plutus.spec.PlutusData data) {
        try {
            return data.serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Outputs the L1 has spent: the spent half of the host's spent-or-unspent reads. */
    final Map<String, Utxo> spent = Collections.synchronizedMap(new LinkedHashMap<>());
    /** The applied tip slot of a stale view; null while the view follows the clock (one slot per second). */
    Long frozenTipSlot;
    /** Whether spent-or-unspent point reads fail. */
    boolean pointReadsFail;
    /** Whether the node's UTxO store is disabled. */
    volatile boolean storeDisabled;
    /** When set, the view names its applied slot but not the block's hash (a store without a delta log). */
    boolean appliedHashUnknown;

    /** The effective TTL file of {@code chain} and the fee wallet of {@code feeSeed} under {@code base}. */
    static Path ttlFileOf(Path base, String chain, byte[] feeSeed) {
        String wallet = HexFormat.of().formatHex(Blake2bUtil.blake2bHash224(publicKey(feeSeed)), 0, 4);
        return base.resolveSibling(base.getFileName() + "." + chain + "." + wallet);
    }

    /** Undoes {@link #land}: a rollback of the transaction's inclusion. */
    void unland(byte[] signedTx) throws Exception {
        Transaction tx = tx(signedTx);
        String id = TransactionUtil.getTxHash(signedTx);
        for (int i = 0; i < tx.getBody().getOutputs().size(); i++) {
            l1.remove(id + "#" + i);
            spent.remove(id + "#" + i);
        }
        for (var input : tx.getBody().getInputs()) {
            Utxo back = spent.remove(input.getTransactionId() + "#" + input.getIndex());
            if (back != null) put(back);
        }
    }

    UtxoState view() {
        return new View();
    }

    /** The node's UTxO view: unspent outputs by address, spent-or-unspent point reads, and its applied tip slot. */
    final class View implements UtxoState, org.yanoproject.api.rollback.RollbackCapableStore {
        @Override
        public org.yanoproject.api.utxo.UtxoReadView openUtxoReadView(String subject, boolean credential,
                                                                      boolean descending) {
            return new PagedReadView(this, subject);
        }

        @Override
        public List<Utxo> getUtxosByAddress(String address, int page, int count) {
            if (brokenAddresses.contains(address)) throw new IllegalStateException("unreadable " + address);
            List<Utxo> all;
            synchronized (l1) {
                all = l1.values().stream().filter(u -> u.address().equals(address)).toList();
            }
            int from = (page - 1) * count;
            return from >= all.size() ? List.of() : all.subList(from, Math.min(all.size(), from + count));
        }

        @Override
        public List<Utxo> getUtxosByPaymentCredential(String credential, int page, int count) {
            return List.of();
        }

        @Override
        public Optional<Utxo> getUtxo(Outpoint outpoint) {
            return Optional.ofNullable(l1.get(outpoint.txHash() + "#" + outpoint.index()));
        }

        @Override
        public Optional<Utxo> getUtxoSpentOrUnspent(Outpoint outpoint) {
            if (pointReadsFail) throw new IllegalStateException("point read failed");
            String key = outpoint.txHash() + "#" + outpoint.index();
            return Optional.ofNullable(l1.get(key)).or(() -> Optional.ofNullable(spent.get(key)));
        }

        @Override
        public boolean isEnabled() {
            return !storeDisabled;
        }

        @Override
        public String storeName() {
            return "test-utxo";
        }

        @Override
        public long getLatestAppliedSlot() {
            Long frozen = frozenTipSlot;
            return frozen != null ? frozen : now / 1_000;
        }

        /** The applied point: the tip slot and a block hash derived from it, as a real store's delta log names it. */
        @Override
        public AppliedPoint getLatestAppliedPoint() {
            long slot = getLatestAppliedSlot();
            return new AppliedPoint(slot, appliedHashUnknown || slot < 0 ? null : String.format("%064x", slot));
        }

        @Override
        public long getRollbackFloorSlot() {
            return 0;
        }

        @Override
        public void rollbackToSlot(long slot) {
            throw new UnsupportedOperationException();
        }
    }

    /** Spends {@code key} on L1 (by a transaction this test does not build). */
    void spend(String key) {
        Utxo out = l1.remove(key);
        if (out != null) spent.put(key, out);
    }

    /** Accepted custody, the 16 empty shards, the exit-mode thread, the reference scripts and the fee wallets. */
    void seed() {
        put(utxo("61".repeat(32), 0, enterprise(vaultHash), 50_000_000, asset("f0".repeat(28), "5553444d", 100_000),
                HexFormat.of().parseHex("d87a8180"), null));
        put(utxo("61".repeat(32), 1, enterprise(vaultHash), 50_000_000, asset("f0".repeat(28), "5553444d", 100_000),
                HexFormat.of().parseHex("d87a8180"), null));
        for (int shard = 0; shard < 16; shard++) {
            put(utxo("62".repeat(32), shard, enterprise(shardHash), 2_000_000,
                    asset(SHARD_POLICY, String.format("%02x", shard) + HexFormat.of().formatHex(vaultHash), 1),
                    serialize(ConstrPlutusData.of(0, BigIntPlutusData.of(1), BigIntPlutusData.of(shard),
                            BytesPlutusData.of(new byte[32]))), null));
        }
        put(utxo("64".repeat(32), 0, enterprise(EXIT_HASH), 2_000_000, asset(EXIT_POLICY,
                HexFormat.of().formatHex(EXIT_HASH), 1),
                HexFormat.of().parseHex(exitModeDatum), null));
        put(utxo("65".repeat(32), 0, keyAddress(FEE_SEED), 30_000_000, List.of(), null,
                HexFormat.of().formatHex(vaultHash)));
        put(utxo("65".repeat(32), 1, keyAddress(FEE_SEED), 30_000_000, List.of(), null,
                HexFormat.of().formatHex(shardHash)));
        put(utxo("60".repeat(32), 0, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        put(utxo("6a".repeat(32), 0, keyAddress(RELAYER_FEE_SEED), 80_000_000, List.of(), null, null));
        trie.put(layout.domainStatusKey(), new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 50, 0, DAY).encode());
    }

    /** The live anchor at {@code anchorHeight}, members owner and member, threshold 2, over the trie's root. */
    void anchor() {
        List<com.bloxbean.cardano.client.plutus.spec.PlutusData> members = new ArrayList<>();
        TreeMap<String, byte[]> keys = new TreeMap<>();
        for (byte[] seed : List.of(OWNER_SEED, MEMBER_SEED)) {
            keys.put(HexFormat.of().formatHex(publicKey(seed)), publicKey(seed));
        }
        keys.values().forEach(key -> members.add(BytesPlutusData.of(key)));
        var datum = ConstrPlutusData.of(0, BigIntPlutusData.of(2), BytesPlutusData.of(CHAIN.getBytes()),
                BytesPlutusData.of(HexFormat.of().parseHex(GENESIS)), BytesPlutusData.of("asset-payments".getBytes()),
                BytesPlutusData.of("mpf-blake2b256-v1".getBytes()),
                BytesPlutusData.of(HexFormat.of().parseHex(FINGERPRINT)), BigIntPlutusData.of(anchorHeight),
                BytesPlutusData.of(filled(32, 0x66)), BytesPlutusData.of(trie.getRootHash()),
                ListPlutusData.builder().plutusDataList(members).build(), BigIntPlutusData.of(2),
                BigIntPlutusData.of(NOW - 60_000));
        synchronized (l1) {
            l1.keySet().removeIf(key -> key.startsWith("63".repeat(32)));
        }
        put(utxo("63".repeat(32), (int) (anchorHeight % 1000), enterprise(ANCHOR_HASH), 2_000_000,
                asset(ANCHOR_POLICY, "", 1), serialize(datum), null));
    }

    // ------------------------------------------------------------------ committed state

    /** A node's committed state, as its ledger answers the SettlementQueries. */
    static final class Ledger {
        final Map<Hash32, ClaimLeafV1> leaves = new LinkedHashMap<>();
        final Map<Hash32, SettlementRecords.ClaimStatusV1> status = new HashMap<>();
        final Map<Hash32, DepositRecordV1> deposits = new HashMap<>();
        /** How often the claim index was walked (its count read). */
        final java.util.concurrent.atomic.AtomicInteger indexWalks = new java.util.concurrent.atomic.AtomicInteger();
        DomainStatusV1 domain = new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 50, 0, DAY);
        /** The vault's I4 counters and the committed height, for the reconciliation (D15). */
        org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters counters =
                org.yanoproject.x.assets.contracts.AssetAccounts.VaultCounters.ZERO;
        long height = 1_000;
        /** The forced requests whose {@code forced/<requestId>} record is committed. */
        final Set<Hash32> forcedRecords = new HashSet<>();
        /** The committed anchor gate ({@code ap/open-vault-gate}), empty until recorded. */
        byte[] gate = new byte[0];
        /** A consumer that does not serve the exit-mode flag (O18), or whose flag query is busy (Q47). */
        boolean exitModeUnserved;
        boolean exitModeBusy;

        byte[] answer(String path, byte[] request) {
            return switch (path) {
                case SettlementQueries.VAULT_COUNTERS -> SettlementQueries.encodeCounters(height, counters);
                case SettlementQueries.CLAIM -> {
                    Hash32 id = Hash32.of(request);
                    yield SettlementQueries.encodeClaim(Optional.ofNullable(leaves.get(id)).map(ClaimLeafV1::encode),
                            Optional.ofNullable(status.get(id)).map(SettlementRecords.ClaimStatusV1::encode));
                }
                case SettlementQueries.DOMAIN_STATUS -> domain.encode();
                case SettlementQueries.CLAIM_COUNT -> {
                    indexWalks.incrementAndGet();
                    yield SettlementQueries.encodeCount(leaves.size());
                }
                case SettlementQueries.CLAIM_BY_SEQUENCE -> new ArrayList<>(leaves.keySet())
                        .get((int) SettlementQueries.decodeSequence(request)).bytes();
                case SettlementQueries.DEPOSIT -> Optional.ofNullable(deposits.get(Hash32.of(request)))
                        .map(DepositRecordV1::encode).orElse(new byte[0]);
                // The payments ledger answers the exit-mode flag on every chain (empty until the freeze).
                case CommittedClaims.FORCED -> {
                    byte[] record = forcedRecords.contains(Hash32.of(request)) ? new byte[] {(byte) 0x85, 0x01}
                            : new byte[0];
                    byte[] out = new byte[2 + record.length];
                    out[0] = (byte) 0x81;
                    out[1] = (byte) (0x40 | record.length);
                    System.arraycopy(record, 0, out, 2, record.length);
                    yield out;
                }
                case CommittedClaims.OPEN_VAULT_GATE -> gate;
                case CommittedClaims.EXIT_MODE -> {
                    if (exitModeUnserved) {
                        throw new org.yanoproject.x.framework.api.appchain.AppQueryException(
                                org.yanoproject.x.framework.api.appchain.AppQueryException.Code.UNSUPPORTED, path);
                    }
                    if (exitModeBusy) {
                        throw new org.yanoproject.x.framework.api.appchain.AppQueryException(
                                org.yanoproject.x.framework.api.appchain.AppQueryException.Code.BUSY, path);
                    }
                    yield new byte[0];
                }
                default -> throw new org.yanoproject.x.framework.api.appchain.AppQueryException(
                        org.yanoproject.x.framework.api.appchain.AppQueryException.Code.UNSUPPORTED, path);
            };
        }
    }

    /** A claim reserved at {@code height} and {@code reservedAtMs}, committed on every node and in the trie. */
    ClaimLeafV1 reserve(int shard, int seed, long height, long reservedAtMs, Node... nodes) {
        return reserve(shard, seed, height, reservedAtMs, 1_500_000, nodes);
    }

    /** {@link #reserve(int, int, long, long, Node...)} of a claim whose payout takes {@code vaultLovelace}. */
    ClaimLeafV1 reserve(int shard, int seed, long height, long reservedAtMs, long vaultLovelace, Node... nodes) {
        byte[] id = Blake2bUtil.blake2bHash256(("claim-" + seed).getBytes());
        id[31] = (byte) ((id[31] & 0xf0) | shard);
        ClaimLeafV1 leaf = new ClaimLeafV1(Hash32.of(id), VAULT, ClaimKind.USER_WITHDRAWAL,
                AssetValue.single(USDM, BigInteger.valueOf(100 + seed)), BigInteger.valueOf(vaultLovelace),
                concat(new byte[] {0x60}, filled(28, 0x80 + seed % 64)), height, reservedAtMs);
        for (Node node : nodes) {
            node.ledger.leaves.put(leaf.claimId(), leaf);
            node.ledger.status.put(leaf.claimId(),
                    SettlementRecords.ClaimStatusV1.reserved(leaf.claimId(), leaf.reservedHeight()));
        }
        if (height <= anchorHeight) trie.put(concat(layout.claimKeyPrefix(), leaf.claimId().bytes()), leaf.encode());
        return leaf;
    }

    /** A deposit-shaped output at the vault, recorded on every node with {@code reason} at {@code height}. */
    ResolvedOutput.Outpoint deposit(int index, long height, DepositAdmission.Reason reason, Node... nodes) {
        return deposit(index, height, 9_000, reason, nodes);
    }

    /** {@link #deposit(int, long, DepositAdmission.Reason, Node...)} of an output created at L1 {@code slot}. */
    ResolvedOutput.Outpoint deposit(int index, long height, long slot, DepositAdmission.Reason reason,
                                    Node... nodes) {
        String txHash = "7d".repeat(32);
        byte[] refundKey = filled(28, 0xc1);
        byte[] datum = new DepositDatumV1(filled(28, 0xa1), concat(new byte[] {0x60}, refundKey), refundKey).encode();
        long lovelace = 2_000_000L + index;
        long quantity = 500 + index;
        put(utxo(txHash, index, enterprise(vaultHash), lovelace, asset("f0".repeat(28), "5553444d", quantity), datum,
                null));
        Hash32 tx = Hash32.ofHex(txHash);
        Hash32 depositId = GatewayIds.depositId(VAULT, tx, index);
        boolean credited = reason == DepositAdmission.Reason.NONE;
        DepositRecordV1 record = new DepositRecordV1(depositId, VAULT, tx, index, slot, height,
                VaultOutputShape.DEPOSIT,
                credited ? DepositRecordV1.Status.CREDITED : DepositRecordV1.Status.UNCREDITED,
                reason, credited ? filled(28, 0xa1) : new byte[0], BigInteger.valueOf(quantity),
                BigInteger.valueOf(lovelace), 0, Hash32.of(filled(32, 0x5e)),
                credited ? BigInteger.valueOf(quantity) : BigInteger.ZERO,
                credited ? BigInteger.valueOf(lovelace) : BigInteger.ZERO);
        for (Node node : nodes) node.ledger.deposits.put(depositId, record);
        if (height <= anchorHeight) trie.put(concat(layout.depositKeyPrefix(), depositId.bytes()), record.encode());
        return new ResolvedOutput.Outpoint(tx, index);
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ------------------------------------------------------------------ nodes

    final class Node implements AppChainEffectContext {
        final byte[] seed;
        final Ledger ledger = new Ledger();
        BridgeDiffusionHandler handler;
        /** The chain this node runs: the TTL file is per chain. */
        String chain = CHAIN;
        /** How far a submission moves the clock: a slow submission. */
        long submitTakesMs;
        /** How far a diffused message moves the clock: a slow co-sign round. */
        long diffuseTakesMs;
        final List<Long> proofHeights = Collections.synchronizedList(new ArrayList<>());

        Node(byte[] seed) {
            this.seed = seed;
        }

        @Override public String chainId() { return chain; }

        @Override
        public void diffuse(String topic, byte[] body) {
            now += diffuseTakesMs;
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

                @Override public byte[] publicKey() { return AssetSettlementTasksTest.publicKey(seed); }
            };
        }

        @Override public Supplier<Set<String>> members() { return Set::of; }

        @Override public IntSupplier threshold() { return () -> 2; }

        /** Every query path this node was asked, as the executor sent it. */
        final List<String> queried = Collections.synchronizedList(new ArrayList<>());

        /**
         * The ledger's queries, as the chain serves them: unscoped on a standalone chain; on a composite chain only
         * the payments component's scoped paths ({@code components/<id>/...}), as a composite answers (ADR-066 D8).
         */
        @Override
        public AppQueryResult query(String path, byte[] request) {
            queried.add(path);
            String local = path;
            if (layout.isComposite()) {
                String scope = "components/" + layout.componentId().orElseThrow() + "/";
                if (!path.startsWith(scope)) {
                    throw new org.yanoproject.x.framework.api.appchain.AppQueryException(
                            org.yanoproject.x.framework.api.appchain.AppQueryException.Code.UNSUPPORTED, path);
                }
                local = path.substring(scope.length());
            }
            return new AppQueryResult(CHAIN, layout.isComposite() ? "composite" : "asset-payments", 1, new byte[32],
                    ledger.answer(local, request));
        }

        @Override public Supplier<UtxoState> l1UtxoView() { return AssetSettlementTasksTest.this::view; }

        @Override public Supplier<ProtocolParams> protocolParams() { return AssetSettlementTasksTest::params; }

        @Override
        public TxEvaluationGateway txEvaluation() {
            return new TxEvaluationGateway() {
                @Override public boolean isTransactionEvaluationAvailable() { return true; }

                @Override
                public List<TxEvaluationResult> evaluateTransaction(byte[] cbor) {
                    List<TxEvaluationResult> out = new ArrayList<>();
                    for (EvaluationResult result : evaluate(cbor)) {
                        out.add(new TxEvaluationResult("spend", result.getIndex(),
                                result.getExUnits().getMem().longValueExact(),
                                result.getExUnits().getSteps().longValueExact()));
                    }
                    return out;
                }
            };
        }

        @Override
        public String submitTx(byte[] transactionCbor) {
            submitted.add(transactionCbor);
            now += submitTakesMs;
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

        /** The check the executors registered for the anchor bootstrap (ADR-072 T9). */
        org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck bootstrapCheck;

        @Override
        public void registerAnchorBootstrapCheck(
                org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck check) {
            this.bootstrapCheck = check;
        }

        /**
         * The retained proof at the live anchor's height only, as a node with the L1-stable anchor floor serves it: the
         * floor keeps every height from the L1-stable anchor's on, so a live anchor newer than that one is proved too.
         */
        @Override
        public Optional<StateProofEnvelope> stateProofAtHeight(long height, byte[] key) {
            proofHeights.add(height);
            byte[] value = trie.get(key);
            if (height != anchorHeight || value == null) return Optional.empty();
            var identity = StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF,
                    HexFormat.of().parseHex(GENESIS));
            var proof = new org.yanoproject.x.framework.api.appchain.state.StateProof(
                    new StateSnapshot(identity, height, trie.getRootHash()), key, value,
                    org.yanoproject.x.framework.api.appchain.state.StateProof.Presence.PRESENT,
                    StateCommitmentProfiles.MPF.proofEncodingId(), trie.getProofWire(key).orElseThrow());
            return Optional.of(new StateProofEnvelope(1, CHAIN, filled(32, 0x0b), proof, FinalityCert.empty()));
        }
    }

    static ProtocolParams params() {
        ProtocolParams pp = new ProtocolParams();
        pp.setMinFeeA(44);
        pp.setMinFeeB(155_381);
        pp.setMaxTxSize(16_384);
        pp.setPriceMem(new java.math.BigDecimal("0.0577"));
        pp.setPriceStep(new java.math.BigDecimal("0.0000721"));
        pp.setMaxTxExMem("16500000");
        pp.setMaxTxExSteps("10000000000");
        pp.setCollateralPercent(new java.math.BigDecimal(150));
        pp.setMaxCollateralInputs(3);
        pp.setCoinsPerUtxoSize("4310");
        pp.setMinFeeRefScriptCostPerByte(new java.math.BigDecimal(15));
        pp.setProtocolMajorVer(11);
        pp.setProtocolMinorVer(0);
        LinkedHashMap<String, List<Long>> raw = new LinkedHashMap<>();
        raw.put("PlutusV3", PLUTUS_V3_COSTS);
        pp.setCostModelsRaw(raw);
        return pp;
    }

    /** The devnet's PlutusV3 cost model (protocol version 11), which prices every builtin the validators use. */
    static final List<Long> PLUTUS_V3_COSTS = costModel();

    static List<Long> costModel() {
        try (InputStream in = Objects.requireNonNull(AssetSettlementTasksTest.class.getResourceAsStream(
                "/cardano-fixtures/plutus-v3-cost-model.txt"))) {
            return Arrays.stream(new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim().split("\\s+"))
                    .map(Long::parseLong).toList();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ------------------------------------------------------------------ the compiled validators

    /** Evaluates every script of {@code cbor} with the compiled validators over this L1; throws unless all pass. */
    List<EvaluationResult> evaluate(byte[] cbor) {
        UtxoSupplier supplier = new UtxoSupplier() {
            @Override
            public List<com.bloxbean.cardano.client.api.model.Utxo> getPage(String address, Integer count,
                                                                            Integer page, OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<com.bloxbean.cardano.client.api.model.Utxo> getTxOutput(String txHash, int index) {
                return Optional.ofNullable(l1.get(txHash + "#" + index))
                        .map(utxo -> PayoutTxBuilder.utxo(NodeL1View.convert(utxo)));
            }
        };
        ProtocolParamsSupplier params = AssetSettlementTasksTest::params;
        Map<String, PlutusScript> scripts = Map.of(HexFormat.of().formatHex(vaultHash), vaultScript,
                HexFormat.of().formatHex(shardHash), shardScript);
        JulcTransactionEvaluator evaluator = new JulcTransactionEvaluator(supplier, params,
                hash -> Optional.ofNullable(scripts.get(hash)), SLOTS);
        try {
            Transaction tx = Transaction.deserialize(cbor);
            Set<com.bloxbean.cardano.client.api.model.Utxo> inputs = new HashSet<>();
            List<TransactionInput> all = new ArrayList<>(tx.getBody().getInputs());
            if (tx.getBody().getReferenceInputs() != null) all.addAll(tx.getBody().getReferenceInputs());
            if (tx.getBody().getCollateral() != null) all.addAll(tx.getBody().getCollateral());
            for (TransactionInput input : all) {
                supplier.getTxOutput(input.getTransactionId(), input.getIndex()).ifPresent(inputs::add);
            }
            Result<List<EvaluationResult>> result = evaluator.evaluateTx(cbor, inputs);
            if (!result.isSuccessful()) throw new IllegalStateException("phase 2: " + result.getResponse());
            return result.getValue();
        } catch (IllegalStateException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    static Program template(String name) {
        try (InputStream in = Objects.requireNonNull(AssetSettlementTasksTest.class.getResourceAsStream(
                "/META-INF/plutus/" + name + ".plutus.json"), name)) {
            Matcher matcher = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"")
                    .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + name);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static final class MapNodeStore implements NodeStore {
        private final Map<String, byte[]> nodes = new HashMap<>();

        @Override public byte[] get(byte[] hash) { return nodes.get(HexFormat.of().formatHex(hash)); }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            nodes.put(HexFormat.of().formatHex(hash), nodeBytes);
        }

        @Override public void delete(byte[] hash) { nodes.remove(HexFormat.of().formatHex(hash)); }
    }

    // ------------------------------------------------------------------ the factory

    Map<String, String> config(boolean owner, boolean relayer) throws Exception {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("domain.address-network-id", "0");
        config.put("domain.network-magic", "42");
        config.put("domain.chain-id", CHAIN);
        config.put("domain.genesis-id", GENESIS);
        config.put("vaults.0.asset", "f0".repeat(28) + ".5553444d");
        config.put("vaults.0.script-hash", HexFormat.of().formatHex(vaultHash));
        config.put("vaults.0.address", enterprise(vaultHash));
        config.put("vaults.0.shard-policy-id", SHARD_POLICY);
        config.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(shardHash));
        config.put("vaults.0.shard-address", enterprise(shardHash));
        config.put("vaults.0.shard-seed", SettlementFixtures.seed(0xa2));
        config.put("vaults.0.script-ref", "65".repeat(32) + "#0");
        config.put("vaults.0.shard-script-ref", "65".repeat(32) + "#1");
        config.put("anchor.thread-policy-id", ANCHOR_POLICY);
        config.put("anchor.thread-asset-name", "");
        config.put("anchor.script-hash", HexFormat.of().formatHex(ANCHOR_HASH));
        config.put("anchor.genesis-id", GENESIS);
        config.put("anchor.application-id", "asset-payments");
        config.put("anchor.commitment-profile", "mpf-blake2b256-v1");
        config.put("anchor.format-fingerprint", FINGERPRINT);
        config.put("exit-mode.policy-id", EXIT_POLICY);
        config.put("exit-mode.script-hash", HexFormat.of().formatHex(EXIT_HASH));
        config.put("continuation-floor", "2000000");
        config.put("round-timeout-ms", "300");
        config.put("slot.zero-time-ms", "0");
        config.put("slot.zero-slot", "0");
        config.put("slot.length-ms", "1000");
        layout.componentId().ifPresent(id -> config.put("component-id", id));
        if (owner) {
            Path key = temp.resolve("fee.skey");
            Files.writeString(key, HexFormat.of().formatHex(FEE_SEED));
            config.put("owner", "true");
            config.put("fee-wallet.key-file", key.toString());
        }
        if (relayer) {
            config.put("exit-relayer.enabled", "true");
            if (!owner) {
                Path key = temp.resolve("relayer.skey");
                Files.writeString(key, HexFormat.of().formatHex(RELAYER_FEE_SEED));
                config.put("exit-relayer.fee-wallet.key-file", key.toString());
            }
        }
        return config;
    }

    AppEffectExecutor product(Node node, boolean owner, boolean relayer) throws Exception {
        return product(node, owner, relayer, Map.of());
    }

    AppEffectExecutor product(Node node, boolean owner, boolean relayer, Map<String, String> extra) throws Exception {
        Map<String, String> config = config(owner, relayer);
        config.putAll(extra);
        long at = now;
        now = at - startedAgoMs;
        List<AppEffectExecutor> products;
        try {
            products = AssetSettlementExecutorFactory.create(config, node, () -> now);
        } finally {
            now = at;
        }
        // The product that owns the tasks first, then one task product per task that runs here (D15a).
        assertThat(products.getFirst().id()).isEqualTo(AssetSettlementExecutorFactory.SCHEME);
        assertThat(products.subList(1, products.size())).allMatch(TaskProduct.class::isInstance);
        return products.getFirst();
    }

    void pump(Node... nodes) {
        Thread pump = new Thread(() -> {
            long until = System.currentTimeMillis() + 30_000;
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

    // ------------------------------------------------------------------ helpers on submitted transactions

    static Transaction tx(byte[] cbor) {
        try {
            return Transaction.deserialize(cbor);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    static Set<String> inputs(byte[] cbor) {
        Set<String> inputs = new HashSet<>();
        for (TransactionInput input : tx(cbor).getBody().getInputs()) {
            inputs.add(input.getTransactionId() + "#" + input.getIndex());
        }
        return inputs;
    }

    /** No outpoint is spent by two submitted transactions. */
    void assertNoDoubleSpend() {
        Set<String> seen = new HashSet<>();
        synchronized (submitted) {
            for (byte[] cbor : submitted) {
                for (String input : inputs(cbor)) assertThat(seen.add(input)).as("spent twice: " + input).isTrue();
            }
        }
    }

    /** The submitted transaction, signed, passes the compiled validators. */
    void assertPasses(byte[] cbor) {
        assertThat(evaluate(cbor)).isNotEmpty();
    }

    /** The lead vault redeemer of a submitted transaction. */
    com.bloxbean.cardano.client.plutus.spec.PlutusData leadRedeemer(byte[] cbor) {
        Transaction tx = tx(cbor);
        List<String> order = tx.getBody().getInputs().stream()
                .map(in -> in.getTransactionId() + "#" + in.getIndex()).sorted().toList();
        for (int i = 0; i < order.size(); i++) {
            Utxo spent = l1.get(order.get(i));
            if (spent != null && spent.address().equals(enterprise(vaultHash))) {
                int index = i;
                return tx.getWitnessSet().getRedeemers().stream()
                        .filter(r -> r.getTag() == RedeemerTag.Spend && r.getIndex().intValue() == index)
                        .findFirst().orElseThrow().getData();
            }
        }
        throw new AssertionError("no vault input");
    }

    static EffectExecutionContext attempt(int number, byte[] submittedRef) {
        return new EffectExecutionContext() {
            @Override public String chainId() { return CHAIN; }

            @Override public long tipHeight() { return ANCHORED; }

            @Override public long anchoredHeight() { return ANCHORED; }

            @Override public int attempt() { return number; }

            @Override public byte[] submittedRef() { return submittedRef; }

            @Override public Map<String, String> settings() { return Map.of(); }
        };
    }

    static PendingEffect effect(SettlementBatchV1 batch, int ordinal) {
        return PendingEffect.of(new EffectRecord(EffectRecord.RECORD_VERSION, CHAIN, 5, ordinal,
                SettlementBatchV1.EFFECT_TYPE, batch.encode(), SettlementBatchV1.scope(0), FinalityGate.APP_FINAL,
                ResultPolicy.CHAIN, 100, null));
    }

    // ------------------------------------------------------------------ Accept

    @Test
    void theOwnerAcceptsCreditedDepositsWithACoSignedAcceptThatPassesTheCompiledValidator() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        List<ResolvedOutput.Outpoint> credited = new ArrayList<>();
        for (int i = 0; i < 3; i++) credited.add(deposit(i, 900, DepositAdmission.Reason.NONE, owner, member));
        deposit(3, ANCHORED + 1, DepositAdmission.Reason.NONE, owner, member);       // credited above the anchor
        deposit(4, 900, DepositAdmission.Reason.DEPOSITS_PAUSED, owner, member);     // UNCREDITED
        deposit(5, 900, DepositAdmission.Reason.NONE);                               // unknown to the ledger
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);

        String outcome = executor.acceptor().orElseThrow().runOnce();

        assertThat(outcome).as(outcome).startsWith("accepted (co-signed) 3 deposits");
        assertThat(submitted).hasSize(1);
        byte[] accept = submitted.getFirst();
        assertPasses(accept);
        Set<String> spent = inputs(accept);
        for (ResolvedOutput.Outpoint outpoint : credited) assertThat(spent).contains(outpoint.toString());
        assertThat(spent).hasSize(4); // the three credited deposits and the fee wallet
        assertThat(GatewayPlutus.isAcceptCosigned(leadRedeemer(accept))).isTrue();
        Transaction tx = tx(accept);
        assertThat(tx.getBody().getRequiredSigners()).hasSize(2);
        assertThat(tx.getWitnessSet().getVkeyWitnesses()).hasSize(3);
        assertThat(GatewayPlutus.decodeContinuation(tx.getBody().getOutputs().getFirst().getInlineDatum())).isEmpty();

        // A second pass does not accept the same deposits again while the first Accept is pending.
        assertThat(executor.acceptor().orElseThrow().runOnce()).isEqualTo("nothing to accept");
        assertThat(submitted).hasSize(1);
    }

    /** Fable P1: the live anchor is newer than the L1-stable one on a chain that keeps anchoring; it is proved at. */
    @Test
    void withoutAQuorumTheAcceptFallsBackToProofsAtTheLiveAnchor() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner);
        deposit(1, 950, DepositAdmission.Reason.NONE, owner);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        DepositAcceptor acceptor = executor.acceptor().orElseThrow();
        pump(owner); // the other member is offline

        String outcome = acceptor.runOnce();
        assertThat(outcome).as(outcome).startsWith("accepted (proved) 2 deposits");
        byte[] accept = submitted.getFirst();
        assertPasses(accept);
        assertThat(tx(accept).getBody().getRequiredSigners()).isEmpty();
        assertThat(((ConstrPlutusData) leadRedeemer(accept)).getAlternative()).isEqualTo(GatewayPlutus.ACCEPT_PROVED);
        assertThat(owner.proofHeights).isNotEmpty().containsOnly(ANCHORED);
    }

    /** Codex P2-4: the proved fallback's validity interval starts after the co-sign round's wait, not before it. */
    @Test
    void theProvedFallbackIsValidFromAfterTheCoSignRound() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        pump(owner); // the other member is offline
        owner.diffuseTakesMs = 11 * 60_000; // the round outlasts a whole validity window

        String outcome = executor.acceptor().orElseThrow().runOnce();

        assertThat(outcome).as(outcome).startsWith("accepted (proved) 1 deposits");
        var body = tx(submitted.getFirst()).getBody();
        long slot = now / 1_000;
        assertThat(body.getValidityStartInterval()).isLessThanOrEqualTo(slot);
        assertThat(body.getTtl()).isGreaterThan(slot);
        assertPasses(submitted.getFirst());
    }

    /**
     * Codex P2-7: the batcher reads one window of vault outputs per pass and carries a cursor across passes, so a
     * credited deposit past the first window (5,000 outputs) is reached.
     */
    @Test
    void aCreditedDepositPastTheFirstWindowOfVaultOutputsIsAccepted() throws Exception {
        seed(); // two custody outputs at the vault
        for (int i = 0; i < NodeL1View.PAGE * NodeL1View.MAX_PAGES; i++) {
            put(utxo("7e".repeat(32), i, enterprise(vaultHash), 2_000_000, List.of(), null, null));
        }
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member); // output 5,003 at the vault address
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);
        DepositAcceptor acceptor = executor.acceptor().orElseThrow();

        assertThat(acceptor.runOnce()).isEqualTo("nothing to accept");
        assertThat(acceptor.runOnce()).startsWith("accepted (co-signed) 1 deposits");
        // The window wraps back to the first page.
        assertThat(acceptor.runOnce()).isEqualTo("nothing to accept");
    }

    /**
     * ADR-072 D8: every product, owner or not, publishes the settings its node's deployment manifest reads, and no
     * owner flag, wallet key file or other local setting.
     */
    @Test
    void everyProductPublishesItsManifestInputsWithoutLocalSettings() throws Exception {
        seed();
        anchor();
        for (boolean owner : new boolean[] {true, false}) {
            Node node = new Node(owner ? OWNER_SEED : MEMBER_SEED);
            AppEffectExecutor product = product(node, owner, true);
            String inputs = product.publicDocument(
                    org.yanoproject.x.assets.contracts.ExitManifestV1.INPUTS_DOCUMENT).orElseThrow();
            assertThat(inputs).isEqualTo(org.yanoproject.x.assets.contracts.ExitManifestV1.inputs(config(owner, true)))
                    .contains("\"vaults.0.script-ref\"", "\"slot.length-ms\"", "\"anchor.thread-policy-id\"")
                    .doesNotContain("owner", "key-file", "exit-relayer", "round-timeout-ms");
            assertThat(product.publicDocument(org.yanoproject.x.assets.contracts.ExitManifestV1.ROLES_DOCUMENT))
                    .contains("{\"exitRelayer\":true,\"owner\":" + owner + "}");
            assertThat(product.publicDocument("other")).isEmpty();
            product.close();
        }
    }

    // ------------------------------------------------------------------ the exit relayer

    @Test
    void anEligibleClaimIsRelayedByProofAndIneligibleOnesAreNot() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 eligible = reserve(3, 1, 900, NOW - 2 * DAY, owner, relayerNode);
        ClaimLeafV1 immature = reserve(3, 2, 900, NOW - HOUR, owner, relayerNode);
        ClaimLeafV1 unanchored = reserve(4, 3, ANCHORED + 5, NOW - 2 * DAY, owner, relayerNode);
        ClaimLeafV1 paid = reserve(5, 4, 900, NOW - 2 * DAY, owner, relayerNode);
        relayerNode.ledger.status.put(paid.claimId(), relayerNode.ledger.status.get(paid.claimId())
                .resolve(SettlementRecords.ClaimStatus.PAID, Hash32.of(filled(32, 0x77)), 950));
        anchor();
        AppEffectExecutor product = product(relayerNode, false, true);
        assertThat(product.effectTypes()).as("a relaying non-owner still owns no effect type").isEmpty();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product).relayer().orElseThrow();

        // The live anchor is newer than the node's L1-stable one (Fable P1): the proof floor still covers its height.
        String outcome = relayer.runOnce();
        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertThat(submitted).hasSize(1);
        byte[] exit = submitted.getFirst();
        assertPasses(exit);
        Transaction tx = tx(exit);
        assertThat(tx.getBody().getRequiredSigners()).isNullOrEmpty();
        assertThat(((ConstrPlutusData) leadRedeemer(exit)).getAlternative()).isEqualTo(GatewayPlutus.EXIT);
        int k = tx.getBody().getOutputs().size() - 3;
        assertThat(GatewayPlutus.decodeContinuation(tx.getBody().getOutputs().get(k).getInlineDatum()))
                .containsExactly(eligible.claimId());
        assertThat(inputs(exit)).contains("6a".repeat(32) + "#0").doesNotContain("60".repeat(32) + "#0");
        assertThat(relayerNode.proofHeights).isNotEmpty().containsOnly(ANCHORED);
        // The claim is not relayed twice while its Exit is pending (its insert is in the mirror).
        assertThat(relayer.runOnce()).isEqualTo("no claim is EXIT_ELIGIBLE");
        assertThat(immature.claimId()).isNotEqualTo(unanchored.claimId());
    }

    /**
     * ADR-066 D8 items 3-4: on a composite chain whose payments component is {@code payments}, the relayer discovers a
     * reserved claim by walking the claim index through the component's scoped queries, and relays it by a proof
     * {@code Exit} from the component's physical claim and status keys, which the vault applied with the component's
     * key parameters accepts.
     */
    @Test
    void onACompositeChainTheRelayerFindsAReservedClaimThroughScopedQueriesAndRelaysIt() throws Exception {
        useLayout(ProofKeyLayout.composite("payments"));
        assertThat(vaultHash).isNotEqualTo(VAULT_HASH);
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 eligible = reserve(3, 1, 900, NOW - 2 * DAY, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true))
                .relayer().orElseThrow();

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertThat(relayerNode.queried).isNotEmpty().allMatch(path -> path.startsWith("components/payments/"))
                .contains("components/payments/" + SettlementQueries.CLAIM_COUNT);
        byte[] exit = submitted.getFirst();
        assertPasses(exit);
        assertThat(GatewayPlutus.decodeContinuation(tx(exit).getBody().getOutputs()
                .get(tx(exit).getBody().getOutputs().size() - 3).getInlineDatum())).containsExactly(eligible.claimId());
        // The proofs were of the component's physical keys.
        assertThat(trie.get(concat(ProofKeyLayout.composite("payments").claimKeyPrefix(),
                eligible.claimId().bytes()))).isEqualTo(eligible.encode());
        assertThat(trie.get(concat(CLAIM_PREFIX, eligible.claimId().bytes()))).isNull();
    }

    // ------------------------------------------------------------------ exit mode (ADR-059 D8g §4, M4a)

    /** The frozen height of {@link #freeze}: the anchored height it froze. */
    long frozenHeight = -1;

    /**
     * Enters exit mode on L1 as {@code EnterExitMode} would: the exit-mode thread moves to
     * {@code EXIT(trie root, anchorHeight, frozenAtMs)} and the live anchor leaves the L1 view, so nothing can
     * reference it. The node keeps serving proofs at the frozen height (D8g §7).
     */
    void freeze() {
        frozenHeight = anchorHeight;
        var datum = ConstrPlutusData.of(1, BytesPlutusData.of(trie.getRootHash()), BigIntPlutusData.of(anchorHeight),
                BigIntPlutusData.of(NOW - DAY));
        synchronized (l1) {
            l1.keySet().removeIf(key -> key.startsWith("64".repeat(32)) || key.startsWith("63".repeat(32)));
        }
        put(utxo("64".repeat(32), 1, enterprise(EXIT_HASH), 2_000_000, asset(EXIT_POLICY,
                HexFormat.of().formatHex(EXIT_HASH), 1), serialize(datum),
                null));
    }

    /** The relayer of a non-owner member with {@code exit-relayer.enabled}, as {@link #product} builds it. */
    ExitRelayTask relayerOf(Node node, Map<String, String> extra) throws Exception {
        return ((AssetSettlementExecutorFactory.CosignOnly) product(node, false, true, extra)).relayer().orElseThrow();
    }

    /** The reference inputs of a submitted transaction, as {@code txHash#index}. */
    static Set<String> references(byte[] cbor) {
        Set<String> out = new HashSet<>();
        var refs = tx(cbor).getBody().getReferenceInputs();
        if (refs != null) refs.forEach(input -> out.add(input.getTransactionId() + "#" + input.getIndex()));
        return out;
    }

    /**
     * M4a: once the exit-mode thread is {@code EXIT}, the relayer pays a user withdrawal {@code RESERVED} in the frozen
     * root although it was reserved an hour ago (no exit delay) and the frozen status leaf is {@code PAUSED} (no status
     * check, I30), with no live anchor on L1: the claim and the status leaf are proved at exactly the frozen height,
     * the exit-mode thread is the state reference, and the compiled vault validator accepts the transaction. It names
     * no required signer and carries only the fee wallet's witness: the relayer never signs as a member. A claim
     * reserved above the frozen height is not in the frozen root and is not relayed (its value is in the holder's exit
     * leaf).
     */
    @Test
    void inExitModeTheRelayerPaysAReservedClaimFromTheFrozenRootWithNoDelayNoStatusAndNoAnchor() throws Exception {
        seed();
        trie.put(layout.domainStatusKey(), new DomainStatusV1(DomainStatusV1.Status.PAUSED, 50, NOW - HOUR, DAY)
                .encode());
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 young = reserve(3, 1, 900, NOW - HOUR, relayerNode);
        reserve(4, 2, ANCHORED + 5, NOW - 2 * DAY, relayerNode); // above the frozen height
        freeze();
        ExitRelayTask relayer = relayerOf(relayerNode, Map.of());

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3").contains("exit mode, frozen height 1000")
                .doesNotContain("shard 4");
        assertThat(submitted).hasSize(1);
        byte[] exit = submitted.getFirst();
        assertPasses(exit);
        assertThat(((ConstrPlutusData) leadRedeemer(exit)).getAlternative()).isEqualTo(GatewayPlutus.EXIT);
        assertThat(paidBy(exit)).containsExactly(young.claimId());
        Transaction tx = tx(exit);
        assertThat(tx.getBody().getRequiredSigners()).isNullOrEmpty();
        assertThat(tx.getWitnessSet().getVkeyWitnesses()).hasSize(1);
        assertThat(references(exit)).contains("64".repeat(32) + "#1").noneMatch(ref -> ref.startsWith("63".repeat(32)));
        assertThat(inputs(exit)).contains("6a".repeat(32) + "#0"); // the relayer's own fee wallet
        assertThat(relayerNode.proofHeights).isNotEmpty().containsOnly(frozenHeight);
        // Not relayed twice while its Exit is pending: its insert is in the mirror.
        assertThat(relayer.runOnce()).isEqualTo("nothing to relay from the frozen root now: shards [3] wait for a"
                + " pending payout");
        assertThat(submitted).hasSize(1);
    }

    /**
     * ADR-066 D8 on a composite chain: the relayer reads the payments component's scoped queries and proves the
     * component's physical claim and status keys at the frozen height; the vault applied with the component's key
     * parameters accepts the exit-mode {@code Exit}.
     */
    @Test
    void inExitModeOnACompositeChainTheRelayerPaysFromTheComponentsFrozenKeys() throws Exception {
        useLayout(ProofKeyLayout.composite("payments"));
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(7, 3, 900, NOW - HOUR, relayerNode);
        freeze();
        ExitRelayTask relayer = relayerOf(relayerNode, Map.of());

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 7");
        assertThat(relayerNode.queried).isNotEmpty().allMatch(path -> path.startsWith("components/payments/"));
        assertPasses(submitted.getFirst());
        assertThat(paidBy(submitted.getFirst())).containsExactly(claim.claimId());
        assertThat(trie.get(concat(CLAIM_PREFIX, claim.claimId().bytes()))).isNull();
    }

    /**
     * Bounded per pass: at most one {@code Exit} per shard per vault per pass, of at most {@code maxExitBatch} claims;
     * the shard's next batch chains on the landed output in a later pass, and no claim is paid twice.
     */
    @Test
    void inExitModeAPassRelaysOneExitPerShardOfAtMostTheBatchCap() throws Exception {
        useExitCap(2);
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        List<Hash32> reserved = new ArrayList<>();
        for (int i = 0; i < 3; i++) reserved.add(reserve(5, 10 + i, 900, NOW - DAY + i, relayerNode).claimId());
        reserved.add(reserve(9, 20, 900, NOW - DAY, relayerNode).claimId());
        freeze();
        ExitRelayTask relayer = relayerOf(relayerNode, Map.of("max-exit-batch", "2"));

        assertThat(relayer.runOnce()).startsWith("relayed 2 on shard 5");
        List<Hash32> paid = new ArrayList<>();
        for (int pass = 0; pass < 3 && submitted.size() > pass; pass++) {
            byte[] exit = submitted.get(pass);
            assertPasses(exit);
            assertThat(paidBy(exit)).hasSizeLessThanOrEqualTo(2);
            paid.addAll(paidBy(exit));
            land(exit);
            now += 5_000;
            if (pass < 2) assertThat(relayer.runOnce()).startsWith("relayed 1 on shard");
        }
        assertThat(paid).containsExactlyInAnyOrderElementsOf(reserved);
        assertNoDoubleSpend();
    }

    /**
     * Idempotent across restarts: the relayed {@code Exit} lands, the node restarts before the payout observer confirms
     * it, and the new relayer, which has lost its pending inserts, finds the claim still {@code RESERVED} in committed
     * state but its nullifier in the live shard root: the confirmed mirror misses the root, so the shard waits and
     * nothing is paid twice. Once committed state has the claim {@code PAID}, there is nothing to relay.
     */
    @Test
    void inExitModeARestartedRelayerNeverPaysALandedClaimAgain() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 4, 900, NOW - HOUR, relayerNode);
        freeze();
        assertThat(relayerOf(relayerNode, Map.of()).runOnce()).startsWith("relayed 1 on shard 3");
        byte[] exit = submitted.getFirst();
        land(exit);
        now += 5_000;

        ExitRelayTask restarted = relayerOf(relayerNode, Map.of());
        String outcome = restarted.runOnce();

        assertThat(outcome).as(outcome).startsWith("nothing relayable in exit mode: shards [3] stopped");
        assertThat(submitted).hasSize(1);
        relayerNode.ledger.status.put(claim.claimId(), relayerNode.ledger.status.get(claim.claimId())
                .resolve(SettlementRecords.ClaimStatus.PAID, Hash32.ofHex(TransactionUtil.getTxHash(exit)), 1_100));
        assertThat(restarted.runOnce()).isEqualTo("no reserved claims");
        assertThat(submitted).hasSize(1);
    }

    /**
     * The known limit (D8h §6): a holder's {@code BalanceExit} put an escape id into shard 3, which no claim record
     * lists, so the node's mirror misses that shard's live root and the relayer stops shard 3 and says so; the claims
     * on other shards are still relayed.
     */
    @Test
    void inExitModeAShardCarryingAnEscapeIdIsStoppedAndTheOthersRelay() throws Exception {
        seed();
        Hash32 escape = GatewayIds.escapeNullifier(VAULT, filled(28, 0xe1));
        byte[] e = escape.bytes().clone();
        e[31] = (byte) ((e[31] & 0xf0) | 3);
        Hash32 onShard3 = Hash32.of(e);
        put(utxo("62".repeat(32), 3, enterprise(shardHash), 2_000_000, asset(SHARD_POLICY,
                "03" + HexFormat.of().formatHex(vaultHash), 1),
                serialize(ConstrPlutusData.of(0, BigIntPlutusData.of(1), BigIntPlutusData.of(3),
                        BytesPlutusData.of(ShardMirror.of(3, List.of(onShard3)).root()))), null));
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 5, 900, NOW - HOUR, relayerNode);
        freeze();
        ExitRelayTask relayer = relayerOf(relayerNode, Map.of());
        assertThat(relayer.runOnce()).startsWith("nothing relayable in exit mode: shards [3] stopped");
        assertThat(submitted).isEmpty();

        ClaimLeafV1 other = reserve(6, 6, 900, NOW - HOUR, relayerNode);
        freeze();
        String outcome = relayer.runOnce();
        // Codex R5: the stopped shard is reported beside the relay.
        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 6")
                .endsWith("shards [3] stopped: their mirrors miss the live root");
        assertThat(paidBy(submitted.getFirst())).containsExactly(other.claimId());
    }

    /**
     * No exit-mode rule reads the clock, so the window starts at the later of the wall clock and the applied L1 tip:
     * an L1 whose slot time runs a day ahead of the wall clock (a devnet time advance) still includes the relayed Exit.
     */
    @Test
    void inExitModeTheValidityWindowFollowsAnL1TipAheadOfTheWallClock() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 7, 900, NOW - HOUR, relayerNode);
        freeze();
        long first = now / 1_000 + 86_400;
        frozenTipSlot = first; // the node starts while L1 time runs a day ahead of its wall clock
        ExitRelayTask relayer = relayerOf(relayerNode, Map.of());
        // Codex R1: with no TTL file the grace runs past the first tip read plus the longest window (600 slots), not
        // past the wall clock's start slot, which an L1 a day ahead has long passed.
        assertThat(relayer.runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        long tip = first + 601;
        frozenTipSlot = tip;

        assertThat(relayer.runOnce()).startsWith("relayed 1 on shard 3");

        // Codex R4: the window is [selected slot, selected slot + validity-window-slots].
        var body = tx(submitted.getFirst()).getBody();
        assertThat(body.getValidityStartInterval()).isEqualTo(tip);
        assertThat(body.getTtl()).isEqualTo(tip + 600);
    }

    /**
     * Fable N1: on a real L1 the wall clock runs ahead of the last block, and a lower bound past the tip is not valid
     * yet; the exit-mode window starts at the applied tip and ends one window past the wall clock's slot, for the
     * relayer and the acceptor alike.
     */
    @Test
    void inExitModeTheWindowStartsAtTheAppliedTipWhenTheWallClockIsAhead() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 9, 900, NOW - HOUR, relayerNode);
        deposit(0, 900, DepositAdmission.Reason.NONE, relayerNode);
        for (int i = 1; i <= 3; i++) {
            put(utxo("6a".repeat(32), i, keyAddress(RELAYER_FEE_SEED), 80_000_000, List.of(), null, null));
        }
        freeze();
        AssetSettlementExecutorFactory.CosignOnly product = (AssetSettlementExecutorFactory.CosignOnly) product(
                relayerNode, false, true);
        long wall = now / 1_000;
        long tip = wall - 30;
        frozenTipSlot = tip;

        assertThat(product.relayer().orElseThrow().runOnce()).startsWith("relayed 1 on shard 3");
        assertThat(product.acceptor().orElseThrow().runOnce()).startsWith("accepted (proved, exit mode) 1 deposits");

        assertThat(submitted).hasSize(2).allSatisfy(cbor -> {
            var body = tx(cbor).getBody();
            assertThat(body.getValidityStartInterval()).isEqualTo(tip);
            assertThat(body.getTtl()).isEqualTo(wall + 600);
        });
    }

    /**
     * Codex R3: after the grace, a view whose applied tip cannot be read defers exit-mode assembly instead of choosing
     * a slot-0 window that has already expired (and whose TTL could overwrite a persisted one); so does the acceptor.
     */
    @Test
    void inExitModeAnUnreadableTipDefersAssembly() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        freeze();
        AssetSettlementExecutorFactory.CosignOnly product = (AssetSettlementExecutorFactory.CosignOnly) product(
                relayerNode, false, true);
        ExitRelayTask relayer = product.relayer().orElseThrow();
        assertThat(relayer.runOnce()).isEqualTo("no reserved claims"); // past the grace
        reserve(3, 8, 900, NOW - HOUR, relayerNode);
        deposit(0, 900, DepositAdmission.Reason.NONE, relayerNode);
        storeDisabled = true;

        assertThat(relayer.runOnce()).startsWith("waiting: the applied L1 tip cannot be read");
        assertThat(product.acceptor().orElseThrow().runOnce()).startsWith("waiting: the applied L1 tip cannot");
        assertThat(submitted).isEmpty();
    }

    /**
     * M4a: in exit mode the acceptor submits the proved {@code Accept} of each deposit whose {@code CREDITED} record
     * the frozen root holds, proved at the frozen height with no anchor referenced and no member signature, so credited
     * value the operators never accepted becomes custody the holders' exits can spend; a non-owner relayer's delay does
     * not apply. A deposit credited above the frozen height and an {@code UNCREDITED} one are left alone (the first is
     * not in the frozen root; the second is refunded by its depositor).
     */
    @Test
    void inExitModeCreditedDepositsAreAcceptedByProofUnderTheFrozenRoot() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        ResolvedOutput.Outpoint credited = deposit(0, 900, now / 1_000, DepositAdmission.Reason.NONE, relayerNode);
        deposit(1, ANCHORED + 1, DepositAdmission.Reason.NONE, relayerNode);
        deposit(2, 900, DepositAdmission.Reason.DEPOSITS_PAUSED, relayerNode);
        freeze();
        AssetSettlementExecutorFactory.CosignOnly product = (AssetSettlementExecutorFactory.CosignOnly) product(
                relayerNode, false, true, Map.of("accept.relayer-delay-ms", "604800000"));

        String outcome = product.acceptor().orElseThrow().runOnce();

        assertThat(outcome).as(outcome).startsWith("accepted (proved, exit mode) 1 deposits");
        byte[] accept = submitted.getFirst();
        assertPasses(accept);
        assertThat(inputs(accept)).contains(credited.toString()).hasSize(2);
        assertThat(((ConstrPlutusData) leadRedeemer(accept)).getAlternative()).isEqualTo(GatewayPlutus.ACCEPT_PROVED);
        assertThat(tx(accept).getBody().getRequiredSigners()).isNullOrEmpty();
        assertThat(references(accept)).noneMatch(ref -> ref.startsWith("63".repeat(32)));
        assertThat(relayerNode.proofHeights).isNotEmpty().containsOnly(frozenHeight);
        assertThat(product.acceptor().orElseThrow().runOnce()).isEqualTo("nothing to accept");
    }

    // ------------------------------------------------------------------ the forced inbox guard (R5 / I24)

    static final byte[] INBOX_HASH = filled(28, 0x51);

    /** An output at the forced inbox carrying request {@code requestId}, created at L1 time {@code atMs}. */
    void inboxRequest(int index, Hash32 requestId, long atMs) {
        Utxo base = utxo("6e".repeat(32), index, enterprise(INBOX_HASH), 1_800_000,
                asset(HexFormat.of().formatHex(INBOX_HASH), requestId.hex(), 1), null, null);
        put(new Utxo(base.outpoint(), base.address(), base.lovelace(), base.assets(), null, null, null, null, false,
                atMs / 1_000, 10, "bb".repeat(32)));
    }

    /** The guard as the factory builds it on {@code node}, its settings parsed without the inbox (no derivation). */
    Optional<ForcedInboxGuard> guard(Node node) throws Exception {
        return guard(node, 0);
    }

    /** {@link #guard(Node)}, waiting up to {@code waitMs} for an undecided scan before launch. */
    Optional<ForcedInboxGuard> guard(Node node, long waitMs) throws Exception {
        Map<String, String> config = config(false, false);
        AssetSettlementSettings settings = AssetSettlementSettings.parse(config);
        NodeL1View l1 = new NodeL1View(node.l1UtxoView());
        CommittedClaims committed = new CommittedClaims((path, request) ->
                node.query(settings.layout().queryPath(path), request).payload());
        Map<String, String> withInbox = new LinkedHashMap<>(config);
        withInbox.put(AssetSettlementSettings.FORCED_INBOX, HexFormat.of().formatHex(INBOX_HASH));
        return AssetSettlementExecutorFactory.inboxGuard(withInbox, settings, node, l1, committed, waitMs, () -> now);
    }

    /**
     * M4a E1: a request minted before the chain followed L1 is never recorded, and after the deadline anyone could end
     * the domain with it. Before the chain's first anchor the node refuses to start on any unrecorded request, however
     * young (Fable N2: L1 delivery has no baseline yet, so even a young one is never observed): anchoring never begins
     * on such a domain. A recorded request does not refuse.
     */
    @Test
    void anyUnrecordedInboxRequestRefusesTheStartBeforeTheFirstAnchor() throws Exception {
        seed();
        Node node = new Node(MEMBER_SEED);
        Hash32 recorded = Hash32.of(filled(32, 0x71));
        node.ledger.forcedRecords.add(recorded);
        inboxRequest(0, recorded, NOW - 2 * HOUR);
        assertThat(guard(node)).isPresent(); // no live anchor, but nothing orphaned

        Hash32 young = Hash32.of(filled(32, 0x72));
        inboxRequest(1, young, NOW - 60_000);
        assertThatThrownBy(() -> guard(node)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(young.hex()).hasMessageContaining("R5/I24")
                .hasMessageContaining("redo the launch ceremony with fresh seed outpoints");

        Hash32 old = Hash32.of(filled(32, 0x73));
        inboxRequest(2, old, NOW - 2 * HOUR);
        assertThatThrownBy(() -> guard(node)).hasMessageContaining(old.hex()).hasMessageContaining(young.hex());
    }

    /**
     * After launch an orphan would refuse every node and leave the requests still in flight unrecorded, so the check is
     * a loud alert instead: the node starts, and every reconciliation pass names the orphan in its outcome (Fable N3).
     * A request still within the stability window plus the margin is not one yet; an undecided scan says so.
     */
    @Test
    void afterLaunchAnOrphanIsAnAlertInEveryReconciliationOutcome() throws Exception {
        seed();
        anchor();
        Node node = new Node(MEMBER_SEED);
        Hash32 orphan = Hash32.of(filled(32, 0x74));
        Hash32 young = Hash32.of(filled(32, 0x76));
        inboxRequest(0, orphan, NOW - 2 * HOUR);
        inboxRequest(1, young, NOW - 60_000);
        ForcedInboxGuard guard = guard(node).orElseThrow();

        assertThat(guard.scan(false).orphans()).extracting(ForcedInboxGuard.Orphan::requestId).containsExactly(orphan);
        ReconciliationTask doctor = new ReconciliationTask(new NodeL1View(node.l1UtxoView()),
                new CommittedClaims((path, request) -> node.query(path, request).payload()),
                AssetSettlementSettings.parse(config(false, false)).pins(), Optional.empty(), () -> now);
        doctor.useInboxGuard(guard);
        String outcome = doctor.runOnce();
        assertThat(outcome).contains("never recorded").contains(orphan.hex()).doesNotContain(young.hex());
        assertThat(doctor.inboxOrphans()).extracting(ForcedInboxGuard.Orphan::requestId).containsExactly(orphan);
        assertThat(doctor.runOnce()).contains(orphan.hex()); // every pass, not only when it changes

        node.ledger.forcedRecords.add(orphan);
        assertThat(doctor.runOnce()).doesNotContain("never recorded");
        assertThat(doctor.inboxOrphans()).isEmpty();
        storeDisabled = true;
        assertThat(doctor.runOnce()).contains("forced inbox check undecided: the applied L1 tip cannot be read");
    }

    /**
     * Gateway readiness gates: before the first anchor, a scan that cannot read the L1 view refuses the start (after
     * waiting for it to decide), so the anchor bootstrap never follows an unchecked inbox. One that decides in time
     * starts; after launch an undecided scan is only reported.
     */
    @Test
    void anUndecidedInboxScanRefusesTheStartBeforeTheFirstAnchor() throws Exception {
        seed();
        Node node = new Node(MEMBER_SEED);
        storeDisabled = true;
        assertThatThrownBy(() -> guard(node)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("could not be checked").hasMessageContaining("Refusing to start");
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor().schedule(() -> storeDisabled = false, 500,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(guard(node, 30_000)).isPresent();
    }

    /**
     * ADR-072 T9, the transition: the node starts while its scan is still unknown (it decides within the start wait),
     * a forced request is minted afterwards, and the anchor bootstrap's fresh scan finds it and refuses. A scan from an
     * unreadable or stale L1 view waits (retryable) and submits nothing.
     */
    @Test
    void theAnchorBootstrapRunsAFreshScanThatWaitsWhenUndecidedAndRefusesARequestMintedAfterStart()
            throws Exception {
        seed();
        Node node = new Node(MEMBER_SEED);
        Hash32 recorded = Hash32.of(filled(32, 0x78));
        node.ledger.forcedRecords.add(recorded);
        inboxRequest(0, recorded, NOW - 2 * HOUR);
        storeDisabled = true;
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor().schedule(() -> storeDisabled = false, 500,
                java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(guard(node, 30_000)).isPresent();
        var check = node.bootstrapCheck;
        assertThat(check).isNotNull();
        assertThat(check.check()).isEmpty();

        storeDisabled = true;
        assertThat(check.check()).hasValueSatisfying(refusal -> {
            assertThat(refusal.reason()).isEqualTo("forced-inbox-undecided");
            assertThat(refusal.retryable()).isTrue();
            assertThat(refusal.message()).contains("submits nothing");
        });
        storeDisabled = false;
        frozenTipSlot = (now - 2 * HOUR) / 1_000;
        assertThat(check.check()).hasValueSatisfying(refusal -> {
            assertThat(refusal.reason()).isEqualTo("forced-inbox-undecided");
            assertThat(refusal.message()).contains("stale");
        });
        frozenTipSlot = null;

        Hash32 minted = Hash32.of(filled(32, 0x79));
        inboxRequest(1, minted, now - 5_000);
        assertThat(check.check()).hasValueSatisfying(refusal -> {
            assertThat(refusal.reason()).isEqualTo("forced-inbox-orphan");
            assertThat(refusal.retryable()).isFalse();
            assertThat(refusal.message()).contains(minted.hex()).contains("redo the launch ceremony")
                    .contains("run anchor again before starting a new ceremony");
        });
        node.ledger.forcedRecords.add(minted);
        assertThat(check.check()).isEmpty();
    }

    /**
     * Gateway readiness gates: a restarted, already launched chain (its anchor bootstrap recorded in committed state)
     * whose L1 view cannot be read yet starts, deferring the inbox check; the inbox holds a recorded request.
     */
    @Test
    void aLaunchedChainRestartingWithAnUnreadableL1ViewStarts() throws Exception {
        seed();
        Node node = new Node(MEMBER_SEED);
        Hash32 recorded = Hash32.of(filled(32, 0x77));
        node.ledger.forcedRecords.add(recorded);
        inboxRequest(0, recorded, NOW - 2 * HOUR);
        storeDisabled = true;
        assertThatThrownBy(() -> guard(node)).hasMessageContaining("could not be checked");
        // [1, shard_bootstrap_tx, anchor_bootstrap_tx, height, anchor_advance_tx]: the anchor bootstrap is recorded.
        node.ledger.gate = concat(concat(HexFormat.of().parseHex("850140" + "5820"), filled(32, 0xe3)),
                concat(HexFormat.of().parseHex("00" + "5820"), filled(32, 0xe4)));
        assertThat(guard(node)).isPresent();
    }

    /**
     * Gateway readiness gates: a scan reads at most MAX_PAGES x PAGE inbox outputs. An unrecorded request beyond them
     * was never checked, so such a scan cannot decide; it is never reported as clean.
     */
    @Test
    void aScanThatReachesThePageLimitCannotDecide() throws Exception {
        seed();
        anchor();
        Node node = new Node(MEMBER_SEED);
        int limit = NodeL1View.MAX_PAGES * NodeL1View.PAGE;
        for (int i = 0; i < limit; i++) {
            byte[] id = new byte[32];
            id[0] = 0x5a;
            id[30] = (byte) (i >>> 8);
            id[31] = (byte) i;
            node.ledger.forcedRecords.add(Hash32.of(id));
            inboxRequest(i, Hash32.of(id), NOW - 2 * HOUR);
        }
        assertThat(guard(node).orElseThrow().scan(false).unknown()).isPresent();
        Hash32 beyond = Hash32.of(filled(32, 0x7e));
        inboxRequest(limit, beyond, NOW - 2 * HOUR);
        ForcedInboxGuard.Scan scan = guard(node).orElseThrow().scan(false);
        assertThat(scan.unknown()).hasValueSatisfying(reason -> assertThat(reason).contains("more than " + limit));
        assertThat(scan.orphans()).isEmpty();
    }

    /** ADR-066 D8: on a composite chain the record is read through the component's scoped view. */
    @Test
    void onACompositeChainTheInboxGuardReadsTheComponentsRecords() throws Exception {
        useLayout(ProofKeyLayout.composite("payments"));
        seed();
        Node node = new Node(MEMBER_SEED);
        Hash32 recorded = Hash32.of(filled(32, 0x75));
        node.ledger.forcedRecords.add(recorded);
        inboxRequest(0, recorded, NOW - 2 * HOUR);

        assertThat(guard(node).orElseThrow().scan(true).orphans()).isEmpty();
        assertThat(node.queried).contains("components/payments/" + CommittedClaims.FORCED);
    }

    /** Replaces the vault's accepted custody with outputs of these lovelace amounts, each with plenty of USDM. */
    void custody(long... lovelace) {
        synchronized (l1) {
            l1.keySet().removeIf(key -> key.startsWith("61".repeat(32)));
        }
        for (int i = 0; i < lovelace.length; i++) {
            put(utxo("61".repeat(32), i, enterprise(vaultHash), lovelace[i],
                    asset("f0".repeat(28), "5553444d", 100_000), HexFormat.of().parseHex("d87a8180"), null));
        }
    }

    /** Includes {@code signedTx} on the L1: its inputs leave the view and its outputs join it. */
    void land(byte[] signedTx) throws Exception {
        Transaction tx = tx(signedTx);
        String id = TransactionUtil.getTxHash(signedTx);
        for (var input : tx.getBody().getInputs()) spend(input.getTransactionId() + "#" + input.getIndex());
        var outputs = tx.getBody().getOutputs();
        for (int i = 0; i < outputs.size(); i++) {
            var out = outputs.get(i);
            List<AssetAmount> assets = new ArrayList<>();
            if (out.getValue().getMultiAssets() != null) {
                for (var multi : out.getValue().getMultiAssets()) {
                    for (var a : multi.getAssets()) {
                        assets.add(new AssetAmount(multi.getPolicyId(),
                                HexFormat.of().formatHex(a.getNameAsBytes()), a.getValue()));
                    }
                }
            }
            byte[] datum = out.getInlineDatum() == null ? null : out.getInlineDatum().serializeToBytes();
            put(new Utxo(new Outpoint(id, i), out.getAddress(), out.getValue().getCoin(), assets, null, datum, null,
                    null, false, 100, 10, "bb".repeat(32)));
        }
    }

    /**
     * Fable P2-2: with the owner down, a relaying member proves an {@code Accept} with its own wallet and assembly,
     * and then relays an {@code Exit} that spends the custody it accepted.
     */
    @Test
    void withTheOwnerDownARelayerProvesAnAcceptAndRelaysAnExitFromIt() throws Exception {
        seed();
        custody(); // no accepted custody yet
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 71, 900, NOW - 2 * DAY, relayerNode);
        for (int i = 0; i < 5; i++) deposit(i, 900, DepositAdmission.Reason.NONE, relayerNode);
        anchor();
        AssetSettlementExecutorFactory.CosignOnly product =
                (AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true);
        assertThat(product.effectTypes()).isEmpty();
        ExitRelayTask relayer = product.relayer().orElseThrow();
        assertThat(relayer.runOnce()).as("nothing to pay from yet").contains("shard 3:");

        String accepted = product.acceptor().orElseThrow().runOnce();

        assertThat(accepted).as(accepted).startsWith("accepted (proved) 5 deposits");
        byte[] accept = submitted.getLast();
        assertPasses(accept);
        assertThat(tx(accept).getBody().getRequiredSigners()).isNullOrEmpty();
        assertThat(inputs(accept)).contains("6a".repeat(32) + "#0"); // the relayer's own fee wallet
        land(accept);

        String relayed = relayer.runOnce();
        assertThat(relayed).as(relayed).startsWith("relayed 1 on shard 3");
        byte[] exit = submitted.getLast();
        assertPasses(exit);
        assertThat(inputs(exit)).contains(TransactionUtil.getTxHash(accept) + "#0");
        assertThat(paidBy(exit)).containsExactly(claim.claimId());
    }

    /** The claim ids an Exit or Settle pays, from its vault continuation (output k, after the k payouts). */
    static List<Hash32> paidBy(byte[] cbor) {
        Transaction tx = tx(cbor);
        int k = tx.getBody().getOutputs().size() - 3;
        return GatewayPlutus.decodeContinuation(tx.getBody().getOutputs().get(k).getInlineDatum());
    }

    /**
     * Codex P1-2, first case: an older claim no Exit can pay (one vault input of 6 ADA cannot cover 8 ADA and the
     * 2 ADA floor) does not take its shard's turn: the later 2 ADA claim on the same shard is relayed.
     */
    @Test
    void anUnpayableClaimDoesNotStarveTheNextClaimOnItsShard() throws Exception {
        useExitCap(1);
        seed();
        custody(6_000_000, 6_000_000);
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 51, 900, NOW - 3 * DAY, 8_000_000, relayerNode);
        ClaimLeafV1 payable = reserve(3, 52, 900, NOW - 2 * DAY, 2_000_000, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true,
                Map.of("max-exit-batch", "1", "max-vault-inputs", "1"))).relayer().orElseThrow();

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).contains("relayed 1 on shard 3");
        assertThat(submitted).hasSize(1);
        assertPasses(submitted.getFirst());
        assertThat(paidBy(submitted.getFirst())).containsExactly(payable.claimId());
    }

    /**
     * Codex P1-2, second case: custody that cannot pay the whole batch (8 ADA for two 4 ADA claims and a 2 ADA floor)
     * pays a smaller one.
     */
    @Test
    void custodyShortOfTheBatchPaysASmallerOne() throws Exception {
        seed();
        custody(8_000_000);
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 older = reserve(3, 53, 900, NOW - 3 * DAY, 4_000_000, relayerNode);
        reserve(3, 54, 900, NOW - 2 * DAY, 4_000_000, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true))
                .relayer().orElseThrow();

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertThat(submitted).hasSize(1);
        assertPasses(submitted.getFirst());
        assertThat(paidBy(submitted.getFirst())).containsExactly(older.claimId());
    }

    // ------------------------------------------------------------------ robustness

    /** A second vault, configured first, whose vault and shard addresses the L1 view cannot read. */
    // ADR-066 D8 (Codex N3): a correctly pinned ADA vault, so the node starts; its L1 addresses are what fail.
    static final byte[] BROKEN_VAULT_HASH = DedicatedVaults.hash(AssetId.ADA, SettlementFixtures.shardPolicy(0xb3),
            ProofKeyLayout.standalone(), 16, 8, 2_000_000, 7 * DAY);
    static final byte[] BROKEN_SHARD_HASH = HexFormat.of().parseHex(SettlementFixtures.shardPolicy(0xb3));

    /** The settings with the broken ADA vault as vault 0 and this test's vault as vault 1. */
    Map<String, String> withBrokenVaultFirst(Map<String, String> config) {
        Map<String, String> out = new LinkedHashMap<>();
        config.forEach((key, value) -> out.put(key.startsWith("vaults.0.") ? "vaults.1." + key.substring(9) : key,
                value));
        out.put("vaults.0.asset", "lovelace");
        out.put("vaults.0.script-hash", HexFormat.of().formatHex(BROKEN_VAULT_HASH));
        out.put("vaults.0.address", enterprise(BROKEN_VAULT_HASH));
        out.put("vaults.0.shard-policy-id", SettlementFixtures.shardPolicy(0xb3));
        out.put("vaults.0.shard-seed", SettlementFixtures.seed(0xb3));
        out.put("vaults.0.shard-script-hash", HexFormat.of().formatHex(BROKEN_SHARD_HASH));
        out.put("vaults.0.shard-address", enterprise(BROKEN_SHARD_HASH));
        out.put("vaults.0.script-ref", "65".repeat(32) + "#0");
        out.put("vaults.0.shard-script-ref", "65".repeat(32) + "#1");
        return out;
    }

    /**
     * Fable P3-2 and P3-4: a vault whose L1 reads fail is reported and does not stop the next vault's Accept or Exit,
     * and the relayer walks the claim index once per pass for every vault.
     */
    @Test
    void oneVaultsFailureDoesNotStopTheOthersAndTheClaimIndexIsWalkedOncePerPass() throws Exception {
        seed();
        brokenAddresses.add(enterprise(BROKEN_VAULT_HASH));
        brokenAddresses.add(enterprise(BROKEN_SHARD_HASH));
        Node relayerNode = new Node(MEMBER_SEED);
        // A reserved claim of the broken vault, so its relaying reaches its unreadable shard.
        Hash32 brokenVault = GatewayIds.vaultId(DOMAIN, AssetId.ADA, 0);
        ClaimLeafV1 template = reserve(2, 81, 900, NOW - 2 * DAY);
        ClaimLeafV1 broken = new ClaimLeafV1(template.claimId(), brokenVault, ClaimKind.USER_WITHDRAWAL,
                AssetValue.single(AssetId.ADA, BigInteger.valueOf(3_000_000)), BigInteger.ZERO, template.recipient(),
                900, NOW - 2 * DAY);
        relayerNode.ledger.leaves.put(broken.claimId(), broken);
        relayerNode.ledger.status.put(broken.claimId(),
                SettlementRecords.ClaimStatusV1.reserved(broken.claimId(), broken.reservedHeight()));
        ClaimLeafV1 claim = reserve(3, 82, 900, NOW - 2 * DAY, relayerNode);
        deposit(0, 900, DepositAdmission.Reason.NONE, relayerNode);
        anchor();
        List<AppEffectExecutor> products;
        long at = now;
        now = at - startedAgoMs;
        try {
            products = AssetSettlementExecutorFactory.create(withBrokenVaultFirst(config(false, true)), relayerNode,
                    () -> now);
        } finally {
            now = at;
        }
        var product = (AssetSettlementExecutorFactory.CosignOnly) products.getFirst();

        String accepted = product.acceptor().orElseThrow().runOnce();
        assertThat(accepted).as(accepted).startsWith("vault " + brokenVault + " failed:")
                .contains("; accepted (proved) 1 deposits");

        // The Accept spent the relayer's fee output: fund the Exit.
        put(utxo("6a".repeat(32), 1, keyAddress(RELAYER_FEE_SEED), 80_000_000, List.of(), null, null));
        relayerNode.ledger.indexWalks.set(0);
        String relayed = product.relayer().orElseThrow().runOnce();
        assertThat(relayed).as(relayed).startsWith("vault " + brokenVault + " failed:")
                .contains("; relayed 1 on shard 3");
        assertThat(paidBy(submitted.getLast())).containsExactly(claim.claimId());
        assertThat(relayerNode.ledger.indexWalks).hasValue(1);

        // Each task's pass reaches the status and metrics through its own product (D15a): one vault failed, the
        // other acted, so the pass is a success.
        assertThat(products).extracting(AppEffectExecutor::id).containsExactly(AssetSettlementExecutorFactory.SCHEME,
                TaskProduct.ACCEPT, TaskProduct.EXIT_RELAY, TaskProduct.RECONCILIATION);
        for (AppEffectExecutor task : products.subList(1, 3)) {
            assertThat(task.operationalSnapshot().attempts()).as(task.id()).isEqualTo(1);
            assertThat(task.operationalSnapshot().successes()).as(task.id()).isEqualTo(1);
        }
        // A pass that cannot act (no live anchor) is a retryable failure; a pass with nothing to do is not counted.
        synchronized (l1) {
            l1.keySet().removeIf(key -> key.startsWith("63".repeat(32)));
        }
        product.relayer().orElseThrow().runOnce();
        assertThat(products.get(2).operationalSnapshot().retryableFailures()).isEqualTo(1);
    }

    @Test
    void taskPassesAreClassifiedByTheirMostSignificantVaultOutcome() {
        assertThat(TaskProduct.worst(List.of("nothing to accept", "accepted (proved) 1 deposits in x"),
                DepositAcceptor::acted, DepositAcceptor::idle)).isEqualTo(TaskProduct.Pass.ACTED);
        assertThat(TaskProduct.worst(List.of("nothing to accept"), DepositAcceptor::acted, DepositAcceptor::idle))
                .isEqualTo(TaskProduct.Pass.IDLE);
        assertThat(TaskProduct.worst(List.of("no live anchor", "nothing to accept"), DepositAcceptor::acted,
                DepositAcceptor::idle)).isEqualTo(TaskProduct.Pass.WAITING);
        assertThat(TaskProduct.worst(List.of("vault 00 failed: boom", "no live anchor"), ExitRelayTask::acted,
                ExitRelayTask::idle)).isEqualTo(TaskProduct.Pass.FAILED);
        assertThat(TaskProduct.worst(List.of("shard 2: short, relayed 1 on shard 4 in tx"), ExitRelayTask::acted,
                ExitRelayTask::idle)).isEqualTo(TaskProduct.Pass.ACTED);
        TaskProduct idle = new TaskProduct(TaskProduct.ACCEPT);
        idle.record(TaskProduct.Pass.IDLE);
        assertThat(idle.operationalSnapshot().attempts()).isZero();
    }

    /** Fable P3-3: an Error thrown by a pass is logged; the timer keeps running the later passes. */
    @Test
    void aPassThatThrowsAnErrorDoesNotStopTheTimer() throws Exception {
        java.util.concurrent.CountDownLatch passes = new java.util.concurrent.CountDownLatch(3);
        try (SettlementTasks tasks = new SettlementTasks(CHAIN)) {
            tasks.every(5, "failing pass", () -> {
                passes.countDown();
                throw new AssertionError("a pass that fails with an Error");
            });
            assertThat(passes.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
    }

    // ------------------------------------------------------------------ the concurrency contract

    /**
     * On the owner, a Settle, the Accept batcher and the exit relayer run at once on three threads: they serialize on
     * one assembly lock, no two submissions spend one outpoint, the relayer leaves the shard a pending Settle spends,
     * and a Settle on the shard a pending Exit spends waits for its inclusion.
     */
    @Test
    void theRelayerAndTheAcceptBatcherShareTheSettleExecutorsAssembly() throws Exception {
        seed();
        // Each transaction spends up to three fee-wallet outputs: enough for four at once.
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        // Shard 3: an eligible claim that a Settle batch also names. Shard 4: an eligible claim only the relayer pays.
        ClaimLeafV1 settled = reserve(3, 11, 900, NOW - 2 * DAY, owner, member);
        ClaimLeafV1 relayed = reserve(4, 12, 900, NOW - 2 * DAY, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, true);
        product(member, false, false);
        pump(owner, member);
        PendingEffect settle = effect(new SettlementBatchV1(VAULT, 3, List.of(settled.claimId())), 0);

        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(3);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        var settleResult = workers.submit(() -> {
            start.await();
            return executor.execute(attempt(1, new byte[0]), settle);
        });
        var relayResult = workers.submit(() -> {
            start.await();
            return executor.relayer().orElseThrow().runOnce();
        });
        var acceptResult = workers.submit(() -> {
            start.await();
            return executor.acceptor().orElseThrow().runOnce();
        });
        start.countDown();
        EffectExecution settleOutcome = settleResult.get(120, java.util.concurrent.TimeUnit.SECONDS);
        String relayOutcome = relayResult.get(120, java.util.concurrent.TimeUnit.SECONDS);
        String acceptOutcome = acceptResult.get(120, java.util.concurrent.TimeUnit.SECONDS);
        workers.shutdown();

        assertNoDoubleSpend();
        synchronized (submitted) {
            for (byte[] cbor : submitted) assertPasses(cbor);
        }
        assertThat(acceptOutcome).as(acceptOutcome).startsWith("accepted (co-signed) 1 deposits");
        // Whichever went first, shard 4's claim is relayed; shard 3's claim is paid once, by the Settle or the Exit.
        assertThat(relayOutcome).as(relayOutcome).contains("on shard 4");
        List<Hash32> paidOnShard3 = new ArrayList<>();
        synchronized (submitted) {
            for (byte[] cbor : submitted) {
                Transaction tx = tx(cbor);
                for (var out : tx.getBody().getOutputs()) {
                    if (!paysVault(out) || out.getInlineDatum() == null) continue;
                    for (Hash32 id : GatewayPlutus.decodeContinuation(out.getInlineDatum())) {
                        if (id.equals(settled.claimId())) paidOnShard3.add(id);
                    }
                }
            }
        }
        assertThat(paidOnShard3).hasSize(1);
        if (settleOutcome instanceof EffectExecution.Submitted) {
            assertThat(relayOutcome).doesNotContain("on shard 3");
        } else {
            assertThat(settleOutcome).isInstanceOf(EffectExecution.Retry.class);
            assertThat(executor.lastOutcome())
                    .isIn("awaiting the pending payout on this shard", "awaiting confirmation");
        }
        assertThat(relayed.claimId()).isNotEqualTo(settled.claimId());
    }

    /**
     * Both orders, one at a time: a pending Settle keeps the relayer off its shard (and its fee and custody inputs),
     * and a pending Exit makes a Settle on its shard wait; an Accept never takes a pending payout's fee input.
     */
    @Test
    void aPendingPayoutKeepsTheOtherOffItsShardAndItsInputs() throws Exception {
        seed();
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 first = reserve(3, 21, 900, NOW - 2 * DAY, owner, member);
        ClaimLeafV1 second = reserve(6, 22, 900, NOW - 2 * DAY, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, true);
        product(member, false, false);
        pump(owner, member);

        // The Settle goes first on shard 3: the relayer leaves shard 3 and pays shard 6.
        EffectExecution settle = executor.execute(attempt(1, new byte[0]),
                effect(new SettlementBatchV1(VAULT, 3, List.of(first.claimId())), 0));
        assertThat(settle).as(executor.lastOutcome()).isInstanceOf(EffectExecution.Submitted.class);
        String relayed = executor.relayer().orElseThrow().runOnce();
        assertThat(relayed).as(relayed).startsWith("relayed 1 on shard 6").doesNotContain("shard 3");
        // The Accept takes neither one's fee inputs.
        assertThat(executor.acceptor().orElseThrow().runOnce()).startsWith("accepted (co-signed) 1 deposits");
        assertNoDoubleSpend();
        synchronized (submitted) {
            for (byte[] cbor : submitted) assertPasses(cbor);
        }

        // The Exit is pending on shard 6: a Settle there waits for its inclusion instead of conflicting with it.
        EffectExecution waiting = executor.execute(attempt(1, new byte[0]),
                effect(new SettlementBatchV1(VAULT, 6, List.of(second.claimId())), 1));
        assertThat(waiting).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("awaiting the pending payout on this shard");
        assertThat(submitted).hasSize(3);
    }

    // ------------------------------------------------------------------ hold lifetime (r22: L1 evidence only)

    /** A transaction assembled at NOW has its TTL slot one validity window (600 slots of 1 s) later. */
    static final long TTL_MS = 600_000;
    /** The startup grace without a pending-TTL file: the longest permitted window plus the slack. */
    static final long GRACE_MS = AssetSettlementSettings.MAX_VALIDITY_WINDOW_MS + OwnerAssembly.SLACK_MS;

    /**
     * Codex P1-1: a Settle whose effect expires is never probed again; its hold ends once the L1 view is past its TTL
     * slot, freeing its fee input and shard, and its journal entry goes with it.
     */
    @Test
    void anExpiredSettleEffectFreesItsWalletAndShardOnceL1PassesItsTtl() throws Exception {
        seed(); // one plain fee-wallet output
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 first = reserve(3, 41, 900, NOW - HOUR, owner, member);
        ClaimLeafV1 second = reserve(3, 42, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);
        PendingEffect later = effect(new SettlementBatchV1(VAULT, 3, List.of(second.claimId())), 1);
        assertThat(executor.execute(attempt(1, new byte[0]),
                effect(new SettlementBatchV1(VAULT, 3, List.of(first.claimId())), 0)))
                .as(executor.lastOutcome()).isInstanceOf(EffectExecution.Submitted.class);

        // Its effect expires: the runtime never probes it again. Until L1 is past its TTL it still holds both.
        now = NOW + TTL_MS;
        assertThat(executor.acceptor().orElseThrow().runOnce()).isEqualTo("no fee wallet funds");
        assertThat(executor.execute(attempt(1, new byte[0]), later)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("awaiting the pending payout on this shard");
        assertThat(executor.journalSize()).isEqualTo(1);

        // Past it, the fee input and the shard are free again, and the expired effect's journal entry is gone.
        now = NOW + TTL_MS + 1_000;
        assertThat(executor.execute(attempt(1, new byte[0]), later)).as(executor.lastOutcome())
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(executor.journalSize()).isEqualTo(1);
        assertThat(submitted).hasSize(2);
        assertThat(inputs(submitted.get(1))).contains("60".repeat(32) + "#0", "62".repeat(32) + "#3");
    }

    /**
     * Codex (rollback revival): an Accept submitted against anchor A is not given up when the anchor moves to B,
     * because A can be restored by a rollback and the Accept land after all. No second transaction spends its fee input
     * until L1 is past its TTL.
     */
    @Test
    void anAcceptWhoseAnchorMovesKeepsItsFeeInputUntilL1PassesItsTtl() throws Exception {
        seed(); // one plain fee-wallet output
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 31, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);
        assertThat(executor.acceptor().orElseThrow().runOnce()).startsWith("accepted (co-signed) 1 deposits");
        PendingEffect settle = effect(new SettlementBatchV1(VAULT, 3, List.of(claim.claimId())), 0);

        now = NOW + 60_000;
        anchorHeight = ANCHORED + 1;
        anchor(); // A is spent by the advance to B
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("no fee wallet funds");
        anchorHeight = ANCHORED;
        anchor(); // a rollback restores A
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("no fee wallet funds");
        assertThat(submitted).hasSize(1);

        now = NOW + TTL_MS + 1_000;
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).as(executor.lastOutcome())
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(inputs(submitted.getLast())).contains("60".repeat(32) + "#0");
    }

    /**
     * Codex (stale view): the wall clock passes the Accept's TTL while the node's L1 view is stuck before it; the
     * Accept may have landed unseen, so its consumed fee input is not reused. Once the view catches up and shows it
     * landed, the next transaction spends its change instead.
     */
    @Test
    void aStaleViewKeepsTheConsumedFeeInputHeld() throws Exception {
        seed(); // one plain fee-wallet output
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 32, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);
        assertThat(executor.acceptor().orElseThrow().runOnce()).startsWith("accepted (co-signed) 1 deposits");
        byte[] accept = submitted.getFirst();
        PendingEffect settle = effect(new SettlementBatchV1(VAULT, 3, List.of(claim.claimId())), 0);

        frozenTipSlot = NOW / 1_000;
        now = NOW + 20 * 60_000;
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("no fee wallet funds");

        // The view catches up: the Accept landed.
        land(accept);
        frozenTipSlot = null;
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).as(executor.lastOutcome())
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(inputs(submitted.getLast())).doesNotContain("60".repeat(32) + "#0")
                .contains(TransactionUtil.getTxHash(accept) + "#1");
        assertNoDoubleSpend();
    }

    /**
     * Codex: a Settle whose confirmation times out closes its effect, but the transaction may still land until its
     * TTL, so its fee input stays held until L1 is past it.
     */
    @Test
    void aSettleWhoseConfirmationTimesOutKeepsItsFeeInputUntilL1PassesItsTtl() throws Exception {
        seed(); // one plain fee-wallet output
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 33, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false,
                Map.of("inclusion-timeout-ms", "60000", "stability-window-ms", "30000"));
        product(member, false, false);
        pump(owner, member);
        PendingEffect settle = effect(new SettlementBatchV1(VAULT, 3, List.of(claim.claimId())), 0);
        byte[] ref = ((EffectExecution.Submitted) executor.execute(attempt(1, new byte[0]), settle)).externalRef();

        now = NOW + 61_000;
        EffectExecution timedOut = executor.execute(attempt(2, ref), settle);
        assertThat(timedOut).isInstanceOf(EffectExecution.Failed.class);
        assertThat(((EffectExecution.Failed) timedOut).retryable()).isFalse();
        assertThat(executor.journalSize()).isZero();
        assertThat(executor.acceptor().orElseThrow().runOnce()).isEqualTo("no fee wallet funds");

        now = NOW + TTL_MS + 1_000;
        assertThat(executor.acceptor().orElseThrow().runOnce()).startsWith("accepted (co-signed) 1 deposits");
    }

    /**
     * Codex P2-5: holds are in memory. Without a pending-TTL file a node that (re)starts assembles nothing for the
     * longest permitted validity window plus the slack, whatever its own window setting (Codex: a restart with a
     * shorter validity-window-slots); a Settle submitted before it is still probed from its persisted reference.
     */
    @Test
    void aStartedNodeAssemblesNothingUntilItsGraceHasPassed() throws Exception {
        seed();
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 61, 900, NOW - 2 * DAY, owner, member);
        ClaimLeafV1 other = reserve(4, 62, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        product(member, false, false);
        pump(owner, member);
        AssetSettlementExecutor before = (AssetSettlementExecutor) product(owner, true, true);
        PendingEffect pending = effect(new SettlementBatchV1(VAULT, 4, List.of(other.claimId())), 1);
        byte[] ref = ((EffectExecution.Submitted) before.execute(attempt(1, new byte[0]), pending)).externalRef();

        // The node restarts with a shorter window: its holds are gone, and the old window still bounds what is pending.
        startedAgoMs = 0;
        AssetSettlementExecutor restarted = (AssetSettlementExecutor) product(owner, true, true,
                Map.of("validity-window-slots", "10"));
        PendingEffect fresh = effect(new SettlementBatchV1(VAULT, 3, List.of(claim.claimId())), 0);
        assertThat(restarted.acceptor().orElseThrow().runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        assertThat(restarted.relayer().orElseThrow().runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        assertThat(restarted.execute(attempt(1, new byte[0]), fresh)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(restarted.lastOutcome()).isEqualTo(OwnerAssembly.WARMING_UP);
        assertThat(restarted.execute(attempt(2, ref), pending)).as("the pending Settle is still probed")
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(submitted).hasSize(1);

        now = NOW + GRACE_MS - 1_000;
        assertThat(restarted.acceptor().orElseThrow().runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        now = NOW + GRACE_MS + 1_000;
        assertThat(restarted.acceptor().orElseThrow().runOnce()).startsWith("accepted (co-signed) 1 deposits");
        assertThat(restarted.relayer().orElseThrow().runOnce()).startsWith("relayed 1 on shard 3");
    }

    /**
     * Codex P2-5 and Fable P3-1: with a pending-TTL file, a restart waits exactly until the L1 view is past the latest
     * TTL submitted before it, even with a shorter window setting after the restart, and not at all when that TTL is
     * already past.
     */
    @Test
    void aRestartWaitsUntilL1PassesThePersistedTtl() throws Exception {
        seed();
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        Path ttlFile = temp.resolve("state").resolve("asset-settlement.pending-ttl");
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(4, 63, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        deposit(1, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        product(member, false, false);
        pump(owner, member);
        Map<String, String> withFile = Map.of("pending-ttl-file", ttlFile.toString());
        AssetSettlementExecutor before = (AssetSettlementExecutor) product(owner, true, false, withFile);
        assertThat(before.execute(attempt(1, new byte[0]),
                effect(new SettlementBatchV1(VAULT, 4, List.of(claim.claimId())), 0)))
                .isInstanceOf(EffectExecution.Submitted.class);
        assertThat(Files.readString(ttlFileOf(ttlFile, CHAIN, FEE_SEED)).trim())
                .isEqualTo(Long.toString(NOW / 1_000 + 600));

        startedAgoMs = 0;
        now = NOW + 5 * 60_000;
        Map<String, String> shorter = new LinkedHashMap<>(withFile);
        shorter.put("validity-window-slots", "10");
        DepositAcceptor restarted = ((AssetSettlementExecutor) product(owner, true, false, shorter)).acceptor()
                .orElseThrow();
        assertThat(restarted.runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        now = NOW + TTL_MS;
        assertThat(restarted.runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        now = NOW + TTL_MS + 1_000; // before the no-file grace would end
        assertThat(restarted.runOnce()).startsWith("accepted (co-signed)");

        // Restarted again an hour later: the persisted TTL is long past, so it assembles at once.
        now = NOW + HOUR;
        DepositAcceptor later = ((AssetSettlementExecutor) product(owner, true, false, withFile)).acceptor()
                .orElseThrow();
        assertThat(later.runOnce()).isNotEqualTo(OwnerAssembly.WARMING_UP);
    }

    /** Fable P3-1: a relaying non-owner's validity window, and so its holds, are bounded like the owner's. */
    @Test
    void aRelayersValidityWindowIsBounded() throws Exception {
        Node relayerNode = new Node(MEMBER_SEED);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> product(relayerNode, false, true,
                Map.of("validity-window-slots", "601"))).hasMessageContaining("validity-window-slots");
        assertThat(product(new Node(MEMBER_SEED), false, false, Map.of("validity-window-slots", "601"))
                .effectTypes()).as("a member that builds nothing is not bounded").isEmpty();
    }

    /**
     * Codex and Fable P2-1: a landed payout's inserts stay in the mirror until committed state accounts for them, even
     * once every output of that payout is spent (its first payout by its recipient), so the shard is not stopped and
     * a third claim is still relayed after two consecutive Exits on it.
     */
    @Test
    void aLandedPayoutsInsertsStayUntilCommittedSoTheShardKeepsRelaying() throws Exception {
        useExitCap(1);
        seed();
        custody(50_000_000); // one custody output: each Exit continues the previous one's
        Node relayerNode = new Node(MEMBER_SEED);
        List<ClaimLeafV1> claims = new ArrayList<>();
        for (int i = 0; i < 3; i++) claims.add(reserve(3, 91 + i, 900, NOW - 3 * DAY + i * HOUR, relayerNode));
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true,
                Map.of("max-exit-batch", "1"))).relayer().orElseThrow();

        for (int i = 0; i < 2; i++) {
            String outcome = relayer.runOnce();
            assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
            assertPasses(submitted.getLast());
            assertThat(paidBy(submitted.getLast())).containsExactly(claims.get(i).claimId());
            land(submitted.getLast());
        }
        // The first claim's recipient spends its payout: every output of the first Exit is now spent.
        spend(TransactionUtil.getTxHash(submitted.getFirst()) + "#0");

        String third = relayer.runOnce();
        assertThat(third).as(third).startsWith("relayed 1 on shard 3");
        assertPasses(submitted.getLast());
        assertThat(paidBy(submitted.getLast())).containsExactly(claims.get(2).claimId());
    }

    /**
     * Codex P1 (r22): payout custody pages through the vault address. With 5,000 outputs that are not custody ahead of
     * the accepted custody, a Settle and a relayed Exit still find it.
     */
    @Test
    void payoutCustodyPastTheFirstWindowOfVaultOutputsIsSelected() throws Exception {
        seed();
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        for (int i = 0; i < NodeL1View.PAGE * NodeL1View.MAX_PAGES; i++) {
            put(utxo("7e".repeat(32), i, enterprise(vaultHash), 2_000_000, List.of(), null, null));
        }
        custody(50_000_000, 50_000_000); // now behind the 5,000 others
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 settled = reserve(3, 101, 900, NOW - HOUR, owner, member);
        ClaimLeafV1 relayed = reserve(4, 102, 900, NOW - 2 * DAY, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, true);
        product(member, false, false);
        pump(owner, member);

        assertThat(executor.execute(attempt(1, new byte[0]),
                effect(new SettlementBatchV1(VAULT, 3, List.of(settled.claimId())), 0)))
                .as(executor.lastOutcome()).isInstanceOf(EffectExecution.Submitted.class);
        String outcome = executor.relayer().orElseThrow().runOnce();
        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 4");
        assertNoDoubleSpend();
        synchronized (submitted) {
            for (byte[] cbor : submitted) {
                assertPasses(cbor);
                assertThat(inputs(cbor)).anyMatch(input -> input.startsWith("61".repeat(32)));
            }
        }
        assertThat(paidBy(submitted.getLast())).containsExactly(relayed.claimId());
    }

    /**
     * Codex P2 (r22): fee funding that does not cover a batch is split on, like short custody. With one 2 ADA fee
     * output, the older claim that needs a min-UTxO supplement does not fit with the other one, nor alone; the payable
     * one is relayed.
     */
    @Test
    void feeFundingShortOfTheBatchRelaysThePayableClaim() throws Exception {
        seed();
        l1.remove("6a".repeat(32) + "#0");
        put(utxo("6a".repeat(32), 0, keyAddress(RELAYER_FEE_SEED), 2_000_000, List.of(), null, null));
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 111, 900, NOW - 3 * DAY, 0, relayerNode); // its payout needs a supplement
        ClaimLeafV1 payable = reserve(3, 112, 900, NOW - 2 * DAY, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true))
                .relayer().orElseThrow();

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertPasses(submitted.getFirst());
        assertThat(paidBy(submitted.getFirst())).containsExactly(payable.claimId());
    }

    /**
     * Fable P3-2 (r22), reviewer3 M4S3a-F2: a relaying non-owner proves an Accept only of deposits that could have been
     * CREDITED at least accept.relayer-delay-ms ago (three Accept intervals by default). A deposit is credited only a
     * stability window (600,000 ms by default) after its L1 inclusion, so the delay counts from then, and the relayer
     * still waits behind a healthy owner that accepts as soon as the credit is committed.
     */
    @Test
    void aRelayerProvesOnlyDepositsTheOwnerHasLeft() throws Exception {
        seed();
        Node relayerNode = new Node(MEMBER_SEED);
        long included = NOW - 600_000; // on L1 one stability window ago, so credited about now
        deposit(0, 900, included / 1_000, DepositAdmission.Reason.NONE, relayerNode);
        anchor();
        DepositAcceptor acceptor = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true))
                .acceptor().orElseThrow();

        // Counted from inclusion, the default 3-minute delay would have passed 7 minutes ago.
        assertThat(acceptor.runOnce()).isEqualTo("nothing to accept");
        now = NOW + 3 * 60_000 - 1_000;
        assertThat(acceptor.runOnce()).isEqualTo("nothing to accept");
        now = NOW + 3 * 60_000;
        String outcome = acceptor.runOnce();
        assertThat(outcome).as(outcome).startsWith("accepted (proved) 1 deposits");
    }

    /**
     * reviewer3 M4S3a-F1: a store with no applied point yet reports slot -1, and a disabled store answers nothing; the
     * view then knows no tip, so an empty point read is UNKNOWN, not ABSENT, and a TTL file holding the largest slot
     * cannot end the startup grace through an overflowing comparison.
     */
    @Test
    void aViewWithoutAnAppliedPointOrWithADisabledStoreKnowsNoTip() throws Exception {
        NodeL1View l1 = new NodeL1View(this::view);
        ResolvedOutput.Outpoint absent = new ResolvedOutput.Outpoint(Hash32.of(filled(32, 0x3a)), 0);
        assertThat(l1.known(absent)).isEqualTo(NodeL1View.Read.ABSENT);

        frozenTipSlot = -1L;
        assertThat(l1.appliedTipSlot()).isEmpty();
        assertThat(l1.known(absent)).isEqualTo(NodeL1View.Read.UNKNOWN);
        Path file = temp.resolve("overflow.ttl");
        Files.writeString(file, Long.toString(Long.MAX_VALUE));
        OwnerAssembly assembly = new OwnerAssembly(NOW, new AssetSettlementSettings.SlotClock(0, 0, 1_000),
                Optional.of(file));
        assertThat(assembly.warmingUp(NOW + DAY, l1)).isTrue();

        frozenTipSlot = null;
        storeDisabled = true;
        assertThat(l1.appliedTipSlot()).isEmpty();
        assertThat(l1.known(absent)).isEqualTo(NodeL1View.Read.UNKNOWN);
        storeDisabled = false;
        assertThat(l1.known(absent)).isEqualTo(NodeL1View.Read.ABSENT);
        // A readable tip and the largest stored slot: invalid, so the fallback grace applies instead.
        now = NOW + DAY;
        assertThat(new OwnerAssembly(NOW, new AssetSettlementSettings.SlotClock(0, 0, 1_000), Optional.of(file))
                .warmingUp(NOW + DAY, l1)).isFalse();
    }

    /** reviewer3 note: an impossibly high stored TTL is overwritten by the first valid submission. */
    @Test
    void anImpossiblyHighStoredTtlIsOverwrittenByTheFirstSubmission() throws Exception {
        long ttl = NOW / 1_000 + 600;
        for (long stored : new long[] {ttl + 5_000, Long.MAX_VALUE, -7}) {
            Path file = temp.resolve("high-" + (stored & 0xffff) + ".ttl");
            Files.writeString(file, Long.toString(stored));
            new OwnerAssembly(NOW, new AssetSettlementSettings.SlotClock(0, 0, 1_000), Optional.of(file))
                    .beforeSubmit(ttl);
            assertThat(Files.readString(file).trim()).as("stored %d", stored).isEqualTo(Long.toString(ttl));
        }
        // A plausible higher stored TTL (another writer's, within one window) is kept.
        Path file = temp.resolve("plausible.ttl");
        Files.writeString(file, Long.toString(ttl + 400));
        new OwnerAssembly(NOW, new AssetSettlementSettings.SlotClock(0, 0, 1_000), Optional.of(file))
                .beforeSubmit(ttl);
        assertThat(Files.readString(file).trim()).isEqualTo(Long.toString(ttl + 400));
    }

    /** reviewer3 note: the Accept builder halves the batch on short funding as on a per-transaction limit. */
    @Test
    void theAcceptBatchIsHalvedOnShortFundingAndOnALimit() {
        List<ResolvedOutput> deposits = Collections.nCopies(8, null);
        List<Integer> tried = new ArrayList<>();
        DepositAcceptor.Attempt funded = DepositAcceptor.build(deposits, 8, batch -> {
            tried.add(batch.size());
            if (batch.size() > 2) throw new PayoutTxBuilder.FundingShort("funding does not cover the fee");
            throw new PayoutTxBuilder.BuildException("stopped at " + batch.size());
        });
        // A batch that fails for its own reason is retried one deposit at a time (Codex R2).
        assertThat(tried).containsExactly(8, 4, 2, 1, 1, 1, 1, 1, 1, 1, 1);
        assertThat(funded.failure()).isEqualTo("stopped at 1");

        tried.clear();
        DepositAcceptor.Attempt limited = DepositAcceptor.build(deposits, 8, batch -> {
            tried.add(batch.size());
            throw new PayoutTxBuilder.LimitExceeded("too large");
        });
        assertThat(tried).containsExactly(8, 4, 2, 1, 1, 1, 1, 1, 1, 1, 1);
        assertThat(limited.failure()).isEqualTo("too large");

        // Short funding is no deposit's fault: the singleton walk stops at once.
        tried.clear();
        DepositAcceptor.Attempt unfunded = DepositAcceptor.build(deposits, 8, batch -> {
            tried.add(batch.size());
            throw new PayoutTxBuilder.FundingShort("no funds");
        });
        assertThat(tried).containsExactly(8, 4, 2, 1);
        assertThat(unfunded.failure()).isEqualTo("no funds");
    }

    /**
     * Codex R2: one deposit that can never be accepted (below the continuation minimum after a min-UTxO rise) no longer
     * starves the rest: after the first singleton fails for its own reason, the next candidate of the window is built,
     * and still only one Accept results.
     */
    @Test
    void anUnbuildableDepositDoesNotStarveTheNextOne() {
        List<ResolvedOutput> deposits = Collections.nCopies(3, null);
        AcceptTxBuilder.Built ok = new AcceptTxBuilder.Built(new Transaction(), new byte[0], Hash32.of(new byte[32]),
                List.of(), List.of(), List.of(), BigInteger.ZERO, List.of());
        List<Integer> tried = new ArrayList<>();
        DepositAcceptor.Attempt attempt = DepositAcceptor.build(deposits, 3, batch -> {
            tried.add(batch.size());
            if (tried.size() <= 3) {
                throw new PayoutTxBuilder.BuildException("the continuation is below its minimum");
            }
            return ok;
        });
        assertThat(tried).containsExactly(3, 1, 1, 1);
        assertThat(attempt.built()).isSameAs(ok);
    }

    /** Fable P3-3 (r22): a StackOverflowError of one pass is logged like any failure; the timer keeps running. */
    @Test
    void aPassThatOverflowsItsStackDoesNotStopTheTimer() throws Exception {
        java.util.concurrent.CountDownLatch passes = new java.util.concurrent.CountDownLatch(3);
        try (SettlementTasks tasks = new SettlementTasks(CHAIN)) {
            tasks.every(5, "overflowing pass", () -> {
                passes.countDown();
                throw new StackOverflowError("a pass that overflows its stack");
            });
            assertThat(passes.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
    }

    // ------------------------------------------------------------------ r22 confirmation pass

    /**
     * Codex #2: a landed Accept keeps its input hold until L1 is past its TTL, so when its own inclusion rolls back
     * and its fee input is unspent again, nothing else spends that input while the Accept can still land.
     */
    @Test
    void aRolledBackInclusionCannotReleaseItsInputs() throws Exception {
        seed(); // one plain fee-wallet output
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 121, 900, NOW - HOUR, owner, member);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        AssetSettlementExecutor executor = (AssetSettlementExecutor) product(owner, true, false);
        product(member, false, false);
        pump(owner, member);
        DepositAcceptor acceptor = executor.acceptor().orElseThrow();
        assertThat(acceptor.runOnce()).startsWith("accepted (co-signed) 1 deposits");
        byte[] accept = submitted.getFirst();
        land(accept);
        assertThat(acceptor.runOnce()).isEqualTo("nothing to accept"); // a pass while it is landed
        unland(accept); // a rollback: the Accept is pending again, its fee input unspent
        PendingEffect settle = effect(new SettlementBatchV1(VAULT, 3, List.of(claim.claimId())), 0);
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).isInstanceOf(EffectExecution.Retry.class);
        assertThat(executor.lastOutcome()).isEqualTo("no fee wallet funds");

        now = NOW + TTL_MS + 1_000;
        assertThat(executor.execute(attempt(1, new byte[0]), settle)).as(executor.lastOutcome())
                .isInstanceOf(EffectExecution.Submitted.class);
    }

    /** Codex #3: a read that cannot answer never retires a pending insert, even past the payout's TTL. */
    @Test
    void anUnanswerableReadKeepsALandedPayoutsInserts() throws Exception {
        useExitCap(1);
        seed();
        custody(50_000_000);
        Node relayerNode = new Node(MEMBER_SEED);
        reserve(3, 131, 900, NOW - 3 * DAY, relayerNode);
        ClaimLeafV1 next = reserve(3, 132, 900, NOW - 2 * DAY, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true,
                Map.of("max-exit-batch", "1"))).relayer().orElseThrow();
        assertThat(relayer.runOnce()).startsWith("relayed 1 on shard 3");
        land(submitted.getLast());

        pointReadsFail = true;
        now = NOW + TTL_MS + 1_000; // past the first Exit's TTL; its claim is not yet PAID in committed state
        String outcome = relayer.runOnce();
        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertPasses(submitted.getLast());
        assertThat(paidBy(submitted.getLast())).containsExactly(next.claimId());
    }

    /**
     * Codex #1: custody is collected from every page, not up to the first prefix that sums to enough. Behind 5,000
     * outputs of 2 ADA, one 30 ADA output pays an 18 ADA claim and the 2 ADA floor within max-vault-inputs.
     */
    @Test
    void custodySelectionSeesPastASufficientPrefix() throws Exception {
        seed();
        custody();
        for (int i = 0; i < NodeL1View.PAGE * NodeL1View.MAX_PAGES; i++) {
            put(utxo("61".repeat(32), i, enterprise(vaultHash), 2_000_000, asset("f0".repeat(28), "5553444d", 1_000),
                    HexFormat.of().parseHex("d87a8180"), null));
        }
        put(utxo("6e".repeat(32), 0, enterprise(vaultHash), 30_000_000, asset("f0".repeat(28), "5553444d", 100_000),
                HexFormat.of().parseHex("d87a8180"), null));
        Node relayerNode = new Node(MEMBER_SEED);
        ClaimLeafV1 claim = reserve(3, 141, 900, NOW - 2 * DAY, 18_000_000, relayerNode);
        anchor();
        ExitRelayTask relayer = ((AssetSettlementExecutorFactory.CosignOnly) product(relayerNode, false, true))
                .relayer().orElseThrow();

        String outcome = relayer.runOnce();

        assertThat(outcome).as(outcome).startsWith("relayed 1 on shard 3");
        assertPasses(submitted.getFirst());
        assertThat(inputs(submitted.getFirst())).contains("6e".repeat(32) + "#0");
        assertThat(paidBy(submitted.getFirst())).containsExactly(claim.claimId());
    }

    /** Codex #7: without a TTL file, the grace also waits for the applied tip to pass the start slot plus 10 min. */
    @Test
    void theFallbackGraceWaitsForABehindView() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        product(member, false, false);
        pump(owner, member);
        startedAgoMs = 0;
        DepositAcceptor acceptor = ((AssetSettlementExecutor) product(owner, true, false)).acceptor().orElseThrow();

        now = NOW + GRACE_MS + 60_000;
        frozenTipSlot = NOW / 1_000 + 600; // the view is behind: not yet past the start slot plus the window
        assertThat(acceptor.runOnce()).isEqualTo(OwnerAssembly.WARMING_UP);
        frozenTipSlot = NOW / 1_000 + 601;
        assertThat(acceptor.runOnce()).startsWith("accepted (co-signed) 1 deposits");
    }

    /**
     * Codex (TTL file): the file is per chain and fee wallet, and a write keeps the larger of the file's slot and the
     * new one, so two chains on one node never lower each other's slot.
     */
    @Test
    void twoChainsNeverLowerEachOthersTtl() throws Exception {
        seed();
        for (int i = 1; i < 12; i++) {
            put(utxo("60".repeat(32), i, keyAddress(FEE_SEED), 80_000_000, List.of(), null, null));
        }
        Path base = temp.resolve("data").resolve("asset-settlement.pending-ttl");
        Map<String, String> withFile = Map.of("pending-ttl-file", base.toString(), "accept.max-batch", "1",
                "accept.max-proved-batch", "1");
        Node member = new Node(MEMBER_SEED);
        Node first = new Node(OWNER_SEED);
        Node second = new Node(OWNER_SEED);
        second.chain = "payments-2";
        for (int i = 0; i < 3; i++) deposit(i, 900, DepositAdmission.Reason.NONE, first, second, member);
        anchor();
        product(member, false, false);
        pump(first, member);
        DepositAcceptor a = ((AssetSettlementExecutor) product(first, true, false, withFile)).acceptor().orElseThrow();
        DepositAcceptor b = ((AssetSettlementExecutor) product(second, true, false, withFile)).acceptor()
                .orElseThrow();
        Path fileA = ttlFileOf(base, CHAIN, FEE_SEED);
        Path fileB = ttlFileOf(base, "payments-2", FEE_SEED);

        now = NOW + 5 * 60_000;
        assertThat(a.runOnce()).startsWith("accepted");
        now = NOW;
        assertThat(b.runOnce()).startsWith("accepted"); // a lower TTL, on the other chain
        assertThat(Files.readString(fileA).trim()).isEqualTo(Long.toString(NOW / 1_000 + 300 + 600));
        assertThat(Files.readString(fileB).trim()).isEqualTo(Long.toString(NOW / 1_000 + 600));

        // Another writer raised chain 2's file meanwhile: a lower TTL does not lower it.
        Files.writeString(fileB, Long.toString(NOW / 1_000 + 1_000));
        assertThat(b.runOnce()).startsWith("accepted");
        assertThat(Files.readString(fileB).trim()).isEqualTo(Long.toString(NOW / 1_000 + 1_000));
    }

    /** Codex (TTL file): a negative stored slot, or one beyond any TTL, is invalid and the fallback grace applies. */
    @Test
    void anInvalidStoredTtlUsesTheFallbackGrace() throws Exception {
        seed();
        Node owner = new Node(OWNER_SEED);
        Node member = new Node(MEMBER_SEED);
        deposit(0, 900, DepositAdmission.Reason.NONE, owner, member);
        anchor();
        product(member, false, false);
        pump(owner, member);
        Path base = temp.resolve("bad").resolve("ttl");
        Files.createDirectories(base.getParent());
        startedAgoMs = 0;
        for (long stored : new long[] {-1, Long.MAX_VALUE}) {
            now = NOW;
            Files.writeString(ttlFileOf(base, CHAIN, FEE_SEED), Long.toString(stored));
            DepositAcceptor acceptor = ((AssetSettlementExecutor) product(owner, true, false,
                    Map.of("pending-ttl-file", base.toString()))).acceptor().orElseThrow();
            now = NOW + 5 * 60_000;
            assertThat(acceptor.runOnce()).as("stored " + stored).isEqualTo(OwnerAssembly.WARMING_UP);
            now = NOW + GRACE_MS + 1_000;
            assertThat(acceptor.runOnce()).as("stored " + stored).startsWith("accepted (co-signed) 1 deposits");
            submitted.clear();
            Files.deleteIfExists(ttlFileOf(base, CHAIN, FEE_SEED));
        }
    }

    static boolean paysVault(com.bloxbean.cardano.client.transaction.spec.TransactionOutput out) {
        byte[] raw = new com.bloxbean.cardano.client.address.Address(out.getAddress()).getBytes();
        return raw.length == 29 && Arrays.equals(Arrays.copyOfRange(raw, 1, 29), VAULT_HASH);
    }
}
