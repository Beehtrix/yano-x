package org.yanoproject.x.framework.runtime.appchain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.serializers.AppMsgSubmissionSerializers;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.codec.internal.CborStructurePreflight;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * ADR-070 D3: the compact form of a proposal on {@code ~consensus/propose-compact}, and the
 * {@code ~consensus/need-full} request body (D8).
 *
 * <pre>
 * compact-proposal = [
 *   format        : 1,
 *   header        : [11 fields of the v3 wire header],
 *   proposer      : bstr .size 32,
 *   justification : bstr,
 *   ids           : [* bstr .size 32],     ; every message id, in block order
 *   sizes         : [* uint],              ; canonical full-envelope size of each, same order
 *   auth-digest   : bstr .size 32,         ; blake2b-256(CBOR [* [authScheme, authProof]]), every message in order
 *   prefilled     : [* [index, app-message]]   ; strictly ascending index
 * ]
 * need-full = [height, view, block-hash]
 * </pre>
 *
 * <p>The header, proposer and justification fix the block hash, so a member knows {@code (height, view, blockHash)}
 * before it holds any body. Each id fixes a message's signed content, and the auth digest fixes every message's
 * signature bytes, so exactly one full block satisfies all of a compact proposal's commitments: that is what makes
 * the rebuild byte-exact (I1). The decoder is bounded and accepts only the canonical encoding.</p>
 */
final class CompactProposalCodec {
    static final int FORMAT = 1;
    static final int ID_BYTES = 32;
    /** D2: a {@code ~consensus/need-full} body is at most this long. */
    static final int MAX_NEED_FULL_BYTES = 128;
    private static final int MAX_DEPTH = 8;
    private static final CborStructurePreflight.Limits NEED_FULL_LIMITS =
            new CborStructurePreflight.Limits(MAX_NEED_FULL_BYTES, 2, 8, 3, 32);

    private CompactProposalCodec() {
    }

    /**
     * A decoded compact proposal.
     *
     * @param header    the block without messages: its v3 header, proposer and justification, an empty certificate
     * @param ids       every message id, in block order
     * @param sizes     the canonical full-envelope size of each message, same order
     * @param authDigest the digest over every message's auth scheme and proof, in block order
     * @param prefilled envelopes carried inline, by index
     */
    record Compact(AppBlock header, List<byte[]> ids, long[] sizes, byte[] authDigest,
                   Map<Integer, AppMessage> prefilled) {
        Compact {
            ids = List.copyOf(ids);
            sizes = sizes.clone();
            authDigest = authDigest.clone();
            prefilled = Collections.unmodifiableMap(new TreeMap<>(prefilled));
        }

        int messageCount() {
            return ids.size();
        }

        byte[] blockHash() {
            return AppBlockCodec.blockHash(header);
        }

        /** D3 check 1: the merkle root over {@code ids} is the header's messages root. */
        boolean rootMatchesIds() {
            return Arrays.equals(header.messagesRoot(), idsRoot(ids));
        }

        long totalSizes() {
            long total = 0;
            for (long size : sizes) {
                total += size;
            }
            return total;
        }
    }

    /** The {@code ~consensus/need-full} request (D8). */
    record NeedFull(long height, long view, byte[] blockHash) {
        NeedFull {
            if (height < 1 || view < 0 || blockHash == null || blockHash.length != 32) {
                throw new IllegalArgumentException("Invalid need-full request");
            }
            blockHash = blockHash.clone();
        }

        String key() {
            return height + ":" + view + ":" + HexUtil.encodeHexString(blockHash);
        }
    }

    /**
     * The compact form of {@code block} (its certificate must be empty), carrying inline every message
     * {@code prefill} selects.
     */
    static byte[] encode(AppBlock block, Predicate<AppMessage> prefill) {
        List<AppMessage> messages = block.messages();
        List<byte[]> ids = new ArrayList<>(messages.size());
        long[] sizes = new long[messages.size()];
        Map<Integer, AppMessage> prefilled = new TreeMap<>();
        for (int index = 0; index < messages.size(); index++) {
            AppMessage message = messages.get(index);
            ids.add(message.getMessageId());
            sizes[index] = envelopeSize(message);
            if (prefill.test(message)) {
                prefilled.put(index, message);
            }
        }
        return encode(headerOf(block), ids, sizes, authDigest(messages), prefilled);
    }

    /** The block without its messages and certificate: what the compact form carries beside the ids. */
    static AppBlock headerOf(AppBlock block) {
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(),
                block.view(), block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                block.messagesRoot(), block.stateRoot(), List.of(), block.proposer(), block.justification(),
                FinalityCert.empty());
    }

    private static byte[] encode(AppBlock header, List<byte[]> ids, long[] sizes, byte[] authDigest,
                                 Map<Integer, AppMessage> prefilled) {
        Array root = new Array();
        root.add(new UnsignedInteger(FORMAT));
        root.add(headerArray(header));
        root.add(new ByteString(header.proposer()));
        root.add(new ByteString(header.justification()));
        Array idArray = new Array();
        ids.forEach(id -> idArray.add(new ByteString(id)));
        root.add(idArray);
        Array sizeArray = new Array();
        for (long size : sizes) {
            sizeArray.add(new UnsignedInteger(size));
        }
        root.add(sizeArray);
        root.add(new ByteString(authDigest));
        Array inline = new Array();
        prefilled.forEach((index, message) -> {
            Array entry = new Array();
            entry.add(new UnsignedInteger(index));
            entry.add(AppMsgSubmissionSerializers.serializeAppMessage(message));
            inline.add(entry);
        });
        root.add(inline);
        return CborSerializationUtil.serialize(root);
    }

    /** The 11 fields of the v3 wire header, in the order the full block encodes them. */
    private static Array headerArray(AppBlock header) {
        Array head = new Array();
        head.add(new UnsignedInteger(header.version()));
        head.add(new UnicodeString(header.chainId()));
        head.add(new UnsignedInteger(header.height()));
        head.add(new ByteString(header.consensusContextDigest()));
        head.add(new UnsignedInteger(header.view()));
        head.add(new ByteString(header.prevHash()));
        head.add(new UnsignedInteger(header.l1Slot()));
        head.add(new ByteString(header.l1BlockHash()));
        head.add(new UnsignedInteger(header.timestamp()));
        head.add(new ByteString(header.messagesRoot()));
        head.add(new ByteString(header.stateRoot()));
        return head;
    }

    /**
     * The bytes a compact proposal of {@code block} carries for its header, proposer and justification, in order (the
     * encoding of fields 2 to 4). They fix the block hash; intake compares them to drop an echo of the pending round.
     */
    static byte[] echoKey(AppBlock block) {
        byte[] head = CborSerializationUtil.serialize(headerArray(block));
        byte[] proposer = CborSerializationUtil.serialize(new ByteString(block.proposer()));
        byte[] justification = CborSerializationUtil.serialize(new ByteString(block.justification()));
        byte[] key = new byte[head.length + proposer.length + justification.length];
        System.arraycopy(head, 0, key, 0, head.length);
        System.arraycopy(proposer, 0, key, head.length, proposer.length);
        System.arraycopy(justification, 0, key, head.length + proposer.length, justification.length);
        return key;
    }

    /**
     * Bounded canonical decode of an untrusted compact proposal. Structure only: the header's profile, the leader,
     * the chain linkage and every message are judged by the engine, which also runs D3's checks on the rebuild.
     *
     * @throws IllegalArgumentException for anything but the canonical encoding within the bounds
     */
    static Compact decode(byte[] bytes, long maximumBytes) {
        if (bytes == null || bytes.length == 0 || maximumBytes < 1 || bytes.length > maximumBytes
                || maximumBytes > AppChainConfig.MAX_BLOCK_BYTES) {
            throw invalid("Compact proposal outside its byte bound");
        }
        int bound = Math.toIntExact(maximumBytes);
        var limits = new CborStructurePreflight.Limits(bound, MAX_DEPTH,
                16 * AppChainConfig.MAX_BLOCK_MESSAGES + 64, AppChainConfig.MAX_BLOCK_MESSAGES, bound);
        if (!CborStructurePreflight.accepts(bytes, limits)) {
            throw invalid("Invalid bounded compact proposal");
        }
        Compact compact;
        try {
            List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(bytes)).getDataItems();
            if (items.size() != 8 || uint(items.get(0)) != FORMAT) {
                throw invalid("Unknown compact proposal format");
            }
            List<DataItem> head = ((Array) items.get(1)).getDataItems();
            if (head.size() != 11) {
                throw invalid("Invalid compact proposal header");
            }
            AppBlock header = new AppBlock(Math.toIntExact(uint(head.get(0))),
                    ((UnicodeString) head.get(1)).getString(), uint(head.get(2)), bstr(head.get(3)),
                    uint(head.get(4)), bstr(head.get(5)), uint(head.get(6)), bstr(head.get(7)), uint(head.get(8)),
                    bstr(head.get(9)), bstr(head.get(10)), List.of(), bstr(items.get(2)), bstr(items.get(3)),
                    FinalityCert.empty());
            List<DataItem> idItems = ((Array) items.get(4)).getDataItems();
            List<DataItem> sizeItems = ((Array) items.get(5)).getDataItems();
            if (idItems.size() > AppChainConfig.MAX_BLOCK_MESSAGES || sizeItems.size() != idItems.size()) {
                throw invalid("Invalid compact proposal id list");
            }
            List<byte[]> ids = new ArrayList<>(idItems.size());
            Set<String> distinct = new HashSet<>();
            for (DataItem item : idItems) {
                byte[] id = bstr(item);
                if (id.length != ID_BYTES || !distinct.add(HexUtil.encodeHexString(id))) {
                    throw invalid("Invalid or duplicate message id");
                }
                ids.add(id);
            }
            long[] sizes = new long[sizeItems.size()];
            long total = 0;
            for (int index = 0; index < sizes.length; index++) {
                sizes[index] = uint(sizeItems.get(index));
                total += sizes[index];
                // The block holds every envelope, so their sizes together cannot exceed the bound either.
                if (sizes[index] < 1 || sizes[index] > maximumBytes || total > maximumBytes) {
                    throw invalid("Invalid message size");
                }
            }
            byte[] authDigest = bstr(items.get(6));
            if (authDigest.length != 32) {
                throw invalid("Invalid auth digest");
            }
            Map<Integer, AppMessage> prefilled = new TreeMap<>();
            int previous = -1;
            for (DataItem item : ((Array) items.get(7)).getDataItems()) {
                List<DataItem> entry = ((Array) item).getDataItems();
                if (entry.size() != 2) {
                    throw invalid("Invalid prefilled entry");
                }
                long index = uint(entry.get(0));
                if (index <= previous || index >= ids.size()) {
                    throw invalid("Prefilled indices must ascend within the block");
                }
                previous = (int) index;
                prefilled.put((int) index, AppMsgSubmissionSerializers.deserializeAppMessage((Array) entry.get(1)));
            }
            compact = new Compact(header, ids, sizes, authDigest, prefilled);
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical compact proposal");
        }
        if (!Arrays.equals(bytes, encode(compact.header(), compact.ids(), compact.sizes(), compact.authDigest(),
                compact.prefilled()))) {
            throw invalid("Non-canonical compact proposal");
        }
        return compact;
    }

    /** D3: blake2b-256 over the canonical CBOR list of every message's {@code [authScheme, authProof]}. */
    static byte[] authDigest(List<AppMessage> messages) {
        Array pairs = new Array();
        for (AppMessage message : messages) {
            Array pair = new Array();
            pair.add(new UnsignedInteger(message.getAuthScheme()));
            pair.add(new ByteString(message.getAuthProof() != null ? message.getAuthProof() : new byte[0]));
            pairs.add(pair);
        }
        return Blake2bUtil.blake2bHash256(CborSerializationUtil.serialize(pairs));
    }

    /** The canonical size of one full envelope inside a block. */
    static long envelopeSize(AppMessage message) {
        return CborSerializationUtil.serialize(AppMsgSubmissionSerializers.serializeAppMessage(message)).length;
    }

    /** The messages root over {@code ids} (AppBlockCodec's merkle rule). */
    static byte[] idsRoot(List<byte[]> ids) {
        if (ids.isEmpty()) {
            return new byte[32];
        }
        List<byte[]> level = new ArrayList<>(ids);
        while (level.size() > 1) {
            List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
            for (int index = 0; index < level.size(); index += 2) {
                byte[] left = level.get(index);
                byte[] right = index + 1 < level.size() ? level.get(index + 1) : left;
                byte[] combined = new byte[left.length + right.length];
                System.arraycopy(left, 0, combined, 0, left.length);
                System.arraycopy(right, 0, combined, left.length, right.length);
                next.add(Blake2bUtil.blake2bHash256(combined));
            }
            level = next;
        }
        return level.getFirst();
    }

    /**
     * True when {@code compactBody} describes exactly {@code fullBlock}: a rebuild from the full block's own messages
     * (and the compact form's inline envelopes) passes D3's checks and yields those bytes. A compact vote lock's full
     * bytes are checked against its envelope this way before they are re-proposed (D10).
     */
    static boolean describes(byte[] compactBody, byte[] fullBlock, long maximumBytes) {
        try {
            Compact compact = decode(compactBody, maximumBytes);
            AppBlock block = AppBlockCodec.deserializeCanonical(fullBlock, maximumBytes);
            Map<String, AppMessage> byId = new java.util.HashMap<>();
            for (AppMessage message : block.messages()) {
                byId.put(message.getMessageIdHex(), message);
            }
            CompactRebuilder rebuilder = new CompactRebuilder(compact);
            CompactRebuilder.Result result = rebuilder.attempt(List.of(id -> byId.get(HexUtil.encodeHexString(id))));
            return result.outcome() == CompactRebuilder.Outcome.COMPLETE && Arrays.equals(result.bytes(), fullBlock);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static byte[] encodeNeedFull(NeedFull request) {
        Array array = new Array();
        array.add(new UnsignedInteger(request.height()));
        array.add(new UnsignedInteger(request.view()));
        array.add(new ByteString(request.blockHash()));
        return CborSerializationUtil.serialize(array);
    }

    static NeedFull decodeNeedFull(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_NEED_FULL_BYTES
                || !CborStructurePreflight.accepts(bytes, NEED_FULL_LIMITS)) {
            throw invalid("Invalid bounded need-full request");
        }
        NeedFull request;
        try {
            List<DataItem> items = ((Array) CborSerializationUtil.deserializeOne(bytes)).getDataItems();
            if (items.size() != 3) {
                throw invalid("Invalid need-full shape");
            }
            request = new NeedFull(uint(items.get(0)), uint(items.get(1)), bstr(items.get(2)));
        } catch (RuntimeException malformed) {
            throw invalid("Invalid bounded canonical need-full request");
        }
        if (!Arrays.equals(bytes, encodeNeedFull(request))) {
            throw invalid("Non-canonical need-full request");
        }
        return request;
    }

    private static long uint(DataItem item) {
        return ((UnsignedInteger) item).getValue().longValueExact();
    }

    private static byte[] bstr(DataItem item) {
        return ((ByteString) item).getBytes();
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
