package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

/**
 * The builder's view of Cardano L1: a Blockfrost-compatible API ({@link BlockfrostL1}) in service, an in-memory chain
 * in tests. Nothing read here is trusted for more than it is: outputs are checked against the manifest's pins by the
 * planner and the support builders, and every script is evaluated before a transaction is returned.
 */
public interface L1 {
    /** The latest block: its slot, its time and its hash. */
    record Tip(long slot, long timeMs, String hash) {
    }

    /** A transaction's spent inputs (resolved, with inline datums) and its outputs. */
    record TxIo(List<ResolvedOutput> inputs, List<ResolvedOutput> outputs) {
    }

    /** An L1 read or submission failed (unreachable, unexpected answer): the request fails with HTTP 502. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    Tip tip();

    /** Every unspent output at {@code address}, read at one L1 point. */
    List<ResolvedOutput> outputsAt(byte[] address);

    /** The unspent output at {@code outpoint}; empty when it is spent or unknown. */
    Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint);

    ProtocolParams protocolParams();

    /** Phase-2 evaluation of a built transaction. */
    TransactionEvaluator evaluator();

    /** The withdrawable balance of a reward account (raw address bytes); empty when it is not registered. */
    Optional<BigInteger> rewardBalance(byte[] rewardAddress);

    /** The inputs and outputs of a confirmed transaction; empty when this source cannot show it. */
    Optional<TxIo> transaction(Hash32 txId);

    /** A confirmed transaction's CBOR; empty when this source does not serve it. */
    Optional<byte[]> transactionCbor(Hash32 txId);

    /** One row of a transaction's metadata as {@code txs/{hash}/metadata/cbor} serves it: a label and CBOR bytes. */
    record Metadatum(String label, byte[] cbor) {
        public Metadatum {
            cbor = cbor.clone();
        }

        @Override
        public byte[] cbor() {
            return cbor.clone();
        }
    }

    /**
     * A confirmed transaction's metadata rows ({@code txs/{hash}/metadata/cbor}); an empty list for a transaction
     * without metadata; empty when this source does not serve the route. The fallback for a pointer when the API does
     * not serve the transaction's CBOR.
     */
    default Optional<List<Metadatum>> transactionMetadata(Hash32 txId) {
        return Optional.empty();
    }

    /**
     * The reference inputs of a confirmed transaction, resolved with their inline datums (the {@code reference}
     * inputs of {@code txs/{hash}/utxos}); empty when this source cannot show them.
     */
    default Optional<List<ResolvedOutput>> referenceInputs(Hash32 txId) {
        return Optional.empty();
    }

    /** Submits a signed transaction; returns its id. */
    Hash32 submit(byte[] signedCbor);

    /** The slot a transaction was included in; empty while it is not on chain. */
    Optional<Long> confirmedSlot(Hash32 txId);
}
