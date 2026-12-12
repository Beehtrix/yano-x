package org.yanoproject.x.composite.bindings;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Dense rejection traces retain the binding/clause diagnosis even when unrelated trace history cannot fit. */
class BindingReceiptCompactionTest {
    private static final String LONG_NAME = "a".repeat(127);
    private static final List<String> EVENTS = Collections.nCopies(257, LONG_NAME);
    private static final List<BindingReceiptV1.Condition> CONDITIONS = Collections.nCopies(
            BindingReceiptV1.MAX_CONDITION_RECORDS, new BindingReceiptV1.Condition(LONG_NAME, 7));

    @Test
    void highestOrdinalFailureIsNotDiscardedWithOversizedHistory() {
        var history = new BindingReceiptV1.Step(0, 0, null, "source", new byte[32], EVENTS,
                CONDITIONS, "PLANNED", "", false);
        var failed = new BindingReceiptV1.Step(1, 1, "rejected-binding", "target", new byte[32], List.of(),
                List.of(new BindingReceiptV1.Condition("rejected-binding", 3)),
                "REJECTED", "EXPRESSION_DIVISION_BY_ZERO", true);
        var trace = new ArrayList<>(List.of(history, failed));
        assertThatThrownBy(() -> receipt(trace, 1).encode()).isInstanceOf(IllegalArgumentException.class);

        EventBindingWorkflow.compactFailureTrace(trace, 1);

        var decoded = BindingReceiptV1.decode(receipt(trace, 1).encode());
        assertThat(decoded.failedStepOrdinal()).isEqualTo(1);
        assertThat(decoded.steps()).singleElement().satisfies(step -> {
            assertThat(step.bindingId()).isEqualTo(failed.bindingId());
            assertThat(step.code()).isEqualTo(failed.code());
            assertThat(step.messageId()).containsExactly(failed.messageId());
        });
        assertThat(decoded.steps().getFirst().conditions())
                .containsExactly(new BindingReceiptV1.Condition("rejected-binding", 3));
    }

    @Test
    void singleOversizedFailedStepDropsOnlyEventNamesAndKeepsEveryCondition() {
        var failed = new BindingReceiptV1.Step(17, 3, LONG_NAME, "target", new byte[32], EVENTS,
                CONDITIONS, "REJECTED", "EXPRESSION_DIVISION_BY_ZERO", true);
        var trace = new ArrayList<>(List.of(failed));
        assertThatThrownBy(() -> receipt(trace, 17).encode()).isInstanceOf(IllegalArgumentException.class);

        EventBindingWorkflow.compactFailureTrace(trace, 17);

        byte[] encoded = receipt(trace, 17).encode();
        assertThat(encoded).hasSizeLessThanOrEqualTo(BindingReceiptV1.MAX_BYTES);
        var decoded = BindingReceiptV1.decode(encoded);
        assertThat(decoded.steps()).singleElement().satisfies(step -> {
            assertThat(step.ordinal()).isEqualTo(17);
            assertThat(step.depth()).isEqualTo(3);
            assertThat(step.bindingId()).isEqualTo(LONG_NAME);
            assertThat(step.targetComponentId()).isEqualTo("target");
            assertThat(step.messageId()).containsExactly(failed.messageId());
            assertThat(step.eventsProduced()).isEmpty();
            assertThat(step.conditions()).containsExactlyElementsOf(CONDITIONS);
            assertThat(step.status()).isEqualTo("REJECTED");
            assertThat(step.code()).isEqualTo("EXPRESSION_DIVISION_BY_ZERO");
            assertThat(step.rawBody()).isTrue();
        });
    }

    /**
     * ADR-071 M4b: the receipt is an outcome-record body, so its cap is 16,384 bytes, and a rejected receipt's failed
     * step, compacted to drop only its event names, must fit it in the worst case: every name, the code, the rule
     * trace and the condition list at their bounds. The pinned size is the bound behind
     * {@link BindingReceiptV1#MAX_CONDITION_RECORDS}.
     */
    @Test
    void theWorstCaseCompactedFailedStepFitsTheOutcomeBodyCap() {
        assertThat(BindingReceiptV1.MAX_BYTES).isEqualTo(OutcomeKeys.MAX_BODY_BYTES);
        String code = "\u20ac".repeat(127); // 127 UTF-16 units, three UTF-8 bytes each
        var failed = new BindingReceiptV1.Step(256, 33, LONG_NAME, LONG_NAME, new byte[32], EVENTS, CONDITIONS,
                new BindingReceiptV1.RuleTrace(BindingIrV1.Limits.MAX_RULES_PER_COMPONENT - 1,
                        new BindingReceiptV1.RuleFailure("r".repeat(63), 7, "D".repeat(63),
                                BindingReceiptV1.RuleFailure.MAX_WRITE_INDEX)),
                "REJECTED", code, true);
        var trace = new ArrayList<>(List.of(failed));
        EventBindingWorkflow.compactFailureTrace(trace, 256);

        byte[] encoded = new BindingReceiptV1(new byte[32], Long.MAX_VALUE, false, 256, "RECEIPT_CAPACITY_EXCEEDED",
                trace).encode();
        // MAX_CONDITION_RECORDS conditions x 131 bytes + 916 bytes of envelope and step metadata: 14,016 bytes,
        // under the 16,384-byte outcome body cap, and the encoded receipt is a valid outcome-record body.
        assertThat(encoded).hasSize(916 + 131 * BindingReceiptV1.MAX_CONDITION_RECORDS).hasSize(14_016);
        assertThat(encoded.length).isLessThanOrEqualTo(OutcomeKeys.MAX_BODY_BYTES);
        assertThat(OutcomeRecordV1.decode(new OutcomeRecordV1(Long.MAX_VALUE, 0, BindingReceiptV1.OUTCOME_SOURCE,
                new byte[32], encoded).encode()).body()).isEqualTo(encoded);
        assertThat(BindingReceiptV1.decode(encoded).steps()).singleElement().satisfies(step -> {
            assertThat(step.conditions()).containsExactlyElementsOf(CONDITIONS);
            assertThat(step.code()).isEqualTo(code);
            assertThat(step.eventsProduced()).isEmpty();
        });
        // One more condition record would not be representable: a step holds at most MAX_CONDITION_RECORDS.
        assertThatThrownBy(() -> new BindingReceiptV1.Step(0, 0, null, "target", new byte[32], List.of(),
                Collections.nCopies(BindingReceiptV1.MAX_CONDITION_RECORDS + 1,
                        new BindingReceiptV1.Condition(LONG_NAME, 7)), "REJECTED", "X", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static BindingReceiptV1 receipt(List<BindingReceiptV1.Step> trace, int failedOrdinal) {
        return new BindingReceiptV1(new byte[32], 1, false, failedOrdinal, "RECEIPT_CAPACITY_EXCEEDED", trace);
    }
}
