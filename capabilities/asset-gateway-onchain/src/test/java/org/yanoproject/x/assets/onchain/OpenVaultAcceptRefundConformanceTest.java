package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * ADR-065 deposits at the open vault, on both backends: {@code AcceptCosigned} and {@code AcceptProved} (V19, V25),
 * {@code RefundReleased} (V22, NORMAL), {@code RefundUncredited} and {@code RefundAbsent} (EXIT, delegated, V20) and
 * {@code SweepExit} (V20, D11). Covers §10 on-chain cases 5, 6, 7, 11 (merges) and 14.
 */
class OpenVaultAcceptRefundConformanceTest extends OpenVaultTestBase {
    static Supplier<Tx> acceptWith(boolean proved, Consumer<OpenAccept> change) {
        return () -> {
            OpenAccept accept = new OpenAccept();
            accept.proved = proved;
            change.accept(accept);
            return accept.tx();
        };
    }

    static Supplier<Tx> refundWith(RefundKind kind, Consumer<OpenRefund> change) {
        return () -> {
            OpenRefund refund = new OpenRefund();
            refund.kind = kind;
            if (kind != RefundKind.RELEASED) {
                refund.reason = 16;
            }
            if (kind == RefundKind.ABSENT) {
                refund.absent = true;
            }
            change.accept(refund);
            return refund.tx();
        };
    }

    static Supplier<Tx> sweepWith(Consumer<OpenSweep> change) {
        return () -> {
            OpenSweep sweep = new OpenSweep();
            change.accept(sweep);
            return sweep.tx();
        };
    }

    static TxInInfo foreignScriptInput() {
        return new TxInInfo(ref(0x6c, 0), new TxOut(GatewayFixtures.scriptAddress(OTHER_SCRIPT), lovelace(2_000_000),
                new OutputDatum.OutputDatumInline(PlutusData.integer(1)), Optional.empty()));
    }

    static TxInInfo shardDust() {
        return new TxInInfo(ref(0x6d, 0), new TxOut(GatewayFixtures.scriptAddress(SHARD_HASH),
                lovelace(2_000_000).merge(token(SHARD_POLICY, new byte[] {3}, 1)),
                new OutputDatum.OutputDatumInline(shardDatum(3, filled(0, 32))), Optional.empty()));
    }

    static List<Case> cases() {
        List<Case> c = new ArrayList<>();
        PlutusData adaLane = PlutusData.constr(0, PlutusData.bytes(new byte[0]), PlutusData.bytes(new byte[0]));
        // ---- Accept
        for (boolean proved : new boolean[] {false, true}) {
            String name = proved ? "AcceptProved" : "AcceptCosigned";
            c.add(ok(name + " merges two lane-A deposits", acceptWith(proved, a -> { })));
            c.add(ok(name + " of lane B", acceptWith(proved, a -> {
                a.lane = LANE_B;
                a.deposits = new ArrayList<>(List.of(value(2_000_000, LANE_B, 9), value(2_000_000, LANE_B, 10)));
            })));
            c.add(ok(name + ": every input repeats the redeemer", acceptWith(proved, a -> a.followers = false)));
            c.add(ok("14: " + name + " adds lovelace from a non-script input", acceptWith(proved, a ->
                    a.addLovelace = 1_500_000)));
            c.add(ok("V23: " + name + " needs no floor", acceptWith(proved, a -> a.deposits = new ArrayList<>(
                    List.of(value(1_000_000, LANE_A, 1))))));
            c.add(bad("14: " + name + " takes lovelace", acceptWith(proved, a -> a.addLovelace = -1)));
            c.add(bad("11: " + name + " changes the native asset quantity", acceptWith(proved, a ->
                    a.continuationExtra = value(0, LANE_A, -1))));
            c.add(bad("11: " + name + " adds a native asset", acceptWith(proved, a ->
                    a.continuationExtra = value(0, STRAY, 1))));
            c.add(bad("7: " + name + " mixes two lanes' deposits", acceptWith(proved, a -> a.deposits =
                    new ArrayList<>(List.of(value(2_000_000, LANE_A, 500), value(2_000_000, LANE_B, 9))))));
            c.add(bad(name + " of a lane-A deposit naming lane B", acceptWith(proved, a ->
                    a.redeemerLane = laneData(LANE_B))));
            c.add(bad(name + " of a deposit holding two assets", acceptWith(proved, a -> a.deposits =
                    new ArrayList<>(List.of(value(2_000_000, LANE_A, 500, STRAY, 1))))));
            c.add(bad(name + " of a lovelace-only deposit", acceptWith(proved, a -> a.deposits =
                    new ArrayList<>(List.of(lovelace(5_000_000))))));
            c.add(bad("9: " + name + " of an ADA lane", acceptWith(proved, a -> a.redeemerLane = adaLane)));
            c.add(bad("V21: " + name + " into a VaultContinuationV1", acceptWith(proved, a ->
                    a.continuationDatum = continuationDatum(List.of()))));
            c.add(bad("10: " + name + " into the ordinal-0 (dedicated) id", acceptWith(proved, a ->
                    a.continuationDatum = laneContinuation(TOKEN_VAULT, List.of()))));
            c.add(bad(name + " of a non-deposit-shaped input", acceptWith(proved, a -> a.datums = new ArrayList<>(
                    List.of(laneContinuation(LANE_A_ID, List.of()))))));
        }
        c.add(bad("AcceptCosigned below threshold", acceptWith(false, a -> a.signers = 1)));
        c.add(bad("AcceptCosigned in EXIT mode", acceptWith(false, a -> a.exitMode = true)));
        c.add(ok("AcceptProved in EXIT mode against frozenRoot", acceptWith(true, a -> a.exitMode = true)));
        c.add(bad("7: AcceptProved of a held deposit (record not CREDITED)", acceptWith(true, a ->
                a.credited = new ArrayList<>(List.of(true, false)))));
        c.add(bad("AcceptProved of records under the ordinal-0 id", acceptWith(true, a ->
                a.recordLane = TOKEN_VAULT)));
        c.add(bad("AcceptProved of records under OpenVaultId", acceptWith(true, a -> a.recordLane = OPEN_ID)));

        // ---- RefundReleased (NORMAL)
        c.add(ok("RefundReleased of a released lane-A deposit", refundWith(RefundKind.RELEASED, r -> { })));
        c.add(ok("RefundReleased of a lovelace-only deposit under OpenVaultId", refundWith(RefundKind.RELEASED,
                r -> {
                    r.deposit = lovelace(5_000_000);
                    r.depositLane = OPEN_ID;
                })));
        c.add(ok("RefundReleased of a mixed deposit under OpenVaultId", refundWith(RefundKind.RELEASED, r -> {
            r.deposit = value(3_000_000, LANE_A, 5, STRAY, 6);
            r.depositLane = OPEN_ID;
        })));
        c.add(ok("14: RefundReleased adds lovelace from a non-script input", refundWith(RefundKind.RELEASED,
                r -> r.addLovelace = 700_000)));
        c.add(bad("6: RefundReleased of a PENDING_LISTING record", refundWith(RefundKind.RELEASED,
                r -> r.reason = 16)));
        c.add(bad("6: RefundReleased of a CREDITED record", refundWith(RefundKind.RELEASED, r -> r.credited = true)));
        c.add(bad("6: RefundReleased with the record of another DepositId", refundWith(RefundKind.RELEASED,
                r -> r.recordOutpoint = depositRef(1))));
        c.add(bad("6: RefundReleased without the refund key", refundWith(RefundKind.RELEASED, r -> r.signed = false)));
        c.add(bad("6: RefundReleased with a second script input", refundWith(RefundKind.RELEASED, r ->
                r.extraInputs.add(foreignScriptInput()))));
        c.add(bad("6: RefundReleased with a second vault input", refundWith(RefundKind.RELEASED, r ->
                r.extraInputs.add(vaultInput(ref(0x6b, 0), value(2_000_000, LANE_A, 3), depositInputDatum())))));
        c.add(bad("6: RefundReleased with a shard input", refundWith(RefundKind.RELEASED, r ->
                r.extraInputs.add(shardDust()))));
        c.add(bad("6: RefundReleased changes a native asset", refundWith(RefundKind.RELEASED, r ->
                r.refundExtra = value(0, LANE_A, -1))));
        c.add(bad("6: RefundReleased adds a native asset", refundWith(RefundKind.RELEASED, r ->
                r.refundExtra = value(0, STRAY, 1))));
        c.add(bad("6/14: RefundReleased pays less lovelace than the input", refundWith(RefundKind.RELEASED, r ->
                r.addLovelace = -1)));
        c.add(bad("V20: RefundReleased of a lane-A deposit proved under OpenVaultId", refundWith(RefundKind.RELEASED,
                r -> r.recordLane = OPEN_ID)));
        c.add(bad("V20: RefundReleased of a lovelace-only deposit proved under lane A", refundWith(
                RefundKind.RELEASED, r -> {
                    r.deposit = lovelace(5_000_000);
                    r.depositLane = OPEN_ID;
                    r.recordLane = LANE_A_ID;
                })));
        c.add(bad("V22: RefundReleased in EXIT mode", refundWith(RefundKind.RELEASED, r -> r.exitMode = true)));
        c.add(bad("RefundReleased to another address", refundWith(RefundKind.RELEASED, r -> r.datum =
                depositDatum(GatewayFixtures.enterpriseKeyAddress(filled(0xc9, 28)), REFUND_KEY))));

        // ---- RefundUncredited and RefundAbsent (EXIT, delegated)
        for (RefundKind kind : List.of(RefundKind.UNCREDITED, RefundKind.ABSENT)) {
            String name = kind == RefundKind.UNCREDITED ? "RefundUncredited" : "RefundAbsent";
            c.add(ok(name + " of a lane-A deposit", refundWith(kind, r -> { })));
            c.add(ok(name + " of a lovelace-only deposit under OpenVaultId", refundWith(kind, r -> {
                r.deposit = lovelace(5_000_000);
                r.depositLane = OPEN_ID;
            })));
            c.add(ok(name + " of a mixed deposit under OpenVaultId", refundWith(kind, r -> {
                r.deposit = value(3_000_000, LANE_A, 5, STRAY, 6);
                r.depositLane = OPEN_ID;
            })));
            c.add(ok("14: " + name + " adds lovelace", refundWith(kind, r -> r.addLovelace = 400_000)));
            c.add(bad("14: " + name + " takes lovelace", refundWith(kind, r -> r.addLovelace = -1)));
            c.add(bad(name + " changes a native asset", refundWith(kind, r -> r.refundExtra = value(0, LANE_A, 1))));
            c.add(bad("5: " + name + " of a one-asset deposit under OpenVaultId", refundWith(kind,
                    r -> r.recordLane = OPEN_ID)));
            c.add(bad("5: " + name + " of a lovelace-only deposit under lane A", refundWith(kind, r -> {
                r.deposit = lovelace(5_000_000);
                r.depositLane = OPEN_ID;
                r.recordLane = LANE_A_ID;
            })));
            c.add(bad(name + " without the refund key", refundWith(kind, r -> r.signed = false)));
            c.add(bad(name + " with a shard input", refundWith(kind, r -> r.extraInputs.add(shardDust()))));
            c.add(bad("12: " + name + " without e's withdrawal", refundWith(kind, r -> r.delegate = false)));
        }
        c.add(bad("5: RefundUncredited of a credited deposit", refundWith(RefundKind.UNCREDITED,
                r -> r.credited = true)));
        c.add(ok("RefundUncredited of a released deposit", refundWith(RefundKind.UNCREDITED, r -> r.reason = 17)));
        c.add(bad("RefundAbsent of a deposit whose record exists", refundWith(RefundKind.ABSENT,
                r -> r.absent = false)));

        // ---- SweepExit (V20, D11)
        c.add(ok("SweepExit of an unattributed mixed output under OpenVaultId", sweepWith(s -> { })));
        c.add(ok("SweepExit of an unattributed lane-A output under lane A", sweepWith(s -> {
            s.swept = value(3_000_000, LANE_A, 40);
            s.valueLane = LANE_A_ID;
        })));
        c.add(ok("SweepExit of a datum-less output", sweepWith(s -> s.datum = null)));
        c.add(ok("D11: a token-bearing lane top-up look-alike is sweepable", sweepWith(s -> {
            s.swept = value(3_000_000, LANE_A, 40);
            s.valueLane = LANE_A_ID;
            s.datum = laneTopUp(LANE_A_ID);
        })));
        c.add(ok("D11: a continuation look-alike carrying a second asset is sweepable", sweepWith(s ->
                s.datum = laneContinuation(LANE_A_ID, List.of()))));
        c.add(ok("SweepExit pays extra lovelace", sweepWith(s -> s.paidExtra = lovelace(1_000_000))));
        c.add(bad("SweepExit of accepted lane-A custody", sweepWith(s -> {
            s.swept = value(3_000_000, LANE_A, 40);
            s.valueLane = LANE_A_ID;
            s.datum = laneContinuation(LANE_A_ID, List.of());
        })));
        c.add(bad("SweepExit of a lovelace-only lane top-up", sweepWith(s -> {
            s.swept = lovelace(3_000_000);
            s.datum = laneTopUp(LANE_B_ID);
        })));
        c.add(bad("V20: SweepExit of a mixed output committed under lane A", sweepWith(s ->
                s.claimLane = LANE_A_ID)));
        c.add(bad("SweepExit pays one token short", sweepWith(s -> s.paidExtra = value(0, STRAY, -1))));
        return c;
    }

    @TestFactory
    Stream<DynamicTest> acceptsAndRefunds() {
        return dynamic(cases());
    }
}
