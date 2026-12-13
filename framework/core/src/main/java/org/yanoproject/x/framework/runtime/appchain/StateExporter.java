package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.publication.ChangeSetHeader;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.Checkpoints;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationFormat;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.StateEntry;

import java.io.OutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Exports this node's own published state (ADR-059 §7 framework addition 14): the change set between two retained
 * roots and the checkpoint at one root, written through the {@code framework/publication} codecs, so every member
 * that exports the same transition writes the same bytes.
 *
 * <p>An export reads the committed MPF node graph without a lock. It holds export leases on the heights it reads,
 * which proof pruning honors under its write lock; the bootstrap's zero root is the synthetic empty trie and needs no
 * lease. A checkpoint, exported after its advance is L1-stable, runs under the {@link #lease} its caller took when the
 * advance was built or verified.</p>
 *
 * <p>Only the MPF state commitment profile publishes state.</p>
 */
public final class StateExporter {
    /** Change-set exports lease their own heights for the export alone; this bounds a lease never closed. */
    private static final long EXPORT_LEASE_BLOCKS = 1_000_000;
    private static final byte[] ZERO_ROOT = new byte[32];

    private final AppLedgerStore ledger;
    private final MpfAuthenticatedStateBackend backend;
    private final MpfTrieWalker walker;

    StateExporter(AppLedgerStore ledger, MpfAuthenticatedStateBackend backend) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.walker = new MpfTrieWalker(backend.nodes());
    }

    /** A held export lease. */
    public interface Lease extends AutoCloseable {
        /** The height whose state the lease keeps. */
        long height();

        /** True while pruning still honors it; false once closed, or once the committed tip passes its deadline. */
        boolean active();

        /** The last committed tip at which the lease still holds. */
        long expiresAfterTip();

        @Override
        void close();
    }

    /**
     * Leases {@code height} until it is closed or the tip has advanced {@code maxAgeBlocks} past the current tip
     * (for a checkpoint lease, about two checkpoint intervals).
     *
     * @throws IllegalStateException when the height is no longer provable on this node
     */
    public Lease lease(long height, long maxAgeBlocks) {
        MpfAuthenticatedStateBackend.ExportLease lease = backend.acquireExportLease(height, maxAgeBlocks);
        return new Lease() {
            @Override public long height() { return lease.height(); }
            @Override public boolean active() { return lease.active(); }
            @Override public long expiresAfterTip() { return lease.expiresAfterTip(); }
            @Override public void close() { lease.close(); }
        };
    }

    /**
     * Writes the change set from the root at {@code baseHeight} to the root at {@code targetHeight} and returns its
     * digest. {@code baseHeight} 0 with the zero root is the bootstrap's empty trie. Both roots must equal the
     * caller's expectation (the spent anchor's root and the target's), or the export is refused.
     *
     * @throws IllegalStateException when a height is no longer retained, a root differs, or a leaf is keyless
     */
    public ObjectDigest writeChangeSet(PublicationIdentity identity, DisclosureRules rules,
                                       long baseHeight, byte[] baseRoot, long targetHeight, byte[] targetRoot,
                                       OutputStream out) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(out, "out");
        if (targetHeight < baseHeight) {
            throw new IllegalArgumentException("target height precedes the base height");
        }
        boolean emptyBase = baseHeight == 0;
        if (emptyBase && !Arrays.equals(baseRoot, ZERO_ROOT)) {
            throw new IllegalArgumentException("height 0 is the empty trie, with the zero root");
        }
        try (Lease target = lease(targetHeight, EXPORT_LEASE_BLOCKS);
             Lease base = emptyBase ? null : lease(baseHeight, EXPORT_LEASE_BLOCKS)) {
            requireRoot(targetHeight, targetRoot);
            if (!emptyBase) {
                requireRoot(baseHeight, baseRoot);
            }
            long[] count = {0};
            changes(baseRoot, targetRoot, rules, entry -> count[0]++);
            ChangeSetHeader header = new ChangeSetHeader(identity, baseRoot, targetRoot, rules, count[0]);
            ObjectDigest digest = ChangeSets.write(out, header, sink -> changes(baseRoot, targetRoot, rules, sink));
            requireActive(target, base);
            return digest;
        }
    }

    /**
     * Writes the checkpoint at the height {@code lease} holds: its parts through {@code parts}, and returns its
     * manifest. The export runs under the caller's lease and its deadline (for a checkpoint, about two checkpoint
     * intervals from when the advance was built or verified), never a lease of its own.
     *
     * @throws IllegalStateException when the lease is no longer active, the root differs, or a disclosed entry is
     *                               keyless or out of bounds
     */
    public CheckpointManifest writeCheckpoint(PublicationIdentity identity, DisclosureRules rules, Lease lease,
                                              byte[] root, Checkpoints.PartSink parts) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(lease, "lease");
        if (!lease.active()) {
            throw new IllegalStateException("the checkpoint lease at height " + lease.height()
                    + " is no longer active");
        }
        requireRoot(lease.height(), root);
        CheckpointManifest manifest = Checkpoints.write(identity, root, rules,
                action -> walker.entries(root, entry -> action.accept(published(entry, rules))), parts);
        requireActive(lease, null);
        return manifest;
    }

    private void changes(byte[] base, byte[] target, DisclosureRules rules, Consumer<? super StateEntry> sink) {
        walker.diff(base, target, change -> sink.accept(change.after() == null
                ? new StateEntry.Delete(change.path())
                : published(change.after(), rules)));
    }

    static StateEntry published(MpfTrieWalker.Entry entry, DisclosureRules rules) {
        if (entry.key() == null) {
            // Without the key nothing can say whether the entry is disclosed: fail closed.
            throw new IllegalStateException("keyless MPF leaf at path " + HexFormat.of().formatHex(entry.path())
                    + "; the export cannot apply the disclosure rules");
        }
        if (!rules.discloses(entry.key())) {
            return new StateEntry.Redacted(entry.path(), Blake2bUtil.blake2bHash256(entry.value()));
        }
        if (entry.key().length > PublicationFormat.MAX_KEY_BYTES) {
            throw new IllegalStateException("disclosed key " + HexFormat.of().formatHex(entry.key()) + " is "
                    + entry.key().length + " bytes; the limit is " + PublicationFormat.MAX_KEY_BYTES);
        }
        if (entry.value().length > PublicationFormat.MAX_VALUE_BYTES) {
            throw new IllegalStateException("disclosed value of key " + HexFormat.of().formatHex(entry.key())
                    + " is " + entry.value().length + " bytes; the limit is " + PublicationFormat.MAX_VALUE_BYTES);
        }
        return new StateEntry.Full(entry.key(), entry.value());
    }

    private void requireRoot(long height, byte[] expected) {
        byte[] actual = ledger.block(height).map(AppBlock::stateRoot).orElseThrow(() ->
                new IllegalStateException("no committed block at height " + height));
        if (!Arrays.equals(actual, expected)) {
            throw new IllegalStateException("the committed root at height " + height + " differs from the expected");
        }
    }

    private static void requireActive(Lease first, Lease second) {
        if (!first.active() || second != null && !second.active()) {
            throw new IllegalStateException("an export lease expired during the export");
        }
    }
}
