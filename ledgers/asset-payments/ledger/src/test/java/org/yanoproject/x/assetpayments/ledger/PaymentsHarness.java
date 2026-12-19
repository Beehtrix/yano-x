package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcome;
import org.yanoproject.x.framework.api.appchain.effects.EffectOutcomeCommitment;
import org.yanoproject.x.framework.api.appchain.effects.EffectResult;
import org.yanoproject.x.framework.api.appchain.effects.FinalityGate;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Drives the machine block by block over an in-memory state, as the runtime would. */
final class PaymentsHarness {
    static final String CHAIN = "payments-1";
    static final String OBSERVER = "deposits";
    static final String GENESIS = "6c".repeat(32);
    static final long NETWORK_MAGIC = 42;
    static final String POLICY = "f0".repeat(28);
    static final AssetId USDM = AssetId.ofHex(POLICY, "5553444d");
    static final AssetId EURC = AssetId.ofHex(POLICY, "45555243");
    static final byte[] ADA_HASH = filled(28, 0x01);
    static final byte[] USDM_HASH = filled(28, 0x02);
    static final byte[] EURC_HASH = filled(28, 0x03);
    static final String ADA_ADDRESS = enterprise(ADA_HASH);
    static final String USDM_ADDRESS = enterprise(USDM_HASH);
    static final String EURC_ADDRESS = enterprise(EURC_HASH);
    static final long T0 = 1_764_000_000_000L;
    static final Hash32 DOMAIN = GatewayIds.domainId(0, NETWORK_MAGIC, CHAIN, Hash32.ofHex(GENESIS),
            "asset-payments", "anchored-claim-vault-v1", 1);
    static final Hash32 ADA_VAULT = GatewayIds.vaultId(DOMAIN, AssetId.ADA, 0);
    static final Hash32 USDM_VAULT = GatewayIds.vaultId(DOMAIN, USDM, 0);
    static final Hash32 EURC_VAULT = GatewayIds.vaultId(DOMAIN, EURC, 0);
    static final IntentEnvelopeV1.Domain INTENT_DOMAIN = new IntentEnvelopeV1.Domain(NETWORK_MAGIC, 0, CHAIN,
            Hash32.ofHex(GENESIS), "asset-payments");
    /** ADR-071 D6: the intents' replay window, for its key layout (no key depends on the span). */
    static final org.yanoproject.x.framework.api.appchain.replay.ReplayWindow INTENT_WINDOW =
            AssetPaymentsContract.intentWindow(Long.MAX_VALUE);
    static final AssetAccounts KEYS = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
        @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
        @Override public void put(byte[] key, byte[] value) { }
        @Override public void delete(byte[] key) { }
    });

    static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    static String enterprise(byte[] hash) {
        return AddressProvider.getEntAddress(Credential.fromScript(hash), Networks.testnet()).getAddress();
    }

    /** Ledger settings and the matching observer settings, as one chain configuration would carry them. */
    static Map<String, String> settings() {
        Map<String, String> settings = new LinkedHashMap<>();
        String m = "machines.asset-payments.";
        settings.put(m + "domain.address-network-id", "0");
        settings.put(m + "domain.network-magic", String.valueOf(NETWORK_MAGIC));
        settings.put(m + "domain.genesis-id", GENESIS);
        settings.put(m + "deposit-observer-id", OBSERVER);
        settings.put(m + "min-stability-depth", "1");
        String o = "observers." + OBSERVER + ".";
        settings.put(o + "type", "asset-vault-deposit-v1");
        settings.put(o + "domain.address-network-id", "0");
        settings.put(o + "domain.network-magic", String.valueOf(NETWORK_MAGIC));
        settings.put(o + "domain.chain-id", CHAIN);
        settings.put(o + "domain.genesis-id", GENESIS);
        settings.put(o + "min-stability-depth", "1");
        String[][] vaults = {{"lovelace", HexFormat.of().formatHex(ADA_HASH), ADA_ADDRESS, "ADA", "6"},
                {POLICY + ".5553444d", HexFormat.of().formatHex(USDM_HASH), USDM_ADDRESS, "USDM", "6"},
                {POLICY + ".45555243", HexFormat.of().formatHex(EURC_HASH), EURC_ADDRESS, "EURC", "2"}};
        for (int i = 0; i < vaults.length; i++) {
            settings.put(m + "vaults." + i + ".asset", vaults[i][0]);
            settings.put(m + "vaults." + i + ".script-hash", vaults[i][1]);
            settings.put(m + "vaults." + i + ".address", vaults[i][2]);
            settings.put(m + "vaults." + i + ".ticker", vaults[i][3]);
            settings.put(m + "vaults." + i + ".decimals", vaults[i][4]);
            settings.put(o + "vaults." + i + ".asset", vaults[i][0]);
            settings.put(o + "vaults." + i + ".script-hash", vaults[i][1]);
            settings.put(o + "vaults." + i + ".address", vaults[i][2]);
        }
        return OpenVaultFixture.readiness(settings);
    }

    /** Only the observer's own {@code observers.<id>.*} suffixes. */
    static Map<String, String> observerSettings() {
        Map<String, String> out = new TreeMap<>();
        String o = "observers." + OBSERVER + ".";
        settings().forEach((key, value) -> {
            if (key.startsWith(o)) out.put(key.substring(o.length()), value);
        });
        return out;
    }

    static AppStateMachine machine(Map<String, String> settings) {
        return machine(settings, Optional.of(profile(1)));
    }

    static AppStateMachine machine(Map<String, String> settings, Optional<AppChainConsensusProfile> profile) {
        return machine(settings, profile, MEMBERSHIP);
    }

    static AppStateMachine machine(Map<String, String> settings, Optional<AppChainConsensusProfile> profile,
                                   AppChainMembershipView membership) {
        return new AssetPaymentsStateMachineProvider().create(context(settings, profile, membership));
    }

    static AppStateMachineContext context(Map<String, String> settings, Optional<AppChainConsensusProfile> profile,
                                          AppChainMembershipView membership) {
        // ADR-066 D8: settings naming a component id stand for a composite's payments component, which the composite
        // gives that id and the topics its ledger handles.
        String component = settings.get("machines.asset-payments.component-id");
        Map<String, String> mirrored = OpenVaultFixture.mirror(new LinkedHashMap<>(settings));
        return new AppStateMachineContext() {
            @Override public String chainId() { return CHAIN; }
            @Override public Map<String, String> settings() { return mirrored; }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() { return profile; }
            @Override public Optional<AppChainMembershipView> membershipView() { return Optional.of(membership); }
            @Override public Optional<String> componentId() { return Optional.ofNullable(component); }
            @Override public List<String> componentOwnedTopics() {
                return component == null ? List.of() : AssetPaymentsSettings.parse(CHAIN, mirrored)
                        .componentOwnedTopics();
            }
        };
    }

    /** Three governing members, threshold two; the default sender of {@link #block} is none of them. */
    static final List<byte[]> MEMBERS = List.of(filled(32, 0x71), filled(32, 0x72), filled(32, 0x73));
    static final AppChainMembershipView MEMBERSHIP = height -> new AppChainMembershipEpoch(0,
            MEMBERS.stream().map(HexFormat.of()::formatHex).toList(), 2);
    static final byte[] DEFAULT_SENDER = filled(32, 0x5e);

    /** A minimal v1 consensus profile with effects disabled and the default forward skew. */
    static AppChainConsensusProfile profile(int l1StabilityDepth) {
        return profile(l1StabilityDepth, false);
    }

    static AppChainConsensusProfile profile(int l1StabilityDepth, boolean effects) {
        return profile(l1StabilityDepth, effects, effects ? 16_384 : 0, effects ? 1_000 : 0);
    }

    /** A profile with effects enabled, the given payload limit, and the given expiry and result window. */
    static AppChainConsensusProfile effectsProfile(int maxPayloadBytes, long expiryBlocks) {
        return profile(1, true, maxPayloadBytes, expiryBlocks);
    }

    private static AppChainConsensusProfile profile(int l1StabilityDepth, boolean effects, int maxPayloadBytes,
                                                    long expiryBlocks) {
        int message = 64 * 1024;
        return new AppChainConsensusProfile(AppChainConsensusProfile.SCHEMA_VERSION, message, 100,
                message + AppChainConfig.BLOCK_ENVELOPE_HEADROOM_BYTES + AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES,
                l1StabilityDepth, l1StabilityDepth, AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS,
                false, effects, effects ? 64 : 0, maxPayloadBytes, expiryBlocks, expiryBlocks,
                FinalityGate.APP_FINAL, EffectOutcomeCommitment.PER_EFFECT, false, List.of());
    }

    record Message(String topic, byte[] body, byte[] sender) {
        Message(String topic, byte[] body) {
            this(topic, body, DEFAULT_SENDER);
        }
    }

    /** One member's copy of a governed command (D14), as its privileged submission would sequence it. */
    static Message governance(int member, PaymentsGovernanceV1.Command command) {
        return new Message(PaymentsGovernanceV1.TOPIC, command.encode(), MEMBERS.get(member));
    }

    static Message intent(PaymentsMessageV1 message) {
        return new Message(AssetPaymentsContract.INTENT_TOPIC, message.encode());
    }

    static Message deposit(L1Observation observation) {
        return new Message(observation.topic(), observation.encode());
    }

    // ------------------------------------------------------------------ signing helpers

    static IntentEnvelopeV1 envelope(byte[] account, String action, IntentEnvelopeV1.Authorizer who, int nonce,
                                     long notAfter, byte[] body) {
        byte[] nonceBytes = new byte[16];
        nonceBytes[0] = (byte) (nonce >>> 8);
        nonceBytes[1] = (byte) nonce;
        return new IntentEnvelopeV1(INTENT_DOMAIN, action, account, who, nonceBytes, notAfter, body);
    }

    static PaymentsMessageV1.Owner owner(TestWallet wallet, IntentEnvelopeV1 envelope) {
        byte[][] cose = wallet.signData(envelope.encode());
        return new PaymentsMessageV1.Owner(cose[0], cose[1]);
    }

    static PaymentsMessageV1.Session session(byte[] sessionSeed, IntentEnvelopeV1 envelope) {
        return new PaymentsMessageV1.Session(envelope.encode(), WalletEd25519.sign(envelope.encode(), sessionSeed));
    }

    static PaymentsMessageV1.Rotation rotation(TestWallet current, TestWallet next, IntentEnvelopeV1 envelope) {
        byte[][] first = current.signData(envelope.encode());
        byte[][] second = next.signData(envelope.encode());
        return new PaymentsMessageV1.Rotation(first[0], first[1], second[0], second[1]);
    }

    static Hash32 intentId(IntentEnvelopeV1 envelope) {
        return GatewayIds.intentId(envelope.encode());
    }

    // ------------------------------------------------------------------ the ledger under test

    final TreeMap<String, byte[]> state = new TreeMap<>();
    /**
     * ADR-059 D14 (r28): every outcome record the machine emitted in a block that applied, in emission order, as the
     * runtime's outcome buffer collects them (a failed block's records are discarded with it).
     */
    final List<OutcomeRecordV1> outcomes = new ArrayList<>();
    /** The outcome records of the latest block applied. */
    List<OutcomeRecordV1> blockOutcomes = List.of();
    /** Every effect the machine emitted, with its id, in emission order (effects mode only). */
    final List<Map.Entry<EffectId, EffectIntent>> emitted = new ArrayList<>();
    AppStateMachine machine;
    long height;
    long senderSeq;
    private byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
    private final AppEffectEmitter effects;
    private int ordinal;
    /** Intents the recording emitter refuses, as the runtime refuses one over a per-block limit. */
    java.util.function.Predicate<EffectIntent> refuse = intent -> false;
    /** The runtime's per-block effect cap, as {@code effects.max-per-block} enforces it. */
    int maxPerBlock = Integer.MAX_VALUE;

    PaymentsHarness() {
        this(settings());
    }

    PaymentsHarness(Map<String, String> settings) {
        this(settings, false);
    }

    /** With {@code effects}, the chain's profile enables effects and a recording emitter collects them. */
    PaymentsHarness(Map<String, String> settings, boolean effects) {
        this(settings, profile(1, effects));
    }

    PaymentsHarness(Map<String, String> settings, AppChainConsensusProfile profile) {
        this(settings, profile, MEMBERSHIP);
    }

    PaymentsHarness(Map<String, String> settings, AppChainConsensusProfile profile,
                    AppChainMembershipView membership) {
        this(settings, profile, membership, true);
    }

    /**
     * With {@code ready}, the chain starts with the gateway readiness facts committed ({@link #seedReadiness}), so a
     * test of anything else credits deposits as before. Without it the chain starts with none, and the frozen
     * reference, which predates the readiness gates, is not run.
     */
    PaymentsHarness(Map<String, String> settings, AppChainConsensusProfile profile,
                    AppChainMembershipView membership, boolean ready) {
        boolean effects = profile.effectsEnabled();
        machine = machine(settings, Optional.of(profile), membership);
        machine.init(writer(), null);
        if (ready) seedReadiness(settings);
        this.effects = !effects ? null : emitter(emitted, () -> ordinal++, () -> ordinal);
        componentMode = settings.containsKey("machines.asset-payments.component-id");
        componentId = settings.get("machines.asset-payments.component-id");
        // A component's intents enter through the binding workflow, not its apply (ADR-066 D8), so the standalone
        // reference is not its parity baseline.
        if (Parity.ENABLED && !componentMode && ready) {
            reference = LegacyAssetPaymentsStateMachine.create(context(settings, Optional.of(profile), membership));
            reference.init(writer(referenceState), null);
            referenceEffects = !effects ? null : emitter(referenceEmitted, () -> referenceOrdinal++,
                    () -> referenceOrdinal);
        } else {
            reference = null;
            referenceEffects = null;
        }
    }

    /**
     * Gateway readiness gates: commits the facts the observers would report once the gateway's L1 setup is verified,
     * as genesis-time state: the exit-mode thread placed and every dedicated vault's shards verified, and, on a chain
     * without an open vault, the anchor gate (a bootstrap at height 0 and an advance). An open-vault chain's tests open
     * the anchor and open-vault shard gate themselves ({@link OpenVaultFixture.Chain#openGate}).
     */
    private void seedReadiness(Map<String, String> settings) {
        AppStateWriter state = writer();
        readiness(AssetPaymentsSettings.parse(CHAIN, OpenVaultFixture.mirror(new LinkedHashMap<>(settings))))
                .forEach(state::put);
    }

    /** The logical keys and values of {@link #seedReadiness}, in write order. */
    static Map<byte[], byte[]> readiness(AssetPaymentsSettings parsed) {
        Map<byte[], byte[]> facts = new LinkedHashMap<>();
        facts.put(AssetPaymentsContract.readyThreadKey(),
                new PaymentsRecords.ReadyFactV1(Hash32.of(filled(32, 0xe1))).encode());
        for (PaymentsRecords.RegistryEntryV1 vault : parsed.vaults()) {
            facts.put(AssetPaymentsContract.readyShardsKey(vault.vaultId()),
                    new PaymentsRecords.ReadyFactV1(Hash32.of(filled(32, 0xe2))).encode());
        }
        if (parsed.openVault().isEmpty()) {
            facts.put(AssetPaymentsContract.openVaultGateKey(), PaymentsRecords.OpenVaultGateV1.NONE
                    .withAnchorBootstrap(Hash32.of(filled(32, 0xe3)), 0)
                    .withAnchorAdvance(Hash32.of(filled(32, 0xe4))).encode());
        }
        return facts;
    }

    private AppEffectEmitter emitter(List<Map.Entry<EffectId, EffectIntent>> into,
                                     java.util.function.IntSupplier next, java.util.function.IntSupplier current) {
        return new AppEffectEmitter() {
            @Override
            public EffectId emit(EffectIntent intent) {
                if (refuse.test(intent) || current.getAsInt() >= maxPerBlock) {
                    throw new org.yanoproject.x.framework.api.appchain.effects.EffectLimitExceededException(
                            "effects.max-per-block exceeded");
                }
                EffectId id = new EffectId(CHAIN, height, next.getAsInt());
                into.add(Map.entry(id, intent));
                return id;
            }

            @Override
            public long pendingCount() {
                return 0;
            }
        };
    }

    // ------------------------------------------------------------------ ADR-066 I63 parity

    /**
     * The machine as of da026c849, before D7 (I63). With parity on (the default; {@code -Dpayments.parity=false}
     * turns it off), every block runs on it too, from the same pre-state, and must produce the same state, effects,
     * failure, admission answers and diagnostics as the machine under test.
     */
    final AppStateMachine reference;
    private final TreeMap<String, byte[]> referenceState = new TreeMap<>();
    private final List<Map.Entry<EffectId, EffectIntent>> referenceEmitted = new ArrayList<>();
    private final AppEffectEmitter referenceEffects;
    private int referenceOrdinal;
    /** Blocks compared with the reference by this harness. */
    int parityBlocks;

    /** Incorporates one terminal effect outcome in a new block, before that block's (empty) messages. */
    void effectResult(long timestamp, EffectId id, EffectIntent intent, EffectOutcome outcome) {
        lastTimestamp = timestamp;
        height++;
        ordinal = 0;
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prevHash, 0, new byte[0], timestamp,
                AppBlockCodec.messagesRoot(List.of()), new byte[32], List.of(), filled(32, 0x5e),
                FinalityCert.empty());
        prevHash = AppBlockCodec.blockHash(block);
        AppBlockExecutionContext context = withOutcomes(AppBlockExecutionContext.fromValidatedBlock(block));
        EffectResult result = new EffectResult(id, intent.type(), intent.scope(), outcome, new byte[0], null, height);
        run(context, List.of(), (target, writer, emitter) -> executing(target, context, writer, (view, state) -> {
            target.onEffectResult(view, result, state, emitter);
            target.apply(view, state, emitter);
        }));
    }

    private interface Step {
        void run(AppStateMachine target, AppStateWriter writer, AppEffectEmitter effects);
    }

    /** The block's context with a fresh outcome buffer, as the runtime attaches one with the machine's id. */
    private AppBlockExecutionContext withOutcomes(AppBlockExecutionContext context) {
        buffer = new OutcomeBuffer(context.block().height());
        return context.withOutcomes(buffer, machine.id());
    }

    private OutcomeBuffer buffer;

    /** Runs one block on the machine and, with parity, on the reference from the same pre-state, and compares. */
    private void run(AppBlockExecutionContext context, List<AppMessage> messages, Step step) {
        int emittedBefore = emitted.size();
        blockOutcomes = List.of();
        if (reference != null) {
            referenceState.clear();
            referenceState.putAll(state);
            referenceEmitted.clear();
            referenceOrdinal = 0;
            // G6: admission is judged for the block being applied, at its height.
            long candidate = context.block().height();
            for (AppMessage message : messages) {
                Parity.sameAdmission(machine.validate(message), reference.validate(message), "validate");
                Parity.sameAdmission(admission(machine, message, writer(), candidate),
                        admission(reference, message, writer(referenceState), candidate), "validateForBlock");
            }
        }
        List<String> trace = new ArrayList<>();
        java.util.Set<Integer> failedWrites = new java.util.HashSet<>();
        RuntimeException failure = null;
        // ADR-067 M3: under the executor, an attempt that fails in any way is discarded whole and the block applied
        // again with the executor off, as the runtime does with mode on (D7); that attempt decides.
        TreeMap<String, byte[]> before = new TreeMap<>(state);
        executorAttempt = executorThreads > 0 && !componentMode;
        WriteFailure failing = (ordinal, key) -> {
            boolean fails = failWrite.test(key);
            if (fails) failedWrites.add(ordinal);
            return fails;
        };
        try {
            step.run(machine, tracing(state, trace, failing, null), effects);
        } catch (RuntimeException thrown) {
            failure = thrown;
        }
        if (executorAttempt && (failure != null || executorShadow)) {
            if (failure != null) executorRetries++;
            state.clear();
            state.putAll(before);
            trace.clear();
            failedWrites.clear();
            while (emitted.size() > emittedBefore) emitted.removeLast();
            executorAttempt = false;
            failure = null;
            try {
                step.run(machine, tracing(state, trace, failing, null), effects);
            } catch (RuntimeException thrown) {
                failure = thrown;
            }
        }
        executorAttempt = false;
        if (reference != null) {
            // G5, Z4: the reference writes through its own trace and fails exactly the writes, by their position in
            // the block's writes, that the machine's predicate failed, without calling the predicate, so it can never
            // satisfy a test's assertion about the machine, and two writes to one key are told apart.
            List<String> referenceTrace = new ArrayList<>();
            // ADR-059 r28: the reference writes each receipt into state; the machine emits it as an outcome record
            // instead. Those writes are set aside (not traced, not counted, not stored) and compared with the outcomes.
            List<byte[][]> referenceReceipts = new ArrayList<>();
            RuntimeException expected = null;
            try {
                step.run(reference, tracing(referenceState, referenceTrace,
                        (ordinal, key) -> failedWrites.contains(ordinal), referenceReceipts), referenceEffects);
            } catch (RuntimeException thrown) {
                expected = thrown;
            }
            parityBlocks++;
            Parity.sameOutcome(height, failure, expected);
            Parity.sameWrites(height, trace, referenceTrace);
            if (failure == null) {
                Parity.sameReceipts(height, buffer.records(), referenceReceipts);
                Parity.sameState(height, state, referenceState);
                Parity.sameEffects(height, emitted.subList(emittedBefore, emitted.size()), referenceEmitted);
                if (!machine.operationalStatus().equals(reference.operationalStatus())) {
                    throw new AssertionError("I63: diagnostics differ at height " + height + ": "
                            + machine.operationalStatus() + " vs " + reference.operationalStatus());
                }
            }
        }
        Golden.record(this, height, digest(), emitted.subList(emittedBefore, emitted.size()), failure);
        if (failure != null) throw failure;
        blockOutcomes = buffer.records();
        outcomes.addAll(blockOutcomes);
        blockTimes.put(height, context.block().timestamp());
        blockMessages.put(height, new BlockMessages(context.block().messagesRoot(),
                context.block().messages().size()));
    }

    /** validateForBlock's answer, or the failure it throws (a failed read keeps the message for retry). */
    private Object admission(AppStateMachine target, AppMessage message, AppStateWriter committed, long candidate) {
        try {
            return target.validateForBlock(message, candidate, committed);
        } catch (RuntimeException failure) {
            return failure.getClass();
        }
    }

    /** Keys whose read fails as an unavailable store would, to test that such failures propagate. */
    java.util.function.Predicate<byte[]> failRead = key -> false;
    /** Keys whose put or delete fails as an unavailable store would (H4). */
    java.util.function.Predicate<byte[]> failWrite = key -> false;
    /** What a failing read throws: an unavailable store, or (a store that reports) a bad argument. */
    java.util.function.Supplier<RuntimeException> readFailure = () -> new IllegalStateException("store unavailable");

    AppStateWriter writer() {
        return writer(state);
    }

    /** Whether the write at {@code ordinal} (its position among the block's writes) to {@code key} fails. */
    interface WriteFailure {
        boolean fails(int ordinal, byte[] key);
    }

    /**
     * A writer over {@code state} that records every put and delete, in order and including one that fails, in
     * {@code trace}, and fails a write when {@code failing} says so.
     */
    private AppStateWriter tracing(TreeMap<String, byte[]> state, List<String> trace, WriteFailure failing,
                                   List<byte[][]> receipts) {
        return new AppStateWriter() {
            @Override public Optional<byte[]> get(byte[] key) {
                if (failRead.test(key)) throw readFailure.get();
                return Optional.ofNullable(state.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
            }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public void put(byte[] key, byte[] value) {
                if (receipts != null && Parity.isLegacyReceipt(key)) {
                    receipts.add(new byte[][] {key.clone(), value.clone()});
                    return;
                }
                trace.add("put " + HexFormat.of().formatHex(key) + " " + HexFormat.of().formatHex(value));
                if (failing.fails(trace.size() - 1, key)) throw new IllegalStateException("store unavailable");
                state.put(HexFormat.of().formatHex(key), value.clone());
            }
            @Override public void delete(byte[] key) {
                trace.add("delete " + HexFormat.of().formatHex(key));
                if (failing.fails(trace.size() - 1, key)) throw new IllegalStateException("store unavailable");
                state.remove(HexFormat.of().formatHex(key));
            }
        };
    }

    private AppStateWriter writer(TreeMap<String, byte[]> state) {
        return new AppStateWriter() {
            @Override public Optional<byte[]> get(byte[] key) {
                if (failRead.test(key)) throw readFailure.get();
                return Optional.ofNullable(state.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
            }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public void put(byte[] key, byte[] value) {
                if (failWrite.test(key)) throw new IllegalStateException("store unavailable");
                state.put(HexFormat.of().formatHex(key), value.clone());
            }
            @Override public void delete(byte[] key) {
                if (failWrite.test(key)) throw new IllegalStateException("store unavailable");
                state.remove(HexFormat.of().formatHex(key));
            }
        };
    }

    /** The timestamp of the latest block applied, which a committed query reads as its block time. */
    long lastTimestamp;
    /** A query context that cannot give the committed block's time (H3), as a host without it would. */
    boolean blockTimeUnavailable;

    /**
     * Applies one block. As production does with a candidate whose application throws, a failing block is discarded
     * whole: the state, height, chain hash, sender sequence and recorded effects return to what they were (H4), and
     * the failure propagates.
     */
    void block(long timestamp, Message... messages) {
        TreeMap<String, byte[]> savedState = new TreeMap<>(state);
        long savedHeight = height;
        long savedTimestamp = lastTimestamp;
        byte[] savedPrev = prevHash;
        long savedSeq = senderSeq;
        int savedEmitted = emitted.size();
        try {
            applyBlock(timestamp, messages);
        } catch (RuntimeException failure) {
            state.clear();
            state.putAll(savedState);
            height = savedHeight;
            lastTimestamp = savedTimestamp;
            prevHash = savedPrev;
            senderSeq = savedSeq;
            while (emitted.size() > savedEmitted) emitted.removeLast();
            throw failure;
        }
    }

    /** A digest of the whole state, standing in for the state root this harness does not compute. */
    byte[] digest() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        state.forEach((key, value) -> {
            out.writeBytes(key.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.write(0);
            out.writeBytes(value);
            out.write(0);
        });
        return com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(out.toByteArray());
    }

    private void applyBlock(long timestamp, Message... messages) {
        lastTimestamp = timestamp;
        height++;
        ordinal = 0;
        byte[] sender = DEFAULT_SENDER;
        List<AppMessage> appMessages = new ArrayList<>();
        for (Message message : messages) {
            long sequence = ++senderSeq;
            appMessages.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(CHAIN, message.topic(), message.sender(), sequence,
                            4_000_000_000L, message.body()))
                    .chainId(CHAIN).topic(message.topic()).sender(message.sender()).senderSeq(sequence)
                    .expiresAt(4_000_000_000L).body(message.body())
                    .authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64]).build());
        }
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prevHash, 0, new byte[0], timestamp,
                AppBlockCodec.messagesRoot(appMessages), new byte[32], appMessages, sender, FinalityCert.empty());
        prevHash = AppBlockCodec.blockHash(block);
        AppBlockExecutionContext outcomes = withOutcomes(AppBlockExecutionContext.fromValidatedBlock(block));
        AppBlockExecutionContext context = prefetch == null ? outcomes : outcomes.withPrefetch(prefetch);
        run(context, appMessages, (target, writer, emitter) -> {
            executing(target, context, writer, (view, state) -> target.apply(view, state, emitter));
            if (componentMode && target == machine) decideIntents(target, context, writer, emitter, componentId);
        });
    }

    /**
     * ADR-067 M3: when positive, the machine applies each block under the framework's parallel executor
     * ({@code BlockExecutor}) with this many threads and {@link #executorMinRun}; an attempt that aborts is applied
     * again with the executor off. {@code -Dpayments.executor.threads=N} turns it on for every harness, so the whole
     * suite, with its per-block parity against the legacy machine, can run under the executor.
     */
    int executorThreads = Integer.getInteger("payments.executor.threads", 0);
    int executorMinRun = Integer.getInteger("payments.executor.min-run", 1);
    /** The executor's worker pool; a test may run the workers on the applying thread to fix their order. */
    java.util.concurrent.Executor executorPool = HarnessCandidate.POOL;
    /** The node's executor settings and counters for this harness (one per harness, like one node). */
    org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution executorNode;
    /** {@code shadow}: each block is applied under the executor, discarded, and applied again with it off. */
    boolean executorShadow;
    /** Executor attempts that aborted, and so were applied again with the executor off. */
    int executorRetries;
    /** Whether the machine's current attempt runs under the executor. */
    private boolean executorAttempt;

    /** One step body: the machine's callbacks for a block, against a view and the state it writes. */
    private interface Body {
        void run(AppBlockExecutionContext context, AppStateWriter state);
    }

    /**
     * Runs {@code body} for {@code target}: directly, or for the machine's executor attempt, against a candidate over
     * {@code writer} with the executor bound and a fresh outcome buffer, whose records join the block's only when the
     * attempt is kept, as the runtime keeps them.
     */
    private void executing(AppStateMachine target, AppBlockExecutionContext context, AppStateWriter writer, Body body) {
        if (target != machine || !executorAttempt) {
            body.run(context, writer);
            return;
        }
        if (executorNode == null) {
            executorNode = org.yanoproject.x.framework.runtime.appchain.parallel.ParallelBlockExecution.configured(
                    org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode.ON, executorMinRun);
        }
        HarnessCandidate candidate = new HarnessCandidate(writer, () -> state, failRead, readFailure,
                context.block().height());
        var executor = executorNode.executor(candidate, machine.parallelExecution(), executorPool,
                executorThreads);
        OutcomeBuffer attempt = new OutcomeBuffer(context.block().height());
        AppBlockExecutionContext view = AppBlockExecutionContext.fromValidatedBlock(context.block())
                .withOutcomes(attempt, machine.id());
        if (context.prefetchAvailable()) view = view.withPrefetch(prefetch);
        body.run(view.withParallelExecutor(executor), candidate);
        if (executor.aborted()) {
            throw new org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionAbortedException(
                    "a parallel run of block " + context.block().height() + " aborted");
        }
        if (executorShadow) return; // shadow keeps only the serial attempt
        executor.keep();
        for (OutcomeRecordV1 record : attempt.records()) {
            buffer.emitter(record.source()).emit(record.lookupKey(), record.body());
        }
    }

    /** ADR-067 D6: when set, each block's context binds read-ahead to it, as the runtime binds the candidate's. */
    java.util.function.Consumer<java.util.Collection<byte[]>> prefetch;

    /** ADR-066 D8: a payments component's settings; its intents are decided by the kernel, as the workflow does. */
    final boolean componentMode;
    /** The component id of a component-mode harness, the source of its receipts. */
    final String componentId;

    /** Runs each intent through the component kernel and commits an approved plan, as the binding workflow would. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void decideIntents(AppStateMachine target, AppBlockExecutionContext context, AppStateWriter writer,
                                      AppEffectEmitter effects, String componentId) {
        var kernel = (org.yanoproject.x.framework.api.appchain.transition.TransitionKernel) target.transitionKernel()
                .orElseThrow();
        List<AppMessage> messages = context.messages();
        for (int index = 0; index < messages.size(); index++) {
            AppMessage message = messages.get(index);
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) continue;
            Object command;
            try {
                command = kernel.codec().decode(message.getBody());
            } catch (RuntimeException malformed) {
                continue;
            }
            if (!kernel.admit(command).isAccepted()) continue;
            var transition = org.yanoproject.x.framework.api.appchain.transition.TransitionContext.of(
                    context.block(), context.originalMessageIndex(index), message);
            Object facts = kernel.facts(command, transition, writer);
            var decision = kernel.decide(command, transition, facts);
            if (decision instanceof org.yanoproject.x.framework.api.appchain.transition.TransitionDecision.Approved
                    approved) {
                // As the binding workflow does: the plan's writes, then its outcomes under the component id.
                org.yanoproject.x.framework.api.appchain.transition.TransitionPlans.commit(approved.plan(), writer,
                        effects != null ? effects : AppEffectEmitter.rejecting("effects are disabled"),
                        context.withOutcomeSource(componentId).outcomes());
            }
        }
    }

    Optional<byte[]> get(byte[] key) {
        return writer().get(key);
    }

    /** A committed query against the current state, as the effect context's {@code query} would run it. */
    byte[] query(String path, byte[] params) {
        return machine.query(path, params, new org.yanoproject.x.framework.api.appchain.AppQueryContext() {
            @Override public Optional<byte[]> get(byte[] key) { return PaymentsHarness.this.get(key); }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public long committedHeight() { return height; }
            @Override public java.util.OptionalLong committedBlockTimestampMs() {
                return height == 0 || blockTimeUnavailable ? java.util.OptionalLong.empty()
                        : java.util.OptionalLong.of(lastTimestamp);
            }
        });
    }

    BigInteger balance(Hash32 vault, TestWallet wallet) {
        return get(KEYS.exitLeafKey(vault, wallet.accountId())).map(ExitLeafV1::decode).map(ExitLeafV1::amount)
                .orElse(BigInteger.ZERO);
    }

    BigInteger minAda(Hash32 vault, TestWallet wallet) {
        return get(KEYS.exitLeafKey(vault, wallet.accountId())).map(ExitLeafV1::decode)
                .map(ExitLeafV1::vaultLovelace).orElse(BigInteger.ZERO);
    }

    Optional<ExitLeafV1> leaf(Hash32 vault, TestWallet wallet) {
        return get(KEYS.exitLeafKey(vault, wallet.accountId())).map(ExitLeafV1::decode);
    }

    AssetAccounts.VaultCounters counters(Hash32 vault) {
        return get(KEYS.countersKey(vault)).map(AssetAccounts.VaultCounters::decode)
                .orElse(AssetAccounts.VaultCounters.ZERO);
    }

    /** Each height's block timestamp, for the block entries this harness stands in for. */
    private final Map<Long, Long> blockTimes = new java.util.HashMap<>();
    /** Each height's message root and count, for the same entries. */
    private final Map<Long, BlockMessages> blockMessages = new java.util.HashMap<>();

    private record BlockMessages(byte[] root, int count) { }

    /**
     * The block entry (ADR-071 D1–D3) of {@code height} as a node commits it: the block's messages, its outcome
     * records' root and count, and its timestamp. The harness keeps no trie, so the parent state root is a stand-in.
     */
    org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex.BlockRecord entry(long at) {
        List<byte[]> hashes = outcomes.stream().filter(record -> record.height() == at)
                .map(OutcomeRecordV1::hash).toList();
        BlockMessages messages = blockMessages.get(at);
        return new org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex.BlockRecord(
                messages.root(), messages.count(),
                org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys.outcomesRoot(hashes), hashes.size(),
                blockTimes.get(at), filled(32, 0x3d));
    }

    /**
     * ADR-059 addition 15, as a node's outcome index answers it: the record of {@code source} and {@code lookupKey}
     * (or at {@code recordHeight} and {@code ordinal}), with its Merkle path and block entry, under the root at
     * {@code rootHeight} (the latest when empty). The harness keeps no trie, so the outer state proof is a stand-in.
     */
    org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup outcomeProof(
            String source, byte[] lookupKey, java.util.OptionalLong recordHeight, java.util.OptionalInt ordinal,
            java.util.OptionalLong rootHeight) {
        long rootAt = rootHeight.orElse(height);
        if (rootAt < 1 || rootAt > height) {
            return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.of(
                    org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.Status.NO_ROOT);
        }
        Optional<OutcomeRecordV1> found;
        if (recordHeight.isPresent()) {
            found = outcomes.stream().filter(record -> record.height() == recordHeight.getAsLong()
                    && record.ordinal() == ordinal.getAsInt()).findFirst();
        } else {
            found = outcomes.stream().filter(record -> record.source().equals(source)
                    && Arrays.equals(record.lookupKey(), lookupKey)).findFirst();
        }
        if (found.isEmpty()) {
            return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.of(
                    org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.Status.NOT_INDEXED);
        }
        OutcomeRecordV1 record = found.get();
        if (record.height() > rootAt) {
            return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.of(
                    org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.Status.NOT_IN_ROOT);
        }
        List<byte[]> hashes = outcomes.stream().filter(other -> other.height() == record.height())
                .map(OutcomeRecordV1::hash).toList();
        return org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup.available(
                new org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProof(record.encode(), hashes.size(),
                        org.yanoproject.x.framework.api.appchain.outcomes.OutcomeKeys.outcomeProof(hashes,
                                record.ordinal()), entry(record.height()).canonicalBytes(),
                        rootAt, filled(32, 0x3c), new byte[] {0}));
    }

    /** ADR-059 D14 (r28): the intent's receipt, the outcome record emitted under its intent id. */
    Optional<PaymentsRecords.ReceiptV1> receipt(IntentEnvelopeV1 envelope) {
        return receipt(intentId(envelope));
    }

    Optional<PaymentsRecords.ReceiptV1> receipt(Hash32 intentId) {
        return outcomes.stream().filter(record -> Arrays.equals(record.lookupKey(), intentId.bytes()))
                .findFirst().map(record -> PaymentsRecords.ReceiptV1.decode(record.body()));
    }


    Optional<DepositRecordV1> depositRecord(Hash32 depositId) {
        byte[] key = AssetPaymentsContract.PREFIX.clone();
        byte[] segment = "deposit/".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] full = TestWallet.cat(key, segment, depositId.bytes());
        return get(full).map(DepositRecordV1::decode);
    }

    void checkInvariants() {
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return PaymentsHarness.this.get(key); }
            @Override public void put(byte[] key, byte[] value) { throw new IllegalStateException(); }
            @Override public void delete(byte[] key) { throw new IllegalStateException(); }
        });
        for (Hash32 vault : List.of(ADA_VAULT, USDM_VAULT, EURC_VAULT)) accounts.checkInvariant(vault);
    }
}
