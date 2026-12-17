package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.fasterxml.jackson.databind.JsonNode;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.PreparedStateCommit;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Test-only setup and fault injection shared with Cardano and host integration
 * tests. Keeps package-private engine/storage internals out of the production API.
 */
public final class AppLedgerTestFixtures {
    private AppLedgerTestFixtures() { }

    public static SignerProvider resolveSigner(String key, PluginProviderRegistry providers, Logger log) {
        return SignerProviders.resolveFromRegistry(key, providers, log);
    }

    public static AppMessageSigner signer(String seed) { return new AppMessageSigner(seed); }

    public static AppLedgerStore openStore(String path, Logger log) {
        return new AppLedgerStore(path, log);
    }

    public static AppLedgerStore openStore(String path, Logger log, StateCommitmentIdentity identity) {
        return new AppLedgerStore(path, log, identity);
    }

    public static AuthenticatedStateBackend stateBackend(AppLedgerStore store) { return store.stateBackend(); }

    /**
     * Commits {@code block} on top of the tip with {@code root} as its state root and no state writes of its own: the
     * caller has written the trie nodes, if any. Through the one commit point, with a state commit that stages nothing.
     */
    public static void commitBlock(AppLedgerStore store, AppBlock block, byte[] hash,
                                   byte[] root, WriteBatch batch) {
        store.commitBlock(block, hash, new RootOnlyStateCommit(store, block.height(), root), batch, List.of());
    }

    /** Replaces the stored tip block with {@code block}, the same block with another certificate. */
    public static void rewriteTipBlock(AppLedgerStore store, AppBlock block) {
        store.rewriteTipBlockForTesting(block);
    }

    public static void commitPreparedBlock(AppLedgerStore store, AppBlock block, byte[] hash,
                                           PreparedStateCommit prepared, WriteBatch batch) {
        store.commitBlock(block, hash, (StagedStateCommit) prepared, batch, List.of());
    }

    public static void metaPutBytes(AppLedgerStore store, String key, byte[] value) {
        store.metaPutBytes(key, value);
    }

    public static void injectMetaWriteFault(AppLedgerStore store, Runnable fault) {
        store.injectMetaWriteFault(fault);
    }

    public static String sinkCursorKey(String id) { return SinkRunner.cursorKeyFor(id); }

    public static String effectRuntimeOwner(String identity, Set<String> types) {
        return AppLedgerRuntime.effectRuntimeOwner(identity, types);
    }

    /** Runs {@code hook} after a snapshot's RocksDB checkpoint is taken and before its manifest is built. */
    public static void injectAfterSnapshotCheckpoint(AppLedgerRuntime runtime, Runnable hook) {
        runtime.ledger.injectAfterSnapshotCheckpoint(hook);
    }

    public static StateCommitmentIdentity ledgerStateIdentity(AppLedgerRuntime runtime) {
        return runtime.ledger.stateCommitmentIdentity();
    }

    public static void verifySnapshotPostOpen(JsonNode manifest, long height, byte[] hash, String chainId,
            byte[] root, byte[] memberEpochs, String lastAnchorTx, long lastAnchorToHeight,
            StateCommitmentIdentity identity) {
        SnapshotManifest.verifyPostOpen(manifest, height, hash, chainId, root, memberEpochs,
                lastAnchorTx, lastAnchorToHeight, identity);
    }

    public static AppMessage decodeConsensusEnvelope(byte[] bytes) { return ConsensusCodec.decodeEnvelope(bytes); }

    public static byte[] encodeConsensusEnvelope(AppMessage message) { return ConsensusCodec.encodeEnvelope(message); }

    public static byte[] stateRoot(AppLedgerStore store) { return store.stateRoot(); }

    /** Turns on write-record capture (ADR-076 D3), with the free space reported as unlimited. */
    public static void enableStateHistory(AppLedgerStore store) {
        store.enableStateHistoryForTesting(StateHistorySettings.DEFAULTS, () -> Long.MAX_VALUE,
                System::currentTimeMillis);
    }

    /** The keys of height {@code height}'s queued write record, in record order; empty when it is not queued. */
    public static List<byte[]> stateChangeKeys(AppLedgerStore store, long height) {
        return StateChangeRecordCodec.decode(store.stateChangeRecordParts(height)).stream()
                .map(StateChangeRecordCodec.Entry::key).toList();
    }

    /** The D2 digest of height {@code height}'s queued write record, in hex. */
    public static String stateChangeDigest(AppLedgerStore store, long height) {
        return com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(StateChangeRecordCodec.digest(
                StateChangeRecordCodec.decode(store.stateChangeRecordParts(height))));
    }

    public static Optional<byte[]> voteLockEnvelope(AppLedgerStore store, long height) {
        return store.voteLockEnvelope(height);
    }

    public static void putVoteLockEnvelope(AppLedgerStore store, long height, byte[] envelope) {
        store.putVoteLockEnvelope(height, envelope);
    }

    public static int pruneBodiesBelow(AppLedgerStore store, long height) { return store.pruneBodiesBelow(height); }

    public static void metaDeleteSync(AppLedgerStore store, String key) { store.metaDeleteSync(key); }
    public static void deliverInbound(AppLedgerRuntime runtime, List<AppMessage> messages) {
        runtime.onInboundMessages(messages);
    }

    public static int pruneRuntimeBodies(AppLedgerRuntime runtime, long horizon) {
        return runtime.pruneBodiesBelowForTesting(horizon);
    }

    public static CompletableFuture<Void> closeRestartCriticalResourceAfter(AppLedgerRuntime runtime,
            CompletableFuture<Void> quiescence, String resource, Runnable close, Throwable failure) {
        return runtime.closeRestartCriticalResourceAfter(quiescence, resource, close, failure);
    }
    public static byte[] governanceCommand(int operation, byte[] member, int threshold, long activationLag) {
        return GovernedMembership.encodeCommand(operation, member, threshold, activationLag);
    }
    public static String submitGovernance(AppLedgerRuntime runtime, String topic, byte[] command) {
        return runtime.submitGovernance(topic, command);
    }

    /** A prepared state commit that stages nothing and reports {@code root}: for blocks whose trie nodes are written. */
    private static final class RootOnlyStateCommit implements StagedStateCommit {
        private final StateCommitmentIdentity identity;
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        private final byte[] root;
        private boolean staged;

        private RootOnlyStateCommit(AppLedgerStore store, long targetHeight, byte[] root) {
            this.identity = store.stateCommitmentIdentity();
            this.baseHeight = store.tipHeight();
            byte[] committed = store.stateRoot();
            this.baseRoot = committed != null ? committed : new byte[32];
            this.targetHeight = targetHeight;
            this.root = root.clone();
        }

        @Override public StateCommitmentIdentity identity() { return identity; }
        @Override public long baseHeight() { return baseHeight; }
        @Override public byte[] baseRoot() { return baseRoot.clone(); }
        @Override public long targetHeight() { return targetHeight; }
        @Override public byte[] stateRoot() { return root.clone(); }
        @Override public int mutationCount() { return 0; }
        @Override public boolean staged() { return staged; }
        @Override public void stage(WriteBatch batch) { staged = true; }
        @Override public void close() { }
    }
}
