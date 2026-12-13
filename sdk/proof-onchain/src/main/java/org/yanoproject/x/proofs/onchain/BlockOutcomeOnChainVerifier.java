package org.yanoproject.x.proofs.onchain;

import org.julclang.core.types.JulcList;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * Proof of an application outcome (ADR-071 D2, D11, Q-C): MPF inclusion of the block's entry under an authenticated
 * state root, then the record's {@code ListCommitment} path to the entry's {@code outcomesRoot}.
 *
 * <p>The claim carries the record's fields, not its bytes; the verifier encodes the canonical
 * {@code OutcomeRecordV1} {@code [height, ordinal, source, lookupKey, body]} itself and hashes it with blake2b-256,
 * so a non-canonical encoding cannot be presented. The record's height is the claimed height, whose entry key is
 * derived here (I11), and its ordinal is the leaf index.</p>
 *
 * <p>The list commitment is the one {@code OutcomeKeys} uses: blake2b-256 over each 64-byte pair, an odd last node
 * passes through unchanged (an explicit {@link #PASS_THROUGH} step with an empty sibling), and the root is
 * {@code blake2b-256("yano:ox:list-root:v1" || u32be(count) || raw)}. The count is the entry's {@code outcomeCount},
 * never the claim's, and the path must have exactly the shape of that ordinal and count: each step's side is the one
 * the position fixes.</p>
 */
@OnchainLibrary
public final class BlockOutcomeOnChainVerifier {
    public static final long MAX_OUTCOMES = 1048576;
    public static final long MAX_PATH_DEPTH = 20;
    public static final long MAX_SOURCE_BYTES = 128;
    public static final long MAX_LOOKUP_KEY_BYTES = 64;
    public static final long MAX_BODY_BYTES = 16384;
    /** The sibling is on the left: the node is {@code blake2b-256(sibling || node)}. */
    public static final long LEFT = 0;
    /** The sibling is on the right: the node is {@code blake2b-256(node || sibling)}. */
    public static final long RIGHT = 1;
    /** The node is the unpaired last node of its level and passes through; the sibling is empty. */
    public static final long PASS_THROUGH = 2;
    /** ASCII {@code yano:ox:list-root:v1}, the outcome list commitment's domain. */
    static final byte[] LIST_DOMAIN = new byte[] {
            0x79, 0x61, 0x6e, 0x6f, 0x3a, 0x6f, 0x78, 0x3a, 0x6c, 0x69,
            0x73, 0x74, 0x2d, 0x72, 0x6f, 0x6f, 0x74, 0x3a, 0x76, 0x31};

    /** One level of the record's path, leaf first. */
    public record Step(BigInteger side, byte[] sibling) { }

    /**
     * An outcome claim. {@code source} is the record's source id as UTF-8 bytes; {@code path} is the record's
     * {@code ListCommitment} path, one step per level.
     */
    public record Claim(BlockEntryOnChainLib.EntryProof entryProof, BigInteger height, BigInteger ordinal,
                        byte[] source, byte[] lookupKey, byte[] body, JulcList<Step> path) { }

    private BlockOutcomeOnChainVerifier() {
    }

    /**
     * True when the claim proves a record of {@code expectedSource} and {@code expectedLookupKey} under
     * {@code stateRoot}, which the calling validator has authenticated. The caller reads the body from the claim.
     */
    public static boolean verifyAtRoot(Claim claim, byte[] stateRoot, byte[] expectedSource,
                                       byte[] expectedLookupKey) {
        return Builtins.equalsByteString(claim.source(), expectedSource)
                && Builtins.equalsByteString(claim.lookupKey(), expectedLookupKey)
                && verifyRecordAtRoot(claim, stateRoot);
    }

    /**
     * True when the claimed record is in the outcome list of the block at the claimed height under
     * {@code stateRoot}. It does not compare the source or lookup key: a caller that uses this directly compares them.
     */
    public static boolean verifyRecordAtRoot(Claim claim, byte[] stateRoot) {
        long sourceLength = Builtins.lengthOfByteString(claim.source());
        long lookupLength = Builtins.lengthOfByteString(claim.lookupKey());
        if (sourceLength < 1 || sourceLength > MAX_SOURCE_BYTES
                || lookupLength < 1 || lookupLength > MAX_LOOKUP_KEY_BYTES
                || Builtins.lengthOfByteString(claim.body()) > MAX_BODY_BYTES
                || claim.path().size() > MAX_PATH_DEPTH
                || !BlockEntryOnChainLib.entryAt(claim.entryProof(), claim.height(), stateRoot)) {
            return false;
        }
        BlockEntryOnChainLib.Entry entry = BlockEntryOnChainLib.decode(claim.entryProof().value());
        long count = entry.outcomeCount().longValue();
        long ordinal = claim.ordinal().longValue();
        if (!entry.valid() || count < 1 || count > MAX_OUTCOMES || ordinal < 0 || ordinal >= count) {
            return false;
        }
        byte[] node = recordHash(claim.height().longValue(), ordinal, claim.source(), claim.lookupKey(),
                claim.body());
        long position = ordinal;
        long width = count;
        boolean valid = true;
        for (Step step : claim.path()) {
            long side = step.side().longValue();
            long expected = position % 2 == 1 ? LEFT : position + 1 < width ? RIGHT : PASS_THROUGH;
            long siblingLength = Builtins.lengthOfByteString(step.sibling());
            if (width < 2 || side != expected
                    || (side == PASS_THROUGH ? siblingLength != 0 : siblingLength != 32)) {
                valid = false;
                break;
            }
            node = side == LEFT ? pair(step.sibling(), node) : side == RIGHT ? pair(node, step.sibling()) : node;
            position = position / 2;
            width = width / 2 + width % 2;
        }
        return valid && width == 1 && Builtins.equalsByteString(bindCount(count, node), entry.outcomesRoot());
    }

    /** blake2b-256 of the canonical {@code OutcomeRecordV1} CBOR {@code [height, ordinal, source, lookupKey, body]}. */
    public static byte[] recordHash(long height, long ordinal, byte[] source, byte[] lookupKey, byte[] body) {
        byte[] encoded = Builtins.consByteString(133, Builtins.appendByteString(head(0, height),
                Builtins.appendByteString(head(0, ordinal),
                        Builtins.appendByteString(head(3, Builtins.lengthOfByteString(source)),
                                Builtins.appendByteString(source,
                                        Builtins.appendByteString(head(2, Builtins.lengthOfByteString(lookupKey)),
                                                Builtins.appendByteString(lookupKey,
                                                        Builtins.appendByteString(
                                                                head(2, Builtins.lengthOfByteString(body)),
                                                                body))))))));
        return Builtins.blake2b_256(encoded);
    }

    /** The shortest CBOR head of major type {@code major} for a non-negative {@code value}. */
    static byte[] head(long major, long value) {
        long base = major * 32;
        if (value < 24) {
            return Builtins.consByteString(base + value, Builtins.emptyByteString());
        }
        if (value < 256) {
            return Builtins.consByteString(base + 24, Builtins.integerToByteString(true, 1, value));
        }
        if (value < 65536) {
            return Builtins.consByteString(base + 25, Builtins.integerToByteString(true, 2, value));
        }
        if (value < 4294967296L) {
            return Builtins.consByteString(base + 26, Builtins.integerToByteString(true, 4, value));
        }
        return Builtins.consByteString(base + 27, Builtins.integerToByteString(true, 8, value));
    }

    /** The count-bound list root: {@code blake2b-256(domain || u32be(count) || raw)}. */
    static byte[] bindCount(long count, byte[] raw) {
        return Builtins.blake2b_256(Builtins.appendByteString(LIST_DOMAIN,
                Builtins.appendByteString(Builtins.integerToByteString(true, 4, count), raw)));
    }

    private static byte[] pair(byte[] left, byte[] right) {
        return Builtins.blake2b_256(Builtins.appendByteString(left, right));
    }
}
