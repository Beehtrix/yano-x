package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.framework.publication.ChangeSetHeader;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.publication.StateEntry;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * ADR-059 D8g §7 (r28), M4a criterion (12): the exit app's {@code --published file:<dir>} source. The world's state is
 * published as one change set from the bootstrap's empty trie into a local file store, its pointer rides in the live
 * anchor transaction's auxiliary data (label 7015), and the anchor thread on L1 goes back to the height-0 bootstrap.
 * {@link PublishedState} walks that thread, checks the change set's bytes against the pointer, rebuilds the anchored
 * root and serves discovery, which lists the RESERVED claim and not the PAID one, standalone and in a composite. A
 * change set whose bytes differ from what L1 names is refused with a plain reason.
 */
class PublishedStateTest {
    @TempDir
    Path tmp;

    /** The published deployment: the world, its file store, and an L1 that also shows the anchor thread. */
    record Published(ExitAppFixtures.Dedicated world, ExitPlanner planner, Path store, String changeSetKey,
                     List<ClaimLeafV1> claims) {
    }

    Published publish(ExitAppFixtures.Dedicated d) throws Exception {
        List<ClaimLeafV1> claims = PublishedDataCompletenessTest.claims(d);
        ResolvedOutput anchor = d.anchor();
        byte[] root = d.root();
        byte[] datum = anchor.inlineDatum().orElseThrow();
        PublicationIdentity identity = new PublicationIdentity(AnchorThreadWalk.datumChainId(datum), GENESIS.bytes(),
                new String(d.anchorApplication(), StandardCharsets.UTF_8), "mpf-blake2b256-v1", FINGERPRINT);
        List<StateEntry> entries = new ArrayList<>();
        for (byte[][] kv : ExitAppFixtures.entries(d)) {
            entries.add(Disclosure.RULES.discloses(kv[0]) ? new StateEntry.Full(kv[0], kv[1])
                    : new StateEntry.Redacted(Blake2bUtil.blake2bHash256(kv[0]), Blake2bUtil.blake2bHash256(kv[1])));
        }
        entries.sort(Comparator.comparing(StateEntry::path, Arrays::compareUnsigned));
        byte[] zero = new byte[32];
        byte[] bytes = ChangeSets.encode(new ChangeSetHeader(identity, zero, root, Disclosure.RULES, entries.size()),
                entries);
        Path store = Files.createDirectories(tmp.resolve("store"));
        String key = PublicationKeys.changeSet(identity, zero, root);
        Path file = store.resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
        PublicationPointerV1 pointer = PublicationPointerV1.of(ObjectDigest.of(bytes), zero, false);

        ResolvedOutput bootstrap = new ResolvedOutput(outpoint(0x5a, 0), anchor.address(), anchor.lovelace(),
                new java.util.TreeMap<>(anchor.assets()), Optional.of(withHeightAndRoot(datum, 0, zero)),
                Optional.empty());
        ThreadL1 l1 = new ThreadL1(d, Map.of(anchor.outpoint().txId(), new L1.TxIo(List.of(bootstrap,
                d.fee()), List.of(anchor))), Map.of(anchor.outpoint().txId(), tx(pointer.encodeAuxiliaryData())));
        ObjectNode manifest = TestChain.dedicatedManifest(d);
        manifest.putObject("dataAvailability").put("mode", "published").put("checkpointIntervalBlocks", 1_000);
        ExitPlanner planner = new ExitPlanner(TestChain.deployment(manifest, Deployment.EscapeScripts.NONE), l1,
                () -> NOW_MS + 30_000, new ExitPlanner.Settings(ExitPlanner.Settings.DEFAULT.shardMaxSteps(),
                PublishedDataCompletenessTest.SCAN_LIMIT, ExitPlanner.Settings.DEFAULT.fundingTarget(),
                ExitPlanner.Settings.DEFAULT.maxFundingInputs()));
        return new Published(d, planner, store, key, claims);
    }

    PublishedState state(Published published) {
        return new PublishedState(published.planner(), PublishedStores.parse("file:" + published.store(), List.of(),
                List.of()), tmp.resolve("scratch"), 100);
    }

    /** The anchor datum with another height and root (the bootstrap output's). */
    static byte[] withHeightAndRoot(byte[] datum, long height, byte[] root) throws Exception {
        ConstrPlutusData constr = (ConstrPlutusData) PlutusData.deserialize(datum);
        List<PlutusData> fields = new ArrayList<>(constr.getData().getPlutusDataList());
        fields.set(6, BigIntPlutusData.of(height));
        fields.set(8, BytesPlutusData.of(root));
        ListPlutusData list = new ListPlutusData();
        fields.forEach(list::add);
        return ConstrPlutusData.builder().alternative(0).data(list).build().serializeToBytes();
    }

    /** A transaction's bytes {@code [body, witnesses, true, aux]}: only the auxiliary data is read. */
    static byte[] tx(byte[] aux) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x84);
        out.writeBytes(new byte[] {0x41, 0x00});
        out.write(0xa0);
        out.write(0xf5);
        out.writeBytes(aux);
        return out.toByteArray();
    }

    /** {@link TestChain.FakeL1} that also shows the anchor thread's transactions. */
    static final class ThreadL1 extends ForwardingL1 {
        final Map<Hash32, TxIo> txs;
        final Map<Hash32, byte[]> cbor;

        ThreadL1(ExitAppFixtures.Dedicated world, Map<Hash32, TxIo> txs, Map<Hash32, byte[]> cbor) {
            super(new TestChain.FakeL1(world));
            this.txs = txs;
            this.cbor = cbor;
        }

        @Override
        public Optional<TxIo> transaction(Hash32 txId) {
            return txs.containsKey(txId) ? Optional.of(txs.get(txId)) : super.transaction(txId);
        }

        @Override
        public Optional<byte[]> transactionCbor(Hash32 txId) {
            return cbor.containsKey(txId) ? Optional.of(cbor.get(txId)) : super.transactionCbor(txId);
        }
    }

    void discoversFromPublishedDataAlone(ExitAppFixtures.Dedicated d) throws Exception {
        Published published = publish(d);
        PublishedState state = state(published);
        ClaimLeafV1 reserved = published.claims().get(0);
        ClaimLeafV1 paid = published.claims().get(1);
        WalletIdentity wallet = WalletIdentity.of(List.of(reserved.recipient(), paid.recipient()), 0, List.of());

        ObjectNode result = new Discovery(published.planner()).discover(wallet, new Proofs(Optional.empty(),
                Nodes.firstOf(state, Nodes.NONE)));

        assertThat(DiscoveryTest.exits(result, "EXIT_CLAIM")).extracting(exit -> exit.path("action")
                .path("claimId").asText()).containsExactly(reserved.claimId().hex());
        // The proofs came from the published data, not from a node (P7 drill observation).
        assertThat(result.path("proofSource").path("nodes").asBoolean()).isFalse();
        assertThat(result.path("proofSource").path("published").asBoolean()).isTrue();
        PublishedState.Rebuilt rebuilt = state.current();
        assertThat(rebuilt.height()).isEqualTo(1_001);
        assertThat(rebuilt.root()).isEqualTo(d.root());
        assertThat(rebuilt.changeSetsApplied()).isEqualTo(1);
        assertThat(state.status().path("changeSetsApplied").asInt()).isEqualTo(1);
        // The envelopes are node-identical: the world's own proof wire of a claim leaf.
        byte[] claimKey = Codec.concat(d.layout().claimKeyPrefix(), reserved.claimId().bytes());
        assertThat(state.proof(1_001, claimKey).orElseThrow().path("proofWireHex").asText())
                .isEqualTo(Codec.hex(d.proofWire(claimKey)));
        assertThat(state.proof(1_000, claimKey)).as("another height").isEmpty();
        // An absent key is served with its absence proof; a redacted one is not served at all.
        byte[] absent = Codec.concat(d.layout().claimKeyPrefix(), filled(32, 0x0e));
        assertThat(state.proof(1_001, absent).orElseThrow().path("presence").asText()).isEqualTo("ABSENT");
        // The ledger's claim count over the disclosed state.
        assertThat(SettlementQueries.decodeCount(state.query(SettlementQueries.CLAIM_COUNT, new byte[0])
                .orElseThrow())).isEqualTo(PublishedDataCompletenessTest.SCAN_LIMIT + 4);
    }

    @Test
    void discoveryFromAPublishedFileStoreListsTheReservedClaimAndNotThePaidOne() throws Exception {
        discoversFromPublishedDataAlone(new ExitAppFixtures.Dedicated(TOKEN));
    }

    @Test
    void discoveryFromAPublishedFileStoreInAComposite() throws Exception {
        discoversFromPublishedDataAlone(new ExitAppFixtures.Dedicated(TOKEN, ProofKeyLayout.composite("payments")));
    }

    @Test
    void changeSetBytesThatDifferFromL1AreRefusedPlainly() throws Exception {
        Published published = publish(new ExitAppFixtures.Dedicated(TOKEN));
        Path file = published.store().resolve(published.changeSetKey());
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        PublishedState state = state(published);
        assertThatThrownBy(() -> state.query(SettlementQueries.CLAIM_COUNT, new byte[0]))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("published data")
                .hasMessageContaining("bytes L1 names");
        // With no fallback the refusal reaches the user; a node behind it would answer instead.
        assertThatThrownBy(() -> Nodes.firstOf(state, Nodes.NONE).query(SettlementQueries.CLAIM_COUNT,
                new byte[0])).isInstanceOf(UserExits.Refused.class);
        assertThat(state.status().path("lastFailure").asText()).contains("bytes L1 names");
    }

    @Test
    void aMissingStoreObjectIsRefusedPlainly() throws Exception {
        Published published = publish(new ExitAppFixtures.Dedicated(TOKEN));
        Files.delete(published.store().resolve(published.changeSetKey()));
        assertThatThrownBy(() -> state(published).proof(1_001, new byte[] {1}))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("no source served");
    }

    @Test
    void auxiliaryDataIsReadByItsBytesAndNullIsNone() {
        byte[] aux = {(byte) 0xa1, 0x19, 0x1b, 0x67, 0x00};
        assertThat(AnchorThreadWalk.auxiliaryData(tx(aux))).hasValueSatisfying(bytes ->
                assertThat(bytes).isEqualTo(aux));
        byte[] none = {(byte) 0x84, 0x41, 0x00, (byte) 0xa0, (byte) 0xf5, (byte) 0xf6};
        assertThat(AnchorThreadWalk.auxiliaryData(none)).isEmpty();
        assertThatThrownBy(() -> AnchorThreadWalk.auxiliaryData(new byte[] {(byte) 0x84, 0x41}))
                .isInstanceOf(UserExits.Refused.class);
    }

    @Test
    void theFlagsParse() {
        String[] base = {"--manifest", "m", "--l1", "x"};
        ExitApp.Config none = ExitApp.parse(base, Map.of());
        assertThat(none.published()).isEmpty();
        ExitApp.Config file = ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--published",
                "file:/tmp/store", "--published-gateway", "http://127.0.0.1:8080/"}, Map.of());
        assertThat(file.published()).contains("file:/tmp/store");
        assertThat(file.publishedGateways()).containsExactly("http://127.0.0.1:8080/");
        assertThat(ExitApp.parse(base, Map.of("EXIT_APP_PUBLISHED", "auto", "EXIT_APP_PUBLISHED_STORES",
                "https://a.example/,https://b.example/")).publishedStores()).hasSize(2);
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--published", "s3:x"},
                Map.of())).hasMessageContaining("auto or file:<dir>");
        assertThatThrownBy(() -> ExitApp.parse(new String[] {"--manifest", "m", "--l1", "x", "--published-store",
                "https://a/"}, Map.of())).hasMessageContaining("need --published");
        assertThatThrownBy(() -> PublishedStores.parse("file:/no/such/dir", List.of(), List.of()))
                .hasMessageContaining("not a directory");
        assertThatThrownBy(() -> PublishedStores.parse("auto", List.of("ftp://x/"), List.of()))
                .hasMessageContaining("http(s)");
    }
}
