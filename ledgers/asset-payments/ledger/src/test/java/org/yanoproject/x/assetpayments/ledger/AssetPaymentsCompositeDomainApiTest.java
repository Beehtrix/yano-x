package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.composite.ComponentDescriptor;
import org.yanoproject.x.composite.ComponentGeneration;
import org.yanoproject.x.composite.CompositeProfile;
import org.yanoproject.x.composite.WorkflowDescriptor;
import org.yanoproject.x.composite.contracts.AggregateQueryLimitsV1;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.composite.contracts.CompositeCommitmentV1;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.plugin.domain.L1TransactionBuilderService;
import org.yanoproject.x.framework.api.plugin.domain.LocalReadModelQueryService;
import org.yanoproject.x.framework.api.plugin.domain.PrivilegedSystemMessageService;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.INTENT_DOMAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.T0;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.envelope;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intent;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.owner;

/**
 * ADR-066 D8 item 4: the payments routes on a composite chain whose {@code asset-payments} is the component
 * {@code payments}. The API resolves the component from the committed profile, reads only its scoped query paths
 * ({@code components/payments/...}), names the resolved ingress topic for submissions and the component's physical key
 * in every proof link; the chain's own top-level paths answer nothing, as a composite's do.
 */
class AssetPaymentsCompositeDomainApiTest {
    static final HexFormat HEX = HexFormat.of();
    static final String COMPONENT = "payments";
    static final String INGRESS = "shop.payments.v1";
    static final long EXPIRY = T0 + 60_000;

    final ObjectMapper json = new ObjectMapper();
    final TestWallet alice = TestWallet.of(1);
    final List<String> paths = new ArrayList<>();
    PaymentsHarness ledger;
    int nonce;

    static Map<String, String> settings() {
        // A payments component always has the escape hatch (ADR-066 D8, Fable M1).
        Map<String, String> settings = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settings.put("machines.asset-payments.component-id", COMPONENT);
        return settings;
    }

    /** The composite's committed profile: the payments component and a second, non-payments component. */
    static byte[] profile(String ingress) {
        ComponentDescriptor payments = new ComponentDescriptor(COMPONENT, "1.0.0", "c".repeat(64),
                "asset-payments:1.0.0", 1, 0, List.of(), AssetPaymentsStateMachine.QUERY_PATHS, 4);
        ComponentDescriptor registry = new ComponentDescriptor("registry", "1.0.0", "d".repeat(64),
                "authenticated-map-component:1.0.0", 1, 0, List.of(), List.of("authenticated-map/point"), 0);
        BindingIrV1 ir = new BindingIrV1(List.of(
                new BindingIrV1.Component(COMPONENT, AssetPaymentsContract.STATE_MACHINE_ID, ingress, Map.of(), 4),
                new BindingIrV1.Component("registry", "authenticated-map-component", "registry.command.v1",
                        Map.of(), 0)), List.of(), BindingIrV1.Limits.DEFAULT);
        WorkflowDescriptor workflow = new WorkflowDescriptor("event-bindings", "1.0.0",
                List.of(ingress, "registry.command.v1"), 1, 0, List.of(payments.generation(),
                registry.generation()), 4);
        return new CompositeProfile(2, "declarative-composite", "1.0.0", List.of(payments, registry),
                List.of(workflow), List.of(), AggregateQueryLimitsV1.DEFAULT, ir.encode()).canonicalBytes();
    }

    AssetPaymentsDomainApi api(byte[] profile) {
        ledger = new PaymentsHarness(settings());
        // Genesis: the component generation is active from height 1.
        ledger.block(T0);
        String scope = "components/" + COMPONENT + "/";
        DomainQueryService queries = new DomainQueryService() {
            @Override
            public List<String> chainIds() {
                return List.of(CHAIN);
            }

            @Override
            public AppQueryResult query(String chainId, String path, byte[] params) {
                paths.add(path);
                byte[] payload;
                if (path.equals(PaymentsComponent.ACTIVE_PROFILE)) {
                    payload = profile;
                } else if (path.startsWith(scope)) {
                    payload = ledger.query(path.substring(scope.length()), params);
                } else {
                    throw new AppQueryException(AppQueryException.Code.UNSUPPORTED, "unsupported composite path");
                }
                // Codex N16: the first profile read can be one block behind the scoped reads that follow it.
                if (path.equals(PaymentsComponent.ACTIVE_PROFILE) && staleProfileReads > 0) {
                    staleProfileReads--;
                    return new AppQueryResult(chainId, "composite", ledger.height - 1, filled(32, 0x3b), payload);
                }
                return new AppQueryResult(chainId, "composite", ledger.height, filled(32, 0x3c), payload);
            }
        };
        return new AssetPaymentsDomainApi(new DomainApiContext(Map.of(), queries,
                LocalReadModelQueryService.unavailable(), PrivilegedSystemMessageService.unavailable(),
                new L1TransactionBuilderService() {
                    @Override public long tipSlot() {
                        return 5_000;
                    }
                    @Override public PricingParameters pricingParameters() {
                        return AssetPaymentsDomainApiTest.MAINNET_PRICING;
                    }
                    @Override public SpendableInput selectSpendableInput(String sourceAddress) {
                        throw new AssertionError("unused");
                    }
                    @Override public UnsignedTransaction buildPayment(PaymentPlan plan) {
                        throw new AssertionError("unused");
                    }
                }));
    }

    @Test
    void theRoutesResolveThePaymentsComponentAndReadOnlyItsScopedPaths() throws Exception {
        AssetPaymentsDomainApi api = api(profile(INGRESS));
        ledger.block(T0 + 1_000, register());
        ProofKeyLayout layout = ProofKeyLayout.composite(COMPONENT);

        JsonNode info = get(api, AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("componentId").asText()).isEqualTo(COMPONENT);
        assertThat(info.path("intentTopic").asText()).isEqualTo(INGRESS);
        // Every proof link names the component's physical key.
        JsonNode status = info.path("domainStatus").path("proof");
        assertThat(status.path("keyHex").asText()).isEqualTo(HEX.formatHex(layout.domainStatusKey()))
                .isEqualTo(HEX.formatHex(CompositeCommitmentV1.componentKey(COMPONENT,
                        AssetPaymentsContract.domainStatusKey())));
        assertThat(status.path("proofPath").asText()).contains("/state/proof/" + HEX.formatHex(
                layout.domainStatusKey()));
        JsonNode adaVault = null;
        for (JsonNode vault : info.path("vaults")) {
            if (vault.path("vaultId").asText().equals(PaymentsHarness.ADA_VAULT.hex())) adaVault = vault;
        }
        assertThat(adaVault).isNotNull();
        assertThat(adaVault.path("proof").path("keyHex").asText()).isEqualTo(HEX.formatHex(
                layout.physicalKey(AssetPaymentsContract.registryKey(PaymentsHarness.ADA_VAULT))));

        JsonNode account = get(api, AssetPaymentsDomainApi.ACCOUNT, "accounts/x",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(account.path("registered").asBoolean()).isTrue();
        assertThat(account.path("proof").path("keyHex").asText()).isEqualTo(HEX.formatHex(
                layout.physicalKey(AssetPaymentsContract.accountKey(alice.accountId()))));

        // Only the profile and the component's scoped paths were read; the top-level INFO answered nothing.
        assertThat(paths).contains(PaymentsComponent.ACTIVE_PROFILE, "components/payments/asset-payments/info")
                .allMatch(path -> path.equals(PaymentsViewQueries.INFO)
                        || path.equals(PaymentsComponent.ACTIVE_PROFILE) || path.startsWith("components/payments/"));
    }

    int staleProfileReads;

    /** Codex N16: a profile read at another committed point than the component's INFO read retries discovery. */
    @Test
    void discoveryIsRetriedWhenTheProfileAndInfoReadsAreAtDifferentPoints() throws Exception {
        AssetPaymentsDomainApi api = api(profile(INGRESS));
        ledger.block(T0 + 1_000, register());
        staleProfileReads = 1;
        paths.clear();
        JsonNode info = get(api, AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("componentId").asText()).isEqualTo(COMPONENT);
        assertThat(paths.stream().filter(PaymentsComponent.ACTIVE_PROFILE::equals)).hasSize(2);
        // A chain that keeps moving between the two reads is reported busy, never answered from mixed points.
        staleProfileReads = Integer.MAX_VALUE;
        assertThatThrownBy(() -> get(api, AssetPaymentsDomainApi.INFO, "info", Map.of()))
                .hasMessageContaining("committed new blocks");
    }

    @Test
    void aPreparedIntentNamesTheComponentsIngressTopic() throws Exception {
        AssetPaymentsDomainApi api = api(profile(INGRESS));
        long notAfter = System.currentTimeMillis() + 120_000;
        IntentEnvelopeV1 registration = new IntentEnvelopeV1(INTENT_DOMAIN, WalletAuthorizer.REGISTER_ACCOUNT,
                alice.accountId(), new IntentEnvelopeV1.Owner(), filled(16, 0xa0), notAfter,
                PaymentsBodies.REGISTER_ACCOUNT);
        byte[][] cose = alice.signData(registration.encode());
        JsonNode prepared = call(api, AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST,
                "intents/message", Map.of(), Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(cose[0]),
                        "coseKeyHex", HEX.formatHex(cose[1])), 200);
        assertThat(prepared.path("topic").asText()).isEqualTo(INGRESS);
        assertThat(prepared.path("submitBody").path("topic").asText()).isEqualTo(INGRESS);
        assertThat(prepared.path("bodyHex").asText())
                .isEqualTo(HEX.formatHex(new PaymentsMessageV1.Owner(cose[0], cose[1]).encode()));
    }

    /** A chain with two payments components has no single ledger to answer for. */
    @Test
    void aChainWithoutExactlyOnePaymentsComponentIsNotAPaymentsChain() throws Exception {
        ComponentDescriptor one = new ComponentDescriptor("pay-a", "1.0.0", "c".repeat(64),
                "asset-payments:1.0.0", 1, 0, List.of(), List.of(PaymentsViewQueries.INFO), 0);
        ComponentDescriptor two = new ComponentDescriptor("pay-b", "1.0.0", "c".repeat(64),
                "asset-payments:1.0.0", 1, 0, List.of(), List.of(PaymentsViewQueries.INFO), 0);
        byte[] twoPayments = CompositeProfile.of("fixed-composite", "1.0.0", List.of(one, two)).canonicalBytes();
        assertThat(PaymentsComponent.active(twoPayments, 5)).extracting(PaymentsComponent::componentId)
                .containsExactly("pay-a", "pay-b");
        AssetPaymentsDomainApi api = api(twoPayments);
        assertThat(call(api, AssetPaymentsDomainApi.INFO, DomainHttpMethod.GET, "info", Map.of(), null, 404)
                .path("error").asText()).isEqualTo("NOT_A_PAYMENTS_CHAIN");
        // A schema-1 component that owns the ledger's intent topic submits there; one that does not, on the default.
        ComponentDescriptor owning = new ComponentDescriptor("pay-c", "1.0.0", "c".repeat(64),
                "asset-payments:1.0.0", 3, 0, List.of(AssetPaymentsContract.INTENT_TOPIC), List.of(), 0);
        assertThat(PaymentsComponent.active(CompositeProfile.of("fixed", "1.0.0", List.of(one, owning))
                .canonicalBytes(), 5)).extracting(PaymentsComponent::ingressTopic)
                .containsExactly("pay-a.command.v1", AssetPaymentsContract.INTENT_TOPIC);
        // A generation not yet active is not resolved.
        assertThat(PaymentsComponent.active(CompositeProfile.of("fixed", "1.0.0", List.of(owning))
                .canonicalBytes(), 2)).isEmpty();
    }

    @Test
    void theGovernanceStatusIsReadFromTheComponent() throws Exception {
        api(profile(INGRESS));
        PaymentsGovernanceDomainApi governance = new PaymentsGovernanceDomainApi(new DomainApiContext(Map.of(),
                new DomainQueryService() {
                    @Override public List<String> chainIds() {
                        return List.of(CHAIN);
                    }
                    @Override public AppQueryResult query(String chainId, String path, byte[] params) {
                        paths.add(path);
                        byte[] payload;
                        if (path.equals(PaymentsComponent.ACTIVE_PROFILE)) {
                            payload = profile(INGRESS);
                        } else if (path.equals("components/payments/" + PaymentsGovernanceV1.STATUS_QUERY)) {
                            payload = ledger.query(PaymentsGovernanceV1.STATUS_QUERY, params);
                        } else {
                            throw new AppQueryException(AppQueryException.Code.UNSUPPORTED, "unsupported");
                        }
                        return new AppQueryResult(chainId, "composite", ledger.height, filled(32, 0x3c), payload);
                    }
                }));
        DomainApiResponse response = governance.handle(new DomainApiRequest(PaymentsGovernanceDomainApi.STATUS,
                DomainHttpMethod.GET, "chains/" + CHAIN + "/payments-governance", Map.of("chain_id", CHAIN),
                Map.of(), new byte[0]));
        assertThat(response.status()).isEqualTo(200);
        assertThat(json.readTree(response.body()).path("sequence").asLong()).isZero();
        assertThat(paths).contains("components/payments/" + PaymentsGovernanceV1.STATUS_QUERY);
    }

    // ------------------------------------------------------------------ helpers

    PaymentsHarness.Message register() {
        return intent(owner(alice, envelope(alice.accountId(), WalletAuthorizer.REGISTER_ACCOUNT,
                new IntentEnvelopeV1.Owner(), ++nonce, EXPIRY, PaymentsBodies.REGISTER_ACCOUNT)));
    }

    JsonNode call(AssetPaymentsDomainApi api, String routeId, DomainHttpMethod method, String relative,
                  Map<String, String> path, Object body, int expectedStatus) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.putIfAbsent("chain_id", CHAIN);
        byte[] bytes = body == null ? new byte[0] : json.writeValueAsBytes(body);
        DomainApiResponse response = api.handle(new DomainApiRequest(routeId, method,
                "chains/" + CHAIN + "/payments/" + relative, parameters, Map.of(), bytes));
        JsonNode node = json.readTree(new String(response.body(), StandardCharsets.UTF_8));
        assertThat(response.status()).as(node.toString()).isEqualTo(expectedStatus);
        return node;
    }

    JsonNode get(AssetPaymentsDomainApi api, String routeId, String relative, Map<String, String> path)
            throws Exception {
        return call(api, routeId, DomainHttpMethod.GET, relative, path, null, 200);
    }
}
