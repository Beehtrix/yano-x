package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AccountRecordV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.ReceiptV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import org.yanoproject.x.assets.contracts.ExitManifestV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.CardanoAddresses;
import org.yanoproject.x.assets.contracts.Cip113Requirements;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.framework.api.appchain.AppAnchorCommitment;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus;
import org.yanoproject.x.framework.api.plugin.domain.DomainApi;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiAccess;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiException;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiMediaType;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRoute;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRouteSet;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthException;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The payments domain API of {@code asset-payments} (#109 §7, ADR-059 D9/D13/D14): asset discovery, deposit
 * instructions and an unsigned deposit builder, account balances, session grants, receipts and withdrawal status,
 * each with the exact state keys a client fetches proofs for, plus intent encoding and preparation.
 *
 * <p><b>Read-only and node-local.</b> Every route is {@link DomainApiAccess#READ}: it reads committed state through the
 * host's root-fixed query facade, or computes bytes, and changes nothing. It cannot submit: the host gives a domain
 * API no message submission (by design), so a prepared intent message is submitted by the client through the
 * host's ordinary {@code SUBMIT} route, {@code POST /api/v1/app-chain/chains/{chain}/messages}, where the ledger's own
 * admission authorizes it again (D13 "ingress of user intents"). Nothing here is consensus state: two nodes may answer
 * at different committed heights, and each answer names its height and state root.
 *
 * <p><b>Proofs.</b> Each fact names its state key and value. {@code proofPath} is the host's native proof route
 * relative to {@code /api/v1/}, pinned to the committed height the answer was read at; a client verifies the value
 * there (or with the proof verifier SDK) instead of trusting this API.
 *
 * <p><b>Open vault</b> (ADR-065 D13). {@code info} lists the dedicated vaults and the listed lanes, each with its
 * {@code kind} and {@code listing} source, a lane with its recorded floor and {@code funded}; an {@code openVault}
 * block names the open vault, its lane count and its credit gate, and {@code exitMode} the ledger's freeze. Deposit
 * instructions resolve any asset ({@code assets/{unit}/deposit-instructions}): a dedicated vault, a listed lane at
 * the open address, or an unlisted token at the open address with the warning that it is held until listed and can be
 * released. The account view lists the held index ({@code ap/held/<AccountId>}) with whether {@code CLAIM_DEPOSIT}
 * and {@code RELEASE_DEPOSIT} would apply now, by the ledger's own refusal codes; the deposit route reads any
 * open-vault record by outpoint, so a held deposit beyond the 32-entry index is still found. Both commands are
 * encoded and pre-checked like every other owner intent.
 *
 * <p><b>Asset controls</b> (ADR-066 D9). A controlled asset's entry carries the trust labels of its declared powers
 * and, in {@code info}, its current controls; {@code vaults/{vault_id}/controls} serves the admin's and each role's
 * M-of-N, the powers still set and the issuer pause; {@code accounts/{account_id}/controls} the account's hold and,
 * per controlled asset, whether it is frozen or paused now; {@code forced-transfers} and {@code issuer-receipts} the
 * records; {@code refusal-codes} the codes in plain words. {@code issuer-commands/encode} and
 * {@code issuer-commands/message} build an issuer command (D3) as {@code intents/encode} and {@code intents/message}
 * build an intent: canonical body bytes to sign, then signature assembly and a pre-check; nothing is submitted.
 *
 * <p>The genesis open-vault settings (address, script hash, {@code max-lanes}, {@code continuation-floor}, the genesis
 * lanes) come with the INFO view ({@link PaymentsViewQueries.OpenVaultView}), so {@code funded} is exactly the
 * ledger's gate 1 (recorded top-ups at least the continuation floor) and a lane not listed at genesis is
 * {@code GOVERNED}.
 */
final class AssetPaymentsDomainApi implements DomainApi {
    private static final Logger LOG = LoggerFactory.getLogger(AssetPaymentsDomainApi.class);
    static final String BASE = "chains/{chain_id}/payments/";
    static final String INFO = "payments.info";
    static final String ACCOUNT = "payments.account";
    static final String SESSIONS = "payments.sessions";
    static final String WITHDRAWALS = "payments.withdrawals";
    static final String ADDRESS = "payments.address";
    static final String RECEIPT = "payments.receipt";
    static final String WITHDRAWAL = "payments.withdrawal";
    static final String FORCED = "payments.forced";
    static final String DEPOSIT_INSTRUCTIONS = "payments.deposit-instructions";
    static final String ASSET_DEPOSIT_INSTRUCTIONS = "payments.asset-deposit-instructions";
    static final String DEPOSIT = "payments.deposit";
    static final String DEPOSIT_BUILD = "payments.deposit-build";
    static final String INTENT_ENCODE = "payments.intent-encode";
    static final String INTENT_MESSAGE = "payments.intent-message";
    /** ADR-066 D9: the asset controls, the account's restrictions, forced transfers and issuer commands. */
    static final String CONTROLS = "payments.controls";
    static final String ACCOUNT_CONTROLS = "payments.account-controls";
    static final String FORCED_TRANSFERS = "payments.forced-transfers";
    static final String ISSUER_RECEIPT = "payments.issuer-receipt";
    static final String REFUSAL_CODES = "payments.refusal-codes";
    static final String ISSUER_ENCODE = "payments.issuer-encode";
    static final String ISSUER_MESSAGE = "payments.issuer-message";
    /** ADR-066 D6a: KYC status, known verifiers, and the attestation encoder and assembler. */
    static final String ACCOUNT_KYC = "payments.account-kyc";
    static final String KYC_VERIFIERS = "payments.kyc-verifiers";
    static final String KYC_ENTRY = "payments.kyc-entry";
    static final String KYC_ENCODE = "payments.kyc-encode";
    static final String KYC_MESSAGE = "payments.kyc-message";
    static final String VAULT_FROZEN = "payments.vault-frozen";
    static final String VAULT_ISSUER_RECEIPTS = "payments.vault-issuer-receipts";
    /** ADR-072 D8: this node's deployment manifest (yano-x-exit-manifest/v1). */
    static final String DEPLOYMENT = "payments.deployment";
    static final List<DomainApiRoute> ROUTES = DomainApiRouteSet.validateAndOrder(List.of(
            route(INFO, DomainHttpMethod.GET, "info"),
            route(ACCOUNT, DomainHttpMethod.GET, "accounts/{account_id}"),
            route(SESSIONS, DomainHttpMethod.GET, "accounts/{account_id}/sessions"),
            route(WITHDRAWALS, DomainHttpMethod.GET, "accounts/{account_id}/withdrawals"),
            route(ADDRESS, DomainHttpMethod.GET, "addresses/{address}"),
            route(RECEIPT, DomainHttpMethod.GET, "receipts/{intent_id}"),
            route(WITHDRAWAL, DomainHttpMethod.GET, "withdrawals/{claim_id}"),
            route(FORCED, DomainHttpMethod.GET, "forced/{request_id}"),
            route(DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET, "vaults/{vault_id}/deposit-instructions"),
            route(ASSET_DEPOSIT_INSTRUCTIONS, DomainHttpMethod.GET, "assets/{unit}/deposit-instructions"),
            route(DEPOSIT, DomainHttpMethod.GET, "vaults/{vault_id}/deposits/{tx_id}/{output_index}"),
            route(DEPOSIT_BUILD, DomainHttpMethod.POST, "deposits/build"),
            route(INTENT_ENCODE, DomainHttpMethod.POST, "intents/encode"),
            route(INTENT_MESSAGE, DomainHttpMethod.POST, "intents/message"),
            route(CONTROLS, DomainHttpMethod.GET, "vaults/{vault_id}/controls"),
            route(ACCOUNT_CONTROLS, DomainHttpMethod.GET, "accounts/{account_id}/controls"),
            route(FORCED_TRANSFERS, DomainHttpMethod.GET, "forced-transfers"),
            route(ISSUER_RECEIPT, DomainHttpMethod.GET, "issuer-receipts/{vault_id}/{command_id}"),
            route(REFUSAL_CODES, DomainHttpMethod.GET, "refusal-codes"),
            route(ISSUER_ENCODE, DomainHttpMethod.POST, "issuer-commands/encode"),
            route(ISSUER_MESSAGE, DomainHttpMethod.POST, "issuer-commands/message"),
            route(ACCOUNT_KYC, DomainHttpMethod.GET, "accounts/{account_id}/kyc"),
            route(KYC_VERIFIERS, DomainHttpMethod.GET, "kyc/verifiers"),
            route(KYC_ENTRY, DomainHttpMethod.GET, "kyc/entries/{account_id}/{verifier}"),
            route(KYC_ENCODE, DomainHttpMethod.POST, "kyc/attestations/encode"),
            route(KYC_MESSAGE, DomainHttpMethod.POST, "kyc/attestations/message"),
            route(VAULT_FROZEN, DomainHttpMethod.GET, "vaults/{vault_id}/frozen"),
            route(VAULT_ISSUER_RECEIPTS, DomainHttpMethod.GET, "vaults/{vault_id}/issuer-receipts"),
            route(DEPLOYMENT, DomainHttpMethod.GET, "deployment")));
    /** Pages of {@code claims-of} an account view reads to total its reserved claims. */
    static final int RESERVED_PAGES = 8;
    /** How often a route that combines committed reads is read again when the chain commits in between. */
    static final int CONSISTENT_ATTEMPTS = 3;
    /** The validity a built deposit gets past the node's L1 tip: two hours of one-second slots. */
    static final long TTL_SLOTS = 7_200;
    /**
     * The CBOR nesting depth of a canonical {@link DepositDatumV1} as the deposit observer's datum preflight counts it:
     * the constructor tag, then its field array.
     */
    static final int DEPOSIT_DATUM_DEPTH = 2;
    private static final HexFormat HEX = HexFormat.of();

    private final DomainApiContext context;
    private final ObjectMapper json = new ObjectMapper();
    private final DepositTransactionBuilder deposits;

    AssetPaymentsDomainApi(DomainApiContext context) {
        this.context = Objects.requireNonNull(context, "context");
        this.deposits = new DepositTransactionBuilder();
    }

    @Override
    public List<DomainApiRoute> routes() {
        return ROUTES;
    }

    @Override
    public DomainApiResponse handle(DomainApiRequest request) {
        Objects.requireNonNull(request, "request");
        String chain = request.pathParameters().get("chain_id");
        if (chain == null || !context.queryService().chainIds().contains(chain)) {
            return error(404, "CHAIN_NOT_FOUND", "no app chain with this id is hosted here");
        }
        // ADR-065 D13: a response that combines several committed reads is built from one committed point; when the
        // chain commits in between (a read's height or root differs from the INFO read's), the whole route is read
        // again.
        Moved last = null;
        for (int attempt = 0; attempt < CONSISTENT_ATTEMPTS; attempt++) {
            try {
                // Codex N16: discovery itself is two reads on a composite chain, so it is retried with the route.
                Optional<Chain> info = chain(chain);
                if (info.isEmpty()) {
                    return error(404, "NOT_A_PAYMENTS_CHAIN", "this chain does not run asset-payments");
                }
                return route(info, request);
            } catch (Moved moved) {
                // Read again at the new committed point.
                last = moved;
            }
        }
        if (last != null && last.inconsistency != null) {
            throw new DomainApiException(DomainApiException.Code.FAILED, last.inconsistency);
        }
        throw new DomainApiException(DomainApiException.Code.BUSY,
                "the chain committed new blocks during every read of this response; try again");
    }

    /** One route against one chain read. */
    private DomainApiResponse route(Optional<Chain> info, DomainApiRequest request) {
        try {
            return switch (request.routeId()) {
                case INFO -> info(info.get());
                case DEPLOYMENT -> deployment(info.get());
                case ACCOUNT -> account(info.get(), accountId(request));
                case SESSIONS -> sessions(info.get(), accountId(request));
                case WITHDRAWALS -> withdrawals(info.get(), accountId(request), request.queryParameters());
                case ADDRESS -> address(info.get(), request.pathParameters().get("address"));
                case RECEIPT -> receipt(info.get(), hash(request, "intent_id"), request.queryParameters());
                case WITHDRAWAL -> withdrawal(info.get(), hash(request, "claim_id"));
                case FORCED -> forced(info.get(), hash(request, "request_id"));
                case DEPOSIT_INSTRUCTIONS -> depositInstructions(info.get(), hash(request, "vault_id"),
                        request.queryParameters());
                case ASSET_DEPOSIT_INSTRUCTIONS -> assetDepositInstructions(info.get(),
                        unit(request.pathParameters().get("unit")), request.queryParameters());
                case DEPOSIT -> deposit(info.get(), request);
                case DEPOSIT_BUILD -> depositBuild(info.get(), body(request));
                case INTENT_ENCODE -> intentEncode(info.get(), body(request));
                case INTENT_MESSAGE -> intentMessage(info.get(), body(request));
                case CONTROLS -> controls(info.get(), hash(request, "vault_id"));
                case ACCOUNT_CONTROLS -> accountControls(info.get(), accountId(request));
                case FORCED_TRANSFERS -> forcedTransfers(info.get(), request.queryParameters());
                case ISSUER_RECEIPT -> issuerReceipt(info.get(), hash(request, "vault_id"),
                        hash(request, "command_id"));
                case REFUSAL_CODES -> ok(Map.of("refusals", ControlsJson.REFUSALS));
                case ISSUER_ENCODE -> issuerEncode(info.get(), body(request));
                case ISSUER_MESSAGE -> issuerMessage(info.get(), body(request));
                case ACCOUNT_KYC -> accountKyc(info.get(), accountId(request));
                case KYC_VERIFIERS -> kycVerifiers(info.get(), request.queryParameters());
                case KYC_ENTRY -> kycEntry(info.get(), accountId(request), verifier(request));
                case KYC_ENCODE -> kycEncode(info.get(), body(request));
                case KYC_MESSAGE -> kycMessage(info.get(), body(request));
                case VAULT_FROZEN -> vaultFrozen(info.get(), hash(request, "vault_id"), request.queryParameters());
                case VAULT_ISSUER_RECEIPTS -> vaultIssuerReceipts(info.get(), hash(request, "vault_id"),
                        request.queryParameters());
                default -> error(404, "UNKNOWN_ROUTE", "unknown payments route");
            };
        } catch (BadRequest invalid) {
            return error(400, invalid.code, invalid.getMessage());
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_REQUEST", invalid.getMessage());
        }
    }

    // ------------------------------------------------------------------ routes

    private DomainApiResponse info(Chain chain) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("committed", committed(chain.result()));
        out.put("intentTopic", chain.ingressTopic());
        // ADR-066 D8 item 4: on a composite chain, the payments component this API reads.
        chain.layout().componentId().ifPresent(id -> out.put("componentId", id));
        out.put("submitPath", "app-chain/chains/" + encode(chain.id()) + "/messages");
        Map<String, Object> domain = new LinkedHashMap<>();
        domain.put("tag", IntentEnvelopeV1.TAG);
        domain.put("networkMagic", chain.domain().networkMagic());
        domain.put("addressNetworkId", chain.domain().addressNetworkId());
        domain.put("chainId", chain.domain().chainId());
        domain.put("genesisId", chain.domain().genesisId().hex());
        domain.put("applicationId", chain.domain().applicationId());
        out.put("intentDomain", domain);
        out.put("domainId", chain.domainId().hex());
        out.put("profileId", chain.profileId());
        out.put("profileVersion", chain.profileVersion());
        out.put("maxIntentTtlMs", chain.info().maxIntentTtlMs());
        // ADR-066 D3 (r14): an issuer command's notAfterMs lies at most this far past the block time.
        issuerMaxTtl(chain).ifPresent(ttl -> out.put("issuerMaxTtlMs", ttl));
        out.put("actions", actions(chain).stream().sorted().toList());
        out.put("sessionActions", AssetPaymentsContract.SESSION_ACTIONS.stream().sorted().toList());
        out.put("depositObserverId", chain.info().depositObserverId());
        out.put("withdrawalsEnabled", !chain.info().payoutObserverId().isEmpty());
        out.put("minAdaPayout", chain.info().minAdaPayout().toString());
        out.put("payoutLovelaceCap", chain.info().payoutLovelaceCap().toString());
        out.put("minQueuedVaultLovelace", chain.info().minQueuedVaultLovelace().toString());
        out.put("depositDatumBounds", Map.of("maxBytes", chain.info().depositDatumBounds().maxBytes(),
                "maxDepth", chain.info().depositDatumBounds().maxDepth()));
        out.put("domainStatus", chain.info().domainStatus().map(bytes -> {
            DomainStatusV1 status = DomainStatusV1.decode(bytes);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("status", status.status().name());
            view.put("sinceHeight", status.sinceHeight());
            view.put("sinceMs", status.sinceMs());
            view.put("exitDelayMs", status.exitDelayMs());
            view.put("proof", proof(chain, AssetPaymentsContract.domainStatusKey(), bytes));
            return view;
        }).orElse(null));
        OpenState open = openState(chain);
        Map<Hash32, List<String>> readiness = readiness(chain);
        Deployment deployment = deploymentOf(chain);
        List<Object> vaults = new ArrayList<>();
        for (RegistryEntryV1 vault : chain.info().vaults()) {
            Map<String, Object> view = entryView(chain, vault);
            // ADR-072 D6: until a dedicated vault is ready, its address and script hash are not offered (its registry
            // record, which carries them, neither), deposits are off and the unmet gates say why.
            List<String> unmet = readiness.getOrDefault(vault.vaultId(), List.of());
            boolean ready = unmet.isEmpty();
            if (readiness.containsKey(vault.vaultId())) {
                view.put("ready", ready);
                if (!ready) view.put("unmet", unmet);
            }
            if (ready) {
                view.put("address", vault.vaultAddress());
                view.put("scriptHash", HEX.formatHex(vault.scriptHash()));
            }
            view.put("activeFromSlot", vault.activeFromSlot());
            view.put("addedAtHeight", vault.addedAtHeight());
            // ADR-072 D8, I73: a gateway vault is offered for deposits only once this node has verified reference
            // outpoints, a node-local rule on top of the ledger's readiness.
            boolean offered = !readiness.containsKey(vault.vaultId()) || deployment.unverified().isEmpty();
            view.put("depositsEnabled", ready && offered && vault.status().depositsEnabled());
            // ADR-066 D9: a controlled asset's current controls, next to its ISSUER_CONTROLLED label.
            Map<String, Object> current = vault.controls().isPresent() ? currentControls(chain, vault.vaultId())
                    : null;
            // ADR-066 D5a (K7): transfers run only while neither the members' status nor the issuer pauses them.
            view.put("transfersEnabled", Availability.transfersEnabled(vault, current != null
                    && Boolean.TRUE.equals(current.get("issuerPaused"))));
            if (ready) {
                view.put("proof", proof(chain, AssetPaymentsContract.registryKey(vault.vaultId()), vault.encode()));
            }
            if (isLane(chain, vault)) view.putAll(open.laneView(vault.vaultId()));
            if (current != null) view.put("controls", current);
            vaults.add(view);
        }
        out.put("vaults", vaults);
        out.put("gateway", gatewayView(readiness, deployment));
        out.put("openVault", open.view());
        out.put("exitMode", open.exitModeView());
        out.put("trust", trust(chain));
        return ok(out);
    }

    /**
     * D18 (ADR-059 D8g §9, r28): the trust label and its data-availability field: the mode, what it guarantees without
     * operators, the genesis settings behind it, and the notices this node's own publication targets add.
     */
    private Map<String, Object> trust(Chain chain) {
        PaymentsViewQueries.DataAvailabilityView da = PaymentsViewQueries.DataAvailabilityView.decode(
                at(chain, PaymentsViewQueries.DATA_AVAILABILITY, new byte[0]).payload());
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("mode", da.mode());
        field.put("label", da.label());
        field.put("meaning", DataAvailability.Mode.of(da.mode()).meaning());
        // D7: the committed view is genesis-derived; what this node's own stores add is node-local, including the
        // publication worker's backfill state (an independent store lagging reduces the guarantee, G12).
        boolean lagging = context.queryService().anchorPublicationStatus(chain.id())
                .map(AnchorPublicationStatus::independentStoreLagging).orElse(false);
        field.put("notices", DataAvailability.notices(DataAvailability.Mode.of(da.mode()),
                context.queryService().anchorPublication(chain.id()), lagging));
        field.put("checkpointIntervalBlocks", da.checkpointIntervalBlocks());
        Map<String, Object> trust = new LinkedHashMap<>();
        trust.put("label", TRUST_LABEL);
        trust.put("dataAvailability", field);
        return trust;
    }

    /** The reference profile's trust label (D18). */
    static final String TRUST_LABEL = PaymentsRecords.TrustLabel.FEDERATED_COSIGNED_WITH_ESCAPE_HATCH.name();

    private DomainApiResponse account(Chain chain, byte[] accountId) {
        // Read at INFO's committed point, so every balance's vault or lane is one INFO lists.
        AppQueryResult result = at(chain, PaymentsViewQueries.ACCOUNT, accountId);
        PaymentsViewQueries.Account view = PaymentsViewQueries.Account.decode(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("accountId", HEX.formatHex(accountId));
        out.put("committed", committed(result));
        out.put("registered", view.record().isPresent());
        byte[] accountKey = AssetPaymentsContract.accountKey(accountId);
        view.record().ifPresent(bytes -> {
            AccountRecordV1 record = AccountRecordV1.decode(bytes);
            out.put("owner", Map.of("credentialKind", CardanoCredential.Kind.values()[record.credentialKind()].name(),
                    "keyHash", HEX.formatHex(record.keyHash())));
            out.put("createdHeight", record.createdHeight());
            out.put("rotations", record.rotations());
            out.put("grantCount", record.grants().size());
        });
        out.put("proof", proof(result, chain, accountKey, view.record().orElse(null)));
        Reserved reserved = reserved(chain, accountId);
        AssetAccounts keys = keys();
        List<Object> balances = new ArrayList<>();
        for (PaymentsViewQueries.Leaf leaf : view.leaves()) {
            // Read at INFO's point, an unknown vault means the views disagree: after the last attempt, an error.
            RegistryEntryV1 vault = chain.vault(leaf.vaultId()).orElseThrow(() -> new Moved(
                    "the account view names vault " + leaf.vaultId().hex() + ", which INFO does not list"));
            Optional<ExitLeafV1> exit = leaf.exitLeaf().map(ExitLeafV1::decode);
            Map<String, Object> balance = entryView(chain, vault);
            balance.put("available", exit.map(ExitLeafV1::amount).orElse(BigInteger.ZERO).toString());
            balance.put("minAdaCredit", exit.map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO).toString());
            balance.put("reserved", reserved.amount(leaf.vaultId()).toString());
            balance.put("reservedMinAda", reserved.lovelace(leaf.vaultId()).toString());
            balance.put("proof", proof(result, chain, keys.exitLeafKey(leaf.vaultId(), accountId),
                    leaf.exitLeaf().orElse(null)));
            balances.add(balance);
        }
        out.put("balances", balances);
        out.put("reservedFrom", Map.of("committedHeight", reserved.height(), "complete", reserved.complete(),
                "claimsScanned", reserved.scanned()));
        out.put("held", held(chain, accountId));
        return ok(out);
    }

    /**
     * ADR-065 D7, D13: the account's held index, {@code ap/held/<AccountId>}, each entry with its deposit record and
     * the ledger's verdict on the owner's {@code CLAIM_DEPOSIT} and {@code RELEASE_DEPOSIT} now, all read from one
     * committed snapshot (its point is {@code committed}). The index keeps at most
     * {@link AssetPaymentsContract#MAX_HELD} entries; a later held deposit is found by outpoint through the deposit
     * route.
     */
    private Map<String, Object> held(Chain chain, byte[] accountId) {
        AppQueryResult result = at(chain, OpenVaultViews.HELD_ACTIONS, accountId);
        OpenVaultViews.HeldActions held = OpenVaultViews.HeldActions.decode(result.payload());
        List<PaymentsRecords.HeldEntry> index = held.held().map(PaymentsRecords::decodeHeld).orElse(List.of());
        OpenState open = index.isEmpty() ? null : openState(chain);
        List<Object> views = new ArrayList<>();
        for (int i = 0; i < index.size(); i++) {
            PaymentsRecords.HeldEntry entry = index.get(i);
            OpenVaultViews.DepositActions actions = held.entries().get(i);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("depositId", entry.depositId().hex());
            view.put("laneId", entry.laneId().hex());
            view.put("asset", assetView(entry.asset()));
            Optional<RegistryEntryV1> lane = chain.vault(entry.laneId()).filter(found -> isLane(chain, found));
            view.put("listed", lane.isPresent());
            view.put("lane", lane.map(found -> {
                Map<String, Object> laneView = entryView(chain, found);
                laneView.putAll(open.laneView(found.vaultId()));
                return (Object) laneView;
            }).orElse(null));
            putActions(chain, result, view, actions);
            view.put("recovery", recovery(chain, open, actions.record().map(DepositRecordV1::decode), entry.laneId(),
                    Optional.of(entry.asset()), Optional.of(actions.claim()), Optional.of(actions.release())));
            views.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("committed", committed(result));
        out.put("entries", views);
        out.put("count", index.size());
        out.put("max", AssetPaymentsContract.MAX_HELD);
        out.put("full", index.size() >= AssetPaymentsContract.MAX_HELD);
        out.put("note", "the index lists at most " + AssetPaymentsContract.MAX_HELD + " held deposits; a later one is "
                + "still recorded and claimable, and is read by outpoint at vaults/{laneId}/deposits/{tx}/{index}");
        out.put("proof", proof(result, chain, AssetPaymentsContract.heldKey(accountId), held.held().orElse(null)));
        return out;
    }

    /** A record, its proof and the ledger's claim and release verdicts, from one deposit-actions read. */
    private void putActions(Chain chain, AppQueryResult result, Map<String, Object> view,
                            OpenVaultViews.DepositActions actions) {
        Optional<DepositRecordV1> record = actions.record().map(DepositRecordV1::decode);
        view.put("deposit", record.map(AssetPaymentsDomainApi::recordView).orElse(null));
        view.put("proof", proof(result, chain, depositKey(chain, actions.depositId()),
                actions.record().orElse(null)));
        view.put("claim", actionView(actions.claim()));
        view.put("release", actionView(actions.release()));
    }

    private static Map<String, Object> actionView(String refusal) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("possible", refusal.isEmpty());
        view.put("blockedBy", refusal.isEmpty() ? List.of() : List.of(refusal));
        return view;
    }

    private DomainApiResponse sessions(Chain chain, byte[] accountId) {
        AppQueryResult result = query(chain, PaymentsViewQueries.ACCOUNT, accountId);
        PaymentsViewQueries.Account view = PaymentsViewQueries.Account.decode(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("accountId", HEX.formatHex(accountId));
        out.put("committed", committed(result));
        out.put("registered", view.record().isPresent());
        List<Object> grants = new ArrayList<>();
        for (PaymentsViewQueries.Grant entry : view.grants()) {
            SessionGrantV1 grant = entry.grant();
            Map<String, Object> grantView = new LinkedHashMap<>();
            grantView.put("grantId", grant.grantId().hex());
            grantView.put("sessionKey", HEX.formatHex(grant.sessionKey()));
            grantView.put("actions", grant.actions());
            grantView.put("notAfterMs", grant.notAfterMs());
            List<Object> limits = new ArrayList<>();
            for (SessionGrantV1.Limit limit : grant.limits()) {
                BigInteger used = entry.usage().stream().filter(usage -> usage.vaultId().equals(limit.vaultId()))
                        .map(PaymentsViewQueries.Usage::used).findFirst().orElse(BigInteger.ZERO);
                Map<String, Object> limitView = new LinkedHashMap<>();
                limitView.put("vaultId", limit.vaultId().hex());
                chain.vault(limit.vaultId()).ifPresent(vault -> limitView.put("asset", assetView(vault.asset())));
                limitView.put("perPayment", limit.perPayment().toString());
                limitView.put("cumulative", limit.cumulative().toString());
                limitView.put("used", used.toString());
                limitView.put("remaining", limit.cumulative().subtract(used).max(BigInteger.ZERO).toString());
                limits.add(limitView);
            }
            grantView.put("limits", limits);
            grantView.put("recipients", grant.recipients().stream().map(HEX::formatHex).toList());
            grantView.put("proof", proof(result, chain, AssetPaymentsContract.grantKey(grant.grantId()),
                    entry.encoded()));
            grants.add(grantView);
        }
        out.put("grants", grants);
        return ok(out);
    }

    private DomainApiResponse withdrawals(Chain chain, byte[] accountId, Map<String, List<String>> query) {
        long before = longParameter(query, "before", 0, Long.MAX_VALUE);
        int limit = (int) longParameter(query, "limit", 20, PaymentsViewQueries.MAX_CLAIMS_PER_PAGE);
        if (limit < 1) throw new BadRequest("INVALID_LIMIT", "limit is 1..64");
        AppQueryResult result = query(chain, PaymentsViewQueries.CLAIMS_OF,
                PaymentsViewQueries.claimsOfRequest(accountId, before, limit));
        PaymentsViewQueries.ClaimsPage page = PaymentsViewQueries.ClaimsPage.decode(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("accountId", HEX.formatHex(accountId));
        out.put("committed", committed(result));
        List<Object> claims = new ArrayList<>();
        for (PaymentsViewQueries.Claim claim : page.claims()) claims.add(claimView(chain, result, claim));
        out.put("withdrawals", claims);
        out.put("nextBefore", page.nextBefore() == 0 ? null : page.nextBefore());
        out.put("claimsScanned", page.scanned());
        return ok(out);
    }

    private DomainApiResponse address(Chain chain, String addressHex) {
        byte[] raw;
        try {
            raw = PaymentsIntentJson.parseHex(addressHex, PaymentsIntentJson.ANY);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest("INVALID_ADDRESS", "address must be the raw address bytes in hex");
        }
        CardanoCredential credential;
        try {
            credential = CardanoCredential.fromAddress(raw);
        } catch (IllegalArgumentException unsupported) {
            return error(422, "UNSUPPORTED_ADDRESS", "this address has no key credential a CIP-30 wallet signs with: "
                    + unsupported.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("addressHex", HEX.formatHex(raw));
        out.put("credentialKind", credential.kind().name());
        out.put("keyHash", HEX.formatHex(credential.keyHash()));
        out.put("addressNetworkId", credential.addressNetworkId());
        out.put("networkMatches", credential.addressNetworkId() == chain.domain().addressNetworkId());
        out.put("accountId", HEX.formatHex(WalletAuthorizer.accountId(credential)));
        return ok(out);
    }

    /**
     * ADR-059 D14 (r28): an intent's receipt, the one entry point for receipts (the ledger's state holds none). It is
     * an outcome record found through the node's outcome index (source: the ledger's machine id, or its component id
     * on a composite chain), with its composed proof:
     *
     * <ul>
     *   <li>by default against the latest L1-anchored root, with the anchor reference ({@code root.kind=anchored});
     *       when the chain has no anchor yet, the receipt is newer than the latest anchor, or this node no longer
     *       holds the anchor's root version, against the committed root of this response, labelled
     *       {@code committed, not anchored};</li>
     *   <li>no index row: {@code found=false}, {@code status=NOT_INDEXED}, which is not an authenticated absence
     *       (outcome roots cannot prove that a receipt never existed), and whether the intent's replay-window marker
     *       is still in state ({@code used}, ADR-071 D6), read at the same committed point; the sweep removes it
     *       once the intent has expired, so {@code false} does not mean the intent was never decided;</li>
     *   <li>410 {@code STATE_PRUNED} when the root's proofs were pruned here, 410 {@code PRUNED} when the receipt
     *       is older than this node's {@code prune-history} window (ADR-071 D9), 409 {@code NO_ROOT} when this
     *       node has no block at the root;</li>
     *   <li>a block entry whose side-store rows are missing, or a record that is not this intent's receipt: the
     *       {@code INTEGRITY} failure, which the host maps to 500.</li>
     * </ul>
     */
    private DomainApiResponse receipt(Chain chain, Hash32 intentId, Map<String, List<String>> query) {
        Optional<String> height = single(query, "height");
        Optional<String> ordinal = single(query, "ordinal");
        if (height.isPresent() != ordinal.isPresent()) {
            throw new BadRequest("INVALID_RECORD_POSITION", "height and ordinal go together");
        }
        OptionalLong recordHeight = height.map(value -> OptionalLong.of(parseLong(value, "height", 1,
                Long.MAX_VALUE))).orElse(OptionalLong.empty());
        OptionalInt recordOrdinal = ordinal.map(value -> OptionalInt.of((int) parseLong(value, "ordinal", 0,
                OutcomeKeys.MAX_OUTCOMES_PER_BLOCK - 1))).orElse(OptionalInt.empty());
        String source = receiptSource(chain);
        long committed = chain.result().committedHeight();
        // P3-2: the latest anchored root by default, never one past this response's committed point.
        Optional<AppAnchorCommitment> anchor = context.queryService().latestAnchor(chain.id())
                .filter(found -> found.anchoredHeight() >= 1 && found.anchoredHeight() <= committed);
        OutcomeProofLookup lookup = lookup(chain, source, intentId, recordHeight, recordOrdinal,
                anchor.map(AppAnchorCommitment::anchoredHeight).orElse(committed));
        if (anchor.isPresent() && (lookup.status() == OutcomeProofLookup.Status.NOT_IN_ROOT
                || lookup.status() == OutcomeProofLookup.Status.STATE_PRUNED)) {
            // Newer than the latest anchor, or the anchor's root version is not held on this node: prove it under
            // this response's committed root instead, labelled so.
            if (lookup.status() == OutcomeProofLookup.Status.STATE_PRUNED) {
                LOG.debug("Receipt {} on chain '{}': the latest anchor's root at height {} is not held here; proved "
                        + "under the committed root", intentId.hex(), chain.id(), anchor.get().anchoredHeight());
            }
            anchor = Optional.empty();
            lookup = lookup(chain, source, intentId, recordHeight, recordOrdinal, committed);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("intentId", intentId.hex());
        out.put("source", source);
        out.put("status", lookup.status().name());
        out.put("found", lookup.status() == OutcomeProofLookup.Status.AVAILABLE);
        out.put("proofPath", receiptProofPath(chain, source, intentId, recordHeight, recordOrdinal));
        Optional<AppAnchorCommitment> root = anchor;
        return switch (lookup.status()) {
            case AVAILABLE -> available(chain, intentId, source, lookup.proof(), root, out);
            case NOT_INDEXED -> {
                // D8: the marker is read at this response's committed point; a later block re-reads the route.
                AppQueryResult used = at(chain, PaymentsViewQueries.INTENT_USED, intentId.bytes());
                out.put("committed", committed(used));
                out.put("used", PaymentsViewQueries.decodeSingle(used.payload()).isPresent());
                out.put("message", "no receipt of this intent is indexed on this node; this is not an authenticated"
                        + " absence");
                yield ok(out);
            }
            case STATE_PRUNED -> error(410, "STATE_PRUNED", "the proofs of the requested root were pruned on this"
                    + " node");
            case PRUNED -> error(410, "PRUNED", "this node's storage tier dropped receipts older than its window;"
                    + " ask an archive or a full node");
            case NOT_IN_ROOT -> error(409, "NOT_IN_ROOT", "the requested root precedes this receipt");
            case NO_ROOT -> error(409, "NO_ROOT", "this node has no committed block at the requested root");
        };
    }

    private OutcomeProofLookup lookup(Chain chain, String source, Hash32 intentId, OptionalLong recordHeight,
                                      OptionalInt ordinal, long rootHeight) {
        try {
            return context.queryService().outcomeProof(chain.id(), source, intentId.bytes(), recordHeight, ordinal,
                    OptionalLong.of(rootHeight));
        } catch (IllegalStateException integrity) {
            throw integrity(integrity.getMessage(), integrity);
        }
    }

    private DomainApiResponse available(Chain chain, Hash32 intentId, String source, OutcomeProof proof,
                                        Optional<AppAnchorCommitment> anchor, Map<String, Object> out) {
        OutcomeRecordV1 record;
        ReceiptV1 receipt;
        try {
            record = OutcomeRecordV1.decode(proof.record());
            receipt = ReceiptV1.decode(record.body());
        } catch (RuntimeException malformed) {
            throw integrity("the indexed record is not a receipt: " + malformed.getMessage(), malformed);
        }
        if (!record.source().equals(source) || !Arrays.equals(record.lookupKey(), intentId.bytes())
                || !receipt.intentId().equals(intentId)) {
            throw integrity("the indexed record is not this intent's receipt", null);
        }
        if (anchor.isPresent() && !Arrays.equals(proof.stateRoot(), anchor.get().stateRoot())) {
            // Fable N-1: never label a proof "anchored" under a root other than the chosen anchor's.
            throw integrity("the proof's root differs from the chosen anchor's state root", null);
        }
        out.put("committed", Map.of("height", proof.stateHeight(), "stateRoot", HEX.formatHex(proof.stateRoot())));
        Map<String, Object> rootView = new LinkedHashMap<>();
        rootView.put("kind", anchor.isPresent() ? "anchored" : "committed");
        rootView.put("label", anchor.isPresent() ? "anchored on L1" : "committed, not anchored");
        rootView.put("height", proof.stateHeight());
        rootView.put("stateRoot", HEX.formatHex(proof.stateRoot()));
        anchor.ifPresent(found -> {
            Map<String, Object> reference = new LinkedHashMap<>();
            reference.put("anchoredHeight", found.anchoredHeight());
            reference.put("transactionHash", found.transactionHash());
            reference.put("l1Slot", found.l1Slot());
            reference.put("stateRoot", HEX.formatHex(found.stateRoot()));
            rootView.put("anchor", reference);
        });
        out.put("root", rootView);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("accountId", HEX.formatHex(receipt.accountId()));
        view.put("action", receipt.action());
        view.put("asset", receipt.asset().map(AssetPaymentsDomainApi::assetView).orElse(null));
        view.put("amount", receipt.amount().toString());
        view.put("outcome", receipt.outcome().name());
        view.put("reason", receipt.reason());
        view.put("height", receipt.height());
        out.put("receipt", view);
        out.put("proof", outcomeProofView(proof, record));
        if (AssetPaymentsContract.REQUEST_WITHDRAWAL.equals(receipt.action())
                && receipt.outcome() == PaymentsRecords.Outcome.ACCEPTED) {
            out.put("withdrawals", claimOf(chain, intentId));
        }
        return ok(out);
    }

    /** A node integrity fault: typed, so the host answers 500 {@code INTEGRITY} (DomainApiResponse refuses 500). */
    private static DomainApiException integrity(String message, Throwable cause) {
        return new DomainApiException(DomainApiException.Code.INTEGRITY,
                message == null ? "outcome integrity failure" : message, cause);
    }

    /** The receipts' outcome source on this chain: the ledger's machine id, or its component id (ADR-066 D8). */
    static String receiptSource(Chain chain) {
        return chain.layout().componentId().orElse(AssetPaymentsContract.STATE_MACHINE_ID);
    }

    /** The framework route that proves a receipt under the latest L1-anchored root (ADR-059 D14). */
    private static String receiptProofPath(Chain chain, String source, Hash32 intentId, OptionalLong recordHeight,
                                           OptionalInt ordinal) {
        String path = "app-chain/chains/" + encode(chain.id()) + "/outcomes/" + encode(source) + "/" + intentId.hex()
                + "/proof?anchored=true";
        if (recordHeight.isPresent()) {
            path += "&recordHeight=" + recordHeight.getAsLong() + "&ordinal=" + ordinal.getAsInt();
        }
        return path;
    }

    /** The outcome-proof contract's fields (ADR-059 D14), as the framework route names them. */
    private static Map<String, Object> outcomeProofView(OutcomeProof proof, OutcomeRecordV1 record) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("height", record.height());
        view.put("ordinal", record.ordinal());
        view.put("recordCborHex", HEX.formatHex(proof.record()));
        view.put("count", proof.count());
        List<Map<String, String>> path = new ArrayList<>(proof.merklePath().size());
        for (var step : proof.merklePath()) {
            path.add(Map.of("side", step.side().name(), "siblingHashHex", HEX.formatHex(step.siblingHash())));
        }
        view.put("merklePath", path);
        view.put("blockEntryCborHex", HEX.formatHex(proof.entryValue()));
        view.put("stateHeight", proof.stateHeight());
        view.put("stateRootHex", HEX.formatHex(proof.stateRoot()));
        view.put("stateProofWireHex", HEX.formatHex(proof.stateProofWire()));
        return view;
    }

    private DomainApiResponse withdrawal(Chain chain, Hash32 claimId) {
        AppQueryResult result = query(chain, PaymentsViewQueries.CLAIM, claimId.bytes());
        Optional<PaymentsViewQueries.Claim> claim = PaymentsViewQueries.Claim.decodeSingle(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("claimId", claimId.hex());
        out.put("committed", committed(result));
        out.put("found", claim.isPresent());
        claim.ifPresent(value -> out.put("withdrawal", claimView(chain, result, value)));
        return ok(out);
    }

    /**
     * ADR-059 D8g R3: the {@code forced/<requestId>} record of a forced-withdrawal request, with the key's proof
     * path: an inclusion proof once it is recorded (what the requester's burn needs, R2), an absence proof before it
     * is recorded or after its burn pruned it (what trigger (b) needs past the deadline).
     */
    private DomainApiResponse forced(Chain chain, Hash32 requestId) {
        AppQueryResult result = query(chain, PaymentsViewQueries.FORCED, requestId.bytes());
        Optional<byte[]> bytes = PaymentsViewQueries.decodeSingle(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("requestId", requestId.hex());
        out.put("committed", committed(result));
        out.put("found", bytes.isPresent());
        out.put("proof", proof(result, chain, AssetPaymentsContract.forcedKey(requestId), bytes.orElse(null)));
        if (bytes.isEmpty()) return ok(out);
        PaymentsRecords.ForcedRecordV1 record = PaymentsRecords.ForcedRecordV1.decode(bytes.get());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("outcome", record.outcome().name());
        view.put("reason", record.reason().name());
        view.put("claimId", record.outcome() == PaymentsRecords.ForcedOutcome.RESERVED
                ? record.id().map(Hash32::hex).orElse(null) : null);
        view.put("depositId", record.outcome() == PaymentsRecords.ForcedOutcome.RELEASED
                ? record.id().map(Hash32::hex).orElse(null) : null);
        view.put("height", record.height());
        out.put("record", view);
        return ok(out);
    }

    private DomainApiResponse depositInstructions(Chain chain, Hash32 vaultId, Map<String, List<String>> query) {
        RegistryEntryV1 vault = chain.vault(vaultId).orElse(null);
        if (vault == null) return error(404, "UNKNOWN_VAULT", "no vault with this id is registered");
        return instructions(chain, new Target(vault, isLane(chain, vault) ? LANE : DEDICATED, null), query);
    }

    /**
     * ADR-065 D13: deposit instructions for any asset ({@code unit} is {@code lovelace} or the policy id and asset
     * name in hex). An asset with a dedicated vault is sent to that vault; a listed lane's token, and an unlisted
     * token, to the open vault's address, with the warning that an unlisted (or not yet creditable) token is held
     * until it can be claimed, and can be released for refund instead.
     */
    private DomainApiResponse assetDepositInstructions(Chain chain, AssetId asset, Map<String, List<String>> query) {
        Target target = target(chain, asset);
        if (target.failure() != null) return target.failure();
        return instructions(chain, target, query);
    }

    private DomainApiResponse instructions(Chain chain, Target target, Map<String, List<String>> query) {
        RegistryEntryV1 vault = target.entry();
        DomainApiResponse programmable = programmableVault(vault);
        if (programmable != null) return programmable;
        byte[] depositor = PaymentsIntentJson.address(single(query, "address")
                .orElseThrow(() -> new BadRequest("ADDRESS_REQUIRED", "address (the depositing wallet) is required")));
        Beneficiary beneficiary = beneficiary(chain, depositor, single(query, "account"));
        if (beneficiary.failure() != null) return beneficiary.failure();
        // No amount yet: probe the headroom with the smallest credit, and promise credit only "if the amount fits".
        Outcome outcome = outcome(chain, target, beneficiary.datum().beneficiaryAccount(), BigInteger.ONE,
                target.entry().asset().isAda() ? BigInteger.ZERO : BigInteger.ONE, false);
        DomainApiResponse refused = depositRefusal(chain, target, outcome, depositor, tipSlot());
        if (refused != null) return refused;
        Map<String, Object> out = targetView(chain, target);
        out.put("chainId", chain.id());
        out.put("committed", committed(chain.result()));
        out.put("vaultAddress", vault.vaultAddress());
        out.put("beneficiaryAccount", HEX.formatHex(beneficiary.datum().beneficiaryAccount()));
        out.put("refundAddress", HEX.formatHex(beneficiary.datum().refundAddress()));
        out.put("refundKeyHash", HEX.formatHex(beneficiary.datum().refundKeyHash()));
        out.put("datumHex", HEX.formatHex(beneficiary.datum().encode()));
        out.put("depositIdRule", "GatewayIds.depositId(vaultId, txId, outputIndex)");
        List<String> rules = new ArrayList<>();
        rules.add("one output at vaultAddress with this exact inline datum");
        if (target.resolution().equals(DEDICATED)) {
            rules.add(vault.asset().isAda() ? "lovelace only; the whole output is credited if it fits the account's "
                    + "balance limits (the builder checks the exact amount)"
                    : "the vault's token and lovelace only; credited if the amount fits the account's balance limits "
                    + "(the builder checks the exact amount): the lovelace becomes your min-ADA credit (D11)");
        } else {
            rules.add("this one token and lovelace only. A second token makes the output MIXED_ASSETS and lovelace "
                    + "alone NOT_A_TOKEN: both are never credited, only released");
            rules.add(outcome.held() ? "held: once you claim it, the token and the output's lovelace (as min-ADA "
                    + "credit) are credited; or release it for a refund"
                    : "credited if the amount fits the account's balance limits (the builder checks the exact amount): "
                    + "the lovelace becomes your min-ADA credit (D11)");
        }
        rules.add("recorded after the chain's L1 stability depth and the next app-chain block");
        out.put("rules", rules);
        out.putAll(outcomeView(chain, target, outcome));
        return ok(out);
    }

    /**
     * ADR-065 D7: what the ledger would record for this deposit now, from one committed read of its own checks:
     * credited, held ({@code PENDING_LISTING}: an unlisted token, or a listed lane not yet funded, bootstrapped or
     * anchored, so claimable later), or never credited (only releasable or sweepable: deposits paused, the credit
     * checks refuse, or a token of a CIP-113 policy that can never be listed).
     */
    private record Outcome(String kind, List<String> codes) {
        /** Credited at admission: judged with the exact amounts (the builder). */
        static final String CREDITED = "CREDITED";
        /** Credited at admission if the amount fits the balance limits: judged without amounts (the instructions). */
        static final String CREDITED_IF_FITS = "CREDITED_IF_FITS";
        static final String HELD = "HELD";
        static final String NEVER_CREDITED = "NEVER_CREDITED";

        boolean held() {
            return kind.equals(HELD);
        }
    }

    /** D6 gates whose deposit is held as PENDING_LISTING (D7) and can still become creditable. */
    private static final Set<String> HOLDING_GATES = Set.of("LANE_NOT_LISTED", "LANE_NOT_FUNDED", "NOT_BOOTSTRAPPED",
            "NOT_ANCHORED", "THREAD_NOT_PLACED");

    /**
     * What the ledger would record for a deposit of {@code amount} and {@code lovelace} now ({@code exact}: those
     * are the deposit's own amounts; otherwise the smallest credit, probing the headroom). An unlisted token that can
     * never be listed (a CIP-113 policy, or no lane left under {@code max-lanes}) is held at admission but could only
     * ever be released, so it counts as never credited; so does a deposit whose credit the credit checks refuse.
     */
    private Outcome outcome(Chain chain, Target target, byte[] beneficiary, BigInteger amount, BigInteger lovelace,
                            boolean exact) {
        AppQueryResult result = at(chain, OpenVaultViews.CREDIT_PROBE, OpenVaultViews.probeRequest(
                target.entry().vaultId(), beneficiary, amount, lovelace));
        List<String> codes = new ArrayList<>(OpenVaultViews.decodeCodes(result.payload()));
        if (target.resolution().equals(UNLISTED)) {
            if (cip113Policy(chain, target.entry().asset())) codes.add("CIP113_POLICY");
            if (lanesFull(chain)) codes.add("LANES_FULL");
        }
        if (codes.isEmpty()) return new Outcome(exact ? Outcome.CREDITED : Outcome.CREDITED_IF_FITS, codes);
        boolean never = codes.stream().anyMatch(code -> !HOLDING_GATES.contains(code))
                || target.resolution().equals(DEDICATED);
        return never ? new Outcome(Outcome.NEVER_CREDITED, List.copyOf(codes)) : new Outcome(Outcome.HELD, codes);
    }

    /** ADR-065 D6 condition 4: every lane under {@code max-lanes} is taken, so no further token can be listed. */
    private static boolean lanesFull(Chain chain) {
        return chain.info().openVault().map(open -> chain.info().vaults().stream()
                .filter(entry -> isLane(chain, entry)).count() >= open.maxLanes()).orElse(false);
    }

    /** ADR-065 D6 condition 5: a token under a CIP-113 asset's policy can never be listed as a lane. */
    private static boolean cip113Policy(Chain chain, AssetId asset) {
        return chain.info().vaults().stream().anyMatch(vault -> vault.custody().isPresent()
                && Arrays.equals(vault.asset().policyId(), asset.policyId()));
    }

    /**
     * The freeze, pause, never-credited and activation refusals shared by the instructions and the builder, each
     * naming its target ({@code vaultId}) and the committed point it was judged at, so a client can tell that the
     * refusal answers its request at the point it shows.
     */
    private DomainApiResponse depositRefusal(Chain chain, Target target, Outcome outcome, byte[] depositor,
                                             OptionalLong tip) {
        Map<String, Object> body = refusalBody(chain, target, outcome, depositor, tip);
        if (body == null) return null;
        int status = (int) body.remove("status");
        body.put("vaultId", target.entry().vaultId().hex());
        body.put("committed", committed(chain.result()));
        return respond(status, body);
    }

    private Map<String, Object> refusalBody(Chain chain, Target target, Outcome outcome, byte[] depositor,
                                            OptionalLong tip) {
        RegistryEntryV1 vault = target.entry();
        if (outcome.codes().contains("EXIT_MODE")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "EXIT_MODE");
            body.put("message", "the ledger has recorded exit mode: it credits no deposit now, and an output sent "
                    + "now is in no frozen root, so it could only be refunded with RefundAbsent to a payable refund "
                    + "address");
            body.put("recovery", recovery(chain, openState(chain), Optional.empty(), vault.vaultId(),
                    Optional.of(vault.asset()), Optional.empty(), Optional.empty()));
            body.put("status", 409);
            return body;
        }
        if (!vault.status().depositsEnabled() || outcome.codes().contains("DEPOSITS_PAUSED")) {
            return errorBody(409, "DEPOSITS_PAUSED", "this vault does not credit deposits now");
        }
        if (outcome.kind().equals(Outcome.NEVER_CREDITED)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "NEVER_CREDITED");
            body.put("message", "the ledger would never credit this deposit (" + String.join(", ", outcome.codes())
                    + "): " + (target.resolution().equals(DEDICATED)
                    ? "a dedicated vault would record it uncredited, and such a record never changes: it leaves only "
                    + "through a governed sweep"
                    : "at best it is held and can only be released for a refund, never claimed, on this chain")
                    + "; so this API does not build it");
            body.put("blockedBy", outcome.codes());
            body.put("status", 409);
            return body;
        }
        Map<String, Object> inactive = notActive(vault, tip);
        if (inactive != null) return inactive;
        // ADR-065 D7: an open-vault deposit whose refund address the vault cannot pay is DATUM_MALFORMED.
        if (!target.resolution().equals(DEDICATED) && !CardanoAddresses.payableRefundAddress(depositor,
                chain.domain().addressNetworkId(), vault.scriptHash())) {
            return errorBody(422, "UNPAYABLE_REFUND_ADDRESS", "the open vault cannot refund to this address; deposit "
                    + "from a payment address of this network (a deposit with it would be recorded DATUM_MALFORMED)");
        }
        return null;
    }

    /**
     * ADR-065 D7: the outcome, whether the deposit is held, and what the depositor must know: a held deposit is claimed
     * later or released, and an asset with a dedicated vault must never be sent to the open vault.
     */
    private Map<String, Object> outcomeView(Chain chain, Target target, Outcome outcome) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resolution", target.resolution());
        out.put("outcome", outcome.kind());
        out.put("held", outcome.held());
        out.put("heldBy", outcome.held() ? outcome.codes() : List.of());
        List<String> warnings = new ArrayList<>();
        String release = "You can instead release it with RELEASE_DEPOSIT (one signed message) and then refund it on "
                + "Cardano: a RefundReleased transaction signed by your refund key, once an anchor covers the release.";
        if (target.resolution().equals(UNLISTED)) {
            warnings.add("HELD_UNTIL_LISTED: this token is not listed on this ledger. A deposit to the open vault "
                    + "is recorded UNCREDITED(PENDING_LISTING) and held: it is credited only after governance "
                    + "lists the token and its lane is funded, when you claim it with CLAIM_DEPOSIT. " + release);
        } else if (outcome.held()) {
            warnings.add("HELD_UNTIL_CREDITABLE: this lane is listed but not creditable yet (" + String.join(", ",
                    outcome.codes()) + "). A deposit now is held as UNCREDITED(PENDING_LISTING); claim it with "
                    + "CLAIM_DEPOSIT once the lane is creditable. " + release);
        }
        if (target.resolution().equals(LANE)) out.putAll(openState(chain).laneView(target.entry().vaultId()));
        if (target.resolution().equals(DEDICATED) && chain.info().openVault().isPresent()
                && !target.entry().asset().isAda()) {
            warnings.add("DEDICATED_VAULT: send this asset to its dedicated vault's address only. Sent to the open "
                    + "vault it is recorded UNCREDITED(DEDICATED_ASSET): never credited, only released.");
        }
        out.put("warnings", warnings);
        return out;
    }

    private DomainApiResponse deposit(Chain chain, DomainApiRequest request) {
        Hash32 vaultId = hash(request, "vault_id");
        Hash32 txId = hash(request, "tx_id");
        long index = parseLong(request.pathParameters().get("output_index"), "output_index", 0, 65_535);
        // ADR-065 D7: a held deposit of an unlisted lane, or an open-vault output under OpenVaultId, has a record under
        // an id that is no registry entry; derive the DepositId and read the record before refusing the scope. The
        // record and the ledger's verdicts come from one snapshot at the chain's INFO point.
        Hash32 depositId = GatewayIds.depositId(vaultId, txId, index);
        AppQueryResult result = at(chain, OpenVaultViews.DEPOSIT_ACTIONS,
                OpenVaultViews.depositActionsRequest(depositId, Optional.empty()));
        OpenVaultViews.DepositActions actions = OpenVaultViews.DepositActions.decode(result.payload());
        Optional<DepositRecordV1> record = actions.record().map(DepositRecordV1::decode);
        if (record.isEmpty() && chain.vault(vaultId).isEmpty()) {
            // The miss names what was looked up, so a client can bind it to its request.
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "UNKNOWN_VAULT");
            body.put("message", "no vault with this id is registered and no deposit is recorded under it");
            body.put("scope", Map.of("vaultId", vaultId.hex()));
            body.put("depositId", depositId.hex());
            body.put("committed", committed(result));
            return respond(404, body);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("depositId", depositId.hex());
        out.put("committed", committed(result));
        out.put("found", record.isPresent());
        out.put("proof", proof(result, chain, depositKey(chain, depositId),
                record.map(DepositRecordV1::encode).orElse(null)));
        out.put("scope", scopeView(chain, vaultId));
        record.ifPresent(value -> {
            out.put("deposit", recordView(value));
            // ADR-065 D8, D9: what the beneficiary's owner could do with this record now (the ledger's verdict).
            if (!isDedicated(chain, value.vaultId())) {
                out.put("claim", actionView(actions.claim()));
                out.put("release", actionView(actions.release()));
            }
        });
        // ADR-065 D9, D16: what its owner can do now, from the freeze read at this response's committed point.
        // W38: the token from the beneficiary's held-index entry, else a unit whose lane id is this scope.
        out.put("recovery", recovery(chain, openState(chain), record, vaultId,
                resolveAsset(chain, record, vaultId, request.queryParameters()),
                record.isPresent() ? Optional.of(actions.claim()) : Optional.empty(),
                record.isPresent() ? Optional.of(actions.release()) : Optional.empty()));
        return ok(out);
    }

    /** A deposit record's fields, as the deposit route has always shown them. */
    private static Map<String, Object> recordView(DepositRecordV1 value) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", value.status().name());
        view.put("reason", value.reason().name());
        view.put("shape", value.shape().name());
        view.put("beneficiary", HEX.formatHex(value.beneficiary()));
        view.put("slot", value.slot());
        view.put("height", value.height());
        view.put("registeredQuantity", value.registeredQuantity().toString());
        view.put("lovelace", value.lovelace().toString());
        view.put("creditedAmount", value.creditedAmount().toString());
        view.put("creditedLovelace", value.creditedLovelace().toString());
        view.put("vaultId", value.vaultId().hex());
        view.put("txId", value.txId().hex());
        view.put("outputIndex", value.outputIndex());
        return view;
    }

    /**
     * ADR-065 D7-D9, D16: the recovery guidance ({@link DepositRecovery}) for a record (or an output with no record)
     * under {@code scope}, from the facts at this response's committed point: the freeze and frozen height, the vault
     * kind, the lane's state, the ledger's claim verdict on the record, whether its token can be listed (unknown when
     * the token is not known), and, for a credited record in exit mode, whether its holder's exit leaf holds a balance.
     */
    private Map<String, Object> recovery(Chain chain, OpenState open, Optional<DepositRecordV1> record, Hash32 scope,
                                         Optional<AssetId> asset, Optional<String> claimVerdict,
                                         Optional<String> releaseVerdict) {
        boolean dedicated = isDedicated(chain, scope);
        Optional<RegistryEntryV1> lane = chain.vault(scope).filter(entry -> isLane(chain, entry));
        Optional<DepositRecovery.Lane> state = lane.map(entry -> new DepositRecovery.Lane(entry.status().name(),
                Boolean.TRUE.equals(open.laneView(entry.vaultId()).get("creditable"))));
        DepositRecovery.Listability listability;
        if (chain.info().openVault().isEmpty() || lanesFull(chain)) {
            listability = DepositRecovery.Listability.NEVER;
        } else if (asset.isPresent()) {
            listability = cip113Policy(chain, asset.get()) ? DepositRecovery.Listability.NEVER
                    : DepositRecovery.Listability.LISTABLE;
        } else {
            listability = DepositRecovery.Listability.UNKNOWN;
        }
        // W44: the frozen root's exit leaf is what BalanceExit proves. The live leaf equals it only when the freeze was
        // recorded at the frozen height; otherwise nothing is established and the frozen root is named as condition.
        Optional<Boolean> exitBalance = Optional.empty();
        if (open.frozen() && open.exitRecordedHeight() <= open.frozenHeight()
                && record.filter(value -> value.status() == DepositRecordV1.Status.CREDITED
                && value.beneficiary().length == 28).isPresent()) {
            exitBalance = Optional.of(holdsExitBalance(chain, record.get().vaultId(), record.get().beneficiary()));
        }
        return DepositRecovery.of(new DepositRecovery.Input(open.frozen(),
                open.frozen() ? OptionalLong.of(open.frozenHeight()) : OptionalLong.empty(),
                record.map(DepositRecovery.Record::of), dedicated, state, listability, claimVerdict, releaseVerdict,
                exitBalance))
                .view();
    }

    /** W42: whether {@code holder}'s exit leaf for {@code vaultId} holds a token or lovelace balance now. */
    private boolean holdsExitBalance(Chain chain, Hash32 vaultId, byte[] holder) {
        PaymentsViewQueries.Account account = PaymentsViewQueries.Account.decode(
                at(chain, PaymentsViewQueries.ACCOUNT, holder).payload());
        return account.leaves().stream().filter(leaf -> leaf.vaultId().equals(vaultId)).findFirst()
                .flatMap(PaymentsViewQueries.Leaf::exitLeaf).map(ExitLeafV1::decode)
                .filter(leaf -> leaf.amount().signum() > 0 || leaf.vaultLovelace().signum() > 0).isPresent();
    }

    /**
     * W38: a looked-up record's token, which the record does not name: its beneficiary's held-index entry for it,
     * else a {@code unit} query parameter whose lane id is {@code scope}; otherwise unknown.
     */
    private Optional<AssetId> resolveAsset(Chain chain, Optional<DepositRecordV1> record, Hash32 scope,
                                           Map<String, List<String>> query) {
        if (record.isPresent() && record.get().beneficiary().length == 28) {
            byte[] held = at(chain, OpenVaultQueries.HELD, record.get().beneficiary()).payload();
            if (held.length > 0) {
                Optional<AssetId> indexed = PaymentsRecords.decodeHeld(held).stream()
                        .filter(entry -> entry.depositId().equals(record.get().depositId()))
                        .map(PaymentsRecords.HeldEntry::asset).findFirst();
                if (indexed.isPresent()) return indexed;
            }
        }
        Optional<String> unit = single(query, "unit");
        if (unit.isEmpty()) return Optional.empty();
        AssetId asset = unit(unit.get());
        return !asset.isAda() && GatewayIds.laneId(chain.domainId(), asset).equals(scope) ? Optional.of(asset)
                : Optional.empty();
    }

    /** ADR-065: which kind of scope a deposit route's {@code vault_id} names. */
    private Map<String, Object> scopeView(Chain chain, Hash32 vaultId) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("vaultId", vaultId.hex());
        Optional<RegistryEntryV1> entry = chain.vault(vaultId);
        String kind;
        if (entry.isPresent()) kind = isLane(chain, entry.get()) ? "LANE" : "DEDICATED";
        else if (vaultId.equals(GatewayIds.openVaultId(chain.domainId()))) kind = "OPEN_VAULT";
        else kind = "UNLISTED_LANE";
        view.put("kind", kind);
        entry.ifPresent(found -> view.put("vault", entryView(chain, found)));
        return view;
    }

    private DomainApiResponse depositBuild(Chain chain, JsonNode body) {
        Target target;
        if (body.has("vaultId")) {
            Hash32 vaultId = Hash32.of(PaymentsIntentJson.hex(body, "vaultId", 32));
            RegistryEntryV1 vault = chain.vault(vaultId).orElse(null);
            if (vault == null) return error(404, "UNKNOWN_VAULT", "no vault with this id is registered");
            target = new Target(vault, isLane(chain, vault) ? LANE : DEDICATED, null);
        } else if (body.has("asset")) {
            // ADR-065 D13: any asset; an unlisted token is built to the open vault and held (D7).
            JsonNode asset = body.path("asset");
            target = target(chain, AssetId.of(PaymentsIntentJson.hex(asset, "policyId", PaymentsIntentJson.UP_TO_32),
                    PaymentsIntentJson.hex(asset, "assetName", PaymentsIntentJson.UP_TO_32)));
            if (target.failure() != null) return target.failure();
        } else {
            throw new BadRequest("VAULT_REQUIRED", "vaultId or asset is required");
        }
        RegistryEntryV1 vault = target.entry();
        Hash32 vaultId = vault.vaultId();
        DomainApiResponse programmable = programmableVault(vault);
        if (programmable != null) return programmable;
        Map<Hash32, List<String>> readiness = readiness(chain);
        List<String> unmet = readiness.getOrDefault(vaultId, List.of());
        if (!unmet.isEmpty()) {
            return error(409, "VAULT_NOT_READY", "this vault is not ready yet (" + String.join(", ", unmet)
                    + "); a deposit sent now is recorded uncredited");
        }
        if (readiness.containsKey(vaultId)) {
            Optional<String> unverified = deploymentOf(chain).unverified();
            if (unverified.isPresent()) {
                return error(409, "REFERENCE_SCRIPTS_NOT_VERIFIED", "this node does not offer deposits yet: "
                        + unverified.get());
            }
        }
        if (!vault.status().depositsEnabled()) {
            return error(409, "DEPOSITS_PAUSED", "this vault does not credit deposits now");
        }
        BigInteger quantity = PaymentsIntentJson.amount(body, "quantity");
        BigInteger lovelace = body.has("lovelace") ? PaymentsIntentJson.amount(body, "lovelace") : BigInteger.ZERO;
        if (quantity.signum() <= 0) throw new BadRequest("INVALID_QUANTITY", "quantity must be positive");
        byte[] change = PaymentsIntentJson.address(PaymentsIntentJson.text(body, "changeAddress"));
        Optional<String> account = body.hasNonNull("beneficiaryAccount")
                ? Optional.of(PaymentsIntentJson.text(body, "beneficiaryAccount")) : Optional.empty();
        Beneficiary beneficiary = beneficiary(chain, change, account);
        if (beneficiary.failure() != null) return beneficiary.failure();
        List<String> hexUtxos = new ArrayList<>();
        body.path("utxos").forEach(node -> hexUtxos.add(node.asText()));
        List<Utxo> utxos = DepositTransactionBuilder.decodeCip30(hexUtxos);
        // A deposit is built only with a TTL past a known tip, and only once the observer would credit it.
        OptionalLong tip = tipSlot();
        if (tip.isEmpty()) {
            return error(409, "L1_TIP_UNKNOWN", "this node does not know its L1 tip, so it cannot bound the deposit's "
                    + "validity; try again when it follows L1");
        }
        // The outcome is judged with the lovelace asked for; the built output may carry more (its min-UTxO), and is
        // judged again below with the exact values.
        Outcome outcome = outcome(chain, target, beneficiary.datum().beneficiaryAccount(), quantity, lovelace, true);
        DomainApiResponse refused = depositRefusal(chain, target, outcome, change, tip);
        if (refused != null) return refused;
        DepositTransactionBuilder.FeeParameters fees;
        try {
            fees = DepositTransactionBuilder.FeeParameters.from(context.l1Transactions().pricingParameters());
        } catch (RuntimeException unavailable) {
            return error(409, "L1_PARAMETERS_UNAVAILABLE",
                    "this node has no current L1 protocol parameters to price the deposit with ("
                            + unavailable.getMessage() + ")");
        }
        DepositTransactionBuilder.Built built;
        try {
            built = deposits.build(new DepositTransactionBuilder.Request(vault, beneficiary.datum(), quantity,
                    lovelace, new Address(change).toBech32(), utxos, Math.addExact(tip.getAsLong(), TTL_SLOTS), fees));
        } catch (IllegalStateException cannotPay) {
            return error(409, "CANNOT_BUILD", cannotPay.getMessage());
        }
        outcome = outcome(chain, target, beneficiary.datum().beneficiaryAccount(), built.outputQuantity(),
                target.entry().asset().isAda() ? BigInteger.ZERO : built.outputLovelace(), true);
        refused = depositRefusal(chain, target, outcome, change, tip);
        if (refused != null) return refused;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("unsignedTxCborHex", HEX.formatHex(built.cbor()));
        out.put("transactionId", built.transactionId());
        out.put("fee", Long.toString(built.fee()));
        out.put("outputIndex", built.outputIndex());
        // ADR-065 D2: a one-token output at the open vault is recorded under laneOf(value), its lane id.
        out.put("depositId", GatewayIds.depositId(vaultId, Hash32.ofHex(built.transactionId()), built.outputIndex())
                .hex());
        out.put("vaultId", vaultId.hex());
        out.put("vault", targetView(chain, target));
        out.put("vaultAddress", vault.vaultAddress());
        out.put("quantity", built.outputQuantity().toString());
        out.put("outputLovelace", built.outputLovelace().toString());
        out.put("datumHex", HEX.formatHex(beneficiary.datum().encode()));
        out.put("beneficiaryAccount", HEX.formatHex(beneficiary.datum().beneficiaryAccount()));
        out.put("inputs", built.inputs());
        out.put("validToSlot", built.validToSlot());
        out.put("next", "sign with CIP-30 signTx(unsignedTxCborHex, false), add the witness set, and submit");
        out.putAll(outcomeView(chain, target, outcome));
        return ok(out);
    }

    private DomainApiResponse intentEncode(Chain chain, JsonNode body) {
        String requested = body.path("action").asText();
        if (AssetPaymentsContract.OPEN_VAULT_ACTIONS.contains(requested) && !actions(chain).contains(requested)) {
            return error(422, "UNSUPPORTED_ACTION", "this chain has no open vault, so it does not execute "
                    + requested);
        }
        if (AssetPaymentsContract.OPEN_VAULT_ACTIONS.contains(requested)
                && !body.path("authorizer").path("kind").asText("OWNER").equals("OWNER")) {
            throw new BadRequest("OWNER_ONLY", requested + " is signed by the account's owner, never by a session");
        }
        IntentEnvelopeV1 envelope = PaymentsIntentJson.envelope(body, chain.domain());
        byte[] bytes = envelope.encode();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("action", envelope.action());
        out.put("accountId", HEX.formatHex(envelope.accountId()));
        out.put("envelopeHex", HEX.formatHex(bytes));
        out.put("bodyHex", HEX.formatHex(envelope.body()));
        out.put("intentId", GatewayIds.intentId(bytes).hex());
        out.put("signWith", envelope.authorizer() instanceof IntentEnvelopeV1.Owner
                ? "CIP-30 signData(address, envelopeHex)" : "Ed25519 over the envelope bytes with the session key");
        return ok(out);
    }

    /**
     * Wraps a CIP-30 {@code signData} result (or a session signature) as the exact {@link PaymentsMessageV1} body and
     * pre-checks it the way the ledger's admission will, against the committed state this node holds now. Expiry and
     * the TTL cap are judged at the later of this node's clock and the committed block's time, read at the same
     * committed point as the replay-window marker: admission refuses an intent once the tip is past its
     * {@code notAfterMs}, and the window sweeps its marker then, so a clock behind the tip must not call such an
     * intent unused. It never submits; the verdict is advisory and the ledger decides again at block time.
     */
    private DomainApiResponse intentMessage(Chain chain, JsonNode body) {
        PaymentsMessageV1 message = switch (PaymentsIntentJson.text(body, "kind")) {
            case "OWNER" -> new PaymentsMessageV1.Owner(PaymentsIntentJson.parseHex(text(body, "coseSign1Hex"), PaymentsIntentJson.ANY),
                    PaymentsIntentJson.parseHex(text(body, "coseKeyHex"), PaymentsIntentJson.ANY));
            case "SESSION" -> new PaymentsMessageV1.Session(
                    PaymentsIntentJson.parseHex(text(body, "envelopeHex"), PaymentsIntentJson.ANY),
                    PaymentsIntentJson.parseHex(text(body, "signatureHex"), 64));
            case "ROTATION" -> new PaymentsMessageV1.Rotation(
                    PaymentsIntentJson.parseHex(text(body, "currentSign1Hex"), PaymentsIntentJson.ANY),
                    PaymentsIntentJson.parseHex(text(body, "currentKeyHex"), PaymentsIntentJson.ANY),
                    PaymentsIntentJson.parseHex(text(body, "newSign1Hex"), PaymentsIntentJson.ANY),
                    PaymentsIntentJson.parseHex(text(body, "newKeyHex"), PaymentsIntentJson.ANY));
            default -> throw new BadRequest("INVALID_KIND", "kind is OWNER, SESSION or ROTATION");
        };
        byte[] encoded = message.encode();
        WalletAuthorizer authorizer = new WalletAuthorizer(chain.domain(), chain.info().maxIntentTtlMs());
        Map<String, Optional<PaymentsViewQueries.Account>> accounts = new LinkedHashMap<>();
        WalletAuthorizer.OwnerLookup owners = accountId -> committedAccount(chain, accountId, accounts)
                .flatMap(PaymentsViewQueries.Account::record).map(AccountRecordV1::decode)
                .map(record -> new CardanoCredential(CardanoCredential.Kind.values()[record.credentialKind()],
                        record.keyHash(), chain.domain().addressNetworkId()));
        WalletAuthorizer.GrantLookup grants = grantId -> accounts.values().stream()
                .flatMap(Optional::stream).flatMap(account -> account.grants().stream())
                .map(PaymentsViewQueries.Grant::grant).filter(grant -> grant.grantId().equals(grantId)).findFirst();
        long now = Math.max(System.currentTimeMillis(), blockTime(chain).orElse(0));
        WalletAuthorizer.Authorized authorized;
        try {
            authorized = switch (message) {
                case PaymentsMessageV1.Owner owner ->
                        authorizer.authorizeOwner(owner.coseSign1(), owner.coseKey(), owners, now);
                case PaymentsMessageV1.Session session -> {
                    // The grant lookup reads the account the envelope names.
                    committedAccount(chain, IntentEnvelopeV1.decode(session.envelope()).accountId(), accounts);
                    yield authorizer.authorizeSession(session.envelope(), session.signature(), grants, now);
                }
                case PaymentsMessageV1.Rotation rotation -> authorizer.authorizeRotation(rotation.currentSign1(),
                        rotation.currentKey(), rotation.newSign1(), rotation.newKey(), owners, now);
            };
        } catch (WalletAuthException | IllegalArgumentException refused) {
            return error(422, "NOT_AUTHORIZED", refused.getMessage());
        }
        String action = authorized.envelope().action();
        boolean depositAction = AssetPaymentsContract.OPEN_VAULT_ACTIONS.contains(action);
        if (!actions(chain).contains(action)) {
            return error(422, "UNSUPPORTED_ACTION", "this ledger does not execute " + action);
        }
        // ADR-071 D6: the replay-window marker refuses a replay until the intent has expired anyway.
        AppQueryResult used = at(chain, PaymentsViewQueries.INTENT_USED, authorized.intentId().bytes());
        if (PaymentsViewQueries.decodeSingle(used.payload()).isPresent()) {
            return error(409, "ALREADY_USED", "this intent was already used");
        }
        IntentEnvelopeV1 envelope = authorized.envelope();
        if (depositAction) {
            DomainApiResponse refused = depositActionRefusal(chain, authorized);
            if (refused != null) return refused;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("topic", chain.ingressTopic());
        out.put("bodyHex", HEX.formatHex(encoded));
        out.put("intentId", authorized.intentId().hex());
        out.put("action", envelope.action());
        out.put("accountId", HEX.formatHex(envelope.accountId()));
        out.put("authorizer", envelope.authorizer() instanceof IntentEnvelopeV1.Session session
                ? Map.of("kind", "SESSION", "grantId", session.grantId().hex()) : Map.of("kind", "OWNER"));
        out.put("notAfterMs", envelope.notAfterMs());
        out.put("checkedAtMs", now);
        out.put("submitPath", "app-chain/chains/" + encode(chain.id()) + "/messages");
        out.put("submitBody", Map.of("topic", chain.ingressTopic(), "bodyHex", HEX.formatHex(encoded)));
        return ok(out);
    }

    // ------------------------------------------------------------------ asset controls (ADR-066 D9)

    /** A vault's current controls at INFO's point, with the issuer pause and the proofs of both keys. */
    private Map<String, Object> currentControls(Chain chain, Hash32 vaultId) {
        AppQueryResult result = at(chain, ControlViews.CONTROLS, vaultId.bytes());
        ControlViews.Pair pair = ControlViews.Pair.decode(result.payload());
        Map<String, Object> view = new LinkedHashMap<>();
        Optional<AssetControlsV1> controls = pair.first().map(AssetControlsV1::decode);
        view.putAll(controls.map(ControlsJson::controls).orElse(Map.of()));
        view.put("issuerPaused", pair.second().isPresent()
                && controls.filter(value -> value.has(AssetControlsV1.PAUSE)).isPresent());
        view.put("issuerPause", pair.second().map(bytes -> flagView(ControlRecords.IssuerFlagV1.decode(bytes)))
                .orElse(null));
        view.put("issuerTopic", IssuerCommandV1.TOPIC);
        // J5: the ledger's current KYC flags and the L1 substandard's own KYC checks, shown apart.
        Optional<AssetControlsV1.KycPolicyV1> policy = controls.filter(value -> value.has(AssetControlsV1.KYC))
                .flatMap(AssetControlsV1::kyc);
        Map<String, Object> kyc = new LinkedHashMap<>();
        kyc.put("ledgerRequireSender", policy.map(AssetControlsV1.KycPolicyV1::requireSender).orElse(false));
        kyc.put("ledgerRequireReceiver", policy.map(AssetControlsV1.KycPolicyV1::requireReceiver).orElse(false));
        kyc.put("l1Kyc", chain.vault(vaultId).flatMap(RegistryEntryV1::custody)
                .map(custody -> Cip113Requirements.l1KycChecks(custody.substandard())).orElse("NONE"));
        view.put("kyc", kyc);
        view.put("proof", proof(result, chain, AssetPaymentsContract.controlsKey(vaultId),
                pair.first().orElse(null)));
        view.put("pauseProof", proof(result, chain, AssetPaymentsContract.issuerPauseKey(vaultId),
                pair.second().orElse(null)));
        return view;
    }

    /**
     * ADR-066 K7: what the ledger would let an account do with an asset now, from the same refusals in the same
     * order: the members' status and the issuer pause stop every transfer of the asset; a freeze or a hold then
     * stops the account's own. One rule for {@code info} and {@code accounts/{id}/controls}.
     */
    record Availability(boolean transfersEnabled, Boolean canSend, Boolean canReceive) {
        static boolean transfersEnabled(RegistryEntryV1 vault, boolean issuerPaused) {
            return vault.status().transfersEnabled() && !issuerPaused;
        }

        static Availability of(RegistryEntryV1 vault, boolean issuerPaused, boolean frozen, boolean held) {
            return of(vault, issuerPaused, frozen, held, true, true);
        }

        /**
         * With ADR-066 D6a: {@code kycSend} / {@code kycReceive} false when the policy requires a missing KYC, and
         * null when the KYC cannot be judged (H3). A refusal that comes first still answers false; otherwise an
         * unknown KYC leaves the answer unknown (null), never false.
         */
        static Availability of(RegistryEntryV1 vault, boolean issuerPaused, boolean frozen, boolean held,
                               Boolean kycSend, Boolean kycReceive) {
            boolean asset = transfersEnabled(vault, issuerPaused);
            boolean account = asset && !frozen && !held;
            return new Availability(asset, account ? kycSend : Boolean.FALSE, account ? kycReceive : Boolean.FALSE);
        }
    }

    /**
     * ADR-066 D6a: one account's KYC per controlled asset, from committed reads at INFO's point: the asset's policy
     * (only while {@code KYC} is set), each trusted verifier's entry, and whether the account counts as verified at
     * {@code blockTimeMs}, the timestamp of that committed block (J3), as a transition there would judge it.
     * {@code verified} is null when that time is unavailable at a committed height (H3): expiry cannot be judged, so
     * the answer is unknown rather than false. Every answer that depends on it is then null too.
     */
    private record Kyc(Hash32 vaultId, Optional<AssetControlsV1.KycPolicyV1> policy,
                       List<ControlViews.KycPair> entries, Boolean verified) {
        Boolean sendOk() {
            return policy.isEmpty() || !policy.get().requireSender() ? Boolean.TRUE : verified;
        }

        Boolean receiveOk() {
            return policy.isEmpty() || !policy.get().requireReceiver() ? Boolean.TRUE : verified;
        }
    }

    /**
     * The block time a KYC view judges expiry at: the committed block's time; before the first block (height 0)
     * nothing is attested, so {@code Long.MAX_VALUE} (everything expired) gives the empty answer; at a committed
     * height whose time is unavailable, empty, so the view answers unknown (H3).
     */
    private static java.util.OptionalLong kycTime(Chain chain, java.util.OptionalLong blockTimeMs) {
        if (blockTimeMs.isPresent()) return blockTimeMs;
        return chain.result().committedHeight() == 0 ? java.util.OptionalLong.of(Long.MAX_VALUE)
                : java.util.OptionalLong.empty();
    }

    /** The committed block's time at INFO's point (J3); empty before the first block. */
    private java.util.OptionalLong blockTime(Chain chain) {
        return ControlViews.decodeBlockTime(at(chain, ControlViews.BLOCK_TIME, new byte[0]).payload());
    }

    private Map<String, Object> checkedAt(Chain chain, java.util.OptionalLong time) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("checkedAtBlockTimeMs", time.isPresent() ? time.getAsLong() : null);
        view.put("checkedAtHeight", chain.result().committedHeight());
        return view;
    }

    private Map<Hash32, Kyc> kyc(Chain chain, byte[] accountId, java.util.OptionalLong blockTimeMs) {
        java.util.OptionalLong nowMs = kycTime(chain, blockTimeMs);
        Map<Hash32, Kyc> out = new LinkedHashMap<>();
        for (ControlViews.KycVault vault : ControlViews.decodeKycStatus(at(chain, ControlViews.KYC_STATUS,
                accountId).payload())) {
            Optional<AssetControlsV1.KycPolicyV1> policy = vault.controls().map(AssetControlsV1::decode)
                    .filter(controls -> controls.has(AssetControlsV1.KYC)).flatMap(AssetControlsV1::kyc);
            Boolean verified = nowMs.isEmpty() ? null : vault.entries().stream()
                    .flatMap(pair -> pair.entry().stream()).map(KycAttestationV1.EntryV1::decode)
                    .anyMatch(entry -> entry.validAt(nowMs.getAsLong()));
            out.put(vault.vaultId(), new Kyc(vault.vaultId(), policy, vault.entries(), verified));
        }
        return out;
    }

    /** ADR-066 D6a: the account's KYC per controlled asset, with each entry's proof. */
    private DomainApiResponse accountKyc(Chain chain, byte[] accountId) {
        java.util.OptionalLong time = blockTime(chain);
        java.util.OptionalLong now = kycTime(chain, time);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("accountId", HEX.formatHex(accountId));
        out.put("committed", committed(chain.result()));
        out.putAll(checkedAt(chain, time));
        List<Object> assets = new ArrayList<>();
        for (Kyc kyc : kyc(chain, accountId, time).values()) {
            RegistryEntryV1 vault = chain.vault(kyc.vaultId()).orElseThrow(() -> new Moved(
                    "the KYC view names vault " + kyc.vaultId().hex() + ", which INFO does not list"));
            Map<String, Object> view = entryView(chain, vault);
            view.put("kycEnabled", kyc.policy().isPresent());
            view.put("requireSender", kyc.policy().map(AssetControlsV1.KycPolicyV1::requireSender).orElse(false));
            view.put("requireReceiver", kyc.policy().map(AssetControlsV1.KycPolicyV1::requireReceiver)
                    .orElse(false));
            // J5: the ledger's policy and the L1 substandard's own checks, shown apart.
            view.put("l1Kyc", vault.custody().map(custody -> Cip113Requirements.l1KycChecks(custody.substandard()))
                    .orElse("NONE"));
            view.put("verified", kyc.verified());
            view.put("canSendByKyc", kyc.sendOk());
            view.put("canReceiveByKyc", kyc.receiveOk());
            List<Object> entries = new ArrayList<>();
            for (ControlViews.KycPair pair : kyc.entries()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("verifier", HEX.formatHex(pair.verifier()));
                pair.entry().map(KycAttestationV1.EntryV1::decode).ifPresent(stored -> {
                    entry.put("seq", stored.seq());
                    entry.put("issuedAtMs", stored.issuedAtMs());
                    entry.put("expiresAtMs", stored.expiresAtMs());
                    entry.put("revoked", stored.revoked());
                    entry.put("validNow", now.isPresent() ? stored.validAt(now.getAsLong()) : null);
                    entry.put("claimsHash", stored.claimsHash().hex());
                });
                entry.put("proof", proof(chain, AssetPaymentsContract.kycKey(accountId, pair.verifier()),
                        pair.entry().orElse(null)));
                entries.add(entry);
            }
            view.put("attestations", entries);
            assets.add(view);
        }
        out.put("assets", assets);
        return ok(out);
    }

    /** ADR-066 D6a: the known verifiers, newest first, each with the assets whose current policy trusts it. */
    private DomainApiResponse kycVerifiers(Chain chain, Map<String, List<String>> query) {
        long before = longParameter(query, "before", 0, Long.MAX_VALUE);
        int limit = (int) longParameter(query, "limit", 20, ControlViews.MAX_PAGE);
        if (limit < 1) throw new BadRequest("INVALID_LIMIT", "limit is 1..64");
        ControlViews.KnownVerifiers page = ControlViews.KnownVerifiers.decode(at(chain, ControlViews.KYC_VERIFIERS,
                ControlViews.kycVerifiersRequest(before, limit)).payload());
        Map<Hash32, AssetControlsV1.KycPolicyV1> policies = policies(chain);
        List<Object> verifiers = new ArrayList<>();
        for (ControlViews.KnownVerifier known : page.verifiers()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("sequence", known.sequence());
            view.put("verifier", HEX.formatHex(known.verifier()));
            view.put("knownSinceHeight", known.known().map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0])
                    .orElse(null));
            view.put("trustedBy", policies.entrySet().stream().filter(entry -> entry.getValue().verifiers().stream()
                    .anyMatch(key -> Arrays.equals(key, known.verifier()))).map(entry -> entry.getKey().hex())
                    .toList());
            view.put("proof", proof(chain, AssetPaymentsContract.kycVerifierKey(known.verifier()),
                    known.known().orElse(null)));
            verifiers.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("committed", committed(chain.result()));
        out.put("verifiers", verifiers);
        out.put("nextBefore", page.nextBefore() == 0 ? null : page.nextBefore());
        return ok(out);
    }

    /**
     * ADR-066 D6a: the stored entry of one {@code (account, verifier)} pair, whether or not any asset trusts the
     * verifier now, with whether the verifier is known and which assets trust it, and the entry's proof. 404 when the
     * pair has no entry.
     */
    private DomainApiResponse kycEntry(Chain chain, byte[] accountId, byte[] verifier) {
        AppQueryResult result = at(chain, ControlViews.KYC_ENTRY, ControlViews.kycEntryRequest(accountId, verifier));
        Optional<byte[]> stored = PaymentsViewQueries.decodeSingle(result.payload());
        if (stored.isEmpty()) {
            return error(404, "KYC_ENTRY_NOT_FOUND", "no attestation or revocation is stored for this account and"
                    + " verifier");
        }
        KycAttestationV1.EntryV1 entry = KycAttestationV1.EntryV1.decode(stored.get());
        boolean known = PaymentsViewQueries.decodeSingle(at(chain, ControlViews.KYC_VERIFIER, verifier).payload())
                .isPresent();
        List<String> trustedBy = policies(chain).entrySet().stream().filter(policy -> policy.getValue().verifiers()
                .stream().anyMatch(key -> Arrays.equals(key, verifier))).map(policy -> policy.getKey().hex()).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("committed", committed(result));
        out.put("accountId", HEX.formatHex(accountId));
        out.put("verifier", HEX.formatHex(verifier));
        out.put("seq", entry.seq());
        out.put("issuedAtMs", entry.issuedAtMs());
        out.put("expiresAtMs", entry.expiresAtMs());
        out.put("claimsHash", entry.claimsHash().hex());
        out.put("revoked", entry.revoked());
        out.put("verifierKnown", known);
        out.put("verifierTrusted", !trustedBy.isEmpty());
        out.put("trustedBy", trustedBy);
        out.put("proof", proof(result, chain, AssetPaymentsContract.kycKey(accountId, verifier), stored.get()));
        return ok(out);
    }

    /** The current KYC policy of every controlled asset that has KYC set, at INFO's point. */
    private Map<Hash32, AssetControlsV1.KycPolicyV1> policies(Chain chain) {
        Map<Hash32, AssetControlsV1.KycPolicyV1> out = new LinkedHashMap<>();
        for (RegistryEntryV1 vault : chain.info().vaults()) {
            if (vault.controls().isEmpty()) continue;
            ControlViews.Pair.decode(at(chain, ControlViews.CONTROLS, vault.vaultId().bytes()).payload()).first()
                    .map(AssetControlsV1::decode).filter(controls -> controls.has(AssetControlsV1.KYC))
                    .flatMap(AssetControlsV1::kyc).ifPresent(policy -> out.put(vault.vaultId(), policy));
        }
        return out;
    }

    /** ADR-066 D6a: the canonical attestation body a verifier signs with CIP-30 {@code signData}. */
    private DomainApiResponse kycEncode(Chain chain, JsonNode body) {
        Map<String, Long> values = new LinkedHashMap<>();
        for (String field : List.of("seq", "issuedAtMs", "expiresAtMs")) {
            BigInteger value = unsigned(body, field);
            if (value.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) return outOfRange(field);
            values.put(field, value.longValueExact());
        }
        KycAttestationV1.Body attestation = new KycAttestationV1.Body(chain.domainId(),
                PaymentsIntentJson.hex(body, "account", 28), PaymentsIntentJson.hex(body, "verifier", 28),
                values.get("seq"), values.get("issuedAtMs"), values.get("expiresAtMs"),
                Hash32.of(PaymentsIntentJson.hex(body, "claimsHash", 32)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("bodyHex", HEX.formatHex(attestation.encode()));
        out.put("revocation", attestation.revocation());
        out.put("signWith", "CIP-30 signData(address, bodyHex) by the verifier's key");
        return ok(out);
    }

    /**
     * Assembles a KYC attestation from its body and the verifier's {@code signData} result and pre-checks it as the
     * ledger will (signature, domain, network, a known verifier, a registered account, a greater {@code seq}, and an
     * untrusted verifier only updating an existing pair) against committed state. It never submits.
     */
    private DomainApiResponse kycMessage(Chain chain, JsonNode body) {
        byte[] bodyBytes = PaymentsIntentJson.parseHex(text(body, "bodyHex"), PaymentsIntentJson.ANY);
        // J1: seq and the times are 0..2^63-1; a larger one would never land, so the verifier is told here.
        List<co.nstant.in.cbor.model.DataItem> fields = AssetCbor.decodeArray(bodyBytes, 7).getDataItems();
        String[] names = {"seq", "issuedAtMs", "expiresAtMs"};
        for (int i = 0; i < names.length; i++) {
            if (AssetCbor.uint(fields.get(3 + i), org.yanoproject.x.assets.contracts.Quantities.MAX_U64)
                    .compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                return outOfRange(names[i]);
            }
        }
        KycAttestationV1 attestation = KycAttestationV1.assemble(KycAttestationV1.Body.decode(bodyBytes),
                PaymentsIntentJson.parseHex(text(body, "coseSign1Hex"), PaymentsIntentJson.ANY),
                PaymentsIntentJson.parseHex(text(body, "coseKeyHex"), PaymentsIntentJson.ANY));
        org.yanoproject.x.walletauth.CoseSign1Verifier.Verified verified;
        try {
            verified = attestation.verify();
        } catch (WalletAuthException | IllegalArgumentException invalid) {
            return error(422, "NOT_AUTHORIZED", invalid.getMessage());
        }
        KycAttestationV1.Body statement = attestation.body();
        if (!statement.domainId().equals(chain.domainId())) {
            return error(422, "WRONG_DOMAIN", "the body names another domain");
        }
        if (verified.credential().addressNetworkId() != chain.domain().addressNetworkId()) {
            return error(422, "NOT_AUTHORIZED", "the signature's address is not on the domain's network ("
                    + chain.domain().addressNetworkId() + ")");
        }
        if (PaymentsViewQueries.decodeSingle(at(chain, ControlViews.KYC_VERIFIER, statement.verifier()).payload())
                .isEmpty()) {
            return error(422, "UNKNOWN_VERIFIER", "no asset's policy has ever listed this verifier");
        }
        if (PaymentsViewQueries.Account.decode(at(chain, PaymentsViewQueries.ACCOUNT, statement.account()).payload())
                .record().isEmpty()) {
            return error(422, "UNKNOWN_ACCOUNT", "attestations are accepted only for registered accounts");
        }
        Optional<KycAttestationV1.EntryV1> stored = PaymentsViewQueries.decodeSingle(at(chain,
                ControlViews.KYC_ENTRY, ControlViews.kycEntryRequest(statement.account(), statement.verifier()))
                .payload()).map(KycAttestationV1.EntryV1::decode);
        if (stored.isPresent() && statement.seq() <= stored.get().seq()) {
            return error(409, "STALE_SEQ", "seq must be greater than the stored " + stored.get().seq());
        }
        boolean trusted = policies(chain).values().stream().anyMatch(policy -> policy.verifiers().stream()
                .anyMatch(key -> Arrays.equals(key, statement.verifier())));
        if (stored.isEmpty() && !trusted) {
            return error(422, "UNTRUSTED_VERIFIER", "no asset trusts this verifier now, and the pair has no entry");
        }
        byte[] encoded = attestation.encode();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("topic", KycAttestationV1.TOPIC);
        out.put("bodyHex", HEX.formatHex(encoded));
        out.put("revocation", statement.revocation());
        out.put("submitPath", "app-chain/chains/" + encode(chain.id()) + "/messages");
        out.put("submitBody", Map.of("topic", KycAttestationV1.TOPIC, "bodyHex", HEX.formatHex(encoded)));
        return ok(out);
    }

    private static Map<String, Object> flagView(ControlRecords.IssuerFlagV1 flag) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reasonHash", flag.reasonHash().hex());
        view.put("commandId", flag.commandId().hex());
        view.put("height", flag.height());
        return view;
    }

    private DomainApiResponse controls(Chain chain, Hash32 vaultId) {
        RegistryEntryV1 vault = chain.vault(vaultId).orElse(null);
        if (vault == null) return error(404, "UNKNOWN_VAULT", "no vault with this id is registered");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("committed", committed(chain.result()));
        out.put("vault", entryView(chain, vault));
        out.put("declared", vault.controls().map(ControlsJson::controls).orElse(null));
        out.put("controls", vault.controls().isPresent() ? currentControls(chain, vaultId) : null);
        return ok(out);
    }

    /** ADR-066 D4, D6: the account's hold and, for each controlled asset, whether it is frozen or paused now. */
    private DomainApiResponse accountControls(Chain chain, byte[] accountId) {
        AppQueryResult result = at(chain, ControlViews.ACCOUNT_CONTROLS, accountId);
        ControlViews.AccountControls view = ControlViews.AccountControls.decode(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("accountId", HEX.formatHex(accountId));
        out.put("committed", committed(result));
        out.put("held", view.hold().isPresent());
        out.put("hold", view.hold().map(bytes -> {
            ControlRecords.AccountHoldV1 hold = ControlRecords.AccountHoldV1.decode(bytes);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("reasonHash", hold.reasonHash().hex());
            entry.put("decisionSequence", hold.decisionSequence());
            entry.put("height", hold.height());
            return entry;
        }).orElse(null));
        out.put("holdProof", proof(result, chain, AssetPaymentsContract.accountHoldKey(accountId),
                view.hold().orElse(null)));
        List<Object> assets = new ArrayList<>();
        java.util.OptionalLong time = blockTime(chain);
        Map<Hash32, Kyc> kyc = kyc(chain, accountId, time);
        out.put("kyc", checkedAt(chain, time));
        for (ControlViews.VaultFlag flag : view.vaults()) {
            RegistryEntryV1 vault = chain.vault(flag.vaultId()).orElseThrow(() -> new Moved(
                    "the account controls name vault " + flag.vaultId().hex() + ", which INFO does not list"));
            ControlViews.Pair pair = ControlViews.Pair.decode(at(chain, ControlViews.CONTROLS,
                    flag.vaultId().bytes()).payload());
            Optional<AssetControlsV1> controls = pair.first().map(AssetControlsV1::decode);
            boolean frozen = flag.frozen().isPresent()
                    && controls.filter(value -> value.has(AssetControlsV1.FREEZE)).isPresent();
            boolean paused = pair.second().isPresent()
                    && controls.filter(value -> value.has(AssetControlsV1.PAUSE)).isPresent();
            Map<String, Object> entry = entryView(chain, vault);
            entry.put("frozen", frozen);
            entry.put("freeze", flag.frozen().map(bytes -> flagView(ControlRecords.IssuerFlagV1.decode(bytes)))
                    .orElse(null));
            entry.put("issuerPaused", paused);
            Optional<Kyc> assetKyc = Optional.ofNullable(kyc.get(flag.vaultId()));
            Availability availability = Availability.of(vault, paused, frozen, view.hold().isPresent(),
                    assetKyc.isPresent() ? assetKyc.get().sendOk() : Boolean.TRUE,
                    assetKyc.isPresent() ? assetKyc.get().receiveOk() : Boolean.TRUE);
            entry.put("kycVerified", assetKyc.filter(value -> value.policy().isPresent()).map(Kyc::verified)
                    .orElse(null));
            entry.put("transfersEnabled", availability.transfersEnabled());
            entry.put("canSend", availability.canSend());
            entry.put("canReceive", availability.canReceive());
            entry.put("freezeProof", proof(result, chain, AssetPaymentsContract.frozenKey(flag.vaultId(),
                    accountId), flag.frozen().orElse(null)));
            assets.add(entry);
        }
        out.put("assets", assets);
        return ok(out);
    }

    private DomainApiResponse forcedTransfers(Chain chain, Map<String, List<String>> query) {
        Optional<byte[]> account = single(query, "account").map(value -> {
            try {
                return PaymentsIntentJson.parseHex(value, 28);
            } catch (IllegalArgumentException invalid) {
                throw new BadRequest("INVALID_ACCOUNT", "account must be 28 bytes of hex");
            }
        });
        Optional<Hash32> vault = single(query, "vault").map(value -> {
            try {
                return Hash32.of(PaymentsIntentJson.parseHex(value, 32));
            } catch (IllegalArgumentException invalid) {
                throw new BadRequest("INVALID_VAULT", "vault must be 32 bytes of hex");
            }
        });
        long before = longParameter(query, "before", 0, Long.MAX_VALUE);
        int limit = (int) longParameter(query, "limit", 20, ControlViews.MAX_PAGE);
        if (limit < 1) throw new BadRequest("INVALID_LIMIT", "limit is 1..64");
        AppQueryResult result = query(chain, ControlViews.FORCED_TRANSFERS,
                ControlViews.forcedTransfersRequest(account, vault, before, limit));
        ControlViews.ForcedTransfers page = ControlViews.ForcedTransfers.decode(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("committed", committed(result));
        List<Object> records = new ArrayList<>();
        for (ControlViews.ForcedTransfer entry : page.records()) {
            ControlRecords.ForcedTransferRecordV1 record = ControlRecords.ForcedTransferRecordV1.decode(entry.record());
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("sequence", entry.sequence());
            view.put("vaultId", record.vaultId().hex());
            chain.vault(record.vaultId()).ifPresent(found -> view.put("asset", assetView(found.asset())));
            view.put("commandId", record.commandId().hex());
            view.put("from", HEX.formatHex(record.from()));
            view.put("to", HEX.formatHex(record.to()));
            view.put("amount", record.amount().toString());
            view.put("reasonHash", record.reasonHash().hex());
            view.put("height", record.height());
            view.put("proof", proof(result, chain, AssetPaymentsContract.forcedTransferKey(entry.sequence()),
                    entry.record()));
            records.add(view);
        }
        out.put("forcedTransfers", records);
        out.put("nextBefore", page.nextBefore());
        out.put("scanned", page.scanned());
        return ok(out);
    }

    private DomainApiResponse issuerReceipt(Chain chain, Hash32 vaultId, Hash32 commandId) {
        AppQueryResult result = query(chain, ControlViews.ISSUER_RECEIPT,
                ControlViews.receiptRequest(vaultId, commandId));
        Optional<byte[]> bytes = PaymentsViewQueries.decodeSingle(result.payload());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("vaultId", vaultId.hex());
        out.put("commandId", commandId.hex());
        out.put("committed", committed(result));
        out.put("found", bytes.isPresent());
        out.put("proof", proof(result, chain, AssetPaymentsContract.issuerReceiptKey(vaultId, commandId),
                bytes.orElse(null)));
        bytes.map(ControlRecords.IssuerReceiptV1::decode).ifPresent(receipt -> out.put("receipt",
                receiptView(receipt)));
        return ok(out);
    }

    private static Map<String, Object> receiptView(ControlRecords.IssuerReceiptV1 receipt) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("commandId", receipt.commandId().hex());
        view.put("action", receipt.action());
        view.put("reasonHash", receipt.reasonHash().map(Hash32::hex).orElse(null));
        view.put("outcome", receipt.outcome().name());
        view.put("reason", receipt.reason());
        view.put("reasonText", receipt.reason().isEmpty() ? null : ControlsJson.REFUSALS.get(receipt.reason()));
        view.put("height", receipt.height());
        return view;
    }

    private ControlViews.Page page(Hash32 vaultId, Map<String, List<String>> query) {
        long before = longParameter(query, "before", 0, Long.MAX_VALUE);
        int limit = (int) longParameter(query, "limit", 20, ControlViews.MAX_PAGE);
        if (limit < 1) throw new BadRequest("INVALID_LIMIT", "limit is 1..64");
        return new ControlViews.Page(vaultId, before, limit);
    }

    /** The accounts the vault's issuer froze and that stay frozen now, newest first, each with its flag's proof. */
    private DomainApiResponse vaultFrozen(Chain chain, Hash32 vaultId, Map<String, List<String>> query) {
        RegistryEntryV1 vault = chain.vault(vaultId).orElse(null);
        if (vault == null) return error(404, "UNKNOWN_VAULT", "no vault with this id is registered");
        AppQueryResult result = at(chain, ControlViews.FROZEN_OF, page(vaultId, query).encode());
        ControlViews.FrozenPage page = ControlViews.FrozenPage.decode(result.payload());
        boolean effective = ControlViews.Pair.decode(at(chain, ControlViews.CONTROLS, vaultId.bytes()).payload())
                .first().map(AssetControlsV1::decode).filter(value -> value.has(AssetControlsV1.FREEZE)).isPresent();
        List<Object> accounts = new ArrayList<>();
        for (ControlViews.FrozenAccount frozen : page.accounts()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("sequence", frozen.sequence());
            view.put("accountId", HEX.formatHex(frozen.account()));
            view.putAll(flagView(ControlRecords.IssuerFlagV1.decode(frozen.flag())));
            view.put("proof", proof(result, chain, AssetPaymentsContract.frozenKey(vaultId, frozen.account()),
                    frozen.flag()));
            accounts.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("vaultId", vaultId.hex());
        out.put("committed", committed(result));
        // A freeze refuses only while the vault's FREEZE power is set (ADR-066 D2).
        out.put("freezeEffective", effective);
        out.put("frozen", accounts);
        out.put("nextBefore", page.nextBefore() == 0 ? null : page.nextBefore());
        out.put("scanned", page.scanned());
        return ok(out);
    }

    /** The vault's issuer receipts, newest first, each with its proof. */
    private DomainApiResponse vaultIssuerReceipts(Chain chain, Hash32 vaultId, Map<String, List<String>> query) {
        if (chain.vault(vaultId).isEmpty()) return error(404, "UNKNOWN_VAULT", "no vault with this id is registered");
        AppQueryResult result = query(chain, ControlViews.ISSUER_RECEIPTS_OF, page(vaultId, query).encode());
        ControlViews.ReceiptPage page = ControlViews.ReceiptPage.decode(result.payload());
        List<Object> receipts = new ArrayList<>();
        for (ControlViews.ForcedTransfer entry : page.receipts()) {
            ControlRecords.IssuerReceiptV1 receipt = ControlRecords.IssuerReceiptV1.decode(entry.record());
            Map<String, Object> view = receiptView(receipt);
            view.put("sequence", entry.sequence());
            view.put("proof", proof(result, chain, AssetPaymentsContract.issuerReceiptKey(vaultId,
                    receipt.commandId()), entry.record()));
            receipts.add(view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("vaultId", vaultId.hex());
        out.put("committed", committed(result));
        out.put("receipts", receipts);
        out.put("nextBefore", page.nextBefore() == 0 ? null : page.nextBefore());
        return ok(out);
    }

    /** ADR-066 D3 (r14): the issuer commands' expiry window, read only on a chain with controls. */
    private Optional<Long> issuerMaxTtl(Chain chain) {
        if (chain.info().vaults().stream().noneMatch(vault -> vault.controls().isPresent())) return Optional.empty();
        return Optional.of(ControlViews.decodeIssuerMaxTtl(at(chain, ControlViews.CONTROLS_SETTINGS, new byte[0])
                .payload()));
    }

    /**
     * ADR-066 D3: the canonical {@code IssuerBodyV1} bytes each signer signs with CIP-30 {@code signData}. A missing
     * {@code commandId} is drawn at random here (node-local, never consensus).
     */
    private DomainApiResponse issuerEncode(Chain chain, JsonNode body) {
        Hash32 vaultId = Hash32.of(PaymentsIntentJson.hex(body, "vaultId", 32));
        RegistryEntryV1 vault = chain.vault(vaultId).orElse(null);
        if (vault == null || vault.controls().isEmpty()) {
            return error(422, "NO_CONTROLS", "this vault declares no issuer controls");
        }
        Hash32 commandId;
        if (body.path("commandId").isMissingNode()) {
            byte[] random = new byte[32];
            new java.security.SecureRandom().nextBytes(random);
            commandId = Hash32.of(random);
        } else {
            commandId = Hash32.of(PaymentsIntentJson.hex(body, "commandId", 32));
        }
        BigInteger notAfter = unsigned(body, "notAfterMs");
        if (notAfter.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) return outOfRange("notAfterMs");
        IssuerCommandV1.Body command = new IssuerCommandV1.Body(chain.domainId(), vaultId,
                ControlsJson.parseAction(body.path("action")), commandId, notAfter.longValueExact());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("vaultId", vaultId.hex());
        out.put("commandId", commandId.hex());
        out.put("action", ControlsJson.action(command.action()));
        out.put("bodyHex", HEX.formatHex(command.encode()));
        out.put("signWith", "CIP-30 signData(address, bodyHex) by each signer of the action's authority");
        return ok(out);
    }

    /**
     * Assembles an issuer command from its body and each signer's CIP-30 {@code signData} result and pre-checks it
     * as the ledger will, against the controls committed now and this node's clock. It never submits; the client
     * posts the message through the host's ordinary messages route, and the ledger decides again at block time.
     */
    private DomainApiResponse issuerMessage(Chain chain, JsonNode body) {
        IssuerCommandV1.Body command = IssuerCommandV1.Body.decode(PaymentsIntentJson.parseHex(text(body, "bodyHex"),
                PaymentsIntentJson.ANY));
        List<IssuerCommandV1.Signature> signatures = new ArrayList<>();
        List<byte[]> signers = new ArrayList<>();
        for (JsonNode entry : PaymentsIntentJson.array(body, "signatures")) {
            IssuerCommandV1.Signature signature;
            try {
                signature = IssuerCommandV1.signature(
                        PaymentsIntentJson.parseHex(text(entry, "coseSign1Hex"), PaymentsIntentJson.ANY),
                        PaymentsIntentJson.parseHex(text(entry, "coseKeyHex"), PaymentsIntentJson.ANY));
                org.yanoproject.x.walletauth.CoseSign1Verifier.Verified verified = org.yanoproject.x.walletauth
                        .CoseSign1Verifier.verify(signature.coseSign1(), signature.coseKey());
                if (!Arrays.equals(verified.payload(), command.encode())) {
                    return error(422, "NOT_AUTHORIZED", "a signature does not sign bodyHex");
                }
                // The ledger's check (AssetControls.signers): the signing address is on the domain's network.
                if (verified.credential().addressNetworkId() != chain.domain().addressNetworkId()) {
                    return error(422, "NOT_AUTHORIZED", "a signature's address is not on the domain's network ("
                            + chain.domain().addressNetworkId() + ")");
                }
            } catch (WalletAuthException invalid) {
                return error(422, "NOT_AUTHORIZED", invalid.getMessage());
            }
            signatures.add(signature);
            signers.add(signature.keyHash());
        }
        IssuerCommandV1 message = IssuerCommandV1.assemble(command, signatures);
        if (!command.domainId().equals(chain.domainId())) {
            return error(422, "WRONG_DOMAIN", "the body names another domain");
        }
        if (chain.vault(command.vaultId()).filter(vault -> vault.controls().isPresent()).isEmpty()) {
            return error(422, "NO_CONTROLS", "this vault declares no issuer controls");
        }
        long now = System.currentTimeMillis();
        long window = issuerMaxTtl(chain).orElse(chain.info().maxIntentTtlMs());
        if (now > command.notAfterMs() || command.notAfterMs() - now > window) {
            return error(422, "EXPIRED", "notAfterMs is past, or further out than " + window
                    + " ms");
        }
        AssetControlsV1 controls = ControlViews.Pair.decode(at(chain, ControlViews.CONTROLS,
                command.vaultId().bytes()).payload()).first().map(AssetControlsV1::decode).orElseThrow();
        if (!AssetControls.authorized(command.action(), controls, signers)) {
            return error(422, "NOT_AUTHORIZED", "the signatures do not meet the threshold of the action's current"
                    + " authority (its role holder or the admin; both admins for ROTATE_ADMIN)");
        }
        AppQueryResult receipt = query(chain, ControlViews.ISSUER_RECEIPT,
                ControlViews.receiptRequest(command.vaultId(), command.commandId()));
        if (PaymentsViewQueries.decodeSingle(receipt.payload()).isPresent()) {
            return error(409, "ALREADY_USED", "this command id already has a receipt on this vault");
        }
        byte[] encoded = message.encode();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chainId", chain.id());
        out.put("topic", IssuerCommandV1.TOPIC);
        out.put("bodyHex", HEX.formatHex(encoded));
        out.put("vaultId", command.vaultId().hex());
        out.put("commandId", command.commandId().hex());
        out.put("action", ControlsJson.action(command.action()));
        out.put("signers", signers.stream().map(HEX::formatHex).toList());
        out.put("notAfterMs", command.notAfterMs());
        out.put("checkedAtMs", now);
        out.put("submitPath", "app-chain/chains/" + encode(chain.id()) + "/messages");
        out.put("submitBody", Map.of("topic", IssuerCommandV1.TOPIC, "bodyHex", HEX.formatHex(encoded)));
        return ok(out);
    }

    // ------------------------------------------------------------------ open vault (ADR-065)

    static final String DEDICATED = "DEDICATED";
    static final String LANE = "LANE";
    static final String UNLISTED = "UNLISTED";

    /** ADR-065: the user actions this chain executes; the two open-vault ones only with an open vault (I55). */
    private static Set<String> actions(Chain chain) {
        if (chain.info().openVault().isEmpty()) return AssetPaymentsContract.ACTIONS;
        Set<String> all = new java.util.TreeSet<>(AssetPaymentsContract.ACTIONS);
        all.addAll(AssetPaymentsContract.OPEN_VAULT_ACTIONS);
        return all;
    }

    /**
     * The advisory pre-check of a signed {@code CLAIM_DEPOSIT} or {@code RELEASE_DEPOSIT}: the ledger's own verdict on
     * the record for this signer at one committed snapshot (D8, D9, D16), so a client never submits one the ledger
     * would reject at this height. The ledger decides again at block time.
     */
    private DomainApiResponse depositActionRefusal(Chain chain, WalletAuthorizer.Authorized authorized) {
        if (authorized.grant().isPresent()) {
            return error(409, "OWNER_ONLY", authorized.envelope().action() + " is never signed by a session");
        }
        Hash32 depositId;
        try {
            depositId = PaymentsBodies.DepositRef.decode(authorized.envelope().body()).depositId();
        } catch (IllegalArgumentException invalid) {
            return error(422, "BAD_BODY", "the body is not [deposit_id]");
        }
        OpenVaultViews.DepositActions actions = OpenVaultViews.DepositActions.decode(at(chain,
                OpenVaultViews.DEPOSIT_ACTIONS, OpenVaultViews.depositActionsRequest(depositId,
                        Optional.of(authorized.envelope().accountId()))).payload());
        String refusal = authorized.envelope().action().equals(AssetPaymentsContract.CLAIM_DEPOSIT)
                ? actions.claim() : actions.release();
        if (refusal.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", refusal);
        out.put("message", "the ledger would reject this " + authorized.envelope().action() + " now: " + refusal);
        out.put("blockedBy", List.of(refusal));
        return respond(409, out);
    }

    /** Where a deposit of an asset goes (D7, D13): its dedicated vault, its listed lane, or the open vault, held. */
    private record Target(RegistryEntryV1 entry, String resolution, DomainApiResponse failure) { }

    private Target target(Chain chain, AssetId asset) {
        Optional<RegistryEntryV1> dedicated = chain.vault(GatewayIds.vaultId(chain.domainId(), asset,
                GatewayIds.DEDICATED_ORDINAL));
        if (dedicated.isPresent()) return new Target(dedicated.get(), DEDICATED, null);
        if (asset.isAda()) {
            return new Target(null, null, error(404, "UNKNOWN_VAULT", "this chain has no ADA vault"));
        }
        Hash32 laneId = GatewayIds.laneId(chain.domainId(), asset);
        Optional<RegistryEntryV1> lane = chain.vault(laneId);
        if (lane.isPresent()) return new Target(lane.get(), LANE, null);
        // An unlisted token goes to the open vault, whose pins come with the INFO view (D13).
        Optional<PaymentsViewQueries.OpenVaultView> open = chain.info().openVault();
        if (open.isEmpty()) {
            return new Target(null, null, error(404, "UNLISTED_ASSET", "this asset is not listed, and this chain has "
                    + "no open vault to hold it"));
        }
        return new Target(new RegistryEntryV1(laneId, asset, open.get().scriptHash(), open.get().address(),
                PaymentsRecords.AssetStatus.ACTIVE, 0, 0, "", 0), UNLISTED, null);
    }

    /** A target's view: the registry entry's, or for an unlisted token its lane id and asset with no listing. */
    private Map<String, Object> targetView(Chain chain, Target target) {
        if (!target.resolution().equals(UNLISTED)) return entryView(chain, target.entry());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("vaultId", target.entry().vaultId().hex());
        view.put("asset", assetView(target.entry().asset()));
        view.put("ticker", null);
        view.put("decimals", null);
        view.put("status", null);
        view.put("kind", LANE);
        view.put("listing", null);
        return view;
    }

    /** ADR-072 D6: each dedicated vault's unmet readiness gates at the INFO point; an empty list is a ready vault. */
    private Map<Hash32, List<String>> readiness(Chain chain) {
        return PaymentsViewQueries.decodeReadiness(at(chain, PaymentsViewQueries.READINESS, new byte[0]).payload());
    }

    /**
     * ADR-072 D8: the gateway's readiness, ready once every dedicated vault is, with the unmet gates by vault; whether
     * this node offers deposits (its reference outpoints are verified) and, when it has one, its deployment manifest's
     * digest and path.
     */
    private static Map<String, Object> gatewayView(Map<Hash32, List<String>> readiness, Deployment deployment) {
        Map<String, Object> unmet = new LinkedHashMap<>();
        readiness.forEach((vaultId, gates) -> {
            if (!gates.isEmpty()) unmet.put(vaultId.hex(), gates);
        });
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ready", unmet.isEmpty());
        view.put("unmet", unmet);
        view.put("depositsOffered", deployment.unverified().isEmpty());
        view.put("roles", deployment.roles().orElse(null));
        deployment.unverified().ifPresent(reason -> view.put("depositsNotOffered", reason));
        if (deployment.manifest().isPresent()) {
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("digest", ExitManifestV1.digest(deployment.manifest().get()));
            manifest.put("path", ExitManifestV1.PATH);
            view.put("manifest", manifest);
        } else {
            view.put("manifest", null);
        }
        return view;
    }

    /**
     * ADR-072 D8: this node's deployment, from the manifest inputs its settlement executor publishes: why it does not
     * offer deposits ({@code unverified}, empty once its reference outpoints are verified), and its manifest.
     */
    record Deployment(Optional<String> unverified, Optional<String> manifest, Optional<String> manifestRefusal,
                      Optional<Map<String, Object>> roles) {
    }

    private Deployment deploymentOf(Chain chain) {
        Optional<String> document = context.queryService().effectDocument(chain.id(), ExitManifestV1.INPUTS_DOCUMENT);
        Optional<Map<String, Object>> roles = Optional.empty();
        try {
            Optional<String> rolesDocument = context.queryService().effectDocument(chain.id(),
                    ExitManifestV1.ROLES_DOCUMENT);
            if (rolesDocument.isPresent()) {
                roles = Optional.of(json.readValue(rolesDocument.get(),
                        new com.fasterxml.jackson.core.type.TypeReference<java.util.TreeMap<String, Object>>() { }));
            }
        } catch (java.io.IOException malformed) {
            roles = Optional.empty();
        }
        if (document.isEmpty()) {
            String reason = "this node's settlement executor publishes no gateway settings";
            return new Deployment(Optional.of(reason), Optional.empty(), Optional.of(reason), roles);
        }
        Map<String, String> inputs;
        try {
            inputs = json.readValue(document.get(), new com.fasterxml.jackson.core.type.TypeReference<
                    java.util.TreeMap<String, String>>() { });
        } catch (java.io.IOException malformed) {
            String reason = "this node's settlement executor publishes unreadable gateway settings";
            return new Deployment(Optional.of(reason), Optional.empty(), Optional.of(reason), roles);
        }
        List<String> missing = ExitManifestV1.missing(inputs);
        Optional<String> unverified = missing.isEmpty() ? Optional.empty() : Optional.of("the reference-script"
                + " outpoints are not verified on this node (" + String.join(", ", missing) + "); gateway verify"
                + " writes them");
        PaymentsViewQueries.DataAvailabilityView da = PaymentsViewQueries.DataAvailabilityView.decode(
                at(chain, PaymentsViewQueries.DATA_AVAILABILITY, new byte[0]).payload());
        try {
            return new Deployment(unverified, Optional.of(ExitManifestV1.json(inputs,
                    new ExitManifestV1.DataAvailability(da.mode(), da.checkpointIntervalBlocks()))), Optional.empty(),
                    roles);
        } catch (IllegalArgumentException incomplete) {
            return new Deployment(unverified, Optional.empty(), Optional.of(incomplete.getMessage()), roles);
        }
    }

    /** ADR-072 D8: {@code payments/deployment}, this node's {@code yano-x-exit-manifest/v1}. */
    private DomainApiResponse deployment(Chain chain) {
        Deployment deployment = deploymentOf(chain);
        if (deployment.manifest().isEmpty()) {
            return error(404, "NO_DEPLOYMENT_MANIFEST", "this node has no deployment manifest: "
                    + deployment.manifestRefusal().orElse("unknown"));
        }
        try {
            return ok(json.readValue(deployment.manifest().get(), new com.fasterxml.jackson.core.type.TypeReference<
                    LinkedHashMap<String, Object>>() { }));
        } catch (java.io.IOException unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    /** A lane: a native asset's registry entry under {@code laneId(asset)}, ordinal 1 (D2). */
    private static boolean isLane(Chain chain, RegistryEntryV1 entry) {
        return !entry.asset().isAda() && entry.vaultId().equals(GatewayIds.laneId(chain.domainId(), entry.asset()));
    }

    private static boolean isDedicated(Chain chain, Hash32 vaultId) {
        return chain.vault(vaultId).filter(entry -> !isLane(chain, entry)).isPresent();
    }

    /**
     * {@link #vaultView} with ADR-065 D13's {@code kind} and {@code listing}: dedicated vaults and the open vault's
     * genesis lanes are {@code GENESIS}; any other lane was listed by {@code ASSET_REGISTER} at its
     * {@code addedAtHeight}.
     */
    private static Map<String, Object> entryView(Chain chain, RegistryEntryV1 vault) {
        Map<String, Object> view = vaultView(vault);
        boolean lane = isLane(chain, vault);
        view.put("kind", lane ? LANE : DEDICATED);
        boolean genesis = !lane || chain.info().openVault()
                .filter(open -> open.genesisLanes().contains(vault.vaultId())).isPresent();
        Map<String, Object> listing = new LinkedHashMap<>();
        listing.put("source", genesis ? "GENESIS" : "GOVERNED");
        listing.put("height", vault.addedAtHeight());
        view.put("listing", listing);
        return view;
    }

    private byte[] depositKey(Chain chain, Hash32 depositId) {
        return new DepositAdmission(AssetPaymentsContract.PREFIX, chain.info().depositObserverId(),
                ignored -> Optional.empty()).recordKey(depositId);
    }

    private OpenState openState(Chain chain) {
        return new OpenState(chain);
    }

    /**
     * ADR-065: the open vault's committed state for one response, read in one snapshot at the chain's INFO point:
     * the credit gate, the exit-mode freeze, and each lane's recorded floor with the ledger's D6 verdict.
     */
    private final class OpenState {
        private final Chain chain;
        private final AppQueryResult result;
        private final OpenVaultViews.OpenVaultState state;
        private final PaymentsRecords.OpenVaultGateV1 gate;

        OpenState(Chain chain) {
            this.chain = chain;
            if (chain.info().openVault().isPresent()) {
                this.result = at(chain, OpenVaultViews.OPEN_VAULT_STATE, new byte[0]);
                this.state = OpenVaultViews.OpenVaultState.decode(result.payload());
            } else {
                // A dedicated-only chain has no open-vault state; its freeze is one fact, read at INFO's point.
                this.result = at(chain, OpenVaultQueries.EXIT_MODE, new byte[0]);
                byte[] exit = result.payload();
                this.state = new OpenVaultViews.OpenVaultState(Optional.empty(),
                        exit.length == 0 ? Optional.empty() : Optional.of(exit), List.of(), Optional.empty());
            }
            this.gate = state.gate().map(PaymentsRecords.OpenVaultGateV1::decode)
                    .orElse(PaymentsRecords.OpenVaultGateV1.NONE);
        }

        boolean frozen() {
            return state.exitMode().isPresent();
        }

        /** The app height that recorded exit mode; 0 before. */
        long exitRecordedHeight() {
            return state.exitMode().map(PaymentsRecords.ExitModeV1::decode).map(PaymentsRecords.ExitModeV1::height)
                    .orElse(0L);
        }

        /** The frozen root's app height, once exit mode is recorded; 0 before. */
        long frozenHeight() {
            return state.exitMode().map(PaymentsRecords.ExitModeV1::decode)
                    .map(PaymentsRecords.ExitModeV1::frozenHeight).orElse(0L);
        }

        /** A lane's D6 view: its recorded floor against the continuation floor, funded, and every unmet gate. */
        Map<String, Object> laneView(Hash32 laneId) {
            Optional<OpenVaultViews.LaneState> lane = state.lane(laneId);
            BigInteger recorded = lane.map(OpenVaultViews.LaneState::floor).orElse(BigInteger.ZERO);
            BigInteger required = chain.info().openVault().map(PaymentsViewQueries.OpenVaultView::continuationFloor)
                    .orElse(BigInteger.ZERO);
            List<String> blockers = lane.map(OpenVaultViews.LaneState::blockers).orElse(List.of("LANE_NOT_LISTED"));
            Map<String, Object> floor = new LinkedHashMap<>();
            floor.put("recordedLovelace", recorded.toString());
            floor.put("requiredLovelace", required.toString());
            floor.put("proof", proof(result, chain, AssetPaymentsContract.laneFloorKey(laneId),
                    lane.flatMap(OpenVaultViews.LaneState::floorBytes).orElse(null)));
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("funded", recorded.compareTo(required) >= 0);
            view.put("floor", floor);
            view.put("creditable", blockers.isEmpty());
            view.put("creditBlockedBy", blockers);
            return view;
        }

        /** D13: the {@code openVault} block, or null when the genesis has no open vault. */
        Map<String, Object> view() {
            if (chain.info().openVault().isEmpty()) return null;
            PaymentsViewQueries.OpenVaultView open = chain.info().openVault().get();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("openVaultId", open.openVaultId().hex());
            view.put("address", open.address());
            view.put("scriptHash", HEX.formatHex(open.scriptHash()));
            view.put("backend", open.backend());
            view.put("maxLanes", open.maxLanes());
            view.put("continuationFloor", open.continuationFloor().toString());
            view.put("genesisLanes", open.genesisLanes().stream().map(Hash32::hex).toList());
            int laneCount = state.lanesBytes().map(PaymentsRecords::decodeLanes).map(List::size).orElse(0);
            view.put("laneCount", laneCount);
            view.put("lanesFull", laneCount >= open.maxLanes());
            view.put("lanesProof", proof(result, chain, AssetPaymentsContract.lanesKey(),
                    state.lanesBytes().orElse(null)));
            Map<String, Object> gateView = new LinkedHashMap<>();
            gateView.put("bootstrapped", gate.bootstrapped());
            gateView.put("anchored", gate.anchored());
            gateView.put("shardBootstrapTx", gate.shardBootstrapTx().map(Hash32::hex).orElse(null));
            gateView.put("anchorBootstrapTx", gate.anchorBootstrapTx().map(Hash32::hex).orElse(null));
            gateView.put("anchorBootstrapHeight", gate.anchorBootstrapHeight());
            gateView.put("anchorAdvanceTx", gate.anchorAdvanceTx().map(Hash32::hex).orElse(null));
            gateView.put("proof", proof(result, chain, AssetPaymentsContract.openVaultGateKey(),
                    state.gate().orElse(null)));
            view.put("gate", gateView);
            return view;
        }

        /** D16: the recorded exit-mode freeze; {@code frozen} is false (with the key's absence proof) until then. */
        Map<String, Object> exitModeView() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("frozen", frozen());
            state.exitMode().map(PaymentsRecords.ExitModeV1::decode).ifPresent(exit -> {
                view.put("txId", exit.txId().hex());
                view.put("frozenRoot", exit.frozenRoot().hex());
                view.put("frozenHeight", exit.frozenHeight());
                view.put("frozenAtMs", exit.frozenAtMs());
                view.put("height", exit.height());
            });
            view.put("proof", proof(result, chain, AssetPaymentsContract.exitModeKey(),
                    state.exitMode().orElse(null)));
            return view;
        }
    }

    // ------------------------------------------------------------------ claims

    private Map<String, Object> claimView(Chain chain, AppQueryResult result, PaymentsViewQueries.Claim claim) {
        ClaimLeafV1 leaf = ClaimLeafV1.decode(claim.leaf());
        SettlementRecords.ClaimStatusV1 status = SettlementRecords.ClaimStatusV1.decode(claim.status());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("claimId", leaf.claimId().hex());
        view.put("sequence", claim.sequence() < 0 ? null : claim.sequence());
        view.put("vaultId", leaf.vaultId().hex());
        Optional<RegistryEntryV1> vault = chain.vault(leaf.vaultId());
        vault.ifPresent(entry -> view.put("asset", assetView(entry.asset())));
        view.put("kind", leaf.kind().name());
        BigInteger amount = vault.map(entry -> leaf.value().quantityOf(entry.asset())).orElse(BigInteger.ZERO);
        view.put("amount", amount.toString());
        view.put("vaultLovelace", leaf.vaultLovelace().toString());
        view.put("recipientHex", HEX.formatHex(leaf.recipient()));
        view.put("recipientAddress", bech32(leaf.recipient()));
        view.put("reservedHeight", leaf.reservedHeight());
        view.put("reservedAtMs", leaf.reservedAtMs());
        view.put("status", status.status().name());
        // D11, ADR-066 D4: the ledger's own queue rule; a claim that never joins a settlement queue is paid by Exit.
        boolean queued = vault.map(entry -> AssetPaymentsContract.queuedForSettlement(entry.asset(), amount,
                leaf.vaultLovelace(), chain.info().minAdaPayout().longValueExact(),
                chain.info().minQueuedVaultLovelace().longValueExact())).orElse(true);
        view.put("lifecycle", switch (status.status()) {
            case RESERVED -> claim.inOpenBatch() ? "SETTLING" : queued ? "RESERVED" : "EXIT_ONLY";
            case PAID -> "PAID";
            case PAID_MISMATCH -> "PAID_MISMATCH";
        });
        view.put("l1TxId", status.resolvedTxId().map(Hash32::hex).orElse(null));
        view.put("resolvedHeight", status.status() == SettlementRecords.ClaimStatus.RESERVED ? null
                : status.resolvedHeight());
        PayoutConfirmation layout = layout(chain);
        view.put("proofs", List.of(proof(result, chain, layout.claimLeafKey(leaf.claimId()), claim.leaf()),
                proof(result, chain, layout.claimStatusKey(leaf.claimId()), claim.status())));
        return view;
    }

    /**
     * The claim an accepted withdrawal intent reserved, through the ledger's {@code intent-claim/<IntentId>} link,
     * with the link's own proof next to the claim's leaf and status proofs.
     */
    private List<Object> claimOf(Chain chain, Hash32 intentId) {
        AppQueryResult link = query(chain, PaymentsViewQueries.INTENT_CLAIM, intentId.bytes());
        Optional<byte[]> claimId = PaymentsViewQueries.decodeSingle(link.payload());
        if (claimId.isEmpty()) return List.of();
        AppQueryResult result = query(chain, PaymentsViewQueries.CLAIM, claimId.get());
        Optional<PaymentsViewQueries.Claim> claim = PaymentsViewQueries.Claim.decodeSingle(result.payload());
        if (claim.isEmpty()) return List.of();
        Map<String, Object> view = claimView(chain, result, claim.get());
        view.put("intentLinkProof", proof(link, chain, AssetPaymentsContract.intentClaimKey(intentId),
                claimId.get()));
        return List.of(view);
    }

    private Reserved reserved(Chain chain, byte[] accountId) {
        Map<Hash32, BigInteger> amounts = new LinkedHashMap<>();
        Map<Hash32, BigInteger> lovelace = new LinkedHashMap<>();
        long before = 0;
        long scanned = 0;
        long height = -1;
        boolean complete = false;
        for (int page = 0; page < RESERVED_PAGES; page++) {
            AppQueryResult result = query(chain, PaymentsViewQueries.CLAIMS_OF, PaymentsViewQueries
                    .claimsOfRequest(accountId, before, PaymentsViewQueries.MAX_CLAIMS_PER_PAGE));
            if (height < 0) height = result.committedHeight();
            PaymentsViewQueries.ClaimsPage claims = PaymentsViewQueries.ClaimsPage.decode(result.payload());
            scanned += claims.scanned();
            for (PaymentsViewQueries.Claim claim : claims.claims()) {
                if (SettlementRecords.ClaimStatusV1.decode(claim.status()).status()
                        != SettlementRecords.ClaimStatus.RESERVED) {
                    continue;
                }
                ClaimLeafV1 leaf = ClaimLeafV1.decode(claim.leaf());
                chain.vault(leaf.vaultId()).ifPresent(vault -> amounts.merge(leaf.vaultId(),
                        leaf.value().quantityOf(vault.asset()), BigInteger::add));
                lovelace.merge(leaf.vaultId(), leaf.vaultLovelace(), BigInteger::add);
            }
            if (claims.nextBefore() == 0) {
                complete = true;
                break;
            }
            before = claims.nextBefore();
        }
        return new Reserved(amounts, lovelace, height, complete, scanned);
    }

    private record Reserved(Map<Hash32, BigInteger> amounts, Map<Hash32, BigInteger> lovelaces, long height,
                            boolean complete, long scanned) {
        BigInteger amount(Hash32 vaultId) {
            return amounts.getOrDefault(vaultId, BigInteger.ZERO);
        }

        BigInteger lovelace(Hash32 vaultId) {
            return lovelaces.getOrDefault(vaultId, BigInteger.ZERO);
        }
    }

    // ------------------------------------------------------------------ chain facts

    /**
     * The chain's committed payments info, decoded once per request, with where the ledger lives on it (ADR-066 D8 item
     * 4): its key layout, standalone or a composite component's, and the topic its intents are submitted on.
     */
    private record Chain(String id, AppQueryResult result, PaymentsViewQueries.Info info, IntentEnvelopeV1.Domain domain,
                         Hash32 domainId, String profileId, long profileVersion, ProofKeyLayout layout,
                         String ingressTopic) {
        Optional<RegistryEntryV1> vault(Hash32 vaultId) {
            return info.vaults().stream().filter(vault -> vault.vaultId().equals(vaultId)).findFirst();
        }
    }

    /**
     * The chain's payments ledger: the chain's state machine when it is {@code asset-payments}, else the one active
     * {@code asset-payments} component of its committed composite profile, read through its scoped query paths
     * (ADR-066 D8 item 4). Empty when the chain runs neither, or more than one payments component.
     */
    private Optional<Chain> chain(String chainId) {
        Optional<AppQueryResult> standalone = infoAt(chainId, PaymentsViewQueries.INFO);
        if (standalone.isPresent() && AssetPaymentsContract.STATE_MACHINE_ID.equals(
                standalone.get().stateMachineId())) {
            return Optional.of(chain(chainId, standalone.get(), ProofKeyLayout.standalone(),
                    AssetPaymentsContract.INTENT_TOPIC));
        }
        Optional<AppQueryResult> profile = infoAt(chainId, PaymentsComponent.ACTIVE_PROFILE);
        if (profile.isEmpty()) return Optional.empty();
        List<PaymentsComponent> components;
        try {
            components = PaymentsComponent.active(profile.get().payload(), profile.get().committedHeight());
        } catch (IllegalArgumentException malformed) {
            throw new DomainApiException(DomainApiException.Code.FAILED, malformed.getMessage(), malformed);
        }
        if (components.size() != 1) return Optional.empty();
        PaymentsComponent component = components.getFirst();
        ProofKeyLayout layout = ProofKeyLayout.composite(component.componentId());
        Optional<AppQueryResult> info = infoAt(chainId, layout.queryPath(PaymentsViewQueries.INFO));
        // Codex N16: the component is resolved from the profile at the INFO read's committed point, or not at all.
        if (info.isPresent() && (info.get().committedHeight() != profile.get().committedHeight()
                || !Arrays.equals(info.get().stateRoot(), profile.get().stateRoot()))) {
            throw new Moved();
        }
        return info.map(result -> chain(chainId, result, layout, component.ingressTopic()));
    }

    /** A committed read that is empty when the chain does not answer {@code path}. */
    private Optional<AppQueryResult> infoAt(String chainId, String path) {
        try {
            return Optional.of(context.queryService().query(chainId, path, new byte[0]));
        } catch (AppQueryException failure) {
            if (failure.code() == AppQueryException.Code.UNSUPPORTED) return Optional.empty();
            throw translate(failure);
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            return Optional.empty();
        }
    }

    private static Chain chain(String chainId, AppQueryResult result, ProofKeyLayout layout, String ingressTopic) {
        PaymentsViewQueries.Info info = PaymentsViewQueries.Info.decode(result.payload());
        // [1, domain_id, address_network_id, network_magic, chain_id, genesis_id, application_id, profile_id,
        //  profile_version, settings_digest] (PaymentsRecords.DomainRecordV1)
        List<DataItem> items = AssetCbor.decodeArray(info.domainRecord(), 10).getDataItems();
        IntentEnvelopeV1.Domain domain = new IntentEnvelopeV1.Domain(AssetCbor.uintLong(items.get(3)),
                (int) AssetCbor.uintLong(items.get(2)), AssetCbor.text(items.get(4), 64),
                Hash32.of(AssetCbor.bytes(items.get(5), 32, 32)), AssetCbor.text(items.get(6), 64));
        return new Chain(chainId, result, info, domain, Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)),
                AssetCbor.text(items.get(7), 64), AssetCbor.uintLong(items.get(8)), layout, ingressTopic);
    }

    private Optional<PaymentsViewQueries.Account> committedAccount(Chain chain, byte[] accountId,
                                                                   Map<String, Optional<PaymentsViewQueries.Account>>
                                                                           cache) {
        return cache.computeIfAbsent(HEX.formatHex(accountId), ignored -> Optional.of(PaymentsViewQueries.Account
                .decode(query(chain, PaymentsViewQueries.ACCOUNT, accountId.clone()).payload())));
    }

    private record Beneficiary(DepositDatumV1 datum, DomainApiResponse failure) { }

    /**
     * The deposit datum for a depositing wallet: the refund address and key are the depositor's; the beneficiary is
     * the depositor's own account unless another registered account is named. An unregistered beneficiary is refused,
     * because its deposit would be recorded uncredited and leave only through a governed sweep (D6, D8d).
     */
    private Beneficiary beneficiary(Chain chain, byte[] depositor, Optional<String> account) {
        CardanoCredential credential;
        try {
            credential = CardanoCredential.fromAddress(depositor);
        } catch (IllegalArgumentException unsupported) {
            return new Beneficiary(null, error(422, "UNSUPPORTED_ADDRESS",
                    "the depositing address must have a key payment credential"));
        }
        if (credential.kind() != CardanoCredential.Kind.PAYMENT_KEY) {
            return new Beneficiary(null, error(422, "UNSUPPORTED_ADDRESS",
                    "the depositing address must be a payment address, not a reward address"));
        }
        if (credential.addressNetworkId() != chain.domain().addressNetworkId()) {
            return new Beneficiary(null, error(422, "WRONG_NETWORK", "the address is on another Cardano network"));
        }
        byte[] beneficiary = account.map(value -> PaymentsIntentJson.parseHex(value, 28))
                .orElseGet(() -> WalletAuthorizer.accountId(credential));
        PaymentsViewQueries.Account view = PaymentsViewQueries.Account.decode(
                query(chain, PaymentsViewQueries.ACCOUNT, beneficiary).payload());
        if (view.record().isEmpty()) {
            return new Beneficiary(null, error(409, "ACCOUNT_NOT_REGISTERED",
                    "register the beneficiary account first: a deposit to an unregistered account is not credited"));
        }
        if (depositor.length > DepositDatumV1.MAX_REFUND_ADDRESS_BYTES) {
            return new Beneficiary(null, error(422, "UNSUPPORTED_ADDRESS", "the refund address is too long"));
        }
        DepositDatumV1 datum = new DepositDatumV1(beneficiary, depositor, credential.keyHash());
        // The deposit observer drops a deposit whose datum is outside its bounds; never hand out such a datum.
        AssetPaymentsSettings.DatumBounds bounds = chain.info().depositDatumBounds();
        if (!bounds.admits(datum.encode(), DEPOSIT_DATUM_DEPTH)) {
            return new Beneficiary(null, error(422, "DATUM_TOO_LARGE", "the deposit datum for this refund address is "
                    + datum.encode().length + " bytes; the deposit observer reads at most " + bounds.maxBytes()
                    + " bytes and depth " + bounds.maxDepth() + ". Deposit from a shorter address"));
        }
        return new Beneficiary(datum, null);
    }

    private PayoutConfirmation layout(Chain chain) {
        String observer = chain.info().payoutObserverId().isEmpty() ? "payouts" : chain.info().payoutObserverId();
        return new PayoutConfirmation(AssetPaymentsContract.PREFIX, observer, chain.domainId(), 0,
                ignored -> Optional.empty());
    }

    /**
     * ADR-061 D6: a CIP-113 vault credits only an origin-bound programmable deposit, a transfer into its smart wallet
     * that {@code ProgrammableDepositBuilder} builds against the live wiring. The native instructions and builder
     * here produce the three-field datum that its admission records as malformed, so they refuse such a vault.
     */
    private DomainApiResponse programmableVault(RegistryEntryV1 vault) {
        if (vault.custody().isEmpty()) return null;
        return error(409, "PROGRAMMABLE_VAULT", "this vault holds CIP-113 programmable tokens; build the deposit as "
                + "an origin-bound transfer into its smart wallet (ProgrammableDepositBuilder, ADR-061 D6)");
    }

    /**
     * D5: the observer credits a vault's deposit only from its {@code activeFromSlot}. A vault active from slot 0 is
     * always active; any later activation needs a known tip at or past it.
     */
    private static Map<String, Object> errorBody(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        body.put("status", status);
        return body;
    }

    private static Map<String, Object> notActive(RegistryEntryV1 vault, OptionalLong tip) {
        if (vault.activeFromSlot() == 0) return null;
        if (tip.isPresent() && tip.getAsLong() >= vault.activeFromSlot()) return null;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "VAULT_NOT_ACTIVE");
        body.put("message", tip.isEmpty()
                ? "this node does not know its L1 tip, so it cannot tell whether the vault is active yet"
                : "the vault credits deposits from L1 slot " + vault.activeFromSlot() + "; the tip is "
                + tip.getAsLong());
        body.put("activeFromSlot", vault.activeFromSlot());
        body.put("status", 409);
        return body;
    }

    private OptionalLong tipSlot() {
        try {
            return OptionalLong.of(context.l1Transactions().tipSlot());
        } catch (RuntimeException unavailable) {
            return OptionalLong.empty();
        }
    }

    /** A committed read of the ledger's query {@code path}, scoped to its component on a composite chain. */
    private AppQueryResult query(Chain chain, String path, byte[] params) {
        try {
            return context.queryService().query(chain.id(), chain.layout().queryPath(path), params);
        } catch (AppQueryException failure) {
            throw translate(failure);
        }
    }

    /**
     * A committed read at the chain's INFO point: the same height and state root, or {@link Moved}, so the route is
     * read again (ADR-065 D13: registry, floors, gate, freeze and records of one response share one committed point).
     */
    private AppQueryResult at(Chain chain, String path, byte[] params) {
        AppQueryResult result = query(chain, path, params);
        if (result.committedHeight() != chain.result().committedHeight()
                || !Arrays.equals(result.stateRoot(), chain.result().stateRoot())) {
            throw new Moved();
        }
        return result;
    }

    /** The chain committed between two reads of one response. */
    private static final class Moved extends RuntimeException {
        /** Set when the reads were at one point and still disagree: not movement, an internal error. */
        final String inconsistency;

        Moved() {
            this(null);
        }

        Moved(String inconsistency) {
            super(inconsistency == null ? "the committed point moved" : inconsistency, null, false, false);
            this.inconsistency = inconsistency;
        }
    }

    static DomainApiException translate(AppQueryException failure) {
        DomainApiException.Code code = switch (failure.code()) {
            case INVALID_REQUEST, REQUEST_TOO_LARGE -> DomainApiException.Code.INVALID_REQUEST;
            case UNSUPPORTED -> DomainApiException.Code.NOT_FOUND;
            case BUSY -> DomainApiException.Code.BUSY;
            case TIMEOUT -> DomainApiException.Code.TIMEOUT;
            case RESULT_TOO_LARGE -> DomainApiException.Code.RESULT_TOO_LARGE;
            case UNAVAILABLE -> DomainApiException.Code.UNAVAILABLE;
            case FAILED -> DomainApiException.Code.FAILED;
        };
        return new DomainApiException(code, "payments query failed", failure);
    }

    // ------------------------------------------------------------------ JSON

    private static Map<String, Object> vaultView(RegistryEntryV1 vault) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("vaultId", vault.vaultId().hex());
        view.put("asset", assetView(vault.asset()));
        view.put("ticker", vault.ticker());
        view.put("decimals", vault.decimals());
        view.put("status", vault.status().name());
        // ADR-061 D14: ISSUER_CONTROLLED marks a CIP-113 asset, whose policy can never be listed as a lane (065-D6).
        List<String> labels = new ArrayList<>(vault.trustLabels().stream().map(Enum::name).toList());
        // ADR-066 D9: the powers the asset declared at genesis; the controls route shows what is still set.
        vault.controls().ifPresent(declared -> PaymentsRecords.TrustLabel.controls(declared.powers())
                .forEach(label -> labels.add(label.name())));
        view.put("trustLabels", labels);
        return view;
    }

    static Map<String, Object> assetView(AssetId asset) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("policyId", HEX.formatHex(asset.policyId()));
        view.put("assetName", HEX.formatHex(asset.assetName()));
        view.put("unit", asset.isAda() ? "lovelace" : HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName()));
        view.put("ada", asset.isAda());
        return view;
    }

    private static Map<String, Object> committed(AppQueryResult result) {
        return Map.of("height", result.committedHeight(), "stateRoot", HEX.formatHex(result.stateRoot()));
    }

    private static Map<String, Object> proof(Chain chain, byte[] key, byte[] value) {
        return proof(chain.result(), chain, key, value);
    }

    /**
     * One state fact: its physical key (a composite component's key of the ledger's {@code localKey}, ADR-066 D8 item
     * 4), its value (null when absent) and the host route that proves it at this height.
     */
    private static Map<String, Object> proof(AppQueryResult result, Chain chain, byte[] localKey, byte[] value) {
        String chainId = chain.id();
        byte[] key = chain.layout().physicalKey(localKey);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("keyHex", HEX.formatHex(key));
        view.put("valueHex", value == null ? null : HEX.formatHex(value));
        view.put("height", result.committedHeight());
        view.put("proofPath", "app-chain/chains/" + encode(chainId) + "/state/proof/" + HEX.formatHex(key)
                + "?height=" + result.committedHeight());
        return view;
    }

    private static String bech32(byte[] raw) {
        try {
            return new Address(raw).toBech32();
        } catch (RuntimeException notShelley) {
            return null;
        }
    }

    private static AssetAccounts keys() {
        return new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { throw new UnsupportedOperationException(); }
            @Override public void delete(byte[] key) { throw new UnsupportedOperationException(); }
        });
    }

    private DomainApiResponse ok(Object value) {
        return respond(200, value);
    }

    private DomainApiResponse error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message == null ? code : message);
        return respond(status, body);
    }

    private DomainApiResponse respond(int status, Object value) {
        try {
            return new DomainApiResponse(status, DomainApiMediaType.JSON, json.writeValueAsBytes(value));
        } catch (DomainApiException tooLarge) {
            throw tooLarge;
        } catch (Exception failure) {
            throw new DomainApiException(DomainApiException.Code.FAILED, "cannot encode payments response", failure);
        }
    }

    private JsonNode body(DomainApiRequest request) {
        if (request.method() != DomainHttpMethod.POST) throw new BadRequest("METHOD", "POST is required");
        try {
            JsonNode node = json.readTree(request.body());
            if (node == null || !node.isObject()) throw new BadRequest("INVALID_JSON", "a JSON object is required");
            return node;
        } catch (BadRequest invalid) {
            throw invalid;
        } catch (Exception malformed) {
            throw new BadRequest("INVALID_JSON", "the request body is not valid JSON");
        }
    }

    // ------------------------------------------------------------------ parameters

    private static byte[] accountId(DomainApiRequest request) {
        try {
            return PaymentsIntentJson.parseHex(request.pathParameters().get("account_id"), 28);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest("INVALID_ACCOUNT_ID", "account id must be 28 bytes of hex");
        }
    }

    private static byte[] verifier(DomainApiRequest request) {
        try {
            return PaymentsIntentJson.parseHex(request.pathParameters().get("verifier"), 28);
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest("INVALID_VERIFIER", "verifier must be its 28-byte key hash in hex");
        }
    }

    /** ADR-065 D13: an asset unit, {@code lovelace} or the policy id (28 bytes) and asset name (0-32 bytes) in hex. */
    static AssetId unit(String unit) {
        if ("lovelace".equals(unit)) return AssetId.ADA;
        if (unit == null || !unit.matches("[0-9a-fA-F]{56}(?:[0-9a-fA-F]{2}){0,32}")) {
            throw new BadRequest("INVALID_UNIT", "unit is lovelace, or the policy id (28 bytes) and the asset name "
                    + "(0-32 bytes) in hex");
        }
        String lower = unit.toLowerCase(Locale.ROOT);
        return AssetId.ofHex(lower.substring(0, 56), lower.substring(56));
    }

    private static Hash32 hash(DomainApiRequest request, String name) {
        try {
            return Hash32.of(PaymentsIntentJson.parseHex(request.pathParameters().get(name), 32));
        } catch (IllegalArgumentException invalid) {
            throw new BadRequest("INVALID_" + name.toUpperCase(Locale.ROOT), name + " must be 32 bytes of hex");
        }
    }

    /**
     * J2: an unsigned integer field, a JSON integer or a decimal string, never a fraction or an exponent form
     * ({@code 0.5} is refused rather than read as 0). Only the syntax is checked here: its range is the caller's to
     * check, so a well-formed value of any length (H7) is out of range (422), never malformed (400).
     */
    static BigInteger unsigned(JsonNode body, String field) {
        JsonNode value = body.path(field);
        String digits = value.isIntegralNumber() ? value.bigIntegerValue().toString()
                : value.isTextual() ? value.asText() : "";
        if (!digits.matches("0|[1-9][0-9]*")) {
            throw new BadRequest("INVALID_" + field.toUpperCase(Locale.ROOT), field + " must be a non-negative"
                    + " integer, as a JSON integer or a decimal string");
        }
        return new BigInteger(digits);
    }

    private DomainApiResponse outOfRange(String field) {
        return error(422, "OUT_OF_RANGE", field + " is 0..2^63-1 (9223372036854775807): the ledger stores no larger"
                + " value, so a message carrying one would never be accepted");
    }

    private static String text(JsonNode body, String field) {
        return PaymentsIntentJson.text(body, field);
    }

    private static Optional<String> single(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        if (values == null || values.isEmpty()) return Optional.empty();
        if (values.size() != 1) throw new BadRequest("INVALID_" + name.toUpperCase(Locale.ROOT), name + " is single");
        return Optional.of(values.getFirst());
    }

    private static long longParameter(Map<String, List<String>> query, String name, long fallback, long max) {
        return single(query, name).map(value -> parseLong(value, name, 0, max)).orElse(fallback);
    }

    private static long parseLong(String value, String name, long min, long max) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < min || parsed > max) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException | NullPointerException invalid) {
            throw new BadRequest("INVALID_" + name.toUpperCase(Locale.ROOT), name + " must be an integer in range");
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static DomainApiRoute route(String id, DomainHttpMethod method, String suffix) {
        return new DomainApiRoute(id, method, BASE + suffix, DomainApiAccess.READ);
    }

    /** A request error with a stable code, rendered as a 400 JSON body. */
    private static final class BadRequest extends IllegalArgumentException {
        final String code;

        BadRequest(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
