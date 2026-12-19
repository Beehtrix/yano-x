package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.Credential;
import org.julclang.ledger.Delegatee;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.TxCert;
import org.julclang.ledger.TxInInfo;
import org.julclang.vm.EvalResult;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-065 D14 / V24 exit-delegate layout on both backends: the EXIT-only actions run in {@code e} under
 * {@code DelegatedActionV1(openVaultScriptHash, action)}; {@code Consolidate} (§10 case 8, 11, 14); the delegation
 * negatives of §10 case 12; {@code e}'s {@code publish} handler; and the shared lead/{@code Follow} rule (V13).
 */
class OpenVaultDelegationConformanceTest extends OpenVaultTestBase {
    static Supplier<Tx> consolidateWith(Consumer<OpenConsolidate> change) {
        return () -> {
            OpenConsolidate consolidate = new OpenConsolidate();
            change.accept(consolidate);
            return consolidate.tx();
        };
    }

    static Supplier<Tx> balanceExitWith(Consumer<OpenBalanceExit> change) {
        return OpenVaultPayoutConformanceTest.balanceExitWith(change);
    }

    /** The delegated BalanceExit redeemer of the default scenario, to build mismatched mirrors. */
    static PlutusData balanceExitRedeemer() {
        return new OpenBalanceExit().tx().inputs.getFirst().redeemer();
    }

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        PlutusData adaLane = PlutusData.constr(0, PlutusData.bytes(new byte[0]), PlutusData.bytes(new byte[0]));
        // ---- Consolidate (EXIT, delegated)
        c.add(ok("Consolidate merges a lane-A continuation and a lane-A top-up", consolidateWith(k -> { })));
        c.add(ok("14: Consolidate adds lovelace from a non-script input", consolidateWith(k ->
                k.addLovelace = 900_000)));
        c.add(bad("14: Consolidate takes lovelace", consolidateWith(k -> k.addLovelace = -1)));
        c.add(bad("11: Consolidate changes the native asset quantity", consolidateWith(k ->
                k.continuationExtra = value(0, LANE_A, -1))));
        c.add(bad("8: Consolidate across lanes", consolidateWith(k -> k.inputs.add(vaultInput(ref(0x61, 2),
                value(2_000_000, LANE_B, 3), laneContinuation(LANE_B_ID, List.of()))))));
        c.add(bad("8: Consolidate of lane A spending a lane-B top-up", consolidateWith(k -> k.inputs.add(
                vaultInput(ref(0x61, 2), lovelace(FLOOR), laneTopUp(LANE_B_ID))))));
        c.add(bad("Consolidate of one input", consolidateWith(k -> k.inputs.remove(1))));
        c.add(bad("Consolidate in NORMAL mode", consolidateWith(k -> k.exitMode = false)));
        c.add(bad("Consolidate of a deposit", consolidateWith(k -> k.inputs.add(vaultInput(depositRef(0),
                value(2_000_000, LANE_A, 5), depositInputDatum())))));
        c.add(bad("9: Consolidate of an ADA lane", consolidateWith(k -> k.redeemerLane = adaLane)));
        c.add(bad("V21: Consolidate into a VaultContinuationV1", consolidateWith(k ->
                k.continuationDatum = continuationDatum(List.of()))));

        // ---- §10 case 12: the delegation
        c.add(bad("12: Consolidate without e's withdrawal", consolidateWith(k -> k.delegate = false)));
        c.add(bad("12: BalanceExit without e's withdrawal", balanceExitWith(b -> b.delegate = false)));
        c.add(bad("12: BalanceExit with a second withdrawal", balanceExitWith(b -> b.secondWithdrawal = true)));
        c.add(bad("12: DelegatedActionV1 naming another script hash", balanceExitWith(b ->
                b.delegateRedeemer = PlutusData.constr(0, PlutusData.bytes(OTHER_VAULT_HASH),
                        balanceExitRedeemer()))));
        c.add(bad("12: DelegatedActionV1 naming another action", balanceExitWith(b ->
                b.delegateRedeemer = delegatedAction(consolidate(laneData(LANE_A))))));
        c.add(bad("12: DelegatedActionV1 naming a NORMAL action", consolidateWith(k ->
                k.delegateRedeemer = delegatedAction(PlutusData.constr(3, laneData(LANE_A))))));
        c.add(ok("12: a withdrawal of a non-zero reward balance", balanceExitWith(b ->
                b.withdrawalAmount = 5_000_000)));

        // ---- V13: the lead and Follow
        c.add(bad("Follow as the lead's redeemer", () -> {
            Tx tx = new OpenConsolidate().tx();
            tx.replaceRedeemer(tx.inputs.getFirst().redeemer(), follow());
            return tx;
        }));
        c.add(bad("An unknown redeemer constructor (11)", () -> {
            Tx tx = new OpenConsolidate().tx();
            tx.replaceRedeemer(tx.inputs.getFirst().redeemer(), PlutusData.constr(11, laneData(LANE_A)));
            return tx;
        }));
        return c;
    }

    @TestFactory
    Stream<DynamicTest> delegation() {
        return dynamic(cases());
    }

    @Test
    void aFollowerMustCarryFollowOrTheLeadsRedeemer() {
        Tx tx = new OpenConsolidate().tx();
        TxInInfo follower = tx.inputs.get(1).input();
        PlutusData other = consolidate(laneData(LANE_B));
        tx.inputs.set(1, new Spent(follower, other));
        for (Backend backend : Backend.values()) {
            EvalResult result = evaluate(openVault(backend), tx.spending(follower.outRef()));
            assertThat(result.isSuccess()).as("%s follower with another action", backend).isFalse();
        }
        Tx same = new OpenConsolidate().tx();
        same.inputs.set(1, new Spent(same.inputs.get(1).input(), same.inputs.getFirst().redeemer()));
        valid(same);
    }

    /** {@code e}'s publish handler: registering its credential only; a delegating registration fails. */
    @Test
    void theDelegateWitnessesOnlyItsOwnRegistration() {
        Credential own = scriptCredential(DELEGATE_HASH);
        List<TxCert> accepted = List.of(new TxCert.RegStaking(own, Optional.of(BigInteger.valueOf(2_000_000))));
        List<TxCert> refused = List.of(
                new TxCert.DelegStaking(own, new Delegatee.Stake(new PubKeyHash(filled(0x44, 28)))),
                new TxCert.UnRegStaking(own, Optional.of(BigInteger.valueOf(2_000_000))),
                new TxCert.RegDeleg(own, new Delegatee.Stake(new PubKeyHash(filled(0x44, 28))),
                        BigInteger.valueOf(2_000_000)));
        for (Backend backend : Backend.values()) {
            for (TxCert cert : accepted) {
                assertThat(publish(backend, cert).isSuccess()).as("%s accepts %s", backend, cert).isTrue();
            }
            for (TxCert cert : refused) {
                assertThat(publish(backend, cert).isSuccess()).as("%s refuses %s", backend, cert).isFalse();
            }
        }
    }

    /** The open vault itself has no handler but {@code spend}. */
    @Test
    void theOpenVaultOnlySpends() {
        Credential own = scriptCredential(VAULT_HASH);
        Tx tx = new Tx();
        tx.spend(keyInput(FEE_REF, 5_000_000L), null);
        tx.certificates.add(new TxCert.RegStaking(own, Optional.empty()));
        tx.withdrawScript(VAULT_HASH, 0, PlutusData.constr(8, laneData(LANE_A)));
        for (Backend backend : Backend.values()) {
            assertThat(evaluate(openVault(backend), tx.rewarding(VAULT_HASH)).isSuccess()).isFalse();
            assertThat(evaluate(openVault(backend), tx.certifying(0, PlutusData.integer(0))).isSuccess()).isFalse();
        }
    }

    private EvalResult publish(Backend backend, TxCert cert) {
        Tx tx = new Tx();
        tx.spend(keyInput(FEE_REF, 5_000_000L), null);
        tx.certificates.add(cert);
        return evaluate(exitDelegate(backend), tx.certifying(0, PlutusData.integer(0)));
    }
}
