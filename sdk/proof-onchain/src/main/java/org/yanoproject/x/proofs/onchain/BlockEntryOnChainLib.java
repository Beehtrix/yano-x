package org.yanoproject.x.proofs.onchain;

import org.julclang.core.types.JulcList;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * The per-block entry on-chain (ADR-071 D1–D3): its key, its MPF inclusion under an authenticated state root, and
 * its value. Shared by the message-root, outcome and historical-state verifiers.
 *
 * <p>The key is derived from the height, {@code "~yano/finalized-block-messages/v1/block/" || uint64-be(height)};
 * no verifier takes a key from its input (I11). The value is
 * {@code [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]} in canonical
 * CBOR.</p>
 */
@OnchainLibrary
public final class BlockEntryOnChainLib {
    public static final long MAX_HEIGHT = 9223372036854775807L;
    /** The largest message count of an entry, as {@code AppChainConfig.MAX_BLOCK_MESSAGES}. */
    public static final long MAX_MESSAGES = 10000;
    /** The largest outcome count of an entry, as {@code OutcomeKeys.MAX_OUTCOMES_PER_BLOCK}. */
    public static final long MAX_OUTCOMES = 1048576;
    /** ASCII {@code ~yano/finalized-block-messages/v1/block/}: the entry namespace followed by {@code block/}. */
    static final byte[] ENTRY_KEY_PREFIX = new byte[] {
            0x7e, 0x79, 0x61, 0x6e, 0x6f, 0x2f, 0x66, 0x69, 0x6e, 0x61, 0x6c, 0x69,
            0x7a, 0x65, 0x64, 0x2d, 0x62, 0x6c, 0x6f, 0x63, 0x6b, 0x2d, 0x6d, 0x65,
            0x73, 0x73, 0x61, 0x67, 0x65, 0x73, 0x2f, 0x76, 0x31, 0x2f, 0x62, 0x6c,
            0x6f, 0x63, 0x6b, 0x2f};

    /** The MPF inclusion proof of an entry: its value and path, without a key. */
    public record EntryProof(byte[] value, byte[] leafSuffix, JulcList<MpfOnChainVerifier.InclusionFold> folds) { }

    /**
     * A decoded entry; {@code valid} is false, and the other fields meaningless, for anything but the canonical
     * shape.
     */
    public record Entry(byte[] messagesRoot, BigInteger messageCount, byte[] outcomesRoot, BigInteger outcomeCount,
                        BigInteger timestampMs, byte[] parentStateRoot, boolean valid) { }

    private record UInt(BigInteger value, long next) { }

    private BlockEntryOnChainLib() {
    }

    /** The entry key for {@code height}: namespace || "block/" || uint64-be height. */
    public static byte[] entryKey(BigInteger height) {
        return Builtins.appendByteString(ENTRY_KEY_PREFIX, Builtins.integerToByteString(true, 8, height));
    }

    /**
     * True when {@code proof} is the MPF inclusion of an entry at {@code entryKey(height)} under {@code stateRoot}, for
     * a height in {@code 1..2^63-1}. The value is not decoded here.
     */
    public static boolean entryAt(EntryProof proof, BigInteger height, byte[] stateRoot) {
        return Builtins.lengthOfByteString(stateRoot) == 32
                && height.signum() > 0
                && height.compareTo(BigInteger.valueOf(MAX_HEIGHT)) <= 0
                && MpfOnChainVerifier.verifyInclusion(new MpfOnChainVerifier.Proof(entryKey(height), proof.value(),
                proof.leafSuffix(), proof.folds()), stateRoot);
    }

    /**
     * Decodes a canonical entry: a 7-item array of version 1, three 32-byte strings at positions 1, 3 and 6 and
     * unsigned integers at 2, 4 and 5, with nothing after it. As the Java {@code BlockRecord} and the payments client,
     * it refuses a message count above {@link #MAX_MESSAGES}, an outcome count above {@link #MAX_OUTCOMES}, and an
     * outcome count of zero with an outcomes root other than 32 zero bytes.
     */
    public static Entry decode(byte[] value) {
        long length = Builtins.lengthOfByteString(value);
        if (length < 107 || Builtins.indexByteString(value, 0) != 135
                || Builtins.indexByteString(value, 1) != 1
                || !digestAt(value, 2)) {
            return invalid();
        }
        byte[] messagesRoot = Builtins.sliceByteString(4, 32, value);
        UInt messageCount = readUInt(value, 36);
        if (!digestAt(value, messageCount.next())) {
            return invalid();
        }
        byte[] outcomesRoot = Builtins.sliceByteString(messageCount.next() + 2, 32, value);
        UInt outcomeCount = readUInt(value, messageCount.next() + 34);
        UInt timestamp = readUInt(value, outcomeCount.next());
        if (messageCount.value().signum() < 0 || outcomeCount.value().signum() < 0
                || timestamp.value().signum() < 0
                || !digestAt(value, timestamp.next())
                || timestamp.next() + 34 != length) {
            return invalid();
        }
        if (messageCount.value().compareTo(BigInteger.valueOf(MAX_MESSAGES)) > 0
                || outcomeCount.value().compareTo(BigInteger.valueOf(MAX_OUTCOMES)) > 0) {
            return invalid();
        }
        if (outcomeCount.value().signum() == 0
                && !Builtins.equalsByteString(outcomesRoot, Builtins.integerToByteString(true, 32, 0))) {
            return invalid();
        }
        return new Entry(messagesRoot, messageCount.value(), outcomesRoot, outcomeCount.value(), timestamp.value(),
                Builtins.sliceByteString(timestamp.next() + 2, 32, value), true);
    }

    /** A canonical 32-byte string header ({@code 0x58 0x20}) at {@code offset}, with its 32 bytes inside. */
    private static boolean digestAt(byte[] value, long offset) {
        return offset >= 0 && offset + 34 <= Builtins.lengthOfByteString(value)
                && Builtins.indexByteString(value, offset) == 88
                && Builtins.indexByteString(value, offset + 1) == 32;
    }

    private static Entry invalid() {
        return new Entry(Builtins.emptyByteString(), BigInteger.valueOf(-1), Builtins.emptyByteString(),
                BigInteger.valueOf(-1), BigInteger.valueOf(-1), Builtins.emptyByteString(), false);
    }

    /** A canonical (shortest-form) unsigned integer below 2^63 at {@code offset}; {@code -1} past the end otherwise. */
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
