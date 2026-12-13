package org.yanoproject.x.framework.api.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;

import java.util.List;
import java.util.Objects;

/**
 * One finalized (or proposed) app-chain block: a batch of verified app messages
 * given a total order by the sequencer, binding the post-state commitment root.
 * See adr/app-layer/005 §4.3 and cddl/appchain/app-block.cddl.
 *
 * @param version      block format version (currently 3)
 * @param chainId      app-chain identity
 * @param height       global per-chain sequence (genesis app block = 1)
 * @param consensusContextDigest digest binding chain, membership and profiles
 * @param view         origin view: the certified-consensus view of this value's first proposal. A value recovered
 *                     in a later view is re-proposed with its origin block bytes (ADR-068 D2), so {@code view},
 *                     {@code proposer} and {@code justification} are fixed for the value; the view its certificate
 *                     was signed in is the certificate's ({@link FinalityCert#certifyingView(long)})
 * @param prevHash     hash of the previous app block (32 zero bytes at height 1)
 * @param l1Slot       stable L1 reference slot observed by the proposer (0 if unavailable)
 * @param l1BlockHash  stable L1 reference block hash (empty if unavailable)
 * @param timestamp    proposer wall clock, unix millis
 * @param messagesRoot merkle root over the ordered message ids
 * @param stateRoot    state commitment root AFTER applying this block
 * @param messages     ordered full message envelopes
 * @param proposer     origin proposer's Ed25519 public key
 * @param justification canonical new-view evidence of the origin view (empty in view zero)
 * @param cert         finality certificate (empty signatures while proposed, and never seen by execution); a
 *                     scheme-1 certificate's
 *                     view is greater than {@code view} (ADR-068 D5)
 */
public record AppBlock(int version,
                       String chainId,
                       long height,
                       byte[] consensusContextDigest,
                       long view,
                       byte[] prevHash,
                       long l1Slot,
                       byte[] l1BlockHash,
                       long timestamp,
                       byte[] messagesRoot,
                       byte[] stateRoot,
                       List<AppMessage> messages,
                       byte[] proposer,
                       byte[] justification,
                       FinalityCert cert) {

    public static final int BLOCK_VERSION = 3;
    public static final byte[] GENESIS_PREV_HASH = new byte[32];

    public AppBlock {
        Objects.requireNonNull(chainId, "chainId");
        Objects.requireNonNull(consensusContextDigest, "consensusContextDigest");
        if (consensusContextDigest.length != 32 || view < 0) {
            throw new IllegalArgumentException("Invalid consensus context or view");
        }
        Objects.requireNonNull(prevHash, "prevHash");
        Objects.requireNonNull(messagesRoot, "messagesRoot");
        Objects.requireNonNull(stateRoot, "stateRoot");
        messages = messages != null ? List.copyOf(messages) : List.of();
        Objects.requireNonNull(proposer, "proposer");
        consensusContextDigest = consensusContextDigest.clone();
        prevHash = prevHash.clone();
        l1BlockHash = Objects.requireNonNull(l1BlockHash, "l1BlockHash").clone();
        messagesRoot = messagesRoot.clone();
        stateRoot = stateRoot.clone();
        proposer = proposer.clone();
        justification = justification != null ? justification.clone() : new byte[0];
        cert = cert != null ? cert : FinalityCert.empty();
        if (!cert.canonicalFor(view)) {
            throw new IllegalArgumentException("Scheme-1 certificate view must exceed the header view");
        }
    }

    public AppBlock(int version,
                    String chainId,
                    long height,
                    byte[] prevHash,
                    long l1Slot,
                    byte[] l1BlockHash,
                    long timestamp,
                    byte[] messagesRoot,
                    byte[] stateRoot,
                    List<AppMessage> messages,
                    byte[] proposer,
                    FinalityCert cert) {
        this(version, chainId, height, new byte[32], 0, prevHash, l1Slot,
                l1BlockHash, timestamp, messagesRoot, stateRoot, messages,
                proposer, new byte[0], cert);
    }

    public AppBlock withCert(FinalityCert newCert) {
        return new AppBlock(version, chainId, height, consensusContextDigest, view,
                prevHash, l1Slot, l1BlockHash, timestamp, messagesRoot, stateRoot,
                messages, proposer, justification, newCert);
    }

    @Override
    public byte[] consensusContextDigest() {
        return consensusContextDigest.clone();
    }

    @Override
    public byte[] prevHash() {
        return prevHash.clone();
    }

    @Override
    public byte[] l1BlockHash() {
        return l1BlockHash.clone();
    }

    @Override
    public byte[] messagesRoot() {
        return messagesRoot.clone();
    }

    @Override
    public byte[] stateRoot() {
        return stateRoot.clone();
    }

    @Override
    public byte[] proposer() {
        return proposer.clone();
    }

    @Override
    public byte[] justification() {
        return justification.clone();
    }
}
