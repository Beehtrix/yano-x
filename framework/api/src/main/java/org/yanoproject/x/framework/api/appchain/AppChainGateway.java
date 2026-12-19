package org.yanoproject.x.framework.api.appchain;

import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.EffectProofLookup;
import org.yanoproject.x.framework.api.appchain.effects.EffectView;
import org.yanoproject.x.framework.api.appchain.effects.PendingEffect;
import org.yanoproject.x.framework.api.appchain.evidence.EvidenceBundle;
import org.yanoproject.x.framework.api.appchain.evidence.MessageInclusionProof;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;
import org.yanoproject.x.framework.api.appchain.proof.MessageProofPackageV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectDescriptorV1;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.proof.StateClaimProofPackageV1;
import org.yanoproject.x.framework.api.appchain.proof.TypedProofResultV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotPage;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotProofBundleV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorV1;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateIntegrityReport;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateProofEnvelope;
import org.yanoproject.x.framework.api.appchain.topics.TopicNames;
import org.yanoproject.x.framework.api.appchain.topics.TopicPolicyProof;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.proofs.commitment.FinalizedAppCommitmentV1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Role interface for interacting with this node's app chain: submit opaque
 * application messages for diffusion across the app group and observe what
 * has been received. Sequencing/ledger APIs are added by the app-chain
 * milestones that follow the transport layer (M2+ of ADR app-layer/005).
 */
public interface AppChainGateway {

    /** The chain this node participates in. */
    String chainId();

    /**
     * Sign and submit an opaque message body for diffusion to the app group.
     * When sequencing is enabled, local application admission uses the next candidate height and a coherent
     * committed-state snapshot before retaining or relaying the message. An
     * accepted ID is not a guarantee of inclusion or application success: the
     * eventual candidate rechecks admission and application execution may fail.
     *
     * @param topic sub-stream within the chain; null or "" = default topic
     * @param body  opaque application payload
     * @return the content-derived message id (hex)
     * @throws AppSubmissionRejectedException if local application admission rejects the message
     * @throws PoolFullException if the local pending pool cannot retain the message, or holds its local submission
     *                           limit ({@code pool.local-submit-limit-percent}, ADR app-layer/008.1.1 I1.2b)
     */
    String submit(String topic, byte[] body);

    /** Queue a canonical, externally signed observation report; never an ordinary app message. */
    default String submitObservationReport(byte[] report) {
        throw new IllegalStateException("External observation ingress is unavailable");
    }

    /** Best-effort local acquisition hint; never creates work or changes committed scheduling. */
    default void wakeObservation(byte[] subscriptionId) {
        throw new IllegalStateException("Observation wake hints unavailable");
    }

    /**
     * Validate and member-sign a state-machine-owned reserved-topic command.
     * Exposed only through privileged operator surfaces; implementations fail
     * closed unless the selected machine explicitly accepts the exact topic
     * and body.
     */
    default String submitPrivilegedSystemMessage(String topic, byte[] body) {
        throw new IllegalStateException("Privileged state-machine commands are unavailable");
    }

    /** Dry-run the same local validation performed before privileged submission. */
    default void validatePrivilegedSystemMessage(String topic, byte[] body) {
        throw new IllegalStateException("Privileged state-machine commands are unavailable");
    }

    /** Cached state-machine operational diagnostics, excluding secret detail. */
    /**
     * Submit a topic-governance command (ADR app-layer/039 D5) on {@code ~governance/topics}, signed by this
     * member through the privileged path; it is approved once the chain's consensus threshold of distinct
     * members submit the identical command within the approval window.
     *
     * @return the message id
     */
    default String submitTopicGovernance(byte[] command) {
        throw new UnsupportedOperationException("Topic governance is unavailable");
    }

    /** Run typed topic-registry reads against one committed state snapshot (ADR app-layer/039 D15). */
    default <T> T readTopics(Function<TopicState, T> read) {
        throw new UnsupportedOperationException("Topic registry reads are unavailable");
    }

    /**
     * {@code topic-policy-v1} (ADR app-layer/039 D15): key proofs, against the committed root of block
     * {@code height - 1}, of everything that decides the topic's effective outcome for block {@code height};
     * empty while that state is not retained. Block 1 has no committed parent state and no proof.
     */
    default java.util.Optional<TopicPolicyProof> topicPolicyProof(String topic, long height) {
        if (height < 2) {
            throw new IllegalArgumentException("height must be at least 2 (block 1 has no committed parent state)");
        }
        if (!TopicNames.isValidTopic(topic)) {
            throw new IllegalArgumentException("not a valid topic");
        }
        List<TopicPolicyProof.KeyProof> proofs = new ArrayList<>();
        StateProof proof = null;
        for (byte[] key : TopicPolicyProof.requiredKeys(topic)) {
            java.util.Optional<StateProofEnvelope> envelope = stateProofEnvelopeAtHeight(height - 1, key);
            if (envelope.isEmpty()) {
                return java.util.Optional.empty();
            }
            proof = envelope.get().proof();
            proofs.add(new TopicPolicyProof.KeyProof(key, proof.presence().name(), proof.value(), proof.nativeProof()));
        }
        return java.util.Optional.of(new TopicPolicyProof(topic, height, proof.snapshot().identity().profile().id(),
                proof.snapshot().stateRoot(), proofs));
    }

    default Map<String, Object> stateMachineStatus() {
        return Map.of();
    }

    /** Most recently accepted messages (local + peer), newest last. */
    List<ReceivedAppMessage> recentMessages(int limit);

    /** Counters for status/diagnostics (received, relayed, rejected, peers-connected...). */
    Map<String, Object> status();

    // ------------------------------------------------------------------
    // Sequenced ledger (available when sequencing is enabled — M2+)
    // ------------------------------------------------------------------

    /** Height of the last finalized app block (0 = none yet). */
    long tipHeight();

    /** Finalized block at the given height, if present. */
    java.util.Optional<AppBlock> block(long height);

    /**
     * The message under {@code messageId} in the finalized block at {@code height}, read without decoding the
     * block's other messages (a lookup by id); empty when no block is stored at that height.
     */
    java.util.Optional<org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec.MessageLookup> blockMessage(
            long height, byte[] messageId);

    /**
     * Export a destination-independent commitment to an already finalized local block.
     * Empty when the block or genesis identity is unavailable. This envelope does not
     * itself prove finality: external verifiers still need the certificate/evidence and
     * independently trusted chain context. Export never publishes to an L1 or mutates history.
     */
    default Optional<FinalizedAppCommitmentV1> finalizedCommitment(long height) {
        if (height < 1) throw new IllegalArgumentException("height must be positive");
        Optional<StateCommitmentIdentity> identity = stateCommitmentIdentity();
        if (identity.isEmpty()) return Optional.empty();
        return block(height).map(block -> {
            if (block.height() != height || !chainId().equals(block.chainId())) {
                throw new IllegalStateException("Finalized block does not belong to the requested chain/height");
            }
            StateCommitmentIdentity pinned = identity.orElseThrow();
            return new FinalizedAppCommitmentV1(block.chainId(), pinned.profile().id(),
                    pinned.profile().formatFingerprint(), pinned.genesisId(),
                    block.consensusContextDigest(), block.height(),
                    AppBlockCodec.blockHash(block), block.stateRoot());
        });
    }

    /** State commitment root after the last finalized block (32 zero bytes if none). */
    byte[] stateRoot();

    /** Committed state value for a key, if present. */
    java.util.Optional<byte[]> stateValue(byte[] key);

    /** Native profile-specific inclusion or exclusion proof against the committed root. */
    java.util.Optional<byte[]> stateProof(byte[] key);

    /** Genesis-selected authenticated-state identity used by this chain generation. */
    default java.util.Optional<StateCommitmentIdentity> stateCommitmentIdentity() {
        return java.util.Optional.empty();
    }

    /** Profile-tagged proof bound to the exact finalized block and certificate. */
    default java.util.Optional<StateProofEnvelope> stateProofEnvelope(byte[] key) {
        return java.util.Optional.empty();
    }

    /** Historical profile-tagged proof while the backend retains the required state. */
    default java.util.Optional<StateProofEnvelope> stateProofEnvelopeAtHeight(
            long height, byte[] key) {
        return java.util.Optional.empty();
    }

    /** Compact inclusion path from a finalized message id to its block's messages root. */
    default java.util.Optional<MessageInclusionProof> messageInclusionProof(byte[] messageId) {
        return java.util.Optional.empty();
    }

    /** Portable ADR-037 package assembled from retained proof paths. */
    default java.util.Optional<MessageProofPackageV1>
    messageProofPackage(byte[] messageId) {
        return java.util.Optional.empty();
    }

    /** Effective manifest-bound, data-only typed subject descriptors. */
    default java.util.List<ProofSubjectDescriptorV1>
    proofSubjects() {
        return java.util.List.of();
    }

    /** Resolve, prove, decode, and evaluate one subject at an immutable view. */
    default TypedProofResultV1 proofSubjectProof(
            String subjectId,
            Map<String, String> coordinates,
            ProofSubjectProvider.ProofView view,
            ProofSubjectProvider.ClaimRequest claim) {
        throw new UnsupportedOperationException("Typed proof subjects are unavailable");
    }

    /** Export a portable state-claim package; importers must recompute its verdict. */
    default StateClaimProofPackageV1
    stateClaimProofPackage(
            String subjectId,
            Map<String, String> coordinates,
            ProofSubjectProvider.ProofView view,
            ProofSubjectProvider.ClaimRequest claim) {
        var typed = proofSubjectProof(subjectId, coordinates, view, claim);
        byte[] value = typed.proof().proof().value();
        var anchor = view != null && view.kind()
                == ProofSubjectProvider.ProofView.Kind
                .LATEST_CONFIRMED_ANCHOR ? latestAnchorCommitment().orElse(null) : null;
        return new StateClaimProofPackageV1(
                StateClaimProofPackageV1.SCHEMA,
                typed.descriptor(), typed.normalizedCoordinates(), typed.claim(), value,
                typed.proof(), null, anchor, Map.of(
                "serverClaimResult", typed.claimResult() == null
                        ? "NOT_REQUESTED" : typed.claimResult().satisfied(),
                "authoritative", false));
    }

    /** Bounded integrity result for the selected authenticated-state backend. */
    default java.util.Optional<StateIntegrityReport> stateIntegrity() {
        return java.util.Optional.empty();
    }

    /** Oldest finalized height for which this node can currently build a proof. */
    default long oldestProvableHeight() {
        return 0;
    }

    /**
     * Whether this node holds the trie version of {@code height} (ADR-071 D9): inside its window, or an anchored
     * height it keeps below the window. A history route answers {@code STATE_PRUNED} for a height it does not hold.
     */
    default boolean stateRetained(long height) {
        return height >= Math.max(1, oldestProvableHeight());
    }

    /**
     * The first height whose message ids and outcome records this node holds (ADR-071 D9); {@code 1} unless its
     * storage tier ({@code prune-history}) has dropped older history. A miss below it is answered {@code PRUNED}.
     */
    default long historyRetainedFrom() {
        return 1;
    }

    /**
     * Where an {@code appchain history serve} for this chain answers (ADR-076 D8, Q8: the node-local
     * {@code storage.history.public-url}); a history route adds it to {@code STATE_PRUNED}. Empty when none is set.
     */
    default java.util.Optional<String> stateHistoryPublicUrl() {
        return java.util.Optional.empty();
    }

    /**
     * The first height whose block still carries its message bodies on this node (ADR-071 D9): above both the body
     * and the history prune cursors; {@code 1} unless the node is in the {@code prune-history} tier or sets
     * {@code storage.history.archive-bodies}, which strips the bodies its archive holds. Below it a finalized
     * message's content is gone from this node's ledger. The {@code prune-history} pass strips bodies just before it
     * drops ids, so for a moment a message's id and position may still be known without its content.
     */
    default long bodiesRetainedFrom() {
        return 1;
    }

    /** Operationally prune authenticated-state proof history below a retained height. */
    default int pruneStateProofsBefore(long retainFromHeight) {
        throw new UnsupportedOperationException("Authenticated-state pruning is unavailable");
    }

    /** Enabled authenticated-snapshot series and their latest committed snapshots. */
    default AuthenticatedSnapshotPage
    authenticatedSnapshots(String seriesId, String cursor, int limit) {
        throw new UnsupportedOperationException("Authenticated snapshot catalog is unavailable");
    }

    /** One immutable authenticated-snapshot descriptor. */
    default java.util.Optional<SnapshotDescriptorV1>
    authenticatedSnapshot(String seriesId, long sequence) {
        return java.util.Optional.empty();
    }

    /** Anchored nested proof. Implementations never restore missing local data on this path. */
    default java.util.Optional<AuthenticatedSnapshotProofBundleV1> authenticatedSnapshotProof(
            String seriesId, long sequence, byte[] canonicalKey) {
        return java.util.Optional.empty();
    }

    /** Exact retained confirmed-anchor height, or latest when {@code anchorHeight} is null. */
    default java.util.Optional<AuthenticatedSnapshotProofBundleV1> authenticatedSnapshotProof(
            String seriesId, long sequence, byte[] canonicalKey, Long anchorHeight) {
        return anchorHeight == null ? authenticatedSnapshotProof(seriesId, sequence, canonicalKey)
                : java.util.Optional.empty();
    }

    /** Node-local online/archive/build status; never part of consensus identity. */
    default Map<String, Object> authenticatedSnapshotStatus() {
        return Map.of("enabled", false);
    }

    /** Run CPU/memory-heavy bundle verification under the chain's proof admission limit. */
    default <T> T withAuthenticatedSnapshotVerificationPermit(
            java.util.function.Supplier<T> operation) {
        return java.util.Objects.requireNonNull(operation, "operation").get();
    }

    /** Start a bounded node-local archive/restore/evict job and return its id. */
    default String authenticatedSnapshotAdmin(
            String operation, String seriesId, long sequence,
            String idempotencyKey, boolean evictAfterArchive) {
        throw new UnsupportedOperationException("Authenticated snapshot administration is unavailable");
    }

    /** Same operation with a non-secret authenticated principal identifier for durable audit. */
    default String authenticatedSnapshotAdmin(
            String operation, String seriesId, long sequence,
            String idempotencyKey, boolean evictAfterArchive, String principalId) {
        return authenticatedSnapshotAdmin(
                operation, seriesId, sequence, idempotencyKey, evictAfterArchive);
    }

    /** Bounded node-local snapshot jobs, newest first. */
    default List<Map<String, Object>> authenticatedSnapshotJobs(int limit) {
        return List.of();
    }

    /** One node-local snapshot job. */
    default java.util.Optional<Map<String, Object>> authenticatedSnapshotJob(String jobId) {
        return java.util.Optional.empty();
    }

    /**
     * Newest anchor this node has confirmed on L1, bound back to the exact
     * finalized app block and state root held in its ledger.
     */
    default java.util.Optional<AppAnchorCommitment> latestAnchorCommitment() {
        return java.util.Optional.empty();
    }

    /** One exact retained L1-confirmed anchor height. */
    default java.util.Optional<AppAnchorCommitment> anchorCommitment(long height) {
        return java.util.Optional.empty();
    }

    /**
     * Run the configured state machine's bounded read hook against one
     * root-fixed committed-state snapshot (ADR app-layer/011.3 gate A).
     * Implementations execute plugin code away from the consensus executor.
     */
    default AppQueryResult query(String path, byte[] request) {
        throw new AppQueryException(AppQueryException.Code.UNAVAILABLE,
                "App-chain query service is unavailable");
    }

    /** Height at which a message id was finalized, if it was. */
    java.util.Optional<Long> messageHeight(byte[] messageId);

    /**
     * This node's view of a message id that is not finalized under that id (ADR app-layer/008.1.1, I1.2b): still
     * pending, re-sequenced under a new id, or dropped as stale. Empty when the node knows nothing about the id.
     * Pending state lives in memory only and does not survive a restart of this node.
     */
    default java.util.Optional<PendingMessageStatus> pendingMessageStatus(byte[] messageId) {
        return java.util.Optional.empty();
    }

    /**
     * Subscribe to finalized blocks (APP_FINAL). The listener is invoked once
     * per block, in height order, on a framework thread — keep it fast and
     * never block; offload heavy work. Close the returned handle to
     * unsubscribe. Used by SSE streaming, webhook sinks and connectors
     * (ADR app-layer/006 E3.1).
     */
    AutoCloseable subscribeFinalized(FinalizedBlockListener listener);

    /**
     * Build portable verification material for a finalized message (ADR
     * app-layer/006 E3.4): its block(s), the bundle-claimed member key set, and
     * — when anchored — the L1 anchor reference and prev-hash chain to it.
     * Authenticity requires an independently trusted chain/member/threshold
     * context and independent verification of the exact Cardano anchor output.
     * Empty if the message id is unknown/not finalized.
     */
    java.util.Optional<EvidenceBundle> evidence(byte[] messageId);

    /**
     * Create an atomic ledger snapshot for fast member onboarding
     * (ADR app-layer/006 E5.3). Copy the resulting directory to a new node's
     * app-chain ledger path to restore full state without replay.
     *
     * @param snapshotPath a fresh (non-existent) directory
     * @return the tip height captured in the snapshot
     */
    long snapshot(String snapshotPath);

    /**
     * Replay finalized blocks from an archive ledger (ADR-071 D9): a node restored from a snapshot applies the
     * archive's blocks above its tip through the catch-up path, which verifies each block's chain, certificate and
     * re-executed state root, so the replay reproduces the same roots, entries and outcome records (I13). The source
     * is opened read-only: an archive node's snapshot or a stopped archive store.
     *
     * @param sourcePath the archive ledger directory
     * @param toHeight   the last height to replay; 0 replays to the archive's tip
     * @return what was replayed
     * @throws IllegalStateException when the archive has no replayable block at the next height or a block is
     *                               rejected
     */
    default ArchiveReplay replayFromArchive(String sourcePath, long toHeight) {
        throw new UnsupportedOperationException("Archive replay is not available on this node");
    }

    /**
     * The result of {@link #replayFromArchive}: this node holds the archive's blocks through {@code toHeight}, the
     * target, checked by hash; {@code blocks} counts heights {@code fromHeight..toHeight} ({@code 0} when the node
     * already held the target).
     */
    record ArchiveReplay(long fromHeight, long toHeight, long blocks, long elapsedMillis) {
    }

    // ------------------------------------------------------------------
    // Query surface (ADR app-layer/006 E3.3)
    // ------------------------------------------------------------------

    /**
     * Finalized messages on a topic, ascending by (height, index), starting at
     * {@code fromHeight}. Indexed from the moment the node runs a build with the
     * query index (blocks finalized before the upgrade are not indexed).
     */
    List<MessageRef> messagesByTopic(String topic, long fromHeight, int limit);

    /** Finalized messages from a sender public key, ascending by (height, index). */
    List<MessageRef> messagesBySender(byte[] sender, long fromHeight, int limit);

    // ------------------------------------------------------------------
    // Effects (ADR app-layer/010 F12) — consensus-tier read surface
    // ------------------------------------------------------------------

    /**
     * Emitted effect records, ascending by (height, ordinal), starting at
     * {@code fromHeight} (ADR-010 F12). Consensus view — identical on every
     * node; runtime execution status joins in the Effect Runtime surface.
     */
    default List<EffectView> effects(
            long fromHeight, int limit) {
        return List.of();
    }

    /** One emitted effect record, if it exists. */
    default java.util.Optional<EffectView> effect(
            long height, int ordinal) {
        return java.util.Optional.empty();
    }

    /**
     * Composed proof of one emission against the historical state root at its
     * block height. Distinguishes an unknown effect from retained commitment
     * metadata whose record/path material has been pruned.
     */
    default EffectProofLookup effectProof(
            long height, int ordinal) {
        return EffectProofLookup.notFound(0);
    }

    /**
     * ADR-059 §7 framework addition 15: the composed proof of an outcome record of {@code source} with
     * {@code lookupKey}, against the state root at {@code rootHeight}. Without {@code recordHeight} and
     * {@code ordinal}, the record is found through the node's lookup index; with them (a saved receipt), it is read
     * at that position of the block. An integrity failure is raised as an {@link IllegalStateException}. The default
     * knows no outcomes.
     */
    default OutcomeProofLookup outcomeProof(
            String source, byte[] lookupKey, OptionalLong recordHeight, OptionalInt ordinal,
            long rootHeight) {
        return OutcomeProofLookup.of(
                OutcomeProofLookup.Status.NOT_INDEXED);
    }

    /**
     * ADR-059 §7 framework addition 12: this node's publication settings for the chain, as its
     * state machine sees them from {@code init} on (whether it co-signs is known once L1 access is wired). Node-local,
     * never consensus. Empty by default.
     */
    default Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings>
    anchorPublication() {
        return Optional.empty();
    }

    /**
     * ADR-072 D8: the public document an effect executor product on this node serves under {@code name}, for the
     * chain's domain routes. Node-local, never consensus. Empty by default, and when no product offers it.
     */
    default Optional<String> effectDocument(String name) {
        return Optional.empty();
    }

    /**
     * ADR-059 §7 framework addition 14: this node's publication status for the chain (backfill, the reduced
     * guarantee while an independent store lags, the override). Node-local, never consensus. Empty when this node
     * does not publish.
     */
    default Optional<org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus>
    anchorPublicationStatus() {
        return Optional.empty();
    }

    /**
     * ADR-059 design A.6: sets this member's time-boxed publication override, which lowers its own
     * {@code min-retrievable} to 1 (never 0) until {@code untilMs}, at most 24 hours ahead. A new call replaces the
     * old one. Persisted, logged and shown in status.
     *
     * @throws UnsupportedOperationException when this node runs no publication check
     * @throws IllegalArgumentException      when {@code untilMs} is not in the next 24 hours or the reason is blank
     */
    default void setPublicationOverride(long untilMs, String reason) {
        throw new UnsupportedOperationException("this node runs no state-publication check");
    }

    /** Ends this member's publication override; false when none was active. */
    default boolean clearPublicationOverride() {
        throw new UnsupportedOperationException("this node runs no state-publication check");
    }

    /**
     * Effect consensus/runtime observability. Consensus open/expiry values are
     * present even without a local executor; runtime gauges then read zero.
     */
    default Map<String, Object> effectStats() {
        return Map.of();
    }

    /** This node's execution-plane status of one effect; empty when no runtime / not tracked. */
    default java.util.Optional<Map<String, Object>> effectRuntimeStatus(long height, int ordinal) {
        return java.util.Optional.empty();
    }

    /** Operator requeue: PARKED/QUARANTINED → PENDING (ADR-010 F9). False when not applicable. */
    default boolean requeueEffect(long height, int ordinal) {
        return false;
    }

    /**
     * External-executor claim (ADR-010 F5): lease eligible effects to a named
     * external worker over REST. Node-local work-dispatch, never consensus;
     * an expired lease re-opens the effect. Empty unless this node runs the
     * Effect Runtime with {@code effects.external.enabled=true}.
     */
    default List<PendingEffect> claimEffects(
            String executorId, java.util.Set<String> types, int max, long leaseSeconds) {
        return List.of();
    }

    /** External-executor report: definitive outcome for a claimed effect. */
    default boolean reportEffect(String executorId, long height, int ordinal, boolean success,
                                 byte[] externalRef, String reason) {
        return false;
    }

    /**
     * Operator cancel (ADR-010 F9): injects a member-signed CANCELLED
     * {@code ~fx/result} for an OPEN CHAIN effect. Effective only while no
     * terminal exists; cancel cannot unsend an in-flight execution — a late
     * result then no-ops against the CANCELLED terminal. False when the
     * effect is unknown, already closed, or not CHAIN-policy.
     */
    default boolean cancelEffect(long height, int ordinal, String reason) {
        return false;
    }

    // ------------------------------------------------------------------
    // Admin operations (ADR app-layer/006 E5.4) — node-local operability
    // controls; they do not change consensus rules.
    // ------------------------------------------------------------------

    /** Pause LOCAL submissions (REST/submit()); finalized blocks still apply. */
    void pauseSubmissions();

    /** Resume local submissions after {@link #pauseSubmissions()}. */
    void resumeSubmissions();

    /** True when local submissions are paused. */
    boolean submissionsPaused();

    /**
     * Drop all pending (unfinalized) messages from this node's pool.
     * @return number of messages dropped
     */
    int drainPool();

    /**
     * Ask the anchor service to anchor the current tip now, ignoring the
     * every-blocks/interval schedule. No-op when anchoring is disabled or an
     * anchor tx is already pending.
     * @return true if an anchor submission was triggered
     */
    boolean forceAnchor();

    /**
     * Operator re-baseline of L1 delivery (app-layer ADR-038, D7a): reconcile every retained L1-derived record
     * against the node's chain state and restart delivery from the current body tip. Admin action for a chain
     * stopped by missing block bodies or a divergence deeper than its recorded history; L1 input in the gap is
     * never observed. Refused while a terminal quarantine is persisted.
     * @return true if the re-baseline was accepted
     * @throws UnsupportedOperationException if the chain runs no L1 delivery
     */
    default boolean rebaselineL1Delivery() {
        throw new UnsupportedOperationException("L1 delivery re-baseline is not supported");
    }

    /**
     * The state history archive's queue repair (ADR-076 D3, D6, admin action): drops the queued heights
     * {@code from..to}, each of whose write record cannot be read, so the sealer seals the rest. They become a gap
     * with a {@code dropped-unreadable} skip note, which {@code storage.history} reports as {@code DEGRADED} until
     * {@code appchain history import} fills it.
     * @return the dropped range and the skip note's reason
     * @throws UnsupportedOperationException if this node keeps no state history archive
     * @throws IllegalArgumentException      if the range is invalid or not all queued
     * @throws IllegalStateException         if a height of the range reads (nothing is dropped)
     */
    default java.util.Map<String, Object> dropUnreadableHistory(long from, long to) {
        throw new UnsupportedOperationException("This node keeps no state history archive");
    }

    /**
     * Bootstrap the script anchor (ADR app-layer/008.4, admin action): mint
     * the one-shot state-thread NFT and lock the initial datum at the anchor
     * validator. Only valid on the anchor leader with {@code anchor.mode:
     * script}. Idempotent once bootstrapped.
     * @return identity/tx info (threadPolicyId, scriptHash, scriptAddress, txHash)
     */
    default java.util.Map<String, Object> bootstrapScriptAnchor() {
        throw new IllegalStateException("Script anchoring is not supported by this node");
    }

    // ------------------------------------------------------------------
    // Key rotation (ADR app-layer/006 E4.5) — staged member-key rotation.
    // Operator-coordinated: apply the SAME steps on EVERY node, in the runbook
    // order (add everywhere → switch signer → re-threshold → retire everywhere).
    // Rotated state persists and overrides the static config across restarts.
    // In governed membership mode, add/remove/threshold submit the matching
    // governance command instead, and throw MembershipChangeRejectedException
    // (QUORUM_INVALID) when the resulting threshold-of-members pair could not
    // certify blocks under consensus.max-byzantine-members.
    // ------------------------------------------------------------------

    /** The effective member set (config or rotated override). */
    java.util.Set<String> members();

    /** The effective finality threshold (config or rotated override). */
    int effectiveThreshold();

    /**
     * Accept a new member key (idempotent). In static mode a {@code threshold} above 0 is applied in the same
     * epoch; {@code 0} keeps the current threshold, and governed mode accepts only {@code 0}.
     */
    void addMember(String publicKeyHex, int threshold);

    /**
     * Retire a key, with an optional new threshold as for {@link #addMember}. Rejects removing the proposer or a
     * result that cannot certify blocks.
     */
    void removeMember(String publicKeyHex, int threshold);

    /** Adjust the finality threshold; the result must be able to certify blocks. */
    void setThreshold(int threshold);

    /**
     * Submit this member's approval to cancel the pending {@code membership.anchor-handoff}
     * change (ADR-059 D8b). The cancel names the pending change's committed height and takes
     * effect when the current threshold of members approves the identical command; it then
     * clears exactly that change. Returns the committed height being cancelled.
     *
     * @throws IllegalStateException when no handoff is pending on this node
     */
    default long cancelPendingMembershipHandoff() {
        throw new UnsupportedOperationException("Membership anchor handoff is unavailable");
    }

    /**
     * Re-adopt the static config as a new membership epoch (escape hatch when a
     * persisted rotation must yield to a config change). History is preserved,
     * so previously finalized blocks keep verifying.
     */
    void resetMembers();

    @FunctionalInterface
    interface FinalizedBlockListener {
        void onFinalized(AppBlock block, byte[] blockHash);
    }
}
