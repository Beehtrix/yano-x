package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.DepositAdmission.Disposition;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1.Status;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.contracts.DepositAdmissionTest.filled;

/**
 * ADR-065 OV1 contracts: lane and open-vault ids (D2), the open-vault output shapes and datums (D4), the
 * {@link OpenDepositClaimV1} claim, open-vault admission with the payable refund-address rule (D7) and the D10 record
 * transitions.
 */
class OpenVaultContractsTest {
    static final Hash32 DOMAIN = DepositAdmissionTest.DOMAIN;
    static final AssetId USDM = DepositAdmissionTest.USDM;
    static final AssetId NEWT = AssetId.ofHex("e1".repeat(28), "4e455754");
    static final AssetId JUNK = AssetId.ofHex("e2".repeat(28), "");
    static final Hash32 OPEN = GatewayIds.openVaultId(DOMAIN);
    static final Hash32 NEWT_LANE = GatewayIds.laneId(DOMAIN, NEWT);
    static final byte[] OPEN_HASH = filled(28, 0x0f);
    static final byte[] ALICE = filled(28, 0xa1);
    static final byte[] ALICE_KEY = filled(28, 0xa2);
    static final Hash32 BLOCK = Hash32.of(filled(32, 0xb1));

    final DepositAdmissionTest.MapStore store = new DepositAdmissionTest.MapStore();
    final DepositAdmission admission = new DepositAdmission(DepositAdmissionTest.PREFIX, "deposits",
            id -> Optional.empty());
    final DepositAdmission.OpenVault open = new DepositAdmission.OpenVault(DOMAIN, OPEN, OPEN_HASH, 0);
    final Map<Hash32, DepositAdmission.LaneBinding> lanes = new TreeMap<>();
    final DepositAdmission.OpenRegistry registry = new DepositAdmission.OpenRegistry() {
        @Override
        public Optional<DepositAdmission.LaneBinding> lane(Hash32 laneId) {
            return Optional.ofNullable(lanes.get(laneId));
        }

        @Override
        public boolean dedicated(AssetId asset) {
            return asset.equals(USDM);
        }
    };
    int txByte = 0x10;

    static OpenDepositClaimV1.Datum datum(byte[] refundAddress) {
        return new OpenDepositClaimV1.Datum(new DepositDatumV1(ALICE, refundAddress, ALICE_KEY));
    }

    static byte[] enterpriseKey() {
        return PayoutConfirmationTest.cat(new byte[] {0x60}, filled(28, 0x77));
    }

    OpenDepositClaimV1 claim(VaultOutputShape shape, Optional<Hash32> datumLane, OpenDepositClaimV1.Beneficiary who,
                             long lovelace, Map<AssetId, BigInteger> assets) {
        return OpenDepositClaimV1.of(DOMAIN, Hash32.of(filled(32, txByte++)), 1, 500, BLOCK, shape, datumLane, who,
                BigInteger.valueOf(lovelace), assets);
    }

    OpenDepositClaimV1 deposit(Map<AssetId, BigInteger> assets) {
        return claim(VaultOutputShape.DEPOSIT, Optional.empty(), datum(enterpriseKey()), 1_500_000, assets);
    }

    static DepositAdmission.ObservedDeposit observed(OpenDepositClaimV1 claim) {
        return new DepositAdmission.ObservedDeposit("deposits", claim.txId().bytes(), claim.outputIndex(),
                claim.slot(), claim.blockHash().bytes(), claim.encode());
    }

    DepositAdmission.OpenOutcome admit(OpenDepositClaimV1 claim) {
        return admission.admitOpen(store, observed(claim), 9, open, registry, candidate -> Optional.empty());
    }

    void list(boolean enabled, boolean creditable) {
        lanes.put(NEWT_LANE, new DepositAdmission.LaneBinding(NEWT_LANE, NEWT, enabled, creditable));
    }

    // ------------------------------------------------------------------ ids (D2)

    @Test
    void laneIdIsTheVaultFormulaWithOrdinalOneAndNeverADedicatedId() {
        assertThat(NEWT_LANE).isEqualTo(GatewayIds.vaultId(DOMAIN, NEWT, 1));
        assertThat(NEWT_LANE).isNotEqualTo(GatewayIds.vaultId(DOMAIN, NEWT, 0));
        assertThat(OPEN).isNotIn(NEWT_LANE, GatewayIds.vaultId(DOMAIN, NEWT, 0));
        assertThatThrownBy(() -> GatewayIds.laneId(DOMAIN, AssetId.ADA)).isInstanceOf(IllegalArgumentException.class);
        assertThat(GatewayIds.openVaultId(GatewayIds.domainId(1, 42, "payments-1", Hash32.of(new byte[32]),
                "asset-payments", "anchored-claim-vault-v1", 1))).isNotEqualTo(OPEN);
    }

    @Test
    void laneOfIsTheSoleAssetsLaneAndOtherwiseTheOpenVault() {
        assertThat(GatewayIds.laneOf(DOMAIN, Map.of(NEWT, BigInteger.ONE))).isEqualTo(NEWT_LANE);
        assertThat(GatewayIds.laneOf(DOMAIN, Map.of())).isEqualTo(OPEN);
        assertThat(GatewayIds.laneOf(DOMAIN, Map.of(NEWT, BigInteger.ONE, JUNK, BigInteger.TWO))).isEqualTo(OPEN);
        assertThatThrownBy(() -> GatewayIds.laneOf(DOMAIN, Map.of(NEWT, BigInteger.ZERO)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(GatewayIds.laneOf(DOMAIN, 1, NEWT)).isEqualTo(NEWT_LANE);
        assertThat(GatewayIds.laneOf(DOMAIN, 2, null)).isEqualTo(OPEN);
    }

    // ------------------------------------------------------------------ shapes and datums (D4)

    @Test
    void openVaultShapesAreDecidedByTheDatumAndForeignShapesAreOther() {
        byte[] continuation = new LaneContinuationV1(NEWT_LANE, List.of(Hash32.of(filled(32, 1)))).encode();
        byte[] topUp = new LaneTopUpV1(NEWT_LANE).encode();
        assertThat(VaultOutputShape.classifyOpen(continuation)).isEqualTo(VaultOutputShape.LANE_CONTINUATION);
        assertThat(VaultOutputShape.classifyOpen(topUp)).isEqualTo(VaultOutputShape.LANE_TOP_UP);
        assertThat(VaultOutputShape.classifyOpen(new DepositDatumV1(ALICE, enterpriseKey(), ALICE_KEY).encode()))
                .isEqualTo(VaultOutputShape.DEPOSIT);
        HexFormat hex = HexFormat.of();
        // VaultContinuationV1, FloorTopUpV1, MigrationInV1 and SweepPaidV1 are never open-vault custody (V21).
        for (String foreign : List.of("d87a8180", "d87b80", "d87c825820" + "11".repeat(32) + "5820" + "22".repeat(32),
                "d87d815820" + "33".repeat(32), "d87e80", "d87e8240" + "")) {
            assertThat(VaultOutputShape.classifyOpen(hex.parseHex(foreign))).as(foreign)
                    .isEqualTo(VaultOutputShape.OTHER);
        }
        assertThat(VaultOutputShape.classifyOpen(null)).isEqualTo(VaultOutputShape.OTHER);
        // A dedicated vault never classifies the lane datums as lane shapes.
        assertThat(VaultOutputShape.classify(continuation)).isEqualTo(VaultOutputShape.OTHER);
        assertThat(VaultOutputShape.classify(topUp)).isEqualTo(VaultOutputShape.OTHER);
        assertThat(VaultOutputShape.fromCode(5)).isEqualTo(VaultOutputShape.LANE_CONTINUATION);
        assertThat(VaultOutputShape.fromCode(6)).isEqualTo(VaultOutputShape.LANE_TOP_UP);
    }

    @Test
    void laneDatumsRoundTripFromIndefiniteFormsAndRejectLookAlikes() {
        HexFormat hex = HexFormat.of();
        byte[] indefinite = hex.parseHex("d87d9f5820" + NEWT_LANE.hex() + "9fff" + "ff");
        assertThat(LaneContinuationV1.decode(indefinite)).contains(new LaneContinuationV1(NEWT_LANE, List.of()));
        assertThat(LaneContinuationV1.decode(hex.parseHex("d87d815820" + NEWT_LANE.hex()))).isEmpty();
        assertThat(LaneTopUpV1.decode(hex.parseHex("d87e9f5820" + NEWT_LANE.hex() + "ff")))
                .contains(new LaneTopUpV1(NEWT_LANE));
        assertThat(LaneTopUpV1.decode(hex.parseHex("d87e81581f" + "00".repeat(31)))).isEmpty();
        List<Hash32> many = new java.util.ArrayList<>();
        for (int i = 0; i < 65; i++) many.add(Hash32.of(filled(32, i)));
        assertThatThrownBy(() -> new LaneContinuationV1(NEWT_LANE, many)).isInstanceOf(IllegalArgumentException.class);
        byte[] full = new LaneContinuationV1(NEWT_LANE, many.subList(0, 64)).encode();
        assertThat(LaneContinuationV1.decode(full).orElseThrow().claimIds()).hasSize(64);
    }

    // ------------------------------------------------------------------ the claim (D5)

    @Test
    void theOpenClaimEnforcesTheD5IdAndSummaryRules() {
        OpenDepositClaimV1 held = deposit(Map.of(NEWT, BigInteger.TEN));
        assertThat(held.id()).isEqualTo(NEWT_LANE);
        assertThat(OpenDepositClaimV1.decode(held.encode())).isEqualTo(held);
        OpenDepositClaimV1 topUp = claim(VaultOutputShape.LANE_TOP_UP, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 3_000_000, Map.of());
        assertThat(topUp.id()).isEqualTo(NEWT_LANE);
        // A token-bearing top-up look-alike is keyed by laneOf(value), not by its datum.
        OpenDepositClaimV1 lookAlike = claim(VaultOutputShape.LANE_TOP_UP, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 3_000_000, Map.of(JUNK, BigInteger.ONE));
        assertThat(lookAlike.id()).isEqualTo(GatewayIds.laneId(DOMAIN, JUNK));
        assertThatThrownBy(() -> new OpenDepositClaimV1(held.depositId(), held.id(), held.txId(), 1, 500, BLOCK,
                VaultOutputShape.DEPOSIT, Optional.empty(), Optional.empty(), held.beneficiary(), BigInteger.TEN,
                BigInteger.ONE, 1, held.valueHash())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OpenDepositClaimV1(held.depositId(), held.id(), held.txId(), 1, 500, BLOCK,
                VaultOutputShape.CONTINUATION, held.asset(), Optional.empty(), new OpenDepositClaimV1.NotApplicable(),
                BigInteger.TEN, BigInteger.ONE, 1, held.valueHash())).isInstanceOf(IllegalArgumentException.class);
        // The v1 dedicated claim does not decode as an open claim, nor the reverse.
        assertThatThrownBy(() -> AssetDepositClaimV1.decode(held.encode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ admission (D7)

    @Test
    void anUnlistedTokenIsHeldUnderItsLaneWithItsAsset() {
        OpenDepositClaimV1 claim = deposit(Map.of(NEWT, BigInteger.TEN));
        DepositAdmission.OpenOutcome outcome = admit(claim);
        DepositRecordV1 record = outcome.record().orElseThrow();
        assertThat(record.vaultId()).isEqualTo(NEWT_LANE);
        assertThat(record.status()).isEqualTo(Status.UNCREDITED);
        assertThat(record.reason()).isEqualTo(Reason.PENDING_LISTING);
        assertThat(record.registeredQuantity()).isEqualTo(BigInteger.TEN);
        assertThat(outcome.credit()).isEmpty();
        assertThat(outcome.held().orElseThrow().asset()).isEqualTo(NEWT);
        assertThat(outcome.held().get().laneId()).isEqualTo(NEWT_LANE);
        assertThat(admit(claim).disposition()).isEqualTo(Disposition.DUPLICATE);
    }

    @Test
    void aListedLaneHoldsUntilCreditableAndThenCredits() {
        list(true, false);
        assertThat(admit(deposit(Map.of(NEWT, BigInteger.TEN))).record().orElseThrow().reason())
                .isEqualTo(Reason.PENDING_LISTING);
        list(false, true);
        assertThat(admit(deposit(Map.of(NEWT, BigInteger.TEN))).record().orElseThrow().reason())
                .isEqualTo(Reason.DEPOSITS_PAUSED);
        list(true, true);
        DepositAdmission.OpenOutcome credited = admit(deposit(Map.of(NEWT, BigInteger.TEN)));
        assertThat(credited.record().orElseThrow().status()).isEqualTo(Status.CREDITED);
        assertThat(credited.credit().orElseThrow().amount()).isEqualTo(BigInteger.TEN);
        assertThat(credited.credit().get().minAdaCredit()).isEqualTo(BigInteger.valueOf(1_500_000));
        assertThat(credited.credit().get().vaultId()).isEqualTo(NEWT_LANE);
        assertThat(credited.held()).isEmpty();
        DepositAdmission.OpenOutcome refused = admission.admitOpen(store,
                observed(deposit(Map.of(NEWT, BigInteger.TEN))), 9, open, registry,
                candidate -> Optional.of(Reason.UNKNOWN_BENEFICIARY));
        assertThat(refused.record().orElseThrow().reason()).isEqualTo(Reason.UNKNOWN_BENEFICIARY);
        assertThat(refused.credit()).isEmpty();
    }

    @Test
    void lovelaceOnlyMixedAndDedicatedDepositsAreNeverCredited() {
        list(true, true);
        DepositRecordV1 lovelace = admit(deposit(Map.of())).record().orElseThrow();
        assertThat(lovelace.vaultId()).isEqualTo(OPEN);
        assertThat(lovelace.reason()).isEqualTo(Reason.NOT_A_TOKEN);
        DepositRecordV1 mixed = admit(deposit(Map.of(NEWT, BigInteger.TEN, JUNK, BigInteger.ONE))).record()
                .orElseThrow();
        assertThat(mixed.vaultId()).isEqualTo(OPEN);
        assertThat(mixed.reason()).isEqualTo(Reason.MIXED_ASSETS);
        assertThat(mixed.otherAssetCount()).isEqualTo(2);
        DepositRecordV1 dedicated = admit(deposit(Map.of(USDM, BigInteger.TEN))).record().orElseThrow();
        assertThat(dedicated.vaultId()).isEqualTo(GatewayIds.laneId(DOMAIN, USDM));
        assertThat(dedicated.reason()).isEqualTo(Reason.DEDICATED_ASSET);
    }

    @Test
    void anUnpayableRefundAddressIsMalformedInEveryLaneState() {
        HexFormat hex = HexFormat.of();
        List<byte[]> unpayable = List.of(
                hex.parseHex("61" + "77".repeat(28)),                 // another network
                hex.parseHex("70" + "0f".repeat(28)),                 // the open vault's own credential
                hex.parseHex("30" + "0f".repeat(28) + "88".repeat(28)), // base address, open vault payment script
                hex.parseHex("e0" + "77".repeat(28)),                 // a reward address
                hex.parseHex("82" + "77".repeat(28)),                 // Byron
                hex.parseHex("60" + "77".repeat(27)));                // a truncated enterprise address
        for (boolean[] state : new boolean[][] {{true, true}, {true, false}, {false, false}}) {
            lanes.clear();
            if (state[0]) list(true, state[1]);
            for (byte[] refund : unpayable) {
                DepositAdmission.OpenOutcome outcome = admit(claim(VaultOutputShape.DEPOSIT, Optional.empty(),
                        datum(refund), 1_500_000, Map.of(NEWT, BigInteger.TEN)));
                assertThat(outcome.record().orElseThrow().reason()).as(hex.formatHex(refund))
                        .isEqualTo(Reason.DATUM_MALFORMED);
                assertThat(outcome.credit()).isEmpty();
                assertThat(outcome.held()).isEmpty();
            }
        }
        // Payable forms: enterprise and base key addresses, a script credential other than the vault's, a pointer.
        list(true, true);
        for (String payable : List.of("60" + "77".repeat(28), "00" + "77".repeat(28) + "88".repeat(28),
                "70" + "44".repeat(28), "40" + "77".repeat(28) + "8101" + "02" + "03")) {
            DepositAdmission.OpenOutcome outcome = admit(claim(VaultOutputShape.DEPOSIT, Optional.empty(),
                    datum(hex.parseHex(payable)), 1_500_000, Map.of(NEWT, BigInteger.TEN)));
            assertThat(outcome.record().orElseThrow().status()).as(payable).isEqualTo(Status.CREDITED);
        }
        DepositAdmission.OpenOutcome malformed = admit(claim(VaultOutputShape.DEPOSIT, Optional.empty(),
                new OpenDepositClaimV1.Malformed(AssetDepositClaimV1.MalformedReason.DATUM_UNDECODABLE), 1_500_000,
                Map.of(NEWT, BigInteger.TEN)));
        assertThat(malformed.record().orElseThrow().reason()).isEqualTo(Reason.DATUM_MALFORMED);
    }

    @Test
    void laneShapesAreCustodyOperationalOrUnattributed() {
        // A lane-clean continuation (lovelace only, or its own lane's asset) writes nothing.
        DepositAdmission.OpenOutcome custody = admit(claim(VaultOutputShape.LANE_CONTINUATION,
                Optional.of(NEWT_LANE), new OpenDepositClaimV1.NotApplicable(), 2_000_000, Map.of()));
        assertThat(custody.disposition()).isEqualTo(Disposition.VAULT_CUSTODY);
        assertThat(admit(claim(VaultOutputShape.LANE_CONTINUATION, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 2_000_000, Map.of(NEWT, BigInteger.TEN))).disposition())
                .isEqualTo(Disposition.VAULT_CUSTODY);
        assertThat(store.values).isEmpty();
        // A continuation naming another lane, or carrying a second asset, is unattributed under laneOf(value).
        DepositRecordV1 wrongLane = admit(claim(VaultOutputShape.LANE_CONTINUATION, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 2_000_000, Map.of(JUNK, BigInteger.ONE))).record()
                .orElseThrow();
        assertThat(wrongLane.status()).isEqualTo(Status.UNATTRIBUTED);
        assertThat(wrongLane.vaultId()).isEqualTo(GatewayIds.laneId(DOMAIN, JUNK));
        // A lovelace-only top-up is operational under its datum lane, listed or not, and funds the floor.
        DepositAdmission.OpenOutcome topUp = admit(claim(VaultOutputShape.LANE_TOP_UP, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 3_000_000, Map.of()));
        assertThat(topUp.record().orElseThrow().status()).isEqualTo(Status.OPERATIONAL);
        assertThat(topUp.record().get().vaultId()).isEqualTo(NEWT_LANE);
        assertThat(topUp.floorTopUp().orElseThrow().lovelace()).isEqualTo(BigInteger.valueOf(3_000_000));
        // A token-bearing top-up look-alike is unattributed under laneOf(value) and funds nothing.
        DepositAdmission.OpenOutcome lookAlike = admit(claim(VaultOutputShape.LANE_TOP_UP, Optional.of(NEWT_LANE),
                new OpenDepositClaimV1.NotApplicable(), 3_000_000, Map.of(NEWT, BigInteger.ONE)));
        assertThat(lookAlike.record().orElseThrow().status()).isEqualTo(Status.UNATTRIBUTED);
        assertThat(lookAlike.record().get().vaultId()).isEqualTo(NEWT_LANE);
        assertThat(lookAlike.floorTopUp()).isEmpty();
        DepositRecordV1 other = admit(claim(VaultOutputShape.OTHER, Optional.empty(),
                new OpenDepositClaimV1.NotApplicable(), 3_000_000, Map.of())).record().orElseThrow();
        assertThat(other.status()).isEqualTo(Status.UNATTRIBUTED);
        assertThat(other.vaultId()).isEqualTo(OPEN);
    }

    @Test
    void anEnvelopeOrIdThatDoesNotRecomputeIsIgnored() {
        OpenDepositClaimV1 good = deposit(Map.of(NEWT, BigInteger.TEN));
        // An id that is not laneOf(value): the claim names the open vault for a one-asset deposit.
        OpenDepositClaimV1 wrongId = new OpenDepositClaimV1(GatewayIds.depositId(OPEN, good.txId(), 1), OPEN,
                good.txId(), 1, 500, BLOCK, VaultOutputShape.DEPOSIT, good.asset(), Optional.empty(),
                good.beneficiary(), good.assetQuantity(), good.lovelace(), 1, good.valueHash());
        assertThat(admit(wrongId).disposition()).isEqualTo(Disposition.IGNORED);
        DepositAdmission.ObservedDeposit badOrdinal = new DepositAdmission.ObservedDeposit("deposits",
                good.txId().bytes(), 7, good.slot(), good.blockHash().bytes(), good.encode());
        assertThat(admission.admitOpen(store, badOrdinal, 9, open, registry, candidate -> Optional.empty())
                .disposition()).isEqualTo(Disposition.IGNORED);
        assertThat(store.values).isEmpty();
    }

    // ------------------------------------------------------------------ record transitions (D10)

    @Test
    void onlyAHeldRecordCanBeClaimedAndOnlyReleasableReasonsReleased() {
        DepositRecordV1 held = admit(deposit(Map.of(NEWT, BigInteger.TEN))).record().orElseThrow();
        DepositRecordV1 claimed = held.claimed(40);
        assertThat(claimed.status()).isEqualTo(Status.CREDITED);
        assertThat(claimed.height()).isEqualTo(40);
        assertThat(claimed.creditedAmount()).isEqualTo(BigInteger.TEN);
        assertThat(claimed.creditedLovelace()).isEqualTo(BigInteger.valueOf(1_500_000));
        assertThatThrownBy(() -> claimed.claimed(41)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> claimed.released(41)).isInstanceOf(IllegalStateException.class);
        DepositRecordV1 released = held.released(50);
        assertThat(released.reason()).isEqualTo(Reason.RELEASED);
        assertThat(released.height()).isEqualTo(50);
        assertThatThrownBy(() -> released.claimed(51)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> released.released(51)).isInstanceOf(IllegalStateException.class);
        assertThat(DepositRecordV1.RELEASABLE).doesNotContain(Reason.DATUM_MALFORMED, Reason.RELEASED,
                Reason.NONE, Reason.NOT_A_DEPOSIT);
    }

    @Test
    void theV1DepositClaimNeverCarriesALaneShape() {
        for (VaultOutputShape lane : List.of(VaultOutputShape.LANE_CONTINUATION, VaultOutputShape.LANE_TOP_UP)) {
            assertThatThrownBy(() -> DepositAdmissionTest.claim(DepositAdmissionTest.USDM_VAULT, 1, 0, lane,
                    new AssetDepositClaimV1.NotApplicable(), 0, 1, 0)).isInstanceOf(IllegalArgumentException.class);
        }
        byte[] bytes = DepositAdmissionTest.claim(DepositAdmissionTest.USDM_VAULT, 1, 0, VaultOutputShape.OTHER,
                new AssetDepositClaimV1.NotApplicable(), 0, 1, 0).encode();
        // The same bytes with shape 5 (one byte: the shape is the eighth element, a small uint).
        int at = bytes.length - (1 + 1 + 1 + 1 + 1 + 34) - 1;
        assertThat(bytes[at]).isEqualTo((byte) 4);
        bytes[at] = 5;
        byte[] shaped = bytes;
        assertThatThrownBy(() -> AssetDepositClaimV1.decode(shaped)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exitModeClaimRoundTrips() {
        ExitModeObservationV1 exit = new ExitModeObservationV1(Hash32.of(filled(32, 1)), 0, 5, BLOCK,
                Hash32.of(filled(32, 2)), 77, 1_000);
        assertThat(ExitModeObservationV1.decode(exit.encode())).isEqualTo(exit);
        assertThatThrownBy(() -> new ExitModeObservationV1(exit.txId(), -1, 5, BLOCK, exit.frozenRoot(), 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Gateway readiness gates: the thread placement claim round-trips and never reads as a freeze, nor the reverse. */
    @Test
    void threadPlacementClaimRoundTripsAndIsNeverAFreeze() {
        ExitThreadPlacementV1 placed = new ExitThreadPlacementV1(Hash32.of(filled(32, 1)), 1, 5, BLOCK);
        assertThat(ExitThreadPlacementV1.decode(placed.encode())).isEqualTo(placed);
        assertThatThrownBy(() -> ExitModeObservationV1.decode(placed.encode()))
                .isInstanceOf(IllegalArgumentException.class);
        ExitModeObservationV1 exit = new ExitModeObservationV1(Hash32.of(filled(32, 1)), 0, 5, BLOCK,
                Hash32.of(filled(32, 2)), 77, 1_000);
        assertThatThrownBy(() -> ExitThreadPlacementV1.decode(exit.encode()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExitThreadPlacementV1(placed.txId(), -1, 5, BLOCK))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
