package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.TxOutRef;
import org.julclang.ledger.Value;
import org.julclang.vm.EvalResult;
import org.junit.jupiter.api.DynamicTest;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SweepCommitment;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared world of the ADR-065 open-vault tests: both backends of the open vault ({@code OpenVaultValidator} /
 * {@code open_vault.ak}) and of its D14 exit delegate ({@code OpenVaultExitDelegate} / {@code open_vault_exit.ak}),
 * lane datums and redeemers, one scenario builder per redeemer, and the verdict of a transaction: every open-vault
 * spend that carries a redeemer and the exit delegate's withdrawal, each run on both backends.
 *
 * <p>Every case asserts the same per-script verdict from both backends (I53), so the conformance suites are also the
 * differential corpus ({@code OpenVaultBackendDifferentialTest}).
 */
abstract class OpenVaultTestBase extends GatewayTestBase {
    static final AssetId LANE_A = TOKEN;
    static final AssetId LANE_B = AssetId.of(filled(0x7b, 28), "EURM".getBytes(StandardCharsets.US_ASCII));
    static final AssetId STRAY = AssetId.of(filled(0x7c, 28), "JUNK".getBytes(StandardCharsets.US_ASCII));
    static final byte[] DELEGATE_HASH = filled(0x5e, 28);
    static final byte[] REFUND_KEY = filled(0xc1, 28);
    static final byte[] REFUND_ADDRESS = GatewayFixtures.enterpriseKeyAddress(REFUND_KEY);
    static final Hash32 LANE_A_ID = laneId(LANE_A);
    static final Hash32 LANE_B_ID = laneId(LANE_B);
    static final Hash32 OPEN_ID = openVaultId();
    static final int RELEASED = 17;

    static final Path OPEN_AIKEN = Path.of("src/main/resources/META-INF/plutus/OpenVaultValidatorAiken.plutus.json");
    static final Path EXIT_AIKEN = Path.of("src/main/resources/META-INF/plutus/OpenVaultExitDelegateAiken.plutus.json");

    enum Backend { JULC, AIKEN }

    private static final Map<String, Program> APPLIED = new HashMap<>();

    // ------------------------------------------------------------------
    // Identifiers (D2), computed with the contracts' GatewayIds, never with the code under test

    static Hash32 laneId(AssetId asset) {
        return GatewayIds.vaultId(DOMAIN, asset, 1);
    }

    static Hash32 openVaultId() {
        byte[] tag = "yano-asset-gateway-open-vault-v1\0".getBytes(StandardCharsets.US_ASCII);
        return Hash32.of(GatewayFixtures.blake2b256(GatewayFixtures.concat(tag,
                GatewayFixtures.concat(new byte[] {(byte) 0x81, 0x58, 0x20}, DOMAIN.bytes()))));
    }

    // ------------------------------------------------------------------
    // Programs

    /** The open vault's parameters (D3): {@code AssetVaultValidator}'s without the asset and the ordinal. */
    static PlutusData[] openParams(int maxSettle, int maxExit) {
        return new PlutusData[] {
                PlutusData.bytes(DOMAIN.bytes()), PlutusData.integer(0),
                PlutusData.bytes(ANCHOR_POLICY), PlutusData.bytes(ANCHOR_NAME), PlutusData.bytes(ANCHOR_HASH),
                PlutusData.bytes(GENESIS), PlutusData.bytes(APPLICATION), PlutusData.bytes(PROFILE),
                PlutusData.bytes(FINGERPRINT), PlutusData.bytes(SHARD_POLICY), PlutusData.bytes(EXIT_POLICY),
                PlutusData.bytes(EXIT_HASH), PlutusData.bytes(CLAIM_PREFIX), PlutusData.bytes(DEPOSIT_PREFIX),
                PlutusData.bytes(EXIT_PREFIX), PlutusData.bytes(STATUS_KEY), PlutusData.integer(maxSettle),
                PlutusData.integer(maxExit), PlutusData.integer(FLOOR), PlutusData.integer(DELAY_FLOOR),
                PlutusData.integer(DELAY_CEILING), PlutusData.integer(MAX_PAUSE)};
    }

    /** The parameters with the exit delegate's hash appended last (D14). */
    static PlutusData[] withDelegate(PlutusData[] params) {
        PlutusData[] result = Arrays.copyOf(params, params.length + 1);
        result[params.length] = PlutusData.bytes(DELEGATE_HASH);
        return result;
    }

    /** The parameters with {@code delegateHash} appended last. */
    static PlutusData[] withDelegateHash(PlutusData[] params, byte[] delegateHash) {
        PlutusData[] result = Arrays.copyOf(params, params.length + 1);
        result[params.length] = PlutusData.bytes(delegateHash);
        return result;
    }

    static Program openVault(Backend backend) {
        return openVault(backend, 16, 16);
    }

    static Program openVault(Backend backend, int maxSettle, int maxExit) {
        PlutusData[] params = withDelegate(openParams(maxSettle, maxExit));
        return backend == Backend.JULC ? program(OpenVaultValidator.class, params)
                : aikenApplied("open:" + maxSettle + ":" + maxExit, OPEN_AIKEN, params);
    }

    static Program exitDelegate(Backend backend) {
        PlutusData[] params = openParams(16, 16);
        return backend == Backend.JULC ? program(OpenVaultExitDelegate.class, params)
                : aikenApplied("exit", EXIT_AIKEN, params);
    }

    private static synchronized Program aikenApplied(String key, Path artifact, PlutusData[] params) {
        Program template = aikenTemplate(artifact);
        return APPLIED.computeIfAbsent(key, ignored -> template.applyParams(params));
    }

    // ------------------------------------------------------------------
    // Datums and redeemers (D3, D4)

    static PlutusData laneData(AssetId asset) {
        return PlutusData.constr(0, PlutusData.bytes(asset.policyId()), PlutusData.bytes(asset.assetName()));
    }

    static PlutusData laneContinuation(Hash32 lane, List<byte[]> ids) {
        return laneContinuation(lane.bytes(), ids);
    }

    static PlutusData laneContinuation(byte[] lane, List<byte[]> ids) {
        List<PlutusData> items = new ArrayList<>();
        for (byte[] id : ids) {
            items.add(PlutusData.bytes(id));
        }
        return PlutusData.constr(4, PlutusData.bytes(lane), PlutusData.list(items.toArray(new PlutusData[0])));
    }

    static PlutusData laneTopUp(Hash32 lane) {
        return PlutusData.constr(5, PlutusData.bytes(lane.bytes()));
    }

    /** {@code DelegatedActionV1(openVaultScriptHash, action)}. */
    static PlutusData delegatedAction(PlutusData action) {
        return PlutusData.constr(0, PlutusData.bytes(VAULT_HASH), action);
    }

    static PlutusData settleRedeemer(List<ClaimFx> claims, int shard, PlutusData lane) {
        List<PlutusData> items = new ArrayList<>();
        for (ClaimFx claim : claims) {
            items.add(claim.data());
        }
        return PlutusData.constr(0, PlutusData.list(items.toArray(new PlutusData[0])), PlutusData.integer(shard),
                lane);
    }

    static PlutusData exitRedeemer(List<ClaimFx> claims, List<PlutusData> proofs, PlutusData statusProof, int shard,
                                   PlutusData lane) {
        List<PlutusData> items = new ArrayList<>();
        for (int i = 0; i < claims.size(); i++) {
            items.add(PlutusData.constr(0, claims.get(i).data(), proofs.get(i)));
        }
        return PlutusData.constr(1, PlutusData.list(items.toArray(new PlutusData[0])), statusProof,
                PlutusData.integer(shard), lane);
    }

    static PlutusData acceptCosigned(PlutusData lane) {
        return PlutusData.constr(3, lane);
    }

    static PlutusData acceptProved(List<PlutusData> proofs, PlutusData lane) {
        return PlutusData.constr(4, PlutusData.list(proofs.toArray(new PlutusData[0])), lane);
    }

    static PlutusData consolidate(PlutusData lane) {
        return PlutusData.constr(8, lane);
    }

    // ------------------------------------------------------------------
    // Values

    /** Lovelace plus, in canonical (policy) order, each {@code asset} with its quantity. */
    static Value value(long lovelace, Object... assetQuantities) {
        Value value = lovelace(lovelace);
        for (int i = 0; i < assetQuantities.length; i += 2) {
            AssetId asset = (AssetId) assetQuantities[i];
            long quantity = ((Number) assetQuantities[i + 1]).longValue();
            if (quantity != 0) {
                value = value.merge(token(asset.policyId(), asset.assetName(), quantity));
            }
        }
        return value;
    }

    // ------------------------------------------------------------------
    // Deposit records

    static TxOutRef depositRef(int i) {
        return ref(0x70 + i, i);
    }

    static byte[] depositKey(Hash32 vault, TxOutRef outpoint) {
        return GatewayFixtures.concat(DEPOSIT_PREFIX, GatewayIds.depositId(vault, Hash32.of(outpoint.txId().hash()),
                outpoint.index().longValue()).bytes());
    }

    static byte[] creditedRecord(Hash32 vault, TxOutRef outpoint) {
        return GatewayFixtures.creditedRecord(vault, Hash32.of(outpoint.txId().hash()), outpoint.index().longValue(),
                500).encode();
    }

    /** An {@code UNCREDITED} record with {@code reason}, which may be a code the contracts do not know yet (17). */
    static byte[] uncreditedRecord(Hash32 vault, TxOutRef outpoint, int reason) {
        byte[] encoded = GatewayFixtures.uncreditedRecord(vault, Hash32.of(outpoint.txId().hash()),
                outpoint.index().longValue(), DepositAdmission.Reason.MIXED_ASSETS).encode();
        // [1, deposit_id, vault_id, tx_id, output_index, slot, height, shape, status, reason, ...]: skip the six
        // unsigned integers after the three 32-byte ids; the reason is a one-byte unsigned integer below 24.
        int at = 104;
        for (int field = 0; field < 5; field++) {
            int first = encoded[at] & 0xff;
            at += first < 24 ? 1 : first == 24 ? 2 : first == 25 ? 3 : first == 26 ? 5 : 9;
        }
        assertThat(encoded[at]).isEqualTo((byte) DepositAdmission.Reason.MIXED_ASSETS.code());
        encoded[at] = (byte) reason;
        return encoded;
    }

    static PlutusData depositInputDatum() {
        return depositDatum(REFUND_ADDRESS, REFUND_KEY);
    }

    // ------------------------------------------------------------------
    // The verdict of a transaction on both backends

    /** One script run of a transaction: an open-vault spend or the exit delegate's withdrawal. */
    record Run(String name, boolean delegate, PlutusData context) {
    }

    static List<Run> runs(Tx tx) {
        List<Run> runs = new ArrayList<>();
        for (Spent spent : tx.inputs) {
            if (spent.redeemer() != null && spent.input().resolved().address().equals(vaultAddress())) {
                runs.add(new Run("spend:" + HexFormatShort.of(spent.input().outRef()), false,
                        tx.spending(spent.input().outRef())));
            }
        }
        for (ScriptWithdrawal w : tx.scriptWithdrawals) {
            if (Arrays.equals(w.hash(), DELEGATE_HASH) && w.redeemer() != null) {
                runs.add(new Run("withdraw:e", true, tx.rewarding(w.hash())));
            }
        }
        return runs;
    }

    EvalResult eval(Backend backend, Run run) {
        return evaluate(run.delegate() ? exitDelegate(backend) : openVault(backend), run.context());
    }

    /** Each run's verdict, by name, on {@code backend}. */
    Map<String, Boolean> verdicts(Backend backend, List<Run> runs) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Run run : runs) {
            EvalResult r = eval(backend, run);
            result.put(run.name(), r.isSuccess());
        }
        return result;
    }

    /** Every script of {@code tx} accepts on both backends, within the transaction limits. */
    void valid(Tx tx) {
        List<Run> runs = runs(tx);
        assertThat(runs).as("the transaction runs an open-vault script").isNotEmpty();
        for (Backend backend : Backend.values()) {
            for (Run run : runs) {
                EvalResult result = eval(backend, run);
                assertThat(result.isSuccess()).as("%s %s accepts: %s", backend, run.name(), result).isTrue();
                assertBudgetUnder(result, MAX_TX_CPU, MAX_TX_MEM);
            }
        }
    }

    /** Some script of {@code tx} rejects it, and both backends give every script the same verdict (I53). */
    void invalid(Tx tx) {
        List<Run> runs = runs(tx);
        assertThat(runs).as("the transaction runs an open-vault script").isNotEmpty();
        Map<String, Boolean> julc = verdicts(Backend.JULC, runs);
        Map<String, Boolean> aiken = verdicts(Backend.AIKEN, runs);
        assertThat(aiken).as("per-script verdicts of both backends").isEqualTo(julc);
        assertThat(julc.values()).as("some script rejects the transaction: %s", julc).contains(false);
    }

    /**
     * A named transaction of the corpus and its expected verdict; {@code rejectedBy}, when set, names the script run
     * that must itself reject it (for example {@code withdraw:e}).
     */
    record Case(String name, Supplier<Tx> tx, boolean valid, String rejectedBy) {
    }

    static Case ok(String name, Supplier<Tx> tx) {
        return new Case(name, tx, true, null);
    }

    static Case bad(String name, Supplier<Tx> tx) {
        return new Case(name, tx, false, null);
    }

    static Case badAt(String name, String run, Supplier<Tx> tx) {
        return new Case(name, tx, false, run);
    }

    /** {@code base}'s transaction, changed after it is built. */
    static Supplier<Tx> post(Supplier<Tx> base, Consumer<Tx> change) {
        return () -> {
            Tx tx = base.get();
            change.accept(tx);
            return tx;
        };
    }

    /** {@code invalid}, and the run named {@code run} rejects on both backends. */
    void invalidAt(Tx tx, String run) {
        invalid(tx);
        List<Run> runs = runs(tx);
        assertThat(runs).extracting(Run::name).contains(run);
        for (Backend backend : Backend.values()) {
            assertThat(verdicts(backend, runs).get(run)).as("%s %s rejects", backend, run).isFalse();
        }
    }

    Stream<DynamicTest> dynamic(List<Case> cases) {
        return cases.stream().map(c -> DynamicTest.dynamicTest(c.name() + (c.valid() ? " [valid]" : " [rejected]"),
                () -> {
                    if (c.valid()) {
                        valid(c.tx().get());
                    } else if (c.rejectedBy() != null) {
                        invalidAt(c.tx().get(), c.rejectedBy());
                    } else {
                        invalid(c.tx().get());
                    }
                }));
    }

    /** {@code base}, changed by {@code change}. */
    static <T> Supplier<Tx> with(Supplier<T> base, Consumer<T> change, java.util.function.Function<T, Tx> build) {
        return () -> {
            T builder = base.get();
            change.accept(builder);
            return build.apply(builder);
        };
    }

    // ------------------------------------------------------------------
    // Scenario: Settle and Exit (V19, V23)

    static final class OpenPayout {
        /** The lane the redeemer names (and the asset the claims pay). */
        AssetId lane = LANE_A;
        PlutusData redeemerLane;
        /** The asset the payouts carry (default the lane's). */
        AssetId payoutAsset;
        /** The lane the custody input's datum names, and the asset it holds. */
        Hash32 custodyLane;
        AssetId heldAsset;
        List<ClaimFx> claims = new ArrayList<>();
        boolean exit;
        boolean exitMode;
        int shard;
        int shardSeed = 4;
        int topUps;
        int signers = THRESHOLD;
        long extraLovelace = 10_000_000L;
        long extraQuantity = 1_000L;
        PlutusData continuationDatum;
        Value continuationExtra;
        Value payoutExtra;
        Value inputExtra;
        PlutusData inputDatum;
        PlutusData topUpDatum;
        /** Leaves of claims under a vault id other than {@code laneId(lane)} (an Exit claim of another lane). */
        Hash32 leafLane;
        AssetId leafAsset;
        int stateFill = 64;
        StateTrie state;
        List<TxInInfo> extraInputs = new ArrayList<>();
        int maxBatch = 16;

        OpenPayout claims(int count) {
            for (int i = 0; i < count; i++) {
                claims.add(userClaim(shard, 1 + i, lane));
            }
            return this;
        }

        Tx tx() {
            Hash32 lid = laneId(lane);
            Hash32 inLane = custodyLane == null ? lid : custodyLane;
            AssetId held = heldAsset == null ? lane : heldAsset;
            long quantity = 0;
            long lovelace = 0;
            List<byte[]> ids = new ArrayList<>();
            for (ClaimFx claim : claims) {
                quantity += claim.quantity();
                lovelace += claim.vaultLovelace();
                ids.add(claim.id());
            }
            long inLovelace = FLOOR + lovelace + extraLovelace;
            long inQuantity = quantity + extraQuantity;
            PlutusData lane = redeemerLane == null ? laneData(this.lane) : redeemerLane;
            PlutusData redeemer;
            StateTrie trie = null;
            if (exit) {
                trie = state != null ? state : new StateTrie().fill("ap/account/", stateFill)
                        .put(STATUS_KEY, statusLeaf(DomainStatusV1.Status.ACTIVE, NOW - 30 * DAY, EXIT_DELAY));
                if (state == null) {
                    for (ClaimFx claim : claims) {
                        trie.put(claim.key(), claim.leaf(leafLane == null ? lid : leafLane,
                                leafAsset == null ? this.lane : leafAsset));
                    }
                }
                redeemer = exitRedeemer(claims, claimProofs(trie, claims), trie.proof(STATUS_KEY), shard, lane);
            } else {
                redeemer = settleRedeemer(claims, shard, lane);
            }
            Tx tx = new Tx();
            Value main = value(inLovelace - topUps * FLOOR, held, inQuantity);
            if (inputExtra != null) {
                main = main.merge(inputExtra);
            }
            tx.spend(vaultInput(VAULT_REF, main, inputDatum != null ? inputDatum
                    : laneContinuation(inLane, List.of(shardId(3, 1)))), redeemer);
            for (int i = 0; i < topUps; i++) {
                tx.spend(vaultInput(ref(0x61, 1 + i), lovelace(FLOOR), topUpDatum != null ? topUpDatum
                        : laneTopUp(inLane)), follow());
            }
            for (TxInInfo extra : extraInputs) {
                tx.spend(extra, follow());
            }
            Inserts inserts = new ShardTrie(shard).seed(shardSeed).plan(ids);
            tx.spend(shardInput(shard, inserts), inserts.redeemer());
            tx.spend(keyInput(FEE_REF, 50_000_000L), null);
            boolean first = true;
            for (ClaimFx claim : claims) {
                Value paid = value(claim.vaultLovelace(), payoutAsset == null ? this.lane : payoutAsset,
                        claim.quantity());
                if (first && payoutExtra != null) {
                    paid = paid.merge(payoutExtra);
                }
                first = false;
                tx.output(payTo(claim.recipient(), paid));
            }
            Value continuation = value(inLovelace - lovelace, held, inQuantity - quantity);
            for (TxInInfo extra : extraInputs) {
                continuation = continuation.merge(extra.resolved().value());
            }
            if (continuationExtra != null) {
                continuation = continuation.merge(continuationExtra);
            }
            tx.output(out(vaultAddress(), continuation, continuationDatum != null ? continuationDatum
                    : laneContinuation(lid, ids)));
            tx.output(shardOutput(shard, inserts));
            tx.output(payTo(GatewayFixtures.enterpriseKeyAddress(filled(0xee, 28)), lovelace(40_000_000L)));
            byte[] root = trie != null ? trie.root() : filled(0x55, 32);
            if (exitMode) {
                tx.reference(exitModeInput(exitMode(root)));
            } else {
                tx.reference(anchorInput(anchorDatum(2, root, 120, MEMBERS, THRESHOLD, NOW - HOUR)));
                tx.reference(exitModeInput(normalMode()));
            }
            tx.signedByMembers(exit ? 0 : signers);
            return tx;
        }
    }

    static OpenPayout settle() {
        return new OpenPayout().claims(2);
    }

    static OpenPayout exit() {
        OpenPayout payout = new OpenPayout().claims(2);
        payout.exit = true;
        return payout;
    }

    static OpenPayout exitInExitMode() {
        OpenPayout payout = exit();
        payout.exitMode = true;
        return payout;
    }

    static TxInInfo shardInput(int shard, Inserts inserts) {
        return new TxInInfo(shardRef(shard), new TxOut(GatewayFixtures.scriptAddress(SHARD_HASH),
                lovelace(2_000_000).merge(token(SHARD_POLICY, new byte[] {(byte) shard}, 1)),
                new OutputDatum.OutputDatumInline(shardDatum(shard, inserts.before())), Optional.empty()));
    }

    static TxOut shardOutput(int shard, Inserts inserts) {
        return out(GatewayFixtures.scriptAddress(SHARD_HASH),
                lovelace(2_000_000).merge(token(SHARD_POLICY, new byte[] {(byte) shard}, 1)),
                shardDatum(shard, inserts.after()));
    }

    // ------------------------------------------------------------------
    // Scenario: Accept (V19, V25)

    static final class OpenAccept {
        AssetId lane = LANE_A;
        PlutusData redeemerLane;
        boolean proved;
        boolean exitMode;
        List<Value> deposits = new ArrayList<>(List.of(value(2_000_000, LANE_A, 500),
                value(2_100_000, LANE_A, 501)));
        List<PlutusData> datums = new ArrayList<>();
        /** Record status per deposit, under {@code recordLane} (default the lane): true = CREDITED. */
        List<Boolean> credited = new ArrayList<>();
        Hash32 recordLane;
        long addLovelace;
        Value continuationExtra;
        PlutusData continuationDatum;
        int signers = THRESHOLD;
        boolean followers = true;
        int stateFill = 64;

        Tx tx() {
            Hash32 lid = laneId(lane);
            PlutusData lane = redeemerLane == null ? laneData(this.lane) : redeemerLane;
            StateTrie state = new StateTrie().fill("ap/account/", stateFill);
            List<byte[]> keys = new ArrayList<>();
            for (int i = 0; i < deposits.size(); i++) {
                Hash32 record = recordLane == null ? lid : recordLane;
                byte[] key = depositKey(record, depositRef(i));
                boolean isCredited = i >= credited.size() || credited.get(i);
                state.put(key, isCredited ? creditedRecord(record, depositRef(i))
                        : uncreditedRecord(record, depositRef(i), 16));
                keys.add(key);
            }
            List<PlutusData> proofs = new ArrayList<>();
            for (byte[] key : keys) {
                proofs.add(state.proof(key));
            }
            PlutusData redeemer = proved ? acceptProved(proofs, lane) : acceptCosigned(lane);
            Tx tx = new Tx();
            Value total = lovelace(0);
            for (int i = 0; i < deposits.size(); i++) {
                PlutusData datum = i < datums.size() && datums.get(i) != null ? datums.get(i) : depositInputDatum();
                tx.spend(vaultInput(depositRef(i), deposits.get(i), datum),
                        i == 0 || !followers ? redeemer : follow());
                total = total.merge(deposits.get(i));
            }
            tx.spend(keyInput(FEE_REF, 10_000_000L), null);
            Value continuation = total.merge(lovelace(addLovelace));
            if (continuationExtra != null) {
                continuation = continuation.merge(continuationExtra);
            }
            tx.output(out(vaultAddress(), continuation, continuationDatum != null ? continuationDatum
                    : laneContinuation(lid, List.of())));
            tx.output(payTo(GatewayFixtures.enterpriseKeyAddress(filled(0xee, 28)), lovelace(4_000_000L)));
            if (exitMode) {
                tx.reference(exitModeInput(exitMode(state.root())));
            } else {
                tx.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
                tx.reference(exitModeInput(normalMode()));
            }
            if (!proved) {
                tx.signedByMembers(signers);
            }
            return tx;
        }
    }

    // ------------------------------------------------------------------
    // Scenario: refunds (V20, V22, V25) and the D14 delegation

    enum RefundKind { RELEASED, UNCREDITED, ABSENT }

    static final class OpenRefund {
        RefundKind kind = RefundKind.RELEASED;
        Value deposit = value(2_000_000, LANE_A, 500);
        PlutusData datum;
        /** The vault id the record (or the absence) is written under; default {@code laneOf(deposit)}. */
        Hash32 recordLane;
        Hash32 depositLane = LANE_A_ID;
        int reason = RELEASED;
        boolean credited;
        boolean absent;
        long addLovelace;
        Value refundExtra;
        Value refundOverride;
        boolean signed = true;
        List<TxInInfo> extraInputs = new ArrayList<>();
        boolean exitMode;
        boolean delegate = true;
        PlutusData delegateRedeemer;
        TxOutRef recordOutpoint;
        int stateFill = 64;

        Tx tx() {
            TxOutRef outpoint = depositRef(0);
            Hash32 record = recordLane != null ? recordLane : depositLane;
            byte[] key = depositKey(record, recordOutpoint != null ? recordOutpoint : outpoint);
            StateTrie state = new StateTrie().fill("ap/account/", stateFill);
            if (!absent) {
                TxOutRef at = recordOutpoint != null ? recordOutpoint : outpoint;
                state.put(key, credited ? creditedRecord(record, at) : uncreditedRecord(record, at, reason));
            }
            boolean exitPath = kind != RefundKind.RELEASED || exitMode;
            PlutusData redeemer = switch (kind) {
                case RELEASED -> PlutusData.constr(10, state.proof(key));
                case UNCREDITED -> PlutusData.constr(6, state.proof(key));
                // A record that exists can only be "proved absent" with a forged proof (its own leaf, renamed).
                case ABSENT -> PlutusData.constr(5, absent ? state.absence(key) : state.absenceOfPresentKey(key, 3));
            };
            Tx tx = new Tx();
            tx.spend(vaultInput(outpoint, deposit, datum != null ? datum : depositInputDatum()), redeemer);
            for (TxInInfo extra : extraInputs) {
                tx.spend(extra, follow());
            }
            tx.spend(keyInput(FEE_REF, 10_000_000L), null);
            Value paid = refundOverride != null ? refundOverride : deposit.merge(lovelace(addLovelace));
            if (refundExtra != null) {
                paid = paid.merge(refundExtra);
            }
            tx.output(payTo(REFUND_ADDRESS, paid));
            tx.output(payTo(GatewayFixtures.enterpriseKeyAddress(filled(0xee, 28)), lovelace(4_000_000L)));
            if (exitPath) {
                tx.reference(exitModeInput(exitMode(state.root())));
            } else {
                tx.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
                tx.reference(exitModeInput(normalMode()));
            }
            if (signed) {
                tx.signer(new PubKeyHash(REFUND_KEY));
            }
            if (kind != RefundKind.RELEASED && delegate) {
                tx.withdrawScript(DELEGATE_HASH, 0, delegateRedeemer != null ? delegateRedeemer
                        : delegatedAction(redeemer));
            }
            return tx;
        }
    }

    // ------------------------------------------------------------------
    // Scenario: BalanceExit (D16) and Consolidate, both delegated (D14)

    static final byte[] HOLDER_ID = filled(0xa0, 28);
    static final byte[] HOLDER_KEY = filled(0xd1, 28);
    static final byte[] HOLDER_RECIPIENT = GatewayFixtures.enterpriseKeyAddress(filled(0xd2, 28));

    static final class OpenBalanceExit {
        AssetId lane = LANE_A;
        PlutusData redeemerLane;
        Hash32 custodyLane;
        AssetId heldAsset;
        Hash32 leafLane;
        long amount = 250;
        long vaultLovelace = 1_200_000;
        long custodyLovelace = 20_000_000;
        long continuationDelta;
        int followers;
        int stateFill = 64;
        int shardSeed = 4;
        Value payoutExtra;
        boolean delegate = true;
        PlutusData delegateRedeemer;
        long withdrawalAmount;
        boolean secondWithdrawal;

        Tx tx() {
            Hash32 lid = laneId(lane);
            Hash32 inLane = custodyLane == null ? lid : custodyLane;
            AssetId held = heldAsset == null ? lane : heldAsset;
            Hash32 leaf = leafLane == null ? lid : leafLane;
            byte[] exitKey = GatewayFixtures.concat(GatewayFixtures.concat(EXIT_PREFIX, leaf.bytes()), HOLDER_ID);
            StateTrie state = new StateTrie().fill("ap/account/", stateFill).put(exitKey,
                    new ExitLeafV1(HOLDER_KEY, leaf, BigInteger.valueOf(amount), BigInteger.valueOf(vaultLovelace))
                            .encode());
            byte[] escape = GatewayIds.escapeNullifier(lid, HOLDER_ID).bytes();
            int shard = escape[31] & 0x0f;
            PlutusData redeemer = PlutusData.constr(7, PlutusData.bytes(HOLDER_ID), PlutusData.bytes(HOLDER_KEY),
                    PlutusData.integer(amount), PlutusData.integer(vaultLovelace), PlutusData.bytes(HOLDER_RECIPIENT),
                    state.proof(exitKey), PlutusData.integer(shard),
                    redeemerLane == null ? laneData(lane) : redeemerLane);
            Inserts inserts = new ShardTrie(shard).seed(shardSeed).plan(List.of(escape));
            Tx tx = new Tx();
            long lovelace = custodyLovelace;
            long quantity = 5_000;
            tx.spend(vaultInput(VAULT_REF, value(custodyLovelace, held, 5_000), laneContinuation(inLane, List.of())),
                    redeemer);
            for (int i = 1; i <= followers; i++) {
                tx.spend(vaultInput(ref(0x61, i), value(1_200_000, held, 1), laneContinuation(inLane, List.of())),
                        follow());
                lovelace += 1_200_000;
                quantity += 1;
            }
            tx.spend(shardInput(shard, inserts), inserts.redeemer());
            tx.spend(keyInput(FEE_REF, 50_000_000L), null);
            Value paid = value(vaultLovelace, lane, amount);
            if (payoutExtra != null) {
                paid = paid.merge(payoutExtra);
            }
            tx.output(payTo(HOLDER_RECIPIENT, paid));
            tx.output(out(vaultAddress(), value(lovelace - vaultLovelace + continuationDelta, held,
                    quantity - amount), laneContinuation(lid, List.of(escape))));
            tx.output(shardOutput(shard, inserts));
            tx.reference(exitModeInput(exitMode(state.root())));
            tx.signer(new PubKeyHash(HOLDER_KEY));
            if (delegate) {
                tx.withdrawScript(DELEGATE_HASH, withdrawalAmount, delegateRedeemer != null ? delegateRedeemer
                        : delegatedAction(redeemer));
            }
            if (secondWithdrawal) {
                tx.withdrawal = true;
            }
            return tx;
        }
    }

    static final class OpenConsolidate {
        AssetId lane = LANE_A;
        PlutusData redeemerLane;
        List<TxInInfo> inputs = new ArrayList<>(List.of(
                vaultInput(ref(0x61, 0), value(3_000_000, LANE_A, 100), laneContinuation(LANE_A_ID, List.of())),
                vaultInput(ref(0x61, 1), lovelace(FLOOR), laneTopUp(LANE_A_ID))));
        long addLovelace;
        Value continuationExtra;
        PlutusData continuationDatum;
        boolean exitMode = true;
        boolean delegate = true;
        PlutusData delegateRedeemer;

        Tx tx() {
            PlutusData redeemer = consolidate(redeemerLane == null ? laneData(lane) : redeemerLane);
            Tx tx = new Tx();
            Value total = lovelace(0);
            boolean lead = true;
            for (TxInInfo input : inputs) {
                tx.spend(input, lead ? redeemer : follow());
                lead = false;
                total = total.merge(input.resolved().value());
            }
            tx.spend(keyInput(FEE_REF, 10_000_000L), null);
            Value continuation = total.merge(lovelace(addLovelace));
            if (continuationExtra != null) {
                continuation = continuation.merge(continuationExtra);
            }
            tx.output(out(vaultAddress(), continuation, continuationDatum != null ? continuationDatum
                    : laneContinuation(laneId(lane), List.of())));
            tx.reference(exitModeInput(exitMode ? exitMode(filled(0x55, 32)) : normalMode()));
            if (!exitMode) {
                tx.reference(anchorInput(anchorDatum(2, filled(0x55, 32), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
            }
            if (delegate) {
                tx.withdrawScript(DELEGATE_HASH, 0, delegateRedeemer != null ? delegateRedeemer
                        : delegatedAction(redeemer));
            }
            return tx;
        }
    }

    // ------------------------------------------------------------------
    // Scenario: SweepExit (V20, D11)

    static final TxOutRef SWEPT = ref(0x69, 2);
    static final byte[] SWEEP_RECIPIENT = GatewayFixtures.enterpriseKeyAddress(filled(0x91, 28));

    static final class OpenSweep {
        Value swept = value(3_000_000, LANE_A, 40, STRAY, 5);
        PlutusData datum = PlutusData.integer(7);
        /** The vault id of the committed claim; default {@code laneOf(swept)}. */
        Hash32 claimLane;
        Hash32 valueLane = OPEN_ID;
        Value paidExtra;
        Value paidOverride;
        int stateFill = 64;
        int shardSeed = 4;

        Tx tx() {
            Map<AssetId, BigInteger> natives = new HashMap<>();
            PlutusData.MapData map = (PlutusData.MapData) swept.toPlutusData();
            for (PlutusData.Pair policy : map.entries()) {
                byte[] policyId = ((PlutusData.BytesData) policy.key()).value();
                if (policyId.length == 0) {
                    continue;
                }
                for (PlutusData.Pair token : ((PlutusData.MapData) policy.value()).entries()) {
                    natives.put(AssetId.of(policyId, ((PlutusData.BytesData) token.key()).value()),
                            ((PlutusData.IntData) token.value()).value());
                }
            }
            SweepCommitment commitment = SweepCommitment.of(LANE_A, Hash32.of(SWEPT.txId().hash()),
                    SWEPT.index().longValue(), swept.lovelaceOf(), natives);
            Hash32 vault = claimLane != null ? claimLane : valueLane;
            Hash32 claimId = commitment.claimId(DOMAIN, vault, SWEEP_RECIPIENT, 5);
            int shard = claimId.bytes()[31] & 0x0f;
            StateTrie state = new StateTrie().fill("ap/account/", stateFill)
                    .put(STATUS_KEY, statusLeaf(DomainStatusV1.Status.ACTIVE, NOW - 30 * DAY, EXIT_DELAY))
                    .put(GatewayFixtures.concat(CLAIM_PREFIX, claimId.bytes()),
                            commitment.leaf(claimId, vault, SWEEP_RECIPIENT, 95, NOW - 2 * DAY).encode());
            List<PlutusData> assets = new ArrayList<>();
            commitment.value().entries().forEach((asset, quantity) -> assets.add(PlutusData.constr(0,
                    PlutusData.bytes(asset.policyId()), PlutusData.bytes(asset.assetName()),
                    PlutusData.integer(quantity))));
            PlutusData redeemer = PlutusData.constr(2, PlutusData.bytes(claimId.bytes()),
                    PlutusData.bytes(SWEEP_RECIPIENT), PlutusData.integer(95), PlutusData.integer(NOW - 2 * DAY),
                    PlutusData.list(assets.toArray(new PlutusData[0])),
                    state.proof(GatewayFixtures.concat(CLAIM_PREFIX, claimId.bytes())), state.proof(STATUS_KEY),
                    PlutusData.integer(5), PlutusData.integer(shard));
            Inserts inserts = new ShardTrie(shard).seed(shardSeed).plan(List.of(claimId.bytes()));
            Tx tx = new Tx();
            tx.spend(new TxInInfo(SWEPT, new TxOut(vaultAddress(), swept,
                    datum == null ? new OutputDatum.NoOutputDatum() : new OutputDatum.OutputDatumInline(datum),
                    Optional.empty())), redeemer);
            tx.spend(shardInput(shard, inserts), inserts.redeemer());
            tx.spend(keyInput(FEE_REF, 50_000_000L), null);
            Value paid = paidOverride != null ? paidOverride : swept;
            if (paidExtra != null) {
                paid = paid.merge(paidExtra);
            }
            tx.output(out(GatewayFixtures.ledgerAddress(SWEEP_RECIPIENT), paid,
                    PlutusData.constr(4, PlutusData.bytes(claimId.bytes()))));
            tx.output(shardOutput(shard, inserts));
            tx.reference(anchorInput(anchorDatum(2, state.root(), 120, MEMBERS, THRESHOLD, NOW - HOUR)));
            tx.reference(exitModeInput(normalMode()));
            return tx;
        }
    }

    /** Short display names for outpoints. */
    static final class HexFormatShort {
        static String of(TxOutRef ref) {
            return java.util.HexFormat.of().formatHex(ref.txId().hash()).substring(0, 4) + "#" + ref.index();
        }
    }
}
