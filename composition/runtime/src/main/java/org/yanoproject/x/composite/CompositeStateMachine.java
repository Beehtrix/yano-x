package org.yanoproject.x.composite;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.composite.bindings.EventBindingWorkflow;
import org.yanoproject.x.composite.contracts.AggregateQueryCodecV1;
import org.yanoproject.x.composite.contracts.BindingIrV1;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityIds;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.EffectLimitExceededException;
import org.yanoproject.x.framework.api.appchain.effects.EffectResult;
import org.yanoproject.x.framework.api.appchain.effects.FxResultBody;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.topics.TopicKeys;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/** Deterministic routing, isolation, query, and effect-ownership boundary. */
public final class CompositeStateMachine implements AppStateMachine {
    public static final String ID = "composite";

    private final String machineId;
    private final CompositeProfile profile;
    private final byte[] profileBytes;
    private final CompositeProfileCatalog catalog;
    private final Map<String, RuntimeEntry> runtimesByDigest;
    private final List<ComponentBinding> allComponents;
    private final Map<ComponentGeneration, ComponentBinding> componentsByGeneration;
    private final List<WorkflowBinding> allWorkflows;
    private final CompositeProfileGovernanceRuntime governance;

    /**
     * Constructs a composite using the actual framework effect cap from the
     * chain context. Custom bundles use this factory so quota validation cannot
     * be accidentally omitted.
     */
    public static CompositeStateMachine create(
            AppStateMachineContext context,
            CompositeProfile profile,
            List<AppStateMachine> machines,
            List<CompositeWorkflow> workflows
    ) {
        return create(ID, context, profile, machines, workflows);
    }

    /**
     * Constructs a reusable composite core for a custom provider whose
     * selector ID is distinct from the stock {@code composite} provider.
     */
    public static CompositeStateMachine create(
            String machineId,
            AppStateMachineContext context,
            CompositeProfile profile,
            List<AppStateMachine> machines,
            List<CompositeWorkflow> workflows
    ) {
        Objects.requireNonNull(context, "context");
        int frameworkMaxEffects = context.consensusProfile().orElseThrow(() ->
                new IllegalArgumentException(
                        "composite requires AppStateMachineContext.consensusProfile() (ADR-016)"))
                .effectsMaxPerBlock();
        CompositeGovernanceConfig config = governanceConfig(context);
        verifyGovernedMembershipMode(context, config);
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(
                List.of(new CompositeProfileCatalog.Entry(profile, machines, workflows)),
                frameworkMaxEffects,
                config.mode() == CompositeGovernanceConfig.ProfileMode.GOVERNED
                        ? config.resultDrainBlocks() : null);
        return new CompositeStateMachine(machineId, context.chainId(), catalog,
                profile.digest(), frameworkMaxEffects, config,
                context.membershipView().orElse(null));
    }

    /**
     * Constructs a fixed or governed composite from one immutable executable
     * catalog. The initial digest is the genesis profile; dormant entries can
     * become active only through the governed protocol.
     */
    public static CompositeStateMachine create(
            String machineId,
            AppStateMachineContext context,
            CompositeProfileCatalog catalog,
            byte[] initialProfileDigest
    ) {
        Objects.requireNonNull(context, "context");
        int frameworkMaxEffects = context.consensusProfile().orElseThrow(() ->
                new IllegalArgumentException(
                        "composite requires AppStateMachineContext.consensusProfile() (ADR-016)"))
                .effectsMaxPerBlock();
        CompositeGovernanceConfig config = governanceConfig(context);
        verifyGovernedMembershipMode(context, config);
        return new CompositeStateMachine(machineId, context.chainId(), catalog,
                initialProfileDigest, frameworkMaxEffects, config,
                context.membershipView().orElse(null));
    }

    public static CompositeStateMachine create(
            AppStateMachineContext context,
            CompositeProfileCatalog catalog,
            byte[] initialProfileDigest
    ) {
        return create(ID, context, catalog, initialProfileDigest);
    }

    static CompositeStateMachine forTest(
            CompositeProfile profile,
            List<AppStateMachine> machines,
            List<CompositeWorkflow> workflows,
            int frameworkMaxEffects
    ) {
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(
                List.of(new CompositeProfileCatalog.Entry(profile, machines, workflows)),
                frameworkMaxEffects);
        return new CompositeStateMachine(ID, "test-chain", catalog, profile.digest(),
                frameworkMaxEffects, new CompositeGovernanceConfig(
                CompositeGovernanceConfig.ProfileMode.FIXED, 20, 600, 1_024, 600), null);
    }

    private CompositeStateMachine(
            String machineId,
            String chainId,
            CompositeProfileCatalog catalog,
            byte[] initialProfileDigest,
            int frameworkMaxEffects,
            CompositeGovernanceConfig governanceConfig,
            AppChainMembershipView membershipView
    ) {
        this.machineId = CompositeValidation.id(machineId, "machineId");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        requireCustodyRetained(catalog);
        CompositeProfileCatalog.Entry initial = catalog.require(initialProfileDigest);
        this.profile = initial.profile();
        this.profileBytes = profile.canonicalBytes();
        Map<String, RuntimeEntry> runtimes = new LinkedHashMap<>();
        Map<ComponentGeneration, ComponentBinding> byGeneration = new LinkedHashMap<>();
        Map<WorkflowDescriptor, WorkflowBinding> uniqueWorkflows = new LinkedHashMap<>();
        for (CompositeProfileCatalog.Entry entry : catalog.entries()) {
            List<ComponentBinding> bindings = new ArrayList<>(entry.machines().size());
            for (int index = 0; index < entry.machines().size(); index++) {
                if (entry.machines().get(index) instanceof CompositeStateMachine) {
                    // Fable F-2 (ADR-059 M4a): one composite level owns the outcome buffer and the disclosure rules;
                    // a nested composite would re-scope its components' records and rules.
                    throw new IllegalArgumentException("composite component "
                            + entry.profile().components().get(index).componentId()
                            + " is itself a composite state machine: nesting composites is not supported");
                }
                ComponentBinding binding = new ComponentBinding(
                        entry.profile().components().get(index), entry.machines().get(index));
                bindings.add(binding);
                byGeneration.putIfAbsent(binding.descriptor().generation(), binding);
            }
            List<WorkflowBinding> workflowBindings = new ArrayList<>(entry.workflows().size());
            for (int index = 0; index < entry.workflows().size(); index++) {
                WorkflowBinding binding = new WorkflowBinding(
                        entry.profile().workflows().get(index), entry.workflows().get(index));
                workflowBindings.add(binding);
                uniqueWorkflows.putIfAbsent(binding.descriptor(), binding);
            }
            RuntimeEntry runtime = new RuntimeEntry(entry.profile(), List.copyOf(bindings),
                    List.copyOf(workflowBindings));
            runtimes.put(HexFormat.of().formatHex(entry.digest()), runtime);
        }
        this.runtimesByDigest = Map.copyOf(runtimes);
        this.componentsByGeneration = Map.copyOf(byGeneration);
        this.allComponents = List.copyOf(byGeneration.values());
        this.allWorkflows = List.copyOf(uniqueWorkflows.values());
        if (governanceConfig.mode() == CompositeGovernanceConfig.ProfileMode.FIXED) {
            if (catalog.entries().size() != 1) {
                throw new IllegalArgumentException("fixed composite mode requires a one-entry catalog");
            }
            this.governance = null;
        } else {
            if (membershipView == null) {
                throw new IllegalArgumentException(
                        "governed composite requires AppStateMachineContext.membershipView()");
            }
            this.governance = new CompositeProfileGovernanceRuntime(chainId, governanceConfig,
                    membershipView, catalog, frameworkMaxEffects, profileBytes);
        }
        // Refuse a catalog that redeclares a genesis snapshot series differently before the node starts.
        authenticatedSnapshotSeries();
        authenticatedSnapshotSourceCommitments();
    }

    private static CompositeGovernanceConfig governanceConfig(AppStateMachineContext context) {
        var consensus = context.consensusProfile().orElseThrow();
        long resultWindow = consensus.effectsResultWindowBlocks();
        if (resultWindow < 0 || resultWindow > 10_000_000
                || (consensus.effectsEnabled() && resultWindow == 0)
                || (!consensus.effectsEnabled() && resultWindow != 0)) {
            throw new IllegalArgumentException(
                    "composite effect result window disagrees with the consensus profile");
        }
        return CompositeGovernanceConfig.from(context.settings(), (int) resultWindow);
    }

    private static void verifyGovernedMembershipMode(
            AppStateMachineContext context,
            CompositeGovernanceConfig config
    ) {
        if (config.mode() == CompositeGovernanceConfig.ProfileMode.GOVERNED
                && !"governed".equalsIgnoreCase(
                context.settings().getOrDefault("membership.mode", "static"))) {
            throw new IllegalArgumentException(
                    "governed composite profiles require membership.mode=governed");
        }
    }

    @Override
    public String id() {
        return machineId;
    }

    public CompositeProfile profile() {
        return profile;
    }

    /**
     * Snapshot series of the genesis profile's components only. The selected series are hashed into the
     * state-commitment identity, so dormant catalog entries (installed early for a rolling upgrade) must not
     * contribute: every node computes the same identity whatever future profiles it has installed. A catalog
     * component that redeclares a genesis series must declare it identically; series the genesis profile
     * does not declare are ignored.
     */
    @Override
    public List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
        Map<String, AuthenticatedSnapshotSeriesDescriptorV1> declared = new LinkedHashMap<>();
        for (ComponentBinding component : genesisComponents()) {
            String componentId = component.descriptor().componentId();
            for (var series : component.product().authenticatedSnapshotSeries()) {
                String scopedId = componentId + "." + series.seriesId();
                var previous = declared.putIfAbsent(scopedId, series.withSeriesId(scopedId));
                if (previous != null && !previous.equals(series.withSeriesId(scopedId))) {
                    throw incompatibleSeries(scopedId);
                }
            }
        }
        for (ComponentBinding component : allComponents) {
            String componentId = component.descriptor().componentId();
            for (var series : component.product().authenticatedSnapshotSeries()) {
                String scopedId = componentId + "." + series.seriesId();
                var genesis = declared.get(scopedId);
                if (genesis != null && !genesis.equals(series.withSeriesId(scopedId))) {
                    throw incompatibleSeries(scopedId);
                }
            }
        }
        return declared.values().stream().sorted(
                java.util.Comparator.comparing(AuthenticatedSnapshotSeriesDescriptorV1::seriesId)).toList();
    }

    /** Source verifiers of the genesis series; catalog redeclarations must match, as for the series. */
    @Override
    public List<AuthenticatedSnapshotSourceCommitmentV1> authenticatedSnapshotSourceCommitments() {
        Map<String, AuthenticatedSnapshotSourceCommitmentV1> declared = new LinkedHashMap<>();
        for (ComponentBinding component : genesisComponents()) {
            String componentId = component.descriptor().componentId();
            for (var source : component.product().authenticatedSnapshotSourceCommitments()) {
                String scopedId = componentId + "." + source.seriesId();
                var scoped = source.withSeriesId(scopedId);
                var previous = declared.putIfAbsent(scopedId, scoped);
                if (previous != null && !sameVerifier(previous, scoped)) {
                    throw incompatibleVerifier(scopedId);
                }
            }
        }
        for (ComponentBinding component : allComponents) {
            String componentId = component.descriptor().componentId();
            for (var source : component.product().authenticatedSnapshotSourceCommitments()) {
                String scopedId = componentId + "." + source.seriesId();
                var genesis = declared.get(scopedId);
                if (genesis != null && !sameVerifier(genesis, source)) {
                    throw incompatibleVerifier(scopedId);
                }
            }
        }
        return declared.values().stream().sorted(java.util.Comparator.comparing(
                AuthenticatedSnapshotSourceCommitmentV1::seriesId)).toList();
    }

    private static boolean sameVerifier(AuthenticatedSnapshotSourceCommitmentV1 left,
                                        AuthenticatedSnapshotSourceCommitmentV1 right) {
        return left.algorithm().equals(right.algorithm())
                && left.wireVersion().equals(right.wireVersion())
                && left.compatibilityId().equals(right.compatibilityId());
    }

    private static IllegalStateException incompatibleSeries(String scopedId) {
        return new IllegalStateException("incompatible authenticated snapshot declaration: " + scopedId);
    }

    private static IllegalStateException incompatibleVerifier(String scopedId) {
        return new IllegalStateException("incompatible authenticated snapshot source verifier: " + scopedId);
    }

    /** The genesis profile's component bindings, in profile order; excludes dormant catalog entries. */
    private List<ComponentBinding> genesisComponents() {
        return profile.components().stream()
                .map(descriptor -> componentsByGeneration.get(descriptor.generation()))
                .toList();
    }

    @Override
    public void init(AppStateReader state, AppChainInfo info) {
        if (governance != null) {
            governance.init(state);
        } else {
            verifyRetainedMarker(state);
        }
        for (ComponentBinding component : allComponents) {
            component.product().init(NamespacedStateViews.reader(
                    component.descriptor().componentId(), state), info);
        }
    }

    @Override
    public AdmissionResult validate(
            com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message
    ) {
        return validateAgainstRuntime(message, runtimeFor(profileBytes), 1, null);
    }

    @Override
    public AdmissionResult validateForBlock(
            AppMessage message,
            long candidateHeight,
            AppStateReader committedState
    ) {
        if (candidateHeight < 1) {
            return AdmissionResult.reject("Invalid composite candidate height");
        }
        return validateForBlock(message, new AdmissionContext(candidateHeight, committedState, 0));
    }

    /**
     * ADR-059 addition 16: components see the context over their own namespace; workflows get the composite's
     * committed view and namespace it per component themselves.
     */
    @Override
    public AdmissionResult validateForBlock(
            AppMessage message,
            AdmissionContext context
    ) {
        RuntimeEntry runtime = governance != null
                ? runtimeFor(governance.profileForCandidateHeight(context.candidateHeight(), context.committedState()))
                : runtimeFor(profileBytes);
        return validateAgainstRuntime(message, runtime, context.candidateHeight(), context);
    }

    private AdmissionResult validateAgainstRuntime(
            AppMessage message,
            RuntimeEntry runtime,
            long candidateHeight,
            AdmissionContext admission
    ) {
        String topic = message.getTopic();
        if (FxResultBody.TOPIC.equals(topic)) {
            return AdmissionResult.accept();
        }
        if (org.yanoproject.x.composite.contracts
                .CompositeProfileGovernanceV1.TOPIC.equals(topic)) {
            return governance != null
                    ? AdmissionResult.accept()
                    : AdmissionResult.reject("Composite profile governance is disabled");
        }
        List<ComponentBinding> candidates = runtime.components().stream()
                .filter(component -> component.descriptor().activeAt(candidateHeight))
                .filter(component -> component.descriptor().topics().contains(topic))
                .toList();
        List<WorkflowBinding> workflowCandidates = runtime.workflows().stream()
                .filter(workflow -> workflow.descriptor().activeAt(candidateHeight))
                .filter(workflow -> workflow.descriptor().topics().contains(topic))
                .toList();
        if (topic != null && topic.startsWith("~")
                && !topic.startsWith(L1Observation.TOPIC_PREFIX)
                && candidates.isEmpty()) {
            return AdmissionResult.reject("Unsupported composite framework topic");
        }
        if (candidates.isEmpty() && workflowCandidates.isEmpty()) {
            return AdmissionResult.reject("Unknown composite message topic");
        }
        for (ComponentBinding candidate : candidates) {
            AdmissionResult result = admission != null
                    ? candidate.product().validateForBlock(snapshot(message), admission.withCommittedState(
                    NamespacedStateViews.reader(candidate.descriptor().componentId(), admission.committedState())))
                    : candidate.product().validate(snapshot(message));
            if (!result.isAccepted()) {
                return result;
            }
        }
        for (WorkflowBinding workflow : workflowCandidates) {
            AdmissionResult result = admission != null
                    ? workflow.product().validateForBlock(snapshot(message), admission)
                    : workflow.product().validate(snapshot(message));
            if (!result.isAccepted()) {
                return result;
            }
        }
        return AdmissionResult.accept();
    }

    @Override
    public void apply(
            AppBlockExecutionContext context,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
        AppBlock block = context.block();
        RuntimeEntry runtime = runtimeAtBlockStart(block, writer);
        if (governance != null) {
            governance.processCommands(block, writer);
            governance.captureOperationalStatus(writer, block.height());
        }
        for (ComponentBinding component : runtime.components()) {
            ComponentDescriptor descriptor = component.descriptor();
            if (!descriptor.activeAt(block.height())) {
                continue;
            }
            List<Integer> routed = routeIndexes(
                    context, descriptor.topics()::contains);
            // ADR-059 addition 15: a component's outcome records carry its component id as their source.
            AppBlockExecutionContext route = context.routeToMessageIndexes(routed)
                    .withOutcomeSource(descriptor.componentId());
            // ADR-066 D8, framework item 7: the active profile's subscribed after-commit events, set per block.
            var subscription = afterCommitSubscription(runtime, descriptor.componentId(), block.height());
            if (subscription.isPresent()) route = route.withAfterCommitSubscription(subscription.get());
            component.product().apply(route,
                    NamespacedStateViews.writer(descriptor.componentId(), writer),
                    new OwnedEmitter(block.height(), descriptor, writer, effects));
        }
        for (WorkflowBinding workflow : runtime.workflows()) {
            WorkflowDescriptor descriptor = workflow.descriptor();
            if (!descriptor.activeAt(block.height())) {
                continue;
            }
            List<Integer> routed = routeIndexes(
                    context, descriptor.topics()::contains);
            workflow.product().apply(context.routeToMessageIndexes(routed),
                    new WorkflowContext(block.height(), descriptor, writer, effects));
        }
        clearQuotaCounters(block.height(), writer);
    }

    @Override
    public AdmissionResult validatePrivilegedSystemSubmission(String topic, byte[] body) {
        if (org.yanoproject.x.composite.contracts
                .CompositeProfileGovernanceV1.TOPIC.equals(topic)) {
            if (governance == null) {
                return AdmissionResult.reject("Composite profile governance is disabled");
            }
            return governance.permitsLocalSubmission(body)
                    ? AdmissionResult.accept()
                    : AdmissionResult.reject(
                    "Invalid command or target profile is absent from the local executable catalog");
        }
        List<AppStateMachine> owners = allComponents.stream()
                .filter(component -> component.descriptor().topics().contains(topic))
                .map(ComponentBinding::product)
                .distinct()
                .toList();
        if (owners.isEmpty()) {
            return AdmissionResult.reject("No composite machine owns this privileged topic");
        }
        for (AppStateMachine owner : owners) {
            AdmissionResult result = owner.validatePrivilegedSystemSubmission(
                    topic, body != null ? body.clone() : null);
            if (result == null || !result.isAccepted()) {
                return result != null ? result
                        : AdmissionResult.reject("Composite machine returned no admission result");
            }
        }
        return AdmissionResult.accept();
    }

    @Override
    public Map<String, Object> operationalStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        if (governance != null) {
            status.putAll(governance.operationalStatus());
        } else {
            status.put("mode", "fixed");
            status.put("activeProfileDigest", HexFormat.of().formatHex(profile.digest()));
        }
        Map<String, Object> componentStatuses = new LinkedHashMap<>();
        for (ComponentBinding component : allComponents) {
            Map<String, Object> child = Objects.requireNonNull(
                    component.product().operationalStatus(),
                    "component operationalStatus");
            if (!child.isEmpty()) {
                ComponentGeneration generation = component.descriptor().generation();
                String key = generation.componentId() + "/" + generation.semanticVersion()
                        + "@" + generation.fromHeight();
                componentStatuses.put(key, Map.copyOf(child));
            }
        }
        if (!componentStatuses.isEmpty()) {
            status.put("components", Map.copyOf(componentStatuses));
        }
        Map<String, Object> workflowStatuses = new LinkedHashMap<>();
        for (WorkflowBinding workflow : allWorkflows) {
            Map<String, Object> child = Objects.requireNonNull(workflow.product().operationalStatus(),
                    "workflow operationalStatus");
            if (!child.isEmpty()) {
                WorkflowDescriptor descriptor = workflow.descriptor();
                workflowStatuses.put(descriptor.workflowId() + "/" + descriptor.semanticVersion()
                        + "@" + descriptor.fromHeight(), Map.copyOf(child));
            }
        }
        if (!workflowStatuses.isEmpty()) status.put("workflows", Map.copyOf(workflowStatuses));
        return Map.copyOf(status);
    }

    /** The lowest floor any component of the active profile names, each read through its own namespace. */
    @Override
    public OptionalLong proofRetentionFloor(AppStateReader committedState) {
        OptionalLong lowest = OptionalLong.empty();
        for (ComponentBinding component : runtimeForState(committedState).components()) {
            OptionalLong floor = Objects.requireNonNull(component.product().proofRetentionFloor(
                    NamespacedStateViews.reader(component.descriptor().componentId(), committedState)),
                    "component proofRetentionFloor");
            if (floor.isPresent() && (lowest.isEmpty() || floor.getAsLong() < lowest.getAsLong())) lowest = floor;
        }
        return lowest;
    }

    /**
     * ADR-059 addition 13: the genesis-selected profile's disclosure rules, each component's scoped to its id. An
     * activation may not change them.
     */
    @Override
    public List<DisclosureRule> publicStatePrefixes() {
        RuntimeEntry genesis = runtimeFor(profileBytes);
        return List.copyOf(CompositeOutcomePins.disclosure(genesis.profile().components(), productsOf(genesis)));
    }

    /**
     * ADR-059 D8g §7: the smallest checkpoint interval a component of the genesis-selected profile declares; empty
     * when none publishes. One chain has one anchor thread, so it has one checkpoint rule.
     */
    @Override
    public OptionalLong publicationCheckpointIntervalBlocks() {
        OptionalLong smallest = OptionalLong.empty();
        for (ComponentBinding component : runtimeFor(profileBytes).components()) {
            OptionalLong interval = Objects.requireNonNull(component.product().publicationCheckpointIntervalBlocks(),
                    "component publicationCheckpointIntervalBlocks");
            if (interval.isPresent() && (smallest.isEmpty() || interval.getAsLong() < smallest.getAsLong())) {
                smallest = interval;
            }
        }
        return smallest;
    }

    /** ADR-059 D8g §7 (trigger c): the lowest hint any component names, each read through its own namespace. */
    @Override
    public OptionalLong anchorTargetHint(AppStateReader committedState, AppStateReader anchoredState,
                                         long anchoredHeight) {
        OptionalLong lowest = OptionalLong.empty();
        for (ComponentBinding component : runtimeForState(committedState).components()) {
            OptionalLong hint = Objects.requireNonNull(component.product().anchorTargetHint(
                    NamespacedStateViews.reader(component.descriptor().componentId(), committedState),
                    NamespacedStateViews.reader(component.descriptor().componentId(), anchoredState),
                    anchoredHeight), "component anchorTargetHint");
            if (hint.isPresent() && hint.getAsLong() > anchoredHeight
                    && (lowest.isEmpty() || hint.getAsLong() < lowest.getAsLong())) {
                lowest = hint;
            }
        }
        return lowest;
    }

    private static Function<ComponentDescriptor, AppStateMachine> productsOf(
            RuntimeEntry runtime) {
        Map<ComponentDescriptor, AppStateMachine> products = new LinkedHashMap<>();
        runtime.components().forEach(binding -> products.put(binding.descriptor(), binding.product()));
        return products::get;
    }

    @Override
    public AppCapabilityManifest capabilityManifest() {
        AppCapabilityManifest.Builder manifest = AppCapabilityManifest.builder(
                machineId, profile.profileVersion());
        for (ComponentDescriptor component : profile.components()) {
            manifest.component(new AppCapabilityManifest.Component(
                    component.componentId(), component.semanticVersion(),
                    component.configurationId(),
                    "component/" + component.componentId() + "/v1",
                    component.topics(), component.queryPaths(),
                    AppCapabilityManifest.Origin.COMPOSED));
        }
        for (WorkflowDescriptor workflow : profile.workflows()) {
            manifest.workflow(new AppCapabilityManifest.Workflow(
                    workflow.workflowId(), workflow.semanticVersion(),
                    workflow.participants().stream()
                            .map(ComponentGeneration::componentId).distinct().toList(),
                    workflow.topics().getFirst(), workflow.maxEffectsPerBlock() > 0
                    ? List.of("outbox") : List.of(),
                    AppCapabilityManifest.Origin.COMPOSED));
        }
        Set<String> componentIds = profile.components().stream()
                .map(ComponentDescriptor::componentId).collect(java.util.stream.Collectors.toSet());
        if (profile.bindingIr().length != 0) {
            BindingIrV1 document = BindingIrV1.decode(profile.bindingIr());
            Map<String, String> bindings = new LinkedHashMap<>();
            bindings.put("schema", "yano-x-binding-graph-v1");
            for (var binding : document.bindings()) {
                String prefix = "binding." + binding.id() + ".";
                bindings.put(prefix + "source", binding.sourceComponent());
                bindings.put(prefix + "event", binding.eventId());
                if (binding.target() instanceof BindingIrV1.CommandTarget target) {
                    bindings.put(prefix + "targetKind", "command");
                    bindings.put(prefix + "target", target.component());
                    bindings.put(prefix + "command", target.command());
                } else {
                    var target = (BindingIrV1.EffectTarget) binding.target();
                    bindings.put(prefix + "targetKind", "effect");
                    bindings.put(prefix + "target", target.effectType());
                }
            }
            // ADR-031.3: each rule attachment, keyed by component and zero-padded attachment position, so each
            // component's attachments sort in attachment order (the host stores attributes in sorted key order).
            // ADR-031.4 adds whether it reads state and quantifies over writes. Slot and static-ness come from the
            // profile's resolved rules, because reading write coverage (a kernel declaration fixed by committed
            // configuration) makes a fact rule; the manifest digest stays a function of the profile alone.
            Map<String, List<String>> slots = ruleAttachmentSlots();
            for (var component : document.components()) {
                for (int index = 0; index < component.admission().size(); index++) {
                    var rule = document.rule(component.admission().get(index).rule());
                    String prefix = String.format(java.util.Locale.ROOT, "admission.%s.%02d.", component.id(), index);
                    List<String> resolved = slots.getOrDefault(component.id() + "/" + index, List.of(
                            rule.readsFacts() ? "fact" : "admission", Boolean.toString(rule.isStatic())));
                    bindings.put(prefix + "rule", rule.id());
                    bindings.put(prefix + "command", rule.command() == null ? "*" : rule.command());
                    bindings.put(prefix + "deny", rule.denyCode());
                    bindings.put(prefix + "slot", resolved.get(0));
                    bindings.put(prefix + "static", resolved.get(1));
                    bindings.put(prefix + "reads", Boolean.toString(!rule.reads().isEmpty()));
                    bindings.put(prefix + "writes", Boolean.toString(rule.readsWrites()));
                }
            }
            manifest.crossCutting(new AppCapabilityManifest.CrossCutting("declarative-event-bindings", "1.0.0",
                    true, HexFormat.of().formatHex(profile.digest()), bindings,
                    AppCapabilityManifest.Origin.COMPOSED));
        }
        if (profile.workflows().stream().anyMatch(workflow -> workflow.topics().size() > 1)) {
            Map<String, String> routes = new LinkedHashMap<>();
            for (WorkflowDescriptor workflow : profile.workflows()) {
                for (int index = 0; index < workflow.topics().size(); index++) {
                    routes.put(workflow.workflowId() + ".topic." + index, workflow.topics().get(index));
                }
            }
            manifest.crossCutting(new AppCapabilityManifest.CrossCutting("composite-workflow-routes", "1.0.0",
                    true, HexFormat.of().formatHex(profile.digest()), routes, AppCapabilityManifest.Origin.COMPOSED));
        }
        if (componentIds.contains("approvals")) {
            manifest.crossCutting(capability(AppCapabilityIds.BASIC_APPROVAL,
                    "composite-profile:" + HexFormat.of().formatHex(profile.digest())));
        }
        if (componentIds.contains("domain-actors")
                && componentIds.contains("role-approvals")) {
            manifest.crossCutting(capability(AppCapabilityIds.ACTOR_ROLE_APPROVAL,
                    "composite-profile:" + HexFormat.of().formatHex(profile.digest())));
        }
        if (componentIds.contains("authenticated-map")
                && componentIds.contains("domain-actors")) {
            manifest.crossCutting(capability(AppCapabilityIds.DIRECT_ROLE,
                    "composite-profile:" + HexFormat.of().formatHex(profile.digest())));
        }
        if (profile.components().stream().anyMatch(value -> value.maxEffectsPerBlock() > 0)
                || profile.workflows().stream().anyMatch(value -> value.maxEffectsPerBlock() > 0)) {
            manifest.crossCutting(capability(AppCapabilityIds.OUTBOX_EFFECTS,
                    "composite-profile:" + HexFormat.of().formatHex(profile.digest())));
        }
        for (ComponentDescriptor component : profile.components()) {
            for (String path : component.queryPaths()) {
                manifest.proofSubject(new AppCapabilityManifest.ProofSubject(
                        proofSubjectId(component.componentId(), path), component.componentId(),
                        "component/" + component.componentId() + "/v1",
                        "state-proof"));
            }
        }
        for (ProofSubjectProvider provider : proofSubjectProviders()) {
            for (var descriptor : provider.descriptors(null)) {
                manifest.proofSubject(new AppCapabilityManifest.ProofSubject(
                        descriptor.subjectId(), descriptor.subjectVersion(),
                        descriptor.componentId(), "typed-component-state-v1",
                        "typed-state-proof", descriptor.descriptorDigest()));
            }
        }
        return manifest.build();
    }

    @Override
    public List<ProofSubjectProvider> proofSubjectProviders() {
        List<ProofSubjectProvider> providers = new ArrayList<>();
        providers.add(CompositeProofSubjectProviders.profile());
        for (ComponentDescriptor descriptor : profile.components()) {
            ComponentBinding binding = componentsByGeneration.get(descriptor.generation());
            AppCapabilityManifest childManifest = binding.product().capabilityManifest();
            for (ProofSubjectProvider child : binding.product().proofSubjectProviders()) {
                for (var childDescriptor : child.descriptors(childManifest)) {
                    providers.add(CompositeProofSubjectProviders.component(
                            descriptor.componentId(), child, childDescriptor));
                }
            }
        }
        return List.copyOf(providers);
    }

    private static AppCapabilityManifest.CrossCutting capability(
            String id, String configurationDigest) {
        return new AppCapabilityManifest.CrossCutting(id, "1.0.0", true,
                configurationDigest, Map.of(), AppCapabilityManifest.Origin.COMPOSED);
    }

    private static String proofSubjectId(String component, String path) {
        return ("query:" + component + ":" + path)
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9:._-]", "-");
    }

    @Override
    public void onEffectResult(
            AppBlockExecutionContext context,
            EffectResult result,
            AppStateWriter writer,
            AppEffectEmitter effects
    ) {
        AppBlock block = context.block();
        runtimeAtBlockStart(block, writer);
        byte[] ownerKey = CompositeStateKeys.effectOwnerKey(result.effectId());
        byte[] encodedOwner = writer.get(ownerKey).orElseThrow(() ->
                new IllegalStateException("missing composite effect owner for "
                        + result.effectId().canonical()));
        ComponentGeneration generation;
        try {
            generation = CompositeStateKeys.decodeGeneration(encodedOwner);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalStateException("malformed composite effect owner for "
                    + result.effectId().canonical(), malformed);
        }
        ComponentBinding component = Optional.ofNullable(componentsByGeneration.get(generation))
                .orElseThrow(() -> new IllegalStateException(
                        "composite effect owner references an unavailable generation: " + generation));
        ComponentDescriptor descriptor = component.descriptor();
        // ADR-059 addition 15: outcomes from a component's effect callback carry its id, as in apply.
        component.product().onEffectResult(context.routeToMessageIndexes(List.of())
                        .withOutcomeSource(descriptor.componentId()), result,
                NamespacedStateViews.writer(descriptor.componentId(), writer),
                new OwnedEmitter(block.height(), descriptor, writer, effects));
        writer.delete(ownerKey);
    }

    /**
     * Serves root-fixed component and composite queries. The binding-receipt-key query returns the raw
     * physical state-key bytes for a source message, not a receipt or proof of its presence. Its key is
     * independent of workflow generation so historical receipts remain discoverable after a cutover.
     */
    @Override
    public byte[] query(String path, byte[] params, AppQueryContext state) {
        Objects.requireNonNull(path, "path");
        byte[] safeParams = params != null ? params.clone() : new byte[0];
        RuntimeEntry runtime = runtimeForState(state);
        if ("composite/active-profile-v1".equals(path)) {
            if (safeParams.length != 0) {
                throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                        "active profile query takes no parameters");
            }
            return runtime.profile().canonicalBytes();
        }
        boolean receiptKey = path.startsWith("composite/binding-receipt-key-v1/");
        if (receiptKey || path.startsWith("composite/binding-receipt-v1/")) {
            if (safeParams.length != 0) throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                    "binding receipt query takes no parameters");
            byte[] id;
            try {
                String prefix = receiptKey ? "composite/binding-receipt-key-v1/" : "composite/binding-receipt-v1/";
                id = HexFormat.of().parseHex(path.substring(prefix.length()));
                if (id.length != 32) throw new IllegalArgumentException("message id length");
            } catch (IllegalArgumentException invalid) {
                throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST, "invalid source message id");
            }
            byte[] key = CompositeStateKeys.workflowStateKey("event-bindings", id);
            return receiptKey ? key : state.get(key).orElse(new byte[0]);
        }
        if ("composite/profile-epoch-v1".equals(path)) {
            if (governance == null) {
                throw new AppQueryException(AppQueryException.Code.UNSUPPORTED,
                        "profile epochs are unavailable in fixed mode");
            }
            return governance.queryEpoch(safeParams, state);
        }
        if ("composite/governance-v1".equals(path)) {
            if (governance == null || safeParams.length != 0) {
                throw new AppQueryException(governance == null
                        ? AppQueryException.Code.UNSUPPORTED
                        : AppQueryException.Code.INVALID_REQUEST,
                        governance == null ? "profile governance is disabled"
                                : "governance query takes no parameters");
            }
            return governance.queryStatus(state);
        }
        if ("composite/aggregate-v1".equals(path)) {
            return aggregateQuery(runtime, safeParams, state);
        }

        LegacyQueryAlias alias = runtime.profile().queryAliases().stream()
                .filter(candidate -> candidate.aliasPath().equals(path))
                .findFirst().orElse(null);
        if (alias != null) {
            return componentQuery(runtime, alias.componentId(), alias.localPath(), safeParams, state);
        }

        if (!path.startsWith("components/")) {
            throw new AppQueryException(AppQueryException.Code.UNSUPPORTED,
                    "unsupported composite query path");
        }
        String remainder = path.substring("components/".length());
        int separator = remainder.indexOf('/');
        if (separator <= 0 || separator == remainder.length() - 1) {
            throw new AppQueryException(AppQueryException.Code.UNSUPPORTED,
                    "invalid composite component query path");
        }
        return componentQuery(runtime, remainder.substring(0, separator),
                remainder.substring(separator + 1), safeParams, state);
    }

    private byte[] aggregateQuery(RuntimeEntry runtime, byte[] params, AppQueryContext state) {
        List<AggregateQueryCodecV1.Subquery> queries;
        try {
            queries = AggregateQueryCodecV1.decodeRequest(
                    params, runtime.profile().aggregateQueryLimits());
        } catch (RuntimeException malformed) {
            throw new AppQueryException(AppQueryException.Code.INVALID_REQUEST,
                    "invalid aggregate query request");
        }
        List<AggregateQueryCodecV1.Result> results = queries.stream()
                .map(query -> new AggregateQueryCodecV1.Result(
                        query.componentId(), query.localPath(),
                        componentQuery(runtime, query.componentId(), query.localPath(),
                                query.params(), state)))
                .toList();
        try {
            return AggregateQueryCodecV1.encodeResponse(
                    results, runtime.profile().aggregateQueryLimits());
        } catch (RuntimeException tooLarge) {
            throw new AppQueryException(AppQueryException.Code.FAILED,
                    "aggregate query response exceeds the committed bound");
        }
    }

    private byte[] componentQuery(
            RuntimeEntry runtime,
            String componentId,
            String localPath,
            byte[] params,
            AppQueryContext state
    ) {
        ComponentDescriptor descriptor = runtime.profile().components().stream()
                .filter(candidate -> candidate.componentId().equals(componentId))
                .filter(candidate -> candidate.activeAt(state.committedHeight()))
                .filter(candidate -> candidate.queryPaths().contains(localPath))
                .findFirst().orElseThrow(() -> new AppQueryException(
                        AppQueryException.Code.UNSUPPORTED,
                        "inactive or unsupported component query path"));
        ComponentBinding component = componentsByGeneration.get(descriptor.generation());
        byte[] response = component.product().query(localPath, params.clone(),
                NamespacedStateViews.query(componentId, state));
        if (response == null) {
            throw new IllegalStateException("component query returned null: " + componentId);
        }
        return response.clone();
    }

    private void verifyRetainedMarker(AppStateReader state) {
        if (state.get(CompositeStateKeys.governanceConfigKey()).isPresent()
                || state.get(CompositeStateKeys.currentProfileEpochKey()).isPresent()
                || state.get(CompositeStateKeys.profileEpochKey(0)).isPresent()
                || state.get(CompositeStateKeys.activeProposalKey()).isPresent()
                || state.get(CompositeStateKeys.retiredGenerationDrainsKey()).isPresent()) {
            throw new IllegalStateException(
                    "retained governed composite state cannot be opened in fixed mode");
        }
        Optional<byte[]> marker = state.get(CompositeStateKeys.profileMarkerKey());
        if (marker.isPresent()) {
            if (!Arrays.equals(marker.get(), profileBytes)) {
                throw new IllegalStateException(
                        "retained composite profile marker does not match effective profile");
            }
            return;
        }
        byte[] root = state.stateRoot();
        if (root == null || root.length != 32) {
            throw new IllegalStateException("retained composite state root is invalid");
        }
        if (!Arrays.equals(root, new byte[32])) {
            throw new IllegalStateException(
                    "retained composite profile marker is absent from non-empty state");
        }
    }

    private RuntimeEntry runtimeAtBlockStart(AppBlock block, AppStateWriter writer) {
        byte[] active;
        if (governance != null) {
            active = governance.ensureProfileForHeight(block.height(), writer);
        } else {
            verifyOrCreateMarker(block, writer);
            active = profileBytes;
        }
        return runtimeFor(active);
    }

    private RuntimeEntry runtimeForState(AppStateReader state) {
        byte[] active = state.get(CompositeStateKeys.profileMarkerKey())
                .orElse(profileBytes);
        return runtimeFor(active);
    }

    private RuntimeEntry runtimeFor(byte[] canonicalProfile) {
        byte[] digest = org.yanoproject.x.composite.contracts
                .CompositeCommitmentV1.profileDigest(canonicalProfile);
        RuntimeEntry runtime = runtimesByDigest.get(HexFormat.of().formatHex(digest));
        if (runtime == null || !Arrays.equals(runtime.profile().canonicalBytes(), canonicalProfile)) {
            throw new IllegalStateException(
                    "active composite profile is absent from executable catalog");
        }
        return runtime;
    }

    private void verifyOrCreateMarker(AppBlock block, AppStateWriter writer) {
        byte[] markerKey = CompositeStateKeys.profileMarkerKey();
        var marker = writer.get(markerKey);
        if (marker.isPresent()) {
            if (!Arrays.equals(marker.get(), profileBytes)) {
                throw new IllegalStateException("composite profile marker does not match effective profile");
            }
            return;
        }
        if (block.height() != 1) {
            throw new IllegalStateException("composite profile marker is absent after genesis height");
        }
        writer.put(markerKey, profileBytes.clone());
    }

    /**
     * Removes this block's effect quota counters. Only counters that exist are deleted: deleting an absent key
     * still changes a classic JMT root and costs snapshot budget, and the catalog includes dormant entries
     * whose counters are never written, so an unconditional delete would make the root depend on which
     * profiles a node has installed. Counters are incremented through this same writer, so in-block writes
     * are visible here.
     */
    private void clearQuotaCounters(long blockHeight, AppStateWriter writer) {
        for (ComponentBinding component : allComponents) {
            ComponentDescriptor descriptor = component.descriptor();
            deleteIfPresent(writer, CompositeStateKeys.quotaKey(blockHeight, descriptor.generation()));
        }
        for (WorkflowBinding workflow : allWorkflows) {
            WorkflowDescriptor descriptor = workflow.descriptor();
            deleteIfPresent(writer, CompositeStateKeys.workflowQuotaKey(blockHeight, descriptor));
        }
    }

    private static void deleteIfPresent(AppStateWriter writer, byte[] key) {
        if (writer.get(key).isPresent()) {
            writer.delete(key);
        }
    }

    private static List<Integer> routeIndexes(
            AppBlockExecutionContext context,
            java.util.function.Predicate<String> topicFilter
    ) {
        List<Integer> indexes = new ArrayList<>();
        List<com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage> messages =
                context.messages();
        for (int index = 0; index < messages.size(); index++) {
            if (topicFilter.test(messages.get(index).getTopic())) {
                indexes.add(context.originalMessageIndex(index));
            }
        }
        return List.copyOf(indexes);
    }

    private static com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage snapshot(
            com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message
    ) {
        return AppBlockExecutionContext.machineMessage(message);
    }

    private record ComponentBinding(ComponentDescriptor descriptor, AppStateMachine product) {
    }

    /** The active declarative workflow's after-commit subscriptions for a component at this height, if any. */
    private static Optional<org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents.Subscription>
            afterCommitSubscription(RuntimeEntry runtime, String componentId, long height) {
        for (WorkflowBinding workflow : runtime.workflows()) {
            if (workflow.descriptor().activeAt(height) && workflow.product() instanceof EventBindingWorkflow bindings) {
                return bindings.afterCommitSubscription(componentId);
            }
        }
        return Optional.empty();
    }

    /**
     * ADR-066 D8, framework item 6: a component that retains custody is never retired. Every profile of the catalog
     * keeps it open-ended ({@code untilHeight == 0}); a governed transition that drops or ends it is refused by
     * {@link CompositeProfileGovernanceRuntime}. Item 5: every component's quota covers the effects it needs
     * ({@link AppStateMachine#requiredEffectsPerBlock}).
     */
    private static void requireCustodyRetained(CompositeProfileCatalog catalog) {
        // Codex P3: custody belongs to the namespace, not to one generation. Once a generation of a component id
        // retains custody, every later generation of that id does too, so no replacement can later be retired.
        Map<String, Long> custodySince = new java.util.HashMap<>();
        catalog.componentProducts().forEach((generation, product) -> {
            if (product.product().retainsCustody()) {
                custodySince.merge(generation.componentId(), generation.fromHeight(), Math::min);
            }
        });
        catalog.componentProducts().forEach((generation, product) -> {
            Long since = custodySince.get(generation.componentId());
            if (since != null && generation.fromHeight() >= since && !product.product().retainsCustody()) {
                throw new IllegalArgumentException("a component that retains custody keeps it in every later"
                        + " generation: " + generation.componentId() + " " + generation.semanticVersion() + " at "
                        + generation.fromHeight() + " does not");
            }
        });
        for (CompositeProfileCatalog.Entry entry : catalog.entries()) {
            for (int index = 0; index < entry.machines().size(); index++) {
                ComponentDescriptor descriptor = entry.profile().components().get(index);
                if (entry.machines().get(index).retainsCustody() && descriptor.untilHeight() != 0) {
                    throw new IllegalArgumentException("a component that retains custody cannot be retired: "
                            + descriptor.componentId());
                }
                // ADR-066 D8, framework item 5: a component that needs effects gets a quota it can make progress on.
                int required = entry.machines().get(index).requiredEffectsPerBlock();
                if (descriptor.maxEffectsPerBlock() < required) {
                    throw new IllegalArgumentException("component " + descriptor.componentId()
                            + " needs maxEffectsPerBlock >= " + required + ", has " + descriptor.maxEffectsPerBlock());
                }
            }
        }
    }

    private record WorkflowBinding(WorkflowDescriptor descriptor, CompositeWorkflow product) {
    }

    /** The active profile's resolved rule slots, from its declarative binding workflow; empty without one. */
    private Map<String, List<String>> ruleAttachmentSlots() {
        RuntimeEntry runtime = runtimesByDigest.get(HexFormat.of().formatHex(profile.digest()));
        if (runtime == null) return Map.of();
        for (WorkflowBinding workflow : runtime.workflows()) {
            if (workflow.product() instanceof EventBindingWorkflow bindings) {
                return bindings.ruleAttachmentSlots();
            }
        }
        return Map.of();
    }

    private record RuntimeEntry(CompositeProfile profile,
                                List<ComponentBinding> components,
                                List<WorkflowBinding> workflows) {
    }

    private static int decodeQuota(byte[] encoded) {
        if (encoded.length != Integer.BYTES) {
            throw new IllegalStateException("malformed transient composite quota counter");
        }
        int count = ByteBuffer.wrap(encoded).getInt();
        if (count < 0) {
            throw new IllegalStateException("negative transient composite quota counter");
        }
        return count;
    }

    private static final class OwnedEmitter implements AppEffectEmitter {
        private final long blockHeight;
        private final ComponentDescriptor owner;
        private final AppStateWriter writer;
        private final AppEffectEmitter delegate;

        private OwnedEmitter(
                long blockHeight,
                ComponentDescriptor owner,
                AppStateWriter writer,
                AppEffectEmitter delegate
        ) {
            this.blockHeight = blockHeight;
            this.owner = owner;
            this.writer = writer;
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public EffectId emit(EffectIntent intent) {
            byte[] quotaKey = CompositeStateKeys.quotaKey(blockHeight, owner.generation());
            int used = writer.get(quotaKey).map(CompositeStateMachine::decodeQuota).orElse(0);
            if (used >= owner.maxEffectsPerBlock()) {
                // ADR-066 D8, framework item 5: the signal a machine parks its effect cursor on, as a standalone
                // machine's emitter raises it, so a component's round-robin flush holds in a composite.
                throw new EffectLimitExceededException("component effect quota exceeded: "
                        + owner.componentId());
            }
            EffectId effectId = delegate.emit(intent);
            writer.put(quotaKey, ByteBuffer.allocate(Integer.BYTES).putInt(used + 1).array());
            if (intent.result() == ResultPolicy.CHAIN) {
                byte[] ownerKey = CompositeStateKeys.effectOwnerKey(effectId);
                if (writer.get(ownerKey).isPresent()) {
                    throw new IllegalStateException("duplicate composite effect owner: "
                            + effectId.canonical());
                }
                writer.put(ownerKey, CompositeStateKeys.encodeGeneration(owner.generation()));
            }
            return effectId;
        }

        @Override
        public long pendingCount() {
            return delegate.pendingCount();
        }
    }

    private final class WorkflowContext implements CompositeWorkflowContext {
        private final long blockHeight;
        private final WorkflowDescriptor workflow;
        private final AppStateWriter writer;
        private final AppEffectEmitter delegate;

        private WorkflowContext(
                long blockHeight,
                WorkflowDescriptor workflow,
                AppStateWriter writer,
                AppEffectEmitter delegate
        ) {
            this.blockHeight = blockHeight;
            this.workflow = workflow;
            this.writer = writer;
            this.delegate = delegate;
        }

        @Override
        public AppStateWriter state(ComponentGeneration participant) {
            requireParticipant(participant);
            return NamespacedStateViews.writer(participant.componentId(), writer);
        }

        @Override
        public AppEffectEmitter effects(ComponentGeneration owner) {
            requireParticipant(owner);
            return new WorkflowEmitter(blockHeight, workflow, owner, writer, delegate);
        }

        @Override
        public TopicWire.EffectiveOutcome topicPolicy(String topic) {
            long maximum = writer.get(AppChainConsensusProfileCommitment.markerKey())
                    .map(AppChainConsensusProfileCommitment::decode)
                    .map(profile -> (long) profile.maxMessageBytes()).orElse(1L);
            // The host activates the next height only after machine apply. Queued commands cannot affect this view.
            return new TopicState(writer, maximum).outcome(topic);
        }

        @Override
        public Optional<byte[]> topicSchema(String irHash) {
            return writer.get(TopicKeys.schema(irHash)).map(byte[]::clone);
        }

        @Override
        public int remainingEffectCapacity() {
            int used = writer.get(CompositeStateKeys.workflowQuotaKey(blockHeight, workflow))
                    .map(CompositeStateMachine::decodeQuota).orElse(0);
            return Math.max(0, workflow.maxEffectsPerBlock() - used);
        }

        @Override
        public AppStateWriter workflowState() {
            return new AppStateWriter() {
                @Override public Optional<byte[]> get(byte[] key) {
                    return writer.get(CompositeStateKeys.workflowStateKey(workflow.workflowId(), key))
                            .map(byte[]::clone);
                }
                @Override public void put(byte[] key, byte[] value) {
                    writer.put(CompositeStateKeys.workflowStateKey(workflow.workflowId(), key), value.clone());
                }
                @Override public void delete(byte[] key) {
                    writer.delete(CompositeStateKeys.workflowStateKey(workflow.workflowId(), key));
                }
                @Override public byte[] stateRoot() { return writer.stateRoot().clone(); }
                @Override public long committedHeight() { return writer.committedHeight(); }
            };
        }

        @Override
        public ClaimResult claim(String operationId, byte[] commandHash) {
            byte[] hash = Objects.requireNonNull(commandHash, "commandHash").clone();
            if (hash.length != 32) {
                throw new IllegalArgumentException("workflow commandHash must be 32 bytes");
            }
            byte[] key = CompositeStateKeys.workflowClaimKey(workflow, operationId);
            Optional<byte[]> existing = writer.get(key);
            if (existing.isPresent()) {
                return MessageDigest.isEqual(existing.get(), hash)
                        ? ClaimResult.EXACT_REPLAY : ClaimResult.CONFLICT;
            }
            writer.put(key, hash);
            return ClaimResult.CLAIMED;
        }

        /**
         * ADR-066 D8: an older generation of this workflow stays executable for its pinned after-commit entries; its
         * participants are reachable through this context, and its effects count against this context's quota.
         */
        @Override
        public Optional<CompositeWorkflow> generation(long fromHeight) {
            return allWorkflows.stream()
                    .filter(candidate -> candidate.descriptor().workflowId().equals(workflow.workflowId()))
                    .filter(candidate -> candidate.descriptor().fromHeight() == fromHeight)
                    .map(WorkflowBinding::product).findFirst();
        }

        private void requireParticipant(ComponentGeneration participant) {
            boolean pinned = allWorkflows.stream()
                    .filter(candidate -> candidate.descriptor().workflowId().equals(workflow.workflowId()))
                    .anyMatch(candidate -> candidate.descriptor().participants().contains(participant));
            if (!workflow.participants().contains(participant) && !pinned) {
                throw new IllegalArgumentException("workflow attempted undeclared component access: "
                        + participant);
            }
        }
    }

    private static final class WorkflowEmitter implements AppEffectEmitter {
        private final long blockHeight;
        private final WorkflowDescriptor workflow;
        private final ComponentGeneration owner;
        private final AppStateWriter writer;
        private final AppEffectEmitter delegate;

        private WorkflowEmitter(
                long blockHeight,
                WorkflowDescriptor workflow,
                ComponentGeneration owner,
                AppStateWriter writer,
                AppEffectEmitter delegate
        ) {
            this.blockHeight = blockHeight;
            this.workflow = workflow;
            this.owner = owner;
            this.writer = writer;
            this.delegate = delegate;
        }

        @Override
        public EffectId emit(EffectIntent intent) {
            byte[] quotaKey = CompositeStateKeys.workflowQuotaKey(blockHeight, workflow);
            int used = writer.get(quotaKey).map(CompositeStateMachine::decodeQuota).orElse(0);
            if (used >= workflow.maxEffectsPerBlock()) {
                throw new IllegalStateException("workflow effect quota exceeded: "
                        + workflow.workflowId());
            }
            EffectId effectId = delegate.emit(intent);
            writer.put(quotaKey, ByteBuffer.allocate(Integer.BYTES).putInt(used + 1).array());
            if (intent.result() == ResultPolicy.CHAIN) {
                byte[] ownerKey = CompositeStateKeys.effectOwnerKey(effectId);
                if (writer.get(ownerKey).isPresent()) {
                    throw new IllegalStateException("duplicate composite effect owner: "
                            + effectId.canonical());
                }
                writer.put(ownerKey, CompositeStateKeys.encodeGeneration(owner));
            }
            return effectId;
        }

        @Override
        public long pendingCount() {
            return delegate.pendingCount();
        }
    }
}
