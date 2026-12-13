package org.yanoproject.x.proofs.onchain;

import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * Proof of a key's value, or its absence, at a past height H (ADR-071 D3, D11, Q-A): MPF inclusion of
 * {@code entry(H+1)} under an authenticated (anchored) state root, whose {@code parentStateRoot} is
 * {@code stateRoot(H)}, then MPF inclusion or absence of the key under that root.
 *
 * <p>The entry key is derived from {@code H + 1} (I11); the claim names H. H = 0 is the genesis state, which
 * {@code entry(1)} commits. The inclusion proof of {@code entry(H+1)} must come from the trie version of the
 * anchored root itself: a path generated at a later tip folds to the tip's root, not to the anchor's. The calling
 * validator compares the state proof's key, and the value it needs, with its own parameters or redeemer.</p>
 */
@OnchainLibrary
public final class HistoricalStateOnChainVerifier {
    public static final long MAX_HEIGHT = 9223372036854775806L;

    /** Inclusion of {@code stateProof.key()} with {@code stateProof.value()} at height {@code height}. */
    public record Claim(BlockEntryOnChainLib.EntryProof nextEntryProof, BigInteger height,
                        MpfOnChainVerifier.Proof stateProof) { }

    /** Absence of {@code stateProof.key()} at height {@code height}. */
    public record AbsenceClaim(BlockEntryOnChainLib.EntryProof nextEntryProof, BigInteger height,
                               MpfOnChainVerifier.AbsenceProof stateProof) { }

    private HistoricalStateOnChainVerifier() {
    }

    /**
     * {@code stateRoot(height)}, authenticated by the inclusion of {@code entry(height + 1)} under
     * {@code anchoredRoot}; empty when the entry proof does not verify or the entry is malformed.
     */
    public static byte[] stateRootAt(BlockEntryOnChainLib.EntryProof nextEntryProof, BigInteger height,
                                     byte[] anchoredRoot) {
        if (height.signum() < 0 || height.compareTo(BigInteger.valueOf(MAX_HEIGHT)) > 0
                || !BlockEntryOnChainLib.entryAt(nextEntryProof, height.add(BigInteger.ONE), anchoredRoot)) {
            return Builtins.emptyByteString();
        }
        BlockEntryOnChainLib.Entry entry = BlockEntryOnChainLib.decode(nextEntryProof.value());
        return entry.valid() ? entry.parentStateRoot() : Builtins.emptyByteString();
    }

    /** True when the claim proves {@code stateProof.key()} held {@code stateProof.value()} at the claimed height. */
    public static boolean verifyInclusionAtRoot(Claim claim, byte[] anchoredRoot) {
        byte[] root = stateRootAt(claim.nextEntryProof(), claim.height(), anchoredRoot);
        return Builtins.lengthOfByteString(root) == 32
                && MpfOnChainVerifier.verifyInclusion(claim.stateProof(), root);
    }

    /** True when the claim proves {@code stateProof.key()} was absent at the claimed height. */
    public static boolean verifyAbsenceAtRoot(AbsenceClaim claim, byte[] anchoredRoot) {
        byte[] root = stateRootAt(claim.nextEntryProof(), claim.height(), anchoredRoot);
        return Builtins.lengthOfByteString(root) == 32
                && MpfOnChainVerifier.verifyAbsence(claim.stateProof(), root);
    }
}
