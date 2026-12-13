package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * ADR-070 D3 and D5: rebuilds the full block a signed compact proposal describes, from candidate bodies. Every
 * candidate, whatever its source (a durable copy, the pool, an inline envelope), is used only after it passes D3's
 * checks against this compact proposal: its recomputed id is {@code ids[i]} and its canonical size is
 * {@code sizes[i]}; once every index is held, the signature list must hash to the proposal's auth digest (I1, I2).
 *
 * <p>Verified bodies are kept per index, so a later attempt (more bodies arrived by gossip) looks up only the missing
 * ones. Engine thread only.</p>
 */
final class CompactRebuilder {

    enum Outcome {
        /** Every body is held and every check passed: {@link Result#bytes()} is the canonical full block. */
        COMPLETE,
        /** Some bodies are not held yet. */
        MISSING,
        /** Every body is held, but their signature bytes do not hash to the auth digest: ask for the full proposal. */
        AUTH_MISMATCH,
        /** The compact proposal contradicts itself (a root, inline id or size mismatch): no vote on it. */
        INVALID
    }

    record Result(Outcome outcome, byte[] bytes, AppBlock block, int missing, long missingBytes, String reason) {
        static Result invalid(String reason) {
            return new Result(Outcome.INVALID, null, null, 0, 0, reason);
        }
    }

    private final CompactProposalCodec.Compact compact;
    private final AppMessage[] held;
    private final String invalid;
    private int heldCount;
    /** Bodies missing after the first lookup over every source (D14), or -1 before it. */
    private int missingAtFirstLookup = -1;
    private long missingBytesAtFirstLookup;

    CompactRebuilder(CompactProposalCodec.Compact compact) {
        this.compact = compact;
        this.held = new AppMessage[compact.messageCount()];
        this.invalid = admitInline();
    }

    /** D3 checks 1 and 2, and check 3 for inline envelopes; null when they pass. */
    private String admitInline() {
        if (!compact.rootMatchesIds()) {
            return "messages-root";
        }
        for (Map.Entry<Integer, AppMessage> entry : compact.prefilled().entrySet()) {
            int index = entry.getKey();
            AppMessage envelope = entry.getValue();
            if (!idMatches(envelope, index)) {
                return "prefilled-id";
            }
            if (CompactProposalCodec.envelopeSize(envelope) != compact.sizes()[index]) {
                return "size";
            }
            held[index] = envelope;
            heldCount++;
        }
        return null;
    }

    private boolean idMatches(AppMessage candidate, int index) {
        return candidate != null && candidate.getMessageId() != null
                && Arrays.equals(candidate.getMessageId(), compact.ids().get(index)) && candidate.hasValidMessageId();
    }

    /**
     * One rebuild attempt: each index not yet held is looked up in {@code sources}, in order, and the first candidate
     * whose recomputed id matches is checked for size and kept.
     */
    Result attempt(List<Function<byte[], AppMessage>> sources) {
        if (invalid != null) {
            return Result.invalid(invalid);
        }
        int missing = 0;
        long missingBytes = 0;
        for (int index = 0; index < held.length; index++) {
            if (held[index] != null) {
                continue;
            }
            byte[] id = compact.ids().get(index);
            AppMessage found = null;
            for (Function<byte[], AppMessage> source : sources) {
                AppMessage candidate = source.apply(id);
                if (idMatches(candidate, index)) {
                    found = candidate;
                    break;
                }
            }
            if (found == null) {
                missing++;
                missingBytes += compact.sizes()[index];
                continue;
            }
            // The id fixes the signed content, so it fixes the size: a body whose id matches but whose size differs
            // shows the proposal's sizes are wrong (D3).
            if (CompactProposalCodec.envelopeSize(found) != compact.sizes()[index]) {
                return Result.invalid("size");
            }
            held[index] = found;
            heldCount++;
        }
        if (missingAtFirstLookup < 0) {
            missingAtFirstLookup = missing;
            missingBytesAtFirstLookup = missingBytes;
        }
        if (missing > 0) {
            return new Result(Outcome.MISSING, null, null, missing, missingBytes, null);
        }
        List<AppMessage> messages = List.of(held);
        if (!Arrays.equals(CompactProposalCodec.authDigest(messages), compact.authDigest())) {
            return new Result(Outcome.AUTH_MISMATCH, null, null, 0, 0, "auth-digest");
        }
        AppBlock header = compact.header();
        AppBlock block = new AppBlock(header.version(), header.chainId(), header.height(),
                header.consensusContextDigest(), header.view(), header.prevHash(), header.l1Slot(),
                header.l1BlockHash(), header.timestamp(), header.messagesRoot(), header.stateRoot(), messages,
                header.proposer(), header.justification(), FinalityCert.empty());
        return new Result(Outcome.COMPLETE, AppBlockCodec.serialize(block), block, 0, 0, null);
    }

    int held() {
        return heldCount;
    }

    int missingAtFirstLookup() {
        return Math.max(missingAtFirstLookup, 0);
    }

    long missingBytesAtFirstLookup() {
        return missingBytesAtFirstLookup;
    }

    CompactProposalCodec.Compact compact() {
        return compact;
    }
}
