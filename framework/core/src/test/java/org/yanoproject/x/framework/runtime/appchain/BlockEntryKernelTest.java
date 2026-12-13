package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-071 T3 and invariants I1–I3, on both block pipelines (the system-input kernel and the effects-only applier),
 * through the production candidate, prepare and commit path. Expected values come from the block headers, the store's
 * committed roots and an independent implementation of both Merkle rules (blake2b only), never from the encoder under
 * test.
 */
class BlockEntryKernelTest {
    private static final String CHAIN = "entry-chain";
    private static final long T0 = 1_700_000_000_000L;
    private static final byte[] LIST_DOMAIN = "yano:ox:list-root:v1".getBytes(StandardCharsets.US_ASCII);

    /** I2, I3 over random blocks: the entry of every block equals its header, its parent's root and its records. */
    @Test
    void everyEntryEqualsItsHeaderItsParentRootAndItsRecordsOnBothPipelines(@TempDir Path dir) {
        for (Pipeline pipeline : Pipeline.values()) {
            SplittableRandom random = new SplittableRandom(71);
            try (Chain chain = new Chain(dir.resolve(pipeline.name()), pipeline)) {
                Map<Long, byte[]> written = new HashMap<>();
                long time = T0;
                for (int block = 0; block < 40; block++) {
                    time += 1 + random.nextInt(5_000);
                    List<String> bodies = new ArrayList<>();
                    int count = block % 9 == 4 ? 0 : 1 + random.nextInt(12);
                    for (int i = 0; i < count; i++) {
                        bodies.add(switch (random.nextInt(4)) {
                            case 0 -> "w:k" + random.nextInt(50);
                            case 1 -> "d:k" + random.nextInt(50);
                            case 2 -> "o:r" + block + "-" + i;
                            default -> "n:" + i;
                        });
                    }
                    byte[] parentRoot = chain.committedRoot();
                    AppBlock header = chain.next(time, bodies);
                    FxBlockApplier.Applied applied = chain.apply(header);
                    long height = header.height();
                    byte[] value = chain.store.stateGet(FinalizedBlockMessageRootIndex.blockKey(height))
                            .orElseThrow(() -> new AssertionError(pipeline + ": no entry at " + height));
                    var entry = FinalizedBlockMessageRootIndex.decode(value);

                    // I2: the header's message tree and count, and timestamp.
                    assertThat(entry.messagesRoot()).as("%s messagesRoot at %d", pipeline, height)
                            .isEqualTo(header.messagesRoot()).isEqualTo(independentMessagesRoot(header.messages()));
                    assertThat(entry.messageCount()).as("%s messageCount at %d", pipeline, height)
                            .isEqualTo(header.messages().size());
                    assertThat(entry.timestampMs()).as("%s timestamp at %d", pipeline, height)
                            .isEqualTo(header.timestamp());
                    // I2: the list root over the block's records in ordinal order.
                    List<OutcomeRecordV1> records = chain.store.outcomeRecordsAt(height);
                    assertThat(records).isEqualTo(applied.outcomes().records());
                    assertThat(entry.outcomeCount()).as("%s outcomeCount at %d", pipeline, height)
                            .isEqualTo(records.size());
                    assertThat(entry.outcomesRoot()).as("%s outcomesRoot at %d", pipeline, height)
                            .isEqualTo(independentListRoot(records.stream().map(OutcomeRecordV1::encode)
                                    .map(Blake2bUtil::blake2bHash256).toList()));
                    // I3: header H-1's state root (the genesis root, 32 zero bytes, for H = 1).
                    byte[] expectedParent = height == 1 ? new byte[32]
                            : chain.store.block(height - 1).orElseThrow().stateRoot();
                    assertThat(entry.parentStateRoot()).as("%s parentStateRoot at %d", pipeline, height)
                            .isEqualTo(expectedParent).isEqualTo(parentRoot);
                    // I1: exactly one entry per block; none ahead of the tip.
                    assertThat(chain.store.stateGet(FinalizedBlockMessageRootIndex.blockKey(height + 1))).isEmpty();
                    written.put(height, value);
                }
                // I1: never changed or deleted by any later block.
                written.forEach((height, value) -> assertThat(chain.store.stateGet(
                        FinalizedBlockMessageRootIndex.blockKey(height)).orElseThrow())
                        .as("%s entry %d after 40 blocks", pipeline, height).isEqualTo(value));
            }
        }
    }

    /** I1: no application write reaches an entry key, the current block's or any other, on either pipeline. */
    @Test
    void anApplicationWriteToAnEntryKeyIsRefused(@TempDir Path dir) {
        for (Pipeline pipeline : Pipeline.values()) {
            try (Chain chain = new Chain(dir.resolve(pipeline.name()), pipeline)) {
                chain.apply(chain.next(T0, List.of("w:a")));
                for (String body : List.of("e:2", "e:1", "e:9", "x:" + FinalizedBlockMessageRootIndex.KEY_PREFIX)) {
                    AppBlock block = chain.next(T0 + 1_000, List.of(body));
                    assertThatThrownBy(() -> chain.apply(block)).as("%s %s", pipeline, body)
                            .hasRootCauseMessage("Application state keys must not use the reserved '~yano/' prefix"
                                    + " (ADR-016)");
                    chain.height--;
                    assertThat(chain.store.tipHeight()).isEqualTo(1);
                }
                assertThatThrownBy(() -> chain.apply(chain.next(T0 + 2_000, List.of("D:1"))))
                        .hasRootCauseMessage("Application state keys must not use the reserved '~yano/' prefix"
                                + " (ADR-016)");
            }
        }
    }

    /** I1: the kernel writes an entry once; a second write of the same height fails the block. */
    @Test
    void theKernelNeverRewritesAnEntry() {
        AppBlock block = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 3, new byte[32], 0, new byte[0], T0,
                AppBlockCodec.messagesRoot(List.of()), new byte[32], List.of(), new byte[32], FinalityCert.empty());
        MapState state = new MapState();
        BlockEntryKernel.write(block, OutcomeKernel.Result.none(3), filled(5), state);
        byte[] first = state.get(FinalizedBlockMessageRootIndex.blockKey(3)).orElseThrow();
        assertThatThrownBy(() -> BlockEntryKernel.write(block, OutcomeKernel.Result.none(3), filled(6), state))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("already exists");
        assertThat(state.get(FinalizedBlockMessageRootIndex.blockKey(3)).orElseThrow()).isEqualTo(first);
        assertThatThrownBy(() -> BlockEntryKernel.write(block, OutcomeKernel.Result.none(4), filled(5),
                new MapState())).isInstanceOf(IllegalStateException.class);
    }

    // ------------------------------------------------------------------ independent Merkle rules

    /** The header rule: pairs hashed left || right, an odd level duplicates its last node; empty is zero. */
    static byte[] independentMessagesRoot(List<AppMessage> messages) {
        if (messages.isEmpty()) return new byte[32];
        List<byte[]> level = new ArrayList<>();
        messages.forEach(message -> level.add(message.getMessageId()));
        List<byte[]> current = level;
        while (current.size() > 1) {
            List<byte[]> next = new ArrayList<>();
            for (int i = 0; i < current.size(); i += 2) {
                byte[] left = current.get(i);
                byte[] right = i + 1 < current.size() ? current.get(i + 1) : left;
                next.add(Blake2bUtil.blake2bHash256(concat(left, right)));
            }
            current = next;
        }
        return current.getFirst();
    }

    /** The outcome list rule: an odd node passes through; the root binds the domain and the count. */
    static byte[] independentListRoot(List<byte[]> hashes) {
        if (hashes.isEmpty()) return new byte[32];
        List<byte[]> current = hashes;
        while (current.size() > 1) {
            List<byte[]> next = new ArrayList<>();
            for (int i = 0; i + 1 < current.size(); i += 2) {
                next.add(Blake2bUtil.blake2bHash256(concat(current.get(i), current.get(i + 1))));
            }
            if (current.size() % 2 == 1) next.add(current.getLast());
            current = next;
        }
        return Blake2bUtil.blake2bHash256(ByteBuffer.allocate(LIST_DOMAIN.length + 4 + 32).put(LIST_DOMAIN)
                .putInt(hashes.size()).put(current.getFirst()).array());
    }

    // ------------------------------------------------------------------ fixtures

    enum Pipeline { SYSTEM_INPUT, EFFECTS_ONLY }

    /**
     * Bodies: {@code w:<k>} writes, {@code d:<k>} deletes, {@code o:<k>} emits an outcome, {@code n:} does nothing,
     * {@code e:<h>} writes the entry key of height {@code h}, {@code D:<h>} deletes it, {@code x:<key>} writes a raw
     * key.
     */
    static final class Machine implements AppStateMachine {
        @Override public String id() { return "entry-machine"; }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                String arg = body.substring(2);
                switch (body.charAt(0)) {
                    case 'w' -> writer.put(bytes("app/" + arg), bytes(arg + context.block().height()));
                    case 'd' -> writer.delete(bytes("app/" + arg));
                    case 'o' -> context.outcomes().emit(bytes(arg), bytes("receipt " + arg));
                    case 'e' -> writer.put(FinalizedBlockMessageRootIndex.blockKey(Long.parseLong(arg)), new byte[1]);
                    case 'D' -> writer.delete(FinalizedBlockMessageRootIndex.blockKey(Long.parseLong(arg)));
                    case 'x' -> writer.put(bytes(arg), new byte[1]);
                    case 'n' -> { }
                    default -> throw new IllegalArgumentException(body);
                }
            }
        }
    }

    static final class Chain implements AutoCloseable {
        final AppLedgerStore store;
        final Function<AppBlock, FxBlockApplier.Applied> applier;
        long height;
        long sequence;

        Chain(Path dir, Pipeline pipeline) {
            this.store = new AppLedgerStore(dir.toString(), LoggerFactory.getLogger(BlockEntryKernelTest.class));
            String member = "11".repeat(32);
            AppChainConfig config = AppChainConfig.builder(CHAIN)
                    .signingKeyHex("22".repeat(32))
                    .memberKeysHex(Set.of(member))
                    .proposerKeyHex(member)
                    .maxBlockMessages(100)
                    .stateCommitmentIdentity(TestStateCommitments.MPF)
                    .pluginSettings(new LinkedHashMap<>())
                    .build();
            EffectsSettings effects = EffectsSettings.from(config);
            Machine machine = new Machine();
            if (pipeline == Pipeline.SYSTEM_INPUT) {
                SystemInputKernel kernel = new SystemInputKernel(effects,
                        new ConsensusProfileGuard(effects.consensusProfile(config)),
                        new ObservationProfileGuard(ObservationProfileV1.disabled()));
                this.applier = block -> FxBlockApplier.applyAndCommit(store, kernel, machine, block);
            } else {
                FxKernel kernel = new FxKernel(effects);
                this.applier = block -> FxBlockApplier.applyAndCommit(store, kernel, machine, block);
            }
        }

        byte[] committedRoot() {
            byte[] root = store.stateRoot();
            return root != null ? root : new byte[32];
        }

        FxBlockApplier.Applied apply(AppBlock block) {
            FxBlockApplier.Applied applied = applier.apply(block);
            height = applied.block().height();
            return applied;
        }

        AppBlock next(long timestamp, List<String> bodies) {
            height++;
            List<AppMessage> messages = new ArrayList<>();
            byte[] sender = Arrays.copyOf(bytes("sender"), 32);
            for (String body : bodies) {
                long seq = ++sequence;
                byte[] payload = bytes(body);
                byte[] id = AppMessage.computeMessageId(CHAIN, "t", sender, seq, 4_000_000_000L, payload);
                messages.add(AppMessage.builder().messageId(id).chainId(CHAIN).topic("t").sender(sender)
                        .senderSeq(seq).expiresAt(4_000_000_000L).body(payload).authScheme(0)
                        .authProof(new byte[64]).build());
            }
            return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, store.tipHash(), 0, new byte[0], timestamp,
                    AppBlockCodec.messagesRoot(messages), new byte[32], messages, new byte[32], FinalityCert.empty());
        }

        @Override
        public void close() {
            store.close();
        }
    }

    static final class MapState implements AppStateWriter {
        private final Map<String, byte[]> values = new HashMap<>();

        @Override public void put(byte[] key, byte[] value) { values.put(hex(key), value.clone()); }
        @Override public void delete(byte[] key) { values.remove(hex(key)); }
        @Override public Optional<byte[]> get(byte[] key) {
            return Optional.ofNullable(values.get(hex(key))).map(byte[]::clone);
        }
        @Override public byte[] stateRoot() { return new byte[32]; }

        private static String hex(byte[] key) {
            return java.util.HexFormat.of().formatHex(key);
        }
    }

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
