package org.yanoproject.x.framework.api.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectResult;
import org.yanoproject.x.framework.api.appchain.observation.AppObservationEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationResult;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The developer-facing SPI of the Yano app-chain framework: a deterministic
 * state machine over opaque app messages (ADR app-layer/005 D10).
 * <p>
 * The framework supplies networking, ordering (sequencer + finality certs),
 * persistence, state commitment (MPF) and L1 anchoring; the application
 * supplies this transition function. The message {@code body} is an opaque
 * blob — this is the only layer that interprets it.
 * <p>
 * Determinism contract: {@link #apply} is invoked exactly once per finalized
 * block, in height order, on every member node, and must produce identical
 * writes everywhere. All writes commit atomically with the block and the
 * state root.
 * <p>
 * <b>Forbidden inside {@code apply()}</b> — a nondeterministic machine stalls
 * its chain (followers reject the state root): wall-clock time
 * ({@code System.currentTimeMillis}, {@code Instant.now} — use
 * {@code block.timestamp()}), randomness, network or file I/O,
 * environment/system-property reads, iteration over unordered collections
 * ({@code HashMap}/{@code HashSet} — use ordered ones), and locale/charset
 * dependent or library-default serialization. Verify custom machines with the
 * conformance harness ({@code StateMachineConformance} in yano-runtime)
 * before deploying (ADR app-layer/008.1 I1.6).
 */
public interface AppStateMachine {

    /** Stable identifier of this state machine implementation (e.g. "ordered-log"). */
    String id();

    /** Optional pure command kernel for atomic composition; standalone apply remains the entry point. */
    default Optional<TransitionKernel<?, ?>> transitionKernel() {
        return Optional.empty();
    }

    /** Called once before the first block is applied / on node start. */
    default void init(AppStateReader state, AppChainInfo info) {
    }

    /**
     * Mempool admission — fast, side-effect free, may run concurrently.
     * Envelope integrity/auth/membership have already been verified.
     */
    default AdmissionResult validate(AppMessage message) {
        return AdmissionResult.accept();
    }

    /**
     * Height- and state-aware mempool admission for the next candidate block.
     * <p>
     * The runtime invokes this overload before pooling local submissions and
     * again while selecting a proposal, with the
     * committed state at {@code candidateHeight - 1}. Versioned state machines
     * should override it when the valid topic or payload set changes at an
     * activation height. Local admission is advisory: a subsequent candidate
     * may see different state. Implementations must be side-effect free and
     * safe for concurrent invocation, and must not retain the supplied reader.
     * <p>
     * On local submission the envelope is provisional: its chain, topic,
     * sender, expiry and body are final, but its message id, sender-seq and
     * signature are placeholders, because the seq is assigned only after
     * admission (ADR 008.1.1 I1.2a). Admission must not depend on them; proposal
     * selection passes the signed envelope.
     */
    default AdmissionResult validateForBlock(
            AppMessage message,
            long candidateHeight,
            AppStateReader committedState
    ) {
        return validate(message);
    }

    /**
     * Admission with the committed tip's timestamp (ADR-059 §7 framework addition 16). The runtime calls this
     * overload on local submission and proposal selection, and a composite calls it for its components; the
     * default forwards to {@link #validateForBlock(AppMessage, long, AppStateReader)}, so a machine overrides it
     * only to use {@link AdmissionContext#tipTimestampMs()}, for example to refuse a message that has already
     * expired at the tip. Same contract as that overload: advisory, side-effect free, safe for concurrent use,
     * and the reader must not be retained.
     */
    default AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
        return validateForBlock(message, context.candidateHeight(), context.committedState());
    }

    /**
     * Local operator admission for one member-signed reserved-topic command.
     * Ordinary {@link AppChainGateway#submit(String, byte[])} never reaches
     * this hook. Implementations must fail closed; the runtime calls it before
     * signing or diffusing a privileged system message.
     */
    default AdmissionResult validatePrivilegedSystemSubmission(String topic, byte[] body) {
        return AdmissionResult.reject("Privileged state-machine system messages are unsupported");
    }

    /** Cached, off-consensus operational diagnostics; never used for validity. */
    default java.util.Map<String, Object> operationalStatus() {
        return java.util.Map.of();
    }

    /**
     * Node-local proof-retention floor: the lowest committed height whose state proofs this application needs nodes
     * to keep serving, read from {@code committedState} alone, or empty for none (the default). While it is present,
     * a node's MPF proof pruning (the scheduled pass and operator pruning alike) keeps every proof from that height
     * on, whatever its own retention settings say; a floor at or below 0 keeps everything. It is read before every
     * prune and never enters consensus, chain identity or the settings digest. An application should name a floor
     * only while the state above it stays bounded (for example once it refuses new intents), and must answer from
     * committed state, cheaply and without side effects.
     *
     * <p>It is called before a prune and again while the node holds its authenticated-state lock, just before
     * anything is deleted (no block can commit meanwhile). It must therefore read committed state only through the
     * supplied {@code committedState} reader, and must not call back into the node (queries, submissions, proofs or
     * other runtime APIs), block, or wait on another thread: any of these can deadlock the node.</p>
     */
    default java.util.OptionalLong proofRetentionFloor(AppStateReader committedState) {
        return OptionalLong.empty();
    }

    /**
     * ADR-059 §7 framework addition 15: how long this machine needs its outcome records kept, read from committed
     * state. Empty (the default) means no opinion: the machine emits no outcomes, or does not care.
     * {@link OutcomeKeys#FOREVER} keeps them forever; any other
     * value is a retention in milliseconds, measured from each block's timestamp.
     *
     * <p>The value must be a genesis constant: fixed for the chain's life. The framework reads it at the start of
     * every block from the outer machine (the one the runtime drives) and prunes at most
     * {@value OutcomeKeys#MAX_PRUNED_PER_BLOCK} expired root
     * leaves a block. Wrappers forward it; a composite returns the largest value its components declare, because
     * one leaf holds every component's records of a block. A component never prunes {@code ~ox/} itself.</p>
     */
    default OptionalLong outcomeRetentionMs(AppStateReader committed) {
        return OptionalLong.empty();
    }

    /**
     * ADR-059 §7 framework addition 13: the disclosure rules of this machine's published state, fixed by code and
     * genesis. An entry whose key matches a rule is published in full; every other entry is redacted to its path
     * and value hash. Empty by default: everything is redacted. Wrappers forward it; a composite names each
     * component's rules with the component id. Only chains that publish state use it.
     *
     * <p>The rules affect consensus: a composite profile change compares them, so they must be identical on every
     * node for a given component descriptor, like {@link #outcomeRetentionMs}.</p>
     *
     * <p>Every entry a rule matches is published in full, so it must fit the format's bounds: a key of at most
     * 1,024 bytes and a value of at most 16 MiB ({@code state-publication-v1.cddl}). The exporter refuses an export
     * that meets a larger disclosed entry, naming its key. Redacted entries have no such bound.</p>
     */
    default List<DisclosureRule>
    publicStatePrefixes() {
        return List.of();
    }

    /**
     * ADR-059 D8g §7 (framework addition 14): the genesis {@code checkpoint-interval-blocks} ({@code K}) of this
     * machine's published state. An advance from the anchored height {@code s} to {@code n} makes {@code n}'s root a
     * checkpoint root when {@code floor(n / K) > floor(s / K)}. Empty by default: the chain publishes no checkpoints.
     * It must be a genesis constant. Wrappers forward it; a composite names the smallest value its components declare.
     */
    default OptionalLong publicationCheckpointIntervalBlocks() {
        return OptionalLong.empty();
    }

    /**
     * ADR-059 D8g §7 (trigger c): the height the anchor leader of a publishing chain should anchor next, before it
     * catches up to its tip, read from committed state; empty by default. A height at or below
     * {@code anchoredHeight}, or above the committed tip, is ignored. The leader still caps the change set at its step
     * cap, so a hint never makes an advance larger. For example, a ledger whose anchored status is paused while its
     * committed status is active names the resume height, the smallest advance that clears the pause.
     *
     * <p>Node-local: it never enters consensus. It must read state only through {@code committedState} (the tip) and
     * {@code anchoredState} (the state at {@code anchoredHeight}), cheaply and without side effects, and must not block
     * or call back into the node. A non-empty hint also drives the mandatory page "anchored PAUSED while committed
     * ACTIVE" ({@code anchor.anchoredPausedWhileCommittedActive}) on every member.</p>
     */
    default OptionalLong anchorTargetHint(AppStateReader committedState, AppStateReader anchoredState,
                                          long anchoredHeight) {
        return OptionalLong.empty();
    }

    /**
     * ADR-066 D8, framework item 6: whether this machine holds custody liabilities (balances owed to users) and may
     * name a {@link #proofRetentionFloor}. A composite never retires such a component: an ADR-015 profile change that
     * removes or ends it is refused, so its floor and its liabilities never leave the profile. False by default.
     *
     * <p>The value affects consensus: it decides whether a profile change is refused, so it must be identical on
     * every node for a given component descriptor, like {@link #outcomeRetentionMs}.</p>
     */
    default boolean retainsCustody() {
        return false;
    }

    /**
     * ADR-066 D8, framework item 5: the fewest effects per block this machine needs to make progress, as constructed
     * (for example one settlement batch per block on a chain with effects). A composite refuses a component whose
     * {@code maxEffectsPerBlock} is below it at profile construction. 0 by default: the machine emits no effects it
     * depends on.
     */
    default int requiredEffectsPerBlock() {
        return 0;
    }

    /**
     * ADR-067 D2: whether {@link #apply} may use the block's parallel executor
     * ({@link AppBlockExecutionContext#parallelExecutor()}), and which keys are commit-only. {@code SERIAL} by default:
     * the machine never receives an executor and runs exactly as before.
     *
     * <p>The value is node-local behavior with no consensus meaning: it is not part of {@link #capabilityManifest()}
     * or any digest, and a machine must produce the same result with and without the executor.</p>
     */
    default ParallelExecutionSupport parallelExecution() {
        return ParallelExecutionSupport.SERIAL;
    }

    /** Immutable application/composition discovery data; never used as mutable health state. */
    default AppCapabilityManifest capabilityManifest() {
        return AppCapabilityManifest.application(id());
    }

    /** Data-only typed proof contracts contributed by this application profile. */
    default java.util.List<ProofSubjectProvider>
    proofSubjectProviders() {
        return List.of();
    }

    /** Authenticated snapshot series this machine can populate when enabled by the chain. */
    default java.util.List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
        return List.of();
    }

    /** Incremental source-commitment verifiers for every declared snapshot series. */
    default java.util.List<AuthenticatedSnapshotSourceCommitmentV1> authenticatedSnapshotSourceCommitments() {
        return List.of();
    }

    /**
     * Deterministic transition with block-scoped, replayable inputs and effect
     * emission (ADR-031). This is the only execution entry point.
     * <p>
     * {@code effects.emit(...)} records intent as consensus data — it never
     * performs I/O. Everything forbidden in {@code apply()} remains forbidden
     * here; emission must be a pure function of {@code (context, committed
     * state)}, and emission-logic changes MUST be height-gated
     * (ADR app-layer/010.1, {@code ActivationSchedule}).
     */
    void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects);

    /**
     * Observation-aware deterministic transition. Existing machines remain
     * source and binary compatible through this default bridge.
     */
    default void apply(
            AppBlockExecutionContext context,
            AppStateWriter writer,
            AppEffectEmitter effects,
            AppObservationEmitter observations
    ) {
        apply(context, writer, effects);
    }

    /**
     * Deterministic callback when a consensus-incorporated effect outcome
     * commits (ADR app-layer/010 F8/F9): a member-attested {@code ~fx/result}
     * the framework interpreter accepted, or a deterministic EXPIRED
     * transition from the expiry sweep. Runs inside block application, before
     * this block's app messages are applied; writes join the same atomic
     * commit. Same determinism contract as {@code apply()}. Default: no-op.
     */
    default void onEffectResult(
            AppBlockExecutionContext context,
            EffectResult result,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
    }

    /**
     * Observation-aware effect callback. One block-scoped observation emitter
     * is shared by every framework callback and {@link #apply} invocation.
     */
    default void onEffectResult(
            AppBlockExecutionContext context,
            EffectResult result,
            AppStateWriter writer,
            AppEffectEmitter effects,
            AppObservationEmitter observations
    ) {
        onEffectResult(context, result, writer, effects);
    }

    /**
     * Deterministic callback for one consensus-incorporated observation result.
     * Cancellation is audit-only in v1 and does not invoke this callback.
     */
    default void onObservationResult(
            AppBlockExecutionContext context,
            ObservationResult result,
            AppStateWriter writer,
            AppEffectEmitter effects,
            AppObservationEmitter observations
    ) {
    }

    /**
     * Query a root-fixed snapshot of committed state outside deterministic
     * block execution. This callback is off-consensus: it must be read-only,
     * must not emit effects or mutate state-machine fields, and may overlap a
     * later {@link #apply} on another thread. Its payload must be a function
     * only of {@code path}, {@code params}, and the supplied snapshot; external
     * I/O, wall-clock time, and randomness would not be root-attested. The
     * supplied reader is valid only for the dynamic extent of this callback and
     * must not be retained. Its
     * {@link AppQueryContext#committedHeight()}, {@link AppStateReader#stateRoot()}
     * and every {@link AppStateReader#get(byte[])} read refer to the same
     * committed snapshot and never advance while the query runs, even when
     * later blocks commit concurrently.
     *
     * <p>The runtime bounds request/response size, concurrency and execution
     * time. Implementations must still avoid unbounded CPU or retained work:
     * timing out a caller interrupts the callback, but its generation remains
     * alive until the callback actually exits. Child work that survives this
     * method is forbidden; the host cannot safely manage arbitrary threads
     * created by an in-process plugin.</p>
     *
     * <p>A plugin may deliberately throw {@link AppQueryException} only with
     * {@link AppQueryException.Code#UNSUPPORTED} for an unknown query path or
     * {@link AppQueryException.Code#INVALID_REQUEST} for invalid parameters.
     * Other reason codes are host-owned; unexpected plugin failures are
     * redacted and mapped to {@link AppQueryException.Code#FAILED}.</p>
     *
     * <p>The default reports {@code UNSUPPORTED}.</p>
     */
    default byte[] query(String path, byte[] params, AppQueryContext state) {
        throw new AppQueryException(AppQueryException.Code.UNSUPPORTED,
                "committed query not supported by " + id());
    }

    /**
     * Admission verdict for {@link #validate}.
     *
     * <p>A rejection carries a reason, which remote callers see only as a bounded symbolic code, and optional
     * structured details (bloxbean/yano#153). Details are advisory diagnostics for local ingress; they never affect
     * consensus. {@link AppSubmissionRejectedException} keeps only allowlisted, grammar-checked details, so a plugin
     * cannot echo arbitrary text to a client through them.
     */
    final class AdmissionResult {
        /** Maximum detail entries retained from a rejection's details map. */
        public static final int MAX_DETAILS = 16;
        private static final AdmissionResult ACCEPTED = new AdmissionResult(true, null, Map.of());

        private final boolean accepted;
        private final String reason;
        private final Map<String, Object> details;

        private AdmissionResult(boolean accepted, String reason, Map<String, Object> details) {
            this.accepted = accepted;
            this.reason = reason;
            this.details = details;
        }

        public static AdmissionResult accept() {
            return ACCEPTED;
        }

        public static AdmissionResult reject(String reason) {
            return new AdmissionResult(false, reason, Map.of());
        }

        /**
         * Rejects with a symbolic reason and structured details, for example a rule id and its deny code. The
         * reason stays the code; details are not parsed from it. At most {@link #MAX_DETAILS} visited entries are
         * considered, and only those with a text key and a {@code String}, {@code Long}, {@code Integer},
         * {@code Short} or {@code Byte} value are retained, so no plugin-defined object is carried across the plugin
         * boundary. Retained values are not otherwise checked; {@link AppSubmissionRejectedException} applies the
         * allowlist and grammars before anything reaches a client.
         *
         * @param reason symbolic code, {@code [A-Z_]{1,32}} to be shown to remote callers
         * @param details detail values by key; {@code null} means none
         */
        public static AdmissionResult reject(String reason, Map<String, ?> details) {
            Map<String, Object> copy = new LinkedHashMap<>();
            if (details != null) {
                Iterator<? extends Map.Entry<String, ?>> entries = details.entrySet().iterator();
                for (int visited = 0; visited < MAX_DETAILS && entries.hasNext(); visited++) {
                    Map.Entry<String, ?> entry = entries.next();
                    if (entry == null) continue;
                    Object value = entry.getValue();
                    if (entry.getKey() instanceof String key && (value instanceof String || value instanceof Long
                            || value instanceof Integer || value instanceof Short || value instanceof Byte)) {
                        copy.put(key, value);
                    }
                }
            }
            return new AdmissionResult(false, reason, Collections.unmodifiableMap(copy));
        }

        public boolean isAccepted() {
            return accepted;
        }

        public String reason() {
            return reason;
        }

        /**
         * The rejection's retained details, not yet checked against the allowlist or grammars; empty for an
         * acceptance or a reason-only rejection.
         */
        public Map<String, Object> details() {
            return details;
        }
    }
}
