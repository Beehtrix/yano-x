package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.BalanceExitObservationV1;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitModeObservationV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.LaneTopUpV1;
import org.yanoproject.x.assets.contracts.OpenDepositClaimV1;
import org.yanoproject.x.assets.contracts.PayoutClaimV1;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.PayoutObservationV1;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1;
import org.yanoproject.x.assets.contracts.SweepPaidV1;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.ALICE;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.ALICE_KEY;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.BLOCK_HASH;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.BOB;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.DOMAIN;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.SLOT;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.block;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.bytes;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.constr;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.emptyProof;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.enterprise;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.filled;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.integer;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.lovelace;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.output;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.raw;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.shardDatum;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.shardRedeemer;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.shardSettings;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.shardToken;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.spends;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.token;
import static org.yanoproject.x.assets.cardano.gateway.SettlementFixtures.tx;

/**
 * ADR-065 D5 through the three gateway observers' {@code open-vault} block and the new {@code asset-exit-mode-v1}
 * observer: identities unchanged without the block (I55), block-pure claims (I51), the open deposit, payout and
 * shard-bootstrap forms, and their consumers ({@link DepositAdmission#admitOpen}, {@link PayoutConfirmation}).
 */
class OpenVaultObserversTest {
    static final byte[] OPEN_HASH = filled(28, 0x0e);
    static final String OPEN_VAULT = enterprise(OPEN_HASH);
    static final String OPEN_SHARD_SEED = SettlementFixtures.seed(0xa9);
    static final String OPEN_SHARD_POLICY = SettlementFixtures.shardPolicy(0xa9);
    static final String OPEN_SHARD = enterprise(HexFormat.of().parseHex(OPEN_SHARD_POLICY));
    static final AssetId LANE_A = AssetId.ofHex("7a".repeat(28), "55534454");
    static final AssetId LANE_B = AssetId.ofHex("7b".repeat(28), "45555254");
    static final AssetId STRAY = AssetId.ofHex("7c".repeat(28), "4a554e4b");
    static final Hash32 LANE_A_ID = GatewayIds.laneId(DOMAIN, LANE_A);
    static final Hash32 LANE_B_ID = GatewayIds.laneId(DOMAIN, LANE_B);
    static final Hash32 OPEN_ID = GatewayIds.openVaultId(DOMAIN);
    static final byte[] REFUND_KEY = filled(28, 0xc1);
    static final byte[] REFUND_ADDRESS = raw(ALICE);

    static Map<String, String> withOpenVault(Map<String, String> settings) {
        Map<String, String> out = new LinkedHashMap<>(settings);
        out.put("open-vault.script-hash", HexFormat.of().formatHex(OPEN_HASH));
        out.put("open-vault.address", OPEN_VAULT);
        out.put("open-vault.shard-policy", OPEN_SHARD_POLICY);
        out.put("open-vault.shard-address", OPEN_SHARD);
        out.put("open-vault.shard-seed", OPEN_SHARD_SEED);
        out.put("open-vault.backend", "aiken");
        return out;
    }

    static Map<String, String> depositSettings() {
        return AssetVaultDepositObserverTest.settings(SettlementFixtures.CHAIN);
    }

    static String digest(byte[] identity) {
        return HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(identity));
    }

    static com.bloxbean.cardano.yaci.core.model.Amount of(AssetId asset, long quantity) {
        return token(HexFormat.of().formatHex(asset.policyId()), asset.assetName(), quantity);
    }

    // ------------------------------------------------------------------ identities (I55, D5)

    /**
     * I55: without the block, each observer's identity bytes are exactly those built before ADR-065. The digests were
     * computed on the parent commit of this change, whose observers had no open-vault code. The payout and bootstrap
     * digests were re-recorded when the julc shard moved to julc 0.1.0-pre22, and again when the shard script became
     * its own thread policy (carrier-token provenance): their settings pin the shard's script hash
     * ({@code SettlementFixtures.shardHash}), and only that hash changed.
     */
    @Test
    void identitiesWithoutAnOpenVaultAreTheirPreAdr065Bytes() {
        assertThat(digest(new AssetVaultDepositObserver("deposits", depositSettings()).consensusIdentity()
                .canonicalIdentityBytes())).isEqualTo(PINNED_DEPOSIT);
        assertThat(digest(new AssetVaultPayoutObserver("payouts", shardSettings()).consensusIdentity()
                .canonicalIdentityBytes())).isEqualTo(PINNED_PAYOUT);
        assertThat(digest(new AssetShardBootstrapObserver("bootstrap", shardSettings()).consensusIdentity()
                .canonicalIdentityBytes())).isEqualTo(PINNED_BOOTSTRAP);
    }

    static final String PINNED_DEPOSIT = "0d16390454945351098b8395e838131651d9c27e9dfc42487116e6e57d9df492";
    static final String PINNED_PAYOUT = "2634b16065b234b765f87013c281fd6e5823e5d872fd78d18447b25343b49fd4";
    static final String PINNED_BOOTSTRAP = "f11515e253ad6a5f6435d86ffcfa5ef100b08256f40720f226a7cb0320d3e416";

    @Test
    void theOpenVaultBlockIsPartOfEachObserversIdentity() {
        byte[] plain = new AssetVaultDepositObserver("deposits", depositSettings()).consensusIdentity()
                .canonicalIdentityBytes();
        byte[] open = new AssetVaultDepositObserver("deposits", withOpenVault(depositSettings())).consensusIdentity()
                .canonicalIdentityBytes();
        assertThat(open).isNotEqualTo(plain);
        Map<String, String> julc = withOpenVault(depositSettings());
        julc.put("open-vault.backend", "julc");
        assertThat(new AssetVaultDepositObserver("deposits", julc).consensusIdentity().canonicalIdentityBytes())
                .isNotEqualTo(open);
        byte[] payout = new AssetVaultPayoutObserver("payouts", withOpenVault(shardSettings())).consensusIdentity()
                .canonicalIdentityBytes();
        assertThat(payout).isNotEqualTo(new AssetVaultPayoutObserver("payouts", shardSettings()).consensusIdentity()
                .canonicalIdentityBytes());
        assertThat(new AssetShardBootstrapObserver("b", withOpenVault(shardSettings())).consensusIdentity()
                .canonicalIdentityBytes()).isNotEqualTo(new AssetShardBootstrapObserver("b", shardSettings())
                .consensusIdentity().canonicalIdentityBytes());
    }

    @Test
    void theBlockIsValidatedStrictly() {
        Map<String, String> unknown = withOpenVault(shardSettings());
        unknown.put("open-vault.max-lanes", "64");
        assertThatThrownBy(() -> new AssetVaultPayoutObserver("payouts", unknown))
                .hasMessageContaining("unknown open-vault setting");
        Map<String, String> wrongShard = withOpenVault(shardSettings());
        wrongShard.put("open-vault.shard-address", SettlementFixtures.USDM_SHARD);
        assertThatThrownBy(() -> new AssetVaultPayoutObserver("payouts", wrongShard))
                .isInstanceOf(IllegalArgumentException.class);
        // The open shard is the native shard of its seed: another seed, or the other shard backend, is refused,
        // with the observer's backend and, for the deposit observer, under either backend.
        Map<String, String> otherSeed = withOpenVault(shardSettings());
        otherSeed.put("open-vault.shard-seed", SettlementFixtures.seed(0xaa));
        assertThatThrownBy(() -> new AssetVaultPayoutObserver("payouts", otherSeed))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shard of its seed");
        Map<String, String> otherSeedDeposits = withOpenVault(depositSettings());
        otherSeedDeposits.put("open-vault.shard-seed", SettlementFixtures.seed(0xaa));
        assertThatThrownBy(() -> new AssetVaultDepositObserver("deposits", otherSeedDeposits))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a shard of");
        byte[] aikenShard = ShardBackend.AIKEN.derive(ShardBackend.parseSeed(OPEN_SHARD_SEED, "seed"), false, 0)
                .scriptHash();
        Map<String, String> aikenPins = withOpenVault(shardSettings());
        aikenPins.put("open-vault.shard-policy", HexFormat.of().formatHex(aikenShard));
        aikenPins.put("open-vault.shard-address", enterprise(aikenShard));
        assertThatThrownBy(() -> new AssetVaultPayoutObserver("payouts", aikenPins))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("julc native shard");
        Map<String, String> aikenPinsDeposits = withOpenVault(depositSettings());
        aikenPinsDeposits.put("open-vault.shard-policy", HexFormat.of().formatHex(aikenShard));
        aikenPinsDeposits.put("open-vault.shard-address", enterprise(aikenShard));
        new AssetVaultDepositObserver("deposits", aikenPinsDeposits);
        Map<String, String> wrongAddress = withOpenVault(depositSettings());
        wrongAddress.put("open-vault.address", SettlementFixtures.USDM_VAULT);
        assertThatThrownBy(() -> new AssetVaultDepositObserver("deposits", wrongAddress))
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, String> backend = withOpenVault(depositSettings());
        backend.put("open-vault.backend", "plutarch");
        assertThatThrownBy(() -> new AssetVaultDepositObserver("deposits", backend))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ deposits (D5, D7)

    static byte[] depositDatum() {
        return new DepositDatumV1(ALICE_KEY, REFUND_ADDRESS, REFUND_KEY).encode();
    }

    static Block depositBlock() {
        TransactionBody body = SettlementFixtures.tx(0x21, List.of(),
                output(OPEN_VAULT, depositDatum(), lovelace(2_000_000), of(LANE_A, 500)),                  // 0
                output(OPEN_VAULT, depositDatum(), lovelace(2_000_000), of(LANE_B, 7)),                    // 1
                output(OPEN_VAULT, new LaneContinuationV1(LANE_A_ID, List.of()).encode(), lovelace(3_000_000),
                        of(LANE_A, 40)),                                                                 // 2 custody
                output(OPEN_VAULT, new LaneContinuationV1(LANE_A_ID, List.of()).encode(), lovelace(3_000_000),
                        of(LANE_A, 40), of(STRAY, 1)),                                                   // 3 junk
                output(OPEN_VAULT, new LaneTopUpV1(LANE_B_ID).encode(), lovelace(4_000_000)),             // 4 top-up
                output(OPEN_VAULT, new LaneTopUpV1(LANE_B_ID).encode(), lovelace(4_000_000), of(LANE_A, 1)),
                output(OPEN_VAULT, depositDatum(), lovelace(5_000_000)),                                 // 6 ADA
                output(OPEN_VAULT, depositDatum(), lovelace(2_000_000), of(LANE_A, 1), of(LANE_B, 1)),    // 7 mixed
                output(OPEN_VAULT, null, lovelace(1_000_000)));                                          // 8 other
        return SettlementFixtures.block(List.of(), List.of(body), List.of(Witnesses.builder().build()));
    }

    @Test
    void theDepositObserverReportsEveryOpenOutputButLaneCleanCustodyKeyedByD5() {
        AssetVaultDepositObserver observer = new AssetVaultDepositObserver("deposits", withOpenVault(depositSettings()));
        List<L1Observation> observations = observer.observe(SLOT, BLOCK_HASH, depositBlock());
        assertThat(observations).extracting(L1Observation::eventOrdinal).containsExactly(0L, 1L, 3L, 4L, 5L, 6L, 7L,
                8L);
        Map<Long, OpenDepositClaimV1> claims = new TreeMap<>();
        for (L1Observation observation : observations) {
            claims.put(observation.eventOrdinal(), OpenDepositClaimV1.decode(observation.claim()));
        }
        assertThat(claims.get(0L).id()).isEqualTo(LANE_A_ID);
        assertThat(claims.get(0L).beneficiary()).isInstanceOf(OpenDepositClaimV1.Datum.class);
        assertThat(claims.get(1L).id()).isEqualTo(LANE_B_ID);
        assertThat(claims.get(3L).id()).isEqualTo(OPEN_ID); // a continuation carrying junk: laneOf(value)
        assertThat(claims.get(4L).id()).isEqualTo(LANE_B_ID); // a lovelace-only top-up: its datum lane
        assertThat(claims.get(4L).cleanTopUp()).isTrue();
        assertThat(claims.get(5L).id()).isEqualTo(LANE_A_ID); // a token-bearing look-alike: laneOf(value)
        assertThat(claims.get(6L).id()).isEqualTo(OPEN_ID);
        assertThat(claims.get(7L).id()).isEqualTo(OPEN_ID);
        assertThat(claims.get(8L).shape()).isEqualTo(VaultOutputShape.OTHER);
        claims.forEach((index, claim) -> assertThat(claim.depositId())
                .isEqualTo(GatewayIds.depositId(claim.id(), claim.txId(), index)));
    }

    /** The admission side: lane A is listed and creditable, lane B is not listed. */
    static final class OpenLedger {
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
        final DepositAdmission admission = new DepositAdmission("ap/".getBytes(StandardCharsets.US_ASCII), "deposits",
                id -> Optional.empty());

        List<DepositAdmission.OpenOutcome> apply(List<L1Observation> observations, long height) {
            List<L1Observation> ordered = new ArrayList<>(observations);
            ordered.sort(L1Observation.CANONICAL_ORDER);
            List<DepositAdmission.OpenOutcome> outcomes = new ArrayList<>();
            for (L1Observation observation : ordered) {
                outcomes.add(admission.admitOpen(store, new DepositAdmission.ObservedDeposit(observation.observerId(),
                        observation.transactionAnchor().transactionHash(), observation.eventOrdinal(),
                        observation.slot(), observation.blockHash(), observation.claim()), height,
                        new DepositAdmission.OpenVault(DOMAIN, OPEN_ID, OPEN_HASH, 0),
                        new DepositAdmission.OpenRegistry() {
                            @Override
                            public Optional<DepositAdmission.LaneBinding> lane(Hash32 laneId) {
                                return laneId.equals(LANE_A_ID)
                                        ? Optional.of(new DepositAdmission.LaneBinding(LANE_A_ID, LANE_A, true, true))
                                        : Optional.empty();
                            }

                            @Override
                            public boolean dedicated(AssetId asset) {
                                return false;
                            }
                        }, candidate -> Optional.empty()));
            }
            return outcomes;
        }
    }

    @Test
    void twoNodesAtDifferentLedgerHeightsObserveIdenticalClaimsAndAdmitThemAlike() {
        // I51: the observers are block-pure; two members' instances emit the same bytes whatever their ledgers hold.
        List<L1Observation> first = new AssetVaultDepositObserver("deposits", withOpenVault(depositSettings()))
                .observe(SLOT, BLOCK_HASH, depositBlock());
        OpenLedger busy = new OpenLedger();
        busy.apply(first, 3);
        List<L1Observation> second = new AssetVaultDepositObserver("deposits", withOpenVault(depositSettings()))
                .observe(SLOT, BLOCK_HASH, depositBlock());
        assertThat(second).hasSize(first.size());
        for (int i = 0; i < first.size(); i++) {
            assertThat(second.get(i).claim()).isEqualTo(first.get(i).claim());
            assertThat(second.get(i).eventOrdinal()).isEqualTo(first.get(i).eventOrdinal());
        }
        List<DepositAdmission.OpenOutcome> early = new OpenLedger().apply(first, 5);
        List<DepositAdmission.OpenOutcome> late = new OpenLedger().apply(second, 500);
        assertThat(early).extracting(o -> o.record().map(DepositRecordV1::status))
                .isEqualTo(late.stream().map(o -> o.record().map(DepositRecordV1::status)).toList());
        assertThat(early.getFirst().record().orElseThrow().status()).isEqualTo(DepositRecordV1.Status.CREDITED);
        assertThat(early.get(1).record().orElseThrow().reason()).isEqualTo(DepositAdmission.Reason.PENDING_LISTING);
        assertThat(early.get(3).record().orElseThrow().status()).isEqualTo(DepositRecordV1.Status.OPERATIONAL);
    }

    // ------------------------------------------------------------------ payouts (D5)

    static byte[] laneData(AssetId asset) {
        return constr(0, bytes(asset.policyId()), bytes(asset.assetName()));
    }

    static byte[] openSettleRedeemer(int shard, AssetId lane, Hash32... ids) {
        byte[][] claims = new byte[ids.length][];
        for (int i = 0; i < ids.length; i++) {
            claims[i] = constr(0, bytes(ids[i].bytes()), integer(0), integer(1), integer(0), bytes(raw(ALICE)),
                    integer(1), integer(1));
        }
        return constr(0, SettlementFixtures.list(claims), integer(shard), laneData(lane));
    }

    final AssetVaultPayoutObserver payouts = new AssetVaultPayoutObserver("payouts", withOpenVault(shardSettings()));

    List<L1Observation> observePayout(TransactionBody body, Witnesses witnesses) {
        return payouts.observe(SLOT, BLOCK_HASH, block(List.of(), List.of(body), List.of(witnesses)));
    }

    /** K7: a lane payout whose output carries an extra token next to the exact lane quantity. */
    @Test
    void aLanePayoutWithAnExtraTokenReportsTheLaneQuantityAndIsConfirmedPaid() {
        OpenConsumer consumer = new OpenConsumer();
        ClaimLeafV1 leaf = consumer.reserve(ALICE, 100, 1_500_000, 1);
        int shard = leaf.claimId().bytes()[31] & 0x0f;
        TransactionBody body = tx(0x31, List.of(),
                output(ALICE, null, lovelace(1_600_000), of(LANE_A, 100), of(STRAY, 9)),
                output(OPEN_VAULT, new LaneContinuationV1(LANE_A_ID, List.of(leaf.claimId())).encode(),
                        lovelace(5_000_000), of(LANE_A, 900)),
                output(OPEN_SHARD, shardDatum(shard, filled(32, 3)), lovelace(1_200_000),
                        shardToken(OPEN_SHARD_POLICY, OPEN_HASH, shard)));
        List<L1Observation> observations = observePayout(body, spends(openSettleRedeemer(shard, LANE_A,
                leaf.claimId()), shardRedeemer(leaf.claimId())));
        assertThat(observations).singleElement().satisfies(observation -> {
            PayoutObservationV1 claim = (PayoutObservationV1) PayoutClaimV1.decode(observation.claim());
            assertThat(claim.openVault()).isTrue();
            assertThat(claim.vaultId()).isEqualTo(LANE_A_ID);
            assertThat(claim.claimIds()).containsExactly(leaf.claimId());
            assertThat(claim.payouts().getFirst().quantity()).isEqualTo(BigInteger.valueOf(100));
            assertThat(claim.continuation().orElseThrow().registeredQuantity()).isEqualTo(BigInteger.valueOf(900));
        });
        assertThat(consumer.apply(observations, 10)).singleElement().satisfies(result ->
                assertThat(result.claims().getFirst().outcome()).isEqualTo(PayoutConfirmation.Outcome.PAID));
        assertThat(consumer.status(leaf.claimId())).isEqualTo(SettlementRecords.ClaimStatus.PAID);
    }

    @Test
    void aSweepIsKeyedByLaneOfItsOutputZeroAndCarriesItsSweptAssetsDigest() {
        Hash32 claimId = SettlementFixtures.claimOnShard(5, 2);
        TransactionBody body = tx(0x32, List.of(),
                output(BOB, new SweepPaidV1(claimId).encode(), lovelace(2_000_000), of(LANE_A, 3), of(STRAY, 4)),
                output(OPEN_SHARD, shardDatum(2, filled(32, 4)), lovelace(1_200_000),
                        shardToken(OPEN_SHARD_POLICY, OPEN_HASH, 2)));
        List<L1Observation> observations = observePayout(body, spends(constr(2), shardRedeemer(claimId)));
        PayoutObservationV1 claim = (PayoutObservationV1) PayoutClaimV1.decode(observations.getFirst().claim());
        assertThat(claim.source()).isEqualTo(PayoutObservationV1.Source.SWEEP_PAID);
        assertThat(claim.vaultId()).isEqualTo(OPEN_ID);
        assertThat(claim.payouts().getFirst().quantity()).isZero();
        assertThat(claim.sweptAssets()).contains(PayoutObservationV1.sweptAssetsDigest(AssetValue.of(Map.of(
                LANE_A, BigInteger.valueOf(3), STRAY, BigInteger.valueOf(4)))));
    }

    @Test
    void aLaneBalanceExitIsTheBalanceExitFormUnderItsLane() {
        byte[] holder = "alice".getBytes(StandardCharsets.US_ASCII);
        Hash32 escape = GatewayIds.escapeNullifier(LANE_A_ID, holder);
        int shard = escape.bytes()[31] & 0x0f;
        TransactionBody body = tx(0x33, List.of(),
                output(ALICE, null, lovelace(1_500_000), of(LANE_A, 40)),
                output(OPEN_VAULT, new LaneContinuationV1(LANE_A_ID, List.of(escape)).encode(), lovelace(3_000_000),
                        of(LANE_A, 60)),
                output(OPEN_SHARD, shardDatum(shard, filled(32, 5)), lovelace(1_200_000),
                        shardToken(OPEN_SHARD_POLICY, OPEN_HASH, shard)));
        byte[] redeemer = constr(7, bytes(holder), bytes(ALICE_KEY), integer(40), integer(1_000_000),
                bytes(raw(ALICE)), emptyProof(), integer(shard), laneData(LANE_A));
        List<L1Observation> observations = observePayout(body, spends(redeemer, shardRedeemer(escape)));
        BalanceExitObservationV1 exit = (BalanceExitObservationV1) PayoutClaimV1.decode(observations.getFirst()
                .claim());
        assertThat(exit.openVault()).isTrue();
        assertThat(exit.vaultId()).isEqualTo(LANE_A_ID);
        assertThat(exit.nullifierMatchesHolder()).isTrue();
        assertThat(exit.payout().quantity()).isEqualTo(BigInteger.valueOf(40));
    }

    @Test
    void aDedicatedVaultsPayoutObservationIsUnchangedByTheBlock() {
        Hash32 first = SettlementFixtures.claimOnShard(1, 3);
        Hash32 second = SettlementFixtures.claimOnShard(2, 3);
        TransactionBody body = SettlementFixtures.tx(0x34, List.of(),
                output(ALICE, null, lovelace(1_800_000), SettlementFixtures.usdm(100)),
                output(BOB, null, lovelace(1_500_000), SettlementFixtures.usdm(25)),
                output(SettlementFixtures.USDM_VAULT, SettlementFixtures.continuation(first, second),
                        lovelace(5_000_000), SettlementFixtures.usdm(875)),
                output(SettlementFixtures.USDM_SHARD, shardDatum(3, filled(32, 0x99)), lovelace(1_200_000),
                        shardToken(SettlementFixtures.USDM_SHARD_POLICY, SettlementFixtures.USDM_HASH, 3)));
        Witnesses witnesses = spends(SettlementFixtures.settleRedeemer(3, first, second),
                SettlementFixtures.followRedeemer(), shardRedeemer(first, second));
        List<L1Observation> plain = new AssetVaultPayoutObserver("payouts", shardSettings()).observe(SLOT, BLOCK_HASH,
                block(List.of(), List.of(body), List.of(witnesses)));
        List<L1Observation> open = observePayout(body, witnesses);
        assertThat(open).hasSize(1);
        assertThat(open.getFirst().claim()).isEqualTo(plain.getFirst().claim());
    }

    /** The consumer of the open forms: lane A is listed. */
    static final class OpenConsumer {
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
                        : Optional.empty(), true);
        final AssetAccounts accounts = new AssetAccounts(prefix, store);

        ClaimLeafV1 reserve(String recipient, long amount, long vaultLovelace, long sequence) {
            AssetValue value = AssetValue.single(LANE_A, BigInteger.valueOf(amount));
            byte[] recipientBytes = raw(recipient);
            Hash32 claimId = GatewayIds.claimId(DOMAIN, LANE_A_ID, ClaimKind.USER_WITHDRAWAL, new byte[] {1},
                    recipientBytes, value, BigInteger.valueOf(vaultLovelace), sequence);
            ClaimLeafV1 leaf = new ClaimLeafV1(claimId, LANE_A_ID, ClaimKind.USER_WITHDRAWAL, value,
                    BigInteger.valueOf(vaultLovelace), recipientBytes, 3, 1_000);
            accounts.credit(LANE_A_ID, ALICE_KEY, ALICE_KEY, BigInteger.valueOf(amount),
                    BigInteger.valueOf(vaultLovelace));
            accounts.reserve(LANE_A_ID, ALICE_KEY, BigInteger.valueOf(amount), BigInteger.valueOf(vaultLovelace));
            confirmation.writeReserved(store, leaf);
            return leaf;
        }

        List<PayoutConfirmation.Result> apply(List<L1Observation> observations, long height) {
            List<PayoutConfirmation.Result> results = new ArrayList<>();
            for (L1Observation observation : observations) {
                results.add(confirmation.apply(store, new PayoutConfirmation.ObservedPayout(observation.observerId(),
                        observation.transactionAnchor().transactionHash(), observation.eventOrdinal(),
                        observation.slot(), observation.blockHash(), observation.claim()), height, 1_000_000));
            }
            return results;
        }

        SettlementRecords.ClaimStatus status(Hash32 claimId) {
            return confirmation.claimStatus(store, claimId).orElseThrow().status();
        }
    }

    // ------------------------------------------------------------------ shard bootstrap (D6 gate 2)

    @Test
    void theOpenVaultsShardBootstrapIsReportedUnderOpenVaultIdAtTheLedgersOrdinal() {
        List<TransactionOutput> outputs = new ArrayList<>();
        List<com.bloxbean.cardano.yaci.core.model.Amount> mint = new ArrayList<>();
        for (int shard = 0; shard < 16; shard++) {
            outputs.add(output(OPEN_SHARD, shardDatum(shard, new byte[32]), lovelace(1_200_000),
                    shardToken(OPEN_SHARD_POLICY, OPEN_HASH, shard)));
            mint.add(shardToken(OPEN_SHARD_POLICY, OPEN_HASH, shard));
        }
        TransactionBody body = tx(0x41, mint, outputs.toArray(TransactionOutput[]::new));
        List<L1Observation> observations = new AssetShardBootstrapObserver("bootstrap",
                withOpenVault(shardSettings())).observe(SLOT, BLOCK_HASH, block(List.of(), List.of(body),
                List.of(Witnesses.builder().build())));
        assertThat(observations).singleElement().satisfies(observation -> {
            assertThat(observation.eventOrdinal()).isEqualTo(AssetPaymentsContract.OPEN_VAULT_BOOTSTRAP_ORDINAL)
                    .isEqualTo(ShardBootstrapObservationV1.OPEN_VAULT_EVENT_ORDINAL);
            ShardBootstrapObservationV1 claim = ShardBootstrapObservationV1.decode(observation.claim());
            assertThat(claim.vaultId()).isEqualTo(OPEN_ID);
            assertThat(claim.status()).isEqualTo(ShardBootstrapObservationV1.Status.VERIFIED);
        });
    }

    // ------------------------------------------------------------------ exit mode (D5, D16)

    static final byte[] EXIT_POLICY = filled(28, 0x72);
    static final byte[] EXIT_HASH = filled(28, 0x73);
    static final String THREAD = enterprise(EXIT_HASH);

    static Map<String, String> exitSettings() {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("type", AssetExitModeObserverProvider.TYPE);
        settings.put("exit-mode.policy-id", HexFormat.of().formatHex(EXIT_POLICY));
        settings.put("exit-mode.script-hash", HexFormat.of().formatHex(EXIT_HASH));
        return settings;
    }

    static com.bloxbean.cardano.yaci.core.model.Amount thread() {
        return token(HexFormat.of().formatHex(EXIT_POLICY), EXIT_HASH, 1);
    }

    static byte[] exitDatum(byte[] root, long height, long at) {
        return constr(1, bytes(root), integer(height), integer(at));
    }

    @Test
    void theExitModeObserverReportsTheThreadMovingToExitAndNothingElse() {
        AssetExitModeObserver observer = new AssetExitModeObserver("exit-mode", exitSettings());
        TransactionBody enter = tx(0x51, List.of(), output(THREAD, exitDatum(filled(32, 0x44), 77, 123_456),
                lovelace(2_000_000), thread()));
        TransactionBody normal = tx(0x52, List.of(), output(THREAD, constr(0), lovelace(2_000_000), thread()));
        TransactionBody elsewhere = tx(0x53, List.of(), output(ALICE, exitDatum(filled(32, 0x44), 77, 1),
                lovelace(2_000_000), thread()));
        TransactionBody minted = tx(0x54, List.of(thread()), output(THREAD, exitDatum(filled(32, 0x44), 77, 1),
                lovelace(2_000_000), thread()));
        TransactionBody noToken = tx(0x55, List.of(), output(THREAD, exitDatum(filled(32, 0x44), 77, 1),
                lovelace(2_000_000)));
        TransactionBody malformed = tx(0x56, List.of(), output(THREAD, constr(1, bytes(filled(31, 1)), integer(1),
                integer(1)), lovelace(2_000_000), thread()));
        // Carrier-token provenance: a token of the thread policy under another name at the thread address (one minted
        // at another script, or with the empty name) is not the thread.
        TransactionBody otherName = tx(0x57, List.of(), output(THREAD, exitDatum(filled(32, 0x44), 77, 1),
                lovelace(2_000_000), token(HexFormat.of().formatHex(EXIT_POLICY), filled(28, 0x5a), 1)));
        TransactionBody emptyName = tx(0x58, List.of(), output(THREAD, exitDatum(filled(32, 0x44), 77, 1),
                lovelace(2_000_000), token(HexFormat.of().formatHex(EXIT_POLICY), new byte[0], 1)));
        Witnesses none = Witnesses.builder().build();
        List<L1Observation> observations = observer.observe(SLOT, BLOCK_HASH, block(List.of(),
                List.of(enter, normal, elsewhere, minted, noToken, malformed, otherName, emptyName), List.of(none,
                        none, none, none, none, none, none, none)));
        assertThat(observations).singleElement().satisfies(observation -> {
            ExitModeObservationV1 claim = ExitModeObservationV1.decode(observation.claim());
            assertThat(claim.txId()).isEqualTo(Hash32.of(filled(32, 0x51)));
            assertThat(claim.frozenRoot()).isEqualTo(Hash32.of(filled(32, 0x44)));
            assertThat(claim.frozenHeight()).isEqualTo(77);
            assertThat(claim.frozenAtMs()).isEqualTo(123_456);
            assertThat(observation.eventOrdinal()).isZero();
        });
        // A phase-2-invalid transaction is never a freeze.
        assertThat(observer.observe(SLOT, BLOCK_HASH, block(List.of(0), List.of(enter), List.of(none)))).isEmpty();
        assertThat(new AssetExitModeObserverProvider().consensusIdentity("exit-mode", exitSettings()).claimSchema())
                .isEqualTo(ExitModeObservationV1.CLAIM_SCHEMA);
        Map<String, String> unknown = exitSettings();
        unknown.put("exit-mode.address", THREAD);
        assertThatThrownBy(() -> new AssetExitModeObserver("exit-mode", unknown))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Gateway readiness gates: the transaction that mints the thread reports its placement when the token, named with
     * the pinned thread validator's hash, sits at that validator's enterprise address with exactly {@code NORMAL}; a
     * thread minted under another name, elsewhere, or with any other datum is never placed, and a spend never is.
     */
    @Test
    void theExitModeObserverReportsTheThreadPlacedWithNormalByItsMint() {
        AssetExitModeObserver observer = new AssetExitModeObserver("exit-mode", exitSettings());
        TransactionBody placed = tx(0x61, List.of(thread()), output(ALICE, null, lovelace(5_000_000)),
                output(THREAD, constr(0), lovelace(2_000_000), thread()));
        TransactionBody elsewhere = tx(0x62, List.of(thread()), output(ALICE, constr(0), lovelace(2_000_000),
                thread()));
        TransactionBody otherName = tx(0x63, List.of(token(HexFormat.of().formatHex(EXIT_POLICY), filled(28, 0x5a), 1)),
                output(THREAD, constr(0), lovelace(2_000_000), token(HexFormat.of().formatHex(EXIT_POLICY),
                        filled(28, 0x5a), 1)));
        TransactionBody notNormal = tx(0x64, List.of(thread()), output(THREAD, constr(0, integer(1)),
                lovelace(2_000_000), thread()));
        TransactionBody exitAtMint = tx(0x65, List.of(thread()), output(THREAD, exitDatum(filled(32, 0x44), 1, 1),
                lovelace(2_000_000), thread()));
        TransactionBody spent = tx(0x66, List.of(), output(THREAD, constr(0), lovelace(2_000_000), thread()));
        Witnesses none = Witnesses.builder().build();
        List<L1Observation> observations = observer.observe(SLOT, BLOCK_HASH, block(List.of(),
                List.of(placed, elsewhere, otherName, notNormal, exitAtMint, spent),
                List.of(none, none, none, none, none, none)));
        assertThat(observations).singleElement().satisfies(observation -> {
            org.yanoproject.x.assets.contracts.ExitThreadPlacementV1 claim =
                    org.yanoproject.x.assets.contracts.ExitThreadPlacementV1.decode(observation.claim());
            assertThat(claim.txId()).isEqualTo(Hash32.of(filled(32, 0x61)));
            assertThat(claim.outputIndex()).isEqualTo(1);
            assertThat(observation.eventOrdinal()).isEqualTo(1);
            assertThatThrownBy(() -> ExitModeObservationV1.decode(observation.claim()))
                    .isInstanceOf(IllegalArgumentException.class);
        });
        // A phase-2-invalid mint places nothing.
        assertThat(observer.observe(SLOT, BLOCK_HASH, block(List.of(0), List.of(placed), List.of(none)))).isEmpty();
    }
}
