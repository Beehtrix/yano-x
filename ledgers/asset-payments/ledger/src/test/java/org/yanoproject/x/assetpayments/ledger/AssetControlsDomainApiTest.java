package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.plugin.domain.L1TransactionBuilderService;
import org.yanoproject.x.framework.api.plugin.domain.LocalReadModelQueryService;
import org.yanoproject.x.framework.api.plugin.domain.PrivilegedSystemMessageService;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ADMIN2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER1;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.ENFORCER2;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 D9 through the payments domain API over the real ledger: the controls per asset (admin and roles M-of-N,
 * powers, trust labels), frozen, held and paused status per account and asset, forced-transfer records, issuer
 * receipts, the refusal codes, and the issuer-command encoder and message assembly a client uses.
 */
class AssetControlsDomainApiTest {
    static final HexFormat HEX = HexFormat.of();
    final ObjectMapper json = new ObjectMapper();
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final ControlsFixture.Ledger ledger = new ControlsFixture.Ledger();
    final AssetPaymentsDomainApi api = api(ledger.ledger);

    static AssetPaymentsDomainApi api(PaymentsHarness ledger) {
        DomainQueryService queries = new DomainQueryService() {
            @Override
            public List<String> chainIds() {
                return List.of(CHAIN);
            }

            @Override
            public AppQueryResult query(String chainId, String path, byte[] params) {
                return new AppQueryResult(chainId, AssetPaymentsContract.STATE_MACHINE_ID, ledger.height,
                        filled(32, 0x3c), ledger.query(path, params));
            }

            @Override
            public java.util.Optional<String> effectDocument(String chainId, String name) {
                return org.yanoproject.x.assets.contracts.ExitManifestV1.INPUTS_DOCUMENT.equals(name)
                        ? java.util.Optional.of(AssetPaymentsDomainApiTest.VERIFIED_REFS) : java.util.Optional.empty();
            }
        };
        return new AssetPaymentsDomainApi(new DomainApiContext(Map.of(), queries,
                LocalReadModelQueryService.unavailable(), PrivilegedSystemMessageService.unavailable(),
                L1TransactionBuilderService.unavailable()));
    }

    JsonNode call(String routeId, DomainHttpMethod method, String relative, Map<String, String> path,
                  Map<String, List<String>> query, Object body, int status) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.put("chain_id", CHAIN);
        DomainApiResponse response = api.handle(new DomainApiRequest(routeId, method, "chains/" + CHAIN
                + "/payments/" + relative, parameters, query, body == null ? new byte[0]
                : json.writeValueAsBytes(body)));
        JsonNode node = json.readTree(response.body());
        assertThat(response.status()).as(node.toString()).isEqualTo(status);
        return node;
    }

    JsonNode get(String routeId, Map<String, String> path, Map<String, List<String>> query) throws Exception {
        return call(routeId, DomainHttpMethod.GET, "x", path, query, null, 200);
    }

    @Test
    void theControlsOfAnAssetShowTheAdminRolesPowersAndLabels() throws Exception {
        ledger.register(alice, bob);
        JsonNode view = get(AssetPaymentsDomainApi.CONTROLS, Map.of("vault_id", USDM_VAULT.hex()), Map.of());
        JsonNode controls = view.path("controls");
        assertThat(controls.path("powers")).extracting(JsonNode::asText)
                .containsExactly("FREEZE", "FORCED_TRANSFER", "PAUSE");
        assertThat(controls.path("admin").path("mOfN").asText()).isEqualTo("2-of-3");
        assertThat(controls.path("roles").path("forcedTransfer").path("holder").path("mOfN").asText())
                .isEqualTo("2-of-2");
        assertThat(controls.path("roles").path("kycManager").path("heldByAdmin").asBoolean()).isTrue();
        assertThat(controls.path("roles").path("kycManager").path("enabled").asBoolean()).isFalse();
        assertThat(controls.path("trustLabels")).extracting(JsonNode::asText).containsExactly(
                "ISSUER_CAN_FREEZE_ACCOUNTS", "ISSUER_CAN_FORCE_TRANSFERS", "ISSUER_CAN_PAUSE_TRANSFERS");
        assertThat(controls.path("issuerPaused").asBoolean()).isFalse();
        assertThat(controls.path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.controlsKey(USDM_VAULT)));
        assertThat(view.path("vault").path("trustLabels")).extracting(JsonNode::asText)
                .contains("ISSUER_CONTROLLED", "ISSUER_CAN_FORCE_TRANSFERS");
        // A vault without controls answers with none; INFO carries the current controls of a controlled vault.
        assertThat(get(AssetPaymentsDomainApi.CONTROLS, Map.of("vault_id", EURC_VAULT.hex()), Map.of())
                .path("controls").isNull()).isTrue();
        JsonNode info = get(AssetPaymentsDomainApi.INFO, Map.of(), Map.of());
        assertThat(info.path("vaults").get(1).path("controls").path("admin").path("mOfN").asText())
                .isEqualTo("2-of-3");
        assertThat(info.path("vaults").get(0).has("controls")).isFalse();
        // After the members relax FORCED_TRANSFER, the current labels drop it.
        ledger.govern(new PaymentsGovernanceV1.AssetControlsRelax(USDM_VAULT,
                org.yanoproject.x.assetpayments.contracts.AssetControlsV1.FORCED_TRANSFER));
        assertThat(get(AssetPaymentsDomainApi.CONTROLS, Map.of("vault_id", USDM_VAULT.hex()), Map.of())
                .path("controls").path("trustLabels")).extracting(JsonNode::asText)
                .containsExactly("ISSUER_CAN_FREEZE_ACCOUNTS", "ISSUER_CAN_PAUSE_TRANSFERS");
    }

    @Test
    void anAccountSeesItsHoldFreezeAndPausePerAsset() throws Exception {
        ledger.register(alice, bob);
        JsonNode free = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId())), Map.of());
        assertThat(free.path("held").asBoolean()).isFalse();
        assertThat(free.path("assets").get(0).path("canSend").asBoolean()).isTrue();
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.PauseTransfers(true, REASON), PAUSER)).contains("");
        ledger.govern(new PaymentsGovernanceV1.AccountHold(alice.accountId(), REASON));
        JsonNode view = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId())), Map.of());
        assertThat(view.path("held").asBoolean()).isTrue();
        assertThat(view.path("hold").path("reasonHash").asText()).isEqualTo(REASON.hex());
        JsonNode usdm = view.path("assets").get(0);
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("frozen").asBoolean()).isTrue();
        assertThat(usdm.path("issuerPaused").asBoolean()).isTrue();
        assertThat(usdm.path("canSend").asBoolean()).isFalse();
        assertThat(usdm.path("freezeProof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.frozenKey(USDM_VAULT, alice.accountId())));
        JsonNode codes = get(AssetPaymentsDomainApi.REFUSAL_CODES, Map.of(), Map.of()).path("refusals");
        for (String code : ControlRecords.REFUSALS) assertThat(codes.path(code).asText()).isNotBlank();
    }

    /** K5: a sub-minimum forced ALL is reported EXIT_ONLY, as the ledger never queues it; an ordinary claim is not. */
    @Test
    void aSubMinimumForcedAllIsReportedExitOnly() throws Exception {
        ledger.register(alice, bob);
        java.util.List<PaymentsHarness.Message> deposits = new java.util.ArrayList<>(List.of(ledger.ada(alice,
                500_000)));
        deposits.addAll(List.of(ledger.ada(bob, 5_000_000)));
        ledger.block(deposits.toArray(PaymentsHarness.Message[]::new));
        ledger.block(ledger.forced(ledger.nextRequest(), alice, PaymentsHarness.ADA_VAULT, null, alice.address()),
                ledger.forced(ledger.nextRequest(), bob, PaymentsHarness.ADA_VAULT, null, bob.address()));
        JsonNode small = get(AssetPaymentsDomainApi.WITHDRAWALS, Map.of("account_id",
                HEX.formatHex(alice.accountId())), Map.of()).path("withdrawals");
        assertThat(small).hasSize(1);
        assertThat(small.get(0).path("lifecycle").asText()).isEqualTo("EXIT_ONLY");
        JsonNode ordinary = get(AssetPaymentsDomainApi.WITHDRAWALS, Map.of("account_id",
                HEX.formatHex(bob.accountId())), Map.of()).path("withdrawals");
        assertThat(ordinary.get(0).path("lifecycle").asText()).isEqualTo("RESERVED");
    }

    /** K7: availability combines the members' status, the issuer pause, the freeze and the hold, in both routes. */
    @Test
    void availabilityFollowsBothPausesAndTheAccountRestrictions() throws Exception {
        ledger.register(alice, bob);
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT,
                org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus.TRANSFERS_PAUSED));
        JsonNode paused = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId())), Map.of()).path("assets").get(0);
        assertThat(paused.path("canSend").asBoolean()).isFalse();
        assertThat(paused.path("canReceive").asBoolean()).isFalse();
        assertThat(paused.path("transfersEnabled").asBoolean()).isFalse();
        ledger.govern(new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT,
                org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus.ACTIVE));
        assertThat(get(AssetPaymentsDomainApi.INFO, Map.of(), Map.of()).path("vaults").get(1)
                .path("transfersEnabled").asBoolean()).isTrue();
        assertThat(ledger.run(new IssuerCommandV1.PauseTransfers(true, REASON), PAUSER)).contains("");
        assertThat(get(AssetPaymentsDomainApi.INFO, Map.of(), Map.of()).path("vaults").get(1)
                .path("transfersEnabled").asBoolean()).isFalse();
        assertThat(ledger.run(new IssuerCommandV1.PauseTransfers(false, REASON), PAUSER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        JsonNode frozen = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId())), Map.of()).path("assets").get(0);
        assertThat(frozen.path("transfersEnabled").asBoolean()).isTrue();
        assertThat(frozen.path("canSend").asBoolean()).isFalse();
        assertThat(get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(bob.accountId())), Map.of()).path("assets").get(0).path("canSend").asBoolean())
                .isTrue();
    }

    /** UI: the frozen accounts and the issuer receipts of a vault, paged; forced transfers by vault. */
    @Test
    void frozenAccountsIssuerReceiptsAndForcedTransfersArePagedPerVault() throws Exception {
        TestWallet carol = TestWallet.of(3);
        ledger.register(alice, bob, carol);
        ledger.block(ledger.usdm(alice, 100));
        for (TestWallet wallet : List.of(alice, bob, carol)) {
            assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(wallet.accountId(), REASON), FREEZER))
                    .contains("");
        }
        assertThat(ledger.run(new IssuerCommandV1.UnfreezeAccount(bob.accountId()), FREEZER)).contains("");
        // Freezing alice again does not list her twice.
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        JsonNode frozen = get(AssetPaymentsDomainApi.VAULT_FROZEN, Map.of("vault_id", USDM_VAULT.hex()), Map.of());
        assertThat(frozen.path("freezeEffective").asBoolean()).isTrue();
        assertThat(frozen.path("frozen")).extracting(node -> node.path("accountId").asText())
                .containsExactly(HEX.formatHex(carol.accountId()), HEX.formatHex(alice.accountId()));
        JsonNode first = get(AssetPaymentsDomainApi.VAULT_FROZEN, Map.of("vault_id", USDM_VAULT.hex()),
                Map.of("limit", List.of("1")));
        assertThat(first.path("frozen")).hasSize(1);
        JsonNode rest = get(AssetPaymentsDomainApi.VAULT_FROZEN, Map.of("vault_id", USDM_VAULT.hex()),
                Map.of("before", List.of(first.path("nextBefore").asText())));
        assertThat(rest.path("frozen")).extracting(node -> node.path("accountId").asText())
                .containsExactly(HEX.formatHex(alice.accountId()));
        assertThat(ledger.ledger.get(AssetPaymentsContract.frozenSequenceKey(USDM_VAULT))
                .map(bytes -> org.yanoproject.x.assetpayments.contracts.PaymentsRecords.decodeU64s(bytes, 1)[0]))
                .contains(3L);
        // Issuer receipts, newest first, with their plain-words reason.
        assertThat(ledger.run(new IssuerCommandV1.UnfreezeAccount(bob.accountId()), FREEZER)).contains("NOT_FROZEN");
        JsonNode receipts = get(AssetPaymentsDomainApi.VAULT_ISSUER_RECEIPTS, Map.of("vault_id", USDM_VAULT.hex()),
                Map.of());
        assertThat(receipts.path("receipts")).hasSize(6);
        assertThat(receipts.path("receipts").get(0).path("reason").asText()).isEqualTo("NOT_FROZEN");
        assertThat(receipts.path("receipts").get(0).path("reasonText").asText()).isNotBlank();
        assertThat(receipts.path("receipts").get(1).path("reasonText").isNull()).isTrue();
        // Forced transfers filtered by vault.
        assertThat(ledger.run(new IssuerCommandV1.UnfreezeAccount(alice.accountId()), FREEZER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.ForcedTransfer(alice.accountId(), bob.accountId(),
                java.math.BigInteger.TWO, REASON), ENFORCER1, ENFORCER2)).contains("");
        assertThat(get(AssetPaymentsDomainApi.FORCED_TRANSFERS, Map.of(), Map.of("vault",
                List.of(USDM_VAULT.hex()))).path("forcedTransfers")).hasSize(1);
        assertThat(get(AssetPaymentsDomainApi.FORCED_TRANSFERS, Map.of(), Map.of("vault",
                List.of(EURC_VAULT.hex()))).path("forcedTransfers")).isEmpty();
        // The issuer window is shown in info.
        assertThat(get(AssetPaymentsDomainApi.INFO, Map.of(), Map.of()).path("issuerMaxTtlMs").asLong())
                .isEqualTo(AssetPaymentsSettings.DEFAULT_ISSUER_MAX_TTL_MS);
    }

    /** H6: the frozen list is ordered by first freeze, most recent first; a refreeze keeps an account's place. */
    @Test
    void theFrozenListIsMostRecentlyFirstFrozenFirst() throws Exception {
        ledger.register(alice, bob);
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(bob.accountId(), REASON), FREEZER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.UnfreezeAccount(alice.accountId()), FREEZER)).contains("");
        assertThat(ledger.run(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON), FREEZER)).contains("");
        assertThat(get(AssetPaymentsDomainApi.VAULT_FROZEN, Map.of("vault_id", USDM_VAULT.hex()), Map.of())
                .path("frozen")).extracting(node -> node.path("accountId").asText())
                .containsExactly(HEX.formatHex(bob.accountId()), HEX.formatHex(alice.accountId()));
    }

    /** H1: an authority's threshold is a whole number in 1..keys; a fraction is never read down. */
    @Test
    void anAuthorityThresholdMustBeAWholeNumberWithinItsKeys() throws Exception {
        List<String> keys = List.of(HEX.formatHex(alice.keyHash()), HEX.formatHex(bob.keyHash()));
        for (Object threshold : List.of(1.9, 0, 3, "2.0", -1)) {
            for (Map<String, Object> action : List.<Map<String, Object>>of(
                    Map.of("type", "SET_ROLE", "role", "PAUSER", "holder", Map.of("threshold", threshold,
                            "keys", keys)),
                    Map.of("type", "ROTATE_ADMIN", "newAdmin", Map.of("threshold", threshold, "keys", keys)))) {
                call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, "x", Map.of(), Map.of(),
                        Map.of("vaultId", USDM_VAULT.hex(), "notAfterMs", 1, "action", action), 400);
            }
        }
        for (Object threshold : List.of(2, "2")) {
            JsonNode encoded = call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, "x", Map.of(),
                    Map.of(), Map.of("vaultId", USDM_VAULT.hex(), "notAfterMs", 1, "action", Map.of("type",
                            "ROTATE_ADMIN", "newAdmin", Map.of("threshold", threshold, "keys", keys))), 200);
            assertThat(encoded.path("action").path("newAdmin").path("mOfN").asText()).isEqualTo("2-of-2");
        }
    }

    /**
     * H8: a client reads an issuer refusal's words through the same lookup as the receipt route, and the words of a
     * code that several producers share are true for each.
     */
    @Test
    void anIssuerRefusalReadsTheSameWordsAsTheRefusalCodes() throws Exception {
        ledger.register(alice, bob);
        Hash32 id = ledger.nextCommand();
        ledger.block(ledger.issuer(new IssuerCommandV1.ForcedTransfer(alice.accountId(), bob.accountId(),
                java.math.BigInteger.ONE, REASON), id, ENFORCER1, ENFORCER2));
        JsonNode receipt = get(AssetPaymentsDomainApi.ISSUER_RECEIPT, Map.of("vault_id", USDM_VAULT.hex(),
                "command_id", id.hex()), Map.of()).path("receipt");
        assertThat(receipt.path("reason").asText()).isEqualTo("INSUFFICIENT_BALANCE");
        JsonNode words = get(AssetPaymentsDomainApi.REFUSAL_CODES, Map.of(), Map.of()).path("refusals");
        assertThat(receipt.path("reasonText").asText()).isEqualTo(words.path("INSUFFICIENT_BALANCE").asText());
        // Codes an intent, an issuer command and a KYC attestation may all carry name no single producer.
        for (String shared : List.of("UNKNOWN_ACCOUNT", "INSUFFICIENT_BALANCE", "BALANCE_OVERFLOW", "EXIT_MODE",
                "MALFORMED", "UNAUTHENTICATED", "WRONG_DOMAIN", "WRONG_NETWORK", "OUT_OF_RANGE")) {
            assertThat(words.path(shared).asText()).as(shared).isNotEmpty().doesNotContain("attestation")
                    .doesNotContain("intent").doesNotContain("forced transfer").doesNotContain("verifier");
        }
    }

    /**
     * UI: every code an issuer receipt, a control refusal or a members' decision on the controls can carry has plain
     * words: the codes are read from the ledger's own source, so a new one cannot be missed.
     */
    @Test
    void everyControlRefusalCodeHasPlainWords() throws Exception {
        java.util.Set<String> codes = new java.util.TreeSet<>();
        String controls = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/org/yanoproject/x/assetpayments/ledger/AssetControls.java"));
        java.util.regex.Matcher literal = java.util.regex.Pattern.compile(
                "(?:yield|return|refused\\() *\"([A-Z][A-Z_]+)\"").matcher(controls);
        while (literal.find()) codes.add(literal.group(1));
        java.util.regex.Matcher constant = java.util.regex.Pattern.compile("ControlRecords\\.([A-Z][A-Z_]+)")
                .matcher(controls);
        while (constant.find()) codes.add(constant.group(1));
        codes.addAll(ControlRecords.REFUSALS);
        codes.addAll(List.of("EXIT_MODE", "NO_CONTROLS", "NO_CHANGE", "ALREADY_HELD", "NOT_HELD"));
        assertThat(codes).contains("SELF_TRANSFER", "UNKNOWN_ACCOUNT", "UNKNOWN_RECIPIENT", "BAD_AMOUNT",
                "RECIPIENT_FROZEN", "RECIPIENT_HELD", "BALANCE_OVERFLOW");
        JsonNode words = get(AssetPaymentsDomainApi.REFUSAL_CODES, Map.of(), Map.of()).path("refusals");
        for (String code : codes) assertThat(words.path(code).asText()).as(code).isNotBlank();
    }

    @Test
    void forcedTransfersAndIssuerReceiptsAreListed() throws Exception {
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 100));
        Hash32Ids ids = new Hash32Ids(ledger.nextCommand(), ledger.nextCommand());
        ledger.block(ledger.issuer(new IssuerCommandV1.ForcedTransfer(alice.accountId(), bob.accountId(),
                BigInteger.valueOf(25), REASON), ids.first(), ENFORCER1, ENFORCER2));
        ledger.block(ledger.issuer(new IssuerCommandV1.ForcedTransfer(alice.accountId(), alice.accountId(),
                BigInteger.ONE, REASON), ids.second(), ENFORCER1, ENFORCER2));
        JsonNode page = get(AssetPaymentsDomainApi.FORCED_TRANSFERS, Map.of(), Map.of("account",
                List.of(HEX.formatHex(bob.accountId()))));
        assertThat(page.path("forcedTransfers")).hasSize(1);
        JsonNode record = page.path("forcedTransfers").get(0);
        assertThat(record.path("amount").asText()).isEqualTo("25");
        assertThat(record.path("commandId").asText()).isEqualTo(ids.first().hex());
        assertThat(record.path("asset").path("unit").asText()).endsWith("5553444d");
        assertThat(get(AssetPaymentsDomainApi.FORCED_TRANSFERS, Map.of(), Map.of("account",
                List.of(HEX.formatHex(TestWallet.of(9).accountId())))).path("forcedTransfers")).isEmpty();
        JsonNode receipt = get(AssetPaymentsDomainApi.ISSUER_RECEIPT, Map.of("vault_id", USDM_VAULT.hex(),
                "command_id", ids.second().hex()), Map.of());
        assertThat(receipt.path("receipt").path("outcome").asText()).isEqualTo("REJECTED");
        assertThat(receipt.path("receipt").path("reason").asText()).isEqualTo("SELF_TRANSFER");
    }

    record Hash32Ids(org.yanoproject.x.assets.contracts.Hash32 first,
                     org.yanoproject.x.assets.contracts.Hash32 second) {
    }

    @Test
    void aClientEncodesSignsAndAssemblesAnIssuerCommand() throws Exception {
        ledger.register(alice);
        long notAfter = System.currentTimeMillis() + 300_000;
        Map<String, Object> encode = Map.of("vaultId", USDM_VAULT.hex(), "commandId", "ab".repeat(32),
                "notAfterMs", notAfter, "action", Map.of("type", "SET_ROLE", "role", "PAUSER",
                        "holder", Map.of("threshold", 1, "keys", List.of(HEX.formatHex(bob.keyHash())))));
        JsonNode encoded = call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, "x", Map.of(),
                Map.of(), encode, 200);
        byte[] body = HEX.parseHex(encoded.path("bodyHex").asText());
        IssuerCommandV1.Body decoded = IssuerCommandV1.Body.decode(body);
        assertThat(decoded.domainId()).isEqualTo(PaymentsHarness.DOMAIN);
        assertThat(decoded.action()).isInstanceOf(IssuerCommandV1.SetRole.class);
        // Each admin signs the body; the API assembles and pre-checks the message.
        List<Map<String, String>> signatures = List.of(ADMIN1, ADMIN2).stream().map(wallet -> {
            byte[][] cose = wallet.signData(body);
            return Map.of("coseSign1Hex", HEX.formatHex(cose[0]), "coseKeyHex", HEX.formatHex(cose[1]));
        }).toList();
        JsonNode message = call(AssetPaymentsDomainApi.ISSUER_MESSAGE, DomainHttpMethod.POST, "x", Map.of(),
                Map.of(), Map.of("bodyHex", HEX.formatHex(body), "signatures", signatures), 200);
        assertThat(message.path("topic").asText()).isEqualTo(IssuerCommandV1.TOPIC);
        IssuerCommandV1 command = IssuerCommandV1.decode(HEX.parseHex(message.path("bodyHex").asText()));
        assertThat(command.body().encode()).isEqualTo(body);
        assertThat(command.signatures()).hasSize(2);
        // One admin key is below the threshold; a role holder cannot assign roles.
        call(AssetPaymentsDomainApi.ISSUER_MESSAGE, DomainHttpMethod.POST, "x", Map.of(), Map.of(),
                Map.of("bodyHex", HEX.formatHex(body), "signatures", signatures.subList(0, 1)), 422);
        byte[][] pauser = PAUSER.signData(body);
        call(AssetPaymentsDomainApi.ISSUER_MESSAGE, DomainHttpMethod.POST, "x", Map.of(), Map.of(),
                Map.of("bodyHex", HEX.formatHex(body), "signatures", List.of(Map.of("coseSign1Hex",
                        HEX.formatHex(pauser[0]), "coseKeyHex", HEX.formatHex(pauser[1])))), 422);
        // The admin's keys signing from mainnet addresses: the ledger would not count them, so neither does this.
        List<Map<String, String>> mainnet = List.of(ADMIN1, ADMIN2).stream().map(wallet -> {
            byte[] address = wallet.address().clone();
            address[0] = 0x61;
            TestWallet other = new TestWallet(wallet.seed(), wallet.publicKey(), address,
                    org.yanoproject.x.walletauth.CardanoCredential.fromAddress(address));
            byte[][] cose = other.signData(body);
            return Map.of("coseSign1Hex", HEX.formatHex(cose[0]), "coseKeyHex", HEX.formatHex(cose[1]));
        }).toList();
        assertThat(call(AssetPaymentsDomainApi.ISSUER_MESSAGE, DomainHttpMethod.POST, "x", Map.of(), Map.of(),
                Map.of("bodyHex", HEX.formatHex(body), "signatures", mainnet), 422).path("message").asText())
                .contains("network");
        // An encoder refusal: a vault without controls.
        Map<String, Object> uncontrolled = new LinkedHashMap<>(encode);
        uncontrolled.put("vaultId", EURC_VAULT.hex());
        call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, "x", Map.of(), Map.of(), uncontrolled,
                422);
        // Every action type encodes.
        for (Map<String, Object> action : List.<Map<String, Object>>of(
                Map.of("type", "FREEZE_ACCOUNT", "account", HEX.formatHex(alice.accountId()), "reasonHash",
                        REASON.hex()),
                Map.of("type", "UNFREEZE_ACCOUNT", "account", HEX.formatHex(alice.accountId())),
                Map.of("type", "FORCED_TRANSFER", "from", HEX.formatHex(alice.accountId()), "to",
                        HEX.formatHex(bob.accountId()), "amount", "5", "reasonHash", REASON.hex()),
                Map.of("type", "ROTATE_ADMIN", "newAdmin", Map.of("threshold", 2, "keys", List.of(
                        HEX.formatHex(alice.keyHash()), HEX.formatHex(bob.keyHash())))),
                Map.of("type", "PAUSE_TRANSFERS", "paused", true, "reasonHash", REASON.hex()),
                Map.of("type", "SET_KYC_POLICY", "policy", Map.of("requireSender", true, "requireReceiver", false,
                        "verifiers", List.of())))) {
            Map<String, Object> request = new LinkedHashMap<>(encode);
            request.put("action", action);
            JsonNode out = call(AssetPaymentsDomainApi.ISSUER_ENCODE, DomainHttpMethod.POST, "x", Map.of(),
                    Map.of(), request, 200);
            assertThat(out.path("action").path("type").asText()).isEqualTo(action.get("type"));
        }
    }
}
