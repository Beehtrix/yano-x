package org.yanoproject.x.framework.runtime.appchain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight;

import java.util.Arrays;
import java.util.List;

/**
 * Shared consensus topic names plus the small finalized-certificate notice
 * codec. ADR-036 prepare, commit, timeout, and new-view bodies are encoded by
 * {@link CertifiedConsensusCodec}; proposals carry canonical AppBlock bytes.
 */
final class ConsensusCodec {
    static final int MAX_CERT_NOTICE_BYTES =
            AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES + 128;
    static final int MAX_NEW_VIEW_BYTES = 256 * 1024;
    private static final CborStructurePreflight.Limits CERT_NOTICE_CBOR_LIMITS =
            new CborStructurePreflight.Limits(
                    MAX_CERT_NOTICE_BYTES, 4, 128, AppChainConfig.MAX_MEMBERS,
                    AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES);
    /**
     * The largest body a persisted envelope carries: the re-proposal of a cutover's legacy value (ADR-068 D7), a
     * maximal block without its finality certificate plus a maximal NewView and the re-proposal framing,
     * {@code P + R(n) + 64} at the largest profile. Every other re-proposal stays within {@code P + 64} (D11).
     */
    static final int MAX_PERSISTED_PROPOSAL_BYTES = Math.toIntExact(AppChainConfig.MAX_BLOCK_BYTES
            - AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES
            + AppChainEngine.newViewReserve(AppChainConfig.MAX_MEMBERS)
            + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES);
    private static final CborStructurePreflight.Limits ENVELOPE_CBOR_LIMITS =
            new CborStructurePreflight.Limits(
                    MAX_PERSISTED_PROPOSAL_BYTES + 1024,
                    4, 64, 16, MAX_PERSISTED_PROPOSAL_BYTES);

    static final String TOPIC_PROPOSE = "~consensus/propose";
    /** ADR-070 D2: a proposal carrying the header, ordered message ids, sizes and auth digest, and inline inputs. */
    static final String TOPIC_PROPOSE_COMPACT = "~consensus/propose-compact";
    /** ADR-070 D8: a member that cannot rebuild a compact proposal asks its proposer for the full proposal. */
    static final String TOPIC_NEED_FULL = "~consensus/need-full";
    /** ADR-068 D3: a recovered prepared value, re-proposed with its origin block bytes. */
    static final String TOPIC_REPROPOSE = "~consensus/repropose";
    static final String TOPIC_PREPARE = "~consensus/prepare";
    static final String TOPIC_PREPARED = "~consensus/prepared";
    static final String TOPIC_COMMIT = "~consensus/commit";
    static final String TOPIC_TIMEOUT = "~consensus/timeout";
    static final String TOPIC_NEW_VIEW = "~consensus/new-view";
    static final String TOPIC_CERT = "~consensus/cert";

    private ConsensusCodec() {
    }

    /** cert notice = [height, block-hash, cert-cbor] */
    static byte[] encodeCertNotice(long height, byte[] blockHash, byte[] certBytes) {
        Array arr = new Array();
        arr.add(new UnsignedInteger(height));
        arr.add(new ByteString(blockHash));
        arr.add(new ByteString(certBytes));
        return CborSerializationUtil.serialize(arr);
    }

    static CertNotice decodeCertNotice(byte[] bytes) {
        if (!CborStructurePreflight.accepts(bytes, CERT_NOTICE_CBOR_LIMITS)) {
            throw invalid("Invalid bounded certificate notice");
        }
        try {
            List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(bytes))
                    .getDataItems();
            if (items.size() != 3) {
                throw invalid("Invalid certificate notice shape");
            }
            CertNotice notice = new CertNotice(
                    ((UnsignedInteger) items.get(0)).getValue().longValueExact(),
                    ((ByteString) items.get(1)).getBytes(),
                    ((ByteString) items.get(2)).getBytes());
            if (notice.blockHash().length != 32 || notice.certBytes().length == 0
                    || notice.certBytes().length
                    > AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES
                    || !Arrays.equals(bytes, encodeCertNotice(
                    notice.height(), notice.blockHash(), notice.certBytes()))) {
                throw invalid("Invalid canonical certificate notice");
            }
            return notice;
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical certificate notice");
        }
    }

    record CertNotice(long height, byte[] blockHash, byte[] certBytes) {
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    // ------------------------------------------------------------------
    // Locked-proposal envelope persistence (ADR 008.2 §2.3): a member that
    // voted stores the ORIGINAL proposer-signed envelope so it can re-gossip
    // the partial round after timeouts/restarts. Full envelope v2 fields —
    // authenticity survives (receivers re-verify the proposer's signature).
    // ------------------------------------------------------------------

    static byte[] encodeEnvelope(AppMessage m) {
        Array arr = new Array();
        arr.add(new UnsignedInteger(m.getVersion()));
        arr.add(new ByteString(m.getMessageId()));
        arr.add(new UnicodeString(m.getChainId()));
        arr.add(new UnicodeString(m.getTopic() != null ? m.getTopic() : ""));
        arr.add(new ByteString(m.getSender()));
        arr.add(new UnsignedInteger(m.getSenderSeq()));
        arr.add(new UnsignedInteger(m.getExpiresAt()));
        arr.add(new ByteString(m.getBody()));
        arr.add(new UnsignedInteger(m.getAuthScheme()));
        arr.add(new ByteString(m.getAuthProof()));
        return CborSerializationUtil.serialize(arr);
    }

    static AppMessage decodeEnvelope(byte[] bytes) {
        if (!CborStructurePreflight.accepts(bytes, ENVELOPE_CBOR_LIMITS)) {
            throw invalid("Invalid bounded persisted consensus envelope");
        }
        try {
            List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(bytes))
                    .getDataItems();
            if (items.size() != 10) {
                throw invalid("Invalid consensus envelope shape");
            }
            AppMessage decoded = new AppMessage(
                    ((UnsignedInteger) items.get(0)).getValue().intValueExact(),
                    ((ByteString) items.get(1)).getBytes(),
                    ((UnicodeString) items.get(2)).getString(),
                    ((UnicodeString) items.get(3)).getString(),
                    ((ByteString) items.get(4)).getBytes(),
                    ((UnsignedInteger) items.get(5)).getValue().longValueExact(),
                    ((UnsignedInteger) items.get(6)).getValue().longValueExact(),
                    ((ByteString) items.get(7)).getBytes(),
                    ((UnsignedInteger) items.get(8)).getValue().intValueExact(),
                    ((ByteString) items.get(9)).getBytes());
            if (!Arrays.equals(bytes, encodeEnvelope(decoded))) {
                throw invalid("Invalid canonical consensus envelope");
            }
            return decoded;
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical consensus envelope");
        }
    }
}
