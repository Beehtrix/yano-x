package org.yanoproject.x.assets.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.PayoutClaimV1.Continuation;
import org.yanoproject.x.assets.contracts.PayoutClaimV1.Payout;
import org.yanoproject.x.assets.contracts.PayoutConfirmation.Disposition;
import org.yanoproject.x.assets.contracts.PayoutConfirmation.Outcome;
import org.yanoproject.x.assets.contracts.PayoutConfirmation.Reason;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.contracts.DepositAdmissionTest.filled;
import static org.yanoproject.x.assets.contracts.PayoutConfirmationTest.PREFIX;
import static org.yanoproject.x.assets.contracts.PayoutConfirmationTest.RECIPIENT;
import static org.yanoproject.x.assets.contracts.PayoutConfirmationTest.observed;

/**
 * ADR-065 D5: confirmation of open-vault payouts, dispatched on the authenticated payout form: a lane payout confirmed
 * by id against the lane quantity, a credit-only payout, a sweep confirmed by its {@code SweepPaidV1} id under
 * {@code OpenVaultId}, a balance exit recorded by its escape nullifier, an unknown lane with no known id ignored, and a
 * known claim paid under another or an unlisted lane recorded {@code WRONG_VAULT} with a halt (OV-19).
 */
class OpenVaultPayoutConfirmationTest {
    static final Hash32 DOMAIN = DepositAdmissionTest.DOMAIN;
    static final AssetId NEWT = OpenVaultContractsTest.NEWT;
    static final AssetId JUNK = OpenVaultContractsTest.JUNK;
    static final Hash32 NEWT_LANE = GatewayIds.laneId(DOMAIN, NEWT);
    static final Hash32 JUNK_LANE = GatewayIds.laneId(DOMAIN, JUNK);
    static final Hash32 OPEN = GatewayIds.openVaultId(DOMAIN);
    static final Hash32 BLOCK = Hash32.of(filled(32, 0xb1));

    final DepositAdmissionTest.MapStore store = new DepositAdmissionTest.MapStore();
    final Map<Hash32, PayoutConfirmation.VaultBinding> registry = new TreeMap<>(Map.of(
            NEWT_LANE, new PayoutConfirmation.VaultBinding(NEWT_LANE, NEWT),
            DepositAdmissionTest.USDM_VAULT, new PayoutConfirmation.VaultBinding(DepositAdmissionTest.USDM_VAULT,
                    DepositAdmissionTest.USDM)));
    final PayoutConfirmation confirmation = new PayoutConfirmation(PREFIX, "payouts", DOMAIN, 86_400_000L,
            id -> Optional.ofNullable(registry.get(id)), true);
    final AssetAccounts accounts = new AssetAccounts(PREFIX, store);
    int sequence;

    ClaimLeafV1 reserve(Hash32 vault, AssetId asset, long amount, long vaultLovelace) {
        AssetValue value = amount == 0 ? AssetValue.EMPTY : AssetValue.single(asset, BigInteger.valueOf(amount));
        Hash32 claimId = GatewayIds.claimId(DOMAIN, vault, ClaimKind.USER_WITHDRAWAL, new byte[] {(byte) ++sequence},
                RECIPIENT, value, BigInteger.valueOf(vaultLovelace), sequence);
        ClaimLeafV1 leaf = new ClaimLeafV1(claimId, vault, ClaimKind.USER_WITHDRAWAL, value,
                BigInteger.valueOf(vaultLovelace), RECIPIENT, 7, 1_000);
        accounts.credit(vault, filled(28, 0xa1), filled(28, 0xa2), BigInteger.valueOf(amount),
                BigInteger.valueOf(vaultLovelace));
        accounts.reserve(vault, filled(28, 0xa1), BigInteger.valueOf(amount), BigInteger.valueOf(vaultLovelace));
        confirmation.writeReserved(store, leaf);
        return leaf;
    }

    static PayoutObservationV1 lanePayout(Hash32 lane, int txByte, List<Hash32> ids, List<Payout> payouts) {
        return new PayoutObservationV1(DOMAIN, lane, Hash32.of(filled(32, txByte)), 900, BLOCK, 3, ids.size(),
                PayoutObservationV1.Source.CONTINUATION, ids, payouts, Optional.of(new Continuation(ids.size(),
                BigInteger.valueOf(50), BigInteger.valueOf(2_000_000), 0, Hash32.of(filled(32, 0xcc)))), true);
    }

    static Payout pays(long quantity, long lovelace) {
        return new Payout(RECIPIENT, BigInteger.valueOf(quantity), BigInteger.valueOf(lovelace));
    }

    PayoutConfirmation.Result apply(PayoutClaimV1 claim) {
        return confirmation.apply(store, observed(claim), 20, 5_000_000);
    }

    ClaimStatus status(Hash32 claimId) {
        return confirmation.claimStatus(store, claimId).orElseThrow().status();
    }

    @Test
    void aLanePayoutIsConfirmedAgainstTheLaneQuantity() {
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 40, 1_200_000);
        // The observer reports the lane quantity, even when the payout output carries an extra token (059-V5).
        PayoutConfirmation.Result result = apply(lanePayout(NEWT_LANE, 0x51, List.of(leaf.claimId()),
                List.of(pays(40, 1_300_000))));
        assertThat(result.disposition()).isEqualTo(Disposition.RECORDED);
        assertThat(result.halted()).isFalse();
        assertThat(status(leaf.claimId())).isEqualTo(ClaimStatus.PAID);
        assertThat(accounts.counters(NEWT_LANE).paid()).isEqualTo(BigInteger.valueOf(40));
        assertThat(apply(lanePayout(NEWT_LANE, 0x51, List.of(leaf.claimId()), List.of(pays(40, 1_300_000))))
                .disposition()).isEqualTo(Disposition.DUPLICATE);
    }

    @Test
    void aCreditOnlyLanePayoutIsConfirmed() {
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 0, 1_500_000);
        PayoutConfirmation.Result result = apply(lanePayout(NEWT_LANE, 0x52, List.of(leaf.claimId()),
                List.of(pays(0, 1_500_000))));
        assertThat(result.claims().getFirst().outcome()).isEqualTo(Outcome.PAID);
        assertThat(accounts.counters(NEWT_LANE).lovelacePaid()).isEqualTo(BigInteger.valueOf(1_500_000));
    }

    @Test
    void aWrongLaneQuantityIsAMismatchThatHalts() {
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 40, 1_200_000);
        PayoutConfirmation.Result result = apply(lanePayout(NEWT_LANE, 0x53, List.of(leaf.claimId()),
                List.of(pays(39, 1_300_000))));
        assertThat(result.claims().getFirst().reason()).isEqualTo(Reason.QUANTITY);
        assertThat(result.halted()).isTrue();
    }

    @Test
    void anUnlistedLaneWithNoKnownIdIsIgnored() {
        PayoutConfirmation.Result result = apply(lanePayout(JUNK_LANE, 0x54, List.of(Hash32.of(filled(32, 0x99))),
                List.of(pays(1, 1_000_000))));
        assertThat(result.disposition()).isEqualTo(Disposition.IGNORED);
        assertThat(store.values).isEmpty();
    }

    @Test
    void aKnownClaimPaidUnderAnUnlistedLaneIsWrongVaultAndHalts() {
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 40, 1_200_000);
        PayoutConfirmation.Result result = apply(lanePayout(JUNK_LANE, 0x55,
                List.of(leaf.claimId(), Hash32.of(filled(32, 0x98))), List.of(pays(40, 1_300_000),
                        pays(1, 1_000_000))));
        assertThat(result.halted()).isTrue();
        assertThat(result.claims()).extracting(PayoutConfirmation.ClaimResult::reason)
                .containsExactly(Reason.WRONG_VAULT, Reason.UNKNOWN_CLAIM);
        assertThat(status(leaf.claimId())).isEqualTo(ClaimStatus.PAID_MISMATCH);
        assertThat(confirmation.domainStatus(store).orElseThrow().status()).isEqualTo(DomainStatusV1.Status.HALTED);
    }

    @Test
    void aKnownClaimOfAnotherVaultPaidUnderAListedLaneIsWrongVaultAndHalts() {
        ClaimLeafV1 leaf = reserve(DepositAdmissionTest.USDM_VAULT, DepositAdmissionTest.USDM, 40, 1_200_000);
        PayoutConfirmation.Result result = apply(lanePayout(NEWT_LANE, 0x56, List.of(leaf.claimId()),
                List.of(pays(40, 1_300_000))));
        assertThat(result.claims().getFirst().reason()).isEqualTo(Reason.WRONG_VAULT);
        assertThat(result.halted()).isTrue();
    }

    @Test
    void anOpenFormNamingADedicatedVaultIsNotAListedLane() {
        PayoutConfirmation.Result result = apply(lanePayout(DepositAdmissionTest.USDM_VAULT, 0x57,
                List.of(Hash32.of(filled(32, 0x97))), List.of(pays(1, 1_000_000))));
        assertThat(result.disposition()).isEqualTo(Disposition.IGNORED);
    }

    @Test
    void aSweepIsConfirmedByItsSweepPaidIdUnderTheOpenVaultWithoutTheRegistry() {
        Hash32 tx = Hash32.of(filled(32, 0x70));
        SweepCommitment commitment = SweepCommitment.of(NEWT, tx, 2, BigInteger.valueOf(3_000_000),
                Map.of(NEWT, BigInteger.ONE, JUNK, BigInteger.TWO));
        Hash32 claimId = commitment.claimId(DOMAIN, OPEN, RECIPIENT, 0);
        ClaimLeafV1 leaf = commitment.leaf(claimId, OPEN, RECIPIENT, 5, 1_000);
        confirmation.writeReserved(store, leaf);
        PayoutObservationV1 sweep = sweep(OPEN, 0x71, claimId, 0, leaf.value());
        PayoutConfirmation.Result result = apply(sweep);
        assertThat(result.halted()).isFalse();
        assertThat(result.governed()).hasSize(1);
        assertThat(status(claimId)).isEqualTo(ClaimStatus.PAID);
        // The same sweep reported under another scope is a mismatch.
        Hash32 other = commitment.claimId(DOMAIN, OPEN, RECIPIENT, 1);
        confirmation.writeReserved(store, commitment.leaf(other, OPEN, RECIPIENT, 5, 1_000));
        PayoutConfirmation.Result wrongScope = apply(sweep(NEWT_LANE, 0x72, other, 1, leaf.value()));
        assertThat(wrongScope.claims().getFirst().reason()).isEqualTo(Reason.WRONG_VAULT);
    }

    PayoutObservationV1 sweep(Hash32 scope, int txByte, Hash32 claimId, long laneQuantity, AssetValue swept) {
        return new PayoutObservationV1(DOMAIN, scope, Hash32.of(filled(32, txByte)), 900, BLOCK, 4, 1,
                PayoutObservationV1.Source.SWEEP_PAID, List.of(claimId), List.of(pays(laneQuantity, 3_000_000)),
                Optional.empty(), true, Optional.of(PayoutObservationV1.sweptAssetsDigest(swept)));
    }

    @Test
    void aSweepMustPayTheCommittedAssetMapNotOnlyItsScope() {
        Hash32 tx = Hash32.of(filled(32, 0x74));
        // Committed to 1 NEWT + 2 JUNK; scope OpenVaultId, as for 1 NEWT + 1 JUNK.
        SweepCommitment commitment = SweepCommitment.of(NEWT, tx, 0, BigInteger.valueOf(3_000_000),
                Map.of(NEWT, BigInteger.ONE, JUNK, BigInteger.TWO));
        Hash32 claimId = commitment.claimId(DOMAIN, OPEN, RECIPIENT, 0);
        confirmation.writeReserved(store, commitment.leaf(claimId, OPEN, RECIPIENT, 5, 1_000));
        PayoutConfirmation.Result result = apply(sweep(OPEN, 0x75, claimId, 0,
                AssetValue.of(Map.of(NEWT, BigInteger.ONE, JUNK, BigInteger.ONE))));
        assertThat(result.claims().getFirst().outcome()).isEqualTo(Outcome.PAID_MISMATCH);
        assertThat(result.claims().getFirst().reason()).isEqualTo(Reason.QUANTITY);
        assertThat(result.halted()).isTrue();
        // The digest is present exactly in the open-vault sweep form.
        assertThatThrownBy(() -> new PayoutObservationV1(DOMAIN, OPEN, tx, 900, BLOCK, 4, 1,
                PayoutObservationV1.Source.SWEEP_PAID, List.of(claimId), List.of(pays(0, 1)), Optional.empty(), true))
                .isInstanceOf(IllegalArgumentException.class);
        PayoutObservationV1 roundTrip = sweep(OPEN, 0x76, claimId, 0, AssetValue.of(Map.of(NEWT, BigInteger.ONE)));
        assertThat(PayoutClaimV1.decode(roundTrip.encode())).isEqualTo(roundTrip);
    }

    @Test
    void anOpenBalanceExitRecordsItsLaneNullifier() {
        byte[] holder = filled(28, 0xa1);
        Hash32 nullifier = GatewayIds.escapeNullifier(NEWT_LANE, holder);
        BalanceExitObservationV1 exit = new BalanceExitObservationV1(DOMAIN, NEWT_LANE, Hash32.of(filled(32, 0x73)),
                900, BLOCK, nullifier.bytes()[31] & 0x0f, 1, nullifier, holder, pays(40, 1_200_000),
                new Continuation(1, BigInteger.ZERO, BigInteger.valueOf(2_000_000), 0, Hash32.of(filled(32, 1))),
                true);
        assertThat(apply(exit).disposition()).isEqualTo(Disposition.RECORDED);
        assertThat(store.get(confirmation.escapeKey(nullifier))).isPresent();
        assertThat(apply(exit).disposition()).isEqualTo(Disposition.DUPLICATE);
    }

    @Test
    void aDedicatedFormNamingALaneIsIgnored() {
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 40, 1_200_000);
        PayoutConfirmation.Result result = apply(PayoutConfirmationTest.payout(NEWT_LANE, 0x5a,
                List.of(leaf.claimId()), List.of(pays(40, 1_300_000))));
        assertThat(result.disposition()).isEqualTo(Disposition.IGNORED);
        assertThat(status(leaf.claimId())).isEqualTo(ClaimStatus.RESERVED);
    }

    @Test
    void aConsumerWithoutAnOpenVaultIgnoresEveryOpenForm() {
        PayoutConfirmation dedicatedOnly = new PayoutConfirmation(PREFIX, "payouts", DOMAIN, 86_400_000L,
                id -> Optional.ofNullable(registry.get(id)));
        ClaimLeafV1 leaf = reserve(NEWT_LANE, NEWT, 40, 1_200_000);
        PayoutConfirmation.Result result = dedicatedOnly.apply(store, observed(lanePayout(NEWT_LANE, 0x58,
                List.of(leaf.claimId()), List.of(pays(40, 1_300_000)))), 20, 5_000_000);
        assertThat(result.disposition()).isEqualTo(Disposition.IGNORED);
        // The dedicated forms keep their wire codes.
        PayoutObservationV1 dedicated = PayoutConfirmationTest.payout(DepositAdmissionTest.USDM_VAULT, 0x59,
                List.of(leaf.claimId()), List.of(pays(40, 1_300_000)));
        assertThat(PayoutClaimV1.decode(dedicated.encode()).openVault()).isFalse();
        assertThat(dedicated.encode()[2]).isEqualTo((byte) PayoutClaimV1.PAYOUT);
    }
}
