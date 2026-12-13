package org.yanoproject.x.framework.cardano;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.SimpleValue;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.rollback.RollbackCapableStore;
import org.yanoproject.api.utxo.UtxoReadView;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.api.appchain.publication.StoreTarget;
import org.yanoproject.x.framework.publication.DisclosedValues;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.PrehashedTrie;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.RebuildClient;
import org.yanoproject.x.framework.runtime.appchain.AppChainEngine;
import org.yanoproject.x.framework.runtime.appchain.AppMessageSigner;
import org.yanoproject.x.framework.runtime.appchain.PublishedStateChain;
import org.yanoproject.x.publication.file.FilePublicationStoreFactory;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.signer;
import java.util.concurrent.atomic.AtomicReference;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationKeys;
import java.util.Arrays;
import java.io.IOException;
import java.util.Iterator;

/**
 * ADR-059 M4a (D8g §7, §8 criterion 12): three members of one chain, each with its own MPF ledger, co-signing script
 * anchor v2 advances over the real local {@code file} store (two shared directories, {@code min-retrievable = 2}),
 * with real transactions on a shared L1 view. It shows:
 * <ul>
 *   <li>every advance's change set published once, byte-identical to each member's own export, and co-signed;</li>
 *   <li>a checkpoint exported after L1 stability and attested by a later advance;</li>
 *   <li>a store outage stopping non-heartbeat advances while heartbeats continue, then recovery;</li>
 *   <li>a rebuild from L1 and the stores alone reproducing the anchored root;</li>
 *   <li>sign request v2's three cases (G15), and an unchanged gate on a chain without publication.</li>
 * </ul>
 */
class ScriptAnchorPublicationTest {
    private static final Logger LOG = LoggerFactory.getLogger(ScriptAnchorPublicationTest.class);
    private static final String CHAIN_ID = "published-chain";
    private static final String APPLICATION = "writer";
    private static final byte[] GENESIS = fill(32, 0x31);
    private static final byte[] L1_TIP_HASH = fill(32, 0x55);
    private static final long ZERO_TIME_MS = 1_700_000_000_000L;
    private static final AnchorProfileSettings V2 = new AnchorProfileSettings(2, 600_000,
            new AnchorProfileSettings.SlotTime(0, ZERO_TIME_MS, 1_000), null);
    private static final ProtocolParams DEVNET_PARAMS = loadDevnetParams();
    private static final List<String> PREFIXES = List.of("ap/claim/", "ap/used/");
    private static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));
    private static final long K = 4;

    @TempDir
    Path dir;

    private final List<byte[]> submitted = new ArrayList<>();
    private final AtomicLong l1Slot = new AtomicLong(500);
    private final AtomicLong now = new AtomicLong(ZERO_TIME_MS + 500_000);
    private final AtomicLong stable = new AtomicLong();
    private final AtomicLong roundClock = new AtomicLong(1_000_000);
    /** The machine's anchor target hint every node sees (trigger c, and the PAUSED-while-ACTIVE page). */
    private volatile java.util.function.LongFunction<OptionalLong> hint = anchored -> OptionalLong.empty();
    private final L1View l1 = new L1View();
    private final List<AutoCloseable> closing = new ArrayList<>();
    private final List<AppMessageSigner> signers = List.of(signer("11".repeat(32)), signer("22".repeat(32)),
            signer("33".repeat(32)));
    private final Set<String> members = Set.of(signers.get(0).publicKeyHex().toLowerCase(),
            signers.get(1).publicKeyHex().toLowerCase(), signers.get(2).publicKeyHex().toLowerCase());
    private final List<PublishedStateChain> chains = new ArrayList<>();
    private final List<ScriptAnchorService> nodes = new ArrayList<>();
    private final AtomicInteger[] witnesses = {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
    private String wallet;
    private String scriptAddress;
    private String policy;

    @AfterEach
    void close() throws Exception {
        for (Path store : List.of(dir.resolve("stores/a"), dir.resolve("stores/b"))) {
            if (Files.exists(store)) {
                Files.setPosixFilePermissions(store, PosixFilePermissions.fromString("rwx------"));
            }
        }
        nodes.forEach(ScriptAnchorService::close);
        for (AutoCloseable resource : closing.reversed()) {
            resource.close();
        }
    }

    @Test
    void threeMembersPublishVerifyAttestRideOutAnOutageAndTheStoresAloneRebuildTheAnchoredRoot()
            throws Exception {
        cluster(true);
        blocks(1, 4);
        bootstrap();

        // The first advance (0 -> 4): the whole redacted state, from the empty trie.
        Transaction first = advance();
        PublicationPointerV1 firstPointer = pointer(first);
        assertThat(firstPointer.baseRoot()).isEqualTo(new byte[32]);
        assertThat(datum(first).height()).isEqualTo(4);
        assertThat(first.getWitnessSet().getVkeyWitnesses()).hasSize(4); // wallet + three members
        String firstKey = changeSetKey(new byte[32], chains.get(0).root(4));
        byte[] published = Files.readAllBytes(dir.resolve("stores/a").resolve(firstKey));
        assertThat(Files.readAllBytes(dir.resolve("stores/b").resolve(firstKey))).isEqualTo(published);
        for (ScriptAnchorService node : nodes) {
            var own = node.publication().worker().spooled(new byte[32], chains.get(0).root(4)).orElseThrow();
            assertThat(Files.readAllBytes(own.file())).as("each member's own export").isEqualTo(published);
        }
        confirm(first, 200);

        // The advance to 4 crossed K: once it is L1-stable, every member exports the checkpoint.
        stable.set(4);
        nodes.forEach(ScriptAnchorService::tick);
        assertThat(nodes.get(0).publication().worker().newestReadyCheckpoint()).isPresent();

        // The next advance (4 -> 6) attests that checkpoint (field 7), and every member signs it.
        blocks(5, 6);
        Transaction second = advance();
        PublicationPointerV1 secondPointer = pointer(second);
        assertThat(secondPointer.attestation()).isPresent();
        assertThat(secondPointer.baseRoot()).isEqualTo(chains.get(0).root(4));
        assertThat(secondPointer.previousHash()).contains(firstPointer.contentHash());
        confirm(second, 300);
        for (ScriptAnchorService node : nodes) {
            assertThat(node.publication().worker().statusMap()).containsEntry("attestedCheckpointHeight", 4L);
        }

        // A store outage: both stores refuse reads and writes. Non-heartbeat advances stop, heartbeats continue.
        blocks(7, 8);
        outage(true);
        int before = submitted.size();
        assertThat(nodes.get(0).forceAnchorNow()).isFalse();
        assertThat(submitted).hasSize(before);
        assertThat(nodes.get(0).status().get("publication").toString()).contains("targetState=FAILED");
        now.addAndGet(61 * 60_000L);
        l1Slot.set(5_000);
        nodes.get(0).tick();
        assertThat(submitted).hasSize(before + 1);
        Transaction heartbeat = Transaction.deserialize(submitted.getLast());
        assertThat(datum(heartbeat).height()).isEqualTo(6);
        assertThat(heartbeat.getAuxiliaryData()).isNull();
        assertThat(heartbeat.getBody().getAuxiliaryDataHash()).isNull();
        assertThat(heartbeat.getWitnessSet().getVkeyWitnesses()).hasSize(4);
        confirm(heartbeat, 5_000);
        // Root age (D8g §1, P4-7): a heartbeat refreshes updatedAtMs, never the root's age.
        long rootAdvance = datum(second).updatedAtMs();
        for (ScriptAnchorService node : nodes) {
            assertThat(node.status()).containsEntry("lastRootAdvanceL1Ms", rootAdvance)
                    .containsEntry("anchoredPausedWhileCommittedActive", false);
            assertThat((Long) node.status().get("rootAgeMs")).isGreaterThanOrEqualTo(now.get() - rootAdvance);
        }
        hint = anchored -> OptionalLong.of(anchored + 1);
        for (ScriptAnchorService node : nodes) {
            assertThat(node.status()).containsEntry("anchoredPausedWhileCommittedActive", true);
        }
        hint = anchored -> OptionalLong.empty();

        // Recovery: the stores are back; after the backoff the leader publishes and anchors its target.
        outage(false);
        now.addAndGet(AnchorPublicationGate.BACKOFF_MAX_MS);
        assertThat(nodes.get(0).forceAnchorNow()).isTrue();
        Transaction third = Transaction.deserialize(submitted.getLast());
        assertThat(datum(third).height()).isEqualTo(8);
        assertThat(pointer(third).baseRoot()).isEqualTo(chains.get(0).root(6));
        confirm(third, 5_100);

        // Every operator gone: L1 and the stores alone rebuild the anchored root, from the attested checkpoint.
        List<RebuildClient.AnchorStep> thread = new ArrayList<>();
        thread.add(new RebuildClient.AnchorStep(8, chains.get(0).root(8), Optional.of(pointer(third))));
        thread.add(new RebuildClient.AnchorStep(6, chains.get(0).root(6), Optional.empty())); // the heartbeat
        thread.add(new RebuildClient.AnchorStep(6, chains.get(0).root(6), Optional.of(secondPointer)));
        thread.add(new RebuildClient.AnchorStep(4, chains.get(0).root(4), Optional.of(firstPointer)));
        thread.add(new RebuildClient.AnchorStep(0, new byte[32], Optional.empty()));
        try (var reader = new FilePublicationStoreFactory().create(new StoreTarget(CHAIN_ID, "file", "r",
                "file/r", false, Map.of("directory", dir.resolve("stores/b").toString())))) {
            RebuildClient client = new RebuildClient(identity(chains.get(0)), K, new RebuildClient.PublishedObjects() {
                @Override
                public Optional<InputStream> open(String key) throws IOException {
                    return reader.open(key, Optional.empty(), Long.MAX_VALUE);
                }
            }, Files.createDirectories(dir.resolve("rebuild")));
            DisclosedValues.InMemory disclosed = DisclosedValues.inMemory();
            RebuildClient.Rebuilt rebuilt = client.rebuild(thread::iterator, chains.get(0).root(8),
                    new PrehashedTrie.MemoryNodeStore(), disclosed);
            assertThat(rebuilt.root()).isEqualTo(chains.get(2).root(8));
            assertThat(rebuilt.checkpointRoot()).contains(chains.get(0).root(4));
            assertThat(rebuilt.changeSetsApplied()).isEqualTo(2);
        }
    }

    /** P4-5: a failing publication path falls through to the heartbeat. */
    @Test
    void aPublicationFailureNeverSuppressesAHeartbeat() throws Exception {
        cluster(true);
        blocks(1, 4);
        bootstrap();
        confirm(advance(), 200);
        blocks(5, 6);
        hint = anchored -> {
            throw new IllegalStateException("the machine's hint failed");
        };
        now.addAndGet(61 * 60_000L);
        l1Slot.set(5_000);
        int before = submitted.size();
        nodes.get(0).tick();
        assertThat(submitted).hasSize(before + 1);
        Transaction heartbeat = Transaction.deserialize(submitted.getLast());
        assertThat(datum(heartbeat).height()).isEqualTo(4);
        assertThat(heartbeat.getAuxiliaryData()).isNull();
    }

    /** G11: a submission that never confirms re-plans through the gate: a due heartbeat goes first. */
    @Test
    void aSubmissionTimeoutRePlansThroughTheGate() throws Exception {
        cluster(true);
        blocks(1, 4);
        bootstrap();
        confirm(advance(), 200);
        blocks(5, 6);
        Transaction lost = advance();
        assertThat(datum(lost).height()).isEqualTo(6);
        roundClock.addAndGet(121_000);
        // The anchor is due by L1 time (the pin itself is far from its 2 x verify-timeout expiry).
        l1Slot.set(5_000);
        int before = submitted.size();
        nodes.get(0).tick();
        assertThat(submitted).hasSize(before + 1);
        Transaction retry = Transaction.deserialize(submitted.getLast());
        assertThat(datum(retry).height()).as("a heartbeat after the failed target round").isEqualTo(4);
        assertThat(retry.getAuxiliaryData()).isNull();
    }

    @Test
    void signRequestV2HasThreeCasesAndAMemberRefusesAnyRequestOutsideItsOwn() throws Exception {
        cluster(true);
        blocks(1, 4);
        bootstrap();
        Transaction first = advance();
        byte[] request = lastRequest.get();
        ScriptAnchorService member = nodes.get(1);
        int signed = witnesses[1].get();

        // Publication on, not a heartbeat: the pointer is required.
        deliver(member, rewriteAux(request, null));
        assertThat(witnesses[1].get()).isEqualTo(signed);
        assertThat(member.status().get("lastCosignRefusalKind")).isEqualTo("publication");
        // The aux data must hash to the body's auxiliary_data_hash.
        byte[] aux = auxOf(request);
        byte[] tampered = aux.clone();
        tampered[tampered.length - 1] ^= 1;
        deliver(member, rewriteAux(request, tampered));
        assertThat(witnesses[1].get()).isEqualTo(signed);
        assertThat(member.status().get("lastCosignRefusal").toString()).contains("auxiliary_data_hash");
        // The honest request is signed.
        deliver(member, request);
        assertThat(witnesses[1].get()).isEqualTo(signed + 1);
        confirm(first, 200);

        // A heartbeat never carries auxiliary data.
        now.addAndGet(61 * 60_000L);
        l1Slot.set(5_000);
        nodes.get(0).tick();
        byte[] heartbeat = lastRequest.get();
        assertThat(auxOf(heartbeat)).isNull();
        int beforeHeartbeat = witnesses[2].get();
        deliver(nodes.get(2), rewriteAux(heartbeat, aux));
        assertThat(witnesses[2].get()).isEqualTo(beforeHeartbeat);
        assertThat(nodes.get(2).status().get("lastCosignRefusal").toString()).contains("heartbeat");
    }

    @Test
    void withoutPublicationTheGateIsUnchangedAndAuxiliaryDataIsRefused() throws Exception {
        cluster(false);
        blocks(1, 4);
        bootstrap();
        Transaction first = advance();
        assertThat(first.getAuxiliaryData()).isNull();
        assertThat(first.getBody().getAuxiliaryDataHash()).isNull();
        assertThat(first.getWitnessSet().getVkeyWitnesses()).hasSize(4);
        assertThat(auxOf(lastRequest.get())).isNull();
        // A request carrying a pointer is outside a non-publishing member's case.
        int signed = witnesses[1].get();
        PublicationPointerV1 pointer = PublicationPointerV1.of(
                ObjectDigest.of(new byte[] {1}), new byte[32], false);
        deliver(nodes.get(1), rewriteAux(lastRequest.get(), pointer.encodeAuxiliaryData()));
        assertThat(witnesses[1].get()).isEqualTo(signed);
        assertThat(nodes.get(1).status().get("lastCosignRefusal").toString()).contains("publication is off");
    }

    // ================================================================= the cluster

    private final AtomicReference<byte[]> lastRequest = new AtomicReference<>();

    private void cluster(boolean publication) throws Exception {
        for (int i = 0; i < 3; i++) {
            PublishedStateChain chain = new PublishedStateChain(CHAIN_ID, dir.resolve("ledger-" + i), GENESIS);
            closing.add(chain);
            chains.add(chain);
        }
        for (int i = 0; i < 3; i++) {
            int self = i;
            boolean leader = i == 0;
            PublishedStateChain chain = chains.get(i);
            AppChainConfig.AnchorConfig config = leader
                    ? new AppChainConfig.AnchorConfig(true, "aa".repeat(32), 10, 60, 7014,
                    AppChainConfig.AnchorConfig.DEFAULT_VALIDITY_SLOTS,
                    AppChainConfig.AnchorConfig.DEFAULT_FALLBACK_FEE_LOVELACE,
                    AppChainConfig.AnchorConfig.MODE_SCRIPT, null)
                    : new AppChainConfig.AnchorConfig(false, "", 0, 0, 0);
            BiConsumer<String, byte[]> diffuser = (topic, body) -> {
                if (ScriptAnchorService.TOPIC_SIG.equals(topic)) {
                    witnesses[self].incrementAndGet();
                } else if (leader) {
                    lastRequest.set(body);
                }
                for (int other = 0; other < nodes.size(); other++) {
                    if (other != self) {
                        nodes.get(other).onAnchorMessage(message(signers.get(self), topic, body));
                    }
                }
            };
            ScriptAnchorService service = new ScriptAnchorService(CHAIN_ID, APPLICATION, config, chain.store(),
                    leader ? cbor -> {
                        submitted.add(cbor);
                        return txHash(cbor);
                    } : cbor -> {
                        throw new AssertionError("a follower never submits");
                    },
                    () -> l1, height -> chain.store().block(height).orElse(null), chain::height,
                    new AnchorScriptArtifacts(AppChainConfig.AnchorScriptConfig.defaults(), V2), signers.get(i),
                    () -> members, () -> 2, diffuser, leader, 42, LOG);
            service.wireTxPricing(() -> DEVNET_PARAMS, () -> new AppChainEngine.L1Ref(l1Slot.get(), L1_TIP_HASH));
            service.wireCanonicalHashAtSlot(ScriptAnchorPublicationTest::l1Hash);
            service.wireAnchorProfile(V2);
            service.setWallClock(now::get);
            service.setRoundClock(roundClock::get);
            if (publication) {
                service.wirePublication(gate(chain, "node-" + i), stable::get, anchored -> hint.apply(anchored));
            }
            nodes.add(service);
        }
        wallet = nodes.get(0).anchorAddress();
    }

    private AnchorPublicationGate gate(PublishedStateChain chain, String name) throws Exception {
        AnchorPublicationSettings settings = new AnchorPublicationSettings(true, false, true, 2, List.of(
                new AnchorPublicationSettings.Store("a", "file", "file/a", false),
                new AnchorPublicationSettings.Store("b", "file", "file/b", false)), true, 600_000, 600_000, false,
                false, OptionalLong.empty());
        FilePublicationStoreFactory files = new FilePublicationStoreFactory();
        PublicationStores stores = new PublicationStores(settings.stores().stream()
                .map(store -> new PublicationStores.Target(store, files.create(new StoreTarget(CHAIN_ID, "file",
                        store.alias(), store.targetId(), false, Map.of("directory",
                        dir.resolve("stores").resolve(store.alias()).toString())))))
                .toList());
        StatePublicationWorker worker = new StatePublicationWorker(CHAIN_ID, identity(chain), RULES, K,
                chain.store().stateExporter(), stores, false, 2, Files.createDirectories(dir.resolve("spool-" + name)),
                new DirectExecutorService(), new DirectExecutorService(), now::get, settings.publishTimeoutMs(), LOG);
        worker.role(name.equals("node-0"), true); // node 0 leads; the members mirror
        Map<String, Long> longs = new HashMap<>();
        Map<String, byte[]> bytes = new HashMap<>();
        return new AnchorPublicationGate(CHAIN_ID, worker, settings, new DirectExecutorService(), now::get,
                height -> chain.store().block(height).map(AppBlock::stateRoot).orElse(null),
                new AnchorPublicationGate.Meta() {
                    @Override
                    public long getLong(String key, long fallback) {
                        return longs.getOrDefault(key, fallback);
                    }

                    @Override
                    public byte[] getBytes(String key) {
                        return bytes.get(key);
                    }

                    @Override
                    public void put(Map<String, Long> l, Map<String, byte[]> b) {
                        longs.putAll(l);
                        bytes.putAll(b);
                    }
                }, LOG);
    }

    private static PublicationIdentity identity(PublishedStateChain chain) {
        var commitment = chain.store().stateCommitmentIdentity();
        return new PublicationIdentity(CHAIN_ID, commitment.genesisId(), APPLICATION, commitment.profile().id(),
                commitment.profile().formatFingerprint());
    }

    private String changeSetKey(byte[] base, byte[] root) {
        return PublicationKeys.changeSet(identity(chains.get(0)), base,
                root);
    }

    /** The same blocks on every member. */
    private void blocks(int from, int to) {
        for (int height = from; height <= to; height++) {
            for (PublishedStateChain chain : chains) {
                chain.randomBlock(new Random(1_000 + height), 40, PREFIXES);
            }
        }
    }

    private void bootstrap() throws Exception {
        l1.put(wallet, List.of(walletUtxo("cc".repeat(32), 0, 100_000_000)));
        Map<String, Object> boot = nodes.get(0).bootstrap();
        Transaction bootstrap = Transaction.deserialize(submitted.getFirst());
        String hash = (String) boot.get("txHash");
        scriptAddress = (String) boot.get("scriptAddress");
        policy = (String) boot.get("threadPolicyId");
        nodes.get(0).onL1Block(100, l1Hash(100), List.of(hash));
        TransactionOutput out = outputTo(bootstrap, scriptAddress);
        l1.put(scriptAddress, List.of(anchorUtxo(hash, bootstrap.getBody().getOutputs().indexOf(out), out, 100)));
        TransactionOutput change = outputTo(bootstrap, wallet);
        l1.put(wallet, List.of(walletUtxo(hash, bootstrap.getBody().getOutputs().indexOf(change),
                change.getValue().getCoin().longValue())));
        for (ScriptAnchorService follower : nodes.subList(1, 3)) {
            follower.tick();
        }
    }

    private Transaction advance() throws Exception {
        int before = submitted.size();
        assertThat(nodes.get(0).forceAnchorNow()).isTrue();
        assertThat(submitted).hasSize(before + 1);
        return Transaction.deserialize(submitted.getLast());
    }

    /** L1 confirms the transaction; every member observes it. */
    private void confirm(Transaction tx, long slot) throws Exception {
        String hash = TransactionUtil.getTxHash(tx);
        TransactionOutput out = outputTo(tx, scriptAddress);
        l1.put(scriptAddress, List.of(anchorUtxo(hash, tx.getBody().getOutputs().indexOf(out), out, slot)));
        TransactionOutput change = outputTo(tx, wallet);
        l1.put(wallet, List.of(walletUtxo(hash, tx.getBody().getOutputs().indexOf(change),
                change.getValue().getCoin().longValue())));
        l1Slot.set(Math.max(l1Slot.get(), slot));
        nodes.get(0).onL1Block(slot, l1Hash(slot), List.of(hash));
        for (ScriptAnchorService follower : nodes.subList(1, 3)) {
            follower.tick();
        }
    }

    private void outage(boolean down) throws Exception {
        for (Path store : List.of(dir.resolve("stores/a"), dir.resolve("stores/b"))) {
            Files.setPosixFilePermissions(store, PosixFilePermissions.fromString(down ? "---------" : "rwx------"));
        }
    }

    private static AnchorDatumCodec.AnchorDatum datum(Transaction tx) {
        return AnchorDatumCodec.decode(tx.getBody().getOutputs().stream()
                .filter(out -> out.getInlineDatum() != null).findFirst().orElseThrow()
                .getInlineDatum().serializeToBytes());
    }

    private static PublicationPointerV1 pointer(Transaction tx) throws Exception {
        byte[] aux = CborSerializationUtil.serialize(tx.getAuxiliaryData().serialize());
        assertThat(tx.getBody().getAuxiliaryDataHash()).isEqualTo(Blake2bUtil.blake2bHash256(aux));
        return PublicationPointerV1.decodeAuxiliaryData(aux);
    }

    private static byte[] auxOf(byte[] request) throws Exception {
        List<DataItem> items = ((Array) CborSerializationUtil.deserialize(request)).getDataItems();
        assertThat(items).hasSize(5);
        return items.get(4) instanceof ByteString bytes ? bytes.getBytes() : null;
    }

    /** The same request with other auxiliary data; the body (and its hash) is unchanged. */
    private static byte[] rewriteAux(byte[] request, byte[] aux) throws Exception {
        List<DataItem> items = ((Array) CborSerializationUtil.deserialize(request)).getDataItems();
        Array array = new Array();
        for (int i = 0; i < 4; i++) {
            array.add(items.get(i));
        }
        array.add(aux == null ? SimpleValue.NULL : new ByteString(aux));
        return CborSerializationUtil.serialize(array);
    }

    private void deliver(ScriptAnchorService target, byte[] request) {
        target.onAnchorMessage(message(signers.get(0), ScriptAnchorService.TOPIC_SIGN, request));
    }

    private static AppMessage message(AppMessageSigner sender, String topic, byte[] body) {
        return AppMessage.builder().messageId(new byte[32]).chainId(CHAIN_ID).topic(topic)
                .sender(sender.publicKey()).body(body).build();
    }

    private static TransactionOutput outputTo(Transaction tx, String address) {
        return tx.getBody().getOutputs().stream().filter(o -> address.equals(o.getAddress())).findFirst()
                .orElseThrow();
    }

    private Utxo walletUtxo(String txHash, int index, long lovelace) {
        return new Utxo(new Outpoint(txHash, index), wallet, BigInteger.valueOf(lovelace), List.of(), null, null,
                null, null, false, 0, 0, null);
    }

    private Utxo anchorUtxo(String txHash, int index, TransactionOutput out, long slot) {
        String assetName = out.getValue().getMultiAssets().stream()
                .filter(ma -> policy.equalsIgnoreCase(ma.getPolicyId()))
                .flatMap(ma -> ma.getAssets().stream())
                .map(asset -> {
                    String hex = asset.getNameAsHex();
                    return hex.startsWith("0x") ? hex.substring(2) : hex;
                }).findFirst().orElse("");
        return new Utxo(new Outpoint(txHash, index), out.getAddress(), out.getValue().getCoin(),
                List.of(new AssetAmount(policy, assetName, BigInteger.ONE)), null,
                out.getInlineDatum().serializeToBytes(), null, null, false, slot, 0, null);
    }

    private static String txHash(byte[] cbor) {
        try {
            return TransactionUtil.getTxHash(Transaction.deserialize(cbor));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] l1Hash(long slot) {
        return fill(32, (int) (slot % 251) + 1);
    }

    private static byte[] fill(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static ProtocolParams loadDevnetParams() {
        try (InputStream input = Objects.requireNonNull(ScriptAnchorPublicationTest.class
                .getResourceAsStream("/cardano-fixtures/devnet-protocol-param.json"), "devnet params")) {
            return ProtocolParamsMapper.fromNodeProtocolParamToCardanoClient(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8), 0);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The shared L1 view: outputs by address. */
    private final class L1View implements UtxoState, RollbackCapableStore {
        private final Map<String, List<Utxo>> byAddress = new HashMap<>();

        void put(String address, List<Utxo> utxos) {
            byAddress.put(address, new ArrayList<>(utxos));
        }

        @Override
        public List<Utxo> getUtxosByAddress(String address, int page, int pageSize) {
            return page <= 1 ? byAddress.getOrDefault(address, List.of()) : List.of();
        }

        @Override
        public List<Utxo> getUtxosByPaymentCredential(String credential, int page, int pageSize) {
            return List.of();
        }

        @Override
        public UtxoReadView openUtxoReadView(String subject, boolean credential, boolean descending) {
            Iterator<Utxo> outputs = List.copyOf(byAddress.getOrDefault(subject, List.of())).iterator();
            return new UtxoReadView() {
                @Override public Optional<Utxo> next() {
                    return outputs.hasNext() ? Optional.of(outputs.next()) : Optional.empty();
                }
                @Override public Optional<Utxo> getUtxo(Outpoint outpoint) {
                    return L1View.this.getUtxo(outpoint);
                }
                @Override public void checkCurrent() { }
                @Override public void close() { }
            };
        }

        @Override
        public Optional<Utxo> getUtxo(Outpoint outpoint) {
            return byAddress.values().stream().flatMap(List::stream)
                    .filter(u -> u.outpoint().equals(outpoint)).findFirst();
        }

        @Override
        public List<Utxo> getOutputsByTxHash(String txHash) {
            return byAddress.values().stream().flatMap(List::stream)
                    .filter(utxo -> txHash.equals(utxo.outpoint().txHash())).toList();
        }

        @Override public boolean isEnabled() { return true; }
        @Override public String storeName() { return "test-utxo"; }
        @Override public long getLatestAppliedSlot() { return l1Slot.get(); }
        @Override public AppliedPoint getLatestAppliedPoint() {
            return new AppliedPoint(l1Slot.get(), HexUtil.encodeHexString(L1_TIP_HASH));
        }
        @Override public long getRollbackFloorSlot() { return 0L; }
        @Override public void rollbackToSlot(long targetSlot) { }
    }
}
