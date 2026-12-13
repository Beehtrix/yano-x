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
 * has its own root, and {@code receipts.retention} is no longer a digest field; at ADR-071 M3a, which
 * commits {@code max-ttl-seconds} in the consensus profile at genesis; the roots at ADR-071 M5, where intents are
 * recorded in the replay window ({@code ap/rw/intents/}) instead of {@code ap/used/} and its queue (the settings
 * digest is unchanged); at the gateway readiness gates, which every chain configures: the readiness observers join
 * the digest and the first block carries the readiness facts; and the roots at ADR-073 D9, which commits the sequencer
 * mode and the fixed proposer in the consensus profile marker. They are the settings
 * digest of the shared test genesis, and the authenticated state root (FxKernel, MPF) after every height of a scenario
 * of deposits, junk outputs, transfers, an owner rotation and a rescan. Any new key, record or digest field written
 * by a chain without an open vault changes one of them.
 */
class AssetPaymentsNoOpenVaultCompatibilityTest {
    static final long HARNESS_T0 = 1_700_000_000_000L;
    static final long NOT_AFTER = HARNESS_T0 + 100_000;

    /** {@code AssetPaymentsSettings.digest()} of {@link PaymentsHarness#settings()} (the readiness gates on ADR-071 M5). */
    static final String DIGEST = "ffdc1fd261b071256bd8c3b500994daeb98284d273e19d8b4711f6c3bd48f564";
    /** The state root after heights 1-6 of {@link #scenario} (the readiness gates on ADR-071 M5, ADR-073 D9). */
    static final List<String> ROOTS = List.of(
            "074af58edc223ad3a4c256b08f82e346727704505f631519914d89971d4f7b5b",
            "2d8f602114142b5a7c244aa676605f0d62634be984f3f1857cdf29eef82bdcb0",
            "a2275780d9a14fde78b3b2a6e657d54daf71bef8114899de015562de52d65768",
            "3c41ea837a349b503f6ce28172724656913fdac7fa2a7bcd7781f84b80e60cf1",
            "49d6f0a04488eabebab9fd47ca74c919d654aeb0f6d9b9a776ca4cbb7e819f1d",
            "52131752b47254cc29d7e80bbb59fd636318ab06f4d716114213f8cb019bcb20");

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
                .messagesPerBlock(4 + OpenVaultFixture.READY_MESSAGES)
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
        script.put(1L, OpenVaultFixture.ready(PaymentsHarness.settings(), List.of(owner(alice,
                WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT),
                owner(bob, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT))));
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
