package org.yanoproject.x.assets.onchain;

import org.julclang.core.PlutusData;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-065 D15, I53: the julc and Aiken backends of the open vault and of its exit delegate accept and reject exactly
 * the same script contexts.
 *
 * <ul>
 *   <li>The corpus: every case of {@link OpenVaultPayoutConformanceTest}, {@link OpenVaultAcceptRefundConformanceTest},
 *       {@link OpenVaultDelegationConformanceTest} and {@link OpenVaultStrictnessConformanceTest}, honest and negative
 *       (§10 on-chain cases 1-14 and the review round 1 cases). Every script run of every transaction is compared, not
 *       only the transaction's verdict.</li>
 *   <li>Systematic changes of every node of each honest run's redeemer (bytes, integers, constructor tags, field and
 *       list lengths), including constructor tags and field counts the scripts decode strictly (the redeemer's
 *       arity, the lane) and nested ones they read positionally.</li>
 *   <li>Seeded random changes of each honest run's transaction: inputs, reference inputs, outputs, values, datums,
 *       withdrawals, signers, redeemers and the validity range.</li>
 * </ul>
 *
 * <p>{@code DIFF|group|cases|accepted|rejected|disagreements} lines report the counts.
 */
class OpenVaultBackendDifferentialTest extends OpenVaultTestBase {
    private static final int REDEEMER_MUTANTS = 400;
    private static final int TX_MUTANTS = 150;

    private int cases;
    private int accepted;
    private int rejected;
    private final List<String> disagreements = new ArrayList<>();

    private static List<Case> corpus() {
        List<Case> corpus = new ArrayList<>();
        corpus.addAll(OpenVaultPayoutConformanceTest.cases());
        corpus.addAll(OpenVaultAcceptRefundConformanceTest.cases());
        corpus.addAll(OpenVaultDelegationConformanceTest.cases());
        corpus.addAll(OpenVaultStrictnessConformanceTest.cases());
        return corpus;
    }

    @Test
    void theCorpusGetsIdenticalVerdicts() {
        reset();
        List<Case> corpus = corpus();
        for (Case c : corpus) {
            for (Run run : runs(c.tx().get())) {
                compare(c.name() + "/" + run.name(), run.delegate(), run.context());
            }
        }
        report("corpus");
        assertThat(cases).isGreaterThan(corpus.size());
        assertThat(accepted).isPositive();
        assertThat(rejected).isPositive();
    }

    @Test
    void everyRedeemerNodeChangedGetsIdenticalVerdicts() {
        reset();
        Random random = new Random(65);
        for (Case c : corpus()) {
            if (!c.valid()) {
                continue;
            }
            for (Run run : runs(c.tx().get())) {
                PlutusData context = run.context();
                List<int[]> paths = new ArrayList<>();
                collect(field(context, 1), new int[] {1}, paths);
                List<int[]> chosen = sample(paths, REDEEMER_MUTANTS, random);
                for (int[] path : chosen) {
                    for (UnaryOperator<PlutusData> mutation : mutations(at(context, path))) {
                        compare(c.name() + "/" + run.name() + "@" + Arrays.toString(path), run.delegate(),
                                replace(context, path, 0, mutation));
                    }
                }
            }
        }
        report("redeemers");
        assertThat(rejected).isPositive();
    }

    @Test
    void randomTransactionChangesGetIdenticalVerdicts() {
        reset();
        Random random = new Random(1065);
        for (Case c : corpus()) {
            if (!c.valid()) {
                continue;
            }
            for (Run run : runs(c.tx().get())) {
                PlutusData context = run.context();
                List<int[]> paths = new ArrayList<>();
                collect(field(context, 0), new int[] {0}, paths);
                for (int i = 0; i < TX_MUTANTS; i++) {
                    int[] path = paths.get(random.nextInt(paths.size()));
                    List<UnaryOperator<PlutusData>> options = mutations(at(context, path));
                    UnaryOperator<PlutusData> mutation = options.get(random.nextInt(options.size()));
                    compare(c.name() + "/" + run.name() + "@" + Arrays.toString(path), run.delegate(),
                            replace(context, path, 0, mutation));
                }
            }
        }
        report("transactions");
        assertThat(rejected).isPositive();
    }

    // ------------------------------------------------------------------ the comparison

    /**
     * Carrier-token provenance: the exit-mode thread lookup ({@code GatewayTx.exitModeDatum} /
     * {@code gateway_tx.exit_mode_datum}) on vectors of thread references, run through the open vault's EXIT-mode
     * payout and the delegated {@code RefundAbsent}. Only the token named with the pinned thread hash, at that
     * script's enterprise address, alone, is the thread; both backends agree on every vector.
     */
    @Test
    void theExitThreadLookupGetsIdenticalVerdicts() {
        reset();
        byte[] stake = filled(0x99, 28);
        org.julclang.ledger.Address thread = GatewayFixtures.scriptAddress(EXIT_HASH);
        record Vector(String name, boolean thread, List<org.julclang.ledger.TxOut> references) {
        }
        java.util.function.BiFunction<org.julclang.ledger.Address, org.julclang.ledger.Value,
                org.julclang.ledger.TxOut> carrier = (address, value) -> new org.julclang.ledger.TxOut(address,
                lovelace(2_000_000).merge(value), null, java.util.Optional.empty());
        List<Vector> vectors = List.of(
                new Vector("real", true, List.of(carrier.apply(thread, token(EXIT_POLICY, EXIT_HASH, 1)))),
                new Vector("empty name", false, List.of(carrier.apply(thread, token(EXIT_POLICY, new byte[0], 1)))),
                new Vector("other name", false, List.of(carrier.apply(thread,
                        token(EXIT_POLICY, OTHER_SCRIPT, 1)))),
                new Vector("other policy", false, List.of(carrier.apply(thread,
                        token(OTHER_SCRIPT, EXIT_HASH, 1)))),
                new Vector("quantity 2", false, List.of(carrier.apply(thread, token(EXIT_POLICY, EXIT_HASH, 2)))),
                new Vector("other script", false, List.of(carrier.apply(GatewayFixtures.scriptAddress(OTHER_SCRIPT),
                        token(EXIT_POLICY, EXIT_HASH, 1)))),
                new Vector("stake part", false, List.of(carrier.apply(
                        GatewayFixtures.scriptAddressWithStake(EXIT_HASH, stake), token(EXIT_POLICY, EXIT_HASH, 1)))),
                new Vector("key address", false, List.of(carrier.apply(GatewayFixtures.ledgerAddress(
                        GatewayFixtures.enterpriseKeyAddress(EXIT_HASH)), token(EXIT_POLICY, EXIT_HASH, 1)))),
                new Vector("two threads", false, List.of(carrier.apply(thread, token(EXIT_POLICY, EXIT_HASH, 1)),
                        carrier.apply(thread, token(EXIT_POLICY, EXIT_HASH, 1)))),
                new Vector("real and a stray", true, List.of(carrier.apply(thread, token(EXIT_POLICY, EXIT_HASH, 1)),
                        carrier.apply(GatewayFixtures.scriptAddress(OTHER_SCRIPT),
                                token(EXIT_POLICY, OTHER_SCRIPT, 1)))),
                new Vector("none", false, List.of()));
        java.util.function.Supplier<Tx> payout = () -> exitInExitMode().tx();
        java.util.function.Supplier<Tx> refund = () -> {
            OpenRefund r = new OpenRefund();
            r.kind = RefundKind.ABSENT;
            r.absent = true;
            return r.tx();
        };
        for (java.util.function.Supplier<Tx> builder : List.of(payout, refund)) {
            for (Vector vector : vectors) {
                Tx tx = builder.get();
                org.julclang.ledger.TxInInfo real = tx.references.stream()
                        .filter(r -> r.outRef().equals(ref(0x64, 0))).findFirst().orElseThrow();
                tx.references.remove(real);
                for (int i = 0; i < vector.references().size(); i++) {
                    org.julclang.ledger.TxOut ref = vector.references().get(i);
                    tx.reference(new org.julclang.ledger.TxInInfo(ref(0x64, i), new org.julclang.ledger.TxOut(
                            ref.address(), ref.value(), real.resolved().datum(), java.util.Optional.empty())));
                }
                for (Run run : runs(tx)) {
                    compare("thread " + vector.name() + "/" + run.name(), run.delegate(), run.context());
                    assertThat(evaluate(run.delegate() ? exitDelegate(Backend.JULC) : openVault(Backend.JULC),
                            run.context()).isSuccess()).as("%s %s", vector.name(), run.name())
                            .isEqualTo(vector.thread());
                }
            }
        }
        report("exit-thread");
        assertThat(accepted).isPositive();
        assertThat(rejected).isPositive();
    }

    private void reset() {
        cases = 0;
        accepted = 0;
        rejected = 0;
        disagreements.clear();
    }

    private void compare(String name, boolean delegate, PlutusData context) {
        boolean julc = evaluate(delegate ? exitDelegate(Backend.JULC) : openVault(Backend.JULC), context).isSuccess();
        boolean aiken = evaluate(delegate ? exitDelegate(Backend.AIKEN) : openVault(Backend.AIKEN), context)
                .isSuccess();
        cases++;
        if (julc) {
            accepted++;
        } else {
            rejected++;
        }
        if (julc != aiken) {
            disagreements.add(name + " julc=" + julc + " aiken=" + aiken);
        }
    }

    private void report(String group) {
        System.out.printf("DIFF|%s|%d|%d|%d|%d%n", group, cases, accepted, rejected, disagreements.size());
        disagreements.stream().limit(40).forEach(d -> System.out.println("DISAGREE|" + d));
        assertThat(disagreements).as("julc and Aiken verdicts (I53)").isEmpty();
    }

    // ------------------------------------------------------------------ Data trees

    private static PlutusData field(PlutusData data, int index) {
        return ((PlutusData.ConstrData) data).fields().get(index);
    }

    /** Every node below {@code data} (itself included), as paths from the context root. */
    private static void collect(PlutusData data, int[] path, List<int[]> out) {
        out.add(path);
        List<PlutusData> children = children(data);
        for (int i = 0; i < children.size(); i++) {
            int[] child = Arrays.copyOf(path, path.length + 1);
            child[path.length] = i;
            collect(children.get(i), child, out);
        }
    }

    private static List<PlutusData> children(PlutusData data) {
        if (data instanceof PlutusData.ConstrData constr) {
            return constr.fields();
        }
        if (data instanceof PlutusData.ListData list) {
            return list.items();
        }
        if (data instanceof PlutusData.MapData map) {
            List<PlutusData> result = new ArrayList<>();
            for (PlutusData.Pair pair : map.entries()) {
                result.add(pair.key());
                result.add(pair.value());
            }
            return result;
        }
        return List.of();
    }

    private static PlutusData at(PlutusData root, int[] path) {
        PlutusData node = root;
        for (int index : path) {
            node = children(node).get(index);
        }
        return node;
    }

    private static PlutusData replace(PlutusData node, int[] path, int depth, UnaryOperator<PlutusData> mutation) {
        if (depth == path.length) {
            return mutation.apply(node);
        }
        int index = path[depth];
        if (node instanceof PlutusData.ConstrData constr) {
            List<PlutusData> fields = new ArrayList<>(constr.fields());
            fields.set(index, replace(fields.get(index), path, depth + 1, mutation));
            return PlutusData.constr(constr.tag(), fields.toArray(new PlutusData[0]));
        }
        if (node instanceof PlutusData.ListData list) {
            List<PlutusData> items = new ArrayList<>(list.items());
            items.set(index, replace(items.get(index), path, depth + 1, mutation));
            return PlutusData.list(items.toArray(new PlutusData[0]));
        }
        PlutusData.MapData map = (PlutusData.MapData) node;
        List<PlutusData.Pair> entries = new ArrayList<>(map.entries());
        PlutusData.Pair pair = entries.get(index / 2);
        entries.set(index / 2, index % 2 == 0
                ? new PlutusData.Pair(replace(pair.key(), path, depth + 1, mutation), pair.value())
                : new PlutusData.Pair(pair.key(), replace(pair.value(), path, depth + 1, mutation)));
        return PlutusData.map(entries.toArray(new PlutusData.Pair[0]));
    }

    /** The changes tried at one node. */
    private static List<UnaryOperator<PlutusData>> mutations(PlutusData node) {
        List<UnaryOperator<PlutusData>> result = new ArrayList<>();
        if (node instanceof PlutusData.BytesData bytes) {
            byte[] value = bytes.value();
            if (value.length > 0) {
                byte[] flipped = value.clone();
                flipped[flipped.length - 1] ^= 0x01;
                result.add(d -> PlutusData.bytes(flipped));
                result.add(d -> PlutusData.bytes(Arrays.copyOf(value, value.length - 1)));
            } else {
                result.add(d -> PlutusData.bytes(new byte[] {0}));
            }
            result.add(d -> PlutusData.integer(value.length));
        } else if (node instanceof PlutusData.IntData integer) {
            BigInteger value = integer.value();
            result.add(d -> PlutusData.integer(value.add(BigInteger.ONE)));
            result.add(d -> PlutusData.integer(value.subtract(BigInteger.ONE)));
            result.add(d -> PlutusData.bytes(new byte[] {1}));
        } else if (node instanceof PlutusData.ConstrData constr) {
            result.add(d -> PlutusData.constr(constr.tag() + 1, constr.fields().toArray(new PlutusData[0])));
            List<PlutusData> extra = new ArrayList<>(constr.fields());
            extra.add(PlutusData.integer(0));
            result.add(d -> PlutusData.constr(constr.tag(), extra.toArray(new PlutusData[0])));
            if (!constr.fields().isEmpty()) {
                List<PlutusData> fewer = constr.fields().subList(0, constr.fields().size() - 1);
                result.add(d -> PlutusData.constr(constr.tag(), fewer.toArray(new PlutusData[0])));
            }
        } else if (node instanceof PlutusData.ListData list) {
            if (list.items().isEmpty()) {
                result.add(d -> PlutusData.list(PlutusData.integer(0)));
            } else {
                List<PlutusData> fewer = list.items().subList(0, list.items().size() - 1);
                result.add(d -> PlutusData.list(fewer.toArray(new PlutusData[0])));
                List<PlutusData> doubled = new ArrayList<>(list.items());
                doubled.add(list.items().getFirst());
                result.add(d -> PlutusData.list(doubled.toArray(new PlutusData[0])));
            }
        } else if (node instanceof PlutusData.MapData map) {
            if (!map.entries().isEmpty()) {
                List<PlutusData.Pair> fewer = map.entries().subList(0, map.entries().size() - 1);
                result.add(d -> PlutusData.map(fewer.toArray(new PlutusData.Pair[0])));
            } else {
                result.add(d -> PlutusData.list());
            }
        }
        return result;
    }

    private static List<int[]> sample(List<int[]> paths, int count, Random random) {
        if (paths.size() <= count) {
            return paths;
        }
        List<int[]> copy = new ArrayList<>(paths);
        java.util.Collections.shuffle(copy, random);
        return copy.subList(0, count);
    }
}
