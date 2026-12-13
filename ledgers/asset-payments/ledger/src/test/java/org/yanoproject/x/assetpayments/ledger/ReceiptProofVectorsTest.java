package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofSide;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofStep;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.plugin.domain.L1TransactionBuilderService;
import org.yanoproject.x.framework.api.plugin.domain.LocalReadModelQueryService;
import org.yanoproject.x.framework.api.plugin.domain.PrivilegedSystemMessageService;
import org.yanoproject.x.framework.proof.AppChainProofVerifier;
import org.yanoproject.x.framework.proof.OutcomeProofVerifier;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-059 D14 (r28) shared vectors for the TypeScript outcome-proof verifier (examples/payments-client
 * {@code lib/outcomes.ts}), which reads this one file and must agree with {@link OutcomeProofVerifier} on every case.
 *
 * <ul>
 *   <li>{@code receipts}: real {@code receipts/{intentId}} answers of the domain API over the real ledger (five
 *       accepted registrations in one block, so the Merkle paths include a pass-through step, and a business
 *       {@code REJECTED} transfer alone in its block), each proved under the root of a real MPF trie holding the whole
 *       ledger state and the outcome root leaves, and anchored at that root;</li>
 *   <li>{@code notIndexed}: the answer for an intent with no index row;</li>
 *   <li>{@code mutations}: one proof changed in each bound field, or verified against another expectation or
 *       root, each with the Java verdict (all refused);</li>
 *   <li>{@code innerMismatch}: a record whose lookup key and inner {@code ReceiptV1} intent id differ: the generic
 *       verifier accepts it, and a client must refuse it after decoding the body.</li>
 * </ul>
 *
 * <p>The test computes everything and compares it with the file; on a mismatch it writes what it computed to
 * {@code build/receipt-proof-vectors-v1.json} for review.
 */
class ReceiptProofVectorsTest {
    static final Path FILE = Path.of("src/test/resources/asset-payments/receipt-proof-vectors-v1.json");
    static final Path OUT = Path.of("build/receipt-proof-vectors-v1.json");
    static final HexFormat HEX = HexFormat.of();
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final String PROFILE = StateCommitmentProfiles.MPF_BLAKE2B256_V1;
    static final String SOURCE = AssetPaymentsContract.STATE_MACHINE_ID;
    static final String ANCHOR_TX = "a7".repeat(32);

    /** The ledger, its real MPF trie and the domain API whose proofs are built under that trie's root. */
    static final class World {
        final PaymentsHarness ledger = new PaymentsHarness(PaymentsHarness.settings());
        final List<Hash32> accepted = new ArrayList<>();
        Hash32 rejected;
        MpfTrie trie;
        byte[] root;
        long rootHeight;
        AssetPaymentsDomainApi api;

        World() {
            List<Message> registrations = new ArrayList<>();
            int nonce = 0;
            for (int i = 1; i <= 5; i++) {
                TestWallet wallet = TestWallet.of(i);
                IntentEnvelopeV1 envelope = envelope(wallet.accountId(), WalletAuthorizer.REGISTER_ACCOUNT,
                        new IntentEnvelopeV1.Owner(), ++nonce, T0 + 60_000, PaymentsBodies.REGISTER_ACCOUNT);
                registrations.add(intent(owner(wallet, envelope)));
                accepted.add(intentId(envelope));
            }
            ledger.block(T0, registrations.toArray(Message[]::new));
            // Nothing credited: the transfer is a business rejection, which standalone records as a receipt.
            IntentEnvelopeV1 transfer = envelope(TestWallet.of(1).accountId(), AssetPaymentsContract.TRANSFER,
                    new IntentEnvelopeV1.Owner(), ++nonce, T0 + 60_000,
                    new PaymentsBodies.Transfer(USDM, TestWallet.of(2).accountId(), BigInteger.valueOf(7)).encode());
            ledger.block(T0 + 1_000, intent(owner(TestWallet.of(1), transfer)));
            rejected = intentId(transfer);
            ledger.block(T0 + 2_000);
            rootHeight = ledger.height;
            buildTrie();
            api = api();
        }

        /** The whole ledger state plus every block's entry (ADR-071 D1–D3). */
        private void buildTrie() {
            trie = new MpfTrie(new MemoryStore());
            ledger.state.forEach((key, value) -> trie.put(HEX.parseHex(key), value));
            for (long height = 1; height <= ledger.height; height++) {
                trie.put(FinalizedBlockMessageRootIndex.blockKey(height), ledger.entry(height).canonicalBytes());
            }
            root = trie.getRootHash();
        }

        List<OutcomeRecordV1> recordsAt(long height) {
            return ledger.outcomes.stream().filter(record -> record.height() == height).toList();
        }

        /** The harness's lookup, with its stand-in outer proof replaced by the real trie's. */
        OutcomeProofLookup lookup(String source, byte[] key, OptionalLong recordHeight, OptionalInt ordinal,
                                  OptionalLong at) {
            OutcomeProofLookup lookup = ledger.outcomeProof(source, key, recordHeight, ordinal, at);
            if (lookup.status() != OutcomeProofLookup.Status.AVAILABLE) return lookup;
            OutcomeProof stub = lookup.proof();
            OutcomeRecordV1 record = OutcomeRecordV1.decode(stub.record());
            byte[] entry = ledger.entry(record.height()).canonicalBytes();
            assertThat(entry).isEqualTo(stub.entryValue());
            byte[] stateKey = FinalizedBlockMessageRootIndex.blockKey(record.height());
            return OutcomeProofLookup.available(new OutcomeProof(stub.record(), stub.count(), stub.merklePath(),
                    entry, rootHeight, root, trie.getProofWire(stateKey).orElseThrow()));
        }

        private AssetPaymentsDomainApi api() {
            DomainQueryService queries = new DomainQueryService() {
                @Override
                public List<String> chainIds() {
                    return List.of(CHAIN);
                }

                @Override
                public AppQueryResult query(String chainId, String path, byte[] params) {
                    return new AppQueryResult(chainId, AssetPaymentsContract.STATE_MACHINE_ID, rootHeight, root,
                            ledger.query(path, params));
                }

                @Override
                public OutcomeProofLookup outcomeProof(String chainId, String source, byte[] lookupKey,
                                                       OptionalLong recordHeight, OptionalInt ordinal,
                                                       OptionalLong rootAt) {
                    return lookup(source, lookupKey, recordHeight, ordinal, rootAt);
                }

                @Override
                public Optional<AppAnchorCommitment> latestAnchor(String chainId) {
                    return Optional.of(new AppAnchorCommitment(CHAIN, "script", rootHeight, root, filled(32, 0x5b),
                            ANCHOR_TX, 91_234));
                }
            };
            L1TransactionBuilderService l1 = new L1TransactionBuilderService() {
                @Override public long tipSlot() { throw new IllegalStateException("no L1 tip"); }
                @Override public PricingParameters pricingParameters() {
                    throw new IllegalStateException("no protocol parameters");
                }
                @Override public SpendableInput selectSpendableInput(String sourceAddress) {
                    throw new AssertionError("unused");
                }
                @Override public UnsignedTransaction buildPayment(PaymentPlan plan) {
                    throw new AssertionError("unused");
                }
            };
            return new AssetPaymentsDomainApi(new DomainApiContext(Map.of(), queries,
                    LocalReadModelQueryService.unavailable(), PrivilegedSystemMessageService.unavailable(), l1));
        }

        JsonNode receipt(String intentIdHex) throws Exception {
            Map<String, String> parameters = new LinkedHashMap<>();
            parameters.put("chain_id", CHAIN);
            parameters.put("intent_id", intentIdHex);
            DomainApiResponse response = api.handle(new DomainApiRequest(AssetPaymentsDomainApi.RECEIPT,
                    DomainHttpMethod.GET, "chains/" + CHAIN + "/payments/receipts/" + intentIdHex, parameters,
                    Map.of(), new byte[0]));
            assertThat(response.status()).isEqualTo(200);
            return JSON.readTree(response.body());
        }
    }

    /** A plain in-memory MPF node store. */
    static final class MemoryStore implements com.bloxbean.cardano.vds.core.api.NodeStore {
        private final Map<String, byte[]> nodes = new java.util.HashMap<>();

        @Override public byte[] get(byte[] hash) { return nodes.get(HEX.formatHex(hash)); }
        @Override public void put(byte[] hash, byte[] node) { nodes.put(HEX.formatHex(hash), node.clone()); }
        @Override public void delete(byte[] hash) { nodes.remove(HEX.formatHex(hash)); }
    }

    // ------------------------------------------------------------------ the proof view, as both routes name it

    static OutcomeProof parse(JsonNode view) {
        List<EffectProofStep> path = new ArrayList<>();
        for (JsonNode step : view.path("merklePath")) {
            path.add(new EffectProofStep(EffectProofSide.valueOf(step.path("side").asText()),
                    HEX.parseHex(step.path("siblingHashHex").asText())));
        }
        return new OutcomeProof(HEX.parseHex(view.path("recordCborHex").asText()), view.path("count").asInt(), path,
                HEX.parseHex(view.path("blockEntryCborHex").asText()), view.path("stateHeight").asLong(), HEX.parseHex(view.path("stateRootHex").asText()),
                HEX.parseHex(view.path("stateProofWireHex").asText()));
    }

    static ObjectNode expectation(String source, String keyHex, Long height, Integer ordinal) {
        ObjectNode out = JSON.createObjectNode();
        out.put("source", source);
        out.put("lookupKeyHex", keyHex);
        if (height != null) out.put("height", height);
        if (ordinal != null) out.put("ordinal", ordinal);
        return out;
    }

    static OutcomeProofVerifier.Result verify(JsonNode proof, JsonNode expected, String trustedRootHex) {
        OutcomeProof parsed;
        try {
            parsed = parse(proof);
        } catch (RuntimeException malformed) {
            return new OutcomeProofVerifier.Result(Optional.empty(), "malformed proof view: " + malformed.getMessage());
        }
        byte[] key = HEX.parseHex(expected.path("lookupKeyHex").asText());
        OutcomeProofVerifier.Expected expectation = expected.has("height")
                ? OutcomeProofVerifier.Expected.at(expected.path("source").asText(), key,
                expected.path("height").asLong(), expected.path("ordinal").asInt())
                : OutcomeProofVerifier.Expected.of(expected.path("source").asText(), key);
        return OutcomeProofVerifier.verifyFor(parsed, expectation, HEX.parseHex(trustedRootHex), PROFILE);
    }

    static String flip(String hex, int byteIndex) {
        byte[] bytes = HEX.parseHex(hex);
        int index = byteIndex < 0 ? bytes.length + byteIndex : byteIndex;
        bytes[index] ^= 0x01;
        return HEX.formatHex(bytes);
    }

    // ------------------------------------------------------------------ the file

    static ObjectNode vectors() throws Exception {
        World world = new World();
        String rootHex = HEX.formatHex(world.root);
        ObjectNode out = JSON.createObjectNode();
        out.put("profile", PROFILE);
        out.put("chainId", CHAIN);
        out.put("source", SOURCE);
        out.put("trustedRoot", rootHex);
        out.put("rootHeight", world.rootHeight);
        out.put("anchorTx", ANCHOR_TX);

        ArrayNode receipts = out.putArray("receipts");
        List<Hash32> all = new ArrayList<>(world.accepted);
        all.add(world.rejected);
        for (Hash32 intentId : all) {
            JsonNode response = world.receipt(intentId.hex());
            OutcomeProofVerifier.Result result = verify(response.path("proof"),
                    expectation(SOURCE, intentId.hex(), null, null), rootHex);
            assertThat(result.valid()).as(result.reason()).isTrue();
            PaymentsRecords.ReceiptV1 receipt = PaymentsRecords.ReceiptV1.decode(result.record().orElseThrow().body());
            assertThat(receipt.intentId()).isEqualTo(intentId);
            ObjectNode entry = receipts.addObject();
            entry.put("intentId", intentId.hex());
            entry.set("response", response);
            ObjectNode verified = entry.putObject("receipt");
            verified.put("intentId", receipt.intentId().hex());
            verified.put("accountId", HEX.formatHex(receipt.accountId()));
            verified.put("action", receipt.action());
            verified.put("assetUnit", receipt.asset().map(asset -> HEX.formatHex(asset.policyId())
                    + HEX.formatHex(asset.assetName())).orElse(null));
            verified.put("amount", receipt.amount().toString());
            verified.put("outcome", receipt.outcome().name());
            verified.put("reason", receipt.reason());
            verified.put("height", receipt.height());
            entry.put("bodyHex", HEX.formatHex(receipt.encode()));
        }
        out.set("notIndexed", world.receipt("ab".repeat(32)));

        // One accepted receipt with a full path (ordinal 4 of 5: a pass-through, then two RIGHT/LEFT folds), the
        // mutation base.
        JsonNode base = receipts.get(4).path("response").path("proof");
        String intent = all.get(4).hex();
        long height = base.path("height").asLong();
        int ordinal = base.path("ordinal").asInt();
        ArrayNode mutations = out.putArray("mutations");
        Map<String, Mutation> cases = new LinkedHashMap<>();
        cases.put("expected source", new Mutation(p -> { }, expectation("payments", intent, null, null), rootHex));
        cases.put("expected lookup key", new Mutation(p -> { }, expectation(SOURCE, all.get(3).hex(), null, null),
                rootHex));
        cases.put("expected height", new Mutation(p -> { }, expectation(SOURCE, intent, height + 1, ordinal),
                rootHex));
        cases.put("expected ordinal", new Mutation(p -> { }, expectation(SOURCE, intent, height, ordinal - 1),
                rootHex));
        cases.put("trusted root", new Mutation(p -> { }, expectation(SOURCE, intent, null, null),
                flip(rootHex, 0)));
        // ADR-071 I11: the entry key is derived from the record's height, so a record re-stamped with another
        // height is proved against that height's key, which the state proof does not prove.
        cases.put("record height", new Mutation(p -> p.put("recordCborHex", HEX.formatHex(withHeight(p,
                height + 1))), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("record ordinal", new Mutation(p -> p.put("recordCborHex", HEX.formatHex(withOrdinal(p, ordinal - 1))),
                expectation(SOURCE, intent, null, null), rootHex));
        cases.put("record body", new Mutation(p -> p.put("recordCborHex", flip(p.path("recordCborHex").asText(), -1)),
                expectation(SOURCE, intent, null, null), rootHex));
        cases.put("record non-canonical", new Mutation(p -> p.put("recordCborHex",
                HEX.formatHex(nonCanonicalOrdinal(p))), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("record trailing byte", new Mutation(p -> p.put("recordCborHex",
                p.path("recordCborHex").asText() + "00"), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("count", new Mutation(p -> p.put("count", p.path("count").asInt() + 1),
                expectation(SOURCE, intent, null, null), rootHex));
        cases.put("merkle sibling", new Mutation(p -> {
            ObjectNode step = (ObjectNode) firstSibling(p);
            step.put("siblingHashHex", flip(step.path("siblingHashHex").asText(), 0));
        }, expectation(SOURCE, intent, null, null), rootHex));
        cases.put("merkle side", new Mutation(p -> {
            ObjectNode step = (ObjectNode) firstSibling(p);
            step.put("side", step.path("side").asText().equals("LEFT") ? "RIGHT" : "LEFT");
        }, expectation(SOURCE, intent, null, null), rootHex));
        cases.put("merkle extra step", new Mutation(p -> ((ArrayNode) p.path("merklePath")).addObject()
                .put("side", "PASS_THROUGH").put("siblingHashHex", ""), expectation(SOURCE, intent, null, null),
                rootHex));
        cases.put("merkle missing step", new Mutation(p -> ((ArrayNode) p.path("merklePath")).remove(0),
                expectation(SOURCE, intent, null, null), rootHex));
        cases.put("block entry messages root", new Mutation(p -> p.put("blockEntryCborHex",
                flip(p.path("blockEntryCborHex").asText(), 3)), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("block entry outcome root", new Mutation(p -> p.put("blockEntryCborHex",
                flip(p.path("blockEntryCborHex").asText(), 40)), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("block entry parent root", new Mutation(p -> p.put("blockEntryCborHex",
                flip(p.path("blockEntryCborHex").asText(), -1)), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("block entry of another height", new Mutation(p -> p.put("blockEntryCborHex",
                HEX.formatHex(world.ledger.entry(height + 1).canonicalBytes())), expectation(SOURCE, intent, null,
                null), rootHex));
        cases.put("state proof wire", new Mutation(p -> p.put("stateProofWireHex",
                flip(p.path("stateProofWireHex").asText(), -1)), expectation(SOURCE, intent, null, null), rootHex));
        cases.put("state proof truncated", new Mutation(p -> {
            String wire = p.path("stateProofWireHex").asText();
            p.put("stateProofWireHex", wire.substring(0, wire.length() - 2));
        }, expectation(SOURCE, intent, null, null), rootHex));
        cases.put("state root field", new Mutation(p -> p.put("stateRootHex", flip(rootHex, 31)),
                expectation(SOURCE, intent, null, null), rootHex));
        cases.put("state height below the record", new Mutation(p -> p.put("stateHeight", height - 1),
                expectation(SOURCE, intent, null, null), rootHex));
        for (Map.Entry<String, Mutation> entry : cases.entrySet()) {
            ObjectNode proof = base.deepCopy();
            entry.getValue().change().accept(proof);
            OutcomeProofVerifier.Result result = verify(proof, entry.getValue().expected(),
                    entry.getValue().trustedRoot());
            assertThat(result.valid()).as(entry.getKey()).isFalse();
            ObjectNode mutation = mutations.addObject();
            mutation.put("name", entry.getKey());
            mutation.set("proof", proof);
            mutation.set("expected", entry.getValue().expected());
            mutation.put("trustedRoot", entry.getValue().trustedRoot());
            mutation.put("valid", false);
            mutation.put("reason", result.reason());
        }
        // The base itself, with a saved receipt's height and ordinal: valid.
        ObjectNode saved = mutations.addObject();
        saved.put("name", "saved receipt position");
        saved.set("proof", base);
        saved.set("expected", expectation(SOURCE, intent, height, ordinal));
        saved.put("trustedRoot", rootHex);
        OutcomeProofVerifier.Result savedResult = verify(base, saved.path("expected"), rootHex);
        assertThat(savedResult.valid()).as(savedResult.reason()).isTrue();
        saved.put("valid", true);
        saved.put("reason", "");

        out.set("innerMismatch", innerMismatch(world));
        out.set("mpf", mpf(world));
        out.set("receiptBodies", receiptBodies());
        out.set("boundaries", boundaries());
        return out;
    }

    // ------------------------------------------------------------------ hardening vectors (review E13, E24, E25)

    static String cbor(Object... items) {
        return HEX.formatHex(cborBytes(java.util.List.of(items)));
    }

    /** Definite, shortest-form CBOR of nested lists, byte arrays, strings, longs and BigIntegers. */
    static byte[] cborBytes(Object item) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        writeCbor(out, item);
        return out.toByteArray();
    }

    static void writeCbor(java.io.ByteArrayOutputStream out, Object item) {
        if (item instanceof List<?> list) {
            head(out, 4, BigInteger.valueOf(list.size()));
            list.forEach(element -> writeCbor(out, element));
        } else if (item instanceof byte[] bytes) {
            head(out, 2, BigInteger.valueOf(bytes.length));
            out.writeBytes(bytes);
        } else if (item instanceof String text) {
            byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            head(out, 3, BigInteger.valueOf(bytes.length));
            out.writeBytes(bytes);
        } else if (item instanceof Tagged tagged) {
            head(out, 6, BigInteger.valueOf(tagged.tag()));
            writeCbor(out, tagged.item());
        } else if (item instanceof BigInteger value) {
            head(out, 0, value);
        } else if (item instanceof Number value) {
            head(out, 0, BigInteger.valueOf(value.longValue()));
        } else {
            throw new IllegalArgumentException("unsupported " + item);
        }
    }

    static void head(java.io.ByteArrayOutputStream out, int major, BigInteger n) {
        int type = major << 5;
        if (n.compareTo(BigInteger.valueOf(24)) < 0) {
            out.write(type | n.intValue());
            return;
        }
        if (n.signum() < 0 || n.bitLength() > 64) throw new IllegalArgumentException("not a CBOR uint: " + n);
        int size = n.bitLength() <= 8 ? 1 : n.bitLength() <= 16 ? 2 : n.bitLength() <= 32 ? 4 : 8;
        out.write(type | (size == 1 ? 24 : size == 2 ? 25 : size == 4 ? 26 : 27));
        byte[] raw = n.toByteArray();
        byte[] fixed = new byte[size];
        int copy = Math.min(raw.length, size);
        System.arraycopy(raw, raw.length - copy, fixed, size - copy, copy);
        out.writeBytes(fixed);
    }

    /** ReceiptV1 bodies at and past the Java codec's limits, each with the ledger's verdict. */
    static ArrayNode receiptBodies() {
        byte[] intent = filled(32, 0x71);
        byte[] account = filled(28, 0x72);
        byte[] policy = filled(28, 0x73);
        BigInteger u64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
        Map<String, Object[]> cases = new LinkedHashMap<>();
        cases.put("accepted ada", new Object[] {1, intent, account, "TRANSFER", List.of(new byte[0], new byte[0]), 5,
                0, "", 9});
        cases.put("accepted no asset", new Object[] {1, intent, account, "REGISTER_ACCOUNT", List.of(), 0, 0, "", 9});
        cases.put("token", new Object[] {1, intent, account, "TRANSFER", List.of(policy, filled(32, 0x41)), u64, 0,
                "", 9});
        cases.put("policy 27 bytes", new Object[] {1, intent, account, "TRANSFER", List.of(filled(27, 1),
                new byte[0]), 5, 0, "", 9});
        cases.put("empty policy, a name", new Object[] {1, intent, account, "TRANSFER", List.of(new byte[0],
                filled(3, 0x41)), 5, 0, "", 9});
        cases.put("name 33 bytes", new Object[] {1, intent, account, "TRANSFER", List.of(policy, filled(33, 0x41)), 5,
                0, "", 9});
        cases.put("asset of one item", new Object[] {1, intent, account, "TRANSFER", List.of(policy), 5, 0, "", 9});
        cases.put("empty action", new Object[] {1, intent, account, "", List.of(), 5, 0, "", 9});
        cases.put("action 64 bytes", new Object[] {1, intent, account, "A".repeat(64), List.of(), 5, 0, "", 9});
        cases.put("action 65 bytes", new Object[] {1, intent, account, "A".repeat(65), List.of(), 5, 0, "", 9});
        cases.put("action 33 two-byte chars", new Object[] {1, intent, account, "\u00e9".repeat(33), List.of(), 5, 0,
                "", 9});
        cases.put("rejected without reason", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 1, "", 9});
        cases.put("accepted with reason", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 0, "X", 9});
        cases.put("rejected", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 1, "INSUFFICIENT_BALANCE",
                9});
        cases.put("outcome 2", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 2, "X", 9});
        cases.put("version 2", new Object[] {2, intent, account, "TRANSFER", List.of(), 5, 0, "", 9});
        cases.put("account 29 bytes", new Object[] {1, intent, filled(29, 1), "TRANSFER", List.of(), 5, 0, "", 9});
        cases.put("intent 31 bytes", new Object[] {1, filled(31, 1), account, "TRANSFER", List.of(), 5, 0, "", 9});
        cases.put("height 2^63-1", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 0, "",
                BigInteger.valueOf(Long.MAX_VALUE)});
        cases.put("height 2^63", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 0, "",
                BigInteger.ONE.shiftLeft(63)});
        cases.put("eight fields", new Object[] {1, intent, account, "TRANSFER", List.of(), 5, 0, ""});
        ArrayNode out = JSON.createArrayNode();
        for (Map.Entry<String, Object[]> entry : cases.entrySet()) {
            String hex = cbor(entry.getValue());
            boolean valid;
            try {
                PaymentsRecords.ReceiptV1.decode(HEX.parseHex(hex));
                valid = true;
            } catch (RuntimeException refused) {
                valid = false;
            }
            out.addObject().put("name", entry.getKey()).put("bodyHex", hex).put("valid", valid);
        }
        // The same accepted body with its amount (5) in a two-byte head: the codec decodes canonical CBOR only.
        String nonShortest = "8901" + "5820" + HEX.formatHex(intent) + "581c" + HEX.formatHex(account) + "6152" + "80"
                + "1805" + "00" + "60" + "09";
        boolean valid;
        try {
            PaymentsRecords.ReceiptV1.decode(HEX.parseHex(nonShortest));
            valid = true;
        } catch (RuntimeException refused) {
            valid = false;
        }
        out.addObject().put("name", "amount in a non-shortest head").put("bodyHex", nonShortest).put("valid", valid);
        return out;
    }

    /**
     * Outcome proofs whose leaf carries a block time at the JavaScript and Java integer limits, and MPF proofs that
     * only the preflight's shape rules (or the tagged-step rule) refuse, each with Java's verdict.
     */
    static ObjectNode boundaries() throws Exception {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode outcomes = out.putArray("outcomes");
        BigInteger[] times = {BigInteger.ONE.shiftLeft(53), BigInteger.ONE.shiftLeft(53).add(BigInteger.ONE),
                BigInteger.valueOf(Long.MAX_VALUE), BigInteger.ONE.shiftLeft(63)};
        for (BigInteger time : times) {
            long height = 9;
            OutcomeRecordV1 record = new OutcomeRecordV1(height, 0, SOURCE, filled(32, 0x62),
                    PaymentsRecords.ReceiptV1.decode(HEX.parseHex(cbor(1, filled(32, 0x62), filled(28, 0x72),
                            "TRANSFER", List.of(), 5, 0, "", height))).encode());
            byte[] leaf = cborBytes(List.of(1L, filled(32, 0x11), 1L, OutcomeKeys.outcomesRoot(List.of(record.hash())),
                    1L, time, filled(32, 0x12)));
            byte[] key = FinalizedBlockMessageRootIndex.blockKey(height);
            MpfTrie trie = new MpfTrie(new MemoryStore());
            for (int i = 0; i < 9; i++) trie.put(("t/" + i).getBytes(), new byte[] {(byte) i});
            trie.put(key, leaf);
            ObjectNode proof = JSON.createObjectNode();
            proof.put("height", height);
            proof.put("ordinal", 0);
            proof.put("recordCborHex", HEX.formatHex(record.encode()));
            proof.put("count", 1);
            proof.putArray("merklePath");
            proof.put("blockEntryCborHex", HEX.formatHex(leaf));
            proof.put("stateHeight", 12);
            proof.put("stateRootHex", HEX.formatHex(trie.getRootHash()));
            proof.put("stateProofWireHex", HEX.formatHex(trie.getProofWire(key).orElseThrow()));
            OutcomeProofVerifier.Result result = verify(proof, expectation(SOURCE, HEX.formatHex(filled(32, 0x62)),
                    null, null), HEX.formatHex(trie.getRootHash()));
            ObjectNode entry = outcomes.addObject();
            entry.put("name", "block time " + time);
            entry.set("proof", proof);
            entry.put("lookupKeyHex", HEX.formatHex(filled(32, 0x62)));
            entry.put("trustedRoot", HEX.formatHex(trie.getRootHash()));
            entry.put("valid", result.valid());
            entry.put("reason", result.reason());
        }
        ArrayNode mpf = out.putArray("mpf");
        // An untagged Branch step: the decoder refuses a step without its constructor tag.
        MpfTrie trie = new MpfTrie(new MemoryStore());
        for (int i = 0; i < 40; i++) trie.put(("u/" + i).getBytes(), new byte[] {(byte) i});
        byte[] key = "u/7".getBytes();
        byte[] wire = trie.getProofWire(key).orElseThrow();
        int at = indexOf(wire, new byte[] {(byte) 0xd8, 0x79, (byte) 0x82});
        assertThat(at).as("a Branch step").isGreaterThan(0);
        byte[] untagged = new byte[wire.length - 2];
        System.arraycopy(wire, 0, untagged, 0, at);
        System.arraycopy(wire, at + 2, untagged, at, wire.length - at - 2);
        addCrafted(mpf, "untagged branch", trie.getRootHash(), key, new byte[] {7}, untagged);
        addCrafted(mpf, "tagged branch (control)", trie.getRootHash(), key, new byte[] {7}, wire);
        // The exclusion shape rules: a terminal Leaf at an odd cursor whose key hash has no raw byte above 15, and a
        // terminal Fork at an odd cursor that reconstructs an odd-leaf-shaped prefix. Each root is the one the
        // upstream fold computes, so only the rule refuses; the controls differ in one byte and verify.
        for (int i = 0; i < 64; i++) {
            byte[] absent = ("shape/" + i).getBytes();
            int[] path = nibbles(com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(absent));
            if (path[1] == 0) continue;
            byte[] neighbors = filled(128, 0x31);
            byte[] keyHash = new byte[32];
            keyHash[0] = (byte) ((path[0] << 4) | ((path[1] + 1) % 16));
            for (int b = 1; b < 32; b++) keyHash[b] = 0x05;
            byte[] leafWire = cborBytes(List.of(new Tagged(121, List.of(0, neighbors)),
                    new Tagged(123, List.of(0, keyHash, filled(32, 0x44)))));
            addShape(mpf, "odd terminal leaf, raw bytes <= 15", absent, leafWire);
            byte[] controlHash = keyHash.clone();
            controlHash[31] = 0x10;
            addShape(mpf, "odd terminal leaf, a raw byte above 15 (control)", absent,
                    cborBytes(List.of(new Tagged(121, List.of(0, neighbors)),
                            new Tagged(123, List.of(0, controlHash, filled(32, 0x44))))));
            byte[] prefix = new byte[32];
            byte[] forkWire = cborBytes(List.of(new Tagged(121, List.of(0, neighbors)),
                    new Tagged(122, List.of(0, new Tagged(121, List.of(0, prefix, filled(32, 0x45)))))));
            addShape(mpf, "odd terminal fork, odd-leaf-shaped prefix", absent, forkWire);
            addShape(mpf, "odd terminal fork, one nibble shorter (control)", absent,
                    cborBytes(List.of(new Tagged(121, List.of(0, neighbors)),
                            new Tagged(122, List.of(0, new Tagged(121, List.of(0, new byte[31], filled(32, 0x45))))))));
            break;
        }
        return out;
    }

    record Tagged(int tag, Object item) {
    }

    static int indexOf(byte[] bytes, byte[] pattern) {
        outer:
        for (int i = 0; i + pattern.length <= bytes.length; i++) {
            for (int j = 0; j < pattern.length; j++) if (bytes[i + j] != pattern[j]) continue outer;
            return i;
        }
        return -1;
    }

    static int[] nibbles(byte[] bytes) {
        int[] out = new int[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[2 * i] = (bytes[i] >> 4) & 0x0f;
            out[2 * i + 1] = bytes[i] & 0x0f;
        }
        return out;
    }

    static void addCrafted(ArrayNode cases, String name, byte[] root, byte[] key, byte[] value, byte[] wire) {
        addMpf(cases, name, root, key, value, wire);
    }

    /** An absence proof whose root is the upstream fold's, so only the preflight's shape rule can refuse it. */
    static void addShape(ArrayNode cases, String name, byte[] key, byte[] wire) throws Exception {
        Class<?> decoder = Class.forName("com.bloxbean.cardano.vds.mpf.proof.ProofDecoder");
        java.lang.reflect.Method decode = decoder.getDeclaredMethod("decode", byte[].class, int.class);
        decode.setAccessible(true);
        com.bloxbean.cardano.vds.mpf.proof.WireProof proof =
                (com.bloxbean.cardano.vds.mpf.proof.WireProof) decode.invoke(null, wire, 32);
        com.bloxbean.cardano.vds.core.api.HashFunction hash = com.bloxbean.cardano.vds.core.hash.Blake2b256::digest;
        byte[] root = proof.computeRoot(key, null, false, hash,
                new com.bloxbean.cardano.vds.mpf.commitment.MpfCommitmentScheme(hash));
        assertThat(com.bloxbean.cardano.vds.mpf.proof.ProofVerifier.verify(root, key, null, false, wire))
                .as("the upstream fold accepts " + name).isTrue();
        addMpf(cases, name, root, key, null, wire);
    }

    /**
     * Native MPF inclusion and absence proofs of the same trie with {@link AppChainProofVerifier}'s verdicts: the
     * proofs a wallet saves for exits (exit leaves, claims, deposit records and absences).
     */
    static ObjectNode mpf(World world) {
        ObjectNode out = JSON.createObjectNode();
        out.put("root", HEX.formatHex(world.root));
        ArrayNode cases = out.putArray("cases");
        List<String> present = new ArrayList<>(world.ledger.state.keySet()).subList(0, 6);
        for (String keyHex : present) {
            byte[] key = HEX.parseHex(keyHex);
            byte[] value = world.ledger.state.get(keyHex);
            byte[] wire = world.trie.getProofWire(key).orElseThrow();
            addMpf(cases, "present " + keyHex.substring(0, 12), world.root, key, value, wire);
            addMpf(cases, "present as absent " + keyHex.substring(0, 12), world.root, key, null, wire);
            addMpf(cases, "present, other value", world.root, key, new byte[] {1, 2, 3}, wire);
        }
        for (int i = 0; i < 24; i++) {
            byte[] key = ("absent/" + i).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] wire = world.trie.getProofWire(key).orElseThrow();
            addMpf(cases, "absent " + i, world.root, key, null, wire);
            addMpf(cases, "absent as present " + i, world.root, key, new byte[] {9}, wire);
            if (i < 6) {
                byte[] bad = wire.clone();
                bad[bad.length - 1 - i] ^= 0x01;
                addMpf(cases, "absent, flipped " + i, world.root, key, null, bad);
                addMpf(cases, "absent, other root " + i, flip(world.root), key, null, wire);
            }
        }
        return out;
    }

    static byte[] flip(byte[] bytes) {
        byte[] out = bytes.clone();
        out[0] ^= 0x01;
        return out;
    }

    static void addMpf(ArrayNode cases, String name, byte[] root, byte[] key, byte[] value, byte[] wire) {
        ObjectNode entry = cases.addObject();
        entry.put("name", name);
        entry.put("rootHex", HEX.formatHex(root));
        entry.put("keyHex", HEX.formatHex(key));
        if (value == null) entry.putNull("valueHex"); else entry.put("valueHex", HEX.formatHex(value));
        entry.put("wireHex", HEX.formatHex(wire));
        entry.put("valid", value == null ? AppChainProofVerifier.verifyMpfExclusion(root, key, wire)
                : AppChainProofVerifier.verifyMpfInclusion(root, key, value, wire));
    }

    record Mutation(Consumer<ObjectNode> change, ObjectNode expected, String trustedRoot) {
    }

    static JsonNode firstSibling(ObjectNode proof) {
        for (JsonNode step : proof.path("merklePath")) {
            if (!step.path("side").asText().equals("PASS_THROUGH")) return step;
        }
        throw new IllegalStateException("no sibling step");
    }

    static byte[] withHeight(JsonNode proof, long height) {
        OutcomeRecordV1 record = OutcomeRecordV1.decode(HEX.parseHex(proof.path("recordCborHex").asText()));
        return new OutcomeRecordV1(height, record.ordinal(), record.source(), record.lookupKey(), record.body())
                .encode();
    }

    static byte[] withOrdinal(JsonNode proof, int ordinal) {
        OutcomeRecordV1 record = OutcomeRecordV1.decode(HEX.parseHex(proof.path("recordCborHex").asText()));
        return new OutcomeRecordV1(record.height(), ordinal, record.source(), record.lookupKey(), record.body())
                .encode();
    }

    /** The record with its ordinal (a small uint) in a two-byte head: the same value, not canonical. */
    static byte[] nonCanonicalOrdinal(JsonNode proof) {
        byte[] bytes = HEX.parseHex(proof.path("recordCborHex").asText());
        OutcomeRecordV1 record = OutcomeRecordV1.decode(bytes);
        int heightHead = record.height() < 24 ? 1 : record.height() < 256 ? 2 : record.height() < 65_536 ? 3 : 5;
        int at = 1 + heightHead;
        assertThat(record.ordinal()).isLessThan(24);
        byte[] out = new byte[bytes.length + 1];
        System.arraycopy(bytes, 0, out, 0, at);
        out[at] = 0x18;
        out[at + 1] = (byte) record.ordinal();
        System.arraycopy(bytes, at + 1, out, at + 2, bytes.length - at - 1);
        return out;
    }

    /**
     * A block whose one record is keyed by intent A but whose {@code ReceiptV1} names intent B, proved in a trie of
     * its own: the generic verifier accepts it (it does not read bodies), and a client refuses it.
     */
    static ObjectNode innerMismatch(World world) {
        Hash32 keyed = Hash32.of(filled(32, 0x61));
        PaymentsRecords.ReceiptV1 other = PaymentsRecords.ReceiptV1.decode(
                OutcomeRecordV1.decode(world.ledger.outcomes.getFirst().encode()).body());
        long height = 3;
        OutcomeRecordV1 record = new OutcomeRecordV1(height, 0, SOURCE, keyed.bytes(), other.encode());
        byte[] leaf = new FinalizedBlockMessageRootIndex.BlockRecord(filled(32, 0x13), 1,
                OutcomeKeys.outcomesRoot(List.of(record.hash())), 1, T0 + 2_000, filled(32, 0x14)).canonicalBytes();
        byte[] key = FinalizedBlockMessageRootIndex.blockKey(height);
        MpfTrie trie = new MpfTrie(new MemoryStore());
        for (int i = 0; i < 12; i++) trie.put(("filler/" + i).getBytes(), new byte[] {(byte) i});
        trie.put(key, leaf);
        byte[] root = trie.getRootHash();
        ObjectNode proof = JSON.createObjectNode();
        proof.put("height", height);
        proof.put("ordinal", 0);
        proof.put("recordCborHex", HEX.formatHex(record.encode()));
        proof.put("count", 1);
        proof.putArray("merklePath");
        proof.put("blockEntryCborHex", HEX.formatHex(leaf));
        proof.put("stateHeight", 4);
        proof.put("stateRootHex", HEX.formatHex(root));
        proof.put("stateProofWireHex", HEX.formatHex(trie.getProofWire(key).orElseThrow()));
        ObjectNode out = JSON.createObjectNode();
        out.put("intentId", keyed.hex());
        out.put("trustedRoot", HEX.formatHex(root));
        out.set("proof", proof);
        OutcomeProofVerifier.Result result = verify(proof, expectation(SOURCE, keyed.hex(), null, null),
                HEX.formatHex(root));
        assertThat(result.valid()).as(result.reason()).isTrue();
        out.put("genericValid", true);
        out.put("bodyIntentId", other.intentId().hex());
        return out;
    }

    @Test
    void theFileIsWhatTheVerifierAndTheDomainApiProduce() throws Exception {
        // Through text, so number node types compare as the file reads them.
        JsonNode computed = JSON.readTree(JSON.writeValueAsString(vectors()));
        JsonNode file = Files.exists(FILE) ? JSON.readTree(FILE.toFile()) : null;
        if (!computed.equals(file)) {
            Files.createDirectories(OUT.getParent());
            JSON.writeValue(OUT.toFile(), computed);
        }
        assertThat(computed).as("regenerate from " + OUT.toAbsolutePath()).isEqualTo(file);
    }

    @Test
    void everyReceiptAnswerIsAnchoredAtTheTrieRoot() throws Exception {
        World world = new World();
        JsonNode answer = world.receipt(world.rejected.hex());
        assertThat(answer.path("root").path("kind").asText()).isEqualTo("anchored");
        assertThat(answer.path("root").path("anchor").path("stateRoot").asText()).isEqualTo(HEX.formatHex(world.root));
        assertThat(answer.path("receipt").path("outcome").asText()).isEqualTo("REJECTED");
    }
}
