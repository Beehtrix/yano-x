package org.yanoproject.x.devtools;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.bindings.EventBindingWorkflow;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcomeCommitment;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dry-run reports every binding receipt the block emitted (ADR-071 D2), in emission order, under its outcome lookup
 * key: a fixture message's id, or the derived source id of a drained after-commit event (ADR-066 D8). A fixture
 * message on a topic its component owns reaches that component directly and has no receipt: it is reported as
 * {@code not-routed}.
 */
class BindingDryRunReceiptsTest {
    private static final String CHAIN = "dry-run-owned";
    private static final String ROUTED = "11".repeat(32);
    private static final String OWNED = "22".repeat(32);
    private static final String AFTER = HexFormat.of().formatHex(EventBindingWorkflow.afterSourceId("records", 7));

    @Test
    void anOwnedTopicMessageIsReportedAsNotRoutedWithoutAReceipt() {
        var fixture = new BindingDryRun.Fixture(1, 100, "00".repeat(32), 0, List.of(), List.of(
                message(ROUTED, "records.v1", 1), message(OWNED, "vault.deposits", 2)));

        var result = BindingDryRun.execute(new BindingsForRecordsOnly(), context(), fixture);

        assertThat(result.dispositions()).containsExactly("executed", "not-routed");
        assertThat(result.receipts()).extracting(receipt -> receipt.get("messageIdHex")).containsExactly(AFTER, ROUTED);
        Map<String, Object> report = BindingCli.rehearsalReport(fixture, result, "00".repeat(32));
        @SuppressWarnings("unchecked")
        var messages = (List<Map<String, Object>>) report.get("messages");
        assertThat(messages.get(0)).containsEntry("disposition", "executed");
        assertThat(messages.get(0).get("receiptHex")).isEqualTo(result.receipts().get(1).get("receiptHex"));
        assertThat(messages.get(1)).containsEntry("disposition", "not-routed").containsEntry("receiptHex", null)
                .containsEntry("receipt", null).containsEntry("topic", "vault.deposits");
        @SuppressWarnings("unchecked")
        var after = (List<Map<String, Object>>) report.get("afterCommitReceipts");
        assertThat(after).singleElement().satisfies(entry -> assertThat(entry)
                .containsEntry("lookupKeyHex", AFTER)
                .containsEntry("receiptHex", result.receipts().get(0).get("receiptHex")));
    }

    @Test
    void anEmptyBlockThatDrainsAQueueReportsItsReceipts() {
        var fixture = new BindingDryRun.Fixture(2, 200, "00".repeat(32), 0, List.of(), List.of());

        var result = BindingDryRun.execute(new BindingsForRecordsOnly(), context(), fixture);

        assertThat(result.dispositions()).isEmpty();
        assertThat(result.receipts()).singleElement()
                .satisfies(receipt -> assertThat(receipt.get("messageIdHex")).isEqualTo(AFTER));
        Map<String, Object> report = BindingCli.rehearsalReport(fixture, result, "00".repeat(32));
        assertThat((List<?>) report.get("messages")).isEmpty();
        assertThat((List<?>) report.get("afterCommitReceipts")).hasSize(1);
    }

    private static BindingDryRun.Message message(String id, String topic, long sequence) {
        return new BindingDryRun.Message(id, "33".repeat(32), sequence, 0, topic, "01", null);
    }

    private static BindingCatalogSession.ContextInput context() {
        var consensus = new AppChainConsensusProfile(2, 65536, 100, 1048576, 1, 1,
                AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS, false, false, 0, 0, 0, 0,
                FinalityGate.APP_FINAL, EffectOutcomeCommitment.PER_EFFECT, false, List.of());
        return new BindingCatalogSession.ContextInput(CHAIN,
                StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, new byte[32]).settings(), consensus,
                new AppChainMembershipEpoch(0, List.of("44".repeat(32)), 1));
    }

    /**
     * Drains one after-commit event first, then emits a binding receipt for {@code records.v1} messages only, as a
     * composite does for an owned topic.
     */
    private static final class BindingsForRecordsOnly implements AppStateMachine {
        @Override public String id() {
            return "composite";
        }

        @Override public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            emit(context, HexFormat.of().parseHex(AFTER));
            for (var message : context.messages()) {
                if (message.getTopic().equals("records.v1")) emit(context, message.getMessageId());
            }
        }

        private static void emit(AppBlockExecutionContext context, byte[] sourceId) {
            var step = new BindingReceiptV1.Step(0, 0, null, "records", sourceId, List.of(),
                    List.of(), BindingReceiptV1.RuleTrace.NONE, "PLANNED", "", false);
            byte[] receipt = new BindingReceiptV1(sourceId, context.block().height(), true, null, "",
                    List.of(step)).encode();
            context.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(sourceId, receipt);
        }
    }
}
