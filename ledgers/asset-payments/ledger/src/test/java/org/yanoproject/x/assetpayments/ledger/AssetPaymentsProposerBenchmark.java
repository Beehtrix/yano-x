package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * The per-payment cost of one block of session-signed transfers (default 1,000) on the three paths a node takes it
 * through, timed on the calling thread, which stands in for the engine thread. Not a test; run its {@code main} with
 * the test runtime class path and {@code -Dpayments.parity=false}.
 * <ul>
 *   <li>{@code member}: the block is applied; its signatures were never seen on this node.</li>
 *   <li>{@code origin}: the node admitted every message at submission (on other threads, not timed), then applies.</li>
 *   <li>{@code proposer}: the admission pre-pass of ADR-067 D9.1 on {@code threads} threads (the calling thread one of
 *   them, claiming candidates as {@code ProposalAdmission} does), then the block is applied.</li>
 * </ul>
 * Each line reports the calling thread's CPU time and the wall time per message; an apply line also the whole
 * process's CPU time (the parallel signature checks on other threads included).
 */
public final class AssetPaymentsProposerBenchmark {
    private static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    private static final long EXPIRY = T0 + 60_000;
    private static final TestWallet ALICE = TestWallet.of(1);
    private static final TestWallet BOB = TestWallet.of(2);
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean PROCESS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    /** Every run signs other bytes, so no run can reuse what an earlier one verified. */
    private static final AtomicInteger NONCES = new AtomicInteger();

    private AssetPaymentsProposerBenchmark() {
    }

    public static void main(String[] arguments) throws Exception {
        int messages = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 1_000;
        int runs = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 8;
        int warmups = arguments.length > 2 ? Integer.parseInt(arguments[2]) : 4;
        int threads = arguments.length > 3 ? Integer.parseInt(arguments[3]) : 8;
        if (!"false".equals(System.getProperty("payments.parity"))) {
            throw new IllegalStateException("run with -Dpayments.parity=false");
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads - 1));
        try {
            List<double[]> member = new ArrayList<>();
            List<double[]> origin = new ArrayList<>();
            List<double[]> proposer = new ArrayList<>();
            for (int run = 0; run < warmups + runs; run++) {
                double[] m = member(messages);
                double[] o = origin(messages, pool, threads);
                double[] p = proposer(messages, pool, threads);
                if (run >= warmups) {
                    member.add(m);
                    origin.add(o);
                    proposer.add(p);
                }
            }
            System.out.printf("%d-message block, %d runs, %d admission threads, %d cores (us/message, medians)%n",
                    messages, runs, threads, Runtime.getRuntime().availableProcessors());
            System.out.printf("member   apply:     caller cpu %6.1f, wall %6.1f, process cpu %6.1f%n",
                    median(member, 0), median(member, 1), median(member, 2));
            System.out.printf("origin   apply:     caller cpu %6.1f, wall %6.1f, process cpu %6.1f%n",
                    median(origin, 0), median(origin, 1), median(origin, 2));
            System.out.printf("proposer admission: caller cpu %6.1f, wall %6.1f, caller share %4.1f%% of candidates%n",
                    median(proposer, 2), median(proposer, 3), median(proposer, 4));
            System.out.printf("proposer apply:     caller cpu %6.1f, wall %6.1f, process cpu %6.1f%n",
                    median(proposer, 0), median(proposer, 1), median(proposer, 5));
        } finally {
            pool.shutdownNow();
        }
    }

    private static double median(List<double[]> samples, int column) {
        List<Double> sorted = samples.stream().map(sample -> sample[column]).sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    private static double[] member(int count) {
        Prepared prepared = new Prepared(count);
        return prepared.apply();
    }

    private static double[] origin(int count, ExecutorService pool, int threads) throws Exception {
        Prepared prepared = new Prepared(count);
        prepared.admit(pool, threads);
        return prepared.apply();
    }

    private static double[] proposer(int count, ExecutorService pool, int threads) throws Exception {
        Prepared prepared = new Prepared(count);
        double[] admission = prepared.admit(pool, threads);
        double[] apply = prepared.apply();
        return new double[] {apply[0], apply[1], admission[0], admission[1], admission[2], apply[2]};
    }

    /** A funded ledger with a session grant and one signed, not yet applied, block of transfers. */
    private static final class Prepared {
        final PaymentsHarness ledger = new PaymentsHarness();
        final Message[] block;
        final List<AppMessage> candidates = new ArrayList<>();
        final Builder builder = new Builder();

        Prepared(int count) {
            ledger.block(T0, builder.register(ALICE), builder.register(BOB));
            ledger.block(T0 + 1_000, builder.deposit(ALICE, 10L * count));
            byte[] sessionSeed = HexFormat.of().parseHex("33".repeat(32));
            IntentEnvelopeV1 grant = builder.envelope(WalletAuthorizer.AUTHORIZE_SESSION, OWNER,
                    new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed),
                            List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(USDM_VAULT,
                            BigInteger.TEN, BigInteger.valueOf(10L * count))), List.of(), T0 + 50_000).encode());
            ledger.block(T0 + 2_000, intent(owner(ALICE, grant)));
            IntentEnvelopeV1.Session session = new IntentEnvelopeV1.Session(intentId(grant));
            block = new Message[count];
            for (int i = 0; i < count; i++) {
                block[i] = intent(session(sessionSeed, builder.envelope(AssetPaymentsContract.TRANSFER, session,
                        new PaymentsBodies.Transfer(USDM, BOB.accountId(), BigInteger.ONE).encode())));
                candidates.add(AppMessage.builder().messageId(new byte[32]).chainId(CHAIN)
                        .topic(block[i].topic()).sender(block[i].sender()).senderSeq(i + 1).expiresAt(4_000_000_000L)
                        .body(block[i].body()).authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64])
                        .build());
            }
        }

        /** Every candidate's {@code validateForBlock}, the caller and {@code threads - 1} pool threads claiming. */
        double[] admit(ExecutorService pool, int threads) throws Exception {
            AtomicInteger next = new AtomicInteger();
            AtomicInteger byCaller = new AtomicInteger();
            long candidate = ledger.height + 1;
            Thread caller = Thread.currentThread();
            Runnable work = () -> {
                int claimed;
                while ((claimed = next.getAndIncrement()) < candidates.size()) {
                    if (!ledger.machine.validateForBlock(candidates.get(claimed), candidate, ledger.writer())
                            .isAccepted()) {
                        throw new IllegalStateException("a transfer was refused at admission");
                    }
                    if (Thread.currentThread() == caller) byCaller.incrementAndGet();
                }
            };
            long cpu = THREADS.getCurrentThreadCpuTime();
            long started = System.nanoTime();
            List<Future<?>> helpers = new ArrayList<>();
            for (int helper = 1; helper < threads; helper++) helpers.add(pool.submit(work));
            work.run();
            for (Future<?> helper : helpers) helper.get();
            long wall = System.nanoTime() - started;
            long callerCpu = THREADS.getCurrentThreadCpuTime() - cpu;
            int count = candidates.size();
            return new double[] {callerCpu / 1_000.0 / count, wall / 1_000.0 / count, 100.0 * byCaller.get() / count};
        }

        double[] apply() {
            int count = block.length;
            long processCpu = PROCESS.getProcessCpuTime();
            long cpu = THREADS.getCurrentThreadCpuTime();
            long started = System.nanoTime();
            ledger.block(T0 + 3_000, block);
            long wall = System.nanoTime() - started;
            long callerCpu = THREADS.getCurrentThreadCpuTime() - cpu;
            long allCpu = PROCESS.getProcessCpuTime() - processCpu;
            if (!ledger.balance(USDM_VAULT, BOB).equals(BigInteger.valueOf(count))) {
                throw new IllegalStateException("not every transfer was accepted: " + ledger.balance(USDM_VAULT, BOB));
            }
            return new double[] {callerCpu / 1_000.0 / count, wall / 1_000.0 / count, allCpu / 1_000.0 / count};
        }
    }

    private static final class Builder {
        private final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER,
                observerSettings());
        IntentEnvelopeV1 envelope(String action, IntentEnvelopeV1.Authorizer who, byte[] body) {
            return PaymentsHarness.envelope(ALICE.accountId(), action, who, NONCES.incrementAndGet(), EXPIRY, body);
        }

        Message register(TestWallet wallet) {
            return intent(owner(wallet, PaymentsHarness.envelope(wallet.accountId(),
                    WalletAuthorizer.REGISTER_ACCOUNT, OWNER, NONCES.incrementAndGet(), EXPIRY,
                    PaymentsBodies.REGISTER_ACCOUNT)));
        }

        Message deposit(TestWallet beneficiary, long tokens) {
            String datum = HexFormat.of().formatHex(new DepositDatumV1(beneficiary.accountId(),
                    beneficiary.address(), beneficiary.keyHash()).encode());
            String policy = HexFormat.of().formatHex(USDM.policyId());
            TransactionOutput output = TransactionOutput.builder().address(USDM_ADDRESS).amounts(List.of(
                    Amount.builder().unit("lovelace").quantity(BigInteger.valueOf(1_500_000)).build(),
                    Amount.builder().unit(policy + "." + HexFormat.of().formatHex(USDM.assetName()))
                            .policyId(policy).assetNameBytes(USDM.assetName()).quantity(BigInteger.valueOf(tokens))
                            .build())).inlineDatum(datum).build();
            TransactionBody tx = TransactionBody.builder().txHash("40".repeat(32)).outputs(List.of(output)).build();
            return observer.observe(1_000, filled(32, 0xb1), Block.builder().transactionBodies(List.of(tx)).build())
                    .stream().map(PaymentsHarness::deposit).findFirst().orElseThrow();
        }
    }
}
