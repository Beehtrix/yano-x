package org.yanoproject.x.framework.cardano;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.SimpleValue;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.api.exception.InsufficientBalanceException;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.SecretKey;
import com.bloxbean.cardano.client.crypto.VerificationKey;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.metadata.MetadataBuilder;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.ScriptTx;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.transaction.spec.VkeyWitness;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.api.rollback.RollbackCapableStore;
import org.yanoproject.api.utxo.UtxoReadView;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.runtime.appchain.AnchorConfirmations;
import org.yanoproject.x.framework.runtime.appchain.AppChainEngine;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * L1 anchoring, script mode A2 (ADR app-layer/008.4): the app chain's state
 * commitments advance a single script-locked UTxO (identified by a one-shot
 * thread NFT) whose validator enforces monotonic height and a member
 * signature threshold. Anchor txs are co-signed over the app channel:
 *
 * <ol>
 *   <li>the anchor leader (the node with {@code anchor.enabled}) builds the
 *       unsigned spend and broadcasts the body on {@code ~anchor/sign}</li>
 *   <li>each member independently verifies the advance against its OWN
 *       ledger and replies with a body-hash witness on {@code ~anchor/sig}</li>
 *   <li>the leader assembles the required witnesses and submits through the
 *       node's own tx path; confirmation/rollback tracking mirrors the
 *       metadata mode (008.1 I1.5)</li>
 * </ol>
 *
 * <p>The body lists the exact signer set as required-signers (an L1 rule:
 * every listed key must witness), so round 1 targets ALL current members;
 * if some don't respond before the round deadline, the leader rebuilds the
 * body with the responsive subset — provided it still meets the on-chain
 * threshold — and re-collects (signatures are body-specific).
 *
 * <p>ADR-059 framework additions, all opt-in through {@link AnchorProfileSettings} and
 * {@code membership.anchor-handoff}:
 * <ul>
 *   <li>anchor v2 (addition 5): the datum carries {@code updatedAtMs}, bound to the
 *       body's validity upper bound within {@code max-window-ms}; the leader sends a pure
 *       heartbeat when no advance happened for {@code anchor.max-interval-minutes}, and
 *       members check the same rules before co-signing;</li>
 *   <li>body hardening (addition 6, always on): a member resolves every input, including
 *       collateral, in its own UTxO view, refuses any script input other than the anchor,
 *       any input locked by its own member key, and any mint, certificate, withdrawal,
 *       vote or proposal; the leader runs the same structural checks on its own body;</li>
 *   <li>pinned identity (addition 3): the identity comes from configuration, never from a
 *       sign request, and startup fails closed on a mismatch;</li>
 *   <li>membership handoff (addition 4, anchor side): a committed pending membership is
 *       the anchor's next member set, and co-signers are the current anchor datum's
 *       members.</li>
 * </ul>
 */
final class ScriptAnchorService {

    static final String TOPIC_SIGN = "~anchor/sign";
    /** Sign request v2 (ADR-059 D8g §7); v1 is replaced. */
    static final int SIGN_REQUEST_VERSION = 2;
    static final String TOPIC_SIG = "~anchor/sig";
    private static final CborStructurePreflight.Limits ANCHOR_MESSAGE_CBOR_LIMITS =
            new CborStructurePreflight.Limits(
                    AppChainConfig.MAX_MESSAGE_BYTES, 4, 32, 8,
                    AppChainConfig.MAX_MESSAGE_BYTES);
    private static final CborStructurePreflight.Limits ANCHOR_TX_BODY_CBOR_LIMITS =
            new CborStructurePreflight.Limits(
                    AppChainConfig.MAX_MESSAGE_BYTES, 64, 500_000, 250_000,
                    AppChainConfig.MAX_MESSAGE_BYTES);

    private static final long MIN_INPUT_LOVELACE = 1_000_000;
    private static final String COSIGN_REFUSED = "Co-sign refused: ";
    private static final long RESUBMIT_AFTER_MS = 120_000;
    /** Co-sign round deadline before falling back to the responsive subset. */
    private static final long COSIGN_ROUND_TIMEOUT_MS = 30_000;
    /** Wait before the next round after a round that ended without a submission. */
    private static final long ROUND_RETRY_BACKOFF_MS = COSIGN_ROUND_TIMEOUT_MS;
    /** Yano's ledger-validation rejection, read by name: the runtime is not on this module's API. */
    private static final String YANO_VALIDATION_EXCEPTION =
            "org.yanoproject.runtime.blockproducer.TransactionValidationException";
    /** Yano's collecting ledger rule; its detail lists the constructors it collected. */
    private static final String COLLECT_ERRORS = "CollectErrors";
    private static final java.util.regex.Pattern CONSTRUCTOR_NAME =
            java.util.regex.Pattern.compile("[A-Z][A-Za-z0-9]{0,47}");
    /** Bounded scan prevents ordinary outputs sent to the script address hiding the thread NFT. */
    private static final int ANCHOR_UTXO_PAGE_SIZE = 200;
    private static final int ANCHOR_UTXO_MAX_PAGES = 50;

    /** Tx construction never submits through cardano-client-lib. */
    private static final TransactionProcessor NO_SUBMIT = new TransactionProcessor() {
        @Override
        public Result<String> submitTransaction(byte[] cborData) {
            throw new UnsupportedOperationException("Anchor txs submit through the node's own tx path");
        }

        @Override
        public Result<List<EvaluationResult>> evaluateTx(byte[] cbor,
                java.util.Set<com.bloxbean.cardano.client.api.model.Utxo> inputUtxos) {
            throw new UnsupportedOperationException("Ex-units come from the julc evaluator");
        }
    };

    // Confirmation meta (same keys as metadata mode — one anchor mode per chain)
    private static final String META_LAST_ANCHORED = "anchor_last_height";
    private static final String META_ANCHOR_BLOCK_HASH = "anchor_last_block_hash";
    private static final String META_ANCHOR_TX = "anchor_last_tx";
    private static final String META_ANCHOR_SLOT = "anchor_last_slot";
    private static final String META_ANCHOR_FROM = "anchor_last_from_height";
    private static final String META_ANCHOR_HISTORY = AnchorConfirmations.META_KEY;
    // Script-anchor identity meta (008.4)
    private static final String META_SCRIPT_POLICY_ID = "anchor_script_policy_id";
    private static final String META_SCRIPT_HASH = "anchor_script_hash";
    private static final String META_SCRIPT_BOOTSTRAP_TX = "anchor_script_bootstrap_tx";
    private static final String META_SCRIPT_BOOTSTRAP_SLOT = "anchor_script_bootstrap_slot";
    private static final String META_SCRIPT_OUT_INDEX = "anchor_script_out_index";
    /** 1 when identity came from a verified member request rather than local bootstrap. */
    private static final String META_SCRIPT_IDENTITY_ADOPTED = "anchor_script_identity_adopted";
    /** Verified candidate advance tx ids (comma-separated, bounded). */
    private static final String META_SCRIPT_ADOPTION_TX = "anchor_script_adoption_tx";
    private static final String META_SCRIPT_CANDIDATE_POLICY = "anchor_script_candidate_policy_id";
    private static final String META_SCRIPT_CANDIDATE_HASH = "anchor_script_candidate_hash";
    private static final String META_SCRIPT_CANDIDATE_BASE_TX = "anchor_script_candidate_base_tx";
    private static final String META_SCRIPT_CANDIDATE_SLOT = "anchor_script_candidate_slot";
    private static final String META_SCRIPT_CANDIDATE_BASE_INDEX = "anchor_script_candidate_base_index";
    /** Durable L1 facts awaiting local completion (ADR-038 D4a); empty means none. */
    private static final String META_SCRIPT_OBSERVED_SUBMIT = "anchor_script_observed_submit_v1";
    private static final String META_SCRIPT_OBSERVED_BOOTSTRAP = "anchor_script_observed_bootstrap_v1";
    /** ADR-059 D8g §1 (r28): the L1 time ({@code updatedAtMs}) of the last confirmed height advance, for root age. */
    private static final String META_LAST_ROOT_ADVANCE_MS = "anchor_last_root_advance_l1_ms";
    /** ADR-071 I14: the targets this member co-signed and still keeps (see {@link CosignedTargets}). */
    static final String META_COSIGNED_TARGETS = "anchor_script_cosigned_targets_v1";
    private static final int MAX_ADOPTION_TXS = 8;

    private final String chainId;
    private final String applicationId;
    private final AppChainConfig.AnchorConfig anchorConfig;
    private final AppLedgerStore ledger;
    private final Function<byte[], String> txSubmitter;
    private final Supplier<UtxoState> utxoStateSupplier;
    private final LongFunction<AppBlock> blockByHeight;
    private final Supplier<Long> tipHeightSupplier;
    private final AnchorScriptArtifacts artifacts;
    /** This node's member identity — signs co-sign witnesses. */
    private final SignerProvider memberSigner;
    /** Current members (hex Ed25519 keys) + threshold, live from the group. */
    private final Supplier<Set<String>> membersSupplier;
    private final IntSupplier thresholdSupplier;
    /** Diffuses a framework message on a system topic (subsystem transport). */
    private final BiConsumer<String, byte[]> diffuser;
    private final boolean leader;
    private final Network network;
    private final SecretKey walletKey;
    private final Address walletAddress;
    /** The leader's wallet balance, fee and runway signals; null on a member that pays no fees. */
    private final AnchorWalletRunway runway;
    /** Kept back from the runway: QuickTx's default collateral (DEFAULT_COLLATERAL_AMT, 5 ADA) each advance needs. */
    static final long SCRIPT_RUNWAY_RESERVE_LOVELACE = 5_000_000;
    private final Logger log;

    /** Node-tracked protocol params (CCL model); null values → Conway defaults. */
    private volatile Supplier<ProtocolParams> protocolParamsSupplier;
    /** Raw canonical L1 point; reconciliation requires the UTxO store to match it exactly. */
    private volatile Supplier<AppChainEngine.L1Ref> currentL1PointSupplier;
    /** QuickTx sees the node's own UTxO store — we ARE the backend. */
    private final NodeUtxoSupplier cclUtxoSupplier;

    private final Object anchorLock = new Object();
    private volatile PendingBootstrap pendingBootstrap;
    private volatile PendingCosign pendingCosign;
    /**
     * The targets of the advances this member co-signed (ADR-071 I14), pinned until an L1-stable anchor passes them.
     * Recorded in ledger meta, so a restart keeps them.
     */
    private final CosignedTargets cosignedTargets;
    private volatile PendingSubmit pendingSubmit;
    /** Confirmations are written only while this holds (ADR-038 D8b rule 9: not while reconciling). */
    private volatile BooleanSupplier completionGate = () -> true;
    /** Best-effort notification after each confirmation, from any path (ADR-038 D4a). */
    private volatile Consumer<AnchorService.ConfirmedAnchor> confirmationListener = confirmed -> { };
    /**
     * Canonical L1 block hash at a slot, or null when unknown or not yet delivered (ADR-038 D3); records follower
     * inclusion points.
     */
    private volatile LongFunction<byte[]> canonicalHashAtSlot = slot -> null;
    private volatile long lastAnchorAttemptAt;
    /**
     * Round clock time after which the next round is due because the last one ended without a submission; 0 when
     * none is owed. It adds a retry only; the count and time triggers are unchanged.
     */
    private volatile long retryNotBeforeMs;
    /** The thread output the failed round spent; the retry is owed only while it is still the thread output. */
    private volatile String retryAnchorInput;
    /** The thread output the current round spends. */
    private volatile String roundAnchorInput;
    private volatile String lastError;
    /** Session-local committed-view observations; never interpreted as cluster state. */
    private volatile long observedAnchorCount;
    private volatile long anchoredCount;
    private volatile long lastAnchoredL1Slot;
    private volatile String lastAnchorTxHash;
    /** Chain-wide anchor profile (ADR-059); v1 without a pin unless wired. */
    private volatile AnchorProfileSettings profile = AnchorProfileSettings.defaults();
    /** {@code membership.anchor-handoff}: next members and co-signers follow the handoff (D8h §2). */
    private volatile boolean handoffMode;
    private volatile Supplier<Optional<MembershipHandoff>> pendingHandoff = Optional::empty;
    /** Clock of co-sign round and submission timeouts (replaceable in tests). */
    private volatile LongSupplier roundClock = System::currentTimeMillis;
    /** Wall clock for heartbeat scheduling (replaceable in tests). */
    private volatile LongSupplier wallClock = System::currentTimeMillis;
    /** This node's configured UTxO storage filter (review P2-1); NONE when unfiltered. */
    private volatile L1UtxoViewFilter utxoViewFilter = L1UtxoViewFilter.NONE;
    /** Startup finding on {@link #utxoViewFilter} for status, or null. */
    private volatile String utxoViewWarning;
    /** Last co-sign request this member refused on the body rules, for status (review P2-1). */
    private volatile BodyRefusal lastCosignRefusal;
    private volatile long lastCosignRefusalAt;
    /** ADR-059 addition 14: the publish-before-anchoring gate; null when publication is off on this node. */
    private volatile AnchorPublicationGate publication;
    private volatile LongSupplier stableAnchoredHeight = () -> 0L;
    private volatile LongFunction<OptionalLong> anchorTargetHint = anchored -> OptionalLong.empty();
    /** The current round's plan with publication on: a pure heartbeat, or a published target. */
    private volatile RoundPlan roundPlan;

    ScriptAnchorService(String chainId,
                        String applicationId,
                        AppChainConfig.AnchorConfig anchorConfig,
                        AppLedgerStore ledger,
                        Function<byte[], String> txSubmitter,
                        Supplier<UtxoState> utxoStateSupplier,
                        LongFunction<AppBlock> blockByHeight,
                        Supplier<Long> tipHeightSupplier,
                        AnchorScriptArtifacts artifacts,
                        SignerProvider memberSigner,
                        Supplier<Set<String>> membersSupplier,
                        IntSupplier thresholdSupplier,
                        BiConsumer<String, byte[]> diffuser,
                        boolean leader,
                        long protocolMagic,
                        Logger log) {
        this.chainId = chainId;
        this.applicationId = applicationId;
        this.anchorConfig = Objects.requireNonNull(anchorConfig, "anchorConfig");
        this.ledger = ledger;
        this.txSubmitter = txSubmitter;
        this.utxoStateSupplier = utxoStateSupplier;
        this.blockByHeight = blockByHeight;
        this.tipHeightSupplier = tipHeightSupplier;
        this.artifacts = artifacts;
        this.memberSigner = memberSigner;
        this.membersSupplier = membersSupplier;
        this.thresholdSupplier = thresholdSupplier;
        this.diffuser = diffuser;
        this.leader = leader;
        this.network = protocolMagic == 764824073L
                ? new Network(1, protocolMagic)
                : new Network(0, protocolMagic);
        // I74 (ADR-072): coin selection never picks the pinned seed; only the pinned bootstrap spends it.
        this.cclUtxoSupplier = new NodeUtxoSupplier(utxoStateSupplier, this::notPinnedSeed);
        this.log = log;
        this.cosignedTargets = ledger == null ? new CosignedTargets() : new CosignedTargets(
                AnchorService.decodeHeights(ledger.metaBytes(META_COSIGNED_TARGETS)),
                heights -> ledger.metaPutAll(Map.of(),
                        Map.of(META_COSIGNED_TARGETS, AnchorService.encodeHeights(heights))));
        if (leader) {
            byte[] seed = HexUtil.decodeHexString(anchorConfig.signingKeyHex().trim());
            if (seed.length != 32)
                throw new IllegalArgumentException("Anchor signing key must be a 32-byte Ed25519 seed (hex)");
            try {
                this.walletKey = SecretKey.create(seed);
                VerificationKey vk = KeyGenUtil.getPublicKeyFromPrivateKey(this.walletKey);
                this.walletAddress = AddressProvider.getEntAddress(
                        Credential.fromKey(KeyGenUtil.getKeyHash(vk)), network);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid anchor signing key", e);
            }
            log.info("App-chain script-anchor wallet address: {}", walletAddress.getAddress());
            this.runway = new AnchorWalletRunway(walletAddress.getAddress(), SCRIPT_RUNWAY_RESERVE_LOVELACE, log);
        } else {
            this.walletKey = null;
            this.walletAddress = null;
            this.runway = null;
        }
    }

    void wireTxPricing(Supplier<ProtocolParams> protocolParams,
                       Supplier<AppChainEngine.L1Ref> currentL1Point) {
        this.protocolParamsSupplier = protocolParams;
        this.currentL1PointSupplier = currentL1Point;
    }

    void wireCanonicalHashAtSlot(LongFunction<byte[]> canonicalHashAtSlot) {
        this.canonicalHashAtSlot = Objects.requireNonNull(canonicalHashAtSlot, "canonicalHashAtSlot");
    }

    void setCompletionGate(BooleanSupplier gate) {
        this.completionGate = Objects.requireNonNull(gate, "gate");
    }

    void setConfirmationListener(Consumer<AnchorService.ConfirmedAnchor> listener) {
        this.confirmationListener = Objects.requireNonNull(listener, "listener");
    }

    /** Select the chain's anchor profile; the artifacts must implement the same ABI version. */
    void wireAnchorProfile(AnchorProfileSettings settings) {
        Objects.requireNonNull(settings, "settings");
        if (settings.version() != artifacts.version()) {
            throw new IllegalArgumentException("Anchor profile version " + settings.version()
                    + " does not match the anchor artifacts (v" + artifacts.version() + ")");
        }
        this.profile = settings;
    }

    /** Opt in to the D8b membership handoff with the committed pending change source. */
    void wireMembershipHandoff(boolean enabled, Supplier<Optional<MembershipHandoff>> pending) {
        this.pendingHandoff = Objects.requireNonNull(pending, "pending");
        this.handoffMode = enabled;
    }

    void setWallClock(LongSupplier clock) {
        this.wallClock = Objects.requireNonNull(clock, "clock");
    }

    void setRoundClock(LongSupplier clock) {
        this.roundClock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * The latest L1-stable anchored height ({@code 0} while unknown): it bounds the anchored heights recorded when
     * they leave the confirmation journal (ADR-071 I14). {@link #wirePublication} wires the same value.
     */
    void wireStableAnchoredHeight(LongSupplier stableAnchoredHeight) {
        this.stableAnchoredHeight = Objects.requireNonNull(stableAnchoredHeight, "stableAnchoredHeight");
    }

    /**
     * Turns on the publish-before-anchoring rules (ADR-059 D8g §7, addition 14): sign request v2 then requires a
     * pointer on every non-heartbeat advance, the member check runs before every such signature, and the leader
     * anchors only published targets.
     *
     * @param gate                 the gate and its worker
     * @param stableAnchoredHeight the highest app height an L1-stable anchor covers (checkpoint exports wait for it)
     * @param anchorTargetHint     the machine's preferred next target above an anchored height (trigger c)
     */
    void wirePublication(AnchorPublicationGate gate, LongSupplier stableAnchoredHeight,
                         LongFunction<OptionalLong> anchorTargetHint) {
        this.publication = Objects.requireNonNull(gate, "gate");
        this.stableAnchoredHeight = Objects.requireNonNull(stableAnchoredHeight, "stableAnchoredHeight");
        this.anchorTargetHint = Objects.requireNonNull(anchorTargetHint, "anchorTargetHint");
    }

    AnchorPublicationGate publication() {
        return publication;
    }

    /**
     * The machine's preferred next target above an anchored height (trigger c). Every member reads it for the
     * mandatory page "anchored PAUSED while committed ACTIVE" ({@code anchoredPausedWhileCommittedActive}).
     */
    void wireAnchorTargetHint(LongFunction<OptionalLong> anchorTargetHint) {
        this.anchorTargetHint = Objects.requireNonNull(anchorTargetHint, "anchorTargetHint");
    }

    /** Stops the publication worker; the anchor service holds nothing else to release. */
    void close() {
        AnchorPublicationGate gate = publication;
        publication = null;
        if (gate != null) {
            gate.close();
        }
    }

    /**
     * Check this node's configured UTxO storage filter against what script anchoring needs
     * (review P2-1). Every member resolves every input of a co-sign body, including the
     * leader's fee and collateral inputs, in its own UTxO view and refuses what it cannot
     * resolve, so a filter that drops the leader's wallet makes the member refuse every
     * advance. Fails (startup) where the misconfiguration is certain: this node's own anchor
     * wallet (leader) or the known anchor script address is filtered out. Otherwise, with a
     * filter on, records a prominent status warning: a follower cannot know the leader's
     * wallet address, so the operator must make sure the filter admits it.
     */
    void checkUtxoViewFilter(L1UtxoViewFilter filter) {
        this.utxoViewFilter = Objects.requireNonNull(filter, "filter");
        if (!filter.filtering()) {
            utxoViewWarning = null;
            return;
        }
        List<String> missing = new ArrayList<>();
        if (walletAddress != null && !filter.admits(walletAddress.getAddress(),
                walletAddress.getPaymentCredentialHash().orElse(null))) {
            missing.add("this node's anchor wallet " + walletAddress.getAddress());
        }
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        if (scriptHash != null && scriptHash.length == 28) {
            Address scriptAddress = AddressProvider.getEntAddress(Credential.fromScript(scriptHash), network);
            if (!filter.admits(scriptAddress.getAddress(), scriptHash)) {
                missing.add("the anchor script address " + scriptAddress.getAddress());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("App-chain '" + chainId + "': script anchoring needs "
                    + "every member's UTxO view to hold the anchor thread and the leader's fee and "
                    + "collateral inputs, but " + L1UtxoViewFilter.ENABLED + "=true drops "
                    + String.join(" and ", missing) + ". Add them to " + L1UtxoViewFilter.ADDRESSES
                    + " or " + L1UtxoViewFilter.PAYMENT_CREDENTIALS + ", or disable the UTxO filter");
        }
        utxoViewWarning = L1UtxoViewFilter.ENABLED + "=true: this member co-signs an anchor "
                + "advance only if its filtered UTxO view resolves every input, so the filter must "
                + "admit the anchor leader's wallet address (fee and collateral inputs); otherwise "
                + "every advance is refused as an unresolvable input";
        if (scriptAnchoringInUse()) {
            logWarnSafely("Script-anchor: {}", utxoViewWarning);
        }
    }

    /**
     * Does this chain use script anchoring? True when this node leads in script mode or a
     * script-anchor identity is known (bootstrapped, adopted or pinned). Followers of chains
     * that anchor in metadata mode, or not at all, never see a co-sign request.
     */
    private boolean scriptAnchoringInUse() {
        if (leader && anchorConfig.scriptMode() || profile.pinned() != null) {
            return true;
        }
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        return scriptHash != null && scriptHash.length == 28;
    }

    /**
     * ADR-059 review P3: the persisted anchor identity must have been made by the configured
     * validator. An {@code anchor-profile.version} (or validator) switch on an existing thread
     * would otherwise leave the node refusing every advance; fail startup with the cause.
     */
    void verifyPersistedScriptHash() {
        byte[] policyId = ledger.metaBytes(META_SCRIPT_POLICY_ID);
        byte[] persisted = ledger.metaBytes(META_SCRIPT_HASH);
        if (policyId == null || policyId.length != 28 || persisted == null || persisted.length != 28) {
            return;
        }
        byte[] configured = AnchorScriptArtifacts.scriptHash(artifacts.validator(policyId));
        if (!Arrays.equals(configured, persisted)) {
            throw new IllegalStateException("App-chain '" + chainId + "': the persisted script-anchor "
                    + "identity (scriptHash " + HexUtil.encodeHexString(persisted) + ") was made by a "
                    + "different validator than the configured anchor artifacts (scriptHash "
                    + HexUtil.encodeHexString(configured) + ", anchor-profile.version="
                    + artifacts.version() + "). An existing anchor thread keeps its ABI version and "
                    + "validator: restore the previous anchor-profile.version / anchor.script.validator, "
                    + "or start a new chain with a new anchor thread");
        }
    }

    AnchorProfileSettings profile() {
        return profile;
    }

    /**
     * ADR-059 D8b: with a pinned identity, check it against the configured artifacts and
     * this chain's commitment identity, and install it as the authoritative identity.
     * Throws (failing startup) on any mismatch, including an already persisted identity
     * that differs. Without a pin it does nothing.
     */
    void installPinnedIdentity() {
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        if (pinned == null) {
            return;
        }
        synchronized (anchorLock) {
            byte[] expectedScriptHash = AnchorScriptArtifacts.scriptHash(
                    artifacts.validator(pinned.threadPolicyId()));
            List<String> mismatches = new ArrayList<>();
            if (!Arrays.equals(expectedScriptHash, pinned.scriptHash())) {
                mismatches.add("script-hash (configured artifact gives "
                        + HexUtil.encodeHexString(expectedScriptHash) + ")");
            }
            if (!Arrays.equals(chainGenesisId(), pinned.genesisId())) {
                mismatches.add("genesis-id");
            }
            if (!applicationId.equals(pinned.applicationId())) {
                mismatches.add("application-id");
            }
            if (!commitmentProfileId().equals(pinned.commitmentProfile())) {
                mismatches.add("commitment-profile");
            }
            if (!Arrays.equals(formatFingerprint(), pinned.formatFingerprint())) {
                mismatches.add("format-fingerprint");
            }
            byte[] knownPolicy = ledger.metaBytes(META_SCRIPT_POLICY_ID);
            byte[] knownScript = ledger.metaBytes(META_SCRIPT_HASH);
            boolean persisted = knownPolicy != null && knownPolicy.length == 28;
            if (persisted && (!Arrays.equals(knownPolicy, pinned.threadPolicyId())
                    || !Arrays.equals(knownScript, pinned.scriptHash()))) {
                mismatches.add("persisted anchor identity");
            }
            if (!mismatches.isEmpty()) {
                throw new IllegalStateException("App-chain '" + chainId
                        + "': pinned anchor identity does not match " + String.join(", ", mismatches));
            }
            Map<String, Long> longs = new LinkedHashMap<>();
            Map<String, byte[]> bytes = new LinkedHashMap<>();
            candidateResetValues(longs, bytes);
            // A pinned identity is configuration, not an L1 checkpoint: no rollback or dead
            // bootstrap confirmation may reset it.
            longs.put(META_SCRIPT_BOOTSTRAP_SLOT, 0L);
            longs.put(META_SCRIPT_IDENTITY_ADOPTED, 0L);
            bytes.put(META_SCRIPT_POLICY_ID, pinned.threadPolicyId());
            bytes.put(META_SCRIPT_HASH, pinned.scriptHash());
            bytes.put(META_SCRIPT_BOOTSTRAP_TX, new byte[0]);
            ledger.metaPutAll(longs, bytes);
            logInfoSafely("Script-anchor identity PINNED by configuration: policyId={}, scriptHash={}",
                    pinned.threadPolicyHex(), HexUtil.encodeHexString(pinned.scriptHash()));
        }
    }

    String anchorAddress() {
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        if (scriptHash != null && scriptHash.length == 28) {
            return AddressProvider.getEntAddress(Credential.fromScript(scriptHash), network).getAddress();
        }
        return walletAddress != null ? walletAddress.getAddress() : "";
    }

    long lastAnchoredHeight() {
        return ledger.metaLong(META_LAST_ANCHORED, 0L);
    }

    boolean bootstrapped() {
        byte[] policyId = ledger.metaBytes(META_SCRIPT_POLICY_ID);
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        return policyId != null && policyId.length == 28
                && scriptHash != null && scriptHash.length == 28;
    }

    // ------------------------------------------------------------------
    // Bootstrap (admin action, leader only)
    // ------------------------------------------------------------------

    /**
     * Mint the thread NFT and lock the initial datum at the anchor validator
     * (ADR 008.4 §2.5). Identity — thread policy id + validator hash — derives
     * from the seed UTxO consumed here; it is persisted on L1 confirmation.
     * Needs no member signatures: identity starts at the minted token.
     *
     * <p>With a pinned identity (ADR-059 D8b) the identity is installed from configuration before
     * its thread exists on L1. The leader then still mints that thread, once: only when a
     * consistent read of the pinned validator address shows no output carrying any token of the
     * pinned policy, and only from the wallet UTxO whose one-shot policy is the pinned one, with
     * the pinned validator and thread name. When that read cannot be made, it fails with
     * {@value #PINNED_THREAD_UNKNOWN} (recorded as the last error) and submits nothing.
     */
    Map<String, Object> bootstrap() {
        if (!leader)
            throw new IllegalStateException("Script-anchor bootstrap must run on the anchor node "
                    + "(anchor.enabled: true)");
        synchronized (anchorLock) {
            if (pendingBootstrap != null) {
                Map<String, Object> pending = new LinkedHashMap<>();
                pending.put("pendingTx", pendingBootstrap.txHash());
                return pending;
            }
            try {
                if (bootstrapped()) {
                    PinnedThread thread = profile.pinned() == null ? PinnedThread.MINTED : pinnedThreadState();
                    if (thread == PinnedThread.MINTED) {
                        Map<String, Object> existing = identityStatus();
                        existing.put("alreadyBootstrapped", true);
                        return existing;
                    }
                    if (thread == PinnedThread.UNKNOWN) {
                        throw new PinnedBootstrapRefusal("pinned-thread-state-unknown", PINNED_THREAD_UNKNOWN);
                    }
                }
                runBootstrapCheck();
                BuiltBootstrap built = buildBootstrapTx();
                requirePinned(built);
                String txHash = txSubmitter.apply(built.txCbor());
                pendingBootstrap = new PendingBootstrap(txHash, built.policyId(), built.scriptHash(),
                        built.datumHeight(), System.currentTimeMillis());
                lastError = null;
                lastCosignRefusal = null;
                log.info("Script-anchor bootstrap tx submitted: {} (policyId={}, scriptAddress={})",
                        txHash, HexUtil.encodeHexString(built.policyId()), built.scriptAddress());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("txHash", txHash);
                result.put("threadPolicyId", HexUtil.encodeHexString(built.policyId()));
                result.put("scriptHash", HexUtil.encodeHexString(built.scriptHash()));
                result.put("scriptAddress", built.scriptAddress());
                return result;
            } catch (BootstrapCheckRefusal refusal) {
                // ADR-072 T9: the registered check refused; its message names what to do and holds no secret.
                lastError = "Script-anchor bootstrap refused (reason=" + refusal.refusal.reason() + ")";
                log.warn("Script-anchor bootstrap refused (reason={}): {}", refusal.refusal.reason(),
                        refusal.refusal.message());
                throw new IllegalStateException(lastError + (refusal.refusal.retryable() ? " [retryable]" : "")
                        + ": " + refusal.refusal.message(), refusal);
            } catch (PinnedBootstrapRefusal refusal) {
                // A known refusal: the fixed reason code tells a spent seed from a retryable read.
                String reason = "Script-anchor bootstrap refused (reason=" + refusal.reason() + ")";
                lastError = reason;
                log.warn("Script-anchor bootstrap refused (reason={})", refusal.reason());
                throw new IllegalStateException(reason, refusal);
            } catch (Throwable failure) {
                throw new IllegalStateException(recordFailure("bootstrap", failure), failure);
            }
        }
    }

    private volatile java.util.function.Supplier<
            org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck> bootstrapCheck = () -> null;

    /** ADR-072 T9: the check {@link #bootstrap} runs just before it builds the bootstrap transaction. */
    void useBootstrapCheck(java.util.function.Supplier<
            org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck> check) {
        this.bootstrapCheck = java.util.Objects.requireNonNull(check, "check");
    }

    private void runBootstrapCheck() {
        org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck check = bootstrapCheck.get();
        if (check == null && profile.pinned() != null) {
            // A pinned identity is a planned launch: its bootstrap waits for the check its executor registers.
            throw new BootstrapCheckRefusal(new org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck
                    .Refusal("bootstrap-check-missing", "no bootstrap check is registered for this pinned anchor:"
                    + " the anchor bootstrap waits until this node's effect executor runs and registers it", true));
        }
        if (check == null) return;
        Optional<org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal> refusal;
        try {
            refusal = check.check();
        } catch (RuntimeException failure) {
            refusal = Optional.of(new org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal(
                    "bootstrap-check-failed", "the bootstrap check could not run (errorType="
                    + failure.getClass().getName() + ")", true));
        }
        if (refusal.isPresent()) throw new BootstrapCheckRefusal(refusal.get());
    }

    /** A refusal of the registered bootstrap check (ADR-072 T9). */
    static final class BootstrapCheckRefusal extends IllegalStateException {
        private final org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal refusal;

        BootstrapCheckRefusal(org.yanoproject.x.framework.cardano.api.effects.AnchorBootstrapCheck.Refusal refusal) {
            super(refusal.reason());
            this.refusal = refusal;
        }
    }

    /**
     * A known pinned-bootstrap refusal, with an application-owned reason code:
     * {@code pinned-thread-state-unknown} and {@code pinned-seed-unreadable} (retryable reads),
     * {@code pinned-seed-missing} (absent from the configured wallet's current view: a wrong wallet
     * or seed, or a spent seed), {@code pinned-wallet-unfunded} (the wallet holds nothing but the
     * seed for the fee and collateral), and
     * {@code pinned-thread-policy-mismatch}, {@code pinned-validator-hash-mismatch} or
     * {@code pinned-thread-name-mismatch} (configuration).
     */
    static final class PinnedBootstrapRefusal extends IllegalStateException {
        private final String reason;

        PinnedBootstrapRefusal(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        PinnedBootstrapRefusal(String reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        String reason() {
            return reason;
        }
    }

    static final String PINNED_THREAD_UNKNOWN = "pinned thread state unknown: L1 view unreadable";

    /** What a consistent L1 read says about a pinned identity's thread. */
    enum PinnedThread { MINTED, UNMINTED, UNKNOWN }

    /**
     * The pinned thread's state from one consistent read of the pinned validator address: MINTED
     * when anything was ever anchored or observed, or when any output there carries a positive
     * quantity under the pinned policy (whatever its token name or datum); UNMINTED only when the
     * whole address was read and the view was still current; UNKNOWN otherwise.
     */
    PinnedThread pinnedThreadState() {
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        if (pinned == null || lastAnchoredHeight() != 0L
                || ledger.metaLong(META_SCRIPT_BOOTSTRAP_SLOT, 0L) != 0L
                || loadObservedBootstrap() != null) {
            return PinnedThread.MINTED;
        }
        UtxoState utxoState = utxoStateSupplier.get();
        if (utxoState == null) {
            return PinnedThread.UNKNOWN;
        }
        String scriptAddress = AddressProvider.getEntAddress(
                Credential.fromScript(pinned.scriptHash()), network).getAddress();
        String policyHex = pinned.threadPolicyHex();
        try (UtxoReadView view = utxoState.openUtxoReadView(scriptAddress, false, false)) {
            for (Optional<Utxo> next = view.next(); next.isPresent(); next = view.next()) {
                Utxo output = next.get();
                if (output.assets() != null && output.assets().stream().anyMatch(asset ->
                        policyHex.equalsIgnoreCase(asset.policyId()) && asset.quantity() != null
                                && asset.quantity().signum() > 0)) {
                    // A positive read counts only from a view that is still current.
                    view.checkCurrent();
                    return PinnedThread.MINTED;
                }
            }
            view.checkCurrent();
            return PinnedThread.UNMINTED;
        } catch (RuntimeException unreadable) {
            logFailure("pinned thread read", unreadable);
            return PinnedThread.UNKNOWN;
        }
    }

    /** A pinned bootstrap must mint exactly the pinned identity; names the first field that differs. */
    private void requirePinned(BuiltBootstrap built) {
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        if (pinned == null) {
            return;
        }
        String field = !Arrays.equals(built.policyId(), pinned.threadPolicyId()) ? "thread policy"
                : !Arrays.equals(built.scriptHash(), pinned.scriptHash()) ? "validator hash"
                : !Arrays.equals(threadTokenName(), pinned.threadAssetName()) ? "thread name" : null;
        if (field != null) {
            throw new PinnedBootstrapRefusal("pinned-" + field.replace(' ', '-') + "-mismatch",
                    "the bootstrap's " + field + " is not the pinned " + field);
        }
    }

    private record BuiltBootstrap(byte[] txCbor, byte[] policyId, byte[] scriptHash,
                                  String scriptAddress, long datumHeight) {
    }

    /**
     * Thread-NFT asset name: the chain-id as UTF-8, truncated to the 32-byte
     * ledger limit. Purely a display label for explorers — identity and
     * uniqueness come from the one-shot policy id.
     */
    private byte[] threadTokenName() {
        byte[] bytes = chainId.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return bytes.length <= 32 ? bytes : java.util.Arrays.copyOf(bytes, 32);
    }

    private BuiltBootstrap buildBootstrapTx() throws Exception {
        Utxo seed = profile.pinned() != null ? pinnedSeed() : null;
        if (seed != null && usableWalletUtxos().isEmpty()) {
            // I74: the pinned seed is the mint's identity input only; fees and collateral come from other outputs.
            throw new PinnedBootstrapRefusal("pinned-wallet-unfunded", "The anchor wallet "
                    + walletAddress.getAddress() + " holds only the pinned seed; fund it (>= " + MIN_INPUT_LOVELACE
                    + " lovelace, pure ADA) for the bootstrap's fee and collateral");
        }
        if (seed == null) {
            List<Utxo> candidates = usableWalletUtxos();
            if (candidates.isEmpty())
                throw new IllegalStateException("No usable UTxO (pure ADA, >= " + MIN_INPUT_LOVELACE
                        + " lovelace) at anchor wallet " + walletAddress.getAddress() + " — fund the wallet");
            seed = candidates.get(0);
        }
        byte[] seedTxId = HexUtil.decodeHexString(seed.outpoint().txHash());
        PlutusV3Script policy = artifacts.threadPolicy(seedTxId, seed.outpoint().index());
        byte[] policyId = AnchorScriptArtifacts.scriptHash(policy);
        PlutusV3Script validator = artifacts.validator(policyId);
        byte[] scriptHash = AnchorScriptArtifacts.scriptHash(validator);
        Address scriptAddress = AnchorScriptArtifacts.scriptAddress(validator, network);

        // Bootstrap establishes only the unique thread identity. The first
        // real app-state commitment is an immediate threshold-co-signed
        // advance from height 0 to the current tip, so followers never need
        // to trust the unilateral bootstrap transaction as an anchor.
        AnchorDatumCodec.AnchorDatum datum = datumAtHeightZero();

        // Consume the seed (one-shot identity), mint the thread NFT straight
        // to the validator with the inline genesis datum; QuickTx balances
        // fees/collateral/change and the julc evaluator prices exact ex-units.
        // The token is NAMED with the chain-id (readable label on explorers);
        // identity/uniqueness stays with the one-shot policy id.
        ScriptTx scriptTx = new ScriptTx()
                .collectFrom(NodeUtxoSupplier.toCcl(seed))
                .mintAsset(policy,
                        List.of(Asset.builder()
                                .name("0x" + HexUtil.encodeHexString(threadTokenName()))
                                .value(BigInteger.ONE).build()),
                        BigIntPlutusData.of(0),
                        scriptAddress.getAddress(),
                        AnchorDatumCodec.encode(datum));
        Transaction tx = txContext(scriptTx, 0).buildAndSign();
        return new BuiltBootstrap(tx.serialize(), policyId, scriptHash,
                scriptAddress.getAddress(), datum.height());
    }

    // ------------------------------------------------------------------
    // Leader: periodic tick, co-sign rounds, assembly
    // ------------------------------------------------------------------

    void tick() {
        AnchorService.ConfirmedAnchor confirmed;
        synchronized (anchorLock) {
            confirmed = tickLocked();
        }
        notifyConfirmed(confirmed);
    }

    private AnchorService.ConfirmedAnchor tickLocked() {
        try {
            if (!leader) {
                // Checkpoint exports after L1 stability, lease expiry and backfill run on members too.
                AnchorPublicationGate memberGate = publication;
                if (memberGate != null) {
                    try {
                        memberGate.tick(stableAnchoredHeight.getAsLong());
                    } catch (RuntimeException failure) {
                        logFailure("publication tick", failure);
                    }
                }
                // Every member derives the durable anchor frontier from
                // its OWN authenticated L1 UTxO view. Followers never
                // enter any construction/submission path below.
                return reconcileObservedAnchor();
            }
            if (loadObservedBootstrap() != null) {
                completeObservedBootstrap();
                return null;
            }
            if (loadObservedSubmit() != null) {
                return completeObservedSubmit();
            }
            // Leader recovery/restart repair when there is no in-flight
            // confirmation to complete. Pending observations stay the
            // authoritative path so their retry/count semantics cannot
            // be double-applied by reconciliation.
            AnchorService.ConfirmedAnchor repaired = reconcileObservedAnchor();
            if (repaired != null) {
                return repaired;
            }
            PendingBootstrap bootstrap = pendingBootstrap;
            if (bootstrap != null
                    && System.currentTimeMillis() - bootstrap.submittedAt() > RESUBMIT_AFTER_MS) {
                log.warn("Script-anchor bootstrap tx {} not observed on L1 within {}ms — clearing "
                        + "(re-run bootstrap; the seed UTxO may have been spent)",
                        bootstrap.txHash(), RESUBMIT_AFTER_MS);
                pendingBootstrap = null;
            }
            if (!bootstrapped())
                return null;

            PendingSubmit submit = pendingSubmit;
            if (submit != null) {
                if (roundClock.getAsLong() - submit.submittedAt() > RESUBMIT_AFTER_MS) {
                    log.warn("Script-anchor tx {} not observed on L1 within {}ms — restarting co-sign",
                            submit.txHash(), RESUBMIT_AFTER_MS);
                    pendingSubmit = null;
                    armRoundRetry(); // cleared if the restarted round submits
                    AnchorPublicationGate submitGate = publication;
                    if (submitGate != null) {
                        // G11: re-plan, so the heartbeat and pin-expiry rules apply to the retry.
                        RoundPlan failedPlan = roundPlan;
                        if (failedPlan != null && !failedPlan.heartbeat()) {
                            submitGate.roundFailed();
                        }
                        startPublishedRound(submitGate, true, tipHeightSupplier.get(), lastAnchoredHeight());
                    } else {
                        startCosignRound(null);
                    }
                }
                return null;
            }

            PendingCosign cosign = pendingCosign;
            if (cosign != null) {
                if (cosignComplete(cosign)) {
                    assembleAndSubmit(cosign);
                } else if (roundClock.getAsLong() - cosign.startedAt() > COSIGN_ROUND_TIMEOUT_MS) {
                    retryWithResponsiveSubset(cosign);
                } else {
                    // Nudge: re-diffuse the same request for members that missed it
                    diffuser.accept(TOPIC_SIGN, cosign.requestBody());
                }
                return null;
            }

            long tip = tipHeightSupplier.get();
            long lastAnchored = lastAnchoredHeight();
            AnchorPublicationGate gate = publication;
            if (gate != null) {
                try {
                    gate.tick(stableAnchoredHeight.getAsLong());
                } catch (RuntimeException failure) {
                    // P4-5: publication housekeeping never suppresses a heartbeat.
                    logFailure("publication tick", failure);
                }
            }
            if (tip <= lastAnchored) {
                // Anchor v2: keep an idle chain's anchor fresh with a pure heartbeat.
                if (profile.v2() && heartbeatDue()) {
                    roundPlan = RoundPlan.HEARTBEAT;
                    startCosignRound(null);
                }
                return null;
            }
            boolean dueByCount = tip - lastAnchored >= anchorConfig.everyBlocks();
            // v1: the interval runs from the last round START. v2 (review P2-4): from the anchor
            // datum's updatedAtMs, which only an L1-confirmed advance or heartbeat moves, so a
            // failed round never resets the time trigger and pending blocks never delay it.
            boolean dueByTime;
            if (profile.v2()) {
                dueByTime = !dueByCount && (lastAnchorAttemptAt == 0 || anchorAgeDue());
            } else {
                dueByTime = lastAnchorAttemptAt > 0
                        ? System.currentTimeMillis() - lastAnchorAttemptAt
                                >= anchorConfig.maxIntervalMinutes() * 60_000
                        : true;
            }
            long retryAt = retryNotBeforeMs;
            if (retryAt != 0 && anchorMovedFrom(retryAnchorInput)) {
                // The anchor moved since the failure (a late confirmation, a heartbeat, a rollback): nothing is owed.
                retryNotBeforeMs = 0L;
                retryAt = 0L;
            }
            boolean dueByRetry = retryAt != 0 && roundClock.getAsLong() >= retryAt;
            if (dueByRetry) {
                // Re-arm first, so a retry that starts no round is tried again only after the backoff.
                armRoundRetry();
            }
            boolean due = dueByCount || dueByTime || dueByRetry;
            if (gate != null) {
                startPublishedRound(gate, due, tip, lastAnchored);
            } else if (due) {
                startCosignRound(null);
            }
            return null;
        } catch (Throwable failure) {
            // ScheduledExecutor suppresses all later invocations when a
            // periodic task lets an Error escape. Isolate every
            // recoverable plugin/transaction failure here; only errors
            // after which the process is unsafe may terminate the task.
            recordFailure("tick", failure);
            return null;
        }
    }

    /**
     * ADR-059 D8g §7 (publication on): the leader anchors only its published target, and sends a pure heartbeat
     * whenever the anchor is due and no newer target is published, even while its tip is ahead, and after a failed
     * round. A store outage therefore never stops heartbeats.
     */
    private void startPublishedRound(AnchorPublicationGate gate, boolean due, long tip, long lastAnchored) {
        AnchorDatumCodec.AnchorDatum current = currentDatum();
        if (current == null) {
            return;
        }
        Optional<AnchorPublicationGate.Ready> ready;
        try {
            StatePublicationWorker.Point spent = new StatePublicationWorker.Point(current.height(),
                    current.stateRoot());
            ready = gate.leaderTarget(spent, lastAnchored, tip, due, anchorTargetHint.apply(current.height()));
        } catch (RuntimeException failure) {
            // P4-5: a publication failure falls through to the heartbeat.
            logFailure("publication target", failure);
            ready = Optional.empty();
        }
        boolean heartbeat = profile.v2() && heartbeatDue();
        if (ready.isPresent() && !(heartbeat && gate.lastRoundFailed())) {
            roundPlan = RoundPlan.target(ready.get());
            startCosignRound(null);
            if (pendingCosign == null && pendingSubmit == null) {
                // The target round never started (a refused body, the floor, an exception): fail it, so the next
                // due anchor may be a heartbeat.
                gate.roundFailed();
            }
        } else if (heartbeat) {
            roundPlan = RoundPlan.HEARTBEAT;
            gate.heartbeatSent();
            startCosignRound(null);
        }
    }

    private AnchorDatumCodec.AnchorDatum currentDatum() {
        Utxo anchorUtxo = findAnchorUtxo(ledger.metaBytes(META_SCRIPT_POLICY_ID), ledger.metaBytes(META_SCRIPT_HASH));
        return anchorUtxo == null ? null : AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
    }

    /** A co-sign round with publication on: a pure heartbeat, or a published target with its pointer. */
    private record RoundPlan(boolean heartbeat, AnchorPublicationGate.Ready ready) {
        static final RoundPlan HEARTBEAT = new RoundPlan(true, null);

        static RoundPlan target(AnchorPublicationGate.Ready ready) {
            return new RoundPlan(false, ready);
        }
    }

    boolean forceAnchorNow() {
        if (!leader)
            return false;
        AnchorService.ConfirmedAnchor confirmed = null;
        boolean started = false;
        synchronized (anchorLock) {
            try {
                if (loadObservedBootstrap() != null) {
                    completeObservedBootstrap();
                } else if (loadObservedSubmit() != null) {
                    confirmed = completeObservedSubmit();
                } else if (bootstrapped() && pendingSubmit == null && pendingCosign == null
                        && tipHeightSupplier.get() > lastAnchoredHeight()) {
                    AnchorPublicationGate gate = publication;
                    if (gate != null) {
                        startPublishedRound(gate, true, tipHeightSupplier.get(), lastAnchoredHeight());
                    } else {
                        startCosignRound(null);
                    }
                    started = pendingCosign != null || pendingSubmit != null;
                }
            } catch (Throwable failure) {
                recordFailure("force-anchor", failure);
            }
        }
        notifyConfirmed(confirmed);
        return started;
    }

    /**
     * Build the advance body for the given signer set (null = all current
     * members), self-sign, and broadcast for co-signing. With a single member
     * (solo chain) the round completes immediately.
     */
    private void startCosignRound(Set<String> signerSubsetHex) {
        try {
            SignerProfile signerProfile = signerProfile();
            Set<String> signers = signerSubsetHex != null
                    ? signerSubsetHex
                    : initialSigners(signerProfile);
            int threshold = signerProfile.threshold();
            if (signers.size() < threshold) {
                lastError = "Co-sign signer set (" + signers.size()
                        + ") below on-chain threshold (" + threshold + ") — anchoring paused";
                log.warn("Script-anchor: {}", lastError);
                return;
            }
            AnchorPublicationGate floorGate = publication;
            RoundPlan floorPlan = roundPlan;
            if (floorGate != null && floorPlan != null && !floorPlan.heartbeat()
                    && !floorGate.floorHolds(floorPlan.ready())) {
                // G1: the leader never self-signs a target whose read-back no longer meets the floor (an override
                // that expired or was cleared); the gate re-reads the stores first.
                lastError = "Script-anchor target " + floorPlan.ready().target().height() + " was read back from "
                        + floorPlan.ready().counted() + " stores, below min-retrievable "
                        + floorGate.effectiveMinRetrievable() + " — not signing";
                log.warn("Script-anchor: {}", lastError);
                return;
            }
            BuiltAdvance built;
            try {
                built = buildAdvanceTx(signers);
            } catch (Exception buildFailure) {
                if (!insufficientFunds(buildFailure)) {
                    throw buildFailure;
                }
                // Nothing reached L1 and no round started: the due round is tried again on every tick until a
                // top-up arrives, with no restart.
                lastError = AnchorService.insufficientFundsError(walletAddress.getAddress());
                runway.insufficientFunds();
                return;
            }
            if (built == null)
                return; // nothing to anchor / anchor UTxO not visible yet
            runway.funded();
            if (AnchorService.insufficientFundsError(walletAddress.getAddress()).equals(lastError)) {
                lastError = null; // funded again: the stall is over even if this round goes no further
            }
            // Owner self-check (ADR-059 D8h §1, I28): the leader applies the members' body
            // rules to its own body before signing it.
            BodyRefusal refusal = bodyHazard(built.tx().getBody(), built.anchorUtxo(),
                    built.scriptHash(), null);
            if (refusal == null && profile.v2()) {
                // The same v2 rules followers apply, including the bound on the validity
                // window against the local L1 tip, so the leader never asks for a body its
                // members refuse (review M4-F2).
                refusal = v2AdvanceProblem(built.tx().getBody(), built.prev(), built.next());
            }
            if (refusal == null) {
                // Sign request v2 (G15): the same auxiliary-data case its members require.
                refusal = auxiliaryDataProblem(built.tx().getBody(), built.auxData(),
                        built.next().height() == built.prev().height());
            }
            if (refusal != null) {
                lastError = "Script-anchor own advance body refused (" + refusal.kind().label() + "): "
                        + refusal.detail();
                log.warn("Script-anchor: {}", lastError);
                return;
            }

            // ADR-071 I14: the leader's own target is registered before it signs, as a member's is.
            if (!holdTargetForSigning(built.next().height(), built.next().height() == built.prev().height())) {
                lastError = "Script-anchor target " + built.next().height()
                        + " has no stored state version on this node — round not started";
                log.info("Script-anchor: {}", lastError);
                return;
            }
            AnchorPublicationGate bindGate = publication;
            if (bindGate != null && built.next().height() != built.prev().height()) {
                // P4-1: an attestation counts only if the transaction carrying field 7 is the one that confirms.
                bindGate.roundBound(built.next().height(), HexUtil.encodeHexString(built.bodyHash()),
                        PublicationPointerV1.decodeAuxiliaryData(built.auxData()),
                        new StatePublicationWorker.Point(built.prev().height(), built.prev().stateRoot()));
            }
            PendingCosign cosign = new PendingCosign(built.tx(), built.bodyBytes(), built.bodyHash(),
                    built.requestBody(), signers, new ConcurrentHashMap<>(),
                    built.fromHeight(), built.toHeight(), roundClock.getAsLong());
            // Leader is a member too — its witness comes first
            String selfHex = memberSigner.publicKeyHex().toLowerCase(Locale.ROOT);
            if (signers.contains(selfHex)) {
                cosign.signatures().put(selfHex, memberSigner.sign(built.bodyHash()));
            }
            pendingCosign = cosign;
            roundAnchorInput = outpointKey(built.anchorUtxo());
            lastAnchorAttemptAt = System.currentTimeMillis();
            diffuser.accept(TOPIC_SIGN, built.requestBody());
            log.info("Script-anchor co-sign round started: app blocks {}..{}, signers={}, bodyHash={}",
                    built.fromHeight(), built.toHeight(), signers.size(),
                    HexUtil.encodeHexString(built.bodyHash()));
            if (cosignComplete(cosign)) {
                assembleAndSubmit(cosign);
            }
        } catch (Throwable failure) {
            recordFailure("co-sign round start", failure);
        }
    }

    private boolean cosignComplete(PendingCosign cosign) {
        return cosign.signatures().keySet().containsAll(cosign.signerSetHex());
    }

    private void retryWithResponsiveSubset(PendingCosign cosign) {
        if (cosignComplete(cosign)) {
            assembleAndSubmit(cosign);
            return;
        }
        Set<String> responsive = new TreeSet<>(cosign.signatures().keySet());
        pendingCosign = null;
        armRoundRetry(); // cleared if the subset round below submits
        int threshold = signerProfile().threshold();
        if (responsive.size() >= threshold) {
            log.warn("Script-anchor co-sign round timed out with {}/{} signatures — retrying with "
                    + "the responsive subset", responsive.size(), cosign.signerSetHex().size());
            startCosignRound(responsive);
        } else {
            lastError = "Co-sign round timed out below threshold (" + responsive.size()
                    + "/" + threshold + ") — will retry next round";
            log.warn("Script-anchor: {}", lastError);
            AnchorPublicationGate gate = publication;
            RoundPlan plan = roundPlan;
            if (gate != null && plan != null && !plan.heartbeat()) {
                gate.roundFailed();
            }
        }
    }

    private void assembleAndSubmit(PendingCosign cosign) {
        // A witness can complete the round WHILE startCosignRound/tick still
        // hold a reference (the lock is reentrant) — only the current pending
        // round may submit, exactly once
        if (pendingCosign != cosign)
            return;
        try {
            Transaction tx = cosign.tx();
            List<VkeyWitness> vkeyWitnesses = tx.getWitnessSet().getVkeyWitnesses();
            if (vkeyWitnesses == null) {
                vkeyWitnesses = new ArrayList<>();
                tx.getWitnessSet().setVkeyWitnesses(vkeyWitnesses);
            }
            for (Map.Entry<String, byte[]> entry : cosign.signatures().entrySet()) {
                vkeyWitnesses.add(VkeyWitness.builder()
                        .vkey(HexUtil.decodeHexString(entry.getKey()))
                        .signature(entry.getValue())
                        .build());
            }
            // The witnesses signed cosign.bodyHash — refuse to submit if the
            // assembled tx would hash differently (serialization drift guard)
            String assembledHash = TransactionUtil.getTxHash(tx);
            if (!assembledHash.equals(HexUtil.encodeHexString(cosign.bodyHash()))) {
                pendingCosign = null;
                armRoundRetry();
                lastError = "Assembled tx hash differs from co-signed body hash — round aborted";
                log.error("Script-anchor: {} (assembled={}, signed={})", lastError,
                        assembledHash, HexUtil.encodeHexString(cosign.bodyHash()));
                return;
            }
            String txHash = txSubmitter.apply(tx.serialize());
            pendingCosign = null;
            pendingSubmit = new PendingSubmit(cosign.fromHeight(), cosign.toHeight(), txHash,
                    roundClock.getAsLong());
            runway.submitted(pendingSubmit.submittedAt(), tx.getBody().getFee().longValue());
            retryNotBeforeMs = 0L;
            lastError = null;
            lastCosignRefusal = null;
            log.info("Script-anchor tx submitted: {} (app blocks {}..{}, {} member witnesses)",
                    txHash, cosign.fromHeight(), cosign.toHeight(), cosign.signatures().size());
        } catch (Throwable failure) {
            pendingCosign = null;
            armRoundRetry();
            recordFailure("assemble/submit", failure);
            String rejection = validationRejection(failure);
            if (rejection != null) {
                logWarnSafely("Script-anchor submit rejected by ledger validation (rules: {})", rejection);
            }
        }
    }

    /**
     * After a round that ended without a submission, the next tick may start a fresh round against the current tip
     * and UTxO view once the backoff has passed, instead of waiting for every-blocks or the time trigger.
     */
    private void armRoundRetry() {
        retryAnchorInput = roundAnchorInput;
        retryNotBeforeMs = roundClock.getAsLong() + ROUND_RETRY_BACKOFF_MS;
    }

    /** Whether the thread output is visible and is no longer {@code spent}; false while the view is unavailable. */
    private boolean anchorMovedFrom(String spent) {
        if (spent == null)
            return false;
        try {
            Utxo current = findAnchorUtxo(ledger.metaBytes(META_SCRIPT_POLICY_ID), ledger.metaBytes(META_SCRIPT_HASH));
            return current != null && !spent.equals(outpointKey(current));
        } catch (RuntimeException unavailable) {
            return false; // keep the retry; the round itself reports the view
        }
    }

    private static String outpointKey(Utxo utxo) {
        return utxo.outpoint().txHash().toLowerCase(Locale.ROOT) + "#" + utxo.outpoint().index();
    }

    /**
     * The rule identifiers of a Yano ledger-validation rejection (for example {@code OutsideValidityIntervalUTxO}),
     * short and bounded, or null for any other failure. A collecting rule ({@code CollectErrors}) also names the
     * constructors it collected, for example {@code CollectErrors[TimeTranslationPastHorizon]}. Rejection text is not
     * copied: a validation listener may supply it, so only constructor-shaped names are taken from it. Read by class
     * name so this module needs no runtime dependency.
     */
    static String validationRejection(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 4; depth++, current = current.getCause()) {
            if (!YANO_VALIDATION_EXCEPTION.equals(current.getClass().getName()))
                continue;
            try {
                if (!(current.getClass().getMethod("getErrors").invoke(current) instanceof List<?> errors)
                        || errors.isEmpty())
                    return null;
                StringBuilder out = new StringBuilder();
                int shown = 0;
                for (Object error : errors) {
                    if (shown == 3) {
                        out.append(", +").append(errors.size() - shown).append(" more");
                        break;
                    }
                    if (error == null)
                        continue;
                    Object rule = error.getClass().getMethod("rule").invoke(error);
                    if (shown > 0)
                        out.append(", ");
                    out.append(ruleIdentifier(rule));
                    if (COLLECT_ERRORS.equals(rule)) {
                        out.append(collectedNames(error.getClass().getMethod("message").invoke(error)));
                    }
                    shown++;
                }
                return shown == 0 ? null : out.toString();
            } catch (ReflectiveOperationException | RuntimeException unreadable) {
                return null;
            }
        }
        return null;
    }

    /**
     * The constructors a {@code CollectErrors} rejection collected, as {@code [A|B|C|+N]}: its detail is a
     * {@code "; "}-separated list whose entries start with a constructor ({@code BadTranslation} names the inner one
     * next). At most three per collecting rule (so at most nine in a summary of three rules), each a
     * constructor-shaped name of up to 48 characters, anything else {@code ?}. The detail is scanned by index, and
     * only the first 128 characters of a shown entry are copied.
     */
    private static String collectedNames(Object message) {
        String detail = String.valueOf(message);
        int start = 0;
        int colon = detail.indexOf(": ");
        if (colon > 0 && detail.startsWith("." + COLLECT_ERRORS, colon - COLLECT_ERRORS.length() - 1))
            start = colon + 2;
        StringBuilder out = new StringBuilder("[");
        int shown = 0;
        int omitted = 0;
        while (true) {
            int end = detail.indexOf("; ", start);
            int stop = end < 0 ? detail.length() : end;
            while (start < stop && detail.charAt(start) == ' ')
                start++;
            if (end < 0 && start == stop && shown + omitted > 0)
                break; // a trailing separator ends the list; it names no entry
            if (shown < 3) {
                String entry = detail.substring(start, Math.min(stop, start + 128)).trim();
                int space = entry.indexOf(' ');
                String name = space < 0 ? entry : entry.substring(0, space);
                if (name.equals("BadTranslation") && space >= 0) {
                    String rest = entry.substring(space + 1);
                    int next = rest.indexOf(' ');
                    name = next < 0 ? rest : rest.substring(0, next);
                }
                if (shown > 0)
                    out.append('|');
                out.append(CONSTRUCTOR_NAME.matcher(name).matches() ? name : "?");
                shown++;
            } else {
                omitted++;
            }
            if (end < 0)
                break;
            start = end + 2;
        }
        if (omitted > 0)
            out.append("|+").append(omitted);
        return out.append(']').toString();
    }

    /** A rule name kept to identifier characters (anything else becomes '?'): its first 64, then "..." if longer. */
    private static String ruleIdentifier(Object rule) {
        String text = String.valueOf(rule);
        StringBuilder out = new StringBuilder(Math.min(text.length(), 67));
        for (int i = 0; i < text.length() && out.length() < 64; i++) {
            char c = text.charAt(i);
            out.append(c < 128 && (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == ':')
                    ? c : '?');
        }
        if (text.length() > 64)
            out.append("...");
        return out.toString();
    }

    private record BuiltAdvance(Transaction tx, byte[] bodyBytes, byte[] bodyHash, byte[] requestBody,
                                long fromHeight, long toHeight, Utxo anchorUtxo, byte[] scriptHash,
                                AnchorDatumCodec.AnchorDatum prev, AnchorDatumCodec.AnchorDatum next,
                                byte[] auxData) {
    }

    /** Who co-signs an advance, and how many of them the anchor's input datum requires. */
    private record SignerProfile(Set<String> members, int threshold) {
    }

    /**
     * The co-signer set. Normally the current membership epoch. With the D8b membership
     * handoff it is the current anchor datum's member set and threshold, which the
     * validator checks (rule 3), so an anchor already carrying a committed pending set is
     * advanced by that set (ADR-059 D8h §2).
     */
    private SignerProfile signerProfile() {
        if (handoffMode) {
            try {
                Utxo anchorUtxo = findAnchorUtxo(ledger.metaBytes(META_SCRIPT_POLICY_ID),
                        ledger.metaBytes(META_SCRIPT_HASH));
                if (anchorUtxo != null) {
                    AnchorDatumCodec.AnchorDatum current = AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
                    return new SignerProfile(hexKeys(current.memberKeys()), (int) current.threshold());
                }
            } catch (RuntimeException unreadable) {
                logFailure("anchor datum signer profile", unreadable);
            }
        }
        return new SignerProfile(new TreeSet<>(membersSupplier.get()), thresholdSupplier.getAsInt());
    }

    /**
     * The first round's signer set. Normally every authorizing member. With the D8b handoff
     * the anchor datum's members can include keys that are not yet (or no longer) consensus
     * members and so may not receive or answer sign requests; when the datum members that are
     * also current consensus members (old ∩ new) still meet the datum threshold, the round
     * starts with them instead of waiting out a timeout before the responsive-subset retry.
     * The validator only counts datum members, so any subset meeting the threshold is valid.
     */
    private Set<String> initialSigners(SignerProfile signerProfile) {
        Set<String> all = new TreeSet<>(signerProfile.members());
        if (!handoffMode) {
            return all;
        }
        Set<String> live = new TreeSet<>(all);
        live.retainAll(membersSupplier.get());
        return live.size() >= signerProfile.threshold() && live.size() < all.size() ? live : all;
    }

    /** The anchor's next member set: a committed pending handoff, else the current epoch. */
    private SignerProfile nextMembership() {
        if (handoffMode) {
            Optional<MembershipHandoff> handoff = pendingHandoff.get();
            if (handoff.isPresent()) {
                return new SignerProfile(handoff.get().members(), handoff.get().threshold());
            }
        }
        return new SignerProfile(new TreeSet<>(membersSupplier.get()), thresholdSupplier.getAsInt());
    }

    /** A datum member set this node accepts: the current epoch, or the committed pending handoff. */
    private boolean acceptableMembership(Set<String> datumMembers, long datumThreshold) {
        if (datumMembers.equals(new TreeSet<>(membersSupplier.get()))
                && datumThreshold == thresholdSupplier.getAsInt()) {
            return true;
        }
        if (!handoffMode) {
            return false;
        }
        Optional<MembershipHandoff> handoff = pendingHandoff.get();
        return handoff.isPresent() && handoff.get().sameSet(datumMembers, (int) datumThreshold);
    }

    private static Set<String> hexKeys(List<byte[]> keys) {
        Set<String> hex = new TreeSet<>();
        for (byte[] key : keys) {
            hex.add(HexUtil.encodeHexString(key).toLowerCase(Locale.ROOT));
        }
        return hex;
    }

    /** Anchor v2: the leader's heartbeat is due when the anchor's updatedAtMs is old enough. */
    private boolean heartbeatDue() {
        AnchorDatumCodec.AnchorDatum current = currentV2Datum();
        return current != null && current.height() >= 1 && aged(current);
    }

    /** Anchor v2: the on-L1 anchor is at least anchor.max-interval-minutes old (any height). */
    private boolean anchorAgeDue() {
        AnchorDatumCodec.AnchorDatum current = currentV2Datum();
        return current != null && aged(current);
    }

    /**
     * ADR-059 D8g §1 (r28): the anchor's age in L1 time, as trigger (a) measures it, through the anchor profile's slot
     * clock. Where the node's wall clock is ahead of its L1 tip it is used instead, so a lagging L1 view never delays a
     * heartbeat; a time-advanced L1 (the devnet harness) is always honored.
     */
    private boolean aged(AnchorDatumCodec.AnchorDatum current) {
        return l1Now() - current.updatedAtMs() >= anchorConfig.maxIntervalMinutes() * 60_000L;
    }

    /** This node's L1 time: its applied L1 tip through the slot clock, or the wall clock where that is ahead. */
    private long l1Now() {
        long now = wallClock.getAsLong();
        AnchorProfileSettings.SlotTime slotTime = profile.slotTime();
        AppChainEngine.L1Ref tipPoint = slotTime == null ? null : observedL1TipPoint();
        if (tipPoint != null && tipPoint.slot() > 0) {
            try {
                now = Math.max(now, slotTime.toPosixMs(tipPoint.slot()));
            } catch (RuntimeException beforeOrigin) {
                // the wall clock stands
            }
        }
        return now;
    }

    private AnchorDatumCodec.AnchorDatum currentV2Datum() {
        Utxo anchorUtxo = findAnchorUtxo(ledger.metaBytes(META_SCRIPT_POLICY_ID),
                ledger.metaBytes(META_SCRIPT_HASH));
        if (anchorUtxo == null) {
            return null;
        }
        AnchorDatumCodec.AnchorDatum current = AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
        return current.version() == AnchorDatumCodec.ABI_VERSION_V2 ? current : null;
    }

    /** Anchor v2 validity window in slots: [lower, upper), upper − lower ≤ max-window-ms. */
    private record ValidityWindow(long lowerSlot, long upperSlot, long upperPosixMs) {
    }

    private ValidityWindow validityWindow() {
        AnchorProfileSettings.SlotTime slotTime = profile.slotTime();
        AppChainEngine.L1Ref tipPoint = observedL1TipPoint();
        if (slotTime == null || tipPoint == null || tipPoint.slot() <= 0) {
            return null;
        }
        long span = Math.min(anchorConfig.validitySlots(),
                profile.maxWindowMs() / slotTime.slotLengthMs());
        if (span < 1) {
            throw new IllegalStateException("anchor-profile.max-window-ms is shorter than one slot");
        }
        long lower = tipPoint.slot();
        long upper = lower + span;
        return new ValidityWindow(lower, upper, slotTime.toPosixMs(upper));
    }

    private BuiltAdvance buildAdvanceTx(Set<String> signersHex) throws Exception {
        byte[] policyId = ledger.metaBytes(META_SCRIPT_POLICY_ID);
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        Utxo anchorUtxo = findAnchorUtxo(policyId, scriptHash);
        if (anchorUtxo == null) {
            log.debug("Script-anchor: anchor UTxO not visible on the local L1 view yet");
            return null;
        }
        AnchorDatumCodec.AnchorDatum prev = AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
        long tip = tipHeightSupplier.get();
        boolean heartbeat = false;
        AnchorPublicationGate gate = publication;
        RoundPlan plan = roundPlan;
        byte[] auxData = null;
        if (gate != null && plan != null && !plan.heartbeat()) {
            // ADR-059 D8g §7: only the published target, and only against the base it was published for.
            AnchorPublicationGate.Ready ready = plan.ready();
            if (ready.base().height() != prev.height()
                    || !Arrays.equals(ready.base().root(), prev.stateRoot())) {
                log.debug("Script-anchor: the spent anchor moved since the target was published");
                return null;
            }
            auxData = gate.pointerForRound(ready).encodeAuxiliaryData();
        } else if (gate != null || tip <= prev.height()) {
            // Anchor v2 pure heartbeat: same height, block, root, members and threshold.
            if (!profile.v2() || prev.version() != AnchorDatumCodec.ABI_VERSION_V2 || !heartbeatDue())
                return null;
            heartbeat = true;
        }
        AnchorDatumCodec.AnchorDatum next = heartbeat ? prev
                : auxData != null ? datumAt(plan.ready().target().height()) : datumAtTip();
        if (next == null)
            return null;
        ValidityWindow window = null;
        if (profile.v2()) {
            window = validityWindow();
            if (window == null) {
                log.debug("Script-anchor: no L1 tip slot for the v2 validity window yet");
                return null;
            }
            next = next.withUpdatedAtMs(window.upperPosixMs());
            if (heartbeat && next.updatedAtMs() <= prev.updatedAtMs())
                return null;
        }

        PlutusV3Script validator = artifacts.validator(policyId);
        Address scriptAddress = AddressProvider.getEntAddress(
                Credential.fromScript(scriptHash), network);

        // Required signers are body-fixed BEFORE co-signing: the members'
        // witnesses attach later, so additionalSignersCount prices them in
        byte[][] requiredSigners = signersHex.stream()
                .map(hex -> Blake2bUtil.blake2bHash224(HexUtil.decodeHexString(hex)))
                .sorted(Comparator.comparing(HexUtil::encodeHexString))
                .toArray(byte[][]::new);

        // Continuing output: same lovelace + thread NFT, next inline datum.
        // Carry the EXACT unit found on the thread UTxO — new chains name the
        // token with the chain-id, pre-existing chains minted an empty name.
        String policyHex = HexUtil.encodeHexString(policyId);
        String threadUnit = anchorUtxo.assets().stream()
                .filter(a -> policyHex.equalsIgnoreCase(a.policyId()))
                .findFirst()
                .map(a -> a.policyId() + (a.assetName() != null ? a.assetName() : ""))
                .orElse(policyHex);
        List<Amount> continuing = new ArrayList<>();
        continuing.add(Amount.lovelace(anchorUtxo.lovelace()));
        continuing.add(Amount.asset(threadUnit, BigInteger.ONE));
        // The wallet pays this round's fee and collateral: its spendable balance, from the selection's own view.
        runway.observeBalance(usableWalletUtxos().stream().mapToLong(u -> u.lovelace().longValue()).sum());

        ScriptTx scriptTx = new ScriptTx()
                .collectFrom(NodeUtxoSupplier.toCcl(anchorUtxo), BigIntPlutusData.of(0))
                .attachSpendingValidator(validator)
                .payToContract(scriptAddress.getAddress(), continuing, AnchorDatumCodec.encode(next));
        if (auxData != null) {
            // The label-7015 pointer is the whole auxiliary data; its exact bytes are checked after the build.
            scriptTx.attachMetadata(MetadataBuilder.deserialize(auxData));
        }
        QuickTxBuilder.TxContext context = txContext(scriptTx, signersHex.size())
                .withRequiredSigners(requiredSigners);
        if (window != null) {
            context = context.validFrom(window.lowerSlot()).validTo(window.upperSlot());
        }
        Transaction tx = context.buildAndSign();

        if (auxData != null && (!Arrays.equals(
                CborSerializationUtil.serialize(tx.getAuxiliaryData().serialize()), auxData)
                || !Arrays.equals(tx.getBody().getAuxiliaryDataHash(),
                        Blake2bUtil.blake2bHash256(auxData)))) {
            throw new IllegalStateException("the built transaction re-encodes the publication pointer");
        }
        byte[] bodyBytes = CborSerializationUtil.serialize(tx.getBody().serialize(Era.Conway));
        byte[] bodyHash = Blake2bUtil.blake2bHash256(bodyBytes);
        byte[] requestBody = encodeSignRequest(bodyBytes, policyId, scriptHash, auxData);
        // A heartbeat anchors no new block: its confirmation covers exactly its height.
        return new BuiltAdvance(tx, bodyBytes, bodyHash, requestBody,
                heartbeat ? prev.height() : prev.height() + 1, next.height(), anchorUtxo, scriptHash,
                prev, next, auxData);
    }

    /**
     * Common QuickTx context: the anchor wallet pays fees and collateral,
     * ex-units come from the local julc evaluator, and witnesses that attach
     * AFTER the body is fixed (co-signed members) are priced via
     * {@code additionalSignersCount} — the exact mechanism the hand-rolled
     * fee sizing got wrong before the Iteration-3 gate caught it.
     */
    private QuickTxBuilder.TxContext txContext(ScriptTx scriptTx, int pendingCosigners) {
        QuickTxBuilder builder = new QuickTxBuilder(
                cclUtxoSupplier, this::effectiveProtocolParams, NO_SUBMIT);
        QuickTxBuilder.TxContext context = builder.compose(scriptTx)
                .feePayer(walletAddress.getAddress())
                .collateralPayer(walletAddress.getAddress())
                .additionalSignersCount(pendingCosigners)
                .withTxEvaluator(profile.v2()
                        ? new JulcTransactionEvaluator(cclUtxoSupplier, this::effectiveProtocolParams,
                                scriptHash -> java.util.Optional.empty(), profile.slotTime().julcSlotConfig())
                        : new JulcTransactionEvaluator(cclUtxoSupplier, this::effectiveProtocolParams,
                                scriptHash -> java.util.Optional.empty()))
                .withSigner(SignerProviders.signerFrom(walletKey));
        // v1: no validity upper bound. The v1 scripts do not read the validity range, and a bound would have to
        // stay within the ledger's forecast horizon to be convertible to time (TimeTranslationPastHorizon), which
        // on a network with short epochs is closer than any fixed window. Spending the thread UTxO orders anchor
        // txs. v2 advances set a bounded window (validityWindow); bootstrap never sets one.
        return context;
    }

    /**
     * The protocol parameters that price this anchor tx: the node's tracked /
     * L1-derived params, or the configured static {@code protocol-param.json}
     * fallback ({@code yano.genesis.protocol-parameters-file}) — both carry the
     * full PlutusV3 cost model. Fails closed if neither source is available:
     * an anchor tx must be priced against the SAME cost model the L1 ledger
     * enforces, so a hardcoded default would risk a wrong script-integrity hash.
     */
    private ProtocolParams effectiveProtocolParams() {
        Supplier<ProtocolParams> supplier = protocolParamsSupplier;
        ProtocolParams params = supplier != null ? supplier.get() : null;
        if (params == null) {
            throw new IllegalStateException("Script anchoring requires protocol parameters — enable "
                    + "epoch-param tracking (yano.epoch-params.tracking-enabled) or set "
                    + "yano.genesis.protocol-parameters-file");
        }
        return params;
    }

    // ------------------------------------------------------------------
    // Member: sign-request verification + witness replies
    // ------------------------------------------------------------------

    /** Inbound framework message on an {@code ~anchor/*} topic. */
    void onAnchorMessage(AppMessage message) {
        try {
            String topic = message.getTopic() != null ? message.getTopic() : "";
            if (TOPIC_SIGN.equals(topic)) {
                onSignRequest(message);
            } else if (TOPIC_SIG.equals(topic)) {
                onSignature(message);
            }
        } catch (Throwable failure) {
            logFailure("message handling", failure);
        }
    }

    private void onSignRequest(AppMessage message) throws Exception {
        // Envelope authenticity is transport-verified; only members may ask
        String senderHex = HexUtil.encodeHexString(message.getSender()).toLowerCase(Locale.ROOT);
        if (!membersSupplier.get().contains(senderHex)) {
            log.debug("Script-anchor sign request from non-member {} — ignored", senderHex);
            return;
        }
        SignRequest request = decodeSignRequest(message.getBody());
        if (request == null)
            return;
        String selfHex = memberSigner.publicKeyHex().toLowerCase(Locale.ROOT);
        byte[] selfPkh = Blake2bUtil.blake2bHash224(memberSigner.publicKey());

        TransactionBody body = deserializeBody(request.bodyBytes());
        if (body == null)
            return;
        // Only listed members sign, but every member must be able to learn a
        // fully verified candidate when a responsive subset advances the anchor.
        boolean listed = body.getRequiredSigners() != null && body.getRequiredSigners().stream()
                .anyMatch(pkh -> java.util.Arrays.equals(pkh, selfPkh));
        VerifiedAdvance verified = verifyAdvance(body, request.policyId(), request.scriptHash());
        if (verified == null)
            return;
        // Sign request v2 (ADR-059 D8g §7, G15): which auxiliary data this member requires depends on the advance
        // and on its own node, and a request outside its case is refused.
        boolean heartbeat = verified.datum().height() == verified.prev().height();
        BodyRefusal auxRefusal = auxiliaryDataProblem(body, request.auxData(), heartbeat);
        if (auxRefusal != null) {
            recordCosignRefusal(auxRefusal);
            return;
        }
        AnchorPublicationGate gate = publication;
        StatePublicationWorker.Point target = new StatePublicationWorker.Point(verified.datum().height(),
                verified.datum().stateRoot());
        if (gate != null && !heartbeat) {
            gate.advanceVerified(verified.prev().height(), target);
        }
        clearCosignRefusal();

        byte[] bodyHash = Blake2bUtil.blake2bHash256(request.bodyBytes());
        Utxo anchorUtxo = findAnchorUtxo(request.policyId(), request.scriptHash());
        if (anchorUtxo == null || !adoptVerifiedIdentity(
                request.policyId(), request.scriptHash(), anchorUtxo,
                HexUtil.encodeHexString(bodyHash))) {
            return;
        }
        if (!listed) {
            // This is not authoritative adoption: reconciliation still requires
            // the exact verified transaction in our own committed L1 UTxO view.
            return;
        }
        if (gate != null && !heartbeat) {
            // ADR-059 D8g §7: the member's own change set, read back from min-retrievable stores (option B).
            PublicationPointerV1 pointer = PublicationPointerV1.decodeAuxiliaryData(request.auxData());
            StatePublicationWorker.Point spent = new StatePublicationWorker.Point(verified.prev().height(),
                    verified.prev().stateRoot());
            AnchorPublicationGate.Check check = gate.check(spent, target, pointer);
            switch (check.verdict()) {
                case SIGN -> gate.roundBound(target.height(), HexUtil.encodeHexString(bodyHash), pointer, spent);
                case PENDING -> {
                    log.debug("Script-anchor: publication check pending for {} — not signing yet ({})",
                            target.height(), check.reason());
                    return;
                }
                case REFUSED -> {
                    recordCosignRefusal(BodyRefusal.publication(check.reason()));
                    return;
                }
                case NO_EXPORT -> {
                    // A local reason: no signature and no reply (G14, R22).
                    return;
                }
            }
        }
        // ADR-071 I14: the target this member signs stays pinned while a transaction for it can still confirm.
        if (!holdTargetForSigning(target.height(), heartbeat)) {
            log.info("Script-anchor: state version at height {} is not stored on this node — not signing",
                    target.height());
            return;
        }
        byte[] witnessSig = memberSigner.sign(bodyHash);
        diffuser.accept(TOPIC_SIG, encodeSignature(bodyHash, witnessSig));
        log.info("Script-anchor: verified advance body {} — witness sent (member {})",
                HexUtil.encodeHexString(bodyHash), selfHex.substring(0, 8));
    }

    /**
     * ADR-071 I14: registers {@code height} as a co-signed target, then confirms, under the state lock, that its trie
     * version is still stored. Registration comes first: a prune pass that reads its pins later keeps the version, and
     * one already under way is visible to the check.
     */
    boolean holdCosignedTarget(long height) {
        cosignedTargets.add(height);
        return ledger.stateRetainedNow(height);
    }

    /**
     * Whether this node signs an advance to {@code height}: the target is always registered
     * ({@link #holdCosignedTarget}); an advance to a new height is signed only while its version is stored, and a
     * heartbeat, which anchors no new height, is signed either way.
     */
    boolean holdTargetForSigning(long height, boolean heartbeat) {
        return holdCosignedTarget(height) || heartbeat;
    }

    /**
     * Deterministic member verification (ADR 008.4 §2.5): everything is
     * checked against THIS node's own ledger and L1 view — a compromised
     * leader cannot obtain witnesses for a bogus advance.
     */
    /** The spent anchor's datum and the advance's next datum, once {@link #verifyAdvance} passed. */
    private record VerifiedAdvance(AnchorDatumCodec.AnchorDatum prev, AnchorDatumCodec.AnchorDatum datum) {
    }

    private VerifiedAdvance verifyAdvance(TransactionBody body, byte[] policyId, byte[] scriptHash) {
        byte[] expectedScriptHash;
        try {
            expectedScriptHash = AnchorScriptArtifacts.scriptHash(artifacts.validator(policyId));
        } catch (Throwable failure) {
            logFailure("anchor identity verification", failure);
            return null;
        }
        if (!java.util.Arrays.equals(expectedScriptHash, scriptHash)) {
            log.warn("Script-anchor: sign request validator does not match configured artifact — refused");
            return null;
        }
        // 0. Adopt (or match) the anchor identity. A pinned identity is already
        // installed, so a request can only match it (ADR-059 D8b).
        boolean adopting = ledger.metaBytes(META_SCRIPT_POLICY_ID) == null
                || ledger.metaBytes(META_SCRIPT_POLICY_ID).length != 28;
        if (!adoptOrMatchIdentity(policyId, scriptHash))
            return null;
        Address scriptAddress = AddressProvider.getEntAddress(Credential.fromScript(scriptHash), network);

        // 1. The tx spends MY view of the anchor UTxO
        Utxo anchorUtxo = findAnchorUtxo(policyId, scriptHash);
        if (anchorUtxo == null) {
            log.debug("Script-anchor: cannot verify sign request — anchor UTxO not in local L1 view");
            return null;
        }
        boolean spendsAnchor = body.getInputs() != null && body.getInputs().stream()
                .anyMatch(in -> in.getTransactionId().equalsIgnoreCase(anchorUtxo.outpoint().txHash())
                        && in.getIndex() == anchorUtxo.outpoint().index());
        if (!spendsAnchor) {
            log.warn("Script-anchor: sign request does not spend my anchor UTxO — refused");
            return null;
        }
        // 1a. ADR-059 D8h §1 / framework addition 6: every input resolved, no other script
        // input, nothing locked by my member key, no mint/certificate/withdrawal/vote/proposal.
        BodyRefusal refusal = bodyHazard(body, anchorUtxo, scriptHash,
                Blake2bUtil.blake2bHash224(memberSigner.publicKey()));
        if (refusal != null) {
            recordCosignRefusal(refusal);
            return null;
        }
        if (adopting && !validAdoptionBaseline(anchorUtxo)) {
            log.warn("Script-anchor: candidate identity baseline does not match local chain/membership — refused");
            return null;
        }

        // 2. Exactly one continuing output: script address, thread NFT, inline datum
        List<TransactionOutput> continuing = body.getOutputs() == null ? List.of()
                : body.getOutputs().stream()
                        .filter(o -> scriptAddress.getAddress().equals(o.getAddress()))
                        .toList();
        if (continuing.size() != 1) {
            log.warn("Script-anchor: sign request has {} continuing outputs — refused", continuing.size());
            return null;
        }
        TransactionOutput next = continuing.get(0);
        if (!carriesThreadToken(next.getValue(), policyId)
                || next.getValue().getCoin().longValue() < anchorUtxo.lovelace().longValue()) {
            log.warn("Script-anchor: continuing output drops the thread token or value — refused");
            return null;
        }
        if (next.getInlineDatum() == null) {
            log.warn("Script-anchor: continuing output has no inline datum — refused");
            return null;
        }

        // 3. The next datum matches MY chain history and membership
        AnchorDatumCodec.AnchorDatum datum;
        AnchorDatumCodec.AnchorDatum prev;
        try {
            datum = AnchorDatumCodec.decode(next.getInlineDatum());
            prev = AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
        } catch (Throwable failure) {
            logFailure("continuing datum decode", failure);
            return null;
        }
        if (!hasExpectedIdentity(datum)) {
            log.warn("Script-anchor: datum identity mismatch — refused");
            return null;
        }
        long myTip = tipHeightSupplier.get();
        if (datum.height() <= 0 || datum.height() > myTip) {
            log.debug("Script-anchor: datum height {} beyond my tip {} — not signing yet",
                    datum.height(), myTip);
            return null;
        }
        AppBlock myBlock = blockByHeight.apply(datum.height());
        if (myBlock == null
                || !java.util.Arrays.equals(AppBlockCodec.blockHash(myBlock), datum.blockHash())
                || !java.util.Arrays.equals(myBlock.stateRoot(), datum.stateRoot())) {
            log.warn("Script-anchor: datum block-hash/state-root differ from MY block {} — refused",
                    datum.height());
            return null;
        }
        // 3a. Anchor v2 (ADR-059 D8g §1): the validator's heartbeat and time rules.
        if (profile.v2()) {
            BodyRefusal v2Problem = v2AdvanceProblem(body, prev, datum);
            if (v2Problem != null) {
                recordCosignRefusal(v2Problem);
                return null;
            }
        }
        Set<String> datumMembers = hexKeys(datum.memberKeys());
        if (!acceptableMembership(datumMembers, datum.threshold())) {
            log.warn("Script-anchor: datum membership/threshold differ from my current epoch "
                    + "(and any committed pending handoff) — refused");
            return null;
        }
        Set<String> requiredSignerHashes = new TreeSet<>();
        if (body.getRequiredSigners() != null) {
            for (byte[] signerHash : body.getRequiredSigners()) {
                requiredSignerHashes.add(HexUtil.encodeHexString(signerHash));
            }
        }
        // With the D8b handoff the validator authorizes against the anchor's current
        // datum, which may already carry the committed pending set.
        Set<String> authorizing = handoffMode ? hexKeys(prev.memberKeys())
                : new TreeSet<>(membersSupplier.get());
        long authorizingThreshold = handoffMode ? prev.threshold() : thresholdSupplier.getAsInt();
        long requiredMembers = authorizing.stream()
                .map(HexUtil::decodeHexString)
                .map(Blake2bUtil::blake2bHash224)
                .map(HexUtil::encodeHexString)
                .filter(requiredSignerHashes::contains)
                .count();
        if (requiredMembers < authorizingThreshold) {
            log.warn("Script-anchor: sign request lists fewer than the local member threshold — refused");
            return null;
        }
        return new VerifiedAdvance(prev, datum);
    }

    /**
     * How far a v2 body's validity START may lie ahead of this member's own L1 tip (review
     * M4-F2): {@code min(max-window-ms, 5 minutes)}. An honest leader starts the window at its
     * own L1 tip, and a member's tip trails it by block propagation and delivery lag only
     * (seconds), so five minutes leaves ample room while ensuring a co-signed body becomes
     * valid no later than shortly after the member signed it. Together with the existing
     * {@code upper - lower <= max-window-ms}, a stockpiled heartbeat can therefore set
     * {@code updatedAtMs} at most {@code skew + max-window-ms} beyond the moment it was
     * co-signed, so a leader cannot pre-collect far-future heartbeats that later keep the
     * anchor looking fresh without the members' consent.
     */
    static final long MAX_FUTURE_START_SKEW_MS = 300_000;

    /**
     * Anchor v2 member-side rules (anchor-v2.cddl rules 6 and 7, plus the review M4-F2 bound
     * on the window against this node's L1 tip), or null when they hold. The time bounds are
     * recomputed from the body's slots with this node's configured slot-to-time conversion,
     * the same one the ledger applies. A window that is not bounded by this node's own L1 tip
     * (no local tip, a tip before the slot-time origin, or a start too far after the tip) is a
     * {@link BodyRefusal.Kind#L1_TIP_BOUND}: with nothing current to bound the window by, the
     * member cannot tell a current body from a stockpiled one, so it fails closed. Every other
     * failure, including a window that already ended at the tip, is a
     * {@link BodyRefusal.Kind#HAZARD}.
     */
    private BodyRefusal v2AdvanceProblem(TransactionBody body, AnchorDatumCodec.AnchorDatum prev,
                                         AnchorDatumCodec.AnchorDatum datum) {
        if (prev.version() != AnchorDatumCodec.ABI_VERSION_V2
                || datum.version() != AnchorDatumCodec.ABI_VERSION_V2) {
            return BodyRefusal.hazard("not a v2 datum");
        }
        if (datum.height() == prev.height()) {
            if (!java.util.Arrays.equals(datum.blockHash(), prev.blockHash())
                    || !java.util.Arrays.equals(datum.stateRoot(), prev.stateRoot())
                    || !hexKeys(datum.memberKeys()).equals(hexKeys(prev.memberKeys()))
                    || datum.threshold() != prev.threshold()) {
                return BodyRefusal.hazard("an equal-height advance must be a pure heartbeat");
            }
            if (datum.updatedAtMs() <= prev.updatedAtMs()) {
                return BodyRefusal.hazard("a heartbeat must strictly increase updatedAtMs");
            }
        } else if (datum.height() < prev.height()) {
            return BodyRefusal.hazard("height regresses");
        }
        long startSlot = body.getValidityStartInterval();
        long ttlSlot = body.getTtl();
        if (startSlot <= 0 || ttlSlot <= 0 || ttlSlot <= startSlot) {
            return BodyRefusal.hazard("the body needs finite, non-empty validity bounds");
        }
        long lowerMs;
        long upperMs;
        try {
            lowerMs = profile.slotTime().toPosixMs(startSlot);
            upperMs = profile.slotTime().toPosixMs(ttlSlot);
        } catch (RuntimeException outOfRange) {
            return BodyRefusal.hazard("validity bounds outside the slot-time origin");
        }
        if (datum.updatedAtMs() != upperMs) {
            return BodyRefusal.hazard("updatedAtMs is not the validity upper bound");
        }
        if (upperMs - lowerMs > profile.maxWindowMs()) {
            return BodyRefusal.hazard("validity window wider than max-window-ms");
        }
        AppChainEngine.L1Ref tipPoint = observedL1TipPoint();
        long tipMs;
        try {
            if (tipPoint == null || tipPoint.slot() <= 0) {
                return BodyRefusal.tipBound("no local L1 tip to bound the validity window by");
            }
            tipMs = profile.slotTime().toPosixMs(tipPoint.slot());
        } catch (RuntimeException outOfRange) {
            return BodyRefusal.tipBound("the local L1 tip precedes the slot-time origin");
        }
        long maxStartSkewMs = Math.min(profile.maxWindowMs(), MAX_FUTURE_START_SKEW_MS);
        if (lowerMs > tipMs + maxStartSkewMs) {
            return BodyRefusal.tipBound("validity window starts " + (lowerMs - tipMs)
                    + " ms after my L1 tip (at most " + maxStartSkewMs + ")");
        }
        if (upperMs <= tipMs) {
            return BodyRefusal.hazard("validity window already ended at my L1 tip");
        }
        return null;
    }

    /**
     * ADR-059 D8h §1 / framework addition 6 body rules for an anchor co-sign, or null when the
     * body is acceptable: every input and collateral input resolves in this node's own UTxO
     * view (fail closed on unknown); the anchor UTxO is the only script-locked input; no input
     * is locked by {@code refuseKeyHash} (this member's own key, so its witness authorizes
     * nothing else; null for the leader's self-check, whose fee inputs it chose itself); and
     * mint, certificates, withdrawals, votes and proposals are empty.
     */
    private BodyRefusal bodyHazard(TransactionBody body, Utxo anchorUtxo, byte[] scriptHash,
                                   byte[] refuseKeyHash) {
        if (body.getMint() != null && !body.getMint().isEmpty()) {
            return BodyRefusal.hazard("it mints or burns");
        }
        if (body.getCerts() != null && !body.getCerts().isEmpty()) {
            return BodyRefusal.hazard("it carries certificates");
        }
        if (body.getWithdrawals() != null && !body.getWithdrawals().isEmpty()) {
            return BodyRefusal.hazard("it withdraws rewards");
        }
        if (body.getVotingProcedures() != null && body.getVotingProcedures().getVoting() != null
                && !body.getVotingProcedures().getVoting().isEmpty()) {
            return BodyRefusal.hazard("it votes");
        }
        if (body.getProposalProcedures() != null && !body.getProposalProcedures().isEmpty()) {
            return BodyRefusal.hazard("it proposes");
        }
        UtxoState utxoState = utxoStateSupplier.get();
        if (utxoState == null) {
            return BodyRefusal.unresolved("no local UTxO view");
        }
        List<com.bloxbean.cardano.client.transaction.spec.TransactionInput> inputs = new ArrayList<>();
        if (body.getInputs() != null) {
            inputs.addAll(body.getInputs());
        }
        if (body.getCollateral() != null) {
            inputs.addAll(body.getCollateral());
        }
        for (var input : inputs) {
            boolean isAnchor = input.getTransactionId().equalsIgnoreCase(anchorUtxo.outpoint().txHash())
                    && input.getIndex() == anchorUtxo.outpoint().index();
            Utxo resolved;
            try {
                resolved = utxoState.getUtxo(input.getTransactionId().toLowerCase(Locale.ROOT),
                        input.getIndex()).orElse(null);
            } catch (RuntimeException failure) {
                resolved = null;
            }
            if (resolved == null) {
                return BodyRefusal.unresolved("input " + input.getTransactionId() + "#" + input.getIndex()
                        + " is not in my UTxO view" + (utxoViewFilter.filtering()
                                ? " (" + L1UtxoViewFilter.ENABLED + "=true: does the filter admit the "
                                        + "leader's wallet?)" : ""));
            }
            Credential payment;
            try {
                payment = AddressProvider.getPaymentCredential(new Address(resolved.address())).orElse(null);
            } catch (RuntimeException unparseable) {
                payment = null;
            }
            if (payment == null) {
                return BodyRefusal.hazard("input " + input.getTransactionId() + "#" + input.getIndex()
                        + " has no readable payment credential");
            }
            if (payment.getType() == com.bloxbean.cardano.client.address.CredentialType.Script) {
                if (!isAnchor || !java.util.Arrays.equals(payment.getBytes(), scriptHash)) {
                    return BodyRefusal.hazard("it spends a script input other than the anchor");
                }
            } else if (refuseKeyHash != null && java.util.Arrays.equals(payment.getBytes(), refuseKeyHash)) {
                return BodyRefusal.hazard("it spends an input locked by my own member key");
            }
        }
        return null;
    }

    /**
     * Sign request v2's auxiliary-data rule (ADR-059 D8g §7, G15), or null when it holds:
     * <ul>
     *   <li>a pure heartbeat, in every mode: no auxiliary data and no {@code auxiliary_data_hash};</li>
     *   <li>publication enabled on this node and not a heartbeat: the pointer is required, its blake2b-256 equals the
     *       body's {@code auxiliary_data_hash}, and it holds exactly label 7015 (no other label, no script) with a
     *       well-formed pointer;</li>
     *   <li>otherwise: no auxiliary data and no {@code auxiliary_data_hash}.</li>
     * </ul>
     */
    private BodyRefusal auxiliaryDataProblem(TransactionBody body, byte[] auxData, boolean heartbeat) {
        byte[] bodyHash = body.getAuxiliaryDataHash();
        boolean hashPresent = bodyHash != null && bodyHash.length > 0;
        if (heartbeat || publication == null) {
            if (auxData != null || hashPresent) {
                return BodyRefusal.hazard(heartbeat ? "a heartbeat must carry no auxiliary data"
                        : "auxiliary data on an advance while publication is off on this node");
            }
            return null;
        }
        if (auxData == null || !hashPresent) {
            return BodyRefusal.publication("the advance carries no publication pointer");
        }
        if (!Arrays.equals(Blake2bUtil.blake2bHash256(auxData), bodyHash)) {
            return BodyRefusal.hazard("the auxiliary data does not hash to the body's auxiliary_data_hash");
        }
        try {
            PublicationPointerV1.decodeAuxiliaryData(auxData);
        } catch (RuntimeException malformed) {
            return BodyRefusal.hazard("the auxiliary data is not exactly one well-formed label-7015 pointer");
        }
        return null;
    }

    /**
     * Why a co-sign body was refused (review P2-1). {@link Kind#UNRESOLVED_INPUT} means this
     * node's UTxO view lacks an input (a lagging or filtered view: an availability problem);
     * {@link Kind#HAZARD} means the body itself is unsafe to sign; {@link Kind#L1_TIP_BOUND}
     * (review M4-F2) means the body's v2 validity window is not bounded by this node's own L1 tip
     * (no tip, or the window opens too far after it). This node cannot tell a lagging L1 view of
     * its own from a future-dated body, so the label names both. All fail closed.
     */
    record BodyRefusal(Kind kind, String detail) {
        enum Kind {
            UNRESOLVED_INPUT("unresolvable-input"),
            HAZARD("hazard"),
            L1_TIP_BOUND("l1-tip-bound"),
            /** ADR-059 D8g §7: the publication pointer is missing or names other bytes (PUBLICATION_MISMATCH). */
            PUBLICATION("publication");

            private final String label;

            Kind(String label) {
                this.label = label;
            }

            String label() {
                return label;
            }
        }

        static BodyRefusal unresolved(String detail) {
            return new BodyRefusal(Kind.UNRESOLVED_INPUT, detail);
        }

        static BodyRefusal hazard(String detail) {
            return new BodyRefusal(Kind.HAZARD, detail);
        }

        static BodyRefusal tipBound(String detail) {
            return new BodyRefusal(Kind.L1_TIP_BOUND, detail);
        }

        static BodyRefusal publication(String detail) {
            return new BodyRefusal(Kind.PUBLICATION, detail);
        }
    }

    /** A later verified request (or an observed anchor) supersedes an earlier refusal. */
    private void clearCosignRefusal() {
        if (lastCosignRefusal != null) {
            lastCosignRefusal = null;
            String error = lastError;
            if (error != null && error.startsWith(COSIGN_REFUSED)) {
                lastError = null;
            }
        }
    }

    private void recordCosignRefusal(BodyRefusal refusal) {
        lastCosignRefusal = refusal;
        lastCosignRefusalAt = System.currentTimeMillis();
        if (refusal.kind() == BodyRefusal.Kind.UNRESOLVED_INPUT) {
            lastError = COSIGN_REFUSED + "unresolvable input — " + refusal.detail()
                    + " (this member's UTxO view must hold every input of the leader's body)";
        } else if (refusal.kind() == BodyRefusal.Kind.PUBLICATION) {
            lastError = COSIGN_REFUSED + "publication — " + refusal.detail();
        } else if (refusal.kind() == BodyRefusal.Kind.L1_TIP_BOUND) {
            lastError = COSIGN_REFUSED + "validity window not bounded by my L1 tip — " + refusal.detail()
                    + " (either this member's L1 view is behind, or the body is future-dated)";
        } else {
            lastError = COSIGN_REFUSED + "body hazard — " + refusal.detail();
        }
        log.warn("Script-anchor: sign request body refused ({}) — {}", refusal.kind().label(),
                refusal.detail());
    }

    private boolean validAdoptionBaseline(Utxo anchorUtxo) {
        try {
            AnchorDatumCodec.AnchorDatum datum = AnchorDatumCodec.decode(anchorUtxo.inlineDatum());
            if (!hasExpectedIdentity(datum)
                    || datum.height() < 0L || datum.height() > tipHeightSupplier.get()) {
                return false;
            }
            byte[] expectedBlockHash = new byte[32];
            byte[] expectedStateRoot = new byte[32];
            if (datum.height() > 0L) {
                AppBlock localBlock = blockByHeight.apply(datum.height());
                if (localBlock == null) {
                    return false;
                }
                expectedBlockHash = AppBlockCodec.blockHash(localBlock);
                expectedStateRoot = localBlock.stateRoot();
            }
            if (!java.util.Arrays.equals(expectedBlockHash, datum.blockHash())
                    || !java.util.Arrays.equals(expectedStateRoot, datum.stateRoot())) {
                return false;
            }
            return acceptableMembership(hexKeys(datum.memberKeys()), datum.threshold());
        } catch (Throwable failure) {
            logFailure("candidate identity datum verification", failure);
            return false;
        }
    }

    private boolean adoptOrMatchIdentity(byte[] policyId, byte[] scriptHash) {
        if (policyId == null || policyId.length != 28 || scriptHash == null || scriptHash.length != 28)
            return false;
        byte[] knownPolicy = ledger.metaBytes(META_SCRIPT_POLICY_ID);
        byte[] knownScript = ledger.metaBytes(META_SCRIPT_HASH);
        if (knownPolicy != null && knownPolicy.length == 28) {
            boolean matches = java.util.Arrays.equals(knownPolicy, policyId)
                    && java.util.Arrays.equals(knownScript, scriptHash);
            if (!matches)
                log.warn("Script-anchor: sign request identity differs from the persisted anchor "
                        + "identity — refused");
            return matches;
        }
        // With no authoritative identity, each request remains an independent
        // candidate until a locally verified tx is threshold-accepted on L1.
        // Do not let an earlier one-member request permanently pin the node.
        Utxo utxo = findAnchorUtxo(policyId, scriptHash);
        if (utxo == null) {
            log.debug("Script-anchor: claimed anchor identity not found on local L1 view — not adopting");
            return false;
        }
        return true;
    }

    /** Record a verified candidate; authoritative identity is promoted only from committed L1 state. */
    private boolean adoptVerifiedIdentity(byte[] policyId, byte[] scriptHash, Utxo anchorUtxo,
                                          String verifiedAdvanceTx) {
        synchronized (anchorLock) {
            byte[] knownPolicy = ledger.metaBytes(META_SCRIPT_POLICY_ID);
            byte[] knownScript = ledger.metaBytes(META_SCRIPT_HASH);
            if (knownPolicy != null && knownPolicy.length == 28) {
                return java.util.Arrays.equals(knownPolicy, policyId)
                        && java.util.Arrays.equals(knownScript, scriptHash);
            }
            byte[] candidatePolicy = ledger.metaBytes(META_SCRIPT_CANDIDATE_POLICY);
            byte[] candidateHash = ledger.metaBytes(META_SCRIPT_CANDIDATE_HASH);
            boolean sameCandidate = candidatePolicy != null && candidatePolicy.length == 28
                    && java.util.Arrays.equals(candidatePolicy, policyId)
                    && java.util.Arrays.equals(candidateHash, scriptHash);
            Set<String> verifiedTxs = sameCandidate
                    ? verifiedAdoptionTxs() : new java.util.LinkedHashSet<>();
            verifiedTxs.add(verifiedAdvanceTx);
            while (verifiedTxs.size() > MAX_ADOPTION_TXS) {
                verifiedTxs.remove(verifiedTxs.iterator().next());
            }
            ledger.metaPutAll(
                    Map.of(
                            META_SCRIPT_CANDIDATE_SLOT, Math.max(0L, anchorUtxo.slot()),
                            META_SCRIPT_CANDIDATE_BASE_INDEX,
                                    (long) anchorUtxo.outpoint().index()),
                    Map.of(
                            META_SCRIPT_CANDIDATE_POLICY, policyId,
                            META_SCRIPT_CANDIDATE_HASH, scriptHash,
                            META_SCRIPT_CANDIDATE_BASE_TX,
                                    anchorUtxo.outpoint().txHash().getBytes(
                                            java.nio.charset.StandardCharsets.UTF_8),
                            META_SCRIPT_ADOPTION_TX,
                                    String.join(",", verifiedTxs).getBytes(
                                            java.nio.charset.StandardCharsets.UTF_8)));
            logInfoSafely("Script-anchor identity candidate recorded from verified advance: "
                            + "policyId={}, scriptHash={}, tx={}",
                    HexUtil.encodeHexString(policyId), HexUtil.encodeHexString(scriptHash),
                    verifiedAdvanceTx);
            return true;
        }
    }

    private Set<String> verifiedAdoptionTxs() {
        String encoded = ledger.metaString(META_SCRIPT_ADOPTION_TX);
        if (encoded == null || encoded.isBlank()) {
            return new java.util.LinkedHashSet<>();
        }
        Set<String> result = new java.util.LinkedHashSet<>();
        for (String value : encoded.split(",")) {
            String tx = value.trim().toLowerCase(Locale.ROOT);
            if (tx.matches("[0-9a-f]{64}")) {
                result.add(tx);
            }
        }
        return result;
    }

    private void onSignature(AppMessage message) {
        PendingCosign cosign = pendingCosign;
        if (!leader || cosign == null)
            return;
        String senderHex = HexUtil.encodeHexString(message.getSender()).toLowerCase(Locale.ROOT);
        if (!cosign.signerSetHex().contains(senderHex))
            return;
        SignatureReply reply = decodeSignature(message.getBody());
        if (reply == null || !java.util.Arrays.equals(reply.bodyHash(), cosign.bodyHash()))
            return;
        if (!AppMessageSigner.verify(reply.signature(), cosign.bodyHash(), message.getSender())) {
            log.warn("Script-anchor: invalid witness signature from {} — ignored", senderHex);
            return;
        }
        cosign.signatures().put(senderHex, reply.signature());
        log.info("Script-anchor: witness {}/{} collected (member {})",
                cosign.signatures().size(), cosign.signerSetHex().size(), senderHex.substring(0, 8));
        synchronized (anchorLock) {
            PendingCosign current = pendingCosign;
            if (current != null && cosignComplete(current)) {
                assembleAndSubmit(current);
            }
        }
    }

    // ------------------------------------------------------------------
    // L1 confirmation / rollback (mirrors metadata mode)
    // ------------------------------------------------------------------

    /**
     * L1 delivery phase for one block (ADR-038 D4a): records the leader's observed bootstrap or submit as a durable
     * L1 fact, then attempts local completion. A completion that cannot finish yet is retried by {@link #tick()}.
     * Redelivering the same block is a no-op.
     *
     * @return {@code DURABLE} once a fact is written, {@code NO_OP} when the block concerns no pending transaction,
     *         or {@code RETRYABLE} when the fact could not be written
     */
    L1PhaseResult onL1Block(long slot, byte[] l1BlockHash, List<String> txHashes) {
        if (l1BlockHash == null || l1BlockHash.length != 32) {
            throw new IllegalArgumentException("L1 block hash must be 32 bytes");
        }
        AnchorService.ConfirmedAnchor confirmed = null;
        synchronized (anchorLock) {
            if (txHashes == null) {
                return L1PhaseResult.NO_OP;
            }
            PendingBootstrap bootstrap = pendingBootstrap;
            PendingSubmit submit = pendingSubmit;
            boolean bootstrapSeen = bootstrap != null && txHashes.contains(bootstrap.txHash());
            if (!bootstrapSeen && (submit == null || !txHashes.contains(submit.txHash()))) {
                return L1PhaseResult.NO_OP;
            }
            try {
                if (bootstrapSeen) {
                    ObservedBootstrap fact = new ObservedBootstrap(bootstrap.txHash(), bootstrap.policyId(),
                            bootstrap.scriptHash(), bootstrap.datumHeight(), slot, l1BlockHash.clone());
                    if (!fact.sameAs(loadObservedBootstrap())) {
                        ledger.metaPutAll(Map.of(), Map.of(META_SCRIPT_OBSERVED_BOOTSTRAP, fact.encode()));
                    }
                } else {
                    AnchorService.ObservedConfirmation fact = new AnchorService.ObservedConfirmation(
                            submit.fromHeight(), submit.toHeight(), submit.txHash(), slot, l1BlockHash.clone());
                    if (!fact.sameAs(loadObservedSubmit())) {
                        ledger.metaPutAll(Map.of(), Map.of(META_SCRIPT_OBSERVED_SUBMIT, fact.encode()));
                    }
                }
            } catch (Throwable failure) {
                recordFailure("L1 observation", failure);
                return L1PhaseResult.retryable("SCRIPT_ANCHOR_OBSERVATION_WRITE_FAILED");
            }
            if (bootstrapSeen) {
                completeObservedBootstrap();
            } else {
                confirmed = completeObservedSubmit();
            }
        }
        notifyConfirmed(confirmed);
        return L1PhaseResult.DURABLE;
    }

    /** Local completion of a durable observed bootstrap; idempotent and gated. Callers hold the anchor lock. */
    private void completeObservedBootstrap() {
        try {
            if (!completionGate.getAsBoolean()) {
                return;
            }
            ObservedBootstrap observed = loadObservedBootstrap();
            if (observed == null) {
                return;
            }
            byte[] anchoredBlockHash = blockHashAtConfirmedHeight(observed.datumHeight());
            if (!observed.sameAs(loadObservedBootstrap())) {
                return;
            }
            long fromHeight = observed.datumHeight() > 0 ? 1L : 0L;
            AnchorConfirmations.Confirmation confirmation = new AnchorConfirmations.Confirmation(
                    fromHeight, observed.datumHeight(), observed.txHash(), observed.l1Slot(),
                    anchoredBlockHash, observed.l1BlockHash());
            List<AnchorConfirmations.Confirmation> history = historyWith(confirmation);
            Map<String, Long> longs = new LinkedHashMap<>();
            longs.put(META_SCRIPT_BOOTSTRAP_SLOT, observed.l1Slot());
            longs.put(META_SCRIPT_IDENTITY_ADOPTED, 0L);
            longs.put(META_SCRIPT_CANDIDATE_SLOT, 0L);
            longs.put(META_SCRIPT_CANDIDATE_BASE_INDEX, -1L);
            longs.put(META_LAST_ANCHORED, observed.datumHeight());
            longs.put(META_ANCHOR_FROM, fromHeight);
            longs.put(META_ANCHOR_SLOT, observed.l1Slot());
            Map<String, byte[]> bytes = new LinkedHashMap<>();
            bytes.put(META_SCRIPT_POLICY_ID, observed.policyId());
            bytes.put(META_SCRIPT_HASH, observed.scriptHash());
            bytes.put(META_SCRIPT_BOOTSTRAP_TX, observed.txHash().getBytes(StandardCharsets.UTF_8));
            bytes.put(META_SCRIPT_ADOPTION_TX, new byte[0]);
            bytes.put(META_SCRIPT_CANDIDATE_POLICY, new byte[0]);
            bytes.put(META_SCRIPT_CANDIDATE_HASH, new byte[0]);
            bytes.put(META_SCRIPT_CANDIDATE_BASE_TX, new byte[0]);
            bytes.put(META_ANCHOR_BLOCK_HASH, anchoredBlockHash);
            bytes.put(META_ANCHOR_TX, observed.txHash().getBytes(StandardCharsets.UTF_8));
            bytes.put(META_ANCHOR_HISTORY, AnchorConfirmations.encode(history));
            bytes.put(META_SCRIPT_OBSERVED_BOOTSTRAP, new byte[0]);
            ledger.metaPutAll(longs, bytes);

            PendingBootstrap bootstrap = pendingBootstrap;
            if (bootstrap != null && bootstrap.txHash().equals(observed.txHash())) {
                pendingBootstrap = null;
            }
            lastAnchoredL1Slot = observed.l1Slot();
            lastAnchorTxHash = observed.txHash();
            lastError = null;
            lastCosignRefusal = null;
            logInfoSafely("Script-anchor bootstrap CONFIRMED on L1: tx={}, policyId={}, l1Slot={}",
                    observed.txHash(), HexUtil.encodeHexString(observed.policyId()), observed.l1Slot());
        } catch (Throwable failure) {
            recordFailure("L1 bootstrap confirmation", failure);
        }
    }

    /**
     * Local completion of a durable observed submit; idempotent and gated. Callers hold the anchor lock.
     *
     * @return the completed anchor, or null when there is nothing to complete or completion must wait
     */
    private AnchorService.ConfirmedAnchor completeObservedSubmit() {
        try {
            if (!completionGate.getAsBoolean()) {
                return null;
            }
            AnchorService.ObservedConfirmation observed = loadObservedSubmit();
            if (observed == null) {
                return null;
            }
            byte[] anchoredBlockHash = blockHashAtConfirmedHeight(observed.toHeight());
            if (!observed.sameAs(loadObservedSubmit())) {
                return null;
            }
            AnchorConfirmations.Confirmation confirmation = new AnchorConfirmations.Confirmation(
                    observed.fromHeight(), observed.toHeight(), observed.txHash(), observed.l1Slot(),
                    anchoredBlockHash, observed.l1BlockHash());
            // An anchor v2 heartbeat re-anchors the already anchored height: it is journaled
            // (rollback tracking) but publishes no anchored-range event.
            boolean heartbeat = profile.v2() && observed.toHeight() <= lastAnchoredHeight()
                    && !observed.txHash().equals(ledger.metaString(META_ANCHOR_TX));
            persistConfirmation(confirmation, historyWith(confirmation), Map.of(),
                    Map.of(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]));

            PendingSubmit submit = pendingSubmit;
            if (submit != null && submit.txHash().equals(observed.txHash())) {
                pendingSubmit = null;
            }
            anchoredCount++;
            lastAnchoredL1Slot = observed.l1Slot();
            lastAnchorTxHash = observed.txHash();
            lastError = null;
            lastCosignRefusal = null;
            if (heartbeat) {
                logInfoSafely("Script-anchor heartbeat CONFIRMED on L1: tx={}, app height {}, l1Slot={}",
                        observed.txHash(), observed.toHeight(), observed.l1Slot());
                return null;
            }
            logInfoSafely("Script-anchor CONFIRMED on L1: tx={}, app blocks {}..{}, l1Slot={}",
                    observed.txHash(), observed.fromHeight(), observed.toHeight(), observed.l1Slot());
            return new AnchorService.ConfirmedAnchor(observed.fromHeight(), observed.toHeight(),
                    observed.txHash(), observed.l1Slot());
        } catch (Throwable failure) {
            recordFailure("L1 confirmation", failure);
            return null;
        }
    }

    /** Publishes a confirmation outside the anchor lock; the notification is best-effort. */
    private void notifyConfirmed(AnchorService.ConfirmedAnchor confirmed) {
        if (confirmed == null) {
            return;
        }
        recordRootAdvance(confirmed);
        AnchorPublicationGate gate = publication;
        if (gate != null) {
            try {
                AppBlock anchored = blockByHeight.apply(confirmed.toHeight());
                if (anchored != null) {
                    gate.anchored(confirmed.fromHeight(), confirmed.toHeight(), anchored.stateRoot(),
                            confirmed.txHash() == null ? null : confirmed.txHash().toLowerCase(Locale.ROOT),
                            confirmed.l1Slot());
                }
            } catch (Throwable failure) {
                recordFailure("publication confirmation", failure);
            }
        }
        try {
            confirmationListener.accept(confirmed);
        } catch (Throwable failure) {
            recordFailure("confirmation notification", failure);
        }
    }

    /**
     * Root age (D8g §1, r28): a confirmed height advance moves the root; heartbeats only refresh {@code updatedAtMs},
     * so they never hide a stale root.
     */
    private void recordRootAdvance(AnchorService.ConfirmedAnchor confirmed) {
        try {
            AnchorDatumCodec.AnchorDatum current = currentDatum();
            if (current != null && current.height() == confirmed.toHeight() && current.updatedAtMs() > 0
                    && current.updatedAtMs() > ledger.metaLong(META_LAST_ROOT_ADVANCE_MS, 0L)) {
                ledger.metaPutAll(Map.of(META_LAST_ROOT_ADVANCE_MS, current.updatedAtMs()), Map.of());
            }
        } catch (RuntimeException unreadable) {
            logFailure("root advance record", unreadable);
        }
    }

    private ObservedBootstrap loadObservedBootstrap() {
        byte[] encoded = ledger.metaBytes(META_SCRIPT_OBSERVED_BOOTSTRAP);
        return encoded == null || encoded.length == 0 ? null : ObservedBootstrap.decode(encoded);
    }

    private AnchorService.ObservedConfirmation loadObservedSubmit() {
        byte[] encoded = ledger.metaBytes(META_SCRIPT_OBSERVED_SUBMIT);
        return encoded == null || encoded.length == 0 ? null : AnchorService.ObservedConfirmation.decode(encoded);
    }

    private byte[] blockHashAtConfirmedHeight(long height) {
        if (height == 0) {
            return new byte[32];
        }
        AppBlock anchoredBlock = blockByHeight.apply(height);
        if (anchoredBlock == null) {
            throw new IllegalStateException("Confirmed app block is not locally available");
        }
        return AppBlockCodec.blockHash(anchoredBlock);
    }

    private void persistConfirmation(AnchorConfirmations.Confirmation confirmation,
                                     List<AnchorConfirmations.Confirmation> history) {
        persistConfirmation(confirmation, history, Map.of(), Map.of());
    }

    private void persistConfirmation(AnchorConfirmations.Confirmation confirmation,
                                     List<AnchorConfirmations.Confirmation> history,
                                     Map<String, Long> extraLongs,
                                     Map<String, byte[]> extraBytes) {
        Map<String, byte[]> byteValues = new LinkedHashMap<>();
        byteValues.put(META_ANCHOR_BLOCK_HASH, confirmation.blockHash());
        byteValues.put(META_ANCHOR_TX,
                confirmation.txHash().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byteValues.put(META_ANCHOR_HISTORY,
                AnchorConfirmations.encode(history));
        byteValues.putAll(extraBytes);
        Map<String, Long> longValues = new LinkedHashMap<>();
        longValues.put(META_LAST_ANCHORED, confirmation.toHeight());
        longValues.put(META_ANCHOR_FROM, confirmation.fromHeight());
        longValues.put(META_ANCHOR_SLOT, confirmation.l1Slot());
        longValues.putAll(extraLongs);
        ledger.metaPutAll(longValues, byteValues);
    }

    /**
     * Reconcile the latest confirmed script datum from this node's own L1
     * UTxO state.  This is deliberately independent of {@code pendingSubmit}:
     * followers co-sign but never submit, while status, evidence, snapshots
     * and L1_ANCHORED effects all consume the same local durable frontier
     * (effects only its stability-deep part, see
     * {@link AnchorService#stableAnchoredHeight}).
     *
     * <p>The observed output is accepted only from an atomic UTxO read whose
     * committed (slot, block-hash) exactly equals this node's canonical L1
     * point, and whose datum binds exactly to this node's app block hash +
     * state root. Proposed outputs never reach this path.</p>
     */
    private AnchorService.ConfirmedAnchor reconcileObservedAnchor() {
        synchronized (anchorLock) {
            try {
                if (!completionGate.getAsBoolean()) {
                    return null;
                }
                AppChainEngine.L1Ref canonicalPoint = observedL1TipPoint();
                if (canonicalPoint == null || canonicalPoint.slot() <= 0L
                        || canonicalPoint.blockHash() == null
                        || canonicalPoint.blockHash().length != 32) {
                    return null;
                }
                boolean authoritativeIdentity = bootstrapped();
                byte[] policyId = authoritativeIdentity
                        ? ledger.metaBytes(META_SCRIPT_POLICY_ID)
                        : ledger.metaBytes(META_SCRIPT_CANDIDATE_POLICY);
                byte[] scriptHash = authoritativeIdentity
                        ? ledger.metaBytes(META_SCRIPT_HASH)
                        : ledger.metaBytes(META_SCRIPT_CANDIDATE_HASH);
                if (policyId == null || policyId.length != 28
                        || scriptHash == null || scriptHash.length != 28) {
                    return null;
                }
                if (!authoritativeIdentity) {
                    byte[] expectedScriptHash = AnchorScriptArtifacts.scriptHash(
                            artifacts.validator(policyId));
                    if (!java.util.Arrays.equals(expectedScriptHash, scriptHash)) {
                        log.warn("Script-anchor: candidate validator no longer matches configured "
                                + "artifact — candidate discarded");
                        clearIdentityCandidate();
                        return null;
                    }
                }
                UtxoState utxoState = utxoStateSupplier.get();
                if (!(utxoState instanceof RollbackCapableStore committedStore)) {
                    log.debug("Script-anchor: UTxO store has no committed chain point; "
                            + "observation deferred");
                    return null;
                }
                CommittedAnchorView committedView = committedStore.readAtLatestAppliedPoint(point -> {
                    if (!samePoint(canonicalPoint, point)) {
                        return null;
                    }
                    return new CommittedAnchorView(point,
                            authoritativeIdentity
                                    ? findAnchorUtxo(utxoState, policyId, scriptHash)
                                    : findVerifiedAdoptionUtxo(utxoState, policyId, scriptHash));
                });
                AppChainEngine.L1Ref canonicalAfterRead = observedL1TipPoint();
                if (committedView == null || !samePoint(canonicalPoint, canonicalAfterRead)) {
                    // Slot-only correlation is unsafe: after rollback an async
                    // store may still represent an orphan with the same slot.
                    // The committed-view read also excludes apply/rollback,
                    // closing the point/query TOCTOU window.
                    log.debug("Script-anchor: UTxO committed point does not match canonical L1 tip; "
                            + "observation deferred");
                    return null;
                }
                RollbackCapableStore.AppliedPoint committedPoint = committedView.point();
                Utxo anchorUtxo = committedView.anchorUtxo();
                if (anchorUtxo == null) {
                    return null;
                }
                long inclusionSlot = Math.max(0L, anchorUtxo.slot());
                if (inclusionSlot > committedPoint.slot()) {
                    log.debug("Script-anchor: thread UTxO at slot {} is ahead of committed L1 view {}; "
                                    + "observation deferred", inclusionSlot, committedPoint.slot());
                    return null;
                }

                AnchorDatumCodec.AnchorDatum datum = AnchorDatumCodec.decode(
                        anchorUtxo.inlineDatum());
                if (!hasExpectedIdentity(datum)) {
                    log.warn("Script-anchor: observed thread datum identity mismatch — ignored");
                    return null;
                }
                long observedHeight = datum.height();
                long localTip = tipHeightSupplier.get();
                if (observedHeight < 0L || observedHeight > localTip) {
                    log.debug("Script-anchor: observed datum height {} is outside local app tip {}; "
                                    + "observation deferred", observedHeight, localTip);
                    return null;
                }

                byte[] expectedBlockHash = new byte[32];
                byte[] expectedStateRoot = new byte[32];
                if (observedHeight > 0L) {
                    AppBlock localBlock = blockByHeight.apply(observedHeight);
                    if (localBlock == null) {
                        log.debug("Script-anchor: local app block {} unavailable; observation deferred",
                                observedHeight);
                        return null;
                    }
                    expectedBlockHash = AppBlockCodec.blockHash(localBlock);
                    expectedStateRoot = localBlock.stateRoot();
                }
                if (!java.util.Arrays.equals(expectedBlockHash, datum.blockHash())
                        || !java.util.Arrays.equals(expectedStateRoot, datum.stateRoot())) {
                    log.warn("Script-anchor: observed datum block-hash/state-root differ from MY block {} "
                                    + "— ignored", observedHeight);
                    return null;
                }

                long persistedHeight = lastAnchoredHeight();
                String observedTx = anchorUtxo.outpoint() != null
                        ? anchorUtxo.outpoint().txHash() : null;
                if (observedTx == null || observedTx.isBlank()) {
                    log.warn("Script-anchor: observed thread UTxO has no transaction hash — ignored");
                    return null;
                }
                String persistedTx = ledger.metaString(META_ANCHOR_TX);
                long persistedSlot = ledger.metaLong(META_ANCHOR_SLOT, 0L);
                if (observedHeight == persistedHeight
                        && observedTx.equals(persistedTx)
                        && inclusionSlot == persistedSlot) {
                    if (ledger.metaLong(META_SCRIPT_OUT_INDEX, -1L)
                            != anchorUtxo.outpoint().index()) {
                        ledger.metaPutLong(META_SCRIPT_OUT_INDEX,
                                anchorUtxo.outpoint().index());
                    }
                    return null;
                }

                // The confirmation records its L1 inclusion block (ADR-038 D8a), and only once L1 delivery
                // has reached it, so the delivery loop's rollback covers it (D3); until then it waits.
                byte[] inclusionHash = canonicalHashAtSlot.apply(inclusionSlot);
                if (inclusionHash == null || inclusionHash.length != 32) {
                    log.debug("Script-anchor: L1 inclusion slot {} not yet delivered; observation deferred",
                            inclusionSlot);
                    return null;
                }
                boolean advances = observedHeight > persistedHeight;
                // Anchor v2 pure heartbeat: the same anchored height in a newer thread output.
                boolean heartbeat = profile.v2() && authoritativeIdentity && !advances
                        && observedHeight > 0L && observedHeight == persistedHeight
                        && inclusionSlot > persistedSlot && !observedTx.equals(persistedTx)
                        && datum.version() == AnchorDatumCodec.ABI_VERSION_V2;
                if (heartbeat) {
                    return recordObservedHeartbeat(anchorUtxo, observedHeight, observedTx,
                            inclusionSlot, expectedBlockHash, inclusionHash);
                }
                long fromHeight = advances && persistedHeight > 0L
                        ? persistedHeight + 1L : (observedHeight > 0L ? 1L : 0L);
                AnchorConfirmations.Confirmation confirmation = new AnchorConfirmations.Confirmation(
                        fromHeight, observedHeight, observedTx, inclusionSlot,
                        expectedBlockHash, inclusionHash.clone());
                List<AnchorConfirmations.Confirmation> history = advances
                        ? historyWith(confirmation)
                        : canonicalHistoryThrough(confirmation);
                boolean promotesCandidate = !authoritativeIdentity;
                if (promotesCandidate && !verifiedAdoptionTxs().contains(
                        observedTx.toLowerCase(Locale.ROOT))) {
                    return null;
                }
                Map<String, Long> promotionLongs = new LinkedHashMap<>();
                promotionLongs.put(META_SCRIPT_OUT_INDEX,
                        (long) anchorUtxo.outpoint().index());
                if (promotesCandidate) {
                    promotionLongs.put(META_SCRIPT_BOOTSTRAP_SLOT, inclusionSlot);
                    promotionLongs.put(META_SCRIPT_IDENTITY_ADOPTED, 1L);
                    promotionLongs.put(META_SCRIPT_CANDIDATE_SLOT, 0L);
                    promotionLongs.put(META_SCRIPT_CANDIDATE_BASE_INDEX, -1L);
                }
                String candidateBaseTx = ledger.metaString(META_SCRIPT_CANDIDATE_BASE_TX);
                Map<String, byte[]> promotionBytes = new LinkedHashMap<>();
                if (promotesCandidate) {
                    promotionBytes.put(META_SCRIPT_POLICY_ID, policyId);
                    promotionBytes.put(META_SCRIPT_HASH, scriptHash);
                    promotionBytes.put(META_SCRIPT_BOOTSTRAP_TX,
                            (candidateBaseTx != null ? candidateBaseTx : "").getBytes(StandardCharsets.UTF_8));
                    promotionBytes.put(META_SCRIPT_ADOPTION_TX, new byte[0]);
                    promotionBytes.put(META_SCRIPT_CANDIDATE_POLICY, new byte[0]);
                    promotionBytes.put(META_SCRIPT_CANDIDATE_HASH, new byte[0]);
                    promotionBytes.put(META_SCRIPT_CANDIDATE_BASE_TX, new byte[0]);
                }
                PendingSubmit submit = pendingSubmit;
                boolean completesLocalSubmit = leader && submit != null
                        && observedTx.equals(submit.txHash())
                        && observedHeight == submit.toHeight();
                if (completesLocalSubmit || !advances) {
                    // The canonical view supersedes any observed submit awaiting completion.
                    promotionBytes.put(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]);
                }
                persistConfirmation(confirmation, history, promotionLongs, promotionBytes);
                observedAnchorCount++;

                if (completesLocalSubmit) {
                    pendingSubmit = null;
                    anchoredCount++;
                }
                lastAnchoredL1Slot = inclusionSlot;
                lastAnchorTxHash = observedTx;
                lastError = null;
                lastCosignRefusal = null;
                if (!advances) {
                    pendingCosign = null;
                    pendingSubmit = null;
                    logWarnSafely("Script-anchor canonical L1 view corrected durable frontier: "
                                    + "tx={}, appHeight={}, l1Slot={}",
                            observedTx, observedHeight, inclusionSlot);
                    return null;
                }
                logInfoSafely("Script-anchor OBSERVED on committed local L1 view: tx={}, "
                                + "app blocks {}..{}, l1Slot={}, leader={}",
                        observedTx, fromHeight, observedHeight, inclusionSlot, leader);
                return new AnchorService.ConfirmedAnchor(
                        fromHeight, observedHeight, observedTx, inclusionSlot);
            } catch (Throwable failure) {
                recordFailure("thread UTxO reconciliation", failure);
                return null;
            }
        }
    }

    /** Journal an observed v2 heartbeat; no anchored-range event (callers hold the lock). */
    private AnchorService.ConfirmedAnchor recordObservedHeartbeat(Utxo anchorUtxo, long height,
                                                                  String txHash, long inclusionSlot,
                                                                  byte[] blockHash, byte[] inclusionHash) {
        AnchorConfirmations.Confirmation confirmation = new AnchorConfirmations.Confirmation(
                height, height, txHash, inclusionSlot, blockHash, inclusionHash.clone());
        PendingSubmit submit = pendingSubmit;
        boolean completesLocalSubmit = leader && submit != null
                && txHash.equals(submit.txHash()) && height == submit.toHeight();
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        if (completesLocalSubmit) {
            bytes.put(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]);
        }
        persistConfirmation(confirmation, historyWith(confirmation),
                Map.of(META_SCRIPT_OUT_INDEX, (long) anchorUtxo.outpoint().index()), bytes);
        observedAnchorCount++;
        if (completesLocalSubmit) {
            pendingSubmit = null;
            anchoredCount++;
        }
        lastAnchoredL1Slot = inclusionSlot;
        lastAnchorTxHash = txHash;
        lastError = null;
        lastCosignRefusal = null;
        logInfoSafely("Script-anchor heartbeat OBSERVED on committed local L1 view: tx={}, "
                + "app height {}, l1Slot={}, leader={}", txHash, height, inclusionSlot, leader);
        return null;
    }

    private AppChainEngine.L1Ref observedL1TipPoint() {
        Supplier<AppChainEngine.L1Ref> supplier = currentL1PointSupplier;
        return supplier != null ? supplier.get() : null;
    }

    private static boolean samePoint(AppChainEngine.L1Ref expected,
                                     RollbackCapableStore.AppliedPoint actual) {
        return expected != null && actual != null
                && expected.slot() == actual.slot()
                && expected.blockHash() != null && expected.blockHash().length == 32
                && actual.blockHash() != null
                && HexUtil.encodeHexString(expected.blockHash())
                        .equalsIgnoreCase(actual.blockHash());
    }

    private static boolean samePoint(AppChainEngine.L1Ref left,
                                     AppChainEngine.L1Ref right) {
        return left != null && right != null
                && left.slot() == right.slot()
                && java.util.Arrays.equals(left.blockHash(), right.blockHash());
    }

    private void clearIdentityCandidate() {
        Map<String, Long> longs = new LinkedHashMap<>();
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        candidateResetValues(longs, bytes);
        ledger.metaPutAll(longs, bytes);
    }

    private static void candidateResetValues(Map<String, Long> longs, Map<String, byte[]> bytes) {
        longs.put(META_SCRIPT_CANDIDATE_SLOT, 0L);
        longs.put(META_SCRIPT_CANDIDATE_BASE_INDEX, -1L);
        bytes.put(META_SCRIPT_CANDIDATE_POLICY, new byte[0]);
        bytes.put(META_SCRIPT_CANDIDATE_HASH, new byte[0]);
        bytes.put(META_SCRIPT_CANDIDATE_BASE_TX, new byte[0]);
        bytes.put(META_SCRIPT_ADOPTION_TX, new byte[0]);
    }

    private List<AnchorConfirmations.Confirmation> canonicalHistoryThrough(
            AnchorConfirmations.Confirmation current) {
        List<AnchorConfirmations.Confirmation> history = loadHistory();
        for (int i = 0; i < history.size(); i++) {
            AnchorConfirmations.Confirmation item = history.get(i);
            if (item.toHeight() == current.toHeight()
                    && item.l1Slot() == current.l1Slot()
                    && item.txHash().equals(current.txHash())) {
                return new ArrayList<>(history.subList(0, i + 1));
            }
        }
        return new ArrayList<>(List.of(current));
    }

    private record CommittedAnchorView(RollbackCapableStore.AppliedPoint point,
                                       Utxo anchorUtxo) {
    }

    /**
     * Called only inside the point-correlated committed UTxO read. Catch-up may
     * spend the first verified advance before a periodic app poll sees it.
     * Retained spent outputs still prove that exact transaction's acceptance;
     * raw callbacks and an unrelated current thread output do not.
     */
    private Utxo findVerifiedAdoptionUtxo(UtxoState utxoState, byte[] policyId, byte[] scriptHash) {
        Set<String> verifiedTxs = verifiedAdoptionTxs();
        Utxo current = findAnchorUtxo(utxoState, policyId, scriptHash);
        if (current != null && !current.collateralReturn() && current.outpoint() != null
                && verifiedTxs.contains(current.outpoint().txHash().toLowerCase(Locale.ROOT))) {
            return current;
        }
        String scriptAddress = AddressProvider.getEntAddress(
                Credential.fromScript(scriptHash), network).getAddress();
        String policyHex = HexUtil.encodeHexString(policyId);
        // At most MAX_ADOPTION_TXS exact transaction-prefix lookups. Missing or
        // pruned history is not authority and leaves adoption pending.
        for (String tx : verifiedTxs) {
            for (Utxo output : utxoState.getOutputsByTxHash(tx)) {
                if (output.outpoint() != null && tx.equalsIgnoreCase(output.outpoint().txHash())
                        && !output.collateralReturn() && isThreadUtxo(output, scriptAddress, policyHex)) {
                    return output;
                }
            }
        }
        return null;
    }

    /**
     * L1 rollback phase (ADR-038 D4a): durable facts, identity checkpoints and confirmations above
     * {@code rollbackToSlot} are removed. {@code -1} rolls back to ORIGIN. Idempotent.
     *
     * @return {@code DURABLE} when state changed, {@code NO_OP} when nothing was above the target, or
     *         {@code RETRYABLE} when the rewind could not be written
     */
    L1PhaseResult onL1Rollback(long rollbackToSlot) {
        AnchorPublicationGate rollbackGate = publication;
        if (rollbackGate != null) {
            try {
                rollbackGate.onL1Rollback(rollbackToSlot);
            } catch (RuntimeException failure) {
                logFailure("publication rollback", failure);
            }
        }
        synchronized (anchorLock) {
            try {
                boolean changed = false;
                Map<String, byte[]> clearedFacts = new LinkedHashMap<>();
                ObservedBootstrap bootstrapObservation = loadObservedBootstrap();
                if (bootstrapObservation != null
                        && bootstrapObservation.l1Slot() > rollbackToSlot) {
                    clearedFacts.put(META_SCRIPT_OBSERVED_BOOTSTRAP, new byte[0]);
                    pendingBootstrap = null;
                }
                AnchorService.ObservedConfirmation submitObservation = loadObservedSubmit();
                if (submitObservation != null && submitObservation.l1Slot() > rollbackToSlot) {
                    clearedFacts.put(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]);
                }
                if (!clearedFacts.isEmpty()) {
                    ledger.metaPutAll(Map.of(), clearedFacts);
                    changed = true;
                }
                long candidateSlot = ledger.metaLong(META_SCRIPT_CANDIDATE_SLOT, 0L);
                if (candidateSlot > 0L && candidateSlot > rollbackToSlot) {
                    clearIdentityCandidate();
                    changed = true;
                }
                long bootstrapSlot = ledger.metaLong(META_SCRIPT_BOOTSTRAP_SLOT, 0L);
                boolean adoptedIdentity = ledger.metaLong(META_SCRIPT_IDENTITY_ADOPTED, 0L) == 1L;
                if ((bootstrapSlot > 0L && bootstrapSlot > rollbackToSlot)
                        || (adoptedIdentity && bootstrapSlot <= 0L)) {
                    resetRolledBackIdentity(rollbackToSlot, bootstrapSlot, adoptedIdentity);
                    return L1PhaseResult.DURABLE;
                }
                if (rollbackConfirmedHistory(rollbackToSlot)) {
                    // Co-sign/submission state was built against the rolled
                    // back thread output and confirmation frontier.
                    pendingCosign = null;
                    pendingSubmit = null;
                    ledger.metaPutAll(Map.of(), Map.of(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]));
                    changed = true;
                }
                return changed ? L1PhaseResult.DURABLE : L1PhaseResult.NO_OP;
            } catch (Throwable failure) {
                recordFailure("L1 rollback", failure);
                return L1PhaseResult.retryable("SCRIPT_ANCHOR_ROLLBACK_WRITE_FAILED");
            }
        }
    }

    private void resetRolledBackIdentity(long rollbackToSlot, long identitySlot,
                                         boolean adoptedIdentity) {
        Map<String, Long> longs = new LinkedHashMap<>();
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        identityResetValues(longs, bytes);
        keepPinnedIdentity(longs, bytes);
        ledger.metaPutAll(longs, bytes);
        clearVolatileAnchorState();
        logWarnSafely("L1 rollback to slot {} invalidated script-anchor {} identity checkpoint "
                        + "at slot {} — identity reset for safe re-adoption/bootstrap",
                rollbackToSlot, adoptedIdentity ? "adopted" : "bootstrap", identitySlot);
    }

    /**
     * L1 evidence reconciliation (app-layer ADR-038, D8b): dead observed facts are deleted, and a dead bootstrap
     * confirmation resets the identity as an L1 rollback would. The shared confirmation journal is judged by
     * {@link AnchorService#reconcileHistory}; an identity reset replaces it, so its stager must run after that one.
     * Read-only; the stager joins the caller's commit.
     */
    Consumer<WriteBatch> reconcile(BiPredicate<Long, byte[]> canonicalAtSlot) {
        synchronized (anchorLock) {
            List<AnchorConfirmations.Confirmation> history = loadHistory();
            String bootstrapTx = ledger.metaString(META_SCRIPT_BOOTSTRAP_TX);
            boolean deadIdentity = history.stream().anyMatch(confirmation -> confirmation.txHash().equals(bootstrapTx)
                    && confirmation.l1BlockHash() != null
                    && !canonicalAtSlot.test(confirmation.l1Slot(), confirmation.l1BlockHash()));
            if (deadIdentity) {
                Map<String, Long> longs = new LinkedHashMap<>();
                Map<String, byte[]> bytes = new LinkedHashMap<>();
                identityResetValues(longs, bytes);
                keepPinnedIdentity(longs, bytes);
                return batch -> {
                    longs.forEach((key, value) -> ledger.stageMetaLong(batch, key, value));
                    bytes.forEach((key, value) -> ledger.stageMetaBytes(batch, key, value));
                };
            }
            AnchorService.ObservedConfirmation submit = loadObservedSubmit();
            boolean deadSubmit = submit != null && !canonicalAtSlot.test(submit.l1Slot(), submit.l1BlockHash());
            ObservedBootstrap bootstrap = loadObservedBootstrap();
            boolean deadBootstrap = bootstrap != null
                    && !canonicalAtSlot.test(bootstrap.l1Slot(), bootstrap.l1BlockHash());
            // An unpromoted identity candidate records no L1 block, so it cannot be judged; it is dropped and
            // learned again from the next verified sign request.
            byte[] candidate = ledger.metaBytes(META_SCRIPT_CANDIDATE_POLICY);
            Map<String, Long> candidateLongs = new LinkedHashMap<>();
            Map<String, byte[]> candidateBytes = new LinkedHashMap<>();
            if (candidate != null && candidate.length > 0) {
                candidateResetValues(candidateLongs, candidateBytes);
            }
            return batch -> {
                candidateLongs.forEach((key, value) -> ledger.stageMetaLong(batch, key, value));
                candidateBytes.forEach((key, value) -> ledger.stageMetaBytes(batch, key, value));
                if (deadSubmit) {
                    ledger.stageMetaBytes(batch, META_SCRIPT_OBSERVED_SUBMIT, new byte[0]);
                }
                if (deadBootstrap) {
                    ledger.stageMetaBytes(batch, META_SCRIPT_OBSERVED_BOOTSTRAP, new byte[0]);
                }
            };
        }
    }

    /** After a reconciliation commit: drop in-flight state that may have been built on reset or dead facts. */
    void reloadAfterReconciliation() {
        synchronized (anchorLock) {
            if (!bootstrapped()) {
                clearVolatileAnchorState();
            }
        }
    }

    private void clearVolatileAnchorState() {
        pendingBootstrap = null;
        pendingCosign = null;
        pendingSubmit = null;
        lastAnchorTxHash = null;
        lastAnchoredL1Slot = 0L;
    }

    /** A reset clears the anchor frontier but never a pinned identity (ADR-059 D8b). */
    private void keepPinnedIdentity(Map<String, Long> longs, Map<String, byte[]> bytes) {
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        if (pinned != null) {
            bytes.put(META_SCRIPT_POLICY_ID, pinned.threadPolicyId());
            bytes.put(META_SCRIPT_HASH, pinned.scriptHash());
            longs.put(META_SCRIPT_BOOTSTRAP_SLOT, 0L);
            longs.put(META_SCRIPT_IDENTITY_ADOPTED, 0L);
        }
    }

    private static void identityResetValues(Map<String, Long> longs, Map<String, byte[]> bytes) {
        candidateResetValues(longs, bytes);
        longs.put(META_SCRIPT_BOOTSTRAP_SLOT, 0L);
        longs.put(META_SCRIPT_IDENTITY_ADOPTED, 0L);
        longs.put(META_SCRIPT_OUT_INDEX, -1L);
        longs.put(META_LAST_ANCHORED, 0L);
        longs.put(META_ANCHOR_FROM, 0L);
        longs.put(META_ANCHOR_SLOT, 0L);
        bytes.put(META_SCRIPT_POLICY_ID, new byte[0]);
        bytes.put(META_SCRIPT_HASH, new byte[0]);
        bytes.put(META_SCRIPT_BOOTSTRAP_TX, new byte[0]);
        bytes.put(META_ANCHOR_BLOCK_HASH, new byte[0]);
        bytes.put(META_ANCHOR_TX, new byte[0]);
        bytes.put(META_ANCHOR_HISTORY,
                AnchorConfirmations.encode(List.of()));
        bytes.put(AnchorService.META_ANCHOR_EARLIER_HEIGHTS, new byte[0]);
        bytes.put(META_SCRIPT_OBSERVED_BOOTSTRAP, new byte[0]);
        bytes.put(META_SCRIPT_OBSERVED_SUBMIT, new byte[0]);
    }

    private boolean rollbackConfirmedHistory(long rollbackToSlot) {
        long persistedSlot = ledger.metaLong(META_ANCHOR_SLOT, 0L);
        if (persistedSlot <= 0L || persistedSlot <= rollbackToSlot) {
            return false;
        }
        String rolledBackTx = ledger.metaString(META_ANCHOR_TX);
        List<AnchorConfirmations.Confirmation> retained = new ArrayList<>();
        for (AnchorConfirmations.Confirmation confirmation : loadHistory()) {
            if (confirmation.l1Slot() <= rollbackToSlot) {
                retained.add(confirmation);
            }
        }
        AnchorConfirmations.Confirmation survivor = retained.isEmpty() ? null : retained.getLast();
        Map<String, Long> longs = new LinkedHashMap<>();
        Map<String, byte[]> bytes = new LinkedHashMap<>();
        longs.put(META_LAST_ANCHORED, survivor != null ? survivor.toHeight() : 0L);
        longs.put(META_ANCHOR_FROM, survivor != null ? survivor.fromHeight() : 0L);
        longs.put(META_ANCHOR_SLOT, survivor != null ? survivor.l1Slot() : 0L);
        bytes.put(META_ANCHOR_BLOCK_HASH,
                survivor != null ? survivor.blockHash() : new byte[0]);
        bytes.put(META_ANCHOR_TX, (survivor != null ? survivor.txHash() : "")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        bytes.put(META_ANCHOR_HISTORY,
                AnchorConfirmations.encode(retained));
        ledger.metaPutAll(longs, bytes);
        lastAnchorTxHash = survivor != null ? survivor.txHash() : null;
        lastAnchoredL1Slot = survivor != null ? survivor.l1Slot() : 0L;
        logWarnSafely("L1 rollback to slot {} un-confirmed script-anchor tx {} — "
                        + "rewound to app height {}",
                rollbackToSlot, rolledBackTx, survivor != null ? survivor.toHeight() : 0L);
        return true;
    }

    private List<AnchorConfirmations.Confirmation> historyWith(AnchorConfirmations.Confirmation next) {
        return AnchorService.appendToHistory(ledger, loadHistory(), next, stableAnchoredHeight.getAsLong());
    }

    private List<AnchorConfirmations.Confirmation> loadHistory() {
        byte[] encoded = ledger.metaBytes(META_ANCHOR_HISTORY);
        if (encoded == null || encoded.length == 0) {
            return List.of();
        }
        try {
            return AnchorConfirmations.decode(encoded);
        } catch (Throwable failure) {
            recordFailure("confirmation history", failure);
            return List.of();
        }
    }

    /**
     * The targets this member co-signed (ADR-071 I14). Overlapping rounds each keep theirs: a leader may start a new
     * round while an earlier transaction still awaits inclusion. A target at or above the L1-stable anchor stays;
     * at most {@link #MAX} are kept, the lowest dropped first. Every addition hands the set to {@code store} before it
     * returns, so it survives a restart; a target the L1-stable anchor passed leaves the stored set with the next.
     */
    static final class CosignedTargets {
        static final int MAX = 16;
        private final java.util.TreeSet<Long> targets = new java.util.TreeSet<>();
        private final Consumer<long[]> store;
        /** The set as last handed to {@code store}. */
        private long[] stored;

        CosignedTargets() {
            this(new long[0], heights -> { });
        }

        CosignedTargets(long[] stored, Consumer<long[]> store) {
            this.store = Objects.requireNonNull(store, "store");
            for (long height : stored) {
                if (height > 0) {
                    targets.add(height);
                }
            }
            while (targets.size() > MAX) {
                targets.pollFirst();
            }
            this.stored = snapshot();
        }

        synchronized void add(long height) {
            if (height <= 0) {
                return;
            }
            targets.add(height);
            // Stale targets sort below live ones, so the cap evicts them first.
            while (targets.size() > MAX) {
                targets.pollFirst();
            }
            long[] current = snapshot();
            if (!Arrays.equals(current, stored)) {
                store.accept(current);
                stored = current;
            }
        }

        private long[] snapshot() {
            return targets.stream().mapToLong(Long::longValue).toArray();
        }

        synchronized List<Long> heights(long stableAnchoredHeight) {
            targets.headSet(stableAnchoredHeight).clear();
            return List.copyOf(targets);
        }
    }

    /**
     * The app heights of this node's script anchor in flight (ADR-071 I14): a co-signing round, a submitted
     * transaction, a submit observed on L1 and not yet recorded in the confirmation journal, or a target this member
     * co-signed for another node's round (recorded in ledger meta). Proof pruning keeps
     * their trie versions, so an anchor never loses its version before it confirms.
     */
    long[] inFlightTargetHeights(long stableAnchoredHeight) {
        List<Long> heights = new ArrayList<>(cosignedTargets.heights(stableAnchoredHeight));
        PendingCosign cosign = pendingCosign;
        if (cosign != null && cosign.toHeight() > 0) heights.add(cosign.toHeight());
        PendingSubmit submit = pendingSubmit;
        if (submit != null && submit.toHeight() > 0) heights.add(submit.toHeight());
        try {
            AnchorService.ObservedConfirmation observed = loadObservedSubmit();
            if (observed != null && observed.toHeight() > 0) heights.add(observed.toHeight());
        } catch (IllegalArgumentException unreadable) {
            // The status reports an unreadable fact; a round in flight still pins its target.
        }
        return heights.stream().mapToLong(Long::longValue).toArray();
    }

    Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", true);
        status.put("mode", "script");
        status.put("leader", leader);
        // address matches metadata-mode status: where the anchor lives (the
        // script address once bootstrapped, else the leader's wallet). The
        // wallet is reported separately too — it keeps paying fees after
        // bootstrap, so operators need it for top-ups.
        String address = anchorAddress();
        if (!address.isEmpty()) {
            status.put("address", address);
        }
        if (walletAddress != null) {
            status.put("walletAddress", walletAddress.getAddress());
        }
        status.putAll(identityStatus());
        if (runway != null) {
            status.putAll(runway.status());
        }
        AnchorProfileSettings currentProfile = profile;
        if (currentProfile.v2()) {
            status.put("anchorVersion", 2);
            try {
                Utxo anchorUtxo = findAnchorUtxo(ledger.metaBytes(META_SCRIPT_POLICY_ID),
                        ledger.metaBytes(META_SCRIPT_HASH));
                if (anchorUtxo != null) {
                    // Anchor age for operators and the doctor (ADR-059 D8g heartbeat timeout).
                    status.put("anchorUpdatedAtMs",
                            AnchorDatumCodec.decode(anchorUtxo.inlineDatum()).updatedAtMs());
                }
            } catch (RuntimeException unreadable) {
                status.put("anchorUpdatedAtMs", "unreadable");
            }
        }
        if (currentProfile.pinned() != null) {
            status.put("identityPinned", true);
        }
        if (handoffMode) {
            pendingHandoff.get().ifPresent(handoff ->
                    status.put("pendingHandoffMembers", handoff.members().size()));
        }
        if (utxoViewFilter.filtering() && scriptAnchoringInUse()) {
            status.put("utxoViewFiltered", true);
            String warning = utxoViewWarning;
            if (warning != null) {
                status.put("utxoViewWarning", warning);
            }
        }
        // Mandatory pages on every member (ADR-059 D8g §1 and §7, r28): root age in L1 time, and an anchored
        // PAUSED status while the committed status is ACTIVE.
        long rootAdvance = ledger.metaLong(META_LAST_ROOT_ADVANCE_MS, 0L);
        if (rootAdvance > 0) {
            status.put("lastRootAdvanceL1Ms", rootAdvance);
            status.put("rootAgeMs", Math.max(0, l1Now() - rootAdvance));
        }
        try {
            status.put("anchoredPausedWhileCommittedActive",
                    anchorTargetHint.apply(lastAnchoredHeight()).isPresent());
        } catch (RuntimeException unreadable) {
            status.put("anchoredPausedWhileCommittedActive", "unreadable");
        }
        AnchorPublicationGate gate = publication;
        if (gate != null) {
            try {
                status.put("publication", gate.statusMap());
            } catch (RuntimeException unreadable) {
                status.put("publication", "unreadable");
            }
        }
        BodyRefusal refusal = lastCosignRefusal;
        if (refusal != null) {
            status.put("lastCosignRefusalKind", refusal.kind().label());
            status.put("lastCosignRefusal", refusal.detail());
            status.put("lastCosignRefusalAt", lastCosignRefusalAt);
        }
        status.put("lastAnchoredHeight", lastAnchoredHeight());
        status.put("observedAnchorCount", observedAnchorCount);
        status.put("anchoredCount", anchoredCount);
        PendingBootstrap bootstrap = pendingBootstrap;
        if (bootstrap != null) {
            status.put("pendingBootstrapTx", bootstrap.txHash());
        }
        try {
            ObservedBootstrap bootstrapObservation = loadObservedBootstrap();
            if (bootstrapObservation != null) {
                status.put("bootstrapConfirmationObservedAtL1Slot", bootstrapObservation.l1Slot());
            }
        } catch (IllegalArgumentException unreadable) {
            status.put("bootstrapConfirmationObservedAtL1Slot", "unreadable");
        }
        PendingCosign cosign = pendingCosign;
        if (cosign != null) {
            status.put("cosignPending", cosign.signatures().size() + "/" + cosign.signerSetHex().size());
            status.put("cosignRange", cosign.fromHeight() + ".." + cosign.toHeight());
        }
        PendingSubmit submit = pendingSubmit;
        if (submit != null) {
            status.put("pendingTx", submit.txHash());
            status.put("pendingRange", submit.fromHeight() + ".." + submit.toHeight());
        }
        try {
            AnchorService.ObservedConfirmation submitObservation = loadObservedSubmit();
            if (submitObservation != null) {
                status.put("confirmationObservedAtL1Slot", submitObservation.l1Slot());
            }
        } catch (IllegalArgumentException unreadable) {
            status.put("confirmationObservedAtL1Slot", "unreadable");
        }
        // Prefer the in-memory copy; fall back to the PERSISTED meta so a
        // restart does not blank the last confirmed anchor in status/UI.
        String lastTx = lastAnchorTxHash != null ? lastAnchorTxHash : ledger.metaString(META_ANCHOR_TX);
        if (lastTx != null && !lastTx.isBlank()) {
            status.put("lastAnchorTx", lastTx);
            status.put("lastAnchorL1Slot", lastAnchoredL1Slot != 0
                    ? lastAnchoredL1Slot : ledger.metaLong(META_ANCHOR_SLOT, 0));
        }
        if (lastError != null) {
            status.put("lastError", lastError);
        }
        return status;
    }

    private Map<String, Object> identityStatus() {
        Map<String, Object> identity = new LinkedHashMap<>();
        byte[] policyId = ledger.metaBytes(META_SCRIPT_POLICY_ID);
        byte[] scriptHash = ledger.metaBytes(META_SCRIPT_HASH);
        boolean complete = policyId != null && policyId.length == 28
                && scriptHash != null && scriptHash.length == 28;
        identity.put("bootstrapped", complete);
        byte[] candidatePolicy = ledger.metaBytes(META_SCRIPT_CANDIDATE_POLICY);
        byte[] candidateHash = ledger.metaBytes(META_SCRIPT_CANDIDATE_HASH);
        identity.put("identityCandidatePending", !complete
                && candidatePolicy != null && candidatePolicy.length == 28
                && candidateHash != null && candidateHash.length == 28);
        if (policyId != null && policyId.length == 28) {
            identity.put("threadPolicyId", HexUtil.encodeHexString(policyId));
        }
        if (scriptHash != null && scriptHash.length == 28) {
            identity.put("scriptHash", HexUtil.encodeHexString(scriptHash));
            identity.put("scriptAddress", AddressProvider.getEntAddress(
                    Credential.fromScript(scriptHash), network).getAddress());
        }
        return identity;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private AnchorDatumCodec.AnchorDatum datumAtHeightZero() {
        List<byte[]> memberKeys = membersSupplier.get().stream()
                .map(HexUtil::decodeHexString)
                .toList();
        // v2: the identity-only bootstrap datum is stamped with the current L1 time; the
        // first threshold-signed advance replaces it with a bounded updatedAtMs.
        long updatedAtMs = 0L;
        if (profile.v2()) {
            AppChainEngine.L1Ref tipPoint = observedL1TipPoint();
            if (tipPoint == null || tipPoint.slot() <= 0) {
                throw new IllegalStateException("Anchor v2 bootstrap needs the current L1 slot");
            }
            updatedAtMs = profile.slotTime().toPosixMs(tipPoint.slot());
        }
        return new AnchorDatumCodec.AnchorDatum(
                profile.version(), chainId, chainGenesisId(), applicationId,
                commitmentProfileId(), formatFingerprint(), 0L,
                new byte[32], new byte[32],
                AnchorDatumCodec.sortedKeys(memberKeys), thresholdSupplier.getAsInt(), updatedAtMs);
    }

    private AnchorDatumCodec.AnchorDatum datumAtTip() {
        return datumAt(tipHeightSupplier.get());
    }

    private AnchorDatumCodec.AnchorDatum datumAt(long tip) {
        byte[] blockHash = new byte[32];
        byte[] stateRoot = new byte[32];
        if (tip > 0) {
            AppBlock tipBlock = blockByHeight.apply(tip);
            if (tipBlock == null)
                return null;
            blockHash = AppBlockCodec.blockHash(tipBlock);
            stateRoot = tipBlock.stateRoot();
        }
        SignerProfile next = nextMembership();
        List<byte[]> memberKeys = next.members().stream()
                .map(HexUtil::decodeHexString)
                .toList();
        return new AnchorDatumCodec.AnchorDatum(profile.version(), chainId,
                chainGenesisId(), applicationId, commitmentProfileId(), formatFingerprint(), tip,
                blockHash, stateRoot, AnchorDatumCodec.sortedKeys(memberKeys),
                next.threshold());
    }

    private byte[] chainGenesisId() {
        var identity = ledger.stateCommitmentIdentity();
        return identity.genesisId();
    }

    private String commitmentProfileId() {
        return ledger.stateCommitmentIdentity().profile().id();
    }

    private byte[] formatFingerprint() {
        return ledger.stateCommitmentIdentity().profile().formatFingerprint();
    }

    private boolean hasExpectedIdentity(AnchorDatumCodec.AnchorDatum datum) {
        return datum.version() == profile.version()
                && chainId.equals(datum.chainId())
                && applicationId.equals(datum.applicationId())
                && commitmentProfileId().equals(datum.commitmentProfileId())
                && java.util.Arrays.equals(chainGenesisId(), datum.chainGenesisId())
                && java.util.Arrays.equals(formatFingerprint(), datum.formatFingerprint());
    }

    private Utxo findAnchorUtxo(byte[] policyId, byte[] scriptHash) {
        return findAnchorUtxo(utxoStateSupplier.get(), policyId, scriptHash);
    }

    private Utxo findAnchorUtxo(UtxoState utxoState, byte[] policyId, byte[] scriptHash) {
        if (policyId == null || policyId.length != 28 || scriptHash == null || scriptHash.length != 28)
            return null;
        if (utxoState == null)
            return null;
        String scriptAddress = AddressProvider.getEntAddress(
                Credential.fromScript(scriptHash), network).getAddress();
        String policyHex = HexUtil.encodeHexString(policyId);

        // Normal steady state follows the exact durable outpoint. The bounded
        // address scan is only discovery/recovery after that outpoint is spent
        // (or while adopting an identity), limiting public-address dust cost.
        Utxo exact = exactThreadUtxo(utxoState, ledger.metaString(META_ANCHOR_TX),
                ledger.metaLong(META_SCRIPT_OUT_INDEX, -1L), scriptAddress, policyHex);
        if (exact != null) {
            return exact;
        }
        exact = exactThreadUtxo(utxoState, ledger.metaString(META_SCRIPT_CANDIDATE_BASE_TX),
                ledger.metaLong(META_SCRIPT_CANDIDATE_BASE_INDEX, -1L),
                scriptAddress, policyHex);
        if (exact != null) {
            return exact;
        }
        for (int page = 1; page <= ANCHOR_UTXO_MAX_PAGES; page++) {
            List<Utxo> candidates = utxoState.getUtxosByAddress(
                    scriptAddress, page, ANCHOR_UTXO_PAGE_SIZE);
            for (Utxo candidate : candidates) {
                if (isThreadUtxo(candidate, scriptAddress, policyHex)) {
                    return candidate;
                }
            }
            if (candidates.size() < ANCHOR_UTXO_PAGE_SIZE) {
                return null;
            }
        }
        log.warn("Script-anchor: thread UTxO not found within {} outputs at {}; observation deferred",
                ANCHOR_UTXO_PAGE_SIZE * ANCHOR_UTXO_MAX_PAGES, scriptAddress);
        return null;
    }

    private Utxo exactThreadUtxo(UtxoState utxoState, String txHash, long index,
                                 String scriptAddress, String policyHex) {
        if (txHash == null || !txHash.matches("(?i)[0-9a-f]{64}")
                || index < 0L || index > Integer.MAX_VALUE) {
            return null;
        }
        Utxo candidate = utxoState.getUtxo(txHash, (int) index).orElse(null);
        return isThreadUtxo(candidate, scriptAddress, policyHex) ? candidate : null;
    }

    private boolean isThreadUtxo(Utxo candidate, String scriptAddress,
                                 String policyHex) {
        if (candidate == null || !scriptAddress.equals(candidate.address())
                || candidate.inlineDatum() == null || candidate.inlineDatum().length == 0) {
            return false;
        }
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        return candidate.assets() != null
                && candidate.assets().stream().anyMatch(asset ->
                        policyHex.equalsIgnoreCase(asset.policyId())
                                && BigInteger.ONE.equals(asset.quantity())
                                && (pinned == null || pinned.threadAssetNameHex().equalsIgnoreCase(
                                        asset.assetName() != null ? asset.assetName() : "")));
    }

    static final String PINNED_SEED_UNREADABLE = "the pinned seed could not be read from the anchor wallet's current view";
    static final String PINNED_SEED_MISSING = "the pinned seed is absent from the configured anchor wallet's current"
            + " view: verify the wallet address (anchor signing key) and the seed outpoint before concluding it was spent";

    /**
     * The wallet UTxO whose one-shot thread policy is the pinned one, whatever its size, from one
     * consistent read of the whole wallet (bounded only by the host's read-view limits). A read that
     * fails or is no longer current is {@value #PINNED_SEED_UNREADABLE}; only a complete, current
     * read without a match is {@value #PINNED_SEED_MISSING}.
     */
    private Utxo pinnedSeed() {
        UtxoState utxoState = utxoStateSupplier.get();
        if (utxoState == null) {
            throw new PinnedBootstrapRefusal("pinned-seed-unreadable", PINNED_SEED_UNREADABLE);
        }
        byte[] pinnedPolicy = profile.pinned().threadPolicyId();
        Utxo match = null;
        try (UtxoReadView view = utxoState.openUtxoReadView(walletAddress.getAddress(), false, false)) {
            for (Optional<Utxo> next = view.next(); next.isPresent(); next = view.next()) {
                Utxo candidate = next.get();
                PlutusV3Script policy = artifacts.threadPolicy(
                        HexUtil.decodeHexString(candidate.outpoint().txHash()), candidate.outpoint().index());
                if (Arrays.equals(AnchorScriptArtifacts.scriptHash(policy), pinnedPolicy)) {
                    match = candidate;
                    break;
                }
            }
            view.checkCurrent();
        } catch (RuntimeException unreadable) {
            throw new PinnedBootstrapRefusal("pinned-seed-unreadable", PINNED_SEED_UNREADABLE, unreadable);
        }
        if (match == null) {
            throw new PinnedBootstrapRefusal("pinned-seed-missing", PINNED_SEED_MISSING);
        }
        return match;
    }

    /**
     * Whether a build failed because the anchor wallet cannot pay: coin selection found too little for the fee
     * (and change) in the wallet. Bounded walk of the cause chain.
     */
    static boolean insufficientFunds(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getCause()) {
            if (current instanceof InsufficientBalanceException) {
                return true;
            }
        }
        return false;
    }

    private List<Utxo> usableWalletUtxos() {
        UtxoState utxoState = utxoStateSupplier.get();
        if (utxoState == null)
            throw new IllegalStateException("UTXO state unavailable — cannot select anchor inputs");
        return utxoState.getUtxosByAddress(walletAddress.getAddress(), 1, 50).stream()
                .filter(u -> u.lovelace() != null && u.lovelace().longValue() >= MIN_INPUT_LOVELACE)
                .filter(u -> u.assets() == null || u.assets().isEmpty())
                .filter(this::notPinnedSeed)
                .sorted(Comparator.comparing((Utxo u) -> u.lovelace()).reversed())
                .toList();
    }

    /** Outpoint and pinned policy → whether the outpoint derives the policy; bounded, as wallet outputs churn. */
    private final java.util.Map<String, Boolean> pinnedSeedChecks = new java.util.concurrent.ConcurrentHashMap<>();

    /** I74 (ADR-072): whether {@code utxo} is not the pinned identity's seed, which only the pinned bootstrap spends. */
    boolean notPinnedSeed(Utxo utxo) {
        AnchorProfileSettings.PinnedIdentity pinned = profile == null ? null : profile.pinned();
        if (pinned == null || utxo.outpoint() == null) return true;
        String key = utxo.outpoint().txHash() + "#" + utxo.outpoint().index() + "/"
                + HexUtil.encodeHexString(pinned.threadPolicyId());
        if (pinnedSeedChecks.size() > 1024) pinnedSeedChecks.clear();
        return !pinnedSeedChecks.computeIfAbsent(key, ignored -> Arrays.equals(AnchorScriptArtifacts.scriptHash(
                artifacts.threadPolicy(HexUtil.decodeHexString(utxo.outpoint().txHash()), utxo.outpoint().index())),
                pinned.threadPolicyId()));
    }

    private boolean carriesThreadToken(Value value, byte[] policyId) {
        if (value == null || value.getMultiAssets() == null)
            return false;
        String policyHex = HexUtil.encodeHexString(policyId);
        AnchorProfileSettings.PinnedIdentity pinned = profile.pinned();
        return value.getMultiAssets().stream()
                .anyMatch(ma -> policyHex.equalsIgnoreCase(ma.getPolicyId())
                        && ma.getAssets() != null
                        && ma.getAssets().stream().anyMatch(a -> BigInteger.ONE.equals(a.getValue())
                                && (pinned == null || pinned.threadAssetNameHex().equalsIgnoreCase(
                                        assetNameHex(a)))));
    }

    private static String assetNameHex(com.bloxbean.cardano.client.transaction.spec.Asset asset) {
        String hex = asset.getNameAsHex();
        if (hex == null) {
            return "";
        }
        return hex.startsWith("0x") || hex.startsWith("0X") ? hex.substring(2) : hex;
    }

    private TransactionBody deserializeBody(byte[] bodyBytes) {
        try {
            if (!CborStructurePreflight.accepts(bodyBytes, ANCHOR_TX_BODY_CBOR_LIMITS)) {
                return null;
            }
            DataItem item = CborSerializationUtil.deserialize(bodyBytes);
            return TransactionBody.deserialize((co.nstant.in.cbor.model.Map) item);
        } catch (Throwable failure) {
            logFailure("sign request body decode", failure);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Message codecs: [version, ...] CBOR arrays
    // ------------------------------------------------------------------

    /** Sign request v2 (ADR-059 D8g §7): {@code [2, body, policyId, scriptHash, auxData / null]}. */
    private record SignRequest(byte[] bodyBytes, byte[] policyId, byte[] scriptHash, byte[] auxData) {
    }

    private record SignatureReply(byte[] bodyHash, byte[] signature) {
    }

    /** Sign request v2 without auxiliary data (a heartbeat, or a chain without publication). */
    static byte[] encodeSignRequest(byte[] bodyBytes, byte[] policyId, byte[] scriptHash) {
        return encodeSignRequest(bodyBytes, policyId, scriptHash, null);
    }

    /** Sign request v2: {@code [2, body, policyId, scriptHash, auxData / null]}; v1 is gone. */
    static byte[] encodeSignRequest(byte[] bodyBytes, byte[] policyId, byte[] scriptHash, byte[] auxData) {
        try {
            Array array = new Array();
            array.add(new UnsignedInteger(SIGN_REQUEST_VERSION));
            array.add(new ByteString(bodyBytes));
            array.add(new ByteString(policyId));
            array.add(new ByteString(scriptHash));
            array.add(auxData == null ? SimpleValue.NULL : new ByteString(auxData));
            return CborSerializationUtil.serialize(array);
        } catch (Exception e) {
            throw new IllegalStateException("Sign request encoding failed", e);
        }
    }

    private SignRequest decodeSignRequest(byte[] body) {
        try {
            if (!CborStructurePreflight.accepts(body, ANCHOR_MESSAGE_CBOR_LIMITS)) {
                return null;
            }
            Array array = (Array) CborSerializationUtil.deserialize(body);
            List<DataItem> items = array.getDataItems();
            if (items.size() != 5) {
                return null;
            }
            long version = ((UnsignedInteger) items.get(0)).getValue().longValueExact();
            if (version != SIGN_REQUEST_VERSION)
                return null;
            byte[] bodyBytes = ((ByteString) items.get(1)).getBytes();
            byte[] policyId = ((ByteString) items.get(2)).getBytes();
            byte[] scriptHash = ((ByteString) items.get(3)).getBytes();
            DataItem aux = items.get(4);
            byte[] auxData;
            if (aux instanceof ByteString bytes) {
                auxData = bytes.getBytes();
                if (auxData.length == 0 || auxData.length > PublicationPointerV1.MAX_BYTES + 16) {
                    return null;
                }
            } else if (SimpleValue.NULL.equals(aux)) {
                auxData = null;
            } else {
                return null;
            }
            if (bodyBytes.length == 0 || policyId.length != 28 || scriptHash.length != 28) {
                return null;
            }
            return new SignRequest(bodyBytes, policyId, scriptHash, auxData);
        } catch (Throwable failure) {
            logFailure("sign request decode", failure);
            return null;
        }
    }

    static byte[] encodeSignature(byte[] bodyHash, byte[] signature) {
        try {
            Array array = new Array();
            array.add(new UnsignedInteger(1));
            array.add(new ByteString(bodyHash));
            array.add(new ByteString(signature));
            return CborSerializationUtil.serialize(array);
        } catch (Exception e) {
            throw new IllegalStateException("Signature reply encoding failed", e);
        }
    }

    private SignatureReply decodeSignature(byte[] body) {
        try {
            if (!CborStructurePreflight.accepts(body, ANCHOR_MESSAGE_CBOR_LIMITS)) {
                return null;
            }
            Array array = (Array) CborSerializationUtil.deserialize(body);
            List<DataItem> items = array.getDataItems();
            if (items.size() != 3) {
                return null;
            }
            long version = ((UnsignedInteger) items.get(0)).getValue().longValueExact();
            if (version != 1)
                return null;
            byte[] bodyHash = ((ByteString) items.get(1)).getBytes();
            byte[] signature = ((ByteString) items.get(2)).getBytes();
            if (bodyHash.length != 32
                    || signature.length != AppChainConfig.ED25519_SIGNATURE_BYTES) {
                return null;
            }
            return new SignatureReply(bodyHash, signature);
        } catch (Throwable failure) {
            logFailure("signature reply decode", failure);
            return null;
        }
    }

    /**
     * Publish a bounded, plugin-message-free health diagnostic. Callback
     * causes remain attached to synchronous exceptions where applicable, but
     * their text is never copied into status or routine logs.
     */
    /** Records a sanitized failure as {@code lastError}; returns that message (never re-read the shared field). */
    private String recordFailure(String phase, Throwable failure) {
        preserveInterruptAndRethrowProcessFatal(failure);
        String errorType = failure.getClass().getName();
        String message = "Script-anchor " + phase + " failed (errorType=" + errorType + ")";
        lastError = message;
        Throwable outcome = failure;
        try {
            log.warn("Script-anchor {} failed (errorType={})", phase, errorType);
        } catch (Throwable diagnosticFailure) {
            preserveInterrupt(diagnosticFailure);
            outcome = LifecycleFailures.merge(outcome, diagnosticFailure);
        }
        LifecycleFailures.rethrowIfProcessFatal(outcome);
        return message;
    }

    private void logFailure(String phase, Throwable failure) {
        preserveInterruptAndRethrowProcessFatal(failure);
        String errorType = failure.getClass().getName();
        Throwable outcome = failure;
        try {
            log.warn("Script-anchor {} failed (errorType={})", phase, errorType);
        } catch (Throwable diagnosticFailure) {
            preserveInterrupt(diagnosticFailure);
            outcome = LifecycleFailures.merge(outcome, diagnosticFailure);
        }
        LifecycleFailures.rethrowIfProcessFatal(outcome);
    }

    private static void preserveInterruptAndRethrowProcessFatal(Throwable failure) {
        LifecycleFailures.rethrowIfProcessFatal(failure);
        preserveInterrupt(failure);
    }

    private static void preserveInterrupt(Throwable failure) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private void logInfoSafely(String format, Object... arguments) {
        guardDiagnostic(() -> log.info(format, arguments));
    }

    private void logWarnSafely(String format, Object... arguments) {
        guardDiagnostic(() -> log.warn(format, arguments));
    }

    private static void guardDiagnostic(Runnable diagnostic) {
        try {
            diagnostic.run();
        } catch (Throwable failure) {
            LifecycleFailures.rethrowIfProcessFatal(failure);
            preserveInterrupt(failure);
        }
    }

    // ------------------------------------------------------------------

    private record PendingBootstrap(String txHash, byte[] policyId, byte[] scriptHash, long datumHeight,
                                    long submittedAt) {
    }

    /** Durable L1 fact: the bootstrap tx was seen as a valid transaction in L1 block {@code (l1Slot, l1BlockHash)}. */
    private record ObservedBootstrap(String txHash, byte[] policyId, byte[] scriptHash, long datumHeight,
                                     long l1Slot, byte[] l1BlockHash) {
        private static final int MAGIC = 0x59414232; // YAB2

        boolean sameAs(ObservedBootstrap other) {
            return other != null && datumHeight == other.datumHeight && l1Slot == other.l1Slot
                    && txHash.equals(other.txHash) && Arrays.equals(policyId, other.policyId)
                    && Arrays.equals(scriptHash, other.scriptHash) && Arrays.equals(l1BlockHash, other.l1BlockHash);
        }

        byte[] encode() {
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(bytes)) {
                    byte[] tx = txHash.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(MAGIC);
                    out.write(policyId);
                    out.write(scriptHash);
                    out.writeLong(datumHeight);
                    out.writeLong(l1Slot);
                    out.write(l1BlockHash);
                    out.writeInt(tx.length);
                    out.write(tx);
                }
                return bytes.toByteArray();
            } catch (IOException impossible) {
                throw new IllegalStateException("Observed bootstrap encoding failed", impossible);
            }
        }

        static ObservedBootstrap decode(byte[] encoded) {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded))) {
                if (in.readInt() != MAGIC) {
                    throw new IllegalArgumentException("Invalid observed bootstrap magic");
                }
                byte[] policyId = in.readNBytes(28);
                byte[] scriptHash = in.readNBytes(28);
                long datumHeight = in.readLong();
                long slot = in.readLong();
                byte[] l1BlockHash = in.readNBytes(32);
                int txLength = in.readInt();
                if (policyId.length != 28 || scriptHash.length != 28 || l1BlockHash.length != 32
                        || datumHeight < 0 || slot < 0 || txLength <= 0 || txLength > 1_024) {
                    throw new IllegalArgumentException("Invalid observed bootstrap");
                }
                byte[] tx = in.readNBytes(txLength);
                if (tx.length != txLength || in.read() != -1) {
                    throw new IllegalArgumentException("Invalid observed bootstrap");
                }
                return new ObservedBootstrap(new String(tx, StandardCharsets.UTF_8), policyId, scriptHash,
                        datumHeight, slot, l1BlockHash);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid observed bootstrap", failure);
            }
        }
    }

    private record PendingCosign(Transaction tx, byte[] bodyBytes, byte[] bodyHash, byte[] requestBody,
                                 Set<String> signerSetHex, Map<String, byte[]> signatures,
                                 long fromHeight, long toHeight, long startedAt) {
    }

    private record PendingSubmit(long fromHeight, long toHeight, String txHash, long submittedAt) {
    }

}
