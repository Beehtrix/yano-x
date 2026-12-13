package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * ADR-066 I63 golden traces. With {@code PAYMENTS_GOLDEN=<directory>} in the test JVM's environment, every block a
 * {@link PaymentsHarness} applies is recorded under its test (class and method, found on the stack) and the harness's
 * position in it: the height, a digest of the whole state (which holds every receipt), a digest of the effects the
 * block emitted, and the failure, if any. At exit the traces are written to {@code golden-<pid>.txt}, one line per
 * harness with the digest of its trace, so a run before a refactoring and a run after it can be compared.
 */
final class Golden {
    private static final String DIRECTORY = System.getenv("PAYMENTS_GOLDEN");
    private static final Map<String, List<String>> TRACES = new TreeMap<>();
    private static final Map<String, IdentityHashMap<PaymentsHarness, Integer>> HARNESSES = new TreeMap<>();

    static {
        if (DIRECTORY != null && !DIRECTORY.isBlank()) {
            Runtime.getRuntime().addShutdownHook(new Thread(Golden::write));
        }
    }

    private Golden() {
    }

    static synchronized void record(PaymentsHarness harness, long height, byte[] stateDigest,
                                    List<Map.Entry<EffectId, EffectIntent>> effects, RuntimeException failure) {
        if (DIRECTORY == null || DIRECTORY.isBlank()) return;
        String test = test();
        int index = HARNESSES.computeIfAbsent(test, ignored -> new IdentityHashMap<>())
                .computeIfAbsent(harness, ignored -> HARNESSES.get(test).size());
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Map.Entry<EffectId, EffectIntent> effect : effects) {
            out.writeBytes(effect.getKey().toString().getBytes(StandardCharsets.UTF_8));
            out.writeBytes(Parity.encode(effect.getValue()));
        }
        String line = height + " " + HexFormat.of().formatHex(stateDigest) + " " + effects.size() + " "
                + HexFormat.of().formatHex(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                out.toByteArray())) + " " + (failure == null ? "-" : failure.getClass().getSimpleName());
        TRACES.computeIfAbsent(test + "#" + index, ignored -> new ArrayList<>()).add(line);
    }

    /** The outermost frame of a test class in this package: {@code Class.method}. */
    private static String test() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
            String found = "unknown";
            for (StackWalker.StackFrame frame : frames.toList()) {
                Class<?> type = frame.getDeclaringClass();
                String name = type.getName();
                if (!name.startsWith(Golden.class.getPackageName() + ".")) continue;
                String simple = name.substring(name.lastIndexOf('.') + 1);
                int nested = simple.indexOf('$');
                String outer = nested < 0 ? simple : simple.substring(0, nested);
                if (!outer.endsWith("Test")) continue;
                String method = frame.getMethodName();
                if (method.startsWith("lambda$")) method = method.split("\\$")[1];
                found = outer + "." + method;
            }
            return found;
        });
    }

    private static synchronized void write() {
        StringBuilder out = new StringBuilder();
        TRACES.forEach((key, lines) -> out.append(key).append(' ').append(lines.size()).append(' ')
                .append(HexFormat.of().formatHex(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                        String.join("\n", lines).getBytes(StandardCharsets.UTF_8)))).append('\n'));
        try {
            Path directory = Path.of(DIRECTORY);
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("golden-" + ProcessHandle.current().pid() + ".txt"), out.toString());
            StringBuilder full = new StringBuilder();
            TRACES.forEach((key, lines) -> lines.forEach(line -> full.append(key).append(' ').append(line)
                    .append('\n')));
            Files.writeString(directory.resolve("trace-" + ProcessHandle.current().pid() + ".txt"), full.toString());
            Files.writeString(directory.resolve("parity-" + ProcessHandle.current().pid() + ".txt"),
                    Parity.BLOCKS.get() + " blocks compared with the reference\n");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
