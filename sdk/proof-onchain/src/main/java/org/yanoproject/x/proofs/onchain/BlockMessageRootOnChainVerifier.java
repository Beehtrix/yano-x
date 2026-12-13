package org.yanoproject.x.proofs.onchain;

import org.julclang.core.types.JulcList;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * Bounded nested proof of a finalized message (ADR-071 D1, D11): MPF inclusion of the block's entry under an
 * authenticated state root, then the binary message path to the entry's {@code messagesRoot}.
 *
 * <p>The entry key is derived here from the claimed height, {@code "~yano/finalized-block-messages/v1/block/" ||
 * uint64-be(height)}; the claim carries no key (I11). The entry value is
 * {@code [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]}; its
 * {@code messageCount} bounds the message index and the path length.</p>
 */
@OnchainLibrary
public final class BlockMessageRootOnChainVerifier {
    public static final long MAX_MESSAGES = 10000;
    public static final long MAX_PATH_DEPTH = 14;
    public static final long MAX_HEIGHT = 9223372036854775807L;
    /** ASCII {@code ~yano/finalized-block-messages/v1/block/}: the entry namespace followed by {@code block/}. */
    static final byte[] BLOCK_KEY_PREFIX = new byte[] {
            0x7e, 0x79, 0x61, 0x6e, 0x6f, 0x2f, 0x66, 0x69, 0x6e, 0x61, 0x6c, 0x69,
            0x7a, 0x65, 0x64, 0x2d, 0x62, 0x6c, 0x6f, 0x63, 0x6b, 0x2d, 0x6d, 0x65,
            0x73, 0x73, 0x61, 0x67, 0x65, 0x73, 0x2f, 0x76, 0x31, 0x2f, 0x62, 0x6c,
            0x6f, 0x63, 0x6b, 0x2f};

    /** The MPF inclusion proof of the entry: its value and path, without a key. */
    public record EntryProof(byte[] value, byte[] leafSuffix, JulcList<MpfOnChainVerifier.InclusionFold> folds) { }

    public record Claim(EntryProof entryProof, BigInteger height, byte[] messageId, BigInteger messageIndex,
                        JulcList<byte[]> siblings) { }
    private record UInt(BigInteger value, long next) { }
    private record Entry(byte[] messagesRoot, BigInteger messageCount, boolean valid) { }

    private BlockMessageRootOnChainVerifier() {
    }

    /** Verify the nested proof after the calling validator authenticates {@code stateRoot}. */
    public static boolean verifyAtRoot(Claim claim, byte[] stateRoot) {
        if (Builtins.lengthOfByteString(stateRoot) != 32
                || claim.height().signum() <= 0
                || claim.height().compareTo(BigInteger.valueOf(MAX_HEIGHT)) > 0
                || !MpfOnChainVerifier.verifyInclusion(new MpfOnChainVerifier.Proof(blockKey(claim.height()),
                claim.entryProof().value(), claim.entryProof().leafSuffix(), claim.entryProof().folds()),
                stateRoot)) {
            return false;
        }
        Entry entry = decodeEntry(claim.entryProof().value());
        long count = entry.messageCount().longValue();
        long index = claim.messageIndex().longValue();
        if (!entry.valid()
                || count < 1 || count > MAX_MESSAGES || index < 0 || index >= count
                || Builtins.lengthOfByteString(claim.messageId()) != 32
                || claim.siblings().size() != pathLength(count)
                || claim.siblings().size() > MAX_PATH_DEPTH) {
            return false;
        }
        byte[] node = claim.messageId();
        long width = count;
        boolean valid = true;
        for (byte[] sibling : claim.siblings()) {
            if (Builtins.lengthOfByteString(sibling) != 32) {
                valid = false;
                break;
            }
            boolean duplicatedLast = width % 2 == 1 && index == width - 1;
            if (duplicatedLast && !Builtins.equalsByteString(node, sibling)) {
                valid = false;
                break;
            }
            node = index % 2 == 0 ? parent(node, sibling) : parent(sibling, node);
            index /= 2;
            width = (width + 1) / 2;
        }
        return valid && width == 1 && Builtins.equalsByteString(node, entry.messagesRoot());
    }

    /** The entry key for {@code height}: namespace || "block/" || uint64-be height. */
    public static byte[] blockKey(BigInteger height) {
        return Builtins.appendByteString(BLOCK_KEY_PREFIX, Builtins.integerToByteString(true, 8, height));
    }

    /**
     * Reads {@code messagesRoot} and {@code messageCount} from a canonical entry: a 7-item array of version 1, three
     * 32-byte strings at positions 1, 3 and 6 and unsigned integers at 2, 4 and 5, with nothing after it.
     */
    private static Entry decodeEntry(byte[] value) {
        long length = Builtins.lengthOfByteString(value);
        if (length < 107 || Builtins.indexByteString(value, 0) != 135
                || Builtins.indexByteString(value, 1) != 1) {
            return invalidEntry();
        }
        if (!digestAt(value, 2)) {
            return invalidEntry();
        }
        byte[] messagesRoot = Builtins.sliceByteString(4, 32, value);
        UInt messageCount = readUInt(value, 36);
        if (!digestAt(value, messageCount.next())) {
            return invalidEntry();
        }
        UInt outcomeCount = readUInt(value, messageCount.next() + 34);
        UInt timestamp = readUInt(value, outcomeCount.next());
        if (outcomeCount.value().signum() < 0 || timestamp.value().signum() < 0
                || !digestAt(value, timestamp.next())) {
            return invalidEntry();
        }
        return new Entry(messagesRoot, messageCount.value(),
                timestamp.next() + 34 == length && messageCount.value().signum() >= 0
                        && messageCount.value().compareTo(BigInteger.valueOf(MAX_MESSAGES)) <= 0);
    }

    /** A canonical 32-byte string header ({@code 0x58 0x20}) at {@code offset}, with its 32 bytes inside. */
    private static boolean digestAt(byte[] value, long offset) {
        return offset >= 0 && offset + 34 <= Builtins.lengthOfByteString(value)
                && Builtins.indexByteString(value, offset) == 88
                && Builtins.indexByteString(value, offset + 1) == 32;
    }

    private static long pathLength(long count) {
        long result = 0;
        long width = count;
        while (width > 1) {
            result += 1;
            width = (width + 1) / 2;
        }
        return result;
    }

    private static byte[] parent(byte[] left, byte[] right) {
        return Builtins.blake2b_256(Builtins.appendByteString(left, right));
    }

    private static Entry invalidEntry() {
        return new Entry(Builtins.emptyByteString(), BigInteger.valueOf(-1), false);
    }

    private static UInt readUInt(byte[] encoded, long offset) {
        long length = Builtins.lengthOfByteString(encoded);
        if (offset < 0 || offset >= length) return new UInt(BigInteger.valueOf(-1), length + 1);
        long head = Builtins.indexByteString(encoded, offset);
        if (head < 24) return new UInt(BigInteger.valueOf(head), offset + 1);
        if (head == 24 && offset + 2 <= length) {
            long value = Builtins.indexByteString(encoded, offset + 1);
            return value >= 24 ? new UInt(BigInteger.valueOf(value), offset + 2)
                    : new UInt(BigInteger.valueOf(-1), length + 1);
        }
        if (head == 25 && offset + 3 <= length) {
            long value = Builtins.indexByteString(encoded, offset + 1) * 256
                    + Builtins.indexByteString(encoded, offset + 2);
            return value >= 256 ? new UInt(BigInteger.valueOf(value), offset + 3)
                    : new UInt(BigInteger.valueOf(-1), length + 1);
        }
        if (head == 26 && offset + 5 <= length) {
            long value = Builtins.indexByteString(encoded, offset + 1) * 16777216
                    + Builtins.indexByteString(encoded, offset + 2) * 65536
                    + Builtins.indexByteString(encoded, offset + 3) * 256
                    + Builtins.indexByteString(encoded, offset + 4);
            return value >= 65536 ? new UInt(BigInteger.valueOf(value), offset + 5)
                    : new UInt(BigInteger.valueOf(-1), length + 1);
        }
        if (head == 27 && offset + 9 <= length) {
            long high = Builtins.indexByteString(encoded, offset + 1);
            long value = high * 72057594037927936L
                    + Builtins.indexByteString(encoded, offset + 2) * 281474976710656L
                    + Builtins.indexByteString(encoded, offset + 3) * 1099511627776L
                    + Builtins.indexByteString(encoded, offset + 4) * 4294967296L
                    + Builtins.indexByteString(encoded, offset + 5) * 16777216L
                    + Builtins.indexByteString(encoded, offset + 6) * 65536L
                    + Builtins.indexByteString(encoded, offset + 7) * 256L
                    + Builtins.indexByteString(encoded, offset + 8);
            return high < 128 && value >= 4294967296L
                    ? new UInt(BigInteger.valueOf(value), offset + 9)
                    : new UInt(BigInteger.valueOf(-1), length + 1);
        }
        return new UInt(BigInteger.valueOf(-1), length + 1);
    }
}
