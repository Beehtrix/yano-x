package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Test-only: an MPF app ledger whose blocks write {@code p:key=value} and delete {@code d:key}, applied and committed
 * as the runtime does, so the ADR-059 publication exporter, gate and rebuild run over real tries. Two chains fed the
 * same bodies hold the same roots, as two members of one chain do.
 */
public final class PublishedStateChain implements AutoCloseable {
    private final String chainId;
    private final AppLedgerStore store;
    private final SystemInputKernel kernel;
    private final AppStateMachine machine = new Writer();
    private byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
    private long height;
    private long sequence;

    public PublishedStateChain(String chainId, Path dir, byte[] genesisId) {
        this.chainId = chainId;
        StateCommitmentIdentity identity = StateCommitmentIdentity.explicit(StateCommitmentProfiles.MPF, genesisId);
        this.store = new AppLedgerStore(dir.toString(), LoggerFactory.getLogger(PublishedStateChain.class),
                identity);
        String member = "11".repeat(32);
        AppChainConfig config = AppChainConfig.builder(chainId).signingKeyHex("22".repeat(32))
                .memberKeysHex(Set.of(member)).proposerKeyHex(member).maxBlockMessages(10_000)
                .stateCommitmentIdentity(identity).build();
        EffectsSettings effects = EffectsSettings.from(config);
        this.kernel = new SystemInputKernel(effects, new ConsensusProfileGuard(effects.consensusProfile(config)),
                new ObservationProfileGuard(ObservationProfileV1.disabled()));
    }

    public AppLedgerStore store() {
        return store;
    }

    public long height() {
        return height;
    }

    public byte[] root(long at) {
        return store.block(at).orElseThrow().stateRoot();
    }

    /** One block of random puts and deletes under {@code prefixes}. */
    public void randomBlock(Random random, int writes, List<String> prefixes) {
        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < writes; i++) {
            String key = prefixes.get(random.nextInt(prefixes.size())) + random.nextInt(200);
            bodies.add(random.nextInt(5) == 0 ? "d:" + key : "p:" + key + "=" + random.nextInt(1_000_000));
        }
        block(bodies);
    }

    /** One block applying {@code bodies} in order. */
    public void block(List<String> bodies) {
        height++;
        List<AppMessage> messages = new ArrayList<>();
        for (String body : bodies) {
            byte[] sender = Arrays.copyOf("sender".getBytes(StandardCharsets.UTF_8), 32);
            long seq = ++sequence;
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            byte[] id = AppMessage.computeMessageId(chainId, "t", sender, seq, 4_000_000_000L, payload);
            messages.add(AppMessage.builder().messageId(id).chainId(chainId).topic("t").sender(sender)
                    .senderSeq(seq).expiresAt(4_000_000_000L).body(payload).authScheme(0)
                    .authProof(new byte[64]).build());
        }
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, chainId, height, prevHash, 0, new byte[0],
                1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages), new byte[32], messages,
                new byte[32], FinalityCert.empty());
        prevHash = FxBlockApplier.applyAndCommit(store, kernel, machine, block).blockHash();
    }

    /** Prunes state proofs below {@code height} (a pruning member). */
    public void pruneBefore(long below) {
        store.pruneStateProofsBefore(below);
    }

    @Override
    public void close() {
        store.close();
    }

    private static final class Writer implements AppStateMachine {
        @Override
        public String id() {
            return "writer";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                if (body.startsWith("p:")) {
                    int eq = body.indexOf('=');
                    writer.put(bytes(body.substring(2, eq)), bytes(body.substring(eq + 1)));
                } else if (body.startsWith("d:") && writer.get(bytes(body.substring(2))).isPresent()) {
                    writer.delete(bytes(body.substring(2)));
                }
            }
        }

        private static byte[] bytes(String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
    }
}
