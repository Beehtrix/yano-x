package org.yanoproject.x.framework.api.appchain.consensus;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockHeader;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Public domain-separated digests used by certified app-chain consensus. */
public final class ConsensusDigests {
    private static final byte[] PREPARE_DOMAIN =
            "yano-appchain-prepare-v2\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] COMMIT_DOMAIN =
            "yano-appchain-commit-v2\0".getBytes(StandardCharsets.US_ASCII);

    private ConsensusDigests() {
    }

    /** Prepare digest of {@code block} signed in {@code view}, the view of the round (ADR-068 D4). */
    public static byte[] prepare(AppBlock block, long view) {
        Objects.requireNonNull(block, "block");
        return vote(PREPARE_DOMAIN, block.height(), certifyingView(block.view(), view),
                block.consensusContextDigest(), AppBlockCodec.blockHash(block), AppBlockCodec.valueHash(block));
    }

    /**
     * Commit digest of {@code block} signed in {@code view}. A vote binds the view of its round, which
     * is the header view for a fresh value and a later view for a recovered one (ADR-068 D4, D6).
     */
    public static byte[] commit(AppBlock block, long view) {
        Objects.requireNonNull(block, "block");
        return vote(COMMIT_DOMAIN, block.height(), certifyingView(block.view(), view),
                block.consensusContextDigest(), AppBlockCodec.blockHash(block), AppBlockCodec.valueHash(block));
    }

    /** Commit digest of a certified header signed in {@code view} (ADR-068 D6). */
    public static byte[] commit(AppBlockHeader header, long view) {
        Objects.requireNonNull(header, "header");
        return vote(COMMIT_DOMAIN, header.height(), certifyingView(header.view(), view),
                header.consensusContextDigest(), header.blockHash(), header.valueHash());
    }

    /**
     * The digest every signature of {@code block.cert()} must sign: the commit digest at the
     * certificate's certifying view (ADR-068 D6).
     *
     * @throws IllegalArgumentException when the certificate does not certify a view of this block
     */
    public static byte[] certifiedCommit(AppBlock block) {
        Objects.requireNonNull(block, "block");
        return commit(block, block.cert().certifyingView(block.view()));
    }

    private static long certifyingView(long headerView, long view) {
        if (view < headerView) {
            throw new IllegalArgumentException("A commit vote cannot precede the header view");
        }
        return view;
    }

    private static byte[] vote(byte[] domain, long height, long view, byte[] context,
                               byte[] blockHash, byte[] valueHash) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bytes.write(domain);
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeLong(height);
                out.writeLong(view);
                out.write(context);
                out.write(blockHash);
                out.write(valueHash);
            }
            return Blake2bUtil.blake2bHash256(bytes.toByteArray());
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
    }
}
