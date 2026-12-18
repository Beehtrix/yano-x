package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStoreFactory;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-076 D11, T20 through the runtime: the retention tick strips bodies on {@code archive} with
 * {@code archive-bodies} only below the L1-confirmed anchor less keep-blocks and archived-through, never pruning
 * history; catch-up serves no block below the body cursor; no store starts DEGRADED and strips nothing; and a
 * stripping node's checkpoint starts {@code prune-history} or {@code archive} with {@code archive-bodies} (which
 * strips only once the donor's segments are fetched and checked), never {@code prune-proofs} or plain {@code archive}.
 */
@Timeout(240)
class StateHistoryBodyArchiveRuntimeTest {
    private static final String CHAIN = "state-history";
    private static final byte[] SEED = seed();
    private static final String MEMBER = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(SEED));
    private static final Map<String, String> BODIES = Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4",
            StateHistorySettings.ARCHIVE_BODIES, "true", StateHistorySettings.STORES, "a",
            "state-publication-stores.memory.targets.a.note", "test");

    @TempDir
    Path directory;

    @Test
    void theTickStripsBodiesBelowTheAnchorAndArchivedThroughAndAJoinerStripsAfterTheDonorsSegments()
            throws Exception {
        MemoryHistoryStore store = new MemoryHistoryStore();
        Path checkpoint = directory.resolve("checkpoint");
        long cursor;
        long checkpointHeight;
        AppLedgerRuntime donor = runtime(directory.resolve("donor"), "archive", BODIES, registry(store));
        try {
            submit(donor, 0, 14);
            await(() -> number(history(donor), "uploads") >= 3, 60);

            donor.retentionTickForTesting();
            assertThat(donor.ledger.pruneCursor()).as("no anchor: nothing").isZero();
            assertThat(history(donor).get("stripHeldBy")).asString().contains("no L1-confirmed anchor");

            confirmAnchors(donor, canonical(donor, 12));
            sealer(donor).checkSoon();
            await(() -> number(history(donor), "archivedThrough") >= 8, 60);
            donor.retentionTickForTesting();
            cursor = donor.ledger.pruneCursor();
            assertThat(cursor).as("min(anchor 12 - keep 2, archived-through)").isBetween(8L, 10L);
            assertThat(donor.ledger.historyPruneCursor()).as("only bodies go").isZero();
            assertThat(donor.block(3).orElseThrow().messages().get(0).getBody()).isEmpty();
            assertThat(donor.messageHeight(donor.block(3).orElseThrow().messages().get(0).getMessageId()))
                    .as("message ids stay").contains(3L);
            assertThat(donor.ledger.blockBytesRange(cursor, cursor + 2)).as("catch-up below the cursor").isEmpty();
            assertThat(donor.ledger.blockBytesRange(cursor + 1, cursor + 2)).hasSize(2);
            Map<?, ?> history = history(donor);
            assertThat(history.get("bodyCursor")).isEqualTo(cursor);
            assertThat(history.get("bodiesArchivedFrom")).isEqualTo(1L);
            // Stripped up to the horizon: held now by what bounds it (the anchor less keep-blocks, or the archive).
            assertThat(history.get("stripHeld")).isEqualTo(true);
            assertThat(history.get("stripHeldBy")).isNotNull();
            checkpointHeight = donor.snapshot(checkpoint.toString());
        } finally {
            donor.close();
        }

        for (String refusing : new String[]{"prune-proofs", "archive"}) {
            Path base = directory.resolve("refused-" + refusing);
            restore(checkpoint, base);
            Map<String, String> plain = refusing.equals("archive") ? Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4")
                    : Map.of();
            assertThatThrownBy(() -> runtime(base, refusing, plain, PluginProviderRegistry.empty()))
                    .as(refusing).hasStackTraceContaining("restore from an archive or keep the lower tier");
        }
        Path pruning = directory.resolve("joined-prune-history");
        restore(checkpoint, pruning);
        runtime(pruning, "prune-history", Map.of(), PluginProviderRegistry.empty()).close();

        // The joiner shares the donor's store prefix and has no local body chunks for the donor's heights.
        Path base = directory.resolve("joined");
        restore(checkpoint, base);
        AppLedgerRuntime joined = runtime(base, "archive", BODIES, registry(store));
        try {
            assertThat(joined.ledger.pruneCursor()).isEqualTo(cursor);
            submit(joined, 100, 104);
            joined.retentionTickForTesting();
            assertThat(joined.ledger.pruneCursor()).isEqualTo(cursor);
            confirmAnchors(joined, canonical(joined, joined.tipHeight()));
            sealer(joined).checkSoon();
            await(() -> number(history(joined), "bodySegmentsFetched") >= 1, 60, () -> history(joined));
            // The uploader marks the fetched segment as held (an idempotent put, verified) on its next poll; the next
            // coverage pass then counts it.
            long[] lastCheck = {0};
            await(() -> {
                if (System.nanoTime() - lastCheck[0] > TimeUnit.SECONDS.toNanos(2)) {
                    lastCheck[0] = System.nanoTime();
                    sealer(joined).checkSoon();
                }
                return number(history(joined), "archivedThrough") >= 12;
            }, 60, () -> history(joined));
            joined.retentionTickForTesting();
            assertThat(joined.ledger.pruneCursor()).isGreaterThan(cursor).isLessThanOrEqualTo(checkpointHeight + 4);
        } finally {
            joined.close();
        }
    }

    /** D11: with no store the archive starts DEGRADED and the tick strips nothing, even with an anchor. */
    @Test
    void noStoreStartsDegradedAndStripsNothing() throws Exception {
        AppLedgerRuntime runtime = runtime(directory.resolve("no-store"), "archive",
                Map.of(StateHistorySettings.SEGMENT_HEIGHTS, "4", StateHistorySettings.ARCHIVE_BODIES, "true"),
                PluginProviderRegistry.empty());
        try {
            submit(runtime, 0, 10);
            confirmAnchors(runtime, canonical(runtime, 10));
            sealer(runtime).checkSoon();
            await(() -> history(runtime).containsKey("bodyArchiveDegraded"), 30);
            runtime.retentionTickForTesting();
            assertThat(runtime.ledger.pruneCursor()).isZero();
            assertThat(history(runtime).get("state")).isEqualTo("DEGRADED");
            assertThat(history(runtime).get("stripHeldBy")).asString().contains("no history store");
            Map<?, ?> storage = (Map<?, ?>) runtime.status().get("storage");
            assertThat((List<?>) storage.get("warnings")).singleElement().asString()
                    .contains(StateHistorySettings.ARCHIVE_BODIES);
        } finally {
            runtime.close();
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static StateHistorySealer sealer(AppLedgerRuntime runtime) {
        return runtime.ledger.stateHistorySealer().orElseThrow();
    }

    private static Map<?, ?> history(AppLedgerRuntime runtime) {
        return StateHistoryRuntimeTest.history(runtime);
    }

    private static long number(Map<?, ?> map, String key) {
        return map.get(key) instanceof Number n ? n.longValue() : 0;
    }

    private static AnchorConfirmations.Confirmation canonical(AppLedgerRuntime runtime, long height) {
        byte[] l1BlockHash = new byte[32];
        Arrays.fill(l1BlockHash, (byte) height);
        return new AnchorConfirmations.Confirmation(1, height, "%064x".formatted(height), 100 + height,
                AppBlockCodec.blockHash(runtime.block(height).orElseThrow()), l1BlockHash);
    }

    private static void confirmAnchors(AppLedgerRuntime runtime, AnchorConfirmations.Confirmation... confirmations) {
        runtime.ledger.metaPutAll(Map.of(), Map.of(AnchorConfirmations.META_KEY,
                AnchorConfirmations.encode(List.of(confirmations))));
    }

    /** One message per block: {@code from..to - 1}. */
    private static void submit(AppLedgerRuntime runtime, int from, int to) throws Exception {
        for (int index = from; index < to; index++) {
            byte[] id = HexFormat.of().parseHex(runtime.submit("history",
                    Integer.toString(index).getBytes(StandardCharsets.UTF_8)));
            await(() -> runtime.messageHeight(id).isPresent(), 30);
        }
    }

    private void restore(Path snapshot, Path base) throws Exception {
        Path store = base.resolve(CHAIN);
        StateHistoryRuntimeTest.copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN), MEMBER);
    }

    private AppLedgerRuntime runtime(Path base, String tier, Map<String, String> extra,
                                     PluginProviderRegistry registry) {
        Map<String, String> settings = new HashMap<>(extra);
        settings.put(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id());
        settings.put(StorageTierSettings.TIER, tier);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexFormat.of().formatHex(SEED))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(20)
                .maxBlockMessages(8)
                .retentionKeepBlocks(2)
                .stateMachineId(StateHistoryRuntimeTest.Writes.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(settings)
                .build();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, null, new StateHistoryRuntimeTest.Writes(),
                base.toString(), registry, LoggerFactory.getLogger(getClass()));
        try {
            runtime.start();
        } catch (RuntimeException refused) {
            runtime.close();
            throw refused;
        }
        return runtime;
    }

    private static PluginProviderRegistry registry(StatePublicationStore store) {
        StatePublicationStoreFactory factory = new StatePublicationStoreFactory() {
            @Override
            public String type() {
                return "memory";
            }

            @Override
            public StatePublicationStore create(StoreTarget target) {
                return store;
            }
        };
        return new PluginProviderRegistry() {
            @Override
            public <P> Optional<P> find(Class<P> kind, String selector) {
                return kind == StatePublicationStoreFactory.class && "memory".equals(selector)
                        ? Optional.of(kind.cast(factory)) : Optional.empty();
            }

            @Override
            public <P> List<String> names(Class<P> kind) {
                return List.of("memory");
            }
        };
    }

    private static void await(BooleanSupplier condition, int seconds) throws InterruptedException {
        await(condition, seconds, () -> "");
    }

    private static void await(BooleanSupplier condition, int seconds, java.util.function.Supplier<Object> state)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as("%s", state.get()).isTrue();
    }

    private static byte[] seed() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 0x5d);
        return seed;
    }
}
