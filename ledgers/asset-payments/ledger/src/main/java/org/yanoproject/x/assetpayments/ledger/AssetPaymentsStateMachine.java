package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.assetpayments.contracts.OpenVaultQueries;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AccountRecordV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.AssetValue;
import org.yanoproject.x.assets.contracts.CardanoAddresses;
import org.yanoproject.x.assets.contracts.ClaimKind;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Cip113Wiring;
import org.yanoproject.x.assets.contracts.Cip113WiringClaimV1;
import org.yanoproject.x.assets.contracts.ProgrammableDepositAdmission;
import org.yanoproject.x.assets.contracts.ProgrammableDepositClaimV1;
import org.yanoproject.x.assets.contracts.ProgrammableDepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitModeObservationV1;
import org.yanoproject.x.assets.contracts.ExitThreadPlacementV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1;
import org.yanoproject.x.assets.contracts.ForcedWithdrawalObservationV1;
import org.yanoproject.x.assets.contracts.OpenDepositClaimV1;
import org.yanoproject.x.assets.contracts.ShardBootstrapObservationV1;
import org.yanoproject.x.assets.contracts.DomainStatusV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.SequencedL1Observation;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.EffectLimitExceededException;
import org.yanoproject.x.framework.api.appchain.effects.EffectResult;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionScalars;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.CoseSign1Verifier;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthException;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.WalletSignatureBatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The #109 multi-asset payment ledger (ADR-059 D14): a genesis asset registry, accounts owned by
 * Cardano wallet credentials, session grants, transfers, owner rotation, deposit credit from
 * finalized L1 observations, withdrawal reservation (D7), payout confirmation (D10), and the threshold-governed
 * asset lifecycle and domain {@code PAUSE} / {@code RESUME} ({@link PaymentsGovernance}), and the escape hatch's
 * forced-withdrawal requests (below).
 *
 * <p><b>Inputs.</b> User intents are the bodies of ordinary messages on
 * {@link AssetPaymentsContract#INTENT_TOPIC} ({@link PaymentsMessageV1}). Governed commands are privileged member
 * submissions on {@link PaymentsGovernanceV1#TOPIC}, decided once the membership epoch's threshold approves the exact
 * command bytes. Deposits are credited
 * only from {@code ~l1/<deposit-observer-id>} observations in a finalized block, through
 * {@link DepositAdmission} and {@link AssetAccounts} in the same transition (D6, I1). No command
 * creates value (I3). Claims are confirmed only from {@code ~l1/<payout-observer-id>}
 * observations, through {@link PayoutConfirmation} (D10, I12, I18): {@code RESERVED → PAID} on a
 * thread-authenticated payout that matches, a recorded no-op for an already-paid claim, and
 * {@code PAID_MISMATCH} with the domain status leaf moved to {@code HALTED} otherwise. Genesis
 * writes that status leaf {@code ACTIVE} with the configured exit delay (D8a).
 *
 * <p><b>Withdrawals</b> (D7, D11). An owner-signed {@code REQUEST_WITHDRAWAL} checks feasibility (the recipient is
 * {@link CardanoAddresses#payableRecipient payable} on the domain's network, an ADA claim or a credit-only claim is at
 * least {@code min-ada-payout}, a token claim's {@code vaultLovelace} is at most {@code min(credit,
 * payout-lovelace-cap)}, the balances cover it), moves the amount from available to reserved, and writes the
 * immutable {@link ClaimLeafV1} at {@code claim/<ClaimId>} with a {@code RESERVED} status, all in the intent's staged
 * transition. Its {@code ClaimId} binds the account (the withdrawal key) and a dense claim sequence. On a chain with
 * effects, the claim joins its shard's queue (a token claim only when its {@code vaultLovelace} reaches
 * {@code settlement.min-queued-vault-lovelace}; below it the claim is paid by {@code Exit} only, D11); a queue emits
 * one {@code asset.settlement.batch} effect
 * ({@code APP_FINAL}, {@code CHAIN}) of at most {@code settlement.batch-size} claims (and at most what fits the
 * chain's effect payload limit) when it reaches that size or its oldest claim has waited
 * {@code settlement.batch-wait-ms}. With the default wait of 0 a claim is batched in the block that reserves it; a
 * non-zero wait is judged only when a later block runs, so it needs regular traffic. Whatever result closes a batch
 * (confirmed, failed or expired), every claim of it still {@code RESERVED} in committed state is queued again: only a
 * committed payout observation takes a claim out of settlement, so a Settle included and then rolled back is batched
 * again. Effect results never change claim status (I12).
 *
 * <p><b>Determinism.</b> The only clock is the block timestamp. Every message runs against a
 * {@link StagedStore} that is committed only on success, so a rejection leaves no partial writes,
 * and nothing that a user or L1 sends can make {@code apply} throw (I2). An intent that does not
 * authenticate, has expired, or was already used writes nothing; an authenticated, unused intent
 * is recorded in the intents' replay window ({@code rw/intents/m/<IntentId>}, ADR-071 D6) and emits exactly one
 * receipt, accepted or rejected, as an outcome record once its writes are final (D14, r28: receipts are outcomes, not
 * state). The window is opened at the start of a block, records each intent in block order once its writes are
 * merged, and is closed once at the end of the block's messages: the close sweeps expired markers and writes the
 * block's one bucket, its ids sorted, so the window's writes do not depend on the order of parallel execution.
 *
 * <p><b>Open vault</b> (ADR-065). With an open vault in the genesis, the ledger also admits
 * {@code OpenDepositClaimV1} observations ({@link DepositAdmission#admitOpen}), lists lanes by the governed
 * {@code ASSET_REGISTER}, records lane top-ups in {@code ap/lane-floor/}, the open vault's shard bootstrap and the
 * 059-D8b anchor gate in {@code ap/open-vault-gate}, holds deposits of lanes that are not creditable in
 * {@code ap/held/}, and executes the owner-signed {@code CLAIM_DEPOSIT} and {@code RELEASE_DEPOSIT}. A lane is
 * creditable when its recorded top-ups reach {@code open-vault.continuation-floor}, the shard bootstrap and the anchor
 * gate are committed, and its status admits deposits (D6). Every per-vault loop visits the dedicated vaults, then
 * {@code ap/lanes}; the lanes' settlement queues are flushed round-robin from {@code ap/active-queues}. A chain
 * without an open vault writes none of these keys (I55).
 *
 * <p><b>Exit mode</b> (ADR-065 D16, 059-D8g §3). A finalized {@code asset-exit-mode-v1} observation is recorded once
 * in {@code ap/exit-mode}; from then on every intent is rejected ({@code EXIT_MODE}) and no deposit is credited.
 *
 * <p><b>Forced withdrawals</b> (D8g R3, R4; ADR-065 D18). With {@code forced.observer-id}, every finalized
 * {@code asset-forced-withdrawal-v1} request gets exactly one {@code ap/forced/<requestId>} record, whatever the domain
 * or registry status: {@code RESERVED(ClaimId)} with the claim a voluntary {@code REQUEST_WITHDRAWAL} would reserve,
 * {@code RELEASED(DepositId)} through the {@code RELEASE_DEPOSIT} transition when its {@code VaultId} field names a
 * held open-vault deposit, or {@code REJECTED(reason)}; after the exit-mode freeze every request is
 * {@code DOMAIN_FROZEN}. The token's observed burn deletes the record.
 *
 * <p><b>Asset controls</b> (ADR-066 Part A). A CIP-113 vault may declare issuer controls at genesis
 * ({@code ap/controls/}); issuer commands on {@link IssuerCommandV1#TOPIC} freeze and unfreeze accounts, force
 * transfers, pause the asset and manage the admin and roles ({@link AssetControls}). A freeze, an issuer pause and the
 * members' account hold ({@code ACCOUNT_HOLD}) refuse transfers and voluntary withdrawals only; no control decides a
 * deposit, a payout, a forced request, a forced release, exit mode or a governance command (I59, I62). A forced
 * {@code ALL} whose amount or min-ADA credit is positive but below the payout minimum is reserved and paid by
 * {@code Exit} only, never queued for a co-signed {@code Settle} (D4).
 *
 * <p><b>Kernel</b> (ADR-066 D7). Intents, and only intents, are decided by {@link AssetPaymentsKernel}, which
 * {@link #transitionKernel()} exposes for a composite component. This machine's {@code apply} keeps its structure:
 * genesis and marker pruning at block start; L1 observations, governance, issuer commands and attestations in block
 * order; each intent through the kernel's decision; the settlement flush at block end. It commits an approved plan
 * and, for a business refusal, writes the marker the kernel describes; then it emits the plan's {@code ACCEPTED} or
 * the refusal's {@code REJECTED} receipt as an outcome record (ADR-059 r28).
 *
 * <p><b>Data availability</b> (ADR-059 D8g §7, r28). {@link #publicStatePrefixes()} names the state a
 * {@code published} chain discloses ({@link AssetPaymentsContract#PUBLIC_STATE_PREFIXES}). Receipts are outcome
 * records committed by each block's entry (ADR-071 D2); every node keeps their bodies by its storage tier.
 *
 * <p><b>Diagnostics</b> (D15a). {@link #operationalStatus()} reports node-local counts of what this node executed
 * (deposits credited, uncredited or unattributed by reason, payouts paid, no-op or mismatched by reason, intents by
 * outcome, governance decisions, settlement batches), the reservation-to-{@code PAID} latency, the per-vault withdrawal
 * backlog and the domain status. A {@code RuntimeException} that a transition drops (its staged writes discarded, so
 * the chain continues, I2) is counted under {@code dropped.*} and logged at WARN; it never changes the outcome.
 */
final class AssetPaymentsStateMachine implements AppStateMachine {
    private static final Logger LOG = LoggerFactory.getLogger(AssetPaymentsStateMachine.class);
    private final AssetPaymentsSettings settings;
    private final WalletAuthorizer authorizer;
    private final long maxForwardSkewMs;
    private final byte[] domainRecord;
    private final boolean batching;
    /** The claims of one batch: {@code settlement.batch-size}, bounded by what the effect payload limit admits. */
    private final int batchCap;
    private final PaymentsViewQueries views;
    private final PaymentsGovernance governance;
    private final LedgerDiagnostics diagnostics = new LedgerDiagnostics();
    private final AppChainMembershipView membership;
    /** The genesis dedicated vault ids; every other registry entry is a lane of the open vault (ADR-065). */
    private final Set<Hash32> dedicatedIds = new HashSet<>();
    /** ADR-066: issuer commands and the D4-D6 refusals. */
    private final AssetControls controls;
    /** ADR-066 D7: the intents' kernel as the standalone driver runs it, and as a composite component runs it. */
    private final AssetPaymentsKernel intents;
    private final AssetPaymentsKernel componentKernel;
    /** ADR-067 M3: the opt-in to the parallel executor; used only when the runtime binds one. */
    private final AssetPaymentsParallelDriver parallel;
    /**
     * ADR-059 D8g §7 (r28): this node's data-availability startup check, run from {@link #init}: whether the node
     * co-signs is known only once the runtime has wired its L1 access, after construction.
     */
    private final java.util.function.Supplier<DataAvailability.Startup> startupCheck;

    AssetPaymentsStateMachine(AssetPaymentsSettings settings, long maxForwardSkewMs, boolean batching, int batchCap,
                              AppChainMembershipView membership,
                              java.util.function.Supplier<DataAvailability.Startup> startupCheck) {
        if (membership == null) {
            // Gateway readiness gates (059-D8b, ADR-065 D6): the anchor gate compares the bootstrap and the advance
            // with the genesis membership; without a membership view it could never open, so the chain refuses to
            // start rather than never credit.
            throw new IllegalArgumentException("asset-payments needs the chain's membership view: the anchor gate"
                    + " reads the genesis membership (gateway readiness gates)");
        }
        if (settings.maxIntentTtlMs() <= maxForwardSkewMs) {
            throw new IllegalArgumentException("max-intent-ttl-ms must exceed the chain's maximum forward clock skew");
        }
        if (settings.vaults().stream().anyMatch(vault -> vault.controls().isPresent())
                && settings.issuerMaxTtlMs() <= maxForwardSkewMs) {
            throw new IllegalArgumentException("controls.issuer-max-ttl-ms must exceed the chain's maximum forward"
                    + " clock skew");
        }
        this.settings = settings;
        this.maxForwardSkewMs = maxForwardSkewMs;
        this.authorizer = new WalletAuthorizer(settings.intentDomain(), settings.maxIntentTtlMs());
        this.domainRecord = settings.domainRecord().encode();
        this.batching = batching;
        if (batchCap < 1 || batchCap > settings.settlement().batchSize()) {
            throw new IllegalArgumentException("the settlement batch cap is 1..settlement.batch-size");
        }
        this.batchCap = batchCap;
        this.startupCheck = java.util.Objects.requireNonNull(startupCheck, "startupCheck");
        this.views = new PaymentsViewQueries(settings);
        this.governance = new PaymentsGovernance(membership, AssetPaymentsContract.domainStatusKey(),
                settings.retireAfterWindDownMs(), policy -> settings.cip113ParamsPolicy()
                .filter(pinned -> Arrays.equals(pinned, policy)).map(this::wiring), Optional.of(settings));
        this.membership = membership;
        settings.vaults().forEach(vault -> dedicatedIds.add(vault.vaultId()));
        this.controls = new AssetControls(settings);
        // The driver drops a failed intent itself; the component kernel reports one through the same diagnostics.
        this.intents = new AssetPaymentsKernel(this, settings, authorizer, false, (height, failure) -> { });
        this.componentKernel = new AssetPaymentsKernel(this, settings, authorizer, true,
                (height, failure) -> dropped("intent", height, failure));
        this.parallel = new AssetPaymentsParallelDriver(this);
    }

    /**
     * ADR-067 D13: the standalone ledger opts in to the parallel executor, with the replay window's bucket and meta
     * keys commit-only; a composite component stays serial (D15). Node-local: in no manifest or digest.
     */
    @Override
    public ParallelExecutionSupport parallelExecution() {
        return AssetPaymentsParallelDriver.support(settings.componentId().isEmpty());
    }

    /** The executor runs the driver handed over (tests and benchmarks). */
    long parallelRuns() {
        return parallel.runs();
    }

    /** The WARN events this node logged for its blocks (tests). */
    long diagnosticEventsRun() {
        return diagnostics.eventsRun();
    }

    /**
     * ADR-066 D7: the intents' kernel, for a composite component. It decides exactly as the standalone driver does,
     * and refuses an amount above 2^63-1 ({@code AMOUNT_UNREPRESENTABLE}) before any rule reads it (D8).
     */
    @Override
    public Optional<TransitionKernel<?, ?>> transitionKernel() {
        return Optional.of(componentKernel);
    }

    /** The user actions this chain executes: ADR-065's two only with an open vault, so I55 keeps every other chain. */
    boolean supported(String action) {
        return AssetPaymentsContract.ACTIONS.contains(action) || (settings.openVault().isPresent()
                && AssetPaymentsContract.OPEN_VAULT_ACTIONS.contains(action));
    }

    /** The ~l1 topics of the observers this ledger reads beside deposits, wiring and payouts (ADR-065). */
    private boolean gateTopic(String topic) {
        return settings.exitModeTopic().filter(topic::equals).isPresent() || forcedTopic(topic)
                || settings.shardBootstrapTopic().equals(topic) || settings.anchorTopic().equals(topic);
    }

    /** ADR-059 D8g: the forced-withdrawal observer's topic, when this chain configures a forced inbox. */
    private boolean forcedTopic(String topic) {
        return settings.forced().filter(forced -> forced.topic().equals(topic)).isPresent();
    }

    @Override
    public String id() {
        return AssetPaymentsContract.STATE_MACHINE_ID;
    }

    /**
     * ADR-066 D8 (Codex N18): the after-commit queue header ({@code ~after/head}, canonical scalars), or empty when the
     * ledger never queued an event, for the doctor's check of dropped events.
     */
    static final String AFTER_QUEUE = "asset-payments/after-queue";

    /**
     * Every query path {@link #query} serves. A composite reaches a component's queries only through the scoped
     * paths its capability manifest declares (ADR-066 D8 item 4), so this is the whole list.
     */
    static final List<String> QUERY_PATHS = List.of(
            SettlementQueries.CLAIM, SettlementQueries.DOMAIN_STATUS, SettlementQueries.CLAIM_COUNT,
            SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.DEPOSIT, SettlementQueries.REGISTRY,
            SettlementQueries.VAULT_OUTPUT, SettlementQueries.VAULT_COUNTERS, SettlementQueries.VAULT_HOLD,
            SettlementQueries.CIP113_WIRING,
            OpenVaultQueries.LANES, OpenVaultQueries.HELD, OpenVaultQueries.LANE_FLOOR,
            OpenVaultQueries.OPEN_VAULT_GATE, OpenVaultQueries.EXIT_MODE,
            PaymentsGovernanceV1.STATUS_QUERY,
            PaymentsViewQueries.INFO, PaymentsViewQueries.ACCOUNT, PaymentsViewQueries.INTENT_USED,
            PaymentsViewQueries.DATA_AVAILABILITY,
            PaymentsViewQueries.CLAIM, PaymentsViewQueries.CLAIMS_OF, PaymentsViewQueries.INTENT_CLAIM,
            PaymentsViewQueries.FORCED, PaymentsViewQueries.READINESS,
            ControlViews.CONTROLS, ControlViews.ACCOUNT_CONTROLS, ControlViews.ISSUER_RECEIPT,
            ControlViews.FORCED_TRANSFERS, ControlViews.FROZEN_OF, ControlViews.ISSUER_RECEIPTS_OF,
            ControlViews.CONTROLS_SETTINGS, ControlViews.KYC_STATUS, ControlViews.BLOCK_TIME, ControlViews.KYC_ENTRY,
            ControlViews.KYC_VERIFIER, ControlViews.KYC_VERIFIERS,
            OpenVaultViews.OPEN_VAULT_STATE, OpenVaultViews.DEPOSIT_ACTIONS, OpenVaultViews.HELD_ACTIONS,
            OpenVaultViews.CREDIT_PROBE, AFTER_QUEUE);

    /**
     * ADR-066 D8 item 4: the ledger as one component, with the topics it executes and the query subjects it serves.
     * Its configuration id is the settings digest, which genesis writes into the domain record.
     */
    @Override
    public AppCapabilityManifest capabilityManifest() {
        List<String> topics = new ArrayList<>(List.of(AssetPaymentsContract.INTENT_TOPIC, PaymentsGovernanceV1.TOPIC,
                IssuerCommandV1.TOPIC, KycAttestationV1.TOPIC, settings.depositTopic()));
        settings.payoutTopic().ifPresent(topics::add);
        settings.wiringTopic().ifPresent(topics::add);
        settings.exitModeTopic().ifPresent(topics::add);
        settings.forced().ifPresent(forced -> topics.add(forced.topic()));
        topics.add(settings.shardBootstrapTopic());
        topics.add(settings.anchorTopic());
        return AppCapabilityManifest.builder(id(), MANIFEST_VERSION)
                .component(new AppCapabilityManifest.Component(id(), MANIFEST_VERSION, settings.digest().hex(),
                        "application/v1", topics, QUERY_PATHS, AppCapabilityManifest.Origin.INTRINSIC))
                .build();
    }

    /** The application version the manifest names, and a composite's component version (unchanged from 1.0.0). */
    static final String MANIFEST_VERSION = "1.0.0";

    @Override
    public void init(AppStateReader state, AppChainInfo info) {
        Optional<byte[]> stored = state.get(AssetPaymentsContract.domainKey());
        if (stored.isPresent() && !Arrays.equals(stored.get(), domainRecord)) {
            throw new IllegalStateException(
                    "asset-payments settings differ from the domain and registry this chain was created with");
        }
        // ADR-059 D8g §7 (r28), framework addition 12: the per-mode refusals, now that co-signing is known. The host
        // logs a failed activation by error type only, so a refusal's reason (it names the setting to change and
        // carries no secret) is logged here before the startup fails.
        DataAvailability.Startup startup;
        try {
            startup = startupCheck.get();
        } catch (IllegalArgumentException refused) {
            LOG.error("asset-payments refuses to start: {}", refused.getMessage());
            throw refused;
        }
        startup.warnings().forEach(warning -> LOG.warn("{}", warning));
    }

    // ------------------------------------------------------------------ admission (advisory)

    @Override
    public AdmissionResult validate(AppMessage message) {
        if (PaymentsGovernanceV1.TOPIC.equals(message.getTopic())) {
            return validatePrivilegedSystemSubmission(message.getTopic(), message.getBody());
        }
        if (settings.depositTopic().equals(message.getTopic())
                || settings.payoutTopic().filter(message.getTopic()::equals).isPresent()
                || gateTopic(message.getTopic())) {
            return AdmissionResult.accept();
        }
        if (IssuerCommandV1.TOPIC.equals(message.getTopic())) return validateIssuer(message.getBody());
        if (KycAttestationV1.TOPIC.equals(message.getTopic())) return validateKyc(message.getBody());
        if (!AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) {
            return AdmissionResult.reject("asset-payments accepts only topic " + AssetPaymentsContract.INTENT_TOPIC);
        }
        try {
            IntentEnvelopeV1 envelope = switch (PaymentsMessageV1.decode(message.getBody())) {
                case PaymentsMessageV1.Owner owner ->
                        IntentEnvelopeV1.decode(CoseSign1Verifier.verify(owner.coseSign1(), owner.coseKey()).payload());
                case PaymentsMessageV1.Session session -> IntentEnvelopeV1.decode(session.envelope());
                case PaymentsMessageV1.Rotation rotation -> IntentEnvelopeV1.decode(
                        CoseSign1Verifier.verify(rotation.currentSign1(), rotation.currentKey()).payload());
            };
            if (!envelope.domain().equals(settings.intentDomain())) return AdmissionResult.reject("WRONG_DOMAIN");
            if (!supported(envelope.action())) {
                return AdmissionResult.reject("UNSUPPORTED_ACTION");
            }
            return AdmissionResult.accept();
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_INTENT");
        }
    }

    /**
     * ADR-066 D3, advisory: a decodable issuer command of this domain naming a genesis vault that declares controls.
     * Authentication against the current controls happens in {@link #validateForBlock} and again in {@code apply()}.
     */
    private AdmissionResult validateIssuer(byte[] body) {
        try {
            IssuerCommandV1.Body decoded = IssuerCommandV1.decode(body).body();
            if (!decoded.domainId().equals(settings.domainId())) return AdmissionResult.reject("WRONG_DOMAIN");
            if (settings.vaults().stream().noneMatch(vault -> vault.vaultId().equals(decoded.vaultId())
                    && vault.controls().isPresent())) {
                return AdmissionResult.reject("NO_CONTROLS");
            }
            return AdmissionResult.accept();
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_ISSUER_COMMAND");
        }
    }

    /** ADR-066 D6a, advisory: a decodable attestation of this domain; the rest is decided against state. */
    private AdmissionResult validateKyc(byte[] body) {
        try {
            if (!KycAttestationV1.decode(body).body().domainId().equals(settings.domainId())) {
                return AdmissionResult.reject("WRONG_DOMAIN");
            }
            return AdmissionResult.accept();
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_KYC_ATTESTATION");
        }
    }

    /** Admission without the tip's timestamp: no expiry is judged here (it is in {@code apply}). */
    @Override
    public AdmissionResult validateForBlock(AppMessage message, long candidateHeight, AppStateReader committed) {
        return validateForBlock(message, new AdmissionContext(candidateHeight, committed, 0));
    }

    /**
     * Advisory admission against committed state and the committed tip's timestamp (ADR-059 §7 framework addition
     * 16). An intent is refused {@code EXPIRED} only when the tip's timestamp is past its {@code notAfterMs}; the TTL
     * cap stays in {@code apply}, against the block's own timestamp, so a fresh intent on an idle chain whose tip is
     * days old is still admitted.
     */
    @Override
    public AdmissionResult validateForBlock(AppMessage message, AdmissionContext admission) {
        if (AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) {
            Objects.requireNonNull(admission, "admission");
            // validate() and admitIntent both check the intent's signatures; the second reads the node's kept verdict.
            return validateIntentForBlock(message, admission);
        }
        AppStateReader committed = admission.committedState();
        AdmissionResult structural = validate(message);
        if (structural.isAccepted() && KycAttestationV1.TOPIC.equals(message.getTopic())) {
            try {
                // H2: as for intents and issuer commands, a failed read keeps the attestation for a later block.
                String refusal = controls.attestation(StagedStore.guarded(StagedStore.readOnly(committed)),
                        message.getBody()).refusal();
                return refusal.isEmpty() ? AdmissionResult.accept() : AdmissionResult.reject(refusal);
            } catch (StagedStore.StoreFailure failure) {
                throw failure.original();
            } catch (RuntimeException invalid) {
                return AdmissionResult.reject("INVALID_KYC_ATTESTATION");
            }
        }
        if (structural.isAccepted() && IssuerCommandV1.TOPIC.equals(message.getTopic())) {
            try {
                // H2: a failed read of the committed state is the store's, never the command's: it escapes, so the
                // engine keeps the message for a later block instead of evicting it.
                AssetAccounts.Store store = StagedStore.guarded(StagedStore.readOnly(committed));
                Optional<AssetControls.Authenticated> authenticated = controls.authenticate(message.getBody(), store,
                        0, false);
                if (authenticated.isEmpty()) return AdmissionResult.reject("UNAUTHENTICATED");
                IssuerCommandV1.Body body = authenticated.get().body();
                if (store.get(AssetPaymentsContract.issuerUsedKey(body.vaultId(), body.commandId())).isPresent()
                        || store.get(AssetPaymentsContract.issuerReceiptKey(body.vaultId(), body.commandId()))
                        .isPresent()) {
                    return AdmissionResult.reject("REPLAYED");
                }
                return AdmissionResult.accept();
            } catch (StagedStore.StoreFailure failure) {
                throw failure.original();
            } catch (RuntimeException invalid) {
                return AdmissionResult.reject("INVALID_ISSUER_COMMAND");
            }
        }
        return structural;
    }

    /** The intent branch of {@link #validateForBlock}: the structural check, then the intent's admission. */
    private AdmissionResult validateIntentForBlock(AppMessage message, AdmissionContext admission) {
        AdmissionResult structural = validate(message);
        if (!structural.isAccepted()) {
            return structural;
        }
        PaymentsMessageV1 decoded;
        try {
            decoded = PaymentsMessageV1.decode(message.getBody());
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_INTENT");
        }
        return intents.admitIntent(decoded, admission);
    }

    /**
     * The local operator's submission check for a governed command (D14): a decodable {@link PaymentsGovernanceV1}
     * command whose vault, if any, is in this chain's registry. Authority is decided in {@code apply()} by the
     * membership epoch's threshold, never here. With an open vault (ADR-065 D6) the vault check is structural: lanes
     * are listed after genesis, so whether the id names a registry entry is decided in {@code apply()} against
     * committed state, which refuses an unknown vault with a decision record.
     */
    @Override
    public AdmissionResult validatePrivilegedSystemSubmission(String topic, byte[] body) {
        if (!PaymentsGovernanceV1.TOPIC.equals(topic)) {
            return AdmissionResult.reject("asset-payments governs only topic " + PaymentsGovernanceV1.TOPIC);
        }
        try {
            PaymentsGovernanceV1.Command command = PaymentsGovernanceV1.Command.decode(body);
            Optional<Hash32> subject = switch (command.action()) {
                case PaymentsGovernanceV1.AssetStatusChange change -> Optional.of(change.vaultId());
                case PaymentsGovernanceV1.AssetHold hold -> Optional.of(hold.vaultId());
                case PaymentsGovernanceV1.AssetResume resume -> Optional.of(resume.vaultId());
                case PaymentsGovernanceV1.AssetControlsRelax relax -> Optional.of(relax.vaultId());
                default -> Optional.empty();
            };
            if (subject.isPresent() && settings.openVault().isEmpty()
                    && settings.vaults().stream().noneMatch(vault -> vault.vaultId().equals(subject.get()))) {
                return AdmissionResult.reject("UNKNOWN_VAULT");
            }
            if (command.action() instanceof PaymentsGovernanceV1.AssetRewire rewire && settings.cip113ParamsPolicy()
                    .filter(policy -> Arrays.equals(policy, rewire.paramsPolicy())).isEmpty()) {
                return AdmissionResult.reject("UNKNOWN_DEPLOYMENT");
            }
            return AdmissionResult.accept();
        } catch (RuntimeException invalid) {
            return AdmissionResult.reject("INVALID_GOVERNANCE_COMMAND");
        }
    }

    // ------------------------------------------------------------------ transition

    @Override
    public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        AppBlock block = context.block();
        AssetPaymentsParallelDriver.beginDiagnostics(diagnostics, context, block.height(),
                settings.componentId().isEmpty());
        AssetAccounts.Store state = StagedStore.over(writer);
        ensureGenesis(state, block);
        // ADR-059 D14 (r28): the sweep budget comes from the full block, which a component's routed view keeps, so
        // markers that workflows create later in this block are covered too.
        pruneUsedIssuerCommands(state, block.timestamp(), AssetPaymentsContract.pruneBudget(block.messages().size()));
        // ADR-071 D6: the standalone ledger's intents' window, once per block; a component's plans carry their own.
        ReplayWindow.BlockWork window = settings.componentId().isEmpty()
                ? intents.window().open(StagedStore.window(state), block.timestamp()) : null;
        List<AppMessage> messages = context.messages();
        // ADR-067 D6, D13: the intents' predicted keys are read ahead while the loop below runs. Advisory: the
        // outcome is the same with or without it, and a node at threads = 0 skips the prediction. Under the parallel
        // executor the speculating workers read the keys themselves and the executor reads ahead the dependent
        // tasks' keys: a read-ahead here would only hold the pool's workers the executor needs.
        Optional<ParallelExecutor> executor = AssetPaymentsParallelDriver.executor(context,
                settings.componentId().isEmpty());
        if (settings.componentId().isEmpty() && context.prefetchAvailable() && executor.isEmpty()) {
            context.prefetch(predictedKeys(state, messages));
        }
        // ADR-066 D8: only a composite component with a subscribing binding ever receives a subscription.
        AfterCommitEvents.Subscription after = context.afterCommitSubscription().orElse(null);
        // ADR-059 D13 §1: the block's wallet signatures are verified in parallel first; the loop still decides each
        // message in order, with the same outcome (WalletSignatureBatch).
        walletSignatures(state, messages, block.timestamp()).verifyThenRun(() -> {
            if (executor.isPresent()) {
                parallel.applyMessages(context, executor.get(), writer, state, block, messages, after, window);
            } else {
                applyMessages(context, state, block, messages, after, window);
            }
        });
        if (window != null) {
            window.close(); // ADR-071 D6: sweeps, then writes this block's bucket (ids sorted) and the meta
        }
        flushSettlementBatches(state, block, effects);
        recordBacklog(state);
    }

    private void applyMessages(AppBlockExecutionContext context, AssetAccounts.Store state, AppBlock block,
                               List<AppMessage> messages, AfterCommitEvents.Subscription after,
                               ReplayWindow.BlockWork window) {
        for (int visible = 0; visible < messages.size(); visible++) {
            applyMessage(context, state, block, messages, visible, after, window);
        }
    }

    /**
     * Applies the block's message at {@code visible}, in block order, on the live state. {@code window} is the block's
     * intents' window: present for a standalone ledger, which takes intents here, and null for a component.
     */
    void applyMessage(AppBlockExecutionContext context, AssetAccounts.Store state, AppBlock block,
                      List<AppMessage> messages, int visible, AfterCommitEvents.Subscription after,
                      ReplayWindow.BlockWork window) {
        AppMessage message = messages.get(visible);
        String topic = message.getTopic();
        Emit emit = after == null ? null : new Emit(after, new AfterCommitEvents.Origin(message.getSender(),
                block.height(), context.originalMessageIndex(visible)));
        if (settings.depositTopic().equals(topic)) {
            context.l1ObservationAt(context.originalMessageIndex(visible))
                    .map(SequencedL1Observation::observation)
                    .ifPresent(observation -> creditDeposit(state, observation, block.height(), emit));
        } else if (settings.wiringTopic().filter(topic::equals).isPresent()) {
            // ADR-061 I48: the canonical order puts a block's wiring observations before its deposits.
            context.l1ObservationAt(context.originalMessageIndex(visible))
                    .map(SequencedL1Observation::observation)
                    .ifPresent(observation -> recordWiring(state, observation, block.height()));
        } else if (settings.payoutTopic().filter(topic::equals).isPresent()) {
            context.l1ObservationAt(context.originalMessageIndex(visible))
                    .map(SequencedL1Observation::observation)
                    .ifPresent(observation -> confirmPayout(state, observation, block, emit));
        } else if (forcedTopic(topic)) {
            context.l1ObservationAt(context.originalMessageIndex(visible))
                    .map(SequencedL1Observation::observation)
                    .ifPresent(observation -> processForced(state, observation, block, emit));
        } else if (gateTopic(topic)) {
            context.l1ObservationAt(context.originalMessageIndex(visible))
                    .map(SequencedL1Observation::observation)
                    .ifPresent(observation -> recordGateFact(state, topic, observation, block));
        } else if (AssetPaymentsContract.INTENT_TOPIC.equals(topic) && settings.componentId().isEmpty()) {
            // Codex N5: a composite component takes intents only through its ingress and the kernel.
            processIntent(state, message, context.originalMessageIndex(visible), block, context.outcomes(), window);
        } else if (PaymentsGovernanceV1.TOPIC.equals(topic)) {
            processGovernance(state, message, block);
        } else if (IssuerCommandV1.TOPIC.equals(topic)) {
            processIssuer(state, message.getBody(), block);
        } else if (KycAttestationV1.TOPIC.equals(topic)) {
            processKyc(state, message.getBody(), block);
        }
        // Every other topic (framework '~' topics included) is not this ledger's.
    }

    /** Whether {@link #applyMessage} does anything with a message on {@code topic}. */
    boolean handles(String topic) {
        return topic != null && (settings.depositTopic().equals(topic)
                || settings.wiringTopic().filter(topic::equals).isPresent()
                || settings.payoutTopic().filter(topic::equals).isPresent()
                || forcedTopic(topic) || gateTopic(topic)
                || AssetPaymentsContract.INTENT_TOPIC.equals(topic) && settings.componentId().isEmpty()
                || PaymentsGovernanceV1.TOPIC.equals(topic) || IssuerCommandV1.TOPIC.equals(topic)
                || KycAttestationV1.TOPIC.equals(topic));
    }

    /**
     * ADR-067 D13: the predicted keys of the block's intents ({@link AssetPaymentsKernel#predictedKeys}), each once,
     * with the exit-mode flag and the replay window's meta, which the block's close reads; empty for a block without
     * intents. Each asset's vault is resolved once, against the state after the prologue. Reads only; a store failure
     * here only shortens the list.
     */
    private List<byte[]> predictedKeys(AssetAccounts.Store state, List<AppMessage> messages) {
        Map<AssetId, Optional<Hash32>> vaults = new HashMap<>();
        Function<AssetId, Optional<Hash32>> resolve = asset -> vaults.computeIfAbsent(asset, unresolved -> {
            try {
                return intents.resolvedVault(state, unresolved);
            } catch (RuntimeException | StackOverflowError unreadable) {
                return Optional.empty();
            }
        });
        Set<ByteBuffer> seen = new HashSet<>();
        List<byte[]> keys = new ArrayList<>();
        Consumer<byte[]> add = key -> {
            if (seen.add(ByteBuffer.wrap(key))) keys.add(key);
        };
        for (AppMessage message : messages) {
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) continue;
            if (keys.isEmpty()) {
                add.accept(AssetPaymentsContract.exitModeKey());
                add.accept(intents.window().metaKey());
            }
            try {
                intents.predictedKeys(PaymentsMessageV1.decode(message.getBody()), resolve).forEach(add);
            } catch (RuntimeException | StackOverflowError malformed) {
                // Nothing to predict: the ordered rules decide it, on every node alike (see predictedKeys).
            }
        }
        return keys;
    }

    /**
     * The wallet and session signatures of the block's intents, for {@link WalletSignatureBatch}: each owner or
     * rotation signature, and each session signature under the key of the grant its envelope names in the state as
     * it stands before the first message, unless the envelope is of another domain or expired at the block's time.
     * Anything that does not decode, or names no grant, is left to the ordered rules, as is every intent a composite
     * component takes through its ingress.
     */
    private WalletSignatureBatch walletSignatures(AssetAccounts.Store state, List<AppMessage> messages,
                                                  long blockTimeMs) {
        WalletSignatureBatch batch = new WalletSignatureBatch();
        if (settings.componentId().isPresent() || messages.stream().filter(message ->
                AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())).count()
                < WalletSignatureBatch.PARALLEL_THRESHOLD) {
            return batch; // checked by the ordered rules alone, without reading anything twice
        }
        for (AppMessage message : messages) {
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) continue;
            try {
                switch (PaymentsMessageV1.decode(message.getBody())) {
                    case PaymentsMessageV1.Owner owner -> batch.addCose(owner.coseSign1(), owner.coseKey());
                    case PaymentsMessageV1.Rotation rotation -> {
                        batch.addCose(rotation.currentSign1(), rotation.currentKey());
                        batch.addCose(rotation.newSign1(), rotation.newKey());
                    }
                    case PaymentsMessageV1.Session session -> {
                        // An envelope of another domain or already expired is refused before its signature.
                        IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(session.envelope());
                        if (envelope.domain().equals(settings.intentDomain()) && blockTimeMs <= envelope.notAfterMs()
                                && envelope.authorizer() instanceof IntentEnvelopeV1.Session named) {
                            state.get(AssetPaymentsContract.grantKey(named.grantId())).map(SessionGrantV1::decode)
                                    .ifPresent(grant -> batch.addSession(session.envelope(), session.signature(),
                                            grant.sessionKey()));
                        }
                    }
                }
            } catch (RuntimeException undecidedHere) {
                // The ordered rules decide this message, exactly as without the batch.
            }
        }
        return batch;
    }

    @Override
    public Map<String, Object> operationalStatus() {
        return diagnostics.snapshot();
    }

    /** Diagnostics only: the vaults' reserved value and queue depth, and the domain status, after this block. */
    private void recordBacklog(AssetAccounts.Store state) {
        try {
            AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
            Map<String, Object> vaults = new LinkedHashMap<>();
            // Dedicated vaults as stored now (their status), then the listed lanes, each entry read once. With an open
            // vault, queue depth is read only for the active (id, shard) pairs, so it scales with the work queued.
            List<RegistryEntryV1> entries = new ArrayList<>();
            for (RegistryEntryV1 vault : settings.vaults()) entries.add(registry(state, vault.vaultId()).orElse(null));
            for (Hash32 laneId : lanes(state)) registry(state, laneId).ifPresent(entries::add);
            Map<Hash32, Integer> activeShards = new java.util.HashMap<>();
            if (settings.openVault().isPresent()) {
                activeQueues(state).entries().forEach(entry -> activeShards.put(entry.id(), entry.shards()));
            }
            for (int position = 0; position < entries.size(); position++) {
                RegistryEntryV1 stored = entries.get(position);
                RegistryEntryV1 vault = stored != null ? stored : settings.vaults().get(position);
                AssetAccounts.VaultCounters counters = accounts.counters(vault.vaultId());
                int shards = settings.openVault().isPresent() ? activeShards.getOrDefault(vault.vaultId(), 0) : 0xFFFF;
                long queued = 0;
                for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                    if ((shards & (1 << shard)) == 0) continue;
                    Optional<byte[]> meta = state.get(AssetPaymentsContract.settleQueueMetaKey(vault.vaultId(), shard));
                    if (meta.isPresent()) {
                        long[] headTail = PaymentsRecords.decodeU64s(meta.get(), 2);
                        queued += Math.max(0, headTail[1] - headTail[0]);
                    }
                }
                String status = stored == null ? "UNKNOWN" : stored.status().name();
                Map<String, Object> backlog = new LinkedHashMap<>(LedgerDiagnostics.backlog(vault.ticker(),
                        counters.reserved(), counters.lovelaceReserved(), counters.available(), queued));
                backlog.put("status", status);
                vaults.put(vault.vaultId().hex(), backlog);
            }
            String domain = state.get(AssetPaymentsContract.domainStatusKey())
                    .map(bytes -> DomainStatusV1.decode(bytes).status().name()).orElse("UNKNOWN");
            diagnostics.end(vaults, domain);
        } catch (RuntimeException unreadable) {
            diagnostics.end(Map.of(), "UNKNOWN");
            dropped("backlog", -1, unreadable);
        }
    }

    /**
     * Counts what a transition that already committed did. It runs after the transition's try block, so a failure
     * here can neither drop the committed writes nor be logged as a dropped transition; it is only logged.
     */
    private void observe(String path, Runnable record) {
        try {
            record.run();
        } catch (RuntimeException failure) {
            LOG.debug("asset-payments could not count a committed {} transition: {}", path, failure.toString());
        }
    }

    /** A transition dropped an unexpected exception: count it and say so, never silently (D15a). */
    private void dropped(String path, long height, RuntimeException failure) {
        diagnostics.count("dropped." + path);
        diagnostics.event(() -> LOG.warn(
                "asset-payments dropped a {} transition at height {} (its staged writes are discarded): {}", path,
                height, failure.toString()));
    }

    private void ensureGenesis(AssetAccounts.Store state, AppBlock block) {
        if (state.get(AssetPaymentsContract.domainKey()).isPresent()) return;
        state.put(AssetPaymentsContract.domainKey(), domainRecord);
        for (RegistryEntryV1 vault : settings.vaults()) {
            state.put(AssetPaymentsContract.registryKey(vault.vaultId()), vault.encode());
            // ADR-061 D12: wiring version 0 of a CIP-113 vault's deployment, and its approved tuple.
            // The vaults of the one deployment share it: a repeated genesis with the same pins changes nothing, and
            // one with other pins is rejected (settings refuse it first).
            vault.custody().ifPresent(custody -> {
                Cip113WiringClaimV1.Fields fields = custody.wiring0();
                wiring(custody.paramsPolicy()).genesis(state, new Cip113Wiring.Version(
                        new ProgrammableDepositDatumV1.Outpoint(custody.params0TxId(), custody.params0Index()), 0, 0,
                        Optional.of(fields)), new Cip113Wiring.ApprovedTuple(fields, custody.transferDelegate(),
                        custody.thirdPartyDelegate(), custody.unfrackingDelegate()));
            });
            // ADR-066 D2: the current controls start as the genesis declaration.
            vault.controls().ifPresent(declared -> {
                state.put(AssetPaymentsContract.controlsKey(vault.vaultId()), declared.encode());
                // ADR-066 D6a: the genesis policy's verifiers are known from the first block.
                declared.kyc().ifPresent(policy -> AssetControls.markKnown(state, policy, block.height()));
            });
            if (vault.status() == PaymentsRecords.AssetStatus.WIND_DOWN) {
                // A vault configured in WIND_DOWN starts its retirement window at genesis (D14).
                state.put(AssetPaymentsContract.windDownKey(vault.vaultId()),
                        PaymentsRecords.encodeU64s(block.height(), block.timestamp()));
            }
        }
        state.put(AssetPaymentsContract.domainStatusKey(),
                new DomainStatusV1(DomainStatusV1.Status.ACTIVE, 0, 0, settings.exitDelayMs()).encode());
        // ADR-065 D6: genesis lanes are listed like governed ones, so they pass the same credit gate.
        settings.openVault().filter(open -> !open.lanes().isEmpty()).ifPresent(open -> {
            for (RegistryEntryV1 lane : open.lanes()) {
                state.put(AssetPaymentsContract.registryKey(lane.vaultId()), lane.encode());
                if (lane.status() == PaymentsRecords.AssetStatus.WIND_DOWN) {
                    state.put(AssetPaymentsContract.windDownKey(lane.vaultId()),
                            PaymentsRecords.encodeU64s(block.height(), block.timestamp()));
                }
            }
            state.put(AssetPaymentsContract.lanesKey(),
                    PaymentsRecords.encodeLanes(open.lanes().stream().map(RegistryEntryV1::vaultId).toList()));
        });
    }

    /**
     * ADR-066 D3: deletes up to {@code budget} ({@link AssetPaymentsContract#pruneBudget}) expired issuer-command
     * markers, oldest first. The queue is FIFO by insertion, so a marker with a short {@code notAfterMs} can wait
     * behind an older one that expires later, but only for a bounded time: every command is accepted only with
     * {@code notAfterMs <= blockTime + issuerMaxTtlMs} and block timestamps never decrease. A marker is deleted only
     * past {@code notAfterMs} plus the forward skew. Their receipts are kept, so a replay stays refused after its
     * marker is gone.
     */
    private void pruneUsedIssuerCommands(AssetAccounts.Store state, long blockTimeMs, int budget) {
        Optional<byte[]> stored = state.get(AssetPaymentsContract.issuerUsedQueueMetaKey());
        if (stored.isEmpty()) return;
        long[] meta = PaymentsRecords.decodeU64s(stored.get(), 2);
        long head = meta[0];
        int pruned = 0;
        while (head < meta[1] && pruned < budget) {
            byte[] queueKey = AssetPaymentsContract.issuerUsedQueueKey(head);
            ControlRecords.QueuedCommand queued = state.get(queueKey).map(ControlRecords.QueuedCommand::decode)
                    .orElseThrow(() -> new IllegalStateException("issuer-command queue entry missing"));
            long expiry = queued.notAfterMs() > Long.MAX_VALUE - maxForwardSkewMs
                    ? Long.MAX_VALUE : queued.notAfterMs() + maxForwardSkewMs;
            if (blockTimeMs <= expiry) break;
            state.delete(AssetPaymentsContract.issuerUsedKey(queued.vaultId(), queued.commandId()));
            state.delete(queueKey);
            head++;
            pruned++;
        }
        if (pruned > 0) {
            state.put(AssetPaymentsContract.issuerUsedQueueMetaKey(), PaymentsRecords.encodeU64s(head, meta[1]));
        }
    }

    // ------------------------------------------------------------------ issuer commands (ADR-066 D3)

    /**
     * One issuer command in block order: authenticated against the controls as committed so far (D3 step 1), else
     * nothing is written; a replay of {@code (vaultId, commandId)} writes nothing; otherwise the marker and one
     * {@link ControlRecords.IssuerReceiptV1} are written, and the action's writes only when it is applied.
     */
    private void processIssuer(AssetAccounts.Store state, byte[] body, AppBlock block) {
        // A store failure escapes (the block is retried), so no node can apply part of a command another applies whole.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        String counted;
        try {
            Optional<AssetControls.Authenticated> authenticated = controls.authenticate(body, staged,
                    block.timestamp(), true);
            if (authenticated.isEmpty()) {
                diagnostics.count("issuer.unauthenticated");
                return;
            }
            IssuerCommandV1.Body command = authenticated.get().body();
            Hash32 vaultId = command.vaultId();
            Hash32 commandId = command.commandId();
            if (staged.get(AssetPaymentsContract.issuerUsedKey(vaultId, commandId)).isPresent()
                    || staged.get(AssetPaymentsContract.issuerReceiptKey(vaultId, commandId)).isPresent()) {
                diagnostics.count("issuer.replayed");
                return;
            }
            StagedStore action = new StagedStore(staged);
            String refusal = controls.execute(action, authenticated.get(), block.height(), block.timestamp(),
                    frozen(staged));
            if (refusal.isEmpty()) action.commit();
            markIssuerUsed(staged, vaultId, commandId, command.notAfterMs());
            indexReceipt(staged, vaultId, commandId);
            staged.put(AssetPaymentsContract.issuerReceiptKey(vaultId, commandId), new ControlRecords.IssuerReceiptV1(
                    vaultId, commandId, command.action().code(), command.action().reason(),
                    refusal.isEmpty() ? PaymentsRecords.Outcome.ACCEPTED : PaymentsRecords.Outcome.REJECTED, refusal,
                    block.height()).encode());
            staged.commit();
            counted = refusal.isEmpty() ? "issuer.applied." + command.action().name() : "issuer.refused." + refusal;
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            dropped("issuer", block.height(), unexpected);
            return;
        }
        observe("issuer", () -> diagnostics.count(counted));
    }

    /**
     * ADR-066 D6a: one KYC attestation or revocation in block order, stored when {@link AssetControls#attestation}
     * accepts it against the state as committed so far; otherwise nothing is written. Ordering is the verifier's
     * {@code seq}, never time, so no node-local clock is read.
     */
    private void processKyc(AssetAccounts.Store state, byte[] body, AppBlock block) {
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        String outcome;
        try {
            outcome = controls.attest(staged, body);
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            dropped("kyc", block.height(), unexpected);
            return;
        }
        observe("kyc", () -> diagnostics.count("kyc." + outcome));
    }

    /** The vault's dense index of its issuer receipts, in decision order ({@code ap/issuer-receipt-index/}). */
    private static void indexReceipt(AssetAccounts.Store state, Hash32 vaultId, Hash32 commandId) {
        long sequence = state.get(AssetPaymentsContract.issuerReceiptSequenceKey(vaultId))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        state.put(AssetPaymentsContract.issuerReceiptIndexKey(vaultId, sequence), commandId.bytes());
        state.put(AssetPaymentsContract.issuerReceiptSequenceKey(vaultId), PaymentsRecords.encodeU64s(sequence + 1));
    }

    private void markIssuerUsed(AssetAccounts.Store state, Hash32 vaultId, Hash32 commandId, long notAfterMs) {
        state.put(AssetPaymentsContract.issuerUsedKey(vaultId, commandId), PaymentsRecords.encodeU64s(notAfterMs));
        long[] meta = state.get(AssetPaymentsContract.issuerUsedQueueMetaKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 2)).orElse(new long[] {0, 0});
        state.put(AssetPaymentsContract.issuerUsedQueueKey(meta[1]),
                new ControlRecords.QueuedCommand(vaultId, commandId, notAfterMs).encode());
        state.put(AssetPaymentsContract.issuerUsedQueueMetaKey(), PaymentsRecords.encodeU64s(meta[0], meta[1] + 1));
    }

    // ------------------------------------------------------------------ governance (D14, D8a)

    private void processGovernance(AssetAccounts.Store state, AppMessage message, AppBlock block) {
        // A store failure escapes (the block is retried); only the command's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        PaymentsGovernance.Result result;
        try {
            result = governance.process(staged, message.getSender(), message.getBody(), block);
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; the staged writes are dropped and the chain continues.
            dropped("governance", block.height(), unexpected);
            return;
        }
        observe("governance", () -> diagnostics.count("governance." + result.name()));
    }

    // ------------------------------------------------------------------ deposits (D6)

    /** The wiring state of a CIP-113 deployment, keyed by its params policy. */
    private Cip113Wiring wiring(PaymentsRecords.Cip113Custody custody) {
        return wiring(custody.paramsPolicy());
    }

    private Cip113Wiring wiring(byte[] paramsPolicy) {
        byte[] prefix = new byte[AssetPaymentsContract.PREFIX.length + 3 + 28];
        System.arraycopy(AssetPaymentsContract.PREFIX, 0, prefix, 0, AssetPaymentsContract.PREFIX.length);
        System.arraycopy("cw/".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, prefix,
                AssetPaymentsContract.PREFIX.length, 3);
        System.arraycopy(paramsPolicy, 0, prefix, AssetPaymentsContract.PREFIX.length + 3, 28);
        return new Cip113Wiring(prefix, settings.wiringObserverId().orElseThrow());
    }

    /**
     * ADR-061 D6 (r5): records one wiring version for the domain's one CIP-113 deployment. The wiring observer's
     * {@code params-policy} is that deployment's, which the settings check at startup, so its observations are the
     * outputs carrying that deployment's params token and are recorded for it alone.
     */
    private void recordWiring(AssetAccounts.Store state, L1Observation observation, long height) {
        // A store failure escapes (the block is retried); only the observation's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        try {
            byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                    ? tx.transactionHash() : null;
            DepositAdmission.ObservedDeposit observed = new DepositAdmission.ObservedDeposit(observation.observerId(),
                    anchor, observation.eventOrdinal(), observation.slot(), observation.blockHash(),
                    observation.claim());
            settings.cip113ParamsPolicy().ifPresent(policy -> wiring(policy).record(staged, observed));
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; the staged writes are dropped and the chain continues (I2).
            dropped("wiring", height, unexpected);
        }
    }

    /** {@code vault-output/<outpoint>} by the outpoint's CBOR {@code [tx_id, index]}. */
    private byte[] cip113OutputKey(byte[] outpointCbor) {
        java.util.List<co.nstant.in.cbor.model.DataItem> items = org.yanoproject.x.assets.contracts.internal.AssetCbor
                .decodeArray(outpointCbor, 2).getDataItems();
        ProgrammableDepositDatumV1.Outpoint outpoint = new ProgrammableDepositDatumV1.Outpoint(Hash32.of(
                org.yanoproject.x.assets.contracts.internal.AssetCbor.bytes(items.get(0), 32, 32)),
                org.yanoproject.x.assets.contracts.internal.AssetCbor.uintLong(items.get(1)));
        return new ProgrammableDepositAdmission(AssetPaymentsContract.PREFIX, settings.depositObserverId(),
                vaultId -> Optional.empty(), wiring(settings.cip113ParamsPolicy().orElseThrow())).outputKey(outpoint);
    }

    /** ADR-061 D6: a CIP-113 vault's deposit claim, admitted outpoint first and classified by its wiring version. */
    private boolean creditProgrammableDeposit(StagedStore staged, L1Observation observation, long height) {
        ProgrammableDepositClaimV1 claim;
        try {
            claim = ProgrammableDepositClaimV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException notProgrammable) {
            return false;
        }
        Optional<RegistryEntryV1> entry = registry(staged, claim.vaultId());
        if (entry.isEmpty() || entry.get().custody().isEmpty()) return false;
        PaymentsRecords.Cip113Custody custody = entry.get().custody().get();
        long slot = observation.slot();
        boolean frozen = frozen(staged);
        ProgrammableDepositAdmission admission = new ProgrammableDepositAdmission(AssetPaymentsContract.PREFIX,
                settings.depositObserverId(), vaultId -> registry(staged, vaultId)
                .filter(found -> found.custody().isPresent())
                .map(found -> new ProgrammableDepositAdmission.VaultBinding(found.vaultId(), found.asset(),
                        !frozen && found.status().depositsEnabled() && slot >= found.activeFromSlot()
                                && readiness(staged, found.vaultId()) == null,
                        found.status().held())),
                wiring(custody));
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, staged);
        byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                ? tx.transactionHash() : null;
        ProgrammableDepositAdmission.Outcome outcome = admission.admit(staged, new DepositAdmission.ObservedDeposit(
                observation.observerId(), anchor, observation.eventOrdinal(), slot, observation.blockHash(),
                observation.claim()), height, candidate -> refuseCredit(staged, accounts, candidate));
        outcome.credit().ifPresent(credit -> accounts.credit(credit.vaultId(), credit.beneficiary(),
                account(staged, credit.beneficiary()).orElseThrow().keyHash(), credit.amount(),
                credit.minAdaCredit()));
        return true;
    }

    private void creditDeposit(AssetAccounts.Store state, L1Observation observation, long height, Emit emit) {
        // A store failure escapes (the block is retried); only the observation's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        DepositAdmission.Outcome outcome;
        try {
            if (creditProgrammableDeposit(staged, observation, height)
                    || creditOpenDeposit(staged, observation, height)) {
                outcome = null; // these paths count their own outcomes
            } else {
                outcome = creditDedicated(staged, observation, height);
            }
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; the staged writes are dropped and the chain continues (I2).
            dropped("deposit", height, unexpected);
            return;
        }
        // ADR-066 D8 (Codex N6): the deposit and its after-commit events are one guarded write set; a store failure
        // fails the block, and only an event's own unencodable content is recorded as dropped.
        List<String> drops = new ArrayList<>();
        try {
            for (DepositRecordV1 record : depositRecords(staged, emit)) {
                if (offer(staged, emit, AssetPaymentsKernel.DEPOSIT_RECORDED, () -> depositEvent(staged, record,
                        emit))) {
                    drops.add(AssetPaymentsKernel.DEPOSIT_RECORDED);
                }
            }
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        }
        countDrops(drops);
        if (outcome != null) {
            DepositAdmission.Outcome counted = outcome;
            observe("deposit", () -> diagnostics.count(depositKey(counted)));
        }
    }

    /** A dedicated vault's deposit, admitted and credited in {@code staged}. */
    private DepositAdmission.Outcome creditDedicated(StagedStore staged, L1Observation observation, long height) {
        byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                ? tx.transactionHash() : null;
        long slot = observation.slot();
        // ADR-065 D16: after the exit-mode freeze nothing is credited; deposits are recorded as paused.
        boolean frozen = frozen(staged);
        DepositAdmission admission = new DepositAdmission(AssetPaymentsContract.PREFIX,
                settings.depositObserverId(), vaultId -> registry(staged, vaultId)
                .filter(entry -> dedicatedIds.contains(entry.vaultId())).map(entry ->
                new DepositAdmission.VaultBinding(entry.vaultId(), entry.asset(),
                        !frozen && entry.status().depositsEnabled() && slot >= entry.activeFromSlot()
                                && readiness(staged, entry.vaultId()) == null)));
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, staged);
        DepositAdmission.Outcome outcome = admission.admit(staged, new DepositAdmission.ObservedDeposit(
                observation.observerId(), anchor, observation.eventOrdinal(), slot, observation.blockHash(),
                observation.claim()), height, candidate -> refuseCredit(staged, accounts, candidate));
        outcome.credit().ifPresent(credit -> accounts.credit(credit.vaultId(), credit.beneficiary(),
                account(staged, credit.beneficiary()).orElseThrow().keyHash(), credit.amount(),
                credit.minAdaCredit()));
        return outcome;
    }

    /**
     * ADR-065 D7: an {@link OpenDepositClaimV1} at the open vault, admitted against the registry and the credit gate
     * as committed now, with its credit, held-index entry and floor top-up in the same transition. Returns false when
     * the claim is not an open-vault claim (or the chain has no open vault), so the dedicated path decides.
     */
    private boolean creditOpenDeposit(StagedStore staged, L1Observation observation, long height) {
        if (settings.openVault().isEmpty()) return false;
        try {
            OpenDepositClaimV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException notOpen) {
            return false;
        }
        AssetPaymentsSettings.OpenVault open = settings.openVault().get();
        boolean frozen = frozen(staged);
        DepositAdmission admission = new DepositAdmission(AssetPaymentsContract.PREFIX, settings.depositObserverId(),
                vaultId -> Optional.empty());
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, staged);
        byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                ? tx.transactionHash() : null;
        DepositAdmission.OpenOutcome outcome = admission.admitOpen(staged, new DepositAdmission.ObservedDeposit(
                observation.observerId(), anchor, observation.eventOrdinal(), observation.slot(),
                observation.blockHash(), observation.claim()), height,
                new DepositAdmission.OpenVault(settings.domainId(), open.openVaultId(), open.scriptHash(),
                        settings.addressNetworkId()),
                new DepositAdmission.OpenRegistry() {
                    @Override
                    public Optional<DepositAdmission.LaneBinding> lane(Hash32 laneId) {
                        return AssetPaymentsStateMachine.this.lane(staged, laneId).map(entry ->
                                new DepositAdmission.LaneBinding(entry.vaultId(),
                                entry.asset(), !frozen && entry.status().depositsEnabled(),
                                creditGate(staged, entry.vaultId()) == null));
                    }

                    @Override
                    public boolean dedicated(AssetId asset) {
                        return registry(staged, GatewayIds.vaultId(settings.domainId(), asset,
                                GatewayIds.DEDICATED_ORDINAL)).isPresent();
                    }
                }, candidate -> refuseCredit(staged, accounts, candidate));
        outcome.credit().ifPresent(credit -> accounts.credit(credit.vaultId(), credit.beneficiary(),
                account(staged, credit.beneficiary()).orElseThrow().keyHash(), credit.amount(),
                credit.minAdaCredit()));
        outcome.held().ifPresent(held -> addHeld(staged, held));
        outcome.floorTopUp().ifPresent(floor -> {
            byte[] key = AssetPaymentsContract.laneFloorKey(floor.laneId());
            BigInteger recorded = staged.get(key).map(PaymentsRecords::decodeAmount).orElse(BigInteger.ZERO);
            staged.put(key, PaymentsRecords.encodeAmount(recorded.add(floor.lovelace()).min(Quantities.MAX_U64)));
        });
        observe("deposit", () -> diagnostics.count(outcome.record().map(record -> "deposits.open."
                + record.status().name() + "." + record.reason().name())
                .orElse("deposits.open." + outcome.disposition().name())));
        return true;
    }

    /** A listed lane's registry entry: a registry entry that is not a dedicated vault (ADR-065). */
    Optional<RegistryEntryV1> lane(AssetAccounts.Store state, Hash32 laneId) {
        if (settings.openVault().isEmpty() || dedicatedIds.contains(laneId)) return Optional.empty();
        return registry(state, laneId).filter(settings::isLane);
    }

    /**
     * ADR-065 D6 gates 1-3 for a listed lane: null when it is funded and the gateway readiness gates hold for it
     * ({@link #readiness}); otherwise the first unmet gate. Gate 4 (deposits enabled) is the lane's status, which
     * direct credit and a claim check beside this.
     */
    String creditGate(AssetAccounts.Store state, Hash32 laneId) {
        AssetPaymentsSettings.OpenVault open = settings.openVault().orElseThrow();
        BigInteger funded = state.get(AssetPaymentsContract.laneFloorKey(laneId)).map(PaymentsRecords::decodeAmount)
                .orElse(BigInteger.ZERO);
        if (funded.compareTo(BigInteger.valueOf(open.continuationFloor())) < 0) return "LANE_NOT_FUNDED";
        return readiness(state, laneId);
    }

    /**
     * The gateway readiness gates of a dedicated vault or a lane, from finalized L1 facts only: null when the vault's
     * shards are verified (a lane's are the open vault's), the 059-D8b anchor gate holds (the bootstrap carried the
     * genesis membership and a first advance under it followed) and the exit-mode thread is placed; otherwise the first
     * unmet gate. No deposit is credited, and no held deposit claimed, before all three.
     */
    String readiness(AssetAccounts.Store state, Hash32 vaultId) {
        PaymentsRecords.OpenVaultGateV1 gate = gate(state);
        boolean shards = dedicatedIds.contains(vaultId)
                ? state.get(AssetPaymentsContract.readyShardsKey(vaultId)).isPresent() : gate.bootstrapped();
        if (!shards) return "NOT_BOOTSTRAPPED";
        if (!gate.anchored()) return "NOT_ANCHORED";
        if (state.get(AssetPaymentsContract.readyThreadKey()).isEmpty()) return "THREAD_NOT_PLACED";
        return null;
    }

    private static PaymentsRecords.OpenVaultGateV1 gate(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.openVaultGateKey()).map(PaymentsRecords.OpenVaultGateV1::decode)
                .orElse(PaymentsRecords.OpenVaultGateV1.NONE);
    }

    /** ADR-065 D16: whether the ledger has recorded the exit-mode freeze. */
    static boolean frozen(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.exitModeKey()).isPresent();
    }

    /** ADR-065 D7: appends a held deposit to its beneficiary's index, unless the index is full (it stays claimable). */
    private static void addHeld(AssetAccounts.Store state, DepositAdmission.HeldDeposit held) {
        byte[] key = AssetPaymentsContract.heldKey(held.beneficiary());
        List<PaymentsRecords.HeldEntry> entries = new ArrayList<>(state.get(key).map(PaymentsRecords::decodeHeld)
                .orElse(List.of()));
        if (entries.size() >= AssetPaymentsContract.MAX_HELD) return;
        entries.add(new PaymentsRecords.HeldEntry(held.depositId(), held.laneId(), held.asset()));
        state.put(key, PaymentsRecords.encodeHeld(entries));
    }

    /** ADR-065 D8, D9: claiming or releasing removes the deposit's held-index entry, if it has one. */
    static void removeHeld(AssetAccounts.Store state, byte[] accountId, Hash32 depositId) {
        byte[] key = AssetPaymentsContract.heldKey(accountId);
        Optional<List<PaymentsRecords.HeldEntry>> stored = state.get(key).map(PaymentsRecords::decodeHeld);
        if (stored.isEmpty()) return;
        List<PaymentsRecords.HeldEntry> kept = stored.get().stream()
                .filter(entry -> !entry.depositId().equals(depositId)).toList();
        if (kept.size() == stored.get().size()) return;
        if (kept.isEmpty()) {
            state.delete(key);
        } else {
            state.put(key, PaymentsRecords.encodeHeld(kept));
        }
    }

    // ------------------------------------------------------------------ gate facts (ADR-065 D6, D16)

    /**
     * Records one finalized fact the readiness gates or the exit-mode freeze read: the verified bootstrap of a vault's
     * 16 shards (a dedicated vault's at its index, the open vault's under {@code OpenVaultId} at event ordinal 16), the
     * stable anchor bootstrap and the first verified advance carrying the genesis members (059-D8b), the exit-mode
     * thread's placement, or the thread moving to {@code EXIT}. Each is checked against its envelope and recorded once;
     * anything else changes nothing.
     */
    private void recordGateFact(AssetAccounts.Store state, String topic, L1Observation observation, AppBlock block) {
        // A store failure escapes (the block is retried); only the observation's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        String counted;
        try {
            byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                    ? tx.transactionHash() : null;
            if (settings.exitModeTopic().filter(topic::equals).isPresent()) {
                counted = recordExitMode(staged, observation, anchor, block.height());
            } else if (settings.shardBootstrapTopic().equals(topic)) {
                counted = recordShardBootstrap(staged, observation, anchor);
            } else {
                counted = recordAnchor(staged, observation, anchor, block.height());
            }
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            dropped("gate", block.height(), unexpected);
            return;
        }
        observe("gate", () -> diagnostics.count("gate." + counted));
    }

    private static boolean envelope(L1Observation observation, byte[] anchor, Hash32 txId, long ordinal, long slot,
                                    Hash32 blockHash) {
        return anchor != null && Arrays.equals(anchor, txId.bytes()) && observation.eventOrdinal() == ordinal
                && observation.slot() == slot && Arrays.equals(observation.blockHash(), blockHash.bytes());
    }

    private String recordExitMode(AssetAccounts.Store state, L1Observation observation, byte[] anchor, long height) {
        ExitModeObservationV1 claim;
        try {
            claim = ExitModeObservationV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException undecodable) {
            return recordThreadPlacement(state, observation, anchor);
        }
        if (!envelope(observation, anchor, claim.txId(), claim.outputIndex(), claim.slot(), claim.blockHash())) {
            return "exitMode.ignored";
        }
        if (frozen(state)) return "exitMode.duplicate";
        state.put(AssetPaymentsContract.exitModeKey(), new PaymentsRecords.ExitModeV1(claim.txId(), claim.frozenRoot(),
                claim.frozenHeight(), claim.frozenAtMs(), height).encode());
        return "exitMode.recorded";
    }

    /**
     * Gateway readiness gates: the finalized placement of the exit-mode thread ({@link ExitThreadPlacementV1}, which the
     * exit-mode observer reports only for the token named with the pinned thread validator's hash, at that validator's
     * enterprise address, with {@code NORMAL}), recorded once.
     */
    private String recordThreadPlacement(AssetAccounts.Store state, L1Observation observation, byte[] anchor) {
        ExitThreadPlacementV1 claim;
        try {
            claim = ExitThreadPlacementV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException undecodable) {
            return "exitMode.ignored";
        }
        if (!envelope(observation, anchor, claim.txId(), claim.outputIndex(), claim.slot(), claim.blockHash())) {
            return "thread.ignored";
        }
        if (state.get(AssetPaymentsContract.readyThreadKey()).isPresent()) return "thread.duplicate";
        state.put(AssetPaymentsContract.readyThreadKey(), new PaymentsRecords.ReadyFactV1(claim.txId()).encode());
        return "thread.placed";
    }

    private String recordShardBootstrap(AssetAccounts.Store state, L1Observation observation, byte[] anchor) {
        ShardBootstrapObservationV1 claim;
        try {
            claim = ShardBootstrapObservationV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException undecodable) {
            return "bootstrap.ignored";
        }
        if (!settings.domainId().equals(claim.domainId())) return "bootstrap.ignored";
        // ADR-065 D6 (r4, F21): the open vault's bootstrap carries OpenVaultId and event ordinal 16; a dedicated
        // vault's carries its vault id and its index in the settings (gateway readiness gates).
        boolean open = settings.openVault().filter(vault -> vault.openVaultId().equals(claim.vaultId())).isPresent();
        int index = dedicatedIndex(claim.vaultId());
        long ordinal = open ? AssetPaymentsContract.OPEN_VAULT_BOOTSTRAP_ORDINAL : index;
        if ((!open && index < 0)
                || !envelope(observation, anchor, claim.txId(), ordinal, claim.slot(), claim.blockHash())) {
            return "bootstrap.ignored";
        }
        if (claim.status() != ShardBootstrapObservationV1.Status.VERIFIED) return "bootstrap.rejected";
        if (!open) {
            byte[] key = AssetPaymentsContract.readyShardsKey(claim.vaultId());
            if (state.get(key).isPresent()) return "bootstrap.duplicate";
            state.put(key, new PaymentsRecords.ReadyFactV1(claim.txId()).encode());
            return "bootstrap.recorded";
        }
        PaymentsRecords.OpenVaultGateV1 gate = gate(state);
        if (gate.bootstrapped()) return "bootstrap.duplicate";
        state.put(AssetPaymentsContract.openVaultGateKey(), gate.withShardBootstrap(claim.txId()).encode());
        return "bootstrap.recorded";
    }

    /** A dedicated vault's index in the settings, or -1. */
    private int dedicatedIndex(Hash32 vaultId) {
        for (int index = 0; index < settings.vaults().size(); index++) {
            if (settings.vaults().get(index).vaultId().equals(vaultId)) return index;
        }
        return -1;
    }

    /**
     * The 059-D8b deposit gate: first a stable, accepted anchor output of the bootstrap (mint) transaction carrying the
     * genesis membership ({@code epochAt(0)}: member set and threshold) at an anchored app height no greater than the
     * height applying it, whose anchored height is recorded; then the first accepted, non-minting advance at a strictly
     * greater anchored height carrying the approved <b>initial</b> members: its member set and threshold are exactly
     * the genesis membership epoch's, whatever the epoch at the applying height. The anchor validator authorizes an
     * advance against the members of the output it spends, so the genesis threshold signs that first advance and a
     * bootstrap's root never backs credit. A heartbeat (the same anchored height re-published) never opens the gate,
     * nor does an advance carrying a later member set. Gateway readiness gates: a bootstrap that carries another
     * membership, or a later height, is never recorded.
     */
    private String recordAnchor(AssetAccounts.Store state, L1Observation observation, byte[] anchor, long height) {
        AnchorObservationV1 claim;
        try {
            claim = AnchorObservationV1.decode(observation.claim());
        } catch (IllegalArgumentException | ArithmeticException undecodable) {
            return "anchor.ignored";
        }
        if (!envelope(observation, anchor, claim.txId(), claim.outputIndex(), claim.slot(), claim.blockHash())
                || claim.anchored().isEmpty()) {
            return "anchor.ignored";
        }
        PaymentsRecords.OpenVaultGateV1 gate = gate(state);
        AnchorObservationV1.Anchored anchored = claim.anchored().get();
        if (gate.anchorBootstrapTx().isEmpty()) {
            if (!claim.minted()) return "anchor.beforeBootstrap";
            if (!genesisMembers(anchored)) return "anchor.bootstrapOtherMembers";
            if (anchored.height() > height) return "anchor.bootstrapAhead";
            state.put(AssetPaymentsContract.openVaultGateKey(), gate.withAnchorBootstrap(claim.txId(),
                    anchored.height()).encode());
            return "anchor.bootstrap";
        }
        if (gate.anchored() || claim.minted()) return "anchor.noop";
        if (anchored.height() <= gate.anchorBootstrapHeight()) return "anchor.notAnAdvance";
        if (!genesisMembers(anchored)) return "anchor.otherMembers";
        state.put(AssetPaymentsContract.openVaultGateKey(), gate.withAnchorAdvance(claim.txId()).encode());
        return "anchor.advance";
    }

    /** Whether an anchored state carries exactly the genesis membership epoch's member set and threshold. */
    private boolean genesisMembers(AnchorObservationV1.Anchored anchored) {
        AppChainMembershipEpoch epoch = membership.epochAt(0);
        if (epoch == null) return false;
        Set<String> approved = new HashSet<>();
        epoch.members().forEach(member -> approved.add(member.toLowerCase(Locale.ROOT)));
        return anchored.memberKeysHex().equals(approved) && anchored.threshold() == epoch.threshold();
    }

    private static String depositKey(DepositAdmission.Outcome outcome) {
        return switch (outcome.disposition()) {
            case RECORDED -> outcome.record().map(record -> switch (record.status()) {
                case CREDITED -> "deposits.credited";
                case OPERATIONAL -> "deposits.operational";
                case UNCREDITED -> "deposits.uncredited." + record.reason().name();
                case UNATTRIBUTED -> "deposits.unattributed." + record.reason().name();
            }).orElse("deposits.recorded");
            case DUPLICATE -> "deposits.duplicate";
            case IGNORED -> "deposits.ignored";
            case VAULT_CUSTODY -> "deposits.vaultCustody";
        };
    }

    // ------------------------------------------------------------------ payouts (D10)

    /**
     * Confirms one finalized payout observation in one staged transition. A governed claim's reserved
     * value would sit in separate governed counters (D8d); this ledger reserves none yet, so it has none
     * to settle.
     */
    private void confirmPayout(AssetAccounts.Store state, L1Observation observation, AppBlock block, Emit emit) {
        // A store failure escapes (the block is retried); only the observation's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        PayoutConfirmation.Result result;
        try {
            byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                    ? tx.transactionHash() : null;
            PayoutConfirmation confirmation = new PayoutConfirmation(AssetPaymentsContract.PREFIX,
                    settings.payoutObserverId().orElseThrow(), settings.domainId(), settings.exitDelayMs(),
                    vaultId -> registry(staged, vaultId).map(entry ->
                            new PayoutConfirmation.VaultBinding(entry.vaultId(), entry.asset())),
                    settings.openVault().isPresent());
            result = confirmation.apply(staged, new PayoutConfirmation.ObservedPayout(
                    observation.observerId(), anchor, observation.eventOrdinal(), observation.slot(),
                    observation.blockHash(), observation.claim()), block.height(), block.timestamp());
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; the staged writes are dropped and the chain continues (I2).
            dropped("payout", block.height(), unexpected);
            return;
        }
        // ADR-066 D8 (Codex N6, N14): one event per claim result that newly became PAID, in the step's guarded write
        // set.
        List<String> drops = new ArrayList<>();
        try {
            if (emit != null && result.disposition() == PayoutConfirmation.Disposition.RECORDED) {
                byte[] txId = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                        ? tx.transactionHash() : new byte[0];
                for (ClaimLeafV1 leaf : newlyPaid(result)) {
                    if (offer(staged, emit, AssetPaymentsKernel.PAYOUT_CONFIRMED,
                            () -> payoutEvent(staged, leaf, txId, emit))) {
                        drops.add(AssetPaymentsKernel.PAYOUT_CONFIRMED);
                    }
                }
            }
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        }
        countDrops(drops);
        observe("payout", () -> countPayout(result, block.timestamp()));
    }

    private void countPayout(PayoutConfirmation.Result result, long blockTimeMs) {
        if (result.disposition() != PayoutConfirmation.Disposition.RECORDED) {
            diagnostics.count("payouts." + result.disposition().name().toLowerCase(java.util.Locale.ROOT));
            return;
        }
        if (result.claims().isEmpty()) diagnostics.count("payouts.balanceExit");
        if (result.halted()) diagnostics.count("payouts.halted");
        for (PayoutConfirmation.ClaimResult claim : result.claims()) {
            switch (claim.outcome()) {
                case PAID -> {
                    diagnostics.count("payouts.paid");
                    claim.leaf().ifPresent(leaf -> diagnostics.paidAfter(blockTimeMs - leaf.reservedAtMs()));
                }
                case NO_OP -> diagnostics.count("payouts.noop." + claim.reason().name());
                case PAID_MISMATCH -> diagnostics.count("payouts.mismatch." + claim.reason().name());
            }
        }
    }

    /** The consumer's check: the beneficiary is a registered account and the credit cannot overflow. */
    Optional<DepositAdmission.Reason> refuseCredit(AssetAccounts.Store state, AssetAccounts accounts,
                                                   DepositAdmission.CreditInstruction candidate) {
        if (account(state, candidate.beneficiary()).isEmpty()) {
            return Optional.of(DepositAdmission.Reason.UNKNOWN_BENEFICIARY);
        }
        Optional<ExitLeafV1> leaf = accounts.balance(candidate.vaultId(), candidate.beneficiary());
        BigInteger amount = leaf.map(ExitLeafV1::amount).orElse(BigInteger.ZERO).add(candidate.amount());
        BigInteger lovelace = leaf.map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO).add(candidate.minAdaCredit());
        AssetAccounts.VaultCounters counters = accounts.counters(candidate.vaultId());
        if (amount.compareTo(Quantities.MAX_U64) > 0 || lovelace.compareTo(Quantities.MAX_U64) > 0
                || counters.credited().add(candidate.amount()).compareTo(Quantities.MAX_U128) > 0
                || counters.lovelaceCredited().add(candidate.minAdaCredit()).compareTo(Quantities.MAX_U128) > 0) {
            return Optional.of(DepositAdmission.Reason.BALANCE_OVERFLOW);
        }
        return Optional.empty();
    }

    List<Hash32> lanes(AssetAccounts.Store state) {
        if (settings.openVault().isEmpty()) return List.of();
        return state.get(AssetPaymentsContract.lanesKey()).map(PaymentsRecords::decodeLanes).orElse(List.of());
    }

    // ------------------------------------------------------------------ intents (D13, D14; ADR-066 D7)

    /**
     * ADR-066 D7: the standalone driver of {@link AssetPaymentsKernel}. Every intent runs through the kernel's
     * decision, as before D7: an approved plan is committed whole; a business refusal of an authenticated, unused
     * intent consumes it in the replay window; an intent that does not authenticate, has expired, is malformed or was
     * already used writes nothing (D14). All of one intent's writes are committed together in key order. A store
     * failure escapes (the block is retried): no node drops or half-writes an intent another applies.
     *
     * <p>ADR-059 D14 (r28): the receipt, {@code ACCEPTED} from the plan or {@code REJECTED} with the asset and amount
     * the refusal is about, is emitted as an outcome record only after the intent's writes are merged into the block's
     * writer, never from the staged store a deterministic fault may still drop. An emission failure (past the
     * per-block outcome cap) is not the intent's: it fails the block.
     */
    private void processIntent(AssetAccounts.Store state, AppMessage message, int originalIndex, AppBlock block,
                               AppOutcomeEmitter outcomes, ReplayWindow.BlockWork window) {
        mergeIntent(decideIntent(state, message, originalIndex, block), state, block.height(), outcomes, window);
    }

    /**
     * ADR-067 D13: one intent's decision, which its merge carries out: what to count, what to drop, or the writes,
     * the replay-window entry and the receipts to record. Making it reads only, writes nothing and counts nothing.
     */
    sealed interface IntentDecision {
        /** Malformed, unauthenticated, expired or replayed: nothing is written, the counter is counted. */
        record Counted(String counter) implements IntentDecision {
        }

        /** An unexpected failure while deciding: nothing is written; the intent is dropped (D15a). */
        record Dropped(RuntimeException failure) implements IntentDecision {
        }

        /**
         * An authenticated, unused intent: its writes, its replay-window entry ({@code intentId}, expiring at
         * {@code notAfterMs}), recorded at merge in the block's window, and its receipts, emitted once both are
         * merged.
         */
        record Recorded(List<StateMutation> writes, Hash32 intentId, long notAfterMs,
                        List<TransitionPlan.Outcome> receipts, String counter) implements IntentDecision {
        }

        /** A decision that overflowed the stack in an executor task; the merge throws it where serial code would. */
        record Overflowed(StackOverflowError error) implements IntentDecision {
        }
    }

    /**
     * Decides one intent against {@code state} through a read-only, guarded view. A failure of the state store escapes
     * as the store's own exception; every other failure is the intent's ({@link IntentDecision.Dropped}).
     */
    IntentDecision decideIntent(AssetAccounts.Store state, AppMessage message, int originalIndex, AppBlock block) {
        PaymentsMessageV1 decoded;
        try {
            decoded = PaymentsMessageV1.decode(message.getBody());
        } catch (RuntimeException malformed) {
            return new IntentDecision.Counted("intents.unauthenticated"); // malformed: nothing is written (D14)
        }
        try {
            AssetAccounts.Store view = StagedStore.guarded(StagedStore.readOnly(state));
            // R9: every message of a block applied here has a 32-byte message id and sender: proposals and catch-up
            // blocks are refused otherwise (AppChainEngine.java:692-695 and 1296-1299, validFinalizedMessageProfile
            // at 2354-2367), and a local proposal draws only such messages from the pool (944).
            AssetPaymentsKernel.Decided decided = intents.evaluate(decoded,
                    TransitionContext.of(block, originalIndex, message), view).decided();
            List<StateMutation> writes;
            List<TransitionPlan.Outcome> receipts;
            switch (decided.disposition()) {
                case ACCEPTED -> {
                    TransitionPlan plan = ((TransitionDecision.Approved) decided.decision()).plan();
                    writes = new ArrayList<>(plan.mutations());
                    writes.addAll(plan.consumptions());
                    writes.addAll(plan.receipts());
                    receipts = plan.outcomes();
                }
                case REFUSED -> {
                    writes = List.of(); // a refusal writes only its replay-window entry, at merge
                    // P3-3: the receipt is built before anything merges, so a failure building it drops the intent.
                    receipts = List.of(intents.refusalReceipt(decided, block.height()));
                }
                case UNAUTHENTICATED -> {
                    return new IntentDecision.Counted("intents.unauthenticated"); // nothing is written (D14)
                }
                case REPLAYED -> {
                    // Replayed: skipped, so no second receipt is ever emitted.
                    return new IntentDecision.Counted("intents.replayed");
                }
                case FAILED -> {
                    return new IntentDecision.Dropped(decided.failure().orElseThrow());
                }
                default -> throw new IllegalStateException("unknown disposition " + decided.disposition());
            }
            WalletAuthorizer.Authorized authorized = decided.authorized().orElseThrow();
            String counter = decided.disposition() == AssetPaymentsKernel.Disposition.ACCEPTED
                    ? "intents.accepted." + authorized.envelope().action() : "intents.rejected." + decided.code();
            return new IntentDecision.Recorded(writes, authorized.intentId(), authorized.envelope().notAfterMs(),
                    receipts, counter);
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; nothing of this intent is written and the chain continues.
            return new IntentDecision.Dropped(unexpected);
        }
    }

    /**
     * Carries out one intent's decision on {@code state}, in block order: an intent to record has its writes staged
     * and committed whole, in key order; then it is recorded in the block's replay window ({@code window}, ADR-071 D6),
     * once its writes are final; only then is its receipt emitted. A store failure escapes, and the block is applied
     * again. The decision read the window's marker as absent, through a view
     * the parallel executor validated against every earlier merge, and the authorizer applied the window's expiry and
     * span bounds, so the window admits the intent; any other answer fails the block, never the intent. An emission
     * failure (past the per-block outcome cap) is not the intent's: it fails the block.
     */
    void mergeIntent(IntentDecision decision, AssetAccounts.Store state, long height, AppOutcomeEmitter outcomes,
                     ReplayWindow.BlockWork window) {
        switch (decision) {
            case IntentDecision.Counted counted -> diagnostics.count(counted.counter());
            case IntentDecision.Dropped failed -> dropped("intent", height, failed.failure());
            case IntentDecision.Overflowed overflowed -> throw overflowed.error();
            case IntentDecision.Recorded recorded -> {
                StagedStore staged = new StagedStore(StagedStore.guarded(state));
                for (StateMutation write : recorded.writes()) {
                    if (write.kind() == StateMutation.Kind.PUT) {
                        staged.put(write.key(), write.value());
                    } else {
                        staged.delete(write.key());
                    }
                }
                try {
                    staged.commit();
                } catch (StagedStore.StoreFailure failure) {
                    throw failure.original();
                }
                ReplayWindow.Admission admission = window.insert(recorded.intentId().bytes(), recorded.notAfterMs());
                if (admission != ReplayWindow.Admission.ADMITTED) {
                    throw new IllegalStateException("the intents' replay window refused a decided intent: "
                            + admission);
                }
                for (TransitionPlan.Outcome receipt : recorded.receipts()) {
                    outcomes.emit(receipt.lookupKey(), receipt.body());
                }
                observe("intent", () -> diagnostics.count(recorded.counter()));
            }
        }
    }

    /**
     * ADR-065 D9: why {@code record} cannot be released ({@code NOT_RELEASABLE}: not uncredited with a releasable
     * reason; {@code NOT_OPEN_VAULT}: a dedicated vault's record), or empty when it can. Shared by
     * {@code RELEASE_DEPOSIT} and the forced release of D18.
     */
    Optional<String> releaseRefusal(DepositRecordV1 record) {
        if (record.status() != DepositRecordV1.Status.UNCREDITED
                || !DepositRecordV1.RELEASABLE.contains(record.reason())) {
            return Optional.of("NOT_RELEASABLE");
        }
        if (!openVaultRecord(record)) return Optional.of("NOT_OPEN_VAULT");
        return Optional.empty();
    }

    /**
     * ADR-065 D9, D10: the one release transition, {@code UNCREDITED(r)} to {@code UNCREDITED(RELEASED)} at
     * {@code height}, and the held-index entry's removal. Shared by {@code RELEASE_DEPOSIT} and D18.
     */
    void release(AssetAccounts.Store state, Hash32 depositId, DepositRecordV1 record, long height) {
        state.put(depositRecordKey(depositId), record.released(height).encode());
        removeHeld(state, record.beneficiary(), depositId);
    }

    /**
     * Whether an uncredited record with a releasable reason is the open vault's: deposit-shaped, and not under a
     * dedicated vault. The dedicated path records a releasable reason only under a registered dedicated vault (any
     * other id is {@code UNKNOWN_VAULT}), so every other such record is under {@code OpenVaultId} or a lane id.
     */
    private boolean openVaultRecord(DepositRecordV1 record) {
        return record.shape() == org.yanoproject.x.assets.contracts.VaultOutputShape.DEPOSIT
                && !dedicatedIds.contains(record.vaultId());
    }

    // ------------------------------------------------------------------ withdrawals (D7, D11)

    /**
     * D7 step 1 feasibility: a Shelley key-payment address on this network; a pointer only in canonical form within
     * the Conway limits. For a CIP-113 vault (ADR-061 D7): a key-owned smart wallet of the pinned deployment for a
     * claim that carries the asset; a lovelace-only claim may also pay a key address.
     */
    boolean feasible(RegistryEntryV1 entry, byte[] recipient, BigInteger amount) {
        return entry.custody().isPresent()
                ? CardanoAddresses.payableProgrammableRecipient(recipient, entry.custody().get().plbHash(),
                settings.addressNetworkId(), amount.signum() > 0)
                : CardanoAddresses.payableRecipient(recipient, settings.addressNetworkId());
    }

    /**
     * D7: reserves {@code amount} and {@code lovelace} of the account's balance in {@code entry}'s vault and writes the
     * immutable {@code USER_WITHDRAWAL} claim leaf with a {@code RESERVED} status, its dense index entry, and (on a
     * chain with effects) its settlement queue entry. The caller has checked feasibility and the balances. Shared by
     * {@code REQUEST_WITHDRAWAL} and a forced withdrawal (ADR-059 D8g R3), which reserve exactly the same claim.
     * A forced {@code ALL} below the payout minimum (ADR-066 D4) is reserved the same way and, by {@link #queued},
     * joins no settlement queue, so it is paid by {@code Exit} with a supplement.
     */
    Hash32 reserveClaim(StagedStore state, RegistryEntryV1 entry, byte[] accountId, byte[] recipient,
                        BigInteger amount, BigInteger lovelace, long height, long blockTimeMs) {
        Hash32 vaultId = entry.vaultId();
        AssetId asset = entry.asset();
        long sequence = state.get(AssetPaymentsContract.claimSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        AssetValue value = amount.signum() == 0 ? AssetValue.EMPTY : AssetValue.single(asset, amount);
        Hash32 claimId = GatewayIds.claimId(settings.domainId(), vaultId, ClaimKind.USER_WITHDRAWAL, accountId,
                recipient, value, lovelace, sequence);
        ClaimLeafV1 leaf = new ClaimLeafV1(claimId, vaultId, ClaimKind.USER_WITHDRAWAL, value, lovelace, recipient,
                height, blockTimeMs);
        new AssetAccounts(AssetPaymentsContract.PREFIX, state).reserve(vaultId, accountId, amount, lovelace);
        payouts(state).writeReserved(state, leaf);
        state.put(AssetPaymentsContract.claimIndexKey(sequence), claimId.bytes());
        state.put(AssetPaymentsContract.claimSequenceKey(), PaymentsRecords.encodeU64s(sequence + 1));
        if (batching && queued(asset, amount, lovelace)) enqueue(state, vaultId, claimId, blockTimeMs);
        return claimId;
    }

    /** The claim records' layout ({@code claim/}, {@code claim-status/}, {@code domain-status}). */
    private PayoutConfirmation payouts(AssetAccounts.Store state) {
        return new PayoutConfirmation(AssetPaymentsContract.PREFIX, settings.payoutObserverId().orElse("payouts"),
                settings.domainId(), settings.exitDelayMs(), vaultId -> registry(state, vaultId).map(entry ->
                new PayoutConfirmation.VaultBinding(entry.vaultId(), entry.asset())));
    }

    // ------------------------------------------------------------------ forced withdrawals (059-D8g R3, R4; 065-D18)

    /**
     * Records one finalized {@code asset-forced-withdrawal-v1} observation in one staged transition: a request gets
     * exactly one {@code forced/<requestId>} record (R3), a burn deletes it (R4). Processing happens whatever the
     * domain status ({@code PAUSED} and {@code HALTED} included); only the recorded exit-mode freeze turns a request
     * into {@code DOMAIN_FROZEN}.
     *
     * <p>Malformed L1 content is decided at the codec boundary: an undecodable claim or one whose envelope disagrees
     * is ignored (the observer never emits one), and a request without a well-formed datum is {@code MALFORMED}.
     * A store failure propagates and fails the block's application as a whole, so a replay decides the request
     * exactly once, never a rejection on one node where another would reserve; any other exception while deciding is
     * the request's own and records {@code MALFORMED}.
     */
    private void processForced(AssetAccounts.Store state, L1Observation observation, AppBlock block, Emit emit) {
        // A store failure escapes (the block is retried); only the observation's own errors are decided here.
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        String counted;
        List<String> drops = new ArrayList<>();
        try {
            counted = forced(staged, observation, block);
            // ADR-066 D8 (Codex N6): a request recorded by this step (not a duplicate, a burn or an ignored
            // observation), its event in the same guarded write set.
            if (emit != null && (counted.startsWith("rejected.") || counted.equals("reserved")
                    || counted.equals("released"))) {
                if (offer(staged, emit, AssetPaymentsKernel.FORCED_RECORDED,
                        () -> forcedEvent(staged, observation, emit))) {
                    drops.add(AssetPaymentsKernel.FORCED_RECORDED);
                }
            }
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        }
        countDrops(drops);
        observe("forced", () -> diagnostics.count("forced." + counted));
    }

    private String forced(StagedStore state, L1Observation observation, AppBlock block) {
        byte[] anchor = observation.anchor() instanceof L1Observation.TransactionAnchor tx
                ? tx.transactionHash() : null;
        ForcedWithdrawalObservationV1 claim;
        try {
            claim = ForcedWithdrawalObservationV1.decode(observation.claim());
        } catch (RuntimeException undecodable) {
            return "ignored";
        }
        if (!envelope(observation, anchor, claim.txId(), claim.eventOrdinal(), claim.slot(), claim.blockHash())) {
            return "ignored";
        }
        byte[] key = AssetPaymentsContract.forcedKey(claim.requestId());
        if (claim.kind() == ForcedWithdrawalObservationV1.Kind.BURN) {
            // R4: a burned token can never be referenced again, so its record is no longer needed.
            if (state.get(key).isEmpty()) return "burn.unrecorded";
            state.delete(key);
            return "burn.pruned";
        }
        if (state.get(key).isPresent()) return "duplicate";
        StagedStore action = new StagedStore(state);
        PaymentsRecords.ForcedRecordV1 record;
        try {
            record = decideForced(action, claim, block);
        } catch (StagedStore.StoreFailure failure) {
            // A failure of the store itself (the store is guarded) is never a decision: it propagates and fails the
            // block's application, so a replay decides the request exactly once.
            throw failure;
        } catch (RuntimeException invalid) {
            // FW5, FW7: any other exception comes from the request's own content and is deterministic on every node
            // and in every replay, so the request is decided MALFORMED and its partial writes are dropped. One such
            // request can never halt block application (which would stop anchoring and open exit mode).
            dropped("forced", block.height(), invalid);
            record = rejected(PaymentsRecords.ForcedReason.MALFORMED, block.height());
        }
        if (record.outcome() != PaymentsRecords.ForcedOutcome.REJECTED) action.commit();
        state.put(key, record.encode());
        return record.outcome() == PaymentsRecords.ForcedOutcome.REJECTED
                ? "rejected." + record.reason().name() : record.outcome().name().toLowerCase(Locale.ROOT);
    }

    private static PaymentsRecords.ForcedRecordV1 rejected(PaymentsRecords.ForcedReason reason, long height) {
        return PaymentsRecords.ForcedRecordV1.rejected(reason, height);
    }

    /**
     * R3: the request's one outcome. No registry status rejects it: a paused, held, winding-down or retired vault
     * still reserves (r10, ADR-061 D14). Its {@code VaultId} field names a dedicated vault or a listed lane (a
     * withdrawal), or, with an open vault, is looked up as a {@code DepositId} (ADR-065 D18, a release); on a chain
     * without an open vault any other id is {@code UNKNOWN_VAULT} with no deposit lookup (FR6, I55).
     */
    private PaymentsRecords.ForcedRecordV1 decideForced(StagedStore state, ForcedWithdrawalObservationV1 claim,
                                                       AppBlock block) {
        long height = block.height();
        if (!settings.domainId().equals(claim.domainId())) {
            return rejected(PaymentsRecords.ForcedReason.WRONG_DOMAIN, height);
        }
        if (claim.request().isEmpty()) return rejected(PaymentsRecords.ForcedReason.MALFORMED, height);
        if (frozen(state)) return rejected(PaymentsRecords.ForcedReason.DOMAIN_FROZEN, height);
        ForcedWithdrawalDatumV1 request = claim.request().get();
        Optional<RegistryEntryV1> entry = registry(state, request.vaultId());
        if (entry.isPresent()) return forcedWithdrawal(state, entry.get(), request, block);
        if (settings.openVault().isEmpty()) return rejected(PaymentsRecords.ForcedReason.UNKNOWN_VAULT, height);
        return forcedRelease(state, request, height);
    }

    /**
     * R3 {@code RESERVED}: the same claim a voluntary {@code REQUEST_WITHDRAWAL} reserves (D7), for the account's
     * <b>current</b> owner credential. {@code ALL} withdraws the whole available balance. An ADA claim carries no
     * {@code vaultLovelace}; a token claim spends {@code min(min-ADA credit, payout-lovelace-cap)} of the credit as its
     * {@code vaultLovelace}; a token request that resolves to no tokens ({@code ALL} of an empty token balance) is a
     * credit-only claim of the whole credit. Then the D7 and D11 checks, in the voluntary order.
     */
    private PaymentsRecords.ForcedRecordV1 forcedWithdrawal(StagedStore state, RegistryEntryV1 entry,
                                                            ForcedWithdrawalDatumV1 request, AppBlock block) {
        long height = block.height();
        byte[] accountId = request.accountId();
        Optional<AccountRecordV1> account = account(state, accountId);
        if (account.isEmpty()) return rejected(PaymentsRecords.ForcedReason.UNKNOWN_ACCOUNT, height);
        if (!Arrays.equals(account.get().keyHash(), request.requesterKeyHash())) {
            return rejected(PaymentsRecords.ForcedReason.NOT_OWNER, height);
        }
        Optional<ExitLeafV1> balance = new AssetAccounts(AssetPaymentsContract.PREFIX, state)
                .balance(entry.vaultId(), accountId);
        BigInteger available = balance.map(ExitLeafV1::amount).orElse(BigInteger.ZERO);
        BigInteger credit = balance.map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO);
        BigInteger amount = request.amount().orElse(available);
        BigInteger minAda = BigInteger.valueOf(settings.minAdaPayout());
        BigInteger lovelace;
        boolean belowMinimum;
        if (entry.asset().isAda()) {
            lovelace = BigInteger.ZERO;
            belowMinimum = amount.compareTo(minAda) < 0;
        } else if (amount.signum() == 0) {
            lovelace = credit;
            belowMinimum = lovelace.compareTo(minAda) < 0;
        } else {
            lovelace = credit.min(BigInteger.valueOf(settings.payoutLovelaceCap()));
            belowMinimum = false;
        }
        if (!feasible(entry, request.recipient(), amount)) {
            return rejected(PaymentsRecords.ForcedReason.INFEASIBLE_RECIPIENT, height);
        }
        // ADR-066 D4 (r9): a forced ALL whose amount or min-ADA credit is positive is reserved even below the
        // minimum, for any account; such a claim is never queued and is paid by Exit with a lovelace supplement.
        boolean exitOnly = belowMinimum && request.all() && (amount.signum() > 0 || lovelace.signum() > 0);
        if (belowMinimum && !exitOnly) return rejected(PaymentsRecords.ForcedReason.BELOW_MINIMUM, height);
        if (available.compareTo(amount) < 0) return rejected(PaymentsRecords.ForcedReason.INSUFFICIENT_BALANCE, height);
        Hash32 claimId = reserveClaim(state, entry, accountId, request.recipient(), amount, lovelace, block.height(),
                block.timestamp());
        return PaymentsRecords.ForcedRecordV1.reserved(claimId, height);
    }

    /**
     * ADR-065 D18: a forced release of a held deposit, the {@code VaultId} field naming its {@code DepositId}. It is
     * released exactly as {@code RELEASE_DEPOSIT} would release it (the same refusal and the same transition), when
     * the datum's {@code AccountId} is the record's beneficiary and {@code requesterKeyHash} is that account's owner:
     * its current owner credential when registered, else the key whose account id, as a payment (kind 0) or a stake
     * (kind 1) credential, is the beneficiary.
     * An exact amount is {@code MALFORMED}; the withdrawal checks do not apply.
     */
    private PaymentsRecords.ForcedRecordV1 forcedRelease(StagedStore state, ForcedWithdrawalDatumV1 request,
                                                         long height) {
        Hash32 depositId = request.vaultId();
        Optional<DepositRecordV1> found = state.get(depositRecordKey(depositId)).map(DepositRecordV1::decode);
        if (found.isEmpty()) return rejected(PaymentsRecords.ForcedReason.UNKNOWN_VAULT, height);
        if (!request.all()) return rejected(PaymentsRecords.ForcedReason.MALFORMED, height);
        DepositRecordV1 record = found.get();
        if (releaseRefusal(record).isPresent()) return rejected(PaymentsRecords.ForcedReason.NOT_RELEASABLE, height);
        byte[] beneficiary = record.beneficiary();
        boolean owner = Arrays.equals(request.accountId(), beneficiary) && account(state, beneficiary)
                .map(registered -> Arrays.equals(registered.keyHash(), request.requesterKeyHash()))
                .orElseGet(() -> java.util.stream.Stream.of(CardanoCredential.Kind.values()).anyMatch(kind ->
                        Arrays.equals(WalletAuthorizer.accountId(new CardanoCredential(kind,
                                request.requesterKeyHash(), settings.addressNetworkId())), beneficiary)));
        if (!owner) return rejected(PaymentsRecords.ForcedReason.NOT_OWNER, height);
        release(state, depositId, record, height);
        return PaymentsRecords.ForcedRecordV1.released(depositId, height);
    }

    // ------------------------------------------------------------------ settlement batches (D7 step 4)

    /**
     * Whether a reserved claim joins a settlement queue ({@link AssetPaymentsContract#queuedForSettlement}, shared
     * with the domain API). A token claim whose {@code vaultLovelace} is below
     * {@code settlement.min-queued-vault-lovelace} could be paid by a co-signed batch only with a supplement from the
     * operator's fee wallet (D11), which the executor refuses by default; batching it would only cycle effects, so it
     * stays {@code RESERVED} and payable by {@code Exit}, where the relayer or the user supplements it. ADA and
     * credit-only claims queue when they pay at least {@code min-ada-payout}; below it they are ADR-066 D4's forced
     * {@code ALL}s, never queued.
     */
    private boolean queued(AssetId asset, BigInteger amount, BigInteger vaultLovelace) {
        return AssetPaymentsContract.queuedForSettlement(asset, amount, vaultLovelace, settings.minAdaPayout(),
                settings.settlement().minQueuedVaultLovelace());
    }

    private void enqueue(AssetAccounts.Store state, Hash32 vaultId, Hash32 claimId, long queuedAtMs) {
        int shard = SettlementBatchV1.shardOf(claimId);
        byte[] metaKey = AssetPaymentsContract.settleQueueMetaKey(vaultId, shard);
        long[] meta = state.get(metaKey).map(bytes -> PaymentsRecords.decodeU64s(bytes, 2)).orElse(new long[] {0, 0});
        state.put(AssetPaymentsContract.settleQueueKey(vaultId, shard, meta[1]), queueEntry(claimId, queuedAtMs));
        state.put(metaKey, PaymentsRecords.encodeU64s(meta[0], meta[1] + 1));
        // ADR-065 D6: on a chain with an open vault every queue with work, a dedicated vault's included, joins the
        // active set the flush visits; a chain without one keeps its flush unchanged (I55).
        if (settings.openVault().isPresent()) markActive(state, vaultId, shard);
    }

    private static PaymentsRecords.ActiveQueuesV1 activeQueues(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.activeQueuesKey()).map(PaymentsRecords.ActiveQueuesV1::decode)
                .orElse(PaymentsRecords.ActiveQueuesV1.EMPTY);
    }

    private static void markActive(AssetAccounts.Store state, Hash32 id, int shard) {
        PaymentsRecords.ActiveQueuesV1 active = activeQueues(state);
        PaymentsRecords.ActiveQueuesV1 next = active.with(id, shard);
        if (active.entries().isEmpty() || !Arrays.equals(next.encode(), active.encode())) {
            state.put(AssetPaymentsContract.activeQueuesKey(), next.encode());
        }
    }

    private static boolean queueEmpty(AssetAccounts.Store state, Hash32 vaultId, int shard) {
        return state.get(AssetPaymentsContract.settleQueueMetaKey(vaultId, shard))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 2)).map(meta -> meta[1] <= meta[0]).orElse(true);
    }

    /**
     * Emits at most one batch per shard queue per block, for every queue that holds a full batch or whose oldest claim
     * has waited {@code settlement.batch-wait-ms}. Without an open vault, queues are visited in registry and shard
     * order, so every member emits the same effects in the same order, and an emission the runtime refuses (a
     * per-block limit) leaves that queue as it was for a later block while the other queues still emit. With an open
     * vault, the active {@code (vault or lane, shard)} pairs are visited round-robin ({@link #flushActive}). After the
     * exit-mode freeze nothing is emitted: no co-signed {@code Settle} can pay in {@code EXIT} (ADR-065 D16).
     */
    private void flushSettlementBatches(AssetAccounts.Store state, AppBlock block, AppEffectEmitter effects) {
        if (!batching || effects == null || frozen(state)) return;
        AssetPaymentsSettings.Settlement policy = settings.settlement();
        if (settings.openVault().isPresent()) {
            flushActive(state, block, effects, policy);
        } else {
            flushDedicated(state, block, effects, policy);
        }
    }

    /** One active queue, keyed by its vault or lane id and shard: the stable order of the round-robin. */
    private record Pair(Hash32 id, int shard) {
        boolean atOrAfter(Optional<Hash32> cursorId, int cursorShard) {
            if (cursorId.isEmpty()) return true;
            int order = id.compareTo(cursorId.get());
            return order > 0 || (order == 0 && shard >= cursorShard);
        }
    }

    /**
     * ADR-065 D6: the active {@code (vault or lane, shard)} pairs in their stable key order (id bytes, then shard),
     * visited round-robin from the stored cursor key. The visit stops at the first effect-limit refusal and the cursor
     * becomes that pair, so the next block resumes there; a queue that empties and refills keeps its key, so it never
     * overtakes a waiting pair and every ready queue emits within one pass of the keys. Without a refusal, the cursor
     * moves one pair on only when a batch was emitted; a block in which nothing emits leaves {@code ap/active-queues}
     * as it was (no root churn while queues wait out {@code settlement.batch-wait-ms}). Other failures drop that
     * pair's staged writes and the visit continues. A queue left empty leaves the set.
     */
    private void flushActive(AssetAccounts.Store state, AppBlock block, AppEffectEmitter effects,
                             AssetPaymentsSettings.Settlement policy) {
        PaymentsRecords.ActiveQueuesV1 active = activeQueues(state);
        List<Pair> pairs = new ArrayList<>();
        for (PaymentsRecords.ActiveQueue entry : active.entries()) {
            for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                if ((entry.shards() & (1 << shard)) != 0) pairs.add(new Pair(entry.id(), shard));
            }
        }
        if (pairs.isEmpty()) return;
        int start = 0;
        while (start < pairs.size() && !pairs.get(start).atOrAfter(active.cursorId(), active.cursorShard())) start++;
        if (start == pairs.size()) start = 0;
        Map<Hash32, Integer> shards = new LinkedHashMap<>();
        active.entries().forEach(entry -> shards.put(entry.id(), entry.shards()));
        Pair resume = null;
        boolean emitted = false;
        for (int step = 0; step < pairs.size(); step++) {
            Pair pair = pairs.get((start + step) % pairs.size());
            StagedStore staged = new StagedStore(StagedStore.guarded(state));
            try {
                long before = batchSequence(staged);
                if (flushQueue(staged, pair.id(), pair.shard(), block, effects, policy)) {
                    emitted |= batchSequence(staged) != before;
                    staged.commit();
                }
            } catch (EffectLimitExceededException limit) {
                // The block's effect budget is spent: stop here and start the next block at this pair.
                diagnostics.count("batches.notEmitted");
                resume = pair;
                break;
            } catch (StagedStore.StoreFailure failure) {
                throw failure.original();
            } catch (RuntimeException refused) {
                diagnostics.count("batches.notEmitted");
            }
            if (queueEmpty(state, pair.id(), pair.shard())) {
                shards.merge(pair.id(), ~(1 << pair.shard()), (bits, clear) -> bits & clear);
            }
        }
        Optional<Hash32> cursorId = active.cursorId();
        int cursorShard = active.cursorShard();
        if (emitted) {
            Pair next = resume != null ? resume : pairs.get((start + 1) % pairs.size());
            cursorId = Optional.of(next.id());
            cursorShard = next.shard();
        }
        List<PaymentsRecords.ActiveQueue> kept = new ArrayList<>();
        shards.forEach((id, bits) -> {
            if (bits != 0) kept.add(new PaymentsRecords.ActiveQueue(id, bits));
        });
        if (kept.isEmpty()) {
            state.delete(AssetPaymentsContract.activeQueuesKey());
            return;
        }
        PaymentsRecords.ActiveQueuesV1 next = new PaymentsRecords.ActiveQueuesV1(cursorId, cursorShard, kept);
        if (!Arrays.equals(next.encode(), active.encode())) {
            state.put(AssetPaymentsContract.activeQueuesKey(), next.encode());
        }
    }

    private static long batchSequence(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.settleBatchSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
    }

    private void flushDedicated(AssetAccounts.Store state, AppBlock block, AppEffectEmitter effects,
                                AssetPaymentsSettings.Settlement policy) {
        for (RegistryEntryV1 vault : settings.vaults()) {
            for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                StagedStore staged = new StagedStore(StagedStore.guarded(state));
                try {
                    if (!flushQueue(staged, vault.vaultId(), shard, block, effects, policy)) continue;
                    staged.commit();
                } catch (StagedStore.StoreFailure failure) {
                    throw failure.original();
                } catch (RuntimeException refused) {
                    // Deterministic on every member; this shard's staged writes are dropped and the next shard runs.
                    // A per-block effect limit lands here by design, so it is counted but not logged as a failure.
                    diagnostics.count("batches.notEmitted");
                }
            }
        }
    }

    private boolean flushQueue(StagedStore state, Hash32 vaultId, int shard, AppBlock block, AppEffectEmitter effects,
                               AssetPaymentsSettings.Settlement policy) {
        byte[] metaKey = AssetPaymentsContract.settleQueueMetaKey(vaultId, shard);
        Optional<byte[]> stored = state.get(metaKey);
        if (stored.isEmpty()) return false;
        long[] meta = PaymentsRecords.decodeU64s(stored.get(), 2);
        long pending = meta[1] - meta[0];
        if (pending <= 0) return false;
        long oldest = queueEntryTime(state.get(AssetPaymentsContract.settleQueueKey(vaultId, shard, meta[0]))
                .orElseThrow(() -> new IllegalStateException("settlement queue entry missing")));
        boolean due = pending >= batchCap || block.timestamp() - oldest >= policy.batchWaitMs();
        if (!due) return false;
        List<Hash32> ids = new ArrayList<>();
        long head = meta[0];
        PayoutConfirmation records = payouts(state);
        while (head < meta[1] && ids.size() < batchCap) {
            byte[] key = AssetPaymentsContract.settleQueueKey(vaultId, shard, head);
            Hash32 claimId = queueEntryClaim(state.get(key).orElseThrow(() ->
                    new IllegalStateException("settlement queue entry missing")));
            state.delete(key);
            head++;
            // A claim paid by a proof Exit while queued needs no co-signed batch.
            boolean reserved = records.claimStatus(state, claimId)
                    .filter(status -> status.status() == SettlementRecords.ClaimStatus.RESERVED).isPresent();
            if (reserved && !ids.contains(claimId)) ids.add(claimId);
        }
        state.put(metaKey, PaymentsRecords.encodeU64s(head, meta[1]));
        if (ids.isEmpty()) return true;
        long sequence = state.get(AssetPaymentsContract.settleBatchSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        SettlementBatchV1 batch = new SettlementBatchV1(vaultId, shard, ids);
        effects.emit(EffectIntent.of(SettlementBatchV1.EFFECT_TYPE, batch.encode())
                .scope(SettlementBatchV1.scope(sequence))
                .gate(FinalityGate.APP_FINAL)
                .result(ResultPolicy.CHAIN)
                .expiryBlocks(policy.expiryBlocks())
                .build());
        state.put(AssetPaymentsContract.settleBatchKey(sequence), batch.encode());
        state.put(AssetPaymentsContract.settleBatchSequenceKey(), PaymentsRecords.encodeU64s(sequence + 1));
        diagnostics.count("batches.emitted");
        return true;
    }

    /**
     * Closes one batch on any result, {@code CONFIRMED}, {@code FAILED} or {@code EXPIRED} (after the exit-mode freeze
     * without re-queuing anything, ADR-065 D16): it drops the batch record
     * and re-queues every claim of the batch that is still {@code RESERVED} in committed state, so it is batched again
     * (D7 step 4). A confirmed result is one member's attestation and may come from a Settle that rolled back, or
     * have paid only part of the batch; only the payout observer moves a claim to {@code PAID} (D10, I12), and only
     * that takes it out of settlement.
     */
    @Override
    public void onEffectResult(AppBlockExecutionContext context, EffectResult result, AppStateWriter writer,
                               AppEffectEmitter effects) {
        if (!SettlementBatchV1.EFFECT_TYPE.equals(result.type())) return;
        long sequence = SettlementBatchV1.sequenceOf(result.scope());
        if (sequence < 0) return;
        AssetPaymentsParallelDriver.beginDiagnostics(diagnostics, context, context.block().height(),
                settings.componentId().isEmpty());
        AssetAccounts.Store state = StagedStore.over(writer);
        StagedStore staged = new StagedStore(StagedStore.guarded(state));
        try {
            byte[] key = AssetPaymentsContract.settleBatchKey(sequence);
            Optional<byte[]> record = staged.get(key);
            if (record.isEmpty()) return;
            staged.delete(key);
            // ADR-065 D16: after the exit-mode freeze a closed batch is only closed; its claims are paid by proof
            // Exit against the frozen root, never re-queued for a co-signed Settle.
            if (batching && !frozen(staged)) {
                SettlementBatchV1 batch = SettlementBatchV1.decode(record.get());
                PayoutConfirmation records = payouts(staged);
                for (Hash32 claimId : batch.claimIds()) {
                    boolean reserved = records.claimStatus(staged, claimId)
                            .filter(status -> status.status() == SettlementRecords.ClaimStatus.RESERVED).isPresent();
                    if (reserved) enqueue(staged, batch.vaultId(), claimId, context.block().timestamp());
                }
            }
            staged.commit();
        } catch (StagedStore.StoreFailure failure) {
            throw failure.original();
        } catch (RuntimeException unexpected) {
            // Deterministic on every member; nothing is written.
            dropped("effect-result", context.block().height(), unexpected);
            return;
        }
        observe("effect-result", () -> diagnostics.count("batches.closed." + result.outcome().name()));
    }

    private static byte[] queueEntry(Hash32 claimId, long queuedAtMs) {
        Array array = new Array();
        array.add(AssetCbor.bstr(claimId.bytes()));
        array.add(AssetCbor.uint(queuedAtMs));
        return AssetCbor.encode(array);
    }

    private static Hash32 queueEntryClaim(byte[] entry) {
        return Hash32.of(AssetCbor.bytes(AssetCbor.decodeArray(entry, 2).getDataItems().getFirst(), 32, 32));
    }

    private static long queueEntryTime(byte[] entry) {
        List<DataItem> items = AssetCbor.decodeArray(entry, 2).getDataItems();
        return AssetCbor.uintLong(items.get(1));
    }

    // ------------------------------------------------------------------ committed queries (D9)

    /**
     * The node-local proof-retention floor (ADR-059 D8g §7, ADR-065 D16): once exit mode is recorded, the frozen
     * height, so a node keeps serving every proof from the frozen root on (the status leaf, exit leaves, reserved
     * claims, deposit records and absences the user exits prove). After the freeze the ledger refuses every intent,
     * reservation and credit, so the state kept above the frozen height stays bounded. Empty before exit mode.
     */
    // ------------------------------------------------------------------ after-commit events (ADR-066 D8)

    /** The block's subscriptions and the producing observation message's authenticated origin. */
    private record Emit(AfterCommitEvents.Subscription subscription, AfterCommitEvents.Origin origin) { }

    /**
     * ADR-066 D8, framework item 6: this machine holds users' balances and names the exit-mode proof-retention floor,
     * so a composite never retires it.
     */
    @Override
    public boolean retainsCustody() {
        return true;
    }

    /**
     * ADR-066 D8, framework item 5: with effects, the settlement flush emits batches each block and parks its
     * round-robin cursor on the effect quota, so a payments component needs a quota of at least one.
     */
    @Override
    public int requiredEffectsPerBlock() {
        return batching ? 1 : 0;
    }

    /**
     * Offers one after-commit event into its step's guarded write set. Building it never fails the step: an event
     * whose content cannot be built or encoded is recorded as dropped, like one that does not fit the queue. A
     * {@link StagedStore.StoreFailure} is never caught here; the caller rethrows it and the block fails.
     *
     * @return whether the subscribed event was dropped
     */
    private boolean offer(StagedStore staged, Emit emit, String event,
                          java.util.function.Supplier<Map<String, Object>> fields) {
        if (emit == null || !emit.subscription().subscribes(event)) return false;
        byte[] payload;
        try {
            payload = TransitionScalars.encode(fields.get());
        } catch (StagedStore.StoreFailure failure) {
            throw failure;
        } catch (RuntimeException unbuildable) {
            payload = null;
        }
        return AfterCommitEvents.offer(afterStore(staged), emit.subscription(), event, payload, emit.origin())
                .isEmpty();
    }

    /**
     * ADR-066 D8 (Codex N14): the claims a recorded payout newly made {@code PAID}, from its claim results only. A
     * governed claim is also reported among {@code governed()}, for the counters; it fires once.
     */
    static List<ClaimLeafV1> newlyPaid(PayoutConfirmation.Result result) {
        if (result.disposition() != PayoutConfirmation.Disposition.RECORDED) return List.of();
        return result.claims().stream().filter(claim -> claim.outcome() == PayoutConfirmation.Outcome.PAID)
                .flatMap(claim -> claim.leaf().stream()).toList();
    }

    /** Codex N18: dropped after-commit events are counted, and a doctor flags a non-zero count. */
    private void countDrops(List<String> drops) {
        if (drops.isEmpty()) return;
        observe("after", () -> drops.forEach(event -> diagnostics.count("after.dropped." + event)));
    }

    private static AfterCommitEvents.Store afterStore(AssetAccounts.Store state) {
        return new AfterCommitEvents.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return state.get(key); }
            @Override public void put(byte[] key, byte[] value) { state.put(key, value); }
            @Override public void delete(byte[] key) { state.delete(key); }
        };
    }

    /** The deposit records a step wrote, for one {@code deposit.recorded} event each. */
    private List<DepositRecordV1> depositRecords(StagedStore staged, Emit emit) {
        List<DepositRecordV1> recorded = new ArrayList<>();
        if (emit != null && emit.subscription().subscribes(AssetPaymentsKernel.DEPOSIT_RECORDED)) {
            for (StateMutation write : staged.mutations()) {
                if (write.kind() != StateMutation.Kind.PUT) continue;
                try {
                    DepositRecordV1 record = DepositRecordV1.decode(write.value());
                    if (Arrays.equals(write.key(), depositRecordKey(record.depositId()))) recorded.add(record);
                } catch (StagedStore.StoreFailure failure) {
                    throw failure;
                } catch (RuntimeException notARecord) {
                    // Another write of the step.
                }
            }
        }
        return recorded;
    }

    private Map<String, Object> depositEvent(AssetAccounts.Store state, DepositRecordV1 record, Emit emit) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("depositId", record.depositId().bytes());
        if (record.beneficiary().length > 0) fields.put("account", record.beneficiary());
        if (record.reason() != DepositAdmission.Reason.MIXED_ASSETS) {
            registry(state, record.vaultId()).ifPresent(entry -> fields.put("asset", entry.asset().toString()));
        }
        fields.put("status", record.status().name());
        fields.putAll(AssetPaymentsKernel.quantityFields("amount", record.status() == DepositRecordV1.Status.CREDITED
                ? record.creditedAmount() : record.registeredQuantity()));
        origin(fields, emit);
        return fields;
    }

    private Map<String, Object> payoutEvent(AssetAccounts.Store state, ClaimLeafV1 leaf, byte[] txId, Emit emit) {
        AssetId asset = registry(state, leaf.vaultId()).map(RegistryEntryV1::asset).orElseThrow();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("claimId", leaf.claimId().bytes());
        fields.put("recipient", leaf.recipient());
        fields.put("asset", asset.toString());
        fields.put("l1TxId", txId);
        fields.putAll(AssetPaymentsKernel.quantityFields("amount", leaf.value().quantityOf(asset)));
        origin(fields, emit);
        return fields;
    }

    private Map<String, Object> forcedEvent(AssetAccounts.Store state, L1Observation observation, Emit emit) {
        ForcedWithdrawalObservationV1 claim = ForcedWithdrawalObservationV1.decode(observation.claim());
        PaymentsRecords.ForcedRecordV1 record = state.get(AssetPaymentsContract.forcedKey(claim.requestId()))
                .map(PaymentsRecords.ForcedRecordV1::decode).orElseThrow();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("requestId", claim.requestId().bytes());
        if (record.reason() != PaymentsRecords.ForcedReason.MALFORMED) {
            claim.request().ifPresent(request -> fields.put("account", request.accountId()));
        }
        fields.put("outcome", record.outcome().name());
        origin(fields, emit);
        return fields;
    }

    private static void origin(Map<String, Object> fields, Emit emit) {
        fields.put("originHeight", emit.origin().height());
        fields.put("originIndex", (long) emit.origin().index());
    }

    /**
     * ADR-059 D8g §7 (r28), framework addition 13: the state a {@code published} chain discloses in full, exactly
     * what exits need without operators ({@link AssetPaymentsContract#PUBLIC_STATE_PREFIXES}). A composite scopes
     * them to this component's id.
     */
    @Override
    public List<DisclosureRule> publicStatePrefixes() {
        return PUBLIC_STATE_RULES;
    }

    static final List<DisclosureRule> PUBLIC_STATE_RULES = AssetPaymentsContract.PUBLIC_STATE_PREFIXES.stream()
            .map(DisclosureRule::prefix).toList();

    /**
     * ADR-059 D8g §7: in {@code published}, the genesis {@code checkpoint-interval-blocks} fixes the checkpoint roots
     * of the publication worker; other modes publish nothing.
     */
    @Override
    public OptionalLong publicationCheckpointIntervalBlocks() {
        DataAvailability da = settings.dataAvailability();
        return da.mode() == DataAvailability.Mode.PUBLISHED
                ? OptionalLong.of(da.checkpointIntervalBlocks()) : OptionalLong.empty();
    }

    /**
     * ADR-059 D8g §7, trigger (c): in {@code published}, when the anchored status is {@code PAUSED} and the committed
     * status is {@code ACTIVE}, the resume height (the committed record's {@code sinceHeight}) is the smallest advance
     * that clears the pause, so the leader anchors it first, within its step cap. Every member pages on the same
     * condition.
     */
    @Override
    public OptionalLong anchorTargetHint(AppStateReader committedState, AppStateReader anchoredState,
                                         long anchoredHeight) {
        if (settings.dataAvailability().mode() != DataAvailability.Mode.PUBLISHED || anchoredHeight < 1) {
            return OptionalLong.empty();
        }
        try {
            Optional<byte[]> committed = committedState.get(AssetPaymentsContract.domainStatusKey());
            Optional<byte[]> anchored = anchoredState.get(AssetPaymentsContract.domainStatusKey());
            if (committed.isEmpty() || anchored.isEmpty()) return OptionalLong.empty();
            DomainStatusV1 now = DomainStatusV1.decode(committed.get());
            DomainStatusV1 then = DomainStatusV1.decode(anchored.get());
            return now.status() == DomainStatusV1.Status.ACTIVE && then.status() == DomainStatusV1.Status.PAUSED
                    && now.sinceHeight() > anchoredHeight ? OptionalLong.of(now.sinceHeight()) : OptionalLong.empty();
        } catch (RuntimeException malformed) {
            return OptionalLong.empty();
        }
    }

    @Override
    public OptionalLong proofRetentionFloor(AppStateReader committedState) {
        Optional<byte[]> recorded = committedState.get(AssetPaymentsContract.exitModeKey());
        if (recorded.isEmpty()) return OptionalLong.empty();
        try {
            return OptionalLong.of(PaymentsRecords.ExitModeV1.decode(recorded.get()).frozenHeight());
        } catch (RuntimeException malformed) {
            return OptionalLong.of(0); // an unreadable record keeps every proof
        }
    }

    /**
     * The {@link SettlementQueries} the settlement executor, the deposit acceptor, the exit relayer and the
     * reconciliation (D15) read, and the governance status the members' governance route reads
     * ({@link PaymentsGovernanceV1#STATUS_QUERY}).
     */
    @Override
    public byte[] query(String path, byte[] params, AppQueryContext state) {
        AssetAccounts.Store store = StagedStore.readOnly(state);
        PayoutConfirmation records = payouts(store);
        byte[] request = params == null ? new byte[0] : params;
        try {
            return switch (path) {
                case SettlementQueries.CLAIM -> {
                    Hash32 claimId = Hash32.of(request);
                    yield SettlementQueries.encodeClaim(store.get(records.claimLeafKey(claimId)),
                            store.get(records.claimStatusKey(claimId)));
                }
                case SettlementQueries.DOMAIN_STATUS -> store.get(records.domainStatusKey()).orElse(new byte[0]);
                case SettlementQueries.CLAIM_COUNT -> SettlementQueries.encodeCount(
                        store.get(AssetPaymentsContract.claimSequenceKey())
                                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L));
                case SettlementQueries.CLAIM_BY_SEQUENCE -> store.get(AssetPaymentsContract.claimIndexKey(
                        SettlementQueries.decodeSequence(request))).orElse(new byte[0]);
                case SettlementQueries.DEPOSIT -> store.get(depositRecordKey(Hash32.of(request)))
                        .orElse(new byte[0]);
                case SettlementQueries.REGISTRY -> store.get(AssetPaymentsContract.registryKey(Hash32.of(request)))
                        .orElse(new byte[0]);
                // ADR-061 D14: a CIP-113 asset's hold, which members read before they co-sign a Settle.
                case SettlementQueries.VAULT_HOLD -> registry(store, Hash32.of(request))
                        .filter(entry -> entry.custody().isPresent())
                        .map(entry -> SettlementQueries.encodeHold(entry.status().held())).orElse(new byte[0]);
                // ADR-061 D10 rule 6: the approved tuple of a dispatcher, which builders and members use.
                case SettlementQueries.CIP113_WIRING -> settings.cip113ParamsPolicy()
                        .flatMap(policy -> wiring(policy).approvedForDispatcher(store, request))
                        .map(SettlementQueries::encodeWiring).orElse(new byte[0]);
                case SettlementQueries.VAULT_OUTPUT -> settings.cip113ParamsPolicy().flatMap(policy -> store.get(
                        cip113OutputKey(request))).orElse(new byte[0]);
                // ADR-065: the open-vault state the domain API, the executor and the relayers read.
                case OpenVaultQueries.LANES -> store.get(AssetPaymentsContract.lanesKey()).orElse(new byte[0]);
                case OpenVaultQueries.HELD -> store.get(AssetPaymentsContract.heldKey(request)).orElse(new byte[0]);
                case OpenVaultQueries.LANE_FLOOR -> store.get(AssetPaymentsContract.laneFloorKey(Hash32.of(request)))
                        .orElse(new byte[0]);
                case OpenVaultQueries.OPEN_VAULT_GATE -> store.get(AssetPaymentsContract.openVaultGateKey())
                        .orElse(new byte[0]);
                case OpenVaultQueries.EXIT_MODE -> store.get(AssetPaymentsContract.exitModeKey()).orElse(new byte[0]);
                case AFTER_QUEUE -> store.get(AfterCommitEvents.headerKey()).orElse(new byte[0]);
                case SettlementQueries.VAULT_COUNTERS -> {
                    Hash32 vaultId = Hash32.of(request);
                    if (registry(store, vaultId).isEmpty()) {
                        throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST, "unknown vault");
                    }
                    yield SettlementQueries.encodeCounters(state.committedHeight(),
                            new AssetAccounts(AssetPaymentsContract.PREFIX, store).counters(vaultId));
                }
                // ADR-066 D6a (J3): the committed block's time, so a view judges expiry as a transition there would.
                case ControlViews.BLOCK_TIME -> ControlViews.blockTime(state.committedBlockTimestampMs());
                case PaymentsGovernanceV1.STATUS_QUERY -> new PaymentsGovernanceV1.Status(
                        PaymentsGovernance.sequence(store),
                        store.get(AssetPaymentsContract.governanceProposalsKey())
                                .map(PaymentsGovernanceV1::decodeProposals).orElse(List.of())).encode();
                // The read-only views of the payments domain API (#109 §7) live in their own class.
                default -> views.query(path, request, store).orElseThrow(() -> new AppQueryException(
                        AppQueryException.Code.UNSUPPORTED, "unknown asset-payments query " + path));
            };
        } catch (AppQueryException unsupported) {
            throw unsupported;
        } catch (RuntimeException invalid) {
            throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST, "invalid " + path + " request");
        }
    }

    // ------------------------------------------------------------------ helpers

    /** The deposit record's key, as {@link DepositAdmission} writes it ({@code ap/deposit/<DepositId>}). */
    byte[] depositRecordKey(Hash32 depositId) {
        return new DepositAdmission(AssetPaymentsContract.PREFIX, settings.depositObserverId(),
                vaultId -> Optional.empty()).recordKey(depositId);
    }

    static Optional<AccountRecordV1> account(AssetAccounts.Store state, byte[] accountId) {
        return state.get(AssetPaymentsContract.accountKey(accountId)).map(AccountRecordV1::decode);
    }

    static Optional<RegistryEntryV1> registry(AssetAccounts.Store state, Hash32 vaultId) {
        return state.get(AssetPaymentsContract.registryKey(vaultId)).map(RegistryEntryV1::decode);
    }
}
