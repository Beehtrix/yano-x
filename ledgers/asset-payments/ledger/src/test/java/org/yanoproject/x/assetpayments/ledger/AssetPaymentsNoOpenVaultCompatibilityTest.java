package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.yaci.core.model.Block;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-065 I55: a chain without an open vault is byte for byte the chain it was before the open vault existed. The
 * values were first pinned before ADR-065 (commit {@code 48e7f963}), re-pinned at ADR-059 r28 (the settings digest
 * always carries the data-availability settings, defaults included, and receipts are outcome records instead of
 * {@code ap/receipt/} leaves), and re-pinned at ADR-071 M1: every block writes its permanent entry, so every height
 * has its own root, and {@code receipts.retention} is no longer a digest field. They are the settings
 * digest of the shared test genesis, and the authenticated state root (FxKernel, MPF) after every height of a scenario
 * of deposits, junk outputs, transfers, an owner rotation and a rescan. Any new key, record or digest field written
 * by a chain without an open vault changes one of them.
 */
class AssetPaymentsNoOpenVaultCompatibilityTest {
    static final long HARNESS_T0 = 1_700_000_000_000L;
    static final long NOT_AFTER = HARNESS_T0 + 100_000;

    /** {@code AssetPaymentsSettings.digest()} of {@link PaymentsHarness#settings()} (ADR-071 M1). */
    static final String DIGEST = "dda63da9c80e9777d4237c8473c0362027d25c129c12eb709c517a717cd5f0ed";
    /** The state root after heights 1-6 of {@link #scenario} (ADR-071 M1). */
    static final List<String> ROOTS = List.of(
            "276a18ca7ad66e9ec6e8a9471473f718a73c7ea1e7f137ff054058b67a119b78",
            "a8d2c86be9f9d085bc7c729c92afb87f12ad602afc4b380086c8b5e6dc44c29f",
            "6bb252d8f6bccba48572621885c680d279cc1d9a427de6960cf33b92b4afe3a6",
            "be0de87d76ae0c66acde13282d4b66a54106b7b3f7709f31a12a3b81efff05a4",
            "56f33a3d89fb5c255097a3efed1a87c1ea6f3545032e64217303ce9adc008847",
            "911cc4a8b2eb196da8c2925217d1bdc3f189d35e9fe733734cfb87184e6ef35b");

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet aliceNext = TestWallet.of(3);
    final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER, observerSettings());
    int nonce;

    @Test
    void settingsDigestIsUnchanged() {
        String digest = AssetPaymentsSettings.parse(CHAIN, PaymentsHarness.settings()).digest().hex();
        assertThat(digest).isEqualTo(DIGEST);
    }

    @Test
    void stateRootsAreUnchanged() {
        Map<Long, List<StateMachineConformance.CorpusMessage>> script = scenario();
        StateMachineConformance.Result result = StateMachineConformance
                .builder(new AssetPaymentsIngressConformanceTest.StableChainProvider())
                .chainId(CHAIN)
                .settings(PaymentsHarness.settings())
                .blocks(6)
                .messagesPerBlock(4)
                .runs(2)
                .restartAtHeight(3)
                .messageGenerator((height, index, random) -> {
                    List<StateMachineConformance.CorpusMessage> planned = script.getOrDefault(height, List.of());
                    return index < planned.size() ? planned.get(index)
                            : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                })
                .run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        List<String> roots = new ArrayList<>();
        for (long height = 1; height <= 6; height++) roots.add(result.outcomesPerRun().getFirst().get(height).root());
        assertThat(roots).isEqualTo(ROOTS);
    }

    Map<Long, List<StateMachineConformance.CorpusMessage>> scenario() {
        List<L1Observation> first = observe(500, 9_000, List.of(
                new L1BlockBytes.Tx(1, List.of(
                        new L1BlockBytes.Output(address(ADA_ADDRESS), 10_000_000, Map.of(), datum(alice)),
                        new L1BlockBytes.Output(address(USDM_ADDRESS), 1_500_000, Map.of(USDM, 100L), datum(alice)),
                        new L1BlockBytes.Output(address(EURC_ADDRESS), 1_400_000, Map.of(EURC, 42L), datum(bob)))),
                new L1BlockBytes.Tx(2, List.of(
                        new L1BlockBytes.Output(address(USDM_ADDRESS), 1_500_000, Map.of(USDM, 7L, EURC, 7L),
                                datum(alice)),
                        new L1BlockBytes.Output(address(EURC_ADDRESS), 5_000_000, Map.of(),
                                HexFormat.of().parseHex("d87b80"))))),
                List.of());
        Map<Long, List<StateMachineConformance.CorpusMessage>> script = new LinkedHashMap<>();
        script.put(1L, List.of(owner(alice, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT),
                owner(bob, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)));
        script.put(2L, first.stream().map(AssetPaymentsIngressConformanceTest::l1).toList());
        script.put(3L, List.of(owner(alice, AssetPaymentsContract.TRANSFER, transfer(USDM, bob, 30)),
                owner(bob, AssetPaymentsContract.TRANSFER, transfer(EURC, alice, 2))));
        IntentEnvelopeV1 rotate = envelope(alice.accountId(), WalletAuthorizer.ROTATE_OWNER,
                new IntentEnvelopeV1.Owner(), ++nonce, NOT_AFTER,
                WalletAuthorizer.rotationBody(aliceNext.credential()));
        script.put(4L, List.of(new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                rotation(alice, aliceNext, rotate).encode())));
        script.put(5L, first.stream().map(AssetPaymentsIngressConformanceTest::l1).toList());
        script.put(6L, List.of(new StateMachineConformance.CorpusMessage("noop",
                "idle".getBytes(StandardCharsets.US_ASCII))));
        return script;
    }

    List<L1Observation> observe(long blockNumber, long slot, List<L1BlockBytes.Tx> txs, List<Integer> invalid) {
        Block block = L1BlockBytes.parse(L1BlockBytes.block(blockNumber, slot, txs, invalid));
        byte[] hash = HexFormat.of().parseHex(block.getHeader().getHeaderBody().getBlockHash());
        List<L1Observation> observations = new ArrayList<>(observer.observe(slot, hash, block));
        observations.sort(L1Observation.CANONICAL_ORDER);
        return observations;
    }

    StateMachineConformance.CorpusMessage owner(TestWallet wallet, String action, byte[] body) {
        IntentEnvelopeV1 envelope = envelope(wallet.accountId(), action, new IntentEnvelopeV1.Owner(), ++nonce,
                NOT_AFTER, body);
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                PaymentsHarness.owner(wallet, envelope).encode());
    }

    static byte[] datum(TestWallet beneficiary) {
        return new DepositDatumV1(beneficiary.accountId(), beneficiary.address(), beneficiary.keyHash()).encode();
    }

    static byte[] address(String bech32) {
        return new Address(bech32).getBytes();
    }

    static byte[] transfer(AssetId asset, TestWallet to, long amount) {
        return new PaymentsBodies.Transfer(asset, to.accountId(), BigInteger.valueOf(amount)).encode();
    }
}
