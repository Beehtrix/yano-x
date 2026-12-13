package org.yanoproject.x.assets.cardano.support.settlement;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.ledger.rules.SlotConfigSupplier;
import org.yanoproject.scalusbridge.ScalusTransactionFactory;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fable CX2: how each phase-2 evaluator the builders meet reports a Settle whose scripts need more than the
 * transaction unit limit, so {@link PayoutTxBuilder#evaluationFailure} keeps telling an exhausted budget (a limit the
 * caller splits) from a failing script. julc's (the tests' and the CIP-113 drill's) fails with
 * {@code Budget exhausted for <Tag>[i]}; the node's (Yano's Scalus bridge, behind the settlement executor's adapter)
 * measures without a limit and succeeds, and the builder's own unit check makes the excess the limit.
 */
class EvaluatorBudgetMessagesTest {
    @Test
    void julcReportsAnExhaustedBudgetAsALimit() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ProtocolParams tight = tight();
        Capture julc = new Capture(world.evaluator(tight));

        String message = exhaust(world, tight, julc);

        assertThat(message).containsPattern("^Budget exhausted for (Spend|Reward)\\[\\d+\\]");
        assertThat(PayoutTxBuilder.evaluationFailure(message, null)).isInstanceOf(PayoutTxBuilder.LimitExceeded.class);
    }

    /**
     * The node's evaluator measures the scripts' units without enforcing the transaction limit (it computes cost), so
     * it reports no exhausted budget at all: it succeeds, and the builder's own check of the measured units against
     * the limit makes the excess a {@link PayoutTxBuilder.LimitExceeded}.
     */
    @Test
    void theNodesEvaluatorMeasuresUnitsAndTheBuilderMakesTheExcessALimit() throws Exception {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ProtocolParams tight = tight();
        Map<String, com.bloxbean.cardano.client.plutus.spec.PlutusScript> scripts = world.scripts();
        org.yanoproject.ledger.rules.TransactionEvaluator node = ScalusTransactionFactory.createEvaluator(
                slot -> tight, hash -> Optional.ofNullable(scripts.get(hash)), new SlotConfigSupplier() {
                    @Override
                    public SlotConfig getSlotConfig() {
                        return new SlotConfig(1_000, 0, 0);
                    }

                    @Override
                    public EpochSlotCalc getEpochSlotCalc() {
                        return new EpochSlotCalc(432_000, 21_600, 0);
                    }
                }, 0);
        Capture scalus = new Capture(nodeAdapter(node));
        List<ClaimLeafV1> claims = world.claims(12, 2);
        world.anchor(claims, 85_000);

        assertThatThrownBy(() -> PayoutTxBuilder.settle(world.context(12, PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, tight), claims, world.mirrors[12], PayoutWorld.signers(2), scalus))
                .isInstanceOf(PayoutTxBuilder.LimitExceeded.class)
                .hasMessageStartingWith("the measured execution memory (").hasMessageEndingWith("; split the batch");
        assertThat(scalus.calls.get()).isOne();
        assertThat(scalus.message.get()).isNull();
    }

    /** Builds a Settle under {@code tight} with {@code evaluator}; returns the evaluator's failure message. */
    private static String exhaust(PayoutWorld world, ProtocolParams tight, Capture evaluator) {
        List<ClaimLeafV1> claims = world.claims(12, 2);
        world.anchor(claims, 85_000);
        assertThatThrownBy(() -> PayoutTxBuilder.settle(world.context(12, PayoutWorld.NOW_SLOT,
                PayoutWorld.NOW_SLOT + 600, tight), claims, world.mirrors[12], PayoutWorld.signers(2), evaluator))
                .isInstanceOf(PayoutTxBuilder.LimitExceeded.class);
        assertThat(evaluator.message.get()).isNotNull();
        return evaluator.message.get();
    }

    /** Transaction unit limits well below one script's need. */
    private static ProtocolParams tight() {
        ProtocolParams pp = PayoutWorld.protocolParams();
        pp.setMaxTxExMem("20000");
        pp.setMaxTxExSteps("8000000");
        return pp;
    }

    /**
     * The settlement executor's adapter of the node's evaluator ({@code AssetSettlementExecutorFactory.evaluator}): a
     * failure is the exception's message, a success the redeemer units.
     */
    private static TransactionEvaluator nodeAdapter(org.yanoproject.ledger.rules.TransactionEvaluator node) {
        return (cbor, utxos) -> {
            try {
                List<EvaluationResult> results = new ArrayList<>();
                for (var result : node.evaluate(cbor, utxos)) {
                    EvaluationResult converted = new EvaluationResult();
                    converted.setRedeemerTag(RedeemerTag.valueOf(result.tag().substring(0, 1).toUpperCase(Locale.ROOT)
                            + result.tag().substring(1)));
                    converted.setIndex(result.index());
                    converted.setExUnits(ExUnits.builder().mem(BigInteger.valueOf(result.memory()))
                            .steps(BigInteger.valueOf(result.steps())).build());
                    results.add(converted);
                }
                return Result.success("evaluated").withValue(results);
            } catch (Exception failure) {
                return Result.error(String.valueOf(failure.getMessage()));
            }
        };
    }

    /** Records the response of a failed evaluation. */
    private static final class Capture implements TransactionEvaluator {
        final TransactionEvaluator delegate;
        final AtomicReference<String> message = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        Capture(TransactionEvaluator delegate) {
            this.delegate = delegate;
        }

        @Override
        public Result<List<EvaluationResult>> evaluateTx(byte[] cbor,
                                                          java.util.Set<com.bloxbean.cardano.client.api.model.Utxo>
                                                                  inputs)
                throws com.bloxbean.cardano.client.api.exception.ApiException {
            calls.incrementAndGet();
            Result<List<EvaluationResult>> result = delegate.evaluateTx(cbor, inputs);
            if (!result.isSuccessful()) message.set(result.getResponse());
            return result;
        }
    }
}
