package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.effects.ResultPolicy;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The execution context passes only signed message fields to state machines: transport authentication is
 * verified before execution and is not part of a message's executable content, so a machine receives an
 * empty {@code authProof} while the finalized block keeps the original.
 */
class ExecutionContextSignedFieldsTest {

    private static final String CHAIN = "signed-fields";
    private static final int AUTH_SCHEME = 0;

    @Test
    void aMachineSeesAnEmptyAuthProofAndTheOriginalAuthScheme() {
        AppBlock block = block(1, AppBlock.GENESIS_PREV_HASH, messages(1, 2, (byte) 7));
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(block);

        List<AppMessage> visible = new ArrayList<>(context.messages());
        visible.addAll(context.block().messages());
        visible.addAll(context.routeToMessageIndexes(List.of(1)).messages());
        assertThat(visible).hasSize(5).allSatisfy(message -> {
            assertThat(message.getAuthProof()).isEmpty();
            assertThat(message.getAuthScheme()).isEqualTo(AUTH_SCHEME);
        });
        assertThat(context.messages().get(0).getMessageId()).isEqualTo(block.messages().get(0).getMessageId());
        assertThat(context.messages().get(0).getBody()).isEqualTo(block.messages().get(0).getBody());
        assertThat(block.messages()).allSatisfy(message -> assertThat(message.getAuthProof()).hasSize(64));
    }

    @Test
    void admissionSeesAnEmptyAuthProof() {
        AppMessage message = messages(1, 1, (byte) 7).getFirst();
        AppStateReader empty = new AppStateReader() {
            @Override public Optional<byte[]> get(byte[] key) {
                return Optional.empty();
            }

            @Override public byte[] stateRoot() {
                return new byte[32];
            }
        };
        TopicRegistryKernel.Verdict verdict = TopicRegistryKernel.judge(message, CHAIN, "g", 1_700_000_000_000L,
                new TopicState(empty, 65_536), Set.of());

        assertThat(verdict.allowed()).isTrue();
        assertThat(verdict.machineMessage().getAuthProof()).isEmpty();
        assertThat(verdict.machineMessage().getAuthScheme()).isEqualTo(AUTH_SCHEME);
        assertThat(verdict.machineMessage().getMessageId()).isEqualTo(message.getMessageId());
        assertThat(message.getAuthProof()).hasSize(64);
    }

    @Test
    void blocksThatDifferOnlyInAuthProofProduceIdenticalRootsAndOutputs(@TempDir Path dir) {
        Run first = run(dir.resolve("a"), (byte) 1);
        Run second = run(dir.resolve("b"), (byte) 2);

        assertThat(first.stateRoots).isNotEmpty();
        assertThat(second.stateRoots).isEqualTo(first.stateRoots);
        assertThat(second.effectHashes).isNotEmpty().isEqualTo(first.effectHashes);
        assertThat(second.proofLengthsSeen).containsOnly(0).isEqualTo(first.proofLengthsSeen);
    }

    private static Run run(Path dir, byte proofFill) {
        Run run = new Run();
        ProofReadingMachine machine = new ProofReadingMachine(run.proofLengthsSeen);
        FxKernel kernel = new FxKernel(EffectsSettings.fromSettings(Map.of(
                "effects.enabled", "true",
                "effects.max-per-block", "8",
                "effects.max-payload-bytes", "256")));
        try (AppLedgerStore store = new AppLedgerStore(dir.toString(), LoggerFactory.getLogger("signed-fields"))) {
            byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
            long senderSeq = 0;
            for (long height = 1; height <= 3; height++) {
                List<AppMessage> messages = messages(height, 2, proofFill, senderSeq);
                senderSeq += messages.size();
                FxBlockApplier.Applied applied = FxBlockApplier.applyAndCommit(
                        store, kernel, machine, block(height, prevHash, messages));
                prevHash = applied.blockHash();
                run.stateRoots.add(HexFormat.of().formatHex(applied.block().stateRoot()));
                applied.fx().emitted().forEach(staged ->
                        run.effectHashes.add(HexFormat.of().formatHex(staged.effectHash())));
            }
        }
        return run;
    }

    private static List<AppMessage> messages(long height, int count, byte proofFill) {
        return messages(height, count, proofFill, 0);
    }

    private static List<AppMessage> messages(long height, int count, byte proofFill, long firstSeq) {
        byte[] sender = new byte[32];
        List<AppMessage> messages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] body = ("body-" + height + "-" + i).getBytes(StandardCharsets.UTF_8);
            long seq = firstSeq + i + 1;
            byte[] proof = new byte[64];
            Arrays.fill(proof, proofFill);
            messages.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(CHAIN, "t", sender, seq, 4_000_000_000L, body))
                    .chainId(CHAIN).topic("t").sender(sender).senderSeq(seq).expiresAt(4_000_000_000L)
                    .body(body).authScheme(AUTH_SCHEME).authProof(proof).build());
        }
        return messages;
    }

    private static AppBlock block(long height, byte[] prevHash, List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, height, prevHash, 0, new byte[0],
                1_700_000_000_000L + height * 1_000, AppBlockCodec.messagesRoot(messages), new byte[32],
                messages, new byte[32], FinalityCert.empty());
    }

    private static final class Run {
        final List<String> stateRoots = new ArrayList<>();
        final List<String> effectHashes = new ArrayList<>();
        final List<Integer> proofLengthsSeen = new ArrayList<>();
    }

    /** Writes and emits everything it is handed, including the proof, so any proof it saw would show. */
    private static final class ProofReadingMachine implements AppStateMachine {
        private final List<Integer> proofLengthsSeen;

        ProofReadingMachine(List<Integer> proofLengthsSeen) {
            this.proofLengthsSeen = proofLengthsSeen;
        }

        @Override
        public String id() {
            return "proof-reader";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            List<AppMessage> messages = context.messages();
            for (int index = 0; index < messages.size(); index++) {
                AppMessage message = messages.get(index);
                proofLengthsSeen.add(message.getAuthProof().length);
                byte[] seen = concat(message.getBody(), message.getAuthProof());
                writer.put(("m/" + context.block().height() + "/" + index).getBytes(StandardCharsets.UTF_8), seen);
                effects.emit(EffectIntent.of("signed-fields.v1", seen)
                        .scope("m/" + context.block().height() + "/" + index)
                        .result(ResultPolicy.CHAIN)
                        .sourceMessageId(message.getMessageId())
                        .build());
            }
            for (AppMessage message : context.block().messages()) {
                proofLengthsSeen.add(message.getAuthProof().length);
            }
        }

        private static byte[] concat(byte[] left, byte[] right) {
            byte[] out = Arrays.copyOf(left, left.length + right.length);
            System.arraycopy(right, 0, out, left.length, right.length);
            return out;
        }
    }
}
