package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-067 M3: the per-payment cost of a block of owner-signed transfers with {@code execution.parallel.mode} off and
 * on (the framework's real {@code BlockExecutor}, min-run 64) at 1, 4 and 8 threads, timed on the calling thread,
 * which stands in for the engine thread. Not a test; run its {@code main} with the test runtime class path and
 * {@code -Dpayments.parity=false}. Arguments: messages per block (1,000), runs (6), warm-ups (3), merchant share in
 * percent (0 = distinct senders and recipients).
 *
 * <ul>
 *   <li>{@code member}: the block is applied; its signatures were never seen on this node.</li>
 *   <li>{@code proposer}: every candidate's {@code validateForBlock} on 8 threads (the admission pre-pass, which puts
 *   the verdicts in the node's memory, not timed), then the block is applied (timed).</li>
 * </ul>
 * The state is the harness's in-memory map, so the MPF flush and store reads of a real node are not in these numbers;
 * a freeze copies the whole map (the MPF backend copies only the block's pending writes).
 */
public final class AssetPaymentsExecutorBenchmark {
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean PROCESS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final AtomicInteger NONCES = new AtomicInteger();
    private static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();

    private AssetPaymentsExecutorBenchmark() {
    }

    public static void main(String[] arguments) throws Exception {
        int messages = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 1_000;
        int runs = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 6;
        int warmups = arguments.length > 2 ? Integer.parseInt(arguments[2]) : 3;
        int merchantShare = arguments.length > 3 ? Integer.parseInt(arguments[3]) : 0;
        if (!"false".equals(System.getProperty("payments.parity"))) {
            throw new IllegalStateException("run with -Dpayments.parity=false");
        }
        ExecutorService admission = Executors.newFixedThreadPool(7);
        try {
            System.out.printf("%d-message blocks of owner-signed transfers, %s, %d runs, %d cores; us/message,"
                            + " medians%n", messages, merchantShare == 0 ? "distinct senders and recipients"
                            : merchantShare + "% to one merchant", runs, Runtime.getRuntime().availableProcessors());
            System.out.println("mode threads | member: caller cpu  wall  process cpu | proposer: caller cpu  wall"
                    + "  process cpu | re-executed share");
            int[][] configs = {{0, 0}, {1, 1}, {1, 4}, {1, 8}};
            for (int[] config : configs) {
                Ledger ledger = new Ledger(messages, config[0] == 1 ? config[1] : 0);
                List<double[]> member = new ArrayList<>();
                List<double[]> proposer = new ArrayList<>();
                for (int run = 0; run < warmups + runs; run++) {
                    double[] m = ledger.apply(ledger.block(messages, merchantShare), null);
                    double[] p = ledger.apply(ledger.block(messages, merchantShare), admission);
                    if (run >= warmups) {
                        member.add(m);
                        proposer.add(p);
                    }
                }
                Map<String, Object> status = ledger.harness.executorNode == null ? Map.of()
                        : ledger.harness.executorNode.status();
                long tasks = (Long) status.getOrDefault("tasks", 0L);
                long reexecuted = (Long) status.getOrDefault("reexecutions", 0L);
                // In order without a speculation first: predicted dependent, or reached before a worker claimed it.
                long again = (Long) status.getOrDefault("inOrderExecutions", 0L) - reexecuted;
                System.out.printf("%-4s %7s | %18.1f %5.1f %12.1f | %20.1f %5.1f %12.1f | %s%n",
                        config[0] == 0 ? "off" : "on", config[0] == 0 ? "-" : String.valueOf(config[1]),
                        median(member, 0), median(member, 1), median(member, 2),
                        median(proposer, 0), median(proposer, 1), median(proposer, 2),
                        tasks == 0 ? "-" : String.format("%.1f%% re-executed, %.1f%% in order",
                                100.0 * reexecuted / tasks, 100.0 * again / tasks));
                if (ledger.harness.executorRetries > 0) {
                    throw new IllegalStateException("an executor attempt aborted");
                }
            }
        } finally {
            admission.shutdownNow();
        }
    }

    /** A wallet of its own seed (TestWallet.of has 256). */
    static TestWallet wallet(int index) {
        byte[] seed = new byte[32];
        java.nio.ByteBuffer.wrap(seed).putInt(index + 1).putInt(0x5eed);
        byte[] publicKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        byte[] address = new byte[29];
        address[0] = 0x60;
        System.arraycopy(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash224(publicKey), 0, address, 1,
                28);
        return new TestWallet(seed, publicKey, address,
                org.yanoproject.x.walletauth.CardanoCredential.fromAddress(address));
    }

    private static double median(List<double[]> samples, int column) {
        List<Double> sorted = samples.stream().map(sample -> sample[column]).sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    /**
     * {@code 2 * count + 1} registered and funded accounts: {@code count} senders, {@code count} recipients, and the
     * merchant (the last).
     */
    private static final class Ledger {
        final PaymentsHarness harness = new PaymentsHarness();
        final List<TestWallet> wallets = new ArrayList<>();
        final SplittableRandom random = new SplittableRandom(67);
        long time = T0;

        Ledger(int count, int threads) {
            for (int i = 0; i < 2 * count + 1; i++) wallets.add(wallet(i));
            harness.block(time += 1_000, wallets.stream().map(wallet -> intent(owner(wallet, envelope(wallet,
                    WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)))).toArray(Message[]::new));
            harness.block(time += 1_000, new AssetPaymentsStateMachineTest().l1(wallets.stream()
                    .map(wallet -> AssetPaymentsStateMachineTest.output(USDM_ADDRESS, wallet,
                            AssetPaymentsStateMachineTest.lovelace(1_500_000),
                            AssetPaymentsStateMachineTest.token(USDM, 1_000_000_000L)))
                    .toArray(com.bloxbean.cardano.yaci.core.model.TransactionOutput[]::new)));
            harness.executorThreads = threads;
            harness.executorMinRun = 64;
        }

        IntentEnvelopeV1 envelope(TestWallet wallet, String action, byte[] body) {
            return PaymentsHarness.envelope(wallet.accountId(), action, OWNER, NONCES.incrementAndGet(),
                    time + 600_000, body);
        }

        /**
         * {@code count} transfers, each sender once, each to its own recipient, which sends nothing; or, for
         * {@code merchantShare} percent of them, to the merchant.
         */
        Message[] block(int count, int merchantShare) {
            Message[] block = new Message[count];
            int senders = (wallets.size() - 1) / 2;
            for (int i = 0; i < count; i++) {
                TestWallet from = wallets.get(i % senders);
                TestWallet to = random.nextInt(100) < merchantShare ? wallets.getLast()
                        : wallets.get(senders + i % senders);
                block[i] = intent(owner(from, envelope(from, AssetPaymentsContract.TRANSFER,
                        new PaymentsBodies.Transfer(USDM, to.accountId(), BigInteger.ONE).encode())));
            }
            return block;
        }

        /** Applies {@code block}, after its admission on {@code admission} when given; caller cpu, wall, process. */
        double[] apply(Message[] block, ExecutorService admission) throws Exception {
            if (admission != null) {
                List<AppMessage> candidates = new ArrayList<>();
                for (int i = 0; i < block.length; i++) {
                    candidates.add(AppMessage.builder().messageId(new byte[32]).chainId(CHAIN)
                            .topic(block[i].topic()).sender(block[i].sender()).senderSeq(i + 1)
                            .expiresAt(4_000_000_000L).body(block[i].body())
                            .authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64]).build());
                }
                AtomicInteger next = new AtomicInteger();
                long height = harness.height + 1;
                Runnable work = () -> {
                    int claimed;
                    while ((claimed = next.getAndIncrement()) < candidates.size()) {
                        harness.machine.validateForBlock(candidates.get(claimed), height, harness.writer());
                    }
                };
                List<Future<?>> helpers = new ArrayList<>();
                for (int i = 0; i < 7; i++) helpers.add(admission.submit(work));
                work.run();
                for (Future<?> helper : helpers) helper.get();
            }
            long processCpu = PROCESS.getProcessCpuTime();
            long cpu = THREADS.getCurrentThreadCpuTime();
            long started = System.nanoTime();
            harness.block(time += 1_000, block);
            long wall = System.nanoTime() - started;
            long callerCpu = THREADS.getCurrentThreadCpuTime() - cpu;
            long allCpu = PROCESS.getProcessCpuTime() - processCpu;
            int count = block.length;
            return new double[] {callerCpu / 1_000.0 / count, wall / 1_000.0 / count, allCpu / 1_000.0 / count};
        }
    }
}
