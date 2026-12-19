package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.composite.CompositeStateKeys;
import org.yanoproject.x.composite.contracts.BindingReceiptV1;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-066 D7 (r16): the r28 comparison against an independent baseline. {@code r28-baseline-v1.json} holds, per
 * block, the payment state, effects and receipts of {@link R28Scenario} as the ledger produced them before ADR-059
 * r28 ({@code ae0a399f0}, receipts at {@code ap/receipt/}). Running the same scenario now must give:
 * <ul>
 *   <li>the same payment state, apart from the removed {@code ap/receipt/} keys, the readiness facts the chain starts
 *       with ({@link #readiness}) and the domain record's settings digest, which r28 extends with the
 *       data-availability settings (every other field of the record equal); and apart from the intents' replay
 *       record, which ADR-071 M5 moves to the replay window: each baseline {@code ap/used/<IntentId>} is now
 *       {@code ap/rw/intents/m/<IntentId>} with the same value, the baseline's {@code ap/used-queue} keys are gone and
 *       the window's buckets and meta are not compared. In a composite the payment state is the {@code payments}
 *       component's namespace, compared by component-local key, and must not be empty;</li>
 *   <li>the same effects;</li>
 *   <li>receipts as outcome records whose bodies are the baseline's {@code ap/receipt/} values byte for byte, keyed
 *       by the intent id; in a composite, under the component id, only for accepted intents.</li>
 * </ul>
 * The composite's own records (profile, generations, workflow receipts) are not payment state: its committed
 * profile carries the component configuration, which r28 extends, so they are compared only through the payments
 * component's namespace.
 */
class R28BaselineTest {
    static final JsonNode BASELINE = load();
    static final String RECEIPT = HexFormat.of().formatHex("ap/receipt/".getBytes());
    static final String USED = HexFormat.of().formatHex("ap/used/".getBytes());
    static final String USED_QUEUE = HexFormat.of().formatHex("ap/used-queue".getBytes());
    static final String MARKER = HexFormat.of().formatHex("ap/rw/intents/m/".getBytes());
    static final String WINDOW = HexFormat.of().formatHex("ap/rw/intents/".getBytes());

    static JsonNode load() {
        try {
            return new ObjectMapper().readTree(Path.of("src/test/resources/asset-payments/r28-baseline-v1.json")
                    .toFile());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void standaloneStateEffectsAndReceiptsMatchThePreR28Baseline() {
        PaymentsHarness ledger = new PaymentsHarness(AssetPaymentsWithdrawalTest.settings(), true);
        List<R28Scenario.Block> blocks = new R28Scenario().standalone(ledger);
        String domain = HexFormat.of().formatHex(AssetPaymentsContract.domainKey());
        compare(BASELINE.path("standalone"), blocks, key -> key, domain, ledger.outcomes, "asset-payments");
    }

    @Test
    void compositeStateAndReceiptsMatchThePreR28Baseline() {
        AssetPaymentsCompositeTest.Composite chain = R28Scenario.compositeChain();
        List<R28Scenario.Block> blocks = new R28Scenario().composite(chain);
        String domain = HexFormat.of().formatHex(AssetPaymentsContract.domainKey());
        compare(BASELINE.path("composite"), blocks, key -> paymentsLocalKey(key, "payments"), domain,
                chain.outcomes, "payments");
    }

    /**
     * The component-local key (hex) of a composite physical key in {@code componentId}'s namespace, else null. The
     * physical key is {@code "yano-composite-state-v1\0" ‖ u8 idLength ‖ id ‖ u16 localLength ‖ local}
     * ({@code CompositeCommitmentV1.componentKey}); a prefix match on the component key of {@code "ap/"} would match
     * only local keys of length 3.
     */
    static String paymentsLocalKey(String physicalHex, String componentId) {
        byte[] key = HexFormat.of().parseHex(physicalHex);
        byte[] domain = "yano-composite-state-v1\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (key.length < domain.length + 1 || !java.util.Arrays.equals(domain, 0, domain.length, key, 0,
                domain.length)) {
            return null;
        }
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(key, domain.length, key.length - domain.length);
        byte[] id = new byte[Byte.toUnsignedInt(buffer.get())];
        buffer.get(id);
        byte[] local = new byte[Short.toUnsignedInt(buffer.getShort())];
        buffer.get(local);
        if (buffer.hasRemaining()) throw new IllegalStateException("trailing bytes in a component key");
        if (!componentId.equals(new String(id, java.nio.charset.StandardCharsets.US_ASCII))) return null;
        assertThat(CompositeStateKeys.componentKey(componentId, local)).isEqualTo(key);
        return HexFormat.of().formatHex(local);
    }

    /**
     * Compares per block the payment state, keyed by the local key {@code local} maps a physical key to (null: not a
     * payment key), the effects and the receipts. {@code domainKey} is the local domain-record key.
     */
    static void compare(JsonNode baseline, List<R28Scenario.Block> blocks, UnaryOperator<String> local,
                        String domainKey, List<OutcomeRecordV1> outcomes, String source) {
        assertThat(blocks).hasSize(baseline.size());
        for (int index = 0; index < blocks.size(); index++) {
            long height = index + 1;
            JsonNode expected = baseline.get(index);
            TreeMap<String, String> before = new TreeMap<>();
            expected.path("state").fields().forEachRemaining(entry -> {
                String key = local.apply(entry.getKey());
                if (key != null && !key.startsWith(RECEIPT) && !key.startsWith(USED_QUEUE)) {
                    before.put(key.startsWith(USED) ? MARKER + key.substring(USED.length()) : key,
                            entry.getValue().asText());
                }
            });
            TreeMap<String, String> now = new TreeMap<>();
            blocks.get(index).state().forEach((physical, value) -> {
                String key = local.apply(physical);
                if (key != null && !readiness(key) && (!key.startsWith(WINDOW) || key.startsWith(MARKER))) {
                    now.put(key, value);
                }
            });
            assertThat(before).as("baseline payment state at height %d", height).isNotEmpty();
            assertThat(now.keySet()).as("payment state keys at height %d", height).isEqualTo(before.keySet());
            now.forEach((key, value) -> {
                if (key.equals(domainKey)) {
                    sameDomainRecordApartFromTheDigest(before.get(key), value);
                } else {
                    assertThat(value).as("%s at height %d", key, height).isEqualTo(before.get(key));
                }
            });
            List<String> effects = new ArrayList<>();
            expected.path("effects").forEach(effect -> effects.add(effect.asText()));
            assertThat(blocks.get(index).effects()).as("effects at height %d", height).isEqualTo(effects);
            TreeMap<String, String> receipts = new TreeMap<>();
            expected.path("receipts").fields().forEachRemaining(entry -> receipts.put(entry.getKey(),
                    entry.getValue().asText()));
            TreeMap<String, String> emitted = new TreeMap<>();
            // Binding receipts are outcome records too (ADR-071 D2); the baseline holds the payments receipts.
            outcomes.stream().filter(record -> record.height() <= height
                    && !record.source().equals(BindingReceiptV1.OUTCOME_SOURCE)).forEach(record -> {
                assertThat(record.source()).isEqualTo(source);
                emitted.put(HexFormat.of().formatHex(record.lookupKey()), HexFormat.of().formatHex(record.body()));
            });
            assertThat(emitted).as("receipts up to height %d", height).isEqualTo(receipts);
        }
    }

    /**
     * Gateway readiness gates: the readiness facts every chain under test starts with ({@code ap/ready/} and the
     * anchor gate's {@code ap/open-vault-gate}), which postdate the baseline and are set aside, standalone or under the
     * payments component's namespace.
     */
    static boolean readiness(String key) {
        for (String logical : List.of("ap/ready/", "ap/open-vault-gate")) {
            byte[] bytes = logical.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if (key.startsWith(HexFormat.of().formatHex(bytes))
                    || key.startsWith(HexFormat.of().formatHex(CompositeStateKeys.componentKey("payments", bytes)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code DomainRecordV1 = [1, domain_id, address_network_id, network_magic, chain_id, genesis_id, application_id,
     * profile_id, profile_version, settings_digest]}: every field equal but the digest, which differs.
     */
    static void sameDomainRecordApartFromTheDigest(String before, String now) {
        List<co.nstant.in.cbor.model.DataItem> old = items(before);
        List<co.nstant.in.cbor.model.DataItem> current = items(now);
        assertThat(current).hasSize(10);
        assertThat(current.subList(0, 9)).isEqualTo(old.subList(0, 9));
        assertThat(current.get(9)).isNotEqualTo(old.get(9));
    }

    static List<co.nstant.in.cbor.model.DataItem> items(String hex) {
        try {
            return ((co.nstant.in.cbor.model.Array) new co.nstant.in.cbor.CborDecoder(new java.io.ByteArrayInputStream(
                    HexFormat.of().parseHex(hex))).decode().getFirst()).getDataItems();
        } catch (co.nstant.in.cbor.CborException malformed) {
            throw new IllegalStateException(malformed);
        }
    }
}
