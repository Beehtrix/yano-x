package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-067 M1: real payments blocks through the production commit path (FxKernel, MPF) at
 * {@code execution.parallel.threads = 0} (per-key flush, no read-ahead) and {@code 8} (parallel flush and the
 * driver's read-ahead), compared at every height: state root, effects and probed leaves, across a restart and a
 * checkpoint restore. The blocks hold many transfers among a few dozen accounts, session payments up to and past
 * their limit, a duplicated intent, an overdraft, a payment to an account registered earlier in the same block and
 * one to an unregistered account, and a malformed intent.
 */
class AssetPaymentsParallelParityTest {
    static final long HARNESS_T0 = 1_700_000_000_000L; // StateMachineConformance block time base
    static final long NOT_AFTER = HARNESS_T0 + 100_000;
    static final int WALLETS = 24;
    static final int PER_BLOCK = 160;

    final List<TestWallet> wallets = new ArrayList<>();
    final TestWallet late = TestWallet.of(0x61);
    final TestWallet ghost = TestWallet.of(0x62);
    final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER, observerSettings());
    final SplittableRandom random = new SplittableRandom(67_01L);
    int nonce;

    static StateMachineConformance.CorpusMessage message(byte[] encoded) {
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC, encoded);
    }

    IntentEnvelopeV1 env(TestWallet wallet, String action, IntentEnvelopeV1.Authorizer who, byte[] body) {
        return envelope(wallet.accountId(), action, who, ++nonce, NOT_AFTER, body);
    }

    StateMachineConformance.CorpusMessage owner(TestWallet wallet, String action, byte[] body) {
        return message(PaymentsHarness.owner(wallet, env(wallet, action, new IntentEnvelopeV1.Owner(), body))
                .encode());
    }

    static byte[] transfer(AssetId asset, TestWallet to, long amount) {
        return new PaymentsBodies.Transfer(asset, to.accountId(), BigInteger.valueOf(amount)).encode();
    }

    /** {@code count} transfers between random distinct wallets, of ADA or USDM, some senders paying many times. */
    List<StateMachineConformance.CorpusMessage> transfers(int count) {
        List<StateMachineConformance.CorpusMessage> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int from = random.nextInt(4) == 0 ? 0 : random.nextInt(WALLETS);
            int to = (from + 1 + random.nextInt(WALLETS - 1)) % WALLETS;
            AssetId asset = random.nextBoolean() ? AssetId.ADA : USDM;
            out.add(owner(wallets.get(from), AssetPaymentsContract.TRANSFER,
                    transfer(asset, wallets.get(to), 1 + random.nextInt(9))));
        }
        return out;
    }

    List<StateMachineConformance.CorpusMessage> deposits() {
        List<L1BlockBytes.Tx> txs = new ArrayList<>();
        for (int i = 0; i < WALLETS; i++) {
            TestWallet wallet = wallets.get(i);
            byte[] datum = AssetPaymentsIngressConformanceTest.datum(wallet);
            txs.add(new L1BlockBytes.Tx(i + 1, List.of(
                    new L1BlockBytes.Output(AssetPaymentsIngressConformanceTest.address(ADA_ADDRESS), 50_000_000,
                            Map.of(), datum),
                    new L1BlockBytes.Output(AssetPaymentsIngressConformanceTest.address(USDM_ADDRESS), 1_500_000,
                            Map.of(USDM, 1_000L), datum))));
        }
        Block block = L1BlockBytes.parse(L1BlockBytes.block(500, 9_000, txs, List.of()));
        byte[] hash = HexFormat.of().parseHex(block.getHeader().getHeaderBody().getBlockHash());
        List<L1Observation> observations = new ArrayList<>(observer.observe(9_000, hash, block));
        observations.sort(L1Observation.CANONICAL_ORDER);
        assertThat(observations).hasSize(2 * WALLETS);
        return observations.stream().map(observation -> new StateMachineConformance.CorpusMessage(
                observation.topic(), observation.encode())).toList();
    }

    @Test
    void paymentsBlocksGiveTheSameRootsAtThreadsZeroAndEight() {
        for (int i = 0; i < WALLETS; i++) wallets.add(TestWallet.of(0x10 + i));
        TestWallet alice = wallets.getFirst();
        Map<Long, List<StateMachineConformance.CorpusMessage>> script = new LinkedHashMap<>();
        script.put(1L, OpenVaultFixture.ready(PaymentsHarness.settings(), wallets.stream().map(wallet -> owner(wallet,
                WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)).toList()));
        script.put(2L, deposits());

        byte[] sessionSeed = filled(32, 0x45);
        IntentEnvelopeV1 grant = env(alice, WalletAuthorizer.AUTHORIZE_SESSION, new IntentEnvelopeV1.Owner(),
                new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                        List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.valueOf(10), BigInteger.valueOf(15))),
                        List.of(), NOT_AFTER).encode());
        Hash32 grantId = intentId(grant);
        List<StateMachineConformance.CorpusMessage> third = new ArrayList<>();
        third.add(message(PaymentsHarness.owner(alice, grant).encode()));
        third.addAll(transfers(60));
        script.put(3L, third);

        List<StateMachineConformance.CorpusMessage> fourth = new ArrayList<>(transfers(70));
        StateMachineConformance.CorpusMessage duplicated = owner(wallets.get(3), AssetPaymentsContract.TRANSFER,
                transfer(USDM, wallets.get(4), 2));
        fourth.add(duplicated);
        fourth.add(duplicated);
        for (int i = 0; i < 3; i++) { // 6, 7 and 8 against a cumulative 15: the third is over the limit
            fourth.add(message(session(sessionSeed, env(alice, AssetPaymentsContract.TRANSFER,
                    new IntentEnvelopeV1.Session(grantId), transfer(USDM, wallets.get(5 + i), 6 + i))).encode()));
        }
        fourth.add(owner(wallets.get(6), AssetPaymentsContract.TRANSFER, transfer(USDM, wallets.get(7), 5_000)));
        fourth.add(owner(late, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
        fourth.add(owner(wallets.get(8), AssetPaymentsContract.TRANSFER, transfer(USDM, late, 11)));
        fourth.add(owner(wallets.get(9), AssetPaymentsContract.TRANSFER, transfer(AssetId.ADA, late, 13)));
        fourth.add(owner(wallets.get(10), AssetPaymentsContract.TRANSFER, transfer(USDM, ghost, 1)));
        fourth.add(new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC, new byte[] {9}));
        fourth.addAll(transfers(60));
        script.put(4L, fourth);

        List<StateMachineConformance.CorpusMessage> fifth = new ArrayList<>(transfers(80));
        fifth.add(owner(late, AssetPaymentsContract.TRANSFER, transfer(USDM, wallets.get(11), 4)));
        fifth.addAll(transfers(70));
        script.put(5L, fifth);
        script.put(6L, transfers(PER_BLOCK));
        script.put(7L, transfers(PER_BLOCK));

        AssetAccounts keys = PaymentsHarness.KEYS;
        StateMachineConformance.Builder builder = StateMachineConformance.builder(
                        new AssetPaymentsIngressConformanceTest.StableChainProvider())
                .chainId(CHAIN)
                .settings(PaymentsHarness.settings())
                .blocks(8)
                .messagesPerBlock(PER_BLOCK + OpenVaultFixture.READY_MESSAGES)
                .runs(4)
                .parallelThreads(0, 8)
                .restartAtHeight(4)
                .snapshotAtHeight(5)
                .messageGenerator((height, index, random) -> {
                    List<StateMachineConformance.CorpusMessage> planned = script.getOrDefault(height, List.of());
                    return index < planned.size() ? planned.get(index)
                            : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                });
        for (int i = 0; i < 12; i++) {
            builder.stateProbe("w" + i + ".usdm", keys.exitLeafKey(USDM_VAULT, wallets.get(i).accountId()));
            builder.stateProbe("w" + i + ".ada", keys.exitLeafKey(ADA_VAULT, wallets.get(i).accountId()));
        }
        builder.stateProbe("late.usdm", keys.exitLeafKey(USDM_VAULT, late.accountId()));
        builder.stateProbe("late.ada", keys.exitLeafKey(ADA_VAULT, late.accountId()));
        builder.stateProbe("ghost.usdm", keys.exitLeafKey(USDM_VAULT, ghost.accountId()));
        builder.stateProbe("usage", AssetPaymentsContract.usageKey(grantId, USDM_VAULT));
        builder.stateProbe("window", PaymentsHarness.INTENT_WINDOW.metaKey());

        StateMachineConformance.Result result = builder.run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        assertThat(result.outcomesPerRun()).hasSize(5); // runs at 0, 8, 0, 8 (restart) and a checkpoint restore
        Map<String, String> last = result.outcomesPerRun().getFirst().get(8L).stateValues();
        assertThat(leaf(last, "late.usdm").amount()).isEqualTo(BigInteger.valueOf(7)); // 11 in, 4 out
        assertThat(leaf(last, "late.ada").amount()).isEqualTo(BigInteger.valueOf(13));
        assertThat(last.get("ghost.usdm")).isEqualTo("<absent>");
        // 6 + 7 fit the cumulative 15; 8 more does not.
        assertThat(PaymentsRecords.decodeAmount(HexFormat.of().parseHex(last.get("usage"))))
                .isEqualTo(BigInteger.valueOf(13));
    }

    static ExitLeafV1 leaf(Map<String, String> values, String name) {
        return ExitLeafV1.decode(HexFormat.of().parseHex(values.get(name)));
    }
}
