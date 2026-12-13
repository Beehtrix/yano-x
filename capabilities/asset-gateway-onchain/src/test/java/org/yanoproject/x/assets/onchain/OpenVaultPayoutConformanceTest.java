package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * ADR-065 payouts from the open vault, on both backends: {@code Settle} (NORMAL), {@code Exit} (NORMAL and EXIT) and
 * {@code BalanceExit} (EXIT, delegated to {@code e}, D14). Covers §10 on-chain cases 1-4, 8 (BalanceExit), 9, 10, 11
 * (payout floor) and 13, and the V19 / V21 / V23 rules for these redeemers.
 */
class OpenVaultPayoutConformanceTest extends OpenVaultTestBase {
    static Supplier<Tx> settleWith(Consumer<OpenPayout> change) {
        return () -> {
            OpenPayout payout = settle();
            change.accept(payout);
            return payout.tx();
        };
    }

    static Supplier<Tx> exitWith(Consumer<OpenPayout> change) {
        return () -> {
            OpenPayout payout = exit();
            change.accept(payout);
            return payout.tx();
        };
    }

    static Supplier<Tx> frozenExitWith(Consumer<OpenPayout> change) {
        return () -> {
            OpenPayout payout = exitInExitMode();
            change.accept(payout);
            return payout.tx();
        };
    }

    static Supplier<Tx> balanceExitWith(Consumer<OpenBalanceExit> change) {
        return () -> {
            OpenBalanceExit exit = new OpenBalanceExit();
            change.accept(exit);
            return exit.tx();
        };
    }

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        PlutusData adaLane = PlutusData.constr(0, PlutusData.bytes(new byte[0]), PlutusData.bytes(new byte[0]));
        // ---- Settle
        c.add(ok("Settle pays two claims of lane A", settleWith(p -> { })));
        c.add(ok("Settle of lane B", settleWith(p -> {
            p.lane = LANE_B;
            p.claims = new ArrayList<>(List.of(userClaim(0, 1, LANE_B), userClaim(0, 2, LANE_B)));
        })));
        c.add(ok("Settle draws on lane top-ups", settleWith(p -> p.topUps = 3)));
        c.add(ok("Settle credit-only claim from a lovelace-only continuation", settleWith(p -> {
            p.claims = new ArrayList<>(List.of(userClaim(0, 1, LANE_A).withQuantity(0)));
            p.extraQuantity = 0;
        })));
        c.add(ok("13: a payout output carrying an extra token next to the exact lane quantity", settleWith(p ->
                p.payoutExtra = value(0, STRAY, 3))));
        c.add(bad("Settle in EXIT mode", settleWith(p -> {
            p.exitMode = true;
            p.signers = 0;
        })));
        c.add(bad("Settle below the members' threshold", settleWith(p -> p.signers = 1)));
        c.add(bad("1: Settle naming lane A spends a lane-B continuation", settleWith(p -> p.extraInputs.add(
                vaultInput(ref(0x61, 9), value(2_000_000, LANE_B, 7), laneContinuation(LANE_B_ID, List.of()))))));
        c.add(bad("1: Settle naming lane A spends a lane-B top-up", settleWith(p -> p.extraInputs.add(
                vaultInput(ref(0x61, 9), lovelace(FLOOR), laneTopUp(LANE_B_ID))))));
        c.add(bad("1: Settle naming lane A spends a lovelace-only lane-B continuation", settleWith(p ->
                p.extraInputs.add(vaultInput(ref(0x61, 9), lovelace(FLOOR), laneContinuation(LANE_B_ID,
                        List.of()))))));
        c.add(bad("1: Settle naming lane A over custody whose datum names lane B", settleWith(p ->
                p.custodyLane = LANE_B_ID)));
        c.add(bad("Settle naming lane B over lane-A custody", settleWith(p -> p.redeemerLane = laneData(LANE_B))));
        c.add(bad("2: the continuation's datum names another lane", settleWith(p -> p.continuationDatum =
                laneContinuation(LANE_B_ID, List.of(shardId(0, 1), shardId(0, 2))))));
        c.add(bad("2: the continuation's value carries a second asset", settleWith(p -> p.continuationExtra =
                value(0, STRAY, 1))));
        c.add(bad("2: custody carrying a second asset", settleWith(p -> {
            p.inputExtra = value(0, STRAY, 1);
            p.continuationExtra = value(0, STRAY, 1);
        })));
        c.add(bad("3: a payout of another asset", settleWith(p -> {
            p.payoutAsset = LANE_B;
            p.heldAsset = LANE_A;
        })));
        c.add(bad("4: VaultContinuationV1 custody at the open address", settleWith(p -> p.inputDatum =
                continuationDatum(List.of(shardId(3, 1))))));
        c.add(bad("4: FloorTopUpV1 custody at the open address", settleWith(p -> {
            p.topUps = 1;
            p.topUpDatum = floorDatum();
        })));
        c.add(bad("4: MigrationInV1 custody at the open address", settleWith(p -> {
            p.topUps = 1;
            p.topUpDatum = PlutusData.constr(3, PlutusData.bytes(filled(0x31, 32)), PlutusData.bytes(
                    filled(0x32, 32)));
        })));
        c.add(bad("V21: the continuation is a VaultContinuationV1", settleWith(p -> p.continuationDatum =
                continuationDatum(List.of(shardId(0, 1), shardId(0, 2))))));
        c.add(bad("9: an ADA lane (empty policy)", settleWith(p -> p.redeemerLane = adaLane)));
        c.add(bad("10: the continuation names the ordinal-0 (dedicated) id", settleWith(p -> p.continuationDatum =
                laneContinuation(TOKEN_VAULT, List.of(shardId(0, 1), shardId(0, 2))))));
        c.add(bad("10: custody under the ordinal-0 (dedicated) id", settleWith(p -> p.custodyLane = TOKEN_VAULT)));
        c.add(bad("11: the Settle continuation is below the floor", settleWith(p -> p.extraLovelace = -1)));
        c.add(ok("11: the Settle continuation exactly at the floor", settleWith(p -> p.extraLovelace = 0)));
        c.add(bad("Settle takes lovelace from the continuation", settleWith(p -> p.continuationExtra =
                lovelace(-1))));
        c.add(bad("Settle debits one token too many", settleWith(p -> p.continuationExtra = value(0, LANE_A, -1))));

        // ---- Exit
        c.add(ok("Exit pays two anchored, matured claims of lane A", exitWith(p -> { })));
        c.add(ok("Exit in EXIT mode against frozenRoot", frozenExitWith(p -> { })));
        c.add(bad("3: an Exit claim leaf that names lane B", exitWith(p -> p.leafLane = LANE_B_ID)));
        c.add(bad("3: an Exit claim leaf of lane A's id with lane B's asset", exitWith(p ->
                p.leafAsset = LANE_B)));
        c.add(bad("10: an Exit claim leaf under the ordinal-0 (dedicated) id", exitWith(p ->
                p.leafLane = TOKEN_VAULT)));
        c.add(bad("11: the Exit continuation is below the floor", exitWith(p -> p.extraLovelace = -1)));
        c.add(bad("1: Exit naming lane A spends a lane-B top-up", exitWith(p -> p.extraInputs.add(
                vaultInput(ref(0x61, 9), lovelace(FLOOR), laneTopUp(LANE_B_ID))))));
        c.add(bad("9: an Exit with an ADA lane", exitWith(p -> p.redeemerLane = adaLane)));

        // ---- BalanceExit (delegated)
        c.add(ok("BalanceExit of lane A, delegated to e", balanceExitWith(b -> { })));
        c.add(ok("BalanceExit over several lane-A inputs", balanceExitWith(b -> b.followers = 3)));
        c.add(ok("13: a BalanceExit payout with an extra token", balanceExitWith(b -> b.payoutExtra =
                value(0, STRAY, 2))));
        c.add(bad("8: BalanceExit for lane A against lane-B custody", balanceExitWith(b -> {
            b.custodyLane = LANE_B_ID;
            b.heldAsset = LANE_B;
        })));
        c.add(bad("8: BalanceExit proving lane B's exit leaf for lane A", balanceExitWith(b ->
                b.leafLane = LANE_B_ID)));
        c.add(bad("9: BalanceExit with an ADA lane", balanceExitWith(b -> b.redeemerLane = adaLane)));
        c.add(bad("11: the BalanceExit continuation is below the floor", balanceExitWith(b ->
                b.custodyLovelace = FLOOR + 1_200_000 - 1)));
        c.add(ok("11: the BalanceExit continuation exactly at the floor", balanceExitWith(b ->
                b.custodyLovelace = FLOOR + 1_200_000)));
        c.add(bad("BalanceExit takes lovelace from the continuation", balanceExitWith(b ->
                b.continuationDelta = -1)));
        return c;
    }

    @TestFactory
    Stream<DynamicTest> payouts() {
        return dynamic(cases());
    }
}
