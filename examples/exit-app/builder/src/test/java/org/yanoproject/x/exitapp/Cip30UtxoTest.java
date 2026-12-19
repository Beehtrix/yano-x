package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import co.nstant.in.cbor.CborBuilder;
import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.Array;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CIP-30 {@code TransactionUnspentOutput} decoding: the outpoint, address, value and datum flag, both encodings. */
class Cip30UtxoTest {
    static final String ADDRESS = AddressProvider.getEntAddress(Credential.fromKey(new byte[28]), Networks.testnet())
            .getAddress();

    @Test
    void aWalletsOutputEncodedByCardanoClientLibDecodes() throws Exception {
        String tx = "a1".repeat(32);
        TransactionInput input = new TransactionInput(tx, 3);
        String policy = "b2".repeat(28);
        TransactionOutput output = TransactionOutput.builder().address(ADDRESS).value(Value.builder()
                .coin(BigInteger.valueOf(7_000_000)).multiAssets(List.of(MultiAsset.builder().policyId(policy)
                        .assets(List.of(new Asset("0x5553444d", BigInteger.valueOf(42)))).build())).build()).build();
        Array pair = new Array();
        pair.add(input.serialize());
        pair.add(output.serialize());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new CborEncoder(bytes).encode(new CborBuilder().add(pair).build());

        Cip30Utxo utxo = Cip30Utxo.decode(Codec.hex(bytes.toByteArray()));

        assertThat(utxo.outpoint()).isEqualTo(new ResolvedOutput.Outpoint(Hash32.ofHex(tx), 3));
        assertThat(utxo.address()).isEqualTo(Codec.bech32(ADDRESS, "address"));
        assertThat(utxo.lovelace()).isEqualTo(BigInteger.valueOf(7_000_000));
        assertThat(utxo.assets()).containsEntry(AssetId.ofHex(policy, "5553444d"), BigInteger.valueOf(42));
        assertThat(utxo.datumOrScript()).isFalse();
    }

    @Test
    void theMapEncodingWithAnInlineDatumIsFlagged() {
        ResolvedOutput out = new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex("c3".repeat(32)), 0),
                Codec.bech32(ADDRESS, "address"), BigInteger.valueOf(2_000_000), new TreeMap<>(),
                Optional.of(new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}), Optional.empty());

        Cip30Utxo utxo = Cip30Utxo.decode(TestChain.cip30(out));

        assertThat(utxo.outpoint()).isEqualTo(out.outpoint());
        assertThat(utxo.datumOrScript()).isTrue();
        assertThat(utxo.assets()).isEmpty();
    }

    @Test
    void malformedUtxosAreRefusedWithWhatIsWrong() {
        assertThatThrownBy(() -> Cip30Utxo.decode("zz")).hasMessageContaining("hex");
        assertThatThrownBy(() -> Cip30Utxo.decode("5a00ffffff")).hasMessageContaining("not CBOR");
        assertThatThrownBy(() -> Cip30Utxo.decode("820102")).hasMessageContaining("input");
        assertThatThrownBy(() -> Cip30Utxo.decode("8182")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cip30Utxo.decode(null)).hasMessageContaining("required");
    }

    /**
     * Y3: a UTxO nested deeper than the default bound within the 32 KiB limit is refused as malformed before the
     * recursive decoder runs, so the API answers with an error instead of failing the request.
     */
    @Test
    void aDeeplyNestedUtxoIsRefusedBeforeDecoding() {
        int depth = 30_000;
        StringBuilder hex = new StringBuilder("82").append("8100").append("81".repeat(depth)).append("00");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Cip30Utxo.decode(hex.toString()))
                .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("a CIP-30 UTxO is not CBOR");
        StringBuilder shallow = new StringBuilder("82").append("8100").append("81".repeat(120)).append("00");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Cip30Utxo.decode(shallow.toString()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("not CBOR");
    }
}
