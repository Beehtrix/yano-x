package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

/** An {@link L1} that forwards every read, for tests that change one of them. */
abstract class ForwardingL1 implements L1 {
    private final L1 delegate;

    ForwardingL1(L1 delegate) {
        this.delegate = delegate;
    }

    @Override public Tip tip() { return delegate.tip(); }
    @Override public List<ResolvedOutput> outputsAt(byte[] address) { return delegate.outputsAt(address); }
    @Override public Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint) {
        return delegate.unspent(outpoint);
    }
    @Override public ProtocolParams protocolParams() { return delegate.protocolParams(); }
    @Override public TransactionEvaluator evaluator() { return delegate.evaluator(); }
    @Override public Optional<BigInteger> rewardBalance(byte[] rewardAddress) {
        return delegate.rewardBalance(rewardAddress);
    }
    @Override public Optional<TxIo> transaction(Hash32 txId) { return delegate.transaction(txId); }
    @Override public Optional<byte[]> transactionCbor(Hash32 txId) { return delegate.transactionCbor(txId); }
    @Override public Optional<List<Metadatum>> transactionMetadata(Hash32 txId) {
        return delegate.transactionMetadata(txId);
    }
    @Override public Optional<List<ResolvedOutput>> referenceInputs(Hash32 txId) {
        return delegate.referenceInputs(txId);
    }
    @Override public Hash32 submit(byte[] signedCbor) { return delegate.submit(signedCbor); }
    @Override public Optional<Long> confirmedSlot(Hash32 txId) { return delegate.confirmedSlot(txId); }
}
