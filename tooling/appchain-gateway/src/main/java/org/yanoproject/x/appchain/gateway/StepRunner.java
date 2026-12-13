package org.yanoproject.x.appchain.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * ADR-072 D9 for one step: read L1 first, persist the signed transaction before broadcasting it, rebroadcast the same
 * bytes until it is on L1 at the stability depth, and replace it only once it is expired: when the block at the
 * stability depth below the tip has a slot at or past its TTL and the transaction is not in the chain up to that
 * block. The rule counts blocks and compares slots, so sparse blocks do not shorten it.
 */
public final class StepRunner {

    /** A built, signed transaction. */
    public record Signed(String hash, byte[] cbor, long ttl, List<String> inputs) {
        public Signed {
            cbor = cbor.clone();
            inputs = List.copyOf(inputs);
        }
    }

    /**
     * One step.
     *
     * @param done     the transaction that already did the step on L1 (I75), or empty
     * @param conflict why the step can no longer be done (its inputs went to another transaction), or empty
     * @param build    builds and signs the step's transaction from the current L1 state
     */
    public record Step(String name, Supplier<Optional<String>> done, Supplier<Optional<String>> conflict,
                       Supplier<Signed> build) {
    }

    /** What the runner did, for the operator's output and for tests that stop it at a point. */
    public interface Listener {
        void on(String step, String event, String txHash);
    }

    /** The step cannot complete; the message names the remedy. */
    public static final class StepRefused extends RuntimeException {
        public StepRefused(String message) {
            super(message);
        }
    }

    public static final String PERSISTED = "persisted";
    public static final String BROADCAST = "broadcast";
    public static final String CONFIRMED = "confirmed";
    /** A listener event: the transaction was included with failed scripts (phase 2). */
    public static final String FAILED = "failed";

    private final GatewayL1 l1;
    private final Journal journal;
    private final int depth;
    private final long pollMillis;
    private final long timeoutMillis;
    private final Listener listener;

    public StepRunner(GatewayL1 l1, Journal journal, int depth, long pollMillis, long timeoutMillis,
                      Listener listener) {
        this.l1 = l1;
        this.journal = journal;
        this.depth = depth;
        this.pollMillis = pollMillis;
        this.timeoutMillis = timeoutMillis;
        this.listener = listener;
    }

    /**
     * Whether the step needs nothing more: its confirmed journal entry is on L1, or L1 shows it done. Nothing is
     * written.
     */
    public boolean finished(Step step) {
        Optional<Journal.Entry> recorded = journal.get(step.name());
        if (recorded.isPresent() && CONFIRMED.equals(recorded.get().state()) && applied(recorded.get().txHash())) {
            return true;
        }
        return step.done().get().isPresent();
    }

    /** Runs the step to its stability depth; returns the hash of the transaction that did it. */
    public String run(Step step) {
        Optional<Journal.Entry> recorded = journal.get(step.name());
        // A confirmed entry whose transaction is on L1 names the step's own transaction, which a later holder of its
        // outputs (a settlement that moved them) does not replace.
        if (recorded.isPresent() && CONFIRMED.equals(recorded.get().state()) && applied(recorded.get().txHash())) {
            listener.on(step.name(), "done", recorded.get().txHash());
            return awaitStable(step.name(), recorded.get().txHash());
        }
        Optional<String> done = step.done().get();
        if (done.isPresent()) {
            String hash = done.get();
            if (recorded.isEmpty() || !recorded.get().txHash().equals(hash) || !CONFIRMED.equals(recorded.get().state())) {
                List<String> replaced = new ArrayList<>(recorded.map(Journal.Entry::replaced).orElse(List.of()));
                if (recorded.isPresent() && !recorded.get().txHash().equals(hash)) replaced.add(recorded.get().txHash());
                journal.put(recorded.filter(e -> e.txHash().equals(hash)).map(e -> e.withState(CONFIRMED))
                        .orElseGet(() -> recovered(step.name(), hash, replaced)));
            }
            listener.on(step.name(), "done", hash);
            return awaitStable(step.name(), hash);
        }
        Journal.Entry entry = recorded.filter(e -> e.cbor() != null).orElse(null);
        List<String> replaced = new ArrayList<>(recorded.map(Journal.Entry::replaced).orElse(List.of()));
        long deadline = System.currentTimeMillis() + timeoutMillis;
        String lastRefusal = null;
        while (true) {
            if (entry == null) {
                Optional<String> conflict = step.conflict().get();
                if (conflict.isPresent()) throw new StepRefused(step.name() + ": " + conflict.get());
                Signed signed;
                try {
                    signed = step.build().get();
                } catch (StepRefused refused) {
                    throw refused;
                } catch (RuntimeException unbuildable) {
                    // Nothing was persisted or broadcast; a rerun builds the step again.
                    throw new StepRefused(step.name() + ": the transaction could not be built: "
                            + rootMessage(unbuildable));
                }
                entry = new Journal.Entry(step.name(), signed.hash(), signed.cbor(), signed.ttl(), signed.inputs(),
                        PERSISTED, replaced);
                journal.put(entry);
                listener.on(step.name(), PERSISTED, entry.txHash());
            }
            Optional<GatewayL1.Transaction> onChain = l1.transaction(entry.txHash());
            if (onChain.isPresent() && !onChain.get().valid()) {
                // Included with failed scripts (phase 2): L1 took only the collateral, so the step's inputs, a seed
                // included, are unspent. The journal keeps the failed hash as replaced and no bytes, so the next run
                // builds a replacement; its conflict check and evaluation decide.
                listener.on(step.name(), FAILED, entry.txHash());
                replaced.add(entry.txHash());
                done = step.done().get();
                if (done.isPresent()) {
                    journal.put(recovered(step.name(), done.get(), replaced));
                    return awaitStable(step.name(), done.get());
                }
                journal.put(new Journal.Entry(step.name(), entry.txHash(), null, -1, entry.inputs(), FAILED,
                        List.copyOf(replaced)));
                throw new StepRefused(phaseTwo(step.name(), entry.txHash()));
            }
            if (onChain.isPresent()) {
                if (!CONFIRMED.equals(entry.state())) journal.put(entry.withState(BROADCAST));
                return awaitStable(step.name(), entry.txHash());
            }
            if (expired(entry)) {
                listener.on(step.name(), "expired", entry.txHash());
                replaced.add(entry.txHash());
                // The step may have been done by the expired transaction's twin, or its inputs taken.
                done = step.done().get();
                if (done.isPresent()) {
                    journal.put(recovered(step.name(), done.get(), replaced));
                    return awaitStable(step.name(), done.get());
                }
                entry = null;
                continue;
            }
            try {
                l1.submit(entry.cbor());
                lastRefusal = null;
            } catch (RuntimeException refused) {
                // Already known, or not valid yet: the same bytes are tried again until expiry decides.
                lastRefusal = refused.getMessage();
            }
            if (!BROADCAST.equals(entry.state())) {
                entry = entry.withState(BROADCAST);
                journal.put(entry);
            }
            listener.on(step.name(), BROADCAST, entry.txHash());
            if (System.currentTimeMillis() > deadline) {
                throw new StepRefused(step.name() + ": transaction " + entry.txHash() + " is not on L1 yet"
                        + (lastRefusal == null ? "" : " (L1 refused it: " + lastRefusal + ")")
                        + "; run the command again, which rebroadcasts the same transaction until it lands or"
                        + " expires");
            }
            sleep();
        }
    }

    /**
     * Whether a transaction that is not on L1 can never land: the block {@code depth} below the tip has a slot at or
     * past its TTL, and the transaction is not in the chain up to that block.
     */
    public boolean expired(Journal.Entry entry) {
        if (entry.ttl() < 0) return false;
        GatewayL1.Tip tip = l1.tip();
        long height = tip.height() - depth;
        if (height < 0) return false;
        if (l1.blockSlot(height) < entry.ttl()) return false;
        Optional<GatewayL1.Transaction> tx = l1.transaction(entry.txHash());
        return tx.isEmpty() || tx.get().blockHeight() > height;
    }

    private String awaitStable(String step, String hash) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            Optional<GatewayL1.Transaction> tx = l1.transaction(hash);
            if (tx.isPresent() && !tx.get().valid()) throw new StepRefused(phaseTwo(step, hash));
            if (tx.isPresent() && l1.tip().height() - tx.get().blockHeight() >= depth) {
                Journal.Entry entry = journal.get(step).orElse(null);
                if (entry != null && !CONFIRMED.equals(entry.state())) journal.put(entry.withState(CONFIRMED));
                listener.on(step, CONFIRMED, hash);
                return hash;
            }
            if (System.currentTimeMillis() > deadline) {
                throw new StepRefused(step + ": transaction " + hash + " has not reached the stability depth ("
                        + depth + " blocks); run the command again");
            }
            sleep();
        }
    }

    /**
     * The entry for a transaction found on L1 rather than built here: its inputs come from L1, it has no bytes or TTL
     * of its own, and {@code replaced} keeps the hashes this journal tried before.
     */
    private Journal.Entry recovered(String step, String hash, List<String> replaced) {
        List<String> inputs = l1.transaction(hash).map(GatewayL1.Transaction::inputs).orElse(List.of());
        return new Journal.Entry(step, hash, null, -1, inputs, CONFIRMED, List.copyOf(replaced));
    }

    private static String phaseTwo(String step, String hash) {
        return step + ": transaction " + hash + " failed its scripts on L1 (phase 2); only its collateral was taken."
                + " Run the command again to build a replacement";
    }

    /** Whether L1 applied the transaction: included, with its scripts passing. */
    private boolean applied(String hash) {
        return l1.transaction(hash).map(GatewayL1.Transaction::valid).orElse(false);
    }

    private void sleep() {
        try {
            Thread.sleep(pollMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StepRefused("interrupted");
        }
    }

    private static String rootMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String message = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
        return message.length() > 600 ? message.substring(0, 600) + " ..." : message;
    }
}
