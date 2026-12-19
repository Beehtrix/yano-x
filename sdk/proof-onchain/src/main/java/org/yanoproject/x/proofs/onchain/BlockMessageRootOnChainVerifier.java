package org.yanoproject.x.proofs.onchain;

import org.julclang.core.types.JulcList;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * Bounded nested proof of a finalized message (ADR-071 D1, D11): MPF inclusion of the block's entry under an
 * authenticated state root, then the binary message path to the entry's {@code messagesRoot}.
 *
 * <p>The entry key is derived from the claimed height ({@link BlockEntryOnChainLib#entryKey}),
 * {@code "~yano/finalized-block-messages/v1/block/" || uint64-be(height)}; the claim carries no key (I11). The
 * entry value is {@code [1, messagesRoot, messageCount, outcomesRoot, outcomeCount, timestampMs, parentStateRoot]};
 * its {@code messageCount} bounds the message index and the path length.</p>
 */
@OnchainLibrary
public final class BlockMessageRootOnChainVerifier {
    public static final long MAX_MESSAGES = 10000;
    public static final long MAX_PATH_DEPTH = 14;
    public static final long MAX_HEIGHT = 9223372036854775807L;

    public record Claim(BlockEntryOnChainLib.EntryProof entryProof, BigInteger height, byte[] messageId,
                        BigInteger messageIndex, JulcList<byte[]> siblings) { }

    private BlockMessageRootOnChainVerifier() {
    }

    /** Verify the nested proof after the calling validator authenticates {@code stateRoot}. */
    public static boolean verifyAtRoot(Claim claim, byte[] stateRoot) {
        if (!BlockEntryOnChainLib.entryAt(claim.entryProof(), claim.height(), stateRoot)) {
            return false;
        }
        BlockEntryOnChainLib.Entry entry = BlockEntryOnChainLib.decode(claim.entryProof().value());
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
        return BlockEntryOnChainLib.entryKey(height);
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
}
