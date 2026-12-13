package org.yanoproject.x.exitapp;

import org.yanoproject.x.assets.contracts.Hash32;

import java.util.Optional;

/**
 * The bytes of the transactions that created a build's inputs (the build's {@code inputTxs}), from the L1 API's
 * {@code txs/{h}/cbor} (Blockfrost serves it). The page authenticates each one itself (blake2b-256 of element 0 is the
 * tx id), so the API is not trusted for them. When the API does not serve a transaction, the build goes out without it
 * and the page warns that it could not verify that input.
 */
final class SourceTxs {
    private final L1 l1;

    SourceTxs(L1 l1) {
        this.l1 = l1;
    }

    /** The bytes of transaction {@code txId}, as the L1 API serves them; empty if it does not. */
    Optional<byte[]> of(Hash32 txId) {
        return l1.transactionCbor(txId);
    }
}
