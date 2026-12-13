package org.yanoproject.x.composite;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.composite.contracts.AggregateQueryLimitsV1;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-059 additions 13, 15 and 16 at the composite boundary. */
class CompositeOutcomesTest {
    private static final long YEAR = 365L * 86_400_000L;

    @Test
    void theLargestDeclaredRetentionWinsAndEmptyMeansNoOpinion() {
        Component forever = new Component("payments", "pay.v1", OptionalLong.of(OutcomeKeys.FOREVER), List.of());
        Component year = new Component("escrow", "escrow.v1", OptionalLong.of(YEAR), List.of());
        Component silent = new Component("registry", "reg.v1", OptionalLong.empty(), List.of());
        MemoryState state = new MemoryState();
        assertThat(machine(forever, year, silent).outcomeRetentionMs(state)).hasValue(OutcomeKeys.FOREVER);
        assertThat(machine(year, silent).outcomeRetentionMs(state)).hasValue(YEAR);
        assertThat(machine(silent).outcomeRetentionMs(state)).isEmpty();
    }

    /** Fable F-2: a composite as a component is refused when the composite is built. */
    @Test
    void aCompositeComponentIsRefusedAtConstruction() {
        CompositeStateMachine inner = machine(new Component("payments", "pay.v1", OptionalLong.empty(), List.of()));
        Component outer = new Component("nested", "nested.v1", OptionalLong.empty(), List.of());
        CompositeProfile profile = new CompositeProfile(1, "nesting-test", "1", List.of(outer.descriptor()),
                List.of(), List.of(), AggregateQueryLimitsV1.DEFAULT);
        assertThatThrownBy(() -> CompositeStateMachine.forTest(profile, List.of(inner), List.of(), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("composite component nested is itself a composite state machine")
                .hasMessageContaining("nesting composites is not supported");
    }

    @Test
    void componentOutcomesCarryTheComponentIdAsTheirSource() {
        Component payments = new Component("payments", "pay.v1", OptionalLong.empty(), List.of());
        Component escrow = new Component("escrow", "escrow.v1", OptionalLong.empty(), List.of());
        CompositeStateMachine machine = machine(payments, escrow);
        AppBlock block = block(message("escrow.v1", "e-1"), message("pay.v1", "p-1"));
        OutcomeBuffer buffer = new OutcomeBuffer(block.height());
        machine.apply(AppBlockExecutionContext.fromValidatedBlock(block).withOutcomes(buffer, machine.id()),
                new MemoryState(), AppEffectEmitter.rejecting("unused"));
        assertThat(buffer.records()).extracting(OutcomeRecordV1::source, record -> new String(record.lookupKey(),
                StandardCharsets.UTF_8)).containsExactly(
                Tuple.tuple("payments", "p-1"),
                Tuple.tuple("escrow", "e-1"));
    }

    @Test
    void disclosureRulesAreScopedToTheirComponent() {
        Component payments = new Component("payments", "pay.v1", OptionalLong.empty(),
                List.of(DisclosureRule.prefix("ap/claim/")));
        Component escrow = new Component("escrow", "escrow.v1", OptionalLong.empty(),
                List.of(DisclosureRule.prefix("ap/claim/")));
        assertThat(machine(payments, escrow).publicStatePrefixes()).containsExactlyInAnyOrder(
                DisclosureRule.prefix("ap/claim/").inComponent("payments"),
                DisclosureRule.prefix("ap/claim/").inComponent("escrow"));
        Component rogue = new Component("rogue", "rogue.v1", OptionalLong.empty(),
                List.of(DisclosureRule.prefix("x").inComponent("payments")));
        assertThatThrownBy(() -> machine(rogue).publicStatePrefixes()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void admissionSeesTheTipTimestampAndOnlyItsOwnNamespace() {
        Component payments = new Component("payments", "pay.v1", OptionalLong.empty(), List.of());
        MemoryState committed = new MemoryState();
        committed.put(CompositeStateKeys.componentKey("payments", bytes("seen")), bytes("payments"));
        committed.put(bytes("seen"), bytes("physical"));
        CompositeStateMachine machine = machine(payments);
        assertThat(machine.validateForBlock(message("pay.v1", "x"), new AdmissionContext(5, committed, 1_234))
                .isAccepted()).isTrue();
        assertThat(payments.admissions).containsExactly("5@1234:payments");
        // the legacy overload carries no tip timestamp
        machine.validateForBlock(message("pay.v1", "x"), 6, committed);
        assertThat(payments.admissions).last().isEqualTo("6@0:payments");
    }

    private static CompositeStateMachine machine(Component... components) {
        CompositeProfile profile = new CompositeProfile(1, "outcomes-test", "1",
                Arrays.stream(components).map(Component::descriptor).toList(), List.of(), List.of(),
                AggregateQueryLimitsV1.DEFAULT);
        return CompositeStateMachine.forTest(profile, Arrays.stream(components)
                .map(component -> (AppStateMachine) component).toList(), List.of(), 1);
    }

    private static AppMessage message(String topic, String body) {
        byte[] id = Arrays.copyOf(bytes(topic + body), 32);
        return AppMessage.builder().version(1).messageId(id).chainId("chain").topic(topic)
                .sender(new byte[32]).senderSeq(1).expiresAt(Long.MAX_VALUE)
                .body(bytes(body)).authScheme(0).authProof(new byte[64]).build();
    }

    private static AppBlock block(AppMessage... messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, "chain", 1, new byte[32], 0, new byte[]{3}, 4,
                new byte[32], new byte[32], List.of(messages), new byte[32], FinalityCert.empty());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Component implements TestCompositeMachine {
        private final ComponentDescriptor descriptor;
        private final OptionalLong retention;
        private final List<DisclosureRule> rules;
        private final List<String> admissions = new ArrayList<>();

        private Component(String id, String topic, OptionalLong retention, List<DisclosureRule> rules) {
            this.descriptor = new ComponentDescriptor(id, "1", "cfg", id + "-state-v1", 1, 0, List.of(topic),
                    List.of(), 0);
            this.retention = retention;
            this.rules = rules;
        }

        @Override public ComponentDescriptor descriptor() { return descriptor; }
        @Override public OptionalLong outcomeRetentionMs(AppStateReader committed) { return retention; }
        @Override public List<DisclosureRule> publicStatePrefixes() { return rules; }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            admissions.add(context.candidateHeight() + "@" + context.tipTimestampMs() + ":"
                    + context.committedState().get(bytes("seen")).map(String::new).orElse("-"));
            return AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state, AppEffectEmitter effects) {
            for (AppMessage message : execution.messages()) {
                execution.outcomes().emit(message.getBody(), message.getBody());
            }
        }
    }

    private static final class MemoryState implements AppStateWriter {
        private final Map<String, byte[]> values = new HashMap<>();

        @Override
        public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
        }

        @Override public byte[] stateRoot() { return new byte[32]; }
        @Override public void put(byte[] key, byte[] value) {
            values.put(HexFormat.of().formatHex(key), value.clone());
        }
        @Override public void delete(byte[] key) { values.remove(HexFormat.of().formatHex(key)); }
    }
}
