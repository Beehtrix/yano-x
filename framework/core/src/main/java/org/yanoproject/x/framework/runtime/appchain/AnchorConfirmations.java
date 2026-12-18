package org.yanoproject.x.framework.runtime.appchain;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The anchor confirmation journal: a bounded, restart-safe ledger metadata record of the confirmed anchors, oldest
 * first, that metadata and script anchors share. L1 rollbacks rewind it, and L1 evidence reconciliation (ADR-038 D8b)
 * drops the L1 block hash of a confirmation that is no longer on L1's canonical chain. Version 2 also records each
 * entry's L1 inclusion block hash (ADR-038 D8a); version 1 journals still decode, as legacy entries without one.
 *
 * <p>The newest canonical confirmation ({@link #newestConfirmed}) is the one source for every reader that names the
 * latest anchor or acts on it: the anchor commitment, evidence, retention and snapshot manifests.
 */
public final class AnchorConfirmations {

    /** The ledger metadata key of the journal. */
    public static final String META_KEY = "anchor_confirmation_history_v1";
    public static final int MAX_ENTRIES = 256;
    public static final int MAX_TX_HASH_BYTES = 1_024;
    private static final int MAGIC_V1 = 0x59414831; // YAH1
    private static final int MAGIC = 0x59414832; // YAH2
    private static final int MAX_ENCODED_BYTES = 512 * 1_024;

    /**
     * One confirmed anchor. {@code blockHash} is the anchored app block's hash; {@code l1BlockHash} is the L1
     * inclusion block's hash, or null for a legacy entry that recorded only the inclusion slot, or for a
     * confirmation that is no longer on L1's canonical chain.
     */
    public record Confirmation(long fromHeight, long toHeight, String txHash, long l1Slot,
                               byte[] blockHash, byte[] l1BlockHash) {
    }

    private AnchorConfirmations() {
    }

    /**
     * The journal's newest confirmation of the anchor at exactly {@code height}, if it is still on L1's canonical chain
     * as far as this node knows: an entry without an L1 block hash is not reported as confirmed. Several entries share
     * a height when a script-anchor heartbeat re-anchors it in a new transaction, which spends the thread output of
     * the one before; the latest canonical one wins. Empty for a missing or unreadable journal.
     */
    public static Optional<Confirmation> confirmedAt(byte[] encoded, long height) {
        if (height <= 0) {
            return Optional.empty();
        }
        Confirmation found = null;
        for (Confirmation value : readable(encoded)) {
            if (value.toHeight() == height && value.l1BlockHash() != null) {
                found = value;
            }
        }
        return Optional.ofNullable(found);
    }

    /**
     * The newest confirmation of the journal that still has its L1 block hash (see {@link #confirmedAt}): the highest
     * height, and of entries at that height the latest in the journal, which is oldest first. Empty for none, a missing
     * journal or an unreadable one.
     */
    public static Optional<Confirmation> newestConfirmed(byte[] encoded) {
        Confirmation newest = null;
        for (Confirmation value : readable(encoded)) {
            if (value.l1BlockHash() != null && (newest == null || value.toHeight() >= newest.toHeight())) {
                newest = value;
            }
        }
        return Optional.ofNullable(newest);
    }

    /** The height of {@link #newestConfirmed}, or 0 for none. */
    public static long newestConfirmedHeight(byte[] encoded) {
        return newestConfirmed(encoded).map(Confirmation::toHeight).orElse(0L);
    }

    /** The journal's entries, or none when it is missing or cannot be decoded: such a journal confirms no anchor. */
    private static List<Confirmation> readable(byte[] encoded) {
        if (encoded == null || encoded.length == 0) {
            return List.of();
        }
        try {
            return decode(encoded);
        } catch (IllegalArgumentException unreadable) {
            return List.of();
        }
    }

    public static byte[] encode(List<Confirmation> history) {
        Objects.requireNonNull(history, "history");
        if (history.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("Anchor confirmation history is too large");
        }
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(history.size());
                for (Confirmation entry : history) {
                    byte[] tx = entry.txHash().getBytes(StandardCharsets.UTF_8);
                    byte[] hash = entry.blockHash();
                    if (tx.length == 0 || tx.length > MAX_TX_HASH_BYTES
                            || hash == null || hash.length != 32) {
                        throw new IllegalArgumentException("Invalid anchor confirmation history entry");
                    }
                    byte[] l1Hash = entry.l1BlockHash();
                    if (l1Hash != null && l1Hash.length != 32) {
                        throw new IllegalArgumentException("Invalid anchor confirmation history entry");
                    }
                    out.writeLong(entry.fromHeight());
                    out.writeLong(entry.toHeight());
                    out.writeLong(entry.l1Slot());
                    out.writeInt(tx.length);
                    out.write(tx);
                    out.write(hash);
                    out.writeBoolean(l1Hash != null);
                    if (l1Hash != null) {
                        out.write(l1Hash);
                    }
                }
            }
            byte[] encoded = bytes.toByteArray();
            if (encoded.length > MAX_ENCODED_BYTES) {
                throw new IllegalArgumentException("Anchor confirmation history encoding is too large");
            }
            return encoded;
        } catch (IOException impossible) {
            throw new IllegalStateException("Anchor confirmation history encoding failed", impossible);
        }
    }

    public static List<Confirmation> decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("Anchor confirmation history encoding is too large");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            int magic = in.readInt();
            if (magic != MAGIC && magic != MAGIC_V1) {
                throw new IllegalArgumentException("Invalid anchor confirmation history magic");
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new IllegalArgumentException("Invalid anchor confirmation history count");
            }
            List<Confirmation> history = new ArrayList<>(count);
            long previousSlot = -1;
            for (int i = 0; i < count; i++) {
                long from = in.readLong();
                long to = in.readLong();
                long slot = in.readLong();
                int txLength = in.readInt();
                if (from < 0 || to < from || slot <= 0 || slot < previousSlot
                        || txLength <= 0 || txLength > MAX_TX_HASH_BYTES) {
                    throw new IllegalArgumentException("Invalid anchor confirmation history entry");
                }
                byte[] tx = in.readNBytes(txLength);
                byte[] hash = in.readNBytes(32);
                if (tx.length != txLength || hash.length != 32) {
                    throw new IllegalArgumentException("Truncated anchor confirmation history");
                }
                byte[] l1Hash = null;
                if (magic == MAGIC && in.readBoolean()) {
                    l1Hash = in.readNBytes(32);
                    if (l1Hash.length != 32) {
                        throw new IllegalArgumentException("Truncated anchor confirmation history");
                    }
                }
                history.add(new Confirmation(from, to,
                        new String(tx, StandardCharsets.UTF_8), slot, hash, l1Hash));
                previousSlot = slot;
            }
            if (in.read() != -1) {
                throw new IllegalArgumentException("Trailing anchor confirmation history data");
            }
            return List.copyOf(history);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Invalid anchor confirmation history", failure);
        }
    }
}
