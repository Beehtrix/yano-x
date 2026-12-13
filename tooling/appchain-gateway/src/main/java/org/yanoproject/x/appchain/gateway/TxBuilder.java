package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.api.DefaultUtxoSupplier;
import com.bloxbean.cardano.client.quicktx.AbstractTx;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Builds and signs the ceremony's transactions with QuickTx. Coin selection never sees a reserved seed output (I74):
 * a role's transaction collects its own seed explicitly, and no other transaction can select one.
 */
public final class TxBuilder {
    private final BackendService backend;
    private final Set<String> reserved;
    private final long ttlSlots;

    /**
     * @param reserved every seed outpoint ({@code tx#index}) of the deployment
     * @param ttlSlots how far past the tip a transaction stays valid
     */
    public TxBuilder(BackendService backend, Set<String> reserved, long ttlSlots) {
        this.backend = backend;
        this.reserved = Set.copyOf(reserved);
        this.ttlSlots = ttlSlots;
    }

    /** Builds, checks and signs {@code tx}, paid by {@code payer}, valid until {@code tipSlot + ttlSlots}. */
    public StepRunner.Signed sign(AbstractTx<?> tx, Wallets.Wallet payer, long tipSlot, Consumer<Transaction> check) {
        long ttl = tipSlot + ttlSlots;
        QuickTxBuilder builder = new QuickTxBuilder(backend, new Reserving(new DefaultUtxoSupplier(
                backend.getUtxoService()), reserved));
        Transaction signed = builder.compose(tx).feePayer(payer.address()).collateralPayer(payer.address())
                .mergeOutputs(false).validTo(ttl).withSigner(payer.signer()).buildAndSign();
        check.accept(signed);
        List<String> inputs = new ArrayList<>();
        for (TransactionInput input : signed.getBody().getInputs()) {
            inputs.add(input.getTransactionId() + "#" + input.getIndex());
        }
        try {
            return new StepRunner.Signed(TransactionUtil.getTxHash(signed), signed.serialize(), ttl, inputs);
        } catch (Exception unserializable) {
            throw new IllegalStateException("the signed transaction cannot be serialized", unserializable);
        }
    }

    /** The UTxO view coin selection gets: the reserved seeds removed. */
    static final class Reserving implements UtxoSupplier {
        private final UtxoSupplier delegate;
        private final Set<String> reserved;

        Reserving(UtxoSupplier delegate, Set<String> reserved) {
            this.delegate = delegate;
            this.reserved = reserved;
        }

        @Override
        public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
            return delegate.getPage(address, count, page, order).stream()
                    .filter(utxo -> !reserved.contains(utxo.getTxHash() + "#" + utxo.getOutputIndex())).toList();
        }

        @Override
        public Optional<Utxo> getTxOutput(String txHash, int index) {
            return delegate.getTxOutput(txHash, index);
        }
    }
}
