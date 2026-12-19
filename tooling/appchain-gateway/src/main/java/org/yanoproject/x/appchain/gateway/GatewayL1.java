package org.yanoproject.x.appchain.gateway;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the gateway ceremony reads from and submits to L1 (ADR-072 D5, D9): the tip, a block's slot by height, a
 * transaction's inclusion and outputs, an address's unspent outputs, and submission. The DevKit's Yaci Store, a
 * Blockfrost-compatible provider and a Yano node's L1 API all serve it.
 */
public interface GatewayL1 {

    /** The chain tip. */
    record Tip(long height, long slot) {
    }

    /** A transaction output; {@code amounts} maps {@code lovelace} or {@code <policy><name>} hex to a quantity. */
    record Output(String txHash, int index, String address, Map<String, BigInteger> amounts, String inlineDatum,
                  String referenceScriptHash) {
        public BigInteger lovelace() {
            return amounts.getOrDefault("lovelace", BigInteger.ZERO);
        }

        public String outpoint() {
            return txHash + "#" + index;
        }
    }

    /**
     * An included transaction: its block, its spent inputs ({@code tx#index}) and its outputs. {@code valid} is false
     * for a transaction included with failed scripts (phase 2): L1 applied only its collateral, so its inputs are
     * unspent and its outputs do not exist.
     */
    record Transaction(String hash, long blockHeight, long slot, List<String> inputs, List<Output> outputs,
                       boolean valid) {
        public Transaction(String hash, long blockHeight, long slot, List<String> inputs, List<Output> outputs) {
            this(hash, blockHeight, slot, inputs, outputs, true);
        }
    }

    Tip tip();

    /** The slot of the block at {@code height}. */
    long blockSlot(long height);

    /** The transaction, once it is in a block. */
    Optional<Transaction> transaction(String hash);

    /** The unspent outputs at an address. */
    List<Output> unspent(String address);

    /** Submits a signed transaction; returns its hash. A transaction L1 already knows is not an error. */
    String submit(byte[] signed);

    /**
     * The hashes of the transactions that involved {@code address}, oldest first. An L1 API that keeps no address
     * history refuses.
     */
    default List<String> history(String address) {
        throw new IllegalStateException("this L1 API keeps no address history");
    }

    /**
     * The applied transaction that spent {@code outpoint}, which was held at {@code address} (D9: a step's own
     * transaction is the immutable spend of its seed, whatever later moved its outputs).
     */
    default Optional<Transaction> spender(String outpoint, String address) {
        for (String hash : history(address)) {
            Optional<Transaction> tx = transaction(hash);
            if (tx.isPresent() && tx.get().valid() && tx.get().inputs().contains(outpoint)) return tx;
        }
        return Optional.empty();
    }
}
