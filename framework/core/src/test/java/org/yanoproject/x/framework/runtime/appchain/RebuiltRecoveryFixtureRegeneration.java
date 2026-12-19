package org.yanoproject.x.framework.runtime.appchain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Re-signs {@code adr068/v3-rebuilt-recovery.json} when the state a block commits changes (ADR-071 D12: recorded
 * vectors are regenerated in the milestone that changes their format). The recording is a view-1 block that the
 * pre-ADR-068 build rebuilt from a value prepared in view 0; that build no longer exists, so the structure is kept and
 * only what depends on the executed state is recomputed under this build, with the harness's own keys, which signed
 * the recording: the state root, the view-0 origin's hash and value hash in each timeout's prepared certificate, each
 * timeout's signature, and the block's commit signatures.
 *
 * <p>Not part of the suite: run it with the environment variable {@code ADR071_REGENERATE=<path of the fixture to
 * write>} and commit the file.</p>
 */
@EnabledIfEnvironmentVariable(named = "ADR071_REGENERATE", matches = ".+")
class RebuiltRecoveryFixtureRegeneration extends ThreeMemberEngineHarness {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void reSignTheRecordedRebuiltBlockUnderThisBuild() throws Exception {
        ObjectNode fixture;
        try (InputStream input = getClass().getResourceAsStream("/adr068/v3-rebuilt-recovery.json")) {
            fixture = (ObjectNode) new ObjectMapper().readTree(input);
        }
        AppBlock recorded = AppBlockCodec.deserializeCanonical(HEX.parseHex(fixture.path("block").asText()),
                AppChainConfig.MAX_BLOCK_BYTES);
        assertThat(recorded.view()).isEqualTo(1);
        startGroup();

        // The view-0 origin is the same value proposed by A in view 0, with no justification.
        AppBlock origin = origin(recorded, recorded.stateRoot());
        assertThat(HEX.formatHex(AppBlockCodec.blockHash(origin)))
                .as("the reconstruction of the recorded view-0 origin")
                .isEqualTo(fixture.path("viewZeroBlockHash").asText());

        byte[] root = stateRootAt(A, withStateRoot(recorded.withCert(FinalityCert.empty()), recorded.stateRoot()));
        AppBlock newOrigin = origin(recorded, root);
        byte[] originHash = AppBlockCodec.blockHash(newOrigin);
        byte[] originValueHash = AppBlockCodec.valueHash(newOrigin);

        CertifiedConsensusCodec.NewViewCertificate newView = CertifiedConsensusCodec.decodeNewView(
                recorded.justification());
        List<CertifiedConsensusCodec.SignedTimeout> timeouts = new ArrayList<>();
        for (CertifiedConsensusCodec.SignedTimeout signed : newView.timeouts()) {
            CertifiedConsensusCodec.Timeout timeout = signed.timeout();
            byte[] preparedQc = timeout.preparedQc();
            if (preparedQc.length > 0) {
                CertifiedConsensusCodec.QuorumCertificate qc = CertifiedConsensusCodec.decodeQc(preparedQc);
                assertThat(qc.blockHash()).isEqualTo(AppBlockCodec.blockHash(origin));
                byte[] digest = CertifiedConsensusCodec.signingDigest(qc.phase(), qc.height(), qc.view(),
                        qc.contextDigest(), originHash, originValueHash);
                List<org.yanoproject.x.framework.api.appchain.FinalityCert.Signature> signatures = new ArrayList<>();
                for (var signature : qc.signatures()) {
                    signatures.add(new FinalityCert.Signature(signature.signer(),
                            signer(signature.signer()).sign(digest)));
                }
                preparedQc = CertifiedConsensusCodec.encodeQc(new CertifiedConsensusCodec.QuorumCertificate(
                        qc.phase(), qc.height(), qc.view(), qc.contextDigest(), originHash, originValueHash,
                        signatures));
            }
            byte[] timeoutDigest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                    timeout.targetView(), timeout.contextDigest(), preparedQc, timeout.finalityCertificate());
            timeouts.add(new CertifiedConsensusCodec.SignedTimeout(signed.signer(),
                    new CertifiedConsensusCodec.Timeout(timeout.height(), timeout.targetView(),
                            timeout.contextDigest(), preparedQc, timeout.finalityCertificate(),
                            signer(signed.signer()).sign(timeoutDigest))));
        }
        byte[] justification = CertifiedConsensusCodec.encodeNewView(new CertifiedConsensusCodec.NewViewCertificate(
                newView.height(), newView.targetView(), newView.contextDigest(), timeouts));

        AppBlock unsigned = new AppBlock(recorded.version(), recorded.chainId(), recorded.height(),
                recorded.consensusContextDigest(), recorded.view(), recorded.prevHash(), recorded.l1Slot(),
                recorded.l1BlockHash(), recorded.timestamp(), recorded.messagesRoot(), root, recorded.messages(),
                recorded.proposer(), justification, FinalityCert.empty());
        byte[] commit = ConsensusDigests.commit(unsigned, unsigned.view());
        List<FinalityCert.Signature> certificate = new ArrayList<>();
        for (var signature : recorded.cert().signatures()) {
            certificate.add(new FinalityCert.Signature(signature.signer(), signer(signature.signer()).sign(commit)));
        }
        AppBlock rebuilt = unsigned.withCert(new FinalityCert(recorded.cert().scheme(), certificate));

        fixture.put("origin", "f6d8850b8 (#148), view-1 rebuild of a view-0 prepared value; state root and"
                + " signatures recomputed under ADR-071 M1 and M3a (max-ttl-seconds in the consensus profile) by "
                + "RebuiltRecoveryFixtureRegeneration");
        fixture.put("viewZeroBlockHash", HEX.formatHex(originHash));
        fixture.put("blockHash", HEX.formatHex(AppBlockCodec.blockHash(rebuilt)));
        fixture.put("stateRoot", HEX.formatHex(root));
        fixture.put("block", HEX.formatHex(AppBlockCodec.serialize(rebuilt)));
        Files.writeString(Path.of(System.getenv("ADR071_REGENERATE")),
                new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(fixture) + "\n");
    }

    /** {@code block} as A proposed it in view 0, under {@code root}. */
    private AppBlock origin(AppBlock block, byte[] root) {
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(), 0,
                block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(), block.messagesRoot(), root,
                block.messages(), signers.get(A).publicKey(), new byte[0], FinalityCert.empty());
    }

    private AppMessageSigner signer(byte[] publicKey) {
        return signers.stream().filter(signer -> Arrays.equals(signer.publicKey(), publicKey)).findFirst()
                .orElseThrow(() -> new AssertionError("the recording was signed by a key the harness does not hold"));
    }
}
