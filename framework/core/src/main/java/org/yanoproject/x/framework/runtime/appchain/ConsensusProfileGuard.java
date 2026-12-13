package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/** Runtime-owned ADR-016 retained-state and per-transition profile guard. */
final class ConsensusProfileGuard {
    private final AppChainConsensusProfile profile;
    private final byte[] canonicalBytes;
    private final String digestHex;

    ConsensusProfileGuard(AppChainConsensusProfile profile) {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.canonicalBytes = AppChainConsensusProfileCommitment.encode(profile);
        this.digestHex = HexUtil.encodeHexString(
                AppChainConsensusProfileCommitment.digest(canonicalBytes));
    }

    AppChainConsensusProfile profile() {
        return profile;
    }

    String digestHex() {
        return digestHex;
    }

    void verifyRetained(AppLedgerStore ledger, String chainId) {
        long tip = ledger.tipHeight();
        Optional<byte[]> observed = ledger.stateGet(
                AppChainConsensusProfileCommitment.markerKey());
        if (tip == 0) {
            if (observed.isPresent()) {
                throw incompatible(chainId, tip,
                        "marker exists before app height 1", observed.get());
            }
            return;
        }
        if (observed.isEmpty()) {
            throw incompatible(chainId, tip,
                    "marker is absent from retained state", null);
        }
        if (!Arrays.equals(canonicalBytes, observed.get())) {
            throw incompatible(chainId, tip,
                    "marker does not match effective local profile", observed.get());
        }
    }

    /**
     * ADR-073 D9: a store at tip 0 has no profile marker, but it can already hold height-1 consensus records (a vote
     * lock and its locked envelope or value, a prepared certificate and value, commit votes, timeouts, an installed
     * view) written under another profile. Every retained height-1 record that carries a consensus context digest
     * must carry {@code heightOneContext}, the effective context of height 1. The records that carry one are the locked
     * envelope and the compact locked value, the prepared value and the highest prepared certificate, this member's
     * own timeouts, and the installed view's NewView. If height-1 records are present and none of them carries a
     * digest, the store is refused as well: it cannot be shown to belong to this profile. A store at a later tip is
     * judged by its marker ({@link #verifyRetained}). The context is computed only when a record carries a digest, so a
     * fresh store is never judged on it.
     */
    void verifyRetainedPreFinality(AppLedgerStore ledger, String chainId, Supplier<byte[]> heightOneContext,
                                   long blockMaxBytes) {
        if (ledger.tipHeight() != 0) {
            return;
        }
        List<String> mismatched = new ArrayList<>();
        int withDigest = 0;
        int without = 0;
        byte[] context = null;
        for (Map.Entry<String, byte[]> record : heightOneRecords(ledger).entrySet()) {
            byte[] digest;
            try {
                digest = contextDigestOf(record.getKey(), record.getValue(), blockMaxBytes);
            } catch (RuntimeException undecodable) {
                mismatched.add(record.getKey());
                continue;
            }
            if (digest == null) {
                without++;
            } else {
                withDigest++;
                if (context == null) {
                    context = heightOneContext.get();
                }
                if (!Arrays.equals(digest, context)) {
                    mismatched.add(record.getKey());
                }
            }
        }
        if (!mismatched.isEmpty()) {
            throw incompatible(chainId, 0, "retained height-1 consensus records were written under another "
                    + "consensus context " + mismatched, null);
        }
        if (without > 0 && withDigest == 0) {
            throw incompatible(chainId, 0, "retained height-1 consensus records carry no consensus context "
                    + "to verify", null);
        }
    }

    /** The retained consensus records of height 1, by metadata key (text). */
    private static Map<String, byte[]> heightOneRecords(AppLedgerStore ledger) {
        Map<String, byte[]> records = new LinkedHashMap<>();
        for (byte[] key : ConsensusRecordKeys.exactKeys(1)) {
            String text = new String(key, StandardCharsets.UTF_8);
            byte[] value = ledger.metaBytes(text);
            if (value != null) {
                records.put(text, value);
            }
        }
        for (byte[] prefix : ConsensusRecordKeys.suffixedPrefixes(1)) {
            String text = new String(prefix, StandardCharsets.UTF_8);
            String after = null;
            Map<String, byte[]> page;
            do {
                page = ledger.metaEntriesAfter(text, after, 256);
                for (Map.Entry<String, byte[]> entry : page.entrySet()) {
                    records.put(entry.getKey(), entry.getValue());
                    after = entry.getKey();
                }
            } while (page.size() == 256);
        }
        if (ledger.metaLong(CURRENT_HEIGHT, 0) == 1) {
            records.put(CURRENT_HEIGHT, new byte[0]);
            byte[] justification = ledger.metaBytes(CURRENT_JUSTIFICATION);
            if (justification != null && justification.length > 0) {
                records.put(CURRENT_JUSTIFICATION, justification);
            }
        }
        return records;
    }

    private static final String CURRENT_HEIGHT = "consensus_current_height";
    private static final String CURRENT_JUSTIFICATION = "consensus_current_justification";

    /** The consensus context digest {@code value} carries, or null for a record that carries none. */
    private static byte[] contextDigestOf(String key, byte[] value, long blockMaxBytes) {
        if (key.equals(CURRENT_JUSTIFICATION)) {
            return CertifiedConsensusCodec.decodeNewView(value).contextDigest();
        }
        if (key.equals(new String(ConsensusRecordKeys.voteLockEnvelope(1), StandardCharsets.UTF_8))) {
            AppMessage envelope = ConsensusCodec.decodeEnvelope(value);
            byte[] body = envelope.getBody();
            return switch (envelope.getTopic()) {
                case ConsensusCodec.TOPIC_PROPOSE ->
                        AppBlockCodec.deserializeCanonical(body, blockMaxBytes).consensusContextDigest();
                case ConsensusCodec.TOPIC_PROPOSE_COMPACT ->
                        CompactProposalCodec.decode(body, blockMaxBytes).header().consensusContextDigest();
                case ConsensusCodec.TOPIC_REPROPOSE -> CertifiedConsensusCodec.decodeRepropose(body,
                        blockMaxBytes * 2, blockMaxBytes).block().consensusContextDigest();
                default -> throw new IllegalArgumentException("unexpected locked envelope topic");
            };
        }
        if (key.equals(ConsensusRecordKeys.preparedValue(1)) || key.equals(AppLedgerStore.lockedValueKey(1))) {
            return AppBlockCodec.deserializeCanonical(value, blockMaxBytes).consensusContextDigest();
        }
        if (key.equals(ConsensusRecordKeys.highestPrepared(1))) {
            return CertifiedConsensusCodec.decodeQc(value).contextDigest();
        }
        String timeouts = ConsensusRecordKeys.TIMEOUT + "1_";
        if (key.startsWith(timeouts) && !key.startsWith(timeouts + "high_")) {
            return CertifiedConsensusCodec.decodeTimeout(value).contextDigest();
        }
        return null; // the vote lock and its view, commit votes, the timeout high-water mark, the current height
    }

    void apply(long height, AppStateWriter writer) {
        byte[] key = AppChainConsensusProfileCommitment.markerKey();
        byte[] observed = writer.get(key).orElse(null);
        if (height == 1) {
            if (observed != null) {
                throw new IllegalStateException(
                        "consensus profile marker exists before height-1 initialization");
            }
            writer.put(key, canonicalBytes);
            return;
        }
        if (height < 1) {
            throw new IllegalArgumentException("app block height must be positive");
        }
        if (!Arrays.equals(canonicalBytes, observed)) {
            throw new IllegalStateException("consensus profile marker is absent or mismatched at height "
                    + height + " (expected " + digestHex + ")");
        }
    }

    private IllegalStateException incompatible(
            String chainId,
            long tip,
            String reason,
            byte[] observed
    ) {
        String observedIdentity = "absent";
        if (observed != null) {
            try {
                observedIdentity = HexUtil.encodeHexString(
                        AppChainConsensusProfileCommitment.digest(observed));
            } catch (IllegalArgumentException malformed) {
                observedIdentity = "malformed(" + observed.length + " bytes)";
            }
        }
        return new IllegalStateException("App-chain '" + chainId
                + "' retained consensus profile is incompatible at tip " + tip
                + ": " + reason + " (expected=" + digestHex
                + ", observed=" + observedIdentity + "). Start with a fresh app-chain ledger.");
    }
}
