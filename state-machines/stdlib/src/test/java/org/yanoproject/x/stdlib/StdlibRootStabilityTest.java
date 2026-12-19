package org.yanoproject.x.stdlib;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapContract;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the authenticated map's state root over a fixed corpus, so any change to its state layout is deliberate. The
 * golden roots were computed on 08dc9b36e with this exact corpus, and re-pinned at
 * ADR-071 M3a, which commits max-ttl-seconds in the consensus profile at genesis, and at ADR-071 M4, where the map's
 * receipts became outcome records instead of state keys; and recomputed when ADR-073 D9 added the sequencer binding
 * to the consensus profile marker.
 */
class StdlibRootStabilityTest {
    static final String AUTHENTICATED_MAP_GOLDEN = "f89b8b7f18389fcdec66de4dd1f969d833b45cd166092deacf50798c9b3ce399";

    @Test
    void authenticatedMapRootsAreUnchanged() {
        String chainId = "root-stability-chain";
        byte[] memberBytes = new byte[32];
        new Random(42L ^ 0x5EED).nextBytes(memberBytes);
        String member = HexFormat.of().formatHex(memberBytes);
        AppChainConfig config = AppChainConfig.builder(chainId)
                .signingKeyHex("22".repeat(32))
                .memberKeysHex(Set.of(member))
                .proposerKeyHex(member)
                .maxBlockMessages(2)
                .stateMachineId(AuthenticatedMapStateMachine.ID)
                .build();
        byte[] anchorPolicy = new byte[32];
        Arrays.fill(anchorPolicy, (byte) 7);
        AuthenticatedMapContract.Genesis genesis = AuthenticatedMapGenesisFactory.mpf(config, anchorPolicy, 16,
                32_768, List.of(new AuthenticatedMapContract.CollectionDescriptor(
                        "records", AuthenticatedMapContract.AUTH_OPEN, true, 64, 1024)), List.of());
        StateMachineConformance.Result result = StateMachineConformance.builder(
                        new StdlibStateMachineProviders.AuthenticatedMapProvider())
                .settings(AuthenticatedMapGenesisFactory.settings(genesis))
                .chainId(chainId)
                .seed(42)
                .blocks(12)
                .messagesPerBlock(2)
                .runs(2)
                .messageGenerator((height, index, random) -> new StateMachineConformance.CorpusMessage(
                        AuthenticatedMapContract.DEFAULT_TOPIC, put("key-" + height + "-" + index,
                        new byte[]{(byte) height, (byte) index})))
                .run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        String root = result.outcomesPerRun().getFirst().get(12L).root();
        System.out.println("ROOT_STABILITY authenticated-map " + root);
        assertThat(root).isEqualTo(AUTHENTICATED_MAP_GOLDEN);
    }

    private static byte[] put(String key, byte[] value) {
        AuthenticatedMapContract.Command command = AuthenticatedMapContract.Command.single(
                AuthenticatedMapContract.Mutation.put("records", key.getBytes(StandardCharsets.US_ASCII), value));
        return AuthenticatedMapAuthorizationContract.encodeCommand(
                new AuthenticatedMapAuthorizationContract.AuthenticatedMapCommandV1(
                        AuthenticatedMapAuthorizationContract.MapActionV1.basic(command,
                                Collections.nCopies(command.mutations().size(), AuthenticatedMapContract.AUTH_OPEN)),
                        List.of()));
    }
}
