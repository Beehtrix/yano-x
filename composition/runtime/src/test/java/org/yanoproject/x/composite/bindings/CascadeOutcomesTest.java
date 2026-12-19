package org.yanoproject.x.composite.bindings;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.composite.contracts.BindingSourceV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.composite.bindings.BindingContextAndViewTest.document;
import static org.yanoproject.x.composite.bindings.BindingContextAndViewTest.recordTarget;

/**
 * ADR-059 §7 framework addition 15, ADR-066 D7 (r16): the event-binding workflow emits each plan's outcome records,
 * in plan order and under the plan's component id, only once the whole cascade commits.
 */
class CascadeOutcomesTest {
    private static final byte[] VALUE = {5, 6};

    private static CascadeHarness chain() {
        var forward = new BindingIrV1.Binding("forward", "a", "recorded.v1", List.of(),
                recordTarget("b", new BindingSourceV1.Literal("derived")));
        CascadeHarness harness = new CascadeHarness(document(List.of(forward)));
        harness.kernels.get("a").outcomeKey = bytes("receipt-a");
        harness.kernels.get("b").outcomeKey = bytes("receipt-b");
        return harness;
    }

    @Test
    void anApprovedCascadeEmitsEveryPlansOutcomesInPlanOrderUnderItsComponent() {
        CascadeHarness harness = chain();
        var message = CascadeHarness.message(1, "a.v1", CascadeHarness.record(VALUE, "source"));
        harness.apply(3, List.of(message));
        assertThat(harness.receipt(message).accepted()).isTrue();
        // ADR-071 D2: the cascade's own receipt follows its plans' records, keyed by the source message id.
        assertThat(harness.outcomes).extracting(OutcomeRecordV1::source)
                .containsExactly("a", "b", BindingReceiptV1.OUTCOME_SOURCE);
        assertThat(harness.outcomes.subList(0, 2)).extracting(record -> new String(record.lookupKey(),
                StandardCharsets.UTF_8)).containsExactly("receipt-a", "receipt-b");
        assertThat(harness.outcomes.get(2).lookupKey()).containsExactly(message.getMessageId());
        assertThat(harness.outcomes).extracting(OutcomeRecordV1::height).containsOnly(3L);
        assertThat(harness.outcomes).extracting(OutcomeRecordV1::ordinal).containsExactly(0, 1, 2);
    }

    @Test
    void aCascadeRejectedAfterAStepWithAnOutcomeEmitsOnlyItsReceipt() {
        CascadeHarness harness = chain();
        harness.kernels.get("b").rejectCode = "REFUSED";
        var message = CascadeHarness.message(1, "a.v1", CascadeHarness.record(VALUE, "source"));
        harness.apply(3, List.of(message));
        assertThat(harness.receipt(message).accepted()).isFalse();
        // Step a was decided and its plan carried an outcome, but nothing of the cascade committed: the one record
        // is the rejection receipt.
        assertThat(harness.kernels.get("a").decided).hasSize(1);
        assertThat(harness.outcomes).extracting(OutcomeRecordV1::source)
                .containsExactly(BindingReceiptV1.OUTCOME_SOURCE);
        assertThat(harness.states.get("a").businessKeys()).isEmpty();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
