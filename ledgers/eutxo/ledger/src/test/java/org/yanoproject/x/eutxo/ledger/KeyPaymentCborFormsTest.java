package org.yanoproject.x.eutxo.ledger;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.metadata.cbor.CBORMetadata;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.spec.AuxiliaryData;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.eutxo.contracts.EutxoProfile;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A V1 transaction carrying a two-byte simple value below 32 never gets past the transaction decoder, with or
 * without the pre-decode check: its rejection stays {@code INVALID_CBOR}.
 */
class KeyPaymentCborFormsTest {
    @Test
    void aTwoByteSimpleValueBelowThirtyTwoIsRejectedAsBefore() throws Exception {
        String address = AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromKey(new byte[28]), Networks.testnet())
                .getAddress();
        CBORMetadata metadata = new CBORMetadata();
        metadata.put(BigInteger.valueOf(7), BigInteger.valueOf(24));
        AuxiliaryData auxiliary = AuxiliaryData.builder().metadata(metadata).build();
        Transaction transaction = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput("11".repeat(32), 0)))
                        .outputs(List.of(TransactionOutput.builder().address(address)
                                .value(Value.fromCoin(BigInteger.valueOf(100))).build()))
                        .fee(BigInteger.ZERO)
                        .networkId(NetworkId.TESTNET)
                        .auxiliaryDataHash(auxiliary.getAuxiliaryDataHash())
                        .build())
                .auxiliaryData(auxiliary)
                .isValid(true)
                .build();
        String encoded = HexFormat.of().formatHex(transaction.serialize());
        // {7: 24} is a1 07 18 18; the same two bytes as f8 00 hold the simple value 0 in its two-byte form.
        assertThat(encoded).containsOnlyOnce("a1071818");
        byte[] form = HexFormat.of().parseHex(encoded.replace("a1071818", "a107f800"));

        var result = new KeyPaymentTransitionEngine(EutxoProfile.V1).preflight(form);
        assertThat(result.accepted()).isFalse();
        assertThat(result.code()).isEqualTo("INVALID_CBOR");
        assertThat(result.transactionId()).isEmpty();
    }
}
