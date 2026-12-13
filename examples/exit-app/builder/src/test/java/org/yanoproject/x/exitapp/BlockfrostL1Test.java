package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.Hash32;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Blockfrost's output shape carries a reference script's hash without its bytes: the size the reference-script fee
 * is computed from is read by hash, with the meaning a Yano node's {@code script_ref} gives it, never taken as zero.
 */
class BlockfrostL1Test {
    static final String TX = "ab".repeat(32);
    static final String PLUTUS = "11".repeat(28);
    static final String NATIVE = "22".repeat(28);
    static final String UNKNOWN = "33".repeat(28);
    static final String KEY = "44".repeat(28);
    static final String MISSING = "cd".repeat(32);
    /** A Plutus script as Blockfrost's {@code scripts/{hash}/cbor} serves it: the flat program wrapped twice. */
    static final String CBOR = "55" + "54" + "0f".repeat(20);
    static final String NATIVE_JSON = "{\"type\":\"sig\",\"keyHash\":\"" + KEY + "\"}";

    final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>();
    HttpServer server;
    BlockfrostL1 l1;

    @BeforeEach
    void start() throws Exception {
        String address = Codec.bech32(Codec.enterpriseKey(Codec.HEX.parseHex(KEY), 0));
        String outputs = "{\"inputs\":[],\"outputs\":["
                + output(address, 0, PLUTUS, null) + "," + output(address, 1, PLUTUS, "8203" + CBOR) + ","
                + output(address, 2, NATIVE, null) + "," + output(address, 3, UNKNOWN, null) + "]}";
        Map<String, String> routes = Map.of(
                "/api/v1/txs/" + TX + "/utxos", outputs,
                "/api/v1/scripts/" + PLUTUS + "/cbor", "{\"cbor\":\"" + CBOR + "\"}",
                "/api/v1/scripts/" + NATIVE + "/cbor", "{\"cbor\":null}",
                "/api/v1/scripts/" + NATIVE + "/json", "{\"json\":" + NATIVE_JSON + "}",
                "/api/v1/txs/" + TX + "/cbor", "{\"cbor\":\"84a0a0f5f6\"}");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            asked.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
            String body = routes.get(path);
            byte[] bytes = (body == null ? "{\"status_code\":404}" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        l1 = new BlockfrostL1("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/", null);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    static String output(String address, int index, String scriptHash, String scriptRef) {
        return "{\"address\":\"" + address + "\",\"amount\":[{\"unit\":\"lovelace\",\"quantity\":\"20000000\"}],"
                + "\"output_index\":" + index + ",\"data_hash\":null,\"inline_datum\":null,"
                + "\"reference_script_hash\":\"" + scriptHash + "\","
                + (scriptRef == null ? "" : "\"script_ref\":\"" + scriptRef + "\",") + "\"consumed_by_tx\":null}";
    }

    ResolvedOutput.ReferenceScript script(int index) {
        return l1.unspent(new ResolvedOutput.Outpoint(Hash32.ofHex(TX), index)).orElseThrow().referenceScript()
                .orElseThrow();
    }

    @Test
    void aPlutusReferenceScriptKnownByHashHasTheSizeItsScriptRefWouldGive() {
        ResolvedOutput.ReferenceScript byHash = script(0);
        ResolvedOutput.ReferenceScript byScriptRef = script(1);

        assertThat(byHash.size()).isEqualTo(CBOR.length() / 2 + 2).isEqualTo(byScriptRef.size());
        assertThat(Codec.hex(byHash.scriptHash())).isEqualTo(PLUTUS);
        // Read once by hash, then cached.
        script(0);
        assertThat(asked.get("/api/v1/scripts/" + PLUTUS + "/cbor")).hasValue(1);
    }

    @Test
    void aNativeReferenceScriptIsSizedFromItsJson() throws Exception {
        assertThat(script(2).size()).isEqualTo(NativeScript.deserializeJson(NATIVE_JSON).scriptRefBytes().length);
    }

    @Test
    void aReferenceScriptTheApiCannotServeFailsTheReadInsteadOfCountingZero() {
        assertThatThrownBy(() -> script(3)).isInstanceOf(L1.Unavailable.class)
                .hasMessageContaining("serves no script " + UNKNOWN);
    }

    @Test
    void aSingleWrappedScriptIsSizedAsItsScriptReferenceWouldCarryIt() {
        byte[] doubleWrapped = Codec.HEX.parseHex(CBOR);
        byte[] singleWrapped = Codec.HEX.parseHex(CBOR.substring(2));
        assertThat(BlockfrostL1.plutusScriptRefSize(singleWrapped))
                .isEqualTo(BlockfrostL1.plutusScriptRefSize(doubleWrapped)).isEqualTo(doubleWrapped.length + 2);
    }

    @Test
    void aSourceTheApiDoesNotHaveDoesNotStopLaterSourcesBeingAsked() {
        assertThat(l1.transactionCbor(Hash32.ofHex(MISSING))).isEmpty();
        assertThat(l1.transactionCbor(Hash32.ofHex(TX))).hasValueSatisfying(
                cbor -> assertThat(Codec.hex(cbor)).isEqualTo("84a0a0f5f6"));
        assertThat(l1.transactionCbor(Hash32.ofHex(MISSING))).isEmpty();
        assertThat(asked.get("/api/v1/txs/" + MISSING + "/cbor")).hasValue(2);
        assertThat(asked.get("/api/v1/txs/" + TX + "/cbor")).hasValue(1);
    }
}
