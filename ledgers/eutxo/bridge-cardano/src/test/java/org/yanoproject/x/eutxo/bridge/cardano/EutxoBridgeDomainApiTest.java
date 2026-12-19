package org.yanoproject.x.eutxo.bridge.cardano;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.eutxo.client.EutxoKeyWallet;
import org.yanoproject.x.eutxo.contracts.EutxoBridgeInfo;
import org.yanoproject.x.eutxo.contracts.EutxoQueryCodec;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.plugin.domain.L1TransactionBuilderService;
import org.yanoproject.x.framework.api.plugin.domain.LocalReadModelQueryService;
import org.yanoproject.x.framework.api.plugin.domain.PrivilegedSystemMessageService;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class EutxoBridgeDomainApiTest {
    private static final String CHAIN = "payments";
    private static final String DEPOSITOR = EutxoKeyWallet.fromSeed(
            java.util.HexFormat.of().parseHex("01".repeat(32))).address();
    private static final String VAULT =
            "addr_test1wpxg9ntn83pztkpw09lfkvv4uurd7pxztlx7yg0zqr0frdcuc9zzj";

    @Test
    void depositUsesOnlyTheReviewedHostBuilderAndCommittedBridgeQuery()
            throws Exception {
        AtomicReference<L1TransactionBuilderService.PaymentPlan> plan =
                new AtomicReference<>();
        L1TransactionBuilderService builder = new L1TransactionBuilderService() {
            @Override public long tipSlot() { return 5_000; }
            @Override public SpendableInput selectSpendableInput(String sourceAddress) {
                assertThat(sourceAddress).isEqualTo(DEPOSITOR);
                return new SpendableInput("11".repeat(32), 0, 50_000_000);
            }
            @Override public UnsignedTransaction buildPayment(PaymentPlan value) {
                plan.set(value);
                return new UnsignedTransaction(
                        new byte[]{1, 2, 3}, "22".repeat(32), 170_000, value.ttlSlot());
            }
        };
        DomainQueryService queries = new DomainQueryService() {
            @Override public List<String> chainIds() { return List.of(CHAIN); }
            @Override public AppQueryResult query(
                    String chainId, String path, byte[] request
            ) {
                assertThat(path).isEqualTo(EutxoQueryCodec.BRIDGE_INFO_PATH);
                byte[] payload = new EutxoBridgeInfo(
                        true, VAULT, "44".repeat(28), "", 0,
                        BigInteger.ONE, true).encode();
                return new AppQueryResult(
                        chainId, "eutxo-ledger", 2, new byte[32], payload);
            }
        };
        EutxoBridgeDomainApi api = new EutxoBridgeDomainApi(new DomainApiContext(
                Map.of("max-deposit-lovelace", "100000000"), queries,
                LocalReadModelQueryService.unavailable(),
                PrivilegedSystemMessageService.unavailable(), builder));
        byte[] body = new ObjectMapper().writeValueAsBytes(Map.of(
                "depositorAddress", DEPOSITOR,
                "lovelace", 8_000_000));

        var result = api.handle(new DomainApiRequest(
                "bridge-deposit-build", DomainHttpMethod.POST,
                "chains/payments/bridge/deposit/build",
                Map.of("chain_id", CHAIN), Map.of(), body));

        assertThat(result.status()).isEqualTo(200);
        assertThat(new String(result.body())).contains(
                "\"unsignedTxCborHex\":\"010203\"",
                "\"transactionId\":\"" + "22".repeat(32) + "\"");
        assertThat(plan.get().destinationAddress()).isEqualTo(VAULT);
        assertThat(plan.get().lovelace()).isEqualTo(8_000_000);
        assertThat(plan.get().ttlSlot()).isEqualTo(12_200);
        assertThat(plan.get().inlineDatum()).isNotEmpty();
    }

    /**
     * A witness set whose native script nests 64 {@code all} scripts is assembled as before: the pre-decode CBOR check
     * bounds nesting only by the input's own size.
     */
    @Test
    void aWitnessSetWithDeeplyNestedNativeScriptsIsAssembled() throws Exception {
        DomainQueryService queries = new DomainQueryService() {
            @Override public List<String> chainIds() { return List.of(CHAIN); }
            @Override public AppQueryResult query(String chainId, String path, byte[] request) {
                byte[] payload = new EutxoBridgeInfo(true, VAULT, "44".repeat(28), "", 0, BigInteger.ONE, true)
                        .encode();
                return new AppQueryResult(chainId, "eutxo-ledger", 2, new byte[32], payload);
            }
        };
        EutxoBridgeDomainApi api = new EutxoBridgeDomainApi(new DomainApiContext(
                Map.of("max-deposit-lovelace", "100000000"), queries, LocalReadModelQueryService.unavailable(),
                PrivilegedSystemMessageService.unavailable(), L1TransactionBuilderService.unavailable()));
        var body = com.bloxbean.cardano.client.transaction.spec.TransactionBody.builder()
                .inputs(List.of(new com.bloxbean.cardano.client.transaction.spec.TransactionInput("11".repeat(32), 0)))
                .outputs(List.of(com.bloxbean.cardano.client.transaction.spec.TransactionOutput.builder()
                        .address(VAULT).value(com.bloxbean.cardano.client.transaction.spec.Value.fromCoin(
                                BigInteger.valueOf(8_000_000))).build()))
                .fee(BigInteger.valueOf(170_000)).build();
        byte[] unsigned = com.bloxbean.cardano.client.transaction.spec.Transaction.builder().body(body)
                .witnessSet(new com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet()).build()
                .serialize();
        com.bloxbean.cardano.client.transaction.spec.script.NativeScript script =
                new com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey("55".repeat(28));
        for (int level = 0; level < 64; level++) {
            script = new com.bloxbean.cardano.client.transaction.spec.script.ScriptAll().addScript(script);
        }
        var witnesses = new com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet();
        witnesses.setVkeyWitnesses(new java.util.ArrayList<>(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(new byte[32], new byte[64]))));
        witnesses.setNativeScripts(new java.util.ArrayList<>(List.of(script)));
        byte[] witnessSet = com.bloxbean.cardano.client.common.cbor.CborSerializationUtil.serialize(
                witnesses.serialize());
        byte[] request = new ObjectMapper().writeValueAsBytes(Map.of(
                "unsignedTxCborHex", java.util.HexFormat.of().formatHex(unsigned),
                "witnessSetCborHex", java.util.HexFormat.of().formatHex(witnessSet)));

        var result = api.handle(new DomainApiRequest("bridge-deposit-assemble", DomainHttpMethod.POST,
                "chains/payments/bridge/deposit/assemble", Map.of("chain_id", CHAIN), Map.of(), request));

        assertThat(result.status()).as(new String(result.body())).isEqualTo(200);
        assertThat(new String(result.body())).contains("signedTxCborHex");
    }
}
