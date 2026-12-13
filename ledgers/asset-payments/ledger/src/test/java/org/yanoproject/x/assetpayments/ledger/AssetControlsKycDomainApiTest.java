package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.CLAIMS;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.UNKNOWN;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.V1;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.V2;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/**
 * ADR-066 D6a through the payments domain API: an account's KYC per asset, the known verifiers and the assets that
 * trust each, and the attestation encoder and assembler a verifier service or the UI uses, with the ledger's
 * pre-checks.
 */
class AssetControlsKycDomainApiTest {
    static final HexFormat HEX = HexFormat.of();
    /** The API judges validity by this node's clock, so an attestation here expires in 2100. */
    static final long FUTURE = 4_102_444_800_000L;
    final ObjectMapper json = new ObjectMapper();
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    final ControlsFixture.Ledger ledger = new ControlsFixture.Ledger(AssetControlsKycTest.settings(true, false));
    final AssetPaymentsDomainApi api = AssetControlsDomainApiTest.api(ledger.ledger);

    JsonNode call(String routeId, DomainHttpMethod method, Map<String, String> path, Map<String, List<String>> query,
                  Object body, int status) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.put("chain_id", CHAIN);
        DomainApiResponse response = api.handle(new DomainApiRequest(routeId, method, "chains/" + CHAIN
                + "/payments/x", parameters, query, body == null ? new byte[0] : json.writeValueAsBytes(body)));
        JsonNode node = json.readTree(response.body());
        assertThat(response.status()).as(node.toString()).isEqualTo(status);
        return node;
    }

    JsonNode get(String routeId, Map<String, String> path) throws Exception {
        return call(routeId, DomainHttpMethod.GET, path, Map.of(), null, 200);
    }

    Map<String, Object> request(TestWallet verifier, TestWallet account, long seq, long expires) {
        return Map.of("account", HEX.formatHex(account.accountId()), "verifier", HEX.formatHex(verifier.keyHash()),
                "seq", seq, "issuedAtMs", PaymentsHarness.T0, "expiresAtMs", expires, "claimsHash", CLAIMS.hex());
    }

    /** Encodes, signs with {@code signer} and assembles; returns the assembler's answer. */
    JsonNode assemble(TestWallet verifier, TestWallet signer, TestWallet account, long seq, long expires,
                      int status)
            throws Exception {
        JsonNode encoded = call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(),
                request(verifier, account, seq, expires), 200);
        byte[] body = HEX.parseHex(encoded.path("bodyHex").asText());
        byte[][] cose = signer.signData(body);
        return call(AssetPaymentsDomainApi.KYC_MESSAGE, DomainHttpMethod.POST, Map.of(), Map.of(),
                Map.of("bodyHex", HEX.formatHex(body), "coseSign1Hex", HEX.formatHex(cose[0]), "coseKeyHex",
                        HEX.formatHex(cose[1])), status);
    }

    @Test
    void aVerifierEncodesSignsAndAssemblesAnAttestationThatTheLedgerStores() throws Exception {
        ledger.register(alice);
        long far = FUTURE;
        JsonNode message = assemble(V1, V1, alice, 1, far, 200);
        assertThat(message.path("topic").asText()).isEqualTo(KycAttestationV1.TOPIC);
        byte[] bytes = HEX.parseHex(message.path("bodyHex").asText());
        assertThat(KycAttestationV1.decode(bytes).body().seq()).isEqualTo(1);
        ledger.block(new PaymentsHarness.Message(KycAttestationV1.TOPIC, bytes));
        assertThat(AssetControlsKycTest.entry(ledger, alice, V1)).isPresent();
        // The ledger's refusals, told before submitting.
        assertThat(assemble(V1, V1, alice, 1, far, 409).path("error").asText()).isEqualTo("STALE_SEQ");
        assertThat(assemble(UNKNOWN, UNKNOWN, alice, 1, far, 422).path("error").asText())
                .isEqualTo("UNKNOWN_VERIFIER");
        assertThat(assemble(V1, V1, carol, 1, far, 422).path("error").asText()).isEqualTo("UNKNOWN_ACCOUNT");
        assertThat(assemble(V1, V2, alice, 2, far, 422).path("error").asText()).isEqualTo("NOT_AUTHORIZED");
        assertThat(assemble(V1, V1, alice, 2, 0, 200).path("revocation").asBoolean()).isTrue();
    }

    /** J1: seq and the times are 0..2^63-1; a larger one is refused before signing and before submitting. */
    @Test
    void aSeqBeyondTwoToTheSixtyThreeIsRefusedWithAClearError() throws Exception {
        ledger.register(alice);
        Map<String, Object> edge = new LinkedHashMap<>(request(V1, alice, 1, FUTURE));
        edge.put("seq", "9223372036854775807");
        assertThat(call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), edge, 200)
                .path("bodyHex").asText()).isNotEmpty();
        Map<String, Object> over = new LinkedHashMap<>(edge);
        over.put("seq", new java.math.BigInteger("9223372036854775808"));
        assertThat(call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), over, 422)
                .path("error").asText()).isEqualTo("OUT_OF_RANGE");
        // A body built elsewhere with seq = 2^63 is refused by the assembler too.
        String body = HEX.formatHex(new KycAttestationV1.Body(PaymentsHarness.DOMAIN, alice.accountId(),
                V1.keyHash(), 1, PaymentsHarness.T0, FUTURE, CLAIMS).encode()).replace("581c"
                + HEX.formatHex(V1.keyHash()) + "01", "581c" + HEX.formatHex(V1.keyHash()) + "1b8000000000000000");
        byte[][] cose = V1.signData(HEX.parseHex(body));
        assertThat(call(AssetPaymentsDomainApi.KYC_MESSAGE, DomainHttpMethod.POST, Map.of(), Map.of(),
                Map.of("bodyHex", body, "coseSign1Hex", HEX.formatHex(cose[0]), "coseKeyHex",
                        HEX.formatHex(cose[1])), 422).path("error").asText()).isEqualTo("OUT_OF_RANGE");
        // The largest seq is accepted end to end.
        JsonNode accepted = assemble(V1, V1, alice, Long.MAX_VALUE, FUTURE, 200);
        ledger.block(new PaymentsHarness.Message(KycAttestationV1.TOPIC,
                HEX.parseHex(accepted.path("bodyHex").asText())));
        assertThat(AssetControlsKycTest.entry(ledger, alice, V1).orElseThrow().seq()).isEqualTo(Long.MAX_VALUE);
    }

    /** J2: a fractional or exponent value is refused, never truncated (0.5 is not a revocation). */
    @Test
    void fractionalValuesAreRefusedInBothEncoders() throws Exception {
        Map<String, Object> fraction = new LinkedHashMap<>(request(V1, alice, 1, FUTURE));
        fraction.put("expiresAtMs", 0.5);
        assertThat(call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), fraction, 400)
                .path("error").asText()).isEqualTo("INVALID_EXPIRESATMS");
        Map<String, Object> exponent = new LinkedHashMap<>(request(V1, alice, 1, FUTURE));
        exponent.put("seq", "1e3");
        call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), exponent, 400);
        Map<String, Object> issuer = new LinkedHashMap<>(Map.of("vaultId", USDM_VAULT.hex(), "notAfterMs", 1.5,
                "action", Map.of("type", "UNFREEZE_ACCOUNT", "account", HEX.formatHex(alice.accountId()))));
        assertThat(call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), issuer, 400)
                .path("error").asText()).isEqualTo("INVALID_NOTAFTERMS");
    }

    /** J3: expiry is judged at the committed block's time, never this node's clock, and that time is returned. */
    @Test
    void kycIsJudgedAtTheCommittedBlockTime() throws Exception {
        ledger.register(alice);
        // Expires two blocks ahead in block time: valid now, not after; long past by any wall clock today.
        long expires = ledger.now() + 2_000;
        ledger.block(AssetControlsKycTest.attest(V1, alice, 1, expires));
        JsonNode valid = get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id",
                HEX.formatHex(alice.accountId())));
        assertThat(valid.path("checkedAtBlockTimeMs").asLong()).isEqualTo(ledger.now());
        assertThat(valid.path("checkedAtHeight").asLong()).isEqualTo(ledger.ledger.height);
        assertThat(valid.path("assets").get(0).path("verified").asBoolean()).isTrue();
        assertThat(get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId()))).path("kyc").path("checkedAtBlockTimeMs").asLong())
                .isEqualTo(ledger.now());
        ledger.block();
        assertThat(ledger.now()).isEqualTo(expires);
        assertThat(get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", HEX.formatHex(alice.accountId())))
                .path("assets").get(0).path("verified").asBoolean()).isFalse();
    }

    /**
     * H3: at a committed height whose block time the node cannot give, KYC is unknown: {@code verified},
     * {@code validNow} and the KYC part of {@code canSend} are null, never false; a flag the policy does not require
     * still answers true, and a freeze still answers false. Before the first block nothing is attested: false.
     */
    @Test
    void kycIsUnknownWhenACommittedBlockHasNoTime() throws Exception {
        String account = HEX.formatHex(alice.accountId());
        JsonNode genesis = get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", account));
        assertThat(genesis.path("checkedAtHeight").asLong()).isZero();
        assertThat(genesis.path("assets")).hasSize(2);
        for (JsonNode asset : genesis.path("assets")) {
            assertThat(asset.path("verified").isBoolean()).isTrue();
            assertThat(asset.path("verified").asBoolean()).isFalse();
        }
        ledger.register(alice, bob);
        ledger.block(AssetControlsKycTest.attest(V1, alice, 1, FUTURE));
        ledger.ledger.blockTimeUnavailable = true;
        JsonNode kyc = get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", account));
        assertThat(kyc.path("checkedAtHeight").asLong()).isPositive();
        assertThat(kyc.path("checkedAtBlockTimeMs").isNull()).isTrue();
        JsonNode usdm = kyc.path("assets").get(0);
        assertThat(usdm.path("verified").isNull()).isTrue();
        assertThat(usdm.path("canSendByKyc").isNull()).isTrue();
        assertThat(usdm.path("canReceiveByKyc").asBoolean()).isTrue();
        JsonNode attested = null;
        for (JsonNode pair : usdm.path("attestations")) {
            if (pair.path("verifier").asText().equals(HEX.formatHex(V1.keyHash()))) attested = pair;
        }
        assertThat(attested.path("seq").asLong()).isEqualTo(1);
        assertThat(attested.path("validNow").isNull()).isTrue();
        JsonNode controls = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id", account))
                .path("assets").get(0);
        assertThat(controls.path("kycVerified").isNull()).isTrue();
        assertThat(controls.path("canSend").isNull()).isTrue();
        assertThat(controls.path("canReceive").asBoolean()).isTrue();
        // A refusal that comes before KYC still answers false.
        ledger.ledger.blockTimeUnavailable = false;
        ledger.block(ledger.issuer(new org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.FreezeAccount(
                alice.accountId(), ControlsFixture.REASON), ledger.nextCommand(), ControlsFixture.FREEZER));
        ledger.ledger.blockTimeUnavailable = true;
        controls = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id", account)).path("assets").get(0);
        assertThat(controls.path("frozen").asBoolean()).isTrue();
        assertThat(controls.path("canSend").isBoolean()).isTrue();
        assertThat(controls.path("canSend").asBoolean()).isFalse();
    }

    /** H7: a well-formed value of any length above 2^63-1 is out of range (422), never malformed (400). */
    @Test
    void aHugeDecimalIsOutOfRangeNotMalformed() throws Exception {
        String huge = "1" + "0".repeat(40);
        for (String field : List.of("seq", "issuedAtMs", "expiresAtMs")) {
            Map<String, Object> over = new LinkedHashMap<>(request(V1, alice, 1, FUTURE));
            over.put(field, huge);
            assertThat(call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), over, 422)
                    .path("error").asText()).as(field).isEqualTo("OUT_OF_RANGE");
            over.put(field, new java.math.BigInteger(huge));
            assertThat(call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), over, 422)
                    .path("error").asText()).as(field).isEqualTo("OUT_OF_RANGE");
            over.put(field, "01");
            call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), over, 400);
        }
        Map<String, Object> issuer = new LinkedHashMap<>(Map.of("vaultId", USDM_VAULT.hex(), "notAfterMs", huge,
                "action", Map.of("type", "UNFREEZE_ACCOUNT", "account", HEX.formatHex(alice.accountId()))));
        assertThat(call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(), issuer, 422)
                .path("error").asText()).isEqualTo("OUT_OF_RANGE");
    }

    /** One pair's stored entry, read directly, before and after its verifier loses every asset's trust; 404 if none. */
    @Test
    void oneEntryIsReadDirectlyWhetherOrNotItsVerifierIsTrusted() throws Exception {
        ledger.register(alice, bob);
        ledger.block(AssetControlsKycTest.attest(V2, alice, 3, FUTURE));
        Map<String, String> pair = Map.of("account_id", HEX.formatHex(alice.accountId()), "verifier",
                HEX.formatHex(V2.keyHash()));
        JsonNode entry = get(AssetPaymentsDomainApi.KYC_ENTRY, pair);
        assertThat(entry.path("seq").asLong()).isEqualTo(3);
        assertThat(entry.path("expiresAtMs").asLong()).isEqualTo(FUTURE);
        assertThat(entry.path("issuedAtMs").asLong()).isEqualTo(PaymentsHarness.T0);
        assertThat(entry.path("claimsHash").asText()).isEqualTo(AssetControlsKycTest.CLAIMS.hex());
        assertThat(entry.path("revoked").asBoolean()).isFalse();
        assertThat(entry.path("verifierKnown").asBoolean()).isTrue();
        assertThat(entry.path("verifierTrusted").asBoolean()).isTrue();
        assertThat(json.convertValue(entry.path("trustedBy"), List.class)).containsExactly(USDM_VAULT.hex());
        assertThat(entry.path("proof").isObject()).isTrue();
        // USDM's policy drops V2: no asset trusts it, and its stored entry is still read.
        assertThat(ledger.run(new org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.SetKycPolicy(
                new org.yanoproject.x.assetpayments.contracts.AssetControlsV1.KycPolicyV1(true, false,
                        List.of(V1.keyHash()))), ControlsFixture.ADMIN1, ControlsFixture.ADMIN2)).contains("");
        JsonNode untrusted = get(AssetPaymentsDomainApi.KYC_ENTRY, pair);
        assertThat(untrusted.path("seq").asLong()).isEqualTo(3);
        assertThat(untrusted.path("verifierKnown").asBoolean()).isTrue();
        assertThat(untrusted.path("verifierTrusted").asBoolean()).isFalse();
        assertThat(untrusted.path("trustedBy")).isEmpty();
        // No entry: a clear 404.
        assertThat(call(AssetPaymentsDomainApi.KYC_ENTRY, DomainHttpMethod.GET, Map.of("account_id",
                HEX.formatHex(bob.accountId()), "verifier", HEX.formatHex(V2.keyHash())), Map.of(), null, 404)
                .path("error").asText()).isEqualTo("KYC_ENTRY_NOT_FOUND");
        call(AssetPaymentsDomainApi.KYC_ENTRY, DomainHttpMethod.GET, Map.of("account_id", "zz", "verifier",
                HEX.formatHex(V2.keyHash())), Map.of(), null, 400);
    }

    /** J5: the ledger's KYC flags and the substandard's own L1 KYC checks are shown apart. */
    @Test
    void theLedgerPolicyAndTheL1ChecksAreShownApart() throws Exception {
        ledger.register(alice);
        JsonNode kyc = get(AssetPaymentsDomainApi.CONTROLS, Map.of("vault_id", USDM_VAULT.hex()))
                .path("controls").path("kyc");
        assertThat(kyc.path("ledgerRequireSender").asBoolean()).isTrue();
        assertThat(kyc.path("ledgerRequireReceiver").asBoolean()).isFalse();
        assertThat(kyc.path("l1Kyc").asText()).isEqualTo("NONE");
        assertThat(get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", HEX.formatHex(alice.accountId())))
                .path("assets").get(0).path("l1Kyc").asText()).isEqualTo("NONE");
    }

    @Test
    void anAccountSeesItsKycPerAssetAndTheKnownVerifiersAreListed() throws Exception {
        ledger.register(alice, bob);
        ledger.block(AssetControlsKycTest.attest(V2, alice, 1, FUTURE));
        JsonNode kyc = get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", HEX.formatHex(alice.accountId())));
        JsonNode usdm = kyc.path("assets").get(0);
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("requireSender").asBoolean()).isTrue();
        assertThat(usdm.path("verified").asBoolean()).isTrue();
        assertThat(usdm.path("attestations")).hasSize(2);
        JsonNode eurc = kyc.path("assets").get(1);
        assertThat(eurc.path("vaultId").asText()).isEqualTo(EURC_VAULT.hex());
        assertThat(eurc.path("verified").asBoolean()).isFalse();
        assertThat(eurc.path("canSendByKyc").asBoolean()).isFalse();
        // The account controls route applies KYC to canSend too.
        JsonNode controls = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId()))).path("assets");
        assertThat(controls.get(0).path("canSend").asBoolean()).isTrue();
        assertThat(controls.get(1).path("canSend").asBoolean()).isFalse();
        JsonNode verifiers = get(AssetPaymentsDomainApi.KYC_VERIFIERS, Map.of()).path("verifiers");
        assertThat(verifiers).hasSize(2);
        for (JsonNode verifier : verifiers) {
            List<String> trustedBy = json.convertValue(verifier.path("trustedBy"), List.class);
            if (verifier.path("verifier").asText().equals(HEX.formatHex(V1.keyHash()))) {
                assertThat(trustedBy).containsExactly(USDM_VAULT.hex(), EURC_VAULT.hex());
            } else {
                assertThat(trustedBy).containsExactly(USDM_VAULT.hex());
            }
        }
    }
}
