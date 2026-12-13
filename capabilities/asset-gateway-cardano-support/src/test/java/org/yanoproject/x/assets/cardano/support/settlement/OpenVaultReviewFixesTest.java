package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;

/**
 * ADR-065 OV3 review fixes in the builders, each evaluated against the applied scripts: Q5 an exit-mode refund of a
 * deposit whose beneficiary is malformed, Q6 a proved {@code Accept} in {@code EXIT} under the frozen root (a lane and
 * a dedicated vault), Q7 a shard output topped up to today's min-UTxO (a lane and a dedicated vault).
 */
class OpenVaultReviewFixesTest {
    static ProtocolParams params(long coinsPerUtxoByte) {
        ProtocolParams pp = PayoutWorld.protocolParams();
        pp.setCoinsPerUtxoSize(Long.toString(coinsPerUtxoByte));
        return pp;
    }

    static byte[] exitDatum(byte[] root, long height) {
        try {
            return ConstrPlutusData.of(1, BytesPlutusData.of(root), BigIntPlutusData.of(height),
                    BigIntPlutusData.of(PayoutWorld.NOW_MS - PayoutWorld.HOUR)).serializeToBytes();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Q5 (O6): the on-chain corpus's deposit with a 5-byte beneficiary, refunded in EXIT by RefundUncredited. */
    @Test
    void anExitRefundReadsTheRefundPinsWithoutAWellFormedBeneficiary() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        byte[] datum = ConstrPlutusData.of(0, BytesPlutusData.of(new byte[] {1, 2, 3, 4, 5}),
                BytesPlutusData.of(OpenVaultWorld.REFUND_ADDRESS), BytesPlutusData.of(OpenVaultWorld.REFUND_KEY))
                .serializeToBytes();
        ResolvedOutput deposit = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x88, 0), world.pins.address(),
                BigInteger.valueOf(3_000_000), PayoutWorld.assets(LANE_A, 25), Optional.of(datum), Optional.empty()));
        world.put(world.record(deposit, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.DATUM_MALFORMED));
        world.reanchor(1_001);
        world.enterExitMode();
        OpenVaultTxBuilder.Built refund = OpenVaultTxBuilder.refundUncredited(world.openContext(PayoutWorld.PARAMS),
                deposit, key -> Optional.of(world.state.proof(key)), world.evaluator());
        world.evaluate(refund.transaction(), refund.cbor(), refund.resolvedInputs());
        assertThat(refund.requiredSigners()).singleElement().isEqualTo(OpenVaultWorld.REFUND_KEY);
        assertThat(OpenVaultTxBuilder.refundPins(datum).refundAddress()).isEqualTo(OpenVaultWorld.REFUND_ADDRESS);
    }

    /** Q6: a lane's proved Accept in EXIT proves CREDITED records under the frozen root with no anchor referenced. */
    @Test
    void aLanesProvedAcceptRunsInExitUnderTheFrozenRoot() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ResolvedOutput deposit = world.deposit(LANE_A, 500, 3_000_000);
        world.put(world.record(deposit, 900, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE));
        world.reanchor(1_001);
        world.enterExitMode();
        AcceptTxBuilder.Context exit = new AcceptTxBuilder.Context(world.laneA, null, world.exitMode,
                List.of(world.vaultRef), new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS),
                PayoutWorld.NOW_SLOT, PayoutWorld.NOW_SLOT + 600, PayoutWorld.PARAMS);
        AcceptTxBuilder.Built built = AcceptTxBuilder.proved(exit, List.of(deposit),
                key -> Optional.of(world.state.proof(key)), world.evaluator());
        world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
        assertThat(built.transaction().getBody().getReferenceInputs())
                .noneMatch(input -> input.getTransactionId().equals(world.anchor.outpoint().txIdHex()));
        // A co-signed Accept stays NORMAL-only.
        assertThatThrownBy(() -> AcceptTxBuilder.cosigned(exit, List.of(deposit), PayoutWorld.signers(2),
                world.evaluator())).isInstanceOf(PayoutTxBuilder.BuildException.class);
    }

    /** Q6 for a dedicated vault (ADR-059 D8f): the same proved Accept in EXIT. */
    @Test
    void aDedicatedVaultsProvedAcceptRunsInExitUnderTheFrozenRoot() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        List<ResolvedOutput> deposits = world.deposits(0, 2);
        world.credit(deposits, 900, 1_001);
        world.utxos.remove(world.exitMode.outpoint());
        ResolvedOutput frozen = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x64, 7), world.exitMode.address(),
                world.exitMode.lovelace(), new TreeMap<>(world.exitMode.assets()),
                Optional.of(exitDatum(world.state.root(), world.anchorHeight)), Optional.empty()));
        AcceptTxBuilder.Context exit = new AcceptTxBuilder.Context(world.pins, null, frozen, List.of(world.vaultRef),
                new PayoutTxBuilder.Funding(List.of(world.fee), PayoutWorld.FEE_ADDRESS), PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, PayoutWorld.PARAMS);
        AcceptTxBuilder.Built built = AcceptTxBuilder.proved(exit, deposits, key -> Optional.of(world.state.proof(key)),
                world.evaluator());
        world.evaluate(built);
    }

    /** A shard UTxO holding exactly its min-UTxO at {@code pp}. */
    static ResolvedOutput tightShard(ResolvedOutput shard, VaultPins pins, int index, ProtocolParams pp) {
        TransactionOutput probe = PayoutTxBuilder.output(pins.shardAddress(), BigInteger.ONE,
                Map.of(pins.shardToken(index), BigInteger.ONE), null);
        try {
            probe.setInlineDatum(com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(
                    shard.inlineDatum().orElseThrow()));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        BigInteger lovelace = PayoutTxBuilder.coveredMinAda(probe, pp);
        return new ResolvedOutput(shard.outpoint(), shard.address(), lovelace, new TreeMap<>(shard.assets()),
                shard.inlineDatum(), Optional.empty());
    }

    /** Q7: a lane Settle on a shard priced at 4,310 lovelace per byte, built at 6,465, tops the shard up. */
    @Test
    void aLanesShardOutputIsToppedUpToTodaysMinUtxo() throws Exception {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 6;
        ResolvedOutput tight = world.add(tightShard(world.shards[shard], world.laneA, shard, params(4_310)));
        world.shards[shard] = tight;
        List<ClaimLeafV1> claims = List.of(world.claim(LANE_A, shard, 1));
        world.anchor(claims, 1_001);
        ProtocolParams bound = params(6_465);
        PayoutTxBuilder.Built built = PayoutTxBuilder.settle(world.payoutContext(world.laneA, shard, bound), claims,
                world.mirrors[shard], PayoutWorld.signers(2), world.evaluator());
        TransactionOutput shardOut = built.transaction().getBody().getOutputs().get(claims.size() + 1);
        assertThat(shardOut.getValue().getCoin()).isGreaterThan(tight.lovelace());
        world.evaluate(built.transaction(), built.cbor(), built.resolvedInputs());
        assertThat(OpenVaultSettlementTest.settleCheck(world, built.cbor(), world.laneA,
                new OpenVaultSettlementTest.Claims(claims))).isInstanceOf(SettleBodyCheck.Signable.class);
    }

    /** Q7 for a dedicated vault: the same top-up, accepted by the shard and vault scripts and the body check. */
    @Test
    void aDedicatedVaultsShardOutputIsToppedUpToTodaysMinUtxo() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        int shard = 2;
        ResolvedOutput tight = world.add(tightShard(world.shards[shard], world.pins, shard, params(4_310)));
        world.shards[shard] = tight;
        List<ClaimLeafV1> claims = world.claims(shard, 1);
        world.anchor(claims, 10_000);
        PayoutTxBuilder.Built built = PayoutTxBuilder.settle(world.context(shard, PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, params(6_465)), claims, world.mirrors[shard], PayoutWorld.signers(2),
                world.evaluator());
        TransactionOutput shardOut = built.transaction().getBody().getOutputs().get(claims.size() + 1);
        assertThat(shardOut.getValue().getCoin()).isGreaterThan(tight.lovelace());
        world.evaluate(built);
        assertThat(SettleBodyCheck.check(built.cbor(), world.pins, OpenVaultSettlementTest.MEMBER, world::resolve,
                new OpenVaultSettlementTest.Claims(claims), PayoutTxBuilder.costModels(PayoutWorld.PARAMS),
                PayoutWorld.tip())).isInstanceOf(SettleBodyCheck.Signable.class);
    }
}
