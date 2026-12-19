package org.yanoproject.x.appchain.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 T7 (I75) against a simulated L1: a step stopped after persisting, after broadcasting and after confirmation
 * reaches the same L1 state as an uninterrupted run, every retry broadcasts the persisted bytes, a one-shot mint lands
 * once, an expired transaction is replaced, and sparse blocks do not make a transaction expire early.
 */
class StepRunnerTest {
    @TempDir
    Path directory;

    /** A chain of blocks with slots; submitted transactions land when the test mines a block. */
    static final class FakeL1 implements GatewayL1 {
        final List<Long> slots = new ArrayList<>(List.of(0L));
        final Map<String, Transaction> included = new HashMap<>();
        final Map<String, byte[]> mempool = new HashMap<>();
        final Map<String, List<String>> spends = new HashMap<>();
        final Set<String> spent = new LinkedHashSet<>();
        final List<String> submissions = new ArrayList<>();
        boolean accept = true;
        /** Each read of the tip mines a block, as a live chain moves while the runner waits. */
        boolean autoMine;
        /** Transactions that L1 includes with failed scripts (phase 2): only collateral is applied. */
        final Set<String> failing = new LinkedHashSet<>();

        void mine(long slot) {
            slots.add(slot);
            long height = slots.size() - 1;
            for (var entry : new ArrayList<>(mempool.entrySet())) {
                String hash = entry.getKey();
                List<String> inputs = spends.get(hash);
                mempool.remove(hash);
                if (inputs.stream().anyMatch(spent::contains)) continue; // a conflicting twin landed first
                if (failing.contains(hash)) {
                    included.put(hash, new Transaction(hash, height, slot, inputs, List.of(), false));
                    continue;
                }
                spent.addAll(inputs);
                included.put(hash, new Transaction(hash, height, slot, inputs, List.of()));
            }
        }

        void mine(int blocks, long slotStep) {
            for (int i = 0; i < blocks; i++) mine(slots.getLast() + slotStep);
        }

        @Override
        public Tip tip() {
            if (autoMine) mine(slots.getLast() + 1);
            return new Tip(slots.size() - 1, slots.getLast());
        }

        @Override
        public long blockSlot(long height) {
            return slots.get((int) height);
        }

        @Override
        public Optional<Transaction> transaction(String hash) {
            return Optional.ofNullable(included.get(hash));
        }

        @Override
        public List<Output> unspent(String address) {
            return List.of();
        }

        @Override
        public String submit(byte[] signed) {
            String hash = new String(signed);
            submissions.add(hash);
            if (!accept) throw new IllegalStateException("refused");
            if (!included.containsKey(hash)) mempool.put(hash, signed);
            return hash;
        }
    }

    static final class Crash extends RuntimeException {
    }

    /** A one-shot mint spending {@code seed}: each build makes a new transaction (a new TTL) spending it. */
    static StepRunner.Step mint(FakeL1 l1, String seed, AtomicInteger builds, long ttlSlots) {
        return new StepRunner.Step("mint", () -> l1.included.values().stream()
                .filter(tx -> tx.valid() && tx.inputs().contains(seed)).map(GatewayL1.Transaction::hash).findFirst(),
                Optional::empty, () -> {
            int n = builds.incrementAndGet();
            String hash = "mint-" + n;
            l1.spends.put(hash, List.of(seed));
            return new StepRunner.Signed(hash, hash.getBytes(), l1.tip().slot() + ttlSlots, List.of(seed));
        });
    }

    private StepRunner runner(FakeL1 l1, Journal journal, StepRunner.Listener listener) {
        return new StepRunner(l1, journal, 2, 1, 2_000, listener);
    }

    /** Lets the chain move on its own, so a run can finish. */
    private static StepRunner.Listener mining(FakeL1 l1) {
        l1.autoMine = true;
        return (step, event, hash) -> { };
    }

    @Test
    void anUninterruptedRunLandsTheMintOnce() {
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        AtomicInteger builds = new AtomicInteger();
        String hash = runner(l1, journal, mining(l1)).run(mint(l1, "seed#1", builds, 100));
        assertThat(l1.tip().height() - l1.included.get(hash).blockHeight()).isGreaterThanOrEqualTo(2);
        assertThat(hash).isEqualTo("mint-1");
        assertThat(builds).hasValue(1);
        assertThat(journal.get("mint").orElseThrow().state()).isEqualTo(StepRunner.CONFIRMED);
    }

    @Test
    void aRunStoppedAfterPersistingBroadcastsThePersistedBytes() {
        FakeL1 l1 = new FakeL1();
        Path file = directory.resolve("journal.json");
        AtomicInteger builds = new AtomicInteger();
        assertThatThrownBy(() -> runner(l1, Journal.open(file), (step, event, hash) -> {
            if (StepRunner.PERSISTED.equals(event)) throw new Crash();
        }).run(mint(l1, "seed#1", builds, 100))).isInstanceOf(Crash.class);
        assertThat(l1.submissions).isEmpty();
        String hash = runner(l1, Journal.open(file), mining(l1)).run(mint(l1, "seed#1", builds, 100));
        assertThat(hash).isEqualTo("mint-1");
        assertThat(builds).as("the retry rebroadcasts, it does not rebuild").hasValue(1);
        assertThat(l1.submissions).containsOnly("mint-1");
    }

    @Test
    void aRunStoppedAfterBroadcastingDoesNotMintTwice() {
        FakeL1 l1 = new FakeL1();
        Path file = directory.resolve("journal.json");
        AtomicInteger builds = new AtomicInteger();
        assertThatThrownBy(() -> runner(l1, Journal.open(file), (step, event, hash) -> {
            if (StepRunner.BROADCAST.equals(event)) throw new Crash();
        }).run(mint(l1, "seed#1", builds, 100))).isInstanceOf(Crash.class);
        l1.mine(1, 1); // the broadcast transaction lands while no one runs
        String hash = runner(l1, Journal.open(file), mining(l1)).run(mint(l1, "seed#1", builds, 100));
        assertThat(hash).isEqualTo("mint-1");
        assertThat(builds).hasValue(1);
        assertThat(l1.included).containsOnlyKeys("mint-1");
    }

    @Test
    void aRunStoppedAfterConfirmationFindsTheStepDone() {
        FakeL1 l1 = new FakeL1();
        Path file = directory.resolve("journal.json");
        AtomicInteger builds = new AtomicInteger();
        assertThatThrownBy(() -> runner(l1, Journal.open(file), (step, event, hash) -> {
            if (StepRunner.BROADCAST.equals(event)) l1.mine(3, 1);
            if (StepRunner.CONFIRMED.equals(event)) throw new Crash();
        }).run(mint(l1, "seed#1", builds, 100))).isInstanceOf(Crash.class);
        int submitted = l1.submissions.size();
        String hash = runner(l1, Journal.open(file), mining(l1)).run(mint(l1, "seed#1", builds, 100));
        assertThat(hash).isEqualTo("mint-1");
        assertThat(builds).hasValue(1);
        assertThat(l1.submissions).as("nothing is broadcast for a done step").hasSize(submitted);
    }

    @Test
    void anExpiredMintIsReplacedAndTheReplacementSpendsTheSameSeed() {
        FakeL1 l1 = new FakeL1();
        Path file = directory.resolve("journal.json");
        AtomicInteger builds = new AtomicInteger();
        l1.accept = false; // held back: L1 never sees the first transaction
        assertThatThrownBy(() -> runner(l1, Journal.open(file), (step, event, hash) -> {
            if (StepRunner.BROADCAST.equals(event)) throw new Crash();
        }).run(mint(l1, "seed#1", builds, 10))).isInstanceOf(Crash.class);
        Journal.Entry first = Journal.open(file).get("mint").orElseThrow();
        l1.mine(20, 1); // past the TTL by more than the stability depth
        l1.accept = true;
        String hash = runner(l1, Journal.open(file), mining(l1)).run(mint(l1, "seed#1", builds, 100));
        assertThat(hash).isEqualTo("mint-2");
        Journal.Entry replacement = Journal.open(file).get("mint").orElseThrow();
        assertThat(replacement.inputs()).isEqualTo(first.inputs()).containsExactly("seed#1");
        assertThat(replacement.replaced()).containsExactly("mint-1");
        assertThat(l1.included).containsOnlyKeys("mint-2");
    }

    @Test
    void sparseBlocksDoNotExpireATransactionBeforeTheBlockAtDepthPassesItsTtl() {
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        StepRunner runner = runner(l1, journal, (step, event, hash) -> { });
        Journal.Entry entry = new Journal.Entry("mint", "mint-1", "mint-1".getBytes(), 50, List.of("seed#1"),
                StepRunner.BROADCAST, List.of());
        l1.mine(10);
        l1.mine(20);
        l1.mine(200); // the tip's slot is far past the TTL, but only one block is
        assertThat(l1.tip().slot()).isGreaterThan(50);
        assertThat(runner.expired(entry)).as("the block at depth 2 has slot 10").isFalse();
        l1.mine(201);
        assertThat(runner.expired(entry)).as("the block at depth 2 has slot 20").isFalse();
        l1.mine(202);
        assertThat(runner.expired(entry)).as("the block at depth 2 has slot 200, past the TTL").isTrue();
    }

    @Test
    void aTransactionInTheChainUpToTheBlockAtDepthIsNotExpired() {
        FakeL1 l1 = new FakeL1();
        StepRunner runner = runner(l1, Journal.open(directory.resolve("journal.json")), (step, event, hash) -> { });
        l1.spends.put("mint-1", List.of("seed#1"));
        l1.submit("mint-1".getBytes());
        l1.mine(40);
        l1.mine(60);
        l1.mine(61);
        l1.mine(62);
        Journal.Entry entry = new Journal.Entry("mint", "mint-1", "mint-1".getBytes(), 50, List.of("seed#1"),
                StepRunner.BROADCAST, List.of());
        assertThat(runner.expired(entry)).isFalse();
    }

    @Test
    void aSeedSpentByAnotherTransactionRefusesTheStepAndChangesNothing() {
        // T8: the step names the remedy; nothing is built, persisted or submitted, and nothing is deleted.
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        AtomicInteger builds = new AtomicInteger();
        StepRunner.Step mint = mint(l1, "seed#1", builds, 100);
        StepRunner.Step spent = new StepRunner.Step("mint", mint.done(),
                () -> Optional.of("seed output seed#1 was spent by another transaction. The gateway needs a new"
                        + " ceremony. Nothing was deleted"), mint.build());
        assertThatThrownBy(() -> runner(l1, journal, mining(l1)).run(spent))
                .isInstanceOf(StepRunner.StepRefused.class).hasMessageContaining("new ceremony");
        assertThat(builds).hasValue(0);
        assertThat(journal.get("mint")).isEmpty();
        assertThat(l1.submissions).isEmpty();
    }

    @Test
    void aTransactionThatCannotBeBuiltIsRefusedBeforeAnythingIsPersisted() {
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        StepRunner.Step unbuildable = new StepRunner.Step("mint", Optional::empty, Optional::empty, () -> {
            throw new IllegalStateException("evaluation", new IllegalArgumentException("validity past the horizon"));
        });
        assertThatThrownBy(() -> runner(l1, journal, mining(l1)).run(unbuildable))
                .isInstanceOf(StepRunner.StepRefused.class).hasMessageContaining("could not be built")
                .hasMessageContaining("validity past the horizon");
        assertThat(journal.get("mint")).isEmpty();
        assertThat(l1.submissions).isEmpty();
    }

    @Test
    void aConfirmedJournalEntryOnL1WinsOverALaterHolderOfTheOutputs() {
        // A6: once a settlement moves the minted outputs, done() names the settlement; the journal keeps the mint.
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        AtomicInteger builds = new AtomicInteger();
        String mint = runner(l1, journal, mining(l1)).run(mint(l1, "seed#1", builds, 100));
        StepRunner.Step moved = new StepRunner.Step("mint", () -> Optional.of("settlement"), Optional::empty,
                () -> {
                    throw new IllegalStateException("not built");
                });
        assertThat(runner(l1, journal, mining(l1)).run(moved)).isEqualTo(mint);
        assertThat(journal.get("mint").orElseThrow().txHash()).isEqualTo(mint);
        assertThat(runner(l1, journal, mining(l1)).finished(moved)).isTrue();
    }

    @Test
    void aMintIncludedWithFailedScriptsIsBuiltAgainFromTheSameSeed() {
        // Codex 13: phase 2 applied only the collateral, so the seed is unspent and the step is not done.
        FakeL1 l1 = new FakeL1();
        l1.failing.add("mint-1");
        Journal journal = Journal.open(directory.resolve("journal.json"));
        AtomicInteger builds = new AtomicInteger();
        List<String> events = new ArrayList<>();
        l1.autoMine = true;
        StepRunner.Step step = mint(l1, "seed#1", builds, 100);
        // The run that finds the failure refuses with the replacement instruction and builds nothing more.
        assertThatThrownBy(() -> runner(l1, journal, (s, event, h) -> events.add(event + " " + h)).run(step))
                .isInstanceOf(StepRunner.StepRefused.class).hasMessageContaining("failed its scripts on L1 (phase 2)")
                .hasMessageContaining("Run the command again to build a replacement");
        assertThat(builds).hasValue(1);
        assertThat(events).contains(StepRunner.FAILED + " mint-1");
        assertThat(journal.get("mint").orElseThrow().cbor()).isNull();
        // The next run builds the replacement from the same seed.
        String hash = runner(l1, journal, (s, event, h) -> events.add(event + " " + h)).run(step);
        assertThat(hash).isEqualTo("mint-2");
        assertThat(builds).hasValue(2);
        Journal.Entry entry = journal.get("mint").orElseThrow();
        assertThat(entry.state()).isEqualTo(StepRunner.CONFIRMED);
        assertThat(entry.replaced()).containsExactly("mint-1");
        // A confirmed entry whose transaction failed its scripts does not count as finished.
        Journal stale = Journal.open(directory.resolve("stale.json"));
        stale.put(new Journal.Entry("mint", "mint-1", null, -1, List.of("seed#1"), StepRunner.CONFIRMED, List.of()));
        StepRunner.Step none = new StepRunner.Step("mint", Optional::empty, Optional::empty, () -> {
            throw new IllegalStateException("not built");
        });
        assertThat(runner(l1, stale, mining(l1)).finished(none)).isFalse();
    }

    @Test
    void aRecoveredEntryTakesItsInputsFromL1NotFromTheTransactionItReplaces() {
        // Codex 11: the journal's persisted transaction lost to a twin; the entry names the twin with the twin's own
        // inputs, no bytes or TTL, and keeps the persisted hash as replaced.
        FakeL1 l1 = new FakeL1();
        Journal journal = Journal.open(directory.resolve("journal.json"));
        journal.put(new Journal.Entry("mint", "mint-1", "mint-1".getBytes(), 50, List.of("seed#1", "fee#0"),
                StepRunner.PERSISTED, List.of()));
        l1.spends.put("twin", List.of("seed#1", "fee#7"));
        l1.mempool.put("twin", "twin".getBytes());
        l1.mine(1);
        String hash = runner(l1, journal, mining(l1)).run(mint(l1, "seed#1", new AtomicInteger(), 100));
        assertThat(hash).isEqualTo("twin");
        Journal.Entry entry = journal.get("mint").orElseThrow();
        assertThat(entry.inputs()).containsExactly("seed#1", "fee#7");
        assertThat(entry.ttl()).isEqualTo(-1);
        assertThat(entry.cbor()).isNull();
        assertThat(entry.replaced()).containsExactly("mint-1");
    }

    @Test
    void aJournalHoldsNoKeyAndSurvivesReopening() {
        Journal journal = Journal.open(directory.resolve("j.json"));
        journal.put(new Journal.Entry("seed-transaction", "ab", new byte[]{1, 2}, 7, List.of("x#0"),
                StepRunner.PERSISTED, List.of()));
        journal.field("seedTx", "ab");
        Journal reopened = Journal.open(directory.resolve("j.json"));
        assertThat(reopened.field("seedTx")).contains("ab");
        assertThat(reopened.get("seed-transaction").orElseThrow().cbor()).containsExactly(1, 2);
    }
}
