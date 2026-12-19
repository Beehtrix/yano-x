package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * A build's {@code inputTxs} come from the L1 API's {@code txs/{h}/cbor}. When the API does not serve them (a Yano
 * node's REST API, a Yaci Store with CBOR saving off) the build still goes out, without them, and the page warns.
 */
class InputTxsTest {
    private static final Hash32 SOURCE = Hash32.of(Blake2bUtil.blake2bHash256(new byte[] {1, 2, 3}));
    private static Deployment deployment;
    private static ExitAppFixtures.Dedicated world;

    @BeforeAll
    static void world() {
        world = new ExitAppFixtures.Dedicated(TOKEN);
        deployment = TestChain.deployment(TestChain.dedicatedManifest(world), Deployment.EscapeScripts.NONE);
    }

    static byte[] spending(Hash32 txId) throws Exception {
        TransactionBody body = TransactionBody.builder().inputs(new ArrayList<>(List.of(new TransactionInput(
                txId.hex(), 0)))).outputs(new ArrayList<>()).fee(BigInteger.valueOf(200_000)).build();
        return Transaction.builder().body(body).build().serialize();
    }

    static ExitPlanner planner(TestChain.FakeL1 l1) {
        return new ExitPlanner(deployment, l1, () -> NOW_MS, ExitPlanner.Settings.DEFAULT);
    }

    static ExitPlanner.Wallet noUtxos() {
        return new ExitPlanner.Wallet(List.of(), FEE_ADDRESS);
    }

    @Test
    void theL1ApiServesTheSourceTransaction() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);

        List<byte[]> served = planner(l1).inputTxs(spending(SOURCE), noUtxos());

        assertThat(served).singleElement().isEqualTo(TestChain.sourceCbor(SOURCE));
        assertThat(l1.cborRequests).containsExactly(SOURCE);
    }

    @Test
    void withoutTxsCborTheBuildGoesOutWithoutTheSource() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.servesCbor = false;

        assertThat(planner(l1).inputTxs(spending(SOURCE), noUtxos())).isEmpty();
        assertThat(l1.cborRequests).containsExactly(SOURCE);
    }
}
