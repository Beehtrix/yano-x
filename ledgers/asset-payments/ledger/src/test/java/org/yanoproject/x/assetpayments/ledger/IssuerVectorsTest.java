package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 vectors for the web clients (examples/payments-client, examples/issuer-console), which read this one file:
 * IssuerBodyV1 for every action, wire-limit boundaries, a signed IssuerCommandV1, ForcedTransferRecordV1,
 * IssuerReceiptV1, a signed KycAttestationV1, and real domain API responses for a controlled asset under an issuer
 * pause and a KYC policy. The wallets are {@link TestWallet}s; CIP-8 signing is deterministic, so a client that signs
 * with the same seeds reproduces the bytes.
 *
 * <p>The test computes everything and compares it with the file; on a mismatch it writes what it computed to
 * {@code build/issuer-vectors-v1.json} for review.
 */
class IssuerVectorsTest {
    static final Path FILE = Path.of("src/test/resources/asset-payments/issuer-vectors-v1.json");
    static final Path OUT = Path.of("build/issuer-vectors-v1.json");
    static final HexFormat HEX = HexFormat.of();
    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    /** Fields that depend on the node's clock, left out of the captured responses. */
    static final List<String> VOLATILE = List.of("checkedAtMs", "kycCheckedAtMs");

    static final Hash32 DOMAIN_ID = Hash32.of(filled(32, 0x4b));
    static final Hash32 VAULT = Hash32.of(filled(32, 0x02));
    static final Hash32 COMMAND = Hash32.of(filled(32, 0xab));
    static final long NOT_AFTER = 1_765_000_000_000L;
    static final Hash32 REASON = Hash32.of(filled(32, 0x5e));
    static final byte[] A = filled(28, 0x11);
    static final byte[] B = filled(28, 0x22);
    static final TestWallet W1 = TestWallet.of(1);
    static final TestWallet W2 = TestWallet.of(2);
    static final TestWallet W3 = TestWallet.of(3);
    static final AssetControlsV1.Authority AUTHORITY = new AssetControlsV1.Authority(2,
            List.of(W3.keyHash(), W1.keyHash(), W2.keyHash()));

    static Map<String, IssuerCommandV1.Action> actions() {
        Map<String, IssuerCommandV1.Action> actions = new LinkedHashMap<>();
        actions.put("FREEZE_ACCOUNT", new IssuerCommandV1.FreezeAccount(A, REASON));
        actions.put("UNFREEZE_ACCOUNT", new IssuerCommandV1.UnfreezeAccount(A));
        actions.put("FORCED_TRANSFER", new IssuerCommandV1.ForcedTransfer(A, B,
                new BigInteger("18446744073709551615"), REASON));
        actions.put("FORCED_TRANSFER_SMALL", new IssuerCommandV1.ForcedTransfer(A, B, BigInteger.valueOf(25), REASON));
        actions.put("ROTATE_ADMIN", new IssuerCommandV1.RotateAdmin(AUTHORITY));
        actions.put("SET_ROLE", new IssuerCommandV1.SetRole(AssetControlsV1.Role.FORCED_TRANSFER,
                Optional.of(AUTHORITY)));
        actions.put("SET_ROLE_CLEAR", new IssuerCommandV1.SetRole(AssetControlsV1.Role.PAUSER, Optional.empty()));
        actions.put("PAUSE_TRANSFERS", new IssuerCommandV1.PauseTransfers(true, REASON));
        actions.put("RESUME_TRANSFERS", new IssuerCommandV1.PauseTransfers(false, REASON));
        actions.put("SET_KYC_POLICY", new IssuerCommandV1.SetKycPolicy(new AssetControlsV1.KycPolicyV1(true, false,
                List.of(W2.keyHash(), W1.keyHash()))));
        return actions;
    }

    static String body(IssuerCommandV1.Action action, long notAfter) {
        return HEX.formatHex(new IssuerCommandV1.Body(DOMAIN_ID, VAULT, action, COMMAND, notAfter).encode());
    }

    static Map<String, Object> wallet(TestWallet wallet) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("seed", HEX.formatHex(wallet.seed()));
        view.put("publicKey", HEX.formatHex(wallet.publicKey()));
        view.put("keyHash", HEX.formatHex(wallet.keyHash()));
        view.put("address", HEX.formatHex(wallet.address()));
        view.put("accountId", HEX.formatHex(wallet.accountId()));
        return view;
    }

    static Map<String, Object> signature(byte[][] cose) {
        return Map.of("coseSign1", HEX.formatHex(cose[0]), "coseKey", HEX.formatHex(cose[1]));
    }

    /** Wire-limit boundaries: what decodes and what the contracts refuse. */
    static Map<String, Object> boundaries() {
        Map<String, Object> out = new LinkedHashMap<>();
        // A zero amount decodes (the ledger then refuses it with BAD_AMOUNT).
        String zero = body(new IssuerCommandV1.ForcedTransfer(A, B, BigInteger.ZERO, REASON), NOT_AFTER);
        out.put("forcedTransferZeroAmount", Map.of("bodyHex", zero, "decodes", true));
        // The largest expiry is Long.MAX_VALUE; 2^63 does not decode.
        String max = body(new IssuerCommandV1.UnfreezeAccount(A), Long.MAX_VALUE);
        out.put("notAfterLongMax", Map.of("bodyHex", max, "decodes", true));
        out.put("notAfterTwoPow63", Map.of("bodyHex", max.replace("1b7fffffffffffffff", "1b8000000000000000"),
                "decodes", false));
        // A KYC policy that names one verifier twice does not decode.
        String policy = body(actions().get("SET_KYC_POLICY"), NOT_AFTER);
        String first = HEX.formatHex(sorted(W1, W2).getFirst());
        String second = HEX.formatHex(sorted(W1, W2).getLast());
        out.put("kycPolicyDuplicateVerifier", Map.of("bodyHex", policy.replace(second, first), "decodes", false));
        // An authority that names one key twice does not decode.
        String rotate = body(actions().get("ROTATE_ADMIN"), NOT_AFTER);
        List<byte[]> keys = AUTHORITY.keys();
        out.put("authorityDuplicateKey", Map.of("bodyHex", rotate.replace(HEX.formatHex(keys.get(1)),
                HEX.formatHex(keys.get(0))), "decodes", false));
        return out;
    }

    static List<byte[]> sorted(TestWallet... wallets) {
        List<byte[]> keys = new ArrayList<>(Arrays.stream(wallets).map(TestWallet::keyHash).toList());
        keys.sort(Arrays::compareUnsigned);
        return keys;
    }

    static Map<String, Object> vectors() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("_comment", "ADR-066 vectors for the web clients, asserted by IssuerVectorsTest. Wallets are TestWallet"
                + ".of(1..3): seed = the byte repeated 32 times, CIP-30 signData as TestWallet.signData.");
        out.put("domainId", DOMAIN_ID.hex());
        out.put("vaultId", VAULT.hex());
        out.put("commandId", COMMAND.hex());
        out.put("notAfterMs", NOT_AFTER);
        out.put("reasonHash", REASON.hex());
        out.put("wallets", List.of(wallet(W1), wallet(W2), wallet(W3)));
        out.put("authority", Map.of("threshold", AUTHORITY.threshold(),
                "keys", AUTHORITY.keys().stream().map(HEX::formatHex).toList()));
        Map<String, Object> bodies = new LinkedHashMap<>();
        actions().forEach((name, action) -> bodies.put(name, body(action, NOT_AFTER)));
        out.put("bodies", bodies);
        out.put("boundaries", boundaries());

        IssuerCommandV1.Body freeze = new IssuerCommandV1.Body(DOMAIN_ID, VAULT, actions().get("FREEZE_ACCOUNT"),
                COMMAND, NOT_AFTER);
        byte[] bytes = freeze.encode();
        byte[][] s1 = W1.signData(bytes);
        byte[][] s2 = W2.signData(bytes);
        IssuerCommandV1 command = IssuerCommandV1.assemble(freeze, List.of(IssuerCommandV1.signature(s1[0], s1[1]),
                IssuerCommandV1.signature(s2[0], s2[1])));
        out.put("signed", Map.of("body", HEX.formatHex(bytes), "signatures", List.of(signature(s1), signature(s2)),
                "message", HEX.formatHex(command.encode())));

        out.put("forcedTransferRecord", HEX.formatHex(new ControlRecords.ForcedTransferRecordV1(VAULT, COMMAND, A, B,
                BigInteger.valueOf(25), REASON, 42).encode()));
        out.put("issuerReceipt", HEX.formatHex(new ControlRecords.IssuerReceiptV1(VAULT, COMMAND, 2, Optional.of(REASON),
                PaymentsRecords.Outcome.REJECTED, "RECIPIENT_FROZEN", 43).encode()));
        out.put("issuerReceiptAccepted", HEX.formatHex(new ControlRecords.IssuerReceiptV1(VAULT, COMMAND, 4,
                Optional.empty(), PaymentsRecords.Outcome.ACCEPTED, "", 44).encode()));

        KycAttestationV1.Body attestation = new KycAttestationV1.Body(DOMAIN_ID, A, W3.keyHash(), 7,
                1_764_000_000_000L, 1_800_000_000_000L, Hash32.of(filled(32, 0xc1)));
        byte[][] kycCose = W3.signData(attestation.encode());
        KycAttestationV1.Body revocation = new KycAttestationV1.Body(DOMAIN_ID, A, W3.keyHash(), 8,
                1_764_000_000_000L, 0, Hash32.of(filled(32, 0xc1)));
        out.put("kyc", Map.of("body", HEX.formatHex(attestation.encode()), "signature", signature(kycCose),
                "message", HEX.formatHex(KycAttestationV1.assemble(attestation, kycCose[0], kycCose[1]).encode()),
                "revocationBody", HEX.formatHex(revocation.encode())));
        out.put("responses", responses());
        return out;
    }

    /**
     * The domain API's answers on the KYC test chain (USDM and EURC controlled; USDM trusts V1 and V2), with alice
     * attested by V2 and USDM paused by its issuer, and bob unattested.
     */
    static Map<String, Object> responses() throws Exception {
        ControlsFixture.Ledger ledger = new ControlsFixture.Ledger(AssetControlsKycTest.settings(true, true));
        AssetPaymentsDomainApi api = AssetControlsDomainApiTest.api(ledger.ledger);
        TestWallet alice = TestWallet.of(1);
        TestWallet bob = TestWallet.of(2);
        ledger.register(alice, bob);
        ledger.block(AssetControlsKycTest.attest(AssetControlsKycTest.V2, alice, 1,
                AssetControlsKycDomainApiTest.FUTURE));
        assertThat(ledger.run(new IssuerCommandV1.PauseTransfers(true, ControlsFixture.REASON),
                ControlsFixture.PAUSER)).contains("");
        Map<String, Object> out = new LinkedHashMap<>();
        String a = HEX.formatHex(alice.accountId());
        String b = HEX.formatHex(bob.accountId());
        out.put("aliceAccountId", a);
        out.put("bobAccountId", b);
        out.put("info", get(api, AssetPaymentsDomainApi.INFO, Map.of()));
        out.put("vaultControls", get(api, AssetPaymentsDomainApi.CONTROLS, Map.of("vault_id", USDM_VAULT.hex())));
        out.put("aliceControls", get(api, AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id", a)));
        out.put("bobControls", get(api, AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id", b)));
        out.put("aliceKyc", get(api, AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", a)));
        out.put("bobKyc", get(api, AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", b)));
        out.put("kycVerifiers", get(api, AssetPaymentsDomainApi.KYC_VERIFIERS, Map.of()));
        return out;
    }

    static JsonNode get(AssetPaymentsDomainApi api, String route, Map<String, String> path) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.put("chain_id", CHAIN);
        JsonNode node = JSON.readTree(api.handle(new DomainApiRequest(route, DomainHttpMethod.GET, "chains/" + CHAIN
                + "/payments/x", parameters, Map.of(), new byte[0])).body());
        if (node instanceof ObjectNode object) VOLATILE.forEach(object::remove);
        return node;
    }

    @Test
    void theFileIsWhatTheContractsAndTheDomainApiProduce() throws Exception {
        JsonNode computed = JSON.valueToTree(vectors());
        JsonNode file = Files.exists(FILE) ? JSON.readTree(FILE.toFile()) : null;
        if (!computed.equals(file)) {
            Files.createDirectories(OUT.getParent());
            JSON.writeValue(OUT.toFile(), computed);
        }
        assertThat(computed).as("regenerate from " + OUT.toAbsolutePath()).isEqualTo(file);
    }

    @Test
    void everyBodyDecodesBackToItsAction() throws Exception {
        for (Map.Entry<String, IssuerCommandV1.Action> entry : actions().entrySet()) {
            IssuerCommandV1.Body decoded = IssuerCommandV1.Body.decode(HEX.parseHex(body(entry.getValue(), NOT_AFTER)));
            assertThat(decoded.action().name()).as(entry.getKey()).isEqualTo(entry.getValue().name());
            assertThat(HEX.formatHex(decoded.encode())).isEqualTo(body(entry.getValue(), NOT_AFTER));
        }
    }

    @Test
    void theBoundariesDecodeOrNotAsStated() {
        boundaries().forEach((name, value) -> {
            @SuppressWarnings("unchecked") Map<String, Object> vector = (Map<String, Object>) value;
            byte[] bytes = HEX.parseHex((String) vector.get("bodyHex"));
            if ((Boolean) vector.get("decodes")) {
                assertThat(IssuerCommandV1.Body.decode(bytes)).as(name).isNotNull();
            } else {
                assertThatThrownBy(() -> IssuerCommandV1.Body.decode(bytes)).as(name)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        });
    }

    @Test
    void theSignedMessagesDecodeAndVerify() throws Exception {
        IssuerCommandV1 command = IssuerCommandV1.decode(HEX.parseHex((String) ((Map<?, ?>) vectors().get("signed"))
                .get("message")));
        assertThat(command.signatures()).hasSize(2);
        Map<?, ?> kyc = (Map<?, ?>) vectors().get("kyc");
        KycAttestationV1 attestation = KycAttestationV1.decode(HEX.parseHex((String) kyc.get("message")));
        assertThat(attestation.verify().credential().keyHash()).isEqualTo(W3.keyHash());
        assertThat(ControlRecords.IssuerReceiptV1.decode(HEX.parseHex((String) vectors().get("issuerReceipt")))
                .reasonHash()).contains(REASON);
    }
}
