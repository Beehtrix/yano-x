package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.publication.ChangeSetHeader;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.Checkpoints;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PrehashedTrie;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.StateEntry;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * The exit app's published-data source against the routes and stores a real deployment has (ADR-059 D8g §7):
 * <ul>
 *   <li>an L1 API that serves only {@code txs/{hash}/metadata/cbor} (no transaction CBOR), a checkpoint attested by a
 *       later advance, and two HTTP mirrors of which the first serves damaged bytes for every object: the rebuild
 *       starts from the checkpoint, read from the second mirror (Fable P5-4, Codex E12);</li>
 *   <li>exit mode with no readable live anchor: the walk starts at the anchor the freeze transaction referenced
 *       (Codex E11);</li>
 *   <li>the status answer never waits behind a rebuild (Fable P5-10);</li>
 *   <li>the URL policy for addresses that L1 pointers name (Fable P5-11);</li>
 *   <li>the scratch-backed trie and disclosed index (Codex E22).</li>
 * </ul>
 */
class PublishedMirrorsTest {
    @TempDir
    Path tmp;

    final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(server -> server.stop(0));
    }

    /** An HTTP mirror serving {@code dir}'s files under their keys; {@code damage} flips the last byte of each. */
    String mirror(Path dir, boolean damage) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            Path file = dir.resolve(exchange.getRequestURI().getPath().substring(1)).normalize();
            if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (damage) bytes[bytes.length - 1] ^= 1;
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    /** L1 for these tests: anchor-thread transactions, metadata rows, reference inputs, a hideable live anchor. */
    static final class ThreadL1 extends ForwardingL1 {
        final ExitAppFixtures.Dedicated world;
        final Map<Hash32, TxIo> txs = new HashMap<>();
        final Map<Hash32, byte[]> cbor = new HashMap<>();
        final Map<Hash32, List<Metadatum>> metadata = new HashMap<>();
        final Map<Hash32, List<ResolvedOutput>> references = new HashMap<>();
        boolean hideLiveAnchor;
        volatile CountDownLatch block;

        ThreadL1(ExitAppFixtures.Dedicated world) {
            super(new TestChain.FakeL1(world));
            this.world = world;
        }

        @Override
        public List<ResolvedOutput> outputsAt(byte[] address) {
            if (hideLiveAnchor && Arrays.equals(address, world.anchor().address())) return List.of();
            return super.outputsAt(address);
        }

        @Override
        public Optional<TxIo> transaction(Hash32 txId) {
            CountDownLatch latch = block;
            if (latch != null) {
                try {
                    latch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return txs.containsKey(txId) ? Optional.of(txs.get(txId)) : super.transaction(txId);
        }

        @Override
        public Optional<byte[]> transactionCbor(Hash32 txId) {
            return cbor.containsKey(txId) ? Optional.of(cbor.get(txId)) : Optional.empty();
        }

        @Override
        public Optional<List<Metadatum>> transactionMetadata(Hash32 txId) {
            return Optional.ofNullable(metadata.get(txId));
        }

        @Override
        public Optional<List<ResolvedOutput>> referenceInputs(Hash32 txId) {
            return Optional.ofNullable(references.get(txId));
        }
    }

    record Fixture(ExitAppFixtures.Dedicated world, ThreadL1 l1, ExitPlanner planner, Path store,
                   PublicationIdentity identity, List<ClaimLeafV1> claims) {
    }

    static PublicationIdentity identity(ExitAppFixtures.Dedicated d) {
        return new PublicationIdentity(AnchorThreadWalk.datumChainId(d.anchor().inlineDatum().orElseThrow()),
                GENESIS.bytes(), new String(d.anchorApplication(), StandardCharsets.UTF_8), "mpf-blake2b256-v1",
                FINGERPRINT);
    }

    static List<StateEntry> entries(ExitAppFixtures.Dedicated d) {
        List<StateEntry> entries = new ArrayList<>();
        for (byte[][] kv : ExitAppFixtures.entries(d)) {
            entries.add(Disclosure.RULES.discloses(kv[0]) ? new StateEntry.Full(kv[0], kv[1])
                    : new StateEntry.Redacted(Blake2bUtil.blake2bHash256(kv[0]), Blake2bUtil.blake2bHash256(kv[1])));
        }
        entries.sort(Comparator.comparing(StateEntry::path, Arrays::compareUnsigned));
        return entries;
    }

    static void write(Path store, String key, byte[] bytes) throws Exception {
        Path file = store.resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    /**
     * Two advances: from the bootstrap to root {@code R} at height 1,000 (every entry but one; its change set is not
     * published, since a checkpoint covers it), and from {@code R} to the world's root at 1,001, whose pointer attests
     * the checkpoint at {@code R}. L1 serves the pointers through metadata only: the first wrapped as
     * {@code {7015: pointer}}, the second as the bare metadatum.
     */
    Fixture checkpointed(ExitAppFixtures.Dedicated d) throws Exception {
        List<ClaimLeafV1> claims = PublishedDataCompletenessTest.claims(d);
        PublicationIdentity identity = identity(d);
        List<StateEntry> all = entries(d);
        StateEntry last = all.getLast();
        List<StateEntry> older = all.subList(0, all.size() - 1);
        PrehashedTrie trie = PrehashedTrie.inMemory();
        older.forEach(trie::load);
        byte[] r = trie.rootHash();
        Path store = Files.createDirectories(tmp.resolve("store"));
        Map<Integer, byte[]> parts = new HashMap<>();
        CheckpointManifest manifest = Checkpoints.write(identity, r, Disclosure.RULES, older::forEach,
                index -> new ByteArrayOutputStream() {
                    @Override
                    public void close() {
                        parts.put(index, toByteArray());
                    }
                });
        for (Map.Entry<Integer, byte[]> part : parts.entrySet()) {
            write(store, PublicationKeys.part(identity, r, part.getKey()), part.getValue());
        }
        write(store, PublicationKeys.manifest(identity, r), manifest.encode());
        byte[] root = d.root();
        byte[] changeSet = ChangeSets.encode(new ChangeSetHeader(identity, r, root, Disclosure.RULES, 1), List.of(last));
        write(store, PublicationKeys.changeSet(identity, r, root), changeSet);

        byte[] zero = new byte[32];
        PublicationPointerV1 first = PublicationPointerV1.of(ObjectDigest.of(new byte[] {1}), zero, false);
        PublicationPointerV1 second = PublicationPointerV1.of(ObjectDigest.of(changeSet), r, false)
                .withAttestation(PublicationPointerV1.Attestation.of(manifest));

        ResolvedOutput anchor = d.anchor();
        byte[] datum = anchor.inlineDatum().orElseThrow();
        ResolvedOutput bootstrap = new ResolvedOutput(outpoint(0x5a, 0), anchor.address(), anchor.lovelace(),
                new TreeMap<>(anchor.assets()), Optional.of(PublishedStateTest.withHeightAndRoot(datum, 0, zero)),
                Optional.empty());
        ResolvedOutput middle = new ResolvedOutput(outpoint(0x5b, 0), anchor.address(), anchor.lovelace(),
                new TreeMap<>(anchor.assets()), Optional.of(PublishedStateTest.withHeightAndRoot(datum, 1_000, r)),
                Optional.empty());
        ThreadL1 l1 = new ThreadL1(d);
        l1.txs.put(anchor.outpoint().txId(), new L1.TxIo(List.of(middle, d.fee()), List.of(anchor)));
        l1.txs.put(middle.outpoint().txId(), new L1.TxIo(List.of(bootstrap), List.of(middle)));
        l1.metadata.put(middle.outpoint().txId(), List.of(new L1.Metadatum("7015", first.encodeAuxiliaryData())));
        l1.metadata.put(anchor.outpoint().txId(), List.of(new L1.Metadatum("7015", second.encode())));
        ObjectNode manifestJson = TestChain.dedicatedManifest(d);
        manifestJson.putObject("dataAvailability").put("mode", "published").put("checkpointIntervalBlocks", 1_000);
        ExitPlanner planner = new ExitPlanner(TestChain.deployment(manifestJson, Deployment.EscapeScripts.NONE), l1,
                () -> NOW_MS + 30_000, new ExitPlanner.Settings(ExitPlanner.Settings.DEFAULT.shardMaxSteps(),
                PublishedDataCompletenessTest.SCAN_LIMIT, ExitPlanner.Settings.DEFAULT.fundingTarget(),
                ExitPlanner.Settings.DEFAULT.maxFundingInputs()));
        return new Fixture(d, l1, planner, store, identity, claims);
    }

    PublishedState state(Fixture f, List<String> stores, boolean onDisk) {
        return new PublishedState(f.planner(), PublishedStores.parse("auto", stores, List.of(),
                PublishedStores.UrlPolicy.ANY, tmp.resolve("objects")), tmp.resolve("scratch"), 100, onDisk);
    }

    @Test
    void aCheckpointIsRebuiltThroughTheMetadataRouteFromTheSecondMirrorWhenTheFirstIsDamaged() throws Exception {
        Fixture f = checkpointed(new ExitAppFixtures.Dedicated(TOKEN));
        String damaged = mirror(f.store(), true);
        String good = mirror(f.store(), false);
        for (boolean onDisk : List.of(false, true)) {
            PublishedState state = state(f, List.of(damaged, good), onDisk);
            PublishedState.Rebuilt rebuilt = state.current();
            assertThat(rebuilt.root()).isEqualTo(f.world().root());
            assertThat(rebuilt.checkpointRoot()).as("started from the attested checkpoint").isPresent();
            assertThat(rebuilt.changeSetsApplied()).isEqualTo(1);
            assertThat(rebuilt.dir().isPresent()).isEqualTo(onDisk);
            ClaimLeafV1 reserved = f.claims().get(0);
            WalletIdentity wallet = WalletIdentity.of(List.of(reserved.recipient(), f.claims().get(1).recipient()), 0,
                    List.of());
            ObjectNode result = new Discovery(f.planner()).discover(wallet, new Proofs(Optional.empty(),
                    Nodes.firstOf(state, Nodes.NONE)));
            assertThat(DiscoveryTest.exits(result, "EXIT_CLAIM")).extracting(exit -> exit.path("action")
                    .path("claimId").asText()).containsExactly(reserved.claimId().hex());
            byte[] claimKey = Codec.concat(f.world().layout().claimKeyPrefix(), reserved.claimId().bytes());
            assertThat(state.proof(1_001, claimKey).orElseThrow().path("proofWireHex").asText())
                    .isEqualTo(Codec.hex(f.world().proofWire(claimKey)));
        }
    }

    @Test
    void onlyADamagedMirrorIsRefused() throws Exception {
        Fixture f = checkpointed(new ExitAppFixtures.Dedicated(TOKEN));
        String damaged = mirror(f.store(), true);
        PublishedState state = state(f, List.of(damaged), false);
        // The damaged checkpoint is passed over, and the change set to it was never published.
        assertThatThrownBy(state::current).isInstanceOf(UserExits.Refused.class)
                .hasMessageContaining("no source served the bytes L1 names");
        // Asked directly for the change set it holds, the damaged mirror is named; with the good one after it, the
        // good bytes are served.
        PublicationPointerV1 pointer = PublicationPointerV1.decode(f.l1().metadata.get(f.world().anchor().outpoint()
                .txId()).getFirst().cbor());
        String key = PublicationKeys.changeSet(f.identity(), pointer.baseRoot(), f.world().root());
        PublishedStores only = PublishedStores.parse("auto", List.of(damaged), List.of(),
                PublishedStores.UrlPolicy.ANY, tmp.resolve("o2"));
        only.expect(f.identity());
        only.seen(f.world().root(), pointer);
        assertThatThrownBy(() -> only.open(key)).hasMessageContaining(damaged)
                .hasMessageContaining("bytes differ from what L1 names");
        PublishedStores both = PublishedStores.parse("auto", List.of(damaged, mirror(f.store(), false)), List.of(),
                PublishedStores.UrlPolicy.ANY, tmp.resolve("o3"));
        both.expect(f.identity());
        both.seen(f.world().root(), pointer);
        try (var in = both.open(key).orElseThrow()) {
            assertThat(pointer.names(ObjectDigest.of(in.readAllBytes()))).isTrue();
        }
    }

    @Test
    void metadataRowsYieldAPointerOnlyForExactlyLabel7015() {
        PublicationPointerV1 pointer = PublicationPointerV1.of(ObjectDigest.of(new byte[] {7}), new byte[32], false);
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of(new L1.Metadatum("7015",
                pointer.encodeAuxiliaryData())))).contains(pointer);
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of(new L1.Metadatum("7015", pointer.encode()))))
                .contains(pointer);
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of(new L1.Metadatum("7015", pointer.encode()),
                new L1.Metadatum("674", new byte[] {(byte) 0xa0})))).isEmpty();
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of(new L1.Metadatum("674", pointer.encode())))).isEmpty();
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of(new L1.Metadatum("7015", new byte[] {0x01}))))
                .isEmpty();
        assertThat(AnchorThreadWalk.pointerOfMetadata(List.of())).isEmpty();
    }

    @Test
    void neitherPointerRouteIsRefusedNamingBoth() throws Exception {
        Fixture f = checkpointed(new ExitAppFixtures.Dedicated(TOKEN));
        f.l1().metadata.clear();
        PublishedState state = state(f, List.of(mirror(f.store(), false)), false);
        assertThatThrownBy(state::current).hasMessageContaining("txs/{hash}/cbor")
                .hasMessageContaining("txs/{hash}/metadata/cbor");
        assertThat(ExitApp.probePointerRoutes(f.planner(), f.planner().deployment()))
                .hasValueSatisfying(text -> assertThat(text).contains("--l1").contains("metadata/cbor"));
    }

    @Test
    void inExitModeTheWalkStartsAtTheAnchorTheFreezeReferencedWithoutALiveAnchor() throws Exception {
        Fixture f = checkpointed(new ExitAppFixtures.Dedicated(TOKEN));
        f.world().enterExitMode();
        ResolvedOutput thread = f.world().exitMode();
        f.l1().references.put(thread.outpoint().txId(), List.of(f.world().fee(), f.world().anchor()));
        f.l1().hideLiveAnchor = true;
        assertThat(f.planner().chain().anchor()).as("no live anchor is readable").isEmpty();
        PublishedState state = state(f, List.of(mirror(f.store(), false)), false);
        PublishedState.Rebuilt rebuilt = state.current();
        assertThat(rebuilt.height()).isEqualTo(1_001);
        assertThat(rebuilt.root()).isEqualTo(f.world().root());

        // A freeze that referenced an anchor at another height or root is refused plainly.
        ResolvedOutput other = new ResolvedOutput(f.world().anchor().outpoint(), f.world().anchor().address(),
                f.world().anchor().lovelace(), new TreeMap<>(f.world().anchor().assets()),
                Optional.of(PublishedStateTest.withHeightAndRoot(f.world().anchor().inlineDatum().orElseThrow(),
                        1_000, new byte[32])), Optional.empty());
        f.l1().references.put(thread.outpoint().txId(), List.of(other));
        PublishedState wrong = state(f, List.of(mirror(f.store(), false)), false);
        assertThatThrownBy(wrong::current).hasMessageContaining("not at the frozen height");
        f.l1().references.clear();
        PublishedState none = state(f, List.of(mirror(f.store(), false)), false);
        assertThatThrownBy(none::current).hasMessageContaining("reference inputs of the freeze transaction");
    }

    @Test
    void theStatusNeverWaitsBehindARebuild() throws Exception {
        Fixture f = checkpointed(new ExitAppFixtures.Dedicated(TOKEN));
        PublishedState state = state(f, List.of(mirror(f.store(), false)), false);
        CountDownLatch release = new CountDownLatch(1);
        f.l1().block = release;
        Thread rebuild = new Thread(() -> {
            try {
                state.current();
            } catch (RuntimeException ignored) {
                // the outcome is not what this test checks
            }
        });
        rebuild.start();
        Thread.sleep(200);
        long started = System.nanoTime();
        ObjectNode status = state.status();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000);
        assertThat(status.has("height")).isFalse();
        f.l1().block = null;
        release.countDown();
        rebuild.join(10_000);
        assertThat(state.status().path("height").asLong()).isEqualTo(1_001);
    }

    @Test
    void urlsThatL1PointersNameAreFetchedOnlyOverHttpsFromPublicHostsByDefault() throws Exception {
        PublishedStores stores = PublishedStores.parse("auto", List.of(), List.of(),
                PublishedStores.UrlPolicy.PUBLIC_HTTPS, tmp.resolve("o"));
        assertThat(stores.allowed(URI.create("http://93.184.215.14/x"))).as("plain http").isFalse();
        assertThat(stores.allowed(URI.create("https://127.0.0.1/x"))).as("loopback").isFalse();
        assertThat(stores.allowed(URI.create("https://10.1.2.3/x"))).as("private").isFalse();
        assertThat(stores.allowed(URI.create("https://169.254.169.254/x"))).as("link-local").isFalse();
        assertThat(stores.allowed(URI.create("https://[fd00::1]/x"))).as("unique-local").isFalse();
        assertThat(stores.allowed(URI.create("https://100.64.0.1/x"))).as("carrier NAT").isFalse();
        assertThat(stores.allowed(URI.create("https://93.184.215.14/x"))).as("public").isTrue();
        PublishedStores any = PublishedStores.parse("auto", List.of(), List.of(), PublishedStores.UrlPolicy.ANY,
                tmp.resolve("o"));
        assertThat(any.allowed(URI.create("http://127.0.0.1/x"))).isTrue();
        assertThat(ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--published", "auto"}, Map.of())
                .publishedUrlPolicy()).isEqualTo(PublishedStores.UrlPolicy.PUBLIC_HTTPS);
        assertThat(ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--published", "auto",
                "--published-url-policy", "any"}, Map.of()).publishedUrlPolicy()).isEqualTo(PublishedStores.UrlPolicy.ANY);
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x",
                "--published-url-policy", "open"}, Map.of())).hasMessageContaining("public-https or any");
    }

    @Test
    void theScratchBackedStoresRoundTrip() throws Exception {
        DiskStores.Nodes nodes = new DiskStores.Nodes(tmp.resolve("n"));
        byte[] hash = Blake2bUtil.blake2bHash256(new byte[] {1});
        assertThat(nodes.get(hash)).isNull();
        nodes.put(hash, new byte[] {9, 8});
        assertThat(nodes.get(hash)).containsExactly(9, 8);
        nodes.delete(hash);
        assertThat(nodes.get(hash)).isNull();
        DiskStores.Disclosed disclosed = new DiskStores.Disclosed(tmp.resolve("d"));
        byte[] key = {5, 6, 7};
        disclosed.put(Blake2bUtil.blake2bHash256(key), key, new byte[] {42});
        assertThat(disclosed.get(key)).contains(new byte[] {42});
        assertThat(disclosed.get(new byte[] {5, 6})).isEmpty();
        disclosed.remove(Blake2bUtil.blake2bHash256(key));
        assertThat(disclosed.get(key)).isEmpty();
        disclosed.put(Blake2bUtil.blake2bHash256(key), key, new byte[] {1});
        disclosed.clear();
        assertThat(disclosed.get(key)).isEmpty();
    }
}
