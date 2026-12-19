package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.MinAdaCalculator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A_ID;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_B;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_B_ID;

/**
 * ADR-065 D12, D14, D16 and V19-V25 through the open-vault builders and the members' body checks, every built
 * transaction evaluated against the real applied scripts of the selected backend.
 */
class OpenVaultSettlementTest {
    static final byte[] MEMBER = Blake2bUtil.blake2bHash224(PayoutWorld.MEMBERS.get(2));

    /** The member's committed claims and status. */
    static final class Claims implements SettleBodyCheck.Committed {
        final Map<Hash32, ClaimLeafV1> leaves = new HashMap<>();

        Claims(List<ClaimLeafV1> claims) {
            claims.forEach(leaf -> leaves.put(leaf.claimId(), leaf));
        }

        @Override
        public Optional<SettlementQueries.ClaimView> claim(Hash32 claimId) {
            return Optional.ofNullable(leaves.get(claimId)).map(leaf -> new SettlementQueries.ClaimView(leaf,
                    SettlementRecords.ClaimStatusV1.reserved(leaf.claimId(), leaf.reservedHeight())));
        }

        @Override
        public Optional<DomainStatusV1> domainStatus() {
            return Optional.of(new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 50, 0, PayoutWorld.EXIT_DELAY));
        }
    }

    static ProtocolParams params(long coinsPerUtxoByte) {
        ProtocolParams pp = PayoutWorld.protocolParams();
        pp.setCoinsPerUtxoSize(Long.toString(coinsPerUtxoByte));
        return pp;
    }

    static SettleBodyCheck.Outcome settleCheck(OpenVaultWorld world, byte[] tx, VaultPins pins,
                                               SettleBodyCheck.Committed committed) {
        return SettleBodyCheck.check(tx, pins, MEMBER, world::resolve, committed,
                PayoutTxBuilder.costModels(PayoutWorld.PARAMS), PayoutWorld.tip());
    }

    static void refused(SettleBodyCheck.Outcome outcome, String detail) {
        assertThat(outcome).isInstanceOf(SettleBodyCheck.Refused.class);
        assertThat(((SettleBodyCheck.Refused) outcome).refusal().detail()).contains(detail);
    }

    /** {@code tx} changed by {@code change} and re-sealed (script data hash), as a forged request would be. */
    static byte[] mutate(byte[] cbor, Consumer<Transaction> change) throws Exception {
        Transaction tx = Transaction.deserialize(cbor);
        change.accept(tx);
        PayoutTxBuilder.setScriptDataHash(tx, PayoutTxBuilder.costModels(PayoutWorld.PARAMS));
        return tx.serialize();
    }

    // ------------------------------------------------------------------ scripts (D15)

    @Test
    void theRuntimeDerivesTheScriptsJulcAppliesOnBothBackends() {
        derivesTheScriptsJulcApplies(OpenVaultBackend.AIKEN);
        derivesTheScriptsJulcApplies(OpenVaultBackend.JULC);
    }

    static void derivesTheScriptsJulcApplies(OpenVaultBackend backend) {
        OpenVaultWorld world = new OpenVaultWorld(backend);
        assertThat(world.derived.vaultHash()).isEqualTo(world.vaultHash);
        assertThat(world.derived.exitDelegateHash()).isEqualTo(world.delegateHash);
        assertThat(backend.requireDerived(OpenVaultWorld.parameters(), world.vaultHash, world.delegateHash)
                .vaultAddress()).isEqualTo(world.pins.address());
        // A floor that is not the script's parameter derives another script: startup refuses it (C3).
        OpenVaultBackend.Parameters other = new OpenVaultBackend.Parameters(PayoutWorld.DOMAIN, 0,
                world.pins.anchor(), OpenVaultWorld.OPEN_SHARD_POLICY, PayoutWorld.EXIT_POLICY, PayoutWorld.EXIT_HASH,
                PayoutWorld.CLAIM_PREFIX, PayoutWorld.DEPOSIT_PREFIX, OpenVaultWorld.EXIT_PREFIX,
                PayoutWorld.STATUS_KEY, 16, 8, BigInteger.valueOf(OpenVaultWorld.FLOOR + 1), 6 * PayoutWorld.HOUR,
                30 * PayoutWorld.DAY, PayoutWorld.MAX_PAUSE);
        assertThatThrownBy(() -> backend.requireDerived(other, world.vaultHash, world.delegateHash))
                .hasMessageContaining("open-vault.script-hash");
    }

    // ------------------------------------------------------------------ two lanes, one shard set (D12)

    @Test
    void twoLanesSettleOnTheSameShardOneAfterAnotherWithTheUnionMirror() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 3;
        List<ClaimLeafV1> a = List.of(world.claim(LANE_A, shard, 1), world.claim(LANE_A, shard, 2));
        List<ClaimLeafV1> b = List.of(world.claim(LANE_B, shard, 3));
        List<ClaimLeafV1> all = new ArrayList<>(a);
        all.addAll(b);
        world.anchor(all, 1_001);

        PayoutTxBuilder.Built first = PayoutTxBuilder.settle(world.payoutContext(world.laneA, shard), a,
                world.mirrors[shard], PayoutWorld.signers(2), world.evaluator());
        world.evaluate(first.transaction(), first.cbor(), first.resolvedInputs());
        assertThat(settleCheck(world, first.cbor(), world.laneA, new Claims(all)))
                .isInstanceOf(SettleBodyCheck.Signable.class);
        // The continuation is lane A's: LaneContinuationV1(laneA, ids), and no lane B custody was touched.
        assertThat(LaneContinuationV1.decode(OpenVaultWorld.datum(first.transaction().getBody().getOutputs().get(2))))
                .contains(new LaneContinuationV1(LANE_A_ID, a.stream().map(ClaimLeafV1::claimId).toList()));
        assertThat(first.resolvedInputs()).noneMatch(in -> PayoutTxBuilder.accepted(in, world.laneB));
        world.confirm(first);

        // Lane B on the same shard: the mirror must be the union of both lanes' paid ids.
        ShardMirror laneOnly = ShardMirror.of(shard, List.of());
        assertThatThrownBy(() -> PayoutTxBuilder.settle(world.payoutContext(world.laneB, shard), b, laneOnly,
                PayoutWorld.signers(2), world.evaluator())).hasMessageContaining("mirror");
        PayoutTxBuilder.Built second = PayoutTxBuilder.settle(world.payoutContext(world.laneB, shard), b,
                world.mirrors[shard], PayoutWorld.signers(2), world.evaluator());
        world.evaluate(second.transaction(), second.cbor(), second.resolvedInputs());
        assertThat(settleCheck(world, second.cbor(), world.laneB, new Claims(all)))
                .isInstanceOf(SettleBodyCheck.Signable.class);
    }

    @Test
    void theMembersRefuseEachV19BreachOfASettle() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 5;
        List<ClaimLeafV1> a = List.of(world.claim(LANE_A, shard, 1));
        world.anchor(a, 1_001);
        PayoutTxBuilder.Built built = PayoutTxBuilder.settle(world.payoutContext(world.laneA, shard), a,
                world.mirrors[shard], PayoutWorld.signers(2), world.evaluator());
        assertThat(settleCheck(world, built.cbor(), world.laneA, new Claims(a)))
                .isInstanceOf(SettleBodyCheck.Signable.class);

        // A Settle claim whose committed leaf names lane B: the script cannot see it, the body check refuses it.
        ClaimLeafV1 leaf = a.getFirst();
        ClaimLeafV1 otherLane = new ClaimLeafV1(leaf.claimId(), LANE_B_ID, leaf.kind(), leaf.value(),
                leaf.vaultLovelace(), leaf.recipient(), leaf.reservedHeight(), leaf.reservedAtMs());
        refused(settleCheck(world, built.cbor(), world.laneA, new Claims(List.of(otherLane))),
                "another lane or vault");

        // The redeemer names lane B: the member derives lane B's pins, whose custody the inputs are not.
        byte[] laneB = mutate(built.cbor(), tx -> {
            Redeemer lead = tx.getWitnessSet().getRedeemers().stream()
                    .filter(r -> r.getData() instanceof com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData c
                            && c.getAlternative() == 0 && c.getData().getPlutusDataList().size() == 3)
                    .findFirst().orElseThrow();
            List<PlutusData> fields = ((com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData) lead.getData())
                    .getData().getPlutusDataList();
            lead.setData(com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData.of(0, fields.get(0), fields.get(1),
                    OpenVaultPlutus.lane(LANE_B)));
        });
        refused(settleCheck(world, laneB, world.laneB, new Claims(a)), "not accepted custody");
        // Checked against lane A's pins instead, the lane mismatch itself is refused.
        refused(settleCheck(world, laneB, world.laneA, new Claims(a)), "another lane");

        // The continuation names lane B.
        byte[] continuation = mutate(built.cbor(), tx -> tx.getBody().getOutputs().get(1).setInlineDatum(
                OpenVaultPlutus.laneContinuation(LANE_B_ID, List.of(leaf.claimId()))));
        refused(settleCheck(world, continuation, world.laneA, new Claims(a)), "exact vault continuation");

        // A builder never selects another lane's custody, and never pays a claim of another lane.
        assertThatThrownBy(() -> PayoutTxBuilder.settle(world.payoutContext(world.laneB, shard), a,
                world.mirrors[shard], PayoutWorld.signers(2), world.evaluator())).hasMessageContaining("another vault");
    }

    // ------------------------------------------------------------------ Accept (D12, V25)

    static final class Records implements AcceptBodyCheck.Deposits {
        final Map<Hash32, DepositRecordV1> records = new HashMap<>();

        Records add(DepositRecordV1 record) {
            records.put(record.depositId(), record);
            return this;
        }

        @Override
        public Optional<DepositRecordV1> deposit(Hash32 depositId) {
            return Optional.ofNullable(records.get(depositId));
        }
    }

    static SettleBodyCheck.Outcome acceptCheck(OpenVaultWorld world, byte[] tx, VaultPins pins, Records records,
                                               ProtocolParams pp) {
        return AcceptBodyCheck.check(tx, pins, MEMBER, world::resolve, records, PayoutTxBuilder.costModels(pp),
                PayoutWorld.tip());
    }

    /** The lovelace a deposit-shaped output of {@code quantity} of {@code lane} needs at {@code pp}. */
    static long minDeposit(OpenVaultWorld world, AssetId lane, long quantity, ProtocolParams pp) {
        byte[] datum = new org.yanoproject.x.assets.contracts.DepositDatumV1(PayoutWorld.filled(28, 0xa1),
                OpenVaultWorld.REFUND_ADDRESS, OpenVaultWorld.REFUND_KEY).encode();
        TransactionOutput out;
        try {
            out = PayoutTxBuilder.output(world.pins.address(), BigInteger.ONE, PayoutWorld.assets(lane, quantity),
                    PlutusData.deserialize(datum));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        return PayoutTxBuilder.coveredMinAda(out, pp).longValueExact();
    }

    /**
     * K8 (§10 case 14): a deposit priced at 4,310 lovelace per byte, accepted and refunded at the genesis bound of
     * 6,465 through the open-vault builders and the members' body check: the fee wallet adds the min-UTxO shortfall
     * (V25), the scripts accept it, and the members sign it.
     */
    @Test
    void aDepositPricedAtTodaysByteCostIsAcceptedAndRefundedAtTheGenesisBound() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ProtocolParams today = params(4_310);
        ProtocolParams bound = params(6_465);
        long priced = minDeposit(world, LANE_A, 500, today);
        ResolvedOutput deposit = world.deposit(LANE_A, 500, priced);
        ResolvedOutput released = world.deposit(LANE_A, 70, minDeposit(world, LANE_A, 70, today));
        DepositRecordV1 credited = world.put(world.record(deposit, 900, DepositRecordV1.Status.CREDITED,
                DepositAdmission.Reason.NONE));
        world.put(world.record(released, 905, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.RELEASED));
        world.reanchor(1_001);

        AcceptTxBuilder.Built accept = AcceptTxBuilder.cosigned(world.acceptContext(world.laneA, bound),
                List.of(deposit), PayoutWorld.signers(2), world.evaluator());
        TransactionOutput continuation = accept.transaction().getBody().getOutputs().getFirst();
        assertThat(continuation.getValue().getCoin()).isGreaterThan(BigInteger.valueOf(priced));
        assertThat(LaneContinuationV1.decode(OpenVaultWorld.datum(continuation)))
                .contains(new LaneContinuationV1(LANE_A_ID, List.of()));
        world.evaluate(accept.transaction(), accept.cbor(), accept.resolvedInputs());
        assertThat(acceptCheck(world, accept.cbor(), world.laneA, new Records().add(credited), bound))
                .isInstanceOf(SettleBodyCheck.Signable.class);

        OpenVaultTxBuilder.Built refund = OpenVaultTxBuilder.refundReleased(world.openContext(bound), released,
                key -> Optional.of(world.state.proof(key)), world.evaluator());
        TransactionOutput paid = refund.transaction().getBody().getOutputs().getFirst();
        assertThat(paid.getValue().getCoin()).isGreaterThan(released.lovelace());
        assertThat(refund.requiredSigners()).singleElement().isEqualTo(OpenVaultWorld.REFUND_KEY);
        world.evaluate(refund.transaction(), refund.cbor(), refund.resolvedInputs());
    }

    @Test
    void theMembersRefuseEachV19BreachOfAnAccept() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ProtocolParams pp = PayoutWorld.PARAMS;
        ResolvedOutput a = world.deposit(LANE_A, 500, 3_000_000);
        ResolvedOutput b = world.deposit(LANE_B, 9, 3_000_000);
        DepositRecordV1 creditedA = world.put(world.record(a, 900, DepositRecordV1.Status.CREDITED,
                DepositAdmission.Reason.NONE));
        DepositRecordV1 creditedB = world.put(world.record(b, 900, DepositRecordV1.Status.CREDITED,
                DepositAdmission.Reason.NONE));
        world.reanchor(1_001);
        Records records = new Records().add(creditedA).add(creditedB);

        AcceptTxBuilder.Built accept = AcceptTxBuilder.cosigned(world.acceptContext(world.laneA, pp), List.of(a),
                PayoutWorld.signers(2), world.evaluator());
        world.evaluate(accept.transaction(), accept.cbor(), accept.resolvedInputs());
        assertThat(acceptCheck(world, accept.cbor(), world.laneA, records, pp))
                .isInstanceOf(SettleBodyCheck.Signable.class);

        // A builder never merges another lane's deposit into this lane.
        assertThatThrownBy(() -> AcceptTxBuilder.cosigned(world.acceptContext(world.laneA, pp), List.of(a, b),
                PayoutWorld.signers(2), world.evaluator())).hasMessageContaining("deposit-shaped");
        // A lane B Accept checked as lane A: the deposit's laneOf(value) is not the lane.
        AcceptTxBuilder.Built acceptB = AcceptTxBuilder.cosigned(world.acceptContext(world.laneB, pp), List.of(b),
                PayoutWorld.signers(2), world.evaluator());
        refused(acceptCheck(world, acceptB.cbor(), world.laneA, records, pp), "deposit-shaped");
        // A deposit credited above the referenced anchor (a claim after the anchor, I56).
        Records late = new Records().add(world.record(a, 5_000, DepositRecordV1.Status.CREDITED,
                DepositAdmission.Reason.NONE));
        refused(acceptCheck(world, accept.cbor(), world.laneA, late, pp), "above the referenced anchor");
        // A held deposit is not CREDITED.
        Records held = new Records().add(world.record(a, 900, DepositRecordV1.Status.UNCREDITED,
                DepositAdmission.Reason.PENDING_LISTING));
        refused(acceptCheck(world, accept.cbor(), world.laneA, held, pp), "not CREDITED");
        // A continuation that takes lovelace, or changes a native asset, is refused; one that adds lovelace is not.
        byte[] takes = mutate(accept.cbor(), tx -> {
            TransactionOutput out = tx.getBody().getOutputs().getFirst();
            out.getValue().setCoin(out.getValue().getCoin().subtract(BigInteger.ONE));
            TransactionOutput change = tx.getBody().getOutputs().getLast();
            change.getValue().setCoin(change.getValue().getCoin().add(BigInteger.ONE));
        });
        refused(acceptCheck(world, takes, world.laneA, records, pp), "exact empty continuation");
        byte[] adds = mutate(accept.cbor(), tx -> {
            TransactionOutput out = tx.getBody().getOutputs().getFirst();
            out.getValue().setCoin(out.getValue().getCoin().add(BigInteger.TEN));
            TransactionOutput change = tx.getBody().getOutputs().getLast();
            change.getValue().setCoin(change.getValue().getCoin().subtract(BigInteger.TEN));
        });
        assertThat(acceptCheck(world, adds, world.laneA, records, pp)).isInstanceOf(SettleBodyCheck.Signable.class);
        byte[] otherLane = mutate(accept.cbor(), tx -> tx.getBody().getOutputs().getFirst().setInlineDatum(
                OpenVaultPlutus.laneContinuation(LANE_B_ID, List.of())));
        refused(acceptCheck(world, otherLane, world.laneA, records, pp), "exact empty continuation");
    }

    // ------------------------------------------------------------------ exit mode (D14, D16)

    @Test
    void exitModeConsolidateRefundAndBalanceExitRunThroughTheExitDelegate() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
        world.put(world.record(held, 900, DepositRecordV1.Status.UNCREDITED,
                DepositAdmission.Reason.PENDING_LISTING));
        byte[] holder = "alice".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        ExitLeafV1 leaf = new ExitLeafV1(OpenVaultWorld.HOLDER_KEY, LANE_A_ID, BigInteger.valueOf(250),
                BigInteger.valueOf(1_500_000));
        world.state.put(OpenVaultTxBuilder.concat(OpenVaultTxBuilder.concat(OpenVaultWorld.EXIT_PREFIX,
                LANE_A_ID.bytes()), holder), leaf.encode());
        world.reanchor(1_001);
        world.enterExitMode();
        ProtocolParams pp = PayoutWorld.PARAMS;
        StateProof.Source frozen = key -> Optional.of(world.state.proof(key));

        // Consolidate: lane A's two custody outputs merge; lane B's are never inputs.
        List<ResolvedOutput> laneA = world.custody.stream().filter(out -> PayoutTxBuilder.accepted(out, world.laneA))
                .toList();
        OpenVaultTxBuilder.Built merged = OpenVaultTxBuilder.consolidate(world.openContext(pp), LANE_A, laneA,
                world.evaluator());
        world.evaluate(merged.transaction(), merged.cbor(), merged.resolvedInputs());
        assertThat(merged.transaction().getBody().getWithdrawals()).singleElement();
        assertThatThrownBy(() -> OpenVaultTxBuilder.consolidate(world.openContext(pp), LANE_A, world.custody,
                world.evaluator())).hasMessageContaining("not accepted custody of this lane");

        // RefundUncredited of a held deposit, keyed by laneOf(value) (V20).
        OpenVaultTxBuilder.Built refund = OpenVaultTxBuilder.refundUncredited(world.openContext(pp), held, frozen,
                world.evaluator());
        world.evaluate(refund.transaction(), refund.cbor(), refund.resolvedInputs());

        // BalanceExit of lane A's exit leaf, with its escape nullifier in the shared shard.
        Hash32 escape = GatewayIds.escapeNullifier(LANE_A_ID, holder);
        int shard = escape.bytes()[31] & 0x0f;
        OpenVaultTxBuilder.Built exit = OpenVaultTxBuilder.balanceExit(world.openContext(pp), LANE_A,
                new OpenVaultTxBuilder.ExitLeaf(holder, leaf, PayoutWorld.cat(new byte[] {0x60}, OpenVaultWorld.HOLDER_KEY)),
                world.custody, world.shards[shard], world.mirrors[shard], frozen, 8, world.evaluator());
        world.evaluate(exit.transaction(), exit.cbor(), exit.resolvedInputs());
        assertThat(exit.inserted()).contains(escape);
        assertThat(LaneContinuationV1.decode(OpenVaultWorld.datum(exit.transaction().getBody().getOutputs().get(1))))
                .contains(new LaneContinuationV1(LANE_A_ID, List.of(escape)));
        // A normal-mode action is refused once the thread is EXIT.
        assertThatThrownBy(() -> OpenVaultTxBuilder.refundReleased(world.openContext(pp), held, frozen,
                world.evaluator())).hasMessageContaining("NORMAL");
    }
}
