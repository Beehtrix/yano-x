package org.yanoproject.x.eutxo.ledger;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.eutxo.contracts.EutxoL2Authorization;
import org.yanoproject.x.eutxo.contracts.EutxoL2Domain;
import org.yanoproject.x.eutxo.contracts.EutxoL2Transaction;
import org.yanoproject.x.eutxo.contracts.EutxoProfile;
import org.yanoproject.x.eutxo.contracts.EutxoValidityCommitment;
import org.yanoproject.x.eutxo.contracts.EutxoValidityCommitmentEngine;
import org.yanoproject.x.eutxo.contracts.EutxoValidityTransition;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A signed L2 envelope is not CBOR as a whole: with a domain policy, the engine decodes the envelope and checks the
 * CBOR body it carries, and a valid envelope passes preflight.
 */
class KeyPaymentL2EnvelopeTest {
    static final String CHAIN = "eutxo-l2";
    static final String DIGEST = "ab".repeat(32);

    /** A validity engine that names an authorization profile; nothing else is used by preflight. */
    static final EutxoValidityCommitmentEngine ENGINE = new EutxoValidityCommitmentEngine() {
        @Override public String id() { return "test-validity"; }
        @Override public String profileDigest() { return "cd".repeat(32); }
        @Override public String authorizationProfile() { return "test-authorization"; }
        @Override public String authorizationProfileDigest() { return "ef".repeat(32); }
        @Override public EutxoValidityCommitment genesis() { throw new UnsupportedOperationException(); }
        @Override public EutxoValidityCommitment commit(EutxoValidityTransition transition) {
            throw new UnsupportedOperationException();
        }
    };

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    @Test
    void aValidSignedEnvelopePassesPreflightWithADomainPolicy() throws Exception {
        EutxoProfile profile = EutxoProfile.V1;
        KeyPaymentTransitionEngine engine = new KeyPaymentTransitionEngine(profile,
                CryptoConfiguration.INSTANCE.getSigningProvider(), null,
                new KeyPaymentTransitionEngine.DomainPolicy(CHAIN, "devnet", ENGINE));
        long expiry = 1_000_000;
        String address = AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromKey(filled(28, 0x21)), Networks.testnet())
                .getAddress();
        TransactionBody body = TransactionBody.builder()
                .inputs(List.of(new TransactionInput("11".repeat(32), 0)))
                .outputs(List.of(TransactionOutput.builder().address(address)
                        .value(Value.fromCoin(BigInteger.valueOf(2_000_000))).build()))
                .fee(BigInteger.ZERO)
                .ttl(expiry)
                .build();
        byte[] bodyBytes = CborSerializationUtil.serialize(body.serialize());
        EutxoL2Domain domain = new EutxoL2Domain(CHAIN, "devnet", profile.digestHex(), ENGINE.profileDigest(),
                ENGINE.authorizationProfile(), ENGINE.authorizationProfileDigest(), filled(32, 0x07), expiry);
        EutxoL2Authorization authorization = new EutxoL2Authorization("21".repeat(28), 1, filled(32, 0x31),
                filled(32, 0x32), filled(32, 0x33), List.of(0));
        byte[] envelope = new EutxoL2Transaction(domain, bodyBytes, List.of(authorization)).canonicalBytes();

        var result = engine.preflight(envelope);
        assertThat(result.code()).as(result.toString()).isNotEqualTo("INVALID_L2_TRANSACTION");
        assertThat(result.accepted()).as(result.toString()).isTrue();
    }
}
