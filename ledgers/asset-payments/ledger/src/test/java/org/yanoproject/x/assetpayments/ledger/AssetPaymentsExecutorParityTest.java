package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;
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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-067 V2: real payments blocks through the production commit path (FxKernel, MPF) with
 * {@code execution.parallel.mode} {@code off} at {@code threads = 0} and {@code on} at 2, 4 and 8 threads, compared at
 * every height (state root, which commits the block's receipts as its outcome root; effects; probed leaves; the
 * ADR-076 write-record digest), across a
 * restart, for several seeds. The generators are those of ADR-067 §11 V2: distinct senders; a merchant receiving 10%,
 * 40% and 90% of the payments; long chains from one sender; duplicated intents; a registration followed by payments
 * to the new account; session grants up to and past their limits; a session revocation and owner rotations; a
 * transfer that creates a leaf followed by its owner's rotation; withdrawals; balance refusals; malformed and
 * unauthenticated bodies; governance barriers in mid-block; foreign topics inside runs. The node-local diagnostics of
 * every run equal the serial run's, {@code shadow} included.
 */
class AssetPaymentsExecutorParityTest {
    static final long HARNESS_T0 = 1_700_000_000_000L; // StateMachineConformance block time base
    static final long NOT_AFTER = HARNESS_T0 + 100_000;
    static final int WALLETS = 48;
    static final int PER_BLOCK = 200;
    static final int BLOCKS = 14;

    /** A provider that keeps every machine it creates, in creation order. */
    static final class Recording implements AppStateMachineProvider {
        private final AppStateMachineProvider delegate = new AssetPaymentsIngressConformanceTest.StableChainProvider();
        final List<AssetPaymentsStateMachine> created = new CopyOnWriteArrayList<>();

        @Override public String id() { return delegate.id(); }
        @Override public AppStateMachine create() { return delegate.create(); }

        @Override
        public AppStateMachine create(AppStateMachineContext context) {
            AssetPaymentsStateMachine machine = (AssetPaymentsStateMachine) delegate.create(context);
            created.add(machine);
            return machine;
        }
    }

    /** One seed's corpus: the blocks' messages and the probes. */
    static final class Corpus {
        final SplittableRandom random;
        final List<TestWallet> wallets = new ArrayList<>();
        final TestWallet merchant;
        final TestWallet late = TestWallet.of(0x61);
        final TestWallet ghost = TestWallet.of(0x62);
        final TestWallet fresh = TestWallet.of(0x63);
        final TestWallet rotated = TestWallet.of(0x64);
        final TestWallet nextOwner = TestWallet.of(0x65);
        final TestWallet nextFresh = TestWallet.of(0x66);
        final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER, observerSettings());
        final Map<Long, List<StateMachineConformance.CorpusMessage>> script = new LinkedHashMap<>();
        final byte[] sessionSeed = filled(32, 0x45);
        Hash32 grantId;
        int nonce;
        long governed;

        /** The conformance seed the corpus is run at, which decides the runner's member (the anchor's). */
        final long seed;

        Corpus(long seed) {
            this.seed = seed;
            random = new SplittableRandom(seed);
            for (int i = 0; i < WALLETS; i++) wallets.add(TestWallet.of(0x10 + i));
            merchant = wallets.getFirst();
            build();
        }

        IntentEnvelopeV1 env(TestWallet wallet, String action, IntentEnvelopeV1.Authorizer who, byte[] body) {
            return envelope(wallet.accountId(), action, who, ++nonce, NOT_AFTER, body);
        }

        StateMachineConformance.CorpusMessage message(byte[] encoded) {
            return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC, encoded);
        }

        StateMachineConformance.CorpusMessage owner(TestWallet wallet, String action, byte[] body) {
            return message(PaymentsHarness.owner(wallet, env(wallet, action, new IntentEnvelopeV1.Owner(), body))
                    .encode());
        }

        StateMachineConformance.CorpusMessage pay(TestWallet from, TestWallet to, AssetId asset, long amount) {
            return owner(from, AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(asset, to.accountId(), BigInteger.valueOf(amount)).encode());
        }

        StateMachineConformance.CorpusMessage session(TestWallet to, long amount) {
            return message(PaymentsHarness.session(sessionSeed, env(wallets.get(1), AssetPaymentsContract.TRANSFER,
                    new IntentEnvelopeV1.Session(grantId), new PaymentsBodies.Transfer(USDM, to.accountId(),
                            BigInteger.valueOf(amount)).encode())).encode());
        }

        StateMachineConformance.CorpusMessage governance(PaymentsGovernanceV1.Action action) {
            return new StateMachineConformance.CorpusMessage(PaymentsGovernanceV1.TOPIC,
                    new PaymentsGovernanceV1.Command(governed++, action).encode());
        }

        TestWallet other(TestWallet not) {
            TestWallet pick;
            do {
                pick = wallets.get(random.nextInt(WALLETS));
            } while (pick == not);
            return pick;
        }

        /** {@code count} payments among the wallets, {@code merchantShare} percent of them to the merchant. */
        List<StateMachineConformance.CorpusMessage> payments(int count, int merchantShare) {
            List<StateMachineConformance.CorpusMessage> out = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                TestWallet from = wallets.get(1 + random.nextInt(WALLETS - 1));
                TestWallet to = random.nextInt(100) < merchantShare ? merchant : other(from);
                out.add(pay(from, to, random.nextBoolean() ? AssetId.ADA : USDM, 1 + random.nextInt(9)));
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
                        new L1BlockBytes.Output(AssetPaymentsIngressConformanceTest.address(USDM_ADDRESS),
                                1_500_000, Map.of(USDM, 1_000L), datum))));
            }
            Block block = L1BlockBytes.parse(L1BlockBytes.block(500, 9_000, txs, List.of()));
            byte[] hash = HexFormat.of().parseHex(block.getHeader().getHeaderBody().getBlockHash());
            List<L1Observation> observations = new ArrayList<>(observer.observe(9_000, hash, block));
            observations.sort(L1Observation.CANONICAL_ORDER);
            return observations.stream().map(observation -> new StateMachineConformance.CorpusMessage(
                    observation.topic(), observation.encode())).toList();
        }

        private void build() {
            List<StateMachineConformance.CorpusMessage> first = new ArrayList<>();
            wallets.forEach(wallet -> first.add(owner(wallet, WalletAuthorizer.REGISTER_ACCOUNT,
                    PaymentsBodies.REGISTER_ACCOUNT)));
            first.add(owner(fresh, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
            first.add(owner(rotated, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
            script.put(1L, OpenVaultFixture.ready(settings(), first, seed));
            script.put(2L, deposits());

            // 3: distinct senders, each paying once; the session grant and a transfer to the rotating account.
            IntentEnvelopeV1 grant = env(wallets.get(1), WalletAuthorizer.AUTHORIZE_SESSION,
                    new IntentEnvelopeV1.Owner(), new PaymentsBodies.AuthorizeSession(
                            KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                            List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(USDM_VAULT,
                            BigInteger.valueOf(10), BigInteger.valueOf(15))), List.of(), NOT_AFTER).encode());
            grantId = intentId(grant);
            List<StateMachineConformance.CorpusMessage> third = new ArrayList<>();
            third.add(message(PaymentsHarness.owner(wallets.get(1), grant).encode()));
            List<TestWallet> shuffled = new ArrayList<>(wallets);
            java.util.Collections.shuffle(shuffled, new java.util.Random(random.nextLong()));
            for (int i = 0; i < shuffled.size(); i++) {
                third.add(pay(shuffled.get(i), shuffled.get((i + 1) % shuffled.size()), USDM, 1 + random.nextInt(5)));
            }
            third.add(pay(wallets.get(2), rotated, USDM, 20));
            script.put(3L, third);
            // 4-6: a merchant hot key at 10%, 40% and 90%.
            script.put(4L, payments(PER_BLOCK, 10));
            script.put(5L, payments(PER_BLOCK, 40));
            script.put(6L, payments(PER_BLOCK, 90));
            // 7: one sender's long chain, interleaved with others.
            List<StateMachineConformance.CorpusMessage> seventh = new ArrayList<>();
            for (int i = 0; i < 120; i++) {
                seventh.add(pay(wallets.get(3), other(wallets.get(3)), USDM, 1));
                if (i % 3 == 0) seventh.addAll(payments(1, 0));
            }
            script.put(7L, seventh);
            // 8: duplicates, session limits, refusals, malformed and unauthenticated bodies, a registration and
            // payments to it, an unregistered recipient.
            List<StateMachineConformance.CorpusMessage> eighth = new ArrayList<>(payments(40, 20));
            StateMachineConformance.CorpusMessage duplicated = pay(wallets.get(4), wallets.get(5), USDM, 2);
            eighth.add(duplicated);
            eighth.add(duplicated);
            eighth.addAll(payments(10, 0));
            eighth.add(duplicated);
            for (int i = 0; i < 3; i++) eighth.add(session(wallets.get(6 + i), 6 + i)); // 6 + 7 fit 15; 8 does not
            eighth.add(pay(wallets.get(9), wallets.get(10), USDM, 5_000_000)); // balance
            eighth.add(pay(wallets.get(9), wallets.get(10), AssetId.ADA, 900_000_000)); // balance
            eighth.add(owner(late, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT));
            eighth.add(pay(wallets.get(11), late, USDM, 11));
            eighth.add(pay(wallets.get(12), late, AssetId.ADA, 13));
            eighth.add(pay(wallets.get(13), ghost, USDM, 1));
            eighth.add(new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC, new byte[] {9}));
            byte[] noise = new byte[64];
            random.nextBytes(noise);
            eighth.add(new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC, noise));
            // Signed by another wallet than the account's owner: unauthenticated.
            eighth.add(message(PaymentsHarness.owner(wallets.get(15), env(wallets.get(14),
                    AssetPaymentsContract.TRANSFER, new IntentEnvelopeV1.Owner(), new PaymentsBodies.Transfer(USDM,
                            wallets.get(16).accountId(), BigInteger.ONE).encode())).encode()));
            eighth.addAll(payments(40, 20));
            script.put(8L, eighth);
            // 9: a revocation then a session payment; a transfer creating a leaf, then its owner's rotation; another
            // rotation, then payments from the rotated account under its old key (refused) and to it.
            List<StateMachineConformance.CorpusMessage> ninth = new ArrayList<>(payments(30, 10));
            ninth.add(owner(wallets.get(1), WalletAuthorizer.REVOKE_SESSION,
                    new PaymentsBodies.RevokeSession(grantId).encode()));
            ninth.add(session(wallets.get(7), 1));
            ninth.add(pay(wallets.get(17), fresh, USDM, 3)); // fresh has no USDM leaf yet
            IntentEnvelopeV1 rotateFresh = env(fresh, WalletAuthorizer.ROTATE_OWNER, new IntentEnvelopeV1.Owner(),
                    WalletAuthorizer.rotationBody(nextFresh.credential()));
            ninth.add(message(PaymentsHarness.rotation(fresh, nextFresh, rotateFresh).encode()));
            IntentEnvelopeV1 rotate = env(rotated, WalletAuthorizer.ROTATE_OWNER, new IntentEnvelopeV1.Owner(),
                    WalletAuthorizer.rotationBody(nextOwner.credential()));
            ninth.add(message(PaymentsHarness.rotation(rotated, nextOwner, rotate).encode()));
            ninth.add(pay(rotated, wallets.get(18), USDM, 1)); // the old owner's key: refused
            ninth.add(message(PaymentsHarness.owner(nextOwner, env(rotated, AssetPaymentsContract.TRANSFER,
                    new IntentEnvelopeV1.Owner(), new PaymentsBodies.Transfer(USDM, wallets.get(18).accountId(),
                            BigInteger.TWO).encode())).encode()));
            ninth.addAll(payments(30, 10));
            script.put(9L, ninth);
            // 10: withdrawals among payments.
            List<StateMachineConformance.CorpusMessage> tenth = new ArrayList<>(payments(20, 10));
            for (int i = 20; i < 36; i++) {
                TestWallet wallet = wallets.get(i);
                tenth.add(i % 2 == 0
                        ? owner(wallet, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(
                        USDM_VAULT, wallet.address(), BigInteger.valueOf(40), BigInteger.valueOf(1_400_000)).encode())
                        : owner(wallet, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(
                        ADA_VAULT, wallet.address(), BigInteger.valueOf(2_000_000), BigInteger.ZERO).encode()));
                if (i % 4 == 0) tenth.addAll(payments(3, 30));
            }
            tenth.addAll(payments(20, 10));
            script.put(10L, tenth);
            // 11: governance barriers in mid-block: an account hold, payments from and to it, then its release.
            List<StateMachineConformance.CorpusMessage> eleventh = new ArrayList<>(payments(40, 20));
            TestWallet held = wallets.get(19);
            eleventh.add(governance(new PaymentsGovernanceV1.AccountHold(held.accountId(), Hash32.of(filled(32, 1)))));
            for (int i = 0; i < 6; i++) {
                eleventh.add(pay(held, other(held), USDM, 1));
                eleventh.add(pay(other(held), held, USDM, 1));
            }
            eleventh.addAll(payments(30, 20));
            eleventh.add(governance(new PaymentsGovernanceV1.AccountResume(held.accountId())));
            eleventh.add(pay(held, merchant, USDM, 1));
            eleventh.addAll(payments(30, 20));
            script.put(11L, eleventh);
            // 12: foreign topics inside runs are skipped, never barriers.
            List<StateMachineConformance.CorpusMessage> twelfth = new ArrayList<>();
            for (StateMachineConformance.CorpusMessage payment : payments(120, 25)) {
                twelfth.add(payment);
                if (random.nextInt(8) == 0) {
                    twelfth.add(new StateMachineConformance.CorpusMessage("foreign", new byte[] {1}));
                }
            }
            script.put(12L, twelfth);
            script.put(13L, payments(PER_BLOCK, 40));
        }

        StateMachineConformance.Builder builder(AppStateMachineProvider provider) {
            StateMachineConformance.Builder builder = StateMachineConformance.builder(provider)
                    .chainId(CHAIN)
                    .settings(settings())
                    .blocks(BLOCKS)
                    .messagesPerBlock(PER_BLOCK + 60 + OpenVaultFixture.READY_MESSAGES)
                    .messageGenerator((height, index, ignored) -> {
                        List<StateMachineConformance.CorpusMessage> planned = script.getOrDefault(height, List.of());
                        return index < planned.size() ? planned.get(index)
                                : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                    });
            for (int i = 0; i < 24; i++) {
                builder.stateProbe("w" + i + ".usdm", KEYS.exitLeafKey(USDM_VAULT, wallets.get(i).accountId()));
                builder.stateProbe("w" + i + ".ada", KEYS.exitLeafKey(ADA_VAULT, wallets.get(i).accountId()));
            }
            builder.stateProbe("late.usdm", KEYS.exitLeafKey(USDM_VAULT, late.accountId()));
            builder.stateProbe("fresh.usdm", KEYS.exitLeafKey(USDM_VAULT, fresh.accountId()));
            builder.stateProbe("fresh.account", AssetPaymentsContract.accountKey(fresh.accountId()));
            builder.stateProbe("rotated.account", AssetPaymentsContract.accountKey(rotated.accountId()));
            builder.stateProbe("usage", AssetPaymentsContract.usageKey(grantId, USDM_VAULT));
            builder.stateProbe("grant", AssetPaymentsContract.grantKey(grantId));
            builder.stateProbe("window", PaymentsHarness.INTENT_WINDOW.metaKey());
            builder.stateProbe("claims", AssetPaymentsContract.claimSequenceKey());
            builder.stateProbe("hold", AssetPaymentsContract.accountHoldKey(wallets.get(19).accountId()));
            return builder;
        }
    }

    /** Withdrawals, a payout observer and the escape hatch (for account holds), with settlement effects. */
    static Map<String, String> settings() {
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put("effects.enabled", "true");
        return settings;
    }

    @Test
    void everyHeightIsTheSameSeriallyAndUnderTheExecutorAcrossSeedsAndThreadCounts() {
        for (long seed : new long[] {67_03L, 1L, 424_242L}) {
            Corpus corpus = new Corpus(seed);
            Recording provider = new Recording();
            StateMachineConformance.Result result = corpus.builder(provider)
                    .seed(seed)
                    .runs(4)
                    .parallelThreads(0, 2, 4, 8)
                    .parallelModes(ParallelExecutionMode.OFF, ParallelExecutionMode.ON, ParallelExecutionMode.ON,
                            ParallelExecutionMode.ON)
                    .parallelMinRun(4)
                    .restartAtHeight(7)
                    .run();
            assertThat(result.deterministic()).as("seed " + seed + ": " + result.describeDivergence()).isTrue();
            // ADR-076 T13: every run, serial and under the executor, recorded the same write-record digests.
            assertThat(result.outcomesPerRun().getFirst().values())
                    .allSatisfy(outcome -> assertThat(outcome.stateChangeDigest()).isNotEmpty());
            Map<String, String> last = result.outcomesPerRun().getFirst().get((long) BLOCKS).stateValues();
            // The generators did what they say.
            assertThat(PaymentsRecords.decodeU64s(HexFormat.of().parseHex(last.get("claims")), 1)[0]).isPositive();
            assertThat(last.get("fresh.usdm")).isNotEqualTo("<absent>");
            Map<String, String> afterLimits = result.outcomesPerRun().getFirst().get(8L).stateValues();
            assertThat(PaymentsRecords.decodeAmount(HexFormat.of().parseHex(afterLimits.get("usage"))))
                    .isEqualTo(BigInteger.valueOf(13)); // 6 + 7 fit the cumulative 15; 8 more does not
            assertThat(last.get("grant")).isEqualTo("<absent>"); // revoked at 9
            assertThat(counters(provider.created.getFirst())).containsKeys("intents.accepted.REQUEST_WITHDRAWAL",
                    "intents.accepted.ROTATE_OWNER", "intents.rejected.ACCOUNT_HELD", "intents.rejected.SESSION_LIMIT",
                    "intents.rejected.INSUFFICIENT_BALANCE", "intents.replayed", "intents.unauthenticated",
                    "governance.APPLIED", "batches.emitted");
            assertThat(last.get("hold")).isEqualTo("<absent>"); // held, then resumed
            // Runs 1-3 bound the executor; the serial run never did.
            List<AssetPaymentsStateMachine> machines = provider.created;
            assertThat(machines.getFirst().parallelRuns()).isZero();
            assertThat(machines.subList(1, machines.size())).allSatisfy(machine ->
                    assertThat(machine.parallelRuns()).isPositive());
            // P1: the executor runs count exactly what the serial run counts (run 3 restarts, so it is split).
            assertThat(counters(machines.get(1))).isEqualTo(counters(machines.getFirst()));
            assertThat(counters(machines.get(2))).isEqualTo(counters(machines.getFirst()));
        }
    }

    /** P1: {@code shadow} runs each block under the executor and then serially, and counts it once. */
    @Test
    void shadowModeCountsEachBlockOnce() {
        Corpus corpus = new Corpus(5L);
        Recording provider = new Recording();
        StateMachineConformance.Result result = corpus.builder(provider)
                .seed(5L)
                .runs(2)
                .parallelThreads(0, 4)
                .parallelModes(ParallelExecutionMode.OFF, ParallelExecutionMode.SHADOW)
                .parallelMinRun(4)
                .restartAtHeight(BLOCKS + 1) // no restart: one machine per run
                .run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        assertThat(provider.created).hasSize(2);
        assertThat(provider.created.get(1).parallelRuns()).isPositive();
        assertThat(counters(provider.created.get(1))).isEqualTo(counters(provider.created.getFirst()))
                .containsKey("intents.accepted.TRANSFER");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Long> counters(AssetPaymentsStateMachine machine) {
        return (Map<String, Long>) machine.operationalStatus().get("counters");
    }
}
