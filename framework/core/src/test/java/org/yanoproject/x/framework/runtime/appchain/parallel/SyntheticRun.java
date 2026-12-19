package org.yanoproject.x.framework.runtime.appchain.parallel;

import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * V1 (ADR-067 §11): a random run of synthetic tasks over random read and write sets, with the serial reference it
 * must match. Tasks read keys, hash what they saw, and write or delete keys from that hash; hooks merge the writes,
 * keep a commit-only counter, and sometimes write a key later tasks read.
 */
public final class SyntheticRun {
    public static final String COMMIT_ONLY_PREFIX = "c/";
    public static final byte[] COUNTER = MapCandidate.utf8("c/count");

    public enum Behavior {
        NORMAL,
        /** Throws out of the task. */
        ESCAPE,
        /** Throws out of the task only for some values read: speculation on stale state may differ from serial. */
        ESCAPE_IF_STATE,
        /** Reads a commit-only key inside a catch that swallows the refusal. */
        SWALLOWED_COMMIT_ONLY_READ,
        /** Calls {@code stateRoot()} inside a catch that swallows the refusal. */
        SWALLOWED_STATE_ROOT,
        /** Reads a commit-only key and lets the refusal escape. */
        COMMIT_ONLY_READ,
        /** Marks its speculation invalid (a verifier failure it absorbed). */
        INVALIDATE,
        /** Its commit hook throws. */
        HOOK_THROWS
    }

    public record Spec(int index, List<String> reads, List<String> writes, List<String> predicted, boolean predictionFails,
                Behavior behavior, String hookKey) {
    }

    public final Map<String, byte[]> base;
    public final List<Spec> specs;
    public final AtomicInteger activeTasks = new AtomicInteger();

    private SyntheticRun(Map<String, byte[]> base, List<Spec> specs) {
        this.base = base;
        this.specs = specs;
    }

    public static SyntheticRun of(Map<String, byte[]> base, List<Spec> specs) {
        return new SyntheticRun(base, List.copyOf(specs));
    }

    public static SyntheticRun random(Random random, boolean faults) {
        int keyCount = 4 + random.nextInt(20);
        List<String> keys = new ArrayList<>();
        for (int k = 0; k < keyCount; k++) {
            keys.add("k/" + k);
        }
        Map<String, byte[]> base = new LinkedHashMap<>();
        for (String key : keys) {
            if (random.nextInt(3) != 0) {
                byte[] value = new byte[1 + random.nextInt(8)];
                random.nextBytes(value);
                base.put(key, value);
            }
        }
        base.put("c/count", ByteBuffer.allocate(8).putLong(random.nextInt(1000)).array());
        int size = random.nextInt(61);
        int faultAt = faults && size > 0 ? random.nextInt(size) : -1;
        Behavior[] faultKinds = {Behavior.ESCAPE, Behavior.SWALLOWED_COMMIT_ONLY_READ, Behavior.SWALLOWED_STATE_ROOT,
                Behavior.COMMIT_ONLY_READ, Behavior.HOOK_THROWS};
        List<Spec> specs = new ArrayList<>();
        for (int index = 0; index < size; index++) {
            List<String> reads = pick(random, keys, 1 + random.nextInt(4));
            List<String> writes = pick(random, keys, random.nextInt(4));
            List<String> predicted = new ArrayList<>();
            for (String read : reads) {
                if (random.nextBoolean()) predicted.add(read);
            }
            if (random.nextInt(5) == 0) predicted.add(keys.get(random.nextInt(keyCount)));
            Behavior behavior = Behavior.NORMAL;
            if (index == faultAt) {
                behavior = faultKinds[random.nextInt(faultKinds.length)];
            } else if (random.nextInt(12) == 0) {
                behavior = Behavior.INVALIDATE;
            } else if (random.nextInt(48) == 0) {
                behavior = Behavior.ESCAPE_IF_STATE;
            }
            String hookKey = random.nextInt(4) == 0 ? keys.get(random.nextInt(keyCount)) : null;
            specs.add(new Spec(index, reads, writes, predicted, random.nextInt(20) == 0, behavior, hookKey));
        }
        return new SyntheticRun(base, specs);
    }

    private static List<String> pick(Random random, List<String> keys, int count) {
        List<String> picked = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            picked.add(keys.get(random.nextInt(keys.size())));
        }
        return picked;
    }

    /** The outcome of a run: whether it completed, every hook call, and the state it left. */
    public record Outcome(boolean completed, List<String> hookCalls, Map<String, String> state) {
    }

    public List<Task> tasks() {
        return specs.stream().map(Task::new).toList();
    }

    /** Hook calls are recorded into {@code calls}. */
    public CommitHook<String> hook(List<String> calls) {
        return (index, writes, result, writer) -> {
            calls.add(index + "|" + describe(writes) + "|" + result);
            Spec spec = specs.get(index);
            if (spec.behavior() == Behavior.HOOK_THROWS) {
                throw new IllegalStateException("hook " + index + " fails");
            }
            CommitHook.merge(writes, writer);
            long count = writer.get(COUNTER).map(bytes -> ByteBuffer.wrap(bytes).getLong()).orElse(0L);
            writer.put(COUNTER, ByteBuffer.allocate(8).putLong(count + 1).array());
            if (spec.hookKey() != null) {
                writer.put(MapCandidate.utf8(spec.hookKey()), sha(result.getBytes(StandardCharsets.UTF_8)));
            }
        };
    }

    /** The serial reference: each task in order against the live state, then its hook. */
    public Outcome serialReference() {
        MapCandidate state = new MapCandidate(base);
        List<String> calls = new ArrayList<>();
        CommitHook<String> hook = hook(calls);
        boolean completed = true;
        try {
            for (Task task : tasks()) {
                ReferenceView view = new ReferenceView(state);
                TaskOutput<String> output = task.execute(view);
                if (view.poisoned) {
                    completed = false;
                    break;
                }
                hook.committed(task.spec.index(), output.writes(), output.result(), state);
            }
        } catch (RuntimeException failure) {
            completed = false;
        }
        return new Outcome(completed, calls, snapshot(state));
    }

    static Map<String, String> snapshot(MapCandidate candidate) {
        Map<String, String> copy = new TreeMap<>();
        candidate.state.forEach((key, value) -> copy.put(new String(key, StandardCharsets.UTF_8),
                HexFormat.of().formatHex(value)));
        return copy;
    }

    private static String describe(List<StateMutation> writes) {
        StringBuilder text = new StringBuilder();
        for (StateMutation write : writes) {
            text.append(write.kind() == StateMutation.Kind.PUT ? "P:" : "D:")
                    .append(new String(write.key(), StandardCharsets.UTF_8));
            if (write.value() != null) text.append('=').append(HexFormat.of().formatHex(write.value()));
            text.append(';');
        }
        return text.toString();
    }

    static byte[] sha(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public final class Task implements ParallelTask<String> {
        final Spec spec;

        Task(Spec spec) {
            this.spec = spec;
        }

        @Override
        public TaskOutput<String> execute(TaskView view) {
            activeTasks.incrementAndGet();
            try {
                return compute(view);
            } finally {
                activeTasks.decrementAndGet();
            }
        }

        private TaskOutput<String> compute(TaskView view) {
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
            digest.update(ByteBuffer.allocate(4).putInt(spec.index()).array());
            for (String key : spec.reads()) {
                Optional<byte[]> value = view.get(MapCandidate.utf8(key));
                digest.update(MapCandidate.utf8(key));
                digest.update(value.orElse(new byte[]{(byte) 0xff, 0, (byte) 0xff}));
            }
            byte[] hash = digest.digest();
            switch (spec.behavior()) {
                case ESCAPE -> throw new IllegalStateException("task " + spec.index() + " escapes");
                case ESCAPE_IF_STATE -> {
                    if ((hash[0] & 3) == 0) {
                        throw new IllegalStateException("task " + spec.index() + " escapes on this state");
                    }
                }
                case SWALLOWED_COMMIT_ONLY_READ -> {
                    try {
                        view.get(COUNTER);
                    } catch (RuntimeException swallowed) {
                        // A machine that drops a failed message: the refusal must still abort.
                    }
                }
                case SWALLOWED_STATE_ROOT -> {
                    try {
                        view.stateRoot();
                    } catch (RuntimeException swallowed) {
                        // as above
                    }
                }
                case COMMIT_ONLY_READ -> view.get(COUNTER);
                case INVALIDATE -> view.invalidateSpeculation();
                default -> {
                }
            }
            List<StateMutation> writes = new ArrayList<>();
            for (int j = 0; j < spec.writes().size(); j++) {
                byte[] key = MapCandidate.utf8(spec.writes().get(j));
                if ((hash[1 + j] & 1) == 0) {
                    writes.add(StateMutation.put(key, Arrays.copyOfRange(hash, j, j + 6)));
                } else {
                    writes.add(StateMutation.delete(key));
                }
            }
            return new TaskOutput<>(writes, HexFormat.of().formatHex(hash, 0, 8));
        }

        @Override
        public Collection<byte[]> predictedKeys(AppStateReader base) {
            if (spec.predictionFails()) {
                throw new IllegalStateException("prediction fails");
            }
            return spec.predicted().stream().map(MapCandidate::utf8).toList();
        }
    }

    /** The reference view: the live state with the D3 refusals. */
    private static final class ReferenceView implements TaskView {
        private final AppStateWriter state;
        boolean poisoned;

        ReferenceView(AppStateWriter state) {
            this.state = state;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            if (new String(key, StandardCharsets.UTF_8).startsWith(COMMIT_ONLY_PREFIX)) {
                poisoned = true;
                throw new IllegalStateException("refused");
            }
            return state.get(key);
        }

        @Override
        public byte[] stateRoot() {
            poisoned = true;
            throw new IllegalStateException("refused");
        }

        @Override
        public void invalidateSpeculation() {
        }
    }
}
