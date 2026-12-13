package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRootV1;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-066 D7 (r16), ADR-059 r28: the receipts-as-outcomes comparison, beside I63 (which stays the historical gate of
 * the kernel extraction). {@link PaymentsHarness} already runs every standalone block on the frozen reference and
 * requires the receipts it wrote into state to equal the emitted outcome records, with state (apart from
 * {@code ap/receipt/}) and effects unchanged. This class adds what that harness cannot see: standalone against
 * composite, the outcome-root leaves the real runtime commits, and the retention both declare.
 */
class AssetPaymentsOutcomeParityTest {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    static final long EXPIRY = T0 + 600_000;
    static final long DAY = 86_400_000L;

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final AssetPaymentsStateMachineTest deposits = new AssetPaymentsStateMachineTest();
    int nonce = 40_000;

    IntentEnvelopeV1 env(TestWallet wallet, String action, byte[] body) {
        return envelope(wallet.accountId(), action, OWNER, ++nonce, EXPIRY, body);
    }

    record Run(List<OutcomeRecordV1> outcomes, Map<String, byte[]> state) { }

    /**
     * The same blocks, at the same heights and timestamps, standalone and as a composite's payments component: two
     * registrations, a deposit, then an accepted transfer beside one refused for its balance.
     */
    List<List<PaymentsMessageV1>> scenario() {
        if (scenario == null) scenario = signScenario();
        return scenario;
    }

    private List<List<PaymentsMessageV1>> scenario;

    private List<List<PaymentsMessageV1>> signScenario() {
        IntentEnvelopeV1 registerAlice = env(alice, WalletAuthorizer.REGISTER_ACCOUNT,
                org.yanoproject.x.assetpayments.contracts.PaymentsBodies.REGISTER_ACCOUNT);
        IntentEnvelopeV1 registerBob = env(bob, WalletAuthorizer.REGISTER_ACCOUNT,
                org.yanoproject.x.assetpayments.contracts.PaymentsBodies.REGISTER_ACCOUNT);
        IntentEnvelopeV1 pay = env(alice, AssetPaymentsContract.TRANSFER,
                AssetPaymentsStateMachineTest.transferBody(USDM, bob, 25));
        IntentEnvelopeV1 overdraw = env(bob, AssetPaymentsContract.TRANSFER,
                AssetPaymentsStateMachineTest.transferBody(USDM, alice, 1_000));
        return List.of(List.of(owner(alice, registerAlice), owner(bob, registerBob)), List.of(),
                List.of(owner(alice, pay), owner(bob, overdraw)));
    }

    Run standalone(Map<String, String> settings) {
        PaymentsHarness ledger = new PaymentsHarness(settings);
        List<List<PaymentsMessageV1>> blocks = scenario();
        for (int index = 0; index < blocks.size(); index++) {
            long time = T0 + (index + 1) * 1_000L;
            if (index == 1) {
                ledger.block(time, deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 100))));
            } else {
                ledger.block(time, blocks.get(index).stream().map(PaymentsHarness::intent)
                        .toArray(PaymentsHarness.Message[]::new));
            }
        }
        return new Run(ledger.outcomes, new LinkedHashMap<>(ledger.state));
    }

    Run composite(Map<String, String> settings, AssetPaymentsCompositeTest.Composite chain) {
        List<List<PaymentsMessageV1>> blocks = scenario();
        for (int index = 0; index < blocks.size(); index++) {
            if (index == 1) {
                chain.block(chain.l1(deposits.l1(output(USDM_ADDRESS, alice, lovelace(1_500_000),
                        token(USDM, 100)))));
            } else {
                chain.block(blocks.get(index).stream().map(chain::intent)
                        .toArray(com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage[]::new));
            }
        }
        return new Run(chain.outcomes, new LinkedHashMap<>(chain.state));
    }

    static AssetPaymentsCompositeTest.Composite compositeChain(Map<String, String> settings) {
        AssetPaymentsCompositeTest test = new AssetPaymentsCompositeTest();
        return test.new Composite(settings, AssetPaymentsCompositeTest.l1Document(settings,
                List.of("~l1/" + OBSERVER), AssetPaymentsKernel.DEPOSIT_RECORDED, "depositId", "amount", "account"));
    }

    @Test
    void standaloneAndCompositeEmitTheSameReceiptBodiesForAcceptedIntents() {
        Map<String, String> settings = AssetPaymentsCompositeTest.chainSettings();
        Run standalone = standalone(settings);
        Run composite = composite(settings, compositeChain(settings));
        // Standalone: three accepted receipts and the overdraft's REJECTED one. Composite: the refused intent rejects
        // its cascade and leaves no receipt (ADR-066 D7: the binding receipt is the record).
        assertThat(standalone.outcomes()).extracting(OutcomeRecordV1::source).containsOnly("asset-payments");
        assertThat(composite.outcomes()).extracting(OutcomeRecordV1::source).containsOnly("payments");
        List<OutcomeRecordV1> accepted = new ArrayList<>();
        for (OutcomeRecordV1 record : standalone.outcomes()) {
            PaymentsRecords.ReceiptV1 receipt = PaymentsRecords.ReceiptV1.decode(record.body());
            if (receipt.outcome() == PaymentsRecords.Outcome.ACCEPTED) accepted.add(record);
        }
        assertThat(standalone.outcomes()).hasSize(4);
        assertThat(accepted).hasSize(3);
        assertThat(composite.outcomes()).hasSize(3);
        for (int i = 0; i < accepted.size(); i++) {
            OutcomeRecordV1 expected = accepted.get(i);
            OutcomeRecordV1 actual = composite.outcomes().get(i);
            assertThat(actual.lookupKey()).isEqualTo(expected.lookupKey());
            assertThat(actual.body()).isEqualTo(expected.body());
            assertThat(actual.height()).isEqualTo(expected.height());
        }
        // Ordinals are per block and per source, in emission order (D8 allows other orders across sources).
        assertThat(composite.outcomes()).extracting(OutcomeRecordV1::ordinal).containsExactly(0, 1, 0);
        // Neither state holds a receipt key.
        String legacy = HexFormat.of().formatHex("ap/receipt/".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertThat(standalone.state().keySet()).noneMatch(key -> key.startsWith(legacy));
        assertThat(composite.state().keySet()).noneMatch(key -> key.contains(legacy));
    }

    @Test
    void retentionIsDeclaredAlikeAndTheCompositeFollowsItsOnlyDeclaringComponent() {
        for (String retention : List.of("forever", "365")) {
            Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsCompositeTest.chainSettings());
            settings.put("machines.asset-payments.receipts.retention", retention);
            PaymentsHarness standalone = new PaymentsHarness(settings);
            AssetPaymentsCompositeTest.Composite chain = compositeChain(settings);
            long expected = retention.equals("forever") ? OutcomeKeys.FOREVER : 365 * DAY;
            assertThat(standalone.machine.outcomeRetentionMs(standalone.writer())).hasValue(expected);
            // The registry and holder components declare nothing, so the payments value is the composite's: the
            // framework prunes the same leaves at the same block timestamps on both chains.
            assertThat(chain.machine.outcomeRetentionMs(chain.writer())).hasValue(expected);
        }
    }

    /**
     * The real runtime (FxBlockApplier and the outcome step, MPF) on the I55 scenario: a {@code ~ox/root/<h>} leaf
     * exactly for the blocks that emitted receipts, holding their count and block time, and no {@code ap/receipt/}
     * key at any height.
     */
    @Test
    void theRuntimeCommitsAnOutcomeRootExactlyForBlocksWithReceipts() {
        AssetPaymentsNoOpenVaultCompatibilityTest scenario = new AssetPaymentsNoOpenVaultCompatibilityTest();
        Map<Long, List<StateMachineConformance.CorpusMessage>> script = scenario.scenario();
        StateMachineConformance.Builder builder = StateMachineConformance
                .builder(new AssetPaymentsIngressConformanceTest.StableChainProvider())
                .chainId(CHAIN).settings(PaymentsHarness.settings()).blocks(6).messagesPerBlock(4).runs(2)
                .messageGenerator((height, index, random) -> {
                    List<StateMachineConformance.CorpusMessage> planned = script.getOrDefault(height, List.of());
                    return index < planned.size() ? planned.get(index)
                            : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                });
        for (long height = 1; height <= 6; height++) builder.stateProbe("root-" + height, OutcomeKeys.rootKey(height));
        builder.stateProbe("queue-meta", OutcomeKeys.queueMetaKey());
        List<Hash32> intents = new ArrayList<>();
        for (List<StateMachineConformance.CorpusMessage> messages : script.values()) {
            for (StateMachineConformance.CorpusMessage message : messages) {
                if (!message.topic().equals(AssetPaymentsContract.INTENT_TOPIC)) continue;
                intents.add(intentId(message.body()));
            }
        }
        for (int i = 0; i < intents.size(); i++) {
            builder.stateProbe("receipt-" + i, AssetPaymentsContract.receiptKey(intents.get(i)));
        }
        StateMachineConformance.Result result = builder.run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        Map<String, String> finalValues = result.outcomesPerRun().getFirst().get(6L).stateValues();
        // Heights 1 (two registrations), 3 (two transfers) and 4 (the rotation) emitted receipts; 2, 5 and 6 did not.
        Map<Long, Integer> counts = Map.of(1L, 2, 3L, 2, 4L, 1);
        for (long height = 1; height <= 6; height++) {
            String value = finalValues.get("root-" + height);
            if (!counts.containsKey(height)) {
                assertThat(value).as("height %d", height).isEqualTo("<absent>");
                continue;
            }
            OutcomeRootV1 root = OutcomeRootV1.decode(HexFormat.of().parseHex(value));
            assertThat(root.count()).as("height %d", height).isEqualTo(counts.get(height));
            assertThat(root.blockTimeMs()).isEqualTo(1_700_000_000_000L + height * 1_000);
        }
        finalValues.forEach((name, value) -> {
            if (name.startsWith("receipt-")) assertThat(value).as(name).isEqualTo("<absent>");
        });
        assertThat(intents).hasSize(5);
        // Under forever there is no expiry queue.
        assertThat(finalValues).containsEntry("queue-meta", "<absent>");
    }

    private static Hash32 intentId(byte[] body) {
        PaymentsMessageV1 message = PaymentsMessageV1.decode(body);
        byte[] envelope = switch (message) {
            case PaymentsMessageV1.Owner owner ->
                    org.yanoproject.x.walletauth.CoseSign1Verifier.unverifiedPayload(owner.coseSign1());
            case PaymentsMessageV1.Session session -> session.envelope();
            case PaymentsMessageV1.Rotation rotation ->
                    org.yanoproject.x.walletauth.CoseSign1Verifier.unverifiedPayload(rotation.currentSign1());
        };
        return org.yanoproject.x.assets.contracts.GatewayIds.intentId(envelope);
    }
}
