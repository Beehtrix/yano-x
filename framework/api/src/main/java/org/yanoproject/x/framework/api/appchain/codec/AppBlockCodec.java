package org.yanoproject.x.framework.api.appchain.codec;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.serializers.AppMsgSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockHeader;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Canonical CBOR codec for app blocks on the wire and in storage (ADR
 * app-layer/005 D9). Certified consensus signs domain-separated digests over
 * {@link #blockHash(AppBlock)}, which hashes only the canonical header. The
 * header commits the ordered message ids through {@code messagesRoot}, the
 * proposer, and the justification digest; it excludes the certificate.
 * See cddl/appchain/app-block.cddl.
 */
public final class AppBlockCodec {
    private static final int MAX_CANONICAL_CBOR_DEPTH = 8;
    private static final int MAX_CANONICAL_BLOCK_ITEMS = 150_000;
    private static final int MAX_CANONICAL_CERT_ITEMS = 128;

    private AppBlockCodec() {
    }

    /**
     * blake2b-256 over the CBOR header
     * canonical v3 wire header plus proposer and the justification digest. The
     * header binds the ordered message ids via messages-root and the committed
     * history via prev-hash.
     */
    public static byte[] blockHash(AppBlock block) {
        Array header = wireHeaderArray(block);
        header.add(new ByteString(block.proposer()));
        header.add(new ByteString(Blake2bUtil.blake2bHash256(block.justification())));
        return Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(header));
    }

    /** Same commitment as a full block, without requiring messages or justification preimages. */
    public static byte[] blockHash(AppBlockHeader block) {
        Array header = wireHeaderArray(headerOnlyBlock(block));
        header.add(new ByteString(block.proposer()));
        header.add(new ByteString(block.justificationDigest()));
        return Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(header));
    }

    public static byte[] valueHash(AppBlockHeader block) {
        return valueHash(headerOnlyBlock(block));
    }

    private static AppBlock headerOnlyBlock(AppBlockHeader header) {
        return new AppBlock(header.version(), header.chainId(), header.height(), header.consensusContextDigest(),
                header.view(), header.prevHash(), header.l1Slot(), header.l1BlockHash(), header.timestamp(),
                header.messagesRoot(), header.stateRoot(), List.of(), header.proposer(), new byte[0],
                FinalityCert.empty());
    }

    /** Hash of the deterministic application value, excluding view/proposer/evidence. */
    public static byte[] valueHash(AppBlock block) {
        Array value = new Array();
        value.add(new UnsignedInteger(block.version()));
        value.add(new UnicodeString(block.chainId()));
        value.add(new UnsignedInteger(block.height()));
        value.add(new ByteString(block.consensusContextDigest()));
        value.add(new ByteString(block.prevHash()));
        value.add(new UnsignedInteger(block.l1Slot()));
        value.add(new ByteString(block.l1BlockHash()));
        value.add(new UnsignedInteger(block.timestamp()));
        value.add(new ByteString(block.messagesRoot()));
        value.add(new ByteString(block.stateRoot()));
        return Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(value));
    }

    /**
     * Binary merkle root (blake2b-256) over the ordered message ids.
     * Empty list → 32 zero bytes; odd level width → last node duplicated.
     */
    public static byte[] messagesRoot(List<AppMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return new byte[32];
        }
        List<byte[]> level = new ArrayList<>(messages.size());
        for (AppMessage message : messages) {
            level.add(message.getMessageId());
        }
        while (level.size() > 1) {
            List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
            for (int i = 0; i < level.size(); i += 2) {
                byte[] left = level.get(i);
                byte[] right = i + 1 < level.size() ? level.get(i + 1) : left;
                byte[] combined = new byte[left.length + right.length];
                System.arraycopy(left, 0, combined, 0, left.length);
                System.arraycopy(right, 0, combined, left.length, right.length);
                next.add(Blake2bUtil.blake2bHash256(combined));
            }
            level = next;
        }
        return level.get(0);
    }

    public static byte[] serialize(AppBlock block) {
        Array arr = wireHeaderArray(block);

        Array messagesArr = new Array();
        for (AppMessage message : block.messages()) {
            messagesArr.add(AppMsgSubmissionSerializers.serializeAppMessage(message));
        }
        arr.add(messagesArr);
        arr.add(new ByteString(block.proposer()));
        arr.add(new ByteString(block.justification()));
        arr.add(certArray(block.cert()));

        return CborSerializationUtil.serialize(arr);
    }

    public static AppBlock deserialize(byte[] bytes) {
        return deserializeCanonical(bytes, AppChainConfig.MAX_BLOCK_BYTES);
    }

    private static AppBlock deserializeUnchecked(byte[] bytes) {
        Array arr = (Array) CborSerializationUtil.deserializeOne(bytes);
        List<DataItem> items = arr.getDataItems();

        int version = ((UnsignedInteger) items.get(0)).getValue().intValue();
        String chainId = ((UnicodeString) items.get(1)).getString();
        long height = ((UnsignedInteger) items.get(2)).getValue().longValue();
        byte[] contextDigest = ((ByteString) items.get(3)).getBytes();
        long view = ((UnsignedInteger) items.get(4)).getValue().longValue();
        byte[] prevHash = ((ByteString) items.get(5)).getBytes();
        long l1Slot = ((UnsignedInteger) items.get(6)).getValue().longValue();
        byte[] l1BlockHash = ((ByteString) items.get(7)).getBytes();
        long timestamp = ((UnsignedInteger) items.get(8)).getValue().longValue();
        byte[] messagesRoot = ((ByteString) items.get(9)).getBytes();
        byte[] stateRoot = ((ByteString) items.get(10)).getBytes();

        List<AppMessage> messages = new ArrayList<>();
        for (DataItem messageDI : ((Array) items.get(11)).getDataItems()) {
            messages.add(AppMsgSubmissionSerializers.deserializeAppMessage((Array) messageDI));
        }
        byte[] proposer = ((ByteString) items.get(12)).getBytes();
        byte[] justification = ((ByteString) items.get(13)).getBytes();
        FinalityCert cert = parseCert(items.get(14));

        return new AppBlock(version, chainId, height, contextDigest, view, prevHash,
                l1Slot, l1BlockHash, timestamp, messagesRoot, stateRoot, messages,
                proposer, justification, cert);
    }

    /**
     * Decodes untrusted block bytes only after a non-recursive structural
     * preflight and requires the exact canonical wire representation.
     * Callers must still enforce their semantic chain/message profile.
     */
    public static AppBlock deserializeCanonical(byte[] bytes, long maximumBytes) {
        int boundedMaximum = boundedMaximum(maximumBytes);
        var limits = new CborStructurePreflight.Limits(
                boundedMaximum, MAX_CANONICAL_CBOR_DEPTH,
                MAX_CANONICAL_BLOCK_ITEMS, AppChainConfig.MAX_BLOCK_MESSAGES,
                boundedMaximum);
        if (!CborStructurePreflight.accepts(bytes, limits)) {
            throw invalid("Invalid bounded canonical app block");
        }
        try {
            AppBlock block = deserializeUnchecked(bytes);
            if (!Arrays.equals(bytes, serialize(block))) {
                throw invalid("Non-canonical app block");
            }
            return block;
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical app block");
        }
    }

    /**
     * One message of a stored block, for a lookup by message id: the block's chain id, height, messages root and hash,
     * its ordered message ids, and the first message under the id with its index ({@code -1} and no message when the
     * block does not hold the id).
     */
    public record MessageLookup(String chainId, long height, byte[] messagesRoot, byte[] blockHash,
                                List<byte[]> messageIds, int index, AppMessage message) {
        /** Whether the block holds the id. */
        public boolean held() {
            return message != null;
        }
    }

    /**
     * Finds {@code messageId} in a block this node stored (canonical bytes from {@link #serialize(AppBlock)}) without
     * decoding the block's other messages: it reads the header, each message's id, the proposer and the
     * justification, and decodes only the matching message. A lookup by id costs a pass over the bytes, not a full
     * decode, re-encode and canonical check of every message. Malformed bytes are refused with an
     * {@link IllegalArgumentException}. Not for untrusted peer bytes: use {@link #deserializeCanonical}.
     */
    public static MessageLookup lookupMessage(byte[] storedBlock, byte[] messageId) {
        try {
            return scan(storedBlock, messageId);
        } catch (RuntimeException malformed) {
            throw invalid("Invalid stored app block");
        }
    }

    private static MessageLookup scan(byte[] bytes, byte[] messageId) {
        int maxLength = (int) AppChainConfig.MAX_BLOCK_BYTES;
        CanonicalCborReader reader = CanonicalCborReader.of(bytes);
        reader.expectArray(15);
        int version = reader.readUintAsInt();
        String chainId = reader.readText(0, maxLength);
        long height = reader.readUint();
        byte[] contextDigest = reader.readBytes(0, maxLength);
        long view = reader.readUint();
        byte[] prevHash = reader.readBytes(0, maxLength);
        long l1Slot = reader.readUint();
        byte[] l1BlockHash = reader.readBytes(0, maxLength);
        long timestamp = reader.readUint();
        byte[] messagesRoot = reader.readBytes(0, maxLength);
        byte[] stateRoot = reader.readBytes(0, maxLength);
        long count = reader.readArrayHeader();
        if (count > AppChainConfig.MAX_BLOCK_MESSAGES) {
            throw invalid("Too many messages");
        }
        List<byte[]> ids = new ArrayList<>((int) count);
        int index = -1;
        AppMessage found = null;
        for (int i = 0; i < count; i++) {
            reader.expectArray(9);
            int messageVersion = reader.readUintAsInt();
            byte[] id = reader.readBytes(0, maxLength);
            ids.add(id);
            if (found != null || !Arrays.equals(id, messageId)) {
                for (int field = 2; field < 9; field++) {
                    reader.skipItem();
                }
                continue;
            }
            String messageChainId = reader.readText(0, maxLength);
            String topic = reader.readText(0, maxLength);
            byte[] sender = reader.readBytes(0, maxLength);
            long senderSeq = reader.readUint();
            long expiresAt = reader.readUint();
            byte[] body = reader.readBytes(0, maxLength);
            reader.expectArray(2);
            int authScheme = reader.readUintAsInt();
            byte[] authProof = reader.readBytes(0, maxLength);
            index = i;
            found = AppMessage.builder()
                    .version(messageVersion)
                    .messageId(id)
                    .chainId(messageChainId)
                    .topic(topic)
                    .sender(sender)
                    .senderSeq(senderSeq)
                    .expiresAt(expiresAt)
                    .body(body)
                    .authScheme(authScheme)
                    .authProof(authProof)
                    .build();
        }
        byte[] proposer = reader.readBytes(0, maxLength);
        byte[] justification = reader.readBytes(0, maxLength);
        reader.skipItem();
        reader.requireEnd();
        // The hash covers the header, the proposer and the justification digest only.
        byte[] blockHash = blockHash(new AppBlock(version, chainId, height, contextDigest, view, prevHash, l1Slot,
                l1BlockHash, timestamp, messagesRoot, stateRoot, List.of(), proposer, justification,
                FinalityCert.empty()));
        return new MessageLookup(chainId, height, messagesRoot, blockHash, List.copyOf(ids), index, found);
    }

    public static byte[] serializeCert(FinalityCert cert) {
        return CborSerializationUtil.serialize(certArray(cert));
    }

    public static FinalityCert deserializeCert(byte[] bytes) {
        return deserializeCertCanonical(bytes);
    }

    private static FinalityCert deserializeCertUnchecked(byte[] bytes) {
        return parseCert(CborSerializationUtil.deserializeOne(bytes));
    }

    /**
     * Bounded canonical decoder for an untrusted finality certificate. A scheme-1 certificate is
     * canonical only for a block whose header view is below its view; callers holding the header
     * check that with {@link FinalityCert#certifyingView(long)} (a block decode checks it itself).
     */
    public static FinalityCert deserializeCertCanonical(byte[] bytes) {
        int maximumBytes = AppChainConfig.MAX_FINALITY_CERT_HEADROOM_BYTES;
        var limits = new CborStructurePreflight.Limits(
                maximumBytes, MAX_CANONICAL_CBOR_DEPTH,
                MAX_CANONICAL_CERT_ITEMS, AppChainConfig.MAX_MEMBERS + 1,
                AppChainConfig.ED25519_SIGNATURE_BYTES);
        if (!CborStructurePreflight.accepts(bytes, limits)) {
            throw invalid("Invalid bounded canonical finality certificate");
        }
        try {
            FinalityCert cert = deserializeCertUnchecked(bytes);
            if (!Arrays.equals(bytes, serializeCert(cert))) {
                throw invalid("Non-canonical finality certificate");
            }
            return cert;
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical finality certificate");
        }
    }

    private static Array wireHeaderArray(AppBlock block) {
        Array arr = new Array();
        arr.add(new UnsignedInteger(block.version()));
        arr.add(new UnicodeString(block.chainId()));
        arr.add(new UnsignedInteger(block.height()));
        arr.add(new ByteString(block.consensusContextDigest()));
        arr.add(new UnsignedInteger(block.view()));
        arr.add(new ByteString(block.prevHash()));
        arr.add(new UnsignedInteger(block.l1Slot()));
        arr.add(new ByteString(block.l1BlockHash() != null ? block.l1BlockHash() : new byte[0]));
        arr.add(new UnsignedInteger(block.timestamp()));
        arr.add(new ByteString(block.messagesRoot()));
        arr.add(new ByteString(block.stateRoot()));
        return arr;
    }

    private static Array certArray(FinalityCert cert) {
        Array certArr = new Array();
        certArr.add(new UnsignedInteger(cert.scheme()));
        if (cert.scheme() == FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW) {
            certArr.add(new UnsignedInteger(cert.view()));
        }
        Array sigsArr = new Array();
        for (FinalityCert.Signature signature : cert.signatures()) {
            Array sigArr = new Array();
            sigArr.add(new ByteString(signature.signer()));
            sigArr.add(new ByteString(signature.signature()));
            sigsArr.add(sigArr);
        }
        certArr.add(sigsArr);
        return certArr;
    }

    private static FinalityCert parseCert(DataItem item) {
        if (!(item instanceof Array certArr) || certArr.getDataItems().isEmpty()
                || !(certArr.getDataItems().getFirst() instanceof UnsignedInteger schemeItem)) {
            throw invalid("Invalid finality certificate shape");
        }
        List<DataItem> certItems = certArr.getDataItems();
        int scheme = schemeItem.getValue().intValueExact();
        boolean certifiedView = scheme == FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW;
        if (scheme != FinalityCert.SCHEME_ED25519 && !certifiedView
                || certItems.size() != (certifiedView ? 3 : 2)) {
            throw invalid("Invalid finality certificate shape");
        }
        if (certifiedView && !(certItems.get(1) instanceof UnsignedInteger)
                || !(certItems.get(certifiedView ? 2 : 1) instanceof Array)) {
            throw invalid("Invalid finality certificate item type");
        }
        long view = certifiedView ? ((UnsignedInteger) certItems.get(1)).getValue().longValueExact() : 0;
        List<DataItem> encodedSignatures = ((Array) certItems.get(certifiedView ? 2 : 1)).getDataItems();
        if (encodedSignatures.size() > AppChainConfig.MAX_MEMBERS) {
            throw invalid("Too many finality certificate signatures");
        }
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (DataItem sigDI : encodedSignatures) {
            if (!(sigDI instanceof Array sigArray) || sigArray.getDataItems().size() != 2
                    || !(sigArray.getDataItems().get(0) instanceof ByteString)
                    || !(sigArray.getDataItems().get(1) instanceof ByteString)) {
                throw invalid("Invalid finality certificate signature");
            }
            List<DataItem> sigItems = sigArray.getDataItems();
            byte[] signer = ((ByteString) sigItems.get(0)).getBytes();
            byte[] signature = ((ByteString) sigItems.get(1)).getBytes();
            if (signer.length != 32 || signature.length != AppChainConfig.ED25519_SIGNATURE_BYTES) {
                throw invalid("Invalid finality certificate signature");
            }
            signatures.add(new FinalityCert.Signature(signer, signature));
        }
        return new FinalityCert(scheme, view, signatures);
    }

    private static int boundedMaximum(long maximumBytes) {
        if (maximumBytes < 1 || maximumBytes > AppChainConfig.MAX_BLOCK_BYTES) {
            throw new IllegalArgumentException("maximumBytes is outside the v1 block profile");
        }
        return Math.toIntExact(maximumBytes);
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
