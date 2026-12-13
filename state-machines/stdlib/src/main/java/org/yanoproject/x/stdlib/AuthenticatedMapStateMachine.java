package org.yanoproject.x.stdlib;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.authmap.AuthenticatedMapValidatorResolver;
import org.yanoproject.x.framework.api.appchain.authmap.AuthenticatedMapValueValidator;
import org.yanoproject.x.framework.api.appchain.authmap.ValidatorInitContext;
import org.yanoproject.x.framework.api.appchain.authmap.ValidatorVerdict;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.schema.CborSchema;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlans;
import org.yanoproject.x.roles.RoleAuthorizationCapability;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract.*;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.CollectionDescriptor;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.Command;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.Entry;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.Genesis;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.Mutation;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.MutationResult;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.PointQuery;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.PointResult;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract.Receipt;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ADR-025 version-1 authenticated map.
 *
 * <p>The logical transition is commitment-profile neutral. Phase 1 runs it on
 * the existing MPF-backed runtime; later phases reuse these exact command,
 * entry, authorization, receipt, and query semantics with other backends.</p>
 */
public final class AuthenticatedMapStateMachine implements AppStateMachine {
    public static final String ID = AuthenticatedMapContract.STATE_MACHINE_ID;

    private final Genesis genesis;
    private final byte[] genesisId;
    private final Map<String, CollectionDescriptor> collections;
    private final Map<String, CborSchema.Schema> schemas;
    private final Map<String, AuthenticatedMapValueValidator> pluginValidators;
    private final AppChainMembershipView membershipView;

    public AuthenticatedMapStateMachine(Genesis genesis) {
        this(genesis, null, null);
    }

    public AuthenticatedMapStateMachine(Genesis genesis, AppChainMembershipView membershipView) {
        this(genesis, membershipView, null);
    }

    public AuthenticatedMapStateMachine(
            Genesis genesis,
            AppChainMembershipView membershipView,
            AuthenticatedMapValidatorResolver validatorResolver
    ) {
        this.genesis = Objects.requireNonNull(genesis, "genesis");
        this.genesisId = AuthenticatedMapContract.genesisId(genesis);
        Map<String, CollectionDescriptor> declared = new LinkedHashMap<>();
        genesis.collections().forEach(descriptor -> declared.put(descriptor.id(), descriptor));
        this.collections = Map.copyOf(declared);
        Map<String, CborSchema.Schema> declaredSchemas = new LinkedHashMap<>();
        Map<String, AuthenticatedMapValueValidator> declaredPlugins = new LinkedHashMap<>();
        genesis.validators().forEach(descriptor -> {
            if (descriptor.kind() == AuthenticatedMapContract.VALIDATOR_KIND_SCHEMA) {
                declaredSchemas.put(descriptor.id(),
                        CborSchema.decode(descriptor.definition()));
            } else {
                if (validatorResolver == null) {
                    throw new IllegalArgumentException(
                            "authenticated-map plugin validator requires a catalog resolver");
                }
                List<String> collectionIds = genesis.collections().stream()
                        .filter(collection -> descriptor.id().equals(collection.validatorId()))
                        .map(CollectionDescriptor::id)
                        .sorted()
                        .toList();
                ValidatorInitContext context = new ValidatorInitContext(
                        descriptor.id(), descriptor.providerId(), descriptor.contractVersion(),
                        descriptor.parameters(), collectionIds);
                declaredPlugins.put(descriptor.id(), Objects.requireNonNull(
                        validatorResolver.resolve(descriptor.definition(), context),
                        "authenticated-map validator resolver returned null"));
            }
        });
        this.schemas = Map.copyOf(declaredSchemas);
        this.pluginValidators = Map.copyOf(declaredPlugins);
        this.membershipView = membershipView;
        if (membershipView == null && genesis.collections().stream()
                .anyMatch(descriptor -> descriptor.authorization()
                        == AuthenticatedMapContract.AUTH_MEMBER)) {
            throw new IllegalArgumentException(
                    "authenticated-map member authorization requires a membership view");
        }
        validateInitialPluginValues();
    }

    @Override
    public String id() {
        return ID;
    }

    public Genesis genesis() {
        return genesis;
    }

    public byte[] genesisId() {
        return genesisId.clone();
    }

    @Override
    public void init(AppStateReader state, AppChainInfo info) {
        Objects.requireNonNull(state, "state");
        if (!genesis.chainId().equals(info.chainId())) {
            throw new IllegalStateException("authenticated-map genesis chain id differs from runtime chain");
        }
        Optional<byte[]> marker = state.get(AuthenticatedMapContract.genesisMarkerKey());
        if (state.committedHeight() == 0) {
            if (marker.isPresent()) {
                throw new IllegalStateException(
                        "authenticated-map genesis marker exists before height 1");
            }
        } else if (marker.isEmpty() || !Arrays.equals(marker.orElseThrow(), genesisId)) {
            throw new IllegalStateException(
                    "retained authenticated-map genesis identity differs from local configuration");
        }
    }

    @Override
    public AdmissionResult validate(AppMessage message) {
        try {
            if (!AuthenticatedMapContract.DEFAULT_TOPIC.equals(message.getTopic())) {
                return AdmissionResult.reject("authenticated-map requires topic "
                        + AuthenticatedMapContract.DEFAULT_TOPIC);
            }
            if (message.getBody() == null || message.getBody().length > genesis.maxBatchBytes()) {
                return AdmissionResult.reject("authenticated-map command exceeds genesis byte limit");
            }
            Command command = AuthenticatedMapContract.decodeCommand(message.getBody());
            validateCommandBounds(command);
            if (containsGovernedMutation(command)) {
                return AdmissionResult.reject(
                        "governed collections require the final v1 authorization envelope");
            }
            validateCommandValues(command);
            return receiptCapacity(command);
        } catch (IllegalArgumentException malformed) {
            return AdmissionResult.reject("Malformed authenticated-map v1 command");
        }
    }

    /** Structural admission for the final v1 action/evidence envelope. */
    AdmissionResult validateFinal(AppMessage message) {
        try {
            if (!AuthenticatedMapContract.DEFAULT_TOPIC.equals(message.getTopic())) {
                return AdmissionResult.reject("authenticated-map requires topic "
                        + AuthenticatedMapContract.DEFAULT_TOPIC);
            }
            if (message.getBody() == null || message.getBody().length > genesis.maxBatchBytes()) {
                return AdmissionResult.reject("authenticated-map command exceeds genesis byte limit");
            }
            AuthenticatedMapCommandV1 command =
                    AuthenticatedMapAuthorizationContract.decodeCommand(message.getBody());
            Command mutations = legacyCommand(command);
            validateCommandBounds(mutations);
            validateCommandValues(mutations);
            validateAuthorizationAssignments(command);
            return receiptCapacity(mutations);
        } catch (IllegalArgumentException malformed) {
            return AdmissionResult.reject("Malformed authenticated-map v1 command");
        }
    }

    @Override
    public AdmissionResult validateForBlock(
            AppMessage message,
            long candidateHeight,
            AppStateReader committedState
    ) {
        AdmissionResult structural = validate(message);
        if (!structural.isAccepted()) {
            return structural;
        }
        Command command = AuthenticatedMapContract.decodeCommand(message.getBody());
        for (Mutation mutation : command.mutations()) {
            CollectionDescriptor descriptor = collections.get(mutation.collectionId());
            if (descriptor.authorization() == AuthenticatedMapContract.AUTH_MEMBER
                    && !isMember(message.getSender(), candidateHeight)) {
                return AdmissionResult.reject(
                        "authenticated-map sender is not a member at candidate height");
            }
        }
        return AdmissionResult.accept();
    }

    AdmissionResult validateFinalForBlock(AppMessage message, long candidateHeight) {
        AdmissionResult structural = validateFinal(message);
        if (!structural.isAccepted()) {
            return structural;
        }
        AuthenticatedMapCommandV1 command =
                AuthenticatedMapAuthorizationContract.decodeCommand(message.getBody());
        for (Mutation mutation : command.action().mutations()) {
            CollectionDescriptor descriptor = collections.get(mutation.collectionId());
            if (descriptor.authorization() == AuthenticatedMapContract.AUTH_MEMBER
                    && !isMember(message.getSender(), candidateHeight)) {
                return AdmissionResult.reject(
                        "authenticated-map sender is not a member at candidate height");
            }
        }
        return AdmissionResult.accept();
    }

    /**
     * Applies basic commands. Each message's receipt is an outcome record (ADR-071 D2), never a state key; a message
     * id finalizes at most once (ADR-071 D5), so no receipt is needed as a replay guard.
     */
    @Override
    public void apply(AppBlockExecutionContext context, AppStateWriter writer,
                      AppEffectEmitter effects) {
        AppBlock block = context.block();
        initializeOrVerify(block.height(), writer);
        AppOutcomeEmitter outcomes = context.outcomes();
        for (AppMessage message : context.messages()) {
            if (!AuthenticatedMapContract.DEFAULT_TOPIC.equals(message.getTopic())) {
                continue;
            }
            Command command;
            try {
                command = AuthenticatedMapContract.decodeCommand(message.getBody());
                validateCommandBounds(command);
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            if (containsGovernedMutation(command)) {
                emitReceipt(outcomes, Receipt.rejected(message.getMessageId(), block.height(),
                        AuthenticatedMapContract.batchCommitment(command),
                        AuthenticatedMapContract.ERROR_GOVERNED_ROUTE_UNSUPPORTED));
                continue;
            }
            applyCommand(block.height(), message, command, writer, outcomes,
                    AuthenticatedMapContract.batchCommitment(command), FinalAuthorization.basic());
        }
    }

    /** Applies the final v1 envelope inside the authenticated-map composite workflow. */
    void applyFinal(AppBlockExecutionContext context, AppStateWriter writer) {
        applyFinal(context, writer, null);
    }

    /**
     * Applies final-v1 commands with an optional governed authorization evaluator. {@code context} is the view whose
     * outcome source is the map's (its component id inside a composite).
     */
    void applyFinal(
            AppBlockExecutionContext context,
            AppStateWriter writer,
            FinalAuthorizationEvaluator authorizer
    ) {
        AppBlock block = context.block();
        initializeOrVerify(block.height(), writer);
        AppOutcomeEmitter outcomes = context.outcomes();
        for (AppMessage message : context.messages()) {
            if (!AuthenticatedMapContract.DEFAULT_TOPIC.equals(message.getTopic())) {
                continue;
            }
            AuthenticatedMapCommandV1 command;
            Command mutations;
            try {
                command = AuthenticatedMapAuthorizationContract.decodeCommand(message.getBody());
                mutations = legacyCommand(command);
                validateCommandBounds(mutations);
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            byte[] actionCommitment =
                    AuthenticatedMapAuthorizationContract.actionCommitment(command.action());
            try {
                validateAuthorizationAssignments(command);
            } catch (IllegalArgumentException mismatched) {
                emitReceipt(outcomes, Receipt.rejected(message.getMessageId(), block.height(),
                        actionCommitment, AuthenticatedMapContract.ERROR_AUTHORIZATION_ASSIGNMENT));
                continue;
            }
            boolean governed = command.action().authorizations().stream().anyMatch(assignment ->
                    assignment.authorizationKind()
                            == AuthenticatedMapContract.AUTH_GOVERNED_ROLE
                            || assignment.authorizationKind()
                            == AuthenticatedMapContract.AUTH_APPROVAL);
            FinalAuthorization authorization = FinalAuthorization.basic();
            if (governed) {
                authorization = authorizer == null
                        ? FinalAuthorization.rejected(
                        AuthenticatedMapContract.ERROR_GOVERNED_ROUTE_UNSUPPORTED)
                        : Objects.requireNonNull(
                        authorizer.authorize(message, command, writer),
                        "authenticated-map final authorizer returned null");
                if (!authorization.accepted()) {
                    emitReceipt(outcomes, Receipt.rejected(message.getMessageId(), block.height(),
                            actionCommitment, authorization.errorCode()));
                    continue;
                }
            }
            applyCommand(block.height(), message, mutations, writer, outcomes, actionCommitment, authorization);
        }
    }

    private static void emitReceipt(AppOutcomeEmitter outcomes, Receipt receipt) {
        outcomes.emit(AuthenticatedMapContract.receiptOutcomeKey(receipt.messageId()),
                AuthenticatedMapContract.encodeReceipt(receipt));
    }

    @Override
    public byte[] query(String path, byte[] params, AppQueryContext state) {
        try {
            return switch (path) {
                case AuthenticatedMapContract.POINT_QUERY_PATH -> queryPoint(params, state);
                default -> throw new AppQueryException(AppQueryException.Code.UNSUPPORTED,
                        "unsupported authenticated-map query path");
            };
        } catch (AppQueryException expected) {
            throw expected;
        } catch (IllegalArgumentException malformed) {
            throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                    "invalid authenticated-map query parameters");
        }
    }

    private byte[] queryPoint(byte[] params, AppQueryContext state) {
        PointQuery query = AuthenticatedMapContract.decodePointQuery(params);
        CollectionDescriptor descriptor = collections.get(query.collectionId());
        if (descriptor == null || query.applicationKey().length > descriptor.maxKeyBytes()) {
            throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                    "unknown collection or key exceeds collection bounds");
        }
        if (query.historical() && query.height() != state.committedHeight()) {
            throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                    "historical query must execute against its requested finalized height");
        }
        Entry entry = state.get(AuthenticatedMapContract.canonicalKey(
                        query.collectionId(), query.applicationKey()))
                .map(AuthenticatedMapContract::decodeEntry)
                .orElse(null);
        int presence = entry == null
                ? AuthenticatedMapContract.PRESENCE_ABSENT
                : entry.status() == AuthenticatedMapContract.STATUS_ACTIVE
                ? AuthenticatedMapContract.PRESENCE_ACTIVE
                : AuthenticatedMapContract.PRESENCE_REVOKED;
        return AuthenticatedMapContract.encodePointResult(new PointResult(
                state.committedHeight(), state.stateRoot(), query.collectionId(),
                query.applicationKey(), presence, entry));
    }

    private void initializeOrVerify(long height, AppStateWriter writer) {
        byte[] markerKey = AuthenticatedMapContract.genesisMarkerKey();
        Optional<byte[]> marker = writer.get(markerKey);
        if (height == 1) {
            if (marker.isPresent()) {
                throw new IllegalStateException(
                        "authenticated-map genesis marker exists before initialization");
            }
            writer.put(markerKey, genesisId);
            for (AuthenticatedMapContract.GenesisEntry initial : genesis.initialEntries()) {
                byte[] key = AuthenticatedMapContract.canonicalKey(
                        initial.collectionId(), initial.applicationKey());
                if (writer.get(key).isPresent()) {
                    throw new IllegalStateException(
                            "authenticated-map initial entry already exists before height 1");
                }
                writer.put(key, AuthenticatedMapContract.encodeEntry(Entry.active(
                        1, initial.controller(), initial.value(), 0, 0)));
            }
        } else if (height < 1 || marker.isEmpty()
                || !Arrays.equals(marker.orElseThrow(), genesisId)) {
            throw new IllegalStateException(
                    "authenticated-map genesis marker is absent or mismatched at height " + height);
        }
    }

    void validateCommandBounds(Command command) {
        if (command.mutations().size() > genesis.maxBatchItems()) {
            throw new IllegalArgumentException("command exceeds genesis item limit");
        }
        for (Mutation mutation : command.mutations()) {
            CollectionDescriptor descriptor = collections.get(mutation.collectionId());
            if (descriptor == null) {
                throw new IllegalArgumentException("unknown collection");
            }
            if (mutation.applicationKey().length > descriptor.maxKeyBytes()
                    || mutation.value().length > descriptor.maxValueBytes()) {
                throw new IllegalArgumentException("mutation exceeds collection bounds");
            }
        }
    }

    void validateCommandValues(Command command) {
        for (Mutation mutation : command.mutations()) {
            if (!valueBearing(mutation.operation())) {
                continue;
            }
            CollectionDescriptor descriptor = collections.get(mutation.collectionId());
            if (!AuthenticatedMapContract.valueEncodingAccepts(
                    descriptor.valueEncoding(), mutation.value(), descriptor.maxValueBytes())) {
                throw new IllegalArgumentException("mutation violates collection value encoding");
            }
            CborSchema.Schema schema = schemas.get(descriptor.validatorId());
            if (schema != null && !schema.accepts(mutation.value())) {
                throw new IllegalArgumentException("mutation violates collection value schema");
            }
            AuthenticatedMapValueValidator plugin = pluginValidators.get(
                    descriptor.validatorId());
            if (plugin != null && invokePlugin(plugin, mutation.collectionId(),
                    mutation.applicationKey(), mutation.value()) == ValidatorVerdict.REJECT) {
                throw new IllegalArgumentException(
                        "mutation violates collection value validator");
            }
        }
    }

    private boolean containsGovernedMutation(Command command) {
        return command.mutations().stream()
                .map(mutation -> collections.get(mutation.collectionId()))
                .anyMatch(descriptor -> descriptor.authorization()
                        == AuthenticatedMapContract.AUTH_GOVERNED_ROLE
                        || descriptor.authorization() == AuthenticatedMapContract.AUTH_APPROVAL);
    }

    void validateAuthorizationAssignments(AuthenticatedMapCommandV1 command) {
        for (int index = 0; index < command.action().mutations().size(); index++) {
            Mutation mutation = command.action().mutations().get(index);
            CollectionDescriptor descriptor = collections.get(mutation.collectionId());
            AuthorizationAssignmentV1 assignment =
                    command.action().authorizations().get(index);
            if (assignment.authorizationKind() != descriptor.authorization()
                    || !assignment.policyId().equals(
                    descriptor.authorizationPolicyId())) {
                throw new IllegalArgumentException(
                        "authorization assignment differs from collection genesis");
            }
        }
    }

    static Command legacyCommand(AuthenticatedMapCommandV1 command) {
        return new Command(command.action().batch(), command.action().mutations());
    }

    /**
     * Refuses at admission a command whose applied receipt cannot fit one outcome body (ADR-071 D2), whatever the
     * entries' revisions; the exact size is checked again when the receipt is built.
     */
    static AdmissionResult receiptCapacity(Command command) {
        return AuthenticatedMapContract.minimumAppliedReceiptBytes(command)
                > AuthenticatedMapContract.MAX_RECEIPT_BYTES
                ? AdmissionResult.reject("RECEIPT_CAPACITY_EXCEEDED") : AdmissionResult.accept();
    }

    private void applyCommand(long height, AppMessage message, Command command, AppStateWriter writer,
                              AppOutcomeEmitter outcomes, byte[] batchCommitment, FinalAuthorization authorization) {
        MapFacts facts = commandFacts(height, message.getSender(), command, authorization.consumptions(),
                authorization.directUses(), writer);
        MapDecision decision = decideCommand(height, message.getSender(), message.getMessageId(), command,
                batchCommitment, authorization.governedMutationIndexes(), authorization.consumptions(), facts);
        TransitionPlans.commit(decision.plan(), writer, AppEffectEmitter.rejecting("map plans have no effects"),
                outcomes);
    }

    /**
     * Captures only keys named by this command and its authorization consumptions. Membership is sampled
     * at the candidate height, not from a node-local current-member cache. The returned snapshot is read-only
     * and can originate from committed state or a cascade overlay.
     *
     * <p>Direct authorizations go into the map's replay window (ADR-071 D6) against the same state, in evidence
     * order: the window's writes (markers, this block's bucket, meta and the sweep) are recorded here, not written,
     * and become part of the plan, so they commit only with the command (and, in a cascade, only when the cascade
     * commits).
     */
    MapFacts commandFacts(long height, byte[] sender, Command command,
                          List<RoleAuthorizationCapability.ConsumptionPlan> consumptions,
                          List<AuthenticatedMapDirectAuthorizer.DirectUse> directUses, AppStateReader state) {
        Map<ByteKey, Entry> entries = new LinkedHashMap<>();
        for (Mutation mutation : command.mutations()) {
            byte[] key = AuthenticatedMapContract.canonicalKey(mutation.collectionId(), mutation.applicationKey());
            state.get(key).map(AuthenticatedMapContract::decodeEntry)
                    .ifPresent(entry -> entries.put(new ByteKey(key), entry));
        }
        Set<ByteKey> used = new HashSet<>();
        for (var consumption : consumptions) {
            if (state.get(consumption.replayKey()).isPresent()) used.add(new ByteKey(consumption.replayKey()));
        }
        DirectWindowWrites window = DirectWindowWrites.NONE;
        if (!directUses.isEmpty()) {
            window = DirectWindowWrites.record(height, directUses, state);
        }
        return new MapFacts(entries, used, isMember(sender, height), window);
    }

    /**
     * Constructs the complete domain result without a writer or effect emitter. Standalone execution commits
     * rejection receipts as before; a cascade adapter may instead reject the source cascade and retain only
     * its enclosing binding receipt. Validated one-use consumptions are separate from domain mutations so
     * the cascade can detect conflicts before either is committed. Validator callbacks are the existing
     * deterministic, catalog-selected value validators and are invoked in the same mutation order.
     *
     * <p>ADR-071: the receipt and every consumed direct authorization are outcome records of the plan, in that order:
     * direct consumptions in evidence order, then the receipt. An applied receipt whose encoding exceeds
     * {@link AuthenticatedMapContract#MAX_RECEIPT_BYTES} turns into a rejected receipt with
     * {@code ERROR_RECEIPT_CAPACITY_EXCEEDED} and no writes.
     */
    MapDecision decideCommand(
            long height,
            byte[] sender,
            byte[] messageId,
            Command command,
            byte[] batchCommitment,
            Set<Integer> governedMutationIndexes,
            List<RoleAuthorizationCapability.ConsumptionPlan> consumptions,
            MapFacts facts
    ) {
        if (facts.window().errorCode() != AuthenticatedMapContract.ERROR_NONE) {
            return mapDecision(List.of(), List.of(), List.of(),
                    Receipt.rejected(messageId, height, batchCommitment, facts.window().errorCode()));
        }
        Set<ByteKey> consumptionKeys = new HashSet<>();
        for (RoleAuthorizationCapability.ConsumptionPlan consumption : consumptions) {
            byte[] key = consumption.replayKey();
            if (!consumptionKeys.add(new ByteKey(key)) || facts.usedConsumptions().contains(new ByteKey(key))) {
                return mapDecision(List.of(), List.of(), List.of(), Receipt.rejected(messageId, height,
                        batchCommitment, AuthenticatedMapContract.ERROR_APPROVAL_REPLAY));
            }
        }
        List<PendingMutation> pending = new ArrayList<>(command.mutations().size());
        try {
            for (int index = 0; index < command.mutations().size(); index++) {
                Mutation mutation = command.mutations().get(index);
                byte[] key = AuthenticatedMapContract.canonicalKey(
                        mutation.collectionId(), mutation.applicationKey());
                Entry current = facts.entries().get(new ByteKey(key));
                Entry next = transition(height, sender, mutation,
                        collections.get(mutation.collectionId()), current,
                        governedMutationIndexes.contains(index), facts.senderMember());
                pending.add(new PendingMutation(key, mutation, next));
            }
        } catch (TransitionFailure rejected) {
            Receipt receipt = Receipt.rejected(messageId, height,
                    batchCommitment, rejected.errorCode());
            return mapDecision(List.of(), List.of(), List.of(), receipt);
        }

        List<StateMutation> consumptionWrites = new ArrayList<>(facts.window().markers());
        for (RoleAuthorizationCapability.ConsumptionPlan consumption : consumptions) {
            consumptionWrites.add(StateMutation.put(consumption.replayKey(), consumption.applicationReceipt()));
        }
        List<StateMutation> mutations = new ArrayList<>();
        List<MutationResult> results = new ArrayList<>(pending.size());
        for (PendingMutation mutation : pending) {
            mutations.add(StateMutation.put(mutation.canonicalKey(),
                    AuthenticatedMapContract.encodeEntry(mutation.entry())));
            results.add(new MutationResult(
                    mutation.mutation().collectionId(),
                    mutation.mutation().applicationKey(),
                    mutation.entry().status(),
                    mutation.entry().revision(),
                    mutation.entry().logicalValueHash()));
        }
        mutations.addAll(facts.window().upkeep());
        Receipt receipt = Receipt.applied(messageId, height,
                batchCommitment, results);
        if (AuthenticatedMapContract.encodeReceipt(receipt).length > AuthenticatedMapContract.MAX_RECEIPT_BYTES) {
            return mapDecision(List.of(), List.of(), List.of(), Receipt.rejected(messageId, height,
                    batchCommitment, AuthenticatedMapContract.ERROR_RECEIPT_CAPACITY_EXCEEDED));
        }
        return mapDecision(mutations, consumptionWrites, facts.window().outcomes(), receipt);
    }

    private static MapDecision mapDecision(List<StateMutation> mutations, List<StateMutation> consumptions,
                                           List<TransitionPlan.Outcome> consumed, Receipt receipt) {
        List<TransitionPlan.Outcome> outcomes = new ArrayList<>(consumed);
        outcomes.add(new TransitionPlan.Outcome(AuthenticatedMapContract.receiptOutcomeKey(receipt.messageId()),
                AuthenticatedMapContract.encodeReceipt(receipt)));
        return new MapDecision(new TransitionPlan(mutations, List.of(), consumptions, List.of(), List.of(),
                outcomes), receipt);
    }

    /** The declarative schema of a collection's values, or {@code null} when it has none (ADR-031.4 §5.4). */
    CborSchema.Schema schemaOf(String collectionId) {
        CollectionDescriptor descriptor = collections.get(collectionId);
        return descriptor == null || descriptor.validatorId().isEmpty() ? null
                : schemas.get(descriptor.validatorId());
    }

    record MapFacts(Map<ByteKey, Entry> entries, Set<ByteKey> usedConsumptions, boolean senderMember,
                    DirectWindowWrites window) {
        MapFacts {
            entries = Map.copyOf(entries);
            usedConsumptions = Set.copyOf(usedConsumptions);
            Objects.requireNonNull(window, "window");
        }
    }

    /**
     * The direct-authorization window's work for one command (ADR-071 D6), recorded against the facts state and not
     * yet written: the new markers (one-use consumptions of the plan), the bucket, meta and sweep writes (plain
     * mutations, which a later command of the same cascade may write again), and one {@code DirectConsumptionV1}
     * outcome record per statement. A statement the window refuses sets {@code errorCode}: a replay, or a deadline
     * the window cannot hold.
     */
    record DirectWindowWrites(int errorCode, List<StateMutation> markers, List<StateMutation> upkeep,
                              List<TransitionPlan.Outcome> outcomes) {
        static final DirectWindowWrites NONE = new DirectWindowWrites(
                AuthenticatedMapContract.ERROR_NONE, List.of(), List.of(), List.of());
        private static final ReplayWindow WINDOW = AuthenticatedMapContract.directAuthorizationWindow();

        DirectWindowWrites {
            markers = List.copyOf(markers);
            upkeep = List.copyOf(upkeep);
            outcomes = List.copyOf(outcomes);
        }

        static DirectWindowWrites record(long height, List<AuthenticatedMapDirectAuthorizer.DirectUse> uses,
                                         AppStateReader state) {
            RecordingStore store = new RecordingStore(state);
            ReplayWindow.BlockWork work = WINDOW.open(store, height);
            Set<ByteKey> markerKeys = new HashSet<>();
            List<TransitionPlan.Outcome> outcomes = new ArrayList<>(uses.size());
            for (var use : uses) {
                ReplayWindow.Admission admission = work.insert(use.statementDigest(), use.deadlineHeight());
                if (admission != ReplayWindow.Admission.ADMITTED) {
                    return new DirectWindowWrites(admission == ReplayWindow.Admission.REPLAYED
                            ? AuthenticatedMapContract.ERROR_DIRECT_AUTHORIZATION_REPLAY
                            : AuthenticatedMapContract.ERROR_AUTHORIZATION_DEADLINE, List.of(), List.of(), List.of());
                }
                markerKeys.add(new ByteKey(WINDOW.markerKey(use.statementDigest())));
                outcomes.add(new TransitionPlan.Outcome(
                        AuthenticatedMapContract.directConsumptionOutcomeKey(use.statementDigest()),
                        use.consumption()));
            }
            work.close();
            List<StateMutation> markers = new ArrayList<>();
            List<StateMutation> upkeep = new ArrayList<>();
            for (StateMutation write : store.writes()) {
                (markerKeys.contains(new ByteKey(write.key())) ? markers : upkeep).add(write);
            }
            return new DirectWindowWrites(AuthenticatedMapContract.ERROR_NONE, markers, upkeep, outcomes);
        }
    }

    /** A window store over a read-only state that records writes, last write per key, in first-write order. */
    private static final class RecordingStore implements ReplayWindow.Store {
        private final AppStateReader state;
        private final Map<ByteKey, Optional<byte[]>> writes = new LinkedHashMap<>();

        private RecordingStore(AppStateReader state) {
            this.state = state;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            Optional<byte[]> written = writes.get(new ByteKey(key));
            return written != null ? written.map(byte[]::clone) : state.get(key);
        }

        @Override
        public void put(byte[] key, byte[] value) {
            writes.put(new ByteKey(key), Optional.of(value.clone()));
        }

        @Override
        public void delete(byte[] key) {
            writes.put(new ByteKey(key), Optional.empty());
        }

        List<StateMutation> writes() {
            List<StateMutation> out = new ArrayList<>(writes.size());
            writes.forEach((key, value) -> out.add(value.isPresent()
                    ? StateMutation.put(key.value(), value.get()) : StateMutation.delete(key.value())));
            return out;
        }
    }
    record MapDecision(TransitionPlan plan, Receipt receipt) { }

    private Entry transition(
            long height,
            byte[] sender,
            Mutation mutation,
            CollectionDescriptor descriptor,
            Entry current,
            boolean governedAuthorized,
            boolean senderMember
    ) {
        if (sender == null || sender.length != 32) {
            throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
        }
        if (current == null) {
            return create(height, sender, mutation, descriptor, governedAuthorized, senderMember);
        }
        authorize(sender, descriptor, current, governedAuthorized, senderMember);
        if (current.status() == AuthenticatedMapContract.STATUS_REVOKED) {
            if (mutation.operation() != AuthenticatedMapContract.OP_RESTORE) {
                throw failure(AuthenticatedMapContract.ERROR_REVOKED);
            }
            if (!descriptor.restoreAllowed()) {
                throw failure(AuthenticatedMapContract.ERROR_RESTORE_FORBIDDEN);
            }
            requireValueValidation(descriptor, mutation.applicationKey(), mutation.value());
            return Entry.active(Math.addExact(current.revision(), 1),
                    current.controller(), mutation.value(), current.createdHeight(), height);
        }

        return switch (mutation.operation()) {
            case AuthenticatedMapContract.OP_PUT -> {
                requireValueValidation(descriptor, mutation.applicationKey(), mutation.value());
                yield updated(height, current, mutation.value());
            }
            case AuthenticatedMapContract.OP_PUT_IF_ABSENT ->
                    throw failure(AuthenticatedMapContract.ERROR_ALREADY_EXISTS);
            case AuthenticatedMapContract.OP_COMPARE_AND_SET -> {
                requirePreconditions(current, mutation);
                requireValueValidation(descriptor, mutation.applicationKey(), mutation.value());
                yield updated(height, current, mutation.value());
            }
            case AuthenticatedMapContract.OP_TRANSFER_CONTROLLER -> {
                if (descriptor.authorization() != AuthenticatedMapContract.AUTH_OWNER) {
                    throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
                }
                requirePreconditions(current, mutation);
                yield Entry.active(Math.addExact(current.revision(), 1),
                        mutation.newController(), current.value(), current.createdHeight(), height);
            }
            case AuthenticatedMapContract.OP_REVOKE -> {
                requirePreconditions(current, mutation);
                yield current.revoked(height);
            }
            case AuthenticatedMapContract.OP_RESTORE ->
                    throw failure(AuthenticatedMapContract.ERROR_ACTIVE);
            default -> throw new IllegalStateException("unsupported authenticated-map operation");
        };
    }

    private Entry create(
            long height,
            byte[] sender,
            Mutation mutation,
            CollectionDescriptor descriptor,
            boolean governedAuthorized,
            boolean senderMember
    ) {
        if (mutation.operation() != AuthenticatedMapContract.OP_PUT
                && mutation.operation() != AuthenticatedMapContract.OP_PUT_IF_ABSENT) {
            throw failure(AuthenticatedMapContract.ERROR_ABSENT);
        }
        if (descriptor.authorization() == AuthenticatedMapContract.AUTH_MEMBER
                && !senderMember) {
            throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
        }
        if ((descriptor.authorization() == AuthenticatedMapContract.AUTH_GOVERNED_ROLE
                || descriptor.authorization() == AuthenticatedMapContract.AUTH_APPROVAL)
                && !governedAuthorized) {
            throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
        }
        requireValueValidation(descriptor, mutation.applicationKey(), mutation.value());
        byte[] controller = descriptor.authorization() == AuthenticatedMapContract.AUTH_OWNER
                ? sender : new byte[0];
        return Entry.active(1, controller, mutation.value(), height, height);
    }

    private void requireValueValidation(
            CollectionDescriptor descriptor,
            byte[] applicationKey,
            byte[] value
    ) {
        if (!AuthenticatedMapContract.valueEncodingAccepts(
                descriptor.valueEncoding(), value, descriptor.maxValueBytes())) {
            throw failure(AuthenticatedMapContract.ERROR_VALUE_ENCODING);
        }
        CborSchema.Schema schema = schemas.get(descriptor.validatorId());
        if (schema != null && !schema.accepts(value)) {
            throw failure(AuthenticatedMapContract.ERROR_VALUE_SCHEMA);
        }
        AuthenticatedMapValueValidator plugin = pluginValidators.get(descriptor.validatorId());
        if (plugin != null && invokePlugin(plugin, descriptor.id(), applicationKey, value)
                == ValidatorVerdict.REJECT) {
            throw failure(AuthenticatedMapContract.ERROR_VALUE_VALIDATOR);
        }
    }

    private void validateInitialPluginValues() {
        for (AuthenticatedMapContract.GenesisEntry initial : genesis.initialEntries()) {
            CollectionDescriptor descriptor = collections.get(initial.collectionId());
            AuthenticatedMapValueValidator plugin = pluginValidators.get(
                    descriptor.validatorId());
            if (plugin != null && invokePlugin(plugin, initial.collectionId(),
                    initial.applicationKey(), initial.value()) == ValidatorVerdict.REJECT) {
                throw new IllegalArgumentException(
                        "initial entry violates collection value validator");
            }
        }
    }

    private static ValidatorVerdict invokePlugin(
            AuthenticatedMapValueValidator validator,
            String collectionId,
            byte[] applicationKey,
            byte[] value
    ) {
        try {
            ValidatorVerdict verdict = validator.validate(
                    collectionId, applicationKey.clone(), value.clone());
            if (verdict == null) {
                throw new IllegalStateException("validator returned a null verdict");
            }
            return verdict;
        } catch (RuntimeException failure) {
            throw new ValidatorExecutionFailure(failure);
        }
    }

    /** Whether an operation installs a validated value: put, put-if-absent, compare-and-set and restore. */
    static boolean valueBearing(int operation) {
        return operation == AuthenticatedMapContract.OP_PUT
                || operation == AuthenticatedMapContract.OP_PUT_IF_ABSENT
                || operation == AuthenticatedMapContract.OP_COMPARE_AND_SET
                || operation == AuthenticatedMapContract.OP_RESTORE;
    }

    private void authorize(
            byte[] sender,
            CollectionDescriptor descriptor,
            Entry current,
            boolean governedAuthorized,
            boolean senderMember
    ) {
        switch (descriptor.authorization()) {
            case AuthenticatedMapContract.AUTH_OPEN -> {
                return;
            }
            case AuthenticatedMapContract.AUTH_OWNER -> {
                if (!Arrays.equals(sender, current.controller())) {
                    throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
                }
            }
            case AuthenticatedMapContract.AUTH_MEMBER -> {
                if (!senderMember) {
                    throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
                }
            }
            case AuthenticatedMapContract.AUTH_GOVERNED_ROLE,
                    AuthenticatedMapContract.AUTH_APPROVAL -> {
                if (!governedAuthorized) {
                    throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
                }
            }
            default -> throw failure(AuthenticatedMapContract.ERROR_UNAUTHORIZED);
        }
    }

    @FunctionalInterface
    interface FinalAuthorizationEvaluator {
        FinalAuthorization authorize(
                AppMessage message,
                AuthenticatedMapCommandV1 command,
                AppStateWriter mapState
        );
    }

    record FinalAuthorization(
            int errorCode,
            Set<Integer> governedMutationIndexes,
            List<RoleAuthorizationCapability.ConsumptionPlan> consumptions,
            List<AuthenticatedMapDirectAuthorizer.DirectUse> directUses
    ) {
        FinalAuthorization {
            governedMutationIndexes = Set.copyOf(governedMutationIndexes);
            consumptions = List.copyOf(consumptions);
            directUses = List.copyOf(directUses);
        }

        static FinalAuthorization basic() {
            return new FinalAuthorization(AuthenticatedMapContract.ERROR_NONE,
                    Set.of(), List.of(), List.of());
        }

        static FinalAuthorization rejected(int errorCode) {
            return new FinalAuthorization(errorCode, Set.of(), List.of(), List.of());
        }

        boolean accepted() {
            return errorCode == AuthenticatedMapContract.ERROR_NONE;
        }
    }

    private boolean isMember(byte[] sender, long height) {
        if (membershipView == null || sender == null || sender.length != 32) {
            return false;
        }
        AppChainMembershipEpoch epoch = membershipView.epochAt(height);
        String senderHex = HexFormat.of().formatHex(sender);
        return epoch.members().contains(senderHex);
    }

    private static void requirePreconditions(Entry current, Mutation mutation) {
        if (mutation.expectedRevision() != 0
                && mutation.expectedRevision() != current.revision()
                || mutation.expectedValueHash().length != 0
                && !Arrays.equals(mutation.expectedValueHash(), current.logicalValueHash())) {
            throw failure(AuthenticatedMapContract.ERROR_PRECONDITION);
        }
    }

    private static Entry updated(long height, Entry current, byte[] value) {
        return Entry.active(Math.addExact(current.revision(), 1), current.controller(),
                value, current.createdHeight(), height);
    }

    private static TransitionFailure failure(int errorCode) {
        return new TransitionFailure(errorCode);
    }

    private record PendingMutation(byte[] canonicalKey, Mutation mutation, Entry entry) {
        private PendingMutation {
            canonicalKey = canonicalKey.clone();
        }

        @Override public byte[] canonicalKey() { return canonicalKey.clone(); }
    }

    private record ByteKey(byte[] value) {
        private ByteKey {
            value = value.clone();
        }

        @Override public byte[] value() { return value.clone(); }
        @Override public boolean equals(Object other) {
            return other instanceof ByteKey key && Arrays.equals(value, key.value);
        }
        @Override public int hashCode() { return Arrays.hashCode(value); }
    }

    private static final class TransitionFailure extends RuntimeException {
        private final int errorCode;

        private TransitionFailure(int errorCode) {
            super(null, null, false, false);
            this.errorCode = errorCode;
        }

        private int errorCode() {
            return errorCode;
        }
    }

    private static final class ValidatorExecutionFailure extends IllegalStateException {
        private ValidatorExecutionFailure(RuntimeException cause) {
            super("authenticated-map validator execution failed", cause);
        }
    }
}
