package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-067 M3: payments blocks through the production commit path (FxKernel, the MPF backend on RocksDB, with the
 * parallel flush and read-ahead at {@code threads}), {@code execution.parallel.mode} off against on at the same
 * {@code threads}. Each measurement is a two-run conformance pass, off then the mode under test, so the second run's
 * wall time is the pass's minus an off-off pass's. Only wall time: the conformance harness applies on the calling
 * thread but also opens and closes the stores. Not a test; run {@code main} with the test runtime class path and
 * {@code -Dpayments.parity=false}. Arguments: messages per block (1,000), payment blocks (6), merchant share in
 * percent, repetitions (3). {@code -Dpayments.bench.threads=8} measures only the given thread counts (comma separated;
 * default 1, 4 and 8); {@code -Dpayments.bench.node-cache-bytes=0} sets the node-local MPF node cache bound
 * ({@code state.mpf-node-cache.max-bytes}; default: the node's default).
 */
public final class AssetPaymentsExecutorStoreBenchmark {
    /** Inside {@code max-intent-ttl-ms} (600 s) of the conformance blocks' times (1.7e12 + height x 1,000). */
    private static final long NOT_AFTER = 1_700_000_000_000L + 100_000;
    /** A recipient's and the merchant's USDM leaves: a pass fails unless both received their payments. */
    private static final byte[][] PROBES = new byte[2][];
    private static final java.lang.management.ThreadMXBean CALLER =
            java.lang.management.ManagementFactory.getThreadMXBean();

    private AssetPaymentsExecutorStoreBenchmark() {
    }

    public static void main(String[] arguments) {
        int messages = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 1_000;
        int blocks = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 6;
        int merchantShare = arguments.length > 2 ? Integer.parseInt(arguments[2]) : 0;
        int repetitions = arguments.length > 3 ? Integer.parseInt(arguments[3]) : 3;
        List<List<StateMachineConformance.CorpusMessage>> script = script(messages, blocks, merchantShare);
        System.out.printf("%d payment blocks of %d owner-signed transfers, %s; us per payment, medians of %d;"
                        + " the second run of each pass finds the signatures verified%n", blocks, messages,
                merchantShare == 0 ? "distinct senders and recipients" : merchantShare + "% to one merchant",
                repetitions);
        int[] threadCounts = java.util.Arrays.stream(System.getProperty("payments.bench.threads", "1,4,8").split(","))
                .map(String::trim).mapToInt(Integer::parseInt).toArray();
        String nodeCache = System.getProperty("payments.bench.node-cache-bytes");
        System.out.printf("MPF node cache: %s%n", nodeCache == null ? "default bound" : nodeCache + " bytes");
        for (int threads : threadCounts) {
            List<Double> off = new ArrayList<>();
            List<Double> on = new ArrayList<>();
            List<Double> offCpu = new ArrayList<>();
            List<Double> onCpu = new ArrayList<>();
            List<List<StateMachineConformance.CorpusMessage>> setup = script.subList(0, 2);
            for (int repetition = 0; repetition < repetitions + 1; repetition++) {
                // The setup blocks alone, both runs mode off: subtracted, so only the payment blocks remain.
                double[] base = pass(setup, messages, threads, ParallelExecutionMode.OFF);
                double[] offOff = pass(script, messages, threads, ParallelExecutionMode.OFF);
                double[] offOn = pass(script, messages, threads, ParallelExecutionMode.ON);
                if (repetition > 0) { // the first is a warm-up
                    off.add(offOff[0] / 2 - base[0] / 2);
                    on.add(offOn[0] - offOff[0] / 2 - base[0] / 2);
                    offCpu.add(offOff[1] / 2 - base[1] / 2);
                    onCpu.add(offOn[1] - offOff[1] / 2 - base[1] / 2);
                }
            }
            System.out.printf("threads %d: mode off %6.1f us wall, %6.1f us caller cpu; mode on %6.1f us wall,"
                    + " %6.1f us caller cpu, per payment%n", threads, median(off) * 1_000 / blocks / messages,
                    median(offCpu) * 1_000 / blocks / messages, median(on) * 1_000 / blocks / messages,
                    median(onCpu) * 1_000 / blocks / messages);
            double scale = 1_000.0 / blocks / messages;
            System.out.printf("           wall samples, us per payment: off %s; on %s%n", samples(off, scale),
                    samples(on, scale));
        }
    }

    /** Registration of every wallet, their funding, then {@code blocks} payment blocks. */
    static List<List<StateMachineConformance.CorpusMessage>> script(int messages, int blocks, int merchantShare) {
        List<TestWallet> wallets = new ArrayList<>();
        for (int i = 0; i < 2 * messages + 1; i++) wallets.add(AssetPaymentsExecutorBenchmark.wallet(i));
        PROBES[0] = KEYS.exitLeafKey(USDM_VAULT, wallets.get(messages + 1).accountId());
        PROBES[1] = KEYS.exitLeafKey(USDM_VAULT, wallets.getLast().accountId());
        List<List<StateMachineConformance.CorpusMessage>> script = new ArrayList<>();
        int[] nonce = {0};
        List<StateMachineConformance.CorpusMessage> registrations = new ArrayList<>();
        for (TestWallet wallet : wallets) {
            registrations.add(message(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT,
                    ++nonce[0]));
        }
        script.add(registrations);
        script.add(List.of(new AssetPaymentsStateMachineTest().l1(wallets.stream()
                        .map(wallet -> AssetPaymentsStateMachineTest.output(USDM_ADDRESS, wallet,
                                AssetPaymentsStateMachineTest.lovelace(1_500_000),
                                AssetPaymentsStateMachineTest.token(USDM, 1_000_000_000L)))
                        .toArray(com.bloxbean.cardano.yaci.core.model.TransactionOutput[]::new)))
                .stream().map(deposit -> new StateMachineConformance.CorpusMessage(deposit.topic(), deposit.body()))
                .toList());
        SplittableRandom random = new SplittableRandom(67);
        for (int block = 0; block < blocks; block++) {
            List<StateMachineConformance.CorpusMessage> payments = new ArrayList<>();
            for (int i = 0; i < messages; i++) {
                TestWallet to = random.nextInt(100) < merchantShare ? wallets.getLast() : wallets.get(messages + i);
                payments.add(message(wallets.get(i), AssetPaymentsContract.TRANSFER,
                        new PaymentsBodies.Transfer(USDM, to.accountId(), BigInteger.ONE).encode(), ++nonce[0]));
            }
            script.add(payments);
        }
        return script;
    }

    private static StateMachineConformance.CorpusMessage message(TestWallet wallet, String action, byte[] body,
                                                                 int nonce) {
        IntentEnvelopeV1 envelope = PaymentsHarness.envelope(wallet.accountId(), action, new IntentEnvelopeV1.Owner(),
                nonce, NOT_AFTER, body);
        return new StateMachineConformance.CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                PaymentsHarness.owner(wallet, envelope).encode());
    }

    /** One two-run pass (mode off, then {@code mode}): wall and calling-thread cpu, in ms. */
    private static double[] pass(List<List<StateMachineConformance.CorpusMessage>> script, int messages, int threads,
                               ParallelExecutionMode mode) {
        int largest = script.stream().mapToInt(List::size).max().orElse(1);
        long started = System.nanoTime();
        long cpu = CALLER.getCurrentThreadCpuTime();
        StateMachineConformance.Result result = StateMachineConformance.builder(
                        new AssetPaymentsIngressConformanceTest.StableChainProvider())
                .chainId(CHAIN)
                .settings(settings())
                .blocks(script.size())
                .messagesPerBlock(largest)
                .runs(2)
                .parallelThreads(threads, threads)
                .parallelModes(ParallelExecutionMode.OFF, mode)
                .stateProbe("recipient", PROBES[0]).stateProbe("merchant", PROBES[1])
                .restartAtHeight(script.size() + 1)
                .messageGenerator((height, index, ignored) -> {
                    List<StateMachineConformance.CorpusMessage> planned = script.get((int) height - 1);
                    return index < planned.size() ? planned.get(index)
                            : new StateMachineConformance.CorpusMessage("noop", new byte[] {(byte) index});
                })
                .run();
        long elapsed = System.nanoTime() - started;
        long callerCpu = CALLER.getCurrentThreadCpuTime() - cpu;
        if (!result.deterministic()) throw new IllegalStateException(result.describeDivergence());
        requirePaid(result, script.size());
        return new double[] {elapsed / 1e6, callerCpu / 1e6};
    }

    /** The harness settings, with the node cache bound of {@code -Dpayments.bench.node-cache-bytes} when given. */
    private static java.util.Map<String, String> settings() {
        java.util.Map<String, String> settings = PaymentsHarness.settings();
        String nodeCache = System.getProperty("payments.bench.node-cache-bytes");
        if (nodeCache != null) {
            settings = new java.util.LinkedHashMap<>(settings);
            settings.put("state.mpf-node-cache.max-bytes", nodeCache.trim());
        }
        return settings;
    }

    /** The payments were made: a recipient was paid (and, with a merchant share, the merchant). */
    private static void requirePaid(StateMachineConformance.Result result, int blocks) {
        if (blocks < 3) return; // the setup-only pass
        java.util.Map<String, String> last = result.outcomesPerRun().getLast().get((long) blocks).stateValues();
        if (!(paid(last.get("recipient")) || paid(last.get("merchant")))) {
            throw new IllegalStateException("no payment was accepted: " + last);
        }
    }

    /** Above the 1,000,000,000 USDM each account was funded with. */
    private static boolean paid(String leaf) {
        return !"<absent>".equals(leaf) && org.yanoproject.x.assets.contracts.ExitLeafV1.decode(
                java.util.HexFormat.of().parseHex(leaf)).amount().compareTo(BigInteger.valueOf(1_000_000_000L)) > 0;
    }

    private static String samples(List<Double> values, double scale) {
        return values.stream().map(value -> String.format("%.1f", value * scale)).toList().toString();
    }

    private static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }
}
