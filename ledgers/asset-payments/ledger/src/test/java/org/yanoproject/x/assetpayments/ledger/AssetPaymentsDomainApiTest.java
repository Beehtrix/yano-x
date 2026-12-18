package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.OpenDepositClaimV1;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiAccess;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiException;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRouteSet;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.framework.api.plugin.domain.DomainQueryService;
import org.yanoproject.x.framework.api.plugin.domain.L1TransactionBuilderService;
import org.yanoproject.x.framework.api.plugin.domain.LocalReadModelQueryService;
import org.yanoproject.x.framework.api.plugin.domain.PrivilegedSystemMessageService;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * The payments domain API over the real ledger: every view reads the state the machine wrote, through the same
 * query hook the host calls, and the unsigned deposit builder's transaction goes through the node's block parser and
 * the real deposit observer and is credited by the ledger (#109 §7, ADR-059 D5/D6).
 */
class AssetPaymentsDomainApiTest {
    static final HexFormat HEX = HexFormat.of();
    static final String OTHER = "not-payments";
    static final long EXPIRY = T0 + 60_000;
    static final byte[] SESSION_SEED = filled(32, 0x77);

    final ObjectMapper json = new ObjectMapper();
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER, observerSettings());
    PaymentsHarness ledger;
    AssetPaymentsDomainApi api;
    int nonce;
    long slot = 9_000;
    long blockNumber = 600;
    /** The node's L1 tip; null when it does not know one. */
    Long tip = 5_000L;
    /** Which committed reads (by their running number) answer at a later height. */
    java.util.function.IntPredicate moved = read -> false;
    int reads;
    /** A test's change to a view's payload, to stand in for an inconsistent node. */
    java.util.function.BiFunction<String, byte[], byte[]> rewrite = (path, payload) -> payload;
    /** The query paths read, in order. */
    final List<String> paths = new ArrayList<>();
    L1TransactionBuilderService.PricingParameters pricing = MAINNET_PRICING;

    static final L1TransactionBuilderService.PricingParameters MAINNET_PRICING =
            new L1TransactionBuilderService.PricingParameters(44, 155_381, 4_310, 16_384);

    static Map<String, String> settings() {
        Map<String, String> settings = new LinkedHashMap<>(PaymentsHarness.settings());
        // Withdrawals reserve only when a payout observer id is configured (D10); none runs in this test.
        settings.put("machines.asset-payments.payout-observer-id", "payouts");
        return settings;
    }

    @BeforeEach
    void setUp() {
        useLedger(settings());
    }

    /** When set, the node's outcome lookup reports an integrity fault. */
    boolean integrityFault;
    /** Roots whose trie versions this node no longer holds: an outcome lookup under one answers STATE_PRUNED. */
    final java.util.Set<Long> prunedRoots = new java.util.HashSet<>();
    /** The chain's latest L1-confirmed anchor the query service reports, or null. */
    org.yanoproject.x.framework.api.appchain.AppAnchorCommitment anchor;
    /** This node's publication settings the query service reports, or null. */
    org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings publication;
    org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus publicationStatus;
    /**
     * ADR-072 D8: the manifest inputs this node's settlement executor publishes, or null for none. By default its
     * reference-script outpoints are verified, so the node offers deposits.
     */
    String manifestInputs = VERIFIED_REFS;
    /** ADR-072 D8: the settlement roles this node's executor publishes, or null for none. */
    String roles;

    /** Manifest inputs with verified reference-script outpoints and nothing else (no manifest can be built). */
    static final String VERIFIED_REFS = org.yanoproject.x.assets.contracts.ExitManifestV1.inputs(Map.of(
            "vaults.0.script-ref", "c3".repeat(32) + "#0", "vaults.0.shard-script-ref", "c3".repeat(32) + "#1"));

    /** Points the API at a fresh ledger with these settings. */
    void useLedger(Map<String, String> settings) {
        ledger = new PaymentsHarness(settings);
        DomainQueryService queries = new DomainQueryService() {
            @Override
            public List<String> chainIds() {
                return List.of(CHAIN, OTHER);
            }

            @Override
            public AppQueryResult query(String chainId, String path, byte[] params) {
                if (chainId.equals(OTHER)) {
                    throw new AppQueryException(AppQueryException.Code.UNSUPPORTED, "not this machine");
                }
                // A read the test marks as "moved" answers one height later, as if a block committed in between.
                paths.add(path);
                long height = ledger.height + (moved.test(reads++) ? 1 : 0);
                return new AppQueryResult(chainId, AssetPaymentsContract.STATE_MACHINE_ID, height,
                        filled(32, 0x3c), rewrite.apply(path, ledger.query(path, params)));
            }

            @Override
            public org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup outcomeProof(
                    String chainId, String source, byte[] lookupKey, java.util.OptionalLong recordHeight,
                    java.util.OptionalInt ordinal, java.util.OptionalLong rootHeight) {
                if (integrityFault) throw new IllegalStateException("an outcome leaf lacks its unpruned rows");
                if (rootHeight.isPresent() && prunedRoots.contains(rootHeight.getAsLong())) {
                    return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.of(
                            org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.Status.STATE_PRUNED);
                }
                return ledger.outcomeProof(source, lookupKey, recordHeight, ordinal, rootHeight);
            }

            @Override
            public Optional<org.yanoproject.x.framework.api.appchain.AppAnchorCommitment> latestAnchor(
                    String chainId) {
                return Optional.ofNullable(anchor);
            }

            @Override
            public Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings>
            anchorPublication(String chainId) {
                return Optional.ofNullable(publication);
            }

            @Override
            public Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus>
            anchorPublicationStatus(String chainId) {
                return Optional.ofNullable(publicationStatus);
            }

            @Override
            public Optional<String> effectDocument(String chainId, String name) {
                if (org.yanoproject.x.assets.contracts.ExitManifestV1.ROLES_DOCUMENT.equals(name)) {
                    return Optional.ofNullable(roles);
                }
                return org.yanoproject.x.assets.contracts.ExitManifestV1.INPUTS_DOCUMENT.equals(name)
                        ? Optional.ofNullable(manifestInputs) : Optional.empty();
            }
        };
        L1TransactionBuilderService l1 = new L1TransactionBuilderService() {
            @Override public long tipSlot() {
                if (tip == null) throw new IllegalStateException("no L1 tip");
                return tip;
            }
            @Override public PricingParameters pricingParameters() {
                if (pricing == null) throw new IllegalStateException("no protocol parameters");
                return pricing;
            }
            @Override public SpendableInput selectSpendableInput(String sourceAddress) {
                throw new AssertionError("the payments API never selects node UTxOs");
            }
            @Override public UnsignedTransaction buildPayment(PaymentPlan plan) {
                throw new AssertionError("the payments API builds its own deposit");
            }
        };
        api = new AssetPaymentsDomainApi(new DomainApiContext(Map.of(), queries,
                LocalReadModelQueryService.unavailable(), PrivilegedSystemMessageService.unavailable(), l1));
    }

    @Test
    void aHeldDepositUnderAnUnlistedLaneIsReadableByOutpoint() throws Exception {
        useLedger(OpenVaultFixture.openSettings());
        OpenVaultFixture.Chain chain = new OpenVaultFixture.Chain(ledger);
        chain.block(chain.register(alice));
        OpenVaultFixture.Observed held = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        OpenVaultFixture.Observed lovelace = chain.deposit(alice, Map.of());
        chain.block(held.message(), lovelace.message());
        for (OpenVaultFixture.Observed observed : List.of(held, lovelace)) {
            JsonNode record = get(AssetPaymentsDomainApi.DEPOSIT, "vaults/x/deposits/y/z", Map.of(
                    "vault_id", observed.claim().id().hex(), "tx_id", observed.claim().txId().hex(),
                    "output_index", "0"));
            assertThat(record.path("found").asBoolean()).isTrue();
            assertThat(record.path("depositId").asText()).isEqualTo(observed.depositId().hex());
            assertThat(record.path("deposit").path("status").asText()).isEqualTo("UNCREDITED");
            assertThat(record.path("proof").isMissingNode()).isFalse();
        }
        // A scope that is neither registered nor holds a record is still refused.
        JsonNode miss = call(AssetPaymentsDomainApi.DEPOSIT, DomainHttpMethod.GET, "vaults/x/deposits/y/z", Map.of(
                "vault_id", OpenVaultFixture.TOKE_LANE.hex(), "tx_id", held.claim().txId().hex(),
                "output_index", "0"), Map.of(), null, 404);
        // The miss names what was looked up, so a client binds it to its request.
        assertThat(miss.path("scope").path("vaultId").asText()).isEqualTo(OpenVaultFixture.TOKE_LANE.hex());
        assertThat(miss.path("depositId").asText()).isEqualTo(GatewayIds.depositId(OpenVaultFixture.TOKE_LANE,
                held.claim().txId(), 0).hex());
    }

    // ------------------------------------------------------------------ helpers

    JsonNode call(String routeId, DomainHttpMethod method, String relative, Map<String, String> path,
                  Map<String, List<String>> query, Object body, int expectedStatus) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.putIfAbsent("chain_id", CHAIN);
        byte[] bytes = body == null ? new byte[0] : json.writeValueAsBytes(body);
        DomainApiResponse response = api.handle(new DomainApiRequest(routeId, method,
                "chains/" + parameters.get("chain_id") + "/payments/" + relative, parameters, query, bytes));
        JsonNode node = json.readTree(response.body());
        assertThat(response.status()).as(node.toString()).isEqualTo(expectedStatus);
        return node;
    }

    JsonNode get(String routeId, String relative, Map<String, String> path) throws Exception {
        return call(routeId, DomainHttpMethod.GET, relative, path, Map.of(), null, 200);
    }

    IntentEnvelopeV1 env(TestWallet wallet, String action, byte[] body) {
        return envelope(wallet.accountId(), action, new IntentEnvelopeV1.Owner(), ++nonce, EXPIRY, body);
    }

    Message register(TestWallet wallet) {
        return intent(owner(wallet, env(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)));
    }

    /** A CIP-30 {@code getUtxos()} entry: {@code [[tx_id, index], [address, value]]} (legacy output form). */
    static String cip30Utxo(byte[] txId, int index, byte[] address, long lovelace, AssetId token, long quantity) {
        Array input = new Array();
        input.add(new co.nstant.in.cbor.model.ByteString(txId));
        input.add(new co.nstant.in.cbor.model.UnsignedInteger(index));
        Array output = new Array();
        output.add(new co.nstant.in.cbor.model.ByteString(address));
        if (token == null) {
            output.add(new co.nstant.in.cbor.model.UnsignedInteger(lovelace));
        } else {
            Array value = new Array();
            value.add(new co.nstant.in.cbor.model.UnsignedInteger(lovelace));
            co.nstant.in.cbor.model.Map names = new co.nstant.in.cbor.model.Map();
            names.put(new co.nstant.in.cbor.model.ByteString(token.assetName()),
                    new co.nstant.in.cbor.model.UnsignedInteger(quantity));
            co.nstant.in.cbor.model.Map policies = new co.nstant.in.cbor.model.Map();
            policies.put(new co.nstant.in.cbor.model.ByteString(token.policyId()), names);
            value.add(policies);
            output.add(value);
        }
        Array pair = new Array();
        pair.add(input);
        pair.add(output);
        try {
            return HEX.formatHex(CborSerializationUtil.serialize(pair));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Puts a built transaction into real L1 block bytes and returns the deposit observer's observations. */
    List<L1Observation> observe(byte[] transaction) throws Exception {
        Array tx = (Array) CborSerializationUtil.deserialize(transaction);
        Block block = L1BlockBytes.parse(L1BlockBytes.blockOf(++blockNumber, slot += 20,
                List.of(tx.getDataItems().get(0)), List.of(tx.getDataItems().get(1))));
        byte[] hash = HEX.parseHex(block.getHeader().getHeaderBody().getBlockHash());
        List<L1Observation> observations = new ArrayList<>(observer.observe(slot, hash, block));
        observations.sort(L1Observation.CANONICAL_ORDER);
        return observations;
    }

    JsonNode build(Map<String, Object> request, int status) throws Exception {
        return call(AssetPaymentsDomainApi.DEPOSIT_BUILD, DomainHttpMethod.POST, "deposits/build", Map.of(),
                Map.of(), request, status);
    }

    /** Builds, "submits" (observes) and credits one deposit through the API's builder. */
    JsonNode depositVia(Hash32 vault, long quantity, long lovelace, List<String> utxos) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("vaultId", vault.hex());
        request.put("quantity", Long.toString(quantity));
        request.put("lovelace", Long.toString(lovelace));
        request.put("changeAddress", HEX.formatHex(alice.address()));
        request.put("utxos", utxos);
        JsonNode built = build(request, 200);
        List<L1Observation> observations = observe(HEX.parseHex(built.path("unsignedTxCborHex").asText()));
        assertThat(observations).hasSize(1);
        ledger.block(T0 + 1_000 + ledger.height, deposit(observations.getFirst()));
        return built;
    }

    // ------------------------------------------------------------------ tests

    @Test
    void routesAreValidatedAndEveryRouteIsRead() {
        assertThat(DomainApiRouteSet.validateAndOrder(api.routes())).hasSize(29);
        assertThat(api.routes()).allSatisfy(route -> {
            assertThat(route.access()).isEqualTo(DomainApiAccess.READ);
            assertThat(route.template()).startsWith("chains/{chain_id}/payments/");
        });
        assertThat(new AssetPaymentsDomainApiProvider().id()).isEqualTo("org.yanoproject.x.asset-payments");
    }

    /** ADR-059 D8g R3: a request's record and its proof key: inclusion once recorded, absence before or after. */
    @Test
    void theForcedRouteReadsARequestsRecordWithItsProofKey() throws Exception {
        Hash32 requestId = Hash32.of(filled(32, 0x6d));
        byte[] key = AssetPaymentsContract.forcedKey(requestId);
        JsonNode absent = get(AssetPaymentsDomainApi.FORCED, "forced/x", Map.of("request_id", requestId.hex()));
        assertThat(absent.path("found").asBoolean()).isFalse();
        assertThat(absent.path("proof").path("keyHex").asText()).isEqualTo(HEX.formatHex(key));
        assertThat(absent.path("proof").path("valueHex").isNull()).isTrue();
        Hash32 claimId = Hash32.of(filled(32, 0x6e));
        byte[] record = PaymentsRecords.ForcedRecordV1.reserved(claimId, 4).encode();
        ledger.writer().put(key, record);
        JsonNode found = get(AssetPaymentsDomainApi.FORCED, "forced/x", Map.of("request_id", requestId.hex()));
        assertThat(found.path("found").asBoolean()).isTrue();
        assertThat(found.path("record").path("outcome").asText()).isEqualTo("RESERVED");
        assertThat(found.path("record").path("claimId").asText()).isEqualTo(claimId.hex());
        assertThat(found.path("record").path("depositId").isNull()).isTrue();
        assertThat(found.path("record").path("height").asLong()).isEqualTo(4);
        assertThat(found.path("proof").path("valueHex").asText()).isEqualTo(HEX.formatHex(record));
        assertThat(found.path("proof").path("proofPath").asText()).isEqualTo("app-chain/chains/" + CHAIN
                + "/state/proof/" + HEX.formatHex(key) + "?height=" + ledger.height);
        ledger.writer().put(key, PaymentsRecords.ForcedRecordV1.rejected(PaymentsRecords.ForcedReason.NOT_OWNER, 5)
                .encode());
        JsonNode rejected = get(AssetPaymentsDomainApi.FORCED, "forced/x", Map.of("request_id", requestId.hex()));
        assertThat(rejected.path("record").path("outcome").asText()).isEqualTo("REJECTED");
        assertThat(rejected.path("record").path("reason").asText()).isEqualTo("NOT_OWNER");
        assertThat(rejected.path("record").path("claimId").isNull()).isTrue();
    }

    @Test
    void anUnreadyVaultIsNotOfferedAndItsUnmetGatesAreShown() throws Exception {
        // ADR-072 D6, D8: until every readiness fact of a dedicated vault is committed, info omits its address,
        // script hash and registry proof, reports deposits off with the unmet gates, and deposits/build refuses.
        assertThat(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("gateway").path("ready").asBoolean())
                .isTrue();
        ledger.writer().delete(AssetPaymentsContract.readyShardsKey(USDM_VAULT));
        ledger.writer().delete(AssetPaymentsContract.readyThreadKey());
        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        JsonNode usdm = info.path("vaults").get(1);
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("ready").asBoolean()).isFalse();
        assertThat(texts(usdm.path("unmet"))).containsExactly("NOT_BOOTSTRAPPED", "THREAD_NOT_PLACED");
        assertThat(usdm.has("address")).isFalse();
        assertThat(usdm.has("scriptHash")).isFalse();
        assertThat(usdm.has("proof")).isFalse();
        assertThat(usdm.path("depositsEnabled").asBoolean()).isFalse();
        assertThat(info.path("gateway").path("ready").asBoolean()).isFalse();
        assertThat(texts(info.path("gateway").path("unmet").path(USDM_VAULT.hex())))
                .containsExactly("NOT_BOOTSTRAPPED", "THREAD_NOT_PLACED");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("vaultId", USDM_VAULT.hex());
        request.put("quantity", "100");
        request.put("changeAddress", HEX.formatHex(alice.address()));
        request.put("utxos", List.of());
        assertThat(build(request, 409).path("error").asText()).isEqualTo("VAULT_NOT_READY");
    }

    @Test
    void infoDescribesTheDomainAndTheRegistryAndOtherChainsAreNotFound() throws Exception {
        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("intentTopic").asText()).isEqualTo(AssetPaymentsContract.INTENT_TOPIC);
        assertThat(info.path("intentDomain").path("networkMagic").asLong()).isEqualTo(NETWORK_MAGIC);
        assertThat(info.path("intentDomain").path("chainId").asText()).isEqualTo(CHAIN);
        assertThat(info.path("intentDomain").path("genesisId").asText()).isEqualTo(GENESIS);
        assertThat(info.path("domainId").asText()).isEqualTo(DOMAIN.hex());
        assertThat(info.path("withdrawalsEnabled").asBoolean()).isTrue();
        assertThat(info.path("maxIntentTtlMs").asLong()).isEqualTo(600_000);
        assertThat(info.path("minQueuedVaultLovelace").asText()).isEqualTo("1300000");
        assertThat(info.path("vaults")).hasSize(3);
        JsonNode usdm = info.path("vaults").get(1);
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("ticker").asText()).isEqualTo("USDM");
        assertThat(usdm.path("asset").path("unit").asText()).isEqualTo(POLICY + "5553444d");
        assertThat(usdm.path("address").asText()).isEqualTo(USDM_ADDRESS);
        assertThat(usdm.path("depositsEnabled").asBoolean()).isTrue();
        assertThat(usdm.path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.registryKey(USDM_VAULT)));
        // ADR-065 D13, additive: a chain without an open vault lists dedicated vaults only, and no freeze.
        assertThat(usdm.path("kind").asText()).isEqualTo("DEDICATED");
        assertThat(usdm.path("listing").path("source").asText()).isEqualTo("GENESIS");
        assertThat(usdm.has("funded")).isFalse();
        assertThat(info.path("openVault").isNull()).isTrue();
        assertThat(info.path("exitMode").path("frozen").asBoolean()).isFalse();
        assertThat(info.path("exitMode").path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.exitModeKey()));

        JsonNode other = call(AssetPaymentsDomainApi.INFO, DomainHttpMethod.GET, "info", Map.of("chain_id", OTHER),
                Map.of(), null, 404);
        assertThat(other.path("error").asText()).isEqualTo("NOT_A_PAYMENTS_CHAIN");
        JsonNode missing = call(AssetPaymentsDomainApi.INFO, DomainHttpMethod.GET, "info",
                Map.of("chain_id", "nope"), Map.of(), null, 404);
        assertThat(missing.path("error").asText()).isEqualTo("CHAIN_NOT_FOUND");
    }

    @Test
    void unsignedDepositBuilderPaysACreditableDepositThatTheObserverAndLedgerCredit() throws Exception {
        ledger.block(T0, register(alice));
        List<String> utxos = List.of(
                cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, USDM, 1_000));

        JsonNode ada = depositVia(ADA_VAULT, 10_000_000, 0, utxos);
        Transaction tx = Transaction.deserialize(HEX.parseHex(ada.path("unsignedTxCborHex").asText()));
        assertThat(tx.getBody().getTtl()).isEqualTo(5_000 + AssetPaymentsDomainApi.TTL_SLOTS);
        assertThat(tx.getBody().getFee()).isPositive();
        assertThat(tx.getBody().getOutputs().get(ada.path("outputIndex").asInt()).getAddress()).isEqualTo(ADA_ADDRESS);
        assertThat(ada.path("datumHex").asText()).isEqualTo(HEX.formatHex(
                new DepositDatumV1(alice.accountId(), alice.address(), alice.keyHash()).encode()));
        assertThat(ledger.balance(ADA_VAULT, alice)).isEqualTo(BigInteger.valueOf(10_000_000));

        // The deposit record the API reads back for the built transaction: credited exactly once.
        JsonNode record = get(AssetPaymentsDomainApi.DEPOSIT, "vaults/x/deposits/y/z", Map.of(
                "vault_id", ADA_VAULT.hex(), "tx_id", ada.path("transactionId").asText(),
                "output_index", ada.path("outputIndex").asText()));
        assertThat(record.path("found").asBoolean()).isTrue();
        assertThat(record.path("depositId").asText()).isEqualTo(ada.path("depositId").asText());
        assertThat(record.path("deposit").path("status").asText()).isEqualTo("CREDITED");
        assertThat(record.path("deposit").path("creditedAmount").asText()).isEqualTo("10000000");

        // A token deposit: the vault's token plus lovelace that becomes the min-ADA credit (D11).
        JsonNode usdm = depositVia(USDM_VAULT, 400, 1_500_000, utxos);
        assertThat(usdm.path("quantity").asText()).isEqualTo("400");
        long credit = Long.parseLong(usdm.path("outputLovelace").asText());
        assertThat(credit).isGreaterThanOrEqualTo(1_500_000);
        assertThat(ledger.balance(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(400));
        assertThat(ledger.minAda(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(credit));
        ledger.checkInvariants();
    }

    @Test
    void theDepositOutputNeverFallsBelowItsMinUtxo() throws Exception {
        ledger.block(T0, register(alice));
        List<String> utxos = List.of(
                cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, USDM, 1_000));
        // A token deposit asking for no lovelace still carries the output's min-UTxO, which becomes the credit.
        JsonNode token = depositVia(USDM_VAULT, 10, 0, utxos);
        long lovelace = Long.parseLong(token.path("outputLovelace").asText());
        assertThat(lovelace).isGreaterThan(900_000).isLessThan(2_000_000);
        assertThat(ledger.minAda(USDM_VAULT, alice)).isEqualTo(BigInteger.valueOf(lovelace));
        // An ADA deposit below its own min-UTxO is a bad request.
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("vaultId", ADA_VAULT.hex());
        request.put("quantity", "500000");
        request.put("changeAddress", HEX.formatHex(alice.address()));
        request.put("utxos", utxos);
        assertThat(build(request, 400).path("message").asText()).contains("min-UTxO");
    }

    @Test
    void depositInstructionsAndTheBuilderRefuseAnUnregisteredBeneficiary() throws Exception {
        Map<String, List<String>> query = Map.of("address", List.of(HEX.formatHex(alice.address())));
        JsonNode refused = call(AssetPaymentsDomainApi.DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET,
                "vaults/x/deposit-instructions", Map.of("vault_id", ADA_VAULT.hex()), query, null, 409);
        assertThat(refused.path("error").asText()).isEqualTo("ACCOUNT_NOT_REGISTERED");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("vaultId", ADA_VAULT.hex());
        request.put("quantity", "5000000");
        request.put("changeAddress", new Address(alice.address()).toBech32());
        request.put("utxos", List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0)));
        assertThat(build(request, 409).path("error").asText()).isEqualTo("ACCOUNT_NOT_REGISTERED");

        ledger.block(T0, register(alice));
        JsonNode instructions = call(AssetPaymentsDomainApi.DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET,
                "vaults/x/deposit-instructions", Map.of("vault_id", ADA_VAULT.hex()), query, null, 200);
        assertThat(instructions.path("vaultAddress").asText()).isEqualTo(ADA_ADDRESS);
        assertThat(instructions.path("datumHex").asText()).isEqualTo(HEX.formatHex(
                new DepositDatumV1(alice.accountId(), alice.address(), alice.keyHash()).encode()));
        // An unaffordable deposit is a conflict, not a server error.
        request.put("quantity", "500000000");
        assertThat(build(request, 409).path("error").asText()).isEqualTo("CANNOT_BUILD");
    }

    @Test
    void accountReceiptsSessionsAndWithdrawalLifecycleCarryTheirStateKeys() throws Exception {
        ledger.block(T0, register(alice), register(bob));
        List<String> utxos = List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 80_000_000, null, 0));
        depositVia(ADA_VAULT, 30_000_000, 0, utxos);

        IntentEnvelopeV1 transfer = env(alice, AssetPaymentsContract.TRANSFER, new PaymentsBodies.Transfer(AssetId.ADA,
                bob.accountId(), BigInteger.valueOf(4_000_000)).encode());
        byte[] sessionKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(SESSION_SEED);
        IntentEnvelopeV1 authorize = env(alice, WalletAuthorizer.AUTHORIZE_SESSION, new PaymentsBodies.AuthorizeSession(
                sessionKey, List.of(AssetPaymentsContract.TRANSFER), List.of(new SessionGrantV1.Limit(ADA_VAULT,
                BigInteger.valueOf(1_000_000), BigInteger.valueOf(3_000_000))), List.of(), EXPIRY).encode());
        ledger.block(T0 + 5_000, intent(owner(alice, transfer)), intent(owner(alice, authorize)));
        Hash32 grantId = intentId(authorize);
        IntentEnvelopeV1 pay = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(grantId), ++nonce, EXPIRY,
                new PaymentsBodies.Transfer(AssetId.ADA, bob.accountId(), BigInteger.valueOf(700_000)).encode());
        IntentEnvelopeV1 withdraw = env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(ADA_VAULT, alice.address(), BigInteger.valueOf(2_500_000),
                        BigInteger.ZERO).encode());
        ledger.block(T0 + 6_000, intent(session(SESSION_SEED, pay)), intent(owner(alice, withdraw)));

        JsonNode receipt = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id",
                intentId(transfer).hex()));
        assertThat(receipt.path("found").asBoolean()).isTrue();
        assertThat(receipt.path("receipt").path("outcome").asText()).isEqualTo("ACCEPTED");
        assertThat(receipt.path("receipt").path("amount").asText()).isEqualTo("4000000");
        // ADR-059 D14 (r28): an outcome record of the ledger, with its proof, and the route that proves it under the
        // latest L1-anchored root; no ap/receipt/ key exists.
        assertThat(receipt.path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(receipt.path("source").asText()).isEqualTo(AssetPaymentsContract.STATE_MACHINE_ID);
        assertThat(receipt.path("proof").path("height").asLong()).isEqualTo(ledger.height - 1);
        assertThat(receipt.path("proof").path("blockEntryCborHex").asText()).isEqualTo(HEX.formatHex(
                ledger.entry(ledger.height - 1).canonicalBytes()));
        var record = org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1.decode(
                HEX.parseHex(receipt.path("proof").path("recordCborHex").asText()));
        assertThat(record.lookupKey()).isEqualTo(intentId(transfer).bytes());
        assertThat(PaymentsRecords.ReceiptV1.decode(record.body()).intentId()).isEqualTo(intentId(transfer));
        assertThat(receipt.path("proofPath").asText()).isEqualTo("app-chain/chains/" + CHAIN + "/outcomes/"
                + AssetPaymentsContract.STATE_MACHINE_ID + "/" + intentId(transfer).hex() + "/proof?anchored=true");
        assertThat(ledger.get(AssetPaymentsContract.receiptKey(intentId(transfer)))).isEmpty();
        JsonNode absent = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", "ab".repeat(32)));
        assertThat(absent.path("found").asBoolean()).isFalse();
        assertThat(absent.path("status").asText()).isEqualTo("NOT_INDEXED");
        assertThat(absent.path("used").asBoolean()).isFalse();
        assertThat(absent.has("proof")).isFalse();
        // A saved receipt's height and ordinal find the same record: every node keeps the rows (ADR-071 D2).
        long saved = receipt.path("proof").path("height").asLong();
        JsonNode bySaved = call(AssetPaymentsDomainApi.RECEIPT, DomainHttpMethod.GET, "receipts/x",
                Map.of("intent_id", intentId(transfer).hex()), Map.of("height", List.of(String.valueOf(saved)),
                        "ordinal", List.of(receipt.path("proof").path("ordinal").asText())), null, 200);
        assertThat(bySaved.path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(bySaved.path("proof").has("blockEntryCborHex")).isTrue();
        assertThat(bySaved.path("proof").has("stateKeyHex")).isFalse();

        JsonNode sessions = get(AssetPaymentsDomainApi.SESSIONS, "accounts/x/sessions",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(sessions.path("grants")).hasSize(1);
        JsonNode grant = sessions.path("grants").get(0);
        assertThat(grant.path("grantId").asText()).isEqualTo(grantId.hex());
        assertThat(grant.path("sessionKey").asText()).isEqualTo(HEX.formatHex(sessionKey));
        assertThat(grant.path("limits").get(0).path("used").asText()).isEqualTo("700000");
        assertThat(grant.path("limits").get(0).path("remaining").asText()).isEqualTo("2300000");

        // The withdrawal: the receipt names its claim, and the account sees it as reserved.
        JsonNode withdrawalReceipt = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x",
                Map.of("intent_id", intentId(withdraw).hex()));
        assertThat(withdrawalReceipt.path("receipt").path("outcome").asText()).isEqualTo("ACCEPTED");
        assertThat(withdrawalReceipt.path("withdrawals")).hasSize(1);
        JsonNode claim = withdrawalReceipt.path("withdrawals").get(0);
        assertThat(claim.path("lifecycle").asText()).isEqualTo("RESERVED");
        assertThat(claim.path("amount").asText()).isEqualTo("2500000");
        assertThat(claim.path("recipientHex").asText()).isEqualTo(HEX.formatHex(alice.address()));
        assertThat(claim.path("l1TxId").isNull()).isTrue();
        Hash32 claimId = Hash32.ofHex(claim.path("claimId").asText());

        JsonNode account = get(AssetPaymentsDomainApi.ACCOUNT, "accounts/x",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(account.path("registered").asBoolean()).isTrue();
        assertThat(account.path("owner").path("keyHash").asText()).isEqualTo(HEX.formatHex(alice.keyHash()));
        JsonNode adaBalance = account.path("balances").get(0);
        assertThat(adaBalance.path("available").asText()).isEqualTo(Long.toString(
                30_000_000 - 4_000_000 - 700_000 - 2_500_000));
        assertThat(adaBalance.path("reserved").asText()).isEqualTo("2500000");
        assertThat(adaBalance.path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(KEYS.exitLeafKey(ADA_VAULT, alice.accountId())));
        assertThat(adaBalance.path("proof").path("valueHex").asText()).isEqualTo(
                HEX.formatHex(ledger.get(KEYS.exitLeafKey(ADA_VAULT, alice.accountId())).orElseThrow()));
        assertThat(account.path("reservedFrom").path("complete").asBoolean()).isTrue();
        JsonNode bobAccount = get(AssetPaymentsDomainApi.ACCOUNT, "accounts/x",
                Map.of("account_id", HEX.formatHex(bob.accountId())));
        assertThat(bobAccount.path("balances").get(0).path("available").asText()).isEqualTo("4700000");
        assertThat(get(AssetPaymentsDomainApi.WITHDRAWALS, "accounts/x/withdrawals",
                Map.of("account_id", HEX.formatHex(bob.accountId()))).path("withdrawals")).isEmpty();

        // PAID with the payout transaction, as the payout observer would record it (D10).
        PayoutConfirmation layout = new PayoutConfirmation(AssetPaymentsContract.PREFIX, "payouts", DOMAIN, 0,
                ignored -> Optional.empty());
        Hash32 payoutTx = Hash32.ofHex("5e".repeat(32));
        SettlementRecords.ClaimStatusV1 reserved = SettlementRecords.ClaimStatusV1.decode(
                ledger.get(layout.claimStatusKey(claimId)).orElseThrow());
        ledger.writer().put(layout.claimStatusKey(claimId), reserved.resolve(SettlementRecords.ClaimStatus.PAID,
                payoutTx, ledger.height).encode());
        JsonNode paid = get(AssetPaymentsDomainApi.WITHDRAWAL, "withdrawals/x", Map.of("claim_id", claimId.hex()));
        assertThat(paid.path("withdrawal").path("lifecycle").asText()).isEqualTo("PAID");
        assertThat(paid.path("withdrawal").path("l1TxId").asText()).isEqualTo(payoutTx.hex());
        JsonNode list = get(AssetPaymentsDomainApi.WITHDRAWALS, "accounts/x/withdrawals",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(list.path("withdrawals")).hasSize(1);
        assertThat(list.path("withdrawals").get(0).path("status").asText()).isEqualTo("PAID");
        assertThat(list.path("withdrawals").get(0).path("sequence").asLong()).isZero();
        assertThat(list.path("nextBefore").isNull()).isTrue();
        assertThat(get(AssetPaymentsDomainApi.ACCOUNT, "accounts/x",
                Map.of("account_id", HEX.formatHex(alice.accountId()))).path("balances").get(0)
                .path("reserved").asText()).isEqualTo("0");
    }

    /**
     * ADR-071 D6: the committed tip ahead of this node's clock. An intent the clock calls live but the tip has passed is
     * refused (admission refuses it as EXPIRED, and its window marker may be swept already), and the TTL cap counts
     * from the tip too.
     */
    @Test
    void intentsMessageJudgesExpiryAtTheLaterOfTheClockAndTheCommittedBlockTime() throws Exception {
        long tip = System.currentTimeMillis() + 3_600_000;
        ledger.block(tip);
        for (long notAfter : new long[] {tip - 1, tip + 60_000}) {
            IntentEnvelopeV1 envelope = new IntentEnvelopeV1(INTENT_DOMAIN, WalletAuthorizer.REGISTER_ACCOUNT,
                    alice.accountId(), new IntentEnvelopeV1.Owner(), filled(16, notAfter < tip ? 0xb1 : 0xb2),
                    notAfter, PaymentsBodies.REGISTER_ACCOUNT);
            byte[][] cose = alice.signData(envelope.encode());
            Map<String, Object> owner = Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(cose[0]),
                    "coseKeyHex", HEX.formatHex(cose[1]));
            if (notAfter < tip) {
                assertThat(call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message",
                        Map.of(), Map.of(), owner, 422).path("error").asText()).isEqualTo("NOT_AUTHORIZED");
            } else {
                call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(),
                        Map.of(), owner, 200);
            }
        }
    }

    @Test
    void intentsEncodeExactBytesAndMessagesArePreparedOnlyWhenTheLedgerWouldAuthorizeThem() throws Exception {
        long notAfter = System.currentTimeMillis() + 120_000;
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("action", WalletAuthorizer.REGISTER_ACCOUNT);
        request.put("accountId", HEX.formatHex(alice.accountId()));
        request.put("authorizer", Map.of("kind", "OWNER"));
        request.put("nonce", "a0".repeat(16));
        request.put("notAfterMs", notAfter);
        request.put("body", Map.of());
        JsonNode encoded = call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode",
                Map.of(), Map.of(), request, 200);
        IntentEnvelopeV1 expected = new IntentEnvelopeV1(INTENT_DOMAIN, WalletAuthorizer.REGISTER_ACCOUNT,
                alice.accountId(), new IntentEnvelopeV1.Owner(), filled(16, 0xa0), notAfter,
                PaymentsBodies.REGISTER_ACCOUNT);
        assertThat(encoded.path("envelopeHex").asText()).isEqualTo(HEX.formatHex(expected.encode()));
        assertThat(encoded.path("intentId").asText()).isEqualTo(intentId(expected).hex());

        byte[][] cose = alice.signData(expected.encode());
        Map<String, Object> owner = Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(cose[0]),
                "coseKeyHex", HEX.formatHex(cose[1]));
        JsonNode prepared = call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message",
                Map.of(), Map.of(), owner, 200);
        assertThat(prepared.path("topic").asText()).isEqualTo(AssetPaymentsContract.INTENT_TOPIC);
        assertThat(prepared.path("bodyHex").asText())
                .isEqualTo(HEX.formatHex(new PaymentsMessageV1.Owner(cose[0], cose[1]).encode()));
        assertThat(prepared.path("submitBody").path("bodyHex").asText()).isEqualTo(prepared.path("bodyHex").asText());
        assertThat(prepared.path("submitPath").asText()).isEqualTo("app-chain/chains/" + CHAIN + "/messages");

        // Bob signing Alice's registration: the ledger would never authorize it.
        byte[][] wrong = bob.signData(expected.encode());
        assertThat(call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(),
                Map.of(), Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(wrong[0]),
                        "coseKeyHex", HEX.formatHex(wrong[1])), 422).path("error").asText())
                .isEqualTo("NOT_AUTHORIZED");
        // Another chain's domain.
        IntentEnvelopeV1 foreign = new IntentEnvelopeV1(new IntentEnvelopeV1.Domain(NETWORK_MAGIC, 0, "elsewhere",
                Hash32.ofHex(GENESIS), "asset-payments"), WalletAuthorizer.REGISTER_ACCOUNT, alice.accountId(),
                new IntentEnvelopeV1.Owner(), filled(16, 0xa1), notAfter, PaymentsBodies.REGISTER_ACCOUNT);
        byte[][] foreignCose = alice.signData(foreign.encode());
        call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(), Map.of(),
                Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(foreignCose[0]),
                        "coseKeyHex", HEX.formatHex(foreignCose[1])), 422);

        // Once executed, the same intent is refused as used.
        ledger.block(System.currentTimeMillis(), intent(new PaymentsMessageV1.Owner(cose[0], cose[1])));
        assertThat(call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(),
                Map.of(), owner, 409).path("error").asText()).isEqualTo("ALREADY_USED");

        // A session payment under a registered grant is prepared; a signature by another key is not.
        byte[] sessionKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(SESSION_SEED);
        IntentEnvelopeV1 authorize = new IntentEnvelopeV1(INTENT_DOMAIN, WalletAuthorizer.AUTHORIZE_SESSION,
                alice.accountId(), new IntentEnvelopeV1.Owner(), filled(16, 0xa2), notAfter,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(ADA_VAULT, BigInteger.ONE, BigInteger.TEN)), List.of(),
                        notAfter).encode());
        ledger.block(System.currentTimeMillis(), intent(owner(alice, authorize)));
        IntentEnvelopeV1 pay = new IntentEnvelopeV1(INTENT_DOMAIN, AssetPaymentsContract.TRANSFER, alice.accountId(),
                new IntentEnvelopeV1.Session(intentId(authorize)), filled(16, 0xa3), notAfter,
                new PaymentsBodies.Transfer(AssetId.ADA, bob.accountId(), BigInteger.ONE).encode());
        JsonNode session = call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message",
                Map.of(), Map.of(), Map.of("kind", "SESSION", "envelopeHex", HEX.formatHex(pay.encode()),
                        "signatureHex", HEX.formatHex(WalletEd25519.sign(pay.encode(), SESSION_SEED))), 200);
        assertThat(session.path("authorizer").path("grantId").asText()).isEqualTo(intentId(authorize).hex());
        call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(), Map.of(),
                Map.of("kind", "SESSION", "envelopeHex", HEX.formatHex(pay.encode()),
                        "signatureHex", HEX.formatHex(WalletEd25519.sign(pay.encode(), filled(32, 0x78)))), 422);
    }

    @Test
    void addressesDeriveTheAccountTheWalletWillOwnAndBadInputIsA400() throws Exception {
        JsonNode derived = get(AssetPaymentsDomainApi.ADDRESS, "addresses/x",
                Map.of("address", HEX.formatHex(alice.address())));
        assertThat(derived.path("accountId").asText()).isEqualTo(HEX.formatHex(alice.accountId()));
        assertThat(derived.path("credentialKind").asText()).isEqualTo("PAYMENT_KEY");
        assertThat(derived.path("networkMatches").asBoolean()).isTrue();
        byte[] script = alice.address().clone();
        script[0] = 0x70;
        assertThat(call(AssetPaymentsDomainApi.ADDRESS, DomainHttpMethod.GET, "addresses/x",
                Map.of("address", HEX.formatHex(script)), Map.of(), null, 422).path("error").asText())
                .isEqualTo("UNSUPPORTED_ADDRESS");
        assertThat(call(AssetPaymentsDomainApi.ACCOUNT, DomainHttpMethod.GET, "accounts/x",
                Map.of("account_id", "abc"), Map.of(), null, 400).path("error").asText())
                .isEqualTo("INVALID_ACCOUNT_ID");
        assertThat(call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode", Map.of(),
                Map.of(), Map.of("action", "MINT"), 400).path("error").asText()).isEqualTo("INVALID_REQUEST");
    }

    // ------------------------------------------------------------------ review fixes

    Map<String, Object> adaDeposit(byte[] changeAddress, List<String> utxos) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("vaultId", ADA_VAULT.hex());
        request.put("quantity", "10000000");
        request.put("changeAddress", HEX.formatHex(changeAddress));
        request.put("utxos", utxos);
        return request;
    }

    JsonNode instructions(byte[] address, int status) throws Exception {
        return call(AssetPaymentsDomainApi.DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET, "vaults/x/deposit-instructions",
                Map.of("vault_id", ADA_VAULT.hex()), Map.of("address", List.of(HEX.formatHex(address))), null, status);
    }

    @Test
    void aCip113VaultRefusesTheNativeDepositInstructionsAndBuilder() throws Exception {
        Map<String, String> settings = AssetPaymentsCip113Test.settings();
        settings.put("machines.asset-payments.payout-observer-id", "payouts");
        useLedger(settings);
        ledger.block(T0, register(alice));
        String programmable = AssetPaymentsSettings.parse(CHAIN, settings).vaults().get(1).vaultId().hex();

        // A deposit following native instructions would carry the three-field datum that CIP-113 admission rejects.
        JsonNode refused = call(AssetPaymentsDomainApi.DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET,
                "vaults/x/deposit-instructions", Map.of("vault_id", programmable),
                Map.of("address", List.of(HEX.formatHex(alice.address()))), null, 409);
        assertThat(refused.path("error").asText()).isEqualTo("PROGRAMMABLE_VAULT");
        Map<String, Object> request = adaDeposit(alice.address(),
                List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0)));
        request.put("vaultId", programmable);
        assertThat(build(request, 409).path("error").asText()).isEqualTo("PROGRAMMABLE_VAULT");
        // The native vault in the same domain still serves both.
        instructions(alice.address(), 200);
    }

    @Test
    void depositsWaitForTheVaultsActivationSlotAndABuildNeedsAKnownTip() throws Exception {
        Map<String, String> settings = settings();
        settings.put("machines.asset-payments.vaults.0.active-from-slot", "6000");
        useLedger(settings);
        ledger.block(T0, register(alice));
        List<String> utxos = List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0));

        // The tip is before the vault's activation: the observer would not credit the deposit yet.
        assertThat(instructions(alice.address(), 409).path("error").asText()).isEqualTo("VAULT_NOT_ACTIVE");
        JsonNode early = build(adaDeposit(alice.address(), utxos), 409);
        assertThat(early.path("error").asText()).isEqualTo("VAULT_NOT_ACTIVE");
        assertThat(early.path("activeFromSlot").asLong()).isEqualTo(6_000);
        tip = 6_000L;
        instructions(alice.address(), 200);
        JsonNode built = build(adaDeposit(alice.address(), utxos), 200);
        assertThat(built.path("validToSlot").asLong()).isEqualTo(6_000 + AssetPaymentsDomainApi.TTL_SLOTS);
        // Without a tip, nothing is built (there would be no TTL), and a later activation cannot be judged.
        tip = null;
        assertThat(build(adaDeposit(alice.address(), utxos), 409).path("error").asText()).isEqualTo("L1_TIP_UNKNOWN");
        assertThat(instructions(alice.address(), 409).path("error").asText()).isEqualTo("VAULT_NOT_ACTIVE");

        // A vault active from slot 0 gives instructions without a tip, but its deposit still needs one to be built.
        useLedger(settings());
        ledger.block(T0, register(alice));
        instructions(alice.address(), 200);
        assertThat(build(adaDeposit(alice.address(), utxos), 409).path("error").asText()).isEqualTo("L1_TIP_UNKNOWN");
    }

    /**
     * ADR-072 D8, I73: a node offers deposits into a ready gateway vault only once its own reference-script outpoints
     * are verified; until then info says why, the vault shows no deposits, the builder refuses, and there is no
     * deployment manifest.
     */
    @Test
    void aNodeWithoutVerifiedReferenceOutpointsOffersNoDepositsAndHasNoManifest() throws Exception {
        ledger.block(T0, register(alice));
        tip = 1_000L;
        List<String> utxos = List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0));
        for (String inputs : new String[] {null, org.yanoproject.x.assets.contracts.ExitManifestV1.inputs(Map.of(
                "vaults.0.script-ref", "c3".repeat(32) + "#0", "vaults.1.script-ref", "c4".repeat(32) + "#0",
                "vaults.1.shard-script-ref", "c4".repeat(32) + "#1"))}) {
            manifestInputs = inputs;
            JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
            assertThat(info.path("gateway").path("ready").asBoolean()).isTrue();
            assertThat(info.path("gateway").path("depositsOffered").asBoolean()).isFalse();
            assertThat(info.path("gateway").path("depositsNotOffered").asText())
                    .contains(inputs == null ? "publishes no gateway settings" : "vaults.0.shard-script-ref");
            assertThat(info.path("gateway").path("manifest").isNull()).isTrue();
            assertThat(info.path("gateway").path("roles").isNull()).isTrue();
            assertThat(info.path("vaults")).allSatisfy(vault ->
                    assertThat(vault.path("depositsEnabled").asBoolean()).isFalse());
            assertThat(build(adaDeposit(alice.address(), utxos), 409).path("error").asText())
                    .isEqualTo("REFERENCE_SCRIPTS_NOT_VERIFIED");
            JsonNode none = call(AssetPaymentsDomainApi.DEPLOYMENT, DomainHttpMethod.GET, "deployment", Map.of(),
                    Map.of(), null, 404);
            assertThat(none.path("error").asText()).isEqualTo("NO_DEPLOYMENT_MANIFEST");
        }
        manifestInputs = VERIFIED_REFS;
        assertThat(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("gateway").path("depositsOffered")
                .asBoolean()).isTrue();
        build(adaDeposit(alice.address(), utxos), 200);
    }

    /**
     * ADR-072 D8: with its executor's full settings a node serves its deployment manifest at payments/deployment,
     * and info's gateway section names its digest and path; the digest is the manifest's own canonical digest.
     */
    @Test
    void theDeploymentRouteServesTheManifestWhoseDigestInfoNames() throws Exception {
        Map<String, String> inputs = new java.util.TreeMap<>();
        var d = org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation.derive(
                new org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation.Chain("pay", 42,
                        HEX.parseHex("0c".repeat(32)), "asset-payments", "mpf-blake2b256-v1",
                        HEX.parseHex("0b".repeat(32)), 600_000,
                        org.yanoproject.x.assets.contracts.ProofKeyLayout.standalone()),
                org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation.Plan.parse(Map.of(
                        "seed-tx", "a1".repeat(32), "vaults.0.asset", "lovelace", "vaults.0.ticker", "ADA",
                        "vaults.0.decimals", "6")));
        org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation.executorPins(d).forEach((key, value) ->
                inputs.put(key.substring("effects.executors.asset-settlement.".length()), value));
        inputs.put("slot.zero-time-ms", "1700000000000");
        inputs.put("slot.zero-slot", "0");
        inputs.put("slot.length-ms", "1000");
        inputs.put("vaults.0.script-ref", "c3".repeat(32) + "#0");
        inputs.put("vaults.0.shard-script-ref", "c3".repeat(32) + "#1");
        inputs.put("owner", "true");
        inputs.put("fee-wallet.key-file", "secrets/fee.key");
        manifestInputs = org.yanoproject.x.assets.contracts.ExitManifestV1.inputs(inputs);
        assertThat(manifestInputs).doesNotContain("owner", "key-file");

        JsonNode served = get(AssetPaymentsDomainApi.DEPLOYMENT, "deployment", Map.of());
        JsonNode da = served.path("dataAvailability");
        String expected = org.yanoproject.x.assets.contracts.ExitManifestV1.json(inputs,
                new org.yanoproject.x.assets.contracts.ExitManifestV1.DataAvailability(da.path("mode").asText(),
                        da.path("checkpointIntervalBlocks").asLong()));
        assertThat(served).isEqualTo(json.readTree(expected));
        assertThat(served.path("format").asText()).isEqualTo("yano-x-exit-manifest/v1");
        JsonNode manifest = get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("gateway").path("manifest");
        assertThat(manifest.path("digest").asText())
                .isEqualTo(org.yanoproject.x.assets.contracts.ExitManifestV1.digest(expected));
        assertThat(manifest.path("path").asText()).isEqualTo("payments/deployment");
        roles = org.yanoproject.x.assets.contracts.ExitManifestV1.roles(inputs);
        JsonNode gateway = get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("gateway");
        assertThat(gateway.path("roles").path("owner").asBoolean()).isTrue();
        assertThat(gateway.path("roles").path("exitRelayer").asBoolean()).isFalse();
    }

    @Test
    void theDepositIsPricedWithTheHostsCurrentProtocolParameters() throws Exception {
        ledger.block(T0, register(alice));
        List<String> utxos = List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0));
        long mainnet = build(adaDeposit(alice.address(), utxos), 200).path("fee").asLong();
        pricing = new L1TransactionBuilderService.PricingParameters(44, 200_000, 4_310, 16_384);
        long raised = build(adaDeposit(alice.address(), utxos), 200).path("fee").asLong();
        assertThat(raised - mainnet).isEqualTo(200_000 - 155_381);
        pricing = null;
        assertThat(build(adaDeposit(alice.address(), utxos), 409).path("error").asText())
                .isEqualTo("L1_PARAMETERS_UNAVAILABLE");
    }

    @Test
    void theHostsMaxValueSizeIsPassedThroughAndDefaultsWhenAbsent() {
        var reported = new L1TransactionBuilderService.PricingParameters(44, 155_381, 4_310, 16_384,
                OptionalLong.of(6_000));
        assertThat(DepositTransactionBuilder.FeeParameters.from(reported).protocolParams().getMaxValSize())
                .isEqualTo("6000");
        assertThat(DepositTransactionBuilder.FeeParameters.from(MAINNET_PRICING).protocolParams().getMaxValSize())
                .isEqualTo("5000");
    }

    @Test
    void theFeeCountsOnlyTheKeysOfTheSelectedInputs() throws Exception {
        ledger.block(T0, register(alice));
        String big = cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0);
        List<String> offered = new ArrayList<>(List.of(big));
        // Nineteen more UTxOs, each under another payment key: twenty keys offered, one input needed.
        for (int i = 0; i < 19; i++) {
            offered.add(cip30Utxo(filled(32, 0x20 + i), 0, TestWallet.of(40 + i).address(), 2_000_000, null, 0));
        }
        JsonNode many = build(adaDeposit(alice.address(), offered), 200);
        JsonNode one = build(adaDeposit(alice.address(), List.of(big)), 200);
        assertThat(many.path("inputs")).hasSize(1);
        assertThat(many.path("fee").asLong()).isEqualTo(one.path("fee").asLong());
        // One vkey witness is 1 + 34 + 66 bytes of CBOR at most: the fee is what one signer costs, not twenty.
        Transaction tx = Transaction.deserialize(HEX.parseHex(one.path("unsignedTxCborHex").asText()));
        long size = HEX.parseHex(one.path("unsignedTxCborHex").asText()).length;
        assertThat(tx.getBody().getFee().longValueExact()).isBetween(44 * size + 155_381, 44 * (size + 110) + 155_381);
    }

    @Test
    void theDepositDatumMustFitTheObserversDatumBounds() throws Exception {
        Map<String, String> settings = settings();
        settings.put("observers." + OBSERVER + ".datum.max-bytes", "100");
        useLedger(settings);
        ledger.block(T0, register(alice));
        assertThat(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("depositDatumBounds").path("maxBytes")
                .asInt()).isEqualTo(100);
        // Alice's enterprise address: a 94-byte datum, inside the bound.
        instructions(alice.address(), 200);
        // A base address of the same payment key (the same account) is 28 bytes longer: a 122-byte datum.
        byte[] base = new byte[57];
        base[0] = 0x00;
        System.arraycopy(alice.keyHash(), 0, base, 1, 28);
        System.arraycopy(filled(28, 0x5a), 0, base, 29, 28);
        assertThat(instructions(base, 422).path("error").asText()).isEqualTo("DATUM_TOO_LARGE");
        List<String> utxos = List.of(cip30Utxo(filled(32, 0x11), 0, base, 50_000_000, null, 0));
        assertThat(build(adaDeposit(base, utxos), 422).path("error").asText()).isEqualTo("DATUM_TOO_LARGE");
    }

    @Test
    void sessionRecipientsMustBeAnExplicitArray() throws Exception {
        long notAfter = System.currentTimeMillis() + 120_000;
        java.util.function.Function<Object, Map<String, Object>> authorize = recipients -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sessionKey", "ab".repeat(32));
            body.put("actions", List.of(AssetPaymentsContract.TRANSFER));
            body.put("limits", List.of(Map.of("vaultId", ADA_VAULT.hex(), "perPayment", "1", "cumulative", "5")));
            if (recipients != NONE) body.put("recipients", recipients);
            body.put("notAfterMs", notAfter);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("action", WalletAuthorizer.AUTHORIZE_SESSION);
            request.put("accountId", HEX.formatHex(alice.accountId()));
            request.put("authorizer", Map.of("kind", "OWNER"));
            request.put("nonce", "a0".repeat(16));
            request.put("notAfterMs", notAfter);
            request.put("body", body);
            return request;
        };
        String bob28 = HEX.formatHex(bob.accountId());
        for (Object scalar : java.util.Arrays.asList(bob28, null, NONE, 7, Map.of("0", bob28))) {
            JsonNode refused = call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode",
                    Map.of(), Map.of(), authorize.apply(scalar), 400);
            assertThat(refused.path("message").asText()).as(String.valueOf(scalar)).contains("recipients");
        }
        call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode", Map.of(), Map.of(),
                authorize.apply(List.of()), 200);
        call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode", Map.of(), Map.of(),
                authorize.apply(List.of(bob28)), 200);
    }

    static final Object NONE = new Object();

    @Test
    void aTokenClaimBelowTheQueueThresholdIsExitOnly() throws Exception {
        ledger.block(T0, register(alice));
        depositVia(USDM_VAULT, 400, 3_000_000, List.of(
                cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, USDM, 1_000)));
        // D11: without enough min-ADA the claim never joins a settlement queue; only Exit pays it.
        IntentEnvelopeV1 bare = env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(
                USDM_VAULT, alice.address(), BigInteger.valueOf(100), BigInteger.valueOf(1_299_999)).encode());
        IntentEnvelopeV1 funded = env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies
                .RequestWithdrawal(USDM_VAULT, alice.address(), BigInteger.valueOf(100), BigInteger.valueOf(1_300_000))
                .encode());
        ledger.block(T0 + 5_000, intent(owner(alice, bare)), intent(owner(alice, funded)));

        Map<String, String> lifecycles = new LinkedHashMap<>();
        for (IntentEnvelopeV1 withdrawal : List.of(bare, funded)) {
            JsonNode receipt = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x",
                    Map.of("intent_id", intentId(withdrawal).hex()));
            JsonNode claim = receipt.path("withdrawals").get(0);
            lifecycles.put(claim.path("vaultLovelace").asText(), claim.path("lifecycle").asText());
        }
        assertThat(lifecycles).containsExactly(Map.entry("1299999", "EXIT_ONLY"), Map.entry("1300000", "RESERVED"));
    }

    @Test
    void eachWithdrawalReceiptLinksToItsOwnClaimWithinOneBlock() throws Exception {
        ledger.block(T0, register(alice));
        depositVia(ADA_VAULT, 30_000_000, 0, List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 80_000_000,
                null, 0)));
        // Two withdrawals of the same amount to the same address in one block: only their sequences differ.
        byte[] body = new PaymentsBodies.RequestWithdrawal(ADA_VAULT, alice.address(), BigInteger.valueOf(2_000_000),
                BigInteger.ZERO).encode();
        IntentEnvelopeV1 first = env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL, body);
        IntentEnvelopeV1 second = env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL, body);
        ledger.block(T0 + 5_000, intent(owner(alice, first)), intent(owner(alice, second)));

        List<String> claims = new ArrayList<>();
        for (IntentEnvelopeV1 withdrawal : List.of(first, second)) {
            JsonNode receipt = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x",
                    Map.of("intent_id", intentId(withdrawal).hex()));
            assertThat(receipt.path("withdrawals")).hasSize(1);
            JsonNode claim = receipt.path("withdrawals").get(0);
            Hash32 claimId = Hash32.ofHex(claim.path("claimId").asText());
            assertThat(claim.path("intentLinkProof").path("keyHex").asText()).isEqualTo(
                    HEX.formatHex(AssetPaymentsContract.intentClaimKey(intentId(withdrawal))));
            assertThat(claim.path("intentLinkProof").path("valueHex").asText()).isEqualTo(claimId.hex());
            assertThat(ledger.get(AssetPaymentsContract.intentClaimKey(intentId(withdrawal))).orElseThrow())
                    .isEqualTo(claimId.bytes());
            claims.add(claimId.hex());
        }
        assertThat(claims).doesNotHaveDuplicates();
        // Claim sequences follow block order, so the first intent holds the older claim.
        JsonNode list = get(AssetPaymentsDomainApi.WITHDRAWALS, "accounts/x/withdrawals",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(list.path("withdrawals").get(1).path("claimId").asText()).isEqualTo(claims.get(0));
        assertThat(list.path("withdrawals").get(0).path("claimId").asText()).isEqualTo(claims.get(1));
    }

    // ------------------------------------------------------------------ ADR-065 D13: the open vault

    /** The open-vault chain with a genesis lane (TOKE) and Alice and Bob registered. */
    OpenVaultFixture.Chain openChain() {
        Map<String, String> settings = OpenVaultFixture.openSettings();
        String l = "machines.asset-payments.open-vault.lanes.0.";
        settings.put(l + "asset", OpenVaultFixture.TOKE.toString());
        settings.put(l + "ticker", "TOKE");
        settings.put(l + "decimals", "2");
        useLedger(settings);
        OpenVaultFixture.Chain chain = new OpenVaultFixture.Chain(ledger);
        chain.block(chain.register(alice), chain.register(bob));
        return chain;
    }

    JsonNode vault(JsonNode info, Hash32 vaultId) {
        for (JsonNode vault : info.path("vaults")) {
            if (vault.path("vaultId").asText().equals(vaultId.hex())) return vault;
        }
        throw new AssertionError("no vault " + vaultId.hex() + " in " + info);
    }

    JsonNode account(TestWallet wallet) throws Exception {
        return get(AssetPaymentsDomainApi.ACCOUNT, "accounts/x", Map.of("account_id",
                HEX.formatHex(wallet.accountId())));
    }

    JsonNode depositAt(Hash32 scope, OpenVaultFixture.Observed observed) throws Exception {
        return get(AssetPaymentsDomainApi.DEPOSIT, "vaults/x/deposits/y/z", Map.of("vault_id", scope.hex(),
                "tx_id", observed.claim().txId().hex(), "output_index", "0"));
    }

    JsonNode assetInstructions(String unit, int status) throws Exception {
        return call(AssetPaymentsDomainApi.ASSET_DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET,
                "assets/x/deposit-instructions", Map.of("unit", unit),
                Map.of("address", List.of(HEX.formatHex(alice.address()))), null, status);
    }

    static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(node -> out.add(node.asText()));
        return out;
    }

    /** An owner envelope that the API's own clock accepts (the chain's block clock is in the past). */
    IntentEnvelopeV1 nowEnvelope(TestWallet wallet, String action, Hash32 depositId, int nonceByte) {
        return new IntentEnvelopeV1(INTENT_DOMAIN, action, wallet.accountId(), new IntentEnvelopeV1.Owner(),
                filled(16, nonceByte), System.currentTimeMillis() + 120_000,
                new PaymentsBodies.DepositRef(depositId).encode());
    }

    JsonNode prepare(TestWallet signer, IntentEnvelopeV1 envelope, int status) throws Exception {
        byte[][] cose = signer.signData(envelope.encode());
        return call(AssetPaymentsDomainApi.INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message", Map.of(),
                Map.of(), Map.of("kind", "OWNER", "coseSign1Hex", HEX.formatHex(cose[0]),
                        "coseKeyHex", HEX.formatHex(cose[1])), status);
    }

    @Test
    void infoListsLanesNextToDedicatedVaultsWithListingFundingAndTheOpenVaultGate() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.list(OpenVaultFixture.NEWT, "NEWT");
        long listedAt = ledger.height;

        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("vaults")).hasSize(5);
        assertThat(vault(info, USDM_VAULT).path("kind").asText()).isEqualTo("DEDICATED");
        assertThat(vault(info, USDM_VAULT).has("funded")).isFalse();
        JsonNode toke = vault(info, OpenVaultFixture.TOKE_LANE);
        assertThat(toke.path("kind").asText()).isEqualTo("LANE");
        assertThat(toke.path("listing").path("source").asText()).isEqualTo("GENESIS");
        assertThat(toke.path("address").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(toke.path("asset").path("policyId").asText()).isEqualTo("e2".repeat(28));
        JsonNode newt = vault(info, OpenVaultFixture.NEWT_LANE);
        assertThat(newt.path("kind").asText()).isEqualTo("LANE");
        assertThat(newt.path("listing").path("source").asText()).isEqualTo("GOVERNED");
        assertThat(newt.path("listing").path("height").asLong()).isEqualTo(listedAt).isPositive();
        assertThat(newt.path("ticker").asText()).isEqualTo("NEWT");
        // D6: nothing recorded yet, and the gate is not open.
        assertThat(newt.path("funded").asBoolean(true)).isFalse();
        assertThat(newt.path("floor").path("recordedLovelace").asText()).isEqualTo("0");
        assertThat(newt.path("floor").path("requiredLovelace").asText())
                .isEqualTo(Long.toString(OpenVaultFixture.FLOOR));
        assertThat(newt.path("floor").path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.laneFloorKey(OpenVaultFixture.NEWT_LANE)));
        assertThat(newt.path("creditable").asBoolean(true)).isFalse();
        assertThat(texts(newt.path("creditBlockedBy")))
                .containsExactly("LANE_NOT_FUNDED", "NOT_BOOTSTRAPPED", "NOT_ANCHORED");

        JsonNode open = info.path("openVault");
        assertThat(open.path("openVaultId").asText()).isEqualTo(OpenVaultFixture.OPEN.hex());
        assertThat(open.path("address").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(open.path("scriptHash").asText()).isEqualTo(HEX.formatHex(OpenVaultFixture.OPEN_HASH));
        assertThat(open.path("laneCount").asInt()).isEqualTo(2);
        assertThat(open.path("lanesProof").path("valueHex").asText()).isEqualTo(HEX.formatHex(
                ledger.get(AssetPaymentsContract.lanesKey()).orElseThrow()));
        // The genesis settings, from the INFO view.
        assertThat(open.path("maxLanes").asInt()).isEqualTo(AssetPaymentsContract.DEFAULT_MAX_LANES);
        assertThat(open.path("continuationFloor").asText()).isEqualTo(Long.toString(OpenVaultFixture.FLOOR));
        assertThat(open.path("backend").asText()).isEqualTo("aiken");
        assertThat(texts(open.path("genesisLanes"))).containsExactly(OpenVaultFixture.TOKE_LANE.hex());
        assertThat(open.path("gate").path("bootstrapped").asBoolean()).isFalse();
        assertThat(open.path("gate").path("anchored").asBoolean()).isFalse();
        assertThat(open.path("gate").path("proof").path("valueHex").isNull()).isTrue();

        // A top-up one lovelace short of the floor is not funded; the last lovelace funds it (D6 gate 1, exactly).
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, OpenVaultFixture.FLOOR - 1).message());
        chain.openGate();
        newt = vault(get(AssetPaymentsDomainApi.INFO, "info", Map.of()), OpenVaultFixture.NEWT_LANE);
        assertThat(newt.path("funded").asBoolean(true)).isFalse();
        assertThat(texts(newt.path("creditBlockedBy"))).containsExactly("LANE_NOT_FUNDED");
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, 1).message());
        info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        newt = vault(info, OpenVaultFixture.NEWT_LANE);
        assertThat(newt.path("floor").path("recordedLovelace").asText())
                .isEqualTo(Long.toString(OpenVaultFixture.FLOOR));
        assertThat(newt.path("funded").asBoolean()).isTrue();
        assertThat(newt.path("creditable").asBoolean()).isTrue();
        assertThat(newt.path("creditBlockedBy")).isEmpty();
        assertThat(info.path("openVault").path("gate").path("bootstrapped").asBoolean()).isTrue();
        assertThat(info.path("openVault").path("gate").path("anchored").asBoolean()).isTrue();
        assertThat(info.path("openVault").path("gate").path("anchorBootstrapHeight").asLong()).isEqualTo(1);

        // A paused lane, then the exit-mode freeze.
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(OpenVaultFixture.NEWT_LANE,
                PaymentsRecords.AssetStatus.DEPOSITS_PAUSED));
        newt = vault(get(AssetPaymentsDomainApi.INFO, "info", Map.of()), OpenVaultFixture.NEWT_LANE);
        assertThat(texts(newt.path("creditBlockedBy"))).containsExactly("DEPOSITS_PAUSED");
        chain.block(chain.exitMode());
        info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("exitMode").path("frozen").asBoolean()).isTrue();
        assertThat(info.path("exitMode").path("height").asLong()).isEqualTo(ledger.height);
        assertThat(texts(vault(info, OpenVaultFixture.TOKE_LANE).path("creditBlockedBy"))).contains("EXIT_MODE");
    }

    @Test
    void theAccountListsHeldDepositsWithClaimAndReleaseByTheLedgersCodes() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        OpenVaultFixture.Observed held = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.valueOf(700)));
        chain.block(held.message());

        JsonNode view = account(alice);
        JsonNode index = view.path("held");
        assertThat(index.path("count").asInt()).isEqualTo(1);
        assertThat(index.path("max").asInt()).isEqualTo(AssetPaymentsContract.MAX_HELD);
        assertThat(index.path("full").asBoolean()).isFalse();
        assertThat(index.path("proof").path("keyHex").asText())
                .isEqualTo(HEX.formatHex(AssetPaymentsContract.heldKey(alice.accountId())));
        JsonNode entry = index.path("entries").get(0);
        assertThat(entry.path("depositId").asText()).isEqualTo(held.depositId().hex());
        assertThat(entry.path("laneId").asText()).isEqualTo(OpenVaultFixture.NEWT_LANE.hex());
        assertThat(entry.path("asset").path("assetName").asText()).isEqualTo("4e455754");
        assertThat(entry.path("listed").asBoolean()).isFalse();
        assertThat(entry.path("lane").isNull()).isTrue();
        assertThat(entry.path("deposit").path("reason").asText()).isEqualTo("PENDING_LISTING");
        assertThat(entry.path("deposit").path("registeredQuantity").asText()).isEqualTo("700");
        assertThat(entry.path("proof").path("valueHex").asText()).isEqualTo(HEX.formatHex(
                chain.record(held.depositId()).encode()));
        assertThat(entry.path("claim").path("possible").asBoolean()).isFalse();
        assertThat(texts(entry.path("claim").path("blockedBy"))).containsExactly("LANE_NOT_LISTED");
        assertThat(entry.path("release").path("possible").asBoolean()).isTrue();

        // Listed but not creditable: the gate's codes, in the ledger's order.
        chain.list(OpenVaultFixture.NEWT, "NEWT");
        entry = account(alice).path("held").path("entries").get(0);
        assertThat(entry.path("listed").asBoolean()).isTrue();
        assertThat(entry.path("lane").path("ticker").asText()).isEqualTo("NEWT");
        assertThat(entry.path("lane").path("listing").path("source").asText()).isEqualTo("GOVERNED");
        // ADR-065 A3: the lane's own credit state rides along; the claim names the ledger's first refusal.
        assertThat(entry.path("lane").path("creditable").asBoolean(true)).isFalse();
        assertThat(texts(entry.path("lane").path("creditBlockedBy")))
                .containsExactly("LANE_NOT_FUNDED", "NOT_BOOTSTRAPPED", "NOT_ANCHORED");
        assertThat(texts(entry.path("claim").path("blockedBy"))).containsExactly("LANE_NOT_FUNDED");
        assertThat(account(alice).path("held").path("committed").path("height").asLong()).isEqualTo(ledger.height);

        // Creditable: one click claims it, and the ledger agrees.
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, OpenVaultFixture.FLOOR).message());
        chain.openGate();
        entry = account(alice).path("held").path("entries").get(0);
        assertThat(entry.path("claim").path("possible").asBoolean()).isTrue();
        assertThat(entry.path("lane").path("funded").asBoolean()).isTrue();
        IntentEnvelopeV1 claim = chain.claim(alice, held.depositId());
        chain.block(chain.owner(alice, claim));
        assertThat(ledger.receipt(claim).orElseThrow().outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        view = account(alice);
        assertThat(view.path("held").path("entries")).isEmpty();
        JsonNode balance = null;
        for (JsonNode candidate : view.path("balances")) {
            if (candidate.path("vaultId").asText().equals(OpenVaultFixture.NEWT_LANE.hex())) balance = candidate;
        }
        assertThat(balance).isNotNull();
        assertThat(balance.path("available").asText()).isEqualTo("700");
        assertThat(balance.path("kind").asText()).isEqualTo("LANE");
        assertThat(balance.path("listing").path("source").asText()).isEqualTo("GOVERNED");
        // The claimed record: credited, and nothing more to do.
        JsonNode record = depositAt(OpenVaultFixture.NEWT_LANE, held);
        assertThat(record.path("deposit").path("status").asText()).isEqualTo("CREDITED");
        assertThat(record.path("scope").path("kind").asText()).isEqualTo("LANE");
        assertThat(texts(record.path("claim").path("blockedBy"))).containsExactly("NOT_HELD");
        assertThat(texts(record.path("release").path("blockedBy"))).containsExactly("NOT_RELEASABLE");
    }

    @Test
    void aHeldDepositBeyondTheIndexAndANonTokenDepositAreFoundAndReleasedByOutpoint() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        List<OpenVaultFixture.Observed> deposits = new ArrayList<>();
        for (int i = 0; i <= AssetPaymentsContract.MAX_HELD; i++) {
            deposits.add(chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.valueOf(i + 1))));
        }
        OpenVaultFixture.Observed lovelace = chain.deposit(alice, Map.of());
        List<Message> messages = new ArrayList<>(deposits.stream().map(OpenVaultFixture.Observed::message).toList());
        messages.add(lovelace.message());
        chain.block(messages.toArray(Message[]::new));

        JsonNode index = account(alice).path("held");
        assertThat(index.path("count").asInt()).isEqualTo(AssetPaymentsContract.MAX_HELD);
        assertThat(index.path("full").asBoolean()).isTrue();
        OpenVaultFixture.Observed beyond = deposits.getLast();
        List<String> indexed = new ArrayList<>();
        index.path("entries").forEach(entry -> indexed.add(entry.path("depositId").asText()));
        assertThat(indexed).hasSize(AssetPaymentsContract.MAX_HELD).doesNotContain(beyond.depositId().hex());

        // D7: the 33rd is read by outpoint under its (unlisted) lane id, and is claimable later and releasable now.
        JsonNode record = depositAt(OpenVaultFixture.NEWT_LANE, beyond);
        assertThat(record.path("found").asBoolean()).isTrue();
        assertThat(record.path("depositId").asText()).isEqualTo(beyond.depositId().hex());
        assertThat(record.path("scope").path("kind").asText()).isEqualTo("UNLISTED_LANE");
        assertThat(record.path("deposit").path("reason").asText()).isEqualTo("PENDING_LISTING");
        assertThat(record.path("deposit").path("txId").asText()).isEqualTo(beyond.claim().txId().hex());
        assertThat(texts(record.path("claim").path("blockedBy"))).containsExactly("LANE_NOT_LISTED");
        assertThat(record.path("release").path("possible").asBoolean()).isTrue();

        // A lovelace-only deposit is NOT_A_TOKEN under OpenVaultId: never claimable, releasable.
        JsonNode notAToken = depositAt(OpenVaultFixture.OPEN, lovelace);
        assertThat(notAToken.path("scope").path("kind").asText()).isEqualTo("OPEN_VAULT");
        assertThat(notAToken.path("deposit").path("reason").asText()).isEqualTo("NOT_A_TOKEN");
        assertThat(texts(notAToken.path("claim").path("blockedBy"))).containsExactly("NOT_HELD");
        assertThat(notAToken.path("release").path("possible").asBoolean()).isTrue();

        // Released by its owner: terminal, with the L1 refund as the next step.
        chain.block(chain.owner(alice, chain.release(alice, beyond.depositId())),
                chain.owner(alice, chain.release(alice, lovelace.depositId())));
        record = depositAt(OpenVaultFixture.NEWT_LANE, beyond);
        assertThat(record.path("deposit").path("reason").asText()).isEqualTo("RELEASED");
        assertThat(record.path("deposit").path("height").asLong()).isEqualTo(ledger.height);
        assertThat(texts(record.path("release").path("blockedBy"))).containsExactly("NOT_RELEASABLE");
        JsonNode recovery = record.path("recovery");
        assertThat(recovery.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(recovery.path("options").get(0).path("action").asText()).isEqualTo("REFUND_RELEASED");
        assertThat(recovery.path("options").get(0).path("when").asText()).isEqualTo("ONCE_ANCHORED");
        assertThat(recovery.path("anchorHeight").asLong()).isEqualTo(ledger.height);
        assertThat(recovery.path("refundNeeds").asText()).isEqualTo("PAYABLE_REFUND_ADDRESS");
        assertThat(depositAt(OpenVaultFixture.OPEN, lovelace).path("deposit").path("reason").asText())
                .isEqualTo("RELEASED");
        // A dedicated vault's record never offers either action.
        assertThat(get(AssetPaymentsDomainApi.DEPOSIT, "vaults/x/deposits/y/z", Map.of("vault_id", USDM_VAULT.hex(),
                "tx_id", "ab".repeat(32), "output_index", "0")).has("claim")).isFalse();
    }

    @Test
    void claimAndReleaseEncodeExactBytesAndArePreCheckedWithTheLedgersCodes() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        OpenVaultFixture.Observed held = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        chain.block(held.message());
        long notAfter = System.currentTimeMillis() + 120_000;
        for (String action : List.of(AssetPaymentsContract.CLAIM_DEPOSIT, AssetPaymentsContract.RELEASE_DEPOSIT)) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("action", action);
            request.put("accountId", HEX.formatHex(alice.accountId()));
            request.put("authorizer", Map.of("kind", "OWNER"));
            request.put("nonce", "a0".repeat(16));
            request.put("notAfterMs", notAfter);
            request.put("body", Map.of("depositId", held.depositId().hex()));
            JsonNode encoded = call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode",
                    Map.of(), Map.of(), request, 200);
            IntentEnvelopeV1 expected = new IntentEnvelopeV1(INTENT_DOMAIN, action, alice.accountId(),
                    new IntentEnvelopeV1.Owner(), filled(16, 0xa0), notAfter,
                    new PaymentsBodies.DepositRef(held.depositId()).encode());
            assertThat(encoded.path("envelopeHex").asText()).isEqualTo(HEX.formatHex(expected.encode()));
            assertThat(encoded.path("bodyHex").asText()).isEqualTo("815820" + held.depositId().hex());
            assertThat(encoded.path("intentId").asText()).isEqualTo(intentId(expected).hex());
            // Never a session's.
            request.put("authorizer", Map.of("kind", "SESSION", "grantId", "a1".repeat(32)));
            assertThat(call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode", Map.of(),
                    Map.of(), request, 400).path("error").asText()).isEqualTo("OWNER_ONLY");
        }
        // The cross-language vectors for both actions are in intent-vectors-v1.json (PaymentsIntentVectorsTest).

        // Pre-checks: the ledger's codes, before the wallet's signature is ever submitted.
        JsonNode notListed = prepare(alice, nowEnvelope(alice, AssetPaymentsContract.CLAIM_DEPOSIT,
                held.depositId(), 0xb1), 409);
        assertThat(notListed.path("error").asText()).isEqualTo("LANE_NOT_LISTED");
        assertThat(texts(notListed.path("blockedBy"))).containsExactly("LANE_NOT_LISTED");
        assertThat(prepare(bob, nowEnvelope(bob, AssetPaymentsContract.RELEASE_DEPOSIT, held.depositId(), 0xb2), 409)
                .path("error").asText()).isEqualTo("NOT_BENEFICIARY");
        assertThat(prepare(alice, nowEnvelope(alice, AssetPaymentsContract.CLAIM_DEPOSIT, Hash32.ofHex("ee"
                .repeat(32)), 0xb3), 409).path("error").asText()).isEqualTo("UNKNOWN_DEPOSIT");
        JsonNode release = prepare(alice, nowEnvelope(alice, AssetPaymentsContract.RELEASE_DEPOSIT,
                held.depositId(), 0xb4), 200);
        assertThat(release.path("action").asText()).isEqualTo(AssetPaymentsContract.RELEASE_DEPOSIT);
        assertThat(release.path("submitBody").path("topic").asText()).isEqualTo(AssetPaymentsContract.INTENT_TOPIC);

        // D16: after the freeze, neither is possible.
        chain.block(chain.exitMode());
        assertThat(prepare(alice, nowEnvelope(alice, AssetPaymentsContract.RELEASE_DEPOSIT, held.depositId(), 0xb5),
                409).path("error").asText()).isEqualTo("EXIT_MODE");
        JsonNode entry = account(alice).path("held").path("entries").get(0);
        assertThat(texts(entry.path("claim").path("blockedBy"))).startsWith("EXIT_MODE");
        assertThat(texts(entry.path("release").path("blockedBy"))).containsExactly("EXIT_MODE");
        // In exit mode the recovery is an L1 exit-mode refund, never a release. The fixture's frozen root is at
        // height 3, which already holds this held record.
        JsonNode recovery = depositAt(held.claim().id(), held).path("recovery");
        assertThat(recovery.path("mode").asText()).isEqualTo("EXIT");
        assertThat(chain.record(held.depositId()).height()).isLessThanOrEqualTo(3);
        assertThat(recovery.path("options").findValuesAsText("action")).containsExactly("REFUND_UNCREDITED");
    }

    /** A freeze whose frozen root is at {@code frozenHeight}. */
    Message freezeAt(OpenVaultFixture.Chain chain, long frozenHeight) {
        Hash32 tx = chain.nextTx();
        return OpenVaultFixture.Chain.l1(OpenVaultFixture.EXIT, tx, 0,
                new org.yanoproject.x.assets.contracts.ExitModeObservationV1(tx, 0, 1_000,
                        Hash32.of(OpenVaultFixture.L1_BLOCK), Hash32.of(filled(32, 0x5f)), frozenHeight, T0).encode());
    }

    /** A USDM deposit to its dedicated vault as the observer reports it; returns its outpoint's transaction. */
    Hash32 dedicatedDeposit(OpenVaultFixture.Chain chain, TestWallet beneficiary, BigInteger quantity) {
        Hash32 tx = chain.nextTx();
        org.yanoproject.x.assets.contracts.AssetDepositClaimV1 claim =
                new org.yanoproject.x.assets.contracts.AssetDepositClaimV1(GatewayIds.depositId(USDM_VAULT, tx, 0),
                        USDM_VAULT, tx, 0, 1_000, Hash32.of(OpenVaultFixture.L1_BLOCK), VaultOutputShape.DEPOSIT,
                        new org.yanoproject.x.assets.contracts.AssetDepositClaimV1.Account(beneficiary.accountId()),
                        quantity, BigInteger.valueOf(1_500_000), 0, Hash32.of(filled(32, 0xee)));
        List<Message> messages = new java.util.ArrayList<>(List.of(chain.anchorIfNeeded()));
        messages.add(deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(tx.bytes()), 0, 1_000,
                OpenVaultFixture.L1_BLOCK, claim.encode())));
        chain.block(messages.toArray(Message[]::new));
        return tx;
    }

    JsonNode recoveryAt(Hash32 scope, Hash32 tx) throws Exception {
        return get(AssetPaymentsDomainApi.DEPOSIT, "vaults/x/deposits/y/z", Map.of("vault_id", scope.hex(),
                "tx_id", tx.hex(), "output_index", "0")).path("recovery");
    }

    @Test
    void recoveryComesFromTheFreezeAtTheResponsesPointAndTheRecordsHeight() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        Hash32 usdm = dedicatedDeposit(chain, alice, BigInteger.TEN);
        OpenVaultFixture.Observed held = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        chain.block(held.message());
        // Normal mode: a credited dedicated record needs nothing; a held unlisted token is claimed once listed.
        assertThat(recoveryAt(USDM_VAULT, usdm).path("options")).isEmpty();
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, held.claim().txId()).path("options")
                .findValuesAsText("when")).containsExactly("ONCE_LISTED", "NOW");
        // Registry refresh: listed now, so it is claimed when the lane is creditable.
        chain.list(OpenVaultFixture.NEWT, "NEWT");
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, held.claim().txId()).path("options")
                .findValuesAsText("when")).containsExactly("WHEN_CREDITABLE", "NOW");
        // Frozen at the current height: both records are in the frozen root.
        chain.block(freezeAt(chain, ledger.height));
        assertThat(recoveryAt(USDM_VAULT, usdm).path("options").findValuesAsText("action"))
                .containsExactly("BALANCE_EXIT");
        JsonNode recovery = recoveryAt(OpenVaultFixture.NEWT_LANE, held.claim().txId());
        assertThat(recovery.path("mode").asText()).isEqualTo("EXIT");
        assertThat(recovery.path("options").findValuesAsText("action")).containsExactly("REFUND_UNCREDITED");
        assertThat(recovery.path("refundNeeds").asText()).isEqualTo("PAYABLE_REFUND_ADDRESS");
        // A deposit recorded after the freeze is absent from the frozen root.
        OpenVaultFixture.Observed late = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.ONE));
        chain.block(late.message());
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, late.claim().txId()).path("options")
                .findValuesAsText("action")).containsExactly("REFUND_ABSENT");
        // The account's held entries carry the same guidance.
        assertThat(account(alice).path("held").path("entries").get(0).path("recovery").path("mode").asText())
                .isEqualTo("EXIT");
    }

    JsonNode recoveryAt(Hash32 scope, Hash32 tx, String unit) throws Exception {
        return call(AssetPaymentsDomainApi.DEPOSIT, DomainHttpMethod.GET, "vaults/x/deposits/y/z", Map.of("vault_id",
                scope.hex(), "tx_id", tx.hex(), "output_index", "0"), Map.of("unit", List.of(unit)), null, 200)
                .path("recovery");
    }

    @Test
    void recoveryFollowsTheLedgersClaimVerdictTheKnownTokenAndTheHoldersExitLeaf() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        // W38: a held deposit beyond the 32-entry index: its token is not in the index, so it is unknown unless the
        // request names a unit whose lane is this scope.
        List<Message> deposits = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_HELD; i++) {
            deposits.add(chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.ONE)).message());
        }
        OpenVaultFixture.Observed beyond = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.ONE));
        deposits.add(beyond.message());
        chain.block(deposits.toArray(Message[]::new));
        Hash32 tx = beyond.claim().txId();
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, tx).path("options").findValuesAsText("when"))
                .containsExactly("IF_LISTABLE", "NOW");
        String newt = HEX.formatHex(OpenVaultFixture.NEWT.policyId()) + "4e455754";
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, tx, newt).path("options").findValuesAsText("when"))
                .containsExactly("ONCE_LISTED", "NOW");
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, tx, "e3".repeat(28)).path("options")
                .findValuesAsText("when")).containsExactly("IF_LISTABLE", "NOW");

        // W37: "claim now" only on the ledger's own verdict; a full balance means "after making room".
        chain.creditable(OpenVaultFixture.NEWT, "NEWT");
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, tx).path("options").findValuesAsText("when"))
                .containsExactly("NOW", "NOW");
        chain.block(chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, Quantities.MAX_U64)).message());
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, tx).path("options").findValuesAsText("when"))
                .containsExactly("AFTER_MAKING_ROOM", "NOW");
    }

    @Test
    void inExitModeACreditIsBalanceExitByTheFrozenRootsExitLeaf() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        Hash32 alices = dedicatedDeposit(chain, alice, BigInteger.TEN);
        Hash32 bobs = dedicatedDeposit(chain, bob, BigInteger.TEN);
        // Alice withdraws her whole USDM credit, token and min-ADA: her exit leaf holds nothing any more.
        IntentEnvelopeV1 withdraw = chain.env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(USDM_VAULT, alice.address(), BigInteger.TEN,
                        BigInteger.valueOf(1_500_000)).encode());
        chain.block(chain.owner(alice, withdraw));
        assertThat(chain.reason(withdraw)).isEmpty();
        // The freeze is recorded at its frozen height: the live leaf is the frozen root's, so it is established.
        chain.block(freezeAt(chain, ledger.height + 1));
        JsonNode gone = recoveryAt(USDM_VAULT, alices);
        assertThat(gone.path("mode").asText()).isEqualTo("EXIT");
        assertThat(gone.path("options")).isEmpty();
        assertThat(gone.path("note").asText()).isEqualTo("CREDIT_NOT_IN_HOLDER_BALANCE");
        assertThat(recoveryAt(USDM_VAULT, bobs).path("options").findValuesAsText("when")).containsExactly("NOW");
    }

    @Test
    void aFreezeRecordedAboveItsFrozenHeightNamesTheFrozenRootsExitLeafAsTheCondition() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        Hash32 alices = dedicatedDeposit(chain, alice, BigInteger.TEN);
        IntentEnvelopeV1 withdraw = chain.env(alice, AssetPaymentsContract.REQUEST_WITHDRAWAL,
                new PaymentsBodies.RequestWithdrawal(USDM_VAULT, alice.address(), BigInteger.TEN,
                        BigInteger.valueOf(1_500_000)).encode());
        long frozenHeight = ledger.height;
        chain.block(chain.owner(alice, withdraw));
        // Recorded later than the frozen root: the live leaf (emptied after it) is not the frozen one, so no definite
        // note; the frozen root's exit leaf is the condition (W44).
        chain.block(freezeAt(chain, frozenHeight));
        JsonNode recovery = recoveryAt(USDM_VAULT, alices);
        assertThat(recovery.path("options").findValuesAsText("when")).containsExactly("IF_IN_FROZEN_EXIT_LEAF");
        assertThat(recovery.path("note").isNull()).isTrue();
    }

    @Test
    void releaseGuidanceFollowsTheLedgersReleaseVerdict() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.creditable(OpenVaultFixture.NEWT, "NEWT");
        TestWallet dave = TestWallet.of(5);
        OpenVaultFixture.Observed orphan = chain.deposit(dave, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        chain.block(orphan.message());
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, orphan.claim().txId()).path("options")
                .findValuesAsText("when")).containsExactly("AFTER_REGISTERING");
        chain.block(chain.register(dave));
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, orphan.claim().txId()).path("options")
                .findValuesAsText("when")).containsExactly("NOW");
    }

    @Test
    void aDedicatedVaultThatWouldOverflowIsNeverPromisedARelease() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        dedicatedDeposit(chain, alice, Quantities.MAX_U64);
        JsonNode never = assetInstructions(USDM.toString().replace(".", ""), 409);
        assertThat(never.path("error").asText()).isEqualTo("NEVER_CREDITED");
        assertThat(never.path("message").asText()).contains("governed sweep").doesNotContain("released");
        // W54: a refusal names its target and the committed point it was judged at.
        assertThat(never.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(never.path("committed").path("height").asLong()).isEqualTo(ledger.height);
        assertThat(never.path("committed").path("stateRoot").asText()).hasSize(64);
        assertThat(never.has("status")).isFalse();
    }

    @Test
    void anAccountViewNamingAVaultInfoDoesNotListIsAnInternalErrorNotBusy() throws Exception {
        ledger.block(T0, register(alice));
        rewrite = (path, payload) -> {
            if (!path.equals(PaymentsViewQueries.ACCOUNT)) return payload;
            PaymentsViewQueries.Account account = PaymentsViewQueries.Account.decode(payload);
            List<PaymentsViewQueries.Leaf> leaves = new ArrayList<>(account.leaves());
            leaves.add(new PaymentsViewQueries.Leaf(Hash32.ofHex("ab".repeat(32)), Optional.empty()));
            return new PaymentsViewQueries.Account(account.record(), leaves, account.grants()).encode();
        };
        assertThatThrownBy(() -> account(alice)).isInstanceOfSatisfying(DomainApiException.class,
                failed -> assertThat(failed.code()).isEqualTo(DomainApiException.Code.FAILED));
        rewrite = (path, payload) -> payload;
    }

    /** The view's verdict on a claim, then the receipt the ledger writes for that claim: they must agree (W2). */
    void claimAgrees(OpenVaultFixture.Chain chain, TestWallet wallet, OpenVaultFixture.Observed held,
                     String expected) throws Exception {
        JsonNode record = depositAt(held.claim().id(), held);
        assertThat(texts(record.path("claim").path("blockedBy"))).as("view").isEqualTo(expected.isEmpty()
                ? List.of() : List.of(expected));
        IntentEnvelopeV1 claim = chain.claim(wallet, held.depositId());
        chain.block(chain.owner(wallet, claim));
        assertThat(ledger.receipt(claim).orElseThrow().reason()).as("ledger").isEqualTo(expected);
    }

    @Test
    void theViewsPredictTheLedgersOwnVerdictIncludingTheCreditChecks() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        OpenVaultFixture.Observed first = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, Quantities.MAX_U64));
        OpenVaultFixture.Observed second = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.ONE));
        OpenVaultFixture.Observed bobs = chain.deposit(bob, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        chain.block(first.message(), second.message(), bobs.message());
        claimAgrees(chain, alice, first, "LANE_NOT_LISTED");
        chain.list(OpenVaultFixture.NEWT, "NEWT");
        claimAgrees(chain, alice, first, "LANE_NOT_FUNDED");
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, OpenVaultFixture.FLOOR).message());
        claimAgrees(chain, alice, first, "NOT_BOOTSTRAPPED");
        chain.openGate();
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(OpenVaultFixture.NEWT_LANE,
                PaymentsRecords.AssetStatus.DEPOSITS_PAUSED));
        claimAgrees(chain, alice, first, "DEPOSITS_PAUSED");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(OpenVaultFixture.NEWT_LANE,
                PaymentsRecords.AssetStatus.ACTIVE));
        claimAgrees(chain, alice, first, "");
        // The ledger's credit checks (refuseCredit): the balance is at u64 max, so one more is an overflow.
        claimAgrees(chain, alice, second, "BALANCE_OVERFLOW");
        assertThat(texts(account(alice).path("held").path("entries").get(0).path("claim").path("blockedBy")))
                .containsExactly("BALANCE_OVERFLOW");
        // A deposit the ledger would refuse to credit is never built (it could only be released).
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("asset", Map.of("policyId", "e1".repeat(28), "assetName", "4e455754"));
        request.put("quantity", "1");
        request.put("lovelace", "1500000");
        request.put("changeAddress", HEX.formatHex(alice.address()));
        request.put("utxos", List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, OpenVaultFixture.NEWT, 100)));
        JsonNode never = build(request, 409);
        assertThat(never.path("error").asText()).isEqualTo("NEVER_CREDITED");
        assertThat(texts(never.path("blockedBy"))).containsExactly("BALANCE_OVERFLOW");
        // Release: the view and the ledger agree on another account's deposit and on a credited one.
        IntentEnvelopeV1 wrong = chain.release(alice, bobs.depositId());
        IntentEnvelopeV1 credited = chain.release(alice, first.depositId());
        JsonNode prediction = prepare(alice, nowEnvelope(alice, AssetPaymentsContract.RELEASE_DEPOSIT,
                bobs.depositId(), 0xc1), 409);
        chain.block(chain.owner(alice, wrong), chain.owner(alice, credited));
        assertThat(ledger.receipt(wrong).orElseThrow().reason()).isEqualTo(prediction.path("error").asText())
                .isEqualTo("NOT_BENEFICIARY");
        assertThat(ledger.receipt(credited).orElseThrow().reason()).isEqualTo("NOT_RELEASABLE");
    }

    @Test
    void aResponseIsReadAgainWhenTheChainCommitsBetweenItsReads() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.block(chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN)).message());
        // The second read of the first attempt (the open-vault state) answers at a later height: read again.
        reads = 0;
        moved = read -> read == 1;
        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(reads).isGreaterThan(2);
        assertThat(info.path("committed").path("height").asLong()).isEqualTo(ledger.height);
        assertThat(info.path("openVault").path("gate").path("proof").path("height").asLong()).isEqualTo(ledger.height);
        reads = 0;
        moved = read -> read == 3;
        assertThat(account(alice).path("held").path("committed").path("height").asLong()).isEqualTo(ledger.height);
        // Moving under every attempt: BUSY (the host's 503), never a mixed answer.
        // INFO reads two committed views per attempt; the second one of every attempt moves.
        reads = 0;
        moved = read -> read % 2 == 1;
        assertThatThrownBy(() -> get(AssetPaymentsDomainApi.INFO, "info", Map.of()))
                .isInstanceOfSatisfying(DomainApiException.class,
                        busy -> assertThat(busy.code()).isEqualTo(DomainApiException.Code.BUSY));
        moved = read -> false;
    }

    @Test
    void claimAndReleaseAreAdvertisedAndAcceptedOnlyOnAnOpenVaultChain() throws Exception {
        ledger.block(T0, register(alice));
        assertThat(texts(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("actions")))
                .doesNotContain(AssetPaymentsContract.CLAIM_DEPOSIT, AssetPaymentsContract.RELEASE_DEPOSIT);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("action", AssetPaymentsContract.CLAIM_DEPOSIT);
        request.put("accountId", HEX.formatHex(alice.accountId()));
        request.put("authorizer", Map.of("kind", "OWNER"));
        request.put("nonce", "a0".repeat(16));
        request.put("notAfterMs", System.currentTimeMillis() + 120_000);
        request.put("body", Map.of("depositId", "d1".repeat(32)));
        assertThat(call(AssetPaymentsDomainApi.INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode", Map.of(),
                Map.of(), request, 422).path("error").asText()).isEqualTo("UNSUPPORTED_ACTION");
        assertThat(prepare(alice, nowEnvelope(alice, AssetPaymentsContract.CLAIM_DEPOSIT, Hash32.ofHex("d1"
                .repeat(32)), 0xd1), 422).path("error").asText()).isEqualTo("UNSUPPORTED_ACTION");
        openChain();
        assertThat(texts(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("actions")))
                .contains(AssetPaymentsContract.CLAIM_DEPOSIT, AssetPaymentsContract.RELEASE_DEPOSIT);
    }

    /** ADR-059 D14 (r28, P3-2): a receipt is proved under the latest anchored root, else the committed one. */
    @Test
    void receiptsAreProvedUnderTheLatestAnchorAndOtherwiseLabelledCommitted() throws Exception {
        ledger.block(T0, register(alice));
        ledger.block(T0 + 1_000);
        Hash32 first = intentIdOfLatestRegistration();
        JsonNode unanchored = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", first.hex()));
        assertThat(unanchored.path("root").path("kind").asText()).isEqualTo("committed");
        assertThat(unanchored.path("root").path("label").asText()).isEqualTo("committed, not anchored");
        assertThat(unanchored.path("proof").path("stateHeight").asLong()).isEqualTo(2);

        // The harness proves every root as 0x3c..; the anchor's root must be the proof's root (Fable N-1).
        anchor = new org.yanoproject.x.framework.api.appchain.AppAnchorCommitment(CHAIN, "script", 1,
                filled(32, 0x3c), filled(32, 0x12), "ab".repeat(32), 4_242);
        JsonNode anchored = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", first.hex()));
        assertThat(anchored.path("root").path("kind").asText()).isEqualTo("anchored");
        assertThat(anchored.path("root").path("anchor").path("anchoredHeight").asLong()).isEqualTo(1);
        assertThat(anchored.path("root").path("anchor").path("transactionHash").asText()).isEqualTo("ab".repeat(32));
        assertThat(anchored.path("proof").path("stateHeight").asLong()).isEqualTo(1);

        // A receipt newer than the latest anchor is proved under the committed root, and says so.
        ledger.block(T0 + 2_000, register(bob));
        Hash32 second = intentIdOfLatestRegistration();
        JsonNode fresh = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", second.hex()));
        assertThat(fresh.path("found").asBoolean()).isTrue();
        assertThat(fresh.path("root").path("kind").asText()).isEqualTo("committed");
        assertThat(fresh.path("proof").path("stateHeight").asLong()).isEqualTo(3);
        // An anchor this response's committed point has not reached yet is not used.
        anchor = new org.yanoproject.x.framework.api.appchain.AppAnchorCommitment(CHAIN, "script", 9,
                filled(32, 0x11), filled(32, 0x12), "cd".repeat(32), 4_243);
        assertThat(get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", first.hex()))
                .path("root").path("kind").asText()).isEqualTo("committed");
    }

    /**
     * A receipt is still served when the latest anchor's root version is not held on this node: it is proved under
     * the committed root and labelled so, instead of answering 410 STATE_PRUNED for every receipt.
     */
    @Test
    void receiptUnderAnAnchorWhoseRootIsNotHeldFallsBackToTheCommittedRoot() throws Exception {
        ledger.block(T0, register(alice));
        ledger.block(T0 + 1_000);
        Hash32 first = intentIdOfLatestRegistration();
        anchor = new org.yanoproject.x.framework.api.appchain.AppAnchorCommitment(CHAIN, "script", 1,
                filled(32, 0x3c), filled(32, 0x12), "ab".repeat(32), 4_242);
        prunedRoots.add(1L);
        JsonNode receipt = get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id", first.hex()));
        assertThat(receipt.path("found").asBoolean()).isTrue();
        assertThat(receipt.path("root").path("kind").asText()).isEqualTo("committed");
        assertThat(receipt.path("proof").path("stateHeight").asLong()).isEqualTo(2);
    }

    /** Fable N-1: a proof under another root than the chosen anchor's is an integrity failure, never "anchored". */
    @Test
    void aProofWhoseRootDiffersFromTheChosenAnchorIsAnIntegrityFailure() {
        ledger.block(T0, register(alice));
        ledger.block(T0 + 1_000);
        Hash32 first = intentIdOfLatestRegistration();
        anchor = new org.yanoproject.x.framework.api.appchain.AppAnchorCommitment(CHAIN, "script", 1,
                filled(32, 0x11), filled(32, 0x12), "ab".repeat(32), 4_242);
        assertThatThrownBy(() -> get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id",
                first.hex()))).isInstanceOfSatisfying(
                org.yanoproject.x.framework.api.plugin.domain.DomainApiException.class,
                failure -> assertThat(failure.code()).isEqualTo(
                        org.yanoproject.x.framework.api.plugin.domain.DomainApiException.Code.INTEGRITY));
    }

    /** D5: an integrity fault is typed, so the host answers 500 INTEGRITY (a response may not carry 500). */
    @Test
    void anIntegrityFaultIsATypedFailureTheHostMapsTo500() {
        ledger.block(T0, register(alice));
        integrityFault = true;
        assertThatThrownBy(() -> get(AssetPaymentsDomainApi.RECEIPT, "receipts/x", Map.of("intent_id",
                intentIdOfLatestRegistration().hex()))).isInstanceOfSatisfying(
                org.yanoproject.x.framework.api.plugin.domain.DomainApiException.class,
                failure -> assertThat(failure.code()).isEqualTo(
                        org.yanoproject.x.framework.api.plugin.domain.DomainApiException.Code.INTEGRITY));
    }

    /** D7: the trust field is genesis-derived; this node's own stores add their notices in the domain API. */
    @Test
    void theTrustFieldAddsThisNodesStoreNoticesOnlyInPublished() throws Exception {
        assertThat(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("trust").path("dataAvailability")
                .path("notices")).isEmpty();
        Map<String, String> published = new LinkedHashMap<>(settings());
        published.put("machines.asset-payments.data-availability.mode", "published");
        useLedger(published);
        publication = new org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings(true, false,
                true, 2, List.of(new org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings
                .Store("a", "file", "file/a", false)), true, 600_000, 600_000,
                java.util.OptionalLong.empty());
        JsonNode field = get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("trust").path("dataAvailability");
        assertThat(field.path("label").asText()).isEqualTo("PUBLISHED");
        assertThat(texts(field.path("notices"))).containsExactly(DataAvailability.FILE_ONLY,
                DataAvailability.NO_INDEPENDENT_STORE);
        // R16/G12: while the worker reports an independent store lagging, the label shows the reduced guarantee.
        publicationStatus = new org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus(true,
                true, java.util.OptionalLong.empty());
        assertThat(texts(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("trust").path("dataAvailability")
                .path("notices"))).endsWith(DataAvailability.REDUCED);
        publicationStatus = null;
        // The committed view itself carries no node-local text.
        assertThat(PaymentsViewQueries.DataAvailabilityView.decode(ledger.query(
                PaymentsViewQueries.DATA_AVAILABILITY, new byte[0]))).isEqualTo(
                new PaymentsViewQueries.DataAvailabilityView("published", "PUBLISHED", 86_400));
    }

    /** The intent id of the latest receipt the ledger emitted. */
    Hash32 intentIdOfLatestRegistration() {
        return Hash32.of(ledger.outcomes.getLast().lookupKey());
    }

    @Test
    void aDedicatedOnlyInfoPayloadIsByteForByteWhatItWasBeforeTheOpenVault() throws Exception {
        // The INFO view bytes of this chain after its first block: unchanged in shape since e122cb507 (before ADR-065
        // OV4); re-pinned at ADR-059 r28, whose settings digest (inside the domain record) always carries the
        // data-availability settings, at ADR-071 M1, which removed receipts.retention from that digest, and at the
        // gateway readiness gates, whose observers join the digest.
        String baseline = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
                "src/test/resources/asset-payments/info-dedicated-only-r28.hex"))).strip();
        ledger.block(T0);
        assertThat(HEX.formatHex(ledger.query(PaymentsViewQueries.INFO, new byte[0]))).isEqualTo(baseline);
    }

    @Test
    void instructionsWithoutAnAmountPromiseCreditOnlyIfItFitsAndDetectExhaustedHeadroom() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.block(chain.anchorIfNeeded()); // the dedicated vaults credit once the anchor gate holds
        JsonNode usdm = assetInstructions(USDM.toString().replace(".", ""), 200);
        assertThat(usdm.path("outcome").asText()).isEqualTo("CREDITED_IF_FITS");
        assertThat(texts(usdm.path("rules"))).noneMatch(rule -> rule.contains("credited at once"))
                .anyMatch(rule -> rule.contains("credited if the amount fits"));
        // W21: a dedicated ADA deposit's credit is conditional too.
        assertThat(texts(assetInstructions("lovelace", 200).path("rules")))
                .anyMatch(rule -> rule.contains("credited if it fits"))
                .noneMatch(rule -> rule.endsWith("the whole output is credited"));
        // A balance at u64 max has no headroom: even the smallest credit would overflow, so it is never credited.
        chain.block(chain.topUp(OpenVaultFixture.TOKE_LANE, OpenVaultFixture.FLOOR).message());
        chain.openGate();
        chain.block(chain.deposit(alice, Map.of(OpenVaultFixture.TOKE, Quantities.MAX_U64)).message());
        assertThat(ledger.balance(OpenVaultFixture.TOKE_LANE, alice)).isEqualTo(Quantities.MAX_U64);
        JsonNode full = assetInstructions(HEX.formatHex(OpenVaultFixture.TOKE.policyId()) + "544f4b45", 409);
        assertThat(full.path("error").asText()).isEqualTo("NEVER_CREDITED");
        assertThat(texts(full.path("blockedBy"))).containsExactly("BALANCE_OVERFLOW");
        assertThat(full.path("message").asText()).contains("only be released");
    }

    @Test
    void anUnlistedTokenIsNeverClaimableWhenEveryLaneIsTaken() throws Exception {
        Map<String, String> settings = OpenVaultFixture.openSettings();
        String l = "machines.asset-payments.open-vault.";
        settings.put(l + "max-lanes", "1");
        settings.put(l + "lanes.0.asset", OpenVaultFixture.TOKE.toString());
        settings.put(l + "lanes.0.ticker", "TOKE");
        useLedger(settings);
        OpenVaultFixture.Chain chain = new OpenVaultFixture.Chain(ledger);
        chain.block(chain.register(alice));
        JsonNode open = get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("openVault");
        assertThat(open.path("lanesFull").asBoolean()).isTrue();
        JsonNode never = assetInstructions("e3".repeat(28), 409);
        assertThat(never.path("error").asText()).isEqualTo("NEVER_CREDITED");
        assertThat(texts(never.path("blockedBy"))).contains("LANE_NOT_LISTED", "LANES_FULL");
        // A held deposit of an unlisted token is release-only while every lane is taken.
        OpenVaultFixture.Observed held = chain.deposit(alice, Map.of(OpenVaultFixture.NEWT, BigInteger.TEN));
        chain.block(held.message());
        assertThat(recoveryAt(OpenVaultFixture.NEWT_LANE, held.claim().txId()).path("options")
                .findValuesAsText("action")).containsExactly("RELEASE_DEPOSIT");
    }

    @Test
    void aDedicatedOnlyChainReadsNoOpenVaultStateAndTheAccountIsReadAtInfosPoint() throws Exception {
        ledger.block(T0, register(alice));
        paths.clear();
        reads = 0;
        // No open-vault state; the freeze fact is read at INFO's point, so a block committing in between re-reads.
        moved = read -> read == 1;
        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(paths).doesNotContain(OpenVaultViews.OPEN_VAULT_STATE);
        assertThat(paths.stream().filter(OpenVaultQueries.EXIT_MODE::equals).count()).isEqualTo(2);
        assertThat(info.path("exitMode").path("proof").path("height").asLong()).isEqualTo(ledger.height);
        // ACCOUNT is read at INFO's committed point: a move between the two reads re-reads the route.
        paths.clear();
        reads = 0;
        moved = read -> read == 1;
        JsonNode account = get(AssetPaymentsDomainApi.ACCOUNT, "accounts/x",
                Map.of("account_id", HEX.formatHex(alice.accountId())));
        assertThat(account.path("committed").path("height").asLong()).isEqualTo(ledger.height);
        assertThat(paths.stream().filter(PaymentsViewQueries.ACCOUNT::equals).count()).isEqualTo(2);
        moved = read -> false;
    }

    @Test
    void anUnlistedTokenIsHeldAtTheOpenAddressBeforeAnyLaneIsListed() throws Exception {
        useLedger(OpenVaultFixture.openSettings());
        OpenVaultFixture.Chain chain = new OpenVaultFixture.Chain(ledger);
        chain.block(chain.register(alice));
        chain.block(chain.anchorIfNeeded()); // the dedicated vaults credit once the anchor gate holds
        JsonNode info = get(AssetPaymentsDomainApi.INFO, "info", Map.of());
        assertThat(info.path("vaults")).hasSize(3);
        JsonNode open = info.path("openVault");
        assertThat(open.path("address").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(open.path("laneCount").asInt()).isZero();
        assertThat(open.path("genesisLanes")).isEmpty();
        JsonNode token = assetInstructions("e3".repeat(28), 200);
        assertThat(token.path("resolution").asText()).isEqualTo("UNLISTED");
        assertThat(token.path("vaultAddress").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(token.path("held").asBoolean()).isTrue();
        // A dedicated asset is pointed at its own vault, with the warning not to send it to the open vault.
        assertThat(texts(assetInstructions(USDM.toString().replace(".", ""), 200).path("warnings")))
                .singleElement(STRING).startsWith("DEDICATED_VAULT");
    }

    @Test
    void theInfoViewCarriesTheOpenVaultOnlyWhenTheGenesisHasOne() {
        // A dedicated-only chain's INFO payload keeps its 11 elements (I55 for the view).
        assertThat(AssetCbor.decodeArray(ledger.query(PaymentsViewQueries.INFO, new byte[0]), 11).getDataItems())
                .hasSize(11);
        useLedger(OpenVaultFixture.openSettings());
        byte[] payload = ledger.query(PaymentsViewQueries.INFO, new byte[0]);
        PaymentsViewQueries.OpenVaultView open = PaymentsViewQueries.Info.decode(payload).openVault().orElseThrow();
        assertThat(open.openVaultId()).isEqualTo(OpenVaultFixture.OPEN);
        assertThat(open.scriptHash()).isEqualTo(OpenVaultFixture.OPEN_HASH);
        assertThat(open.continuationFloor()).isEqualTo(BigInteger.valueOf(OpenVaultFixture.FLOOR));
        // Bounded: 16 dedicated vaults, 256 lanes and 256 genesis lane ids still fit and round-trip.
        List<PaymentsRecords.RegistryEntryV1> vaults = new ArrayList<>();
        List<Hash32> genesis = new ArrayList<>();
        for (int i = 0; i < AssetPaymentsContract.MAX_LANES; i++) {
            AssetId asset = AssetId.of(filled(28, i), filled(32, 0xdd));
            Hash32 lane = GatewayIds.laneId(DOMAIN, asset);
            genesis.add(lane);
            vaults.add(new PaymentsRecords.RegistryEntryV1(lane, asset, OpenVaultFixture.OPEN_HASH,
                    "addr_test1" + "y".repeat(100), PaymentsRecords.AssetStatus.ACTIVE, 0, Long.MAX_VALUE,
                    String.format("L%015d", i), 19));
        }
        PaymentsViewQueries.OpenVaultView big = new PaymentsViewQueries.OpenVaultView(OpenVaultFixture.OPEN,
                OpenVaultFixture.OPEN_HASH, "addr_test1" + "y".repeat(100), AssetPaymentsContract.MAX_LANES,
                BigInteger.valueOf(Long.MAX_VALUE), genesis, "julc");
        PaymentsViewQueries.Info info = new PaymentsViewQueries.Info(filled(400, 1), 1, "d", "p", BigInteger.ONE,
                BigInteger.ONE, vaults, Optional.empty(), new AssetPaymentsSettings.DatumBounds(16_384, 16),
                BigInteger.ONE, Optional.of(big));
        PaymentsViewQueries.Info decoded = PaymentsViewQueries.Info.decode(info.encode());
        assertThat(decoded.openVault().orElseThrow().genesisLanes()).isEqualTo(genesis);
        assertThat(decoded.vaults()).isEqualTo(vaults);
    }

    /**
     * The ids the reference client recomputes to check a lane's identity (D2): this test chain's domain id, NEWT's
     * lane id and the OpenVaultId (both also computed independently with Python hashlib). The client's lanes
     * test pins the same hex.
     */
    @Test
    void theLaneIdsTheClientRecomputesArePinned() throws Exception {
        assertThat(DOMAIN.hex()).isEqualTo("4b07f7930fd48186063f7df7aa946ccd2401a989b522f33bcc6385e89420de2a");
        assertThat(OpenVaultFixture.NEWT_LANE.hex())
                .isEqualTo("8cbd52e04bd1efdfc0c1630b7e80a01bbabcc3dee8a9be94dd0ac2652f746e07");
        assertThat(OpenVaultFixture.OPEN.hex())
                .isEqualTo("926d0043229bce3fc7c5d8aa6feb1a209311f28d697261202481334bc6800886");
        // DepositId = blake2b-256("yano-asset-gateway-deposit-v1\0" || [scope, tx_id, index]), also from Python.
        assertThat(GatewayIds.depositId(OpenVaultFixture.NEWT_LANE, Hash32.ofHex("c1".repeat(32)), 0).hex())
                .isEqualTo("28dead2decba739cde9236004855df5f7672bec71d82f2e998985d65dc53e851");
        openChain();
        assertThat(get(AssetPaymentsDomainApi.INFO, "info", Map.of()).path("domainId").asText())
                .isEqualTo(DOMAIN.hex());
    }

    @Test
    void aLaneDepositBeforeTheThreadIsPlacedIsHeldNotNeverCredited() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.list(OpenVaultFixture.NEWT, "NEWT");
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, OpenVaultFixture.FLOOR).message());
        chain.openGate();
        // Every other gate holds; the readiness fact of the exit-mode thread is not committed yet.
        ledger.writer().delete(AssetPaymentsContract.readyThreadKey());
        String unit = HEX.formatHex(OpenVaultFixture.NEWT.policyId()) + "4e455754";
        JsonNode newt = assetInstructions(unit, 200);
        assertThat(newt.path("held").asBoolean()).isTrue();
        assertThat(texts(newt.path("warnings"))).singleElement(STRING).startsWith("HELD_UNTIL_CREDITABLE");
        assertThat(newt.path("error").isMissingNode()).isTrue();
        assertThat(newt.path("outcome").asText()).isEqualTo("HELD");
        assertThat(texts(newt.path("heldBy"))).containsExactly("THREAD_NOT_PLACED");
    }

    @Test
    void depositInstructionsResolveAnyAssetToItsVaultItsLaneOrTheOpenVaultWithAHeldWarning() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.block(chain.anchorIfNeeded()); // the dedicated vaults credit once the anchor gate holds
        chain.list(OpenVaultFixture.NEWT, "NEWT");

        JsonNode usdm = assetInstructions(USDM.toString().replace(".", ""), 200);
        assertThat(usdm.path("resolution").asText()).isEqualTo("DEDICATED");
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("vaultAddress").asText()).isEqualTo(USDM_ADDRESS);
        assertThat(usdm.path("held").asBoolean(true)).isFalse();
        assertThat(texts(usdm.path("warnings"))).singleElement(STRING).startsWith("DEDICATED_VAULT");
        JsonNode ada = assetInstructions("lovelace", 200);
        assertThat(ada.path("vaultId").asText()).isEqualTo(ADA_VAULT.hex());
        assertThat(ada.path("warnings")).isEmpty();

        JsonNode newt = assetInstructions(HEX.formatHex(OpenVaultFixture.NEWT.policyId()) + "4e455754", 200);
        assertThat(newt.path("resolution").asText()).isEqualTo("LANE");
        assertThat(newt.path("vaultId").asText()).isEqualTo(OpenVaultFixture.NEWT_LANE.hex());
        assertThat(newt.path("vaultAddress").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(newt.path("listing").path("source").asText()).isEqualTo("GOVERNED");
        assertThat(newt.path("held").asBoolean()).isTrue();
        assertThat(texts(newt.path("warnings"))).singleElement(STRING).startsWith("HELD_UNTIL_CREDITABLE");
        assertThat(newt.path("datumHex").asText()).isEqualTo(HEX.formatHex(
                new DepositDatumV1(alice.accountId(), alice.address(), alice.keyHash()).encode()));

        AssetId unlisted = AssetId.ofHex("e3".repeat(28), "");
        JsonNode other = assetInstructions("e3".repeat(28), 200);
        assertThat(other.path("resolution").asText()).isEqualTo("UNLISTED");
        assertThat(other.path("vaultId").asText()).isEqualTo(GatewayIds.laneId(DOMAIN, unlisted).hex());
        assertThat(other.path("vaultAddress").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(other.path("ticker").isNull()).isTrue();
        assertThat(other.path("listing").isNull()).isTrue();
        assertThat(other.path("held").asBoolean()).isTrue();
        assertThat(texts(other.path("warnings"))).singleElement(STRING).startsWith("HELD_UNTIL_LISTED")
                .contains("RELEASE_DEPOSIT", "RefundReleased");

        // Creditable: a normal deposit to the open address, not held.
        chain.block(chain.topUp(OpenVaultFixture.NEWT_LANE, OpenVaultFixture.FLOOR).message());
        chain.openGate();
        newt = assetInstructions(HEX.formatHex(OpenVaultFixture.NEWT.policyId()) + "4e455754", 200);
        assertThat(newt.path("held").asBoolean(true)).isFalse();
        assertThat(newt.path("funded").asBoolean()).isTrue();
        assertThat(newt.path("warnings")).isEmpty();

        assertThat(assetInstructions("zz", 400).path("error").asText()).isEqualTo("INVALID_UNIT");
        chain.block(chain.exitMode());
        assertThat(assetInstructions("e3".repeat(28), 409).path("error").asText()).isEqualTo("EXIT_MODE");

        // A chain without an open vault cannot hold an unlisted token.
        useLedger(settings());
        ledger.block(T0, register(alice));
        assertThat(assetInstructions("e3".repeat(28), 404).path("error").asText()).isEqualTo("UNLISTED_ASSET");
        assertThat(assetInstructions(USDM.toString().replace(".", ""), 200).path("warnings")).isEmpty();
    }

    @Test
    void theBuilderPaysAnUnlistedTokenToTheOpenVaultWhereTheLedgerHoldsIt() throws Exception {
        OpenVaultFixture.Chain chain = openChain();
        chain.block(chain.anchorIfNeeded()); // the dedicated vaults credit once the anchor gate holds
        AssetId token = AssetId.ofHex("e3".repeat(28), "4f4e45");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("asset", Map.of("policyId", "e3".repeat(28), "assetName", "4f4e45"));
        request.put("quantity", "25");
        request.put("lovelace", "1500000");
        request.put("changeAddress", HEX.formatHex(alice.address()));
        request.put("utxos", List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, token, 100)));
        JsonNode built = build(request, 200);
        Hash32 lane = GatewayIds.laneId(DOMAIN, token);
        assertThat(built.path("resolution").asText()).isEqualTo("UNLISTED");
        assertThat(built.path("held").asBoolean()).isTrue();
        assertThat(built.path("vaultId").asText()).isEqualTo(lane.hex());
        assertThat(built.path("vaultAddress").asText()).isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        Transaction tx = Transaction.deserialize(HEX.parseHex(built.path("unsignedTxCborHex").asText()));
        assertThat(tx.getBody().getOutputs().get(built.path("outputIndex").asInt()).getAddress())
                .isEqualTo(OpenVaultFixture.OPEN_ADDRESS);
        assertThat(built.path("depositId").asText()).isEqualTo(GatewayIds.depositId(lane,
                Hash32.ofHex(built.path("transactionId").asText()), built.path("outputIndex").asInt()).hex());

        // The output as the open-vault deposit observer reports it (OV3), under the built outpoint.
        Hash32 txId = Hash32.ofHex(built.path("transactionId").asText());
        int index = built.path("outputIndex").asInt();
        OpenDepositClaimV1 claim = OpenDepositClaimV1.of(DOMAIN, txId, index, 1_000, Hash32.of(filled(32, 0xb7)),
                VaultOutputShape.DEPOSIT, Optional.empty(), new OpenDepositClaimV1.Datum(DepositDatumV1.decode(
                        HEX.parseHex(built.path("datumHex").asText()))),
                new BigInteger(built.path("outputLovelace").asText()), Map.of(token, BigInteger.valueOf(25)));
        assertThat(claim.depositId().hex()).isEqualTo(built.path("depositId").asText());
        chain.block(deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(txId.bytes()), index,
                1_000, filled(32, 0xb7), claim.encode())));
        JsonNode entry = account(alice).path("held").path("entries").get(0);
        assertThat(entry.path("depositId").asText()).isEqualTo(built.path("depositId").asText());
        assertThat(entry.path("deposit").path("registeredQuantity").asText()).isEqualTo("25");
        assertThat(entry.path("release").path("possible").asBoolean()).isTrue();

        // By asset, an asset with a dedicated vault is built to that vault.
        request.put("asset", Map.of("policyId", POLICY, "assetName", "5553444d"));
        request.put("quantity", "5");
        request.put("utxos", List.of(cip30Utxo(filled(32, 0x11), 0, alice.address(), 50_000_000, null, 0),
                cip30Utxo(filled(32, 0x12), 1, alice.address(), 3_000_000, USDM, 100)));
        JsonNode dedicated = build(request, 200);
        assertThat(dedicated.path("resolution").asText()).isEqualTo("DEDICATED");
        assertThat(dedicated.path("vaultAddress").asText()).isEqualTo(USDM_ADDRESS);
        request.remove("asset");
        assertThat(build(request, 400).path("error").asText()).isEqualTo("VAULT_REQUIRED");
    }
}
